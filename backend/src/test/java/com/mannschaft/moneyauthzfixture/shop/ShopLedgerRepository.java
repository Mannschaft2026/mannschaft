package com.mannschaft.moneyauthzfixture.shop;

import org.springframework.data.jpa.repository.JpaRepository;

/** fixture: 登録簿の Entity を型引数に持つ Repository（Spring Data の走査の外に置く）。 */
public interface ShopLedgerRepository extends JpaRepository<ShopLedgerEntity, Long> {
}
