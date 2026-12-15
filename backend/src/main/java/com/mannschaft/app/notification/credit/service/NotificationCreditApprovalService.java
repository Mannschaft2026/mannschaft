package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.notification.credit.dto.NotificationCreditCheckoutResponse;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPackageEntity;
import com.mannschaft.app.notification.credit.error.NotificationCreditErrorCode;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPackageRepository;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 通知クレジットの認可と価格を、共通支払承認の束縛情報へ変換する。 */
@Service
@RequiredArgsConstructor
public class NotificationCreditApprovalService {
    private final NotificationCreditPackageRepository packages;
    private final PaymentApprovalService approvals;
    private final AccessControlService access;
    private final ExtendedScopeGate gate;
    private final NotificationCreditCheckoutService checkout;
    private final NotificationCreditPaymentMode mode;
    private final NotificationCreditPaymentCards cards;

    /** 確認画面へ返すサーバー確定の購入情報。金額は JPY の整数。 */
    public record Prepared(UUID transactionId, Long organizationId, Long packageId, long amount,
                           String currency, long credits, String stripePriceId, UUID savedCardId) { }

    public Prepared prepare(Long orgId, Long packageId, Long userId, String session, UUID savedCardId) {
        var pkg = resolve(orgId, packageId, userId, session);
        var binding = binding(orgId, pkg, userId, session, savedCardId);
        UUID id = approvals.prepare(binding);
        return new Prepared(id, orgId, pkg.getId(), binding.amount(), "JPY", pkg.getCredits(),
                pkg.getStripePriceId(), savedCardId);
    }

    public ApiResponse<WebAuthnReauthenticateBeginResponse> beginPasskey(
            Long orgId, Long packageId, Long userId, String session, UUID id, UUID savedCardId) {
        return approvals.beginPasskey(id, binding(orgId, resolve(orgId, packageId, userId, session), userId, session, savedCardId));
    }

    public void completePasskey(Long orgId, Long packageId, Long userId, String session, UUID id,
                                WebAuthnReauthenticateCompleteRequest request, UUID savedCardId) {
        approvals.completePasskey(id, binding(orgId, resolve(orgId, packageId, userId, session), userId, session, savedCardId), request);
    }

    public MfaEmailSendResponse sendEmail(Long orgId, Long packageId, Long userId, String session, UUID id, UUID savedCardId) {
        return approvals.sendEmail(id, binding(orgId, resolve(orgId, packageId, userId, session), userId, session, savedCardId));
    }

    public void verifyEmail(Long orgId, Long packageId, Long userId, String session, UUID id, String code, UUID savedCardId) {
        approvals.verifyEmail(id, binding(orgId, resolve(orgId, packageId, userId, session), userId, session, savedCardId), code);
    }

    public NotificationCreditCheckoutResponse checkout(
            Long orgId, Long packageId, Long userId, String session, UUID id) {
        var pkg = resolve(orgId, packageId, userId, session);
        mode.requireHostedCheckout(orgId);
        approvals.consumeForRetry(id, binding(orgId, pkg, userId, session, null));
        // 同じ承認IDを一つの購入予約に束縛し、確認した価格・通数を再読込せずに渡す。
        return checkout.createApprovedCheckout(orgId, pkg, userId, id);
    }

    NotificationCreditPackageEntity consumePaymentElement(Long orgId, Long packageId, Long userId, String session,
                                                          UUID transactionId, UUID savedCardId) {
        var pkg = resolve(orgId, packageId, userId, session);
        if (!mode.usesPaymentElement()) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        approvals.consumeForRetry(transactionId, binding(orgId, pkg, userId, session, savedCardId));
        return pkg;
    }

    private NotificationCreditPackageEntity resolve(Long orgId, Long packageId, Long userId, String session) {
        if (!gate.isOpen()) throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        if (!access.isAdmin(userId, orgId, "ORGANIZATION")) throw new BusinessException(CommonErrorCode.COMMON_002);
        if (session == null || session.isBlank()) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        var pkg = packages.findById(packageId)
                .filter(p -> Boolean.TRUE.equals(p.getIsActive()))
                .filter(p -> p.getPriceJpy() != null && p.getPriceJpy().signum() > 0)
                .filter(p -> p.getCredits() != null && p.getCredits() > 0)
                .orElseThrow(() -> new BusinessException(NotificationCreditErrorCode.CREDIT_PACKAGE_NOT_FOUND));
        return pkg;
    }

    private PaymentApprovalStore.Binding binding(Long orgId, NotificationCreditPackageEntity pkg,
                                                  Long userId, String session, UUID savedCardId) {
        if (savedCardId != null) {
            if (!mode.usesPaymentElement()) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            cards.requireAvailable(orgId, savedCardId, false);
        }
        String paymentMethod = savedCardId == null
                ? (mode.usesPaymentElement() ? "STRIPE_ELEMENT_ONE_TIME" : "STRIPE_CHECKOUT")
                : "STRIPE_SAVED_CARD:" + savedCardId;
        return new PaymentApprovalStore.Binding(userId.toString(), session, "NOTIFICATION_CREDIT_PURCHASE",
                orgId.toString(), pkg.getId().toString(), pkg.getPriceJpy().longValueExact(), "JPY",
                pkg.getCredits() + ":" + (pkg.getStripePriceId() == null ? "UNASSIGNED" : pkg.getStripePriceId()),
                paymentMethod);
    }
}
