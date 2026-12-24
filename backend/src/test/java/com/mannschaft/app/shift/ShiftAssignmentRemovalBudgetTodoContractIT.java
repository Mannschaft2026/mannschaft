package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.entity.ShiftSwapRequestEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.repository.ShiftSwapRequestRepository;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetProperties;
import com.mannschaft.app.shiftbudget.batch.ShiftBudgetConsumptionReconcileBatchService;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261125-2115 AC-38・AC-36（マスター裁定 R4）— 実行時の割当解除で、PLANNED の予算消化が取り消され、個人 ToDo が
 * CANCELLED になることの契約テスト（試練 / red 先行）。
 *
 * <p>是正前: 割当を外しても PLANNED 消化は残り（{@code ShiftBudgetCancelReason.USER_UNASSIGNED} は定義だけで未使用）、
 * 公開時に自動作成された個人 ToDo も OPEN のまま残る。割当解除の入口 4 つ（E1 差分割当の remove・E2 枠間移動の移動元・
 * E3 枠更新の置換で外れた人・E6 交代承認の旧担当）すべてで、{@code ShiftBudgetConsumptionService} 経由の取消
 * （{@code consumed_amount} 減算＋監査ログ。{@code cancel_reason=USER_UNASSIGNED}）と、ToDo ドメインの Service 経由の
 * CANCELLED（OPEN / IN_PROGRESS のみ）を行う。CONFIRMED（月次締め済み）は触らない。</p>
 *
 * <h2>クラスに {@code @Transactional} を付けない理由</h2>
 * <p>取消は別トランザクション（REQUIRES_NEW・AFTER_COMMIT のいずれでも）で走りうる。テスト全体を包むと、コミット前の
 * フィクスチャが別トランザクションから見えず偽の結果になる。フィクスチャは {@link TransactionTemplate} で明示コミットし、
 * 検証は {@link JdbcTemplate} で読む（金型: {@code ShiftManualArchiveConsumptionCancelIT}）。取消が非同期でも通るよう、
 * 到達待ちは Awaitility で行う。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261125-2115 AC-38/36: 実行時の割当解除による予算消化取消・ToDo取消（実DB）")
class ShiftAssignmentRemovalBudgetTodoContractIT extends AbstractMySqlIntegrationTest {

    private static final BigDecimal AMOUNT = new BigDecimal("10000.00");
    private static final BigDecimal CONFIRMED_AMOUNT = new BigDecimal("5000.00");
    private static final LocalDate DAY = LocalDate.now(java.time.ZoneId.of("Asia/Tokyo")).plusDays(30);

    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private MockMvc mockMvc;
    // 構成キーを増やさないため @TestPropertySource は使わず実行時にフラグを立てる（CMP-261111-0508 番人）
    @Autowired
    private ShiftBudgetProperties budgetProperties;
    private boolean oldBudgetEnabled;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private ShiftScheduleRepository scheduleRepository;
    @Autowired
    private ShiftSlotRepository slotRepository;
    @Autowired
    private ShiftSwapRequestRepository swapRepository;
    @Autowired
    private ShiftBudgetAllocationRepository allocationRepository;
    @Autowired
    private ShiftBudgetConsumptionRepository consumptionRepository;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private ShiftBudgetConsumptionReconcileBatchService reconcileBatchService;
    @Autowired
    private CacheManager cacheManager;
    @PersistenceContext
    private EntityManager em;

    private Long orgId;
    private Long teamId;
    private Long adminId;
    private Long aId;
    private Long bId;
    private Long cId;
    private Long scheduleId;
    private Long slotX;     // 09-12 に a, b
    private Long slotY;     // 13-17 空き
    private Long slotZ;     // 18-21 に a（a の CONFIRMED 消化つき）
    private Long allocationId;
    private Long consumptionXa;
    private Long consumptionXb;
    private Long consumptionZa;
    private Long todoXa;
    private Long todoXb;

