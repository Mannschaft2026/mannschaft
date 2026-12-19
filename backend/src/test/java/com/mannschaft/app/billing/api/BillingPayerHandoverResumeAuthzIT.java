package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingPaymentGateway;
import com.mannschaft.app.billing.BillingPaymentGateway.CheckoutSessionInfo;
import com.mannschaft.app.billing.BillingPayerHandoverRequestRepository;
import com.mannschaft.app.billing.BillingPayerHandoverService;
import com.mannschaft.app.billing.BillingPayerHandoverTxService;
import com.mannschaft.app.billing.ContractKind;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.PayerHandoverStatus;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 実認可・実 DB を通して引継 RESUME の HTTP 境界を検証する。 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingPayerHandoverResumeAuthzIT extends AbstractMySqlIntegrationTest {
    private static final long SCOPE_A = 987_002_601L;
    private static final long SCOPE_B = 987_002_602L;
    private static final String BODY = "{\"target\":\"SWITCHING\",\"revertOldCancelSchedule\":false}";

    @Autowired private MockMvc mvc;
    @Autowired private EntityManager em;
    @Autowired private BillingContractRepository contracts;
    @Autowired private BillingPayerHandoverRequestRepository requests;
    @Autowired private BillingPayerHandoverService service;
    @Autowired private BillingPayerHandoverTxService handoverTxService;
    @Autowired private Clock clock;
    @Autowired private AuthTokenService tokens;
    @MockitoBean private BillingPaymentGateway billingPaymentGateway;
    private long owner;
    private long candidate;
    private long otherScopeAdmin;
    private long unprivileged;

    @BeforeEach
    void fixture() {
        owner = createUser("payer");
        candidate = createUser("candidate");
        otherScopeAdmin = createUser("other-admin");
        unprivileged = createUser("member");
    }

    @Test
    @DisplayName("チームの RESUME は権限なし403、別チーム管理者からの越境は404")
    void team() throws Exception {
        verifyBoundary(EntitlementScopeKind.TEAM);
    }

    @Test
    @DisplayName("組織の RESUME は権限なし403、別組織管理者からの越境は404")
    void organization() throws Exception {
        verifyBoundary(EntitlementScopeKind.ORG);
    }

    @Test
    void 承認前の引継承諾は新契約を予約せずStripeに接続しない() throws Exception {
        EntitlementScopeKind kind = EntitlementScopeKind.TEAM;
        grantAdmin(owner, kind, SCOPE_A);
        grantAdmin(candidate, kind, SCOPE_A);
        em.flush();
        UUID contractId = createContract(kind, "sub_acceptance_" + UUID.randomUUID());
        UUID handoverId = service.requestHandover(kind, SCOPE_A, contractId, owner).handoverRequestId();
        String token = tokens.issueAccessToken(candidate, List.of("USER"));

        mvc.perform(post(path(kind, SCOPE_A, handoverId).replaceFirst("/resume$", "/acceptance"))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));

        em.flush();
        em.clear();
        var handover = requests.findById(handoverId).orElseThrow();
        assertThat(handover.getStatus()).isEqualTo(PayerHandoverStatus.REQUESTED);
        assertThat(handover.getNewContractId()).isNull();
        verifyNoInteractions(billingPaymentGateway);
    }

    @Test
    void 本人確認のない手動差し戻しで旧契約の継続課金を有効にしない() throws Exception {
        EntitlementScopeKind kind = EntitlementScopeKind.TEAM;
        grantAdmin(owner, kind, SCOPE_A);
        grantAdmin(candidate, kind, SCOPE_A);
        em.flush();
        var prepared = prepareManualHandover(kind);
        String token = tokens.issueAccessToken(owner, List.of("USER"));

        mvc.perform(post(path(kind, SCOPE_A, prepared.handoverId()))
                        .header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"FAILED\",\"revertOldCancelSchedule\":true}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));

        em.clear();
        assertThat(requests.findById(prepared.handoverId()).orElseThrow().getStatus())
                .isEqualTo(PayerHandoverStatus.MANUAL_INTERVENTION);
        verifyNoInteractions(billingPaymentGateway);
    }

    private void verifyBoundary(EntitlementScopeKind kind) throws Exception {
        grantAdmin(owner, kind, SCOPE_A);
        grantAdmin(candidate, kind, SCOPE_A);
        grantAdmin(otherScopeAdmin, kind, SCOPE_B);
        ScopeType scopeType = kind == EntitlementScopeKind.TEAM ? ScopeType.TEAM : ScopeType.ORGANIZATION;
        MembershipTestHelper.insertMembership(em, unprivileged, scopeType, SCOPE_A, RoleKind.MEMBER);
        em.flush();
        var prepared = prepareManualHandover(kind);
        UUID handoverId = prepared.handoverId();

        mvc.perform(post(path(kind, SCOPE_A, handoverId)).with(user(Long.toString(unprivileged)))
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isForbidden());
        mvc.perform(post(path(kind, SCOPE_B, handoverId)).with(user(Long.toString(otherScopeAdmin)))
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("ENTITLEMENT_030"));
        em.clear();
        assertThat(requests.findById(handoverId).orElseThrow().getStatus())
                .isEqualTo(PayerHandoverStatus.MANUAL_INTERVENTION);

        String revert = "{\"target\":\"FAILED\",\"revertOldCancelSchedule\":true}";
        mvc.perform(post(path(kind, SCOPE_A, handoverId)).with(user(Long.toString(owner)))
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON).content(revert))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));
        em.clear();
        assertThat(requests.findById(handoverId).orElseThrow().getStatus())
                .isEqualTo(PayerHandoverStatus.MANUAL_INTERVENTION);
        verifyNoInteractions(billingPaymentGateway);

        // 陽性対照: 有効な同一スコープ管理者と同じ要求は実際に通る。SWITCHING は Stripe を呼ばない。
        mvc.perform(post(path(kind, SCOPE_A, handoverId)).with(user(Long.toString(owner)))
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk());
        em.flush();
        em.clear();
        var resumed = requests.findById(handoverId).orElseThrow();
        assertThat(resumed.getStatus()).isEqualTo(PayerHandoverStatus.SWITCHING);
        assertThat(resumed.getNewContractId()).isEqualTo(prepared.newContractId());
        assertThat(resumed.getPspNewSubscriptionRef()).isEqualTo(prepared.newSubscriptionRef());
        verifyNoInteractions(billingPaymentGateway);
    }

    private ManualHandover prepareManualHandover(EntitlementScopeKind kind) {
        UUID contractId = createContract(kind, "sub_resume_old_" + UUID.randomUUID());
        UUID handoverId = service.requestHandover(kind, SCOPE_A, contractId, owner).handoverRequestId();
        when(billingPaymentGateway.hasUsablePaymentMethod(candidate)).thenReturn(true);
        when(billingPaymentGateway.findHandoverSubscriptionRef(candidate, handoverId)).thenReturn(Optional.empty());
        when(billingPaymentGateway.createHandoverSubscriptionCheckout(
                eq(candidate), eq(3800), anyString(), any(UUID.class), eq(contractId),
                eq(handoverId), any(Instant.class), anyString(), anyString()))
                .thenReturn(new CheckoutSessionInfo("cs_resume_authz", "https://checkout.stripe.test/resume"));
        var accepted = service.acceptHandover(kind, SCOPE_A, handoverId, candidate);
        assertThat(accepted.status()).isEqualTo(PayerHandoverStatus.ACCEPTED);
        String newSubscriptionRef = "sub_resume_new_" + UUID.randomUUID();
        service.onHandoverCheckoutCompleted(handoverId, newSubscriptionRef);
        assertThat(handoverTxService.markManualIntervention(handoverId)).isTrue();
        em.flush();
        em.clear();
        clearInvocations(billingPaymentGateway);
        return new ManualHandover(handoverId, accepted.newContractId(), newSubscriptionRef);
    }

    private record ManualHandover(UUID handoverId, UUID newContractId, String newSubscriptionRef) { }

    private UUID createContract(EntitlementScopeKind kind, String subscriptionRef) {
        return contracts.saveAndFlush(BillingContractEntity.builder()
                .scopeKind(kind).scopeId(SCOPE_A).contractKind(ContractKind.PLAN)
                .planKey("FULL").status(ContractStatus.ACTIVE).priceJpySnapshot(3800)
                .contractedAt(LocalDateTime.now(clock).minusDays(30))
                .currentPeriodEnd(LocalDateTime.now(clock).plusDays(30))
                .createdBy(owner).payerUserId(owner)
                .pspSubscriptionRef(subscriptionRef).build()).getId();
    }

    private static String path(EntitlementScopeKind kind, long scopeId, UUID handoverId) {
        String scope = kind == EntitlementScopeKind.TEAM ? "teams" : "organizations";
        return "/api/v1/" + scope + "/" + scopeId + "/billing/payer-handover-requests/" + handoverId + "/resume";
    }

    private void grantAdmin(long userId, EntitlementScopeKind kind, long scopeId) {
        MembershipTestHelper.insertUserRole(em, userId, "ADMIN",
                kind == EntitlementScopeKind.TEAM ? scopeId : null,
                kind == EntitlementScopeKind.ORG ? scopeId : null);
    }

    private long createUser(String label) {
        UserEntity user = UserEntity.builder().email("resume-authz-" + UUID.randomUUID() + "@example.com")
                .lastName("試験").firstName(label).displayName(label).status(UserEntity.UserStatus.ACTIVE)
                .locale("ja").timezone("Asia/Tokyo").isSearchable(true).build();
        em.persist(user);
        em.flush();
        return user.getId();
    }
}
