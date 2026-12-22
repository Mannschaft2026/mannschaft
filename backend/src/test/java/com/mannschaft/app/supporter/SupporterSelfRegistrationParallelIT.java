package com.mannschaft.app.supporter;

import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.support.test.scopecontent.AbstractSupporterScopeIT;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import com.mannschaft.app.supporter.service.SupporterService;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261010-1127 再検分（高）: 別利用者どうしの同時の自己登録（自動承認 ON）が、在籍の不存在範囲のロック
 * （REPEATABLE READ のロック読みが取るギャップロック）で互いの INSERT を待ち合い、デッドロックしないこと（実 MySQL・実スレッド）。
 *
 * <p>自己登録は申請者ごとの users 行で直列化し、在籍の再確認は READ COMMITTED の非ロック読みで行う（在籍行をロック読みしない）。
 * 別利用者の自己登録は互いのロックを一切待たない。</p>
 *
 * <ul>
 *   <li>順序づけ: 利用者 A の自己登録を在籍の INSERT まで進めてコミット前に止め、その間に利用者 B の自己登録が
 *       在籍・申請・users の行のロック待ちに入らず（{@code performance_schema.data_lock_waits} に待ちが現れず）コミットすることを
 *       確かめてから A をコミットする。
 *       ギャップロックを持ったまま INSERT する構造なら、B の INSERT が A のギャップロックを待つ。</li>
 *   <li>同時: 2 本を同じ合図で走らせ、両者が成功する（デッドロックの例外は失敗として出る）。</li>
 * </ul>
 * <p>各スコープ {@value #REPEAT} 回繰り返す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1127 再検分: 別利用者どうしの同時の自己登録（自動承認）はデッドロックしない")
class SupporterSelfRegistrationParallelIT extends AbstractSupporterScopeIT {

    static final int REPEAT = 10;

    @Autowired private SupporterService supporterService;
    @Autowired private PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    @Autowired private ContentVisibilityChecker contentVisibilityChecker;
    @Autowired private TeamService teamService;
    @Autowired private OrganizationService organizationService;

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("A の自己登録が在籍を INSERT したままコミット前でも、B の自己登録は在籍・申請・users の行のロックを待たずにコミットする。両者とも在籍 1 件")
    void 先行の取引を止めても後続は待たない(Scope scope) throws Exception {
        setAutoApprove(scope, true);
        TransactionTemplate readCommitted = readCommitted();
        for (int i = 0; i < REPEAT; i++) {
            Long a = newUser();
            Long b = newUser();
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Future<Object> first = async(() -> readCommitted.execute(t -> {
                Object result = register(scope, a);
                held.countDown();
                awaitRelease(release);
                return result;
            }));
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).as("A が在籍を INSERT した").isTrue();
                assertThat(activeMemberships(scope, a)).as("A は未コミット（別接続から見えない）").isZero();
                Future<Object> second = async(() -> register(scope, b));
                awaitCommittedWithoutLockWait(scope, b);
                assertThat(activeMemberships(scope, a)).as("A はまだ未コミット").isZero();
                release.countDown();
                assertThat(errorCodeOf(first)).as("%s 回目 %d A", scope, i).isNull();
                assertThat(errorCodeOf(second)).as("%s 回目 %d B", scope, i).isNull();
            } finally {
                release.countDown();
            }
            assertThat(activeMemberships(scope, a)).as("%s 回目 %d A の在籍", scope, i).isEqualTo(1);
            assertThat(activeMemberships(scope, b)).as("%s 回目 %d B の在籍", scope, i).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("2 本を同じ合図で同時に走らせても、デッドロックせず両者とも成功する")
    void 同時に走らせても両者成功(Scope scope) throws Exception {
        setAutoApprove(scope, true);
        for (int i = 0; i < REPEAT; i++) {
            Long a = newUser();
            Long b = newUser();
            CountDownLatch start = new CountDownLatch(1);
            Future<Object> first = async(() -> {
                start.await();
                return register(scope, a);
            });
            Future<Object> second = async(() -> {
                start.await();
                return register(scope, b);
            });
            start.countDown();
            assertThat(errorCodeOf(first)).as("%s 回目 %d A", scope, i).isNull();
            assertThat(errorCodeOf(second)).as("%s 回目 %d B", scope, i).isNull();
            assertThat(activeMemberships(scope, a)).isEqualTo(1);
            assertThat(activeMemberships(scope, b)).isEqualTo(1);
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

    /** 本番の自己登録の取引と同じ READ COMMITTED で外側の取引を開く（内側の follow は参加するので分離レベルを継ぐ）。 */
    private TransactionTemplate readCommitted() {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template;
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            assertThat(release.await(60, TimeUnit.SECONDS)).as("試練が取引を解放する").isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * 後続（B）の自己登録の取引がコミットされる（B の在籍が別接続から見える）まで待つ。その間に在籍・申請・users の行で
     * ロック待ちが現れたら（先行の取引のロックを待っている）、待ちの中身を添えて失敗させる。
     *
     * <p>チームでは B のコミット後の {@code TeamMemberCountListener}（AFTER_COMMIT・REQUIRES_NEW。チーム行を排他で取り
     * {@code member_count} を再集計する）が、A の持つチーム行の共有ロックを待つ。B の自己登録の取引はコミット済みで、A は B を
     * 待たないので循環しない（A のコミット後に進む）。この待ちは対象外とする。</p>
     */
    private void awaitCommittedWithoutLockWait(Scope scope, Long userId) throws Exception {
        String sql = "SELECT CONCAT(r.OBJECT_NAME, '.', IFNULL(r.INDEX_NAME, '-'), ' ', r.LOCK_MODE, ' [', "
                + "IFNULL(r.LOCK_DATA, ''), '] waits for ', b.LOCK_MODE, ' [', IFNULL(b.LOCK_DATA, ''), ']') "
                + "FROM performance_schema.data_lock_waits w "
                + "JOIN performance_schema.data_locks r "
                + "ON r.ENGINE = w.ENGINE AND r.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                + "JOIN performance_schema.data_locks b "
                + "ON b.ENGINE = w.ENGINE AND b.ENGINE_LOCK_ID = w.BLOCKING_ENGINE_LOCK_ID "
                + "WHERE r.OBJECT_SCHEMA = DATABASE() AND r.OBJECT_NAME IN ('memberships', 'supporter_applications', 'users')";
        List<String> waits = new java.util.ArrayList<>();
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             PreparedStatement statement = root.prepareStatement(sql)) {
            await("後続の自己登録がコミットされる")
                    .atMost(Duration.ofSeconds(30))
                    .pollInterval(Duration.ofMillis(10))
                    .until(() -> {
                        try (ResultSet rs = statement.executeQuery()) {
                            while (rs.next()) {
                                waits.add(rs.getString(1));
                            }
                        }
                        return !waits.isEmpty() || activeMemberships(scope, userId) == 1;
                    });
        }
        assertThat(waits).as("後続の自己登録が先行の取引のロックを待った").isEmpty();
    }
}
