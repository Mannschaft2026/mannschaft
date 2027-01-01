package com.mannschaft.app.todo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.entity.ProjectMilestoneEntity;
import com.mannschaft.app.todo.repository.ProjectMilestoneRepository;
import com.mannschaft.app.todo.repository.ProjectRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ProjectScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final String PROJECTS = "/api/v1/{scope}/{slug}/projects";
    private static final String PROJECT = PROJECTS + "/{projectId}";
    private static final String MILESTONES = PROJECT + "/milestones";
    private static final String MILESTONE = MILESTONES + "/{milestoneId}";
    private static final String BEFORE = "変更前";
    private static final String AFTER = "変更後";

    @Autowired private UserRepository users;
    @Autowired private ProjectRepository projects;
    @Autowired private ProjectMilestoneRepository milestones;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private enum Write {
        CREATE_PROJECT("insert into projects ", 201),
        UPDATE_PROJECT("update projects ", 200),
        DELETE_PROJECT("update projects ", 204),
        COMPLETE_PROJECT("update projects ", 200),
        REOPEN_PROJECT("update projects ", 200),
        CREATE_MILESTONE("insert into project_milestones ", 201),
        UPDATE_MILESTONE("update project_milestones ", 200),
        DELETE_MILESTONE("delete from project_milestones ", 204),
        COMPLETE_MILESTONE("update project_milestones ", 200);

        private final String dml;
        private final int expectedStatus;

        Write(String dml, int expectedStatus) {
            this.dml = dml;
            this.expectedStatus = expectedStatus;
        }

        boolean matches(String sql) {
            return sql.stripLeading().startsWith(dml);
        }
    }

    private record Case(ScopeLifecycleKind kind, Write write) {
    }

    private static Stream<Case> cases() {
        return Arrays.stream(ScopeLifecycleKind.values())
                .flatMap(kind -> Arrays.stream(Write.values()).map(write -> new Case(kind, write)));
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("親削除の確定が先なら認可済みプロジェクト操作を拒否する")
    void deletionFirst(Case testCase) throws Exception {
        var fixture = createFixture(testCase);
        try {
            var intercepted = new AtomicBoolean();
            MockHttpServletResponse response;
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
            assertThat(intercepted).as("認可後の書き込み直前に親を削除した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1L);
            assertThat(response.getStatus()).isEqualTo(403);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo("COMMON_002");
            assertMutation(fixture, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("プロジェクト操作が先なら親削除は共通ロック行で確定を待つ")
    void writeFirst(Case testCase) throws Exception {
        var fixture = createFixture(testCase);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    testCase.write()::matches, () -> perform(fixture), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(testCase.write().expectedStatus);
            assertThat(deletedParents(fixture)).isEqualTo(1L);
            assertMutation(fixture, true);
        } finally {
            cleanup(fixture);
        }
    }

    private Fixture createFixture(Case testCase) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "project-" + UUID.randomUUID().toString().substring(0, 16);
            ScopeLifecycleKind kind = testCase.kind();
            Long parent = kind == ScopeLifecycleKind.TEAM ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long user = users.saveAndFlush(UserEntity.builder()
                    .email(slug + "@example.com").lastName("計画").firstName("担当者")
                    .displayName("計画担当者").status(UserEntity.UserStatus.ACTIVE)
                    .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build()).getId();
            MembershipTestHelper.insertMembership(em, user, ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, user, "ADMIN",
                    kind == ScopeLifecycleKind.TEAM ? parent : null,
                    kind == ScopeLifecycleKind.ORGANIZATION ? parent : null);
            Write write = testCase.write();
            Long project = write == Write.CREATE_PROJECT ? null : projects.saveAndFlush(ProjectEntity.builder()
                    .scopeType(TodoScopeType.valueOf(kind.name())).scopeId(parent).title(BEFORE).createdBy(user)
                    .status(write == Write.REOPEN_PROJECT ? ProjectStatus.COMPLETED : ProjectStatus.ACTIVE)
                    .build()).getId();
            Long milestone = switch (write) {
                case UPDATE_MILESTONE, DELETE_MILESTONE, COMPLETE_MILESTONE -> milestones.saveAndFlush(
                        ProjectMilestoneEntity.builder().projectId(project).title(BEFORE).build()).getId();
                default -> null;
            };
            return new Fixture(testCase, parent, slug, user, project, milestone);
        });
    }

    private MockHttpServletResponse perform(Fixture fixture) {
        try {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(fixture.user().toString(), null, List.of()));
            String path = fixture.kind() == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
            String slug = fixture.slug();
            Long project = fixture.project();
            Long milestone = fixture.milestone();
            MockHttpServletRequestBuilder request = switch (fixture.testCase().write()) {
                case CREATE_PROJECT -> json(post(PROJECTS, path, slug));
                case UPDATE_PROJECT -> json(put(PROJECT, path, slug, project));
                case DELETE_PROJECT -> delete(PROJECT, path, slug, project);
                case COMPLETE_PROJECT -> patch(PROJECT + "/complete", path, slug, project);
                case REOPEN_PROJECT -> patch(PROJECT + "/reopen", path, slug, project);
                case CREATE_MILESTONE -> json(post(MILESTONES, path, slug, project));
                case UPDATE_MILESTONE -> json(put(MILESTONE, path, slug, project, milestone));
                case DELETE_MILESTONE -> delete(MILESTONE, path, slug, project, milestone);
                case COMPLETE_MILESTONE -> patch(MILESTONE + "/complete", path, slug, project, milestone);
            };
            return mockMvc.perform(request).andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException("プロジェクトの HTTP 操作に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request) throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(Map.of("title", AFTER)));
    }

    private void assertMutation(Fixture fixture, boolean saved) {
        switch (fixture.testCase().write()) {
            case CREATE_PROJECT -> assertThat(jdbc.queryForList(
                    "SELECT title FROM projects WHERE scope_type = ? AND scope_id = ?",
                    String.class, fixture.kind().name(), fixture.parent()))
                    .containsExactlyElementsOf(saved ? List.of(AFTER) : List.of());
            case UPDATE_PROJECT -> assertThat(jdbc.queryForObject(
                    "SELECT title FROM projects WHERE id = ?", String.class, fixture.project()))
                    .isEqualTo(saved ? AFTER : BEFORE);
            case DELETE_PROJECT -> assertThat(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM projects WHERE id = ? AND deleted_at IS NOT NULL",
                    Long.class, fixture.project())).isEqualTo(saved ? 1L : 0L);
            case COMPLETE_PROJECT -> assertThat(jdbc.queryForObject(
                    "SELECT status FROM projects WHERE id = ?", String.class, fixture.project()))
                    .isEqualTo(saved ? "COMPLETED" : "ACTIVE");
            case REOPEN_PROJECT -> assertThat(jdbc.queryForObject(
                    "SELECT status FROM projects WHERE id = ?", String.class, fixture.project()))
                    .isEqualTo(saved ? "ACTIVE" : "COMPLETED");
            case CREATE_MILESTONE -> assertThat(jdbc.queryForList(
                    "SELECT title FROM project_milestones WHERE project_id = ?", String.class, fixture.project()))
                    .containsExactlyElementsOf(saved ? List.of(AFTER) : List.of());
            case UPDATE_MILESTONE -> assertThat(jdbc.queryForObject(
                    "SELECT title FROM project_milestones WHERE id = ?", String.class, fixture.milestone()))
                    .isEqualTo(saved ? AFTER : BEFORE);
            case DELETE_MILESTONE -> assertThat(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM project_milestones WHERE id = ?", Long.class, fixture.milestone()))
                    .isEqualTo(saved ? 0L : 1L);
            case COMPLETE_MILESTONE -> assertThat(jdbc.queryForObject(
                    "SELECT is_completed FROM project_milestones WHERE id = ?", Boolean.class, fixture.milestone()))
                    .isEqualTo(saved);
        }
    }

    private long deletedParents(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                + " WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL",
                Long.class, fixture.parent(), fixture.slug());
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.kind() == ScopeLifecycleKind.TEAM) {
            teams.deleteTeam(fixture.parent(), fixture.user());
        } else {
            organizations.deleteOrganization(fixture.parent(), fixture.user());
        }
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.parent(), fixture.kind().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                        + " WHERE id = ? AND slug = ?", Long.class, fixture.parent(), fixture.slug())).isEqualTo(1L);
                if (fixture.project() != null) {
                    jdbc.update("DELETE FROM project_milestones WHERE project_id = ?", fixture.project());
                }
                jdbc.update("DELETE FROM projects WHERE scope_type = ? AND scope_id = ?",
                        fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        fixture.user(), fixture.parent());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                        fixture.user(), fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parent());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.parent(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.user());
            });
        }
    }

    private record Fixture(Case testCase, Long parent, String slug, Long user, Long project, Long milestone) {
        ScopeLifecycleKind kind() {
            return testCase.kind();
        }

        String parentTable() {
            return kind() == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String parentColumn() {
            return kind() == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }
    }
}
