package com.mannschaft.app.admin.maintenance;

import com.mannschaft.app.admin.MaintenanceMode;
import com.mannschaft.app.admin.MaintenanceStatus;
import com.mannschaft.app.admin.batch.MaintenanceModeTransitionBatch;
import com.mannschaft.app.admin.entity.MaintenanceScheduleEntity;
import com.mannschaft.app.admin.repository.AdminMaintenanceScheduleRepository;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 自動遷移と予定の競合の試練の土台（CMP-261224-2207 第2陣）。
 *
 * <p>時刻は {@link MaintenanceModeTransitionBatch} の壁時計を固定して進める。予定は実時刻より2時間以上先に置くので、
 * 実時刻を見る実装では境界の検査が通らない。定期実行は test プロファイルで動かず、ShedLock も素通しなので、
 * 同時実行の検査は DB の排他だけを見る。</p>
 */
abstract class AbstractMaintenanceTransitionIT extends AbstractMaintenanceModeIT {

    protected static final LocalDateTime START = MaintenanceModeFixture.jstNow().plusHours(2);
    protected static final LocalDateTime END = START.plusHours(1);
    private static final Duration LIMIT = Duration.ofSeconds(30);

    @Autowired protected MaintenanceModeTransitionBatch batch;
    @Autowired private AdminMaintenanceScheduleRepository schedules;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private CacheManager caches;
    @PersistenceContext private EntityManager entityManager;
    private ThreadPoolTaskExecutor eventPool;
    private long lastAuditId;

