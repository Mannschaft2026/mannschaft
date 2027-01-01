package com.mannschaft.moneyauthzfixture.shop;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;

/** fixture: 金額の列と Repository（{@link ShopArchiveRepository}）はあるが、その Repository をフィールドに持つ Service が無い Entity。これだけを登録簿に載せると M-B が 0 件になり AC-1 で赤。既定の表では除外表に載せる。 */
@Entity
public class ShopArchiveEntity {

    @Id
    private Long id;

    private Long fee;
}
