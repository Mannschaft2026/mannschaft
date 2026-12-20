package com.mannschaft.app.billing;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.billing.api.BillingPlanApprovalService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.ManualPlanInvoiceAction;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.ManualPlanInvoiceTerms;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.PreparedManualPlanInvoice;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingManualPlanInvoiceActionServiceTest {
    private final UUID operationId = UUID.randomUUID();
    private final UUID contractId = UUID.randomUUID();
    private final UUID customerId = UUID.randomUUID();
    private final UUID changeId = UUID.randomUUID();
    private final UUID approvalId = UUID.randomUUID();
    private final UUID fromBand = UUID.randomUUID();
    private final UUID toBand = UUID.randomUUID();
    private final Instant expiry = Instant.parse("2026-12-01T10:00:00Z");
    private final Clock clock = Clock.fixed(expiry.minusSeconds(30), ZoneOffset.UTC);
    private final PaymentApprovalActor actor = new PaymentApprovalActor(42L, "session");
    private final String seal = "c".repeat(64);
    private final ManualPlanInvoiceTerms terms = new ManualPlanInvoiceTerms(operationId.toString(),
            contractId.toString(), "cus_test", "sub_test", "pm_test", "JPY", 1100, 1000, 100, List.of());
    private final PreparedManualPlanInvoice invoice = new PreparedManualPlanInvoice("in_test", "pi_test");
    private final BillingPlanCompensationStore.Reservation reservation = new BillingPlanCompensationStore.Reservation(
            operationId.toString(), approvalId.toString(), contractId.toString(), "cus_test", "sub_test", "pm_test",
            1100, "JPY", seal);
    private final BillingContractRepository contracts = mock(BillingContractRepository.class);
    private final ActiveBillingContractOperationPointerRepository pointers = mock(ActiveBillingContractOperationPointerRepository.class);
    private final BillingOperationAuthorizer authorizer = mock(BillingOperationAuthorizer.class);
    private final UserRowLockService users = mock(UserRowLockService.class);
    private final BillingPlanApprovalService approvals = mock(BillingPlanApprovalService.class);
    private final BillingContractChangeRepository changes = mock(BillingContractChangeRepository.class);
    private final BillingPlanCompensationStore attempts = mock(BillingPlanCompensationStore.class);
    private final StripePaymentProvider stripe = mock(StripePaymentProvider.class);
    private final EntityManager entities = mock(EntityManager.class);
    private final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
    private final BillingManualPlanInvoiceActionService service = new BillingManualPlanInvoiceActionService(
            contracts, pointers, authorizer, users, approvals, changes, attempts, stripe, entities, clock, tx);

    @BeforeEach
    void setup() {
        var contract = BillingContractEntity.builder().id(contractId).scopeKind(EntitlementScopeKind.TEAM).scopeId(7L)
                .status(ContractStatus.ACTIVE).pspCustomerRef("cus_test").pspSubscriptionRef("sub_test")
                .billingCustomerId(customerId).payerUserId(42L).planKey("current").build();
        when(contracts.findByIdAndDeletedAtIsNull(contractId)).thenReturn(Optional.of(contract));
        when(contracts.findByIdForUpdate(contractId)).thenReturn(Optional.of(contract));
        var operation = BillingContractOperationEntity.builder().id(operationId).contractId(contractId)
                .kind(BillingOperationKind.PLAN_CHANGE).manualPlanInvoice(true).actorKind(BillingOperationActorKind.USER)
                .createdBy(42L).stripeSubscriptionRef("sub_test").status(BillingOperationStatus.RECONCILIATION_REQUIRED)
                .errorCode("MANUAL_PLAN_OUTCOME_UNKNOWN").billingCustomerId(customerId).build();
        when(entities.find(BillingContractOperationEntity.class, operationId, LockModeType.PESSIMISTIC_WRITE)).thenReturn(operation);
        var pointer = mock(ActiveBillingContractOperationPointerEntity.class);
        when(pointer.getOperationId()).thenReturn(operationId);
        when(pointers.findById(contractId)).thenReturn(Optional.of(pointer));
        var change = BillingContractChangeEntity.builder().id(changeId).operationId(operationId).contractId(contractId)
                .billingCustomerId(customerId).createdBy(42L).kind(BillingContractChangeKind.UPGRADE)
                .status(BillingContractChangeStatus.PENDING_PAYMENT).stripeInvoiceRef("in_test").stripeSubscriptionRef("sub_test")
                .fromPlanKey("current").toPlanKey("next").fromPriceBandVersionId(fromBand).toPriceBandVersionId(toBand).build();
        when(changes.findByOperationIdAndDeletedAtIsNull(operationId)).thenReturn(Optional.of(change));
        var details = mock(BillingPlanApprovalService.Details.class);
        when(details.stripeCustomer()).thenReturn("cus_test");
        when(details.subscription()).thenReturn("sub_test");
        when(details.paymentMethod()).thenReturn("pm_test");
        when(details.currency()).thenReturn("JPY");
        when(details.initialAmount()).thenReturn(1100L);
        when(details.amountExcludingTax()).thenReturn(1000L);
        when(details.taxAmount()).thenReturn(100L);
        when(details.fromPlan()).thenReturn("current");
        when(details.toPlan()).thenReturn("next");
        when(details.fromBand()).thenReturn(fromBand);
        when(details.toBand()).thenReturn(toBand);
        when(details.payer()).thenReturn(42L);
        when(approvals.requireConsumedManualInvoiceApproval(actor, contract, changeId))
                .thenReturn(new BillingPlanApprovalService.ConsumedManualInvoiceApproval(approvalId, details, seal, expiry));
        when(attempts.findDispatchedInvoice(reservation)).thenReturn(Optional.of(invoice));
        when(users.lock(actor.userId())).thenReturn(UserRowLockService.UserState.ACTIVE);
        when(tx.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    }

    @Test
    void 送信済みの同じ請求書を一度読み取り前後に現在権限を確認する() {
        var action = new ManualPlanInvoiceAction("pi_test_secret_fixture", expiry);
        when(stripe.findManualPlanInvoiceAction(terms, invoice, expiry)).thenReturn(Optional.of(action));

        assertThat(service.findAction(actor, contractId, operationId)).contains(action);

        var order = inOrder(authorizer, stripe);
        order.verify(authorizer).requireCanManage(42L, EntitlementScopeKind.TEAM, 7L);
        order.verify(stripe).findManualPlanInvoiceAction(terms, invoice, expiry);
        order.verify(authorizer).requireCanManage(42L, EntitlementScopeKind.TEAM, 7L);
        order.verifyNoMoreInteractions();
    }

    @Test
    void Stripe照会中に変更権限を失った場合は秘密を返さない() {
        doNothing().doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(authorizer).requireCanManage(42L, EntitlementScopeKind.TEAM, 7L);
        when(stripe.findManualPlanInvoiceAction(terms, invoice, expiry))
                .thenReturn(Optional.of(new ManualPlanInvoiceAction("pi_test_secret_fixture", expiry)));

        assertThatThrownBy(() -> service.findAction(actor, contractId, operationId)).isInstanceOf(BusinessException.class);
    }

    @Test
    void 操作に保存した請求書と送信予約が一致しない場合はStripeに到達しない() {
        when(attempts.findDispatchedInvoice(reservation))
                .thenReturn(Optional.of(new PreparedManualPlanInvoice("in_other", "pi_test")));

        assertThatThrownBy(() -> service.findAction(actor, contractId, operationId)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(stripe);
    }
}
