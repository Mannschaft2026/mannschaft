package com.mannschaft.app.webhook;

import java.util.Arrays;
import java.util.Optional;

/**
 * 送信 Webhook のイベント種別。
 *
 * <p>購読・配信ログの event_type 列と API・画面で使う識別子は、scope の接頭辞を付けた
 * {@code team.member.joined} の形（{@link #keyFor}）。列挙名は保存も応答もしない。</p>
 */
public enum WebhookEventType {

    /** メンバーの参加 */
    MEMBER_JOINED("member.joined"),

    /** メンバーの退出 */
    MEMBER_LEFT("member.left"),

    /** イベントの公開（識別子は互換のため created のまま） */
    EVENT_CREATED("event.created"),

    /** 予定の更新 */
    SCHEDULE_UPDATED("schedule.updated");

    private final String suffix;

    WebhookEventType(String suffix) {
        this.suffix = suffix;
    }

    /**
     * scope の接頭辞を付けた識別子を返す。
     *
     * @param scopeType {@code TEAM} または {@code ORGANIZATION}
     * @throws IllegalArgumentException それ以外の scope のとき
     */
    public String keyFor(String scopeType) {
        return prefixOf(scopeType)
                .map(prefix -> prefix + suffix)
                .orElseThrow(() -> new IllegalArgumentException("Webhook の対象外の scope: " + scopeType));
    }

    /**
     * 識別子から種別を求める。scope と接頭辞が違うもの・廃止した種別・未知の値は空を返す。
     */
    public static Optional<WebhookEventType> fromKey(String scopeType, String key) {
        return prefixOf(scopeType)
                .flatMap(prefix -> Arrays.stream(values())
                        .filter(type -> (prefix + type.suffix).equals(key))
                        .findFirst());
    }

    private static Optional<String> prefixOf(String scopeType) {
        if ("TEAM".equals(scopeType)) {
            return Optional.of("team.");
        }
        if ("ORGANIZATION".equals(scopeType)) {
            return Optional.of("organization.");
        }
        return Optional.empty();
    }
}
