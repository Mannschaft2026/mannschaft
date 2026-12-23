package com.mannschaft.app.supporter;

import com.mannschaft.app.support.test.LockDataPageResidency;
import com.mannschaft.app.support.test.scopecontent.AbstractSupporterScopeIT;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261010-1127 第3回検分（中）: 自己登録と申請の却下の競合（実 MySQL・実スレッド・HTTP）。
 *
 * <p>自己登録の取引は READ COMMITTED で、申請者の users 行 → スコープ行 → 申請・在籍の順にロックする。却下が申請者の users 行を
 * 取らずに PENDING → REJECTED をコミットすると、users 行を先に握った自己登録の重複検査が PENDING を見失って申請を INSERT し、
 * 申請の一意制約（scope_type, scope_id, user_id）違反で 500 になる。却下も申請行より先に申請者の users 行を取るので、
 * 却下は自己登録の終わりを待ち、自己登録は PENDING を見て 409 {@code SUPPORTER_001}、却下はその後に成功する。</p>
 *
 * <p>順序づけ（sleep を使わない）: 別の取引でスコープ行を排他に握り、自己登録を「users 行を取った後・スコープ行の手前」で止める
 * （{@code performance_schema.data_lock_waits} でスコープ行の待ちを観測）。続けて却下を走らせ、却下が申請者の users 行の
 * ロック待ちに入ったことを観測してから、スコープ行を放す。各スコープ {@value #REPEAT} 回繰り返す。</p>
 *
 * <p>逆順（第4回検分）: 却下が先に申請者の users 行を取って REJECTED にし、コミットの手前で止まる。その間に自己登録を走らせ、
 * 事前確認を通って申請者の users 行のロック待ちに入ったことを観測してから却下をコミットする。自己登録の重複判定は
 * 一意制約と同じ単位（ステータスを問わない）なので、REJECTED の行を見て 409 {@code SUPPORTER_001}（自動承認 ON なら申請を
 * 作らないので 201）。</p>
 *
 * <p>注: 試験の DB は {@code ddl-auto=create}（エンティティから作る）で、本番の一意制約 {@code uq_supporter_app} が無い。
 * 本番で 500（一意制約違反）になる誤りは、ここでは申請が 2 件できることとして現れる（申請 1 件の表明で検出する）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1127 第3回検分: 自己登録と申請の却下の競合は 409 SUPPORTER_001 で、500 にならない")
class SupporterSelfRegistrationRejectRaceIT extends AbstractSupporterScopeIT {

    static final int REPEAT = 5;

    @org.springframework.beans.factory.annotation.Autowired
    private com.mannschaft.app.supporter.service.SupporterService supporterService;

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("自己登録が users 行を握った後の却下は users 行を待ち、自己登録は 409 SUPPORTER_001、却下は成功（申請 1 件・REJECTED）")
    void 却下は自己登録を待つ(Scope scope) throws Exception {
        setAutoApprove(scope, false);
        String base = "/api/v1/" + scope.path() + "/" + fixture.slug(scope);
        for (int i = 0; i < REPEAT; i++) {
            Long applicant = newUser();
            Long applicationId = insertPending(scope, applicant);
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Future<Object> blocker = holdInTransaction(() -> em.createNativeQuery(
                    "SELECT id FROM " + table(scope) + " WHERE id = :id FOR UPDATE")
                    .setParameter("id", fixture.scopeId(scope)).getResultList(), held, release);
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                Future<Resp> registration = async(() -> performAs(post(base + "/follow"), applicant));
                awaitScopeRowLockWait(scope, registration);
                Future<Resp> reject = async(() -> perform(
                        post(base + "/supporter-applications/{id}/reject", applicationId), scope, Actor.ADMIN));
                awaitUsersRowLockWait(applicant, reject);
                release.countDown();
                assertThat(errorCodeOf(blocker)).isNull();
                Resp registered = registration.get(60, TimeUnit.SECONDS);
                assertThat(registered.status()).as("%s 回目 %d 自己登録 %s", scope, i, registered).isEqualTo(409);
                assertThat(registered.code()).isEqualTo("SUPPORTER_001");
                Resp rejected = reject.get(60, TimeUnit.SECONDS);
                assertThat(rejected.status()).as("%s 回目 %d 却下 %s", scope, i, rejected).isEqualTo(204);
            } finally {
                release.countDown();
            }
            assertThat(allApplications(scope, applicant)).as("%s 回目 %d 申請", scope, i).isEqualTo(1);
            assertThat(applications(scope, applicant, "REJECTED")).isEqualTo(1);
            assertThat(activeMemberships(scope, applicant)).isZero();
        }
    }

    @ParameterizedTest(name = "{0} autoApprove={1}")
    @org.junit.jupiter.params.provider.MethodSource("scopesAndAutoApprove")
    @DisplayName("却下が先に users 行を取り REJECTED をコミットした後に users 行を取った自己登録は、自動承認 OFF なら 409 SUPPORTER_001"
            + "（申請は REJECTED の 1 件のまま）、ON なら 201 で在籍 1 件。どちらも 500 にならない")
    void 却下が先なら自己登録は500にならない(Scope scope, boolean autoApprove) throws Exception {
        setAutoApprove(scope, autoApprove);
        String base = "/api/v1/" + scope.path() + "/" + fixture.slug(scope);
        for (int i = 0; i < REPEAT; i++) {
            Long applicant = newUser();
            Long applicationId = insertPending(scope, applicant);
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            // 却下を取引の中で済ませ（users 行 → 申請を REJECTED）、コミットの手前で止める。
            Future<Object> reject = holdInTransaction(() -> {
                supporterService.reject(applicationId, scope.name(), fixture.scopeId(scope));
                return null;
            }, held, release);
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                // 自己登録は事前確認（在籍なし）を通り、申請者の users 行で却下のコミットを待つ。
                Future<Resp> registration = async(() -> performAs(post(base + "/follow"), applicant));
                awaitUsersRowLockWait(applicant, registration);
                release.countDown();
                assertThat(errorCodeOf(reject)).as("%s 回目 %d 却下", scope, i).isNull();
                Resp registered = registration.get(60, TimeUnit.SECONDS);
                if (autoApprove) {
                    assertThat(registered.status()).as("%s 回目 %d 自己登録 %s", scope, i, registered).isEqualTo(201);
                    assertThat(activeMemberships(scope, applicant)).isEqualTo(1);
                } else {
                    assertThat(registered.status()).as("%s 回目 %d 自己登録 %s", scope, i, registered).isEqualTo(409);
                    assertThat(registered.code()).isEqualTo("SUPPORTER_001");
                    assertThat(activeMemberships(scope, applicant)).isZero();
                }
            } finally {
                release.countDown();
            }
            assertThat(allApplications(scope, applicant)).as("%s 回目 %d 申請", scope, i).isEqualTo(1);
            assertThat(applications(scope, applicant, "REJECTED")).isEqualTo(1);
        }
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> scopesAndAutoApprove() {
        return java.util.stream.Stream.of(Scope.values()).flatMap(scope -> java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of(scope, false),
                org.junit.jupiter.params.provider.Arguments.of(scope, true)));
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
                    .failFast("ロック待ちに入る前に却下が終わった（users 行のロックで直列化されていない）", contender::isDone)
                    .until(() -> {
                        LockDataPageResidency.touch(root, "users", userId);
                        try (ResultSet rs = statement.executeQuery()) {
                            return rs.next() && rs.getInt(1) >= 1;
                        }
                    });
        }
    }
}
