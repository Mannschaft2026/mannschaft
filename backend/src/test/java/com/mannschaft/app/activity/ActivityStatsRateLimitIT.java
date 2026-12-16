package com.mannschaft.app.activity;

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
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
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
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261124-0159 検分指摘: 活動統計の集計 API はユーザーごとに毎分 30 件まで（F06.4 §15.2）。
 * 超過は認可・集計の前（コントローラー到達前）に 429 で拒否される。
 *
 * <p>共通基底が Mock 化している {@code StringRedisTemplate} の Lua 実行（INCR）をキーごとの実カウンタで再現し、
 * 実の {@code ValkeyRateLimiter} と Spring Security のフィルタ連鎖（実フィルタ）を通す。
 * {@code @MockitoBean}/{@code @MockitoSpyBean} を足すとテストコンテキストの構成キーが1つ増え、
 * 構成キーのラチェット（ContextOverrideCensusGuardTest・CMP-261111-0508）が赤になるため、基底の Mock の再利用に留める。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@SuppressWarnings({"unchecked", "rawtypes"})
@DisplayName("CMP-261124-0159 活動統計のレート制限（毎分30件/ユーザー）")
class ActivityStatsRateLimitIT extends AbstractMySqlIntegrationTest {

    private static final int LIMIT = 30;

    @Autowired private MockMvc mvc;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;
    @Autowired private StringRedisTemplate redisTemplate;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(t -> fixture = ScopeContentFixture.create(em));
        Map<String, AtomicLong> counters = new ConcurrentHashMap<>();
        // 実キーは "mannschaft:rate:{zone}:{主体}:{窓の開始秒}"。分の境目で数え直されて不安定にならないよう窓の開始秒を外して数える
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString()))
                .thenAnswer(inv -> {
                    String redisKey = (String) ((java.util.List<?>) inv.getArgument(1)).get(0);
                    String counterKey = redisKey.substring(0, redisKey.lastIndexOf(':'));
                    return counters.computeIfAbsent(counterKey, k -> new AtomicLong()).incrementAndGet();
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
        // 初回呼び出しはクラスロード・接続確立で重く、集計の 3 秒タイムアウト（F06.4 §15.2）に掛かり得るため、
        // 別ユーザー（別の枠）で一度温めてから数える。結果は検証しない（検証対象は MEMBER の 30/31 件目）
        call("/api/v1/activities/stats", fixture.user(Actor.ADMIN));
        for (int i = 1; i <= LIMIT; i++) {
            MvcResult ok = call("/api/v1/activities/stats", member);
            assertThat(ok.getResponse().getStatus()).as("%d 件目", i).isEqualTo(200);
            assertThat(ok.getHandler()).as("%d 件目はコントローラーに到達する", i).isNotNull();
        }

        // 構成キーを増やさず（Mock/Spy を足さず）集計が走らないことを確かめる:
        // (1) 31 件目はハンドラ（コントローラー）に到達しない
        // (2) 31 件目の MockMvc 呼び出しの間にこのスレッドが発行した SQL が 0 件
        //     （全体カウントではなく呼び出しスレッド限定の捕捉なので、非同期リスナーの SQL を拾わず設定も残さない）
        MvcResult limited;
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            limited = call("/api/v1/activities/stats", member);
            assertThat(capture.capturedSqls()).as("31 件目で集計クエリが実行されない").isEmpty();
        }
        assertThat(limited.getHandler()).as("31 件目はコントローラー到達前に拒否される").isNull();
        assertThat(limited.getResponse().getStatus()).isEqualTo(429);
        assertThat(limited.getResponse().getHeader("Retry-After")).isNotNull();
        assertThat(limited.getResponse().getHeader("X-RateLimit-Limit")).isEqualTo(String.valueOf(LIMIT));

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
