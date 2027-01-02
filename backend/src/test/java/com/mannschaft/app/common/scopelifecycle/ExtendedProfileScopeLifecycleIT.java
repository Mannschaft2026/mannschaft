package com.mannschaft.app.common.scopelifecycle;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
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
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ExtendedProfileScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final String BEFORE = "Before deletion";
    private static final String AFTER = "After write";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private UserRepository users;
    @PersistenceContext private EntityManager em;

    private enum Target {
        PROFILE, OFFICER, CUSTOM_FIELD;

        String table(Fixture fixture) {
            return switch (this) {
                case PROFILE -> fixture.parentTable();
                case OFFICER -> fixture.childPrefix() + "_officers";
                case CUSTOM_FIELD -> fixture.childPrefix() + "_custom_fields";
            };
        }

        String endpoint() {
            return switch (this) {
                case PROFILE -> "/profile";
                case OFFICER -> "/officers";
                case CUSTOM_FIELD -> "/custom-fields";
            };
        }
    }

    private enum Mutation {
        CREATE(HttpMethod.POST, "insert into ", 201),
        UPDATE(HttpMethod.PATCH, "update ", 200),
        DELETE(HttpMethod.DELETE, "delete from ", 204),
        REORDER(HttpMethod.PUT, "update ", 204);

        private final HttpMethod method;
        private final String sqlVerb;
        private final int status;

        Mutation(HttpMethod method, String sqlVerb, int status) {
            this.method = method;
            this.sqlVerb = sqlVerb;
            this.status = status;
        }

        boolean matches(String sql, String table) {
            return sql.toLowerCase(Locale.ROOT).stripLeading().startsWith(sqlVerb + table + " ");
        }
    }

    static Stream<Arguments> operations() {
        return Stream.of(ScopeLifecycleKind.values()).flatMap(scope -> Stream.concat(
                Stream.of(Arguments.of(scope, Target.PROFILE, Mutation.UPDATE)),
                Stream.of(Target.OFFICER, Target.CUSTOM_FIELD).flatMap(target -> Stream.of(Mutation.values())
                        .map(mutation -> Arguments.of(scope, target, mutation)))));
    }

    @ParameterizedTest
    @MethodSource("operations")
    @DisplayName("拡張プロフィール操作は認可後に親削除が確定すると保存しない")
    void deletionFirst(ScopeLifecycleKind scope, Target target, Mutation mutation) throws Exception {
        Fixture fixture = seed(scope, target, mutation);
        try {
            AtomicBoolean deleted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                if ((mutation.matches(sql, target.table(fixture))
                        || sql.toLowerCase(Locale.ROOT).stripLeading().startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(transactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                response = mutate(fixture, target, mutation);
            }
            assertThat(deleted).as("書き込み直前の親削除を実行した").isTrue();
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo(fixture.team() ? "TEAM_001" : "ORG_001");
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertState(fixture, target, mutation, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("operations")
    @DisplayName("拡張プロフィール操作の保存が先行すると親削除は共通ロックで待機する")
    void writeFirst(ScopeLifecycleKind scope, Target target, Mutation mutation) throws Exception {
        Fixture fixture = seed(scope, target, mutation);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    sql -> mutation.matches(sql, target.table(fixture)),
                    () -> mutate(fixture, target, mutation), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(mutation.status);
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertState(fixture, target, mutation, true);
            if (mutation != Mutation.REORDER) {
                String auditSuffix = target == Target.PROFILE ? "PROFILE_UPDATE"
                        : target.name() + "_" + mutation.name();
                awaitAudit(fixture, fixture.scope().name() + "_" + auditSuffix);
            }
        } finally {
            cleanup(fixture);
        }
    }

    private MockHttpServletResponse mutate(Fixture fixture, Target target, Mutation mutation) {
        String path = "/api/v1/" + fixture.parentTable() + "/" + fixture.slug() + target.endpoint();
        if (target != Target.PROFILE) {
            path += switch (mutation) {
                case CREATE -> "";
                case UPDATE, DELETE -> "/" + fixture.childId();
                case REORDER -> "/reorder";
            };
        }
        String body = switch (mutation) {
            case DELETE -> null;
            case REORDER -> "{\"orders\":[{\"id\":" + fixture.childId() + ",\"displayOrder\":7}]}";
            case CREATE, UPDATE -> switch (target) {
                case PROFILE -> "{\"philosophy\":\"" + AFTER + "\"}";
                case OFFICER -> "{\"name\":\"" + AFTER + "\",\"title\":\"Chair\"}";
                case CUSTOM_FIELD -> "{\"label\":\"" + AFTER + "\",\"value\":\"Example\"}";
            };
        };
        var request = request(mutation.method, path).with(user(fixture.admin().toString()));
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        try {
            return mvc.perform(request).andReturn().getResponse();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Fixture seed(ScopeLifecycleKind scope, Target target, Mutation mutation) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "profile-race-" + UUID.randomUUID().toString().substring(0, 16);
            Long id;
            boolean team = scope == ScopeLifecycleKind.TEAM;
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
                    .lastName("プロフィール").firstName("試験")
                    .displayName("拡張プロフィール試験").status(UserEntity.UserStatus.ACTIVE)
                    .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build()).getId();
            MembershipTestHelper.insertMembership(em, admin, ScopeType.valueOf(scope.name()), id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team ? id : null, team ? null : id);

            Fixture fixture = new Fixture(scope, id, slug, admin, null);
            if (target == Target.PROFILE) {
                jdbc.update("UPDATE " + fixture.parentTable() + " SET philosophy = ? WHERE id = ?", BEFORE, id);
            }
            if (target == Target.PROFILE || mutation == Mutation.CREATE) {
                return fixture;
            }

            String columns = target == Target.OFFICER ? "name, title" : "label, value";
            jdbc.update("INSERT INTO " + target.table(fixture) + " (" + fixture.parentColumn() + ", "
                    + columns + ", display_order, is_visible) VALUES (?, ?, 'Initial', 1, TRUE)", id, BEFORE);
            Long childId = jdbc.queryForObject("SELECT id FROM " + target.table(fixture)
                    + " WHERE " + fixture.parentColumn() + " = ?", Long.class, id);
            return new Fixture(scope, id, slug, admin, childId);
        });
    }

    private void assertState(Fixture fixture, Target target, Mutation mutation, boolean wrote) {
        if (target == Target.PROFILE) {
            assertThat(jdbc.queryForObject("SELECT philosophy FROM " + fixture.parentTable() + " WHERE id = ?",
                    String.class, fixture.id())).isEqualTo(wrote ? AFTER : BEFORE);
            return;
        }
        String label = target == Target.OFFICER ? "name" : "label";
        List<ChildState> rows = jdbc.query("SELECT " + label + ", display_order FROM " + target.table(fixture)
                        + " WHERE " + fixture.parentColumn() + " = ?",
                (rs, index) -> new ChildState(rs.getString(1), rs.getInt(2)), fixture.id());
        if ((mutation == Mutation.CREATE && !wrote) || (mutation == Mutation.DELETE && wrote)) {
            assertThat(rows).isEmpty();
            return;
        }
        String expectedLabel = wrote && (mutation == Mutation.CREATE || mutation == Mutation.UPDATE) ? AFTER : BEFORE;
        int expectedOrder = wrote && mutation == Mutation.REORDER ? 7 : 1;
        assertThat(rows).containsExactly(new ChildState(expectedLabel, expectedOrder));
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

    private void awaitAudit(Fixture fixture, String eventType) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                Long.class, fixture.id(), eventType)).isPositive());
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedParents(fixture) > 0) {
                awaitAudit(fixture, fixture.scope().name() + "_DELETED");
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                for (Target target : List.of(Target.OFFICER, Target.CUSTOM_FIELD)) {
                    jdbc.update("DELETE FROM " + target.table(fixture) + " WHERE " + fixture.parentColumn()
                            + " = ?", fixture.id());
                }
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

    private record ChildState(String label, int order) {}

    private record Fixture(ScopeLifecycleKind scope, Long id, String slug, Long admin, Long childId) {
        boolean team() {
            return scope == ScopeLifecycleKind.TEAM;
        }

        String parentTable() {
            return team() ? "teams" : "organizations";
        }

        String childPrefix() {
            return team() ? "team" : "organization";
        }

        String parentColumn() {
            return childPrefix() + "_id";
        }
    }
}
