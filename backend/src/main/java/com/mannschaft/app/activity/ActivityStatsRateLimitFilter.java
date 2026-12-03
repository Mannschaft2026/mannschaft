package com.mannschaft.app.activity;

import com.mannschaft.app.common.ratelimit.AbstractRateLimitFilter;
import com.mannschaft.app.common.ratelimit.RateLimitRule;
import com.mannschaft.app.common.ratelimit.ValkeyRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 活動統計の集計 API のユーザー別レートリミットフィルタ（F06.4 §15.2・CMP-261124-0159）。
 *
 * <p>{@code GET /api/v1/activities/stats} と {@code GET /api/v1/activities/stats/fields} は
 * 指定期間の対象全件を DB で集計するため、連続リクエストで集計負荷がかかる。ユーザーごとに
 * 1 分 30 件までとし、超過は<b>認可・集計の前</b>（コントローラー到達前）に 429 で拒否する。
 * エンドポイントごとに zone を分け、互いのカウントが干渉しないようにする。</p>
 *
 * <p>JWT 認証後に確定した SecurityContext から userId を解決するため、SecurityConfig では
 * {@code addFilterAfter(..., JwtAuthenticationFilter.class)} で登録し、@Component 自動登録は無効化する
 * （{@code MarketMutationRateLimitFilter} と同じく {@code ObjectProvider} 経由。縮小構成でも
 * SecurityConfig の生成を壊さない）。</p>
 */
@Component
public class ActivityStatsRateLimitFilter extends AbstractRateLimitFilter {

    /** 集計 API 1 本あたりの上限（ユーザー単位・毎分）。 */
    static final int CAPACITY_PER_MINUTE = 30;

    private static final String METHOD = "GET";
    private static final Duration WINDOW = Duration.ofMinutes(1);
    private static final String ZONE_PREFIX = "activity-stats:";

    private static final String STATS_PATH = "/api/v1/activities/stats";
    private static final String FIELD_STATS_PATH = "/api/v1/activities/stats/fields";

    public ActivityStatsRateLimitFilter(ObjectProvider<ValkeyRateLimiter> rateLimiterProvider) {
        super(rateLimiterProvider);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return resolveRule(request) == null;
    }

    @Override
    protected RateLimitRule resolveRule(HttpServletRequest request) {
        if (!METHOD.equalsIgnoreCase(request.getMethod())) {
            return null;
        }
        // servletPath + pathInfo の連結で解決する（MockMvc は servletPath が空で pathInfo に全体が入るため、
        // getServletPath() 単独だと対象を取りこぼして制限が静かに効かなくなる）。
        String pathInfo = request.getPathInfo();
        String path = request.getServletPath() + (pathInfo == null ? "" : pathInfo);
        if (STATS_PATH.equals(path)) {
            return new RateLimitRule(ZONE_PREFIX + "stats", CAPACITY_PER_MINUTE, WINDOW);
        }
        if (FIELD_STATS_PATH.equals(path)) {
            return new RateLimitRule(ZONE_PREFIX + "fields", CAPACITY_PER_MINUTE, WINDOW);
        }
        return null;
    }
}
