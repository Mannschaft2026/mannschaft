package com.mannschaft.app.shift.service;

import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeWorker.PendingAftermath;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeWorker.SchedulePurgeResult;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeWorker.ScheduleRestoreResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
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
 * 取消だけが残る事故を避ける。{@code ShiftAssignmentRemovedListener} と同じ考え方）。</p>
 *
 * <h2>失敗の扱い（検分差し戻し 重大 1・2）</h2>
 * <ul>
 *   <li>シフト表ごとに例外を隔離する。1 つのシフト表で例外が出ても他のシフト表は処理し、失敗したシフト表の ID を
 *       {@link PurgeSummary#failedScheduleIds()} に残す（そのシフト表の TX はロールバックされ、記録表にも行が残らないので、
 *       次の実行で最初からやり直す）</li>
 *   <li>後始末（{@link #completeAftermath()}）は {@code finally} で必ず走らせる。それ以前のシフト表で外した人の
 *       後始末が、後ろのシフト表の失敗で止まらない</li>
 *   <li>後始末で予算消化か ToDo の取消に失敗した組は、記録表の {@code aftermath_completed_at} を埋めない（NULL のまま）。
 *       次の実行で、その行を続きから処理する。件数は {@link PurgeSummary#aftermathFailedPairs()}</li>
 *   <li>部分失敗があれば入口（{@code ShiftOverlapAssignmentPurgeBatchService}）が例外にして {@code batch_job_logs} を
 *       FAILED にし、件数とシフト表の ID をエラーメッセージに残す</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftOverlapAssignmentPurgeService {

    private final ShiftSlotRepository slotRepository;
    private final ShiftOverlapAssignmentPurgeWorker worker;
    private final ShiftAssignmentRemovalAftermathService aftermathService;

    /**
     * 実行結果の件数。
     *
     * @param purgedPairs          今回新たに外した組の数
     * @param recordedOnlyPairs    今回新たに記録だけ残した組の数（過去日・ARCHIVED）
     * @param failedScheduleIds    例外で処理できなかったシフト表の ID（次の実行で最初からやり直す）
     * @param aftermathCompleted   後始末を完了にした組の数（前回までの未了分を含む）
     * @param aftermathFailedPairs 後始末で取消に失敗し、未了のまま残した組の数（次の実行で再試行する）
     */
    public record PurgeSummary(int purgedPairs, int recordedOnlyPairs, List<Long> failedScheduleIds,
                               int aftermathCompleted, int aftermathFailedPairs) {

        public PurgeSummary {
            failedScheduleIds = List.copyOf(failedScheduleIds);
        }

        /** 部分失敗があるか。 */
        public boolean hasFailures() {
            return !failedScheduleIds.isEmpty() || aftermathFailedPairs > 0;
        }
    }

    /**
     * 復元の件数。
     *
     * @param skippedNotRestorable ARCHIVED のシフト表・過去日（slot_date &lt; 実行日）の枠なので戻さなかった組の数
     */
    public record RestoreSummary(int restoredPairs, int skippedAlreadyAssigned, int skippedOverlap,
                                 int skippedCapacity, int skippedNotRestorable) {
    }

    /** 後始末の件数（内部用）。 */
    private record AftermathSummary(int completed, int failed) {
    }

    /**
     * 重なり割当を検出し、R3 の対象は外し、全件を記録表へ残す。再実行しても結果は変わらない（冪等）。
     *
     * @param today 実行日（JST）
     * @return 件数（部分失敗を含む）
     */
    public PurgeSummary purge(LocalDate today) {
        List<Long> scheduleIds = slotRepository.findScheduleIdsWithOverlappingAssignments();
        log.info("[ShiftOverlapPurge] 開始: 実行日={}, 重なりのあるシフト表={}件", today, scheduleIds.size());
        int purged = 0;
        int recordedOnly = 0;
        List<Long> failedScheduleIds = new ArrayList<>();
        AftermathSummary aftermath = new AftermathSummary(0, 0);
        try {
            for (Long scheduleId : scheduleIds) {
                try {
                    SchedulePurgeResult result = worker.purgeSchedule(scheduleId, today);
                    purged += result.purgedPairs();
                    recordedOnly += result.recordedOnlyPairs();
                } catch (RuntimeException e) {
                    // 1 つのシフト表の失敗で全体を止めない。そのシフト表の TX はロールバック済みで、次の実行でやり直す。
                    failedScheduleIds.add(scheduleId);
                    log.error("[ShiftOverlapPurge] シフト表の処理に失敗（次の実行で再試行）: scheduleId={}", scheduleId, e);
                }
            }
        } finally {
            // それ以前に外した人の後始末を、後ろの失敗で止めない。
            aftermath = completeAftermath();
        }
        log.info("[ShiftOverlapPurge] 完了: 外した組={}, 記録のみ={}, 失敗したシフト表={}, 後始末を終えた組={}, 後始末が未了の組={}",
                purged, recordedOnly, failedScheduleIds, aftermath.completed(), aftermath.failed());
        return new PurgeSummary(purged, recordedOnly, failedScheduleIds, aftermath.completed(), aftermath.failed());
    }

    /**
     * 後始末（予算消化・ToDo）が未了の PURGED 行を処理する。枠の TX のコミット後に呼ぶ。
     *
     * <p>取消に失敗した組は完了にしない（{@code aftermath_completed_at} は NULL のまま。次の実行で再試行する）。
     * 1 組の例外は他の組を止めない。</p>
     */
    private AftermathSummary completeAftermath() {
        int done = 0;
        int failed = 0;
        for (PendingAftermath pending : worker.findPendingAftermath()) {
            try {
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
                if (result.hasFailures()) {
                    failed++;
                    log.error("[ShiftOverlapPurge] 後始末の取消に失敗したため未了のまま残す（次の実行で再試行）: "
                            + "slotId={}, userId={}", pending.slotId(), pending.userId());
                    continue;
                }
                int confirmedLeft = aftermathService.countConfirmedConsumptionsLeft(pending.slotId(), pending.userId());
                worker.completeAftermath(pending.recordId(), result.consumptionsCancelled(), confirmedLeft,
                        result.todosCancelled());
                done++;
            } catch (RuntimeException e) {
                failed++;
                log.error("[ShiftOverlapPurge] 後始末に失敗したため未了のまま残す（次の実行で再試行）: slotId={}, userId={}",
                        pending.slotId(), pending.userId(), e);
            }
        }
        return new AftermathSummary(done, failed);
    }

    /**
     * 記録表の PURGED 行を、いまの枠 JSON に<b>無ければ足す</b>形で復元する。足すときは重なり判定を通し、
     * 重なるなら足さない。JSON を丸ごと上書きしない（削除後の変更を壊さない）。ARCHIVED のシフト表・
     * 過去日（{@code slot_date < today}）の枠には戻さない（{@link RestoreSummary#skippedNotRestorable()}）。
     *
     * @param operatorUserId 復元を起動した操作者（履歴の割当者 {@code assigned_by} に入れる）
     * @param today          実行日（JST）
     * @return 件数
     */
    public RestoreSummary restore(Long operatorUserId, LocalDate today) {
        int restored = 0;
        int alreadyAssigned = 0;
        int overlap = 0;
        int capacity = 0;
        int notRestorable = 0;
        for (Long scheduleId : worker.findScheduleIdsToRestore()) {
            ScheduleRestoreResult result = worker.restoreSchedule(scheduleId, operatorUserId, today);
            restored += result.restoredPairs();
            alreadyAssigned += result.skippedAlreadyAssigned();
            overlap += result.skippedOverlap();
            capacity += result.skippedCapacity();
            notRestorable += result.skippedNotRestorable();
        }
        log.info("[ShiftOverlapPurge] 復元の完了: 復元={}, すでにいる={}, 重なり={}, 満員={}, ARCHIVED・過去日={}",
                restored, alreadyAssigned, overlap, capacity, notRestorable);
        return new RestoreSummary(restored, alreadyAssigned, overlap, capacity, notRestorable);
    }
}
