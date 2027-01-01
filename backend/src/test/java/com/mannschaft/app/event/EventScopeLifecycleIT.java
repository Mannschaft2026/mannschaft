package com.mannschaft.app.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.repository.EventRepository;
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
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class EventScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final String ORIGINAL_SUBTITLE = "イベントの初期状態";
    private static final String SAVED_SUBTITLE = "イベントの保存結果";

    @Autowired private EventRepository events;
    @Autowired private UserRepository users;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private enum Write {
        CREATE, UPDATE, OPEN_REGISTRATION;

        boolean matchesDml(String sql) {
            return sql.stripLeading().startsWith(this == CREATE ? "insert into events " : "update events ");
        }
    }

    private record Case(ScopeLifecycleKind kind, Write write) {
    }

    private static Stream<Case> cases() {
        return Arrays.stream(ScopeLifecycleKind.values())
                .flatMap(kind -> Arrays.stream(Write.values()).map(write -> new Case(kind, write)));
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("親削除が先なら認可済みの作成・更新・状態遷移でも保存しない")
    void deletionFirst(Case testCase) throws Exception {
        Fixture fixture = createFixture(testCase);
        try {
            var intercepted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.stripLeading().toLowerCase(Locale.ROOT);
                if ((normalized.startsWith("insert into scope_lifecycle_locks")
                        || testCase.write().matchesDml(normalized)) && intercepted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(transactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                response = write(fixture);
            }
            assertThat(intercepted).as("認可後の書き込み直前に親を削除した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1L);
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo("EVENT_001");
            if (testCase.write() == Write.CREATE) {
                assertThat(subtitles(fixture)).isEmpty();
            } else {
                assertThat(subtitles(fixture)).containsExactly(ORIGINAL_SUBTITLE);
                assertThat(status(fixture)).isEqualTo(EventStatus.PUBLISHED.name());
            }
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("作成・更新・状態遷移が先なら親削除はイベントの保存確定まで共通行で待つ")
    void writeFirst(Case testCase) throws Exception {
        Fixture fixture = createFixture(testCase);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    testCase.write()::matchesDml, () -> write(fixture), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(testCase.write() == Write.CREATE ? 201 : 200);
            assertThat(deletedParents(fixture)).isEqualTo(1L);
            assertThat(subtitles(fixture)).containsExactly(
                    testCase.write() == Write.OPEN_REGISTRATION ? ORIGINAL_SUBTITLE : SAVED_SUBTITLE);
            assertThat(status(fixture)).isEqualTo(switch (testCase.write()) {
                case CREATE -> EventStatus.DRAFT.name();
                case UPDATE -> EventStatus.PUBLISHED.name();
                case OPEN_REGISTRATION -> EventStatus.REGISTRATION_OPEN.name();
            });
        } finally {
            cleanup(fixture);
        }
    }

    private Fixture createFixture(Case testCase) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "event-race-" + UUID.randomUUID().toString().substring(0, 16);
            ScopeLifecycleKind kind = testCase.kind();
            boolean team = kind == ScopeLifecycleKind.TEAM;
            Long parent = team ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long user = users.saveAndFlush(UserEntity.builder()
                    .email(slug + "@example.com").lastName("イベント").firstName("管理者")
                    .displayName("イベント管理者").status(UserEntity.UserStatus.ACTIVE)
                    .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build()).getId();
            MembershipTestHelper.insertMembership(em, user, ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, user, "ADMIN", team ? parent : null, team ? null : parent);
            Long eventId = testCase.write() == Write.CREATE ? null : events.saveAndFlush(EventEntity.builder()
                    .scopeType(EventScopeType.valueOf(kind.name())).scopeId(parent).slug(slug)
                    .subtitle(ORIGINAL_SUBTITLE).status(EventStatus.PUBLISHED).createdBy(user).build()).getId();
            return new Fixture(testCase, parent, slug, user, eventId);
        });
    }

    private MockHttpServletResponse write(Fixture fixture) {
        String path = fixture.kind() == ScopeLifecycleKind.TEAM ? "/api/v1/teams/{scopeId}/events"
                : "/api/v1/organizations/{scopeId}/events";
        try {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(fixture.user().toString(), null, List.of()));
            MockHttpServletRequestBuilder request = switch (fixture.testCase().write()) {
                case CREATE -> post(path, fixture.parent()).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("slug", fixture.slug(), "subtitle", SAVED_SUBTITLE)));
                case UPDATE -> patch(path + "/{eventId}", fixture.parent(), fixture.eventId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("subtitle", SAVED_SUBTITLE)));
                case OPEN_REGISTRATION -> post(path + "/{eventId}/open-registration", fixture.parent(), fixture.eventId());
            };
            return mockMvc.perform(request).andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException("イベントの HTTP 操作に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private List<String> subtitles(Fixture fixture) {
        return jdbc.queryForList("SELECT subtitle FROM events WHERE slug = ? AND scope_type = ? AND scope_id = ?",
                String.class, fixture.slug(), fixture.kind().name(), fixture.parent());
    }

    private String status(Fixture fixture) {
        return jdbc.queryForObject("SELECT status FROM events WHERE slug = ? AND scope_type = ? AND scope_id = ?",
                String.class, fixture.slug(), fixture.kind().name(), fixture.parent());
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.kind() == ScopeLifecycleKind.TEAM) {
            teams.deleteTeam(fixture.parent(), fixture.user());
        } else {
            organizations.deleteOrganization(fixture.parent(), fixture.user());
        }
    }

    private long deletedParents(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                + " WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL",
                Long.class, fixture.parent(), fixture.slug());
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.parent(), fixture.kind().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                        + " WHERE id = ? AND slug = ?", Long.class, fixture.parent(), fixture.slug())).isEqualTo(1L);
                jdbc.update("DELETE FROM chat_channels WHERE source_type = 'EVENT' AND source_id IN"
                        + " (SELECT id FROM events WHERE slug = ? AND scope_type = ? AND scope_id = ?)",
                        fixture.slug(), fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM events WHERE slug = ? AND scope_type = ? AND scope_id = ?",
                        fixture.slug(), fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                        fixture.user(), fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        fixture.user(), fixture.parent());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parent());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.parent(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.user());
            });
        }
    }

    private record Fixture(Case testCase, Long parent, String slug, Long user, Long eventId) {
        ScopeLifecycleKind kind() {
            return testCase.kind();
        }

        String parentTable() {
            return kind() == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String parentColumn() {
            return kind() == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }
    }
}
