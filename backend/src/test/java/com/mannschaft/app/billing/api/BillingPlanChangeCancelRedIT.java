package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingContractChangeStatus;
import com.mannschaft.app.billing.BillingContractEntity;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** CMP-260916-0336: 未確定アップグレード取消の実認可・永続化試練。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingPlanChangeCancelRedIT extends AbstractBillingPlanChangeApiIT {
    private static final String CANCEL_PATH = "/api/v1/me/billing/contracts/%s/changes/%s/cancel";
    @Autowired private BillingAccessGuard accessGuard;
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
