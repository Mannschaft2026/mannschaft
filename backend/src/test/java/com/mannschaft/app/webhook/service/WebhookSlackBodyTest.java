package com.mannschaft.app.webhook.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.webhook.WebhookEventType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 記録した共通形式から作る Slack 形式。余計な情報が混ざらないよう、文字列の完全一致で固定する。 */
@DisplayName("送信 Webhook の本文（Slack 形式）")
class WebhookSlackBodyTest {

    private static final UUID EVENT_ID = UUID.fromString("01900000-0000-7000-8000-000000000001");
    /** 日本時間では翌日の 0:02。 */
    private static final Instant AT = Instant.parse("2026-12-26T15:02:03.456Z");

    private final WebhookPayloadFactory factory = new WebhookPayloadFactory("https://app.example.test");

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "MEMBER_JOINED,TEAM,-,メンバー参加,/teams/s/members",
            "MEMBER_LEFT,ORGANIZATION,-,メンバー退出,/organizations/s/members",
            "EVENT_CREATED,TEAM,夏祭り,イベントの公開「夏祭り」,/teams/s/events/12",
            "SCHEDULE_UPDATED,ORGANIZATION,練習,スケジュール更新「練習」,/organizations/s/schedule?eventId=12"})
    @DisplayName("4種類とも、項目は text だけで、名前・種類・題名・日本時間・リンク以外を含まない")
    void 四種類(WebhookEventType type, String scopeType, String title, String headline, String path) throws Exception {
        assertThat(slack(type, scopeType, "青組", title)).isEqualTo(
                "[青組] " + headline + "\n発生日時: 2026-12-27 00:02（日本時間）\n<https://app.example.test" + path + ">");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "A&B<C>D|A&amp;B&lt;C&gt;D",
            "<!channel>|&lt;!channel&gt;",
            "<!here> <@U012AB3CD>|&lt;!here&gt; &lt;@U012AB3CD&gt;",
            "&lt;!channel&gt;|&amp;lt;!channel&amp;gt;"})
    @DisplayName("題名とチーム名の記号は文字のまま見え、全員への通知・個人への通知・偽のリンクにならない")
    void 記号を無害にする(String input, String expected) throws Exception {
        String text = slack(WebhookEventType.EVENT_CREATED, "TEAM", input, input);
        assertThat(text).startsWith("[" + expected + "] イベントの公開「" + expected + "」\n");
        assertThat(text.chars().filter(c -> c == '<')).as("山括弧は末尾のリンクだけ").hasSize(1);
    }

    @Test
    @DisplayName("リンク記法の縦棒を含む題名も、リンクにならない")
    void 縦棒付きのリンク記法() throws Exception {
        assertThat(slack(WebhookEventType.EVENT_CREATED, "TEAM", "青組", "<https://evil.example/|公式>"))
                .contains("「&lt;https://evil.example/|公式&gt;」");
    }

    @Test
    @DisplayName("改行・制御文字・文字の向きを変える記号は空白1つにし、本文の行を偽装させない")
    void 改行と制御文字は空白() throws Exception {
        String text = slack(WebhookEventType.EVENT_CREATED, "TEAM", "青\r\n組", "夏\n\t祭\u0000り\u2028の\u202E夜\u007F");
        assertThat(text).startsWith("[青 組] イベントの公開「夏 祭 り の 夜」\n");
        assertThat(text.lines()).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u200E", "\u200F", "\u061C", "\u202A", "\u202E", "\u2066", "\u2069"})
    @DisplayName("文字の向きを変える記号は、目に見えない単独の記号も空白にする")
    void 向きを変える記号は空白(String mark) throws Exception {
        assertThat(slack(WebhookEventType.EVENT_CREATED, "TEAM", "青" + mark + "組", "夏" + mark + "祭り"))
                .startsWith("[青 組] イベントの公開「夏 祭り」\n");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "\n"})
    @DisplayName("題名が無い・空のときは、かぎ括弧ごと出さない")
    void 題名なし(String title) throws Exception {
        assertThat(slack(WebhookEventType.EVENT_CREATED, "TEAM", "青組", title))
                .startsWith("[青組] イベントの公開\n");
    }

    @Test
    @DisplayName("テスト送信の本文は、テストと分かる")
    void テスト送信() throws Exception {
        assertThat(textOf(factory.createTest("TEAM", "青組", "s", EVENT_ID, AT)))
                .isEqualTo("[青組] テスト送信\n発生日時: 2026-12-27 00:02（日本時間）\n<https://app.example.test/teams/s>");
    }

    private String slack(WebhookEventType type, String scopeType, String scopeName, String title) throws Exception {
        return textOf(factory.create(type, scopeType, scopeName, "s", EVENT_ID, AT, 12L, title));
    }

    private static String textOf(String payload) throws Exception {
        Map<String, Object> body = new ObjectMapper()
                .readValue(WebhookSlackBody.from(payload), new TypeReference<>() { });
        assertThat(body).containsOnlyKeys("text");
        return (String) body.get("text");
    }
}
