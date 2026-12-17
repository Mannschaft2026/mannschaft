package com.mannschaft.app.shiftbudget.service;

import java.math.BigDecimal;

/**
 * CMP-260909-2152 訂正後の割当金額の算出（割当の一覧・詳細、消化サマリ、閾値判定で共通の式。F08.7 §6.8）。
 *
 * <ul>
 *   <li>訂正後確定額 = 確定額の基準 + 訂正差額合計（0 以上）</li>
 *   <li>訂正後消化額 = max(0, 消化額キャッシュ − 確定額を明細ごとに円へ丸めた合計) + 訂正後確定額</li>
 * </ul>
 * <p>確定額の基準は main（CMP-260910-1558）の「生存 CONFIRMED 明細の生合計（端数込み）」で、そこへ重ねる差額は
 * <b>丸め前</b>の差額（仕訳の丸め済み差額を重ねると全件取消でも端数が残る）。</p>
 *
 * <p>予定額部分は、消化額キャッシュ（DECIMAL(12,0)。明細ごとに円へ丸めて加減算される）から、<b>同じ丸め単位</b>の
 * 「生存 CONFIRMED 明細を明細ごとに円へ丸めた合計」を引いて出す（Codex r5 P1）。明細合計を1回だけ丸めた値を引くと、
 * 100.51円×3件（キャッシュ303円・合計の丸め302円）で全件を取り消しても予定の無い1円が残る。
 * 集計列 confirmed_amount は CMP-260910-1556 の部分適用で 0 のままずれた実例があるため使わない（CMP-260910-1558 AC-1）。
 * 訂正の無い割当（差額 0）では、確定額が消化額を超えない。</p>
 */
public final class CorrectedAmounts {

    private CorrectedAmounts() {
    }

    public static BigDecimal confirmed(BigDecimal confirmedBase, BigDecimal correctionDelta) {
        return confirmedBase.add(correctionDelta).max(BigDecimal.ZERO);
    }

    /**
     * 予定額部分（消化額キャッシュ − 生存 CONFIRMED 明細を明細ごとに円へ丸めた合計）に、別に出した訂正後確定額を
     * 足した訂正後消化額。
     *
     * @param consumedCache       消化額キャッシュ（allocation.consumed_amount）
     * @param confirmedYen        生存 CONFIRMED 明細を明細ごとに円へ丸めた合計（無ければ null／0）
     * @param correctedConfirmed  訂正後確定額（{@link #confirmed}）
     */
    public static BigDecimal consumedOver(BigDecimal consumedCache, BigDecimal confirmedYen,
                                          BigDecimal correctedConfirmed) {
        BigDecimal yen = confirmedYen == null ? BigDecimal.ZERO : confirmedYen;
        return consumedCache.subtract(yen).max(BigDecimal.ZERO).add(correctedConfirmed);
    }
}
