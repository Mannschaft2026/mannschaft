package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.dto.SendMessageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import jakarta.persistence.EntityManager;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * チャット未読数の送信・既読・削除を実 MySQL で検証する結合テスト。
 *
 * <p>通常投稿とスレッド返信を現行サービスから作成・削除し、問い合わせ通知などが使う
 * {@code sumUnreadCountByUserIdAndChannelIds} の集計契約を固定する。
 * 削除は本人・既読者の未読数を変えず、未読者の集計だけを減らす（CMP-261113-0111 AC-1/2）。</p>
 */
@Transactional
@DisplayName("チャット未読数 結合テスト（送信・既読・削除→集計反映）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ChatMessageUnreadCountIntegrationTest extends AbstractMySqlIntegrationTest {

    @Autowired
    private ChatMessageService chatMessageService;

    @Autowired
    private ChatMemberService chatMemberService;

    @Autowired
    private ChatChannelRepository channelRepository;

    @Autowired
    private ChatChannelMemberRepository memberRepository;

    private static final Long SENDER_ID = 970_001L;
    private static final Long RECEIVER_1_ID = 970_002L;
    private static final Long RECEIVER_2_ID = 970_003L;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private EntityManager entityManager;

    private Long channelId;

    @BeforeEach
    void setUp() {
        // 専用Testcontainerのrollbackされるfixtureだけを切替済みにする。実環境を切り替えない。
        jdbc.update("INSERT INTO chat_unread_cutover (id, legacy_message_id_limit) VALUES (1, 0)");
        ChatChannelEntity channel = channelRepository.save(ChatChannelEntity.builder()
                .channelType(ChannelType.TEAM_PUBLIC)
                .teamId(970_100L)
                .name("未読カウント検証チャンネル")
                .createdBy(SENDER_ID)
                .build());
        channelId = channel.getId();

        memberRepository.save(ChatChannelMemberEntity.builder()
                .lastReadSequence(0L).channelId(channelId).userId(SENDER_ID).role(ChannelMemberRole.OWNER).build());
        memberRepository.save(ChatChannelMemberEntity.builder()
                .lastReadSequence(0L).channelId(channelId).userId(RECEIVER_1_ID).role(ChannelMemberRole.MEMBER).build());
        memberRepository.save(ChatChannelMemberEntity.builder()
                .lastReadSequence(0L).channelId(channelId).userId(RECEIVER_2_ID).role(ChannelMemberRole.MEMBER).build());
    }

    @Test
    @DisplayName("【red先行】メッセージ送信で送信者以外の全メンバーの未読数が+1され、sumUnreadCountByUserIdAndChannelIdsに反映される")
    void メッセージ送信で受信者の未読カウントが増えてsumに反映される() {
        // given: 送信前は全員 未読数 = 0
        assertThat(memberRepository.sumUnreadCountByUserIdAndChannelIds(RECEIVER_1_ID, List.of(channelId)))
                .isEqualTo(0);
        assertThat(memberRepository.sumUnreadCountByUserIdAndChannelIds(RECEIVER_2_ID, List.of(channelId)))
                .isEqualTo(0);

        // when: SENDER_ID がメッセージを送信する
        SendMessageRequest req = new SendMessageRequest("未読カウント検証メッセージ", null, null, null);
        chatMessageService.sendMessage(channelId, req, SENDER_ID);

        // then: 送信者以外の受信者2名は 未読数 が +1 され、sum に反映される
        assertThat(memberRepository.sumUnreadCountByUserIdAndChannelIds(RECEIVER_1_ID, List.of(channelId)))
                .isEqualTo(1);
        assertThat(memberRepository.sumUnreadCountByUserIdAndChannelIds(RECEIVER_2_ID, List.of(channelId)))
                .isEqualTo(1);
        // 送信者自身の 未読数 は増えない
        assertThat(memberRepository.sumUnreadCountByUserIdAndChannelIds(SENDER_ID, List.of(channelId)))
                .isEqualTo(0);
    }

    @Test
    @DisplayName("【非回帰】複数メッセージ送信で未読数が累積し、既読処理（markAsRead）でリセットされる")
    void 複数送信で累積し既読処理でリセットされる() {
        // given: 2 通のメッセージを送信する
        chatMessageService.sendMessage(channelId,
                new SendMessageRequest("1通目", null, null, null), SENDER_ID);
        chatMessageService.sendMessage(channelId,
                new SendMessageRequest("2通目", null, null, null), SENDER_ID);

        // then: 受信者の 未読数 は 2 に累積している
        assertThat(memberRepository.sumUnreadCountByUserIdAndChannelIds(RECEIVER_1_ID, List.of(channelId)))
                .isEqualTo(2);

        // when: 受信者が既読処理（ChatMemberService#markAsRead）を実行する
        chatMemberService.markAsRead(channelId, RECEIVER_1_ID);

        // then: 既読処理を行った受信者の 未読数 は 0 にリセットされる
        assertThat(memberRepository.sumUnreadCountByUserIdAndChannelIds(RECEIVER_1_ID, List.of(channelId)))
                .isEqualTo(0);
        // 既読処理をしていない受信者は影響を受けない
        assertThat(memberRepository.sumUnreadCountByUserIdAndChannelIds(RECEIVER_2_ID, List.of(channelId)))
                .isEqualTo(2);
    }

    @Test
    @DisplayName("未読の通常投稿を順に削除すると受信者の集計が減り、全件削除で0になる")
    void 通常投稿の削除を未読集計へ反映する() {
        Long firstId = chatMessageService.sendMessage(channelId,
                new SendMessageRequest("削除する通常投稿1", null, null, null), SENDER_ID).getId();
        Long secondId = chatMessageService.sendMessage(channelId,
                new SendMessageRequest("削除する通常投稿2", null, null, null), SENDER_ID).getId();
        assertUnreadCounts(0, 2, 2);

        chatMessageService.deleteMessage(firstId, SENDER_ID);

        assertUnreadCounts(0, 1, 1);

        chatMessageService.deleteMessage(secondId, SENDER_ID);

        assertUnreadCounts(0, 0, 0);
    }

    @Test
    @DisplayName("未読のスレッド返信も削除で集計が減り、返信と親を全削除すると0になる")
    void スレッド返信の削除を未読集計へ反映する() {
        Long parentId = chatMessageService.sendMessage(channelId,
                new SendMessageRequest("スレッド親", null, null, null), SENDER_ID).getId();
        Long replyId = chatMessageService.sendMessage(channelId,
                new SendMessageRequest("削除するスレッド返信", parentId, null, null), SENDER_ID).getId();
        assertUnreadCounts(0, 2, 2);

        chatMessageService.deleteMessage(replyId, SENDER_ID);

        assertUnreadCounts(0, 1, 1);

        chatMessageService.deleteMessage(parentId, SENDER_ID);

        assertUnreadCounts(0, 0, 0);
    }

    @Test
    @DisplayName("既読済みの投稿を削除しても本人は0、既読者の別の未読投稿は1を維持する")
    void 既読投稿の削除は別の未読投稿を減らさない() {
        Long readId = chatMessageService.sendMessage(channelId,
                new SendMessageRequest("既読にする投稿", null, null, null), SENDER_ID).getId();
        chatMemberService.markAsRead(channelId, RECEIVER_1_ID);
        Long unreadId = chatMessageService.sendMessage(channelId,
                new SendMessageRequest("未読のまま残す投稿", null, null, null), SENDER_ID).getId();
        assertUnreadCounts(0, 1, 2);

        chatMessageService.deleteMessage(readId, SENDER_ID);

        assertUnreadCounts(0, 1, 1);

        chatMessageService.deleteMessage(unreadId, SENDER_ID);

        assertUnreadCounts(0, 0, 0);
    }

    @Test
    @DisplayName("通常投稿と返信の全件削除後に未読集計が0になる")
    void 通常投稿と返信を全削除すると未読集計が0になる() {
        Long parentId = chatMessageService.sendMessage(channelId,
                new SendMessageRequest("全削除する親", null, null, null), SENDER_ID).getId();
        Long replyId = chatMessageService.sendMessage(channelId,
                new SendMessageRequest("全削除する返信", parentId, null, null), SENDER_ID).getId();
        assertUnreadCounts(0, 2, 2);

        chatMessageService.deleteMessage(replyId, SENDER_ID);
        chatMessageService.deleteMessage(parentId, SENDER_ID);

        assertUnreadCounts(0, 0, 0);
    }

    @Test
    @DisplayName("既読済み投稿の削除で本人と既読者の0を維持する")
    void 既読済み投稿を削除しても未読数0を維持する() {
        Long messageId = chatMessageService.sendMessage(channelId,
                new SendMessageRequest("全員既読の投稿", null, null, null), SENDER_ID).getId();
        chatMemberService.markAsRead(channelId, RECEIVER_1_ID);
        chatMemberService.markAsRead(channelId, RECEIVER_2_ID);
        assertUnreadCounts(0, 0, 0);

        chatMessageService.deleteMessage(messageId, SENDER_ID);

        assertUnreadCounts(0, 0, 0);
    }

    @Test
    @DisplayName("同じ秒に既読前後の投稿が並んでも、既読後の投稿だけを未読にする")
    void 同秒でも既読後の投稿を取りこぼさない() {
        chatMessageService.sendMessage(channelId,
                new SendMessageRequest("既読前", null, null, null), SENDER_ID);
        chatMemberService.markAsRead(channelId, RECEIVER_1_ID);
        chatMessageService.sendMessage(channelId,
                new SendMessageRequest("既読後", null, null, null), SENDER_ID);
        entityManager.flush();
        // 保存された日時が全て同秒でも、順序列だけで境界を区別できることを検証する。
        entityManager.createNativeQuery("UPDATE chat_messages SET created_at = '2026-01-01 00:00:00' WHERE channel_id = :c")
                .setParameter("c", channelId).executeUpdate();
        entityManager.createNativeQuery("UPDATE chat_channel_members SET last_read_at = '2026-01-01 00:00:00' "
                + "WHERE channel_id = :c AND user_id = :u")
                .setParameter("c", channelId).setParameter("u", RECEIVER_1_ID).executeUpdate();
        entityManager.clear();

        assertUnreadCounts(0, 1, 2);
    }

    @Test
    @DisplayName("切替マーカーが無い間は保存未読数を使い、旧writerとの互換を保つ")
    void 切替前は従来の保存カウントを維持する() {
        jdbc.update("DELETE FROM chat_unread_cutover WHERE id = 1 AND legacy_message_id_limit = 0");
        Long messageId = chatMessageService.sendMessage(channelId,
                new SendMessageRequest("旧方式投稿", null, null, null), SENDER_ID).getId();
        assertUnreadCounts(0, 1, 1);

        chatMessageService.deleteMessage(messageId, SENDER_ID);

        assertUnreadCounts(0, 1, 1);
        chatMemberService.markAsRead(channelId, RECEIVER_1_ID);
        assertUnreadCounts(0, 0, 1);
    }

    @Test
    @DisplayName("切替後の送信と既読は保存旧上限を書き換えない")
    void 切替後は保存カウントを凍結する() {
        chatMessageService.sendMessage(channelId,
                new SendMessageRequest("順序1", null, null, null), SENDER_ID);
        chatMessageService.sendMessage(channelId,
                new SendMessageRequest("順序2", null, null, null), SENDER_ID);
        chatMemberService.markAsRead(channelId, RECEIVER_1_ID);

        assertUnreadCounts(0, 0, 2);
        assertThat(jdbc.queryForList("SELECT unread_count FROM chat_channel_members WHERE channel_id = ?",
                Integer.class, channelId)).containsOnly(0);
    }

    @Test
    @DisplayName("旧分NULL境界は保存上限内で再集計し、匿名投稿の削除と最初の既読を反映する")
    void 旧分と新分を二重加算せず旧上限を維持する() {
        jdbc.update("DELETE FROM chat_unread_cutover WHERE id = 1 AND legacy_message_id_limit = 0");
        Long first = chatMessageService.sendMessage(channelId,
                new SendMessageRequest("旧分1", null, null, null), SENDER_ID).getId();
        Long anonymous = chatMessageService.sendMessage(channelId,
                new SendMessageRequest("匿名化する旧分2", null, null, null), SENDER_ID).getId();
        entityManager.flush();
        // 旧秒精度の保存値と不一致の上限は、この試験が所有する参加行だけに作る。
        jdbc.update("UPDATE chat_messages SET created_at = '2026-01-01 00:00:02' WHERE channel_id = ?", channelId);
        jdbc.update("UPDATE chat_messages SET sender_id = NULL WHERE id = ? AND channel_id = ?", anonymous, channelId);
        jdbc.update("UPDATE chat_channel_members SET last_read_sequence = NULL, joined_at = '2026-01-01 00:00:00', "
                + "last_read_at = NULL WHERE channel_id = ?", channelId);
        jdbc.update("UPDATE chat_channel_members SET unread_count = 1 WHERE channel_id = ? AND user_id = ?",
                channelId, RECEIVER_1_ID);
        jdbc.update("INSERT INTO chat_unread_cutover (id, legacy_message_id_limit) VALUES (1, ?)", anonymous);
        entityManager.clear();
        chatMessageService.sendMessage(channelId,
                new SendMessageRequest("切替後の新分", null, null, null), SENDER_ID);
        assertUnreadCounts(0, 2, 3);

        chatMessageService.deleteMessage(first, SENDER_ID);
        assertUnreadCounts(0, 2, 2);
        chatMessageService.deleteMessage(anonymous, SENDER_ID);
        assertUnreadCounts(0, 1, 1);
        chatMemberService.markAsRead(channelId, RECEIVER_1_ID);

        assertUnreadCounts(0, 0, 1);
        assertThat(jdbc.queryForObject("SELECT unread_count FROM chat_channel_members WHERE channel_id = ? AND user_id = ?",
                Integer.class, channelId, RECEIVER_1_ID)).isEqualTo(1);
    }

    private void assertUnreadCounts(int senderCount, int receiver1Count, int receiver2Count) {
        assertThat(memberRepository.sumUnreadCountByUserIdAndChannelIds(SENDER_ID, List.of(channelId)))
                .as("投稿者本人の未読数").isEqualTo(senderCount);
        assertThat(memberRepository.sumUnreadCountByUserIdAndChannelIds(RECEIVER_1_ID, List.of(channelId)))
                .as("受信者1の未読数").isEqualTo(receiver1Count);
        assertThat(memberRepository.sumUnreadCountByUserIdAndChannelIds(RECEIVER_2_ID, List.of(channelId)))
                .as("受信者2の未読数").isEqualTo(receiver2Count);
    }

}
