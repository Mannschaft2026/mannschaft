package com.mannschaft.app.payment;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.OnboardingStatus;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.entity.StripeCustomerEntity;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.stripe.CaptureMethod;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

/** 支払可能な本人の直接加入を、Stripe に届く前に止める。 */
@Transactional
class MembershipInitialApprovalContractIT extends AbstractMySqlIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired AuthTokenService tokens;
    @Autowired StripeCustomerRepository customers;
    @Autowired PaymentItemRepository items;
    @Autowired ConnectAccountRepository accounts;
    @PersistenceContext EntityManager em;
    @MockitoBean StripePaymentProvider stripe;

    @Test void 本人確認なしの初回請求は発行されない() throws Exception {
        String email = "initial-approval@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("""
                INSERT INTO users (email_ciphertext, email_lookup,last_name,first_name,display_name,status,is_searchable,handle_searchable,
                  contact_approval_required,online_visibility,dm_receive_from,encryption_key_version,locale,timezone,
                  reporting_restricted,follow_list_visibility,care_notification_enabled,offline_only,created_at,updated_at)
                VALUES (:ciphertext, :lookup,'本人','確認','本人','ACTIVE',1,1,1,'NOBODY','ANYONE',1,
                  'ja','Asia/Tokyo',0,'PUBLIC',1,0,NOW(),NOW())
                """)
                .setParameter("ciphertext", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .executeUpdate();
        long user = MembershipTestHelper.findUserIdByEmail(em, email);
        customers.saveAndFlush(StripeCustomerEntity.builder().userId(user).stripeCustomerId("cus_initial").defaultPaymentMethod("pm_initial").build());
        em.createNativeQuery("""
                INSERT INTO teams (name,slug,visibility,supporter_enabled,version,member_count,created_at,updated_at)
                VALUES ('初回加入','initial-approval-team','PUBLIC',1,0,0,NOW(),NOW())
                """).executeUpdate();
        long team = ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug='initial-approval-team'").getSingleResult()).longValue();
        MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, team, RoleKind.MEMBER);
        var item = items.saveAndFlush(PaymentItemEntity.builder().teamId(team).name("月会費")
                .type(PaymentItemType.MONTHLY_FEE).amount(BigDecimal.valueOf(3000)).currency("JPY")
                .isRecurring(true).billingInterval(BillingInterval.MONTHLY).build());
        accounts.saveAndFlush(ConnectAccountEntity.builder().scopeKind(ScopeKind.TEAM).scopeId(team)
                .stripeAccountId("acct_initial").onboardingStatus(OnboardingStatus.READY).chargesEnabled(true).payoutsEnabled(true).build());
        when(stripe.createAndConfirmDestinationPaymentIntent(anyLong(), eq("JPY"), eq("cus_initial"), anyLong(),
                eq("acct_initial"), eq(CaptureMethod.AUTOMATIC), eq("pm_initial"), anyString()))
                .thenThrow(new StripePaymentProvider.OffSessionConfirmationException("authentication_required", "test", null));
        mvc.perform(post("/api/v1/payment-items/{id}/subscribe", item.getId())
                .header("Authorization", "Bearer " + tokens.issueAccessToken(user, List.of("USER")))
                .contentType(MediaType.APPLICATION_JSON).content("{\"beneficiaryUserId\":" + user + "}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));
        verifyNoInteractions(stripe);
    }
}
