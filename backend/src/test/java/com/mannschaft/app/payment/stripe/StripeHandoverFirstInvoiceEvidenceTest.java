package com.mannschaft.app.payment.stripe;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.common.BusinessException;
import com.stripe.model.Charge;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceCollection;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Subscription;
import com.stripe.model.StripeObject;
import com.stripe.net.StripeResponseGetter;
import com.stripe.param.InvoiceListParams;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class StripeHandoverFirstInvoiceEvidenceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long OLD_END = 1797906700L;
    private static final long FIRST_AT = 1797906732L;
    private static final long NEXT_AT = 1799116330L;
    private static final StripeHandoverFirstInvoiceEvidence.Terms TERMS = new StripeHandoverFirstInvoiceEvidence.Terms(
            "sub_next", "sub_old", "cus_next", "pm_approved", "approval", "handover", "contract",
            "prod_plan", "price_monthly", 1277L, 3300L, OLD_END, NEXT_AT, Map.of("txr_vat", 116L));
    private static final String OLD_SUBSCRIPTION = """
            {"id":"sub_old","status":"canceled","ended_at":%d,"current_period_end":%d}
            """.formatted(OLD_END, OLD_END);
    private static final String RECURRING_PRICE = """
            {"id":"price_monthly","product":"prod_plan","type":"recurring","unit_amount":3300,"currency":"jpy",
             "tax_behavior":"inclusive","recurring":{"interval":"month","interval_count":1}}
            """;
    private static final String SUBSCRIPTION = """
            {"id":"sub_next","customer":"cus_next","default_payment_method":"pm_approved",
             "collection_method":"charge_automatically","status":"trialing",
             "default_tax_rates":[{"id":"txr_vat","inclusive":true}],
             "trial_start":%d,"current_period_start":%d,"trial_end":%d,"current_period_end":%d,"billing_cycle_anchor":%d,
             "metadata":{"billingHandoverCardAttemptId":"approval","handoverRequestId":"handover",
                         "billingContractId":"contract"},
             "items":{"data":[{"quantity":1,"price":%s}],"has_more":false}}
            """.formatted(FIRST_AT, FIRST_AT, NEXT_AT, NEXT_AT, NEXT_AT, RECURRING_PRICE);
    private static final String INVOICE = """
            {"id":"in_first","number":"TEST-0001","invoice_pdf":"https://example.com/sandbox-invoice.pdf",
             "subscription":"sub_next","customer":"cus_next","payment_intent":"pi_first","charge":"ch_first",
             "billing_reason":"subscription_create","collection_method":"charge_automatically",
             "status":"paid","paid_out_of_band":false,"currency":"jpy",
             "starting_balance":0,"ending_balance":0,"pre_payment_credit_notes_amount":0,
             "post_payment_credit_notes_amount":0,"amount_remaining":0,"amount_due":1277,"amount_paid":1277,
             "total":1277,"subtotal":1277,"total_excluding_tax":1161,
             "status_transitions":{"finalized_at":%d,"paid_at":%d},
             "total_tax_amounts":[{"tax_rate":"txr_vat","amount":116,"inclusive":true}],
             "lines":{"has_more":false,"data":[
                {"type":"invoiceitem","amount":1277,"subscription":"sub_next","currency":"jpy",
                 "proration":false,"quantity":1,"period":{"start":%d,"end":%d},
                 "price":{"id":"price_first","type":"one_time","product":"prod_plan","unit_amount":1277,
                          "tax_behavior":"inclusive","currency":"jpy"},
                 "tax_amounts":[{"tax_rate":"txr_vat","amount":116,"inclusive":true}]},
                {"type":"subscription","amount":0,"subscription":"sub_next","currency":"jpy",
                 "proration":false,"quantity":1,"period":{"start":%d,"end":%d},"price":%s,
                 "tax_amounts":[{"tax_rate":"txr_vat","amount":0,"inclusive":true}]}
             ]}}
            """.formatted(FIRST_AT, FIRST_AT, FIRST_AT, NEXT_AT, FIRST_AT, NEXT_AT, RECURRING_PRICE);
    private static final String INTENT = """
            {"id":"pi_first","invoice":"in_first","customer":"cus_next","payment_method":"pm_approved",
             "latest_charge":"ch_first","currency":"jpy","status":"succeeded","amount":1277,"amount_received":1277}
            """;
    private static final String CHARGE = """
            {"object":"charge","id":"ch_first","invoice":"in_first","payment_intent":"pi_first","customer":"cus_next",
             "payment_method":"pm_approved","status":"succeeded","currency":"jpy","paid":true,"captured":true,
             "amount":1277,"amount_captured":1277,"amount_refunded":0,"refunded":false,"disputed":false,
             "payment_method_details":{"type":"card"}}
            """;

    @Test
    void 確定済み請求書とカード代金が承認に一致すれば発行証拠を返す() {
        var actual = StripeHandoverFirstInvoiceEvidence.requirePaidInvoice(TERMS,
                decode(SUBSCRIPTION, Subscription.class), decode(INVOICE, Invoice.class),
                decode(INTENT, PaymentIntent.class), decode(CHARGE, Charge.class));
        assertThat(actual).isEqualTo(new StripeHandoverFirstInvoiceEvidence.VerifiedInvoice(
                "in_first", "pi_first", FIRST_AT));
    }

    @Test
    void 翌月のStripe更新後も当初の課金実物から初回の証拠を回収する() {
        var subscription = decode(SUBSCRIPTION, Subscription.class);
        subscription.setStatus("active");
        subscription.setCurrentPeriodStart(NEXT_AT);
        subscription.setCurrentPeriodEnd(NEXT_AT + (31 * 86400));

        var actual = StripeHandoverFirstInvoiceEvidence.requirePaidInvoice(TERMS, subscription,
                decode(INVOICE, Invoice.class), decode(INTENT, PaymentIntent.class), decode(CHARGE, Charge.class));
        assertThat(actual).isEqualTo(new StripeHandoverFirstInvoiceEvidence.VerifiedInvoice(
                "in_first", "pi_first", FIRST_AT));
    }

    @Test
    void 確認済みの外税率では税抜明細と税込決済を別々に照合する() {
        var terms = new StripeHandoverFirstInvoiceEvidence.Terms(
                "sub_next", "sub_old", "cus_next", "pm_approved", "approval", "handover", "contract",
                "prod_plan", "price_monthly", 1100L, 1100L, OLD_END, NEXT_AT, Map.of("txr_vat", 100L), false);
        var subscription = object(SUBSCRIPTION);
        change(subscription, "items.data.0.price.unit_amount", "1000");
        change(subscription, "items.data.0.price.tax_behavior", "\"exclusive\"");
        change(subscription, "default_tax_rates.0.inclusive", "false");

        var invoice = object(INVOICE);
        for (String field : List.of("amount_due", "amount_paid", "total")) {
            change(invoice, field, "1100");
        }
        for (String field : List.of("subtotal", "total_excluding_tax", "lines.data.0.amount",
                "lines.data.0.price.unit_amount", "lines.data.1.price.unit_amount")) {
            change(invoice, field, "1000");
        }
        for (String field : List.of("total_tax_amounts.0.inclusive", "lines.data.0.tax_amounts.0.inclusive",
                "lines.data.1.tax_amounts.0.inclusive")) {
            change(invoice, field, "false");
        }
        change(invoice, "total_tax_amounts.0.amount", "100");
        change(invoice, "lines.data.0.tax_amounts.0.amount", "100");
        change(invoice, "lines.data.0.price.tax_behavior", "\"exclusive\"");
        change(invoice, "lines.data.1.price.tax_behavior", "\"exclusive\"");
        var intent = decode(INTENT, PaymentIntent.class);
        intent.setAmount(1100L);
        intent.setAmountReceived(1100L);
        var charge = decode(CHARGE, Charge.class);
        charge.setAmount(1100L);
        charge.setAmountCaptured(1100L);

        var actual = StripeHandoverFirstInvoiceEvidence.requirePaidInvoice(terms,
                decode(subscription.toString(), Subscription.class), decode(invoice.toString(), Invoice.class), intent, charge);
        assertThat(actual).isEqualTo(new StripeHandoverFirstInvoiceEvidence.VerifiedInvoice(
                "in_first", "pi_first", FIRST_AT));
    }

    @Test
    void ACTIVE方式は旧期末から翌月までの有償明細1件を初回の証拠とする() {
        var terms = new StripeHandoverFirstInvoiceEvidence.Terms(
                "sub_next", "sub_old", "cus_next", "pm_approved", "approval", "handover", "contract",
                "prod_plan", "price_monthly", 3300L, 3300L, OLD_END, NEXT_AT, Map.of("txr_vat", 300L));
        var subscription = object(SUBSCRIPTION);
        change(subscription, "status", "\"active\"");
        change(subscription, "metadata.billingHandoverFirstInvoiceMode", "\"backdated-month\"");
        change(subscription, "start_date", Long.toString(OLD_END));
        subscription.remove(List.of("trial_start", "trial_end"));

        var invoice = object(INVOICE);
        for (String field : List.of("amount_due", "amount_paid", "subtotal", "total")) {
            change(invoice, field, "3300");
        }
        change(invoice, "total_excluding_tax", "3000");
        change(invoice, "total_tax_amounts.0.amount", "300");
        change(invoice, "lines.data.0", invoice.path("lines").path("data").get(1).toString());
        ((ArrayNode) invoice.path("lines").path("data")).remove(1);
        change(invoice, "lines.data.0.type", "\"invoiceitem\"");
        change(invoice, "lines.data.0.proration", "true");
        change(invoice, "lines.data.0.amount", "3300");
        change(invoice, "lines.data.0.period.start", Long.toString(OLD_END));
        change(invoice, "lines.data.0.tax_amounts.0.amount", "300");
        var intent = decode(INTENT, PaymentIntent.class);
        intent.setAmount(3300L);
        intent.setAmountReceived(3300L);
        var charge = decode(CHARGE, Charge.class);
        charge.setAmount(3300L);
        charge.setAmountCaptured(3300L);

        var current = decode(subscription.toString(), Subscription.class);
        var expected = new StripeHandoverFirstInvoiceEvidence.VerifiedInvoice("in_first", "pi_first", FIRST_AT);
        assertThat(StripeHandoverFirstInvoiceEvidence.requirePaidInvoice(terms, current,
                decode(invoice.toString(), Invoice.class), intent, charge)).isEqualTo(expected);
        current.setCurrentPeriodStart(NEXT_AT);
        current.setCurrentPeriodEnd(NEXT_AT + (31 * 86400));
        assertThat(StripeHandoverFirstInvoiceEvidence.requirePaidInvoice(terms, current,
                decode(invoice.toString(), Invoice.class), intent, charge)).isEqualTo(expected);
        change(invoice, "lines.data.0.period.start", Long.toString(FIRST_AT));
        assertThatThrownBy(() -> StripeHandoverFirstInvoiceEvidence.requirePaidInvoice(terms, current,
                decode(invoice.toString(), Invoice.class), intent, charge)).isInstanceOf(BusinessException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "subscription|customer|\"cus_other\"",
        "subscription|default_payment_method|\"pm_changed\"",
        "subscription|metadata.billingHandoverCardAttemptId|\"different_approval\"",
        "subscription|trial_start|1797906699",
        "subscription|billing_cycle_anchor|1799116331",
        "subscription|items.data.0.price.id|\"price_other\"",
        "subscription|items.data.0.price.unit_amount|3500",
        "invoice|billing_reason|\"subscription_cycle\"",
        "invoice|status|\"open\"",
        "invoice|invoice_pdf|null",
        "invoice|starting_balance|250",
        "invoice|ending_balance|-250",
        "invoice|amount_due|1527",
        "invoice|amount_paid|1027",
        "invoice|paid_out_of_band|true",
        "invoice|payment_intent|null",
        "invoice|default_payment_method|\"pm_changed\"",
        "invoice|total_tax_amounts.0.amount|117",
        "invoice|lines.data.0.tax_amounts.0.inclusive|false",
        "invoice|lines.data.0.period.end|1799116329",
        "invoice|lines.data.0.price.product|\"prod_other\"",
        "invoice|lines.data.0.price.tax_behavior|\"exclusive\"",
        "invoice|lines.has_more|true",
        "intent|amount_received|1027",
        "intent|payment_method|\"pm_changed\"",
        "intent|invoice|\"in_other\"",
        "intent|status|\"requires_action\"",
        "charge|amount_captured|1027",
        "charge|amount_refunded|1",
        "charge|payment_method|\"pm_changed\"",
        "charge|payment_method_details.type|\"customer_balance\"",
        "charge|disputed|true"
    })
    void Stripeの実物に不一致があれば決済済みの証拠にしない(String altered) {
        String[] change = altered.split("\\|", 3);
        var subscription = object(SUBSCRIPTION);
        var invoice = object(INVOICE);
        var intent = object(INTENT);
        var charge = object(CHARGE);
        var document = Map.of("subscription", subscription, "invoice", invoice, "intent", intent, "charge", charge)
                .get(change[0]);
        change(document, change[1], change[2]);

        assertThatThrownBy(() -> StripeHandoverFirstInvoiceEvidence.requirePaidInvoice(TERMS,
                decode(subscription.toString(), Subscription.class), decode(invoice.toString(), Invoice.class),
                decode(intent.toString(), PaymentIntent.class), decode(charge.toString(), Charge.class)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void 継続の請求を無視し初回請求をStripeから読み直す() throws Exception {
        var old = decode(OLD_SUBSCRIPTION, Subscription.class);
        var subscription = decode(SUBSCRIPTION, Subscription.class);
        var invoice = decode(INVOICE, Invoice.class);
        var intent = decode(INTENT, PaymentIntent.class);
        var charge = decode(CHARGE, Charge.class);
        var listEntry = new Invoice();
        listEntry.setId(invoice.getId());
        listEntry.setBillingReason("subscription_create");
        var later = new Invoice();
        later.setBillingReason("subscription_cycle");
        var invoices = mock(InvoiceCollection.class);
        when(invoices.autoPagingIterable()).thenReturn(List.of(later, listEntry));

        try (var subscriptions = mockStatic(Subscription.class);
             var stripeInvoices = mockStatic(Invoice.class);
             var intents = mockStatic(PaymentIntent.class);
             var charges = mockStatic(Charge.class)) {
            subscriptions.when(() -> Subscription.retrieve("sub_old")).thenReturn(old);
            subscriptions.when(() -> Subscription.retrieve("sub_next")).thenReturn(subscription);
            stripeInvoices.when(() -> Invoice.list(any(InvoiceListParams.class))).thenReturn(invoices);
            stripeInvoices.when(() -> Invoice.retrieve("in_first")).thenReturn(invoice);
            intents.when(() -> PaymentIntent.retrieve("pi_first")).thenReturn(intent);
            charges.when(() -> Charge.retrieve("ch_first")).thenReturn(charge);

            assertThat(StripeHandoverFirstInvoiceEvidence.read(TERMS))
                    .contains(new StripeHandoverFirstInvoiceEvidence.VerifiedInvoice("in_first", "pi_first", FIRST_AT));
            var listParams = ArgumentCaptor.forClass(InvoiceListParams.class);
            stripeInvoices.verify(() -> Invoice.list(listParams.capture()));
            assertThat(listParams.getValue().getSubscription()).isEqualTo("sub_next");
            stripeInvoices.verify(() -> Invoice.retrieve("in_first"));
        }
    }

    @Test
    void 初回請求が未発行なら空を返し複数記録されていれば照合に失敗する() throws Exception {
        var old = decode(OLD_SUBSCRIPTION, Subscription.class);
        var subscription = decode(SUBSCRIPTION, Subscription.class);
        var first = new Invoice();
        first.setBillingReason("subscription_create");
        first.setId("in_first");
        var duplicate = new Invoice();
        duplicate.setBillingReason("subscription_create");
        duplicate.setId("in_duplicate");
        var invoices = mock(InvoiceCollection.class);
        when(invoices.autoPagingIterable()).thenReturn(List.of()).thenReturn(List.of(first, duplicate));

        try (var subscriptions = mockStatic(Subscription.class); var stripeInvoices = mockStatic(Invoice.class)) {
            subscriptions.when(() -> Subscription.retrieve("sub_old")).thenReturn(old);
            subscriptions.when(() -> Subscription.retrieve("sub_next")).thenReturn(subscription);
            stripeInvoices.when(() -> Invoice.list(any(InvoiceListParams.class))).thenReturn(invoices);

            assertThat(StripeHandoverFirstInvoiceEvidence.read(TERMS)).isEmpty();
            assertThatThrownBy(() -> StripeHandoverFirstInvoiceEvidence.read(TERMS))
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void Stripe上で旧契約が終了していなければ後継の請求照会を行わない() throws Exception {
        var old = decode(OLD_SUBSCRIPTION, Subscription.class);
        old.setStatus("active");
        try (var subscriptions = mockStatic(Subscription.class); var stripeInvoices = mockStatic(Invoice.class)) {
            subscriptions.when(() -> Subscription.retrieve("sub_old")).thenReturn(old);

            assertThatThrownBy(() -> StripeHandoverFirstInvoiceEvidence.read(TERMS))
                    .isInstanceOf(BusinessException.class);
            stripeInvoices.verifyNoInteractions();
        }
    }

    private static <T> T decode(String json, Class<T> type) {
        try {
            // SDK の別オーバーロードが使う Gson は実行時依存のため、公開の文字列版だけを呼び出す。
            var decoder = StripeObject.class.getMethod("deserializeStripeObject",
                    String.class, Class.class, StripeResponseGetter.class);
            return type.cast(decoder.invoke(null, json, type, null));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Stripe の応答 fixture を読み込めません", e);
        }
    }

    private static ObjectNode object(String json) {
        return (ObjectNode) parse(json);
    }

    private static JsonNode parse(String json) {
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new AssertionError("Stripe の応答 fixture が不正です", e);
        }
    }

    private static void change(ObjectNode root, String path, String value) {
        String[] keys = path.split("\\.");
        JsonNode parent = root;
        for (int index = 0; index < keys.length - 1; index++) {
            String key = keys[index];
            parent = parent.isArray() ? parent.get(Integer.parseInt(key)) : parent.get(key);
        }
        String key = keys[keys.length - 1];
        if (parent instanceof ArrayNode array) {
            array.set(Integer.parseInt(key), parse(value));
        } else {
            ((ObjectNode) parent).set(key, parse(value));
        }
    }
}
