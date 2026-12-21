package com.mannschaft.app.tournament.visibility;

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

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F00 Phase C — {@link TournamentVisibilityResolver} 結合テスト。
 *
 * <p>実 MySQL（Testcontainers）に対し最小限の seed を投入し、Resolver を
 * {@link ContentVisibilityChecker} 経由で呼び出すパターンで status × visibility ×
 * メンバーシップ の各 case を E2E に検証する。直接 Repository 呼びだけだと
 * CGLIB プロキシ罠（{@code @Transactional} の自呼び出しスキップ等）を踏まないため、
 * 必ずファサード経由で検証する。</p>
 *
 * <p>セットアップは {@code MembershipBatchQueryServiceIntegrationTest} の方式を踏襲。
 * すなわち {@code @Transactional} ロールバック方式 + {@code em.createNativeQuery}
 * で users / organizations / roles / user_roles / tournaments を直接 INSERT する。
 * これにより TournamentEntity / tournaments DDL が
 * {@code ddl-auto=create-drop} で生成されたものに依存する形になる。</p>
 *
 * <p>A-3b 知見: tournaments テーブルの NOT NULL 列をすべて明示的に INSERT する
 * （Builder.Default で設定される列も DB INSERT では含めるとよい）。</p>
 *
 * <p>Tournament は組織配下のため scope は常に "ORGANIZATION"。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("TournamentVisibilityResolver 結合テスト")
class TournamentVisibilityResolverIntegrationTest extends AbstractMySqlIntegrationTest {

    @Autowired
    private ContentVisibilityChecker checker;

    @PersistenceContext
    private EntityManager em;

    private Long memberRoleId;
    private Long systemAdminRoleId;
    private Long memberUserId;
    private Long nonMemberUserId;
    private Long sysAdminUserId;
    private Long orgId;

