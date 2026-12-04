package com.mannschaft.app.shift;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.event.ShiftArchivedEvent;
import com.mannschaft.app.shift.event.ShiftPublishedEvent;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.service.ShiftToTaskService;
import com.mannschaft.app.shiftbudget.batch.ShiftBudgetConsumptionReconcileBatchService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.todo.service.ShiftSlotTodoCreateService;
import com.mannschaft.app.todo.service.ShiftSlotTodoCreateService.CreateResult;
import com.mannschaft.app.todo.service.ShiftSlotTodoCreateService.SlotAssignee;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261202-1521 AC-1〜AC-6 — シフト公開時に、(枠, 担当者) の全組分の個人 ToDo ができ、ARCHIVED で全員分が取り消される
 * ことの契約テスト（試練 / red 先行）。
 *
 * <h2>是正前の欠陥</h2>
 * <p>{@code ShiftToTaskService} は個人 ToDo の {@code linked_schedule_id}（予定 {@code schedules} との連携専用の列で
 * UNIQUE）に {@code shift_schedules.id} を入れていた。同じ表の 2 件目以降は UNIQUE 違反で作られず（2 枠×2 人でも、
 * 1 人×2 枠でも）、しかも握りつぶした例外のせいで外側の TX が rollback-only になる。ARCHIVED の取消も
 * {@code linked_schedule_id = :scheduleId} に頼っているため、列を NULL に直すと取り消せなくなる。</p>
 *
 * <h2>実 MySQL にする理由と、本番の UNIQUE の再現</h2>
 * <p>テストのスキーマは Hibernate の {@code ddl-auto: create} で作られ、本番の UNIQUE（{@code uq_shift_slot_user}・
 * {@code uq_todos_linked_schedule}）が存在しない。制約違反を再現するため、本クラスが {@code @BeforeEach} で同じ UNIQUE を足し、
 * {@code @AfterEach} で外す（他のテストへ漏らさない）。</p>
 *
 * <h2>クラスに {@code @Transactional} を付けない理由</h2>
 * <p>公開は {@code @Async("event-pool")} + {@code AFTER_COMMIT} のリスナーで動く。テスト全体を TX で包むとコミット前の
 * フィクスチャが別スレッドから見えず、AFTER_COMMIT も発火しない。フィクスチャは {@link TransactionTemplate} で明示コミットし、
 * 到達は Awaitility で待つ。構成キーを増やさない（CMP-261111-0508 番人）ため {@code @TestPropertySource} /
 * {@code @MockitoBean} / {@code @MockitoSpyBean} は使わない。1 組だけ失敗させる必要がある試験は、DB のトリガで実際の
 * INSERT を失敗させる。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-1521: シフト公開時の個人ToDo作成・ARCHIVED取消（実DB・非同期）")
class ShiftPublishTodoCreationContractIT extends AbstractMySqlIntegrationTest {

    private static final java.time.ZoneId JST = java.time.ZoneId.of("Asia/Tokyo");
    /** 勤務日。終わった勤務枠には ToDo を作らない（CMP-261202-1521 是正）ので、実行日に依らず常に未来にする。 */
    private static final LocalDate DAY = LocalDate.now(JST).plusDays(30);
    private static final String UQ_SHIFT_SLOT_USER = "uq_shift_slot_user";
    private static final String UQ_LINKED_SCHEDULE = "uq_todos_linked_schedule";
    private static final String FAIL_TRIGGER = "trg_cmp_261202_1521_fail";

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
    private ShiftBudgetConsumptionReconcileBatchService reconcileBatchService;
    @Autowired
    private ShiftSlotTodoCreateService todoCreateService;
    @Autowired
    private com.mannschaft.app.todo.repository.TodoRepository todoRepository;
    @Autowired
    private com.mannschaft.app.todo.repository.TodoAssigneeRepository todoAssigneeRepository;
    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    @PersistenceContext
    private EntityManager em;

