package com.mannschaft.app.admin.maintenance;

import com.fasterxml.jackson.core.type.TypeReference;
import com.mannschaft.app.admin.MaintenanceMode;
import com.mannschaft.app.admin.MaintenanceStatus;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.dto.CreateMaintenanceScheduleRequest;
import com.mannschaft.app.admin.entity.MaintenanceScheduleEntity;
import com.mannschaft.app.admin.service.MaintenanceScheduleService;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MvcResult;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261224-2207 試練: 予定の期間の重なり、実施中の開始、取消との同時実行、登録の監査（AC-16・17・22、裁定13）。
 */
@DisplayName("稼働モード: 予定の競合と登録の監査（AC-16・17・22）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MaintenanceScheduleConflictIT extends AbstractMaintenanceTransitionIT {

    @Autowired private MaintenanceScheduleService scheduleService;

    // ===== AC-16 期間の重なり =====

    @ParameterizedTest(name = "{0}")
    @CsvSource({"同じ期間,0,3600", "開始だけ中,3599,7200", "終了だけ中,-3600,1", "内側,600,1200", "外側,-600,4200"})
    @DisplayName("AC-16: 登録済みの予定と1秒でも重なる登録は 409 で、保存も監査もしない")
    void AC16_重なる登録は409(String name, long startOffset, long endOffset) throws Exception {
        planned(MaintenanceMode.MAINTENANCE, START, END);

        MvcResult result = create(START.plusSeconds(startOffset), START.plusSeconds(endOffset));

        assertConflict(result, name);
        assertThat(scheduleCount()).isEqualTo(1);
        assertThat(scheduledAuditActors()).isEmpty();
    }

    @Test
    @DisplayName("AC-16: 実施中の予定と重なる登録も 409")
    void AC16_実施中の予定と重なる登録は409() throws Exception {
        MaintenanceScheduleEntity active = planned(MaintenanceMode.MAINTENANCE, START, END);
        assertThat(statusOf(activate(active))).isEqualTo(200);

        assertConflict(create(START.plusMinutes(30), END.plusHours(1)), "実施中の予定との重なり");
        assertThat(scheduleCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-16（歯止め）: 終了と開始が同時刻の予定と、取り消した予定に重なる予定は登録できる")
    void AC16_接する予定と取消済みとの重なりは登録できる() throws Exception {
        planned(MaintenanceMode.MAINTENANCE, START, END);
        mode.schedule(MaintenanceMode.MAINTENANCE, MaintenanceStatus.CANCELLED, END, END.plusHours(1), "取消済み");

        assertThat(statusOf(create(START.minusHours(1), START))).as("直前に接する").isEqualTo(201);
        assertThat(statusOf(create(END, END.plusHours(1)))).as("直後に接し、取消済みと重なる").isEqualTo(201);
    }

    @Test
    @DisplayName("AC-16: 変更で他の予定と重なるなら 409 で何も変わらず、接するだけ・自分自身との重なりなら変更できる")
    void AC16_重なる変更は409() throws Exception {
        planned(MaintenanceMode.MAINTENANCE, START, END);
        MaintenanceScheduleEntity target = planned(MaintenanceMode.READ_ONLY, END.plusHours(2), END.plusHours(3));

        assertThat(statusOf(update(target, END.plusMinutes(150), END.plusHours(4)))).as("自分の元の期間と重なる変更")
                .isEqualTo(200);
        assertThat(statusOf(update(target, END, END.plusHours(1)))).as("終了と同時刻の開始").isEqualTo(200);

        assertConflict(update(target, END.minusSeconds(1), END.plusHours(1)), "1秒重なる変更");
        assertThat(startsAtInDb(target)).as("変更前のまま").isEqualTo(END);
    }

    @Test
    @DisplayName("AC-16: 重なる2件を同時に登録しても、登録できるのは1件だけ")
    void AC16_同時の登録は1件だけ() throws Exception {
        Callable<Integer> register = () -> statusOf(create(START, END));

        List<Integer> statuses = raceBehindStateLock(() -> { }, List.of(register, register));

        assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        assertThat(scheduleCount()).isEqualTo(1);
    }

    // ===== AC-17 実施中の「開始」 =====

    @Test
    @DisplayName("AC-17: 別の予定が実施中の「開始」は 409 で、どちらの予定も稼働モードも変わらない")
    void AC17_別の予定の実施中の開始は409() throws Exception {
        MaintenanceScheduleEntity active = planned(MaintenanceMode.READ_ONLY, START, END);
        MaintenanceScheduleEntity another = planned(MaintenanceMode.MAINTENANCE, END, END.plusHours(1));
        assertThat(statusOf(activate(active))).isEqualTo(200);

        assertConflict(activate(another), "別の予定の実施中の開始");

        assertState(another, "SCHEDULED", "READ_ONLY", "拒否の後");
        assertThat(mode.statusInDb(active.getId())).isEqualTo("ACTIVE");
        assertThat(originInDb()).isEqualTo(active.getId());
    }

    @ParameterizedTest(name = "即時切替 {0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-17: 即時切替中の「開始」は 409 で、通常に戻せば開始できる")
    void AC17_即時切替中の開始は409(SystemOperationMode immediate) throws Exception {
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);
        assertThat(statusOf(putMode(immediate.name()))).isEqualTo(200);

        assertConflict(activate(schedule), "即時切替中の開始");
        assertState(schedule, "SCHEDULED", immediate.name(), "拒否の後");
        assertThat(originInDb()).isNull();

        assertThat(statusOf(putMode("NORMAL"))).isEqualTo(200);
        assertThat(statusOf(activate(schedule))).as("通常に戻した後").isEqualTo(200);
    }

    // ===== 裁定13 「開始」と「取消」の同時実行 =====

    @Test
    @DisplayName("裁定13: 取消が先に確定したら、同時の「開始」は 409 で、取り消した予定のモードにならない")
    void 裁定13_取消が先なら開始は409() throws Exception {
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);

        List<Integer> statuses = raceBehindStateLock(() -> scheduleService.deleteSchedule(schedule.getId()),
                List.of(() -> statusOf(activate(schedule))));

        assertState(schedule, "CANCELLED", "NORMAL", "取消が先");
        assertThat(statuses).containsExactly(409);
    }

    @Test
    @DisplayName("裁定13: 「開始」が先に確定したら、同時の取消は 409 で、実施中の予定が取消済みにならない")
    void 裁定13_開始が先なら取消は409() throws Exception {
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);

        List<Integer> statuses = raceBehindStateLock(() -> scheduleService.activate(schedule.getId()),
                List.of(() -> statusOf(send(HttpMethod.DELETE, SCHEDULES_API + "/" + schedule.getId(), operatorToken, null))));

        assertState(schedule, "ACTIVE", "MAINTENANCE", "開始が先");
        assertThat(statuses).containsExactly(409);
    }

    // ===== AC-22 登録の監査 =====

    @Test
    @DisplayName("AC-22: 予定の登録は MAINTENANCE_SCHEDULED として登録者付きで1件残り、不正な登録では残らない")
    void AC22_予定の登録が監査に残る() throws Exception {
        assertThat(statusOf(create(END, START))).as("開始と終了が逆").isGreaterThanOrEqualTo(400);
        assertThat(statusOf(create(START, END))).isEqualTo(201);

        assertThat(scheduledAuditActors()).containsExactly(operatorId);
    }

    @Test
    @DisplayName("AC-22: 登録の監査は予定の ID・モード・開始・終了（UTC）だけを持ち、題名を残さない")
    void AC22_登録の監査の中身() throws Exception {
        MvcResult created = create(START, END);
        assertThat(statusOf(created)).isEqualTo(201);

        assertThat(scheduledAuditActors()).hasSize(1);
        String metadata = jdbc.queryForObject(
                "SELECT metadata FROM audit_logs WHERE event_type = 'MAINTENANCE_SCHEDULED' ORDER BY id DESC LIMIT 1",
                String.class);
        assertThat(objectMapper.readValue(metadata, new TypeReference<Map<String, Object>>() { }))
                .containsOnlyKeys("scheduleId", "mode", "startsAt", "endsAt")
                .containsEntry("mode", "READ_ONLY")
                .containsEntry("startsAt", START.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant().toString())
                .containsEntry("endsAt", END.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant().toString())
                .hasEntrySatisfying("scheduleId", id -> assertThat(((Number) id).longValue())
                        .isEqualTo(jdbc.queryForObject("SELECT id FROM maintenance_schedules", Long.class)));
    }

    @Test
    @DisplayName("裁定1: 期間の重なりは ADMIN_012、実施中の「開始」は ADMIN_013 で見分けられる")
    void 裁定1_理由をコードで見分けられる() throws Exception {
        MaintenanceScheduleEntity active = planned(MaintenanceMode.READ_ONLY, START, END);
        MaintenanceScheduleEntity another = planned(MaintenanceMode.MAINTENANCE, END, END.plusHours(1));
        assertThat(statusOf(activate(active))).isEqualTo(200);

        assertThat(errorCode(create(START, END))).isEqualTo("ADMIN_012");
        assertThat(errorCode(update(another, START, END))).isEqualTo("ADMIN_012");
        assertThat(errorCode(activate(another))).isEqualTo("ADMIN_013");
    }

    // ===== 検分後の裁定13 =====

    @Test
    @DisplayName("裁定2: 完了した予定とは期間が重なっても登録できる")
    void 裁定2_完了した予定との重なりは登録できる() throws Exception {
        mode.schedule(MaintenanceMode.MAINTENANCE, MaintenanceStatus.COMPLETED, START, END, "完了済み");

        assertThat(statusOf(create(START, END))).isEqualTo(201);
    }

    @Test
    @DisplayName("裁定5: 過去の期間も登録でき、次の回のバッチで開始せずに CANCELLED になる")
    void 裁定5_過去の期間も登録できる() throws Exception {
        LocalDateTime past = START.minusDays(2);
        MvcResult created = create(past, past.plusHours(1));
        assertThat(statusOf(created)).isEqualTo(201);

        runBatchAt(START);

        assertThat(mode.statusInDb(json(created).path("data").path("id").asLong())).isEqualTo("CANCELLED");
        assertThat(mode.modeInDb()).isEqualTo("NORMAL");
    }

    @Test
    @DisplayName("裁定6: 早めに開始した予定も登録した期間で重なりを判定し、早めた分の時間には登録できる")
    void 裁定6_早期開始中も登録した期間で判定する() throws Exception {
        MaintenanceScheduleEntity startedEarly = planned(MaintenanceMode.MAINTENANCE, END, END.plusHours(1));
        assertThat(statusOf(activate(startedEarly))).isEqualTo(200);

        assertThat(statusOf(create(START, END))).as("登録した期間の前").isEqualTo(201);
        assertThat(errorCode(create(END.plusMinutes(30), END.plusHours(2)))).as("登録した期間と重なる").isEqualTo("ADMIN_012");
    }

    @Test
    @DisplayName("裁定13: 登録が先に確定したら、それと重なる同時の変更は 409 で変わらない")
    void 裁定13_登録と変更の同時実行() throws Exception {
        MaintenanceScheduleEntity target = planned(MaintenanceMode.READ_ONLY, END.plusHours(2), END.plusHours(3));

        List<Integer> statuses = raceBehindStateLock(() -> scheduleService.createSchedule(
                new CreateMaintenanceScheduleRequest("先の登録", null, "MAINTENANCE", START, END), operatorId),
                List.of(() -> statusOf(update(target, START, END))));

        assertThat(statuses).containsExactly(409);
        assertThat(startsAtInDb(target)).isEqualTo(END.plusHours(2));
    }

    @Test
    @DisplayName("裁定13: 自動開始が先に確定したら、同時の変更は 409 で、実施中の予定が未開始に戻らない")
    void 裁定13_自動開始と変更の同時実行() throws Exception {
        MaintenanceScheduleEntity schedule = planned(MaintenanceMode.MAINTENANCE, START, END);

        List<Integer> statuses = raceBehindStateLock(() -> scheduleService.transitionIfDue(schedule.getId(), START),
                List.of(() -> statusOf(update(schedule, END, END.plusHours(1)))));

        assertThat(statuses).containsExactly(409);
        assertState(schedule, "ACTIVE", "MAINTENANCE", "自動開始が先");
        assertThat(startsAtInDb(schedule)).isEqualTo(START);
    }

    @Test
    @DisplayName("認可: 予定の登録・変更・取消・開始・完了は、未ログインは 401・一般利用者は 403 で何も変わらない")
    void 予定の操作の認可() throws Exception {
        MaintenanceScheduleEntity scheduled = planned(MaintenanceMode.READ_ONLY, END, END.plusHours(1));
        MaintenanceScheduleEntity active = planned(MaintenanceMode.MAINTENANCE, START, END);
        String path = SCHEDULES_API + "/";

        for (String token : new String[] {null, memberToken}) {
            int expected = token == null ? 401 : 403;
            assertThat(statusOf(post(path + scheduled.getId() + "/activate", token, null))).as("開始").isEqualTo(expected);
        }
        assertThat(statusOf(activate(active))).as("運営者は開始できる").isEqualTo(200);
        for (String token : new String[] {null, memberToken}) {
            int expected = token == null ? 401 : 403;
            assertThat(statusOf(post(SCHEDULES_API, token, body(END.plusHours(2), END.plusHours(3))))).as("登録")
                    .isEqualTo(expected);
            assertThat(statusOf(send(HttpMethod.PUT, path + scheduled.getId(), token, body(END.plusHours(2), END.plusHours(3)))))
                    .as("変更").isEqualTo(expected);
            assertThat(statusOf(send(HttpMethod.DELETE, path + scheduled.getId(), token, null))).as("取消").isEqualTo(expected);
            assertThat(statusOf(send(HttpMethod.PATCH, path + active.getId() + "/complete", token, null))).as("完了")
                    .isEqualTo(expected);
        }

        assertThat(scheduleCount()).isEqualTo(2);
        assertThat(startsAtInDb(scheduled)).isEqualTo(END);
        assertThat(mode.statusInDb(scheduled.getId())).isEqualTo("SCHEDULED");
        assertState(active, "ACTIVE", "MAINTENANCE", "拒否の後");
    }

    // ===== 補助 =====

    private String errorCode(MvcResult result) throws Exception {
        return json(result).path("error").path("code").asText();
    }

    private MvcResult create(LocalDateTime startsAt, LocalDateTime endsAt) throws Exception {
        return post(SCHEDULES_API, operatorToken, body(startsAt, endsAt));
    }

    private MvcResult update(MaintenanceScheduleEntity schedule, LocalDateTime startsAt, LocalDateTime endsAt)
            throws Exception {
        return send(HttpMethod.PUT, SCHEDULES_API + "/" + schedule.getId(), operatorToken, body(startsAt, endsAt));
    }

    private static String body(LocalDateTime startsAt, LocalDateTime endsAt) {
        return "{\"title\":\"競合の試練\",\"mode\":\"READ_ONLY\",\"startsAt\":\"" + startsAt + "\",\"endsAt\":\"" + endsAt + "\"}";
    }

    private void assertConflict(MvcResult result, String what) throws Exception {
        assertThat(statusOf(result)).as(what).isEqualTo(409);
        assertThat(json(result).path("error").path("code").asText()).as("既存のエラー形式").isNotBlank();
    }

    private int scheduleCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM maintenance_schedules", Integer.class);
    }
}
