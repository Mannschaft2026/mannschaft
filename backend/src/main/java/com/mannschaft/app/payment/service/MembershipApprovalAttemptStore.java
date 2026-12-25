package com.mannschaft.app.payment.service;

import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 外部決済より前に確定し、不確定な取引の二重起票を防ぐ意図。 */
@Service
@RequiredArgsConstructor
public class MembershipApprovalAttemptStore {
    public static final String INITIAL_STRIPE_KEY_PREFIX = "membership-initial-";
    private final JdbcTemplate jdbc;

    public record Attempt(UUID id, UUID approvalId, String operation, long itemId, long beneficiaryId,
                          long actorId, String tokenHash, String snapshot, String stage,
                          String initialChargeId, String subscriptionId) { }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void prepare(Attempt attempt) {
        // 消費前の確認だけは承認TTLより長く保持しない。起票済み・不確定の意図は絶対に消さない。
        jdbc.update("DELETE FROM membership_approval_attempts WHERE stage = 'PREPARED' "
                + "AND created_at < UTC_TIMESTAMP(6) - INTERVAL 5 MINUTE");
        insert(attempt, "PREPARED");
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void reserve(Attempt attempt) {
        insert(attempt, "RESERVED");
    }

    private void insert(Attempt attempt, String initialStage) {
        if (!initialStage.equals(attempt.stage())
                || !("SUBSCRIBE".equals(attempt.operation()) || "RESUME".equals(attempt.operation()))
                || attempt.id() == null || attempt.approvalId() == null || attempt.actorId() <= 0
                || attempt.itemId() <= 0 || attempt.beneficiaryId() <= 0 || attempt.tokenHash() == null
                || attempt.tokenHash().length() != 64 || attempt.snapshot() == null || attempt.snapshot().isBlank()) {
            throw new IllegalArgumentException("invalid membership attempt");
        }
        jdbc.update("INSERT INTO membership_approval_attempts "
                        + "(id, approval_id, operation, item_id, beneficiary_id, actor_id, token_hash, snapshot, stage, created_at, updated_at) "
                        + "VALUES (UUID_TO_BIN(?), ?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))",
                attempt.id().toString(), attempt.approvalId().toString(), attempt.operation(), attempt.itemId(),
                attempt.beneficiaryId(), attempt.actorId(), attempt.tokenHash(), attempt.snapshot(), attempt.stage());
    }

    @Transactional(readOnly = true)
    public Optional<Attempt> findByApproval(UUID approvalId) {
        return jdbc.query("SELECT BIN_TO_UUID(id) AS id, approval_id, operation, item_id, beneficiary_id, actor_id, token_hash, "
                        + "snapshot, stage, initial_charge_id, subscription_id FROM membership_approval_attempts WHERE approval_id = ? "
                        + "AND (stage <> 'PREPARED' OR created_at >= UTC_TIMESTAMP(6) - INTERVAL 5 MINUTE)",
                (rs, row) -> new Attempt(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("approval_id")),
                        rs.getString("operation"), rs.getLong("item_id"), rs.getLong("beneficiary_id"),
                        rs.getLong("actor_id"), rs.getString("token_hash"), rs.getString("snapshot"), rs.getString("stage"),
                        rs.getString("initial_charge_id"), rs.getString("subscription_id")), approvalId.toString()).stream().findFirst();
    }

    /** Webhook 先着時は実行中の加入TXを待たず、先に commit 済みの本人承認とStripe決済内容を照合する。 */
    public boolean matchesStartedInitialCapture(UUID attemptId, String customer, long receivedMinor, String destination) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM membership_approval_attempts
                    WHERE id = UUID_TO_BIN(?) AND operation = 'SUBSCRIBE' AND stage = 'STARTED'
                      AND created_at >= UTC_TIMESTAMP(6) - INTERVAL 12 HOUR
                      AND CAST(JSON_UNQUOTE(JSON_EXTRACT(snapshot, '$.customerId')) AS BINARY) = CAST(? AS BINARY)
                      AND CAST(JSON_UNQUOTE(JSON_EXTRACT(snapshot, '$.fee.chargeAmount')) AS SIGNED) = ?
                      AND CAST(JSON_UNQUOTE(JSON_EXTRACT(snapshot, '$.charge.stripeAccountId')) AS BINARY) = CAST(? AS BINARY)
                      AND CAST(JSON_UNQUOTE(JSON_EXTRACT(snapshot, '$.itemId')) AS UNSIGNED) = item_id
                      AND CAST(JSON_UNQUOTE(JSON_EXTRACT(snapshot, '$.payerId')) AS UNSIGNED) = actor_id
                      AND CAST(JSON_UNQUOTE(JSON_EXTRACT(snapshot, '$.beneficiaryId')) AS UNSIGNED) = beneficiary_id
                )
                """, Boolean.class, attemptId.toString(), customer, receivedMinor, destination));
    }

    /** Stripe起票から業務行の確定まで同じ意図の同時実行を直列化する。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockStarted(UUID id) {
        var stages = jdbc.queryForList("SELECT stage FROM membership_approval_attempts WHERE id = UUID_TO_BIN(?) FOR UPDATE",
                String.class, id.toString());
        if (stages.size() != 1 || !"STARTED".equals(stages.get(0))) {
            throw new IllegalStateException("加入の実行意図が一致しません");
        }
    }

    /** Stripe 側の冪等キー保持期間を越える可能性があるときは自動再送しない。 */
    @Transactional(readOnly = true)
    public boolean withinRetryWindow(UUID id) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM membership_approval_attempts WHERE id = UUID_TO_BIN(?) "
                + "AND created_at >= UTC_TIMESTAMP(6) - INTERVAL 12 HOUR", Integer.class, id.toString());
        return n != null && n == 1;
    }

    /** CAS で別の実行者による遷移や外部操作の重複を拒否する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean advance(UUID id, String expected, String next, String initialChargeId, String subscriptionId) {
        boolean allowed = switch (expected) {
            case "PREPARED" -> "RESERVED".equals(next) || "ABANDONED".equals(next);
            case "RESERVED" -> "CONSUMING".equals(next) || "ABANDONED".equals(next);
            case "CONSUMING" -> "AUTHORIZED".equals(next) || "ABANDONED".equals(next);
            case "AUTHORIZED" -> "STARTED".equals(next) || "CHARGED".equals(next) || "UNCERTAIN".equals(next) || "ABANDONED".equals(next);
            case "STARTED" -> "COMPLETED".equals(next) || "UNCERTAIN".equals(next);
            case "CHARGED" -> "SUBSCRIBED".equals(next) || "UNCERTAIN".equals(next);
            case "SUBSCRIBED" -> "COMPLETED".equals(next) || "UNCERTAIN".equals(next);
            default -> false;
        };
        if (!allowed) throw new IllegalArgumentException("invalid membership attempt transition");
        return jdbc.update("UPDATE membership_approval_attempts SET stage = ?, updated_at = UTC_TIMESTAMP(6), "
                        + "initial_charge_id = COALESCE(?, initial_charge_id), subscription_id = COALESCE(?, subscription_id) "
                        + "WHERE id = UUID_TO_BIN(?) AND stage = ?",
                next, initialChargeId, subscriptionId, id.toString(), expected) == 1;
    }
}
