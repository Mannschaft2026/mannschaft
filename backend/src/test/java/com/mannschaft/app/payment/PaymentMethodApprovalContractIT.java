package com.mannschaft.app.payment;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.OnboardingStatus;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.entity.MembershipCardSetupEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.entity.StripeCustomerEntity;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.repository.MembershipCardSetupRepository;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.CaptureMethod;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** CMP-261215-0852: カード登録・継続課金を行うAPIの本人確認境界（AC-03、AC-04、AC-08、AC-10）。 */
class PaymentMethodApprovalContractIT extends AbstractMySqlIntegrationTest {
    private static final String CUSTOMER = "cus_membership_approval_fixture";
    private static final String ORIGINAL_METHOD = "pm_membership_original";
    private static final String EMAIL = "membership-approval-contract@example.com";

    @Autowired private MockMvc mvc;
    @Autowired private AuthTokenService accessTokens;
    @Autowired private StripeCustomerRepository customers;
    @Autowired private PaymentItemRepository items;
    @Autowired private MembershipSubscriptionRepository subscriptions;
    @Autowired private MembershipCardSetupRepository cardSetups;
    @Autowired private ConnectAccountRepository connectAccounts;
    @PersistenceContext private EntityManager em;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate fixtures;
    @MockitoBean private StripePaymentProvider stripe;

    private Long actor;
    private String authorization;
    private Long teamId;
    private Long itemId;

    @BeforeEach
    void setUp() {
        fixtures.executeWithoutResult(ignored -> createUser());
        customers.saveAndFlush(StripeCustomerEntity.builder()
                .userId(actor).stripeCustomerId(CUSTOMER).defaultPaymentMethod(ORIGINAL_METHOD).build());
        authorization = "Bearer " + accessTokens.issueAccessToken(actor, List.of("USER"));
    }

    private void createUser() {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, EMAIL);
        em.createNativeQuery("""
                INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status,
                    is_searchable, handle_searchable, contact_approval_required,
                    online_visibility, dm_receive_from, encryption_key_version,
                    locale, timezone, reporting_restricted, follow_list_visibility,
                    care_notification_enabled, offline_only, created_at, updated_at)
                VALUES (:ciphertext, :lookup, '本人', '確認', '本人 確認', 'ACTIVE',
                    1, 1, 1, 'NOBODY', 'ANYONE', 1,
                    'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())
                """)
                .setParameter("ciphertext", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .executeUpdate();
        actor = MembershipTestHelper.findUserIdByEmail(em, EMAIL);
    }

    @AfterEach
    void cleanFixtures() {
        if (actor == null) return;
        jdbc.update("DELETE FROM membership_card_setups WHERE user_id = ?", actor);
        jdbc.update("DELETE FROM stripe_customers WHERE user_id = ?", actor);
        if (itemId != null) {
            jdbc.update("DELETE FROM membership_subscriptions WHERE payment_item_id = ?", itemId);
            items.deleteById(itemId);
        }
        if (teamId != null) {
            jdbc.update("DELETE FROM connect_accounts WHERE scope_kind = 'TEAM' AND scope_id = ?", teamId);
            jdbc.update("DELETE FROM memberships WHERE scope_type = 'TEAM' AND scope_id = ? AND user_id = ?", teamId, actor);
            jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
        }
        jdbc.update("DELETE FROM users WHERE id = ?", actor);
    }

