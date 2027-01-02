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
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.entity.TodoStatusLabelEntity;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class TodoHandoffScopeLifecycleRaceIT extends AbstractMySqlIntegrationTest {

    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager manager;
    @Autowired private MockMvc mockMvc;
    @Autowired private TeamService teamService;
    @Autowired private OrganizationService organizationService;

    @ParameterizedTest
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("CMP-261004-1821 引継ぎの認可後に親削除がcommitすると、担当者・ラベル・履歴が不変")
    void deletionFirst(ScopeType scope) {
        Fixture fixture = createFixture(scope);
        AtomicBoolean deleted = new AtomicBoolean();
        try {
            MvcResult result;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((normalized.startsWith("insert into todo_assignees")
                        || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    TransactionTemplate deletion = new TransactionTemplate(manager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                result = handoff(fixture);
            }
            assertThat(deleted).as("引継ぎ認可後の書込直前に親削除をcommitした").isTrue();
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(403);
            assertThat(body(result)).contains("COMMON_002");
            assertThat(snapshot(fixture)).isEqualTo(new Snapshot("OPEN", null, 0, 0));
            assertParentDeleted(fixture);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("CMP-261004-1821 引継ぎ保存が先行すると実削除接続が親の共通行を待つ")
    void saveFirst(ScopeType scope) throws Exception {
        Fixture fixture = createFixture(scope);
        try (var executor = Executors.newFixedThreadPool(2)) {
            MvcResult result = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, manager, em,
                    sql -> sql.stripLeading().startsWith("insert into todo_assignees"), () -> handoff(fixture),
                    () -> deleteParent(fixture));
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(201);
            assertThat(snapshot(fixture)).isEqualTo(new Snapshot("IN_PROGRESS", fixture.label, 1, 1));
            assertParentDeleted(fixture);
        } finally {
            cleanup(fixture);
        }
    }

    private MvcResult handoff(Fixture f) {
        String scopePath = f.scope == ScopeType.TEAM ? "/teams/" + f.slug : "/organizations/" + f.id;
        String path = "/api/v1" + scopePath + "/todos/" + f.todo + "/handoff";
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(f.actor.toString(), null, List.of()));
        try {
            return mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(
                    "{\"toUserIds\":[" + f.actor + "],\"statusLabelId\":" + f.label + "}")).andReturn();
        } catch (Exception e) {
            throw new IllegalStateException("TODO引継ぎの実HTTP呼出に失敗", e);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private Snapshot snapshot(Fixture f) {
        return new TransactionTemplate(manager).execute(status -> {
            Object[] row = (Object[]) em.createNativeQuery("""
                    SELECT status, status_label_id,
                           (SELECT COUNT(*) FROM todo_assignees WHERE todo_id=t.id AND user_id=:actor),
                           (SELECT COUNT(*) FROM todo_handoffs WHERE todo_id=t.id)
                    FROM todos t WHERE t.id=:todo
                    """).setParameter("todo", f.todo).setParameter("actor", f.actor).getSingleResult();
            return new Snapshot((String) row[0], row[1] == null ? null : ((Number) row[1]).longValue(),
                    ((Number) row[2]).longValue(), ((Number) row[3]).longValue());
        });
    }

    private record Snapshot(String status, Long label, long assigneeCount, long historyCount) {
    }

    private static String body(MvcResult result) {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private Fixture createFixture(ScopeType scope) {
        return new TransactionTemplate(manager).execute(status -> {
            String slug = "todo-handoff-" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
            Long id = scope == ScopeType.TEAM
                    ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long actor = insertUser(slug + "@example.org");
            MembershipTestHelper.insertMembership(em, actor, scope, id, RoleKind.MEMBER);
            TodoEntity todo = TodoEntity.builder().scopeType(TodoScopeType.valueOf(scope.name())).scopeId(id)
                    .title("引継ぎ競合試験").status(TodoStatus.OPEN).priority(TodoPriority.MEDIUM)
                    .sortOrder(0).createdBy(actor).build();
            em.persist(todo);
            TodoStatusLabelEntity label = TodoStatusLabelEntity.builder()
                    .scopeType(TodoStatusLabelScope.valueOf(scope.name())).scopeId(id)
                    .name("引継ぎ状態").bucket(TodoStatusBucket.IN_PROGRESS).createdBy(actor).build();
            em.persist(label);
            return new Fixture(scope, id, slug, actor, todo.getId(), label.getId());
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
            em.createNativeQuery("DELETE FROM todo_handoffs WHERE todo_id=:todo").setParameter("todo", f.todo).executeUpdate();
            em.createNativeQuery("DELETE FROM todo_assignees WHERE todo_id=:todo").setParameter("todo", f.todo).executeUpdate();
            em.createNativeQuery("DELETE FROM todos WHERE id=:todo").setParameter("todo", f.todo).executeUpdate();
            em.createNativeQuery("DELETE FROM todo_status_labels WHERE id=:label").setParameter("label", f.label).executeUpdate();
            em.createNativeQuery("DELETE FROM memberships WHERE scope_type=:scope AND scope_id=:id AND user_id=:actor")
                    .setParameter("scope", f.scope.name()).setParameter("id", f.id).setParameter("actor", f.actor)
                    .executeUpdate();
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, f.scope.name(), f.id);
            em.createNativeQuery("DELETE FROM " + parentTable(f) + " WHERE id=:id AND slug=:slug")
                    .setParameter("id", f.id).setParameter("slug", f.slug).executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id=:actor").setParameter("actor", f.actor).executeUpdate();
        });
    }

    private record Fixture(ScopeType scope, Long id, String slug, Long actor, Long todo, Long label) {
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
                                + "VALUES (:email, :emailLookup, 'HANDOFF', 'テスト', 'HANDOFF テスト', 'ACTIVE', "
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
