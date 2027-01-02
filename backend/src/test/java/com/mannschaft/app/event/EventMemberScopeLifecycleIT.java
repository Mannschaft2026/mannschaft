package com.mannschaft.app.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.event.entity.EventAttendanceMode;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventRsvpResponseEntity;
import com.mannschaft.app.event.entity.EventTicketTypeEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.event.repository.EventRsvpResponseRepository;
import com.mannschaft.app.event.repository.EventTicketTypeRepository;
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
import org.springframework.http.MediaType;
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
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class EventMemberScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final String ORIGINAL_RESPONSE = "MAYBE";
    private static final String SAVED_RESPONSE = "NOT_ATTENDING";
    private static final String ORIGINAL_COMMENT = "Initial reply";
    private static final String SAVED_COMMENT = "Saved reply";

    @Autowired private EventRepository events;
    @Autowired private EventRsvpResponseRepository responses;
    @Autowired private EventTicketTypeRepository ticketTypes;
    @Autowired private UserRepository users;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private enum Operation {
        REGISTER("insert into event_registrations ", 201),
        SUBMIT_RSVP("insert into event_rsvp_responses ", 201),
        UPDATE_RSVP("update event_rsvp_responses ", 200);

        private final String dml;
        private final int status;

        Operation(String dml, int status) {
            this.dml = dml;
            this.status = status;
        }

        boolean matches(String sql) {
            return sql.toLowerCase(Locale.ROOT).stripLeading().startsWith(dml);
        }
    }

    static Stream<Arguments> operations() {
        return Stream.of(ScopeLifecycleKind.values())
                .flatMap(scope -> Stream.of(Operation.values()).map(operation -> Arguments.of(scope, operation)));
    }

    @ParameterizedTest
    @MethodSource("operations")
    @DisplayName("イベント参加登録・RSVPの認可後に親削除が先行すると保存しない")
    void deletionFirst(ScopeLifecycleKind kind, Operation operation) throws Exception {
        Fixture fixture = seed(kind, operation);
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
            assertThat(deleted).as("イベント参加書き込み直前に親スコープを論理削除した").isTrue();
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
    @MethodSource("operations")
    @DisplayName("イベント参加登録・RSVPの保存が先行すると親削除は共通行で待つ")
    void writeFirst(ScopeLifecycleKind kind, Operation operation) throws Exception {
        Fixture fixture = seed(kind, operation);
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
        String rsvp = "/api/v1/" + fixture.parentTable() + "/" + fixture.parentId() + "/events/"
                + fixture.eventId() + "/rsvp-responses";
        String path = switch (operation) {
            case REGISTER -> "/api/v1/events/" + fixture.eventId() + "/registrations";
            case SUBMIT_RSVP -> rsvp;
            case UPDATE_RSVP -> rsvp + "/me";
        };
        var body = operation == Operation.REGISTER
                ? Map.of("ticketTypeId", fixture.ticketTypeId(), "quantity", 1, "note", SAVED_COMMENT)
                : Map.of("response", SAVED_RESPONSE, "comment", SAVED_COMMENT);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(fixture.member().toString(), null, List.of()));
        try {
            return mvc.perform(request(operation == Operation.UPDATE_RSVP ? HttpMethod.PUT : HttpMethod.POST, path)
                            .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsBytes(body)))
                    .andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private Fixture seed(ScopeLifecycleKind kind, Operation operation) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "event-join-race-" + UUID.randomUUID().toString().substring(0, 12);
            boolean team = kind == ScopeLifecycleKind.TEAM;
            Long parent = team ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long admin = createUser(slug + "-admin@example.com");
            Long member = createUser(slug + "-member@example.com");
            MembershipTestHelper.insertMembership(em, admin, ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, member, ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team ? parent : null, team ? null : parent);

            EventEntity event = events.saveAndFlush(EventEntity.builder()
                    .scopeType(EventScopeType.valueOf(kind.name())).scopeId(parent).slug(slug)
                    .status(EventStatus.REGISTRATION_OPEN).visibility(EventVisibility.MEMBERS_ONLY)
                    .attendanceMode(operation == Operation.REGISTER ? EventAttendanceMode.REGISTRATION : EventAttendanceMode.RSVP)
                    .maxCapacity(5).isApprovalRequired(false).createdBy(admin).build());
            Long ticketTypeId = null;
            if (operation == Operation.REGISTER) {
                ticketTypeId = ticketTypes.saveAndFlush(EventTicketTypeEntity.builder()
                        .eventId(event.getId()).name("Member admission").maxQuantity(5).build()).getId();
            }
            if (operation == Operation.UPDATE_RSVP) {
                responses.saveAndFlush(EventRsvpResponseEntity.builder()
                        .eventId(event.getId()).userId(member).response(ORIGINAL_RESPONSE).comment(ORIGINAL_COMMENT).build());
            }
            return new Fixture(kind, parent, slug, event.getId(), ticketTypeId, admin, member);
        });
    }

    private Long createUser(String email) {
        return users.saveAndFlush(UserEntity.builder().email(email).lastName("イベント").firstName("試験")
                .displayName("イベント参加試験").status(UserEntity.UserStatus.ACTIVE).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private void assertState(Fixture fixture, Operation operation, boolean wrote) {
        if (operation == Operation.REGISTER) {
            int expected = wrote ? 1 : 0;
            assertThat(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM event_registrations WHERE event_id = ? AND user_id = ? AND status = 'APPROVED'",
                    Integer.class, fixture.eventId(), fixture.member())).isEqualTo(expected);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM event_tickets WHERE event_id = ? AND ticket_type_id = ?",
                    Integer.class, fixture.eventId(), fixture.ticketTypeId())).isEqualTo(expected);
            assertThat(jdbc.queryForObject("SELECT issued_count FROM event_ticket_types WHERE id = ?",
                    Integer.class, fixture.ticketTypeId())).isEqualTo(expected);
            assertThat(jdbc.queryForObject("SELECT registration_count FROM events WHERE id = ?",
                    Integer.class, fixture.eventId())).isEqualTo(expected);
            return;
        }

        var replies = jdbc.query("SELECT response, comment FROM event_rsvp_responses WHERE event_id = ? AND user_id = ?",
                (row, index) -> new Reply(row.getString(1), row.getString(2)), fixture.eventId(), fixture.member());
        if (wrote) {
            assertThat(replies).containsExactly(new Reply(SAVED_RESPONSE, SAVED_COMMENT));
        } else if (operation == Operation.UPDATE_RSVP) {
            assertThat(replies).containsExactly(new Reply(ORIGINAL_RESPONSE, ORIGINAL_COMMENT));
        } else {
            assertThat(replies).isEmpty();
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
                jdbc.update("DELETE FROM event_tickets WHERE event_id = ?", fixture.eventId());
                jdbc.update("DELETE FROM event_registrations WHERE event_id = ?", fixture.eventId());
                jdbc.update("DELETE FROM event_ticket_types WHERE event_id = ?", fixture.eventId());
                jdbc.update("DELETE FROM event_rsvp_responses WHERE event_id = ?", fixture.eventId());
                jdbc.update("DELETE FROM events WHERE id = ? AND slug = ?", fixture.eventId(), fixture.slug());
                jdbc.update("DELETE FROM memberships WHERE user_id IN (?, ?) AND scope_type = ? AND scope_id = ?",
                        fixture.admin(), fixture.member(), fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        fixture.admin(), fixture.parentId());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parentId());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.parentId(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id IN (?, ?)", fixture.admin(), fixture.member());
            });
        }
    }

    private record Reply(String response, String comment) {}

    private record Fixture(ScopeLifecycleKind kind, Long parentId, String slug, Long eventId, Long ticketTypeId,
                           Long admin, Long member) {
        String parentTable() {
            return kind == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String parentColumn() {
            return kind == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }
    }
}
