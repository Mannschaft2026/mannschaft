package com.mannschaft.app.billing.invoice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingPriceBandVersionEntity;
import com.mannschaft.app.billing.BillingPriceBandVersionRepository;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.BillingProductKind;
import com.mannschaft.app.billing.BillingTaxBehavior;
import com.mannschaft.app.billing.ContractKind;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.api.BillingCustomerEntity;
import com.mannschaft.app.billing.api.BillingCustomerJpaRepository;
import com.mannschaft.app.billing.api.BillingInvoiceJpaRepository;
import com.mannschaft.app.billing.api.BillingInvoiceEntity;
import com.mannschaft.app.billing.api.BillingInvoiceLineEntity;
import com.mannschaft.app.billing.api.BillingInvoiceLineJpaRepository;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseEntity;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseRepository;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceLineView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.EventEnvelope;
import com.mannschaft.app.payment.WebhookIdempotencyService;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * F20.1 PR5: 投影サービスの契約テスト。
 *
 * <p>実 DB を使う IT では測れない 2 点をここで固定する。</p>
 * <ul>
 *   <li><b>AC-8</b>: {@code psp_subscription_ref} の DB 逆引きが外れたとき、Stripe Subscription の
 *       metadata を厳密照合してから紐付けること。実 Stripe API が要るためオフライン IT では書けない。</li>
 *   <li><b>AC-34</b>: 非 JPY を<b>永続化を試みる前に</b>弾くこと。DB の {@code CHECK (currency='JPY')} に
 *       任せると「投影されていない」という結果だけは同じでも、fail-closed を測ったことにならない。
 *       repository に一切触れないことを検証する。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("F20.1 PR5: BillingInvoiceProjectionService")
class BillingInvoiceProjectionServiceTest {

    private static final String CUSTOMER_REF = "cus_unit";
    private static final String SUBSCRIPTION_REF = "sub_unit";
    private static final long SCOPE_ID = 4_242L;

    @Mock
    private StripeBillingPayloadParser parser;
    @Mock
    private BillingCustomerJpaRepository billingCustomerRepository;
    @Mock
    private BillingContractRepository billingContractRepository;
    @Mock
    private BillingInvoiceJpaRepository invoiceRepository;
    @Mock
    private BillingInvoiceLineJpaRepository invoiceLineRepository;
    @Mock
    private StripeSubscriptionMetadataVerifier subscriptionMetadataVerifier;
    @Mock
    private StripeInvoiceRetriever invoiceRetriever;
    @Mock
    private BillingPriceBandVersionRepository bandRepository;
    @Mock
    private CampaignPurchaseRepository campaignPurchaseRepository;
    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks
    private BillingInvoiceProjectionService service;

    private BillingCustomerEntity customer(UUID id) {
        BillingCustomerEntity c = BillingCustomerEntity.builder()
                .scopeKind(EntitlementScopeKind.USER)
                .scopeId(SCOPE_ID)
                .pspCustomerRef(CUSTOMER_REF)
                .status("ACTIVE")
                .build();
        c.setId(id);
        return c;
    }

    private BillingContractEntity contract(UUID id, long scopeId) {
        BillingContractEntity ct = BillingContractEntity.builder()
                .scopeKind(EntitlementScopeKind.USER)
                .scopeId(scopeId)
                .contractKind(ContractKind.PLAN)
                .planKey("BASIC")
                .status(ContractStatus.ACTIVE)
                .version(0L)
                .contractedAt(LocalDateTime.of(2026, 1, 1, 0, 0))
                .createdAt(LocalDateTime.of(2026, 1, 1, 0, 0))
                .updatedAt(LocalDateTime.of(2026, 1, 1, 0, 0))
                .build();
        ct.setId(id);
        return ct;
    }

    private InvoiceView invoice(String currency, long subtotal, long discount, long tax, long total,
                                List<InvoiceLineView> lines) {
        return new InvoiceView("in_unit", CUSTOMER_REF, SUBSCRIPTION_REF, "open", "subscription_cycle",
                currency, subtotal, discount, tax, total, 1_767_225_600L, 1_769_904_000L,
                "請求先 太郎", "taro@example.com", "{\"country\":\"JP\"}", lines, true);
    }

    private InvoiceLineView line(long amount, long discount, long tax, Integer basisPoints, String taxName) {
        return new InvoiceLineView("il_unit", "BASIC プラン", new BigDecimal("1.000"),
                amount, discount, tax, false, false, basisPoints, taxName, null,
                1_767_225_600L, 1_769_904_000L);
    }

