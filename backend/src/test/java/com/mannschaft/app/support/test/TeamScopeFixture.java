package com.mannschaft.app.support.test;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import jakarta.persistence.EntityManager;

import java.util.UUID;

/**
 * チーム業務画面の契約 IT で共通に使う舞台（チーム A・B と、役割ごとの利用者）。
 *
 * <p>実 Security・実 MySQL で「ADMIN / 一般 MEMBER / SUPPORTER / 他チームの ADMIN / SYSTEM_ADMIN（無所属・チーム所属）」を
 * 横断するために、同じ舞台を各ドメインの IT へ配る。所属は {@link MembershipTestHelper} で張る。</p>
 */
public final class TeamScopeFixture {

    private final EntityManager em;
    private final String suffix = UUID.randomUUID().toString().substring(0, 8);

    public final Long teamA;
    public final Long teamB;
    /** チーム A の ADMIN（MEMBER 種別で在籍）。 */
    public final Long admin;
    /** チーム A の一般 MEMBER。氏名は「山田 太郎」。 */
    public final Long member;
    /** チーム A の別の一般 MEMBER。氏名は「佐藤 花子」。 */
    public final Long otherMember;
    /** チーム A の SUPPORTER。 */
    public final Long supporter;
    /** チーム B の ADMIN（チーム A からは部外者）。 */
    public final Long teamBAdmin;
    /** どのチームにも居ない SYSTEM_ADMIN。 */
    public final Long systemAdmin;
    /** チーム A に MEMBER で在籍する SYSTEM_ADMIN（チームの管理ロールは無い）。 */
    public final Long systemAdminMember;

    public TeamScopeFixture(EntityManager em, String template) {
        this(em, template, null, null);
    }

    /** 親のPRIMARY独立照会を使う契約では、事前に確定済みのチームを使える。 */
    public TeamScopeFixture(EntityManager em, String template, Long committedTeamA, Long committedTeamB) {
        this.em = em;
        teamA = committedTeamA == null ? insertTeam("業務画面 A " + suffix, template) : committedTeamA;
        teamB = committedTeamB == null ? insertTeam("業務画面 B " + suffix, template) : committedTeamB;
        admin = insertUser("管理", "一郎");
        member = insertUser("山田", "太郎");
        otherMember = insertUser("佐藤", "花子");
        supporter = insertUser("応援", "次郎");
        teamBAdmin = insertUser("他所", "三郎");
        systemAdmin = insertUser("運営", "四郎");
        systemAdminMember = insertUser("運営", "五郎");
        join(admin, teamA, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamA, null);
        join(member, teamA, RoleKind.MEMBER);
        join(otherMember, teamA, RoleKind.MEMBER);
        join(supporter, teamA, RoleKind.SUPPORTER);
        join(teamBAdmin, teamB, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, teamBAdmin, "ADMIN", teamB, null);
        MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null);
        MembershipTestHelper.insertUserRole(em, systemAdminMember, "SYSTEM_ADMIN", null, null);
        join(systemAdminMember, teamA, RoleKind.MEMBER);
        em.flush();
        em.clear();
    }

    public void join(Long userId, Long teamId, RoleKind kind) {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, kind);
    }

    /** チームから脱退させる（在籍の行に left_at を入れる）。 */
    public void leave(Long userId, Long teamId) {
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() "
                        + "WHERE user_id = :u AND scope_type = 'TEAM' AND scope_id = :t")
                .setParameter("u", userId).setParameter("t", teamId).executeUpdate();
        em.flush();
        em.clear();
    }

    public Long insertUser(String lastName, String firstName) {
        String email = "tsf-" + UUID.randomUUID() + "@example.com";
        var columns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users ("
                        + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, "
                        + "online_visibility, dm_receive_from, encryption_key_version, "
                        + "locale, timezone, reporting_restricted, follow_list_visibility, "
                        + "care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:email, :lookup, :last, :first, 'ニックネーム', 'ACTIVE', "
                        + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", columns.ciphertext())
                .setParameter("lookup", columns.lookup())
                .setParameter("last", lastName)
                .setParameter("first", firstName)
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name, String template) {
        em.createNativeQuery("INSERT INTO teams (name, template, visibility, supporter_enabled, version, member_count, "
                        + "slug, created_at, updated_at) VALUES (:name, :template, 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('c-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("template", template)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }
}
