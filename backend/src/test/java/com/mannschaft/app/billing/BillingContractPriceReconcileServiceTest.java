package com.mannschaft.app.billing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillingContractPriceReconcileServiceTest {
    @Mock private BillingContractPriceReconcileStateWriter writer;
    @Mock private BillingPriceObservationGateway gateway;
    @Mock private BillingContractPriceReconcileStateWriter.Plan plan;

    @Test
    void fetchRunsBetweenSeparateSnapshotAndCompleteCalls() {
        UUID id = UUID.randomUUID();
        when(writer.begin(id, 3L)).thenReturn(plan);
        when(plan.observable()).thenReturn(true);
        when(plan.subscriptionRef()).thenReturn("sub_own");
        var observation = new BillingPriceObservationGateway.Observation("sub_own", "cus_own", List.of(), true,
                BillingPriceObservationGateway.PendingChange.NO);
        when(gateway.observe("sub_own")).thenReturn(observation);
        new BillingContractPriceReconcileService(writer, gateway).reconcile(id, 3L);
        var order = inOrder(writer, gateway);
        order.verify(writer).begin(id, 3L);
        order.verify(gateway).observe("sub_own");
        order.verify(writer).complete(plan, observation);
    }

    @Test
    void failedFetchIsAnIndeterminateCompletionRatherThanSuccess() {
        UUID id = UUID.randomUUID();
        when(writer.begin(id, null)).thenReturn(plan);
        when(plan.observable()).thenReturn(true);
        when(plan.subscriptionRef()).thenReturn("sub_own");
        when(gateway.observe("sub_own")).thenThrow(new IllegalStateException("unavailable"));
        var result = new BillingContractPriceReconcileService.ReconcileResult(id, 3L, "ITEM_MISMATCH", null,
                BillingContractPriceReconcileService.Outcome.INDETERMINATE, null, null);
        when(writer.complete(plan, null)).thenReturn(result);
        assertThat(new BillingContractPriceReconcileService(writer, gateway).reconcile(id)).isSameAs(result);
        verify(writer).complete(plan, null);
    }
}
