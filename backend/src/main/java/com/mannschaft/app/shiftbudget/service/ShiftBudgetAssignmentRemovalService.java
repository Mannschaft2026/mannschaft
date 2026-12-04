package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.shiftbudget.ShiftBudgetCancelReason;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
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
 * 既存の重なり割当を一回きり削除する処理の双方から呼ばれる、<b>共通の取消部品</b>。取りこぼし（取消の失敗・
 * イベントの消失）は、整合バッチ {@code ShiftBudgetConsumptionReconcileBatchService} が
 * {@link #reconcileUnassignedUsers} で最終的に回収する。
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

    /** 監査ログの {@code source}: 実行時の割当解除・重なり削除バッチ。 */
    static final String SOURCE_USER_UNASSIGNED = "USER_UNASSIGNED";

    /** 監査ログの {@code source}: 整合バッチによる取りこぼしの回収。 */
    static final String SOURCE_RECONCILE_UNASSIGNED = "RECONCILE_UNASSIGNED";

    /**
     * 取消の結果。
     *
     * @param cancelledCount 取り消した PLANNED 消化の件数
     * @param failedUserIds  取消が例外で失敗したユーザー（取り消すものが無かった人は含まない）
     */
    public record RemovalResult(int cancelledCount, List<Long> failedUserIds) {

        public RemovalResult {
            failedUserIds = List.copyOf(failedUserIds);
        }

        /** 何もしなかった結果。 */
        public static RemovalResult empty() {
            return new RemovalResult(0, List.of());
        }

        /** 取消に失敗したユーザーがいるか。 */
        public boolean hasFailures() {
            return !failedUserIds.isEmpty();
        }
    }

    /** 1 ユーザー分の取消（実行時の解除と整合バッチで、取消の直前の確認だけが違う）。 */
    @FunctionalInterface
    private interface SingleCancellation {
        ShiftBudgetConsumptionService.CancellationResult cancel(Long userId);
    }

    /**
     * 外された各ユーザーの、この枠の PLANNED 消化を取り消す。
     *
     * <p>計上先の組織で F08.7 のフラグが OFF のものは取り消さない（記録側と同じ判定。{@code ShiftBudgetConsumptionCancelListener} と同じ方針）。
     * 取り消した組織ごとに監査ログ {@code SHIFT_BUDGET_CONSUMPTION_CANCELLED} を 1 件出し、影響した割当の閾値を再評価する。</p>
     *
     * <p>1 ユーザーの失敗は他のユーザーの取消を止めない。失敗したユーザーは握りつぶさず
     * {@link RemovalResult#failedUserIds()} で返す（CMP-261125-2115 検分差し戻し 重大 1）。呼び出し元は、失敗した組を
     * 完了扱いにしてはならない（重なり削除バッチは記録表の {@code aftermath_completed_at} を埋めずに次の実行で再試行する）。
     * 実行時の解除で失敗した分、およびイベント自体が失われた分は、整合バッチ
     * （{@code ShiftBudgetConsumptionReconcileBatchService#reconcileUnassignedPlannedConsumptions}）が
     * {@link #reconcileUnassignedUsers} で最終的に回収する。</p>
     *
     * @param teamId      シフト表のチームID（監査ログの文脈）
     * @param slotId      割当を外された枠
     * @param userIds     割当を外されたユーザー
     * @param actorUserId 操作者（バッチ等の自動処理では null）
     * @return 取り消した件数と、失敗したユーザー
     */
    public RemovalResult cancelPlannedForUnassignedUsers(Long teamId, Long slotId, Collection<Long> userIds,
                                                         Long actorUserId) {
        return cancelEach(teamId, slotId, userIds, actorUserId, SOURCE_USER_UNASSIGNED,
                userId -> consumptionService.cancelSingleConsumption(
                        slotId, userId, ShiftBudgetCancelReason.USER_UNASSIGNED));
    }

    /**
     * 整合バッチ用: 割当 JSON にいない人の、この枠の PLANNED 消化を取り消す（取りこぼしの最終的な受け皿）。
     *
     * <p>{@link #cancelPlannedForUnassignedUsers} と同じ部品（フラグ判定・監査ログ・閾値の再評価）を通すが、
     * 取消の TX の中で枠の行を共有ロックしてから「いまも割当 JSON にいない」ことを確かめる
     * （{@link ShiftBudgetConsumptionService#cancelPlannedIfStillUnassigned}）。検出の後に同じ人が戻された場合は取り消さない。</p>
     *
     * @param teamId          シフト表のチームID（監査ログの文脈）
     * @param slotId          枠
     * @param userIds         検出時に割当 JSON にいなかったユーザー
     * @return 取り消した件数と、失敗したユーザー
     */
    public RemovalResult reconcileUnassignedUsers(Long teamId, Long slotId, Collection<Long> userIds) {
        return cancelEach(teamId, slotId, userIds, null, SOURCE_RECONCILE_UNASSIGNED,
                userId -> consumptionService.cancelPlannedIfStillUnassigned(
                        slotId, userId, ShiftBudgetCancelReason.USER_UNASSIGNED));
    }

    private RemovalResult cancelEach(Long teamId, Long slotId, Collection<Long> userIds, Long actorUserId,
                                     String source, SingleCancellation cancellation) {
        if (userIds == null || userIds.isEmpty()) {
            return RemovalResult.empty();
        }
        Map<Long, Long> cancelledByOrganization = new LinkedHashMap<>();
        Map<Long, Long> organizationByAllocation = new LinkedHashMap<>();
        List<Long> failedUserIds = new ArrayList<>();
        int total = 0;
        for (Long userId : new LinkedHashSet<>(userIds)) {
            try {
                List<ShiftBudgetConsumptionRepository.PlannedCancellationRow> rows =
                        consumptionRepository.findPlannedCancellationRowsBySlotAndUser(slotId, userId);
                if (rows.isEmpty() || rows.stream().noneMatch(r -> featureService.isEnabled(r.getOrganizationId()))) {
                    continue;
                }
                var result = cancellation.cancel(userId);
                total += result.cancelledCount();
                result.countsByOrganization().forEach((org, n) -> cancelledByOrganization.merge(org, n, Long::sum));
                organizationByAllocation.putAll(result.organizationsByAllocation());
            } catch (Exception e) {
                // 握りつぶさない: 失敗した人を結果で返し、呼び出し元が完了扱いにしないようにする。
                failedUserIds.add(userId);
                log.error("F08.7 割当解除の予算消化取消に失敗（整合バッチ・再実行で回収）: slotId={}, userId={}, source={}",
                        slotId, userId, source, e);
            }
        }
        if (total == 0) {
            return new RemovalResult(0, failedUserIds);
        }
        for (Map.Entry<Long, Long> entry : cancelledByOrganization.entrySet()) {
            auditLogService.record(
                    AUDIT_EVENT, actorUserId, null, teamId, entry.getKey(), null, null, null,
                    String.format("{\"slot_id\":%d,\"cancelled_count\":%d,\"source\":\"%s\"}",
                            slotId, entry.getValue(), source));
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
        return new RemovalResult(total, failedUserIds);
    }

    /**
     * 指定の枠・ユーザーの、締め済み（CONFIRMED）で生存している予算消化の件数を返す（読み取りだけ）。
     *
     * <p>割当を外しても CONFIRMED は会計に届いているので取り消さない（マスター裁定 R4）。
     * 既存の重なり割当の一回きり削除が、触らなかった件数を記録表へ残して経理の手動確認に回すために使う。
     * V257（CMP-261021-0718）以降の一意制約 {@code uq_sbc_slot_user_status}
     * {@code (slot_id, user_id, active_status, deleted_at_uq)}（{@code active_status} は CANCELLED を NULL にした生成列）により、
     * 論理削除されていない CONFIRMED 行は (slot, user) あたり高々 1 件（CANCELLED は複数残りうるが数えない）。</p>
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
