package com.mannschaft.app.billing.invoice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.ChargeView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.CreditNoteView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.DisputeView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.EventEnvelope;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceLineView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.RefundView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.SubscriptionView;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * F20.1 PR5: 署名検証済みの生 payload から billing 投影に必要な項目を取り出すパーサ。
 *
 * <p><b>署名検証との関係</b>: 本パーサは検証を行わない。呼び出し元
 * （{@code StripeWebhookService} → {@code BillingSubscriptionWebhookService} 等）が
 * {@code Webhook.constructEvent} で署名検証を通したあとの payload だけを渡す契約である。
 * 検証前の payload を渡してはならない。</p>
 *
 * <p><b>なぜ SDK のモデルを使わないのか</b>: Stripe SDK の {@code Invoice} は
 * {@code EventDataObjectDeserializer} の API version 一致を前提とし、ずれると
 * {@code getObject()} が空になって Stripe API へ retrieve しに行く。投影は
 * 「webhook に載っている値」だけを正本にしたいので、SDK の再取得経路を持たない
 * 素の JSON 読み取りにする（設計書 05 §4）。</p>
 */
@Slf4j
@Component
public class StripeBillingPayloadParser {

    private final ObjectMapper objectMapper;

    public StripeBillingPayloadParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** payload の SHA-256（小文字 hex 64 桁）。raw payload は永続化せずこれだけを残す（AC-12）。 */
    public String sha256(String payload) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // JRE 必須アルゴリズムのため到達しない。到達したら環境異常なので隠さず落とす。
            throw new IllegalStateException("SHA-256 が利用できません", e);
        }
    }

    /** Event 封筒を読む。読めなければ {@link Optional#empty()}（呼び出し元が所有判定を諦める）。 */
    public Optional<EventEnvelope> parseEnvelope(String payload) {
        return root(payload).map(root -> new EventEnvelope(
                text(root, "id"),
                text(root, "type"),
                root.path("livemode").asBoolean(false),
                root.path("created").asLong(0L)));
    }

    /** {@code data.object} が invoice のときだけ {@link InvoiceView} を返す。 */
    public Optional<InvoiceView> parseInvoice(String payload) {
        return dataObject(payload, "invoice").map(this::toInvoice);
    }

    /**
     * Stripe API から取得した invoice オブジェクトの JSON（event 封筒ではない）を読む。
     *
     * <p>webhook の payload と<b>同じ写像</b>を使うために存在する。API 取得側で独自にマッピングすると、
     * 税込・税抜の導出や税率の basis points 換算が payload 側と静かにずれる。</p>
     *
     * @param invoiceObjectJson {@code {"id":"in_...","object":"invoice",...}}
     */
    public Optional<InvoiceView> parseInvoiceObject(String invoiceObjectJson) {
        return root(invoiceObjectJson)
                .filter(node -> "invoice".equals(text(node, "object")))
                .map(this::toInvoice);
    }

    /** 署名検証済みイベントの API リクエスト帰属。欠落時は自然イベントとして扱う。 */
    public String eventRequestIdempotencyKey(String payload) {
        JsonNode node = root(payload).orElse(null);
        if (node == null) {
            return "UNKNOWN_REQUEST";
        }
        JsonNode request = node.path("request");
        if (request.isMissingNode() || !request.isNull() && !request.isObject()) {
            return "UNKNOWN_REQUEST";
        }
        return text(request, "idempotency_key");
    }

    /** {@code data.object} が charge のときだけ {@link ChargeView} を返す。 */
    public Optional<ChargeView> parseCharge(String payload) {
        return dataObject(payload, "charge").map(node -> {
            List<RefundView> refunds = new ArrayList<>();
            for (JsonNode r : node.path("refunds").path("data")) {
                refunds.add(new RefundView(text(r, "id"), r.path("amount").asLong(0L),
                        text(r, "status"), text(r, "reason"), longOrNull(r, "created")));
            }
            // Connect 由来（connected account への送金指定・on_behalf_of・source_transfer）は
            // billing（プラットフォーム受取）の投影対象ではない（AC-33）。
            boolean connectOwned = !node.path("transfer_data").isMissingNode()
                    && !node.path("transfer_data").isNull()
                    || !node.path("on_behalf_of").isMissingNode() && !node.path("on_behalf_of").isNull()
                    || !node.path("source_transfer").isMissingNode() && !node.path("source_transfer").isNull();
            return new ChargeView(text(node, "id"), text(node, "invoice"),
                    node.path("amount").asLong(0L), node.path("amount_refunded").asLong(0L),
                    connectOwned, refunds);
        });
    }

    /** {@code data.object} が credit_note のときだけ {@link CreditNoteView} を返す。 */
    public Optional<CreditNoteView> parseCreditNote(String payload) {
        return dataObject(payload, "credit_note").map(node -> new CreditNoteView(
                text(node, "id"), text(node, "invoice"), node.path("amount").asLong(0L),
                text(node, "status"), text(node, "reason"), longOrNull(node, "created")));
    }

    /** {@code data.object} が dispute のときだけ {@link DisputeView} を返す。 */
    public Optional<DisputeView> parseDispute(String payload) {
        return dataObject(payload, "dispute").map(node -> {
            JsonNode charge = node.path("charge");
            // charge は ID 文字列のことも、expand されたオブジェクトのこともある。
            String chargeRef = charge.isObject() ? text(charge, "id") : text(node, "charge");
            String expandedInvoiceRef = charge.isObject() ? text(charge, "invoice") : null;
            return new DisputeView(
                    text(node, "id"), chargeRef, node.path("amount").asLong(0L),
                    text(node, "status"), text(node, "reason"), longOrNull(node, "created"),
                    expandedInvoiceRef);
        });
    }

    /**
     * {@code data.object} が subscription のときだけ {@link SubscriptionView} を返す（PR6b-1 第9隊 AC-79）。
     */
    public Optional<SubscriptionView> parseSubscription(String payload) {
        return dataObject(payload, "subscription").map(node -> {
            JsonNode items = node.path("items").path("data");
            String currentItemPriceRef = null;
            Long currentItemQuantity = null;
            if (items.isArray() && !items.isEmpty()) {
                currentItemPriceRef = text(items.get(0).path("price"), "id");
                if (items.size() == 1 && node.path("items").path("has_more").isBoolean()
                        && !node.path("items").path("has_more").booleanValue()) {
                    currentItemQuantity = longOrNull(items.get(0), "quantity");
                }
            }
            JsonNode pendingUpdate = node.path("pending_update");
            Long pendingUpdateExpiresAt = pendingUpdate.isObject() ? longOrNull(pendingUpdate, "expires_at") : null;
            JsonNode metadata = node.path("metadata");
            String billingOperationId = metadata.isObject() ? text(metadata, "billingOperationId") : null;
            return new SubscriptionView(
                    text(node, "id"),
                    text(node, "customer"),
                    billingOperationId,
                    longOrNull(node, "current_period_end"),
                    currentItemPriceRef,
                    pendingUpdateExpiresAt,
                    currentItemQuantity);
        });
    }

    /**
     * change 行へ保存した {@code pending_update_target_snapshot}（{@code {"items":[{"price":"..."}]}}）
     * から先頭 item の price ref を取り出す（PR6b-1 第9隊 AC-79・E2'）。読めなければ {@code null}
     * （呼び出し側は「照合不能」として APPLIED にしない）。
     */
    public String targetPriceRefFromSnapshot(String snapshotJson) {
        if (snapshotJson == null || snapshotJson.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(snapshotJson);
            JsonNode items = root.path("items");
            if (items.isArray() && !items.isEmpty()) {
                return text(items.get(0), "price");
            }
            return null;
        } catch (Exception e) {
            log.warn("F20.1 PR6b-1: pending_update_target_snapshot を JSON として解釈できませんでした", e);
            return null;
        }
    }

    // ───────────── 内部 ─────────────

    private InvoiceView toInvoice(JsonNode node) {
        List<InvoiceLineView> lines = new ArrayList<>();
        JsonNode linesNode = node.path("lines");
        for (JsonNode l : linesNode.path("data")) {
            lines.add(toLine(l));
        }
        // lines list が存在し、かつ has_more=false のときだけ「全明細を受け取った」と言える。
        // list そのものが無い payload は完全性を主張できないので不完全として扱う（fail-safe）。
        // Basil の line.taxes は税率 ID のみを返す。正規の再取得経路で税率・名称まで揃える。
        boolean lineListComplete = linesNode.isObject() && !linesNode.path("has_more").asBoolean(false);
        boolean linesComplete = lineListComplete && lines.stream().noneMatch(line -> line.taxAmount() != 0L
                        && (line.taxRateBasisPoints() == null || line.taxName() == null));
        Long legacyTax = longOrNull(node, "tax");
        long tax = legacyTax == null ? sumAmounts(taxArray(node, "total_tax_amounts", "total_taxes")) : legacyTax;
        Long subtotalExcludingTax = longOrNull(node, "subtotal_excluding_tax");
        long subtotal = tax != 0L && subtotalExcludingTax != null
                ? subtotalExcludingTax : node.path("subtotal").asLong(0L);
        JsonNode address = node.path("customer_address");
        String addressJson = address.isMissingNode() || address.isNull() ? null : address.toString();
        return new InvoiceView(
                text(node, "id"),
                text(node, "customer"),
                invoiceSubscriptionRef(node),
                text(node, "status"),
                text(node, "billing_reason"),
                text(node, "currency"),
                subtotal,
                sumAmounts(node.path("total_discount_amounts")),
                tax,
                node.path("total").asLong(0L),
                longOrNull(node, "period_start"),
                longOrNull(node, "period_end"),
                text(node, "customer_name"),
                text(node, "customer_email"),
                addressJson,
                lines,
                linesComplete,
                lineListComplete);
    }

    private String invoiceSubscriptionRef(JsonNode node) {
        JsonNode legacyRef = node.path("subscription");
        String legacy = legacyRef.isTextual() && !legacyRef.textValue().isBlank() ? legacyRef.textValue() : null;
        JsonNode parent = node.path("parent");
        if (parent.isMissingNode() || parent.isNull()) {
            return legacy;
        }
        JsonNode details = parent.path("subscription_details");
        String parentType = text(parent, "type");
        if (!details.isObject() || parentType != null && !"subscription_details".equals(parentType)) {
            return null;
        }
        String nested = reference(details.path("subscription"));
        if (nested != null && nested.isBlank()) nested = null;
        return legacy == null || legacy.equals(nested) ? nested : null;
    }

    private InvoiceLineView toLine(JsonNode l) {
        JsonNode taxAmounts = taxArray(l, "tax_amounts", "taxes");
        long taxAmount = sumAmounts(taxAmounts);
        boolean inclusive = taxAmounts.isArray() && !taxAmounts.isEmpty()
                && (taxAmounts.get(0).path("inclusive").asBoolean(false)
                    || "inclusive".equals(text(taxAmounts.get(0), "tax_behavior")));

        JsonNode taxRate = taxAmounts.isArray() && taxAmounts.size() == 1
                ? taxAmounts.get(0).path("tax_rate") : objectMapper.missingNode();
        if (taxRate.isMissingNode() && taxAmounts.isArray() && taxAmounts.size() == 1) {
            taxRate = taxAmounts.get(0).path("tax_rate_details").path("tax_rate");
        }

        Integer basisPoints = null;
        String taxName = null;
        JsonNode taxRates = l.path("tax_rates");
        if (taxRates.isArray() && !taxRates.isEmpty() || taxRate.isObject()) {
            JsonNode rate = taxRates.isArray() && !taxRates.isEmpty() ? taxRates.get(0) : taxRate;
            String percentage = text(rate, "percentage");
            if (percentage != null) {
                // percentage は「10.00」のような百分率。basis points は 100 倍（10% = 1000bp）。
                basisPoints = new BigDecimal(percentage).movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP)
                        .intValueExact();
            }
            taxName = text(rate, "display_name");
        }

        BigDecimal quantity = new BigDecimal(l.path("quantity").asLong(1L)).setScale(3, java.math.RoundingMode.UNNECESSARY);
        JsonNode parent = l.path("parent");
        String parentType = parent.path("type").asText();
        boolean proration = parent.isObject()
                ? parent.path(parentType).path("proration").asBoolean(false)
                : l.path("proration").asBoolean(false);
        String legacyPrice = text(l.path("price"), "id");
        String pricingPrice = text(l.path("pricing").path("price_details"), "price");
        String priceRef = legacyPrice == null ? pricingPrice : legacyPrice;
        return new InvoiceLineView(
                text(l, "id"),
                text(l, "description"),
                quantity,
                l.path("amount").asLong(0L),
                sumAmounts(l.path("discount_amounts")),
                taxAmount,
                inclusive,
                proration,
                basisPoints,
                taxName,
                priceRef,
                longOrNull(l.path("period"), "start"),
                longOrNull(l.path("period"), "end"),
                l.path("amount").isIntegralNumber() && l.path("amount").canConvertToLong()
                        && l.path("quantity").isIntegralNumber() && l.path("quantity").canConvertToLong(),
                "subscription_item_details".equals(parentType) || "subscription".equals(text(l, "type")),
                reference(taxRate),
                l.path("price").isObject() ? reference(l.path("price").path("product"))
                        : reference(l.path("pricing").path("price_details").path("product")));
    }

    /** API版が変わっても同じ税を二重加算せず、一方の集計だけを読む。 */
    private JsonNode taxArray(JsonNode node, String legacy, String current) {
        JsonNode value = node.path(legacy);
        return value.isArray() && !value.isEmpty() ? value : node.path(current);
    }

    private static String reference(JsonNode node) {
        return node.isObject() ? text(node, "id") : node.isTextual() ? node.asText() : null;
    }

    private long sumAmounts(JsonNode arrayNode) {
        if (!arrayNode.isArray()) {
            return 0L;
        }
        long sum = 0L;
        for (JsonNode n : arrayNode) {
            sum += n.path("amount").asLong(0L);
        }
        return sum;
    }

    private Optional<JsonNode> dataObject(String payload, String expectedObjectType) {
        return root(payload)
                .map(root -> root.path("data").path("object"))
                .filter(node -> node.isObject() && expectedObjectType.equals(text(node, "object")));
    }

    private Optional<JsonNode> root(String payload) {
        if (payload == null || payload.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = objectMapper.readTree(payload);
            return root != null && root.isObject() ? Optional.of(root) : Optional.empty();
        } catch (Exception e) {
            // 署名検証を通った payload が JSON として読めないのは異常。握り潰さず WARN を残し、
            // 呼び出し元には「所有判定不能」として伝える（＝確定させない）。
            log.warn("F20.1 PR5: webhook payload を JSON として解釈できませんでした", e);
            return Optional.empty();
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? null : v.asText();
    }

    private static Long longOrNull(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? null : v.asLong();
    }
}
