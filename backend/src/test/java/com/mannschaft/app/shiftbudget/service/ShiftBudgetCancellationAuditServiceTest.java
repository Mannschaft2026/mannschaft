package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.shiftbudget.ShiftBudgetCancelReason;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 取消監査の共通処理（CMP-260909-2152 r13 P2）。通常の取消リスナーと遅延回収が同じ処理で、実際に取り消した組織ごとに
 * {@code SHIFT_BUDGET_CONSUMPTION_CANCELLED} を残し、影響した割当の閾値を再判定する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-260909-2152 r13 取消監査の共通処理")
class ShiftBudgetCancellationAuditServiceTest {

    @Mock private AuditLogService auditLogService;
    @Mock private ThresholdAlertEvaluationService thresholdAlertEvaluationService;
    @Mock private ShiftBudgetFailedEventService failedEventService;

    @InjectMocks
    private ShiftBudgetCancellationAuditService service;

    @Test
    @DisplayName("通常の取消（source なし）は組織ごとに理由内訳つきで監査し、影響割当の閾値を再判定する（CMP-261021-0654 AC-6）")
    void 通常の取消は組織ごとに監査する() {
        Map<Long, Long> byOrg = new LinkedHashMap<>();
        byOrg.put(10L, 2L);
        byOrg.put(20L, 1L);
        Map<ShiftBudgetCancelReason, Long> mixed = new LinkedHashMap<>();
        mixed.put(ShiftBudgetCancelReason.RE_PUBLISHED, 1L);
        mixed.put(ShiftBudgetCancelReason.USER_UNASSIGNED, 1L);
        service.recordCancelled(500L, 77L, 9L, new ShiftBudgetConsumptionService.CancelOutcome(3, 0, 0, byOrg,
                Map.of(1L, 10L, 2L, 20L),
                Map.of(10L, mixed, 20L, Map.of(ShiftBudgetCancelReason.SHIFT_ARCHIVED, 1L))), null);

        verify(auditLogService).record(eq("SHIFT_BUDGET_CONSUMPTION_CANCELLED"), eq(9L), isNull(), eq(77L), eq(10L),
                isNull(), isNull(), isNull(), eq("{\"shift_schedule_id\":500,\"cancelled_count\":2,"
                        + "\"cancel_reasons\":{\"USER_UNASSIGNED\":1,\"RE_PUBLISHED\":1}}"));
        verify(auditLogService).record(eq("SHIFT_BUDGET_CONSUMPTION_CANCELLED"), eq(9L), isNull(), eq(77L), eq(20L),
                isNull(), isNull(), isNull(), eq("{\"shift_schedule_id\":500,\"cancelled_count\":1,\"cancel_reasons\":{\"SHIFT_ARCHIVED\":1}}"));
        verify(thresholdAlertEvaluationService).evaluateAndTrigger(1L);
        verify(thresholdAlertEvaluationService).evaluateAndTrigger(2L);
    }

    @Test
    @DisplayName("遅延回収の取消は source を付けて監査する")
    void 遅延回収はsource付きで監査する() {
        service.recordCancelled(500L, 77L, null, new ShiftBudgetConsumptionService.CancelOutcome(1, 0, 0, Map.of(10L, 1L),
                Map.of(1L, 10L), Map.of(10L, Map.of(ShiftBudgetCancelReason.SHIFT_UNPUBLISHED, 1L))),
                ShiftBudgetCancellationAuditService.SOURCE_DEFERRAL_REPLAY);

        verify(auditLogService).record(eq("SHIFT_BUDGET_CONSUMPTION_CANCELLED"), isNull(), isNull(), eq(77L), eq(10L),
                isNull(), isNull(), isNull(),
                eq("{\"shift_schedule_id\":500,\"cancelled_count\":1,\"source\":\"DEFERRAL_REPLAY\","
                        + "\"cancel_reasons\":{\"SHIFT_UNPUBLISHED\":1}}"));
    }

    @Test
    @DisplayName("r14 P2 ある組織の監査の投入が失敗しても、他の組織の監査と全割当の閾値再判定は続ける")
    void 監査の投入失敗を組織ごとに隔離する() {
        Map<Long, Long> byOrg = new LinkedHashMap<>();
        byOrg.put(10L, 1L);
        byOrg.put(20L, 1L);
        doThrow(new IllegalStateException("監査 enqueue 拒否を模す")).when(auditLogService).record(anyString(), any(), any(),
                any(), eq(10L), any(), any(), any(), any());

        service.recordCancelled(500L, 77L, null, new ShiftBudgetConsumptionService.CancelOutcome(2, 0, 0, byOrg,
                Map.of(1L, 10L, 2L, 20L), Map.of()), ShiftBudgetCancellationAuditService.SOURCE_DEFERRAL_REPLAY);

        verify(auditLogService).record(eq("SHIFT_BUDGET_CONSUMPTION_CANCELLED"), isNull(), isNull(), eq(77L), eq(20L),
                isNull(), isNull(), isNull(), anyString());
        verify(thresholdAlertEvaluationService).evaluateAndTrigger(1L);
        verify(thresholdAlertEvaluationService).evaluateAndTrigger(2L);
    }

    @Test
    @DisplayName("取消0件は監査も閾値再判定もしない")
    void 取消0件は何もしない() {
        service.recordCancelled(500L, 77L, null, ShiftBudgetConsumptionService.CancelOutcome.none(), null);

        verify(auditLogService, never()).record(anyString(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(thresholdAlertEvaluationService, never()).evaluateAndTrigger(any());
    }

    @Test
    @DisplayName("閾値の再判定が失敗しても続行し、その割当の組織で失敗イベント THRESHOLD_ALERT を残す")
    void 閾値再判定の失敗は失敗イベント() {
        doThrow(new IllegalStateException("閾値判定の障害を模す")).when(thresholdAlertEvaluationService).evaluateAndTrigger(1L);

        service.recordCancelled(500L, 77L, null, new ShiftBudgetConsumptionService.CancelOutcome(1, 0, 0, Map.of(10L, 1L),
                Map.of(1L, 10L), Map.of(10L, Map.of(ShiftBudgetCancelReason.SHIFT_DELETED, 1L))), null);

        verify(failedEventService).recordFailure(eq(10L), eq(ShiftBudgetFailedEventType.THRESHOLD_ALERT), eq(1L),
                argThat((Map<String, Object> p) -> "CANCEL_RE_EVALUATE".equals(p.get("operation"))), anyString());
    }
}
