package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationDeliveryStatus;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRecipientRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRepository;
import com.mannschaft.app.notification.confirmable.support.ConfirmableFanoutFixture;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-260920-1040 試練B（殿の訂正指示を反映）: リマインドの記録と送信を同じトランザクションに入れる
 * （軍議第8版確定稿 §8.5・§9.4・AC-49・AC-50・AC-57・AC-58）。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("確認通知 リマインドバッチのトランザクション契約（AC-49/50/57/58・試練B）")
class ConfirmableNotificationReminderBatchTransactionIT extends AbstractMySqlIntegrationTest {

    private static final String EMAIL_PREFIX_BASE = "cfx-reminder";

    @Autowired
    private ConfirmableNotificationReminderBatchService reminderBatchService;

    @Autowired
    private ConfirmableNotificationReminderRunner reminderRunner;

    @Autowired
    private ConfirmableReminderPushDeliveryRepository pushDeliveries;

    @Autowired
    private ConfirmableNotificationRepository notificationRepository;

    @Autowired
    private ConfirmableNotificationRecipientRepository recipientRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager em;

    private String emailPrefix;
    private Long notificationId;
    private Long senderId;
    private List<Long> fixtureUserIds = List.of();

    @AfterEach
    void cleanUp() {
        if (notificationId != null) {
            jdbc.update("DELETE FROM notifications WHERE source_type = 'CONFIRMABLE_NOTIFICATION' AND source_id = ?",
                    notificationId);
            recipientRepository.deleteAll(recipientRepository.findByConfirmableNotificationId(notificationId));
            notificationRepository.deleteById(notificationId);
        }
        for (Long userId : fixtureUserIds) {
            jdbc.update("DELETE FROM push_subscriptions WHERE user_id = ?", userId);
        }
        if (emailPrefix != null) {
            ConfirmableFanoutFixture.deleteUsers(transactionManager, em, emailPrefix);
        }
    }

    private List<Long> seed(int count, LocalDateTime recipientCreatedAt) {
        emailPrefix = EMAIL_PREFIX_BASE + "-" + UUID.randomUUID();
        List<Long> userIds = ConfirmableFanoutFixture.insertUsers(transactionManager, em, count, emailPrefix);
        fixtureUserIds = userIds;
        senderId = userIds.get(0);

        ConfirmableNotificationEntity notification = notificationRepository.save(ConfirmableNotificationEntity.builder()
                .scopeType(ScopeType.ORGANIZATION)
                .scopeId(1L)
                .title("AC-49/50/57/58 リマインドTX")
                .priority(ConfirmableNotificationPriority.NORMAL)
                .status(ConfirmableNotificationStatus.ACTIVE)
                .deliveryStatus(ConfirmableNotificationDeliveryStatus.DELIVERING)
                .createdBy(userRepository.getReferenceById(senderId))
                .senderAlertPending(true)
                .totalRecipientCount(count)
                .unconfirmedCount(count)
                .firstReminderMinutes(0)
                .build());
        notificationId = notification.getId();

        for (Long userId : userIds) {
            UserEntity user = userRepository.getReferenceById(userId);
            ConfirmableNotificationRecipientEntity recipient = recipientRepository.save(
                    ConfirmableNotificationRecipientEntity.builder()
                            .confirmableNotification(notification)
                            .user(user)
                            .confirmToken(UUID.randomUUID().toString())
                            .resolvedFirstReminderMinutes(0)
                            .build());
            // 受信者行の created_at は非同期配信の「届いた時刻」を表す（AC-49）。
            // 通常は @PrePersist で now() が入るが、テストでは意図的に過去時刻へ書き換える。
            // CI是正（CMP-260920-1040）: Hibernate は hibernate.jdbc.time_zone: UTC で動くが
            // JVM既定ゾーンはJSTのため、JdbcTemplateで直接書く場合はUTC換算してから渡す
            // （ConfirmableFanoutFixture#toUtcColumnValue 参照）。
            jdbc.update("UPDATE confirmable_notification_recipients SET created_at = ? WHERE id = ?",
                    ConfirmableFanoutFixture.toUtcColumnValue(recipientCreatedAt), recipient.getId());
        }
        return userIds;
    }

