package com.mannschaft.app.billing.api;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.billing.BillingChangePreviewEntity;
import com.mannschaft.app.billing.BillingPriceBandVersionEntity;
import com.mannschaft.app.billing.BillingPriceVersionEntity;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.PlanEntity;
import com.mannschaft.app.billing.PlanRepository;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.test.context.bean.override.convention.TestBean;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 予約価格の切替前後で、変更先候補と事前見積りが同じ有効価格を使うことを実 DB で検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingPlanChangePriceCutoverIT extends AbstractBillingPlanChangeApiIT {

    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    private static final String CANDIDATES = "$.data.activePlan.changeablePlanKeys";
    private static final String NEXT_TARGET_PRICE = "price_cutover_full";

    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private PlanRepository planRepository;

    private boolean insertedTargetPlan;

    @TestBean(name = "utcClock", methodName = "cutoverClock")
    private Clock fixedClock;

    static Clock cutoverClock() {
        return Clock.fixed(NOW, ZoneOffset.UTC);
    }

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_BILLING_PAYMENT_ENABLED");
        if (!planRepository.existsById(TO_PLAN_KEY)) {
            planRepository.saveAndFlush(PlanEntity.builder()
                    .planKey(TO_PLAN_KEY)
                    .displayNameKey("billing.plans.full.name")
                    .descriptionKey("billing.plans.full.description")
                    .enabled(true)
                    .build());
            insertedTargetPlan = true;
        }
        seedUpgradableContract("cutover");
    }

    @AfterEach
    void tearDown() {
        cleanupScope();
        if (insertedTargetPlan) {
            planRepository.deleteById(TO_PLAN_KEY);
        }
    }

    @ParameterizedTest(name = "切替開始が現在時刻の {0} 秒後")
    @ValueSource(ints = {1, 0, -1})
    void legacyContractUsesEffectiveBandsInCandidatesAndPreview(int startOffset) throws Exception {
        clearContractBand();
        Instant start = NOW.plusSeconds(startOffset);
        UUID nextSource = scheduleAfter(fromBandId, FROM_PLAN_KEY, 1_800L, "price_cutover_basic", start, start);
        UUID nextTarget = scheduleAfter(toBandId, TO_PLAN_KEY, 4_400L, NEXT_TARGET_PRICE, start, start);

        expectTargetCandidate();
        assertThat(loadBand(nextSource).getStatus()).isEqualTo(BillingPriceVersionStatus.SCHEDULED);
        assertThat(loadBand(nextTarget).getStatus()).isEqualTo(BillingPriceVersionStatus.SCHEDULED);

        BillingChangePreviewEntity preview = issuePreview();
        assertThat(preview.getFromPriceBandVersionId()).isEqualTo(startOffset > 0 ? fromBandId : nextSource);
        assertThat(preview.getToPriceBandVersionId()).isEqualTo(startOffset > 0 ? toBandId : nextTarget);
        assertThat(loadBand(nextTarget).getStatus()).isEqualTo(startOffset > 0
                ? BillingPriceVersionStatus.SCHEDULED : BillingPriceVersionStatus.ACTIVE);
    }

    @Test
    void contractWithSavedBandKeepsItsHistoricalPrice() throws Exception {
        scheduleAfter(fromBandId, FROM_PLAN_KEY, 9_900L, "price_cutover_basic", NOW, NOW);
        transactionTemplate.executeWithoutResult(tx -> {
            var savedBand = entityManager.find(BillingPriceBandVersionEntity.class, fromBandId);
            savedBand.setStatus(BillingPriceVersionStatus.RETIRED);
            entityManager.find(BillingPriceVersionEntity.class, savedBand.getPriceVersionId())
                    .setStatus(BillingPriceVersionStatus.RETIRED);
        });

        expectTargetCandidate();
        BillingChangePreviewEntity preview = issuePreview();
        assertThat(preview.getFromPriceBandVersionId()).isEqualTo(fromBandId);
        assertThat(preview.getToPriceBandVersionId()).isEqualTo(toBandId);
    }

    @ParameterizedTest(name = "予約版の不整合あり = {0}")
    @ValueSource(booleans = {false, true})
    void unavailableSourcePriceHasNoCandidatesOrPreview(boolean inconsistent) throws Exception {
        clearContractBand();
        UUID nextSource = scheduleAfter(fromBandId, FROM_PLAN_KEY, 1_800L, "price_cutover_basic",
                NOW, inconsistent ? NOW : NOW.plusSeconds(1));
        if (inconsistent) {
            mutateBand(nextSource, band -> band.setEffectiveUntil(NOW.plusSeconds(1)));
        }

        mockMvc.perform(get("/api/v1/me/entitlements").with(user(String.valueOf(userId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath(CANDIDATES).isEmpty());
        preview(userId, contractId, TO_PLAN_KEY, contractVersion(), newKey())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.details.reason").value("CHANGE_CONFLICT"));
        assertThat(planChangeCalls("previewPlanChange")).isZero();
    }

    private void expectTargetCandidate() throws Exception {
        mockMvc.perform(get("/api/v1/me/entitlements").with(user(String.valueOf(userId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath(CANDIDATES, hasItem(TO_PLAN_KEY)));
    }

    private BillingChangePreviewEntity issuePreview() throws Exception {
        var result = preview(userId, contractId, TO_PLAN_KEY, contractVersion(), newKey())
                .andExpect(status().isCreated()).andReturn();
        return reloadPreview(UUID.fromString(body(result).path("data").path("previewId").asText()));
    }

    private void clearContractBand() {
        transactionTemplate.executeWithoutResult(tx -> billingContractRepository
                .findByIdAndDeletedAtIsNull(contractId).orElseThrow().setPriceBandVersionId(null));
    }

    private BillingPriceBandVersionEntity loadBand(UUID bandId) {
        return transactionTemplate.execute(tx -> entityManager.find(BillingPriceBandVersionEntity.class, bandId));
    }

    private UUID scheduleAfter(UUID priorBandId, String planKey, long price, String stripePriceRef,
                               Instant priorEndsAt, Instant startsAt) {
        UUID scheduledBandId = insertBand(planKey, price, BillingPriceVersionStatus.SCHEDULED,
                stripePriceRef, 1, null);
        transactionTemplate.executeWithoutResult(tx -> {
            var priorBand = entityManager.find(BillingPriceBandVersionEntity.class, priorBandId);
            priorBand.setEffectiveUntil(priorEndsAt);
            entityManager.find(BillingPriceVersionEntity.class, priorBand.getPriceVersionId())
                    .setEffectiveUntil(priorEndsAt);

            var scheduledBand = entityManager.find(BillingPriceBandVersionEntity.class, scheduledBandId);
            scheduledBand.setEffectiveFrom(startsAt);
            entityManager.find(BillingPriceVersionEntity.class, scheduledBand.getPriceVersionId())
                    .setEffectiveFrom(startsAt);
        });
        return scheduledBandId;
    }
}