    @BeforeEach
    void setUp() {
        // 1. ロールを直接投入
        // 冪等化: insertRoleIfAbsent 参照（存在確認してから INSERT。INSERT IGNORE は使用禁止）
        insertRoleIfAbsent("SYSTEM_ADMIN", "システム管理者", 1, true);
        insertRoleIfAbsent("MEMBER", "メンバー", 4, false);
        em.flush();

        memberRoleId = ((Number) em.createNativeQuery(
                "SELECT id FROM roles WHERE name = 'MEMBER'").getSingleResult()).longValue();
        systemAdminRoleId = ((Number) em.createNativeQuery(
                "SELECT id FROM roles WHERE name = 'SYSTEM_ADMIN'").getSingleResult()).longValue();

        memberUserId    = insertUser("tn.member@example.com", "山田", "太郎");
        nonMemberUserId = insertUser("tn.nonmember@example.com", "鈴木", "花子");
        sysAdminUserId  = insertUser("tn.sysadmin@example.com", "管理", "者");

        orgId = insertOrganization("TN結合 組織");

        // ORGANIZATION スコープのメンバーシップ
        insertUserRole(memberUserId, memberRoleId, null, orgId);
        insertUserRole(sysAdminUserId, systemAdminRoleId, null, null);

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
     * tournaments テーブルへ最小限の tournament 行を直接 INSERT する。
     *
     * <p>NOT NULL 全列を明示する（A-3b 知見）。Builder.Default 由来の値も
     * DB INSERT では明示的にセットしないと NOT NULL 違反になる。</p>
     *
     * @return 生成された tournament_id
     */
    private Long insertTournament(String name, Long createdBy, String status, String visibility) {
        em.createNativeQuery(
                "INSERT INTO tournaments ("
                        + "organization_id, name, format, sport, "
                        + "win_points, draw_points, loss_points, "
                        + "has_draw, has_sets, has_extra_time, has_penalties, "
                        + "score_unit_label, league_round_type, knockout_legs, "
                        + "visibility, status, version, created_by, "
                        + "created_at, updated_at) "
                        + "VALUES (:orgId, :name, 'LEAGUE', 'SOCCER', "
                        + "3, 1, 0, "
                        + "1, 0, 0, 0, "
                        + "'点', 'SINGLE', 1, "
                        + ":visibility, :status, 0, :createdBy, "
                        + "NOW(), NOW())")
                .setParameter("orgId", orgId)
                .setParameter("name", name)
                .setParameter("status", status)
                .setParameter("visibility", visibility)
                .setParameter("createdBy", createdBy)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                "SELECT id FROM tournaments WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    // =========================================================================
    // シナリオ
    // =========================================================================

    @Test
    @DisplayName("PUBLIC × OPEN は匿名・非メンバー・メンバーすべて閲覧可")
    void public_open_visible_to_all() {
        Long tnId = insertTournament("tn-public-open", memberUserId, "OPEN", "PUBLIC");
        em.flush();
        em.clear();

        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, null)).isTrue();
        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, nonMemberUserId)).isTrue();
        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, memberUserId)).isTrue();
    }

    @Test
    @DisplayName("SCOPE_AFFILIATED × OPEN は所属組織メンバーのみ閲覧可（旧 MEMBERS_ONLY 相当）")
    void scope_affiliated_open_visible_to_member_only() {
        Long tnId = insertTournament("tn-members-open", memberUserId, "OPEN", "SCOPE_AFFILIATED");
        em.flush();
        em.clear();

        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, null)).isFalse();
        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, nonMemberUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, memberUserId)).isTrue();
    }

    @Test
    @DisplayName("DRAFT は作成者本人のみ閲覧可（docs/security/03 §3.6: 所属の無い SYSTEM_ADMIN は非所属と同じ）")
    void draft_visible_to_author_only() {
        Long tnId = insertTournament("tn-draft", memberUserId, "DRAFT", "PUBLIC");
        em.flush();
        em.clear();

        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, null)).isFalse();
        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, nonMemberUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, memberUserId)).isTrue();
        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, sysAdminUserId)).as("所属の無い SYSTEM_ADMIN は §3.6 により不可視").isFalse();
    }

    @Test
    @DisplayName("CANCELLED は ARCHIVED 扱いで、所属中の著者は閲覧可・所属の無い SYSTEM_ADMIN は不可視（戦役 Z-A PR4 のマスター決定: ARCHIVED の閲覧者は著者本人（スコープに所属中）とスコープの DEPUTY_ADMIN 以上だけ）（docs/security/03 §3.6: 所属の無い SYSTEM_ADMIN は非所属と同じ）")
    void cancelled_visible_to_author_in_scope_not_sysadmin() {
        Long tnId = insertTournament("tn-cancelled", memberUserId, "CANCELLED", "PUBLIC");
        em.flush();
        em.clear();

        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, null)).isFalse();
        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, memberUserId)).as("所属中の著者は ARCHIVED 扱いでも閲覧可").isTrue();
        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, nonMemberUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, sysAdminUserId)).as("所属の無い SYSTEM_ADMIN は §3.6 により不可視").isFalse();
    }

    @Test
    @DisplayName("ARCHIVED は所属中の著者は閲覧可・所属の無い SYSTEM_ADMIN は不可視（戦役 Z-A PR4 のマスター決定: ARCHIVED の閲覧者は著者本人（スコープに所属中）とスコープの DEPUTY_ADMIN 以上だけ）（docs/security/03 §3.6: 所属の無い SYSTEM_ADMIN は非所属と同じ）")
    void archived_visible_to_author_in_scope_not_sysadmin() {
        Long tnId = insertTournament("tn-archived", memberUserId, "ARCHIVED", "PUBLIC");
        em.flush();
        em.clear();

        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, memberUserId)).as("所属中の著者は ARCHIVED でも閲覧可").isTrue();
        assertThat(checker.canView(ReferenceType.TOURNAMENT, tnId, sysAdminUserId)).as("所属の無い SYSTEM_ADMIN は §3.6 により不可視").isFalse();
    }

    @Test
    @DisplayName("不存在 ID は誰に対しても false")
    void unknown_id_false() {
        assertThat(checker.canView(ReferenceType.TOURNAMENT, 999_999L, memberUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.TOURNAMENT, 999_999L, sysAdminUserId)).isFalse();
    }

    @Test
    @DisplayName("filterAccessible は SCOPE_AFFILIATED と PUBLIC を所属メンバー視点で正しくフィルタ")
    void filterAccessible_mixed_visibility_for_member() {
        Long t1 = insertTournament("tn-flt-1", memberUserId, "OPEN", "PUBLIC");
        Long t2 = insertTournament("tn-flt-2", memberUserId, "IN_PROGRESS", "SCOPE_AFFILIATED");
        Long t3 = insertTournament("tn-flt-3", memberUserId, "DRAFT", "PUBLIC");
        em.flush();
        em.clear();

        Set<Long> nonMember = checker.filterAccessible(
                ReferenceType.TOURNAMENT, List.of(t1, t2, t3), nonMemberUserId);
        assertThat(nonMember).containsExactly(t1);

        Set<Long> member = checker.filterAccessible(
                ReferenceType.TOURNAMENT, List.of(t1, t2, t3), memberUserId);
        assertThat(member).containsExactlyInAnyOrder(t1, t2, t3); // t3 は author 自身

        Set<Long> sysAdmin = checker.filterAccessible(
                ReferenceType.TOURNAMENT, List.of(t1, t2, t3), sysAdminUserId);
        // §3.6: 所属の無い SYSTEM_ADMIN は非所属と同じ（PUBLIC だけ）。
        assertThat(sysAdmin).containsExactly(t1);
    }

    // =========================================================================
    // PARTICIPANTS_ONLY（CUSTOM 軸）— 集合版 SQL（findTournamentIdsWithActiveMemberOfAnyParticipantTeam）の実 MySQL 検証
    // =========================================================================

    private Long insertDivision(Long tournamentId, String name) {
        em.createNativeQuery(
                "INSERT INTO tournament_divisions (tournament_id, name, level, promotion_slots, "
                        + "relegation_slots, playoff_promotion_slots, sort_order, created_at, updated_at) "
                        + "VALUES (:tid, :name, 1, 0, 0, 0, 0, NOW(), NOW())")
                .setParameter("tid", tournamentId)
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM tournament_divisions WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private void insertParticipant(Long divisionId, Long teamId, String status) {
        em.createNativeQuery(
                "INSERT INTO tournament_participants (division_id, team_id, status, joined_at) "
                        + "VALUES (:d, :t, :st, NOW())")
                .setParameter("d", divisionId)
                .setParameter("t", teamId)
                .setParameter("st", status)
                .executeUpdate();
    }

    private void insertTeamMembership(Long userId, Long teamId, String roleKind, boolean left) {
        em.createNativeQuery(
                "INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, left_at, "
                        + "created_at, updated_at) "
                        + "VALUES (:u, 'TEAM', :t, :rk, NOW(), " + (left ? "NOW()" : "NULL") + ", NOW(), NOW())")
                .setParameter("u", userId)
                .setParameter("t", teamId)
                .setParameter("rk", roleKind)
                .executeUpdate();
    }

    @Test
    @DisplayName("PARTICIPANTS_ONLY: 参加チームの active member・SUPPORTER は可視、left 済み・別チーム・status 非対象・匿名は不可視")
    void participantsOnly_set_query_matrix_on_real_mysql() {
        Long userActive = insertUser("po.active@example.com", "参加", "一");
        Long userSupporter = insertUser("po.supporter@example.com", "参加", "二");
        Long userLeft = insertUser("po.left@example.com", "脱退", "三");
        Long userOtherTeam = insertUser("po.other@example.com", "別", "四");
        Long userWithdrawnTeam = insertUser("po.withdrawn@example.com", "撤退", "五");
        long teamIn = 880_001L;
        long teamOther = 880_002L;
        long teamWithdrawn = 880_003L;

        Long tn = insertTournament("tn-po-main", memberUserId, "OPEN", "PARTICIPANTS_ONLY");
        Long div = insertDivision(tn, "po-div-main");
        insertParticipant(div, teamIn, "REGISTERED");
        insertParticipant(div, teamWithdrawn, "WITHDRAWN");
        insertTeamMembership(userActive, teamIn, "MEMBER", false);
        insertTeamMembership(userSupporter, teamIn, "SUPPORTER", false);
        insertTeamMembership(userLeft, teamIn, "MEMBER", true);
        insertTeamMembership(userOtherTeam, teamOther, "MEMBER", false);
        insertTeamMembership(userWithdrawnTeam, teamWithdrawn, "MEMBER", false);
        em.flush();
        em.clear();

        assertThat(checker.filterAccessible(ReferenceType.TOURNAMENT, List.of(tn), userActive)).containsExactly(tn);
        assertThat(checker.filterAccessible(ReferenceType.TOURNAMENT, List.of(tn), userSupporter)).containsExactly(tn);
        assertThat(checker.filterAccessible(ReferenceType.TOURNAMENT, List.of(tn), userLeft)).isEmpty();
        assertThat(checker.filterAccessible(ReferenceType.TOURNAMENT, List.of(tn), userOtherTeam)).isEmpty();
        assertThat(checker.filterAccessible(ReferenceType.TOURNAMENT, List.of(tn), userWithdrawnTeam)).isEmpty();
        assertThat(checker.filterAccessible(ReferenceType.TOURNAMENT, List.of(tn), null)).isEmpty();
        // 所属の無い SystemAdmin は参加チーム外の利用者と同じく不可視（基底の高速パスは戦役 Z-A PR4 で撤去。§3.6）
        assertThat(checker.filterAccessible(ReferenceType.TOURNAMENT, List.of(tn), sysAdminUserId))
                .as("§3.6: 所属の無い SYSTEM_ADMIN は別チームの利用者と同一")
                .isEqualTo(checker.filterAccessible(ReferenceType.TOURNAMENT, List.of(tn), userOtherTeam))
                .isEmpty();
        assertThat(checker.canView(ReferenceType.TOURNAMENT, tn, sysAdminUserId)).isFalse();
    }

    @Test
    @DisplayName("PARTICIPANTS_ONLY 複数大会: 集合版が大会ごとに正しく振り分ける（戻り型の Long 正規化の実機確認）")
    void participantsOnly_batch_over_multiple_tournaments() {
        Long user = insertUser("po.multi@example.com", "複数", "六");
        long teamA = 880_011L;
        long teamB = 880_012L;
        Long t1 = insertTournament("tn-po-multi-1", memberUserId, "OPEN", "PARTICIPANTS_ONLY");
        Long t2 = insertTournament("tn-po-multi-2", memberUserId, "OPEN", "PARTICIPANTS_ONLY");
        Long t3 = insertTournament("tn-po-multi-3", memberUserId, "OPEN", "PARTICIPANTS_ONLY");
        insertParticipant(insertDivision(t1, "po-multi-div-1"), teamA, "ACTIVE");
        insertParticipant(insertDivision(t2, "po-multi-div-2"), teamB, "REGISTERED");
        insertParticipant(insertDivision(t3, "po-multi-div-3"), teamB, "REGISTERED");
        insertTeamMembership(user, teamA, "MEMBER", false);
        em.flush();
        em.clear();

        assertThat(checker.filterAccessible(ReferenceType.TOURNAMENT, List.of(t1, t2, t3), user))
                .containsExactly(t1);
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
