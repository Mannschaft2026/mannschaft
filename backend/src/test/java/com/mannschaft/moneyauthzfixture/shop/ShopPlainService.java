package com.mannschaft.moneyauthzfixture.shop;

import org.springframework.stereotype.Service;

/** fixture: M-A の外にあり、登録簿の Repository も持たない {@code @Service}。金銭系ではない。 */
@Service
public class ShopPlainService {

    /** 金銭系でないので、認可も呼び出し元も無くても違反にしない。 */
    public void untracked(Long id) {
        if (id == null) {
            throw new IllegalArgumentException("id");
        }
    }
}
