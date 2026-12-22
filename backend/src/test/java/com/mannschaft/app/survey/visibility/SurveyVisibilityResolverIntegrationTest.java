package com.mannschaft.app.survey.visibility;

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

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F00 Phase C — {@link SurveyVisibilityResolver} 結合テスト。
 *
 * <p>実 MySQL（Testcontainers）に対し最小限の seed を投入し、Resolver と
 * {@link ContentVisibilityChecker} を組み立てた上で CUSTOM 3 値
 * (AFTER_RESPONSE / AFTER_CLOSE / VIEWERS_ONLY) と status × visibility 合成を
 * 包括的に検証する。</p>
 *
 * <p>{@code MembershipBatchQueryServiceIntegrationTest} および
 * {@code EventVisibilityResolverIntegrationTest} の方式を踏襲する。
 * すなわち {@code @Transactional} ロールバック方式 + {@code em.createNativeQuery}
 * で users / organizations / teams / team_org_memberships / roles / user_roles
 * および surveys / survey_responses / survey_result_viewers を直接 INSERT する。</p>
 *
 * <p>Docker が利用できない環境（ローカル Docker 未起動時など）では {@code @EnabledIf}
 * によりスキップされる。CI 環境では Docker が利用可能なため全テストが実行される。</p>
 */
