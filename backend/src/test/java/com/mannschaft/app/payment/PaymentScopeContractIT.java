package com.mannschaft.app.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.common.security.VerifiedAccessToken;
import com.mannschaft.app.mail.outbox.EmailOutboxRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.PaymentApprovalValkeyFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 認可根治戦役 Wave 3 バッチB1 — payment（決済ドメイン）組織スコープ
 * API 契約テスト（試練 / red 先行）。
 *
 * <p>正本: 家老偵察により {@code OrganizationPaymentController} の 8 EP（一覧・手動記録・修正・
 * 一括記録・取消・リマインド・CSV エクスポート・<b>Stripe 実返金</b>）に認可が一切敷設されておらず、
 * 未認証以外は誰でも到達できていた。加えて {@code itemId} が path 上位スコープ（{@code organizationId}）に
 * 属するかを検証していなかったため、正当な自組織 ADMIN であっても他組織の {@code itemId} を渡せば
 * その支払い項目の入金記録を操作・返金できる BOLA（Broken Object Level Authorization）が成立していた。</p>
 *
 * <p>金型: {@code EquipmentScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)} +
 * 実 MySQL + 手動 SecurityContext + {@code MembershipTestHelper}）。Stripe 境界は
 * {@code @MockitoBean(types = StripePaymentProvider.class)} で決定的にスタブし、実 Stripe API は叩かない。</p>
 *
 * <p><b>象限</b>: 非メンバー/非 ADMIN メンバー（outsider・memberOrgA）/ 別 scope ADMIN（BOLA①: orgB の ADMIN が
 * orgA の URL を叩く越境）/ 同一組織 ADMIN だが itemId が他組織所属（BOLA②: {@code checkAdminOrAbove} は通るが
 * {@code itemId} のスコープ検証で 404）/ 正当 ADMIN。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@MockitoBean(types = {StripePaymentProvider.class})
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("payment（決済）ドメイン 組織スコープ 認可契約テスト（試練・Wave3-B1）")
class PaymentScopeContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PaymentItemRepository paymentItemRepository;

    @Autowired
    private MemberPaymentRepository memberPaymentRepository;

    @Autowired
    private StripePaymentProvider stripePaymentProvider;

    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private EmailOutboxRepository outbox;
    @Autowired private EncryptionService encryption;

    @PersistenceContext
    private EntityManager em;

    private Long orgAId;
    private Long orgBId;

    private Long adminOrgAId;   // ORG A の ADMIN（正当）
    private Long adminOrgBId;   // ORG B の ADMIN（別 scope の越境攻撃者）
    private Long memberOrgAId;  // ORG A の非 ADMIN メンバー
    private Long outsiderId;    // どこにも所属しない非メンバー
    private Long payableMemberOrgAId; // ORG A の非 ADMIN メンバー（未入金・手動記録の新規作成テスト専用）

    private Long itemOrgAId;    // 組織 A の支払い項目
    private Long itemOrgBId;    // 組織 B の支払い項目（BOLA②: itemId 越境検証用）

    private Long manualPaymentId; // 組織A・手動記録（CASH・PAID）
    private Long stripePaymentId; // 組織A・Stripe決済（PAID・返金対象）

    @BeforeEach
    void setUp() {
        orgAId = insertOrganization("PAYAUTHZ 組織A");
        orgBId = insertOrganization("PAYAUTHZ 組織B");

        adminOrgAId = insertUser("payauthz-admin-org-a@example.com");
        adminOrgBId = insertUser("payauthz-admin-org-b@example.com");
        memberOrgAId = insertUser("payauthz-member-org-a@example.com");
        outsiderId = insertUser("payauthz-outsider@example.com");
        payableMemberOrgAId = insertUser("payauthz-payable-member-org-a@example.com");

        // checkAdminOrAbove（user_roles）と checkMembership（memberships）は別系統のため
        // ADMIN ユーザーにも memberships 行を張る（EquipmentScopeContractIT 踏襲）。
        MembershipTestHelper.insertMembership(em, adminOrgAId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminOrgAId, "ADMIN", null, orgAId);
        MembershipTestHelper.insertMembership(em, adminOrgBId, ScopeType.ORGANIZATION, orgBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminOrgBId, "ADMIN", null, orgBId);
        MembershipTestHelper.insertMembership(em, memberOrgAId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, payableMemberOrgAId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
        // MemberPaymentService#verifyBeneficiaryMembership（AC-6）の ORGANIZATION 分岐は
        // hasRoleOrAbove(..,"ORGANIZATION","MEMBER") と isInOrgDistributionAudience の OR で判定する。
        // 前者は AccessControlService.resolveEffectiveRole が memberships.role_kind を統合し、
        // priority を roleRepository.findByName("MEMBER") から採るため、roles に "MEMBER" 行が要る。
        // CMP-027 で insertUserRole の MEMBER/SUPPORTER を禁じた代わりに MembershipTestHelper.insertMembership が
        // roles 行を冪等 seed するようになったので、上の insertMembership(payableMemberOrgAId, ...) だけで
        // hasRoleOrAbove(ORG,MEMBER) が true になり、受益者判定が通る（user_roles への MEMBER 二重張りは不要）。
        // outsiderId はどこにも所属させない。

        itemOrgAId = paymentItemRepository.save(PaymentItemEntity.builder()
                .organizationId(orgAId).name("PAYAUTHZ 年会費A").type(PaymentItemType.ANNUAL_FEE)
                .amount(new BigDecimal("3000.00")).currency("JPY")
                .build()).getId();

        itemOrgBId = paymentItemRepository.save(PaymentItemEntity.builder()
                .organizationId(orgBId).name("PAYAUTHZ 年会費B").type(PaymentItemType.ANNUAL_FEE)
                .amount(new BigDecimal("3000.00")).currency("JPY")
                .build()).getId();

        manualPaymentId = memberPaymentRepository.save(MemberPaymentEntity.builder()
                .userId(memberOrgAId).paymentItemId(itemOrgAId)
                .amountPaid(new BigDecimal("3000.00")).currency("JPY")
                .paymentMethod(PaymentMethod.CASH).status(PaymentStatus.PAID)
                .paidAt(LocalDateTime.now())
                .build()).getId();

        stripePaymentId = memberPaymentRepository.save(MemberPaymentEntity.builder()
                .userId(memberOrgAId).paymentItemId(itemOrgAId)
                .amountPaid(new BigDecimal("3000.00")).currency("JPY")
                .paymentMethod(PaymentMethod.STRIPE).status(PaymentStatus.PAID)
                .stripePaymentIntentId("pi_payauthz_test")
                .paidAt(LocalDateTime.now())
                .build()).getId();

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. GET .../payments（一覧・閲覧系: checkMembership）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. GET .../payments（一覧）")
    class ListPayments {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/organizations/{id}/payment-items/{itemId}/payments", orgAId, itemOrgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMIN（orgBのADMIN）は403（越境）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(get("/api/v1/organizations/{id}/payment-items/{itemId}/payments", orgAId, itemOrgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINだがitemIdが他組織所属は404（BOLA）")
        void itemId越境は404() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(get("/api/v1/organizations/{id}/payment-items/{itemId}/payments", orgAId, itemOrgBId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("非ADMINメンバーは200")
        void 非ADMINメンバーは200() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(get("/api/v1/organizations/{id}/payment-items/{itemId}/payments", orgAId, itemOrgAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(get("/api/v1/organizations/{id}/payment-items/{itemId}/payments", orgAId, itemOrgAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. POST .../payments（手動記録・変更系: checkAdminOrAbove）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. POST .../payments（手動記録）")
    class CreateManualPayment {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/payments", orgAId, itemOrgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(manualBody(memberOrgAId))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403（越境）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/payments", orgAId, itemOrgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(manualBody(memberOrgAId))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINだがitemIdが他組織所属は404（BOLA）")
        void itemId越境は404() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/payments", orgAId, itemOrgBId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(manualBody(memberOrgAId))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正当ADMINは201")
        void 正当ADMINは201() throws Exception {
            setAuth(adminOrgAId);
            // memberOrgAId は @BeforeEach で itemOrgAId に対する PAID 記録（manualPaymentId）を
            // 既に保有しているため、同じ userId で新規作成すると ALREADY_PAID（PAYMENT_004・400）に
            // 正当に弾かれてしまう（PATCH/DELETE/refund 系テストの前提データを壊さず流用するための
            // フィクスチャ設計上の衝突）。未入金の payableMemberOrgAId を対象にして純粋な「新規作成」を検証する。
            // payableMemberOrgAId は insertMembership に加え insertUserRole(..,"MEMBER",..) も
            // @BeforeEach で張ってある（AC-6 verifyBeneficiaryMembership の ORGANIZATION 判定が
            // user_roles 経由でしか受益者所属を認識できないため。詳細は @BeforeEach のコメント参照）。
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/payments", orgAId, itemOrgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(manualBody(payableMemberOrgAId))))
                    .andExpect(status().isCreated());
        }

        private Map<String, Object> manualBody(Long userId) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("userId", userId);
            body.put("amountPaid", 3000);
            body.put("paidAt", LocalDateTime.now().toString());
            return body;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. PATCH .../payments/{paymentId}（修正・変更系: checkAdminOrAbove）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. PATCH .../payments/{paymentId}（修正）")
    class UpdatePayment {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(patch("/api/v1/organizations/{id}/payment-items/{itemId}/payments/{pid}",
                            orgAId, itemOrgAId, manualPaymentId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403（越境）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(patch("/api/v1/organizations/{id}/payment-items/{itemId}/payments/{pid}",
                            orgAId, itemOrgAId, manualPaymentId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINだがitemIdが他組織所属は404（BOLA）")
        void itemId越境は404() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(patch("/api/v1/organizations/{id}/payment-items/{itemId}/payments/{pid}",
                            orgAId, itemOrgBId, manualPaymentId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody())))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(patch("/api/v1/organizations/{id}/payment-items/{itemId}/payments/{pid}",
                            orgAId, itemOrgAId, manualPaymentId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody())))
                    .andExpect(status().isOk());
        }

        private Map<String, Object> updateBody() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("note", "PAYAUTHZ 修正済み");
            return body;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. POST .../payments/bulk（一括記録・変更系: checkAdminOrAbove）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. POST .../payments/bulk（一括記録）")
    class CreateBulkPayments {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/payments/bulk", orgAId, itemOrgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(bulkBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403（越境）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/payments/bulk", orgAId, itemOrgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(bulkBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINだがitemIdが他組織所属は404（BOLA）")
        void itemId越境は404() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/payments/bulk", orgAId, itemOrgBId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(bulkBody())))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/payments/bulk", orgAId, itemOrgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(bulkBody())))
                    .andExpect(status().isOk());
        }

        private Map<String, Object> bulkBody() {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("userId", memberOrgAId);
            entry.put("amountPaid", 3000);
            entry.put("paidAt", LocalDateTime.now().toString());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("payments", List.of(entry));
            return body;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. DELETE .../payments/{paymentId}（取消・変更系: checkAdminOrAbove）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("5. DELETE .../payments/{paymentId}（取消）")
    class CancelPayment {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(delete("/api/v1/organizations/{id}/payment-items/{itemId}/payments/{pid}",
                            orgAId, itemOrgAId, manualPaymentId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403（越境）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(delete("/api/v1/organizations/{id}/payment-items/{itemId}/payments/{pid}",
                            orgAId, itemOrgAId, manualPaymentId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINだがitemIdが他組織所属は404（BOLA）")
        void itemId越境は404() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(delete("/api/v1/organizations/{id}/payment-items/{itemId}/payments/{pid}",
                            orgAId, itemOrgBId, manualPaymentId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正当ADMINは204")
        void 正当ADMINは204() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(delete("/api/v1/organizations/{id}/payment-items/{itemId}/payments/{pid}",
                            orgAId, itemOrgAId, manualPaymentId))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 6. POST .../remind（未払いリマインド・変更系: checkAdminOrAbove）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("6. POST .../remind（リマインド送信）")
    class SendRemind {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/remind", orgAId, itemOrgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403（越境）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/remind", orgAId, itemOrgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINだがitemIdが他組織所属は404（BOLA）")
        void itemId越境は404() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/remind", orgAId, itemOrgBId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/remind", orgAId, itemOrgAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. GET .../payments/export（CSVエクスポート・変更系相当: checkAdminOrAbove）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("7. GET .../payments/export（CSVエクスポート）")
    class ExportPayments {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(get("/api/v1/organizations/{id}/payment-items/{itemId}/payments/export", orgAId, itemOrgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403（越境）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(get("/api/v1/organizations/{id}/payment-items/{itemId}/payments/export", orgAId, itemOrgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINだがitemIdが他組織所属は404（BOLA）")
        void itemId越境は404() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(get("/api/v1/organizations/{id}/payment-items/{itemId}/payments/export", orgAId, itemOrgBId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(get("/api/v1/organizations/{id}/payment-items/{itemId}/payments/export", orgAId, itemOrgAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 8. POST .../payments/{paymentId}/refund（Stripe実返金・最重要: checkAdminOrAbove）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("8. POST .../payments/{paymentId}/refund（Stripe実返金）")
    class RefundPayment {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/payments/{pid}/refund",
                            orgAId, itemOrgAId, stripePaymentId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403（越境）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/payments/{pid}/refund",
                            orgAId, itemOrgAId, stripePaymentId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINだがitemIdが他組織所属は404（BOLA）")
        void itemId越境は404() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/payments/{pid}/refund",
                            orgAId, itemOrgBId, stripePaymentId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("組織ADMINはメールで本人承認すると200・Stripe返金が確定する")
        void 承認済みADMINは返金できる() throws Exception {
            new RefundFixture(mockMvc, objectMapper, new TransactionTemplate(transactionManager), em,
                    paymentItemRepository, memberPaymentRepository, outbox, encryption, stripePaymentProvider,
                    redisTemplate).assertApprovedRefund(ScopeType.ORGANIZATION);
        }
    }

    /** 組織とチームの認可試験が同じ承認・Stripe返金の契約を確認する。 */
    record RefundFixture(MockMvc mvc, ObjectMapper mapper, TransactionTemplate transactions, EntityManager em,
                         PaymentItemRepository items, MemberPaymentRepository payments, EmailOutboxRepository outbox,
                         EncryptionService encryption, StripePaymentProvider stripe, StringRedisTemplate redis) {
        private record RefundActor(Long userId, Long permissionGroupId) { }
        private record RefundTarget(ScopeContentFixture fixture, String path, RefundActor refundActor,
                                    Long item, Long payment) {
            Long actor() {
                return refundActor.userId();
            }
        }

        @FunctionalInterface
        private interface RefundRequest {
            ResultActions send(String path, Map<String, String> body) throws Exception;
        }

        void assertApprovedRefund(ScopeType scope) throws Exception {
            assertApprovedRefund(scope, fixture -> new RefundActor(fixture.user(scope == ScopeType.TEAM
                            ? ScopeContentFixture.Actor.ADMIN : ScopeContentFixture.Actor.PARENT_ORG_ADMIN), null),
                    this::verifiedRequest);
        }

        void assertApprovedOrganizationDeputyRefund(boolean delegated, MockMvc secureMvc, AuthTokenService tokens)
                throws Exception {
            assertApprovedRefund(ScopeType.ORGANIZATION, fixture -> {
                Long actor = fixture.user(ScopeContentFixture.Actor.DEPUTY_ADMIN);
                MembershipTestHelper.insertMembership(em, actor, ScopeType.ORGANIZATION, fixture.parentOrgId, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, actor, "DEPUTY_ADMIN", null, fixture.parentOrgId);
                Long group = delegated ? MembershipTestHelper.assignPermissionGroup(em, actor, null, fixture.parentOrgId,
                        "DEPUTY_ADMIN", "MANAGE_CONTENT") : null;
                return new RefundActor(actor, group);
            }, actor -> {
                String bearer = "Bearer " + tokens.issueAccessToken(actor, List.of("USER"));
                return (path, body) -> secureMvc.perform(post(path).header("Authorization", bearer)
                        .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)));
            });
        }

        private void assertApprovedRefund(ScopeType scope, Function<ScopeContentFixture, RefundActor> actorFactory,
                                          Function<Long, RefundRequest> requestFactory) throws Exception {
            // 返金予約と送信は独立TXなので、認可マトリクス用のrollback前提データを破棄し、専用fixtureをcommitする。
            TestTransaction.flagForRollback();
            TestTransaction.end();
            String intent = "pi_scope_refund_" + UUID.randomUUID();
            try (var valkey = PaymentApprovalValkeyFixture.start()) {
                valkey.installOn(redis);
                RefundTarget target = seedRefund(scope, intent, actorFactory);
                try {
                    assertApprovedRefund(target, intent, requestFactory.apply(target.actor()));
                } finally {
                    SecurityContextHolder.clearContext();
                    cleanRefund(target);
                }
            }
        }

        private RefundTarget seedRefund(ScopeType scope, String intent,
                                        Function<ScopeContentFixture, RefundActor> actorFactory) {
            return transactions.execute(tx -> {
                var fixture = ScopeContentFixture.create(em);
                boolean team = scope == ScopeType.TEAM;
                RefundActor actor = actorFactory.apply(fixture);
                em.createNativeQuery("UPDATE users SET email_verified_at = NOW(6) WHERE id = :id")
                        .setParameter("id", actor.userId()).executeUpdate();
                var item = PaymentItemEntity.builder().name("返金対象の年会費").type(PaymentItemType.ANNUAL_FEE)
                        .amount(new BigDecimal("3000.00")).currency("JPY");
                Long scopeId = team ? fixture.teamId : fixture.parentOrgId;
                if (team) item.teamId(scopeId);
                else item.organizationId(scopeId);
                Long itemId = items.saveAndFlush(item.build()).getId();
                Long paymentId = payments.saveAndFlush(MemberPaymentEntity.builder().userId(actor.userId()).paymentItemId(itemId)
                        .amountPaid(new BigDecimal("3000.00")).currency("JPY").paymentMethod(PaymentMethod.STRIPE)
                        .status(PaymentStatus.PAID).stripePaymentIntentId(intent).paidAt(LocalDateTime.now()).build()).getId();
                String path = "/api/v1/" + (team ? "teams" : "organizations") + "/" + scopeId
                        + "/payment-items/" + itemId + "/payments/" + paymentId + "/refund";
                return new RefundTarget(fixture, path, actor, itemId, paymentId);
            });
        }

        private RefundRequest verifiedRequest(Long actor) {
            String jti = UUID.randomUUID().toString();
            var authentication = new UsernamePasswordAuthenticationToken(actor.toString(), null, List.of());
            authentication.setDetails(Map.of("jti", jti));
            SecurityContextHolder.getContext().setAuthentication(authentication);
            var verified = new VerifiedAccessToken(actor, jti, Long.MAX_VALUE);
            return (path, body) -> mvc.perform(post(path).requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, verified)
                    .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)));
        }

        private void assertApprovedRefund(RefundTarget target, String intent, RefundRequest request) throws Exception {
            request.send(target.path(), Map.of()).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));
            verifyNoInteractions(stripe);

            String charge = "ch_scope_refund_test";
            String refund = "re_scope_refund_test";
            var confirmed = new AtomicReference<StripePaymentProvider.ExplicitRefundDetails>();
            given(stripe.retrieveRefundableCharge(intent)).willReturn(
                    new StripePaymentProvider.RefundableCharge(intent, charge, 3000, 0, "jpy", null));
            given(stripe.createExplicitRefund(eq(intent), eq(3000L), eq(target.payment()), eq(target.actor()), anyString()))
                    .willAnswer(call -> {
                        confirmed.set(new StripePaymentProvider.ExplicitRefundDetails(refund, "succeeded", intent,
                                charge, 3000, "jpy", call.getArgument(4), target.payment().toString(), target.actor().toString()));
                        return new StripePaymentProvider.ExplicitRefund(refund, "succeeded");
                    });
            given(stripe.retrieveExplicitRefund(refund)).willAnswer(call -> confirmed.get());

            String root = target.path() + "/approvals";
            var prepared = request.send(root + "/prepare", Map.of()).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.amountMinor").value(3000)).andReturn().getResponse();
            String approval = mapper.readTree(prepared.getContentAsString()).path("data").path("transactionId").asText();
            assertThat(approval).isNotBlank();
            request.send(root + "/email/send", Map.of("transactionId", approval)).andExpect(status().isOk());
            var otp = outbox.findAll().stream().filter(row -> target.actor().equals(row.getUserId()))
                    .filter(row -> "MFA_EMAIL_OTP".equals(row.getTemplateKind())).findFirst().orElseThrow();
            String code = mapper.readTree(encryption.decryptBytes(otp.getPayloadJson())).path("code").asText();
            request.send(root + "/email/verify", Map.of("transactionId", approval, "code", code))
                    .andExpect(status().isOk());

            var response = request.send(target.path(), Map.of("transactionId", approval)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("SUCCEEDED")).andReturn().getResponse();
            String attempt = mapper.readTree(response.getContentAsString()).path("data").path("attemptId").asText();
            assertThat(attempt).isNotBlank();
            verify(stripe).createExplicitRefund(intent, 3000L, target.payment(), target.actor(), "member-refund-" + attempt);
            var payment = payments.findById(target.payment()).orElseThrow();
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
            assertThat(payment.getStripeRefundId()).isEqualTo(refund);
        }

        private void cleanRefund(RefundTarget target) {
            transactions.executeWithoutResult(tx -> {
                em.createNativeQuery("DELETE FROM member_refund_attempts WHERE member_payment_id = :id")
                        .setParameter("id", target.payment()).executeUpdate();
                em.createNativeQuery("DELETE FROM email_outbox WHERE user_id = :id")
                        .setParameter("id", target.actor()).executeUpdate();
                payments.deleteById(target.payment());
                payments.flush();
                items.deleteById(target.item());
                items.flush();
                Long group = target.refundActor().permissionGroupId();
                if (group != null) {
                    for (String table : List.of("user_permission_groups", "permission_group_permissions")) {
                        em.createNativeQuery("DELETE FROM " + table + " WHERE group_id = :id")
                                .setParameter("id", group).executeUpdate();
                    }
                    em.createNativeQuery("DELETE FROM permission_groups WHERE id = :id")
                            .setParameter("id", group).executeUpdate();
                }
                target.fixture().delete(em);
            });
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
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
                                + "VALUES (:email, :emailLookup, 'PAYAUTHZ', 'テスト', 'PAYAUTHZ テスト', 'ACTIVE', "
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
}
