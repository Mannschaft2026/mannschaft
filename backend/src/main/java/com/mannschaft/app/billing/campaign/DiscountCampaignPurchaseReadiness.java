package com.mannschaft.app.billing.campaign;

import java.util.UUID;

/** 購入経路・全対象価格が条件どおり利用可能かを検証する接続先。 */
public interface DiscountCampaignPurchaseReadiness {
    /**
     * 全対象の商品とスコープについて、購入・予約・決済・照合経路と、初回・継続の税込金額が
     * 提供先の制約を満たす場合だけ true。未検証・価格未確定・一部対象のみの検証は false。
     */
    boolean canAcceptPurchases(UUID revisionId);
}
