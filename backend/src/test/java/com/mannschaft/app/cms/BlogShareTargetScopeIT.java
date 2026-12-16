package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261202-1737 個人ブログ記事の共有先検証（試練）。
 *
 * <p>sharePost（{@code POST /api/v1/users/me/blog/posts/{id}/share}）は従来、共有先のチーム・組織が存在するかも
 * 作者がそこに所属しているかも見ず、他テナントや存在しない ID にも 201 で共有行ができた。
 * 裁可: 共有先は作者が正式メンバー以上（MEMBER 以上）で所属するチーム・組織に限る。
 * 不在・未所属・論理削除済み・アーカイブ済み・SUPPORTER のみは区別できない同一の 404
 * （チーム CMS_024・組織 CMS_025）に畳み、存在オラクルにしない。</p>
 *
 * <p>CMP-261202-1740 の検証（個人用の共有経路はチーム・組織の記事を不存在と同一の 404 CMS_001 で拒む）も
 * {@link ScopedPostRejected} に含む。</p>
 *
 * <p>実 Security フィルタ・実 MySQL を通す。「同一」は不存在 ID の応答との status・{@code error.code}・
 * {@code error.message} の完全一致で判定する。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-1737 ブログ共有先の存在・所属検証／CMP-261202-1740 個人記事専用（試練）")
class BlogShareTargetScopeIT extends AbstractMySqlIntegrationTest {

    private static final String MY_POSTS = "/api/v1/users/me/blog/posts";
    private static final long MISSING_ID = 99_999L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long authorId;
    private Long sysAdminId;
    private Long postId;

    /** 作者が MEMBER で所属するチーム・組織。 */
    private Long memberTeamId;
    private Long memberOrgId;
    /** 作者が ADMIN（かつ在籍）のチーム・組織。 */
    private Long adminTeamId;
    private Long adminOrgId;
    /** 作者が SUPPORTER でしか所属しないチーム・組織。 */
    private Long supporterTeamId;
    private Long supporterOrgId;
    /** 作者が所属しない他テナントのチーム・組織。 */
    private Long foreignTeamId;
    private Long foreignOrgId;
    /** 作者は MEMBER だが論理削除済み。 */
    private Long deletedTeamId;
    private Long deletedOrgId;
    /** 作者は MEMBER だがアーカイブ済み。 */
    private Long archivedTeamId;
    private Long archivedOrgId;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        authorId = saveUser("author");
        sysAdminId = saveUser("sysadmin");
        Long otherUserId = saveUser("other");

        memberTeamId = team("member");
        memberOrgId = org("member");
        adminTeamId = team("admin");
        adminOrgId = org("admin");
        supporterTeamId = team("supporter");
        supporterOrgId = org("supporter");
        foreignTeamId = team("foreign");
        foreignOrgId = org("foreign");
        deletedTeamId = team("deleted");
        deletedOrgId = org("deleted");
        archivedTeamId = team("archived");
        archivedOrgId = org("archived");

