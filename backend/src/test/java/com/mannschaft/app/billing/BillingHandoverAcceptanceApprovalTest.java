package com.mannschaft.app.billing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.UserOperationAdmission.ConnectionBudget;
import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.billing.BillingHandoverCardRegistration.RegisteredCard;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripeHandoverCancellation;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway.Quote;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway.QuoteRequest;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway.TaxBehavior;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillingHandoverAcceptanceApprovalTest {
    private static final EntitlementScopeKind SCOPE_KIND = EntitlementScopeKind.TEAM;
    private static final long SCOPE = 60L;
    private static final PaymentApprovalActor ACTOR = new PaymentApprovalActor(10L, "session");
    private static final Instant FIRST_CHARGE_AT = Instant.parse("2026-12-26T05:00:00Z");

    @Mock private BillingPayerHandoverRequestRepository requests;
    @Mock private BillingContractRepository contracts;
    @Mock private BillingPriceBandVersionRepository prices;
    @Mock private BillingHandoverFirstPaymentAttemptRepository attempts;
    @Mock private BillingOperationAuthorizer authorizer;
    @Mock private UserOperationGuard users;
    @Mock private BillingHandoverCardEvidence cards;
    @Mock private PaymentApprovalService approvals;
    @Mock private StripeHandoverFirstInvoiceGateway invoices;
    @Mock private StripeHandoverCancellation cancellations;
    @Spy private Clock clock = Clock.fixed(Instant.parse("2026-12-19T05:00:00Z"), ZoneOffset.UTC);
    @InjectMocks private BillingHandoverFirstPaymentTx transactions;
    private BillingHandoverFirstPayment firstPayment;

    @BeforeEach
    void fixture() {
        var operations = new BillingPayerHandoverActorOperations(null, users, null);
        firstPayment = new BillingHandoverFirstPayment(operations, transactions, cards, invoices, cancellations,
                new ObjectMapper().findAndRegisterModules(), clock);
    }

    @Test
    void 承認なしでは引継ぎを予約しない() {
        assertThatThrownBy(() -> firstPayment.accept(SCOPE_KIND, SCOPE, UUID.randomUUID(), ACTOR, null))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        verifyNoInteractions(users, requests, cards, approvals, invoices, cancellations);
    }

    @Test
    void 先行する担当者に予約された引継ぎを別の管理者は取得できない() {
        UUID handoverId = UUID.randomUUID();
        var handover = BillingPayerHandoverRequestEntity.builder()
                .id(handoverId).scopeKind(SCOPE_KIND).scopeId(SCOPE).oldContractId(UUID.randomUUID())
                .oldPayerUserId(11L).newPayerUserId(99L).status(PayerHandoverStatus.ACCEPTED).build();
        when(requests.findByIdForUpdate(handoverId)).thenReturn(Optional.of(handover));
        holdActorLock();

        assertThatThrownBy(() -> firstPayment.accept(SCOPE_KIND, SCOPE, handoverId, ACTOR, UUID.randomUUID()))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(EntitlementErrorCode.HANDOVER_NOT_ACCEPTABLE));
        assertThat(handover.getNewPayerUserId()).isEqualTo(99L);
        verify(requests, never()).save(any());
        verifyNoInteractions(cards, approvals, invoices, cancellations);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 引継ぎ確定前に登録カードが変わるか消えると承認を消費しない(boolean replacementAvailable) {
        UUID handoverId = UUID.randomUUID();
        UUID contractId = UUID.randomUUID();
        UUID priceBandId = UUID.randomUUID();
        UUID registrationId = UUID.randomUUID();
        var handover = BillingPayerHandoverRequestEntity.builder()
                .id(handoverId).scopeKind(SCOPE_KIND).scopeId(SCOPE).oldContractId(contractId)
                .oldPayerUserId(11L).expiresAt(FIRST_CHARGE_AT).status(PayerHandoverStatus.REQUESTED).build();
        var contract = BillingContractEntity.builder()
                .id(contractId).status(ContractStatus.ACTIVE).contractKind(ContractKind.PLAN).planKey("TEAM")
                .billingCustomerId(UUID.randomUUID()).priceBandVersionId(priceBandId)
                .pspSubscriptionRef("sub_old").priceJpySnapshot(1900)
                .currentPeriodEnd(LocalDateTime.ofInstant(FIRST_CHARGE_AT, ZoneOffset.UTC)).build();
        var price = mock(BillingPriceBandVersionEntity.class);
        when(price.getCurrency()).thenReturn("JPY");
        when(price.getStripePriceRef()).thenReturn("price_team");
        when(prices.findByIdAndDeletedAtIsNull(priceBandId)).thenReturn(Optional.of(price));
        when(requests.findByIdForUpdate(handoverId)).thenReturn(Optional.of(handover));
        when(contracts.findByIdForUpdate(contractId)).thenReturn(Optional.of(contract));
        holdActorLock();
        var before = new RegisteredCard(registrationId, "cus_current", "pm_before", "visa", "4242");
        Optional<RegisteredCard> after = replacementAvailable
                ? Optional.of(new RegisteredCard(registrationId, "cus_current", "pm_after", "visa", "1111"))
                : Optional.empty();
        when(cards.findConfirmed(handoverId, ACTOR)).thenReturn(Optional.of(before), after);
        var quoteRequest = new QuoteRequest(registrationId, "sub_old", "cus_current", "pm_before", "price_team",
                1900L, 1900L, FIRST_CHARGE_AT, FIRST_CHARGE_AT.atZone(ZoneOffset.UTC).plusMonths(1).toInstant());
        when(invoices.prepareQuote(quoteRequest)).thenReturn(new Quote(quoteRequest, "prod_team",
                Map.of("txr_test", 172L), TaxBehavior.INCLUSIVE));

        assertThatThrownBy(() -> firstPayment.accept(SCOPE_KIND, SCOPE, handoverId, ACTOR, UUID.randomUUID()))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        assertThat(handover.getStatus()).isEqualTo(PayerHandoverStatus.REQUESTED);
        verify(requests, times(2)).findByIdForUpdate(handoverId);
        verify(contracts, times(2)).findByIdForUpdate(contractId);
        verify(requests, never()).save(any());
        verify(contracts, never()).save(any());
        verifyNoInteractions(approvals, attempts, cancellations);
    }

    private void holdActorLock() {
        when(users.withActiveUsers(eq(List.of(ACTOR.userId())), eq(ConnectionBudget.TWO), any()))
                .thenAnswer(call -> call.<Supplier<?>>getArgument(2).get());
    }
}
