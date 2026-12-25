package com.mannschaft.app.admin.maintenance;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mannschaft.app.admin.MaintenanceMode;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.batch.MaintenanceModeTransitionBatch;
import com.mannschaft.app.admin.dto.UpdateMaintenanceScheduleRequest;
import com.mannschaft.app.admin.entity.MaintenanceScheduleEntity;
import com.mannschaft.app.admin.service.MaintenanceScheduleService;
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
import org.springframework.scheduling.support.CronExpression;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261224-2207 試練: 予定の自動開始・自動終了と、設計書に無かった状態遷移（AC-14〜17・22）。
 */
@DisplayName("稼働モード: 自動遷移（AC-14〜17）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MaintenanceModeTransitionIT extends AbstractMaintenanceTransitionIT {

    @Autowired private MaintenanceScheduleService scheduleService;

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

    // ===== 補助 =====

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
