package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BlogPostScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final String BEFORE = "既存記事";
    private static final String AFTER = "New-Article";
    private static final String ORIGINAL_BODY = "もとの本文";
    private static final String NEW_BODY = "保存する本文";
    private static final String ORIGINAL_SLUG = "old-article";
    private static final String NEW_SLUG = "new-article";

    @Autowired private UserRepository users;
    @Autowired private BlogPostRepository posts;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private enum Route {
        BLOG("/api/v1/blog/posts"),
        ME("/api/v1/users/me/blog/posts");

        private final String path;

        Route(String path) {
            this.path = path;
        }
    }

    private enum Write {
        CREATE("insert into blog_posts ", 201),
        UPDATE("insert into blog_post_revisions ", 200),
        DELETE("update blog_posts ", 204);

        private final String sqlPrefix;
        private final int status;

        Write(String sqlPrefix, int status) {
            this.sqlPrefix = sqlPrefix;
            this.status = status;
        }

        boolean matches(String sql) {
            return sql.stripLeading().startsWith(sqlPrefix);
        }
    }

    private record Case(ScopeLifecycleKind kind, Route route, Write write) {
    }

    private static Stream<Case> cases() {
        return Arrays.stream(ScopeLifecycleKind.values()).flatMap(kind ->
                Arrays.stream(Route.values()).flatMap(route ->
                        Arrays.stream(Write.values()).map(write -> new Case(kind, route, write))));
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("親削除の確定が先なら認可済みのブログ記事とリビジョンを書き込まない")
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
                    deletion.executeWithoutResult(status -> deleteScope(fixture));
                }
            })) {
                response = perform(fixture);
            }
            assertThat(intercepted).as("記事書き込みの認可後、業務DMLの前に親を削除した").isTrue();
            assertThat(deletedScopes(fixture)).isEqualTo(1L);
            boolean create = testCase.write() == Write.CREATE;
            assertThat(response.getStatus()).isEqualTo(create ? 403 : 404);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo(create ? "COMMON_002" : "CMS_001");
            assertSaved(fixture, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("ブログ記事の書き込みが先なら親削除は共通行で保存確定を待つ")
    void writeFirst(Case testCase) throws Exception {
        var fixture = createFixture(testCase);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    testCase.write()::matches, () -> perform(fixture), () -> deleteScope(fixture));
            assertThat(response.getStatus()).isEqualTo(testCase.write().status);
            assertThat(deletedScopes(fixture)).isEqualTo(1L);
            assertSaved(fixture, true);
        } finally {
            cleanup(fixture);
        }
    }

    private Fixture createFixture(Case testCase) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            boolean team = testCase.kind() == ScopeLifecycleKind.TEAM;
            String slug = "blog-race-" + UUID.randomUUID().toString().substring(0, 18);
            Long scopeId = team ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long actorId = users.saveAndFlush(UserEntity.builder().email(slug + "@example.com")
                    .lastName("記事").firstName("管理者").displayName("記事管理者").status(UserEntity.UserStatus.ACTIVE)
                    .locale("ja").timezone("Asia/Tokyo").isSearchable(false).build()).getId();
            MembershipTestHelper.insertMembership(em, actorId,
                    com.mannschaft.app.membership.domain.ScopeType.valueOf(testCase.kind().name()), scopeId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, actorId, "ADMIN", team ? scopeId : null, team ? null : scopeId);
            BlogPostEntity article = testCase.write() == Write.CREATE ? null : posts.saveAndFlush(BlogPostEntity.builder()
                    .teamId(team ? scopeId : null).organizationId(team ? null : scopeId).authorId(actorId)
                    .title(BEFORE).body(ORIGINAL_BODY).slug(ORIGINAL_SLUG).visibility(Visibility.MEMBERS_ONLY)
                    .status(PostStatus.PUBLISHED).publishedAt(LocalDateTime.now().minusDays(1)).build());
            return new Fixture(testCase, scopeId, slug, actorId, article == null ? null : article.getId(),
                    article == null ? null : article.getVersion());
        });
    }

    private MockHttpServletResponse perform(Fixture fixture) {
        try {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(fixture.actorId().toString(), null, List.of()));
            var testCase = fixture.testCase();
            String base = testCase.route().path;
            MockHttpServletRequestBuilder request = switch (testCase.write()) {
                case CREATE -> json(post(base), Map.of(
                        fixture.team() ? "teamId" : "organizationId", fixture.slug(),
                        "title", AFTER, "body", NEW_BODY));
                case UPDATE -> json(put(base + "/{id}", fixture.postId()), Map.of(
                        "title", AFTER, "body", NEW_BODY, "slug", NEW_SLUG, "version", fixture.version()));
                case DELETE -> delete(base + "/{id}", fixture.postId());
            };
            return mockMvc.perform(request).andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException("ブログ記事の HTTP 操作に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Map<String, Object> fields)
            throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsBytes(fields));
    }

    private void assertSaved(Fixture fixture, boolean saved) {
        if (fixture.testCase().write() == Write.CREATE) {
            assertThat(jdbc.queryForList("SELECT slug FROM blog_posts WHERE " + fixture.scopeColumn() + " = ?",
                    String.class, fixture.scopeId())).containsExactlyElementsOf(saved ? List.of(NEW_SLUG) : List.of());
            return;
        }
        Long id = fixture.postId();
        if (fixture.testCase().write() == Write.UPDATE) {
            var row = jdbc.queryForMap("SELECT title, body, slug, version, status FROM blog_posts WHERE id = ?", id);
            assertThat(row.get("title")).isEqualTo(saved ? AFTER : BEFORE);
            assertThat(row.get("body")).isEqualTo(saved ? NEW_BODY : ORIGINAL_BODY);
            assertThat(row.get("slug")).isEqualTo(saved ? NEW_SLUG : ORIGINAL_SLUG);
            assertThat(((Number) row.get("version")).intValue()).isEqualTo(fixture.version() + (saved ? 1 : 0));
            assertThat(row.get("status")).isEqualTo("PUBLISHED");
            assertThat(jdbc.queryForList("SELECT body FROM blog_post_revisions WHERE blog_post_id = ?",
                    String.class, id)).containsExactlyElementsOf(saved ? List.of(ORIGINAL_BODY) : List.of());
            return;
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM blog_posts WHERE id = ? AND deleted_at IS NOT NULL",
                Long.class, id)).isEqualTo(saved ? 1L : 0L);
    }

    private long deletedScopes(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.scopeTable()
                + " WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL", Long.class, fixture.scopeId(), fixture.slug());
    }

    private void deleteScope(Fixture fixture) {
        if (fixture.team()) {
            teams.deleteTeam(fixture.scopeId(), fixture.actorId());
        } else {
            organizations.deleteOrganization(fixture.scopeId(), fixture.actorId());
        }
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedScopes(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.scopeColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.scopeId(), fixture.testCase().kind().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.scopeTable() + " WHERE id = ? AND slug = ?",
                        Long.class, fixture.scopeId(), fixture.slug())).isEqualTo(1L);
                if (fixture.postId() != null) {
                    jdbc.update("DELETE FROM blog_post_revisions WHERE blog_post_id = ?", fixture.postId());
                }
                jdbc.update("DELETE FROM blog_posts WHERE " + fixture.scopeColumn() + " = ?", fixture.scopeId());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.scopeColumn() + " = ?",
                        fixture.actorId(), fixture.scopeId());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                        fixture.actorId(), fixture.testCase().kind().name(), fixture.scopeId());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.scopeColumn() + " = ?", fixture.scopeId());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.testCase().kind().name(), fixture.scopeId());
                jdbc.update("DELETE FROM " + fixture.scopeTable() + " WHERE id = ? AND slug = ?", fixture.scopeId(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.actorId());
            });
        }
    }

    private record Fixture(Case testCase, Long scopeId, String slug, Long actorId, Long postId, Integer version) {
        boolean team() {
            return testCase.kind() == ScopeLifecycleKind.TEAM;
        }

        String scopeTable() {
            return team() ? "teams" : "organizations";
        }

        String scopeColumn() {
            return team() ? "team_id" : "organization_id";
        }
    }
}
