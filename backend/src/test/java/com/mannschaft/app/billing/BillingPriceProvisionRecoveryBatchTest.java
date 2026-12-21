package com.mannschaft.app.billing;

import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;

class BillingPriceProvisionRecoveryBatchTest {
    private final BillingPriceVersionRepository repository = mock(BillingPriceVersionRepository.class);
    private final BillingPriceProvisionRecoveryService recovery = mock(BillingPriceProvisionRecoveryService.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    @Test void disabledBeanIsNotRegisteredForManualTrigger() {
        var context = new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(BillingPriceProvisionRecoveryBatch.class);
        context.run(c -> assertThat(c).doesNotHaveBean(BillingPriceProvisionRecoveryBatch.class));
    }
    @Test void disabledNeverQueries() {
        new BillingPriceProvisionRecoveryBatch(repository, recovery, clock, false).recover();
        verifyNoInteractions(repository, recovery);
    }
    @Test void isolatesFailureAndUsesBatchActor() {
        var a = mock(BillingPriceVersionEntity.class); var b = mock(BillingPriceVersionEntity.class);
        var idA = UUID.randomUUID(); var idB = UUID.randomUUID();
        when(a.getId()).thenReturn(idA); when(b.getId()).thenReturn(idB);
        when(a.getLockVersion()).thenReturn(1L); when(b.getLockVersion()).thenReturn(2L);
        when(recovery.staleThreshold()).thenReturn(Duration.ofMinutes(9));
        when(repository.findStaleProvisioningCandidates(any(), any())).thenReturn(List.of(a,b));
        doThrow(new IllegalStateException()).when(recovery).reconcileProvision(idA,1L,null);
        new BillingPriceProvisionRecoveryBatch(repository, recovery, clock, true).recover();
        verify(recovery).reconcileProvision(idB,2L,null);
        verify(repository).findStaleProvisioningCandidates(eq(clock.instant().minus(Duration.ofMinutes(9))), any());
    }
    @Test void advancesPastFullPageAndWraps() {
        when(recovery.staleThreshold()).thenReturn(Duration.ofMinutes(9));
        var a = mock(BillingPriceVersionEntity.class); when(a.getId()).thenReturn(UUID.randomUUID()); when(a.getLockVersion()).thenReturn(1L);
        when(repository.findStaleProvisioningCandidates(any(), any())).thenReturn(java.util.Collections.nCopies(10,a), List.of());
        var batch = new BillingPriceProvisionRecoveryBatch(repository, recovery, clock, true);
        batch.recover(); batch.recover();
        var pages = org.mockito.ArgumentCaptor.forClass(Pageable.class);
        verify(repository, times(2)).findStaleProvisioningCandidates(any(), pages.capture());
        assertThat(pages.getAllValues()).extracting(Pageable::getPageNumber).containsExactly(0,1);
    }
}
