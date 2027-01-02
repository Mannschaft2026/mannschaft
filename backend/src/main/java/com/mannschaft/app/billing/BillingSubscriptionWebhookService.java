package com.mannschaft.app.billing;

import com.mannschaft.app.billing.BillingPlanChangeConfirmationService.PaymentFailureDisposition;
import com.mannschaft.app.billing.api.BillingCustomerJpaRepository;
import com.mannschaft.app.billing.api.BillingCheckoutRecoveryRenewal;
import com.mannschaft.app.billing.api.CampaignCheckoutService;
import com.mannschaft.app.billing.invoice.BillingInvoiceOwner;
import com.mannschaft.app.billing.invoice.BillingInvoiceOwner.ContractSource;
import com.mannschaft.app.billing.invoice.BillingInvoiceProjectionService;
import com.mannschaft.app.billing.invoice.BillingWebhookEventGate;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.EventEnvelope;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import com.mannschaft.app.billing.invoice.StripeBillingPayloadParser;
import com.mannschaft.app.payment.WebhookIdempotencyService;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.WebhookProcessStatus;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.BillingSubscriptionWebhookEventInfo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * F20.1 実決済（D-1〜D-4・2026-07-10 御裁可）: 自社受取サブスクの platform Webhook 受信サービス。
 *
 * <p>{@link com.mannschaft.app.payment.service.StripeWebhookService} から委譲され、billing 所有イベントのみを
 * 処理する。所有判定は「{@code checkout.session.*}＝{@code metadata.billingContractId} の有無」「{@code invoice.*} /
 * {@code customer.subscription.deleted}＝{@code psp_subscription_ref} 逆引きヒットの有無」で行い、billing の
 * subscription でなければ何もせず {@code false} を返す（F08.9 会費 webhook へフォールバック・D-2）。</p>
 *
 * <p><b>冪等の二層</b>: (1) {@link WebhookIdempotencyService}（event_id ゲート・at-least-once 再送耐性）＋
 * (2) 各状態遷移メソッドの status 済みチェック（二重発行ゼロ・AC-34）。dispatch 失敗は握り潰さず FAILED 記録＋再送出。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BillingSubscriptionWebhookService {

    private static final String CHECKOUT_COMPLETED = "checkout.session.completed";
    private static final String CHECKOUT_EXPIRED = "checkout.session.expired";
    private static final String INVOICE_EVENT_PREFIX = "invoice.";
    private static final String INVOICE_FINALIZED = "invoice.finalized";
    private static final String INVOICE_VOIDED = "invoice.voided";
    private static final String INVOICE_PAID = "invoice.paid";
    private static final String INVOICE_PAYMENT_FAILED = "invoice.payment_failed";
    /** PR6b-1 第9隊 AC-74: 3DS 等の追加認証要求。upgrade の REQUIRES_ACTION 遷移の入口。 */
    private static final String INVOICE_PAYMENT_ACTION_REQUIRED = "invoice.payment_action_required";
    private static final String SUBSCRIPTION_DELETED = "customer.subscription.deleted";
    /** PR6a AC-83: 停止窓の回収の入口（プラン変更の APPLIED 判定は PR6b の担当）。 */
    private static final String SUBSCRIPTION_UPDATED =
            BillingContractOperationRecoveryService.RECOVERY_ENTRY_EVENT_TYPE;
    /** PR6b-1 AC-40/76: 3DS の追加認証が失効した合図。upgrade の失敗確定の入口。 */
    public static final String SUBSCRIPTION_PENDING_UPDATE_EXPIRED =
            "customer.subscription.pending_update_expired";
    /** PR6b-1 第9隊 AC-75: pending_update（3DS）が適用された合図。upgrade の適用確定の入口。 */
    public static final String SUBSCRIPTION_PENDING_UPDATE_APPLIED =
            "customer.subscription.pending_update_applied";

    private final StripePaymentProvider stripePaymentProvider;
    private final WebhookIdempotencyService idempotencyService;
    private final BillingContractService billingContractService;
    private final BillingContractRepository billingContractRepository;
    /** F20.1 PR5: invoice 投影（3 表への不変投影と fail-closed 検証）。 */
    private final BillingInvoiceProjectionService invoiceProjectionService;
    /** F20.1 PR5: 冪等・所有記録・失敗回数・再送判断の共通ゲート。 */
    private final BillingWebhookEventGate webhookEventGate;
    /** F20.1 PR5: 署名検証済み payload から event 封筒を読む（created の単調更新判定に使う）。 */
    private final StripeBillingPayloadParser payloadParser;
    private final BillingPayerHandoverService payerHandoverService;
    /** PR6a AC-83: {@code customer.subscription.updated} を停止窓の回収の入口として使う。 */
    private final BillingContractOperationRecoveryService operationRecoveryService;
    /** PR6b-1 第7隊: upgrade 確定の原子性（AC-37〜45）。 */
    private final BillingPlanChangeConfirmationService planChangeConfirmationService;
    private final Clock clock;
    private final ApplicationEventPublisher eventPublisher;
    private final BillingCustomerJpaRepository billingCustomers;
    private final BillingContractPriceReconcileRequestRecorder priceReconcileRequests;
    private final BillingCheckoutRecoveryRenewal checkoutRecoveryRenewal;
    private final CampaignCheckoutService campaignCheckout;
    private final TransactionTemplate transactions;

    /**
     * {@code checkout.session.completed} を処理する（billing 所有＝metadata に billingContractId あり）。
     *
     * @return billing が処理したら {@code true}（呼び出し側はフォールバックしない）。billing 非所有なら {@code false}。
     */
    @Transactional
    public boolean handleCheckoutCompletedIfBilling(String payload, String sigHeader) {
        BillingSubscriptionWebhookEventInfo event = stripePaymentProvider.constructBillingSubscriptionEvent(payload, sigHeader);
        if (!CHECKOUT_COMPLETED.equals(event.type()) || event.billingContractId() == null) {
            return false;
        }
        return runGated(event, () -> {
            UUID contractId = UUID.fromString(event.billingContractId());

            // 柱③-B: 引継の新契約（PENDING_HANDOVER）は通常の有償契約とは別経路で確定させる。
            //
            // ここで activatePaidContract を通してはならない。同メソッドは契約を ACTIVE 化したうえで
            // active_contract_pointers を張るが、引継では旧契約が旧期末まで pointer を保持し続けており、
            // スロット単位 UNIQUE（uk_acp_slot）と衝突して webhook 処理ごと落ちる（設計書 §3.1 P0-4）。
            // 引継の新契約は PENDING_HANDOVER のまま据え置き、pointer の付け替えは「旧期末到達」を条件に
            // 切替TXが行う。本 webhook が担うのは (a)引継確定条件の成立、すなわち要求を SWITCHING へ進め、
            // 同時に旧サブスクへ cancel_at_period_end=true を予約することである（設計書 §3.6 表(a)・AC-6/AC-31）。
            var checkoutContract = billingContractRepository.findById(contractId);
            if (checkoutContract.filter(contract -> contract.getInitialCardRegistrationId() != null).isPresent()) {
                // 専用顧客の引継ぎは Checkout の状態から進めない。
                return WebhookProcessStatus.IGNORED;
            }
            var handoverRequestId = checkoutContract.map(BillingContractEntity::getHandoverRequestId);
            if (handoverRequestId.isPresent()) {
                payerHandoverService.onHandoverCheckoutCompleted(
                        handoverRequestId.get(), event.subscriptionId());
                return WebhookProcessStatus.PROCESSED;
            }

            billingContractService.activatePaidContract(
                    contractId, event.customerId(), event.subscriptionId(),
                    toLdt(event.currentPeriodEndEpochSec()));
            return WebhookProcessStatus.PROCESSED;
        });
    }

    /**
     * {@code checkout.session.expired} を処理する（billing 所有＝metadata に billingContractId あり）。
     */
    @Transactional
    public boolean handleCheckoutExpiredIfBilling(String payload, String sigHeader) {
        BillingSubscriptionWebhookEventInfo event = stripePaymentProvider.constructBillingSubscriptionEvent(payload, sigHeader);
        if (!CHECKOUT_EXPIRED.equals(event.type()) || event.billingContractId() == null) {
            return false;
        }
        return runGated(event, () -> {
            UUID contractId = UUID.fromString(event.billingContractId());

            // 柱③-B: 引継の新契約（PENDING_HANDOVER）は通常契約とは別経路で放棄する（設計書 §3.6・検分1巡目 P1-3）。
            //
            // abandonPendingContract は (1) PENDING 以外を no-op とするため PENDING_HANDOVER には効かず、
            // (2) スロット単位で pointer を物理 DELETE するため、仮に効かせると旧契約の entitlement を
            // 巻き添えで剥がす（引継では旧契約が旧期末まで同じスロットの pointer を保持し続けている）。
            // よって引継側では承諾を REQUESTED へ巻き戻し、旧契約に触れないまま再承諾可能な状態へ戻す。
            var checkoutContract = billingContractRepository.findById(contractId);
            if (checkoutContract.filter(contract -> contract.getInitialCardRegistrationId() != null).isPresent()) {
                // 専用顧客の引継ぎは Checkout の状態から進めない。
                return WebhookProcessStatus.IGNORED;
            }
            var handoverRequestId = checkoutContract.map(BillingContractEntity::getHandoverRequestId);
            if (handoverRequestId.isPresent()) {
                // イベント元の契約 ID を渡す。過去の承諾試行の expired が遅れて届いても、
                // その後に成立した別 ADMIN の承諾を巻き戻さないための照合キーである。
                payerHandoverService.onHandoverCheckoutExpired(handoverRequestId.get(), contractId);
                return WebhookProcessStatus.PROCESSED;
            }

            billingContractService.abandonPendingContract(contractId);
            return WebhookProcessStatus.PROCESSED;
        });
    }

    /**
     * {@code invoice.*} / {@code customer.subscription.deleted} を処理する（billing 所有＝psp_subscription_ref 逆引きヒット）。
     *
     * @return billing の subscription なら処理して {@code true}。無関係（F08.9 会費 等）なら {@code false}。
     */
    public boolean handleSubscriptionEventIfBilling(String payload, String sigHeader) {
        BillingSubscriptionWebhookEventInfo event = stripePaymentProvider.constructBillingSubscriptionEvent(payload, sigHeader);
        var readCommitted = new TransactionTemplate(java.util.Objects.requireNonNull(transactions.getTransactionManager()));
        readCommitted.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        if (event.type() != null && event.type().startsWith(INVOICE_EVENT_PREFIX)) {
            Optional<InvoiceView> invoiceView = invoiceProjectionService.readInvoice(payload);
            // Stripe からの再取得と購入者の確認を、請求の投影・契約遷移のトランザクションより先に行う。
            boolean campaignInvoice = INVOICE_PAID.equals(event.type()) && invoiceView
                    .filter(invoice -> invoice.id() != null && invoice.customerRef() != null)
                    .map(invoice -> observeCampaignPayment(invoice, event.livemode()))
                    .orElse(false);
            return Boolean.TRUE.equals(readCommitted.execute(status ->
                    handleInvoiceEventIfBilling(payload, event, invoiceView, campaignInvoice)));
        }
        return Boolean.TRUE.equals(readCommitted.execute(status -> handleSubscriptionEvent(payload, event)));
    }

    private boolean handleSubscriptionEvent(String payload, BillingSubscriptionWebhookEventInfo event) {
        String subscriptionId = event.subscriptionId();
        Optional<BillingContractEntity> subscriptionContract = subscriptionId == null ? Optional.empty()
                : billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(subscriptionId);
        if (subscriptionContract.isEmpty()) {
            // billing の subscription ではない → F08.9 会費側へフォールバック（相互 no-op・AC-38）。
            return false;
        }
        var contract = subscriptionContract.get();
        boolean dedicated = contract.getInitialCardRegistrationId() != null;
        if (dedicated) {
            var owner = invoiceProjectionService.resolveKnownDedicatedOwner(subscriptionId, event.customerId())
                    .filter(resolved -> contract.getId().equals(resolved.contractId()));
            if (owner.isEmpty()) {
                return runGated(event, () -> {
                    throw new StripeWebhookRetryableException("専用 Subscription の Customer を確認できません");
                });
            }
            if (contract.getStatus() == ContractStatus.PENDING_HANDOVER) {
                return runGated(event, () -> WebhookProcessStatus.IGNORED);
            }
        }
        if (SUBSCRIPTION_UPDATED.equals(event.type())) {
            return handleSubscriptionUpdatedForRecovery(event, contract, dedicated);
        }
        if (SUBSCRIPTION_PENDING_UPDATE_EXPIRED.equals(event.type())) {
            return handlePendingUpdateExpired(event, contract);
        }
        if (SUBSCRIPTION_PENDING_UPDATE_APPLIED.equals(event.type())) {
            return handlePendingUpdateApplied(event, payload, contract);
        }

        return runGated(event, () -> switch (event.type()) {
            case SUBSCRIPTION_DELETED -> {
                billingContractService.expireSubscriptionContract(subscriptionId, toLdt(event.currentPeriodEndEpochSec()));
                yield WebhookProcessStatus.PROCESSED;
            }
            default -> {
                log.info("F20.1 決済: 未対応の billing subscription イベント: type={}", event.type());
                yield WebhookProcessStatus.IGNORED;
            }
        });
    }

    /**
     * {@code invoice.*} を処理する（F20.1 PR5）。
     *
     * <p><b>所有判定（AC-25）</b>: {@code psp_subscription_ref} の DB ヒット<b>単独では所有と断定しない</b>。
     * {@code invoice.customer} が scope 所有の {@code billing_customers} に一致することを併せて確かめる。
     * subscription は自分のものなのに customer が別人という検体は、所有はしているが処理できない
     * <b>一時失敗</b>として扱い（確定させず attempt_count を積む）、200 で握り潰さない（AC-13）。</p>
     *
     * <p><b>一体性（AC-18/20）</b>: invoice 投影と契約遷移は同一トランザクション・同一イベントで成否する。
     * 片方だけコミットされることはない。</p>
     */
    /**
     * {@code customer.subscription.pending_update_expired} を処理する（AC-40）。
     *
     * <p>invoice を経由しない失敗確定の入口。event の {@code metadata.billingOperationId}
     * （{@link BillingSubscriptionWebhookEventInfo#billingOperationId()}）から直接 change を
     * 解決する。upgrade の change でなければ所有を主張しない（{@code false}）。</p>
     */
    private boolean handlePendingUpdateExpired(BillingSubscriptionWebhookEventInfo event,
                                               BillingContractEntity contract) {
        UUID operationId = event.billingOperationId() == null || event.billingOperationId().isBlank()
                ? null : UUID.fromString(event.billingOperationId());
        Optional<BillingContractChangeEntity> change =
                planChangeConfirmationService.resolveByOperationId(operationId);
        if (change.isEmpty()) {
            return false;
        }
        return runGated(event, () -> {
            var target = contract.getInitialCardRegistrationId() == null ? change.get()
                    : planChangeConfirmationService.lockDedicatedChange(change.get(), contract.getId(),
                            event.customerId(), event.subscriptionId());
            planChangeConfirmationService.confirmFailed(target, "PENDING_UPDATE_EXPIRED");
            return WebhookProcessStatus.PROCESSED;
        });
    }

    /** 承認済み新規契約の初回更新を、署名原文と Stripe の完全な請求書から投影する。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean handleApprovedFirstRenewal(String payload, BillingSubscriptionWebhookEventInfo signed, InvoiceView invoice,
                                               UUID contractId, String subscriptionId, long periodStart, long periodEnd) {
        if (signed == null || !INVOICE_PAID.equals(signed.type()) || signed.eventId() == null || signed.eventId().isBlank()
                || contractId == null || subscriptionId == null || subscriptionId.isBlank() || periodEnd <= periodStart
                || invoice == null || !subscriptionId.equals(invoice.subscriptionRef())
                || (signed.subscriptionId() != null && !subscriptionId.equals(signed.subscriptionId()))) {
            throw new StripeWebhookRetryableException("署名済み初回更新と請求書が一致しません");
        }
        EventEnvelope envelope = payloadParser.parseEnvelope(payload)
                .filter(e -> e.createdEpochSec() > 0 && signed.eventId().equals(e.eventId())
                        && signed.type().equals(e.type()) && signed.livemode() == e.livemode())
                .orElseThrow(() -> new StripeWebhookRetryableException("署名済み初回更新の通知を確認できません"));
        BillingInvoiceOwner owner = invoiceProjectionService.resolveBoundOwner(invoice)
                .filter(o -> contractId.equals(o.contractId()))
                .orElseThrow(() -> new StripeWebhookRetryableException("初回更新の請求先と契約が一致しません"));
        return webhookEventGate.run(envelope, payload, invoice.id(), contractId, owner.billingCustomerId(), () -> {
            invoiceProjectionService.projectApprovedFirstRenewal(invoice, owner, envelope.createdEpochSec());
            billingContractService.completeApprovedFirstRenewal(contractId, subscriptionId,
                    Instant.ofEpochSecond(periodStart), Instant.ofEpochSecond(periodEnd),
                    // 契約ロック取得後に、先行する支払失敗の投影と確定記録を非ロックで読む。
                    () -> idempotencyService.hasProcessedBillingPaymentFailure(signed.livemode(), contractId,
                            owner.billingCustomerId(), invoiceProjectionService.findLaterUnpaidRenewalRefs(
                                    owner, invoice, Instant.ofEpochSecond(periodEnd))));
        });
    }

    /**
     * {@code customer.subscription.pending_update_applied} を処理する（PR6b-1 第9隊 AC-75/79/80）。
     *
     * <p>invoice を経由しない適用確定の入口。event の {@code metadata.billingOperationId} から
     * 直接 change を解決する（{@link #handlePendingUpdateExpired} と同型）。upgrade の change でなければ
     * 所有を主張しない（{@code false}）。確定条件（invoice.paid 済み・E2' の items 照合）は
     * {@link BillingPlanChangeConfirmationService#confirmAppliedIfMatchingItems} に委ねる。</p>
     */
    private boolean handlePendingUpdateApplied(BillingSubscriptionWebhookEventInfo event, String payload,
                                               BillingContractEntity contract) {
        UUID operationId = event.billingOperationId() == null || event.billingOperationId().isBlank()
                ? null : UUID.fromString(event.billingOperationId());
        Optional<BillingContractChangeEntity> change =
                planChangeConfirmationService.resolveByOperationId(operationId);
        if (change.isEmpty()) {
            return false;
        }
        var subscription = payloadParser.parseSubscription(payload);
        return runGated(event, () -> {
            BillingPlanChangeConfirmationService.AppliedConfirmation confirmation;
            if (contract.getInitialCardRegistrationId() == null) {
                confirmation = planChangeConfirmationService.confirmAppliedIfMatchingItems(change.get(),
                        subscription.map(com.mannschaft.app.billing.invoice.StripeBillingObjectView.SubscriptionView::currentItemPriceRef)
                                .orElse(null));
            } else {
                var signed = subscription
                        .filter(view -> event.subscriptionId().equals(view.id())
                                && java.util.Objects.equals(event.customerId(), view.customerRef())
                                && operationId.toString().equals(view.billingOperationId())
                                && view.pendingUpdateExpiresAtEpochSec() == null)
                        .orElseThrow(() -> new StripeWebhookRetryableException("専用プラン変更の適用通知を照合できません"));
                var target = planChangeConfirmationService.lockDedicatedChange(change.get(), contract.getId(),
                        signed.customerRef(), signed.id());
                confirmation = planChangeConfirmationService.confirmDedicatedApplied(target, signed);
            }
            if (confirmation
                    == BillingPlanChangeConfirmationService.AppliedConfirmation.AWAITING_INVOICE_PAID) {
                // 【修繕・P1-2】applied が invoice.paid より先着した。ここで PROCESSED として
                // 消費すると、Stripe は applied を再発行しないため change は REQUIRES_ACTION の
                // まま固まり、pointer が後続のあらゆる操作を恒久的に遮断する。
                //
                // よって消費せず例外を投げる。runGated が受信記録を FAILED にして例外を再送出し、
                // Controller が 5xx を返すことで Stripe が同じ event を再送する
                // （FAILED 行は WebhookIdempotencyService#tryBegin が再処理を許可する・AC-85 の流儀）。
                // 再送までの間に invoice.paid が届いて投影されるため、再送時には確定できる。
                //
                // 【なぜ invoice.paid 側で Stripe を引き直さないのか】 paid 側から
                // retrieveSubscription で現在 items を取りに行く方式は、(1) webhook の処理中に
                // 同期の外部往復を挟み、(2) Stripe が一時的に引けないだけで「確定できたはずの
                // 正常順序（paid → applied）」まで 5xx にしてしまう。順序の逆転という稀な事象の
                // 受け皿は、既存の再送機構で足りる。
                // StripeWebhookRetryableException でなければならない。StripeWebhookController の
                // 包括 catch は<b>それ以外の例外を 200 で畳む</b>ため、素の RuntimeException では
                // Stripe が再送せず、狙った受け皿が働かない。
                throw new StripeWebhookRetryableException(
                        "pending_update_applied が invoice.paid より先着したため確定できない。"
                                + "再送に委ねる: eventId=" + event.eventId()
                                + ", changeId=" + change.get().getId());
            }
            return WebhookProcessStatus.PROCESSED;
        });
    }

    private boolean handleInvoiceEventIfBilling(String payload, BillingSubscriptionWebhookEventInfo event,
            Optional<InvoiceView> invoiceView, boolean campaignInvoice) {
        Optional<BillingInvoiceOwner> owner = invoiceView.flatMap(invoiceProjectionService::resolveOwner);
        String subscriptionId = invoiceView.map(InvoiceView::subscriptionRef).orElse(event.subscriptionId());
        Optional<BillingContractEntity> bySubscription = subscriptionId == null
                ? Optional.empty()
                : billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(subscriptionId);

        if (owner.isEmpty() && bySubscription.isEmpty()) {
            // どちらの経路でも自分のものだと言えない → 未消費のまま F08.9 会費側へフォールバック（AC-7）。
            return campaignInvoice;
        }

        long eventCreated = payloadParser.parseEnvelope(payload)
                .map(EventEnvelope::createdEpochSec)
                .filter(sec -> sec > 0L)
                .orElseGet(() -> clock.instant().getEpochSecond());
        EventEnvelope envelope = new EventEnvelope(
                event.eventId(), event.type(), event.livemode(), eventCreated);
        String invoiceRef = invoiceView.map(InvoiceView::id).orElse(null);

        if (owner.isEmpty()) {
            var contract = bySubscription.orElseThrow();
            if (invoiceView.isEmpty() && contract.getInitialCardRegistrationId() == null
                    && (!INVOICE_PAID.equals(event.type())
                        || !checkoutRecoveryRenewal.requiresVerifiedPayment(contract.getId(), subscriptionId))) {
                // 旧経路では本文が読めない場合も登録済み Subscription の契約遷移を維持する。
                return webhookEventGate.runWithStatus(envelope, payload, invoiceRef,
                        contract.getId(), contract.getBillingCustomerId(),
                        () -> contract.getStatus() == ContractStatus.PENDING_HANDOVER ? WebhookProcessStatus.PROCESSED
                                : applyContractTransition(event, subscriptionId, event.currentPeriodEndEpochSec(),
                                        invoiceRef, null, false, Optional.empty(), PaymentFailureDisposition.KEEP_PENDING));
            }
            return webhookEventGate.runWithStatus(envelope, payload, invoiceRef, null, null,
                    () -> {
                        throw new IllegalStateException(
                                "請求書の Stripe Customer と契約の所有者を照合できません: invoice=" + invoiceRef);
                    });
        }

        BillingInvoiceOwner resolved = owner.get();
        InvoiceView invoice = invoiceView.orElseThrow();
        boolean dedicated = resolved.source() != ContractSource.SCOPE;
        boolean projectionOnly = resolved.source() == ContractSource.DEDICATED_PROJECTION_ONLY
                || bySubscription.filter(c -> c.getStatus() == ContractStatus.PENDING_HANDOVER).isPresent();

        // Stripe の補助照合は invoice の INSERT/UPDATE と行ロックより前に済ませる。
        Optional<BillingContractChangeEntity> resolvedPlanChange = projectionOnly ? Optional.empty()
                : planChangeConfirmationService.resolveByInvoice(invoiceRef, subscriptionId);
        var verifiedRecoveredCycle = !projectionOnly && !dedicated && resolvedPlanChange.isEmpty() && INVOICE_PAID.equals(event.type())
                ? checkoutRecoveryRenewal.prepare(resolved, invoice, event.livemode(), payload)
                : Optional.<BillingCheckoutRecoveryRenewal.VerifiedCycle>empty();
        return webhookEventGate.runWithStatus(envelope, payload, invoiceRef,
                resolved.contractId(), resolved.billingCustomerId(),
                () -> {
                    boolean paymentFailed = INVOICE_PAYMENT_FAILED.equals(event.type());
                    PaymentFailureDisposition paymentFailure = paymentFailed && resolvedPlanChange.isPresent()
                            ? planChangeConfirmationService.inspectPaymentFailure(resolvedPlanChange.get(), invoiceRef)
                            : PaymentFailureDisposition.KEEP_PENDING;
                    Optional<BillingContractChangeEntity> currentPlanChange = resolvedPlanChange;
                    if (dedicated && !projectionOnly) {
                        boolean paid = INVOICE_PAID.equals(event.type());
                        if (resolvedPlanChange.isPresent()) {
                            // Stripe 読取は行ロックより前に済ませる。投影と変更確定は同じ operation の順番で直列化する。
                            var evidence = paid ? planChangeConfirmationService.readDedicatedPaidInvoice(invoice) : null;
                            var change = planChangeConfirmationService.lockDedicatedChange(resolvedPlanChange.get(),
                                    resolved.contractId(), invoice.customerRef(), subscriptionId);
                            if (paid) planChangeConfirmationService.verifyDedicatedPaidInvoice(change, invoice, evidence);
                            currentPlanChange = Optional.of(change);
                        } else if ("subscription_update".equals(invoice.billingReason())) {
                            // 承認済み変更を確認できない差額を、通常更新として投影・期間延長しない。
                            throw new StripeWebhookRetryableException("専用プラン変更の差額と元の操作をまだ確認できません");
                        }
                    }
                    if (verifiedRecoveredCycle.isPresent()) {
                        checkoutRecoveryRenewal.apply(verifiedRecoveredCycle.get(), resolved, envelope.createdEpochSec());
                        return WebhookProcessStatus.PROCESSED;
                    }
                    var projected = invoiceProjectionService.project(
                            invoice, resolved, event.type(), envelope.createdEpochSec());
                    if (projectionOnly) {
                        return WebhookProcessStatus.PROCESSED;
                    }
                    Long periodEnd = event.currentPeriodEndEpochSec();
                    if (dedicated && currentPlanChange.isEmpty()) {
                        // 専用契約の初回確定は引継ぎ専管。継続請求には Stripe 明細のサービス期間を使う。
                        periodEnd = projected.servicePeriodEnd();
                        if (paymentFailed) {
                            if (periodEnd != null && projected.eventStateApplied()) {
                                billingContractService.markDedicatedContractPastDue(subscriptionId, toLdt(periodEnd));
                            }
                            return WebhookProcessStatus.PROCESSED;
                        }
                        if (periodEnd == null || isPastServicePeriod(bySubscription, periodEnd)) {
                            return WebhookProcessStatus.PROCESSED;
                        }
                    }
                    return applyContractTransition(event, subscriptionId, periodEnd, invoiceRef,
                            payloadParser.eventRequestIdempotencyKey(payload), true, currentPlanChange, paymentFailure);
                });
    }

    private boolean isPastServicePeriod(Optional<BillingContractEntity> contract, long periodEnd) {
        return contract.map(BillingContractEntity::getCurrentPeriodEnd)
                .map(currentEnd -> toLdt(periodEnd).isBefore(currentEnd))
                .orElse(false);
    }

    private boolean observeCampaignPayment(InvoiceView invoice, boolean live) {
        try {
            return campaignCheckout.observePaid(invoice.id(), invoice.subscriptionRef(), invoice.customerRef(), live);
        } catch (RuntimeException ex) {
            throw new StripeWebhookRetryableException("割引購入の入金照合を再試行します", ex);
        }
    }

    /**
     * invoice イベントに対応する契約側の遷移を適用する（投影と同一トランザクション）。
     *
     * <p><b>E8（PR6b-1・AC-44/45）</b>: この invoice が upgrade の差額請求（{@code billing_contract_changes}
     * に対応行がある）なら、契約本体の {@code markContractPastDue}/{@code extendContractPeriod} へは
     * <b>流用しない</b>。旧プランの通常請求は滞っていないのに契約が {@code PAST_DUE} に落ちる、
     * 差額の支払いで契約期間が延長される、という実在の誤遷移を遮断する。確定は
     * {@link BillingPlanChangeConfirmationService} が change 側だけで完結させる。</p>
     */
    private WebhookProcessStatus applyContractTransition(
            BillingSubscriptionWebhookEventInfo event, String subscriptionId, Long periodEnd,
            String invoiceRef, String requestKey, boolean ownerVerified,
            Optional<BillingContractChangeEntity> planChange, PaymentFailureDisposition paymentFailure) {

        if (planChange.isPresent()) {
            return switch (event.type()) {
                case INVOICE_PAID -> {
                    // PR6b-1 第9隊 AC-79/80（E2'）: pending_update（3DS）経路は invoice.paid だけで
                    // APPLIED にしない。適用確定は customer.subscription.pending_update_applied の
                    // 現在 items 照合に委ねる（confirmAppliedIfMatchingItems）。同期成功（pending_update
                    // を経由しない upgrade）は従来どおり invoice.paid の一点で確定する（E6'・AC-37）。
                    if (planChange.get().getPendingUpdateExpiresAt() != null) {
                        // 3DS 経路: 支払いの成立だけを記録し（invoice ref の bind）、APPLIED への
                        // 遷移は customer.subscription.pending_update_applied の items 照合に委ねる。
                        // applied が先着していた場合は、その event が消費されずに再送されてくる
                        // （handlePendingUpdateApplied の AWAITING_INVOICE_PAID 分岐）。
                        planChangeConfirmationService.acknowledgePendingPayment(
                                planChange.get(), invoiceRef);
                    } else {
                        planChangeConfirmationService.confirmPaid(planChange.get(), invoiceRef);
                    }
                    yield WebhookProcessStatus.PROCESSED;
                }
                case INVOICE_PAYMENT_ACTION_REQUIRED -> {
                    // AC-74/78: ここに来る時点で owner（customer/subscription の二重照合）は
                    // handleInvoiceEventIfBilling が既に確認済み。confirmRequiresAction 側の
                    // IN_FLIGHT 判定が単調維持（AC-82/83）と冪等（AC-86）を担う。
                    planChangeConfirmationService.confirmRequiresAction(planChange.get());
                    yield WebhookProcessStatus.PROCESSED;
                }
                case INVOICE_PAYMENT_FAILED -> {
                    switch (paymentFailure) {
                        case TERMINAL -> planChangeConfirmationService.confirmFailed(
                                planChange.get(), "INVOICE_PAYMENT_FAILED");
                        case PROVIDER_UNCOLLECTIBLE -> planChangeConfirmationService.confirmFailed(
                                planChange.get(), BillingPlanChangeCancellationService.PROVIDER_UNCOLLECTIBLE,
                                null, invoiceRef);
                        case REQUIRES_ACTION -> planChangeConfirmationService.confirmRequiresAction(planChange.get());
                        case KEEP_PENDING -> { /* 支払試行の失敗だけでは進行中の変更を閉じない。 */ }
                    }
                    yield WebhookProcessStatus.PROCESSED;
                }
                case INVOICE_VOIDED -> {
                    if (!ownerVerified) {
                        yield WebhookProcessStatus.IGNORED;
                    }
                    planChangeConfirmationService.confirmFailed(planChange.get(), "INVOICE_VOIDED", requestKey, invoiceRef);
                    yield WebhookProcessStatus.PROCESSED;
                }
                case INVOICE_FINALIZED -> WebhookProcessStatus.PROCESSED;
                default -> {
                    log.info("F20.1 決済: 契約遷移を伴わない billing upgrade invoice イベント: type={}", event.type());
                    yield WebhookProcessStatus.IGNORED;
                }
            };
        }

        return switch (event.type()) {
            case INVOICE_PAID -> {
                if (subscriptionId != null) {
                    billingContractService.extendContractPeriod(
                            subscriptionId, toLdt(periodEnd));
                }
                yield WebhookProcessStatus.PROCESSED;
            }
            case INVOICE_PAYMENT_FAILED -> {
                if (subscriptionId != null) {
                    billingContractService.markContractPastDue(subscriptionId);
                }
                yield WebhookProcessStatus.PROCESSED;
            }
            case INVOICE_FINALIZED, INVOICE_VOIDED -> WebhookProcessStatus.PROCESSED;
            default -> {
                log.info("F20.1 決済: 契約遷移を伴わない billing invoice イベント: type={}", event.type());
                yield WebhookProcessStatus.IGNORED;
            }
        };
    }

    /**
     * {@code customer.subscription.updated} の照合依頼を耐久化してから、既存の停止窓回収を試みる。
     *
     * <p>Stripe が「反映した」と言ってきているため stale しきい値は適用せず、その契約に非終端
     * operation が残っていればその場で回収する。プラン変更（items 差し替え・{@code pending_update}）の
     * {@code APPLIED} 判定は PR6b の担当であり、本 PR では行わない。</p>
     *
     * <p>通常の updated も価格照合の入口として処理する。プラン変更の APPLIED や請求期間の変更は
     * この入口で行わない。照合側も operation/pending change がある間は解除・停止を推測しない。</p>
     *
     * <p>受付の独立TXが外側自身の契約行ロックを待たないよう、回収の書込より先に受付をコミットする。
     * 回収は重複イベントでも従来どおり試み、status CAS が二重反映を防ぐ（AC-82）。</p>
     *
     * @param event          署名検証済みイベント
     * @param contract subscription の逆引きで見つかった非削除の billing 契約
     * @param dedicatedOwnerVerified 専用契約の所有照合が完了したこと
     * @return 所有確認できた通常更新、または確定済み重複は {@code true}
     */
    private boolean handleSubscriptionUpdatedForRecovery(
            BillingSubscriptionWebhookEventInfo event, BillingContractEntity contract, boolean dedicatedOwnerVerified) {
        try {
            if (!dedicatedOwnerVerified && !ownsSubscriptionCustomer(contract, event.customerId())) {
                // subscription だけの一致で別 Customer のイベントを回収へ渡さない。
                return runGated(event, () -> {
                    throw new StripeWebhookRetryableException("料金確認の対象 Customer を確認できません");
                });
            }
            boolean handled = runGated(event, () -> {
                // この独立TXのcommitが完了する前に受信をPROCESSEDへ確定しない。
                if (priceReconcileRequests.record(contract.getId())) {
                    // 即時起こしは高速化だけを担う。失われてもDBの依頼を定期バッチが拾う。
                    eventPublisher.publishEvent(new BillingContractPriceReconcileRequestedEvent(contract.getId()));
                }
                return WebhookProcessStatus.PROCESSED;
            });
            // 受信gateが重複でも、既存の停止窓回収を省略しない。外部価格照合は外側commit後に行う。
            String subscriptionRef = contract.getPspSubscriptionRef();
            if (!operationRecoveryService.recoverQuarantinedResumeFromWebhook(subscriptionRef,
                    event.billingOperationId(), event.customerId(), event.currentPeriodEndEpochSec())) {
                operationRecoveryService.recoverBySubscriptionRef(subscriptionRef);
            }
            return handled;
        } catch (StripeWebhookRetryableException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            // 受付やFAILED記録そのものが落ちても、上位の包括catchに200で畳ませずStripe再送へつなぐ。
            throw new StripeWebhookRetryableException("料金確認の受付を完了できませんでした", failure);
        }
    }

    private boolean ownsSubscriptionCustomer(BillingContractEntity contract, String customerRef) {
        if (customerRef == null || customerRef.isBlank()) {
            return false;
        }
        if (contract.getPspCustomerRef() != null && !customerRef.equals(contract.getPspCustomerRef())) {
            return false;
        }
        if (contract.getBillingCustomerId() == null) {
            // 旧契約も、保存された外部参照と完全一致する場合だけ所有を認める。
            return customerRef.equals(contract.getPspCustomerRef());
        }
        return billingCustomers.findById(contract.getBillingCustomerId())
                .filter(customer -> customer.getDeletedAt() == null && "ACTIVE".equals(customer.getStatus())
                        && customer.getScopeKind() == contract.getScopeKind()
                        && java.util.Objects.equals(customer.getScopeId(), contract.getScopeId())
                        && customerRef.equals(customer.getPspCustomerRef()))
                .isPresent();
    }

    /**
     * event_id 冪等ゲートを通してハンドラを実行する（再送耐性・FAILED 記録・再送出）。所有済みイベントの
     * 二重受信（確定済み）は処理せず {@code true} を返す（membership へフォールバックさせない）。
     */
    private boolean runGated(BillingSubscriptionWebhookEventInfo event, java.util.function.Supplier<WebhookProcessStatus> handler) {
        boolean shouldProcess = idempotencyService.tryBegin(event.eventId(), event.type(), event.livemode());
        if (!shouldProcess) {
            return true; // 真の重複（確定済み）。billing 所有なのでフォールバックはしない。
        }
        WebhookProcessStatus result;
        try {
            result = handler.get();
        } catch (RuntimeException e) {
            idempotencyService.markFailed(event.eventId());
            log.warn("F20.1 決済 Webhook ハンドラ失敗。FAILED 記録のうえ再送出します: eventId={}, type={}",
                    event.eventId(), event.type(), e);
            throw e;
        }
        idempotencyService.markProcessed(event.eventId(), result);
        return true;
    }

    private LocalDateTime toLdt(Long epochSec) {
        return epochSec == null ? null : LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSec), clock.getZone());
    }
}
