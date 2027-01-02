package com.mannschaft.app.bulletin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamService;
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
import org.springframework.mock.web.MockMultipartFile;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BulletinThreadScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final String GLOBAL = "/api/v1/bulletin/threads";
    private static final String SCOPED = "/api/v1/{scopeType}/{scopeId}/bulletin/threads";
    private static final String BEFORE = "掲示板の元の本文";
    private static final String AFTER = "掲示板の書き込み本文";

    @Autowired private BulletinThreadRepository threads;
    @Autowired private UserRepository users;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private enum Write {
        CREATE_SCOPED(true), CREATE_JSON(true), CREATE_MULTIPART(true), UPDATE_SCOPED(false), UPDATE_GLOBAL(false);

        private final boolean create;

        Write(boolean create) {
            this.create = create;
        }

        boolean matches(String sql) {
            return sql.stripLeading().startsWith(create ? "insert into bulletin_threads " : "update bulletin_threads ");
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
    @DisplayName("親削除の確定が先なら掲示板への認可済み書き込みを拒否する")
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
            assertThat(response.getStatus()).isEqualTo(testCase.write().create ? 403 : 404);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo(testCase.write().create ? "COMMON_002" : "BULLETIN_002");
            assertThat(bodies(fixture)).containsExactlyElementsOf(testCase.write().create ? List.of() : List.of(BEFORE));
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("掲示板の書き込みが先なら親削除は同じ共通行で保存確定を待つ")
    void writeFirst(Case testCase) throws Exception {
        var fixture = createFixture(testCase);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    testCase.write()::matches, () -> perform(fixture), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(testCase.write().create ? 201 : 200);
            assertThat(deletedParents(fixture)).isEqualTo(1L);
            assertThat(bodies(fixture)).containsExactly(AFTER);
        } finally {
            cleanup(fixture);
        }
    }

    private Fixture createFixture(Case testCase) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "bulletin-race-" + UUID.randomUUID().toString().substring(0, 16);
            ScopeLifecycleKind kind = testCase.kind();
            boolean team = kind == ScopeLifecycleKind.TEAM;
            Long parent = team ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long user = users.saveAndFlush(UserEntity.builder()
                    .email(slug + "@example.com").lastName("掲示板").firstName("投稿者")
                    .displayName("掲示板投稿者").status(UserEntity.UserStatus.ACTIVE)
                    .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build()).getId();
            MembershipTestHelper.insertMembership(em, user,
                    com.mannschaft.app.membership.domain.ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            Long thread = testCase.write().create ? null : threads.saveAndFlush(BulletinThreadEntity.builder()
                    .scopeType(ScopeType.valueOf(kind.name())).scopeId(parent).authorId(user)
                    .title(slug).body(BEFORE).build()).getId();
            return new Fixture(testCase, parent, slug, user, thread);
        });
    }

    private MockHttpServletResponse perform(Fixture fixture) {
        try {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(fixture.user().toString(), null, List.of()));
            var fields = Map.of("title", fixture.slug(), "body", AFTER);
            var globalFields = Map.of("title", fixture.slug(), "body", AFTER,
                    "scopeId", fixture.slug(), "scopeType", fixture.kind().name());
            String scopePath = fixture.kind() == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
            MockHttpServletRequestBuilder request = switch (fixture.testCase().write()) {
                case CREATE_SCOPED -> post(SCOPED, scopePath, fixture.slug()).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(fields));
                case CREATE_JSON -> post(GLOBAL).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(globalFields));
                case CREATE_MULTIPART -> multipart(GLOBAL).file(new MockMultipartFile(
                        "data", "data.json", MediaType.APPLICATION_JSON_VALUE,
                        objectMapper.writeValueAsBytes(globalFields)));
                case UPDATE_SCOPED -> put(SCOPED + "/{threadId}", scopePath, fixture.slug(), fixture.thread())
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(fields));
                case UPDATE_GLOBAL -> put(GLOBAL + "/{threadId}", fixture.thread())
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(fields));
            };
            return mockMvc.perform(request).andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException("掲示板スレッドの HTTP 操作に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private List<String> bodies(Fixture fixture) {
        return jdbc.queryForList("SELECT body FROM bulletin_threads WHERE scope_type = ? AND scope_id = ? AND title = ?",
                String.class, fixture.kind().name(), fixture.parent(), fixture.slug());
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
                jdbc.update("DELETE FROM bulletin_threads WHERE scope_type = ? AND scope_id = ? AND title = ?",
                        fixture.kind().name(), fixture.parent(), fixture.slug());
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

    private record Fixture(Case testCase, Long parent, String slug, Long user, Long thread) {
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
