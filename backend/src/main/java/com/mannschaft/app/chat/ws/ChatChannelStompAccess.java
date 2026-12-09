package com.mannschaft.app.chat.ws;

import com.mannschaft.app.chat.service.ChatChannelAccessGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * STOMP 経路でチャネルへ触れてよいかの判定（購読認可と入力中通知の所属検査で共有する述語）。
 *
 * <p>設計書 {@code docs/architecture/websocket_external_broker_valkey.md} §2.6・§2.7。
 * {@code /topic/channels/{id}}・{@code /topic/channels/{id}/events} の SUBSCRIBE（{@link ChatChannelSubscriptionInterceptor}）と、
 * {@code /app/chat.typing} の配信（{@code ChatTypingController}）が同じ判定を使い、経路ごとに認可がずれないようにする。</p>
 *
 * <p>閲覧可否は全種別について REST の正準判定 {@link ChatChannelAccessGuard#canViewChannel(long, Long)}
 * （REST の閲覧認可と同一の述語）へ委譲する。WS 層で独自の述語を持たない。</p>
 *
 * <ul>
 *   <li>未認証（userId なし）は {@link Decision#UNAUTHENTICATED}。チャットは非公開前提で、未ログイン観覧は許容しない。</li>
 *   <li>閲覧できない（チャネル不在・論理削除済み・メンバーシップ制の非メンバー・大会連絡スペースの閲覧権なし・
 *       イベントスコープ外・村の非メンバー）は {@link Decision#DENIED}。不在と非該当を区別しない（存在を漏らさない）。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class ChatChannelStompAccess {

    private final ChatChannelAccessGuard chatChannelAccessGuard;

    /** 判定結果。 */
    public enum Decision {
        /** 触れてよい。 */
        ALLOWED,
        /** 未認証。 */
        UNAUTHENTICATED,
        /** 閲覧できない（不在・削除済みを含む）。 */
        DENIED,
        /** 閲覧できるが、範囲外のチャンネル種別が閉鎖中（先行リリース・陣 A3-5）。見える人にだけ返す。 */
        CLOSED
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
        if (!chatChannelAccessGuard.canViewChannel(channelId, userId)) {
            return Decision.DENIED;
        }
        // 閲覧できる人にだけ閉鎖を知らせる（閲覧できない人には従来どおり DENIED。実在を漏らさない）
        return chatChannelAccessGuard.isClosedForViewer(channelId, userId) ? Decision.CLOSED : Decision.ALLOWED;
    }
}
