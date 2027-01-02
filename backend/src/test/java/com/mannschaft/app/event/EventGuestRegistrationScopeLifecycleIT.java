package com.mannschaft.app.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.event.dto.CreateInviteTokenRequest;
import com.mannschaft.app.event.entity.EventAttendanceMode;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventTicketTypeEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.event.repository.EventTicketTypeRepository;
import com.mannschaft.app.event.service.EventInviteTokenService;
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
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class EventGuestRegistrationScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    @Autowired private EventRepository events;
    @Autowired private EventTicketTypeRepository ticketTypes;
    @Autowired private EventInviteTokenService invites;
    @Autowired private UserRepository users;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private static boolean insertsGuestRegistration(String sql) {
        return sql.toLowerCase(Locale.ROOT).stripLeading().startsWith("insert into event_registrations ");
    }

    @ParameterizedTest
    @EnumSource(ScopeLifecycleKind.class)
    @DisplayName("イベントのゲスト参加登録の認可後に親削除が先行すると保存しない")
    void deletionFirst(ScopeLifecycleKind kind) throws Exception {
        Fixture fixture = seed(kind);
        try {
            var deleted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                if ((insertsGuestRegistration(sql)
                        || sql.toLowerCase(Locale.ROOT).stripLeading().startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(transactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                response = mutate(fixture);
            }
            assertThat(deleted).as("イベントのゲスト参加登録の書き込み直前に親スコープを論理削除した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo("EVENT_001");
            assertState(fixture, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeLifecycleKind.class)
    @DisplayName("イベントのゲスト参加登録の保存が先行すると親削除は共通行で待つ")
    void writeFirst(ScopeLifecycleKind kind) throws Exception {
        Fixture fixture = seed(kind);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    EventGuestRegistrationScopeLifecycleIT::insertsGuestRegistration, () -> mutate(fixture), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(201);
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertState(fixture, true);
        } finally {
            cleanup(fixture);
        }
    }

    private MockHttpServletResponse mutate(Fixture fixture) {
        try {
            return mvc.perform(request(HttpMethod.POST,
                            "/api/v1/events/" + fixture.eventId() + "/registrations/guest")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsBytes(Map.of(
                                    "ticketTypeId", fixture.ticketTypeId(),
                                    "guestName", "ゲスト試験",
                                    "guestEmail", fixture.slug() + "-guest@example.com",
                                    "quantity", 1,
                                    "inviteToken", fixture.token()))))
                    .andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private Fixture seed(ScopeLifecycleKind kind) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "ev-guest-race-" + UUID.randomUUID().toString().substring(0, 12);
            boolean team = kind == ScopeLifecycleKind.TEAM;
            Long parent = team ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long admin = createUser(slug + "-admin@example.com");
            MembershipTestHelper.insertMembership(em, admin, ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team ? parent : null, team ? null : parent);

            EventEntity event = events.saveAndFlush(EventEntity.builder()
                    .scopeType(EventScopeType.valueOf(kind.name())).scopeId(parent).slug(slug)
                    .status(EventStatus.REGISTRATION_OPEN).visibility(EventVisibility.MEMBERS_ONLY)
                    .attendanceMode(EventAttendanceMode.REGISTRATION)
                    .maxCapacity(5).isApprovalRequired(false).createdBy(admin).build());
            Long ticketTypeId = ticketTypes.saveAndFlush(EventTicketTypeEntity.builder()
                    .eventId(event.getId()).name("一般").maxQuantity(5).build()).getId();
            String token = invites.createToken(event.getId(), admin, new CreateInviteTokenRequest("試験招待", 5, null))
                    .token();
            return new Fixture(kind, parent, slug, event.getId(), ticketTypeId, token, admin);
        });
    }

    private Long createUser(String email) {
        return users.saveAndFlush(UserEntity.builder().email(email).lastName("イベント").firstName("試験")
                .displayName("イベントのゲスト参加登録試験").status(UserEntity.UserStatus.ACTIVE).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private void assertState(Fixture fixture, boolean wrote) {
        int expected = wrote ? 1 : 0;
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM event_registrations WHERE event_id = ? AND guest_email = ?",
                Integer.class, fixture.eventId(), fixture.slug() + "-guest@example.com")).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT used_count FROM event_guest_invite_tokens WHERE event_id = ?",
                Integer.class, fixture.eventId())).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT issued_count FROM event_ticket_types WHERE id = ?",
                Integer.class, fixture.ticketTypeId())).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM event_tickets WHERE event_id = ?",
                Integer.class, fixture.eventId())).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT registration_count FROM events WHERE id = ?",
                Integer.class, fixture.eventId())).isEqualTo(expected);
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
                jdbc.update("DELETE FROM event_guest_invite_tokens WHERE event_id = ?", fixture.eventId());
                jdbc.update("DELETE FROM event_ticket_types WHERE event_id = ?", fixture.eventId());
                jdbc.update("DELETE FROM events WHERE id = ? AND slug = ?", fixture.eventId(), fixture.slug());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                        fixture.admin(), fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        fixture.admin(), fixture.parentId());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parentId());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.parentId(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.admin());
            });
        }
    }

    private record Fixture(ScopeLifecycleKind kind, Long parentId, String slug, Long eventId, Long ticketTypeId,
                           String token, Long admin) {
        String parentTable() {
            return kind == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String parentColumn() {
            return kind == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }
    }
}
