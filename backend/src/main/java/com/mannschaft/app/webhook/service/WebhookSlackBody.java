package com.mannschaft.app.webhook.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.webhook.WebhookEventType;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 記録した共通形式の本文から、Slack の Incoming Webhook 向けの本文（{@code {"text": ...}} だけ）を作る（F09.9）。
 *
 * <p>共通形式にある項目だけを使う。文言は日本語、日時は日本時間に固定する（宛先に言語や時間帯の設定が無いため）。</p>
 */
final class WebhookSlackBody {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final DateTimeFormatter OCCURRED_AT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm（日本時間）").withZone(UserZoneLocalDateTimeParser.SERVER_ZONE);

    /** 改行などの制御文字・行や段落の区切り・文字の向きを変える記号。本文の行や文字の並びを偽装できる。 */
    private static final Pattern UNSAFE_CHARS =
            Pattern.compile("[\\p{Cc}\\u2028\\u2029\\u202A-\\u202E\\u2066-\\u2069\\u200E\\u200F\\u061C]+");

    private WebhookSlackBody() {
    }

    /**
     * @param payload {@link WebhookPayloadFactory} が作った共通形式の本文
     */
    static String from(String payload) {
        try {
            JsonNode body = JSON.readTree(payload);
            JsonNode scope = body.path("scope");
            String title = plainText(body.path("subject").path("title").asText(""));
            String text = "[" + plainText(scope.path("name").asText()) + "] "
                    + label(scope.path("type").asText(), body.path("eventType").asText())
                    + (title.isEmpty() ? "" : "「" + title + "」")
                    + "\n発生日時: " + OCCURRED_AT.format(Instant.parse(body.path("occurredAt").asText()))
                    + "\n<" + escape(body.path("url").asText()) + ">";
            return JSON.writeValueAsString(Map.of("text", text));
        } catch (JsonProcessingException e) {
            // 記録した本文は例外の文言に載せない
            throw new IllegalStateException("Webhook の本文を Slack 形式にできない");
        }
    }

    private static String label(String scopeType, String eventType) {
        if (WebhookPayloadFactory.TEST_EVENT_TYPE.equals(eventType)) {
            return "テスト送信";
        }
        return switch (WebhookEventType.fromKey(scopeType, eventType).orElseThrow()) {
            case MEMBER_JOINED -> "メンバー参加";
            case MEMBER_LEFT -> "メンバー退出";
            case EVENT_CREATED -> "イベントの公開";
            case SCHEDULE_UPDATED -> "スケジュール更新";
        };
    }

    private static String plainText(String input) {
        return escape(UNSAFE_CHARS.matcher(input).replaceAll(" ").strip());
    }

    /** Slack が特別に扱う3文字を文字のまま見せる。全員・個人への通知とリンクの記法は、どれも山括弧が要る。 */
    private static String escape(String input) {
        return input.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
