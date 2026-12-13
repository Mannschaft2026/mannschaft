package com.mannschaft.app.chat.ws;

import com.mannschaft.app.chat.service.ChatChannelAccessGuard;
import com.mannschaft.app.common.websocket.StompAccessKeys;
import com.mannschaft.app.common.websocket.StompDestinationAuthorizer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * STOMP 経路でチャネルへ触れてよいかの判定（購読認可・入力中通知の所属検査・送出直前の判定・既存購読の再認可で共有する述語）。
 *
 * <p>設計書 {@code docs/architecture/websocket_external_broker_valkey.md} §2.6・§2.7、F00 §20.5.5。
 * {@code /topic/channels/{id}}・{@code /topic/channels/{id}/events} の SUBSCRIBE（{@link ChatChannelSubscriptionInterceptor}）と、
 * {@code /app/chat.typing} の配信（{@code ChatTypingController}）と、送出ガード（{@code TeamContentOutboundGuardInterceptor}）が
 * 同じ判定を使い、経路ごとに認可がずれないようにする。</p>
 *
 * <p>閲覧可否は REST の正準判定と同じ述語 {@link ChatChannelAccessGuard#canViewChannelOverStomp(long, Long)} へ委譲する
 * （チーム系チャンネルの親チーム上限で SYSTEM_ADMIN を免除しない。CMP-261124-0159 PR-WS）。WS 層で独自の述語を持たない。</p>
 *
 * <ul>
 *   <li>未認証（userId なし）は {@link Decision#UNAUTHENTICATED}。チャットは非公開前提で、未ログイン観覧は許容しない。</li>
 *   <li>閲覧できない（チャネル不在・論理削除済み・メンバーシップ制の非メンバー・非公開チームで正式メンバー未満・
 *       大会連絡スペースの閲覧権なし・イベントスコープ外・村の非メンバー）は {@link Decision#DENIED}。
 *       不在と非該当を区別しない（存在を漏らさない）。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class ChatChannelStompAccess implements StompDestinationAuthorizer {

    /** チャネルの本文・イベントの宛先（末尾厳密一致。channelId は数値）。 */
    static final Pattern CHANNEL_DESTINATION = Pattern.compile("^/topic/channels/(\\d+)(/events)?$");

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
        if (!chatChannelAccessGuard.canViewChannelOverStomp(channelId, userId)) {
            return Decision.DENIED;
        }
        // 閲覧できる人にだけ閉鎖を知らせる（閲覧できない人には従来どおり DENIED。実在を漏らさない）
        return chatChannelAccessGuard.isClosedForViewer(channelId, userId) ? Decision.CLOSED : Decision.ALLOWED;
    }

    @Override
    public boolean handles(String destination) {
        return destination != null && CHANNEL_DESTINATION.matcher(destination).matches();
    }

    @Override
    public Set<String> invalidationKeys(String destination) {
        Optional<Long> channelId = channelIdOf(destination);
        if (channelId.isEmpty()) {
            return Set.of();
        }
        return chatChannelAccessGuard.findChannelScope(channelId.get()).map(scope -> {
            Set<String> keys = new HashSet<>();
            keys.add(StompAccessKeys.channel(channelId.get()));
            if (scope.teamId() != null) {
                keys.add(StompAccessKeys.team(scope.teamId()));
            }
            if (scope.organizationId() != null) {
                keys.add(StompAccessKeys.scope("ORGANIZATION", scope.organizationId()));
            }
            return Set.copyOf(keys);
        }).orElse(Set.of());
    }

    @Override
    public boolean permits(Long userId, String destination) {
        // 範囲外種別の閉鎖は送出側の ExtendedScopeStompClosureInterceptor が先に落とすため、ここでは閲覧可否だけを見る
        return userId != null && channelIdOf(destination)
                .map(channelId -> chatChannelAccessGuard.canViewChannelOverStomp(channelId, userId))
                .orElse(false);
    }

    @Override
    public Set<Long> filterPermitted(String destination, Collection<Long> userIds) {
        // 未認証はチャットを受信しない（null は一括判定に渡さない）
        return channelIdOf(destination)
                .map(channelId -> chatChannelAccessGuard.filterStompViewers(channelId,
                        userIds.stream().filter(java.util.Objects::nonNull).toList()))
                .orElse(Set.of());
    }

    /** 終了通知の本文を読む（宛先 /events の {@code ChatChannelEventPayload}）。 */
    private static final com.fasterxml.jackson.databind.ObjectMapper NOTICE_READER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** 画面を閉じる・無効化する合図として、閲覧資格を失った購読者にも届ける通知の種別（F04.2.1 §3.10）。 */
    private static final Set<String> CHANNEL_TERMINAL_TYPES = Set.of("CHANNEL_DELETED", "CHANNEL_ARCHIVED");

    /** 本人にだけ届ける除外通知の種別。 */
    private static final String MEMBER_KICKED = "MEMBER_KICKED";

    /**
     * {@code /topic/channels/{id}/events} の終了通知だけを、閲覧資格を失った購読者へも届ける（本文・入力中は通さない）。
     * チャンネルの削除・アーカイブはその購読者へ、{@code MEMBER_KICKED} は外された本人の購読へだけ。
     */
    @Override
    public boolean permitsTerminalNotice(Long userId, String destination, byte[] payload) {
        if (userId == null || destination == null || payload == null) {
            return false;
        }
        Matcher matcher = CHANNEL_DESTINATION.matcher(destination);
        if (!matcher.matches() || matcher.group(2) == null) {
            return false;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode notice = NOTICE_READER.readTree(payload);
            String type = notice.path("type").asText("");
            if (CHANNEL_TERMINAL_TYPES.contains(type)) {
                return true;
            }
            return MEMBER_KICKED.equals(type) && notice.path("userId").isIntegralNumber()
                    && userId.equals(notice.path("userId").asLong());
        } catch (java.io.IOException | RuntimeException e) {
            return false;
        }
    }

    private static Optional<Long> channelIdOf(String destination) {
        if (destination == null) {
            return Optional.empty();
        }
        Matcher matcher = CHANNEL_DESTINATION.matcher(destination);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(matcher.group(1)));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
