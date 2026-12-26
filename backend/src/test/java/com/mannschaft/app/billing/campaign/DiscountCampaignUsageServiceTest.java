package com.mannschaft.app.billing.campaign;

import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignRepository;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseEntity;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseRepository;
import com.mannschaft.app.common.BusinessException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DiscountCampaignUsageServiceTest {
    @Test void pageIsScopedAndUsesLastReturnedIdAsCursor() {
        var campaigns = mock(DiscountCampaignRepository.class);
        var purchases = mock(CampaignPurchaseRepository.class);
        UUID campaignId = UUID.randomUUID(), firstId = UUID.randomUUID();
        var first = CampaignPurchaseEntity.builder().build();
        first.setId(firstId);
        var second = CampaignPurchaseEntity.builder().build();
        second.setId(UUID.randomUUID());
        when(campaigns.existsById(campaignId)).thenReturn(true);
        when(purchases.findByCampaignIdOrderByIdAsc(eq(campaignId), any(Pageable.class))).thenReturn(List.of(first, second));
        var result = new DiscountCampaignUsageService(campaigns, purchases).list(campaignId, null, 1);
        assertEquals(1, result.getData().size());
        assertTrue(result.getMeta().isHasNext());
        assertEquals(firstId.toString(), result.getMeta().getNextCursor());
        assertThrows(BusinessException.class, () -> new DiscountCampaignUsageService(campaigns, purchases).list(campaignId, "not-uuid", 1));
    }
}
