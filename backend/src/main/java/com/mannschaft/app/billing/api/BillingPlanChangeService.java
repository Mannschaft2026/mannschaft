package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.billing.BillingChangePreviewEntity;
import com.mannschaft.app.billing.BillingChangePreviewRepository;
import com.mannschaft.app.billing.BillingContractChangeEntity;
import com.mannschaft.app.billing.BillingContractChangeKind;
import com.mannschaft.app.billing.BillingContractChangeRepository;
import com.mannschaft.app.billing.BillingContractChangeStatus;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractOperationSagaService;
import com.mannschaft.app.billing.BillingContractOperationSagaService.OperationReservation;
import com.mannschaft.app.billing.BillingContractOperationSagaService.PreparedCustomerLink;
import com.mannschaft.app.billing.BillingContractOperationSagaService.ReserveCommand;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingOperationActorKind;
import com.mannschaft.app.billing.BillingOperationKind;
import com.mannschaft.app.billing.BillingPlanChangeGateway;
import com.mannschaft.app.billing.BillingPriceBandVersionEntity;
import com.mannschaft.app.billing.BillingPriceBandVersionRepository;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.ScopeMemberCountService;
import com.mannschaft.app.billing.api.BillingConflictException.BillingConflictDetails;
import com.mannschaft.app.billing.api.BillingConflictException.Reason;
import com.mannschaft.app.billing.api.dto.BillingContractChangeResponse;
import com.mannschaft.app.billing.api.dto.BillingPlanChangeRequest;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

/**
 * Billing Center PR6b-1 A群: preview の消費（AC-6〜12/AC-21）。
 *
 * <p><b>本クラスの担当範囲</b>: preview の一回消費 CAS・IDOR・4軸再照合・Saga への予約委譲までが
 * A群（AC-1〜24）の担当。予約後の Stripe 適用結果の反映（{@code applyPlanChange} の呼び出し自体は
 * AC-2 の逆写像として必要だが、{@code invoice.paid} 確定・原子性・冪等リプレイなど B群
 * （AC-25〜47）の精緻化は第7隊が引き継ぐ。</p>
 */
@Slf4j
@Service
public class BillingPlanChangeService {

    private final BillingChangePreviewRepository changePreviewRepository;
    private final BillingContractChangeRepository changeRepository;
    private final BillingContractRepository billingContractRepository;
    private final BillingPriceBandVersionRepository bandRepository;
    private final BillingAccessGuard billingAccessGuard;
    private final ScopeMemberCountService scopeMemberCountService;
    private final BillingContractOperationSagaService sagaService;
    private final BillingPlanChangeGateway planChangeGateway;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.mannschaft.app.billing.BillingManualPlanInvoicePreparationService manualPreparation;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.mannschaft.app.billing.BillingManualPlanInvoiceDispatchService manualDispatch;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;
    private final BillingPlanApprovalService approval;
    private final PaymentApprovalService approvals;
    /** AC-136/AC-138: change の作成・同期失敗を監査する（PR6a {@code BILLING_CANCEL_*} と同型）。 */
    private final AuditLogService auditLogService;

    /** {@code prepare}/{@code finalizeChange} を自己呼び出しせず独立トランザクションで走らせるための template。 */
    private final TransactionTemplate newTransactionTemplate;

