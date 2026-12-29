package com.mannschaft.moneyauthzfixture.shop;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import java.math.BigDecimal;

/** fixture: 金額の列はあるが Repository が 1 つも無い Entity。登録簿に載せると AC-1 で赤（Repository 0 件）。既定の表では除外表に載せる。 */
@Entity
public class ShopUnstoredEntity {

    @Id
    private Long id;

    private BigDecimal price;
}
