package com.mannschaft.app.shift;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.api.ShiftBudgetPublicationRequestedEvent;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.event.ShiftPublishedEvent;
import com.mannschaft.app.shift.event.ShiftUnarchivedEvent;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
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
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261203-1211 PR-2 — シフト表のアーカイブ解除（ARCHIVED → PUBLISHED）の契約テスト（実 MySQL）。
 *
 * <p>マスター裁定: 解除できるのは期間終了（endDate）から 7 日以内だけ（自動アーカイブの定数と共有）・予算は計上し直す・
 * 解除の通知は出さない・変更申告は復元しない。ToDo は「アーカイブで取り消したもの」だけ、いまも担当で枠が終わって
 * いないものを OPEN に戻す。</p>
 *
 * <p>ToDo の再開は {@code AFTER_COMMIT} の非同期リスナー、予算の再計上は確実配信リスナーで動くため、クラスに
 * {@code @Transactional} を付けず、フィクスチャは {@link TransactionTemplate} で明示コミットし、到達は Awaitility で待つ
 * （前例 {@code ShiftTodoCancelReasonContractIT} / {@code ShiftManualArchiveConsumptionCancelIT}）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
// 予算機能フラグは src/test/resources/application-test.yml で true。@TestPropertySource を足すと別の構成キーになる。
@RecordApplicationEvents
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261203-1211 PR-2 シフト表のアーカイブ解除（実DB）")
class ShiftScheduleUnarchiveContractIT extends AbstractMySqlIntegrationTest {

    private static final ZoneId JST = com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE;
    private static final LocalDate TODAY = LocalDate.now(JST);
    private static final String UNARCHIVE = "/api/v1/shifts/schedules/{id}/unarchive";
    private static final String IMPACT = "/api/v1/shifts/schedules/{id}/status-impact";

    @Autowired private MockMvc mockMvc;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ApplicationEventPublisher eventPublisher;
    @Autowired private ApplicationEvents events;
    @Autowired private ShiftScheduleRepository scheduleRepository;
    @Autowired private ShiftSlotRepository slotRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @PersistenceContext private EntityManager em;

    private Long orgId;
    private Long teamId;
    private Long adminId;
    private Long memberId;
    private Long foreignAdminId;
    private Long aId;
    private Long bId;

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");
        String nonce = String.valueOf(System.nanoTime());
        transactionTemplate.executeWithoutResult(tx -> {
            orgId = insertOrganization("1211u 組織 " + nonce);
            teamId = insertTeam("1211u チーム " + nonce);
            Long otherTeamId = insertTeam("1211u 別チーム " + nonce);
            insertTeamOrgMembership(teamId, orgId);
            adminId = insertUser("1211u-admin-" + nonce + "@example.com");
            memberId = insertUser("1211u-member-" + nonce + "@example.com");
            foreignAdminId = insertUser("1211u-foreign-" + nonce + "@example.com");
            aId = insertUser("1211u-a-" + nonce + "@example.com");
            bId = insertUser("1211u-b-" + nonce + "@example.com");
            MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
            MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, aId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, bId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", otherTeamId, null);
            em.flush();
        });
        setAuth(adminId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1〜AC-6: エンドポイントの契約
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1 管理者が解除すると 200・PUBLISHED になり、generation が +1、公開日時・公開者は変わらない")
    void 管理者が解除するとPUBLISHEDになりgenerationが進む() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, true);
        Map<String, Object> before = scheduleRow(scheduleId);

