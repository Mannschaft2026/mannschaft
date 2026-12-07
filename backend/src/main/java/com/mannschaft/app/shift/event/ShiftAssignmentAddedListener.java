package com.mannschaft.app.shift.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.shift.service.ShiftToTaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 公開済みシフトの割当追加に伴う個人 ToDo の整備リスナー（CMP-261203-1214）。
 *
 * <p>{@link ShiftAssignmentAddedEvent} を {@code AFTER_COMMIT} で購読し、追加された人の ToDo を整える。処理は
 * {@link ShiftToTaskService#createTodosForAssignees} に任せる（割当解除で取り消した ToDo の開き直し →
 * ToDo が無い人への新規作成。終わった枠は対象外）。トランザクションは ToDo ドメインの Service に閉じる。
 * 対になる {@link ShiftAssignmentRemovedListener} は割当解除の ToDo を取り消す。</p>
 *
 * <p><b>取りこぼしの受け皿</b>: 本リスナーの失敗・{@code event-pool} の溢れによるイベントの脱落は、整合バッチ
 * {@code ShiftBudgetConsumptionReconcileBatchService}（毎日 03:30 JST）が状態だけで拾う
 * （作り漏れの作成と、割当にいるのに {@code SHIFT_UNASSIGNED} で取消済みの ToDo の開き直し）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShiftAssignmentAddedListener {

    private final ShiftToTaskService shiftToTaskService;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.DROP_WHEN_DISABLED,
            gateKeys = "FEATURE_SHIFT_ENABLED",
            reason = "対になる ShiftToTaskListener（公開時の ToDo 作成）・ShiftArchivedToTodoCancelListener・整合バッチの"
                    + "ToDo 作成も同じキーで止まるため、ToDo の生成と取消が同時に止まり、タスク側が中途半端に残る乖離は起きない。"
                    + "ドロップされた分は機能の再開後に整合バッチが状態だけで拾う")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAssignmentAdded(ShiftAssignmentAddedEvent event) {
        try {
            shiftToTaskService.createTodosForAssignees(event.getSlotId(), event.getUserIds(), event.getActorUserId());
        } catch (Exception e) {
            // ここで再送はしない（AFTER_COMMIT の非同期で、業務 TX はコミット済み）。取りこぼしは整合バッチが回収する。
            log.error("割当追加の ToDo 整備に失敗（整合バッチ shift-budget-consumption-reconcile が回収する）: "
                    + "slotId={}, users={}", event.getSlotId(), event.getUserIds(), e);
        }
    }
}
