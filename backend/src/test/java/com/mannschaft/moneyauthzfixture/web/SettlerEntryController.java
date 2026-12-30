package com.mannschaft.moneyauthzfixture.web;

import com.mannschaft.moneyauthzfixture.pay.InheritedSettlerService;
import com.mannschaft.moneyauthzfixture.pay.Settler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * fixture: 総称の interface 越しに、親クラスの bridge が覆う継承した金銭メソッドを局所の認可なしに呼ぶ EP（検分 高-2）→ β1 違反。
 */
@RestController
@RequestMapping("/money-fixture/settler")
public class SettlerEntryController {

    private final Settler<Long> settler = new InheritedSettlerService();

    @PostMapping("/settle")
    public void settleViaInterface(Long id) {
        settler.settle(id);
    }
}
