package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.notification.credit.dto.NotificationCreditCheckoutResponse;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPackageEntity;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseEntity;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseStatus;
import com.mannschaft.app.notification.credit.event.NotificationCreditPurchasePaidEvent;
import org.springframework.context.ApplicationEventPublisher;
import com.mannschaft.app.notification.credit.error.NotificationCreditErrorCode;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPackageRepository;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPurchaseRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * F09.13 通知プリペイドクレジット Checkout サービス。
 *
 * <p>Stripe Checkout Session の作成と Webhook による購入完了処理を担当する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class NotificationCreditCheckoutService {

    private static final String ORGANIZATION_CUSTOMER = "ORGANIZATION";

    private final NotificationCreditPackageRepository packageRepository;
    private final NotificationCreditPurchaseRepository purchaseRepository;
    private final NotificationCreditPurchaseReservationService reservationService;
    private final NotificationCreditCustomerService customerService;
    private final StripePaymentProvider stripePaymentProvider;
    private final NotificationCreditService creditService;
    private final AuditLogService auditLogService;
    private final ApplicationEventPublisher eventPublisher;

    @Value("${app.base-url}")
    private String appBaseUrl;

    // ─────────────────────────────────────────────────────────
    // Checkout セッション作成
    // ─────────────────────────────────────────────────────────

    /**
     * 通知クレジット購入用 Stripe Checkout Session を作成する。
     *
     * <p>処理フロー:</p>
     * <ol>
     *   <li>パッケージ取得・検証</li>
     *   <li>{@code stripe_price_id} が null の場合は Stripe へ Product/Price を遅延登録</li>
     *   <li>組織の通知クレジット専用 Customer を取得 or 生成</li>
     *   <li>{@code notification_credit_purchases} に PENDING レコードを作成</li>
     *   <li>Stripe Checkout Session を作成し URL を返す</li>
     * </ol>
     *
     * @param orgId     購入対象組織ID
     * @param packageId 購入するパッケージID
     * @param userId    購入操作者のユーザーID
     * @return Checkout セッション情報（URL・SessionID）
     */
    @Transactional
    public NotificationCreditCheckoutResponse createCheckout(Long orgId, Long packageId, Long userId) {
        // パッケージ取得
        NotificationCreditPackageEntity pkg = packageRepository.findById(packageId)
                .orElseThrow(() -> new BusinessException(NotificationCreditErrorCode.CREDIT_PACKAGE_NOT_FOUND));

        return createApprovedCheckout(orgId, pkg, userId);
    }

    /** 同じパッケージ内の承認アダプターだけが、確定した価格・通数で Checkout を作る。 */
    @Transactional
    NotificationCreditCheckoutResponse createApprovedCheckout(
            Long orgId, NotificationCreditPackageEntity pkg, Long userId) {
        Long packageId = pkg.getId();
        // Stripe Price の遅延生成
        if (pkg.getStripePriceId() == null) {
            try {
                String stripeProductId = stripePaymentProvider.createProduct(
                        "通知クレジット: " + pkg.getName(), pkg.getId());
                String stripePriceId = stripePaymentProvider.createPrice(
                        stripeProductId, pkg.getPriceJpy(), "JPY");
                pkg.setStripePriceId(stripePriceId);
                packageRepository.save(pkg);
                log.info("Stripe Price 遅延生成: packageId={}, priceId={}", packageId, stripePriceId);
            } catch (Exception e) {
                log.error("Stripe Price 遅延生成失敗: packageId={}", packageId, e);
                throw new BusinessException(NotificationCreditErrorCode.CHECKOUT_FAILED);
            }
        }

        // 通知クレジット専用の組織 Customer を利用する。
        String stripeCustomerId = customerService.resolve(orgId);

        // 購入レコードを PENDING で作成
        NotificationCreditPurchaseEntity purchase = NotificationCreditPurchaseEntity.builder()
                .organizationId(orgId)
                .stripeCustomerRef(stripeCustomerId)
                .customerScope(ORGANIZATION_CUSTOMER)
                .packageId(pkg.getId())
                .purchasedByUserId(userId)
                .creditsGranted(pkg.getCredits())
                .remainingCredits(0L) // 購入完了後に credits_granted にセットされる
                .priceJpy(pkg.getPriceJpy())
                .paymentStatus(NotificationCreditPurchaseStatus.PENDING)
                .idempotencyKey(UUID.randomUUID().toString())
                .build();
        purchase = reservationService.reserve(purchase);

        // Stripe Checkout Session 作成
        try {
            String successUrl = appBaseUrl + "/organizations/" + orgId
                    + "/settings/notification-credits?payment=success";
            String cancelUrl = appBaseUrl + "/organizations/" + orgId
                    + "/settings/notification-credits?payment=cancelled";

            StripePaymentProvider.CheckoutSessionInfo sessionInfo =
                    stripePaymentProvider.createNotificationCreditCheckoutSession(
                            pkg.getStripePriceId(),
                            stripeCustomerId,
                            purchase.getId(),
                            successUrl,
                            cancelUrl,
                            purchase.getIdempotencyKey()
                    );

            // Session だけを条件付き更新し、並行 Webhook の決済状態を上書きしない。
            if (purchaseRepository.assignSessionIfCompatible(purchase.getId(), sessionInfo.sessionId()) != 1) {
                throw new BusinessException(NotificationCreditErrorCode.CHECKOUT_FAILED);
            }

            log.info("通知クレジット Checkout Session 作成: orgId={}, packageId={}, purchaseId={}, sessionId={}",
                    orgId, packageId, purchase.getId(), sessionInfo.sessionId());

            return new NotificationCreditCheckoutResponse(sessionInfo.checkoutUrl(), sessionInfo.sessionId());

        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.error("Stripe Checkout Session 作成失敗: packageId={}, orgId={}", packageId, orgId, e);
            throw new BusinessException(NotificationCreditErrorCode.CHECKOUT_FAILED);
        }
    }

    // ─────────────────────────────────────────────────────────
    // Webhook: 購入完了処理
    // ─────────────────────────────────────────────────────────

    /**
     * 署名検証済みイベントを、購入行と照合して確定する。
     * Webhook の応答前にコミットし、同じ購入に対する並行配送は行ロックで直列化する。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void handlePurchaseCompleted(StripePaymentProvider.WebhookEventInfo event) {
        if (event.notificationCreditPurchaseId() == null || !isConfirmedPayment(event)) {
            return;
        }

        NotificationCreditPurchaseEntity purchase =
                purchaseRepository.findByIdForUpdate(event.notificationCreditPurchaseId()).orElse(null);
        if (purchase == null) {
            log.warn("通知クレジット購入記録が見つかりません: purchaseId={}", event.notificationCreditPurchaseId());
            return;
        }

        if (purchase.getPaymentStatus() != NotificationCreditPurchaseStatus.PENDING) {
            return;
        }
        if (!matchesPurchase(purchase, event)) {
            log.warn("Stripe の決済が通知クレジット購入と一致しません: purchaseId={}, type={}",
                    purchase.getId(), event.type());
            return;
        }
        if (event.sessionId() != null && purchase.getStripeCheckoutSessionId() == null) {
            purchase.assignCheckoutSession(event.sessionId());
        }

        // 購入レコードをPAIDに更新
        purchase.markAsPaid(event.paymentIntentId(), event.receiptUrl());
        purchaseRepository.save(purchase);

        // クレジット残高に加算
        creditService.addCredits(purchase.getId());

        // 運営領収書の発行契機（F08.12 §5.2）。ID だけを載せてドメイン境界を越える。
        // 配信記録も同時に確定し、領収書の発行失敗は決済完了を取り消さず再処理できる。
        eventPublisher.publishEvent(new NotificationCreditPurchasePaidEvent(purchase.getId(), purchase.getPaidAt()));

        // 監査ログ記録
        auditLogService.record(
                AuditEventType.NOTIFICATION_CREDIT_PURCHASED.name(),
                purchase.getPurchasedByUserId(),
                null,
                null,
                purchase.getOrganizationId(),
                null, null, null,
                "{\"purchaseId\":" + purchase.getId()
                        + ",\"credits\":" + purchase.getCreditsGranted()
                        + ",\"priceJpy\":" + purchase.getPriceJpy() + "}"
        );

        log.info("通知クレジット購入完了: purchaseId={}, organizationId={}, credits={}",
                purchase.getId(), purchase.getOrganizationId(), purchase.getCreditsGranted());
    }

    private boolean isConfirmedPayment(StripePaymentProvider.WebhookEventInfo event) {
        var payment = event.paymentDetails();
        if (payment == null || !StringUtils.hasText(event.paymentIntentId())
                || payment.amount() == null || !"jpy".equalsIgnoreCase(payment.currency())) {
            return false;
        }

        return switch (event.type()) {
            case "checkout.session.completed", "checkout.session.async_payment_succeeded" ->
                    "paid".equals(payment.status()) && "payment".equals(payment.checkoutMode())
                            && StringUtils.hasText(event.sessionId());
            case "payment_intent.succeeded" -> "succeeded".equals(payment.status()) && event.sessionId() == null;
            default -> false;
        };
    }

    private boolean matchesPurchase(NotificationCreditPurchaseEntity purchase,
                                    StripePaymentProvider.WebhookEventInfo event) {
        var payment = event.paymentDetails();
        if (purchase.getPriceJpy().compareTo(BigDecimal.valueOf(payment.amount())) != 0) {
            return false;
        }

        String savedSession = purchase.getStripeCheckoutSessionId();
        String savedCustomer = purchase.getStripeCustomerRef();
        // 旧レコードは Customer を保持していない。発行後に保存した Session ID でだけ照合する。
        if (purchase.getCustomerScope() == null && savedCustomer == null) {
            return savedSession != null && savedSession.equals(event.sessionId());
        }
        if (!ORGANIZATION_CUSTOMER.equals(purchase.getCustomerScope())
                || !StringUtils.hasText(savedCustomer) || !savedCustomer.equals(payment.customerId())) {
            return false;
        }
        if ("payment_intent.succeeded".equals(event.type())) {
            return savedSession == null && event.paymentIntentId().equals(purchase.getStripePaymentIntentId());
        }
        if (purchase.getStripePaymentIntentId() != null
                && !purchase.getStripePaymentIntentId().equals(event.paymentIntentId())) {
            return false;
        }
        if (savedSession != null) {
            return savedSession.equals(event.sessionId());
        }

        // Stripe は Session 発行直後、DB への ID 書き込み前にも通知できる。
        // 発行時に埋めた予約固有の参照まで一致した Session のみ、この購入に採用する。
        return purchase.getStripePaymentIntentId() == null && purchase.getIdempotencyKey() != null
                && StripePaymentProvider.notificationCreditCheckoutReference(purchase.getIdempotencyKey())
                .equals(payment.checkoutReference());
    }
}
