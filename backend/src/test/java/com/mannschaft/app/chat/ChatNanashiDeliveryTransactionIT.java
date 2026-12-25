package com.mannschaft.app.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.chat.service.ChatScheduledMessageBatchService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.CommitSaboteurConfig;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.annotation.AfterReturning;
import org.aspectj.lang.annotation.Aspect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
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
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongPredicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
@Import({CommitSaboteurConfig.class, ChatNanashiDeliveryTransactionIT.CommitFailureConfig.class})
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("名無しさん第1弾 試練: チャット配信はコミット後・ロールバックで配信しない（CMP-261222-2300）")
class ChatNanashiDeliveryTransactionIT extends AbstractMySqlIntegrationTest {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ChatScheduledMessageBatchService scheduledBatch;
    @Autowired private CommitSaboteurConfig.CommitSaboteur saboteur;
    @Autowired private CommitFailureInjector commitFailure;
    @Autowired private RacePauser racePauser;
    @Autowired private ClaimFailureInjector claimFailure;
    @Autowired @Qualifier("brokerChannel") private SubscribableChannel brokerChannel;
    @Autowired private PlatformTransactionManager txManager;
    @PersistenceContext private EntityManager em;

    private final List<Delivery> deliveries = new CopyOnWriteArrayList<>();
    private final AtomicBoolean failNextDelivery = new AtomicBoolean(false);
    private MessageHandler recorder;

    private static final String BATCH_NAME = "chat-scheduled-message-dispatch";

    private String nonce;
    /** この試験が書いたバッチ管理の行を見分ける（setUp 時点の最大 ID）。 */
    private long batchLogWatermark;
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
        Long maxLog = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM batch_job_logs", Long.class);
        batchLogWatermark = maxLog == null ? 0 : maxLog;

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
        commitFailure.disarm();
        racePauser.disarm();
        claimFailure.disarm();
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
        jdbc.update("DELETE FROM batch_job_logs WHERE id > ? AND job_name = ?", batchLogWatermark, BATCH_NAME);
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


    @Test
    @DisplayName("AC22/P1-1: 送信前の予約を編集しても更新通知は届かず、確定のときに編集後の本文で一度だけ届く")
    void AC22_送信前の予約の編集は配らず確定で編集後の本文を配る() throws Exception {
        String future = LocalDateTime.now().plusDays(1).format(ISO);
        Long messageId = send(channelId, memberId,
                "{\"body\":\"予約の編集前\",\"scheduledAt\":\"" + future + "\"}", 201).path("id").asLong();
        perform(patch("/api/v1/chat/messages/" + messageId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"body\":\"予約の編集後\"}"), memberId, 200);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND body = '予約の編集後'", messageId))
                .as("編集そのものはコミットされている").isEqualTo(1);
        assertThat(deliveriesTo(channelId)).as("送信前の予約の登録・編集では何も配らない（本文を予約時刻前に流さない）")
                .isEmpty();

        jdbc.update("UPDATE chat_messages SET scheduled_at = ? WHERE id = ?",
                LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1), messageId);
        committedProbe = id -> count(
                "SELECT COUNT(*) FROM chat_messages WHERE id = ? AND scheduled_sent_at IS NOT NULL", id) == 1;
        assertThat(scheduledBatch.processScheduledMessages()).as("確定件数").isGreaterThanOrEqualTo(1);

