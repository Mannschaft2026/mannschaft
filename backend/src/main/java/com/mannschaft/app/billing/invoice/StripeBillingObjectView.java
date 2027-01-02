package com.mannschaft.app.billing.invoice;

import java.math.BigDecimal;
import java.util.List;

/**
 * F20.1 PR5: Stripe webhook の {@code data.object} を投影に必要な形へ写した読み取り専用ビュー群。
 *
 * <p><b>なぜ独自 view なのか</b>: 投影は Stripe SDK のモデルをそのまま持ち回るのではなく、
 * 「投影に必要な項目だけ」を確定した型で受け渡す。これにより
 * {@link com.mannschaft.app.payment.stripe.StripePaymentProvider} の record を PR5 都合で
 * 肥大化させずに済み、payment ドメインへの逆流も起こさない（モジュラーモノリスの境界維持）。</p>
 */
public final class StripeBillingObjectView {

    private StripeBillingObjectView() {
    }

    /**
     * Stripe Event 封筒。
     *
     * @param eventId          {@code evt_xxx}
     * @param type             イベント種別
     * @param livemode         本番/テスト区分
     * @param createdEpochSec  {@code event.created}（単調更新の判定に使う）
     */
    public record EventEnvelope(String eventId, String type, boolean livemode, long createdEpochSec) {
    }

    /** Stripe Invoice。金額はすべて最小通貨単位（JPY は円）。 */
    public record InvoiceView(
            String id,
            String customerRef,
            String subscriptionRef,
            String status,
            String billingReason,
            String currency,
            long subtotal,
            long discount,
            long tax,
            long total,
            Long periodStartEpochSec,
            Long periodEndEpochSec,
            String customerName,
            String customerEmail,
            String customerAddressJson,
            List<InvoiceLineView> lines,
            /**
             * {@code lines} が請求書の<b>全明細</b>であると確認できたか。
             *
             * <p>Stripe の invoice webhook に載る {@code lines.data} は件数上限で切られることがあり、
             * その場合 {@code lines.has_more} が true になる。切られた頁を「全明細」と誤認して
             * 投影を全置換すると、載らなかった明細が恒久的に消える。完全性が確認できないときは
             * false とし、投影側は削除を行わない（更新と追加のみ）。</p>
             */
            boolean linesComplete,
            /** 全明細が届いたか。税参照の展開が完了したかとは独立して扱う。 */
            boolean lineListComplete) {
        public InvoiceView(String id, String customerRef, String subscriptionRef, String status,
                           String billingReason, String currency, long subtotal, long discount, long tax, long total,
                           Long periodStartEpochSec, Long periodEndEpochSec, String customerName, String customerEmail,
                           String customerAddressJson, List<InvoiceLineView> lines, boolean linesComplete) {
            this(id, customerRef, subscriptionRef, status, billingReason, currency, subtotal, discount, tax, total,
                    periodStartEpochSec, periodEndEpochSec, customerName, customerEmail, customerAddressJson, lines,
                    linesComplete, linesComplete);
        }
    }

    /** Stripe Invoice の明細行。 */
    public record InvoiceLineView(
            String id,
            String description,
            BigDecimal quantity,
            long amount,
            long discountAmount,
            long taxAmount,
            boolean taxInclusive,
            boolean proration,
            Integer taxRateBasisPoints,
            String taxName,
            String priceRef,
            Long periodStartEpochSec,
            Long periodEndEpochSec,
            boolean comparableNumbersPresent,
            boolean subscriptionItem,
            String taxRateRef,
            String productRef) {
        public InvoiceLineView(String id, String description, BigDecimal quantity, long amount,
                long discountAmount, long taxAmount, boolean taxInclusive, boolean proration,
                Integer taxRateBasisPoints, String taxName, String priceRef,
                Long periodStartEpochSec, Long periodEndEpochSec, boolean comparableNumbersPresent,
                boolean subscriptionItem) {
            this(id, description, quantity, amount, discountAmount, taxAmount, taxInclusive, proration,
                    taxRateBasisPoints, taxName, priceRef, periodStartEpochSec, periodEndEpochSec,
                    comparableNumbersPresent, subscriptionItem, null, null);
        }

        public InvoiceLineView(String id, String description, BigDecimal quantity, long amount,
                long discountAmount, long taxAmount, boolean taxInclusive, boolean proration,
                Integer taxRateBasisPoints, String taxName, String priceRef,
                Long periodStartEpochSec, Long periodEndEpochSec) {
            this(id, description, quantity, amount, discountAmount, taxAmount, taxInclusive, proration,
                    taxRateBasisPoints, taxName, priceRef, periodStartEpochSec, periodEndEpochSec, true, false);
        }
    }

