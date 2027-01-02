package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.dto.MessageResponse;
import com.mannschaft.app.chat.dto.SendMessageRequest;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.N1SeedSupport;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261113-0111 AC-2: 承認済み軍議の「予約は作成時に数え、配信で二重加算しない」を固定する。
 * ChatScheduledMessageDispatchLifecycleITと同じ実dispatch(messageId, channelId, dueAt, sender)入口を使う。
 * 専用MySQLでfixtureと各操作をcommitし、外側TXなしの集計から読む。予約時刻は引数で進め、待機や実時計の到来に依存しない。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261113-0111 AC-2 予約作成・配信・再配信の未読契約")
class ChatScheduledUnreadContractIT extends AbstractMySqlIntegrationTest {
    @Autowired private ChatMessageService messages;
    @Autowired private ChatScheduledMessageDispatchService dispatcher;
    @Autowired private ChatChannelRepository channels;
    @Autowired private ChatMessageRepository messageRepository;
    @Autowired private ChatChannelMemberRepository membership;
    @Autowired private EntityManager em;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager txManager;
    private final List<Long> ownedUsers = new ArrayList<>();
    private Long channelId;
    private Long reader;
    private Long sender;
    private boolean ownsMarker;

    private <T> T tx(Supplier<T> body) {
        return new TransactionTemplate(txManager).execute(status -> body.get());
    }

    private long unread() {
        return membership.sumUnreadCountByUserIdAndChannelIds(reader, List.of(channelId));
    }

    @Test
    @DisplayName("予約作成時1、期日前スキップでも1、期日配信後1、同一予約の再配信でも1")
    void 予約配信で未読を二重計上しない() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("mannschaft_test");
        tx(() -> {
            if (jdbc.queryForObject("SELECT COUNT(*) FROM chat_unread_cutover", Integer.class) == 0) {
                jdbc.update("INSERT INTO chat_unread_cutover (id,legacy_message_id_limit) VALUES (1,0)");
                ownsMarker = true;
            }
            N1SeedSupport seed = new N1SeedSupport(em);
            sender = seed.user("予約投稿者");
            ownedUsers.add(sender);
            reader = seed.user("予約読者");
            ownedUsers.add(reader);
            channelId = channels.saveAndFlush(ChatChannelEntity.builder().channelType(ChannelType.DM)
                    .createdBy(sender).build()).getId();
            for (Long user : List.of(sender, reader)) {
                jdbc.update("INSERT INTO chat_channel_members "
                        + "(channel_id,user_id,role,unread_count,last_read_sequence,is_muted,is_pinned,joined_at,created_at,updated_at) "
                        + "VALUES (?,?,'MEMBER',0,0,false,false,NOW(),NOW(),NOW())", channelId, user);
            }
            return null;
        });
        assertThat(unread()).isZero();
        LocalDateTime scheduled = LocalDateTime.now().plusDays(1).withNano(0);
        Long messageId = tx(() -> messages.sendMessage(channelId,
                new SendMessageRequest("予約未読契約", null, scheduled, null), sender).getId());
        assertThat(unread()).as("予約は登録時点で1件").isEqualTo(1);
        assertThat(messageRepository.findById(messageId).orElseThrow().getScheduledSentAt()).isNull();
        MessageResponse.SenderDto senderDto = new MessageResponse.SenderDto(sender, "予約投稿者", null);

        assertThat(dispatcher.dispatch(messageId, channelId, scheduled.minusSeconds(1), senderDto)).isFalse();
        assertThat(unread()).as("期日前は配信せず未読は増えない").isEqualTo(1);
        assertThat(messageRepository.findById(messageId).orElseThrow().getScheduledSentAt()).isNull();

        assertThat(dispatcher.dispatch(messageId, channelId, scheduled, senderDto)).isTrue();
        assertThat(messageRepository.findById(messageId).orElseThrow().getScheduledSentAt()).isEqualTo(scheduled);
        assertThat(unread()).as("初回配信で追加加算しない").isEqualTo(1);

        assertThat(dispatcher.dispatch(messageId, channelId, scheduled.plusSeconds(1), senderDto)).isFalse();
        assertThat(messageRepository.findById(messageId).orElseThrow().getScheduledSentAt()).isEqualTo(scheduled);
        assertThat(unread()).as("同一予約の再ディスパッチで追加加算しない").isEqualTo(1);
        assertThat(membership.sumUnreadCountByUserIdAndChannelIds(sender, List.of(channelId))).isZero();
    }

    @AfterEach
    void 所有fixtureだけを清掃する() {
        tx(() -> {
            if (channelId != null) {
                jdbc.update("DELETE FROM chat_messages WHERE channel_id = ?", channelId);
                jdbc.update("DELETE FROM chat_channel_members WHERE channel_id = ?", channelId);
                jdbc.update("DELETE FROM chat_channels WHERE id = ?", channelId);
            }
            for (Long user : ownedUsers) jdbc.update("DELETE FROM users WHERE id = ?", user);
            // 共通基底はHibernate生成の専用Testcontainer。自分で作った切替行だけを戻す。
            if (ownsMarker) jdbc.update("DELETE FROM chat_unread_cutover WHERE id=1 AND legacy_message_id_limit=0");
            return null;
        });
    }
}
