package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.UserStatusLookupService;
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
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.mannschaft.app.social.announcement.WithdrawnAuthorFixtures.assertUserId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261218-1643 AC-4 試練（red 先行）: 告知範囲テンプレートの {@code createdBy}（チーム・組織 × 一覧・作成・更新の6経路）。
 *
 * <ul>
 *   <li>作成者が退会者（受付中・パージ済み・ID 0）なら {@code createdBy} を明示 null。有効・凍結は保持。</li>
 *   <li>作成・更新で作者照会が失敗したら 500 で、別 TX から見て対象行と既存のデフォルト指定は不変。</li>
 *   <li>既存作成者が退会済みのテンプレートを更新しても、作成者を更新者に置き換えない（DB の created_by は元の ID のまま）。</li>
 *   <li>他スコープの更新 ANNOUNCE_008・21件目 ANNOUNCE_010 は照会障害を注入しても従来どおり（照会しない）。</li>
 * </ul>
 *
 * <p>書き込みのコミット境界を観測するため外側 TX を張らない（TEST_CONVENTION §9.7）。前提は {@link TransactionTemplate} で
 * コミットし、結果は別 TX（{@link JdbcTemplate}）から読む。後始末は自分が作った行だけ。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1643 AC-4 告知範囲テンプレートの退会者 createdBy とコミット境界")
