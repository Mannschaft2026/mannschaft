package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class AnnouncementFeedScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    @Autowired private UserRepository users;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private enum Operation {
        CREATE(HttpMethod.POST, "insert into", 201),
        PIN(HttpMethod.PATCH, "update", 200),
        DELETE(HttpMethod.DELETE, "delete from", 204);

        private final HttpMethod method;
        private final String statement;
        private final int status;

        Operation(HttpMethod method, String statement, int status) {
            this.method = method;
            this.statement = statement;
            this.status = status;
        }

        boolean matches(String sql) {
            return sql.toLowerCase(Locale.ROOT).stripLeading().startsWith(statement + " announcement_feeds ");
        }
    }

    static Stream<Arguments> operations() {
        return Stream.of(ScopeLifecycleKind.values())
                .flatMap(scope -> Stream.of(Operation.values()).map(operation -> Arguments.of(scope, operation)));
    }

    @ParameterizedTest
    @MethodSource("operations")
    @DisplayName("お知らせの書き込みの認可後に親削除が先行すると保存しない")
    void deletionFirst(ScopeLifecycleKind kind, Operation operation) throws Exception {
        Fixture fixture = seed(kind, operation);
        try {
            var deleted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                if ((operation.matches(sql)
                        || sql.toLowerCase(Locale.ROOT).stripLeading().startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(transactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                response = mutate(fixture, operation);
            }
            assertThat(deleted).as("お知らせの書き込み直前に親スコープを論理削除した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo(operation == Operation.CREATE ? "ANNOUNCE_006" : "ANNOUNCE_001");
            assertState(fixture, operation, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("operations")
    @DisplayName("お知らせの書き込みが先行すると親削除は共通行で待つ")
    void writeFirst(ScopeLifecycleKind kind, Operation operation) throws Exception {
        Fixture fixture = seed(kind, operation);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    operation::matches, () -> mutate(fixture, operation), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(operation.status);
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertState(fixture, operation, true);
        } finally {
            cleanup(fixture);
        }
    }

    private MockHttpServletResponse mutate(Fixture fixture, Operation operation) {
        String scopePath = fixture.kind() == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        String base = "/api/v1/" + scopePath + "/" + fixture.parentId() + "/announcements";
        String path = switch (operation) {
            case CREATE -> base;
            case PIN -> base + "/" + fixture.feedId() + "/pin";
            case DELETE -> base + "/" + fixture.feedId();
        };
        Map<String, ?> body = switch (operation) {
            case CREATE -> Map.of("sourceType", "BLOG_POST", "sourceId", fixture.blogId());
            case PIN -> Map.of("pinned", true);
            case DELETE -> Map.of();
        };
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(fixture.admin().toString(), null, List.of()));
        try {
            var httpRequest = request(operation.method, path).servletPath(path);
            if (!body.isEmpty()) {
                httpRequest.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsBytes(body));
            }
            return mvc.perform(httpRequest).andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private Fixture seed(ScopeLifecycleKind kind, Operation operation) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "ann-feed-race-" + UUID.randomUUID().toString().substring(0, 12);
            boolean team = kind == ScopeLifecycleKind.TEAM;
            Long parent = team ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long admin = createUser(slug + "-admin@example.com");
            MembershipTestHelper.insertMembership(em, admin, ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team ? parent : null, team ? null : parent);

            var scope = AnnouncementScopeType.valueOf(kind.name());
            if (operation == Operation.CREATE) {
                Long blogId = WithdrawnAuthorFixtures.blog(em, team ? parent : null, team ? null : parent,
                        admin, Visibility.PUBLIC).getId();
                return new Fixture(kind, parent, slug, blogId, null, admin);
            }
            var feed = WithdrawnAuthorFixtures.feed(em, scope, parent, admin, AnnouncementVisibility.PUBLIC, admin);
            return new Fixture(kind, parent, slug, feed.getSourceId(), feed.getId(), admin);
        });
    }

    private Long createUser(String email) {
        return users.saveAndFlush(UserEntity.builder().email(email).lastName("イベント").firstName("試験")
                .displayName("お知らせ競合試験").status(UserEntity.UserStatus.ACTIVE).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private void assertState(Fixture fixture, Operation operation, boolean wrote) {
        List<Boolean> pinned = jdbc.query("""
                SELECT is_pinned FROM announcement_feeds
                WHERE scope_type = ? AND scope_id = ? AND source_id = ?
                """, (row, index) -> row.getBoolean(1), fixture.kind().name(), fixture.parentId(), fixture.blogId());
        List<Boolean> expected = switch (operation) {
            case CREATE -> wrote ? List.of(false) : List.of();
            case PIN -> List.of(wrote);
            case DELETE -> wrote ? List.of() : List.of(false);
        };
        assertThat(pinned).containsExactlyElementsOf(expected);
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.kind() == ScopeLifecycleKind.TEAM) {
            teams.deleteTeam(fixture.parentId(), fixture.admin());
        } else {
            organizations.deleteOrganization(fixture.parentId(), fixture.admin());
        }
    }

    private long deletedParents(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                        + " WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL",
                Long.class, fixture.parentId(), fixture.slug());
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.parentId(), fixture.kind().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("DELETE FROM announcement_feeds WHERE scope_type = ? AND scope_id = ? AND source_id = ?",
                        fixture.kind().name(), fixture.parentId(), fixture.blogId());
                jdbc.update("DELETE FROM blog_posts WHERE id = ?", fixture.blogId());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                        fixture.admin(), fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        fixture.admin(), fixture.parentId());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parentId());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.parentId(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.admin());
            });
        }
    }

    private record Fixture(ScopeLifecycleKind kind, Long parentId, String slug, Long blogId, Long feedId, Long admin) {
        String parentTable() {
            return kind == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String parentColumn() {
            return kind == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }
    }
}
