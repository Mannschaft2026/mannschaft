package com.mannschaft.app.payment;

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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private StripePaymentProvider stripePaymentProvider;

    @PersistenceContext
    private EntityManager em;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("副管理者（委任なし・MANAGE_CONTENT 委任あり）の返金は 200 で、返金 API を呼び REFUNDED になる")
    void 副管理者の返金(boolean delegated) throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        Long orgId = TeamOrgFixtureHelper.insertOrganization(em, "返金契約組織" + suffix, "rf-" + suffix);
        Long deputy = newUser();
        Long payee = newUser();
        MembershipTestHelper.insertMembership(em, deputy, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", null, orgId);
        if (delegated) {
            MembershipTestHelper.assignPermissionGroup(em, deputy, null, orgId, "DEPUTY_ADMIN", "MANAGE_CONTENT");
        }
        MembershipTestHelper.insertMembership(em, payee, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);

        Long itemId = newItem(orgId);
        // member_payments の PaymentIntent ID・返金 ID は本番で一意なので、実行ごとに別の値にする
        String paymentIntent = "pi_deputy_" + suffix;
        String refundId = "re_deputy_" + suffix;
        Long paymentId = newStripePayment(itemId, payee, paymentIntent);
        em.flush();
        em.clear();
        given(stripePaymentProvider.createRefund(paymentIntent, paymentId, deputy)).willReturn(refundId);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(deputy.toString(), null, List.of()));

        mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{i}/payments/{p}/refund",
                        orgId, itemId, paymentId))
                .andExpect(status().isOk());

        verify(stripePaymentProvider).createRefund(paymentIntent, paymentId, deputy);
        em.flush();
        em.clear();
        Object[] row = (Object[]) em.createNativeQuery(
                        "SELECT status, stripe_refund_id FROM member_payments WHERE id = :id")
                .setParameter("id", paymentId).getSingleResult();
        assertThat(row).containsExactly("REFUNDED", refundId);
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
        // 実フィルタが JWT から作るのと同じ権限を与える
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                systemAdmin.toString(), null, List.of(new SimpleGrantedAuthority("ROLE_SYSTEM_ADMIN"))));

        int status = mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{i}/payments/{p}/refund",
                        orgId, itemId, paymentId))
                .andReturn().getResponse().getStatus();

        assertThat(status / 100).isNotEqualTo(2);
        verify(stripePaymentProvider, never()).createRefund(anyString(), anyLong(), anyLong());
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
