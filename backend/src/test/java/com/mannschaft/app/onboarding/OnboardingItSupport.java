package com.mannschaft.app.onboarding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261224-1538 オンボーディング根治の試練で共有する土台。
 *
 * <p>自動開始とプロフィール完了は AFTER_COMMIT + 非同期で動くため、テスト側に {@code @Transactional} を付けない
 * （付けるとコミットが起きず発火しない）。フィクスチャは実コミットし、{@link #cleanUp()} で作った行だけを消す。
 * DB・認可・自前の Bean はモックせず、要求は実フィルタ（基底の MockMvc）を通す。
 * 差し替えるのは外部ストレージ（{@link R2StorageService}）だけ。署名つき URL は保存先の認証情報が無いと作れず、
 * 実物のままだと認証情報の有無で結果が変わる。</p>
 */
abstract class OnboardingItSupport extends AbstractMySqlIntegrationTest {

    @Autowired protected MockMvc mvc;
    @Autowired protected ObjectMapper json;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected TransactionTemplate tx;
    @Autowired @Qualifier("event-pool") protected Executor eventPool;
    @PersistenceContext protected EntityManager em;
    @MockitoBean private R2StorageService r2StorageService;

    private final List<Long> userIds = new ArrayList<>();
    private final List<Long> teamIds = new ArrayList<>();
    private final List<Long> orgIds = new ArrayList<>();

    @BeforeEach
    void stubStorage() {
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willAnswer(call -> "https://storage.example/" + call.getArgument(0) + "?X-Amz-Signature=stub");
    }

    /** 応答の要約。{@code data} は成功応答の data、{@code code} は拒否応答の error.code。 */
    protected record Res(int status, String code, JsonNode data, JsonNode body) {
    }

    @AfterEach
    void cleanUp() {
        awaitEventPoolIdle();
        for (Long userId : userIds) {
            jdbc.update("DELETE c FROM onboarding_step_completions c JOIN onboarding_progresses p ON p.id = c.progress_id "
                    + "WHERE p.user_id = ?", userId);
            jdbc.update("DELETE FROM onboarding_progresses WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", userId);
        }
        for (Long teamId : teamIds) {
            deleteTemplates("TEAM", teamId);
            jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
        }
        for (Long orgId : orgIds) {
            deleteTemplates("ORGANIZATION", orgId);
            jdbc.update("DELETE FROM organizations WHERE id = ?", orgId);
        }
        for (Long userId : userIds) {
            jdbc.update("DELETE FROM users WHERE id = ?", userId);
        }
    }

    private void deleteTemplates(String scopeType, Long scopeId) {
        jdbc.update("DELETE s FROM onboarding_template_steps s JOIN onboarding_templates t ON t.id = s.template_id "
                + "WHERE t.scope_type = ? AND t.scope_id = ?", scopeType, scopeId);
        jdbc.update("DELETE FROM onboarding_templates WHERE scope_type = ? AND scope_id = ?", scopeType, scopeId);
    }

    // ── フィクスチャ ──────────────────────────────────────────────

    protected Long newUser(String lastName, String firstName, String displayName, boolean withAvatar) {
        Long id = tx.execute(t -> {
            UserEntity entity = UserEntity.builder().email("onb1538-" + UUID.randomUUID() + "@example.com")
                    .passwordHash("{noop}unused").lastName(lastName).firstName(firstName)
                    .displayName(displayName).status(UserEntity.UserStatus.ACTIVE).isSearchable(false)
                    .locale("ja").timezone("Asia/Tokyo").build();
            em.persist(entity);
            em.flush();
            return entity.getId();
        });
        userIds.add(id);
        if (withAvatar) {
            jdbc.update("UPDATE users SET avatar_url = ? WHERE id = ?", avatarKey(id), id);
        }
        return id;
    }

    protected static String avatarKey(Long userId) {
        return "user/" + userId + "/icon/" + UUID.randomUUID() + ".png";
    }

    protected Long newTeam(String name) {
        Long id = tx.execute(t -> TeamOrgFixtureHelper.insertTeam(em, name, "onb-" + shortId()));
        teamIds.add(id);
        return id;
    }

    protected Long newOrg(String name) {
        Long id = tx.execute(t -> TeamOrgFixtureHelper.insertOrganization(em, name, "onb-" + shortId()));
        orgIds.add(id);
        return id;
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    protected Long newScope(ScopeType type, String name) {
        return type == ScopeType.TEAM ? newTeam(name) : newOrg(name);
    }

    /** スコープの ADMIN（在籍 MEMBER + 権限ロール ADMIN）を作る。 */
    protected Long newAdmin(ScopeType type, Long scopeId) {
        Long id = newUser("管理", "者", "管理者", false);
        insertMembership(id, type, scopeId, RoleKind.MEMBER);
        tx.executeWithoutResult(t -> MembershipTestHelper.insertUserRole(em, id, "ADMIN",
                type == ScopeType.TEAM ? scopeId : null, type == ScopeType.ORGANIZATION ? scopeId : null));
        return id;
    }

    protected Long newSystemAdmin() {
        Long id = newUser("運営", "者", "運営者", false);
        tx.executeWithoutResult(t -> MembershipTestHelper.insertUserRole(em, id, "SYSTEM_ADMIN", null, null));
        return id;
    }

    /** 入会イベントを出さずに在籍行だけを作る。 */
    protected void insertMembership(Long userId, ScopeType type, Long scopeId, RoleKind kind) {
        tx.executeWithoutResult(t -> MembershipTestHelper.insertMembership(em, userId, type, scopeId, kind));
    }

    /** 進捗の行を直接作る（一覧・性能の検査用）。 */
    protected Long insertProgress(Long templateId, Long userId, ScopeType type, Long scopeId, String status,
                                  int totalSteps, String startedAt) {
        jdbc.update("INSERT INTO onboarding_progresses (template_id, user_id, scope_type, scope_id, status, total_steps, "
                        + "completed_steps, started_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 0, ?, NOW(), NOW())",
                templateId, userId, type.name(), scopeId, status, totalSteps, startedAt);
        return progressId(templateId, userId);
    }

    protected Long progressId(Long templateId, Long userId) {
        return jdbc.queryForObject("SELECT id FROM onboarding_progresses WHERE template_id = ? AND user_id = ?",
                Long.class, templateId, userId);
    }

    protected int progressCount(Long userId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM onboarding_progresses WHERE user_id = ?", Integer.class, userId);
        return n == null ? 0 : n;
    }

    // ── 要求 ────────────────────────────────────────────────────

    protected Res call(Long userId, HttpMethod method, String path, JsonNode body) throws Exception {
        MockHttpServletRequestBuilder builder = request(method, path);
        if (userId != null) {
            builder = builder.with(user(String.valueOf(userId)));
        }
        return send(builder, body);
    }

    protected Res callAsSystemAdmin(Long userId, HttpMethod method, String path, JsonNode body) throws Exception {
        return send(request(method, path).with(user(String.valueOf(userId)).roles("SYSTEM_ADMIN")), body);
    }

    private Res send(MockHttpServletRequestBuilder builder, JsonNode body) throws Exception {
        if (body != null) {
            builder = builder.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        }
        MvcResult result = mvc.perform(builder).andReturn();
        String raw = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode root = raw.isBlank() ? json.createObjectNode() : json.readTree(raw);
        JsonNode code = root.path("error").path("code");
        return new Res(result.getResponse().getStatus(), code.isMissingNode() ? null : code.asText(), root.path("data"), root);
    }

    protected Res get(Long userId, String path) throws Exception {
        return call(userId, HttpMethod.GET, path, null);
    }

    protected Res post(Long userId, String path) throws Exception {
        return call(userId, HttpMethod.POST, path, null);
    }

    protected static String scopePath(ScopeType type, Long scopeId) {
        return "/api/v1/" + (type == ScopeType.TEAM ? "teams/" : "organizations/") + scopeId + "/onboarding";
    }

    protected ObjectNode template(String name, boolean ordered, ObjectNode... steps) {
        ObjectNode body = json.createObjectNode();
        body.put("name", name);
        body.put("isOrderEnforced", ordered);
        ArrayNode array = body.putArray("steps");
        for (int i = 0; i < steps.length; i++) {
            array.add(steps[i].put("sortOrder", i));
        }
        return body;
    }

    protected ObjectNode step(String title, String stepType) {
        return json.createObjectNode().put("title", title).put("stepType", stepType);
    }

    protected Long createTemplate(Long adminId, ScopeType type, Long scopeId, JsonNode body) throws Exception {
        Res res = call(adminId, HttpMethod.POST, scopePath(type, scopeId) + "/templates", body);
        assertThat(res.status()).as("作成: %s", res.body()).isEqualTo(201);
        return res.data().path("id").asLong();
    }

    protected Long createActiveTemplate(Long adminId, ScopeType type, Long scopeId, JsonNode body) throws Exception {
        Long id = createTemplate(adminId, type, scopeId, body);
        Res res = post(adminId, "/api/v1/onboarding/templates/" + id + "/activate");
        assertThat(res.status()).as("有効化: %s", res.body()).isEqualTo(200);
        return id;
    }

    protected Res completeStep(Long userId, Long progressId, long stepId) throws Exception {
        return post(userId, "/api/v1/onboarding/progresses/me/" + progressId + "/steps/" + stepId + "/complete");
    }

    // ── 非同期 ──────────────────────────────────────────────────

    /** コミットの時点で event-pool へ投入済みなので、空になれば「何も起きない」ことも確かめられる。 */
    protected void awaitEventPoolIdle() {
        ThreadPoolTaskExecutor pool = (ThreadPoolTaskExecutor) eventPool;
        Awaitility.await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(20)).until(() ->
                pool.getActiveCount() == 0 && pool.getThreadPoolExecutor().getQueue().isEmpty());
    }
}
