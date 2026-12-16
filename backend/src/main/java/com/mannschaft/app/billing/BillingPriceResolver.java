package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 契約時点の PLAN 価格と人数帯を解決する。
 * 新価格は適格な ACTIVE の税込額を優先し、未公開時だけ旧最終額0を維持する。
 * literal FREE と ADDON は既存の分類を維持する。
 */
@Service
@RequiredArgsConstructor
public class BillingPriceResolver {

    private final PlanRepository planRepository;
    private final FeatureCatalogRepository featureCatalogRepository;
    private final ScopeMemberCountService scopeMemberCountService;
    private final BillingPriceSelector billingPriceSelector;
    private final LegacyPlanPriceMapper legacyPlanPriceMapper;

    /**
     * 契約の月額（円）を解決する。
     *
     * <p>「プラン不在」と「価格未設定」は意味が異なる（早馬・課金事故対応）。{@code planKey} 自体が
     * マスタに存在しない場合は呼び出し元（{@code BillingContractService}）が別途 {@code PLAN_NOT_FOUND}
     * を検証するため {@code null} を返す。一方、プランは存在するのに月額（base/band とも）が NULL の場合は
     * マスタ整備漏れであり「0 円の無償プラン」ではないため、無償フローへ畳まず
     * {@link EntitlementErrorCode#PLAN_PRICE_NOT_CONFIGURED} を投げて契約自体を拒否する。</p>
     *
     * @return 月額（円）。{@code planKey} がマスタに存在しない場合のみ {@code null}
     * @throws BusinessException プランは存在するが価格が未設定（NULL）の場合
     */
    public Integer resolveMonthlyPriceJpy(
            EntitlementScopeKind scopeKind, Long scopeId, ContractKind contractKind,
            String planKey, String featureKey) {
        if (contractKind == ContractKind.ADDON) {
            return featureCatalogRepository.findById(featureKey)
                    .map(FeatureCatalogEntity::getAddonPriceJpy)
                    .orElse(null);
        }
        // 単一IDでも検索結果から保存済みの綴りを取得し、DB照合規則を維持する。
        PlanEntity plan = planRepository.findAllById(List.of(planKey)).stream().findFirst().orElse(null);
        return plan == null ? null : resolvePlanPrice(plan, scopeKind, scopeId).priceJpy();
    }

    /** 同じ選択結果から契約の価格・人数・帯を確定する。 */
    ResolvedPlanPrice resolvePlanPrice(PlanEntity plan, EntitlementScopeKind scopeKind, Long scopeId) {
        Integer members = scopeKind == EntitlementScopeKind.USER ? null
                : scopeMemberCountService.countActiveMembers(scopeKind, scopeId);
        BillingPriceSelector.PlanScopeKey key = new BillingPriceSelector.PlanScopeKey(plan.getPlanKey(), scopeKind);
        BillingPriceSelector.LegacyPlanSelection selection = billingPriceSelector.selectLegacyPlans(Set.of(key)).get(key);
        if ("FREE".equals(plan.getPlanKey())) {
            return legacyFreePrice(selection == null ? null : selection.oldPrice(), scopeKind, members, false);
        }
        if (selection == null || selection.state() == BillingPriceSelector.LegacyPlanSelectionState.NOT_SELLABLE) {
            throw notConfigured();
        }
        if (selection.state() == BillingPriceSelector.LegacyPlanSelectionState.NO_PUBLISHED_PRICE) {
            return legacyFreePrice(selection.oldPrice(), scopeKind, members, true);
        }
        int target = members == null ? 1 : members;
        List<BillingPriceSelector.LegacyPlanBandSnapshot> bands = selection.snapshot().bands().stream()
                .filter(band -> band.minMembers() != null && target >= band.minMembers()
                        && (band.maxMembers() == null || target <= band.maxMembers()))
                .toList();
        if (bands.size() != 1) {
            throw notConfigured();
        }
        BillingPriceSelector.LegacyPlanBandSnapshot band = bands.getFirst();
        return new ResolvedPlanPrice(legacyPlanPriceMapper.requireContractPriceJpy(band.amountIncludingTax()),
                members, members == null ? null : legacyPlanPriceMapper.requireContractBandNo(band.bandNo()));
    }

