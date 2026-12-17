package com.mannschaft.app.shiftbudget.listener;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.shift.entity.ShiftHourlyRateEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.event.ShiftPublishedEvent;
import com.mannschaft.app.shift.repository.ShiftHourlyRateRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService;
import com.mannschaft.app.shiftbudget.service.ThresholdAlertEvaluationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * {@link ShiftBudgetConsumptionRecordListener} 単体テスト（Phase 9-β）。
 *
 * <p>カバレッジ:</p>
 * <ul>
 *   <li>フィーチャーフラグ OFF → early return（消化記録なし）</li>
 *   <li>当月 allocation 不在 → WARN+no-op (Q3 御裁可)</li>
 *   <li>正常系: 全 (slot,user) を recordSingleConsumption で処理</li>
 *   <li>個別例外 (CONFIRMED 既存) → スキップして残りを継続</li>
 *   <li>致命的エラー → 例外を握りつぶして監査ログ</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ShiftBudgetConsumptionRecordListener 単体テスト")
class ShiftBudgetPublishedEventListenerTest {

    private static final Long SCHEDULE_ID = 5L;
    private static final Long TEAM_ID = 12L;
    private static final Long ORG_ID = 1L;
    private static final Long USER_ID = 100L;
    private static final Long ALLOCATION_ID = 42L;

    @Mock
    private ShiftBudgetFeatureService featureService;
    @Mock
    private ShiftBudgetAllocationRepository allocationRepository;
    @Mock
    private ShiftBudgetRateQueryRepository rateQueryRepository;
    @Mock
    private ShiftBudgetConsumptionService consumptionService;
    @Mock
    private ShiftSlotRepository slotRepository;
    @Mock
    private ShiftHourlyRateRepository hourlyRateRepository;
    @Mock
    private AuditLogService auditLogService;
    /** Phase 9-δ で追加された閾値判定 hook（テスト中は no-op で十分） */
    @Mock
    private ThresholdAlertEvaluationService thresholdAlertEvaluationService;
    /** Phase 10-β で追加された失敗イベント記録（テスト中は no-op で十分） */
    @Mock
    private com.mannschaft.app.shiftbudget.service.ShiftBudgetFailedEventService failedEventService;
    /** CMP-260910-1555 で追加された時給未設定警告のイベント publish（配送はリスナー側の責務） */
    @Mock
    private org.springframework.context.ApplicationEventPublisher eventPublisher;
    /** CMP-260909-2152 Codex r2 P1-2: 締め後に追加済みの勤務枠×人の読取（既定は空集合＝追加なし） */
    @Mock
    private com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService correctionQueryService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private ShiftBudgetConsumptionRecordListener listener;

    @BeforeEach
    void setUp() {
        listener = new ShiftBudgetConsumptionRecordListener(
                featureService, allocationRepository, rateQueryRepository,
                consumptionService, slotRepository, hourlyRateRepository,
                auditLogService, objectMapper, thresholdAlertEvaluationService, failedEventService,
                eventPublisher);
        org.springframework.test.util.ReflectionTestUtils.setField(listener, "correctionQueryService",
                correctionQueryService);
        // 共通の有効公開前提。フラグOFFでは入口に到達しないため、この2項だけ任意利用とする。
        org.mockito.Mockito.lenient().when(consumptionService.cancelOldPlannedForPublication(
                eq(SCHEDULE_ID), eq(0L), org.mockito.ArgumentMatchers.anySet()))
                .thenReturn(new ShiftBudgetConsumptionService.PublicationCleanup(true,
                        ShiftBudgetConsumptionService.CancelOutcome.none()));
        // CMP-260909-2152: 記録の結果は RecordResult。既定は記録成功（個別のテストが上書きする）
        org.mockito.Mockito.lenient().when(consumptionService.recordSingleConsumption(
                        any(), any(), any(), any(), any(), any(), any(), anyLong()))
                .thenReturn(com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.RecordResult.RECORDED);
    }

