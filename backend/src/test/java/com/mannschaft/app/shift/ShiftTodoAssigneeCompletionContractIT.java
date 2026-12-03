package com.mannschaft.app.shift;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.event.ShiftPublishedEvent;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.todo.batch.ShiftSlotTodoCompletionBatchService;
import com.mannschaft.app.todo.repository.TodoAssigneeRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import com.mannschaft.app.todo.service.ShiftSlotTodoCreateService;
import com.mannschaft.app.todo.service.ShiftSlotTodoCreateService.CreateResult;
import com.mannschaft.app.todo.service.ShiftSlotTodoCreateService.SlotAssignee;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261202-1548 AC-1〜AC-5 — シフト ToDo の担当者行（{@code todo_assignees}）と、勤務終了後の自動完了・既存データ補正の
 * 契約テスト（試練 / red 先行）。
 *
 * <h2>是正前の欠陥</h2>
 * <p>{@code ShiftSlotTodoCreateService} はシフト ToDo（PERSONAL / 本人 / {@code linked_shift_slot_id}=枠）を作るが、
 * 担当者行を作らない。そのため {@code /api/v1/todos/my}・マイカレンダーは担当者経由で引くので空になり、担当者本人の
 * 詳細取得・状態変更は {@code TodoAccessGuard#verifyPersonalAssignee} で 404（{@code TODO_010}）になる。
 * {@code TodoDueReminderBatch} は担当者が居ない ToDo の通知を作成者（公開者）へ送る。</p>
 *
 * <h2>B と公開者の結果を 404 にした根拠</h2>
 * <p>{@code PersonalTodoController} の TODO ID を受け取る EP（詳細・状態・PATCH・削除）は、入口で
 * {@code verifyPersonalAssignee} だけを呼ぶ。担当者行が無い利用者は、同じチームでも公開者（ADMIN）でも
 * 「担当外」として {@code TODO_010}（404）にまとめられる（403 は使わない＝存在を秘匿する規則）。</p>
 *
 * <h2>時刻の扱い</h2>
 * <p>枠は本番経路（Repository / Hibernate）で保存する。{@code hibernate.jdbc.time_zone=UTC} のため生の列値は 9 時間前に
 * ずれるので、現在時刻を JST 10:00 に固定し、生 SQL で比べると判定が反転する枠を選ぶ（{@code 今日 11:00〜15:00} は未終了、
 * {@code 今日 03:00〜08:00} は終了済み）。自動完了・補正のバッチは、注入した {@link Clock} で現在時刻を固定して組み立てる
 * （Bean の差し替え＝構成キーを増やさない）。勤務日は常に未来（今日+30日）にして、実時刻で動く整合バッチと干渉させない。</p>
 *
 * <h2>クラスに {@code @Transactional} を付けない理由</h2>
 * <p>作成は 1 組ごとの {@code REQUIRES_NEW}、公開は {@code @Async} + {@code AFTER_COMMIT} のため。フィクスチャは
 * {@link TransactionTemplate} / {@link JdbcTemplate} で明示コミットする。{@code @TestPropertySource} /
 * {@code @MockitoBean} / {@code @MockitoSpyBean} は使わない（CMP-261111-0508 番人）。失敗の注入は DB のトリガで行う。</p>
 *
 * <h2>本番の UNIQUE の再現</h2>
 * <p>テストのスキーマは {@code ddl-auto} 生成で、本番の {@code todo_assignees.uq_ta_todo_user}・
 * {@code todos.uq_shift_slot_user} が無い。{@code @BeforeEach} で足し、{@code @AfterEach} で外す。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-1548: シフトToDoの担当者行・マイTODO・自動完了・既存データ補正（実DB）")
class ShiftTodoAssigneeCompletionContractIT extends AbstractMySqlIntegrationTest {

    private static final ZoneId JST = ZoneId.of("Asia/Tokyo");
    /** 勤務日。実行日に依らず常に未来（実時刻の整合バッチ・作成時の終了判定に掛からない）。 */
    private static final LocalDate DAY = LocalDate.now(JST).plusDays(30);
    /** 自動完了・補正のバッチで固定する現在時刻（JST）。 */
    private static final LocalDateTime NOW = DAY.atTime(10, 0);
    private static final String FAIL_TRIGGER = "trg_cmp_261202_1548_fail";
    private static final String UQ_TA_TODO_USER = "uq_ta_todo_user";
    private static final String UQ_SHIFT_SLOT_USER = "uq_shift_slot_user";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private ApplicationEventPublisher eventPublisher;
    @Autowired
    private ShiftScheduleRepository scheduleRepository;
    @Autowired
    private ShiftSlotRepository slotRepository;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private ShiftSlotTodoCreateService todoCreateService;
    @Autowired
    private TodoRepository todoRepository;
    @Autowired
    private TodoAssigneeRepository todoAssigneeRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @PersistenceContext
    private EntityManager em;

    private Long teamId;
    private Long adminId;
    private Long publisherId;
    private Long aId;
    private Long bId;
    private Long cId;
    private final List<String[]> addedUniqueKeys = new ArrayList<>();

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");
        String nonce = String.valueOf(System.nanoTime());
        transactionTemplate.executeWithoutResult(tx -> {
            teamId = insertTeam("1548 チーム " + nonce);
            adminId = insertUser("1548-admin-" + nonce + "@example.com");
            publisherId = insertUser("1548-pub-" + nonce + "@example.com");
            aId = insertUser("1548-a-" + nonce + "@example.com");
            bId = insertUser("1548-b-" + nonce + "@example.com");
            cId = insertUser("1548-c-" + nonce + "@example.com");
            // A・B・C は同じチームのメンバー、公開者はチームの ADMIN 相当（担当者行が無ければ ToDo には触れない）
            for (Long u : List.of(aId, bId, cId, adminId, publisherId)) {
                MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            }
            em.flush();
        });
        dropFailTrigger();
        addUniqueKeyIfAbsent("todo_assignees", UQ_TA_TODO_USER, "todo_id, user_id");
        addUniqueKeyIfAbsent("todos", UQ_SHIFT_SLOT_USER, "linked_shift_slot_id, scope_id");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        dropFailTrigger();
        for (String[] key : addedUniqueKeys) {
            jdbcTemplate.execute("ALTER TABLE " + key[0] + " DROP INDEX " + key[1]);
        }
        addedUniqueKeys.clear();
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1: 作成の各経路で、本人の担当者行を ToDo と同じ TX で作る
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1 公開（イベント経路）: 各シフト ToDo に本人の担当者行が 1 行でき、assigned_by は公開した操作者")
    void AC_1_公開経路で本人の担当者行ができる() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, adminId);
        Long x = newSlotOn(scheduleId, DAY, 9, 12, false, List.of(aId, bId));
        Long y = newSlotOn(scheduleId, DAY, 13, 17, false, List.of(aId));

        transactionTemplate.executeWithoutResult(tx -> eventPublisher.publishEvent(
                new ShiftPublishedEvent(scheduleId, teamId, publisherId, LocalDateTime.now())));

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(pairs(scheduleId)).containsExactlyInAnyOrder(pair(x, aId), pair(x, bId), pair(y, aId)));
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> {
            for (Map<String, Object> todo : shiftTodoRows(scheduleId)) {
                assertThat(assigneeRows(id(todo)))
                        .as("ToDo %s に本人の担当者行が 1 行だけある（assigned_by は公開した操作者）", id(todo))
                        .containsExactly(List.of(scopeId(todo), publisherId));
            }
        });
    }

    @Test
    @DisplayName("AC-1 整合バッチ経路: 作り漏れから作った ToDo にも本人の担当者行ができ、assigned_by はシフト表の公開者（無ければ作成者）")
    void AC_1_整合バッチ経路の担当者行_公開者_無ければ作成者() {
        Long withPublisher = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, publisherId);
        Long p = newSlotOn(withPublisher, DAY, 9, 12, false, List.of(aId, bId));
        Long withoutPublisher = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, null);
        Long q = newSlotOn(withoutPublisher, DAY, 9, 12, false, List.of(cId));

        // 1 回の上限があり、共有 DB の他テストの残骸を先に処理することがあるので繰り返す（冪等）
        runUntil(() -> todoCreateService.createMissingForPublishedSchedules(500),
                () -> pairs(withPublisher).size() == 2 && pairs(withoutPublisher).size() == 1);

        for (Map<String, Object> todo : shiftTodoRows(withPublisher)) {
            assertThat(assigneeRows(id(todo))).as("assigned_by はシフト表の公開者")
                    .containsExactly(List.of(scopeId(todo), publisherId));
        }
        for (Map<String, Object> todo : shiftTodoRows(withoutPublisher)) {
            assertThat(assigneeRows(id(todo))).as("公開者が無ければシフト表の作成者")
                    .containsExactly(List.of(cId, adminId));
        }
        assertThat(pairs(withPublisher)).containsExactlyInAnyOrder(pair(p, aId), pair(p, bId));
        assertThat(pairs(withoutPublisher)).containsExactly(pair(q, cId));
    }

    @Test
    @DisplayName("AC-1 同じ TX: 1 組の担当者行の INSERT が失敗すると、その組の ToDo も作られない（failed=1）。他の組は ToDo と担当者行が揃う")
    void AC_1_担当者行の失敗はその組だけをロールバックし他へ波及しない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, adminId);
        Long x = newSlotOn(scheduleId, DAY, 9, 12, false, List.of(aId, bId));
        Long y = newSlotOn(scheduleId, DAY, 13, 17, false, List.of(aId));
        createAssigneeFailTriggerForUser(bId);

        CreateResult result = todoCreateService.createMissingPersonalTodos(List.of(
                assignee(x, aId, 9, 12), assignee(x, bId, 9, 12), assignee(y, aId, 13, 17)), adminId);

        assertThat(result).as("担当者行の失敗は ToDo ごとロールバックし、件数で返す").isEqualTo(new CreateResult(2, 0, 1));
        assertThat(pairs(scheduleId)).as("担当者行が作れなかった組は ToDo も残らない（同じ TX）")
                .containsExactlyInAnyOrder(pair(x, aId), pair(y, aId));
        for (Map<String, Object> todo : shiftTodoRows(scheduleId)) {
            assertThat(assigneeRows(id(todo))).containsExactly(List.of(aId, adminId));
        }

        dropFailTrigger();
        assertThat(todoCreateService.createMissingPersonalTodos(List.of(assignee(x, bId, 9, 12)), adminId))
                .as("原因が除かれれば、その組だけ作られる").isEqualTo(new CreateResult(1, 0, 0));
        Long xb = shiftTodoId(x, bId);
        assertThat(assigneeRows(xb)).containsExactly(List.of(bId, adminId));
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-2: マイ TODO・本人の操作・他人（同じチームの別担当者・公開者）の 404
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-2 A の /api/v1/todos/my には A のシフト ToDo だけが出る（B の分は出ない）")
    void AC_2_マイTODOには本人の分だけが出る() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, adminId);
        Long x = newSlotOn(scheduleId, DAY, 9, 12, false, List.of(aId, bId));
        Long y = newSlotOn(scheduleId, DAY, 13, 17, false, List.of(aId));
        createViaService(scheduleId, List.of(assignee(x, aId, 9, 12), assignee(x, bId, 9, 12), assignee(y, aId, 13, 17)));
        Long xa = shiftTodoId(x, aId);
        Long ya = shiftTodoId(y, aId);
        Long xb = shiftTodoId(x, bId);

        setAuth(aId);
        mockMvc.perform(get("/api/v1/todos/my"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id", hasItem(xa.intValue())))
                .andExpect(jsonPath("$.data[*].id", hasItem(ya.intValue())))
                .andExpect(jsonPath("$.data[*].id", not(hasItem(xb.intValue()))));

        setAuth(bId);
        mockMvc.perform(get("/api/v1/todos/my"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id", hasItem(xb.intValue())))
                .andExpect(jsonPath("$.data[*].id", not(hasItem(xa.intValue()))))
                .andExpect(jsonPath("$.data[*].id", not(hasItem(ya.intValue()))));

        setAuth(adminId);
        mockMvc.perform(get("/api/v1/todos/my"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id", not(hasItem(xa.intValue()))))
                .andExpect(jsonPath("$.data[*].id", not(hasItem(xb.intValue()))));
    }

    @Test
    @DisplayName("AC-2 A は自分のシフト ToDo の詳細取得（200）と状態変更（200・DB に反映）ができる")
    void AC_2_本人は詳細取得と状態変更ができる() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, adminId);
        Long x = newSlotOn(scheduleId, DAY, 9, 12, false, List.of(aId));
        createViaService(scheduleId, List.of(assignee(x, aId, 9, 12)));
        Long xa = shiftTodoId(x, aId);

        setAuth(aId);
        mockMvc.perform(get("/api/v1/todos/{id}", xa))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(xa.intValue()));
        mockMvc.perform(patch("/api/v1/todos/{id}/status", xa)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"IN_PROGRESS\"}"))
                .andExpect(status().isOk());
        assertThat(todoStatus(xa)).isEqualTo("IN_PROGRESS");
        mockMvc.perform(patch("/api/v1/todos/{id}/status", xa)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"COMPLETED\"}"))
                .andExpect(status().isOk());
        assertThat(todoStatus(xa)).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("AC-2 同じチームの別担当者 B と公開者は、A のシフト ToDo の詳細取得・状態変更・更新・削除が 404（TODO_010）で、DB も変わらない")
    void AC_2_別担当者と公開者は404() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, adminId);
        Long x = newSlotOn(scheduleId, DAY, 9, 12, false, List.of(aId, bId));
        createViaService(scheduleId, List.of(assignee(x, aId, 9, 12), assignee(x, bId, 9, 12)));
        Long xa = shiftTodoId(x, aId);

        for (Long other : List.of(bId, adminId)) {
            setAuth(other);
            mockMvc.perform(get("/api/v1/todos/{id}", xa))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("TODO_010"));
            mockMvc.perform(patch("/api/v1/todos/{id}/status", xa)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"COMPLETED\"}"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("TODO_010"));
            mockMvc.perform(patch("/api/v1/todos/{id}", xa)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"dueDate\":\"2030-01-01\"}"))
                    .andExpect(status().isNotFound());
            mockMvc.perform(delete("/api/v1/todos/{id}", xa))
                    .andExpect(status().isNotFound());
        }
        assertThat(todoStatus(xa)).isEqualTo("OPEN");
        assertThat(jdbcTemplate.queryForObject("SELECT due_date FROM todos WHERE id = ?", LocalDate.class, xa))
                .isEqualTo(DAY);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM todos WHERE id = ? AND deleted_at IS NULL", Integer.class, xa)).isEqualTo(1);

        // 対照: 本人なら同じ EP が通る（上の 404 が「全員 404」の偽の緑でないこと）
        setAuth(aId);
        mockMvc.perform(get("/api/v1/todos/{id}", xa)).andExpect(status().isOk());
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-3: 勤務の終了時刻を過ぎたら自動で完了（マスター裁定 R1）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-3 終了済みの OPEN / IN_PROGRESS は COMPLETED、終了前は OPEN のまま（JST の壁時計で判定・9 時間ずれない）")
    void AC_3_終了済みは完了_終了前はOPEN() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, adminId);
        Long live = newSlotOn(scheduleId, DAY, 11, 15, false, List.of(aId));        // 終了 15:00 > 10:00
        Long ended = newSlotOn(scheduleId, DAY, 3, 8, false, List.of(aId));         // 終了 08:00 <= 10:00
        Long endedNow = newSlotOn(scheduleId, DAY, 6, 10, false, List.of(bId));     // 終了 10:00 ちょうど（hasEnded と同じ境界）
        Long endedInProgress = newSlotOn(scheduleId, DAY, 3, 8, false, List.of(bId));
        Long tLive = insertShiftTodo(live, aId, DAY, "OPEN");
        Long tEnded = insertShiftTodo(ended, aId, DAY, "OPEN");
        Long tEndedNow = insertShiftTodo(endedNow, bId, DAY, "OPEN");
        Long tEndedInProgress = insertShiftTodo(endedInProgress, bId, DAY, "IN_PROGRESS");

        ShiftSlotTodoCompletionBatchService batch = completionBatch(NOW);
        runUntil(() -> batch.completeEndedShiftTodos(500),
                () -> "COMPLETED".equals(todoStatus(tEnded)) && "COMPLETED".equals(todoStatus(tEndedInProgress)));

        assertThat(todoStatus(tEnded)).isEqualTo("COMPLETED");
        assertThat(todoStatus(tEndedInProgress)).isEqualTo("COMPLETED");
        assertThat(todoStatus(tEndedNow)).as("終了時刻ちょうどは終了済み").isEqualTo("COMPLETED");
        assertThat(todoStatus(tLive)).as("終了前は OPEN のまま（生 SQL だと終了 06:00 に見えて誤って完了する）")
                .isEqualTo("OPEN");
        assertThat(completedAt(tEnded)).as("完了日時が入る").isNotNull();

        // 終了時刻を過ぎたら、次の実行で完了する
        ShiftSlotTodoCompletionBatchService later = completionBatch(DAY.atTime(15, 0));
        runUntil(() -> later.completeEndedShiftTodos(500), () -> "COMPLETED".equals(todoStatus(tLive)));
        assertThat(todoStatus(tLive)).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("AC-3 日跨ぎ（ends_next_day）の枠は、翌日の終了時刻まで完了しない")
    void AC_3_日跨ぎ枠は翌日の終了時刻まで完了しない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, adminId);
        LocalDate prev = DAY.minusDays(1);
        Long overnightLive = newSlotOn(scheduleId, prev, 22, 11, true, List.of(aId));   // 終了 DAY 11:00 > 10:00
        Long overnightEnded = newSlotOn(scheduleId, prev, 22, 7, true, List.of(bId));   // 終了 DAY 07:00 <= 10:00
        Long tLive = insertShiftTodo(overnightLive, aId, prev, "OPEN");
        Long tEnded = insertShiftTodo(overnightEnded, bId, prev, "OPEN");

        ShiftSlotTodoCompletionBatchService batch = completionBatch(NOW);
        runUntil(() -> batch.completeEndedShiftTodos(500), () -> "COMPLETED".equals(todoStatus(tEnded)));

        assertThat(todoStatus(tEnded)).isEqualTo("COMPLETED");
        assertThat(todoStatus(tLive)).as("勤務日の 11:00 でなく翌日の 11:00 で判定する").isEqualTo("OPEN");

        ShiftSlotTodoCompletionBatchService after = completionBatch(DAY.atTime(11, 0));
        runUntil(() -> after.completeEndedShiftTodos(500), () -> "COMPLETED".equals(todoStatus(tLive)));
        assertThat(todoStatus(tLive)).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("AC-3 CANCELLED・論理削除済み・本人が既に完了したものは変えない（完了日時・完了者も不変）")
    void AC_3_取消済み_削除済み_完了済みは変えない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, adminId);
        Long s1 = newSlotOn(scheduleId, DAY, 3, 8, false, List.of(aId, bId, cId));
        Long s2 = newSlotOn(scheduleId, DAY, 3, 8, false, List.of(aId));
        Long cancelled = insertShiftTodo(s1, aId, DAY, "CANCELLED");
        Long deleted = insertShiftTodo(s1, bId, DAY, "OPEN");
        jdbcTemplate.update("UPDATE todos SET deleted_at = NOW() WHERE id = ?", deleted);
        Long doneByMe = insertShiftTodo(s1, cId, DAY, "COMPLETED");
        jdbcTemplate.update("UPDATE todos SET completed_at = '2020-01-02 03:04:05', completed_by = ? WHERE id = ?",
                cId, doneByMe);
        Long sentinel = insertShiftTodo(s2, aId, DAY, "OPEN");   // 処理が走り切ったことの目印

        ShiftSlotTodoCompletionBatchService batch = completionBatch(NOW);
        runUntil(() -> batch.completeEndedShiftTodos(500), () -> "COMPLETED".equals(todoStatus(sentinel)));

        assertThat(todoStatus(cancelled)).isEqualTo("CANCELLED");
        assertThat(todoStatus(deleted)).as("論理削除済みは触らない").isEqualTo("OPEN");
        assertThat(todoStatus(doneByMe)).isEqualTo("COMPLETED");
        assertThat(completedAt(doneByMe)).isEqualTo(LocalDateTime.of(2020, 1, 2, 3, 4, 5));
        assertThat(jdbcTemplate.queryForObject("SELECT completed_by FROM todos WHERE id = ?", Long.class, doneByMe))
                .as("本人の完了を上書きしない").isEqualTo(cId);
    }

    @Test
    @DisplayName("AC-3 自動完了の結果、TodoDueReminderBatch の期限超過の対象（findOverdueForReminder）から外れる")
    void AC_3_自動完了で期限超過通知の対象から外れる() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, adminId);
        Long ended = newSlotOn(scheduleId, DAY, 3, 8, false, List.of(aId));
        Long tEnded = insertShiftTodo(ended, aId, DAY, "OPEN");
        LocalDate nextDay = DAY.plusDays(1);
        assertThat(overdueIds(nextDay)).as("前提: 未完了のままなら翌朝の期限超過通知の対象").contains(tEnded);

        ShiftSlotTodoCompletionBatchService batch = completionBatch(NOW);
        runUntil(() -> batch.completeEndedShiftTodos(500), () -> "COMPLETED".equals(todoStatus(tEnded)));

        assertThat(overdueIds(nextDay)).as("自動完了したので期限超過通知（TODO_OVERDUE）の対象にならない")
                .doesNotContain(tEnded);
        List<Long> dueTomorrow = transactionTemplate.execute(tx -> todoRepository.findDueTomorrowForReminder(DAY)
                .stream().map(t -> t.getId()).toList());
        assertThat(dueTomorrow).doesNotContain(tEnded);
    }

    @Test
    @DisplayName("AC-3 定期実行の入口: 15 分程度の @Scheduled・@SchedulerLock・@BatchEndpoint（単発実行可）が付いている")
    void AC_3_定期実行の入口の宣言() throws Exception {
        Method run = ShiftSlotTodoCompletionBatchService.class.getMethod("run");
        Scheduled scheduled = run.getAnnotation(Scheduled.class);
        assertThat(scheduled).as("@Scheduled").isNotNull();
        long interval = Math.max(scheduled.fixedDelay(), scheduled.fixedRate());
        if (interval <= 0 && !scheduled.fixedDelayString().isBlank()) {
            interval = Duration.parse(scheduled.fixedDelayString()).toMillis();
        }
        if (scheduled.cron().isBlank()) {
            assertThat(interval).as("間隔は 15 分程度（10〜20 分）")
                    .isBetween(Duration.ofMinutes(10).toMillis(), Duration.ofMinutes(20).toMillis());
        }
        SchedulerLock lock = run.getAnnotation(SchedulerLock.class);
        assertThat(lock).as("@SchedulerLock").isNotNull();
        assertThat(lock.name()).isNotBlank();
        assertThat(run.getAnnotation(BatchEndpoint.class)).as("@BatchEndpoint（単発実行）").isNotNull();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-4: 既存データの補正（担当者行の無いシフト ToDo）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-4 補正: 終了済みの OPEN / IN_PROGRESS は完了にし、担当者行（本人・assigned_by=作成者）を補う。未終了は OPEN のまま担当者行だけ補う。冪等")
    void AC_4_補正は終了済みを完了にし担当者行を補う_冪等() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, publisherId);
        LocalDate prev = DAY.minusDays(1);
        Long endedSlot = newSlotOn(scheduleId, DAY, 3, 8, false, List.of(aId, bId, cId));
        Long liveSlot = newSlotOn(scheduleId, DAY, 11, 15, false, List.of(aId, bId));
        Long overnightEnded = newSlotOn(scheduleId, prev, 22, 7, true, List.of(aId));
        Long overnightLive = newSlotOn(scheduleId, prev, 22, 11, true, List.of(bId));
        Long endedOpen = insertShiftTodo(endedSlot, aId, DAY, "OPEN");
        Long endedInProgress = insertShiftTodo(endedSlot, bId, DAY, "IN_PROGRESS");
        Long cancelled = insertShiftTodo(endedSlot, cId, DAY, "CANCELLED");
        Long liveOpen = insertShiftTodo(liveSlot, aId, DAY, "OPEN");
        Long alreadyAssigned = insertShiftTodo(liveSlot, bId, DAY, "OPEN");
        insertAssignee(alreadyAssigned, bId, adminId);
        Long overnightEndedTodo = insertShiftTodo(overnightEnded, aId, prev, "OPEN");
        Long overnightLiveTodo = insertShiftTodo(overnightLive, bId, prev, "OPEN");
        Long nonShift = insertNonShiftPersonalTodo(aId, prev);
        assertThat(overdueIds(DAY)).as("前提: 補正前は前日期限の終了済み枠が期限超過の対象").contains(overnightEndedTodo);

        ShiftSlotTodoCompletionBatchService batch = completionBatch(NOW);
        runUntil(() -> batch.repairShiftTodosWithoutAssignee(500),
                () -> !assigneeRows(liveOpen).isEmpty() && !assigneeRows(overnightLiveTodo).isEmpty()
                        && !assigneeRows(endedOpen).isEmpty());

        // 終了済みは完了
        assertThat(todoStatus(endedOpen)).isEqualTo("COMPLETED");
        assertThat(todoStatus(endedInProgress)).isEqualTo("COMPLETED");
        assertThat(todoStatus(overnightEndedTodo)).isEqualTo("COMPLETED");
        // 未終了（生 SQL だと終了済みに見える 11:00〜15:00、翌日 11:00 終了の日跨ぎ）は OPEN のまま
        assertThat(todoStatus(liveOpen)).isEqualTo("OPEN");
        assertThat(todoStatus(overnightLiveTodo)).isEqualTo("OPEN");
        assertThat(todoStatus(cancelled)).as("取消済みは変えない").isEqualTo("CANCELLED");
        // 担当者行は本人・assigned_by は ToDo の作成者（＝作成時の公開者）
        assertThat(assigneeRows(endedOpen)).containsExactly(List.of(aId, publisherId));
        assertThat(assigneeRows(endedInProgress)).containsExactly(List.of(bId, publisherId));
        assertThat(assigneeRows(liveOpen)).containsExactly(List.of(aId, publisherId));
        assertThat(assigneeRows(overnightEndedTodo)).containsExactly(List.of(aId, publisherId));
        assertThat(assigneeRows(overnightLiveTodo)).containsExactly(List.of(bId, publisherId));
        assertThat(assigneeRows(alreadyAssigned)).as("既にある担当者行は増やさず変えない")
                .containsExactly(List.of(bId, adminId));
        // シフト以外の個人 ToDo は対象外
        assertThat(assigneeRows(nonShift)).as("シフト ToDo 以外には補わない").isEmpty();
        assertThat(todoStatus(nonShift)).isEqualTo("OPEN");
        // 補正直後に期限超過通知が一斉に出ない（終了済みは完了済み）
        assertThat(overdueIds(DAY)).doesNotContain(endedOpen, endedInProgress, overnightEndedTodo);

        // 冪等: もう一度流しても状態・担当者行は変わらない
        List<Long> ours = List.of(endedOpen, endedInProgress, cancelled, liveOpen, alreadyAssigned,
                overnightEndedTodo, overnightLiveTodo, nonShift);
        List<String> before = snapshot(ours);
        batch.repairShiftTodosWithoutAssignee(500);
        batch.repairShiftTodosWithoutAssignee(500);
        assertThat(snapshot(ours)).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-4 補正の順序: 担当者行を補えなかった ToDo も、終了済みなら完了にはなっている（完了が先）。他の ToDo へ波及せず、原因が除かれれば次回補う")
    void AC_4_補正は完了が先_担当者行の失敗は波及しない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, adminId);
        Long endedSlot = newSlotOn(scheduleId, DAY, 3, 8, false, List.of(aId, bId));
        Long liveSlot = newSlotOn(scheduleId, DAY, 11, 15, false, List.of(aId));
        Long endedA = insertShiftTodo(endedSlot, aId, DAY, "OPEN");
        Long endedB = insertShiftTodo(endedSlot, bId, DAY, "OPEN");
        Long liveA = insertShiftTodo(liveSlot, aId, DAY, "OPEN");
        createAssigneeFailTriggerForTodo(endedA);

        ShiftSlotTodoCompletionBatchService batch = completionBatch(NOW);
        runUntil(() -> batch.repairShiftTodosWithoutAssignee(500),
                () -> !assigneeRows(liveA).isEmpty() && !assigneeRows(endedB).isEmpty());

        assertThat(todoStatus(endedA)).as("担当者行は補えなくても、終了済みなので完了にはなっている").isEqualTo("COMPLETED");
        assertThat(assigneeRows(endedA)).isEmpty();
        assertThat(todoStatus(endedB)).isEqualTo("COMPLETED");
        assertThat(assigneeRows(endedB)).containsExactly(List.of(bId, adminId));
        assertThat(todoStatus(liveA)).isEqualTo("OPEN");
        assertThat(assigneeRows(liveA)).containsExactly(List.of(aId, adminId));
        LocalDateTime completedAtBefore = completedAt(endedA);

        dropFailTrigger();
        runUntil(() -> batch.repairShiftTodosWithoutAssignee(500), () -> !assigneeRows(endedA).isEmpty());
        assertThat(assigneeRows(endedA)).containsExactly(List.of(aId, adminId));
        assertThat(todoStatus(endedA)).isEqualTo("COMPLETED");
        assertThat(completedAt(endedA)).as("完了日時は再補正で変えない").isEqualTo(completedAtBefore);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-5: マイカレンダー（GET /api/v1/todos/my/calendar）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-5 マイカレンダーには OPEN / IN_PROGRESS のシフト ToDo だけが出て、linkedScheduleId は NULL")
    void AC_5_マイカレンダーには未完了のシフトToDoだけが出る() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, adminId, adminId);
        Long w = newSlotOn(scheduleId, DAY, 9, 10, false, List.of(aId, bId));
        Long x = newSlotOn(scheduleId, DAY, 11, 12, false, List.of(aId));
        Long y = newSlotOn(scheduleId, DAY, 13, 14, false, List.of(aId));
        Long z = newSlotOn(scheduleId, DAY, 15, 16, false, List.of(aId));
        createViaService(scheduleId, List.of(assignee(w, aId, 9, 10), assignee(w, bId, 9, 10),
                assignee(x, aId, 11, 12), assignee(y, aId, 13, 14), assignee(z, aId, 15, 16)));
        Long open = shiftTodoId(w, aId);
        Long others = shiftTodoId(w, bId);
        Long inProgress = shiftTodoId(x, aId);
        Long completed = shiftTodoId(y, aId);
        Long cancelled = shiftTodoId(z, aId);
        jdbcTemplate.update("UPDATE todos SET status = 'IN_PROGRESS' WHERE id = ?", inProgress);
        jdbcTemplate.update("UPDATE todos SET status = 'COMPLETED', completed_at = NOW() WHERE id = ?", completed);
        jdbcTemplate.update("UPDATE todos SET status = 'CANCELLED' WHERE id = ?", cancelled);

        setAuth(aId);
        mockMvc.perform(get("/api/v1/todos/my/calendar")
                        .param("from", DAY.minusDays(1).toString())
                        .param("to", DAY.plusDays(1).toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id", hasItem(open.intValue())))
                .andExpect(jsonPath("$.data[*].id", hasItem(inProgress.intValue())))
                .andExpect(jsonPath("$.data[*].id", not(hasItem(completed.intValue()))))
                .andExpect(jsonPath("$.data[*].id", not(hasItem(cancelled.intValue()))))
                .andExpect(jsonPath("$.data[*].id", not(hasItem(others.intValue()))))
                .andExpect(jsonPath("$.data[?(@.id == " + open + ")].linkedScheduleId").value(contains(nullValue())))
                .andExpect(jsonPath("$.data[?(@.id == " + inProgress + ")].linkedScheduleId")
                        .value(contains(nullValue())))
                .andExpect(jsonPath("$.data[?(@.id == " + open + ")].scopeType").value(contains("PERSONAL")));
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 現在時刻（JST）を固定した自動完了・補正バッチ。Bean の差し替え（構成キー）を増やさず、同じ依存で組み立てる。 */
    private ShiftSlotTodoCompletionBatchService completionBatch(LocalDateTime nowJst) {
        return new ShiftSlotTodoCompletionBatchService(todoRepository, todoAssigneeRepository, transactionManager,
                Clock.fixed(nowJst.atZone(JST).toInstant(), ZoneOffset.UTC));
    }

    /** 1 回の上限があり、共有 DB の他テストの残骸を先に処理することがある。条件を満たすまで繰り返す（冪等）。 */
    private void runUntil(Runnable step, BooleanSupplier done) {
        for (int i = 0; i < 8 && !done.getAsBoolean(); i++) {
            step.run();
        }
        assertThat(done.getAsBoolean()).as("繰り返しても期待の状態にならない").isTrue();
    }

    private void createViaService(Long scheduleId, List<SlotAssignee> assignees) {
        CreateResult result = todoCreateService.createMissingPersonalTodos(assignees, adminId);
        assertThat(result.failed()).isZero();
        assertThat(pairs(scheduleId)).hasSize(assignees.size());
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long newSchedule(ShiftScheduleStatus status, Long createdBy, Long publishedBy) {
        return transactionTemplate.execute(tx -> scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId).title("1548 シフト " + System.nanoTime())
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(DAY.minusDays(1)).endDate(DAY.plusDays(6))
                .status(status)
                .publishedAt(status == ShiftScheduleStatus.DRAFT ? null : LocalDateTime.of(2026, 5, 20, 10, 0))
                .publishedBy(publishedBy)
                .createdBy(createdBy).build()).getId());
    }

    private Long newSlotOn(Long scheduleId, LocalDate date, int startHour, int endHour, boolean endsNextDay,
                           List<Long> assigned) {
        return transactionTemplate.execute(tx -> slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(scheduleId).slotDate(date)
                .startTime(LocalTime.of(startHour, 0)).endTime(LocalTime.of(endHour, 0))
                .endsNextDay(endsNextDay)
                .requiredCount(5)
                .assignedUserIds(assigned.isEmpty() ? null : ShiftAssignedUserIds.serialize(assigned))
                .build()).getId());
    }

    private SlotAssignee assignee(Long slotId, Long userId, int startHour, int endHour) {
        return new SlotAssignee(slotId, userId, DAY, LocalTime.of(startHour, 0), LocalTime.of(endHour, 0), false);
    }

    private static String pair(Long slotId, Long userId) {
        return slotId + "/" + userId;
    }

    private Set<String> pairs(Long scheduleId) {
        Set<String> result = new TreeSet<>();
        for (Map<String, Object> row : shiftTodoRows(scheduleId)) {
            result.add(pair(((Number) row.get("linked_shift_slot_id")).longValue(), scopeId(row)));
        }
        return result;
    }

    private List<Map<String, Object>> shiftTodoRows(Long scheduleId) {
        return jdbcTemplate.queryForList(
                "SELECT t.id, t.scope_id, t.linked_shift_slot_id, t.status, t.created_by "
                        + "FROM todos t JOIN shift_slots s ON s.id = t.linked_shift_slot_id "
                        + "WHERE s.schedule_id = ? AND t.deleted_at IS NULL ORDER BY t.id", scheduleId);
    }

    private static Long id(Map<String, Object> row) {
        return ((Number) row.get("id")).longValue();
    }

    private static Long scopeId(Map<String, Object> row) {
        return ((Number) row.get("scope_id")).longValue();
    }

    private Long shiftTodoId(Long slotId, Long userId) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM todos WHERE linked_shift_slot_id = ? AND scope_id = ? AND scope_type = 'PERSONAL'",
                Long.class, slotId, userId);
    }

    /** 担当者行の [user_id, assigned_by] の一覧（id 順）。 */
    private List<List<Long>> assigneeRows(Long todoId) {
        return jdbcTemplate.query(
                "SELECT user_id, assigned_by FROM todo_assignees WHERE todo_id = ? ORDER BY id",
                (rs, i) -> Arrays.asList(rs.getLong("user_id"),
                        rs.getObject("assigned_by") == null ? null : rs.getLong("assigned_by")),
                todoId);
    }

    private String todoStatus(Long id) {
        return jdbcTemplate.queryForObject("SELECT status FROM todos WHERE id = ?", String.class, id);
    }

    private LocalDateTime completedAt(Long id) {
        return jdbcTemplate.queryForObject("SELECT completed_at FROM todos WHERE id = ?", LocalDateTime.class, id);
    }

    private List<Long> overdueIds(LocalDate today) {
        return transactionTemplate.execute(tx -> todoRepository.findOverdueForReminder(today).stream()
                .map(t -> t.getId()).toList());
    }

    /** ToDo の状態と担当者行の写し（冪等性の比較用）。 */
    private List<String> snapshot(List<Long> todoIds) {
        List<String> result = new ArrayList<>();
        for (Long id : todoIds) {
            result.add(id + ":" + todoStatus(id) + ":" + completedAt(id) + ":" + jdbcTemplate.queryForList(
                    "SELECT id, user_id, assigned_by FROM todo_assignees WHERE todo_id = ? ORDER BY id", id));
        }
        return result;
    }

    private Long insertShiftTodo(Long slotId, Long userId, LocalDate dueDate, String status) {
        Long createdBy = jdbcTemplate.queryForObject(
                "SELECT COALESCE(s.published_by, s.created_by) FROM shift_slots sl "
                        + "JOIN shift_schedules s ON s.id = sl.schedule_id WHERE sl.id = ?", Long.class, slotId);
        jdbcTemplate.update(
                "INSERT INTO todos (scope_type, scope_id, milestone_locked, position, depth, "
                        + "title, status, priority, due_date, linked_schedule_id, linked_shift_slot_id, "
                        + "progress_rate, progress_manual, completed_at, created_by, sort_order, created_at, updated_at) "
                        + "VALUES ('PERSONAL', ?, 0, 0, 0, '1548 シフト勤務', ?, 'MEDIUM', ?, "
                        + "NULL, ?, 0, 0, ?, ?, 0, NOW(), NOW())",
                userId, status, dueDate, slotId,
                "COMPLETED".equals(status) ? LocalDateTime.of(2020, 1, 1, 0, 0) : null, createdBy);
        return shiftTodoId(slotId, userId);
    }

    private Long insertNonShiftPersonalTodo(Long userId, LocalDate dueDate) {
        String title = "1548 シフト以外 " + System.nanoTime();
        jdbcTemplate.update(
                "INSERT INTO todos (scope_type, scope_id, milestone_locked, position, depth, "
                        + "title, status, priority, due_date, linked_schedule_id, linked_shift_slot_id, "
                        + "progress_rate, progress_manual, created_by, sort_order, created_at, updated_at) "
                        + "VALUES ('PERSONAL', ?, 0, 0, 0, ?, 'OPEN', 'MEDIUM', ?, NULL, NULL, 0, 0, ?, 0, NOW(), NOW())",
                userId, title, dueDate, userId);
        return jdbcTemplate.queryForObject("SELECT id FROM todos WHERE title = ?", Long.class, title);
    }

    private void insertAssignee(Long todoId, Long userId, Long assignedBy) {
        jdbcTemplate.update("INSERT INTO todo_assignees (todo_id, user_id, assigned_by, created_at) "
                + "VALUES (?, ?, ?, NOW())", todoId, userId, assignedBy);
    }

    /** 指定ユーザーの担当者行の INSERT を実際に失敗させる（モックでなく DB で再現する）。 */
    private void createAssigneeFailTriggerForUser(Long userId) {
        createAssigneeFailTrigger("NEW.user_id = " + userId);
    }

    /** 指定 ToDo の担当者行の INSERT を実際に失敗させる。 */
    private void createAssigneeFailTriggerForTodo(Long todoId) {
        createAssigneeFailTrigger("NEW.todo_id = " + todoId);
    }

    private void createAssigneeFailTrigger(String condition) {
        dropFailTrigger();
        jdbcTemplate.execute("CREATE TRIGGER " + FAIL_TRIGGER + " BEFORE INSERT ON todo_assignees FOR EACH ROW "
                + "IF " + condition + " THEN "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'CMP-261202-1548 injected failure'; END IF");
    }

    private void dropFailTrigger() {
        jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + FAIL_TRIGGER);
    }

    /** 本番の UNIQUE をテストのスキーマに足す。既に在れば足さず後で外さない。重複データがあれば足さずに続ける。 */
    private void addUniqueKeyIfAbsent(String table, String name, String columns) {
        Integer exists = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() "
                        + "AND table_name = ? AND index_name = ?", Integer.class, table, name);
        if (exists != null && exists > 0) {
            return;
        }
        Integer duplicated = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM (SELECT 1 FROM " + table + " WHERE " + columns.replace(",", " IS NOT NULL AND")
                        + " IS NOT NULL GROUP BY " + columns + " HAVING COUNT(*) > 1) d", Integer.class);
        if (duplicated != null && duplicated > 0) {
            return;
        }
        jdbcTemplate.execute("ALTER TABLE " + table + " ADD CONSTRAINT " + name + " UNIQUE (" + columns + ")");
        addedUniqueKeys.add(new String[] {table, name});
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        em.flush();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private Long insertUser(String email) {
        em.createNativeQuery(
                        "INSERT INTO users (email, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, '1548', 'テスト', '1548 テスト', 'ACTIVE', 1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", email).executeUpdate();
        em.flush();
        return ((Number) em.createNativeQuery("SELECT id FROM users WHERE email = :email")
                .setParameter("email", email).getSingleResult()).longValue();
    }
}
