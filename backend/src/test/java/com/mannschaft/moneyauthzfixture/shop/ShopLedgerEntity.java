package com.mannschaft.moneyauthzfixture.shop;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import java.math.BigDecimal;

/** fixture: 登録簿に載せる金銭の Entity（M-A の外）。Repository は {@link ShopLedgerRepository}、それを持つ Service は {@link ShopLedgerService}（M-B）。 */
@Entity
public class ShopLedgerEntity {

    @Id
    private Long id;

    private BigDecimal amount;
}
