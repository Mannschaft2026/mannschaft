package com.mannschaft.app.payment.service;

import com.mannschaft.app.billing.BillingContractOperationRecoveryService;
import com.mannschaft.app.billing.BillingSubscriptionWebhookService;
import com.mannschaft.app.billing.api.BillingApprovedCheckoutWebhookDispatcher;
import com.mannschaft.app.billing.api.BillingCheckoutFirstRenewalInvoiceDispatcher;
import com.mannschaft.app.billing.api.BillingCheckoutInitialInvoiceDispatcher;
import com.mannschaft.app.billing.api.BillingCheckoutSubscriptionWebhookDispatcher;
import com.mannschaft.app.billing.invoice.BillingInvoiceAdjustmentWebhookService;
import com.mannschaft.app.billing.invoice.BillingWebhookEventGate;
import com.mannschaft.app.billing.invoice.StripeBillingPayloadParser;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.notification.credit.service.NotificationCreditCheckoutService;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.escrow.EscrowWebhookService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Stripe Webhook の署名を検証し、所有する機能の処理へ振り分ける。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StripeWebhookService {

    private final MemberPaymentWebhookService memberPayments;
    private final StripePaymentProvider stripePaymentProvider;
    private final NotificationCreditCheckoutService notificationCreditCheckoutService;
    /** F22.1 統一決済 P2-b: 与信系（escrow）PaymentIntent イベントの委譲先（設計書 02 §4.2）。 */
    private final EscrowWebhookService escrowWebhookService;
    /** F08.9 P5 第三波: 継続課金（invoice.* / subscription.deleted）イベントの委譲先（設計書 02 §4.2）。 */
    private final MembershipSubscriptionWebhookService membershipSubscriptionWebhookService;
    // TODO: billing ドメイン → payment ドメインの委譲（NotificationCreditCheckoutService と同型）。将来は WebhookEvent で分離予定
    /** F20.1 実決済: 自社受取サブスク（checkout.session.* / invoice.* / subscription.deleted）の委譲先（D-2 で F08.9 と分離）。 */
    private final BillingSubscriptionWebhookService billingSubscriptionWebhookService;
    /** F20.1 PR5-B: 返金 / credit note / dispute の billing 投影。 */
    private final BillingInvoiceAdjustmentWebhookService billingInvoiceAdjustmentWebhookService;
    /** F20.1 PR5-A3: 本 PR で扱わないイベントを RECEIVED のまま記録する共通ゲート。 */
    private final BillingWebhookEventGate billingWebhookEventGate;
    private final StripeBillingPayloadParser billingPayloadParser;
    private final BillingApprovedCheckoutWebhookDispatcher approvedCheckout;
    private final BillingCheckoutInitialInvoiceDispatcher approvedInitialInvoice;
    private final BillingCheckoutSubscriptionWebhookDispatcher approvedCheckoutSubscription;
    private final BillingCheckoutFirstRenewalInvoiceDispatcher approvedFirstRenewalInvoice;

    /** F22.1 与信系 platform Webhook の対象イベント種別（payment_intent.* の接頭辞）。 */
    private static final String ESCROW_EVENT_PREFIX = "payment_intent.";

    /**
     * F20.1 PR5 では<b>まだ扱わない</b>イベント種別（AC-22）。
     *
     * <p>受信記録は残すが {@code process_status} は {@code RECEIVED} のまま確定させない。
     * ここで {@code PROCESSED}/{@code IGNORED} にしてしまうと、PR6 でこれらを実装したときに
     * 冪等ゲートが「確定済み」と判定して<b>永久に拾えなくなる</b>。</p>
     *
     * <p><b>PR6b-1 第9隊 AC-74/75</b>: {@code invoice.payment_action_required} /
     * {@code customer.subscription.pending_update_applied} は billing の受け口へ配線したため
     * ここから外した（{@link MembershipSubscriptionWebhookService#isSubscriptionEvent} 経由で
     * {@link BillingSubscriptionWebhookService} まで届く）。PR5 期に {@code RECEIVED} のまま溜まった
     * 過去分は自動 drain しない（AC-87・正本 05 に明記）。</p>
     */
    private static final java.util.Set<String> PR5_PENDING_EVENT_TYPES = java.util.Set.of();

    /** 同じく PR5 で扱わない種別（接頭辞一致）。 */
    private static final String PENDING_SCHEDULE_PREFIX = "subscription_schedule.";

    /** F20.1 PR5-B: billing の調整（返金 / credit note / dispute）として扱う種別。 */
    private static final String CREDIT_NOTE_EVENT_PREFIX = "credit_note.";
    private static final String DISPUTE_EVENT_PREFIX = "charge.dispute.";

    /**
     * Stripe Webhook を処理する。
     *
     * @param payload   生リクエストボディ
     * @param sigHeader Stripe-Signature ヘッダー
     */
    public void handleWebhook(String payload, String sigHeader) {
        StripePaymentProvider.WebhookEventInfo event;
        try {
            event = stripePaymentProvider.constructEvent(payload, sigHeader);
        } catch (StripeWebhookRetryableException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(PaymentErrorCode.WEBHOOK_SIGNATURE_INVALID, e);
        }

        // ─────────────────────────────────────────────────────────────────
        // 所有判定の順序は Connect/escrow → Billing → F08.9 会費 に固定する（AC-27）。
        // 先に判定したドメインが「自分のものだ」と言えば、後段のドメインには渡らない。
        // ─────────────────────────────────────────────────────────────────

        // F22.1: 与信系（Destination Charge の PaymentIntent）は platform 上に作られ platform Webhook で届く。
        // event_id 冪等＋escrow 特定は EscrowWebhookService に委譲する（設計書 02 §4.2・専用 record で再パース）。
        if (event.type() != null && event.type().startsWith(ESCROW_EVENT_PREFIX)) {
            if (event.notificationCreditPurchaseId() == null) {
                escrowWebhookService.handleWebhook(payload, sigHeader);
            } else if ("payment_intent.succeeded".equals(event.type())) {
                handleNotificationCreditPayment(event);
            }
            return;
        }

        // F20.1 PR5: 本 PR で扱わない種別は「受信したが確定しない」（RECEIVED のまま）で記録する（AC-22〜24）。
        // 200 を返して Stripe の再送を止めつつ、PR6 で拾い直せる状態を保つ。
        if (isPr5PendingEvent(event.type())) {
            recordPendingEvent(payload, event.type());
            return;
        }

        if ("customer.subscription.created".equals(event.type())
                && approvedCheckoutSubscription.handle(payload, sigHeader)) {
            return;
        }
        if (event.type() != null && event.type().startsWith("invoice.") && approvedInitialInvoice.handle(payload, sigHeader)) {
            return;
        }
        // 初回継続請求は、契約への Subscription の紐付けが確定してから汎用 Billing へ渡す。
        if ("invoice.paid".equals(event.type()) && approvedFirstRenewalInvoice.handle(payload, sigHeader)) {
            return;
        }

        // F08.9 P5: invoice.* / customer.subscription.deleted は platform Webhook で届く。
        // event_id 冪等・subscription 逆引き・invoice.created の固定手数料上書きは
        // MembershipSubscriptionWebhookService に委譲する（設計書 02 §4.2）。
        if (MembershipSubscriptionWebhookService.isSubscriptionEvent(event.type())) {
            // F20.1: 自社受取サブスク（billing）は subscriptionId を psp_subscription_ref で逆引きしてヒットすれば
            // billing が処理する。無関係なら false → 従来どおり F08.9 会費側へ（D-2・相互 no-op・AC-38）。
            if (billingSubscriptionWebhookService.handleSubscriptionEventIfBilling(payload, sigHeader)) {
                return;
            }
            // PR6a AC-83: customer.subscription.updated は billing の停止窓の回収の入口として受ける。
            // billing が所有しないと言った updated は、F08.9 会費側が扱う種別でもないため
            // 従来（PR5 の保留リスト）と同じく RECEIVED のまま記録して取りこぼさない。
            // ここで会費側へ渡すと、未対応種別として確定（PROCESSED/IGNORED）され、
            // プラン変更を実装する PR6b が永久に拾えなくなる。
            // PR6b-1 AC-76/AC-75: pending_update_expired / pending_update_applied も同型
            // （billing が所有しなければ従来どおり保留。会費側には無い種別のため渡さない）。
            // CMP-261203-2043: ただし updated のうち、会費側が stripe_subscription_id で所有するものは会費側の
            // handler（Stripe/DB の期末解約予約のずれの収束・警報）へ回す。所有判定は会費側の行の有無だけで行い、
            // 誰も所有しない updated は従来どおり RECEIVED のまま保留する（AC-83/AC-87 を保つ）。
            if (BillingContractOperationRecoveryService.isRecoveryEntryEvent(event.type())
                    && membershipSubscriptionWebhookService.handleSubscriptionUpdatedIfMembership(payload, sigHeader)) {
                return;
            }
            if (BillingContractOperationRecoveryService.isRecoveryEntryEvent(event.type())
                    || BillingSubscriptionWebhookService.SUBSCRIPTION_PENDING_UPDATE_EXPIRED.equals(event.type())
                    || BillingSubscriptionWebhookService.SUBSCRIPTION_PENDING_UPDATE_APPLIED.equals(event.type())) {
                recordPendingEvent(payload, event.type());
                return;
            }
            membershipSubscriptionWebhookService.handleWebhook(payload, sigHeader);
            return;
        }

        switch (event.type()) {
            case "checkout.session.completed" -> {
                if (approvedCheckout.handle(payload, sigHeader)) return;
                // F20.1: metadata.billingContractId があれば billing（サブスク契約 PENDING→ACTIVE）が処理。
                // 無ければ従来の会員費/通知クレジット処理へ。
                if (!billingSubscriptionWebhookService.handleCheckoutCompletedIfBilling(payload, sigHeader)) {
                    if (event.notificationCreditPurchaseId() == null) {
                        memberPayments.handleCheckoutCompleted(event);
                    } else {
                        handleNotificationCreditPayment(event);
                    }
                }
            }
            case "checkout.session.async_payment_succeeded" -> {
                if (event.notificationCreditPurchaseId() != null) {
                    handleNotificationCreditPayment(event);
                }
            }
            case "checkout.session.expired" -> {
                if (!billingSubscriptionWebhookService.handleCheckoutExpiredIfBilling(payload, sigHeader)) {
                    memberPayments.handleCheckoutExpired(event);
                }
            }
            case "charge.refunded" -> handleChargeRefunded(event, payload, sigHeader);
            default -> {
                // F20.1 PR5-B: credit_note.* / charge.dispute.* は billing の調整投影へ。
                if (event.type() != null
                        && (event.type().startsWith(CREDIT_NOTE_EVENT_PREFIX)
                            || event.type().startsWith(DISPUTE_EVENT_PREFIX))
                        && billingInvoiceAdjustmentWebhookService.handleAdjustmentEventIfBilling(payload)) {
                    return;
                }
                log.info("未対応の Webhook イベント: type={}", event.type());
            }
        }

    }

    /** 通知購入の反映が失敗した場合は、200 で受理せず Stripe の再送で復旧する。 */
    private void handleNotificationCreditPayment(StripePaymentProvider.WebhookEventInfo event) {
        try {
            notificationCreditCheckoutService.handlePurchaseCompleted(event);
        } catch (RuntimeException e) {
            throw new StripeWebhookRetryableException(
                    "通知クレジットの決済反映に失敗しました: purchaseId=" + event.notificationCreditPurchaseId(), e);
        }
    }

    /**
     * charge.refunded を処理する。
     *
     * <p>F22.1 P2-c 第二波: 謝礼/会費（escrow・Connect）の返金もこの event で届く。まず escrow 側
     * （{@link EscrowWebhookService#handleChargeRefunded}・event_id 冪等＋行ロック）へ委譲を試み、対象 escrow が
     * 無ければ {@code false} が返るので既存会員費の返金処理へフォールバックする
     * （設計書 02 §6.1）。</p>
     */
    private void handleChargeRefunded(StripePaymentProvider.WebhookEventInfo event, String payload, String sigHeader) {
        // F22.1: escrow（Connect）返金を優先委譲。対象 escrow があれば escrow 側が処理し true を返す。
        if (escrowWebhookService.handleChargeRefunded(payload, sigHeader)) {
            return;
        }

        // F20.1 PR5-B: 次に billing（プラットフォーム受取の請求書）の調整投影。所有判定の順序は
        // Connect/escrow → Billing → F08.9 会費（AC-27）。
        if (billingInvoiceAdjustmentWebhookService.handleAdjustmentEventIfBilling(payload)) {
            return;
        }

        memberPayments.handleChargeRefunded(event);
    }

    /** PR5 で扱わない（受信するが確定させない）イベント種別か。 */
    private boolean isPr5PendingEvent(String type) {
        return type != null
                && (PR5_PENDING_EVENT_TYPES.contains(type) || type.startsWith(PENDING_SCHEDULE_PREFIX));
    }

    /**
     * 保留イベントを {@code RECEIVED} のまま記録する。
     *
     * <p>滞留件数は既存の {@code type} 列だけで判別できる（新規列を足さない・AC-23）。運用クエリは
     * {@code SELECT COUNT(*) FROM stripe_webhook_events WHERE process_status = 'RECEIVED' AND type IN (...)}。</p>
     */
    private void recordPendingEvent(String payload, String type) {
        billingPayloadParser.parseEnvelope(payload).ifPresentOrElse(
                envelope -> billingWebhookEventGate.recordPending(
                        envelope, payload, resolvePendingObjectRef(payload)),
                () -> log.warn("保留対象イベントの封筒を読めませんでした。受信記録を残せません: type={}", type));
    }

    /** 保留イベントの対象オブジェクト参照（invoice があれば invoice ID）を拾う（読めなければ null）。 */
    private String resolvePendingObjectRef(String payload) {
        return billingPayloadParser.parseInvoice(payload)
                .map(com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView::id)
                .orElse(null);
    }
}
