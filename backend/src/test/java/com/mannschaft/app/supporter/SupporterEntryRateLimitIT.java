package com.mannschaft.app.supporter;

import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261010-1128 AC-1128-10（レート制限の消費条件。御裁可 E1 = 入口 GET と申請 POST の共通枠 30 回／1 時間・利用者単位）と
 * AC-1128-09 の 429 の優先順位の結合試験（実 MySQL・MockMvc・実フィルタチェーン）。
 *
 * <p>基底は {@code StringRedisTemplate} をモックにしているので、Lua の戻り値をプロセス内のカウンタでスタブして Valkey の代役にする
 * （{@code TeamOrgApplicationRateLimitWiringIT} と同じ方式）。{@code servletPath} は本番（組み込み Tomcat）と同じフルパスを明示する。
 * 消費は応答の {@code X-RateLimit-Remaining}（30 − 消費数）と、カウンタの値で観測する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1128 入口 API と申請のレート制限（30 回／1 時間・消費条件）")
class SupporterEntryRateLimitIT extends RestrictedSupporterItSupport {

    private static final int LIMIT = 30;
    private static final long WINDOW_SECONDS = 3600;

    /** Valkey の代役（redisKey から windowStart を落とした単位のカウンタ）。 */
    private final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();
    /** 呼ばれた redisKey と TTL 引数。 */
    private final List<String[]> calls = new CopyOnWriteArrayList<>();

    @BeforeEach
    void stubValkey() {
        counters.clear();
        calls.clear();
        willAnswer(invocation -> {
            List<?> keys = invocation.getArgument(1);
            String redisKey = String.valueOf(keys.get(0));
            Object[] args = invocation.getArguments();
            calls.add(new String[] {redisKey, args.length > 2 ? String.valueOf(args[2]) : ""});
            String counterKey = redisKey.substring(0, redisKey.lastIndexOf(':'));
            return counters.computeIfAbsent(counterKey, k -> new AtomicLong()).incrementAndGet();
        }).given(redisTemplate).execute(any(RedisScript.class), anyList(), any());
        setColumn(Scope.TEAM, "visibility", "SUPPORTERS_AND_ABOVE");
        setColumn(Scope.ORGANIZATION, "visibility", "PRIVATE");
    }

    private MockHttpServletRequestBuilder withPath(MockHttpServletRequestBuilder builder, String path) {
        return builder.servletPath(path);
    }

    private MvcResult entryRaw(Scope scope, String slug, Long userId) throws Exception {
        String path = "/api/v1/" + scope.path() + "/" + slug + "/supporter-entry";
        MockHttpServletRequestBuilder b = withPath(get(path), path);
        return mockMvc.perform(userId == null ? b : b.with(user(String.valueOf(userId)))).andReturn();
    }

    private MvcResult followRaw(Scope scope, Long userId) throws Exception {
        String path = base(scope) + "/follow";
        MockHttpServletRequestBuilder b = withPath(post(path), path);
        return mockMvc.perform(userId == null ? b : b.with(user(String.valueOf(userId)))).andReturn();
    }

    private static int status(MvcResult r) {
        return r.getResponse().getStatus();
    }

    /** 入口 GET を 1 回投げ（これも 1 消費）、それまでの消費数（この 1 回を含む）を返す。 */
    private long consumedByProbe(Long userId) throws Exception {
        MvcResult probe = entryRaw(Scope.TEAM, fixture.teamSlug, userId);
        assertThat(probe.getResponse().getHeader("X-RateLimit-Limit")).as("入口 GET に枠のヘッダが付く").isEqualTo("30");
        return LIMIT - Long.parseLong(probe.getResponse().getHeader("X-RateLimit-Remaining"));
    }

    // ───────── 上限ちょうど・次の 1 回 ─────────

