package com.mannschaft.app.webhook.entity;

import com.mannschaft.app.webhook.WebhookDeliveryFormat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Webhook 宛先の自動停止と再開")
class WebhookEndpointEntityTest {

    private static final Instant NOW = Instant.parse("2026-12-26T00:00:00Z");

    @Test
    @DisplayName("最終失敗が9回では止まらず、連続10回目で止まる")
    void 連続10回で停止() {
        WebhookEndpointEntity endpoint = endpoint();
        for (int i = 1; i <= 9; i++) {
            assertThat(endpoint.recordFinalFailure(NOW.plusSeconds(i))).isFalse();
        }
        assertThat(endpoint.isActive()).isTrue();
        assertThat(endpoint.getConsecutiveFailureCount()).isEqualTo(9);
        assertThat(endpoint.getAutoDisabledAt()).isNull();

        Instant tenth = NOW.plusSeconds(10);
        assertThat(endpoint.recordFinalFailure(tenth)).as("この呼び出しで停止した").isTrue();
        assertThat(endpoint.isActive()).isFalse();
        assertThat(endpoint.getConsecutiveFailureCount()).isEqualTo(10);
        assertThat(endpoint.getAutoDisabledAt()).isEqualTo(tenth);
        assertThat(endpoint.getLastFailureAt()).isEqualTo(tenth);
    }

    @Test
    @DisplayName("停止済みの宛先が続けて失敗しても、停止は1回だけで時刻も変わらない")
    void 停止は一度だけ() {
        WebhookEndpointEntity endpoint = failed(10);
        Instant disabledAt = endpoint.getAutoDisabledAt();
        assertThat(endpoint.recordFinalFailure(NOW.plusSeconds(60))).isFalse();
        assertThat(endpoint.getAutoDisabledAt()).isEqualTo(disabledAt);
    }

    @Test
    @DisplayName("手動で無効にした宛先は、10回目でも自動停止の扱いにしない")
    void 手動無効は自動停止にしない() {
        WebhookEndpointEntity endpoint = failed(9);
        endpoint.deactivate();
        assertThat(endpoint.recordFinalFailure(NOW)).isFalse();
        assertThat(endpoint.getAutoDisabledAt()).isNull();
    }

    @Test
    @DisplayName("前の失敗から24時間未満なら続けて数え、24時間ちょうどで1から数え直す")
    void 二十四時間の境界() {
        WebhookEndpointEntity justBefore = failed(9);
        assertThat(justBefore.recordFinalFailure(NOW.plus(Duration.ofHours(24)).minusNanos(1000))).isTrue();

        WebhookEndpointEntity exactly = failed(9);
        assertThat(exactly.recordFinalFailure(NOW.plus(Duration.ofHours(24)))).isFalse();
        assertThat(exactly.getConsecutiveFailureCount()).isEqualTo(1);
        assertThat(exactly.isActive()).isTrue();
    }

    @Test
    @DisplayName("途中で成功すると0に戻る")
    void 成功で0に戻る() {
        WebhookEndpointEntity endpoint = failed(9);
        endpoint.resetFailureCount();
        assertThat(endpoint.getConsecutiveFailureCount()).isZero();
        assertThat(endpoint.recordFinalFailure(NOW)).isFalse();
        assertThat(endpoint.getConsecutiveFailureCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("再開すると有効に戻り、回数と停止時刻が消える")
    void 再開() {
        WebhookEndpointEntity endpoint = failed(10);
        endpoint.activate();
        assertThat(endpoint.isActive()).isTrue();
        assertThat(endpoint.getConsecutiveFailureCount()).isZero();
        assertThat(endpoint.getAutoDisabledAt()).isNull();
    }

    @Test
    @DisplayName("有効な宛先を有効のまま保存しても、数えた回数は消えない")
    void 有効のままの保存では回数を消さない() {
        WebhookEndpointEntity endpoint = failed(9);
        endpoint.activate();
        assertThat(endpoint.getConsecutiveFailureCount()).isEqualTo(9);
    }

    @Test
    @DisplayName("配信形式の既定は GENERIC")
    void 既定の形式() {
        assertThat(endpoint().getDeliveryFormat()).isEqualTo(WebhookDeliveryFormat.GENERIC);
    }

    private static WebhookEndpointEntity failed(int times) {
        WebhookEndpointEntity endpoint = endpoint();
        for (int i = 0; i < times; i++) {
            endpoint.recordFinalFailure(NOW);
        }
        return endpoint;
    }

    private static WebhookEndpointEntity endpoint() {
        return WebhookEndpointEntity.builder()
                .scopeType("TEAM").scopeId(1L).name("宛先").url("https://203.0.113.10/hook")
                .signingSecret("secret").createdBy(1L).build();
    }
}