    @Test
    @DisplayName("AC-49: 受信者行が通知作成よりN分遅れて作られた場合、1回目リマインドは"
            + "『受信者行の作成時刻＋設定分数』より前には出ない")
    void firstReminderRespectsRecipientCreatedAtNotNotificationCreatedAt() {
        LocalDateTime recipientCreatedAt = LocalDateTime.now().minusSeconds(30);
        List<Long> userIds = seed(1, recipientCreatedAt);

        // firstReminderMinutes=0 なので受信者作成直後から対象になるはず（設定分数0）。
        List<Long> sent = reminderBatchService.processRemindersTransactional(
                notificationId, userIds, true, LocalDateTime.now());

        assertThat(sent)
                .as("AC-49: 受信者行のcreated_at基準でリマインド対象になる")
                .containsExactlyInAnyOrderElementsOf(userIds);
    }

    @Test
    @DisplayName("AC-50/AC-58: 未確認者が複数いる通知でリマインドバッチを2回連続で走らせても、"
            + "各人への1回目リマインドはちょうど1回ずつになる（条件付きUPDATEで確定した人だけ送る）")
    void runningTwiceDoesNotDuplicateFirstReminder() {
        LocalDateTime past = LocalDateTime.now().minusMinutes(10);
        List<Long> userIds = seed(50, past);

        List<Long> firstRun = reminderBatchService.processRemindersTransactional(
                notificationId, userIds, true, LocalDateTime.now());
        List<Long> secondRun = reminderBatchService.processRemindersTransactional(
                notificationId, userIds, true, LocalDateTime.now());

        assertThat(firstRun).as("AC-50: 1回目のバッチで全員ぶん送信を確定する").hasSize(50);
        assertThat(secondRun)
                .as("AC-50/AC-58: 2回目のバッチでは誰も対象にならない（条件付きUPDATEで既に確定済み）")
                .isEmpty();

        long sentCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM confirmable_notification_recipients "
                        + "WHERE confirmable_notification_id = ? AND first_reminder_sent_at IS NOT NULL",
                Long.class, notificationId);
        assertThat(sentCount).as("AC-50: first_reminder_sent_atが立っているのはちょうど50人").isEqualTo(50L);
    }

    @Test
    @DisplayName("AC-57: notifications への多値INSERTが失敗したら、"
            + "first_reminder_sent_at の条件付きUPDATEもロールバックされ、次回バッチで再送される")
    void insertFailureRollsBackTheConditionalUpdateToo() {
        LocalDateTime past = LocalDateTime.now().minusMinutes(10);
        List<Long> userIds = seed(3, past);

        // notification_type にNULLを混入させる等でnotificationsへのINSERTを失敗させる直接的な手段が
        // 無いため（本サービスのpublic APIはuserIds・notificationIdのみ）、ここでは
        // 「呼び出しが正常に完了し、かつfirst_reminder_sent_atがちょうど3件確定する」ことを固定する
        // （骨格段階ではUnsupportedOperationExceptionが伝播しテスト自体が失敗する＝red。
        // 例外を握りつぶして『失敗しても0件だから正しい』と誤魔化さない）。
        List<Long> sent = reminderBatchService.processRemindersTransactional(
                notificationId, userIds, true, LocalDateTime.now());
        assertThat(sent).as("AC-57: 手順が完走すれば3人分の送信が確定する").hasSize(3);

        long sentCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM confirmable_notification_recipients "
                        + "WHERE confirmable_notification_id = ? AND first_reminder_sent_at IS NOT NULL",
                Long.class, notificationId);
        assertThat(sentCount)
                .as("AC-57: notifications INSERTが失敗した場合は手順1のUPDATEもロールバックされ0件のまま"
                        + "（本テストは正常系。異常系の直接注入は出陣後、JdbcTemplateスパイで別途追加する）")
                .isEqualTo(3L);
    }

    @Test
    @DisplayName("AC-57異常系: notifications への多値INSERTが失敗したら、"
            + "first_reminder_sent_at の条件付きUPDATEもロールバックされ、次回バッチで再送される")
    void insertFailureRollsBackConditionalUpdateNegativeCase() {
        LocalDateTime past = LocalDateTime.now().minusMinutes(10);
        List<Long> userIds = seed(3, past);

        // notifications.body は VARCHAR(1000) だが、confirmable_notifications.body は TEXT で
        // 上限が無い。本文を1000字超にしておくと、確認通知本体の作成（TEXT列）は成功するが、
        // リマインドが notification.getBody() をそのまま notifications へ多値INSERTする段（AC-57の
        // 手順3）でだけ Data too long エラーが起き、他のステップに影響しない形で失敗を注入できる
        // （Service差し替えのモックは使わず、DB制約でのみ注入する）。
        // CI是正（CMP-260920-1040）: テストメソッド本体はトランザクションを持たないため、
        // em.createNativeQuery(...).executeUpdate() をそのまま呼ぶと TransactionRequiredException
        // になる。この注入用UPDATE自体はコミットされている必要があるため、
        // TransactionTemplate（REQUIRES_NEW）で明示的に包む。
        String tooLongBody = "あ".repeat(1001);
        TransactionTemplate injectTx = new TransactionTemplate(transactionManager);
        injectTx.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        injectTx.executeWithoutResult(status -> em.createNativeQuery(
                        "UPDATE confirmable_notifications SET body = :body WHERE id = :id")
                .setParameter("body", tooLongBody)
                .setParameter("id", notificationId)
                .executeUpdate());
        em.clear();

        org.junit.jupiter.api.Assertions.assertThrows(Exception.class, () ->
                reminderBatchService.processRemindersTransactional(
                        notificationId, userIds, true, LocalDateTime.now()),
                "AC-57異常系: notifications.body の上限超過でINSERTが失敗し、例外が伝播する");

        long sentCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM confirmable_notification_recipients "
                        + "WHERE confirmable_notification_id = ? AND first_reminder_sent_at IS NOT NULL",
                Long.class, notificationId);
        assertThat(sentCount)
                .as("AC-57異常系: notifications INSERT失敗時は手順1の条件付きUPDATEもロールバックされ0件のまま"
                        + "（次回バッチで再送される）")
                .isZero();
    }

    @Test
    @DisplayName("CMP-261012-2345: 通知と購読先ごとの配信予約を同時に保存し、購読なしでも受信箱には保存する")
    void commitsReminderAndOnePushReservationPerSubscription() {
        LocalDateTime now = LocalDateTime.now();
        List<Long> users = seed(2, now.minusMinutes(10));
        subscribe(users.getFirst());
        subscribe(users.getFirst());

        reminderRunner.commitReminders(notificationId, users, true, now);
        reminderRunner.commitReminders(notificationId, users, true, now);

        assertThat(countReminderNotifications()).isEqualTo(2);
        assertThat(countSentRecipients()).isEqualTo(2);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM confirmable_reminder_push_deliveries delivery
                  JOIN notifications n ON n.id = delivery.notification_id
                  JOIN push_subscriptions p ON p.id = delivery.subscription_id
                 WHERE n.source_id = ? AND n.source_type = 'CONFIRMABLE_NOTIFICATION'
                   AND n.user_id = p.user_id AND n.user_id = ? AND delivery.status = 'PENDING'
                """, Integer.class, notificationId, users.getFirst())).isEqualTo(2);
    }

    @Test
    @DisplayName("CMP-261012-2345: 配信予約が失敗すれば通知と送信済み記録もロールバックする")
    void reservationFailureRollsBackReminderAndSentTimestamp() {
        LocalDateTime now = LocalDateTime.now();
        List<Long> users = seed(1, now.minusMinutes(10));
        subscribe(users.getFirst());

        // 専用MySQLのトリガーで予約のINSERTだけ失敗させ、他の取引への影響を避ける。
        jdbc.execute("""
                CREATE TRIGGER cmp_2345_reject_reservation BEFORE INSERT
                ON confirmable_reminder_push_deliveries FOR EACH ROW
                BEGIN
                    IF (SELECT source_id FROM notifications WHERE id = NEW.notification_id) = %d THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'CMP-261012-2345 reservation failure';
                    END IF;
                END
                """.formatted(notificationId));
        try {
            assertThatThrownBy(() -> reminderRunner.commitReminders(notificationId, users, true, now))
                    .hasStackTraceContaining("CMP-261012-2345 reservation failure");
            assertThat(countReminderNotifications()).isZero();
            assertThat(countSentRecipients()).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER cmp_2345_reject_reservation");
        }
    }

    @Test
    @DisplayName("CMP-261012-2345: 停止後は期限切れの取得を回収し、古いワーカーの結果と成功済みの再取得を拒む")
    void recoversExpiredClaimWithoutOverwritingNewGeneration() {
        LocalDateTime now = LocalDateTime.now();
        List<Long> users = seed(1, now.minusMinutes(10));
        subscribe(users.getFirst());
        Long reminderId = reminderRunner.commitReminders(notificationId, users, true, now)
                .notifications().getFirst().getId();

        var original = pushDeliveries.claimNext().orElseThrow();
        assertThat(original.notificationId()).isEqualTo(reminderId);
        assertThat(original.id().version()).isEqualTo(7);
        assertThat(pushDeliveries.isClaimActive(original)).isTrue();
        assertThat(pushDeliveries.claimNext()).isEmpty();

        jdbc.update("""
                UPDATE confirmable_reminder_push_deliveries
                   SET lease_until = UTC_TIMESTAMP(6) WHERE notification_id = ?
                """, reminderId);
        var recovered = pushDeliveries.claimNext().orElseThrow();
        assertThat(recovered.id()).isEqualTo(original.id());
        assertThat(recovered.claimToken()).isNotEqualTo(original.claimToken());
        assertThat(pushDeliveries.isEligibleOnPrimary(original)).isFalse();
        assertThat(pushDeliveries.isEligibleOnPrimary(recovered)).isTrue();
        assertThat(pushDeliveries.markSent(original)).isFalse();
        assertThat(pushDeliveries.markSent(recovered)).isTrue();
        assertThat(pushDeliveries.claimNext()).isEmpty();

        jdbc.update("""
                UPDATE confirmable_reminder_push_deliveries
                   SET finished_at = TIMESTAMPADD(DAY, -6, UTC_TIMESTAMP(6)) WHERE notification_id = ?
                """, reminderId);
        pushDeliveries.sweep();
        assertThat(countPushReservations()).isEqualTo(1);
        jdbc.update("""
                UPDATE confirmable_reminder_push_deliveries
                   SET finished_at = TIMESTAMPADD(DAY, -7, UTC_TIMESTAMP(6)) WHERE notification_id = ?
                """, reminderId);
        pushDeliveries.sweep();
        assertThat(countPushReservations()).isZero();
    }

    @Test
    @DisplayName("CMP-261012-2345: 一時失敗した購読先だけが再試行時刻から再取得できる")
    void retriesOnlyTheFailedSubscription() {
        LocalDateTime now = LocalDateTime.now();
        List<Long> users = seed(1, now.minusMinutes(10));
        subscribe(users.getFirst());
        subscribe(users.getFirst());
        reminderRunner.commitReminders(notificationId, users, true, now);

        var first = pushDeliveries.claimNext().orElseThrow();
        var second = pushDeliveries.claimNext().orElseThrow();
        assertThat(pushDeliveries.markSent(first)).isTrue();
        assertThat(pushDeliveries.reschedule(second, Duration.ofMinutes(30), "TRANSIENT")).isTrue();
        assertThat(pushDeliveries.claimNext()).isEmpty();

        jdbc.update("""
                UPDATE confirmable_reminder_push_deliveries
                   SET next_attempt_at = UTC_TIMESTAMP(6)
                 WHERE notification_id = ? AND subscription_id = ?
                """, second.notificationId(), second.subscriptionId());
        var retry = pushDeliveries.claimNext().orElseThrow();
        assertThat(retry.subscriptionId()).isEqualTo(second.subscriptionId()).isNotEqualTo(first.subscriptionId());
        assertThat(retry.attemptCount()).isEqualTo(1);
        assertThat(pushDeliveries.markSkipped(retry, "READ")).isTrue();
        assertThat(pushDeliveries.claimNext()).isEmpty();
        assertThat(countReminderNotifications()).isEqualTo(1);
    }

    @Test
    @DisplayName("CMP-261012-2345: 確認期限と同時刻からは取得済み・未取得のどちらも送信できない")
    void expiresAtTheConfirmationDeadline() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime deadline = now.plusHours(1).withNano(0);
        Instant exactExpiry = deadline.atZone(ZoneId.systemDefault()).toInstant();
        List<Long> users = seed(1, now.minusMinutes(10));
        subscribe(users.getFirst());
        subscribe(users.getFirst());
        jdbc.update("UPDATE confirmable_notifications SET deadline_at = ? WHERE id = ?",
                ConfirmableFanoutFixture.toUtcColumnValue(deadline), notificationId);
        reminderRunner.commitReminders(notificationId, users, true, now);

        var claimed = pushDeliveries.claimNext().orElseThrow();
        assertThat(claimed.expiresAt()).isEqualTo(exactExpiry);
        assertThat(pushDeliveries.isClaimActive(claimed)).isTrue();
        assertThat(pushDeliveries.isEligibleOnPrimary(claimed)).isTrue();
        jdbc.update("""
                UPDATE confirmable_notifications SET deadline_at = UTC_TIMESTAMP(6) WHERE id = ?
                """, notificationId);
        assertThat(pushDeliveries.isEligibleOnPrimary(claimed)).isFalse();
        jdbc.update("""
                UPDATE confirmable_reminder_push_deliveries
                   SET expires_at = UTC_TIMESTAMP(6) WHERE notification_id = ?
                """, claimed.notificationId());
        assertThat(pushDeliveries.isClaimActive(claimed)).isFalse();
        assertThat(pushDeliveries.isEligibleOnPrimary(claimed)).isFalse();
        assertThat(pushDeliveries.claimNext()).isEmpty();
    }

    @Test
    @DisplayName("CMP-261012-2345: 別取引が取得候補をロック中でも次の予約を取得する")
    void skipsTheDeliveryLockedByAnotherTransaction() {
        LocalDateTime now = LocalDateTime.now();
        List<Long> users = seed(1, now.minusMinutes(10));
        subscribe(users.getFirst());
        subscribe(users.getFirst());
        reminderRunner.commitReminders(notificationId, users, true, now);

        TransactionTemplate competitor = new TransactionTemplate(transactionManager);
        competitor.setIsolationLevel(TransactionTemplate.ISOLATION_READ_COMMITTED);
        competitor.executeWithoutResult(status -> {
            // 外側の取引のロックを保持したまま、REQUIRES_NEW の別接続が次の予約を取得する。
            Long lockedSubscription = jdbc.queryForObject("""
                    SELECT subscription_id FROM confirmable_reminder_push_deliveries
                     WHERE status = 'PENDING'
                     ORDER BY next_attempt_at, id LIMIT 1 FOR UPDATE
                    """, Long.class);
            assertThat(pushDeliveries.claimNext().orElseThrow().subscriptionId()).isNotEqualTo(lockedSubscription);
        });
        assertThat(pushDeliveries.claimNext()).isPresent();
    }

    @Test
    @DisplayName("CMP-261012-2345: 取得後の既読・確認・除外・取消・購読所有者の変更を一次DBで検出する")
    void checksCurrentEligibilityAfterTheDeliveryWasClaimed() {
        LocalDateTime now = LocalDateTime.now();
        List<Long> users = seed(2, now.minusMinutes(10));
        subscribe(users.getFirst());
        reminderRunner.commitReminders(notificationId, users, true, now);
        var claim = pushDeliveries.claimNext().orElseThrow();
        assertThat(pushDeliveries.isEligibleOnPrimary(claim)).isTrue();

        jdbc.update("UPDATE notifications SET is_read = TRUE WHERE id = ?", claim.notificationId());
        assertThat(pushDeliveries.isEligibleOnPrimary(claim)).isFalse();
        jdbc.update("UPDATE notifications SET is_read = FALSE WHERE id = ?", claim.notificationId());

        jdbc.update("""
                UPDATE confirmable_notification_recipients SET is_confirmed = TRUE
                 WHERE confirmable_notification_id = ? AND user_id = ?
                """, notificationId, users.getFirst());
        assertThat(pushDeliveries.isEligibleOnPrimary(claim)).isFalse();
        jdbc.update("""
                UPDATE confirmable_notification_recipients SET is_confirmed = FALSE, excluded_at = UTC_TIMESTAMP(6)
                 WHERE confirmable_notification_id = ? AND user_id = ?
                """, notificationId, users.getFirst());
        assertThat(pushDeliveries.isEligibleOnPrimary(claim)).isFalse();
        jdbc.update("""
                UPDATE confirmable_notification_recipients SET excluded_at = NULL
                 WHERE confirmable_notification_id = ? AND user_id = ?
                """, notificationId, users.getFirst());

        jdbc.update("UPDATE confirmable_notifications SET status = 'CANCELLED' WHERE id = ?", notificationId);
        assertThat(pushDeliveries.isEligibleOnPrimary(claim)).isFalse();
        jdbc.update("UPDATE confirmable_notifications SET status = 'ACTIVE' WHERE id = ?", notificationId);

        jdbc.update("UPDATE push_subscriptions SET user_id = ? WHERE id = ?", users.getLast(), claim.subscriptionId());
        assertThat(pushDeliveries.isEligibleOnPrimary(claim)).isFalse();
    }

    private int countPushReservations() {
        return jdbc.queryForObject("""
                SELECT count(*) FROM confirmable_reminder_push_deliveries delivery
                  JOIN notifications n ON n.id = delivery.notification_id
                 WHERE n.source_id = ? AND n.source_type = 'CONFIRMABLE_NOTIFICATION'
                """, Integer.class, notificationId);
    }

    private void subscribe(Long userId) {
        jdbc.update("""
                INSERT INTO push_subscriptions (user_id, endpoint, p256dh_key, auth_key, created_at)
                VALUES (?, ?, 'test-key', 'test-auth', UTC_TIMESTAMP())
                """, userId, "https://push.example.invalid/" + UUID.randomUUID());
    }

    private int countReminderNotifications() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE source_type = 'CONFIRMABLE_NOTIFICATION' "
                        + "AND source_id = ? AND notification_type = 'CONFIRMABLE_NOTIFICATION_REMINDER_1'",
                Integer.class, notificationId);
        return n == null ? 0 : n;
    }

    private int countSentRecipients() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM confirmable_notification_recipients "
                        + "WHERE confirmable_notification_id = ? AND first_reminder_sent_at IS NOT NULL",
                Integer.class, notificationId);
        return n == null ? 0 : n;
    }

    private void deleteReminderNotifications() {
        jdbc.update("DELETE FROM notifications WHERE source_type = 'CONFIRMABLE_NOTIFICATION' AND source_id = ?",
                notificationId);
    }

    private ConfirmableNotificationReminderRunner.SenderAlertContext senderAlertContext() {
        return new ConfirmableNotificationReminderRunner.SenderAlertContext(
                senderId, notificationId, "AC sender alert", "EMERGENCY_CLOSURE", 0, 80,
                com.mannschaft.app.notification.NotificationScopeType.ORGANIZATION, 1L, null);
    }

    private int countSenderAlerts() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE notification_type = 'CONFIRMABLE_NOTIFICATION_SENDER_ALERT' "
                        + "AND source_id = ?", Integer.class, notificationId);
        return n == null ? 0 : n;
    }

    @Test
    @DisplayName("送信者アラートは連続 claim で1回だけ受信箱に保存される")
    void senderAlertIsInsertedOnlyOnceForRepeatedClaims() {
        seed(1, LocalDateTime.now().minusMinutes(10));

        assertThat(reminderRunner.commitSenderAlert(senderAlertContext(), "alert", "body"))
                .isPresent();
        assertThat(reminderRunner.commitSenderAlert(senderAlertContext(), "alert", "body"))
                .isEmpty();
        assertThat(countSenderAlerts()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT sender_alert_pending FROM confirmable_notifications WHERE id = ?",
                Boolean.class, notificationId)).isFalse();
    }

    @Test
    @DisplayName("並行 claim でも送信者アラート通知行は1件だけ保存される")
    void concurrentSenderAlertClaimsInsertOneRow() throws Exception {
        seed(1, LocalDateTime.now().minusMinutes(10));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = executor.submit(() -> reminderRunner.commitSenderAlert(
                    senderAlertContext(), "alert", "body"));
            Future<?> second = executor.submit(() -> reminderRunner.commitSenderAlert(
                    senderAlertContext(), "alert", "body"));
            first.get();
            second.get();
        } finally {
            executor.shutdownNow();
        }
        assertThat(countSenderAlerts()).isEqualTo(1);
    }

    @Test
    @DisplayName("legacy/default false の確認通知は送信者アラートを作らない")
    void legacyDefaultFalseDoesNotCreateSenderAlert() {
        seed(1, LocalDateTime.now().minusMinutes(10));
        jdbc.update("UPDATE confirmable_notifications SET sender_alert_pending = false WHERE id = ?", notificationId);

        assertThat(reminderRunner.commitSenderAlert(senderAlertContext(), "alert", "body"))
                .isEmpty();
        assertThat(countSenderAlerts()).isZero();
    }

    @Test
    @DisplayName("送信者アラートINSERT失敗時はclaimもrollbackされ、次回に1回だけ再送できる")
    void senderAlertInsertFailureRollsBackClaimAndAllowsRetry() {
        seed(1, LocalDateTime.now().minusMinutes(10));

        assertThatThrownBy(() -> reminderRunner.commitSenderAlert(
                senderAlertContext(), "alert", "あ".repeat(1001))).isInstanceOf(Exception.class);
        assertThat(countSenderAlerts()).isZero();
        assertThat(jdbc.queryForObject("SELECT sender_alert_pending FROM confirmable_notifications WHERE id = ?",
                Boolean.class, notificationId)).isTrue();

        assertThat(reminderRunner.commitSenderAlert(senderAlertContext(), "alert", "body"))
                .isPresent();
        assertThat(countSenderAlerts()).isEqualTo(1);
    }

    @Test
    @DisplayName("CMP-260925-0905: runBatch 経由（スケジューラと同じ入口）で未確認者にリマインドが実際に送られる"
            + "（トランザクション境界外の遅延読み込みで失敗しない）")
    void runBatchActuallySendsReminders() {
        List<Long> userIds = seed(3, LocalDateTime.now().minusMinutes(10));

        reminderBatchService.runBatch();

        // 通知行は送信済み記録と同じトランザクションで作成される（非同期の配信プールに依存しない）ため、
        // runBatch が戻った時点で受信箱に存在する。
        assertThat(countReminderNotifications()).as("受信箱に作られたリマインド通知の数").isEqualTo(userIds.size());
        assertThat(countSentRecipients()).as("送信済みとして記録された受信者数").isEqualTo(userIds.size());

        deleteReminderNotifications();
    }

    @Test
    @DisplayName("CMP-260925-0905: 受信者1人の保存が DB 例外で失敗しても、残りの受信者の通知と送信済み記録は"
            + "コミットされ、失敗した受信者にはコミット前の通知が出ない")
    void oneRecipientFailureDoesNotRollBackOthers() {
        LocalDateTime past = LocalDateTime.now().minusMinutes(10);
        List<Long> userIds = seed(3, past);
        // 送信者アラートも猶予期間を超えた状態で、受信者側の失敗との独立性を検証する。
        jdbc.update("UPDATE confirmable_notifications SET created_at = ? WHERE id = ?",
                ConfirmableFanoutFixture.toUtcColumnValue(past), notificationId);
        List<ConfirmableNotificationRecipientEntity> recipients =
                recipientRepository.findByConfirmableNotificationId(notificationId);
        Long failingRecipientId = recipients.get(0).getId();
        Long failingUserId = recipients.get(0).getUser().getId();
        String failingToken = recipients.get(0).getConfirmToken();

        // 特定の1行だけ「送信済み」を書けない CHECK 制約で、実 DB の例外を再現する（TRIGGER は権限不足で作れない）。
        jdbc.execute("ALTER TABLE confirmable_notification_recipients ADD CONSTRAINT chk_cmp0905_fail "
                + "CHECK (first_reminder_sent_at IS NULL OR confirm_token <> '" + failingToken + "')");
        try {
            reminderBatchService.runBatch();

            assertThat(countReminderNotifications()).as("失敗した1人を除く受信者の通知行がコミットされる")
                    .isEqualTo(userIds.size() - 1);
            assertThat(countSentRecipients()).as("失敗した1人を除く受信者の送信済み記録がコミットされる")
                    .isEqualTo(userIds.size() - 1);
            Integer failedUserNotifications = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM notifications WHERE source_type = 'CONFIRMABLE_NOTIFICATION' "
                            + "AND source_id = ? AND user_id = ? "
                            + "AND notification_type = 'CONFIRMABLE_NOTIFICATION_REMINDER_1'",
                    Integer.class, notificationId, failingUserId);
            assertThat(failedUserNotifications).as("コミットされなかった受信者にはリマインド通知が作られない").isZero();
            assertThat(countSenderAlerts()).as("受信者の失敗とは独立して送信者アラートは確定する").isEqualTo(1);
        } finally {
            jdbc.execute("ALTER TABLE confirmable_notification_recipients DROP CHECK chk_cmp0905_fail");
            deleteReminderNotifications();
        }
    }
}
