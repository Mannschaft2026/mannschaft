package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.dto.ChangeRoleRequest;
import com.mannschaft.app.chat.dto.ChannelSettingsRequest;
import com.mannschaft.app.chat.dto.SendMessageRequest;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.support.AbstractMessageChannel;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261113-0111 AC-3/4: 秒精度境界と削除の実トランザクション契約。
 * 共通の専用MySQL Testcontainerのみを使用し、実業務Beanを呼ぶ。fixtureは明示commitし所有行を清掃する。
 * 通知は購読者の有無に依存しないSimpMessagingTemplateの実送信チャネル入口で観測する。
 * 外側の自動rollbackは使わず、削除のrollbackと確定を別TXで読み直す。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261113-0111 同秒境界・削除commit/rollback契約")
class ChatUnreadBoundaryTransactionContractIT extends AbstractMySqlIntegrationTest {
    private static final Long SENDER = 978_101L;
    private static final Long READER = 978_102L;
    @Autowired private ChatMessageService messages;
    @Autowired private ChatMemberService members;
    @Autowired private ChatChannelRepository channels;
    @Autowired private ChatChannelMemberRepository membership;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private EntityManager em;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private SimpMessagingTemplate messaging;
    private Long channelId;
    private boolean ownsMarker;
    private AbstractMessageChannel observedChannel;
    private ChannelInterceptor interceptor;

