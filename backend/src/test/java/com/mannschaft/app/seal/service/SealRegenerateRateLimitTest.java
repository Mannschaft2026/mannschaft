package com.mannschaft.app.seal.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.RetryAfterBusinessException;
import com.mannschaft.app.common.ratelimit.RateLimitResult;
import com.mannschaft.app.common.ratelimit.ValkeyRateLimiter;
import com.mannschaft.app.seal.SealErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

/**
 * {@link SealRegenerateRateLimit} の単体テスト（先行リリース 陣 A4-5 T9。Codex 追補 P2-4）。
 *
 * <p>F05.3 の既存仕様「再生成は 1 時間に 3 回まで」を BE で強制する（閉鎖中も再生成に到達するようになったため）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SealRegenerateRateLimit 単体テスト（A4-5 T9）")
class SealRegenerateRateLimitTest {

    @Mock
    private ValkeyRateLimiter limiter;

    @InjectMocks
    private SealRegenerateRateLimit rateLimit;

    @Test
    @DisplayName("利用者ごとに 1 時間 3 回の枠で数え、枠内なら通す")
    void 枠内なら通す() {
        given(limiter.tryConsume("seal-regenerate", "u:10", 3, Duration.ofHours(1)))
                .willReturn(new RateLimitResult(true, 3, 2, 0L, 3600L));

        assertThatCode(() -> rateLimit.consume(10L)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("枠を超えたら SEAL_011（429）を Retry-After 付きで投げる")
    void 枠を超えたら429() {
        given(limiter.tryConsume("seal-regenerate", "u:10", 3, Duration.ofHours(1)))
                .willReturn(new RateLimitResult(false, 3, 0, 0L, 1200L));

        assertThatThrownBy(() -> rateLimit.consume(10L))
                .isInstanceOf(RetryAfterBusinessException.class)
                .satisfies(ex -> {
                    assertThat(((BusinessException) ex).getErrorCode()).isEqualTo(SealErrorCode.REGENERATE_RATE_LIMITED);
                    assertThat(((RetryAfterBusinessException) ex).getRetryAfterSeconds()).isEqualTo(1200L);
                });
    }
}
