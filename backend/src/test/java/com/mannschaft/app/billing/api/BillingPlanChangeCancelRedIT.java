package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingContractChangeStatus;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractOperationRecoveryService;
import com.mannschaft.app.billing.BillingContractOperationSagaService;
import com.mannschaft.app.billing.BillingOperationKind;
import com.mannschaft.app.billing.BillingOperationStatus;
import com.mannschaft.app.billing.BillingPlanChangeCancellationStatus;
import com.mannschaft.app.billing.BillingPaymentGateway;
import com.mannschaft.app.billing.invoice.StripeWebhookPayloadFixture;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.ContractKind;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.EntitlementEntity;
import com.mannschaft.app.billing.EntitlementSourceKind;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.PlanChangeInvoiceSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.time.LocalDateTime;
import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** CMP-260916-0336: 未確定アップグレード取消の実認可・永続化試練。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingPlanChangeCancelRedIT extends AbstractBillingPlanChangeApiIT {
    private static final String CANCEL_PATH = "/api/v1/me/billing/contracts/%s/changes/%s/cancel";
    @Autowired private BillingAccessGuard accessGuard;
    @Autowired private BillingContractOperationRecoveryService recoveryService;
    @Value("${mannschaft.stripe.webhook-secret}") private String webhookSecret;
    private Long teamId;
    private Long managerId;

    @BeforeEach
    void setUp() {
        userId = insertUser("change-cancel-creator");
        managerId = insertUser("change-cancel-manager");
        teamId = transactionTemplate.execute(tx -> {
            TeamEntity team = TeamEntity.builder().name("取消試練")
                    .slug("cancel-" + UUID.randomUUID().toString().substring(0, 12))
                    .visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(true).build();
            entityManager.persist(team);
            entityManager.flush();
            Long id = team.getId();
            for (Long actor : new Long[] {userId, managerId}) {
                MembershipTestHelper.insertMembership(entityManager, actor, ScopeType.TEAM, id, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(entityManager, actor, "ADMIN", id, null);
            }
            return id;
        });
        subscriptionRef = "sub_cancel_" + userId;
        customerId = insertCustomer(EntitlementScopeKind.TEAM, teamId);
        fromBandId = insertBand(FROM_PLAN_KEY, FROM_AMOUNT, BillingPriceVersionStatus.ACTIVE,
                FROM_STRIPE_PRICE_REF, 1, null, EntitlementScopeKind.TEAM);
        toBandId = insertBand(TO_PLAN_KEY, TO_AMOUNT, BillingPriceVersionStatus.ACTIVE,
                TO_STRIPE_PRICE_REF, 1, null, EntitlementScopeKind.TEAM);
        contractId = transactionTemplate.execute(tx -> {
            BillingContractEntity contract = BillingContractEntity.builder()
                    .scopeKind(EntitlementScopeKind.TEAM).scopeId(teamId)
                    .contractKind(ContractKind.PLAN).planKey(FROM_PLAN_KEY).status(ContractStatus.ACTIVE)
                    .priceJpySnapshot((int) FROM_AMOUNT).memberCountSnapshot(2)
                    .priceBandVersionId(fromBandId).billingCustomerId(customerId)
                    .pspCustomerRef("cus_pr6b1_" + teamId).pspSubscriptionRef(subscriptionRef)
                    .currentPeriodEnd(LocalDateTime.now(clock).plusDays(20).withNano(0))
                    .contractedAt(LocalDateTime.now(clock).minusMonths(1))
                    .createdBy(userId).payerUserId(userId).version(0L).build();
            entityManager.persist(contract);
            entityManager.flush();
            EntitlementEntity entitlement = EntitlementEntity.builder()
                    .scopeKind(EntitlementScopeKind.TEAM).scopeId(teamId).featureKey(FEATURE_KEY)
                    .sourceKind(EntitlementSourceKind.PLAN).sourceRefId(contract.getId())
                    .validFrom(LocalDateTime.now(clock).minusMonths(1)).build();
            entityManager.persist(entitlement);
            return contract.getId();
        });
        stubStripeQuote(STRIPE_QUOTED_AMOUNT);
        assertThat(accessGuard.canManageByActorId(userId, EntitlementScopeKind.TEAM, teamId)).isTrue();
        assertThat(accessGuard.canManageByActorId(managerId, EntitlementScopeKind.TEAM, teamId)).isTrue();
    }

    @AfterEach
    void tearDown() {
        if (teamId != null) {
            transactionTemplate.executeWithoutResult(tx -> {
                entityManager.createNativeQuery("DELETE FROM billing_invoice_lines WHERE invoice_id IN "
                        + "(SELECT id FROM billing_invoices WHERE contract_id = :contractId)")
                        .setParameter("contractId", contractId).executeUpdate();
                entityManager.createNativeQuery("DELETE FROM billing_invoices WHERE contract_id = :contractId")
                        .setParameter("contractId", contractId).executeUpdate();
                for (String table : new String[] {"entitlements", "billing_change_previews",
                        "billing_contract_changes", "active_billing_contract_operation_pointers",
                        "billing_contract_operations"}) {
                    String predicate = table.equals("entitlements")
                            ? "scope_kind = 'TEAM' AND scope_id = :id"
                            : "contract_id IN (SELECT id FROM billing_contracts WHERE scope_kind = 'TEAM' AND scope_id = :id)";
                    entityManager.createNativeQuery("DELETE FROM " + table + " WHERE " + predicate)
                            .setParameter("id", teamId).executeUpdate();
                }
                entityManager.createNativeQuery("DELETE FROM billing_contracts WHERE scope_kind = 'TEAM' AND scope_id = :id")
                        .setParameter("id", teamId).executeUpdate();
                entityManager.createNativeQuery("DELETE FROM billing_customers WHERE scope_kind = 'TEAM' AND scope_id = :id")
                        .setParameter("id", teamId).executeUpdate();
            });
            transactionTemplate.executeWithoutResult(tx -> {
                entityManager.createNativeQuery("DELETE FROM user_roles WHERE team_id = :id")
                        .setParameter("id", teamId).executeUpdate();
                entityManager.createNativeQuery("DELETE FROM memberships WHERE scope_type = 'TEAM' AND scope_id = :id")
                        .setParameter("id", teamId).executeUpdate();
                entityManager.createNativeQuery("DELETE FROM teams WHERE id = :id")
                        .setParameter("id", teamId).executeUpdate();
            });
        }
        cleanupFixturePrices();
    }

    @Test
    @DisplayName("開始者以外の現行請求管理者も取消でき、旧プランと権利が残る")
    void anotherCurrentManagerCanCancel() throws Exception {
        UUID changeId = startChange("open", true);

        cancel(managerId, changeId, contractVersion(), newKey()).andExpect(status().is2xxSuccessful());

        assertThat(reloadContract().getPlanKey()).isEqualTo(FROM_PLAN_KEY);
        assertThat(activeEntitlementCount()).isEqualTo(1L);
        assertThat(pointerCount()).as("取消決着後は新しい操作が可能").isZero();
    }

    @Test
    @DisplayName("取消を再送する時も現在の権限を検査する")
    void replayAfterPermissionRevokedIsForbidden() throws Exception {
        UUID changeId = startChange("open", true);
        String key = newKey();
        long version = contractVersion();
        cancel(managerId, changeId, version, key).andExpect(status().is2xxSuccessful());
        transactionTemplate.executeWithoutResult(tx -> entityManager
                .createNativeQuery("DELETE FROM user_roles WHERE user_id = :id")
                .setParameter("id", managerId).executeUpdate());

        assertThat(accessGuard.isScopeMember(managerId, EntitlementScopeKind.TEAM, teamId)).isTrue();
        assertThat(accessGuard.canManageByActorId(managerId, EntitlementScopeKind.TEAM, teamId)).isFalse();
        cancel(managerId, changeId, version, key).andExpect(status().isForbidden());
        assertThat(reloadContract().getPlanKey()).isEqualTo(FROM_PLAN_KEY);
        assertThat(activeEntitlementCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("同期支払い済みで webhook 未着なら取消せずポインタと旧権利を維持する")
    void paidBeforeWebhookKeepsPointerAndEntitlement() throws Exception {
        UUID changeId = startChange("paid", false);
        assertThat(requireSingleChange().getStatus()).isEqualTo(BillingContractChangeStatus.PENDING_PAYMENT);
        assertThat(pointerCount()).isEqualTo(1L);

        cancel(userId, changeId, contractVersion(), newKey()).andExpect(status().isConflict());

        assertThat(requireSingleChange().getStatus()).isEqualTo(BillingContractChangeStatus.PENDING_PAYMENT);
        assertThat(pointerCount()).isEqualTo(1L);
        assertThat(reloadContract().getPlanKey()).isEqualTo(FROM_PLAN_KEY);
        assertThat(activeEntitlementCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("他スコープの利用者は取消できず状態を変えない")
    void foreignScopeCannotCancel() throws Exception {
        UUID changeId = startChange("open", true);
        Long stranger = insertUser("change-cancel-foreign");
        assertThat(accessGuard.isScopeMember(stranger, EntitlementScopeKind.TEAM, teamId)).isFalse();
        assertThat(accessGuard.canManageByActorId(stranger, EntitlementScopeKind.TEAM, teamId)).isFalse();
        cancel(stranger, changeId, contractVersion(), newKey()).andExpect(status().isNotFound());
        assertThat(requireSingleChange().getStatus()).isEqualTo(BillingContractChangeStatus.REQUIRES_ACTION);
        assertThat(pointerCount()).isEqualTo(1L);
        assertThat(activeEntitlementCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("同じ変更を二人が同時に取り消しても、一つの取消operationと同じStripeキーへ収束する")
    void twoManagersConvergeOnOneCancellation() throws Exception {
        UUID changeId = startChange("open", true);
        long version = contractVersion();
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> {
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                return cancel(userId, changeId, version, newKey()).andExpect(status().isAccepted()).andReturn();
            });
            var second = executor.submit(() -> {
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                return cancel(managerId, changeId, version, newKey()).andExpect(status().isAccepted()).andReturn();
            });
            start.countDown();
            assertThat(body(first.get(20, TimeUnit.SECONDS)).path("data").path("operationId").asText())
                    .isEqualTo(body(second.get(20, TimeUnit.SECONDS)).path("data").path("operationId").asText());
        }
        assertThat(cancellationOperations()).hasSize(1);
        assertThat(pointerCount()).isZero();
        assertThat(org.mockito.Mockito.mockingDetails(planChangeGateway).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("voidPendingChange"))
                .map(i -> i.getArgument(3, String.class)).distinct().toList()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("void応答喪失とexpiry先着でも、実voidの帰属により取消と自然失効を区別する")
    void expiryBeforeVoidedKeepsReasonAndPointer(boolean userVoid) throws Exception {
        UUID changeId = startChange("open", true);
        org.mockito.BDDMockito.given(planChangeGateway.voidPendingChange(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .willThrow(new IllegalStateException("外部Stripeの応答喪失"));
        cancel(managerId, changeId, contractVersion(), newKey()).andExpect(status().isAccepted());
        var operation = cancellationOperations().getFirst();
        assertThat(operation.getCancellationStatus()).isEqualTo(BillingPlanChangeCancellationStatus.RETRY_REQUIRED);
        UUID originalId = requireSingleChange().getOperationId();
        postWebhook("customer.subscription.pending_update_expired", """
                {"id":"%s","object":"subscription","customer":"cus_pr6b1_%s","status":"active",
                 "metadata":{"billingOperationId":"%s"},"items":{"data":[]}}
                """.formatted(subscriptionRef, teamId, originalId), null);
        assertThat(requireSingleChange().getStatus()).isEqualTo(BillingContractChangeStatus.REQUIRES_ACTION);
        assertThat(pointerCount()).isEqualTo(1L);
        String invoice = invoice("in_cancel_" + userId, "void");
        String requestKey = userVoid ? BillingContractOperationSagaService.stripeIdempotencyKeyOf(operation.getId()) : null;
        String voidPayload = postWebhook("invoice.voided", invoice, requestKey);
        assertThat(cancellationOperations().getFirst().getCancellationStatus()).isEqualTo(userVoid
                ? BillingPlanChangeCancellationStatus.CANCELLED : BillingPlanChangeCancellationStatus.EXPIRED);
        assertThat(pointerCount()).isZero();
        assertThat(reloadContract().getPlanKey()).isEqualTo(FROM_PLAN_KEY);
        assertThat(activeEntitlementCount()).isEqualTo(1L);
        String settlementReason = userVoid ? "USER_PLAN_CHANGE_VOID" : "PROVIDER_INVOICE_VOIDED";
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(settlementAuditCount(operation.getId(), settlementReason)).isEqualTo(1L));
        // Stripeの再配送は、同じevent IDと同じ本文を再利用する。
        sendWebhook(voidPayload).andExpect(status().isOk());
        assertThat(cancellationOperations().getFirst().getErrorCode())
                .isEqualTo(settlementReason);
        assertThat(pointerCount()).isZero();
        await().during(Duration.ofMillis(250)).atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(settlementAuditCount(operation.getId(), settlementReason)).isEqualTo(1L));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("取消予約後に Stripe が回収不能と確定した場合は、回収経路とWebhook経路の両方で旧権限を維持する")
    void uncollectibleInvoiceSettlesCancellationWithoutClaimingUserVoid(boolean webhookFirst) throws Exception {
        UUID changeId = startChange("open", true);
        org.mockito.BDDMockito.given(planChangeGateway.voidPendingChange(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .willThrow(new IllegalStateException("外部Stripeの応答喪失"));
        cancel(managerId, changeId, contractVersion(), newKey()).andExpect(status().isAccepted());
        var cancellation = cancellationOperations().getFirst();
        UUID originalId = requireSingleChange().getOperationId();
        String invoiceRef = "in_cancel_" + userId;
        String customerRef = "cus_pr6b1_" + teamId;
        var stillPending = new PlanChangeInvoiceSnapshot(invoiceRef, subscriptionRef, customerRef, customerRef,
                invoiceRef, "uncollectible", false, "subscription_update", List.of(TO_STRIPE_PRICE_REF),
                true, "requires_payment_method");
        var definitivelyUncollectible = new PlanChangeInvoiceSnapshot(invoiceRef, subscriptionRef, customerRef,
                customerRef, invoiceRef, "uncollectible", false, "subscription_update", List.of(TO_STRIPE_PRICE_REF),
                false, "requires_payment_method");
        org.mockito.BDDMockito.given(planChangeGateway.inspectCancellation(subscriptionRef, invoiceRef))
                .willReturn(stillPending, definitivelyUncollectible);

        assertThat(recoveryService.recoverOperation(cancellation.getId())).isFalse();
        assertThat(requireSingleChange().getStatus()).isEqualTo(BillingContractChangeStatus.REQUIRES_ACTION);
        assertThat(cancellationOperations().getFirst().getCancellationStatus())
                .isEqualTo(BillingPlanChangeCancellationStatus.RETRY_REQUIRED);
        assertThat(pointerCount()).isEqualTo(1L);

        if (webhookFirst) {
            postWebhook("invoice.payment_failed", invoice(invoiceRef, "uncollectible"), null);
        } else {
            assertThat(recoveryService.recoverOperation(cancellation.getId())).isTrue();
            postWebhook("invoice.payment_failed", invoice(invoiceRef, "uncollectible"), null);
        }

        assertThat(requireSingleChange().getStatus()).isEqualTo(BillingContractChangeStatus.FAILED);
        assertThat(operationRepository.findById(originalId).orElseThrow().getStatus())
                .isEqualTo(BillingOperationStatus.FAILED);
        assertThat(cancellationOperations().getFirst().getCancellationStatus())
                .isEqualTo(BillingPlanChangeCancellationStatus.EXPIRED);
        assertThat(cancellationOperations().getFirst().getErrorCode()).isEqualTo("PROVIDER_INVOICE_UNCOLLECTIBLE");
        assertThat(pointerCount()).isZero();
        assertThat(reloadContract().getPlanKey()).isEqualTo(FROM_PLAN_KEY);
        assertThat(activeEntitlementCount()).isEqualTo(1L);
        assertThat(recoveryService.recoverOperation(cancellation.getId())).isFalse();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(settlementAuditCount(cancellation.getId(), "PROVIDER_INVOICE_UNCOLLECTIBLE")).isEqualTo(1L));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("旧recoveryがStripe観測後に戻っても、取消予約後の元ポインタを解放しない")
    void staleRecoveryCannotReleaseCancellationLease(boolean outerTransaction) throws Exception {
        UUID changeId = startChange("open", true);
        UUID originalId = requireSingleChange().getOperationId();
        transactionTemplate.executeWithoutResult(tx -> entityManager.createNativeQuery(
                "UPDATE billing_contract_changes SET pending_update_expires_at = :expired WHERE id = :id")
                .setParameter("expired", Instant.now(clock).minusSeconds(60)).setParameter("id", changeId).executeUpdate());
        CountDownLatch inspected = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        org.mockito.BDDMockito.given(billingPaymentGateway.findOperationIdOnSubscription(subscriptionRef))
                .willReturn(Optional.of(originalId));
        org.mockito.BDDMockito.given(billingPaymentGateway.retrieveSubscription(subscriptionRef)).willAnswer(invocation -> {
            inspected.countDown();
            assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            return new BillingPaymentGateway.SubscriptionSnapshot(subscriptionRef, "active", false,
                    Instant.now(clock).minusSeconds(60), Instant.now(clock).plusSeconds(600), null,
                    List.of(new BillingPaymentGateway.SubscriptionItemSnapshot("si_old", FROM_STRIPE_PRICE_REF, 2L)), null);
        });
        org.mockito.BDDMockito.given(planChangeGateway.voidPendingChange(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .willThrow(new IllegalStateException("外部Stripeの応答喪失"));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var recovery = executor.submit(() -> outerTransaction
                    ? transactionTemplate.execute(tx -> recoveryService.recoverOperation(originalId))
                    : recoveryService.recoverOperation(originalId));
            try {
                assertThat(inspected.await(10, TimeUnit.SECONDS)).isTrue();
                cancel(managerId, changeId, contractVersion(), newKey()).andExpect(status().isAccepted());
            } finally {
                release.countDown();
            }
            assertThat(recovery.get(20, TimeUnit.SECONDS)).isFalse();
        }
        assertThat(operationRepository.findById(originalId).orElseThrow().getStatus())
                .isEqualTo(BillingOperationStatus.CALLING_STRIPE);
        assertThat(cancellationOperations().getFirst().getStatus()).isEqualTo(BillingOperationStatus.CALLING_STRIPE);
        assertThat(pointerCount()).isEqualTo(1L);
        assertThat(activeEntitlementCount()).isEqualTo(1L);
    }

    private List<com.mannschaft.app.billing.BillingContractOperationEntity> cancellationOperations() {
        return operationRepository.findByContractIdInAndKindAndDeletedAtIsNullOrderByCreatedAtDesc(
                List.of(contractId), BillingOperationKind.PLAN_CHANGE_VOID);
    }

    @Test
    @DisplayName("同じsubscriptionの別invoiceのpaid/voidedは、取消対象とポインタを変えない")
    void unrelatedInvoiceCannotSettleCancellation() throws Exception {
        startChange("open", true);
        UUID changeId = requireSingleChange().getId();
        UUID originalId = requireSingleChange().getOperationId();
        org.mockito.BDDMockito.given(billingPaymentGateway.findOperationIdOnSubscription(subscriptionRef))
                .willReturn(Optional.of(originalId));
        org.mockito.BDDMockito.given(planChangeGateway.voidPendingChange(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .willThrow(new IllegalStateException("外部Stripeの応答喪失"));
        cancel(managerId, changeId, contractVersion(), newKey()).andExpect(status().isAccepted());
        for (String invoiceStatus : List.of("paid", "void")) {
            String invoice = invoice("in_other_" + userId + invoiceStatus, invoiceStatus);
            postWebhook(invoiceStatus.equals("paid") ? "invoice.paid" : "invoice.voided", invoice, null);
            assertThat(cancellationOperations().getFirst().getCancellationStatus())
                    .isEqualTo(BillingPlanChangeCancellationStatus.RETRY_REQUIRED);
            assertThat(requireSingleChange().getStripeInvoiceRef()).isEqualTo("in_cancel_" + userId);
            assertThat(requireSingleChange().getStatus()).isEqualTo(BillingContractChangeStatus.REQUIRES_ACTION);
            assertThat(pointerCount()).isEqualTo(1L);
        }
    }

    @Test
    @DisplayName("invoice参照・保留期限が未保存でも同じsubscriptionの通常paidをupgradeへ結び付けない")
    void missingInvoiceReferenceCannotBindUnrelatedPaidInvoice() throws Exception {
        UUID changeId = startChange("open", true);
        UUID originalId = requireSingleChange().getOperationId();
        transactionTemplate.executeWithoutResult(tx -> entityManager.createNativeQuery(
                "UPDATE billing_contract_changes SET stripe_invoice_ref = NULL, pending_update_expires_at = NULL, "
                        + "status = 'PENDING_PAYMENT' WHERE id = :id")
                .setParameter("id", changeId).executeUpdate());
        org.mockito.BDDMockito.given(billingPaymentGateway.findOperationIdOnSubscription(subscriptionRef))
                .willReturn(Optional.of(originalId));
        cancel(managerId, changeId, contractVersion(), newKey()).andExpect(status().isAccepted());
        String otherInvoice = "in_unrelated_null_" + userId;
        org.mockito.BDDMockito.given(planChangeGateway.inspectCancellation(subscriptionRef, otherInvoice))
                .willReturn(new com.mannschaft.app.payment.stripe.StripePaymentProvider.PlanChangeInvoiceSnapshot(
                        otherInvoice, subscriptionRef, "cus_pr6b1_" + teamId, "cus_pr6b1_" + teamId,
                        otherInvoice, "paid", false, "subscription_cycle", List.of(FROM_STRIPE_PRICE_REF)));
        postWebhook("invoice.paid", invoice(otherInvoice, "paid"), null);
        assertThat(requireSingleChange().getStripeInvoiceRef()).isNull();
        assertThat(requireSingleChange().getStatus()).isEqualTo(BillingContractChangeStatus.PENDING_PAYMENT);
        assertThat(reloadContract().getPlanKey()).isEqualTo(FROM_PLAN_KEY);
        assertThat(cancellationOperations().getFirst().getCancellationStatus())
                .isEqualTo(BillingPlanChangeCancellationStatus.RETRY_REQUIRED);
        assertThat(pointerCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("未保存invoiceの外部照合失敗は5xxで再送され、正当なpaidの再送で収束する")
    void lookupFailureRequestsRedeliveryAndLaterPaidConverges() throws Exception {
        UUID changeId = startChange("open", true);
        UUID originalId = requireSingleChange().getOperationId();
        transactionTemplate.executeWithoutResult(tx -> entityManager.createNativeQuery(
                "UPDATE billing_contract_changes SET stripe_invoice_ref = NULL, pending_update_expires_at = NULL, "
                        + "status = 'PENDING_PAYMENT' WHERE id = :id")
                .setParameter("id", changeId).executeUpdate());
        org.mockito.BDDMockito.given(billingPaymentGateway.findOperationIdOnSubscription(subscriptionRef))
                .willReturn(Optional.of(originalId));
        cancel(managerId, changeId, contractVersion(), newKey()).andExpect(status().isAccepted());
        String invoiceRef = "in_cancel_" + userId;
        org.mockito.BDDMockito.given(planChangeGateway.inspectCancellation(subscriptionRef, invoiceRef))
                .willThrow(new com.mannschaft.app.common.BusinessException(
                        com.mannschaft.app.payment.PaymentErrorCode.STRIPE_API_ERROR));
        String payload = StripeWebhookPayloadFixture.event("evt_lookup_retry_" + UUID.randomUUID(),
                "invoice.paid", invoice(invoiceRef, "paid"));
        sendWebhook(payload).andExpect(status().is5xxServerError());
        assertThat(requireSingleChange().getStatus()).isEqualTo(BillingContractChangeStatus.PENDING_PAYMENT);
        assertThat(pointerCount()).isEqualTo(1L);
        org.mockito.BDDMockito.willReturn(
                new com.mannschaft.app.payment.stripe.StripePaymentProvider.PlanChangeInvoiceSnapshot(
                        invoiceRef, subscriptionRef, "cus_pr6b1_" + teamId, "cus_pr6b1_" + teamId,
                        invoiceRef, "paid", false, "subscription_update", List.of(TO_STRIPE_PRICE_REF)))
                .given(planChangeGateway).inspectCancellation(subscriptionRef, invoiceRef);
        sendWebhook(payload).andExpect(status().isOk());
        assertThat(requireSingleChange().getStatus()).isEqualTo(BillingContractChangeStatus.APPLIED);
        assertThat(reloadContract().getPlanKey()).isEqualTo(TO_PLAN_KEY);
        assertThat(cancellationOperations().getFirst().getCancellationStatus())
                .isEqualTo(BillingPlanChangeCancellationStatus.PAID);
        assertThat(pointerCount()).isZero();
    }

    private String invoice(String invoiceRef, String invoiceStatus) {
        String line = StripeWebhookPayloadFixture.lineObject(
                "il_" + invoiceRef, "差額請求試練", 1L, 777L, 0L, 0L, false, null);
        return StripeWebhookPayloadFixture.invoiceObject(invoiceRef, "cus_pr6b1_" + teamId,
                subscriptionRef, invoiceStatus, "jpy", 777L, 0L, 0L, 777L, line);
    }

    private ResultActions sendWebhook(String payload) throws Exception {
        return mockMvc.perform(post("/api/v1/webhooks/stripe").contentType(MediaType.APPLICATION_JSON)
                .header("Stripe-Signature", StripeWebhookPayloadFixture.signature(payload, webhookSecret))
                .content(payload));
    }

    private long settlementAuditCount(UUID operationId, String reason) {
        return transactionTemplate.execute(tx -> ((Number) entityManager.createNativeQuery(
                "SELECT COUNT(*) FROM audit_logs WHERE event_type = 'BILLING_PLAN_CHANGE_CANCEL_SETTLED' "
                        + "AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.operationId')) = :operationId "
                        + "AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.settlementReason')) = :reason")
                .setParameter("operationId", operationId.toString()).setParameter("reason", reason)
                .getSingleResult()).longValue());
    }

    private String postWebhook(String type, String object, String requestKey) throws Exception {
        String payload = StripeWebhookPayloadFixture.event("evt_cancel_" + UUID.randomUUID(), type, object);
        var root = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(payload);
        if (requestKey == null) {
            root.putNull("request");
        } else {
            root.putObject("request").put("idempotency_key", requestKey);
        }
        payload = objectMapper.writeValueAsString(root);
        sendWebhook(payload).andExpect(status().isOk());
        return payload;
    }

    private UUID startChange(String invoiceStatus, boolean pending) throws Exception {
        stubStripeApply("in_cancel_" + userId, invoiceStatus, pending);
        var inspected = new com.mannschaft.app.payment.stripe.StripePaymentProvider.PlanChangeInvoiceSnapshot(
                "in_cancel_" + userId, subscriptionRef, "cus_pr6b1_" + teamId,
                "cus_pr6b1_" + teamId, "in_cancel_" + userId, invoiceStatus, false);
        org.mockito.BDDMockito.given(planChangeGateway.inspectCancellation(subscriptionRef, "in_cancel_" + userId))
                .willReturn(inspected);
        org.mockito.BDDMockito.given(planChangeGateway.voidPendingChange(
                org.mockito.ArgumentMatchers.eq(subscriptionRef), org.mockito.ArgumentMatchers.eq("in_cancel_" + userId),
                org.mockito.ArgumentMatchers.eq("cus_pr6b1_" + teamId), org.mockito.ArgumentMatchers.anyString()))
                .willReturn(new com.mannschaft.app.payment.stripe.StripePaymentProvider.PlanChangeInvoiceSnapshot(
                        inspected.invoiceRef(), inspected.subscriptionRef(), inspected.customerRef(),
                        inspected.subscriptionCustomerRef(), inspected.latestInvoiceRef(), "void", true));
        var result = preview(userId, contractId, TO_PLAN_KEY, contractVersion(), newKey())
                .andExpect(status().isCreated()).andReturn();
        UUID previewId = UUID.fromString(body(result).path("data").path("previewId").asText());
        approvePreview(userId, contractId, previewId);
        change(userId, contractId, previewId, contractVersion(), newKey()).andExpect(status().isAccepted());
        var change = requireSingleChange();
        assertThat(change.getCreatedBy()).isEqualTo(userId).isNotEqualTo(managerId);
        assertThat(change.getStatus()).isEqualTo(pending
                ? BillingContractChangeStatus.REQUIRES_ACTION : BillingContractChangeStatus.PENDING_PAYMENT);
        return change.getId();
    }

    private ResultActions cancel(long actor, UUID changeId, long version, String key) throws Exception {
        return mockMvc.perform(post(String.format(CANCEL_PATH, contractId, changeId))
                .with(user(String.valueOf(actor)))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version + "}"));
    }
}
