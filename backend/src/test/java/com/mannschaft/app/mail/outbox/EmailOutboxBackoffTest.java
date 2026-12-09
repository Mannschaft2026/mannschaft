package com.mannschaft.app.mail.outbox;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link EmailOutboxEntity#applyBackoff(Throwable, LocalDateTime)} の遅延戦略テスト。
 *
 * <p>設計書 §7.3 のバックオフ表を厳密に検証する:</p>
 * <pre>
 *   retry=0 → +10s, retry=1 → +30s, retry=2 → +2m,
 *   retry=3 → +10m, retry=4 → +30m, retry=5 → +2h,
 *   retry=6 → DEAD_LETTER
 * </pre>
 */
@DisplayName("EmailOutboxEntity#applyBackoff 単体テスト")
class EmailOutboxBackoffTest {

    /**
     * CMP-261021-1341: 呼び出し側（Service）が注入 Clock から取った基準時刻を渡す。
     * エンティティは現在時刻を自ら取得しないため、次回試行時刻を許容誤差なしで厳密に検証できる。
     */
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 1, 15, 12, 0, 0);

    private EmailOutboxEntity newPending(int initialRetryCount) {
        EmailOutboxEntity entity = EmailOutboxEntity.builder()
                .templateKind("VERIFICATION")
                .locale("ja")
                .toAddress(new byte[]{1, 2, 3})
                .toAddressHash(new byte[32])
                .sourceDomain("auth")
                .idempotencyKey("k" + initialRetryCount)
                .retryCount(initialRetryCount)
                .build();
        EmailOutboxEntity.prepareForEnqueue(entity, NOW.minusMinutes(5));
        entity.markSending(); // SENDING 中に失敗するシナリオ想定
        return entity;
    }

    private void assertNextAttemptAround(LocalDateTime actual, long expectedSeconds) {
        assertThat(actual)
                .as("nextAttemptAt は基準時刻 + %ds であること", expectedSeconds)
                .isEqualTo(NOW.plusSeconds(expectedSeconds));
    }

    @Test
    @DisplayName("retry=0 → 次回 +10s, status=PENDING, retry=1")
    void backoff_retry0() {
        EmailOutboxEntity e = newPending(0);
        e.applyBackoff(new RuntimeException("transient"), NOW);
        assertThat(e.getStatusAsEnum()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(e.getRetryCount()).isEqualTo(1);
        assertNextAttemptAround(e.getNextAttemptAt(), 10);
    }

    @Test
    @DisplayName("retry=1 → 次回 +30s")
    void backoff_retry1() {
        EmailOutboxEntity e = newPending(1);
        e.applyBackoff(new RuntimeException("transient"), NOW);
        assertThat(e.getStatusAsEnum()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(e.getRetryCount()).isEqualTo(2);
        assertNextAttemptAround(e.getNextAttemptAt(), 30);
    }

    @Test
    @DisplayName("retry=2 → 次回 +2分")
    void backoff_retry2() {
        EmailOutboxEntity e = newPending(2);
        e.applyBackoff(new RuntimeException("transient"), NOW);
        assertThat(e.getRetryCount()).isEqualTo(3);
        assertNextAttemptAround(e.getNextAttemptAt(), 120);
    }

    @Test
    @DisplayName("retry=3 → 次回 +10分")
    void backoff_retry3() {
        EmailOutboxEntity e = newPending(3);
        e.applyBackoff(new RuntimeException("transient"), NOW);
        assertThat(e.getRetryCount()).isEqualTo(4);
        assertNextAttemptAround(e.getNextAttemptAt(), 600);
    }

    @Test
    @DisplayName("retry=4 → まだ PENDING, 次回 +30分")
    void backoff_retry4_stillPending() {
        EmailOutboxEntity e = newPending(4);
        e.applyBackoff(new RuntimeException("transient"), NOW);
        assertThat(e.getStatusAsEnum()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(e.getRetryCount()).isEqualTo(5);
        assertNextAttemptAround(e.getNextAttemptAt(), 1800);
    }

    @Test
    @DisplayName("retry=5 (最大失敗回数到達) → DEAD_LETTER に遷移")
    void backoff_retry5_deadLetter() {
        EmailOutboxEntity e = newPending(5);
        LocalDateTime beforeNext = e.getNextAttemptAt();
        e.applyBackoff(new RuntimeException("final transient"), NOW);
        assertThat(e.getStatusAsEnum()).isEqualTo(EmailOutboxStatus.DEAD_LETTER);
        assertThat(e.getRetryCount()).isEqualTo(6);
        // DEAD_LETTER 時は nextAttemptAt を更新しない (設計書 §5.再キューの注意点に倣う)
        assertThat(e.getNextAttemptAt()).isEqualTo(beforeNext);
    }

    @Test
    @DisplayName("applyBackoff は last_error にクラス名 + メッセージを記録する")
    void backoff_recordsLastError() {
        EmailOutboxEntity e = newPending(0);
        e.applyBackoff(new RuntimeException("network timeout"), NOW);
        assertThat(e.getLastError())
                .contains("RuntimeException")
                .contains("network timeout");
    }

    @Test
    @DisplayName("markDeadLetter は即 DEAD_LETTER に遷移する (永久失敗経路)")
    void markDeadLetter_transitions() {
        EmailOutboxEntity e = newPending(0);
        e.markDeadLetter(new RuntimeException("permanent rejection"));
        assertThat(e.getStatusAsEnum()).isEqualTo(EmailOutboxStatus.DEAD_LETTER);
        assertThat(e.getLastError()).contains("permanent rejection");
        // retry_count は加算されない
        assertThat(e.getRetryCount()).isZero();
    }

    @Test
    @DisplayName("markPendingForRetry は status を PENDING に戻すが retry_count はリセットしない")
    void markPendingForRetry_preservesRetryCount() {
        EmailOutboxEntity e = newPending(5);
        e.applyBackoff(new RuntimeException("boom"), NOW);
        assertThat(e.getStatusAsEnum()).isEqualTo(EmailOutboxStatus.DEAD_LETTER);
        LocalDateTime requeuedAt = NOW.plusHours(1);
        e.markPendingForRetry(requeuedAt);
        assertThat(e.getStatusAsEnum()).isEqualTo(EmailOutboxStatus.PENDING);
        // CMP-261021-1341: 再キュー時の次回試行時刻は渡した基準時刻
        assertThat(e.getNextAttemptAt()).isEqualTo(requeuedAt);
        // retry_count はリセットしない (設計書 §5)
        assertThat(e.getRetryCount()).isEqualTo(6);
    }

    @Test
    @DisplayName("prepareForEnqueue は next_attempt_at 未指定なら渡した基準時刻を入れる（CMP-261021-1341）")
    void prepareForEnqueue_setsNextAttemptAtToGivenNow() {
        EmailOutboxEntity entity = EmailOutboxEntity.builder()
                .templateKind("VERIFICATION")
                .locale("ja")
                .toAddress(new byte[]{1, 2, 3})
                .toAddressHash(new byte[32])
                .sourceDomain("auth")
                .idempotencyKey("k-prepare")
                .build();

        EmailOutboxEntity.prepareForEnqueue(entity, NOW);

        assertThat(entity.getStatusAsEnum()).isEqualTo(EmailOutboxStatus.PENDING);
        assertThat(entity.getNextAttemptAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("prepareForEnqueue は指定済みの next_attempt_at を上書きしない")
    void prepareForEnqueue_keepsExplicitNextAttemptAt() {
        LocalDateTime explicit = NOW.plusDays(1);
        EmailOutboxEntity entity = EmailOutboxEntity.builder()
                .templateKind("VERIFICATION")
                .locale("ja")
                .toAddress(new byte[]{1, 2, 3})
                .toAddressHash(new byte[32])
                .sourceDomain("auth")
                .idempotencyKey("k-explicit")
                .nextAttemptAt(explicit)
                .build();

        EmailOutboxEntity.prepareForEnqueue(entity, NOW);

        assertThat(entity.getNextAttemptAt()).isEqualTo(explicit);
    }
}
