package com.mannschaft.app.billing.invoice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingPriceBandVersionRepository;
import com.mannschaft.app.billing.ContractKind;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.api.BillingCustomerEntity;
import com.mannschaft.app.billing.api.BillingCustomerJpaRepository;
import com.mannschaft.app.billing.api.BillingInvoiceEntity;
import com.mannschaft.app.billing.api.BillingInvoiceJpaRepository;
import com.mannschaft.app.billing.api.BillingInvoiceLineJpaRepository;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseEntity;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 実Basilイベントと同じ税の形状を、PII・実IDなしで検証する。 */
@ExtendWith(MockitoExtension.class)
class StripeBillingCampaignTaxTest {
    private static final String EVENT = """
        {"type":"invoice.paid","api_version":"2025-07-30.basil","data":{"object":{
          "object":"invoice","id":"in_fixture","customer":"cus_fixture","parent":null,
          "status":"paid","billing_reason":"manual","currency":"jpy",
          "subtotal":323,"total_discount_amounts":[{"amount":65}],"total":284,
          "total_taxes":[{"amount":26,"tax_behavior":"exclusive","type":"tax_rate_details",
            "tax_rate_details":{"tax_rate":"txr_fixture"}}],
          "lines":{"has_more":false,"data":[{"id":"il_fixture","description":"Fixture",
            "quantity":1,"amount":323,"discount_amounts":[{"amount":65}],
            "pricing":{"type":"price_details","price_details":{"price":"price_initial","product":"prod_fixture"}},
            "taxes":[{"amount":26,"tax_behavior":"exclusive","type":"tax_rate_details",
              "tax_rate_details":{"tax_rate":"txr_fixture"}}]}]}}}}
        """;
    @Spy private ObjectMapper objectMapper = new ObjectMapper();
    @Spy private StripeBillingPayloadParser parser = new StripeBillingPayloadParser(new ObjectMapper());
    @Mock private BillingCustomerJpaRepository billingCustomerRepository;
    @Mock private BillingContractRepository billingContractRepository;
    @Mock private BillingPriceBandVersionRepository bandRepository;
    @Mock private BillingInvoiceJpaRepository invoiceRepository;
    @Mock private BillingInvoiceLineJpaRepository invoiceLineRepository;
    @Mock private StripeSubscriptionMetadataVerifier subscriptionMetadataVerifier;
    @Mock private StripeInvoiceRetriever invoiceRetriever;
    @Mock private CampaignPurchaseRepository campaignPurchaseRepository;
    @InjectMocks private BillingInvoiceProjectionService service;

    @Test void Basilの集計税と明細税を読める() {
        var invoice = parser.parseInvoice(EVENT).orElseThrow();
        assertThat(invoice.tax()).isEqualTo(26);
        assertThat(invoice.lines().getFirst().taxAmount()).isEqualTo(26);
        assertThat(invoice.lines().getFirst().taxRateBasisPoints()).isNull();
    }

    @Test void legacy集計と明細も同じ税額を読む() {
        String legacy = EVENT.replace("total_taxes", "total_tax_amounts").replace("\"taxes\"", "\"tax_amounts\"");
        assertThat(parser.parseInvoice(legacy).orElseThrow().tax()).isEqualTo(26);
        assertThat(parser.parseInvoice(legacy).orElseThrow().lines().getFirst().taxAmount()).isEqualTo(26);
    }

    @Test void legacy単一税と新集計の併記で二重計上しない() {
        assertThat(parser.parseInvoice(EVENT.replace("\"subtotal\":323", "\"tax\":26,\"subtotal\":323"))
                .orElseThrow().tax()).isEqualTo(26);
    }

    @Test void 真のゼロ円は税率補完なしでも従来どおり検証できる() {
        String zero = EVENT.replace("\"amount\":65", "\"amount\":323")
                .replace("\"amount\":26", "\"amount\":0").replace("\"total\":284", "\"total\":0");
        var invoice = parser.parseInvoice(zero).orElseThrow();
        assertThat(invoice.tax()).isZero();
        service.validate(invoice);
        verifyNoInteractions(campaignPurchaseRepository);
    }

    @Test void 対象外の未展開税率は従来の税ガードで拒否する() {
        assertThatThrownBy(() -> service.validate(parser.parseInvoice(EVENT).orElseThrow()))
                .isInstanceOf(BillingInvoiceProjectionRejectedException.class);
    }