    @Test
    @DisplayName("本人確認なしではSetupIntentを発行しない")
    void rejectsUnapprovedSetup() throws Exception {
        when(stripe.createSetupIntent(CUSTOMER)).thenReturn(new StripePaymentProvider.SetupIntentInfo(
                "seti_membership_fixture", "setup_fixture_secret", "requires_payment_method"));

        mvc.perform(post("/api/v1/me/payment-methods/setup-intent").header("Authorization", authorization))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));

        verifyNoInteractions(stripe);
    }

    @Test
    @DisplayName("本人が承認を経ずに既定カードを更新する要求を拒否する")
    void rejectsUnapprovedDefaultMethodChange() throws Exception {
        mvc.perform(post("/api/v1/me/payment-methods/confirm").header("Authorization", authorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"paymentMethodId":"pm_membership_other"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));

        verifyNoInteractions(stripe);
        assertThat(customers.findByUserId(actor).orElseThrow().getDefaultPaymentMethod())
                .isEqualTo(ORIGINAL_METHOD);
    }

    @Test
    @DisplayName("同じセッションでStripeが確認したカードだけを既定にし、再送では更新し直さない")
    void confirmsOnlyTheVerifiedStripeCard() throws Exception {
        UUID approval = approvedCardSetup();
        String confirmed = "pm_membership_confirmed";
        when(stripe.inspectMembershipSetupIntent("seti_membership_fixture"))
                .thenReturn(new StripePaymentProvider.CompletedSetupIntent(CUSTOMER, confirmed, "succeeded"));

        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/api/v1/me/payment-methods/confirm").header("Authorization", authorization)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"setupIntentId":"seti_membership_fixture","paymentMethodId":"pm_ignored"}
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.defaultPaymentMethod").value(confirmed));
        }

        verify(stripe).inspectMembershipSetupIntent("seti_membership_fixture");
        verify(stripe).setApprovedMembershipDefault(CUSTOMER, confirmed, "membership-card-default-" + approval);
        assertThat(customers.findByUserId(actor).orElseThrow().getDefaultPaymentMethod()).isEqualTo(confirmed);
    }

    @Test
    @DisplayName("登録の本人確認に使ったトークンと異なる場合は既定カードを更新しない")
    void rejectsConfirmationFromAnotherSession() throws Exception {
        approvedCardSetup();
        String differentAuthorization = "Bearer " + accessTokens.issueAccessToken(actor, List.of("USER"));

        mvc.perform(post("/api/v1/me/payment-methods/confirm").header("Authorization", differentAuthorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"setupIntentId":"seti_membership_fixture"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));

        verifyNoInteractions(stripe);
    }

    @Test
    @DisplayName("再認証のないスキップ解除では継続課金を再開しない")
    void rejectsUnapprovedSubscriptionResume() throws Exception {
        PaymentItemEntity item = recurringItem();
        LocalDate skipUntil = LocalDate.of(2040, 2, 1);
        UUID id = subscriptions.saveAndFlush(MembershipSubscriptionEntity.builder()
                .paymentItemId(item.getId()).beneficiaryUserId(actor).payerUserId(actor)
                .scopeKind(ScopeKind.TEAM).scopeId(item.getTeamId())
                .payeeConnectAccountId(UUID.randomUUID())
                .billingInterval(BillingInterval.MONTHLY).status(MembershipSubscriptionStatus.ACTIVE)
                .feePolicyKey("DEFAULT").faceAmount(3_000).currency("JPY")
                .stripeSubscriptionId("sub_membership_approval_fixture")
                .currentPeriodStart(skipUntil.minusMonths(2)).currentPeriodEnd(skipUntil.minusMonths(1))
                .cancelAtPeriodEnd(false).skipUntil(skipUntil).build()).getId();

        mvc.perform(post("/api/v1/membership-subscriptions/{id}/resume", id)
                        .header("Authorization", authorization))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));

        verifyNoInteractions(stripe);
        assertThat(subscriptions.findById(id).orElseThrow().getSkipUntil()).isEqualTo(skipUntil);
    }

    @Test
    @DisplayName("再認証のない継続加入では保存カードへの初回請求を行わない")
    void rejectsUnapprovedSubscriptionStart() throws Exception {
        PaymentItemEntity item = recurringItem();
        String stripeAccount = "acct_membership_approval";
        connectAccounts.saveAndFlush(ConnectAccountEntity.builder()
                .scopeKind(ScopeKind.TEAM).scopeId(item.getTeamId()).stripeAccountId(stripeAccount)
                .onboardingStatus(OnboardingStatus.READY).chargesEnabled(true).payoutsEnabled(true).build());
        when(stripe.createAndConfirmDestinationPaymentIntent(anyLong(), eq("JPY"), eq(CUSTOMER),
                anyLong(), eq(stripeAccount), eq(CaptureMethod.AUTOMATIC), eq(ORIGINAL_METHOD), anyString()))
                .thenThrow(new StripePaymentProvider.OffSessionConfirmationException(
                        "authentication_required", "試験用カード追加認証", null));

        mvc.perform(post("/api/v1/payment-items/{itemId}/subscribe", item.getId())
                        .header("Authorization", authorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"beneficiaryUserId\":" + actor + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));

        verifyNoInteractions(stripe);
    }

    @Test
    @DisplayName("未認証のカード登録をセキュリティフィルターが拒否する")
    void rejectsAnonymousSetup() throws Exception {
        mvc.perform(post("/api/v1/me/payment-methods/setup-intent"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(stripe);
    }

    private PaymentItemEntity recurringItem() {
        return fixtures.execute(ignored -> createRecurringItem());
    }

    private PaymentItemEntity createRecurringItem() {
        em.createNativeQuery("""
                INSERT INTO teams (name, slug, visibility, supporter_enabled, version, member_count,
                    created_at, updated_at)
                VALUES ('再認証試験', 'membership-approval-team', 'PUBLIC', 1, 0, 0, NOW(), NOW())
                """).executeUpdate();
        teamId = ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = 'membership-approval-team'")
                .getSingleResult()).longValue();
        MembershipTestHelper.insertMembership(em, actor, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        var item = items.saveAndFlush(PaymentItemEntity.builder()
                .teamId(teamId).name("月会費").type(PaymentItemType.MONTHLY_FEE)
                .amount(BigDecimal.valueOf(3_000)).currency("JPY")
                .isRecurring(true).billingInterval(BillingInterval.MONTHLY).build());
        itemId = item.getId();
        return item;
    }

    private UUID approvedCardSetup() {
        UUID id = UUID.randomUUID();
        String jti = accessTokens.parseAccessToken(authorization.substring("Bearer ".length())).getId();
        var setup = new MembershipCardSetupEntity(id, actor, SessionHashUtil.hash(jti),
                CUSTOMER, ORIGINAL_METHOD, Instant.now().plusSeconds(600));
        setup.recordSetup(customers.findByUserId(actor).orElseThrow(), "seti_membership_fixture");
        cardSetups.saveAndFlush(setup);
        return id;
    }
}
