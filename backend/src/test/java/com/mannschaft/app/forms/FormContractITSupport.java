package com.mannschaft.app.forms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.forms.entity.FormSubmissionEntity;
import com.mannschaft.app.forms.entity.FormSubmissionValueEntity;
import com.mannschaft.app.forms.entity.FormTemplateEntity;
import com.mannschaft.app.forms.entity.FormTemplateFieldEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;

/**
 * フォーム（F05.7）の一覧・テンプレート系の契約テスト（CMP-261226-0551）の共通準備。
 *
 * <p>実 Security フィルタ・実 Controller・実 MySQL を通し、HTTP の応答と DB の再読込で検査する。
 * DB・認可・フォームの Bean はモックしない。</p>
 */
abstract class FormContractITSupport extends AbstractMySqlIntegrationTest {

    static final String CLOSURE_KEY = "FEATURE_EXTENDED_SCOPE_ENABLED";

    /** スコープ種別。URL の区分名は DB の scope_type にもそのまま入る。 */
    enum Scope {
        TEAM("teams", ScopeType.TEAM),
        ORGANIZATION("organizations", ScopeType.ORGANIZATION);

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

    @Autowired protected MockMvc mockMvc;
    @Autowired protected ObjectMapper objectMapper;
    @Autowired protected FeatureFlagRepository featureFlagRepository;
    @Autowired protected CacheManager cacheManager;
    @PersistenceContext protected EntityManager em;

    /** 外側のトランザクション内だけ閉鎖キーを開ける（ロールバック後に真値をキャッシュへ残さない）。 */
    protected void openFeatureInTestTransaction() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, CLOSURE_KEY);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                FeatureFlagTestSupport.clearFlagCaches(cacheManager);
            }
        });
    }

    // ── 準備データ ──

    protected Long insertScope(Scope scope, String label) {
        String nonce = Long.toUnsignedString(System.nanoTime(), Character.MAX_RADIX);
        return scope == Scope.TEAM
                ? TeamOrgFixtureHelper.insertTeam(em, label + nonce, "form-t-" + nonce)
                : TeamOrgFixtureHelper.insertOrganization(em, label + nonce, "form-o-" + nonce);
    }

    protected void join(Scope scope, Long scopeId, Long userId) {
        MembershipTestHelper.insertMembership(em, userId, scope.type, scopeId, RoleKind.MEMBER);
    }

    protected void joinAsAdmin(Scope scope, Long scopeId, Long userId) {
        join(scope, scopeId, userId);
        MembershipTestHelper.insertUserRole(em, userId, "ADMIN",
                scope == Scope.TEAM ? scopeId : null, scope == Scope.ORGANIZATION ? scopeId : null);
    }

    protected Long saveTemplate(Scope scope, Long scopeId, String name, FormStatus status) {
        return saveTemplate(scope, scopeId, name, status, builder -> { });
    }

    protected Long saveTemplate(Scope scope, Long scopeId, String name, FormStatus status,
                                Consumer<FormTemplateEntity.FormTemplateEntityBuilder<?, ?>> customizer) {
        FormTemplateEntity.FormTemplateEntityBuilder<?, ?> builder = FormTemplateEntity.builder()
                .scopeType(scope.path).scopeId(scopeId).name(name).status(status);
        customizer.accept(builder);
        FormTemplateEntity template = builder.build();
        em.persist(template);
        em.flush();
        return template.getId();
    }

    protected void saveField(Long templateId, String key, FormFieldType type, String optionsJson, int sortOrder) {
        em.persist(FormTemplateFieldEntity.builder()
                .templateId(templateId).fieldKey(key).fieldLabel("項目 " + key)
                .fieldType(type).optionsJson(optionsJson).sortOrder(sortOrder).build());
        em.flush();
    }

    protected Long saveSubmission(Scope scope, Long scopeId, Long templateId, Long userId, SubmissionStatus status) {
        FormSubmissionEntity submission = FormSubmissionEntity.builder()
                .templateId(templateId).scopeType(scope.path).scopeId(scopeId)
                .submittedBy(userId).status(status).build();
        em.persist(submission);
        em.flush();
        return submission.getId();
    }

    protected void saveTextValue(Long submissionId, String key, String text) {
        em.persist(FormSubmissionValueEntity.builder()
                .submissionId(submissionId).fieldKey(key).fieldType(FormFieldType.TEXT).textValue(text).build());
        em.flush();
    }

    protected void setTimes(Long submissionId, LocalDateTime createdAt, LocalDateTime updatedAt) {
        em.createNativeQuery("UPDATE form_submissions SET created_at = :c, updated_at = :u WHERE id = :id")
                .setParameter("c", createdAt).setParameter("u", updatedAt).setParameter("id", submissionId)
                .executeUpdate();
    }

    protected void softDelete(String table, Long id) {
        em.createNativeQuery("UPDATE " + table + " SET deleted_at = NOW(6) WHERE id = :id")
                .setParameter("id", id).executeUpdate();
    }

    // ── DB の再読込 ──

    /** 永続化コンテキストを捨ててから DB の1列を読む。 */
    protected Object templateColumn(Long templateId, String column) {
        em.clear();
        return em.createNativeQuery("SELECT " + column + " FROM form_templates WHERE id = :id")
                .setParameter("id", templateId).getSingleResult();
    }

    // ── HTTP ──

    /** 応答の状態と JSON。 */
    record Reply(int status, JsonNode body) {
        String errorCode() {
            return body.at("/error/code").asText();
        }

        List<String> errorFields() {
            return body.at("/error/fieldErrors").findValuesAsText("field");
        }

        List<Long> ids() {
            List<Long> ids = new ArrayList<>();
            body.at("/data").forEach(row -> ids.add(row.get("id").asLong()));
            return ids;
        }

        long total() {
            return body.at("/meta/total").asLong();
        }
    }

    protected Reply send(Long userId, MockHttpServletRequestBuilder request) throws Exception {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            em.flush();
            em.clear();
        }
        if (userId != null) {
            request.with(authentication(new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of())));
        }
        MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
        String json = response.getContentAsString(StandardCharsets.UTF_8);
        return new Reply(response.getStatus(), objectMapper.readTree(json.isEmpty() ? "{}" : json));
    }

    protected Reply sendOk(Long userId, MockHttpServletRequestBuilder request) throws Exception {
        Reply reply = send(userId, request);
        assertThat(reply.status()).as("応答 %s", reply.body()).isEqualTo(200);
        return reply;
    }

    protected MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    /** HTTP の状態とエラーコードの両方を検査する。 */
    protected static void assertRejected(Reply reply, int status, String code) {
        assertThat(reply.status() + " " + reply.errorCode())
                .as("状態とエラーコード（応答 %s）", reply.body()).isEqualTo(status + " " + code);
    }
}
