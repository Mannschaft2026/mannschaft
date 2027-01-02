package com.mannschaft.app.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.common.security.VerifiedAccessToken;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.mail.outbox.EmailOutboxRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.OnboardingStatus;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.PaymentApprovalValkeyFixture;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261203-2305: 保護者が払う継続課金を、受益者（子）本人が解約・スキップ・再開できてしまう欠陥の契約テスト。
 * 同じ判定点で、無権原（他人の契約）が 403 {@code MEMBERSHIP_BILLING_018} を返し、不在（404 015）と区別できる
 * 存在オラクルになっていた問題（security/01 §3.3.2）も合わせて固定する。
 *
 * <p>マスター裁定（案A）: 契約の操作（解約・スキップ・再開）は<b>払い手本人</b>と<b>受益者の後見保護者</b>だけが行える。
 * 払い手でない受益者本人は、未成年・成人を問わず一切操作できない。無権原は不在と status・{@code error.code}・
 * {@code error.message} が完全一致する 404 {@code MEMBERSHIP_BILLING_015} を返す。</p>
 *
 * <ul>
 *   <li>AC1: 保護者 P 払い・子 C 受益者の ACTIVE 契約に、C から DELETE / skip / resume → 404 015。DB 不変・Stripe 不呼出。</li>
 *   <li>AC2: AC1 の応答が不在 UUID の応答と status・code・message 完全一致。</li>
 *   <li>AC3: 第三者も同じ 404 015。</li>
 *   <li>AC4: 払い手 P・自己払いの成人は通る。払い手ではない承認済みの別の保護者（共同親権）も解約できる（現状維持）。</li>
 *   <li>AC5: 子の退会・適格喪失後も払い手 P は解約できる。</li>
 *   <li>AC6: スコープ ADMIN / DEPUTY_ADMIN、SUPPORTER、他テナント会員、SYSTEM_ADMIN も他人の契約には 404 015。</li>
 *   <li>AC9（BE 側）: 子の「自分の継続課金一覧」に保護者 P が払う契約は出ない（一覧は払い手スコープ）。</li>
 * </ul>
 *
 * <p>CMP-261203-2043: 期末解約は「意図の記録（tx1）→ Stripe → 確定（tx2）」を別トランザクション（REQUIRES_NEW・行ロック）で
 * 行う。テストメソッド全体を 1 トランザクションに包むと、未コミットの契約行を別接続の行ロックが待って自己デッドロックする
 * ため、本テストは<b>非トランザクション</b>で走らせ、準備データは {@link TransactionTemplate} で確定し、名前を一意にして
 * {@code @AfterEach} で片付ける。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@MockitoBean(types = {StripePaymentProvider.class})
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("受益者本人による保護者払い契約の操作禁止・無権原 404 統一 契約テスト（CMP-261203-2305）")
class MembershipSubscriptionBeneficiaryOpsContractIT extends AbstractMySqlIntegrationTest {

    private static final String NOT_FOUND = "MEMBERSHIP_BILLING_015";
    private static final String JTI = "beneficiary-operations-contract";
    private static final String STRIPE_ACCOUNT = "acct_bop";
    private static final String STRIPE_PRICE = "price_bop";
    private static final String STRIPE_CUSTOMER = "cus_bop";
    private static PaymentApprovalValkeyFixture valkey;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private MembershipSubscriptionRepository membershipSubscriptionRepository;
    @Autowired private StripePaymentProvider stripePaymentProvider;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private ConnectAccountRepository connectAccounts;
    @Autowired private EmailOutboxRepository emailOutbox;
    @Autowired private EncryptionService encryption;
    @PersistenceContext private EntityManager em;

    private final List<UUID> createdContracts = new ArrayList<>();
    private final List<Long> createdUsers = new ArrayList<>();
    private final List<Long> createdTeams = new ArrayList<>();
    private final List<Long> createdItems = new ArrayList<>();

