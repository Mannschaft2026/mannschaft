package com.mannschaft.app.todo;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.todo.entity.TodoStatusLabelEntity;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class TodoStatusLabelScopeLifecycleRaceIT extends AbstractMySqlIntegrationTest {

    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager manager;
    @Autowired private MockMvc mockMvc;
    @Autowired private TeamService teamService;
    @Autowired private OrganizationService organizationService;


    private static final String BEFORE = "既存ラベル:OPEN:#112233:1:0";
    private static final String UPDATE_BODY =
            "{\"name\":\"新ラベル\",\"bucket\":\"IN_PROGRESS\",\"color\":\"#445566\",\"sortOrder\":7}";

    private enum Mutation {
        CREATE("insert into todo_status_labels", 201, "新ラベル:IN_PROGRESS:#445566:7:0"),
        UPDATE("update todo_status_labels", 200, "新ラベル:IN_PROGRESS:#445566:7:0"),
        DISPLAY_UPDATE("update todo_status_labels", 200, "既存ラベル:OPEN:#445566:7:0"),
        DELETE("update todo_status_labels", 204, "既存ラベル:OPEN:#112233:1:1");

        private final String dml;
        private final int status;
        private final String stored;

        Mutation(String dml, int status, String stored) {
            this.dml = dml;
            this.status = status;
            this.stored = stored;
        }
    }

    private static Stream<Arguments> scopesAndMutations() {
        return Stream.of(ScopeType.TEAM, ScopeType.ORGANIZATION)
                .flatMap(scope -> Arrays.stream(Mutation.values()).map(mutation -> Arguments.of(scope, mutation)));
    }

    @ParameterizedTest
    @MethodSource("scopesAndMutations")
    @DisplayName("CMP-261004-1821 状態ラベル認可後に親削除がcommitすると全項目が不変")
    void deletionFirst(ScopeType scope, Mutation mutation) {
        Fixture fixture = createFixture(scope, mutation);
        AtomicBoolean deleted = new AtomicBoolean();
        try {
            MvcResult result;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((normalized.startsWith(mutation.dml)
                        || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    TransactionTemplate deletion = new TransactionTemplate(manager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                result = mutate(fixture, mutation);
            }
            assertThat(deleted).as("管理認可後の実書込で親削除をcommitした").isTrue();
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(403);
            assertThat(body(result)).contains("COMMON_002");
            assertThat(snapshot(fixture)).isEqualTo(mutation == Mutation.CREATE ? List.of() : List.of(BEFORE));
            assertParentDeleted(fixture);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("scopesAndMutations")
    @DisplayName("CMP-261004-1821 状態ラベル保存先行では親削除接続がInnoDBの共通行を待つ")
    void saveFirst(ScopeType scope, Mutation mutation) throws Exception {
        Fixture fixture = createFixture(scope, mutation);
        try (var executor = Executors.newFixedThreadPool(2)) {
            MvcResult result = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, manager, em,
                    sql -> sql.stripLeading().startsWith(mutation.dml), () -> mutate(fixture, mutation),
                    () -> deleteParent(fixture));
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(mutation.status);
            assertThat(snapshot(fixture)).containsExactly(mutation.stored);
            assertParentDeleted(fixture);
        } finally {
            cleanup(fixture);
        }
    }

    private MvcResult mutate(Fixture f, Mutation mutation) {
        String scopePath = f.scope == ScopeType.TEAM ? "/teams/" + f.slug : "/organizations/" + f.id;
        String path = "/api/v1" + scopePath + "/todo-status-labels";
        MockHttpServletRequestBuilder request = switch (mutation) {
            case CREATE -> post(path).contentType(MediaType.APPLICATION_JSON).content(UPDATE_BODY);
            case UPDATE -> put(path + "/" + f.label).contentType(MediaType.APPLICATION_JSON).content(UPDATE_BODY);
            case DISPLAY_UPDATE -> put(path + "/" + f.label).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"color\":\"#445566\",\"sortOrder\":7}");
            case DELETE -> delete(path + "/" + f.label);
        };
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(f.actor.toString(), null, List.of()));
        try {
            return mockMvc.perform(request).andReturn();
        } catch (Exception e) {
            throw new IllegalStateException("TODO状態ラベルの実HTTP呼出に失敗", e);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private List<String> snapshot(Fixture f) {
        return new TransactionTemplate(manager).execute(status -> {
            List<?> rows = em.createNativeQuery("""
                    SELECT CONCAT(name, ':', bucket, ':', color, ':', sort_order, ':', IF(deleted_at IS NULL, 0, 1))
                    FROM todo_status_labels WHERE scope_type=:scope AND scope_id=:id ORDER BY id
                    """).setParameter("scope", f.scope.name()).setParameter("id", f.id).getResultList();
            return rows.stream().map(String.class::cast).toList();
        });
    }

    private static String body(MvcResult result) {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }


    private Fixture createFixture(ScopeType scope, Mutation mutation) {
        return new TransactionTemplate(manager).execute(status -> {
            String slug = "todo-label-" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
            Long id = scope == ScopeType.TEAM
                    ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long actor = insertUser(slug + "@example.org");
            MembershipTestHelper.insertMembership(em, actor, scope, id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, actor, "ADMIN", scope == ScopeType.TEAM ? id : null,
                    scope == ScopeType.ORGANIZATION ? id : null);
            TodoStatusLabelEntity label = null;
            if (mutation != Mutation.CREATE) {
                label = TodoStatusLabelEntity.builder()
                        .scopeType(TodoStatusLabelScope.valueOf(scope.name())).scopeId(id)
                        .name("既存ラベル").bucket(TodoStatusBucket.OPEN).color("#112233").sortOrder(1)
                        .createdBy(actor).build();
                em.persist(label);
            }
            return new Fixture(scope, id, slug, actor, label == null ? null : label.getId());
        });
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.scope == ScopeType.TEAM) {
            teamService.deleteTeam(fixture.id, fixture.actor);
        } else {
            organizationService.deleteOrganization(fixture.id, fixture.actor);
        }
    }

    private void assertParentDeleted(Fixture f) {
        Integer deleted = new TransactionTemplate(manager).execute(status ->
                parentRows(f, " AND deleted_at IS NOT NULL").size());
        assertThat(deleted).isEqualTo(1);
    }

    private List<?> parentRows(Fixture f, String condition) {
        return em.createNativeQuery("SELECT id FROM " + parentTable(f) + " WHERE id=:id AND slug=:slug" + condition)
                .setParameter("id", f.id).setParameter("slug", f.slug).getResultList();
    }

    private String parentTable(Fixture f) {
        return f.scope == ScopeType.TEAM ? "teams" : "organizations";
    }


    private void cleanup(Fixture f) {
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            assertThat(parentRows(f, "")).hasSize(1);
            em.createNativeQuery("DELETE FROM todo_status_labels WHERE scope_type=:scope AND scope_id=:id")
                    .setParameter("scope", f.scope.name()).setParameter("id", f.id).executeUpdate();
            em.createNativeQuery("DELETE FROM memberships WHERE scope_type=:scope AND scope_id=:id AND user_id=:actor")
                    .setParameter("scope", f.scope.name()).setParameter("id", f.id).setParameter("actor", f.actor)
                    .executeUpdate();
            String roleColumn = f.scope == ScopeType.TEAM ? "team_id" : "organization_id";
            em.createNativeQuery("DELETE FROM user_roles WHERE " + roleColumn + "=:id AND user_id=:actor")
                    .setParameter("id", f.id).setParameter("actor", f.actor).executeUpdate();
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, f.scope.name(), f.id);
            em.createNativeQuery("DELETE FROM " + parentTable(f) + " WHERE id=:id AND slug=:slug")
                    .setParameter("id", f.id).setParameter("slug", f.slug).executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id=:actor").setParameter("actor", f.actor).executeUpdate();
        });
    }

    private record Fixture(ScopeType scope, Long id, String slug, Long actor, Long label) {
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'LABELRACE', 'テスト', 'LABELRACE テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

}