    /**
     * Stripe Subscription（{@code customer.subscription.pending_update_applied} /
     * {@code pending_update_expired} 等）。
     *
     * <p><b>E2'（PR6b-1 第9隊 AC-79）</b>: {@code pending_update} は Stripe が「適用が済んだ」と
     * 言ってきた時点の Subscription にはもう live な値として載っていない（適用後は消える）。
     * そのため照合材料は Stripe から取得した pending_update ではなく、change 行に<b>あらかじめ
     * 保存しておいた</b> {@code pending_update_expires_at} / {@code pending_update_target_snapshot}
     * と、この view が運ぶ<b>現在の items</b>（{@link #currentItemPriceRef}）である。
     * {@link #pendingUpdateExpiresAtEpochSec} は {@code customer.subscription.updated} が運ぶ
     * <b>まだ存続している</b> pending_update の失効時刻の照合にのみ使う（AC-83）。</p>
     */
    public record SubscriptionView(
            String id,
            String customerRef,
            /** {@code metadata.billingOperationId}（invoice を経由しない解決に使う）。 */
            String billingOperationId,
            Long currentPeriodEndEpochSec,
            /** 現在の items の先頭要素が指す price（単一 item 前提。プラン変更対象の判別に使う）。 */
            String currentItemPriceRef,
            /** live な {@code pending_update.expires_at}（無ければ null＝適用済みか失効後）。 */
            Long pendingUpdateExpiresAtEpochSec,
            /** 単一の全 item を取得できる場合に、承認済み契約の数量を照合する。 */
            Long currentItemQuantity) {
        public SubscriptionView(String id, String customerRef, String billingOperationId, Long currentPeriodEndEpochSec,
                                String currentItemPriceRef, Long pendingUpdateExpiresAtEpochSec) {
            this(id, customerRef, billingOperationId, currentPeriodEndEpochSec, currentItemPriceRef,
                    pendingUpdateExpiresAtEpochSec, null);
        }
    }

    /** Stripe Charge（{@code charge.refunded}）。 */
    public record ChargeView(
            String id,
            String invoiceRef,
            long amount,
            long amountRefunded,
            boolean connectOwned,
            List<RefundView> refunds) {
    }

    /** Stripe Refund。 */
    public record RefundView(String id, long amount, String status, String reason, Long createdEpochSec) {
    }

    /** Stripe CreditNote。 */
    public record CreditNoteView(
            String id, String invoiceRef, long amount, String status, String reason, Long createdEpochSec) {
    }

    /**
     * Stripe Dispute。
     *
     * <p>Dispute 自身は {@code invoice} を持たない（{@code charge} だけを持つ）。対象請求書は
     * charge の {@code invoice} から一意に辿る。webhook の payload で charge が展開されていれば
     * {@code expandedChargeInvoiceRef} に入り、Stripe への再取得を省ける。</p>
     *
     * @param expandedChargeInvoiceRef payload 内で charge が展開されていた場合のその {@code invoice}（無ければ null）
     */
    public record DisputeView(
            String id, String chargeRef, long amount, String status, String reason, Long createdEpochSec,
            String expandedChargeInvoiceRef) {
    }
}
