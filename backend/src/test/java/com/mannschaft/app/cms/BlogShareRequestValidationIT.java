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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261202-1738 ブログ共有リクエストの形の検証（試練）。
 *
 * <p>共有先は teamId・organizationId のちょうど一方だけを指定する（DB の chk_blog_share_scope は XOR）。
 * 従来は両方 null で DB 制約違反の 500（COMMON_999）になっていた。Bean Validation で 400（COMMON_001）に
 * し、共有先の門（BlogShareTargetGuard）より前に弾く。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-1738 ブログ共有リクエストの入力検証（試練）")
class BlogShareRequestValidationIT extends AbstractMySqlIntegrationTest {

    private static final String SHARE = "/api/v1/users/me/blog/posts/{id}/share";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    private Long authorId;
    private Long postId;
    private Long teamId;
    private Long orgId;

    @BeforeEach
    void setUp() {
        String key = UUID.randomUUID().toString().substring(0, 8);
        UserEntity author = UserEntity.builder().email("blog-sv-" + key + "@example.com")
                .lastName("試練").firstName("author").displayName("共有検証 " + key).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(author);
        authorId = author.getId();
        teamId = TeamOrgFixtureHelper.insertTeam(em, "共有検証チーム " + key, "bsv-t-" + key);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "共有検証組織 " + key, "bsv-o-" + key);
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);

        String slug = "sv-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .userId(authorId).authorId(authorId)
                .title("共有検証記事 " + slug).slug(slug).body("本文 " + slug)
                .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY).status(PostStatus.DRAFT)
                .readingTimeMinutes((short) 1).build();
        em.persist(post);
        em.flush();
        postId = post.getId();
    }

    @Test
    @DisplayName("teamId・organizationId の両方が null は 400 COMMON_001 で、共有行はできない（500 にならない）")
    void 両方nullは400() throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("teamId", null);
        body.put("organizationId", null);
        assertValidationError(share(body));
        assertThat(shareCount()).isZero();
    }

    @Test
    @DisplayName("空オブジェクト {} は 400 COMMON_001 で、共有行はできない")
    void 空オブジェクトは400() throws Exception {
        assertValidationError(share(Map.of()));
        assertThat(shareCount()).isZero();
    }

    @Test
    @DisplayName("両方指定は適格同士でも 400 COMMON_001 で、共有行はできない")
    void 両方指定は適格同士でも400() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("teamId", teamId);
        body.put("organizationId", orgId);
        assertValidationError(share(body));
        assertThat(shareCount()).isZero();
    }

    @Test
    @DisplayName("両方指定は不適格・不在を含んでも同じ 400 で、共有先の存否を漏らさない")
    void 両方指定は不適格でも同じ400() throws Exception {
        Map<String, Object> eligible = new LinkedHashMap<>();
        eligible.put("teamId", teamId);
        eligible.put("organizationId", orgId);
        Map<String, Object> missing = new LinkedHashMap<>();
        missing.put("teamId", 99_999L);
        missing.put("organizationId", 99_999L);
        Map<String, Object> mixed = new LinkedHashMap<>();
        mixed.put("teamId", teamId);
        mixed.put("organizationId", 99_999L);
        MvcResult a = share(eligible);
        assertValidationError(a);
        assertThat(share(missing).getResponse().getContentAsString()).isEqualTo(a.getResponse().getContentAsString());
        assertThat(share(mixed).getResponse().getContentAsString()).isEqualTo(a.getResponse().getContentAsString());
        assertThat(shareCount()).isZero();
    }

    @Test
    @DisplayName("teamId だけ（適格）は 201 を維持する")
    void チームのみは201() throws Exception {
        assertThat(share(Map.of("teamId", teamId)).getResponse().getStatus()).isEqualTo(201);
        assertThat(shareCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("organizationId だけ（適格）は 201 を維持する")
    void 組織のみは201() throws Exception {
        assertThat(share(Map.of("organizationId", orgId)).getResponse().getStatus()).isEqualTo(201);
        assertThat(shareCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("未ログインは 401 を維持する")
    void 未ログインは401() throws Exception {
        MvcResult result = mockMvc.perform(post(SHARE, postId)
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
    }

    private void assertValidationError(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        JsonNode error = objectMapper.readTree(result.getResponse().getContentAsString()).path("error");
        assertThat(error.path("code").asText()).isEqualTo("COMMON_001");
    }

    private MvcResult share(Map<String, ?> body) throws Exception {
        return mockMvc.perform(post(SHARE, postId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body))
                .with(user(authorId.toString()))).andReturn();
    }

    private long shareCount() {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM blog_post_shares WHERE blog_post_id = :id")
                .setParameter("id", postId).getSingleResult()).longValue();
    }
}