    @Test
    @DisplayName("AC-1128-10: 入口 GET と申請 POST（チーム・組織）を合わせて 30 回目までは通常の応答、31 回目は 429（Retry-After・X-RateLimit-* 付き）で Controller は実行されない")
    void 三十一回目は429() throws Exception {
        Long caller = newUser();
        for (int i = 1; i <= LIMIT; i++) {
            MvcResult r = switch (i % 4) {
                case 0 -> entryRaw(Scope.TEAM, fixture.teamSlug, caller);
                case 1 -> entryRaw(Scope.ORGANIZATION, fixture.orgSlug, caller);
                case 2 -> entryRaw(Scope.TEAM, NO_SUCH_SLUG, caller);
                default -> entryRaw(Scope.ORGANIZATION, NO_SUCH_SLUG, caller);
            };
            assertThat(status(r)).as("%d 回目", i).isIn(200, 404);
            assertThat(r.getResponse().getHeader("X-RateLimit-Remaining")).as("%d 回目", i)
                    .isEqualTo(String.valueOf(LIMIT - i));
        }
        MvcResult over = followRaw(Scope.TEAM, caller);
        assertThat(status(over)).isEqualTo(429);
        assertThat(over.getResponse().getHeader("Retry-After")).isNotNull().matches("\\d+");
        assertThat(over.getResponse().getHeader("X-RateLimit-Limit")).isEqualTo("30");
        assertThat(over.getResponse().getHeader("X-RateLimit-Remaining")).isEqualTo("0");
        assertThat(allApplications(Scope.TEAM, caller)).as("429 では行を作らない").isZero();
        assertThat(status(entryRaw(Scope.TEAM, fixture.teamSlug, caller))).isEqualTo(429);
    }

    @Test
    @DisplayName("AC-1128-10: 申請 POST の成功 201・重複 409・拒否 403/404 はそれぞれ 1 消費")
    void 申請は結果によらず1消費() throws Exception {
        Long caller = newUser();
        assertThat(status(followRaw(Scope.TEAM, caller))).as("成功").isEqualTo(201);
        assertThat(status(followRaw(Scope.TEAM, caller))).as("重複").isEqualTo(409);
        setColumn(Scope.ORGANIZATION, "supporter_enabled", false);
        assertThat(status(followRaw(Scope.ORGANIZATION, caller))).as("拒否").isEqualTo(403);
        String absentPath = "/api/v1/teams/" + NO_SUCH_SLUG + "/follow";
        assertThat(status(mockMvc.perform(post(absentPath).servletPath(absentPath).with(user(String.valueOf(caller))))
                .andReturn())).as("不在").isEqualTo(404);
        assertThat(consumedByProbe(caller)).as("4 回の申請 + 観測の 1 回").isEqualTo(5);
    }

    @Test
    @DisplayName("AC-1128-10: 入口 GET は資格なし 404・資格あり 200 で同じく 1 消費（存在・不在・資格で消費が同じ）")
    void 入口は資格によらず1消費() throws Exception {
        Long caller = newUser();
        entryRaw(Scope.TEAM, fixture.teamSlug, caller);
        entryRaw(Scope.TEAM, NO_SUCH_SLUG, caller);
        setColumn(Scope.ORGANIZATION, "supporter_enabled", false);
        entryRaw(Scope.ORGANIZATION, fixture.orgSlug, caller);
        assertThat(consumedByProbe(caller)).isEqualTo(4);
    }

    @Test
    @DisplayName("AC-1128-10: DELETE /follow・GET /follow/status・その他の API は消費しない（枠のヘッダも付かない）")
    void 取消と状態取得は消費しない() throws Exception {
        Long caller = newUser();
        insertPending(Scope.TEAM, caller);
        for (int i = 0; i < LIMIT + 5; i++) {
            String status = base(Scope.TEAM) + "/follow/status";
            MvcResult r = mockMvc.perform(get(status).servletPath(status).with(user(String.valueOf(caller)))).andReturn();
            assertThat(r.getResponse().getHeader("X-RateLimit-Limit")).as("状態取得").isNull();
            String detail = base(Scope.TEAM);
            mockMvc.perform(get(detail).servletPath(detail).with(user(String.valueOf(caller)))).andReturn();
        }
        String follow = base(Scope.TEAM) + "/follow";
        MvcResult cancel = mockMvc.perform(delete(follow).servletPath(follow).with(user(String.valueOf(caller))))
                .andReturn();
        assertThat(status(cancel)).isEqualTo(204);
        assertThat(cancel.getResponse().getHeader("X-RateLimit-Limit")).as("取消").isNull();
        assertThat(consumedByProbe(caller)).as("観測の 1 回だけ").isEqualTo(1);
    }

