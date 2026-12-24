package com.mannschaft.app.supporter;

import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.service.MembershipGrantService;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.support.test.LockDataPageResidency;
import com.mannschaft.app.support.test.RoleSeedSupport;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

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
 *
 * <p>チームでは承諾の全経路（{@code POST /api/v1/invite/{token}/join}。claim の確保と、付与の取引での claim のロックを通る）
 * でも確かめる。付与の取引は users 行 → claim → チーム行（SUPPORTER 招待の 0159 の判定）の順にロックするので、チーム行を
 * 別の取引で排他に握って付与の取引をその手前で止める。組織の付与の取引には止められる途中のロック（チーム行に当たるもの）が無く、
 * 試験のためだけの差し込み口を本番コードに足さないため、組織は付与（{@code MembershipGrantService#grantRole}）を直接呼ぶ。</p>
 *
 * <p>CMP-261010-1128（AC-1128-27・検分 M-2）: 同じ型を限定公開 3 種（チーム {@code GUESTS_AND_ABOVE}・
 * {@code SUPPORTERS_AND_ABOVE}、組織 {@code PRIVATE}）× 自動承認の設定（限定公開は設定を見ずに PENDING）へ展開し、
 * 申請は実 HTTP 経路（{@code POST …/follow}。Controller の「閲覧できる、または入口資格」の事前検査を通る）で投げる。</p>
 * <ul>
 *   <li>招待が先: 招待の承諾が users 行を握っている間の申請は users 行のロック待ちに入り、承諾のコミット後に
 *       409 {@code SUPPORTER_002}・申請なし・在籍は招待の 1 件だけ。</li>
 *   <li>申請が先: 申請（MockMvc ごと）を取引の中で止め、招待の承諾（{@code POST /api/v1/invite/{token}/join}）が
 *       users 行のロック待ちに入ったことを観測してから申請をコミットする。申請は 201 PENDING、承諾は 200 で、
 *       逐次の場合と同じ「SUPPORTER 在籍 1 件と PENDING 1 件の併存」（D1 修正版・AC-1128-28 の前提）になる。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1127 検分: 自己登録と SUPPORTER 招待の承諾の競合")
class SupporterSelfRegistrationInviteRaceIT extends RestrictedSupporterItSupport {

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

    @ParameterizedTest(name = "autoApprove={0}")
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    @DisplayName("招待承諾の全経路（POST /invite/{token}/join。claim を確保し、付与の取引で claim をロックする）で、付与の取引が "
            + "users 行を握ってチーム行を待つ間の自己登録は、承諾のコミットを待って 409 SUPPORTER_002")
    void 招待承諾の全経路でも自己登録は409(boolean autoApprove) throws Exception {
        String token = issueSupporterInvite();
        setAutoApprove(Scope.TEAM, autoApprove);
        for (int i = 0; i < REPEAT; i++) {
            Long applicant = newUser();
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            // チーム行を排他で握り、承諾の付与の取引（users 行 → claim → チーム行の共有ロック）をチーム行の手前で止める。
            Future<Object> blocker = holdInTransaction(() -> em.createNativeQuery(
                    "SELECT id FROM teams WHERE id = :id FOR UPDATE").setParameter("id", fixture.teamId)
                    .getResultList(), held, release);
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                Future<Resp> accept = async(() -> performAs(
                        post("/api/v1/invite/{token}/join", token), applicant));
                awaitScopeRowLockWait(Scope.TEAM, accept);
                assertThat(usersRowLockedBy(applicant)).as("付与の取引が申請者の users 行を握ったまま待っている").isTrue();
                Future<Object> registration = async(() -> register(Scope.TEAM, applicant));
                awaitUsersRowLockWait(applicant, registration);
                release.countDown();
                assertThat(errorCodeOf(blocker)).isNull();
                Resp accepted = accept.get(60, TimeUnit.SECONDS);
                assertThat(accepted.status()).as("%s 回目 %d 承諾 %s", autoApprove, i, accepted).isEqualTo(200);
                assertThat(errorCodeOf(registration)).as("%s 回目 %d 自己登録", autoApprove, i).isEqualTo("SUPPORTER_002");
            } finally {
                release.countDown();
            }
            assertThat(allApplications(Scope.TEAM, applicant)).isZero();
            assertThat(activeMemberships(Scope.TEAM, applicant)).isEqualTo(1);
        }
    }

    // ───────── CMP-261010-1128 限定公開 3 種（AC-1128-27） ─────────

    record RestrictedCase(Restricted target, boolean autoApprove) {
        @Override
        public String toString() {
            return target + " autoApprove=" + autoApprove;
        }
    }

    static Stream<RestrictedCase> restrictedCases() {
        return restricted().flatMap(r -> Stream.of(new RestrictedCase(r, true), new RestrictedCase(r, false)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restrictedCases")
    @DisplayName("AC-1128-27 限定公開・招待が先: 招待の承諾が users 行を握っている間の申請（POST …/follow）は、承諾のコミットを待って "
            + "409 SUPPORTER_002。申請なし・在籍は招待の 1 件だけ")
    void 限定公開_招待承諾が先なら申請は409(RestrictedCase c) throws Exception {
        restrict(c.target());
        Scope scope = c.target().scope();
        setAutoApprove(scope, c.autoApprove());
        Long supporterRole = roleId("SUPPORTER");
        Long admin = fixture.user(scope, Actor.ADMIN);
        for (int i = 0; i < REPEAT; i++) {
            Long applicant = newUser();
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Future<Object> invite = holdInTransaction(() -> membershipGrantService.grantRole(scope.name(),
                    fixture.scopeId(scope), applicant, supporterRole, admin, "INVITE_TOKEN"), held, release);
            Resp resp;
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                Future<Resp> follow = async(() -> followAs(scope, applicant));
                awaitUsersRowLockWait(applicant, follow);
                release.countDown();
                assertThat(errorCodeOf(invite)).as("%s 回目 %d 承諾", c, i).isNull();
                resp = follow.get(60, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertThat(resp.status()).as("%s 回目 %d 申請 %s", c, i, resp).isEqualTo(409);
            assertThat(resp.code()).as("%s 回目 %d 申請", c, i).isEqualTo("SUPPORTER_002");
            assertThat(allApplications(scope, applicant)).as("%s 回目 %d 申請", c, i).isZero();
            assertThat(activeSupporterMemberships(scope, applicant)).as("%s 回目 %d SUPPORTER 在籍", c, i).isEqualTo(1);
            assertThat(allMemberships(scope, applicant)).as("%s 回目 %d 在籍は招待の 1 件だけ", c, i).isEqualTo(1);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("restrictedCases")
    @DisplayName("AC-1128-27 限定公開・申請が先: 申請の取引が users 行を握っている間の招待の承諾（POST /invite/{token}/join）は、"
            + "申請のコミットを待って 200。申請は 201 PENDING のまま、SUPPORTER 在籍 1 件と PENDING 1 件が併存する（D1）")
    void 限定公開_申請が先なら招待承諾は待って併存(RestrictedCase c) throws Exception {
        restrict(c.target());
        Scope scope = c.target().scope();
        setAutoApprove(scope, c.autoApprove());
        String token = issueInvite(scope, "SUPPORTER");
        for (int i = 0; i < REPEAT; i++) {
            Long applicant = newUser();
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Future<Resp> follow = holdInTransaction(() -> followAs(scope, applicant), held, release);
            Resp followed;
            Resp accepted;
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                assertThat(follow.isDone()).as("申請は止めた位置で待っている").isFalse();
                Future<Resp> accept = async(() -> joinInvite(token, applicant));
                awaitUsersRowLockWait(applicant, accept);
                release.countDown();
                followed = follow.get(60, TimeUnit.SECONDS);
                accepted = accept.get(60, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertThat(followed.status()).as("%s 回目 %d 申請 %s", c, i, followed).isEqualTo(201);
            assertThat(followed.data().path("status").asText()).as("%s 回目 %d 申請", c, i).isEqualTo("PENDING");
            assertThat(accepted.status()).as("%s 回目 %d 承諾 %s", c, i, accepted).isEqualTo(200);
            assertThat(applications(scope, applicant, "PENDING")).as("%s 回目 %d PENDING", c, i).isEqualTo(1);
            assertThat(allApplications(scope, applicant)).as("%s 回目 %d 申請は 1 行", c, i).isEqualTo(1);
            assertThat(activeSupporterMemberships(scope, applicant)).as("%s 回目 %d SUPPORTER 在籍", c, i).isEqualTo(1);
            assertThat(allMemberships(scope, applicant)).as("%s 回目 %d 在籍は招待の 1 件だけ", c, i).isEqualTo(1);
        }
    }

    private String issueSupporterInvite() throws Exception {
        RoleSeedSupport.ensureCanonical(jdbc, "SUPPORTER");
        Long roleId = jdbc.queryForObject("SELECT id FROM roles WHERE name = 'SUPPORTER'", Long.class);
        Resp issued = perform(post("/api/v1/teams/{slug}/invite-tokens", fixture.teamSlug)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"roleId\":" + roleId + ",\"expiresIn\":\"7d\",\"maxUses\":null}"), Scope.TEAM, Actor.ADMIN);
        assertThat(issued.status()).as("%s", issued).isEqualTo(201);
        return issued.data().path("token").asText();
    }

    /** 申請者の users 行に排他ロックが与えられているか（付与の取引が握っている）。 */
    private boolean usersRowLockedBy(Long userId) throws Exception {
        String sql = "SELECT COUNT(*) FROM performance_schema.data_locks WHERE OBJECT_SCHEMA = DATABASE() "
                + "AND OBJECT_NAME = 'users' AND LOCK_TYPE = 'RECORD' AND LOCK_STATUS = 'GRANTED' "
                + "AND LOCK_MODE LIKE 'X%' AND (LOCK_DATA = ? OR LOCK_DATA LIKE CONCAT('%, ', ?))";
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             PreparedStatement statement = root.prepareStatement(sql)) {
            statement.setString(1, String.valueOf(userId));
            statement.setString(2, String.valueOf(userId));
            LockDataPageResidency.touch(root, "users", userId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getInt(1) >= 1;
            }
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
}
