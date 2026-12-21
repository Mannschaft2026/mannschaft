package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import java.sql.SQLException;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(MockitoExtension.class)
class BillingContractPriceHoldGuardTest {
    @Mock private BillingContractRepository repository;
    @Test
    void heldContractRejectsAmountChange() {
        BillingContractEntity contract = BillingContractEntity.builder()
                .priceReconcileReason("ITEM_MISMATCH").build();
        assertThatThrownBy(() -> BillingContractPriceHoldGuard.requireAmountChangeAllowed(contract))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void scopeHoldBlocksAnotherProductAndMissingCustomerSkipsImpossibleHoldLookup() {
        when(repository.lockPriceReconcileScope("TEAM", 5L)).thenReturn(Optional.of(0L));
        when(repository.findPriceReconcileHoldForUpdate("TEAM", 5L)).thenReturn(Optional.of(
                BillingContractEntity.builder().priceReconcileReason("ITEM_MISMATCH").build()));
        assertThatThrownBy(() -> BillingContractPriceHoldGuard.requireScopeSaleAllowed(
                repository, EntitlementScopeKind.TEAM, 5L)).isInstanceOf(BusinessException.class);
        BillingContractPriceHoldGuard.requireScopeSaleAllowed(repository, EntitlementScopeKind.USER, 8L);
        verify(repository, never()).findPriceReconcileHoldForUpdate("USER", 8L);
    }

    @Test
    void onlyMysqlNowait3572IsConvertedToRetryableConflict() {
        RuntimeException nowait = new RuntimeException(new SQLException("busy", "HY000", 3572));
        assertThat(BillingContractPriceHoldGuard.mapNowaitFailure(nowait)).isInstanceOf(BusinessException.class);
        RuntimeException unrelated = new RuntimeException(new SQLException("offline", "08000", 0));
        assertThat(BillingContractPriceHoldGuard.mapNowaitFailure(unrelated)).isSameAs(unrelated);
    }

    @Test
    void ordinaryContractAllowsAmountChange() {
        BillingContractPriceHoldGuard.requireAmountChangeAllowed(BillingContractEntity.builder().build());
    }
}