    @Test
    @DisplayName("AC-1128-10: 別の利用者の枠は消費しない")
    void 別の利用者は独立() throws Exception {
        Long first = newUser();
        Long second = newUser();
        for (int i = 0; i < LIMIT + 1; i++) {
            entryRaw(Scope.TEAM, fixture.teamSlug, first);
        }
        assertThat(status(entryRaw(Scope.TEAM, fixture.teamSlug, first))).isEqualTo(429);
        assertThat(consumedByProbe(second)).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-1128-10: 未認証の入口 GET・申請 POST は消費せず 401（IP の枠にも振り替えない＝同じ未認証の他 API と同じ回数しか Valkey を呼ばない）")
    void 未認証は消費しない() throws Exception {
        String status = base(Scope.TEAM) + "/follow/status";
        calls.clear();
        assertThat(status(mockMvc.perform(get(status).servletPath(status)).andReturn())).isEqualTo(401);
        int baseline = calls.size();
        calls.clear();
        assertThat(status(entryRaw(Scope.TEAM, fixture.teamSlug, null))).isEqualTo(401);
        assertThat(status(followRaw(Scope.TEAM, null))).isEqualTo(401);
        assertThat(calls.size()).as("未認証の入口・申請で増えた Valkey 呼び出し: %s",
                calls.stream().map(c -> c[0]).toList()).isEqualTo(baseline * 2);
        // 対照: 認証済みの入口 GET は枠を消費する（未認証の非消費が「経路が無い」ことによる見かけの緑でないことの確認）
        assertThat(consumedByProbe(newUser())).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-1128-10: 窓は 1 時間（キーの窓の開始が 3600 秒刻み、有効期限が 1 時間以上）")
    void 窓は1時間() throws Exception {
        Long caller = newUser();
        calls.clear();
        entryRaw(Scope.TEAM, fixture.teamSlug, caller);
        List<String[]> mine = calls.stream().filter(c -> c[0].contains(":u:" + caller + ":")).toList();
        assertThat(mine).as("この利用者の枠への呼び出し").hasSize(1);
        String key = mine.get(0)[0];
        long windowStart = Long.parseLong(key.substring(key.lastIndexOf(':') + 1));
        assertThat(windowStart % WINDOW_SECONDS).as("窓の開始は 1 時間刻み").isZero();
        assertThat(Long.parseLong(mine.get(0)[1])).as("有効期限").isBetween(WINDOW_SECONDS, 2 * WINDOW_SECONDS);
    }

    @Test
    @DisplayName("AC-1128-10: Valkey 障害時は共通基盤どおり素通し（fail-open。31 回目以降も 429 にならない）")
    void 障害時は素通し() throws Exception {
        willThrow(new RedisConnectionFailureException("試練: Valkey 障害")).given(redisTemplate)
                .execute(any(RedisScript.class), anyList(), any());
        Long caller = newUser();
        for (int i = 0; i < LIMIT + 3; i++) {
            assertThat(status(entryRaw(Scope.TEAM, fixture.teamSlug, caller))).as("%d 回目", i + 1).isEqualTo(200);
        }
    }

    // ───────── AC-09 の組合せ ─────────

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC-1128-09/10: 閉鎖中の認証済みの要求も 1 消費（403 FEATURE_GATE_001）、上限超過かつ閉鎖中は 429")
    void 閉鎖中も消費し上限超過は429が先() throws Exception {
        Long caller = newUser();
        for (int i = 1; i <= LIMIT; i++) {
            MvcResult r = entryRaw(Scope.TEAM, fixture.teamSlug, caller);
            assertThat(status(r)).as("%d 回目", i).isEqualTo(403);
            assertThat(r.getResponse().getHeader("X-RateLimit-Remaining")).isEqualTo(String.valueOf(LIMIT - i));
        }
        assertThat(status(entryRaw(Scope.TEAM, fixture.teamSlug, caller))).isEqualTo(429);
        assertThat(status(followRaw(Scope.ORGANIZATION, caller))).isEqualTo(429);
    }
}
