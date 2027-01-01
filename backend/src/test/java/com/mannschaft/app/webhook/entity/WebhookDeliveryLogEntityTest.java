package com.mannschaft.app.webhook.entity;

import com.mannschaft.app.webhook.DeliveryStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Webhook 配信ログの状態遷移")
class WebhookDeliveryLogEntityTest {

    private static final Instant NOW = Instant.parse("2026-12-26T00:00:00Z");
    private static final String EVENT_ID = "00000000-0000-7000-8000-000000000001";

    @ParameterizedTest
    @EnumSource(value = DeliveryStatus.class, names = {"PENDING", "RETRYING"})
    @DisplayName("送信待ちを claim すると SENDING になり、世代と時刻が入る")
    void claimできる(DeliveryStatus status) {
        WebhookDeliveryLogEntity row = row(status, NOW);
        UUID token = UUID.randomUUID();

        row.claim(token, NOW);

        assertThat(row.getDeliveryStatus()).isEqualTo(DeliveryStatus.SENDING);
        assertThat(row.getClaimToken()).isEqualTo(token);
        assertThat(row.getClaimedAt()).isEqualTo(NOW);
    }

    @ParameterizedTest
    @EnumSource(value = DeliveryStatus.class, names = {"SENDING", "SUCCESS", "FAILED"})
    @DisplayName("送信待ち以外は claim できない")
    void 送信待ち以外はclaimできない(DeliveryStatus status) {
        WebhookDeliveryLogEntity row = row(status, NOW);
        assertThatThrownBy(() -> row.claim(UUID.randomUUID(), NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("送信時刻の直前は claim できず、ちょうどで claim できる")
    void 送信時刻の境界() {
        WebhookDeliveryLogEntity row = row(DeliveryStatus.RETRYING, NOW);
        assertThatThrownBy(() -> row.claim(UUID.randomUUID(), NOW.minusNanos(1000)))
                .isInstanceOf(IllegalStateException.class);
        row.claim(UUID.randomUUID(), NOW);
        assertThat(row.getDeliveryStatus()).isEqualTo(DeliveryStatus.SENDING);

        assertThatThrownBy(() -> row(DeliveryStatus.RETRYING, null).claim(UUID.randomUUID(), NOW))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("成功すると SUCCESS になり、前回の失敗内容・次回時刻・claim が消える")
    void 成功() {
        WebhookDeliveryLogEntity row = row(DeliveryStatus.PENDING, NOW);
        row.claim(UUID.randomUUID(), NOW);
        row.markFailed(500, "HTTP エラー", NOW);
        row.claim(UUID.randomUUID(), NOW.plusSeconds(60));

        row.markSucceeded(204);

        assertThat(row.getDeliveryStatus()).isEqualTo(DeliveryStatus.SUCCESS);
        assertThat(row.getResponseStatus()).isEqualTo(204);
        assertThat(row.getErrorMessage()).isNull();
        assertThat(row.getNextAttemptAt()).isNull();
        assertThat(row.getRetryCount()).isEqualTo(1);
        assertNoClaim(row);
    }

    @Test
    @DisplayName("失敗は1分・5分・30分後に再送し、4回目で FAILED になる")
    void 再送予約と最終失敗() {
        WebhookDeliveryLogEntity row = row(DeliveryStatus.PENDING, NOW);
        Instant at = NOW;
        int retry = 0;
        for (Duration delay : new Duration[]{
                Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30)}) {
            row.claim(UUID.randomUUID(), at);
            assertThat(row.markFailed(404, "HTTP エラー", at)).as("まだ最終失敗ではない").isFalse();
            assertThat(row.getDeliveryStatus()).isEqualTo(DeliveryStatus.RETRYING);
            assertThat(row.getRetryCount()).isEqualTo(++retry);
            assertThat(row.getNextAttemptAt()).isEqualTo(at.plus(delay));
            assertThat(row.getResponseStatus()).isEqualTo(404);
            assertThat(row.getErrorMessage()).isEqualTo("HTTP エラー");
            assertNoClaim(row);
            at = row.getNextAttemptAt();
        }

        row.claim(UUID.randomUUID(), at);
        assertThat(row.markFailed(null, "タイムアウト", at)).as("4回目の失敗は最終失敗").isTrue();
        assertThat(row.getDeliveryStatus()).isEqualTo(DeliveryStatus.FAILED);
        assertThat(row.getRetryCount()).isEqualTo(3);
        assertThat(row.getNextAttemptAt()).isNull();
        assertThat(row.getResponseStatus()).isNull();
        assertThat(row.getErrorMessage()).isEqualTo("タイムアウト");
        assertThat(row.getEventId()).isEqualTo(EVENT_ID);
        assertNoClaim(row);
    }

    @ParameterizedTest
    @EnumSource(value = DeliveryStatus.class, names = {"PENDING", "RETRYING", "SUCCESS", "FAILED"})
    @DisplayName("送信中でない行には結果を書けない")
    void 送信中以外は結果を書けない(DeliveryStatus status) {
        WebhookDeliveryLogEntity row = row(status, NOW);
        assertThatThrownBy(() -> row.markSucceeded(200)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> row.markFailed(500, "HTTP エラー", NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(row.getDeliveryStatus()).isEqualTo(status);
    }

    @ParameterizedTest
    @EnumSource(value = DeliveryStatus.class, names = {"PENDING", "RETRYING", "SENDING"})
    @DisplayName("終わっていない行は、送らずに FAILED で終えられ、再送回数は変わらない")
    void 送らずに終える(DeliveryStatus status) {
        WebhookDeliveryLogEntity row = row(status, NOW);
        int retryCount = row.getRetryCount();

        row.markDiscarded("期限切れ");

        assertThat(row.getDeliveryStatus()).isEqualTo(DeliveryStatus.FAILED);
        assertThat(row.getErrorMessage()).isEqualTo("期限切れ");
        assertThat(row.getNextAttemptAt()).isNull();
        assertThat(row.getRetryCount()).isEqualTo(retryCount);
        assertNoClaim(row);
    }

    @ParameterizedTest
    @EnumSource(value = DeliveryStatus.class, names = {"SUCCESS", "FAILED"})
    @DisplayName("終わった行の結果は、送らずに終える操作で上書きできない")
    void 終わった行は変えない(DeliveryStatus status) {
        WebhookDeliveryLogEntity row = row(status, NOW);
        assertThatThrownBy(() -> row.markDiscarded("期限切れ")).isInstanceOf(IllegalStateException.class);
        assertThat(row.getDeliveryStatus()).isEqualTo(status);
    }

    @Test
    @DisplayName("手動再送は FAILED の行を同じ event_id のまま PENDING に戻し、再送回数を数え直す")
    void 手動再送() {
        WebhookDeliveryLogEntity row = row(DeliveryStatus.PENDING, NOW).toBuilder()
                .deliveryStatus(DeliveryStatus.FAILED).nextAttemptAt(null)
                .retryCount(3).responseStatus(500).errorMessage("HTTP エラー").build();
        Instant later = NOW.plusSeconds(86_400);

        row.requeueManually(later);

        assertThat(row.getDeliveryStatus()).isEqualTo(DeliveryStatus.PENDING);
        assertThat(row.getEventId()).isEqualTo(EVENT_ID);
        assertThat(row.getRetryCount()).isZero();
        assertThat(row.getNextAttemptAt()).isEqualTo(later);
        assertThat(row.getResponseStatus()).isNull();
        assertThat(row.getErrorMessage()).isNull();
    }

    @ParameterizedTest
    @EnumSource(value = DeliveryStatus.class, names = {"PENDING", "SENDING", "RETRYING", "SUCCESS"})
    @DisplayName("FAILED 以外は手動再送できない")
    void FAILED以外は手動再送できない(DeliveryStatus status) {
        WebhookDeliveryLogEntity row = row(status, NOW);
        assertThatThrownBy(() -> row.requeueManually(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(row.getDeliveryStatus()).isEqualTo(status);
    }

    private static void assertNoClaim(WebhookDeliveryLogEntity row) {
        assertThat(row.getClaimToken()).isNull();
        assertThat(row.getClaimedAt()).isNull();
    }

    private static WebhookDeliveryLogEntity row(DeliveryStatus status, Instant nextAttemptAt) {
        return WebhookDeliveryLogEntity.builder()
                .endpointId(1L).eventType("team.member.joined").eventId(EVENT_ID)
                .requestPayload("{}").deliveryStatus(status).nextAttemptAt(nextAttemptAt).build();
    }
}
