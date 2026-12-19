package com.mannschaft.app.tournament.fee;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.payment.PaymentMethod;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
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

/** チーム×大会費の一意な試行と、代表者・セッションを永続化する。 */
@Service
public class TournamentTeamFeeAttemptService {
    private final JdbcTemplate jdbc;
    private final MemberPaymentRepository payments;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final SecretTokenVault vault = new SecretTokenVault();
    public record Attempt(UUID id, Long payer, Long team, Long item, String session, String keyHash,
                          PaymentApprovalStore.Binding binding, Long paymentId, String customerId,
                          String stripeSessionId, String state, LocalDateTime startedAt) { }
    private final RowMapper<Attempt> mapper = (rs, n) -> new Attempt(UUID.fromString(rs.getString("approval_id")),
            rs.getLong("payer_user_id"), rs.getLong("team_id"), rs.getLong("payment_item_id"),
            rs.getString("session_hash"), rs.getString("client_key_hash"),
            read(rs.getString("binding_json")), rs.getLong("member_payment_id"), rs.getString("stripe_customer_id"),
            rs.getString("stripe_session_id"), rs.getString("attempt_state"),
            rs.getObject("sending_started_at", LocalDateTime.class));
    public TournamentTeamFeeAttemptService(JdbcTemplate jdbc, MemberPaymentRepository payments,
            ObjectMapper json, PlatformTransactionManager manager) {
        this.jdbc = jdbc; this.payments = payments; this.json = json;
        tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    public Attempt find(UUID id) {
        var rows = jdbc.query("SELECT * FROM tournament_team_fee_approval_attempts WHERE approval_id = ?", mapper, id.toString());
        return rows.isEmpty() ? null : rows.get(0);
    }
    /** 厳格消費後のみ呼ぶ。PENDING記録と義務枠を同一トランザクションで確保する。 */
    public void reserve(UUID id, TournamentFeeService.TeamApprovalContext context, PaymentApprovalActor actor,
                        String clientKey, PaymentApprovalStore.Binding binding) {
        if (!actor.userId().toString().equals(binding.user()) || !actor.sessionHash().equals(binding.session())
                || !"TOURNAMENT_TEAM_FEE_CHECKOUT".equals(binding.operation())
                || !("TEAM:" + context.teamId()).equals(binding.scope()) || !context.feeId().toString().equals(binding.purchaseKey())
                || !"JPY".equals(binding.currency()) || binding.amount() != context.amount().longValueExact()) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        String obligation = context.teamId() + ":" + context.feeId();
        try {
            tx.executeWithoutResult(status -> {
                releaseFinished(obligation);
                if (payments.existsValidPaidPaymentByTeamRepresentative(context.teamId(), context.paymentItemId())
                        || payments.countPendingByTeamRepresentative(context.teamId(), context.paymentItemId()) > 0) {
                    throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
                }
                var payment = payments.saveAndFlush(MemberPaymentEntity.builder().userId(actor.userId())
                        .paymentItemId(context.paymentItemId()).amountPaid(context.amount()).currency("JPY")
                        .paymentMethod(PaymentMethod.STRIPE).status(PaymentStatus.PENDING).payerUserId(actor.userId()).build());
                jdbc.update("INSERT INTO tournament_team_fee_approval_attempts (approval_id, active_obligation, "
                                + "payer_user_id, team_id, payment_item_id, session_hash, client_key_hash, binding_json, member_payment_id) "
                                + "VALUES (?,?,?,?,?,?,?,?,?)", id.toString(), obligation, actor.userId(), context.teamId(),
                        context.paymentItemId(), actor.sessionHash(), vault.hash(clientKey), write(binding), payment.getId());
            });
        } catch (DataIntegrityViolationException conflict) { throw new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
    }
    public void requireSame(Attempt a, PaymentApprovalActor actor, String clientKey, PaymentApprovalStore.Binding binding) {
        if (!a.payer().equals(actor.userId()) || !a.session().equals(actor.sessionHash())
                || !a.keyHash().equals(vault.hash(clientKey)) || !a.binding().equals(binding)) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
    }
    public void requireOwner(Attempt a, PaymentApprovalActor actor, String clientKey, UUID feeId, Long teamId) {
        if (!a.payer().equals(actor.userId()) || !a.session().equals(actor.sessionHash())
                || !a.keyHash().equals(vault.hash(clientKey)) || !a.team().equals(teamId)
                || !a.binding().purchaseKey().equals(feeId.toString())) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
    }

    /** 行ロック中に全資格・取引内容を再検証し、送信開始を確定する。 */
    public Attempt start(UUID id, Function<Attempt, String> validateAndCustomer) {
        return tx.execute(status -> {
            Attempt a = lock(id);
            if (!"RESERVED".equals(a.state()) && !"SENDING".equals(a.state())) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            String customer = validateAndCustomer.apply(a);
            if ("RESERVED".equals(a.state())) {
                var now = LocalDateTime.now(ZoneOffset.UTC);
                jdbc.update("UPDATE tournament_team_fee_approval_attempts SET stripe_customer_id=?, attempt_state='SENDING', "
                        + "sending_started_at=? WHERE approval_id=? AND attempt_state='RESERVED'", customer, now, id.toString());
                return new Attempt(a.id(), a.payer(), a.team(), a.item(), a.session(), a.keyHash(), a.binding(),
                        a.paymentId(), customer, a.stripeSessionId(), "SENDING", now);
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
            var payment = payments.findByIdAndPaymentItemId(a.paymentId(), a.item())
                    .orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED));
            if (payment.getStripeCheckoutSessionId() != null && !payment.getStripeCheckoutSessionId().equals(sessionId)) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            payment.setStripeCheckoutSessionId(sessionId);
            payments.saveAndFlush(payment);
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
            var payment = payments.findByStripeCheckoutSessionId(sessionId)
                    .filter(p -> p.getId().equals(a.paymentId()))
                    .orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED));
            if (payment.getStatus() != PaymentStatus.PENDING) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            payment.markAsCancelled();
            payments.saveAndFlush(payment);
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
        var p = payments.findById(a.paymentId()).orElse(null);
        if (p != null && (p.getStatus() == PaymentStatus.CANCELLED || p.getStatus() == PaymentStatus.REFUNDED
                || (p.getStatus() == PaymentStatus.PAID && !payments.existsValidPaidPayment(p.getUserId(), a.item())))) {
            jdbc.update("UPDATE tournament_team_fee_approval_attempts SET active_obligation=NULL WHERE approval_id=?", a.id().toString());
        }
    }
    private void cancelPending(Long id) {
        var p = payments.findById(id).orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED));
        if (p.getStatus() != PaymentStatus.PENDING) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        p.markAsCancelled(); payments.saveAndFlush(p);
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
