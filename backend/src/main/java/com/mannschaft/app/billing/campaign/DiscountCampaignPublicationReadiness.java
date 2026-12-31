package com.mannschaft.app.billing.campaign;

import com.mannschaft.app.billing.BillingProductKind;
import com.mannschaft.app.billing.FeatureCatalogRepository;
import com.mannschaft.app.billing.FeatureKeys;
import com.mannschaft.app.billing.PlanRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignProductRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignScopeRepository;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** カタログと購入経路の両方が確認された場合だけ公開可能にする。 */
@Component
@RequiredArgsConstructor
class DiscountCampaignPublicationReadiness {
    private final DiscountCampaignProductRepository products;
    private final DiscountCampaignScopeRepository scopes;
    private final PlanRepository plans;
    private final FeatureCatalogRepository features;
    private final ObjectProvider<DiscountCampaignPurchaseReadiness> purchaseReadiness;

    boolean canPublish(UUID revisionId) {
        var targets = products.findByRevisionId(revisionId);
        if (targets.isEmpty() || scopes.findByRevisionId(revisionId).isEmpty()) return false;
        if (targets.stream().anyMatch(p -> !"PLAN".equals(p.getProductKind()) && !"ADDON".equals(p.getProductKind()))) return false;
        var planKeys = targets.stream().filter(p -> BillingProductKind.PLAN.name().equals(p.getProductKind())).map(p -> p.getProductKey()).toList();
        var addonKeys = targets.stream().filter(p -> BillingProductKind.ADDON.name().equals(p.getProductKind())).map(p -> p.getProductKey()).toList();
        var activePlans = plans.findAllById(planKeys).stream().filter(p -> Boolean.TRUE.equals(p.getEnabled()) && !"FREE".equals(p.getPlanKey())).map(p -> p.getPlanKey()).collect(Collectors.toSet());
        var activeAddons = features.findAllById(addonKeys).stream().filter(f -> Boolean.TRUE.equals(f.getEnabled()) && Boolean.TRUE.equals(f.getAddonAvailable()))
                .filter(f -> f.getAddonPriceJpy() != null && f.getAddonPriceJpy() > 0)
                .filter(f -> !f.getFeatureKey().startsWith(FeatureKeys.CATALOG_HIDDEN_PREFIX)).map(f -> f.getFeatureKey()).collect(Collectors.toSet());
        if (!activePlans.containsAll(planKeys) || !activeAddons.containsAll(addonKeys)) return false;
        var providers = purchaseReadiness.orderedStream().toList();
        return providers.size() == 1 && providers.getFirst().canAcceptPurchases(revisionId);
    }
}
