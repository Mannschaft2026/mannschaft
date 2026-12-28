package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.notification.entity.NotificationEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** 通知ごと、購読先ごとの自動リマインド配信予約を管理する。 */
@Repository
@RequiredArgsConstructor
public class ConfirmableReminderPushDeliveryRepository {

    private static final Duration LEASE_DURATION = Duration.ofSeconds(60);
    private static final Duration MAX_RETRY_DELAY = Duration.ofHours(24);
    private static final int TERMINAL_RETENTION_DAYS = 7;
    private static final int INSERT_BATCH_SIZE = 500;
    private static final int SWEEP_LIMIT = 500;

    private static final String OWNED_CLAIM = """
            WHERE id = ? AND status = 'CLAIMED' AND claim_token = ? AND lease_until > UTC_TIMESTAMP(6)
            """;

    private static final String SELECT_CLAIM = """
            SELECT id
              FROM confirmable_reminder_push_deliveries
            """;

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;

    public record Claim(UUID id, long notificationId, long subscriptionId, UUID claimToken,
                        int attemptCount, Instant expiresAt, Instant leaseUntil) {
    }

    private record Target(long notificationId, long subscriptionId) {
    }

    /**
     * 通知を保存した取引の中で、その時点の購読先を通知 ID に紐づける。
     * 購読解除との競合では元の購読を共有ロックし、予約後の解除なら外部キーで予約ごと削除する。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(List<NotificationEntity> notifications) {
        if (notifications.isEmpty()) {
            return;
        }
        List<Long> notificationIds = notifications.stream().map(NotificationEntity::getId).toList();
        if (notificationIds.stream().anyMatch(Objects::isNull)) {
            throw new IllegalStateException("自動リマインドの通知 ID を採番できず配信予約を作成できません");
        }
        List<Target> targets = namedJdbc.query("""
                SELECT n.id AS notification_id, p.id AS subscription_id
                  FROM notifications n
                  JOIN push_subscriptions p ON p.user_id = n.user_id
                 WHERE n.id IN (:ids)
                 FOR SHARE OF p
                """, Map.of("ids", notificationIds),
                (rs, row) -> new Target(rs.getLong("notification_id"), rs.getLong("subscription_id")));
        for (int from = 0; from < targets.size(); from += INSERT_BATCH_SIZE) {
            insertTargets(targets.subList(from, Math.min(targets.size(), from + INSERT_BATCH_SIZE)));
        }
    }

    private void insertTargets(List<Target> targets) {
        // 購読先をまとめて書き、予約期限は通知の保存時刻と親の期限から求める。
        String rows = String.join(",", Collections.nCopies(targets.size(), "ROW(?,?,?)"));
        Object[] args = new Object[targets.size() * 3];
        int index = 0;
        for (Target target : targets) {
            args[index++] = uuidBytes(UuidV7.generate());
            args[index++] = target.notificationId();
            args[index++] = target.subscriptionId();
        }
        int inserted = jdbc.update("""
                INSERT INTO confirmable_reminder_push_deliveries
                    (id, notification_id, subscription_id, status, next_attempt_at, expires_at)
                SELECT target.id, n.id, target.subscription_id, 'PENDING', UTC_TIMESTAMP(6),
                       LEAST(TIMESTAMPADD(HOUR, 24, n.created_at),
                             COALESCE(c.deadline_at, TIMESTAMPADD(HOUR, 24, n.created_at)))
                  FROM (VALUES %s) AS target(id, notification_id, subscription_id)
                  JOIN notifications n ON n.id = target.notification_id
                  JOIN confirmable_notifications c ON c.id = n.source_id
                """.formatted(rows), args);
        if (inserted != targets.size()) {
            throw new IllegalStateException("自動リマインドの配信予約の保存件数が購読先の件数と一致しません");
        }
    }

    /** 行ロックを送信に持ち越さず、停止した処理の取得期限が過ぎたら別世代で取り直す。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public Optional<Claim> claimNext() {
        Optional<byte[]> selected = selectClaimId("""
                WHERE status = 'CLAIMED' AND lease_until <= UTC_TIMESTAMP(6) AND expires_at > UTC_TIMESTAMP(6)
                ORDER BY lease_until, id
                LIMIT 1 FOR UPDATE SKIP LOCKED
                """);
        if (selected.isEmpty()) {
            selected = selectClaimId("""
                    WHERE status = 'PENDING' AND next_attempt_at <= UTC_TIMESTAMP(6) AND expires_at > UTC_TIMESTAMP(6)
                    ORDER BY next_attempt_at, id
                    LIMIT 1 FOR UPDATE SKIP LOCKED
                    """);
        }
        return selected.map(this::claim);
    }

    private Optional<byte[]> selectClaimId(String predicate) {
        return jdbc.query(SELECT_CLAIM + predicate, (rs, row) -> rs.getBytes("id")).stream().findFirst();
    }

    private Claim claim(byte[] id) {
        // claim_token は認証に使わない内部の取得世代。ロック中にDBで採番し、同じ取引で読み戻す。
        jdbc.update("""
                UPDATE confirmable_reminder_push_deliveries
                   SET status = 'CLAIMED', claim_token = UUID_TO_BIN(UUID()),
                       lease_until = TIMESTAMPADD(SECOND, ?, UTC_TIMESTAMP(6))
                 WHERE id = ?
                """, LEASE_DURATION.toSeconds(), id);
        return jdbc.queryForObject("""
                SELECT notification_id, subscription_id, claim_token, attempt_count, expires_at, lease_until
                  FROM confirmable_reminder_push_deliveries
                 WHERE id = ?
                """, (rs, row) -> new Claim(
                        readUuid(id), rs.getLong("notification_id"), rs.getLong("subscription_id"),
                        readUuid(rs.getBytes("claim_token")), rs.getInt("attempt_count"),
                        rs.getObject("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        rs.getObject("lease_until", LocalDateTime.class).toInstant(ZoneOffset.UTC)),
                id);
    }

    public boolean isClaimActive(Claim claim) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM confirmable_reminder_push_deliveries
                """ + OWNED_CLAIM + "AND expires_at > UTC_TIMESTAMP(6))", Boolean.class,
                uuidBytes(claim.id()), uuidBytes(claim.claimToken())));
    }

    /**
     * 送出の直前に、配信の対象であるかをプライマリの現在値で確認する。
     * 呼び出し元のトランザクションの有無にかかわらず、プライマリを読む独立した短い取引にする。
     * 所属・親チーム制限はこの確認に加えて受信者の認可経路で判定する。
     * 親の deadline_at も JDBC 格納値は UTC のため、取引の期限と同じ基準で直接比較する。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public boolean isEligibleOnPrimary(Claim claim) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                      FROM confirmable_reminder_push_deliveries d
                      JOIN notifications n ON n.id = d.notification_id
                      JOIN push_subscriptions p ON p.id = d.subscription_id AND p.user_id = n.user_id
                      JOIN confirmable_notifications c ON c.id = n.source_id
                      JOIN confirmable_notification_recipients r
                        ON r.confirmable_notification_id = c.id AND r.user_id = n.user_id
                     WHERE d.id = ? AND d.claim_token = ? AND d.status = 'CLAIMED'
                       AND d.notification_id = ? AND d.subscription_id = ?
                       AND d.lease_until > UTC_TIMESTAMP(6) AND d.expires_at > UTC_TIMESTAMP(6)
                       AND n.is_read = FALSE
                       AND n.source_type = 'CONFIRMABLE_NOTIFICATION'
                       AND n.notification_type IN ('CONFIRMABLE_NOTIFICATION_REMINDER_1',
                                                   'CONFIRMABLE_NOTIFICATION_REMINDER_2')
                       AND n.scope_type = CASE WHEN c.scope_type = 'PLATFORM' THEN 'SYSTEM' ELSE c.scope_type END
                       AND n.scope_id <=> c.scope_id
                       AND c.status = 'ACTIVE' AND (c.deadline_at IS NULL OR c.deadline_at > UTC_TIMESTAMP(6))
                       AND r.is_confirmed = FALSE AND r.excluded_at IS NULL
                )
                """, Boolean.class, uuidBytes(claim.id()), uuidBytes(claim.claimToken()),
                claim.notificationId(), claim.subscriptionId()));
    }

    public boolean markSent(Claim claim) {
        return complete(claim, "SENT", null, true);
    }

    public boolean markSkipped(Claim claim, String code) {
        return complete(claim, "SKIPPED", code, false);
    }

    public boolean markFailed(Claim claim, String code) {
        return complete(claim, "FAILED", code, true);
    }

    private boolean complete(Claim claim, String status, String code, boolean attempted) {
        return jdbc.update("""
                UPDATE confirmable_reminder_push_deliveries
                   SET status = ?, attempt_count = attempt_count + ?, finished_at = UTC_TIMESTAMP(6),
                       sent_at = CASE WHEN ? = 'SENT' THEN UTC_TIMESTAMP(6) ELSE NULL END,
                       failure_code = ?, lease_until = NULL, claim_token = NULL
                """ + OWNED_CLAIM,
                status, attempted ? 1 : 0, status, code,
                uuidBytes(claim.id()), uuidBytes(claim.claimToken())) == 1;
    }

    /** 再試行予定が予約期限に達する場合はその場で終了する。 */
    public boolean reschedule(Claim claim, Duration delay, String code) {
        // 24時間以上の待ち時間は配信期限内に収まらないため、SQLの期限比較に必要な範囲に丸める。
        Duration boundedDelay = delay.compareTo(MAX_RETRY_DELAY) > 0 ? MAX_RETRY_DELAY : delay;
        long micros = boundedDelay.isNegative() ? 0 : boundedDelay.dividedBy(ChronoUnit.MICROS.getDuration());
        return jdbc.update("""
                UPDATE confirmable_reminder_push_deliveries
                   SET status = IF(TIMESTAMPADD(MICROSECOND, ?, UTC_TIMESTAMP(6)) < expires_at, 'PENDING', 'FAILED'),
                       attempt_count = attempt_count + 1,
                       next_attempt_at = TIMESTAMPADD(MICROSECOND, ?, UTC_TIMESTAMP(6)),
                       finished_at = IF(TIMESTAMPADD(MICROSECOND, ?, UTC_TIMESTAMP(6)) < expires_at,
                                        NULL, UTC_TIMESTAMP(6)),
                       failure_code = IF(TIMESTAMPADD(MICROSECOND, ?, UTC_TIMESTAMP(6)) < expires_at, ?, 'EXPIRED'),
                       lease_until = NULL, claim_token = NULL
                """ + OWNED_CLAIM, micros, micros, micros, micros, code,
                uuidBytes(claim.id()), uuidBytes(claim.claimToken())) == 1;
    }

