package com.mannschaft.app.team.controller;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.team.entity.TeamShiftSettingsEntity;
import com.mannschaft.app.team.repository.TeamShiftSettingsRepository;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/** 実認可・設定保存・親削除を独立した MySQL トランザクションで競合させる。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class TeamShiftSettingsScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private TeamService teams;
    @Autowired private UserRepository users;
    @Autowired private TeamShiftSettingsRepository settings;
    @PersistenceContext private EntityManager em;

    private enum Operation {
        INSERT("insert into team_shift_settings "),
        UPDATE("update team_shift_settings ");

        private final String dml;

        Operation(String dml) {
            this.dml = dml;
        }

        boolean matches(String sql) {
            return sql.stripLeading().startsWith(dml);
        }
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    @DisplayName("認可後にチーム削除が先行するとシフト設定を変更しない")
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
                response = mutate(fixture);
            }
            assertThat(deleted).as("設定のDMLまたは共通ロックを取得する直前にチーム削除を確定した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(objectMapper.readTree(new String(response.getContentAsByteArray(), StandardCharsets.UTF_8))
                    .path("error").path("code").asText()).isEqualTo("TEAM_001");
            var persisted = settings.findByTeamId(fixture.id());
            if (operation == Operation.INSERT) {
                assertThat(persisted).isEmpty();
            } else {
                assertThat(persisted).hasValueSatisfying(row -> {
                    assertThat(row.isReminder12hEnabled()).isFalse();
                    assertThat(row.isDeputyHourlyRateViewEnabled()).isFalse();
                });
            }
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    @DisplayName("シフト設定の保存が先行するとチーム削除は共通ロックで確定を待つ")
    void writeFirst(Operation operation) throws Exception {
        Fixture fixture = seed(operation);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    operation::matches, () -> mutate(fixture), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(settings.findByTeamId(fixture.id())).hasValueSatisfying(row -> {
                assertThat(row.isReminder12hEnabled()).isTrue();
                assertThat(row.isDeputyHourlyRateViewEnabled()).isTrue();
            });
            assertThat(deletedParents(fixture)).isEqualTo(1);
        } finally {
            cleanup(fixture);
        }
    }

    private MockHttpServletResponse mutate(Fixture fixture) {
        String path = "/api/v1/teams/" + fixture.slug() + "/shift-settings";
        var request = patch(path).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reminder12hEnabled\":true,\"deputyHourlyRateViewEnabled\":true}");
        try {
            return mvc.perform(request.with(user(fixture.admin().toString()))).andReturn().getResponse();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Fixture seed(Operation operation) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "shift-race-" + UUID.randomUUID().toString().substring(0, 16);
            Long id = TeamOrgFixtureHelper.insertTeam(em, slug, slug);
            Long admin = users.saveAndFlush(UserEntity.builder().email(slug + "@example.com")
                    .lastName("シフト").firstName("試験").displayName("シフト試験")
                    .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo")
                    .build()).getId();
            MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", id, null);
            if (operation == Operation.UPDATE) {
                settings.saveAndFlush(TeamShiftSettingsEntity.createDefault(id));
            }
            return new Fixture(id, slug, admin);
        });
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
                jdbc.update("DELETE FROM team_shift_settings WHERE team_id = ?", fixture.id());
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

    private record Fixture(Long id, String slug, Long admin) {}
}
