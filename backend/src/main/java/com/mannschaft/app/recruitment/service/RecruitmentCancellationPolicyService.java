package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.recruitment.CancellationFeeType;
import com.mannschaft.app.recruitment.RecruitmentErrorCode;
import com.mannschaft.app.recruitment.RecruitmentMapper;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.dto.CancellationFeeEstimateResponse;
import com.mannschaft.app.recruitment.dto.CancellationPolicyResponse;
import com.mannschaft.app.recruitment.dto.CancellationPolicyTierRequest;
import com.mannschaft.app.recruitment.dto.CancellationPolicyTierResponse;
import com.mannschaft.app.recruitment.dto.CreateCancellationPolicyRequest;
import com.mannschaft.app.recruitment.dto.UpdateCancellationPolicyRequest;
import com.mannschaft.app.recruitment.entity.RecruitmentCancellationPolicyEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentCancellationPolicyTierEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentListingEntity;
import com.mannschaft.app.recruitment.repository.RecruitmentCancellationPolicyRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentCancellationPolicyTierRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * F03.11 募集型予約: キャンセルポリシー＋料金計算サービス (Phase 5a)。
 *
 * - §3.10〜§3.11 ポリシー/段階の CRUD
 * - §5.9 キャンセル料計算ロジック (純粋関数)
 * - §9.9 試算 API
 * - §14.11 fee_amount は INSERT 後 UPDATE 禁止 (Entity 側で保証)
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class RecruitmentCancellationPolicyService {

    private static final int MAX_TIER_COUNT = 4;

    private final RecruitmentCancellationPolicyRepository policyRepository;
    private final RecruitmentCancellationPolicyTierRepository tierRepository;
    private final AccessControlService accessControlService;
    private final RecruitmentMapper mapper;
    private final ScopeLifecycleLockService scopeLifecycleLockService;

    // ===========================================
    // CRUD
    // ===========================================

    public List<CancellationPolicyResponse> listByScope(RecruitmentScopeType scopeType, Long scopeId, Long userId) {
        accessControlService.checkAdminOrAbove(userId, scopeId, scopeType.name());
        List<RecruitmentCancellationPolicyEntity> policies =
                policyRepository.findByScopeTypeAndScopeIdOrderByCreatedAtDesc(scopeType, scopeId);
        if (policies.isEmpty()) {
            return List.of();
        }

        Map<Long, List<RecruitmentCancellationPolicyTierEntity>> tiersByPolicy = tierRepository
                .findByPolicyScope(scopeType, scopeId).stream()
                .collect(Collectors.groupingBy(RecruitmentCancellationPolicyTierEntity::getPolicyId));
        Set<Long> usedPolicyIds = policyRepository.findUsedPolicyIdsByScope(scopeType.name(), scopeId).stream()
                .map(Number::longValue)
                .collect(Collectors.toSet());
        return policies.stream()
                .map(policy -> buildPolicyResponse(policy, tiersByPolicy.getOrDefault(policy.getId(), List.of()),
                        usedPolicyIds.contains(policy.getId())))
                .toList();
    }

    /**
     * ポリシーの認可入力（スコープ）。
     *
     * @param scopeType ポリシーのスコープ種別
     * @param scopeId   ポリシーのスコープ ID
     */
    public record PolicyScope(RecruitmentScopeType scopeType, Long scopeId) {
    }

    /**
     * 認可の前にポリシーのスコープを解決する（readOnly・自ドメインのみ）。
     *
     * @param policyId ポリシー ID
     * @return ポリシーのスコープ
     * @throws BusinessException 不在・論理削除済みは {@code LISTING_NOT_FOUND}(404)
     */
    public PolicyScope resolvePolicyScope(Long policyId) {
        RecruitmentCancellationPolicyEntity policy = policyRepository.findById(policyId)
                .orElseThrow(() -> new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND));
        return new PolicyScope(policy.getScopeType(), policy.getScopeId());
    }

    /**
     * ポリシー詳細を返す（<b>tx 本体</b>。認可は {@link RecruitmentMoneyFacade#getPolicy} が tx の外で済ませる）。
     * 認可の後にポリシーを読み直し、不在（認可の後に論理削除された）なら {@code LISTING_NOT_FOUND}(404)。
     * ポリシーのスコープ列は不変という前提。
     */
    public CancellationPolicyResponse getPolicy(Long policyId) {
        RecruitmentCancellationPolicyEntity policy = policyRepository.findById(policyId)
                .orElseThrow(() -> new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND));
        return buildPolicyResponse(policy);
    }

    @Transactional
    public CancellationPolicyResponse createPolicy(
            RecruitmentScopeType scopeType, Long scopeId, Long userId,
            CreateCancellationPolicyRequest request) {
        accessControlService.checkAdminOrAbove(userId, scopeId, scopeType.name());

        validateTierRequests(request.getTiers(), request.getFreeUntilHoursBefore());

        RecruitmentCancellationPolicyEntity policy = RecruitmentCancellationPolicyEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .policyName(request.getPolicyName())
                .freeUntilHoursBefore(request.getFreeUntilHoursBefore())
                .isTemplatePolicy(Boolean.TRUE.equals(request.getIsTemplatePolicy()))
                .createdBy(userId)
                .build();
        RecruitmentCancellationPolicyEntity savedPolicy = policyRepository.save(policy);

        if (request.getTiers() != null) {
            for (CancellationPolicyTierRequest tierReq : request.getTiers()) {
                tierRepository.save(RecruitmentCancellationPolicyTierEntity.builder()
                        .policyId(savedPolicy.getId())
                        .tierOrder(tierReq.getTierOrder())
                        .appliesAtOrBeforeHours(tierReq.getAppliesAtOrBeforeHours())
                        .feeType(tierReq.getFeeType())
                        .feeValue(tierReq.getFeeValue())
                        .build());
            }
        }

        log.info("F03.11 キャンセルポリシー作成: id={}, scope={}/{}, tiers={}",
                savedPolicy.getId(), scopeType, scopeId,
                request.getTiers() != null ? request.getTiers().size() : 0);
        return buildPolicyResponse(savedPolicy);
    }

    /**
     * ポリシーを編集する（<b>tx 本体</b>。認可は {@link RecruitmentMoneyFacade#updatePolicy} が tx の外で済ませる）。
     * 認可の後にポリシーを読み直し、不在なら {@code LISTING_NOT_FOUND}(404) で DB 不変。
     * テンプレートでないポリシーの 400 は認可の後（状態を越境者に見せない）。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CancellationPolicyResponse updatePolicy(Long policyId, UpdateCancellationPolicyRequest request,
            PolicyScope expectedScope, long expectedGeneration) {
        RecruitmentCancellationPolicyEntity policy = lockScopedPolicy(policyId, expectedScope, expectedGeneration);

        requireUnused(policyId);
        // テンプレートポリシーのみ編集可
        if (!Boolean.TRUE.equals(policy.getIsTemplatePolicy())) {
            throw new BusinessException(RecruitmentErrorCode.INVALID_CANCELLATION_POLICY);
        }

        Integer freeUntil = request.getFreeUntilHoursBefore();
        int effectiveFreeUntil = freeUntil != null ? freeUntil : policy.getFreeUntilHoursBefore();
        List<RecruitmentCancellationPolicyTierEntity> retainedTiers = request.getTiers() == null
                ? tierRepository.findByPolicyIdOrderByTierOrderAsc(policyId)
                : List.of();
        if (freeUntil != null && retainedTiers.stream()
                .anyMatch(tier -> tier.getAppliesAtOrBeforeHours() >= effectiveFreeUntil)) {
            throw new BusinessException(RecruitmentErrorCode.INVALID_CANCELLATION_POLICY);
        }
        validateTierRequests(request.getTiers(), effectiveFreeUntil);

        if (freeUntil != null || request.getPolicyName() != null) {
            policy.updateForTemplate(request.getPolicyName(), freeUntil);
            policyRepository.save(policy);
        }

        if (request.getTiers() != null) {
            tierRepository.deleteByPolicyId(policyId);
            for (CancellationPolicyTierRequest tierReq : request.getTiers()) {
                tierRepository.save(RecruitmentCancellationPolicyTierEntity.builder()
                        .policyId(policyId)
                        .tierOrder(tierReq.getTierOrder())
                        .appliesAtOrBeforeHours(tierReq.getAppliesAtOrBeforeHours())
                        .feeType(tierReq.getFeeType())
                        .feeValue(tierReq.getFeeValue())
                        .build());
            }
        }

        log.info("F03.11 キャンセルポリシー更新: id={}", policyId);
        List<RecruitmentCancellationPolicyTierEntity> tiers = request.getTiers() == null
                ? retainedTiers
                : tierRepository.findByPolicyIdOrderByTierOrderAsc(policyId);
        return buildPolicyResponse(policy, tiers, false);
    }

    /**
     * ポリシーを論理削除する（<b>tx 本体</b>。認可は {@link RecruitmentMoneyFacade#archivePolicy} が tx の外で済ませる）。
     * 認可の後にポリシーを読み直し、不在（先に論理削除された）なら {@code LISTING_NOT_FOUND}(404)。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void archivePolicy(Long policyId, PolicyScope expectedScope, long expectedGeneration) {
        RecruitmentCancellationPolicyEntity policy = lockScopedPolicy(policyId, expectedScope, expectedGeneration);

        requireUnused(policyId);
        policy.softDelete();
        policyRepository.save(policy);
        log.info("F03.11 キャンセルポリシー削除: id={}", policyId);
    }

    /** 認可時と同じスコープを、共通ロック→ポリシー行の順で固定する。 */
    private RecruitmentCancellationPolicyEntity lockScopedPolicy(
            Long policyId, PolicyScope expectedScope, long expectedGeneration) {
        scopeLifecycleLockService.lockAndCheckGeneration(ScopeLifecycleKind.valueOf(expectedScope.scopeType().name()),
                expectedScope.scopeId(), expectedGeneration, RecruitmentErrorCode.LISTING_NOT_FOUND);
        RecruitmentCancellationPolicyEntity policy = policyRepository.findByIdForUpdate(policyId)
                .orElseThrow(() -> new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND));
        if (policy.getScopeType() != expectedScope.scopeType()
                || !java.util.Objects.equals(policy.getScopeId(), expectedScope.scopeId())) {
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
        return policy;
    }

    /**
     * テンプレートの新規参照を検証する。参照登録とポリシーの保守は同じ行ロックで直列化する。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void validateTemplatePolicyForUpdate(Long policyId, RecruitmentScopeType scopeType, Long scopeId) {
        requireTemplatePolicyForUpdate(policyId, scopeType, scopeId);
    }

    private RecruitmentCancellationPolicyEntity requireTemplatePolicyForUpdate(
            Long policyId, RecruitmentScopeType scopeType, Long scopeId) {
        RecruitmentCancellationPolicyEntity policy = requireScopedPolicyForUpdate(policyId, scopeType, scopeId);
        if (!Boolean.TRUE.equals(policy.getIsTemplatePolicy())) {
            throw new BusinessException(RecruitmentErrorCode.INVALID_CANCELLATION_POLICY);
        }
        return policy;
    }

    /** テンプレート適用時に、有効な参照から募集所有のポリシーと段階を作成する。 */
    @Transactional(propagation = Propagation.MANDATORY)
    Long snapshotTemplatePolicy(Long policyId, RecruitmentScopeType scopeType, Long scopeId, Long userId) {
        if (policyId == null) {
            return null;
        }
        return copyForListing(requireTemplatePolicyForUpdate(policyId, scopeType, scopeId), userId);
    }

    /**
     * 通常の募集保存は既存の指定 ID を保持する。募集用ポリシーは同時に複数の募集へ割り当てない。
     * 既存募集が現在の ID を再送した場合は同じ条件を使う。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    void validateListingPolicyAssignment(Long policyId, Long currentPolicyId,
            RecruitmentScopeType scopeType, Long scopeId) {
        RecruitmentCancellationPolicyEntity policy = requireScopedPolicyForUpdate(policyId, scopeType, scopeId);
        if (!Boolean.TRUE.equals(policy.getIsTemplatePolicy()) && !policyId.equals(currentPolicyId)
                && isInUse(policyId)) {
            throw new BusinessException(RecruitmentErrorCode.INVALID_CANCELLATION_POLICY);
        }
    }

    private RecruitmentCancellationPolicyEntity requireScopedPolicyForUpdate(
            Long policyId, RecruitmentScopeType scopeType, Long scopeId) {
        return policyRepository.findByIdAndScopeTypeAndScopeId(policyId, scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(RecruitmentErrorCode.INVALID_CANCELLATION_POLICY));
    }

    private Long copyForListing(RecruitmentCancellationPolicyEntity original, Long userId) {
        RecruitmentCancellationPolicyEntity copied = policyRepository.save(RecruitmentCancellationPolicyEntity.builder()
                .scopeType(original.getScopeType())
                .scopeId(original.getScopeId())
                .policyName(original.getPolicyName())
                .freeUntilHoursBefore(original.getFreeUntilHoursBefore())
                .isTemplatePolicy(false)
                .createdBy(userId)
                .build());
        List<RecruitmentCancellationPolicyTierEntity> tiers =
                tierRepository.findByPolicyIdOrderByTierOrderAsc(original.getId());
        for (RecruitmentCancellationPolicyTierEntity tier : tiers) {
            tierRepository.save(RecruitmentCancellationPolicyTierEntity.builder()
                    .policyId(copied.getId())
                    .tierOrder(tier.getTierOrder())
                    .appliesAtOrBeforeHours(tier.getAppliesAtOrBeforeHours())
                    .feeType(tier.getFeeType())
                    .feeValue(tier.getFeeValue())
                    .build());
        }
        log.info("F03.11 キャンセルポリシー複製: original={}, copied={}", original.getId(), copied.getId());
        return copied.getId();
    }

    private void requireUnused(Long policyId) {
        // 行ロックの取得後、READ_COMMITTED で直前に確定した参照を確認する。
        if (isInUse(policyId)) {
            throw new BusinessException(RecruitmentErrorCode.CANCELLATION_POLICY_IN_USE);
        }
    }

    private boolean isInUse(Long policyId) {
        return policyRepository.countUsedPolicyById(policyId) > 0;
    }

    // ===========================================
    // §5.9 キャンセル料計算 (純粋関数)
    // ===========================================

    /**
     * 設計書 §5.9 のキャンセル料計算ロジック。
     * 境界値: hoursBefore >= free_until_hours_before → 無料 (等号含む)
     * tier 選択: applies_at_or_before_hours >= hoursBefore を満たす最大の tier_order
     */
    public CalculatedFee calculateFee(RecruitmentListingEntity listing, LocalDateTime cancelAt) {
        // 決済が無効なら常に無料
        if (!Boolean.TRUE.equals(listing.getPaymentEnabled())) {
            return CalculatedFee.free(null, hoursBefore(listing.getStartAt(), cancelAt));
        }

        // ポリシー未設定なら無料
        if (listing.getCancellationPolicyId() == null) {
            return CalculatedFee.free(null, hoursBefore(listing.getStartAt(), cancelAt));
        }

        RecruitmentCancellationPolicyEntity policy = policyRepository
                .findById(listing.getCancellationPolicyId())
                .orElse(null);
        if (policy == null) {
            return CalculatedFee.free(null, hoursBefore(listing.getStartAt(), cancelAt));
        }

        double hoursBefore = hoursBefore(listing.getStartAt(), cancelAt);

        // 境界値: 等号含む (ユーザー有利)
        if (hoursBefore >= policy.getFreeUntilHoursBefore()) {
            return CalculatedFee.free(policy.getId(), hoursBefore);
        }

        // 該当 tier を選択 (条件を満たす最大の tier_order)
        List<RecruitmentCancellationPolicyTierEntity> tiers =
                tierRepository.findByPolicyIdOrderByTierOrderAsc(policy.getId());
        RecruitmentCancellationPolicyTierEntity matchingTier = null;
        for (RecruitmentCancellationPolicyTierEntity tier : tiers) {
            if (tier.getAppliesAtOrBeforeHours() >= hoursBefore) {
                if (matchingTier == null || tier.getTierOrder() > matchingTier.getTierOrder()) {
                    matchingTier = tier;
                }
            }
        }

        if (matchingTier == null) {
            // tier 設定漏れ (フォールバック: 無料)
            return CalculatedFee.free(policy.getId(), hoursBefore);
        }

        int feeAmount;
        if (matchingTier.getFeeType() == CancellationFeeType.PERCENTAGE) {
            int price = listing.getPrice() != null ? listing.getPrice() : 0;
            feeAmount = (int) Math.ceil((double) price * matchingTier.getFeeValue() / 100.0);
        } else {
            feeAmount = matchingTier.getFeeValue();
        }

        // F03.11.1 §6.1（R-1 御裁可）: キャンセル料を参加費で丸める。
        //
        // Stripe は与信額を超えるキャプチャを標準では受け付けないため、参加費を超えるキャンセル料は
        // そもそも徴収が成立しない（FIXED は DB CHECK に上限が無く、参加費超の設定が作れてしまう）。
        //
        // 丸めは分岐ごとに撒かず、feeAmount を確定した「算出の出口」に一度だけ置く。
        // (1) 試算 API（estimateFee）も本メソッドを通るため、利用者がキャンセル前確認で見た額と
        //     実際に徴収される額が構造的に必ず一致する（AC-25。「見積りより多く取られた」を起こさせない）。
        // (2) 新しい CancellationFeeType が増えても丸めが漏れない。
        //
        // 参加費が未設定（price == null）の場合は丸めの基準が無い。この場合は与信自体が立たず
        // 徴収対象になりえないため、算出結果をそのまま保つ。
        if (listing.getPrice() != null) {
            feeAmount = Math.min(feeAmount, listing.getPrice());
        }

        return new CalculatedFee(
                policy.getId(),
                matchingTier.getId(),
                matchingTier.getTierOrder(),
                matchingTier.getFeeType().name(),
                feeAmount,
                false,
                hoursBefore);
    }

    public CancellationFeeEstimateResponse estimateFee(RecruitmentListingEntity listing, LocalDateTime atTimestamp) {
        LocalDateTime calcAt = atTimestamp != null ? atTimestamp : LocalDateTime.now();
        CalculatedFee fee = calculateFee(listing, calcAt);
        return new CancellationFeeEstimateResponse(
                listing.getId(),
                fee.policyId(),
                fee.feeAmount(),
                fee.tierId(),
                fee.tierOrder(),
                fee.feeType(),
                fee.freeUntilApplied(),
                fee.hoursBefore(),
                calcAt);
    }

    // ===========================================
    // 内部ヘルパー
    // ===========================================

    private CancellationPolicyResponse buildPolicyResponse(RecruitmentCancellationPolicyEntity policy) {
        return buildPolicyResponse(policy, tierRepository.findByPolicyIdOrderByTierOrderAsc(policy.getId()),
                isInUse(policy.getId()));
    }

    private CancellationPolicyResponse buildPolicyResponse(RecruitmentCancellationPolicyEntity policy,
            List<RecruitmentCancellationPolicyTierEntity> tierEntities, boolean inUse) {
        List<CancellationPolicyTierResponse> tiers = mapper.toCancellationPolicyTierResponseList(tierEntities);
        return mapper.toCancellationPolicyResponse(policy, tiers, inUse);
    }

    private void validateTierRequests(List<CancellationPolicyTierRequest> tiers, Integer freeUntilHoursBefore) {
        if (tiers == null || tiers.isEmpty()) {
            return;
        }
        if (tiers.size() > MAX_TIER_COUNT) {
            throw new BusinessException(RecruitmentErrorCode.TIER_LIMIT_EXCEEDED);
        }

        // tier_order 重複チェック
        Set<Integer> orders = new HashSet<>();
        for (CancellationPolicyTierRequest tier : tiers) {
            if (!orders.add(tier.getTierOrder())) {
                throw new BusinessException(RecruitmentErrorCode.INVALID_CANCELLATION_POLICY);
            }
        }

        // applies_at_or_before_hours が free_until 未満であること
        for (CancellationPolicyTierRequest tier : tiers) {
            if (tier.getAppliesAtOrBeforeHours() >= freeUntilHoursBefore) {
                throw new BusinessException(RecruitmentErrorCode.INVALID_CANCELLATION_POLICY);
            }
        }

        // tier_order 昇順 → applies_at_or_before_hours 降順 の整合性
        List<CancellationPolicyTierRequest> sorted = new ArrayList<>(tiers);
        sorted.sort(Comparator.comparingInt(CancellationPolicyTierRequest::getTierOrder));
        for (int i = 0; i < sorted.size() - 1; i++) {
            if (sorted.get(i).getAppliesAtOrBeforeHours() <= sorted.get(i + 1).getAppliesAtOrBeforeHours()) {
                throw new BusinessException(RecruitmentErrorCode.TIER_RANGE_OVERLAP);
            }
        }

        // PERCENTAGE 範囲チェック (Bean Validation でカバーされているが二重防御)
        for (CancellationPolicyTierRequest tier : tiers) {
            if (tier.getFeeType() == CancellationFeeType.PERCENTAGE
                    && (tier.getFeeValue() < 1 || tier.getFeeValue() > 100)) {
                throw new BusinessException(RecruitmentErrorCode.INVALID_CANCELLATION_POLICY);
            }
        }
    }

    private double hoursBefore(LocalDateTime startAt, LocalDateTime cancelAt) {
        Duration duration = Duration.between(cancelAt, startAt);
        return duration.toMinutes() / 60.0;
    }

    /**
     * §5.9 キャンセル料計算結果。Service 内ヘルパー型。
     */
    public record CalculatedFee(
            Long policyId,
            Long tierId,
            Integer tierOrder,
            String feeType,
            int feeAmount,
            boolean freeUntilApplied,
            double hoursBefore
    ) {
        public static CalculatedFee free(Long policyId, double hoursBefore) {
            return new CalculatedFee(policyId, null, null, null, 0, true, hoursBefore);
        }
    }
}
