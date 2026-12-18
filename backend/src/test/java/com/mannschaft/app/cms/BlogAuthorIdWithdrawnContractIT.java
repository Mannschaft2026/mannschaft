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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261218-1621 PR2 試練: ブログ（チーム／組織の一覧・詳細、個人記事の一覧・詳細）で退会者の旧ユーザー ID を返さない。
 *
 * <p>退会者 = users 行が無い（パージ済み）／ {@code deleted_at} あり（退会受付中）／ ID 0。凍結など未退会のユーザーは対象外。
 * DB の作者列は孤児 ID のまま残す（V104.001・F19.1 §11.1）。API の {@code scope.authorId}（個人記事は {@code scope.userId} も）
 * だけを null にする。</p>
 *
 * <ul>
 *   <li>AC-2: 一覧・詳細で退会者の {@code scope.authorId} が null。有効作者は従来どおり ID を返す。</li>
 *   <li>AC-7: 全作者 null／全 0／全退会者／重複 ID／authorId と userId の一方だけ欠落のページでも 500 にならない。</li>
 *   <li>AC-8: 退会受付→取消→再退会の各時点。取消後は ID が戻る。凍結ユーザーは対象外。最終ページ・範囲外ページ。</li>
 *   <li>AC-9（部分）: 一括照会で一部の作者だけ欠損しても、その作者だけ null（照会自体の例外の伝播は
 *       {@code BlogPostScopeSlugResolverAuthorLookupFailureTest}）。</li>
 *   <li>AC-10: 未ログイン・本人・他人・他テナント管理者・SYSTEM_ADMIN。非公開・下書きは従来どおり遮断。</li>
 *   <li>AC-11: 作者の追加照会は返却ページ単位で最大1回・内部走査ページ数に依存しない・全 null/0 なら照会しない。</li>
 * </ul>
 *
 * <p>実 Security フィルタ（基底の {@code @AutoConfigureMockMvc}、addFilters=true）・実 F00・実 MySQL を通す。
 * DB・認可・自前 Bean はモックしない。照会回数は {@link SqlIntentCounter}（application-test.yml で常時登録の
 * StatementInspector）でスレッド単位に数える。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1621 PR2 ブログ応答の退会者 authorId 秘匿（試練）")
class BlogAuthorIdWithdrawnContractIT extends AbstractMySqlIntegrationTest {

    private static final String LIST = "/api/v1/blog/posts";
    private static final String DETAIL = "/api/v1/blog/posts/{slug}";
    private static final String PERSONAL_LIST = "/api/v1/users/{userId}/blog/posts";
    private static final String PERSONAL_DETAIL = "/api/v1/users/{userId}/blog/posts/{slug}";

    /** users テーブルを主表とする SELECT（作者・実在の照会）。 */
    private static final Pattern USERS_SELECT = Pattern.compile("(?is)\\bselect\\b.*\\bfrom\\s+`?users`?\\b");

