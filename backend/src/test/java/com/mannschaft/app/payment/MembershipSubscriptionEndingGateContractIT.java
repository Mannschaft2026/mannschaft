package com.mannschaft.app.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.dto.SubscribeRequest;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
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
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261203-1520 AC8・AC9: 期末解約の予約中の契約に対する subscribe（再加入）と resume（スキップ解除）の API 契約テスト。
 *
 * <ul>
 *   <li>AC8: 予約中の契約がある受益者×項目への subscribe は 409 {@code MEMBERSHIP_BILLING_026}
 *       （期末日を文言に含む）。予約のない ACTIVE は従来どおり 409 {@code MEMBERSHIP_BILLING_021}。</li>
 *   <li>AC9: resume の判定順は 404 015（契約不在・所有者でない。両者は完全一致・CMP-261203-2306）→ 404 PAYMENT_001（受益者が非適格。
 *       不在の項目と status・code・message が完全一致）→ 409 NOT_ACTIVE → 409 ENDING_AT_PERIOD_END。</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@MockitoBean(types = {StripePaymentProvider.class})
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("期末解約の予約中ゲート 契約テスト（CMP-261203-1520・AC8/AC9）")
class MembershipSubscriptionEndingGateContractIT extends AbstractMySqlIntegrationTest {

    private static final String ITEM_NOT_FOUND = "PAYMENT_001";
    private static final String NOT_FOUND = "MEMBERSHIP_BILLING_015";
    private static final String NOT_ACTIVE = "MEMBERSHIP_BILLING_016";
    private static final String ALREADY_EXISTS = "MEMBERSHIP_BILLING_021";
    private static final String ENDING_AT_PERIOD_END = "MEMBERSHIP_BILLING_026";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private MembershipSubscriptionRepository membershipSubscriptionRepository;
    @Autowired private StripePaymentProvider stripePaymentProvider;
    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long member;
    private Long leaver;
    private Long outsider;
    private Long recurringItemId;

    @BeforeEach
    void setUp() {
        teamId = insertTeam("ESG チーム");
        member = insertUser("esg-member@example.com");
        leaver = insertUser("esg-leaver@example.com");
        outsider = insertUser("esg-outsider@example.com");
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, leaver, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        recurringItemId = insertRecurringItem("ESG 月会費", teamId);
        em.flush();
        em.clear();
    }

    // ─── AC8 ───

    @Test
    @DisplayName("AC8: 予約中の契約がある受益者の subscribe は 409 MEMBERSHIP_BILLING_026・期末日を文言に含み、課金も起票もしない")
    void AC8_予約中の再加入は409_026() throws Exception {
        newContract(member, member, recurringItemId, MembershipSubscriptionStatus.ACTIVE, true, false);

        MockHttpServletResponse response = subscribe(member, recurringItemId, member);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(409);
        JsonNode error = objectMapper.readTree(response.getContentAsString()).at("/error");
        assertThat(error.at("/code").asText()).isEqualTo(ENDING_AT_PERIOD_END);
        assertThat(error.at("/message").asText()).contains("2026-12-31");
        verifyNoInteractions(stripePaymentProvider);
    }

    @Test
    @DisplayName("AC8: 予約のない ACTIVE は従来どおり 409 MEMBERSHIP_BILLING_021（二重加入）")
    void AC8_予約なしは従来の二重加入() throws Exception {
        newContract(member, member, recurringItemId, MembershipSubscriptionStatus.ACTIVE, false, false);

        MockHttpServletResponse response = subscribe(member, recurringItemId, member);

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(code(response)).isEqualTo(ALREADY_EXISTS);
    }

    // ─── AC9 ───

    @Test
    @DisplayName("AC9-1: 存在しない契約の resume は 404 MEMBERSHIP_BILLING_015")
    void AC9_契約不在は404() throws Exception {
        MockHttpServletResponse response = resume(member, UUID.randomUUID());

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(code(response)).isEqualTo(NOT_FOUND);
    }

