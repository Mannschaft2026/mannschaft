package com.mannschaft.app.webhook.util;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import java.time.Instant;
import java.time.LocalDateTime;

/**
 * サーバーの壁時計で保持している日時を、応答用の瞬間（{@link Instant}）に変換する。
 */
public final class WebhookInstants {

    private WebhookInstants() {
    }

    /** null はそのまま null を返す（未使用・未配信を表す）。 */
    public static Instant toInstant(LocalDateTime serverWallClock) {
        return serverWallClock == null
                ? null
                : serverWallClock.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant();
    }
}