@Transactional
@DisplayName("SurveyVisibilityResolver 結合テスト")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class SurveyVisibilityResolverIntegrationTest extends AbstractMySqlIntegrationTest {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Autowired
    private ContentVisibilityChecker checker;

    @PersistenceContext
    private EntityManager em;

    private Long memberRoleId;
    private Long adminRoleId;
    private Long systemAdminRoleId;
    private Long memberUserId;
    private Long adminUserId;
    private Long viewerUserId;
    private Long nonMemberUserId;
    private Long sysAdminUserId;
    private Long teamId;
    private Long orgId;

    @BeforeEach
    void setUp() {
        // 冪等化: insertRoleIfAbsent 参照（存在確認してから INSERT。INSERT IGNORE は使用禁止）
        insertRoleIfAbsent("SYSTEM_ADMIN", "システム管理者", 1, true);
        insertRoleIfAbsent("ADMIN", "管理者", 2, false);
        insertRoleIfAbsent("MEMBER", "メンバー", 4, false);
        em.flush();

        memberRoleId = ((Number) em.createNativeQuery(
                "SELECT id FROM roles WHERE name = 'MEMBER'").getSingleResult()).longValue();
        adminRoleId = ((Number) em.createNativeQuery(
                "SELECT id FROM roles WHERE name = 'ADMIN'").getSingleResult()).longValue();
        systemAdminRoleId = ((Number) em.createNativeQuery(
                "SELECT id FROM roles WHERE name = 'SYSTEM_ADMIN'").getSingleResult()).longValue();

        memberUserId = insertUser("sv.member@example.com", "山田", "太郎");
        adminUserId = insertUser("sv.admin@example.com", "佐藤", "次郎");
        viewerUserId = insertUser("sv.viewer@example.com", "高橋", "三郎");
        nonMemberUserId = insertUser("sv.nonmember@example.com", "鈴木", "花子");
        sysAdminUserId = insertUser("sv.sysadmin@example.com", "管理", "者");

        orgId = insertOrganization("SV結合 組織");
        teamId = insertTeam("SV結合 チーム");
        insertTeamOrgMembership(teamId, orgId);

        insertUserRole(memberUserId, memberRoleId, teamId, null);
        insertUserRole(adminUserId, adminRoleId, teamId, null);
        insertUserRole(viewerUserId, memberRoleId, teamId, null);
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

    private void insertTeamOrgMembership(Long teamId, Long orgId) {
        em.createNativeQuery(
                "INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                        + "VALUES (:tid, :oid, 'ACTIVE', NOW(), NOW())")
                .setParameter("tid", teamId)
                .setParameter("oid", orgId)
                .executeUpdate();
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
     * surveys テーブルへ最小 NOT NULL 全列を直接 INSERT する。
     *
     * @param expiresAt 締切日時 ({@code null} 可)
     * @return 生成された survey_id
     */
    private Long insertSurvey(String title, Long createdBy, String status, String resultsVisibility,
                              LocalDateTime expiresAt) {
        String expiresExpr = expiresAt == null ? "NULL" : "'" + expiresAt.format(DT_FMT) + "'";
        em.createNativeQuery(
                "INSERT INTO surveys ("
                        + "scope_type, scope_id, title, status, "
                        + "is_anonymous, allow_multiple_submissions, results_visibility, "
                        + "distribution_mode, unresponded_visibility, auto_post_to_timeline, "
                        + "manual_remind_count, response_count, target_count, "
                        + "version, created_by, expires_at, "
                        + "created_at, updated_at) "
                        + "VALUES ('TEAM', :scopeId, :title, :status, "
                        + "0, 0, :resultsVisibility, "
                        + "'ALL', 'CREATOR_AND_ADMIN', 0, "
                        + "0, 0, 0, "
                        + "0, :createdBy, " + expiresExpr + ", "
                        + "NOW(), NOW())")
                .setParameter("scopeId", teamId)
                .setParameter("title", title)
                .setParameter("status", status)
                .setParameter("resultsVisibility", resultsVisibility)
                .setParameter("createdBy", createdBy)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                "SELECT id FROM surveys WHERE title = :title")
                .setParameter("title", title)
                .getSingleResult()).longValue();
    }

    /**
     * survey_result_viewers に limited リスト登録する。
     */
    private void insertResultViewer(Long surveyId, Long userId) {
        em.createNativeQuery(
                "INSERT INTO survey_result_viewers (survey_id, user_id, created_at) "
                        + "VALUES (:sid, :uid, NOW())")
                .setParameter("sid", surveyId)
                .setParameter("uid", userId)
                .executeUpdate();
    }

    /**
     * survey_questions に最小設問を 1 件投入し、その question_id を返す。
     * survey_responses が question_id NOT NULL 制約を持つため必要。
     */
    private Long insertQuestion(Long surveyId) {
        em.createNativeQuery(
                "INSERT INTO survey_questions ("
                        + "survey_id, question_text, question_type, "
                        + "is_required, display_order, "
                        + "created_at) "
                        + "VALUES (:sid, '質問', 'FREE_TEXT', 0, 0, NOW())")
                .setParameter("sid", surveyId)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                "SELECT id FROM survey_questions WHERE survey_id = :sid ORDER BY id DESC LIMIT 1")
                .setParameter("sid", surveyId)
                .getSingleResult()).longValue();
    }

    /**
     * survey_responses に「回答済み」レコードを 1 件投入する。
     */
    private void insertResponse(Long surveyId, Long questionId, Long userId) {
        em.createNativeQuery(
                "INSERT INTO survey_responses (survey_id, question_id, user_id, text_response, created_at, updated_at) "
                        + "VALUES (:sid, :qid, :uid, '回答テキスト', NOW(), NOW())")
                .setParameter("sid", surveyId)
                .setParameter("qid", questionId)
                .setParameter("uid", userId)
                .executeUpdate();
    }

    // =========================================================================
    // ADMINS_ONLY シナリオ (CUSTOM ではない、Mapper 直結)
    // =========================================================================

    @Test
    @DisplayName("ADMINS_ONLY × PUBLISHED は ADMIN のみ閲覧可")
    void admins_only_visible_to_admin_only() {
        Long surveyId = insertSurvey("sv-admin", memberUserId, "PUBLISHED", "ADMINS_ONLY", null);
        em.flush();
        em.clear();

        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, null)).isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, nonMemberUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, memberUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, adminUserId)).isTrue();
        // docs/security/03 §3.6: 所属の無い SYSTEM_ADMIN は非所属と同じで不可視（高速パスは戦役 Z-A PR4 で撤去）
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, sysAdminUserId)).as("§3.6: 所属の無い SYSTEM_ADMIN は非所属と同じで不可視").isFalse();
    }

    // =========================================================================
    // CUSTOM: AFTER_RESPONSE
    // =========================================================================

    @Test
    @DisplayName("AFTER_RESPONSE — 回答済み MEMBER のみ閲覧可、未回答者は不可視")
    void after_response_visible_only_to_responded() {
        Long surveyId = insertSurvey("sv-after-resp", memberUserId, "PUBLISHED", "AFTER_RESPONSE", null);
        Long questionId = insertQuestion(surveyId);
        insertResponse(surveyId, questionId, memberUserId);
        em.flush();
        em.clear();

        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, memberUserId)).isTrue();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, viewerUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, null)).isFalse();
        // docs/security/03 §3.6: 所属の無い SYSTEM_ADMIN は非所属と同じで不可視（高速パスは戦役 Z-A PR4 で撤去）
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, sysAdminUserId)).as("§3.6: 所属の無い SYSTEM_ADMIN は非所属と同じで不可視").isFalse();
    }

    // =========================================================================
    // CUSTOM: AFTER_CLOSE
    // =========================================================================

    /**
     * <p><b>期待値の是正（Issue #2774）</b>: 本テストは元々「締切後は<b>誰でも</b>可視」
     * （非所属者・未認証も {@code true}）を固定していたが、これは所属確認が判定に入っていない
     * という欠陥そのものを仕様として写し取ったものであった。締切を過ぎていることは可視の
     * <b>必要条件であって十分条件ではない</b>という不変条件に合わせ、
     * 「所属者は可視・非所属者は不可視」へ改めた（変更は当該 2 行の期待値のみ）。</p>
     */
    @Test
    @DisplayName("AFTER_CLOSE — expiresAt が過去なら所属者のみ閲覧可、未来なら一般ユーザー不可視")
    void after_close_visibility() {
        Long expiredId = insertSurvey("sv-after-close-expired", memberUserId, "CLOSED",
                "AFTER_CLOSE", LocalDateTime.now().minusHours(1));
        Long activeId = insertSurvey("sv-after-close-active", memberUserId, "PUBLISHED",
                "AFTER_CLOSE", LocalDateTime.now().plusHours(1));
        em.flush();
        em.clear();

        // 締切後: 当該スコープの所属者のみ可視（未認証・非所属は不可視）
        assertThat(checker.canView(ReferenceType.SURVEY, expiredId, null)).isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, expiredId, memberUserId)).isTrue();
        assertThat(checker.canView(ReferenceType.SURVEY, expiredId, nonMemberUserId)).isFalse();

        // 未締切: 一般ユーザーは不可視。所属の無い SYSTEM_ADMIN も §3.6 により不可視（高速パスは戦役 Z-A PR4 で撤去）
        assertThat(checker.canView(ReferenceType.SURVEY, activeId, memberUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, activeId, nonMemberUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, activeId, sysAdminUserId)).as("§3.6: 所属の無い SYSTEM_ADMIN は非所属と同じで不可視").isFalse();
    }

    @Test
    @DisplayName("AFTER_CLOSE — expiresAt = NULL は fail-closed（所属の無い SYSTEM_ADMIN も §3.6 により不可視）")
    void after_close_no_expires_fail_closed() {
        Long surveyId = insertSurvey("sv-after-close-null", memberUserId, "PUBLISHED",
                "AFTER_CLOSE", null);
        em.flush();
        em.clear();

        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, memberUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, null)).isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, sysAdminUserId)).as("§3.6: 所属の無い SYSTEM_ADMIN は非所属と同じで不可視").isFalse();
    }

    // =========================================================================
    // CUSTOM: VIEWERS_ONLY
    // =========================================================================

    @Test
    @DisplayName("VIEWERS_ONLY — survey_result_viewers に登録ユーザーのみ閲覧可")
    void viewers_only_visible_to_registered() {
        Long surveyId = insertSurvey("sv-viewers", memberUserId, "PUBLISHED", "VIEWERS_ONLY", null);
        insertResultViewer(surveyId, viewerUserId);
        em.flush();
        em.clear();

        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, viewerUserId)).isTrue();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, memberUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, null)).isFalse();
        // docs/security/03 §3.6: 所属の無い SYSTEM_ADMIN は非所属と同じで不可視（高速パスは戦役 Z-A PR4 で撤去）
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, sysAdminUserId)).as("§3.6: 所属の無い SYSTEM_ADMIN は非所属と同じで不可視").isFalse();
    }

    // =========================================================================
    // status × visibility 合成
    // =========================================================================

    @Test
    @DisplayName("DRAFT は作成者本人のみ閲覧可（docs/security/03 §3.6: 所属の無い SYSTEM_ADMIN は非所属と同じ）")
    void draft_visible_to_author_only() {
        Long surveyId = insertSurvey("sv-draft", memberUserId, "DRAFT", "ADMINS_ONLY", null);
        em.flush();
        em.clear();

        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, null)).isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, nonMemberUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, memberUserId)).isTrue();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, sysAdminUserId)).as("§3.6: 所属の無い SYSTEM_ADMIN は非所属と同じで不可視").isFalse();
    }

    @Test
    @DisplayName("ARCHIVED × ADMINS_ONLY はスコープの ADMIN だけ閲覧可（著者でも MEMBER は visibility 軸で不可）・所属の無い SYSTEM_ADMIN は不可視（戦役 Z-A PR4 のマスター決定: ARCHIVED の閲覧者は著者本人（スコープに所属中）とスコープの DEPUTY_ADMIN 以上だけ）（§3.6）")
    void archived_admins_only_visible_to_scope_admin_only() {
        Long surveyId = insertSurvey("sv-archived", memberUserId, "ARCHIVED", "ADMINS_ONLY", null);
        em.flush();
        em.clear();

        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, memberUserId))
                .as("status 軸は所属中の著者を通すが、visibility 軸（ADMINS_ONLY）で MEMBER の著者は不可").isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, adminUserId)).as("スコープの ADMIN（DEPUTY_ADMIN 以上）は ARCHIVED を閲覧可").isTrue();
        assertThat(checker.canView(ReferenceType.SURVEY, surveyId, sysAdminUserId)).as("§3.6: 所属の無い SYSTEM_ADMIN は非所属と同じで不可視").isFalse();
    }

    // =========================================================================
    // 不存在 / バッチ
    // =========================================================================

    @Test
    @DisplayName("不存在 ID は誰に対しても false")
    void unknown_id_false() {
        assertThat(checker.canView(ReferenceType.SURVEY, 999_999L, memberUserId)).isFalse();
        assertThat(checker.canView(ReferenceType.SURVEY, 999_999L, sysAdminUserId)).isFalse();
    }

    @Test
    @DisplayName("filterAccessible は CUSTOM 混在でも正しくフィルタする")
    void filterAccessible_mixed_custom() {
        Long s1 = insertSurvey("sv-flt-1", memberUserId, "PUBLISHED", "ADMINS_ONLY", null);
        Long s2 = insertSurvey("sv-flt-2", memberUserId, "CLOSED", "AFTER_CLOSE",
                LocalDateTime.now().minusHours(1));
        Long s3 = insertSurvey("sv-flt-3", memberUserId, "PUBLISHED", "VIEWERS_ONLY", null);
        insertResultViewer(s3, viewerUserId);
        em.flush();
        em.clear();

        // viewerUserId (MEMBER, viewers 登録あり) → s2(締切後で誰でも可視) と s3(viewers) のみ
        Set<Long> viewerSet = checker.filterAccessible(
                ReferenceType.SURVEY, List.of(s1, s2, s3), viewerUserId);
        assertThat(viewerSet).containsExactlyInAnyOrder(s2, s3);

        // adminUserId → 全件。s1 は ADMIN 閾値、s2 は締切後、s3 は名簿に無いが
        // 設計書 F05.4 L116 / L1625-1628 の上位条件（優先順 2 = ADMIN+ は results_visibility を
        // 無視してフルアクセス）で貫通する（CMP-041 五番隊で明示化）。
        // 「名簿判定はロール閾値と直交する」という不変条件は、上の viewerUserId（一般 MEMBER）の
        // アサーションが引き続き固定している（名簿に無い s1 は見えない）。
        Set<Long> adminSet = checker.filterAccessible(
                ReferenceType.SURVEY, List.of(s1, s2, s3), adminUserId);
        assertThat(adminSet)
                .as("ADMIN は上位条件により VIEWERS_ONLY も貫通する")
                .containsExactlyInAnyOrder(s1, s2, s3);

        // §3.6: 所属の無い SYSTEM_ADMIN は非所属と同じ（高速パスは戦役 Z-A PR4 で撤去）。
        // s2（締切後の AFTER_CLOSE）も「所属者のみ」なので見えない。
        Set<Long> sysAdminSet = checker.filterAccessible(
                ReferenceType.SURVEY, List.of(s1, s2, s3), sysAdminUserId);
        assertThat(sysAdminSet).isEmpty();
    }
}
