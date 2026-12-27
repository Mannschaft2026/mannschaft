package com.mannschaft.app.forms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.forms.entity.FormSubmissionEntity;
import com.mannschaft.app.forms.entity.FormSubmissionValueEntity;
import com.mannschaft.app.forms.entity.FormTemplateEntity;
import com.mannschaft.app.forms.entity.FormTemplateFieldEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * フォーム提出の契約テスト（CMP-261226-0551）で使う準備データ・HTTP 呼び出し・DB の写し。
 *
 * <p>失敗時に「値・状態・提出数が変わっていない」ことは、ロールバック後の DB を読まないと分からない。
 * そのため準備データは commit し、{@link #delete} で自分が作った行だけを消す（{@code @Transactional} で包まない）。</p>
 *
 * <p>チームと組織は<b>同じ番号</b>（{@link #scopeId}）で作る。種別を見ずに番号だけで照合する欠陥を検出するため。</p>
 */
final class FormSubmissionTestData {

    /** 画面が使う URL の種別（{@code teams} / {@code organizations}）。DB にも同じ文字列が保存される。 */
    enum Scope {
        TEAM("teams", ScopeType.TEAM), ORGANIZATION("organizations", ScopeType.ORGANIZATION);

        final String path;
        final ScopeType type;

        Scope(String path, ScopeType type) {
            this.path = path;
            this.type = type;
        }

        Scope other() {
            return this == TEAM ? ORGANIZATION : TEAM;
        }
    }

    /** HTTP 応答の要約。 */
    record Res(int status, String code, JsonNode data, String body) {
        /** 失敗の検査用（「409 FORM_007」の形）。 */
        String error() {
            return status + " " + code;
        }
    }

    private final EntityManager em;
    private final TransactionTemplate tx;
    private final MockMvc mvc;
    private final ObjectMapper mapper;

    /** チームと組織で共通の番号。 */
    Long scopeId;
    /** 別のチーム・別の組織の番号（{@link #owner} はどちらにも在籍する）。 */
    Long otherTeamId;
    Long otherOrgId;
    /** 提出者。4つのスコープすべてに一般メンバーとして在籍する。 */
    Long owner;
    /** 同じチーム・組織の別の一般メンバー。 */
    Long member;
    Long admin;
    Long deputy;
    /** どこにも在籍しない利用者。 */
    Long outsider;
    /** SYSTEM_ADMIN で、チーム・組織には一般メンバーとして在籍する。 */
    Long systemAdminMember;
    /** SYSTEM_ADMIN で、どこにも在籍しない。 */
    Long systemAdminOutsider;

    private final List<Long> teams = new ArrayList<>();
    private final List<Long> organizations = new ArrayList<>();
    private final List<Long> users = new ArrayList<>();
    private final List<Long> templates = new ArrayList<>();

    FormSubmissionTestData(EntityManager em, PlatformTransactionManager txManager, MockMvc mvc, ObjectMapper mapper) {
        this.em = em;
        this.tx = new TransactionTemplate(txManager);
        this.mvc = mvc;
        this.mapper = mapper;
    }

    // ── 準備 ─────────────────────────────────────────────

    void create() {
        inTx(() -> {
            scopeId = insertTeamAndOrganizationWithSameId();
            otherTeamId = insertTeam();
            otherOrgId = insertOrganization();
            long base = 8_400_000_000L + ThreadLocalRandom.current().nextLong(9_000_000L) * 20;
            owner = insertUser(base);
            member = insertUser(base + 1);
            admin = insertUser(base + 2);
            deputy = insertUser(base + 3);
            outsider = insertUser(base + 4);
            systemAdminMember = insertUser(base + 5);
            systemAdminOutsider = insertUser(base + 6);
            for (Scope scope : Scope.values()) {
                for (Long id : List.of(owner, member, admin, deputy, systemAdminMember)) {
                    MembershipTestHelper.insertMembership(em, id, scope.type, scopeId, RoleKind.MEMBER);
                }
            }
            MembershipTestHelper.insertMembership(em, owner, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, owner, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", scopeId, null);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", null, scopeId);
            MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", scopeId, null);
            MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", null, scopeId);
            MembershipTestHelper.insertUserRole(em, systemAdminMember, "SYSTEM_ADMIN", null, null);
            MembershipTestHelper.insertUserRole(em, systemAdminOutsider, "SYSTEM_ADMIN", null, null);
            return null;
        });
    }

    /** 自分が作った行だけを消す。 */
    void delete() {
        inTx(() -> {
            if (!templates.isEmpty()) {
                exec("DELETE FROM form_submission_values WHERE submission_id IN "
                        + "(SELECT id FROM form_submissions WHERE template_id IN (:ids))", templates);
                exec("DELETE FROM form_submissions WHERE template_id IN (:ids)", templates);
                exec("DELETE FROM form_template_fields WHERE template_id IN (:ids)", templates);
                exec("DELETE FROM form_templates WHERE id IN (:ids)", templates);
            }
            if (!users.isEmpty()) {
                exec("DELETE FROM user_roles WHERE user_id IN (:ids)", users);
                exec("DELETE FROM memberships WHERE user_id IN (:ids)", users);
                exec("DELETE FROM users WHERE id IN (:ids)", users);
            }
            if (!teams.isEmpty()) {
                exec("DELETE FROM teams WHERE id IN (:ids)", teams);
            }
            if (!organizations.isEmpty()) {
                exec("DELETE FROM organizations WHERE id IN (:ids)", organizations);
            }
            return null;
        });
    }

    /** 公開中のテンプレートを作る。{@code custom} で上限・締切・承認の有無などを変える。 */
    Long template(Scope scope, UnaryOperator<FormTemplateEntity.FormTemplateEntityBuilder<?, ?>> custom,
                  FormTemplateFieldEntity.FormTemplateFieldEntityBuilder<?, ?>... fields) {
        return template(scope.path, scopeId, custom, fields);
    }

    Long template(String scopeType, Long id, UnaryOperator<FormTemplateEntity.FormTemplateEntityBuilder<?, ?>> custom,
                  FormTemplateFieldEntity.FormTemplateFieldEntityBuilder<?, ?>... fields) {
        return inTx(() -> {
            FormTemplateEntity entity = custom.apply(FormTemplateEntity.builder().scopeType(scopeType).scopeId(id)
                    .name("提出契約テンプレート").status(FormStatus.PUBLISHED).createdBy(admin)).build();
            em.persist(entity);
            int order = 0;
            for (var field : fields) {
                em.persist(field.templateId(entity.getId()).sortOrder(order++).build());
            }
            templates.add(entity.getId());
            return entity.getId();
        });
    }

    static FormTemplateFieldEntity.FormTemplateFieldEntityBuilder<?, ?> field(
            String key, FormFieldType type, boolean required) {
        return FormTemplateFieldEntity.builder().fieldKey(key).fieldLabel(key).fieldType(type).isRequired(required);
    }

    /** {@link #owner} の提出を直接作る（{@code tournamentRequirementId} が非 null なら大会の提出）。 */
    Long submission(Scope scope, Long templateId, SubmissionStatus status,
                    FormSubmissionValueEntity.FormSubmissionValueEntityBuilder<?, ?>... values) {
        return submission(scope.path, templateId, owner, status, null, values);
    }

    Long submission(String scopeType, Long templateId, Long submitter, SubmissionStatus status, UUID requirementId,
                    FormSubmissionValueEntity.FormSubmissionValueEntityBuilder<?, ?>... values) {
        return inTx(() -> {
            FormSubmissionEntity entity = FormSubmissionEntity.builder().templateId(templateId).scopeType(scopeType)
                    .scopeId(scopeId).submittedBy(submitter).status(status)
                    .tournamentSubmissionRequirementId(requirementId).build();
            em.persist(entity);
            for (var value : values) {
                em.persist(value.submissionId(entity.getId()).build());
            }
            return entity.getId();
        });
    }

    static FormSubmissionValueEntity.FormSubmissionValueEntityBuilder<?, ?> stored(String key, FormFieldType type) {
        return FormSubmissionValueEntity.builder().fieldKey(key).fieldType(type);
    }

    static FormSubmissionValueEntity.FormSubmissionValueEntityBuilder<?, ?> storedText(String key, String text) {
        return stored(key, FormFieldType.TEXT).textValue(text);
    }

    void updateTemplate(Long templateId, String assignment) {
        inTx(() -> em.createNativeQuery("UPDATE form_templates SET " + assignment + " WHERE id = :id")
                .setParameter("id", templateId).executeUpdate());
    }

    /** {@link #owner} を対象スコープから退会させる。 */
    void leave(Scope scope) {
        inTx(() -> em.createNativeQuery("UPDATE memberships SET left_at = NOW() "
                        + "WHERE user_id = :u AND scope_type = :t AND scope_id = :s")
                .setParameter("u", owner).setParameter("t", scope.type.name()).setParameter("s", scopeId)
                .executeUpdate());
    }

    // ── HTTP ────────────────────────────────────────────

    Res call(HttpMethod method, Long userId, String path, Object body) {
        try {
            var builder = request(method, "/api/v1" + path).with(user(String.valueOf(userId)));
            if (body != null) {
                builder.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
            }
            var response = mvc.perform(builder).andReturn().getResponse();
            String text = response.getContentAsString(StandardCharsets.UTF_8);
            JsonNode json = text.isBlank() ? mapper.createObjectNode() : mapper.readTree(text);
            JsonNode code = json.path("error").path("code");
            return new Res(response.getStatus(), code.isMissingNode() ? null : code.asText(), json.path("data"), text);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    String submissionsPath(String scopeType, Long id) {
        return "/" + scopeType + "/" + id + "/form-submissions";
    }

    Res createSubmission(Scope scope, Long templateId, boolean submitNow, List<Map<String, Object>> values) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("templateId", templateId);
        body.put("submitImmediately", submitNow);
        body.put("values", values);
        return call(HttpMethod.POST, owner, submissionsPath(scope.path, scopeId), body);
    }

    Res put(Scope scope, Long submissionId, boolean submitNow, List<Map<String, Object>> values) {
        return call(HttpMethod.PUT, owner, submissionsPath(scope.path, scopeId) + "/" + submissionId,
                putBody(submitNow, values));
    }

    Res submit(Scope scope, Long submissionId) {
        return call(HttpMethod.POST, owner, submissionsPath(scope.path, scopeId) + "/" + submissionId + "/submit", null);
    }

    static Map<String, Object> putBody(boolean submitNow, List<Map<String, Object>> values) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("submitImmediately", submitNow);
        body.put("values", values);
        return body;
    }

    static Map<String, Object> text(String key, String value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("fieldKey", key);
        map.put("fieldType", "TEXT");
        map.put("textValue", value);
        return map;
    }

    // ── DB の写し ─────────────────────────────────────────

    /**
     * テンプレートの提出数と、ぶら下がる全提出（論理削除を含む）の状態・版・値を読み直して1つの文字列にする。
     * 操作の前後で等しければ「値・状態・提出数とも変わらない」。
     */
    String dump(Long templateId) {
        return inTx(() -> {
            em.clear();
            List<?> submissions = em.createNativeQuery("SELECT id, status, scope_type, scope_id, version, "
                            + "submission_count_for_user, deleted_at IS NOT NULL FROM form_submissions "
                            + "WHERE template_id = :id ORDER BY id")
                    .setParameter("id", templateId).getResultList();
            List<?> values = em.createNativeQuery("SELECT v.id, v.submission_id, v.field_key, v.field_type, v.text_value, "
                            + "v.number_value, v.date_value, v.file_key FROM form_submission_values v "
                            + "JOIN form_submissions s ON s.id = v.submission_id WHERE s.template_id = :id ORDER BY v.id")
                    .setParameter("id", templateId).getResultList();
            return "submissionCount=" + submissionCount(templateId) + " submissions=" + rows(submissions)
                    + " values=" + rows(values);
        });
    }

    int submissionCount(Long templateId) {
        return inTx(() -> ((Number) em.createNativeQuery("SELECT submission_count FROM form_templates WHERE id = :id")
                .setParameter("id", templateId).getSingleResult()).intValue());
    }

    /** テンプレートの提出の状態（作成順。論理削除を除く）。 */
    List<String> statuses(Long templateId) {
        return inTx(() -> {
            List<?> rows = em.createNativeQuery("SELECT status FROM form_submissions "
                            + "WHERE template_id = :id AND deleted_at IS NULL ORDER BY id")
                    .setParameter("id", templateId).getResultList();
            return rows.stream().map(String::valueOf).toList();
        });
    }

    String status(Long submissionId) {
        return inTx(() -> String.valueOf(em.createNativeQuery("SELECT status FROM form_submissions WHERE id = :id")
                .setParameter("id", submissionId).getSingleResult()));
    }

    /** 保存されている値（{@code key=textValue} の並び）。 */
    List<String> texts(Long submissionId) {
        return inTx(() -> {
            List<?> rows = em.createNativeQuery("SELECT CONCAT(field_key, '=', COALESCE(text_value, 'NULL')) "
                            + "FROM form_submission_values WHERE submission_id = :id ORDER BY field_key")
                    .setParameter("id", submissionId).getResultList();
            return rows.stream().map(String::valueOf).toList();
        });
    }

    boolean deleted(Long submissionId) {
        return inTx(() -> ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM form_submissions WHERE id = :id AND deleted_at IS NOT NULL")
                .setParameter("id", submissionId).getSingleResult()).intValue() == 1);
    }

    <T> T inTx(Supplier<T> action) {
        return tx.execute(status -> action.get());
    }

    // ── 内部 ─────────────────────────────────────────────

    private static String rows(List<?> rows) {
        return rows.stream().map(row -> Arrays.toString((Object[]) row)).toList().toString();
    }

    private void exec(String sql, List<Long> ids) {
        em.createNativeQuery(sql).setParameter("ids", ids).executeUpdate();
    }

    private Long insertUser(long id) {
        MembershipTestHelper.insertActiveUser(em, id);
        users.add(id);
        return id;
    }

    private Long insertTeam() {
        String unique = suffix();
        Long id = TeamOrgFixtureHelper.insertTeam(em, "提出契約チーム" + unique, "fmst-" + unique);
        teams.add(id);
        return id;
    }

    private Long insertOrganization() {
        String unique = suffix();
        Long id = TeamOrgFixtureHelper.insertOrganization(em, "提出契約組織" + unique, "fmso-" + unique);
        organizations.add(id);
        return id;
    }

    /**
     * 同じ番号のチームと組織を作る。先に両方を自動採番し、遅れている側に大きい方の番号を明示して足す
     * （遅れている側ではまだ一度も使われていない番号なので、他の行や番号をキーにしたキャッシュと衝突しない）。
     */
    private Long insertTeamAndOrganizationWithSameId() {
        Long team = insertTeam();
        Long organization = insertOrganization();
        String unique = suffix();
        if (team > organization) {
            em.createNativeQuery("INSERT INTO organizations (id, name, org_type, visibility, hierarchy_visibility, "
                            + "supporter_enabled, version, slug, created_at, updated_at) "
                            + "VALUES (:id, :name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                    .setParameter("id", team).setParameter("name", "提出契約組織" + unique)
                    .setParameter("slug", "fmso-" + unique).executeUpdate();
            organizations.add(team);
            return team;
        }
        if (organization > team) {
            em.createNativeQuery("INSERT INTO teams (id, name, visibility, supporter_enabled, version, member_count, "
                            + "slug, created_at, updated_at) VALUES (:id, :name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                    .setParameter("id", organization).setParameter("name", "提出契約チーム" + unique)
                    .setParameter("slug", "fmst-" + unique).executeUpdate();
            teams.add(organization);
        }
        return organization;
    }

    private static String suffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
