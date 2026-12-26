package com.mannschaft.app.incident;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261225-2346: インシデント（F07.6）の入力検証・担当者・カテゴリの API 契約（試練）。
 *
 * <p>実 MySQL + MockMvc。DB・認可・自分の Bean はモックしない。認可そのものの契約は
 * {@link IncidentScopeContractIT}、同時割当は {@link IncidentAssignConcurrencyIT} が担保する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("incident 入力検証・担当者・カテゴリの API 契約（CMP-261225-2346）")
class IncidentInputContractIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_ID = 999_999L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long otherTeamId;
    private Long orgId;
    private Long adminId;
    private Long memberId;
    private Long outsiderId;
    private Long systemAdminId;

    @BeforeEach
    void setUp() {
        teamId = insertScope("teams", "INC入力チーム");
        otherTeamId = insertScope("teams", "INC入力別チーム");
        orgId = insertScope("organizations", "INC入力組織");
        adminId = insertUser("admin", "管理");
        memberId = insertUser("member", "一般");
        outsiderId = insertUser("outsider", "部外");
        systemAdminId = insertUser("sysadmin", "運営");
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        for (Scope scope : scopes()) {
            join(adminId, scope, RoleKind.MEMBER);
            grant(adminId, "ADMIN", scope);
            join(memberId, scope, RoleKind.MEMBER);
        }
        em.flush();
        em.clear();
    }

    @Nested
    @DisplayName("scopeType の検証")
    class ScopeTypeValidation {

        @ParameterizedTest(name = "scopeType=[{0}]")
        @NullSource
        @ValueSource(strings = {"team", "PERSONAL", "", " TEAM"})
        @DisplayName("TEAM / ORGANIZATION 以外は、どの利用者でも認可より前に 400 COMMON_001（行は増えない）")
        void 不正なスコープ種別は誰でも400(String scopeType) throws Exception {
            for (Long userId : List.of(adminId, memberId, outsiderId, systemAdminId)) {
                for (String path : List.of("/api/v1/incidents", "/api/v1/incidents/categories",
                        "/api/v1/maintenance-schedules")) {
                    long before = countAll();
                    if (scopeType != null) {
                        assertInvalidField(call(userId, get(path)
                                .param("scopeType", scopeType).param("scopeId", teamId.toString())), "scopeType");
                    }
                    assertInvalidField(call(userId, json(post(path), createBody(scopeType, teamId))), "scopeType");
                    assertThat(countAll()).isEqualTo(before);
                }
            }
        }

        @Test
        @DisplayName("TEAM・ORGANIZATION の一覧は従来どおり 200、作成は 201")
        void 正しいスコープ種別は通る() throws Exception {
            for (Scope scope : scopes()) {
                for (String path : List.of("/api/v1/incidents", "/api/v1/incidents/categories",
                        "/api/v1/maintenance-schedules")) {
                    assertStatus(call(adminId, list(path, scope)), 200);
                    assertStatus(call(adminId, json(post(path), createBody(scope.type().name(), scope.id()))), 201);
                }
            }
        }
    }

    @Nested
    @DisplayName("一覧の status の検証")
    class StatusFilter {

        @ParameterizedTest(name = "status=[{0}]")
        @ValueSource(strings = {"OPEN", "reported", "REPORTED "})
        @DisplayName("IncidentStatus に無い値は 400 COMMON_001")
        void 未定義の状態は400(String value) throws Exception {
            insertIncident(teamScope());
            assertInvalidField(call(adminId, list("/api/v1/incidents", teamScope()).param("status", value)), "status");
        }

        @Test
        @DisplayName("REPORTED は報告済みだけに当たり、省略・空白は全件")
        void 定義済みの状態は絞り込める() throws Exception {
            Long incidentId = insertIncident(teamScope());

            Response hit = call(adminId, list("/api/v1/incidents", teamScope()).param("status", "REPORTED"));
            assertThat(assertStatus(hit, 200).at("/data/0/id").asLong()).isEqualTo(incidentId);
            Response miss = call(adminId, list("/api/v1/incidents", teamScope()).param("status", "CLOSED"));
            assertThat(assertStatus(miss, 200).at("/data").size()).isZero();
            for (String blank : List.of("", " ")) {
                Response all = call(adminId, list("/api/v1/incidents", teamScope()).param("status", blank));
                assertThat(assertStatus(all, 200).at("/data").size()).isEqualTo(1);
            }
            assertThat(assertStatus(call(adminId, list("/api/v1/incidents", teamScope())), 200)
                    .at("/data").size()).isEqualTo(1);
        }

        @Test
        @DisplayName("部外者と SYSTEM_ADMIN は status が不正でも従来どおり 403 COMMON_002")
        void 部外者は状態が不正でも403() throws Exception {
            for (Long userId : List.of(outsiderId, systemAdminId)) {
                assertError(call(userId, list("/api/v1/incidents", teamScope()).param("status", "OPEN")),
                        403, "COMMON_002");
            }
        }
    }

    @Nested
    @DisplayName("担当者の割当")
    class Assign {

        @Test
        @DisplayName("在籍する正式メンバーを割り当てると 200 で、assignees に表示名が入る（TEAM・ORGANIZATION）")
        void 正常な割当は担当者名を返す() throws Exception {
            for (Scope scope : scopes()) {
                Long incidentId = insertIncident(scope);

                JsonNode data = assertStatus(assign(adminId, incidentId, memberId, "USER"), 200).at("/data");

                assertThat(data.at("/id").asLong()).isEqualTo(incidentId);
                assertAssignees(data, List.of(memberId), List.of("一般 太郎"));
                assertThat(countAssignments(incidentId)).isEqualTo(1);
            }
        }

        @Test
        @DisplayName("担当者になれない利用者（不在・部外者・他チーム・脱退・SUPPORTER・無所属 SYSTEM_ADMIN・退会・停止）は一律 404 INCIDENT_008 で行は増えない")
        void 担当者になれない利用者は404() throws Exception {
            for (Scope scope : scopes()) {
                Long incidentId = insertIncident(scope);
                Map<String, Long> ineligible = insertIneligibleUsers(scope);
                em.flush();
                for (Map.Entry<String, Long> entry : ineligible.entrySet()) {
                    Response response = assign(adminId, incidentId, entry.getValue(), "USER");
                    assertThat(response.status()).as("%s/%s: %s", scope.type(), entry.getKey(), response).isEqualTo(404);
                    assertError(response, 404, "INCIDENT_008");
                }
                assertThat(countAssignments(incidentId)).isZero();
            }
        }

        @Test
        @DisplayName("同じ利用者の二重割当は 409 INCIDENT_011 で行は増えない。別の利用者は追加できる")
        void 二重割当は409() throws Exception {
            Long incidentId = insertIncident(teamScope());
            assertStatus(assign(adminId, incidentId, memberId, "USER"), 200);

            assertError(assign(adminId, incidentId, memberId, "USER"), 409, "INCIDENT_011");
            assertThat(countAssignments(incidentId)).isEqualTo(1);

            JsonNode data = assertStatus(assign(adminId, incidentId, adminId, "USER"), 200).at("/data");
            assertAssignees(data, List.of(memberId, adminId), List.of("一般 太郎", "管理 太郎"));
        }

        @ParameterizedTest(name = "assigneeType=[{0}]")
        @NullSource
        @ValueSource(strings = {"EXTERNAL", "user", "", "TEAM"})
        @DisplayName("assigneeType が USER 以外は 400 COMMON_001 で行は増えない")
        void 種別がUSER以外は400(String assigneeType) throws Exception {
            Long incidentId = insertIncident(teamScope());

            assertInvalidField(assign(adminId, incidentId, memberId, assigneeType), "assigneeType");

            assertThat(countAssignments(incidentId)).isZero();
        }

        @Test
        @DisplayName("assigneeId が null なら 400 COMMON_001 で行は増えない")
        void 担当者IDがnullなら400() throws Exception {
            Long incidentId = insertIncident(teamScope());

            assertInvalidField(assign(adminId, incidentId, null, "USER"), "assigneeId");

            assertThat(countAssignments(incidentId)).isZero();
        }

        @Test
        @DisplayName("認可が入力の検証より先: 入力が不正でも一般メンバーは 403、部外者・無所属 SYSTEM_ADMIN は 404 INCIDENT_002")
        void 認可は入力検証より先() throws Exception {
            Long incidentId = insertIncident(teamScope());

            assertError(assign(memberId, incidentId, null, "EXTERNAL"), 403, "COMMON_002");
            for (Long userId : List.of(outsiderId, systemAdminId)) {
                assertError(assign(userId, incidentId, null, "EXTERNAL"), 404, "INCIDENT_002");
            }
            assertThat(countAssignments(incidentId)).isZero();
        }
    }

    @Nested
    @DisplayName("担当者候補")
    class AssigneeCandidates {

        @Test
        @DisplayName("ADMIN・DEPUTY_ADMIN は、担当者になれる全員（既に担当の人を除く）を利用者 ID 順に受け取る（TEAM・ORGANIZATION）")
        void 候補は担当者になれる全員() throws Exception {
            for (Scope scope : scopes()) {
                Long deputyId = insertUser("deputy" + scope.type(), "副管");
                join(deputyId, scope, RoleKind.MEMBER);
                grant(deputyId, "DEPUTY_ADMIN", scope);
                insertIneligibleUsers(scope);
                Long incidentId = insertIncident(scope);
                em.flush();

                for (Long userId : List.of(adminId, deputyId)) {
                    JsonNode data = assertStatus(candidates(userId, incidentId), 200).at("/data");
                    assertPeople(data, List.of(adminId, memberId, deputyId),
                            List.of("管理 太郎", "一般 太郎", "副管 太郎"));
                    assertThat(data.get(0).size()).as("返す項目は userId と displayName だけ").isEqualTo(2);
                }

                insertAssignment(incidentId, memberId, "USER");
                assertPeople(assertStatus(candidates(adminId, incidentId), 200).at("/data"),
                        List.of(adminId, deputyId), List.of("管理 太郎", "副管 太郎"));
            }
        }

        @Test
        @DisplayName("候補に出る全員が実際に割り当てられ、割り当て終えると候補は空配列になる")
        void 候補は全員割り当てられ最後は空() throws Exception {
            Long incidentId = insertIncident(teamScope());
            for (JsonNode candidate : assertStatus(candidates(adminId, incidentId), 200).at("/data")) {
                assertStatus(assign(adminId, incidentId, candidate.at("/userId").asLong(), "USER"), 200);
            }

            JsonNode data = assertStatus(candidates(adminId, incidentId), 200).at("/data");

            assertThat(data.isArray()).isTrue();
            assertThat(data.size()).isZero();
        }

        @Test
        @DisplayName("非公開チームでも、候補と割当は正式メンバーだけ")
        void 非公開チームの候補() throws Exception {
            em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                    .setParameter("id", teamId).executeUpdate();
            Map<String, Long> ineligible = insertIneligibleUsers(teamScope());
            Long incidentId = insertIncident(teamScope());
            em.flush();

            assertPeople(assertStatus(candidates(adminId, incidentId), 200).at("/data"),
                    List.of(adminId, memberId), List.of("管理 太郎", "一般 太郎"));
            assertError(assign(adminId, incidentId, ineligible.get("SUPPORTER"), "USER"), 404, "INCIDENT_008");
            assertStatus(assign(adminId, incidentId, memberId, "USER"), 200);
        }

        @Test
        @DisplayName("一般メンバー（担当者を含む）は 403 COMMON_002、部外者・無所属 SYSTEM_ADMIN・不在 ID は 404 INCIDENT_002")
        void 権限が無ければ拒否() throws Exception {
            for (Scope scope : scopes()) {
                Long incidentId = insertIncident(scope);
                insertAssignment(incidentId, memberId, "USER");

                assertError(candidates(memberId, incidentId), 403, "COMMON_002");
                assertError(candidates(outsiderId, incidentId), 404, "INCIDENT_002");
                assertThat(candidates(systemAdminId, incidentId)).isEqualTo(candidates(outsiderId, incidentId));
                assertError(candidates(adminId, MISSING_ID), 404, "INCIDENT_002");
            }
        }
    }

    @Nested
    @DisplayName("応答の assignees")
    class ResponseAssignees {

        @Test
        @DisplayName("報告の応答は空配列、一覧（サマリー）には assignees を足さない")
        void 報告は空配列で一覧には無い() throws Exception {
            JsonNode data = assertStatus(call(memberId, json(post("/api/v1/incidents"), createBody("TEAM", teamId))), 201)
                    .at("/data");
            assertAssignees(data, List.of(), List.of());

            JsonNode row = assertStatus(call(memberId, list("/api/v1/incidents", teamScope())), 200).at("/data/0");
            assertThat(row.has("id")).isTrue();
            assertThat(row.has("assignees")).isFalse();
        }

        @Test
        @DisplayName("詳細・更新・状態変更の応答に、重複を除いた USER の担当者だけが割当順で入る")
        void 詳細と更新と状態変更に入る() throws Exception {
            Long incidentId = insertIncident(teamScope());
            insertAssignment(incidentId, memberId, "USER");
            insertAssignment(incidentId, adminId, "USER");
            insertAssignment(incidentId, memberId, "USER");
            insertAssignment(incidentId, outsiderId, "EXTERNAL");

            for (MockHttpServletRequestBuilder request : List.of(
                    get("/api/v1/incidents/{id}", incidentId),
                    json(put("/api/v1/incidents/{id}", incidentId), Map.of("title", "更新")),
                    json(patch("/api/v1/incidents/{id}/status", incidentId), Map.of("status", "ACKNOWLEDGED")))) {
                assertAssignees(assertStatus(call(adminId, request), 200).at("/data"),
                        List.of(memberId, adminId), List.of("一般 太郎", "管理 太郎"));
            }
        }

        @Test
        @DisplayName("名前を引けない退会した担当者も落とさず、displayName は null で返す（文言は画面が6言語で出す）")
        void 退会した担当者も残る() throws Exception {
            Long incidentId = insertIncident(teamScope());
            Long withdrawnId = insertUser("withdrawnassignee", "退会");
            withdraw(withdrawnId);
            insertAssignment(incidentId, withdrawnId, "USER");

            JsonNode assignees = assertStatus(call(adminId, get("/api/v1/incidents/{id}", incidentId)), 200)
                    .at("/data/assignees");
            assertThat(assignees.size()).isEqualTo(1);
            assertThat(assignees.at("/0/userId").asLong()).isEqualTo(withdrawnId);
            assertThat(assignees.at("/0/displayName").isNull()).as("項目はあり値は null: %s", assignees).isTrue();
        }

        @Test
        @DisplayName("詳細を見られない操作者（SUPPORTER の報告者・担当者）には、更新が 200 でも assignees を空で返し、状態変更は 403 にする（TEAM・ORGANIZATION）")
        void 詳細を見られない操作者には担当者を返さない() throws Exception {
            for (Scope scope : scopes()) {
                Long supporterId = insertUser("supporterreporter" + scope.type(), "支援");
                join(supporterId, scope, RoleKind.SUPPORTER);
                Long incidentId = insertIncident(scope, supporterId);
                insertAssignment(incidentId, memberId, "USER");

                assertError(call(supporterId, get("/api/v1/incidents/{id}", incidentId)), 404, "INCIDENT_002");
                JsonNode updated = assertStatus(call(supporterId,
                        json(put("/api/v1/incidents/{id}", incidentId), Map.of("title", "更新"))), 200).at("/data");
                assertThat(updated.at("/title").asText()).isEqualTo("更新");
                assertThat(updated.at("/reportedBy").asLong()).isEqualTo(supporterId);
                assertAssignees(updated, List.of(), List.of());
                assertFlags(updated, List.of(), true);

                // 降格などで SUPPORTER になった担当者は、担当者に許される遷移でも状態を変えられない（CMP-261226-0548）
                insertAssignment(incidentId, supporterId, "USER");
                assertStatus(call(adminId, json(
                        patch("/api/v1/incidents/{id}/status", incidentId), Map.of("status", "ACKNOWLEDGED"))), 200);
                assertError(call(supporterId, json(
                        patch("/api/v1/incidents/{id}/status", incidentId), Map.of("status", "IN_PROGRESS"))),
                        403, "COMMON_002");
            }
        }

        @Test
        @DisplayName("詳細を見られる一般メンバーの報告者には、更新の応答に担当者が入る")
        void 一般メンバーの報告者には担当者を返す() throws Exception {
            for (Scope scope : scopes()) {
                Long incidentId = insertIncident(scope);
                insertAssignment(incidentId, adminId, "USER");

                assertAssignees(assertStatus(call(memberId,
                        json(put("/api/v1/incidents/{id}", incidentId), Map.of("title", "更新"))), 200).at("/data"),
                        List.of(adminId), List.of("管理 太郎"));
            }
        }
    }

    @Nested
    @DisplayName("categoryId の検証")
    class CategoryValidation {

        @Test
        @DisplayName("報告・定期メンテナンス作成とも、他スコープ・削除済み・無効・不在のカテゴリは区別できない 404 INCIDENT_001 で行は増えない")
        void 使えないカテゴリは一律404() throws Exception {
            for (Scope scope : scopes()) {
                Scope sameIdOtherType = new Scope(
                        scope.type() == ScopeType.TEAM ? ScopeType.ORGANIZATION : ScopeType.TEAM, scope.id());
                List<Long> unusable = List.of(
                        insertCategory(new Scope(ScopeType.TEAM, otherTeamId), true, false),
                        insertCategory(sameIdOtherType, true, false),
                        insertCategory(scope, true, true),
                        insertCategory(scope, false, false),
                        MISSING_ID);
                for (String path : List.of("/api/v1/incidents", "/api/v1/maintenance-schedules")) {
                    long before = countAll();
                    List<Response> responses = new ArrayList<>();
                    for (Long categoryId : unusable) {
                        responses.add(createWithCategory(adminId, path, scope, categoryId));
                    }
                    for (Response response : responses) {
                        assertError(response, 404, "INCIDENT_001");
                        assertThat(response).isEqualTo(responses.getFirst());
                    }
                    assertThat(countAll()).isEqualTo(before);
                }
            }
        }

        @Test
        @DisplayName("同じスコープの有効なカテゴリは 201 で、報告には SLA 期限が付く。未指定も 201")
        void 使えるカテゴリと未指定は201() throws Exception {
            for (Scope scope : scopes()) {
                Long categoryId = insertCategory(scope, true, false);

                JsonNode reported = assertStatus(createWithCategory(memberId, "/api/v1/incidents", scope, categoryId), 201);
                assertThat(reported.at("/data/categoryId").asLong()).isEqualTo(categoryId);
                assertThat(reported.at("/data/slaDeadline").isNull()).isFalse();
                assertStatus(createWithCategory(adminId, "/api/v1/maintenance-schedules", scope, categoryId), 201);

                assertStatus(createWithCategory(memberId, "/api/v1/incidents", scope, null), 201);
                assertStatus(createWithCategory(adminId, "/api/v1/maintenance-schedules", scope, null), 201);
            }
        }

        @Test
        @DisplayName("認可が先: 部外者・無所属 SYSTEM_ADMIN・（定期メンテナンスは）一般メンバーはカテゴリの有無によらず 403")
        void 認可はカテゴリ検証より先() throws Exception {
            for (Long userId : List.of(outsiderId, systemAdminId)) {
                assertError(createWithCategory(userId, "/api/v1/incidents", teamScope(), MISSING_ID), 403, "COMMON_002");
            }
            assertError(createWithCategory(memberId, "/api/v1/maintenance-schedules", teamScope(), MISSING_ID),
                    403, "COMMON_002");
        }

        @Test
        @DisplayName("手動トリガーは、予定のカテゴリが後から削除されていても従来どおり 200 で生成する")
        void 手動トリガーは変わらない() throws Exception {
            Long categoryId = insertCategory(teamScope(), true, false);
            Long scheduleId = assertStatus(createWithCategory(
                    adminId, "/api/v1/maintenance-schedules", teamScope(), categoryId), 201).at("/data/id").asLong();
            em.flush();
            em.createNativeQuery("UPDATE incident_categories SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", categoryId).executeUpdate();
            em.clear();

            JsonNode data = assertStatus(call(adminId,
                    post("/api/v1/maintenance-schedules/{id}/trigger", scheduleId)), 200).at("/data");
            assertThat(data.at("/categoryId").asLong()).isEqualTo(categoryId);
            assertAssignees(data, List.of(), List.of());
            assertFlags(data, List.of("ACKNOWLEDGED", "CLOSED"), true);
        }
    }

    // ───────── 不変条件: SUPPORTER の報告可否（別件） ─────────

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("不変条件: SUPPORTER の報告は本戦役では変えない（201 のまま）")
    void サポーターの報告は変わらない(ScopeType type) throws Exception {
        Scope scope = type == ScopeType.TEAM ? teamScope() : new Scope(ScopeType.ORGANIZATION, orgId);
        Long supporterId = insertUser("reporter" + type, "支援");
        join(supporterId, scope, RoleKind.SUPPORTER);
        em.flush();

        assertStatus(call(supporterId, json(post("/api/v1/incidents"), createBody(type.name(), scope.id()))), 201);
    }

    // ───────── 補助 ─────────

    private record Scope(ScopeType type, Long id) {}

    private record Response(int status, String body) {}

    private Scope teamScope() {
        return new Scope(ScopeType.TEAM, teamId);
    }

    private List<Scope> scopes() {
        return List.of(teamScope(), new Scope(ScopeType.ORGANIZATION, orgId));
    }

    private Response call(Long userId, MockHttpServletRequestBuilder request) throws Exception {
        em.flush();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
        MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
        return new Response(response.getStatus(), response.getContentAsString(StandardCharsets.UTF_8));
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Map<String, ?> body)
            throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    private MockHttpServletRequestBuilder list(String path, Scope scope) {
        return get(path).param("scopeType", scope.type().name()).param("scopeId", scope.id().toString());
    }

    private Response assign(Long actorId, Long incidentId, Long assigneeId, String assigneeType) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("assigneeId", assigneeId);
        body.put("assigneeType", assigneeType);
        return call(actorId, json(post("/api/v1/incidents/{id}/assign", incidentId), body));
    }

    private Response candidates(Long actorId, Long incidentId) throws Exception {
        return call(actorId, get("/api/v1/incidents/{id}/assignee-candidates", incidentId));
    }

    private Response createWithCategory(Long actorId, String path, Scope scope, Long categoryId) throws Exception {
        Map<String, Object> body = createBody(scope.type().name(), scope.id());
        body.put("categoryId", categoryId);
        return call(actorId, json(post(path), body));
    }

    /** 報告・カテゴリ作成・定期メンテナンス作成のどれにも使える本文（知らない項目は無視される）。 */
    private Map<String, Object> createBody(String scopeType, Long scopeId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scopeType", scopeType);
        body.put("scopeId", scopeId);
        body.put("title", "契約テスト");
        body.put("name", "契約テスト");
        body.put("cronExpression", "0 0 3 * * MON");
        return body;
    }

    private JsonNode assertStatus(Response response, int status) throws Exception {
        assertThat(response.status()).as("応答: %s", response).isEqualTo(status);
        return objectMapper.readTree(response.body());
    }

    private void assertError(Response response, int status, String code) throws Exception {
        assertThat(assertStatus(response, status).at("/error/code").asText()).isEqualTo(code);
    }

    private void assertInvalidField(Response response, String field) throws Exception {
        assertError(response, 400, "COMMON_001");
        assertThat(objectMapper.readTree(response.body()).at("/error/fieldErrors/0/field").asText()).isEqualTo(field);
    }

    private void assertAssignees(JsonNode data, List<Long> userIds, List<String> names) {
        assertThat(data.at("/assignees").isArray()).as("assignees は配列: %s", data).isTrue();
        assertPeople(data.at("/assignees"), userIds, names);
    }

    private void assertFlags(JsonNode data, List<String> allowedTransitions, boolean canEdit) {
        assertThat(data.at("/allowedTransitions")).extracting(JsonNode::asText)
                .containsExactlyElementsOf(allowedTransitions);
        assertThat(data.at("/canEdit").booleanValue()).isEqualTo(canEdit);
    }

    private void assertPeople(JsonNode people, List<Long> userIds, List<String> names) {
        assertThat(people).extracting(p -> p.at("/userId").asLong()).containsExactlyElementsOf(userIds);
        assertThat(people).extracting(p -> p.at("/displayName").asText()).containsExactlyElementsOf(names);
    }

    private void join(Long userId, Scope scope, RoleKind kind) {
        MembershipTestHelper.insertMembership(em, userId, scope.type(), scope.id(), kind);
    }

    private void grant(Long userId, String role, Scope scope) {
        MembershipTestHelper.insertUserRole(em, userId, role,
                scope.type() == ScopeType.TEAM ? scope.id() : null,
                scope.type() == ScopeType.ORGANIZATION ? scope.id() : null);
    }

    /** そのスコープのインシデントの担当者になれない利用者（説明 → 利用者 ID）。 */
    private Map<String, Long> insertIneligibleUsers(Scope scope) {
        String prefix = "ng" + scope.type();
        Map<String, Long> result = new LinkedHashMap<>();
        result.put("不在", MISSING_ID);
        result.put("部外者", outsiderId);
        result.put("無所属 SYSTEM_ADMIN", systemAdminId);

        Long otherScopeUser = insertUser(prefix + "other", "別所属");
        join(otherScopeUser, new Scope(ScopeType.TEAM, otherTeamId), RoleKind.MEMBER);
        result.put("他チーム", otherScopeUser);

        Long left = insertUser(prefix + "left", "脱退");
        join(left, scope, RoleKind.MEMBER);
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :id")
                .setParameter("id", left).executeUpdate();
        result.put("脱退者", left);

        Long roleOnly = insertUser(prefix + "roleonly", "残存");
        grant(roleOnly, "ADMIN", scope);
        result.put("在籍の無い ADMIN ロール", roleOnly);

        Long supporter = insertUser(prefix + "supporter", "支援");
        join(supporter, scope, RoleKind.SUPPORTER);
        result.put("SUPPORTER", supporter);

        Long withdrawn = insertUser(prefix + "withdrawn", "退会");
        join(withdrawn, scope, RoleKind.MEMBER);
        withdraw(withdrawn);
        result.put("退会", withdrawn);

        Long frozen = insertUser(prefix + "frozen", "停止");
        join(frozen, scope, RoleKind.MEMBER);
        em.createNativeQuery("UPDATE users SET status = 'FROZEN' WHERE id = :id")
                .setParameter("id", frozen).executeUpdate();
        result.put("停止", frozen);
        return result;
    }

    private void withdraw(Long userId) {
        em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", userId).executeUpdate();
    }

    private Long insertUser(String key, String lastName) {
        String email = "inc-input-" + key.toLowerCase() + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, "
                        + "status, is_searchable, handle_searchable, contact_approval_required, online_visibility, "
                        + "dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted, "
                        + "follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:email, :lookup, :lastName, '太郎', 'ニックネーム', 'ACTIVE', 1, 1, 1, 'NOBODY', "
                        + "'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .setParameter("lastName", lastName)
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertScope(String table, String name) {
        boolean team = "teams".equals(table);
        em.createNativeQuery("INSERT INTO " + table + " (name, visibility, supporter_enabled, version, slug, "
                        + (team ? "member_count, " : "org_type, hierarchy_visibility, ") + "created_at, updated_at) "
                        + "VALUES (:name, 'PUBLIC', 1, 0, CONCAT('inc-', LEFT(REPLACE(UUID(),'-',''),8)), "
                        + (team ? "0, " : "'OTHER', 'NONE', ") + "NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        return lastInsertId();
    }

    private Long insertIncident(Scope scope) {
        return insertIncident(scope, memberId);
    }

    private Long insertIncident(Scope scope, Long reporterId) {
        em.createNativeQuery("INSERT INTO incidents (scope_type, scope_id, title, status, priority, is_sla_breached, "
                        + "reported_by, version, created_at, updated_at) "
                        + "VALUES (:st, :sid, '契約テスト', 'REPORTED', 'MEDIUM', 0, :by, 0, NOW(), NOW())")
                .setParameter("st", scope.type().name()).setParameter("sid", scope.id())
                .setParameter("by", reporterId).executeUpdate();
        return lastInsertId();
    }

    private void insertAssignment(Long incidentId, Long userId, String type) {
        em.createNativeQuery("INSERT INTO incident_assignments (incident_id, assignee_type, user_id, created_at) "
                        + "VALUES (:incidentId, :type, :userId, NOW())")
                .setParameter("incidentId", incidentId).setParameter("type", type)
                .setParameter("userId", userId).executeUpdate();
    }

    private Long insertCategory(Scope scope, boolean active, boolean deleted) {
        em.createNativeQuery("INSERT INTO incident_categories (scope_type, scope_id, name, sla_hours, is_active, "
                        + "created_by, version, deleted_at, created_at, updated_at) VALUES (:st, :sid, '設備', 72, "
                        + ":active, :by, 0, " + (deleted ? "NOW()" : "NULL") + ", NOW(), NOW())")
                .setParameter("st", scope.type().name()).setParameter("sid", scope.id())
                .setParameter("active", active).setParameter("by", adminId).executeUpdate();
        return lastInsertId();
    }

    private Long lastInsertId() {
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }

    private long countAssignments(Long incidentId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM incident_assignments WHERE incident_id = :id")
                .setParameter("id", incidentId).getSingleResult()).longValue();
    }

    private long countAll() {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT (SELECT COUNT(*) FROM incidents) "
                + "+ (SELECT COUNT(*) FROM incident_categories) "
                + "+ (SELECT COUNT(*) FROM incident_maintenance_schedules)").getSingleResult()).longValue();
    }
}
