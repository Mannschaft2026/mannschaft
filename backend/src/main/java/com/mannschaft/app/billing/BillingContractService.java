package com.mannschaft.app.billing;

import com.mannschaft.app.billing.BillingContractOperationSagaService.PreparedCustomerLink;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * F20.1: 契約サービス（作成/解約/変更・設計書 02 §3・01 §3.1.1 / §4）。
 *
 * <p><b>アクティブ契約の一意性</b>は {@code active_contract_pointers.uk_acp_slot} の DB UNIQUE で物理担保する
 * （H-1・TOCTOU 二重契約を閉じる）。並行 2 リクエストの一方は {@link DataIntegrityViolationException} →
 * {@code CONTRACT_ALREADY_ACTIVE}（409・AC-28/30）。契約履歴は {@code billing_contracts} に append-only で残す。</p>
 *
 * <p><b>原子性</b>: 解約は「契約 CANCELLED ＋ pointer 物理 DELETE ＋ 由来 entitlements 全 revoke」を単一
 * トランザクションで行う（宙ぶらりんの権利を残さない・AC-20）。プラン変更は「旧 revoke ＋ 新発行 ＋ pointer 付け替え」
 * を単一トランザクションで行う（AC-19）。</p>
 *
 * <p><b>キャッシュ整合</b>: 発行/取消した feature_key 集合を {@link EntitlementCacheEvictor} で個別 evict する
 * （設計書 02 §8・AC-16）。evict はトランザクション書き込み確定後のフローで呼ぶ。</p>
 *
 * <p><b>スコープ所有権</b>: 契約の解約/変更は {@code contractId} → 所属スコープを解決し、パスのスコープと
 * 一致検証する（不一致は {@code CONTRACT_NOT_FOUND} 404 秘匿・IDOR・03 §2）。作成時の scopeId 所有権
 * （ADMIN又は明示委譲DEPUTYか）は public 入口の {@code @PreAuthorize} を一次防御とし、本サービスの書込
 * トランザクション内でも操作者行ロック後に再確認する。本サービスは受領した scope を信頼せず、子リソース系は
 * 必ず一致検証で二重防御する。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class BillingContractService {

    private final BillingContractRepository billingContractRepository;
    private final ActiveContractPointerRepository activeContractPointerRepository;
    private final EntitlementRepository entitlementRepository;
    private final PlanRepository planRepository;
    private final PlanFeatureRepository planFeatureRepository;
    private final FeatureCatalogRepository featureCatalogRepository;
    private final ScopeMemberCountService scopeMemberCountService;
    private final EntitlementCacheEvictor cacheEvictor;
    private final Clock clock;
    /** F20.1 実決済（D-3）: 有償解約の期末解約予約に用いる決済ゲートウェイ（自社受取サブスク）。 */
    private final BillingPaymentGateway billingPaymentGateway;
    /** F20.1 実決済（AC-44）: changePlan の変更先プラン価格解決（有償なら 409 拒否）。 */
    private final BillingPriceResolver billingPriceResolver;
    /**
     * F20.3 設計判断①: entitlements 発行の共有サービス（PLAN/ADDON/BETA_GRANT 共通）。
     * 元 private {@code issueEntitlements} の INSERT ロジックを本サービスへ抽出した（挙動不変）。
     */
    private final EntitlementIssuanceService entitlementIssuanceService;
    /** 課金権限解除と契約変更予約を操作者行ロックで直列化する。 */
    private final BillingOperationAuthorizer billingOperationAuthorizer;

    /**
     * Billing Center PR6a: 契約操作 Saga（{@code billing_contract_operations}）。
     *
     * <p>旧経路（{@link #cancelContract} / {@link #changePlan}）は pointer を尊重して 409 を返し
     * （AC-20/21）、SYSTEM 経路（purge / {@code customer.subscription.deleted}）は検疫を貫通しつつ
     * 非終端 operation を同一トランザクションで終端化してから pointer を解放する（D3・AC-16/17）。</p>
     */
    private final BillingContractOperationSagaService billingContractOperationSagaService;

    /**
     * 価格解決（{@link BillingPriceSelector} は PRIMARY を別 TX で読む）を書き込み TX の<b>外</b>で済ませるため、
     * 書き込み部分だけを {@link TransactionTemplate} で明示的に囲む。外側 TX を持ったまま価格を読むと、
     * 1 リクエストが接続を 2 本（外側 TX ＋ 読み取りの REQUIRES_NEW）同時に握りプール枯渇で詰まる。
     */
    private final PlatformTransactionManager transactionManager;
    private final EntityManager entityManager;

    /**
     * 契約変更操作の結果（API 層 DTO 組み立て用・付与/取消 feature_key 集合を含む）。
     *
     * <p>F20.1 実決済（D-3/D-4）: {@code checkoutUrl}（決済フローの Checkout URL・無償/解約は null）と
     * {@code currentPeriodEnd}（有償解約の利用可能期限）を追加。</p>
     */
    public record ContractResult(
            UUID contractId,
            EntitlementScopeKind scopeKind,
            Long scopeId,
            ContractKind contractKind,
            String planKey,
            String featureKey,
            ContractStatus status,
            Integer memberCountSnapshot,
            Short bandNoSnapshot,
            Integer priceJpySnapshot,
            LocalDateTime contractedAt,
            LocalDateTime currentPeriodEnd,
            String checkoutUrl,
            List<String> grantedFeatureKeys,
            List<String> revokedFeatureKeys) {
    }

    /**
     * 柱③-B: payer 起点で検出した引継対象契約（§1.2 の検出漏れを塞ぐクエリの返り値）。
     *
     * <p>D-1（API 境界）によりサービス API はエンティティを露出できないため、
     * PR-3 の退会ハンドラ（{@code cancelAllForPayerOnWithdrawal}）が期末解約を発行するのに必要な
     * 項目だけを持つ値オブジェクトとして返す。{@code pspSubscriptionRef} は §5.1 の絞り込みにより
     * 非 null が保証される。</p>
     *
     * <p><b>{@code currentPeriodEnd} を含めない理由</b>: 期末解約は Stripe 側で
     * {@code cancel_at_period_end=true} を立てる操作であり、期末の日時値そのものを呼び出し側が
     * 持つ必要がない（Stripe が保持する実物の期末が権威である）。ローカルの
     * {@code current_period_end} は §5.1 の絞り込み条件としてのみ用いる。</p>
     */
    public record HandoverTargetContract(
            UUID contractId,
            EntitlementScopeKind scopeKind,
            Long scopeId,
            ContractStatus status,
            String pspSubscriptionRef) {
    }

    // ============================================================
    // 作成（PLAN / ADDON）
    // ============================================================

    /**
     * PLAN/ADDON 契約を作成する（設計書 02 §3.1）。
     *
     * @param scopeKind      USER / TEAM / ORG
     * @param scopeId        users.id / teams.id / organizations.id
     * @param organizationId テナント（ORG=scope_id 自身 / TEAM=主所属組織 / USER=NULL・呼び出し側で解決）
     * @param contractKind   PLAN / ADDON
     * @param planKey        PLAN 時必須
     * @param featureKey     ADDON 時必須
     * @param operatorUserId 契約操作者（監査用・論理参照）
     * @return 付与された feature_key 集合を含む結果
     */
    public ContractResult createContract(
            EntitlementScopeKind scopeKind, Long scopeId, Long organizationId,
            ContractKind contractKind, String planKey, String featureKey, Long operatorUserId) {

        // 認可を価格解決より先に評価する（未認可の呼び出しに価格 SQL・存在情報を出さない）。接続は短い TX の終了で返す。
        writeTransaction().executeWithoutResult(status ->
                billingOperationAuthorizer.requireCanManage(operatorUserId, scopeKind, scopeId));
        // 価格解決は書き込み TX の外で先に済ませる（接続 2 本同時保持の回避）。失敗は TX 内の元の位置で再送出する。
        PlanPricing pricing = contractKind == ContractKind.PLAN
                ? preparePlanPricing(planKey, scopeKind, scopeId, PricingMode.PRICE) : null;
        return saleTransaction().execute(status -> {
            billingOperationAuthorizer.requireCanManage(operatorUserId, scopeKind, scopeId);
            return createContractInternal(scopeKind, scopeId, organizationId,
                    contractKind, planKey, featureKey, operatorUserId, true, pricing);
        });
    }

    /** SYSTEM_ADMIN専用入口。Controller側のSYSTEM_ADMIN認可を経た手動付与だけが利用する。 */
    public ContractResult createContractBySystemAdmin(
            EntitlementScopeKind scopeKind, Long scopeId, Long organizationId,
            ContractKind contractKind, String planKey, String featureKey, Long operatorUserId) {
        PlanPricing pricing = contractKind == ContractKind.PLAN
                ? preparePlanPricing(planKey, scopeKind, scopeId, PricingMode.GRANT_BAND) : null;
        return saleTransaction().execute(status -> createContractInternal(scopeKind, scopeId, organizationId,
                contractKind, planKey, featureKey, operatorUserId, false, pricing));
    }

    private ContractResult createContractInternal(
            EntitlementScopeKind scopeKind, Long scopeId, Long organizationId,
            ContractKind contractKind, String planKey, String featureKey, Long operatorUserId, boolean requireFree,
            PlanPricing pricing) {
        BillingContractPriceHoldGuard.requireScopeSaleAllowed(billingContractRepository, scopeKind, scopeId);
        LocalDateTime now = LocalDateTime.now(clock);
        List<String> grantedKeys;
        String slotAddonKey;
        BillingPriceResolver.ResolvedPlanPrice resolvedPrice = null;

        if (contractKind == ContractKind.PLAN) {
            ValidatedPlan validated = pricing.requireValidated();
            planKey = validated.plan().getPlanKey();
            grantedKeys = validated.featureKeys();
            if (requireFree) {
                resolvedPrice = pricing.requirePrice();
                if (resolvedPrice.priceJpy() != 0) {
                    throw new BusinessException(EntitlementErrorCode.CONTRACT_CHANGE_REQUIRES_PAYMENT);
                }
            }
            slotAddonKey = "";
            featureKey = null;
        } else if (contractKind == ContractKind.ADDON) {
            validateAddonFeature(featureKey);
            grantedKeys = List.of(featureKey);
            slotAddonKey = featureKey;
            planKey = null;
        } else {
            // contractKind が PLAN/ADDON 以外（enum ゆえ現状到達しないが、API 層で文字列受けした場合の防御）。
            throw new BusinessException(EntitlementErrorCode.INVALID_CONTRACT_KIND);
        }

        Integer memberCountSnapshot = null;
        Short bandNoSnapshot = null;
        if (resolvedPrice != null) {
            memberCountSnapshot = resolvedPrice.memberCount();
            bandNoSnapshot = resolvedPrice.bandNo();
        } else if (scopeKind != EntitlementScopeKind.USER) {
            memberCountSnapshot = scopeMemberCountService.countActiveMembers(scopeKind, scopeId);
            if (contractKind == ContractKind.PLAN) {
                // 手動付与（resolvedPrice 無し）の人数帯。新価格表の選択結果から解決済み（旧表は読まない）。
                bandNoSnapshot = pricing.grantBand();
            }
        }

        BillingContractEntity contract = BillingContractEntity.builder()
                .scopeKind(scopeKind)
                .scopeId(scopeId)
                .organizationId(organizationId)
                .contractKind(contractKind)
                .planKey(planKey)
                .featureKey(featureKey)
                .status(ContractStatus.ACTIVE)
                .memberCountSnapshot(memberCountSnapshot)
                .bandNoSnapshot(bandNoSnapshot)
                .priceJpySnapshot(null)           // ベータ中は無償（NULL）。
                .contractedAt(now)
                .createdBy(operatorUserId)
                .payerUserId(operatorUserId)
                .build();
        BillingContractEntity saved = billingContractRepository.save(contract);

        // ★アクティブ一意スロットを先に確保（uk_acp_slot が二重契約の並行 INSERT を物理拒否）。
        ActiveContractPointerEntity pointer = ActiveContractPointerEntity.builder()
                .scopeKind(scopeKind)
                .scopeId(scopeId)
                .contractKind(contractKind)
                .addonFeatureKey(slotAddonKey)
                .contractId(saved.getId())
                .organizationId(organizationId)
                .build();
        try {
            activeContractPointerRepository.saveAndFlush(pointer);
        } catch (DataIntegrityViolationException ex) {
            // H-1 TOCTOU 二重契約を DB が物理拒否（アプリ層 exists チェックのレースを閉じる・AC-28/30）。
            throw new BusinessException(EntitlementErrorCode.CONTRACT_ALREADY_ACTIVE, ex);
        }

        entitlementIssuanceService.issue(scopeKind, scopeId, organizationId, grantedKeys,
                toSourceKind(contractKind), saved.getId(), null);

        evictAfterCommit(scopeKind, scopeId, grantedKeys);

        return new ContractResult(saved.getId(), scopeKind, scopeId, contractKind, planKey, featureKey,
                ContractStatus.ACTIVE, memberCountSnapshot, bandNoSnapshot, null, now, null, null,
                new ArrayList<>(grantedKeys), List.of());
    }

    // ============================================================
    // 解約
    // ============================================================

    /**
     * 契約を解約する（設計書 02 §3.2・AC-20）。当該契約由来の entitlements を同一トランザクションで全 revoke する。
     * 既存の呼び出し元 tx には参加し、通常の入口では顧客準備の前後で tx を分ける。
     *
     * @return revoke した feature_key 集合を含む結果
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    public ContractResult cancelContract(
            EntitlementScopeKind scopeKind, Long scopeId, UUID contractId, Long operatorUserId) {

        CancellationAttempt attempt = writeTransaction().execute(tx -> {
            BillingContractEntity contract = requireCancellableContract(scopeKind, scopeId, contractId, operatorUserId);
            if (isPaidContract(contract) && contract.getBillingCustomerId() == null) {
                // 認可と対象確認を済ませた読み取りを閉じ、顧客の準備に同じ接続を持ち越さない。
                return new CancellationAttempt(null,
                        billingContractOperationSagaService.captureCustomerLink(contract.getId(), contract.getScopeKind(), contract.getScopeId(),
                                contract.getOrganizationId(), contract.getPspCustomerRef()));
            }
            return new CancellationAttempt(applyCancellation(contract, operatorUserId, null), null);
        });
        if (attempt.result() != null) {
            return attempt.result();
        }

        // 上位が接続を保持したまま独立 tx を開くことはできない。
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
        }
        PreparedCustomerLink prepared = billingContractOperationSagaService.prepareCustomerLink(attempt.customerLink());
        return writeTransaction().execute(tx -> applyCancellation(
                requireCancellableContract(scopeKind, scopeId, contractId, operatorUserId),
                operatorUserId, prepared));
    }

    private record CancellationAttempt(ContractResult result, PreparedCustomerLink customerLink) {
    }

    private BillingContractEntity requireCancellableContract(
            EntitlementScopeKind scopeKind, Long scopeId, UUID contractId, Long operatorUserId) {
        billingOperationAuthorizer.requireCanManage(operatorUserId, scopeKind, scopeId);
        BillingContractEntity contract = loadContractInScope(scopeKind, scopeId, contractId);
        // ★PR6a AC-20: 旧経路も operation pointer を尊重する。進行中（検疫を含む）の Saga の
        //   脇から契約を書き換えられると排他が成立しないため 409（ENTITLEMENT_021）で拒否する。
        billingContractOperationSagaService.requireNoActiveOperation(contractId);
        if (contract.getStatus() != ContractStatus.ACTIVE) {
            throw new BusinessException(EntitlementErrorCode.CONTRACT_NOT_CANCELLABLE);
        }
        // ★AC-46: 期末解約予約済み（有償・status=ACTIVE のまま cancelled_at セット済み）への再解約は 409。
        // status チェックだけでは素通りし、Stripe cancel_at_period_end の再送・valid_until の再上書きが起こるため。
        if (contract.getCancelledAt() != null) {
            throw new BusinessException(EntitlementErrorCode.CONTRACT_NOT_CANCELLABLE);
        }
        return contract;
    }

    private static boolean isPaidContract(BillingContractEntity contract) {
        return contract.getPriceJpySnapshot() != null && contract.getPspSubscriptionRef() != null;
    }

    private ContractResult applyCancellation(
            BillingContractEntity contract, Long operatorUserId,
            PreparedCustomerLink prepared) {
        EntitlementScopeKind scopeKind = contract.getScopeKind();
        Long scopeId = contract.getScopeId();
        LocalDateTime now = LocalDateTime.now(clock);
        if (isPaidContract(contract)) {
            return cancelPaidAtPeriodEnd(scopeKind, scopeId, contract, operatorUserId, now, prepared);
        }

        contract.setStatus(ContractStatus.CANCELLED);
        contract.setCancelledAt(now);
        billingContractRepository.save(contract);

        // アクティブスロットを物理 DELETE（再契約可能に）。
        String slotAddonKey = contract.getContractKind() == ContractKind.ADDON
                ? contract.getFeatureKey() : "";
        activeContractPointerRepository.hardDeleteBySlot(
                scopeKind, scopeId, contract.getContractKind(), slotAddonKey);

        List<String> revokedKeys = revokeEntitlementsOfContract(contract, operatorUserId, now);
        evictAfterCommit(scopeKind, scopeId, revokedKeys);

        return new ContractResult(contract.getId(), scopeKind, scopeId, contract.getContractKind(),
                contract.getPlanKey(), contract.getFeatureKey(), ContractStatus.CANCELLED,
                contract.getMemberCountSnapshot(), contract.getBandNoSnapshot(), contract.getPriceJpySnapshot(),
                contract.getContractedAt(), null, null,
                List.of(), revokedKeys);
    }

    // ============================================================
    // プラン変更
    // ============================================================

    /**
     * PLAN 契約のプランを変更する（設計書 02 §3.3・AC-19）。
     * 旧契約 CANCELLED＋由来 entitlements revoke → 新契約 ACTIVE＋新 entitlements 発行 → pointer.contract_id 付け替え。
     * ダウングレードで対象外になった機能は即 false（evict 込み）。
     *
     * @return 付与（新）・取消（旧）した feature_key 集合を含む結果
     */
    public ContractResult changePlan(
            EntitlementScopeKind scopeKind, Long scopeId, UUID contractId,
            String newPlanKey, Long operatorUserId) {
        // 認可・契約の所属 scope 検査・状態検査を価格解決より先に評価する（未認可・他人の契約 ID に価格 SQL・存在情報を出さない）。
        // 接続は短い TX の終了で返す。書き込み TX で同じ検査をやり直すため、競合時の安全性は従来どおり。
        writeTransaction().executeWithoutResult(status ->
                checkChangePlanPreconditions(scopeKind, scopeId, contractId, newPlanKey, operatorUserId));
        // 価格解決は書き込み TX の外で先に済ませる（接続 2 本同時保持の回避）。失敗は TX 内の元の位置で再送出する。
        PlanPricing pricing = preparePlanPricing(newPlanKey, scopeKind, scopeId, PricingMode.PRICE);
        return saleTransaction().execute(status ->
                changePlanInTransaction(scopeKind, scopeId, contractId, newPlanKey, operatorUserId, pricing));
    }

    /** プラン変更の価格解決より前に評価する検査（認可 → 契約の所属 scope → 進行中操作・状態）。副作用なし。 */
    private BillingContractEntity checkChangePlanPreconditions(
            EntitlementScopeKind scopeKind, Long scopeId, UUID contractId,
            String newPlanKey, Long operatorUserId) {
        billingOperationAuthorizer.requireCanManage(operatorUserId, scopeKind, scopeId);
        BillingContractEntity oldContract = loadContractInScope(scopeKind, scopeId, contractId);
        // ★PR6a AC-20: 旧 PUT 経路も operation pointer を尊重する（進行中の Saga と競合させない）。
        billingContractOperationSagaService.requireNoActiveOperation(contractId);
        // ★PR6a AC-21: 解約予約中（cancelled_at 非 NULL）の契約は、撤回するまでプラン変更できない。
        //   既存実装は cancelled_at を見ておらず、期末解約予約を抱えたまま新契約へ付け替わっていた。
        if (oldContract.getCancelledAt() != null) {
            throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
        }
        if (oldContract.getStatus() != ContractStatus.ACTIVE) {
            throw new BusinessException(EntitlementErrorCode.CONTRACT_NOT_CANCELLABLE);
        }
        if (oldContract.getContractKind() != ContractKind.PLAN) {
            // プラン変更は PLAN 契約のみ（ADDON は解約→再契約）。
            throw new BusinessException(EntitlementErrorCode.CONTRACT_NOT_CANCELLABLE);
        }
        if (newPlanKey != null && newPlanKey.equals(oldContract.getPlanKey())) {
            throw new BusinessException(EntitlementErrorCode.CONTRACT_ALREADY_ACTIVE);
        }
        return oldContract;
    }

    private ContractResult changePlanInTransaction(
            EntitlementScopeKind scopeKind, Long scopeId, UUID contractId,
            String newPlanKey, Long operatorUserId, PlanPricing pricing) {

        LocalDateTime now = LocalDateTime.now(clock);
        BillingContractEntity oldContract = checkChangePlanPreconditions(
                scopeKind, scopeId, contractId, newPlanKey, operatorUserId);
        BillingContractPriceHoldGuard.requireScopeSaleAllowed(billingContractRepository, scopeKind, scopeId);

        // ★AC-44（検分差し戻し・御裁可済み簡潔案A）: changePlan は決済レールを持たないため、有償が絡む変更は
        // 二重ガードで 409 拒否し「解約→新規契約」へ誘導する。
        // (a) 既存契約が有償（psp_subscription_ref 非 NULL）: 旧契約を CANCELLED にしても Stripe サブスクは
        //     解約されず課金継続する（孤児化）ため拒否。
        if (oldContract.getPspSubscriptionRef() != null) {
            throw new BusinessException(EntitlementErrorCode.CONTRACT_CHANGE_REQUIRES_PAYMENT);
        }
        ValidatedPlan validated = pricing.requireValidated();
        newPlanKey = validated.plan().getPlanKey();
        BillingPriceResolver.ResolvedPlanPrice resolvedPrice = pricing.requirePrice();
        if (resolvedPrice.priceJpy() != 0) {
            throw new BusinessException(EntitlementErrorCode.CONTRACT_CHANGE_REQUIRES_PAYMENT);
        }
        List<String> newKeys = validated.featureKeys();

        // 旧契約 CANCELLED＋由来 entitlements revoke。
        oldContract.setStatus(ContractStatus.CANCELLED);
        oldContract.setCancelledAt(now);
        billingContractRepository.save(oldContract);
        List<String> oldKeys = revokeEntitlementsOfContract(oldContract, operatorUserId, now);

        // 新契約 ACTIVE＋新 entitlements 発行。
        Integer memberCountSnapshot = resolvedPrice.memberCount();
        Short bandNoSnapshot = resolvedPrice.bandNo();
        BillingContractEntity newContract = BillingContractEntity.builder()
                .scopeKind(scopeKind)
                .scopeId(scopeId)
                .organizationId(oldContract.getOrganizationId())
                .contractKind(ContractKind.PLAN)
                .planKey(newPlanKey)
                .status(ContractStatus.ACTIVE)
                .memberCountSnapshot(memberCountSnapshot)
                .bandNoSnapshot(bandNoSnapshot)
                .priceJpySnapshot(null)
                .contractedAt(now)
                .createdBy(operatorUserId)
                .payerUserId(operatorUserId)
                .build();
        BillingContractEntity savedNew = billingContractRepository.save(newContract);

        // pointer.contract_id を新契約へ付け替える（行を増やさない・PLAN スロット addon_feature_key="")。
        ActiveContractPointerEntity pointer = activeContractPointerRepository
                .findByScopeKindAndScopeIdAndContractKindAndAddonFeatureKey(
                        scopeKind, scopeId, ContractKind.PLAN, "")
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        pointer.setContractId(savedNew.getId());
        activeContractPointerRepository.save(pointer);

        entitlementIssuanceService.issue(scopeKind, scopeId, oldContract.getOrganizationId(), newKeys,
                EntitlementSourceKind.PLAN, savedNew.getId(), null);

        // 旧∪新 の feature_key を evict（ダウングレードで外れた機能を即 false に）。
        Set<String> affected = new LinkedHashSet<>(oldKeys);
        affected.addAll(newKeys);
        evictAfterCommit(scopeKind, scopeId, affected);

        return new ContractResult(savedNew.getId(), scopeKind, scopeId, ContractKind.PLAN, newPlanKey, null,
                ContractStatus.ACTIVE, memberCountSnapshot, bandNoSnapshot, null, now, null, null,
                new ArrayList<>(newKeys), oldKeys);
    }

    // ============================================================
    // F20.1 実決済（D-1〜D-4・2026-07-10 御裁可）: 決済フロー契約の起票・状態遷移
    // ============================================================

    /**
     * 決済フローの契約を PENDING で起票する（entitlements は<b>未発行</b>・設計書 02）。
     *
     * <p>{@code price_jpy_snapshot} を焼き付け（遡及防止・D-4）、pointer を先に INSERT して
     * {@code uk_acp_slot} でスロットを確保する（並行二重 checkout を物理拒否）。Checkout Session 生成は
     * 呼び出し側（{@link BillingCheckoutService}）が本メソッド commit 後・トランザクション外で行う
     * （外部 API 呼び出しを @Transactional に含めない）。</p>
     *
     * @return PENDING 契約の結果（{@code grantedFeatureKeys} は空・発行は入金 webhook 時）
     */
    public ContractResult createPendingPaidContract(
            EntitlementScopeKind scopeKind, Long scopeId, Long organizationId,
            ContractKind contractKind, String planKey, String featureKey, int priceJpy, Long operatorUserId) {
        // 認可を価格解決より先に評価する（未認可の呼び出しに価格 SQL を出さない）。接続は短い TX の終了で返す。
        writeTransaction().executeWithoutResult(status ->
                billingOperationAuthorizer.requireCanManage(operatorUserId, scopeKind, scopeId));
        // 価格解決は書き込み TX の外で先に済ませる（接続 2 本同時保持の回避）。失敗は TX 内の元の位置で再送出する。
        PlanPricing pricing = contractKind == ContractKind.PLAN
                ? preparePlanPricing(planKey, scopeKind, scopeId, PricingMode.PRICE) : null;
        return saleTransaction().execute(status -> createPendingPaidContractInTransaction(
                scopeKind, scopeId, organizationId, contractKind, planKey, featureKey, priceJpy, operatorUserId,
                pricing));
    }

    private ContractResult createPendingPaidContractInTransaction(
            EntitlementScopeKind scopeKind, Long scopeId, Long organizationId,
            ContractKind contractKind, String planKey, String featureKey, int priceJpy, Long operatorUserId,
            PlanPricing pricing) {

        billingOperationAuthorizer.requireCanManage(operatorUserId, scopeKind, scopeId);
        BillingContractPriceHoldGuard.requireScopeSaleAllowed(billingContractRepository, scopeKind, scopeId);
        LocalDateTime now = LocalDateTime.now(clock);
        String slotAddonKey;
        BillingPriceResolver.ResolvedPlanPrice resolvedPrice = null;
        if (contractKind == ContractKind.PLAN) {
            ValidatedPlan validated = pricing.requireValidated();
            planKey = validated.plan().getPlanKey();
            resolvedPrice = pricing.requirePrice();
            if (resolvedPrice.priceJpy() != priceJpy) {
                throw new BusinessException(EntitlementErrorCode.PRICE_NOT_SELLABLE);
            }
            slotAddonKey = "";
            featureKey = null;
        } else if (contractKind == ContractKind.ADDON) {
            validateAddonFeature(featureKey);
            slotAddonKey = featureKey;
            planKey = null;
        } else {
            throw new BusinessException(EntitlementErrorCode.INVALID_CONTRACT_KIND);
        }

        Integer memberCountSnapshot = null;
        Short bandNoSnapshot = null;
        if (resolvedPrice != null) {
            memberCountSnapshot = resolvedPrice.memberCount();
            bandNoSnapshot = resolvedPrice.bandNo();
        } else if (scopeKind != EntitlementScopeKind.USER) {
            // PLAN は必ず resolvedPrice 経由（上の分岐）。ここへ来るのは ADDON のみで帯は持たない。
            memberCountSnapshot = scopeMemberCountService.countActiveMembers(scopeKind, scopeId);
        }

        BillingContractEntity contract = BillingContractEntity.builder()
                .scopeKind(scopeKind)
                .scopeId(scopeId)
                .organizationId(organizationId)
                .contractKind(contractKind)
                .planKey(planKey)
                .featureKey(featureKey)
                .status(ContractStatus.PENDING)
                .memberCountSnapshot(memberCountSnapshot)
                .bandNoSnapshot(bandNoSnapshot)
                .priceJpySnapshot(priceJpy)
                .contractedAt(now)
                .createdBy(operatorUserId)
                .payerUserId(operatorUserId)
                .build();
        BillingContractEntity saved = billingContractRepository.save(contract);

        ActiveContractPointerEntity pointer = ActiveContractPointerEntity.builder()
                .scopeKind(scopeKind)
                .scopeId(scopeId)
                .contractKind(contractKind)
                .addonFeatureKey(slotAddonKey)
                .contractId(saved.getId())
                .organizationId(organizationId)
                .build();
        try {
            activeContractPointerRepository.saveAndFlush(pointer);
        } catch (DataIntegrityViolationException ex) {
            // 既存スロットが PENDING（入金前）なら 016、ACTIVE なら 006 を明示（設計書 02 §決済フロー）。
            throw pendingOrActiveConflict(scopeKind, scopeId, contractKind, slotAddonKey, ex);
        }

        return new ContractResult(saved.getId(), scopeKind, scopeId, contractKind, planKey, featureKey,
                ContractStatus.PENDING, memberCountSnapshot, bandNoSnapshot, priceJpy, now, null, null,
                List.of(), List.of());
    }

    /**
     * PENDING 契約を入金確定で ACTIVE 化し entitlements を発行する（{@code checkout.session.completed}・設計書 02）。
     *
     * <p><b>冪等</b>: 既に ACTIVE なら no-op（webhook 再送でも二重発行しない・AC-34）。PENDING 以外（CANCELLED 等）も no-op。
     * PSP 参照（customer/subscription）と {@code current_period_end} を焼き付ける。</p>
     *
     * @return 発行結果（no-op 時は現状の契約・対象契約なし時は {@code null}）
     */
    @Transactional
    public ContractResult activatePaidContract(
            UUID contractId, String pspCustomerRef, String pspSubscriptionRef, LocalDateTime currentPeriodEnd) {
        return activatePaidContract(contractId, pspCustomerRef, pspSubscriptionRef, currentPeriodEnd, null);
    }

    /** 承認済み初月の権利は、継続請求が確認されるまで翌月初で終了する。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public ContractResult activateApprovedCheckout(UUID contractId, String customerRef, Instant periodEnd) {
        if (periodEnd == null) {
            throw new IllegalArgumentException("初月の終了日時が必要です");
        }
        LocalDateTime storedEnd = LocalDateTime.ofInstant(periodEnd, ZoneOffset.UTC);
        return activatePaidContract(contractId, customerRef, null, storedEnd, storedEnd);
    }

    private ContractResult activatePaidContract(UUID contractId, String pspCustomerRef,
                                                String pspSubscriptionRef, LocalDateTime currentPeriodEnd,
                                                LocalDateTime entitlementEnd) {
        BillingContractEntity contract = billingContractRepository.findByIdAndDeletedAtIsNull(contractId).orElse(null);
        if (contract == null) {
            return null; // 対象なし（他テナント/削除済み）は呼び出し側が no-op ログ。
        }
        if (contract.getStatus() == ContractStatus.ACTIVE) {
            // 冪等: 既に発行済み。PSP 参照だけ欠けていれば補完する。
            return activeResult(contract, resolveFeatureKeys(contract));
        }
        if (contract.getStatus() != ContractStatus.PENDING) {
            return activeResult(contract, List.of());
        }

        LocalDateTime entitlementStart = entitlementEnd == null
                ? LocalDateTime.now(clock)
                : LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        if (entitlementEnd != null && !entitlementStart.isBefore(entitlementEnd)) {
            entitlementStart = contract.getContractedAt();
            if (entitlementStart == null || !entitlementStart.isBefore(entitlementEnd)) {
                throw new IllegalStateException("初月の権利期間が一致しません");
            }
        }
        contract.setStatus(ContractStatus.ACTIVE);
        contract.setPspCustomerRef(pspCustomerRef);
        contract.setPspSubscriptionRef(pspSubscriptionRef);
        contract.setCurrentPeriodEnd(currentPeriodEnd);
        billingContractRepository.save(contract);

        List<String> grantedKeys = resolveFeatureKeys(contract);
        entitlementIssuanceService.issueAt(contract.getScopeKind(), contract.getScopeId(),
                contract.getOrganizationId(), grantedKeys, toSourceKind(contract.getContractKind()),
                contract.getId(), entitlementStart, entitlementEnd);
        evictAfterCommit(contract.getScopeKind(), contract.getScopeId(), grantedKeys);

        return new ContractResult(contract.getId(), contract.getScopeKind(), contract.getScopeId(),
                contract.getContractKind(), contract.getPlanKey(), contract.getFeatureKey(), ContractStatus.ACTIVE,
                contract.getMemberCountSnapshot(), contract.getBandNoSnapshot(), contract.getPriceJpySnapshot(),
                contract.getContractedAt(), currentPeriodEnd, null,
                new ArrayList<>(grantedKeys), List.of());
    }

    /** 初回請求と後続準備の証拠を呼出元が検証した後、期限付き権利を発行する。 */
    @Transactional
    public void activateCampaignInitial(UUID contractId, String customerRef, Instant expiresAt) {
        java.util.Objects.requireNonNull(customerRef);
        java.util.Objects.requireNonNull(expiresAt);
        BillingContractEntity contract = billingContractRepository.findByIdForUpdate(contractId)
                .orElseThrow(() -> new IllegalStateException("契約が存在しません"));
        if (contract.getStatus() == ContractStatus.ACTIVE
                && customerRef.equals(contract.getPspCustomerRef())) {
            return;
        }
        if (contract.getStatus() != ContractStatus.PENDING || !expiresAt.isAfter(clock.instant())) {
            throw new IllegalStateException("初回請求を確定できません");
        }
        String slot = contract.getContractKind() == ContractKind.ADDON ? contract.getFeatureKey() : "";
        boolean ownsSlot = activeContractPointerRepository
                .findByScopeKindAndScopeIdAndContractKindAndAddonFeatureKey(
                        contract.getScopeKind(), contract.getScopeId(), contract.getContractKind(), slot)
                .map(p -> contractId.equals(p.getContractId())).orElse(false);
        if (!ownsSlot) {
            throw new IllegalStateException("契約スロットが一致しません");
        }
        LocalDateTime until = LocalDateTime.ofInstant(expiresAt, clock.getZone());
        contract.setStatus(ContractStatus.ACTIVE);
        contract.setPspCustomerRef(customerRef);
        contract.setCurrentPeriodEnd(until);
        billingContractRepository.save(contract);
        List<String> keys = resolveFeatureKeys(contract);
        entitlementIssuanceService.issue(contract.getScopeKind(), contract.getScopeId(),
                contract.getOrganizationId(), keys, toSourceKind(contract.getContractKind()), contractId, until);
        evictAfterCommit(contract.getScopeKind(), contract.getScopeId(), keys);
    }

    /** SYSTEM 停止後の延長は、呼出元が対象操作・停止と paid invoice を検証した場合に限る。 */
    @Transactional
    public void bindCampaignRenewal(UUID contractId, String customerRef, String subscriptionRef, Instant expiresAt,
            boolean allowCancelledAfterVerifiedSystemStop) {
        java.util.Objects.requireNonNull(customerRef);
        java.util.Objects.requireNonNull(subscriptionRef);
        java.util.Objects.requireNonNull(expiresAt);
        BillingContractEntity contract = billingContractRepository.findByIdForUpdate(contractId)
                .orElseThrow(() -> new IllegalStateException("契約が存在しません"));
        if (contract.getStatus() != ContractStatus.ACTIVE
                || (contract.getCancelledAt() != null && !allowCancelledAfterVerifiedSystemStop)
                || !customerRef.equals(contract.getPspCustomerRef())
                || (contract.getPspSubscriptionRef() != null
                    && !subscriptionRef.equals(contract.getPspSubscriptionRef()))) {
            throw new IllegalStateException("更新対象が一致しません");
        }
        LocalDateTime until = LocalDateTime.ofInstant(expiresAt, clock.getZone());
        if (contract.getCurrentPeriodEnd() == null || !until.isAfter(contract.getCurrentPeriodEnd())) {
            return;
        }
        List<EntitlementEntity> rows = entitlementRepository
                .findBySourceKindAndSourceRefIdAndRevokedAtIsNull(toSourceKind(contract.getContractKind()), contractId);
        if (rows.isEmpty()) {
            throw new IllegalStateException("既存権利が存在しません");
        }
        for (EntitlementEntity row : rows) {
            if (row.getValidUntil() == null) {
                throw new IllegalStateException("期限付き権利ではありません");
            }
            row.setValidUntil(until);
        }
        contract.setPspSubscriptionRef(subscriptionRef);
        contract.setCurrentPeriodEnd(until);
        entitlementRepository.saveAll(rows);
        billingContractRepository.save(contract);
        evictAfterCommit(contract.getScopeKind(), contract.getScopeId(),
                rows.stream().map(EntitlementEntity::getFeatureKey).toList());
    }

    /** 外部の次回更新停止を確認した後、既に購入した期限を変えず解約を記録する。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordCampaignSystemStop(UUID contractId, String customerRef) {
        BillingContractEntity contract = billingContractRepository.findByIdForUpdate(contractId)
                .orElseThrow(() -> new IllegalStateException("契約が存在しません"));
        if (contract.getStatus() != ContractStatus.ACTIVE || !customerRef.equals(contract.getPspCustomerRef())
                || contract.getPspSubscriptionRef() != null || contract.getCurrentPeriodEnd() == null) {
            throw new IllegalStateException("停止対象の契約が一致しません");
        }
        if (contract.getCancelledAt() == null) {
            contract.setCancelledAt(LocalDateTime.now(clock));
            contract.setVersion(contract.getVersion() == null ? 1L : contract.getVersion() + 1);
            billingContractRepository.save(contract);
        }
    }

    /**
     * PENDING 契約を放棄（CANCELLED＋pointer 物理 DELETE）して再挑戦可能にする（{@code checkout.session.expired}・
     * 決済 API 失敗の補償）。<b>冪等</b>: PENDING 以外は no-op。entitlements は未発行のため revoke しない。
     */
    @Transactional
    public void abandonPendingContract(UUID contractId) {
        BillingContractEntity contract = billingContractRepository.findByIdAndDeletedAtIsNull(contractId).orElse(null);
        if (contract == null || contract.getStatus() != ContractStatus.PENDING) {
            return;
        }
        contract.setStatus(ContractStatus.CANCELLED);
        contract.setCancelledAt(LocalDateTime.now(clock));
        billingContractRepository.save(contract);
        String slotAddonKey = contract.getContractKind() == ContractKind.ADDON ? contract.getFeatureKey() : "";
        activeContractPointerRepository.hardDeleteBySlot(
                contract.getScopeKind(), contract.getScopeId(), contract.getContractKind(), slotAddonKey);
    }

    /**
     * 継続課金の失効（{@code customer.subscription.deleted}）: EXPIRED＋pointer 物理 DELETE＋残 entitlements revoke。
     * <b>冪等</b>: 既に EXPIRED/CANCELLED なら no-op。
     *
     * <p><b>柱③-B 請求担当引継（CMP-260901-1538・設計書 §3.1・Codex検分1巡目P1-2対応）</b>: {@code PENDING_HANDOVER}
     * の契約はこの経路で {@code EXPIRED} 化しない。設計書上 {@code PENDING_HANDOVER} の出口は切替TX成功時の
     * {@code ACTIVE} と引継失敗時の {@code CANCELLED} のみであり、通常の {@code customer.subscription.deleted}
     * による失効遷移の対象ではない（引継の新契約に紐づく Stripe subscription の trial 取消・失敗による
     * webhook がこの経路に入り得るため、無条件 EXPIRED 化のガードから明示的に除外する）。ここで検知した場合は
     * 警告ログのみを残し状態は変更しない。将来的な自動救済（設計書 §3.6.2 の {@code MANUAL_INTERVENTION} 経由の
     * 検知・アラート）は後続 PR（PR-4）のスコープとする。</p>
     */
    @Transactional
    public void expireSubscriptionContract(String pspSubscriptionRef, LocalDateTime currentPeriodEnd) {
        BillingContractEntity contract = billingContractRepository
                .findByPspSubscriptionRefAndDeletedAtIsNull(pspSubscriptionRef).orElse(null);
        if (contract == null
                || contract.getStatus() == ContractStatus.EXPIRED
                || contract.getStatus() == ContractStatus.CANCELLED) {
            return;
        }
        if (contract.getStatus() == ContractStatus.PENDING_HANDOVER) {
            // 柱③-B: PENDING_HANDOVER は customer.subscription.deleted による EXPIRED 遷移の対象外
            // （設計書§3.1。出口は切替TX成功時のACTIVE／引継失敗時のCANCELLEDのみ）。
            log.warn("柱③-B: PENDING_HANDOVER 契約への customer.subscription.deleted webhook を検出し、"
                    + "EXPIRED遷移をスキップしました（contractId={}, pspSubscriptionRef={}）。"
                    + "引継の新規trialサブスク取消/失敗の可能性があり、手動確認またはPR-4のMANUAL_INTERVENTION"
                    + "検知バッチでの救済が必要な場合があります。",
                    contract.getId(), pspSubscriptionRef);
            return;
        }
        // ★PR6a AC-17（D3）: 検疫（RECONCILIATION_REQUIRED）でも customer.subscription.deleted は通す。
        //   その際、残っている非終端 operation を同一トランザクションで CANCELLED へ終端化してから
        //   pointer を削除する（貫通して pointer だけ消すと非終端 operation が孤児化する）。
        billingContractOperationSagaService.terminateNonTerminalAndRelease(contract.getId());
        LocalDateTime now = LocalDateTime.now(clock);
        contract.setStatus(ContractStatus.EXPIRED);
        if (currentPeriodEnd != null) {
            contract.setCurrentPeriodEnd(currentPeriodEnd);
        }
        billingContractRepository.save(contract);
        String slotAddonKey = contract.getContractKind() == ContractKind.ADDON ? contract.getFeatureKey() : "";
        // ★柱③-B AC-14（設計書 §3.7・P0-3 根治）: 削除条件に contract_id 一致を課す。
        //   スロット単位（scope + kind + slot）のままだと、引継の切替TXで【既に新契約へ付け替わった】
        //   pointer まで同一スロット条件でヒットし、遅れて届いた旧サブスクの webhook が
        //   新契約の entitlement を巻き添えで剥がす。自分（旧契約）が今も pointer の持ち主である
        //   場合のみ削除し、付け替わっていれば 0 件更新（副作用なし）で終わる。
        activeContractPointerRepository.hardDeleteBySlotAndContractId(
                contract.getScopeKind(), contract.getScopeId(), contract.getContractKind(),
                slotAddonKey, contract.getId());
        List<String> revokedKeys = revokeEntitlementsOfContract(contract, null, now);
        evictAfterCommit(contract.getScopeKind(), contract.getScopeId(), revokedKeys);
    }

    /**
     * 支払失敗で PAST_DUE へ（{@code invoice.payment_failed}）。<b>権利は触らない</b>
     * （{@code current_period_end} まで利用可・AC-37）。<b>冪等</b>: ACTIVE のときのみ遷移。
     */
    @Transactional
    public void markContractPastDue(String pspSubscriptionRef) {
        markLockedContractPastDue(lockInvoiceContract(pspSubscriptionRef));
    }

    /** 専用契約の継続請求は、ロック後の契約期間より先の支払失敗だけを反映する。 */
    @Transactional
    public void markDedicatedContractPastDue(String pspSubscriptionRef, LocalDateTime failedPeriodEnd) {
        BillingContractEntity contract = lockInvoiceContract(pspSubscriptionRef);
        if (contract == null || contract.getInitialCardRegistrationId() == null
                || failedPeriodEnd == null || contract.getCurrentPeriodEnd() == null
                || !failedPeriodEnd.isAfter(contract.getCurrentPeriodEnd())) {
            return;
        }
        markLockedContractPastDue(contract);
    }

    private void markLockedContractPastDue(BillingContractEntity contract) {
        if (contract == null || contract.getStatus() != ContractStatus.ACTIVE) {
            return;
        }
        contract.setStatus(ContractStatus.PAST_DUE);
        billingContractRepository.save(contract);
    }

    /**
     * 各サイクルの入金成立（{@code invoice.paid}）で、契約期間を延長して回復する。
     * 到着順が逆でも終了済み契約や引継先を書き換えず、現行期間より古い入金では支払い状態を変更しない。
     */
    @Transactional
    public void extendContractPeriod(String pspSubscriptionRef, LocalDateTime currentPeriodEnd) {
        BillingContractEntity contract = lockInvoiceContract(pspSubscriptionRef);
        if (contract == null || currentPeriodEnd == null
                || (contract.getStatus() != ContractStatus.ACTIVE && contract.getStatus() != ContractStatus.PAST_DUE
                    && contract.getStatus() != ContractStatus.PENDING)
                || (contract.getCurrentPeriodEnd() != null && currentPeriodEnd.isBefore(contract.getCurrentPeriodEnd()))) {
            return;
        }
        boolean recover = contract.getStatus() == ContractStatus.PAST_DUE;
        if (!recover && currentPeriodEnd.equals(contract.getCurrentPeriodEnd())) {
            return;
        }
        contract.setCurrentPeriodEnd(currentPeriodEnd);
        if (recover) {
            contract.setStatus(ContractStatus.ACTIVE);
        }
        billingContractRepository.save(contract);
    }

    private BillingContractEntity lockInvoiceContract(String subscriptionRef) {
        BillingContractEntity contract = billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(subscriptionRef)
                .map(BillingContractEntity::getId)
                .flatMap(billingContractRepository::findByIdForUpdate).orElse(null);
        if (contract == null) {
            return null;
        }
        // 境界の所有解決で同じ Entity が読み込まれていても、ロック後の確定値で判定する。
        entityManager.refresh(contract, LockModeType.PESSIMISTIC_WRITE);
        return contract.getDeletedAt() == null && subscriptionRef.equals(contract.getPspSubscriptionRef())
                ? contract : null;
    }

    /** 解放済み予約の回収で、Stripe で入金を確認した現行期間だけを付与する。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void restoreApprovedCheckoutPaidWindow(UUID contractId, String subscriptionId, Instant start, Instant end) {
        Instant now = clock.instant();
        if (subscriptionId == null || start == null || end == null || now.isBefore(start) || !now.isBefore(end)) {
            throw new IllegalStateException("回収できる支払期間がありません");
        }
        LocalDateTime from = LocalDateTime.ofInstant(start, ZoneOffset.UTC);
        LocalDateTime until = LocalDateTime.ofInstant(end, ZoneOffset.UTC);
        BillingContractEntity contract = billingContractRepository.findByIdForUpdate(contractId)
                .orElseThrow(() -> new IllegalStateException("回収する契約が見つかりません"));
        LocalDateTime initialEnd = contract.getCurrentPeriodEnd();
        if (contract.getDeletedAt() != null || contract.getCancelledAt() != null || contract.getStatus() != ContractStatus.ACTIVE
                || !subscriptionId.equals(contract.getPspSubscriptionRef()) || initialEnd == null
                || !isCheckoutMonthlyWindow(start, end)
                || start.isBefore(initialEnd.toInstant(ZoneOffset.UTC).atZone(UserZoneLocalDateTimeParser.SERVER_ZONE)
                        .plusMonths(1).toInstant())) {
            throw new IllegalStateException("回収した支払期間と契約が一致しません");
        }
        var keys = resolveFeatureKeys(contract);
        entitlementIssuanceService.issueAt(contract.getScopeKind(), contract.getScopeId(), contract.getOrganizationId(),
                keys, toSourceKind(contract.getContractKind()), contractId, from, until);
        contract.setCurrentPeriodEnd(until);
        billingContractRepository.save(contract);
        evictAfterCommit(contract.getScopeKind(), contract.getScopeId(), keys);
    }

    public record ApprovedPaidPeriod(Instant start, Instant end) { }

    public boolean hasRecoveredApprovedCheckout(UUID contractId, String subscriptionId) {
        var contract = billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(subscriptionId).orElse(null);
        if (contract == null || !contractId.equals(contract.getId()) || contract.getCurrentPeriodEnd() == null) return false;
        var rows = entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(
                toSourceKind(contract.getContractKind()), contractId);
        return !recoveredPaidWindow(rows, contract.getCurrentPeriodEnd()).isEmpty();
    }

    private List<EntitlementEntity> recoveredPaidWindow(List<EntitlementEntity> rows, LocalDateTime currentEnd) {
        var bounded = rows.stream().filter(row -> currentEnd.equals(row.getValidUntil())).toList();
        return bounded.stream().anyMatch(current -> rows.stream().anyMatch(history ->
                history.getValidUntil() != null && history.getValidUntil().isBefore(current.getValidFrom())))
                ? bounded : List.of();
    }

    /** 回収で発行した現在の有限権利だけを、次の署名済み入金の区間へ延長する。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean extendRecoveredApprovedCheckout(UUID contractId, String subscriptionId,
                                                    Supplier<ApprovedPaidPeriod> verifiedPayment) {
        var contract = lockInvoiceContract(subscriptionId);
        if (contract == null || !contractId.equals(contract.getId()) || contract.getCurrentPeriodEnd() == null) return false;
        var source = toSourceKind(contract.getContractKind());
        var rows = entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(source, contractId);
        var currentEnd = contract.getCurrentPeriodEnd();
        var bounded = recoveredPaidWindow(rows, currentEnd);
        if (bounded.isEmpty()) return false;
        if (contract.getCancelledAt() != null
                || (contract.getStatus() != ContractStatus.ACTIVE && contract.getStatus() != ContractStatus.PAST_DUE)
                || rows.stream().anyMatch(row -> row.getDeletedAt() != null || row.getScopeKind() != contract.getScopeKind()
                    || !Objects.equals(row.getScopeId(), contract.getScopeId()))) {
            throw new IllegalStateException("回収済み契約の権利を延長できません");
        }
        var evidence = verifiedPayment.get();
        if (!isCheckoutMonthlyWindow(evidence.start(), evidence.end())) {
            throw new IllegalStateException("回収済み契約の次回支払期間が不正です");
        }
        LocalDateTime from = LocalDateTime.ofInstant(evidence.start(), ZoneOffset.UTC);
        LocalDateTime until = LocalDateTime.ofInstant(evidence.end(), ZoneOffset.UTC);
        if (!until.isAfter(currentEnd)) return true; // 古い通知や再送で期限と状態を巻き戻さない。
        if (from.isBefore(currentEnd)) throw new IllegalStateException("回収済み契約の支払期間が重複しています");
        var keys = bounded.stream().map(EntitlementEntity::getFeatureKey).toList();
        if (currentEnd.equals(from)) {
            bounded.forEach(row -> row.setValidUntil(until));
            entitlementRepository.saveAll(bounded);
        } else {
            // 飛んだ期間には権利を付与せず、実際に入金した区間から発行する。
            entitlementIssuanceService.issueAt(contract.getScopeKind(), contract.getScopeId(), contract.getOrganizationId(),
                    keys, source, contractId, from, until);
        }
        contract.setCurrentPeriodEnd(until);
        // 遅れて届いた過去の入金は、現在の請求に対する延滞を解消しない。
        Instant now = clock.instant();
        if (!now.isBefore(evidence.start()) && now.isBefore(evidence.end())) {
            contract.setStatus(ContractStatus.ACTIVE);
        }
        billingContractRepository.save(contract);
        evictAfterCommit(contract.getScopeKind(), contract.getScopeId(), keys);
        return true;
    }

    /** 月境界は JST、既存の契約・権利の DB 保存基準は UTC。 */
    private static boolean isCheckoutMonthlyWindow(Instant start, Instant end) {
        if (start == null || end == null) return false;
        var local = start.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE);
        return local.getDayOfMonth() == 1 && LocalTime.MIDNIGHT.equals(local.toLocalTime())
                && local.plusMonths(1).toInstant().equals(end);
    }

    /** 初回継続請求を照合した同じ取引内で、対象契約の初月権利を継続権利へ引き継ぐ。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void completeApprovedFirstRenewal(UUID contractId, String subscriptionId,
                                             Instant renewalStart, Instant renewalEnd,
                                             BooleanSupplier hasLaterPaymentFailure) {
        if (contractId == null || subscriptionId == null || subscriptionId.isBlank()
                || !isCheckoutMonthlyWindow(renewalStart, renewalEnd)) {
            throw new IllegalArgumentException("初回継続請求の対象期間が不正です");
        }
        LocalDateTime periodStart = LocalDateTime.ofInstant(renewalStart, ZoneOffset.UTC);
        LocalDateTime periodEnd = LocalDateTime.ofInstant(renewalEnd, ZoneOffset.UTC);
        BillingContractEntity contract = billingContractRepository.findByIdForUpdate(contractId)
                .orElseThrow(() -> new IllegalStateException("継続する契約が見つかりません"));
        // 所有照合で既に読み込んだ契約も、既存 invoice 処理と同じくロック後の値で判定する。
        entityManager.refresh(contract, LockModeType.PESSIMISTIC_WRITE);
        LocalDateTime currentPeriodEnd = contract.getCurrentPeriodEnd();
        boolean renewalPeriodCovered = currentPeriodEnd != null && !currentPeriodEnd.isBefore(periodEnd);
        if (contract.getDeletedAt() != null
                || (contract.getStatus() != ContractStatus.ACTIVE && contract.getStatus() != ContractStatus.PAST_DUE)
                || contract.getCancelledAt() != null
                || !Objects.equals(subscriptionId, contract.getPspSubscriptionRef())
                || (!Objects.equals(periodStart, currentPeriodEnd) && !renewalPeriodCovered)) {
            throw new IllegalStateException("継続請求と契約が一致しません");
        }
        List<EntitlementEntity> rows = entitlementRepository
                .findBySourceKindAndSourceRefIdAndRevokedAtIsNull(toSourceKind(contract.getContractKind()), contractId);
        // 過去の初回請求を投影しても、すでに回収済みの現行の有限権利は更新しない。
        boolean recoveredWindow = renewalPeriodCovered && currentPeriodEnd.isAfter(periodEnd)
                && rows.stream().anyMatch(row -> Objects.equals(row.getValidUntil(), currentPeriodEnd));
        for (EntitlementEntity row : rows) {
            if (!Objects.equals(row.getScopeKind(), contract.getScopeKind())
                    || !Objects.equals(row.getScopeId(), contract.getScopeId())
                    || row.getDeletedAt() != null
                    || !(Objects.equals(row.getValidUntil(), periodStart)
                        || (renewalPeriodCovered && row.getValidUntil() == null)
                        || (recoveredWindow && !row.getValidUntil().isAfter(currentPeriodEnd)))) {
                throw new IllegalStateException("初月の権利と継続請求が一致しません");
            }
        }
        if (recoveredWindow || (!renewalPeriodCovered && !clock.instant().isBefore(renewalEnd))) {
            return;
        }
        for (EntitlementEntity row : rows) {
            row.setValidUntil(null);
        }
        if (!rows.isEmpty()) {
            entitlementRepository.saveAll(rows);
        }
        // 後続の入金や支払失敗は、遅れて届いた初回入金で巻き戻さない。
        if (!renewalPeriodCovered) {
            boolean preservePastDue = contract.getStatus() == ContractStatus.PAST_DUE
                    && hasLaterPaymentFailure.getAsBoolean();
            contract.setCurrentPeriodEnd(periodEnd);
            if (!preservePastDue) {
                contract.setStatus(ContractStatus.ACTIVE);
            }
            billingContractRepository.save(contract);
        }
        evictAfterCommit(contract.getScopeKind(), contract.getScopeId(),
                rows.stream().map(EntitlementEntity::getFeatureKey).toList());
    }

    /**
     * 退会 purge 確定時の USER スコープ契約一括解約（AC-45・設計書 03 §8）。
     *
     * <p>PENDING/ACTIVE/PAST_DUE の USER スコープ契約を全て CANCELLED＋pointer 物理 DELETE＋
     * 由来 entitlements revoke＋evict する（撤回窓は閉じており復活不可で問題ない）。
     * <b>Stripe サブスクの即時解約は本メソッドの外</b>（{@link BillingPurgeEventListener}・tx 外）で行うため、
     * 有償契約の {@code psp_subscription_ref} 集合を返す。</p>
     *
     * <p>{@code REQUIRES_NEW}: {@code @TransactionalEventListener(AFTER_COMMIT)} から呼ばれる書き込みは
     * 完了済み tx への参加では silent no-op になるため独立 tx で行う（memory
     * {@code feedback_transactional_event_listener_requires_new} の掟）。</p>
     *
     * @return 即時解約すべき有償契約の Stripe Subscription ID 集合
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public List<String> cancelAllUserContractsForPurge(Long userId) {
        LocalDateTime now = LocalDateTime.now(clock);
        List<BillingContractEntity> contracts = billingContractRepository
                .findByScopeKindAndScopeIdAndStatusInAndDeletedAtIsNull(
                        EntitlementScopeKind.USER, userId,
                        List.of(ContractStatus.PENDING, ContractStatus.ACTIVE, ContractStatus.PAST_DUE));
        if (contracts.isEmpty()) {
            return List.of();
        }

        // ★PR6a AC-72b: 発行する SQL は<b>契約数 M に比例しない</b>本数に畳む。契約ごとに
        //   save / entitlement 検索 を出していた旧実装は M に比例して増えていた。
        //   ただし「解約が実際に行われること」（AC-45・GDPR 要件）を落としてはならない。両立させるため、
        //   DB への書き込みは一括 UPDATE で行い、読み出し済みエンティティは<b>切り離してから</b>
        //   同じ値へ揃える（切り離し済みなので dirty checking による追加 UPDATE は発生しない）。
        List<String> paidSubscriptionRefs = new ArrayList<>();
        List<UUID> contractIds = new ArrayList<>();
        Set<EntitlementSourceKind> sourceKinds = new LinkedHashSet<>();
        for (BillingContractEntity contract : contracts) {
            if (contract.getPspSubscriptionRef() != null) {
                paidSubscriptionRefs.add(contract.getPspSubscriptionRef());
            }
            contractIds.add(contract.getId());
            sourceKinds.add(toSourceKind(contract.getContractKind()));
        }

        // ★PR6a AC-16（D3）: 検疫中でも退会 purge は通す（止めると退会者に課金と権利が残り
        //   GDPR 要件を破るため、検疫より purge を優先する）。孤児を作らないよう、非終端 operation を
        //   同一トランザクションで CANCELLED へ終端化してから pointer を削除する。
        billingContractOperationSagaService.terminateNonTerminalAndReleaseAll(contractIds);

        // 由来 entitlements の revoke は「1本の検索＋1本の一括 UPDATE」に畳む（AC-72 / AC-72b）。
        Set<String> revokedKeys = new LinkedHashSet<>();
        List<EntitlementEntity> revokedRows = entitlementRepository
                .findBySourceKindInAndSourceRefIdInAndRevokedAtIsNull(sourceKinds, contractIds);
        if (!revokedRows.isEmpty()) {
            List<UUID> entitlementIds = new ArrayList<>(revokedRows.size());
            for (EntitlementEntity e : revokedRows) {
                revokedKeys.add(e.getFeatureKey());
                entitlementIds.add(e.getId());
            }
            entitlementRepository.bulkRevokeByIds(entitlementIds, now, null);
        }

        // 契約の CANCELLED 化。エンティティを1件ずつ書き換えて flush させると M 本の UPDATE が出るため、
        // 一括 UPDATE 1本で書く。この呼び出しは永続化コンテキストを切り離す（clearAutomatically）。
        billingContractRepository.bulkCancelForPurge(contractIds, ContractStatus.CANCELLED, now);

        // ★AC-45: 一括 UPDATE は読み出し済みエンティティへ反映されない。切り離し済みの
        //   オブジェクトを DB と同じ状態へ揃える（ここでの setter は detached なので SQL を生まない）。
        //   これを省くと「SQL は減ったが呼び出し元から見ると解約されていない」という、
        //   退会者に課金と権利が残る最悪の形になる。
        for (BillingContractEntity contract : contracts) {
            contract.setStatus(ContractStatus.CANCELLED);
            contract.setCancelledAt(now);
        }
        for (EntitlementEntity e : revokedRows) {
            e.setRevokedAt(now);
            e.setRevokedBy(null);
        }

        // アクティブ契約スロットの解放は<b>スロット単位のまま</b>据え置く（AC-70）。
        // active_contract_pointers は契約ごとに高々1行であり、1契約1スロットの対応を崩すと
        // 「自分のスロットだけを消す」という他経路（単一契約の解約・引継の付け替え）と
        // 意味がずれる。purge の対象契約数ぶん DELETE が出るが、この表は AC-72b が
        // 計測する4表（billing_contracts / entitlements / 契約操作 lease / operations）に含まれない。
        for (BillingContractEntity contract : contracts) {
            String slotAddonKey = contract.getContractKind() == ContractKind.ADDON
                    ? contract.getFeatureKey() : "";
            activeContractPointerRepository.hardDeleteBySlot(
                    EntitlementScopeKind.USER, userId, contract.getContractKind(), slotAddonKey);
        }

        evictAfterCommit(EntitlementScopeKind.USER, userId, revokedKeys);
        return paidSubscriptionRefs;
    }

    /**
     * 柱③-B: 退会予定ユーザーが<b>実質決済者（payer）</b>である TEAM/ORG 契約を検出する
     * （設計書 {@code billing_payer_handover_design.md} §1.2・§5.1・AC-3）。
     *
     * <p><b>根本原因（§1.2）</b>: {@link #cancelAllUserContractsForPurge} は
     * {@code scope_kind=USER} 固定で検索するため、ある個人が TEAM/ORG 契約の実質 payer であっても
     * この条件には一切引っかからない。結果、<b>退会30日後の物理匿名化を経てもなお、TEAM/ORG 契約は
     * 退会者個人の Stripe Customer への課金を止めずに継続する</b>。本メソッドはその検出漏れを
     * {@code payer_user_id} 起点のクエリで塞ぐ。</p>
     *
     * <p><b>絞り込み（§5.1・R2-P1-6）</b>: {@code psp_subscription_ref} と {@code current_period_end} が
     * ともに非 NULL の契約のみを返す。引継フロー（{@code trial_end} 方式）は「Stripe 側に実在する
     * サブスクの期末」を前提とするため、無償契約や PSP 未作成の {@code PENDING} 契約には適用できない
     * （それらは Stripe 操作を伴わない「payer 概念のみの更新」という別経路で扱う）。</p>
     *
     * <p><b>なぜ本メソッドが解約まで行わないか（PR 分割の境界）</b>: 検出した TEAM/ORG 契約を
     * その場で解約してはならない。§5.4 の原則により、引継要求が非終端
     * （{@code REQUESTED}/{@code ACCEPTED}/{@code REQUIRES_PAYMENT_METHOD}/{@code SWITCHING}/
     * {@code PARTIALLY_COMPLETED}/{@code MANUAL_INTERVENTION}）の間は purge 側の期末解約フォールバックを
     * <b>発火させてはならない</b>からである（引継が進行中の契約を purge が横から解約すると、
     * 承諾済みの新 payer ごと契約を失う）。またフォールバックは USER 契約のような即時解約ではなく
     * <b>期末解約</b>（{@code cancelAtPeriodEnd}）である（§5.3）。この分岐を担う退会ハンドラの実装は
     * PR-3（{@code WithdrawalStripeHandler} / {@code cancelAllForPayerOnWithdrawal}）のスコープであり、
     * 本メソッドはその<b>検出面のみ</b>を PR-2 として先行提供する。</p>
     *
     * @param payerUserId 退会予定ユーザー（{@code payer_user_id} 一致）
     * @return 引継の適用対象となる TEAM/ORG 契約（該当なしなら空）。
     *         D-1（API 境界）によりエンティティではなく {@link HandoverTargetContract} で返す
     */
    @Transactional(readOnly = true)
    public List<HandoverTargetContract> findHandoverTargetContractsForPayer(Long payerUserId) {
        return billingContractRepository
                .findByPayerUserIdAndScopeKindInAndStatusInAndPspSubscriptionRefIsNotNullAndCurrentPeriodEndIsNotNullAndDeletedAtIsNull(
                        payerUserId,
                        List.of(EntitlementScopeKind.TEAM, EntitlementScopeKind.ORG),
                        List.of(ContractStatus.PENDING, ContractStatus.ACTIVE, ContractStatus.PAST_DUE))
                .stream()
                .map(contract -> new HandoverTargetContract(
                        contract.getId(),
                        contract.getScopeKind(),
                        contract.getScopeId(),
                        contract.getStatus(),
                        contract.getPspSubscriptionRef()))
                .toList();
    }

    /**
     * 残債1（GDPR purge retry）: 退会 purge で CANCELLED 済みだが Stripe 即時解約が未確認の USER スコープ
     * 有償契約の Subscription ID 一覧を返す。
     *
     * <p>{@link #cancelAllUserContractsForPurge} は status IN (PENDING, ACTIVE, PAST_DUE) の契約のみを
     * 対象にするため、DB 遷移が既に完了した（＝status=CANCELLED になった）契約は 2 回目以降の呼び出しで
     * 対象外になる（意図した冪等性）。しかし「DB は CANCELLED 済みだが直前の Stripe 即時解約 API 呼び出しが
     * 失敗した」契約は、その冪等性ゆえに再度 {@link #cancelAllUserContractsForPurge} を呼んでも
     * subscriptionRef を再取得できない（Stripe だけ取り残される穴）。本メソッドは
     * {@link BillingContractRepository#findByScopeKindAndScopeIdAndStatusAndPspSubscriptionRefIsNotNullAndDeletedAtIsNull}
     * でこの「Stripe だけ取り残された」契約を発見し、{@code BillingPurgeEventListener#retryPurge} が
     * Stripe 解約を再試行できるようにする。</p>
     *
     * @param userId 対象ユーザー ID
     * @return Stripe 解約が未確認の Subscription ID 一覧（重複なし）
     */
    @Transactional(readOnly = true)
    public List<String> findPurgedPaidSubscriptionRefsPendingStripeCancel(Long userId) {
        return billingContractRepository
                .findByScopeKindAndScopeIdAndStatusAndPspSubscriptionRefIsNotNullAndDeletedAtIsNull(
                        EntitlementScopeKind.USER, userId, ContractStatus.CANCELLED)
                .stream()
                .map(BillingContractEntity::getPspSubscriptionRef)
                .distinct()
                .toList();
    }

    /**
     * D-3 有償解約: 期末解約予約（{@code cancel_at_period_end}）＋entitlements の {@code valid_until} を
     * {@code current_period_end} へ（webhook 未達でも期末に自動失効する保険・半開区間）。契約は ACTIVE のまま
     * {@code cancelled_at} をセットする（{@code customer.subscription.deleted} で EXPIRED＋残 revoke）。
     */
    private ContractResult cancelPaidAtPeriodEnd(
            EntitlementScopeKind scopeKind, Long scopeId, BillingContractEntity contract,
            Long operatorUserId, LocalDateTime now,
            PreparedCustomerLink prepared) {

        // ★PR6a（AC-15 陽性対照・第6隊）: 旧経路の有償期末解約も operation Saga に載せる。
        //   「Stripe を伴う契約変更は必ず billing_contract_operations に痕跡が残る」という不変条件を
        //   旧経路だけ免除すると、pointer 排他（AC-3/AC-14）も停止窓の回収（D8）も旧経路からは
        //   素通りされてしまう。version CAS は旧 API が version を受け取らないため行わない（null）。
        //   Stripe 呼び出しは既存呼び出し元の挙動を変えない 1 引数版のまま（AC-39）。
        //   なお本メソッドは cancelContract の更新 tx 内にあるため tx1/tx2 は呼び出し元の
        //   トランザクションへ参加する（D1 の分割が実際に効くのは PR6a の新エンドポイント経路である）。
        BillingContractOperationSagaService.OperationReservation reservation =
                billingContractOperationSagaService.reserve(
                        new BillingContractOperationSagaService.ReserveCommand(
                                contract.getId(), BillingOperationKind.CANCEL, null,
                                BillingOperationActorKind.USER, operatorUserId, null), prepared);
        billingContractOperationSagaService.markCallingStripe(reservation.operationId());

        // 【設計注記（検分5番・判断済み）】gateway 呼び出しは cancelContract の更新 tx 内で行う。
        // 「Stripe 呼び出し→tx 更新」への再構成は、無償/有償が共有する cancelContract 経路（IDOR 検証→
        // ガード→分岐）の分解を要し P1 経路の回帰リスクが高いため現状維持とする。整合性は以下で担保される:
        //  - Stripe 失敗 → 例外で更新 tx をロールバックし、契約・operation・pointer の変更は残さない。
        //  - Stripe 成功後に tx ロールバック → DB は解約予約なしのままだが、Stripe の cancel_at_period_end は
        //    有効なため期末に customer.subscription.deleted webhook が届き、expireSubscriptionContract が
        //    EXPIRED＋pointer DELETE＋残 revoke で自己修復する（webhook 自己修復）。
        //  - cancelAtPeriodEnd は Stripe 冪等キー付きで再送安全（AC-46 の二重解約ガードとも二層）。
        Instant periodEnd = billingPaymentGateway.cancelAtPeriodEnd(contract.getPspSubscriptionRef());
        LocalDateTime periodEndLdt = periodEnd != null
                ? LocalDateTime.ofInstant(periodEnd, clock.getZone())
                : contract.getCurrentPeriodEnd();

        contract.setCancelledAt(now);
        if (periodEndLdt != null) {
            contract.setCurrentPeriodEnd(periodEndLdt);
        }
        billingContractRepository.save(contract);

        // 由来 entitlements の valid_until を期末に（半開区間 [from, periodEnd)・保険）。
        List<EntitlementEntity> rows = entitlementRepository
                .findBySourceKindAndSourceRefIdAndRevokedAtIsNull(toSourceKind(contract.getContractKind()), contract.getId());
        List<String> stillActiveKeys = new ArrayList<>();
        for (EntitlementEntity e : rows) {
            e.setValidUntil(periodEndLdt);
            stillActiveKeys.add(e.getFeatureKey());
        }
        if (!rows.isEmpty()) {
            entitlementRepository.saveAll(rows);
        }
        evictAfterCommit(scopeKind, scopeId, stillActiveKeys);

        ContractResult result = new ContractResult(contract.getId(), scopeKind, scopeId, contract.getContractKind(),
                contract.getPlanKey(), contract.getFeatureKey(), ContractStatus.ACTIVE,
                contract.getMemberCountSnapshot(), contract.getBandNoSnapshot(), contract.getPriceJpySnapshot(),
                contract.getContractedAt(), periodEndLdt, null,
                new ArrayList<>(stillActiveKeys), List.of());
        // APPLIED へ確定させ、同一トランザクションで pointer を解放する（AC-7）。
        // 第2引数の供給子は DB を書き換えない（組み立て済みの結果を返すだけ）ため、
        // 収束時もそのまま返してよい（再検分 P1 の「反映の再適用」には当たらない）。
        return billingContractOperationSagaService.applyAndFinalize(
                reservation.operationId(), () -> result, () -> result);
    }

    /** 契約が既に ACTIVE のときの結果組み立て（冪等 no-op 用）。 */
    private ContractResult activeResult(BillingContractEntity contract, List<String> grantedKeys) {
        return new ContractResult(contract.getId(), contract.getScopeKind(), contract.getScopeId(),
                contract.getContractKind(), contract.getPlanKey(), contract.getFeatureKey(), contract.getStatus(),
                contract.getMemberCountSnapshot(), contract.getBandNoSnapshot(), contract.getPriceJpySnapshot(),
                contract.getContractedAt(), contract.getCurrentPeriodEnd(), null,
                new ArrayList<>(grantedKeys), List.of());
    }

    /** 契約の発行対象 feature_key を解決する（PLAN=プラン所属機能／ADDON=当該 feature・enabled 再検証しない）。 */
    private List<String> resolveFeatureKeys(BillingContractEntity contract) {
        if (contract.getContractKind() == ContractKind.ADDON) {
            return contract.getFeatureKey() == null ? List.of() : List.of(contract.getFeatureKey());
        }
        List<String> keys = new ArrayList<>();
        for (PlanFeatureEntity pf : planFeatureRepository.findByPlanKey(contract.getPlanKey())) {
            keys.add(pf.getFeatureKey());
        }
        return keys;
    }

    /** pointer UNIQUE 競合時、既存スロットの契約が PENDING なら 016、それ以外（ACTIVE 等）は 006 を投げる。 */
    private BusinessException pendingOrActiveConflict(
            EntitlementScopeKind scopeKind, Long scopeId, ContractKind contractKind,
            String slotAddonKey, DataIntegrityViolationException cause) {
        ContractStatus existing = activeContractPointerRepository
                .findByScopeKindAndScopeIdAndContractKindAndAddonFeatureKey(scopeKind, scopeId, contractKind, slotAddonKey)
                .flatMap(p -> billingContractRepository.findByIdAndDeletedAtIsNull(p.getContractId()))
                .map(BillingContractEntity::getStatus)
                .orElse(null);
        if (existing == ContractStatus.PENDING) {
            return new BusinessException(EntitlementErrorCode.CONTRACT_PENDING_PAYMENT, cause);
        }
        return new BusinessException(EntitlementErrorCode.CONTRACT_ALREADY_ACTIVE, cause);
    }

    // ============================================================
    // 内部ヘルパ
    // ============================================================

    /**
     * キャッシュ evict を<b>トランザクション確定後（AFTER_COMMIT）</b>に実行する（設計書 02 §8・03 §5）。
     *
     * <p><b>なぜ commit 前に呼んではいけないか</b>: revoke/ダウングレードの書き込みがまだコミットされていない
     * 時点で evict すると、evict と commit の隙に別スレッドの {@code isEntitled} がキャッシュミス→
     * READ_COMMITTED 下で<b>未コミットの revoke が見えない DB</b> を読み→stale な {@code entitled=true} を
     * 最大 TTL 秒（60 秒）再ポピュレートしてしまう（取消の即時反映というセキュリティ性質を弱める・
     * memory {@code feedback_security_invalidation_rolled_back_by_same_tx_throw} の類型）。よって
     * <b>コミット確定後にのみ evict</b> する（ロールバック時は {@code afterCommit} が呼ばれないため evict しない）。</p>
     *
     * <p>トランザクション同期が無い文脈（単体テスト等）では即時 evict にフォールバックする。</p>
     */
    private void evictAfterCommit(EntitlementScopeKind scopeKind, Long scopeId, Collection<String> featureKeys) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cacheEvictor.evictScopeFeatures(scopeKind, scopeId, featureKeys);
                }
            });
        } else {
            cacheEvictor.evictScopeFeatures(scopeKind, scopeId, featureKeys);
        }
    }

    /** 子リソース（contractId）→ 所属スコープを解決し、パスのスコープと一致検証する（IDOR 二重防御・03 §2）。 */
    private BillingContractEntity loadContractInScope(
            EntitlementScopeKind scopeKind, Long scopeId, UUID contractId) {
        BillingContractEntity contract = billingContractRepository.findByIdAndDeletedAtIsNull(contractId)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        if (contract.getScopeKind() != scopeKind || !contract.getScopeId().equals(scopeId)) {
            // 他スコープの契約 ID は存在自体を明かさず 404 秘匿。
            throw new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND);
        }
        return contract;
    }

    private ValidatedPlan validatePlanAndResolveFeatures(String planKey) {
        if (planKey == null || planKey.isBlank()) {
            throw new BusinessException(EntitlementErrorCode.PLAN_NOT_FOUND);
        }
        PlanEntity plan = planRepository.findAllById(List.of(planKey)).stream().findFirst().orElse(null);
        if (plan == null || !Boolean.TRUE.equals(plan.getEnabled())) {
            throw new BusinessException(EntitlementErrorCode.PLAN_NOT_FOUND);
        }
        List<String> keys = new ArrayList<>();
        for (PlanFeatureEntity pf : planFeatureRepository.findByPlanKey(plan.getPlanKey())) {
            keys.add(pf.getFeatureKey());
        }
        return new ValidatedPlan(plan, keys);
    }

    private record ValidatedPlan(PlanEntity plan, List<String> featureKeys) { }

    private void validateAddonFeature(String featureKey) {
        if (featureKey == null || featureKey.isBlank()) {
            throw new BusinessException(EntitlementErrorCode.FEATURE_NOT_FOUND);
        }
        FeatureCatalogEntity feature = featureCatalogRepository.findById(featureKey).orElse(null);
        if (feature == null || !Boolean.TRUE.equals(feature.getEnabled())) {
            throw new BusinessException(EntitlementErrorCode.FEATURE_NOT_FOUND);
        }
        if (!Boolean.TRUE.equals(feature.getAddonAvailable())) {
            throw new BusinessException(EntitlementErrorCode.ADDON_NOT_AVAILABLE);
        }
    }

    /** 発行元契約に紐づく未取消 entitlements を全 revoke し、対象 feature_key 集合を返す（AC-20）。 */
    private List<String> revokeEntitlementsOfContract(
            BillingContractEntity contract, Long operatorUserId, LocalDateTime now) {
        EntitlementSourceKind sourceKind = toSourceKind(contract.getContractKind());
        List<EntitlementEntity> rows = entitlementRepository
                .findBySourceKindAndSourceRefIdAndRevokedAtIsNull(sourceKind, contract.getId());
        List<String> revokedKeys = new ArrayList<>();
        for (EntitlementEntity e : rows) {
            e.setRevokedAt(now);
            e.setRevokedBy(operatorUserId);
            revokedKeys.add(e.getFeatureKey());
        }
        if (!rows.isEmpty()) {
            entitlementRepository.saveAll(rows);
        }
        return revokedKeys;
    }

    /** 不在holdのgap lockで別scopeの初回販売を待ち合わせない。販売予約だけに適用する。 */
    private TransactionTemplate saleTransaction() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        return transaction;
    }

    private TransactionTemplate writeTransaction() {
        return new TransactionTemplate(transactionManager);
    }

    private enum PricingMode { PRICE, GRANT_BAND }

    /**
     * 書き込み TX の外で先に済ませた「プラン検証＋価格（または手動付与の帯）」の結果。
     * 検証・価格の失敗は握りつぶさず保持し、TX 内で従来と同じ位置（認可・状態検査の後）の
     * {@code requireValidated}/{@code requirePrice} で必ず再送出する（エラーの優先順位を変えない）。
     */
    private record PlanPricing(ValidatedPlan validated, BusinessException validationFailure,
                               BillingPriceResolver.ResolvedPlanPrice price, BusinessException priceFailure,
                               Short grantBand) {
        ValidatedPlan requireValidated() {
            if (validationFailure != null) {
                throw validationFailure;
            }
            return validated;
        }

        BillingPriceResolver.ResolvedPlanPrice requirePrice() {
            if (priceFailure != null) {
                throw priceFailure;
            }
            return price;
        }
    }

    private PlanPricing preparePlanPricing(
            String planKey, EntitlementScopeKind scopeKind, Long scopeId, PricingMode mode) {
        ValidatedPlan validated;
        try {
            validated = validatePlanAndResolveFeatures(planKey);
        } catch (BusinessException e) {
            return new PlanPricing(null, e, null, null, null);
        }
        if (mode == PricingMode.GRANT_BAND) {
            return new PlanPricing(validated, null, null, null,
                    billingPriceResolver.resolveGrantBand(validated.plan(), scopeKind, scopeId));
        }
        try {
            return new PlanPricing(validated, null,
                    billingPriceResolver.resolvePlanPrice(validated.plan(), scopeKind, scopeId), null, null);
        } catch (BusinessException e) {
            return new PlanPricing(validated, null, null, e, null);
        }
    }

    private static EntitlementSourceKind toSourceKind(ContractKind contractKind) {
        return contractKind == ContractKind.ADDON
                ? EntitlementSourceKind.ADDON : EntitlementSourceKind.PLAN;
    }
}
