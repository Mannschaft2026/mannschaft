package com.mannschaft.app.billing.invoice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import com.stripe.exception.StripeException;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.TaxRate;
import com.stripe.net.RequestOptions;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * {@link StripeInvoiceRetriever} の Stripe API 実装。
 *
 * <p><b>全ページを辿る</b>: {@code Invoice#getLines()} の 1 ページ目だけを見ると、webhook の
 * 部分 payload と同じ欠けた状態になる。{@code autoPagingIterable()} で全明細を集め、
 * {@code lines.data} をそれで置き換え {@code has_more=false} を立てたうえで
 * {@link StripeBillingPayloadParser#parseInvoiceObject} に渡す。
 * <b>写像を webhook 側と共有する</b>のが要点で、ここで独自にマッピングすると税込・税抜の導出が
 * 静かにずれる。</p>
 *
 * <p>取得失敗は握り潰さず WARN を残し {@link Optional#empty()} を返す。呼び出し元は投影を見送り
 * （fail-closed）、Stripe の再送で再試行される。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StripeInvoiceRetrieverImpl implements StripeInvoiceRetriever {

    private final ObjectMapper objectMapper;
    private final StripeBillingPayloadParser parser;

    @Override
    public Optional<InvoiceView> retrieve(String invoiceRef) {
        if (invoiceRef == null || invoiceRef.isBlank()) {
            return Optional.empty();
        }
        try {
            Invoice invoice = Invoice.retrieve(invoiceRef);
            if (invoice == null || !invoiceRef.equals(invoice.getId())) {
                log.warn("F20.1 PR5: invoice を取得できませんでした（応答なし）: invoice={}", invoiceRef);
                return Optional.empty();
            }
            ObjectNode node = (ObjectNode) objectMapper.readTree(invoice.toJson());
            ArrayNode data = objectMapper.createArrayNode();
            Map<String, TaxRate> rates = new HashMap<>();
            if (invoice.getLines() != null) {
                for (InvoiceLineItem line : invoice.getLines().autoPagingIterable()) {
                    ObjectNode lineNode = (ObjectNode) objectMapper.readTree(line.toJson());
                    completeTaxRate(lineNode, rates);
                    data.add(lineNode);
                }
            }
            ObjectNode lines = objectMapper.createObjectNode();
            lines.put("object", "list");
            lines.put("has_more", false);
            lines.set("data", data);
            node.set("lines", lines);
            return parser.parseInvoiceObject(objectMapper.writeValueAsString(node));
        } catch (StripeException e) {
            log.warn("F20.1 PR5: invoice の取得に失敗したため投影を見送ります（再送で再試行）: invoice={}",
                    invoiceRef, e);
            return Optional.empty();
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException e) {
            log.warn("F20.1 PR5: 取得した invoice を解釈できないため投影を見送ります: invoice={}", invoiceRef, e);
            return Optional.empty();
        }
    }

    private void completeTaxRate(ObjectNode line, Map<String, TaxRate> rates) throws StripeException {
        var amounts = line.path("tax_amounts");
        if (!line.path("tax_rates").isEmpty() || !amounts.isArray() || amounts.size() != 1) {
            return;
        }
        var amount = amounts.get(0);
        var reference = amount.path("tax_rate");
        if (!amount.path("amount").isIntegralNumber() || amount.path("amount").asLong() == 0L
                || !amount.path("inclusive").isBoolean() || !reference.isTextual()
                || !reference.textValue().startsWith("txr_")) {
            return;
        }
        String rateId = reference.textValue();
        TaxRate rate = rates.get(rateId);
        if (rate == null) {
            var options = RequestOptions.builder().setConnectTimeout(5_000).setReadTimeout(5_000)
                    .setMaxNetworkRetries(0).build();
            rate = TaxRate.retrieve(rateId, options);
        }
        if (rate == null || !rateId.equals(rate.getId()) || rate.getPercentage() == null
                || rate.getDisplayName() == null || rate.getDisplayName().isBlank()
                || rate.getInclusive() == null || rate.getInclusive() != amount.path("inclusive").booleanValue()) {
            return;
        }
        rates.put(rateId, rate);
        line.putArray("tax_rates").addObject().put("percentage", rate.getPercentage())
                .put("display_name", rate.getDisplayName());
    }
}
