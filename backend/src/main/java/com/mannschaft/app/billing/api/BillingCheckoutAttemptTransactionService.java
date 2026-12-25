package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Isolation;

/**
 * Checkout 用の耐久予約と状態遷移。外部 Stripe I/O は transaction に入れない。
 * 新規 Checkout 起票の公開 API へは接続しない。
 */
@Service
@RequiredArgsConstructor
class BillingCheckoutAttemptTransactionService {
    private final BillingQuoteJpaRepository quoteRows;
    private final BillingQuoteRepository quotes;
    private final BillingCheckoutAttemptRepository attempts;
    private final BillingCheckoutApprovalService approvalDetails;
    private final PaymentApprovalService approvals;
    private final BillingCheckoutContractRepository contracts;
    private final BillingCheckoutAccessGuard guard;
    private final BillingCheckoutCustomerRepository customers;
    private final BillingCheckoutPriceRepository prices;
    private final ObjectMapper mapper;
    @Qualifier("wallClock") private final Clock clock;
    private final BillingCheckoutActivationService activation;
    private final BillingCheckoutSubscriptionBindingService subscriptionBinding;

    record Reservation(UUID attemptId, UUID contractId, BillingCheckoutAttemptStatus status, boolean existing) { }
    record Dispatch(UUID attemptId, UUID contractId, UUID quoteId, UUID approvalId, UUID billingCustomerId, String scopeKind, long scopeId,
                    String stripeCustomer, String stripePrice, String stripeTaxRate, String taxName, int taxBasisPoints,
                    long initialAmount, long monthlyAmount, String currency, Instant nextStart, Instant expiresAt,
                    String productName, String existingSession) { }
    private record QuoteSnapshot(UUID quoteId, long actorId, String scopeKind, long scopeId, UUID customerId,
            String stripeCustomer, String productKind, String productKey, UUID priceBandVersionId, String stripePrice,
            Integer memberCount, BillingMoney initial, BillingMoney monthly, String tax, String stripeTaxRate, Instant periodStart,
            Instant periodEnd, Instant prorationAt, Long contractVersion, String requestHash, Instant expiresAt) { }

