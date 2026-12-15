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
import org.springframework.transaction.annotation.Transactional;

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

    /** 承認消費済みの呼出し元が確定した価格・通数のスナップショットで Checkout を作る。 */
    @Transactional
    public NotificationCreditCheckoutResponse createApprovedCheckout(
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
                .customerScope("ORGANIZATION")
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

            // Stripe Session ID を購入レコードに保存。
            // L118 で save 済み（id 採番済み）の managed entity を直接ミューテートして
            // 同一行 UPDATE にする。toBuilder().build() は id を引き継がず id=null の
            // 新インスタンスになり、idempotency_key の UNIQUE 制約違反（二重 INSERT）で
            // 500 になるため使わない。
            purchase.assignCheckoutSession(sessionInfo.sessionId());
            purchaseRepository.save(purchase);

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
     * {@code checkout.session.completed} Webhook イベントから購入完了を処理する。
     *
     * <p>冪等性: {@code idempotency_key} の UNIQUE 制約により二重処理を防ぐ。
     * 既に PAID 済みの購入レコードはスキップする。</p>
     *
     * @param event Webhook イベント情報（{@code notificationCreditPurchaseId} を含む）
     */
    @Transactional
    public void handlePurchaseCompleted(StripePaymentProvider.WebhookEventInfo event) {
        if (event.notificationCreditPurchaseId() == null) {
            log.warn("notificationCreditPurchaseId が metadata に含まれていません");
            return;
        }

        NotificationCreditPurchaseEntity purchase =
                purchaseRepository.findById(event.notificationCreditPurchaseId()).orElse(null);
        if (purchase == null) {
            log.warn("通知クレジット購入記録が見つかりません: purchaseId={}", event.notificationCreditPurchaseId());
            return;
        }

        // 冪等処理: PAID 済みはスキップ
        if (purchase.getPaymentStatus() == NotificationCreditPurchaseStatus.PAID) {
            log.info("既にPAID済み。スキップ: purchaseId={}", purchase.getId());
            return;
        }

        // 購入レコードをPAIDに更新
        purchase.markAsPaid(event.paymentIntentId(), event.receiptUrl());
        purchaseRepository.save(purchase);

        // クレジット残高に加算
        creditService.addCredits(purchase.getId());

        // 運営領収書の発行契機（F08.12 §5.2）。ID だけを載せてドメイン境界を越える。
        // 受け手は AFTER_COMMIT で受けるため、本トランザクションが落ちれば発行も起きない。
        eventPublisher.publishEvent(new NotificationCreditPurchasePaidEvent(purchase.getId()));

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
}