    public BillingPlanChangeService(
            BillingChangePreviewRepository changePreviewRepository,
            BillingContractChangeRepository changeRepository,
            BillingContractRepository billingContractRepository,
            BillingPriceBandVersionRepository bandRepository,
            BillingAccessGuard billingAccessGuard,
            ScopeMemberCountService scopeMemberCountService,
            BillingContractOperationSagaService sagaService,
            BillingPlanChangeGateway planChangeGateway,
            ObjectMapper objectMapper,
            Clock clock,
            AuditLogService auditLogService,
            BillingPlanApprovalService approval, PaymentApprovalService approvals,
            PlatformTransactionManager transactionManager) {
        this.changePreviewRepository = changePreviewRepository;
        this.changeRepository = changeRepository;
        this.billingContractRepository = billingContractRepository;
        this.bandRepository = bandRepository;
        this.billingAccessGuard = billingAccessGuard;
        this.scopeMemberCountService = scopeMemberCountService;
        this.sagaService = sagaService;
        this.planChangeGateway = planChangeGateway;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.auditLogService = auditLogService;
        this.approval = approval;
        this.approvals = approvals;
        this.newTransactionTemplate = new TransactionTemplate(transactionManager);
        this.newTransactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 認可だけを先に済ませる（AC-124。PR6a {@code BillingContractCancelApplicationService#authorize}
     * と同一の流儀）。
     *
     * <p><b>冪等台帳より前に呼ばれることが本メソッドの存在理由</b>である。他スコープ／権限不足の
     * 要求で先に {@code BillingDurableIdempotencyService#begin} を呼ぶと、認可判定より前に
     * 台帳へ行を作ってしまい、以後その actor / key の組み合わせが塞がれる存在オラクルになる
     * （PR5 の実在欠陥と同型）。controller はこの戻り値を受け取らないと冪等処理へ進めない形にする。</p>
     *
     * @throws BusinessException scope 外なら 404、scope 内で権限不足なら 403
     */
    public ChangeAuthorization authorize(long actorId, UUID contractId) {
        loadManageable(actorId, contractId);
        return new ChangeAuthorization(contractId);
    }

    /** 認可が通ったことの証（controller が冪等台帳へ進むための通行手形）。 */
    public record ChangeAuthorization(UUID contractId) {
    }

    public BillingContractChangeResponse change(
            long actorId, UUID contractId, BillingPlanChangeRequest request,
            String idempotencyKey, String requestBody, PaymentApprovalActor paymentActor) {
        if (paymentActor == null || request.transactionId() == null) {
            throw new BusinessException(com.mannschaft.app.auth.PaymentApprovalErrorCode.REQUIRED);
        }
        // 指定カードでの課金・署名証跡・切替不能時の補償が揃うまで、旧 Subscription
        // 直接更新へフォールバックさせない。承認の消費と Stripe 副作用の前で停止する。
        requireApprovedCardInvoicePath();
        // 外部の Customer 接続処理より前にも、承認対象の正本と現在の権限を確認する。
        var confirmation = approval.resolve(paymentActor, contractId, request.previewId());
        var terms = confirmation.details();
        approvals.consume(request.transactionId(), confirmation.binding());
        // DB予約より前に、元と同じ按分時点で Stripe の請求明細を再見積もりする。
        var refreshed = planChangeGateway.previewPlanChange(new BillingPlanChangeGateway.PlanChangePreviewCommand(
                terms.subscription(), terms.stripePrice(), terms.members(), terms.prorationAt()));
        if (!matchesApprovedPreview(terms, refreshed)) {
            throw new BusinessException(com.mannschaft.app.auth.PaymentApprovalErrorCode.REQUIRED);
        }

        PreparationAttempt firstAttempt = newTransactionTemplate.execute(
                tx -> prepare(actorId, contractId, request, requestBody, null, true, paymentActor, false));
        Prepared prepared;
        if (firstAttempt.customerToPrepare() != null) {
            // 事前検証の tx を閉じてから顧客を解決し、次の tx で認可と preview を再検証する。
            PreparedCustomerLink customerLink = sagaService.prepareCustomerLink(firstAttempt.customerToPrepare());
            prepared = newTransactionTemplate.execute(
                    tx -> prepare(actorId, contractId, request, requestBody, customerLink, false, paymentActor, false).reservation());
        } else {
            prepared = firstAttempt.reservation();
        }

        // AC-136: change の作成（= upgrade 実行要求の受理）を監査する。予約 tx の commit 後
        // （PR6a の cancel と同じく、確定した DB の姿を追認する形で記録する）。
        audit(AuditEventType.BILLING_PLAN_CHANGE_REQUESTED, actorId, prepared.contract(), prepared.change(), null);

        sagaService.markCallingStripe(prepared.operationId());

        BillingPlanChangeGateway.PlanChangeApplyResult result;
        try {
            result = planChangeGateway.applyPlanChange(new BillingPlanChangeGateway.PlanChangeApplyCommand(
                    prepared.contract().getPspSubscriptionRef(), prepared.toBand().getStripePriceRef(),
                    prepared.memberCount(), prepared.operationId(),
                    BillingContractOperationSagaService.stripeIdempotencyKeyOf(prepared.operationId()),
                    BillingPlanChangeGateway.PRORATION_BEHAVIOR_ALWAYS_INVOICE,
                    BillingPlanChangeGateway.PAYMENT_BEHAVIOR_PENDING_IF_INCOMPLETE,
                    Map.of(BillingPlanChangeGateway.METADATA_OPERATION_ID_KEY, prepared.operationId().toString()),
                    // 見積り時と同じ基準日時で按分させる（利用者が承認した額で請求する）。
                    prepared.prorationAt()));
        } catch (RuntimeException e) {
            // 通信失敗は Stripe で変更済みかを確定できない。FAILED にして pointer を解放すると
            // 新しい操作で二重に請求され得るため、同じ operation と pointer を検疫へ残す。
            try {
                sagaService.quarantine(prepared.operationId(), "PLAN_CHANGE_OUTCOME_UNKNOWN");
            } catch (RuntimeException quarantineFailure) {
                e.addSuppressed(quarantineFailure);
            }
            audit(AuditEventType.BILLING_PLAN_CHANGE_FAILED, actorId, prepared.contract(), prepared.change(),
                    "STRIPE_OUTCOME_UNKNOWN");
            throw new BusinessException(EntitlementErrorCode.STRIPE_UNAVAILABLE, e);
        }

        BillingPlanChangeGateway.PlanChangeApplyResult finalResult = result;
        return newTransactionTemplate.execute(tx -> finalizeChange(prepared.changeId(), finalResult));
    }

    /** 検分専用。公開入口は別途停止したまま。0円および未完成条件は起票しない。 */
    BillingContractChangeResponse changeWithManualInvoice(long actorId, UUID contractId, BillingPlanChangeRequest request,
            String idempotencyKey, String requestBody, PaymentApprovalActor actor) {
        com.mannschaft.app.common.transaction.NonTransactionalEntryGuard.assertNoActiveTransaction();
        if (actor == null || actor.userId() != actorId || request.transactionId() == null || manualPreparation == null || manualDispatch == null
                || entityManager == null) throw new BusinessException(com.mannschaft.app.auth.PaymentApprovalErrorCode.REQUIRED);
        var confirmation = approval.resolve(actor, contractId, request.previewId());
        var approved = confirmation.details();
        if (approved.initialAmount() <= 0) throw new BusinessException(EntitlementErrorCode.STRIPE_UNAVAILABLE);
        approvals.consume(request.transactionId(), confirmation.binding());
        var refreshed = planChangeGateway.previewPlanChange(new BillingPlanChangeGateway.PlanChangePreviewCommand(
                approved.subscription(), approved.stripePrice(), approved.members(), approved.prorationAt()));
        if (!matchesApprovedPreview(approved, refreshed)) throw new BusinessException(com.mannschaft.app.auth.PaymentApprovalErrorCode.REQUIRED);
        PreparationAttempt first = newTransactionTemplate.execute(
                tx -> prepare(actorId, contractId, request, requestBody, null, true, actor, true));
        Prepared prepared;
        if (first.customerToPrepare() != null) {
            PreparedCustomerLink link = sagaService.prepareCustomerLink(first.customerToPrepare());
            prepared = newTransactionTemplate.execute(tx -> prepare(actorId, contractId, request, requestBody, link, false, actor, true).reservation());
        } else prepared = first.reservation();
        var saved = approval.requireApprovedDetails(prepared.changeId());
        String approvedSeal = detailsSeal(approved);
        if (!approved.equals(saved) || !approvedSeal.equals(detailsSeal(saved))) {
            throw new BusinessException(com.mannschaft.app.auth.PaymentApprovalErrorCode.REQUIRED);
        }
        var terms = new com.mannschaft.app.payment.stripe.StripePaymentProvider.ManualPlanInvoiceTerms(
                prepared.operationId().toString(), contractId.toString(), saved.stripeCustomer(), saved.subscription(),
                saved.paymentMethod(), saved.currency(), saved.initialAmount(), saved.amountExcludingTax(), saved.taxAmount(), saved.lines());
        sagaService.markCallingStripe(prepared.operationId());
        try {
            var invoice = manualPreparation.prepare(actorId, request.transactionId(), approvedSeal, terms);
            newTransactionTemplate.executeWithoutResult(tx -> bindManualInvoice(prepared, invoice.invoiceRef(), saved));
            manualDispatch.send(actorId, request.transactionId(), approvedSeal, terms, invoice);
        } catch (RuntimeException e) {
            // Stripe の結果不明や永続化失敗では pointer を保持し、同じ試行の照合を待つ。
            try { sagaService.quarantine(prepared.operationId(), "MANUAL_PLAN_OUTCOME_UNKNOWN"); }
            catch (RuntimeException quarantineFailure) { e.addSuppressed(quarantineFailure); }
            throw e;
        }
        var current = changeRepository.findByIdAndDeletedAtIsNull(prepared.changeId())
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT));
        return new BillingContractChangeResponse(current.getId(), current.getStatus(), current.getEffectiveAt());
    }

    private String detailsSeal(BillingPlanApprovalService.Details details) {
        try { return sha256(objectMapper.writeValueAsString(details)); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException("承認内容を検証できません", e); }
    }

    /** operation → contract → change の順でロックし、同一 Invoice だけを一度保存する。 */
    private void bindManualInvoice(Prepared prepared, String invoiceRef, BillingPlanApprovalService.Details saved) {
        if (invoiceRef == null || invoiceRef.isBlank()) throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
        var operation = entityManager.find(com.mannschaft.app.billing.BillingContractOperationEntity.class,
                prepared.operationId(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (operation == null || operation.getDeletedAt() != null || !operation.isManualPlanInvoice()
                || operation.getStatus() != com.mannschaft.app.billing.BillingOperationStatus.CALLING_STRIPE
                || !java.util.Objects.equals(operation.getContractId(), prepared.contract().getId())) {
            throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
        }
        var contract = entityManager.find(BillingContractEntity.class, prepared.contract().getId(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        var change = entityManager.find(BillingContractChangeEntity.class, prepared.changeId(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (contract == null || contract.getDeletedAt() != null || contract.getStatus() != com.mannschaft.app.billing.ContractStatus.ACTIVE
                || contract.getCancelledAt() != null || !java.util.Objects.equals(contract.getPspCustomerRef(), saved.stripeCustomer())
                || !java.util.Objects.equals(contract.getPspSubscriptionRef(), saved.subscription())
                || change == null || change.getDeletedAt() != null
                || !java.util.Objects.equals(change.getOperationId(), prepared.operationId())
                || !java.util.Objects.equals(change.getContractId(), contract.getId())
                || change.getStatus() != BillingContractChangeStatus.PENDING_PAYMENT
                || (change.getStripeInvoiceRef() != null && !change.getStripeInvoiceRef().equals(invoiceRef))) {
            throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
        }
        if (change.getStripeInvoiceRef() == null) { change.setStripeInvoiceRef(invoiceRef); changeRepository.saveAndFlush(change); }
    }

    private static void requireApprovedCardInvoicePath() {
        // 2A の手動 invoice と失敗補償はまだ正規経路に接続されていない。
        throw new BusinessException(EntitlementErrorCode.STRIPE_UNAVAILABLE);
    }

    /** Stripe の再見積りは承認時の金額・期間・明細と全て一致する必要がある。 */
    static boolean matchesApprovedPreview(BillingPlanApprovalService.Details terms,
                                          BillingPlanChangeGateway.PlanChangeQuote refreshed) {
        return refreshed != null && refreshed.currency() != null && terms.currency().equalsIgnoreCase(refreshed.currency())
                && terms.initialAmount() == refreshed.amountDueNow()
                && terms.amountExcludingTax() == refreshed.amountExcludingTax() && terms.taxAmount() == refreshed.taxAmount()
                && java.util.Objects.equals(terms.invoiceTaxName(), refreshed.taxName())
                && java.util.Objects.equals(terms.invoiceTaxRate(), refreshed.taxRateBasisPoints())
                // Stripe の preview invoice 最上位 period_end は照会時刻で変わるため、
                // 不変の明細別 period を lines の等価比較で照合する。
                && java.util.Objects.equals(terms.prorationAt(), refreshed.prorationAt())
                && java.util.Objects.equals(terms.lines(), refreshed.lines())
                && java.util.Objects.equals(terms.nextInvoice(), refreshed.nextInvoice());
    }

    // ============================================================
    // 予約（preview 消費 + Saga reserve + change 行の起票）
    // ============================================================

    /**
     * 予約 tx の成果。
     *
     * @param operationId  PR6a Saga の operationId
     * @param changeId     作成した change 行の ID
     * @param contract     対象契約
     * @param change       作成した change 行
     * @param toBand       変更後 band
     * @param memberCount  人数
     * @param prorationAt  消費した preview の按分基準日時（Stripe へ {@code proration_date} として戻す）
     */
    private record Prepared(UUID operationId, UUID changeId, BillingContractEntity contract,
                            BillingContractChangeEntity change,
                            BillingPriceBandVersionEntity toBand, int memberCount,
                            Instant prorationAt) {
    }

    private record PreparationAttempt(Prepared reservation, PreparedCustomerLink customerToPrepare) {
    }

    private PreparationAttempt prepare(long actorId, UUID contractId, BillingPlanChangeRequest request,
                                       String requestBody, PreparedCustomerLink customerLink,
                                       boolean canPrepareCustomerOutsideTransaction, PaymentApprovalActor paymentActor, boolean manualInvoice) {
        BillingChangePreviewEntity preview = changePreviewRepository
                .findByIdAndContractIdAndDeletedAtIsNull(request.previewId(), contractId)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        // AC-11: 同一スコープでも別 actor の preview は 404（存在オラクルを残さない）。
        if (!preview.getActorId().equals(actorId)) {
            throw new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND);
        }

        Instant now = clock.instant();
        // AC-6/AC-9: 半開区間。既に消費済みでも同じコードで畳む。
        if (preview.getConsumedAt() != null || !preview.getExpiresAt().isAfter(now)) {
            throw new BillingConflictException(EntitlementErrorCode.PREVIEW_EXPIRED,
                    new BillingConflictDetails(Reason.PREVIEW_EXPIRED, null, preview.getId()));
        }

        BillingContractEntity contract = loadManageable(actorId, contractId);

        // AC-12: preview 発行時点の契約 version と現在の contract version の突合（提示された
        // request.version() ではなく、preview に焼き込んだ値と現在の DB の値を比べる。
        // 直前に client が取り直した version をそのまま渡す攻撃では CAS が無意味になるため）。
        if (!preview.getContractVersion().equals(contract.getVersion())) {
            throw BillingPlanChangePreviewService.conflict(Reason.CHANGE_CONFLICT, null);
        }

        int memberCount = scopeMemberCountService.countActiveMembers(
                contract.getScopeKind(), contract.getScopeId());
        // AC-14: 人数の再照合。
        if (!java.util.Objects.equals(preview.getMemberCount(), memberCount)) {
            throw BillingPlanChangePreviewService.conflict(Reason.CHANGE_CONFLICT, null);
        }

        // AC-16: 期間（current_period_end）の再照合。
        Instant currentPeriodEndInstant = contract.getCurrentPeriodEnd() == null
                ? null : contract.getCurrentPeriodEnd().atZone(clock.getZone()).toInstant();
        if (!java.util.Objects.equals(preview.getPeriodEnd(), currentPeriodEndInstant)) {
            throw BillingPlanChangePreviewService.conflict(Reason.CHANGE_CONFLICT, null);
        }

        // AC-20/AC-21: target band の現況を再確認する（RETIRED 化・削除・Price ref 消失）。
        BillingPriceBandVersionEntity toBand = bandRepository
                .findByIdAndDeletedAtIsNull(preview.getToPriceBandVersionId())
                .filter(band -> band.getStatus() == BillingPriceVersionStatus.ACTIVE)
                .filter(band -> band.getStripePriceRef() != null && !band.getStripePriceRef().isBlank())
                .orElseThrow(() -> BillingPlanChangePreviewService.conflict(Reason.CHANGE_CONFLICT, null));

        // AC-13/AC-15: 価格・税率の再照合（preview 発行時点の snapshot と現在の band を突合）。
        validateAmountUnchanged(preview, toBand);
        validateTaxUnchanged(preview, toBand);

        BillingPriceBandVersionEntity fromBand = bandRepository
                .findByIdAndDeletedAtIsNull(preview.getFromPriceBandVersionId())
                .orElseThrow(() -> BillingPlanChangePreviewService.conflict(Reason.CHANGE_CONFLICT, null));

        if (canPrepareCustomerOutsideTransaction && contract.getBillingCustomerId() == null) {
            sagaService.requireNoActiveOperation(contractId);
            if (request.version() != null && !request.version().equals(contract.getVersion())) {
                throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
            }
            // preview 消費・予約・change 起票は顧客解決後の同じ tx に残す。
            return new PreparationAttempt(null, sagaService.captureCustomerLink(contract.getId(), contract.getScopeKind(), contract.getScopeId(),
                                contract.getOrganizationId(), contract.getPspCustomerRef()));
        }

        // 消費した承認が、再ロック後も同じ取引に対応することを確認する。
        var approved = approval.resolve(paymentActor, contractId, request.previewId());
        approvals.requireConsumed(request.transactionId(), approved.binding());

        // AC-7/AC-8: 一回消費の CAS（実 DB の並行実行に対する唯一の防波堤）。
        int updated = changePreviewRepository.consumeIfValid(preview.getId(), now, preview.getVersion());
        if (updated == 0) {
            throw new BillingConflictException(EntitlementErrorCode.PREVIEW_EXPIRED,
                    new BillingConflictDetails(Reason.PREVIEW_EXPIRED, null, preview.getId()));
        }

        String requestHash = sha256(requestBody);
        OperationReservation reservation = sagaService.reserve(new ReserveCommand(
                contractId, BillingOperationKind.PLAN_CHANGE, request.version(),
                BillingOperationActorKind.USER, actorId, requestHash, manualInvoice), customerLink);

        BillingContractChangeEntity change = BillingContractChangeEntity.builder()
                .operationId(reservation.operationId())
                .contractId(contractId)
                .billingCustomerId(contract.getBillingCustomerId())
                .organizationId(contract.getOrganizationId())
                .kind(BillingContractChangeKind.UPGRADE)
                .status(BillingContractChangeStatus.PENDING_PAYMENT)
                .fromPlanKey(contract.getPlanKey())
                .toPlanKey(preview.getProductKey())
                .fromPriceBandVersionId(fromBand.getId())
                .toPriceBandVersionId(toBand.getId())
                .fromAmountIncludingTax(fromBand.getAmountIncludingTax())
                .toAmountIncludingTax(toBand.getAmountIncludingTax())
                .stripeSubscriptionRef(contract.getPspSubscriptionRef())
                .effectiveAt(now)
                .idempotencyKey(reservation.operationId().toString())
                .requestHash(requestHash)
                .version(0L)
                .createdBy(actorId)
                .build();
        changeRepository.saveAndFlush(change);
        approval.record(paymentActor, request.transactionId(), preview.getId(), contractId, change.getId(), approved.details());

        // 見積り時に Stripe へ渡した按分基準日時をそのまま持ち回る（再計算しない）。
        Prepared prepared = new Prepared(reservation.operationId(), change.getId(), contract, change, toBand,
                memberCount, preview.getProrationAt());
        return new PreparationAttempt(prepared, null);
    }

    // ============================================================
    // Stripe 適用結果の反映（AC-32〜35 の走りだけ。厳密な原子性は第7隊）
    // ============================================================

    private BillingContractChangeResponse finalizeChange(
            UUID changeId, BillingPlanChangeGateway.PlanChangeApplyResult result) {
        BillingContractChangeEntity change = changeRepository.findByIdAndDeletedAtIsNull(changeId)
                .orElseThrow(() -> new IllegalStateException("change が見つからない: " + changeId));

        // AC-35: Stripe への同期呼び出しの最中に invoice.paid webhook が先着し、既に APPLIED/FAILED へ
        // 確定していることがある。API は現状を読むだけで、webhook の確定を PENDING_PAYMENT へ
        // 巻き戻してはならない（確定の主体は webhook 側・E6'）。
        if (change.getStatus() == BillingContractChangeStatus.PENDING_PAYMENT
                || change.getStatus() == BillingContractChangeStatus.REQUIRES_ACTION) {
            change.setStripeInvoiceRef(result.invoiceRef());
            if (result.pendingUpdatePresent()) {
                change.setStatus(BillingContractChangeStatus.REQUIRES_ACTION);
                change.setPendingUpdateExpiresAt(result.pendingUpdateExpiresAt());
                change.setPendingUpdateTargetSnapshot(result.pendingUpdateTargetSnapshot());
                change.setExpiresAt(result.pendingUpdateExpiresAt());
            } else {
                // E6': 同期成功でも invoice.paid を待つ（第9隊の webhook が APPLIED へ確定させる）。
                change.setStatus(BillingContractChangeStatus.PENDING_PAYMENT);
            }
            changeRepository.save(change);
        }
        return new BillingContractChangeResponse(change.getId(), change.getStatus(), change.getEffectiveAt());
    }

    // ============================================================
    // 再照合ヘルパ
    // ============================================================

    private void validateAmountUnchanged(BillingChangePreviewEntity preview, BillingPriceBandVersionEntity toBand) {
        JsonNode amount = readJson(preview.getAmountSnapshot());
        long snapshotAmount = amount.path("toAmountIncludingTax").asLong(Long.MIN_VALUE);
        if (snapshotAmount != toBand.getAmountIncludingTax()) {
            throw BillingPlanChangePreviewService.conflict(Reason.CHANGE_CONFLICT, null);
        }
    }

    private void validateTaxUnchanged(BillingChangePreviewEntity preview, BillingPriceBandVersionEntity toBand) {
        JsonNode tax = readJson(preview.getTaxSnapshot());
        int snapshotRate = tax.path("taxRateBasisPoints").asInt(Integer.MIN_VALUE);
        if (snapshotRate != toBand.getTaxRateBasisPoints()) {
            throw BillingPlanChangePreviewService.conflict(Reason.CHANGE_CONFLICT, null);
        }
    }

    private JsonNode readJson(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException("failed to parse billing preview snapshot", e);
        }
    }

    private BillingContractEntity loadManageable(long actorId, UUID contractId) {
        BillingContractEntity contract = billingContractRepository.findByIdAndDeletedAtIsNull(contractId)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        if (billingAccessGuard.canManageByActorId(actorId, contract.getScopeKind(), contract.getScopeId())) {
            return contract;
        }
        throw billingAccessGuard.isScopeMember(actorId, contract.getScopeKind(), contract.getScopeId())
                ? new BusinessException(EntitlementErrorCode.SCOPE_FORBIDDEN)
                : new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND);
    }

    /**
     * 監査を1件記録する（AC-136/AC-138）。
     *
     * <p>metadata に載せるのは <b>scopeKind / scopeId / contractId / changeId / fromPlanKey /
     * toPlanKey / errorCode</b> だけである。Stripe の raw payload・clientSecret・カード情報・住所は
     * 一切載せない（AC-139・{@code BillingContractCancelApplicationService#audit} と同型）。</p>
     */
    private void audit(AuditEventType eventType, long actorId, BillingContractEntity contract,
                       BillingContractChangeEntity change, String errorCode) {
        EntitlementScopeKind scopeKind = contract.getScopeKind();
        Long scopeId = contract.getScopeId();
        StringBuilder metadata = new StringBuilder()
                .append("{\"scopeKind\":\"").append(scopeKind.name())
                .append("\",\"scopeId\":").append(scopeId)
                .append(",\"contractId\":\"").append(contract.getId()).append('"')
                .append(",\"changeId\":\"").append(change.getId()).append('"')
                .append(",\"fromPlanKey\":\"").append(change.getFromPlanKey()).append('"')
                .append(",\"toPlanKey\":\"").append(change.getToPlanKey()).append('"');
        if (errorCode != null) {
            metadata.append(",\"errorCode\":\"").append(errorCode).append('"');
        }
        metadata.append('}');
        auditLogService.record(eventType.name(), actorId, null,
                scopeKind == EntitlementScopeKind.TEAM ? scopeId : null,
                scopeKind == EntitlementScopeKind.ORG ? scopeId : null,
                null, null, null, metadata.toString());
    }

    private String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
