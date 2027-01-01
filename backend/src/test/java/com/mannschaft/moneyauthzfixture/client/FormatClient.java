package com.mannschaft.moneyauthzfixture.client;

import com.mannschaft.moneyauthzfixture.pay.FormatService;
import java.util.List;

/** fixture: 金銭メソッドをメソッド参照（{@code formatService::format}）でだけ使う部品。 */
public class FormatClient {

    private final FormatService formatService = new FormatService();

    public List<String> run(List<Long> ids) {
        return ids.stream().map(formatService::format).toList();
    }
}
