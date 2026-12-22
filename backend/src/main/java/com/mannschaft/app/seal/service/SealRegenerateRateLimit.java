package com.mannschaft.app.seal.service;

import com.mannschaft.app.common.RetryAfterBusinessException;
import com.mannschaft.app.common.ratelimit.RateLimitResult;
import com.mannschaft.app.common.ratelimit.ValkeyRateLimiter;
import com.mannschaft.app.seal.SealErrorCode;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 印鑑の再生成の回数制限（F05.3「1 時間に 3 回まで」。先行リリース 陣 A4-5 T9・Codex 追補 P2-4）。
 *
 * <p>仕様書と画面には「1 時間に 3 回まで」とあったが BE に制限が無かった。マスター裁可（2026-12-17 Q1）で
 * 再生成が閉鎖中にも到達するようになったため、ここで強制する。数えるのは本人確認（パスの userId と認証主体の突合）を
 * 通った要求だけで、他人の userId への要求（403）は本人の枠を消費しない。Valkey 障害時は共通の方針どおり fail-open。</p>
 */
@Component
public class SealRegenerateRateLimit {

    private static final String ZONE = "seal-regenerate";
    private static final int LIMIT_PER_WINDOW = 3;
    private static final Duration WINDOW = Duration.ofHours(1);

    private final ValkeyRateLimiter limiter;

    public SealRegenerateRateLimit(ValkeyRateLimiter limiter) {
        this.limiter = limiter;
    }

    /**
     * 再生成 1 回分を消費する。
     *
     * @param userId 再生成する本人
     * @throws RetryAfterBusinessException 枠を超えたとき（{@code SEAL_011}・429・Retry-After 付き）
     */
    public void consume(Long userId) {
        RateLimitResult result = limiter.tryConsume(ZONE, "u:" + userId, LIMIT_PER_WINDOW, WINDOW);
        if (!result.allowed()) {
            throw new RetryAfterBusinessException(SealErrorCode.REGENERATE_RATE_LIMITED, result.retryAfterSeconds());
        }
    }
}
