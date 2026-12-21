package com.mannschaft.app.billing;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.UserOperationAdmission.ConnectionBudget;
import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.auth.service.PaymentApprovalStore.Binding;
import com.mannschaft.app.billing.BillingPayerHandoverTxService.AcceptanceTerms;
import com.mannschaft.app.billing.BillingPayerHandoverTxService.ApprovedAcceptance;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.api.SavedPaymentIdentityLock;
import com.mannschaft.app.payment.service.PaymentMethodService.SavedPaymentIdentity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillingHandoverAcceptanceApprovalTest {

    @Mock private BillingPayerHandoverRequestRepository requests;
    @Mock private BillingContractRepository contracts;
    @Mock private BillingOperationAuthorizer authorizer;
    @Mock private UserOperationGuard users;
    @Mock private SavedPaymentIdentityLock paymentIdentityLock;
    @Mock private PaymentApprovalService approvals;
    @Mock private ApplicationEventPublisher events;
    @Spy private Clock clock = Clock.fixed(Instant.parse("2026-12-19T05:00:00Z"), ZoneOffset.UTC);
    @InjectMocks private BillingPayerHandoverTxService handovers;
    private BillingPayerHandoverActorOperations operations;

    @BeforeEach
    void fixture() {
        operations = new BillingPayerHandoverActorOperations(handovers, users, paymentIdentityLock);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 承認後に既定カードが変わったら承認を消費せず引継ぎを確定しない(boolean hasUsablePaymentMethod) {
        UUID handoverId = UUID.randomUUID();
        UUID contractId = UUID.randomUUID();
        Instant firstChargeAt = Instant.parse("2026-12-26T05:00:00Z");
        var handover = BillingPayerHandoverRequestEntity.builder()
                .id(handoverId).scopeKind(EntitlementScopeKind.TEAM).scopeId(60L).oldContractId(contractId)
                .oldPayerUserId(11L).status(PayerHandoverStatus.REQUESTED).build();
        var contract = BillingContractEntity.builder()
                .id(contractId).status(ContractStatus.ACTIVE).contractKind(ContractKind.PLAN).planKey("TEAM")
                .pspSubscriptionRef("sub_old").priceJpySnapshot(1900)
                .currentPeriodEnd(LocalDateTime.ofInstant(firstChargeAt, ZoneOffset.UTC)).build();
        var approval = new ApprovedAcceptance(UUID.randomUUID(),
                new Binding("10", "session", "handover", "TEAM:60", handoverId.toString(), 1900,
                        "JPY", "quote", "pm_before"),
                new AcceptanceTerms(contractId, "sub_old", "Mannschaft プラン: TEAM", 1900, firstChargeAt),
                new SavedPaymentIdentity("cus_current", "pm_before"));
        when(requests.findById(handoverId)).thenReturn(Optional.of(handover));
        when(requests.findByIdForUpdate(handoverId)).thenReturn(Optional.of(handover));
        when(contracts.findByIdForUpdate(contractId)).thenReturn(Optional.of(contract));
        when(users.withActiveUsers(eq(List.of(10L)), eq(ConnectionBudget.THREE), any()))
                .thenAnswer(call -> call.<Supplier<?>>getArgument(2).get());
        Optional<SavedPaymentIdentity> current = hasUsablePaymentMethod
                ? Optional.of(new SavedPaymentIdentity("cus_current", "pm_after")) : Optional.empty();
        when(paymentIdentityLock.withSavedPaymentIdentity(eq(10L), any()))
                .thenAnswer(call -> call.<Function<Optional<SavedPaymentIdentity>, ?>>getArgument(1).apply(current));

        assertThatThrownBy(() -> {
            if (hasUsablePaymentMethod) {
                operations.transitionToAccepted(EntitlementScopeKind.TEAM, 60L, handoverId, 10L, approval);
            } else {
                operations.transitionToRequiresPaymentMethod(EntitlementScopeKind.TEAM, 60L, handoverId, 10L, approval);
            }
        }).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));

        var order = inOrder(requests, users, paymentIdentityLock, authorizer, contracts);
        order.verify(requests).findById(handoverId);
        order.verify(users).withActiveUsers(eq(List.of(10L)), eq(ConnectionBudget.THREE), any());
        order.verify(paymentIdentityLock).withSavedPaymentIdentity(eq(10L), any());
        order.verify(requests).findByIdForUpdate(handoverId);
        order.verify(authorizer).requireCurrentHandoverAdmin(any(), eq(EntitlementScopeKind.TEAM), eq(60L), eq(11L));
        order.verify(contracts).findByIdForUpdate(contractId);
        assertThat(handover.getStatus()).isEqualTo(PayerHandoverStatus.REQUESTED);
        verify(requests, never()).save(any());
        verify(contracts, never()).save(any());
        verifyNoInteractions(approvals, events);
    }
}
