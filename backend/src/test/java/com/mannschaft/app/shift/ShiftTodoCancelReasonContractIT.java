package com.mannschaft.app.shift;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.event.ShiftArchivedEvent;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.todo.dto.TodoStatusChangeRequest;
import com.mannschaft.app.todo.service.ShiftScheduleTodoArchiveService;
import com.mannschaft.app.todo.service.ShiftSlotTodoCancelService;
import com.mannschaft.app.todo.service.TodoStatusService;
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
 * CMP-261203-1211 PR-1 — ToDo の「システムによる取消の理由」（{@code todos.cancel_reason}）の契約テスト（実 MySQL）。
 *
 * <ul>
 *   <li>シフト表のアーカイブで取り消した ToDo は {@code SHIFT_ARCHIVED}</li>
 *   <li>割当解除（実行時の後始末・整合バッチ）で取り消した ToDo は {@code SHIFT_UNASSIGNED}</li>
 *   <li>本人が取り消した ToDo は NULL</li>
 *   <li>アーカイブの取消は、シフト表がまだ ARCHIVED のときだけ取り消す（PR-2 のアーカイブ解除との競合対策）</li>
 *   <li>完了済み・論理削除済みは触らない</li>
 * </ul>
 *
 * <p>アーカイブの取消は {@code @Async("event-pool")} + {@code AFTER_COMMIT} のリスナーで動くため、クラスに
 * {@code @Transactional} を付けず、フィクスチャは {@link TransactionTemplate} で明示コミットし、到達は Awaitility で待つ
 * （前例 {@code ShiftPublishTodoCreationContractIT}）。構成キーを増やさない（CMP-261111-0508 番人）ため
 * {@code @TestPropertySource} / {@code @MockitoBean} / {@code @MockitoSpyBean} は使わない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261203-1211: ToDo のシステム取消の理由（実DB）")
class ShiftTodoCancelReasonContractIT extends AbstractMySqlIntegrationTest {

    private static final ZoneId JST = ZoneId.of("Asia/Tokyo");
    /** 勤務日。実行日に依らず常に未来にする。 */
    private static final LocalDate DAY = LocalDate.now(JST).plusDays(30);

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
    private ShiftScheduleTodoArchiveService archiveService;
    @Autowired
    private ShiftSlotTodoCancelService slotTodoCancelService;
    @Autowired
    private TodoStatusService todoStatusService;
    @PersistenceContext
    private EntityManager em;

