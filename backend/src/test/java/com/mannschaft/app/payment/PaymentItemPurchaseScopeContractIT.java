package com.mannschaft.app.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.dto.BulkCheckoutRequest;
import com.mannschaft.app.payment.dto.MembershipCheckoutRequest;
import com.mannschaft.app.payment.dto.SubscribeRequest;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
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

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261202-0850（P1 認可漏れ）: 会費の加入（subscribe）・単発決済（checkout）・まとめ払い・項目取得（GET）が
 * <b>「項目のスコープ（TEAM/ORGANIZATION）に所属する受益者」</b>に限られることの API 契約テスト（fail-closed）。
 *
 * <p>受益者非適格は 404 {@code PAYMENT_001}（不在 ID と status・code・message 完全一致・存在オラクルを作らない）。
 * 払い手の権原欠落（403 {@code MEMBERSHIP_BILLING_001}）とは別段で、権原検証が先に評価される。</p>
 *
 * <p><b>Stripe 非依存</b>: 受益者適格を通過した経路は受領 Connect 口座が未登録のため
 * {@code ONBOARDING_NOT_READY}（{@code PAYMENT_C030} / 409）で停止する。これを「認可（権原＋所属）は通った」
 * 証跡とする（金型 {@link PaymentMoneyScopeContractIT}）。201 の成功応答自体は単体テスト側で検証する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@MockitoBean(types = {StripePaymentProvider.class})
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("会費の購入・取得 受益者スコープ契約テスト（CMP-261202-0850）")
class PaymentItemPurchaseScopeContractIT extends AbstractMySqlIntegrationTest {

    private static final String ITEM_NOT_FOUND = "PAYMENT_001";
    private static final String PAYER_NOT_AUTHORIZED = "MEMBERSHIP_BILLING_001";
    /** 認可（権原＋所属）を通過した証跡（受領口座未登録 409）。 */
    private static final String ONBOARDING_NOT_READY = "PAYMENT_C030";
    private static final long ABSENT_ITEM_ID = 999_999_999L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private MemberPaymentRepository memberPaymentRepository;
    @Autowired private MembershipSubscriptionRepository membershipSubscriptionRepository;
    @Autowired private StripePaymentProvider stripePaymentProvider;
    @Autowired private com.mannschaft.app.payment.connect.ConnectAccountRepository connectAccountRepository;
    @Autowired private com.mannschaft.app.payment.repository.StripeCustomerRepository stripeCustomerRepository;
    @PersistenceContext private EntityManager em;
    @Autowired private org.springframework.transaction.PlatformTransactionManager transactionManager;

    private Long teamAId;
    private Long teamBId;
    private Long orgId;
    private Long descendantTeamId;

    private Long memberA;
    private Long memberB;
    private Long outsider;
    private Long supporterA;
    private Long withdrawnA;
    private Long guardianOfMember;
    private Long guardianOfOutsider;
    private Long childMemberOfA;
    private Long childOutsider;
    private Long orgMember;
    private Long descendantMember;

    private Long oneTimeItemId;
    private Long recurringItemId;
    private Long orgItemId;
    private Long otherTenantOneTimeItemId;
    private Long otherTenantRecurringItemId;

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("PIPS チームA");
        teamBId = insertTeam("PIPS チームB");
        orgId = insertOrganization("PIPS 組織");
        descendantTeamId = insertTeam("PIPS 配下チーム");
        insertTeamOrgMembership(descendantTeamId, orgId);

        memberA = insertUser("pips-member-a@example.com");
        memberB = insertUser("pips-member-b@example.com");
        outsider = insertUser("pips-outsider@example.com");
        supporterA = insertUser("pips-supporter-a@example.com");
        withdrawnA = insertUser("pips-withdrawn-a@example.com");
        guardianOfMember = insertUser("pips-guardian-1@example.com");
        guardianOfOutsider = insertUser("pips-guardian-2@example.com");
        childMemberOfA = insertUser("pips-child-member@example.com");
        childOutsider = insertUser("pips-child-outsider@example.com");
        orgMember = insertUser("pips-org-member@example.com");
        descendantMember = insertUser("pips-desc-member@example.com");

