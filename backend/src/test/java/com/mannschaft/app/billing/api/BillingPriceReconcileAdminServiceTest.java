package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.*;
import com.mannschaft.app.billing.BillingContractPriceReconcileService.Outcome;
import com.mannschaft.app.billing.BillingContractPriceReconcileService.ReconcileResult;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

/** 保存済み表示と、新しい観測の意味を混同しない。 */
@ExtendWith(MockitoExtension.class)
class BillingPriceReconcileAdminServiceTest {
    @Mock BillingPriceHoldQueryRepository queries;
    @Mock BillingContractRepository contracts;
    @Mock BillingPriceBandVersionRepository bands;
    @Mock BillingContractPriceReconcileService reconciliation;
    private final UUID id = UUID.randomUUID();

    @Test
    void listClampsSizeAndDoesNotReconcileExternally() {
        given(queries.findHolds(eq(id), any())).willReturn(new PageImpl<>(List.of(contract("ITEM_MISMATCH", 4L))));
        var result = service().list(id, 0, 1000);
        var page = ArgumentCaptor.forClass(Pageable.class);
        verify(queries).findHolds(eq(id), page.capture());
        assertThat(page.getValue().getPageSize()).isEqualTo(100);
        assertThat(result.getItems()).hasSize(1);
        assertThat(result.getItems().getFirst().getExpectedUnitAmount()).isNull();
        assertThat(result.getItems().getFirst().getObservedUnitAmount()).isNull();
        verifyNoInteractions(reconciliation, bands);
    }

    @Test
    void emptyAndInvalidPagesDoNotContactStripe() {
        given(queries.findHolds(isNull(), any())).willReturn(new PageImpl<>(List.of()));
        assertThat(service().list(null, 0, 20).getItems()).isEmpty();
        assertThatThrownBy(() -> service().list(null, -1, 20)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(reconciliation, bands);
    }

    @Test
    void matchedObservationCannotClaimRecoveryWhileTheHoldStillExists() {
        given(reconciliation.reconcile(id)).willReturn(result(Outcome.MATCHED, 4));
        given(contracts.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(contract("ITEM_MISMATCH", 4L)));
        var response = service().reconcile(id);
        assertThat(response.getStatus()).isEqualTo("HELD");
        assertThat(response.getReason()).isEqualTo("ITEM_MISMATCH");
        assertThat(response.getObservedUnitAmount()).isEqualTo("1234.5");
    }

    @Test
    void transientFailureKeepsTheReasonAndDoesNotClaimRecovery() {
        given(reconciliation.reconcile(id)).willReturn(result(Outcome.INDETERMINATE, 4));
        given(contracts.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(contract("ITEM_MISMATCH", 4L)));
        var response = service().reconcile(id);
        assertThat(response.getStatus()).isEqualTo("UNVERIFIED");
        assertThat(response.getObservedUnitAmount()).isNull();
        assertThat(response.getObservedCurrency()).isNull();
    }

    @Test
    void newerContractStateHidesAnOutdatedObservedAmount() {
        given(reconciliation.reconcile(id)).willReturn(result(Outcome.MATCHED, 4));
        given(contracts.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(contract(null, 5L)));
        var response = service().reconcile(id);
        assertThat(response.getStatus()).isEqualTo("UNVERIFIED");
        assertThat(response.getObservedUnitAmount()).isNull();
        assertThat(response.getObservedCurrency()).isNull();
    }

    @Test
    void aNewerCheckWithTheSameVersionAlsoHidesTheOldObservation() {
        given(reconciliation.reconcile(id)).willReturn(result(Outcome.MATCHED, 4));
        var current = contract(null, 4L);
        current.setPriceReconcileCheckedAt(Instant.EPOCH.plusNanos(1000));
        given(contracts.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(current));
        var response = service().reconcile(id);
        assertThat(response.getStatus()).isEqualTo("UNVERIFIED");
        assertThat(response.getObservedUnitAmount()).isNull();
        assertThat(response.getObservedCurrency()).isNull();
    }

    @Test
    void confirmedMatchAndPersistedClearedHoldCanReportRecovery() {
        given(reconciliation.reconcile(id)).willReturn(result(Outcome.MATCHED, 4));
        given(contracts.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(contract(null, 4L)));
        assertThat(service().reconcile(id).getStatus()).isEqualTo("RECOVERED");
    }

    @Test
    void differentCurrenciesAreNotDisplayedAsTheSameCurrency() {
        UUID bandId = UUID.randomUUID();
        var contract = contract("ITEM_MISMATCH", 4L);
        contract.setPriceBandVersionId(bandId);
        var band = BillingPriceBandVersionEntity.builder().inputAmount(9_007_199_254_740_993L).currency("JPY").build();
        band.setId(bandId);
        given(reconciliation.reconcile(id)).willReturn(new ReconcileResult(id, 4L, "ITEM_MISMATCH", Instant.EPOCH,
                Outcome.MISMATCHED, new BigDecimal("1234.567890123456789"), "USD"));
        given(contracts.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(contract));
        given(bands.findByIdAndDeletedAtIsNull(bandId)).willReturn(Optional.of(band));
        var response = service().reconcile(id);
        assertThat(response.getExpectedUnitAmount()).isEqualTo("9007199254740993");
        assertThat(response.getCurrency()).isEqualTo("JPY");
        assertThat(response.getObservedUnitAmount()).isEqualTo("1234.567890123456789");
        assertThat(response.getObservedCurrency()).isEqualTo("USD");
        assertThat(response.getStatus()).isEqualTo("HELD");
    }

    private BillingPriceReconcileAdminService service() {
        return new BillingPriceReconcileAdminService(queries, contracts, bands, reconciliation);
    }

    private ReconcileResult result(Outcome outcome, long version) {
        return new ReconcileResult(id, version, "ITEM_MISMATCH", Instant.EPOCH, outcome,
                new BigDecimal("1234.500"), "JPY");
    }

    private BillingContractEntity contract(String reason, long version) {
        var contract = BillingContractEntity.builder().contractKind(ContractKind.PLAN).planKey("FULL")
                .scopeKind(EntitlementScopeKind.USER).scopeId(1L).version(version)
                .priceReconcileReason(reason).priceReconcileCheckedAt(Instant.EPOCH).build();
        contract.setId(id);
        return contract;
    }
}
