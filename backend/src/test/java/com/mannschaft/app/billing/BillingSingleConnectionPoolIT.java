package com.mannschaft.app.billing;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.billing.api.BillingCatalogQueryService;
import com.mannschaft.app.billing.api.dto.PlanCatalogResponse;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-260930-1931: 1リクエストが DB 接続を2本同時に握らないことの回帰試験。
 *
 * <p>接続プール上限を1にすると、外側 TX を持ったまま価格選択（PRIMARY を別 TX で読む）へ入る実装は
 * 2本目の接続待ち（connection-timeout）で失敗する。会員向けカタログ取得と契約作成が
 * 接続待ちのタイムアウトにならないことを実 MySQL で確かめる。プール設定が異なる専用 context を使うため、
 * 他の IT へ設定が漏れないよう AFTER_CLASS で閉じる（TEST_CONVENTION.md §3.1.2）。</p>
 */
@TestPropertySource(properties = {
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.minimum-idle=1",
        "spring.datasource.hikari.connection-timeout=3000"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("1931 接続プール1本でもカタログ取得と契約作成が詰まらない")
class BillingSingleConnectionPoolIT extends AbstractMySqlIntegrationTest {

    @Autowired private PlanRepository plans;
    @Autowired private PlanFeatureRepository planFeatures;
    @Autowired private FeatureCatalogRepository features;
    @Autowired private UserRepository users;
    @Autowired private BillingContractRepository contractRepository;
    @Autowired private ActiveContractPointerRepository pointers;
    @Autowired private EntitlementRepository entitlements;
    @Autowired private BillingContractService contracts;
    @Autowired private BillingCatalogQueryService catalog;
    @Autowired private TransactionTemplate transactions;

    private String planKey;
    private String featureKey;
    private Long actor;

    @BeforeEach
    void 無料プランと利用者をcommitする() {
        planKey = "I1931P-" + UUID.randomUUID().toString().substring(0, 16);
        featureKey = planKey.toLowerCase(java.util.Locale.ROOT) + ".pool";
        transactions.executeWithoutResult(tx -> {
            actor = users.saveAndFlush(UserEntity.builder()
                    .email("i1931-pool-" + UUID.randomUUID() + "@example.com")
                    .lastName("試練").firstName("1931").displayName("1931pool")
                    .status(UserEntity.UserStatus.ACTIVE).locale("ja").timezone("Asia/Tokyo")
                    .isSearchable(true).build()).getId();
            plans.saveAndFlush(PlanEntity.builder().planKey(planKey).baseMonthlyPriceJpy(0)
                    .displayNameKey("it1931").descriptionKey("it1931").sortOrder(0).enabled(true).build());
            features.saveAndFlush(FeatureCatalogEntity.builder().featureKey(featureKey)
                    .category(FeatureCategory.INTERNAL).addonAvailable(false).freeForNonprofit(false)
                    .displayNameKey("it1931").descriptionKey("it1931").sortOrder(0).enabled(true).build());
            planFeatures.saveAndFlush(PlanFeatureEntity.builder().planKey(planKey).featureKey(featureKey).build());
        });
    }

    @AfterEach
    void fixtureだけを撤去する() {
        transactions.executeWithoutResult(tx -> {
            if (actor != null) {
                for (BillingContractEntity contract : contractRepository
                        .findByScopeKindAndScopeIdAndDeletedAtIsNullOrderByContractedAtDesc(
                                EntitlementScopeKind.USER, actor)) {
                    entitlements.deleteAll(entitlements.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(
                            EntitlementSourceKind.PLAN, contract.getId()));
                    pointers.hardDeleteBySlotAndContractId(contract.getScopeKind(), contract.getScopeId(),
                            ContractKind.PLAN, "", contract.getId());
                    contractRepository.delete(contract);
                }
                contractRepository.flush();
            }
            planFeatures.deleteAll(planFeatures.findByPlanKey(planKey));
            planFeatures.flush();
            plans.deleteById(planKey);
            features.deleteById(featureKey);
            if (actor != null) {
                users.deleteById(actor);
            }
        });
    }

    @Test
    void 会員向けカタログ取得は接続1本のプールで接続待ちにならない() {
        PlanCatalogResponse response = catalog.getCatalog();

        List<String> keys = response.getPlans().stream().map(item -> item.getPlanKey()).toList();
        assertThat(keys).contains(planKey);
    }

    @Test
    void createContractは接続1本のプールで接続待ちにならず契約を保存する() {
        BillingContractService.ContractResult result = contracts.createContract(EntitlementScopeKind.USER, actor,
                null, ContractKind.PLAN, planKey, null, actor);

        assertThat(result.status()).isEqualTo(ContractStatus.ACTIVE);
        assertThat(result.grantedFeatureKeys()).containsExactly(featureKey);
        assertThat(contractRepository.findById(result.contractId())).isPresent();
    }
}
