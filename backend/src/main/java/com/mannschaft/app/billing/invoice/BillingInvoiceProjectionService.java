package com.mannschaft.app.billing.invoice;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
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
import com.mannschaft.app.billing.invoice.BillingInvoiceOwner.ContractSource;
import com.mannschaft.app.billing.api.BillingCustomerEntity;
import com.mannschaft.app.billing.api.BillingCustomerJpaRepository;
import com.mannschaft.app.billing.api.BillingInvoiceEntity;
import com.mannschaft.app.billing.api.BillingInvoiceJpaRepository;
import com.mannschaft.app.billing.api.BillingInvoiceLineEntity;
import com.mannschaft.app.billing.api.BillingInvoiceLineJpaRepository;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseEntity;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseRepository;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceLineView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * F20.1 PR5: Stripe invoice を {@code billing_invoices} / {@code billing_invoice_lines} へ投影する。
 *
 * <p><b>fail-closed</b>: 通貨・金額恒等式・税の裏付け・line 合計との一致を
 * <b>永続化を試みる前に</b>すべて検査し、破れていれば
 * {@link BillingInvoiceProjectionRejectedException} を投げて投影を確定しない（AC-5 / 34 / 37 / 39）。</p>
 *
 * <p><b>再丸めしない</b>: JPY は最小通貨単位＝円で小数を持たない。Stripe が出した line amount /
 * tax_amount をそのまま保存し、こちら側で単価×数量の再計算や四捨五入を行わない（AC-6）。
 * 税込・税抜の別（{@code tax_amounts[].inclusive}）だけを見て、税抜額と税込額を導出する。</p>
 *
 * <p><b>単調更新</b>: {@code event.created} が既存投影の {@code updated_at} より古いイベントは
 * 適用しない。Stripe の順不同再送で PAID を OPEN へ巻き戻さないためである（AC-9）。
 * 投影行の {@code updated_at} には「適用したイベントの発生時刻」を入れることで、
 * 新規列を足さずに単調性を判定できるようにしている。</p>
 *
 * <p><b>トランザクション境界</b>: 本サービスは自前で {@code @Transactional} を宣言しない。
 * 呼び出し元（{@code BillingSubscriptionWebhookService#handleSubscriptionEventIfBilling}）のトランザクションに必ず参加させ、
 * 「invoice 投影と契約期間延長が一体に成否する」ことを担保するためである（AC-20 / AC-26）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BillingInvoiceProjectionService {

    /** 投影を許す唯一の通貨（設計書 05 §8・非 JPY は fail-closed）。 */
    private static final String ALLOWED_CURRENCY = "JPY";
    private static final ZoneId CAMPAIGN_ZONE = UserZoneLocalDateTimeParser.SERVER_ZONE;

    /** 税率の上限（100% = 10000 basis points。DDL の {@code chk_bil_tax} と一致）。 */
    private static final int MAX_TAX_BASIS_POINTS = 10_000;

    private final StripeBillingPayloadParser parser;
    private final BillingCustomerJpaRepository billingCustomerRepository;
    private final BillingContractRepository billingContractRepository;
    private final BillingPriceBandVersionRepository bandRepository;
    private final BillingInvoiceJpaRepository invoiceRepository;
    private final BillingInvoiceLineJpaRepository invoiceLineRepository;
    private final StripeSubscriptionMetadataVerifier subscriptionMetadataVerifier;
    /** 部分 payload の全件取得と、同一秒・同一状態の同着裁定に使う（いずれも稀な経路）。 */
    private final StripeInvoiceRetriever invoiceRetriever;
    private final CampaignPurchaseRepository campaignPurchaseRepository;
    private final ObjectMapper objectMapper;

    /**
     * 請求書の発行者名（プラットフォーム＝運営）。請求先（利用者）の氏名ではない（AC-40）。
     * F08.12 の請求書 PDF はこの snapshot をそのまま発行者欄に使う。
     */
    @Value("${mannschaft.billing.issuer-name:Mannschaft 運営事務局}")
    private String issuerName;

    /**
     * payload の {@code invoice.customer} からスコープ所有の論理 Customer を解決する。
     *
     * @return スコープまたは対象契約の専用 Stripe Customer に一致した所有者
     */
    public Optional<BillingInvoiceOwner> resolveOwner(String payload) {
        return parser.parseInvoice(payload).flatMap(this::resolveOwner);
    }

    /** {@link InvoiceView} から所有者を解決する（payload を二重パースしないための版）。 */
    public Optional<BillingInvoiceOwner> resolveOwner(InvoiceView invoice) {
        if (invoice.customerRef() == null) {
            return Optional.empty();
        }
        String subscriptionRef = invoice.subscriptionRef();
        var known = subscriptionRef == null ? Optional.<BillingContractEntity>empty()
                : billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(subscriptionRef);
        var knownDedicated = known.filter(this::hasDedicatedCustomer);
        if (knownDedicated.isPresent()) {
            return resolveBoundDedicatedOwner(knownDedicated.get(), invoice.customerRef());
        }

        var scopeCustomer = billingCustomerRepository.findByPspCustomerRefAndDeletedAtIsNull(invoice.customerRef());
        if (scopeCustomer.isPresent()) {
            return resolveScopeOwner(scopeCustomer.get(), invoice, known);
        }
        if (known.isPresent() || subscriptionRef == null) {
            return Optional.empty();
        }

        // 先行した Stripe Webhook で DB の Subscription ref が未設定でも、ローカルで専用顧客が
        // 確認できる場合だけ Stripe へ照会する。通常の会費イベントでは照会しない。
        return dedicatedContract(invoice.customerRef()).flatMap(contract ->
                resolveDedicatedOwner(contract, invoice.customerRef(), invoice.subscriptionRef(), false));
    }

    /** 署名済み Subscription イベントを、保存済み専用契約・Stripe Customer・論理所有者に照合する。 */
    public Optional<BillingInvoiceOwner> resolveKnownDedicatedOwner(String subscriptionRef, String customerRef) {
        if (subscriptionRef == null || customerRef == null) {
            return Optional.empty();
        }
        return billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(subscriptionRef)
                .filter(this::hasDedicatedCustomer)
                .flatMap(contract -> resolveBoundDedicatedOwner(contract, customerRef));
    }

    private Optional<BillingInvoiceOwner> resolveBoundDedicatedOwner(BillingContractEntity contract, String customerRef) {
        if (customerRef == null || contract.getPspSubscriptionRef() == null
                || !customerRef.equals(contract.getPspCustomerRef())
                || dedicatedContract(customerRef).filter(c -> c.getId().equals(contract.getId())).isEmpty()) {
            return Optional.empty();
        }
        return resolveDedicatedOwner(contract, customerRef, contract.getPspSubscriptionRef(), true);
    }

    private Optional<BillingContractEntity> dedicatedContract(String customerRef) {
        var candidates = billingContractRepository
                .findByPspCustomerRefAndInitialCardRegistrationIdIsNotNullAndDeletedAtIsNull(customerRef);
        return candidates.size() == 1 ? Optional.of(candidates.getFirst()) : Optional.empty();
    }

    private Optional<BillingInvoiceOwner> resolveScopeOwner(BillingCustomerEntity customer, InvoiceView invoice,
                                                            Optional<BillingContractEntity> known) {
        String subscriptionRef = invoice.subscriptionRef();
        var contract = subscriptionRef == null ? resolveCampaignContract(invoice, customer)
                : known.filter(value -> sameScope(value, customer));
        if (contract.isEmpty() && subscriptionRef != null) {
            var metadata = subscriptionMetadataVerifier.resolveBillingContractId(subscriptionRef)
                    .flatMap(billingContractRepository::findByIdAndDeletedAtIsNull);
            if (metadata.filter(this::hasDedicatedCustomer).isPresent()) {
                return Optional.empty();
            }
            contract = metadata.filter(value -> sameScope(value, customer));
        }
        return Optional.of(new BillingInvoiceOwner(customer.getId(),
                contract.map(BillingContractEntity::getId).orElse(null),
                customer.getScopeKind(), customer.getScopeId(), customer.getOrganizationId()));
    }

    private Optional<BillingInvoiceOwner> resolveDedicatedOwner(BillingContractEntity contract, String customerRef,
                                                               String subscriptionRef, boolean knownSubscription) {
        if ((contract.getScopeKind() != EntitlementScopeKind.TEAM && contract.getScopeKind() != EntitlementScopeKind.ORG)
                || !hasDedicatedCustomer(contract) || contract.getBillingCustomerId() == null
                || contract.getHandoverRequestId() == null
                || !customerRef.equals(contract.getPspCustomerRef())
                || (contract.getPspSubscriptionRef() != null
                    && !contract.getPspSubscriptionRef().equals(subscriptionRef))) {
            return Optional.empty();
        }
        var owner = billingCustomerRepository.findByIdAndScopeKindAndScopeIdAndStatusAndDeletedAtIsNull(
                contract.getBillingCustomerId(), contract.getScopeKind(), contract.getScopeId(), "ACTIVE")
                .filter(customer -> sameScope(contract, customer)
                        && Objects.equals(contract.getOrganizationId(), customer.getOrganizationId())
                        && !customerRef.equals(customer.getPspCustomerRef()));
        if (owner.isEmpty() || (!knownSubscription && !subscriptionMetadataVerifier.matchesDedicatedSubscription(
                subscriptionRef, customerRef, contract.getId(), contract.getHandoverRequestId()))) {
            return Optional.empty();
        }
        var source = knownSubscription
                && (contract.getStatus() == ContractStatus.ACTIVE || contract.getStatus() == ContractStatus.PAST_DUE)
                ? ContractSource.DEDICATED_LINKED : ContractSource.DEDICATED_PROJECTION_ONLY;
        return owner.map(customer -> new BillingInvoiceOwner(customer.getId(), contract.getId(),
                customer.getScopeKind(), customer.getScopeId(), customer.getOrganizationId(), source));
    }

    private boolean hasDedicatedCustomer(BillingContractEntity contract) {
        return contract.getInitialCardRegistrationId() != null;
    }

    /** 初回継続請求は、既に契約へ紐付いた Subscription と Customer を DB だけで照合する。 */
    public Optional<BillingInvoiceOwner> resolveBoundOwner(InvoiceView invoice) {
        if (invoice.customerRef() == null || invoice.subscriptionRef() == null) {
            return Optional.empty();
        }
        var customer = billingCustomerRepository.findByPspCustomerRefAndDeletedAtIsNull(invoice.customerRef());
        var contract = billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(invoice.subscriptionRef());
        if (customer.isEmpty() || contract.isEmpty()) return Optional.empty();
        var c = customer.get();
        var ct = contract.get();
        if (hasDedicatedCustomer(ct) || !sameScope(ct, c) || !Objects.equals(ct.getBillingCustomerId(), c.getId())
                || !Objects.equals(ct.getPspCustomerRef(), invoice.customerRef())) return Optional.empty();
        return Optional.of(new BillingInvoiceOwner(c.getId(), ct.getId(), c.getScopeKind(), c.getScopeId(), c.getOrganizationId()));
    }

    public List<String> findLaterUnpaidRenewalRefs(BillingInvoiceOwner owner, InvoiceView firstInvoice,
                                                 Instant nextPeriodStart) {
        return invoiceRepository.findLaterUnpaidRenewalRefs(owner.contractId(), owner.billingCustomerId(),
                firstInvoice.subscriptionRef(), firstInvoice.id(), nextPeriodStart);
    }

    /** 契約と Customer が同一 scope に属するか（他 scope の契約へぶら下げない）。 */
    private boolean sameScope(BillingContractEntity contract, BillingCustomerEntity customer) {
        return contract.getScopeKind() == customer.getScopeKind()
                && java.util.Objects.equals(contract.getScopeId(), customer.getScopeId());
    }

    /**
     * 単発請求は Subscription metadata を持たないため、確定済み購入のDB相関だけを使う。
     * 同じCustomerの別商品や、未確定購入の契約へ請求を付け替えない。
     */
    private Optional<BillingContractEntity> resolveCampaignContract(InvoiceView invoice, BillingCustomerEntity customer) {
        if (invoice.id() == null || invoice.id().isBlank()) {
            return Optional.empty();
        }
        return campaignPurchaseRepository.findByStripeInvoiceId(invoice.id())
                .filter(purchase -> "APPLIED".equals(purchase.getStatus()) && purchase.getContractId() != null)
                .filter(purchase -> invoice.id().equals(purchase.getStripeInvoiceId())
                        && customer.getScopeKind().name().equals(purchase.getScopeKind())
                        && Objects.equals(customer.getScopeId(), purchase.getScopeId())
                        && invoice.total() == purchase.getExpectedAmount()
                        && invoice.currency() != null && invoice.currency().equalsIgnoreCase(purchase.getCurrency()))
                .filter(purchase -> matchesCampaignCustomer(purchase, invoice.customerRef()))
                .flatMap(purchase -> billingContractRepository.findByIdAndDeletedAtIsNull(purchase.getContractId())
                        .filter(contract -> sameScope(contract, customer)
                                && Objects.equals(customer.getId(), contract.getBillingCustomerId())
                                && Objects.equals(invoice.customerRef(), contract.getPspCustomerRef())
                                && contract.getContractKind().name().equals(purchase.getProductKind())
                                && Objects.equals(purchase.getProductKey(), contract.getContractKind() == ContractKind.PLAN
                                        ? contract.getPlanKey() : contract.getFeatureKey())));
    }

    private boolean matchesCampaignCustomer(CampaignPurchaseEntity purchase, String customerRef) {
        if (purchase.getQuoteSnapshot() == null) {
            return false;
        }
        try {
            var snapshot = objectMapper.readTree(purchase.getQuoteSnapshot());
            return snapshot != null && Objects.equals(customerRef, snapshot.path("customer").asText(null));
        } catch (JsonProcessingException malformed) {
            throw reject("キャンペーン購入の保存済み見積を確認できないため投影しない");
        }
    }

    /** payload から invoice を読む（呼び出し元の所有判定用）。 */
    public Optional<InvoiceView> readInvoice(String payload) {
        return parser.parseInvoice(payload);
    }

    /**
     * invoice を投影する（ヘッダ＋明細）。
     *
     * @param invoice           Stripe invoice
     * @param owner             scope 所有者
     * @param eventType         イベント種別（{@code invoice.finalized} 等・時刻列の決定に使う）
     * @param eventCreatedEpoch {@code event.created}（単調更新の基準）
     * @return 適用した状態とサービス期間の末日
     * @throws BillingInvoiceProjectionRejectedException 恒久拒否（fail-closed）
     */
    public ProjectionResult project(InvoiceView incoming, BillingInvoiceOwner owner, String eventType, long eventCreatedEpoch) {
        return project(incoming, owner, eventType, eventCreatedEpoch, false);
    }

    /** 承認済み単発請求と最初の継続請求で、照合済みの内税明細を使用する。 */
    public ProjectionResult projectApprovedCheckoutPayment(InvoiceView incoming, BillingInvoiceOwner owner, long eventCreatedEpoch) {
        if (!"paid".equals(incoming.status()) || !incoming.linesComplete() || incoming.lines().size() != 1
                || !incoming.lines().getFirst().taxInclusive() || incoming.lines().getFirst().taxAmount() != incoming.tax()) {
            throw new StripeWebhookRetryableException("承認済み請求の内税明細が一致しません");
        }
        return project(incoming, owner, "invoice.paid", eventCreatedEpoch, true);
    }

    /** 照合済みの Stripe 正本を、承認された初回継続請求として原子的に投影する。 */
    public void projectApprovedFirstRenewal(InvoiceView incoming, BillingInvoiceOwner owner, long eventCreatedEpoch) {
        if (!"paid".equals(incoming.status()) || !incoming.linesComplete()
                || incoming.lines() == null || incoming.lines().size() != 1) {
            throw new StripeWebhookRetryableException("初回継続請求の正本が不完全です");
        }
        projectApprovedCheckoutPayment(incoming, owner, eventCreatedEpoch);
        var invoice = invoiceRepository.findByPspInvoiceRef(incoming.id())
                .orElseThrow(() -> new StripeWebhookRetryableException("初回継続請求が保存されていません"));
        var expectedLine = incoming.lines().get(0);
        var lines = invoiceLineRepository.findByInvoiceId(invoice.getId());
        if (!"PAID".equals(invoice.getStatus()) || invoice.getPaidAt() == null
                || !Objects.equals(invoice.getBillingCustomerId(), owner.billingCustomerId())
                || !Objects.equals(invoice.getContractId(), owner.contractId())
                || !Objects.equals(invoice.getScopeKind(), owner.scopeKind())
                || !Objects.equals(invoice.getScopeId(), owner.scopeId())
                || !Objects.equals(invoice.getPspSubscriptionRef(), incoming.subscriptionRef())
                || !"JPY".equals(invoice.getCurrency()) || !Objects.equals(invoice.getTotalAmount(), incoming.total())
                || !Objects.equals(invoice.getTaxAmount(), incoming.tax()) || lines.size() != 1) {
            throw new StripeWebhookRetryableException("初回継続請求の保存内容が正本と一致しません");
        }
        var line = lines.get(0);
        if (!Objects.equals(line.getPspLineRef(), expectedLine.id())
                || !Objects.equals(line.getStripePriceRef(), expectedLine.priceRef())
                || !Objects.equals(line.getAmountIncludingTax(), expectedLine.amount())
                || !Objects.equals(line.getDiscountAmount(), expectedLine.discountAmount())
                || !Objects.equals(line.getTaxAmount(), expectedLine.taxAmount())
                || !Objects.equals(line.getIncludedInPrice(), expectedLine.taxInclusive())
                || !Objects.equals(line.getTaxNameSnapshot(), expectedLine.taxName())
                || !Objects.equals(line.getTaxRateBasisPoints(), expectedLine.taxRateBasisPoints())
                || !Objects.equals(line.getPeriodStart(), toInstant(expectedLine.periodStartEpochSec()))
                || !Objects.equals(line.getPeriodEnd(), toInstant(expectedLine.periodEndEpochSec()))) {
            throw new StripeWebhookRetryableException("初回継続請求の保存明細が正本と一致しません");
        }
    }

    private ProjectionResult project(InvoiceView incoming, BillingInvoiceOwner owner, String eventType,
                                     long eventCreatedEpoch, boolean approvedCheckout) {
        // 明細に依存しないヘッダ検査（通貨・符号・金額恒等式）は repository に触れる前に済ませる。
        // ここを後ろへ動かすと「非 JPY を永続化を試みる前に拒否する」（AC-34）が崩れる。
        validateHeader(incoming, owner, approvedCheckout);

        if (owner.source() != ContractSource.SCOPE && billingContractRepository.lockDedicatedInvoiceProjection(
                owner.contractId(), owner.billingCustomerId(), incoming.customerRef(), incoming.subscriptionRef()).isEmpty()) {
            throw reject("専用請求書の契約所有者を投影直前に再確認できません");
        }

        Instant eventInstant = Instant.ofEpochSecond(eventCreatedEpoch);
        Optional<BillingInvoiceEntity> existing = invoiceRepository.findByPspInvoiceRef(incoming.id());
        if (owner.source() != ContractSource.SCOPE && existing.filter(row ->
                !Objects.equals(row.getBillingCustomerId(), owner.billingCustomerId())
                    || !Objects.equals(row.getContractId(), owner.contractId())
                    || row.getScopeKind() != owner.scopeKind()
                    || !Objects.equals(row.getScopeId(), owner.scopeId())
                    || !Objects.equals(row.getOrganizationId(), owner.organizationId())
                    || !Objects.equals(row.getPspSubscriptionRef(), incoming.subscriptionRef())).isPresent()) {
            throw reject("保存済みの専用請求書の所有者が検証済みの契約と一致しません");
        }

        if (approvedCheckout && existing.filter(row ->
                !Objects.equals(row.getBillingCustomerId(), owner.billingCustomerId())
                    || row.getContractId() != null && !Objects.equals(row.getContractId(), owner.contractId())
                    || row.getScopeKind() != owner.scopeKind()
                    || !Objects.equals(row.getScopeId(), owner.scopeId())
                    || !Objects.equals(row.getOrganizationId(), owner.organizationId())
                    || row.getPspSubscriptionRef() != null && !Objects.equals(row.getPspSubscriptionRef(), incoming.subscriptionRef())
                    || !List.of("DRAFT", "OPEN", "PAID").contains(row.getStatus())).isPresent()) {
            throw new StripeWebhookRetryableException("保存済みの承認済み請求が検証済みの契約と一致しません");
        }

        ResolvedInvoice resolved = ResolvedInvoice.fromWebhook(incoming);
        if (existing.isPresent() && existing.get().getUpdatedAt() != null) {
            // API 取得時刻にも Stripe event.created と同じ秒精度で状態順序を適用する。
            Instant appliedAt = existing.get().getUpdatedAt().truncatedTo(ChronoUnit.SECONDS);
            if (appliedAt.isAfter(eventInstant) && !approvedCheckout) {
                log.info("F20.1 PR5: 投影より古い event のため適用しない（単調更新）: invoice={}, eventCreated={}",
                        incoming.id(), eventInstant);
                return new ProjectionResult(false, servicePeriodEnd(incoming));
            }
            if (appliedAt.equals(eventInstant)) {
                int diff = statusRank(mapStatus(incoming.status())) - statusRank(existing.get().getStatus());
                if (diff < 0) {
                    log.info("F20.1 PR5: 同一秒で状態が後退する event のため適用しない: invoice={}, eventCreated={}",
                            incoming.id(), eventInstant);
                    return new ProjectionResult(false, servicePeriodEnd(incoming));
                }
                if (diff == 0 && !approvedCheckout) {
                    resolved = authoritativeOnTie(incoming);
                }
            }
        }

        // 以降は「全明細が揃い、検証を通った invoice」だけを扱う。
        ResolvedInvoice completed = withCompleteLines(resolved, owner);
        final InvoiceView invoice = completeCampaignTax(completed.invoice(), owner);

        if (owner.source() != ContractSource.SCOPE && (!Objects.equals(incoming.id(), invoice.id())
                || !Objects.equals(incoming.customerRef(), invoice.customerRef())
                || !Objects.equals(incoming.subscriptionRef(), invoice.subscriptionRef()))) {
            throw reject("取得した専用顧客の請求書が検証済みの参照と一致しません");
        }

        // 差し替え後のヘッダも検証する（下の Javadoc「二重に走らせる理由」を参照）。
        validateHeader(invoice, owner, approvedCheckout);
        // 明細に依存する検査（税の裏付け・line 税込合計 == total）は、全明細が揃ってから行う。
        validateLines(invoice);
        Map<String, UUID> verifiedBands = resolveRetiredContractBands(invoice, owner);
        String incomingStatus = mapStatus(invoice.status());

        // 適用時刻と lifecycle の判定材料は「いま適用する検体の出どころ」で決める（下の Javadoc 参照）。
        Instant observedInstant = completed.fromApi() ? completed.retrievedAt() : eventInstant;
        final Instant appliedInstant = approvedCheckout
                ? existing.map(BillingInvoiceEntity::getUpdatedAt).filter(t -> t.isAfter(observedInstant)).orElse(observedInstant)
                : observedInstant;
        final String lifecycleEventType = completed.fromApi() ? null : eventType;

        BillingInvoiceEntity entity = existing.orElseGet(() -> BillingInvoiceEntity.builder()
                .pspInvoiceRef(invoice.id())
                .version(0L)
                .createdAt(appliedInstant)
                .build());

        entity.setBillingCustomerId(owner.billingCustomerId());
        entity.setContractId(owner.contractId());
        entity.setOrganizationId(owner.organizationId());
        entity.setScopeKind(owner.scopeKind());
        entity.setScopeId(owner.scopeId());
        entity.setPspSubscriptionRef(invoice.subscriptionRef());
        entity.setBillingReason(invoice.billingReason() == null ? "unspecified" : invoice.billingReason());
        entity.setStatus(incomingStatus);
        entity.setPeriodStart(toInstant(invoice.periodStartEpochSec()));
        entity.setPeriodEnd(toInstant(invoice.periodEndEpochSec()));
        entity.setCurrency(ALLOWED_CURRENCY);
        entity.setSubtotalAmount(invoice.subtotal());
        entity.setDiscountAmount(invoice.discount());
        entity.setTaxAmount(invoice.tax());
        entity.setTotalAmount(invoice.total());

        // F08.12 受け渡し（AC-40/41）: 発行者は運営、請求先は投影時点の snapshot。
        entity.setIssuerNameSnapshot(issuerName);
        entity.setBillingNameSnapshot(invoice.customerName());
        entity.setBillingEmailSnapshot(invoice.customerEmail());
        entity.setBillingAddressSnapshot(invoice.customerAddressJson());

        applyLifecycleTimestamps(entity, lifecycleEventType, invoice.status(), approvedCheckout ? eventInstant : appliedInstant);
        entity.setUpdatedAt(appliedInstant);

        BillingInvoiceEntity saved = invoiceRepository.saveAndFlush(entity);
        projectLines(saved, invoice, verifiedBands);
        return new ProjectionResult(incomingStatus.equals(mapStatus(incoming.status())), servicePeriodEnd(invoice));
    }

    /** 採用した請求書の状態と、専用契約の更新に使用できるサービス期間の終端。 */
    public record ProjectionResult(boolean eventStateApplied, Long servicePeriodEnd) { }

    private Long servicePeriodEnd(InvoiceView invoice) {
        if (!"subscription_cycle".equals(invoice.billingReason()) || !invoice.linesComplete()) {
            return null;
        }
        var ends = invoice.lines().stream().filter(line -> line.subscriptionItem() && !line.proration())
                .map(InvoiceLineView::periodEndEpochSec).distinct().toList();
        return ends.size() == 1 ? ends.getFirst() : null;
    }

    /** Basilは税率IDだけを通知する。確定済みキャンペーン購入の不変条件が一致した場合だけ名称・率を補う。 */
    private InvoiceView completeCampaignTax(InvoiceView invoice, BillingInvoiceOwner owner) {
        if (invoice.lines().size() != 1) return invoice;
        InvoiceLineView line = invoice.lines().getFirst();
        if (line.taxAmount() == 0 || line.taxRateBasisPoints() != null && line.taxName() != null) return invoice;
        var proof = campaignTaxSnapshot(invoice, owner);
        if (proof.isEmpty()) return invoice;
        JsonNode snapshot = proof.get();
        var completed = new InvoiceLineView(line.id(), line.description(), line.quantity(), line.amount(),
                line.discountAmount(), line.taxAmount(), line.taxInclusive(), line.proration(),
                line.taxRateBasisPoints() == null ? snapshot.path("taxBps").intValue() : line.taxRateBasisPoints(),
                line.taxName() == null ? snapshot.path("taxName").asText() : line.taxName(), line.priceRef(),
                line.periodStartEpochSec(), line.periodEndEpochSec(), line.comparableNumbersPresent(),
                line.subscriptionItem(), line.taxRateRef(), line.productRef());
        return new InvoiceView(invoice.id(), invoice.customerRef(), invoice.subscriptionRef(), invoice.status(),
                invoice.billingReason(), invoice.currency(), invoice.subtotal(), invoice.discount(), invoice.tax(),
                invoice.total(), invoice.periodStartEpochSec(), invoice.periodEndEpochSec(), invoice.customerName(),
                invoice.customerEmail(), invoice.customerAddressJson(), List.of(completed), true);
    }

    /** 生の税込額は書き換えず、完全な1明細とAPPLIED購入の所有者・税・商品・額を独立に照合する。 */
    private Optional<JsonNode> campaignTaxSnapshot(InvoiceView invoice, BillingInvoiceOwner owner) {
        if (owner == null || owner.contractId() == null || !invoice.lineListComplete() || invoice.lines().size() != 1) {
            return Optional.empty();
        }
        InvoiceLineView line = invoice.lines().getFirst();
        if (!line.comparableNumbersPresent() || line.quantity() == null
                || line.quantity().compareTo(BigDecimal.ONE) != 0 || line.proration()) return Optional.empty();
        if (resolveOwner(invoice).filter(owner::equals).isEmpty()) return Optional.empty();
        boolean renewal = invoice.subscriptionRef() != null;
        var purchase = renewal ? campaignPurchaseRepository.findByContractId(owner.contractId()).orElse(null)
                : campaignPurchaseRepository.findByStripeInvoiceId(invoice.id()).orElse(null);
        if (purchase == null || !"APPLIED".equals(purchase.getStatus())
                || !owner.contractId().equals(purchase.getContractId())
                || !owner.scopeKind().name().equals(purchase.getScopeKind())
                || !Objects.equals(owner.scopeId(), purchase.getScopeId())) return Optional.empty();
        if (renewal && !boundCampaignSubscription(invoice, owner, purchase)) return Optional.empty();
        try {
            var snapshot = objectMapper.readTree(purchase.getQuoteSnapshot());
            var terms = snapshot.path("terms");
            var expected = renewal ? renewalAmounts(invoice, line, snapshot) : snapshot.path("first");
            if (expected == null || !Objects.equals(invoice.customerRef(), snapshot.path("customer").asText(null))) {
                return Optional.empty();
            }
            String rate = terms.path("taxRate").asText(null);
            String name = snapshot.path("taxName").asText(null);
            if (rate == null || !rate.equals(line.taxRateRef()) || name == null || name.isBlank()
                    || line.productRef() == null || !line.productRef().equals(terms.path("product").asText(null))
                    || !snapshot.path("taxBps").isIntegralNumber() || !snapshot.path("taxBps").canConvertToInt()
                    || snapshot.path("taxBps").asInt(-1) < 0 || snapshot.path("taxBps").asInt() > MAX_TAX_BASIS_POINTS
                    || !terms.path("inclusive").isBoolean() || terms.path("inclusive").asBoolean() != line.taxInclusive()
                    || expected.path("base").asLong(-1) != invoice.subtotal()
                    || expected.path("discount").asLong(-1) != invoice.discount()
                    || expected.path("tax").asLong(-1) != invoice.tax()
                    || expected.path("total").asLong(-1) != invoice.total()
                    || invoice.currency() == null || !invoice.currency().equalsIgnoreCase(expected.path("currency").asText())
                    || line.amount() != invoice.subtotal() || line.discountAmount() != invoice.discount()
                    || line.taxAmount() != invoice.tax()
                    || line.taxInclusive() && expected.path("net").asLong(-1) != invoice.total() - invoice.tax()) {
                return Optional.empty();
            }
            return Optional.of(snapshot);
        } catch (JsonProcessingException | DateTimeParseException malformed) {
            throw reject("キャンペーン購入の税スナップショットを確認できないため投影しない");
        }
    }

    private boolean boundCampaignSubscription(InvoiceView invoice, BillingInvoiceOwner owner,
            CampaignPurchaseEntity purchase) {
        return purchase.getStripeScheduleId() != null
                && billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(invoice.subscriptionRef())
                        .filter(contract -> owner.contractId().equals(contract.getId())
                                && owner.billingCustomerId().equals(contract.getBillingCustomerId())
                                && invoice.customerRef().equals(contract.getPspCustomerRef())
                                && contract.getContractKind().name().equals(purchase.getProductKind())
                                && Objects.equals(purchase.getProductKey(), contract.getContractKind() == ContractKind.PLAN
                                        ? contract.getPlanKey() : contract.getFeatureKey()))
                        .isPresent();
    }

    /** Stripe の初回継続請求は請求書ヘッダの期間が同日になるため、対象月を購読明細の期間で照合する。 */
    private JsonNode renewalAmounts(InvoiceView invoice, InvoiceLineView line, JsonNode snapshot) {
        boolean firstRenewal = "subscription_create".equals(invoice.billingReason());
        if ((!firstRenewal && !"subscription_cycle".equals(invoice.billingReason())) || !line.subscriptionItem()
                || line.priceRef() == null || !line.priceRef().equals(snapshot.path("terms").path("price").asText(null))
                || line.periodStartEpochSec() == null || line.periodEndEpochSec() == null
                || !snapshot.path("renewal").isTextual() || !snapshot.path("normalRenewal").isTextual()) return null;
        Instant renewal = Instant.parse(snapshot.path("renewal").textValue());
        Instant normalRenewal = Instant.parse(snapshot.path("normalRenewal").textValue());
        Instant lineStart = Instant.ofEpochSecond(line.periodStartEpochSec());
        long months = java.time.temporal.ChronoUnit.MONTHS.between(renewal.atZone(CAMPAIGN_ZONE),
                lineStart.atZone(CAMPAIGN_ZONE));
        if (months < 0 || firstRenewal != (months == 0)
                || !renewal.atZone(CAMPAIGN_ZONE).plusMonths(months).toInstant().equals(lineStart)
                || lineStart.atZone(CAMPAIGN_ZONE).plusMonths(1).toEpochSecond() != line.periodEndEpochSec()) return null;
        return snapshot.path(lineStart.isBefore(normalRenewal) ? "next" : "nextRegular");
    }

    /**
     * {@code billing_invoice_lines} を UNIQUE(invoice_id, psp_line_ref) を鍵に<b>最新値へ揃える</b>（AC-14）。
     *
     * <p><b>なぜ「存在したら skip」ではないのか</b>: Stripe の請求書は draft → finalized の間に
     * 金額・税・説明・数量が変わりうる。{@code invoice.created} で積んだ行を後続の
     * {@code invoice.updated} / {@code invoice.finalized} で更新しないと、ヘッダ
     * （{@code billing_invoices} の subtotal / tax / total）だけが新しくなり、明細合計と
     * 食い違ったまま固定される。請求書 PDF（F08.12）はこの明細を正本にするため、
     * 誤った金額の請求書を出すことになる。</p>
     *
     * <p><b>単調更新との整合（AC-9）</b>: 「古いイベントを適用しない」判定は
     * {@link #project} が投影行の {@code updated_at} と {@code event.created} を比べて
     * 既に一箇所で行っており、古いイベントはここへ到達しない。すなわち本メソッドが走るのは
     * 「これまでに適用したどのイベントよりも新しい（または同時刻の）イベント」だけであり、
     * 明細をそのイベントの内容で置き換えても、確定済み請求書が古い値へ巻き戻ることはない。
     * 単調性の判定をヘッダと明細で二重に持たない（判定正本は 1 箇所）。</p>
     *
     * <p><b>消えた行は消す。ただし全明細を受け取ったときだけ</b>: draft 段階の line が finalized で
     * 取り下げられることがあり、残置すると明細合計とヘッダ total が一致しなくなる。そこで今回の
     * payload に無い行は削除する——が、これは payload が<b>請求書の全明細</b>であるときにしか
     * 正しくない。Stripe の invoice webhook に載る {@code lines.data} は件数上限で切られることがあり
     * （{@code lines.has_more=true}）、切られた頁を全明細と誤認して削除すると、載らなかった明細が
     * 恒久的に消え、F08.12 の請求書 PDF も欠けた明細で出る。
     * よって削除は {@link InvoiceView#linesComplete()} が true のときに限る（fail-safe）。</p>
     *
     * <p><b>完全性は呼び出し元が保証する</b>: {@link #project} は
     * {@link StripeInvoiceRetriever} で全明細を取り直してからここへ来るため、実運用でこの条件が
     * false になることはない（取得できなければ投影自体を見送る）。それでも条件を残すのは、
     * 将来この経路が増えたときに「不完全な payload で全置換する」誤りを構造で止めるためである。</p>
     */
    private void projectLines(BillingInvoiceEntity invoiceEntity, InvoiceView invoice, Map<String, UUID> verifiedBands) {
        Map<String, BillingInvoiceLineEntity> existingByRef = new LinkedHashMap<>();
        for (BillingInvoiceLineEntity row : invoiceLineRepository.findByInvoiceId(invoiceEntity.getId())) {
            existingByRef.put(row.getPspLineRef(), row);
        }

        List<BillingInvoiceLineEntity> toSave = new ArrayList<>();
        for (InvoiceLineView line : invoice.lines()) {
            long discount = line.discountAmount();
            long including;
            long excluding;
            if (line.taxInclusive()) {
                // Stripe の inclusive line: amount は税込。税抜は税額を差し引いて導く。
                including = line.amount() - discount;
                excluding = including - line.taxAmount();
            } else {
                // exclusive line: amount は税抜（割引前）。税込は割引後に税を足したもの。
                excluding = line.amount();
                including = line.amount() - discount + line.taxAmount();
            }

            BillingInvoiceLineEntity entity = existingByRef.remove(line.id());
            if (entity == null) {
                entity = BillingInvoiceLineEntity.builder()
                        .invoiceId(invoiceEntity.getId())
                        .pspLineRef(line.id())
                        .createdAt(Instant.now())
                        .build();
            }
            entity.setOrganizationId(invoiceEntity.getOrganizationId());
            if (!Objects.equals(entity.getStripePriceRef(), line.priceRef())) {
                entity.setPriceBandVersionId(null);
            }
            entity.setStripePriceRef(line.priceRef());
            if (verifiedBands.containsKey(line.id())) {
                entity.setPriceBandVersionId(verifiedBands.get(line.id()));
            }
            entity.setDescriptionSnapshot(line.description());
            entity.setQuantity(line.quantity());
            entity.setAmountExcludingTax(excluding);
            entity.setDiscountAmount(discount);
            entity.setTaxNameSnapshot(line.taxName());
            entity.setTaxRateBasisPoints(line.taxRateBasisPoints());
            entity.setTaxAmount(line.taxAmount());
            entity.setIncludedInPrice(line.taxInclusive());
            entity.setAmountIncludingTax(including);
            entity.setPeriodStart(toInstant(line.periodStartEpochSec()));
            entity.setPeriodEnd(toInstant(line.periodEndEpochSec()));
            toSave.add(entity);
        }

        // payload に現れなかった既存行（＝取り下げられた line）を落とす。
        // ただし payload が全明細だと確認できたときだけ。切られた頁を全明細と誤認して消すと、
        // 載らなかった明細が恒久的に失われる（後述の Javadoc 参照）。
        if (!existingByRef.isEmpty() && invoice.linesComplete()) {
            invoiceLineRepository.deleteAll(existingByRef.values());
        }
        if (!toSave.isEmpty()) {
            // flush して DB 制約違反をこの場で顕在化させる（握り潰さず呼び出し元の境界に伝える）。
            invoiceLineRepository.saveAllAndFlush(toSave);
        }
    }

    /**
     * 販売時の now selector を使わず、契約が保存した履歴 band を照合する。
     * 別 Price の行は予定変更や別商品の可能性があるため、この照合の対象にしない。
     * 日割り・割引・数量が1以外の行は、この flat price の照合では判定できない。
     */
    private Map<String, UUID> resolveRetiredContractBands(InvoiceView invoice, BillingInvoiceOwner owner) {
        if (!"subscription_cycle".equals(invoice.billingReason()) || owner.contractId() == null) {
            return Map.of();
        }
        List<InvoiceLineView> flatLines = invoice.lines().stream()
                .filter(line -> !line.proration() && line.discountAmount() == 0
                        && line.quantity().compareTo(BigDecimal.ONE) == 0)
                .toList();
        if (flatLines.isEmpty()) {
            return Map.of();
        }
        BillingContractEntity contract = billingContractRepository.findByIdAndDeletedAtIsNull(owner.contractId())
                .orElseThrow(() -> new IllegalStateException("請求に紐づく契約を解決できません: contract=" + owner.contractId()));
        if (contract.getPriceBandVersionId() == null
                || contract.getStatus() == ContractStatus.PENDING
                || contract.getStatus() == ContractStatus.PENDING_HANDOVER
                || contract.getScopeKind() != owner.scopeKind()
                || !Objects.equals(contract.getScopeId(), owner.scopeId())
                || !Objects.equals(contract.getPspSubscriptionRef(), invoice.subscriptionRef())) {
            return Map.of();
        }
        BillingPriceBandVersionEntity band = bandRepository.findByIdAndDeletedAtIsNull(contract.getPriceBandVersionId())
                .orElseThrow(() -> new IllegalStateException("契約の保存済み価格帯を解決できません: contract=" + contract.getId()));
        if (band.getStatus() != BillingPriceVersionStatus.RETIRED) {
            return Map.of();
        }
        if (band.getStripePriceRef() == null || band.getStripePriceRef().isBlank()) {
            throw new IllegalStateException("契約の保存済み価格帯にStripe Priceがありません: contract=" + contract.getId());
        }
        for (InvoiceLineView line : flatLines) {
            if ((line.subscriptionItem() || invoice.lines().size() == 1)
                    && (line.priceRef() == null || line.priceRef().isBlank())) {
                throw new IllegalStateException("継続請求のStripe Priceを確認できません: line=" + line.id());
            }
        }
        List<InvoiceLineView> candidates = flatLines.stream()
                .filter(line -> band.getStripePriceRef().equals(line.priceRef()))
                .toList();
        if (candidates.isEmpty()) {
            return Map.of();
        }
        BillingProductKind expectedKind = contract.getContractKind() == ContractKind.PLAN
                ? BillingProductKind.PLAN : BillingProductKind.ADDON;
        String expectedKey = contract.getContractKind() == ContractKind.PLAN
                ? contract.getPlanKey() : contract.getFeatureKey();
        if (band.getProductKind() != expectedKind || !Objects.equals(band.getProductKey(), expectedKey)
                || band.getScopeKind() != contract.getScopeKind() || !"JPY".equalsIgnoreCase(band.getCurrency())
                || contract.getPriceJpySnapshot() == null
                || !Objects.equals(contract.getPriceJpySnapshot().longValue(), band.getAmountIncludingTax())) {
            throw new IllegalStateException("契約の保存済み価格帯が契約と一致しません: contract=" + contract.getId());
        }
        Map<String, UUID> result = new LinkedHashMap<>();
        for (InvoiceLineView line : candidates) {
            boolean inclusive = band.getTaxBehavior() == BillingTaxBehavior.INCLUSIVE;
            long expectedAmount = inclusive ? band.getAmountIncludingTax() : band.getAmountExcludingTax();
            // taxNameSnapshot はアプリの税マスタ表示名、line.taxName は Stripe の表示名。
            // 名称には共通の正規化・同一性の契約がないため、税率・税額・税込方式を照合する。
            if (!line.comparableNumbersPresent() || band.getTaxBehavior() == null || line.taxInclusive() != inclusive
                    || line.amount() != expectedAmount || !Objects.equals(line.taxAmount(), band.getTaxAmount())
                    || !Objects.equals(line.taxRateBasisPoints(), band.getTaxRateBasisPoints())) {
                throw new IllegalStateException("契約の保存済み価格帯と請求明細の金額または税が一致しません: line=" + line.id());
            }
            result.put(line.id(), band.getId());
        }
        return result;
    }

    // ───────────── fail-closed 検証 ─────────────

    /**
     * 投影してよい検体かを永続化前に検査する。
     *
     * <p>ここを DB の CHECK 制約に任せてはならない。DB で落とすと「投影を試みてから失敗する」ことになり、
     * 同一イベントで一体に成立させるべき契約遷移まで巻き添えで巻き戻る（設計書 05 §8）。</p>
     */
    void validate(InvoiceView invoice) {
        validateHeader(invoice, null, false);
        validateLines(invoice);
    }

    /**
     * ヘッダ検査（通貨・符号・金額恒等式）。キャンペーン内税だけ完全明細と購入所有者も照合する。
     *
     * <p><b>二重に走らせる理由</b>: {@link #project} はこれを 2 回呼ぶ。1 回目は webhook が運んできた
     * {@code incoming} に対して、repository に一切触れる前に——これは「非 JPY は DB の CHECK 制約では
     * なく投影前の検証で拒否し、repository に触れない」（AC-34）を満たすためである。
     * 2 回目は、{@link StripeInvoiceRetriever} で差し替えたあとの<b>実際に保存する検体</b>に対して。
     * 差し替え後の検体は元 payload とは別物であり、1 回目の検証は何も保証しない。ここを省くと、
     * 取得結果が非 JPY・負数・ヘッダ金額恒等式違反であっても「元 payload が通ったから」という理由だけで
     * 永続化まで進み、クラスの fail-closed 契約が破れる。どちらか一方では足りず、両方が要る。</p>
     */
    private void validateHeader(InvoiceView invoice, BillingInvoiceOwner owner, boolean approvedCheckout) {
        if (invoice.currency() == null || !ALLOWED_CURRENCY.equalsIgnoreCase(invoice.currency())) {
            throw reject("非 JPY の invoice は投影しない: invoice=%s, currency=%s"
                    .formatted(invoice.id(), invoice.currency()));
        }
        if (invoice.subtotal() < 0 || invoice.discount() < 0 || invoice.tax() < 0 || invoice.total() < 0) {
            throw reject("金額が負の invoice は投影しない: invoice=%s".formatted(invoice.id()));
        }
        // 通常請求の恒等式は維持する。内税の例外は所有者と見積を確認したキャンペーン請求だけに限定する。
        boolean regularTotals = invoice.subtotal() - invoice.discount() + invoice.tax() == invoice.total();
        boolean campaignInclusive = !regularTotals && invoice.subtotal() - invoice.discount() == invoice.total()
                && invoice.total() >= invoice.tax() && invoice.lines().size() == 1
                && invoice.lines().getFirst().taxInclusive()
                && campaignTaxSnapshot(invoice, owner).isPresent();
        boolean approvedInclusive = approvedCheckout && invoice.subtotal() - invoice.discount() == invoice.total();
        if (!regularTotals && !campaignInclusive && !approvedInclusive) {
            throw reject(("金額恒等式が破れているため投影しない: invoice=%s, subtotal=%d, discount=%d, tax=%d, total=%d")
                    .formatted(invoice.id(), invoice.subtotal(), invoice.discount(), invoice.tax(), invoice.total()));
        }
    }

    /**
     * 明細に依存する検査。<b>全明細が揃ってから</b>呼ぶ。
     *
     * <p>{@code line の税込合計 == total} は、部分 payload（{@code lines.has_more=true}）では
     * 決して満たされない。Stripe は切られた頁でも {@code total} は請求書全体の値を返すためである。
     * したがってこの検査は {@link #withCompleteLines} を通した後にのみ意味を持つ。</p>
     */
    private void validateLines(InvoiceView invoice) {
        if (invoice.lines().isEmpty()) {
            throw reject("明細行の無い invoice は投影しない: invoice=%s".formatted(invoice.id()));
        }

        long lineIncludingSum = 0L;
        for (InvoiceLineView line : invoice.lines()) {
            if (line.id() == null || line.description() == null) {
                throw reject("line の識別子/名称が欠けているため投影しない: invoice=%s".formatted(invoice.id()));
            }
            // 上位変更の差額請求では、旧プランの未使用分が負額の日割り明細になる。
            boolean prorationCredit = "subscription_update".equals(invoice.billingReason())
                    && line.proration() && line.amount() < 0;
            if (line.discountAmount() < 0
                    || (prorationCredit ? line.discountAmount() != 0 || line.taxAmount() > 0
                            : line.amount() < 0 || line.taxAmount() < 0)) {
                throw reject("line の金額が負のため投影しない: invoice=%s, line=%s"
                        .formatted(invoice.id(), line.id()));
            }
            if (line.quantity() == null || line.quantity().compareTo(BigDecimal.ZERO) <= 0) {
                throw reject("line の数量が 0 以下のため投影しない: invoice=%s, line=%s"
                        .formatted(invoice.id(), line.id()));
            }
            Integer bp = line.taxRateBasisPoints();
            if (bp != null && (bp < 0 || bp > MAX_TAX_BASIS_POINTS)) {
                throw reject("税率が範囲外のため投影しない: invoice=%s, line=%s, basisPoints=%d"
                        .formatted(invoice.id(), line.id(), bp));
            }
            if (line.taxAmount() != 0 && (bp == null || line.taxName() == null)) {
                throw reject("税額があるのに税率/税名の裏付けが無いため投影しない: invoice=%s, line=%s"
                        .formatted(invoice.id(), line.id()));
            }
            lineIncludingSum += line.taxInclusive()
                    ? line.amount() - line.discountAmount()
                    : line.amount() - line.discountAmount() + line.taxAmount();
        }
        if (lineIncludingSum != invoice.total()) {
            throw reject("line の税込合計が invoice total と一致しないため投影しない: invoice=%s, lineSum=%d, total=%d"
                    .formatted(invoice.id(), lineIncludingSum, invoice.total()));
        }
    }

    private BillingInvoiceProjectionRejectedException reject(String message) {
        log.warn("F20.1 PR5 fail-closed: {}", message);
        return new BillingInvoiceProjectionRejectedException(message);
    }

    // ───────────── 補助 ─────────────

    private void applyLifecycleTimestamps(BillingInvoiceEntity entity, String eventType,
                                          String stripeStatus, Instant eventInstant) {
        String status = stripeStatus == null ? "" : stripeStatus;
        if (entity.getFinalizedAt() == null
                && ("invoice.finalized".equals(eventType) || !"draft".equals(status))) {
            entity.setFinalizedAt(eventInstant);
        }
        if (entity.getPaidAt() == null && ("invoice.paid".equals(eventType) || "paid".equals(status))) {
            entity.setPaidAt(eventInstant);
        }
        if (entity.getVoidedAt() == null && ("invoice.voided".equals(eventType) || "void".equals(status))) {
            entity.setVoidedAt(eventInstant);
        }
    }

    /**
     * 単調更新の判定正本（AC-9）— 補助である「同着の裁定」と「明細の完全化」。
     *
     * <p>基準は投影行の {@code updated_at}（＝直近に適用した event の発生時刻）。それより古ければ
     * 適用しない。<b>同一秒</b>は時刻では決められない——Stripe の {@code event.created} は秒精度で、
     * finalized と遅れて届いた draft が同じ秒を持ちうるためである。同一秒はまず
     * <b>請求書状態の順序</b>（DRAFT &lt; OPEN &lt; PAID/VOID/UNCOLLECTIBLE）で決め、後退する側を退ける。</p>
     *
     * <p><b>同一秒かつ同一状態</b>（例: 同じ秒に届いた 2 つの {@code invoice.updated}）は、
     * 時刻でも状態でも先後を決められない。ここで payload をそのまま信じると、古いほうが後に
     * 届いただけで金額・明細が巻き戻る。よって<b>どちらの payload も信じず</b>、
     * {@link StripeInvoiceRetriever} で「現在の Stripe 上の invoice」を取得してそれを正とする。
     * 取得できなければ確定させず投げる（fail-closed・Stripe の再送で再試行）。</p>
     *
     * <p><b>この経路が高頻度で走らない根拠</b>: 走る条件は「同一 invoice の 2 イベントが<b>同じ秒</b>に
     * 発生し、かつ<b>状態も同じ</b>」であり、通常のライフサイクル（created → finalized → paid）は
     * 状態が進むので rank で決着し、ここへ来ない。到達するのは同一秒に同一状態の更新が二重に起きた
     * ときだけで、1 請求書あたり多くとも数回、常態では 0 回である。したがって Stripe 呼び出しが
     * webhook 処理の定常コストになることはない。</p>
     */
    private ResolvedInvoice authoritativeOnTie(InvoiceView incoming) {
        Instant retrievedAt = Instant.now();
        return invoiceRetriever.retrieve(incoming.id())
                .map(fetched -> ResolvedInvoice.fromApi(fetched, retrievedAt))
                .orElseThrow(() -> new IllegalStateException(
                        "同一秒・同一状態の event が衝突したが Stripe から invoice を取得できず、"
                                + "どちらが新しいか決められないため投影しません: invoice=" + incoming.id()));
    }

    /**
     * 明細が全件揃った検体を返す（揃っていなければ Stripe から取り直す）。
     *
     * <p><b>なぜ必須か</b>: webhook の {@code lines.data} は件数上限で切られることがあり
     * （{@code lines.has_more=true}）、そのとき {@code subtotal/tax/total} は<b>請求書全体の値</b>の
     * ままである。したがって切られた明細だけでは {@link #validateLines} の
     * 「line の税込合計 == total」を決して満たさず、<b>明細が上限を超える請求書は一度も投影できない</b>
     * （fail-closed なのでデータは壊れないが、履歴に永久に出ず webhook は失敗し続ける）。
     * 全件を取りに行くのが唯一の解である。</p>
     *
     * <p>取得できない場合は投げる。部分 payload で代用すると明細が欠けた請求書が確定してしまう。</p>
     */
    private ResolvedInvoice withCompleteLines(ResolvedInvoice resolved, BillingInvoiceOwner owner) {
        InvoiceView incoming = resolved.invoice();
        if (incoming.linesComplete()) {
            return resolved;
        }
        if (incoming.lineListComplete() && owner.source() == ContractSource.SCOPE && owner.contractId() != null) {
            var purchase = incoming.subscriptionRef() == null
                    ? campaignPurchaseRepository.findByStripeInvoiceId(incoming.id())
                    : campaignPurchaseRepository.findByContractId(owner.contractId());
            if (purchase.isPresent()) {
                InvoiceView completed = completeCampaignTax(incoming, owner);
                if (!completed.linesComplete()) {
                    throw reject("キャンペーン購入の税率を保存済み見積から確認できません");
                }
                return new ResolvedInvoice(completed, resolved.fromApi(), resolved.retrievedAt());
            }
        }
        Instant retrievedAt = Instant.now();
        return invoiceRetriever.retrieve(resolved.invoice().id())
                .filter(InvoiceView::linesComplete)
                .map(fetched -> ResolvedInvoice.fromApi(fetched, retrievedAt))
                .orElseThrow(() -> new IllegalStateException(
                        "明細が件数上限で切られた payload に対し Stripe から全明細を取得できなかったため"
                                + "投影しません: invoice=" + resolved.invoice().id()));
    }

    /**
     * いま投影しようとしている検体と、その<b>出どころ</b>。
     *
     * <p><b>なぜ出どころを持ち回るのか</b>: Stripe から取り直した検体は「<b>取得時点の</b>請求書の姿」で
     * あって、webhook の {@code event.created} が指す過去の姿ではない。にもかかわらず
     * {@code updated_at}（単調更新の基準）へ元イベントの時刻を入れると、<b>基準そのものが嘘</b>になる。
     * 実際、{@code has_more=true} の古い {@code invoice.created} が遅延到着した場合、取得値は既に
     * PAID なのにそれを古い時刻で保存してしまい、あとから届く finalized が「より新しい」と判定されて
     * <b>PAID が OPEN へ巻き戻る</b>。同じ理由で lifecycle timestamp を元 {@code eventType}
     * （{@code invoice.created}）から導くのも誤りで、取得した検体の {@code status} から導く必要がある。</p>
     *
     * <p><b>不変条件</b>: 「API のスナップショットを適用した後は、それより古いスナップショットが
     * 上書きできない」。成り立つ理由は次の 2 点である。
     * (1) API 由来の適用では {@code updated_at} に<b>取得時刻</b>（{@code retrievedAt}）を入れる。
     * 取得時刻は、その時点までに Stripe 上で発生したあらゆる {@code event.created} より必ず後である
     * （イベントは発生してから配送されるため）。
     * (2) 単調更新の判定は {@code updated_at} と {@code event.created} の比較なので、(1) により
     * 「取得より前に発生したイベント」は例外なく古いと判定されて退けられる。
     * したがって、取得した姿より古い姿が後から上書きすることはない。
     * webhook 由来の適用は従来どおり {@code event.created} を使う（その検体はまさにその時刻の姿である）。</p>
     */
    private record ResolvedInvoice(InvoiceView invoice, boolean fromApi, Instant retrievedAt) {

        static ResolvedInvoice fromWebhook(InvoiceView invoice) {
            return new ResolvedInvoice(invoice, false, null);
        }

        static ResolvedInvoice fromApi(InvoiceView invoice, Instant retrievedAt) {
            return new ResolvedInvoice(invoice, true, retrievedAt);
        }
    }

    /**
     * 請求書状態の単調な順序。同一 {@code event.created} の順序付けにのみ使う。
     *
     * <p>DRAFT(0) → OPEN(1) → PAID / VOID / UNCOLLECTIBLE(2)。終端状態どうしは同順で、
     * 互いに退けない（同一秒に PAID と VOID の両方が来る検体は Stripe 側で起きない）。</p>
     */
    private static int statusRank(String status) {
        if (status == null) {
            return 0;
        }
        return switch (status) {
            case "DRAFT" -> 0;
            case "OPEN" -> 1;
            default -> 2;
        };
    }

    /** Stripe の invoice status を DDL の CHECK（DRAFT/OPEN/PAID/UNCOLLECTIBLE/VOID）へ写す。 */
    private String mapStatus(String stripeStatus) {
        if (stripeStatus == null) {
            throw reject("invoice status が無いため投影しない");
        }
        return switch (stripeStatus) {
            case "draft" -> "DRAFT";
            case "open" -> "OPEN";
            case "paid" -> "PAID";
            case "uncollectible" -> "UNCOLLECTIBLE";
            case "void" -> "VOID";
            default -> throw reject("未知の invoice status のため投影しない: " + stripeStatus);
        };
    }

    private static Instant toInstant(Long epochSec) {
        return epochSec == null ? null : Instant.ofEpochSecond(epochSec);
    }
}
