package com.mannschaft.app.activity;

import com.mannschaft.app.activity.service.ActivityStatsService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import com.mannschaft.app.common.ratelimit.RateLimitResult;
import com.mannschaft.app.common.ratelimit.ValkeyRateLimiter;
import java.time.Duration;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261124-0159 検分指摘: 活動統計の集計 API はユーザーごとに毎分 30 件まで（F06.4 §15.2）。
 * 超過は認可・集計の前（コントローラー到達前）に 429 で拒否される。
 *
 * <p>共通基底は {@code StringRedisTemplate} を Mock 化しているため、{@code ValkeyRateLimiter} の判定を
 * zone+主体キーごとの実カウンタで再現し、Spring Security のフィルタ連鎖（実フィルタ）を通す。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 活動統計のレート制限（毎分30件/ユーザー）")
class ActivityStatsRateLimitIT extends AbstractMySqlIntegrationTest {

    private static final int LIMIT = 30;

    @Autowired private MockMvc mvc;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;
    @MockitoSpyBean private ActivityStatsService statsService;
    @MockitoBean private ValkeyRateLimiter rateLimiter;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(t -> fixture = ScopeContentFixture.create(em));
        Map<String, AtomicLong> counters = new ConcurrentHashMap<>();
        when(rateLimiter.tryConsume(anyString(), anyString(), anyInt(), any(Duration.class)))
                .thenAnswer(inv -> {
                    String zone = inv.getArgument(0);
                    String key = inv.getArgument(1);
                    int limit = inv.getArgument(2);
                    long count = counters.computeIfAbsent(zone + "|" + key, k -> new AtomicLong()).incrementAndGet();
                    return new RateLimitResult(count <= limit, limit, Math.max(0, limit - count), 1_750_000_020L, 20L);
                });
    }

    @AfterEach
    void tearDown() {
        if (fixture != null) {
            tx.executeWithoutResult(t -> fixture.delete(em));
        }
    }

    @Test
    @DisplayName("/stats は同一ユーザー 30 件目まで 200、31 件目は集計に入る前に 429。他ユーザーは影響を受けない")
    void 統計は毎分30件を超えると集計前に429() throws Exception {
        Long member = fixture.user(Actor.MEMBER);
        for (int i = 1; i <= LIMIT; i++) {
            assertThat(call("/api/v1/activities/stats", member).getResponse().getStatus()).as("%d 件目", i).isEqualTo(200);
        }
        clearInvocations(statsService);

        MvcResult limited = call("/api/v1/activities/stats", member);
        assertThat(limited.getResponse().getStatus()).isEqualTo(429);
        assertThat(limited.getResponse().getHeader("Retry-After")).isNotNull();
        assertThat(limited.getResponse().getHeader("X-RateLimit-Limit")).isEqualTo(String.valueOf(LIMIT));
        verify(statsService, never()).getStats(any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean());

        // 別ユーザーは自分の枠で通る
        assertThat(call("/api/v1/activities/stats", fixture.user(Actor.ADMIN)).getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("権限のない利用者も 31 件目は 429（認可より前）。30 件目までは部外者と同じ 403")
    void 権限なしでも制限は先に効く() throws Exception {
        Long outsider = fixture.user(Actor.OUTSIDER);
        for (int i = 1; i <= LIMIT; i++) {
            assertThat(call("/api/v1/activities/stats", outsider).getResponse().getStatus()).as("%d 件目", i).isEqualTo(403);
        }
        assertThat(call("/api/v1/activities/stats", outsider).getResponse().getStatus()).isEqualTo(429);
    }

    @Test
    @DisplayName("/stats/fields も毎分30件。/stats の消費とは別枠")
    void フィールド集計も毎分30件() throws Exception {
        Long member = fixture.user(Actor.MEMBER);
        for (int i = 1; i <= LIMIT; i++) {
            assertThat(call("/api/v1/activities/stats", member).getResponse().getStatus()).isEqualTo(200);
        }
        // /stats を使い切っても /stats/fields はまだ通る（認可は通過し、入力検証等の 4xx であっても 429 ではない）
        for (int i = 1; i <= LIMIT; i++) {
            assertThat(call("/api/v1/activities/stats/fields", member).getResponse().getStatus())
                    .as("fields %d 件目", i).isNotEqualTo(429);
        }
        assertThat(call("/api/v1/activities/stats/fields", member).getResponse().getStatus()).isEqualTo(429);
    }

    private MvcResult call(String path, Long userId) throws Exception {
        MockHttpServletRequestBuilder request = get(path)
                .param("scope_type", "TEAM").param("scope_id", fixture.teamId.toString())
                .param("date_from", "2026-03-01").param("date_to", "2026-03-31");
        if (path.endsWith("/fields")) {
            request = request.param("template_id", "1").param("field_key", "score");
        }
        return mvc.perform(request.with(user(String.valueOf(userId)))).andReturn();
    }
}