    private Long teamId;
    private Long adminId;
    private Long aId;
    private Long bId;

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");
        String nonce = String.valueOf(System.nanoTime());
        transactionTemplate.executeWithoutResult(tx -> {
            teamId = insertTeam("1211 チーム " + nonce);
            adminId = insertUser("1211-admin-" + nonce + "@example.com");
            aId = insertUser("1211-a-" + nonce + "@example.com");
            bId = insertUser("1211-b-" + nonce + "@example.com");
            em.flush();
        });
    }

    @AfterEach
    void tearDown() {
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    @Test
    @DisplayName("アーカイブ: OPEN / IN_PROGRESS は CANCELLED・理由 SHIFT_ARCHIVED。完了済み・論理削除済みは触らない")
    void アーカイブで取り消したToDoは理由SHIFT_ARCHIVED() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED);
        Long slot = newSlot(scheduleId, List.of(aId, bId));
        Long open = insertShiftTodo(slot, aId, "OPEN");
        Long inProgress = insertShiftTodo(slot, bId, "IN_PROGRESS");
        Long otherSlot = newSlot(scheduleId, List.of(aId, bId));
        Long done = insertShiftTodo(otherSlot, aId, "COMPLETED");
        Long deleted = insertShiftTodo(otherSlot, bId, "OPEN");
        jdbcTemplate.update("UPDATE todos SET deleted_at = NOW() WHERE id = ?", deleted);

        archive(scheduleId);

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(row(open)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", "SHIFT_ARCHIVED");
            assertThat(row(inProgress)).containsEntry("status", "CANCELLED")
                    .containsEntry("cancel_reason", "SHIFT_ARCHIVED");
        });
        assertThat(row(done)).as("完了済みは触らない")
                .containsEntry("status", "COMPLETED").containsEntry("cancel_reason", null);
        assertThat(row(deleted)).as("論理削除済みは触らない")
                .containsEntry("status", "OPEN").containsEntry("cancel_reason", null);
    }

    @Test
    @DisplayName("アーカイブの取消は、シフト表が ARCHIVED でない（PUBLISHED に戻っている）なら 0 件で、ToDo は OPEN のまま")
    void シフト表がARCHIVEDでなければ取り消さない() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, List.of(aId));
        Long open = insertShiftTodo(slot, aId, "OPEN");

        int cancelled = archiveService.cancelForArchivedSchedule(scheduleId);

        assertThat(cancelled).isZero();
        assertThat(row(open)).containsEntry("status", "OPEN").containsEntry("cancel_reason", null);
    }

    @Test
    @DisplayName("割当解除（実行時の後始末）で取り消した ToDo は理由 SHIFT_UNASSIGNED")
    void 割当解除で取り消したToDoは理由SHIFT_UNASSIGNED() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, List.of(bId));
        Long removed = insertShiftTodo(slot, aId, "OPEN");
        Long kept = insertShiftTodo(slot, bId, "OPEN");

        int cancelled = slotTodoCancelService.cancelPersonalTodosForUnassignedUsers(slot, List.of(aId));

        assertThat(cancelled).isEqualTo(1);
        assertThat(row(removed)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", "SHIFT_UNASSIGNED");
        assertThat(row(kept)).containsEntry("status", "OPEN").containsEntry("cancel_reason", null);
    }

    @Test
    @DisplayName("割当解除（整合バッチ）で取り消した ToDo も理由 SHIFT_UNASSIGNED")
    void 整合バッチで取り消したToDoは理由SHIFT_UNASSIGNED() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED);
        Long slot = newSlot(scheduleId, List.of(bId));
        Long removed = insertShiftTodo(slot, aId, "IN_PROGRESS");

        // 1 回の上限があり、共有 DB の他テストの残骸を先に処理することがある。取り消されるまで繰り返す（冪等）。
        for (int i = 0; i < 8 && "IN_PROGRESS".equals(row(removed).get("status")); i++) {
            slotTodoCancelService.cancelTodosOfUnassignedUsers(100);
        }

        assertThat(row(removed)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", "SHIFT_UNASSIGNED");
    }

    @Test
    @DisplayName("本人が取り消した ToDo は理由 NULL。その後にアーカイブしても NULL のまま")
    void 本人が取り消したToDoは理由NULL() {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED);
        Long slot = newSlot(scheduleId, List.of(aId, bId));
        Long byUser = insertShiftTodo(slot, aId, "OPEN");
        Long bySystem = insertShiftTodo(slot, bId, "OPEN");

        todoStatusService.changeStatus(byUser, new TodoStatusChangeRequest("CANCELLED", null), aId);
        assertThat(row(byUser)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", null);

        archive(scheduleId);

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(row(bySystem)).containsEntry("cancel_reason", "SHIFT_ARCHIVED"));
        assertThat(row(byUser)).as("本人の取消はアーカイブで上書きしない")
                .containsEntry("status", "CANCELLED").containsEntry("cancel_reason", null);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void archive(Long scheduleId) {
        transactionTemplate.executeWithoutResult(tx -> eventPublisher.publishEvent(
                new ShiftArchivedEvent(scheduleId, teamId, adminId)));
    }

    private Map<String, Object> row(Long todoId) {
        return jdbcTemplate.queryForMap("SELECT status, cancel_reason FROM todos WHERE id = ?", todoId);
    }

    private Long newSchedule(ShiftScheduleStatus status) {
        return transactionTemplate.execute(tx -> scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId).title("1211 シフト " + System.nanoTime())
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(DAY).endDate(DAY.plusDays(6))
                .status(status)
                .publishedAt(LocalDateTime.of(2026, 5, 20, 10, 0))
                .publishedBy(adminId)
                .createdBy(adminId).build()).getId());
    }

    private Long newSlot(Long scheduleId, List<Long> assigned) {
        return transactionTemplate.execute(tx -> slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(scheduleId).slotDate(DAY)
                .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(12, 0))
                .endsNextDay(false)
                .requiredCount(5)
                .assignedUserIds(ShiftAssignedUserIds.serialize(assigned))
                .build()).getId());
    }

    private Long insertShiftTodo(Long slotId, Long userId, String status) {
        jdbcTemplate.update(
                "INSERT INTO todos (scope_type, scope_id, milestone_locked, position, depth, "
                        + "title, status, priority, linked_schedule_id, linked_shift_slot_id, "
                        + "progress_rate, progress_manual, created_by, sort_order, created_at, updated_at) "
                        + "VALUES ('PERSONAL', ?, 0, 0, 0, '1211 シフト勤務', ?, 'MEDIUM', "
                        + "NULL, ?, 0, 0, ?, 0, NOW(), NOW())",
                userId, status, slotId, adminId);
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
                                + "VALUES (:ciphertext, :lookup, '1211', 'テスト', '1211 テスト', 'ACTIVE', 1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("ciphertext", columns.ciphertext()).setParameter("lookup", columns.lookup()).executeUpdate();
        em.flush();
        return com.mannschaft.app.support.test.MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
