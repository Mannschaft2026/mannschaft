package com.mannschaft.app.survey;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.entity.SurveyQuestionEntity;
import com.mannschaft.app.survey.repository.SurveyQuestionRepository;
import com.mannschaft.app.survey.repository.SurveyRepository;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** 実認可・アンケート保存・親削除を独立した MySQL トランザクションで競合させる。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class SurveyScopeLifecycleContractIT extends AbstractMySqlIntegrationTest {

    private static final String ORIGINAL_TITLE = "Survey before write";
    private static final String UPDATED_TITLE = "Survey after write";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private UserRepository users;
    @Autowired private SurveyRepository surveys;
    @Autowired private SurveyQuestionRepository questions;
    // 掲示板リスナーの別トランザクションは本試験の対象外。アンケート・認可・親削除は実Beanを使う。
    @PersistenceContext private EntityManager em;

    private enum Operation {
        CREATE(HttpMethod.POST, "", "insert into surveys ", 201),
        UPDATE(HttpMethod.PATCH, "", "update surveys ", 200),
        PUBLISH(HttpMethod.POST, "/publish", "update surveys ", 200),
        CLOSE(HttpMethod.POST, "/close", "update surveys ", 200),
        DELETE(HttpMethod.DELETE, "", "update surveys ", 204);

        private final HttpMethod method;
        private final String endpoint;
        private final String dml;
        private final int status;

        Operation(HttpMethod method, String endpoint, String dml, int status) {
            this.method = method;
            this.endpoint = endpoint;
            this.dml = dml;
            this.status = status;
        }

        boolean matches(String sql) {
            return sql.stripLeading().startsWith(dml);
        }
    }

    static Stream<Arguments> scopesAndOperations() {
        return Stream.of(ScopeLifecycleKind.values())
                .flatMap(scope -> Stream.of(Operation.values()).map(operation -> Arguments.of(scope, operation)));
    }

    @ParameterizedTest
    @MethodSource("scopesAndOperations")
    @DisplayName("認可後に親削除が先行するとアンケートを変更しない")
    void deletionFirst(ScopeLifecycleKind scope, Operation operation) throws Exception {
        Fixture fixture = seed(scope, operation);
        try {
            AtomicBoolean deleted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((operation.matches(normalized) || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    TransactionTemplate deletion = new TransactionTemplate(transactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                response = mutate(fixture, operation);
            }
            assertThat(deleted).as("アンケートの書き込み直前に親削除を確定した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(objectMapper.readTree(new String(response.getContentAsByteArray(), StandardCharsets.UTF_8))
                    .path("error").path("code").asText()).isEqualTo("SURVEY_001");
            assertSurveyState(fixture, operation, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("scopesAndOperations")
    @DisplayName("アンケートの変更が先行すると親削除は同じ共通ロックで確定を待つ")
    void writeFirst(ScopeLifecycleKind scope, Operation operation) throws Exception {
        Fixture fixture = seed(scope, operation);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    operation::matches, () -> mutate(fixture, operation), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(operation.status);
            assertSurveyState(fixture, operation, true);
            assertThat(deletedParents(fixture)).isEqualTo(1);
        } finally {
            cleanup(fixture);
        }
    }

    private MockHttpServletResponse mutate(Fixture fixture, Operation operation) {
        String base = "/api/v1/" + fixture.parentTable() + "/" + fixture.slug() + "/surveys";
        String path = operation == Operation.CREATE ? base : base + "/" + fixture.surveyId() + operation.endpoint;
        var request = request(operation.method, path).with(user(fixture.admin().toString()));
        if (operation == Operation.CREATE) {
            request.contentType(MediaType.APPLICATION_JSON).content("""
                    {"title":"Survey after write","isAnonymous":false,"allowMultipleSubmissions":false,
                     "resultsVisibility":"AFTER_RESPONSE","distributionMode":"TARGETED"}
                    """);
        } else if (operation == Operation.UPDATE) {
            request.contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"" + UPDATED_TITLE + "\"}");
        }
        try {
            return mvc.perform(request).andReturn().getResponse();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Fixture seed(ScopeLifecycleKind scope, Operation operation) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "survey-race-" + UUID.randomUUID().toString().substring(0, 16);
            Long id;
            if (scope == ScopeLifecycleKind.TEAM) {
                id = TeamOrgFixtureHelper.insertTeam(em, slug, slug);
            } else {
                OrganizationEntity organization = OrganizationEntity.builder().name(slug).slug(slug)
                        .orgType(OrganizationEntity.OrgType.OTHER)
                        .visibility(OrganizationEntity.Visibility.PUBLIC)
                        .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                        .supporterEnabled(true).lifecycleStatus(OrganizationEntity.LifecycleStatus.ACTIVE).build();
                em.persist(organization);
                id = organization.getId();
            }
            Long admin = createUser(slug + "@example.com");
            boolean team = scope == ScopeLifecycleKind.TEAM;
            MembershipTestHelper.insertMembership(em, admin, ScopeType.valueOf(scope.name()), id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team ? id : null, team ? null : id);
            Long surveyId = null;
            if (operation != Operation.CREATE) {
                SurveyEntity survey = surveys.saveAndFlush(SurveyEntity.builder()
                        .scopeType(scope.name()).scopeId(id).title(ORIGINAL_TITLE).createdBy(admin)
                        .distributionMode(DistributionMode.TARGETED)
                        .status(operation == Operation.CLOSE ? SurveyStatus.PUBLISHED : SurveyStatus.DRAFT)
                        .build());
                surveyId = survey.getId();
                if (operation == Operation.PUBLISH) {
                    questions.saveAndFlush(SurveyQuestionEntity.builder().surveyId(surveyId)
                            .questionType(QuestionType.FREE_TEXT).questionText("Answer").build());
                }
            }
            return new Fixture(scope, id, slug, admin, surveyId);
        });
    }

    private Long createUser(String email) {
        return users.saveAndFlush(UserEntity.builder().email(email).lastName("アンケート").firstName("試験")
                .displayName("アンケート試験").status(UserEntity.UserStatus.ACTIVE)
                .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private void assertSurveyState(Fixture fixture, Operation operation, boolean wrote) {
        if (operation == Operation.CREATE) {
            assertThat(jdbc.queryForList("SELECT title FROM surveys WHERE scope_type = ? AND scope_id = ?",
                    String.class, fixture.scope().name(), fixture.id()))
                    .containsExactlyElementsOf(wrote ? java.util.List.of(UPDATED_TITLE) : java.util.List.of());
            return;
        }
        var saved = jdbc.queryForMap("SELECT title, status, deleted_at FROM surveys WHERE id = ?", fixture.surveyId());
        String status = switch (operation) {
            case PUBLISH -> wrote ? "PUBLISHED" : "DRAFT";
            case CLOSE -> wrote ? "CLOSED" : "PUBLISHED";
            default -> "DRAFT";
        };
        assertThat(saved).containsEntry("title", operation == Operation.UPDATE && wrote ? UPDATED_TITLE : ORIGINAL_TITLE)
                .containsEntry("status", status);
        assertThat(saved.get("deleted_at") != null).isEqualTo(operation == Operation.DELETE && wrote);
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.team()) {
            teams.deleteTeam(fixture.id(), fixture.admin());
        } else {
            organizations.deleteOrganization(fixture.id(), fixture.admin());
        }
    }

    private long deletedParents(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                        + " WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL",
                Long.class, fixture.id(), fixture.slug());
    }

    private void cleanup(Fixture fixture) {
        try {
            if (fixture.surveyId() == null && jdbc.queryForObject(
                    "SELECT COUNT(*) FROM surveys WHERE scope_type = ? AND scope_id = ?",
                    Long.class, fixture.scope().name(), fixture.id()) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                        SELECT COUNT(*) FROM bulletin_threads b JOIN surveys s ON b.source_id = s.id
                        WHERE b.source_type = 'SURVEY' AND s.scope_type = ? AND s.scope_id = ?
                        """, Long.class, fixture.scope().name(), fixture.id())).isEqualTo(1L));
            }
            if (deletedParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.id(), fixture.scope().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("""
                        DELETE FROM bulletin_threads WHERE source_type = 'SURVEY'
                        AND source_id IN (SELECT id FROM surveys WHERE scope_type = ? AND scope_id = ?)
                        """, fixture.scope().name(), fixture.id());
                jdbc.update("DELETE FROM survey_questions WHERE survey_id IN "
                                + "(SELECT id FROM surveys WHERE scope_type = ? AND scope_id = ?)",
                        fixture.scope().name(), fixture.id());
                jdbc.update("DELETE FROM surveys WHERE scope_type = ? AND scope_id = ?", fixture.scope().name(), fixture.id());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        fixture.admin(), fixture.id());
                jdbc.update("DELETE FROM memberships WHERE scope_type = ? AND scope_id = ? AND user_id = ?",
                        fixture.scope().name(), fixture.id(), fixture.admin());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.id());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.scope().name(), fixture.id());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.id(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.admin());
            });
        }
    }

    private record Fixture(ScopeLifecycleKind scope, Long id, String slug, Long admin, Long surveyId) {
        boolean team() {
            return scope == ScopeLifecycleKind.TEAM;
        }

        String parentTable() {
            return team() ? "teams" : "organizations";
        }

        String parentColumn() {
            return team() ? "team_id" : "organization_id";
        }
    }
}
