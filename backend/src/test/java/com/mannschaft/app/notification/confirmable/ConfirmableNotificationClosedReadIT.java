package com.mannschaft.app.notification.confirmable;

import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRepository;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationExpiryBatchService;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationService;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261002-1602 マスター裁定: 確認通知が取り消し（CANCELLED）・期限切れ（EXPIRED）になったら、
 * 全受信者のベルの通知の行を既読にする（実 MySQL・実 Bean）。
 *
 * <p>取り消しは本番と同じ {@code ConfirmableNotificationService#cancel}、期限切れは本番のバッチと同じ
 * {@code ConfirmableNotificationExpiryBatchService#expireOneWithLock} で行う。どちらも状態を変えた
 * トランザクションの中で {@code ConfirmableNotificationClosedEvent} を発行し、
 * {@code ConfirmableNotificationClosedReadListener} が同期で既読にする。</p>
 *
 * <ul>
 *   <li>全受信者の、受信者向けの種別（配信・リマインド）の行が既読になる。</li>
 *   <li>同じ確認通知の送信者アラート（{@code CONFIRMABLE_NOTIFICATION_SENDER_ALERT}）は未読のまま。</li>
 *   <li>ほかの確認通知の行は未読のまま。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("確認通知 取り消し・期限切れで全受信者のベルの通知を既読にする（CMP-261002-1602）")
class ConfirmableNotificationClosedReadIT extends AbstractMySqlIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired private ConfirmableNotificationService confirmableNotificationService;
    @Autowired private ConfirmableNotificationExpiryBatchService expiryBatchService;
    @Autowired private ConfirmableNotificationRepository notificationRepository;
    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;
    @PersistenceContext private EntityManager em;

    /** 閉じる確認通知・ほかの確認通知の、ベルの通知の行。 */
    private record Rows(Long parentId, List<Long> recipientRows, Long senderAlertRow, List<Long> otherParentRows) {
    }

    @Test
    @DisplayName("取り消すと、全受信者のベルの通知の行（配信・リマインド）が既読になる。送信者アラート・ほかの確認通知の行は未読のまま")
    void 取り消すと全受信者のベルの行が既読になる() {
        Long sender = insertUser("closed-cancel-sender");
        Rows rows = arrange(sender, null);

        confirmableNotificationService.cancel(rows.parentId(), sender);

        assertThat(status(rows.parentId())).isEqualTo("CANCELLED");
        assertClosedRead(rows);
    }

    @Test
    @DisplayName("期限切れにすると、全受信者のベルの通知の行が既読になる。送信者アラート・ほかの確認通知の行は未読のまま")
    void 期限切れにすると全受信者のベルの行が既読になる() {
        Long sender = insertUser("closed-expire-sender");
        LocalDateTime now = LocalDateTime.now();
        Rows rows = arrange(sender, now.minusDays(1));

        assertThat(expiryBatchService.expireOneWithLock(rows.parentId(), now)).isTrue();

        assertThat(status(rows.parentId())).isEqualTo("EXPIRED");
        assertClosedRead(rows);
    }

    @Test
    @DisplayName("期限前で EXPIRED にならなければ、ベルの通知の行は未読のまま")
    void 期限前なら既読にならない() {
        Long sender = insertUser("closed-notyet-sender");
        LocalDateTime now = LocalDateTime.now();
        Rows rows = arrange(sender, now.plusDays(1));

        assertThat(expiryBatchService.expireOneWithLock(rows.parentId(), now)).isFalse();

        assertThat(status(rows.parentId())).isEqualTo("ACTIVE");
        for (Long row : rows.recipientRows()) {
            assertThat(isRead(row)).as("期限前の受信者の行は未読のまま: " + row).isFalse();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void assertClosedRead(Rows rows) {
        for (Long row : rows.recipientRows()) {
            assertThat(isRead(row)).as("受信者の行は既読: " + row).isTrue();
            assertThat(jdbc.queryForObject("SELECT read_at FROM notifications WHERE id = ?", LocalDateTime.class, row))
                    .as("read_at も入る: " + row).isNotNull();
        }
        assertThat(isRead(rows.senderAlertRow())).as("送信者アラートは未読のまま").isFalse();
        for (Long row : rows.otherParentRows()) {
            assertThat(isRead(row)).as("ほかの確認通知の行は未読のまま: " + row).isFalse();
        }
    }

    /**
     * 閉じる確認通知（受信者 3 人・配信と自動リマインドの行・送信者アラート）と、同じ受信者へのほかの確認通知を置く。
     */
    private Rows arrange(Long sender, LocalDateTime deadlineAt) {
        Long teamId = insertTeam();
        Long a = insertUser("closed-a");
        Long b = insertUser("closed-b");
        Long c = insertUser("closed-c");
        return tx.execute(s -> {
            Long parentId = parent(teamId, deadlineAt);
            Long otherId = parent(teamId, null);
            List<Long> recipientRows = List.of(
                    bellRow(teamId, a, parentId, "CONFIRMABLE_NOTIFICATION"),
                    bellRow(teamId, b, parentId, "CONFIRMABLE_NOTIFICATION"),
                    bellRow(teamId, c, parentId, "CONFIRMABLE_NOTIFICATION"),
                    bellRow(teamId, a, parentId, "CONFIRMABLE_NOTIFICATION_REMINDER_1"),
                    bellRow(teamId, b, parentId, "CONFIRMABLE_NOTIFICATION_REMINDER"));
            Long senderAlert = bellRow(teamId, sender, parentId, "CONFIRMABLE_NOTIFICATION_SENDER_ALERT");
            List<Long> otherRows = List.of(
                    bellRow(teamId, a, otherId, "CONFIRMABLE_NOTIFICATION"),
                    bellRow(teamId, b, otherId, "CONFIRMABLE_NOTIFICATION"));
            return new Rows(parentId, recipientRows, senderAlert, otherRows);
        });
    }

    private Long parent(Long teamId, LocalDateTime deadlineAt) {
        ConfirmableNotificationEntity parent = notificationRepository.save(ConfirmableNotificationEntity.builder()
                .scopeType(ScopeType.TEAM)
                .scopeId(teamId)
                .title("閉じた確認通知の既読化テスト")
                .body("本文")
                .priority(ConfirmableNotificationPriority.NORMAL)
                .status(ConfirmableNotificationStatus.ACTIVE)
                .deadlineAt(deadlineAt)
                .totalRecipientCount(3)
                .unconfirmedCount(3)
                .build());
        return parent.getId();
    }

    /** ConfirmableFanoutChunkSink#insertAppNotifications と同じ値の通知の行（通知種別だけ変える）。 */
    private Long bellRow(Long teamId, Long user, Long parentId, String notificationType) {
        NotificationEntity row = NotificationEntity.builder()
                .userId(user)
                .notificationType(notificationType)
                .priority(NotificationPriority.NORMAL)
                .title("閉じた確認通知の既読化テスト")
                .body("本文")
                .sourceType("CONFIRMABLE_NOTIFICATION")
                .sourceId(parentId)
                .scopeType(NotificationScopeType.TEAM)
                .scopeId(teamId)
                .isRead(false)
                .build();
        em.persist(row);
        em.flush();
        return row.getId();
    }

    private boolean isRead(Long notificationRowId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT is_read FROM notifications WHERE id = ?", Boolean.class, notificationRowId));
    }

    private String status(Long parentId) {
        return jdbc.queryForObject("SELECT status FROM confirmable_notifications WHERE id = ?", String.class, parentId);
    }

    private Long insertTeam() {
        String unique = "閉じた確認 " + UUID.randomUUID();
        jdbc.update("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                + "created_at, updated_at) VALUES (?, 'PUBLIC', 1, 0, 0, "
                + "CONCAT('cl-', LEFT(REPLACE(UUID(),'-',''),10)), NOW(), NOW())", unique);
        return jdbc.queryForObject("SELECT id FROM teams WHERE name = ?", Long.class, unique);
    }

    private Long insertUser(String prefix) {
        String email = prefix + "-" + SEQ.incrementAndGet() + "-" + UUID.randomUUID().toString().substring(0, 8)
                + "@example.com";
        var columns = com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(jdbc, email);
        jdbc.update("INSERT INTO users ("
                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                + "is_searchable, handle_searchable, contact_approval_required, "
                + "online_visibility, dm_receive_from, encryption_key_version, "
                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                + "care_notification_enabled, offline_only, created_at, updated_at) "
                + "VALUES (?, ?, '閉じた', 'テスト', '閉じた', 'ACTIVE', "
                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())", columns.ciphertext(), columns.lookup());
        return jdbc.queryForObject("SELECT id FROM users WHERE email_lookup = ?", Long.class, columns.lookup());
    }
}
