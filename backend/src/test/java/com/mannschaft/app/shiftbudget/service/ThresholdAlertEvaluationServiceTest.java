package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.budget.entity.BudgetConfigEntity;
import com.mannschaft.app.budget.repository.BudgetConfigRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.shiftbudget.entity.BudgetThresholdAlertEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.event.BudgetThresholdAlertTriggeredEvent;
import com.mannschaft.app.shiftbudget.repository.BudgetThresholdAlertRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.workflow.dto.WorkflowRequestResponse;
import com.mannschaft.app.workflow.service.WorkflowRequestService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ThresholdAlertEvaluationService} 単体テスト（Phase 9-δ 第2段）。
 *
 * <p>カバレッジ:</p>
 * <ul>
 *   <li>80% 到達 → warn80 alert を 1 件発火</li>
 *   <li>100% 到達 → warn80 + exceeded の 2 件発火</li>
 *   <li>120% 到達 → warn80 + exceeded + severeExceeded の 3 件発火</li>
 *   <li>既存 alert あり → skip（重複発火しない）</li>
 *   <li>未閾値 (50%) → 発火なし</li>
 *   <li>論理削除済み allocation → スキップ（fail-safe）</li>
 *   <li>予算ゼロ円 + 消化発生 → 100% / 120% 相当として発火</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ThresholdAlertEvaluationService 単体テスト")
class ThresholdAlertEvaluationServiceTest {

    private static final Long ALLOCATION_ID = 42L;
    private static final Long ORG_ID = 1L;
    private static final Long TEAM_ID = 12L;

    @Mock
    private ShiftBudgetAllocationRepository allocationRepository;
    @Mock
    private BudgetThresholdAlertRepository alertRepository;
    @Mock
    private BudgetConfigRepository budgetConfigRepository;
    @Mock
    private UserRoleRepository userRoleRepository;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private AuditLogService auditLogService;
    @Mock
    private WorkflowRequestService workflowRequestService;
    /** Phase 10-β で追加された失敗イベント記録（テスト中は no-op で十分） */
    @Mock
    private ShiftBudgetFailedEventService failedEventService;

    /** CMP-260909-2152: 訂正差額の読取口（既定は訂正なし = 0）。 */
    @Mock
    private ShiftBudgetCorrectionDeltaReader correctionDeltaReader;
    /** 訂正の版の読取（共通の部品 {@link ShiftBudgetCorrectionConsistentRead} が読む前後で照合する）。 */
    @Mock
    private com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService correctionQueryService;
    @Mock
    private org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Mock
    private com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository consumptionRepository;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private ThresholdAlertEvaluationService service;

