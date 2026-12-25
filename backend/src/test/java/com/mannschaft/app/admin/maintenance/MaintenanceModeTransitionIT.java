package com.mannschaft.app.admin.maintenance;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mannschaft.app.admin.MaintenanceMode;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.batch.MaintenanceModeTransitionBatch;
import com.mannschaft.app.admin.dto.UpdateMaintenanceScheduleRequest;
import com.mannschaft.app.admin.entity.MaintenanceScheduleEntity;
import com.mannschaft.app.admin.service.MaintenanceModeSwitchService;
import com.mannschaft.app.admin.service.MaintenanceScheduleService;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.config.TaskSchedulerRouter;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261224-2207 試練: 予定の自動開始・自動終了と、設計書に無かった状態遷移（AC-14〜17・22）。
 */
@DisplayName("稼働モード: 自動遷移（AC-14〜17）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MaintenanceModeTransitionIT extends AbstractMaintenanceTransitionIT {

    @Autowired private MaintenanceScheduleService scheduleService;
    @Autowired private MaintenanceModeSwitchService switchService;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    // ===== AC-14 境界 =====

    @ParameterizedTest(name = "{0}")
    @EnumSource(MaintenanceMode.class)
    @DisplayName("AC-14・22: 開始・終了とも1秒前では変わらず、ちょうどで遷移して利用者のアクセスに効き、実行者なしで監査に残る")
    void AC14_開始と終了の境界(MaintenanceMode planned) throws Exception {
        SystemOperationMode target = SystemOperationMode.valueOf(planned.name());
        MaintenanceScheduleEntity schedule = planned(planned, START, END);

        runBatchAt(START.minusSeconds(1));
        assertState(schedule, "SCHEDULED", "NORMAL", "開始の1秒前");

        runBatchAt(START);
        assertState(schedule, "ACTIVE", target.name(), "開始ちょうど");
        assertThat(originInDb()).as("由来の予定").isEqualTo(schedule.getId());
        assertBlocked(post(TODOS, memberToken, todoJson("止まる")), target, "POST");

        runBatchAt(END.minusSeconds(1));
        assertState(schedule, "ACTIVE", target.name(), "終了の1秒前");

        runBatchAt(END);
        assertState(schedule, "COMPLETED", "NORMAL", "終了ちょうど");
        assertThat(originInDb()).as("通常稼働では由来の予定を持たない").isNull();
        assertThat(statusOf(post(TODOS, memberToken, todoJson("通る")))).isEqualTo(201);
        assertThat(automaticSwitchAudits()).containsExactly("NORMAL→" + target, target + "→NORMAL");
    }

    @Test
    @DisplayName("AC-14: 1分間隔の定期実行で、分散ロックを持つ")
    void AC14_毎分動く() throws Exception {
        Method method = MaintenanceModeTransitionBatch.class.getMethod("runBatch");

        Scheduled scheduled = AnnotatedElementUtils.findMergedAnnotation(method, Scheduled.class);
        assertThat(scheduled).as("@Scheduled").isNotNull();
        assertThat(intervalOf(scheduled)).as("実行間隔").isEqualTo(Duration.ofMinutes(1));
        assertThat(AnnotatedElementUtils.hasAnnotation(method, SchedulerLock.class)).as("ShedLock").isTrue();
    }

    @Test
    @DisplayName("AC-14: 自動の開始・終了が、運営者の予定一覧にもすぐ出る（一覧のキャッシュに古い状態が残らない）")
    void AC14_一覧に反映される() throws Exception {
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.READ_ONLY, START, END);
        assertThat(statusInList(schedule)).as("前提: 一覧を読んでキャッシュに載せる").isEqualTo("SCHEDULED");

        runBatchAt(START);
        assertThat(statusInList(schedule)).as("自動開始の後").isEqualTo("ACTIVE");

        runBatchAt(END);
        assertThat(statusInList(schedule)).as("自動終了の後").isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("AC-14: 開始時刻・終了時刻を過ぎてから動いたバッチも、期間内なら開始し、終了後なら完了にする")
    void AC14_遅れて動いても追いつく() {
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);

        runBatchAt(END.minusSeconds(1));
        assertState(schedule, "ACTIVE", "MAINTENANCE", "終了の1秒前に初めて動いた");

        runBatchAt(END.plusHours(5));
        assertState(schedule, "COMPLETED", "NORMAL", "終了から5時間後");
    }

    // ===== AC-15 一度だけ =====

    @Test
    @DisplayName("AC-15: 同じ時刻のバッチを2回続けて動かしても、遷移と監査ログは1回だけ")
    void AC15_続けて2回() {
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);

        runBatchAt(START);
        String changedAt = changedAt();
        runBatchAt(START);
        assertState(schedule, "ACTIVE", "MAINTENANCE", "開始を2回");
        assertThat(changedAt()).as("2回目は切り替え直さない").isEqualTo(changedAt);

        runBatchAt(END);
        runBatchAt(END);
        assertState(schedule, "COMPLETED", "NORMAL", "終了を2回");
        assertThat(automaticSwitchAudits()).containsExactly("NORMAL→MAINTENANCE", "MAINTENANCE→NORMAL");
    }

    @Test
    @DisplayName("AC-15: 2台のサーバーで同時に動いても、遷移と監査ログは1回だけ")
    void AC15_2台同時() {
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);

        assertThat(twoServersAt(START)).as("2台が開始した件数の合計").isEqualTo(1);
        assertState(schedule, "ACTIVE", "MAINTENANCE", "2台同時の開始");

        assertThat(twoServersAt(END)).as("2台が終了した件数の合計").isEqualTo(1);
        assertState(schedule, "COMPLETED", "NORMAL", "2台同時の終了");
        assertThat(automaticSwitchAudits()).containsExactly("NORMAL→MAINTENANCE", "MAINTENANCE→NORMAL");
    }

    // ===== AC-16 引き継ぎ =====

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource({"READ_ONLY,MAINTENANCE", "MAINTENANCE,READ_ONLY", "MAINTENANCE,MAINTENANCE"})
    @DisplayName("AC-16: 終了と次の開始が同時刻なら、同じ回のバッチで前の予定を終えて次の予定を始める")
    void AC16_同じ分に引き継ぐ(MaintenanceMode first, MaintenanceMode second) {
        // 次の予定を先に登録し、処理が ID 順に依存しないことも確かめる。
        MaintenanceScheduleEntity next = planned(second, END, END.plusHours(1));
        MaintenanceScheduleEntity previous = planned(first, START, END);
        runBatchAt(START);
        assertState(previous, "ACTIVE", first.name(), "前の予定の開始");

        runBatchAt(END);

        assertThat(mode.statusInDb(previous.getId())).as("前の予定").isEqualTo("COMPLETED");
        assertState(next, "ACTIVE", second.name(), "引き継ぎ");
        assertThat(originInDb()).as("由来の予定も移る").isEqualTo(next.getId());

        runBatchAt(END.plusHours(1));
        assertState(next, "COMPLETED", "NORMAL", "次の予定の終了");
    }

    // ===== AC-17 設計書に無かった状態遷移 =====

    @Test
    @DisplayName("AC-17: 別の予定が実施中なら自動開始を見送り、終わった次の分に始める")
    void AC17_別の予定の実施中は見送る() throws Exception {
        MaintenanceScheduleEntity startedEarly = planned(MaintenanceMode.READ_ONLY, END.plusHours(1), END.plusHours(2));
        MaintenanceScheduleEntity due = planned(MaintenanceMode.MAINTENANCE, START, END);
        assertThat(statusOf(activate(startedEarly))).as("前倒しの手動開始").isEqualTo(200);

        runBatchAt(START);
        assertState(due, "SCHEDULED", "READ_ONLY", "見送り");
        assertThat(originInDb()).isEqualTo(startedEarly.getId());
        assertThat(mode.statusInDb(startedEarly.getId())).as("実施中の予定はそのまま").isEqualTo("ACTIVE");

        assertThat(statusOf(complete(startedEarly))).isEqualTo(200);
        runBatchAt(START.plusMinutes(1));
        assertState(due, "ACTIVE", "MAINTENANCE", "次の分");
    }

    @ParameterizedTest(name = "即時切替 {0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-17: 即時切替中なら自動開始を見送り、通常に戻した次の分に始める")
    void AC17_即時切替中は見送る(SystemOperationMode immediate) throws Exception {
        MaintenanceScheduleEntity due = planned(MaintenanceMode.MAINTENANCE, START, END);
        assertThat(statusOf(putMode(immediate.name()))).isEqualTo(200);

        runBatchAt(START);
        assertState(due, "SCHEDULED", immediate.name(), "見送り");
        assertThat(originInDb()).as("即時切替のまま").isNull();

        assertThat(statusOf(putMode("NORMAL"))).isEqualTo(200);
        assertThat(mode.statusInDb(due.getId())).as("始まっていない予定は PUT NORMAL で変わらない").isEqualTo("SCHEDULED");
        runBatchAt(START.plusMinutes(1));
        assertState(due, "ACTIVE", "MAINTENANCE", "次の分");
    }

    @ParameterizedTest(name = "終了の{0}秒後")
    @ValueSource(longs = {0, 3600})
    @DisplayName("AC-17: 停止中に期間が丸ごと過ぎた予定は開始せず CANCELLED にしてログに残し、期間内の予定は始める")
    void AC17_丸ごと過ぎた予定は取り消す(long secondsAfterEnd) {
        MaintenanceScheduleEntity missed = planned(MaintenanceMode.READ_ONLY, START, END);
        MaintenanceScheduleEntity current = planned(MaintenanceMode.MAINTENANCE, END, END.plusHours(2));

        List<String> logs = adminLogsDuring(() -> runBatchAt(END.plusSeconds(secondsAfterEnd)));

        assertThat(mode.statusInDb(missed.getId())).as("丸ごと過ぎた予定").isEqualTo("CANCELLED");
        assertThat(logs).as("取り消した予定の ID がログに残る")
                .anyMatch(line -> line.matches("(?s).*\\b" + missed.getId() + "\\b.*"));
        assertState(current, "ACTIVE", "MAINTENANCE", "期間内の予定");
        assertThat(automaticSwitchAudits()).as("過ぎた予定のモードには一度もならない").containsExactly("NORMAL→MAINTENANCE");
    }

    @ParameterizedTest(name = "途中で別のモードへ変えた={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-17: 予定の実施中に PUT NORMAL すると、その予定は COMPLETED になり、期間内のバッチでも再び始まらない")
    void AC17_実施中のPUT_NORMALで完了する(boolean changedMode) throws Exception {
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);
        MaintenanceScheduleEntity later = planned(MaintenanceMode.READ_ONLY, END.plusHours(1), END.plusHours(2));
        assertThat(statusOf(activate(schedule))).isEqualTo(200);
        if (changedMode) {
            assertThat(statusOf(putMode("READ_ONLY"))).isEqualTo(200);
        }
        assertThat(statusInList(schedule)).as("前提: 一覧をキャッシュに載せる").isEqualTo("ACTIVE");

        assertThat(statusOf(putMode("NORMAL"))).isEqualTo(200);

        assertState(schedule, "COMPLETED", "NORMAL", "PUT NORMAL の後");
        assertThat(statusInList(schedule)).as("一覧にもすぐ出る").isEqualTo("COMPLETED");
        assertThat(mode.statusInDb(later.getId())).as("別の予定は変えない").isEqualTo("SCHEDULED");
        runBatchAt(START.plusMinutes(1));
        assertState(schedule, "COMPLETED", "NORMAL", "期間内のバッチの後");
    }

    @Test
    @DisplayName("AC-17: 予定の実施中に別のモードへ PUT するとモードだけ変わり、終了時刻に NORMAL へ戻る")
    void AC17_別モードへ変えても終了時刻に戻る() throws Exception {
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);
        runBatchAt(START);
        assertState(schedule, "ACTIVE", "MAINTENANCE", "自動開始");

        assertThat(statusOf(putMode("READ_ONLY"))).isEqualTo(200);
        runBatchAt(END.minusSeconds(1));
        assertState(schedule, "ACTIVE", "READ_ONLY", "終了の1秒前（バッチが予定のモードへ戻さない）");

        runBatchAt(END);
        assertState(schedule, "COMPLETED", "NORMAL", "終了ちょうど");
    }

    @Test
    @DisplayName("AC-17: 予定によらない即時切替は、バッチでは戻らない")
    void AC17_即時切替は自動では戻らない() throws Exception {
        proveBatchWorks();
        assertThat(statusOf(putMode("READ_ONLY"))).isEqualTo(200);

        runBatchAt(END.plusDays(30));

        assertThat(mode.modeInDb()).isEqualTo("READ_ONLY");
    }

    // ===== 途中失敗 =====

    @Test
    @DisplayName("AC-15（途中失敗）: 自動開始で予定の更新が失敗したらモードも監査も変わらず、次の分にやり直せる")
    void AC15_自動開始の途中失敗() {
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);
        whileStatusIsRejected("ACTIVE", () -> {
            try {
                runBatchAt(START);
            } catch (RuntimeException expected) {
                // 失敗を投げるか、記録して次へ進むかは問わない。何も残らないことだけを下で見る。
            }
            assertState(schedule, "SCHEDULED", "NORMAL", "更新に失敗した回");
        });
        assertThat(automaticSwitchAudits()).as("失敗した切替は監査に残らない").isEmpty();

        runBatchAt(START.plusMinutes(1));
        assertState(schedule, "ACTIVE", "MAINTENANCE", "次の分");
        assertThat(automaticSwitchAudits()).containsExactly("NORMAL→MAINTENANCE");
    }

    @Test
    @DisplayName("裁定11: 同じ予定が失敗し続けても、失敗の履歴と運営者への通知は、失敗し始めた回の1件だけ")
    void 裁定11_失敗し始めた回だけ通知する() {
        planned(MaintenanceMode.MAINTENANCE, START, END);
        long lastLogId = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM batch_job_logs", Long.class);
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                MembershipTestHelper.insertUserRole(em, operatorId, "SYSTEM_ADMIN", null, null));
        try {
            whileStatusIsRejected("ACTIVE", () -> {
                assertThatThrownBy(() -> runBatchAt(START)).as("失敗し始めた回").hasCauseInstanceOf(DataAccessException.class);
                runBatchAt(START.plusMinutes(1));
                runBatchAt(START.plusMinutes(2));
            });

            await("失敗の通知").atMost(Duration.ofSeconds(30)).until(() -> failureNotifications() > 0);
            drainAudits();
            assertThat(failureNotifications()).as("運営者への通知").isEqualTo(1);
            assertThat(jdbc.queryForList("SELECT status FROM batch_job_logs WHERE id > ? AND job_name = "
                    + "'maintenance-mode-transition' ORDER BY id", String.class, lastLogId))
                    .as("バッチの履歴").containsExactly("FAILED", "SUCCESS", "SUCCESS");
        } finally {
            jdbc.update("DELETE FROM notifications WHERE user_id = ?", operatorId);
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", operatorId);
        }
    }

    private long failureNotifications() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id = ? AND notification_type = "
                + "'BATCH_FAILED'", Long.class, operatorId);
    }

    @Test
    @DisplayName("AC-17（途中失敗）: PUT NORMAL で予定を完了にできなければ、モードも戻さない")
    void AC17_PUT_NORMALの途中失敗() throws Exception {
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);
        assertThat(statusOf(activate(schedule))).isEqualTo(200);

        whileStatusIsRejected("COMPLETED", () -> {
            assertThat(statusOf(putMode("NORMAL"))).isGreaterThanOrEqualTo(400);
            assertState(schedule, "ACTIVE", "MAINTENANCE", "失敗した PUT NORMAL の後");
        });
    }

    // ===== 裁定13 取消・変更との同時実行 =====

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"取消", "延期"})
    @DisplayName("裁定13: 自動開始と同時に取り消した・延期した予定は始まらない")
    void 裁定13_自動開始と取消や延期の同時実行(String change) throws Exception {
        proveBatchWorks();
        List<String> before = automaticSwitchAudits();
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);
        LocalDateTime postponed = START.plusDays(1);
        boolean cancel = "取消".equals(change);

        behindStateLockAt(START, () -> {
            if (cancel) {
                scheduleService.deleteSchedule(schedule.getId());
            } else {
                scheduleService.updateSchedule(schedule.getId(), new UpdateMaintenanceScheduleRequest(
                        "延期", null, "MAINTENANCE", postponed, postponed.plusHours(1)));
            }
        }, List.of(batch::runBatch));

        assertState(schedule, cancel ? "CANCELLED" : "SCHEDULED", "NORMAL", change);
        assertThat(startsAtInDb(schedule)).as("開始日時を古い値で上書きしない").isEqualTo(cancel ? START : postponed);
        assertThat(automaticSwitchAudits()).as("一瞬もモードを変えない").isEqualTo(before);
    }

    // ===== 検分後の裁定12・13 =====

    @Test
    @DisplayName("壁時計の Bean を使う（UTC の時計を取り違えると9時間ずれる）")
    void 壁時計を使う() {
        assertThat(ReflectionTestUtils.getField(AopTestUtils.<Object>getUltimateTargetObject(batch), "wallClock"))
                .isSameAs(context.getBean("wallClock"));
    }

    @Test
    @DisplayName("裁定10: アプリ全体の構成でも、スケジューラを指定しない定期実行は WebSocket ブローカーの共有側で動く")
    void 裁定10_共有スケジューラの解決は変わらない() throws Exception {
        TaskSchedulerRouter router = new TaskSchedulerRouter();
        router.setBeanFactory(((ConfigurableApplicationContext) context).getBeanFactory());
        CompletableFuture<String> thread = new CompletableFuture<>();

        router.schedule(() -> thread.complete(Thread.currentThread().getName()), Instant.now());

        assertThat(thread.get(10, TimeUnit.SECONDS)).startsWith("MessageBroker-");
        assertThat(context.getBean(TaskScheduler.class)).isSameAs(context.getBean("messageBrokerTaskScheduler"));
    }

    @Test
    @DisplayName("裁定3: 即時切替のために見送ったまま終了時刻に達した予定は、切替中でも CANCELLED にし、稼働モードは変えない")
    void 裁定3_見送りのまま過ぎた予定は取り消す() throws Exception {
        MaintenanceScheduleEntity due = planned(MaintenanceMode.MAINTENANCE, START, END);
        assertThat(statusOf(putMode("READ_ONLY"))).isEqualTo(200);
        runBatchAt(END.minusSeconds(1));
        assertState(due, "SCHEDULED", "READ_ONLY", "終了の1秒前までは見送り");

        runBatchAt(END);

        assertState(due, "CANCELLED", "READ_ONLY", "終了ちょうど");
    }

    @Test
    @DisplayName("期間が重なる既存の予定でも、終える予定を先に処理して、同じ回で残りの予定を始める")
    void 終える予定を先に処理する() throws Exception {
        // 重なりを拒否する前に登録された予定。開始の早い順だけで並べると、外側の予定を先に見て見送ってしまう。
        MaintenanceScheduleEntity outer = planned(MaintenanceMode.READ_ONLY, START, END.plusHours(1));
        MaintenanceScheduleEntity inner = planned(MaintenanceMode.MAINTENANCE, START.plusMinutes(10), END);
        assertThat(statusOf(activate(inner))).isEqualTo(200);

        runBatchAt(END);

        assertThat(mode.statusInDb(inner.getId())).as("終える予定").isEqualTo("COMPLETED");
        assertState(outer, "ACTIVE", "READ_ONLY", "残りの予定");
    }

    @Test
    @DisplayName("裁定13: 自動終了が先に確定したら、同時の「完了」は 409 で、監査は自動終了の1回だけ")
    void 裁定13_自動終了と完了の同時実行() throws Exception {
        MaintenanceScheduleEntity schedule = started();

        List<Integer> statuses = raceBehindStateLock(() -> scheduleService.transitionIfDue(schedule.getId(), END),
                List.of(() -> statusOf(complete(schedule))));

        assertThat(statuses).containsExactly(409);
        assertState(schedule, "COMPLETED", "NORMAL", "自動終了が先");
        assertThat(automaticSwitchAudits()).containsExactly("NORMAL→MAINTENANCE", "MAINTENANCE→NORMAL");
    }

    @ParameterizedTest(name = "先に確定={0}")
    @ValueSource(strings = {"完了", "PUT NORMAL"})
    @DisplayName("裁定13: 運営者の「完了」・PUT NORMAL が先に確定したら、同時の自動終了は何もしない")
    void 裁定13_運営者の終了と自動終了の同時実行(String first) {
        MaintenanceScheduleEntity schedule = started();

        int transitions = behindStateLockAt(END, () -> {
            if ("完了".equals(first)) {
                scheduleService.complete(schedule.getId());
            } else {
                switchService.switchMode(SystemOperationMode.NORMAL, null, operatorId);
            }
        }, List.of(batch::runBatch));

        assertThat(transitions).isZero();
        assertState(schedule, "COMPLETED", "NORMAL", first + "が先");
    }

    @Test
    @DisplayName("裁定13: 自動終了が先に確定したら、同時の PUT NORMAL は 200 で何も変えない")
    void 裁定13_自動終了とPUT_NORMALの同時実行() throws Exception {
        MaintenanceScheduleEntity schedule = started();

        List<Integer> statuses = raceBehindStateLock(() -> scheduleService.transitionIfDue(schedule.getId(), END),
                List.of(() -> statusOf(putMode("NORMAL"))));

        assertThat(statuses).containsExactly(200);
        assertState(schedule, "COMPLETED", "NORMAL", "自動終了が先");
        assertThat(jdbc.queryForObject("SELECT changed_by FROM maintenance_mode_state", Long.class))
                .as("切り替えたのは自動終了").isNull();
    }

    @Test
    @DisplayName("裁定12: 実施中の予定は変更できないが、終了と同時刻に始まる予定を足せば同じ回で引き継いで延ばせる")
    void 裁定12_続きの予定で延ばす() throws Exception {
        MaintenanceScheduleEntity schedule = started();
        assertThat(statusOf(send(HttpMethod.PUT, SCHEDULES_API + "/" + schedule.getId(), operatorToken,
                scheduleJson(START, END.plusHours(1))))).as("実施中の予定の変更").isEqualTo(409);
        MvcResult created = post(SCHEDULES_API, operatorToken, scheduleJson(END, END.plusHours(1)));
        assertThat(statusOf(created)).as("続きの予定").isEqualTo(201);

        runBatchAt(END);

        assertThat(mode.statusInDb(schedule.getId())).isEqualTo("COMPLETED");
        assertThat(originInDb()).isEqualTo(json(created).path("data").path("id").asLong());
        assertThat(mode.modeInDb()).isEqualTo("MAINTENANCE");
    }

    @Test
    @DisplayName("裁定12: 通常へ戻してから即時切替をやり直せば、元の終了時刻を過ぎても停止が続く")
    void 裁定12_即時切替で延ばす() throws Exception {
        MaintenanceScheduleEntity schedule = started();
        assertThat(statusOf(putMode("MAINTENANCE"))).as("同じモードの指定だけでは由来の予定が外れない").isEqualTo(200);
        assertThat(originInDb()).isEqualTo(schedule.getId());

        assertThat(statusOf(putMode("NORMAL"))).isEqualTo(200);
        assertThat(statusOf(putMode("MAINTENANCE"))).isEqualTo(200);
        runBatchAt(END.plusHours(5));

        assertState(schedule, "COMPLETED", "MAINTENANCE", "元の終了時刻の後");
    }

    @Test
    @DisplayName("手動起動: 運営者は時刻に達した予定を動かせ、未ログインは 401・一般利用者は 403 で何も動かない")
    void 手動起動の認可() {
        String trigger = "/api/v1/system-admin/batch/maintenance-mode-transition/trigger";
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);
        atTime(START, () -> {
            assertThat(triggerStatus(trigger, null)).as("未ログイン").isEqualTo(401);
            assertThat(triggerStatus(trigger, memberToken)).as("一般利用者").isEqualTo(403);
            assertState(schedule, "SCHEDULED", "NORMAL", "拒否の後");

            assertThat(triggerStatus(trigger, operatorToken)).as("運営者").isEqualTo(200);
            assertState(schedule, "ACTIVE", "MAINTENANCE", "手動起動の後");
        });
    }

    // ===== 補助 =====

    private MaintenanceScheduleEntity started() {
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);
        runBatchAt(START);
        assertState(schedule, "ACTIVE", "MAINTENANCE", "前提: 自動開始");
        return schedule;
    }

    private int triggerStatus(String path, String token) {
        try {
            return statusOf(mockMvc.perform(builder(HttpMethod.POST, path, token, null).param("sync", "true")).andReturn());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static String scheduleJson(LocalDateTime startsAt, LocalDateTime endsAt) {
        return "{\"title\":\"延長\",\"mode\":\"MAINTENANCE\",\"startsAt\":\"" + startsAt + "\",\"endsAt\":\"" + endsAt + "\"}";
    }

    /** 2台で同時に動かし、遷移させた件数の合計を返す。切替え直しは最終状態にも監査にも出ないため、件数で見る。 */
    private int twoServersAt(LocalDateTime jst) {
        return behindStateLockAt(jst, () -> { }, List.of(batch::runBatch, batch::runBatch));
    }

    private int behindStateLockAt(LocalDateTime jst, Runnable first, List<Callable<Integer>> batches) {
        AtomicInteger transitions = new AtomicInteger();
        atTime(jst, () -> {
            try {
                raceBehindStateLock(first, batches).forEach(transitions::addAndGet);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new AssertionError("同時実行のバッチが失敗した", e);
            }
        });
        return transitions.get();
    }

    private String changedAt() {
        return jdbc.queryForObject("SELECT CAST(changed_at AS CHAR) FROM maintenance_mode_state", String.class);
    }

    private interface Check {
        void run() throws Exception;
    }

    /** 予定がその状態になる更新を、DB に実際に拒否させる。 */
    private void whileStatusIsRejected(String status, Check check) {
        jdbc.execute("ALTER TABLE maintenance_schedules ADD CONSTRAINT trial_reject_status CHECK (status <> '"
                + status + "')");
        try {
            check.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            jdbc.execute("ALTER TABLE maintenance_schedules DROP CHECK trial_reject_status");
        }
    }

    private static List<String> adminLogsDuring(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger("com.mannschaft.app.admin");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
        }
        return List.copyOf(appender.list).stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static Duration intervalOf(Scheduled scheduled) {
        if (!scheduled.cron().isEmpty()) {
            LocalDateTime first = CronExpression.parse(scheduled.cron()).next(START);
            return Duration.between(first, CronExpression.parse(scheduled.cron()).next(first));
        }
        long amount = Math.max(scheduled.fixedDelay(), scheduled.fixedRate());
        return Duration.of(amount, scheduled.timeUnit().toChronoUnit());
    }
}
