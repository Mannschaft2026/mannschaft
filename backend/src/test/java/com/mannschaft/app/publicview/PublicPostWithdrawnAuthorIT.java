package com.mannschaft.app.publicview;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.publicview.visibility.IdentityVisibilityResolver;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261218-1621 PR2 試練: 公開記事（F19.1 {@code PublicPostQueryService} の一覧・詳細）で、退会受付中・パージ済み
 * （正の孤児 ID）の作者を「名無しさん」固定で表示する（裁可 4）。
 *
 * <p>現状は作者行が引けない（{@code UserEntity} の {@code @SQLRestriction("deleted_at IS NULL")}・物理削除）と
 * {@code PostAuthor(正の ID, null, 本名スナップショット, …)} になり、メンバー閲覧（実名表示経路）では本名スナップショットが、
 * スナップショットが無いと旧 ID 由来のハッシュ（{@code 匿名のユーザー#xxxx}）が出る。未ログイン・非メンバーには
 * 「投稿者」が出る。いずれも「名無しさん」にそろえる（ID が null/0 の作者と同じ扱い）。</p>
 *
 * <ul>
 *   <li>AC-5: 受付中・パージ済みの作者は「名無しさん」固定。本名スナップショット・旧 ID 由来ハッシュを出さない。
 *       閲覧者は未ログイン・非所属・メンバー（チーム ADMIN＝実名表示経路）・SYSTEM_ADMIN。</li>
 *   <li>AC-7: 全作者 null のページで {@code Map.of().get(null)} の NPE（PublicPostQueryService の bulkLoadAuthors の
 *       空 Map）により 500 になる不具合を直す。全 0・全退会者・混在ページも 200。</li>
 *   <li>AC-8: 受付→取消→再退会。凍結ユーザーは対象外（従来の表示）。</li>
 *   <li>AC-10: 非公開・下書き・public_visible=false は従来どおり公開面に出ない（回帰）。</li>
 *   <li>AC-11: 作者の追加照会は返却ページ単位で最大1回・全 null/0 なら照会しない。</li>
 * </ul>
 *
 * <p>公開 API は permitAll。閲覧立場は実 {@code ViewerContextBuilder}（user_roles）で決まる。DB・認可・自前 Bean はモックしない。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1621 PR2 公開記事の退会者の作者表示（試練）")
class PublicPostWithdrawnAuthorIT extends AbstractMySqlIntegrationTest {

    private static final String WITHDRAWN_LABEL = "名無しさん";
    private static final String SNAPSHOT_NAME = "退会前本名スナップ";
    private static final String CURRENT_NAME_LAST = "退会者姓";
    private static final Pattern USERS_SELECT = Pattern.compile("(?is)\\bselect\\b.*\\bfrom\\s+`?users`?\\b");

    /** 退会状態（ID 0 は従来から「名無しさん」のため、正の孤児 ID の2形態を主対象とする）。 */
    enum Withdrawn { DELETED_AT, PURGED }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private String key;
    private Long teamId;
    private Long orgId;
    /** 組織の公開 API はパスに slug を取る。 */
    private String orgSlug;
    /** チーム・組織の ADMIN（ViewerContext は MEMBER＝実名表示経路）。 */
    private Long memberViewerId;
    private Long outsiderId;
    private Long systemAdminId;
    private Long activeAuthorId;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "公開記事の退会者チーム", "pp-wd-team-" + key);
        orgSlug = "pp-wd-org-" + key;
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "公開記事の退会者組織", orgSlug);
        memberViewerId = saveUser("member-viewer", "閲覧", "メンバー");
        outsiderId = saveUser("outsider", "閲覧", "部外者");
        systemAdminId = saveUser("sysadmin", "閲覧", "運営");
        activeAuthorId = saveUser("active-author", "有効", "作者");
        MembershipTestHelper.insertUserRole(em, memberViewerId, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, memberViewerId, "ADMIN", null, orgId);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        em.flush();
    }

    // ═════════════════════════ AC-5 ═════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(Withdrawn.class)
    @DisplayName("AC-5: チームの公開一覧・詳細で、退会者の作者はどの閲覧者にも「名無しさん」固定（本名スナップショット・旧 ID ハッシュを出さない）")
    void ac5_チーム公開記事の退会者表示(Withdrawn state) throws Exception {
        Long withdrawn = withdrawnAuthor(state);
        BlogPostEntity post = savePost(teamId, null, withdrawn, SNAPSHOT_NAME);
        flushAndClear();

        for (Long viewer : viewers()) {
            JsonNode list = ok(get("/api/v1/public/teams/{t}/posts", teamId), viewer);
            assertWithdrawnIdentity(bySourceId(list, post.getId()).path("author"), list.toString(),
                    "チーム一覧 " + state + " viewer=" + viewer);
            JsonNode detail = ok(get("/api/v1/public/teams/{t}/posts/{p}", teamId, post.getId()), viewer);
            assertWithdrawnIdentity(detail.path("author"), detail.toString(), "チーム詳細 " + state + " viewer=" + viewer);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Withdrawn.class)
    @DisplayName("AC-5: 組織の公開一覧・詳細でも同じ（メンバー閲覧の実名表示経路を含む）")
    void ac5_組織公開記事の退会者表示(Withdrawn state) throws Exception {
        Long withdrawn = withdrawnAuthor(state);
        BlogPostEntity post = savePost(null, orgId, withdrawn, null);
        flushAndClear();

        for (Long viewer : viewers()) {
            JsonNode list = ok(get("/api/v1/public/organizations/{o}/posts", orgSlug), viewer);
            assertWithdrawnIdentity(bySourceId(list, post.getId()).path("author"), list.toString(),
                    "組織一覧 " + state + " viewer=" + viewer);
            JsonNode detail = ok(get("/api/v1/public/organizations/{o}/posts/{p}", orgSlug, post.getId()), viewer);
            assertWithdrawnIdentity(detail.path("author"), detail.toString(), "組織詳細 " + state + " viewer=" + viewer);
        }
    }

    @Test
    @DisplayName("AC-5（前提・回帰）: 有効な作者はメンバー閲覧で本名、未ログインで「投稿者」（実名表示経路が実際に通ることの陽性対照）")
    void ac5_有効作者は従来どおり() throws Exception {
        BlogPostEntity post = savePost(teamId, null, activeAuthorId, null);
        flushAndClear();

        JsonNode member = ok(get("/api/v1/public/teams/{t}/posts/{p}", teamId, post.getId()), memberViewerId);
        assertThat(member.path("author").path("displayLabel").asText()).isEqualTo("有効作者");
        JsonNode anonymous = ok(get("/api/v1/public/teams/{t}/posts/{p}", teamId, post.getId()), null);
        assertThat(anonymous.path("author").path("displayLabel").asText()).isEqualTo("投稿者");
    }

    // ═════════════════════════ AC-7 ═════════════════════════

    @Test
    @DisplayName("AC-7: 全作者 null の公開一覧は 200（Map.of().get(null) の NPE で 500 にしない）で全員「名無しさん」")
    void ac7_全作者nullの公開一覧() throws Exception {
        savePost(teamId, null, null, null);
        savePost(teamId, null, null, null);
        flushAndClear();

        for (Long viewer : viewers()) {
            JsonNode list = ok(get("/api/v1/public/teams/{t}/posts", teamId), viewer);
            assertThat(list.path("content").size()).isEqualTo(2);
            for (JsonNode item : list.path("content")) {
                assertThat(item.path("author").path("displayLabel").asText()).isEqualTo(WITHDRAWN_LABEL);
            }
        }
    }

    @Test
    @DisplayName("AC-7: 全 0・全退会者・重複 ID・有効作者との混在ページも 200 で、欠落作者だけ「名無しさん」")
    void ac7_混在ページ() throws Exception {
        Long deleted = withdrawnAuthor(Withdrawn.DELETED_AT);
        Long purged = withdrawnAuthor(Withdrawn.PURGED);
        List<Long> withdrawnPosts = new ArrayList<>();
        for (Long author : Arrays.asList(0L, 0L, deleted, deleted, purged, purged, null)) {
            withdrawnPosts.add(savePost(teamId, null, author, SNAPSHOT_NAME).getId());
        }
        Long activePost = savePost(teamId, null, activeAuthorId, null).getId();
        flushAndClear();

        JsonNode list = ok(get("/api/v1/public/teams/{t}/posts", teamId).param("size", "50"), memberViewerId);
        for (Long id : withdrawnPosts) {
            assertWithdrawnIdentity(bySourceId(list, id).path("author"), list.toString(), "混在ページ post=" + id);
        }
        assertThat(bySourceId(list, activePost).path("author").path("displayLabel").asText()).isEqualTo("有効作者");
    }

    // ═════════════════════════ AC-8 ═════════════════════════

    @Test
    @DisplayName("AC-8: 退会受付で「名無しさん」→ 取消で本名に戻る → 再退会で再び「名無しさん」（メンバー閲覧）")
    void ac8_受付取消再退会() throws Exception {
        Long author = saveUser("cycle", "周期", "作者");
        BlogPostEntity post = savePost(teamId, null, author, null);
        flushAndClear();
        String path = "/api/v1/public/teams/{t}/posts/{p}";

        setDeletedAt(author, true);
        assertThat(ok(get(path, teamId, post.getId()), memberViewerId).path("author").path("displayLabel").asText())
                .isEqualTo(WITHDRAWN_LABEL);
        setDeletedAt(author, false);
        assertThat(ok(get(path, teamId, post.getId()), memberViewerId).path("author").path("displayLabel").asText())
                .as("取消後は従来の本名表示に戻る").isEqualTo("周期作者");
        setDeletedAt(author, true);
        assertThat(ok(get(path, teamId, post.getId()), memberViewerId).path("author").path("displayLabel").asText())
                .isEqualTo(WITHDRAWN_LABEL);
    }

    @Test
    @DisplayName("AC-8（回帰）: 凍結（FROZEN・未退会）の作者は対象外で、メンバー閲覧は従来どおり本名")
    void ac8_凍結は対象外() throws Exception {
        Long frozen = saveUser("frozen", "凍結", "作者");
        em.flush();
        em.createNativeQuery("UPDATE users SET status = 'FROZEN' WHERE id = :id").setParameter("id", frozen)
                .executeUpdate();
        BlogPostEntity post = savePost(teamId, null, frozen, null);
        flushAndClear();

        assertThat(ok(get("/api/v1/public/teams/{t}/posts/{p}", teamId, post.getId()), memberViewerId)
                .path("author").path("displayLabel").asText()).isEqualTo("凍結作者");
    }

    // ═════════════════════════ AC-10 ═════════════════════════

    @Test
    @DisplayName("AC-10（回帰）: 退会者の非公開・下書き・public_visible=false の記事は従来どおり公開面に出ず、詳細は 404")
    void ac10_非公開と下書きは遮断() throws Exception {
        Long withdrawn = withdrawnAuthor(Withdrawn.DELETED_AT);
        BlogPostEntity draft = savePost(teamId, null, withdrawn, null, Visibility.PUBLIC, PostStatus.DRAFT, true);
        BlogPostEntity members = savePost(teamId, null, withdrawn, null, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED,
                true);
        BlogPostEntity hidden = savePost(teamId, null, withdrawn, null, Visibility.PUBLIC, PostStatus.PUBLISHED, false);
        flushAndClear();

        for (Long viewer : viewers()) {
            JsonNode list = ok(get("/api/v1/public/teams/{t}/posts", teamId), viewer);
            for (BlogPostEntity post : List.of(draft, members, hidden)) {
                assertThat(bySourceIdOrNull(list, post.getId())).as("一覧 post=" + post.getId()).isNull();
                MockHttpServletRequestBuilder request = get("/api/v1/public/teams/{t}/posts/{p}", teamId, post.getId());
                if (viewer != null) {
                    request.with(user(viewer.toString()));
                }
                assertThat(mockMvc.perform(request.locale(java.util.Locale.JAPANESE)).andReturn().getResponse().getStatus())
                        .as("詳細 post=" + post.getId() + " viewer=" + viewer).isEqualTo(404);
            }
        }
    }

    // ═════════════════════════ AC-11 ═════════════════════════

    @Test
    @DisplayName("AC-11: 公開一覧の作者照会は返却ページ単位で最大1回（退会者の固定表示と同時に）、全 null/0 のページでは照会しない")
    void ac11_作者照会は1ページ1回() throws Exception {
        Long emptyTeam = TeamOrgFixtureHelper.insertTeam(em, "空の公開チーム", "pp-wd-empty-" + key);
        Long nullTeam = TeamOrgFixtureHelper.insertTeam(em, "作者欠落の公開チーム", "pp-wd-null-" + key);
        Long withdrawn = withdrawnAuthor(Withdrawn.PURGED);
        List<Long> withdrawnPosts = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            Long author = i % 3 == 0 ? withdrawn : saveUser("cnt-" + i, "計数", "作者" + i);
            // 有効作者の記事は本名スナップショットを持たせない（メンバー閲覧では有効作者のスナップショットが正しく表示され、
            // ページ全体に SNAPSHOT_NAME が無いことを見る assertWithdrawnIdentity と両立しないため）
            Long id = savePost(teamId, null, author, author.equals(withdrawn) ? SNAPSHOT_NAME : null).getId();
            if (author.equals(withdrawn)) {
                withdrawnPosts.add(id);
            }
        }
        for (Long author : Arrays.asList(null, 0L, null)) {
            savePost(nullTeam, null, author, null);
        }
        flushAndClear();

        int baseline = measure(get("/api/v1/public/teams/{t}/posts", emptyTeam)).count;
        Measured page = measure(get("/api/v1/public/teams/{t}/posts", teamId).param("size", "20"));
        Measured allNull = measure(get("/api/v1/public/teams/{t}/posts", nullTeam));

        for (Long id : withdrawnPosts) {
            assertWithdrawnIdentity(bySourceId(page.body, id).path("author"), page.body.toString(), "計測中 post=" + id);
        }
        assertThat(page.count - baseline).as("作者照会の増分 sqls=%s", page.sqls).isLessThanOrEqualTo(1);
        assertThat(allNull.count - baseline).as("全 null/0 ページの作者照会 sqls=%s", allNull.sqls).isZero();
    }

    // ═════════════════════════ ヘルパー ═════════════════════════

    private record Measured(int count, List<String> sqls, JsonNode body) {
    }

    private Measured measure(MockHttpServletRequestBuilder request) throws Exception {
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            MvcResult result = mockMvc.perform(request.locale(java.util.Locale.JAPANESE).with(user(memberViewerId.toString()))).andReturn();
            assertThat(result.getResponse().getStatus()).as("計測対象は 200 body=%s",
                    result.getResponse().getContentAsString()).isEqualTo(200);
            List<String> users = capture.capturedSqls().stream().filter(s -> USERS_SELECT.matcher(s).find()).toList();
            return new Measured(users.size(), users, objectMapper.readTree(result.getResponse().getContentAsString()));
        }
    }

    /** 未ログイン（null）・非所属・メンバー（実名表示経路）・SYSTEM_ADMIN。 */
    private List<Long> viewers() {
        return Arrays.asList(null, outsiderId, memberViewerId, systemAdminId);
    }

    private void assertWithdrawnIdentity(JsonNode author, String whole, String description) {
        assertThat(author.path("displayLabel").asText()).as(description + " displayLabel").isEqualTo(WITHDRAWN_LABEL);
        assertThat(whole).as(description + " 本名スナップショットを出さない").doesNotContain(SNAPSHOT_NAME)
                .doesNotContain(CURRENT_NAME_LAST);
        assertThat(whole).as(description + " 旧 ID 由来のハッシュを出さない")
                .doesNotContain(IdentityVisibilityResolver.fallbackDisplayName(1L, null).replaceAll("#.*$", "#"));
    }

    private JsonNode ok(MockHttpServletRequestBuilder request, Long viewer) throws Exception {
        if (viewer != null) {
            request.with(user(viewer.toString()));
        }
        MvcResult result = mockMvc.perform(request.locale(java.util.Locale.JAPANESE)).andReturn();
        assertThat(result.getResponse().getStatus())
                .as("200 を期待 viewer=%s body=%s", viewer, result.getResponse().getContentAsString()).isEqualTo(200);
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private static JsonNode bySourceId(JsonNode page, Long id) {
        JsonNode found = bySourceIdOrNull(page, id);
        assertThat(found).as("sourceId=" + id + " が一覧に無い body=" + page).isNotNull();
        return found;
    }

    private static JsonNode bySourceIdOrNull(JsonNode page, Long id) {
        for (JsonNode item : page.path("content")) {
            if (item.path("sourceId").asLong() == id) {
                return item;
            }
        }
        return null;
    }

    private Long withdrawnAuthor(Withdrawn state) {
        Long id = saveUser("withdrawn-" + state.name().toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 4),
                CURRENT_NAME_LAST, "名");
        em.flush();
        if (state == Withdrawn.DELETED_AT) {
            setDeletedAt(id, true);
        } else {
            em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", id).executeUpdate();
            flushAndClear();
        }
        return id;
    }

    private void setDeletedAt(Long userId, boolean deleted) {
        em.flush();
        em.createNativeQuery("UPDATE users SET deleted_at = " + (deleted ? "NOW()" : "NULL") + " WHERE id = :id")
                .setParameter("id", userId).executeUpdate();
        flushAndClear();
    }

    private void flushAndClear() {
        em.flush();
        em.clear();
    }

    private BlogPostEntity savePost(Long team, Long org, Long author, String snapshot) {
        return savePost(team, org, author, snapshot, Visibility.PUBLIC, PostStatus.PUBLISHED, true);
    }

    private BlogPostEntity savePost(Long team, Long org, Long author, String snapshot, Visibility visibility,
                                    PostStatus status, boolean publicVisible) {
        String slug = "pp-wd-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(team).organizationId(org).authorId(author)
                .title("公開記事 " + slug).slug(slug).body("公開本文 " + slug)
                .postType(PostType.BLOG).visibility(visibility).status(status)
                .publishedAt(status == PostStatus.PUBLISHED ? LocalDateTime.now().minusDays(1) : null)
                .authorRealNameSnapshot(snapshot).publicVisible(publicVisible)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        return post;
    }

    private Long saveUser(String role, String lastName, String firstName) {
        UserEntity entity = UserEntity.builder()
                .email("pp-wd-" + role + "-" + key + "-" + UUID.randomUUID().toString().substring(0, 6) + "@example.com")
                .lastName(lastName).firstName(firstName).displayName("公開記事 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