    @BeforeEach
    void setUp() {
        service = new ThresholdAlertEvaluationService(
                allocationRepository, alertRepository, budgetConfigRepository,
                userRoleRepository, auditLogService,
                workflowRequestService, objectMapper, failedEventService, eventPublisher);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "correctionDeltaReader", correctionDeltaReader);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "transactionManager", transactionManager);
        // 確定額の基準（生存 CONFIRMED の生合計）。既定は確定済みの消化なし
        org.springframework.test.util.ReflectionTestUtils.setField(service, "consumptionRepository", consumptionRepository);
        org.mockito.Mockito.lenient().when(correctionDeltaReader.totalOf(org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(java.math.BigDecimal.ZERO);
        // 訂正の版（締め記録の訂正番号の合計）。既定は締め記録なし（読む前後で変わらない）
        org.springframework.test.util.ReflectionTestUtils.setField(service, "consistentRead",
                new ShiftBudgetCorrectionConsistentRead(correctionQueryService));
        org.mockito.Mockito.lenient().when(correctionQueryService.correctionVersions(org.mockito.ArgumentMatchers.anyCollection()))
                .thenReturn(java.util.Map.of());
    }

    /**
     * テスト用 WorkflowRequestResponse を生成（id だけ意味あり、他フィールドはダミー）。
     */
    private WorkflowRequestResponse workflowResponse(Long id) {
        return new WorkflowRequestResponse(
                id, 77L, "ORGANIZATION", ORG_ID, "title", "DRAFT",
                null, null, null, null, 0L,
                "BUDGET_THRESHOLD_ALERT", 1L,
                null, null, List.of()
        );
    }

    private ShiftBudgetAllocationEntity allocationWith(BigDecimal allocated, BigDecimal consumed) {
        ShiftBudgetAllocationEntity alloc = ShiftBudgetAllocationEntity.builder()
                .organizationId(ORG_ID)
                .teamId(TEAM_ID)
                .fiscalYearId(3L)
                .budgetCategoryId(17L)
                .periodStart(LocalDate.of(2026, 6, 1))
                .periodEnd(LocalDate.of(2026, 6, 30))
                .allocatedAmount(allocated)
                .consumedAmount(consumed)
                .confirmedAmount(BigDecimal.ZERO)
                .currency("JPY")
                .createdBy(1L)
                .version(0L)
                .build();
        // テストでは reflection で id を注入（BaseEntity#id は通常 DB 採番のため builder では入らない）
        try {
            java.lang.reflect.Field idField =
                    alloc.getClass().getSuperclass().getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(alloc, ALLOCATION_ID);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return alloc;
    }

    @Test
    @DisplayName("50% 消化 → 閾値未到達のため発火なし")
    void 未閾値() {
        ShiftBudgetAllocationEntity alloc = allocationWith(
                new BigDecimal("100000"), new BigDecimal("50000"));
        given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));

        service.evaluateAndTrigger(ALLOCATION_ID);

        verify(alertRepository, never()).saveAndFlush(any());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    @DisplayName("80% 到達 → warn80 alert を 1 件発火")
    void 閾値80発火() {
        ShiftBudgetAllocationEntity alloc = allocationWith(
                new BigDecimal("100000"), new BigDecimal("80000"));
        given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));
        given(alertRepository.findByAllocationIdAndThresholdPercent(eq(ALLOCATION_ID), anyInt()))
                .willReturn(Optional.empty());
        given(alertRepository.saveAndFlush(any(BudgetThresholdAlertEntity.class)))
                .willAnswer(inv -> inv.getArgument(0));
        given(userRoleRepository.findAdminUserIdsByOrganizationId(ORG_ID)).willReturn(List.of(10L));
        given(userRoleRepository.findUserIdsByOrganizationIdAndPermissionName(ORG_ID, "BUDGET_ADMIN"))
                .willReturn(List.of(11L));

        service.evaluateAndTrigger(ALLOCATION_ID);

        // 80% のみ発火 (100/120 は未到達)
        ArgumentCaptor<BudgetThresholdAlertEntity> captor =
                ArgumentCaptor.forClass(BudgetThresholdAlertEntity.class);
        verify(alertRepository, times(1)).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getThresholdPercent()).isEqualTo(80);
        assertThat(captor.getValue().getAllocationId()).isEqualTo(ALLOCATION_ID);

        // 業務TX内では通知を発火せず、イベントを publish するだけであること（正規形）。
        ArgumentCaptor<BudgetThresholdAlertTriggeredEvent> eventCaptor =
                ArgumentCaptor.forClass(BudgetThresholdAlertTriggeredEvent.class);
        verify(eventPublisher, times(1)).publishEvent(eventCaptor.capture());
        BudgetThresholdAlertTriggeredEvent published = eventCaptor.getValue();
        assertThat(published.allocationId()).isEqualTo(ALLOCATION_ID);
        assertThat(published.organizationId()).isEqualTo(ORG_ID);
        assertThat(published.thresholdPercent()).isEqualTo(80);
        assertThat(published.recipientUserIds()).containsExactly(10L, 11L);
    }

    @Test
    @DisplayName("100% 到達 → warn80 + exceeded の 2 件発火 + workflow_id 未設定で WORKFLOW_NOT_CONFIGURED 監査")
    void 閾値100発火_ワークフロー未設定() {
        ShiftBudgetAllocationEntity alloc = allocationWith(
                new BigDecimal("100000"), new BigDecimal("100000"));
        given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));
        given(alertRepository.findByAllocationIdAndThresholdPercent(eq(ALLOCATION_ID), anyInt()))
                .willReturn(Optional.empty());
        given(alertRepository.saveAndFlush(any(BudgetThresholdAlertEntity.class)))
                .willAnswer(inv -> inv.getArgument(0));
        given(userRoleRepository.findAdminUserIdsByOrganizationId(ORG_ID)).willReturn(List.of(10L));
        given(userRoleRepository.findUserIdsByOrganizationIdAndPermissionName(ORG_ID, "BUDGET_ADMIN"))
                .willReturn(List.of());
        given(budgetConfigRepository.findByScopeTypeAndScopeId("ORGANIZATION", ORG_ID))
                .willReturn(Optional.empty());

        service.evaluateAndTrigger(ALLOCATION_ID);

        verify(alertRepository, times(2)).saveAndFlush(any());  // 80 + 100
        verify(auditLogService, times(2)).record(eq("BUDGET_THRESHOLD_ALERT_TRIGGERED"),
                any(), any(), any(), any(), any(), any(), any(), any());
        verify(auditLogService, times(1)).record(eq("WORKFLOW_NOT_CONFIGURED"),
                any(), any(), any(), any(), any(), any(), any(), any());
        // workflowId 未設定なので WorkflowRequestService は一切呼ばれない
        verifyNoInteractions(workflowRequestService);
    }

    @Test
    @DisplayName("120% 到達 → warn80 + exceeded + severeExceeded の 3 件発火 + ワークフロー起動 (100/120 で各 1 回)")
    void 閾値120発火() {
        ShiftBudgetAllocationEntity alloc = allocationWith(
                new BigDecimal("100000"), new BigDecimal("130000"));
        given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));
        given(alertRepository.findByAllocationIdAndThresholdPercent(eq(ALLOCATION_ID), anyInt()))
                .willReturn(Optional.empty());
        given(alertRepository.saveAndFlush(any(BudgetThresholdAlertEntity.class)))
                .willAnswer(inv -> inv.getArgument(0));
        given(userRoleRepository.findAdminUserIdsByOrganizationId(ORG_ID)).willReturn(List.of(10L));
        given(userRoleRepository.findUserIdsByOrganizationIdAndPermissionName(ORG_ID, "BUDGET_ADMIN"))
                .willReturn(List.of());
        given(budgetConfigRepository.findByScopeTypeAndScopeId("ORGANIZATION", ORG_ID))
                .willReturn(Optional.of(BudgetConfigEntity.builder()
                        .scopeType("ORGANIZATION").scopeId(ORG_ID)
                        .overLimitWorkflowId(99L).build()));
        // workflow 起動: 警告を連携元とした startOrResumeForSource（CMP-260909-2152 β2）
        given(workflowRequestService.startOrResumeForSource(eq("ORGANIZATION"), eq(ORG_ID), eq(99L),
                eq("BUDGET_THRESHOLD_ALERT"), any(), any(), any()))
                .willReturn(workflowResponse(500L));

        given(alertRepository.linkWorkflowRequestIfUnset(any(), any())).willReturn(1);

        service.evaluateAndTrigger(ALLOCATION_ID);

        verify(alertRepository, times(3)).saveAndFlush(any());  // 80 + 100 + 120
        // workflow_id 設定済 → WORKFLOW_NOT_CONFIGURED は記録されない
        verify(auditLogService, never()).record(eq("WORKFLOW_NOT_CONFIGURED"),
                any(), any(), any(), any(), any(), any(), any(), any());
        // 100% / 120% の 2 回ワークフロー起動が走る
        verify(workflowRequestService, times(2)).startOrResumeForSource(eq("ORGANIZATION"), eq(ORG_ID), eq(99L),
                eq("BUDGET_THRESHOLD_ALERT"), any(), any(), any());
        verify(auditLogService, times(2)).record(eq("WORKFLOW_STARTED_FROM_BUDGET"),
                any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("既存 80% alert あり → 80 は skip、100% も到達なら 100 のみ発火")
    void 重複防止_既存ありはスキップ() {
        ShiftBudgetAllocationEntity alloc = allocationWith(
                new BigDecimal("100000"), new BigDecimal("100000"));
        given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));
        // 80% は既存あり、100% は未発火
        given(alertRepository.findByAllocationIdAndThresholdPercent(ALLOCATION_ID, 80))
                .willReturn(Optional.of(BudgetThresholdAlertEntity.builder()
                        .allocationId(ALLOCATION_ID).thresholdPercent(80).build()));
        given(alertRepository.findByAllocationIdAndThresholdPercent(ALLOCATION_ID, 100))
                .willReturn(Optional.empty());
        given(alertRepository.saveAndFlush(any(BudgetThresholdAlertEntity.class)))
                .willAnswer(inv -> inv.getArgument(0));
        given(userRoleRepository.findAdminUserIdsByOrganizationId(ORG_ID)).willReturn(List.of(10L));
        given(userRoleRepository.findUserIdsByOrganizationIdAndPermissionName(ORG_ID, "BUDGET_ADMIN"))
                .willReturn(List.of());
        given(budgetConfigRepository.findByScopeTypeAndScopeId("ORGANIZATION", ORG_ID))
                .willReturn(Optional.empty());

        service.evaluateAndTrigger(ALLOCATION_ID);

        // 100 のみ INSERT (80 は skip)
        ArgumentCaptor<BudgetThresholdAlertEntity> captor =
                ArgumentCaptor.forClass(BudgetThresholdAlertEntity.class);
        verify(alertRepository, times(1)).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getThresholdPercent()).isEqualTo(100);
    }

    @Test
    @DisplayName("論理削除済 allocation → スキップ（fail-safe）")
    void 論理削除済はスキップ() {
        ShiftBudgetAllocationEntity alloc = allocationWith(
                new BigDecimal("100000"), new BigDecimal("80000"));
        alloc.markDeleted();
        given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));

        service.evaluateAndTrigger(ALLOCATION_ID);

        verify(alertRepository, never()).saveAndFlush(any());
    }

    @Nested
    @DisplayName("F05.6 ワークフロー起動 (Phase 10-α)")
    class ワークフロー起動 {

        @Test
        @DisplayName("100% 到達 + workflowId 設定済 → 判定 TX のコミット後に startOrResumeForSource で起票し、条件付き UPDATE で書き戻す")
        void workflowId設定済_起動成功() {
            ShiftBudgetAllocationEntity alloc = allocationWith(
                    new BigDecimal("100000"), new BigDecimal("100000"));
            given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));
            given(alertRepository.findByAllocationIdAndThresholdPercent(eq(ALLOCATION_ID), anyInt()))
                    .willReturn(Optional.empty());
            given(alertRepository.saveAndFlush(any(BudgetThresholdAlertEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));
            given(userRoleRepository.findAdminUserIdsByOrganizationId(ORG_ID)).willReturn(List.of(10L));
            given(userRoleRepository.findUserIdsByOrganizationIdAndPermissionName(ORG_ID, "BUDGET_ADMIN"))
                    .willReturn(List.of());
            given(budgetConfigRepository.findByScopeTypeAndScopeId("ORGANIZATION", ORG_ID))
                    .willReturn(Optional.of(BudgetConfigEntity.builder()
                            .scopeType("ORGANIZATION").scopeId(ORG_ID)
                            .overLimitWorkflowId(77L).build()));
            given(workflowRequestService.startOrResumeForSource(eq("ORGANIZATION"), eq(ORG_ID), eq(77L),
                    eq("BUDGET_THRESHOLD_ALERT"), any(), any(), any()))
                    .willReturn(workflowResponse(900L));
            given(alertRepository.linkWorkflowRequestIfUnset(any(), eq(900L))).willReturn(1);

            service.evaluateAndTrigger(ALLOCATION_ID);

            // 雛形 77・連携元 BUDGET_THRESHOLD_ALERT で 1 回だけ起票する
            verify(workflowRequestService, times(1)).startOrResumeForSource(eq("ORGANIZATION"), eq(ORG_ID), eq(77L),
                    eq("BUDGET_THRESHOLD_ALERT"), any(), any(), any());

            // workflow_request_id の書戻は条件付き UPDATE（未設定 or 同じ申請のときだけ）
            verify(alertRepository, times(1)).linkWorkflowRequestIfUnset(any(), eq(900L));
            verify(alertRepository, never()).save(any(BudgetThresholdAlertEntity.class));

            // 監査ログ: WORKFLOW_STARTED_FROM_BUDGET 1 回 / WORKFLOW_NOT_CONFIGURED は 0
            verify(auditLogService, times(1)).record(eq("WORKFLOW_STARTED_FROM_BUDGET"),
                    any(), any(), any(), any(), any(), any(), any(), any());
            verify(auditLogService, never()).record(eq("WORKFLOW_NOT_CONFIGURED"),
                    any(), any(), any(), any(), any(), any(), any(), any());
            verify(auditLogService, never()).record(eq("WORKFLOW_START_FAILED"),
                    any(), any(), any(), any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("100% 到達 + workflowId 設定済 + WorkflowRequestService 例外 → 握りつぶし + WORKFLOW_START_FAILED 監査")
        void workflowId設定済_起動失敗は握りつぶし() {
            ShiftBudgetAllocationEntity alloc = allocationWith(
                    new BigDecimal("100000"), new BigDecimal("100000"));
            given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));
            given(alertRepository.findByAllocationIdAndThresholdPercent(eq(ALLOCATION_ID), anyInt()))
                    .willReturn(Optional.empty());
            given(alertRepository.saveAndFlush(any(BudgetThresholdAlertEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));
            given(userRoleRepository.findAdminUserIdsByOrganizationId(ORG_ID)).willReturn(List.of(10L));
            given(userRoleRepository.findUserIdsByOrganizationIdAndPermissionName(ORG_ID, "BUDGET_ADMIN"))
                    .willReturn(List.of());
            given(budgetConfigRepository.findByScopeTypeAndScopeId("ORGANIZATION", ORG_ID))
                    .willReturn(Optional.of(BudgetConfigEntity.builder()
                            .scopeType("ORGANIZATION").scopeId(ORG_ID)
                            .overLimitWorkflowId(77L).build()));
            // 起票で例外 (workflow テンプレート無効など)
            willThrow(new RuntimeException("template inactive"))
                    .given(workflowRequestService).startOrResumeForSource(
                            eq("ORGANIZATION"), eq(ORG_ID), any(), any(), any(), any(), any());

            // 例外は握りつぶされ、main の警告発火フローは続行する
            service.evaluateAndTrigger(ALLOCATION_ID);

            // WORKFLOW_START_FAILED が記録される
            verify(auditLogService, times(1)).record(eq("WORKFLOW_START_FAILED"),
                    any(), any(), any(), any(), any(), any(), any(), any());
            // 起動失敗のため WORKFLOW_STARTED_FROM_BUDGET / linkWorkflowRequest 経由の save は無し
            verify(auditLogService, never()).record(eq("WORKFLOW_STARTED_FROM_BUDGET"),
                    any(), any(), any(), any(), any(), any(), any(), any());
            verify(alertRepository, never()).linkWorkflowRequestIfUnset(any(), any());
            // 警告発火そのものは成功しているはず (80 + 100 で 2 件)
            verify(alertRepository, times(2)).saveAndFlush(any(BudgetThresholdAlertEntity.class));
        }
    }

    @Nested
    @DisplayName("起票待ちの永続化と書き戻し（#4559 検分1回目）")
    class 起票待ち {

        private void 百パーセント到達(Long workflowId) {
            given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(
                    allocationWith(new BigDecimal("100000"), new BigDecimal("100000"))));
            given(alertRepository.findByAllocationIdAndThresholdPercent(eq(ALLOCATION_ID), anyInt()))
                    .willReturn(Optional.empty());
            given(alertRepository.saveAndFlush(any(BudgetThresholdAlertEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));
            given(userRoleRepository.findAdminUserIdsByOrganizationId(ORG_ID)).willReturn(List.of(10L));
            given(userRoleRepository.findUserIdsByOrganizationIdAndPermissionName(ORG_ID, "BUDGET_ADMIN"))
                    .willReturn(List.of());
            given(budgetConfigRepository.findByScopeTypeAndScopeId("ORGANIZATION", ORG_ID))
                    .willReturn(Optional.of(BudgetConfigEntity.builder()
                            .scopeType("ORGANIZATION").scopeId(ORG_ID)
                            .overLimitWorkflowId(workflowId).build()));
        }

        private void 起票待ちは500() {
            given(failedEventService.recordPendingInCurrentTransaction(eq(ORG_ID),
                    eq(ShiftBudgetFailedEventType.WORKFLOW_START), any(), any())).willReturn(500L);
        }

        @Test
        @DisplayName("起動の途中で落ちても（Error）、起票待ちは判定 TX で保存済みで、消されない")
        void 起動中の停止でも起票待ちが残る() {
            百パーセント到達(77L);
            起票待ちは500();
            willThrow(new AssertionError("プロセス停止の代役")).given(workflowRequestService)
                    .startOrResumeForSource(eq("ORGANIZATION"), eq(ORG_ID), any(), any(), any(), any(), any());

            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.evaluateAndTrigger(ALLOCATION_ID))
                    .isInstanceOf(AssertionError.class);

            verify(failedEventService).recordPendingInCurrentTransaction(eq(ORG_ID),
                    eq(ShiftBudgetFailedEventType.WORKFLOW_START), any(), any());
            verify(failedEventService, never()).discardUnstarted(any());
        }

        @Test
        @DisplayName("起動に成功したら起票待ちを取り下げる")
        void 成功したら取り下げる() {
            百パーセント到達(77L);
            起票待ちは500();
            given(workflowRequestService.startOrResumeForSource(eq("ORGANIZATION"), eq(ORG_ID), eq(77L),
                    eq("BUDGET_THRESHOLD_ALERT"), any(), any(), any())).willReturn(workflowResponse(900L));
            given(alertRepository.linkWorkflowRequestIfUnset(any(), eq(900L))).willReturn(1);

            service.evaluateAndTrigger(ALLOCATION_ID);

            verify(failedEventService).discardUnstarted(500L);
        }

        @Test
        @DisplayName("起動に失敗したら同じ行に診断を書き、新しい行を重ねない")
        void 失敗は同じ行に診断を書く() {
            百パーセント到達(77L);
            起票待ちは500();
            willThrow(new RuntimeException("template inactive")).given(workflowRequestService)
                    .startOrResumeForSource(eq("ORGANIZATION"), eq(ORG_ID), any(), any(), any(), any(), any());

            service.evaluateAndTrigger(ALLOCATION_ID);

            verify(failedEventService).noteUnstartedFailure(eq(500L),
                    org.mockito.ArgumentMatchers.contains("template inactive"));
            verify(failedEventService, never()).recordFailure(any(), any(), any(), any(), any());
            verify(failedEventService, never()).discardUnstarted(any());
        }

        @Test
        @DisplayName("雛形が未設定なら起票待ちを作らない")
        void 未設定は作らない() {
            百パーセント到達(null);

            service.evaluateAndTrigger(ALLOCATION_ID);

            verify(failedEventService, never()).recordPendingInCurrentTransaction(any(), any(), any(), any());
        }

        private void 保存済み警告への書き戻しが0件(Long reread) {
            ShiftBudgetAllocationEntity alloc = allocationWith(new BigDecimal("100000"), new BigDecimal("100000"));
            BudgetThresholdAlertEntity before = BudgetThresholdAlertEntity.builder()
                    .allocationId(ALLOCATION_ID).thresholdPercent(100).build();
            BudgetThresholdAlertEntity after = BudgetThresholdAlertEntity.builder()
                    .allocationId(ALLOCATION_ID).thresholdPercent(100).workflowRequestId(reread).build();
            org.springframework.test.util.ReflectionTestUtils.setField(before, "id", 5L);
            given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));
            given(alertRepository.findById(5L)).willReturn(Optional.of(before), Optional.of(after));
            given(workflowRequestService.startOrResumeForSource(eq("ORGANIZATION"), eq(ORG_ID), eq(77L),
                    eq("BUDGET_THRESHOLD_ALERT"), any(), any(), any())).willReturn(workflowResponse(900L));
            given(alertRepository.linkWorkflowRequestIfUnset(any(), eq(900L))).willReturn(0);
        }

        @Test
        @DisplayName("書き戻しが0件で、読み直した申請 ID が別なら失敗にする")
        void 書き戻しの不一致は失敗() {
            保存済み警告への書き戻しが0件(901L);

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> service.startWorkflowForSavedAlert(ALLOCATION_ID, 5L, 77L))
                    .isInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("書き戻しが0件でも、読み直した申請 ID が同じなら成功")
        void 書き戻し済みが同じなら成功() {
            保存済み警告への書き戻しが0件(900L);

            service.startWorkflowForSavedAlert(ALLOCATION_ID, 5L, 77L);
        }
    }

    @Nested
    @DisplayName("予算ゼロ円の境界ケース")
    class 予算ゼロ {

        @Test
        @DisplayName("予算 0 + 消化 0 → 発火なし")
        void 予算0消化0は発火なし() {
            ShiftBudgetAllocationEntity alloc = allocationWith(
                    BigDecimal.ZERO, BigDecimal.ZERO);
            given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));

            service.evaluateAndTrigger(ALLOCATION_ID);

            verify(alertRepository, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("予算 0 + 消化 > 0 → 100% / 120% 相当として 2 件発火")
        void 予算0消化ありは100と120を発火() {
            ShiftBudgetAllocationEntity alloc = allocationWith(
                    BigDecimal.ZERO, new BigDecimal("1000"));
            given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));
            given(alertRepository.findByAllocationIdAndThresholdPercent(eq(ALLOCATION_ID), anyInt()))
                    .willReturn(Optional.empty());
            given(alertRepository.saveAndFlush(any(BudgetThresholdAlertEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));
            given(userRoleRepository.findAdminUserIdsByOrganizationId(ORG_ID)).willReturn(List.of(10L));
            given(userRoleRepository.findUserIdsByOrganizationIdAndPermissionName(ORG_ID, "BUDGET_ADMIN"))
                    .willReturn(List.of());
            given(budgetConfigRepository.findByScopeTypeAndScopeId("ORGANIZATION", ORG_ID))
                    .willReturn(Optional.empty());

            service.evaluateAndTrigger(ALLOCATION_ID);

            verify(alertRepository, times(2)).saveAndFlush(any());  // 100 + 120
        }
    }

    @Test
    @DisplayName("受信ロール 0 名 → INSERT は実行し、受信者空のイベントを publish する")
    void 受信者ゼロ_alert発火のみ() {
        ShiftBudgetAllocationEntity alloc = allocationWith(
                new BigDecimal("100000"), new BigDecimal("80000"));
        given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));
        given(alertRepository.findByAllocationIdAndThresholdPercent(eq(ALLOCATION_ID), anyInt()))
                .willReturn(Optional.empty());
        given(alertRepository.saveAndFlush(any(BudgetThresholdAlertEntity.class)))
                .willAnswer(inv -> inv.getArgument(0));
        given(userRoleRepository.findAdminUserIdsByOrganizationId(ORG_ID)).willReturn(List.of());
        given(userRoleRepository.findUserIdsByOrganizationIdAndPermissionName(ORG_ID, "BUDGET_ADMIN"))
                .willReturn(List.of());

        service.evaluateAndTrigger(ALLOCATION_ID);

        verify(alertRepository, times(1)).saveAndFlush(any());
        // 受信ロール 0 名でもイベントは publish する（配送側が受信者ゼロを WARN して打ち切る）。
        ArgumentCaptor<BudgetThresholdAlertTriggeredEvent> zeroCaptor =
                ArgumentCaptor.forClass(BudgetThresholdAlertTriggeredEvent.class);
        verify(eventPublisher, times(1)).publishEvent(zeroCaptor.capture());
        assertThat(zeroCaptor.getValue().recipientUserIds()).isEmpty();
    }


    @Test
    @DisplayName("試練75 差額を読んだ後に取消と再公開が確定しても、取消前の差額と再公開後の予定額を合算して警告しない（Codex r8 P1）")
    void 訂正の確定を挟んだ判定は整合した値で読み直す() {
        // 予算100円・確定60円の明細を取り消し（差額 -60）、同じ勤務を60円で再公開した直後の割当。
        // キャッシュ 120 = 生存 CONFIRMED 60（原明細は書き換えない）+ 再公開の予定 60。正しい消化額は 60（60%）
        ShiftBudgetAllocationEntity alloc = allocationWith(new BigDecimal("100"), new BigDecimal("120"));
        given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));
        com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository.ConfirmedAggregateRow confirmedRow =
                org.mockito.Mockito.mock(
                        com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository.ConfirmedAggregateRow.class);
        given(confirmedRow.getConfirmedAmount()).willReturn(new BigDecimal("60"));
        com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository.ConfirmedYenRow yenRow =
                org.mockito.Mockito.mock(
                        com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository.ConfirmedYenRow.class);
        given(yenRow.getConfirmedYen()).willReturn(new BigDecimal("60"));
        given(consumptionRepository.aggregateLiveConfirmed(List.of(ALLOCATION_ID))).willReturn(List.of(confirmedRow));
        given(consumptionRepository.aggregateLiveConfirmedYen(List.of(ALLOCATION_ID))).willReturn(List.of(yenRow));
        // 1回目は取消の確定前の差額（0・訂正番号 1）を読み、消化額を読んだ後には取消が確定している（訂正番号 2）。
        // 読み直すと差額は -60
        given(correctionQueryService.correctionVersions(List.of(ALLOCATION_ID)))
                .willReturn(java.util.Map.of(ALLOCATION_ID, 1L), java.util.Map.of(ALLOCATION_ID, 2L));
        given(correctionDeltaReader.totalOf(ALLOCATION_ID)).willReturn(BigDecimal.ZERO, new BigDecimal("-60"));

        service.evaluateAndTrigger(ALLOCATION_ID);

        // 取消前の差額（0）で判定すると 120%（80/100/120 の警告とワークフロー）になる。読み直して 60% で判定する
        verify(alertRepository, never()).saveAndFlush(any());
        verifyNoInteractions(eventPublisher, workflowRequestService);
    }

    @Test
    @DisplayName("試練75c 判定中に訂正が続いて版が揃わなければ、警告もワークフローも起こさず例外で呼出側（失敗イベント）へ返す（Codex r8 P1）")
    void 訂正が続けば副作用を起こさない() {
        ShiftBudgetAllocationEntity alloc = allocationWith(new BigDecimal("100"), new BigDecimal("150"));
        given(allocationRepository.findById(ALLOCATION_ID)).willReturn(Optional.of(alloc));
        final long[] revision = {0L};
        given(correctionQueryService.correctionVersions(List.of(ALLOCATION_ID)))
                .willAnswer(inv -> java.util.Map.of(ALLOCATION_ID, ++revision[0]));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.evaluateAndTrigger(ALLOCATION_ID))
                .isInstanceOf(com.mannschaft.app.common.BusinessException.class);
        verify(alertRepository, never()).saveAndFlush(any());
        verifyNoInteractions(eventPublisher, workflowRequestService);
    }
}
