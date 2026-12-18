package com.mannschaft.app.budget.dto;

import java.util.List;
import java.util.Set;

/**
 * 勤務枠群の締め後訂正の状態（CMP-260909-2152 Codex r10 P2）。shiftbudget の公開失効・担当外の整合取消が、
 * 実質的に生きている締め後の明細だけを「締め後の取消を促す」対象にするために使う。
 *
 * @param cancelledOriginals 元の確定明細（消化行ID）のうち、最新の訂正で取り消されているもの
 * @param liveAdds           生存する締め後追加（ADD）の勤務枠×人と計上先の割当
 */
public record ShiftBudgetSlotCorrectionState(Set<Long> cancelledOriginals, List<LiveAdd> liveAdds) {

    /** 訂正なし。 */
    public static final ShiftBudgetSlotCorrectionState EMPTY = new ShiftBudgetSlotCorrectionState(Set.of(), List.of());

    public ShiftBudgetSlotCorrectionState {
        cancelledOriginals = cancelledOriginals == null ? Set.of() : Set.copyOf(cancelledOriginals);
        liveAdds = liveAdds == null ? List.of() : List.copyOf(liveAdds);
    }

    /**
     * 生存する締め後追加。
     *
     * @param slotId       勤務枠
     * @param userId       担当者
     * @param allocationId 追加先の割当
     */
    public record LiveAdd(Long slotId, Long userId, Long allocationId) {
    }
}