    private <T> T tx(Supplier<T> body) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template.execute(status -> body.get());
    }

    @BeforeEach
    void 専用コンテナに所有fixtureを確定する() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("mannschaft_test");
        // markerは製品の確定DDL。作成や共有DBへの接続は行わない。
        if (jdbc.queryForObject("SELECT COUNT(*) FROM chat_unread_cutover", Integer.class) == 0) {
            jdbc.update("INSERT INTO chat_unread_cutover (id, legacy_message_id_limit) VALUES (1, 0)");
            ownsMarker = true;
        }
        tx(() -> {
            channelId = channels.save(ChatChannelEntity.builder().channelType(ChannelType.TEAM_PUBLIC)
                    .createdBy(SENDER).name("同秒境界契約").build()).getId();
            membership.save(ChatChannelMemberEntity.builder().channelId(channelId).userId(SENDER)
                    .role(ChannelMemberRole.OWNER).lastReadSequence(0L).build());
            return null;
        });
    }

    @AfterEach
    void 所有行と観測器だけを片付ける() {
        if (observedChannel != null && interceptor != null) observedChannel.removeInterceptor(interceptor);
        if (channelId != null) tx(() -> {
            jdbc.update("DELETE FROM chat_messages WHERE channel_id = ?", channelId);
            jdbc.update("DELETE FROM chat_channel_members WHERE channel_id = ?", channelId);
            jdbc.update("DELETE FROM chat_channels WHERE id = ?", channelId);
            return null;
        });
        if (ownsMarker) jdbc.update("DELETE FROM chat_unread_cutover WHERE id = 1 AND legacy_message_id_limit = 0");
    }

    private Long send() {
        return tx(() -> messages.sendMessage(channelId,
                new SendMessageRequest("境界投稿", null, null, null), SENDER).getId());
    }

    private void join() {
        tx(() -> { members.joinChannel(channelId, READER); return null; });
    }

    private long unread() {
        return tx(() -> membership.sumUnreadCountByUserIdAndChannelIds(READER, List.of(channelId)));
    }

    @Test
    @DisplayName("AC-3: 同秒でも参加前・既読前だけを除外し、後続投稿は数える")
    void 同秒の参加と既読境界() {
        send();
        join();
        send();
        // 秒精度で順序を失う旧方式を再現。境界の順序そのものは実Serviceで確定させる。
        同じ秒に揃える();
        assertThat(unread()).isEqualTo(1);
        tx(() -> { members.markAsRead(channelId, READER); return null; });
        send();
        同じ秒に揃える();
        assertThat(unread()).isEqualTo(1);
    }

    private void 同じ秒に揃える() {
        tx(() -> {
            jdbc.update("UPDATE chat_messages SET created_at = '2026-01-01 10:00:00' WHERE channel_id = ?", channelId);
            jdbc.update("UPDATE chat_channel_members SET joined_at = '2026-01-01 10:00:00', "
                    + "last_read_at = CASE WHEN last_read_at IS NULL THEN NULL ELSE '2026-01-01 10:00:00' END "
                    + "WHERE channel_id = ?", channelId);
            return null;
        });
    }

    @Test
    @DisplayName("AC-2: 同秒の初回参加前・脱退前・脱退中の投稿を再参加時に数えず、再参加後だけ1件")
    void 脱退と再参加で未読境界を取り直す() {
        send();
        join();
        Long initialMemberId = tx(() -> membership.findByChannelIdAndUserId(channelId, READER)
                .orElseThrow().getId());
        同じ秒に揃える();
        assertThat(unread()).as("初回参加前の投稿は対象外").isZero();
        send();
        同じ秒に揃える();
        assertThat(unread()).as("初回参加後は1件").isEqualTo(1);

        tx(() -> { members.removeMember(channelId, READER, READER); return null; });
        assertThat(tx(() -> membership.existsByChannelIdAndUserId(channelId, READER))).isFalse();
        send();
        assertThat(unread()).as("脱退中は参加行がなく0件").isZero();

        join();
        Long rejoinedMemberId = tx(() -> membership.findByChannelIdAndUserId(channelId, READER)
                .orElseThrow().getId());
        assertThat(rejoinedMemberId).as("実際に脱退して参加行が再作成される").isNotEqualTo(initialMemberId);
        同じ秒に揃える();
        assertThat(unread()).as("初回参加前・脱退前の未読・脱退中の投稿を再参加で持ち越さない").isZero();
        send();
        同じ秒に揃える();
        assertThat(unread()).as("同秒でも再参加後の新規投稿だけ1件").isEqualTo(1);
    }

    @Test
    @DisplayName("AC-3: 古い参加行を持つ設定・ロール更新TXが後から確定しても既読境界を戻さない")
    void 重なる更新トランザクションで既読が復活しない() {
        join();
        send();
        for (boolean role : List.of(false, true)) {
            tx(() -> {
                // 外側TXが先に行を保持。REQUIRES_NEWで既読を確定してから古い永続化コンテキストを更新する。
                membership.findByChannelIdAndUserId(channelId, READER).orElseThrow();
                tx(() -> { members.markAsRead(channelId, READER); return null; });
                if (role) members.changeRole(channelId, READER, new ChangeRoleRequest("ADMIN"), SENDER);
                else members.updateSettings(channelId, READER, new ChannelSettingsRequest(null, true, null));
                em.flush();
                return null;
            });
            assertThat(unread()).isZero();
            send();
            assertThat(unread()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("AC-3: 同じ旧版をL1へ読んだ並行送信も両方確定し、順序と未読を取りこぼさない")
    void 並行送信は現在版をロックして順序を確定する() throws Exception {
        join();
        var loaded = new java.util.concurrent.CountDownLatch(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            Supplier<Long> post = () -> tx(() -> {
                // 両TXで同じversionを先に保持し、ロック後refreshが無い版競合を検出する。
                channels.findById(channelId).orElseThrow();
                loaded.countDown();
                awaitStart(start);
                return messages.sendMessage(channelId,
                        new SendMessageRequest("並行投稿", null, null, null), SENDER).getId();
            });
            var first = executor.submit(post::get);
            var second = executor.submit(post::get);
            try {
                assertThat(loaded.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                start.countDown();
                assertThat(first.get(60, java.util.concurrent.TimeUnit.SECONDS))
                        .isNotEqualTo(second.get(60, java.util.concurrent.TimeUnit.SECONDS));
            } finally {
                start.countDown();
            }
        }
        assertThat(unread()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT unread_sequence FROM chat_messages WHERE channel_id = ? "
                + "ORDER BY unread_sequence", Long.class, channelId)).containsExactly(1L, 2L);
    }

    @Test
    @DisplayName("削除済みのmessage/channelをL1に保持していても既存の不在応答へ戻す")
    void 削除後の古い管理行は不在応答になる() {
        join();
        Long messageId = send();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx(() -> {
            em.find(com.mannschaft.app.chat.entity.ChatMessageEntity.class, messageId);
            tx(() -> {
                jdbc.update("UPDATE chat_messages SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", messageId);
                return null;
            });
            messages.deleteMessage(messageId, SENDER);
            return null;
        })).isInstanceOf(com.mannschaft.app.common.BusinessException.class).satisfies(failure ->
                assertThat(((com.mannschaft.app.common.BusinessException) failure).getErrorCode())
                        .isEqualTo(com.mannschaft.app.chat.ChatErrorCode.MESSAGE_NOT_FOUND));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx(() -> {
            channels.findById(channelId).orElseThrow();
            tx(() -> {
                jdbc.update("UPDATE chat_channels SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", channelId);
                return null;
            });
            return messages.sendMessage(channelId, new SendMessageRequest("削除後", null, null, null), SENDER);
        })).isInstanceOf(com.mannschaft.app.common.BusinessException.class).satisfies(failure ->
                assertThat(((com.mannschaft.app.common.BusinessException) failure).getErrorCode())
                        .isEqualTo(com.mannschaft.app.chat.ChatErrorCode.CHANNEL_NOT_FOUND));
    }

    @Test
    @DisplayName("切替後の既読時刻はDBのUTC時刻を使う")
    void 既読時刻はDBのUTC時刻で保存する() {
        join();
        send();
        java.time.LocalDateTime before = jdbc.queryForObject("SELECT UTC_TIMESTAMP()", java.time.LocalDateTime.class);
        tx(() -> { members.markAsRead(channelId, READER); return null; });
        java.time.LocalDateTime after = jdbc.queryForObject("SELECT UTC_TIMESTAMP()", java.time.LocalDateTime.class);
        java.time.LocalDateTime actual = jdbc.queryForObject(
                "SELECT last_read_at FROM chat_channel_members WHERE channel_id = ? AND user_id = ?",
                java.time.LocalDateTime.class, channelId, READER);
        assertThat(actual).isBetween(before, after);
        assertThat(unread()).isZero();
    }

    private void awaitStart(java.util.concurrent.CountDownLatch start) {
        try {
            if (!start.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("並行送信の開始を待てませんでした");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("並行送信の開始待機が中断されました", interrupted);
        }
    }

    @Test
    @DisplayName("AC-4: 削除rollbackで未読と通知が不変、commit後だけ削除通知して未読0")
    void 削除の確定境界() {
        join();
        AtomicInteger delivered = new AtomicInteger();
        AtomicInteger invalidated = new AtomicInteger();
        observedChannel = (AbstractMessageChannel) messaging.getMessageChannel();
        interceptor = new ChannelInterceptor() {
            @Override
            public Message<?> preSend(Message<?> message, MessageChannel channel) {
                String destination = SimpMessageHeaderAccessor.getDestination(message.getHeaders());
                if (("/topic/channels/" + channelId).equals(destination)
                        || ("/topic/channels/" + channelId + "/events").equals(destination)) {
                    delivered.incrementAndGet();
                }
                if (com.mannschaft.app.websocket.relay.WebSocketRelayConstants.CHAT_UNREAD_INTENT.equals(destination)) {
                    byte[] body = (byte[]) message.getPayload();
                    if (channelId.toString().equals(new String(body, java.nio.charset.StandardCharsets.UTF_8))) {
                        invalidated.incrementAndGet();
                    }
                }
                return message;
            }
        };
        observedChannel.addInterceptor(interceptor);
        Long id = send();
        org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(invalidated).hasValue(1));
        // 準備投稿の非同期通知を観測し終えてから、削除だけのcommit/rollback境界を測る。
        delivered.set(0);
        invalidated.set(0);
        assertThat(unread()).isEqualTo(1);
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.executeWithoutResult(status -> {
            messages.deleteMessage(id, SENDER);
            em.flush();
            assertThat(delivered.get()).as("未コミットの配送").isZero();
            assertThat(invalidated.get()).as("未コミットの未読intent").isZero();
            status.setRollbackOnly();
        });
        assertThat(unread()).isEqualTo(1);
        assertThat(delivered.get()).as("rollback後の配送").isZero();
        assertThat(invalidated.get()).as("rollback後の未読intent").isZero();
        template.executeWithoutResult(status -> {
            messages.deleteMessage(id, SENDER);
            em.flush();
            assertThat(delivered.get()).as("確定前の配送").isZero();
            assertThat(invalidated.get()).as("確定前の未読intent").isZero();
        });
        assertThat(unread()).isZero();
        org.awaitility.Awaitility.await().untilAsserted(() -> {
            assertThat(delivered.get()).as("commit後の本文配送").isEqualTo(1);
            assertThat(invalidated.get()).as("購読者0でもcommit後に全ノードへ送る未読intent").isEqualTo(1);
        });
    }
}
