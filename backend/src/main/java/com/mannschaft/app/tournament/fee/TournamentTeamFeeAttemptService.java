package com.mannschaft.app.tournament.fee;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.UserOperationErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.service.TeamHostedPaymentFacade;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.mannschaft.app.auth.service.UserOperationAdmission.ConnectionBudget.TWO;

/** チーム×大会費の一意な試行と、代表者・セッションを永続化する。 */
@Service
public class TournamentTeamFeeAttemptService {
    private final JdbcTemplate jdbc;
    private final TeamHostedPaymentFacade payments;
    private final ObjectMapper json;
    private final UserOperationGuard activeUsers;
    private final TransactionTemplate tx;
    private final SecretTokenVault vault = new SecretTokenVault();
    public record Attempt(UUID id, Long payer, Long team, Long item, String session, String keyHash,
                          PaymentApprovalStore.Binding binding, Long paymentId, String customerId,
                          String stripeSessionId, String state, Instant startedAt) { }
    private final RowMapper<Attempt> mapper = (rs, n) -> new Attempt(UUID.fromString(rs.getString("approval_id")),
            rs.getLong("payer_user_id"), rs.getLong("team_id"), rs.getLong("payment_item_id"),
            rs.getString("session_hash"), rs.getString("client_key_hash"),
            read(rs.getString("binding_json")), rs.getLong("member_payment_id"), rs.getString("stripe_customer_id"),
            rs.getString("stripe_session_id"), rs.getString("attempt_state"),
            sendingStartedAt(rs));

    private static Instant sendingStartedAt(ResultSet result) throws SQLException {
        var stored = result.getObject("sending_started_at", LocalDateTime.class);
        return stored == null ? null : stored.toInstant(ZoneOffset.UTC);
    }

