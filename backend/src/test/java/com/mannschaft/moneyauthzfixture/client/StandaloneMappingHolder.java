package com.mannschaft.moneyauthzfixture.client;

import com.mannschaft.moneyauthzfixture.pay.EntryTargetService;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * fixture: Controller 注釈の無い独立したクラスの Mapping メソッド（陣立て書 AC-6(d) の境界 3 種目）。
 * トップレベルが Controller でないので β1 の対象外（違反にも帰属不能にもならない。S1 の保証範囲の外）。
 */
public class StandaloneMappingHolder {

    private final EntryTargetService target = new EntryTargetService();

    @GetMapping("/money-fixture/standalone")
    public long standalone(Long id) {
        return target.charge(id);
    }
}
