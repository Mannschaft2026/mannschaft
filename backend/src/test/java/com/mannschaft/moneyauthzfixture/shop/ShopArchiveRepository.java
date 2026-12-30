package com.mannschaft.moneyauthzfixture.shop;

import org.springframework.data.jpa.repository.JpaRepository;

/** fixture: どの Service のフィールドにもならない Repository。 */
public interface ShopArchiveRepository extends JpaRepository<ShopArchiveEntity, Long> {
}
