package com.mannschaft.app.billing;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore.ActionBinding;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripeBillingCardSetup;
import com.mannschaft.app.payment.stripe.StripeBillingCardSetup.VerifiedCard;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.SetupIntentInfo;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static com.mannschaft.app.billing.EntitlementScopeKind.TEAM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillingHandoverCardRegistrationTest {
    private static final Long SCOPE_ID = 73L;
    private static final UUID HANDOVER = UUID.randomUUID();
    private static final UUID CONTRACT = UUID.randomUUID();
    private static final UUID REGISTRATION = UUID.randomUUID();
    private static final long PAYER = 23L;
    private static final PaymentApprovalActor ACTOR = new PaymentApprovalActor(PAYER, "verified-session");
    private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

    @Mock private BillingPayerHandoverActorOperations handovers;
    @Mock private BillingPayerHandoverActorOperations.LockedActor lockedActor;
    @Mock private BillingHandoverCardSetupRepository setups;
    @Mock private PaymentApprovalService approvals;
    @Mock private StripeBillingCardSetup stripe;
    @Mock private PlatformTransactionManager transactions;
    private BillingHandoverCardRegistration registration;

    @BeforeEach
    void fixture() {
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        registration = new BillingHandoverCardRegistration(handovers, setups, approvals,
                new BillingHandoverCardEvidence(setups, clock), stripe, clock, transactions);
        lenient().doAnswer(call -> call.<Function<BillingPayerHandoverActorOperations.LockedActor, ?>>getArgument(4)
                .apply(lockedActor)).when(handovers)
                .withCardRegistrationActor(eq(TEAM), eq(SCOPE_ID), eq(HANDOVER), eq(PAYER), any());
        lenient().when(handovers.validateCardRegistration(TEAM, SCOPE_ID, HANDOVER, lockedActor))
                .thenReturn(CONTRACT);
        lenient().when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    }

    @Test
    void 現在の管理者権限がなければ本人確認も登録も開始しない() {
        doThrow(new BusinessException(EntitlementErrorCode.HANDOVER_NOT_ELIGIBLE_ACCEPTOR))
                .when(handovers).validateCardRegistration(TEAM, SCOPE_ID, HANDOVER, lockedActor);

        assertThatThrownBy(() -> registration.binding(TEAM, SCOPE_ID, HANDOVER, ACTOR))
                .isInstanceOfSatisfying(BusinessException.class, failure ->
                        assertThat(failure.getErrorCode()).isEqualTo(EntitlementErrorCode.HANDOVER_NOT_ELIGIBLE_ACCEPTOR));
        verifyNoInteractions(setups, approvals, stripe);
    }

    @Test
    void 別の引継ぎの承認は消費できず専用顧客を作らない() {
        ActionBinding binding = registration.binding(TEAM, SCOPE_ID, HANDOVER, ACTOR);
        when(setups.findByApprovalId(REGISTRATION)).thenReturn(Optional.empty());
        doThrow(new BusinessException(PaymentApprovalErrorCode.REQUIRED))
                .when(approvals).consume(REGISTRATION, binding);

        assertThatThrownBy(() -> registration.start(TEAM, SCOPE_ID, HANDOVER, ACTOR, REGISTRATION))
                .isInstanceOfSatisfying(BusinessException.class, failure ->
                        assertThat(failure.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        verifyNoInteractions(stripe);
    }

    @Test
    void Stripeの開始結果を紛失しても同じ登録だけを再開する() {
        var setup = new BillingHandoverCardSetupEntity(REGISTRATION, HANDOVER, PAYER, ACTOR.sessionHash(),
                NOW.plusSeconds(900));
        when(setups.findByApprovalId(REGISTRATION)).thenReturn(Optional.empty(), Optional.of(setup));
        when(setups.save(any())).thenReturn(setup);
        when(stripe.createCustomer(REGISTRATION)).thenReturn("cus_dedicated");
        var response = new SetupIntentInfo("seti_registered", "secret", "requires_payment_method");
        when(stripe.create("cus_dedicated", REGISTRATION)).thenReturn(response);
        when(stripe.resume("seti_registered", "cus_dedicated", REGISTRATION)).thenReturn(response);
        ActionBinding binding = registration.binding(TEAM, SCOPE_ID, HANDOVER, ACTOR);

        assertThat(registration.start(TEAM, SCOPE_ID, HANDOVER, ACTOR, REGISTRATION).clientSecret())
                .isEqualTo("secret");
        assertThat(registration.start(TEAM, SCOPE_ID, HANDOVER, ACTOR, REGISTRATION).registrationId())
                .isEqualTo(REGISTRATION);

        var order = inOrder(approvals, setups, stripe);
        order.verify(approvals).consume(REGISTRATION, binding);
        order.verify(setups).save(any());
        order.verify(stripe).createCustomer(REGISTRATION);
        order.verify(setups).save(setup);
        order.verify(stripe).create("cus_dedicated", REGISTRATION);
        order.verify(setups).save(setup);
        order.verify(stripe).resume("seti_registered", "cus_dedicated", REGISTRATION);
        verifyNoMoreInteractions(approvals, stripe);
    }

    @Test
    void 別セッションと期限切れからはStripeへ問い合わせない() {
        var anotherSession = new BillingHandoverCardSetupEntity(REGISTRATION, HANDOVER, PAYER, "other-session",
                NOW.plusSeconds(900));
        var expired = new BillingHandoverCardSetupEntity(REGISTRATION, HANDOVER, PAYER, ACTOR.sessionHash(), NOW);
        when(setups.findByApprovalId(REGISTRATION)).thenReturn(Optional.of(anotherSession), Optional.of(expired));

        assertThatThrownBy(() -> registration.start(TEAM, SCOPE_ID, HANDOVER, ACTOR, REGISTRATION))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> registration.confirm(TEAM, SCOPE_ID, HANDOVER, ACTOR, REGISTRATION))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(stripe, approvals);
    }

    @Test
    void 登録期限後の再試行には既に確定した専用顧客とカードの参照が必要() {
        var expired = new BillingHandoverCardSetupEntity(REGISTRATION, HANDOVER, PAYER, ACTOR.sessionHash(),
                NOW.minusSeconds(5));
        expired.recordStripeSetup("cus_dedicated", "seti_registered");
        expired.confirm("pm_verified", "visa", "4242", NOW.minusSeconds(60));
        when(setups.findByApprovalId(REGISTRATION)).thenReturn(Optional.of(expired));
        var evidence = new BillingHandoverCardEvidence(setups, Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(evidence.findConfirmed(HANDOVER, ACTOR)).isEmpty();
        assertThat(evidence.findAccepted(HANDOVER, PAYER, REGISTRATION, "cus_other", "pm_verified")).isEmpty();
        assertThat(evidence.findAccepted(HANDOVER, PAYER + 1, REGISTRATION, "cus_dedicated", "pm_verified")).isEmpty();
        assertThat(evidence.findAccepted(HANDOVER, PAYER, REGISTRATION, "cus_dedicated", "pm_other")).isEmpty();
        assertThat(evidence.findAccepted(HANDOVER, PAYER, REGISTRATION, "cus_dedicated", "pm_verified"))
                .contains(new BillingHandoverCardRegistration.RegisteredCard(
                        REGISTRATION, "cus_dedicated", "pm_verified", "visa", "4242"));
    }

    @Test
    void 保存したSetupIntentの成功とカード所有者をStripeで確認した場合だけ登録する() {
        var setup = new BillingHandoverCardSetupEntity(REGISTRATION, HANDOVER, PAYER, ACTOR.sessionHash(),
                NOW.plusSeconds(900));
        setup.recordStripeSetup("cus_dedicated", "seti_registered");
        when(setups.findByApprovalId(REGISTRATION)).thenReturn(Optional.of(setup));
        when(stripe.ownsDedicatedCustomer("cus_dedicated", REGISTRATION)).thenReturn(true);
        when(stripe.confirm("seti_registered", "cus_dedicated", REGISTRATION)).thenReturn(Optional.empty(),
                Optional.of(new VerifiedCard("pm_verified", "visa", "4242")));

        assertThatThrownBy(() -> registration.confirm(TEAM, SCOPE_ID, HANDOVER, ACTOR, REGISTRATION))
                .isInstanceOf(BusinessException.class);
        assertThat(setup.getConfirmedAt()).isNull();
        assertThat(registration.confirm(TEAM, SCOPE_ID, HANDOVER, ACTOR, REGISTRATION))
                .isEqualTo(new BillingHandoverCardRegistration.RegisteredCard(
                        REGISTRATION, "cus_dedicated", "pm_verified", "visa", "4242"));
        assertThat(setup.getConfirmedAt()).isEqualTo(NOW);
    }
}