    @BeforeEach
    void setUp() {
        oldBudgetEnabled = budgetProperties.isEnabled();
        budgetProperties.setEnabled(true);
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");
        String nonce = String.valueOf(System.nanoTime());
        transactionTemplate.executeWithoutResult(tx -> {
            orgId = insertOrganization("AC38 組織 " + nonce);
            teamId = insertTeam("AC38 チーム " + nonce);
            insertTeamOrgMembership(teamId, orgId);
            adminId = insertUser("ac38-admin-" + nonce + "@example.com");
            aId = insertUser("ac38-a-" + nonce + "@example.com");
            bId = insertUser("ac38-b-" + nonce + "@example.com");
            cId = insertUser("ac38-c-" + nonce + "@example.com");
            MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
            for (Long member : List.of(aId, bId, cId)) {
                MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            }
            em.flush();
        });
        transactionTemplate.executeWithoutResult(tx -> {
            scheduleId = scheduleRepository.save(ShiftScheduleEntity.builder()
                    .teamId(teamId).title("AC38 シフト " + nonce)
                    .periodType(ShiftPeriodType.WEEKLY)
                    .startDate(DAY).endDate(DAY.plusDays(6))
                    .status(ShiftScheduleStatus.PUBLISHED)
                    .publishedAt(LocalDateTime.of(2026, 5, 20, 10, 0))
                    .publishedBy(adminId).createdBy(adminId).build()).getId();
            slotX = insertSlot(9, 12, List.of(aId, bId));
            slotY = insertSlot(13, 17, List.of());
            slotZ = insertSlot(18, 21, List.of(aId));

            // consumed_amount は PLANNED + CONFIRMED の合計（X-a 10000 + X-b 10000 + Z-a 5000）
            allocationId = allocationRepository.save(ShiftBudgetAllocationEntity.builder()
                    .organizationId(orgId).teamId(teamId)
                    .fiscalYearId(9001L).budgetCategoryId(9002L)
                    .periodStart(DAY).periodEnd(DAY.plusDays(29))
                    .allocatedAmount(new BigDecimal("500000.00"))
                    .consumedAmount(new BigDecimal("25000.00"))
                    .confirmedAmount(CONFIRMED_AMOUNT)
                    .currency("JPY").createdBy(adminId).version(0L).build()).getId();
            consumptionXa = insertConsumption(slotX, aId, AMOUNT, ShiftBudgetConsumptionStatus.PLANNED);
            consumptionXb = insertConsumption(slotX, bId, AMOUNT, ShiftBudgetConsumptionStatus.PLANNED);
            consumptionZa = insertConsumption(slotZ, aId, CONFIRMED_AMOUNT, ShiftBudgetConsumptionStatus.CONFIRMED);
            todoXa = insertPersonalTodo(slotX, aId, "OPEN");
            todoXb = insertPersonalTodo(slotX, bId, "OPEN");
        });
        assertConsumedAmountInvariant();
    }

    @AfterEach
    void tearDown() {
        budgetProperties.setEnabled(oldBudgetEnabled);
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        SecurityContextHolder.clearContext();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-38: 入口ごと
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-38 E1 差分割当の remove: 外した a の PLANNED 消化が USER_UNASSIGNED で取り消され consumed_amount が減算され、a の ToDo が CANCELLED。b は不変（CMP-261021-0654 AC-5）")
    void AC_38_E1_差分割当のremoveで消化とToDoが取り消される() throws Exception {
        MockHttpServletResponse response = patchAssignments(slotX, List.of(), List.of(aId));
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);

        assertUnassignedEffects();
    }