    private Long teamId;
    private Long otherTeamId;
    /** 保護者（払い手）。子の承認済み保護者。 */
    private Long parent;
    /** 子（受益者・チーム会員）。 */
    private Long child;
    /** 自己払いの成人会員。 */
    private Long adult;
    /** どの関係もない第三者。 */
    private Long outsider;
    private Long itemA;
    private Long itemB;
    private UUID payeeAccountId;

    @BeforeAll
    static void startValkey() {
        valkey = PaymentApprovalValkeyFixture.start();
    }

    @AfterAll
    static void stopValkey() {
        if (valkey != null) valkey.close();
    }

    @BeforeEach
    void setUp() {
        valkey.installOn(redisTemplate);
        org.mockito.Mockito.reset(stripePaymentProvider);
        transactionTemplate.executeWithoutResult(tx -> {
            teamId = insertTeam("BOP チーム");
            otherTeamId = insertTeam("BOP 他チーム");
            parent = insertUser("bop-parent@example.com");
            child = insertUser("bop-child@example.com");
            adult = insertUser("bop-adult@example.com");
            outsider = insertUser("bop-outsider@example.com");
            em.createNativeQuery("UPDATE users SET email_verified_at = NOW(6) WHERE id IN (:payers)")
                    .setParameter("payers", List.of(parent, adult)).executeUpdate();
            MembershipTestHelper.insertMembership(em, child, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, adult, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            insertGuardianLink(parent, child);
            itemA = insertRecurringItem("BOP 月会費A", teamId);
            itemB = insertRecurringItem("BOP 月会費B", teamId);
            payeeAccountId = connectAccounts.saveAndFlush(ConnectAccountEntity.builder()
                    .scopeKind(ScopeKind.TEAM).scopeId(teamId).stripeAccountId(STRIPE_ACCOUNT)
                    .onboardingStatus(OnboardingStatus.READY).chargesEnabled(true).payoutsEnabled(true).build()).getId();
        });

        when(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(anyString(), anyString()))
                .thenReturn(new StripePaymentProvider.SubscriptionInfo("sub_bop", "active", null));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        List<UUID> notDeleted = new ArrayList<>();
        transactionTemplate.executeWithoutResult(tx -> {
            for (UUID id : createdContracts) {
                // BINARY(16) の列へは UUID を 16 進文字列にして UNHEX で渡す（ドライバの UUID 束縛に依存しない）。
                String hex = id.toString().replace("-", "");
                em.createNativeQuery("DELETE FROM membership_payer_withdrawal_cancellations "
                                + "WHERE subscription_id = UNHEX(:hex)")
                        .setParameter("hex", hex).executeUpdate();
                int deleted = em.createNativeQuery("DELETE FROM membership_subscriptions WHERE id = UNHEX(:hex)")
                        .setParameter("hex", hex).executeUpdate();
                if (deleted != 1) {
                    notDeleted.add(id);
                }
            }
            for (Long id : createdItems) {
                em.createNativeQuery("DELETE FROM membership_approval_attempts WHERE item_id = :id")
                        .setParameter("id", id).executeUpdate();
                em.createNativeQuery("DELETE FROM payment_items WHERE id = :id").setParameter("id", id)
                        .executeUpdate();
            }
            for (Long id : createdUsers) {
                em.createNativeQuery("DELETE FROM parental_consent_links WHERE child_user_id = :id "
                                + "OR parent_user_id = :id")
                        .setParameter("id", id).executeUpdate();
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id").setParameter("id", id)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM memberships WHERE user_id = :id").setParameter("id", id)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM email_outbox WHERE user_id = :id").setParameter("id", id).executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            if (payeeAccountId != null) connectAccounts.deleteById(payeeAccountId);
            for (Long id : createdTeams) {
                em.createNativeQuery("DELETE FROM teams WHERE id = :id").setParameter("id", id).executeUpdate();
            }
        });
        // 片付けの成否はトランザクションの外で確かめる（中で落とすと片付け全体が巻き戻る）。
        assertThat(notDeleted).as("後片付けで消せなかった契約").isEmpty();
    }

    // ─── AC1・AC2 ───

    @Test
    @DisplayName("AC1/AC2: 受益者の子は保護者払いの契約を解約できない — 404 015・不在と完全一致・DB 不変・Stripe 不呼出")
    void AC1_子は解約できない() throws Exception {
        UUID sub = newContract(child, parent, itemA, false);

        MockHttpServletResponse denied = cancel(child, sub);

        assertConcealedAsAbsent(denied, cancel(child, UUID.randomUUID()));
        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getCancelAtPeriodEnd()).isFalse();
        assertThat(after.getCancelReason()).isNull();
        assertThat(after.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
        verifyNoInteractions(stripePaymentProvider);
    }

    @Test
    @DisplayName("AC1/AC2: 受益者の子は保護者払いの契約をスキップできない — 404 015・不在と完全一致・DB 不変・Stripe 不呼出")
    void AC1_子はスキップできない() throws Exception {
        UUID sub = newContract(child, parent, itemA, false);

        MockHttpServletResponse denied = skip(child, sub);

        assertConcealedAsAbsent(denied, skip(child, UUID.randomUUID()));
        assertThat(find(sub).getSkipUntil()).isNull();
        verifyNoInteractions(stripePaymentProvider);
    }

    @Test
    @DisplayName("AC1/AC2: 受益者の子は保護者払いの契約を再開できない — 404 015・不在と完全一致・DB 不変・Stripe 不呼出")
    void AC1_子は再開できない() throws Exception {
        UUID sub = newContract(child, parent, itemA, true);

        MockHttpServletResponse denied = resume(child, sub);

        assertConcealedAsAbsent(denied, resume(child, UUID.randomUUID()));
        assertThat(find(sub).getSkipUntil()).isEqualTo(LocalDate.of(2027, 1, 31));
        verifyNoInteractions(stripePaymentProvider);
    }

    // ─── AC3 ───

    @Test
    @DisplayName("AC3: 第三者は他人の契約を解約・スキップ・再開できない — いずれも不在と完全一致の 404 015")
    void AC3_第三者は404() throws Exception {
        UUID sub = newContract(child, parent, itemA, false);
        UUID skipping = newContract(child, parent, itemB, true);

        assertConcealedAsAbsent(cancel(outsider, sub), cancel(outsider, UUID.randomUUID()));
        assertConcealedAsAbsent(skip(outsider, sub), skip(outsider, UUID.randomUUID()));
        assertConcealedAsAbsent(resume(outsider, skipping), resume(outsider, UUID.randomUUID()));
        verifyNoInteractions(stripePaymentProvider);
    }

    // ─── AC4 ───

    @Test
    @DisplayName("AC4: 払い手の保護者はスキップ→再開→解約できる（200）")
    void AC4_払い手は操作できる() throws Exception {
        UUID sub = newContract(child, parent, itemA, false);

        var skipped = skip(parent, sub);
        assertThat(skipped.getStatus()).as(skipped.getContentAsString()).isEqualTo(200);
        var resumed = resumeApproved(parent, sub);
        assertThat(resumed.getStatus()).as(resumed.getContentAsString()).isEqualTo(200);
        assertThat(find(sub).getSkipUntil()).isNull();
        MockHttpServletResponse cancelled = cancel(parent, sub);
        assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);
        assertThat(find(sub).getCancelAtPeriodEnd()).isTrue();
    }

