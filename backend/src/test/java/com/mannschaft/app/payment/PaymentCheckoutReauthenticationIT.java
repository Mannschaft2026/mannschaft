package com.mannschaft.app.payment;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.OnboardingStatus;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.StripeCustomerEntity;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** CMP-261215-0852 AC-04: 未承認の直接実行を実セキュリティ境界で拒否する。 */
@AutoConfigureMockMvc
@Transactional
@MockitoBean(types = StripePaymentProvider.class)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PaymentCheckoutReauthenticationIT extends AbstractMySqlIntegrationTest {
    @Autowired MockMvc mockMvc;
    @Autowired AuthTokenService tokens;
    @Autowired MemberPaymentRepository payments;
    @Autowired StripePaymentProvider stripe;
    @Autowired ConnectAccountRepository accounts;
    @Autowired StripeCustomerRepository customers;
    @PersistenceContext EntityManager em;

    @Test
    void 本人でも承認のない直接決済は起票前に拒否する() throws Exception {
        Long user = insertUser("reauth-checkout@example.com");
        Long team = insertTeam("再認証チーム");
        MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, team, RoleKind.MEMBER);
        Long item = insertPaymentItem("再認証会費", team, null, "ANNUAL_FEE", false);
        seedReadyAccountAndStripe(user, team);
        em.flush();
        mockMvc.perform(post("/api/v1/payment-items/{itemId}/checkout", item)
                .header("Authorization", "Bearer " + tokens.issueAccessToken(user, List.of("USER")))
                .header("Idempotency-Key", "unapproved-checkout")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"beneficiaryUserId\":" + user + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));
        em.flush();
        assertThat(payments.findByPaymentItemId(item)).isEmpty();
        verifyNoInteractions(stripe);
    }

    @Test
    void まとめ払いも承認なしでは起票前に拒否する() throws Exception {
        Long user = insertUser("reauth-bulk@example.com");
        Long team = insertTeam("再認証まとめチーム");
        MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, team, RoleKind.MEMBER);
        Long item = insertPaymentItem("再認証まとめ会費", team, null, "ANNUAL_FEE", false);
        seedReadyAccountAndStripe(user, team);
        em.flush();
        mockMvc.perform(post("/api/v1/me/payable-dues/bulk-checkout")
                .header("Authorization", "Bearer " + tokens.issueAccessToken(user, List.of("USER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"beneficiaryUserId\":" + user + ",\"paymentItemIds\":[" + item + "]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));
        em.flush();
        assertThat(payments.findByPaymentItemId(item)).isEmpty();
        verifyNoInteractions(stripe);
    }

    private void seedReadyAccountAndStripe(Long user, Long team) {
        accounts.save(ConnectAccountEntity.builder().scopeKind(ScopeKind.TEAM).scopeId(team)
                .stripeAccountId("acct_reauth_" + team).onboardingStatus(OnboardingStatus.READY)
                .payoutsEnabled(true).chargesEnabled(true).country("JP").defaultCurrency("JPY").build());
        customers.save(StripeCustomerEntity.builder().userId(user).stripeCustomerId("cus_reauth_" + user).build());
        when(stripe.createDestinationPaymentIntent(anyLong(), anyString(), anyString(), anyLong(),
                anyString(), any(), anyString())).thenReturn(
                new StripePaymentProvider.PaymentIntentInfo("pi_reauth_test", "secret_reauth_test", "requires_payment_method"));
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:ciphertext, :lookup, 'PIPS', 'テスト', 'PIPS テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("ciphertext", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('t-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertPaymentItem(String name, Long teamIdParam, Long orgIdParam, String type, boolean isRecurring) {
        em.createNativeQuery(
                        "INSERT INTO payment_items ("
                                + "team_id, organization_id, name, type, amount, currency, "
                                + "is_active, display_order, grace_period_days, is_recurring, created_at, updated_at) "
                                + "VALUES (:tid, :oid, :name, :type, 1000.00, 'JPY', "
                                + "1, 0, 0, :rec, NOW(), NOW())")
                .setParameter("tid", teamIdParam)
                .setParameter("oid", orgIdParam)
                .setParameter("name", name)
                .setParameter("type", type)
                .setParameter("rec", isRecurring ? 1 : 0)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM payment_items WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
