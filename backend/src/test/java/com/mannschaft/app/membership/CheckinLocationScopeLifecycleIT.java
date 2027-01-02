package com.mannschaft.app.membership;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.entity.CheckinLocationEntity;
import com.mannschaft.app.membership.repository.CheckinLocationRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** 実認可・チェックイン拠点保存・親削除を独立した MySQL トランザクションで競合させる。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class CheckinLocationScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private TeamService teams;
    @Autowired private UserRepository users;
    @Autowired private CheckinLocationRepository locations;
    @PersistenceContext private EntityManager em;

    private static final String ORIGINAL_NAME = "Before deletion";
    private static final String UPDATED_NAME = "After write";

    private enum Operation {
        CREATE(HttpMethod.POST, "insert into checkin_locations ", 201),
        UPDATE(HttpMethod.PUT, "update checkin_locations ", 200),
        DELETE(HttpMethod.DELETE, "update checkin_locations ", 200);

        private final HttpMethod method;
        private final String dml;
        private final int status;

        Operation(HttpMethod method, String dml, int status) {
            this.method = method;
            this.dml = dml;
            this.status = status;
        }

        boolean matches(String sql) {
            return sql.stripLeading().startsWith(dml);
        }
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    @DisplayName("認可後にチーム削除が先行するとチェックイン拠点を変更しない")
    void deletionFirst(Operation operation) throws Exception {
        Fixture fixture = seed(operation);
        try {
            AtomicBoolean deleted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((operation.matches(normalized) || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    TransactionTemplate deletion = new TransactionTemplate(transactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                response = mutate(fixture, operation);
            }
            assertThat(deleted).as("拠点のDMLまたは共通ロックを取得する直前にチーム削除を確定した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(objectMapper.readTree(new String(response.getContentAsByteArray(), StandardCharsets.UTF_8))
                    .path("error").path("code").asText()).isEqualTo("TEAM_001");
            assertLocationState(fixture, operation, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    @DisplayName("チェックイン拠点の保存が先行するとチーム削除は共通ロックで確定を待つ")
    void writeFirst(Operation operation) throws Exception {
        Fixture fixture = seed(operation);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    operation::matches, () -> mutate(fixture, operation), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(operation.status);
            assertLocationState(fixture, operation, true);
            assertThat(deletedParents(fixture)).isEqualTo(1);
        } finally {
            cleanup(fixture);
        }
    }

    private MockHttpServletResponse mutate(Fixture fixture, Operation operation) {
        String base = "/api/v1/teams/" + fixture.id() + "/checkin-locations";
        var request = request(operation.method, operation == Operation.CREATE ? base : base + "/" + fixture.locationId())
                .with(user(fixture.admin().toString()));
        if (operation == Operation.CREATE) {
            request.contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"" + UPDATED_NAME + "\"}");
        } else if (operation == Operation.UPDATE) {
            request.contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"" + UPDATED_NAME + "\",\"isActive\":false,\"autoCompleteReservation\":false}");
        }
        try {
            return mvc.perform(request).andReturn().getResponse();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Fixture seed(Operation operation) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "checkin-race-" + UUID.randomUUID().toString().substring(0, 16);
            Long id = TeamOrgFixtureHelper.insertTeam(em, slug, slug);
            Long admin = users.saveAndFlush(UserEntity.builder().email(slug + "@example.com")
                    .lastName("チェックイン").firstName("試験").displayName("チェックイン試験")
                    .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo")
                    .build()).getId();
            MembershipTestHelper.insertMembership(em, admin, com.mannschaft.app.membership.domain.ScopeType.TEAM,
                    id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", id, null);
            Long locationId = null;
            if (operation != Operation.CREATE) {
                locationId = locations.saveAndFlush(CheckinLocationEntity.builder()
                        .scopeType(ScopeType.TEAM).scopeId(id).createdBy(admin).name(ORIGINAL_NAME)
                        .locationCode(UUID.randomUUID().toString()).locationSecret("fixture-checkin-secret")
                        .isActive(true).autoCompleteReservation(true).build()).getId();
            }
            return new Fixture(id, slug, admin, locationId);
        });
    }

    private void assertLocationState(Fixture fixture, Operation operation, boolean wrote) {
        if (operation == Operation.CREATE) {
            var names = jdbc.queryForList("SELECT name FROM checkin_locations WHERE scope_type = 'TEAM' AND scope_id = ?",
                    String.class, fixture.id());
            if (wrote) {
                assertThat(names).containsExactly(UPDATED_NAME);
            } else {
                assertThat(names).isEmpty();
            }
            return;
        }
        var state = jdbc.queryForObject(
                "SELECT name, is_active, auto_complete_reservation, deleted_at FROM checkin_locations WHERE id = ?",
                (row, index) -> new LocationState(row.getString(1), row.getBoolean(2), row.getBoolean(3),
                        row.getTimestamp(4) != null), fixture.locationId());
        boolean updated = wrote && operation == Operation.UPDATE;
        boolean deleted = wrote && operation == Operation.DELETE;
        assertThat(state).isEqualTo(new LocationState(updated ? UPDATED_NAME : ORIGINAL_NAME,
                !updated, !updated, deleted));
    }

    private void deleteParent(Fixture fixture) {
        teams.deleteTeam(fixture.id(), fixture.admin());
    }

    private long deletedParents(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM teams WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL",
                Long.class, fixture.id(), fixture.slug());
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE team_id = ? AND event_type = 'TEAM_DELETED'",
                        Long.class, fixture.id())).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("DELETE FROM checkin_locations WHERE scope_type = 'TEAM' AND scope_id = ?", fixture.id());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND team_id = ?", fixture.admin(), fixture.id());
                jdbc.update("DELETE FROM memberships WHERE scope_type = 'TEAM' AND scope_id = ? AND user_id = ?",
                        fixture.id(), fixture.admin());
                jdbc.update("DELETE FROM audit_logs WHERE team_id = ?", fixture.id());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, ScopeLifecycleKind.TEAM.name(), fixture.id());
                jdbc.update("DELETE FROM teams WHERE id = ? AND slug = ?", fixture.id(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.admin());
            });
        }
    }

    private record LocationState(String name, boolean active, boolean autoComplete, boolean deleted) {}

    private record Fixture(Long id, String slug, Long admin, Long locationId) {}
}
