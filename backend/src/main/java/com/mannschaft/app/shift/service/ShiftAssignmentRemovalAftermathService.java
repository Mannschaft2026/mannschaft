package com.mannschaft.app.shift.service;

import com.mannschaft.app.shiftbudget.service.ShiftBudgetAssignmentRemovalService;
import com.mannschaft.app.todo.service.ShiftSlotTodoCancelService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Collection;

/**
 * シフト枠から割当を外された人の後始末を一箇所にまとめた部品（CMP-261125-2115・マスター裁定 R4）。
 *
 * <p>外された人について、次の 2 つを<b>正規の Service 経由</b>で行う。</p>
 * <ol>
 *   <li>PLANNED の予算消化の取消（{@code allocation.consumed_amount} の減算と監査ログ。理由 USER_UNASSIGNED）。
 *       CONFIRMED（月次締め済み）は触らない。{@link ShiftBudgetAssignmentRemovalService}</li>
 *   <li>枠に紐づく個人 ToDo（OPEN / IN_PROGRESS）の CANCELLED。{@link ShiftSlotTodoCancelService}</li>
 * </ol>
 *
 * <p><b>呼び出し元</b>: 実行時の割当解除は {@code ShiftAssignmentRemovedListener}（コミット後）。
 * 既存の重なり割当を一回きり削除する {@code ShiftOverlapAssignmentPurgeService} も、枠の割当 JSON から外した後に
 * 本部品を呼ぶ（返す件数を記録表へ残す）。</p>
 *
 * <p><b>越境の理由</b>: 予算消化と ToDo は別ドメイン（{@code shiftbudget}・{@code todo}）の業務データで、
 * 整合（残高と消化行の対・ToDo のステータス遷移）の定義はそれぞれのドメインの Service にある。
 * SQL で直接書き換えると残高が壊れ監査も残らないため、各ドメインの Service を呼ぶ
 * （前例: {@code ShiftArchivedTodoCancelService}。こちらは Repository を直接参照していた）。</p>
 *
 * <p>本クラスは {@code @Transactional} を持たない。各 Service が自分の TX を持ち、呼び出し元の TX には参加しない。
 * よって呼び出し元は、枠の割当を外す TX が<b>コミットされた後</b>に呼ぶこと。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftAssignmentRemovalAftermathService {

    private final ShiftBudgetAssignmentRemovalService budgetRemovalService;
    private final ShiftSlotTodoCancelService todoCancelService;

    /** 後始末の件数。 */
    public record Result(int consumptionsCancelled, int todosCancelled) {
    }

    /**
     * 外された人の PLANNED 予算消化と個人 ToDo を取り消す。冪等（取り消す対象が無ければ 0 件）。
     * 予算側の失敗は ToDo の取消を止めない（予算側が内部で ERROR ログへ残す）。
     *
     * @param teamId      シフト表のチームID
     * @param slotId      割当を外された枠
     * @param userIds     割当を外されたユーザー
     * @param actorUserId 操作者（自動処理では null）
     * @return 取り消した件数
     */
    public Result cancelForRemovedAssignments(Long teamId, Long slotId, Collection<Long> userIds,
                                              Long actorUserId) {
        if (userIds == null || userIds.isEmpty()) {
            return new Result(0, 0);
        }
        int consumptions = budgetRemovalService.cancelPlannedForUnassignedUsers(teamId, slotId, userIds, actorUserId);
        int todos = todoCancelService.cancelPersonalTodosForUnassignedUsers(slotId, userIds);
        log.info("割当解除の後始末: slotId={}, users={}, 予算消化取消={}, ToDo取消={}",
                slotId, userIds.size(), consumptions, todos);
        return new Result(consumptions, todos);
    }

    /**
     * 外された人の、締め済み（CONFIRMED）で取り消さなかった予算消化の件数を返す（読み取りだけ）。
     * 既存の重なり割当の一回きり削除が記録表へ件数を残すために使う。
     *
     * @param slotId 割当を外された枠
     * @param userId 割当を外されたユーザー
     * @return 件数
     */
    public int countConfirmedConsumptionsLeft(Long slotId, Long userId) {
        return budgetRemovalService.countConfirmedForUnassignedUser(slotId, userId);
    }
}
