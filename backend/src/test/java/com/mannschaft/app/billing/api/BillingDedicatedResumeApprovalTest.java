package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingPayerHandoverRequestEntity;
import com.mannschaft.app.billing.BillingPayerHandoverRequestRepository;
import com.mannschaft.app.billing.BillingPaymentGateway;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.PayerHandoverStatus;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripeBillingCardSetup;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillingDedicatedResumeApprovalTest {
    @Mock private BillingPayerHandoverRequestRepository handovers;
    @Mock private StripeBillingCardSetup stripeCardSetup;
    @Mock private BillingCustomerJpaRepository customers;
    @Mock private BillingPaymentGateway gateway;
    @InjectMocks private BillingCancelResumeApprovalService approval;

    private final UUID handover = UUID.randomUUID();
    private final UUID registration = UUID.randomUUID();
    private final UUID contract = UUID.randomUUID();
    private final UUID scopeCustomer = UUID.randomUUID();

    @Test
    void 完了した引継ぎの専用契約だけが専用顧客の見積を取得する() {
        when(handovers.findById(handover)).thenReturn(Optional.of(handover(PayerHandoverStatus.COMPLETED)));
        when(customers.findByIdAndScopeKindAndScopeIdAndStatusAndDeletedAtIsNull(
                scopeCustomer, EntitlementScopeKind.TEAM, 7L, "ACTIVE"))
                .thenReturn(Optional.of(BillingCustomerEntity.builder().id(scopeCustomer).pspCustomerRef("cus_old").build()));
        when(stripeCardSetup.ownsDedicatedCustomer("cus_dedicated", registration)).thenReturn(true);

        approval.resolveQuoteForContract(contract(registration));
        verify(gateway).previewDedicatedCancelResume("sub_dedicated", "cus_dedicated");
    }

    @Test
    void 進行中の引継ぎには専用顧客の見積を許可しない() {
        when(handovers.findById(handover)).thenReturn(Optional.of(handover(PayerHandoverStatus.SWITCHING)));

        assertThatThrownBy(() -> approval.resolveQuoteForContract(contract(registration)))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getErrorCode())
                .isEqualTo(PaymentApprovalErrorCode.REQUIRED);
        verifyNoInteractions(stripeCardSetup, gateway);
    }

    @Test
    void スコープ顧客の所有が確認できなければStripeへ進まない() {
        when(handovers.findById(handover)).thenReturn(Optional.of(handover(PayerHandoverStatus.COMPLETED)));

        assertThatThrownBy(() -> approval.resolveQuoteForContract(contract(registration)))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(stripeCardSetup, gateway);
    }

    @Test
    void Stripe顧客の登録証跡が違えば見積を取得しない() {
        when(handovers.findById(handover)).thenReturn(Optional.of(handover(PayerHandoverStatus.COMPLETED)));
        when(customers.findByIdAndScopeKindAndScopeIdAndStatusAndDeletedAtIsNull(
                scopeCustomer, EntitlementScopeKind.TEAM, 7L, "ACTIVE"))
                .thenReturn(Optional.of(BillingCustomerEntity.builder().id(scopeCustomer).pspCustomerRef("cus_old").build()));

        assertThatThrownBy(() -> approval.resolveQuoteForContract(contract(registration)))
                .isInstanceOf(BusinessException.class);
        verify(gateway, org.mockito.Mockito.never()).previewDedicatedCancelResume("sub_dedicated", "cus_dedicated");
    }

    @Test
    void 既存契約は従来どおりの見積へ進む() {
        approval.resolveQuoteForContract(contract(null));
        verify(gateway).previewCancelResume("sub_dedicated", "cus_dedicated");
        verifyNoInteractions(handovers, customers, stripeCardSetup);
    }

    private BillingContractEntity contract(UUID registrationId) {
        return BillingContractEntity.builder().id(contract).handoverRequestId(handover)
                .initialCardRegistrationId(registrationId).scopeKind(EntitlementScopeKind.TEAM)
                .scopeId(7L).payerUserId(42L).pspSubscriptionRef("sub_dedicated").billingCustomerId(scopeCustomer)
                .pspCustomerRef("cus_dedicated").build();
    }

    private BillingPayerHandoverRequestEntity handover(PayerHandoverStatus status) {
        return BillingPayerHandoverRequestEntity.builder().id(handover).newContractId(contract)
                .scopeKind(EntitlementScopeKind.TEAM).scopeId(7L).newPayerUserId(42L)
                .pspNewSubscriptionRef("sub_dedicated").status(status).build();
    }
}