        mockMvc.perform(post(UNARCHIVE, scheduleId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status.status").value("PUBLISHED"));

        Map<String, Object> after = scheduleRow(scheduleId);
        assertThat(after.get("status")).isEqualTo("PUBLISHED");
        assertThat(((Number) after.get("publication_generation")).longValue())
                .isEqualTo(((Number) before.get("publication_generation")).longValue() + 1);
        assertThat(after.get("published_at")).as("最初の公開日時を残す").isEqualTo(before.get("published_at"));
        assertThat(after.get("published_by")).isEqualTo(before.get("published_by"));
        assertThat(events.stream(ShiftUnarchivedEvent.class)
                .filter(e -> scheduleId.equals(e.getScheduleId())).count()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-2 他チームの管理者は 404（SHIFT_001）で、シフト表は変わらない")
    void 他チームは404() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, true);
        Map<String, Object> before = scheduleRow(scheduleId);
        setAuth(foreignAdminId);

        mockMvc.perform(post(UNARCHIVE, scheduleId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("SHIFT_001"));

        assertThat(scheduleRow(scheduleId)).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-3 管理者でないメンバーは 403 で、シフト表は変わらない")
    void 管理者でなければ403() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, true);
        Map<String, Object> before = scheduleRow(scheduleId);
        setAuth(memberId);

        mockMvc.perform(post(UNARCHIVE, scheduleId)).andExpect(status().isForbidden());

        assertThat(scheduleRow(scheduleId)).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-4 ARCHIVED でないシフト表は 409（SHIFT_012）で、変わらない")
    void ARCHIVEDでなければ409() throws Exception {
        for (ShiftScheduleStatus state : List.of(ShiftScheduleStatus.PUBLISHED, ShiftScheduleStatus.ADJUSTING,
                ShiftScheduleStatus.DRAFT)) {
            Long scheduleId = newSchedule(state, TODAY, state == ShiftScheduleStatus.PUBLISHED);
            Map<String, Object> before = scheduleRow(scheduleId);

            mockMvc.perform(post(UNARCHIVE, scheduleId))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_012"));

            assertThat(scheduleRow(scheduleId)).as(state.name()).isEqualTo(before);
        }
    }

    @Test
    @DisplayName("AC-5 期間終了から 7 日以内（境界の日を含む）は解除でき、8 日以上前なら 409（SHIFT_051）")
    void 期限は終了から7日以内で境界の日を含む() throws Exception {
        Long onBoundary = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY.minusDays(7), true);
        mockMvc.perform(post(UNARCHIVE, onBoundary))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status.status").value("PUBLISHED"));

        Long pastBoundary = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY.minusDays(8), true);
        Map<String, Object> before = scheduleRow(pastBoundary);
        mockMvc.perform(post(UNARCHIVE, pastBoundary))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SHIFT_051"));
        assertThat(scheduleRow(pastBoundary)).as("期限切れは変わらない").isEqualTo(before);
    }

