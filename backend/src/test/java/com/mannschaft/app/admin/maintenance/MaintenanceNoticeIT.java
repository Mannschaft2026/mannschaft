package com.mannschaft.app.admin.maintenance;

import com.mannschaft.app.admin.MaintenanceMode;
import com.mannschaft.app.admin.batch.MaintenanceNoticeBatch;
import com.mannschaft.app.admin.dto.CreateMaintenanceScheduleRequest;
import com.mannschaft.app.admin.dto.UpdateMaintenanceScheduleRequest;
import com.mannschaft.app.admin.service.MaintenanceScheduleService;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.notification.fanout.FanoutPageRequest;
import com.mannschaft.app.notification.fanout.FanoutRecipient;
import com.mannschaft.app.notification.fanout.FanoutRecipientSource;
import com.mannschaft.app.notification.fanout.FanoutRecipientSourceRegistry;
import com.mannschaft.app.notification.fanout.NotificationFanoutWorker;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpMethod;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261224-2207 第4陣の試練: 全利用者への事前通知（登録時・24時間前・1時間前。AC-23〜26）。
 *
 * <p>時刻は、予定の登録・変更は {@link MaintenanceScheduleService} の壁時計、回を拾う処理は
 * {@link MaintenanceNoticeBatch} の壁時計を固定して進める。配信は実物の fan-out Worker を直接呼ぶ。
 * 通知の登録の失敗は、ジョブ表の CHECK 制約で起こす（自前の Bean はモックしない）。</p>
 */