    @Test
    @DisplayName("AC4: 自己払いの成人はスキップ→再開→解約できる（200）")
    void AC4_自己払いの成人は操作できる() throws Exception {
        UUID sub = newContract(adult, adult, itemA, false);

        var skipped = skip(adult, sub);
        assertThat(skipped.getStatus()).as(skipped.getContentAsString()).isEqualTo(200);
        var resumed = resumeApproved(adult, sub);
        assertThat(resumed.getStatus()).as(resumed.getContentAsString()).isEqualTo(200);
        assertThat(find(sub).getSkipUntil()).isNull();
        assertThat(cancel(adult, sub).getStatus()).isEqualTo(200);
        assertThat(find(sub).getCancelAtPeriodEnd()).isTrue();
    }

    @Test
    @DisplayName("AC4: 払い手の状態不整合は従来どおり状態の 409（認可は通過している）")
    void AC4_払い手は状態409まで進む() throws Exception {
        UUID sub = newContract(child, parent, itemA, false);

        MockHttpServletResponse response = prepareResume(parent, sub);

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(code(response)).isEqualTo("MEMBERSHIP_BILLING_022");
    }

    @Test
    @DisplayName("AC4（共同親権・現状維持）: 払い手ではない承認済みの別の保護者も解約できる（実 DB の保護者リンクで判定・200）")
    void AC4_払い手でない承認済み保護者は解約できる() throws Exception {
        Long coGuardian = transactionTemplate.execute(tx -> {
            Long id = insertUser("bop-coguardian@example.com");
            insertGuardianLink(id, child);
            return id;
        });
        UUID sub = newContract(child, parent, itemA, false);

        MockHttpServletResponse response = cancel(coGuardian, sub);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        MembershipSubscriptionEntity after = find(sub);
        assertThat(after.getCancelAtPeriodEnd()).isTrue();
        assertThat(after.getPayerUserId()).isEqualTo(parent);
    }