    private Long teamId;
    private Long adminId;
    private Long aId;
    private Long bId;
    private Long cId;
    private final List<String> addedUniqueKeys = new ArrayList<>();

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");
        String nonce = String.valueOf(System.nanoTime());
        transactionTemplate.executeWithoutResult(tx -> {
            teamId = insertTeam("1521 チーム " + nonce);
            adminId = insertUser("1521-admin-" + nonce + "@example.com");
            aId = insertUser("1521-a-" + nonce + "@example.com");
            bId = insertUser("1521-b-" + nonce + "@example.com");
            cId = insertUser("1521-c-" + nonce + "@example.com");
            em.flush();
        });
        dropFailTrigger();
        ensureProductionUniqueKeys();
    }

    @AfterEach
    void tearDown() {
        dropFailTrigger();
        for (String key : addedUniqueKeys) {
            jdbcTemplate.execute("ALTER TABLE todos DROP INDEX " + key);
        }
        addedUniqueKeys.clear();
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1: 公開で全 (slot, user) 分の個人 ToDo ができる
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1 2枠×2人: 公開すると 4 件の個人 ToDo ができる（是正前は linked_schedule_id の UNIQUE 違反で 1 件止まり）")
    void AC_1_2枠2人で4件できる() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long x = newSlot(scheduleId, 9, 12, List.of(aId, bId));
        Long y = newSlot(scheduleId, 13, 17, List.of(aId, bId));

        publish(scheduleId);

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(pairs(scheduleId)).containsExactlyInAnyOrder(
                        pair(x, aId), pair(x, bId), pair(y, aId), pair(y, bId)));
    }

    @Test
    @DisplayName("AC-1 1人×2枠: 同じ人が 2 枠に入っていても 2 件できる（失敗条件は『1 つの表で ToDo が 2 件以上』）")
    void AC_1_1人2枠で2件できる() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long x = newSlot(scheduleId, 9, 12, List.of(aId));
        Long y = newSlot(scheduleId, 13, 17, List.of(aId));

        publish(scheduleId);

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(pairs(scheduleId)).containsExactlyInAnyOrder(pair(x, aId), pair(y, aId)));
    }

    @Test
    @DisplayName("AC-1 既存の予定連携 ToDo と ID が衝突しても全組できる。予定連携 ToDo には触れない（1 人 1 枠でも是正前は失敗）")
    void AC_1_予定連携ToDoとID衝突しても作られる() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long x = newSlot(scheduleId, 9, 12, List.of(aId));
        // shift_schedules.id と同じ番号の schedules.id に連携済みの、本物の予定連携 ToDo
        Long scheduleLinkedTodo = insertScheduleLinkedTodo(cId, scheduleId);

        publish(scheduleId);

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(pairs(scheduleId)).containsExactly(pair(x, aId)));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT linked_schedule_id FROM todos WHERE id = ?", Long.class, scheduleLinkedTodo))
                .as("予定連携 ToDo の連携先は不変").isEqualTo(scheduleId);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM todos WHERE id = ?", String.class, scheduleLinkedTodo))
                .as("予定連携 ToDo の状態は不変").isEqualTo("OPEN");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-2: 作成された ToDo の形
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-2 作成 ToDo は linked_schedule_id=NULL・linked_shift_slot_id=枠・scope PERSONAL/本人・OPEN・勤務日が期限・作成者は公開操作者")
    void AC_2_作成ToDoの列() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long x = newSlot(scheduleId, 9, 12, List.of(aId, bId));
        Long y = newSlot(scheduleId, 13, 17, List.of(aId));

        publish(scheduleId);

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> assertThat(pairs(scheduleId)).hasSize(3));
        List<Map<String, Object>> rows = shiftTodoRows(scheduleId);
        assertThat(rows).hasSize(3);
        for (Map<String, Object> row : rows) {
            assertThat(row.get("linked_schedule_id")).as("予定連携の列は使わない（NULL）").isNull();
            assertThat(row.get("scope_type")).isEqualTo("PERSONAL");
            assertThat(row.get("status")).isEqualTo("OPEN");
            assertThat(((Number) row.get("created_by")).longValue()).as("作成者は公開操作者").isEqualTo(adminId);
            assertThat(row.get("due_date").toString()).isEqualTo(DAY.toString());
            assertThat((String) row.get("title")).contains("シフト勤務");
            // linked_shift_slot_id は枠、scope_id は本人（組の取り違えがない）
            long slot = ((Number) row.get("linked_shift_slot_id")).longValue();
            long user = ((Number) row.get("scope_id")).longValue();
            assertThat(slot == x || slot == y).isTrue();
            assertThat(pairs(scheduleId)).contains(pair(slot, user));
        }
        // due_time は Entity 経由で保存される（Hibernate は LocalTime を jdbc.time_zone=UTC の壁時計で書く）ので、生 SQL では
        // JST の 9 時間前に見える。往復で勤務開始時刻に戻ることを Entity 経由で確かめる。
        List<Long> todoIds = rows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        List<String> dueTimes = transactionTemplate.execute(tx -> todoRepository.findAllById(todoIds).stream()
                .map(t -> t.getDueTime().toString()).toList());
        assertThat(dueTimes).containsExactlyInAnyOrder("09:00", "09:00", "13:00");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-3: 再実行・1 組の失敗で他が止まらない・失敗件数の記録
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-3 再実行（公開イベントの再配送）で ToDo は増えず、例外も出ない")
    void AC_3_再実行しても増えない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long x = newSlot(scheduleId, 9, 12, List.of(aId, bId));
        Long y = newSlot(scheduleId, 13, 17, List.of(aId));
        Set<String> expected = Set.of(pair(x, aId), pair(x, bId), pair(y, aId));

        publish(scheduleId);
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(pairs(scheduleId)).containsExactlyInAnyOrderElementsOf(expected));
        List<Long> idsBefore = shiftTodoIds(scheduleId);

        publish(scheduleId);
        // 2 回目が走り切るのを待つ: 3 秒間、件数・ID とも変わらない
        await().during(Duration.ofSeconds(3)).atMost(15, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(shiftTodoIds(scheduleId)).as("ToDo の ID・件数は不変").isEqualTo(idsBefore);
        });
    }

    @Test
    @DisplayName("AC-3 作成 Service を直接再実行しても、作成 0・スキップ=既存の組数・失敗 0 で例外を出さない（事前の存在確認）")
    void AC_3_作成Serviceの再実行は冪等() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long x = newSlot(scheduleId, 9, 12, List.of(aId, bId));
        Long y = newSlot(scheduleId, 13, 17, List.of(aId, bId));
        List<SlotAssignee> assignees = assignees(x, y, aId, bId);

        CreateResult first = todoCreateService.createMissingPersonalTodos(assignees, adminId);
        assertThat(first).isEqualTo(new CreateResult(4, 0, 0));

        CreateResult[] second = new CreateResult[1];
        assertThatCode(() -> second[0] = todoCreateService.createMissingPersonalTodos(assignees, adminId))
                .doesNotThrowAnyException();
        assertThat(second[0]).as("2 回目は何も作らない").isEqualTo(new CreateResult(0, 4, 0));
        assertThat(pairs(scheduleId)).hasSize(4);
    }

    @Test
    @DisplayName("AC-3 取消済みの ToDo がある組は作り直さない（UNIQUE の対象なので事前に判定してスキップ）")
    void AC_3_取消済みの組は作り直さない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long x = newSlot(scheduleId, 9, 12, List.of(aId, bId));
        Long cancelled = insertShiftTodo(x, aId, "CANCELLED");

        CreateResult result = todoCreateService.createMissingPersonalTodos(
                List.of(assignee(x, aId), assignee(x, bId)), adminId);

        assertThat(result).isEqualTo(new CreateResult(1, 1, 0));
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM todos WHERE id = ?", String.class, cancelled))
                .isEqualTo("CANCELLED");
        assertThat(pairs(scheduleId)).containsExactlyInAnyOrder(pair(x, aId), pair(x, bId));
    }

    @Test
    @DisplayName("AC-3 1 組の INSERT が実際に失敗しても他の組は作られ、失敗は件数（failed=1）で返る。失敗した組は後で作れる")
    void AC_3_1組の失敗で他が止まらず失敗件数が返る() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long x = newSlot(scheduleId, 9, 12, List.of(aId, bId));
        Long y = newSlot(scheduleId, 13, 17, List.of(aId, bId));
        List<SlotAssignee> assignees = assignees(x, y, aId, bId);
        createFailTrigger(x, aId);

        CreateResult[] result = new CreateResult[1];
        assertThatCode(() -> result[0] = todoCreateService.createMissingPersonalTodos(assignees, adminId))
                .as("1 組の失敗は呼び出し元へ例外として伝えず、件数で返す").doesNotThrowAnyException();

        assertThat(result[0]).isEqualTo(new CreateResult(3, 0, 1));
        assertThat(pairs(scheduleId)).as("失敗した 1 組以外は作られている")
                .containsExactlyInAnyOrder(pair(x, bId), pair(y, aId), pair(y, bId));

        dropFailTrigger();
        assertThat(todoCreateService.createMissingPersonalTodos(assignees, adminId))
                .as("原因が除かれれば、失敗していた組だけが作られる").isEqualTo(new CreateResult(1, 3, 0));
        assertThat(pairs(scheduleId)).hasSize(4);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-6: 作成の取りこぼしを整合バッチが後から作る
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-3/6 公開時に 1 組が失敗しても他は作られ、原因が除かれた後の整合バッチが失敗した組を作る（冪等）")
    void AC_3_6_公開で1組失敗_整合バッチが後から作る() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long x = newSlot(scheduleId, 9, 12, List.of(aId, bId));
        Long y = newSlot(scheduleId, 13, 17, List.of(aId));
        createFailTrigger(x, aId);

        publish(scheduleId);

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(pairs(scheduleId)).as("1 組の失敗で他の組は止まらない")
                        .containsExactlyInAnyOrder(pair(x, bId), pair(y, aId)));
        dropFailTrigger();

        runReconcileUntil(() -> pairs(scheduleId).size() == 3);

        assertThat(pairs(scheduleId)).containsExactlyInAnyOrder(pair(x, aId), pair(x, bId), pair(y, aId));
        List<Long> ids = shiftTodoIds(scheduleId);
        reconcileBatchService.runReconcile();
        assertThat(shiftTodoIds(scheduleId)).as("整合バッチの再実行で増えない").isEqualTo(ids);
    }

    @Test
    @DisplayName("AC-6 整合バッチ: 公開済み・非 ARCHIVED・生存枠の作り漏れだけを作る。既存（取消済み含む）・ARCHIVED・DRAFT・削除済み枠は作らない")
    void AC_6_整合バッチが作り漏れだけを作る() {
        Long published = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long x = newSlot(published, 9, 12, List.of(aId, bId));      // x-b は既にある
        Long y = newSlot(published, 13, 17, List.of(aId));          // y-a は取消済みで既にある
        Long z = newSlot(published, 18, 21, List.of(bId, cId));     // 2 組とも無い
        Long deletedSlot = newSlot(published, 22, 23, List.of(aId));
        softDeleteSlot(deletedSlot);
        Long xb = insertShiftTodo(x, bId, "OPEN");
        Long ya = insertShiftTodo(y, aId, "CANCELLED");

        Long archived = newSchedule(ShiftScheduleStatus.ARCHIVED);
        newSlot(archived, 9, 12, List.of(aId));
        Long draft = newSchedule(ShiftScheduleStatus.DRAFT);
        newSlot(draft, 9, 12, List.of(aId));

        runReconcileUntil(() -> pairs(published).size() == 5);

        assertThat(pairs(published)).containsExactlyInAnyOrder(
                pair(x, aId), pair(x, bId), pair(y, aId), pair(z, bId), pair(z, cId));
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM todos WHERE id = ?", String.class, ya))
                .as("取消済みは OPEN に戻さない・作り直さない").isEqualTo("CANCELLED");
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM todos WHERE id = ?", String.class, xb))
                .isEqualTo("OPEN");
        assertThat(slotTodoCount(deletedSlot)).as("削除済みの枠には作らない").isZero();
        assertThat(pairs(archived)).as("ARCHIVED には作らない").isEmpty();
        assertThat(pairs(draft)).as("未公開（DRAFT）には作らない").isEmpty();
        for (Map<String, Object> row : shiftTodoRows(published)) {
            assertThat(row.get("linked_schedule_id")).as("バッチ作成分も予定連携の列は NULL").isNull();
            assertThat(row.get("scope_type")).isEqualTo("PERSONAL");
        }

        // 冪等
        List<Long> ids = shiftTodoIds(published);
        reconcileBatchService.runReconcile();
        assertThat(shiftTodoIds(published)).isEqualTo(ids);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 検分是正: Feature ゲート・終わった勤務枠・割当解除済みの組
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("是正1 整合バッチの作り漏れ作成は FEATURE_SHIFT_ENABLED が無効ならスキップし、有効に戻れば作る")
    void 是正1_Feature無効なら整合バッチは作らない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long x = newSlot(scheduleId, 9, 12, List.of(aId));
        setShiftFeature(false);

        reconcileBatchService.runReconcile();
        assertThat(pairs(scheduleId)).as("機能が無効の間は作らない").isEmpty();
        assertThat(reconcileBatchService.reconcileMissingShiftSlotTodos()).isZero();

        setShiftFeature(true);
        runReconcileUntil(() -> pairs(scheduleId).size() == 1);
        assertThat(pairs(scheduleId)).containsExactly(pair(x, aId));
    }

    @Test
    @DisplayName("是正2 終わった勤務枠（終了が現在より前）には、公開時の作成でも整合バッチでも ToDo を作らない")
    void 是正2_終わった枠には作らない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        LocalDate yesterday = LocalDate.now(JST).minusDays(1);
        Long past = newSlotOn(scheduleId, yesterday, 9, 12, false, List.of(aId));
        Long future = newSlot(scheduleId, 9, 12, List.of(aId));

        CreateResult result = todoCreateService.createMissingPersonalTodos(List.of(
                new SlotAssignee(past, aId, yesterday, LocalTime.of(9, 0), LocalTime.of(12, 0), false),
                assignee(future, aId)), adminId);
        assertThat(result).isEqualTo(new CreateResult(1, 1, 0));
        assertThat(pairs(scheduleId)).containsExactly(pair(future, aId));

        // 整合バッチ: 過去枠の組は作り漏れに見えても作らない
        jdbcTemplate.update("DELETE FROM todos WHERE linked_shift_slot_id = ?", future);
        runReconcileUntil(() -> pairs(scheduleId).contains(pair(future, aId)));
        assertThat(pairs(scheduleId)).as("過去枠は作らない").containsExactly(pair(future, aId));
    }

    @Test
    @DisplayName("是正2 日跨ぎ（ends_next_day）の枠は翌日の終了時刻で判定する。昨日開始で今日の深夜に終わる枠は、終わるまで作る")
    void 是正2_日跨ぎ枠は翌日の終了で判定する() {
        // 現在時刻を固定する。実時計だと JST 23 時以降に実行された時点で「今日 23:00 終了」の枠が終了済みになり落ちる
        LocalDate today = LocalDate.now(JST);
        assertOvernightSlotCreatedAt(today.atTime(10, 0), true);
    }

    @Test
    @DisplayName("是正2 日跨ぎ枠の終了日時の境界: 終了の 1 分前（22:59）は作る／終了ちょうど（23:00）以降は作らない／日付が変わった直後（00:00）は作る")
    void 是正2_日跨ぎ枠の終了境界() {
        LocalDate today = LocalDate.now(JST);
        assertOvernightSlotCreatedAt(today.atTime(0, 0), true);
        assertOvernightSlotCreatedAt(today.atTime(22, 59), true);
        assertOvernightSlotCreatedAt(today.atTime(23, 0), false);
        assertOvernightSlotCreatedAt(today.atTime(23, 59), false);
    }

    /**
     * 昨日 22:00〜翌日（=今日）23:00 の日跨ぎ枠と、同じ時刻で日跨ぎでない枠（昨日 23:00 に終了済み）を作り、
     * 現在時刻を {@code nowJst} に固定した整合バッチで、日跨ぎ枠にだけ ToDo ができる（{@code expectCreated}）ことを確かめる。
     */
    private void assertOvernightSlotCreatedAt(LocalDateTime nowJst, boolean expectCreated) {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        LocalDate yesterday = LocalDate.now(JST).minusDays(1);
        Long overnight = newSlotOn(scheduleId, yesterday, 22, 23, true, List.of(aId));
        Long notOvernight = newSlotOn(scheduleId, yesterday, 22, 23, false, List.of(bId));
        ShiftSlotTodoCreateService fixed = fixedClockCreateService(nowJst);

        // 1 回の上限があり、共有 DB の他テストの残骸を先に処理することがあるので繰り返す（冪等）
        for (int i = 0; i < 8 && !pairs(scheduleId).contains(pair(overnight, aId)); i++) {
            fixed.createMissingForPublishedSchedules(500);
        }

        if (expectCreated) {
            assertThat(pairs(scheduleId)).as("現在 %s: 終わっていない日跨ぎ枠は作る", nowJst).containsExactly(pair(overnight, aId));
        } else {
            assertThat(slotTodoCount(overnight)).as("現在 %s: 終わった日跨ぎ枠は作らない", nowJst).isZero();
        }
        assertThat(slotTodoCount(notOvernight)).as("日跨ぎでない枠は昨日 23:00 に終わっている").isZero();
    }

    @Test
    @DisplayName("是正3 公開時の作成は、その人がもう割り当てられていなければ作らず、スキップとして数える")
    void 是正3_割当を外された人には作らない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long x = newSlot(scheduleId, 9, 12, List.of(aId));

        CreateResult result = todoCreateService.createMissingPersonalTodos(
                List.of(assignee(x, aId), assignee(x, bId)), adminId);

        assertThat(result).as("b は割当に居ないので作らない").isEqualTo(new CreateResult(1, 1, 0));
        assertThat(pairs(scheduleId)).containsExactly(pair(x, aId));
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-4: ARCHIVED で全員分が CANCELLED（削除済みの枠も含む）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-4 ARCHIVED: 全員分の OPEN / IN_PROGRESS が CANCELLED になる（削除済みの枠の分も）。完了済み・他のシフト表の ToDo は触らない")
    void AC_4_ARCHIVEDで全員分が取り消される() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED);
        Long x = newSlot(scheduleId, 9, 12, List.of(aId, bId));
        Long y = newSlot(scheduleId, 13, 17, List.of(aId));
        Long deletedSlot = newSlot(scheduleId, 22, 23, List.of(cId));
        softDeleteSlot(deletedSlot);
        Long xa = insertShiftTodo(x, aId, "OPEN");
        Long xb = insertShiftTodo(x, bId, "IN_PROGRESS");
        Long ya = insertShiftTodo(y, aId, "OPEN");
        Long dc = insertShiftTodo(deletedSlot, cId, "OPEN");
        Long done = insertShiftTodo(y, bId, "COMPLETED");

        Long otherSchedule = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long otherSlot = newSlot(otherSchedule, 9, 12, List.of(aId));
        Long other = insertShiftTodo(otherSlot, aId, "OPEN");

        archive(scheduleId);

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(todoStatus(xa)).isEqualTo("CANCELLED");
            assertThat(todoStatus(xb)).isEqualTo("CANCELLED");
            assertThat(todoStatus(ya)).isEqualTo("CANCELLED");
            assertThat(todoStatus(dc)).as("削除済みの枠の ToDo も取り消す").isEqualTo("CANCELLED");
        });
        assertThat(todoStatus(done)).as("完了済みは触らない").isEqualTo("COMPLETED");
        assertThat(todoStatus(other)).as("他のシフト表の ToDo は触らない").isEqualTo("OPEN");
    }

    @Test
    @DisplayName("AC-1/4 通し: 公開で全員分できて、ARCHIVED で全員分が CANCELLED になる（OPEN が残らない）")
    void AC_1_4_公開してARCHIVEDすると全員分取り消される() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        newSlot(scheduleId, 9, 12, List.of(aId, bId));
        newSlot(scheduleId, 13, 17, List.of(aId, bId));
        publish(scheduleId);
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> assertThat(pairs(scheduleId)).hasSize(4));

        jdbcTemplate.update("UPDATE shift_schedules SET status = 'ARCHIVED' WHERE id = ?", scheduleId);
        archive(scheduleId);

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(openShiftTodoCount(scheduleId)).as("OPEN / IN_PROGRESS が残らない").isZero();
            assertThat(cancelledShiftTodoCount(scheduleId)).isEqualTo(4);
        });
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-5: 公開と ARCHIVED の非同期競合
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-5 ARCHIVED の後に（遅れて）公開イベントの作成が走っても、OPEN / IN_PROGRESS の ToDo は残らない")
    void AC_5_ARCHIVEDの後に作成が走ってもOPENが残らない() {
        // 1 枠 × 1 人にしている: 是正前は 2 組以上だと UNIQUE 違反で全件ロールバックし、OPEN が 0 件のまま偽の緑になる。
        // 1 組なら是正前でも ToDo が作られ OPEN が残るので、この試験が red になる。
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED);
        newSlot(scheduleId, 9, 12, List.of(aId));

        // ARCHIVED の取消が先に走り、その後に非同期の作成が走った状況
        archive(scheduleId);
        publish(scheduleId);

        await().during(Duration.ofSeconds(3)).atMost(15, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(openShiftTodoCount(scheduleId))
                        .as("ARCHIVED のシフト表に、未完了の ToDo を作らない（作るなら取消済みで）").isZero());
    }



    // ═════════════════════════════════════════════════════════════════════
    // 是正4: 終了判定を JDBC のゾーン変換に左右させない（本番経路の枠で判定する）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 本番経路（Entity / Repository 経由）で保存した枠は、{@code hibernate.jdbc.time_zone=UTC} のため
     * {@code shift_slots.start_time / end_time} の生の列値が 9 時間前になる（18:00 → 生値 09:00:00。実測）。
     * 生 SQL で JST の現在時刻と比べると終了判定が 9 時間ずれる。現在 10:00 JST に固定し、9 時間のずれで判定が
     * 反転する枠を選ぶ:
     * <ul>
     *   <li>今日 11:00〜15:00（未終了。生値は 02:00〜06:00 で、生 SQL だと「終了済み」に誤判定）→ 作る</li>
     *   <li>今日 03:00〜08:00（終了済み。生値の終了は 23:00 で、生 SQL だと「未終了」に誤判定）→ 作らない</li>
     *   <li>昨日 22:00〜翌 07:00（日跨ぎ・終了済み。生値の終了は今日 22:00 で、生 SQL だと「未終了」）→ 作らない</li>
     * </ul>
     */
    @Test
    @DisplayName("是正4 公開時の作成: 本番経路で作った今日の枠を、JST の壁時計の終了時刻で判定する（9 時間ずれない）")
    void 是正4_公開時の作成は本番経路の枠の終了時刻で判定する() {
        LocalDate today = LocalDate.now(JST);
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long live = newSlotOn(scheduleId, today, 11, 15, false, List.of(aId));
        Long endedToday = newSlotOn(scheduleId, today, 3, 8, false, List.of(aId));
        Long endedOvernight = newSlotOn(scheduleId, today.minusDays(1), 22, 7, true, List.of(aId));

        new ShiftToTaskService(slotRepository, fixedClockCreateService(today.atTime(10, 0)), objectMapper)
                .createTodosForSchedule(scheduleId, teamId, adminId);

        assertThat(pairs(scheduleId)).as("未終了の枠だけ作る").containsExactly(pair(live, aId));
        assertThat(slotTodoCount(endedToday)).as("今日 08:00 に終わった枠").isZero();
        assertThat(slotTodoCount(endedOvernight)).as("今日 07:00 に終わった日跨ぎ枠").isZero();
    }

    @Test
    @DisplayName("是正4 整合バッチ: 本番経路で作った今日の枠を、JST の壁時計の終了時刻で判定する（9 時間ずれない）")
    void 是正4_整合バッチは本番経路の枠の終了時刻で判定する() {
        LocalDate today = LocalDate.now(JST);
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long live = newSlotOn(scheduleId, today, 11, 15, false, List.of(aId));
        Long endedToday = newSlotOn(scheduleId, today, 3, 8, false, List.of(aId));
        Long endedOvernight = newSlotOn(scheduleId, today.minusDays(1), 22, 7, true, List.of(aId));
        ShiftSlotTodoCreateService fixed = fixedClockCreateService(today.atTime(10, 0));

        // 1 回の上限があり、共有 DB の他テストの残骸を先に処理することがあるので繰り返す（冪等）
        for (int i = 0; i < 8 && !pairs(scheduleId).contains(pair(live, aId)); i++) {
            fixed.createMissingForPublishedSchedules(500);
        }

        assertThat(pairs(scheduleId)).as("未終了の枠だけ作る").containsExactly(pair(live, aId));
        assertThat(slotTodoCount(endedToday)).as("今日 08:00 に終わった枠").isZero();
        assertThat(slotTodoCount(endedOvernight)).as("今日 07:00 に終わった日跨ぎ枠").isZero();
    }

    /** 現在時刻（JST）を固定した作成 Service。Bean の差し替え（構成キー）を増やさず、同じ依存で組み立てる。 */
    private ShiftSlotTodoCreateService fixedClockCreateService(LocalDateTime nowJst) {
        return new ShiftSlotTodoCreateService(todoRepository, todoAssigneeRepository, transactionManager,
                java.time.Clock.fixed(nowJst.atZone(JST).toInstant(), java.time.ZoneOffset.UTC));
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void publish(Long scheduleId) {
        transactionTemplate.executeWithoutResult(tx -> eventPublisher.publishEvent(
                new ShiftPublishedEvent(scheduleId, teamId, adminId, LocalDateTime.now())));
    }

    private void archive(Long scheduleId) {
        transactionTemplate.executeWithoutResult(tx -> eventPublisher.publishEvent(
                new ShiftArchivedEvent(scheduleId, teamId, adminId)));
    }

    /** 整合バッチは 1 回の上限があり、共有 DB の他テストの残骸を先に処理することがある。条件を満たすまで繰り返す（冪等）。 */
    private void runReconcileUntil(java.util.function.BooleanSupplier done) {
        for (int i = 0; i < 8 && !done.getAsBoolean(); i++) {
            reconcileBatchService.runReconcile();
        }
        assertThat(done.getAsBoolean()).as("整合バッチを繰り返しても作り漏れが作られない").isTrue();
    }

    private Long newSchedule(ShiftScheduleStatus status) {
        return transactionTemplate.execute(tx -> scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId).title("1521 シフト " + System.nanoTime())
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(DAY).endDate(DAY.plusDays(6))
                .status(status)
                .publishedAt(status == ShiftScheduleStatus.DRAFT ? null : LocalDateTime.of(2026, 5, 20, 10, 0))
                .publishedBy(status == ShiftScheduleStatus.DRAFT ? null : adminId)
                .createdBy(adminId).build()).getId());
    }

    private Long newSlot(Long scheduleId, int startHour, int endHour, List<Long> assigned) {
        return newSlotOn(scheduleId, DAY, startHour, endHour, false, assigned);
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

    private void setShiftFeature(boolean enabled) {
        jdbcTemplate.update("UPDATE feature_flags SET is_enabled = ? WHERE flag_key = 'FEATURE_SHIFT_ENABLED'", enabled);
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    private void softDeleteSlot(Long slotId) {
        jdbcTemplate.update("UPDATE shift_slots SET deleted_at = NOW() WHERE id = ?", slotId);
    }

    private List<SlotAssignee> assignees(Long slotX, Long slotY, Long userA, Long userB) {
        return List.of(assignee(slotX, userA), assignee(slotX, userB), assignee(slotY, userA), assignee(slotY, userB));
    }

    private SlotAssignee assignee(Long slotId, Long userId) {
        return new SlotAssignee(slotId, userId, DAY, LocalTime.of(9, 0), LocalTime.of(12, 0), false);
    }

    private static String pair(Long slotId, Long userId) {
        return slotId + "/" + userId;
    }

    /** 指定シフト表の枠（論理削除済みを含む）に紐づく、論理削除されていない ToDo の (枠/担当者)。 */
    private Set<String> pairs(Long scheduleId) {
        Set<String> result = new TreeSet<>();
        for (Map<String, Object> row : shiftTodoRows(scheduleId)) {
            result.add(pair(((Number) row.get("linked_shift_slot_id")).longValue(),
                    ((Number) row.get("scope_id")).longValue()));
        }
        return result;
    }

    private List<Map<String, Object>> shiftTodoRows(Long scheduleId) {
        return jdbcTemplate.queryForList(
                "SELECT t.id, t.scope_type, t.scope_id, t.linked_schedule_id, t.linked_shift_slot_id, t.status, "
                        + "t.created_by, t.due_date, t.due_time, t.title "
                        + "FROM todos t JOIN shift_slots s ON s.id = t.linked_shift_slot_id "
                        + "WHERE s.schedule_id = ? AND t.deleted_at IS NULL ORDER BY t.id", scheduleId);
    }

    private List<Long> shiftTodoIds(Long scheduleId) {
        return shiftTodoRows(scheduleId).stream().map(r -> ((Number) r.get("id")).longValue()).toList();
    }

    private int openShiftTodoCount(Long scheduleId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM todos t JOIN shift_slots s ON s.id = t.linked_shift_slot_id "
                        + "WHERE s.schedule_id = ? AND t.deleted_at IS NULL AND t.status IN ('OPEN', 'IN_PROGRESS')",
                Integer.class, scheduleId);
    }

    private int cancelledShiftTodoCount(Long scheduleId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM todos t JOIN shift_slots s ON s.id = t.linked_shift_slot_id "
                        + "WHERE s.schedule_id = ? AND t.deleted_at IS NULL AND t.status = 'CANCELLED'",
                Integer.class, scheduleId);
    }

    private int slotTodoCount(Long slotId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM todos WHERE linked_shift_slot_id = ?", Integer.class, slotId);
    }

    private String todoStatus(Long id) {
        return jdbcTemplate.queryForObject("SELECT status FROM todos WHERE id = ?", String.class, id);
    }

    /** 本番の UNIQUE をテストのスキーマ（Hibernate 生成）に足す。既に在れば足さず、後で外さない。 */
    private void ensureProductionUniqueKeys() {
        addUniqueKeyIfAbsent(UQ_SHIFT_SLOT_USER, "linked_shift_slot_id, scope_id");
        // 他のテストが残した linked_schedule_id の重複があると足せない。その場合は足さずに続ける
        // （この UNIQUE は「予定連携との ID 衝突」の再現を強めるためのもので、AC-2 の NULL 確認は別に効く）。
        Integer duplicated = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM (SELECT linked_schedule_id FROM todos WHERE linked_schedule_id IS NOT NULL "
                        + "GROUP BY linked_schedule_id HAVING COUNT(*) > 1) d", Integer.class);
        if (duplicated != null && duplicated == 0) {
            addUniqueKeyIfAbsent(UQ_LINKED_SCHEDULE, "linked_schedule_id");
        }
    }

    private void addUniqueKeyIfAbsent(String name, String columns) {
        Integer exists = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() "
                        + "AND table_name = 'todos' AND index_name = ?", Integer.class, name);
        if (exists != null && exists > 0) {
            return;
        }
        jdbcTemplate.execute("ALTER TABLE todos ADD CONSTRAINT " + name + " UNIQUE (" + columns + ")");
        addedUniqueKeys.add(name);
    }

    /** (枠, 担当者) の 1 組だけ、INSERT を実際に失敗させる（モックでなく DB で再現する）。 */
    private void createFailTrigger(Long slotId, Long userId) {
        dropFailTrigger();
        jdbcTemplate.execute("CREATE TRIGGER " + FAIL_TRIGGER + " BEFORE INSERT ON todos FOR EACH ROW "
                + "IF NEW.linked_shift_slot_id = " + slotId + " AND NEW.scope_id = " + userId + " THEN "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'CMP-261202-1521 injected failure'; END IF");
    }

    private void dropFailTrigger() {
        jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + FAIL_TRIGGER);
    }

    private Long insertShiftTodo(Long slotId, Long userId, String status) {
        jdbcTemplate.update(
                "INSERT INTO todos (scope_type, scope_id, milestone_locked, position, depth, "
                        + "title, status, priority, linked_schedule_id, linked_shift_slot_id, "
                        + "progress_rate, progress_manual, created_by, sort_order, created_at, updated_at) "
                        + "VALUES ('PERSONAL', ?, 0, 0, 0, '1521 シフト勤務', ?, 'MEDIUM', "
                        + "NULL, ?, 0, 0, ?, 0, NOW(), NOW())",
                userId, status, slotId, adminId);
        return jdbcTemplate.queryForObject(
                "SELECT id FROM todos WHERE linked_shift_slot_id = ? AND scope_id = ? AND scope_type = 'PERSONAL'",
                Long.class, slotId, userId);
    }

    /** 予定（schedules）連携の個人 ToDo。linked_schedule_id に schedules.id を持つ（シフト枠連動ではない）。 */
    private Long insertScheduleLinkedTodo(Long userId, Long linkedScheduleId) {
        jdbcTemplate.update(
                "INSERT INTO todos (scope_type, scope_id, milestone_locked, position, depth, "
                        + "title, status, priority, linked_schedule_id, linked_shift_slot_id, "
                        + "progress_rate, progress_manual, created_by, sort_order, created_at, updated_at) "
                        + "VALUES ('PERSONAL', ?, 0, 0, 0, '1521 予定連携', 'OPEN', 'MEDIUM', "
                        + "?, NULL, 0, 0, ?, 0, NOW(), NOW())",
                userId, linkedScheduleId, userId);
        return jdbcTemplate.queryForObject(
                "SELECT id FROM todos WHERE linked_schedule_id = ? AND linked_shift_slot_id IS NULL",
                Long.class, linkedScheduleId);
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
                                + "VALUES (:email, '1521', 'テスト', '1521 テスト', 'ACTIVE', 1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", email).executeUpdate();
        em.flush();
        return ((Number) em.createNativeQuery("SELECT id FROM users WHERE email = :email")
                .setParameter("email", email).getSingleResult()).longValue();
    }
}