    @Test
    @DisplayName("AC-38 E1 IN_PROGRESS の ToDo も CANCELLED になる（OPEN / IN_PROGRESS が対象）")
    void AC_38_E1_IN_PROGRESSのToDoも取り消される() throws Exception {
        jdbcTemplate.update("UPDATE todos SET status = 'IN_PROGRESS' WHERE id = ?", todoXa);

        assertThat(patchAssignments(slotX, List.of(), List.of(aId)).getStatus()).isEqualTo(200);

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(todoStatus(todoXa)).isEqualTo("CANCELLED"));
    }

    @Test
    @DisplayName("AC-38 E1 完了済み（COMPLETED）の ToDo は触らない")
    void AC_38_E1_完了済みToDoは触らない() throws Exception {
        jdbcTemplate.update("UPDATE todos SET status = 'COMPLETED' WHERE id = ?", todoXa);

        assertThat(patchAssignments(slotX, List.of(), List.of(aId)).getStatus()).isEqualTo(200);

        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(consumptionStatus(consumptionXa)).isEqualTo("CANCELLED"));
        assertThat(todoStatus(todoXa)).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("AC-38 E2 枠間移動の移動元: 移動した a の移動元（X）の PLANNED 消化が取り消され、X の a の ToDo が CANCELLED")
    void AC_38_E2_枠間移動の移動元で消化とToDoが取り消される() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("targetSlotId", slotY);
        body.put("userId", aId);
        body.put("sourceSlotVersion", versionOf(slotX));
        body.put("targetSlotVersion", versionOf(slotY));
        setAuth(adminId);
        MockHttpServletResponse response = mockMvc.perform(
                        post("/api/v1/shifts/slots/{id}/assignments/move", slotX)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);

        assertUnassignedEffects();
    }

    @Test
    @DisplayName("AC-38 E3 枠更新の置換で外れた人: assignedUserIds を [b] に置換すると a の PLANNED 消化が取り消され a の ToDo が CANCELLED")
    void AC_38_E3_枠更新の置換で外れた人の消化とToDoが取り消される() throws Exception {
        setAuth(adminId);
        MockHttpServletResponse response = mockMvc.perform(patch("/api/v1/shifts/slots/{id}", slotX)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("assignedUserIds", List.of(bId)))))
                .andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);

        assertUnassignedEffects();
    }

    @Test
    @DisplayName("AC-38 E6 交代の承認で外れた旧担当 a: PLANNED 消化が取り消され a の ToDo が CANCELLED。b は不変")
    void AC_38_E6_交代承認の旧担当の消化とToDoが取り消される() throws Exception {
        Long swapId = transactionTemplate.execute(tx -> swapRepository.save(ShiftSwapRequestEntity.builder()
                .slotId(slotX).requesterId(aId).accepterId(cId)
                // CMP-261223-1753: 承認時にも指名を確かめるので、受諾者 c を指名した依頼にする。
                .recipientMode("SPECIFIC").targetUserIds("[" + cId + "]")
                .status(SwapRequestStatus.ACCEPTED).reason("AC38 交代").build()).getId());
        setAuth(adminId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", "APPROVE");
        body.put("adminNote", "AC38");
        MockHttpServletResponse response = mockMvc.perform(
                        post("/api/v1/shifts/swap-requests/{id}/resolve", swapId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);

        assertUnassignedEffects();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-38: 触らないもの / AC-36: 不変条件
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-38 CONFIRMED（締め済み）の消化は、割当を外しても触らない（consumed_amount・status とも不変で200）")
    void AC_38_CONFIRMEDの消化は触らない() throws Exception {
        MockHttpServletResponse response = patchAssignments(slotZ, List.of(), List.of(aId));
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);

        // 他の入口の効果が到達するまで待てないため、同じ a を X からも外して「取消の仕組みは動いた」ことを確かめてから見る。
        assertThat(patchAssignments(slotX, List.of(), List.of(aId)).getStatus()).isEqualTo(200);
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(consumptionStatus(consumptionXa)).isEqualTo("CANCELLED"));

        assertThat(consumptionStatus(consumptionZa)).as("締め済みは触らない").isEqualTo("CONFIRMED");
        assertThat(consumedAmount()).as("X-a の 10000 だけ減る").isEqualByComparingTo("15000.00");
        assertConsumedAmountInvariant();
    }

    @Test
    @DisplayName("AC-36 予算の不変条件: 解除の前後で allocation.consumed_amount と有効な消化行（PLANNED+CONFIRMED）の合計が一致する。同じ解除の繰り返しで二重に減らない")
    void AC_36_予算の不変条件() throws Exception {
        assertConsumedAmountInvariant();

        assertThat(patchAssignments(slotX, List.of(), List.of(aId)).getStatus()).isEqualTo(200);
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(consumptionStatus(consumptionXa)).isEqualTo("CANCELLED"));
        assertConsumedAmountInvariant();

        // b も外す。a の解除を再度要求（すでに外れている a を remove）しても二重に減らない。
        assertThat(patchAssignments(slotX, List.of(), List.of(bId)).getStatus()).isEqualTo(200);
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(consumptionStatus(consumptionXb)).isEqualTo("CANCELLED"));
        assertConsumedAmountInvariant();
        assertThat(consumedAmount()).isEqualByComparingTo("5000.00");
    }

    @Test
    @DisplayName("AC-38 割当を外した後に同じ人を戻しても、取消済みの消化は復活しない（CANCELLED のまま・二重加算しない）")
    void AC_38_戻しても取消済みの消化は復活しない() throws Exception {
        assertThat(patchAssignments(slotX, List.of(), List.of(aId)).getStatus()).isEqualTo(200);
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(consumptionStatus(consumptionXa)).isEqualTo("CANCELLED"));

        assertThat(patchAssignments(slotX, List.of(aId), List.of()).getStatus()).isEqualTo(200);

        assertThat(consumptionStatus(consumptionXa)).isEqualTo("CANCELLED");
        assertConsumedAmountInvariant();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 検分差し戻し（重大 1）: 取りこぼしの最終的な受け皿（整合バッチ）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("重大1 整合バッチ: リスナーが落ちた・イベントが消えた後でも、割当JSONにいない人のPLANNED消化と個人ToDoを回収する。担当中の人・CONFIRMEDは触らない。冪等")
    void 整合バッチが外れた人の消化とToDoを回収する() {
        Long todoXaProgress = transactionTemplate.execute(tx -> {
            jdbcTemplate.update("UPDATE todos SET status = 'IN_PROGRESS' WHERE id = ?", todoXa);
            return todoXa;
        });
        // 後始末が走らなかった状況を作る: 割当 JSON だけが書き換わり、イベントは届いていない。
        // a は X から外れ（PLANNED・ToDo が残る）、Z からも外れた（Z の消化は CONFIRMED なので触らない）。
        jdbcTemplate.update("UPDATE shift_slots SET assigned_user_ids = JSON_ARRAY(?) WHERE id = ?", bId, slotX);
        jdbcTemplate.update("UPDATE shift_slots SET assigned_user_ids = NULL WHERE id = ?", slotZ);
        assertThat(consumptionStatus(consumptionXa)).as("前提: 取りこぼしが残っている").isEqualTo("PLANNED");

        int consumptions = reconcileBatchService.reconcileUnassignedPlannedConsumptions();
        int todos = reconcileBatchService.reconcileUnassignedShiftSlotTodos();

        assertThat(consumptions).isGreaterThanOrEqualTo(1);
        assertThat(todos).isGreaterThanOrEqualTo(1);
        assertThat(consumptionStatus(consumptionXa)).as("外れた a の PLANNED は取り消す").isEqualTo("CANCELLED");
        assertThat(cancelReason(consumptionXa)).isEqualTo("USER_UNASSIGNED");
        assertThat(consumedAmount()).as("Service 経由で consumed_amount を減算").isEqualByComparingTo("15000.00");
        assertConsumedAmountInvariant();
        assertThat(todoStatus(todoXaProgress)).as("外れた a の IN_PROGRESS の ToDo は CANCELLED").isEqualTo("CANCELLED");
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(reconcileAuditCount()).as("監査ログ（整合バッチ由来）").isGreaterThanOrEqualTo(1));

        assertThat(consumptionStatus(consumptionXb)).as("担当中の b は触らない").isEqualTo("PLANNED");
        assertThat(todoStatus(todoXb)).as("担当中の b の ToDo は触らない").isEqualTo("OPEN");
        assertThat(consumptionStatus(consumptionZa)).as("CONFIRMED は触らない").isEqualTo("CONFIRMED");

        // 冪等: もう一度回しても二重に減算しない
        reconcileBatchService.reconcileUnassignedPlannedConsumptions();
        reconcileBatchService.reconcileUnassignedShiftSlotTodos();
        assertThat(consumedAmount()).isEqualByComparingTo("15000.00");
        assertConsumedAmountInvariant();
    }

    @Test
    @DisplayName("重大1 整合バッチ: 割当JSONにいる人（健全な状態）には何もしない")
    void 整合バッチは担当中の人に触らない() {
        reconcileBatchService.reconcileUnassignedPlannedConsumptions();
        reconcileBatchService.reconcileUnassignedShiftSlotTodos();

        assertThat(consumptionStatus(consumptionXa)).isEqualTo("PLANNED");
        assertThat(consumptionStatus(consumptionXb)).isEqualTo("PLANNED");
        assertThat(todoStatus(todoXa)).isEqualTo("OPEN");
        assertThat(todoStatus(todoXb)).isEqualTo("OPEN");
        assertThat(consumedAmount()).isEqualByComparingTo("25000.00");
    }

    // ═════════════════════════════════════════════════════════════════════
    // 検査
    // ═════════════════════════════════════════════════════════════════════

    /** a が X から外れた後の期待: a の消化 CANCELLED(USER_UNASSIGNED)・減算・監査ログ・a の ToDo CANCELLED。b と Z は不変。 */
    private void assertUnassignedEffects() {
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(consumptionStatus(consumptionXa)).as("a の PLANNED 消化").isEqualTo("CANCELLED"));
        assertThat(cancelReason(consumptionXa)).isEqualTo("USER_UNASSIGNED");
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(todoStatus(todoXa)).as("a の個人 ToDo").isEqualTo("CANCELLED"));
        assertThat(consumedAmount()).as("X-a の 10000 だけ減算").isEqualByComparingTo("15000.00");
        assertConsumedAmountInvariant();
        await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(latestCancelAuditUserId()).as("監査ログ（取消の操作者）").isEqualTo(adminId));

        assertThat(consumptionStatus(consumptionXb)).as("b は不変").isEqualTo("PLANNED");
        assertThat(todoStatus(todoXb)).as("b の ToDo は不変").isEqualTo("OPEN");
        assertThat(consumptionStatus(consumptionZa)).as("a の別枠の CONFIRMED は不変").isEqualTo("CONFIRMED");
    }

    /** allocation.consumed_amount == 有効な（CANCELLED でなく論理削除でない）消化行の amount の合計。 */
    private void assertConsumedAmountInvariant() {
        BigDecimal sum = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(amount), 0) FROM shift_budget_consumptions "
                        + "WHERE allocation_id = ? AND status <> 'CANCELLED' AND deleted_at IS NULL",
                BigDecimal.class, allocationId);
        assertThat(consumedAmount()).as("consumed_amount と有効な消化行の合計").isEqualByComparingTo(sum);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private MockHttpServletResponse patchAssignments(Long slotId, List<Long> add, List<Long> remove) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("addUserIds", add);
        body.put("removeUserIds", remove);
        body.put("slotVersion", (int) versionOf(slotId));
        setAuth(adminId);
        return mockMvc.perform(patch("/api/v1/shifts/slots/{id}/assignments", slotId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private long versionOf(Long slotId) {
        return jdbcTemplate.queryForObject("SELECT version FROM shift_slots WHERE id = ?", Long.class, slotId);
    }

    private String consumptionStatus(Long id) {
        return jdbcTemplate.queryForObject("SELECT status FROM shift_budget_consumptions WHERE id = ?", String.class, id);
    }

    private String cancelReason(Long id) {
        return jdbcTemplate.queryForObject(
                "SELECT cancel_reason FROM shift_budget_consumptions WHERE id = ?", String.class, id);
    }

    private BigDecimal consumedAmount() {
        return jdbcTemplate.queryForObject(
                "SELECT consumed_amount FROM shift_budget_allocations WHERE id = ?", BigDecimal.class, allocationId);
    }

    private String todoStatus(Long id) {
        return jdbcTemplate.queryForObject("SELECT status FROM todos WHERE id = ?", String.class, id);
    }

    private int reconcileAuditCount() {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE event_type = 'SHIFT_BUDGET_CONSUMPTION_CANCELLED' "
                        + "AND team_id = ? AND user_id IS NULL AND CAST(metadata AS CHAR) LIKE '%RECONCILE_UNASSIGNED%'",
                Integer.class, teamId);
    }

    private Long latestCancelAuditUserId() {
        List<Long> rows = jdbcTemplate.queryForList(
                "SELECT user_id FROM audit_logs WHERE event_type = 'SHIFT_BUDGET_CONSUMPTION_CANCELLED' "
                        + "AND team_id = ? ORDER BY id DESC LIMIT 1", Long.class, teamId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Long insertSlot(int startHour, int endHour, List<Long> assigned) {
        return slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(scheduleId).slotDate(DAY)
                .startTime(LocalTime.of(startHour, 0)).endTime(LocalTime.of(endHour, 0))
                .requiredCount(5)
                .assignedUserIds(assigned.isEmpty() ? null : ShiftAssignedUserIds.serialize(assigned))
                .build()).getId();
    }

    private Long insertConsumption(Long slotId, Long userId, BigDecimal amount, ShiftBudgetConsumptionStatus status) {
        return consumptionRepository.save(ShiftBudgetConsumptionEntity.builder()
                .allocationId(allocationId).shiftId(scheduleId).slotId(slotId).userId(userId)
                // α（CMP-260909-2152）で work_date は NOT NULL。勤務日は枠の slot_date（insertSlot は DAY）
                .workDate(DAY)
                .hourlyRateSnapshot(new BigDecimal("1250.00")).hours(new BigDecimal("8.00"))
                .amount(amount).currency("JPY").status(status)
                .recordedAt(LocalDateTime.now()).build()).getId();
    }

    /**
     * 公開時の自動作成と同じ形の個人 ToDo。{@code linked_schedule_id} は NULL（CMP-261202-1521: この列は予定
     * （schedules）連携の専用。シフト表の ID を入れるのは誤用で、補助メソッドも誤りをそのまま写していた）。
     */
    private Long insertPersonalTodo(Long slotId, Long userId, String status) {
        em.createNativeQuery(
                        "INSERT INTO todos (scope_type, scope_id, milestone_locked, position, depth, "
                                + "title, status, priority, linked_schedule_id, linked_shift_slot_id, "
                                + "progress_rate, progress_manual, created_by, sort_order, created_at, updated_at) "
                                + "VALUES ('PERSONAL', :userId, 0, 0, 0, 'AC38 シフト勤務', :status, 'MEDIUM', "
                                + "NULL, :slotId, 0, 0, :adminId, 0, NOW(), NOW())")
                .setParameter("userId", userId).setParameter("status", status)
                .setParameter("slotId", slotId)
                .setParameter("adminId", adminId).executeUpdate();
        em.flush();
        return ((Number) em.createNativeQuery(
                        "SELECT id FROM todos WHERE linked_shift_slot_id = :slotId AND scope_id = :userId "
                                + "AND scope_type = 'PERSONAL'")
                .setParameter("slotId", slotId).setParameter("userId", userId).getSingleResult()).longValue();
    }

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        em.flush();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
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

    private void insertTeamOrgMembership(Long team, Long org) {
        em.createNativeQuery(
                        "INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                                + "VALUES (:tid, :oid, 'ACTIVE', NOW(), NOW())")
                .setParameter("tid", team).setParameter("oid", org).executeUpdate();
        em.flush();
    }

    private Long insertUser(String email) {
        var columns = com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:ciphertext, :lookup, 'AC38', 'テスト', 'AC38 テスト', 'ACTIVE', 1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("ciphertext", columns.ciphertext()).setParameter("lookup", columns.lookup()).executeUpdate();
        em.flush();
        return com.mannschaft.app.support.test.MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
