package com.mannschaft.moneyauthzfixture.pay;

import org.springframework.stereotype.Service;

/** fixture（M-A）: メソッド参照（{@code formatService::format}）だけで使われる → 救済される。 */
@Service
public class FormatService {

    public String format(Long id) {
        return "#" + id;
    }
}