        MembershipTestHelper.insertMembership(em, authorId, ScopeType.TEAM, memberTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.ORGANIZATION, memberOrgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, authorId, "ADMIN", adminTeamId, null);
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.TEAM, adminTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, authorId, "ADMIN", null, adminOrgId);
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.ORGANIZATION, adminOrgId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.TEAM, supporterTeamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.ORGANIZATION, supporterOrgId,
                RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.TEAM, deletedTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.ORGANIZATION, deletedOrgId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.TEAM, archivedTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.ORGANIZATION, archivedOrgId, RoleKind.MEMBER);
        // 他人だけが所属する他テナント
        MembershipTestHelper.insertMembership(em, otherUserId, ScopeType.TEAM, foreignTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, otherUserId, ScopeType.ORGANIZATION, foreignOrgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, sysAdminId, "SYSTEM_ADMIN", null, null);

        em.createNativeQuery("UPDATE teams SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", deletedTeamId).executeUpdate();
        em.createNativeQuery("UPDATE organizations SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", deletedOrgId).executeUpdate();
        em.createNativeQuery("UPDATE teams SET archived_at = NOW() WHERE id = :id")
                .setParameter("id", archivedTeamId).executeUpdate();
        em.createNativeQuery("UPDATE organizations SET archived_at = NOW() WHERE id = :id")
                .setParameter("id", archivedOrgId).executeUpdate();

        postId = personalDraftOf(authorId);
        em.flush();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 正式メンバー以上で所属する共有先は 201
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("作者が MEMBER 以上で所属する共有先は 201")
    class Accepted {

        @Test
        @DisplayName("MEMBER で所属するチームへの共有は 201 で行ができる")
        void MEMBERのチームは201() throws Exception {
            assertThat(shareTeam(memberTeamId, authorId).getResponse().getStatus()).isEqualTo(201);
            assertThat(shareCount(postId)).isEqualTo(1);
        }

        @Test
        @DisplayName("MEMBER で所属する組織への共有は 201 で行ができる")
        void MEMBERの組織は201() throws Exception {
            assertThat(shareOrg(memberOrgId, authorId).getResponse().getStatus()).isEqualTo(201);
            assertThat(shareCount(postId)).isEqualTo(1);
        }

        @Test
        @DisplayName("ADMIN で所属するチーム・組織への共有は 201")
        void ADMINは201() throws Exception {
            assertThat(shareTeam(adminTeamId, authorId).getResponse().getStatus()).isEqualTo(201);
            assertThat(shareOrg(adminOrgId, authorId).getResponse().getStatus()).isEqualTo(201);
            assertThat(shareCount(postId)).isEqualTo(2);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 拒否は不存在と同一の 404、共有行は作られない
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("共有先が不在・未所属・削除済み・アーカイブ済み・SUPPORTER は同一の 404 で共有行を作らない")
    class Rejected {

        @Test
        @DisplayName("チーム: 存在しない ID の応答は 404 CMS_024")
        void 不在チームは404() throws Exception {
            Outcome missing = outcome(shareTeam(MISSING_ID, authorId));
            assertThat(missing.status()).isEqualTo(404);
            assertThat(missing.code()).isEqualTo("CMS_024");
            assertThat(shareCount(postId)).isZero();
        }

        @Test
        @DisplayName("組織: 存在しない ID の応答は 404 CMS_025")
        void 不在組織は404() throws Exception {
            Outcome missing = outcome(shareOrg(MISSING_ID, authorId));
            assertThat(missing.status()).isEqualTo(404);
            assertThat(missing.code()).isEqualTo("CMS_025");
            assertThat(shareCount(postId)).isZero();
        }

        @Test
        @DisplayName("チーム: 他テナント・SUPPORTER のみ・論理削除済み・アーカイブ済みは不在と本文まで同一の 404")
        void チームの拒否は不在と同一() throws Exception {
            Outcome missing = outcome(shareTeam(MISSING_ID, authorId));
            for (Long target : List.of(foreignTeamId, supporterTeamId, deletedTeamId, archivedTeamId)) {
                assertThat(outcome(shareTeam(target, authorId))).as("team " + target).isEqualTo(missing);
            }
            assertThat(shareCount(postId)).isZero();
        }

        @Test
        @DisplayName("組織: 他テナント・SUPPORTER のみ・論理削除済み・アーカイブ済みは不在と本文まで同一の 404")
        void 組織の拒否は不在と同一() throws Exception {
            Outcome missing = outcome(shareOrg(MISSING_ID, authorId));
            for (Long target : List.of(foreignOrgId, supporterOrgId, deletedOrgId, archivedOrgId)) {
                assertThat(outcome(shareOrg(target, authorId))).as("org " + target).isEqualTo(missing);
            }
            assertThat(shareCount(postId)).isZero();
        }

        @Test
        @DisplayName("SYSTEM_ADMIN でも所属していない共有先へは共有できない")
        void システム管理者でも未所属は404() throws Exception {
            Long adminPost = personalDraftOf(sysAdminId);
            assertThat(outcome(share(adminPost, Map.of("teamId", memberTeamId), sysAdminId)).status())
                    .isEqualTo(404);
            assertThat(outcome(share(adminPost, Map.of("organizationId", memberOrgId), sysAdminId)).status())
                    .isEqualTo(404);
            assertThat(shareCount(adminPost)).isZero();
        }

        @Test
        @DisplayName("チームと組織を同時指定したら、共有先の適否に関わらず同一の 400 で共有行は作られない（CMP-261202-1738）")
        void 同時指定は適否に関わらず400() throws Exception {
            Outcome first = null;
            for (Long[] pair : List.of(
                    new Long[]{memberTeamId, memberOrgId},
                    new Long[]{memberTeamId, foreignOrgId},
                    new Long[]{foreignTeamId, memberOrgId},
                    new Long[]{foreignTeamId, foreignOrgId},
                    new Long[]{MISSING_ID, MISSING_ID})) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("teamId", pair[0]);
                body.put("organizationId", pair[1]);
                Outcome actual = outcome(share(postId, body, authorId));
                assertThat(actual.status()).as("pair " + List.of(pair)).isEqualTo(400);
                if (first == null) {
                    first = actual;
                }
                assertThat(actual).as("存在オラクルにならない: " + List.of(pair)).isEqualTo(first);
            }
            assertThat(shareCount(postId)).isZero();
        }

        @Test
        @DisplayName("他人の記事の ID を指しても、拒否の応答は共有先の適否だけで決まり記事の存否を漏らさない")
        void 記事の存否に依らず同一() throws Exception {
            Outcome onMissingPost = outcome(share(999_999_999L, Map.of("teamId", foreignTeamId), authorId));
            Outcome onRealPost = outcome(share(postId, Map.of("teamId", foreignTeamId), authorId));
            assertThat(onRealPost).isEqualTo(onMissingPost);
            assertThat(onRealPost.status()).isEqualTo(404);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // CMP-261202-1740 個人用の共有経路はチーム・組織の記事を受け付けない
    // ═════════════════════════════════════════════════════════════════════

    /**
     * CMP-261202-1740: {@code /users/me/blog/posts/{id}/share} は個人記事専用。チーム・組織の記事 ID を渡されたら、
     * 誰が送っても・記事がどの状態でも、不存在の記事 ID と区別できない同一の 404 CMS_001 を返し、共有行を作らない。
     * 判定順は共有先の門（CMS_024/025）が先、記事の門（存在＋個人スコープ）が後。
     */
    @Nested
    @DisplayName("CMP-261202-1740 個人用の共有経路はチーム・組織の記事を不存在と同一の 404 CMS_001 で拒む")
    class ScopedPostRejected {

        private static final long MISSING_POST_ID = 999_999_999L;

        /** 記事の属するチーム・組織（作者は両方に MEMBER で所属）。 */
        private Long scopeTeamId;
        private Long scopeOrgId;
        /** 在テナントの操作者が MEMBER で所属する共有先。 */
        private Long commonTeamId;
        private Long commonOrgId;

        private Long teamAdminId;
        private Long teamDeputyId;
        private Long teamMemberId;
        private Long orgAdminId;
        private Long orgDeputyId;
        private Long orgMemberId;
        /** 記事のスコープに所属しない他テナントの利用者（foreignTeam/foreignOrg に MEMBER）。 */
        private Long foreignerId;

        @BeforeEach
        void setUpScopes() {
            scopeTeamId = team("scope");
            scopeOrgId = org("scope");
            commonTeamId = team("common");
            commonOrgId = org("common");

            teamAdminId = saveUser("tadmin");
            teamDeputyId = saveUser("tdeputy");
            teamMemberId = saveUser("tmember");
            orgAdminId = saveUser("oadmin");
            orgDeputyId = saveUser("odeputy");
            orgMemberId = saveUser("omember");
            foreignerId = saveUser("foreigner");

            MembershipTestHelper.insertMembership(em, authorId, ScopeType.TEAM, scopeTeamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, authorId, ScopeType.ORGANIZATION, scopeOrgId, RoleKind.MEMBER);
            for (Long id : List.of(teamAdminId, teamDeputyId, teamMemberId)) {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, scopeTeamId, RoleKind.MEMBER);
            }
            MembershipTestHelper.insertUserRole(em, teamAdminId, "ADMIN", scopeTeamId, null);
            MembershipTestHelper.insertUserRole(em, teamDeputyId, "DEPUTY_ADMIN", scopeTeamId, null);
            for (Long id : List.of(orgAdminId, orgDeputyId, orgMemberId)) {
                MembershipTestHelper.insertMembership(em, id, ScopeType.ORGANIZATION, scopeOrgId, RoleKind.MEMBER);
            }
            MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, scopeOrgId);
            MembershipTestHelper.insertUserRole(em, orgDeputyId, "DEPUTY_ADMIN", null, scopeOrgId);

            // 共有先: 在テナントの操作者と SYSTEM_ADMIN は common に、他テナントの利用者は foreign に MEMBER で所属。
            for (Long id : List.of(authorId, teamAdminId, teamDeputyId, teamMemberId,
                    orgAdminId, orgDeputyId, orgMemberId, sysAdminId)) {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, commonTeamId, RoleKind.MEMBER);
                MembershipTestHelper.insertMembership(em, id, ScopeType.ORGANIZATION, commonOrgId, RoleKind.MEMBER);
            }
            MembershipTestHelper.insertMembership(em, foreignerId, ScopeType.TEAM, foreignTeamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, foreignerId, ScopeType.ORGANIZATION, foreignOrgId,
                    RoleKind.MEMBER);
            em.flush();
        }

        @Test
        @DisplayName("AC-1/3/4: チーム記事（論理削除済みを含む）は作者・ADMIN・DEPUTY_ADMIN・MEMBER・他テナント・SYSTEM_ADMIN の誰が、"
                + "どの状態の記事を、チーム・組織のどちらへ共有しようとしても不存在と本文まで同一の 404 CMS_001。行は増えない")
        void チーム記事は誰でも不存在と同一() throws Exception {
            assertAllRejectedLikeMissing(ScopeType.TEAM, scopeTeamId, List.of(
                    authorId, teamAdminId, teamDeputyId, teamMemberId, foreignerId, sysAdminId));
        }

        @Test
        @DisplayName("AC-2/3/4: 組織記事（論理削除済みを含む）は作者・ADMIN・DEPUTY_ADMIN・MEMBER・他テナント・SYSTEM_ADMIN の誰が、"
                + "どの状態の記事を、チーム・組織のどちらへ共有しようとしても不存在と本文まで同一の 404 CMS_001。行は増えない")
        void 組織記事は誰でも不存在と同一() throws Exception {
            assertAllRejectedLikeMissing(ScopeType.ORGANIZATION, scopeOrgId, List.of(
                    authorId, orgAdminId, orgDeputyId, orgMemberId, foreignerId, sysAdminId));
        }

        @Test
        @DisplayName("AC-5: チーム・組織記事 ID＋不適格な共有先（未所属・不在）は不存在の記事 ID＋同じ共有先と同一の 404 CMS_024/025。"
                + "入力の形が不正（未指定・両方指定）も不存在の記事 ID と同一の 400 COMMON_001")
        void 共有先の門が先() throws Exception {
            List<Long> scopedPosts = List.of(
                    postOf(ScopeType.TEAM, scopeTeamId, PostStatus.PUBLISHED, Visibility.PUBLIC, pastTime()),
                    postOf(ScopeType.ORGANIZATION, scopeOrgId, PostStatus.PUBLISHED, Visibility.PUBLIC, pastTime()));
            List<Map<String, Long>> badTargets = List.of(
                    Map.of("teamId", foreignTeamId), Map.of("teamId", MISSING_ID),
                    Map.of("organizationId", foreignOrgId), Map.of("organizationId", MISSING_ID));
            long before = totalShareCount();
            for (Map<String, Long> target : badTargets) {
                Outcome missing = outcome(share(MISSING_POST_ID, target, authorId));
                assertThat(missing.status()).as("target " + target).isEqualTo(404);
                assertThat(missing.code()).as("target " + target)
                        .isEqualTo(target.containsKey("teamId") ? "CMS_024" : "CMS_025");
                for (Long scopedPost : scopedPosts) {
                    assertThat(outcome(share(scopedPost, target, authorId)))
                            .as("post " + scopedPost + " target " + target).isEqualTo(missing);
                }
            }
            // 入力の形が不正（未指定・両方指定）は 400 COMMON_001 で、これも記事の存否・スコープに依らず同一
            Map<String, Object> both = new LinkedHashMap<>();
            both.put("teamId", commonTeamId);
            both.put("organizationId", commonOrgId);
            for (Map<String, ?> badBody : List.of(Map.<String, Object>of(), both)) {
                Outcome missing = outcome(share(MISSING_POST_ID, badBody, authorId));
                assertThat(missing.status()).as("body " + badBody).isEqualTo(400);
                assertThat(missing.code()).as("body " + badBody).isEqualTo("COMMON_001");
                for (Long scopedPost : scopedPosts) {
                    assertThat(outcome(share(scopedPost, badBody, authorId)))
                            .as("post " + scopedPost + " body " + badBody).isEqualTo(missing);
                }
            }
            assertThat(totalShareCount()).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-6: 未ログインは個人・チーム・組織記事のいずれも不存在の記事 ID と同一の 401、行は増えない")
        void 未ログインは全スコープ401() throws Exception {
            List<Long> posts = List.of(
                    postId,
                    postOf(ScopeType.TEAM, scopeTeamId, PostStatus.PUBLISHED, Visibility.PUBLIC, pastTime()),
                    postOf(ScopeType.ORGANIZATION, scopeOrgId, PostStatus.PUBLISHED, Visibility.PUBLIC, pastTime()));
            long before = totalShareCount();
            Outcome missing = outcome(shareAnonymously(MISSING_POST_ID));
            assertThat(missing.status()).isEqualTo(401);
            for (Long target : posts) {
                assertThat(outcome(shareAnonymously(target))).as("post " + target).isEqualTo(missing);
            }
            assertThat(totalShareCount()).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-7: 個人記事の回帰。作者は所属チーム・組織へ 201 で 1 行ずつ。他人（共有先チームの ADMIN を含む）は"
                + "下書きなら 404 CMS_001、公開なら 403 COMMON_002 で行なし")
        void 個人記事の回帰() throws Exception {
            // 作者の自記事
            assertThat(share(postId, Map.of("teamId", memberTeamId), authorId).getResponse().getStatus())
                    .isEqualTo(201);
            assertThat(shareCount(postId)).isEqualTo(1);
            assertThat(share(postId, Map.of("organizationId", memberOrgId), authorId).getResponse().getStatus())
                    .isEqualTo(201);
            assertThat(shareCount(postId)).isEqualTo(2);

            // 他人の個人記事（作者は teamMember、共有先 common には全員 MEMBER）
            Long othersDraft = postOf(null, teamMemberId, PostStatus.DRAFT, Visibility.PUBLIC, null);
            Long othersPublished = postOf(null, teamMemberId, PostStatus.PUBLISHED, Visibility.PUBLIC, pastTime());
            // 共有先チーム common の ADMIN（非作者）も「他人」
            MembershipTestHelper.insertUserRole(em, teamAdminId, "ADMIN", commonTeamId, null);
            em.flush();
            for (Long actor : List.of(authorId, teamAdminId)) {
                Outcome draft = outcome(share(othersDraft, Map.of("teamId", commonTeamId), actor));
                assertThat(draft).as("draft by " + actor)
                        .isEqualTo(outcome(share(MISSING_POST_ID, Map.of("teamId", commonTeamId), actor)));
                assertThat(draft.code()).isEqualTo("CMS_001");
                Outcome published = outcome(share(othersPublished, Map.of("teamId", commonTeamId), actor));
                assertThat(published.status()).as("published by " + actor).isEqualTo(403);
                assertThat(published.code()).as("published by " + actor).isEqualTo("COMMON_002");
            }
            assertThat(shareCount(othersDraft)).isZero();
            assertThat(shareCount(othersPublished)).isZero();
        }

        private void assertAllRejectedLikeMissing(ScopeType scope, Long scopeId, List<Long> actors) throws Exception {
            Map<String, Long> posts = new LinkedHashMap<>();
            posts.put("DRAFT", postOf(scope, scopeId, PostStatus.DRAFT, Visibility.MEMBERS_ONLY, null));
            posts.put("PUBLISHED×PUBLIC", postOf(scope, scopeId, PostStatus.PUBLISHED, Visibility.PUBLIC, pastTime()));
            posts.put("PUBLISHED×MEMBERS_ONLY",
                    postOf(scope, scopeId, PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY, pastTime()));
            posts.put("予約中", postOf(scope, scopeId, PostStatus.DRAFT, Visibility.PUBLIC,
                    java.time.LocalDateTime.now().plusDays(3)));
            posts.put("UNPUBLISHED", postOf(scope, scopeId, PostStatus.UNPUBLISHED, Visibility.PUBLIC, pastTime()));
            Long deleted = postOf(scope, scopeId, PostStatus.PUBLISHED, Visibility.PUBLIC, pastTime());
            em.createNativeQuery("UPDATE blog_posts SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", deleted).executeUpdate();
            em.clear();
            posts.put("論理削除済み", deleted);

            long before = totalShareCount();
            for (Long actor : actors) {
                for (Map<String, Long> target : targetsOf(actor)) {
                    Outcome missing = outcome(share(MISSING_POST_ID, target, actor));
                    // 共有先の門は通っている（記事の門で落ちている）ことの確認
                    assertThat(missing.status()).as("baseline actor " + actor + " target " + target).isEqualTo(404);
                    assertThat(missing.code()).as("baseline actor " + actor + " target " + target)
                            .isEqualTo("CMS_001");
                    for (Map.Entry<String, Long> post : posts.entrySet()) {
                        assertThat(outcome(share(post.getValue(), target, actor)))
                                .as(scope + " " + post.getKey() + " actor " + actor + " target " + target)
                                .isEqualTo(missing);
                    }
                }
            }
            assertThat(totalShareCount()).as("blog_post_shares 全体の件数は不変").isEqualTo(before);
        }

        private MvcResult shareAnonymously(Long targetPostId) throws Exception {
            return mockMvc.perform(post(MY_POSTS + "/{id}/share", targetPostId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("teamId", commonTeamId)))).andReturn();
        }

        private List<Map<String, Long>> targetsOf(Long actor) {
            if (actor.equals(foreignerId)) {
                return List.of(Map.of("teamId", foreignTeamId), Map.of("organizationId", foreignOrgId));
            }
            return List.of(Map.of("teamId", commonTeamId), Map.of("organizationId", commonOrgId));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 未ログイン
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("未ログインは 401")
    void 未ログインは401() throws Exception {
        MvcResult result = mockMvc.perform(post(MY_POSTS + "/{id}/share", postId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("teamId", memberTeamId)))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(shareCount(postId)).isZero();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    record Outcome(int status, String code, String message) {
    }

    private Outcome outcome(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        JsonNode error = body.isBlank() ? null : objectMapper.readTree(body).path("error");
        return new Outcome(result.getResponse().getStatus(),
                error == null ? null : error.path("code").asText(null),
                error == null ? null : error.path("message").asText(null));
    }

    private MvcResult shareTeam(Long teamId, Long viewer) throws Exception {
        return share(postId, Map.of("teamId", teamId), viewer);
    }

    private MvcResult shareOrg(Long orgId, Long viewer) throws Exception {
        return share(postId, Map.of("organizationId", orgId), viewer);
    }

    private MvcResult share(Long targetPostId, Map<String, ?> body, Long viewer) throws Exception {
        return mockMvc.perform(post(MY_POSTS + "/{id}/share", targetPostId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body))
                .with(user(viewer.toString()))).andReturn();
    }

    private long shareCount(Long targetPostId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM blog_post_shares WHERE blog_post_id = :id")
                .setParameter("id", targetPostId).getSingleResult()).longValue();
    }

    private Long team(String label) {
        return TeamOrgFixtureHelper.insertTeam(em, "共有先チーム " + label, "bst-" + label.substring(0, 3) + "-" + key);
    }

    private Long org(String label) {
        return TeamOrgFixtureHelper.insertOrganization(em, "共有先組織 " + label, "bso-" + label.substring(0, 3) + "-" + key);
    }

    private long totalShareCount() {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM blog_post_shares").getSingleResult()).longValue();
    }

    private static java.time.LocalDateTime pastTime() {
        return java.time.LocalDateTime.now().minusDays(1);
    }

    /**
     * 記事を作る。{@code scope} が null なら {@code scopeIdOrUserId} を作者とする個人記事、
     * TEAM / ORGANIZATION ならそのスコープの記事（作者は {@link #authorId}）。
     */
    private Long postOf(ScopeType scope, Long scopeIdOrUserId, PostStatus status, Visibility visibility,
                        java.time.LocalDateTime publishedAt) {
        String slug = "sp-" + UUID.randomUUID();
        BlogPostEntity.BlogPostEntityBuilder<?, ?> builder = BlogPostEntity.builder();
        if (scope == null) {
            builder.userId(scopeIdOrUserId).authorId(scopeIdOrUserId);
        } else if (scope == ScopeType.TEAM) {
            builder.teamId(scopeIdOrUserId).authorId(authorId);
        } else {
            builder.organizationId(scopeIdOrUserId).authorId(authorId);
        }
        BlogPostEntity entity = builder
                .title("スコープ記事 " + slug).slug(slug).body("本文 " + slug)
                .postType(PostType.BLOG).visibility(visibility).status(status).publishedAt(publishedAt)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(entity);
        em.flush();
        return entity.getId();
    }

    private Long personalDraftOf(Long userId) {
        String slug = "st-" + UUID.randomUUID();
        BlogPostEntity entity = BlogPostEntity.builder()
                .userId(userId).authorId(userId)
                .title("共有先検証記事 " + slug).slug(slug).body("本文 " + slug)
                .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY).status(PostStatus.DRAFT)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(entity);
        em.flush();
        return entity.getId();
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("blog-st-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("共有先検証 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
