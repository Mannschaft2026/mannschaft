package com.mannschaft.app.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.common.security.VerifiedAccessToken;
import com.mannschaft.app.mail.outbox.EmailOutboxRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.dto.BulkCheckoutRequest;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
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
    private static final String JTI = "payment-item-purchase-scope";
    private static final String BATCH_APPROVALS = "/api/v1/me/payable-dues/batch/approvals";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private MemberPaymentRepository memberPaymentRepository;
    @Autowired private MembershipSubscriptionRepository membershipSubscriptionRepository;
    @Autowired private StripePaymentProvider stripePaymentProvider;
    @Autowired private EmailOutboxRepository mail;
    @Autowired private EncryptionService encryption;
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
    private String fixtureTag;

    @BeforeEach
    void setUp() {
        fixtureTag = UUID.randomUUID().toString().substring(0, 8);
        when(redisTemplate.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList()))
                .thenReturn(1L);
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
                            .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(payer))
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
        private GenericContainer<?> valkey;
        private LettuceConnectionFactory connection;
        private boolean committedFixture;

        @org.junit.jupiter.api.BeforeEach
        void seedPayee() {
            connectAccountRepository.save(com.mannschaft.app.payment.connect.ConnectAccountEntity.builder()
                    .scopeKind(ScopeKind.TEAM).scopeId(teamAId).stripeAccountId("acct_pips_" + fixtureTag)
                    .onboardingStatus(com.mannschaft.app.payment.connect.OnboardingStatus.READY)
                    .payoutsEnabled(true).chargesEnabled(true).country("JP").defaultCurrency("JPY").build());
            for (Long uid : List.of(memberA, guardianOfMember)) {
                em.createNativeQuery("UPDATE users SET email_verified_at = NOW(6) WHERE id = :id")
                        .setParameter("id", uid).executeUpdate();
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
            when(stripePaymentProvider.createProduct(anyString(), anyLong(), anyString())).thenReturn("prod_pips");
            when(stripePaymentProvider.createRecurringPrice(anyString(), any(), anyString(), any(), anyString()))
                    .thenAnswer(call -> call.<String>getArgument(4).contains("surcharge") ? "price_pips_fee" : "price_pips");
            when(stripePaymentProvider.createSubscription(anyString(), org.mockito.ArgumentMatchers.any(), anyString(),
                    anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong(), anyString()))
                    .thenReturn(new StripePaymentProvider.SubscriptionInfo("sub_pips_" + fixtureTag, "incomplete", null));
            em.flush();
            TestTransaction.flagForCommit();
            TestTransaction.end();
            committedFixture = true;

            valkey = new GenericContainer<>("valkey/valkey:8-alpine").withExposedPorts(6379);
            valkey.start();
            connection = new LettuceConnectionFactory(valkey.getHost(), valkey.getMappedPort(6379));
            connection.afterPropertiesSet();
            useValkey(new StringRedisTemplate(connection));
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private void useValkey(StringRedisTemplate realRedis) {
            when(redisTemplate.opsForValue()).thenReturn(realRedis.opsForValue());
            doAnswer(call -> {
                Object[] args = call.getRawArguments();
                Object[] params = args.length == 2 ? new Object[0] : (Object[]) args[2];
                return realRedis.execute((RedisScript) args[0], (List<String>) args[1], params);
            }).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(Object[].class));
            when(redisTemplate.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList()))
                    .thenAnswer(call -> realRedis.execute(call.<RedisScript<Long>>getArgument(0), call.getArgument(1)));
            doAnswer(call -> realRedis.execute(call.<RedisCallback<String>>getArgument(0)))
                    .when(redisTemplate).execute(org.mockito.ArgumentMatchers.<RedisCallback<String>>any());
        }

        @AfterEach
        void cleanCommittedFixtures() {
            try {
                if (committedFixture) new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                    em.createNativeQuery("DELETE FROM member_payment_batch_approval_lines WHERE approval_id IN "
                                    + "(SELECT approval_id FROM member_payment_batch_approval_attempts WHERE payer_user_id = :id)")
                            .setParameter("id", memberA).executeUpdate();
                    deleteFixture("member_payment_batch_approval_attempts", "payer_user_id", memberA);
                    for (Long itemId : List.of(oneTimeItemId, recurringItemId, orgItemId,
                            otherTenantOneTimeItemId, otherTenantRecurringItemId)) {
                        deleteFixture("membership_approval_attempts", "item_id", itemId);
                        deleteFixture("member_payment_approval_attempts", "payment_item_id", itemId);
                        deleteFixture("member_payments", "payment_item_id", itemId);
                        deleteFixture("membership_subscriptions", "payment_item_id", itemId);
                        em.createNativeQuery("DELETE FROM escrow_transactions WHERE source_kind = 'MEMBERSHIP' AND source_id = :id")
                                .setParameter("id", itemId).executeUpdate();
                        deleteFixture("payment_items", "id", itemId);
                    }
                    for (Long user : List.of(memberA, memberB, outsider, supporterA, withdrawnA, guardianOfMember,
                            guardianOfOutsider, childMemberOfA, childOutsider, orgMember, descendantMember)) {
                        deleteFixture("email_outbox", "user_id", user);
                        deleteFixture("stripe_customers", "user_id", user);
                        deleteFixture("parental_consent_links", "child_user_id", user);
                        deleteFixture("parental_consent_links", "parent_user_id", user);
                        deleteFixture("memberships", "user_id", user);
                        deleteFixture("users", "id", user);
                    }
                    em.createNativeQuery("DELETE FROM connect_accounts WHERE scope_kind = 'TEAM' AND scope_id = :id")
                            .setParameter("id", teamAId).executeUpdate();
                    deleteFixture("team_org_memberships", "team_id", descendantTeamId);
                    for (Long team : List.of(teamAId, teamBId, descendantTeamId)) deleteFixture("teams", "id", team);
                    deleteFixture("organizations", "id", orgId);
                });
            } finally {
                if (connection != null) connection.destroy();
                if (valkey != null) valkey.close();
            }
        }

        private void deleteFixture(String table, String key, Long id) {
            em.createNativeQuery("DELETE FROM " + table + " WHERE " + key + " = :id")
                    .setParameter("id", id).executeUpdate();
        }

        private UUID approve(String path, Long actor, Map<String, ?> selection) throws Exception {
            setAuthentication(actor);
            var requestBody = objectMapper.writeValueAsString(selection);
            var prepared = mockMvc.perform(post(path + "/prepare")
                            .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(actor))
                            .contentType(MediaType.APPLICATION_JSON).content(requestBody))
                    .andExpect(status().isOk()).andReturn().getResponse();
            var approvalId = UUID.fromString(objectMapper.readTree(prepared.getContentAsString()).at("/data/transactionId").asText());
            var challenge = new HashMap<String, Object>(selection);
            challenge.put("transactionId", approvalId);
            mockMvc.perform(post(path + "/email/send")
                            .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(actor))
                            .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(challenge)))
                    .andExpect(status().isOk());
            var message = mail.findAll().stream().filter(row -> actor.equals(row.getUserId()))
                    .filter(row -> "MFA_EMAIL_OTP".equals(row.getTemplateKind()))
                    .max(Comparator.comparing(row -> row.getCreatedAt())).orElseThrow();
            challenge.put("code", objectMapper.readTree(encryption.decryptBytes(message.getPayloadJson())).path("code").asText());
            mockMvc.perform(post(path + "/email/verify")
                            .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(actor))
                            .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(challenge)))
                    .andExpect(status().isOk());
            return approvalId;
        }

        @Test
        @DisplayName("[AC1] 所属 MEMBER 本人の checkout は 201 で支払いを PENDING 起票する")
        void 所属本人のcheckoutは201() throws Exception {
            String path = "/api/v1/payment-items/" + oneTimeItemId + "/checkout";
            UUID approval = approve(path + "/approvals", memberA, Map.of("beneficiaryUserId", memberA));
            mockMvc.perform(post(path).requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(memberA))
                            .header("Idempotency-Key", "pips-ok-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "beneficiaryUserId", memberA, "approvalId", approval))))
                    .andExpect(status().isCreated());
            org.mockito.Mockito.verify(stripePaymentProvider).createDestinationPaymentIntent(anyLong(), anyString(),
                    anyString(), anyLong(), anyString(), org.mockito.ArgumentMatchers.any(), anyString());
        }

        @Test
        @DisplayName("[AC2] 非所属の保護者が所属の子の分を checkout すると 201（GUARDIAN）")
        void 非所属保護者のcheckoutは201() throws Exception {
            String path = "/api/v1/payment-items/" + oneTimeItemId + "/checkout";
            UUID approval = approve(path + "/approvals", guardianOfMember, Map.of("beneficiaryUserId", childMemberOfA));
            mockMvc.perform(post(path).requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(guardianOfMember))
                            .header("Idempotency-Key", "pips-ok-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "beneficiaryUserId", childMemberOfA, "approvalId", approval))))
                    .andExpect(status().isCreated());
            org.mockito.Mockito.verify(stripePaymentProvider).createDestinationPaymentIntent(anyLong(), anyString(),
                    anyString(), anyLong(), anyString(), org.mockito.ArgumentMatchers.any(), anyString());
        }

        @Test
        @DisplayName("[AC1] 所属 MEMBER 本人の subscribe は 201 で継続課金を起票する")
        void 所属本人のsubscribeは201() throws Exception {
            long before = membershipSubscriptionRepository.count();
            String path = "/api/v1/payment-items/" + recurringItemId + "/subscribe";
            UUID approval = approve(path + "/approvals", memberA, Map.of("beneficiaryUserId", memberA));
            mockMvc.perform(post(path).requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(memberA))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "beneficiaryUserId", memberA, "transactionId", approval))))
                    .andExpect(status().isCreated());
            assertThat(membershipSubscriptionRepository.count()).isEqualTo(before + 1);
        }

        @Test
        @DisplayName("[AC2] 非所属の保護者が所属の子の分を subscribe すると 201（GUARDIAN）")
        void 非所属保護者のsubscribeは201() throws Exception {
            long before = membershipSubscriptionRepository.count();
            String path = "/api/v1/payment-items/" + recurringItemId + "/subscribe";
            UUID approval = approve(path + "/approvals", guardianOfMember, Map.of("beneficiaryUserId", childMemberOfA));
            mockMvc.perform(post(path).requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(guardianOfMember))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "beneficiaryUserId", childMemberOfA, "transactionId", approval))))
                    .andExpect(status().isCreated());
            assertThat(membershipSubscriptionRepository.count()).isEqualTo(before + 1);
        }

        @Test
        @DisplayName("[AC10] まとめ払い: 所属項目は起票され CHECKED_OUT、非所属の組織項目は ITEM_NOT_FOUND")
        void まとめ払いの所属項目は起票される() throws Exception {
            UUID approval = approve(BATCH_APPROVALS, memberA, Map.of("items", List.of(
                    Map.of("beneficiaryUserId", memberA, "paymentItemId", oneTimeItemId))));
            setAuthentication(memberA);
            mockMvc.perform(post("/api/v1/me/payable-dues/bulk-checkout")
                            .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(memberA))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    new BulkCheckoutRequest(memberA, List.of(oneTimeItemId, orgItemId), approval))))
                    .andExpect(result -> assertThat(result.getResponse().getStatus())
                            .as(result.getResponse().getContentAsString()).isEqualTo(200))
                    .andExpect(jsonPath("$.data.results.length()").value(2))
                    .andExpect(jsonPath("$.data.results[0].paymentItemId").value(oneTimeItemId))
                    .andExpect(jsonPath("$.data.results[0].status").value("CHECKED_OUT"))
                    .andExpect(jsonPath("$.data.results[1].paymentItemId").value(orgItemId))
                    .andExpect(jsonPath("$.data.results[1].status").value("SKIPPED"))
                    .andExpect(jsonPath("$.data.results[1].skipReason").value("ITEM_NOT_FOUND"));
            assertThat(memberPaymentRepository.findByPaymentItemId(oneTimeItemId)).hasSize(1);
            assertThat(memberPaymentRepository.findByPaymentItemId(orgItemId)).isEmpty();
            org.mockito.Mockito.verify(stripePaymentProvider).createDestinationPaymentIntent(anyLong(), anyString(),
                    anyString(), anyLong(), anyString(), org.mockito.ArgumentMatchers.any(), anyString());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 回帰: 解約は所属を要件にしない
    // ═════════════════════════════════════════════════════════════════════
    //
    // [AC12]「子が退会して非所属になっても、承認済み保護者は子の継続課金を解約できる」は
    // MembershipUserCancelIntentIT#AC6_子の退会後も後見保護者は解約できる へ移設した（CMP-261203-2043）。
    // 期末解約が別トランザクション（REQUIRES_NEW・行ロック）になり、テスト全体を 1 トランザクションに包む
    // 本クラスでは未コミットの契約行を待って自己デッドロックするため、非トランザクションのクラスで同じ回帰を固定する。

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
        return preparePurchase(payer, itemId, beneficiary, "checkout");
    }

    private Result subscribe(Long payer, Long itemId, Long beneficiary) throws Exception {
        return preparePurchase(payer, itemId, beneficiary, "subscribe");
    }

    private Result preparePurchase(Long payer, Long itemId, Long beneficiary, String operation) throws Exception {
        setAuthentication(payer);
        return new Result(mockMvc.perform(post("/api/v1/payment-items/{itemId}/{operation}/approvals/prepare", itemId, operation)
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verifiedAccess(payer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("beneficiaryUserId", beneficiary))))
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
        var auth = new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of());
        auth.setDetails(Map.of("jti", JTI));
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    private VerifiedAccessToken verifiedAccess(Long userId) {
        return new VerifiedAccessToken(userId, JTI, Long.MAX_VALUE);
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
        email = email.replace("@", "-" + fixtureTag + "@");
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'PIPS', 'テスト', 'PIPS テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        name += " " + fixtureTag;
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
        name += " " + fixtureTag;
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
        name += " " + fixtureTag;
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
