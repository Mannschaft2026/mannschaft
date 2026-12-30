package com.mannschaft.moneyauthzfixture.shop;

import com.mannschaft.app.common.architecture.fixtures.moneyauthz.MoneyFixtureAccessGuard;
import org.springframework.stereotype.Service;

/** fixture（M-B）: 登録簿の Entity の Repository をフィールドに持つので、M-A の外でも金銭系 Service になる。 */
@Service
public class ShopLedgerService {

    private final MoneyFixtureAccessGuard guard = new MoneyFixtureAccessGuard();
    private ShopLedgerRepository ledgerRepository;

    /** 認可なし・呼び出し元なし → γ 違反（M-B）。 */
    public void adjust(Long id) {
        if (id == null || ledgerRepository == null) {
            throw new IllegalArgumentException("id");
        }
    }

    /** 自分で認可している → 違反にしない。 */
    public void adjustAuthorized(Long id) {
        guard.check(id);
    }
}