class AnnouncementRangeTemplateWithdrawnCreatorIT extends AbstractMySqlIntegrationTest {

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
    private Long admin;
    private final List<Long> users = new ArrayList<>();

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        transactionTemplate.executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "テンプレ試練チーム", "wd1643-tt-" + key);
            otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "テンプレ試練の他チーム", "wd1643-tt2-" + key);
            orgId = TeamOrgFixtureHelper.insertOrganization(em, "テンプレ試練組織", "wd1643-to-" + key);
            otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "テンプレ試練の他組織", "wd1643-to2-" + key);
            admin = WithdrawnAuthorFixtures.saveUser(em, "wd1643-tadmin-" + key);
            users.add(admin);
            for (Long t : List.of(teamId, otherTeamId)) {
                MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, t, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, admin, "ADMIN", t, null);
            }
            for (Long o : List.of(orgId, otherOrgId)) {
                MembershipTestHelper.insertMembership(em, admin, ScopeType.ORGANIZATION, o, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, admin, "ADMIN", null, o);
            }
        });
    }

    @AfterEach
    void cleanUp() {
        for (Long t : List.of(teamId, otherTeamId)) {
            jdbc.update("DELETE FROM announcement_range_templates WHERE scope_type = 'TEAM' AND scope_id = ?", t);
        }
        for (Long o : List.of(orgId, otherOrgId)) {
            jdbc.update("DELETE FROM announcement_range_templates WHERE scope_type = 'ORGANIZATION' AND scope_id = ?", o);
        }
        for (Long u : users) {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", u);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", u);
        }
        for (Long u : users) {
            jdbc.update("DELETE FROM users WHERE id = ?", u);
        }
        for (Long t : List.of(teamId, otherTeamId)) {
            jdbc.update("DELETE FROM teams WHERE id = ?", t);
        }
        for (Long o : List.of(orgId, otherOrgId)) {
            jdbc.update("DELETE FROM organizations WHERE id = ?", o);
        }
    }

    // ═════════════════ 一覧 ═════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = AnnouncementScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-4 一覧: 作成者が受付中・パージ済み・ID 0 なら createdBy=null（キーあり）、有効・凍結は保持")
    void ac4_一覧の退会者createdByはnull(AnnouncementScopeType scope) throws Exception {
        Map<AuthorState, Long> creators = new EnumMap<>(AuthorState.class);
        Map<Long, AuthorState> stateOfTemplate = new LinkedHashMap<>();
        for (AuthorState state : AuthorState.values()) {
            Long creator = creator(state);
            creators.put(state, creator);
            stateOfTemplate.put(template(scope, scopeId(scope), creator, "一覧-" + state, false), state);
        }

        MvcResult res = list(scope);
        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        JsonNode data = objectMapper.readTree(body(res)).path("data");
        assertThat(data).hasSize(stateOfTemplate.size());
        for (JsonNode item : data) {
            AuthorState state = stateOfTemplate.get(item.path("id").asLong());
            assertUserId(item, "createdBy", creators.get(state), state.isWithdrawn(), scope + " 一覧・作成者=" + state);
        }
    }

    // ═════════════════ 作成 ═════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = AnnouncementScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-4 作成: 有効な管理者が作ったテンプレートの createdBy は管理者 ID（対照）")
    void ac4_作成のcreatedByは作成者(AnnouncementScopeType scope) throws Exception {
        MvcResult res = create(scope, scopeId(scope), "作成の対照", false);
        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(201);
        assertUserId(objectMapper.readTree(body(res)).path("data"), "createdBy", admin, false, scope + " 作成");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = AnnouncementScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-4 作成で作者照会が失敗したら 500 で、別 TX から見て新規行なし・既存のデフォルト指定は不変")
    void ac4_作成の照会失敗で書き込みは確定しない(AnnouncementScopeType scope) throws Exception {
        Long withdrawn = creator(AuthorState.PENDING);
        Long existingDefault = template(scope, scopeId(scope), withdrawn, "既存のデフォルト", true);
        int before = count(scope, scopeId(scope));

        Observed<MvcResult> res = WithdrawnAuthorProbe.withFailingLookup(userStatusLookupService,
                () -> create(scope, scopeId(scope), "照会失敗で作られない", true));

        assertThat(res.value().getResponse().getStatus()).as(body(res.value())).isEqualTo(500);
        assertThat(body(res.value())).doesNotContain("\"createdBy\"");
        assertThat(res.filterExistingArgs()).as("作者照会を試みた").isNotEmpty();
        assertThat(count(scope, scopeId(scope))).as("新規行なし").isEqualTo(before);
        assertThat(isDefault(existingDefault)).as("既存のデフォルト指定は解除されない").isTrue();
    }

    // ═════════════════ 更新 ═════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = AnnouncementScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-4 更新: 既存作成者が退会済み（受付中）なら応答の createdBy=null、DB の created_by は更新者に置き換えない")
    void ac4_更新で作成者を置き換えない(AnnouncementScopeType scope) throws Exception {
        Long withdrawn = creator(AuthorState.PENDING);
        Long templateId = template(scope, scopeId(scope), withdrawn, "更新前", false);

        MvcResult res = update(scope, scopeId(scope), templateId, "更新後", false);

        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        JsonNode data = objectMapper.readTree(body(res)).path("data");
        assertThat(data.path("name").asText()).isEqualTo("更新後");
        assertUserId(data, "createdBy", withdrawn, true, scope + " 更新・退会済み作成者");
        assertThat(jdbc.queryForObject("SELECT created_by FROM announcement_range_templates WHERE id = ?", Long.class,
                templateId)).as("作成者を更新者（%d）に置き換えない", admin).isEqualTo(withdrawn);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = AnnouncementScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-4 更新で作者照会が失敗したら 500 で、別 TX から見て対象行（名前・デフォルト）と既存のデフォルト指定は不変")
    void ac4_更新の照会失敗で書き込みは確定しない(AnnouncementScopeType scope) throws Exception {
        Long withdrawn = creator(AuthorState.PENDING);
        Long existingDefault = template(scope, scopeId(scope), withdrawn, "既存のデフォルト", true);
        Long target = template(scope, scopeId(scope), withdrawn, "更新対象", false);

        Observed<MvcResult> res = WithdrawnAuthorProbe.withFailingLookup(userStatusLookupService,
                () -> update(scope, scopeId(scope), target, "照会失敗で変わらない", true));

        assertThat(res.value().getResponse().getStatus()).as(body(res.value())).isEqualTo(500);
        // 応答全体の部分文字列はエラーコードの番号等と偶然一致するため、作成者欄と利用者向けの文言だけを見る
        JsonNode root = objectMapper.readTree(body(res.value()));
        assertThat(root.has("data")).as("本文を返さない。応答=%s", root).isFalse();
        assertThat(root.findValues("createdBy")).as("作成者 ID を返さない。応答=%s", root).isEmpty();
        String standalone = "(?<![0-9])" + withdrawn + "(?![0-9])";
        assertThat(root.path("error").path("code").isTextual()).as("エラー応答の形。応答=%s", root).isTrue();
        assertThat(root.path("error").path("message").asText()).doesNotContainPattern(standalone);
        assertThat(root.path("error").path("fieldErrors").toString()).doesNotContainPattern(standalone);
        assertThat(res.filterExistingArgs()).as("作者照会を試みた").isNotEmpty();
        assertThat(jdbc.queryForObject("SELECT name FROM announcement_range_templates WHERE id = ?", String.class,
                target)).isEqualTo("更新対象");
        assertThat(isDefault(target)).as("対象行のデフォルト指定").isFalse();
        assertThat(isDefault(existingDefault)).as("既存のデフォルト指定").isTrue();
    }

    // ═════════════════ 拒否は照会しない ═════════════════

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = AnnouncementScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-4 他スコープのテンプレート更新は照会障害を注入しても ANNOUNCE_008 のまま（照会せず行も不変）")
    void ac4_他スコープ更新はANNOUNCE_008(AnnouncementScopeType scope) throws Exception {
        Long withdrawn = creator(AuthorState.PENDING);
        Long otherScope = scope == AnnouncementScopeType.TEAM ? otherTeamId : otherOrgId;
        Long foreign = template(scope, otherScope, withdrawn, "他スコープのテンプレ", false);

        Observed<MvcResult> res = WithdrawnAuthorProbe.withFailingLookup(userStatusLookupService,
                () -> update(scope, scopeId(scope), foreign, "書き換えられない", false));

        assertThat(errorCode(res.value())).as(body(res.value())).isEqualTo("ANNOUNCE_008");
        assertThat(res.value().getResponse().getStatus()).isNotEqualTo(500);
        assertThat(res.filterExistingArgs()).as("照会しない").isEmpty();
        assertThat(jdbc.queryForObject("SELECT name FROM announcement_range_templates WHERE id = ?", String.class,
                foreign)).isEqualTo("他スコープのテンプレ");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = AnnouncementScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-4 21件目の作成は照会障害を注入しても ANNOUNCE_010 のまま（照会せず20件を維持）")
    void ac4_21件目はANNOUNCE_010(AnnouncementScopeType scope) throws Exception {
        Long withdrawn = creator(AuthorState.PENDING);
        for (int i = 0; i < 20; i++) {
            template(scope, scopeId(scope), withdrawn, "上限-" + i, false);
        }

        Observed<MvcResult> res = WithdrawnAuthorProbe.withFailingLookup(userStatusLookupService,
                () -> create(scope, scopeId(scope), "21件目", false));

        assertThat(errorCode(res.value())).as(body(res.value())).isEqualTo("ANNOUNCE_010");
        assertThat(res.value().getResponse().getStatus()).isEqualTo(409);
        assertThat(res.filterExistingArgs()).as("照会しない").isEmpty();
        assertThat(count(scope, scopeId(scope))).isEqualTo(20);
    }

    // ═════════════════ helpers ═════════════════

    private Long scopeId(AnnouncementScopeType scope) {
        return scope == AnnouncementScopeType.TEAM ? teamId : orgId;
    }

    private static String base(AnnouncementScopeType scope, Long scopeId) {
        return "/api/v1/" + (scope == AnnouncementScopeType.TEAM ? "teams" : "organizations") + "/" + scopeId
                + "/announcement-templates";
    }

    private MvcResult list(AnnouncementScopeType scope) throws Exception {
        String path = base(scope, scopeId(scope));
        return mockMvc.perform(get(path).servletPath(path).with(user(admin.toString()))).andReturn();
    }

    private MvcResult create(AnnouncementScopeType scope, Long scopeId, String name, boolean isDefault)
            throws Exception {
        String path = base(scope, scopeId);
        return mockMvc.perform(post(path).servletPath(path).contentType(MediaType.APPLICATION_JSON)
                .content(requestJson(name, isDefault)).with(user(admin.toString()))).andReturn();
    }

    private MvcResult update(AnnouncementScopeType scope, Long scopeId, Long id, String name, boolean isDefault)
            throws Exception {
        String path = base(scope, scopeId) + "/" + id;
        return mockMvc.perform(put(path).servletPath(path).contentType(MediaType.APPLICATION_JSON)
                .content(requestJson(name, isDefault)).with(user(admin.toString()))).andReturn();
    }

    private static String requestJson(String name, boolean isDefault) {
        return "{\"name\":\"" + name + "\",\"targetRole\":\"MEMBERS_AND_ABOVE\",\"isDefault\":" + isDefault + "}";
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String errorCode(MvcResult result) throws Exception {
        return objectMapper.readTree(body(result)).path("error").path("code").asText();
    }

    private int count(AnnouncementScopeType scope, Long scopeId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM announcement_range_templates WHERE scope_type = ? "
                + "AND scope_id = ?", Integer.class, scope.name(), scopeId);
    }

    private boolean isDefault(Long templateId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT is_default FROM announcement_range_templates WHERE id = ?", Boolean.class, templateId));
    }

    /** テンプレートをコミットして ID を返す。 */
    private Long template(AnnouncementScopeType scope, Long scopeId, Long creator, String name, boolean isDefault) {
        return transactionTemplate.execute(s -> {
            AnnouncementRangeTemplateEntity entity = AnnouncementRangeTemplateEntity.builder().scopeType(scope)
                    .scopeId(scopeId).name(name).targetRole("MEMBERS_AND_ABOVE").isDefault(isDefault)
                    .createdBy(creator).build();
            em.persist(entity);
            em.flush();
            return entity.getId();
        });
    }

    /** 指定状態の利用者（コミット済み）。ZERO は 0、PURGED は行を消した孤児 ID。 */
    private Long creator(AuthorState state) {
        if (state == AuthorState.ZERO) {
            return 0L;
        }
        Long id = transactionTemplate.execute(s -> WithdrawnAuthorFixtures.saveUser(em,
                "wd1643-tc-" + state.name().toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 8)));
        switch (state) {
            case PENDING -> jdbc.update("UPDATE users SET deleted_at = NOW() WHERE id = ?", id);
            case FROZEN -> jdbc.update("UPDATE users SET status = 'FROZEN' WHERE id = ?", id);
            case PURGED -> jdbc.update("DELETE FROM users WHERE id = ?", id);
            default -> {
            }
        }
        if (state != AuthorState.PURGED) {
            users.add(id);
        }
        return id;
    }
}