    private ShiftSlotEntity sampleSlotWithUser(Long slotId, Long userId) {
        try {
            String userIdsJson = objectMapper.writeValueAsString(List.of(userId));
            ShiftSlotEntity slot = ShiftSlotEntity.builder()
                    .scheduleId(SCHEDULE_ID)
                    .slotDate(LocalDate.of(2026, 6, 15))
                    .startTime(LocalTime.of(9, 0))
                    .endTime(LocalTime.of(13, 0))
                    .requiredCount(1)
                    .assignedUserIds(userIdsJson)
                    .build();
            // BaseEntity#id は通常 DB 採番なので、テストでは reflection で注入
            java.lang.reflect.Field idField = slot.getClass().getSuperclass().getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(slot, slotId);
            return slot;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private ShiftBudgetAllocationEntity sampleAllocation() {
        return ShiftBudgetAllocationEntity.builder()
                .organizationId(ORG_ID)
                .teamId(TEAM_ID)
                .fiscalYearId(3L)
                .budgetCategoryId(17L)
                .periodStart(LocalDate.of(2026, 6, 1))
                .periodEnd(LocalDate.of(2026, 6, 30))
                .allocatedAmount(new BigDecimal("300000"))
                .consumedAmount(BigDecimal.ZERO)
                .confirmedAmount(BigDecimal.ZERO)
                .currency("JPY")
                .createdBy(1L)
                .version(0L)
                .build();
    }

    @Test
    @DisplayName("計上先の組織のフラグ OFF → 消化を記録しない・監査も残さない")
    void フラグOFF_no_op() {
        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(eq(TEAM_ID), any()))
                .willReturn(List.of(ORG_ID));
        given(featureService.isEnabled(ORG_ID)).willReturn(false);
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(sampleSlotWithUser(7L, USER_ID)));
        given(allocationRepository.findContainingPeriod(eq(ORG_ID), eq(TEAM_ID), any()))
                .willReturn(Optional.of(allocationWithId()));

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        verify(consumptionService, never()).recordSingleConsumption(any(), any(), any(), any(), any(), any(), any(), anyLong());
        verify(auditLogService, never()).record(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("複数の親が組織全体割当を持ち計上先を一意に決められない → 任意の 1 件に計上しない")
    void 計上先が一意に決まらない_no_op() {
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(sampleSlotWithUser(7L, USER_ID)));
        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(eq(TEAM_ID), any()))
                .willReturn(List.of());
        given(allocationRepository.findOrganizationIdsWithOrgWideAllocationContaining(eq(TEAM_ID), any()))
                .willReturn(List.of(ORG_ID, ORG_ID + 1));

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        verify(featureService, never()).isEnabled(any());
        verify(consumptionService, never()).recordSingleConsumption(any(), any(), any(), any(), any(), any(), any(), anyLong());
    }

