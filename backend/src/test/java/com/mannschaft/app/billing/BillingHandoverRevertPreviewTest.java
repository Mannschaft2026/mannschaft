package com.mannschaft.app.billing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillingHandoverRevertPreviewTest {

    @Mock private BillingPayerHandoverRequestRepository requests;
    @Mock private BillingContractRepository contracts;
    @Mock private BillingOperationAuthorizer authorizer;
    @InjectMocks private BillingPayerHandoverTxService handovers;

    @Test
    void 差し戻し見積は行ロックなしで確定時照合用の版と参照を返す() {
        UUID handoverId = UUID.randomUUID();
        UUID contractId = UUID.randomUUID();
        Instant updatedAt = Instant.parse("2026-12-19T05:00:00Z");
        var handover = BillingPayerHandoverRequestEntity.builder()
                .scopeKind(EntitlementScopeKind.TEAM).scopeId(60L).oldContractId(contractId)
                .status(PayerHandoverStatus.MANUAL_INTERVENTION).updatedAt(updatedAt).build();
        var contract = mock(BillingContractEntity.class);
        when(contract.getId()).thenReturn(contractId);
        when(contract.getVersion()).thenReturn(2L);
        when(contract.getPspSubscriptionRef()).thenReturn("sub_old");
        when(contract.getPspCustomerRef()).thenReturn("cus_old");
        when(requests.findById(handoverId)).thenReturn(Optional.of(handover));
        when(contracts.findByIdAndDeletedAtIsNull(contractId)).thenReturn(Optional.of(contract));

        assertThat(handovers.loadRevertContext(EntitlementScopeKind.TEAM, 60L, handoverId, 10L))
                .isEqualTo(new BillingPayerHandoverTxService.RevertContext(
                        contractId, 2L, "sub_old", "cus_old", updatedAt, null));

        verify(requests, never()).findByIdForUpdate(handoverId);
        verify(contracts, never()).findByIdForUpdate(contractId);
        verify(authorizer).requireCanPreviewHandoverReversion(10L, EntitlementScopeKind.TEAM, 60L);
        verify(authorizer, never()).requireCanManage(10L, EntitlementScopeKind.TEAM, 60L);
    }
}
