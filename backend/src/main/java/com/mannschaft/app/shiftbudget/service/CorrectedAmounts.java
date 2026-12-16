package com.mannschaft.app.shiftbudget.service;

import java.math.BigDecimal;

/**
 * CMP-260909-2152 訂正後の割当金額の算出（reader・閾値で共通の式）。
 *
 * <ul>
 *   <li>訂正後確定額 = 確定額の基準 + 訂正差額合計（0 以上）</li>
 *   <li>訂正後消化額 = max(0, 消化額キャッシュ − 確定額キャッシュ) + 訂正後確定額</li>
 * </ul>
 * <p>reader の確定額の基準は main（CMP-260910-1558）の「生存 CONFIRMED 明細の生合計（端数込み）」で、
 * そこへ重ねる差額は<b>丸め前</b>の差額（仕訳の丸め済み差額を重ねると全件取消でも端数が残る）。
 * 予定額部分（消化額キャッシュ − 確定額キャッシュ）は丸め済みのキャッシュどうしの差で出す。
 * 閾値はキャッシュ（丸め済み）を基準に仕訳ベースの差額を重ねる。
 * 訂正の無い割当（差額 0）は max(消化額, 確定額) になる。予定額部分の既存の端数ずれは範囲外。</p>
 */
public final class CorrectedAmounts {

    private CorrectedAmounts() {
    }

    public static BigDecimal confirmed(BigDecimal confirmedBase, BigDecimal correctionDelta) {
        return confirmedBase.add(correctionDelta).max(BigDecimal.ZERO);
    }

    /** 確定額キャッシュを基準に差額を重ねた訂正後消化額（閾値判定用）。 */
    public static BigDecimal consumed(BigDecimal consumedCache, BigDecimal confirmedCache, BigDecimal correctionDelta) {
        return consumedOver(consumedCache, confirmedCache, confirmed(confirmedCache, correctionDelta));
    }

    /** 予定額部分（キャッシュどうしの差）に、別に出した訂正後確定額を足した訂正後消化額（reader 用）。 */
    public static BigDecimal consumedOver(BigDecimal consumedCache, BigDecimal confirmedCache,
                                          BigDecimal correctedConfirmed) {
        BigDecimal cache = confirmedCache == null ? BigDecimal.ZERO : confirmedCache;
        return consumedCache.subtract(cache).max(BigDecimal.ZERO).add(correctedConfirmed);
    }
}
