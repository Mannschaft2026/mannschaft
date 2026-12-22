package com.mannschaft.app.billing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

/** 自動照合は停止中の小件数だけを読み、失敗した契約が残りを妨げない。 */
@ExtendWith(MockitoExtension.class)
class BillingPriceReconcileBatchTest {
    @Mock BillingPriceHoldQueryRepository queries;
    @Mock BillingContractPriceReconcileService service;

    @Test
    void queryIsBoundedAndOneFailureDoesNotSkipOtherContracts() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        given(queries.findReconcileTargets(any())).willReturn(List.of(first, second));
        given(service.reconcile(first)).willThrow(new IllegalStateException("unavailable"));
        new BillingPriceReconcileBatch(queries, service).reconcileHeldPrices();
        var page = ArgumentCaptor.forClass(Pageable.class);
        verify(queries).findReconcileTargets(page.capture());
        assertThat(page.getValue().getPageSize()).isEqualTo(10);
        assertThat(page.getValue().getPageNumber()).isZero();
        verify(service).reconcile(first);
        verify(service).reconcile(second);
    }

    @Test
    void emptyQueryDoesNotCallStripeReconciliation() {
        given(queries.findReconcileTargets(any())).willReturn(List.of());
        new BillingPriceReconcileBatch(queries, service).reconcileHeldPrices();
        verifyNoInteractions(service);
    }
}
