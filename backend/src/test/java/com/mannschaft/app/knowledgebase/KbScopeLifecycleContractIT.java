package com.mannschaft.app.knowledgebase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.knowledgebase.entity.KbPageEntity;
import com.mannschaft.app.knowledgebase.entity.KbPageFavoriteEntity;
import com.mannschaft.app.knowledgebase.entity.KbPagePinEntity;
import com.mannschaft.app.knowledgebase.entity.KbPageRevisionEntity;
import com.mannschaft.app.knowledgebase.repository.KbPageFavoriteRepository;
import com.mannschaft.app.knowledgebase.repository.KbPagePinRepository;
import com.mannschaft.app.knowledgebase.repository.KbPageRepository;
import com.mannschaft.app.knowledgebase.repository.KbPageRevisionRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.entity.OrganizationEntity;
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
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class KbScopeLifecycleContractIT extends AbstractMySqlIntegrationTest {

    private static final String FIRST_TITLE = "Current page";
    private static final String WRITTEN_TITLE = "Page from write";
    private static final String REVISION_TITLE = "Earlier revision";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private UserRepository users;
    @Autowired private KbPageRepository pages;
    @Autowired private KbPagePinRepository pins;
    @Autowired private KbPageRevisionRepository revisions;
    @Autowired private KbPageFavoriteRepository favorites;
    @PersistenceContext private EntityManager em;

    private enum Operation {
        CREATE(HttpMethod.POST, "", "insert into kb_pages ", 201),
        UPDATE(HttpMethod.PATCH, "", "update kb_pages ", 200),
        DELETE(HttpMethod.DELETE, "", "update kb_pages ", 204),
        MOVE(HttpMethod.PATCH, "/move", "update kb_pages ", 204),
        PUBLISH(HttpMethod.PATCH, "/publish", "update kb_pages ", 200),
        ARCHIVE(HttpMethod.PATCH, "/archive", "update kb_pages ", 200),
        PIN(HttpMethod.POST, "/pin", "insert into kb_page_pins ", 200),
        UNPIN(HttpMethod.DELETE, "/pin", "delete from kb_page_pins ", 204),
        RESTORE(HttpMethod.POST, "/restore", "insert into kb_page_revisions ", 200),
        FAVORITE(HttpMethod.POST, "/favorite", "insert into kb_page_favorites ", 200),
        UNFAVORITE(HttpMethod.DELETE, "/favorite", "delete from kb_page_favorites ", 204);

        private final HttpMethod method;
        private final String suffix;
        private final String dml;
        private final int status;

        Operation(HttpMethod method, String suffix, String dml, int status) {
            this.method = method;
            this.suffix = suffix;
            this.dml = dml;
            this.status = status;
        }

        boolean matches(String sql) {
            return sql.toLowerCase(Locale.ROOT).stripLeading().startsWith(dml);
        }
    }

    static Stream<Arguments> pageManagement() {
        return combinations(Operation.CREATE, Operation.UPDATE, Operation.DELETE, Operation.MOVE,
                Operation.PUBLISH, Operation.ARCHIVE, Operation.PIN, Operation.UNPIN);
    }

    static Stream<Arguments> revisionsAndFavorites() {
        return combinations(Operation.RESTORE, Operation.FAVORITE, Operation.UNFAVORITE);
    }

    private static Stream<Arguments> combinations(Operation... operations) {
        return Arrays.stream(ScopeLifecycleKind.values())
                .flatMap(scope -> Arrays.stream(operations).map(operation -> Arguments.of(scope, operation)));
    }

    @ParameterizedTest
    @MethodSource({"pageManagement", "revisionsAndFavorites"})
    @DisplayName("ナレッジベースで認可後に親削除が先行すると保存しない")
    void deletionFirst(ScopeLifecycleKind scope, Operation operation) throws Exception {
        Fixture fixture = seed(scope, operation);
        try {
            AtomicBoolean deleted = new AtomicBoolean();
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
            assertThat(deleted).as("ナレッジベースの書き込み直前に親削除が確定").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo("KB_001");
            assertState(fixture, operation, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource({"pageManagement", "revisionsAndFavorites"})
    @DisplayName("ナレッジベースの保存が先行すると削除は共通スコープ行のロックで待つ")
    void writeFirst(ScopeLifecycleKind scope, Operation operation) throws Exception {
        Fixture fixture = seed(scope, operation);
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
        String base = "/api/v1/" + fixture.parentTable() + "/" + fixture.id() + "/knowledge-base/pages";
        String path = operation == Operation.CREATE ? base : base + "/" + fixture.pageId();
        if (operation == Operation.RESTORE) {
            path += "/revisions/" + fixture.revisionId();
        }
        var request = request(operation.method, path + operation.suffix).with(user(fixture.admin().toString()));
        Map<String, ?> body = switch (operation) {
            case CREATE -> Map.of("title", WRITTEN_TITLE, "slug", "page-from-write");
            case UPDATE -> Map.of("title", WRITTEN_TITLE, "version", fixture.version());
            case MOVE -> Map.of("newParentId", fixture.moveParentId());
            default -> Map.of();
        };
        try {
            if (!body.isEmpty()) {
                request.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsBytes(body));
            }
            return mvc.perform(request).andReturn().getResponse();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Fixture seed(ScopeLifecycleKind scope, Operation operation) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "kb-race-" + UUID.randomUUID().toString().substring(0, 16);
            boolean team = scope == ScopeLifecycleKind.TEAM;
            Long id;
            if (team) {
                id = TeamOrgFixtureHelper.insertTeam(em, slug, slug);
            } else {
                OrganizationEntity org = OrganizationEntity.builder().name(slug).slug(slug)
                        .orgType(OrganizationEntity.OrgType.OTHER).visibility(OrganizationEntity.Visibility.PUBLIC)
                        .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                        .supporterEnabled(true).lifecycleStatus(OrganizationEntity.LifecycleStatus.ACTIVE).build();
                em.persist(org);
                em.flush();
                id = org.getId();
            }
            Long admin = users.saveAndFlush(UserEntity.builder().email(slug + "@example.com")
                    .lastName("ナレッジ").firstName("試験").displayName("ナレッジ試験")
                    .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo")
                    .build()).getId();
            MembershipTestHelper.insertMembership(em, admin, ScopeType.valueOf(scope.name()), id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team ? id : null, team ? null : id);
            if (operation == Operation.CREATE) {
                return new Fixture(scope, id, slug, admin, null, null, null, null);
            }

            PageStatus pageStatus = switch (operation) {
                case ARCHIVE, FAVORITE, UNFAVORITE -> PageStatus.PUBLISHED;
                default -> PageStatus.DRAFT;
            };
            KbPageEntity page = saveRootPage(scope, id, admin, FIRST_TITLE, "current-page", pageStatus);
            Long moveParentId = operation == Operation.MOVE
                    ? saveRootPage(scope, id, admin, "Move parent", "move-parent", PageStatus.DRAFT).getId() : null;
            Long revisionId = null;
            if (operation == Operation.UNPIN) {
                pins.saveAndFlush(KbPagePinEntity.builder().kbPageId(page.getId()).scopeType(scope.name())
                        .scopeId(id).sortOrder(0).pinnedBy(admin).build());
            }
            if (operation == Operation.RESTORE) {
                revisionId = revisions.saveAndFlush(KbPageRevisionEntity.builder().kbPageId(page.getId())
                        .revisionNumber(1).title(REVISION_TITLE).body("Earlier body").editorId(admin)
                        .createdAt(LocalDateTime.now()).build()).getId();
            }
            if (operation == Operation.UNFAVORITE) {
                favorites.saveAndFlush(KbPageFavoriteEntity.builder().kbPageId(page.getId()).userId(admin).build());
            }
            return new Fixture(scope, id, slug, admin, page.getId(), page.getVersion(), moveParentId, revisionId);
        });
    }

    private KbPageEntity saveRootPage(ScopeLifecycleKind scope, Long id, Long admin, String title, String slug,
                                      PageStatus status) {
        KbPageEntity page = pages.saveAndFlush(KbPageEntity.builder().scopeType(scope.name()).scopeId(id)
                .title(title).slug(slug).path("/0").status(status).createdBy(admin).build());
        page.updatePath("/" + page.getId());
        return pages.saveAndFlush(page);
    }

    private void assertState(Fixture fixture, Operation operation, boolean wrote) {
        switch (operation) {
            case CREATE -> {
                var titles = jdbc.queryForList("SELECT title FROM kb_pages WHERE scope_type = ? AND scope_id = ?",
                        String.class, fixture.scope().name(), fixture.id());
                if (wrote) {
                    assertThat(titles).containsExactly(WRITTEN_TITLE);
                } else {
                    assertThat(titles).isEmpty();
                }
            }
            case UPDATE -> assertThat(pageValue(fixture, "title", String.class))
                    .isEqualTo(wrote ? WRITTEN_TITLE : FIRST_TITLE);
            case DELETE -> assertThat(pageValue(fixture, "deleted_at", LocalDateTime.class) != null).isEqualTo(wrote);
            case MOVE -> {
                assertThat(pageValue(fixture, "parent_id", Long.class)).isEqualTo(wrote ? fixture.moveParentId() : null);
                assertThat(pageValue(fixture, "depth", Integer.class)).isEqualTo(wrote ? 1 : 0);
                String prefix = wrote ? "/" + fixture.moveParentId() : "";
                assertThat(pageValue(fixture, "path", String.class)).isEqualTo(prefix + "/" + fixture.pageId());
            }
            case PUBLISH -> assertThat(pageValue(fixture, "status", String.class))
                    .isEqualTo(wrote ? "PUBLISHED" : "DRAFT");
            case ARCHIVE -> assertThat(pageValue(fixture, "status", String.class))
                    .isEqualTo(wrote ? "ARCHIVED" : "PUBLISHED");
            case PIN, UNPIN -> assertThat(countChildren(fixture, "kb_page_pins"))
                    .isEqualTo(wrote == (operation == Operation.PIN) ? 1 : 0);
            case RESTORE -> {
                assertThat(pageValue(fixture, "title", String.class)).isEqualTo(wrote ? REVISION_TITLE : FIRST_TITLE);
                assertThat(countChildren(fixture, "kb_page_revisions")).isEqualTo(wrote ? 2 : 1);
            }
            case FAVORITE, UNFAVORITE -> assertThat(countChildren(fixture, "kb_page_favorites"))
                    .isEqualTo(wrote == (operation == Operation.FAVORITE) ? 1 : 0);
        }
    }

    private <T> T pageValue(Fixture fixture, String column, Class<T> type) {
        return jdbc.queryForObject("SELECT " + column + " FROM kb_pages WHERE id = ?", type, fixture.pageId());
    }

    private long countChildren(Fixture fixture, String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE kb_page_id = ?", Long.class, fixture.pageId());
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
            if (deletedParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.id(), fixture.scope().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                for (String child : new String[]{"kb_page_pins", "kb_page_revisions", "kb_page_favorites"}) {
                    jdbc.update("DELETE FROM " + child + " WHERE kb_page_id IN "
                                    + "(SELECT id FROM kb_pages WHERE scope_type = ? AND scope_id = ?)",
                            fixture.scope().name(), fixture.id());
                }
                jdbc.update("UPDATE kb_pages SET parent_id = NULL WHERE scope_type = ? AND scope_id = ?",
                        fixture.scope().name(), fixture.id());
                jdbc.update("DELETE FROM kb_pages WHERE scope_type = ? AND scope_id = ?",
                        fixture.scope().name(), fixture.id());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        fixture.admin(), fixture.id());
                jdbc.update("DELETE FROM memberships WHERE scope_type = ? AND scope_id = ? AND user_id = ?",
                        fixture.scope().name(), fixture.id(), fixture.admin());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.id());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.scope().name(), fixture.id());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?", fixture.id(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.admin());
            });
        }
    }

    private record Fixture(ScopeLifecycleKind scope, Long id, String slug, Long admin, Long pageId,
                           Long version, Long moveParentId, Long revisionId) {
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
