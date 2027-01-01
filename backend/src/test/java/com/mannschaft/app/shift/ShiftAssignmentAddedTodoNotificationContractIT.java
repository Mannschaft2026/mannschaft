package com.mannschaft.app.shift;

import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.dto.ConfirmAutoAssignRequest;
import com.mannschaft.app.shift.dto.SlotAssignmentMoveRequest;
import com.mannschaft.app.shift.dto.SlotAssignmentPatchRequest;
import com.mannschaft.app.shift.dto.UpdateShiftSlotRequest;
import com.mannschaft.app.shift.entity.ShiftAssignmentEntity;
import com.mannschaft.app.shift.entity.ShiftAssignmentRunEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.event.ShiftAssignmentAddedEvent;
import com.mannschaft.app.shift.repository.ShiftAssignmentRepository;
import com.mannschaft.app.shift.repository.ShiftAssignmentRunRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.service.ShiftAutoAssignService;
import com.mannschaft.app.shift.service.ShiftSlotService;
import com.mannschaft.app.shiftbudget.batch.ShiftBudgetConsumptionReconcileBatchService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261203-1214 — 公開済みシフトで割当が増減したときの ToDo の作り直し（開き直し）と、本人への通知の契約テスト（実 MySQL）。
 *
 * <ul>
 *   <li>AC-1: 公開済みで割当を追加すると、本人に個人 ToDo ができ、SHIFT_ASSIGNED 通知が本人だけに届く</li>
 *   <li>AC-2: 外した人を同じ枠に戻すと、SHIFT_UNASSIGNED で取り消した ToDo が OPEN に戻る（新しい行はできない）</li>
 *   <li>AC-3: 本人が取り消した ToDo（理由 NULL）・アーカイブで取り消した ToDo は戻らない</li>
 *   <li>AC-4: 下書き（未公開）のシフト表ではイベントも通知も出ない</li>
 *   <li>AC-5: 割当を外すと、外された本人に SHIFT_UNASSIGNED 通知が届く</li>
 *   <li>AC-6: 終わった枠では ToDo も通知も作らない</li>
 *   <li>AC-7: patch・move・updateSlot・swap・auto-assign の各経路でイベントが出る</li>
 *   <li>AC-8: 整合バッチが、取りこぼした開き直しを拾う</li>
 *   <li>AC-9: 機能 OFF のときはリスナーが動かない</li>
 * </ul>
 *
 * <p>リスナーは {@code @Async("event-pool")} + {@code AFTER_COMMIT} のため、クラスに {@code @Transactional} を付けず、
 * フィクスチャは {@link TransactionTemplate} で明示コミットし、到達は Awaitility で待つ（前例
 * {@code ShiftTodoCancelReasonContractIT}）。構成キーを増やさない（CMP-261111-0508 番人）ため
 * {@code @TestPropertySource} / {@code @MockitoBean} / {@code @MockitoSpyBean} は使わない。</p>
 */
@RecordApplicationEvents
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261203-1214: 割当の増減に伴う ToDo の作り直し・開き直しと本人通知（実DB）")
class ShiftAssignmentAddedTodoNotificationContractIT extends AbstractMySqlIntegrationTest {

    private static final ZoneId JST = ZoneId.of("Asia/Tokyo");
    /** 勤務日。実行日に依らず常に未来にする。 */
    private static final LocalDate DAY = LocalDate.now(JST).plusDays(30);
    /** 終わった枠の勤務日。 */
    private static final LocalDate PAST_DAY = LocalDate.now(JST).minusDays(3);