    /** 検証済み署名と Stripe の Session/Intent/PaymentMethod 再取得に基づく内部値。HTTP 入力として公開しない。 */
    record VerifiedCheckoutEvidence(String eventId, boolean livemode, String sessionId, String sessionStatus, String mode,
            String paymentStatus, String customer, String currency, Long amountTotal, String intentId,
            String intentStatus, String intentCustomer, String intentUsage, String intentCurrency, Long intentAmountReceived,
            String invoiceId, Map<String, String> sessionMetadata, Map<String, String> intentMetadata, String paymentMethodId,
            String paymentMethodCustomer) { }
    /** Stripe API から取得した Schedule。未検証の Webhook payload を直接使わない。 */
    record VerifiedScheduleEvidence(String scheduleId, String scheduleStatus, String customer, String paymentMethodId,
                                    String priceId, boolean priceActive, String priceCurrency,
                                    Long priceAmount, String priceInterval, Instant startAt, String taxRate,
                                    boolean livemode, String subscriptionId, Map<String,String> metadata) { }
    record ScheduleDispatch(BillingApprovedCheckoutStripeGateway.Terms terms, String paymentMethod,
                            boolean livemode, String existingSchedule, Instant postBefore) {
        boolean recoverOnly() { return postBefore == null; }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    Reservation reserve(long actorId, String session, UUID quoteId, UUID approvalId, String idempotencyKey,
                        BillingCheckoutActorOperations.ScopeSnapshot scope) {
        if (session == null || session.isBlank() || quoteId == null || approvalId == null
                || !approvalId.toString().equals(idempotencyKey)) throw required();
        guard.checkWithPermissionLock(actorId, scope.kind(), scope.scopeId());
        // 同じ quote の新規作成・再送を直列化。unique も DB で保証する。
        quoteRows.findByIdForUpdate(quoteId).orElseThrow(this::required);
        var existing = attempts.findByQuoteId(quoteId);
        if (existing.isPresent()) {
            var attempt = existing.get();
            requireOwner(attempt, actorId, session, approvalId);
            verifyCurrentQuoteForReplay(attempt, actorId, scope);
            return new Reservation(attempt.getId(), attempt.getContractId(), attempt.getStatus(), true);
        }
        var resolved = approvalDetails.resolveWithMemberCount(actorId, session, quoteId, true,
                scope.kind(), scope.scopeId(), scope.memberCount());
        BillingQuoteSnapshot q = resolved.quote();
        requireScope(q, scope);
        // Valkey の消費と DB commit は別資源。以後 DB が失敗したら再承認する。
        approvals.consume(approvalId, resolved.binding());
        UUID contractId = contracts.reservePendingContractWithResolvedOrganization(q, actorId, scope.organizationId());
        Instant now = clock.instant();
        if (quotes.consumeIfUnchanged(quoteId, actorId, q.version(), now) != 1) throw required();
        var attempt = BillingCheckoutAttemptEntity.builder().quoteId(quoteId).approvalId(approvalId)
                .contractId(contractId).actorId(actorId).sessionHash(session)
                .quoteSnapshot(snapshotJson(q, resolved.customer()))
                .stripeCustomerRef(resolved.customer().stripeCustomerRef()).stripePriceRef(q.stripePriceRef())
                .initialAmount(q.initialTotal().amountIncludingTax()).monthlyAmount(q.nextMonthlyTotal().amountIncludingTax())
                .currency(q.initialTotal().currency()).nextStartAt(q.periodEnd())
                .status(BillingCheckoutAttemptStatus.RESERVED).createdAt(now).updatedAt(now).build();
        attempt.setId(UuidV7.generate());
        attempts.saveAndFlush(attempt);
        return new Reservation(attempt.getId(), contractId, attempt.getStatus(), false);
    }

    @Transactional
    void attachCheckout(UUID attemptId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) throw conflict();
        var attempt = lock(attemptId);
        attempt.attachSession(sessionId, clock.instant());
        contracts.attachStripeSession(attempt.getContractId(), sessionId);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    void attachCheckout(UUID attemptId, String sessionId, long actorId, String session, UUID approvalId,
                        BillingCheckoutActorOperations.ScopeSnapshot scope) {
        if (sessionId == null || sessionId.isBlank()) throw conflict();
        guard.checkWithPermissionLock(actorId, scope.kind(), scope.scopeId());
        var attempt = lock(attemptId);
        requireOwner(attempt, actorId, session, approvalId);
        verifyCurrentQuoteForReplay(attempt, actorId, scope);
        attempt.attachSession(sessionId, clock.instant());
        contracts.attachStripeSession(attempt.getContractId(), sessionId);
    }

    /** 起票直前の現権限・顧客・価格・保存見積を再照合し、I/O 用の不変値を返す。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    Dispatch dispatch(UUID attemptId, long actorId, String session, UUID approvalId,
                      BillingCheckoutActorOperations.ScopeSnapshot scope) {
        guard.checkWithPermissionLock(actorId, scope.kind(), scope.scopeId());
        var attempt = lock(attemptId);
        requireOwner(attempt, actorId, session, approvalId);
        verifyCurrentQuoteForReplay(attempt, actorId, scope);
        if (attempt.getStatus() != BillingCheckoutAttemptStatus.RESERVED
                && attempt.getStatus() != BillingCheckoutAttemptStatus.CHECKOUT_READY) throw required();
        BillingQuoteSnapshot q = quotes.findById(attempt.getQuoteId()).orElseThrow(this::required);
        String taxRate = quoteRows.findByIdAndDeletedAtIsNull(q.quoteId())
                .map(BillingQuoteEntity::getStripeTaxRateRef).filter(value -> !value.isBlank()).orElseThrow(this::required);
        Instant expires = attempt.getCreatedAt().plusSeconds(23 * 3600L);
        Instant beforeNextMonth = attempt.getNextStartAt().minusSeconds(60);
        if (expires.isAfter(beforeNextMonth)) expires = beforeNextMonth;
        if ((attempt.getStatus() == BillingCheckoutAttemptStatus.RESERVED && !expires.isAfter(clock.instant().plusSeconds(30 * 60L)))
                || !attempt.getCreatedAt().plusSeconds(23 * 3600L).isAfter(clock.instant())) throw required();
        if (q.nextMonthlyTotal().taxRateBasisPoints() == null) throw required();
        return new Dispatch(attempt.getId(), attempt.getContractId(), q.quoteId(), approvalId, q.billingCustomerId(),
                q.scopeKind().name(), q.scopeId(), attempt.getStripeCustomerRef(), attempt.getStripePriceRef(), taxRate,
                q.nextMonthlyTotal().taxName(), q.nextMonthlyTotal().taxRateBasisPoints(), attempt.getInitialAmount(),
                attempt.getMonthlyAmount(), attempt.getCurrency(), attempt.getNextStartAt(), expires, q.productKey(),
                attempt.getStripeSessionRef());
    }

    @Transactional
    void acceptVerifiedCheckout(UUID attemptId, VerifiedCheckoutEvidence e) {
        var attempt = lock(attemptId);
        boolean paid = attempt.getInitialAmount() > 0;
        if (e == null || blank(e.eventId()) || blank(e.intentId()) || blank(e.paymentMethodId())
                || !Objects.equals(e.sessionId(), attempt.getStripeSessionRef())
                || !"complete".equals(e.sessionStatus())
                || !Objects.equals(e.customer(), attempt.getStripeCustomerRef())
                || (e.currency() == null ? paid : !attempt.getCurrency().equalsIgnoreCase(e.currency()))
                || !Objects.equals(e.intentCustomer(), attempt.getStripeCustomerRef())
                || !Objects.equals(e.paymentMethodCustomer(), attempt.getStripeCustomerRef())
                || !checkoutMetadata(attempt).equals(e.sessionMetadata()) || !checkoutMetadata(attempt).equals(e.intentMetadata())
                || !"succeeded".equals(e.intentStatus()) || !"off_session".equals(e.intentUsage())
                || (paid && (!"payment".equals(e.mode()) || !"paid".equals(e.paymentStatus())
                    || !Objects.equals(e.amountTotal(), attempt.getInitialAmount())
                    || !attempt.getCurrency().equalsIgnoreCase(e.intentCurrency())
                    || !Objects.equals(e.intentAmountReceived(), attempt.getInitialAmount()) || blank(e.invoiceId())))
                || (!paid && (!"setup".equals(e.mode()) || !"no_payment_required".equals(e.paymentStatus())
                    || e.invoiceId() != null || (e.amountTotal() != null && e.amountTotal() != 0L)))) {
            throw conflict();
        }
        attempt.recordInitial(e.eventId(), e.intentId(), e.invoiceId(), e.paymentMethodId(), e.livemode(), clock.instant());
    }

    private Map<String, String> checkoutMetadata(BillingCheckoutAttemptEntity attempt) {
        try {
            var snapshot = mapper.readTree(attempt.getQuoteSnapshot());
            var monthly = snapshot.path("monthly");
            if (!snapshot.path("scopeKind").isTextual() || !snapshot.path("scopeId").isIntegralNumber()
                    || !snapshot.path("stripeTaxRate").isTextual() || !monthly.path("taxName").isTextual()
                    || !monthly.path("taxRateBasisPoints").isIntegralNumber()) throw conflict();
            return Map.ofEntries(Map.entry("billingCheckoutAttemptId", attempt.getId().toString()),
                    Map.entry("billingContractId", attempt.getContractId().toString()), Map.entry("billingQuoteId", attempt.getQuoteId().toString()),
                    Map.entry("billingApprovalId", attempt.getApprovalId().toString()), Map.entry("scopeKind", snapshot.path("scopeKind").asText()),
                    Map.entry("scopeId", snapshot.path("scopeId").asText()), Map.entry("initialAmount", attempt.getInitialAmount().toString()),
                    Map.entry("monthlyAmount", attempt.getMonthlyAmount().toString()), Map.entry("nextStart", Long.toString(attempt.getNextStartAt().getEpochSecond())),
                    Map.entry("stripePrice", attempt.getStripePriceRef()), Map.entry("stripeTaxRate", snapshot.path("stripeTaxRate").asText()),
                    Map.entry("taxBasisPoints", monthly.path("taxRateBasisPoints").asText()), Map.entry("taxName", monthly.path("taxName").asText()));
        } catch (JsonProcessingException | NullPointerException e) {
            throw conflict();
        }
    }

    @Transactional
    ScheduleDispatch beginSchedule(UUID attemptId) {
        var attempt = lock(attemptId);
        Instant now = clock.instant();
        if (attempt.getStatus() == BillingCheckoutAttemptStatus.SCHEDULED || attempt.getStatus() == BillingCheckoutAttemptStatus.ACTIVE) return null;
        if (attempt.getStripeLivemode() == null || blank(attempt.getStripePaymentMethodRef())
                || attempt.getNextStartAt() == null || attempt.getCreatedAt() == null
                || blank(attempt.getVerifiedCheckoutEventRef())) throw conflict();
        boolean alreadyCreating = attempt.getStatus() == BillingCheckoutAttemptStatus.SCHEDULE_CREATING;
        if (!alreadyCreating && (attempt.getStatus() != BillingCheckoutAttemptStatus.INITIAL_VERIFIED
                || attempt.getStripeScheduleRef() != null || !attempt.getNextStartAt().isAfter(now))) throw conflict();
        // Stripe の同一冪等キーが有効な窓だけ、同じ作成要求を再送できる。
        Instant submittedAt = alreadyCreating ? attempt.getUpdatedAt() : now;
        Instant retryUntil = submittedAt == null ? now : submittedAt.plusSeconds(23 * 3600L);
        Instant postDeadline = retryUntil.isBefore(attempt.getNextStartAt()) ? retryUntil : attempt.getNextStartAt();
        Instant postBefore = attempt.getStripeScheduleRef() == null && postDeadline.isAfter(now) ? postDeadline : null;
        try {
            var snapshot = mapper.readTree(attempt.getQuoteSnapshot());
            var monthly = snapshot.path("monthly");
            if (!Objects.equals(snapshot.path("quoteId").asText(), attempt.getQuoteId().toString())
                    || !Objects.equals(snapshot.path("stripeCustomer").asText(), attempt.getStripeCustomerRef())
                    || !Objects.equals(snapshot.path("stripePrice").asText(), attempt.getStripePriceRef())
                    || snapshot.path("initial").path("amountIncludingTax").asLong(-1) != attempt.getInitialAmount()
                    || monthly.path("amountIncludingTax").asLong(-1) != attempt.getMonthlyAmount()
                    || !monthly.path("taxRateBasisPoints").isIntegralNumber()) throw conflict();
            Instant expiry = attempt.getCreatedAt().plusSeconds(23 * 3600L);
            Instant boundary = attempt.getNextStartAt().minusSeconds(60);
            if (expiry.isAfter(boundary)) expiry = boundary;
            var terms = new BillingApprovedCheckoutStripeGateway.Terms(attempt.getId(), attempt.getContractId(), attempt.getQuoteId(),
                    attempt.getApprovalId(), snapshot.path("scopeKind").asText(), snapshot.path("scopeId").asLong(),
                    attempt.getStripeCustomerRef(), attempt.getStripePriceRef(), snapshot.path("stripeTaxRate").asText(),
                    monthly.path("taxName").asText(), monthly.path("taxRateBasisPoints").asInt(), attempt.getInitialAmount(),
                    attempt.getMonthlyAmount(), attempt.getCurrency(), attempt.getNextStartAt(), expiry,
                    snapshot.path("productKey").asText(), null, null);
            contracts.lockPendingScheduleContract(attempt.getContractId(), attempt.getStripeSessionRef(),
                    UUID.fromString(snapshot.path("customerId").asText()), attempt.getStripeCustomerRef());
            if (!alreadyCreating) attempt.markScheduleCreating(now);
            return new ScheduleDispatch(terms, attempt.getStripePaymentMethodRef(), attempt.getStripeLivemode(),
                    attempt.getStripeScheduleRef(), postBefore);
        } catch (JsonProcessingException | NullPointerException e) { throw conflict(); }
    }

    @Transactional
    void acceptVerifiedSchedule(UUID attemptId, VerifiedScheduleEvidence e) {
        saveSchedule(lock(attemptId), e, null, null, false);
    }

    @Transactional
    void acceptRecoveredSchedule(UUID attemptId, VerifiedScheduleEvidence e,
                                 BillingCheckoutSubscriptionBindingService.Evidence started) {
        saveSchedule(lock(attemptId), e, started, null, true);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    void acceptReleasedSchedule(UUID attemptId, long actorId, VerifiedScheduleEvidence e,
                                BillingCheckoutReleasedScheduleEvidence.Released proof) {
        var attempt = lock(attemptId);
        if (!Objects.equals(actorId, attempt.getActorId()) || proof == null || proof.binding() == null
                || proof.current() == null) throw conflict();
        saveSchedule(attempt, e, proof.binding(), proof.current(), true);
    }

    private void saveSchedule(BillingCheckoutAttemptEntity attempt, VerifiedScheduleEvidence e,
                              BillingCheckoutSubscriptionBindingService.Evidence started,
                              BillingCheckoutReleasedScheduleEvidence.PaidWindow recoveredWindow, boolean recovered) {
        Instant now = clock.instant();
        boolean firstPhaseStarted = started != null;
        String expectedStatus = recoveredWindow != null ? "released" : (firstPhaseStarted ? "active" : "not_started");
        if (e == null || blank(e.scheduleId()) || !expectedStatus.equals(e.scheduleStatus())
                || (!firstPhaseStarted && (e.subscriptionId() != null || !attempt.getNextStartAt().isAfter(now)))
                || !Objects.equals(attempt.getStripeLivemode(), e.livemode()) || !checkoutMetadata(attempt).equals(e.metadata())
                || !Objects.equals(e.customer(), attempt.getStripeCustomerRef())
                || !Objects.equals(e.paymentMethodId(), attempt.getStripePaymentMethodRef())
                || !Objects.equals(e.priceId(), attempt.getStripePriceRef()) || !e.priceActive()
                || !attempt.getCurrency().equalsIgnoreCase(e.priceCurrency())
                || !Objects.equals(e.priceAmount(), attempt.getMonthlyAmount()) || !"month".equals(e.priceInterval())
                || !Objects.equals(e.startAt(), attempt.getNextStartAt())
                || !Objects.equals(e.taxRate(), checkoutMetadata(attempt).get("stripeTaxRate"))) throw conflict();
        if (recovered) {
            if (attempt.getStatus() != BillingCheckoutAttemptStatus.SCHEDULE_CREATING
                    || (attempt.getStripeScheduleRef() != null && !attempt.getStripeScheduleRef().equals(e.scheduleId()))) throw conflict();
            contracts.lockPendingScheduleContract(attempt.getContractId(), attempt.getStripeSessionRef(),
                    snapshotCustomerId(attempt), e.customer());
        }
        if (firstPhaseStarted && (!Objects.equals(started.scheduleId(), e.scheduleId())
                || !Objects.equals(started.subscriptionId(), e.subscriptionId()) || blank(e.subscriptionId())
                || now.isBefore(attempt.getNextStartAt()))) throw conflict();
        if (firstPhaseStarted) {
            var firstEnd = attempt.getNextStartAt().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).plusMonths(1).toInstant();
            if (recoveredWindow == null ? !now.isBefore(firstEnd)
                    : recoveredWindow.start().isBefore(firstEnd) || now.isBefore(recoveredWindow.start())
                        || !now.isBefore(recoveredWindow.end())) throw conflict();
        }
        attempt.attachSchedule(e.scheduleId(), now);
        if (recoveredWindow != null) {
            activation.activateRecoveredReleasedPhase(attempt, started);
            subscriptionBinding.bind(attempt.getId(), started);
            activation.restorePaidWindow(attempt, recoveredWindow);
        } else if (firstPhaseStarted) {
            activation.activateRecoveredFirstPhase(attempt, started);
            // 初回の条件が揃わない場合は、同じ取引での紐付けも確定せずGET回収を待つ。
            subscriptionBinding.bind(attempt.getId(), started);
        } else {
            activation.activateIfReady(attempt);
        }
    }

    private UUID snapshotCustomerId(BillingCheckoutAttemptEntity attempt) {
        try {
            return UUID.fromString(mapper.readTree(attempt.getQuoteSnapshot()).path("customerId").asText());
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw conflict();
        }
    }

    private void verifyCurrentQuoteForReplay(BillingCheckoutAttemptEntity attempt, long actorId,
                                             BillingCheckoutActorOperations.ScopeSnapshot scope) {
        BillingQuoteSnapshot q = quotes.findById(attempt.getQuoteId())
                .filter(found -> found.actorId() == actorId).orElseThrow(this::required);
        requireScope(q, scope);
        BillingCheckoutCustomer customer = customers.findScopeOwnedActive(q.scopeKind(), q.scopeId(), q.billingCustomerId())
                .filter(c -> "ACTIVE".equals(c.status())).orElseThrow(this::required);
        if (!prices.isExistingSellablePrice(q.priceBandVersionId(), q.stripePriceRef())
                || (q.scopeKind() != EntitlementScopeKind.USER && (q.memberCount() == null
                    || q.memberCount() != scope.memberCount()))
                || !jsonEquals(attempt.getQuoteSnapshot(), snapshotJson(q, customer))) throw required();
    }

    private void requireScope(BillingQuoteSnapshot q, BillingCheckoutActorOperations.ScopeSnapshot scope) {
        if (scope == null || !Objects.equals(q.quoteId(), scope.quoteId())
                || q.scopeKind() != scope.kind() || q.scopeId() != scope.scopeId()) throw required();
    }

    private void requireOwner(BillingCheckoutAttemptEntity attempt, long actorId, String session, UUID approvalId) {
        if (!Objects.equals(attempt.getActorId(), actorId) || !Objects.equals(attempt.getSessionHash(), session)
                || !Objects.equals(attempt.getApprovalId(), approvalId)) throw required();
    }
    private String snapshotJson(BillingQuoteSnapshot q, BillingCheckoutCustomer c) {
        try {
            String taxRate = quoteRows.findByIdAndDeletedAtIsNull(q.quoteId())
                    .map(BillingQuoteEntity::getStripeTaxRateRef).filter(value -> !value.isBlank()).orElseThrow(this::required);
            return mapper.writeValueAsString(new QuoteSnapshot(q.quoteId(), q.actorId(), q.scopeKind().name(), q.scopeId(),
                    q.billingCustomerId(), c.stripeCustomerRef(), q.productKind().name(), q.productKey(),
                    q.priceBandVersionId(), q.stripePriceRef(), q.memberCount(), q.initialTotal(), q.nextMonthlyTotal(),
                    q.taxSnapshot(), taxRate, q.periodStart(), q.periodEnd(), q.prorationAt(), q.contractVersion(), q.requestHash(), q.expiresAt()));
        } catch (JsonProcessingException e) { throw new IllegalStateException("見積の保存に失敗しました", e); }
    }
    private boolean jsonEquals(String a, String b) {
        try { return mapper.readTree(a).equals(mapper.readTree(b)); }
        catch (JsonProcessingException e) { throw new IllegalStateException("見積の復元に失敗しました", e); }
    }
    private BillingCheckoutAttemptEntity lock(UUID id) { return attempts.findByIdForUpdate(id).orElseThrow(this::required); }
    private boolean blank(String value) { return value == null || value.isBlank(); }
    private BusinessException required() { return new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
    private BusinessException conflict() { return new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT); }
}