    // ─── AC5 ───

    @Test
    @DisplayName("AC5: 子が所属を失い退会した後も、払い手の保護者は契約を解約できる（200）")
    void AC5_子の退会後も払い手は解約できる() throws Exception {
        UUID sub = newContract(child, parent, itemA, false);
        transactionTemplate.executeWithoutResult(tx -> {
            em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :uid AND scope_id = :sid")
                    .setParameter("uid", child).setParameter("sid", teamId).executeUpdate();
            em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :uid")
                    .setParameter("uid", child).executeUpdate();
        });

        MockHttpServletResponse response = cancel(parent, sub);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        assertThat(find(sub).getCancelAtPeriodEnd()).isTrue();
    }

    // ─── AC6 ───

    @Test
    @DisplayName("AC6: スコープ ADMIN・DEPUTY_ADMIN・SUPPORTER・他テナント会員・SYSTEM_ADMIN は他人の契約に 404 015")
    void AC6_ロール横断で他人の契約は404() throws Exception {
        List<Long> actors = transactionTemplate.execute(tx -> {
            Long admin = insertUser("bop-admin@example.com");
            Long deputy = insertUser("bop-deputy@example.com");
            Long supporter = insertUser("bop-supporter@example.com");
            Long otherTenant = insertUser("bop-other@example.com");
            Long sysAdmin = insertUser("bop-sysadmin@example.com");
            MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamId, null);
            MembershipTestHelper.insertMembership(em, deputy, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", teamId, null);
            MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
            MembershipTestHelper.insertMembership(em, otherTenant, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, sysAdmin, "SYSTEM_ADMIN", null, null);
            return List.of(admin, deputy, supporter, otherTenant, sysAdmin);
        });
        UUID sub = newContract(child, parent, itemA, false);
        UUID skipping = newContract(child, parent, itemB, true);

        for (Long actor : actors) {
            assertConcealedAsAbsent(cancel(actor, sub), cancel(actor, UUID.randomUUID()));
            assertConcealedAsAbsent(skip(actor, sub), skip(actor, UUID.randomUUID()));
            assertConcealedAsAbsent(resume(actor, skipping), resume(actor, UUID.randomUUID()));
        }
        assertThat(find(sub).getCancelAtPeriodEnd()).isFalse();
        assertThat(find(sub).getSkipUntil()).isNull();
        assertThat(find(skipping).getSkipUntil()).isEqualTo(LocalDate.of(2027, 1, 31));
        verifyNoInteractions(stripePaymentProvider);
    }

    // ─── AC9（BE 側） ───

    @Test
    @DisplayName("AC9: 子の継続課金一覧に保護者が払う契約は出ず、保護者の一覧には出る（一覧は払い手スコープ）")
    void AC9_子の一覧に保護者払いの契約は出ない() throws Exception {
        UUID sub = newContract(child, parent, itemA, false);

        setAuthentication(child);
        MockHttpServletResponse childList = mockMvc.perform(get("/api/v1/me/membership-subscriptions"))
                .andReturn().getResponse();
        setAuthentication(parent);
        MockHttpServletResponse parentList = mockMvc.perform(get("/api/v1/me/membership-subscriptions"))
                .andReturn().getResponse();

        assertThat(childList.getStatus()).isEqualTo(200);
        assertThat(parentList.getStatus()).isEqualTo(200);
        assertThat(childList.getContentAsString()).doesNotContain(sub.toString());
        assertThat(parentList.getContentAsString()).contains(sub.toString());
    }

