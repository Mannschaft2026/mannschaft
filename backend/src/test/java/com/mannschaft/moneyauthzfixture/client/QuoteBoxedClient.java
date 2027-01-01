package com.mannschaft.moneyauthzfixture.client;

import com.mannschaft.moneyauthzfixture.pay.QuoteService;

/** fixture: {@code QuoteService#quote(Long)} だけを呼ぶ部品。 */
public class QuoteBoxedClient {

    private final QuoteService quoteService = new QuoteService();

    public long run(Long id) {
        return quoteService.quote(id);
    }
}
