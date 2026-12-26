package com.mannschaft.app.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.RoleClaimResolver;
import com.mannschaft.app.auth.service.StatusClaimResolver;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.seal.SealVariant;
import com.mannschaft.app.seal.entity.ElectronicSealEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.workflow.dto.CreateWorkflowRequestRequest;
import com.mannschaft.app.workflow.service.WorkflowRequestService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261226-0021: ワークフローの承認フロー（テンプレート → 申請 → 提出 → 判断）の API 契約テスト（試練）。
 *
 * <p>実 MySQL ＋ MockMvc。認証は実トークンを使い、セキュリティフィルタを通す（基底クラスの既定構成のまま）。
 * 受け入れ条件 AC-1〜AC-12 に対応する（フォーム側の AC-1 は {@code FormsScopeContractIT}）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261226-0021: ワークフロー承認フローの契約（試練）")
class WorkflowApprovalFlowContractIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private AuthTokenService authTokenService;
    @Autowired private RoleClaimResolver roleClaimResolver;
    @Autowired private StatusClaimResolver statusClaimResolver;
    @Autowired private WorkflowRequestService requestService;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long otherTeamId;
    private Long orgId;
    private Long admin;
    private Long requester;
    private Long approverA;
    private Long approverB;
    private Long outsider;
    private Long systemAdmin;
    private Long orgAdmin;
    private Long orgMember;

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_WORKFLOW_FORMS_ENABLED");
        teamId = insertTeam("WFFLOW チーム", "PUBLIC");
        otherTeamId = insertTeam("WFFLOW 他チーム", "PUBLIC");
        orgId = insertOrganization("WFFLOW 組織");
        admin = insertUser("wfflow-admin@example.com", "管理", "者");
        requester = insertUser("wfflow-requester@example.com", "申請", "者");
        approverA = insertUser("wfflow-approver-a@example.com", "承認", "花子");
        approverB = insertUser("wfflow-approver-b@example.com", "承認", "次郎");
        outsider = insertUser("wfflow-outsider@example.com", "部外", "者");
        systemAdmin = insertUser("wfflow-sysadmin@example.com", "運営", "者");
        orgAdmin = insertUser("wfflow-org-admin@example.com", "組織", "管理者");
        orgMember = insertUser("wfflow-org-member@example.com", "組織", "一般");

        joinTeam(admin, teamId);
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamId, null);
        joinTeam(requester, teamId);
        joinTeam(approverA, teamId);
        joinTeam(approverB, teamId);
        joinTeam(outsider, otherTeamId);
        MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null);
        // 在籍行を持たず、組織の管理者ロールだけを持つ人（decide の可視判定は管理者ロールの腕でも通る）
        MembershipTestHelper.insertUserRole(em, orgAdmin, "ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, orgMember, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
    }

    // ═══════════════ AC-1: status の未定義値 ═══════════════

    @Nested
    @DisplayName("AC-1 一覧の status")
    class StatusFilter {

        @ParameterizedTest
        @ValueSource(strings = {"UNKNOWN", "draft", ""})
        void 申請一覧の未定義statusは400でfieldErrors付き(String value) throws Exception {
            assertFieldError(call(requester, get(requests()).param("status", value)), "status");
        }

        @ParameterizedTest
        @ValueSource(strings = {"UNKNOWN", "draft", ""})
        void マイ申請の未定義statusは400でfieldErrors付き(String value) throws Exception {
            assertFieldError(call(requester, get("/api/v1/workflow-requests/me").param("status", value)), "status");
        }

        @Test
        void 定義値と未指定は従来どおり絞り込む() throws Exception {
            long id = draft(template(false, step(1, "ALL", approverA)));
            for (String url : List.of(requests(), "/api/v1/workflow-requests/me")) {
                assertThat(ids(ok(call(requester, get(url))))).containsExactly(id);
                assertThat(ids(ok(call(requester, get(url).param("status", "DRAFT"))))).containsExactly(id);
                assertThat(ids(ok(call(requester, get(url).param("status", "APPROVED"))))).isEmpty();
            }
        }

        @Test
        void 非メンバーには未定義statusでも403のまま() throws Exception {
            assertStatus(call(outsider, get(requests()).param("status", "UNKNOWN")), 403);
        }
    }

    // ═══════════════ AC-2: ステップの件数と順序 ═══════════════

    @Nested
    @DisplayName("AC-2 ステップの件数と連番")
    class StepCount {

        @Test
        void 作成と更新はステップがnullや0件や4件なら400() throws Exception {
            long id = template(false, step(1, "ALL", approverA));
            List<List<Map<String, Object>>> invalid = new ArrayList<>();
            invalid.add(null);
            invalid.add(List.of());
            invalid.add(IntStream.rangeClosed(1, 4).mapToObj(i -> step(i, "ALL", approverA)).toList());
            for (List<Map<String, Object>> steps : invalid) {
                assertFieldError(call(admin, json(post(templates()), templateBody(false, steps))), "steps");
                assertFieldError(call(admin, json(put(templates() + "/" + id), templateBody(false, steps))), "steps");
            }
        }

        @Test
        void ステップの要素がnullなら400() throws Exception {
            List<Map<String, Object>> steps = new ArrayList<>();
            steps.add(null);
            assertStatus(call(admin, json(post(templates()), templateBody(false, steps))), 400);
        }

        @Test
        void 作成と更新はステップが1件と3件なら成功する() throws Exception {
            for (int count : new int[]{1, 3}) {
                List<Map<String, Object>> steps =
                        IntStream.rangeClosed(1, count).mapToObj(i -> step(i, "ALL", approverA)).toList();
                JsonNode created = data(assertStatus(
                        call(admin, json(post(templates()), templateBody(false, steps))), 201));
                assertThat(created.path("steps")).hasSize(count);
                JsonNode updated = data(ok(call(admin, json(
                        put(templates() + "/" + created.path("id").asLong()), templateBody(false, steps)))));
                assertThat(updated.path("steps")).hasSize(count);
            }
        }

        @ParameterizedTest
        @CsvSource({"1;1", "1;3", "2;3", "0;1", "-1;1"})
        void stepOrderの重複と欠番は400(String orders) throws Exception {
            List<Map<String, Object>> steps = Arrays.stream(orders.split(";"))
                    .map(o -> step(Integer.parseInt(o), "ALL", approverA)).toList();
            assertAnyFieldErrorStartsWith(
                    call(admin, json(post(templates()), templateBody(false, steps))), "steps");
        }

        @Test
        void 並びが逆でも連番なら成功する() throws Exception {
            JsonNode created = data(assertStatus(call(admin, json(post(templates()), templateBody(false,
                    List.of(step(2, "ANY", approverB), step(1, "ALL", approverA))))), 201));
            JsonNode reloaded = data(ok(call(admin, get(templates() + "/" + created.path("id").asLong()))));
            assertThat(reloaded.path("steps").path(0).path("stepOrder").asInt()).isEqualTo(1);
            assertThat(reloaded.path("steps").path(1).path("approvalType").asText()).isEqualTo("ANY");
        }
    }

    // ═══════════════ AC-3: 承認者の指定 ═══════════════

    @Nested
    @DisplayName("AC-3 承認者の指定")
    class ApproverDefinition {

        @Test
        void 承認者種別ROLEは400() throws Exception {
            Map<String, Object> step = step(1, "ALL", approverA);
            step.put("approverType", "ROLE");
            step.put("approverRole", "ADMIN");
            assertFieldError(createTemplate(step), "steps[0].approverType");
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "[]", "[null]", "[\"abc\"]", "[\"1\"]", "[1.5]", "[0]", "[-1]", "abc", "{\"a\":1}",
                "123", "[99999999999999999999]", "[1", "null", "[true]", "[1] x"})
        void 承認者IDが数値の配列でなければ400(String raw) throws Exception {
            Map<String, Object> step = step(1, "ALL", approverA);
            step.put("approverUserIds", raw);
            assertFieldError(createTemplate(step), "steps[0].approverUserIds");
        }

        @Test
        void 承認者IDが未指定なら400() throws Exception {
            Map<String, Object> step = step(1, "ALL", approverA);
            step.put("approverUserIds", null);
            assertFieldError(createTemplate(step), "steps[0].approverUserIds");
        }

        @Test
        void 承認者の重複とスコープ外と不在と運営だけの人は400() throws Exception {
            assertFieldError(createTemplate(step(1, "ALL", approverA, approverA)), "steps[0].approverUserIds");
            for (Long invalid : List.of(outsider, systemAdmin, orgMember, 999_999_999L)) {
                assertFieldError(createTemplate(step(1, "ALL", approverA, invalid)), "steps[0].approverUserIds");
            }
        }

        @Test
        void 離脱した人と退会した人と凍結された人は400() throws Exception {
            leaveTeam(approverA);
            withdrawUser(approverB);
            assertFieldError(createTemplate(step(1, "ALL", approverA)), "steps[0].approverUserIds");
            assertFieldError(createTemplate(step(1, "ALL", approverB)), "steps[0].approverUserIds");
            em.createNativeQuery("UPDATE users SET status = 'FROZEN' WHERE id = :id")
                    .setParameter("id", requester).executeUpdate();
            assertFieldError(createTemplate(step(1, "ALL", requester)), "steps[0].approverUserIds");
        }

        @Test
        void 更新でも同じ検査をして既存のステップを残す() throws Exception {
            long id = template(false, step(1, "ANY", approverA));
            assertFieldError(call(admin, json(put(templates() + "/" + id),
                    templateBody(false, List.of(step(1, "ALL", approverA), step(2, "ALL", outsider))))),
                    "steps[1].approverUserIds");
            JsonNode reloaded = data(ok(call(admin, get(templates() + "/" + id))));
            assertThat(reloaded.path("steps")).hasSize(1);
            assertThat(reloaded.path("steps").path(0).path("approvalType").asText()).isEqualTo("ANY");
        }

        @Test
        void 非公開チームではサポーターを指定できず正式メンバーは指定できる() throws Exception {
            Long supporter = insertUser("wfflow-supporter@example.com", "応援", "者");
            MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
            assertStatus(createTemplate(step(1, "ALL", supporter)), 201); // 公開側のチームは在籍だけで decide を通れる
            em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                    .setParameter("id", teamId).executeUpdate();
            assertFieldError(createTemplate(step(1, "ALL", supporter)), "steps[0].approverUserIds");
            assertStatus(createTemplate(step(1, "ALL", approverA)), 201);
        }

        @Test
        void 組織では在籍者と在籍行の無い管理者を指定できチームの人は指定できない() throws Exception {
            String url = "/api/v1/organizations/" + orgId + "/workflow-templates";
            assertStatus(call(orgAdmin, json(post(url),
                    templateBody(false, List.of(step(1, "ALL", orgMember, orgAdmin))))), 201);
            assertFieldError(call(orgAdmin, json(post(url),
                    templateBody(false, List.of(step(1, "ALL", approverA))))), "steps[0].approverUserIds");
        }

        @Test
        void 照会の本数は承認者の人数に比例しない() throws Exception {
            Long[] many = LongStream.rangeClosed(1, 8).mapToObj(i -> {
                Long id = insertUser("wfflow-many-" + i + "@example.com", "多数", "" + i);
                joinTeam(id, teamId);
                return id;
            }).toArray(Long[]::new);
            em.flush();
            assertStatus(createTemplate(step(1, "ALL", approverA)), 201); // キャッシュの初期化を計測から除く
            int one = countStatements(() -> assertStatus(createTemplate(step(1, "ALL", approverA)), 201)).size();
            int eight = countStatements(() -> assertStatus(createTemplate(step(1, "ALL", many)), 201)).size();
            assertThat(eight).isEqualTo(one);
        }

        private MvcResult createTemplate(Map<String, Object> step) throws Exception {
            return call(admin, json(post(templates()), templateBody(false, List.of(step))));
        }
    }

    // ═══════════════ AC-4: 更新で置き換わる ═══════════════

    @Nested
    @DisplayName("AC-4 テンプレートの更新")
    class TemplateUpdate {

        @Test
        void ステップは置き換わり再読込しても残る() throws Exception {
            long id = template(false, step(1, "ALL", approverA), step(2, "ALL", approverB));
            ok(call(admin, json(put(templates() + "/" + id), templateBody(true,
                    List.of(step(1, "ANY", approverA, approverB), step(2, "ALL", requester), step(3, "ANY", approverA))))));
            em.flush();
            em.clear();
            JsonNode reloaded = data(ok(call(admin, get(templates() + "/" + id))));
            assertThat(reloaded.path("isSealRequired").asBoolean()).isTrue();
            assertThat(reloaded.path("steps")).hasSize(3);
            assertThat(reloaded.path("steps").path(0).path("approvalType").asText()).isEqualTo("ANY");
            assertThat(objectMapper.readTree(reloaded.path("steps").path(0).path("approverUserIds").asText()))
                    .hasSize(2);
            assertThat(reloaded.path("steps").path(1).path("approverUserIds").asText())
                    .isEqualTo("[" + requester + "]");
            assertThat(((Number) em.createNativeQuery(
                            "SELECT COUNT(*) FROM workflow_template_steps WHERE template_id = :id")
                    .setParameter("id", id).getSingleResult()).intValue()).isEqualTo(3);
        }

        @Test
        void 入力項目は未指定なら残り空配列なら消え指定すれば置き換わる() throws Exception {
            Map<String, Object> body = templateBody(false, List.of(step(1, "ALL", approverA)));
            body.put("fields", List.of(field("reason")));
            long id = data(assertStatus(call(admin, json(post(templates()), body)), 201)).path("id").asLong();

            body.put("fields", null);
            assertThat(data(ok(call(admin, json(put(templates() + "/" + id), body)))).path("fields")).hasSize(1);
            assertThat(reloadFields(id)).containsExactly("reason");

            body.put("fields", List.of(field("amount"), field("reason")));
            body.put("version", templateVersion(id));
            ok(call(admin, json(put(templates() + "/" + id), body)));
            assertThat(reloadFields(id)).containsExactlyInAnyOrder("amount", "reason");

            body.put("fields", List.of());
            body.put("version", templateVersion(id));
            ok(call(admin, json(put(templates() + "/" + id), body)));
            assertThat(reloadFields(id)).isEmpty();
        }

        @Test
        void 古いversionでの更新は409で先に保存した内容を残す() throws Exception {
            long id = template(false, step(1, "ALL", approverA));
            ok(call(admin, json(put(templates() + "/" + id), templateBody(false, List.of(step(1, "ANY", approverB))))));
            assertError(call(admin, json(put(templates() + "/" + id),
                    templateBody(false, List.of(step(1, "ALL", requester))))), 409, "WORKFLOW_015");
            JsonNode reloaded = data(ok(call(admin, get(templates() + "/" + id))));
            assertThat(reloaded.path("steps").path(0).path("approverUserIds").asText()).isEqualTo("[" + approverB + "]");
        }

        @Test
        void ステップや入力項目だけの変更でもversionが進み応答のversionで続けて更新できる() throws Exception {
            long id = template(false, step(1, "ALL", approverA));
            Map<String, Object> body = templateBody(false, List.of(step(1, "ANY", approverB)));
            long afterSteps = data(ok(call(admin, json(put(templates() + "/" + id), body)))).path("version").asLong();
            assertThat(afterSteps).isEqualTo(1L).isEqualTo(templateVersion(id));

            body.put("version", afterSteps);
            body.put("fields", List.of(field("reason")));
            long afterFields = data(ok(call(admin, json(put(templates() + "/" + id), body)))).path("version").asLong();
            assertThat(afterFields).isEqualTo(2L).isEqualTo(templateVersion(id));
        }

        @Test
        void 有効化と無効化の応答のversionで続けて更新できる() throws Exception {
            long id = template(false, step(1, "ALL", approverA));
            Map<String, Object> body = templateBody(false, List.of(step(1, "ALL", approverA)));
            for (String operation : List.of("deactivate", "activate")) {
                JsonNode changed = data(ok(call(admin, post(templates() + "/" + id + "/" + operation))));
                body.put("version", changed.path("version").asLong());
                ok(call(admin, json(put(templates() + "/" + id), body)));
            }
        }

        private long templateVersion(long id) throws Exception {
            return data(ok(call(admin, get(templates() + "/" + id)))).path("version").asLong();
        }

        private List<String> reloadFields(long id) throws Exception {
            em.flush();
            em.clear();
            List<String> keys = new ArrayList<>();
            data(ok(call(admin, get(templates() + "/" + id)))).path("fields")
                    .forEach(f -> keys.add(f.path("fieldKey").asText()));
            return keys;
        }

        private Map<String, Object> field(String key) {
            return Map.of("fieldKey", key, "fieldLabel", key, "fieldType", "TEXT", "isRequired", false);
        }
    }

    // ═══════════════ AC-5: 提出の事前検査 ═══════════════

    @Nested
    @DisplayName("AC-5 画面からの提出")
    class Submit {

        @Test
        void ステップの無いテンプレートは409で拒み下書きのまま() throws Exception {
            long templateId = template(false, step(1, "ALL", approverA));
            long id = draft(templateId);
            sql("DELETE FROM workflow_template_steps WHERE template_id = " + templateId);
            assertError(submit(requester, id), 409, "WORKFLOW_016");
            assertDraftWithoutSteps(id);
        }

        @Test
        void 段の番号が連番でないテンプレートは409で拒み下書きのまま() throws Exception {
            long templateId = template(false, step(1, "ALL", approverA));
            long id = draft(templateId);
            sql("UPDATE workflow_template_steps SET step_order = 2 WHERE template_id = " + templateId);
            assertError(submit(requester, id), 409, "WORKFLOW_016");
            assertDraftWithoutSteps(id);
        }

        @ParameterizedTest
        @ValueSource(strings = {"NULL", "'[]'", "'[\"abc\"]'", "'{}'", "'[1.5]'"})
        void 承認者の居ない段や壊れた承認者は409で拒み下書きのまま(String value) throws Exception {
            long templateId = template(false, step(1, "ALL", approverA), step(2, "ALL", approverB));
            long id = draft(templateId);
            sql("UPDATE workflow_template_steps SET approver_user_ids = " + value
                    + " WHERE step_order = 2 AND template_id = " + templateId);
            assertError(submit(requester, id), 409, "WORKFLOW_017");
            assertDraftWithoutSteps(id);
        }

        @Test
        void 既に承認できなくなった承認者を含む段は409で拒み下書きのまま() throws Exception {
            long left = draft(template(false, step(1, "ANY", approverA, approverB)));
            leaveTeam(approverB);
            assertError(submit(requester, left), 409, "WORKFLOW_017");
            assertDraftWithoutSteps(left);

            long withdrawn = draft(template(false, step(1, "ALL", approverA)));
            withdrawUser(approverA);
            assertError(submit(admin, withdrawn), 409, "WORKFLOW_017");
            assertDraftWithoutSteps(withdrawn);
        }

        @Test
        void 正しいテンプレートは提出できて最初の段が進行中になる() throws Exception {
            long id = draft(template(false, step(1, "ALL", approverA), step(2, "ANY", approverB)));
            JsonNode submitted = data(ok(submit(requester, id)));
            assertThat(submitted.path("status").asText()).isEqualTo("IN_PROGRESS");
            assertThat(submitted.path("steps").path(0).path("status").asText()).isEqualTo("IN_PROGRESS");
            assertThat(submitted.path("steps").path(1).path("status").asText()).isEqualTo("WAITING");
        }

        @Test
        void システム入口はステップが無くても承認者が居なくても従来どおり提出できる() throws Exception {
            long noSteps = template(false, step(1, "ALL", approverA));
            sql("DELETE FROM workflow_template_steps WHERE template_id = " + noSteps);
            assertThat(requestService.submitRequest("teams", teamId, draft(noSteps)).getStatus()).isEqualTo("PENDING");

            long noApprover = template(false, step(1, "ALL", approverA));
            sql("UPDATE workflow_template_steps SET approver_user_ids = NULL WHERE template_id = " + noApprover);
            assertThat(requestService.submitRequest("teams", teamId, draft(noApprover)).getStatus())
                    .isEqualTo("IN_PROGRESS");
        }

        private void assertDraftWithoutSteps(long id) throws Exception {
            em.flush();
            em.clear();
            JsonNode detail = detail(admin, id);
            assertThat(detail.path("status").asText()).isEqualTo("DRAFT");
            assertThat(detail.path("steps")).isEmpty();
        }
    }

    // ═══════════════ 申請の入力値（fieldValues） ═══════════════

    @Nested
    @DisplayName("申請の入力値は JSON だけを受け付ける")
    class FieldValues {

        @ParameterizedTest
        @ValueSource(strings = {"出張のため", "", " ", "{", "{\"a\":1} x", "{} {}", "{'a':1}", "NaN", "{\"a\":1e999}"})
        void JSONでなければ作成も更新も400(String value) throws Exception {
            assertInvalid(value);
        }

        @Test
        void MySQLが受け付けない深さの入れ子も400() throws Exception {
            assertInvalid("[".repeat(101) + "]".repeat(101));
        }

        @Test
        void 未指定と正しいJSONは従来どおり保存できる() throws Exception {
            long templateId = template(false, step(1, "ALL", approverA));
            for (String value : Arrays.asList(null, "{\"amount\": 15000, \"reason\": \"出張のため\"}", "{}", "[1, 2]",
                    "[".repeat(100) + "]".repeat(100))) {
                Map<String, Object> body = body(value);
                body.put("templateId", templateId);
                long id = data(assertStatus(call(requester, json(post(requests()), body)), 201)).path("id").asLong();
                ok(call(requester, json(put(requests() + "/" + id), body(value))));
                JsonNode saved = detail(requester, id).path("fieldValues");
                assertThat(saved.isNull() ? null : objectMapper.readTree(saved.asText()))
                        .isEqualTo(value == null ? null : objectMapper.readTree(value));
            }
        }

        private void assertInvalid(String value) throws Exception {
            long templateId = template(false, step(1, "ALL", approverA));
            long id = draft(templateId);
            assertFieldError(call(requester, json(put(requests() + "/" + id), body(value))), "fieldValues");
            Map<String, Object> body = body(value);
            body.put("templateId", templateId);
            assertFieldError(call(requester, json(post(requests()), body)), "fieldValues");
            assertStatus(call(outsider, json(post(requests()), body)), 403);
        }

        private Map<String, Object> body(String value) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("title", "申請");
            body.put("version", 0);
            body.put("fieldValues", value);
            return body;
        }
    }

    // ═══════════════ AC-6 / AC-7: 提出後のテンプレートの変更・削除 ═══════════════

    @Nested
    @DisplayName("AC-6・AC-7 提出後のテンプレートの変更と削除")
    class TemplateChangedAfterSubmit {

        @Test
        void 提出後にステップを減らしても提出時の段数と方式で最後まで承認できる() throws Exception {
            long templateId = template(false, step(1, "ANY", approverA, approverB), step(2, "ALL", approverA, approverB));
            long id = submitted(templateId);
            // 1 段・ALL へ変更
            ok(call(admin, json(put(templates() + "/" + templateId),
                    templateBody(false, List.of(step(1, "ALL", requester))))));

            JsonNode first = data(ok(decide(approverA, id, "APPROVED", null)));
            assertThat(first.path("status").asText()).isEqualTo("IN_PROGRESS");
            assertThat(first.path("currentStepOrder").asInt()).isEqualTo(2);
            assertThat(data(ok(decide(approverA, id, "APPROVED", null))).path("status").asText()).isEqualTo("IN_PROGRESS");
            assertThat(data(ok(decide(approverB, id, "APPROVED", null))).path("status").asText()).isEqualTo("APPROVED");
        }

        @Test
        void 提出後にステップを全て消しても却下できる() throws Exception {
            long templateId = template(false, step(1, "ALL", approverA, approverB), step(2, "ALL", approverB));
            long id = submitted(templateId);
            sql("DELETE FROM workflow_template_steps WHERE template_id = " + templateId);
            JsonNode rejected = data(ok(decide(approverA, id, "REJECTED", null)));
            assertThat(rejected.path("status").asText()).isEqualTo("REJECTED");
            assertThat(rejected.path("steps").path(0).path("status").asText()).isEqualTo("REJECTED");
        }

        @Test
        void 提出後にステップを増やしても提出時の段で完了する() throws Exception {
            long templateId = template(false, step(1, "ALL", approverA));
            long id = submitted(templateId);
            ok(call(admin, json(put(templates() + "/" + templateId),
                    templateBody(false, List.of(step(1, "ALL", approverA), step(2, "ALL", approverB))))));
            assertThat(data(ok(decide(approverA, id, "APPROVED", null))).path("status").asText()).isEqualTo("APPROVED");
        }

        @Test
        void 方式が未保存の行はテンプレートを見ずに常にALLで判定する() throws Exception {
            long templateId = template(false, step(1, "ANY", approverA, approverB));
            long id = submitted(templateId);
            sql("UPDATE workflow_request_steps SET approval_type = NULL WHERE request_id = " + id);
            assertThat(detail(requester, id).path("steps").path(0).path("approvalType").asText()).isEqualTo("ALL");
            assertThat(data(ok(decide(approverA, id, "APPROVED", null))).path("status").asText()).isEqualTo("IN_PROGRESS");
            assertThat(data(ok(decide(approverB, id, "APPROVED", null))).path("status").asText()).isEqualTo("APPROVED");
        }

        @Test
        void 移行SQLは既存の申請の段へテンプレートの方式を埋める() throws Exception {
            long templateId = template(false, step(1, "ANY", approverA), step(2, "ALL", approverB));
            long id = submitted(templateId);
            sql("UPDATE workflow_request_steps SET approval_type = NULL WHERE request_id = " + id);
            var resources = new PathMatchingResourcePatternResolver()
                    .getResources("classpath:db/migration/V*__add_approval_type_to_workflow_request_steps.sql");
            assertThat(resources).hasSize(1);
            String script = resources[0].getContentAsString(StandardCharsets.UTF_8).replaceAll("(?m)^--.*$", "");
            sql(Arrays.stream(script.split(";")).map(String::trim).filter(s -> s.startsWith("UPDATE"))
                    .findFirst().orElseThrow());
            assertThat(em.createNativeQuery(
                            "SELECT approval_type FROM workflow_request_steps WHERE request_id = :id ORDER BY step_order")
                    .setParameter("id", id).getResultList()).isEqualTo(List.of("ANY", "ALL"));
        }

        @Test
        void 提出後にテンプレートを論理削除しても承認と却下と詳細と一覧が動く() throws Exception {
            long templateId = template(true, step(1, "ANY", approverA, approverB));
            long approve = submitted(templateId);
            long reject = submitted(templateId);
            assertStatus(call(admin, delete(templates() + "/" + templateId)), 204);
            em.flush();
            em.clear();

            assertThat(detail(requester, approve).path("isSealRequired").asBoolean()).isTrue();
            assertThat(ids(ok(call(requester, get(requests()))))).contains(approve, reject);
            assertThat(ids(ok(call(requester, get("/api/v1/workflow-requests/me"))))).contains(approve, reject);
            assertError(decide(approverA, approve, "APPROVED", null), 400, "WORKFLOW_014");
            assertThat(data(ok(decide(approverA, approve, "APPROVED", seal(approverA)))).path("status").asText())
                    .isEqualTo("APPROVED");
            ok(decide(approverA, reject, "REJECTED", null));
            assertThat(data(ok(decide(approverB, reject, "REJECTED", null))).path("status").asText())
                    .isEqualTo("REJECTED");
        }
    }

    // ═══════════════ AC-8: ALL / ANY ═══════════════

    @Nested
    @DisplayName("AC-8 ALL と ANY の判定")
    class Decision {

        @Test
        void ALLは全員の承認で次へ進み最後の段でAPPROVEDになる() throws Exception {
            long id = submitted(template(false, step(1, "ALL", approverA, approverB), step(2, "ANY", approverA, approverB),
                    step(3, "ALL", admin)));
            assertThat(data(ok(decide(approverA, id, "APPROVED", null))).path("currentStepOrder").asInt()).isEqualTo(1);
            assertThat(data(ok(decide(approverB, id, "APPROVED", null))).path("currentStepOrder").asInt()).isEqualTo(2);
            assertThat(data(ok(decide(approverB, id, "APPROVED", null))).path("currentStepOrder").asInt()).isEqualTo(3);
            JsonNode done = data(ok(decide(admin, id, "APPROVED", null)));
            assertThat(done.path("status").asText()).isEqualTo("APPROVED");
            done.path("steps").forEach(s -> assertThat(s.path("status").asText()).isEqualTo("APPROVED"));
        }

        @Test
        void ALLは1人の却下でREJECTEDになる() throws Exception {
            long id = submitted(template(false, step(1, "ALL", approverA, approverB), step(2, "ALL", approverB)));
            ok(decide(approverA, id, "APPROVED", null));
            assertThat(data(ok(decide(approverB, id, "REJECTED", null))).path("status").asText()).isEqualTo("REJECTED");
        }

        @Test
        void ANYは1人の却下では決まらず全員の却下でREJECTEDになる() throws Exception {
            long id = submitted(template(false, step(1, "ANY", approverA, approverB)));
            assertThat(data(ok(decide(approverA, id, "REJECTED", null))).path("status").asText()).isEqualTo("IN_PROGRESS");
            assertThat(data(ok(decide(approverB, id, "REJECTED", null))).path("status").asText()).isEqualTo("REJECTED");
        }

        @Test
        void ANYは却下の後でも1人の承認で次へ進む() throws Exception {
            long id = submitted(template(false, step(1, "ANY", approverA, approverB)));
            ok(decide(approverA, id, "REJECTED", null));
            assertThat(data(ok(decide(approverB, id, "APPROVED", null))).path("status").asText()).isEqualTo("APPROVED");
        }
    }

    // ═══════════════ AC-9 / AC-11: 応答の項目 ═══════════════

    @Nested
    @DisplayName("AC-9・AC-11 申請の応答")
    class Response {

        @Test
        void 作成と提出と詳細と一覧と判断の応答に押印の要否が入る() throws Exception {
            for (boolean sealRequired : new boolean[]{true, false}) {
                long templateId = template(sealRequired, step(1, "ALL", approverA));
                JsonNode created = data(assertStatus(call(requester, json(post(requests()),
                        Map.of("templateId", templateId, "title", "申請"))), 201));
                long id = created.path("id").asLong();
                List<JsonNode> responses = new ArrayList<>(List.of(created, data(ok(submit(requester, id))),
                        detail(requester, id),
                        find(ok(call(requester, get(requests()))), id),
                        find(ok(call(requester, get("/api/v1/workflow-requests/me"))), id)));
                responses.add(data(ok(decide(approverA, id, "APPROVED", sealRequired ? seal(approverA) : null))));
                for (JsonNode response : responses) {
                    assertThat(response.has("isSealRequired")).isTrue();
                    assertThat(response.path("isSealRequired").asBoolean()).isEqualTo(sealRequired);
                }
            }
        }

        @Test
        void 押印の情報と承認者名のための照会は一覧の件数で増えない() throws Exception {
            submitted(template(true, step(1, "ALL", approverA)));
            List<String> single = countStatements(() -> ok(call(requester, get(requests()))));
            for (int i = 0; i < 4; i++) {
                submitted(template(i % 2 == 0, step(1, "ALL", i % 2 == 0 ? approverA : approverB)));
            }
            List<String> many = countStatements(() -> ok(call(requester, get(requests()))));
            assertThat(countMatching(single, "workflow_templates")).isEqualTo(1);
            assertThat(countMatching(many, "workflow_templates")).isEqualTo(1);
            assertThat(countMatching(many, "last_name")).isEqualTo(countMatching(single, "last_name"));
        }

        @Test
        void 段に承認方式が承認者に表示名が入り退会した人はnullになる() throws Exception {
            long id = submitted(template(false, step(1, "ANY", approverA, approverB), step(2, "ALL", approverB)));
            for (JsonNode response : List.of(detail(requester, id), find(ok(call(requester, get(requests()))), id))) {
                assertThat(response.path("steps").path(0).path("approvalType").asText()).isEqualTo("ANY");
                assertThat(response.path("steps").path(1).path("approvalType").asText()).isEqualTo("ALL");
                assertThat(approver(response, 0, approverA).path("approverDisplayName").asText()).isEqualTo("承認 花子");
            }
            withdrawUser(approverB);
            JsonNode after = detail(requester, id);
            assertThat(approver(after, 0, approverA).path("approverDisplayName").asText()).isEqualTo("承認 花子");
            assertThat(approver(after, 0, approverB).has("approverDisplayName")).isTrue();
            assertThat(approver(after, 0, approverB).path("approverDisplayName").isNull()).isTrue();
        }

        private JsonNode approver(JsonNode request, int stepIndex, Long userId) {
            for (JsonNode approver : request.path("steps").path(stepIndex).path("approvers")) {
                if (approver.path("approverUserId").asLong() == userId) {
                    return approver;
                }
            }
            throw new AssertionError("承認者が応答に無い: " + userId);
        }
    }

    // ═══════════════ AC-10: 押印 ═══════════════

    @Nested
    @DisplayName("AC-10 押印")
    class Seal {

        @Test
        void 押印必須で印鑑の指定が無ければ従来どおり拒む() throws Exception {
            long id = submitted(template(true, step(1, "ALL", approverA)));
            assertError(decide(approverA, id, "APPROVED", null), 400, "WORKFLOW_014");
            assertUndecided(id);
        }

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void 他人の印鑑と不在の印鑑と削除済みの印鑑は同じ応答で拒み判断を記録しない(boolean sealRequired) throws Exception {
            long id = submitted(template(sealRequired, step(1, "ALL", approverA)));
            Long others = seal(approverB);
            Long deleted = seal(approverA);
            em.createNativeQuery("UPDATE electronic_seals SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", deleted).executeUpdate();
            em.flush();
            em.clear();
            List<JsonNode> errors = new ArrayList<>();
            for (Long sealId : List.of(others, 999_999_999L, deleted)) {
                MvcResult result = decide(approverA, id, "APPROVED", sealId);
                assertError(result, 400, "WORKFLOW_018");
                errors.add(tree(result).path("error"));
                assertUndecided(id);
            }
            assertThat(errors).allMatch(errors.get(0)::equals);
        }

        @Test
        void 本人の印鑑なら承認でき印鑑が記録される() throws Exception {
            long id = submitted(template(true, step(1, "ALL", approverA)));
            Long own = seal(approverA);
            JsonNode approved = data(ok(decide(approverA, id, "APPROVED", own)));
            assertThat(approved.path("status").asText()).isEqualTo("APPROVED");
            assertThat(approved.path("steps").path(0).path("approvers").path(0).path("sealId").asLong()).isEqualTo(own);
        }

        @Test
        void 押印必須でも却下には印鑑が要らない() throws Exception {
            long id = submitted(template(true, step(1, "ALL", approverA)));
            assertThat(data(ok(decide(approverA, id, "REJECTED", null))).path("status").asText()).isEqualTo("REJECTED");
        }

        @Test
        void 承認者でない人には印鑑の成否より先に403や404を返す() throws Exception {
            long id = submitted(template(true, step(1, "ALL", approverA)));
            assertError(decide(admin, id, "APPROVED", 999_999_999L), 403, "WORKFLOW_009");
            assertError(decide(outsider, id, "APPROVED", 999_999_999L), 404, "WORKFLOW_002");
        }

        private void assertUndecided(long id) throws Exception {
            em.flush();
            em.clear();
            JsonNode detail = detail(requester, id);
            assertThat(detail.path("status").asText()).isEqualTo("IN_PROGRESS");
            assertThat(detail.path("steps").path(0).path("approvers").path(0).path("decision").asText())
                    .isEqualTo("PENDING");
        }
    }

    // ═══════════════ AC-12: 権限 ═══════════════

    @Nested
    @DisplayName("AC-12 権限")
    class Authorization {

        @Test
        void 承認者でない管理者は403で部外者と運営は404で未認証は401() throws Exception {
            long id = submitted(template(false, step(1, "ALL", approverA)));
            assertError(decide(admin, id, "APPROVED", null), 403, "WORKFLOW_009");
            assertError(decide(outsider, id, "APPROVED", null), 404, "WORKFLOW_002");
            assertError(decide(systemAdmin, id, "APPROVED", null), 404, "WORKFLOW_002");
            assertStatus(decide(null, id, "APPROVED", null), 401);
        }

        @Test
        void テンプレートの作成と一覧は非メンバーと運営に403で未認証は401() throws Exception {
            Map<String, Object> body = templateBody(false, List.of(step(1, "ALL", approverA)));
            for (Long actor : List.of(outsider, systemAdmin)) {
                assertStatus(call(actor, json(post(templates()), body)), 403);
                assertStatus(call(actor, get(templates())), 403);
            }
            assertStatus(call(requester, json(post(templates()), body)), 403);
            assertStatus(call(null, json(post(templates()), body)), 401);
            assertStatus(call(null, get(templates())), 401);
        }

        @Test
        void 管理者でない人には承認者の在籍の成否を見せない() throws Exception {
            Map<String, Object> body = templateBody(false, List.of(step(1, "ALL", outsider)));
            assertStatus(call(requester, json(post(templates()), body)), 403);
            assertStatus(call(outsider, json(post(templates()), body)), 403);
        }
    }

    // ═══════════════ 申請の可視性 ═══════════════

    /** 申請を見られるのは申請者本人・承認者に指定された在籍者・管理者だけ（F05.6 §5「申請の可視性」）。 */
    @Nested
    @DisplayName("申請の可視性（申請者本人・承認者・管理者だけ）")
    class Visibility {

        private static final long MISSING_ID = 987_654_321L;

        private Long stranger;
        private Long deputy;

        /** チームと組織の両方に同じ顔ぶれを置く。outsider と systemAdmin はどちらにも居ない。 */
        @BeforeEach
        void joinBothScopes() {
            stranger = insertUser("wfflow-stranger@example.com", "無関", "係");
            deputy = insertUser("wfflow-deputy@example.com", "副管", "理者");
            joinTeam(stranger, teamId);
            joinTeam(deputy, teamId);
            MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", teamId, null);
            for (Long member : List.of(admin, requester, approverA, approverB, stranger, deputy)) {
                MembershipTestHelper.insertMembership(em, member, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            }
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", null, orgId);
            MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", null, orgId);
        }

        @ParameterizedTest
        @ValueSource(strings = {"teams", "organizations"})
        void 無関係の一般メンバーには存在しない番号と同じ404を返す(String scope) throws Exception {
            long id = submittedIn(scope, requester, step(1, "ALL", approverA), step(2, "ALL", approverB));
            long commentId = data(assertStatus(comment(requester, id), 201)).path("id").asLong();
            JsonNode missing = tree(assertStatus(call(stranger, get(url(scope) + "/" + MISSING_ID)), 404)).path("error");
            assertThat(missing.path("code").asText()).isEqualTo("WORKFLOW_002");

            List<MockHttpServletRequestBuilder> calls = List.of(
                    get(url(scope) + "/" + id),
                    get(flat(id) + "/comments"),
                    json(post(flat(id) + "/comments"), Map.of("body", "割り込み")),
                    json(put(flat(id) + "/comments/" + commentId), Map.of("body", "割り込み")),
                    delete(flat(id) + "/comments/" + commentId),
                    get(flat(id) + "/attachments"),
                    json(post(flat(id) + "/upload-url"), Map.of("contentType", "image/png", "fileSize", 1024)),
                    json(post(flat(id) + "/attachments"), Map.of("fileKey", "workflow-attachments/" + id + "/a.png",
                            "originalFilename", "a.png", "fileSize", 1024)),
                    delete(flat(id) + "/attachments/1"));
            for (MockHttpServletRequestBuilder call : calls) {
                JsonNode error = tree(assertStatus(call(stranger, call), 404)).path("error");
                assertThat(error.path("code")).isEqualTo(missing.path("code"));
                assertThat(error.path("message")).isEqualTo(missing.path("message"));
            }
            assertThat(data(ok(call(requester, get(flat(id) + "/comments"))))).hasSize(1);
        }

        @ParameterizedTest
        @ValueSource(strings = {"teams", "organizations"})
        void 無関係の一般メンバーの一覧と総件数に他人の申請が入らない(String scope) throws Exception {
            submittedIn(scope, requester, step(1, "ALL", approverA));
            draftIn(scope, requester, step(1, "ALL", approverA));
            assertPage(list(stranger, scope, 0, 20, null), 0, 0);
            long own = draftIn(scope, stranger, step(1, "ALL", approverA));
            assertPage(list(stranger, scope, 0, 20, null), 1, 1, own);
        }

        @ParameterizedTest
        @ValueSource(strings = {"teams", "organizations"})
        void 申請者本人は詳細と一覧とコメントと添付を見られる(String scope) throws Exception {
            long draft = draftIn(scope, requester, step(1, "ALL", approverA));
            long id = submittedIn(scope, requester, step(1, "ALL", approverA));
            assertSees(requester, scope, id);
            assertSees(requester, scope, draft);
            assertStatus(comment(requester, id), 201);
        }

        @ParameterizedTest
        @ValueSource(strings = {"teams", "organizations"})
        void 承認者はどの段でも判断の前後を問わず見られて承認できる(String scope) throws Exception {
            long id = submittedIn(scope, requester, step(1, "ALL", approverA), step(2, "ALL", approverB));
            assertSees(approverA, scope, id);
            assertSees(approverB, scope, id); // 自分の番の前
            ok(decide(approverA, id, "APPROVED", null));
            assertSees(approverA, scope, id); // 自分の判断の後
            assertStatus(comment(approverB, id), 201);
            assertThat(data(ok(decide(approverB, id, "APPROVED", null))).path("status").asText()).isEqualTo("APPROVED");
            assertSees(approverA, scope, id);
            assertSees(approverB, scope, id);
        }

        @ParameterizedTest
        @ValueSource(strings = {"teams", "organizations"})
        void 下書きは承認者になる予定の人にもまだ見えない(String scope) throws Exception {
            long id = draftIn(scope, requester, step(1, "ALL", approverA));
            assertHidden(approverA, scope, id);
            assertPage(list(approverA, scope, 0, 20, null), 0, 0);
        }

        @ParameterizedTest
        @ValueSource(strings = {"teams", "organizations"})
        void 管理者と副管理者は他人の申請も見られる(String scope) throws Exception {
            long draft = draftIn(scope, requester, step(1, "ALL", approverA));
            long id = submittedIn(scope, approverA, step(1, "ALL", approverB));
            for (Long manager : List.of(admin, deputy)) {
                assertSees(manager, scope, draft);
                assertSees(manager, scope, id);
                assertThat(list(manager, scope, 0, 20, null).path("meta").path("total").asInt()).isEqualTo(2);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"teams", "organizations"})
        void 離脱した承認者と部外者と所属しない運営には見えない(String scope) throws Exception {
            long id = submittedIn(scope, requester, step(1, "ALL", approverA), step(2, "ALL", approverB));
            ok(decide(approverA, id, "APPROVED", null));
            for (Long approver : List.of(approverA, approverB)) {
                sql("UPDATE memberships SET left_at = NOW() WHERE user_id = " + approver);
            }
            for (Long actor : List.of(approverA, approverB, outsider, systemAdmin)) {
                assertHidden(actor, scope, id);
                assertError(call(actor, get(url(scope))), 403, "COMMON_002");
            }
        }

        @Test
        void 非公開チームのサポーターは承認者の行があっても見えない() throws Exception {
            Long supporter = insertUser("wfflow-visibility-supporter@example.com", "応援", "者");
            MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
            long id = submittedIn("teams", requester, step(1, "ALL", supporter));
            assertSees(supporter, "teams", id);
            sql("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = " + teamId);
            assertHidden(supporter, "teams", id);
            assertError(call(supporter, get(url("teams"))), 403, "COMMON_002");
        }

        @ParameterizedTest
        @ValueSource(strings = {"teams", "organizations"})
        void 絞った後の件数でページングし作成日時の降順で重複なく並ぶ(String scope) throws Exception {
            List<Long> mine = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                // 自分の申請と、自分が2つの段で承認者の申請を混ぜ、間に見えない申請を挟む
                mine.add(i % 2 == 0
                        ? submittedIn(scope, requester, step(1, "ALL", approverA, approverB), step(2, "ALL", approverA))
                        : submittedIn(scope, approverA, step(1, "ALL", approverA)));
                submittedIn(scope, requester, step(1, "ALL", approverB));
            }
            long draft = draftIn(scope, approverA, step(1, "ALL", approverB));
            // 登録順と逆の作成日時にする。先頭の2件は同じ日時（番号の降順で決まる）
            for (int i = 0; i < 5; i++) {
                sql("UPDATE workflow_requests SET created_at = '2026-01-0" + (9 - Math.max(i, 1)) + " 00:00:00' WHERE id = "
                        + mine.get(i));
            }
            sql("UPDATE workflow_requests SET created_at = '2026-01-01 00:00:00' WHERE id = " + draft);

            assertPage(list(approverA, scope, 0, 3, null), 6, 2, mine.get(1), mine.get(0), mine.get(2));
            assertPage(list(approverA, scope, 1, 3, null), 6, 2, mine.get(3), mine.get(4), draft);
            assertPage(list(approverA, scope, 0, 3, "IN_PROGRESS"), 5, 2, mine.get(1), mine.get(0), mine.get(2));
            assertPage(list(approverA, scope, 1, 3, "IN_PROGRESS"), 5, 2, mine.get(3), mine.get(4));
            assertPage(list(approverA, scope, 0, 3, "DRAFT"), 1, 1, draft);
            assertPage(list(approverA, scope, 0, 3, "APPROVED"), 0, 0);
            assertThat(list(admin, scope, 0, 3, null).path("meta").path("total").asInt()).isEqualTo(11);
            assertThat(list(admin, scope, 0, 3, "IN_PROGRESS").path("meta").path("totalPages").asInt()).isEqualTo(4);
        }

        @ParameterizedTest
        @ValueSource(strings = {"teams", "organizations"})
        void 一覧の照会の本数は件数で増えない(String scope) throws Exception {
            submittedIn(scope, requester, step(1, "ALL", approverA));
            Map<Long, Integer> single = new LinkedHashMap<>();
            for (Long actor : List.of(requester, approverA, admin)) {
                list(actor, scope, 0, 20, null); // キャッシュの初期化を計測から除く
                single.put(actor, countStatements(() -> list(actor, scope, 0, 20, null)).size());
            }
            for (int i = 0; i < 4; i++) {
                submittedIn(scope, requester, step(1, "ALL", approverA));
            }
            for (Map.Entry<Long, Integer> entry : single.entrySet()) {
                Long actor = entry.getKey();
                assertThat(list(actor, scope, 0, 20, null).path("data")).hasSize(5);
                assertThat(countStatements(() -> list(actor, scope, 0, 20, null))).hasSize(entry.getValue());
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"teams", "organizations"})
        void システム起票の申請は管理者と承認者にだけ見える(String scope) throws Exception {
            long templateId = templateIn(scope, step(1, "ALL", approverA));
            long id = requestService.createRequest(scope, scopeId(scope), null,
                    new CreateWorkflowRequestRequest(templateId, "自動起票", null, null, null)).getId();
            requestService.submitRequest(scope, scopeId(scope), id);
            assertHidden(stranger, scope, id);
            assertHidden(requester, scope, id);
            assertPage(list(stranger, scope, 0, 20, null), 0, 0);
            for (Long actor : List.of(admin, deputy, approverA)) {
                assertSees(actor, scope, id);
            }
        }

        private void assertSees(Long actor, String scope, long id) throws Exception {
            assertThat(data(ok(call(actor, get(url(scope) + "/" + id)))).path("id").asLong()).isEqualTo(id);
            assertThat(ids(ok(call(actor, get(url(scope)))))).containsOnlyOnce(id);
            ok(call(actor, get(flat(id) + "/comments")));
            ok(call(actor, get(flat(id) + "/attachments")));
        }

        private void assertHidden(Long actor, String scope, long id) throws Exception {
            assertError(call(actor, get(url(scope) + "/" + id)), 404, "WORKFLOW_002");
            assertError(call(actor, get(flat(id) + "/comments")), 404, "WORKFLOW_002");
            assertError(call(actor, get(flat(id) + "/attachments")), 404, "WORKFLOW_002");
        }

        private void assertPage(JsonNode page, int total, int totalPages, Long... expectedIds) {
            List<Long> actual = new ArrayList<>();
            page.path("data").forEach(n -> actual.add(n.path("id").asLong()));
            assertThat(actual).containsExactly(expectedIds);
            assertThat(page.path("meta").path("total").asInt()).isEqualTo(total);
            assertThat(page.path("meta").path("totalPages").asInt()).isEqualTo(totalPages);
        }

        private JsonNode list(Long actor, String scope, int page, int size, String status) throws Exception {
            MockHttpServletRequestBuilder builder = get(url(scope)).param("page", "" + page).param("size", "" + size);
            return tree(ok(call(actor, status == null ? builder : builder.param("status", status))));
        }

        private MvcResult comment(Long actor, long id) throws Exception {
            return call(actor, json(post(flat(id) + "/comments"), Map.of("body", "コメント")));
        }

        @SafeVarargs
        private long templateIn(String scope, Map<String, Object>... steps) throws Exception {
            return data(assertStatus(call(admin, json(
                    post("/api/v1/" + scope + "/" + scopeId(scope) + "/workflow-templates"),
                    templateBody(false, List.of(steps)))), 201)).path("id").asLong();
        }

        @SafeVarargs
        private long draftIn(String scope, Long owner, Map<String, Object>... steps) throws Exception {
            return data(assertStatus(call(owner, json(post(url(scope)),
                    Map.of("templateId", templateIn(scope, steps), "title", "申請"))), 201)).path("id").asLong();
        }

        @SafeVarargs
        private long submittedIn(String scope, Long owner, Map<String, Object>... steps) throws Exception {
            long id = draftIn(scope, owner, steps);
            ok(call(owner, post(url(scope) + "/" + id + "/submit")));
            return id;
        }

        private String url(String scope) {
            return "/api/v1/" + scope + "/" + scopeId(scope) + "/workflow-requests";
        }

        private String flat(long id) {
            return "/api/v1/workflow-requests/" + id;
        }

        private Long scopeId(String scope) {
            return "teams".equals(scope) ? teamId : orgId;
        }
    }

    // ═══════════════ ヘルパー ═══════════════

    private String templates() {
        return "/api/v1/teams/" + teamId + "/workflow-templates";
    }

    private String requests() {
        return "/api/v1/teams/" + teamId + "/workflow-requests";
    }

    private static Map<String, Object> step(int order, String approvalType, Long... approvers) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("stepOrder", order);
        step.put("name", "段" + order);
        step.put("approvalType", approvalType);
        step.put("approverType", "USER");
        step.put("approverUserIds", Arrays.toString(approvers).replace(" ", ""));
        return step;
    }

    private static Map<String, Object> templateBody(boolean sealRequired, List<Map<String, Object>> steps) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "テンプレート");
        body.put("isSealRequired", sealRequired);
        body.put("version", 0);
        body.put("steps", steps);
        return body;
    }

    @SafeVarargs
    private long template(boolean sealRequired, Map<String, Object>... steps) throws Exception {
        return data(assertStatus(call(admin, json(post(templates()),
                templateBody(sealRequired, List.of(steps)))), 201)).path("id").asLong();
    }

    private long draft(long templateId) throws Exception {
        return data(assertStatus(call(requester, json(post(requests()),
                Map.of("templateId", templateId, "title", "申請"))), 201)).path("id").asLong();
    }

    private long submitted(long templateId) throws Exception {
        long id = draft(templateId);
        ok(submit(requester, id));
        return id;
    }

    private MvcResult submit(Long actor, long id) throws Exception {
        return call(actor, post(requests() + "/" + id + "/submit"));
    }

    private MvcResult decide(Long actor, long id, String decision, Long sealId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", decision);
        body.put("sealId", sealId);
        return call(actor, json(post("/api/v1/workflow-requests/" + id + "/decide"), body));
    }

    private JsonNode detail(Long actor, long id) throws Exception {
        return data(ok(call(actor, get(requests() + "/" + id))));
    }

    private Long seal(Long userId) {
        ElectronicSealEntity seal = ElectronicSealEntity.builder().userId(userId).variant(SealVariant.LAST_NAME)
                .displayText("承認").svgData("<svg/>").sealHash("0".repeat(64)).build();
        em.persist(seal);
        em.flush();
        return seal.getId();
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Object body) throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    /** actor が null なら未認証。前の要求の永続化コンテキストを持ち越さないよう、要求ごとに区切る。 */
    private MvcResult call(Long actor, MockHttpServletRequestBuilder builder) throws Exception {
        em.flush();
        em.clear();
        if (actor != null) {
            builder.header("Authorization", "Bearer " + authTokenService.issueAccessToken(actor,
                    roleClaimResolver.resolveRoles(actor), statusClaimResolver.isPendingParentalConsent(actor)));
        }
        return mockMvc.perform(builder).andReturn();
    }

    private static MvcResult assertStatus(MvcResult result, int expected) throws Exception {
        assertThat(result.getResponse().getStatus())
                .as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(expected);
        return result;
    }

    private static MvcResult ok(MvcResult result) throws Exception {
        return assertStatus(result, 200);
    }

    private void assertError(MvcResult result, int status, String code) throws Exception {
        assertStatus(result, status);
        assertThat(tree(result).path("error").path("code").asText()).isEqualTo(code);
    }

    private void assertFieldError(MvcResult result, String field) throws Exception {
        assertError(result, 400, "COMMON_001");
        assertThat(fieldErrors(result)).contains(field);
    }

    private void assertAnyFieldErrorStartsWith(MvcResult result, String prefix) throws Exception {
        assertError(result, 400, "COMMON_001");
        assertThat(fieldErrors(result)).anyMatch(f -> f.startsWith(prefix));
    }

    private List<String> fieldErrors(MvcResult result) throws Exception {
        List<String> fields = new ArrayList<>();
        tree(result).path("error").path("fieldErrors").forEach(e -> {
            assertThat(e.path("message").asText()).isNotBlank();
            fields.add(e.path("field").asText());
        });
        return fields;
    }

    private JsonNode tree(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode data(MvcResult result) throws Exception {
        return tree(result).path("data");
    }

    private List<Long> ids(MvcResult result) throws Exception {
        List<Long> ids = new ArrayList<>();
        data(result).forEach(n -> ids.add(n.path("id").asLong()));
        return ids;
    }

    private JsonNode find(MvcResult result, long id) throws Exception {
        for (JsonNode node : data(result)) {
            if (node.path("id").asLong() == id) {
                return node;
            }
        }
        throw new AssertionError("一覧に申請が無い: " + id);
    }

    @FunctionalInterface
    private interface Action {
        void run() throws Exception;
    }

    private List<String> countStatements(Action action) throws Exception {
        em.flush();
        em.clear();
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            action.run();
            return window.statements();
        }
    }

    private static long countMatching(List<String> statements, String fragment) {
        return statements.stream().filter(s -> s.contains(fragment)).count();
    }

    private void sql(String statement) {
        em.flush();
        em.createNativeQuery(statement).executeUpdate();
        em.clear();
    }

    private void joinTeam(Long userId, Long targetTeamId) {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, targetTeamId, RoleKind.MEMBER);
    }

    private void leaveTeam(Long userId) {
        sql("UPDATE memberships SET left_at = NOW() WHERE scope_type = 'TEAM' AND scope_id = " + teamId
                + " AND user_id = " + userId);
    }

    /** 退会の受付直後の状態（個人情報の消去＋論理削除）。在籍行は残る。 */
    private void withdrawUser(Long userId) {
        sql("UPDATE users SET display_name = '退会済みユーザー', deleted_at = NOW() WHERE id = " + userId);
    }

    private Long insertUser(String email, String lastName, String firstName) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        Long id = insertUserRow(emailColumns, email);
        // 氏名は暗号化列のため、エンティティ経由で保存する
        com.mannschaft.app.auth.entity.UserEntity user = em.find(com.mannschaft.app.auth.entity.UserEntity.class, id);
        em.detach(user);
        em.merge(user.toBuilder().lastName(lastName).firstName(firstName).build());
        em.flush();
        em.clear();
        return id;
    }

    private Long insertUserRow(MembershipTestHelper.UserEmailColumns emailColumns, String email) {
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, "
                        + "status, is_searchable, handle_searchable, contact_approval_required, online_visibility, "
                        + "dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted, "
                        + "follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:email, :emailLookup, 'WFFLOW', 'テスト', 'WFFLOW テスト', 'ACTIVE', 1, 1, 1, "
                        + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name, String visibility) {
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:name, :visibility, 1, 0, 0, "
                        + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).setParameter("visibility", visibility).executeUpdate();
        return lastInsertId();
    }

    private Long insertOrganization(String name) {
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) VALUES (:name, 'OTHER', 'PUBLIC', "
                        + "'NONE', 1, 0, CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        return lastInsertId();
    }

    private Long lastInsertId() {
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }
}
