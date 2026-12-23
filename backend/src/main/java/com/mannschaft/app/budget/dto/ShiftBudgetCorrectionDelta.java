package com.mannschaft.app.budget.dto;

import java.math.BigDecimal;

/**
 * CMP-260909-2152 割当ひとつぶんの訂正差額（全締め期間の合計）。
 *
 * <p>reader の確定額は main（CMP-260910-1558）で「生存 CONFIRMED 明細の生合計（端数込み）」になったため、
 * 訂正後確定額はその生合計に<b>丸め前の差額</b>（{@code exact}）を重ねて出す。仕訳の丸め済み差額（{@code posted}）を
 * 重ねると、全件取消でも端数（例 301.47 − 301 = 0.47）が残る。{@code posted} は画面の「訂正差額」欄と、
 * キャッシュ（丸め済みの月合計）で判定する閾値に使う。</p>
 *
 * @param posted 仕訳ベースの差額合計（Σ 訂正後の月合計 − 締めた時点の月合計。丸め済み）
 * @param exact  丸め前の差額合計（Σ 訂正後の月合計（丸め前） − 締めた時点の月合計（丸め前））
 */
public record ShiftBudgetCorrectionDelta(BigDecimal posted, BigDecimal exact) {

    public static final ShiftBudgetCorrectionDelta ZERO = new ShiftBudgetCorrectionDelta(BigDecimal.ZERO, BigDecimal.ZERO);

    public ShiftBudgetCorrectionDelta {
        posted = posted == null ? BigDecimal.ZERO : posted;
        exact = exact == null ? BigDecimal.ZERO : exact;
    }
}
