package com.mannschaft.moneyauthzfixture.client;

import com.mannschaft.moneyauthzfixture.pay.Handler;
import com.mannschaft.moneyauthzfixture.pay.LongHandlerService;

/** fixture: 総称の interface 越しに呼ぶ部品。呼び出しの宛先は消去後の {@code Handler#handle(Object)}。 */
public class HandlerClient {

    private final Handler<Long> handler = new LongHandlerService();

    public void run(Long value) {
        handler.handle(value);
    }
}
