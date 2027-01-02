package com.mannschaft.app.schedule;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.dashboard.ActivityEvent;
import com.mannschaft.app.dashboard.TargetType;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.event.ScheduleActivityCreationEvent;
import com.mannschaft.app.schedule.event.ScheduleCancelledEvent;
import com.mannschaft.app.schedule.event.ScheduleCreatedEvent;
import com.mannschaft.app.schedule.event.ScheduleUpdatedEvent;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

@Isolated
@RecordApplicationEvents
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ScheduleScopeLifecycleRaceIT extends AbstractMySqlIntegrationTest {

    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager manager;
    @Autowired private MockMvc mockMvc;
    @Autowired private TeamService teamService;
    @Autowired private OrganizationService organizationService;
    @Autowired private ApplicationEvents events;
    @Autowired @Qualifier("event-pool") private ThreadPoolTaskExecutor eventPool;


    private static final String BEFORE = "既存予定:SCHEDULED:0";

    private enum Mutation {
        CREATE("insert into schedules", 201, List.of("新しい予定:SCHEDULED:0"), 1),
        UPDATE("update schedules", 200, List.of("新しい予定:SCHEDULED:0"), 0),
        DELETE("update schedules", 204, List.of("既存予定:SCHEDULED:1"), 0),
        CANCEL("update schedules", 204, List.of("既存予定:CANCELLED:0"), 0),
        DUPLICATE("insert into schedules", 201, List.of(BEFORE, BEFORE), 1);

        private final String dml;
        private final int status;
        private final List<String> stored;
        private final int automaticActivities;

        Mutation(String dml, int status, List<String> stored, int automaticActivities) {
            this.dml = dml;
            this.status = status;
            this.stored = stored;
            this.automaticActivities = automaticActivities;
        }
    }

    private static Stream<Arguments> scopesAndMutations() {
        return Stream.of(ScopeType.TEAM, ScopeType.ORGANIZATION)
                .flatMap(scope -> Arrays.stream(Mutation.values()).map(mutation -> Arguments.of(scope, mutation)));
    }

    @ParameterizedTest
    @MethodSource("scopesAndMutations")
    @DisplayName("CMP-261004-1821 通常予定の認可後に親削除がcommitすると予定・自動活動・通知イベントを作らない")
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
            assertThat(countAutomaticActivities(fixture)).isZero();
            assertThat(events.stream(ScheduleActivityCreationEvent.class).filter(e -> fixture.actor.equals(e.createdBy()))).isEmpty();
            assertThat(events.stream(ScheduleCreatedEvent.class).filter(e -> fixture.actor.equals(e.getCreatedBy()))).isEmpty();
            assertThat(events.stream(ScheduleUpdatedEvent.class).filter(e -> fixture.actor.equals(e.getUpdatedBy()))).isEmpty();
            assertThat(events.stream(ScheduleCancelledEvent.class).filter(e -> fixture.actor.equals(e.getCancelledBy()))).isEmpty();
            assertThat(events.stream(ActivityEvent.class)
                    .filter(e -> e.getTargetType() == TargetType.SCHEDULE && e.getScopeId().equals(fixture.id))).isEmpty();
            assertParentDeleted(fixture);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("scopesAndMutations")
    @DisplayName("CMP-261004-1821 通常予定の保存先行では親削除接続がInnoDBの共通行を待つ")
    void saveFirst(ScopeType scope, Mutation mutation) throws Exception {
        Fixture fixture = createFixture(scope, mutation);
        try (var executor = Executors.newFixedThreadPool(2)) {
            MvcResult result = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, manager, em,
                    sql -> sql.stripLeading().startsWith(mutation.dml), () -> mutate(fixture, mutation),
                    () -> deleteParent(fixture));
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(mutation.status);
            assertThat(snapshot(fixture)).containsExactlyElementsOf(mutation.stored);
            assertThat(countAutomaticActivities(fixture)).isEqualTo(mutation.automaticActivities);
            assertParentDeleted(fixture);
        } finally {
            cleanup(fixture);
        }
    }

    private MvcResult mutate(Fixture f, Mutation mutation) {
        String scopePath = f.scope == ScopeType.TEAM ? "/teams/" : "/organizations/";
        // PATCH は URL で指定されたIDではなく、予定実体の親を保護する。
        String routeScope = mutation == Mutation.UPDATE ? Long.toString(f.id + 1_000_000L) : f.slug;
        String path = "/api/v1" + scopePath + routeScope + "/schedules";
        String saved = path + "/" + f.schedule;
        MockHttpServletRequestBuilder request = switch (mutation) {
            case CREATE -> post(path).contentType(MediaType.APPLICATION_JSON).content("""
                    {"title":"新しい予定","startAt":"2030-06-05T10:00:00+09:00",
                     "endAt":"2030-06-05T12:00:00+09:00","allDay":false,"eventType":"EVENT","attendanceRequired":false}
                    """);
            case UPDATE -> patch(saved).contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"新しい予定\"}");
            case DELETE -> delete(saved);
            case CANCEL -> post(saved + "/cancel");
            case DUPLICATE -> post(saved + "/duplicate");
        };
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(f.actor.toString(), null, List.of()));
        try {
            return mockMvc.perform(request).andReturn();
        } catch (Exception e) {
            throw new IllegalStateException("通常予定の実HTTP呼出に失敗", e);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private List<String> snapshot(Fixture f) {
        return new TransactionTemplate(manager).execute(status -> {
            List<?> rows = em.createNativeQuery("SELECT CONCAT(title, ':', status, ':', IF(deleted_at IS NULL, 0, 1)) "
                            + "FROM schedules WHERE " + scopeColumn(f) + "=:id ORDER BY id")
                    .setParameter("id", f.id).getResultList();
            return rows.stream().map(String.class::cast).toList();
        });
    }

    private long countAutomaticActivities(Fixture f) {
        return new TransactionTemplate(manager).execute(status -> ((Number) em.createNativeQuery("""
                SELECT COUNT(*) FROM activity_results WHERE scope_type=:scope AND scope_id=:id
                """).setParameter("scope", f.scope.name()).setParameter("id", f.id).getSingleResult()).longValue());
    }

    private String scopeColumn(Fixture f) {
        return f.scope == ScopeType.TEAM ? "team_id" : "organization_id";
    }

    private static String body(MvcResult result) {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }


    private Fixture createFixture(ScopeType scope, Mutation mutation) {
        return new TransactionTemplate(manager).execute(status -> {
            String slug = "schedule-race-" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
            Long id = scope == ScopeType.TEAM
                    ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long actor = insertUser(slug + "@example.org");
            MembershipTestHelper.insertMembership(em, actor, scope, id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, actor, "ADMIN", scope == ScopeType.TEAM ? id : null,
                    scope == ScopeType.ORGANIZATION ? id : null);
            ScheduleEntity schedule = null;
            if (mutation != Mutation.CREATE) {
                schedule = ScheduleEntity.builder()
                        .teamId(scope == ScopeType.TEAM ? id : null)
                        .organizationId(scope == ScopeType.ORGANIZATION ? id : null)
                        .title("既存予定").startAt(LocalDateTime.of(2030, 6, 5, 10, 0))
                        .endAt(LocalDateTime.of(2030, 6, 5, 12, 0))
                        .eventType(EventType.EVENT).visibility(ScheduleVisibility.MEMBERS_ONLY)
                        .minViewRole(MinViewRole.MEMBER_PLUS).status(ScheduleStatus.SCHEDULED)
                        .createdBy(actor).build();
                em.persist(schedule);
            }
            return new Fixture(scope, id, slug, actor, schedule == null ? null : schedule.getId());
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
        // commit後の実イベント処理を終えてからこの試験の行を取り除く。
        await().atMost(Duration.ofSeconds(15)).until(() -> eventPool.getActiveCount() == 0
                && eventPool.getThreadPoolExecutor().getQueue().isEmpty());
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            assertThat(parentRows(f, "")).hasSize(1);
            em.createNativeQuery("DELETE FROM activity_results WHERE scope_type=:scope AND scope_id=:id")
                    .setParameter("scope", f.scope.name()).setParameter("id", f.id).executeUpdate();
            em.createNativeQuery("DELETE FROM activity_feed WHERE scope_type=:scope AND scope_id=:id")
                    .setParameter("scope", f.scope.name()).setParameter("id", f.id).executeUpdate();
            em.createNativeQuery("DELETE FROM schedule_targets WHERE schedule_id IN "
                            + "(SELECT id FROM schedules WHERE " + scopeColumn(f) + "=:id)")
                    .setParameter("id", f.id).executeUpdate();
            em.createNativeQuery("DELETE FROM schedules WHERE " + scopeColumn(f) + "=:id")
                    .setParameter("id", f.id).executeUpdate();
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

    private record Fixture(ScopeType scope, Long id, String slug, Long actor, Long schedule) {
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
                                + "VALUES (:email, :emailLookup, 'SCHEDULERACE', 'テスト', 'SCHEDULERACE テスト', 'ACTIVE', "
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
