package com.mannschaft.app.webhook;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Webhook イベント種別の識別子")
class WebhookEventTypeTest {

    @ParameterizedTest
    @CsvSource({
            "MEMBER_JOINED,TEAM,team.member.joined",
            "MEMBER_LEFT,TEAM,team.member.left",
            "EVENT_CREATED,TEAM,team.event.created",
            "SCHEDULE_UPDATED,TEAM,team.schedule.updated",
            "MEMBER_JOINED,ORGANIZATION,organization.member.joined",
            "MEMBER_LEFT,ORGANIZATION,organization.member.left",
            "EVENT_CREATED,ORGANIZATION,organization.event.created",
            "SCHEDULE_UPDATED,ORGANIZATION,organization.schedule.updated"
    })
    @DisplayName("scope ごとの識別子に変換でき、識別子から元に戻せる")
    void 識別子と相互に変換できる(WebhookEventType type, String scopeType, String key) {
        assertThat(type.keyFor(scopeType)).isEqualTo(key);
        assertThat(WebhookEventType.fromKey(scopeType, key)).contains(type);
    }

    @Test
    @DisplayName("種別は4種類だけ")
    void 種別は4種類() {
        assertThat(WebhookEventType.values()).hasSize(4);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "organization.member.joined", "member.joined", "MEMBER_JOINED",
            "team.payment.received", "team.post.published", "team.form.submitted", "TEAM.MEMBER.JOINED"})
    @DisplayName("scope と接頭辞が違うもの・廃止した種別・別の形は受け付けない")
    void 対象外の識別子は空を返す(String key) {
        assertThat(WebhookEventType.fromKey("TEAM", key)).isEmpty();
    }

    @Test
    @DisplayName("チームと組織以外の scope では、識別子を作れず、読み取りは空になる")
    void 未知のscope() {
        assertThatThrownBy(() -> WebhookEventType.MEMBER_JOINED.keyFor("PERSONAL"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(WebhookEventType.fromKey("PERSONAL", "personal.member.joined")).isEmpty();
        assertThat(WebhookEventType.fromKey(null, "team.member.joined")).isEmpty();
    }
}