    public TournamentTeamFeeAttemptService(JdbcTemplate jdbc, TeamHostedPaymentFacade payments,
            ObjectMapper json, PlatformTransactionManager manager, UserOperationGuard activeUsers) {
        this.activeUsers = activeUsers;
        this.jdbc = jdbc; this.payments = payments; this.json = json;
        tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    public Attempt find(UUID id) {
        var rows = jdbc.query("SELECT * FROM tournament_team_fee_approval_attempts WHERE approval_id = ?", mapper, id.toString());
        return rows.isEmpty() ? null : rows.get(0);
    }
    /** 厳格消費後のみ呼ぶ。PENDING記録と義務枠を同一トランザクションで確保する。 */
    public void reserve(UUID id, TournamentTeamFeeAccessService.TeamApprovalContext context, PaymentApprovalActor actor,
                        String clientKey, PaymentApprovalStore.Binding binding) {
        if (!actor.userId().toString().equals(binding.user()) || !actor.sessionHash().equals(binding.session())
                || !"TOURNAMENT_TEAM_FEE_CHECKOUT".equals(binding.operation())
                || !("TEAM:" + context.teamId()).equals(binding.scope()) || !context.feeId().toString().equals(binding.purchaseKey())
                || !"JPY".equals(binding.currency()) || binding.amount() != context.amount().longValueExact()) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        String obligation = context.teamId() + ":" + context.feeId();
        try {
            activeUsers.withActiveUsers(List.of(actor.userId()), TWO, () -> {
                tx.executeWithoutResult(status -> {
                    releaseFinished(obligation);
                    if (payments.hasBlockingPayment(context.teamId(), context.paymentItemId())) {
                        throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
                    }
                    Long paymentId = payments.createPending(actor.userId(), context.paymentItemId(), context.amount());
                    jdbc.update("INSERT INTO tournament_team_fee_approval_attempts (id, approval_id, active_obligation, "
                                    + "payer_user_id, team_id, payment_item_id, session_hash, client_key_hash, binding_json, member_payment_id, created_at) "
                                    + "VALUES (UNHEX(REPLACE(?, '-', '')),?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6))", com.mannschaft.app.common.UuidV7.generate().toString(), id.toString(), obligation, actor.userId(), context.teamId(),
                            context.paymentItemId(), actor.sessionHash(), vault.hash(clientKey), write(binding), paymentId);
                });
                return null;
            });
        } catch (BusinessException failure) {
            if (failure.getErrorCode() == UserOperationErrorCode.NOT_ALLOWED) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            throw failure;
        } catch (DataIntegrityViolationException conflict) { throw new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
    }
    public void requireSame(Attempt a, PaymentApprovalActor actor, String clientKey, PaymentApprovalStore.Binding binding) {
        if (a.binding() == null || !a.payer().equals(actor.userId()) || !a.session().equals(actor.sessionHash())
                || !a.keyHash().equals(vault.hash(clientKey)) || !a.binding().equals(binding)) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
    }
    public void requireOwner(Attempt a, PaymentApprovalActor actor, String clientKey, UUID feeId, Long teamId) {
        if (a.binding() == null || !a.payer().equals(actor.userId()) || !a.session().equals(actor.sessionHash())
                || !a.keyHash().equals(vault.hash(clientKey)) || !a.team().equals(teamId)
                || !a.binding().purchaseKey().equals(feeId.toString())) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
    }

    /** 行ロック中に全資格・取引内容を再検証し、送信開始を確定する。 */
    public Attempt start(UUID id, Function<Attempt, String> validateAndCustomer) {
        return tx.execute(status -> {
            Attempt a = lock(id);
            if (a.binding() == null || (!"RESERVED".equals(a.state()) && !"SENDING".equals(a.state()))) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            String customer = validateAndCustomer.apply(a);
            if ("RESERVED".equals(a.state())) {
                jdbc.update("UPDATE tournament_team_fee_approval_attempts SET stripe_customer_id=?, attempt_state='SENDING', "
                        + "sending_started_at=UTC_TIMESTAMP(6) WHERE approval_id=? AND attempt_state='RESERVED'",
                        customer, id.toString());
                return jdbc.queryForObject("SELECT * FROM tournament_team_fee_approval_attempts WHERE approval_id=?",
                        mapper, id.toString());
            }
            return a;
        });
    }
    /** 外部送信前にのみPENDINGを取り消し、義務枠を解放する。 */
    public void abandonReserved(UUID id, PaymentApprovalActor actor, String clientKey) {
        tx.executeWithoutResult(status -> {
            Attempt a = lock(id);
            if (!"RESERVED".equals(a.state()) || !a.payer().equals(actor.userId())
                    || !a.session().equals(actor.sessionHash()) || !a.keyHash().equals(vault.hash(clientKey))) return;
            cancelPending(a.paymentId());
            jdbc.update("UPDATE tournament_team_fee_approval_attempts SET active_obligation=NULL, attempt_state='ABANDONED' "
                    + "WHERE approval_id=? AND attempt_state='RESERVED'", id.toString());
        });
    }
    public void recordSession(UUID id, String sessionId) {
        tx.executeWithoutResult(status -> {
            Attempt a = lock(id);
            if (!"SENDING".equals(a.state()) || (a.stripeSessionId() != null && !a.stripeSessionId().equals(sessionId))) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            payments.recordSession(a.paymentId(), a.item(), sessionId);
            jdbc.update("UPDATE tournament_team_fee_approval_attempts SET stripe_session_id=? WHERE approval_id=?", sessionId, id.toString());
        });
    }
    /** Stripe が期限切れ・未入金・未処理中と確定した時だけ枠を開放する。 */
    public void expireSession(UUID id, String sessionId) {
        tx.executeWithoutResult(status -> {
            Attempt a = lock(id);
            if (!"SENDING".equals(a.state()) || !sessionId.equals(a.stripeSessionId())) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            payments.expireSession(a.paymentId(), sessionId);
            jdbc.update("UPDATE tournament_team_fee_approval_attempts SET active_obligation=NULL, attempt_state='EXPIRED' "
                    + "WHERE approval_id=? AND attempt_state='SENDING' AND stripe_session_id=?", id.toString(), sessionId);
        });
    }

    private void releaseFinished(String key) {
        var rows = jdbc.query("SELECT *, created_at < DATE_SUB(NOW(6), INTERVAL 5 MINUTE) AS stale "
                        + "FROM tournament_team_fee_approval_attempts WHERE active_obligation=? FOR UPDATE",
                (rs, n) -> new Object[] { mapper.mapRow(rs, n), rs.getBoolean("stale") }, key);
        if (rows.isEmpty()) return;
        Attempt a = (Attempt) rows.get(0)[0];
        if ("RESERVED".equals(a.state()) && (boolean) rows.get(0)[1]) {
            cancelPending(a.paymentId());
            jdbc.update("UPDATE tournament_team_fee_approval_attempts SET active_obligation=NULL, attempt_state='ABANDONED' WHERE approval_id=?", a.id().toString());
            return;
        }
        var p = payments.find(a.paymentId());
        if (p != null && (p.status() == PaymentStatus.CANCELLED || p.status() == PaymentStatus.REFUNDED
                || (p.status() == PaymentStatus.PAID && !payments.hasValidPaid(p.userId(), a.item())))) {
            jdbc.update("UPDATE tournament_team_fee_approval_attempts SET active_obligation=NULL WHERE approval_id=?", a.id().toString());
        }
    }
    private void cancelPending(Long id) {
        payments.cancelPending(id);
    }
    private Attempt lock(UUID id) {
        List<Attempt> rows = jdbc.query("SELECT * FROM tournament_team_fee_approval_attempts WHERE approval_id=? FOR UPDATE", mapper, id.toString());
        if (rows.isEmpty()) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        return rows.get(0);
    }
    private String write(Object value) {
        try { return json.writeValueAsString(value); } catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }
    private PaymentApprovalStore.Binding read(String value) {
        try { return json.readValue(value, PaymentApprovalStore.Binding.class); } catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }
}
