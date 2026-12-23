package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionDelta;
import com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * CMP-260909-2152 割当の月次締め後訂正の差額合計を、budget から値で受け取る読取口。
 *
 * <p>閾値判定の全入口（消化記録・取消の公開リスナー、失敗イベントの再試行、訂正の再判定）が、訂正後の消化額を
 * 同じ式（{@link CorrectedAmounts}）で出すための部品。<b>{@code @Transactional} を付けない</b>：
 * 呼出側は TX に入る前にこの値を取得し、値だけを TX の中へ持ち込む（TX 内で他ドメインを呼ばない）。</p>
 */
@Component
@RequiredArgsConstructor
public class ShiftBudgetCorrectionDeltaReader {

    private final ShiftBudgetCorrectionQueryService queryService;

    /**
     * 割当の訂正差額合計（&lt;b&gt;丸め前&lt;/b&gt;。Σ exact_total − original_exact_total）。訂正の無い割当は 0。
     * 閾値判定は確定額の基準を生存 CONFIRMED の生合計（端数込み）にするため、reader と同じく丸め前の差額を重ねる。
     */
    public BigDecimal totalOf(Long allocationId) {
        return queryService.correctionDeltas(List.of(allocationId))
                .getOrDefault(allocationId, ShiftBudgetCorrectionDelta.ZERO).exact();
    }

    /** {@link #totalOf} の複数割当版（訂正の無い割当は 0。割当数に依らず1回の読取）。 */
    public Map<Long, BigDecimal> totalsOf(Collection<Long> allocationIds) {
        if (allocationIds == null || allocationIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, ShiftBudgetCorrectionDelta> deltas = queryService.correctionDeltas(allocationIds);
        Map<Long, BigDecimal> totals = new HashMap<>();
        for (Long id : allocationIds) {
            totals.put(id, deltas.getOrDefault(id, ShiftBudgetCorrectionDelta.ZERO).exact());
        }
        return totals;
    }

}
