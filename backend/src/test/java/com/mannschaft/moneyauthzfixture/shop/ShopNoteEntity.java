package com.mannschaft.moneyauthzfixture.shop;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;

/** fixture: 金額の型の列を持たない Entity。登録簿に載せると AC-1 で赤、除外表に載せると母集団に無い（古い除外）として AC-2 で赤。 */
@Entity
public class ShopNoteEntity {

    @Id
    private Long id;

    private String note;
}
