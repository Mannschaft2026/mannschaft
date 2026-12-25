package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.auth.service.WithdrawalStateQueryService;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.payment.BillingInterval;
import com.mannschaft.app.payment.FeeBreakdown;
import com.mannschaft.app.payment.FeePolicy;
import com.mannschaft.app.payment.FeePolicyResolver;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.MembershipSubscriptionStatus;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.PaymentFeeCalculator;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.escrow.ApprovedChargeSnapshot;
import com.mannschaft.app.payment.escrow.EscrowSourceKind;
import com.mannschaft.app.payment.recovery.FeeRecoveryBalanceRepository;
import com.mannschaft.app.payment.recovery.FeeRecoveryCalculator;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.proxy.ProxyInputContext;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 初回と次回の両方に使うサーバー正本。顧客・価格を新規作成しない。 */
@Service
@RequiredArgsConstructor
public class MembershipInitialQuoteService {
    private final PaymentItemAccessFacade access;
    private final PaymentItemService items;
    private final MembershipSubscriptionRepository subscriptions;
    private final ConnectAccountRepository accounts;
    private final StripeCustomerRepository customers;
    private final FeePolicyResolver policies;
    private final PaymentFeeCalculator calculator;
    private final FeeRecoveryBalanceRepository balances;
    private final StripePaymentProvider stripe;
    private final ProxyInputContext proxy;
    private final WithdrawalStateQueryService withdrawal;
    private final Clock clock;

    public record Quote(Long itemId, Long beneficiaryId, Long payerId, Short anchorDay, String itemName,
                        ScopeKind scopeKind, Long scopeId, Long organizationId, String customerId,
                        String paymentMethodId, String productId, String oneTimePriceId,
                        BillingInterval interval, long nextChargeAt, FeeBreakdown fee,
                        FeePolicy policy, ApprovedChargeSnapshot charge, boolean proxyMode,
                        Long proxySubjectId, Long proxyConsentId, String proxyInputSource) { }

    public void requireActiveActors(Long payerId, Long beneficiaryId) {
        if (!withdrawal.isActiveForPayment(payerId) || !withdrawal.isActiveForPayment(beneficiaryId)) {
            throw new BusinessException(com.mannschaft.app.auth.PaymentApprovalErrorCode.REQUIRED);
        }
    }

