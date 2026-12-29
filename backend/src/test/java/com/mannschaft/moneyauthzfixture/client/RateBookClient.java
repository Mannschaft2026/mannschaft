package com.mannschaft.moneyauthzfixture.client;

import com.mannschaft.moneyauthzfixture.pay.RateBook;

/** fixture: interface の static {@code RateBook#rate} だけを呼ぶ部品（実装クラスのインスタンスメソッドは呼ばない）。 */
public class RateBookClient {

    public long run(Long id) {
        return RateBook.rate(id);
    }
}
