package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.social.announcement.WithdrawnAuthorFixtures.AuthorState;
import com.mannschaft.app.social.announcement.WithdrawnAuthorProbe.Observed;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.mannschaft.app.social.announcement.WithdrawnAuthorFixtures.assertUserId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261218-1643 AC-3 試練（red 先行）: ピン留め（{@code PATCH .../announcements/{id}/pin}）とお知らせ化
 * （{@code POST .../announcements}）の<b>実コミット境界</b>。チーム・組織の両方。
 *
 * <p>方針: 「権限・帰属確認 → TX の外で作者照会 → 書き込み TX」。照会が失敗したら 500 で、書き込みは確定しない
 * （旧 ID も返さない）。拒否される要求（不可視・権限なし・ピン上限・作成資格なし・重複）は照会せず従来の応答のまま。</p>
 *
 * <p>テスト全体を {@code @Transactional} で包むと MockMvc の書き込みがテスト TX に参加しコミット境界を再現できないため
 * （TEST_CONVENTION §9.7）、前提データは {@link TransactionTemplate} で明示コミットし、要求後の状態は別 TX
 * （{@link JdbcTemplate}）から読む。後始末は自分が作った行だけ。先例: BlogSeriesUpdateCommitBoundaryIT。</p>
 *
 * <p>照会障害は {@link WithdrawnAuthorProbe#withFailingLookup}（UserStatusLookupService#filterExisting だけを失敗させる）。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1643 AC-3 ピン留め・お知らせ化の作者照会とコミット境界")
class AnnouncementWriteWithdrawnAuthorBoundaryIT extends AbstractMySqlIntegrationTest {

    private static final String FIXED_PINNED_AT = "2026-12-01 10:00:00";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserStatusLookupService userStatusLookupService;
    @PersistenceContext private EntityManager em;

    private String key;
    private Long teamId;
    private Long otherTeamId;
    private Long orgId;
    private Long otherOrgId;
    private Long adminA;
    private Long adminB;
    private Long member;
    private final List<Long> users = new ArrayList<>();

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        transactionTemplate.executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "境界のチーム", "wd1643-wt-" + key);
            otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "境界の他チーム", "wd1643-wt2-" + key);
            orgId = TeamOrgFixtureHelper.insertOrganization(em, "境界の組織", "wd1643-wo-" + key);
            otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "境界の他組織", "wd1643-wo2-" + key);
            adminA = admin("admin-a");
            adminB = admin("admin-b");
            member = track(WithdrawnAuthorFixtures.saveUser(em, "wd1643-wmember-" + key));
            MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, member, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        });
    }

    @AfterEach
    void cleanUp() {
        List<Long> teams = List.of(teamId, otherTeamId);
        List<Long> orgs = List.of(orgId, otherOrgId);
        for (Long t : teams) {
            jdbc.update("DELETE FROM announcement_feeds WHERE scope_type = 'TEAM' AND scope_id = ?", t);
            jdbc.update("DELETE FROM blog_posts WHERE team_id = ?", t);
        }
        for (Long o : orgs) {
            jdbc.update("DELETE FROM announcement_feeds WHERE scope_type = 'ORGANIZATION' AND scope_id = ?", o);
            jdbc.update("DELETE FROM blog_posts WHERE organization_id = ?", o);
        }
        for (Long u : users) {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", u);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", u);
        }
        for (Long u : users) {
            jdbc.update("DELETE FROM users WHERE id = ?", u);
        }
        teams.forEach(t -> jdbc.update("DELETE FROM teams WHERE id = ?", t));
        orgs.forEach(o -> jdbc.update("DELETE FROM organizations WHERE id = ?", o));
    }

    // ═════════════════ (a) ピン ON/OFF の照会失敗 ═════════════════

    @ParameterizedTest(name = "{0} ピン{1}")
    @CsvSource({"TEAM, ON", "TEAM, OFF", "ORGANIZATION, ON", "ORGANIZATION, OFF"})
    @DisplayName("AC-3a ピン ON/OFF とも、作者照会の失敗で 500・旧 ID 非返却・別 TX から見てピン状態／操作者／日時は不変")
    void ac3a_ピン操作の照会失敗で書き込みは確定しない(AnnouncementScopeType scope, String direction) throws Exception {
        Long registrant = withdrawnUser(AuthorState.PENDING);
        Long feedId = committedFeed(scope, registrant);
        boolean initiallyPinned = "OFF".equals(direction);
        if (initiallyPinned) {
            jdbc.update("UPDATE announcement_feeds SET is_pinned = 1, pinned_by = ?, pinned_at = ? WHERE id = ?",
                    adminB, FIXED_PINNED_AT, feedId);
        }
        Map<String, Object> before = pinState(feedId);

        Observed<MvcResult> res = WithdrawnAuthorProbe.withFailingLookup(userStatusLookupService,
                () -> pin(scope, scopeId(scope), feedId, adminA));

        assertThat(res.value().getResponse().getStatus()).as(body(res.value())).isEqualTo(500);
        assertNoAuthorInError(res.value(), registrant);
        assertThat(res.filterExistingArgs()).as("作者照会を試みた（照会の失敗が 500 の理由）").isNotEmpty();
        assertThat(pinState(feedId)).as("別 TX から見たピン状態・操作者・日時").isEqualTo(before);
        assertThat(pinned(before)).as("前提").isEqualTo(initiallyPinned);
    }

    // ═════════════════ (b) お知らせ化の照会失敗 ═════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = AnnouncementScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-3b お知らせ化で作者照会が失敗したら 500・旧 ID 非返却・別 TX から見て新規行は0件")
    void ac3b_作成の照会失敗で行は残らない(AnnouncementScopeType scope) throws Exception {
        Long writer = withdrawnUser(AuthorState.PENDING);
        Long blogId = committedBlog(scope, writer);

        Observed<MvcResult> res = WithdrawnAuthorProbe.withFailingLookup(userStatusLookupService,
                () -> create(scope, scopeId(scope), blogId, adminA));

        assertThat(res.value().getResponse().getStatus()).as(body(res.value())).isEqualTo(500);
        assertNoAuthorInError(res.value(), writer);
        assertThat(res.filterExistingArgs()).as("作者照会を試みた").isNotEmpty();
        assertThat(feedsOfSource(blogId)).as("別 TX から見たお知らせ化の行").isZero();
    }

    // ═════════════════ (c) 拒否される要求は照会しない ═════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = AnnouncementScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-3c 拒否される要求は照会障害を注入しても 500 にならず従来の応答: 不可視ピン 404 ANNOUNCE_001／ピン権限なし 403 ANNOUNCE_002／"
            + "ピン6件目 409（既存5件維持）／作成資格なし 404 ANNOUNCE_006／重複 409 ANNOUNCE_003")
    void ac3c_拒否は照会せず既存の応答(AnnouncementScopeType scope) throws Exception {
        Long registrant = withdrawnUser(AuthorState.PENDING);
        Long feedId = committedFeed(scope, registrant);
        Long sourceBlog = jdbc.queryForObject("SELECT source_id FROM announcement_feeds WHERE id = ?", Long.class, feedId);
        Long scopeId = scopeId(scope);
        Long otherScopeId = scope == AnnouncementScopeType.TEAM ? otherTeamId : otherOrgId;

        assertRejected("不可視（他スコープの URL）のピン", scope, 404,
                "ANNOUNCE_001", () -> pin(scope, otherScopeId, feedId, adminA));
        assertRejected("ピン権限なし（MEMBER）", scope, 403, "ANNOUNCE_002",
                () -> pin(scope, scopeId, feedId, member));

        List<Long> pinned = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Long other = committedFeed(scope, adminA);
            jdbc.update("UPDATE announcement_feeds SET is_pinned = 1, pinned_by = ?, pinned_at = ? WHERE id = ?",
                    adminA, FIXED_PINNED_AT, other);
            pinned.add(other);
        }
        assertRejected("ピン6件目", scope, 409, "ANNOUNCE_004", () -> pin(scope, scopeId, feedId, adminA));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM announcement_feeds WHERE scope_type = ? AND scope_id = ? "
                + "AND is_pinned = 1", Integer.class, scope.name(), scopeId)).as("既存5件を維持").isEqualTo(5);
        assertThat(pinned(pinState(feedId))).as("6件目はピンされない").isFalse();

        Long othersBlog = committedBlog(scope, adminB);
        assertRejected("作成資格なし（著者でも管理者でもない MEMBER）", scope, 404, "ANNOUNCE_006",
                () -> create(scope, scopeId, othersBlog, member));
        assertThat(feedsOfSource(othersBlog)).isZero();

        assertRejected("重複登録", scope, 409, "ANNOUNCE_003", () -> create(scope, scopeId, sourceBlog, adminA));
        assertThat(feedsOfSource(sourceBlog)).as("重複は作られない").isEqualTo(1);
    }

    // ═════════════════ (d) 退会済み元投稿者のコンテンツを管理者がお知らせ化 ═════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = AnnouncementScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-3d 退会済み（受付中）元投稿者のコンテンツを有効な管理者がお知らせ化すると、authorId は管理者 ID（DB も管理者）")
    void ac3d_作成者は管理者(AnnouncementScopeType scope) throws Exception {
        Long writer = withdrawnUser(AuthorState.PENDING);
        Long blogId = committedBlog(scope, writer);

        MvcResult res = create(scope, scopeId(scope), blogId, adminA);

        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(201);
        assertUserId(objectMapper.readTree(body(res)).path("data"), "authorId", adminA, false, "お知らせ化の応答");
        assertThat(jdbc.queryForObject("SELECT author_id FROM announcement_feeds WHERE source_type = 'BLOG_POST' "
                + "AND source_id = ?", Long.class, blogId)).isEqualTo(adminA);
    }

    // ═════════════════ (e) 退会済み登録者のお知らせを別管理者がピン留め ═════════════════

    @ParameterizedTest(name = "{0} 登録者={1}")
    @CsvSource({"TEAM, PENDING", "TEAM, PURGED", "TEAM, ZERO",
            "ORGANIZATION, PENDING", "ORGANIZATION, PURGED", "ORGANIZATION, ZERO"})
    @DisplayName("AC-3e 退会済み登録者のお知らせを別の管理者がピン留めすると authorId=null（キーあり）。DB の作者 ID は孤児のまま、操作者は管理者")
    void ac3e_退会済み登録者のピン応答はnull(AnnouncementScopeType scope, AuthorState state) throws Exception {
        Long registrant = withdrawnUser(state);
        Long feedId = committedFeed(scope, registrant);

        MvcResult res = pin(scope, scopeId(scope), feedId, adminB);

        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        JsonNode data = objectMapper.readTree(body(res)).path("data");
        assertThat(data.path("isPinned").asBoolean()).as("ピン留めされた").isTrue();
        assertUserId(data, "authorId", registrant, true, "ピン留めの応答・登録者=" + state);
        Map<String, Object> stored = pinState(feedId);
        assertThat(((Number) stored.get("author_id")).longValue()).as("DB の作者 ID は残す").isEqualTo(registrant);
        assertThat(((Number) stored.get("pinned_by")).longValue()).as("操作者").isEqualTo(adminB);
    }

    // ═════════════════ helpers ═════════════════

    @FunctionalInterface
    private interface Request {
        MvcResult perform() throws Exception;
    }

    /** 照会障害を注入して要求し、既存の拒否応答のまま・照会なしを確かめる。 */
    private void assertRejected(String label, AnnouncementScopeType scope, int status, String code,
                                Request request) throws Exception {
        Observed<MvcResult> res = WithdrawnAuthorProbe.withFailingLookup(userStatusLookupService, request::perform);
        String json = body(res.value());
        assertThat(res.value().getResponse().getStatus()).as("%s %s: %s", scope, label, json).isEqualTo(status);
        assertThat(objectMapper.readTree(json).path("error").path("code").asText()).as("%s %s", scope, label)
                .isEqualTo(code);
        assertThat(res.filterExistingArgs()).as("%s %s: 拒否される要求では作者を照会しない", scope, label).isEmpty();
    }

    private Long scopeId(AnnouncementScopeType scope) {
        return scope == AnnouncementScopeType.TEAM ? teamId : orgId;
    }

    private MvcResult pin(AnnouncementScopeType scope, Long scopeId, Long feedId, Long viewer) throws Exception {
        String path = base(scope, scopeId) + "/" + feedId + "/pin";
        return mockMvc.perform(patch(path).servletPath(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"pinned\":true}").with(user(viewer.toString()))).andReturn();
    }

    private MvcResult create(AnnouncementScopeType scope, Long scopeId, Long blogId, Long viewer) throws Exception {
        String path = base(scope, scopeId);
        return mockMvc.perform(post(path).servletPath(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"sourceType\":\"BLOG_POST\",\"sourceId\":" + blogId + "}")
                .with(user(viewer.toString()))).andReturn();
    }

    private static String base(AnnouncementScopeType scope, Long scopeId) {
        return "/api/v1/" + (scope == AnnouncementScopeType.TEAM ? "teams" : "organizations") + "/" + scopeId
                + "/announcements";
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /**
     * 500 の応答が旧作者 ID を返さないこと。応答全体の部分文字列では別の数値（エラーコードの番号等）と偶然一致するため、
     * 本文 {@code data} が無いこと・作者欄のキーが無いこと・利用者向けの文言に ID が単独の数値として現れないことを見る。
     */
    private void assertNoAuthorInError(MvcResult result, Long withdrawnId) throws Exception {
        JsonNode root = objectMapper.readTree(body(result));
        assertThat(root.path("error").path("code").isTextual()).as("エラー応答の形。応答=%s", root).isTrue();
        assertThat(root.has("data")).as("本文を返さない。応答=%s", root).isFalse();
        assertThat(root.findValues("authorId")).as("作者 ID を返さない。応答=%s", root).isEmpty();
        String standalone = "(?<![0-9])" + withdrawnId + "(?![0-9])";
        assertThat(root.path("error").path("message").asText()).as("文言に旧 ID を含めない")
                .doesNotContainPattern(standalone);
        assertThat(root.path("error").path("fieldErrors").toString()).as("項目エラーに旧 ID を含めない")
                .doesNotContainPattern(standalone);
    }

    private Map<String, Object> pinState(Long feedId) {
        return jdbc.queryForMap("SELECT is_pinned, pinned_by, pinned_at, author_id FROM announcement_feeds WHERE id = ?",
                feedId);
    }

    /** is_pinned（tinyint(1)）は JDBC で Boolean として読まれる。 */
    private static boolean pinned(Map<String, Object> state) {
        Object value = state.get("is_pinned");
        return value instanceof Boolean b ? b : ((Number) value).intValue() != 0;
    }

    private int feedsOfSource(Long blogId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM announcement_feeds WHERE source_type = 'BLOG_POST' "
                + "AND source_id = ?", Integer.class, blogId);
    }

    /** 指定状態の利用者（コミット済み）。ZERO は 0。 */
    private Long withdrawnUser(AuthorState state) {
        if (state == AuthorState.ZERO) {
            return 0L;
        }
        Long id = transactionTemplate.execute(s -> WithdrawnAuthorFixtures.saveUser(em,
                "wd1643-wr-" + state.name().toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 8)));
        if (state != AuthorState.PURGED) {
            track(id);
        }
        switch (state) {
            case PENDING -> jdbc.update("UPDATE users SET deleted_at = NOW() WHERE id = ?", id);
            case FROZEN -> jdbc.update("UPDATE users SET status = 'FROZEN' WHERE id = ?", id);
            case PURGED -> jdbc.update("DELETE FROM users WHERE id = ?", id);
            default -> {
            }
        }
        return id;
    }

    /** 公開済みブログ（PUBLIC）とそれを元にした PUBLIC の告知をコミットし、告知 ID を返す。 */
    private Long committedFeed(AnnouncementScopeType scope, Long registrant) {
        Long writer = adminB;
        return transactionTemplate.execute(s -> WithdrawnAuthorFixtures.feed(em, scope, scopeId(scope), registrant,
                AnnouncementVisibility.PUBLIC, writer).getId());
    }

    private Long committedBlog(AnnouncementScopeType scope, Long writer) {
        return transactionTemplate.execute(s -> (scope == AnnouncementScopeType.TEAM
                ? WithdrawnAuthorFixtures.blog(em, teamId, null, writer, Visibility.PUBLIC)
                : WithdrawnAuthorFixtures.blog(em, null, orgId, writer, Visibility.PUBLIC)).getId());
    }

    private Long admin(String role) {
        Long id = track(WithdrawnAuthorFixtures.saveUser(em, "wd1643-w" + role + "-" + key));
        MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, id, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id, "ADMIN", null, orgId);
        return id;
    }

    private Long track(Long userId) {
        users.add(userId);
        return userId;
    }
}
