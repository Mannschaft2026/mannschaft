package com.mannschaft.app.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.event.entity.EventAttendanceMode;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventRegistrationEntity;
import com.mannschaft.app.event.entity.EventTicketEntity;
import com.mannschaft.app.event.entity.EventTicketTypeEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.event.repository.EventRegistrationRepository;
import com.mannschaft.app.event.repository.EventTicketRepository;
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
class EventRegistrationStateScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    @Autowired private EventRepository events;
    @Autowired private EventTicketTypeRepository ticketTypes;
    @Autowired private EventRegistrationRepository registrations;
    @Autowired private EventTicketRepository tickets;
    @Autowired private UserRepository users;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private enum Operation {
        APPROVE("approve", RegistrationStatus.APPROVED),
        REJECT("reject", RegistrationStatus.REJECTED),
        CANCEL("cancel", RegistrationStatus.CANCELLED);

        private final String path;
        private final RegistrationStatus finalState;

        Operation(String path, RegistrationStatus finalState) {
            this.path = path;
            this.finalState = finalState;
        }

        boolean matches(String sql) {
            return sql.toLowerCase(Locale.ROOT).stripLeading().startsWith("update event_registrations ");
        }

        RegistrationStatus initialState() {
            return this == CANCEL ? RegistrationStatus.APPROVED : RegistrationStatus.PENDING;
        }
    }

    static Stream<Arguments> operations() {
        return Stream.of(ScopeLifecycleKind.values())
                .flatMap(scope -> Stream.of(Operation.values()).map(operation -> Arguments.of(scope, operation)));
    }

    @ParameterizedTest
    @MethodSource("operations")
    @DisplayName("参加登録の状態変更の認可後に親削除が先行すると保存しない")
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
            assertThat(deleted).as("参加登録の状態変更直前に親スコープを論理削除した").isTrue();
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
    @DisplayName("参加登録の状態変更が先行すると親削除は共通行で待つ")
    void writeFirst(ScopeLifecycleKind kind, Operation operation) throws Exception {
        Fixture fixture = seed(kind, operation);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    operation::matches, () -> mutate(fixture, operation), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertState(fixture, operation, true);
        } finally {
            cleanup(fixture);
        }
    }

    private MockHttpServletResponse mutate(Fixture fixture, Operation operation) {
        String path = "/api/v1/events/" + fixture.eventId() + "/registrations/" + fixture.registrationId()
                + "/" + operation.path;
        Long actor = operation == Operation.CANCEL ? fixture.member() : fixture.admin();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(actor.toString(), null, List.of()));
        try {
            return mvc.perform(request(HttpMethod.POST, path)).andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private Fixture seed(ScopeLifecycleKind kind, Operation operation) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "event-state-race-" + UUID.randomUUID().toString().substring(0, 12);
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
                    .attendanceMode(EventAttendanceMode.REGISTRATION)
                    .maxCapacity(5).isApprovalRequired(false).createdBy(admin).build());
            var ticketType = ticketTypes.saveAndFlush(EventTicketTypeEntity.builder()
                    .eventId(event.getId()).name("参加券").maxQuantity(5).build());
            var registration = registrations.saveAndFlush(EventRegistrationEntity.builder().eventId(event.getId())
                    .userId(member).ticketTypeId(ticketType.getId()).status(operation.initialState()).build());
            if (operation == Operation.CANCEL) {
                tickets.saveAndFlush(EventTicketEntity.builder().eventId(event.getId())
                        .registrationId(registration.getId()).ticketTypeId(ticketType.getId())
                        .qrToken(UUID.randomUUID().toString()).ticketNumber(slug).build());
            }
            return new Fixture(kind, parent, slug, event.getId(), registration.getId(), admin, member);
        });
    }

    private Long createUser(String email) {
        return users.saveAndFlush(UserEntity.builder().email(email).lastName("イベント").firstName("試験")
                .displayName("イベント券種試験").status(UserEntity.UserStatus.ACTIVE).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private void assertState(Fixture fixture, Operation operation, boolean wrote) {
        assertThat(jdbc.queryForObject("SELECT status FROM event_registrations WHERE id = ? AND event_id = ?",
                String.class, fixture.registrationId(), fixture.eventId()))
                .isEqualTo((wrote ? operation.finalState : operation.initialState()).name());
        var statuses = jdbc.queryForList("SELECT status FROM event_tickets WHERE registration_id = ?",
                String.class, fixture.registrationId());
        switch (operation) {
            case APPROVE -> {
                if (wrote) {
                    assertThat(statuses).containsExactly(TicketStatus.VALID.name());
                } else {
                    assertThat(statuses).isEmpty();
                }
            }
            case REJECT -> assertThat(statuses).isEmpty();
            case CANCEL -> assertThat(statuses).containsExactly(
                    (wrote ? TicketStatus.CANCELLED : TicketStatus.VALID).name());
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

    private record Fixture(ScopeLifecycleKind kind, Long parentId, String slug, Long eventId, Long registrationId,
                           Long admin, Long member) {
        String parentTable() {
            return kind == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String parentColumn() {
            return kind == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }
    }
}
