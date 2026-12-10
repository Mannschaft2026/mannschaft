package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.i18n.UserLocaleCache;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261206-2114 ブログ記事の複製の試練。
 *
 * <ul>
 *   <li>複製は名義（social_profile_id）を保つ。匿名名義（ソーシャルプロフィール）の記事の複製が実名名義にならない。</li>
 *   <li>複製タイトルの接尾辞は利用者の言語（ログイン済みは users.locale。UserLocaleFilter の解決順位）に合わせる。</li>
 *   <li>書込の門: 個人記事は作者本人、チーム・組織の記事はスコープの ADMIN と {@code MANAGE_CONTENT} を持つ DEPUTY_ADMIN が
 *       201（CMP-261207-0832。作者本人でも MEMBER は 403 COMMON_002）、閲覧できる一般メンバーは 403 COMMON_002、
 *       閲覧できない記事は 404 CMS_001。</li>
 * </ul>
 *
 * <p>言語は実 HTTP 境界（Security フィルタ鎖・UserLocaleFilter）で解決させるため、principal が userId 文字列の
 * Authentication を差す（{@code ErrorMessageLocaleHttpIT} と同じ型）。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261206-2114 ブログ記事の複製（名義・接尾辞の言語・権限）")
class BlogPostDuplicateIT extends AbstractMySqlIntegrationTest {

    private static final String POSTS = "/api/v1/blog/posts";
    private static final String TITLE = "春の大会レポート";
    private static final Pattern JAPANESE = Pattern.compile("[ぁ-ゖァ-ヶ]");

    enum Scope { TEAM, ORGANIZATION, PERSONAL }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private UserLocaleCache userLocaleCache;
    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long teamId;
    private Long orgId;
    private Long authorId;
    private Long memberId;
    private Long teamAdminId;
    private Long teamDeputyId;
    private Long orgAdminId;
    private Long orgDeputyId;

