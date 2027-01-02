package com.mannschaft.moneyauthzfixture.client;

import com.mannschaft.moneyauthzfixture.pay.InheritedSettlerService;
import com.mannschaft.moneyauthzfixture.pay.Settler;

/** fixture: 総称の interface 越しに継承した実装を呼ぶ部品。呼び出しの宛先は消去後の {@code Settler#settle(Object)}。 */
public class SettlerClient {

    private final Settler<Long> settler = new InheritedSettlerService();

    public void run(Long value) {
        settler.settle(value);
    }
}
