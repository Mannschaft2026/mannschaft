package com.mannschaft.app.payment;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.OnboardingStatus;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.PaymentRequestEntity;
import com.mannschaft.app.payment.escrow.ConnectChargeService;
import com.mannschaft.app.payment.escrow.MembershipChargeCommand;
import com.mannschaft.app.payment.repository.PaymentRequestRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

/** 正規 API、実 Security と MySQL による支払請求の承認境界。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PaymentRequestReauthenticationContractIT extends AbstractMySqlIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired PlatformTransactionManager tm;
    @Autowired EntityManager em;
    @Autowired AuthTokenService tokens;
    @Autowired ConnectChargeService charges;
    @Autowired PaymentRequestRepository requests;
    @Autowired ConnectAccountRepository accounts;
    @MockitoBean StripePaymentProvider stripe;
    ScopeContentFixture fx;
    UUID payee;

    @BeforeEach void seed() {
        new TransactionTemplate(tm).executeWithoutResult(tx -> {
        fx = ScopeContentFixture.create(em);
        payee = accounts.save(ConnectAccountEntity.builder().scopeKind(ScopeKind.ORG).scopeId(fx.parentOrgId)
                .organizationId(fx.parentOrgId).stripeAccountId("acct_request_contract")
                .onboardingStatus(OnboardingStatus.READY).chargesEnabled(true).payoutsEnabled(true)
                .country("JP").defaultCurrency("JPY").build()).getId();
        em.flush();
        });
        when(stripe.createCustomer(anyString(), anyLong())).thenReturn("cus_request_contract");
        when(stripe.createDestinationPaymentIntent(anyLong(), anyString(), anyString(), anyLong(), anyString(),
                any(), anyString(), anyMap())).thenReturn(new StripePaymentProvider.PaymentIntentInfo(
                        "pi_request_contract", "pi_request_contract_secret", "requires_confirmation"));
    }
    @AfterEach void cleanup() {
        if (fx == null) return;
        new TransactionTemplate(tm).executeWithoutResult(tx -> {
            em.createNativeQuery("DELETE FROM payment_request_payment_attempts WHERE organization_id = :org")
                    .setParameter("org", fx.parentOrgId).executeUpdate();
            em.createNativeQuery("DELETE FROM escrow_transactions WHERE organization_id = :org")
                    .setParameter("org", fx.parentOrgId).executeUpdate();
            em.createNativeQuery("DELETE FROM payment_requests WHERE organization_id = :org")
                    .setParameter("org", fx.parentOrgId).executeUpdate();
            accounts.deleteById(payee);
            accounts.flush();
            em.createNativeQuery("DELETE FROM stripe_customers WHERE user_id IN (:ids)")
                    .setParameter("ids", fx.users.values()).executeUpdate();
            fx.delete(em);
        });
    }
    void assertNoAttempt(UUID id) {
        Long count = em.createQuery("select count(a) from PaymentRequestPaymentAttemptEntity a where a.paymentRequestId = :id", Long.class)
                .setParameter("id", id).getSingleResult();
        org.assertj.core.api.Assertions.assertThat(count.longValue()).isZero();
    }
    String token(Actor actor) { return "Bearer " + tokens.issueAccessToken(fx.user(actor), List.of("USER")); }
    UUID request(String currency) {
        return new TransactionTemplate(tm).execute(tx -> requests.saveAndFlush(PaymentRequestEntity.builder().organizationId(fx.parentOrgId)
                .issuerScopeKind(ScopeKind.ORG).issuerScopeId(fx.parentOrgId).payerScopeKind(ScopeKind.TEAM)
                .payerScopeId(fx.teamId).payeeConnectAccountId(payee).title("請求")
                .faceAmount(10000).currency(currency).dueDate(LocalDate.now().plusDays(30))
                .status(PaymentRequestStatus.SENT).build()).getId());
    }
    @Test void 決済フィクスチャはコミット済みでStripe起票へ到達できる() {
        var result = charges.chargePaymentRequest(new MembershipChargeCommand(10000L, payee, "cus_request_contract",
                fx.user(Actor.ADMIN), fx.teamId, fx.parentOrgId, "fixture-control", null, null, false,
                null, java.util.Map.of("fixture", "control")), () -> { });
        org.assertj.core.api.Assertions.assertThat(result.paymentIntentId()).isEqualTo("pi_request_contract");
        verify(stripe).createDestinationPaymentIntent(anyLong(), eq("JPY"), eq("cus_request_contract"),
                anyLong(), eq("acct_request_contract"), any(), eq("fixture-control"), anyMap());
    }

    @Test void 承認なしでは試行もStripe起票も行わない() throws Exception {
        UUID id = request("JPY");
        mvc.perform(post("/api/v1/teams/{team}/payment-requests/{id}/pay", fx.teamId, id)
                .header("Authorization", token(Actor.ADMIN)).header("Idempotency-Key", "approval-required"))
                .andExpect(status().isConflict());
        verifyNoInteractions(stripe);
        assertNoAttempt(id);
        org.assertj.core.api.Assertions.assertThat(requests.findById(id).orElseThrow().getStatus())
                .isEqualTo(PaymentRequestStatus.SENT);
    }
    @Test void 旧外貨請求はStripe起票せず停止する() throws Exception {
        UUID id = request("USD");
        mvc.perform(post("/api/v1/teams/{team}/payment-requests/{id}/pay", fx.teamId, id)
                .header("Authorization", token(Actor.ADMIN)).header("Idempotency-Key", "legacy-usd")
                .contentType(MediaType.APPLICATION_JSON).content("{\"approvalId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isConflict());
        verifyNoInteractions(stripe);
        assertNoAttempt(id);
        org.assertj.core.api.Assertions.assertThat(requests.findById(id).orElseThrow().getStatus())
                .isEqualTo(PaymentRequestStatus.SENT);
    }
    @Test void 円建て請求は保存される() throws Exception {
        mvc.perform(post("/api/v1/organizations/{org}/payment-requests", fx.parentOrgId)
                .header("Authorization", token(Actor.PARENT_ORG_ADMIN)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"payerTeamId\":" + fx.teamId + ",\"title\":\"請求\",\"faceAmount\":10000,\"currency\":\"JPY\",\"dueDate\":\"2030-01-01\"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.data.currency").value("JPY"));
    }

    @Test void 新規外貨請求を拒否する() throws Exception {
        mvc.perform(post("/api/v1/organizations/{org}/payment-requests", fx.parentOrgId)
                .header("Authorization", token(Actor.PARENT_ORG_ADMIN)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"payerTeamId\":" + fx.teamId + ",\"title\":\"請求\",\"faceAmount\":10000,\"currency\":\"USD\",\"dueDate\":\"2030-01-01\"}"))
                .andExpect(status().isBadRequest());
        org.assertj.core.api.Assertions.assertThat(requests.findAll().stream()
                .filter(r -> r.getOrganizationId().equals(fx.parentOrgId))).isEmpty();
    }
}
