package com.mannschaft.app.billing;

import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingManualPlanInvoiceDispatchServiceTest {
    private final UUID operationId = UUID.randomUUID();
    private final UUID contractId = UUID.randomUUID();
    private final UUID billingCustomerId = UUID.randomUUID();
    private final UUID approvalId = UUID.randomUUID();
    private final String hash = "c".repeat(64);
    private final StripePaymentProvider.ManualPlanInvoiceTerms approved = new StripePaymentProvider.ManualPlanInvoiceTerms(
            operationId.toString(), contractId.toString(), "cus_test", "sub_test", "pm_test",
            "JPY", 1100, 1000, 100, List.of());
    private final StripePaymentProvider.PreparedManualPlanInvoice invoice =
            new StripePaymentProvider.PreparedManualPlanInvoice("in_test", "pi_test");
    private final BillingPlanCompensationStore.Reservation reservation = new BillingPlanCompensationStore.Reservation(
            operationId.toString(), approvalId.toString(), contractId.toString(), "cus_test", "sub_test", "pm_test",
            1100, "JPY", hash);
    private final BillingContractRepository contracts = mock(BillingContractRepository.class);
    private final ActiveBillingContractOperationPointerRepository pointers =
            mock(ActiveBillingContractOperationPointerRepository.class);
    private final BillingOperationAuthorizer authorizer = mock(BillingOperationAuthorizer.class);
    private final UserRowLockService users = mock(UserRowLockService.class);
    private final BillingPlanCompensationStore attempts = mock(BillingPlanCompensationStore.class);
    private final StripePaymentProvider stripe = mock(StripePaymentProvider.class);
    private final EntityManager entities = mock(EntityManager.class);
    private final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
    private final BillingManualPlanInvoiceDispatchService service = new BillingManualPlanInvoiceDispatchService(
            contracts, pointers, authorizer, users, attempts, stripe, entities, tx);

    @BeforeEach
    void setUp() {
        when(attempts.readReservation(operationId.toString())).thenReturn(reservation);
        when(attempts.findOwnedInvoice("in_test", "cus_test", "pi_test"))
                .thenReturn(Optional.of(new BillingPlanCompensationStore.OwnedInvoice(operationId, "WAITING_PAYMENT")));
        var contract = BillingContractEntity.builder().id(contractId).scopeKind(EntitlementScopeKind.USER).scopeId(42L)
                .status(ContractStatus.ACTIVE).pspCustomerRef("cus_test").pspSubscriptionRef("sub_test")
                .billingCustomerId(billingCustomerId).build();
        when(contracts.findByIdAndDeletedAtIsNull(contractId)).thenReturn(Optional.of(contract));
        when(contracts.findByIdForUpdate(contractId)).thenReturn(Optional.of(contract));
        var operation = BillingContractOperationEntity.builder().id(operationId).contractId(contractId)
                .kind(BillingOperationKind.PLAN_CHANGE).manualPlanInvoice(true).actorKind(BillingOperationActorKind.USER)
                .createdBy(42L).stripeSubscriptionRef("sub_test").status(BillingOperationStatus.CALLING_STRIPE)
                .billingCustomerId(billingCustomerId).build();
        when(entities.find(BillingContractOperationEntity.class, operationId, LockModeType.PESSIMISTIC_WRITE))
                .thenReturn(operation);
        var pointer = mock(ActiveBillingContractOperationPointerEntity.class);
        when(pointer.getOperationId()).thenReturn(operationId);
        when(pointers.findById(contractId)).thenReturn(Optional.of(pointer));
        when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(users.lock(42L)).thenReturn(UserRowLockService.UserState.ACTIVE);
    }

    @Test
    void 耐久の送信取得と現役権限の再確認後に元の請求書を指定カードで送る() {
        when(attempts.claimPaymentDispatch(operationId.toString(), reservation.payKey())).thenReturn(true);

        service.send(42L, approvalId, hash, approved, invoice);

        var steps = inOrder(attempts, users, authorizer, stripe);
        steps.verify(attempts).claimPaymentDispatch(operationId.toString(), reservation.payKey());
        steps.verify(users).lock(42L);
        steps.verify(authorizer).requireCanManage(42L, EntitlementScopeKind.USER, 42L);
        steps.verify(stripe).payManualPlanInvoice(approved, invoice);
    }

    @Test
    void 既に送信を取得済みなら同じStripe決済を送信しない() {
        assertThatThrownBy(() -> service.send(42L, approvalId, hash, approved, invoice)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(stripe);
    }

    @Test
    void 送信直前に退会済みとなった本人には支払いを許可しない() {
        when(attempts.claimPaymentDispatch(operationId.toString(), reservation.payKey())).thenReturn(true);
        when(users.lock(42L)).thenReturn(UserRowLockService.UserState.INELIGIBLE_EXISTING);

        assertThatThrownBy(() -> service.send(42L, approvalId, hash, approved, invoice)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(stripe);
    }
}
