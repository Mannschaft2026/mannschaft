package com.mannschaft.app.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.mail.outbox.EmailOutboxRepository;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

/**
 * CMP-261020-1531 PR-A3: 組織の副管理者（委任の有無を問わない）が Stripe 支払いの返金を完遂できることを固定する。
 *
 * <p>ADMIN の返金成功は {@code PaymentScopeContractIT}、拒否は {@code ScopeSidebarAuthzGapContractIT} が固定する。
 * ただし SYSTEM_ADMIN の拒否は、返金可能な Stripe 支払いでも返金 API が呼ばれないことをここで固定する。
 * 構成キーを増やさないため、{@code PaymentScopeContractIT} と同じコンテキスト構成を使う。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@MockitoBean(types = {StripePaymentProvider.class})
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261020-1531 組織の副管理者の返金成功")
class OrganizationPaymentDeputyRefundContractIT extends AbstractMySqlIntegrationTest {

    @Autowired private WebApplicationContext webContext;
    @Autowired private AuthTokenService tokens;
    @Autowired private ObjectMapper mapper;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private PaymentItemRepository paymentItems;
    @Autowired private MemberPaymentRepository memberPayments;
    @Autowired private EmailOutboxRepository outbox;
    @Autowired private EncryptionService encryption;
    @Autowired private StripePaymentProvider stripePaymentProvider;
    @PersistenceContext private EntityManager em;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("副管理者（委任なし・MANAGE_CONTENT 委任あり）は再認証後に返金できる")
    void 副管理者の返金(boolean delegated) throws Exception {
        MockMvc mvc = secureMvc();
        var fixture = new PaymentScopeContractIT.RefundFixture(mvc, mapper,
                new TransactionTemplate(transactionManager), em, paymentItems, memberPayments, outbox, encryption,
                stripePaymentProvider, redisTemplate);
        fixture.assertApprovedOrganizationDeputyRefund(delegated, mvc, tokens);
    }

    private MockMvc secureMvc() {
        return webAppContextSetup(webContext).apply(springSecurity()).build();
    }

    @Test
    @DisplayName("SYSTEM_ADMIN は返金可能な Stripe 支払いでも返金できず、返金 API を呼ばない")
    void SYSTEM_ADMINの返金拒否() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Long orgId = TeamOrgFixtureHelper.insertOrganization(em, "返金契約組織" + suffix, "rf-" + suffix);
        Long systemAdmin = newUser();
        Long payee = newUser();
        MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null);
        MembershipTestHelper.insertMembership(em, payee, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        Long itemId = newItem(orgId);
        Long paymentId = newStripePayment(itemId, payee, "pi_sa_" + suffix);
        em.flush();
        em.clear();
        String bearer = "Bearer " + tokens.issueAccessToken(systemAdmin, List.of("SYSTEM_ADMIN"));
        secureMvc().perform(post("/api/v1/organizations/{id}/payment-items/{i}/payments/{p}/refund",
                        orgId, itemId, paymentId).header("Authorization", bearer))
                .andExpect(status().isForbidden());
        verifyNoInteractions(stripePaymentProvider);
    }

    private Long newItem(Long orgId) {
        em.createNativeQuery("INSERT INTO payment_items (organization_id, name, type, amount, currency, is_active, "
                        + "display_order, grace_period_days, is_recurring, created_at, updated_at) "
                        + "VALUES (:oid, '返金契約の項目', 'ITEM', 1000, 'JPY', TRUE, 0, 0, FALSE, NOW(), NOW())")
                .setParameter("oid", orgId).executeUpdate();
        return lastId();
    }

    private Long newStripePayment(Long itemId, Long payee, String paymentIntent) {
        em.createNativeQuery("INSERT INTO member_payments (user_id, payment_item_id, amount_paid, currency, "
                        + "payment_method, status, stripe_payment_intent_id, paid_at, created_at, updated_at) "
                        + "VALUES (:uid, :item, 1000, 'JPY', 'STRIPE', 'PAID', :pi, NOW(), NOW(), NOW())")
                .setParameter("uid", payee).setParameter("item", itemId)
                .setParameter("pi", paymentIntent).executeUpdate();
        return lastId();
    }

    private Long newUser() {
        Long id = 7_531_000_000L + ThreadLocalRandom.current().nextLong(0, 900_000_000L);
        MembershipTestHelper.insertActiveUser(em, id);
        return id;
    }

    private Long lastId() {
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }
}
