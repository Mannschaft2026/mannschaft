package com.mannschaft.app.gallery.visibility;

import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F00 Phase D-β — {@link PhotoAlbumVisibilityResolver} 結合テスト。
 *
 * <p>実 MySQL（Testcontainers）に対し最小限の seed を投入し、Resolver と
 * {@link ContentVisibilityChecker} を組み立てた上で AlbumVisibility 3 値
 * (ALL_MEMBERS / ADMIN_ONLY) の可視性判定を検証する。</p>
 *
 * <p>{@code SurveyVisibilityResolverIntegrationTest} の方式を踏襲する。
 * すなわち {@code @Transactional} ロールバック方式 + {@code em.createNativeQuery}
 * で users / organizations / teams / team_org_memberships / roles / user_roles
 * および photo_albums を直接 INSERT する。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("PhotoAlbumVisibilityResolver 結合テスト")
class PhotoAlbumVisibilityResolverIntegrationTest extends AbstractMySqlIntegrationTest {

    @Autowired
    private ContentVisibilityChecker checker;

    @PersistenceContext
    private EntityManager em;

    private Long memberRoleId;
    private Long adminRoleId;
    private Long systemAdminRoleId;
    private Long memberUserId;
    private Long nonMemberUserId;
    private Long adminUserId;
    private Long deputyUserId;
    private Long sysAdminUserId;
    private Long teamId;
    private Long orgId;

    @BeforeEach
    void setUp() {
        // 冪等化: insertRoleIfAbsent 参照（存在確認してから INSERT。INSERT IGNORE は使用禁止）
        insertRoleIfAbsent("SYSTEM_ADMIN", "システム管理者", 1, true);
        insertRoleIfAbsent("ADMIN", "管理者", 2, false);
        insertRoleIfAbsent("DEPUTY_ADMIN", "副管理者", 3, false);
        insertRoleIfAbsent("MEMBER", "メンバー", 4, false);
        em.flush();

        memberRoleId = ((Number) em.createNativeQuery(
                "SELECT id FROM roles WHERE name = 'MEMBER'").getSingleResult()).longValue();
        adminRoleId = ((Number) em.createNativeQuery(
                "SELECT id FROM roles WHERE name = 'ADMIN'").getSingleResult()).longValue();
        systemAdminRoleId = ((Number) em.createNativeQuery(
                "SELECT id FROM roles WHERE name = 'SYSTEM_ADMIN'").getSingleResult()).longValue();

        memberUserId  = insertUser("pa.member@example.com",    "山田", "太郎");
        nonMemberUserId = insertUser("pa.nonmember@example.com", "鈴木", "花子");
        adminUserId   = insertUser("pa.admin@example.com",     "佐藤", "次郎");
        sysAdminUserId = insertUser("pa.sysadmin@example.com", "管理", "者");

        deputyUserId  = insertUser("pa.deputy@example.com",    "田中", "三郎");

        orgId  = insertOrganization("PA結合 組織");
        teamId = insertTeam("PA結合 チーム");
        insertTeamOrgMembership(teamId, orgId);

        insertUserRole(memberUserId,   memberRoleId,      teamId, null);
        insertUserRole(adminUserId,    adminRoleId,       teamId, null);
        insertUserRole(sysAdminUserId, systemAdminRoleId, null,   null);

        // F00.5 以降: memberships テーブルにも挿入（MembershipBatchQueryService が参照する）
        insertMembership(memberUserId, "TEAM", teamId, "MEMBER");
        insertMembership(adminUserId,  "TEAM", teamId, "MEMBER");
        insertMembership(deputyUserId, "TEAM", teamId, "MEMBER");
        MembershipTestHelper.insertUserRole(em, deputyUserId, "DEPUTY_ADMIN", teamId, null);

        em.flush();
        em.clear();
    }

