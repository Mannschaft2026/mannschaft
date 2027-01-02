package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link BillingContractService} 単体テスト（試練先行）。
 *
 * <p>対象 AC: AC-16（取消時 evict 呼び出し）／AC-19（プラン変更で旧 revoke＋新発行）／
 * AC-20（解約で由来 entitlements 全 revoke）／AC-21（uk_ent_grant 二重発行→DUPLICATE_ENTITLEMENT 409）／
 * AC-28/30（uk_acp_slot 二重契約→CONTRACT_ALREADY_ACTIVE 409）。IDOR 二重防御（スコープ不一致→404 秘匿）も検証。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BillingContractService 単体テスト（契約作成/解約/変更）")
class BillingContractServiceTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-07-10T00:00:00Z"), ZoneOffset.UTC);

    @Mock private BillingContractRepository billingContractRepository;
    @Mock private ActiveContractPointerRepository activeContractPointerRepository;
    @Mock private EntitlementRepository entitlementRepository;
    @Mock private PlanRepository planRepository;
    @Mock private PlanFeatureRepository planFeatureRepository;
    @Mock private FeatureCatalogRepository featureCatalogRepository;
    @Mock private ScopeMemberCountService scopeMemberCountService;
    @Mock private EntitlementCacheEvictor cacheEvictor;
    @Mock private BillingPaymentGateway billingPaymentGateway;
    @Mock private BillingPriceResolver billingPriceResolver;
    @Mock private BillingOperationAuthorizer billingOperationAuthorizer;
    /** PR6a: 旧経路の pointer ガード（AC-20/21）・D3 の検疫貫通で新たに必要になった協調相手。 */
    @Mock private BillingContractOperationSagaService billingContractOperationSagaService;
    @Mock private PlatformTransactionManager transactionManager;
    @Mock private EntityManager entityManager;

    private BillingContractService service;

    @Test
    void system停止は既払い期限を変えず検証済み更新のみ延長する() {
        UUID id = UUID.randomUUID();
        var contract = activeContract(id, EntitlementScopeKind.TEAM, 7L, ContractKind.ADDON, null);
        contract.setPspCustomerRef("cus");
        var initialEnd = java.time.LocalDateTime.of(2026, 8, 1, 0, 0);
        contract.setCurrentPeriodEnd(initialEnd);
        var grant = EntitlementEntity.builder().featureKey("feature").validUntil(initialEnd).build();
        given(billingContractRepository.findByIdForUpdate(id)).willReturn(Optional.of(contract));
        service.recordCampaignSystemStop(id, "cus");
        assertThat(contract.getCurrentPeriodEnd()).isEqualTo(initialEnd);
        assertThat(grant.getValidUntil()).isEqualTo(initialEnd);
        assertThat(contract.getCancelledAt()).isNotNull();
        assertThatThrownBy(() -> service.bindCampaignRenewal(
                id, "cus", "sub", Instant.parse("2026-09-01T00:00:00Z"), false))
                .isInstanceOf(IllegalStateException.class);
        given(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.ADDON, id))
                .willReturn(List.of(grant));
        service.bindCampaignRenewal(id, "cus", "sub", Instant.parse("2026-09-01T00:00:00Z"), true);
        assertThat(grant.getValidUntil()).isEqualTo(java.time.LocalDateTime.of(2026, 9, 1, 0, 0));
        assertThat(contract.getCancelledAt()).isNotNull();
    }

    @BeforeEach
    void setUp() {
        // F20.3 リファクタ: entitlements 発行は EntitlementIssuanceService へ抽出済み。
        // 実体を注入する（モック entitlementRepository へ委譲するため、既存の saveAll/flush 検証はそのまま通る）。
        EntitlementIssuanceService issuanceService =
                new EntitlementIssuanceService(entitlementRepository, FIXED_CLOCK);
        service = new BillingContractService(
                billingContractRepository, activeContractPointerRepository, entitlementRepository,
                planRepository, planFeatureRepository, featureCatalogRepository,
                scopeMemberCountService, cacheEvictor, FIXED_CLOCK, billingPaymentGateway,
                billingPriceResolver, issuanceService, billingOperationAuthorizer,
                billingContractOperationSagaService, transactionManager, entityManager);
    }

    private PlanEntity plan(String key, boolean enabled) {
        return PlanEntity.builder().planKey(key)
                .displayNameKey("k.name").descriptionKey("k.desc")
                .sortOrder(1).enabled(enabled).build();
    }

    private PlanFeatureEntity pf(String planKey, String featureKey) {
        return PlanFeatureEntity.builder().planKey(planKey).featureKey(featureKey).build();
    }

    private FeatureCatalogEntity feature(String key, boolean enabled, boolean addonAvailable) {
        return FeatureCatalogEntity.builder().featureKey(key).category(FeatureCategory.INTERNAL)
                .addonAvailable(addonAvailable).freeForNonprofit(false)
                .displayNameKey("k.name").descriptionKey("k.desc").sortOrder(0).enabled(enabled).build();
    }

    private BillingContractEntity activeContract(
            UUID id, EntitlementScopeKind scopeKind, Long scopeId, ContractKind kind, String planKey) {
        BillingContractEntity c = BillingContractEntity.builder()
                .scopeKind(scopeKind).scopeId(scopeId).contractKind(kind).planKey(planKey)
                .status(ContractStatus.ACTIVE).contractedAt(java.time.LocalDateTime.now()).build();
        c.setId(id);
        return c;
    }

    @SuppressWarnings("unchecked")
    private void stubSaveAssignsId() {
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> {
            BillingContractEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(UUID.randomUUID());
            }
            return e;
        });
        given(entitlementRepository.saveAll(anyList())).willAnswer(inv -> inv.getArgument(0));
    }

    // ============================================================
    // 作成
    // ============================================================

    @Test
    @DisplayName("PLAN 契約作成: entitlements 発行＋pointer 確保＋evict（AC-01/16 系）")
    void createPlanContract_success() {
        stubSaveAssignsId();
        given(planRepository.findAllById(List.of("FULL"))).willReturn(List.of(plan("FULL", true)));
        given(planFeatureRepository.findByPlanKey("FULL"))
                .willReturn(List.of(pf("FULL", FeatureKeys.ADS_HIDE), pf("FULL", FeatureKeys.TEMPLATE_PREMIUM_MODULES)));
        given(billingPriceResolver.resolvePlanPrice(any(PlanEntity.class), eq(EntitlementScopeKind.TEAM), eq(10L)))
                .willReturn(new BillingPriceResolver.ResolvedPlanPrice(0, 34, null));

        BillingContractService.ContractResult result = service.createContract(
                EntitlementScopeKind.TEAM, 10L, 99L, ContractKind.PLAN, "FULL", null, 7L);

        assertThat(result.status()).isEqualTo(ContractStatus.ACTIVE);
        assertThat(result.grantedFeatureKeys())
                .containsExactlyInAnyOrder(FeatureKeys.ADS_HIDE, FeatureKeys.TEMPLATE_PREMIUM_MODULES);
        assertThat(result.memberCountSnapshot()).isEqualTo(34);

        // pointer は PLAN スロット（addon_feature_key=""）で確保。
        ArgumentCaptor<ActiveContractPointerEntity> ptr = ArgumentCaptor.forClass(ActiveContractPointerEntity.class);
        verify(activeContractPointerRepository).saveAndFlush(ptr.capture());
        assertThat(ptr.getValue().getAddonFeatureKey()).isEmpty();
        assertThat(ptr.getValue().getContractId()).isNotNull();

        // entitlements は 2 件・source_kind=PLAN・valid_until=NULL。
        ArgumentCaptor<List<EntitlementEntity>> ents = ArgumentCaptor.forClass(List.class);
        verify(entitlementRepository).saveAll(ents.capture());
        assertThat(ents.getValue()).hasSize(2)
                .allSatisfy(e -> {
                    assertThat(e.getSourceKind()).isEqualTo(EntitlementSourceKind.PLAN);
                    assertThat(e.getValidUntil()).isNull();
                });

        verify(cacheEvictor).evictScopeFeatures(eq(EntitlementScopeKind.TEAM), eq(10L),
                argThatContains(FeatureKeys.ADS_HIDE, FeatureKeys.TEMPLATE_PREMIUM_MODULES));
    }

    @Test
    @DisplayName("AC-2: 新規 TEAM/ORG 契約作成時、payer_user_id は created_by（operatorUserId）と同値で初期化される")
    void createContract_initializesPayerUserIdFromCreatedBy() {
        stubSaveAssignsId();
        given(planRepository.findAllById(List.of("FULL"))).willReturn(List.of(plan("FULL", true)));
        given(planFeatureRepository.findByPlanKey("FULL")).willReturn(List.of(pf("FULL", FeatureKeys.ADS_HIDE)));
        given(billingPriceResolver.resolvePlanPrice(any(PlanEntity.class), eq(EntitlementScopeKind.TEAM), eq(10L)))
                .willReturn(new BillingPriceResolver.ResolvedPlanPrice(0, 34, null));

        service.createContract(EntitlementScopeKind.TEAM, 10L, 99L, ContractKind.PLAN, "FULL", null, 7L);

        ArgumentCaptor<BillingContractEntity> captor = ArgumentCaptor.forClass(BillingContractEntity.class);
        verify(billingContractRepository).save(captor.capture());
        assertThat(captor.getValue().getCreatedBy()).isEqualTo(7L);
        assertThat(captor.getValue().getPayerUserId()).isEqualTo(7L);
    }

    @Test
    @DisplayName("AC-28/30: pointer の uk_acp_slot 衝突は CONTRACT_ALREADY_ACTIVE（entitlements 未発行）")
    void createContract_duplicatePointer_throwsAlreadyActive() {
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> {
            BillingContractEntity e = inv.getArgument(0);
            e.setId(UUID.randomUUID());
            return e;
        });
        given(planRepository.findAllById(List.of("FULL"))).willReturn(List.of(plan("FULL", true)));
        given(planFeatureRepository.findByPlanKey("FULL")).willReturn(List.of(pf("FULL", FeatureKeys.ADS_HIDE)));
        given(billingPriceResolver.resolvePlanPrice(any(PlanEntity.class), eq(EntitlementScopeKind.TEAM), eq(10L)))
                .willReturn(new BillingPriceResolver.ResolvedPlanPrice(0, 5, null));
        given(activeContractPointerRepository.saveAndFlush(any()))
                .willThrow(new DataIntegrityViolationException("uk_acp_slot"));

        assertThatThrownBy(() -> service.createContract(
                EntitlementScopeKind.TEAM, 10L, 99L, ContractKind.PLAN, "FULL", null, 7L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.CONTRACT_ALREADY_ACTIVE);

        verify(entitlementRepository, never()).saveAll(anyList());
        verify(cacheEvictor, never()).evictScopeFeatures(any(), any(), anyList());
    }

    @Test
    @DisplayName("AC-21: entitlements の uk_ent_grant 衝突は DUPLICATE_ENTITLEMENT")
    void createContract_duplicateEntitlement_throwsDuplicate() {
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> {
            BillingContractEntity e = inv.getArgument(0);
            e.setId(UUID.randomUUID());
            return e;
        });
        given(planRepository.findAllById(List.of("FULL"))).willReturn(List.of(plan("FULL", true)));
        given(planFeatureRepository.findByPlanKey("FULL")).willReturn(List.of(pf("FULL", FeatureKeys.ADS_HIDE)));
        given(billingPriceResolver.resolvePlanPrice(any(PlanEntity.class), eq(EntitlementScopeKind.TEAM), eq(10L)))
                .willReturn(new BillingPriceResolver.ResolvedPlanPrice(0, 5, null));
        given(entitlementRepository.saveAll(anyList())).willAnswer(inv -> inv.getArgument(0));
        org.mockito.BDDMockito.willThrow(new DataIntegrityViolationException("uk_ent_grant"))
                .given(entitlementRepository).flush();

        assertThatThrownBy(() -> service.createContract(
                EntitlementScopeKind.TEAM, 10L, 99L, ContractKind.PLAN, "FULL", null, 7L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.DUPLICATE_ENTITLEMENT);
    }

    @Test
    @DisplayName("ADDON 契約作成: addon_available=false は ADDON_NOT_AVAILABLE")
    void createAddon_notAvailable_throws() {
        given(featureCatalogRepository.findById(FeatureKeys.ADS_HIDE))
                .willReturn(Optional.of(feature(FeatureKeys.ADS_HIDE, true, false)));

        assertThatThrownBy(() -> service.createContract(
                EntitlementScopeKind.USER, 3L, null, ContractKind.ADDON, null, FeatureKeys.ADS_HIDE, 3L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.ADDON_NOT_AVAILABLE);
    }

    @Test
    @DisplayName("USER の ADDON 契約作成は member_count/band を解決しない（USER はバンド無し）")
    void createAddon_userSuccess_noMemberCount() {
        given(featureCatalogRepository.findById(FeatureKeys.ADS_HIDE))
                .willReturn(Optional.of(feature(FeatureKeys.ADS_HIDE, true, true)));
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> {
            BillingContractEntity e = inv.getArgument(0);
            e.setId(UUID.randomUUID());
            return e;
        });
        given(entitlementRepository.saveAll(anyList())).willAnswer(inv -> inv.getArgument(0));

        BillingContractService.ContractResult result = service.createContract(
                EntitlementScopeKind.USER, 3L, null, ContractKind.ADDON, null, FeatureKeys.ADS_HIDE, 3L);

        assertThat(result.memberCountSnapshot()).isNull();
        assertThat(result.grantedFeatureKeys()).containsExactly(FeatureKeys.ADS_HIDE);
        // pointer は ADDON スロット（addon_feature_key=featureKey）。
        ArgumentCaptor<ActiveContractPointerEntity> ptr = ArgumentCaptor.forClass(ActiveContractPointerEntity.class);
        verify(activeContractPointerRepository).saveAndFlush(ptr.capture());
        assertThat(ptr.getValue().getAddonFeatureKey()).isEqualTo(FeatureKeys.ADS_HIDE);
        // USER なので member count は算出しない。
        verify(scopeMemberCountService, never()).countActiveMembers(any(), any());
    }

    @Test
    void 承認済みの初月権利は翌月初を期限に発行する() {
        UUID id = UUID.randomUUID();
        LocalDateTime nextMonth = LocalDateTime.of(2026, 12, 31, 15, 0);
        var contract = BillingContractEntity.builder().scopeKind(EntitlementScopeKind.USER).scopeId(3L)
                .contractKind(ContractKind.ADDON).featureKey(FeatureKeys.ADS_HIDE).status(ContractStatus.PENDING)
                .build();
        contract.setId(id);
        given(billingContractRepository.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(contract));

        service.activateApprovedCheckout(id, "cus_approved", nextMonth.toInstant(ZoneOffset.UTC));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EntitlementEntity>> grants = ArgumentCaptor.forClass(List.class);
        verify(entitlementRepository).saveAll(grants.capture());
        assertThat(grants.getValue()).singleElement().extracting(EntitlementEntity::getValidUntil).isEqualTo(nextMonth);
        assertThat(contract.getPspCustomerRef()).isEqualTo("cus_approved");
        assertThat(contract.getPspSubscriptionRef()).isNull();
    }

    @Test
    void 遅延した初回入金では既に終了した初月の権利だけを記録する() {
        UUID id = UUID.randomUUID();
        LocalDateTime contractedAt = LocalDateTime.of(2026, 6, 20, 0, 0);
        LocalDateTime initialEnd = LocalDateTime.of(2026, 6, 30, 15, 0);
        var contract = BillingContractEntity.builder().scopeKind(EntitlementScopeKind.USER).scopeId(3L)
                .contractKind(ContractKind.ADDON).featureKey(FeatureKeys.ADS_HIDE).status(ContractStatus.PENDING)
                .contractedAt(contractedAt).build();
        contract.setId(id);
        given(billingContractRepository.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(contract));

        service.activateApprovedCheckout(id, "cus_approved", initialEnd.toInstant(ZoneOffset.UTC));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EntitlementEntity>> grants = ArgumentCaptor.forClass(List.class);
        verify(entitlementRepository).saveAll(grants.capture());
        assertThat(grants.getValue()).singleElement().satisfies(grant -> {
            assertThat(grant.getValidFrom()).isEqualTo(contractedAt);
            assertThat(grant.getValidUntil()).isEqualTo(initialEnd);
        });
        assertThat(contract.getCurrentPeriodEnd()).isEqualTo(initialEnd);
    }

    @Test
    void 解放済み予約から現在入金した区間だけに権利を発行する() {
        UUID id = UUID.randomUUID();
        var contract = BillingContractEntity.builder().scopeKind(EntitlementScopeKind.USER).scopeId(3L)
                .contractKind(ContractKind.ADDON).featureKey(FeatureKeys.ADS_HIDE).status(ContractStatus.ACTIVE)
                .currentPeriodEnd(LocalDateTime.of(2026, 4, 30, 15, 0)).pspSubscriptionRef("sub_recovered").build();
        contract.setId(id);
        given(billingContractRepository.findByIdForUpdate(id)).willReturn(Optional.of(contract));

        service.restoreApprovedCheckoutPaidWindow(id, "sub_recovered",
                Instant.parse("2026-06-30T15:00:00Z"), Instant.parse("2026-07-31T15:00:00Z"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EntitlementEntity>> grants = ArgumentCaptor.forClass(List.class);
        verify(entitlementRepository).saveAll(grants.capture());
        assertThat(grants.getValue()).singleElement().satisfies(grant -> {
            assertThat(grant.getValidFrom()).isEqualTo(LocalDateTime.of(2026, 6, 30, 15, 0));
            assertThat(grant.getValidUntil()).isEqualTo(LocalDateTime.of(2026, 7, 31, 15, 0));
        });
        assertThat(contract.getCurrentPeriodEnd()).isEqualTo(LocalDateTime.of(2026, 7, 31, 15, 0));
    }

    @Test
    void 歴史入金の期間が既に終了していれば回収した権利を発行しない() {
        UUID id = UUID.randomUUID();

        assertThatThrownBy(() -> service.restoreApprovedCheckoutPaidWindow(id, "sub_recovered",
                Instant.parse("2026-05-31T15:00:00Z"), Instant.parse("2026-06-30T15:00:00Z")))
                .isInstanceOf(IllegalStateException.class);

        verify(billingContractRepository, never()).findByIdForUpdate(any());
        verify(entitlementRepository, never()).saveAll(anyList());
    }

    @ParameterizedTest
    @CsvSource({"6, PAST_DUE, PAST_DUE", "7, PAST_DUE, ACTIVE", "8, PAST_DUE, PAST_DUE",
            "7, CANCELLED, CANCELLED"})
    void 回収済み契約は現在の入金でのみ延滞を解除し取消済みなら更新しない(
            int paidMonth, ContractStatus initialStatus, ContractStatus expectedStatus) {
        UUID id = UUID.randomUUID();
        String subscription = "sub_recovered";
        var contract = activeContract(id, EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "FULL");
        var month = java.time.YearMonth.of(2026, paidMonth);
        var from = month.atDay(1).atStartOfDay().minusHours(9);
        var until = month.plusMonths(1).atDay(1).atStartOfDay().minusHours(9);
        contract.setPspSubscriptionRef(subscription);
        contract.setCurrentPeriodEnd(from);
        contract.setStatus(initialStatus);
        if (initialStatus == ContractStatus.CANCELLED) contract.setCancelledAt(from);
        var old = EntitlementEntity.builder().scopeKind(EntitlementScopeKind.TEAM).scopeId(10L)
                .validFrom(LocalDateTime.of(2026, 3, 1, 0, 0)).validUntil(LocalDateTime.of(2026, 4, 1, 0, 0)).build();
        var current = EntitlementEntity.builder().scopeKind(EntitlementScopeKind.TEAM).scopeId(10L)
                .featureKey(FeatureKeys.ADS_HIDE).validFrom(from.minusMonths(1)).validUntil(from).build();
        given(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull(subscription)).willReturn(Optional.of(contract));
        given(billingContractRepository.findByIdForUpdate(id)).willReturn(Optional.of(contract));
        given(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.PLAN, id))
                .willReturn(List.of(old, current));
        var evidence = new BillingContractService.ApprovedPaidPeriod(
                from.toInstant(ZoneOffset.UTC), until.toInstant(ZoneOffset.UTC));

        if (initialStatus == ContractStatus.CANCELLED) {
            assertThatThrownBy(() -> service.extendRecoveredApprovedCheckout(id, subscription, () -> evidence))
                    .isInstanceOf(IllegalStateException.class);
            verify(billingContractRepository, never()).save(any());
            verify(entitlementRepository, never()).saveAll(anyList());
            assertThat(current.getValidUntil()).isEqualTo(from);
        } else {
            assertThat(service.extendRecoveredApprovedCheckout(id, subscription, () -> evidence)).isTrue();
            assertThat(current.getValidUntil()).isEqualTo(until);
        }

        assertThat(old.getValidUntil()).isEqualTo(LocalDateTime.of(2026, 4, 1, 0, 0));
        assertThat(contract.getCurrentPeriodEnd()).isEqualTo(current.getValidUntil());
        assertThat(contract.getStatus()).isEqualTo(expectedStatus);
    }

    @Test
    void 初回継続請求は初月の権利を継続して契約期間を更新する() {
        UUID id = UUID.randomUUID();
        LocalDateTime start = LocalDateTime.of(2026, 12, 31, 15, 0);
        var contract = activeContract(id, EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "FULL");
        contract.setPspSubscriptionRef("sub_approved");
        contract.setCurrentPeriodEnd(start);
        contract.setStatus(ContractStatus.PAST_DUE);
        var entitlement = EntitlementEntity.builder().scopeKind(EntitlementScopeKind.TEAM).scopeId(10L)
                .featureKey(FeatureKeys.ADS_HIDE).validUntil(start).build();
        given(billingContractRepository.findByIdForUpdate(id)).willReturn(Optional.of(contract));
        given(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.PLAN, id))
                .willReturn(List.of(entitlement));

        service.completeApprovedFirstRenewal(id, "sub_approved", start.toInstant(ZoneOffset.UTC),
                    advanceCheckoutMonth(start, 1).toInstant(ZoneOffset.UTC), () -> false);

        assertThat(entitlement.getValidUntil()).isNull();
        assertThat(contract.getStatus()).isEqualTo(ContractStatus.ACTIVE);
        assertThat(contract.getCurrentPeriodEnd()).isEqualTo(advanceCheckoutMonth(start, 1));
        verify(entitlementRepository).saveAll(List.of(entitlement));
        verify(billingContractRepository).save(contract);
    }

    @Test
    void 既に終わった初回継続請求だけでは現在の権利を回復しない() {
        UUID id = UUID.randomUUID();
        LocalDateTime start = LocalDateTime.of(2026, 4, 30, 15, 0);
        var contract = activeContract(id, EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "FULL");
        contract.setPspSubscriptionRef("sub_approved");
        contract.setCurrentPeriodEnd(start);
        var entitlement = EntitlementEntity.builder().scopeKind(EntitlementScopeKind.TEAM).scopeId(10L)
                .featureKey(FeatureKeys.ADS_HIDE).validUntil(start).build();
        given(billingContractRepository.findByIdForUpdate(id)).willReturn(Optional.of(contract));
        given(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.PLAN, id))
                .willReturn(List.of(entitlement));

        service.completeApprovedFirstRenewal(id, "sub_approved", start.toInstant(ZoneOffset.UTC),
                    advanceCheckoutMonth(start, 1).toInstant(ZoneOffset.UTC), () -> false);

        assertThat(entitlement.getValidUntil()).isEqualTo(start);
        assertThat(contract.getCurrentPeriodEnd()).isEqualTo(start);
        verify(entitlementRepository, never()).saveAll(anyList());
        verify(billingContractRepository, never()).save(any());
    }

    @Test
    void 遅延した初回請求は後続の入金期間と支払失敗を維持して初月の権利を継続する() {
        UUID id = UUID.randomUUID();
        LocalDateTime start = LocalDateTime.of(2026, 12, 31, 15, 0);
        LocalDateTime laterEnd = advanceCheckoutMonth(start, 2);
        var contract = activeContract(id, EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "FULL");
        contract.setPspSubscriptionRef("sub_approved");
        contract.setCurrentPeriodEnd(laterEnd);
        contract.setStatus(ContractStatus.PAST_DUE);
        var entitlement = EntitlementEntity.builder().scopeKind(EntitlementScopeKind.TEAM).scopeId(10L)
                .featureKey(FeatureKeys.ADS_HIDE).validUntil(start).build();
        given(billingContractRepository.findByIdForUpdate(id)).willReturn(Optional.of(contract));
        given(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.PLAN, id))
                .willReturn(List.of(entitlement));

        service.completeApprovedFirstRenewal(id, "sub_approved", start.toInstant(ZoneOffset.UTC),
                    advanceCheckoutMonth(start, 1).toInstant(ZoneOffset.UTC), () -> false);

        assertThat(entitlement.getValidUntil()).isNull();
        assertThat(contract.getStatus()).isEqualTo(ContractStatus.PAST_DUE);
        assertThat(contract.getCurrentPeriodEnd()).isEqualTo(laterEnd);
        verify(entitlementRepository).saveAll(List.of(entitlement));
        verify(billingContractRepository, never()).save(any());
    }

    @Test
    void 後続請求の確定済み失敗が先に届いた場合は初回権利を更新して未払い状態を維持する() {
        UUID id = UUID.randomUUID();
        LocalDateTime start = LocalDateTime.of(2026, 12, 31, 15, 0);
        var contract = activeContract(id, EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "FULL");
        contract.setPspSubscriptionRef("sub_approved");
        contract.setCurrentPeriodEnd(start);
        contract.setStatus(ContractStatus.PAST_DUE);
        var entitlement = EntitlementEntity.builder().scopeKind(EntitlementScopeKind.TEAM).scopeId(10L)
                .featureKey(FeatureKeys.ADS_HIDE).validUntil(start).build();
        given(billingContractRepository.findByIdForUpdate(id)).willReturn(Optional.of(contract));
        given(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.PLAN, id))
                .willReturn(List.of(entitlement));

        service.completeApprovedFirstRenewal(id, "sub_approved", start.toInstant(ZoneOffset.UTC),
                    advanceCheckoutMonth(start, 1).toInstant(ZoneOffset.UTC), () -> true);

        assertThat(entitlement.getValidUntil()).isNull();
        assertThat(contract.getCurrentPeriodEnd()).isEqualTo(advanceCheckoutMonth(start, 1));
        assertThat(contract.getStatus()).isEqualTo(ContractStatus.PAST_DUE);
    }

    @Test
    void Subscription未紐付けなら継続請求を拒否する() {
        UUID id = UUID.randomUUID();
        LocalDateTime start = LocalDateTime.of(2026, 12, 31, 15, 0);
        var contract = activeContract(id, EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "FULL");
        contract.setCurrentPeriodEnd(advanceCheckoutMonth(start, 2));
        given(billingContractRepository.findByIdForUpdate(id)).willReturn(Optional.of(contract));

        assertThatThrownBy(() -> service.completeApprovedFirstRenewal(id, "sub_approved", start.toInstant(ZoneOffset.UTC),
                    advanceCheckoutMonth(start, 1).toInstant(ZoneOffset.UTC), () -> false))
                .isInstanceOf(IllegalStateException.class);

        verify(entitlementRepository, never()).saveAll(anyList());
        verify(billingContractRepository, never()).save(any());
    }

    @Test
    void 月初以外に終わる初回継続請求を拒否する() {
        UUID id = UUID.randomUUID();
        LocalDateTime start = LocalDateTime.of(2026, 12, 31, 15, 0);

        assertThatThrownBy(() -> service.completeApprovedFirstRenewal(id, "sub_approved", start.toInstant(ZoneOffset.UTC),
                    start.plusDays(20).toInstant(ZoneOffset.UTC), () -> false))
                .isInstanceOf(IllegalArgumentException.class);

        verify(billingContractRepository, never()).findByIdForUpdate(any());
    }

    @Test
    void 初回継続請求で既に解約済みなら契約や権利を書き換えない() {
        UUID id = UUID.randomUUID();
        LocalDateTime start = LocalDateTime.of(2026, 12, 31, 15, 0);
        var contract = activeContract(id, EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "FULL");
        contract.setPspSubscriptionRef("sub_approved");
        contract.setCurrentPeriodEnd(start);
        contract.setCancelledAt(start.minusDays(1));
        given(billingContractRepository.findByIdForUpdate(id)).willReturn(Optional.of(contract));

        assertThatThrownBy(() -> service.completeApprovedFirstRenewal(id, "sub_approved", start.toInstant(ZoneOffset.UTC),
                    advanceCheckoutMonth(start, 1).toInstant(ZoneOffset.UTC), () -> false))
                .isInstanceOf(IllegalStateException.class);

        verify(billingContractRepository, never()).save(any());
        verify(entitlementRepository, never()).saveAll(anyList());
    }

    // ============================================================
    // 解約
    // ============================================================

    private static LocalDateTime advanceCheckoutMonth(LocalDateTime utc, int months) {
        return utc.plusHours(9).plusMonths(months).minusHours(9);
    }

    @Test
    @DisplayName("AC-20/16: 解約で由来 entitlements 全 revoke＋pointer 物理 DELETE＋evict")
    void cancelContract_revokesAndEvicts() {
        UUID cid = UUID.randomUUID();
        BillingContractEntity contract = activeContract(cid, EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "FULL");
        given(billingContractRepository.findByIdAndDeletedAtIsNull(cid)).willReturn(Optional.of(contract));
        EntitlementEntity e1 = EntitlementEntity.builder().scopeKind(EntitlementScopeKind.TEAM).scopeId(10L)
                .featureKey(FeatureKeys.ADS_HIDE).sourceKind(EntitlementSourceKind.PLAN).sourceRefId(cid)
                .validFrom(java.time.LocalDateTime.now()).build();
        EntitlementEntity e2 = EntitlementEntity.builder().scopeKind(EntitlementScopeKind.TEAM).scopeId(10L)
                .featureKey(FeatureKeys.TEMPLATE_PREMIUM_MODULES).sourceKind(EntitlementSourceKind.PLAN).sourceRefId(cid)
                .validFrom(java.time.LocalDateTime.now()).build();
        given(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.PLAN, cid))
                .willReturn(List.of(e1, e2));

        BillingContractService.ContractResult result =
                service.cancelContract(EntitlementScopeKind.TEAM, 10L, cid, 7L);

        assertThat(contract.getStatus()).isEqualTo(ContractStatus.CANCELLED);
        assertThat(contract.getCancelledAt()).isNotNull();
        assertThat(e1.getRevokedAt()).isNotNull();
        assertThat(e1.getRevokedBy()).isEqualTo(7L);
        assertThat(e2.getRevokedAt()).isNotNull();
        assertThat(result.revokedFeatureKeys())
                .containsExactlyInAnyOrder(FeatureKeys.ADS_HIDE, FeatureKeys.TEMPLATE_PREMIUM_MODULES);

        verify(activeContractPointerRepository).hardDeleteBySlot(
                EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "");
        verify(cacheEvictor).evictScopeFeatures(eq(EntitlementScopeKind.TEAM), eq(10L),
                argThatContains(FeatureKeys.ADS_HIDE, FeatureKeys.TEMPLATE_PREMIUM_MODULES));
    }

    @Test
    @DisplayName("evict は AFTER_COMMIT に遅延登録される（コミット前は evict しない・stale 再ポピュレート防止）")
    void cancelContract_evictDeferredUntilAfterCommit() {
        UUID cid = UUID.randomUUID();
        BillingContractEntity contract = activeContract(cid, EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "FULL");
        given(billingContractRepository.findByIdAndDeletedAtIsNull(cid)).willReturn(Optional.of(contract));
        EntitlementEntity e1 = EntitlementEntity.builder().scopeKind(EntitlementScopeKind.TEAM).scopeId(10L)
                .featureKey(FeatureKeys.ADS_HIDE).sourceKind(EntitlementSourceKind.PLAN).sourceRefId(cid)
                .validFrom(java.time.LocalDateTime.now()).build();
        given(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.PLAN, cid))
                .willReturn(List.of(e1));

        // トランザクション同期を能動化（@Transactional 実行中を模擬）。
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            service.cancelContract(EntitlementScopeKind.TEAM, 10L, cid, 7L);

            // コミット前: evict はまだ呼ばれていない（遅延登録のみ）。
            verify(cacheEvictor, never()).evictScopeFeatures(any(), any(), anyList());
            var syncs = org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations();
            assertThat(syncs).hasSize(1);

            // コミット確定を模擬 → afterCommit で evict が走る。
            syncs.forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
            verify(cacheEvictor).evictScopeFeatures(eq(EntitlementScopeKind.TEAM), eq(10L),
                    argThatContains(FeatureKeys.ADS_HIDE));
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("IDOR 二重防御: 他スコープの契約 ID は CONTRACT_NOT_FOUND（404 秘匿）")
    void cancelContract_wrongScope_throwsNotFound() {
        UUID cid = UUID.randomUUID();
        BillingContractEntity contract = activeContract(cid, EntitlementScopeKind.TEAM, 99L, ContractKind.PLAN, "FULL");
        contract.setPriceJpySnapshot(2000);
        contract.setPspSubscriptionRef("sub_other_scope");
        given(billingContractRepository.findByIdAndDeletedAtIsNull(cid)).willReturn(Optional.of(contract));

        assertThatThrownBy(() -> service.cancelContract(EntitlementScopeKind.TEAM, 10L, cid, 7L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.CONTRACT_NOT_FOUND);
        verify(billingContractOperationSagaService, never()).captureCustomerLink(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("既に CANCELLED の契約の解約は CONTRACT_NOT_CANCELLABLE")
    void cancelContract_alreadyCancelled_throws() {
        UUID cid = UUID.randomUUID();
        BillingContractEntity contract = activeContract(cid, EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "FULL");
        contract.setStatus(ContractStatus.CANCELLED);
        given(billingContractRepository.findByIdAndDeletedAtIsNull(cid)).willReturn(Optional.of(contract));

        assertThatThrownBy(() -> service.cancelContract(EntitlementScopeKind.TEAM, 10L, cid, 7L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.CONTRACT_NOT_CANCELLABLE);
    }

    // ============================================================
    // プラン変更
    // ============================================================

    @Test
    @DisplayName("AC-19: プラン変更で旧契約 revoke＋新契約発行＋pointer 付け替え＋旧∪新 evict")
    void changePlan_revokesOldIssuesNew() {
        UUID oldId = UUID.randomUUID();
        BillingContractEntity oldContract =
                activeContract(oldId, EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "BASIC");
        given(billingContractRepository.findByIdAndDeletedAtIsNull(oldId)).willReturn(Optional.of(oldContract));
        given(planRepository.findAllById(List.of("FULL"))).willReturn(List.of(plan("FULL", true)));
        given(planFeatureRepository.findByPlanKey("FULL"))
                .willReturn(List.of(pf("FULL", FeatureKeys.ADS_HIDE), pf("FULL", FeatureKeys.TEMPLATE_PREMIUM_MODULES)));
        given(billingPriceResolver.resolvePlanPrice(any(PlanEntity.class), eq(EntitlementScopeKind.TEAM), eq(10L)))
                .willReturn(new BillingPriceResolver.ResolvedPlanPrice(0, 20, null));
        // 旧契約由来（BASIC の 1 機能）を revoke 対象に。
        EntitlementEntity old1 = EntitlementEntity.builder().scopeKind(EntitlementScopeKind.TEAM).scopeId(10L)
                .featureKey(FeatureKeys.LEGACY_PAID_PLAN_BUNDLE).sourceKind(EntitlementSourceKind.PLAN)
                .sourceRefId(oldId).validFrom(java.time.LocalDateTime.now()).build();
        given(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.PLAN, oldId))
                .willReturn(List.of(old1));
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> {
            BillingContractEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(UUID.randomUUID());
            }
            return e;
        });
        given(entitlementRepository.saveAll(anyList())).willAnswer(inv -> inv.getArgument(0));
        ActiveContractPointerEntity pointer = ActiveContractPointerEntity.builder()
                .scopeKind(EntitlementScopeKind.TEAM).scopeId(10L).contractKind(ContractKind.PLAN)
                .addonFeatureKey("").contractId(oldId).build();
        given(activeContractPointerRepository.findByScopeKindAndScopeIdAndContractKindAndAddonFeatureKey(
                EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "")).willReturn(Optional.of(pointer));

        BillingContractService.ContractResult result =
                service.changePlan(EntitlementScopeKind.TEAM, 10L, oldId, "FULL", 7L);

        assertThat(oldContract.getStatus()).isEqualTo(ContractStatus.CANCELLED);
        assertThat(old1.getRevokedAt()).isNotNull();
        assertThat(result.planKey()).isEqualTo("FULL");
        assertThat(result.grantedFeatureKeys())
                .containsExactlyInAnyOrder(FeatureKeys.ADS_HIDE, FeatureKeys.TEMPLATE_PREMIUM_MODULES);
        // pointer は新契約 ID へ付け替え（行を増やさない）。
        assertThat(pointer.getContractId()).isNotEqualTo(oldId);
        // 旧∪新 の feature_key を evict。
        verify(cacheEvictor).evictScopeFeatures(eq(EntitlementScopeKind.TEAM), eq(10L),
                argThatContains(FeatureKeys.LEGACY_PAID_PLAN_BUNDLE, FeatureKeys.ADS_HIDE,
                        FeatureKeys.TEMPLATE_PREMIUM_MODULES));
    }

    @Test
    @DisplayName("同一プランへの変更は CONTRACT_ALREADY_ACTIVE")
    void changePlan_samePlan_throws() {
        UUID oldId = UUID.randomUUID();
        BillingContractEntity oldContract =
                activeContract(oldId, EntitlementScopeKind.TEAM, 10L, ContractKind.PLAN, "FULL");
        given(billingContractRepository.findByIdAndDeletedAtIsNull(oldId)).willReturn(Optional.of(oldContract));

        assertThatThrownBy(() -> service.changePlan(EntitlementScopeKind.TEAM, 10L, oldId, "FULL", 7L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.CONTRACT_ALREADY_ACTIVE);
    }

    /** feature_key 集合を「指定要素を全て含む」で照合する ArgumentMatcher（順序不問）。 */
    private static java.util.Collection<String> argThatContains(String... keys) {
        return org.mockito.ArgumentMatchers.argThat(col -> {
            if (col == null) {
                return false;
            }
            for (String k : keys) {
                if (!col.contains(k)) {
                    return false;
                }
            }
            return true;
        });
    }
}