        MembershipTestHelper.insertMembership(em, memberA, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberB, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, supporterA, ScopeType.TEAM, teamAId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, withdrawnA, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :uid AND scope_id = :sid")
                .setParameter("uid", withdrawnA).setParameter("sid", teamAId).executeUpdate();
        MembershipTestHelper.insertMembership(em, childMemberOfA, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, orgMember, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, descendantMember, ScopeType.TEAM, descendantTeamId, RoleKind.MEMBER);
        // 所属は memberships のみで表現する（V60.010 以降 user_roles に MEMBER/SUPPORTER は存在しない）。
        // 配下チーム MEMBER の判定（isInOrgDistributionAudience）も memberships を引く。

        insertGuardianLink(guardianOfMember, childMemberOfA);
        insertGuardianLink(guardianOfOutsider, childOutsider);

        oneTimeItemId = insertPaymentItem("PIPS 年会費", teamAId, null, "ANNUAL_FEE", false);
        recurringItemId = insertPaymentItem("PIPS 月会費", teamAId, null, "MONTHLY_FEE", true);
        orgItemId = insertPaymentItem("PIPS 組織年会費", null, orgId, "ANNUAL_FEE", false);
        otherTenantOneTimeItemId = insertPaymentItem("PIPS 他テナント年会費", teamBId, null, "ANNUAL_FEE", false);
        otherTenantRecurringItemId = insertPaymentItem("PIPS 他テナント月会費", teamBId, null, "MONTHLY_FEE", true);

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // POST /payment-items/{id}/checkout
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("単発 checkout")
    class Checkout {

        @Test
        @DisplayName("[AC1] 所属 MEMBER 本人払いは認可を通過する（受領口座未登録の 409 まで進む）")
        void 所属本人は通過() throws Exception {
            checkout(memberA, oneTimeItemId, memberA).expectConflict(ONBOARDING_NOT_READY);
        }

        @Test
        @DisplayName("[AC2] 非所属の保護者が所属の子の分を払うのは通過する（GUARDIAN）")
        void 非所属保護者は子が所属なら通過() throws Exception {
            checkout(guardianOfMember, oneTimeItemId, childMemberOfA).expectConflict(ONBOARDING_NOT_READY);
        }

        @Test
        @DisplayName("[AC3] 非所属本人は 404 PAYMENT_001・支払い記録ゼロ・Stripe 未呼出")
        void 非所属本人は404() throws Exception {
            checkout(outsider, oneTimeItemId, outsider).expectNotFound();

            em.flush();
            assertThat(memberPaymentRepository.findByPaymentItemId(oneTimeItemId)).isEmpty();
            verifyNoInteractions(stripePaymentProvider);
        }

        @Test
        @DisplayName("[AC4] 権原のない他人を受益者にすると 403 MEMBERSHIP_BILLING_001（所属の有無より権原が先）")
        void 権原なき他人は403() throws Exception {
            checkout(memberA, oneTimeItemId, childMemberOfA).expectForbidden(PAYER_NOT_AUTHORIZED);
        }

        @Test
        @DisplayName("[AC5] 保護者あり・子が非所属なら 404")
        void 子が非所属なら404() throws Exception {
            checkout(guardianOfOutsider, oneTimeItemId, childOutsider).expectNotFound();
            em.flush();
            assertThat(memberPaymentRepository.findByPaymentItemId(oneTimeItemId)).isEmpty();
        }

        @Test
        @DisplayName("[AC6] 他チームの所属者は 404（越境）")
        void 他チーム所属者は404() throws Exception {
            checkout(memberB, oneTimeItemId, memberB).expectNotFound();
        }

        @Test
        @DisplayName("[AC6] 組織項目: 組織の直接 MEMBER と配下チーム MEMBER は通過し、非所属は 404")
        void 組織スコープ() throws Exception {
            checkout(orgMember, orgItemId, orgMember).expectConflict(ONBOARDING_NOT_READY);
            checkout(descendantMember, orgItemId, descendantMember).expectConflict(ONBOARDING_NOT_READY);
            checkout(outsider, orgItemId, outsider).expectNotFound();
            checkout(memberA, orgItemId, memberA).expectNotFound();
        }

        @Test
        @DisplayName("[AC7] 会員のみ ON（既定）の純 SUPPORTER は 404、OFF にすれば通過、退会済みは 404")
        void サポーターと退会済み() throws Exception {
            checkout(supporterA, oneTimeItemId, supporterA).expectNotFound();
            checkout(withdrawnA, oneTimeItemId, withdrawnA).expectNotFound();

            em.createNativeQuery("INSERT INTO payment_beneficiary_settings "
                            + "(id, team_id, organization_id, beneficiary_member_only, created_at, updated_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), :tid, NULL, 0, NOW(6), NOW(6))")
                    .setParameter("tid", teamAId).executeUpdate();
            em.flush();
            em.clear();

            checkout(supporterA, oneTimeItemId, supporterA).expectConflict(ONBOARDING_NOT_READY);
            checkout(withdrawnA, oneTimeItemId, withdrawnA).expectNotFound();
        }

        @Test
        @DisplayName("[AC8] 越境 ID への応答は不在 ID への応答と status・code・message が完全一致する")
        void 越境と不在は完全一致() throws Exception {
            MockHttpServletResponse concealed = checkout(outsider, oneTimeItemId, outsider).response;
            MockHttpServletResponse absent = checkout(outsider, ABSENT_ITEM_ID, outsider).response;

            assertSameEnvelope(concealed, absent, 404, ITEM_NOT_FOUND);
        }

        @Test
        @DisplayName("[AC8] 権原なし×不在ID と 権原なし×実在の他テナントID は 403 MEMBERSHIP_BILLING_001 で完全一致（項目の存否を漏らさない）")
        void 権原なしは項目の存否によらず同一応答() throws Exception {
            // outsider が memberA（権原なし）を受益者にする。項目が不在でも実在（他テナント）でも 403。
            MockHttpServletResponse absent = checkout(outsider, ABSENT_ITEM_ID, memberA).response;
            MockHttpServletResponse real = checkout(outsider, otherTenantOneTimeItemId, memberA).response;

            assertSameEnvelope(real, absent, 403, PAYER_NOT_AUTHORIZED);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // POST /payment-items/{id}/subscribe
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("継続課金 subscribe")
    class Subscribe {

        @Test
        @DisplayName("[AC1][AC2] 所属本人・所属の子の保護者は通過する（受領口座未登録の 409 まで進む）")
        void 所属者は通過() throws Exception {
            subscribe(memberA, recurringItemId, memberA).expectConflict(ONBOARDING_NOT_READY);
            subscribe(guardianOfMember, recurringItemId, childMemberOfA).expectConflict(ONBOARDING_NOT_READY);
        }

        @Test
        @DisplayName("[AC3] 非所属本人は 404 PAYMENT_001・継続課金の起票ゼロ・Stripe 未呼出")
        void 非所属本人は404() throws Exception {
            long before = membershipSubscriptionRepository.count();

            subscribe(outsider, recurringItemId, outsider).expectNotFound();

            em.flush();
            assertThat(membershipSubscriptionRepository.count()).isEqualTo(before);
            verifyNoInteractions(stripePaymentProvider);
        }

        @Test
        @DisplayName("[AC4] 権原のない他人を受益者にすると 403 MEMBERSHIP_BILLING_001")
        void 権原なき他人は403() throws Exception {
            subscribe(memberA, recurringItemId, childMemberOfA).expectForbidden(PAYER_NOT_AUTHORIZED);
        }

        @Test
        @DisplayName("[AC5][AC6][AC7] 子が非所属・他チーム・純 SUPPORTER・退会済みはいずれも 404")
        void 非適格は404() throws Exception {
            subscribe(guardianOfOutsider, recurringItemId, childOutsider).expectNotFound();
            subscribe(memberB, recurringItemId, memberB).expectNotFound();
            subscribe(supporterA, recurringItemId, supporterA).expectNotFound();
            subscribe(withdrawnA, recurringItemId, withdrawnA).expectNotFound();
        }

        @Test
        @DisplayName("[AC8] 越境 ID への応答は不在 ID への応答と status・code・message が完全一致する")
        void 越境と不在は完全一致() throws Exception {
            MockHttpServletResponse concealed = subscribe(outsider, recurringItemId, outsider).response;
            MockHttpServletResponse absent = subscribe(outsider, ABSENT_ITEM_ID, outsider).response;

            assertSameEnvelope(concealed, absent, 404, ITEM_NOT_FOUND);
        }

        @Test
        @DisplayName("[AC8] 権原なし×不在ID と 権原なし×実在の他テナントID は 403 MEMBERSHIP_BILLING_001 で完全一致（項目の存否を漏らさない）")
        void 権原なしは項目の存否によらず同一応答() throws Exception {
            MockHttpServletResponse absent = subscribe(outsider, ABSENT_ITEM_ID, memberA).response;
            MockHttpServletResponse real = subscribe(outsider, otherTenantRecurringItemId, memberA).response;

            assertSameEnvelope(real, absent, 403, PAYER_NOT_AUTHORIZED);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // POST /me/payable-dues/bulk-checkout
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("まとめ払い bulk-checkout")
    class BulkCheckout {

        private String bulk(Long payer, Long beneficiary, List<Long> itemIds) throws Exception {
            setAuthentication(payer);
            return mockMvc.perform(post("/api/v1/me/payable-dues/bulk-checkout")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(new BulkCheckoutRequest(beneficiary, itemIds))))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
        }

        @Test
        @DisplayName("[AC10] 受益者が非所属の項目は不在・他テナントと同じ skipped ITEM_NOT_FOUND で、起票されない")
        void 非所属の項目は不在と同一理由でスキップ() throws Exception {
            JsonNode results = objectMapper.readTree(bulk(guardianOfOutsider, childOutsider,
                    List.of(oneTimeItemId, otherTenantOneTimeItemId, ABSENT_ITEM_ID))).at("/data/results");

            assertThat(results).hasSize(3);
            for (JsonNode r : results) {
                assertThat(r.get("status").asText()).isEqualTo("SKIPPED");
                assertThat(r.get("skipReason").asText()).isEqualTo("ITEM_NOT_FOUND");
            }
            em.flush();
            assertThat(memberPaymentRepository.findByPaymentItemId(oneTimeItemId)).isEmpty();
        }

        @Test
        @DisplayName("[AC8] 払い手の権原が無ければ、項目が不在でも他テナントでも同じ skipped NOT_AUTHORIZED")
        void 無権原は存否によらず同一理由() throws Exception {
            JsonNode results = objectMapper.readTree(bulk(outsider, memberA,
                    List.of(ABSENT_ITEM_ID, otherTenantOneTimeItemId))).at("/data/results");

            assertThat(results.get(0).get("skipReason").asText()).isEqualTo("NOT_AUTHORIZED");
            assertThat(results.get(1).get("skipReason").asText()).isEqualTo("NOT_AUTHORIZED");
        }

        @Test
        @DisplayName("[AC10] 所属項目は認可を通過し、非所属の組織項目は ITEM_NOT_FOUND（結果はリクエスト順）")
        void 所属項目は通過する() throws Exception {
            JsonNode results = objectMapper.readTree(bulk(memberA, memberA,
                    List.of(oneTimeItemId, orgItemId))).at("/data/results");

            assertThat(results.get(0).get("skipReason").asText()).isEqualTo("CONNECT_NOT_READY");
            assertThat(results.get(1).get("skipReason").asText()).isEqualTo("ITEM_NOT_FOUND");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // GET /payment-items/{id}（保護者が子のために開ける）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("項目取得 GET")
    class GetItem {

        @Test
        @DisplayName("[AC2] 非所属の保護者でも、所属の子がいれば 200 で開ける")
        void 保護者は子が所属なら200() throws Exception {
            setAuthentication(guardianOfMember);
            mockMvc.perform(get("/api/v1/payment-items/{itemId}", oneTimeItemId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("[AC5] 非所属の保護者で子も非所属なら 404 PAYMENT_001")
        void 子も非所属なら404() throws Exception {
            setAuthentication(guardianOfOutsider);
            mockMvc.perform(get("/api/v1/payment-items/{itemId}", oneTimeItemId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value(ITEM_NOT_FOUND));
        }

        @Test
        @DisplayName("[AC7] 会員のみ ON（既定）の純 SUPPORTER・退会済みは 404 PAYMENT_001")
        void サポーターと退会済みは404() throws Exception {
            setAuthentication(supporterA);
            mockMvc.perform(get("/api/v1/payment-items/{itemId}", oneTimeItemId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value(ITEM_NOT_FOUND));
            setAuthentication(withdrawnA);
            mockMvc.perform(get("/api/v1/payment-items/{itemId}", oneTimeItemId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value(ITEM_NOT_FOUND));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 成功経路（受領口座 READY・PM 保存済み・Stripe/escrow はモック）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("成功経路（201）")
    class SuccessPaths {

        @org.junit.jupiter.api.BeforeEach
        void seedPayee() {
            connectAccountRepository.save(com.mannschaft.app.payment.connect.ConnectAccountEntity.builder()
                    .scopeKind(ScopeKind.TEAM).scopeId(teamAId).stripeAccountId("acct_pips")
                    .onboardingStatus(com.mannschaft.app.payment.connect.OnboardingStatus.READY)
                    .payoutsEnabled(true).chargesEnabled(true).country("JP").defaultCurrency("JPY").build());
            for (Long uid : List.of(memberA, guardianOfMember)) {
                stripeCustomerRepository.save(com.mannschaft.app.payment.entity.StripeCustomerEntity.builder()
                        .userId(uid).stripeCustomerId("cus_pips_" + uid).defaultPaymentMethod("pm_pips").build());
            }
            // 実 ConnectChargeService を通し、Stripe 境界（PaymentIntent 作成）だけをスタブする。
            // Spring コンテキスト構成キーを増やさないため、他の契約 IT と同じ @MockitoBean(StripePaymentProvider) のみを使う。
            when(stripePaymentProvider.createDestinationPaymentIntent(anyLong(), anyString(), anyString(), anyLong(),
                    anyString(), org.mockito.ArgumentMatchers.any(), anyString()))
                    .thenAnswer(inv -> new StripePaymentProvider.PaymentIntentInfo(
                            "pi_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20), "cs_pips", "requires_payment_method"));
            when(stripePaymentProvider.createAndConfirmDestinationPaymentIntent(anyLong(), anyString(), anyString(),
                    anyLong(), anyString(), org.mockito.ArgumentMatchers.any(), anyString(), anyString()))
                    .thenAnswer(inv -> new StripePaymentProvider.PaymentIntentInfo(
                            "pi_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20), "cs_pips", "processing"));
            when(stripePaymentProvider.createProduct(anyString(), org.mockito.ArgumentMatchers.any())).thenReturn("prod_pips");
            when(stripePaymentProvider.createRecurringPrice(anyString(), org.mockito.ArgumentMatchers.any(),
                    anyString(), org.mockito.ArgumentMatchers.any())).thenReturn("price_pips");
            when(stripePaymentProvider.createSubscription(anyString(), org.mockito.ArgumentMatchers.any(), anyString(),
                    anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong(), anyString()))
                    .thenReturn(new StripePaymentProvider.SubscriptionInfo("sub_pips", "incomplete", null));
            em.flush();
            em.clear();
        }

        /**
         * 単発 checkout の member_payments 起票は REQUIRES_NEW で<b>テストのロールバック外に確定</b>する。
         * 後続テストへ残さないよう、単発会費項目（checkout 専用）の起票だけを別トランザクションで削除する
         * （継続課金の起票はテストのトランザクション内で行われロールバックされる。subscribe 系のテストで呼ぶとロック待ちになるため、
         * checkout・まとめ払いのテストの末尾でだけ呼ぶ）。
         */
        void cleanCommittedPayments() {
            runInNewTransaction("DELETE FROM member_payments WHERE payment_item_id = :itemId", oneTimeItemId);
            cleanCommittedEscrow();
        }

        /** 実 ConnectChargeService の escrow 起票も独立 TX で確定するため、本クラスの冪等キーで始まる行を削除する。 */
        void cleanCommittedEscrow() {
            new org.springframework.transaction.support.TransactionTemplate(transactionManager,
                    new org.springframework.transaction.support.DefaultTransactionDefinition(
                            org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW))
                    .executeWithoutResult(tx -> em.createNativeQuery(
                                    "DELETE FROM escrow_transactions WHERE stripe_idempotency_key LIKE 'pips-ok-%'")
                            .executeUpdate());
        }

        private void runInNewTransaction(String sql, Long itemId) {
            new org.springframework.transaction.support.TransactionTemplate(transactionManager,
                    new org.springframework.transaction.support.DefaultTransactionDefinition(
                            org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW))
                    .executeWithoutResult(tx -> em.createNativeQuery(sql)
                            .setParameter("itemId", itemId).executeUpdate());
        }

        @Test
        @DisplayName("[AC1] 所属 MEMBER 本人の checkout は 201 で支払いを PENDING 起票する")
        void 所属本人のcheckoutは201() throws Exception {
            setAuthentication(memberA);
            mockMvc.perform(post("/api/v1/payment-items/{itemId}/checkout", oneTimeItemId)
                            .header("Idempotency-Key", "pips-ok-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(new MembershipCheckoutRequest(memberA, null))))
                    .andExpect(status().isCreated());
            em.flush();
            org.mockito.Mockito.verify(stripePaymentProvider).createDestinationPaymentIntent(anyLong(), anyString(),
                    anyString(), anyLong(), anyString(), org.mockito.ArgumentMatchers.any(), anyString());
            cleanCommittedPayments();
        }

        @Test
        @DisplayName("[AC2] 非所属の保護者が所属の子の分を checkout すると 201（GUARDIAN）")
        void 非所属保護者のcheckoutは201() throws Exception {
            setAuthentication(guardianOfMember);
            mockMvc.perform(post("/api/v1/payment-items/{itemId}/checkout", oneTimeItemId)
                            .header("Idempotency-Key", "pips-ok-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(new MembershipCheckoutRequest(childMemberOfA, null))))
                    .andExpect(status().isCreated());
            em.flush();
            org.mockito.Mockito.verify(stripePaymentProvider).createDestinationPaymentIntent(anyLong(), anyString(),
                    anyString(), anyLong(), anyString(), org.mockito.ArgumentMatchers.any(), anyString());
            cleanCommittedPayments();
        }

        @Test
        @DisplayName("[AC1] 所属 MEMBER 本人の subscribe は 201 で継続課金を起票する")
        void 所属本人のsubscribeは201() throws Exception {
            long before = membershipSubscriptionRepository.count();
            setAuthentication(memberA);
            mockMvc.perform(post("/api/v1/payment-items/{itemId}/subscribe", recurringItemId)
                            .header("Idempotency-Key", "pips-ok-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(new SubscribeRequest(memberA, null, null))))
                    .andExpect(status().isCreated());
            em.flush();
            assertThat(membershipSubscriptionRepository.count()).isEqualTo(before + 1);
            cleanCommittedEscrow();
        }

        @Test
        @DisplayName("[AC2] 非所属の保護者が所属の子の分を subscribe すると 201（GUARDIAN）")
        void 非所属保護者のsubscribeは201() throws Exception {
            long before = membershipSubscriptionRepository.count();
            setAuthentication(guardianOfMember);
            mockMvc.perform(post("/api/v1/payment-items/{itemId}/subscribe", recurringItemId)
                            .header("Idempotency-Key", "pips-ok-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(new SubscribeRequest(childMemberOfA, null, null))))
                    .andExpect(status().isCreated());
            em.flush();
            assertThat(membershipSubscriptionRepository.count()).isEqualTo(before + 1);
            cleanCommittedEscrow();
        }

        @Test
        @DisplayName("[AC10] まとめ払い: 所属項目は起票され CHECKED_OUT、非所属の組織項目は ITEM_NOT_FOUND")
        void まとめ払いの所属項目は起票される() throws Exception {
            setAuthentication(memberA);
            mockMvc.perform(post("/api/v1/me/payable-dues/bulk-checkout")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    new BulkCheckoutRequest(memberA, List.of(oneTimeItemId, orgItemId)))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.results[0].status").value("CHECKED_OUT"))
                    .andExpect(jsonPath("$.data.results[1].skipReason").value("ITEM_NOT_FOUND"));
            em.flush();
            org.mockito.Mockito.verify(stripePaymentProvider).createDestinationPaymentIntent(anyLong(), anyString(),
                    anyString(), anyLong(), anyString(), org.mockito.ArgumentMatchers.any(), anyString());
            cleanCommittedPayments();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 回帰: 解約は所属を要件にしない
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("解約の回帰")
    class CancelRegression {

        @Test
        @DisplayName("[AC12] 子が退会して非所属になっても、承認済み保護者は子の継続課金を解約できる")
        void 子の退会後も保護者は解約できる() throws Exception {
            // 子（払い手）は既にチームを退会済み＝非所属。保護者リンクは有効。
            em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :uid AND scope_id = :sid")
                    .setParameter("uid", childMemberOfA).setParameter("sid", teamAId).executeUpdate();
            UUID subscriptionId = membershipSubscriptionRepository.save(MembershipSubscriptionEntity.builder()
                    .paymentItemId(recurringItemId)
                    .beneficiaryUserId(childMemberOfA)
                    .payerUserId(childMemberOfA)
                    .scopeKind(ScopeKind.TEAM)
                    .scopeId(teamAId)
                    .payeeConnectAccountId(UUID.randomUUID())
                    .billingInterval(BillingInterval.MONTHLY)
                    .status(MembershipSubscriptionStatus.ACTIVE)
                    .feePolicyKey("DEFAULT")
                    .faceAmount(3000)
                    .currency("JPY")
                    .stripeSubscriptionId("sub_pips_cancel_regression")
                    .cancelAtPeriodEnd(false)
                    .build()).getId();
            em.flush();
            em.clear();
            when(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(anyString(), anyString()))
                    .thenReturn(new StripePaymentProvider.SubscriptionInfo("sub_pips_cancel_regression", "active", null));

            setAuthentication(guardianOfMember);
            mockMvc.perform(delete("/api/v1/membership-subscriptions/{id}", subscriptionId))
                    .andExpect(status().isOk());

            em.flush();
            em.clear();
            assertThat(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(subscriptionId).orElseThrow()
                    .getCancelAtPeriodEnd()).isTrue();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // リクエスト補助
    // ═════════════════════════════════════════════════════════════════════

    /** 1 回の API 呼び出し結果（期待の一行表現用）。 */
    private final class Result {
        final MockHttpServletResponse response;

        Result(MockHttpServletResponse response) {
            this.response = response;
        }

        void expectNotFound() throws Exception {
            assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(404);
            assertThat(code()).isEqualTo(ITEM_NOT_FOUND);
        }

        void expectForbidden(String errorCode) throws Exception {
            assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(403);
            assertThat(code()).isEqualTo(errorCode);
        }

        void expectConflict(String errorCode) throws Exception {
            assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(409);
            assertThat(code()).isEqualTo(errorCode);
        }

        private String code() throws Exception {
            return objectMapper.readTree(response.getContentAsString()).at("/error/code").asText();
        }
    }

    private Result checkout(Long payer, Long itemId, Long beneficiary) throws Exception {
        setAuthentication(payer);
        return new Result(mockMvc.perform(post("/api/v1/payment-items/{itemId}/checkout", itemId)
                        .header("Idempotency-Key", "pips-checkout-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new MembershipCheckoutRequest(beneficiary, null))))
                .andReturn().getResponse());
    }

    private Result subscribe(Long payer, Long itemId, Long beneficiary) throws Exception {
        setAuthentication(payer);
        return new Result(mockMvc.perform(post("/api/v1/payment-items/{itemId}/subscribe", itemId)
                        .header("Idempotency-Key", "pips-subscribe-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new SubscribeRequest(beneficiary, null, null))))
                .andReturn().getResponse());
    }

    private void assertSameEnvelope(MockHttpServletResponse concealed, MockHttpServletResponse absent,
                                    int expectedStatus, String expectedCode) throws Exception {
        assertThat(concealed.getStatus()).isEqualTo(expectedStatus);
        assertThat(absent.getStatus()).isEqualTo(concealed.getStatus());
        JsonNode c = objectMapper.readTree(concealed.getContentAsString());
        JsonNode a = objectMapper.readTree(absent.getContentAsString());
        assertThat(c.at("/error/code").asText()).isEqualTo(expectedCode);
        assertThat(a.at("/error/code").asText()).isEqualTo(c.at("/error/code").asText());
        assertThat(a.at("/error/message").asText()).isEqualTo(c.at("/error/message").asText());
    }

    private void setAuthentication(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    // ═════════════════════════════════════════════════════════════════════
    // seed ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void insertGuardianLink(Long parentUserId, Long childUserId) {
        em.createNativeQuery("INSERT INTO parental_consent_links "
                        + "(id, child_user_id, parent_user_id, parent_email, token_hash, status, expires_at, approved_at, "
                        + "created_at, updated_at) "
                        + "VALUES (UNHEX(REPLACE(UUID(),'-','')), :child, :parent, 'guardian@example.com', "
                        + "CONCAT(REPLACE(UUID(),'-',''), REPLACE(UUID(),'-','')), 'APPROVED', "
                        + "DATE_ADD(NOW(), INTERVAL 30 DAY), NOW(), NOW(), NOW())")
                .setParameter("child", childUserId).setParameter("parent", parentUserId).executeUpdate();
    }

    private Long insertUser(String email) {
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, 'PIPS', 'テスト', 'PIPS テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", email)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM users WHERE email = :email")
                .setParameter("email", email)
                .getSingleResult()).longValue();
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

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private void insertTeamOrgMembership(Long teamIdParam, Long orgIdParam) {
        em.createNativeQuery(
                        "INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                                + "VALUES (:tid, :oid, 'ACTIVE', NOW(), NOW())")
                .setParameter("tid", teamIdParam).setParameter("oid", orgIdParam).executeUpdate();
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
