package com.mannschaft.app.billing.campaign;

import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignCodeEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignCodeRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignLifecycleAuditRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignRepository;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.common.BusinessException;
import org.springframework.web.server.ResponseStatusException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DiscountCampaignLifecycleTest {
    @Test void unavailableBillingCannotPublish() {
        var campaigns = mock(DiscountCampaignRepository.class);
        var codes = mock(DiscountCampaignCodeRepository.class);
        var audit = mock(DiscountCampaignLifecycleAuditRepository.class);
        UUID id = UUID.randomUUID();
        var campaign = DiscountCampaignEntity.builder().status("DRAFT").currentRevisionId(UUID.randomUUID()).build();
        when(campaigns.findByIdForUpdate(id)).thenReturn(Optional.of(campaign));
        var service = new DiscountCampaignLifecycle(campaigns, codes, audit, new SecretTokenVault(), Clock.systemUTC(), mock(DiscountCampaignPublicationReadiness.class));
        assertThrows(ResponseStatusException.class, () -> service.publish(id, 0, 1L, UUID.randomUUID()));
        verify(codes, never()).save(any());
        verifyNoInteractions(audit);
    }

    @Test void publicationReplayReturnsNoSecretAndStopIsIdempotent() {
        var campaigns = mock(DiscountCampaignRepository.class);
        var codes = mock(DiscountCampaignCodeRepository.class);
        var audit = mock(DiscountCampaignLifecycleAuditRepository.class);
        var ready = mock(DiscountCampaignPublicationReadiness.class);
        var vault = new SecretTokenVault();
        UUID id = UUID.randomUUID(), revision = UUID.randomUUID(), publishKey = UUID.randomUUID(), stopKey = UUID.randomUUID();
        var campaign = DiscountCampaignEntity.builder().status("DRAFT").currentRevisionId(revision).build();
        when(campaigns.findByIdForUpdate(id)).thenReturn(Optional.of(campaign));
        when(ready.canPublish(revision)).thenReturn(true);
        var service = new DiscountCampaignLifecycle(campaigns, codes, audit, vault, Clock.systemUTC(), ready);
        var initial = service.publish(id, 0, 1, publishKey);
        var captured = ArgumentCaptor.forClass(DiscountCampaignCodeEntity.class);
        verify(codes).save(captured.capture());
        var saved = captured.getValue();
        assertTrue(vault.matches(initial.code(), saved.getCodeHash()));
        assertFalse(initial.toString().contains(initial.code()));
        when(codes.findByRevisionId(revision)).thenReturn(Optional.of(saved));
        assertNull(service.publish(id, 0, 1, publishKey).code());
        assertThrows(BusinessException.class, () -> service.publish(id, 0, 1, UUID.randomUUID()));
        service.stop(id, 0, 1, stopKey);
        service.stop(id, 0, 1, stopKey);
        assertThrows(BusinessException.class, () -> service.stop(id, 0, 1, UUID.randomUUID()));
        verify(audit, times(2)).save(any());
    }
}