    @BeforeEach
    void isolateTransitions() {
        eventPool = context.getBean("event-pool", ThreadPoolTaskExecutor.class);
        drainAudits();
        lastAuditId = Objects.requireNonNull(
                jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM audit_logs", Long.class));
        // バッチと重複の判定は全予定を見るため、専用の試験 DB に残った予定を除く。
        jdbc.update("DELETE FROM maintenance_schedules");
        clearListCache();
    }

    @AfterEach
    void removeTransitionTraces() {
        drainAudits();
        jdbc.update("DELETE FROM audit_logs WHERE id > ? AND event_type LIKE 'MAINTENANCE\\_%'", lastAuditId);
        jdbc.update("DELETE FROM maintenance_schedules");
        clearListCache();
    }

    private void clearListCache() {
        Objects.requireNonNull(caches.getCache("maintenanceSchedules")).clear();
    }

    // ===== 時刻とバッチ =====

    /** 壁時計を {@code jst} に固定してバッチを1回動かす。 */
    protected void runBatchAt(LocalDateTime jst) {
        atTime(jst, batch::runBatch);
    }

    protected void atTime(LocalDateTime jst, Runnable action) {
        Object target = AopTestUtils.getUltimateTargetObject(batch);
        Object original = ReflectionTestUtils.getField(target, "wallClock");
        ReflectionTestUtils.setField(target, "wallClock", Clock.fixed(
                jst.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant(), UserZoneLocalDateTimeParser.SERVER_ZONE));
        try {
            action.run();
        } finally {
            ReflectionTestUtils.setField(target, "wallClock", original);
        }
    }

    protected MaintenanceScheduleEntity planned(MaintenanceMode planned, LocalDateTime startsAt, LocalDateTime endsAt) {
        return mode.schedule(planned, MaintenanceStatus.SCHEDULED, startsAt, endsAt, "予定 " + startsAt);
    }

    /**
     * 前提: バッチが実際に予定を始めて終えること。「バッチが何もしない」ことの検査は、バッチが動いていなくても
     * 成り立ってしまうため、先にこれを確かめて空振りの緑を防ぐ。
     */
    protected void proveBatchWorks() {
        MaintenanceScheduleEntity earlier = planned(MaintenanceMode.MAINTENANCE, START.minusHours(1), START.minusMinutes(30));
        runBatchAt(START.minusHours(1));
        assertThat(mode.statusInDb(earlier.getId())).as("前提: バッチが予定を始める").isEqualTo("ACTIVE");
        runBatchAt(START.minusMinutes(30));
        assertThat(mode.statusInDb(earlier.getId())).as("前提: バッチが予定を終える").isEqualTo("COMPLETED");
        assertThat(mode.modeInDb()).isEqualTo("NORMAL");
    }

    // ===== 状態の観測 =====

    protected void assertState(MaintenanceScheduleEntity schedule, String status, String expectedMode, String when) {
        assertThat(mode.statusInDb(schedule.getId())).as("%s: 予定の状態", when).isEqualTo(status);
        assertThat(mode.modeInDb()).as("%s: 稼働モード", when).isEqualTo(expectedMode);
    }

    /** 保存されている開始日時。DB には UTC で入るため、アプリと同じ変換で読む。 */
    protected LocalDateTime startsAtInDb(MaintenanceScheduleEntity schedule) {
        return schedules.findById(schedule.getId()).orElseThrow().getStartsAt();
    }

    protected Long originInDb() {
        return jdbc.queryForObject("SELECT schedule_id FROM maintenance_mode_state WHERE singleton_key = 1", Long.class);
    }

    /** このテストの間に実行者なし（自動切替）で記録されたモード切替を「旧→新」で返す。書き込みは非同期なので出切るのを待つ。 */
    protected List<String> automaticSwitchAudits() {
        drainAudits();
        return jdbc.queryForList("""
                SELECT CONCAT(JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.from')), '→',
                              JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.to')))
                FROM audit_logs WHERE id > ? AND event_type = 'MAINTENANCE_MODE_CHANGED' AND user_id IS NULL ORDER BY id
                """, String.class, lastAuditId);
    }

    /** このテストの間に記録された予定登録の監査の実行者。 */
    protected List<Long> scheduledAuditActors() {
        drainAudits();
        return jdbc.queryForList("SELECT user_id FROM audit_logs WHERE id > ? AND event_type = 'MAINTENANCE_SCHEDULED'",
                Long.class, lastAuditId);
    }

    /** コミット後に投入済みの監査の書き込みが、すべて終わるまで待つ。 */
    protected void drainAudits() {
        await("event-pool が空になる").pollInterval(Duration.ofMillis(20)).during(Duration.ofMillis(200)).atMost(LIMIT)
                .until(() -> eventPool.getActiveCount() == 0
                        && eventPool.getThreadPoolExecutor().getQueue().isEmpty());
    }

    // ===== 同時実行 =====

    /**
     * 先行する取引が状態の行をロックして {@code first} を行い、コミットする前に {@code others} を走らせる。
     *
     * <p>{@code others} がすべて、状態か予定の行のロック待ちに入る（または終わる）のを DB で観測してから先行側を
     * コミットするので、結果はスレッドの速さに左右されない。ロックの前に読んだ予定で判断する実装では、
     * 必ず古い内容で判断する。</p>
     */
    protected <T> List<T> raceBehindStateLock(Runnable first, List<Callable<T>> others) throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(others.size())) {
            List<Future<T>> running = new ArrayList<>();
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                jdbc.queryForList("SELECT id FROM maintenance_mode_state WHERE singleton_key = 1 FOR UPDATE");
                first.run();
                entityManager.flush();
                others.forEach(other -> running.add(pool.submit(other)));
                await("後続がロック待ちに入るか終わる").pollInterval(Duration.ofMillis(50)).atMost(LIMIT).until(() ->
                        waitingTransactions() + running.stream().filter(Future::isDone).count() >= others.size());
            });
            List<T> results = new ArrayList<>();
            for (Future<T> future : running) {
                results.add(future.get(LIMIT.toSeconds(), TimeUnit.SECONDS));
            }
            return results;
        }
    }

    private long waitingTransactions() {
        return Objects.requireNonNull(jdbc.queryForObject("""
                SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID)
                FROM performance_schema.data_lock_waits w
                JOIN performance_schema.data_locks l
                  ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                WHERE l.OBJECT_SCHEMA = DATABASE()
                  AND l.OBJECT_NAME IN ('maintenance_mode_state', 'maintenance_schedules')
                """, Long.class));
    }

    // ===== 運営者の操作 =====

    protected MvcResult putMode(String target) throws Exception {
        return send(HttpMethod.PUT, MODE_API, operatorToken, "{\"mode\":\"" + target + "\"}");
    }

    protected MvcResult activate(MaintenanceScheduleEntity schedule) throws Exception {
        return post(SCHEDULES_API + "/" + schedule.getId() + "/activate", operatorToken, null);
    }

    protected MvcResult complete(MaintenanceScheduleEntity schedule) throws Exception {
        return send(HttpMethod.PATCH, SCHEDULES_API + "/" + schedule.getId() + "/complete", operatorToken, null);
    }

    /** 運営者の一覧に出る、その予定の状態。 */
    protected String statusInList(MaintenanceScheduleEntity schedule) throws Exception {
        for (var row : json(get(SCHEDULES_API, operatorToken)).path("data")) {
            if (row.path("id").asLong() == schedule.getId()) {
                return row.path("status").asText();
            }
        }
        return null;
    }
}
