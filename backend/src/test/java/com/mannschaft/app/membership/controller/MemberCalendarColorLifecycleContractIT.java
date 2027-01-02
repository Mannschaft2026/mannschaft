package com.mannschaft.app.membership.controller;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.entity.ScopeMemberCalendarSettingEntity;
import com.mannschaft.app.membership.repository.ScopeMemberCalendarSettingRepository;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.service.OrganizationService;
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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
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
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/** 実認可・設定保存・親削除を独立した MySQL トランザクションで競合させる。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MemberCalendarColorLifecycleContractIT extends AbstractMySqlIntegrationTest {

    private static final String INITIAL_COLOR = "#7C3AED";
    private static final String NEW_COLOR = "#2563EB";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private UserRepository users;
    @Autowired private ScopeMemberCalendarSettingRepository settings;
    @PersistenceContext private EntityManager em;

    private enum Operation {
        OVERRIDE("insert into scope_member_calendar_settings"),
        RESET("delete from scope_member_calendar_settings");

        private final String dml;

        Operation(String dml) {
            this.dml = dml;
        }

        boolean matches(String sql) {
            return sql.stripLeading().startsWith(dml);
        }
    }

    static Stream<Arguments> scopesAndOperations() {
        return Stream.of(ScopeLifecycleKind.values())
                .flatMap(scope -> Stream.of(Operation.values()).map(operation -> Arguments.of(scope, operation)));
    }

    @ParameterizedTest
    @MethodSource("scopesAndOperations")
    @DisplayName("認可後に親削除が先行するとカレンダー色を書き換えない")
    void deletionFirst(ScopeLifecycleKind scope, Operation operation) throws Exception {
        Fixture fixture = seed(scope, operation);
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
                response = changeColor(fixture, operation);
            }
            assertThat(deleted).as("色のDMLまたは共通ロックを取得する直前に親削除を確定した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1);
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(objectMapper.readTree(new String(response.getContentAsByteArray(), StandardCharsets.UTF_8))
                    .path("error").path("code").asText()).isEqualTo(fixture.team() ? "TEAM_001" : "ORG_001");
            assertThat(savedColor(fixture)).isEqualTo(operation == Operation.RESET ? INITIAL_COLOR : null);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("scopesAndOperations")
    @DisplayName("カレンダー色の書き込みが先行すると親削除は同じ共通ロックで確定を待つ")
    void writeFirst(ScopeLifecycleKind scope, Operation operation) throws Exception {
        Fixture fixture = seed(scope, operation);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    operation::matches, () -> changeColor(fixture, operation), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(savedColor(fixture)).isEqualTo(operation == Operation.OVERRIDE ? NEW_COLOR : null);
            assertThat(deletedParents(fixture)).isEqualTo(1);
        } finally {
            cleanup(fixture);
        }
    }

    private MockHttpServletResponse changeColor(Fixture fixture, Operation operation) {
        String path = "/api/v1/" + fixture.parentTable() + "/" + fixture.slug()
                + "/members/" + fixture.member() + "/calendar-color";
        var request = operation == Operation.OVERRIDE
                ? patch(path).contentType(MediaType.APPLICATION_JSON).content("{\"calendarColor\":\"" + NEW_COLOR + "\"}")
                : delete(path);
        try {
            return mvc.perform(request.with(user(fixture.admin().toString()))).andReturn().getResponse();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Fixture seed(ScopeLifecycleKind scope, Operation operation) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "color-race-" + UUID.randomUUID().toString().substring(0, 16);
            Long id;
            if (scope == ScopeLifecycleKind.TEAM) {
                id = TeamOrgFixtureHelper.insertTeam(em, slug, slug);
            } else {
                OrganizationEntity organization = OrganizationEntity.builder().name(slug).slug(slug)
                        .orgType(OrganizationEntity.OrgType.OTHER)
                        .visibility(OrganizationEntity.Visibility.PUBLIC)
                        .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                        .supporterEnabled(true).lifecycleStatus(OrganizationEntity.LifecycleStatus.ACTIVE).build();
                em.persist(organization);
                id = organization.getId();
            }
            Long admin = createUser(slug + "-admin@example.com");
            Long member = createUser(slug + "-member@example.com");
            Fixture fixture = new Fixture(scope, id, slug, admin, member);
            MembershipTestHelper.insertMembership(em, admin, fixture.scopeType(), id, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, member, fixture.scopeType(), id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", fixture.team() ? id : null,
                    fixture.team() ? null : id);
            if (operation == Operation.RESET) {
                settings.saveAndFlush(ScopeMemberCalendarSettingEntity.builder().scopeType(fixture.scopeType())
                        .scopeId(id).userId(member).calendarColor(INITIAL_COLOR).build());
            }
            return fixture;
        });
    }

    private Long createUser(String email) {
        return users.saveAndFlush(UserEntity.builder().email(email).lastName("色").firstName("試練")
                .displayName("カレンダー色試練").status(UserEntity.UserStatus.ACTIVE)
                .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private String savedColor(Fixture fixture) {
        return settings.findByScopeTypeAndScopeIdAndUserId(fixture.scopeType(), fixture.id(), fixture.member())
                .map(ScopeMemberCalendarSettingEntity::getCalendarColor).orElse(null);
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.team()) {
            teams.deleteTeam(fixture.id(), fixture.admin());
        } else {
            organizations.deleteOrganization(fixture.id(), fixture.admin());
        }
    }

    private long deletedParents(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                        + " WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL",
                Long.class, fixture.id(), fixture.slug());
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.id(), fixture.scope().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("DELETE FROM scope_member_calendar_settings WHERE scope_type = ? AND scope_id = ? AND user_id = ?",
                        fixture.scope().name(), fixture.id(), fixture.member());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        fixture.admin(), fixture.id());
                jdbc.update("DELETE FROM memberships WHERE scope_type = ? AND scope_id = ? AND user_id IN (?, ?)",
                        fixture.scope().name(), fixture.id(), fixture.admin(), fixture.member());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.id());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.scope().name(), fixture.id());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.id(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id IN (?, ?)", fixture.admin(), fixture.member());
            });
        }
    }

    private record Fixture(ScopeLifecycleKind scope, Long id, String slug, Long admin, Long member) {
        boolean team() {
            return scope == ScopeLifecycleKind.TEAM;
        }

        ScopeType scopeType() {
            return ScopeType.valueOf(scope.name());
        }

        String parentTable() {
            return team() ? "teams" : "organizations";
        }

        String parentColumn() {
            return team() ? "team_id" : "organization_id";
        }
    }
}
