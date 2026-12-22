package com.mannschaft.app.supporter;

import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.service.MembershipGrantService;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.support.test.LockDataPageResidency;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.scopecontent.AbstractSupporterScopeIT;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import com.mannschaft.app.supporter.service.SupporterService;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261010-1127 検分（高）: サポーターの自己登録と SUPPORTER 招待の承諾の競合（実 MySQL・実スレッド）。
 *
 * <p>自己登録の冒頭の在籍判定（非ロック読み）を通った後に、招待の承諾が同じ利用者の在籍を作ってコミットしても、
 * 自己登録は users 行・スコープ行をロックした後に在籍行をロック付きで読み直し、409 {@code SUPPORTER_002} にする。
 * 在籍と PENDING 申請（またはサポーターの二重在籍）が併存しない。</p>
 *
 * <p>順序づけ（sleep を使わない）: 招待の承諾（{@code MembershipGrantService#grantRole}。users 行 → 在籍）を取引の中で止め、
 * 自己登録を Controller と同じ順で走らせ、自己登録が申請者の users 行のロック待ちに入ったことを
 * {@code performance_schema.data_lock_waits} で観測してから承諾をコミットする。各組み合わせを {@value #REPEAT} 回繰り返す
 * （デッドロックは例外として失敗に出る）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1127 検分: 自己登録と SUPPORTER 招待の承諾の競合")
class SupporterSelfRegistrationInviteRaceIT extends AbstractSupporterScopeIT {

    static final int REPEAT = 10;

    @Autowired private SupporterService supporterService;
    @Autowired private MembershipGrantService membershipGrantService;
    @Autowired private PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    @Autowired private ContentVisibilityChecker contentVisibilityChecker;
    @Autowired private TeamService teamService;
    @Autowired private OrganizationService organizationService;

    record Case(Scope scope, boolean autoApprove) {
        @Override
        public String toString() {
            return scope + " autoApprove=" + autoApprove;
        }
    }

    static Stream<Case> cases() {
        List<Case> cases = new ArrayList<>();
        for (Scope scope : Scope.values()) {
            for (boolean auto : new boolean[]{true, false}) {
                cases.add(new Case(scope, auto));
            }
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("招待の承諾が先に users 行を握っている間の自己登録は、承諾のコミットを待って 409 SUPPORTER_002。申請も二重在籍も作られない")
    void 招待承諾が先なら自己登録は409(Case c) throws Exception {
        RoleSeedSupport.ensureCanonical(jdbc, "SUPPORTER");
        Long supporterRole = jdbc.queryForObject("SELECT id FROM roles WHERE name = 'SUPPORTER'", Long.class);
        setAutoApprove(c.scope(), c.autoApprove());
        Long admin = fixture.user(c.scope(), Actor.ADMIN);
        for (int i = 0; i < REPEAT; i++) {
            Long applicant = newUser();
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Future<Object> invite = holdInTransaction(() -> membershipGrantService.grantRole(c.scope().name(),
                    fixture.scopeId(c.scope()), applicant, supporterRole, admin, "INVITE_TOKEN"), held, release);
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                Future<Object> registration = async(() -> register(c.scope(), applicant));
                awaitUsersRowLockWait(applicant, registration);
                release.countDown();
                assertThat(errorCodeOf(invite)).as("%s 回目 %d 承諾", c, i).isNull();
                assertThat(errorCodeOf(registration)).as("%s 回目 %d 自己登録", c, i).isEqualTo("SUPPORTER_002");
            } finally {
                release.countDown();
            }
            assertThat(allApplications(c.scope(), applicant)).as("%s 回目 %d 申請", c, i).isZero();
            assertThat(activeMemberships(c.scope(), applicant)).as("%s 回目 %d 在籍は招待の 1 件だけ", c, i)
                    .isEqualTo(1);
        }
    }

    /** Controller（follow の入口）と同じ順で自己登録する。 */
    private Object register(Scope scope, Long userId) {
        Long scopeId = fixture.scopeId(scope);
        if (scope == Scope.TEAM) {
            contentVisibilityChecker.assertCanView(ReferenceType.TEAM, scopeId, userId);
            teamService.assertSupporterEnabled(scopeId);
        } else {
            contentVisibilityChecker.assertCanView(ReferenceType.ORGANIZATION, scopeId, userId);
            organizationService.assertSupporterEnabled(scopeId);
        }
        return PlatformAccountAffiliationPolicy.callJudged(platformAccountAffiliationPolicy.judge(List.of(userId)),
                () -> supporterService.follow(userId, scope.name(), scopeId));
    }

    /** 申請者の users 行のロックを待つ取引が 1 本以上になるまで待つ（相手が先に終わったら失敗）。 */
    private void awaitUsersRowLockWait(Long userId, Future<?> contender) throws Exception {
        String sql = "SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits w "
                + "JOIN performance_schema.data_locks l "
                + "ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                + "WHERE l.OBJECT_SCHEMA = DATABASE() AND l.LOCK_TYPE = 'RECORD' AND l.OBJECT_NAME = 'users' "
                + "AND (l.LOCK_DATA = ? OR l.LOCK_DATA LIKE CONCAT('%, ', ?))";
        String id = String.valueOf(userId);
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             PreparedStatement statement = root.prepareStatement(sql)) {
            statement.setString(1, id);
            statement.setString(2, id);
            await("users の行のロック待ちに入る")
                    .atMost(Duration.ofSeconds(30))
                    .pollInterval(Duration.ofMillis(20))
                    .failFast("ロック待ちに入る前に処理が終わった（users 行のロックで直列化されていない）", contender::isDone)
                    .until(() -> {
                        LockDataPageResidency.touch(root, "users", userId);
                        try (ResultSet rs = statement.executeQuery()) {
                            return rs.next() && rs.getInt(1) >= 1;
                        }
                    });
        }
    }
}
