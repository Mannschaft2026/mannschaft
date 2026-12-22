package com.mannschaft.app.billing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.BillingHandoverFirstPaymentTx.Dispatch;
import com.mannschaft.app.billing.BillingHandoverFirstPaymentTx.Terms;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripeHandoverCancellation;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway;
import com.mannschaft.app.payment.stripe.StripeHandoverFirstInvoiceGateway.QuoteRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class BillingHandoverFirstPayment {

    private final BillingPayerHandoverActorOperations actors;
    private final BillingHandoverFirstPaymentTx transactions;
    private final BillingHandoverCardEvidence cards;
    private final StripeHandoverFirstInvoiceGateway invoices;
    private final StripeHandoverCancellation cancellations;
    private final ObjectMapper mapper;
    private final Clock clock;

    public record Preparation(PaymentApprovalStore.Binding binding, String productName, long firstAmount,
                              long monthlyAmount, long initialTaxAmount, String cardBrand, String cardLast4,
                              Instant firstChargeAt, Instant nextPeriodStart) { }

    public record View(UUID handoverRequestId, UUID newContractId, PayerHandoverStatus status,
                       String paymentPhase, Instant graceExpiresAt) { }

    public Preparation prepare(EntitlementScopeKind kind, Long scopeId, UUID handoverId, PaymentApprovalActor actor) {
        var terms = resolve(kind, scopeId, handoverId, actor);
        var request = terms.quote().request();
        long tax = terms.quote().inclusiveTaxes().values().stream().mapToLong(Long::longValue).sum();
        return new Preparation(binding(kind, scopeId, handoverId, actor, terms), terms.productName(),
                request.firstAmountJpy(), request.monthlyAmountJpy(), tax, terms.cardBrand(), terms.cardLast4(),
                request.oldPeriodEnd(), request.nextPeriodStart());
    }

    public View accept(EntitlementScopeKind kind, Long scopeId, UUID handoverId, PaymentApprovalActor actor,
                       UUID approvalId) {
        if (approvalId == null) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        var terms = resolve(kind, scopeId, handoverId, actor);
        var binding = binding(kind, scopeId, handoverId, actor, terms);
        actors.withHandoverActor(actor.userId(), locked ->
                transactions.reserve(kind, scopeId, handoverId, locked, actor, approvalId, binding, terms));
        // 予約は先にcommit済み。通信中断時は切替バッチが同じ承認と条件で回収する。
        advance(handoverId);
        return state(kind, scopeId, handoverId, actor);
    }

    public View state(EntitlementScopeKind kind, Long scopeId, UUID handoverId, PaymentApprovalActor actor) {
        var state = actors.withHandoverActor(actor.userId(), locked ->
                transactions.state(kind, scopeId, handoverId, locked));
        return new View(state.handoverRequestId(), state.newContractId(), state.status(),
                state.paymentPhase(), state.graceExpiresAt());
    }

    private Terms resolve(EntitlementScopeKind kind, Long scopeId, UUID id, PaymentApprovalActor actor) {
        var context = actors.withHandoverActor(actor.userId(), locked -> transactions.context(kind, scopeId, id, locked));
        if (context.attempt() != null) {
            var past = transactions.charge(context.attempt());
            var saved = past.quote().request();
            var card = cards.findAccepted(id, actor.userId(), saved.registrationId(), saved.customerId(),
                    saved.paymentMethodId()).orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED));
            return new Terms(context.contractId(), context.version(), context.name(), past.quote(),
                    card.brand(), card.last4());
        }
        var card = cards.findConfirmed(id, actor).orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED));
        var nextPeriodStart = context.periodEnd().atZone(clock.getZone()).plusMonths(1).toInstant();
        var quote = invoices.prepareQuote(new QuoteRequest(card.registrationId(), context.subscriptionId(),
                card.customerId(), card.paymentMethodId(), context.monthlyPriceId(),
                context.amount(), context.amount(), context.periodEnd(), nextPeriodStart));
        return new Terms(context.contractId(), context.version(), context.name(), quote, card.brand(), card.last4());
    }

    private PaymentApprovalStore.Binding binding(EntitlementScopeKind kind, Long scopeId, UUID id,
                                                 PaymentApprovalActor actor, Terms terms) {
        var request = terms.quote().request();
        try {
            return new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(),
                    "BILLING_PAYER_HANDOVER_FIRST_INVOICE", kind.name() + ":" + scopeId, id.toString(),
                    request.firstAmountJpy(), "JPY",
                    mapper.writer(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsString(terms),
                    request.paymentMethodId());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("初回請求の承認内容を作成できません", e);
        }
    }

    void advance(UUID handoverId) {
        var read = transactions.readDispatch(handoverId);
        if (read == null) return;
        if (transactions.expireDeclined(handoverId, read.charge().approvalId())) return;
        // 旧契約の予約がStripeで成立した事実は、承諾者が権限を失った後も読み取りでDBへ回収する。
        if (!read.cancelConfirmed() && observeCancellation(read)) return;

        try {
            actors.withHandoverActor(read.payerUserId(), locked -> {
                if (read.cancelConfirmed() && !oldSubscriptionEnded(read)) {
                    apply(read, invoices.reconcile(read.charge(), read.firstSubmittedAt(), clock.instant()));
                    return null;
                }
                var dispatch = transactions.dispatch(handoverId, locked);
                if (dispatch != null) advanceLocked(dispatch);
                return null;
            });
        } catch (BusinessException failure) {
            if (failure.getErrorCode() != EntitlementErrorCode.HANDOVER_NOT_ELIGIBLE_ACCEPTOR
                    && failure.getErrorCode() != com.mannschaft.app.common.CommonErrorCode.COMMON_002) {
                throw failure;
            }
            apply(read, invoices.reconcile(read.charge(), read.firstSubmittedAt(), clock.instant()));
        }
    }

    private boolean oldSubscriptionEnded(Dispatch dispatch) {
        var request = dispatch.charge().quote().request();
        if (clock.instant().isBefore(request.oldPeriodEnd())) return false;
        return invoices.oldEndedAsApproved(request);
    }

    private void advanceLocked(Dispatch dispatch) {
        if (!dispatch.cancelConfirmed()) {
            confirmCancellation(dispatch);
            return;
        }
        var result = dispatch.canSubmit()
                ? invoices.collect(dispatch.charge(), dispatch.firstSubmittedAt(), clock,
                        () -> transactions.reserveFirstCharge(dispatch.charge().handoverId(), dispatch.charge().approvalId()))
                : invoices.reconcile(dispatch.charge(), dispatch.firstSubmittedAt(), clock.instant());
        apply(dispatch, result);
    }

    private void confirmCancellation(Dispatch dispatch) {
        var command = dispatch.charge();
        var request = command.quote().request();
        var now = clock.instant();
        if (observeCancellation(dispatch)) return;
        if (!now.isBefore(request.oldPeriodEnd())) {
            apply(dispatch, invoices.reconcile(command, dispatch.firstSubmittedAt(), now));
            return;
        }
        if (!transactions.reserveOldCancellation(command.handoverId(), command.approvalId())) return;
        var cancellation = cancellations.schedule(request.oldSubscriptionId(), request.oldPeriodEnd(), command.handoverId());
        confirmObservedCancellation(dispatch, cancellation);
    }

    private boolean observeCancellation(Dispatch dispatch) {
        var request = dispatch.charge().quote().request();
        return confirmObservedCancellation(dispatch, cancellations.inspect(request.oldSubscriptionId(), request.oldPeriodEnd()));
    }

    private boolean confirmObservedCancellation(Dispatch dispatch, StripeHandoverCancellation.State cancellation) {
        var command = dispatch.charge();
        var expectedEnd = command.quote().request().oldPeriodEnd();
        boolean ended = cancellation == StripeHandoverCancellation.State.ENDED;
        if (ended || (cancellation == StripeHandoverCancellation.State.SCHEDULED && clock.instant().isBefore(expectedEnd))) {
            transactions.confirmOldCancellation(command.handoverId(), command.approvalId(), expectedEnd, ended);
            return true;
        }
        return false;
    }

    private void apply(Dispatch dispatch, StripeHandoverFirstInvoiceGateway.CollectionResult result) {
        var command = dispatch.charge();
        switch (result.status()) {
            case PAID -> transactions.settle(command.handoverId(), command.approvalId(), result.settlement());
            case REAPPROVAL_REQUIRED -> transactions.markDefiniteDecline(command.handoverId(), command.approvalId());
            case EXPIRED -> transactions.expire(command.handoverId(), command.approvalId());
            case WAITING_FOR_OLD_CONTRACT, RECONCILIATION_REQUIRED -> { }
        }
    }
}
