package com.mannschaft.app.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.event.entity.EventAttendanceMode;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventDelegationEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.event.repository.EventDelegationRepository;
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
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class EventProxyCheckinScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    @Autowired private EventRepository events;
    @Autowired private EventDelegationRepository delegations;
    @Autowired private UserRepository users;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private static boolean insertsProxyCheckin(String sql) {
        return sql.toLowerCase(Locale.ROOT).stripLeading().startsWith("insert into event_checkins ");
    }

    private enum Actor { ADMIN, DELEGATE }

    static Stream<Arguments> cases() {
        return Stream.of(ScopeLifecycleKind.values())
                .flatMap(kind -> Stream.of(Actor.values()).map(actor -> Arguments.of(kind, actor)));
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("イベントの代理チェックインの認可後に親削除が先行すると保存しない")
    void deletionFirst(ScopeLifecycleKind kind, Actor actor) throws Exception {
        Fixture fixture = seed(kind);
        try {
            var deleted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                if ((insertsProxyCheckin(sql)
                        || sql.toLowerCase(Locale.ROOT).stripLeading().startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(transactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                response = mutate(fixture, actor);
            }
            assertThat(deleted).as("イベントの代理チェックインの書き込み直前に親スコープを論理削除した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo("EVENT_001");
            assertState(fixture, actor, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("イベントの代理チェックインの保存が先行すると親削除は共通行で待つ")
    void writeFirst(ScopeLifecycleKind kind, Actor actor) throws Exception {
        Fixture fixture = seed(kind);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    EventProxyCheckinScopeLifecycleIT::insertsProxyCheckin, () -> mutate(fixture, actor), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(201);
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertState(fixture, actor, true);
        } finally {
            cleanup(fixture);
        }
    }

    private MockHttpServletResponse mutate(Fixture fixture, Actor actor) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                actorId(fixture, actor).toString(), null, List.of()));
        try {
            return mvc.perform(request(HttpMethod.POST, "/api/v1/events/" + fixture.eventId()
                            + "/delegations/" + fixture.delegationId() + "/checkin"))
                    .andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private Long actorId(Fixture fixture, Actor actor) {
        return actor == Actor.ADMIN ? fixture.admin() : fixture.delegate();
    }

    private Fixture seed(ScopeLifecycleKind kind) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "ev-proxy-race-" + UUID.randomUUID().toString().substring(0, 12);
            boolean team = kind == ScopeLifecycleKind.TEAM;
            Long parent = team ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long admin = createUser(slug + "-admin@example.com");
            MembershipTestHelper.insertMembership(em, admin, ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team ? parent : null, team ? null : parent);

            Long delegator = createUser(slug + "-delegator@example.com");
            Long delegate = createUser(slug + "-delegate@example.com");
            MembershipTestHelper.insertMembership(em, delegator, ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, delegate, ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            EventEntity event = events.saveAndFlush(EventEntity.builder()
                    .scopeType(EventScopeType.valueOf(kind.name())).scopeId(parent).slug(slug)
                    .status(EventStatus.REGISTRATION_OPEN).visibility(EventVisibility.MEMBERS_ONLY)
                    .attendanceMode(EventAttendanceMode.NONE).allowProxyAttendance(true).createdBy(admin).build());
            EventDelegationEntity delegation = EventDelegationEntity.builder()
                    .eventId(event.getId()).delegatorId(delegator).delegateId(delegate)
                    .teamId(team ? parent : null).organizationId(team ? null : parent).build();
            delegation.accept();
            var saved = delegations.saveAndFlush(delegation);
            return new Fixture(kind, parent, slug, event.getId(), saved.getId(), admin, delegator, delegate);
        });
    }

    private Long createUser(String email) {
        return users.saveAndFlush(UserEntity.builder().email(email).lastName("イベント").firstName("試験")
                .displayName("イベントの代理チェックイン試験").status(UserEntity.UserStatus.ACTIVE).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private void assertState(Fixture fixture, Actor actor, boolean wrote) {
        var checkins = jdbc.query("""
                SELECT roll_call_user_id, checked_in_by, checkin_type
                FROM event_checkins WHERE event_id = ?
                """, (row, index) -> new RecordedCheckin(row.getLong(1), row.getLong(2), row.getString(3)),
                fixture.eventId());
        if (wrote) {
            assertThat(checkins).containsExactly(new RecordedCheckin(
                    fixture.delegator(), actorId(fixture, actor), "PROXY"));
        } else {
            assertThat(checkins).isEmpty();
        }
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
                jdbc.update("DELETE FROM event_checkins WHERE event_id = ?", fixture.eventId());
                jdbc.update("DELETE FROM event_delegations WHERE event_id = ?", fixture.eventId());
                jdbc.update("DELETE FROM events WHERE id = ? AND slug = ?", fixture.eventId(), fixture.slug());
                jdbc.update("DELETE FROM memberships WHERE user_id IN (?, ?, ?) AND scope_type = ? AND scope_id = ?",
                        fixture.admin(), fixture.delegator(), fixture.delegate(), fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        fixture.admin(), fixture.parentId());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parentId());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.parentId(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id IN (?, ?, ?)", fixture.admin(), fixture.delegator(), fixture.delegate());
            });
        }
    }

    private record RecordedCheckin(Long delegatorId, Long operatorId, String type) {}

    private record Fixture(ScopeLifecycleKind kind, Long parentId, String slug, Long eventId, UUID delegationId,
                           Long admin, Long delegator, Long delegate) {
        String parentTable() {
            return kind == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String parentColumn() {
            return kind == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }
    }
}
