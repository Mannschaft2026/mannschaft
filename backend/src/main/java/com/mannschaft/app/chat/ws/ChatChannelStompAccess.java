package com.mannschaft.app.chat.ws;

import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * STOMP 経路でチャネルへ触れてよいかの判定（購読認可と入力中通知の所属検査で共有する述語）。
 *
 * <p>設計書 {@code docs/architecture/websocket_external_broker_valkey.md} §2.6・§2.7。
 * {@code /topic/channels/{id}}・{@code /topic/channels/{id}/events} の SUBSCRIBE（{@link ChatChannelSubscriptionInterceptor}）と、
 * {@code /app/chat.typing} の配信（{@code ChatTypingController}）が同じ判定を使い、経路ごとに認可がずれないようにする。</p>
 *
 * <ul>
 *   <li>未認証（userId なし）は {@link Decision#UNAUTHENTICATED}。チャットは非公開前提で、未ログイン観覧は許容しない。</li>
 *   <li>チャネル不在／論理削除済みは {@link Decision#NOT_FOUND}（呼び出し側は存在を漏らさないよう拒否と同じ扱いにする）。</li>
 *   <li>メンバー行でメンバーシップが定義される種別（{@link com.mannschaft.app.chat.ChannelType#isMembershipGated()}）は、
 *       {@code chat_channel_members} にいなければ {@link Decision#NOT_MEMBER}。</li>
 *   <li>それ以外の種別（村ロビー・イベント・大会）は別ドメインのアクセスモデルで管理されるため {@link Decision#ALLOWED}
 *       （WS 層での認可は既知課題）。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class ChatChannelStompAccess {

    private final ChatChannelRepository chatChannelRepository;
    private final ChatChannelMemberRepository chatChannelMemberRepository;

    /** 判定結果。 */
    public enum Decision {
        /** 触れてよい。 */
        ALLOWED,
        /** 未認証。 */
        UNAUTHENTICATED,
        /** チャネル不在／論理削除済み。 */
        NOT_FOUND,
        /** メンバーシップ制の種別で、メンバーでない。 */
        NOT_MEMBER
    }

    /**
     * {@code userId} がチャネル {@code channelId} へ STOMP で触れてよいかを判定する。
     *
     * @param channelId チャネル ID
     * @param userId    CONNECT で確定した session userId（未認証は {@code null}）
     * @return 判定結果
     */
    public Decision decide(long channelId, Long userId) {
        if (userId == null) {
            return Decision.UNAUTHENTICATED;
        }
        ChatChannelEntity chatChannel = chatChannelRepository.findById(channelId).orElse(null);
        if (chatChannel == null || chatChannel.getDeletedAt() != null) {
            return Decision.NOT_FOUND;
        }
        if (!chatChannel.getChannelType().isMembershipGated()) {
            return Decision.ALLOWED;
        }
        return chatChannelMemberRepository.existsByChannelIdAndUserId(channelId, userId)
                ? Decision.ALLOWED
                : Decision.NOT_MEMBER;
    }
}
