package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.dto.ReactionResponse;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageReactionRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.chat.ChatMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * リアクションの追加・削除の後に、そのメッセージのリアクション全件を WebSocket で再配信する（F04.2 REACTION_UPDATED）。
 *
 * <p><b>コミットの後に配る</b>（名無しさん第1弾 CMP-261222-2300 N9・AC17・AC18）: {@link ChatReactionService} の
 * トランザクションが戻った後（確定の後）に Controller から呼ぶ。ロールバックしたら tx 本体が例外で戻るので呼ばれない。</p>
 *
 * <p><b>名無し</b>（AC14）: チーム・組織のチャンネルでは、スコープに在籍していない人のリアクションの userId を null にして配る
 * （{@link ChatMessagePresenter#reactionsForBroadcast}）。在籍判定が読む他ドメインをチャットのトランザクションに巻き込まないため、
 * 本クラスに {@code @Transactional} を付けないこと。</p>
 *
 * <p><b>追加 API の応答</b>（Codex 検分5回目 P3-1）: リアクション追加の 201 応答も、再配信と同じ規則で名無しの人の userId を
 * null にする（{@link #forResponse}）。名無しの対象の本人が追加しても、応答に生の userId が載らない。</p>
 */
@Component
@RequiredArgsConstructor
public class ChatReactionBroadcaster {

    private final ChatMessageRepository messageRepository;
    private final ChatChannelRepository channelRepository;
    private final ChatMessageReactionRepository reactionRepository;
    private final ChatMapper chatMapper;
    private final ChatMessagePresenter presenter;
    private final ChatMessagePublisher publisher;

    /**
     * メッセージのリアクション全件を再配信する。メッセージ・チャンネルが既に無ければ配らない。
     *
     * @param messageId 対象メッセージID
     */
    public void broadcast(Long messageId) {
        ChatMessageEntity message = messageRepository.findById(messageId).orElse(null);
        if (message == null) {
            return;
        }
        ChatChannelEntity channel = channelRepository.findById(message.getChannelId()).orElse(null);
        if (channel == null) {
            return;
        }
        List<ReactionResponse> reactions = presenter.reactionsForBroadcast(
                channel, chatMapper.toReactionResponseList(reactionRepository.findByMessageId(messageId)));
        publisher.publishReactionUpdated(channel.getId(), messageId, reactions);
    }

    /**
     * リアクション追加 API の応答を、再配信と同じ規則（{@link ChatMessagePresenter#reactionsForBroadcast}）で仕上げる。
     * 確定の後（トランザクションの外）に Controller から呼ぶ。メッセージ・チャンネルが既に無ければ名無しかどうかを
     * 判定できないので、userId を載せない。
     *
     * @param raw 保存したリアクション（userId は生の ID）
     * @return 名無しの人の userId を null にした応答
     */
    public ReactionResponse forResponse(ReactionResponse raw) {
        ChatChannelEntity channel = messageRepository.findById(raw.getMessageId())
                .flatMap(message -> channelRepository.findById(message.getChannelId()))
                .orElse(null);
        if (channel == null) {
            return new ReactionResponse(raw.getId(), raw.getMessageId(), null, raw.getEmoji(), raw.getCreatedAt());
        }
        return presenter.reactionsForBroadcast(channel, List.of(raw)).get(0);
    }
}
