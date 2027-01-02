package com.mannschaft.app.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.event.entity.EventAttendanceMode;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventRepository;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class EventDismissalScopeLifecycleIT extends AbstractMySqlIntegrationTest {



    @Autowired private EventRepository events;
    @Autowired private UserRepository users;
    @Autowired private TeamService teams;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private static boolean writesDismissal(String sql) {
        var normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
        return normalized.startsWith("update events ") && normalized.contains("dismissal_notification_sent_at");
    }

    @Test
    @DisplayName("チームイベントの解散通知の認可後に親削除が先行すると保存しない")
    void deletionFirst() throws Exception {
        Fixture fixture = seed();
        try {
            var deleted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                if ((writesDismissal(sql)
                        || sql.toLowerCase(Locale.ROOT).stripLeading().startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(transactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                response = sendDismissal(fixture);
            }
            assertThat(deleted).as("解散通知の書き込み直前に親スコープを論理削除した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo("EVENT_001");
            assertState(fixture, false);
        } finally {
            cleanup(fixture);
        }
    }

    @Test
    @DisplayName("チームイベントの解散通知の保存が先行すると親削除は共通行で待つ")
    void writeFirst() throws Exception {
        Fixture fixture = seed();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    EventDismissalScopeLifecycleIT::writesDismissal, () -> sendDismissal(fixture), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(201);
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertState(fixture, true);
        } finally {
            cleanup(fixture);
        }
    }

    private MockHttpServletResponse sendDismissal(Fixture fixture) {
        String path = "/api/v1/teams/" + fixture.teamId() + "/events/" + fixture.eventId() + "/dismissal";
        var body = Map.of("message", "解散しました", "notifyGuardians", false);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(fixture.admin().toString(), null, List.of()));
        try {
            return mvc.perform(post(path)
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
            String slug = "ev-dismiss-race-" + UUID.randomUUID().toString().substring(0, 12);
            Long teamId = TeamOrgFixtureHelper.insertTeam(em, slug, slug);
            Long admin = createUser(slug + "-admin@example.com");
            MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamId, null);

            // 配送先を作らず、共通のテスト構成で親削除と業務行の競合を確認する。
            EventEntity event = events.saveAndFlush(EventEntity.builder()
                    .scopeType(EventScopeType.TEAM).scopeId(teamId).slug(slug)
                    .status(EventStatus.REGISTRATION_OPEN).visibility(EventVisibility.MEMBERS_ONLY)
                    .attendanceMode(EventAttendanceMode.RSVP).build());
            return new Fixture(teamId, slug, event.getId(), admin);
        });
    }

    private Long createUser(String email) {
        return users.saveAndFlush(UserEntity.builder().email(email).lastName("イベント").firstName("試験")
                .displayName("イベント参加試験").status(UserEntity.UserStatus.ACTIVE).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private void assertState(Fixture fixture, boolean wrote) {
        var owner = jdbc.queryForObject("SELECT dismissal_notified_by FROM events WHERE id = ?",
                Long.class, fixture.eventId());
        var recorded = jdbc.queryForObject("SELECT dismissal_notification_sent_at IS NOT NULL FROM events WHERE id = ?",
                Boolean.class, fixture.eventId());
        assertThat(recorded).isEqualTo(wrote);
        assertThat(owner).isEqualTo(wrote ? fixture.admin() : null);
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
                jdbc.update("DELETE FROM events WHERE id = ? AND slug = ?", fixture.eventId(), fixture.slug());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                        fixture.admin(), "TEAM", fixture.teamId());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND team_id = ?",
                        fixture.admin(), fixture.teamId());
                jdbc.update("DELETE FROM audit_logs WHERE team_id = ?", fixture.teamId());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "TEAM", fixture.teamId());
                jdbc.update("DELETE FROM teams WHERE id = ? AND slug = ?",
                        fixture.teamId(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.admin());
            });
        }
    }

    private record Fixture(Long teamId, String slug, Long eventId, Long admin) {}
}
