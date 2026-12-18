package com.mannschaft.app.budget.dto;

import java.math.BigDecimal;

/**
 * CMP-260909-2152 割当の丸め前の訂正差額合計と、それを読んだ時点の版（締め記録の訂正番号の合計）。
 *
 * <p>閾値判定（shiftbudget）は差額を TX の外で読み、消化額を別の TX で読む。その間に訂正（取消）と再公開が確定すると、
 * 取消前の差額と再公開後の予定額を合算してしまう。消化額を読んだ後に版を読み直し、変わっていなければ両者は同じ時点で
 * 整合した値とみなせる（訂正番号は訂正が確定するたびに必ず増える）。Codex r8 P1。</p>
 *
 * @param exact       丸め前の差額合計（訂正の無い割当は 0）
 * @param revisionSum 締め記録の訂正番号の合計（締め記録が無ければ 0）
 */
public record ShiftBudgetCorrectionDeltaVersion(BigDecimal exact, long revisionSum) {

    public static final ShiftBudgetCorrectionDeltaVersion NONE = new ShiftBudgetCorrectionDeltaVersion(BigDecimal.ZERO, 0L);

    public ShiftBudgetCorrectionDeltaVersion {
        exact = exact == null ? BigDecimal.ZERO : exact;
    }

    /** 版が同じか（差額は版に従うため、版の一致で判定する）。 */
    public boolean sameVersion(ShiftBudgetCorrectionDeltaVersion other) {
        return other != null && revisionSum == other.revisionSum;
    }
}
