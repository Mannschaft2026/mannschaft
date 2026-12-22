package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261218-1621 PR2 試練: 退会者の個人ブログは3経路とも不存在と同一の 404（裁可 3）。
 *
 * <p>3経路: {@code GET /api/v1/users/{id}/blog/posts}（一覧）、{@code GET /api/v1/users/{id}/blog/posts/{slug}}（詳細）、
 * {@code GET /api/v1/blog/posts/{slug}?userId={id}}（詳細の別経路）。持ち主が退会受付中（deleted_at）・パージ済み
 * （users 行なし。blog_posts.user_id は正の孤児 ID）・0・不存在のいずれでも、ステータス・エラーコード・メッセージが一致する。
 * 有効ユーザーの記事 0 件は 200 空一覧。未ログインは現行境界（認証必須・401）を維持する（裁可 5）。</p>
 *
 * <ul>
 *   <li>AC-3: 上記の同一 404。有効ユーザーの 0 件は 200 空一覧。公開プロフィール（PublicUserProfileQueryService）の
 *       既存の実在確認は回帰。</li>
 *   <li>AC-8: 退会受付→取消→再退会の各時点（取消後は記事が戻る）。凍結ユーザーは対象外。</li>
 *   <li>AC-10: 本人以外のログイン者（他人・非所属・他テナント管理者・SYSTEM_ADMIN）で同一 404。未ログインは 401。</li>
 *   <li>AC-11: 個人ブログの実在確認（users の照会）は1リクエスト最大1回。</li>
 * </ul>
 *
 * <p>期待するエラーコードは実装に委ね、「不存在ユーザー（{@link #MISSING_USER_ID}）の応答」との一致で検査する。
 * 現状、不存在ユーザーの一覧は 200 空一覧（実在確認なし）なので、不存在の 404 自体も本試練の対象。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1621 PR2 退会者の個人ブログ3経路は不存在と同一の 404（試練）")
class PersonalBlogWithdrawnOwnerContractIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_USER_ID = 987_654_321_012L;
    private static final Pattern USERS_SELECT = Pattern.compile("(?is)\\bselect\\b.*\\bfrom\\s+`?users`?\\b");

    /** 個人ブログの3経路。 */
    enum Route {
        LIST, DETAIL, DETAIL_BY_QUERY;

        MockHttpServletRequestBuilder request(Long userId, String slug) {
            return switch (this) {
                case LIST -> get("/api/v1/users/{userId}/blog/posts", userId);
                case DETAIL -> get("/api/v1/users/{userId}/blog/posts/{slug}", userId, slug);
                case DETAIL_BY_QUERY -> get("/api/v1/blog/posts/{slug}", slug).param("userId", userId.toString());
            };
        }
    }

    /** 持ち主の退会状態。 */
    enum Owner { DELETED_AT, PURGED, ZERO }

    private record Outcome(int status, String code, String message) {
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private String key;
    private Long viewerId;
    private Long outsiderId;
    private Long foreignAdminId;
    private Long systemAdminId;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        viewerId = saveUser("viewer");
        outsiderId = saveUser("outsider");
        foreignAdminId = saveUser("foreign-admin");
        systemAdminId = saveUser("sysadmin");
        Long otherTeam = TeamOrgFixtureHelper.insertTeam(em, "他テナント", "pb-wd-other-" + key);
        MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.TEAM, otherTeam, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", otherTeam, null);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        em.flush();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Owner.class)
    @DisplayName("AC-3: 退会者（受付中・パージ済み・0）の個人ブログは3経路とも不存在ユーザーと同一の 404（status・code・message）")
    void ac3_退会者の個人ブログは不存在と同一404(Owner state) throws Exception {
        String slug = "pb-wd-" + UUID.randomUUID();
        Long ownerId = withdrawnOwnerWithPost(state, slug);

        for (Route route : Route.values()) {
            Outcome missing = outcome(route.request(MISSING_USER_ID, slug), viewerId);
            Outcome actual = outcome(route.request(ownerId, slug), viewerId);
            assertThat(missing.status()).as(route + " 不存在ユーザーは 404").isEqualTo(404);
            assertThat(missing.code()).as(route + " 不存在のエラーコード").isNotBlank();
            assertThat(actual).as(route + " 退会者(" + state + ") は不存在と同一応答").isEqualTo(missing);
        }
    }

    @Test
    @DisplayName("AC-3: 有効ユーザーの記事 0 件は 200 空一覧（不存在の 404 と区別する）")
    void ac3_有効ユーザーの0件は200空一覧() throws Exception {
        Long owner = saveUser("empty-owner");
        em.flush();

        MvcResult result = mockMvc.perform(Route.LIST.request(owner, null).with(user(viewerId.toString()))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("data").size()).isZero();
        assertThat(body.path("meta").path("total").asLong()).isZero();
    }

    @Test
    @DisplayName("AC-3（回帰）: 公開プロフィールの投稿一覧は、退会受付中・不存在のユーザーで同一の 404（既存の実在確認）")
    void ac3_公開プロフィールの既存実在確認() throws Exception {
        Long owner = saveUser("public-owner");
        em.flush();
        em.createNativeQuery("UPDATE users SET public_profile_enabled = 1, deleted_at = NOW() WHERE id = :id")
                .setParameter("id", owner).executeUpdate();
        em.flush();
        em.clear();

        Outcome missing = outcome(get("/api/v1/public/users/{id}/posts", MISSING_USER_ID), null);
        Outcome withdrawn = outcome(get("/api/v1/public/users/{id}/posts", owner), null);
        assertThat(missing.status()).isEqualTo(404);
        assertThat(withdrawn).isEqualTo(missing);
    }

    @Test
    @DisplayName("AC-8: 退会受付で 404 → 退会取消で記事が戻る（200）→ 再退会で再び 404（3経路）")
    void ac8_受付取消再退会() throws Exception {
        String slug = "pb-cycle-" + UUID.randomUUID();
        Long owner = saveUser("cycle-owner");
        savePost(owner, slug);
        em.flush();

        setDeletedAt(owner, true);
        for (Route route : Route.values()) {
            assertThat(outcome(route.request(owner, slug), viewerId).status()).as("受付中 " + route).isEqualTo(404);
        }
        setDeletedAt(owner, false);
        for (Route route : Route.values()) {
            assertThat(outcome(route.request(owner, slug), viewerId).status()).as("取消後 " + route).isEqualTo(200);
        }
        setDeletedAt(owner, true);
        for (Route route : Route.values()) {
            assertThat(outcome(route.request(owner, slug), viewerId).status()).as("再退会 " + route).isEqualTo(404);
        }
    }

    @Test
    @DisplayName("AC-8（回帰）: 凍結（FROZEN・未退会）の持ち主は対象外で、3経路とも従来どおり 200")
    void ac8_凍結は対象外() throws Exception {
        String slug = "pb-frozen-" + UUID.randomUUID();
        Long owner = saveUser("frozen-owner");
        savePost(owner, slug);
        em.flush();
        em.createNativeQuery("UPDATE users SET status = 'FROZEN' WHERE id = :id").setParameter("id", owner)
                .executeUpdate();
        em.flush();
        em.clear();

        for (Route route : Route.values()) {
            assertThat(outcome(route.request(owner, slug), viewerId).status()).as(route.name()).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("AC-10: 他人・非所属・他テナント管理者・SYSTEM_ADMIN のいずれでも退会者の個人ブログは不存在と同一 404、未ログインは 401（現行境界）")
    void ac10_閲覧者を問わず同一404() throws Exception {
        String slug = "pb-viewers-" + UUID.randomUUID();
        Long owner = withdrawnOwnerWithPost(Owner.DELETED_AT, slug);

        for (Long viewer : List.of(viewerId, outsiderId, foreignAdminId, systemAdminId)) {
            for (Route route : Route.values()) {
                Outcome missing = outcome(route.request(MISSING_USER_ID, slug), viewer);
                Outcome actual = outcome(route.request(owner, slug), viewer);
                assertThat(actual.status()).as(route + " viewer=" + viewer).isEqualTo(404);
                assertThat(actual).as(route + " viewer=" + viewer).isEqualTo(missing);
            }
        }
        for (Route route : Route.values()) {
            assertThat(outcome(route.request(owner, slug), null).status()).as("未ログイン " + route).isEqualTo(401);
        }
    }

    @Test
    @DisplayName("AC-11: 個人ブログの実在確認は1リクエスト最大1回（退会者の 404 で。有効ユーザーの一覧も作者照会込みで最大2回）")
    void ac11_実在確認は最大1回() throws Exception {
        String slug = "pb-count-" + UUID.randomUUID();
        Long withdrawn = withdrawnOwnerWithPost(Owner.DELETED_AT, slug);
        Long active = saveUser("count-active");
        for (int i = 0; i < 5; i++) {
            savePost(active, "pb-count-active-" + i + "-" + key);
        }
        em.flush();
        em.clear();

        for (Route route : Route.values()) {
            try (var capture = SqlIntentCounter.captureCurrentThread()) {
                MvcResult result = mockMvc.perform(route.request(withdrawn, slug).with(user(viewerId.toString())))
                        .andReturn();
                List<String> users = usersSelects(capture.capturedSqls());
                assertThat(result.getResponse().getStatus()).as(route + " 退会者は 404").isEqualTo(404);
                assertThat(users).as(route + " 実在確認の users 照会").hasSizeLessThanOrEqualTo(1);
            }
        }
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            MvcResult result = mockMvc.perform(Route.LIST.request(active, null).with(user(viewerId.toString())))
                    .andReturn();
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            assertThat(usersSelects(capture.capturedSqls()))
                    .as("有効ユーザーの一覧: 実在確認1＋作者照会1（authorId・userId の集合を統合）以内")
                    .hasSizeLessThanOrEqualTo(2);
        }
    }

    // ═════════════════════════ ヘルパー ═════════════════════════

    private static List<String> usersSelects(List<String> sqls) {
        return sqls.stream().filter(s -> USERS_SELECT.matcher(s).find()).toList();
    }

    /** 持ち主の公開記事を1件置いたうえで、持ち主を指定の退会状態にし、作者列に残る ID を返す。 */
    private Long withdrawnOwnerWithPost(Owner state, String slug) {
        if (state == Owner.ZERO) {
            savePost(0L, slug);
            em.flush();
            em.clear();
            return 0L;
        }
        Long owner = saveUser("wd-owner-" + state.name().toLowerCase());
        savePost(owner, slug);
        em.flush();
        if (state == Owner.DELETED_AT) {
            setDeletedAt(owner, true);
        } else {
            em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", owner).executeUpdate();
            em.flush();
            em.clear();
        }
        return owner;
    }

    private void setDeletedAt(Long userId, boolean deleted) {
        em.flush();
        em.createNativeQuery("UPDATE users SET deleted_at = " + (deleted ? "NOW()" : "NULL") + " WHERE id = :id")
                .setParameter("id", userId).executeUpdate();
        em.flush();
        em.clear();
    }

    private Outcome outcome(MockHttpServletRequestBuilder request, Long viewer) throws Exception {
        if (viewer != null) {
            request.with(user(viewer.toString()));
        }
        MvcResult result = mockMvc.perform(request).andReturn();
        String body = result.getResponse().getContentAsString();
        String code = null;
        String message = null;
        if (!body.isBlank()) {
            JsonNode error = objectMapper.readTree(body).path("error");
            code = error.path("code").isMissingNode() || error.path("code").isNull() ? null : error.path("code").asText();
            message = error.path("message").isMissingNode() || error.path("message").isNull()
                    ? null : error.path("message").asText();
        }
        return new Outcome(result.getResponse().getStatus(), code, message);
    }

    private void savePost(Long owner, String slug) {
        em.persist(BlogPostEntity.builder()
                .userId(owner).authorId(owner)
                .title("個人記事 " + slug).slug(slug).body("個人記事の本文 " + slug)
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC).status(PostStatus.PUBLISHED)
                .publishedAt(LocalDateTime.now().minusDays(1))
                .readingTimeMinutes((short) 1)
                .build());
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder()
                .email("pb-wd-" + role + "-" + key + "-" + UUID.randomUUID().toString().substring(0, 6) + "@example.com")
                .lastName("試練").firstName(role).displayName("個人ブログ退会 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
