package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261205-0530 公開済み記事のリビジョン採番（試練）。
 *
 * <p>リビジョンは10版で打ち切り最古を削除する。採番を「件数+1」にすると、件数が10で止まった後は
 * 次の番号が既存の番号と衝突し、一意制約 {@code uq_bpr_post_revision} 違反で PUT が 500 になる。
 * 採番は削除と独立（最大番号+1）で、何回編集しても成功し、番号は単調増加・保持件数は上限以下でなければならない。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261205-0530 ブログリビジョンの採番（試練）")
class BlogPostRevisionNumberingIT extends AbstractMySqlIntegrationTest {

    private static final int LIMIT = 10;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    private Long teamId;
    private Long authorId;

    @Autowired private PlatformTransactionManager transactionManager;
    private String key;

    @BeforeTransaction
    void createCommittedScopes() {
        key = UUID.randomUUID().toString().substring(0, 8);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "採番のチーム", "blog-rn-team-" + key);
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
        UserEntity author = UserEntity.builder().email("blog-rn-" + key + "@example.com")
                .lastName("試練").firstName("author").displayName("採番 author").isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(author);
        authorId = author.getId();
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        // CMP-261207-0832: チーム・組織の記事を書けるのはスコープ管理者だけ。作者をスコープの ADMIN にする
        MembershipTestHelper.insertUserRole(em, authorId, "ADMIN", teamId, null);
        em.flush();
    }

    @Test
    @DisplayName("公開記事を20回連続で PUT しても全て 200、番号は一意かつ単調増加、件数は上限以下、最新版は最後の編集と一致")
    void 二十回連続編集() throws Exception {
        BlogPostEntity post = newPublishedPost();
        int version = post.getVersion();

        for (int i = 1; i <= 20; i++) {
            MvcResult result = putPost(post.getId(), "本文" + i, version);
            assertThat(result.getResponse().getStatus()).as("%d 回目の PUT", i).isEqualTo(200);
            version = objectMapper.readTree(result.getResponse().getContentAsString())
                    .path("data").path("audit").path("version").asInt();
        }

        // 各 PUT は「編集前」の状態をリビジョンに残すため、20回で番号 1..20 が採番され、直近10版（11..20）が残る。
        assertThat(revisionNumbers(post.getId())).containsExactly(11, 12, 13, 14, 15, 16, 17, 18, 19, 20);
        assertThat(revisionBodies(post.getId()).get(LIMIT - 1)).isEqualTo("本文19");
        assertThat(currentBody(post.getId())).isEqualTo("本文20");
    }

    @Test
    @DisplayName("既に番号が飛んでいる・上限超えの既存データがあっても、PUT は成功し最大番号+1で採番され上限まで刈り込まれる")
    void 既存データが歪んでいても動く() throws Exception {
        BlogPostEntity post = newPublishedPost();
        for (int n : new int[] {3, 4, 7, 8, 9, 10, 11, 12, 13, 14, 20, 21}) {
            em.createNativeQuery("INSERT INTO blog_post_revisions (blog_post_id, revision_number, title, body, created_at)"
                    + " VALUES (?1, ?2, 't', 'b', NOW(6))").setParameter(1, post.getId()).setParameter(2, n).executeUpdate();
        }
        em.flush();
        em.clear();

        MvcResult result = putPost(post.getId(), "新本文", em.find(BlogPostEntity.class, post.getId()).getVersion());

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(revisionNumbers(post.getId())).containsExactly(8, 9, 10, 11, 12, 13, 14, 20, 21, 22)
                .hasSizeLessThanOrEqualTo(LIMIT);
    }

    private MvcResult putPost(Long postId, String body, int version) throws Exception {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("title", "題");
        req.put("body", body);
        req.put("version", version);
        return mockMvc.perform(put("/api/v1/blog/posts/{id}", postId)
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(req))
                .with(user(authorId.toString()))).andReturn();
    }

    @SuppressWarnings("unchecked")
    private List<Integer> revisionNumbers(Long postId) {
        em.flush();
        return ((List<Number>) em.createNativeQuery(
                "SELECT revision_number FROM blog_post_revisions WHERE blog_post_id = ?1 ORDER BY revision_number")
                .setParameter(1, postId).getResultList()).stream().map(Number::intValue).toList();
    }

    @SuppressWarnings("unchecked")
    private List<String> revisionBodies(Long postId) {
        em.flush();
        return (List<String>) em.createNativeQuery(
                "SELECT body FROM blog_post_revisions WHERE blog_post_id = ?1 ORDER BY revision_number")
                .setParameter(1, postId).getResultList();
    }

    private String currentBody(Long postId) {
        em.flush();
        return (String) em.createNativeQuery("SELECT body FROM blog_posts WHERE id = ?1")
                .setParameter(1, postId).getSingleResult();
    }

    private BlogPostEntity newPublishedPost() {
        String slug = "rn-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(teamId).authorId(authorId)
                .title("元題").slug(slug).body("本文0")
                .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY).status(PostStatus.PUBLISHED)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        em.flush();
        return post;
    }
}
