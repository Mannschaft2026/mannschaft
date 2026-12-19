package com.mannschaft.app.tournament.fee;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.dto.CheckoutResponse;
import com.mannschaft.app.payment.entity.StripeCustomerEntity;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/** 対象チームの決済を元払い手・元トークンの一意試行に結び付ける。 */
@Service
@RequiredArgsConstructor
public class TournamentTeamFeeCheckoutService {
    private final TournamentTeamFeeApprovalService quotes;
    private final TournamentFeeService tournaments;
    private final TournamentTeamFeeAttemptService attempts;
    private final PaymentApprovalService approvals;
    private final StripeCustomerRepository customers;
    private final StripePaymentProvider stripe;
    private final StringRedisTemplate redis;
    private final MemberPaymentRepository payments;
    @Value("${app.base-url}") private String baseUrl;

    public CheckoutResponse checkout(Long org, Long tournament, UUID fee, Long team, PaymentApprovalActor actor,
                                     UUID approvalId, String key) {
        if (approvalId == null || key == null || key.isBlank() || key.length() > 255) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        var existing = attempts.find(approvalId);
        if (existing == null) {
            var quote = quotes.quote(org, tournament, fee, team, actor);
            approvals.consume(approvalId, quote.binding());
            attempts.reserve(approvalId, quote.context(), actor, key, quote.binding());
        }
        final boolean[] startedNow = {false};
        TournamentTeamFeeAttemptService.Attempt attempt;
        try {
            attempt = attempts.start(approvalId, locked -> {
                var quote = quotes.quote(org, tournament, fee, team, actor);
                attempts.requireSame(locked, actor, key, quote.binding());
                if ("RESERVED".equals(locked.state())) {
                    approvals.requireConsumed(approvalId, locked.binding());
                    requireRedis();
                    String customer = customers.findByUserId(actor.userId()).map(StripeCustomerEntity::getStripeCustomerId)
                            .orElseGet(() -> {
                                String customerId = stripe.createCustomer("user@example.com", actor.userId());
                                return customers.saveAndFlush(StripeCustomerEntity.builder().userId(actor.userId())
                                        .stripeCustomerId(customerId).build()).getStripeCustomerId();
                            });
                    startedNow[0] = true;
                    return customer;
                }
                return locked.customerId();
            });
        } catch (RuntimeException ex) {
            attempts.abandonReserved(approvalId, actor, key);
            throw ex;
        }
        if (attempt.stripeSessionId() != null) {
            var current = quotes.quote(org, tournament, fee, team, actor);
            attempts.requireSame(attempt, actor, key, current.binding());
            var session = stripe.retrieveTeamTournamentCheckoutSession(attempt.stripeSessionId());
            if (session == null || !attempt.stripeSessionId().equals(session.sessionId()) || session.expiresAt() == null) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            if ("expired".equals(session.sessionStatus()) && "unpaid".equals(session.paymentStatus())
                    && (session.paymentIntentStatus() == null || "canceled".equals(session.paymentIntentStatus()))) {
                attempts.expireSession(approvalId, session.sessionId());
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            if ("paid".equals(session.paymentStatus())) {
                return new CheckoutResponse(returnUrl(org, tournament, current.context().teamSlug(), "success") + "&session_id=" + session.sessionId(),
                        session.sessionId(), session.expiresAt());
            }
            if (!"open".equals(session.sessionStatus()) || session.checkoutUrl() == null
                    || !session.expiresAt().isAfter(LocalDateTime.now(com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE))) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            return new CheckoutResponse(session.checkoutUrl(), session.sessionId(), session.expiresAt());
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (attempt.startedAt() == null || attempt.startedAt().isAfter(now)
                || !attempt.startedAt().isAfter(now.minusHours(23))) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        if (!startedNow[0]) requireRedis();
        var quote = quotes.quote(org, tournament, fee, team, actor);
        attempts.requireSame(attempt, actor, key, quote.binding());
        var session = stripe.createTeamTournamentCheckoutSession(quote.context().stripePriceId(), attempt.customerId(),
                attempt.paymentId(), returnUrl(org, tournament, quote.context().teamSlug(), "success") + "&session_id={CHECKOUT_SESSION_ID}",
                returnUrl(org, tournament, quote.context().teamSlug(), "cancelled"), "team-fee-" + approvalId);
        if (session == null || session.sessionId() == null || session.checkoutUrl() == null || session.expiresAt() == null) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        attempts.recordSession(approvalId, session.sessionId());
        return new CheckoutResponse(session.checkoutUrl(), session.sessionId(), session.expiresAt());
    }
    public record Status(String status) { }

    /** 取引の所有者と現在のチーム権限を確認して、記帳の正本だけを返す。 */
    public Status status(Long org, Long tournament, UUID fee, Long team, PaymentApprovalActor actor,
                         UUID approvalId, String key) {
        if (approvalId == null || key == null || key.isBlank() || key.length() > 255) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        var attempt = attempts.find(approvalId);
        if (attempt == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        tournaments.requireTeamFeeAccess(org, tournament, fee, team, actor.userId());
        attempts.requireOwner(attempt, actor, key, fee, team);
        var payment = payments.findById(attempt.paymentId())
                .orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED));
        return new Status(payment.getStatus().name());
    }

    private String returnUrl(Long org, Long tournament, String slug, String result) {
        if (slug == null || slug.isBlank()) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        String encoded = java.net.URLEncoder.encode(slug, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
        return baseUrl + "/teams/" + encoded + "/tournaments/" + tournament + "/fees?orgId=" + org + "&payment=" + result;
    }

    private void requireRedis() {
        String pong = redis.execute((RedisCallback<String>) connection -> connection.ping());
        if (!"PONG".equalsIgnoreCase(pong)) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }
}
