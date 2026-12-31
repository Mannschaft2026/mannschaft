package com.mannschaft.app.webhook.service;

import com.mannschaft.app.webhook.WebhookEventType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 本文は外部との契約なので、項目の並びも含めて文字列の完全一致で固定する。 */
@DisplayName("送信 Webhook の本文（共通形式）")
class WebhookPayloadFactoryTest {

    private static final UUID EVENT_ID = UUID.fromString("01900000-0000-7000-8000-000000000001");
    private static final Instant AT = Instant.parse("2026-12-26T01:02:03.456Z");

    private final WebhookPayloadFactory factory = new WebhookPayloadFactory("https://app.example.test/");

    @Test
    @DisplayName("参加・退出は、チームや組織の名前と一覧の URL だけで、誰のことかを入れない")
    void 参加と退出() {
        assertThat(factory.create(WebhookEventType.MEMBER_JOINED, "TEAM", "青組", "ao-gumi", EVENT_ID, AT, null, null))
                .isEqualTo("{\"eventId\":\"01900000-0000-7000-8000-000000000001\",\"eventType\":\"team.member.joined\","
                        + "\"occurredAt\":\"2026-12-26T01:02:03.456Z\",\"scope\":{\"type\":\"TEAM\",\"name\":\"青組\"},"
                        + "\"subject\":null,\"url\":\"https://app.example.test/teams/ao-gumi/members\"}");
        assertThat(factory.create(WebhookEventType.MEMBER_LEFT, "ORGANIZATION", "協会", "kyokai", EVENT_ID, AT, null, null))
                .contains("\"eventType\":\"organization.member.left\"", "\"subject\":null",
                        "\"url\":\"https://app.example.test/organizations/kyokai/members\"");
    }

    @Test
    @DisplayName("イベント・予定は題名と画面の URL を入れ、題名の記号で JSON が壊れない")
    void イベントと予定() {
        assertThat(factory.create(WebhookEventType.EVENT_CREATED, "TEAM", "青組", "ao", EVENT_ID, AT, 12L, "夏\"祭り\\\n"))
                .contains("\"subject\":{\"title\":\"夏\\\"祭り\\\\\\n\"}",
                        "\"url\":\"https://app.example.test/teams/ao/events/12\"");
        assertThat(factory.create(WebhookEventType.SCHEDULE_UPDATED, "ORGANIZATION", "協会", "k", EVENT_ID, AT, 34L, "練習"))
                .contains("\"subject\":{\"title\":\"練習\"}",
                        "\"url\":\"https://app.example.test/organizations/k/schedule?eventId=34\"");
    }

    @Test
    @DisplayName("テスト送信は、種別 TEST・対象なし・チームや組織のトップの URL")
    void テスト送信() {
        assertThat(factory.createTest("ORGANIZATION", "協会", "kyokai", EVENT_ID, AT))
                .isEqualTo("{\"eventId\":\"01900000-0000-7000-8000-000000000001\",\"eventType\":\"TEST\","
                        + "\"occurredAt\":\"2026-12-26T01:02:03.456Z\",\"scope\":{\"type\":\"ORGANIZATION\","
                        + "\"name\":\"協会\"},\"subject\":null,\"url\":\"https://app.example.test/organizations/kyokai\"}");
    }

    @Test
    @DisplayName("記録した本文の url から、イベント・予定の ID を取り出せる")
    void 本文からIDを取り出す() {
        String event = factory.create(WebhookEventType.EVENT_CREATED, "TEAM", "/events/9", "ao", EVENT_ID, AT, 12L,
                "https://x/events/99");
        String schedule = factory.create(WebhookEventType.SCHEDULE_UPDATED, "TEAM", "青組", "ao", EVENT_ID, AT, 34L, "練習");
        assertThat(factory.subjectIdOf(WebhookEventType.EVENT_CREATED, event)).contains(12L);
        assertThat(factory.subjectIdOf(WebhookEventType.SCHEDULE_UPDATED, schedule)).contains(34L);
        assertThat(factory.subjectIdOf(WebhookEventType.EVENT_CREATED, schedule)).as("種別が違う").isEmpty();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "{}", "null", "not json", "{\"url\":null}", "{\"url\":\"https://x/events/\"}",
            "{\"url\":\"https://x/events/12/edit\"}"})
    @DisplayName("読み取れない本文からは、何も取り出さない")
    void 読めない本文(String payload) {
        assertThat(factory.subjectIdOf(WebhookEventType.EVENT_CREATED, payload)).isEmpty();
    }
}