    @Test
    @DisplayName("AC9-2: 所有者でない者の resume は不在と完全一致の 404 MEMBERSHIP_BILLING_015（受益者適格より先・CMP-261203-2306）")
    void AC9_所有者でなければ不在と同じ404() throws Exception {
        UUID sub = newContract(member, member, recurringItemId, MembershipSubscriptionStatus.ACTIVE, false, true);

        MockHttpServletResponse response = resume(outsider, sub);
        MockHttpServletResponse absent = resume(outsider, UUID.randomUUID());

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(code(response)).isEqualTo(NOT_FOUND);
        JsonNode r = objectMapper.readTree(response.getContentAsString()).at("/error");
        JsonNode a = objectMapper.readTree(absent.getContentAsString()).at("/error");
        assertThat(absent.getStatus()).isEqualTo(response.getStatus());
        assertThat(r.at("/code").asText()).isEqualTo(a.at("/code").asText());
        assertThat(r.at("/message").asText()).isEqualTo(a.at("/message").asText());
        verifyNoInteractions(stripePaymentProvider);
    }

    @Test
    @DisplayName("AC9-3: 受益者が非適格（所属を失った）なら 404 PAYMENT_001。不在の項目を指す契約と status・code・message が完全一致し、状態の 409 に追い越されない")
    void AC9_非適格は不在と完全一致の404() throws Exception {
        // 払い手＝受益者の leaver は所属を失った。契約は PAST_DUE（状態だけなら 409 になるはず）。
        UUID real = newContract(leaver, leaver, recurringItemId, MembershipSubscriptionStatus.PAST_DUE, false, true);
        UUID absentItem = newContract(leaver, leaver, 999_999_999L, MembershipSubscriptionStatus.ACTIVE, false, true);
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :uid AND scope_id = :sid")
                .setParameter("uid", leaver).setParameter("sid", teamId).executeUpdate();
        em.flush();
        em.clear();

        MockHttpServletResponse concealed = resume(leaver, real);
        MockHttpServletResponse absent = resume(leaver, absentItem);

        assertThat(concealed.getStatus()).isEqualTo(404);
        assertThat(absent.getStatus()).isEqualTo(404);
        JsonNode c = objectMapper.readTree(concealed.getContentAsString());
        JsonNode a = objectMapper.readTree(absent.getContentAsString());
        assertThat(c.at("/error/code").asText()).isEqualTo(ITEM_NOT_FOUND);
        assertThat(a.at("/error/code").asText()).isEqualTo(c.at("/error/code").asText());
        assertThat(a.at("/error/message").asText()).isEqualTo(c.at("/error/message").asText());
        verifyNoInteractions(stripePaymentProvider);
    }

    @Test
    @DisplayName("AC9-4: 適格でも ACTIVE 以外（CANCELLED）は 409 MEMBERSHIP_BILLING_016")
    void AC9_ACTIVE以外は409() throws Exception {
        UUID sub = newContract(member, member, recurringItemId, MembershipSubscriptionStatus.CANCELLED, false, true);

        MockHttpServletResponse response = resume(member, sub);

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(code(response)).isEqualTo(NOT_ACTIVE);
    }

    @Test
    @DisplayName("AC9-5: 期末解約の予約中は（スキップ中でも）409 MEMBERSHIP_BILLING_026。Stripe には触れない")
    void AC9_予約中は409_026() throws Exception {
        UUID sub = newContract(member, member, recurringItemId, MembershipSubscriptionStatus.ACTIVE, true, true);

        MockHttpServletResponse response = resume(member, sub);

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(code(response)).isEqualTo(ENDING_AT_PERIOD_END);
        verifyNoInteractions(stripePaymentProvider);
    }

