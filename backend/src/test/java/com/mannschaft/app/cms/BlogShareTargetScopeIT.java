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
 * <p>実 Security フィルタ・実 MySQL を通す。「同一」は不存在 ID の応答との status・{@code error.code}・
 * {@code error.message} の完全一致で判定する。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-1737 ブログ共有先の存在・所属検証（試練）")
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
