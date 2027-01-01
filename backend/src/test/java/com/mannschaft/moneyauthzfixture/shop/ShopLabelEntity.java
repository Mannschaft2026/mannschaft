package com.mannschaft.moneyauthzfixture.shop;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;

/** fixture: 名前は金額らしいが型が金額の型でない列（{@code String price}）と、型は数値だが名前が金額らしくない列（{@code Long count}）だけを持つ Entity。AC-2 の母集団に入らない。 */
@Entity
public class ShopLabelEntity {

    @Id
    private Long id;

    private String price;

    private Long count;
}
