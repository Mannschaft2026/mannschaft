package com.mannschaft.app.billing.campaign;

import com.mannschaft.app.billing.FeatureCatalogRepository;
import com.mannschaft.app.billing.PlanEntity;
import com.mannschaft.app.billing.PlanRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignProductEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignProductRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignScopeEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignScopeRepository;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class DiscountCampaignPublicationReadinessTest {
    @Test void validPaidTargetStillRequiresVerifiedPurchaseProvider() {
        var products = mock(DiscountCampaignProductRepository.class);
        var scopes = mock(DiscountCampaignScopeRepository.class);
        var plans = mock(PlanRepository.class);
        var features = mock(FeatureCatalogRepository.class);
        @SuppressWarnings("unchecked") ObjectProvider<DiscountCampaignPurchaseReadiness> providers = mock(ObjectProvider.class);
        UUID revision = UUID.randomUUID();
        when(products.findByRevisionId(revision)).thenReturn(List.of(DiscountCampaignProductEntity.builder().productKind("PLAN").productKey("FULL").build()));
        when(scopes.findByRevisionId(revision)).thenReturn(List.of(DiscountCampaignScopeEntity.builder().scopeKind("ORG").build()));
        when(plans.findAllById(List.of("FULL"))).thenReturn(List.of(PlanEntity.builder().planKey("FULL").enabled(true).build()));
        var readiness = new DiscountCampaignPublicationReadiness(products, scopes, plans, features, providers);
        when(providers.orderedStream()).thenAnswer(invocation -> Stream.empty());
        assertFalse(readiness.canPublish(revision));
        when(providers.orderedStream()).thenAnswer(invocation -> Stream.of((DiscountCampaignPurchaseReadiness) id -> true));
        assertTrue(readiness.canPublish(revision));
        when(plans.findAllById(List.of("FULL"))).thenReturn(List.of(PlanEntity.builder().planKey("FULL").enabled(false).build()));
        assertFalse(readiness.canPublish(revision));
    }
}
