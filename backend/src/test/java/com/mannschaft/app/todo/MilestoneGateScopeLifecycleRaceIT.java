package com.mannschaft.app.todo;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.entity.ProjectMilestoneEntity;
import com.mannschaft.app.todo.entity.TodoEntity;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

@Isolated
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MilestoneGateScopeLifecycleRaceIT extends AbstractMySqlIntegrationTest {

    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager manager;
    @Autowired private MockMvc mockMvc;
    @Autowired private TeamService teamService;
    @Autowired @Qualifier("event-pool") private ThreadPoolTaskExecutor eventPool;


    private enum Mutation {
        COMPLETION_MODE("completion-mode", "update project_milestones", false,
                new Snapshot("MANUAL", false, false, List.of("0:0", "1:0")),
                List.of("MILESTONE_COMPLETION_MODE_CHANGED")),
        FORCE_UNLOCK("force-unlock", "update project_milestones", true,
                new Snapshot("AUTO", false, true, List.of("0:0", "1:0")),
                List.of("MILESTONE_FORCE_UNLOCKED")),
        INITIALIZE("initialize-gate", "update project_milestones", false,
                new Snapshot("AUTO", true, false, List.of("0:1", "1:1")),
                List.of("MILESTONE_LOCKED", "MILESTONE_CHAIN_REBUILT")),
        REORDER("todos/reorder", "update todos", false,
                new Snapshot("AUTO", false, false, List.of("1:0", "0:0")), List.of());

        private final String path;
        private final String dml;
        private final boolean initiallyLocked;
        private final Snapshot stored;
        private final List<String> audit;

        Mutation(String path, String dml, boolean initiallyLocked, Snapshot stored, List<String> audit) {
            this.path = path;
            this.dml = dml;
            this.initiallyLocked = initiallyLocked;
            this.stored = stored;
            this.audit = audit;
        }
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    @DisplayName("CMP-261004-1821 マイルストーンゲートの認可後に親削除がcommitするとゲート・TODO・監査が不変")
    void deletionFirst(Mutation mutation) throws Exception {
        Fixture fixture = createFixture(mutation);
        AtomicBoolean deleted = new AtomicBoolean();
        try {
            Snapshot before = snapshot(fixture);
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
            assertThat(snapshot(fixture)).isEqualTo(before);
            awaitAuditIdle();
            assertThat(auditEvents(fixture)).isEmpty();
            assertParentDeleted(fixture);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    @DisplayName("CMP-261004-1821 マイルストーンゲートの保存先行では親削除接続がInnoDBの共通行を待つ")
    void saveFirst(Mutation mutation) throws Exception {
        Fixture fixture = createFixture(mutation);
        try (var executor = Executors.newFixedThreadPool(2)) {
            MvcResult result = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, manager, em,
                    sql -> sql.stripLeading().startsWith(mutation.dml), () -> mutate(fixture, mutation),
                    () -> deleteParent(fixture));
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
            assertThat(snapshot(fixture)).isEqualTo(mutation.stored);
            awaitAuditIdle();
            assertThat(auditEvents(fixture)).containsExactlyInAnyOrderElementsOf(mutation.audit);
            assertParentDeleted(fixture);
        } finally {
            cleanup(fixture);
        }
    }

    private MvcResult mutate(Fixture f, Mutation mutation) {
        String path = "/api/v1/teams/" + f.id + "/projects/" + f.project
                + "/milestones/" + f.milestone + "/" + mutation.path;
        MockHttpServletRequestBuilder request = switch (mutation) {
            case COMPLETION_MODE -> patch(path).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"completionMode\":\"MANUAL\"}");
            case FORCE_UNLOCK -> patch(path).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"reason\":\"正規のゲート調整\"}");
            case INITIALIZE -> patch(path);
            case REORDER -> patch(path).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"todoIds\":[" + f.secondTodo + "," + f.firstTodo + "]}");
        };
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(f.actor.toString(), null, List.of()));
        try {
            return mockMvc.perform(request).andReturn();
        } catch (Exception e) {
            throw new IllegalStateException("マイルストーンゲートの実HTTP呼出に失敗", e);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private Snapshot snapshot(Fixture f) {
        return new TransactionTemplate(manager).execute(status -> {
            Object[] row = (Object[]) em.createNativeQuery("""
                    SELECT completion_mode, IF(is_locked, 1, 0), IF(force_unlocked, 1, 0)
                    FROM project_milestones WHERE id=:id
                    """).setParameter("id", f.milestone).getSingleResult();
            List<?> todos = em.createNativeQuery("""
                    SELECT CONCAT(position, ':', IF(milestone_locked, 1, 0))
                    FROM todos WHERE milestone_id=:id ORDER BY id
                    """).setParameter("id", f.milestone).getResultList();
            return new Snapshot((String) row[0], ((Number) row[1]).intValue() == 1,
                    ((Number) row[2]).intValue() == 1, todos.stream().map(String.class::cast).toList());
        });
    }

    private List<String> auditEvents(Fixture f) {
        return new TransactionTemplate(manager).execute(status -> {
            List<?> rows = em.createNativeQuery("""
                    SELECT event_type FROM audit_logs WHERE JSON_EXTRACT(metadata, '$.projectId') IN (:projectIds)
                    """).setParameter("projectIds", List.of(f.project)).getResultList();
            return rows.stream().map(String.class::cast).toList();
        });
    }

    private void awaitAuditIdle() throws Exception {
        eventPool.submit(() -> { }).get(10, TimeUnit.SECONDS);
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(25))
                .until(() -> eventPool.getActiveCount() == 0 && eventPool.getThreadPoolExecutor().getQueue().isEmpty());
    }

    private record Snapshot(String mode, boolean locked, boolean forced, List<String> todos) {
    }

    private static String body(MvcResult result) {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }


    private Fixture createFixture(Mutation mutation) {
        return new TransactionTemplate(manager).execute(status -> {
            String slug = "gate-race-" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
            Long id = TeamOrgFixtureHelper.insertTeam(em, slug, slug);
            Long actor = insertUser(slug + "@example.org");
            MembershipTestHelper.insertMembership(em, actor, ScopeType.TEAM, id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, actor, "ADMIN", id, null);
            ProjectEntity project = ProjectEntity.builder().scopeType(TodoScopeType.TEAM).scopeId(id)
                    .title("正規のゲート操作").createdBy(actor).build();
            em.persist(project);
            ProjectMilestoneEntity first = ProjectMilestoneEntity.builder()
                    .projectId(project.getId()).title("先頭").sortOrder((short) 0).isCompleted(false).build();
            em.persist(first);
            ProjectMilestoneEntity second = ProjectMilestoneEntity.builder()
                    .projectId(project.getId()).title("後続").sortOrder((short) 1).isCompleted(false).build();
            if (mutation.initiallyLocked) {
                second.lockByMilestone(first.getId());
            }
            em.persist(second);
            TodoEntity firstTodo = createTodo(id, actor, project.getId(), second.getId(), 0, mutation.initiallyLocked);
            TodoEntity secondTodo = createTodo(id, actor, project.getId(), second.getId(), 1, mutation.initiallyLocked);
            return new Fixture(id, slug, actor, project.getId(), second.getId(), firstTodo.getId(), secondTodo.getId());
        });
    }

    private TodoEntity createTodo(Long teamId, Long actorId, Long projectId, Long milestoneId,
                                  int position, boolean locked) {
        TodoEntity todo = TodoEntity.builder()
                .scopeType(TodoScopeType.TEAM).scopeId(teamId).projectId(projectId).milestoneId(milestoneId)
                .title("TODO " + position).status(TodoStatus.OPEN).priority(TodoPriority.MEDIUM)
                .sortOrder(position).position(position).createdBy(actorId).build();
        if (locked) {
            todo.lockByMilestone();
        }
        em.persist(todo);
        return todo;
    }

    private void deleteParent(Fixture fixture) {
        teamService.deleteTeam(fixture.id, fixture.actor);
    }

    private void assertParentDeleted(Fixture f) {
        Integer deleted = new TransactionTemplate(manager).execute(status ->
                parentRows(f, " AND deleted_at IS NOT NULL").size());
        assertThat(deleted).isEqualTo(1);
    }

    private List<?> parentRows(Fixture f, String condition) {
        return em.createNativeQuery("SELECT id FROM teams WHERE id=:id AND slug=:slug" + condition)
                .setParameter("id", f.id).setParameter("slug", f.slug).getResultList();
    }

    private void cleanup(Fixture f) throws Exception {
        awaitAuditIdle();
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            assertThat(parentRows(f, "")).hasSize(1);
            em.createNativeQuery("DELETE FROM audit_logs WHERE JSON_EXTRACT(metadata, '$.projectId') IN (:projectIds)")
                    .setParameter("projectIds", List.of(f.project)).executeUpdate();
            em.createNativeQuery("DELETE FROM todos WHERE project_id=:project")
                    .setParameter("project", f.project).executeUpdate();
            em.createNativeQuery("DELETE FROM project_milestones WHERE project_id=:project")
                    .setParameter("project", f.project).executeUpdate();
            em.createNativeQuery("DELETE FROM projects WHERE id=:project")
                    .setParameter("project", f.project).executeUpdate();
            em.createNativeQuery("DELETE FROM memberships WHERE scope_type='TEAM' AND scope_id=:id AND user_id=:actor")
                    .setParameter("id", f.id).setParameter("actor", f.actor).executeUpdate();
            em.createNativeQuery("DELETE FROM user_roles WHERE team_id=:id AND user_id=:actor")
                    .setParameter("id", f.id).setParameter("actor", f.actor).executeUpdate();
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "TEAM", f.id);
            em.createNativeQuery("DELETE FROM teams WHERE id=:id AND slug=:slug")
                    .setParameter("id", f.id).setParameter("slug", f.slug).executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id=:actor").setParameter("actor", f.actor).executeUpdate();
        });
    }

    private record Fixture(Long id, String slug, Long actor, Long project, Long milestone,
                           Long firstTodo, Long secondTodo) {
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
                                + "VALUES (:email, :emailLookup, 'GATERACE', 'テスト', 'GATERACE テスト', 'ACTIVE', "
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
