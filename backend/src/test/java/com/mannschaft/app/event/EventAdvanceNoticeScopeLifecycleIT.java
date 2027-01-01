package com.mannschaft.app.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.event.entity.EventAttendanceMode;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventRsvpResponseEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.event.listener.EventAdvanceNoticeNotificationListener;
import com.mannschaft.app.event.repository.EventRsvpResponseRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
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
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class EventAdvanceNoticeScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final int MINUTES_LATE = 12;
    private static final String ABSENCE_REASON = "PERSONAL_REASON";

    @MockitoBean private EventAdvanceNoticeNotificationListener notifications;

    @Autowired private EventRepository events;
    @Autowired private EventRsvpResponseRepository responses;
    @Autowired private UserRepository users;
    @Autowired private TeamService teams;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private enum Operation {
        LATE("late-notice"),
        ABSENCE("absence-notice");

        private final String path;

        Operation(String path) {
            this.path = path;
        }

        boolean matches(String sql) {
            return sql.toLowerCase(Locale.ROOT).stripLeading().startsWith("update event_rsvp_responses ");
        }
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    @DisplayName("チームイベントの事前連絡の認可後に親削除が先行すると保存しない")
    void deletionFirst(Operation operation) throws Exception {
        Fixture fixture = seed();
        try {
            var deleted = new AtomicBoolean();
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
            assertThat(deleted).as("事前連絡の書き込み直前に親スコープを論理削除した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo("EVENT_001");
            assertState(fixture, operation, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    @DisplayName("チームイベントの事前連絡の保存が先行すると親削除は共通行で待つ")
    void writeFirst(Operation operation) throws Exception {
        Fixture fixture = seed();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    operation::matches, () -> mutate(fixture, operation), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(201);
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertState(fixture, operation, true);
        } finally {
            cleanup(fixture);
        }
    }

    private MockHttpServletResponse mutate(Fixture fixture, Operation operation) {
        String path = "/api/v1/teams/" + fixture.teamId() + "/events/" + fixture.eventId()
                + "/rsvp-responses/" + operation.path;
        var body = operation == Operation.LATE
                ? Map.of("userId", fixture.member(), "expectedArrivalMinutesLate", MINUTES_LATE)
                : Map.of("userId", fixture.member(), "absenceReason", ABSENCE_REASON);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(fixture.member().toString(), null, List.of()));
        try {
            return mvc.perform(request(HttpMethod.POST, path)
                            .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsBytes(body)))
                    .andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private Fixture seed() {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "event-notice-race-" + UUID.randomUUID().toString().substring(0, 12);
            Long teamId = TeamOrgFixtureHelper.insertTeam(em, slug, slug);
            Long admin = createUser(slug + "-admin@example.com");
            Long member = createUser(slug + "-member@example.com");
            MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamId, null);

            EventEntity event = events.saveAndFlush(EventEntity.builder()
                    .scopeType(EventScopeType.TEAM).scopeId(teamId).slug(slug)
                    .status(EventStatus.REGISTRATION_OPEN).visibility(EventVisibility.MEMBERS_ONLY)
                    .attendanceMode(EventAttendanceMode.RSVP).createdBy(admin).build());
            responses.saveAndFlush(EventRsvpResponseEntity.builder()
                    .eventId(event.getId()).userId(member).response("ATTENDING").build());
            return new Fixture(teamId, slug, event.getId(), admin, member);
        });
    }

    private Long createUser(String email) {
        return users.saveAndFlush(UserEntity.builder().email(email).lastName("イベント").firstName("試験")
                .displayName("イベント参加試験").status(UserEntity.UserStatus.ACTIVE).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private void assertState(Fixture fixture, Operation operation, boolean wrote) {
        var notices = jdbc.query("""
                SELECT response, expected_arrival_minutes_late, advance_absence_reason
                FROM event_rsvp_responses WHERE event_id = ? AND user_id = ?
                """, (row, index) -> new Notice(row.getString(1), row.getObject(2, Integer.class), row.getString(3)),
                fixture.eventId(), fixture.member());
        Notice expected = !wrote ? new Notice("ATTENDING", null, null)
                : operation == Operation.LATE ? new Notice("ATTENDING", MINUTES_LATE, null)
                : new Notice("NOT_ATTENDING", null, ABSENCE_REASON);
        assertThat(notices).containsExactly(expected);
    }

    private void deleteParent(Fixture fixture) {
        teams.deleteTeam(fixture.teamId(), fixture.admin());
    }

    private long deletedParents(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM teams WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL",
                Long.class, fixture.teamId(), fixture.slug());
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE team_id = ? AND event_type = 'TEAM_DELETED'",
                        Long.class, fixture.teamId())).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("DELETE FROM event_rsvp_responses WHERE event_id = ?", fixture.eventId());
                jdbc.update("DELETE FROM events WHERE id = ? AND slug = ?", fixture.eventId(), fixture.slug());
                jdbc.update("DELETE FROM memberships WHERE user_id IN (?, ?) AND scope_type = ? AND scope_id = ?",
                        fixture.admin(), fixture.member(), "TEAM", fixture.teamId());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND team_id = ?",
                        fixture.admin(), fixture.teamId());
                jdbc.update("DELETE FROM audit_logs WHERE team_id = ?", fixture.teamId());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "TEAM", fixture.teamId());
                jdbc.update("DELETE FROM teams WHERE id = ? AND slug = ?",
                        fixture.teamId(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id IN (?, ?)", fixture.admin(), fixture.member());
            });
        }
    }

    private record Notice(String response, Integer minutesLate, String absenceReason) {}

    private record Fixture(Long teamId, String slug, Long eventId, Long admin, Long member) {}
}
