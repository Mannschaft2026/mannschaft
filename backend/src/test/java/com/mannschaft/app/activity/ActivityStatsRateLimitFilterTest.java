package com.mannschaft.app.activity;

import com.mannschaft.app.common.ratelimit.RateLimitRule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** {@link ActivityStatsRateLimitFilter} の対象判定（毎分30件・集計 API 2 本だけ）。 */
@DisplayName("活動統計レート制限フィルタの対象判定")
class ActivityStatsRateLimitFilterTest {

    @SuppressWarnings("unchecked")
    private final ActivityStatsRateLimitFilter filter = new ActivityStatsRateLimitFilter(mock(ObjectProvider.class));

    private static MockHttpServletRequest request(String method, String servletPath, String pathInfo) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, servletPath + (pathInfo == null ? "" : pathInfo));
        request.setServletPath(servletPath);
        request.setPathInfo(pathInfo);
        return request;
    }

    @Test
    @DisplayName("GET /stats と /stats/fields は毎分30件。zone は別。servletPath が空の MockMvc 形でも対象になる")
    void 集計APIは30件() {
        for (MockHttpServletRequest request : new MockHttpServletRequest[]{
                request("GET", "/api/v1/activities/stats", null),
                request("GET", "", "/api/v1/activities/stats")}) {
            RateLimitRule rule = filter.resolveRule(request);
            assertThat(rule).isNotNull();
            assertThat(rule.limit()).isEqualTo(30);
            assertThat(rule.window()).isEqualTo(Duration.ofMinutes(1));
            assertThat(filter.shouldNotFilter(request)).isFalse();
        }
        assertThat(filter.resolveRule(request("GET", "/api/v1/activities/stats/fields", null)).zone())
                .isNotEqualTo(filter.resolveRule(request("GET", "/api/v1/activities/stats", null)).zone());
    }

    @Test
    @DisplayName("設定・エクスポート・別メソッド・無関係パスは対象外")
    void 対象外() {
        for (MockHttpServletRequest request : new MockHttpServletRequest[]{
                request("GET", "/api/v1/activities/stats/settings", null),
                request("GET", "/api/v1/activities/export", null),
                request("PUT", "/api/v1/activities/stats", null),
                request("GET", "/api/v1/activities", null)}) {
            assertThat(filter.resolveRule(request)).as(request.getRequestURI()).isNull();
            assertThat(filter.shouldNotFilter(request)).isTrue();
        }
    }
}