    /** 期限が過ぎた予約を終了し、保持期限を超えた終了行を小分けに削除する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void sweep() {
        jdbc.update("""
                UPDATE confirmable_reminder_push_deliveries
                   SET status = 'SKIPPED', failure_code = 'EXPIRED', finished_at = UTC_TIMESTAMP(6),
                       lease_until = NULL, claim_token = NULL
                 WHERE status = 'PENDING' AND expires_at <= UTC_TIMESTAMP(6)
                 ORDER BY expires_at, id LIMIT ?
                """, SWEEP_LIMIT);
        jdbc.update("""
                UPDATE confirmable_reminder_push_deliveries
                   SET status = 'SKIPPED', failure_code = 'EXPIRED', finished_at = UTC_TIMESTAMP(6),
                       lease_until = NULL, claim_token = NULL
                 WHERE status = 'CLAIMED' AND lease_until <= UTC_TIMESTAMP(6) AND expires_at <= UTC_TIMESTAMP(6)
                 ORDER BY lease_until, id LIMIT ?
                """, SWEEP_LIMIT);
        jdbc.update("""
                DELETE FROM confirmable_reminder_push_deliveries
                 WHERE finished_at <= TIMESTAMPADD(DAY, ?, UTC_TIMESTAMP(6))
                 ORDER BY finished_at, id LIMIT ?
                """, -TERMINAL_RETENTION_DAYS, SWEEP_LIMIT);
    }

    private static byte[] uuidBytes(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }

    private static UUID readUuid(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong());
    }
}
