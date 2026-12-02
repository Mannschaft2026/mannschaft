package com.mannschaft.app.cms.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.dto.PublishRequest;
import com.mannschaft.app.cms.dto.SelfReviewRequest;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * CMP-261125-2033 AC-18: 牧場（ranchNative）経路の publish・self-review でも書込の存在オラクルを塞ぐ（試練）。
 *
 * <p>{@code BlogRanchNativeOperationFacade} は実トランザクションが無いときだけ牧場経路を通す
 * （{@code TransactionSynchronizationManager.isActualTransactionActive()} が false、本人・作者が実在 ACTIVE）。
 * そのため本クラスはテストメソッドに {@code @Transactional} を付けず、フィクスチャを commit し、
 * {@link AfterEach} で自分が作った行だけを消す。牧場経路も最終的に {@code BlogPostService#changeStatus}・
 * {@code #selfReview} を呼ぶので、門は同じく効く。</p>
 *
 * <p>Facade は作者不在・例外・受付拒否のとき黙って通常経路（{@code Optional.empty()}）へ戻るため、応答だけでは
 * 牧場経路を通ったか判らない。{@link BlogRanchNativeWriter} を spy し、牧場経路の書込口が当該記事・作者で呼ばれたこと、
 * 捕捉の取りこぼし（{@link BlogRanchCaptureTelemetry#lossCount()}。通常経路への後退で増える）が増えていないことを断言する。
 * spy のため専用の Spring コンテキストになる（package-private の牧場部品を検証するため本パッケージに置く）。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261125-2033 AC-18 牧場経路の書込オラクル（試練）")
class BlogPostWriteOracleRanchIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_ID = 999_999_999L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager em;

    @MockitoSpyBean
    private BlogRanchNativeWriter nativeWriter;

    @Autowired
    private BlogRanchCaptureTelemetry telemetry;

    private final List<Long> ownUsers = new ArrayList<>();
    private final List<Long> ownPosts = new ArrayList<>();
    private Long teamId;
    private Long authorId;
    private Long memberId;
    private Long foreignId;
    private Long teamDraftId;
    private Long teamPublishedId;
    private Long personalPendingId;
    private Long personalPublishedId;

    @BeforeEach
    void setUp() {
        String key = UUID.randomUUID().toString().substring(0, 8);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "牧場経路オラクルのチーム", "blog-wo-ranch-" + key);
            authorId = saveUser("author", key);
            memberId = saveUser("member", key);
            foreignId = saveUser("foreign", key);
            MembershipTestHelper.insertMembership(em, authorId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            teamDraftId = savePost(teamId, null, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            teamPublishedId = savePost(teamId, null, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            personalPendingId = savePost(null, authorId, Visibility.PUBLIC, PostStatus.PENDING_SELF_REVIEW);
            personalPublishedId = savePost(null, authorId, Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();
        });
    }

    @AfterEach
    void cleanUp() {
        for (Long postId : ownPosts) {
            jdbc.update("DELETE FROM blog_post_revisions WHERE blog_post_id = ?", postId);
            jdbc.update("DELETE FROM blog_posts WHERE id = ?", postId);
        }
        for (Long userId : ownUsers) {
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM users WHERE id = ?", userId);
        }
        if (teamId != null) {
            jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
        }
    }

    @Test
    @DisplayName("AC-18: 牧場経路の publish — 他人の下書きは同一404・DB 不変、閲覧できる公開記事は 403 COMMON_002")
    void ac18_牧場経路のpublish() throws Exception {
        String before = statusOf(teamDraftId);
        long lossesBefore = telemetry.lossCount();
        MvcResult missing = publish("/api/v1/blog/posts/{id}/publish", MISSING_ID, memberId);
        MvcResult hidden = publish("/api/v1/blog/posts/{id}/publish", teamDraftId, memberId);
        assertSameAsMissing(missing, hidden);
        assertThat(statusOf(teamDraftId)).isEqualTo(before);
        verify(nativeWriter).changeStatus(eq(teamDraftId), eq(memberId), any(PublishRequest.class), eq(authorId),
                anyBoolean());

        MvcResult forbidden = publish("/api/v1/blog/posts/{id}/publish", teamPublishedId, memberId);
        assertThat(forbidden.getResponse().getStatus()).isEqualTo(403);
        assertThat(code(forbidden)).isEqualTo("COMMON_002");
        verify(nativeWriter).changeStatus(eq(teamPublishedId), eq(memberId), any(PublishRequest.class), eq(authorId),
                anyBoolean());
        assertThat(telemetry.lossCount()).as("通常経路へ後退していない").isEqualTo(lossesBefore);
    }

    @Test
    @DisplayName("AC-18: 牧場経路の self-review — 他人のセルフレビュー待ちは同一404・DB 不変、閲覧できる公開記事は 403 COMMON_002")
    void ac18_牧場経路のselfReview() throws Exception {
        String before = statusOf(personalPendingId);
        long lossesBefore = telemetry.lossCount();
        MvcResult missing = selfReview(MISSING_ID, foreignId);
        MvcResult hidden = selfReview(personalPendingId, foreignId);
        assertSameAsMissing(missing, hidden);
        assertThat(statusOf(personalPendingId)).isEqualTo(before);
        verify(nativeWriter).selfReview(eq(personalPendingId), eq(foreignId), any(SelfReviewRequest.class),
                eq(authorId), anyBoolean());

        MvcResult forbidden = selfReview(personalPublishedId, foreignId);
        assertThat(forbidden.getResponse().getStatus()).isEqualTo(403);
        assertThat(code(forbidden)).isEqualTo("COMMON_002");
        verify(nativeWriter).selfReview(eq(personalPublishedId), eq(foreignId), any(SelfReviewRequest.class),
                eq(authorId), anyBoolean());
        assertThat(telemetry.lossCount()).as("通常経路へ後退していない").isEqualTo(lossesBefore);
    }

    private MvcResult publish(String path, long postId, Long viewer) throws Exception {
        return mockMvc.perform(patch(path, postId).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", "PUBLISHED")))
                        .with(user(viewer.toString())))
                .andReturn();
    }

    private MvcResult selfReview(long postId, Long viewer) throws Exception {
        return mockMvc.perform(patch("/api/v1/users/me/blog/posts/{id}/self-review", postId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("action", "PUBLISH")))
                        .with(user(viewer.toString())))
                .andReturn();
    }

    private void assertSameAsMissing(MvcResult missing, MvcResult actual) throws Exception {
        assertThat(missing.getResponse().getStatus()).isEqualTo(404);
        assertThat(code(missing)).isEqualTo("CMS_001");
        assertThat(actual.getResponse().getStatus()).isEqualTo(404);
        assertThat(code(actual)).isEqualTo("CMS_001");
        assertThat(message(actual)).isNotBlank().isEqualTo(message(missing));
    }

    private String code(MvcResult result) throws Exception {
        return body(result).path("error").path("code").asText();
    }

    private String message(MvcResult result) throws Exception {
        return body(result).path("error").path("message").asText();
    }

    private JsonNode body(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private String statusOf(Long postId) {
        return jdbc.queryForObject("SELECT CONCAT_WS('|', status, IFNULL(deleted_at, '-'), title) "
                + "FROM blog_posts WHERE id = ?", String.class, postId);
    }

    private Long saveUser(String role, String key) {
        UserEntity entity = UserEntity.builder().email("blog-wo-ranch-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("牧場経路 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        em.flush();
        ownUsers.add(entity.getId());
        return entity.getId();
    }

    private Long savePost(Long team, Long user, Visibility visibility, PostStatus status) {
        String slug = "wo-ranch-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(team).userId(user).authorId(authorId)
                .title("牧場経路の秘匿記事 " + slug).slug(slug).body("本文 " + slug)
                .postType(PostType.BLOG).visibility(visibility).status(status)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        em.flush();
        ownPosts.add(post.getId());
        return post.getId();
    }
}
