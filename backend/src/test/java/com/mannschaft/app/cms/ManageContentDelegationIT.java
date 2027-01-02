package com.mannschaft.app.cms;

import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.member.PageType;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import com.mannschaft.app.member.repository.TeamPageRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261224-1218 {@code MANAGE_CONTENT} は、副管理者には権限グループで委任されたものだけ（F01.2）。
 *
 * <p>直す前の本番 seed（DEPUTY_ADMIN × {@code MANAGE_CONTENT} が {@code is_default = 1}）の行をわざと入れた状態でも、
 * 委任の無い副管理者は拒否され、委任された副管理者は許可されることを固定する。既定行はテストの取引の中だけで入れる。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261224-1218 委任の無い副管理者は MANAGE_CONTENT の操作ができない（既定行があっても）")
class ManageContentDelegationIT extends AbstractMySqlIntegrationTest {

    private static final String MANAGE_CONTENT = "MANAGE_CONTENT";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private RoleService roleService;

    @Autowired
    private TeamPageRepository pageRepository;

    @Autowired
    private MemberProfileRepository profileRepository;

    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long teamId;
    private Long adminId;
    private Long plainDeputyId;
    private Long delegatedDeputyId;

    @Autowired private PlatformTransactionManager transactionManager;

    @BeforeTransaction
    void createCommittedScopes() {
        key = UUID.randomUUID().toString().substring(0, 8);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "委任のチーム", "mc-delegation-" + key);
        });
    }

    @AfterTransaction
    void deleteCommittedScopes() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            deleteParent("TEAM", "teams", teamId);
        });
    }

    private void deleteParent(String kind, String table, Long id) {
        if (id != null) {
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, kind, id);
            em.createNativeQuery("DELETE FROM " + table + " WHERE id = :id").setParameter("id", id).executeUpdate();
        }
    }

    @BeforeEach
    void setUp() {
        adminId = member("admin", "ADMIN");
        plainDeputyId = member("deputy-plain", "DEPUTY_ADMIN");
        delegatedDeputyId = member("deputy-delegated", "DEPUTY_ADMIN");
        MembershipTestHelper.grantTeamDeputyPermission(em, delegatedDeputyId, teamId, MANAGE_CONTENT);
        seedDeputyDefaultRow();
        em.flush();
    }

    @Test
    @DisplayName("個別紹介の削除: 委任なしは 404 で残り、委任ありは 204")
    void 個別紹介の削除() throws Exception {
        TeamPageEntity page = pageRepository.save(TeamPageEntity.builder()
                .teamId(teamId).title("委任のページ").slug("mc-page-" + key).pageType(PageType.MAIN).build());
        Long profileId = profileRepository.save(MemberProfileEntity.builder()
                .teamPageId(page.getId()).displayName("選手").build()).getId();
        em.flush();

        assertThat(status(delete("/api/v1/team/members/{id}", profileId), plainDeputyId)).isEqualTo(404);
        assertThat(profileRepository.existsById(profileId)).isTrue();
        assertThat(status(delete("/api/v1/team/members/{id}", profileId), delegatedDeputyId)).isEqualTo(204);
    }

    @Test
    @DisplayName("ブログ記事の削除: 委任なしは 403、委任ありは 204")
    void ブログ記事の削除() throws Exception {
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(teamId).authorId(adminId)
                .title("記事").slug("mc-post-" + key).body("本文")
                .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY).status(PostStatus.PUBLISHED)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        em.flush();

        assertThat(status(delete("/api/v1/blog/posts/{id}", post.getId()), plainDeputyId)).isEqualTo(403);
        assertThat(status(delete("/api/v1/blog/posts/{id}", post.getId()), delegatedDeputyId)).isEqualTo(204);
    }

    @Test
    @DisplayName("ダイジェストのブログ公開: 委任なしは 403、委任ありは 201")
    void ダイジェストの公開() throws Exception {
        em.createNativeQuery(
                        "INSERT INTO timeline_digests (scope_type, scope_id, period_start, period_end, "
                                + "digest_style, status, generated_title, generated_body, generated_excerpt, "
                                + "triggered_by, created_at) "
                                + "VALUES ('TEAM', :sid, '2026-06-01 00:00:00', '2026-06-07 23:59:59', "
                                + "'TEMPLATE', 'GENERATED', :title, '本文', '抜粋', :triggeredBy, NOW())")
                .setParameter("sid", teamId).setParameter("title", "まとめ-" + key)
                .setParameter("triggeredBy", adminId)
                .executeUpdate();
        Long digestId = ((Number) em.createNativeQuery("SELECT id FROM timeline_digests WHERE generated_title = :title")
                .setParameter("title", "まとめ-" + key).getSingleResult()).longValue();

        assertThat(status(publish(digestId), plainDeputyId)).isEqualTo(403);
        assertThat(status(publish(digestId), delegatedDeputyId)).isEqualTo(201);
    }

    @Test
    @DisplayName("ブログ設定の取得: 委任なしは 403、委任ありは 200")
    void ブログ設定() throws Exception {
        assertThat(status(get("/api/v1/teams/{id}/blog/settings", teamId), plainDeputyId)).isEqualTo(403);
        assertThat(status(get("/api/v1/teams/{id}/blog/settings", teamId), delegatedDeputyId)).isEqualTo(200);
    }

    @Test
    @DisplayName("通知の宛先: ADMIN と委任ありの副管理者だけで、委任なしの副管理者は入らない")
    void 通知の宛先() {
        assertThat(roleService.getAdminAndDelegatedDeputyUserIdsByTeamId(teamId, MANAGE_CONTENT))
                .containsExactlyInAnyOrder(adminId, delegatedDeputyId);
    }

    /** 直す前の本番 seed と同じ DEPUTY_ADMIN × MANAGE_CONTENT（is_default=1）の行を、取引の中で用意する。 */
    private void seedDeputyDefaultRow() {
        em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                        + "SELECT r.id, p.id, 1, NOW() FROM roles r CROSS JOIN permissions p "
                        + "WHERE r.name = 'DEPUTY_ADMIN' AND p.name = :pn AND NOT EXISTS (SELECT 1 FROM role_permissions rp "
                        + "WHERE rp.role_id = r.id AND rp.permission_id = p.id)")
                .setParameter("pn", MANAGE_CONTENT).executeUpdate();
        em.createNativeQuery("UPDATE role_permissions rp JOIN roles r ON r.id = rp.role_id "
                        + "JOIN permissions p ON p.id = rp.permission_id SET rp.is_default = 1 "
                        + "WHERE r.name = 'DEPUTY_ADMIN' AND p.name = :pn")
                .setParameter("pn", MANAGE_CONTENT).executeUpdate();
        Number rows = (Number) em.createNativeQuery("SELECT COUNT(*) FROM role_permissions rp "
                        + "JOIN roles r ON r.id = rp.role_id JOIN permissions p ON p.id = rp.permission_id "
                        + "WHERE r.name = 'DEPUTY_ADMIN' AND p.name = :pn AND rp.is_default = 1")
                .setParameter("pn", MANAGE_CONTENT).getSingleResult();
        assertThat(rows.longValue()).as("既定行が入っていること（検査の前提）").isEqualTo(1);
    }

    private Long member(String suffix, String role) {
        String email = "mc-delegation-" + suffix + "-" + key + "@example.com";
        var columns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, "
                        + "status, is_searchable, handle_searchable, contact_approval_required, online_visibility, "
                        + "dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted, "
                        + "follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:email, :lookup, '委任', 'テスト', '委任 テスト', 'ACTIVE', 1, 1, 1, 'NOBODY', "
                        + "'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", columns.ciphertext()).setParameter("lookup", columns.lookup())
                .executeUpdate();
        Long userId = MembershipTestHelper.findUserIdByEmail(em, email);
        MembershipTestHelper.insertUserRole(em, userId, role, teamId, null);
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        return userId;
    }

    private static MockHttpServletRequestBuilder publish(Long digestId) {
        return post("/api/v1/timeline-digest/{id}/publish", digestId)
                .contentType(MediaType.APPLICATION_JSON).content("{}");
    }

    private int status(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        return mockMvc.perform(request.with(user(actor.toString()))).andReturn().getResponse().getStatus();
    }
}
