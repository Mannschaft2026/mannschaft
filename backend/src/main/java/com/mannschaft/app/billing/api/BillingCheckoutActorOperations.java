package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.ScopeMemberCountService;
import com.mannschaft.app.common.BusinessException;
import java.util.UUID;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 利用者行を保持し、各担当ドメインの読取りと Billing の独立取引を順に実行する。 */
@Service
@RequiredArgsConstructor
class BillingCheckoutActorOperations {
    private final UserOperationGuard users;
    private final BillingQuoteRepository quotes;
    private final BillingCheckoutAttemptRepository attempts;
    private final BillingCheckoutAccessGuard guard;
    private final ScopeMemberCountService memberCounts;
    private final BillingTenantOrganizationResolver organizations;
    private final BillingCheckoutAttemptTransactionService transactions;

    /** 現役利用者のロック中だけ作成できる、同じ見積に対する外部ドメインの読取り結果。 */
    static final class ScopeSnapshot {
        private final UUID quoteId;
        private final EntitlementScopeKind kind;
        private final long scopeId;
        private final int memberCount;
        private final Long organizationId;

        private ScopeSnapshot(BillingQuoteSnapshot quote, int memberCount, Long organizationId) {
            this.quoteId = quote.quoteId();
            this.kind = quote.scopeKind();
            this.scopeId = quote.scopeId();
            this.memberCount = memberCount;
            this.organizationId = organizationId;
        }

        UUID quoteId() { return quoteId; }
        EntitlementScopeKind kind() { return kind; }
        long scopeId() { return scopeId; }
        int memberCount() { return memberCount; }
        Long organizationId() { return organizationId; }
    }

    BillingCheckoutAttemptTransactionService.Reservation reserve(long actor, String session, UUID quoteId,
                                                                  UUID approval, String idempotencyKey) {
        return withQuote(actor, quoteId, true, scope ->
                transactions.reserve(actor, session, quoteId, approval, idempotencyKey, scope));
    }

    BillingCheckoutAttemptTransactionService.Dispatch dispatch(UUID attemptId, long actor, String session,
                                                                UUID approval) {
        return withAttempt(actor, attemptId, scope -> transactions.dispatch(attemptId, actor, session, approval, scope));
    }

    void attachCheckout(UUID attemptId, String checkoutSession, long actor, String session, UUID approval) {
        withAttempt(actor, attemptId, scope -> {
            transactions.attachCheckout(attemptId, checkoutSession, actor, session, approval, scope);
            return null;
        });
    }

    void acceptReleasedSchedule(UUID attemptId, BillingCheckoutAttemptTransactionService.VerifiedScheduleEvidence schedule,
                                BillingCheckoutReleasedScheduleEvidence.Released proof) {
        long actorId = attempts.findById(attemptId).map(BillingCheckoutAttemptEntity::getActorId)
                .orElseThrow(this::required);
        users.withActiveUser(actorId, () -> {
            transactions.acceptReleasedSchedule(attemptId, actorId, schedule, proof);
            return null;
        });
    }

    private <T> T withAttempt(long actor, UUID attemptId, Function<ScopeSnapshot, T> operation) {
        return users.withActiveUser(actor, () -> {
            var attempt = attempts.findById(attemptId).filter(a -> a.getActorId() != null && a.getActorId() == actor)
                    .orElseThrow(this::required);
            return withLockedQuote(actor, attempt.getQuoteId(), false, operation);
        });
    }

    private <T> T withQuote(long actor, UUID quoteId, boolean resolveOrganization,
                            Function<ScopeSnapshot, T> operation) {
        return users.withActiveUser(actor, () -> withLockedQuote(actor, quoteId, resolveOrganization, operation));
    }

    private <T> T withLockedQuote(long actor, UUID quoteId, boolean resolveOrganization,
                                  Function<ScopeSnapshot, T> operation) {
        var quote = quotes.findById(quoteId).filter(q -> q.actorId() == actor).orElseThrow(this::required);
        guard.check(actor, quote.scopeKind(), quote.scopeId());
        int count = memberCounts.countActiveMembers(quote.scopeKind(), quote.scopeId());
        Long organization = resolveOrganization ? organizations.resolveForCreate(quote.scopeKind(), quote.scopeId()) : null;
        return operation.apply(new ScopeSnapshot(quote, count, organization));
    }

    private BusinessException required() {
        return new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }
}
