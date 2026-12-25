package com.mannschaft.app.safetycheck;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

/**
 * 安否確認の統合テスト用の利用者・スコープ一式（CMP-261225-1334）。
 *
 * <p>対象者（回答できる人）は {@link #expectedTargets()} の4人。残りは「数えてはいけない人」で、
 * 旧実装（{@code user_roles} の行数だけを数える）とは人数も顔ぶれも食い違うように組んである。</p>
 *
 * @param scopeType      スコープ種別
 * @param scopeId        スコープの数値 ID
 * @param slug           スコープの公開 slug
 * @param adminId        対象: ADMIN ＋ 在籍
 * @param memberAId      対象: 在籍（MEMBER）。locale は en
 * @param memberBId      対象: 在籍（MEMBER）。アバターあり
 * @param supporterId    対象: 在籍（SUPPORTER）
 * @param guestId        対象外: 明示の GUEST ロール（在籍行があっても GUEST）
 * @param roleOnlyId     対象外: DEPUTY_ADMIN ロールだけで在籍が無い（回答できない）
 * @param leftMemberId   対象外: 退会済みの在籍
 * @param outsiderId     対象外: 無所属
 */
record SafetyCheckTestFixtures(
        ScopeType scopeType, Long scopeId, String slug,
        Long adminId, Long memberAId, Long memberBId, Long supporterId,
        Long guestId, Long roleOnlyId, Long leftMemberId, Long outsiderId) {

    static final String AVATAR_KEY = "users/safety-check-it/avatar.png";

    static SafetyCheckTestFixtures create(EntityManager em, ScopeType scopeType) {
        String nonce = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String slug = "sc-" + nonce;
        Long scopeId = insertScope(em, scopeType, slug);

        Long adminId = insertUser(em, nonce, "admin", "ja");
        Long memberAId = insertUser(em, nonce, "member-a", "en");
        Long memberBId = insertUser(em, nonce, "member-b", "ja");
        Long supporterId = insertUser(em, nonce, "supporter", "ja");
        Long guestId = insertUser(em, nonce, "guest", "ja");
        Long roleOnlyId = insertUser(em, nonce, "role-only", "ja");
        Long leftMemberId = insertUser(em, nonce, "left", "ja");
        Long outsiderId = insertUser(em, nonce, "outsider", "ja");

        em.createNativeQuery("UPDATE users SET avatar_url = :key WHERE id = :id")
                .setParameter("key", AVATAR_KEY).setParameter("id", memberBId).executeUpdate();

        for (Long member : List.of(adminId, memberAId, memberBId, guestId, leftMemberId)) {
            MembershipTestHelper.insertMembership(em, member, scopeType, scopeId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, supporterId, scopeType, scopeId, RoleKind.SUPPORTER);
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() "
                        + "WHERE user_id = :uid AND scope_type = :st AND scope_id = :sid")
                .setParameter("uid", leftMemberId).setParameter("st", scopeType.name())
                .setParameter("sid", scopeId).executeUpdate();

        insertRole(em, adminId, "ADMIN", scopeType, scopeId);
        insertRole(em, guestId, "GUEST", scopeType, scopeId);
        insertRole(em, roleOnlyId, "DEPUTY_ADMIN", scopeType, scopeId);

        return new SafetyCheckTestFixtures(scopeType, scopeId, slug, adminId, memberAId, memberBId, supporterId,
                guestId, roleOnlyId, leftMemberId, outsiderId);
    }

    /** 実際に回答できる人＝分母・未回答者・通知先の共通の集合。 */
    List<Long> expectedTargets() {
        return List.of(adminId, memberAId, memberBId, supporterId);
    }

    /** コミットして使ったテストの後始末。このスコープの行と、自分が作った利用者だけを消す。 */
    void deleteCommitted(JdbcTemplate jdbc) {
        String scope = scopeType.name();
        String ofScope = "JOIN safety_checks c ON %s = c.id WHERE c.scope_type = ? AND c.scope_id = ?";
        jdbc.update("DELETE n FROM notifications n " + ofScope.formatted("n.source_id")
                + " AND n.source_type = 'SAFETY_CHECK'", scope, scopeId);
        jdbc.update("DELETE r FROM safety_responses r " + ofScope.formatted("r.safety_check_id"), scope, scopeId);
        jdbc.update("DELETE FROM org_wide_safety_checks WHERE organization_id = ? AND ? = 'ORGANIZATION'",
                scopeId, scope);
        jdbc.update("DELETE FROM safety_checks WHERE scope_type = ? AND scope_id = ?", scope, scopeId);
        jdbc.update("DELETE FROM memberships WHERE scope_type = ? AND scope_id = ?", scope, scopeId);
        boolean team = scopeType == ScopeType.TEAM;
        jdbc.update("DELETE FROM user_roles WHERE " + (team ? "team_id" : "organization_id") + " = ?", scopeId);
        jdbc.update("DELETE FROM " + (team ? "teams" : "organizations") + " WHERE id = ?", scopeId);
        for (Long userId : List.of(adminId, memberAId, memberBId, supporterId, guestId, roleOnlyId, leftMemberId,
                outsiderId)) {
            jdbc.update("DELETE FROM users WHERE id = ?", userId);
        }
    }

    /** 画面のリンク先（実在するページ）。 */
    String expectedActionUrl(Long safetyCheckId) {
        String base = scopeType == ScopeType.TEAM ? "/teams/" : "/organizations/";
        return base + slug + "/safety?check=" + safetyCheckId;
    }

    static String displayName(String role) {
        return "安否 " + role;
    }

    private static void insertRole(EntityManager em, Long userId, String role, ScopeType scopeType, Long scopeId) {
        boolean team = scopeType == ScopeType.TEAM;
        MembershipTestHelper.insertUserRole(em, userId, role, team ? scopeId : null, team ? null : scopeId);
    }

    private static Long insertScope(EntityManager em, ScopeType scopeType, String slug) {
        if (scopeType == ScopeType.TEAM) {
            em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, "
                            + "slug, created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                    .setParameter("name", slug).setParameter("slug", slug).executeUpdate();
            return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                    .setParameter("slug", slug).getSingleResult()).longValue();
        }
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("name", slug).setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private static Long insertUser(EntityManager em, String nonce, String role, String locale) {
        String email = "safety-" + nonce + "-" + role + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users ("
                        + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, "
                        + "online_visibility, dm_receive_from, encryption_key_version, "
                        + "locale, timezone, reporting_restricted, follow_list_visibility, "
                        + "care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:email, :emailLookup, '安否', 'テスト', :displayName, 'ACTIVE', "
                        + "1, 1, 1, 'NOBODY', 'ANYONE', 1, :locale, 'Asia/Tokyo', 0, 'PUBLIC', "
                        + "1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .setParameter("displayName", displayName(role))
                .setParameter("locale", locale)
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
