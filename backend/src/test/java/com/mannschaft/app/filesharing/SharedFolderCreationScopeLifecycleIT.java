package com.mannschaft.app.filesharing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class SharedFolderCreationScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final String FOLDER_NAME = "Created child";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private UserRepository users;
    @Autowired private SharedFolderRepository folders;
    @PersistenceContext private EntityManager em;

    private enum Entrance { SCOPED, GENERIC }

    static Stream<Arguments> scopesAndEntrances() {
        return Stream.of(ScopeLifecycleKind.values())
                .flatMap(scope -> Stream.of(Entrance.values()).map(entrance -> Arguments.of(scope, entrance)));
    }

    @ParameterizedTest
    @MethodSource("scopesAndEntrances")
    @DisplayName("認可後に親スコープの削除が先に確定すると共有フォルダを作らない")
    void deletionFirst(ScopeLifecycleKind scope, Entrance entrance) throws Exception {
        Fixture fixture = seed(scope);
        try {
            AtomicBoolean deleted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                if ((isFolderInsert(sql)
                        || sql.toLowerCase(Locale.ROOT).stripLeading().startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(transactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                response = createFolder(fixture, entrance);
            }
            assertThat(deleted).as("フォルダ書き込み直前に親スコープを論理削除").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo("FILE_SHARING_001");
            assertThat(savedChildren(fixture)).isZero();
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("scopesAndEntrances")
    @DisplayName("共有フォルダの保存が先行すると親スコープの削除は共通行を待つ")
    void writeFirst(ScopeLifecycleKind scope, Entrance entrance) throws Exception {
        Fixture fixture = seed(scope);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    SharedFolderCreationScopeLifecycleIT::isFolderInsert,
                    () -> createFolder(fixture, entrance), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(201);
            assertThat(savedChildren(fixture)).isEqualTo(1);
            assertThat(deletedParents(fixture)).isEqualTo(1);
        } finally {
            cleanup(fixture);
        }
    }

    private static boolean isFolderInsert(String sql) {
        return sql.toLowerCase(Locale.ROOT).stripLeading().startsWith("insert into shared_folders ");
    }

    private MockHttpServletResponse createFolder(Fixture fixture, Entrance entrance) {
        String path = switch (entrance) {
            case SCOPED -> "/api/v1/" + fixture.scopeTable() + "/" + fixture.id() + "/folders";
            case GENERIC -> "/api/v1/files/folders";
        };
        var body = Map.of("name", FOLDER_NAME, "scopeType", fixture.scope().name(),
                "scopeId", fixture.id().toString(), "parentId", fixture.folderId());
        try {
            return mvc.perform(post(path).with(user(fixture.member().toString()))
                            .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsBytes(body)))
                    .andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private Fixture seed(ScopeLifecycleKind scope) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "folder-race-" + UUID.randomUUID().toString().substring(0, 16);
            boolean team = scope == ScopeLifecycleKind.TEAM;
            Long id;
            if (team) {
                id = TeamOrgFixtureHelper.insertTeam(em, slug, slug);
            } else {
                OrganizationEntity organization = OrganizationEntity.builder().name(slug).slug(slug)
                        .orgType(OrganizationEntity.OrgType.OTHER).visibility(OrganizationEntity.Visibility.PUBLIC)
                        .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                        .supporterEnabled(true).lifecycleStatus(OrganizationEntity.LifecycleStatus.ACTIVE).build();
                em.persist(organization);
                em.flush();
                id = organization.getId();
            }

            Long admin = createUser(slug + "-admin@example.com");
            Long member = createUser(slug + "-member@example.com");
            MembershipTestHelper.insertMembership(em, admin, ScopeType.valueOf(scope.name()), id, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, member, ScopeType.valueOf(scope.name()), id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team ? id : null, team ? null : id);
            Long folderId = folders.saveAndFlush(SharedFolderEntity.builder()
                    .name("Existing parent folder").scopeType(FileScopeType.valueOf(scope.name()))
                    .teamId(team ? id : null).organizationId(team ? null : id).createdBy(admin).build()).getId();
            return new Fixture(scope, id, slug, admin, member, folderId);
        });
    }

    private Long createUser(String email) {
        return users.saveAndFlush(UserEntity.builder().email(email).lastName("フォルダ").firstName("試験")
                .displayName("フォルダ試験").status(UserEntity.UserStatus.ACTIVE).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private long savedChildren(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM shared_folders WHERE scope_type = ? AND "
                        + fixture.scopeColumn() + " = ? AND parent_id = ? AND name = ? AND created_by = ?",
                Long.class, fixture.scope().name(), fixture.id(), fixture.folderId(), FOLDER_NAME, fixture.member());
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.team()) {
            teams.deleteTeam(fixture.id(), fixture.admin());
        } else {
            organizations.deleteOrganization(fixture.id(), fixture.admin());
        }
    }

    private long deletedParents(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.scopeTable()
                        + " WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL",
                Long.class, fixture.id(), fixture.slug());
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.scopeColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.id(), fixture.scope().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("DELETE FROM shared_folders WHERE scope_type = ? AND " + fixture.scopeColumn()
                                + " = ? AND parent_id = ? AND created_by = ?",
                        fixture.scope().name(), fixture.id(), fixture.folderId(), fixture.member());
                jdbc.update("DELETE FROM shared_folders WHERE id = ? AND created_by = ?",
                        fixture.folderId(), fixture.admin());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.scopeColumn() + " = ?",
                        fixture.admin(), fixture.id());
                jdbc.update("DELETE FROM memberships WHERE scope_type = ? AND scope_id = ? AND user_id IN (?, ?)",
                        fixture.scope().name(), fixture.id(), fixture.admin(), fixture.member());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.scopeColumn() + " = ?", fixture.id());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.scope().name(), fixture.id());
                jdbc.update("DELETE FROM " + fixture.scopeTable() + " WHERE id = ? AND slug = ?", fixture.id(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id IN (?, ?)", fixture.admin(), fixture.member());
            });
        }
    }

    private record Fixture(ScopeLifecycleKind scope, Long id, String slug, Long admin, Long member, Long folderId) {
        boolean team() {
            return scope == ScopeLifecycleKind.TEAM;
        }

        String scopeTable() {
            return team() ? "teams" : "organizations";
        }

        String scopeColumn() {
            return team() ? "team_id" : "organization_id";
        }
    }
}
