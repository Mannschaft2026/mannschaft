package com.mannschaft.app.bulletin;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.survey.SurveyStatus;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.event.SurveyCreatedEvent;
import com.mannschaft.app.survey.event.SurveyStatusChangedEvent;
import com.mannschaft.app.survey.listener.SurveyBulletinThreadListener;
import com.mannschaft.app.survey.repository.SurveyRepository;
import com.mannschaft.app.team.service.TeamService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class SurveyBulletinThreadScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final String TITLE = "掲示板連携の検証";

    @Autowired private BulletinThreadRepository threads;
    @Autowired private SurveyRepository surveys;
    @Autowired private SurveyBulletinThreadListener listener;
    @Autowired private UserRepository users;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JdbcTemplate jdbc;
    @PersistenceContext private EntityManager em;

    private enum Action {
        CREATE("insert into bulletin_threads "),
        CLOSE("update bulletin_threads ");

        private final String dmlPrefix;

        Action(String dmlPrefix) {
            this.dmlPrefix = dmlPrefix;
        }

        boolean matches(String sql) {
            return sql.stripLeading().startsWith(dmlPrefix);
        }
    }

    private record Scenario(ScopeLifecycleKind kind, Action action) {
    }

    private static Stream<Scenario> cases() {
        return Arrays.stream(ScopeLifecycleKind.values()).flatMap(kind ->
                Arrays.stream(Action.values()).map(action -> new Scenario(kind, action)));
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("配信前に親削除が確定したイベントはスレッドを変更しない")
    void deletionBeforeDispatch(Scenario scenario) {
        var fixture = prepare(scenario);
        try {
            new TransactionTemplate(transactions).executeWithoutResult(status -> deleteParent(fixture));
            dispatch(fixture);
            assertThat(deletedParentCount(fixture)).isEqualTo(1);
            assertThreadChange(fixture, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("配信処理の書き込み直前に親削除が確定すればスレッドを変更しない")
    void deletionFirst(Scenario scenario) {
        var fixture = prepare(scenario);
        try {
            var intercepted = new AtomicBoolean();
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.stripLeading().toLowerCase(Locale.ROOT);
                if ((normalized.startsWith("insert into scope_lifecycle_locks")
                        || scenario.action().matches(normalized)) && intercepted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(transactions);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                dispatch(fixture);
            }
            assertThat(intercepted).as("スレッド保存の直前に親を論理削除した").isTrue();
            assertThat(deletedParentCount(fixture)).isEqualTo(1);
            assertThreadChange(fixture, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("スレッド保存が先なら親削除が同じ共通行で確定を待つ")
    void writeFirst(Scenario scenario) throws Exception {
        var fixture = prepare(scenario);
        try (var executor = Executors.newFixedThreadPool(2)) {
            ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactions, em,
                    scenario.action()::matches, () -> {
                        dispatch(fixture);
                        return null;
                    }, () -> deleteParent(fixture));
            assertThat(deletedParentCount(fixture)).isEqualTo(1);
            assertThreadChange(fixture, true);
        } finally {
            cleanup(fixture);
        }
    }

    private Fixture prepare(Scenario scenario) {
        return new TransactionTemplate(transactions).execute(status -> {
            boolean team = scenario.kind() == ScopeLifecycleKind.TEAM;
            String kind = scenario.kind().name();
            String slug = "survey-bul-" + UUID.randomUUID().toString().substring(0, 18);
            Long parentId = team ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long userId = users.saveAndFlush(UserEntity.builder()
                    .email(slug + "@example.com").lastName("アンケート").firstName("管理者").displayName("管理者")
                    .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo")
                    .build()).getId();
            MembershipTestHelper.insertMembership(em, userId,
                    com.mannschaft.app.membership.domain.ScopeType.valueOf(kind), parentId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, userId, "ADMIN", team ? parentId : null, team ? null : parentId);
            boolean closes = scenario.action() == Action.CLOSE;
            Long surveyId = surveys.saveAndFlush(SurveyEntity.builder()
                    .scopeType(kind).scopeId(parentId).createdBy(userId).title(TITLE)
                    .status(closes ? SurveyStatus.CLOSED : SurveyStatus.DRAFT).build()).getId();
            if (closes) {
                threads.saveAndFlush(BulletinThreadEntity.builder()
                        .scopeType(ScopeType.valueOf(kind)).scopeId(parentId).title(TITLE).body("")
                        .sourceType("SURVEY").sourceId(surveyId).build());
            }
            return new Fixture(scenario, parentId, slug, userId, surveyId);
        });
    }

    private void dispatch(Fixture fixture) {
        // コミット済みイベントを配送する段階から、実リスナーと実サービスを同じ試験接続で実行する。
        SurveyBulletinThreadListener consumer = AopTestUtils.getUltimateTargetObject(listener);
        switch (fixture.scenario().action()) {
            case CREATE -> consumer.onSurveyCreated(new SurveyCreatedEvent(
                    fixture.surveyId(), fixture.kind().name(), fixture.parentId(), TITLE));
            case CLOSE -> consumer.onSurveyStatusChanged(new SurveyStatusChangedEvent(
                    fixture.surveyId(), SurveyStatus.CLOSED));
        }
    }

    private void assertThreadChange(Fixture fixture, boolean written) {
        var rows = jdbc.queryForList("""
                SELECT is_locked FROM bulletin_threads
                WHERE source_type = 'SURVEY' AND source_id = ? AND scope_type = ? AND scope_id = ?
                """, Boolean.class, fixture.surveyId(), fixture.kind().name(), fixture.parentId());
        if (fixture.scenario().action() == Action.CREATE) {
            assertThat(rows).hasSize(written ? 1 : 0);
        } else {
            assertThat(rows).containsExactly(written);
        }
    }

    private int deletedParentCount(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                + " WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL", Integer.class, fixture.parentId(), fixture.slug());
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.kind() == ScopeLifecycleKind.TEAM) {
            teams.deleteTeam(fixture.parentId(), fixture.userId());
        } else {
            organizations.deleteOrganization(fixture.parentId(), fixture.userId());
        }
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedParentCount(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.parentId(), fixture.kind().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                jdbc.update("DELETE FROM bulletin_threads WHERE source_type = 'SURVEY' AND source_id = ?",
                        fixture.surveyId());
                jdbc.update("DELETE FROM surveys WHERE id = ?", fixture.surveyId());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parentId());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        fixture.userId(), fixture.parentId());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                        fixture.userId(), fixture.kind().name(), fixture.parentId());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.parentId(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.userId());
            });
        }
    }

    private record Fixture(Scenario scenario, Long parentId, String slug, Long userId, Long surveyId) {
        ScopeLifecycleKind kind() {
            return scenario.kind();
        }

        String parentTable() {
            return kind() == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String parentColumn() {
            return kind() == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }
    }
}
