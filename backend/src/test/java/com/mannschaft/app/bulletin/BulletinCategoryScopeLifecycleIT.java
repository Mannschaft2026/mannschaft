package com.mannschaft.app.bulletin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.bulletin.entity.BulletinCategoryEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinCategoryRepository;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BulletinCategoryScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final String SCOPED = "/api/v1/{scopeType}/{slug}/bulletin/categories";
    private static final String GLOBAL = "/api/v1/bulletin/categories";
    private static final String BEFORE = "更新前";
    private static final String AFTER = "更新後";

    @Autowired private UserRepository users;
    @Autowired private BulletinCategoryRepository categories;
    @Autowired private BulletinThreadRepository threads;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private enum Write {
        CREATE("insert into bulletin_categories ", 201),
        UPDATE("update bulletin_categories ", 200),
        DELETE("update bulletin_threads ", 200);

        private final String sqlPrefix;
        private final int successStatus;

        Write(String sqlPrefix, int successStatus) {
            this.sqlPrefix = sqlPrefix;
            this.successStatus = successStatus;
        }

        boolean matches(String sql) {
            return sql.stripLeading().startsWith(sqlPrefix);
        }
    }

    private record Case(ScopeLifecycleKind kind, Write write, boolean global) {
    }

    private static Stream<Case> cases() {
        return Arrays.stream(ScopeLifecycleKind.values()).flatMap(kind ->
                Arrays.stream(Write.values()).flatMap(write ->
                        Stream.of(new Case(kind, write, false), new Case(kind, write, true))));
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("親削除の確定が先なら認可済みのカテゴリ書き込みを拒否する")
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
            assertThat(intercepted).as("書き込み認可の後、業務DMLの前に親を削除した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1L);
            assertThat(response.getStatus()).isEqualTo(403);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo("COMMON_002");
            assertSaved(fixture, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("カテゴリ書き込みが先なら親削除は共通行で保存確定を待つ")
    void writeFirst(Case testCase) throws Exception {
        var fixture = createFixture(testCase);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    testCase.write()::matches, () -> perform(fixture), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(testCase.write().successStatus);
            assertThat(deletedParents(fixture)).isEqualTo(1L);
            assertSaved(fixture, true);
        } finally {
            cleanup(fixture);
        }
    }

    private Fixture createFixture(Case testCase) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            ScopeLifecycleKind kind = testCase.kind();
            ScopeType type = ScopeType.valueOf(kind.name());
            String slug = "bul-cat-" + UUID.randomUUID().toString().substring(0, 18);
            boolean team = kind == ScopeLifecycleKind.TEAM;
            Long parentId = team ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long userId = users.saveAndFlush(UserEntity.builder()
                    .email(slug + "@example.com").lastName("掲示板").firstName("管理者").displayName("掲示板管理者")
                    .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo")
                    .build()).getId();
            MembershipTestHelper.insertMembership(em, userId,
                    com.mannschaft.app.membership.domain.ScopeType.valueOf(kind.name()), parentId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, userId, "ADMIN", team ? parentId : null, team ? null : parentId);
            Long categoryId = testCase.write() == Write.CREATE ? null : categories.saveAndFlush(BulletinCategoryEntity.builder()
                    .scopeType(type).scopeId(parentId).name(BEFORE).postMinRole("MEMBER").createdBy(userId).build()).getId();
            Long threadId = testCase.write() == Write.DELETE ? threads.saveAndFlush(BulletinThreadEntity.builder()
                    .scopeType(type).scopeId(parentId).categoryId(categoryId).authorId(userId)
                    .title("分類済みスレッド").body("本文").build()).getId() : null;
            return new Fixture(testCase, parentId, slug, userId, categoryId, threadId);
        });
    }

    private MockHttpServletResponse perform(Fixture fixture) {
        try {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(fixture.userId().toString(), null, List.of()));
            var request = fixture.testCase().global() ? globalRequest(fixture) : scopedRequest(fixture);
            return mockMvc.perform(request).andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException("掲示板カテゴリの HTTP 操作に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private MockHttpServletRequestBuilder scopedRequest(Fixture fixture) throws Exception {
        String path = fixture.kind() == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        return switch (fixture.testCase().write()) {
            case CREATE -> json(post(SCOPED, path, fixture.slug()), Map.of("name", AFTER));
            case UPDATE -> json(put(SCOPED + "/{id}", path, fixture.slug(), fixture.categoryId()), Map.of("name", AFTER));
            case DELETE -> delete(SCOPED + "/{id}", path, fixture.slug(), fixture.categoryId());
        };
    }

    private MockHttpServletRequestBuilder globalRequest(Fixture fixture) throws Exception {
        return switch (fixture.testCase().write()) {
            case CREATE -> json(post(GLOBAL), Map.of("name", AFTER,
                    "scopeType", fixture.kind().name(), "scopeId", fixture.parentId()));
            case UPDATE -> json(put(GLOBAL + "/{id}", fixture.categoryId()), Map.of("name", AFTER));
            case DELETE -> delete(GLOBAL + "/{id}", fixture.categoryId());
        };
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Map<String, Object> fields)
            throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsBytes(fields));
    }

    private void assertSaved(Fixture fixture, boolean saved) {
        var names = jdbc.queryForList("""
                SELECT name FROM bulletin_categories WHERE scope_type = ? AND scope_id = ? AND deleted_at IS NULL
                """, String.class, fixture.kind().name(), fixture.parentId());
        switch (fixture.testCase().write()) {
            case CREATE -> assertThat(names).containsExactlyElementsOf(saved ? List.of(AFTER) : List.of());
            case UPDATE -> assertThat(names).containsExactly(saved ? AFTER : BEFORE);
            case DELETE -> {
                assertThat(names).containsExactlyElementsOf(saved ? List.of() : List.of(BEFORE));
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bulletin_categories WHERE id = ? AND deleted_at IS NOT NULL",
                        Long.class, fixture.categoryId())).isEqualTo(saved ? 1L : 0L);
                assertThat(jdbc.queryForObject("SELECT category_id FROM bulletin_threads WHERE id = ? AND deleted_at IS NULL",
                        Long.class, fixture.threadId())).isEqualTo(saved ? null : fixture.categoryId());
            }
        }
    }

    private long deletedParents(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                + " WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL",
                Long.class, fixture.parentId(), fixture.slug());
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.kind() == ScopeLifecycleKind.TEAM) {
            teams.deleteTeam(fixture.parentId(), fixture.userId());
        } else {
            organizations.deleteOrganization(fixture.parentId(), fixture.userId());
        }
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
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                        + " WHERE id = ? AND slug = ?", Long.class, fixture.parentId(), fixture.slug())).isEqualTo(1L);
                if (fixture.threadId() != null) {
                    jdbc.update("DELETE FROM bulletin_threads WHERE id = ?", fixture.threadId());
                }
                jdbc.update("DELETE FROM bulletin_categories WHERE scope_type = ? AND scope_id = ?",
                        fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        fixture.userId(), fixture.parentId());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                        fixture.userId(), fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parentId());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.parentId(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.userId());
            });
        }
    }

    private record Fixture(Case testCase, Long parentId, String slug, Long userId, Long categoryId, Long threadId) {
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