    private ResolvedPlanPrice legacyFreePrice(
            BillingPriceSelector.LegacyPlanOldPriceSnapshot oldPrice,
            EntitlementScopeKind scopeKind, Integer members, boolean explicitFreeOnly) {
        if (oldPrice == null) {
            throw notConfigured();
        }
        Integer price = oldPrice.baseMonthlyPriceJpy();
        Short bandNo = null;
        if (members != null) {
            BillingPriceSelector.LegacyPlanOldBandSnapshot match = matchOldBand(oldPrice, scopeKind, members);
            if (match != null) {
                price = match.monthlyPriceJpy() == null ? price : match.monthlyPriceJpy();
                bandNo = match.bandNo();
            }
        }
        if (price == null || price < 0 || (explicitFreeOnly && price != 0)) {
            throw notConfigured();
        }
        return new ResolvedPlanPrice(price, members, bandNo);
    }

    /** 旧価格の帯から人数に該当する先頭1件を返す（価格は検査しない）。 */
    private static BillingPriceSelector.LegacyPlanOldBandSnapshot matchOldBand(
            BillingPriceSelector.LegacyPlanOldPriceSnapshot oldPrice, EntitlementScopeKind scopeKind, int members) {
        PlanPriceBandScopeKind bandScope = scopeKind == EntitlementScopeKind.TEAM
                ? PlanPriceBandScopeKind.TEAM : PlanPriceBandScopeKind.ORG;
        for (BillingPriceSelector.LegacyPlanOldBandSnapshot band : oldPrice.bands().stream()
                .filter(candidate -> candidate.scopeKind() == bandScope)
                .sorted(java.util.Comparator.comparing(BillingPriceSelector.LegacyPlanOldBandSnapshot::bandNo)).toList()) {
            if (band.minMembers() != null && members >= band.minMembers()
                    && (band.maxMembers() == null || members <= band.maxMembers())) {
                return band;
            }
        }
        return null;
    }

    /**
     * 手動付与（SYSTEM_ADMIN）が契約へ焼き付ける人数帯番号だけを解決する。例外は投げない。
     *
     * <p>手動付与は額を持たず権利だけを付与する（販売不能でも無料へ戻さず付与は成功させる）ため、
     * {@link #resolvePlanPrice} と同じ選択結果を使いつつ価格の適否は検査しない。
     * SELECTED は新価格 snapshot の帯、NO_PUBLISHED_PRICE と FREE は旧価格の帯、
     * NOT_SELLABLE・該当なし・複数該当・USER は {@code null}。</p>
     */
    Short resolveGrantBand(PlanEntity plan, EntitlementScopeKind scopeKind, Long scopeId) {
        if (scopeKind == EntitlementScopeKind.USER) {
            return null;
        }
        int members = scopeMemberCountService.countActiveMembers(scopeKind, scopeId);
        BillingPriceSelector.PlanScopeKey key = new BillingPriceSelector.PlanScopeKey(plan.getPlanKey(), scopeKind);
        BillingPriceSelector.LegacyPlanSelection selection = billingPriceSelector.selectLegacyPlans(Set.of(key)).get(key);
        if (selection == null) {
            return null;
        }
        if ("FREE".equals(plan.getPlanKey())
                || selection.state() == BillingPriceSelector.LegacyPlanSelectionState.NO_PUBLISHED_PRICE) {
            return oldBandNo(selection.oldPrice(), scopeKind, members);
        }
        if (selection.state() != BillingPriceSelector.LegacyPlanSelectionState.SELECTED) {
            return null;
        }
        List<BillingPriceSelector.LegacyPlanBandSnapshot> bands = selection.snapshot().bands().stream()
                .filter(band -> band.minMembers() != null && members >= band.minMembers()
                        && (band.maxMembers() == null || members <= band.maxMembers()))
                .toList();
        if (bands.size() != 1) {
            return null;
        }
        Integer bandNo = bands.getFirst().bandNo();
        return bandNo == null || bandNo < 1 || bandNo > Short.MAX_VALUE ? null : bandNo.shortValue();
    }

    private static Short oldBandNo(
            BillingPriceSelector.LegacyPlanOldPriceSnapshot oldPrice, EntitlementScopeKind scopeKind, int members) {
        if (oldPrice == null) {
            return null;
        }
        BillingPriceSelector.LegacyPlanOldBandSnapshot match = matchOldBand(oldPrice, scopeKind, members);
        return match == null ? null : match.bandNo();
    }

    private BusinessException notConfigured() {
        return new BusinessException(EntitlementErrorCode.PLAN_PRICE_NOT_CONFIGURED);
    }

    record ResolvedPlanPrice(Integer priceJpy, Integer memberCount, Short bandNo) { }
}
