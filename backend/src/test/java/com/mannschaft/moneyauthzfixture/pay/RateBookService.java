package com.mannschaft.moneyauthzfixture.pay;

import org.springframework.stereotype.Service;

/**
 * fixture（M-A）: 実装先 interface の static と同名・同引数のインスタンスメソッドを持つ金銭 Service（検分 高-1）。
 *
 * <p>{@link #rate} は {@link RateBook#rate} を上書きしない（interface の static は継承されない）。本番に呼び出し元が無く
 * 認可も無いので γ 違反。{@code RateBook.rate} への static 呼び出しで救済してはならない。</p>
 */
@Service
public class RateBookService implements RateBook {

    public long rate(Long id) {
        return id == null ? 0L : id * 3;
    }
}