@DisplayName("稼働モード: 事前通知（AC-23〜26）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MaintenanceNoticeIT extends AbstractMaintenanceTransitionIT {

    private static final String SOURCE_TYPE = "MAINTENANCE_SCHEDULE";
    private static final String SCOPE_TYPE = "ALL_USERS";
    private static final String TITLE = "Database upgrade";
    private static final String OPERATOR_BODY = "OPERATOR-BODY-MUST-NOT-BE-SENT";
    private static final Pattern DATE_OR_TIME = Pattern.compile(
            "\\d{1,2}[:：]\\d{2}|\\d{4}\\s*[-/.年]|\\d{1,2}\\s*月\\s*\\d{1,2}\\s*日|\\d{1,2}/\\d{1,2}");
    private static final Pattern KANA = Pattern.compile("[\\p{IsHiragana}\\p{IsKatakana}]");

    @Autowired private MaintenanceNoticeBatch notices;
    @Autowired private MaintenanceScheduleService scheduleService;
    @Autowired private NotificationFanoutWorker worker;
    @Autowired private FanoutRecipientSourceRegistry sources;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private final List<Long> extraUsers = new ArrayList<>();
    /** 登録の時刻。予定の日時はここからの相対で置く。 */
    private final LocalDateTime registeredAt = MaintenanceModeFixture.jstNow();

    @AfterEach
    void removeNoticeTraces() {
        jdbc.update("DELETE FROM notifications WHERE source_type = ?", SOURCE_TYPE);
        jdbc.update("DELETE m FROM notification_fanout_job_messages m JOIN notification_fanout_jobs j "
                + "ON j.id = m.job_id WHERE j.scope_type = ?", SCOPE_TYPE);
        jdbc.update("DELETE FROM notification_fanout_jobs WHERE scope_type = ?", SCOPE_TYPE);
        if (!extraUsers.isEmpty()) {
            String marks = String.join(",", Collections.nCopies(extraUsers.size(), "?"));
            jdbc.update("DELETE FROM users WHERE id IN (" + marks + ")", extraUsers.toArray());
            extraUsers.clear();
        }
    }

    // ===== AC-23 回と境界 =====

    @Test
    @DisplayName("AC-23: 25時間後の予定には、登録時・24時間前・1時間前の3回が、それぞれの時刻になってから届く")
    void AC23_25時間後は3回() {
        LocalDateTime start = registeredAt.plusHours(25);
        long id = register(MaintenanceMode.MAINTENANCE, start);
        assertThat(received(memberId, id)).as("回を拾う前（登録の取引では送らない）").isEmpty();

        tick(registeredAt.plusMinutes(1));
        assertThat(received(memberId, id)).as("登録時").hasSize(1);
        tick(start.minusHours(24).minusSeconds(1));
        assertThat(received(memberId, id)).as("24時間前の1秒前").hasSize(1);
        tick(start.minusHours(24));
        assertThat(received(memberId, id)).as("24時間前ちょうど").hasSize(2);
        tick(start.minusHours(1).minusSeconds(1));
        assertThat(received(memberId, id)).as("1時間前の1秒前").hasSize(2);
        tick(start.minusHours(1));
        assertThat(received(memberId, id)).as("1時間前ちょうど").hasSize(3);
        tick(start.minusHours(1).plusMinutes(1));
        assertThat(received(memberId, id)).as("次の周期では増えない").hasSize(3);

        assertThat(jdbc.queryForList("SELECT DISTINCT notification_type FROM notifications WHERE source_type = ? "
                + "AND source_id = ?", String.class, SOURCE_TYPE, id)).containsExactly("SYSTEM_NOTICE");
    }

    @ParameterizedTest(name = "開始が登録の{0}秒後 → {1}回")
    @CsvSource({"1800,1", "3600,1", "3601,2", "86400,2", "86401,3"})
    @DisplayName("AC-23・裁定1: 登録の時点で過ぎている回は送らない。ちょうど24時間後・1時間後の登録はその回を送らない")
    void AC23_登録時点で過ぎた回は送らない(long secondsAhead, int expected) {
        LocalDateTime start = registeredAt.plusSeconds(secondsAhead);
        long id = register(MaintenanceMode.MAINTENANCE, start);
        LocalDateTime first = registeredAt.plusMinutes(1);

        tick(first);
        for (LocalDateTime due : List.of(start.minusHours(24), start.minusHours(1))) {
            if (due.isAfter(first)) {
                tick(due);
            }
        }

        assertThat(received(memberId, id)).hasSize(expected);
    }

    // ===== 裁定3 遅れ =====

    @ParameterizedTest(name = "{0}が{1}秒遅れ → {2}回")
    @CsvSource({"REGISTERED,1800,1", "REGISTERED,1801,0", "DAY_BEFORE,1800,1", "DAY_BEFORE,1801,0",
            "HOUR_BEFORE,1800,1", "HOUR_BEFORE,1801,0"})
    @DisplayName("裁定3: 予定時刻から30分以内の遅れは送り、超えたら送らない")
    void 裁定3_遅れの境界(String round, long delaySeconds, int expected) {
        LocalDateTime start = registeredAt.plusHours(48);
        long id = register(MaintenanceMode.MAINTENANCE, start);
        LocalDateTime due = switch (round) {
            case "REGISTERED" -> registeredAt;
            case "DAY_BEFORE" -> start.minusHours(24);
            default -> start.minusHours(1);
        };

        tick(due.plusSeconds(delaySeconds));

        assertThat(received(memberId, id)).hasSize(expected);
    }

    @ParameterizedTest(name = "作成日時が{0}分前")
    @ValueSource(longs = {10, 4320})
    @DisplayName("裁定3: 配備前からある予定には登録時を送らず、24時間前・1時間前は送る")
    void 裁定3_配備前からある予定(long minutesOld) {
        LocalDateTime start = registeredAt.plusHours(48);
        // サービスを通らずに置いた行が、配備前からある予定にあたる。
        long id = planned(MaintenanceMode.MAINTENANCE, start, start.plusHours(1)).getId();
        jdbc.update("UPDATE maintenance_schedules SET created_at = created_at - INTERVAL ? MINUTE, "
                + "updated_at = updated_at - INTERVAL ? MINUTE WHERE id = ?", minutesOld, minutesOld, id);

        tick(registeredAt.plusMinutes(1));
        assertThat(received(memberId, id)).as("登録時は送らない").isEmpty();
        tick(start.minusHours(24));
        assertThat(received(memberId, id)).as("24時間前").hasSize(1);
        tick(start.minusHours(1));
        assertThat(received(memberId, id)).as("1時間前").hasSize(2);
    }

    // ===== AC-25・裁定2・4 変更と取消 =====

    @Test
    @DisplayName("AC-25: 24時間前の回を送る前に開始日時を変えると、残りの回は新しい日時で1回ずつ届く")
    void AC25_送る前の日時変更() {
        LocalDateTime start = registeredAt.plusHours(48);
        LocalDateTime moved = start.plusHours(5);
        long id = register(MaintenanceMode.MAINTENANCE, start);
        tick(registeredAt.plusMinutes(1));

        change(registeredAt.plusHours(1), id, TITLE, MaintenanceMode.MAINTENANCE, moved);
        tick(registeredAt.plusHours(1).plusMinutes(1));
        assertThat(received(memberId, id)).as("登録時は送り直さない").hasSize(1);
        tick(start.minusHours(24));
        assertThat(received(memberId, id)).as("前の日時の24時間前").hasSize(1);
        tick(moved.minusHours(24));
        assertThat(received(memberId, id)).as("新しい日時の24時間前").hasSize(2);
        tick(start.minusHours(1));
        assertThat(received(memberId, id)).as("前の日時の1時間前").hasSize(2);
        tick(moved.minusHours(1));
        assertThat(received(memberId, id)).as("新しい日時の1時間前").hasSize(3);
    }

    @Test
    @DisplayName("AC-25・裁定2: 24時間前の回を送った後に開始日時を変えると、新しい日時の24時間前をもう一度送る")
    void AC25_送った後の日時変更() {
        LocalDateTime start = registeredAt.plusHours(48);
        LocalDateTime moved = start.plusHours(5);
        long id = register(MaintenanceMode.MAINTENANCE, start);
        tick(registeredAt.plusMinutes(1));
        tick(start.minusHours(24));
        assertThat(received(memberId, id)).hasSize(2);

        change(start.minusHours(20), id, TITLE, MaintenanceMode.MAINTENANCE, moved);
        tick(start.minusHours(20));
        assertThat(received(memberId, id)).as("変更の直後には何も送らない").hasSize(2);
        tick(moved.minusHours(24));
        assertThat(received(memberId, id)).as("新しい日時の24時間前").hasSize(3);
        tick(start.minusHours(1));
        assertThat(received(memberId, id)).as("前の日時の1時間前").hasSize(3);
        tick(moved.minusHours(1));
        assertThat(received(memberId, id)).as("新しい日時の1時間前").hasSize(4);
    }

    @ParameterizedTest(name = "変更の{0}秒後を開始にする → 合計{1}回")
    @CsvSource({"3000,1", "85800,2", "86400,2"})
    @DisplayName("裁定1: 開始日時の変更の時点で過ぎている回（ちょうどを含む）は送らない")
    void 裁定1_過ぎた回になる日時への変更(long secondsAhead, int expected) {
        long id = register(MaintenanceMode.MAINTENANCE, registeredAt.plusHours(72));
        tick(registeredAt.plusMinutes(1));
        LocalDateTime changedAt = registeredAt.plusHours(1);
        LocalDateTime moved = changedAt.plusSeconds(secondsAhead);

        change(changedAt, id, TITLE, MaintenanceMode.MAINTENANCE, moved);
        tick(changedAt.plusMinutes(1));
        if (moved.minusHours(1).isAfter(changedAt.plusMinutes(1))) {
            tick(moved.minusHours(1));
        }

        assertThat(received(memberId, id)).hasSize(expected);
    }

    @Test
    @DisplayName("裁定2: 題名・本文・終了日時・モードだけの変更では送り直さず、残りの回は新しい題名とモードで届く")
    void 裁定2_開始日時以外の変更() {
        LocalDateTime start = registeredAt.plusHours(48);
        long id = register(MaintenanceMode.MAINTENANCE, start);
        tick(registeredAt.plusMinutes(1));

        atServiceTime(registeredAt.plusHours(2), () -> scheduleService.updateSchedule(id,
                new UpdateMaintenanceScheduleRequest("Second title", "changed", "READ_ONLY", start, start.plusHours(3))));
        tick(registeredAt.plusHours(2).plusMinutes(1));
        assertThat(received(memberId, id)).as("登録時は送り直さない").hasSize(1);
        tick(start.minusHours(24));
        assertThat(received(memberId, id)).hasSize(2);
        assertThat(received(memberId, id).get(1)).contains("Second title").contains("閲覧のみ");

        change(start.minusHours(20), id, "Third title", MaintenanceMode.READ_ONLY, start);
        tick(start.minusHours(20));
        assertThat(received(memberId, id)).as("24時間前は送り直さない").hasSize(2);
        tick(start.minusHours(1));
        assertThat(received(memberId, id)).hasSize(3);
        assertThat(received(memberId, id).get(2)).contains("Third title");
    }

    @ParameterizedTest(name = "{0}（登録時の回の後={1}）")
    @CsvSource({"取消,false", "取消,true", "手動開始,false", "手動開始,true", "完了,false", "完了,true"})
    @DisplayName("AC-25・裁定4: 取消・手動開始・完了の後は、どの回も送らない")
    void AC25_SCHEDULEDでない予定には送らない(String action, boolean afterFirst) throws Exception {
        LocalDateTime start = registeredAt.plusHours(48);
        long id = register(MaintenanceMode.MAINTENANCE, start);
        if (afterFirst) {
            tick(registeredAt.plusMinutes(1));
            assertThat(received(memberId, id)).hasSize(1);
        }

        String api = SCHEDULES_API + "/" + id;
        if ("取消".equals(action)) {
            scheduleService.deleteSchedule(id);
        } else {
            assertThat(statusOf(post(api + "/activate", operatorToken, null))).isEqualTo(200);
            if ("完了".equals(action)) {
                assertThat(statusOf(send(HttpMethod.PATCH, api + "/complete", operatorToken, null))).isEqualTo(200);
            }
        }
        tick(registeredAt.plusMinutes(2));
        tick(start.minusHours(24));
        tick(start.minusHours(1));

        assertThat(received(memberId, id)).hasSize(afterFirst ? 1 : 0);
    }

    @Test
    @DisplayName("裁定2: 秒未満の端数が付いた開始日時は、同じ日時のまま題名を変えても、開始日時の変更にならない")
    void 裁定2_端数のある開始日時は変更にならない() {
        // 本番の列は秒精度（V10.004）で端数を四捨五入する。テストの表は Entity から作られ端数を保つので、そろえる。
        jdbc.execute("ALTER TABLE maintenance_schedules MODIFY starts_at DATETIME NOT NULL");
        try {
            LocalDateTime start = registeredAt.plusHours(48).plusNanos(700_000_000);
            long id = register(MaintenanceMode.MAINTENANCE, start);
            tick(registeredAt.plusMinutes(1));
            LocalDateTime changedAt = start.minusHours(24).plusMinutes(5);

            change(changedAt, id, "Renamed", MaintenanceMode.MAINTENANCE, start);
            tick(changedAt.plusMinutes(1));

            assertThat(received(memberId, id)).as("変更の前に来ていた24時間前の回は、取り下げられない").hasSize(2);
        } finally {
            jdbc.execute("ALTER TABLE maintenance_schedules MODIFY starts_at DATETIME(6) NOT NULL");
        }
    }

    @Test
    @DisplayName("裁定15: 開始日時を A→B→A と変えても、A で送信済みの回は二重に登録されない")
    void 裁定15_元の日時へ戻しても二重に登録しない() {
        LocalDateTime start = registeredAt.plusHours(48);
        long id = register(MaintenanceMode.MAINTENANCE, start);
        tick(registeredAt.plusMinutes(1));
        LocalDateTime due = start.minusHours(24);
        tick(due);
        assertThat(jobCount(id)).isEqualTo(2);

        change(due.plusMinutes(5), id, TITLE, MaintenanceMode.MAINTENANCE, start.plusHours(5));
        change(due.plusMinutes(10), id, TITLE, MaintenanceMode.MAINTENANCE, start);
        tick(due.plusMinutes(11));

        assertThat(jobCount(id)).as("A の24時間前は登録し直さない").isEqualTo(2);
        assertThat(received(memberId, id)).hasSize(2);
        tick(start.minusHours(1));
        assertThat(jobCount(id)).as("A の1時間前は1回だけ").isEqualTo(3);
        assertThat(received(memberId, id)).hasSize(3);
    }

    // ===== AC-24 宛先・言語・文言 =====

    @Test
    @DisplayName("AC-24・裁定5: 宛先は ACTIVE かつ未削除の利用者だけ（受信者ソースはページと分割で漏れ・重複が無い）")
    void AC24_宛先の受信者ソース() {
        Expected expected = usersOfEveryStatus();
        FanoutRecipientSource source = sources.resolve(SCOPE_TYPE).orElseThrow();
        long from = Collections.min(extraUsers) - 1;

        assertThat(recipientsOf(source, from, 0, 1)).containsExactlyElementsOf(expected.included());
        List<Long> sharded = new ArrayList<>();
        IntStream.range(0, 3).forEach(shard -> sharded.addAll(recipientsOf(source, from, shard, 3)));
        assertThat(sharded).containsExactlyInAnyOrderElementsOf(expected.included());
        assertThat(source.countRecipients("ALL", true)).isGreaterThanOrEqualTo(expected.included().size());
    }

    @Test
    @DisplayName("AC-24: 凍結・退会・同意待ちなどには届かず、ACTIVE な利用者には届く")
    void AC24_配信の宛先() {
        Expected expected = usersOfEveryStatus();
        long id = register(MaintenanceMode.MAINTENANCE, registeredAt.plusHours(48));

        tick(registeredAt.plusMinutes(1));

        expected.included().forEach(user -> assertThat(received(user, id)).as("ACTIVE %s", user).hasSize(1));
        expected.excluded().forEach((user, state) -> assertThat(received(user, id)).as(state).isEmpty());
    }

    @Test
    @DisplayName("AC-24: 1,001人でも漏れと重複が無い")
    void AC24_1001人() {
        List<Long> ids = createUsers(IntStream.range(0, 1001).mapToObj(i -> "ja").toList(),
                UserEntity.UserStatus.ACTIVE);
        long id = register(MaintenanceMode.MAINTENANCE, registeredAt.plusHours(48));

        tick(registeredAt.plusMinutes(1));
        tick(registeredAt.plusMinutes(2));

        Map<Long, Long> counts = new LinkedHashMap<>();
        jdbc.query("SELECT user_id, COUNT(*) FROM notifications WHERE source_type = ? AND source_id = ? "
                + "GROUP BY user_id", rs -> {
            counts.put(rs.getLong(1), rs.getLong(2));
        }, SOURCE_TYPE, id);
        assertThat(counts.keySet()).containsAll(ids);
        assertThat(ids).allSatisfy(user -> assertThat(counts.get(user)).isEqualTo(1L));
    }

    @Test
    @DisplayName("AC-24・裁定6: 6言語で、題名・相対表現・モードの違いが分かり、日時と運営の本文は入らない")
    void AC24_6言語の文言() {
        List<String> locales = List.of("ja", "en", "zh", "ko", "es", "de");
        List<Long> readers = createUsers(locales, UserEntity.UserStatus.ACTIVE);
        LocalDateTime readOnlyStart = registeredAt.plusHours(48);
        LocalDateTime fullStart = registeredAt.plusHours(96);
        long readOnly = register(MaintenanceMode.READ_ONLY, readOnlyStart);
        long full = register(MaintenanceMode.MAINTENANCE, fullStart);

        tick(registeredAt.plusMinutes(1));
        for (LocalDateTime start : List.of(readOnlyStart, fullStart)) {
            tick(start.minusHours(24));
            tick(start.minusHours(1));
        }

        Map<String, List<String>> byLocaleAndMode = new LinkedHashMap<>();
        for (int i = 0; i < locales.size(); i++) {
            for (long schedule : List.of(readOnly, full)) {
                List<String> texts = received(readers.get(i), schedule);
                String locale = locales.get(i);
                assertThat(texts).as("%s: 3回", locale).hasSize(3).doesNotHaveDuplicates();
                assertThat(texts).as(locale).allSatisfy(text -> {
                    assertThat(text).contains(TITLE).doesNotContain(OPERATOR_BODY)
                            .doesNotContain("{0}").doesNotContain("notification.");
                    assertThat(DATE_OR_TIME.matcher(text).find()).as("日時を入れない: %s", text).isFalse();
                    if (!locale.equals("ja")) {
                        assertThat(KANA.matcher(text).find()).as("日本語が混ざらない: %s", text).isFalse();
                    }
                });
                assertThat(texts.get(1)).as("%s: 24時間前の相対表現", locale).contains("24");
                byLocaleAndMode.put(locale + "/" + (schedule == readOnly ? "RO" : "FULL"), texts);
            }
        }
        for (int round = 0; round < 3; round++) {
            int index = round;
            for (String locale : locales) {
                assertThat(byLocaleAndMode.get(locale + "/RO").get(index)).as("%s: モードの違い", locale)
                        .isNotEqualTo(byLocaleAndMode.get(locale + "/FULL").get(index));
            }
            assertThat(locales.stream().map(locale -> byLocaleAndMode.get(locale + "/FULL").get(index)).toList())
                    .as("言語ごとに違う文言").doesNotHaveDuplicates();
        }
        assertThat(byLocaleAndMode.get("ja/RO")).allSatisfy(text -> assertThat(text).contains("閲覧のみ"));
        assertThat(byLocaleAndMode.get("ja/FULL")).allSatisfy(text -> assertThat(text).contains("利用できな"));
        assertThat(byLocaleAndMode.get("ja/FULL").get(1)).contains("24時間");
        assertThat(byLocaleAndMode.get("ja/FULL").get(2)).contains("1時間");
    }

    // ===== 裁定7・8 二重防止・周期 =====

    @Test
    @DisplayName("裁定8: 同じ回を2台同時に・続けて処理しても1回だけ。回を拾う処理は登録だけで、配信は Worker が行う")
    void 裁定8_同じ回は1回だけ() throws Exception {
        LocalDateTime start = registeredAt.plusHours(48);
        long id = register(MaintenanceMode.MAINTENANCE, start);

        for (LocalDateTime due : List.of(registeredAt.plusMinutes(1), start.minusHours(24))) {
            int before = received(memberId, id).size();
            twoServersNotify(due);
            atNoticeTime(due, notices::runBatch);
            assertThat(received(memberId, id)).as("Worker の前は配信しない").hasSize(before);
            assertThat(jobCount(id)).as("回ごとにジョブは1件").isEqualTo(before + 1);

            deliver();
            tick(due.plusMinutes(1));
            assertThat(received(memberId, id)).hasSize(before + 1);
            assertThat(jobCount(id)).isEqualTo(before + 1);
        }
    }

    @Test
    @DisplayName("裁定8: 1分周期の定期実行で、分散ロックを持ち、壁時計の Bean を使う")
    void 裁定8_毎分動く() throws Exception {
        Method method = MaintenanceNoticeBatch.class.getMethod("runBatch");

        Scheduled scheduled = AnnotatedElementUtils.findMergedAnnotation(method, Scheduled.class);
        assertThat(scheduled).as("@Scheduled").isNotNull();
        assertThat(Math.max(scheduled.fixedDelay(), scheduled.fixedRate()) == 60_000
                || scheduled.cron().matches("\\S+ \\* \\* \\* \\* \\*")).as("1分周期").isTrue();
        assertThat(AnnotatedElementUtils.hasAnnotation(method, SchedulerLock.class)).as("ShedLock").isTrue();
        assertThat(ReflectionTestUtils.getField(AopTestUtils.<Object>getUltimateTargetObject(notices), "wallClock"))
                .isSameAs(context.getBean("wallClock"));
    }

    // ===== AC-26・裁定7 通知の登録の失敗 =====

    @Test
    @DisplayName("AC-26・裁定7: 通知の登録に失敗しても予定の登録・変更・自動遷移は成功し、次の周期でやり直す")
    void AC26_登録の失敗は切替を止めない() throws Exception {
        LocalDateTime start = START;
        long[] id = new long[1];
        whileJobsAreRejected("scope_type <> 'ALL_USERS'", () -> {
            MvcResult created = post(SCHEDULES_API, operatorToken, scheduleJson(TITLE, start));
            assertThat(statusOf(created)).as("登録").isBetween(200, 201);
            id[0] = json(created).path("data").path("id").asLong();
            mode.own(id[0]);
            assertThat(statusOf(send(HttpMethod.PUT, SCHEDULES_API + "/" + id[0], operatorToken,
                    scheduleJson("Renamed", start)))).as("変更").isEqualTo(200);
            assertThatThrownBy(() -> tick(registeredAt.plusMinutes(1))).isInstanceOf(IllegalStateException.class);
            assertThat(jobCount(id[0])).isZero();
        });

        tick(registeredAt.plusMinutes(2));
        assertThat(received(memberId, id[0])).as("次の周期でやり直す").hasSize(1);
        tick(registeredAt.plusMinutes(3));
        assertThat(received(memberId, id[0])).as("二重には送らない").hasSize(1);

        // 1時間前の回の登録が失敗している間も、自動開始と自動終了は行われる。
        jdbc.update("DELETE m FROM notification_fanout_job_messages m JOIN notification_fanout_jobs j "
                + "ON j.id = m.job_id WHERE j.scope_type = ?", SCOPE_TYPE);
        jdbc.update("DELETE FROM notification_fanout_jobs WHERE scope_type = ?", SCOPE_TYPE);
        whileJobsAreRejected("source_id <> " + id[0], () -> {
            assertThatThrownBy(() -> tick(start.minusHours(1))).isInstanceOf(IllegalStateException.class);
            runBatchAt(start);
            assertThat(mode.statusInDb(id[0])).isEqualTo("ACTIVE");
            assertThat(mode.modeInDb()).isEqualTo("MAINTENANCE");
            runBatchAt(END);
            assertThat(mode.statusInDb(id[0])).isEqualTo("COMPLETED");
            assertThat(mode.modeInDb()).isEqualTo("NORMAL");
        });
    }

    @Test
    @DisplayName("裁定7: ある予定の通知の登録に失敗しても、ほかの予定は送り、30分を超えた回は後から送らない")
    void 裁定7_1件の失敗は他に及ばない() throws Exception {
        long failing = register(MaintenanceMode.MAINTENANCE, registeredAt.plusHours(48));
        long healthy = register(MaintenanceMode.MAINTENANCE, registeredAt.plusHours(72));

        whileJobsAreRejected("source_id <> " + failing, () -> {
            assertThatThrownBy(() -> atNoticeTime(registeredAt.plusMinutes(1), notices::runBatch))
                    .isInstanceOf(IllegalStateException.class);
            deliver();
            assertThat(received(memberId, healthy)).hasSize(1);
            assertThat(received(memberId, failing)).isEmpty();
        });
        tick(registeredAt.plusMinutes(31));

        assertThat(received(memberId, failing)).as("30分を超えた回は送らない").isEmpty();
        assertThat(received(memberId, healthy)).hasSize(1);
    }

    @Test
    @DisplayName("裁定7: 失敗し続けても、失敗の履歴と運営者への通知は、失敗し始めた回の1件だけ")
    void 裁定7_失敗し始めた回だけ通知する() throws Exception {
        long id = register(MaintenanceMode.MAINTENANCE, registeredAt.plusHours(48));
        long lastLogId = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM batch_job_logs", Long.class);
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                MembershipTestHelper.insertUserRole(em, operatorId, "SYSTEM_ADMIN", null, null));
        try {
            whileJobsAreRejected("source_id <> " + id, () -> {
                assertThatThrownBy(() -> tick(registeredAt.plusMinutes(1))).isInstanceOf(IllegalStateException.class);
                tick(registeredAt.plusMinutes(2));
                tick(registeredAt.plusMinutes(3));
            });

            await("失敗の通知").atMost(Duration.ofSeconds(30)).until(() -> failureNotifications() > 0);
            drainAudits();
            assertThat(failureNotifications()).as("運営者への通知").isEqualTo(1);
            assertThat(jdbc.queryForList("SELECT status FROM batch_job_logs WHERE id > ? AND job_name = "
                    + "'maintenance-notice' ORDER BY id", String.class, lastLogId))
                    .as("バッチの履歴").containsExactly("FAILED", "SUCCESS", "SUCCESS");
        } finally {
            jdbc.update("DELETE FROM notifications WHERE user_id = ?", operatorId);
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", operatorId);
        }
    }

    // ===== 部品 =====

    private long register(MaintenanceMode planned, LocalDateTime startsAt) {
        long[] id = new long[1];
        atServiceTime(registeredAt, () -> id[0] = scheduleService.createSchedule(new CreateMaintenanceScheduleRequest(
                TITLE, OPERATOR_BODY, planned.name(), startsAt, startsAt.plusHours(1)), operatorId).getId());
        mode.own(id[0]);
        return id[0];
    }

    private void change(LocalDateTime at, long id, String title, MaintenanceMode planned, LocalDateTime startsAt) {
        atServiceTime(at, () -> scheduleService.updateSchedule(id, new UpdateMaintenanceScheduleRequest(
                title, OPERATOR_BODY, planned.name(), startsAt, startsAt.plusHours(1))));
    }

    private static String scheduleJson(String title, LocalDateTime startsAt) {
        DateTimeFormatter format = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
        return "{\"title\":\"" + title + "\",\"mode\":\"MAINTENANCE\",\"startsAt\":\"" + startsAt.format(format)
                + "\",\"endsAt\":\"" + startsAt.plusHours(1).format(format) + "\"}";
    }

    private void atServiceTime(LocalDateTime jst, Runnable action) {
        withClock(scheduleService, jst, () -> {
            action.run();
            return null;
        });
    }

    private <T> T atNoticeTime(LocalDateTime jst, Supplier<T> action) {
        return withClock(notices, jst, action);
    }

    private static <T> T withClock(Object bean, LocalDateTime jst, Supplier<T> action) {
        Object target = AopTestUtils.getUltimateTargetObject(bean);
        Object original = ReflectionTestUtils.getField(target, "wallClock");
        ReflectionTestUtils.setField(target, "wallClock", Clock.fixed(
                jst.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant(), UserZoneLocalDateTimeParser.SERVER_ZONE));
        try {
            return action.get();
        } finally {
            ReflectionTestUtils.setField(target, "wallClock", original);
        }
    }

    /** その時刻で回を拾い、登録されたジョブを配信し切る。 */
    private void tick(LocalDateTime jst) {
        atNoticeTime(jst, notices::runBatch);
        deliver();
    }

    private void deliver() {
        String open = "SELECT COUNT(*) FROM notification_fanout_jobs WHERE scope_type = ? AND status <> 'DONE'";
        for (int i = 0; i < 10; i++) {
            worker.processReady();
            if (jdbc.queryForObject(open, Long.class, SCOPE_TYPE) == 0) {
                return;
            }
        }
        throw new AssertionError("fan-out ジョブを配信し切れない: " + jdbc.queryForList(
                "SELECT status, last_error FROM notification_fanout_jobs WHERE scope_type = ?", SCOPE_TYPE));
    }

    private void twoServersNotify(LocalDateTime jst) throws Exception {
        atNoticeTime(jst, () -> {
            CyclicBarrier barrier = new CyclicBarrier(2);
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                List<Future<Integer>> running = IntStream.range(0, 2).mapToObj(i -> pool.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    return notices.runBatch();
                })).toList();
                for (Future<Integer> future : running) {
                    future.get(30, TimeUnit.SECONDS);
                }
            } catch (Exception e) {
                throw new AssertionError("同時実行に失敗した", e);
            }
            return null;
        });
    }

    /** その利用者に届いた、その予定の通知（届いた順の「題名＋改行＋本文」）。 */
    private List<String> received(long userId, long scheduleId) {
        return jdbc.queryForList("SELECT CONCAT(title, '\\n', body) FROM notifications WHERE user_id = ? "
                + "AND source_type = ? AND source_id = ? ORDER BY id", String.class, userId, SOURCE_TYPE, scheduleId);
    }

    private long jobCount(long scheduleId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM notification_fanout_jobs WHERE scope_type = ? "
                + "AND source_id = ? AND shard_index = 0", Long.class, SCOPE_TYPE, scheduleId);
    }

    private long failureNotifications() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id = ? AND notification_type = "
                + "'BATCH_FAILED'", Long.class, operatorId);
    }

    private interface Check {
        void run() throws Exception;
    }

    /** {@code condition} を満たさない fan-out ジョブを DB が拒否する間だけ {@code check} を行う。 */
    private void whileJobsAreRejected(String condition, Check check) throws Exception {
        jdbc.execute("ALTER TABLE notification_fanout_jobs ADD CONSTRAINT trial_reject_notice CHECK ("
                + condition + ")");
        try {
            check.run();
        } finally {
            jdbc.execute("ALTER TABLE notification_fanout_jobs DROP CHECK trial_reject_notice");
        }
    }

    private List<Long> createUsers(List<String> locales, UserEntity.UserStatus status) {
        List<Long> ids = users.saveAll(locales.stream().map(locale -> UserEntity.builder()
                        .email("notice-" + UUID.randomUUID() + "@example.com")
                        .lastName("試練").firstName("通知").displayName("事前通知の試練").isSearchable(false)
                        .locale(locale).timezone("Asia/Tokyo").status(status).build()).toList())
                .stream().map(UserEntity::getId).toList();
        extraUsers.addAll(ids);
        return ids;
    }

    private record Expected(List<Long> included, Map<Long, String> excluded) {
    }

    private Expected usersOfEveryStatus() {
        List<Long> included = createUsers(List.of("ja", "en", "de"), UserEntity.UserStatus.ACTIVE);
        Map<Long, String> excluded = new LinkedHashMap<>();
        for (UserEntity.UserStatus status : UserEntity.UserStatus.values()) {
            if (status != UserEntity.UserStatus.ACTIVE) {
                excluded.put(createUsers(List.of("ja"), status).get(0), status.name());
            }
        }
        long deleted = createUsers(List.of("ja"), UserEntity.UserStatus.ACTIVE).get(0);
        jdbc.update("UPDATE users SET deleted_at = UTC_TIMESTAMP() WHERE id = ?", deleted);
        excluded.put(deleted, "削除済み");
        return new Expected(included, excluded);
    }

    /** 自分で作った利用者の範囲だけを、ページ（2件ずつ）でたどって返す。 */
    private List<Long> recipientsOf(FanoutRecipientSource source, long after, int shard, int shards) {
        List<Long> found = new ArrayList<>();
        long cursor = after;
        List<FanoutRecipient> page;
        do {
            page = source.nextPage(new FanoutPageRequest("ALL", cursor, 2, true, shard, shards));
            assertThat(page.size()).isLessThanOrEqualTo(2);
            for (FanoutRecipient recipient : page) {
                assertThat(recipient.userId()).as("ID の昇順で進む").isGreaterThan(cursor);
                cursor = recipient.userId();
                if (extraUsers.contains(cursor)) {
                    found.add(cursor);
                }
            }
        } while (!page.isEmpty());
        return found;
    }
}
