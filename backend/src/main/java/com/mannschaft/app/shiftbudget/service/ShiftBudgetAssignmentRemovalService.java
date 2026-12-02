package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.shiftbudget.ShiftBudgetCancelReason;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * シフト枠から割当を外された人の PLANNED 予算消化を取り消す（CMP-261125-2115・マスター裁定 R4）。
 *
 * <p>実行時の割当解除（差分割当の remove・枠間移動の移動元・枠更新で外れた人・交代承認の旧担当）と、
 * 既存の重なり割当を一回きり削除する処理の双方から呼ばれる、<b>共通の取消部品</b>。
 * 消化行の取消と {@code allocation.consumed_amount} の減算は {@link ShiftBudgetConsumptionService#cancelSingleConsumption}
 * が同一 TX で対にして行い（理由は {@link ShiftBudgetCancelReason#USER_UNASSIGNED}）、本クラスはその前後の
 * 組織フラグ判定・監査ログ・閾値の再評価を担う。CONFIRMED（月次締め済み）は取り消さない。</p>
 *
 * <p>本クラスは {@code @Transactional} を持たない。取消の TX 境界は {@code ShiftBudgetConsumptionService} 側
 * （REQUIRES_NEW）にあり、呼び出し元の TX には参加しない。そのため呼び出し元は、割当解除の TX が
 * <b>コミットされた後</b>に呼ぶこと（コミット前に呼ぶと、後でロールバックされた解除の取消だけが残る）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftBudgetAssignmentRemovalService {

    private static final String AUDIT_EVENT = "SHIFT_BUDGET_CONSUMPTION_CANCELLED";

    private final ShiftBudgetConsumptionService consumptionService;
    private final ShiftBudgetConsumptionRepository consumptionRepository;
    private final ShiftBudgetFeatureService featureService;
    private final AuditLogService auditLogService;
    private final ThresholdAlertEvaluationService thresholdAlertEvaluationService;

    /**
     * 外された各ユーザーの、この枠の PLANNED 消化を取り消す。
     *
     * <p>計上先の組織で F08.7 のフラグが OFF のものは取り消さない（記録側と同じ判定。{@code ShiftBudgetConsumptionCancelListener} と同じ方針）。
     * 取り消した組織ごとに監査ログ {@code SHIFT_BUDGET_CONSUMPTION_CANCELLED} を 1 件出し、影響した割当の閾値を再評価する。
     * 1 ユーザーの失敗は他のユーザーの取消を止めず、最後に ERROR ログへ残す（次回の解除では取り消せないため、
     * 運用は {@code shift_budget_consumptions} の PLANNED 残りで検知する）。</p>
     *
     * @param teamId      シフト表のチームID（監査ログの文脈）
     * @param slotId      割当を外された枠
     * @param userIds     割当を外されたユーザー
     * @param actorUserId 操作者（バッチ等の自動処理では null）
     * @return 取り消した PLANNED 消化の件数
     */
    public int cancelPlannedForUnassignedUsers(Long teamId, Long slotId, Collection<Long> userIds,
                                               Long actorUserId) {
        if (userIds == null || userIds.isEmpty()) {
            return 0;
        }
        Map<Long, Long> cancelledByOrganization = new LinkedHashMap<>();
        Map<Long, Long> organizationByAllocation = new LinkedHashMap<>();
        int total = 0;
        for (Long userId : new LinkedHashSet<>(userIds)) {
            try {
                List<ShiftBudgetConsumptionRepository.PlannedCancellationRow> rows =
                        consumptionRepository.findPlannedCancellationRowsBySlotAndUser(slotId, userId);
                if (rows.isEmpty() || rows.stream().noneMatch(r -> featureService.isEnabled(r.getOrganizationId()))) {
                    continue;
                }
                var result = consumptionService.cancelSingleConsumption(
                        slotId, userId, ShiftBudgetCancelReason.USER_UNASSIGNED);
                total += result.cancelledCount();
                result.countsByOrganization().forEach((org, n) -> cancelledByOrganization.merge(org, n, Long::sum));
                organizationByAllocation.putAll(result.organizationsByAllocation());
            } catch (Exception e) {
                log.error("F08.7 割当解除の予算消化取消に失敗: slotId={}, userId={}", slotId, userId, e);
            }
        }
        if (total == 0) {
            return 0;
        }
        for (Map.Entry<Long, Long> entry : cancelledByOrganization.entrySet()) {
            auditLogService.record(
                    AUDIT_EVENT, actorUserId, null, teamId, entry.getKey(), null, null, null,
                    String.format("{\"slot_id\":%d,\"cancelled_count\":%d,\"source\":\"USER_UNASSIGNED\"}",
                            slotId, entry.getValue()));
        }
        Set<Long> allocationIds = organizationByAllocation.keySet();
        for (Long allocationId : allocationIds) {
            try {
                thresholdAlertEvaluationService.evaluateAndTrigger(allocationId);
            } catch (Exception e) {
                // 閾値判定の失敗で、すでに確定した取消を巻き戻さない（既存の取消 hook と同じ方針）。
                log.error("F08.7 割当解除の取消後の閾値判定に失敗（処理継続）: allocationId={}, slotId={}",
                        allocationId, slotId, e);
            }
        }
        return total;
    }

    /**
     * 指定の枠・ユーザーの、締め済み（CONFIRMED）で生存している予算消化の件数を返す（読み取りだけ）。
     *
     * <p>割当を外しても CONFIRMED は会計に届いているので取り消さない（マスター裁定 R4）。
     * 既存の重なり割当の一回きり削除が、触らなかった件数を記録表へ残して経理の手動確認に回すために使う。
     * 一意制約 {@code (slot_id, user_id, status, deleted_at_uq)} により生存行は高々 1 件。</p>
     *
     * @param slotId 割当を外された枠
     * @param userId 割当を外されたユーザー
     * @return 件数（0 または 1）
     */
    public int countConfirmedForUnassignedUser(Long slotId, Long userId) {
        return consumptionRepository.findBySlotIdAndUserIdAndStatusAndDeletedAtIsNull(
                slotId, userId, ShiftBudgetConsumptionStatus.CONFIRMED).isPresent() ? 1 : 0;
    }
}