    @Test
    @DisplayName("当月 allocation 不在 → WARN+no-op (Q3 御裁可)")
    void allocation不在_no_op() {
        ShiftSlotEntity slot = sampleSlotWithUser(7L, USER_ID);
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(slot));
        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(eq(TEAM_ID), any()))
                .willReturn(List.of());
        given(allocationRepository.findOrganizationIdsWithOrgWideAllocationContaining(eq(TEAM_ID), any()))
                .willReturn(List.of());

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        // 消化記録は呼ばない（no-op）
        verify(consumptionService, never()).recordSingleConsumption(any(), any(), any(), any(), any(), any(), any(), anyLong());
        // 監査ログには 0/1 件として記録される（計上先の組織は確定しないので null）
        verify(auditLogService).record(eq("SHIFT_BUDGET_CONSUMPTION_RECORDED"),
                eq(USER_ID), eq(null), eq(TEAM_ID), eq(null),
                any(), any(), any(), any());
    }

    @Test
    @DisplayName("正常系: 各 (slot,user) で recordSingleConsumption を呼ぶ")
    void 正常系_記録呼出() {
        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(eq(TEAM_ID), any()))
                .willReturn(List.of(ORG_ID));
        given(featureService.isEnabled(ORG_ID)).willReturn(true);
        ShiftSlotEntity slot = sampleSlotWithUser(7L, USER_ID);
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(slot));
        ShiftBudgetAllocationEntity alloc = sampleAllocation();
        // findContainingPeriod は entity に id が無いとアトミック呼び出しで NPE するため reflection で id 設定
        try {
            java.lang.reflect.Field idField = alloc.getClass().getSuperclass().getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(alloc, ALLOCATION_ID);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        given(allocationRepository.findContainingPeriod(eq(ORG_ID), eq(TEAM_ID), any()))
                .willReturn(Optional.of(alloc));

        ShiftHourlyRateEntity rate = ShiftHourlyRateEntity.builder()
                .userId(USER_ID).teamId(TEAM_ID)
                .hourlyRate(new BigDecimal("1200"))
                .effectiveFrom(LocalDate.of(2026, 1, 1)).build();
        given(hourlyRateRepository.findEffectiveRate(eq(USER_ID), eq(TEAM_ID), any()))
                .willReturn(Optional.of(rate));

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        verify(consumptionService, times(1)).recordSingleConsumption(
                eq(ALLOCATION_ID), eq(SCHEDULE_ID), eq(7L), eq(USER_ID),
                eq(new BigDecimal("1200")), any(), any(), anyLong());
        verify(auditLogService).record(eq("SHIFT_BUDGET_CONSUMPTION_RECORDED"),
                eq(USER_ID), eq(null), eq(TEAM_ID), eq(ORG_ID),
                any(), any(), any(), any());
        // Phase 9-δ 追加: 各 (slot,user) PLANNED INSERT 後に閾値判定が呼ばれる
        verify(thresholdAlertEvaluationService, times(1)).evaluateAndTrigger(ALLOCATION_ID);
    }

    @Test
    @DisplayName("個別 (slot,user) が IllegalStateException → 残り継続")
    void 個別エラー_継続() {
        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(eq(TEAM_ID), any()))
                .willReturn(List.of(ORG_ID));
        given(featureService.isEnabled(ORG_ID)).willReturn(true);
        ShiftSlotEntity slot = sampleSlotWithUser(7L, USER_ID);
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(slot));
        ShiftBudgetAllocationEntity alloc = sampleAllocation();
        try {
            java.lang.reflect.Field idField = alloc.getClass().getSuperclass().getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(alloc, ALLOCATION_ID);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        given(allocationRepository.findContainingPeriod(eq(ORG_ID), eq(TEAM_ID), any()))
                .willReturn(Optional.of(alloc));
        // CMP-260910-1555: 時給未設定は消化記録の手前で skip されるようになったため、
        // 「記録処理そのものが例外を投げても残りを継続する」ことを試すには時給が引ける必要がある。
        given(hourlyRateRepository.findEffectiveRate(any(), any(), any()))
                .willReturn(Optional.of(ShiftHourlyRateEntity.builder()
                        .userId(USER_ID).teamId(TEAM_ID)
                        .hourlyRate(new BigDecimal("1000"))
                        .effectiveFrom(LocalDate.of(2026, 1, 1)).build()));

        org.mockito.BDDMockito.willThrow(new IllegalStateException("CONFIRMED record exists"))
                .given(consumptionService).recordSingleConsumption(
                        any(), any(), any(), any(), any(), any(), any(), anyLong());

        // 例外を握って監査ログ完走することを確認
        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        verify(auditLogService).record(eq("SHIFT_BUDGET_CONSUMPTION_RECORDED"),
                any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("旧世代取消の監査投入拒否でも新世代の記録を継続する")
    void 取消監査の投入拒否は新規計上を止めない() {
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(sampleSlotWithUser(7L, USER_ID)));
        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(eq(TEAM_ID), any()))
                .willReturn(List.of(ORG_ID));
        given(allocationRepository.findContainingPeriod(eq(ORG_ID), eq(TEAM_ID), any()))
                .willReturn(Optional.of(allocationWithId()));
        given(featureService.isEnabled(ORG_ID)).willReturn(true);
        given(hourlyRateRepository.findEffectiveRate(eq(USER_ID), eq(TEAM_ID), any()))
                .willReturn(Optional.of(ShiftHourlyRateEntity.builder()
                        .userId(USER_ID).teamId(TEAM_ID).hourlyRate(new BigDecimal("1200"))
                        .effectiveFrom(LocalDate.of(2026, 1, 1)).build()));
        given(consumptionService.cancelOldPlannedForPublication(SCHEDULE_ID, 2L, Set.of(ORG_ID)))
                .willReturn(new ShiftBudgetConsumptionService.PublicationCleanup(true,
                        new ShiftBudgetConsumptionService.CancelOutcome(1, 0, 0,
                                java.util.Map.of(ORG_ID, 1L), java.util.Map.of(ALLOCATION_ID, ORG_ID))));
        org.mockito.BDDMockito.willThrow(new org.springframework.core.task.TaskRejectedException("0718 audit rejected"))
                .given(auditLogService).record(eq("SHIFT_BUDGET_CONSUMPTION_CANCELLED"),
                        any(), any(), any(), any(), any(), any(), any(), any());

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID,
                java.time.LocalDateTime.now(), 2L));

        verify(consumptionService).recordSingleConsumption(eq(ALLOCATION_ID), eq(SCHEDULE_ID), eq(7L), eq(USER_ID),
                eq(new BigDecimal("1200")), any(), any(), eq(2L));
        verify(thresholdAlertEvaluationService, times(2)).evaluateAndTrigger(ALLOCATION_ID);
        verify(auditLogService).record(eq("SHIFT_BUDGET_CONSUMPTION_RECORDED"),
                any(), any(), any(), any(), any(), any(), any(), any());
        verify(auditLogService, never()).record(eq("SHIFT_BUDGET_CONSUMPTION_FAILED"),
                any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** id を設定済みの allocation を返す（findContainingPeriod のスタブ用）。 */
    private ShiftBudgetAllocationEntity allocationWithId() {
        ShiftBudgetAllocationEntity alloc = sampleAllocation();
        try {
            java.lang.reflect.Field idField = alloc.getClass().getSuperclass().getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(alloc, ALLOCATION_ID);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return alloc;
    }

    /** 時給未設定シナリオの共通スタブ（org 解決 → フラグ ON → slot 1 件 → allocation あり → 時給なし）。 */
    private void givenMissingHourlyRate() {
        givenResolvedSlotForUser();
        given(hourlyRateRepository.findEffectiveRate(eq(USER_ID), eq(TEAM_ID), any()))
                .willReturn(Optional.empty());
    }

    /** org 解決 → フラグ ON → slot 1 件 → allocation あり（時給は各テストで与える）。 */
    private void givenResolvedSlotForUser() {
        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(eq(TEAM_ID), any()))
                .willReturn(List.of(ORG_ID));
        given(featureService.isEnabled(ORG_ID)).willReturn(true);
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(sampleSlotWithUser(7L, USER_ID)));
        given(allocationRepository.findContainingPeriod(eq(ORG_ID), eq(TEAM_ID), any()))
                .willReturn(Optional.of(allocationWithId()));
    }

    @Test
    @DisplayName("CMP-260910-1555: 時給未設定 → 0 円で記録せず、消化記録をスキップする")
    void 時給未設定_0円で記録しない() {
        givenMissingHourlyRate();
        given(rateQueryRepository.findTeamSlugByTeamId(TEAM_ID)).willReturn(Optional.of("team-alpha"));

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        // 是正前は hourlyRate=0 で記録が「成功」していた。0 円の消化行を作ってはならない。
        verify(consumptionService, never()).recordSingleConsumption(
                any(), any(), any(), any(), any(), any(), any(), anyLong());
        // 記録していない以上、閾値判定を呼ぶ意味も無い（0% のまま再評価しても何も起きない）
        verify(thresholdAlertEvaluationService, never()).evaluateAndTrigger(any());
    }

    @Test
    @DisplayName("CMP-260910-1555: 時給未設定 → 警告通知イベントが publish される（黙って成功扱いにしない）")
    void 時給未設定_管理者へ通知() {
        givenMissingHourlyRate();
        given(rateQueryRepository.findTeamSlugByTeamId(TEAM_ID)).willReturn(Optional.of("team-alpha"));

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        verify(eventPublisher).publishEvent(
                eq(new com.mannschaft.app.shiftbudget.event.ShiftBudgetHourlyRateMissingEvent(
                        ORG_ID, TEAM_ID, "team-alpha", SCHEDULE_ID, List.of(USER_ID))));
    }

    @Test
    @DisplayName("CMP-260910-1555: 時給が引けたときはイベントを publish しない（誤報を出さない）")
    void 時給設定済_通知しない() {
        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(eq(TEAM_ID), any()))
                .willReturn(List.of(ORG_ID));
        given(featureService.isEnabled(ORG_ID)).willReturn(true);
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(sampleSlotWithUser(7L, USER_ID)));
        given(allocationRepository.findContainingPeriod(eq(ORG_ID), eq(TEAM_ID), any()))
                .willReturn(Optional.of(allocationWithId()));
        given(hourlyRateRepository.findEffectiveRate(eq(USER_ID), eq(TEAM_ID), any()))
                .willReturn(Optional.of(ShiftHourlyRateEntity.builder()
                        .userId(USER_ID).teamId(TEAM_ID)
                        .hourlyRate(new BigDecimal("1200"))
                        .effectiveFrom(LocalDate.of(2026, 1, 1)).build()));

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        verify(eventPublisher, never()).publishEvent(
                org.mockito.ArgumentMatchers.any(
                        com.mannschaft.app.shiftbudget.event.ShiftBudgetHourlyRateMissingEvent.class));
    }

    @Test
    @DisplayName("CMP-260910-1555: publish が失敗しても監査ログは残り hook は完走する")
    void 通知失敗でも完走() {
        givenMissingHourlyRate();
        given(rateQueryRepository.findTeamSlugByTeamId(TEAM_ID)).willReturn(Optional.empty());
        org.mockito.BDDMockito.willThrow(new RuntimeException("notification down"))
                .given(eventPublisher).publishEvent(org.mockito.ArgumentMatchers.any(
                        com.mannschaft.app.shiftbudget.event.ShiftBudgetHourlyRateMissingEvent.class));

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        // 通知の失敗を hook 全体の致命的失敗に昇格させない（消化記録の成否とは別問題）
        verify(auditLogService).record(eq("SHIFT_BUDGET_CONSUMPTION_RECORDED"),
                any(), any(), any(), any(), any(), any(), any(), any());
        verify(auditLogService, never()).record(eq("SHIFT_BUDGET_CONSUMPTION_FAILED"),
                any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("F01.2.1 監査ログと時給未設定の通知は、計上した組織ごとに分けて出る（他組織の利用者を混ぜない）")
    void 監査と通知は計上組織ごとに分かれる() throws Exception {
        Long orgY = 2L;
        Long userX = 100L;
        Long userY = 200L;
        LocalDate dateX = LocalDate.of(2026, 6, 10);
        LocalDate dateY = LocalDate.of(2026, 7, 10);
        ShiftSlotEntity slotX = slotOn(7L, userX, dateX);
        ShiftSlotEntity slotY = slotOn(8L, userY, dateY);
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(slotX, slotY));

        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(TEAM_ID, dateX))
                .willReturn(List.of(ORG_ID));
        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(TEAM_ID, dateY))
                .willReturn(List.of(orgY));
        ShiftBudgetAllocationEntity allocX = allocationWithId();
        ShiftBudgetAllocationEntity allocY = allocationWithId().toBuilder().organizationId(orgY).build();
        given(allocationRepository.findContainingPeriod(ORG_ID, TEAM_ID, dateX)).willReturn(Optional.of(allocX));
        given(allocationRepository.findContainingPeriod(orgY, TEAM_ID, dateY)).willReturn(Optional.of(allocY));
        given(featureService.isEnabled(ORG_ID)).willReturn(true);
        given(featureService.isEnabled(orgY)).willReturn(true);
        given(hourlyRateRepository.findEffectiveRate(any(), eq(TEAM_ID), any())).willReturn(Optional.empty());
        given(rateQueryRepository.findTeamSlugByTeamId(TEAM_ID)).willReturn(Optional.of("team-alpha"));

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        // 通知: 組織 X には userX だけ、組織 Y には userY だけ。相手組織の利用者を含めない
        verify(eventPublisher).publishEvent(
                eq(new com.mannschaft.app.shiftbudget.event.ShiftBudgetHourlyRateMissingEvent(
                        ORG_ID, TEAM_ID, "team-alpha", SCHEDULE_ID, List.of(userX))));
        verify(eventPublisher).publishEvent(
                eq(new com.mannschaft.app.shiftbudget.event.ShiftBudgetHourlyRateMissingEvent(
                        orgY, TEAM_ID, "team-alpha", SCHEDULE_ID, List.of(userY))));
        // 監査: 組織ごとに 1 件ずつ
        verify(auditLogService).record(eq("SHIFT_BUDGET_CONSUMPTION_RECORDED"),
                eq(USER_ID), eq(null), eq(TEAM_ID), eq(ORG_ID), any(), any(), any(), any());
        verify(auditLogService).record(eq("SHIFT_BUDGET_CONSUMPTION_RECORDED"),
                eq(USER_ID), eq(null), eq(TEAM_ID), eq(orgY), any(), any(), any(), any());
    }

    @SuppressWarnings("unchecked")
    private java.util.Map<String, Object> capturedFailurePayload() {
        org.mockito.ArgumentCaptor<java.util.Map<String, Object>> payload =
                org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
        verify(failedEventService).recordFailure(eq(ORG_ID),
                eq(com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType.CONSUMPTION_RECORD),
                eq(SCHEDULE_ID), payload.capture(), any());
        return payload.getValue();
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "CMP-261115-1821 G08: 時給 {0} は計上せず通知と組織別 failed_event に残す")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"0", "-1"})
    void 非正数の時給は計上せず通知とfailedEventに残す(String rateText) {
        givenResolvedSlotForUser();
        given(hourlyRateRepository.findEffectiveRate(eq(USER_ID), eq(TEAM_ID), any()))
                .willReturn(Optional.of(ShiftHourlyRateEntity.builder()
                        .userId(USER_ID).teamId(TEAM_ID).hourlyRate(new BigDecimal(rateText))
                        .effectiveFrom(LocalDate.of(2026, 1, 1)).build()));
        given(rateQueryRepository.findTeamSlugByTeamId(TEAM_ID)).willReturn(Optional.of("team-alpha"));

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        verify(consumptionService, never()).recordSingleConsumption(any(), any(), any(), any(), any(), any(), any(), anyLong());
        verify(eventPublisher).publishEvent(
                eq(new com.mannschaft.app.shiftbudget.event.ShiftBudgetHourlyRateMissingEvent(
                        ORG_ID, TEAM_ID, "team-alpha", SCHEDULE_ID, List.of(USER_ID))));
        java.util.Map<String, Object> payload = capturedFailurePayload();
        org.assertj.core.api.Assertions.assertThat(payload)
                .containsEntry("schema_version", 1)
                .containsEntry("reason", "NON_POSITIVE")
                .containsEntry("shift_schedule_id", SCHEDULE_ID)
                .containsEntry("team_id", TEAM_ID)
                .containsEntry("slot_id", 7L)
                .containsEntry("user_id", USER_ID)
                .containsEntry("slot_date", "2026-06-15")
                .containsEntry("allocation_id", ALLOCATION_ID)
                .containsEntry("organization_id", ORG_ID)
                .as("欠測値を 0 へ置換しない").doesNotContainKeys("hourly_rate", "hours");
    }

    @Test
    @DisplayName("CMP-261115-1821 G08: 時給行が無い場合も理由 MISSING で組織別 failed_event に残す")
    void 時給未設定はfailedEventにMISSINGで残す() {
        givenMissingHourlyRate();
        given(rateQueryRepository.findTeamSlugByTeamId(TEAM_ID)).willReturn(Optional.of("team-alpha"));

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        org.assertj.core.api.Assertions.assertThat(capturedFailurePayload())
                .containsEntry("reason", "MISSING")
                .doesNotContainKeys("hourly_rate", "hours");
    }

    @Test
    @DisplayName("CMP-261115-1821 G10: 個別の記録失敗は当該組織の failed_event に実計上入力を残し、残りの (slot,user) を続ける")
    void 個別記録失敗はfailedEventに残して続行する() throws Exception {
        long publicationGeneration = 2L;
        given(consumptionService.cancelOldPlannedForPublication(
                SCHEDULE_ID, publicationGeneration, java.util.Set.of(ORG_ID)))
                .willReturn(new ShiftBudgetConsumptionService.PublicationCleanup(true,
                        ShiftBudgetConsumptionService.CancelOutcome.none()));
        Long otherUser = 101L;
        ShiftSlotEntity slot = slotOn(7L, USER_ID, LocalDate.of(2026, 6, 15));
        ShiftSlotEntity slot2 = slotOn(8L, otherUser, LocalDate.of(2026, 6, 15));
        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(eq(TEAM_ID), any()))
                .willReturn(List.of(ORG_ID));
        given(featureService.isEnabled(ORG_ID)).willReturn(true);
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(slot, slot2));
        given(allocationRepository.findContainingPeriod(eq(ORG_ID), eq(TEAM_ID), any()))
                .willReturn(Optional.of(allocationWithId()));
        given(hourlyRateRepository.findEffectiveRate(any(), eq(TEAM_ID), any()))
                .willReturn(Optional.of(ShiftHourlyRateEntity.builder()
                        .userId(USER_ID).teamId(TEAM_ID).hourlyRate(new BigDecimal("1200"))
                        .effectiveFrom(LocalDate.of(2026, 1, 1)).build()));
        org.mockito.BDDMockito.willThrow(new RuntimeException("insert failed"))
                .given(consumptionService).recordSingleConsumption(
                        eq(ALLOCATION_ID), eq(SCHEDULE_ID), eq(7L), eq(USER_ID), any(), any(), any(), eq(publicationGeneration));

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now(),
                publicationGeneration));

        verify(consumptionService).recordSingleConsumption(
                eq(ALLOCATION_ID), eq(SCHEDULE_ID), eq(8L), eq(otherUser), any(), any(), any(), eq(publicationGeneration));
        org.assertj.core.api.Assertions.assertThat(capturedFailurePayload())
                .containsEntry("reason", "RECORD_FAILED")
                .containsEntry("publication_generation", publicationGeneration)
                .containsEntry("slot_id", 7L)
                .containsEntry("user_id", USER_ID)
                .containsEntry("hourly_rate", "1200")
                .containsEntry("hours", "4.00");
        verify(auditLogService, never()).record(eq("SHIFT_BUDGET_CONSUMPTION_FAILED"),
                any(), any(), any(), any(), any(), any(), any(), any());
    }

    // ===== CMP-260909-2152 Codex 再検分 [P2-1]: 再試行中の勤務日変更で計上先の組織が A→B に変わる =====

    private static final Long ORG_B = 2L;
    private static final Long ALLOCATION_B = 43L;
    private static final LocalDate DATE_A = LocalDate.of(2026, 6, 15);
    private static final LocalDate DATE_B = LocalDate.of(2026, 7, 15);

    /** 枠は当初 DATE_A（組織 A の割当）。A の割当で記録するとロック集合不一致になり、読み直すと DATE_B（組織 B の割当）へ移っている。 */
    private void givenSlotMovesFromOrgAToOrgB(boolean orgBEnabled) throws Exception {
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(slotOn(7L, USER_ID, DATE_A)));
        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(TEAM_ID, DATE_A))
                .willReturn(List.of(ORG_ID));
        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(TEAM_ID, DATE_B))
                .willReturn(List.of(ORG_B));
        ShiftBudgetAllocationEntity allocA = allocationWithId();
        ShiftBudgetAllocationEntity allocB = allocationWithId().toBuilder().organizationId(ORG_B)
                .periodStart(LocalDate.of(2026, 7, 1)).periodEnd(LocalDate.of(2026, 7, 31)).build();
        java.lang.reflect.Field idField = allocB.getClass().getSuperclass().getDeclaredField("id");
        idField.setAccessible(true);
        idField.set(allocB, ALLOCATION_B);
        given(allocationRepository.findContainingPeriod(ORG_ID, TEAM_ID, DATE_A)).willReturn(Optional.of(allocA));
        org.mockito.Mockito.lenient().when(allocationRepository.findContainingPeriod(ORG_B, TEAM_ID, DATE_B))
                .thenReturn(Optional.of(allocB));
        given(featureService.isEnabled(ORG_ID)).willReturn(true);
        given(featureService.isEnabled(ORG_B)).willReturn(orgBEnabled);
        org.mockito.Mockito.lenient().when(hourlyRateRepository.findEffectiveRate(eq(USER_ID), eq(TEAM_ID), any()))
                .thenReturn(Optional.of(ShiftHourlyRateEntity.builder()
                        .userId(USER_ID).teamId(TEAM_ID).hourlyRate(new BigDecimal("1200"))
                        .effectiveFrom(LocalDate.of(2026, 1, 1)).build()));
        org.mockito.BDDMockito.willThrow(new com.mannschaft.app.shiftbudget.service.ShiftBudgetLockSetChangedException("moved"))
                .given(consumptionService).recordSingleConsumption(
                        eq(ALLOCATION_ID), eq(SCHEDULE_ID), eq(7L), eq(USER_ID), any(), any(), eq(DATE_A), anyLong());
        given(rateQueryRepository.findSlotSchedule(7L)).willReturn(Optional.of(
                new ShiftBudgetRateQueryRepository.SlotSchedule(DATE_B, LocalTime.of(9, 0), LocalTime.of(13, 0))));
    }

    @Test
    @DisplayName("CMP-260909-2152 P2-1: 再解決後の組織 B が機能 OFF なら B の割当へ記録せず、A にも B にも監査を残さない")
    void 再解決後の組織が機能OFFなら記録しない() throws Exception {
        givenSlotMovesFromOrgAToOrgB(false);

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        verify(consumptionService, never()).recordSingleConsumption(
                eq(ALLOCATION_B), any(), any(), any(), any(), any(), any(), anyLong());
        verify(auditLogService, never()).record(eq("SHIFT_BUDGET_CONSUMPTION_RECORDED"),
                any(), any(), any(), eq(ORG_ID), any(), any(), any(), any());
        verify(auditLogService, never()).record(eq("SHIFT_BUDGET_CONSUMPTION_RECORDED"),
                any(), any(), any(), eq(ORG_B), any(), any(), any(), any());
        verify(failedEventService, never()).recordFailure(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("CMP-260909-2152 P2-1: 再解決後の組織 B が機能 ON なら B へ記録し、監査・閾値判定は B に帰属する（A に残さない）")
    void 再解決後の組織へ集計と監査を帰属させる() throws Exception {
        givenSlotMovesFromOrgAToOrgB(true);

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        verify(consumptionService).recordSingleConsumption(
                eq(ALLOCATION_B), eq(SCHEDULE_ID), eq(7L), eq(USER_ID), any(), any(), eq(DATE_B), anyLong());
        verify(auditLogService).record(eq("SHIFT_BUDGET_CONSUMPTION_RECORDED"),
                eq(USER_ID), eq(null), eq(TEAM_ID), eq(ORG_B), any(), any(), any(),
                org.mockito.ArgumentMatchers.contains("\"recorded_count\":1"));
        verify(auditLogService, never()).record(eq("SHIFT_BUDGET_CONSUMPTION_RECORDED"),
                any(), any(), any(), eq(ORG_ID), any(), any(), any(), any());
        verify(thresholdAlertEvaluationService).evaluateAndTrigger(ALLOCATION_B);
    }

    @Test
    @DisplayName("CMP-260909-2152 P2-1: 再解決後の組織 B で記録が失敗したら、失敗イベントは B に B の割当・勤務日で残す")
    void 再解決後の記録失敗は組織Bに帰属する() throws Exception {
        givenSlotMovesFromOrgAToOrgB(true);
        org.mockito.BDDMockito.willThrow(new RuntimeException("insert failed"))
                .given(consumptionService).recordSingleConsumption(
                        eq(ALLOCATION_B), eq(SCHEDULE_ID), eq(7L), eq(USER_ID), any(), any(), eq(DATE_B), anyLong());

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<java.util.Map<String, Object>> payload =
                org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
        verify(failedEventService).recordFailure(eq(ORG_B),
                eq(com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType.CONSUMPTION_RECORD),
                eq(SCHEDULE_ID), payload.capture(), any());
        org.assertj.core.api.Assertions.assertThat(payload.getValue())
                .containsEntry("organization_id", ORG_B)
                .containsEntry("allocation_id", ALLOCATION_B)
                .containsEntry("slot_date", "2026-07-15");
        verify(failedEventService, never()).recordFailure(eq(ORG_ID), any(), any(), any(), any());
    }

    @Test
    @DisplayName("CMP-260909-2152 Codex 検分 P2: 再試行で勤務日と時刻が同時に変わったら、新しい勤務枠の時間（8h→4h）で記録する")
    void 再試行で勤務日と時刻が同時に変わったら新しい枠の時間で記録する() throws Exception {
        givenSlotMovesFromOrgAToOrgB(true);
        // 最初に読んだ枠は 9:00-17:00（8時間）。読み直すと別日の 9:00-13:00（4時間）へ変わっている
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(slotOn(7L, USER_ID, DATE_A, LocalTime.of(9, 0), LocalTime.of(17, 0))));

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        // 初回は最初の枠の 8 時間で試み、ロック集合不一致で再試行する
        verify(consumptionService).recordSingleConsumption(
                eq(ALLOCATION_ID), eq(SCHEDULE_ID), eq(7L), eq(USER_ID), any(),
                org.mockito.ArgumentMatchers.argThat(h -> h.compareTo(new BigDecimal("8")) == 0), eq(DATE_A), anyLong());
        // 再試行は新しい勤務日・新しい時給・新しい勤務時間（4 時間）で記録する（金額 = 1200 × 4）
        verify(consumptionService).recordSingleConsumption(
                eq(ALLOCATION_B), eq(SCHEDULE_ID), eq(7L), eq(USER_ID),
                org.mockito.ArgumentMatchers.argThat(r -> r.compareTo(new BigDecimal("1200")) == 0),
                org.mockito.ArgumentMatchers.argThat(h -> h.compareTo(new BigDecimal("4")) == 0), eq(DATE_B), anyLong());
        verify(consumptionService, never()).recordSingleConsumption(
                eq(ALLOCATION_B), any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.argThat(h -> h.compareTo(new BigDecimal("8")) == 0), any(), anyLong());
    }

    @Test
    @DisplayName("CMP-260909-2152 Codex 検分 P2: 勤務日は同じで時刻だけ変わった（記録側が不一致を返した）ときも新しい時間で記録し直す")
    void 時刻だけ変わった枠は新しい時間で記録し直す() throws Exception {
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(slotOn(7L, USER_ID, DATE_A, LocalTime.of(9, 0), LocalTime.of(17, 0))));
        given(allocationRepository.findOrganizationIdsWithTeamAllocationContaining(TEAM_ID, DATE_A))
                .willReturn(List.of(ORG_ID));
        given(allocationRepository.findContainingPeriod(ORG_ID, TEAM_ID, DATE_A)).willReturn(Optional.of(allocationWithId()));
        given(featureService.isEnabled(ORG_ID)).willReturn(true);
        given(hourlyRateRepository.findEffectiveRate(eq(USER_ID), eq(TEAM_ID), eq(DATE_A)))
                .willReturn(Optional.of(ShiftHourlyRateEntity.builder()
                        .userId(USER_ID).teamId(TEAM_ID).hourlyRate(new BigDecimal("1200"))
                        .effectiveFrom(LocalDate.of(2026, 1, 1)).build()));
        org.mockito.BDDMockito.willThrow(new com.mannschaft.app.shiftbudget.service.ShiftBudgetLockSetChangedException("time"))
                .given(consumptionService).recordSingleConsumption(eq(ALLOCATION_ID), eq(SCHEDULE_ID), eq(7L), eq(USER_ID),
                        any(), org.mockito.ArgumentMatchers.argThat(h -> h.compareTo(new BigDecimal("8")) == 0), eq(DATE_A), anyLong());
        given(rateQueryRepository.findSlotSchedule(7L)).willReturn(Optional.of(
                new ShiftBudgetRateQueryRepository.SlotSchedule(DATE_A, LocalTime.of(9, 0), LocalTime.of(13, 0))));

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        verify(consumptionService).recordSingleConsumption(eq(ALLOCATION_ID), eq(SCHEDULE_ID), eq(7L), eq(USER_ID),
                any(), org.mockito.ArgumentMatchers.argThat(h -> h.compareTo(new BigDecimal("4")) == 0), eq(DATE_A), anyLong());
    }

    @Test
    @DisplayName("CMP-260909-2152 Codex 検分 P2: 再試行後の記録失敗の failed_event には新しい枠の勤務時間を残す")
    void 再試行後の記録失敗には新しい枠の時間を残す() throws Exception {
        givenSlotMovesFromOrgAToOrgB(true);
        given(slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(SCHEDULE_ID))
                .willReturn(List.of(slotOn(7L, USER_ID, DATE_A, LocalTime.of(9, 0), LocalTime.of(17, 0))));
        org.mockito.BDDMockito.willThrow(new RuntimeException("insert failed"))
                .given(consumptionService).recordSingleConsumption(
                        eq(ALLOCATION_B), eq(SCHEDULE_ID), eq(7L), eq(USER_ID), any(), any(), eq(DATE_B), anyLong());

        listener.onShiftPublished(new ShiftPublishedEvent(SCHEDULE_ID, TEAM_ID, USER_ID, java.time.LocalDateTime.now()));

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<java.util.Map<String, Object>> payload =
                org.mockito.ArgumentCaptor.forClass(java.util.Map.class);
        verify(failedEventService).recordFailure(eq(ORG_B),
                eq(com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType.CONSUMPTION_RECORD),
                eq(SCHEDULE_ID), payload.capture(), any());
        org.assertj.core.api.Assertions.assertThat(payload.getValue())
                .containsEntry("hours", "4.00")
                .containsEntry("slot_date", "2026-07-15");
    }

    private ShiftSlotEntity slotOn(Long slotId, Long userId, LocalDate date) throws Exception {
        return slotOn(slotId, userId, date, LocalTime.of(9, 0), LocalTime.of(13, 0));
    }

    private ShiftSlotEntity slotOn(Long slotId, Long userId, LocalDate date, LocalTime start, LocalTime end)
            throws Exception {
        ShiftSlotEntity slot = ShiftSlotEntity.builder()
                .scheduleId(SCHEDULE_ID)
                .slotDate(date)
                .startTime(start)
                .endTime(end)
                .requiredCount(1)
                .assignedUserIds(objectMapper.writeValueAsString(List.of(userId)))
                .build();
        java.lang.reflect.Field idField = slot.getClass().getSuperclass().getDeclaredField("id");
        idField.setAccessible(true);
        idField.set(slot, slotId);
        return slot;
    }
}
