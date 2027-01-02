package com.mannschaft.moneyauthzfixture.pay;

import org.springframework.stereotype.Service;

/**
 * fixture（M-A）: 配列の引数を持つ認可なしの金銭メソッド（検分 中-1・陣立て書 AC-5）。呼び出し元が無いので γ 違反。
 *
 * <p>凍結キーの配列の引数型は {@code JavaClass#getName()} の表記（{@code [J}・{@code [Ljava.lang.String;}・{@code [[I}）になり、
 * 第 8 ストアの形式検査（Java・Python）がこれを受け付けなければならない。</p>
 */
@Service
public class ArrayParameterService {

    public long split(long[] amounts, String[] labels, int[][] grid) {
        return amounts.length + labels.length + grid.length;
    }
}
