package com.mannschaft.app.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.service.ChatScheduledMessageBatchService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.CommitSaboteurConfig;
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
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHandler;
import org.springframework.messaging.SubscribableChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongPredicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 名無しさん第1弾（CMP-261222-2300）試練: チャットの WebSocket 配信とトランザクションの順序（red 先行）。
 *
 * <p>正本: {@code .claude/campaigns/2026-12-24-nanashi-gungi.md} 改訂2 N2・改訂3 N6〜N9（AC14・AC15・AC16・AC17・AC18・AC22）。</p>
 *
 * <h3>なぜ実トランザクションで数えるか</h3>
 * <p>Mockito で配信部品を差し替えたり messagingTemplate へ直接送ったりする試験は、配信が「コミットの後」に起きる
 * ことの証明にならない（改訂3 試練節）。本 IT はクラスに {@code @Transactional} を付けず、実 HTTP 相当の MockMvc で
 * 送信・編集・削除・リアクションを実コミットさせ、STOMP の {@code brokerChannel} に購読者を足して配信を数える。
 * 配信を受けた瞬間に<b>別接続</b>から DB を読み、その配信が指す変更が既にコミット済みかを記録する
 * （コミット前の配信は別接続から見えない）。</p>
 *
 * <p>ロールバックの注入は既存の {@link CommitSaboteurConfig}（BEFORE_COMMIT で例外）を使う。問い合わせチャンネルへの
 * 送信は同じトランザクション内で {@code InquiryReceivedEvent} を発行するため、そこを注入点にする。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Import(CommitSaboteurConfig.class)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("名無しさん第1弾 試練: チャット配信はコミット後・ロールバックで配信しない（CMP-261222-2300）")
class ChatNanashiDeliveryTransactionIT extends AbstractMySqlIntegrationTest {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ChatScheduledMessageBatchService scheduledBatch;
    @Autowired private CommitSaboteurConfig.CommitSaboteur saboteur;
    @Autowired @Qualifier("brokerChannel") private SubscribableChannel brokerChannel;
    @Autowired private PlatformTransactionManager txManager;
    @PersistenceContext private EntityManager em;

    private final List<Delivery> deliveries = new CopyOnWriteArrayList<>();
    private final AtomicBoolean failNextDelivery = new AtomicBoolean(false);
    private MessageHandler recorder;

    private String nonce;
    private Long teamId;
    private Long ownerId;
    private Long memberId;
    private Long leftId;
    private Long channelId;
    private final List<Long> userIds = new ArrayList<>();
    private final List<Long> channelIds = new ArrayList<>();

    /** 受けた配信 1 件。committed は「受けた時点で別接続から変更が見えたか」。 */
    private record Delivery(String destination, String type, JsonNode data, boolean committed) {
    }

    /** 配信の種別ごとに「コミット済みか」を別接続で確かめる判定（引数はメッセージ ID）。 */
    private volatile LongPredicate committedProbe = id -> true;

    @BeforeEach
    void setUp() {
        nonce = UUID.randomUUID().toString().substring(0, 8);
        teamId = insertTeam();
        ownerId = user("owner");
        memberId = user("member");
        leftId = user("left");
        membership(ownerId);
        membership(memberId);
        membership(leftId);
        channelId = channel(false);

        recorder = message -> {
            String destination = SimpMessageHeaderAccessor.getDestination(message.getHeaders());
            if (destination == null || !destination.startsWith("/topic/channels/")) {
                return;
            }
            JsonNode payload = parse(message);
            JsonNode data = payload.path("data");
            long messageId = data.has("messageId") ? data.path("messageId").asLong() : data.path("id").asLong();
            boolean committed = probeInOtherConnection(messageId);
            deliveries.add(new Delivery(destination, payload.path("type").asText(), data, committed));
            if (failNextDelivery.compareAndSet(true, false)) {
                throw new IllegalStateException("配信失敗の注入（AC16/N8 検証用）");
            }
        };
        brokerChannel.subscribe(recorder);
    }

    @AfterEach
    void tearDown() {
        brokerChannel.unsubscribe(recorder);
        saboteur.disarm();
        SecurityContextHolder.clearContext();
        for (Long c : channelIds) {
            jdbc.update("DELETE FROM chat_message_reactions WHERE message_id IN "
                    + "(SELECT id FROM chat_messages WHERE channel_id = ?)", c);
            jdbc.update("DELETE FROM chat_messages WHERE channel_id = ?", c);
            jdbc.update("DELETE FROM chat_channel_members WHERE channel_id = ?", c);
            jdbc.update("DELETE FROM chat_channels WHERE id = ?", c);
        }
        for (Long u : userIds) {
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", u);
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", u);
            jdbc.update("DELETE FROM notifications WHERE user_id = ?", u);
            jdbc.update("DELETE FROM users WHERE id = ?", u);
        }
        jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
    }