    @Test
    @DisplayName("AC9-6: 適格・ACTIVE・予約なし・スキップ中なら 200 で再開（pause_collection 解除）する")
    void AC9_正常系は200() throws Exception {
        UUID sub = newContract(member, member, recurringItemId, MembershipSubscriptionStatus.ACTIVE, false, true);

        MockHttpServletResponse response = resume(member, sub);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(response.getContentAsString()).at("/data");
        assertThat(data.at("/skipUntil").isMissingNode() || data.at("/skipUntil").isNull()).isTrue();
        verify(stripePaymentProvider).resumeSubscriptionCollection(anyString(), anyString());
    }

    @Test
    @DisplayName("ALC-6: 期末解約の予約中の skip は resume と同じく 409 MEMBERSHIP_BILLING_026。Stripe には触れない")
    void ALC6_予約中のskipは409_026() throws Exception {
        UUID sub = newContract(member, member, recurringItemId, MembershipSubscriptionStatus.ACTIVE, true, false);

        MockHttpServletResponse response = skip(member, sub);

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(code(response)).isEqualTo(ENDING_AT_PERIOD_END);
        verifyNoInteractions(stripePaymentProvider);
    }

    // ─── 補助 ───

    private MockHttpServletResponse skip(Long actor, UUID subscriptionId) throws Exception {
        setAuthentication(actor);
        return mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/skip", subscriptionId))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse subscribe(Long payer, Long itemId, Long beneficiary) throws Exception {
        setAuthentication(payer);
        return mockMvc.perform(post("/api/v1/payment-items/{itemId}/subscribe", itemId)
                        .header("Idempotency-Key", "esg-subscribe-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SubscribeRequest(beneficiary, null, null))))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse resume(Long actor, UUID subscriptionId) throws Exception {
        setAuthentication(actor);
        return mockMvc.perform(post("/api/v1/membership-subscriptions/{id}/resume", subscriptionId))
                .andReturn().getResponse();
    }

    private String code(MockHttpServletResponse response) throws Exception {
        return objectMapper.readTree(response.getContentAsString()).at("/error/code").asText();
    }

    private void setAuthentication(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private UUID newContract(Long beneficiary, Long payer, Long itemId, MembershipSubscriptionStatus status,
                             boolean cancelAtPeriodEnd, boolean skipping) {
        MembershipSubscriptionEntity entity = MembershipSubscriptionEntity.builder()
                .paymentItemId(itemId)
                .beneficiaryUserId(beneficiary)
                .payerUserId(payer)
                .scopeKind(ScopeKind.TEAM)
                .scopeId(teamId)
                .payeeConnectAccountId(UUID.randomUUID())
                .billingInterval(BillingInterval.MONTHLY)
                .status(status)
                .feePolicyKey("DEFAULT")
                .faceAmount(3_000)
                .currency("JPY")
                .stripeSubscriptionId("sub_esg_" + UUID.randomUUID())
                .currentPeriodStart(LocalDate.of(2026, 12, 1))
                .currentPeriodEnd(LocalDate.of(2026, 12, 31))
                .cancelAtPeriodEnd(cancelAtPeriodEnd)
                .cancelReason(cancelAtPeriodEnd ? MembershipSubscriptionCancelReason.ELIGIBILITY_LOST : null)
                .skipUntil(skipping ? LocalDate.of(2027, 1, 31) : null)
                .build();
        UUID id = membershipSubscriptionRepository.saveAndFlush(entity).getId();
        em.clear();
        return id;
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'ESG', 'テスト', 'ESG テスト', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('t-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private Long insertRecurringItem(String name, Long team) {
        em.createNativeQuery("INSERT INTO payment_items ("
                        + "team_id, organization_id, name, type, amount, currency, "
                        + "is_active, display_order, grace_period_days, is_recurring, created_at, updated_at) "
                        + "VALUES (:tid, NULL, :name, 'MONTHLY_FEE', 1000.00, 'JPY', 1, 0, 0, 1, NOW(), NOW())")
                .setParameter("tid", team).setParameter("name", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM payment_items WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }
}