    private Long insertUser(String email, String lastName, String firstName) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                "INSERT INTO users ("
                        + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, "
                        + "online_visibility, dm_receive_from, encryption_key_version, "
                        + "locale, timezone, reporting_restricted, follow_list_visibility, "
                        + "care_notification_enabled, offline_only, "
                        + "created_at, updated_at) "
                        + "VALUES (:email, :emailLookup, :ln, :fn, :dn, 'ACTIVE', "
                        + "1, 1, 1, "
                        + "'NOBODY', 'ANYONE', 1, "
                        + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                        + "1, 0, "
                        + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .setParameter("ln", lastName)
                .setParameter("fn", firstName)
                .setParameter("dn", lastName + " " + firstName)
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                "SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, created_at, updated_at) "
                        + "VALUES (:name, 'PUBLIC', 1, 0, 0, CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                "SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private void insertTeamOrgMembership(Long tid, Long oid) {
        em.createNativeQuery(
                "INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                        + "VALUES (:tid, :oid, 'ACTIVE', NOW(), NOW())")
                .setParameter("tid", tid)
                .setParameter("oid", oid)
                .executeUpdate();
    }

    private void insertUserRole(Long uid, Long roleId, Long teamIdParam, Long orgIdParam) {
        em.createNativeQuery(
                "INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, updated_at) "
                        + "VALUES (:uid, :rid, :tid, :oid, NOW(), NOW())")
                .setParameter("uid", uid)
                .setParameter("rid", roleId)
                .setParameter("tid", teamIdParam)
                .setParameter("oid", orgIdParam)
                .executeUpdate();
    }

    /**
     * memberships テーブルに入会レコードを挿入する（F00.5 以降のデータモデル）。
     *
     * @param uid       user_id
     * @param scopeType "TEAM" または "ORGANIZATION"
     * @param scopeId   team_id または organization_id
     * @param roleKind  "MEMBER" または "SUPPORTER"
     */
    private void insertMembership(Long uid, String scopeType, Long scopeId, String roleKind) {
        em.createNativeQuery(
                "INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, created_at, updated_at) "
                        + "VALUES (:uid, :scopeType, :scopeId, :roleKind, NOW(), NOW(), NOW())")
                .setParameter("uid", uid)
                .setParameter("scopeType", scopeType)
                .setParameter("scopeId", scopeId)
                .setParameter("roleKind", roleKind)
                .executeUpdate();
    }

    /**
     * photo_albums テーブルに最小 NOT NULL 全列を直接 INSERT する。
     *
     * @param title      アルバムタイトル（一意キーとして利用）
     * @param createdBy  作成者 user_id
     * @param visibility visibility 文字列（'ALL_MEMBERS' / 'SUPPORTERS_AND_ABOVE' / 'ADMIN_ONLY'）
     * @param scopeTeamId  team_id ({@code null} 可)
     * @param scopeOrgId   organization_id ({@code null} 可)
     * @return 生成された photo_album_id
     */
    private Long insertPhotoAlbum(String title, Long createdBy, String visibility,
                                   Long scopeTeamId, Long scopeOrgId) {
        em.createNativeQuery(
                "INSERT INTO photo_albums ("
                        + "team_id, organization_id, title, visibility, "
                        + "allow_member_upload, allow_download, photo_count, "
                        + "created_by, created_at, updated_at) "
                        + "VALUES (:tid, :oid, :title, :visibility, "
                        + "0, 1, 0, "
                        + ":createdBy, NOW(), NOW())")
                .setParameter("tid", scopeTeamId)
                .setParameter("oid", scopeOrgId)
                .setParameter("title", title)
                .setParameter("visibility", visibility)
                .setParameter("createdBy", createdBy)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                "SELECT id FROM photo_albums WHERE title = :title")
                .setParameter("title", title)
                .getSingleResult()).longValue();
    }

    // =========================================================================
    // ALL_MEMBERS シナリオ（MEMBERS_ONLY に正規化）
    // =========================================================================

    @Test
    @DisplayName("ALL_MEMBERS + TEAM スコープ — チームメンバーは閲覧可、非メンバーは不可")
    void all_members_album_team_member_can_view() {
        Long albumId = insertPhotoAlbum(
                "pa-all-members", memberUserId, "ALL_MEMBERS", teamId, null);
        em.flush();
        em.clear();

        // チームメンバーは可視
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, albumId, memberUserId)).isTrue();
        // 管理者もメンバーなので可視
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, albumId, adminUserId)).isTrue();
        // 非メンバーは不可視
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, albumId, nonMemberUserId)).isFalse();
        // 匿名不可視
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, albumId, null)).isFalse();
        // docs/security/03 §3.6: 所属の無い SYSTEM_ADMIN は非所属と同じで不可視（高速パスは戦役 Z-A PR4 で撤去）
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, albumId, sysAdminUserId)).isFalse();
    }

    // =========================================================================
    // ADMIN_ONLY シナリオ（管理者と副管理者。CMP-261230-0622）
    // =========================================================================

    @Test
    @DisplayName("ADMIN_ONLY + TEAM スコープ — 一般メンバーは閲覧不可、管理者・副管理者は可視")
    void admins_only_album_non_admin_cannot_view() {
        Long albumId = insertPhotoAlbum(
                "pa-admin-only", adminUserId, "ADMIN_ONLY", teamId, null);
        em.flush();
        em.clear();

        // 一般メンバーは不可視
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, albumId, memberUserId)).isFalse();
        // 非メンバーも不可視
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, albumId, nonMemberUserId)).isFalse();
        // 匿名不可視
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, albumId, null)).isFalse();
        // ADMIN・DEPUTY_ADMIN ロール所持者は可視
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, albumId, adminUserId)).isTrue();
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, albumId, deputyUserId)).isTrue();
        // docs/security/03 §3.6: 所属の無い SYSTEM_ADMIN は非所属と同じで不可視（高速パスは戦役 Z-A PR4 で撤去）
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, albumId, sysAdminUserId)).isFalse();
    }

    // =========================================================================
    // 不存在 ID シナリオ
    // =========================================================================

    @Test
    @DisplayName("不存在 ID は false（IDOR 防止 §11.3）")
    void unknown_id_false() {
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, 999_999L, memberUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, 999_999L, sysAdminUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.PHOTO_ALBUM, 999_999L, null)).isFalse();
    }

    private void insertRoleIfAbsent(String name, String displayName, int priority, boolean isSystem) {
        // 冪等化: roles はグローバル参照テーブルのため、既存なら再利用し二重INSERTしない
        // （同一 name の重複INSERTは roles の UNIQUE 制約違反になる。INSERT IGNORE は
        // 重複キー以外にもデータ切り詰め・NOT NULL違反等の異常を警告に格下げして黙って
        // 通してしまうため使用禁止。CI shard 再編成で同居テストが変わり得るため
        // 事前に SELECT で存在確認する）。
        Number existingRoleCount = (Number) em.createNativeQuery("SELECT COUNT(*) FROM roles WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult();
        if (existingRoleCount.longValue() > 0) {
            return;
        }
        em.createNativeQuery(
                        "INSERT INTO roles (name, display_name, priority, is_system, created_at, updated_at) "
                                + "VALUES (:name, :dn, :priority, :sys, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("dn", displayName)
                .setParameter("priority", priority)
                .setParameter("sys", isSystem ? 1 : 0)
                .executeUpdate();
    }

}
