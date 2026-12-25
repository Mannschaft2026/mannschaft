package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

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
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * F20.1 実決済（D-1〜D-4・2026-07-10 御裁可）: {@link BillingContractService} の決済フロー単体テスト（試練）。
 *
 * <p>対象 AC:</p>
 * <ul>
 *   <li>AC-32: 決済フロー起票は PENDING＋価格焼付＋pointer 確保・<b>entitlements 未発行</b></li>
 *   <li>AC-33: checkout.session.completed（activatePaidContract）で初めて ACTIVE＋発行＋PSP 焼付</li>
 *   <li>AC-34: activatePaidContract は冪等（既に ACTIVE なら二重発行ゼロ）</li>
 *   <li>AC-35: 有償解約=期末解約（cancel_at_period_end・ACTIVE 維持・valid_until=期末・半開区間）・
 *       subscription.deleted（expireSubscriptionContract）で EXPIRED＋失効</li>
 *   <li>AC-36: 無償解約=即時失効（既存フロー不変）</li>
 *   <li>AC-37: invoice.payment_failed→PAST_DUE（権利は触らない）・invoice.paid で回復</li>
 *   <li>AC-40: 価格入力前に結ばれた無償契約（snapshot NULL）は遡及されない（解約も即時のまま）</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BillingContractService 決済フロー単体テスト（PENDING/ACTIVE化/期末解約/PAST_DUE）")
class BillingContractServicePaymentTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-07-10T00:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.ofInstant(FIXED_CLOCK.instant(), ZoneOffset.UTC);
    private static final LocalDateTime PERIOD_END = NOW.plusMonths(1);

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

    @BeforeEach
    void setUp() {
        // F20.3 リファクタ: entitlements 発行は EntitlementIssuanceService へ抽出済み（実体を注入）。
        EntitlementIssuanceService issuanceService =
                new EntitlementIssuanceService(entitlementRepository, FIXED_CLOCK);
        service = new BillingContractService(
                billingContractRepository, activeContractPointerRepository, entitlementRepository,
                planRepository, planFeatureRepository, featureCatalogRepository,
                scopeMemberCountService, cacheEvictor, FIXED_CLOCK, billingPaymentGateway,
                billingPriceResolver, issuanceService, billingOperationAuthorizer,
                billingContractOperationSagaService, transactionManager, entityManager);
    }

    // ============================================================
    // ヘルパ
    // ============================================================

    private PlanEntity plan(String key) {
        return PlanEntity.builder().planKey(key)
                .displayNameKey("k.name").descriptionKey("k.desc").sortOrder(1).enabled(true).build();
    }

    private PlanFeatureEntity pf(String planKey, String featureKey) {
        return PlanFeatureEntity.builder().planKey(planKey).featureKey(featureKey).build();
    }

    private void stubSaveAssignsId() {
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> {
            BillingContractEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(UUID.randomUUID());
            }
            return e;
        });
    }

    /** 決済フローの契約行（status/snapshot/PSP を指定して生成）。 */
    private BillingContractEntity contract(
            UUID id, ContractStatus status, Integer priceJpySnapshot, String pspSubscriptionRef) {
        BillingContractEntity c = BillingContractEntity.builder()
                .scopeKind(EntitlementScopeKind.USER).scopeId(9L)
                .contractKind(ContractKind.PLAN).planKey("FULL")
                .status(status).priceJpySnapshot(priceJpySnapshot)
                .pspSubscriptionRef(pspSubscriptionRef)
                .contractedAt(NOW).build();
        c.setId(id);
        return c;
    }

    private EntitlementEntity ent(String featureKey) {
        return EntitlementEntity.builder()
                .scopeKind(EntitlementScopeKind.USER).scopeId(9L).featureKey(featureKey)
                .sourceKind(EntitlementSourceKind.PLAN).sourceRefId(UUID.randomUUID())
                .validFrom(NOW.minusDays(1)).build();
    }

    // ============================================================
    // AC-32: 決済フロー起票（PENDING・entitlements 未発行）
    // ============================================================

    @Test
    @DisplayName("AC-32: createPendingPaidContract は PENDING＋価格焼付＋pointer 確保・entitlements を発行しない")
    void ac32_createPendingPaidContract_pendingWithoutEntitlements() {
        stubSaveAssignsId();
        given(planRepository.findAllById(List.of("FULL"))).willReturn(List.of(plan("FULL")));
        given(billingPriceResolver.resolvePlanPrice(any(PlanEntity.class), eq(EntitlementScopeKind.USER), eq(9L)))
                .willReturn(new BillingPriceResolver.ResolvedPlanPrice(2000, null, null));
        given(planFeatureRepository.findByPlanKey("FULL")).willReturn(List.of(pf("FULL", "ads.hide")));

        BillingContractService.ContractResult result = service.createPendingPaidContract(
                EntitlementScopeKind.USER, 9L, null, ContractKind.PLAN, "FULL", null, 2000, 9L);

        assertThat(result.status()).isEqualTo(ContractStatus.PENDING);
        assertThat(result.priceJpySnapshot()).isEqualTo(2000);
        assertThat(result.grantedFeatureKeys()).isEmpty();

        // 契約行は PENDING＋price_jpy_snapshot=2000 で保存される。
        ArgumentCaptor<BillingContractEntity> captor = ArgumentCaptor.forClass(BillingContractEntity.class);
        verify(billingContractRepository).save(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo(ContractStatus.PENDING);
        assertThat(captor.getValue().getPriceJpySnapshot()).isEqualTo(2000);

        // pointer はスロット確保のため saveAndFlush される（uk_acp_slot 物理担保）。
        verify(activeContractPointerRepository).saveAndFlush(any(ActiveContractPointerEntity.class));
        // ★entitlements は未発行（入金 webhook で初めて発行・AC-33）。
        verify(entitlementRepository, never()).saveAll(anyList());
        // AC-2: 決済フロー起票（PENDING）でも payer_user_id は created_by と同値で初期化される。
        assertThat(captor.getValue().getPayerUserId()).isEqualTo(9L);
    }

    @Test
    @DisplayName("AC-32: PENDING スロット占有中の再契約は ENTITLEMENT_016（CONTRACT_PENDING_PAYMENT・409）")
    void ac32_pendingSlotConflict_throws016() {
        stubSaveAssignsId();
        given(planRepository.findAllById(List.of("FULL"))).willReturn(List.of(plan("FULL")));
        given(billingPriceResolver.resolvePlanPrice(any(PlanEntity.class), eq(EntitlementScopeKind.USER), eq(9L)))
                .willReturn(new BillingPriceResolver.ResolvedPlanPrice(2000, null, null));
        given(planFeatureRepository.findByPlanKey("FULL")).willReturn(List.of(pf("FULL", "ads.hide")));
        given(activeContractPointerRepository.saveAndFlush(any()))
                .willThrow(new DataIntegrityViolationException("uk_acp_slot"));

        // 既存スロットの契約は PENDING（入金前）。
        UUID existingId = UUID.randomUUID();
        ActiveContractPointerEntity pointer = ActiveContractPointerEntity.builder()
                .scopeKind(EntitlementScopeKind.USER).scopeId(9L)
                .contractKind(ContractKind.PLAN).addonFeatureKey("").contractId(existingId).build();
        given(activeContractPointerRepository.findByScopeKindAndScopeIdAndContractKindAndAddonFeatureKey(
                EntitlementScopeKind.USER, 9L, ContractKind.PLAN, ""))
                .willReturn(Optional.of(pointer));
        given(billingContractRepository.findByIdAndDeletedAtIsNull(existingId))
                .willReturn(Optional.of(contract(existingId, ContractStatus.PENDING, 2000, null)));

        assertThatThrownBy(() -> service.createPendingPaidContract(
                EntitlementScopeKind.USER, 9L, null, ContractKind.PLAN, "FULL", null, 2000, 9L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.CONTRACT_PENDING_PAYMENT);
    }

    @Test
    @DisplayName("AC-32: ACTIVE スロット占有中の再契約は従来どおり ENTITLEMENT_006（CONTRACT_ALREADY_ACTIVE・409）")
    void ac32_activeSlotConflict_throws006() {
        stubSaveAssignsId();
        given(planRepository.findAllById(List.of("FULL"))).willReturn(List.of(plan("FULL")));
        given(billingPriceResolver.resolvePlanPrice(any(PlanEntity.class), eq(EntitlementScopeKind.USER), eq(9L)))
                .willReturn(new BillingPriceResolver.ResolvedPlanPrice(2000, null, null));
        given(planFeatureRepository.findByPlanKey("FULL")).willReturn(List.of(pf("FULL", "ads.hide")));
        given(activeContractPointerRepository.saveAndFlush(any()))
                .willThrow(new DataIntegrityViolationException("uk_acp_slot"));

        UUID existingId = UUID.randomUUID();
        ActiveContractPointerEntity pointer = ActiveContractPointerEntity.builder()
                .scopeKind(EntitlementScopeKind.USER).scopeId(9L)
                .contractKind(ContractKind.PLAN).addonFeatureKey("").contractId(existingId).build();
        given(activeContractPointerRepository.findByScopeKindAndScopeIdAndContractKindAndAddonFeatureKey(
                EntitlementScopeKind.USER, 9L, ContractKind.PLAN, ""))
                .willReturn(Optional.of(pointer));
        given(billingContractRepository.findByIdAndDeletedAtIsNull(existingId))
                .willReturn(Optional.of(contract(existingId, ContractStatus.ACTIVE, null, null)));

        assertThatThrownBy(() -> service.createPendingPaidContract(
                EntitlementScopeKind.USER, 9L, null, ContractKind.PLAN, "FULL", null, 2000, 9L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.CONTRACT_ALREADY_ACTIVE);
    }

    // ============================================================
    // AC-33: 入金確定で初めて ACTIVE＋発行
    // ============================================================

    @Test
    @DisplayName("AC-33: activatePaidContract は PENDING→ACTIVE・PSP 参照/期末焼付・entitlements 発行・evict")
    void ac33_activatePaidContract_issuesEntitlements() {
        UUID id = UUID.randomUUID();
        BillingContractEntity pending = contract(id, ContractStatus.PENDING, 2000, null);
        given(billingContractRepository.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(pending));
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> inv.getArgument(0));
        given(planFeatureRepository.findByPlanKey("FULL")).willReturn(List.of(pf("FULL", "ads.hide")));
        given(entitlementRepository.saveAll(anyList())).willAnswer(inv -> inv.getArgument(0));

        BillingContractService.ContractResult result =
                service.activatePaidContract(id, "cus_1", "sub_1", PERIOD_END);

        assertThat(result.status()).isEqualTo(ContractStatus.ACTIVE);
        assertThat(pending.getStatus()).isEqualTo(ContractStatus.ACTIVE);
        assertThat(pending.getPspCustomerRef()).isEqualTo("cus_1");
        assertThat(pending.getPspSubscriptionRef()).isEqualTo("sub_1");
        assertThat(pending.getCurrentPeriodEnd()).isEqualTo(PERIOD_END);

        // ★入金確定で初めて entitlements 発行＋evict。
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EntitlementEntity>> entCaptor = ArgumentCaptor.forClass(List.class);
        verify(entitlementRepository).saveAll(entCaptor.capture());
        assertThat(entCaptor.getValue()).extracting(EntitlementEntity::getFeatureKey).containsExactly("ads.hide");
        verify(cacheEvictor).evictScopeFeatures(eq(EntitlementScopeKind.USER), eq(9L), any());
    }

    @Test
    @DisplayName("AC-34: activatePaidContract は冪等（既に ACTIVE なら二重発行ゼロ・no-op）")
    void ac34_activatePaidContract_idempotentOnActive() {
        UUID id = UUID.randomUUID();
        BillingContractEntity active = contract(id, ContractStatus.ACTIVE, 2000, "sub_1");
        given(billingContractRepository.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(active));
        given(planFeatureRepository.findByPlanKey("FULL")).willReturn(List.of(pf("FULL", "ads.hide")));

        BillingContractService.ContractResult result =
                service.activatePaidContract(id, "cus_1", "sub_1", PERIOD_END);

        assertThat(result.status()).isEqualTo(ContractStatus.ACTIVE);
        // 二重発行ゼロ: saveAll も save も呼ばれない。
        verify(entitlementRepository, never()).saveAll(anyList());
        verify(billingContractRepository, never()).save(any());
    }

    @Test
    @DisplayName("AC-33/AC-47: 未達なら未発行のまま・expired 放棄で pointer スロット解放（再挑戦可能）")
    void ac33_notDelivered_noEntitlements() {
        // activatePaidContract を呼ばない限り entitlements は発行されない（AC-32 の検証と対）。
        // ここでは abandonPendingContract（期限切れ放棄）でも発行されないことを確認する。
        UUID id = UUID.randomUUID();
        BillingContractEntity pending = contract(id, ContractStatus.PENDING, 2000, null);
        given(billingContractRepository.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(pending));
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> inv.getArgument(0));

        service.abandonPendingContract(id);

        assertThat(pending.getStatus()).isEqualTo(ContractStatus.CANCELLED);
        // pointer 解放（再挑戦可能に）＋entitlements 発行なし。
        verify(activeContractPointerRepository).hardDeleteBySlot(
                EntitlementScopeKind.USER, 9L, ContractKind.PLAN, "");
        verify(entitlementRepository, never()).saveAll(anyList());
    }

    @Test
    @DisplayName("AC-34/AC-47 冪等: abandonPendingContract は PENDING 以外 no-op（expired 再送安全）")
    void ac34_abandon_idempotent() {
        UUID id = UUID.randomUUID();
        given(billingContractRepository.findByIdAndDeletedAtIsNull(id))
                .willReturn(Optional.of(contract(id, ContractStatus.ACTIVE, 2000, "sub_1")));

        service.abandonPendingContract(id);

        verify(billingContractRepository, never()).save(any());
        verify(activeContractPointerRepository, never()).hardDeleteBySlot(any(), any(), any(), any());
    }

    // ============================================================
    // AC-35: 有償解約=期末解約
    // ============================================================

    @Test
    @DisplayName("AC-35: 有償解約は cancel_at_period_end・ACTIVE 維持・valid_until=期末・revoke しない・pointer 残置")
    void ac35_paidCancel_atPeriodEnd() {
        UUID id = UUID.randomUUID();
        BillingContractEntity paid = contract(id, ContractStatus.ACTIVE, 2000, "sub_1");
        given(billingContractRepository.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(paid));
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> inv.getArgument(0));
        Instant periodEndInstant = PERIOD_END.toInstant(ZoneOffset.UTC);
        given(billingPaymentGateway.cancelAtPeriodEnd("sub_1")).willReturn(periodEndInstant);
        // PR6a（AC-15 陽性対照）: 旧経路の有償期末解約も operation Saga に載る。期待は緩めず、
        // 新しい協調相手の振る舞い（予約 → 反映処理をそのまま実行）だけをモックで与える。
        UUID operationId = UUID.randomUUID();
        var preflight = new SimpleTransactionStatus();
        var cancellation = new SimpleTransactionStatus();
        given(transactionManager.getTransaction(any())).willReturn(preflight, cancellation);
        var snapshot = mock(BillingContractOperationSagaService.PreparedCustomerLink.class);
        var customerLink = mock(BillingContractOperationSagaService.PreparedCustomerLink.class);
        given(billingContractOperationSagaService.captureCustomerLink(paid.getId(), paid.getScopeKind(), paid.getScopeId(),
                paid.getOrganizationId(), paid.getPspCustomerRef())).willReturn(snapshot);
        given(billingContractOperationSagaService.prepareCustomerLink(snapshot)).willReturn(customerLink);
        given(billingContractOperationSagaService.reserve(any(), eq(customerLink)))
                .willReturn(new BillingContractOperationSagaService.OperationReservation(
                        operationId, id, BillingOperationKind.CANCEL,
                        BillingOperationStatus.CREATED, BillingOperationStep.RECEIVED, 0L));
        // 再検分 P1 以降、本経路は「収束時に返す読み取り」を伴う3引数版を呼ぶ。スタブは
        // 呼び出し形に追随させるだけで、振る舞いは従来と同一——自分が先着した場合を模し、
        // 第2引数の反映処理をそのまま実行してその結果を返す（期待は一切緩めていない）。
        given(billingContractOperationSagaService.applyAndFinalize(any(), any(), any()))
                .willAnswer(inv -> ((java.util.function.Supplier<?>) inv.getArgument(1)).get());

        EntitlementEntity e1 = ent("ads.hide");
        given(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(
                EntitlementSourceKind.PLAN, id)).willReturn(List.of(e1));
        given(entitlementRepository.saveAll(anyList())).willAnswer(inv -> inv.getArgument(0));

        BillingContractService.ContractResult result =
                service.cancelContract(EntitlementScopeKind.USER, 9L, id, 9L);

        var order = inOrder(transactionManager, billingOperationAuthorizer, billingContractOperationSagaService);
        order.verify(billingOperationAuthorizer).requireCanManage(9L, EntitlementScopeKind.USER, 9L);
        order.verify(billingContractOperationSagaService).captureCustomerLink(paid.getId(), paid.getScopeKind(), paid.getScopeId(),
                paid.getOrganizationId(), paid.getPspCustomerRef());
        order.verify(transactionManager).commit(preflight);
        order.verify(billingContractOperationSagaService).prepareCustomerLink(snapshot);
        order.verify(billingOperationAuthorizer).requireCanManage(9L, EntitlementScopeKind.USER, 9L);
        order.verify(billingContractOperationSagaService).reserve(any(), eq(customerLink));
        order.verify(transactionManager).commit(cancellation);

        // 契約は ACTIVE のまま（EXPIRED 化は subscription.deleted webhook）・cancelled_at セット・期末を応答。
        assertThat(result.status()).isEqualTo(ContractStatus.ACTIVE);
        assertThat(result.currentPeriodEnd()).isEqualTo(PERIOD_END);
        assertThat(paid.getStatus()).isEqualTo(ContractStatus.ACTIVE);
        assertThat(paid.getCancelledAt()).isEqualTo(NOW);

        // ★由来 entitlements は revoke せず valid_until=期末（webhook 未達でも期末に自動失効する保険）。
        assertThat(e1.getRevokedAt()).isNull();
        assertThat(e1.getValidUntil()).isEqualTo(PERIOD_END);

        // ★半開区間: 期末ちょうどは false・期末 1 秒前は true（AC-35）。
        assertThat(e1.isActiveAt(PERIOD_END)).isFalse();
        assertThat(e1.isActiveAt(PERIOD_END.minusSeconds(1))).isTrue();

        // pointer は残置（EXPIRED 確定まで再契約させない）。
        verify(activeContractPointerRepository, never()).hardDeleteBySlot(any(), any(), any(), any());
        verify(billingPaymentGateway).cancelAtPeriodEnd("sub_1");
    }

    @Test
    @DisplayName("AC-35: customer.subscription.deleted（expireSubscriptionContract）で EXPIRED＋pointer DELETE＋残 revoke")
    void ac35_subscriptionDeleted_expires() {
        UUID id = UUID.randomUUID();
        BillingContractEntity paid = contract(id, ContractStatus.ACTIVE, 2000, "sub_1");
        given(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull("sub_1"))
                .willReturn(Optional.of(paid));
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> inv.getArgument(0));

        EntitlementEntity e1 = ent("ads.hide");
        given(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(
                EntitlementSourceKind.PLAN, id)).willReturn(List.of(e1));
        given(entitlementRepository.saveAll(anyList())).willAnswer(inv -> inv.getArgument(0));

        service.expireSubscriptionContract("sub_1", PERIOD_END);

        assertThat(paid.getStatus()).isEqualTo(ContractStatus.EXPIRED);
        assertThat(e1.getRevokedAt()).isEqualTo(NOW);
        // ★柱③-B AC-14: 削除は contract_id 一致条件つき（切替後に届いた旧 webhook が
        //   新契約の pointer を巻き添えで消さないことの、呼び出し側での担保）。
        verify(activeContractPointerRepository).hardDeleteBySlotAndContractId(
                EntitlementScopeKind.USER, 9L, ContractKind.PLAN, "", id);
        verify(activeContractPointerRepository, never()).hardDeleteBySlot(any(), any(), any(), any());
        verify(cacheEvictor).evictScopeFeatures(eq(EntitlementScopeKind.USER), eq(9L), any());
    }

    @Test
    @DisplayName("AC-35 冪等: 既に EXPIRED の契約への subscription.deleted 再送は no-op")
    void ac35_subscriptionDeleted_idempotent() {
        UUID id = UUID.randomUUID();
        given(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull("sub_1"))
                .willReturn(Optional.of(contract(id, ContractStatus.EXPIRED, 2000, "sub_1")));

        service.expireSubscriptionContract("sub_1", PERIOD_END);

        verify(billingContractRepository, never()).save(any());
        verify(activeContractPointerRepository, never()).hardDeleteBySlot(any(), any(), any(), any());
        verify(activeContractPointerRepository, never())
                .hardDeleteBySlotAndContractId(any(), any(), any(), any(), any());
        verify(entitlementRepository, never()).saveAll(anyList());
    }

    @Test
    @DisplayName("柱③-B（Codex検分1巡目P1-2）: PENDING_HANDOVER 契約への subscription.deleted は EXPIRED 化しない")
    void handoverPendingHandover_subscriptionDeleted_doesNotExpire() {
        UUID id = UUID.randomUUID();
        BillingContractEntity handoverContract = contract(id, ContractStatus.PENDING_HANDOVER, 2000, "sub_new_trial");
        given(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull("sub_new_trial"))
                .willReturn(Optional.of(handoverContract));

        service.expireSubscriptionContract("sub_new_trial", PERIOD_END);

        // 設計書§3.1: PENDING_HANDOVER の出口は切替TX成功時のACTIVE／引継失敗時のCANCELLEDのみであり、
        // customer.subscription.deleted による無条件EXPIRED化の対象外（引継の新規trialサブスク取消/失敗が
        // この経路に紛れ込んでも、引継中の契約を誤ってEXPIREDにしない）。
        assertThat(handoverContract.getStatus()).isEqualTo(ContractStatus.PENDING_HANDOVER);
        verify(billingContractRepository, never()).save(any());
        verify(activeContractPointerRepository, never()).hardDeleteBySlot(any(), any(), any(), any());
        verify(activeContractPointerRepository, never())
                .hardDeleteBySlotAndContractId(any(), any(), any(), any(), any());
        verify(entitlementRepository, never()).saveAll(anyList());
    }

    // ============================================================
    // AC-36 / AC-40: 無償解約=即時失効（既存フロー不変・遡及なし）
    // ============================================================

    @Test
    @DisplayName("AC-36/AC-40: 無償契約（snapshot NULL）の解約は即時失効・gateway を呼ばない（遡及なし）")
    void ac36_freeCancel_immediate() {
        UUID id = UUID.randomUUID();
        BillingContractEntity free = contract(id, ContractStatus.ACTIVE, null, null);
        given(billingContractRepository.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(free));
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> inv.getArgument(0));

        EntitlementEntity e1 = ent("ads.hide");
        given(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(
                EntitlementSourceKind.PLAN, id)).willReturn(List.of(e1));
        given(entitlementRepository.saveAll(anyList())).willAnswer(inv -> inv.getArgument(0));

        BillingContractService.ContractResult result =
                service.cancelContract(EntitlementScopeKind.USER, 9L, id, 9L);

        // 即時失効: CANCELLED＋revoke＋pointer DELETE。D-4: マスタに価格が後から入っても snapshot NULL なら無償のまま。
        assertThat(result.status()).isEqualTo(ContractStatus.CANCELLED);
        assertThat(free.getStatus()).isEqualTo(ContractStatus.CANCELLED);
        assertThat(e1.getRevokedAt()).isEqualTo(NOW);
        verify(activeContractPointerRepository).hardDeleteBySlot(
                EntitlementScopeKind.USER, 9L, ContractKind.PLAN, "");
        verify(billingPaymentGateway, never()).cancelAtPeriodEnd(any());
    }

    // ============================================================
    // AC-37: invoice.payment_failed → PAST_DUE / invoice.paid → 回復
    // ============================================================

    @Test
    @DisplayName("AC-37: markContractPastDue は ACTIVE→PAST_DUE・entitlements は一切触らない")
    void ac37_paymentFailed_pastDue_keepsEntitlements() {
        UUID id = UUID.randomUUID();
        BillingContractEntity paid = contract(id, ContractStatus.ACTIVE, 2000, "sub_1");
        givenLockedInvoiceContract(paid);
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> inv.getArgument(0));

        service.markContractPastDue("sub_1");

        assertThat(paid.getStatus()).isEqualTo(ContractStatus.PAST_DUE);
        // ★権利は current_period_end まで維持（revoke も valid_until 変更もしない）。
        verify(entitlementRepository, never()).findBySourceKindAndSourceRefIdAndRevokedAtIsNull(any(), any());
        verify(entitlementRepository, never()).saveAll(anyList());
    }

    @Test
    @DisplayName("AC-37: extendContractPeriod は current_period_end 延長＋PAST_DUE→ACTIVE 回復")
    void ac37_invoicePaid_recovers() {
        UUID id = UUID.randomUUID();
        BillingContractEntity pastDue = contract(id, ContractStatus.PAST_DUE, 2000, "sub_1");
        givenLockedInvoiceContract(pastDue);
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> inv.getArgument(0));

        LocalDateTime nextEnd = PERIOD_END.plusMonths(1);
        service.extendContractPeriod("sub_1", nextEnd);

        assertThat(pastDue.getStatus()).isEqualTo(ContractStatus.ACTIVE);
        assertThat(pastDue.getCurrentPeriodEnd()).isEqualTo(nextEnd);
    }

    @Test
    @DisplayName("AC-37 冪等: PENDING/CANCELLED への markContractPastDue は no-op（ACTIVE のみ遷移）")
    void ac37_pastDue_onlyFromActive() {
        UUID id = UUID.randomUUID();
        givenLockedInvoiceContract(contract(id, ContractStatus.CANCELLED, 2000, "sub_1"));

        service.markContractPastDue("sub_1");

        verify(billingContractRepository, never()).save(any());
    }

    @Test
    void lateInvoiceAfterSubscriptionDeletionCannotRewriteTheOldContractPeriod() {
        UUID id = UUID.randomUUID();
        BillingContractEntity old = contract(id, ContractStatus.ACTIVE, 2000, "sub_1");
        old.setCurrentPeriodEnd(PERIOD_END);
        givenLockedInvoiceContract(old);
        service.expireSubscriptionContract("sub_1", PERIOD_END);
        clearInvocations(billingContractRepository);

        service.extendContractPeriod("sub_1", PERIOD_END.minusMonths(1));

        assertThat(old.getStatus()).isEqualTo(ContractStatus.EXPIRED);
        assertThat(old.getCurrentPeriodEnd()).isEqualTo(PERIOD_END);
        verify(billingContractRepository, never()).save(any());
    }

    @Test
    void paidInvoiceUsesTheContractStateRefreshedAfterLocking() {
        BillingContractEntity previous = contract(UUID.randomUUID(), ContractStatus.ACTIVE, 2000, "sub_1");
        givenLockedInvoiceContract(previous);
        doAnswer(invocation -> {
            previous.setStatus(ContractStatus.EXPIRED);
            previous.setCurrentPeriodEnd(PERIOD_END);
            return null;
        }).when(entityManager).refresh(previous, LockModeType.PESSIMISTIC_WRITE);

        service.extendContractPeriod("sub_1", PERIOD_END.plusMonths(1));

        assertThat(previous.getStatus()).isEqualTo(ContractStatus.EXPIRED);
        assertThat(previous.getCurrentPeriodEnd()).isEqualTo(PERIOD_END);
        verify(billingContractRepository, never()).save(any());
    }

    @Test
    void dedicatedRenewalFailureUsesThePaidPeriodRefreshedAfterLocking() {
        BillingContractEntity contract = contract(UUID.randomUUID(), ContractStatus.ACTIVE, 2000, "sub_1");
        contract.setInitialCardRegistrationId(UUID.randomUUID());
        contract.setCurrentPeriodEnd(PERIOD_END.minusMonths(1));
        givenLockedInvoiceContract(contract);
        doAnswer(invocation -> {
            contract.setCurrentPeriodEnd(PERIOD_END);
            return null;
        }).when(entityManager).refresh(contract, LockModeType.PESSIMISTIC_WRITE);

        service.markDedicatedContractPastDue("sub_1", PERIOD_END.minusDays(1));
        service.markDedicatedContractPastDue("sub_1", PERIOD_END);

        assertThat(contract.getStatus()).isEqualTo(ContractStatus.ACTIVE);
        verify(billingContractRepository, never()).save(any());

        service.markDedicatedContractPastDue("sub_1", PERIOD_END.plusMonths(1));

        assertThat(contract.getStatus()).isEqualTo(ContractStatus.PAST_DUE);
        assertThat(contract.getCurrentPeriodEnd()).isEqualTo(PERIOD_END);
        verify(billingContractRepository).save(contract);
    }

    @Test
    void stalePaidInvoiceDoesNotRecoverPastDueButCurrentPeriodPaymentDoes() {
        UUID id = UUID.randomUUID();
        BillingContractEntity pastDue = contract(id, ContractStatus.PAST_DUE, 2000, "sub_1");
        pastDue.setCurrentPeriodEnd(PERIOD_END);
        givenLockedInvoiceContract(pastDue);

        service.extendContractPeriod("sub_1", PERIOD_END.minusDays(1));
        assertThat(pastDue.getStatus()).isEqualTo(ContractStatus.PAST_DUE);
        assertThat(pastDue.getCurrentPeriodEnd()).isEqualTo(PERIOD_END);

        service.extendContractPeriod("sub_1", PERIOD_END);
        assertThat(pastDue.getStatus()).isEqualTo(ContractStatus.ACTIVE);
        assertThat(pastDue.getCurrentPeriodEnd()).isEqualTo(PERIOD_END);
        verify(entityManager, times(2)).refresh(pastDue, LockModeType.PESSIMISTIC_WRITE);
        verify(billingContractRepository).save(pastDue);
    }

    @Test
    void unknownOrTerminalPaidInvoiceCannotChangeTheHandoverPeriod() {
        UUID id = UUID.randomUUID();
        BillingContractEntity contract = contract(id, ContractStatus.PAST_DUE, 2000, "sub_1");
        contract.setCurrentPeriodEnd(PERIOD_END);
        givenLockedInvoiceContract(contract);

        service.extendContractPeriod("sub_1", null);
        assertThat(contract.getStatus()).isEqualTo(ContractStatus.PAST_DUE);
        for (var status : List.of(ContractStatus.CANCELLED, ContractStatus.EXPIRED, ContractStatus.PENDING_HANDOVER)) {
            contract.setStatus(status);
            service.extendContractPeriod("sub_1", PERIOD_END.plusMonths(1));
            assertThat(contract.getStatus()).isEqualTo(status);
            assertThat(contract.getCurrentPeriodEnd()).isEqualTo(PERIOD_END);
        }
        verify(billingContractRepository, never()).save(any());
    }

    private void givenLockedInvoiceContract(BillingContractEntity contract) {
        given(billingContractRepository.findByPspSubscriptionRefAndDeletedAtIsNull("sub_1"))
                .willReturn(Optional.of(contract));
        given(billingContractRepository.findByIdForUpdate(contract.getId())).willReturn(Optional.of(contract));
    }

    // ============================================================
    // AC-44: changePlan の決済ガード（検分差し戻し1番・御裁可済み簡潔案A）
    // ============================================================

    @Test
    @DisplayName("AC-44: 有償 ACTIVE 契約（psp_subscription_ref あり）の changePlan は 409（Stripe サブスク孤児化防止）")
    void ac44_paidContract_changePlan_rejected() {
        UUID id = UUID.randomUUID();
        BillingContractEntity paid = contract(id, ContractStatus.ACTIVE, 2000, "sub_1");
        given(billingContractRepository.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(paid));

        assertThatThrownBy(() -> service.changePlan(EntitlementScopeKind.USER, 9L, id, "BASIC", 9L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.CONTRACT_CHANGE_REQUIRES_PAYMENT);

        // 旧契約は無変更（CANCELLED 化しない＝孤児サブスクを作らない）・revoke も発行も走らない。
        assertThat(paid.getStatus()).isEqualTo(ContractStatus.ACTIVE);
        verify(billingContractRepository, never()).save(any());
        verify(entitlementRepository, never()).saveAll(anyList());
    }

    @Test
    @DisplayName("AC-44: 無償契約→有償プラン（価格設定済み）への changePlan は 409（Checkout を経ない無償すり抜け防止）")
    void ac44_freeToPaidPlan_rejected() {
        UUID id = UUID.randomUUID();
        BillingContractEntity free = contract(id, ContractStatus.ACTIVE, null, null);
        given(billingContractRepository.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(free));
        given(planRepository.findAllById(List.of("PREMIUM"))).willReturn(List.of(plan("PREMIUM")));
        given(billingPriceResolver.resolvePlanPrice(any(PlanEntity.class), eq(EntitlementScopeKind.USER), eq(9L)))
                .willReturn(new BillingPriceResolver.ResolvedPlanPrice(3000, null, null));

        assertThatThrownBy(() -> service.changePlan(EntitlementScopeKind.USER, 9L, id, "PREMIUM", 9L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.CONTRACT_CHANGE_REQUIRES_PAYMENT);

        assertThat(free.getStatus()).isEqualTo(ContractStatus.ACTIVE);
        verify(billingContractRepository, never()).save(any());
    }

    @Test
    @DisplayName("AC-44 回帰: 無償→無償プランの changePlan は従来どおり成功（旧 revoke＋新発行）")
    void ac44_freeToFree_succeeds() {
        UUID oldId = UUID.randomUUID();
        BillingContractEntity free = contract(oldId, ContractStatus.ACTIVE, null, null); // plan FULL
        given(billingContractRepository.findByIdAndDeletedAtIsNull(oldId)).willReturn(Optional.of(free));
        given(billingPriceResolver.resolvePlanPrice(any(PlanEntity.class), eq(EntitlementScopeKind.USER), eq(9L)))
                .willReturn(new BillingPriceResolver.ResolvedPlanPrice(0, null, null));
        given(planRepository.findAllById(List.of("BASIC"))).willReturn(List.of(plan("BASIC")));
        given(planFeatureRepository.findByPlanKey("BASIC")).willReturn(List.of(pf("BASIC", "ads.hide")));
        given(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(
                EntitlementSourceKind.PLAN, oldId)).willReturn(List.of(ent("old.feature")));
        given(billingContractRepository.save(any(BillingContractEntity.class))).willAnswer(inv -> {
            BillingContractEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(UUID.randomUUID());
            }
            return e;
        });
        given(entitlementRepository.saveAll(anyList())).willAnswer(inv -> inv.getArgument(0));
        ActiveContractPointerEntity pointer = ActiveContractPointerEntity.builder()
                .scopeKind(EntitlementScopeKind.USER).scopeId(9L).contractKind(ContractKind.PLAN)
                .addonFeatureKey("").contractId(oldId).build();
        given(activeContractPointerRepository.findByScopeKindAndScopeIdAndContractKindAndAddonFeatureKey(
                EntitlementScopeKind.USER, 9L, ContractKind.PLAN, "")).willReturn(Optional.of(pointer));

        BillingContractService.ContractResult result =
                service.changePlan(EntitlementScopeKind.USER, 9L, oldId, "BASIC", 9L);

        assertThat(result.status()).isEqualTo(ContractStatus.ACTIVE);
        assertThat(result.planKey()).isEqualTo("BASIC");
        assertThat(free.getStatus()).isEqualTo(ContractStatus.CANCELLED);
        assertThat(pointer.getContractId()).isNotEqualTo(oldId);
    }

    // ============================================================
    // AC-45: 退会 purge 連動（サービス層・DB 遷移）
    // ============================================================

    @Test
    @DisplayName("AC-45: cancelAllUserContractsForPurge は USER 契約を全 CANCELLED＋pointer DELETE＋revoke し有償 ref を返す")
    void ac45_purge_cancelsAllAndReturnsPaidRefs() {
        UUID paidId = UUID.randomUUID();
        UUID addonId = UUID.randomUUID();
        BillingContractEntity paid = contract(paidId, ContractStatus.ACTIVE, 2000, "sub_paid");
        // 無償 ADDON 契約（PENDING）: PLAN スロットは uk_acp_slot で 1 本のため 2 本目は ADDON にする（実データ整合）。
        BillingContractEntity freeAddon = BillingContractEntity.builder()
                .scopeKind(EntitlementScopeKind.USER).scopeId(9L)
                .contractKind(ContractKind.ADDON).featureKey("extra.feature")
                .status(ContractStatus.PENDING).contractedAt(NOW).build();
        freeAddon.setId(addonId);
        given(billingContractRepository.findByScopeKindAndScopeIdAndStatusInAndDeletedAtIsNull(
                eq(EntitlementScopeKind.USER), eq(9L), any()))
                .willReturn(List.of(paid, freeAddon));
        EntitlementEntity e1 = ent("ads.hide");
        // PR6a AC-72b: purge の一括経路は契約数 M に比例した SQL を出さないため、
        // 由来 entitlements は「1本の検索＋1本の一括 UPDATE」で処理する。
        // スタブを実装の呼び出し形へ合わせるだけであり、下のアサーション
        // （CANCELLED になること・revokedAt が入ること・スロットが解放されること）は変えていない。
        given(entitlementRepository.findBySourceKindInAndSourceRefIdInAndRevokedAtIsNull(
                anyCollection(), anyCollection())).willReturn(List.of(e1));

        List<String> refs = service.cancelAllUserContractsForPurge(9L);

        // 有償契約の subscription ref のみ返す（Stripe 即時解約はリスナーが tx 外で行う）。
        assertThat(refs).containsExactly("sub_paid");
        assertThat(paid.getStatus()).isEqualTo(ContractStatus.CANCELLED);
        assertThat(freeAddon.getStatus()).isEqualTo(ContractStatus.CANCELLED);
        assertThat(e1.getRevokedAt()).isEqualTo(NOW);
        // PLAN スロット＋ADDON スロットの双方を解放。
        verify(activeContractPointerRepository).hardDeleteBySlot(
                eq(EntitlementScopeKind.USER), eq(9L), eq(ContractKind.PLAN), eq(""));
        verify(activeContractPointerRepository).hardDeleteBySlot(
                eq(EntitlementScopeKind.USER), eq(9L), eq(ContractKind.ADDON), eq("extra.feature"));
        verify(cacheEvictor).evictScopeFeatures(eq(EntitlementScopeKind.USER), eq(9L), any());
    }

    @Test
    @DisplayName("AC-45: 対象契約なし（無契約ユーザーの purge）は no-op・空リスト")
    void ac45_purge_noContracts_noop() {
        given(billingContractRepository.findByScopeKindAndScopeIdAndStatusInAndDeletedAtIsNull(
                eq(EntitlementScopeKind.USER), eq(9L), any()))
                .willReturn(List.of());

        List<String> refs = service.cancelAllUserContractsForPurge(9L);

        assertThat(refs).isEmpty();
        verify(billingContractRepository, never()).save(any());
        verify(cacheEvictor, never()).evictScopeFeatures(any(), any(), any());
    }

    // ============================================================
    // 残債1: GDPR purge retry の Stripe リトライ穴埋め
    // ============================================================

    @Test
    @DisplayName("残債1: findPurgedPaidSubscriptionRefsPendingStripeCancel は CANCELLED＋psp_subscription_ref 非NULLの USER 契約の subscriptionRef を返す")
    void 残債1_findPurgedPaidSubscriptionRefsPendingStripeCancel_returnsRefs() {
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        BillingContractEntity purged1 = contract(id1, ContractStatus.CANCELLED, 2000, "sub_pending_1");
        BillingContractEntity purged2 = contract(id2, ContractStatus.CANCELLED, 2000, "sub_pending_2");
        given(billingContractRepository
                .findByScopeKindAndScopeIdAndStatusAndPspSubscriptionRefIsNotNullAndDeletedAtIsNull(
                        EntitlementScopeKind.USER, 9L, ContractStatus.CANCELLED))
                .willReturn(List.of(purged1, purged2));

        List<String> refs = service.findPurgedPaidSubscriptionRefsPendingStripeCancel(9L);

        assertThat(refs).containsExactlyInAnyOrder("sub_pending_1", "sub_pending_2");
    }

    @Test
    @DisplayName("残債1: 対象なしなら空リストを返す")
    void 残債1_findPurgedPaidSubscriptionRefsPendingStripeCancel_empty() {
        given(billingContractRepository
                .findByScopeKindAndScopeIdAndStatusAndPspSubscriptionRefIsNotNullAndDeletedAtIsNull(
                        EntitlementScopeKind.USER, 9L, ContractStatus.CANCELLED))
                .willReturn(List.of());

        List<String> refs = service.findPurgedPaidSubscriptionRefsPendingStripeCancel(9L);

        assertThat(refs).isEmpty();
    }

    // ============================================================
    // AC-46: 有償契約の二重解約ガード（検分差し戻し3番）
    // ============================================================

    @Test
    @DisplayName("AC-46: 期末解約予約済み（ACTIVE のまま cancelled_at セット済み）契約の再解約は 409")
    void ac46_alreadyScheduledCancel_rejected() {
        UUID id = UUID.randomUUID();
        BillingContractEntity scheduled = contract(id, ContractStatus.ACTIVE, 2000, "sub_1");
        scheduled.setCancelledAt(NOW.minusDays(1)); // 期末解約予約済み。
        given(billingContractRepository.findByIdAndDeletedAtIsNull(id)).willReturn(Optional.of(scheduled));

        assertThatThrownBy(() -> service.cancelContract(EntitlementScopeKind.USER, 9L, id, 9L))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(EntitlementErrorCode.CONTRACT_NOT_CANCELLABLE);

        // Stripe cancel_at_period_end の再送・valid_until の再上書きは走らない。
        verify(billingPaymentGateway, never()).cancelAtPeriodEnd(any());
        verify(entitlementRepository, never()).saveAll(anyList());
    }
}