    @Test
    @DisplayName("価格改定後の遅着請求は契約保存のRETIRED価格帯に結び付き、再投影しても重複しない")
    void 遅着した旧価格請求は保存済み価格帯へ投影する() {
        UUID contractId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID oldBandId = UUID.randomUUID();
        UUID newBandId = UUID.randomUUID();
        Instant boundary = Instant.parse("2026-02-01T00:00:00Z");
        BillingPriceBandVersionEntity oldBand = BillingPriceBandVersionEntity.builder()
                .productKind(BillingProductKind.PLAN).productKey("BASIC").scopeKind(EntitlementScopeKind.USER)
                .stripePriceRef("price_old").status(BillingPriceVersionStatus.RETIRED)
                .currency("JPY").taxBehavior(BillingTaxBehavior.EXCLUSIVE)
                .inputAmount(1_000L).amountExcludingTax(1_000L).taxAmount(100L)
                .amountIncludingTax(1_100L).taxRateBasisPoints(1000).taxNameSnapshot("消費税")
                .effectiveFrom(Instant.parse("2026-01-01T00:00:00Z")).effectiveUntil(boundary).build();
        oldBand.setId(oldBandId);
        BillingPriceBandVersionEntity newBand = oldBand.toBuilder()
                .stripePriceRef("price_new").status(BillingPriceVersionStatus.ACTIVE)
                .inputAmount(2_000L).amountExcludingTax(2_000L).taxAmount(200L)
                .amountIncludingTax(2_200L).effectiveFrom(boundary).effectiveUntil(null).build();
        newBand.setId(newBandId);
        BillingContractEntity savedContract = contract(contractId, SCOPE_ID);
        savedContract.setPriceBandVersionId(oldBandId);
        savedContract.setPriceJpySnapshot(1_100);
        savedContract.setPspSubscriptionRef(SUBSCRIPTION_REF);

        // 現在の販売価格はBだが、請求対象の契約とStripe明細は旧Aを保存している。
        lenient().when(billingContractRepository.findByIdAndDeletedAtIsNull(contractId))
                .thenReturn(Optional.of(savedContract));
        lenient().when(bandRepository.findByIdAndDeletedAtIsNull(oldBandId)).thenReturn(Optional.of(oldBand));
        lenient().when(bandRepository.findByIdAndDeletedAtIsNull(newBandId)).thenReturn(Optional.of(newBand));
        lenient().when(bandRepository.findEffectiveCandidates(any(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(List.of(newBand));
        List<BillingInvoiceEntity> invoices = new ArrayList<>();
        List<BillingInvoiceLineEntity> lines = new ArrayList<>();
        when(invoiceRepository.findByPspInvoiceRef("in_late_old"))
                .thenAnswer(invocation -> invoices.stream().findFirst());
        when(invoiceRepository.saveAndFlush(any(BillingInvoiceEntity.class))).thenAnswer(invocation -> {
            BillingInvoiceEntity saved = invocation.getArgument(0);
            if (saved.getId() == null) saved.setId(UUID.randomUUID());
            if (invoices.isEmpty()) invoices.add(saved);
            return saved;
        });
        when(invoiceLineRepository.findByInvoiceId(any(UUID.class)))
                .thenAnswer(invocation -> new ArrayList<>(lines));
        when(invoiceLineRepository.saveAllAndFlush(any())).thenAnswer(invocation -> {
            List<BillingInvoiceLineEntity> saved = invocation.getArgument(0);
            lines.clear();
            lines.addAll(saved);
            return saved;
        });
        InvoiceLineView oldLine = new InvoiceLineView("il_late_old", "BASIC プラン", BigDecimal.ONE,
                1_000L, 0L, 100L, false, false, 1000, "消費税", "price_old",
                1_767_225_600L, 1_769_904_000L);
        InvoiceView paid = new InvoiceView("in_late_old", CUSTOMER_REF, SUBSCRIPTION_REF, "paid",
                "subscription_cycle", "jpy", 1_000L, 0L, 100L, 1_100L,
                1_767_225_600L, 1_769_904_000L, "請求先 太郎", "taro@example.com", "{}",
                List.of(oldLine), true);
        BillingInvoiceOwner owner = new BillingInvoiceOwner(customerId, contractId,
                EntitlementScopeKind.USER, SCOPE_ID, null);

        service.project(paid, owner, "invoice.paid", boundary.plusSeconds(10).getEpochSecond());
        service.project(paid, owner, "invoice.paid", boundary.plusSeconds(11).getEpochSecond());

        assertThat(invoices).hasSize(1);
        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst().getStripePriceRef()).isEqualTo("price_old");
        assertThat(lines.getFirst().getPriceBandVersionId())
                .as("ACTIVEのBではなく契約が保存したRETIREDのA").isEqualTo(oldBandId);
        assertThat(savedContract.getPriceBandVersionId()).isEqualTo(oldBandId);
    }

    @Nested
    @DisplayName("保存済み旧価格帯の照合境界")
    class RetiredBandChecks {
        private final UUID contractId = UUID.randomUUID();
        private final UUID bandId = UUID.randomUUID();
        private final BillingInvoiceOwner owner = new BillingInvoiceOwner(UUID.randomUUID(), contractId,
                EntitlementScopeKind.USER, SCOPE_ID, null);
        private BillingPriceBandVersionEntity band;

        @BeforeEach
        void setup() {
            BillingContractEntity existing = contract(contractId, SCOPE_ID);
            existing.setPriceBandVersionId(bandId);
            existing.setPriceJpySnapshot(1_100);
            existing.setPspSubscriptionRef(SUBSCRIPTION_REF);
            band = BillingPriceBandVersionEntity.builder()
                    .productKind(BillingProductKind.PLAN).productKey("BASIC").scopeKind(EntitlementScopeKind.USER)
                    .stripePriceRef("price_old").status(BillingPriceVersionStatus.RETIRED).currency("JPY")
                    .taxBehavior(BillingTaxBehavior.EXCLUSIVE).amountExcludingTax(1_000L).taxAmount(100L)
                    .amountIncludingTax(1_100L).taxRateBasisPoints(1000).taxNameSnapshot("消費税").build();
            band.setId(bandId);
            lenient().when(billingContractRepository.findByIdAndDeletedAtIsNull(contractId))
                    .thenReturn(Optional.of(existing));
            lenient().when(bandRepository.findByIdAndDeletedAtIsNull(bandId)).thenReturn(Optional.of(band));
        }

        private InvoiceView renewal(String price, long amount, long tax, int rate, boolean proration) {
            InvoiceLineView item = new InvoiceLineView("il_check", "BASIC", BigDecimal.ONE,
                    amount, 0L, tax, false, proration, rate, "消費税", price,
                    1_767_225_600L, 1_769_904_000L);
            return new InvoiceView("in_check", CUSTOMER_REF, SUBSCRIPTION_REF, "paid", "subscription_cycle",
                    "jpy", amount, 0L, tax, amount + tax, 1_767_225_600L, 1_769_904_000L,
                    "請求先", "test@example.com", "{}", List.of(item), true);
        }

        private InvoiceView renewalWithTax(String taxName, Integer rate, long amount, long tax, boolean inclusive) {
            InvoiceLineView item = new InvoiceLineView("il_check", "BASIC", BigDecimal.ONE,
                    amount, 0L, tax, inclusive, false, rate, taxName, "price_old",
                    1_767_225_600L, 1_769_904_000L);
            return new InvoiceView("in_check", CUSTOMER_REF, SUBSCRIPTION_REF, "paid", "subscription_cycle",
                    "jpy", amount, 0L, inclusive ? 0L : tax, amount + (inclusive ? 0L : tax),
                    1_767_225_600L, 1_769_904_000L,
                    "請求先", "test@example.com", "{}", List.of(item), true);
        }

        private void mockInvoiceSave() {
            when(invoiceRepository.saveAndFlush(any(BillingInvoiceEntity.class))).thenAnswer(invocation -> {
                BillingInvoiceEntity saved = invocation.getArgument(0);
                saved.setId(UUID.randomUUID());
                return saved;
            });
        }

        @Test
        @DisplayName("税率と税額が同じならStripeとアプリの税表示名が異なっても旧bandに結ぶ")
        void 表示名の差は税の不一致ではない() {
            mockInvoiceSave();
            service.project(renewalWithTax("Japanese consumption tax", 1000, 1_000L, 100L, false),
                    owner, "invoice.paid", 1_770_000_000L);
            @SuppressWarnings({"unchecked", "rawtypes"})
            ArgumentCaptor<List<BillingInvoiceLineEntity>> captured = ArgumentCaptor.forClass(List.class);
            verify(invoiceLineRepository).saveAllAndFlush(captured.capture());
            assertThat(captured.getValue()).singleElement()
                    .satisfies(row -> {
                        assertThat(row.getPriceBandVersionId()).isEqualTo(bandId);
                        assertThat(row.getTaxNameSnapshot()).isEqualTo("Japanese consumption tax");
                    });
        }

        @Test
        @DisplayName("0円0bpは税名なしでも税率と方式が確認できれば旧bandに結ぶ")
        void ゼロ税率が明示された無料明細は受理する() {
            band.setAmountExcludingTax(0L);
            band.setAmountIncludingTax(0L);
            band.setTaxAmount(0L);
            band.setTaxRateBasisPoints(0);
            billingContractRepository.findByIdAndDeletedAtIsNull(contractId).orElseThrow().setPriceJpySnapshot(0);
            mockInvoiceSave();
            service.project(renewalWithTax(null, 0, 0L, 0L, false), owner, "invoice.paid", 1_770_000_000L);
            @SuppressWarnings({"unchecked", "rawtypes"})
            ArgumentCaptor<List<BillingInvoiceLineEntity>> captured = ArgumentCaptor.forClass(List.class);
            verify(invoiceLineRepository).saveAllAndFlush(captured.capture());
            assertThat(captured.getValue()).singleElement()
                    .extracting(BillingInvoiceLineEntity::getPriceBandVersionId).isEqualTo(bandId);
        }

        @Test
        @DisplayName("0円で税率が省略された場合は実効税率を推測せず再送する")
        void 無料で税率が不明なら照合できない() {
            band.setAmountExcludingTax(0L);
            band.setAmountIncludingTax(0L);
            band.setTaxAmount(0L);
            band.setTaxRateBasisPoints(0);
            billingContractRepository.findByIdAndDeletedAtIsNull(contractId).orElseThrow().setPriceJpySnapshot(0);
            String payload = """
                    {"id":"in_check","object":"invoice","customer":"cus_unit","subscription":"sub_unit",
                     "status":"paid","billing_reason":"subscription_cycle","currency":"jpy",
                     "subtotal":0,"tax":0,"total":0,"lines":{"has_more":false,"data":[
                       {"id":"il_check","description":"BASIC","quantity":1,"amount":0,
                        "price":{"id":"price_old"},"tax_amounts":[],"tax_rates":[]}]}}
                    """;
            InvoiceView parsed = new StripeBillingPayloadParser(new ObjectMapper())
                    .parseInvoiceObject(payload).orElseThrow();
            assertThat(parsed.lines().getFirst().taxRateBasisPoints()).isNull();
            assertThat(parsed.lines().getFirst().taxName()).isNull();
            assertThatThrownBy(() -> service.project(parsed, owner, "invoice.paid", 1_770_000_000L))
                    .isInstanceOf(IllegalStateException.class);
            verify(invoiceRepository, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("保存済み旧価格帯を照合できる場合はStripeの新形式の価格参照も同じ価格帯に結ぶ")
        void 新形式の価格参照を照合する() {
            InvoiceView parsed = parseRenewalLine("""
                    "quantity":1,"amount":1000,"pricing":{"type":"price_details",
                       "price_details":{"price":"price_old"}},"tax_amounts":[{"amount":100}],
                    "tax_rates":[{"percentage":"10","display_name":"消費税"}]
                    """, 1_000, 100);
            mockInvoiceSave();
            service.project(parsed, owner, "invoice.paid", 1_770_000_000L);
            @SuppressWarnings({"unchecked", "rawtypes"})
            ArgumentCaptor<List<BillingInvoiceLineEntity>> captured = ArgumentCaptor.forClass(List.class);
            verify(invoiceLineRepository).saveAllAndFlush(captured.capture());
            assertThat(captured.getValue()).singleElement()
                    .extracting(BillingInvoiceLineEntity::getPriceBandVersionId).isEqualTo(bandId);
        }

        @Test
        @DisplayName("旧価格の単一継続明細にPriceがない場合は再送する")
        void 価格の識別子が欠けた継続請求は保存しない() {
            InvoiceView parsed = parseRenewalLine("""
                    "quantity":1,"amount":999,"tax_amounts":[{"amount":99}],
                    "tax_rates":[{"percentage":"10","display_name":"消費税"}]
                    """, 999, 99);
            assertThatThrownBy(() -> service.project(parsed, owner, "invoice.paid", 1_770_000_000L))
                    .isInstanceOf(IllegalStateException.class)
                    .isNotInstanceOf(BillingInvoiceProjectionRejectedException.class);
            verify(invoiceRepository, never()).saveAndFlush(any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"\"quantity\":1", "\"amount\":0"})
        @DisplayName("明示額0と欠損額、明示数量1と欠損数量を区別する")
        void 無料でも金額または数量が欠けた場合は保存しない(String numericField) {
            band.setAmountExcludingTax(0L);
            band.setAmountIncludingTax(0L);
            band.setTaxAmount(0L);
            band.setTaxRateBasisPoints(0);
            billingContractRepository.findByIdAndDeletedAtIsNull(contractId).orElseThrow().setPriceJpySnapshot(0);
            InvoiceView parsed = parseRenewalLine(numericField
                    + ",\"price\":{\"id\":\"price_old\"},\"tax_rates\":[{\"percentage\":\"0\"}]", 0, 0);
            assertThatThrownBy(() -> service.project(parsed, owner, "invoice.paid", 1_770_000_000L))
                    .isInstanceOf(IllegalStateException.class)
                    .isNotInstanceOf(BillingInvoiceProjectionRejectedException.class);
            verify(invoiceRepository, never()).saveAndFlush(any());
        }

        private InvoiceView parseRenewalLine(String fields, int subtotal, int tax) {
            String payload = """
                    {"id":"in_check","object":"invoice","customer":"cus_unit","subscription":"sub_unit",
                     "status":"paid","billing_reason":"subscription_cycle","currency":"jpy",
                     "subtotal":%d,"tax":%d,"total":%d,"lines":{"has_more":false,"data":[
                       {"id":"il_check","description":"BASIC",%s}]}}
                    """.formatted(subtotal, tax, subtotal + tax, fields);
            return new StripeBillingPayloadParser(new ObjectMapper()).parseInvoiceObject(payload).orElseThrow();
        }

        @Test
        @DisplayName("税名が異なっても税込方式の不一致は再送する")
        void 税込方式は厳密に照合する() {
            assertThatThrownBy(() -> service.project(
                    renewalWithTax("別の表示名", 1000, 1_000L, 100L, true),
                    owner, "invoice.paid", 1_770_000_000L))
                    .isInstanceOf(IllegalStateException.class);
            verify(invoiceRepository, never()).saveAndFlush(any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"amount", "tax", "rate", "identity", "contractSnapshot"})
        @DisplayName("旧Priceが一致しても金額・税・商品の不整合は保存前に再送可能な失敗")
        void 旧価格の異常は保存しない(String fault) {
            long amount = "amount".equals(fault) ? 999L : 1_000L;
            long tax = "tax".equals(fault) ? 99L : 100L;
            int rate = "rate".equals(fault) ? 800 : 1000;
            if ("identity".equals(fault)) band.setProductKey("OTHER");
            if ("contractSnapshot".equals(fault)) band.setAmountIncludingTax(1_200L);
            assertThatThrownBy(() -> service.project(renewal("price_old", amount, tax, rate, false),
                    owner, "invoice.paid", 1_770_000_000L))
                    .isInstanceOf(IllegalStateException.class)
                    .isNotInstanceOf(BillingInvoiceProjectionRejectedException.class);
            verify(invoiceRepository, never()).saveAndFlush(any());
            verify(invoiceLineRepository, never()).saveAllAndFlush(any());
        }

        @Test
        @DisplayName("契約に保存された価格帯が解決できなければ再送可能な失敗")
        void 保存済みFKが不明なら保存しない() {
            when(bandRepository.findByIdAndDeletedAtIsNull(bandId)).thenReturn(Optional.empty());
            assertThatThrownBy(() -> service.project(renewal("price_old", 1_000L, 100L, 1000, false),
                    owner, "invoice.paid", 1_770_000_000L))
                    .isInstanceOf(IllegalStateException.class)
                    .isNotInstanceOf(BillingInvoiceProjectionRejectedException.class);
            verify(invoiceRepository, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("旧価格の金額不一致はゲートで再送可能な失敗として記録される")
        void 照合失敗はwebhook再送になる() {
            WebhookIdempotencyService idempotency = mock(WebhookIdempotencyService.class);
            BillingWebhookEventGate gate = new BillingWebhookEventGate(idempotency, parser);
            EventEnvelope event = new EventEnvelope("evt_old", "invoice.paid", false, 1_770_000_000L);
            when(parser.sha256("payload")).thenReturn("hash");
            when(idempotency.tryBegin("evt_old", "invoice.paid", false, "hash", "in_check",
                    contractId, owner.billingCustomerId())).thenReturn(true);
            when(idempotency.markFailedWithAttempt("evt_old", BillingWebhookEventGate.MAX_ATTEMPTS)).thenReturn(1);

            assertThatThrownBy(() -> gate.run(event, "payload", "in_check", contractId, owner.billingCustomerId(),
                    () -> service.project(renewal("price_old", 999L, 100L, 1000, false),
                            owner, "invoice.paid", event.createdEpochSec())))
                    .isInstanceOf(StripeWebhookRetryableException.class)
                    .hasCauseInstanceOf(IllegalStateException.class);
            verify(idempotency).markFailedWithAttempt("evt_old", BillingWebhookEventGate.MAX_ATTEMPTS);
            verify(idempotency, never()).markPermanentlyFailed(anyString());
            verify(invoiceRepository, never()).saveAndFlush(any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"differentPrice", "proration"})
        @DisplayName("別Priceまたは日割りは旧bandの金額照合で拒否しない")
        void 他の明細は既存経路で処理する(String kind) {
            when(invoiceRepository.saveAndFlush(any(BillingInvoiceEntity.class))).thenAnswer(invocation -> {
                BillingInvoiceEntity saved = invocation.getArgument(0);
                saved.setId(UUID.randomUUID());
                return saved;
            });
            InvoiceView item = renewal("differentPrice".equals(kind) ? "price_other" : "price_old",
                    500L, 50L, 1000, "proration".equals(kind));
            service.project(item, owner, "invoice.paid", 1_770_000_000L);
            verify(invoiceLineRepository).saveAllAndFlush(any());
        }

        @Test
        @DisplayName("旧価格と別商品が共存するとき旧価格の明細だけに価格帯FKを結ぶ")
        void 別商品を含む請求を維持する() {
            when(invoiceRepository.saveAndFlush(any(BillingInvoiceEntity.class))).thenAnswer(invocation -> {
                BillingInvoiceEntity saved = invocation.getArgument(0);
                saved.setId(UUID.randomUUID());
                return saved;
            });
            InvoiceLineView old = renewal("price_old", 1_000L, 100L, 1000, false).lines().getFirst();
            InvoiceLineView other = new InvoiceLineView("il_other", "別商品", BigDecimal.ONE,
                    200L, 0L, 20L, false, false, 1000, "消費税", "price_other",
                    1_767_225_600L, 1_769_904_000L);
            InvoiceView invoice = new InvoiceView("in_multiple", CUSTOMER_REF, SUBSCRIPTION_REF, "paid",
                    "subscription_cycle", "jpy", 1_200L, 0L, 120L, 1_320L,
                    1_767_225_600L, 1_769_904_000L, "請求先", "test@example.com", "{}",
                    List.of(old, other), true);

            service.project(invoice, owner, "invoice.paid", 1_770_000_000L);

            @SuppressWarnings({"unchecked", "rawtypes"})
            ArgumentCaptor<List<BillingInvoiceLineEntity>> captured = ArgumentCaptor.forClass(List.class);
            verify(invoiceLineRepository).saveAllAndFlush(captured.capture());
            assertThat(captured.getValue()).hasSize(2);
            assertThat(captured.getValue()).filteredOn(row -> row.getPspLineRef().equals("il_check"))
                    .singleElement().extracting(BillingInvoiceLineEntity::getPriceBandVersionId).isEqualTo(bandId);
            assertThat(captured.getValue()).filteredOn(row -> row.getPspLineRef().equals("il_other"))
                    .singleElement().extracting(BillingInvoiceLineEntity::getPriceBandVersionId).isNull();
        }
    }

    @Test
    @DisplayName("上位変更の旧プラン控除だけを負額明細として受理する")
    void 上位変更の日割り控除だけを許可する() {
        String payload = """
                {"id":"in_upgrade","object":"invoice","currency":"jpy","billing_reason":"subscription_update",
                 "subtotal":22999,"total":22999,"lines":{"has_more":false,"data":[
                   {"id":"il_credit","description":"旧プランの日割り控除","amount":-1000,"quantity":1,
                    "parent":{"type":"subscription_item_details",
                              "subscription_item_details":{"proration":true}}},
                   {"id":"il_debit","description":"変更後プランの日割り請求","amount":23999,"quantity":8}]}}
                """;
        StripeBillingPayloadParser realParser = new StripeBillingPayloadParser(new ObjectMapper());
        service.validate(realParser.parseInvoiceObject(payload).orElseThrow());

        String renewal = payload.replace("subscription_update", "subscription_cycle");
        String unmarkedCredit = payload.replace("\"proration\":true", "\"proration\":false");
        for (String unsupported : List.of(renewal, unmarkedCredit)) {
            assertThatThrownBy(() -> service.validate(realParser.parseInvoiceObject(unsupported).orElseThrow()))
                    .isInstanceOf(BillingInvoiceProjectionRejectedException.class)
                    .hasMessageContaining("line の金額が負");
        }
    }

    @Nested
    @DisplayName("単発キャンペーン請求の契約所有者")
    class CampaignInvoiceBinding {
        private final UUID customerId = UUID.randomUUID();
        private final UUID contractId = UUID.randomUUID();

        private InvoiceView singleInvoice() {
            return new InvoiceView("in_campaign", CUSTOMER_REF, null, "paid", "manual",
                    "jpy", 1_000L, 0L, 100L, 1_100L, 1_767_225_600L, 1_769_904_000L,
                    "請求先", null, null, List.of(), true);
        }

        private CampaignPurchaseEntity purchase() {
            return CampaignPurchaseEntity.builder().contractId(contractId).status("APPLIED")
                    .scopeKind("USER").scopeId(SCOPE_ID).productKind("PLAN").productKey("BASIC")
                    .stripeInvoiceId("in_campaign").currency("jpy").expectedAmount(1_100L)
                    .quoteSnapshot("{\"customer\":\"" + CUSTOMER_REF + "\"}").build();
        }

        private BillingContractEntity ownedContract() {
            return contract(contractId, SCOPE_ID).toBuilder().billingCustomerId(customerId)
                    .pspCustomerRef(CUSTOMER_REF).build();
        }

        private void knownPurchase(CampaignPurchaseEntity purchase) {
            when(billingCustomerRepository.findByPspCustomerRefAndDeletedAtIsNull(CUSTOMER_REF))
                    .thenReturn(Optional.of(customer(customerId)));
            when(campaignPurchaseRepository.findByStripeInvoiceId("in_campaign"))
                    .thenReturn(Optional.of(purchase));
        }

        @Test
        void 確定済み購入と契約と保存済みCustomerが一致すると紐付ける() {
            knownPurchase(purchase());
            when(billingContractRepository.findByIdAndDeletedAtIsNull(contractId))
                    .thenReturn(Optional.of(ownedContract()));
            assertThat(service.resolveOwner(singleInvoice()).orElseThrow().contractId()).isEqualTo(contractId);
            verifyNoInteractions(subscriptionMetadataVerifier);
        }

        @ParameterizedTest
        @ValueSource(strings = {"QUOTED", "RESERVED", "CONFIRMED", "REVIEW", "RELEASED"})
        void 未確定購入には契約を紐付けない(String status) {
            knownPurchase(purchase().toBuilder().status(status).build());
            assertThat(service.resolveOwner(singleInvoice()).orElseThrow().contractId()).isNull();
            verifyNoInteractions(billingContractRepository);
        }

        @ParameterizedTest
        @ValueSource(strings = {"scope", "customer", "customerRef", "product", "missing"})
        void 別所有者または別商品の契約には紐付けない(String mismatch) {
            knownPurchase(purchase());
            var saved = ownedContract().toBuilder();
            switch (mismatch) {
                case "scope" -> saved.scopeId(SCOPE_ID + 1);
                case "customer" -> saved.billingCustomerId(UUID.randomUUID());
                case "customerRef" -> saved.pspCustomerRef("cus_other");
                case "product" -> saved.planKey("FULL");
                default -> { }
            }
            when(billingContractRepository.findByIdAndDeletedAtIsNull(contractId))
                    .thenReturn("missing".equals(mismatch) ? Optional.empty() : Optional.of(saved.build()));
            assertThat(service.resolveOwner(singleInvoice()).orElseThrow().contractId()).isNull();
        }

        @ParameterizedTest
        @ValueSource(strings = {"scope", "customer", "amount", "currency", "contract"})
        void 購入スナップショットが一致しなければ紐付けない(String mismatch) {
            var saved = purchase().toBuilder();
            switch (mismatch) {
                case "scope" -> saved.scopeId(SCOPE_ID + 1);
                case "customer" -> saved.quoteSnapshot("{\"customer\":\"cus_other\"}");
                case "amount" -> saved.expectedAmount(1_101L);
                case "currency" -> saved.currency("usd");
                case "contract" -> saved.contractId(null);
                default -> { }
            }
            knownPurchase(saved.build());
            // 不一致の検出順を固定せず、最終的に他契約へ紐付かないことを確認する。
            lenient().when(billingContractRepository.findByIdAndDeletedAtIsNull(contractId))
                    .thenReturn(Optional.of(ownedContract()));
            assertThat(service.resolveOwner(singleInvoice()).orElseThrow().contractId()).isNull();
        }

        @Test
        void 購入のない通常単発請求は従来どおりCustomerだけ解決する() {
            when(billingCustomerRepository.findByPspCustomerRefAndDeletedAtIsNull(CUSTOMER_REF))
                    .thenReturn(Optional.of(customer(customerId)));
            assertThat(service.resolveOwner(singleInvoice()).orElseThrow().contractId()).isNull();
            verifyNoInteractions(billingContractRepository, subscriptionMetadataVerifier);
        }

        @Test
        void 破損した保存済み見積は投影を拒否する() {
            knownPurchase(purchase().toBuilder().quoteSnapshot("{").build());
            assertThatThrownBy(() -> service.resolveOwner(singleInvoice()))
                    .isInstanceOf(BillingInvoiceProjectionRejectedException.class);
            verifyNoInteractions(billingContractRepository, invoiceRepository, invoiceLineRepository);
        }

        @Test
        void 継続請求は購入台帳を参照しない() {
            when(billingCustomerRepository.findByPspCustomerRefAndDeletedAtIsNull(CUSTOMER_REF))
                    .thenReturn(Optional.of(customer(customerId)));
            when(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(SUBSCRIPTION_REF))
                    .thenReturn(Optional.of(ownedContract()));
            assertThat(service.resolveOwner(invoice("jpy", 1_000L, 0L, 100L, 1_100L, List.of()))
                    .orElseThrow().contractId()).isEqualTo(contractId);
            verifyNoInteractions(campaignPurchaseRepository);
        }
    }

    @Nested
    @DisplayName("AC-8: subscription ref の DB 逆引きが外れたときの metadata 厳密照合")
    class SubscriptionMetadataBinding {

        @Test
        @DisplayName("metadata.billingContractId が同一 scope の契約を指すときだけ contractId を紐付ける")
        void metadataが同一scopeの契約を指すなら紐付ける() {
            UUID customerId = UUID.randomUUID();
            UUID contractId = UUID.randomUUID();
            when(billingCustomerRepository.findByPspCustomerRefAndDeletedAtIsNull(CUSTOMER_REF))
                    .thenReturn(Optional.of(customer(customerId)));
            when(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(SUBSCRIPTION_REF))
                    .thenReturn(Optional.empty());
            when(subscriptionMetadataVerifier.resolveBillingContractId(SUBSCRIPTION_REF))
                    .thenReturn(Optional.of(contractId));
            when(billingContractRepository.findByIdAndDeletedAtIsNull(contractId))
                    .thenReturn(Optional.of(contract(contractId, SCOPE_ID)));

            Optional<BillingInvoiceOwner> owner = service.resolveOwner(
                    invoice("jpy", 1_000L, 0L, 100L, 1_100L, List.of(line(1_000L, 0L, 100L, 1000, "消費税"))));

            assertThat(owner).isPresent();
            assertThat(owner.get().contractId())
                    .as("metadata 厳密照合が通ったので契約に紐付く").isEqualTo(contractId);
        }

        @Test
        @DisplayName("metadata が無ければ契約に紐付けない（緩い一致で取り込まない）")
        void metadataが無ければ紐付けない() {
            UUID customerId = UUID.randomUUID();
            when(billingCustomerRepository.findByPspCustomerRefAndDeletedAtIsNull(CUSTOMER_REF))
                    .thenReturn(Optional.of(customer(customerId)));
            when(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(SUBSCRIPTION_REF))
                    .thenReturn(Optional.empty());
            when(subscriptionMetadataVerifier.resolveBillingContractId(SUBSCRIPTION_REF))
                    .thenReturn(Optional.empty());

            Optional<BillingInvoiceOwner> owner = service.resolveOwner(
                    invoice("jpy", 1_000L, 0L, 100L, 1_100L, List.of(line(1_000L, 0L, 100L, 1000, "消費税"))));

            assertThat(owner).as("Customer は自 scope のものなので所有ではある").isPresent();
            assertThat(owner.get().contractId()).as("契約には紐付けない").isNull();
        }

        @Test
        @DisplayName("metadata が別 scope の契約を指していたら紐付けない（IDOR 防止）")
        void metadataが別scopeの契約を指すなら紐付けない() {
            UUID customerId = UUID.randomUUID();
            UUID foreignContractId = UUID.randomUUID();
            when(billingCustomerRepository.findByPspCustomerRefAndDeletedAtIsNull(CUSTOMER_REF))
                    .thenReturn(Optional.of(customer(customerId)));
            when(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(SUBSCRIPTION_REF))
                    .thenReturn(Optional.empty());
            when(subscriptionMetadataVerifier.resolveBillingContractId(SUBSCRIPTION_REF))
                    .thenReturn(Optional.of(foreignContractId));
            when(billingContractRepository.findByIdAndDeletedAtIsNull(foreignContractId))
                    .thenReturn(Optional.of(contract(foreignContractId, SCOPE_ID + 1)));

            Optional<BillingInvoiceOwner> owner = service.resolveOwner(
                    invoice("jpy", 1_000L, 0L, 100L, 1_100L, List.of(line(1_000L, 0L, 100L, 1000, "消費税"))));

            assertThat(owner.orElseThrow().contractId())
                    .as("別 scope の契約には紐付けない").isNull();
        }

        @Test
        @DisplayName("DB 逆引きがヒットしたら Stripe へ問い合わせない（不要な API 呼び出しをしない）")
        void DB逆引きが当たれば問い合わせない() {
            UUID customerId = UUID.randomUUID();
            UUID contractId = UUID.randomUUID();
            when(billingCustomerRepository.findByPspCustomerRefAndDeletedAtIsNull(CUSTOMER_REF))
                    .thenReturn(Optional.of(customer(customerId)));
            when(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(SUBSCRIPTION_REF))
                    .thenReturn(Optional.of(contract(contractId, SCOPE_ID)));

            Optional<BillingInvoiceOwner> owner = service.resolveOwner(
                    invoice("jpy", 1_000L, 0L, 100L, 1_100L, List.of(line(1_000L, 0L, 100L, 1000, "消費税"))));

            assertThat(owner.orElseThrow().contractId()).isEqualTo(contractId);
            verifyNoInteractions(subscriptionMetadataVerifier);
        }
    }

    @Nested
    @DisplayName("AC-34/5/39: fail-closed は永続化を試みる前に効く")
    class FailClosedBeforePersist {

        private final BillingInvoiceOwner owner =
                new BillingInvoiceOwner(UUID.randomUUID(), UUID.randomUUID(),
                        EntitlementScopeKind.USER, SCOPE_ID, null);

        @Test
        @DisplayName("AC-34: 非 JPY は DB 制約ではなく投影前の検証で拒否され、repository に一切触れない")
        void 非JPYは永続化を試みる前に拒否される() {
            InvoiceView usd = invoice("usd", 1_000L, 0L, 100L, 1_100L,
                    List.of(line(1_000L, 0L, 100L, 1000, "消費税")));

            assertThatThrownBy(() -> service.project(usd, owner, "invoice.finalized", 1_769_904_000L))
                    .isInstanceOf(BillingInvoiceProjectionRejectedException.class)
                    .hasMessageContaining("非 JPY");

            // DB の CHECK 制約に落とさせていたら、ここで findByPspInvoiceRef / save が呼ばれてしまう。
            verify(invoiceRepository, never()).findByPspInvoiceRef(anyString());
            verify(invoiceRepository, never()).saveAndFlush(any());
            verifyNoInteractions(invoiceLineRepository);
        }

        @Test
        @DisplayName("AC-5: 金額恒等式が破れていたら投影前に拒否される")
        void 恒等式の破れは投影前に拒否される() {
            InvoiceView broken = invoice("jpy", 10_000L, 500L, 950L, 99_999L,
                    List.of(line(10_000L, 500L, 950L, 1000, "消費税")));

            assertThatThrownBy(() -> service.project(broken, owner, "invoice.finalized", 1_769_904_000L))
                    .isInstanceOf(BillingInvoiceProjectionRejectedException.class);
            verify(invoiceRepository, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("AC-39: 税額があるのに税率/税名の裏付けが無ければ投影前に拒否される")
        void 税の裏付け不在は投影前に拒否される() {
            InvoiceView noTaxRate = invoice("jpy", 1_000L, 0L, 100L, 1_100L,
                    List.of(line(1_000L, 0L, 100L, null, null)));

            assertThatThrownBy(() -> service.project(noTaxRate, owner, "invoice.finalized", 1_769_904_000L))
                    .isInstanceOf(BillingInvoiceProjectionRejectedException.class);
            verify(invoiceRepository, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("陽性対照: 同じ形で値だけ正当な検体は検証を通過する（空虚な緑にしない）")
        void 正当な検体は検証を通過する() {
            InvoiceView valid = invoice("jpy", 1_000L, 0L, 100L, 1_100L,
                    List.of(line(1_000L, 0L, 100L, 1000, "消費税")));

            service.validate(valid);
        }
    }
}