    @BeforeEach
    void setUp() {
        // コンテキスト共有で userId が再利用されると、キャッシュに残った旧 locale が users.locale を上書きする
        userLocaleCache.clear();
        key = UUID.randomUUID().toString().substring(0, 8);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "複製のチーム", "blog-dup-team-" + key);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "複製の組織", "blog-dup-org-" + key);
        authorId = saveUser("author", "ja");
        memberId = saveUser("member", "ja");
        teamAdminId = saveUser("team-admin", "ja");
        teamDeputyId = saveUser("team-deputy", "ja");
        orgAdminId = saveUser("org-admin", "ja");
        orgDeputyId = saveUser("org-deputy", "ja");
        for (Long user : List.of(authorId, memberId)) {
            MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, user, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, teamAdminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, teamAdminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, teamDeputyId, "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, teamDeputyId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, orgAdminId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, orgDeputyId, "DEPUTY_ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, orgDeputyId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        // CMP-261207-0832: スコープ管理者として書けるのは MANAGE_CONTENT を持つ DEPUTY_ADMIN だけ
        MembershipTestHelper.grantTeamDeputyPermission(em, teamDeputyId, teamId, "MANAGE_CONTENT");
        MembershipTestHelper.grantOrganizationDeputyPermission(em, orgDeputyId, orgId, "MANAGE_CONTENT");
        em.flush();
    }

    // ===================== 名義（social_profile_id） =====================

    @Test
    @DisplayName("匿名名義（ソーシャルプロフィール）の個人記事を複製すると、複製も同じ social_profile_id を持つ")
    void 匿名名義の記事の複製は名義を保つ() throws Exception {
        Long profileId = saveSocialProfile(authorId);
        BlogPostEntity original = save(Scope.PERSONAL, PostStatus.PUBLISHED, profileId);

        Long copyId = duplicate(original, authorId, null);

        assertThat(column(copyId, "social_profile_id")).as("複製が実名名義（NULL）にならない").isEqualTo(profileId);
        assertThat(column(copyId, "user_id")).isEqualTo(authorId);
        assertThat(column(copyId, "status")).isEqualTo("DRAFT");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("実名名義の記事の複製は social_profile_id が NULL のまま")
    void 実名名義の記事の複製は名義なしのまま(Scope scope) throws Exception {
        BlogPostEntity original = save(scope, PostStatus.PUBLISHED, null);

        Long copyId = duplicate(original, writerOf(scope), null);

        assertThat(column(copyId, "social_profile_id")).isNull();
        assertThat(column(copyId, "status")).isEqualTo("DRAFT");
    }

    @Test
    @DisplayName("無効化したプロフィール名義の記事の複製は 403 COMMON_002（実名へ倒さない）。複製は作られない")
    void 無効化したプロフィール名義の記事の複製は403() throws Exception {
        Long profileId = saveSocialProfile(authorId, false);
        BlogPostEntity original = save(Scope.PERSONAL, PostStatus.PUBLISHED, profileId);
        long before = postCount();

        MvcResult res = perform(original.getId(), authorId, null);

        assertThat(res.getResponse().getStatus()).isEqualTo(403);
        assertThat(json(res).path("error").path("code").asText()).isEqualTo("COMMON_002");
        assertThat(postCount()).as("複製が作られない").isEqualTo(before);
    }

    @Test
    @DisplayName("他人のプロフィール名義になっている個人記事（DB 直作成）を作者が複製すると 403 COMMON_002。複製は作られない")
    void 他人のプロフィール名義の記事の複製は403() throws Exception {
        Long othersProfileId = saveSocialProfile(memberId);
        BlogPostEntity original = save(Scope.PERSONAL, PostStatus.PUBLISHED, othersProfileId);
        long before = postCount();

        MvcResult res = perform(original.getId(), authorId, null);

        assertThat(res.getResponse().getStatus()).isEqualTo(403);
        assertThat(json(res).path("error").path("code").asText()).isEqualTo("COMMON_002");
        assertThat(postCount()).as("複製が作られない").isEqualTo(before);
    }

    // ===================== 接尾辞の言語 =====================

    @ParameterizedTest(name = "users.locale={0} Accept-Language={1}")
    @CsvSource({
            "ja, en, 春の大会レポート（コピー）",
            "en, ja, 春の大会レポート (Copy)",
            "de, ja, 春の大会レポート (Kopie)",
            "es, ja, 春の大会レポート (copia)",
            "ko, ja, 春の大会レポート (사본)",
            "zh, ja, 春の大会レポート（副本）",
    })
    @DisplayName("複製タイトルの接尾辞は利用者の言語（ログイン済みは users.locale が Accept-Language より優先）")
    void 接尾辞は利用者の言語に合わせる(String userLocale, String acceptLanguage, String expected) throws Exception {
        Long viewer = saveUser("lang-" + userLocale, userLocale);
        MembershipTestHelper.insertMembership(em, viewer, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, viewer, "ADMIN", teamId, null); // CMP-261207-0832: チームの記事へ書けるのはスコープ管理者
        em.flush();
        BlogPostEntity original = saveBy(Scope.TEAM, PostStatus.DRAFT, null, viewer);

        MvcResult res = perform(original.getId(), viewer, acceptLanguage);

        assertThat(res.getResponse().getStatus()).isEqualTo(201);
        String title = json(res).path("data").path("content").path("title").asText();
        assertThat(title).isEqualTo(expected);
        assertThat(column(json(res).path("data").path("id").asLong(), "title")).isEqualTo(expected);
    }

    @Test
    @DisplayName("非対応言語（users.locale=fr）は ja の接尾辞に倒れる")
    void 非対応言語はjaに倒れる() throws Exception {
        Long viewer = saveUser("lang-fr", "fr");
        MembershipTestHelper.insertMembership(em, viewer, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, viewer, "ADMIN", teamId, null); // CMP-261207-0832: チームの記事へ書けるのはスコープ管理者
        em.flush();
        BlogPostEntity original = saveBy(Scope.TEAM, PostStatus.DRAFT, null, viewer);

        MvcResult res = perform(original.getId(), viewer, "fr");

        assertThat(res.getResponse().getStatus()).isEqualTo(201);
        assertThat(json(res).path("data").path("content").path("title").asText()).isEqualTo(TITLE + "（コピー）");
    }

    @Test
    @DisplayName("200 字のタイトル × de: 接尾辞の分だけ元のタイトルを切り詰め、200 字に収める")
    void 上限長のタイトルは接尾辞の分だけ切り詰める() throws Exception {
        Long viewer = saveUser("long-de", "de");
        MembershipTestHelper.insertMembership(em, viewer, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, viewer, "ADMIN", teamId, null); // CMP-261207-0832: チームの記事へ書けるのはスコープ管理者
        em.flush();
        String longTitle = "a".repeat(200);
        BlogPostEntity original = saveTitled(Scope.TEAM, PostStatus.DRAFT, null, viewer, longTitle);

        MvcResult res = perform(original.getId(), viewer, null);

        assertThat(res.getResponse().getStatus()).as(res.getResponse().getContentAsString()).isEqualTo(201);
        String expected = "a".repeat(200 - " (Kopie)".length()) + " (Kopie)";
        assertThat(json(res).path("data").path("content").path("title").asText()).isEqualTo(expected);
        assertThat(column(json(res).path("data").path("id").asLong(), "title")).isEqualTo(expected);
        assertThat(expected).hasSize(200);
    }

    @Test
    @DisplayName("サロゲートペアを含むタイトル: codePoint 単位で切り詰め、ペアを割らずに 200 文字に収める")
    void サロゲートペアを割らずに切り詰める() throws Exception {
        String kichi = new String(Character.toChars(0x20BB7)); // 「𠮷」（サロゲートペア）
        String title = kichi.repeat(199);
        BlogPostEntity original = saveTitled(Scope.TEAM, PostStatus.DRAFT, null, authorId, title);

        MvcResult res = perform(original.getId(), teamAdminId, null);

        assertThat(res.getResponse().getStatus()).as(res.getResponse().getContentAsString()).isEqualTo(201);
        String expected = kichi.repeat(200 - "（コピー）".length()) + "（コピー）";
        String actual = json(res).path("data").path("content").path("title").asText();
        assertThat(actual).isEqualTo(expected);
        assertThat(actual.codePointCount(0, actual.length())).isEqualTo(200);
        assertThat(column(json(res).path("data").path("id").asLong(), "title")).isEqualTo(expected);
    }

    @Test
    @DisplayName("ja 以外の 5 言語の接尾辞は仮名を含まず、互いに異なる")
    void ja以外の接尾辞は日本語を含まない() throws Exception {
        Set<String> suffixes = new HashSet<>();
        for (String lang : List.of("en", "de", "es", "ko", "zh")) {
            Long viewer = saveUser("suffix-" + lang, lang);
            MembershipTestHelper.insertMembership(em, viewer, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, viewer, "ADMIN", teamId, null); // CMP-261207-0832: チームの記事へ書けるのはスコープ管理者
            em.flush();
            BlogPostEntity original = saveBy(Scope.TEAM, PostStatus.DRAFT, null, viewer);
            MvcResult res = perform(original.getId(), viewer, lang);
            assertThat(res.getResponse().getStatus()).as(lang).isEqualTo(201);
            String title = json(res).path("data").path("content").path("title").asText();
            assertThat(title).as(lang).startsWith(TITLE);
            String suffix = title.substring(TITLE.length());
            assertThat(suffix).as(lang).isNotBlank().doesNotContainPattern(JAPANESE);
            suffixes.add(suffix);
        }
        assertThat(suffixes).hasSize(5);
    }

    // ===================== 権限（書込の門・既存どおり） =====================

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Scope.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("スコープの ADMIN・DEPUTY_ADMIN（MANAGE_CONTENT）は他人の記事でも 201")
    void 管理者と副管理者は201(Scope scope) throws Exception {
        List<Long> writers = scope == Scope.TEAM
                ? List.of(teamAdminId, teamDeputyId)
                : List.of(orgAdminId, orgDeputyId);
        for (Long writer : writers) {
            BlogPostEntity original = save(scope, PostStatus.DRAFT, null);
            MvcResult res = perform(original.getId(), writer, null);
            assertThat(res.getResponse().getStatus()).as("writer=%s", writer).isEqualTo(201);
            Long copyId = json(res).path("data").path("id").asLong();
            assertThat(copyId).isNotEqualTo(original.getId());
            assertThat(column(copyId, "status")).isEqualTo("DRAFT");
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Scope.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("作者本人でも MEMBER はチーム・組織の記事を複製できない（閲覧できるので 403 COMMON_002）。複製は作られない（CMP-261207-0832）")
    void 作者のMEMBERは403(Scope scope) throws Exception {
        BlogPostEntity own = save(scope, PostStatus.DRAFT, null);
        long before = postCount();

        MvcResult res = perform(own.getId(), authorId, null);

        assertThat(res.getResponse().getStatus()).isEqualTo(403);
        assertThat(json(res).path("error").path("code").asText()).isEqualTo("COMMON_002");
        assertThat(postCount()).as("複製が作られない").isEqualTo(before);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Scope.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("同スコープの一般メンバー: 他人の公開記事は 403 COMMON_002、他人の下書きは 404 CMS_001（既存どおり）")
    void 一般メンバーは他人の記事を複製できない(Scope scope) throws Exception {
        BlogPostEntity published = save(scope, PostStatus.PUBLISHED, null);
        MvcResult forbidden = perform(published.getId(), memberId, null);
        assertThat(forbidden.getResponse().getStatus()).isEqualTo(403);
        assertThat(json(forbidden).path("error").path("code").asText()).isEqualTo("COMMON_002");

        BlogPostEntity draft = save(scope, PostStatus.DRAFT, null);
        MvcResult hidden = perform(draft.getId(), memberId, null);
        assertThat(hidden.getResponse().getStatus()).isEqualTo(404);
        assertThat(json(hidden).path("error").path("code").asText()).isEqualTo("CMS_001");
    }

    @Test
    @DisplayName("匿名名義の個人記事は、作者以外には 404（名義の持ち主が漏れない）")
    void 匿名名義の個人記事は他人には404() throws Exception {
        Long profileId = saveSocialProfile(authorId);
        BlogPostEntity original = save(Scope.PERSONAL, PostStatus.DRAFT, profileId);
        MvcResult res = perform(original.getId(), memberId, null);
        assertThat(res.getResponse().getStatus()).isEqualTo(404);
        assertThat(json(res).path("error").path("code").asText()).isEqualTo("CMS_001");
    }

    // ===================== helpers =====================

    /** 記事のスコープに書き込める人（CMP-261207-0832: 個人は作者本人、チーム・組織はスコープ ADMIN）。 */
    private Long writerOf(Scope scope) {
        return switch (scope) {
            case TEAM -> teamAdminId;
            case ORGANIZATION -> orgAdminId;
            case PERSONAL -> authorId;
        };
    }

    private Long duplicate(BlogPostEntity original, Long viewer, String acceptLanguage) throws Exception {
        MvcResult res = perform(original.getId(), viewer, acceptLanguage);
        assertThat(res.getResponse().getStatus()).as(res.getResponse().getContentAsString()).isEqualTo(201);
        return json(res).path("data").path("id").asLong();
    }

    private MvcResult perform(Long postId, Long viewer, String acceptLanguage) throws Exception {
        var builder = post(POSTS + "/{id}/duplicate", postId)
                .with(authentication(new UsernamePasswordAuthenticationToken(String.valueOf(viewer), null, List.of())));
        if (acceptLanguage != null) {
            builder.header("Accept-Language", acceptLanguage);
        }
        return mockMvc.perform(builder).andReturn();
    }

    private long postCount() {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM blog_posts").getSingleResult()).longValue();
    }

    private JsonNode json(MvcResult res) throws Exception {
        return objectMapper.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private Object column(Long postId, String col) {
        em.flush();
        Object v = em.createNativeQuery("SELECT " + col + " FROM blog_posts WHERE id = :id")
                .setParameter("id", postId).getSingleResult();
        if (v instanceof Number n) {
            return n.longValue();
        }
        return v == null ? null : v.toString();
    }

    private BlogPostEntity save(Scope scope, PostStatus status, Long socialProfileId) {
        return saveBy(scope, status, socialProfileId, authorId);
    }

    private BlogPostEntity saveBy(Scope scope, PostStatus status, Long socialProfileId, Long author) {
        return saveTitled(scope, status, socialProfileId, author, TITLE);
    }

    private BlogPostEntity saveTitled(Scope scope, PostStatus status, Long socialProfileId, Long author, String title) {
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(scope == Scope.TEAM ? teamId : null)
                .organizationId(scope == Scope.ORGANIZATION ? orgId : null)
                .userId(scope == Scope.PERSONAL ? author : null)
                .socialProfileId(socialProfileId)
                .authorId(author)
                .title(title).slug("dup-" + UUID.randomUUID()).body("本文")
                .postType(PostType.BLOG)
                .visibility(scope == Scope.PERSONAL ? Visibility.PRIVATE : Visibility.MEMBERS_ONLY)
                .status(status)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        em.flush();
        return post;
    }

    private Long saveSocialProfile(Long userId) {
        return saveSocialProfile(userId, true);
    }

    private Long saveSocialProfile(Long userId, boolean active) {
        em.createNativeQuery("INSERT INTO user_social_profiles (user_id, handle, display_name, is_active, created_at, updated_at) VALUES (:u, :h, :d, :a, NOW(), NOW())")
                .setParameter("u", userId)
                .setParameter("a", active)
                .setParameter("h", "dup" + key + userId)
                .setParameter("d", "匿名の書き手")
                .executeUpdate();
        Object id = em.createNativeQuery("SELECT id FROM user_social_profiles WHERE handle = :h")
                .setParameter("h", "dup" + key + userId).getSingleResult();
        return ((Number) id).longValue();
    }

    private Long saveUser(String role, String locale) {
        UserEntity entity = UserEntity.builder().email("blog-dup-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("複製 " + role).isSearchable(true)
                .locale(locale).timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