    private static final String ASSIGNED = "SHIFT_ASSIGNED";
    private static final String UNASSIGNED = "SHIFT_UNASSIGNED";

    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ShiftScheduleRepository scheduleRepository;
    @Autowired private ShiftSlotRepository slotRepository;
    @Autowired private ShiftAssignmentRepository assignmentRepository;
    @Autowired private ShiftAssignmentRunRepository runRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private ShiftSlotService slotService;
    @Autowired private ShiftAutoAssignService autoAssignService;
    @Autowired private ShiftBudgetConsumptionReconcileBatchService reconcileBatch;
    @Autowired private ApplicationEvents events;
    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long adminId;
    private Long aId;
    private Long bId;
    private Long cId;

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");
        String nonce = String.valueOf(System.nanoTime());
        transactionTemplate.executeWithoutResult(tx -> {
            teamId = insertTeam("1214 チーム " + nonce);
            adminId = insertUser("1214-admin-" + nonce + "@example.com");
            aId = insertUser("1214-a-" + nonce + "@example.com");
            bId = insertUser("1214-b-" + nonce + "@example.com");
            cId = insertUser("1214-c-" + nonce + "@example.com");
            for (Long uid : List.of(adminId, aId, bId, cId)) {
                MembershipTestHelper.insertMembership(em, uid, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            }
            em.flush();
        });
    }

    @AfterEach
    void tearDown() {
        setShiftFlag(true);
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1 / AC-5
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1: 公開済みで割当を追加すると、本人に個人 ToDo ができ、SHIFT_ASSIGNED 通知が本人だけに届く")
    void 割当追加で本人にToDoと通知() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, DAY, List.of(bId));

