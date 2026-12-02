package com.mannschaft.app.shift.service;

import org.springframework.stereotype.Service;

import java.time.LocalDate;

/**
 * 既存の「同一シフト表内で時間が重なる割当」を一回だけ片付ける処理（CMP-261125-2115・マスター裁定 R2〜R4）。
 *
 * <p><b>試練（red 先行）用の最小の骨組み。</b>全メソッドは未実装で、出陣で実装する。</p>
 *
 * <h2>契約（試練 {@code ShiftOverlapAssignmentPurgeIT} が固定する）</h2>
 * <ul>
 *   <li>入口は {@link #purge(LocalDate)}（起動時 Runner／管理バッチから呼ぶ。冪等）。{@code today} は実行日（JST）</li>
 *   <li>対象は同じシフト表の中だけ。論理削除済みの枠・シフト表は対象外。端点が接するだけは重ならない</li>
 *   <li>残す側は「先に割り当てられた側」（履歴の REVOKED 以外・deleted_at IS NULL の行の最小 created_at
 *       （CONFIRMED 行は updated_at も考慮）、無ければ枠の created_at、同値なら slot_id 小）。区間の貪欲法</li>
 *   <li>R3: 削除は slot_date &gt;= today かつシフト表が ARCHIVED 以外のものだけ。過去日・ARCHIVED は記録のみ</li>
 *   <li>R4: 削除する組は、実行時の割当解除と同じ Service 経由で PLANNED 予算消化の取消（consumed_amount 減算）・
 *       個人 ToDo の CANCELLED・履歴の REVOKED・交代依頼の CANCELLED・変更依頼の EXPIRED を行う。CONFIRMED は触らず件数を記録</li>
 *   <li>結果は記録表 {@code shift_overlap_assignment_purges} に（slot, user）1 行ずつ残す</li>
 * </ul>
 */
@Service
public class ShiftOverlapAssignmentPurgeService {

    /** 実行結果の件数。 */
    public record PurgeSummary(int purgedPairs, int recordedOnlyPairs) {
    }

    /** 復元の件数。 */
    public record RestoreSummary(int restoredPairs, int skippedAlreadyAssigned, int skippedOverlap) {
    }

    /**
     * 重なり割当を検出し、R3 の対象は外し、全件を記録表へ残す。再実行しても結果は変わらない（冪等）。
     *
     * @param today 実行日（JST）
     * @return 件数
     */
    public PurgeSummary purge(LocalDate today) {
        throw new UnsupportedOperationException("CMP-261125-2115 未実装");
    }

    /**
     * 記録表の PURGED 行を、いまの枠 JSON に<b>無ければ足す</b>形で復元する。足すときは重なり判定を通し、
     * 重なるなら足さない。JSON を丸ごと上書きしない（削除後の変更を壊さない）。
     *
     * @return 件数
     */
    public RestoreSummary restore() {
        throw new UnsupportedOperationException("CMP-261125-2115 未実装");
    }
}
