package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.mockito.Spy;
import org.mapstruct.factory.Mappers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

/**
 * F20.1 実決済（D-4）: {@link BillingPriceResolver} 単体テスト（試練）。
 *
 * <p>AC-40 の中核: <b>価格 NULL＝無償フロー／非 NULL＝決済フロー</b>の分岐判定材料を正しく解決する。
 * PLAN は新価格を優先し、未公開時の旧最終額0だけを維持する。ADDON は既存額を返す。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BillingPriceResolver 単体テスト（価格解決 D-4）")
class BillingPriceResolverTest {

    @Mock private PlanRepository planRepository;
    @Mock private FeatureCatalogRepository featureCatalogRepository;
    @Mock private ScopeMemberCountService scopeMemberCountService;

    @Mock private BillingPriceSelector billingPriceSelector;
    @Spy private LegacyPlanPriceMapper legacyPlanPriceMapper = Mappers.getMapper(LegacyPlanPriceMapper.class);
    @InjectMocks private BillingPriceResolver resolver;

    private void noPublished(String key, EntitlementScopeKind scope, Integer base,
            List<BillingPriceSelector.LegacyPlanOldBandSnapshot> bands) {
        var pair = new BillingPriceSelector.PlanScopeKey(key, scope);
        given(billingPriceSelector.selectLegacyPlans(Set.of(pair))).willReturn(Map.of(pair,
                new BillingPriceSelector.LegacyPlanSelection(
                        BillingPriceSelector.LegacyPlanSelectionState.NO_PUBLISHED_PRICE, null,
                        new BillingPriceSelector.LegacyPlanOldPriceSnapshot(base, bands))));
    }

    private void selected(String key, EntitlementScopeKind scope, List<BillingPriceSelector.LegacyPlanBandSnapshot> bands) {
        var pair = new BillingPriceSelector.PlanScopeKey(key, scope);
        given(billingPriceSelector.selectLegacyPlans(Set.of(pair))).willReturn(Map.of(pair,
                new BillingPriceSelector.LegacyPlanSelection(BillingPriceSelector.LegacyPlanSelectionState.SELECTED,
                        new BillingPriceSelector.LegacyPlanSnapshot(UUID.randomUUID(), bands))));
    }

    private PlanEntity plan(String key, Integer base) {
        return PlanEntity.builder().planKey(key).displayNameKey("k").descriptionKey("k")
                .sortOrder(1).enabled(true).baseMonthlyPriceJpy(base).build();
    }

    private FeatureCatalogEntity feature(String key, Integer addonPrice) {
        return FeatureCatalogEntity.builder().featureKey(key).category(FeatureCategory.INTERNAL)
                .addonAvailable(true).freeForNonprofit(false)
                .displayNameKey("k").descriptionKey("k").sortOrder(0).enabled(true)
                .addonPriceJpy(addonPrice).build();
    }

    @Test
    @DisplayName("早馬（課金事故対応）: base_monthly_price_jpy が NULL（未設定）は無償扱いにせず PLAN_PRICE_NOT_CONFIGURED を投げる")
    void plan_user_basePriceUnconfigured_throws() {
        noPublished("BASIC", EntitlementScopeKind.USER, null, List.of());
        // 実測: BASIC プランは base_monthly_price_jpy が NULL（マスタ未整備）。
        // 従来はこれを「無償フロー」に畳み、Checkout を経ずに即 ACTIVE 契約を発行していた（課金事故）。
        given(planRepository.findAllById(List.of("BASIC"))).willReturn(List.of(plan("BASIC", null)));
        assertThatThrownBy(() -> resolver.resolveMonthlyPriceJpy(
                EntitlementScopeKind.USER, 9L, ContractKind.PLAN, "BASIC", null))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.PLAN_PRICE_NOT_CONFIGURED);
    }

    @Test
    @DisplayName("AC-40 PLAN・USER: base=0 と明示された無償プランは従来どおり 0 を返す（回帰）")
    void plan_user_baseZero_isFreeAndAllowed() {
        noPublished("FREE", EntitlementScopeKind.USER, 0, List.of());
        given(planRepository.findAllById(List.of("FREE"))).willReturn(List.of(plan("FREE", 0)));
        assertThat(resolver.resolveMonthlyPriceJpy(
                EntitlementScopeKind.USER, 9L, ContractKind.PLAN, "FREE", null)).isEqualTo(0);
    }

    @Test
    @DisplayName("PLAN・USER: planKey 自体がマスタに存在しない場合は null（呼び出し元の PLAN_NOT_FOUND 検証に委ねる）")
    void plan_user_planNotFound_returnsNull() {
        given(planRepository.findAllById(List.of("NOT_EXIST"))).willReturn(List.of());
        assertThat(resolver.resolveMonthlyPriceJpy(
                EntitlementScopeKind.USER, 9L, ContractKind.PLAN, "NOT_EXIST", null)).isNull();
    }

    @Test
    @DisplayName("早馬（課金事故対応）: PLAN・ORG バンド価格・base とも NULL は PLAN_PRICE_NOT_CONFIGURED を投げる")
    void plan_org_bandAndBaseBothNull_throws() {
        noPublished("BASIC", EntitlementScopeKind.ORG, null, List.of(
                new BillingPriceSelector.LegacyPlanOldBandSnapshot(PlanPriceBandScopeKind.ORG, (short) 1, 1, null, null)));
        given(planRepository.findAllById(List.of("BASIC"))).willReturn(List.of(plan("BASIC", null)));
        given(scopeMemberCountService.countActiveMembers(EntitlementScopeKind.ORG, 7L)).willReturn(10);
        assertThatThrownBy(() -> resolver.resolveMonthlyPriceJpy(
                EntitlementScopeKind.ORG, 7L, ContractKind.PLAN, "BASIC", null))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.PLAN_PRICE_NOT_CONFIGURED);
    }

    @Test
    @DisplayName("PLAN・USER: 適格な新価格の税込額を返す")
    void plan_user_basePriced() {
        selected("FULL", EntitlementScopeKind.USER, List.of(
                new BillingPriceSelector.LegacyPlanBandSnapshot(UUID.randomUUID(), 1, 1, null, 2000L)));
        given(planRepository.findAllById(List.of("FULL"))).willReturn(List.of(plan("FULL", 2000)));
        assertThat(resolver.resolveMonthlyPriceJpy(
                EntitlementScopeKind.USER, 9L, ContractKind.PLAN, "FULL", null)).isEqualTo(2000);
    }

    @Test
    @DisplayName("AC-40 PLAN・TEAM: 人数バンドの月額を優先する")
    void plan_team_bandPriceWins() {
        given(planRepository.findAllById(List.of("FULL"))).willReturn(List.of(plan("FULL", 2000)));
        given(scopeMemberCountService.countActiveMembers(EntitlementScopeKind.TEAM, 5L)).willReturn(30);
        selected("FULL", EntitlementScopeKind.TEAM, List.of(
                new BillingPriceSelector.LegacyPlanBandSnapshot(UUID.randomUUID(), 1, 1, 20, 1500L),
                new BillingPriceSelector.LegacyPlanBandSnapshot(UUID.randomUUID(), 10, 21, null, 3000L)));
        assertThat(resolver.resolveMonthlyPriceJpy(
                EntitlementScopeKind.TEAM, 5L, ContractKind.PLAN, "FULL", null)).isEqualTo(3000);
    }

    @Test
    @DisplayName("PLAN・ORG: 公開新価格がなく旧最終額が有料なら040")
    void plan_org_bandNullFallsBackToBase() {
        noPublished("FULL", EntitlementScopeKind.ORG, 2000, List.of(
                new BillingPriceSelector.LegacyPlanOldBandSnapshot(PlanPriceBandScopeKind.ORG, (short) 1, 1, null, null)));
        given(planRepository.findAllById(List.of("FULL"))).willReturn(List.of(plan("FULL", 2000)));
        given(scopeMemberCountService.countActiveMembers(EntitlementScopeKind.ORG, 7L)).willReturn(10);
        assertThatThrownBy(() -> resolver.resolveMonthlyPriceJpy(
                EntitlementScopeKind.ORG, 7L, ContractKind.PLAN, "FULL", null))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.PLAN_PRICE_NOT_CONFIGURED);
    }

    @Test
    @DisplayName("AC-40 ADDON: feature_catalog.addon_price_jpy を返す（NULL なら無償）")
    void addon_price() {
        given(featureCatalogRepository.findById("ads.hide")).willReturn(Optional.of(feature("ads.hide", 300)));
        assertThat(resolver.resolveMonthlyPriceJpy(
                EntitlementScopeKind.USER, 9L, ContractKind.ADDON, null, "ads.hide")).isEqualTo(300);

        given(featureCatalogRepository.findById("free.feature")).willReturn(Optional.of(feature("free.feature", null)));
        assertThat(resolver.resolveMonthlyPriceJpy(
                EntitlementScopeKind.USER, 9L, ContractKind.ADDON, null, "free.feature")).isNull();
    }

    // ============================================================
    // resolveGrantBand（手動付与の人数帯・例外を投げず帯番号だけ返す）
    // ============================================================

    private void notSellable(String key, EntitlementScopeKind scope) {
        var pair = new BillingPriceSelector.PlanScopeKey(key, scope);
        given(billingPriceSelector.selectLegacyPlans(Set.of(pair))).willReturn(Map.of(pair,
                new BillingPriceSelector.LegacyPlanSelection(
                        BillingPriceSelector.LegacyPlanSelectionState.NOT_SELLABLE, null,
                        new BillingPriceSelector.LegacyPlanOldPriceSnapshot(2000, List.of(
                                new BillingPriceSelector.LegacyPlanOldBandSnapshot(
                                        PlanPriceBandScopeKind.TEAM, (short) 1, 1, null, 2000))))));
    }

    @Test
    @DisplayName("手動付与の帯: SELECTED は新価格 snapshot の人数該当帯の bandNo を返す（旧表ではない）")
    void grantBand_selected_usesNewSnapshotBand() {
        given(scopeMemberCountService.countActiveMembers(EntitlementScopeKind.TEAM, 5L)).willReturn(30);
        selected("FULL", EntitlementScopeKind.TEAM, List.of(
                new BillingPriceSelector.LegacyPlanBandSnapshot(UUID.randomUUID(), 1, 1, 20, 1500L),
                new BillingPriceSelector.LegacyPlanBandSnapshot(UUID.randomUUID(), 4, 21, null, 3000L)));
        assertThat(resolver.resolveGrantBand(plan("FULL", 2000), EntitlementScopeKind.TEAM, 5L))
                .isEqualTo((short) 4);
    }

    @Test
    @DisplayName("手動付与の帯: NO_PUBLISHED_PRICE は旧価格の帯から決め、価格は検査しない（有料の旧帯でも例外にしない）")
    void grantBand_noPublished_usesOldBandWithoutPriceCheck() {
        given(scopeMemberCountService.countActiveMembers(EntitlementScopeKind.ORG, 7L)).willReturn(10);
        noPublished("FULL", EntitlementScopeKind.ORG, 2000, List.of(
                new BillingPriceSelector.LegacyPlanOldBandSnapshot(PlanPriceBandScopeKind.ORG, (short) 2, 1, null, 5000)));
        assertThat(resolver.resolveGrantBand(plan("FULL", 2000), EntitlementScopeKind.ORG, 7L))
                .isEqualTo((short) 2);
    }

    @Test
    @DisplayName("手動付与の帯: FREE は旧帯のまま")
    void grantBand_free_usesOldBand() {
        given(scopeMemberCountService.countActiveMembers(EntitlementScopeKind.TEAM, 5L)).willReturn(3);
        noPublished("FREE", EntitlementScopeKind.TEAM, 0, List.of(
                new BillingPriceSelector.LegacyPlanOldBandSnapshot(PlanPriceBandScopeKind.TEAM, (short) 1, 1, 5, 0)));
        assertThat(resolver.resolveGrantBand(plan("FREE", 0), EntitlementScopeKind.TEAM, 5L))
                .isEqualTo((short) 1);
    }

    @Test
    @DisplayName("手動付与の帯: NOT_SELLABLE は null（例外にせず付与自体は止めない）")
    void grantBand_notSellable_isNull() {
        given(scopeMemberCountService.countActiveMembers(EntitlementScopeKind.TEAM, 5L)).willReturn(3);
        notSellable("FULL", EntitlementScopeKind.TEAM);
        assertThat(resolver.resolveGrantBand(plan("FULL", 2000), EntitlementScopeKind.TEAM, 5L)).isNull();
    }

    @Test
    @DisplayName("手動付与の帯: 該当なし・複数該当・USER は null")
    void grantBand_noneOrMultipleOrUser_isNull() {
        given(scopeMemberCountService.countActiveMembers(EntitlementScopeKind.TEAM, 5L)).willReturn(10);
        selected("FULL", EntitlementScopeKind.TEAM, List.of(
                new BillingPriceSelector.LegacyPlanBandSnapshot(UUID.randomUUID(), 1, 20, null, 1500L)));
        assertThat(resolver.resolveGrantBand(plan("FULL", 2000), EntitlementScopeKind.TEAM, 5L)).isNull();

        given(scopeMemberCountService.countActiveMembers(EntitlementScopeKind.ORG, 6L)).willReturn(10);
        selected("FULL", EntitlementScopeKind.ORG, List.of(
                new BillingPriceSelector.LegacyPlanBandSnapshot(UUID.randomUUID(), 1, 1, 20, 1500L),
                new BillingPriceSelector.LegacyPlanBandSnapshot(UUID.randomUUID(), 2, 5, null, 1600L)));
        assertThat(resolver.resolveGrantBand(plan("FULL", 2000), EntitlementScopeKind.ORG, 6L)).isNull();

        assertThat(resolver.resolveGrantBand(plan("FULL", 2000), EntitlementScopeKind.USER, 9L)).isNull();
    }
}