        patch(slot, List.of(aId), List.of());

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(todoRows(slot, aId)).hasSize(1);
            assertThat(todoRows(slot, aId).get(0)).containsEntry("status", "OPEN");
            assertThat(recipients(ASSIGNED, scheduleId)).containsExactly(aId);
        });
        assertThat(todoRows(slot, bId)).as("もともといた人には作らない").isEmpty();
        assertThat(actionUrl(ASSIGNED, scheduleId, aId)).isNotBlank();
    }

    @Test
    @DisplayName("AC-5: 割当を外すと、外された本人に SHIFT_UNASSIGNED 通知が届く（本人だけ）。ToDo は SHIFT_UNASSIGNED で取消")
    void 割当解除で本人に通知() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, DAY, List.of(aId, bId));
        Long todoA = insertShiftTodo(slot, aId, "OPEN", null);

        patch(slot, List.of(), List.of(aId));

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(recipients(UNASSIGNED, scheduleId)).containsExactly(aId);
            assertThat(row(todoA)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", "SHIFT_UNASSIGNED");
        });
        assertThat(recipients(ASSIGNED, scheduleId)).isEmpty();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-2 / AC-3
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-2: 外した人を同じ枠に戻すと、SHIFT_UNASSIGNED で取り消した ToDo が OPEN に戻る。新しい行はできず、一意制約にも当たらない")
    void 戻した人のToDoは開き直す() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, DAY, List.of(aId));
        Long todoA = insertShiftTodo(slot, aId, "OPEN", null);

        patch(slot, List.of(), List.of(aId));
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(row(todoA)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", "SHIFT_UNASSIGNED"));

        patch(slot, List.of(aId), List.of());

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(row(todoA)).containsEntry("status", "OPEN").containsEntry("cancel_reason", null));
        assertThat(todoRows(slot, aId)).as("新しい行は作らない（開き直す）").hasSize(1);
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(recipients(ASSIGNED, scheduleId)).containsExactly(aId));
    }

    @Test
    @DisplayName("AC-3: 本人が取り消した ToDo（理由 NULL）とアーカイブで取り消した ToDo は、戻されても開き直さない")
    void 本人取消とアーカイブ取消は開き直さない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, DAY, List.of(cId));
        Long byUser = insertShiftTodo(slot, aId, "CANCELLED", null);
        Long byArchive = insertShiftTodo(slot, bId, "CANCELLED", "SHIFT_ARCHIVED");

        patch(slot, List.of(aId, bId), List.of());

        // 通知が届いた＝リスナーの処理が一巡した後で、開き直されていないことを確かめる
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(recipients(ASSIGNED, scheduleId)).containsExactlyInAnyOrder(aId, bId));
        assertThat(row(byUser)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", null);
        assertThat(row(byArchive)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", "SHIFT_ARCHIVED");
        assertThat(todoRows(slot, aId)).hasSize(1);
        assertThat(todoRows(slot, bId)).hasSize(1);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-4 / AC-6 / AC-9
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-4: 下書き（未公開）のシフト表では、割当の増減でイベントも ToDo も通知も出ない")
    void 下書きではイベントも通知も出ない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ADJUSTING);
        Long slot = newSlot(scheduleId, DAY, List.of(bId));

        patch(slot, List.of(aId), List.of());
        patch(slot, List.of(), List.of(bId));

        assertThat(events.stream(ShiftAssignmentAddedEvent.class).toList()).isEmpty();
        quiet(() -> {
            assertThat(todoRows(slot, aId)).isEmpty();
            assertThat(recipients(ASSIGNED, scheduleId)).isEmpty();
            assertThat(recipients(UNASSIGNED, scheduleId)).isEmpty();
        });
    }

    @Test
    @DisplayName("AC-6: 終わった枠の割当変更では、ToDo も通知（追加・解除とも）も作らない")
    void 終わった枠では作らない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, PAST_DAY, List.of(bId));

        patch(slot, List.of(aId), List.of());
        patch(slot, List.of(), List.of(bId));

        quiet(() -> {
            assertThat(todoRows(slot, aId)).isEmpty();
            assertThat(recipients(ASSIGNED, scheduleId)).isEmpty();
            assertThat(recipients(UNASSIGNED, scheduleId)).isEmpty();
        });
    }

    @Test
    @DisplayName("AC-9: 機能 OFF（FEATURE_SHIFT_ENABLED）のときはリスナーが動かない（ToDo も通知も作らない）")
    void 機能OFFではリスナーが動かない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, DAY, List.of(bId));
        setShiftFlag(false);

        patch(slot, List.of(aId), List.of());

        assertThat(events.stream(ShiftAssignmentAddedEvent.class).toList()).hasSize(1);
        quiet(() -> {
            assertThat(todoRows(slot, aId)).isEmpty();
            assertThat(recipients(ASSIGNED, scheduleId)).isEmpty();
        });
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-7: 経路ごとのイベント
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-7 patch: 差分割当の追加でイベントが出る（追加された人だけ）")
    void patchでイベント() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, DAY, List.of(bId));

        patch(slot, List.of(aId, bId), List.of());

        assertAdded(slot, List.of(aId));
    }

    @Test
    @DisplayName("AC-7 move: 枠間移動の移動先でイベントが出る")
    void moveでイベント() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long source = newSlot(scheduleId, DAY, List.of(aId));
        Long target = newSlot(scheduleId, DAY.plusDays(1), List.of());

        transactionTemplate.executeWithoutResult(tx -> slotService.moveAssignment(source,
                new SlotAssignmentMoveRequest(target, aId, version(source), version(target)), adminId, slotService.resolveSlotTeamId(source), 0L));

        assertAdded(target, List.of(aId));
    }

    @Test
    @DisplayName("AC-7 updateSlot: 枠更新の置換で入った人だけにイベントが出る")
    void updateSlotでイベント() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, DAY, List.of(bId));

        transactionTemplate.executeWithoutResult(tx -> slotService.updateSlot(slot,
                new UpdateShiftSlotRequest(null, null, null, null, null, List.of(bId, aId), null),
                adminId, added -> { }, slotService.resolveSlotTeamId(slot), 0L));

        assertAdded(slot, List.of(aId));
    }

    @Test
    @DisplayName("AC-7 swap: 交代承認の受諾者でイベントが出る")
    void swapでイベント() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, DAY, List.of(aId));

        transactionTemplate.executeWithoutResult(tx -> slotService.replaceAssignmentForSwap(slot, aId, bId, adminId));

        assertAdded(slot, List.of(bId));
    }

    @Test
    @DisplayName("AC-7 auto-assign: 自動割当の確定でイベントが出る")
    void autoAssignでイベント() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, DAY, List.of(bId));
        Long runId = transactionTemplate.execute(tx -> runRepository.save(ShiftAssignmentRunEntity.builder()
                .scheduleId(scheduleId).strategy(AssignmentStrategyType.GREEDY_V1)
                .status(ShiftAssignmentRunStatus.CONFIRMED).triggeredBy(adminId)
                .slotsTotal(1).slotsFilled(0).build()).getId());
        Long assignmentId = transactionTemplate.execute(tx -> assignmentRepository.save(ShiftAssignmentEntity.builder()
                .slotId(slot).userId(aId).runId(runId)
                .status(ShiftAssignmentStatus.PROPOSED).assignedBy(adminId).build()).getId());

        transactionTemplate.executeWithoutResult(tx -> autoAssignService.confirmAutoAssign(scheduleId,
                new ConfirmAutoAssignRequest(runId, List.of(assignmentId), 0)));

        assertAdded(slot, List.of(aId));
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-8: 整合バッチ
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-8: 整合バッチが「割当にいるのに SHIFT_UNASSIGNED で取消済み」を開き直す。本人取消・アーカイブ取消・終わった枠は触らない")
    void 整合バッチが開き直しを拾う() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, DAY, List.of(aId, bId, cId));
        Long unassigned = insertShiftTodo(slot, aId, "CANCELLED", "SHIFT_UNASSIGNED");
        Long byUser = insertShiftTodo(slot, bId, "CANCELLED", null);
        Long byArchive = insertShiftTodo(slot, cId, "CANCELLED", "SHIFT_ARCHIVED");
        Long pastSlot = newSlot(scheduleId, PAST_DAY, List.of(aId));
        Long pastTodo = insertShiftTodo(pastSlot, aId, "CANCELLED", "SHIFT_UNASSIGNED");
        Long notAssignedSlot = newSlot(scheduleId, DAY.plusDays(1), List.of(bId));
        Long stillOut = insertShiftTodo(notAssignedSlot, aId, "CANCELLED", "SHIFT_UNASSIGNED");

        // 1 回の上限があり、共有 DB の他テストの残骸を先に処理することがある。開き直るまで繰り返す（冪等）。
        for (int i = 0; i < 8 && !"OPEN".equals(row(unassigned).get("status")); i++) {
            reconcileBatch.reconcileReassignedShiftSlotTodos();
        }

        assertThat(row(unassigned)).containsEntry("status", "OPEN").containsEntry("cancel_reason", null);
        assertThat(row(byUser)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", null);
        assertThat(row(byArchive)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", "SHIFT_ARCHIVED");
        assertThat(row(pastTodo)).as("終わった枠は開き直さない").containsEntry("status", "CANCELLED");
        assertThat(row(stillOut)).as("割当にいない人は開き直さない").containsEntry("status", "CANCELLED");
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void assertAdded(Long slotId, List<Long> expectedUsers) {
        List<ShiftAssignmentAddedEvent> added = events.stream(ShiftAssignmentAddedEvent.class)
                .filter(e -> e.getSlotId().equals(slotId)).toList();
        assertThat(added).hasSize(1);
        assertThat(added.get(0).getUserIds()).containsExactlyInAnyOrderElementsOf(expectedUsers);
    }

    private void patch(Long slotId, List<Long> add, List<Long> remove) {
        transactionTemplate.executeWithoutResult(tx -> slotService.patchSlotAssignments(slotId,
                new SlotAssignmentPatchRequest(add, remove, version(slotId)), adminId, slotService.resolveSlotTeamId(slotId), 0L));
    }

    private Long version(Long slotId) {
        return jdbcTemplate.queryForObject("SELECT version FROM shift_slots WHERE id = ?", Long.class, slotId);
    }

    /** 非同期のリスナーが何もしないことを確かめるため、しばらく状態が変わらないことを見る。 */
    private void quiet(Runnable assertion) {
        await().during(3, TimeUnit.SECONDS).atMost(8, TimeUnit.SECONDS).untilAsserted(assertion::run);
    }

    private void setShiftFlag(boolean enabled) {
        FeatureFlagEntity flag = featureFlagRepository.findByFlagKey("FEATURE_SHIFT_ENABLED").orElseThrow();
        flag.updateFlag(enabled, null);
        featureFlagRepository.save(flag);
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    private Map<String, Object> row(Long todoId) {
        return jdbcTemplate.queryForMap("SELECT status, cancel_reason FROM todos WHERE id = ?", todoId);
    }

    private List<Map<String, Object>> todoRows(Long slotId, Long userId) {
        return jdbcTemplate.queryForList(
                "SELECT id, status, cancel_reason FROM todos "
                        + "WHERE linked_shift_slot_id = ? AND scope_type = 'PERSONAL' AND scope_id = ?",
                slotId, userId);
    }

    private List<Long> recipients(String type, Long scheduleId) {
        return jdbcTemplate.queryForList(
                "SELECT user_id FROM notifications WHERE notification_type = ? "
                        + "AND source_type = 'SHIFT_SCHEDULE' AND source_id = ?",
                Long.class, type, scheduleId);
    }

    private String actionUrl(String type, Long scheduleId, Long userId) {
        return jdbcTemplate.queryForObject(
                "SELECT action_url FROM notifications WHERE notification_type = ? "
                        + "AND source_type = 'SHIFT_SCHEDULE' AND source_id = ? AND user_id = ?",
                String.class, type, scheduleId, userId);
    }

    private Long newSchedule(ShiftScheduleStatus status) {
        return transactionTemplate.execute(tx -> scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId).title("1214 シフト " + System.nanoTime())
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(DAY).endDate(DAY.plusDays(6))
                .status(status)
                .publishedAt(LocalDateTime.of(2026, 5, 20, 10, 0))
                .publishedBy(adminId)
                .createdBy(adminId).build()).getId());
    }

    private Long newSlot(Long scheduleId, LocalDate date, List<Long> assigned) {
        return transactionTemplate.execute(tx -> slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(scheduleId).slotDate(date)
                .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(12, 0))
                .endsNextDay(false)
                .requiredCount(5)
                .assignedUserIds(ShiftAssignedUserIds.serialize(assigned))
                .build()).getId());
    }

    private Long insertShiftTodo(Long slotId, Long userId, String status, String cancelReason) {
        jdbcTemplate.update(
                "INSERT INTO todos (scope_type, scope_id, milestone_locked, position, depth, "
                        + "title, status, cancel_reason, priority, linked_schedule_id, linked_shift_slot_id, "
                        + "progress_rate, progress_manual, created_by, sort_order, created_at, updated_at) "
                        + "VALUES ('PERSONAL', ?, 0, 0, 0, '1214 シフト勤務', ?, ?, 'MEDIUM', "
                        + "NULL, ?, 0, 0, ?, 0, NOW(), NOW())",
                userId, status, cancelReason, slotId, adminId);
        return jdbcTemplate.queryForObject(
                "SELECT id FROM todos WHERE linked_shift_slot_id = ? AND scope_id = ? AND scope_type = 'PERSONAL'",
                Long.class, slotId, userId);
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
        var columns = com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:ciphertext, :lookup, '1214', 'テスト', '1214 テスト', 'ACTIVE', 1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("ciphertext", columns.ciphertext()).setParameter("lookup", columns.lookup()).executeUpdate();
        em.flush();
        return com.mannschaft.app.support.test.MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
