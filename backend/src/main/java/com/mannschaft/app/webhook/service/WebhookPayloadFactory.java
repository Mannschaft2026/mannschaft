package com.mannschaft.app.webhook.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.webhook.WebhookEventType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 送信 Webhook の本文（共通形式）を作る（F09.9）。
 *
 * <p>項目は {@link Payload} がすべてで、氏名・メール・本文・金額・利用者 ID・チームや組織の ID は入れない。
 * 項目を足すときは、外部へ出してよい情報かを必ず確かめること。</p>
 */
@Component
public class WebhookPayloadFactory {

    /** 外部との契約なので、アプリの JSON 設定が変わっても形が変わらないよう専用のものを使う。 */
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Pattern EVENT_URL = Pattern.compile("/events/(\\d{1,18})$");
    private static final Pattern SCHEDULE_URL = Pattern.compile("/schedule\\?eventId=(\\d{1,18})$");

    private final String baseUrl;

    public WebhookPayloadFactory(@Value("${app.base-url}") String baseUrl) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
    }

    /**
     * 本文の JSON を作る。
     *
     * @param subjectId イベント・予定の ID。参加・退出では null
     * @param title     イベント・予定の題名。参加・退出では null
     */
    public String create(WebhookEventType type, String scopeType, String scopeName, String scopeSlug,
                         UUID eventId, Instant occurredAt, Long subjectId, String title) {
        Payload payload = new Payload(eventId.toString(), type.keyFor(scopeType), occurredAt.toString(),
                new Scope(scopeType, scopeName), title == null ? null : new Subject(title),
                url(type, scopeType, scopeSlug, subjectId));
        try {
            return JSON.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Webhook の本文を作れない: eventId=" + eventId, e);
        }
    }

    /** テスト送信の本文を作る。 */
    public String createTest(String scopeType, String scopeName, String scopeSlug, UUID eventId, Instant occurredAt) {
        throw new UnsupportedOperationException();
    }

    /**
     * 記録した本文の url から、イベント・予定の ID を取り出す（送る直前の再照会に使う）。読み取れなければ空。
     */
    public Optional<Long> subjectIdOf(WebhookEventType type, String payload) {
        Pattern pattern = switch (type) {
            case MEMBER_JOINED, MEMBER_LEFT -> null;
            case EVENT_CREATED -> EVENT_URL;
            case SCHEDULE_UPDATED -> SCHEDULE_URL;
        };
        if (pattern == null || payload == null) {
            return Optional.empty();
        }
        try {
            JsonNode url = JSON.readTree(payload).path("url");
            Matcher matcher = pattern.matcher(url.asText());
            return matcher.find() ? Optional.of(Long.valueOf(matcher.group(1))) : Optional.empty();
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    private String url(WebhookEventType type, String scopeType, String scopeSlug, Long subjectId) {
        String scopeUrl = baseUrl + ("TEAM".equals(scopeType) ? "/teams/" : "/organizations/")
                + UriUtils.encodePathSegment(scopeSlug, StandardCharsets.UTF_8);
        return switch (type) {
            case MEMBER_JOINED, MEMBER_LEFT -> scopeUrl + "/members";
            case EVENT_CREATED -> scopeUrl + "/events/" + subjectId;
            case SCHEDULE_UPDATED -> scopeUrl + "/schedule?eventId=" + subjectId;
        };
    }

    private record Payload(String eventId, String eventType, String occurredAt, Scope scope, Subject subject,
                           String url) {
    }

    private record Scope(String type, String name) {
    }

    private record Subject(String title) {
    }
}
