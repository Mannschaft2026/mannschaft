package com.mannschaft.app.payment;

import com.mannschaft.app.support.test.MembershipTestHelper;

import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.hamcrest.Matchers.nullValue;

/**
 * GET /api/v1/me/payments の領収書一覧向け回帰契約（試練 / red 先行）。
 *
 * <p>領収書一覧画面は、既存の {@code MemberPaymentResponse} 9 項目を利用しながら
 * {@code paymentItem.name} と {@code scope.name} を表示する。支払済み履歴を実 MySQL に保存し、
 * 実 SecurityFilterChain・Controller・DTO 変換・ページングを MockMvc 経由で観測して、画面側の白画面を防ぐ。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("自分の支払い一覧 領収書表示契約（実MySQL・MockMvc）")
class MyPaymentReceiptListContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private PaymentItemRepository paymentItemRepository;

    @Autowired
    private MemberPaymentRepository memberPaymentRepository;

    @Autowired
    private AuthTokenService authTokenService;

    @PersistenceContext
    private EntityManager em;

    private Long callerUserId;
    private Long otherUserId;
    private Long paymentItemId;
    private Long organizationItemId;

    @BeforeEach
    void setUp() {
        callerUserId = insertUser("my-payment-receipt-caller@example.com");
        otherUserId = insertUser("my-payment-receipt-other@example.com");
        Long teamId = insertTeam("領収書一覧 契約チーム");
        Long organizationId = insertOrganization("領収書一覧 契約組織");

        paymentItemId = paymentItemRepository.save(PaymentItemEntity.builder()
                .teamId(teamId)
                .name("2026年度 会費")
                .type(PaymentItemType.ANNUAL_FEE)
                .amount(new BigDecimal("1234.56"))
                .currency("JPY")
                .build()).getId();
        organizationItemId = paymentItemRepository.save(PaymentItemEntity.builder()
                .organizationId(organizationId).name("組織の年会費").type(PaymentItemType.ANNUAL_FEE)
                .amount(new BigDecimal("4321.00")).currency("JPY").build()).getId();

        savePaidPayment(callerUserId, paymentItemId, LocalDateTime.of(2026, 10, 2, 12, 0));
        savePaidPayment(callerUserId, paymentItemId, LocalDateTime.of(2026, 10, 1, 12, 0));
        savePaidPayment(otherUserId, paymentItemId, LocalDateTime.of(2026, 10, 3, 12, 0));
        em.flush();
        em.clear();
    }

    @Test
    @DisplayName("支払済みの本人履歴だけをページングし、既存9項目と領収書表示名を返す")
    void 支払済み本人履歴をページングして領収書表示名を返す() throws Exception {
        mockMvc.perform(getMyPaymentsAsCaller(1, 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.total").value(2))
                .andExpect(jsonPath("$.meta.page").value(1))
                .andExpect(jsonPath("$.meta.size").value(1))
                .andExpect(jsonPath("$.meta.totalPages").value(2))
                .andExpect(jsonPath("$.data.length()").value(1))
                // 既存 MemberPaymentResponse の9項目（互換性）
                .andExpect(jsonPath("$.data[0].id").isNumber())
                .andExpect(jsonPath("$.data[0].userId").value(callerUserId))
                .andExpect(jsonPath("$.data[0].userName").value("領収書 利用者"))
                .andExpect(jsonPath("$.data[0].paymentItemId").value(paymentItemId))
                .andExpect(jsonPath("$.data[0].paymentMethod").value("CASH"))
                .andExpect(jsonPath("$.data[0].money.amountPaid").value(1234.56))
                .andExpect(jsonPath("$.data[0].money.currency").value("JPY"))
                .andExpect(jsonPath("$.data[0].statusInfo.status").value("PAID"))
                .andExpect(jsonPath("$.data[0].refund").exists())
                .andExpect(jsonPath("$.data[0].audit").exists())
                // 領収書画面が直接描画する追加情報
                .andExpect(jsonPath("$.data[0].paymentItem.id").value(paymentItemId))
                .andExpect(jsonPath("$.data[0].paymentItem.name").value("2026年度 会費"))
                .andExpect(jsonPath("$.data[0].paymentItem.type").value("ANNUAL_FEE"))
                .andExpect(jsonPath("$.data[0].paymentItem.amount").value(1234.56))
                .andExpect(jsonPath("$.data[0].paymentItem.currency").value("JPY"))
                .andExpect(jsonPath("$.data[0].scope.type").value("TEAM"))
                .andExpect(jsonPath("$.data[0].scope.id").isNumber())
                .andExpect(jsonPath("$.data[0].scope.name").value("領収書一覧 契約チーム"));
    }

    @Test
    @DisplayName("組織スコープの支払済み履歴にも組織名を付加する")
    void 組織スコープの支払済み履歴に組織名を付加する() throws Exception {
        savePaidPayment(callerUserId, organizationItemId, LocalDateTime.of(2026, 10, 4, 12, 0));
        em.flush();
        mockMvc.perform(getMyPaymentsAsCaller(0, 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].paymentItem.id").value(organizationItemId))
                .andExpect(jsonPath("$.data[0].scope.type").value("ORGANIZATION"))
                .andExpect(jsonPath("$.data[0].scope.name").value("領収書一覧 契約組織"));
    }

    @Test
    @DisplayName("項目が物理的に失われた歴史行も一覧に残し、表示文脈はnullにする")
    void 項目が失われた歴史行も一覧に残す() throws Exception {
        savePaidPayment(callerUserId, 999_999L, LocalDateTime.of(2026, 10, 5, 12, 0));
        em.flush();
        mockMvc.perform(getMyPaymentsAsCaller(0, 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].paymentItemId").value(999_999L))
                .andExpect(jsonPath("$.data[0].paymentItem").doesNotExist())
                .andExpect(jsonPath("$.data[0].scope").doesNotExist());
    }

    @Test
    @DisplayName("論理削除済みの支払い項目もnative履歴文脈から名前を返す")
    void 論理削除済み項目も名前を返す() throws Exception {
        em.createNativeQuery("UPDATE payment_items SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", paymentItemId).executeUpdate();
        em.flush();

        mockMvc.perform(getMyPaymentsAsCaller(1, 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].paymentItem.name").value("2026年度 会費"));
    }

    @Test
    @DisplayName("論理削除済みスコープでは履歴のscope objectを残し、名前だけnullにする")
    void 論理削除済みスコープでは名前だけnullにする() throws Exception {
        em.createNativeQuery("UPDATE teams SET deleted_at = NOW() WHERE id = (SELECT team_id FROM payment_items WHERE id = :id)")
                .setParameter("id", paymentItemId).executeUpdate();
        em.flush();

        mockMvc.perform(getMyPaymentsAsCaller(1, 1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].scope").exists())
                .andExpect(jsonPath("$.data[0].scope.id").isNumber())
                .andExpect(jsonPath("$.data[0].scope.name").hasJsonPath())
                .andExpect(jsonPath("$.data[0].scope.name").value(nullValue()));
    }

    @Test
    @DisplayName("未認証ではSecurityFilterChainが401で遮断する")
    void 未認証では401() throws Exception {
        mockMvc.perform(get("/api/v1/me/payments"))
                .andExpect(status().isUnauthorized());
    }

    private void savePaidPayment(Long userId, Long itemId, LocalDateTime paidAt) {
        memberPaymentRepository.save(MemberPaymentEntity.builder()
                .userId(userId)
                .paymentItemId(itemId)
                .amountPaid(new BigDecimal("1234.56"))
                .currency("JPY")
                .paymentMethod(PaymentMethod.CASH)
                .status(PaymentStatus.PAID)
                .validFrom(LocalDate.of(2026, 10, 1))
                .paidAt(paidAt)
                .build());
    }

    private MockHttpServletRequestBuilder getMyPaymentsAsCaller(int page, int size) {
        return get("/api/v1/me/payments")
                .param("page", Integer.toString(page))
                .param("size", Integer.toString(size))
                .header("Authorization", "Bearer " + authTokenService.issueAccessToken(callerUserId, List.of("USER")));
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("""
                INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status,
                    is_searchable, handle_searchable, contact_approval_required,
                    online_visibility, dm_receive_from, encryption_key_version,
                    locale, timezone, reporting_restricted, follow_list_visibility,
                    care_notification_enabled, offline_only, created_at, updated_at)
                VALUES (:email, :emailLookup, '領収書', '利用者', '領収書 利用者', 'ACTIVE',
                    1, 1, 1, 'NOBODY', 'ANYONE', 1,
                    'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())
                """).setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery("""
                INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug,
                    created_at, updated_at)
                VALUES (:name, 'PUBLIC', 1, 0, 0,
                    CONCAT('receipt-contract-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())
                """).setParameter("name", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private Long insertOrganization(String name) {
        em.createNativeQuery("""
                INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, supporter_enabled,
                    version, slug, created_at, updated_at)
                VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0,
                    CONCAT('receipt-contract-org-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())
                """).setParameter("name", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }
}
