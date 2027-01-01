package com.mannschaft.moneyauthzfixture.catalog;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;

/** fixture: M-A の外にある、金額らしい列を持つ Entity。既定の表では除外表に理由つきで載せる（載せないと AC-2 で未分類として赤）。 */
@Entity
public class CatalogItemEntity {

    @Id
    private Long id;

    private Integer displayPrice;
}
