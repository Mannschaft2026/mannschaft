package com.mannschaft.moneyauthzfixture.client;

import com.mannschaft.app.common.architecture.fixtures.moneyauthz.MoneyFixtureAccessGuard;
import com.mannschaft.moneyauthzfixture.pay.EntryTargetService;

/** fixture: 認可してから金銭メソッドを呼ぶ部品（Controller ではない）。 */
public class EntryChargeFacade {

    private final MoneyFixtureAccessGuard guard = new MoneyFixtureAccessGuard();
    private final EntryTargetService target = new EntryTargetService();

    public long charge(Long id) {
        guard.check(id);
        return target.charge(id);
    }
}
