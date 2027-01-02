package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingContractChangeEntity;
import com.mannschaft.app.billing.BillingContractChangeRepository;
import com.mannschaft.app.billing.BillingContractChangeStatus;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingPlanChangeGateway;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BillingHostedInvoiceActionTest {
    @Test
    void 支払担当には承認済み専用契約の同一請求書だけを返す() {
        var contracts = mock(BillingContractRepository.class);
        var changes = mock(BillingContractChangeRepository.class);
        var access = mock(BillingAccessGuard.class);
        var gateway = mock(BillingPlanChangeGateway.class);
        var states = mock(BillingReturnStateService.class);
        Instant now = Instant.parse("2026-12-14T00:00:00Z");
        Instant expiresAt = now.plusSeconds(3600);
        var service = new BillingPaymentActionService(contracts, changes, access, gateway, states,
                Clock.fixed(now, ZoneOffset.UTC));
        UUID contractId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID changeId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        var contract = BillingContractEntity.builder().id(contractId).initialCardRegistrationId(UUID.randomUUID())
                .scopeKind(EntitlementScopeKind.TEAM).scopeId(7L).payerUserId(42L)
                .billingCustomerId(customerId).pspCustomerRef("cus_dedicated").build();
        var change = BillingContractChangeEntity.builder().id(changeId).contractId(contractId).createdBy(42L)
                .billingCustomerId(customerId).stripeSubscriptionRef("sub_dedicated").stripeInvoiceRef("in_retry")
                .status(BillingContractChangeStatus.REQUIRES_ACTION).pendingUpdateExpiresAt(expiresAt).build();
        when(contracts.findByIdAndDeletedAtIsNull(contractId)).thenReturn(Optional.of(contract));
        when(changes.findByIdAndDeletedAtIsNull(changeId)).thenReturn(Optional.of(change));
        when(access.isScopeMember(42L, EntitlementScopeKind.TEAM, 7L)).thenReturn(true);
        when(access.isScopeMember(43L, EntitlementScopeKind.TEAM, 7L)).thenReturn(true);
        when(states.issue(any())).thenReturn("return_state");
        var lines = List.of(new InvoicePreviewLine("jpy", 777L, 707L, 1L, 100L, 200L, true,
                "subscription", "price_upgrade", "Upgrade"));
        var terms = new BillingPlanChangePreviewService.AmountSnapshot(1200, 3300, 777, "JPY", 707, 70,
                "消費税", 1000, now, expiresAt, lines, null);
        var context = new BillingPlanContinuationApprovalService.Context(contractId, changeId, UUID.randomUUID(),
                operationId, customerId, "cus_dedicated", "sub_dedicated", "in_retry", 1L, "BASIC", "FULL",
                expiresAt, expiresAt, "{}");
        var approved = new BillingPlanContinuationApprovalService.Resolved(null, context, terms);
        String link = "https://invoice.stripe.com/i/approved_retry";
        when(gateway.retrievePaymentAction("sub_dedicated", "in_retry")).thenReturn(Optional.of(
                new BillingPlanChangeGateway.PaymentAction("hosted_invoice", null, expiresAt, 777L, "jpy", 777L,
                        "jpy", "cus_dedicated", "sub_dedicated", "in_retry", operationId.toString(), lines, link)));

        var result = service.retrieve(42L, contractId, changeId, customerId, "cus_dedicated", "in_retry", approved);
        assertThat(result.hostedInvoiceUrl()).isEqualTo(link);
        assertThat(result.clientSecret()).isNull();
        assertThat(result.toString()).doesNotContain(link, "return_state");
        assertThatThrownBy(() -> service.retrieve(43L, contractId, changeId, customerId,
                "cus_dedicated", "in_retry", approved)).isInstanceOf(BusinessException.class);

        when(gateway.retrievePaymentAction("sub_dedicated", "in_retry")).thenReturn(Optional.of(
                new BillingPlanChangeGateway.PaymentAction("hosted_invoice", null, expiresAt, 777L, "jpy", 777L,
                        "jpy", "cus_dedicated", "sub_dedicated", "in_other", operationId.toString(), lines, link)));
        assertThatThrownBy(() -> service.retrieve(42L, contractId, changeId, customerId,
                "cus_dedicated", "in_retry", approved)).isInstanceOf(BusinessException.class);
    }
}
