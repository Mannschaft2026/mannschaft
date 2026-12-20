package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingPriceVersionRepository;
import com.mannschaft.app.billing.BillingProductKind;
import com.mannschaft.app.billing.BillingTaxBehavior;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.PlanEntity;
import com.mannschaft.app.billing.PlanRepository;
import com.mannschaft.app.billing.PriceRevisionErrorCode;
import com.mannschaft.app.billing.api.dto.PriceBandInput;
import com.mannschaft.app.billing.api.dto.PriceRevisionCreateRequest;
import com.mannschaft.app.billing.api.dto.PriceRevisionResponse;
import com.mannschaft.app.billing.tax.BillingTaxCodeEntity;
import com.mannschaft.app.billing.tax.BillingTaxCodeRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PriceRevisionMultipleFutureConcurrencyIT extends AbstractMySqlIntegrationTest {

    @Autowired private BillingPriceVersionRepository versions;
    @Autowired private PlanRepository plans;
    @Autowired private BillingTaxCodeRepository taxCodes;
    @Autowired private AutowireCapableBeanFactory beanFactory;

    private PriceRevisionCreateService revisionCreator;

    @BeforeEach
    void configureReservationCreator() {
        // 専用インスタンスだけ解禁し、共有Beanとトランザクションプロキシを保つ。
        revisionCreator = beanFactory.createBean(PriceRevisionCreateService.class);
        ReflectionTestUtils.setField(revisionCreator, "multipleFutureReservationsEnabled", true);
        assertThat(AopUtils.isAopProxy(revisionCreator)).isTrue();
    }

    @Test
    void concurrentCreatesInEmptySeriesWithDifferentBoundariesBothSucceed() throws Exception {
        String product = seedCatalog();
        Instant first = Instant.now().plusSeconds(3_600).truncatedTo(ChronoUnit.MICROS);
        Instant second = first.plusSeconds(3_600);

        List<CreateOutcome> outcomes = race(product, first, second);

        assertThat(outcomes).allSatisfy(outcome -> {
            assertThat(outcome.failure()).isNull();
            assertThat(outcome.revision()).isNotNull();
        });
        assertThat(outcomes).extracting(outcome -> outcome.revision().getEffectiveFrom())
                .containsExactlyInAnyOrder(first, second);
        assertThat(versions.findByProductKindAndProductKeyAndScopeKindAndDeletedAtIsNullOrderByRevisionNoDesc(
                BillingProductKind.PLAN, product, EntitlementScopeKind.TEAM))
                .extracting(revision -> revision.getRevisionNo()).containsExactly(2L, 1L);
    }

    @Test
    void concurrentCreatesInEmptySeriesWithSameDatabaseBoundaryRejectSecond() throws Exception {
        String product = seedCatalog();
        Instant from = Instant.now().plusSeconds(3_600).truncatedTo(ChronoUnit.MICROS);

        List<CreateOutcome> outcomes = race(product, from, from.plusNanos(500));

        assertThat(outcomes.stream().filter(outcome -> outcome.revision() != null)).hasSize(1);
        assertThat(outcomes.stream().filter(outcome -> outcome.failure() != null))
                .singleElement().satisfies(outcome -> {
                    assertThat(outcome.failure()).isInstanceOf(BusinessException.class);
                    assertThat(((BusinessException) outcome.failure()).getErrorCode())
                            .isEqualTo(PriceRevisionErrorCode.FUTURE_REVISION_ALREADY_EXISTS);
                });
    }

    private String seedCatalog() {
        String product = "PRICE_IT_" + UUID.randomUUID().toString().substring(0, 18);
        plans.saveAndFlush(PlanEntity.builder().planKey(product).enabled(true)
                .displayNameKey("name").descriptionKey("description").sortOrder(1).build());
        if (taxCodes.findByCodeAndValidFromAndDeletedAtIsNull("JP_STANDARD_10", Instant.EPOCH).isEmpty()) {
            taxCodes.saveAndFlush(BillingTaxCodeEntity.builder().code("JP_STANDARD_10")
                    .displayName("標準税率10%").rateBasisPoints(1000).validFrom(Instant.EPOCH).enabled(true).build());
        }
        return product;
    }

    private List<CreateOutcome> race(String product, Instant first, Instant second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<CreateOutcome> a = pool.submit(() -> createAfterSignal(product, first, ready, go));
            Future<CreateOutcome> b = pool.submit(() -> createAfterSignal(product, second, ready, go));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            return List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
        }
    }

    private CreateOutcome createAfterSignal(String product, Instant from,
            CountDownLatch ready, CountDownLatch go) throws InterruptedException {
        ready.countDown();
        if (!go.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("予約の同時開始シグナルを待機できませんでした");
        }
        PriceRevisionCreateRequest request = new PriceRevisionCreateRequest(
                BillingProductKind.PLAN, product, EntitlementScopeKind.TEAM, from, null,
                List.of(new PriceBandInput(1, 1, null, 1_000L, BillingTaxBehavior.EXCLUSIVE, "JP_STANDARD_10")));
        try {
            return new CreateOutcome(revisionCreator.create(request, 1L), null);
        } catch (RuntimeException exception) {
            return new CreateOutcome(null, exception);
        }
    }

    private record CreateOutcome(PriceRevisionResponse revision, RuntimeException failure) {}
}