    // ─── 補助 ───

    /** 拒否の応答が 404 015 で、不在の応答と status・error.code・error.message が完全一致すること。 */
    private void assertConcealedAsAbsent(MockHttpServletResponse denied, MockHttpServletResponse absent)
            throws Exception {
        assertThat(denied.getStatus()).as(denied.getContentAsString()).isEqualTo(404);
        assertThat(absent.getStatus()).isEqualTo(404);
        JsonNode d = objectMapper.readTree(denied.getContentAsString()).at("/error");
        JsonNode a = objectMapper.readTree(absent.getContentAsString()).at("/error");
        assertThat(d.at("/code").asText()).isEqualTo(NOT_FOUND);
        assertThat(d.at("/code").asText()).isEqualTo(a.at("/code").asText());
        assertThat(d.at("/message").asText()).isNotBlank().isEqualTo(a.at("/message").asText());
    }

    private MockHttpServletResponse cancel(Long actor, UUID subscriptionId) throws Exception {
        setAuthentication(actor);
        return mockMvc.perform(delete("/api/v1/membership-subscriptions/{id}", subscriptionId))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse skip(Long actor, UUID subscriptionId) throws Exception {
        setAuthentication(actor);
        return mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/skip", subscriptionId))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse resume(Long actor, UUID subscriptionId) throws Exception {
        setAuthentication(actor);
        return mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/resume", subscriptionId)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(actor)))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse prepareResume(Long actor, UUID subscriptionId) throws Exception {
        setAuthentication(actor);
        return mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/resume/approvals/prepare", subscriptionId)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(actor)))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse resumeApproved(Long actor, UUID subscriptionId) throws Exception {
        var subscription = find(subscriptionId);
        String stripeId = subscription.getStripeSubscriptionId();
        long resumesAt = subscription.getSkipUntil().atStartOfDay(UserZoneLocalDateTimeParser.SERVER_ZONE).toEpochSecond();
        when(stripePaymentProvider.retrieveMembershipResumeSnapshot(stripeId))
                .thenReturn(new StripePaymentProvider.MembershipResumeSnapshot(
                        stripeId, STRIPE_CUSTOMER, "active", false, "pm_bop", STRIPE_ACCOUNT, "void", resumesAt,
                        Instant.now().plusSeconds(86400).getEpochSecond(), 3000, "JPY",
                        List.of(new StripePaymentProvider.MembershipRecurringItem(
                                "si_bop", STRIPE_PRICE, 1, 3000, "JPY", "month", 1))));
        var prepared = prepareResume(actor, subscriptionId);
        assertThat(prepared.getStatus()).as(prepared.getContentAsString()).isEqualTo(200);
        UUID approvalId = UUID.fromString(objectMapper.readTree(prepared.getContentAsString())
                .at("/data/transactionId").asText());
        String approval = objectMapper.writeValueAsString(Map.of("transactionId", approvalId));
        mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/resume/approvals/email/send", subscriptionId)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(actor))
                        .contentType(MediaType.APPLICATION_JSON).content(approval))
                .andExpect(status().isOk());

        var message = emailOutbox.findAll().stream()
                .filter(row -> actor.equals(row.getUserId()) && "MFA_EMAIL_OTP".equals(row.getTemplateKind()))
                .max(Comparator.comparing(row -> row.getCreatedAt())).orElseThrow();
        JsonNode otp = objectMapper.readTree(encryption.decryptBytes(message.getPayloadJson()));
        assertThat(otp.path("purpose").asText()).isEqualTo("PAYMENT_APPROVAL");
        String verification = objectMapper.writeValueAsString(Map.of("transactionId", approvalId,
                "code", otp.path("code").asText()));
        mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/resume/approvals/email/verify", subscriptionId)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(actor))
                        .contentType(MediaType.APPLICATION_JSON).content(verification))
                .andExpect(status().isOk());
        return mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/resume", subscriptionId)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(actor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(approval))
                .andReturn().getResponse();
    }

    private VerifiedAccessToken verifiedAccess(Long userId) {
        return new VerifiedAccessToken(userId, JTI, Long.MAX_VALUE);
    }

    private String code(MockHttpServletResponse response) throws Exception {
        return objectMapper.readTree(response.getContentAsString()).at("/error/code").asText();
    }

    private MembershipSubscriptionEntity find(UUID id) {
        return membershipSubscriptionRepository.findById(id).orElseThrow();
    }

    private void setAuthentication(Long userId) {
        var authentication = new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of());
        authentication.setDetails(Map.of("jti", JTI));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private UUID newContract(Long beneficiary, Long payer, Long itemId, boolean skipping) {
        MembershipSubscriptionEntity entity = MembershipSubscriptionEntity.builder()
                .paymentItemId(itemId)
                .beneficiaryUserId(beneficiary)
                .payerUserId(payer)
                .scopeKind(ScopeKind.TEAM)
                .scopeId(teamId)
                .payeeConnectAccountId(payeeAccountId)
                .billingInterval(BillingInterval.MONTHLY)
                .status(MembershipSubscriptionStatus.ACTIVE)
                .feePolicyKey("DEFAULT")
                .faceAmount(3_000)
                .currency("JPY")
                .stripeSubscriptionId("sub_bop_" + UUID.randomUUID())
                .stripeCustomerId(STRIPE_CUSTOMER)
                .stripePriceId(STRIPE_PRICE)
                .currentPeriodStart(LocalDate.of(2026, 12, 1))
                .currentPeriodEnd(LocalDate.of(2026, 12, 31))
                .cancelAtPeriodEnd(false)
                .skipUntil(skipping ? LocalDate.of(2027, 1, 31) : null)
                .build();
        UUID id = membershipSubscriptionRepository.saveAndFlush(entity).getId();
        createdContracts.add(id);
        return id;
    }

    private void insertGuardianLink(Long parentUserId, Long childUserId) {
        em.createNativeQuery("INSERT INTO parental_consent_links "
                        + "(id, child_user_id, parent_user_id, parent_email, token_hash, status, expires_at, approved_at, "
                        + "created_at, updated_at) "
                        + "VALUES (UNHEX(REPLACE(UUID(),'-','')), :child, :parent, 'guardian@example.com', "
                        + "CONCAT(REPLACE(UUID(),'-',''), REPLACE(UUID(),'-','')), 'APPROVED', "
                        + "DATE_ADD(NOW(), INTERVAL 30 DAY), NOW(), NOW(), NOW())")
                .setParameter("child", childUserId).setParameter("parent", parentUserId).executeUpdate();
    }

    private Long insertUser(String baseEmail) {
        String email = baseEmail.replace("@", "-" + System.nanoTime() + "@");
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'BOP', 'テスト', 'BOP テスト', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        Long id = MembershipTestHelper.findUserIdByEmail(em, email);
        createdUsers.add(id);
        return id;
    }

    private Long insertTeam(String baseName) {
        String name = baseName + "-" + System.nanoTime();
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('t-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        Long id = ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
        createdTeams.add(id);
        return id;
    }

    private Long insertRecurringItem(String baseName, Long team) {
        String name = baseName + "-" + System.nanoTime();
        em.createNativeQuery("INSERT INTO payment_items ("
                        + "team_id, organization_id, name, type, amount, currency, "
                        + "is_active, display_order, grace_period_days, is_recurring, created_at, updated_at) "
                        + "VALUES (:tid, NULL, :name, 'MONTHLY_FEE', 1000.00, 'JPY', 1, 0, 0, 1, NOW(), NOW())")
                .setParameter("tid", team).setParameter("name", name).executeUpdate();
        Long id = ((Number) em.createNativeQuery("SELECT id FROM payment_items WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
        createdItems.add(id);
        return id;
    }
}