    @Test
    @DisplayName("AC17: 新規送信の通知を受けた時点で、その発言はコミット済み（別接続から見える）")
    void AC17_新規送信の通知はコミット後() throws Exception {
        committedProbe = id -> count("SELECT COUNT(*) FROM chat_messages WHERE id = ?", id) == 1;
        JsonNode sent = send(channelId, memberId, "{\"body\":\"通知の順序\"}", 201);
        List<Delivery> created = of("MESSAGE_CREATED");
        assertThat(created).as("新規通知は 1 回").hasSize(1);
        assertThat(created.get(0).data().path("id").asLong()).isEqualTo(sent.path("id").asLong());
        assertThat(created.get(0).committed()).as("通知の時点で単件取得すれば確定済みの内容が取れる").isTrue();
    }

    @Test
    @DisplayName("AC17/N9: 編集・削除・リアクションの通知も、受けた時点で変更がコミット済み")
    void AC17_編集削除リアクションの通知はコミット後() throws Exception {
        Long messageId = send(channelId, memberId, "{\"body\":\"編集前\"}", 201).path("id").asLong();
        deliveries.clear();

        committedProbe = id -> count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND body = '編集後'", id) == 1;
        perform(patch("/api/v1/chat/messages/" + messageId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"body\":\"編集後\"}"), memberId, 200);
        committedProbe = id -> count("SELECT COUNT(*) FROM chat_message_reactions WHERE message_id = ?", id) == 1;
        perform(post("/api/v1/chat/messages/" + messageId + "/reactions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"emoji\":\"👍\"}"), ownerId, -1);
        committedProbe = id -> count(
                "SELECT COUNT(*) FROM chat_messages WHERE id = ? AND deleted_at IS NOT NULL", id) == 1;
        perform(delete("/api/v1/chat/messages/" + messageId), memberId, 204);

        for (String type : List.of("MESSAGE_UPDATED", "REACTION_UPDATED", "MESSAGE_DELETED")) {
            List<Delivery> got = of(type);
            assertThat(got).as("%s の通知は 1 回", type).hasSize(1);
            assertThat(got.get(0).committed()).as("%s の通知はコミット後", type).isTrue();
        }
    }

    @Test
    @DisplayName("AC18: トランザクションがロールバックしたとき、新規送信の成功通知は配信されない")
    void AC18_ロールバック時は配信しない() throws Exception {
        Long inquiry = channel(true);
        committedProbe = id -> count("SELECT COUNT(*) FROM chat_messages WHERE id = ?", id) == 1;
        saboteur.arm("InquiryReceivedEvent");
        as(memberId);
        MockHttpServletResponse res = mockMvc.perform(post("/api/v1/chat/channels/" + inquiry + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"巻き戻される問い合わせ\"}"))
                .andReturn().getResponse();
        assertThat(saboteur.tripped()).as("BEFORE_COMMIT 注入点に到達した").isPositive();
        assertThat(res.getStatus()).as("ロールバックした送信は成功にならない").isGreaterThanOrEqualTo(400);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE channel_id = ?", inquiry)).isZero();
        assertThat(deliveriesTo(inquiry)).as("ロールバックした送信の通知は 0 件").isEmpty();
    }

    @Test
    @DisplayName("AC22: 未来日時の予約登録ではコミット後も新規通知が届かず、予約時刻到来後の確定で一度だけ届く")
    void AC22_予約は確定時に一度だけ配信() throws Exception {
        String future = LocalDateTime.now().plusDays(1).format(ISO);
        Long messageId = send(channelId, memberId,
                "{\"body\":\"予約の発言\",\"scheduledAt\":\"" + future + "\"}", 201).path("id").asLong();
        assertThat(of("MESSAGE_CREATED")).as("予約登録のコミット後に新規通知は届かない").isEmpty();

        // 生 SQL は格納基準（hibernate.jdbc.time_zone=UTC）の UTC 壁時計で書く。JVM 既定（JST）で書くと
        // Hibernate からは 9 時間先の予約に見え、予約時刻が到来しない（チャット隊が試験の時差を是正）。
        jdbc.update("UPDATE chat_messages SET scheduled_at = ? WHERE id = ?",
                LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1), messageId);
        committedProbe = id -> count(
                "SELECT COUNT(*) FROM chat_messages WHERE id = ? AND scheduled_sent_at IS NOT NULL", id) == 1;
        scheduledBatch.processScheduledMessages();
        scheduledBatch.processScheduledMessages();

