package com.mannschaft.app.inbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.gdpr.service.PersonalDataCollector;
import com.mannschaft.app.inbox.batch.InboxSnoozeRevivalBatchService;
import com.mannschaft.app.inbox.entity.InboxItemStateEntity;
import com.mannschaft.app.inbox.repository.InboxItemStateRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.mention.entity.MentionEntity;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import com.mannschaft.app.notification.confirmable.entity.UnconfirmedVisibility;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationService;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import com.mannschaft.app.scopefolder.repository.MyScopeFolderItemRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.support.AbstractMessageChannel;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261231-2120: 通知一覧のスヌーズを受信箱（{@code inbox_item_states}）に一本化した契約（実 MySQL・実 Bean）。
 *
 * <p>スヌーズは画面と同じ {@code POST /api/v1/inbox/snooze} で行い、通知一覧・件数・ホームの通知欄・「すべて既読」・
 * 個人データの出力・復帰バッチを、それぞれの公開 API（バッチは {@code run()}）で確かめる。知らせは WebSocket の
 * 送出（{@code brokerChannel} へ流れる {@code /user/{id}/queue/notifications}）を観測する。</p>
 *
 * <p>コミットされた行を別スレッドの配信が読むため {@code @Transactional} は付けず、作成した利用者の行だけを後始末で消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261231-2120: 通知一覧と受信箱のスヌーズの一本化")
class NotificationSnoozeUnifyIT extends AbstractMySqlIntegrationTest {

