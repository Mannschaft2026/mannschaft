package com.mannschaft.app.shift.service;

import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeWorker.PendingAftermath;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeWorker.SchedulePurgeResult;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeWorker.ScheduleRestoreResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;

/**
 * 既存の「同一シフト表内で時間が重なる割当」を一回だけ片付ける処理（CMP-261125-2115・マスター裁定 R2〜R4）。
 *
 * <h2>契約（試練 {@code ShiftOverlapAssignmentPurgeIT} が固定する）</h2>
 * <ul>
 *   <li>入口は {@link #purge(LocalDate)}（管理用の一回きりバッチ {@code ShiftOverlapAssignmentPurgeBatchService}
 *       から呼ぶ。冪等）。{@code today} は実行日（JST）</li>
 *   <li>対象は同じシフト表の中だけ。論理削除済みの枠・シフト表は対象外。端点が接するだけは重ならない</li>
 *   <li>残す側は「先に割り当てられた側」（履歴の REVOKED 以外・deleted_at IS NULL の行の最小時刻
 *       （CONFIRMED 行は updated_at も考慮して遅い方）、無ければ枠の created_at、同値なら slot_id 小）。区間の貪欲法</li>
 *   <li>R3: 削除は slot_date &gt;= today かつシフト表が ARCHIVED 以外のものだけ。過去日・ARCHIVED は記録のみ</li>
 *   <li>R4: 削除する組は、実行時の割当解除と同じ Service 経由で PLANNED 予算消化の取消（consumed_amount 減算）・
 *       個人 ToDo の CANCELLED を行う。履歴の REVOKED・交代依頼の CANCELLED・変更依頼の EXPIRED は枠と同じ TX。
 *       CONFIRMED は触らず件数を記録</li>
 *   <li>結果は記録表 {@code shift_overlap_assignment_purges} に（slot, user）1 行ずつ残す</li>
 * </ul>
 *
 * <h2>トランザクションの粒度</h2>
 * <p>本クラスはトランザクションを持たない走査役で、シフト表ごとに {@link ShiftOverlapAssignmentPurgeWorker} の
 * 独立した TX を呼ぶ（親を FOR UPDATE → 枠を FOR SHARE の順。実行時の割当操作と同じ作法）。予算消化・ToDo は
 * 別ドメインの Service が自分の TX を持つので、枠の TX が<b>コミットされた後</b>に呼ぶ（ロールバックされた解除の
 * 取消だけが残る事故を避ける。{@code ShiftAssignmentRemovedListener} と同じ考え方）。
 * 後始末の途中で止まっても、記録表の {@code aftermath_completed_at} が NULL の行を次の実行で続きから処理する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftOverlapAssignmentPurgeService {

    private final ShiftSlotRepository slotRepository;
    private final ShiftOverlapAssignmentPurgeWorker worker;
    private final ShiftAssignmentRemovalAftermathService aftermathService;

    /** 実行結果の件数（今回新たに記録した組の数）。 */
    public record PurgeSummary(int purgedPairs, int recordedOnlyPairs) {
    }

    /** 復元の件数。 */
    public record RestoreSummary(int restoredPairs, int skippedAlreadyAssigned, int skippedOverlap,
                                 int skippedCapacity) {
    }

    /**
     * 重なり割当を検出し、R3 の対象は外し、全件を記録表へ残す。再実行しても結果は変わらない（冪等）。
     *
     * @param today 実行日（JST）
     * @return 件数
     */
    public PurgeSummary purge(LocalDate today) {
        List<Long> scheduleIds = slotRepository.findScheduleIdsWithOverlappingAssignments();
        log.info("[ShiftOverlapPurge] 開始: 実行日={}, 重なりのあるシフト表={}件", today, scheduleIds.size());
        int purged = 0;
        int recordedOnly = 0;
        for (Long scheduleId : scheduleIds) {
            SchedulePurgeResult result = worker.purgeSchedule(scheduleId, today);
            purged += result.purgedPairs();
            recordedOnly += result.recordedOnlyPairs();
        }
        int aftermath = completeAftermath();
        log.info("[ShiftOverlapPurge] 完了: 外した組={}, 記録のみ={}, 後始末を終えた組={}", purged, recordedOnly, aftermath);
        return new PurgeSummary(purged, recordedOnly);
    }

    /**
     * 後始末（予算消化・ToDo）が未了の PURGED 行を処理する。枠の TX のコミット後に呼ぶ。
     *
     * @return 完了にした行の数
     */
    private int completeAftermath() {
        int done = 0;
        for (PendingAftermath pending : worker.findPendingAftermath()) {
            if (pending.reassigned()) {
                // 外した後に同じ枠へ戻された人の予算消化・ToDo は取り消さない（いま担当している）。
                log.warn("[ShiftOverlapPurge] 外した後に戻されたため後始末をしない: slotId={}, userId={}",
                        pending.slotId(), pending.userId());
                worker.completeAftermath(pending.recordId(), 0, 0, 0);
                done++;
                continue;
            }
            ShiftAssignmentRemovalAftermathService.Result result = aftermathService.cancelForRemovedAssignments(
                    pending.teamId(), pending.slotId(), List.of(pending.userId()), null);
            int confirmedLeft = aftermathService.countConfirmedConsumptionsLeft(pending.slotId(), pending.userId());
            worker.completeAftermath(pending.recordId(), result.consumptionsCancelled(), confirmedLeft,
                    result.todosCancelled());
            done++;
        }
        return done;
    }

    /**
     * 記録表の PURGED 行を、いまの枠 JSON に<b>無ければ足す</b>形で復元する。足すときは重なり判定を通し、
     * 重なるなら足さない。JSON を丸ごと上書きしない（削除後の変更を壊さない）。
     *
     * @return 件数
     */
    public RestoreSummary restore() {
        int restored = 0;
        int alreadyAssigned = 0;
        int overlap = 0;
        int capacity = 0;
        for (Long scheduleId : worker.findScheduleIdsToRestore()) {
            ScheduleRestoreResult result = worker.restoreSchedule(scheduleId);
            restored += result.restoredPairs();
            alreadyAssigned += result.skippedAlreadyAssigned();
            overlap += result.skippedOverlap();
            capacity += result.skippedCapacity();
        }
        log.info("[ShiftOverlapPurge] 復元の完了: 復元={}, すでにいる={}, 重なり={}, 満員={}",
                restored, alreadyAssigned, overlap, capacity);
        return new RestoreSummary(restored, alreadyAssigned, overlap, capacity);
    }
}
