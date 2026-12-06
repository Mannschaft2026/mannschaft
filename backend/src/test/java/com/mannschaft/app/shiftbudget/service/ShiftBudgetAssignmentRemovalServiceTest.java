package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.shiftbudget.ShiftBudgetCancelReason;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetAssignmentRemovalService.RemovalResult;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.CancellationResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

/**
 * CMP-261125-2115 検分差し戻し（重大 1）— 割当解除の予算消化取消で、ユーザーごとの失敗を握りつぶさず
 * {@link RemovalResult#failedUserIds()} で返すことを固定する。
 *
 * <p>是正前は ERROR ログを出して 0 を返していたため、呼び出し元（重なり削除バッチ）は「取り消すものが無かった」と
 * 区別できず、記録表の {@code aftermath_completed_at} を埋めて再試行の機会を失っていた。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261125-2115 割当解除の予算消化取消: 失敗をResultで返す")
class ShiftBudgetAssignmentRemovalServiceTest {

    private static final Long TEAM = 1L;
    private static final Long SLOT = 100L;
    private static final Long ORG = 50L;

    @Mock
    private ShiftBudgetConsumptionService consumptionService;
    @Mock
    private ShiftBudgetConsumptionRepository consumptionRepository;
    @Mock
    private ShiftBudgetFeatureService featureService;
    @Mock
    private AuditLogService auditLogService;
    @Mock
    private ThresholdAlertEvaluationService thresholdAlertEvaluationService;

    @InjectMocks
    private ShiftBudgetAssignmentRemovalService service;

    private static ShiftBudgetConsumptionRepository.PlannedCancellationRow row() {
        return new ShiftBudgetConsumptionRepository.PlannedCancellationRow() {
            @Override
            public Long getConsumptionId() {
                return 1L;
            }

            @Override
            public Long getAllocationId() {
                return 9L;
            }

            @Override
            public Long getOrganizationId() {
                return ORG;
            }

            @Override
            public BigDecimal getAmount() {
                return BigDecimal.TEN;
            }
        };
    }

    @Test
    @DisplayName("1 人の取消が例外でも他の人は取り消され、失敗した人は failedUserIds に入る")
    void 失敗した人を返す() {
        when(consumptionRepository.findPlannedCancellationRowsBySlotAndUser(anyLong(), anyLong()))
                .thenReturn(List.of(row()));
        when(featureService.isEnabled(ORG)).thenReturn(true);
        when(consumptionService.cancelSingleConsumption(SLOT, 7L, ShiftBudgetCancelReason.USER_UNASSIGNED))
                .thenThrow(new IllegalStateException("Allocation update failed"));
        when(consumptionService.cancelSingleConsumption(SLOT, 8L, ShiftBudgetCancelReason.USER_UNASSIGNED))
                .thenReturn(new CancellationResult(1, Map.of(ORG, 1L), Map.of(9L, ORG)));

        RemovalResult result = service.cancelPlannedForUnassignedUsers(TEAM, SLOT, List.of(7L, 8L), null);

        assertThat(result.cancelledCount()).isEqualTo(1);
        assertThat(result.failedUserIds()).containsExactly(7L);
        assertThat(result.hasFailures()).isTrue();
    }

    @Test
    @DisplayName("取り消すものが無い（フラグOFF・PLANNEDなし）は失敗ではない")
    void 対象なしは失敗ではない() {
        when(consumptionRepository.findPlannedCancellationRowsBySlotAndUser(anyLong(), anyLong()))
                .thenReturn(List.of());

        RemovalResult result = service.cancelPlannedForUnassignedUsers(TEAM, SLOT, List.of(7L), null);

        assertThat(result.cancelledCount()).isZero();
        assertThat(result.hasFailures()).isFalse();
    }
}
