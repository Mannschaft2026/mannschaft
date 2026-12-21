package com.mannschaft.app.payment;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261203-1523: ペイウォール判定（{@code GET /api/v1/content-gates/check}）のロック応答の {@code payable} が、
 * 実データ・実 {@link com.mannschaft.app.payment.service.PaymentBeneficiaryEligibilityGate} で
 * 「閲覧者本人が受益者として購入できるか」になることの契約テスト。
 *
 * <p>金型: {@link PaymentItemPurchaseScopeContractIT}（同一パッケージ・同じ seed の書き方）。
 * {@code @AutoConfigureMockMvc(addFilters=false)} + 実 MySQL + 手動 SecurityContext + {@code MembershipTestHelper}。</p>
 *
 * <p>コンテンツはチーム A の公開（PUBLIC）・公開済みブログ記事で、非所属者でも可視（F00 を通る）。
 * これにチーム A の会費項目のゲート（{@code is_title_hidden=false}）を付け、未払いの閲覧者にはロック応答
 * （200・accessible=false）が返る状態にして、{@code requiredItems[0].payable} だけを観測する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@MockitoBean(types = {StripePaymentProvider.class})
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("ペイウォール判定の payable 契約テスト（CMP-261203-1523）")
class ContentGatePayableContractIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @PersistenceContext private EntityManager em;

    private Long teamAId;
    private Long memberA;
    private Long outsider;
    private Long supporterA;
    private Long guardianOfMember;
    private Long childMemberOfA;
    private Long postId;

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("CGPC チームA");

        Long author = insertUser("cgpc-author@example.com");
        memberA = insertUser("cgpc-member-a@example.com");
        outsider = insertUser("cgpc-outsider@example.com");
        supporterA = insertUser("cgpc-supporter-a@example.com");
        guardianOfMember = insertUser("cgpc-guardian@example.com");
        childMemberOfA = insertUser("cgpc-child-member@example.com");

        MembershipTestHelper.insertMembership(em, author, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberA, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, supporterA, ScopeType.TEAM, teamAId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, childMemberOfA, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        // guardianOfMember・outsider はどこにも所属させない。保護者リンクは APPROVED（子は所属 MEMBER）。
        insertGuardianLink(guardianOfMember, childMemberOfA);

        Long itemId = insertPaymentItem("CGPC 月会費", teamAId);
        postId = insertPublicTeamBlog(teamAId, author);
        em.createNativeQuery("INSERT INTO content_payment_gates (payment_item_id, content_type, content_id, "
                        + "is_title_hidden, created_by, created_at) VALUES (:item, 'POST', :post, 0, :author, NOW())")
                .setParameter("item", itemId).setParameter("post", postId).setParameter("author", author)
                .executeUpdate();

        em.flush();
        em.clear();
    }

    @Test
    @DisplayName("[AC-1] 所属 MEMBER 本人は payable=true")
    void 所属メンバーはpayable() throws Exception {
        check(memberA).andExpect(jsonPath("$.data.requiredItems[0].payable").value(true));
    }

    @Test
    @DisplayName("[AC-2] 非所属者は payable=false（項目名はロック表示として返る）")
    void 非所属者はpayableでない() throws Exception {
        check(outsider)
                .andExpect(jsonPath("$.data.requiredItems[0].name").value("CGPC 月会費"))
                .andExpect(jsonPath("$.data.requiredItems[0].payable").value(false));
    }

    @Test
    @DisplayName("[AC-4] 非所属の保護者（APPROVED の保護者リンク・子は所属 MEMBER）は payable=false。子本人は true")
    void 非所属の保護者はpayableでない() throws Exception {
        check(guardianOfMember).andExpect(jsonPath("$.data.requiredItems[0].payable").value(false));
        check(childMemberOfA).andExpect(jsonPath("$.data.requiredItems[0].payable").value(true));
    }

    @Test
    @DisplayName("[AC-3] 純 SUPPORTER は「会員のみ」ON（既定）で false、OFF にすれば true")
    void 純サポーターは会員のみ設定に従う() throws Exception {
        check(supporterA).andExpect(jsonPath("$.data.requiredItems[0].payable").value(false));

        em.createNativeQuery("INSERT INTO payment_beneficiary_settings "
                        + "(id, team_id, organization_id, beneficiary_member_only, created_at, updated_at) "
                        + "VALUES (UNHEX(REPLACE(UUID(),'-','')), :tid, NULL, 0, NOW(6), NOW(6))")
                .setParameter("tid", teamAId).executeUpdate();
        em.flush();
        em.clear();

        check(supporterA).andExpect(jsonPath("$.data.requiredItems[0].payable").value(true));
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("[陣 A3-2] 決済無効（範囲外の閉鎖中）は有料設定の記事も無料扱い: 未払いでも accessible=true・購入導線なし")
    void 閉鎖中は有料記事も無料扱い() throws Exception {
        for (Long viewer : List.of(memberA, outsider, supporterA)) {
            setAuthentication(viewer);
            mockMvc.perform(get("/api/v1/content-gates/check")
                            .param("contentType", "POST")
                            .param("contentId", String.valueOf(postId)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.accessible").value(true))
                    .andExpect(jsonPath("$.data.titleHidden").value(false))
                    .andExpect(jsonPath("$.data.requiredItems.length()").value(0));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー（seed は PaymentItemPurchaseScopeContractIT と同じ書き方）
    // ═════════════════════════════════════════════════════════════════════

    /** ロック応答（200・accessible=false・titleHidden=false・項目 1 件）であることまで確かめて返す。 */
    private ResultActions check(Long viewer) throws Exception {
        setAuthentication(viewer);
        return mockMvc.perform(get("/api/v1/content-gates/check")
                        .param("contentType", "POST")
                        .param("contentId", String.valueOf(postId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessible").value(false))
                .andExpect(jsonPath("$.data.titleHidden").value(false))
                .andExpect(jsonPath("$.data.requiredItems.length()").value(1));
    }

    private void setAuthentication(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private long insertPublicTeamBlog(Long teamId, Long authorId) {
        BlogPostEntity post = BlogPostEntity.builder().authorId(authorId).teamId(teamId)
                .title("CGPC 会員限定記事").slug("cgpc-" + UUID.randomUUID()).body("本文")
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC).status(PostStatus.PUBLISHED)
                .publishedAt(LocalDateTime.now().minusDays(1)).build();
        em.persist(post);
        em.flush();
        return post.getId();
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
                                + "VALUES (:email, :emailLookup, 'CGPC', 'テスト', 'CGPC テスト', 'ACTIVE', "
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

    private Long insertPaymentItem(String name, Long teamIdParam) {
        em.createNativeQuery(
                        "INSERT INTO payment_items ("
                                + "team_id, organization_id, name, type, amount, currency, "
                                + "is_active, display_order, grace_period_days, is_recurring, created_at, updated_at) "
                                + "VALUES (:tid, NULL, :name, 'MONTHLY_FEE', 1000.00, 'JPY', "
                                + "1, 0, 0, 1, NOW(), NOW())")
                .setParameter("tid", teamIdParam)
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM payment_items WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
