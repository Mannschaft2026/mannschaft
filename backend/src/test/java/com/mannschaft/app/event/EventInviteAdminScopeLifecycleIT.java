package com.mannschaft.app.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.event.entity.EventAttendanceMode;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventGuestInviteTokenEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.event.repository.EventGuestInviteTokenRepository;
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
class EventInviteAdminScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    @Autowired private EventRepository events;
    @Autowired private EventGuestInviteTokenRepository tokens;
    @Autowired private UserRepository users;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private enum Operation {
        CREATE("insert into", 201),
        DEACTIVATE("update", 200);

        private final String statement;
        private final int status;

        Operation(String statement, int status) {
            this.statement = statement;
            this.status = status;
        }

        boolean matches(String sql) {
            return sql.toLowerCase(Locale.ROOT).stripLeading().startsWith(statement + " event_guest_invite_tokens ");
        }
    }

    static Stream<Arguments> operations() {
        return Stream.of(ScopeLifecycleKind.values())
                .flatMap(scope -> Stream.of(Operation.values()).map(operation -> Arguments.of(scope, operation)));
    }

    @ParameterizedTest
    @MethodSource("operations")
    @DisplayName("招待の発行・無効化の認可後に親削除が先行すると保存しない")
    void deletionFirst(ScopeLifecycleKind kind, Operation operation) throws Exception {
        Fixture fixture = seed(kind);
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
            assertThat(deleted).as("招待の発行・無効化直前に親スコープを論理削除した").isTrue();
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
    @DisplayName("招待の発行・無効化が先行すると親削除は共通行で待つ")
    void writeFirst(ScopeLifecycleKind kind, Operation operation) throws Exception {
        Fixture fixture = seed(kind);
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
        String base = "/api/v1/events/" + fixture.eventId() + "/invite-tokens";
        String path = operation == Operation.CREATE ? base : base + "/" + fixture.tokenId() + "/deactivate";
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(fixture.admin().toString(), null, List.of()));
        try {
            var httpRequest = request(HttpMethod.POST, path);
            if (operation == Operation.CREATE) {
                httpRequest.contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(Map.of("label", "追加", "maxUses", 5)));
            }
            return mvc.perform(httpRequest).andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private Fixture seed(ScopeLifecycleKind kind) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "ev-invite-race-" + UUID.randomUUID().toString().substring(0, 12);
            boolean team = kind == ScopeLifecycleKind.TEAM;
            Long parent = team ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long admin = createUser(slug + "-admin@example.com");
            MembershipTestHelper.insertMembership(em, admin, ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team ? parent : null, team ? null : parent);

            EventEntity event = events.saveAndFlush(EventEntity.builder()
                    .scopeType(EventScopeType.valueOf(kind.name())).scopeId(parent).slug(slug)
                    .status(EventStatus.REGISTRATION_OPEN).visibility(EventVisibility.MEMBERS_ONLY)
                    .attendanceMode(EventAttendanceMode.REGISTRATION).createdBy(admin).build());
            String fixtureHash = UUID.randomUUID().toString().replace("-", "")
                    + UUID.randomUUID().toString().replace("-", "");
            Long tokenId = tokens.saveAndFlush(EventGuestInviteTokenEntity.builder()
                    .eventId(event.getId()).tokenHash(fixtureHash).label("最初").maxUses(5).createdBy(admin).build()).getId();
            return new Fixture(kind, parent, slug, event.getId(), tokenId, admin);
        });
    }

    private Long createUser(String email) {
        return users.saveAndFlush(UserEntity.builder().email(email).lastName("イベント").firstName("試験")
                .displayName("イベント招待試験").status(UserEntity.UserStatus.ACTIVE).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private void assertState(Fixture fixture, Operation operation, boolean wrote) {
        List<Token> actual = jdbc.query("""
                SELECT label, is_active FROM event_guest_invite_tokens WHERE event_id = ? ORDER BY id
                """, (row, index) -> new Token(row.getString(1), row.getBoolean(2)), fixture.eventId());
        List<Token> expected = wrote ? switch (operation) {
            case CREATE -> List.of(new Token("最初", true), new Token("追加", true));
            case DEACTIVATE -> List.of(new Token("最初", false));
        } : List.of(new Token("最初", true));
        assertThat(actual).containsExactlyElementsOf(expected);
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
                jdbc.update("DELETE FROM event_guest_invite_tokens WHERE event_id = ?", fixture.eventId());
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

    private record Token(String label, boolean active) {}

    private record Fixture(ScopeLifecycleKind kind, Long parentId, String slug, Long eventId, Long tokenId, Long admin) {
        String parentTable() {
            return kind == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String parentColumn() {
            return kind == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }
    }
}
