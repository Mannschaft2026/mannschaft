package com.mannschaft.app.forms;

import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class FormTemplateScopeLifecycleIT extends FormContractITSupport {

    private static final long ADMIN = 926122731L;
    private static final String BEFORE = "もとのテンプレート";
    private static final String AFTER = "保存するテンプレート";
    private static final Map<String, Object> BODY = Map.of("name", AFTER, "fields",
            List.of(Map.of("fieldKey", "changed", "fieldLabel", "変更後の項目", "fieldType", "TEXT")));

    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;

    private Boolean featureBefore;

    @BeforeEach
    void enableFeature() {
        featureBefore = featureFlagRepository.findByFlagKey(CLOSURE_KEY)
                .map(FeatureFlagEntity::getIsEnabled).orElse(null);
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, CLOSURE_KEY);
    }

    @AfterEach
    void restoreFeature() {
        if (featureBefore == null) {
            jdbc.update("DELETE FROM feature_flags WHERE flag_key = ?", CLOSURE_KEY);
        } else {
            jdbc.update("UPDATE feature_flags SET is_enabled = ? WHERE flag_key = ?", featureBefore, CLOSURE_KEY);
        }
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    private enum Write {
        CREATE("insert into form_templates ", 201),
        UPDATE("update form_templates ", 200),
        PUBLISH("update form_templates ", 200),
        CLOSE("update form_templates ", 200),
        DUPLICATE("insert into form_templates ", 201),
        DELETE("update form_templates ", 204);

        private final String dml;
        private final int status;

        Write(String dml, int status) {
            this.dml = dml;
            this.status = status;
        }

        boolean matches(String sql) {
            String normalized = sql.stripLeading();
            return normalized.startsWith(dml) || (this == UPDATE
                    && (normalized.startsWith("delete from form_template_fields ")
                            || normalized.startsWith("insert into form_template_fields ")));
        }
    }

    private record Case(Scope scope, Write write) {
    }

    private static Stream<Case> cases() {
        return Arrays.stream(Scope.values()).flatMap(scope ->
                Arrays.stream(Write.values()).map(write -> new Case(scope, write)));
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("親削除の確定が先なら認可済みのテンプレート操作を保存しない")
    void deletionFirst(Case testCase) {
        var fixture = createFixture(testCase);
        try {
            var intercepted = new AtomicBoolean();
            Reply response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.stripLeading().toLowerCase(Locale.ROOT);
                if ((normalized.startsWith("insert into scope_lifecycle_locks")
                        || testCase.write().matches(normalized)) && intercepted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(transactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                response = perform(fixture);
            }
            assertThat(intercepted).as("認可後・業務DML前に親を削除した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1L);
            assertRejected(response, 403, "COMMON_002");
            assertSaved(fixture, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("テンプレート操作が先なら親削除は共通行で保存確定を待つ")
    void writeFirst(Case testCase) throws Exception {
        var fixture = createFixture(testCase);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    testCase.write()::matches, () -> perform(fixture), () -> deleteParent(fixture));
            assertThat(response.status()).as("応答 %s", response.body()).isEqualTo(testCase.write().status);
            assertThat(deletedParents(fixture)).isEqualTo(1L);
            assertSaved(fixture, true);
        } finally {
            cleanup(fixture);
        }
    }

    private Fixture createFixture(Case testCase) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            Scope scope = testCase.scope();
            Long parentId = insertScope(scope, "フォーム競合");
            MembershipTestHelper.insertActiveUser(em, ADMIN);
            joinAsAdmin(scope, parentId, ADMIN);
            Long templateId = null;
            if (testCase.write() != Write.CREATE) {
                FormStatus initialStatus = testCase.write() == Write.CLOSE ? FormStatus.PUBLISHED : FormStatus.DRAFT;
                templateId = saveTemplate(scope, parentId, BEFORE, initialStatus, builder -> builder.createdBy(ADMIN));
                saveField(templateId, "original", FormFieldType.TEXT, null, 0);
            }
            return new Fixture(testCase, parentId, templateId);
        });
    }

    private Reply perform(Fixture fixture) {
        try {
            String base = "/api/v1/" + fixture.scope().path + "/" + fixture.parentId() + "/form-templates";
            String target = base + "/" + fixture.templateId();
            MockHttpServletRequestBuilder request = switch (fixture.testCase().write()) {
                case CREATE -> json(post(base), BODY);
                case UPDATE -> json(put(target), BODY);
                case PUBLISH -> post(target + "/publish");
                case CLOSE -> post(target + "/close");
                case DUPLICATE -> post(target + "/duplicate");
                case DELETE -> delete(target);
            };
            return send(ADMIN, request);
        } catch (Exception failure) {
            throw new IllegalStateException("フォームテンプレートの HTTP 操作に失敗", failure);
        }
    }

    private void assertSaved(Fixture fixture, boolean saved) {
        var write = fixture.testCase().write();
        List<String> names = jdbc.queryForList("""
                SELECT name FROM form_templates WHERE scope_type = ? AND scope_id = ?
                ORDER BY id
                """, String.class, fixture.scope().path, fixture.parentId());
        switch (write) {
            case CREATE -> {
                assertThat(names).containsExactlyElementsOf(saved ? List.of(AFTER) : List.of());
                assertThat(scopeFieldKeys(fixture)).containsExactlyElementsOf(saved ? List.of("changed") : List.of());
            }
            case UPDATE -> {
                assertThat(names).containsExactly(saved ? AFTER : BEFORE);
                assertThat(scopeFieldKeys(fixture)).containsExactly(saved ? "changed" : "original");
            }
            case DUPLICATE -> {
                assertThat(names).containsExactlyElementsOf(saved ? List.of(BEFORE, BEFORE + " (コピー)") : List.of(BEFORE));
                assertThat(scopeFieldKeys(fixture))
                        .containsExactlyElementsOf(saved ? List.of("original", "original") : List.of("original"));
            }
            case PUBLISH -> assertThat(jdbc.queryForObject("SELECT status FROM form_templates WHERE id = ?",
                    String.class, fixture.templateId())).isEqualTo(saved ? "PUBLISHED" : "DRAFT");
            case CLOSE -> assertThat(jdbc.queryForObject("SELECT status FROM form_templates WHERE id = ?",
                    String.class, fixture.templateId())).isEqualTo(saved ? "CLOSED" : "PUBLISHED");
            case DELETE -> assertThat(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM form_templates WHERE id = ? AND deleted_at IS NOT NULL",
                    Long.class, fixture.templateId())).isEqualTo(saved ? 1L : 0L);
        }
    }

    private List<String> scopeFieldKeys(Fixture fixture) {
        return jdbc.queryForList("""
                SELECT f.field_key FROM form_template_fields f JOIN form_templates t ON t.id = f.template_id
                WHERE t.scope_type = ? AND t.scope_id = ? ORDER BY t.id, f.sort_order
                """, String.class, fixture.scope().path, fixture.parentId());
    }

    private long deletedParents(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.scope().path
                + " WHERE id = ? AND deleted_at IS NOT NULL", Long.class, fixture.parentId());
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.scope() == Scope.TEAM) {
            teams.deleteTeam(fixture.parentId(), ADMIN);
        } else {
            organizations.deleteOrganization(fixture.parentId(), ADMIN);
        }
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.parentId(), fixture.scope().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("DELETE FROM form_template_fields WHERE template_id IN "
                        + "(SELECT id FROM form_templates WHERE scope_type = ? AND scope_id = ?)",
                        fixture.scope().path, fixture.parentId());
                jdbc.update("DELETE FROM form_templates WHERE scope_type = ? AND scope_id = ?",
                        fixture.scope().path, fixture.parentId());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        ADMIN, fixture.parentId());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                        ADMIN, fixture.scope().name(), fixture.parentId());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parentId());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.scope().name(), fixture.parentId());
                jdbc.update("DELETE FROM " + fixture.scope().path + " WHERE id = ?", fixture.parentId());
                jdbc.update("DELETE FROM users WHERE id = ?", ADMIN);
            });
        }
    }

    private record Fixture(Case testCase, Long parentId, Long templateId) {
        Scope scope() {
            return testCase.scope();
        }

        String parentColumn() {
            return scope() == Scope.TEAM ? "team_id" : "organization_id";
        }
    }
}