        assertThat(of("MESSAGE_UPDATED")).as("確定の前後を通じて更新通知は 0 件").isEmpty();
        List<Delivery> created = of("MESSAGE_CREATED");
        assertThat(created).as("確定で一度だけ届く").hasSize(1);
        assertThat(created.get(0).data().path("id").asLong()).isEqualTo(messageId);
        assertThat(created.get(0).data().path("content").path("body").asText())
                .as("確定の配信は編集後の本文").isEqualTo("予約の編集後");
    }

    @Test
    @DisplayName("AC22/P1-1: 送信前の予約を削除しても削除通知は届かず、予約時刻が来ても配らない")
    void AC22_送信前の予約の削除は配らない() throws Exception {
        String future = LocalDateTime.now().plusDays(1).format(ISO);
        Long messageId = send(channelId, memberId,
                "{\"body\":\"消す予約\",\"scheduledAt\":\"" + future + "\"}", 201).path("id").asLong();
        perform(delete("/api/v1/chat/messages/" + messageId), memberId, 204);
        jdbc.update("UPDATE chat_messages SET scheduled_at = ? WHERE id = ?",
                LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1), messageId);
        scheduledBatch.processScheduledMessages();

        assertThat(deliveriesTo(channelId)).as("送信前の予約の削除は配らず、削除済みは確定もしない").isEmpty();
    }

    @Test
    @DisplayName("AC18/N9: 編集のコミット直前に失敗したら、本文は戻り、通知は 0 件")
    void AC18_編集のロールバック() throws Exception {
        Long messageId = sendTwoAndPickFirst();
        commitFailure.arm(messageId);
        int status = status(patch("/api/v1/chat/messages/" + messageId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"body\":\"巻き戻る編集\"}"), memberId);
        assertThat(commitFailure.tripped()).as("コミット直前の注入点に到達した").isPositive();
        assertThat(status).as("ロールバックした編集は成功にならない").isGreaterThanOrEqualTo(400);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND body = '一通目'", messageId))
                .as("本文は編集前に戻る").isEqualTo(1);
        assertThat(deliveriesTo(channelId)).as("ロールバックした編集の通知は 0 件").isEmpty();
    }

    @Test
    @DisplayName("AC18/N9: 削除のコミット直前に失敗したら、削除は戻り、通知は 0 件")
    void AC18_削除のロールバック() throws Exception {
        Long messageId = sendTwoAndPickFirst();
        commitFailure.arm(messageId);
        int status = status(delete("/api/v1/chat/messages/" + messageId), memberId);
        assertThat(commitFailure.tripped()).as("コミット直前の注入点に到達した").isPositive();
        assertThat(status).as("ロールバックした削除は成功にならない").isGreaterThanOrEqualTo(400);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND deleted_at IS NULL", messageId))
                .as("削除は戻る").isEqualTo(1);
        assertThat(deliveriesTo(channelId)).as("ロールバックした削除の通知は 0 件").isEmpty();
    }

    @Test
    @DisplayName("AC18/N9: リアクション追加のコミット直前に失敗したら、リアクションは残らず、通知は 0 件")
    void AC18_リアクション追加のロールバック() throws Exception {
        Long messageId = sendTwoAndPickFirst();
        commitFailure.arm(messageId);
        int status = status(post("/api/v1/chat/messages/" + messageId + "/reactions")
                .contentType(MediaType.APPLICATION_JSON).content("{\"emoji\":\"👍\"}"), ownerId);
        assertThat(commitFailure.tripped()).as("コミット直前の注入点に到達した").isPositive();
        assertThat(status).as("ロールバックした追加は成功にならない").isGreaterThanOrEqualTo(400);
        assertThat(count("SELECT COUNT(*) FROM chat_message_reactions WHERE message_id = ?", messageId))
                .as("リアクションは残らない").isZero();
        assertThat(count("SELECT reaction_count FROM chat_messages WHERE id = ?", messageId))
                .as("件数も戻る").isZero();
        assertThat(deliveriesTo(channelId)).as("ロールバックした追加の通知は 0 件").isEmpty();
    }

    @Test
    @DisplayName("AC18/N9: リアクション削除のコミット直前に失敗したら、リアクションは残り、通知は 0 件")
    void AC18_リアクション削除のロールバック() throws Exception {
        Long messageId = sendTwoAndPickFirst();
        perform(post("/api/v1/chat/messages/" + messageId + "/reactions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"emoji\":\"👍\"}"), ownerId, -1);
        deliveries.clear();
        commitFailure.arm(messageId);
        int status = status(delete("/api/v1/chat/messages/" + messageId + "/reactions").param("emoji", "👍"), ownerId);
        assertThat(commitFailure.tripped()).as("コミット直前の注入点に到達した").isPositive();
        assertThat(status).as("ロールバックした削除は成功にならない").isGreaterThanOrEqualTo(400);
        assertThat(count("SELECT COUNT(*) FROM chat_message_reactions WHERE message_id = ? AND user_id = ?",
                messageId, ownerId)).as("リアクションは残る").isEqualTo(1);
        assertThat(count("SELECT reaction_count FROM chat_messages WHERE id = ?", messageId))
                .as("件数も戻る").isEqualTo(1);
        assertThat(deliveriesTo(channelId)).as("ロールバックした削除の通知は 0 件").isEmpty();
    }

    @Test
    @DisplayName("AC14: 第三者のリアクション削除の再配信にも、名無しの人のリアクションの userId が載らない")
    void AC14_リアクション削除の再配信に名無しのuserIdが載らない() throws Exception {
        Long messageId = send(channelId, memberId, "{\"body\":\"リアクション削除\"}", 201).path("id").asLong();
        perform(post("/api/v1/chat/messages/" + messageId + "/reactions").contentType(MediaType.APPLICATION_JSON)
                .content("{\"emoji\":\"👍\"}"), ownerId, -1);
        jdbc.update("INSERT INTO chat_message_reactions (message_id, user_id, emoji, created_at) "
                + "VALUES (?, ?, '👀', NOW())", messageId, leftId);
        jdbc.update("UPDATE memberships SET left_at = NOW() WHERE user_id = ? AND scope_type = 'TEAM' "
                + "AND scope_id = ?", leftId, teamId);
        deliveries.clear();

        perform(delete("/api/v1/chat/messages/" + messageId + "/reactions").param("emoji", "👍"), ownerId, 204);

        List<Delivery> updated = of("REACTION_UPDATED");
        assertThat(updated).as("削除の再配信は 1 回").hasSize(1);
        JsonNode reactions = updated.get(0).data().path("reactions");
        assertThat(reactions.size()).as("残るのは名無しの人のリアクションだけ").isEqualTo(1);
        assertThat(reactions.get(0).path("emoji").asText()).isEqualTo("👀");
        assertThat(absent(reactions.get(0).path("userId"))).as("名無しの人のリアクションの userId は null: %s",
                reactions.get(0)).isTrue();
        // 本文の文字列一致で見ると、日時や別の ID の数字に偶然含まれて誤って赤になる。userId の値だけを比べる
        assertThat(updated.get(0).data().findValues("userId")).as("どの userId にも名無しの人の ID が載らない")
                .noneMatch(v -> v.asLong() == leftId);
    }

    @Test
    @DisplayName("AC16/P2-1: 予約配信に失敗があれば、バッチ管理（BatchExecutionAspect）に失敗として記録され、送信済みは残り二重配信しない")
    void AC16_配信失敗はバッチ管理に失敗として記録される() throws Exception {
        Long messageId = insertScheduled(memberId, LocalDateTime.now().minusMinutes(1));
        failNextDelivery.set(true);

        assertThatThrownBy(() -> scheduledBatch.processScheduledMessages())
                .as("集計の後に送出する").isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("配信失敗=1件");

        List<java.util.Map<String, Object>> logs = batchLogs();
        assertThat(logs).as("バッチ管理の記録は 1 行").hasSize(1);
        assertThat(logs.get(0).get("status")).as("失敗として記録").isEqualTo("FAILED");
        assertThat(String.valueOf(logs.get(0).get("error_message"))).contains("配信失敗=1件");
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND scheduled_sent_at IS NOT NULL",
                messageId)).as("送信済みの記録は残る").isEqualTo(1);

        assertThat(scheduledBatch.processScheduledMessages()).as("次回は確定済みを拾わない").isZero();
        assertThat(of("MESSAGE_CREATED")).as("配信の試行は最初の 1 回だけ").hasSize(1);
    }

    @Test
    @DisplayName("AC16/AC22/P2-1（検分5回目）: 確定の途中で後の候補が失敗しても、先に確定した予約は一度だけ配り、失敗した予約は未確定のまま次回に確定・配信する")
    void AC16_確定の途中失敗でも確定済みは配り失敗分は次回に配る() throws Exception {
        Long first = insertScheduled(memberId, LocalDateTime.now().minusMinutes(1));
        Long second = insertScheduled(ownerId, LocalDateTime.now().minusMinutes(1));
        claimFailure.failClaimOf(second);

        assertThatThrownBy(() -> scheduledBatch.processScheduledMessages())
                .as("確定の失敗は集計の後に表へ出す").isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("確定=1件").hasMessageContaining("配信失敗=0件")
                .hasMessageContaining("確定失敗=1件");
        assertThat(claimFailure.tripped()).as("後の候補の確定で失敗を注入した").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND scheduled_sent_at IS NOT NULL", first))
                .as("先に確定した予約は送信済み").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND scheduled_sent_at IS NULL", second))
                .as("確定に失敗した予約は未確定のまま").isEqualTo(1);
        assertThat(of("MESSAGE_CREATED")).as("先に確定した予約は配られる")
                .extracting(d -> d.data().path("id").asLong()).containsExactly(first);
        List<java.util.Map<String, Object>> logs = batchLogs();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).get("status")).as("確定の失敗はバッチ管理に失敗として記録").isEqualTo("FAILED");

        assertThat(scheduledBatch.processScheduledMessages()).as("次回は未確定の予約だけを確定する").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND scheduled_sent_at IS NOT NULL", second))
                .as("失敗した予約は次回に確定").isEqualTo(1);
        assertThat(of("MESSAGE_CREATED")).as("どちらも一度だけ配る（先に確定した分を二重に配らない）")
                .extracting(d -> d.data().path("id").asLong()).containsExactly(first, second);
    }

    @Test
    @DisplayName("AC16/P2-1（検分5回目）: 確定後の読み直しが失敗しても例外で集計を失わず、確定件数・配信失敗件数に数え、送信済みは残り二重配信しない")
    void AC16_確定後の読み直し失敗は配信失敗に数える() throws Exception {
        Long first = insertScheduled(memberId, LocalDateTime.now().minusMinutes(1));
        Long second = insertScheduled(ownerId, LocalDateTime.now().minusMinutes(1));
        claimFailure.failNextReload();

        assertThatThrownBy(() -> scheduledBatch.processScheduledMessages())
                .as("読み直せない分は配信失敗として集計の後に表へ出す").isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("確定=2件").hasMessageContaining("配信失敗=2件")
                .hasMessageContaining("確定失敗=0件");
        assertThat(claimFailure.tripped()).as("読み直しで失敗を注入した").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id IN (?, ?) AND scheduled_sent_at IS NOT NULL",
                first, second)).as("確定は取り消さない").isEqualTo(2);
        assertThat(of("MESSAGE_CREATED")).as("読み直せなかった分は配らない").isEmpty();

        assertThat(scheduledBatch.processScheduledMessages()).as("次回は確定済みを拾わない").isZero();
        assertThat(of("MESSAGE_CREATED")).as("二重配信しない").isEmpty();
    }

    @Test
    @DisplayName("AC16/P2-1: 予約配信が正常に終われば、バッチ管理に成功と確定件数が記録される")
    void AC16_正常時は確定件数がバッチ管理に記録される() throws Exception {
        insertScheduled(memberId, LocalDateTime.now().minusMinutes(1));
        insertScheduled(ownerId, LocalDateTime.now().minusMinutes(1));

        Integer confirmed = scheduledBatch.processScheduledMessages();

        assertThat(confirmed).as("確定件数（この試験の 2 件を含む）").isGreaterThanOrEqualTo(2);
        List<java.util.Map<String, Object>> logs = batchLogs();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).get("status")).isEqualTo("SUCCESS");
        assertThat(((Number) logs.get(0).get("processed_count")).intValue()).as("処理件数は確定件数")
                .isEqualTo(confirmed);
        assertThat(of("MESSAGE_CREATED")).hasSize(2);
    }

    @Test
    @DisplayName("AC22/P1-1: 予約の編集が未送信を読んだ後に確定が割り込もうとしても、送信済みは未送信に戻らず一度だけ配る")
    void AC22_予約確定は編集の途中に割り込まず二重配信しない() throws Exception {
        Long messageId = insertScheduled(memberId, LocalDateTime.now().minusMinutes(1));
        LocalDateTime now = LocalDateTime.now();

        // 編集のトランザクションが対象を読み込み、保存する直前で止める
        racePauser.arm(RacePauser.Point.BEFORE_MESSAGE_SAVE, messageId);
        CompletableFuture<String> edit = CompletableFuture.supplyAsync(() -> unchecked(() -> perform(
                patch("/api/v1/chat/messages/" + messageId).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"body\":\"割り込みの編集後\"}"), memberId, 200)));
        racePauser.awaitReached();
        // その間に予約確定を走らせる（同じ行の排他が無ければ、ここで確定がコミットされる）
        CompletableFuture<ChatScheduledMessageBatchService.DispatchResult> batch =
                CompletableFuture.supplyAsync(() -> scheduledBatch.dispatchDue(now));
        waitQuietly(batch);
        racePauser.release();
        edit.get(60, TimeUnit.SECONDS);
        batch.get(60, TimeUnit.SECONDS);
        // 次回のバッチ
        scheduledBatch.dispatchDue(LocalDateTime.now());

        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND scheduled_sent_at IS NOT NULL",
                messageId)).as("送信済みの記録は編集の保存で未送信に戻らない").isEqualTo(1);
        List<Delivery> created = of("MESSAGE_CREATED");
        assertThat(created).as("予約の発言は一度だけ配る（次回バッチで二重配信しない）").hasSize(1);
        assertThat(created.get(0).data().path("content").path("body").asText())
                .as("確定は編集のコミットを待つので、編集後の本文で配る").isEqualTo("割り込みの編集後");
        assertThat(of("MESSAGE_UPDATED")).as("確定より前に済んだ送信前の編集は配らない").isEmpty();
    }

    @Test
    @DisplayName("AC22/P1-1: 予約の削除の途中に確定が割り込もうとしても、配った発言の削除を知らせ漏らさない")
    void AC22_予約確定は削除の途中に割り込まない() throws Exception {
        Long messageId = insertScheduled(memberId, LocalDateTime.now().minusMinutes(1));
        LocalDateTime now = LocalDateTime.now();

        racePauser.arm(RacePauser.Point.BEFORE_MESSAGE_SAVE, messageId);
        CompletableFuture<String> remove = CompletableFuture.supplyAsync(() -> unchecked(() -> perform(
                delete("/api/v1/chat/messages/" + messageId), memberId, 204)));
        racePauser.awaitReached();
        CompletableFuture<ChatScheduledMessageBatchService.DispatchResult> batch =
                CompletableFuture.supplyAsync(() -> scheduledBatch.dispatchDue(now));
        waitQuietly(batch);
        racePauser.release();
        remove.get(60, TimeUnit.SECONDS);
        batch.get(60, TimeUnit.SECONDS);
        scheduledBatch.dispatchDue(LocalDateTime.now());

        assertThat(of("MESSAGE_DELETED")).as("配った予約の発言には、必ず削除の通知が続く（受け手の画面に残さない）")
                .hasSameSizeAs(of("MESSAGE_CREATED"));
        assertThat(of("MESSAGE_CREATED")).as("確定は削除のコミットを待ち、削除済みは配らない").isEmpty();
    }

    @Test
    @DisplayName("AC22/P1-1: 削除の受付の後・削除のトランザクションの前に確定したら、削除の通知を配る")
    void AC22_確定の後の削除は通知する() throws Exception {
        Long messageId = insertScheduled(memberId, LocalDateTime.now().minusMinutes(1));

        // 受付（Facade）が未送信の状態を読んだ後、削除のトランザクションに入る前で止める
        racePauser.arm(RacePauser.Point.BEFORE_DELETE_TX, messageId);
        CompletableFuture<String> remove = CompletableFuture.supplyAsync(() -> unchecked(() -> perform(
                delete("/api/v1/chat/messages/" + messageId), memberId, 204)));
        racePauser.awaitReached();
        scheduledBatch.dispatchDue(LocalDateTime.now());
        assertThat(of("MESSAGE_CREATED")).as("確定で一度配った").hasSize(1);
        racePauser.release();
        remove.get(60, TimeUnit.SECONDS);

        assertThat(of("MESSAGE_DELETED")).as("確定済みの発言の削除は通知する（受け手の画面に残さない）").hasSize(1);
        assertThat(of("MESSAGE_DELETED").get(0).data().path("id").asLong()).isEqualTo(messageId);
    }

    // ─────────────────────────────────────────────────────────────────────
    // Codex 検分4回目 P1-1: 編集・削除以外の経路の古いエンティティの保存が、確定済みの印を書き戻さない
    // ─────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("AC22/P1-1(4回目): ピン留めが未送信を読んだ後に確定がコミットしても、ピン留めの保存で未送信に戻らず二重配信しない")
    void AC22_ピン留めの保存は確定を書き戻さない() throws Exception {
        Long messageId = insertScheduled(memberId, LocalDateTime.now().minusMinutes(1));

        raceClaimAgainst(messageId, post("/api/v1/chat/messages/" + messageId + "/pin").param("pinned", "true"),
                memberId, -1);

        assertClaimKeptAndDeliveredOnce(messageId);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND is_pinned = 1", messageId))
                .as("ピン留め自体は保存される").isEqualTo(1);
    }

    @Test
    @DisplayName("AC22/P1-1(4回目): リアクションの追加と確定が競合しても、確定済みの印は残り二重配信しない")
    void AC22_リアクション追加の保存は確定を書き戻さない() throws Exception {
        Long messageId = insertScheduled(memberId, LocalDateTime.now().minusMinutes(1));

        raceClaimAgainst(messageId, post("/api/v1/chat/messages/" + messageId + "/reactions")
                .contentType(MediaType.APPLICATION_JSON).content("{\"emoji\":\"👍\"}"), memberId, -1);

        assertClaimKeptAndDeliveredOnce(messageId);
        assertThat(count("SELECT COUNT(*) FROM chat_message_reactions WHERE message_id = ?", messageId))
                .as("リアクション自体は保存される").isEqualTo(1);
    }

    @Test
    @DisplayName("AC22/P1-1(4回目): リアクションの削除が未送信を読んだ後に確定がコミットしても、削除の保存で未送信に戻らない")
    void AC22_リアクション削除の保存は確定を書き戻さない() throws Exception {
        Long messageId = insertScheduled(memberId, LocalDateTime.now().minusMinutes(1));
        jdbc.update("INSERT INTO chat_message_reactions (message_id, user_id, emoji, created_at) VALUES (?, ?, '👍', NOW())",
                messageId, memberId);
        jdbc.update("UPDATE chat_messages SET reaction_count = 1 WHERE id = ?", messageId);

        raceClaimAgainst(messageId, delete("/api/v1/chat/messages/" + messageId + "/reactions").param("emoji", "👍"),
                memberId, 204);

        assertClaimKeptAndDeliveredOnce(messageId);
        assertThat(count("SELECT COUNT(*) FROM chat_message_reactions WHERE message_id = ?", messageId))
                .as("リアクションの削除自体は保存される").isZero();
    }

    @Test
    @DisplayName("AC22/P1-1(4回目): 予約の親への返信の送信（親の返信数の増加）と確定が競合しても、親の確定済みの印は残る")
    void AC22_返信の送信で親の確定を書き戻さない() throws Exception {
        Long parentId = insertScheduled(memberId, LocalDateTime.now().minusMinutes(1));

        raceClaimAgainst(parentId, post("/api/v1/chat/channels/" + channelId + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"body\":\"返信\",\"parentId\":" + parentId + "}"), memberId, 201);

        assertClaimKeptAndDeliveredOnce(parentId);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND reply_count = 1", parentId))
                .as("親の返信数の増加自体は保存される").isEqualTo(1);
    }

    @Test
    @DisplayName("AC22/P1-1(4回目): 予約の親への返信の削除（親の返信数の減少）と確定が競合しても、親の確定済みの印は残る")
    void AC22_返信の削除で親の確定を書き戻さない() throws Exception {
        Long parentId = insertScheduled(memberId, LocalDateTime.now().minusMinutes(1));
        Long replyId = insertReply(memberId, parentId, null);

        // 削除は返信の行をロックし、親を通常の読み取りで取って保存する。親の保存の直前で止める
        raceClaimAgainst(parentId, delete("/api/v1/chat/messages/" + replyId), memberId, 204);

        assertClaimKeptAndDeliveredOnce(parentId);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND reply_count = 0", parentId))
                .as("親の返信数の減少自体は保存される").isEqualTo(1);
    }

    // ─────────────────────────────────────────────────────────────────────
    // Codex 検分4回目 P2-1: 予約の親子の確定と返信の削除で循環待ちにならない
    // ─────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("AC22/P2-1(4回目): 親子とも期限到来の予約で、返信の削除（子→親）と確定が競合してもデッドロックせず、整合が保たれる")
    void AC22_返信の削除と親子の確定はデッドロックしない() throws Exception {
        LocalDateTime due = LocalDateTime.now().minusMinutes(1);
        Long parentId = insertScheduled(memberId, due);
        Long replyId = insertReply(memberId, parentId, due);
        assertThat(parentId).as("親の ID は子より小さい（ID 昇順の確定は親から）").isLessThan(replyId);
        LocalDateTime now = LocalDateTime.now();

        // 返信の削除が子の行ロックを取り、子の保存の直前で止める（この後で親を更新する）
        racePauser.arm(RacePauser.Point.BEFORE_MESSAGE_SAVE, replyId);
        CompletableFuture<String> remove = CompletableFuture.supplyAsync(() -> unchecked(() -> perform(
                delete("/api/v1/chat/messages/" + replyId), memberId, 204)));
        racePauser.awaitReached();
        // その間に確定を走らせる（全件を 1 トランザクションで ID 昇順にロックすると、親を持ったまま子を待つ）
        CompletableFuture<ChatScheduledMessageBatchService.DispatchResult> batch =
                CompletableFuture.supplyAsync(() -> scheduledBatch.dispatchDue(now));
        waitQuietly(batch);
        racePauser.release();

        assertThat(remove.get(60, TimeUnit.SECONDS)).as("返信の削除はデッドロックで巻き戻らない").isNotNull();
        ChatScheduledMessageBatchService.DispatchResult result = batch.get(60, TimeUnit.SECONDS);
        assertThat(result.deliveryFailed()).as("確定はデッドロックで巻き戻らない").isZero();
        scheduledBatch.dispatchDue(LocalDateTime.now());

        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND scheduled_sent_at IS NOT NULL",
                parentId)).as("親は確定済み").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND reply_count = 0", parentId))
                .as("親の返信数は削除で減る").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND deleted_at IS NOT NULL", replyId))
                .as("返信は削除済み").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND scheduled_sent_at IS NOT NULL",
                replyId)).as("削除のコミットを待った確定は、削除済みの返信を確定しない").isZero();
        List<Delivery> created = of("MESSAGE_CREATED");
        assertThat(created).as("配るのは親だけ・一度だけ").hasSize(1);
        assertThat(created.get(0).data().path("id").asLong()).isEqualTo(parentId);
        assertThat(of("MESSAGE_DELETED")).as("送信前の予約の返信の削除は通知しない").isEmpty();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 確定が行ロックを待っている間に返らないことを許して、少しだけ待つ（排他が無ければこの間に終わる）。 */
    private static void waitQuietly(CompletableFuture<?> future) throws Exception {
        try {
            future.get(3, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException expectedWhileLocked) {
            // 行ロックの解放を待っている（排他が効いている）
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }

    /** 別スレッドで MockMvc を呼ぶ。そのスレッドに残した認証は終わったら消す。 */
    private static <T> T unchecked(ThrowingSupplier<T> work) {
        try {
            return work.get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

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

    /** 予約日時が到来した予約の発言について、指定の操作が対象を保存する直前で止め、その間に確定を走らせる。 */
    private void raceClaimAgainst(Long messageId, MockHttpServletRequestBuilder request, Long actor, int status)
            throws Exception {
        LocalDateTime now = LocalDateTime.now();
        racePauser.arm(RacePauser.Point.BEFORE_MESSAGE_SAVE, messageId);
        CompletableFuture<String> operation = CompletableFuture.supplyAsync(() -> unchecked(() ->
                perform(request, actor, status)));
        racePauser.awaitReached();
        // 操作は対象を通常の読み取りで読んだだけなので、確定は（外部キーの共有ロックを持つ経路でなければ）ここで
        // コミットまで進む。操作がロックを持つなら、そのコミットを待つ
        CompletableFuture<ChatScheduledMessageBatchService.DispatchResult> batch =
                CompletableFuture.supplyAsync(() -> scheduledBatch.dispatchDue(now));
        waitQuietly(batch);
        racePauser.release();
        operation.get(60, TimeUnit.SECONDS);
        batch.get(60, TimeUnit.SECONDS);
    }

    /** 確定済みの印が残り、次回のバッチが拾わず、配信が一度だけであること。 */
    private void assertClaimKeptAndDeliveredOnce(Long messageId) {
        assertThat(count("SELECT COUNT(*) FROM chat_messages WHERE id = ? AND scheduled_sent_at IS NOT NULL",
                messageId)).as("確定済みの印は、確定の前に読んだ古いエンティティの保存で未送信に戻らない").isEqualTo(1);
        scheduledBatch.dispatchDue(LocalDateTime.now());
        assertThat(of("MESSAGE_CREATED").stream().filter(d -> d.data().path("id").asLong() == messageId).count())
                .as("予約の発言は一度だけ配る（次回のバッチで二重配信しない）").isEqualTo(1);
    }

    /** 返信を 1 件入れ、親の返信数を 1 にする（scheduledAt が null なら通常の返信）。 */
    private Long insertReply(Long sender, Long parentId, LocalDateTime scheduledAt) {
        Long id = inTx(() -> {
            ChatMessageEntity entity = ChatMessageEntity.builder().channelId(channelId).senderId(sender)
                    .parentId(parentId).rootId(parentId).depth(1).body("予約への返信").scheduledAt(scheduledAt).build();
            em.persist(entity);
            return entity.getId();
        });
        jdbc.update("UPDATE chat_messages SET reply_count = 1 WHERE id = ?", parentId);
        return id;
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

    private List<java.util.Map<String, Object>> batchLogs() {
        return jdbc.queryForList("SELECT status, processed_count, error_message FROM batch_job_logs "
                + "WHERE id > ? AND job_name = ? ORDER BY id", batchLogWatermark, BATCH_NAME);
    }

    /** 2 件送って 1 件目を返す（最新でない発言にして、編集・削除の途中でプレビュー更新の照会を挟まない）。 */
    private Long sendTwoAndPickFirst() throws Exception {
        Long first = send(channelId, memberId, "{\"body\":\"一通目\"}", 201).path("id").asLong();
        send(channelId, memberId, "{\"body\":\"二通目\"}", 201);
        deliveries.clear();
        return first;
    }

    private int status(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        as(actor);
        return mockMvc.perform(request).andReturn().getResponse().getStatus();
    }

    /**
     * コミット直前の失敗の注入（AC18/N9）。編集・削除・リアクションの追加・削除は、どれも同じトランザクションの中で
     * 対象メッセージを {@link ChatMessageRepository#save} する（本文・削除日時・リアクション件数の更新）。その save の後に、
     * 同じトランザクションへ beforeCommit で例外を投げる同期を登録し、サービスの処理を最後まで済ませた後のコミットだけを
     * 失敗させる（{@link CommitSaboteurConfig} は送信のイベントを注入点にするので、イベントの無い編集・削除・リアクションに使えない）。
     */
    @Aspect
    static class CommitFailureInjector {
        private final AtomicReference<Long> armedMessageId = new AtomicReference<>();
        private final AtomicInteger tripped = new AtomicInteger();

        void arm(Long messageId) {
            tripped.set(0);
            armedMessageId.set(messageId);
        }

        void disarm() {
            armedMessageId.set(null);
        }

        int tripped() {
            return tripped.get();
        }

        @AfterReturning("execution(* org.springframework.data.repository.CrudRepository+.save(..)) "
                + "&& this(com.mannschaft.app.chat.repository.ChatMessageRepository)")
        public void afterSave(JoinPoint joinPoint) {
            Long armed = armedMessageId.get();
            Object entity = joinPoint.getArgs()[0];
            if (armed == null || !(entity instanceof ChatMessageEntity message) || !armed.equals(message.getId())
                    || !TransactionSynchronizationManager.isSynchronizationActive()) {
                return;
            }
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    tripped.incrementAndGet();
                    throw new IllegalStateException("コミット直前の失敗の注入（AC18/N9 検証用）: messageId=" + armed);
                }
            });
        }
    }

    /**
     * 予約確定と編集・削除の競合の注入（AC22/P1-1）。指定のメッセージについて、編集・削除のトランザクションが対象を
     * 保存する直前（{@link Point#BEFORE_MESSAGE_SAVE}）、または受付が対象を読んだ後で削除のトランザクションに入る前
     * （{@link Point#BEFORE_DELETE_TX}）で一度だけ止め、その間に予約確定を走らせる。トランザクションの外で止めるため、
     * トランザクションの助言より外側で動かす（最優先は ExposeInvocationInterceptor に譲る）。
     */
    @Aspect
    @org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 1)
    static class RacePauser {
        enum Point { BEFORE_MESSAGE_SAVE, BEFORE_DELETE_TX }

        private final AtomicReference<Point> armedPoint = new AtomicReference<>();
        private volatile Long armedMessageId;
        private volatile java.util.concurrent.CountDownLatch reached = new java.util.concurrent.CountDownLatch(0);
        private volatile java.util.concurrent.CountDownLatch released = new java.util.concurrent.CountDownLatch(0);

        void arm(Point point, Long messageId) {
            reached = new java.util.concurrent.CountDownLatch(1);
            released = new java.util.concurrent.CountDownLatch(1);
            armedMessageId = messageId;
            armedPoint.set(point);
        }

        void awaitReached() throws InterruptedException {
            assertThat(reached.await(60, TimeUnit.SECONDS)).as("競合の注入点に到達した").isTrue();
        }

        void release() {
            released.countDown();
        }

        void disarm() {
            armedPoint.set(null);
            released.countDown();
        }

        private void pauseIf(Point point, Long messageId) {
            if (messageId == null || !messageId.equals(armedMessageId) || !armedPoint.compareAndSet(point, null)) {
                return;
            }
            reached.countDown();
            try {
                released.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @org.aspectj.lang.annotation.Before("execution(* org.springframework.data.repository.CrudRepository+.save(..)) "
                + "&& this(com.mannschaft.app.chat.repository.ChatMessageRepository)")
        public void beforeSave(JoinPoint joinPoint) {
            if (joinPoint.getArgs()[0] instanceof ChatMessageEntity message) {
                pauseIf(Point.BEFORE_MESSAGE_SAVE, message.getId());
            }
        }

        @org.aspectj.lang.annotation.Before(
                "execution(* com.mannschaft.app.chat.service.ChatMessageService.deleteMessage(..)) && args(messageId, ..)")
        public void beforeDeleteTx(Long messageId) {
            pauseIf(Point.BEFORE_DELETE_TX, messageId);
        }
    }

    /**
     * 予約確定の途中失敗の注入（AC16/AC22、Codex 検分5回目 P2-1）。指定の予約の確定 UPDATE（ロック待ちの時間切れを模す）、
     * または確定後の読み直し（{@code findAllById}）で一度だけ例外を投げる。
     */
    @Aspect
    static class ClaimFailureInjector {
        private volatile Long failClaimId;
        private final AtomicBoolean failReload = new AtomicBoolean(false);
        private final AtomicInteger tripped = new AtomicInteger();

        void failClaimOf(Long messageId) {
            tripped.set(0);
            failClaimId = messageId;
        }

        void failNextReload() {
            tripped.set(0);
            failReload.set(true);
        }

        int tripped() {
            return tripped.get();
        }

        void disarm() {
            failClaimId = null;
            failReload.set(false);
        }

        @org.aspectj.lang.annotation.Before("execution(* com.mannschaft.app.chat.repository.ChatMessageRepository"
                + ".markScheduledSentIfDue(..)) && args(id, ..)")
        public void beforeClaim(Long id) {
            if (id != null && id.equals(failClaimId)) {
                failClaimId = null;
                tripped.incrementAndGet();
                throw new org.springframework.dao.CannotAcquireLockException("確定のロック待ち時間切れの注入: messageId=" + id);
            }
        }

        @org.aspectj.lang.annotation.Before("execution(* org.springframework.data.repository.CrudRepository+.findAllById(..)) "
                + "&& this(com.mannschaft.app.chat.repository.ChatMessageRepository)")
        public void beforeReload() {
            if (failReload.compareAndSet(true, false)) {
                tripped.incrementAndGet();
                throw new org.springframework.dao.DataAccessResourceFailureException("確定後の読み直しの失敗の注入");
            }
        }
    }

    @TestConfiguration
    static class CommitFailureConfig {
        @Bean
        ClaimFailureInjector claimFailureInjector() {
            return new ClaimFailureInjector();
        }

        @Bean
        CommitFailureInjector commitFailureInjector() {
            return new CommitFailureInjector();
        }

        @Bean
        RacePauser racePauser() {
            return new RacePauser();
        }
    }
}