    /** 退会者の3形態。 */
    enum Withdrawn {
        /** 退会受付中（users.deleted_at あり）。 */
        DELETED_AT,
        /** パージ済み（users 行が物理削除され、作者列は正の孤児 ID）。 */
        PURGED,
        /** ID 0。 */
        ZERO
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private String key;
    private Long teamId;
    private Long orgId;
    private Long otherTeamId;
    /** 有効な作者（チーム・組織の MEMBER）。 */
    private Long activeAuthorId;
    /** チーム・組織の MEMBER（作者ではない）。 */
    private Long memberId;
    /** どこにも所属しないログイン済みユーザー。 */
    private Long outsiderId;
    /** 他テナント（別チーム）の ADMIN。 */
    private Long foreignAdminId;
    /** SYSTEM_ADMIN（どこにも所属しない）。 */
    private Long systemAdminId;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "退会者ID秘匿のチーム", "wd-team-" + key);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "退会者ID秘匿の組織", "wd-org-" + key);
        otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "他テナントのチーム", "wd-other-" + key);
        activeAuthorId = saveUser("active");
        memberId = saveUser("member");
        outsiderId = saveUser("outsider");
        foreignAdminId = saveUser("foreign-admin");
        systemAdminId = saveUser("sysadmin");
        for (Long user : List.of(activeAuthorId, memberId)) {
            MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, user, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        em.flush();
    }

    // ═════════════════════════ AC-2 一覧・詳細 ═════════════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(Withdrawn.class)
    @DisplayName("AC-2: チームの一覧・詳細で退会者の scope.authorId は null、有効作者は従来どおり ID")
    void ac2_チーム一覧と詳細(Withdrawn state) throws Exception {
        Long withdrawnId = withdrawnAuthor(state);
        String withdrawnSlug = savePost(teamId, null, null, withdrawnId, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
        String activeSlug = savePost(teamId, null, null, activeAuthorId, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
        flushAndClear();

        JsonNode list = okJson(get(LIST).param("teamId", teamId.toString()), memberId);
        assertAuthorIdNull(bySlug(list, withdrawnSlug), "一覧の退会者(" + state + ")");
        assertThat(bySlug(list, activeSlug).path("scope").path("authorId").asLong())
                .as("一覧の有効作者は従来どおり").isEqualTo(activeAuthorId);

        JsonNode detail = okJson(get(DETAIL, withdrawnSlug).param("teamId", teamId.toString()), memberId).path("data");
        assertAuthorIdNull(detail, "詳細の退会者(" + state + ")");
        JsonNode activeDetail = okJson(get(DETAIL, activeSlug).param("teamId", teamId.toString()), memberId).path("data");
        assertThat(activeDetail.path("scope").path("authorId").asLong()).isEqualTo(activeAuthorId);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Withdrawn.class)
    @DisplayName("AC-2: 組織の一覧・詳細で退会者の scope.authorId は null、有効作者は従来どおり ID")
    void ac2_組織一覧と詳細(Withdrawn state) throws Exception {
        Long withdrawnId = withdrawnAuthor(state);
        String withdrawnSlug = savePost(null, orgId, null, withdrawnId, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
        String activeSlug = savePost(null, orgId, null, activeAuthorId, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
        flushAndClear();

        JsonNode list = okJson(get(LIST).param("organizationId", orgId.toString()), memberId);
        assertAuthorIdNull(bySlug(list, withdrawnSlug), "組織一覧の退会者(" + state + ")");
        assertThat(bySlug(list, activeSlug).path("scope").path("authorId").asLong()).isEqualTo(activeAuthorId);

        JsonNode detail = okJson(get(DETAIL, withdrawnSlug).param("organizationId", orgId.toString()), memberId)
                .path("data");
        assertAuthorIdNull(detail, "組織詳細の退会者(" + state + ")");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Withdrawn.class)
    @DisplayName("AC-2/AC-7: 個人記事で作者だけ退会者（userId は有効な持ち主）のとき、一覧・詳細・?userId= 詳細とも scope.authorId は null・scope.userId は持ち主の ID")
    void ac2_個人記事の作者だけ退会者(Withdrawn state) throws Exception {
        Long withdrawnId = withdrawnAuthor(state);
        String slug = savePost(null, null, activeAuthorId, withdrawnId, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
        flushAndClear();

        JsonNode list = okJson(get(PERSONAL_LIST, activeAuthorId), memberId);
        JsonNode item = bySlug(list, slug);
        assertAuthorIdNull(item, "個人一覧(" + state + ")");
        assertThat(item.path("scope").path("userId").asLong()).as("持ち主は有効なので userId は残す").isEqualTo(activeAuthorId);

        for (MockHttpServletRequestBuilder request : List.of(
                get(PERSONAL_DETAIL, activeAuthorId, slug),
                get(DETAIL, slug).param("userId", activeAuthorId.toString()))) {
            JsonNode detail = okJson(request, memberId).path("data");
            assertAuthorIdNull(detail, "個人詳細(" + state + ")");
            assertThat(detail.path("scope").path("userId").asLong()).isEqualTo(activeAuthorId);
        }
    }

    @Test
    @DisplayName("AC-2: 有効な持ち主の個人記事（作者＝持ち主）は従来どおり scope.userId・scope.authorId とも ID を返す（回帰）")
    void ac2_有効な個人記事は従来どおり() throws Exception {
        String slug = savePost(null, null, activeAuthorId, activeAuthorId, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
        flushAndClear();

        JsonNode item = bySlug(okJson(get(PERSONAL_LIST, activeAuthorId), memberId), slug);
        assertThat(item.path("scope").path("userId").asLong()).isEqualTo(activeAuthorId);
        assertThat(item.path("scope").path("authorId").asLong()).isEqualTo(activeAuthorId);
    }

    // ═════════════════════════ AC-7 空・null ═════════════════════════

    @Test
    @DisplayName("AC-7: 全作者 null／全 0／全退会者／重複 ID のページでも 200 で、各記事の scope.authorId は null")
    void ac7_全作者が欠落したページでも500にならない() throws Exception {
        Long deleted = withdrawnAuthor(Withdrawn.DELETED_AT);
        Long purged = withdrawnAuthor(Withdrawn.PURGED);
        List<Long> authors = new ArrayList<>();
        authors.add(null);
        authors.add(null);
        authors.add(0L);
        authors.add(0L);
        authors.add(deleted);
        authors.add(deleted);
        authors.add(purged);
        authors.add(purged);
        for (Long author : authors) {
            savePost(teamId, null, null, author, Visibility.PUBLIC, PostStatus.PUBLISHED);
        }
        flushAndClear();

        JsonNode list = okJson(get(LIST).param("teamId", teamId.toString()), memberId);
        assertThat(list.path("meta").path("total").asLong()).isEqualTo(authors.size());
        for (JsonNode item : list.path("data")) {
            assertAuthorIdNull(item, "全員欠落のページ " + item.path("content").path("slug").asText());
        }
    }

    @Test
    @DisplayName("AC-7/AC-9: 有効作者と退会者の混在ページでは、退会者の記事だけ null（有効作者の ID は残す）")
    void ac7_混在ページは退会者だけnull() throws Exception {
        Map<String, Long> expected = new LinkedHashMap<>();
        for (Withdrawn state : Withdrawn.values()) {
            expected.put(savePost(teamId, null, null, withdrawnAuthor(state), Visibility.PUBLIC, PostStatus.PUBLISHED)
                    .getSlug(), null);
        }
        expected.put(savePost(teamId, null, null, activeAuthorId, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug(),
                activeAuthorId);
        expected.put(savePost(teamId, null, null, null, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug(), null);
        flushAndClear();

        JsonNode list = okJson(get(LIST).param("teamId", teamId.toString()), memberId);
        expected.forEach((slug, authorId) -> {
            JsonNode item = bySlug(list, slug);
            if (authorId == null) {
                assertAuthorIdNull(item, "混在ページの欠落作者 " + slug);
            } else {
                assertThat(item.path("scope").path("authorId").asLong()).as("混在ページの有効作者").isEqualTo(authorId);
            }
        });
    }

    // ═════════════════════════ AC-8 境界値 ═════════════════════════

    @Test
    @DisplayName("AC-8: 退会受付で null → 退会取消で ID が戻る → 再退会で再び null（同じ記事・同じ作者）")
    void ac8_受付取消再退会() throws Exception {
        Long author = saveUser("cycle");
        String slug = savePost(teamId, null, null, author, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
        flushAndClear();

        setDeletedAt(author, true);
        assertAuthorIdNull(detailOf(slug), "退会受付中");

        setDeletedAt(author, false);
        assertThat(detailOf(slug).path("scope").path("authorId").asLong()).as("退会取消後は ID が戻る").isEqualTo(author);

        setDeletedAt(author, true);
        assertAuthorIdNull(detailOf(slug), "再退会");
    }

    @Test
    @DisplayName("AC-8: 凍結（FROZEN・未退会）の作者は対象外で ID を返す（回帰。凍結を退会扱いしない）")
    void ac8_凍結ユーザーは対象外() throws Exception {
        Long frozen = saveUser("frozen");
        em.createNativeQuery("UPDATE users SET status = 'FROZEN' WHERE id = :id").setParameter("id", frozen)
                .executeUpdate();
        String slug = savePost(teamId, null, null, frozen, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
        flushAndClear();

        assertThat(detailOf(slug).path("scope").path("authorId").asLong()).isEqualTo(frozen);
        assertThat(bySlug(okJson(get(LIST).param("teamId", teamId.toString()), memberId), slug)
                .path("scope").path("authorId").asLong()).isEqualTo(frozen);
    }

    @Test
    @DisplayName("AC-8: 最終ページの退会者は null、範囲外ページは 200 空一覧")
    void ac8_最終ページと範囲外ページ() throws Exception {
        Long withdrawn = withdrawnAuthor(Withdrawn.PURGED);
        for (int i = 0; i < 3; i++) {
            savePost(teamId, null, null, activeAuthorId, Visibility.PUBLIC, PostStatus.PUBLISHED);
        }
        // 作成日時の降順で最後（最終ページ）に来るよう、退会者の記事を最も古くする
        BlogPostEntity oldest = savePost(teamId, null, null, withdrawn, Visibility.PUBLIC, PostStatus.PUBLISHED);
        em.flush();
        em.createNativeQuery("UPDATE blog_posts SET created_at = :t WHERE id = :id")
                .setParameter("t", LocalDateTime.now().minusYears(1)).setParameter("id", oldest.getId()).executeUpdate();
        flushAndClear();

        JsonNode last = okJson(get(LIST).param("teamId", teamId.toString()).param("page", "1").param("size", "3"),
                memberId);
        assertThat(last.path("data").size()).isEqualTo(1);
        assertAuthorIdNull(last.path("data").get(0), "最終ページの退会者");

        JsonNode beyond = okJson(get(LIST).param("teamId", teamId.toString()).param("page", "9").param("size", "3"),
                memberId);
        assertThat(beyond.path("data").size()).isZero();
        assertThat(beyond.path("meta").path("total").asLong()).isEqualTo(4);
    }

    // ═════════════════════════ AC-10 認可 ═════════════════════════

    @Test
    @DisplayName("AC-10: 本人（有効作者）・他人・非所属・他テナント管理者・SYSTEM_ADMIN のいずれが見ても退会者の authorId は null、未ログインは従来どおり 401")
    void ac10_閲覧者を問わず退会者はnull() throws Exception {
        Long withdrawn = withdrawnAuthor(Withdrawn.DELETED_AT);
        String slug = savePost(teamId, null, null, withdrawn, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
        flushAndClear();

        for (Long viewer : List.of(activeAuthorId, memberId, outsiderId, foreignAdminId, systemAdminId)) {
            assertAuthorIdNull(bySlug(okJson(get(LIST).param("teamId", teamId.toString()), viewer), slug),
                    "一覧 viewer=" + viewer);
            assertAuthorIdNull(okJson(get(DETAIL, slug).param("teamId", teamId.toString()), viewer).path("data"),
                    "詳細 viewer=" + viewer);
        }
        assertThat(mockMvc.perform(get(LIST).param("teamId", teamId.toString())).andReturn().getResponse().getStatus())
                .as("未ログインの一覧").isEqualTo(401);
        assertThat(mockMvc.perform(get(DETAIL, slug).param("teamId", teamId.toString())).andReturn().getResponse()
                .getStatus()).as("未ログインの詳細").isEqualTo(401);
    }

    @Test
    @DisplayName("AC-10: 退会者の下書き・会員限定記事は従来どおり非所属者・他テナント管理者・SYSTEM_ADMIN に出ない（回帰。可視性を広げない）")
    void ac10_非公開と下書きは従来どおり遮断() throws Exception {
        Long withdrawn = withdrawnAuthor(Withdrawn.DELETED_AT);
        String draft = savePost(teamId, null, null, withdrawn, Visibility.PUBLIC, PostStatus.DRAFT).getSlug();
        String membersOnly = savePost(teamId, null, null, withdrawn, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED)
                .getSlug();
        flushAndClear();

        for (Long viewer : List.of(outsiderId, foreignAdminId, systemAdminId)) {
            JsonNode list = okJson(get(LIST).param("teamId", teamId.toString()), viewer);
            assertThat(bySlugOrNull(list, draft)).as("下書き viewer=" + viewer).isNull();
            assertThat(bySlugOrNull(list, membersOnly)).as("会員限定 viewer=" + viewer).isNull();
            for (String slug : List.of(draft, membersOnly)) {
                MvcResult result = mockMvc.perform(get(DETAIL, slug).param("teamId", teamId.toString())
                        .with(user(viewer.toString()))).andReturn();
                assertThat(result.getResponse().getStatus()).as("詳細 " + slug + " viewer=" + viewer).isEqualTo(404);
            }
        }
    }

    // ═════════════════════════ AC-11 性能 ═════════════════════════

    @Test
    @DisplayName("AC-11: 作者の追加照会は返却ページ単位で最大1回（退会者の null 化と同時に）、内部の走査ページ数（>100 件）に依存しない")
    void ac11_作者照会は1ページ1回() throws Exception {
        Long emptyTeam = TeamOrgFixtureHelper.insertTeam(em, "空のチーム", "wd-empty-" + key);
        MembershipTestHelper.insertMembership(em, outsiderId, ScopeType.TEAM, emptyTeam, RoleKind.MEMBER);
        Long withdrawn = withdrawnAuthor(Withdrawn.PURGED);
        // 非所属者に見えない会員限定記事を 120 件置き、走査（100 件単位）を 2 ページ以上にする
        for (int i = 0; i < 120; i++) {
            savePost(teamId, null, null, saveUserQuiet("hidden-" + i), Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
        }
        List<String> withdrawnSlugs = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            Long author = i % 2 == 0 ? withdrawn : saveUserQuiet("visible-" + i);
            String slug = savePost(teamId, null, null, author, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
            if (author.equals(withdrawn)) {
                withdrawnSlugs.add(slug);
            }
        }
        flushAndClear();

        int baseline = usersSelects(get(LIST).param("teamId", emptyTeam.toString()), outsiderId).count;
        Measured measured = usersSelects(get(LIST).param("teamId", teamId.toString()).param("size", "20"), outsiderId);
        Measured deep = usersSelects(get(LIST).param("teamId", teamId.toString()).param("page", "1").param("size", "20"),
                outsiderId);

        for (Measured m : List.of(measured, deep)) {
            for (String slug : withdrawnSlugs) {
                JsonNode item = bySlugOrNull(m.body, slug);
                if (item != null) {
                    assertAuthorIdNull(item, "AC-11 計測中の退会者 " + slug);
                }
            }
        }
        assertThat(measured.count - baseline).as("1ページ目の作者照会（users の SELECT）の増分 sqls=%s", measured.sqls)
                .isLessThanOrEqualTo(1);
        assertThat(deep.count - baseline).as("2ページ目（内部走査は2ページ）の作者照会の増分 sqls=%s", deep.sqls)
                .isLessThanOrEqualTo(1);
    }

    @Test
    @DisplayName("AC-11: 作者が全員 null・0 のページでは作者の照会をしない（回帰）")
    void ac11_全null0なら照会しない() throws Exception {
        Long emptyTeam = TeamOrgFixtureHelper.insertTeam(em, "空のチーム", "wd-empty0-" + key);
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, emptyTeam, RoleKind.MEMBER);
        for (Long author : java.util.Arrays.asList(null, 0L, null, 0L)) {
            savePost(teamId, null, null, author, Visibility.PUBLIC, PostStatus.PUBLISHED);
        }
        flushAndClear();

        int baseline = usersSelects(get(LIST).param("teamId", emptyTeam.toString()), memberId).count;
        Measured measured = usersSelects(get(LIST).param("teamId", teamId.toString()), memberId);
        assertThat(measured.body.path("data").size()).isEqualTo(4);
        assertThat(measured.count - baseline).as("全 null/0 のページの作者照会 sqls=%s", measured.sqls).isZero();
    }

    // ═════════════════════════ ヘルパー ═════════════════════════

    private record Measured(int count, List<String> sqls, JsonNode body) {
    }

    /** 1リクエストの users 主表 SELECT を現在スレッドで数える（MockMvc は同一スレッドで処理する）。 */
    private Measured usersSelects(MockHttpServletRequestBuilder request, Long viewer) throws Exception {
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            MvcResult result = mockMvc.perform(request.with(user(viewer.toString()))).andReturn();
            assertThat(result.getResponse().getStatus()).as("計測対象は 200").isEqualTo(200);
            List<String> users = capture.capturedSqls().stream().filter(s -> USERS_SELECT.matcher(s).find()).toList();
            return new Measured(users.size(), users, objectMapper.readTree(result.getResponse().getContentAsString()));
        }
    }

    private JsonNode detailOf(String slug) throws Exception {
        em.flush();
        em.clear();
        return okJson(get(DETAIL, slug).param("teamId", teamId.toString()), memberId).path("data");
    }

    private JsonNode okJson(MockHttpServletRequestBuilder request, Long viewer) throws Exception {
        MvcResult result = mockMvc.perform(request.with(user(viewer.toString()))).andReturn();
        assertThat(result.getResponse().getStatus())
                .as("200 を期待 body=%s", result.getResponse().getContentAsString()).isEqualTo(200);
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    /** scope.authorId が欠落または JSON null であること。旧 ID の値が出ていないこと。 */
    private static void assertAuthorIdNull(JsonNode post, String description) {
        assertThat(post).as(description + " の記事が応答に無い").isNotNull();
        JsonNode value = post.path("scope").get("authorId");
        assertThat(value == null || value.isNull()).as(description + " scope.authorId=" + value).isTrue();
    }

    private static JsonNode bySlug(JsonNode body, String slug) {
        JsonNode found = bySlugOrNull(body, slug);
        assertThat(found).as("slug=" + slug + " が一覧に無い").isNotNull();
        return found;
    }

    private static JsonNode bySlugOrNull(JsonNode body, String slug) {
        for (JsonNode item : body.path("data")) {
            if (slug.equals(item.path("content").path("slug").asText())) {
                return item;
            }
        }
        return null;
    }

    /** 退会者の作者 ID を作る（受付中＝deleted_at あり、パージ済み＝users 行なしの正の孤児 ID、0）。 */
    private Long withdrawnAuthor(Withdrawn state) {
        if (state == Withdrawn.ZERO) {
            return 0L;
        }
        Long id = saveUser("withdrawn-" + state.name().toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 4));
        em.flush();
        if (state == Withdrawn.DELETED_AT) {
            setDeletedAt(id, true);
        } else {
            em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", id).executeUpdate();
        }
        flushAndClear();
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

    private BlogPostEntity savePost(Long team, Long org, Long owner, Long author, Visibility visibility,
                                    PostStatus status) {
        String slug = "wd-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(team).organizationId(org).userId(owner).authorId(author)
                .title("記事 " + slug).slug(slug).body("本文 " + slug)
                .postType(PostType.BLOG).visibility(visibility).status(status)
                .publishedAt(status == PostStatus.PUBLISHED ? LocalDateTime.now().minusDays(1) : null)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        return post;
    }

    private Long saveUser(String role) {
        return saveUserQuiet(role);
    }

    private Long saveUserQuiet(String role) {
        UserEntity entity = UserEntity.builder()
                .email("wd-" + role + "-" + key + "-" + UUID.randomUUID().toString().substring(0, 6) + "@example.com")
                .lastName("試練").firstName(role).displayName("退会者秘匿 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