    @Test
    @DisplayName("AC-6 一度も公開されていない（publishedAt が NULL）ARCHIVED は 409（SHIFT_052）")
    void 一度も公開されていなければ409() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, false);
        Map<String, Object> before = scheduleRow(scheduleId);

        mockMvc.perform(post(UNARCHIVE, scheduleId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SHIFT_052"));

        assertThat(scheduleRow(scheduleId)).isEqualTo(before);
    }

    @Test
    @DisplayName("予算連動日の割当者に時給が無ければ 400（SHIFT_047）で、シフト表は ARCHIVED のまま")
    void 時給が無ければ400() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, true);
        newSlot(scheduleId, TODAY.plusDays(2), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId));
        newAllocation(TODAY.minusDays(30), TODAY.plusDays(60));
        Map<String, Object> before = scheduleRow(scheduleId);

        mockMvc.perform(post(UNARCHIVE, scheduleId))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("SHIFT_047"));

        assertThat(scheduleRow(scheduleId)).isEqualTo(before);
    }

    @Test
    @DisplayName("アーカイブ解除は専用 API だけ。汎用の遷移 API で ARCHIVED → PUBLISHED はできない（409 SHIFT_012）")
    void 汎用遷移APIでは解除できない() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, true);
        Map<String, Object> before = scheduleRow(scheduleId);

        mockMvc.perform(post("/api/v1/shifts/schedules/{id}/transition", scheduleId).param("status", "PUBLISHED"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SHIFT_012"));

        assertThat(scheduleRow(scheduleId)).isEqualTo(before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-7〜AC-10: ToDo の再開
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-7 アーカイブで取り消した ToDo は OPEN に戻り、理由は NULL になる")
    void アーカイブで取り消したToDoはOPENに戻る() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, true);
        Long slot = newSlot(scheduleId, TODAY.plusDays(2), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId, bId));
        Long todoA = insertCancelledTodo(slot, aId, "SHIFT_ARCHIVED");
        Long todoB = insertCancelledTodo(slot, bId, "SHIFT_ARCHIVED");

        mockMvc.perform(post(UNARCHIVE, scheduleId)).andExpect(status().isOk());

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(todo(todoA)).containsEntry("status", "OPEN").containsEntry("cancel_reason", null);
            assertThat(todo(todoB)).containsEntry("status", "OPEN").containsEntry("cancel_reason", null);
        });
    }

    @Test
    @DisplayName("AC-8 SHIFT_UNASSIGNED で取り消したもの・本人が取り消したもの（理由 NULL）は戻らない")
    void システムの別理由と本人の取消は戻らない() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, true);
        Long slot = newSlot(scheduleId, TODAY.plusDays(2), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId, bId));
        Long unassigned = insertCancelledTodo(slot, aId, "SHIFT_UNASSIGNED");
        Long byUser = insertCancelledTodo(slot, bId, null);
        // 戻る対照（同じ解除の中で、戻るものと戻らないものを区別していることを示す）
        Long otherSlot = newSlot(scheduleId, TODAY.plusDays(3), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId));
        Long control = insertCancelledTodo(otherSlot, aId, "SHIFT_ARCHIVED");

        mockMvc.perform(post(UNARCHIVE, scheduleId)).andExpect(status().isOk());

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(todo(control)).containsEntry("status", "OPEN"));
        assertThat(todo(unassigned)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", "SHIFT_UNASSIGNED");
        assertThat(todo(byUser)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", null);
    }

    @Test
    @DisplayName("AC-9 割当から外れた人の ToDo は戻らない（いまも割当にいる人だけ戻る）")
    void 割当から外れた人のToDoは戻らない() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, true);
        // 枠の割当は a だけ。b はアーカイブの後に外された
        Long slot = newSlot(scheduleId, TODAY.plusDays(2), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId));
        Long stillAssigned = insertCancelledTodo(slot, aId, "SHIFT_ARCHIVED");
        Long removed = insertCancelledTodo(slot, bId, "SHIFT_ARCHIVED");

        mockMvc.perform(post(UNARCHIVE, scheduleId)).andExpect(status().isOk());

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(todo(stillAssigned)).containsEntry("status", "OPEN"));
        assertThat(todo(removed)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", "SHIFT_ARCHIVED");
    }

    @Test
    @DisplayName("AC-10 終わった枠（JST の終了時刻を過ぎた枠）の ToDo は戻らない。日跨ぎ枠は翌日の終了時刻で判定する")
    void 終わった枠のToDoは戻らない() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, true);
        Long endedSlot = newSlot(scheduleId, TODAY.minusDays(2), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId));
        Long ended = insertCancelledTodo(endedSlot, aId, "SHIFT_ARCHIVED");
        // 前日開始・翌日（=今日）の 00:00 終了の日跨ぎ枠。終了時刻は今日の 00:00 で、すでに終わっている
        Long overnightSlot = newOvernightSlot(scheduleId, TODAY.minusDays(1), List.of(aId));
        Long overnightEnded = insertCancelledTodo(overnightSlot, aId, "SHIFT_ARCHIVED");
        Long futureSlot = newSlot(scheduleId, TODAY.plusDays(2), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId));
        Long future = insertCancelledTodo(futureSlot, aId, "SHIFT_ARCHIVED");

        mockMvc.perform(post(UNARCHIVE, scheduleId)).andExpect(status().isOk());

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(todo(future)).containsEntry("status", "OPEN"));
        assertThat(todo(ended)).containsEntry("status", "CANCELLED").containsEntry("cancel_reason", "SHIFT_ARCHIVED");
        assertThat(todo(overnightEnded)).containsEntry("status", "CANCELLED")
                .containsEntry("cancel_reason", "SHIFT_ARCHIVED");
    }

    @Test
    @DisplayName("論理削除済みの ToDo・論理削除済みの枠の ToDo は戻らない")
    void 論理削除済みは戻らない() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, true);
        Long slot = newSlot(scheduleId, TODAY.plusDays(2), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId, bId));
        Long deletedTodo = insertCancelledTodo(slot, aId, "SHIFT_ARCHIVED");
        jdbcTemplate.update("UPDATE todos SET deleted_at = NOW() WHERE id = ?", deletedTodo);
        Long deletedSlot = newSlot(scheduleId, TODAY.plusDays(3), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId));
        Long ofDeletedSlot = insertCancelledTodo(deletedSlot, aId, "SHIFT_ARCHIVED");
        jdbcTemplate.update("UPDATE shift_slots SET deleted_at = NOW() WHERE id = ?", deletedSlot);
        Long control = insertCancelledTodo(slot, bId, "SHIFT_ARCHIVED");

        mockMvc.perform(post(UNARCHIVE, scheduleId)).andExpect(status().isOk());

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(todo(control)).containsEntry("status", "OPEN"));
        assertThat(todo(deletedTodo)).containsEntry("status", "CANCELLED");
        assertThat(todo(ofDeletedSlot)).containsEntry("status", "CANCELLED");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-11: 予算の再計上
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-11 アーカイブで取り消された予算消化が解除で計上し直され、同じイベントが重複しても二重にならない")
    void 予算が計上し直され二重にならない() throws Exception {
        LocalDate day = TODAY.plusDays(2);
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, TODAY, true);
        Long slot = newSlot(scheduleId, day, LocalTime.of(9, 0), LocalTime.of(17, 0), List.of(aId, bId));
        Long allocationId = newAllocation(TODAY.minusDays(30), TODAY.plusDays(60));
        newHourlyRate(aId, new BigDecimal("1000"));
        newHourlyRate(bId, new BigDecimal("2000"));
        // 公開時の計上（世代 = 現在の公開世代）が済んでいる状態
        long generation = ((Number) scheduleRow(scheduleId).get("publication_generation")).longValue();
        insertPlanned(allocationId, scheduleId, slot, day, aId, generation, "1000.00", "8.00");
        insertPlanned(allocationId, scheduleId, slot, day, bId, generation, "2000.00", "8.00");
        jdbcTemplate.update("UPDATE shift_budget_allocations SET consumed_amount = 24000.00 WHERE id = ?", allocationId);

        // アーカイブ（実 API）→ 消化が取り消される
        mockMvc.perform(post("/api/v1/shifts/schedules/{id}/transition", scheduleId).param("status", "ARCHIVED"))
                .andExpect(status().isOk());
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(consumed(allocationId)).isEqualByComparingTo("0.00"));

        // アーカイブ解除 → 計上し直される（新しい世代で PLANNED が 2 件・合計 24000）
        mockMvc.perform(post(UNARCHIVE, scheduleId)).andExpect(status().isOk());
        long newGeneration = generation + 1;
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() -> {
            assertThat(consumed(allocationId)).isEqualByComparingTo("24000.00");
            assertThat(plannedCount(slot, newGeneration)).isEqualTo(2);
        });

        // 実 API が発行した予算イベントを、同じ実行 ID のまま再配信する
        var request = events.stream(ShiftBudgetPublicationRequestedEvent.class)
                .filter(event -> scheduleId.equals(event.scheduleId()) && event.publicationGenerationId() == newGeneration)
                .findFirst().orElseThrow();
        awaitBudgetPublicationCompleted(request.executionId());
        var duplicate = new ShiftBudgetPublicationRequestedEvent(request.executionId(), request.scheduleId(),
                request.teamId(), request.publicationGenerationId(), request.triggeredByUserId(), request.occurredAtInstant());
        transactionTemplate.executeWithoutResult(tx -> eventPublisher.publishEvent(duplicate));
        awaitBudgetPublicationCompleted(request.executionId());
        assertThat(consumed(allocationId)).as("二重計上しない").isEqualByComparingTo("24000.00");
        assertThat(plannedCount(slot, newGeneration)).isEqualTo(2);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-12: 影響件数の照会
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-12 status-impact（ARCHIVE）の取消件数は、実際にアーカイブで取り消された件数と一致する")
    void 影響件数のARCHIVEは実行結果と一致する() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.PUBLISHED, TODAY, true);
        Long slot = newSlot(scheduleId, TODAY.plusDays(2), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId, bId));
        insertTodo(slot, aId, "OPEN", null);
        insertTodo(slot, bId, "IN_PROGRESS", null);
        Long otherSlot = newSlot(scheduleId, TODAY.plusDays(3), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId));
        insertTodo(otherSlot, aId, "COMPLETED", null);

        mockMvc.perform(get(IMPACT, scheduleId).param("action", "ARCHIVE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.action").value("ARCHIVE"))
                .andExpect(jsonPath("$.data.todoCancelCount").value(2))
                .andExpect(jsonPath("$.data.todoReopenCount").value(0));

        mockMvc.perform(post("/api/v1/shifts/schedules/{id}/transition", scheduleId).param("status", "ARCHIVED"))
                .andExpect(status().isOk());
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(countCancelled(slot, otherSlot)).isEqualTo(2));
    }

    @Test
    @DisplayName("AC-12 status-impact（UNARCHIVE）の再開件数は、実際に解除で再開された件数と一致する（戻らないものは数えない）")
    void 影響件数のUNARCHIVEは実行結果と一致する() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, true);
        Long slot = newSlot(scheduleId, TODAY.plusDays(2), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId, bId));
        insertCancelledTodo(slot, aId, "SHIFT_ARCHIVED");
        insertCancelledTodo(slot, bId, "SHIFT_ARCHIVED");
        Long endedSlot = newSlot(scheduleId, TODAY.minusDays(2), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId));
        insertCancelledTodo(endedSlot, aId, "SHIFT_ARCHIVED");
        Long removedSlot = newSlot(scheduleId, TODAY.plusDays(4), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId));
        insertCancelledTodo(removedSlot, bId, "SHIFT_ARCHIVED");
        insertCancelledTodo(removedSlot, aId, "SHIFT_UNASSIGNED");

        mockMvc.perform(get(IMPACT, scheduleId).param("action", "UNARCHIVE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.action").value("UNARCHIVE"))
                .andExpect(jsonPath("$.data.todoCancelCount").value(0))
                .andExpect(jsonPath("$.data.todoReopenCount").value(2));

        mockMvc.perform(post(UNARCHIVE, scheduleId)).andExpect(status().isOk());
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM todos t JOIN shift_slots sl ON sl.id = t.linked_shift_slot_id "
                                + "WHERE sl.schedule_id = ? AND t.status = 'OPEN'", Integer.class, scheduleId))
                        .isEqualTo(2));
    }

    @Test
    @DisplayName("status-impact は解除と同じ権限（他チーム 404・非管理者 403）で、action が不正なら 400、状態に合わない action は 409")
    void 影響件数の権限と入力() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, true);

        setAuth(foreignAdminId);
        mockMvc.perform(get(IMPACT, scheduleId).param("action", "UNARCHIVE")).andExpect(status().isNotFound());
        setAuth(memberId);
        mockMvc.perform(get(IMPACT, scheduleId).param("action", "UNARCHIVE")).andExpect(status().isForbidden());
        setAuth(adminId);
        mockMvc.perform(get(IMPACT, scheduleId).param("action", "NOPE")).andExpect(status().isBadRequest());
        mockMvc.perform(get(IMPACT, scheduleId).param("action", "ARCHIVE"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SHIFT_012"));
    }

    @Test
    @DisplayName("CMP-260905-1630: 一度も公開されていない ARCHIVED（未公開）の status-impact は、非管理者メンバーには action に依らず不在と同じ 404（SHIFT_001）。管理者は従来どおり")
    void 未公開ARCHIVEDの影響件数は非管理者に404() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, false);

        setAuth(memberId);
        for (String action : new String[]{"UNARCHIVE", "ARCHIVE", "NOPE"}) {
            mockMvc.perform(get(IMPACT, scheduleId).param("action", action))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }
        setAuth(adminId);
        mockMvc.perform(get(IMPACT, scheduleId).param("action", "UNARCHIVE")).andExpect(status().isOk());
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-13: 通知を出さない
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-13 解除では公開通知を出さない（ShiftPublishedEvent を発行せず、通知の fan-out ジョブも積まない）")
    void 解除の通知は出ない() throws Exception {
        Long scheduleId = newSchedule(ShiftScheduleStatus.ARCHIVED, TODAY, true);
        Long slot = newSlot(scheduleId, TODAY.plusDays(2), LocalTime.of(9, 0), LocalTime.of(12, 0), List.of(aId));
        Long todo = insertCancelledTodo(slot, aId, "SHIFT_ARCHIVED");

        mockMvc.perform(post(UNARCHIVE, scheduleId)).andExpect(status().isOk());
        // 非同期の後処理（ToDo 再開）まで終わってから観測する
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(todo(todo)).containsEntry("status", "OPEN"));
        Thread.sleep(1000);

        assertThat(events.stream(ShiftPublishedEvent.class)
                .filter(e -> scheduleId.equals(e.getScheduleId())).count()).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM notification_fanout_jobs WHERE source_type = 'SHIFT_SCHEDULE' AND source_id = ?",
                Integer.class, scheduleId)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE user_id IN (?, ?, ?)",
                Integer.class, aId, bId, memberId)).isZero();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private void awaitBudgetPublicationCompleted(UUID executionId) {
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(jdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM event_publication
                         WHERE listener_id = 'shiftbudget-publication-request'
                           AND JSON_UNQUOTE(JSON_EXTRACT(serialized_event, '$.executionId')) = ?
                        """, Long.class, executionId.toString())).isZero());
    }

    private Map<String, Object> scheduleRow(Long scheduleId) {
        return jdbcTemplate.queryForMap("SELECT status, version, published_at, published_by, publication_generation, "
                + "updated_at FROM shift_schedules WHERE id = ?", scheduleId);
    }

    private Map<String, Object> todo(Long todoId) {
        return jdbcTemplate.queryForMap("SELECT status, cancel_reason FROM todos WHERE id = ?", todoId);
    }

    private int countCancelled(Long... slotIds) {
        int n = 0;
        for (Long slotId : slotIds) {
            n += jdbcTemplate.queryForObject("SELECT COUNT(*) FROM todos WHERE linked_shift_slot_id = ? "
                    + "AND status = 'CANCELLED' AND cancel_reason = 'SHIFT_ARCHIVED'", Integer.class, slotId);
        }
        return n;
    }

    private BigDecimal consumed(Long allocationId) {
        return jdbcTemplate.queryForObject(
                "SELECT consumed_amount FROM shift_budget_allocations WHERE id = ?", BigDecimal.class, allocationId);
    }

    private int plannedCount(Long slotId, long generation) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM shift_budget_consumptions WHERE slot_id = ? "
                + "AND status = 'PLANNED' AND publication_generation = ? AND deleted_at IS NULL",
                Integer.class, slotId, generation);
    }

    private Long newSchedule(ShiftScheduleStatus status, LocalDate endDate, boolean published) {
        return transactionTemplate.execute(tx -> scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId).title("1211u シフト " + System.nanoTime())
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(endDate.minusDays(6)).endDate(endDate)
                .status(status)
                .publishedAt(published ? LocalDateTime.of(2026, 5, 20, 10, 0) : null)
                .publishedBy(published ? adminId : null)
                .publicationGeneration(published ? 3L : 0L)
                .createdBy(adminId).build()).getId());
    }

    private Long newSlot(Long scheduleId, LocalDate date, LocalTime start, LocalTime end, List<Long> assigned) {
        return transactionTemplate.execute(tx -> slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(scheduleId).slotDate(date)
                .startTime(start).endTime(end).endsNextDay(false)
                .requiredCount(5)
                .assignedUserIds(ShiftAssignedUserIds.serialize(assigned))
                .build()).getId());
    }

    /** 勤務日の 22:00 開始・翌日 00:00 終了の日跨ぎ枠。 */
    private Long newOvernightSlot(Long scheduleId, LocalDate date, List<Long> assigned) {
        return transactionTemplate.execute(tx -> slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(scheduleId).slotDate(date)
                .startTime(LocalTime.of(22, 0)).endTime(LocalTime.of(0, 0)).endsNextDay(true)
                .requiredCount(5)
                .assignedUserIds(ShiftAssignedUserIds.serialize(assigned))
                .build()).getId());
    }

    private Long insertCancelledTodo(Long slotId, Long userId, String cancelReason) {
        return insertTodo(slotId, userId, "CANCELLED", cancelReason);
    }

    private Long insertTodo(Long slotId, Long userId, String status, String cancelReason) {
        jdbcTemplate.update(
                "INSERT INTO todos (scope_type, scope_id, milestone_locked, position, depth, "
                        + "title, status, cancel_reason, priority, linked_schedule_id, linked_shift_slot_id, "
                        + "progress_rate, progress_manual, created_by, sort_order, created_at, updated_at) "
                        + "VALUES ('PERSONAL', ?, 0, 0, 0, '1211u シフト勤務', ?, ?, 'MEDIUM', "
                        + "NULL, ?, 0, 0, ?, 0, NOW(), NOW())",
                userId, status, cancelReason, slotId, adminId);
        return jdbcTemplate.queryForObject(
                "SELECT id FROM todos WHERE linked_shift_slot_id = ? AND scope_id = ? AND scope_type = 'PERSONAL' "
                        + "ORDER BY id DESC LIMIT 1", Long.class, slotId, userId);
    }

    private Long newAllocation(LocalDate from, LocalDate to) {
        return jdbcTemplate.execute((java.sql.Connection con) -> {
            try (var ps = con.prepareStatement(
                    "INSERT INTO shift_budget_allocations (organization_id, team_id, fiscal_year_id, budget_category_id, "
                            + "period_start, period_end, allocated_amount, consumed_amount, confirmed_amount, currency, "
                            + "created_by, version, created_at, updated_at) "
                            + "VALUES (?, ?, 9001, 9002, ?, ?, 500000.00, 0.00, 0.00, 'JPY', ?, 0, NOW(), NOW())",
                    java.sql.Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, orgId);
                ps.setLong(2, teamId);
                ps.setDate(3, java.sql.Date.valueOf(from));
                ps.setDate(4, java.sql.Date.valueOf(to));
                ps.setLong(5, adminId);
                ps.executeUpdate();
                try (var rs = ps.getGeneratedKeys()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }

    private void newHourlyRate(Long userId, BigDecimal rate) {
        jdbcTemplate.update("INSERT INTO shift_hourly_rates (user_id, team_id, hourly_rate, effective_from, "
                + "created_at, updated_at) VALUES (?, ?, ?, ?, NOW(), NOW())",
                userId, teamId, rate, TODAY.minusDays(365));
    }

    /**
     * 公開時に計上済みの PLANNED 消化行を直接置く。{@code work_date} は勤務日（枠の {@code slot_date}）で NOT NULL
     * （CMP-260909-2152 #4615 の V287.20261119175107〜175111）。締めの印 {@code close_event_id} は付けない（締め前の行）。
     */
    private void insertPlanned(Long allocationId, Long scheduleId, Long slotId, LocalDate workDate, Long userId,
                               long generation, String rate, String hours) {
        BigDecimal amount = new BigDecimal(rate).multiply(new BigDecimal(hours));
        jdbcTemplate.update("INSERT INTO shift_budget_consumptions (allocation_id, shift_id, slot_id, work_date, user_id, "
                + "publication_generation, hourly_rate_snapshot, hours, amount, currency, status, recorded_at, "
                + "created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'JPY', 'PLANNED', NOW(), NOW(), NOW())",
                allocationId, scheduleId, slotId, java.sql.Date.valueOf(workDate), userId, generation, rate, hours, amount);
    }

    private Long insertOrganization(String name) {
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                        + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        em.flush();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private void insertTeamOrgMembership(Long team, Long org) {
        em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                        + "VALUES (:tid, :oid, 'ACTIVE', NOW(), NOW())")
                .setParameter("tid", team).setParameter("oid", org).executeUpdate();
        em.flush();
    }

    private Long insertTeam(String name) {
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        em.flush();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private Long insertUser(String email) {
        var columns = com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, "
                        + "online_visibility, dm_receive_from, encryption_key_version, "
                        + "locale, timezone, reporting_restricted, follow_list_visibility, "
                        + "care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:ciphertext, :lookup, '1211u', 'テスト', '1211u テスト', 'ACTIVE', 1, 1, 1, "
                        + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("ciphertext", columns.ciphertext()).setParameter("lookup", columns.lookup()).executeUpdate();
        em.flush();
        return com.mannschaft.app.support.test.MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
