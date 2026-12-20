package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingHandoverRevertApproval;
import com.mannschaft.app.billing.BillingPaymentGateway;
import com.mannschaft.app.billing.BillingPaymentGateway.CheckoutSessionInfo;
import com.mannschaft.app.billing.BillingPayerHandoverRequestRepository;
import com.mannschaft.app.billing.BillingPayerHandoverService;
import com.mannschaft.app.billing.BillingPayerHandoverTxService;
import com.mannschaft.app.billing.ContractKind;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.PayerHandoverStatus;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.CancelResumeQuote;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.GenericContainer;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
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
    @Autowired private PaymentApprovalStore approvalStore;
    @Autowired private PaymentApprovalService approvalService;
    private static GenericContainer<?> approvalValkey;
    private static LettuceConnectionFactory approvalConnection;
    private static StringRedisTemplate realRedis;
    @MockitoBean private BillingPaymentGateway billingPaymentGateway;
    private long owner;
    private long candidate;
    private long otherScopeAdmin;
    private long unprivileged;

    @BeforeAll
    static void startApprovalValkey() {
        approvalValkey = new GenericContainer<>("valkey/valkey:8-alpine").withExposedPorts(6379);
        approvalValkey.start();
        approvalConnection = new LettuceConnectionFactory(approvalValkey.getHost(), approvalValkey.getMappedPort(6379));
        approvalConnection.afterPropertiesSet();
        approvalConnection.start();
        realRedis = new StringRedisTemplate(approvalConnection);
        realRedis.afterPropertiesSet();
    }

    @AfterAll
    static void stopApprovalValkey() {
        if (approvalConnection != null) approvalConnection.destroy();
        if (approvalValkey != null) approvalValkey.stop();
    }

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

    @Test
    void 現管理者だけが同じ未送信の差し戻しを新しい承認へ置き換えられる() {
        EntitlementScopeKind kind = EntitlementScopeKind.TEAM;
        grantAdmin(owner, kind, SCOPE_A);
        grantAdmin(candidate, kind, SCOPE_A);
        UUID handoverId = prepareManualHandover(kind).handoverId();
        var handover = requests.findById(handoverId).orElseThrow();
        var oldContract = contracts.findById(handover.getOldContractId()).orElseThrow();
        oldContract.setPspCustomerRef("cus_reapproval");
        em.flush();
        Instant due = oldContract.getCurrentPeriodEnd().atZone(clock.getZone()).toInstant();

        var initial = verifiedApproval(kind, handoverId, owner, due, "pm_old", 3800L);
        handoverTxService.reserveApprovedReversion(kind, SCOPE_A, handoverId, initial);
        assertThat(requests.findById(handoverId).orElseThrow().getCleanupRevertApproverUserId()).isEqualTo(owner);

        em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id AND team_id = :scope")
                .setParameter("id", owner).setParameter("scope", SCOPE_A).executeUpdate();
        em.flush();
        em.clear();
        assertThat(handoverTxService.advanceUnsentReversion(handoverId, initial.id(), false)).isFalse();
        var paused = requests.findById(handoverId).orElseThrow();
        assertThat(paused.getCleanupRevertDispatched()).isFalse();
        assertThat(paused.getCleanupRevertReapprovalRequired()).isTrue();
        assertThat(paused.getCleanupRevertApproverUserId()).isNull();
        assertThatThrownBy(() -> handoverTxService.loadRevertContext(kind, SCOPE_A, handoverId, owner))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002));

        var replacement = verifiedApproval(kind, handoverId, candidate, due, "pm_new", 4100L);
        assertThat(replacement.context().previousApprovalId()).isEqualTo(initial.id());
        handoverTxService.reserveApprovedReversion(kind, SCOPE_A, handoverId, replacement);
        var rebound = requests.findById(handoverId).orElseThrow();
        assertThat(rebound.getStatus()).isEqualTo(PayerHandoverStatus.FAILING_CLEANUP);
        assertThat(rebound.getCleanupRevertApproverUserId()).isEqualTo(candidate);
        assertThat(handoverTxService.advanceUnsentReversion(handoverId, initial.id(), false)).isFalse();
        assertThat(handoverTxService.finalizeApprovedReversion(handoverId, initial.id())).isFalse();
        assertThat(handoverTxService.advanceUnsentReversion(handoverId, replacement.id(), false)).isTrue();
        assertThat(requests.findById(handoverId).orElseThrow().getCleanupRevertApproverUserId()).isNull();
        assertThat(handoverTxService.advanceUnsentReversion(handoverId, replacement.id(), false)).isFalse();
        assertThatThrownBy(() -> handoverTxService.loadRevertContext(kind, SCOPE_A, handoverId, candidate))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(EntitlementErrorCode.HANDOVER_NOT_RESUMABLE));
        verifyNoInteractions(billingPaymentGateway);
    }

    @Test
    void 承認者参照の消去で未送信の差し戻しは再承認待ちになる() {
        EntitlementScopeKind kind = EntitlementScopeKind.TEAM;
        grantAdmin(owner, kind, SCOPE_A);
        grantAdmin(candidate, kind, SCOPE_A);
        UUID handoverId = prepareManualHandover(kind).handoverId();
        var handover = requests.findById(handoverId).orElseThrow();
        var oldContract = contracts.findById(handover.getOldContractId()).orElseThrow();
        oldContract.setPspCustomerRef("cus_purge_revert_approver");
        em.flush();
        Instant due = oldContract.getCurrentPeriodEnd().atZone(clock.getZone()).toInstant();
        var initial = verifiedApproval(kind, handoverId, owner, due, "pm_old", 3800L);
        handoverTxService.reserveApprovedReversion(kind, SCOPE_A, handoverId, initial);
        em.flush();

        assertThat(requests.clearRevertApprover(owner, PayerHandoverStatus.FAILING_CLEANUP, clock.instant()))
                .isEqualTo(1);
        em.clear();
        var paused = requests.findById(handoverId).orElseThrow();
        assertThat(paused.getCleanupRevertApproverUserId()).isNull();
        assertThat(paused.getCleanupRevertDispatched()).isFalse();
        assertThat(paused.getCleanupRevertReapprovalRequired()).isTrue();
        assertThat(paused.getCleanupRevertApprovalId()).isEqualTo(initial.id());
        assertThat(paused.getOldPayerUserId()).isEqualTo(owner);
        assertThat(handoverTxService.advanceUnsentReversion(handoverId, initial.id(), false)).isFalse();
        verifyNoInteractions(billingPaymentGateway);
    }

    private BillingHandoverRevertApproval verifiedApproval(EntitlementScopeKind kind, UUID handoverId,
            long admin, Instant due, String method, long amount) {
        var context = handoverTxService.loadRevertContext(kind, SCOPE_A, handoverId, admin);
        var quote = new CancelResumeQuote(context.subscriptionRef(), context.customerRef(), method,
                "visa", "4242", "jpy", amount, amount, 0L, 1L, 2L, List.of());
        var actor = new PaymentApprovalActor(admin, "test-session");
        var binding = new BillingHandoverRevertApproval(null, actor, context, quote, due)
                .binding(kind, SCOPE_A, handoverId);
        useRealApprovalValkey();
        UUID transactionId = approvalService.prepare(binding);
        // 本人確認済みへの遷移だけをフィクスチャで行い、予約時の単回消費は実Valkeyで検証する。
        assertThat(approvalStore.verify(transactionId.toString(), binding)).isTrue();
        return new BillingHandoverRevertApproval(transactionId, actor, context, quote, due);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void useRealApprovalValkey() {
        when(redisTemplate.opsForValue()).thenReturn(realRedis.opsForValue());
        doAnswer(invocation -> {
            Object[] raw = invocation.getRawArguments();
            return realRedis.execute((RedisScript) raw[0], (List<String>) raw[1], (Object[]) raw[2]);
        }).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(Object[].class));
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