    @Test void Basilの親subscription参照を正規化する() {
        String subscription = EVENT.replace("\"parent\":null",
                "\"parent\":{\"type\":\"subscription_details\",\"subscription_details\":{\"subscription\":\"sub_fixture\"}}");
        assertThat(parser.parseInvoice(subscription).orElseThrow().subscriptionRef()).isEqualTo("sub_fixture");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ok", "rate", "product", "state", "currency", "amount", "owner",
            "inclusive-ok", "inclusive-rate", "inclusive-product", "inclusive-state", "inclusive-currency",
            "inclusive-amount", "inclusive-owner", "inclusive-foreign-currency", "inclusive-negative",
            "inclusive-incomplete", "inclusive-ordinary", "inclusive-multiple", "inclusive-line", "inclusive-net"})
    void 確定購入の税参照と所有者と金額が一致した場合だけ税を補完する(String mismatch) throws Exception {
        boolean inclusive = mismatch.startsWith("inclusive-");
        if (inclusive) mismatch = mismatch.substring("inclusive-".length());
        UUID customerId = UUID.randomUUID(), contractId = UUID.randomUUID();
        var customer = BillingCustomerEntity.builder().scopeKind(EntitlementScopeKind.USER).scopeId(7L)
                .pspCustomerRef("cus_fixture").status("ACTIVE").build();
        customer.setId(customerId);
        var contract = BillingContractEntity.builder().scopeKind(EntitlementScopeKind.USER).scopeId(7L)
                .contractKind(ContractKind.PLAN).planKey("FULL").billingCustomerId(customerId)
                .pspCustomerRef("owner".equals(mismatch) ? "cus_other" : "cus_fixture").build();
        contract.setId(contractId);
        String snapshot = """
            {"customer":"cus_fixture","taxName":"Consumption tax","taxBps":1000,
             "terms":{"product":"prod_fixture","price":"price_monthly","taxRate":"txr_fixture","inclusive":false},
             "first":{"base":323,"discount":65,"tax":26,"net":258,"total":284,"currency":"jpy"}}
            """;
        String event = EVENT;
        if (inclusive) {
            snapshot = snapshot.replace("323", "488").replace("65", "98").replace("26", "35")
                    .replace("284", "390").replace("258", "355").replace("\"inclusive\":false", "\"inclusive\":true");
            event = event.replace("323", "488").replace("65", "98").replace("26", "35")
                    .replace("284", "390").replace("exclusive", "inclusive");
        }
        if ("foreign-currency".equals(mismatch)) event = event.replace("jpy", "usd");
        if ("negative".equals(mismatch)) event = event.replace("\"amount\":488", "\"amount\":-1");
        if ("incomplete".equals(mismatch)) event = event.replace("\"has_more\":false", "\"has_more\":true");
        if ("line".equals(mismatch)) event = event.replace("\"amount\":488", "\"amount\":489");
        if ("net".equals(mismatch)) snapshot = snapshot.replace("\"net\":355", "\"net\":356");
        if ("multiple".equals(mismatch)) {
            var root = objectMapper.readTree(event);
            var lines = (com.fasterxml.jackson.databind.node.ArrayNode) root.path("data").path("object").path("lines").path("data");
            lines.add(lines.get(0).deepCopy());
            event = objectMapper.writeValueAsString(root);
        }
        if ("rate".equals(mismatch)) snapshot = snapshot.replace("txr_fixture", "txr_other");
        if ("product".equals(mismatch)) snapshot = snapshot.replace("prod_fixture", "prod_other");
        var purchase = CampaignPurchaseEntity.builder().contractId(contractId).scopeKind("USER").scopeId(7L)
                .productKind("PLAN").productKey("FULL").stripeInvoiceId("in_fixture")
                .status("state".equals(mismatch) ? "CONFIRMED" : "APPLIED")
                .currency("currency".equals(mismatch) ? "usd" : "jpy")
                .expectedAmount((inclusive ? 390 : 284) + ("amount".equals(mismatch) ? 1 : 0)).quoteSnapshot(snapshot).build();
        lenient().when(campaignPurchaseRepository.findByStripeInvoiceId("in_fixture"))
                .thenReturn("ordinary".equals(mismatch) ? Optional.empty() : Optional.of(purchase));
        lenient().when(billingCustomerRepository.findByPspCustomerRefAndDeletedAtIsNull("cus_fixture"))
                .thenReturn(Optional.of(customer));
        lenient().when(billingContractRepository.findByIdAndDeletedAtIsNull(contractId)).thenReturn(Optional.of(contract));
        var owner = new BillingInvoiceOwner(customerId, contractId, EntitlementScopeKind.USER, 7L, null);
        var invoice = parser.parseInvoice(event).orElseThrow();
        if ("ok".equals(mismatch)) {
            when(invoiceRepository.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
            service.project(invoice, owner, "invoice.paid", 1L);
            var captor = ArgumentCaptor.forClass(BillingInvoiceEntity.class);
            verify(invoiceRepository).saveAndFlush(captor.capture());
            assertThat(captor.getValue().getSubtotalAmount()).isEqualTo(inclusive ? 488 : 323);
            assertThat(captor.getValue().getDiscountAmount()).isEqualTo(inclusive ? 98 : 65);
            assertThat(captor.getValue().getTaxAmount()).isEqualTo(inclusive ? 35 : 26);
            assertThat(captor.getValue().getTotalAmount()).isEqualTo(inclusive ? 390 : 284);
            verify(invoiceLineRepository).saveAllAndFlush(argThat(rows -> {
                var saved = rows.iterator().next();
                return saved.getTaxAmount() == (inclusive ? 35 : 26) && saved.getTaxRateBasisPoints() == 1000
                        && saved.getAmountIncludingTax() == (inclusive ? 390 : 284)
                        && saved.getAmountExcludingTax() == (inclusive ? 355 : 323)
                        && "Consumption tax".equals(saved.getTaxNameSnapshot())
                        && "price_initial".equals(saved.getStripePriceRef());
            }));
            verifyNoInteractions(invoiceRetriever);
        } else {
            assertThatThrownBy(() -> service.project(invoice, owner, "invoice.paid", 1L))
                    .isInstanceOf(BillingInvoiceProjectionRejectedException.class);
            verify(invoiceRepository, never()).saveAndFlush(any());
        }
    }
}
