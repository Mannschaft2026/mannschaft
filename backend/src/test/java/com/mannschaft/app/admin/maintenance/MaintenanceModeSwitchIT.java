package com.mannschaft.app.admin.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.admin.MaintenanceMode;
import com.mannschaft.app.admin.MaintenanceStatus;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.entity.MaintenanceScheduleEntity;
import com.mannschaft.app.admin.service.MaintenanceModeStateHolder;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.support.test.BoundSqlCapture;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpMethod;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/**
 * CMP-261224-2207 試練: 稼働モードの切替・伝わり方・障害時（AC-13・18〜22）。
 *
 * <p>共通基底が外部依存として差し替えている {@code StringRedisTemplate} を、実 Valkey（Testcontainers）への委譲に
 * つなぎ替える（{@code PasskeyLoginContractIT} と同じ方式。構成キーを増やさない）。停止は、誰も待ち受けていない
 * ポートへの実接続の失敗で再現する。「別のサーバー」は、同じ DB・Valkey を見る
 * {@link MaintenanceModeStateHolder} をもう1つ作って再現する。</p>
 */
@DisplayName("稼働モード: 切替と伝わり方（AC-13・18〜22）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MaintenanceModeSwitchIT extends AbstractMaintenanceModeIT {

    /** 「5秒以内」の判定。待ち合わせの間隔と CI の遅れの分だけ1秒の余裕を足す。 */
    private static final Duration WITHIN_5_SECONDS = Duration.ofSeconds(6);
    private static final String KEY = MaintenanceModeStateHolder.VALKEY_KEY;

    @SuppressWarnings("resource")
    private static final GenericContainer<?> VALKEY = new GenericContainer<>(
            DockerImageName.parse("valkey/valkey:8-alpine")).withExposedPorts(6379);
    private static LettuceConnectionFactory liveConnection;
    private static LettuceConnectionFactory deadConnection;

    private StringRedisTemplate live;
    private ValueOperations<String, String> liveOps;

    @BeforeEach
    void connectValkey() {
        if (!VALKEY.isRunning()) {
            VALKEY.start();
            liveConnection = connect(VALKEY.getHost(), VALKEY.getMappedPort(6379));
            deadConnection = connect("127.0.0.1", 1);
        }
        live = new StringRedisTemplate(liveConnection);
        valkeyIsAlive();
        live.delete(KEY);
        mode.enter(SystemOperationMode.NORMAL);
    }

    @AfterEach
    void clearValkey() {
        valkeyIsAlive(); // 停止させたまま終わる試練があっても、基底の後始末（写しの削除）は生きた接続で行う
        live.delete(KEY);
        live.delete(live.keys("mannschaft:rate:*"));
    }

    @AfterAll
    static void closeConnections() {
        if (liveConnection != null) {
            liveConnection.destroy();
            deadConnection.destroy();
        }
    }

    // ===== AC-13 開始・完了 =====

    @ParameterizedTest(name = "{0}")
    @EnumSource(MaintenanceMode.class)
    @DisplayName("AC-13: 「開始」でその予定のモードが効き、「完了」で通常に戻る")
    void AC13_開始と完了がアクセスに効く(MaintenanceMode planned) throws Exception {
        SystemOperationMode target = SystemOperationMode.valueOf(planned.name());
        MaintenanceScheduleEntity schedule = mode.schedule(planned, MaintenanceStatus.SCHEDULED,
                Duration.ofMinutes(5), Duration.ofMinutes(65));

        assertThat(statusOf(activate(schedule))).as("開始").isEqualTo(200);

        assertThat(mode.statusInDb(schedule.getId())).isEqualTo("ACTIVE");
        assertThat(mode.modeInDb()).as("正本の状態").isEqualTo(target.name());
        await().atMost(WITHIN_5_SECONDS).untilAsserted(() ->
                assertBlocked(post(TODOS, memberToken, todoJson("止まる")), target, "POST"));
        assertThat(statusOf(get(MY_TODOS, memberToken))).as("GET")
                .isEqualTo(target == SystemOperationMode.READ_ONLY ? 200 : 503);

        assertThat(statusOf(complete(schedule))).as("完了").isEqualTo(200);

        assertThat(mode.modeInDb()).isEqualTo("NORMAL");
        await().atMost(WITHIN_5_SECONDS).untilAsserted(() ->
                assertThat(statusOf(post(TODOS, memberToken, todoJson("通る")))).isEqualTo(201));
    }

    @Test
    @DisplayName("AC-13: 開始・完了は別のサーバーにも5秒以内に伝わる")
    void AC13_別のサーバーにも5秒以内に伝わる() throws Exception {
        MaintenanceModeStateHolder otherServer = anotherServer();
        MaintenanceScheduleEntity schedule = mode.schedule(MaintenanceMode.MAINTENANCE, MaintenanceStatus.SCHEDULED,
                Duration.ofMinutes(5), Duration.ofMinutes(65));
        assertThat(otherServer.current().mode()).as("前提: 直前に通常と読んでいる").isEqualTo(SystemOperationMode.NORMAL);

        assertThat(statusOf(activate(schedule))).isEqualTo(200);

        assertSees(otherServer, SystemOperationMode.MAINTENANCE, "開始");
        assertThat(otherServer.current().scheduleId()).isEqualTo(schedule.getId());
        assertThat(otherServer.current().endsAt()).as("Retry-After の元になる終了予定").isNotNull();

        assertThat(statusOf(complete(schedule))).isEqualTo(200);

        assertSees(otherServer, SystemOperationMode.NORMAL, "完了");
    }

    @Test
    @DisplayName("AC-13: Valkey を更新できなくても切替は成功し、写しの期限（最長30秒）が切れれば5秒以内（計35秒以内）に伝わる")
    void AC13_Valkey更新に失敗しても35秒以内に伝わる() throws Exception {
        MaintenanceModeStateHolder otherServer = anotherServer();
        MaintenanceScheduleEntity schedule = mode.schedule(MaintenanceMode.MAINTENANCE, MaintenanceStatus.SCHEDULED,
                Duration.ofMinutes(5), Duration.ofMinutes(65));
        assertThat(otherServer.current().mode()).isEqualTo(SystemOperationMode.NORMAL);

        valkeyIsDown();
        MvcResult activated = activate(schedule);
        valkeyIsAlive();

        assertThat(statusOf(activated)).as("Valkey の障害で切替は失敗しない").isEqualTo(200);
        assertThat(mode.modeInDb()).isEqualTo("MAINTENANCE");
        // 古い写しが残っていれば、その期限は30秒以内。30秒待つ代わりに、期限切れをキーの削除で再現する。
        if (Boolean.TRUE.equals(live.hasKey(KEY))) {
            assertThat(live.getExpire(KEY, TimeUnit.SECONDS)).as("古い写しの残り期限").isBetween(0L, 30L);
            live.delete(KEY);
        }
        assertSees(otherServer, SystemOperationMode.MAINTENANCE, "期限切れ後");
    }

    @Test
    @DisplayName("AC-13: 切替後の Valkey の写しには30秒以内の有効期限が付く")
    void AC13_写しに有効期限が付く() throws Exception {
        assertThat(statusOf(put("{\"mode\":\"READ_ONLY\"}"))).isEqualTo(200);

        assertThat(live.hasKey(KEY)).as("写しが置かれる").isTrue();
        assertThat(live.getExpire(KEY, TimeUnit.SECONDS)).isBetween(1L, 30L);
    }

    @Test
    @DisplayName("AC-13: 予定の実施中に別のモードへ即時切替しても、「完了」で通常に戻る")
    void AC13_実施中の別モードへの切替は完了で戻る() throws Exception {
        MaintenanceScheduleEntity schedule = mode.schedule(MaintenanceMode.MAINTENANCE, MaintenanceStatus.SCHEDULED,
                Duration.ofMinutes(5), Duration.ofMinutes(65));
        assertThat(statusOf(activate(schedule))).isEqualTo(200);

        assertThat(statusOf(put("{\"mode\":\"READ_ONLY\"}"))).isEqualTo(200);
        assertThat(mode.modeInDb()).isEqualTo("READ_ONLY");
        assertThat(statusOf(complete(schedule))).isEqualTo(200);

        assertThat(mode.modeInDb()).isEqualTo("NORMAL");
    }

    @Test
    @DisplayName("AC-13: 予定に由来しない即時切替は、その予定の「完了」で解除されない")
    void AC13_由来しない予定の完了では戻さない() throws Exception {
        MaintenanceScheduleEntity schedule = mode.schedule(MaintenanceMode.MAINTENANCE, MaintenanceStatus.SCHEDULED,
                Duration.ofMinutes(5), Duration.ofMinutes(65));
        assertThat(statusOf(activate(schedule))).isEqualTo(200);
        assertThat(statusOf(put("{\"mode\":\"NORMAL\"}"))).as("いったん通常へ").isEqualTo(200);
        assertThat(statusOf(put("{\"mode\":\"READ_ONLY\"}"))).as("予定と無関係の切替").isEqualTo(200);

        assertThat(statusOf(complete(schedule))).isEqualTo(200);

        assertThat(mode.statusInDb(schedule.getId())).isEqualTo("COMPLETED");
        assertThat(mode.modeInDb()).as("即時切替は PUT NORMAL でしか戻らない").isEqualTo("READ_ONLY");
    }

    // ===== AC-18 入力の検査と同じモード =====

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"{}", "{\"mode\":null}", "{\"mode\":\"\"}", "{\"mode\":\" \"}", "{\"mode\":\"PARTIAL\"}",
            "{\"mode\":\"read_only\"}", "{\"mode\":1}"})
    @DisplayName("AC-18: mode が無い・null・空・未知の値なら 400 で、状態も監査ログも変わらない")
    void AC18_不正なモードは400(String body) throws Exception {
        MvcResult result = put(body);

        assertThat(statusOf(result)).isEqualTo(400);
        assertThat(json(result).path("error").path("code").asText()).as("既存のエラー形式").isNotBlank();
        assertThat(mode.modeInDb()).isEqualTo("NORMAL");
        assertThat(modeAudits()).isEmpty();
    }

    @Test
    @DisplayName("AC-18: 現在と同じモードへの PUT は 200 で、監査ログは増えない")
    void AC18_同じモードなら監査は増えない() throws Exception {
        assertThat(statusOf(put("{\"mode\":\"NORMAL\"}"))).as("通常→通常").isEqualTo(200);
        assertThat(statusOf(put("{\"mode\":\"READ_ONLY\"}"))).as("通常→閲覧のみ").isEqualTo(200);
        assertThat(statusOf(put("{\"mode\":\"READ_ONLY\"}"))).as("閲覧のみ→閲覧のみ").isEqualTo(200);
        assertThat(statusOf(put("{\"mode\":\"NORMAL\"}"))).as("閲覧のみ→通常").isEqualTo(200);

        // 後から行った切替の記録を待ってから数える（書き込みが非同期でも、増えていないことを確かめられる）。
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(modeAudits())
                .extracting(audit -> audit.get("to_mode")).containsExactly("READ_ONLY", "NORMAL"));
    }

    // ===== AC-19 途中失敗 =====

    @Test
    @DisplayName("AC-19: 即時切替の書き込みが失敗したら、DB・Valkey・監査ログのどれも変わらない")
    void AC19_即時切替の失敗で何も残らない() throws Exception {
        jdbc.execute("ALTER TABLE maintenance_mode_state ADD CONSTRAINT trial_reject_switch CHECK (mode <> 'READ_ONLY')");
        try {
            assertThat(statusOf(put("{\"mode\":\"READ_ONLY\"}"))).isGreaterThanOrEqualTo(400);
            assertThat(mode.modeInDb()).isEqualTo("NORMAL");
            assertThat(anotherServer().current().mode()).as("Valkey の写しにも失敗した切替は出ない")
                    .isEqualTo(SystemOperationMode.NORMAL);
        } finally {
            jdbc.execute("ALTER TABLE maintenance_mode_state DROP CHECK trial_reject_switch");
        }

        // 対照: 障害が無ければ同じ操作が成功し、監査はその1件だけになる（失敗した分は残っていない）。
        assertThat(statusOf(put("{\"mode\":\"READ_ONLY\"}"))).isEqualTo(200);
        assertThat(mode.modeInDb()).isEqualTo("READ_ONLY");
        assertThat(live.hasKey(KEY)).isTrue();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(modeAudits()).hasSize(1));
    }

    @Test
    @DisplayName("AC-19: 「開始」で予定の更新が失敗したら、モードも切り替わらず監査も残らない")
    void AC19_開始の途中失敗で何も残らない() throws Exception {
        MaintenanceScheduleEntity schedule = mode.schedule(MaintenanceMode.MAINTENANCE, MaintenanceStatus.SCHEDULED,
                Duration.ofMinutes(5), Duration.ofMinutes(65));
        jdbc.execute("ALTER TABLE maintenance_schedules ADD CONSTRAINT trial_reject_activate CHECK (NOT (title = '"
                + schedule.getTitle() + "' AND status = 'ACTIVE'))");
        try {
            assertThat(statusOf(activate(schedule))).isGreaterThanOrEqualTo(400);
            assertThat(mode.modeInDb()).isEqualTo("NORMAL");
            assertThat(mode.statusInDb(schedule.getId())).isEqualTo("SCHEDULED");
            assertThat(anotherServer().current().mode()).as("他のサーバーにも伝わらない")
                    .isEqualTo(SystemOperationMode.NORMAL);
        } finally {
            jdbc.execute("ALTER TABLE maintenance_schedules DROP CHECK trial_reject_activate");
        }

        assertThat(statusOf(activate(schedule))).as("対照: 障害が無ければ開始できる").isEqualTo(200);
        assertThat(mode.modeInDb()).isEqualTo("MAINTENANCE");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(modeAudits()).hasSize(1));
    }

    // ===== AC-20 Valkey・DB の障害 =====

    @Test
    @DisplayName("AC-20: Valkey 停止中も DB の状態どおりに遮断・解除する")
    void AC20_Valkey停止中はDBに従う() throws Exception {
        valkeyIsDown();

        mode.enterInDatabaseOnly(SystemOperationMode.MAINTENANCE, null);
        assertBlocked(get(MY_TODOS, memberToken), SystemOperationMode.MAINTENANCE, "Valkey 停止中の GET");
        mode.enterInDatabaseOnly(SystemOperationMode.READ_ONLY, null);
        assertBlocked(post(TODOS, memberToken, todoJson("止まる")), SystemOperationMode.READ_ONLY, "Valkey 停止中の POST");
        assertThat(statusOf(get(MY_TODOS, memberToken))).isEqualTo(200);
        mode.enterInDatabaseOnly(SystemOperationMode.NORMAL, null);
        assertThat(statusOf(post(TODOS, memberToken, todoJson("通る")))).isEqualTo(201);
    }

    @Test
    @DisplayName("AC-20: Valkey も DB も読めないときは直前の状態を保つ（停止が勝手に解除されない・通常が止まらない）")
    void AC20_両方読めなければ直前の状態を保つ() throws Exception {
        MaintenanceModeStateHolder holder = context.getBean(MaintenanceModeStateHolder.class);
        mode.enter(SystemOperationMode.MAINTENANCE);
        assertBlocked(get(MY_TODOS, memberToken), SystemOperationMode.MAINTENANCE, "障害前の GET");
        whileStateIsUnreadable(() -> {
            holder.expire();
            assertBlocked(get(MY_TODOS, memberToken), SystemOperationMode.MAINTENANCE, "両方読めない間の GET");
        });

        mode.enter(SystemOperationMode.NORMAL);
        live.delete(KEY);
        assertThat(statusOf(get(MY_TODOS, memberToken))).isEqualTo(200);
        whileStateIsUnreadable(() -> {
            holder.expire();
            assertThat(statusOf(get(MY_TODOS, memberToken))).as("通常のまま読めなくなっても止めない").isEqualTo(200);
        });
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SystemOperationMode.class, names = {"NORMAL", "MAINTENANCE"})
    @DisplayName("AC-20・27: Valkey・状態の表・予定の表がどれも読めない間も、公開 API は 200 で直前のモードと空の予告を返す")
    void AC27_何も読めなくても公開APIは直前のモードを返す(SystemOperationMode last) throws Exception {
        MaintenanceModeStateHolder holder = context.getBean(MaintenanceModeStateHolder.class);
        mode.schedule(MaintenanceMode.READ_ONLY, MaintenanceStatus.SCHEDULED, Duration.ofHours(2), Duration.ofHours(3));
        mode.enter(last);
        assertPublicStatus(last, 1, "障害前");

        whileStateIsUnreadable(() -> {
            jdbc.execute("RENAME TABLE maintenance_schedules TO maintenance_schedules_hidden");
            try {
                holder.expire();
                assertPublicStatus(last, 0, "障害中");
            } finally {
                jdbc.execute("RENAME TABLE maintenance_schedules_hidden TO maintenance_schedules");
            }
        });

        assertPublicStatus(last, 1, "復旧後");
    }

    @Test
    @DisplayName("AC-20・27: 公開 API のレート制限は実際に効く構成で、Valkey 停止中は数えられなくても通す")
    void AC27_Valkey停止中もレート制限で止まらない() throws Exception {
        rateLimitUses(live);
        MvcResult counted = get(STATUS_API, null);
        assertThat(statusOf(counted)).isEqualTo(200);
        assertThat(counted.getResponse().getHeader("X-RateLimit-Limit")).as("レート制限の対象").isEqualTo("300");
        assertThat(live.keys("mannschaft:rate:public-api:MAINTENANCE_STATUS:*")).as("実 Valkey で数えている").isNotEmpty();

        valkeyIsDown();
        rateLimitUses(new StringRedisTemplate(deadConnection));
        for (int i = 0; i < 305; i++) {
            assertThat(statusOf(get(STATUS_API, null))).as("Valkey 停止中の %d 回目（上限は300）", i + 1).isEqualTo(200);
        }
    }

    // ===== AC-21 性能 =====

    @Test
    @DisplayName("AC-21: 通常時、要求ごとに DB や Valkey を読まない（20要求でも読み直しは5秒に1回まで）")
    void AC21_要求ごとに状態を読まない() throws Exception {
        long startedAt = System.nanoTime();
        context.getBean(MaintenanceModeStateHolder.class).expire();
        Mockito.clearInvocations(liveOps);
        long dbReads;
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            for (int i = 0; i < 20; i++) {
                assertThat(statusOf(get("/api/v1/public/feature-flags", null))).isEqualTo(200);
            }
            dbReads = window.statements().stream().filter(sql -> sql.contains("maintenance_")).count();
        }
        long valkeyReads = Mockito.mockingDetails(liveOps).getInvocations().stream()
                .filter(call -> "get".equals(call.getMethod().getName()))
                .filter(call -> Arrays.asList(call.getArguments()).contains(KEY)).count();
        long refreshes = 1 + Duration.ofNanos(System.nanoTime() - startedAt).dividedBy(
                MaintenanceModeStateHolder.MEMORY_TTL);

        assertThat(valkeyReads).as("期限切れ後の最初の要求では読み直し、残りの要求では読まない").isBetween(1L, refreshes);
        // 読み直し1回につき、状態の行と（予定があれば）予定の行で多くても2文。
        assertThat(dbReads).as("DB の読み取り").isLessThanOrEqualTo(2 * refreshes);
    }

    @Test
    @DisplayName("AC-21: 本番の保持時間を過ぎる時間がたっても、テストの設定では普通の要求の SQL の本数が変わらない")
    void AC21_時間がたっても要求のSQL本数は変わらない() throws Exception {
        MaintenanceModeStateHolder holder = context.getBean(MaintenanceModeStateHolder.class);
        holder.current();
        live.delete(KEY); // 写しも期限切れ: 読み直しが起きれば DB の SQL になる
        String path = "/api/v1/public/feature-flags";
        assertThat(statusOf(get(path, null))).isEqualTo(200);
        List<String> before = sqlsOf(path);

        Object ticker = ReflectionTestUtils.getField(holder, "ticker");
        long later = MaintenanceModeStateHolder.MEMORY_TTL.multipliedBy(720).toNanos(); // 1時間後
        ReflectionTestUtils.setField(holder, "ticker", (LongSupplier) () -> System.nanoTime() + later);
        try {
            assertThat(sqlsOf(path)).as("時間がたった後の要求の SQL").hasSameSizeAs(before)
                    .noneMatch(sql -> sql.contains("maintenance_"));
        } finally {
            ReflectionTestUtils.setField(holder, "ticker", ticker);
        }
    }

    // ===== AC-22 監査ログと現在の状態 =====

    @Test
    @DisplayName("AC-22: 即時切替は旧モード・新モード・実行者付きで監査に残り、GET で現在の状態を読める")
    void AC22_即時切替が監査に残る() throws Exception {
        MvcResult result = put("{\"mode\":\"READ_ONLY\",\"message\":\"索引を作り直します\"}");

        assertThat(statusOf(result)).isEqualTo(200);
        assertThat(json(result).path("data").path("mode").asText()).isEqualTo("READ_ONLY");
        assertThat(json(result).path("data").path("changedBy").asLong()).isEqualTo(operatorId);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(modeAudits()).hasSize(1));
        assertAudit(modeAudits().getFirst(), "NORMAL", "READ_ONLY");

        MvcResult current = get(MODE_API, operatorToken);
        assertThat(statusOf(current)).isEqualTo(200);
        JsonNode data = json(current).path("data");
        assertThat(data.path("mode").asText()).isEqualTo("READ_ONLY");
        assertThat(data.path("message").asText()).isEqualTo("索引を作り直します");
        assertThat(data.path("changedBy").asLong()).isEqualTo(operatorId);
        assertThat(data.path("changedAt").asText()).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT ABS(TIMESTAMPDIFF(SECOND, changed_at, UTC_TIMESTAMP(6))) "
                + "FROM maintenance_mode_state", Long.class)).as("変更日時は UTC で保存する").isLessThan(60L);
        assertThat(data.path("scheduleId").isNull() || data.path("scheduleId").isMissingNode())
                .as("即時切替は予定に由来しない").isTrue();
    }

    @Test
    @DisplayName("AC-22: 「開始」「完了」による切替も監査に残り、由来の予定を読める")
    void AC22_予定の開始と完了が監査に残る() throws Exception {
        MaintenanceScheduleEntity schedule = mode.schedule(MaintenanceMode.MAINTENANCE, MaintenanceStatus.SCHEDULED,
                Duration.ofMinutes(5), Duration.ofMinutes(65));

        assertThat(statusOf(activate(schedule))).isEqualTo(200);
        MvcResult current = get(MODE_API, operatorToken);
        assertThat(statusOf(current)).isEqualTo(200);
        assertThat(json(current).path("data").path("scheduleId").asLong()).isEqualTo(schedule.getId());
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(modeAudits()).hasSize(1));
        assertThat(statusOf(complete(schedule))).isEqualTo(200);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(modeAudits()).hasSize(2));
        assertAudit(modeAudits().get(0), "NORMAL", "MAINTENANCE");
        assertAudit(modeAudits().get(1), "MAINTENANCE", "NORMAL");
    }

    // ===== 補助 =====

    /** レート制限の計数（Lua）を実接続につなぐ。既定ではつながず、他のテストの要求を数えない。 */
    @SuppressWarnings("unchecked")
    private void rateLimitUses(StringRedisTemplate target) {
        given(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class))).willAnswer(call -> {
            Object[] all = call.getArguments();
            return target.execute((RedisScript<Object>) all[0], (List<String>) all[1],
                    Arrays.copyOfRange(all, 2, all.length));
        });
    }

    private void assertPublicStatus(SystemOperationMode expected, int notices, String when) throws Exception {
        MvcResult result = get(STATUS_API, null);
        assertThat(statusOf(result)).as("%s の公開 API", when).isEqualTo(200);
        JsonNode data = json(result).path("data");
        assertThat(data.path("mode").asText()).as("%s のモード", when).isEqualTo(expected.name());
        assertThat(data.path("upcoming").isArray()).as("%s の予告は配列", when).isTrue();
        assertThat(data.path("upcoming")).as("%s の予告", when).hasSize(notices);
    }

    private MvcResult put(String body) throws Exception {
        return send(HttpMethod.PUT, MODE_API, operatorToken, body);
    }

    private MvcResult activate(MaintenanceScheduleEntity schedule) throws Exception {
        return post(SCHEDULES_API + "/" + schedule.getId() + "/activate", operatorToken, null);
    }

    private MvcResult complete(MaintenanceScheduleEntity schedule) throws Exception {
        return send(HttpMethod.PATCH, SCHEDULES_API + "/" + schedule.getId() + "/complete", operatorToken, null);
    }

    private List<String> sqlsOf(String path) throws Exception {
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            assertThat(statusOf(get(path, null))).isEqualTo(200);
            return capture.capturedSqls();
        }
    }

    /** 同じ DB・Valkey を見る、メモリだけが別の「もう1台のサーバー」。保持時間はテストの設定でなく本番の値にする。 */
    private MaintenanceModeStateHolder anotherServer() {
        MaintenanceModeStateHolder server =
                context.getAutowireCapableBeanFactory().createBean(MaintenanceModeStateHolder.class);
        ReflectionTestUtils.setField(server, "memoryTtl", MaintenanceModeStateHolder.MEMORY_TTL);
        return server;
    }

    private static void assertSees(MaintenanceModeStateHolder server, SystemOperationMode expected, String when) {
        await().atMost(WITHIN_5_SECONDS).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                assertThat(server.current().mode()).as("%s: 別のサーバーから見たモード", when).isEqualTo(expected));
    }

    private List<Map<String, Object>> modeAudits() {
        return jdbc.queryForList("""
                SELECT user_id, JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.from')) AS from_mode,
                       JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.to')) AS to_mode
                FROM audit_logs WHERE event_type = 'MAINTENANCE_MODE_CHANGED' AND user_id = ? ORDER BY id
                """, operatorId);
    }

    private void assertAudit(Map<String, Object> audit, String from, String to) {
        assertThat(audit.get("from_mode")).as("旧モード").isEqualTo(from);
        assertThat(audit.get("to_mode")).as("新モード").isEqualTo(to);
        assertThat(((Number) audit.get("user_id")).longValue()).as("実行者").isEqualTo(operatorId);
    }

    private interface Check {
        void run() throws Exception;
    }

    /** Valkey を止め、状態の表を実際に読めなくする。 */
    private void whileStateIsUnreadable(Check check) throws Exception {
        valkeyIsDown();
        jdbc.execute("RENAME TABLE maintenance_mode_state TO maintenance_mode_state_hidden");
        try {
            check.run();
        } finally {
            jdbc.execute("RENAME TABLE maintenance_mode_state_hidden TO maintenance_mode_state");
            valkeyIsAlive();
        }
    }

    private void valkeyIsAlive() {
        liveOps = delegateTo(live);
    }

    private void valkeyIsDown() {
        delegateTo(new StringRedisTemplate(deadConnection));
    }

    /** 共通基底の外部境界モックを、実接続の {@code target} への委譲にする。呼び出しは記録できる。 */
    @SuppressWarnings("unchecked")
    private ValueOperations<String, String> delegateTo(StringRedisTemplate target) {
        ValueOperations<String, String> ops = Mockito.mock(ValueOperations.class,
                AdditionalAnswers.delegatesTo(target.opsForValue()));
        Mockito.reset(redisTemplate);
        given(redisTemplate.opsForValue()).willReturn(ops);
        given(redisTemplate.hasKey(anyString())).willAnswer(i -> target.hasKey(i.<String>getArgument(0)));
        given(redisTemplate.delete(anyString())).willAnswer(i -> target.delete(i.<String>getArgument(0)));
        given(redisTemplate.expire(anyString(), any(Duration.class)))
                .willAnswer(i -> target.expire(i.<String>getArgument(0), i.<Duration>getArgument(1)));
        given(redisTemplate.expire(anyString(), anyLong(), any(TimeUnit.class))).willAnswer(i -> target.expire(
                i.<String>getArgument(0), i.<Long>getArgument(1), i.<TimeUnit>getArgument(2)));
        return ops;
    }

    private static LettuceConnectionFactory connect(String host, int port) {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(host, port);
        factory.afterPropertiesSet();
        factory.start();
        return factory;
    }
}
