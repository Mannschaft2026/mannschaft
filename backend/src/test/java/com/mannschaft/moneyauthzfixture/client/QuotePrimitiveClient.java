package com.mannschaft.moneyauthzfixture.client;

import com.mannschaft.moneyauthzfixture.pay.QuoteService;

/** fixture: {@code QuoteService#quote(long)} だけを呼ぶ部品。 */
public class QuotePrimitiveClient {

    private final QuoteService quoteService = new QuoteService();

    public long run(long id) {
        return quoteService.quote(id);
    }
}
