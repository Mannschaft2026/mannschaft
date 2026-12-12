package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingContractChangeStatus;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.support.test.MembershipTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** CMP-260916-0336: 未確定アップグレード取消の実認可・永続化試練。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingPlanChangeCancelRedIT extends AbstractBillingPlanChangeApiIT {
    private static final long TEAM_ID = 883_936L;
    private static final String CANCEL_PATH = "/api/v1/me/billing/contracts/%s/changes/%s/cancel";
    private Long managerId;

    @BeforeEach
    void setUp() {
        seedUpgradableContract("change-cancel");
        insertEntitlement(contractId, FEATURE_KEY);
    }

    @AfterEach
    void tearDown() {
        // cleanupScope は USER scope を使うため、TEAM 検体を元に戻してから片付ける。
        transactionTemplate.executeWithoutResult(tx -> {
            entityManager.clear();
            billingContractRepository.findByIdAndDeletedAtIsNull(contractId).ifPresent(c -> {
                c.setScopeKind(EntitlementScopeKind.USER);
                c.setScopeId(userId);
            });
            if (managerId != null) {
                entityManager.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id")
                        .setParameter("id", managerId).executeUpdate();
                entityManager.createNativeQuery("DELETE FROM memberships WHERE user_id = :id")
                        .setParameter("id", managerId).executeUpdate();
            }
        });
        cleanupScope();
    }

    @Test
    @DisplayName("開始者以外の現行請求管理者も取消でき、旧プランと権利が残る")
    void anotherCurrentManagerCanCancel() throws Exception {
        UUID changeId = startChange("open", true);
        becomeTeamContract();

        cancel(managerId, changeId, contractVersion(), newKey()).andExpect(status().is2xxSuccessful());

        assertThat(reloadContract().getPlanKey()).isEqualTo(FROM_PLAN_KEY);
        assertThat(activeEntitlementCount()).isEqualTo(1L);
        assertThat(pointerCount()).as("取消決着後は新しい操作が可能").isZero();
    }

    @Test
    @DisplayName("取消を再送する時も現在の権限を検査する")
    void replayAfterPermissionRevokedIsForbidden() throws Exception {
        UUID changeId = startChange("open", true);
        becomeTeamContract();
        String key = newKey();
        long version = contractVersion();
        cancel(managerId, changeId, version, key).andExpect(status().is2xxSuccessful());
        transactionTemplate.executeWithoutResult(tx -> entityManager
                .createNativeQuery("DELETE FROM user_roles WHERE user_id = :id")
                .setParameter("id", managerId).executeUpdate());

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
        ForeignScope stranger = insertForeignScope("change-cancel-foreign");
        cancel(stranger.userId(), changeId, contractVersion(), newKey()).andExpect(status().isNotFound());
        assertThat(requireSingleChange().getStatus()).isEqualTo(BillingContractChangeStatus.REQUIRES_ACTION);
        assertThat(pointerCount()).isEqualTo(1L);
        assertThat(activeEntitlementCount()).isEqualTo(1L);
    }

    private UUID startChange(String invoiceStatus, boolean pending) throws Exception {
        stubStripeApply("in_cancel_" + userId, invoiceStatus, pending);
        UUID previewId = createPreviewId();
        change(userId, contractId, previewId, contractVersion(), newKey()).andExpect(status().isAccepted());
        return requireSingleChange().getId();
    }

    private void becomeTeamContract() {
        managerId = insertUser("change-cancel-manager");
        transactionTemplate.executeWithoutResult(tx -> {
            MembershipTestHelper.insertMembership(entityManager, managerId, ScopeType.TEAM, TEAM_ID, RoleKind.MEMBER);
            Number adminRole = (Number) entityManager.createNativeQuery("SELECT id FROM roles WHERE name = 'ADMIN'")
                    .getSingleResult();
            entityManager.persist(UserRoleEntity.builder().userId(managerId).roleId(adminRole.longValue())
                    .teamId(TEAM_ID).build());
            entityManager.flush();
            entityManager.clear();
            var contract = billingContractRepository.findByIdAndDeletedAtIsNull(contractId).orElseThrow();
            contract.setScopeKind(EntitlementScopeKind.TEAM);
            contract.setScopeId(TEAM_ID);
        });
    }

    private ResultActions cancel(long actor, UUID changeId, long version, String key) throws Exception {
        return mockMvc.perform(post(String.format(CANCEL_PATH, contractId, changeId))
                .with(user(String.valueOf(actor)))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":" + version + "}"));
    }
}
