package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.common.BusinessException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 同一試行では復帰 state の材料を再利用し、Stripe の再送パラメータを固定する。 */
@Service
class BillingCheckoutReturnUrlService {
    record Urls(String success, String cancel) { }
    private final BillingCheckoutAttemptRepository attempts;
    private final BillingQuoteJpaRepository quotes;
    private final BillingReturnStateService stateService;
    private final Clock clock;
    private final String baseUrl;

    BillingCheckoutReturnUrlService(BillingCheckoutAttemptRepository attempts, BillingQuoteJpaRepository quotes, BillingReturnStateService stateService,
            @Qualifier("wallClock") Clock clock, @Value("${app.base-url}") String baseUrl) {
        this.attempts = attempts; this.quotes = quotes; this.stateService = stateService; this.clock = clock;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        var base = java.net.URI.create(this.baseUrl);
        if (base.getHost() == null || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null
                || !("https".equals(base.getScheme()) || "http".equals(base.getScheme()))) {
            throw new IllegalArgumentException("invalid checkout base URL");
        }
    }

    @Transactional
    Urls urls(BillingCheckoutAttemptTransactionService.Dispatch dispatch, long actor, String session) {
        if (dispatch == null || session == null) throw required();
        var attempt = attempts.findByIdForUpdate(dispatch.attemptId()).orElseThrow(this::required);
        if (!Objects.equals(attempt.getActorId(), actor) || !Objects.equals(attempt.getSessionHash(), session)
                || !Objects.equals(attempt.getApprovalId(), dispatch.approvalId())
                || !Objects.equals(attempt.getQuoteId(), dispatch.quoteId())
                || !Objects.equals(attempt.getContractId(), dispatch.contractId())
                || (attempt.getStatus() != BillingCheckoutAttemptStatus.RESERVED
                    && attempt.getStatus() != BillingCheckoutAttemptStatus.CHECKOUT_READY)) throw required();
        var quote = quotes.findByIdAndDeletedAtIsNull(attempt.getQuoteId()).orElseThrow(this::required);
        if (!Objects.equals(quote.getActorId(), actor) || !Objects.equals(quote.getScopeKind().name(), dispatch.scopeKind())
                || !Objects.equals(quote.getScopeId(), dispatch.scopeId())
                || !Objects.equals(quote.getBillingCustomerId(), dispatch.billingCustomerId())) throw required();
        if (attempt.getCreatedAt() == null || attempt.getNextStartAt() == null
                || !Objects.equals(attempt.getNextStartAt(), dispatch.nextStart())) throw required();
        Instant expectedExpiry = attempt.getCreatedAt().plusSeconds(23 * 3600L);
        Instant monthBoundary = attempt.getNextStartAt().minusSeconds(60);
        if (expectedExpiry.isAfter(monthBoundary)) expectedExpiry = monthBoundary;
        if (!expectedExpiry.equals(dispatch.expiresAt())) throw required();
        Instant now = clock.instant();
        if (!dispatch.expiresAt().isAfter(now)
                || (attempt.getStatus() == BillingCheckoutAttemptStatus.RESERVED
                    && !dispatch.expiresAt().isAfter(now.plusSeconds(1800)))) throw required();
        boolean first = attempt.getReturnSigningKeyId() == null;
        if (first && attempt.getStatus() != BillingCheckoutAttemptStatus.RESERVED) throw required();
        if (first) {
            Instant issued = now.truncatedTo(ChronoUnit.SECONDS);
            Instant expires = dispatch.expiresAt().plusSeconds(900).truncatedTo(ChronoUnit.SECONDS);
            if (expires.isAfter(issued.plusSeconds(86400))) expires = issued.plusSeconds(86400);
            attempt.initializeReturnState(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                    stateService.activeSigningKeyId(), baseUrl, issued, expires);
        }
        if (attempt.getReturnIssuedAt() == null || attempt.getReturnExpiresAt() == null
                || !attempt.getReturnExpiresAt().isAfter(now) || attempt.getReturnSuccessNonce() == null
                || attempt.getReturnCancelNonce() == null || attempt.getReturnSigningKeyId() == null
                || attempt.getReturnBaseUrl() == null) throw required();
        EntitlementScopeKind scope = EntitlementScopeKind.valueOf(dispatch.scopeKind());
        var success = state(dispatch, attempt, actor, scope, BillingReturnStateService.Purpose.CHECKOUT_SUCCESS, attempt.getReturnSuccessNonce());
        var cancel = state(dispatch, attempt, actor, scope, BillingReturnStateService.Purpose.CHECKOUT_CANCEL, attempt.getReturnCancelNonce());
        String a = stateService.issueForAttempt(success, attempt.getReturnSigningKeyId(), first);
        String b = stateService.issueForAttempt(cancel, attempt.getReturnSigningKeyId(), first);
        return new Urls(url(attempt.getReturnBaseUrl(), "/billing/checkout/success", a), url(attempt.getReturnBaseUrl(), "/billing/checkout/cancel", b));
    }
    private BillingReturnStateService.ReturnState state(BillingCheckoutAttemptTransactionService.Dispatch d,
            BillingCheckoutAttemptEntity a, long actor, EntitlementScopeKind scope,
            BillingReturnStateService.Purpose purpose, String nonce) {
        return new BillingReturnStateService.ReturnState(purpose, scope, d.scopeId(), actor, "plan", d.quoteId(), null,
                d.billingCustomerId(), a.getReturnIssuedAt(), a.getReturnExpiresAt(), nonce);
    }
    private String url(String base, String path, String state) { return base + path + "?state=" + URLEncoder.encode(state, StandardCharsets.UTF_8); }
    private BusinessException required() { return new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
}