    /** 代理入力の場合も署名済み払い手と検証済み PAYMENT スコープを一致させる。 */
    public void requireProxyPayment(Long payerId) {
        if (proxy.isProxy() && (!java.util.Objects.equals(proxy.getValidatedActorUserId(), payerId)
                || !proxy.hasScope("PAYMENT"))) {
            throw new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_PAYER_NOT_AUTHORIZED);
        }
    }

    public void requireSameProxyContext(Quote saved) {
        if (proxy.isProxy() != saved.proxyMode()
                || !java.util.Objects.equals(proxy.getSubjectUserId(), saved.proxySubjectId())
                || !java.util.Objects.equals(proxy.getConsentId(), saved.proxyConsentId())
                || !java.util.Objects.equals(proxy.getInputSource(), saved.proxyInputSource())) {
            throw new BusinessException(com.mannschaft.app.auth.PaymentApprovalErrorCode.REQUIRED);
        }
    }

    public Quote resolve(Long itemId, Long beneficiaryId, Long payerId, Short anchorDay, Long fixedNextChargeAt) {
        return resolve(itemId, beneficiaryId, payerId, anchorDay, fixedNextChargeAt, false);
    }

    public Quote resolve(Long itemId, Long beneficiaryId, Long payerId, Short anchorDay, Long fixedNextChargeAt, boolean retry) {
        requireProxyPayment(payerId);
        requireActiveActors(payerId, beneficiaryId);
        access.requireSubscriptionPurchase(itemId, payerId, beneficiaryId);
        var item = items.findByIdOrThrow(itemId);
        if (!Boolean.TRUE.equals(item.getIsRecurring())) throw new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_ITEM_NOT_RECURRING);
        if (!Boolean.TRUE.equals(item.getIsActive()) || !"JPY".equalsIgnoreCase(item.getCurrency())
                || item.getAmount() == null || item.getAmount().signum() <= 0) throw new BusinessException(PaymentErrorCode.STRIPE_PRICE_MISMATCH);
        long face = item.getAmount().longValueExact();
        var activeLikeStatuses = List.of(MembershipSubscriptionStatus.PENDING, MembershipSubscriptionStatus.ACTIVE,
                MembershipSubscriptionStatus.PAST_DUE);
        if (!retry && subscriptions.existsByBeneficiaryUserIdAndPaymentItemIdAndStatusInAndDeletedAtIsNull(
                beneficiaryId, itemId, activeLikeStatuses)) {
            var ending = subscriptions
                    .findByBeneficiaryUserIdAndPaymentItemIdAndStatusInAndCancelAtPeriodEndTrueAndDeletedAtIsNullOrderByCreatedAtDesc(
                            beneficiaryId, itemId, activeLikeStatuses);
            if (!ending.isEmpty()) {
                throw MembershipSubscriptionService.endingAtPeriodEnd(ending.getFirst().getCurrentPeriodEnd());
            }
            throw new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_ALREADY_EXISTS);
        }
        ScopeKind scope = item.getTeamId() == null ? ScopeKind.ORG : ScopeKind.TEAM;
        Long scopeId = item.getTeamId() == null ? item.getOrganizationId() : item.getTeamId();
        if (scopeId == null) throw new BusinessException(ConnectPaymentErrorCode.ONBOARDING_NOT_READY);
        var account = accounts.findByScopeKindAndScopeIdAndDeletedAtIsNull(scope, scopeId)
                .filter(a -> Boolean.TRUE.equals(a.getPayoutsEnabled()) && a.getStripeAccountId() != null)
                .orElseThrow(() -> new BusinessException(ConnectPaymentErrorCode.ONBOARDING_NOT_READY));
        var customer = customers.findByUserId(payerId)
                .filter(c -> c.getStripeCustomerId() != null && c.getDefaultPaymentMethod() != null
                        && !c.getDefaultPaymentMethod().isBlank())
                .orElseThrow(() -> new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_PAYMENT_METHOD_NOT_SAVED));
        if (item.getStripePriceId() != null) {
            var price = stripe.retrievePrice(item.getStripePriceId());
            if (price == null || price.unitAmount() == null || price.unitAmount().compareTo(item.getAmount()) != 0
                    || !"JPY".equalsIgnoreCase(price.currency()) || !java.util.Objects.equals(price.productId(), item.getStripeProductId())) {
                throw new BusinessException(PaymentErrorCode.STRIPE_PRICE_MISMATCH);
            }
        }
        var policy = policies.resolve(EscrowSourceKind.MEMBERSHIP, null);
        var fee = calculator.calculate(face, policy);
        long outstanding = balances.findByConnectAccountIdAndCurrencyAndDeletedAtIsNull(account.getId(), "jpy")
                .map(b -> b.getOutstandingAmount() == null ? 0L : b.getOutstandingAmount()).orElse(0L);
        long recovery = FeeRecoveryCalculator.recoveryToApply(outstanding, fee.chargeAmount(), fee.applicationFeeAmount());
        var charge = new ApprovedChargeSnapshot(fee.chargeAmount(), "JPY", account.getId(), account.getStripeAccountId(),
                customer.getDefaultPaymentMethod(), true, fee.applicationFeeAmount(), policy, recovery);
        var interval = item.getBillingInterval() != null ? item.getBillingInterval()
                : item.getType() == PaymentItemType.ANNUAL_FEE ? BillingInterval.YEARLY : BillingInterval.MONTHLY;
        var now = clock.instant();
        var billingTime = now.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE);
        long next = fixedNextChargeAt != null ? fixedNextChargeAt : (interval == BillingInterval.YEARLY
                ? billingTime.plusYears(1) : billingTime.plusMonths(1)).toEpochSecond();
        if (next <= now.getEpochSecond()) throw new BusinessException(PaymentErrorCode.STRIPE_PRICE_MISMATCH);
        return new Quote(itemId, beneficiaryId, payerId, anchorDay, item.getName(), scope, scopeId,
                item.getOrganizationId(), customer.getStripeCustomerId(), customer.getDefaultPaymentMethod(),
                item.getStripeProductId(), item.getStripePriceId(), interval, next, fee, policy, charge,
                proxy.isProxy(), proxy.getSubjectUserId(), proxy.getConsentId(), proxy.getInputSource());
    }
}