        List<Delivery> created = of("MESSAGE_CREATED");
        assertThat(created).as("確定後に一度だけ届く").hasSize(1);
        assertThat(created.get(0).committed()).as("送信済みの記録（scheduled_sent_at）を含むコミットの後に配信").isTrue();
    }

    @Test
    @DisplayName("AC14: 予約後に脱退した送り手の発言は、予約配信で名無しとして配信される")
    void AC14_予約配信の送り手が名無し() throws Exception {
        channelMember(channelId, leftId);
        Long messageId = insertScheduled(leftId, LocalDateTime.now().minusMinutes(1));
        jdbc.update("UPDATE memberships SET left_at = NOW() WHERE user_id = ? AND scope_type = 'TEAM' "
                + "AND scope_id = ?", leftId, teamId);
        scheduledBatch.processScheduledMessages();

        List<Delivery> created = of("MESSAGE_CREATED");
        assertThat(created).hasSize(1);
        JsonNode data = created.get(0).data();
        assertThat(data.path("id").asLong()).isEqualTo(messageId);
        assertThat(absent(data.path("senderId"))).as("配信の senderId は null: %s", data).isTrue();
        assertThat(absent(data.path("sender").path("id"))).as("配信の sender.id は null").isTrue();
        assertThat(data.path("sender").path("anonymous").asBoolean(false)).as("sender.anonymous=true").isTrue();
        assertThat(data.toString()).doesNotContain(name(leftId));
    }

    @Test
    @DisplayName("AC14: 第三者のリアクション追加の再配信に、名無しの人のリアクションの userId が載らない")
    void AC14_リアクション再配信に名無しのuserIdが載らない() throws Exception {
        Long messageId = send(channelId, memberId, "{\"body\":\"リアクション対象\"}", 201).path("id").asLong();
        jdbc.update("INSERT INTO chat_message_reactions (message_id, user_id, emoji, created_at) "
                + "VALUES (?, ?, '👀', NOW())", messageId, leftId);
        jdbc.update("UPDATE memberships SET left_at = NOW() WHERE user_id = ? AND scope_type = 'TEAM' "
                + "AND scope_id = ?", leftId, teamId);
        deliveries.clear();

        perform(post("/api/v1/chat/messages/" + messageId + "/reactions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"emoji\":\"👍\"}"), ownerId, -1);

        List<Delivery> updated = of("REACTION_UPDATED");
        assertThat(updated).hasSize(1);
        JsonNode reactions = updated.get(0).data().path("reactions");
        assertThat(reactions.size()).isEqualTo(2);
        for (JsonNode r : reactions) {
            if ("👀".equals(r.path("emoji").asText())) {
                assertThat(absent(r.path("userId"))).as("名無しの人のリアクションの userId は null: %s", r).isTrue();
            } else {
                assertThat(r.path("userId").asLong()).isEqualTo(ownerId);
            }
        }
    }

    @Test
    @DisplayName("AC15: 新規・更新の配信に閲覧者固有のフラグ（isMine/canEdit/canDelete）が載らない（回帰）")
    void AC15_配信に閲覧者固有フラグが無い() throws Exception {
        Long messageId = send(channelId, memberId, "{\"body\":\"配信の中身\"}", 201).path("id").asLong();
        perform(patch("/api/v1/chat/messages/" + messageId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"body\":\"配信の中身2\"}"), memberId, 200);
        for (String type : List.of("MESSAGE_CREATED", "MESSAGE_UPDATED")) {
            List<Delivery> got = of(type);
            assertThat(got).as(type).hasSize(1);
            JsonNode data = got.get(0).data();
            assertThat(data.has("isMine") || data.has("canEdit") || data.has("canDelete"))
                    .as("%s の配信は全員同一内容（閲覧者固有フラグなし）: %s", type, data).isFalse();
        }
    }

    @Test
    @DisplayName("AC16/N8: 予約配信の WebSocket 送出が失敗しても送信済みの記録は残り、次回バッチで二重配信しない")
    void AC16_配信失敗でも送信済みは取り消さず再配信しない() throws Exception {
        Long messageId = insertScheduled(memberId, LocalDateTime.now().minusMinutes(1));
        failNextDelivery.set(true);
        ChatScheduledMessageBatchService.DispatchResult first = scheduledBatch.dispatchDue(LocalDateTime.now());
        assertThat(first.confirmed()).as("確定件数").isGreaterThanOrEqualTo(1);
        assertThat(first.deliveryFailed()).as("送出の失敗は配信失敗件数に数える（確定件数とは別）").isEqualTo(1);

        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND scheduled_sent_at IS NOT NULL",
                messageId)).as("配信が失敗しても DB の送信済みの記録（scheduled_sent_at）は残る").isEqualTo(1);
        ChatScheduledMessageBatchService.DispatchResult second = scheduledBatch.dispatchDue(LocalDateTime.now());
        assertThat(second).as("次回バッチは確定済みを拾わない").isEqualTo(
                new ChatScheduledMessageBatchService.DispatchResult(0, 0));
        assertThat(of("MESSAGE_CREATED")).as("配信の試行は最初の 1 回だけ（次回バッチで二重配信しない）").hasSize(1);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private boolean probeInOtherConnection(long messageId) {
        LongPredicate probe = committedProbe;
        try {
            return CompletableFuture.supplyAsync(() -> probe.test(messageId)).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("別接続でのコミット確認に失敗", e);
        }
    }

    private JsonNode parse(Message<?> message) {
        try {
            Object payload = message.getPayload();
            String json = payload instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : payload.toString();
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException("配信の本文を読めない", e);
        }
    }

    private List<Delivery> of(String type) {
        String destination = "/topic/channels/" + channelId;
        return deliveries.stream().filter(d -> destination.equals(d.destination()) && type.equals(d.type())).toList();
    }

    private List<Delivery> deliveriesTo(Long channel) {
        String destination = "/topic/channels/" + channel;
        return deliveries.stream().filter(d -> destination.equals(d.destination())).toList();
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    private JsonNode send(Long channel, Long sender, String json, int expectedStatus) throws Exception {
        String body = perform(post("/api/v1/chat/channels/" + channel + "/messages")
                .contentType(MediaType.APPLICATION_JSON).content(json), sender, expectedStatus);
        return objectMapper.readTree(body).path("data");
    }

    /** expectedStatus が負なら 2xx であることだけを確かめる。 */
    private String perform(MockHttpServletRequestBuilder request, Long actor, int expectedStatus) throws Exception {
        as(actor);
        MockHttpServletResponse res = mockMvc.perform(request).andReturn().getResponse();
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        if (expectedStatus < 0) {
            assertThat(res.getStatus()).as("応答: %s", body).isBetween(200, 299);
        } else {
            assertThat(res.getStatus()).as("応答: %s", body).isEqualTo(expectedStatus);
        }
        return body;
    }

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private static boolean absent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }

    private <T> T inTx(java.util.function.Supplier<T> work) {
        return new TransactionTemplate(txManager).execute(status -> work.get());
    }

    private Long insertScheduled(Long sender, LocalDateTime scheduledAt) {
        return inTx(() -> {
            ChatMessageEntity entity = ChatMessageEntity.builder().channelId(channelId).senderId(sender)
                    .body("予約の発言").scheduledAt(scheduledAt).build();
            em.persist(entity);
            return entity.getId();
        });
    }

    private String name(Long userId) {
        return "名無CD" + userId + "-" + nonce;
    }

    private Long user(String label) {
        Long id = inTx(() -> {
            UserEntity entity = UserEntity.builder().email("nncd-" + label + "-" + UUID.randomUUID() + "@example.com")
                    .lastName("配信").firstName("試練").displayName("仮").status(UserEntity.UserStatus.ACTIVE)
                    .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build();
            em.persist(entity);
            em.flush();
            em.createNativeQuery("UPDATE users SET display_name = :n WHERE id = :id")
                    .setParameter("n", name(entity.getId())).setParameter("id", entity.getId()).executeUpdate();
            return entity.getId();
        });
        userIds.add(id);
        return id;
    }

    private void membership(Long userId) {
        inTx(() -> {
            MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            return null;
        });
    }

    private Long channel(boolean inquiry) {
        Long id = inTx(() -> {
            ChatChannelEntity entity = ChatChannelEntity.builder().channelType(ChannelType.TEAM_PUBLIC).teamId(teamId)
                    .name("名無し配信-" + nonce + (inquiry ? "-問い合わせ" : "")).isPrivate(false).createdBy(ownerId)
                    .isInquiryChannel(inquiry).build();
            em.persist(entity);
            return entity.getId();
        });
        channelIds.add(id);
        channelMember(id, ownerId);
        channelMember(id, memberId);
        return id;
    }

    private void channelMember(Long channel, Long userId) {
        inTx(() -> {
            em.persist(ChatChannelMemberEntity.builder().channelId(channel).userId(userId)
                    .role(userId.equals(ownerId) ? ChannelMemberRole.OWNER : ChannelMemberRole.MEMBER).build());
            return null;
        });
    }

    private Long insertTeam() {
        String slug = "nncd-" + UUID.randomUUID().toString().substring(0, 12);
        jdbc.update("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, created_at, "
                + "updated_at) VALUES ('名無し配信', 'PUBLIC', 1, 0, 0, ?, NOW(), NOW())", slug);
        return jdbc.queryForObject("SELECT id FROM teams WHERE slug = ?", Long.class, slug);
    }
}
