package com.mannschaft.app.shift.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.shift.ShiftAssignedUserIds;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.service.ShiftAssignmentRemovalAftermathService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;

/**
 * 割当解除の後始末リスナー（CMP-261125-2115・R4）。{@link ShiftAssignmentRemovedEvent} を {@code AFTER_COMMIT} で購読し、
 * 外された人の PLANNED 予算消化と個人 ToDo を取り消す（{@link ShiftAssignmentRemovalAftermathService}）。
 *
 * <p>非同期で動く間に同じ人が同じ枠へ戻された場合は、その人の後始末をしない
 * （戻された人の予算消化・ToDo を取り消さないため）。</p>
 *
 * <p><b>取りこぼしの受け皿</b>: 本リスナーの失敗（例外）と、{@code event-pool}（キュー 100・AbortPolicy）が溢れて
 * イベント自体が捨てられる場合は、ここでは回収しない。整合バッチ {@code ShiftBudgetConsumptionReconcileBatchService}
 * （毎日 03:30 JST）が「割当 JSON にいない人の PLANNED 消化・個人 ToDo」を状態だけで拾って取り消す。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShiftAssignmentRemovedListener {

    private final ShiftAssignmentRemovalAftermathService aftermathService;
    private final ShiftSlotRepository slotRepository;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "予算消化の記録と取消は対であり、取消側だけ止まれば外された人の PLANNED 消化が残って予算残高が壊れる。"
                    + "ToDo の取消も割当解除と対のため、常時実行とする")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAssignmentRemoved(ShiftAssignmentRemovedEvent event) {
        try {
            List<Long> stillRemoved = slotRepository.findById(event.getSlotId())
                    .map(ShiftSlotEntity::getAssignedUserIds)
                    .map(ShiftAssignedUserIds::parse)
                    .map(current -> event.getUserIds().stream().filter(id -> !current.contains(id)).toList())
                    // 枠が論理削除済みなら、外された人の後始末は枠の削除側が扱う対象外。外された人全員を後始末する。
                    .orElse(event.getUserIds());
            ShiftAssignmentRemovalAftermathService.Result result = aftermathService.cancelForRemovedAssignments(
                    event.getTeamId(), event.getSlotId(), stillRemoved, event.getActorUserId());
            if (result.hasFailures()) {
                log.error("割当解除の後始末が一部失敗（整合バッチ shift-budget-consumption-reconcile が回収する）: "
                        + "slotId={}, failedUsers={}", event.getSlotId(), result.failedUserIds());
            }
        } catch (Exception e) {
            // ここで再送はしない（AFTER_COMMIT の非同期で、業務 TX はコミット済み）。取りこぼしは状態だけを見る
            // 整合バッチ（ShiftBudgetConsumptionReconcileBatchService の割当解除の整合）が最終的に回収する。
            log.error("割当解除の後始末に失敗（整合バッチ shift-budget-consumption-reconcile が回収する）: slotId={}, users={}",
                    event.getSlotId(), event.getUserIds(), e);
        }
    }
}