    private static final AtomicLong USER_IDS = new AtomicLong(926_123_100L);

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private NotificationRepository notificationRepository;
    @Autowired private MyScopeFolderItemRepository folderItemRepository;
    @Autowired private PersonalDataCollector personalDataCollector;
    @Autowired private InboxSnoozeRevivalBatchService revivalBatch;
    @Autowired private InboxItemStateRepository stateRepository;
    @Autowired private ConfirmableNotificationService confirmableNotificationService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired @Qualifier("brokerChannel") private AbstractMessageChannel brokerChannel;
    @Autowired @Qualifier("notification-dispatch-pool") private Executor dispatchPool;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private long userId;
    private long otherUserId;
    private Long teamId;
    private final List<JsonNode> delivered = new CopyOnWriteArrayList<>();
    private ChannelInterceptor observer;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        userId = USER_IDS.incrementAndGet();
        otherUserId = USER_IDS.incrementAndGet();
        tx.executeWithoutResult(t -> {
            MembershipTestHelper.insertActiveUser(em, userId);
            MembershipTestHelper.insertActiveUser(em, otherUserId);
            String name = "スヌーズ試練 " + UUID.randomUUID();
            em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                            + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                            + "CONCAT('snz-', LEFT(REPLACE(UUID(),'-',''),10)), NOW(), NOW())")
                    .setParameter("name", name).executeUpdate();
            teamId = ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                    .setParameter("name", name).getSingleResult()).longValue();
            MembershipTestHelper.insertMembership(em, userId,
                    com.mannschaft.app.membership.domain.ScopeType.TEAM, teamId, RoleKind.MEMBER);
        });
        String destination = "/user/" + userId + "/queue/notifications";
        observer = new ChannelInterceptor() {
            @Override
            public Message<?> preSend(Message<?> message, MessageChannel channel) {
                if (destination.equals(SimpMessageHeaderAccessor.getDestination(message.getHeaders()))) {
                    try {
                        delivered.add(message.getPayload() instanceof byte[] bytes
                                ? objectMapper.readTree(bytes) : objectMapper.valueToTree(message.getPayload()));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
                return message;
            }
        };
        brokerChannel.addInterceptor(observer);
    }

    @AfterEach
    void tearDown() {
        brokerChannel.removeInterceptor(observer);
        for (long id : List.of(userId, otherUserId)) {
            jdbc.update("DELETE FROM inbox_item_states WHERE user_id = ?", id);
            jdbc.update("DELETE FROM notifications WHERE user_id = ?", id);
            jdbc.update("DELETE FROM mentions WHERE mentioned_user_id = ?", id);
            jdbc.update("DELETE FROM my_scope_folder_items WHERE folder_id IN "
                    + "(SELECT id FROM my_scope_folders WHERE user_id = ?)", id);
            jdbc.update("DELETE FROM my_scope_folders WHERE user_id = ?", id);
            jdbc.update("DELETE FROM confirmable_notification_recipients WHERE user_id = ?", id);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", id);
            jdbc.update("DELETE FROM users WHERE id = ?", id);
        }
        jdbc.update("DELETE FROM confirmable_notifications WHERE scope_type = 'TEAM' AND scope_id = ?", teamId);
        jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
    }

    // ───────── AC-1・AC-2・AC-3: 隠す・数えない・戻す ─────────

    @Test
    @DisplayName("AC-1/AC-2: スヌーズ中の通知は、すべて・未読・フォルダ別・閉鎖時用の一覧と総件数、ベル・フォルダ別・ホームの件数に出ない")
    void スヌーズ中は一覧と件数に出ない() throws Exception {
        long folderId = createTeamFolder();
        long snoozed = notification("隠す通知");
        long kept = notification("残す通知");

        snooze(userId, snoozed, Instant.now().plus(Duration.ofHours(3)));

        assertIdsAndTotal("/api/v1/notifications?size=50", "$.data[*].id", "$.meta.total", kept);
        assertIdsAndTotal("/api/v1/notifications?size=50&is_read=false", "$.data[*].id", "$.meta.total", kept);
        assertIdsAndTotal("/api/v1/notifications?size=50&folderId=" + folderId + "&scopeType=TEAM",
                "$.data[*].id", "$.meta.total", kept);
        assertIdsAndTotal("/api/v1/notifications?size=50&is_read=false&folderId=" + folderId + "&scopeType=TEAM",
                "$.data[*].id", "$.meta.total", kept);

        var closed = Set.of(NotificationScopeType.COMMITTEE);
        var closedAll = notificationRepository.findByUserIdAndScopeTypeNotInOrderByCreatedAtDescIdDesc(
                userId, closed, PageRequest.of(0, 1));
        assertThat(closedAll.getTotalElements()).isEqualTo(1);
        assertThat(closedAll.getContent()).extracting(NotificationEntity::getId).containsExactly(kept);
        var closedUnread = notificationRepository.findByUserIdAndIsReadAndScopeTypeNotInOrderByCreatedAtDescIdDesc(
                userId, false, closed, PageRequest.of(0, 1));
        assertThat(closedUnread.getTotalElements()).isEqualTo(1);
        assertThat(closedUnread.getContent()).extracting(NotificationEntity::getId).containsExactly(kept);
        assertThat(notificationRepository.countByUserIdAndIsReadFalseAndScopeTypeNotIn(userId, closed)).isEqualTo(1);

        assertThat(unreadCount()).as("ベル").isEqualTo(1);
        assertThat(folderItemRepository.aggregateFolderUnreadCounts(userId, "TEAM"))
                .as("フォルダ別件数").singleElement()
                .satisfies(row -> assertThat(((Number) row[1]).longValue()).isEqualTo(1));
        assertIdsAndTotal("/api/v1/dashboard/notices?limit=50", "$.data.items[*].id", "$.data.meta.total_count", kept);
        assertIdsAndTotal("/api/v1/dashboard/notices?limit=50&isRead=false", "$.data.items[*].id",
                "$.data.meta.total_count", kept);
        String home = getBody("/api/v1/dashboard");
        assertThat(((Number) JsonPath.read(home, "$.data.notices.unread_count")).longValue()).isEqualTo(1);
        assertThat(((Number) JsonPath.read(home, "$.data.notices.total_count")).longValue()).isEqualTo(1);
        assertThat(longs(home, "$.data.notices.items[*].id")).containsExactly(kept);
        assertThat(JsonPath.<String>read(home, "$.data.greeting.summary")).contains("1件");
    }

    @Test
    @DisplayName("AC-1/AC-2: スヌーズ中のまま全件が隠れると、フォルダの件数は 0 件（フォルダの行は消えない）")
    void 全件が隠れてもフォルダは残る() throws Exception {
        createTeamFolder();
        snooze(userId, notification("唯一の通知"), Instant.now().plus(Duration.ofHours(3)));

        assertThat(folderItemRepository.aggregateFolderUnreadCounts(userId, "TEAM")).singleElement()
                .satisfies(row -> assertThat(((Number) row[1]).longValue()).isZero());
    }

    @Test
    @DisplayName("AC-3: 受信箱のスヌーズ中には出続け、受信箱で解除すると通知一覧へ戻る")
    void 受信箱のスヌーズ中に出続け解除で戻る() throws Exception {
        long id = notification("受信箱でスヌーズ");
        snooze(userId, id, Instant.now().plus(Duration.ofHours(3)));

        assertThat(listIds()).doesNotContain(id);
        assertThat(inboxIds("SNOOZED")).contains(id);
        assertThat(inboxIds("INBOX")).doesNotContain(id);

        mockMvc.perform(post("/api/v1/inbox/unsnooze").with(user(String.valueOf(userId))).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sourceType\":\"NOTIFICATION\",\"sourceId\":" + id + "}"))
                .andExpect(status().isOk());

        assertThat(listIds()).contains(id);
        assertThat(inboxIds("INBOX")).contains(id);
    }

    @Test
    @DisplayName("アーカイブだけの通知は、従来どおり通知一覧・件数に出る")
    void アーカイブ済みの扱いは変えない() throws Exception {
        long id = notification("保管した通知");
        mockMvc.perform(post("/api/v1/inbox/archive").with(user(String.valueOf(userId))).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sourceType\":\"NOTIFICATION\",\"sourceId\":" + id + "}"))
                .andExpect(status().isOk());

        assertThat(listIds()).contains(id);
        assertThat(unreadCount()).isEqualTo(1);
    }

    // ───────── AC-4: 時刻の境界 ─────────

    @Test
    @DisplayName("AC-4: 解除時刻の1分前は隠れ、時刻を過ぎると未読で一覧へ戻る（JST/UTC の9時間ずれが無い）")
    void 時刻の前後で隠れて戻る() throws Exception {
        long soon = notification("まもなく戻る通知");
        long later = notification("1分後に戻る通知");
        snooze(userId, later, Instant.now().plusSeconds(60));
        // 画面が送る形（UTC・Z 付き）で、数秒後の実時刻まで待って戻ることを確かめる
        snooze(userId, soon, Instant.now().plusSeconds(4));
        assertThat(listIds()).as("1分前・数秒前は隠れている").doesNotContain(soon, later);

        Instant deadline = Instant.now().plusSeconds(20);
        while (!listIds().contains(soon) && Instant.now().isBefore(deadline)) {
            Thread.sleep(200);
        }

        assertThat(unreadIds()).as("時刻を過ぎると未読で戻り、1分後のものはまだ隠れている")
                .contains(soon).doesNotContain(later);
        assertThat(unreadCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(6), snoozed_until) "
                + "FROM inbox_item_states WHERE user_id = ? AND source_id = ?", Long.class, userId, later))
                .as("格納値は UTC の壁時計").isBetween(0L, 60L);
    }

    // ───────── AC-5・AC-6・AC-11: 時刻が来たときの知らせ ─────────

    @Test
    @DisplayName("AC-5: 時刻が来たら元の題名・行き先で1回だけ知らせ、行は増えない。再スヌーズすれば次の時刻にまた1回")
    void 元の通知を1回だけ知らせる() throws Exception {
        long id = notification("元の題名", "/teams/x/schedules/9");
        snooze(userId, id, Instant.now().plus(Duration.ofHours(3)));
        runBatch();
        assertThat(delivered).as("時刻の前は知らせない").isEmpty();

        expire(id);
        runBatch();
        assertThat(delivered).singleElement().satisfies(payload -> {
            assertThat(payload.path("id").asLong()).isEqualTo(id);
            assertThat(payload.path("title").asText()).isEqualTo("元の題名");
            assertThat(payload.path("actionUrl").asText()).isEqualTo("/teams/x/schedules/9");
            assertThat(payload.path("isRead").asBoolean()).isFalse();
        });
        assertThat(notificationRows()).as("新しい通知の行は増えない").isEqualTo(1);

        runBatch();
        assertThat(delivered).as("2回目のバッチでは知らせない").hasSize(1);

        snooze(userId, id, Instant.now().plus(Duration.ofHours(3)));
        expire(id);
        runBatch();
        runBatch();
        assertThat(delivered).as("再スヌーズすれば次の時刻に1回").hasSize(2);
        assertThat(notificationRows()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-5: 時刻が来る前に通知の行が無くなっていれば、知らせずに完了する")
    void 行が無ければ知らせない() throws Exception {
        long id = notification("消える通知");
        snooze(userId, id, Instant.now().plus(Duration.ofHours(3)));
        jdbc.update("DELETE FROM notifications WHERE id = ?", id);
        expire(id);

        runBatch();

        assertThat(delivered).isEmpty();
        assertThat(notificationRows()).isZero();
        assertThat(pendingRevivals()).as("完了扱い（次のバッチで拾わない）").isZero();
    }

    @Test
    @DisplayName("AC-6: 既読の通知をスヌーズすると未読で戻って知らせ、スヌーズ中に既読になったものは知らせない")
    void 既読の扱い() throws Exception {
        long wasRead = notification("既読だった通知");
        long readWhileSnoozed = notification("スヌーズ中に用が済む通知");
        markRead(wasRead);
        snooze(userId, wasRead, Instant.now().plus(Duration.ofHours(3)));
        snooze(userId, readWhileSnoozed, Instant.now().plus(Duration.ofHours(3)));
        markRead(readWhileSnoozed);
        expire(wasRead);
        expire(readWhileSnoozed);

        runBatch();

        assertThat(delivered).extracting(p -> p.path("id").asLong()).containsExactly(wasRead);
        assertThat(unreadIds()).containsExactly(wasRead);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE id = ? AND read_at IS NULL",
                Long.class, wasRead)).isEqualTo(1);
        assertThat(pendingRevivals()).isZero();
    }

    @Test
    @DisplayName("AC-11: 501件が同時に期限になっても、1回のバッチで全件を1回ずつ知らせる")
    void 五百一件を1回で知らせる() throws Exception {
        tx.executeWithoutResult(t -> {
            for (int i = 0; i < 501; i++) {
                em.persist(notificationEntity(userId, "一斉 " + i, null, "SYSTEM", null, "SNOOZE_UNIFY_IT"));
            }
        });
        jdbc.update("INSERT INTO inbox_item_states (id, user_id, source_type, source_id, snoozed_until, created_at, "
                + "updated_at) SELECT UUID_TO_BIN(UUID()), user_id, 'NOTIFICATION', id, "
                + "UTC_TIMESTAMP(6) - INTERVAL 1 MINUTE, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6) "
                + "FROM notifications WHERE user_id = ?", userId);

        runBatch();

        assertThat(delivered).hasSize(501);
        assertThat(delivered.stream().map(p -> p.path("id").asLong()).distinct().count()).isEqualTo(501);
        assertThat(pendingRevivals()).isZero();
    }

    // ───────── AC-7・AC-8 ─────────

    @Test
    @DisplayName("AC-7: 「すべて既読」（閉鎖時用を含む）は、スヌーズ中の通知を既読にしない")
    void すべて既読はスヌーズ中を触らない() throws Exception {
        long snoozed = notification("スヌーズ中");
        long visible = notification("見えている");
        snooze(userId, snoozed, Instant.now().plus(Duration.ofHours(3)));

        Integer closedCount = tx.execute(t -> notificationRepository.markAllAsReadByUserIdExcludingScopeTypes(
                userId, Set.of(NotificationScopeType.COMMITTEE)));
        assertThat(closedCount).isEqualTo(1);
        jdbc.update("UPDATE notifications SET is_read = 0, read_at = NULL WHERE id = ?", visible);
        mockMvc.perform(post("/api/v1/notifications/read-all").with(user(String.valueOf(userId))).with(csrf()))
                .andExpect(status().isOk());

        assertThat(isRead(visible)).isTrue();
        assertThat(isRead(snoozed)).isFalse();
    }

    @Test
    @DisplayName("AC-8: 個人データの出力には、スヌーズ中の通知も含まれる")
    void 個人データの出力には含まれる() throws Exception {
        long snoozed = notification("出力に残る通知");
        snooze(userId, snoozed, Instant.now().plus(Duration.ofHours(3)));

        String exported = String.join("", personalDataCollector.collect(userId, Set.of("notifications")).values());

        assertThat(exported).contains("出力に残る通知");
    }

    // ───────── AC-9: 確認通知（受信箱で1枚に畳まれるもの） ─────────

    @Test
    @DisplayName("AC-9: 確認通知を通知一覧からスヌーズすると、受信箱でも隠れ、時刻が来たときの知らせは1回")
    void 確認通知は受信箱でも隠れ知らせは1回() throws Exception {
        Confirmable c = confirmable();
        long reminder = saveNotification(userId, "リマインド", "/r", "CONFIRMABLE_NOTIFICATION", c.parentId(),
                "CONFIRMABLE_NOTIFICATION_REMINDER_1");

        snooze(userId, c.notificationId(), Instant.now().plus(Duration.ofHours(3)));

        String inbox = getBody("/api/v1/inbox?state=INBOX&size=50");
        assertThat(JsonPath.<List<Object>>read(inbox, "$.data.items")).as("受信箱に残らない").isEmpty();
        String snoozedTab = getBody("/api/v1/inbox?state=SNOOZED&size=50");
        assertThat(JsonPath.<List<Object>>read(snoozedTab, "$.data.items")).as("スヌーズ中に1枚").hasSize(1);
        assertThat(listIds()).doesNotContain(c.notificationId(), reminder);

        jdbc.update("UPDATE inbox_item_states SET snoozed_until = UTC_TIMESTAMP(6) - INTERVAL 1 MINUTE "
                + "WHERE user_id = ?", userId);
        long rowsBefore = notificationRows();
        runBatch();
        runBatch();

        assertThat(delivered).extracting(p -> p.path("id").asLong()).containsExactly(c.notificationId());
        assertThat(notificationRows()).isEqualTo(rowsBefore);
        assertThat(listIds()).contains(c.notificationId(), reminder);
    }

    @Test
    @DisplayName("AC-9: 受信箱のカードから一括でスヌーズしても、知らせは二重にならない")
    void 受信箱の一括でも知らせは1回() throws Exception {
        Confirmable c = confirmable();
        String until = Instant.now().plus(Duration.ofHours(3)).toString();
        String response = mockMvc.perform(post("/api/v1/inbox/bulk").with(user(String.valueOf(userId))).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"SNOOZE\",\"snoozedUntil\":\"" + until + "\",\"items\":["
                                + "{\"sourceType\":\"CONFIRMABLE\",\"sourceId\":" + c.recipientId() + "},"
                                + "{\"sourceType\":\"NOTIFICATION\",\"sourceId\":" + c.notificationId() + "}]}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(((Number) JsonPath.read(response, "$.data.processed")).intValue()).isEqualTo(2);
        jdbc.update("UPDATE inbox_item_states SET snoozed_until = UTC_TIMESTAMP(6) - INTERVAL 1 MINUTE "
                + "WHERE user_id = ?", userId);

        runBatch();

        assertThat(delivered).extracting(p -> p.path("id").asLong()).containsExactly(c.notificationId());
    }

    @Test
    @DisplayName("AC-6/AC-9: スヌーズ中に確認した確認通知は、時刻が来ても知らせない")
    void スヌーズ中に確認した通知は知らせない() throws Exception {
        Confirmable c = confirmable();
        snooze(userId, c.notificationId(), Instant.now().plus(Duration.ofHours(3)));

        confirmableNotificationService.confirm(c.parentId(), userId);
        jdbc.update("UPDATE inbox_item_states SET snoozed_until = UTC_TIMESTAMP(6) - INTERVAL 1 MINUTE "
                + "WHERE user_id = ?", userId);
        runBatch();

        assertThat(delivered).isEmpty();
        assertThat(notificationRows()).isEqualTo(1);
        assertThat(pendingRevivals()).isZero();
    }

    // ───────── 保管済みの通知のスヌーズ（あとからのスヌーズを正とする） ─────────

    @Test
    @DisplayName("保管した通知を一覧からスヌーズすると、保管が解けて「スヌーズ中」に出て、時刻に未読で戻り 1 回知らせる")
    void 保管済みの通知のスヌーズ() throws Exception {
        long id = notification("保管してからスヌーズ");
        archive("NOTIFICATION", id);

        snooze(userId, id, Instant.now().plus(Duration.ofHours(3)));

        assertThat(inboxIds("SNOOZED")).containsExactly(id);
        assertThat(inboxIds("ARCHIVED")).isEmpty();
        assertThat(listIds()).doesNotContain(id);

        expireAll();
        runBatch();
        runBatch();

        assertThat(unreadIds()).contains(id);
        assertThat(inboxIds("INBOX")).containsExactly(id);
        assertThat(deliveredIds()).containsExactly(id);
    }

    @Test
    @DisplayName("カード丸ごと保管した確認通知を一覧からスヌーズすると、保管済みの相手も一緒に隠れ、知らせは 1 回")
    void カードごと保管した確認通知のスヌーズ() throws Exception {
        Confirmable c = confirmable();
        archive("CONFIRMABLE", c.recipientId());
        archive("NOTIFICATION", c.notificationId());

        snooze(userId, c.notificationId(), Instant.now().plus(Duration.ofHours(3)));

        assertSnoozedAsOneCardThenNotifiedOnce(c);
    }

    @Test
    @DisplayName("保管したカードを受信箱の一括操作でスヌーズしても同じ（相手も隠れ、知らせは 1 回）")
    void 保管したカードの一括スヌーズ() throws Exception {
        Confirmable c = confirmable();
        archive("CONFIRMABLE", c.recipientId());
        archive("NOTIFICATION", c.notificationId());

        bulkSnooze(c);

        assertSnoozedAsOneCardThenNotifiedOnce(c);
    }

    @Test
    @DisplayName("カードの片方だけが保管済みでも、一括操作で両方を選べば両方隠れ、知らせは 1 回")
    void 片方だけ保管したカードの一括スヌーズ() throws Exception {
        Confirmable c = confirmable();
        archive("NOTIFICATION", c.notificationId());

        bulkSnooze(c);

        assertSnoozedAsOneCardThenNotifiedOnce(c);
    }

    @Test
    @DisplayName("スヌーズしたあとに保管した通知は、時刻が来ても知らせない")
    void スヌーズ後に保管したら知らせない() throws Exception {
        long id = notification("スヌーズしてから保管");
        snooze(userId, id, Instant.now().plus(Duration.ofHours(3)));
        archive("NOTIFICATION", id);

        expireAll();
        runBatch();

        assertThat(delivered).isEmpty();
        assertThat(inboxIds("ARCHIVED")).containsExactly(id);
    }

    @Test
    @DisplayName("claimRevival: 1 回目だけ取れ、2 回目・未来へ再スヌーズした後・保管した後は取れない")
    void 復帰の確保は条件を満たす行を一度だけ() {
        LocalDateTime now = LocalDateTime.now();
        InboxItemStateEntity row = new InboxItemStateEntity();
        row.setUserId(userId);
        row.setSourceType(InboxSourceType.NOTIFICATION);
        row.setSourceId(notification("確保の対象"));
        row.setSnoozedUntil(now.minusMinutes(1));
        UUID id = stateRepository.saveAndFlush(row).getId();

        assertThat(stateRepository.claimRevival(id, userId, now)).as("1 回目").isEqualTo(1);
        assertThat(stateRepository.claimRevival(id, userId, now)).as("2 回目").isZero();

        updateState(id, now.plusHours(1), null);
        assertThat(stateRepository.claimRevival(id, userId, now)).as("未来へ再スヌーズした後").isZero();

        updateState(id, now.minusMinutes(1), now);
        assertThat(stateRepository.claimRevival(id, userId, now)).as("保管した後").isZero();

        updateState(id, now.minusMinutes(1), null);
        assertThat(stateRepository.claimRevival(id, otherUserId, now)).as("他人").isZero();
        assertThat(stateRepository.claimRevival(id, userId, now)).as("再び時刻が来たら取れる").isEqualTo(1);
    }

    // ───────── 知らせ役（通知以外をスヌーズしたとき） ─────────

    @Test
    @DisplayName("メンションをスヌーズすると相手の通知も隠れるが、知らせるのは従来どおり総称文の 1 回だけ")
    void 通知以外の対象は総称文で知らせる() throws Exception {
        long postId = 926_123_900L;
        Long mentionId = tx.execute(t -> {
            MentionEntity mention = MentionEntity.builder().mentionedUserId(userId).mentionedById(otherUserId)
                    .targetType("TIMELINE_POST").targetId(postId).contentSnippet("メンション").build();
            em.persist(mention);
            em.flush();
            return mention.getId();
        });
        long companion = saveNotification(userId, "投稿の通知", "/timeline/" + postId, "TIMELINE_POST", postId,
                "SNOOZE_UNIFY_IT");
        assertThat(inboxIds("INBOX")).as("1 枚に畳まれる").hasSize(1);

        snooze(userId, "MENTION", mentionId, Instant.now().plus(Duration.ofHours(3)));
        assertThat(listIds()).doesNotContain(companion);
        assertThat(inboxIds("INBOX")).isEmpty();

        expireAll();
        runBatch();
        runBatch();

        Long revival = jdbc.queryForObject("SELECT id FROM notifications WHERE user_id = ? "
                + "AND notification_type = 'INBOX_SNOOZE_REVIVAL'", Long.class, userId);
        assertThat(deliveredIds()).containsExactly(revival);
    }

    @Test
    @DisplayName("送信者を兼ねる受信者が確認通知をスヌーズしたら、送信者向けアラートではなく受信者向けの通知が知らせる")
    void 知らせ役は受信者向けの通知() throws Exception {
        Confirmable c = confirmable();
        senderAlert(c);

        snooze(userId, "CONFIRMABLE", c.recipientId(), Instant.now().plus(Duration.ofHours(3)));
        expireAll();
        runBatch();

        assertThat(deliveredIds()).containsExactly(c.notificationId());
    }

    @Test
    @DisplayName("送信者を兼ねる受信者がスヌーズ中に確認したら、送信者向けアラートが残っていても知らせない")
    void 確認後は送信者向けアラートでも知らせない() throws Exception {
        Confirmable c = confirmable();
        senderAlert(c);
        snooze(userId, "CONFIRMABLE", c.recipientId(), Instant.now().plus(Duration.ofHours(3)));

        confirmableNotificationService.confirm(c.parentId(), userId);
        expireAll();
        runBatch();

        assertThat(delivered).isEmpty();
    }

    // ───────── AC-10: 他人・廃止した入口 ─────────

    @Test
    @DisplayName("AC-10: 他人の通知はスヌーズできない（404）。既読の状態も変わらない")
    void 他人の通知は404() throws Exception {
        long id = notification("本人の通知");
        markRead(id);

        mockMvc.perform(post("/api/v1/inbox/snooze").with(user(String.valueOf(otherUserId))).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(snoozeBody(id, Instant.now().plus(Duration.ofHours(3)))))
                .andExpect(status().isNotFound());

        assertThat(isRead(id)).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inbox_item_states WHERE source_id = ? "
                + "AND source_type = 'NOTIFICATION'", Long.class, id)).isZero();
    }

    @Test
    @DisplayName("受信箱に効かない旧スヌーズ API は廃止されている")
    void 旧スヌーズAPIは無い() throws Exception {
        long id = notification("旧APIの対象");

        int status = mockMvc.perform(post("/api/v1/notifications/" + id + "/snooze")
                        .with(user(String.valueOf(userId))).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"snoozedUntil\":\"2099-01-01T00:00:00Z\"}"))
                .andReturn().getResponse().getStatus();

        assertThat(status).isIn(404, 405);
    }

    // ───────── ヘルパー ─────────

    private void archive(String sourceType, long id) throws Exception {
        mockMvc.perform(post("/api/v1/inbox/archive").with(user(String.valueOf(userId))).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sourceType\":\"" + sourceType + "\",\"sourceId\":" + id + "}"))
                .andExpect(status().isOk());
    }

    /** 受信箱のカードと同じく、畳まれた 2 件を並べて一括スヌーズする。 */
    private void bulkSnooze(Confirmable c) throws Exception {
        mockMvc.perform(post("/api/v1/inbox/bulk").with(user(String.valueOf(userId))).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"SNOOZE\",\"snoozedUntil\":\""
                                + Instant.now().plus(Duration.ofHours(3)) + "\",\"items\":["
                                + "{\"sourceType\":\"CONFIRMABLE\",\"sourceId\":" + c.recipientId() + "},"
                                + "{\"sourceType\":\"NOTIFICATION\",\"sourceId\":" + c.notificationId() + "}]}"))
                .andExpect(status().isOk());
    }

    private void assertSnoozedAsOneCardThenNotifiedOnce(Confirmable c) throws Exception {
        assertThat(inboxIds("SNOOZED")).as("スヌーズ中に 1 枚").hasSize(1);
        assertThat(inboxIds("INBOX")).isEmpty();
        assertThat(inboxIds("ARCHIVED")).isEmpty();
        assertThat(listIds()).doesNotContain(c.notificationId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inbox_item_states WHERE user_id = ? "
                + "AND archived_at IS NULL AND snoozed_until > UTC_TIMESTAMP(6)", Long.class, userId))
                .as("2 件とも隠れている").isEqualTo(2);

        expireAll();
        runBatch();
        runBatch();

        assertThat(deliveredIds()).containsExactly(c.notificationId());
        assertThat(unreadIds()).contains(c.notificationId());
    }

    /** 送信者向けの未確認アラート（{@code ConfirmableNotificationReminderRunner} が作る行と同じ種別・優先度）。 */
    private void senderAlert(Confirmable c) {
        jdbc.update("INSERT INTO notifications (user_id, notification_type, priority, title, body, source_type, "
                + "source_id, scope_type, scope_id, action_url, is_read, created_at) VALUES (?, "
                + "'CONFIRMABLE_NOTIFICATION_SENDER_ALERT', 'HIGH', '未確認者がいます', '本文', "
                + "'CONFIRMABLE_NOTIFICATION', ?, 'TEAM', ?, '/sent', 0, UTC_TIMESTAMP())",
                userId, c.parentId(), teamId);
    }

    /** 本人のスヌーズをすべて時刻が来たことにする（格納値は UTC の壁時計）。 */
    private void expireAll() {
        assertThat(jdbc.update("UPDATE inbox_item_states SET snoozed_until = UTC_TIMESTAMP(6) - INTERVAL 1 MINUTE "
                + "WHERE user_id = ?", userId)).isPositive();
    }

    private void updateState(UUID id, LocalDateTime snoozedUntil, LocalDateTime archivedAt) {
        InboxItemStateEntity row = stateRepository.findById(id).orElseThrow();
        row.setSnoozedUntil(snoozedUntil);
        row.setArchivedAt(archivedAt);
        row.setSnoozeNotifiedAt(null);
        stateRepository.saveAndFlush(row);
    }

    private List<Long> deliveredIds() {
        return delivered.stream().map(p -> p.path("id").asLong()).toList();
    }

    private record Confirmable(long parentId, long recipientId, long notificationId) {
    }

    /** 確認通知の配信と同じ 2 行（受信者行・通知の行）を置く。 */
    private Confirmable confirmable() {
        return tx.execute(t -> {
            ConfirmableNotificationEntity parent = ConfirmableNotificationEntity.builder()
                    .scopeType(com.mannschaft.app.membership.ScopeType.TEAM).scopeId(teamId)
                    .title("確認のお願い").body("本文").priority(ConfirmableNotificationPriority.NORMAL)
                    .status(ConfirmableNotificationStatus.ACTIVE)
                    .unconfirmedVisibility(UnconfirmedVisibility.CREATOR_AND_ADMIN).totalRecipientCount(1).build();
            em.persist(parent);
            ConfirmableNotificationRecipientEntity recipient = ConfirmableNotificationRecipientEntity.builder()
                    .confirmableNotification(parent).user(em.getReference(UserEntity.class, userId))
                    .confirmToken(UUID.randomUUID().toString()).isConfirmed(false).build();
            em.persist(recipient);
            NotificationEntity row = notificationEntity(userId, "確認のお願い", "/confirmations/" + parent.getId(),
                    "CONFIRMABLE_NOTIFICATION", parent.getId(), "CONFIRMABLE_NOTIFICATION");
            em.persist(row);
            em.flush();
            return new Confirmable(parent.getId(), recipient.getId(), row.getId());
        });
    }

    private long createTeamFolder() {
        jdbc.update("INSERT INTO my_scope_folders (user_id, scope_type, name, sort_order, is_default, created_at, updated_at) "
                + "VALUES (?, 'TEAM', 'スヌーズ試練', 0, 0, UTC_TIMESTAMP(), UTC_TIMESTAMP())", userId);
        Long folderId = jdbc.queryForObject("SELECT id FROM my_scope_folders WHERE user_id = ?", Long.class, userId);
        jdbc.update("INSERT INTO my_scope_folder_items (folder_id, scope_id, sort_order, assigned_via, created_at) "
                + "VALUES (?, ?, 0, 'MANUAL', UTC_TIMESTAMP())", folderId, teamId);
        return folderId;
    }

    private long notification(String title) {
        return notification(title, null);
    }

    private long notification(String title, String actionUrl) {
        return saveNotification(userId, title, actionUrl, "SYSTEM", null, "SNOOZE_UNIFY_IT");
    }

    private long saveNotification(long owner, String title, String actionUrl, String sourceType, Long sourceId,
                                  String type) {
        return notificationRepository.saveAndFlush(
                notificationEntity(owner, title, actionUrl, sourceType, sourceId, type)).getId();
    }

    private NotificationEntity notificationEntity(long owner, String title, String actionUrl, String sourceType,
                                                  Long sourceId, String type) {
        return NotificationEntity.builder().userId(owner).notificationType(type)
                .priority(NotificationPriority.NORMAL).title(title).body("本文").sourceType(sourceType)
                .sourceId(sourceId).scopeType(NotificationScopeType.TEAM).scopeId(teamId).actionUrl(actionUrl)
                .isRead(false).build();
    }

    private static String snoozeBody(long id, Instant until) {
        return snoozeBody("NOTIFICATION", id, until);
    }

    private static String snoozeBody(String sourceType, long id, Instant until) {
        return "{\"sourceType\":\"" + sourceType + "\",\"sourceId\":" + id + ",\"snoozedUntil\":\""
                + OffsetDateTime.ofInstant(until, ZoneOffset.UTC) + "\"}";
    }

    private void snooze(long actor, long id, Instant until) throws Exception {
        snooze(actor, "NOTIFICATION", id, until);
    }

    private void snooze(long actor, String sourceType, long id, Instant until) throws Exception {
        mockMvc.perform(post("/api/v1/inbox/snooze").with(user(String.valueOf(actor))).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(snoozeBody(sourceType, id, until)))
                .andExpect(status().isOk());
    }

    /** 時刻が来たことにする（格納値は UTC の壁時計）。 */
    private void expire(long id) {
        assertThat(jdbc.update("UPDATE inbox_item_states SET snoozed_until = UTC_TIMESTAMP(6) - INTERVAL 1 MINUTE "
                + "WHERE user_id = ? AND source_type = 'NOTIFICATION' AND source_id = ?", userId, id)).isEqualTo(1);
    }

    /** バッチを 1 回流し、非同期の配信が終わるまで待つ。 */
    private void runBatch() throws InterruptedException {
        revivalBatch.run();
        var pool = ((ThreadPoolTaskExecutor) dispatchPool).getThreadPoolExecutor();
        Instant deadline = Instant.now().plusSeconds(60);
        while ((pool.getActiveCount() > 0 || !pool.getQueue().isEmpty()) && Instant.now().isBefore(deadline)) {
            Thread.sleep(20);
        }
        assertThat(pool.getActiveCount()).as("配信が終わっている").isZero();
    }

    private long pendingRevivals() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM inbox_item_states WHERE user_id = ? "
                + "AND snoozed_until <= UTC_TIMESTAMP(6) AND snooze_notified_at IS NULL", Long.class, userId);
    }

    private long notificationRows() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id = ?", Long.class, userId);
    }

    private void markRead(long id) {
        jdbc.update("UPDATE notifications SET is_read = 1, read_at = UTC_TIMESTAMP() WHERE id = ?", id);
    }

    private boolean isRead(long id) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject("SELECT is_read FROM notifications WHERE id = ?", Boolean.class, id));
    }

    private long unreadCount() throws Exception {
        return ((Number) JsonPath.read(getBody("/api/v1/notifications/unread-count"), "$.data.unreadCount"))
                .longValue();
    }

    private List<Long> listIds() throws Exception {
        return longs(getBody("/api/v1/notifications?size=100"), "$.data[*].id");
    }

    private List<Long> unreadIds() throws Exception {
        return longs(getBody("/api/v1/notifications?size=100&is_read=false"), "$.data[*].id");
    }

    private List<Long> inboxIds(String state) throws Exception {
        return longs(getBody("/api/v1/inbox?size=50&state=" + state), "$.data.items[*].sourceId");
    }

    private void assertIdsAndTotal(String url, String idsPath, String totalPath, Long... expected) throws Exception {
        String body = getBody(url);
        assertThat(longs(body, idsPath)).as(url).containsExactly(expected);
        assertThat(((Number) JsonPath.read(body, totalPath)).longValue()).as(url + " の総件数")
                .isEqualTo(expected.length);
    }

    private String getBody(String url) throws Exception {
        return mockMvc.perform(get(url).with(user(String.valueOf(userId)))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static List<Long> longs(String body, String path) {
        return JsonPath.<List<Number>>read(body, path).stream().map(Number::longValue).toList();
    }
}
