package com.mannschaft.app.supporter;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.dto.BlockRequest;
import com.mannschaft.app.role.service.BlockService;
import com.mannschaft.app.role.service.MembershipGrantService;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261010-1128: サポーター申請の承認（個別・一括）と、ブロック・招待承諾・却下・本人取消・メンバー限定化の競合
 * （実 MySQL・実スレッド。AC-1128-19b・19c・19d、19e の HTTP で確かめられる部分）。
 *
 * <p>承認・一括承認・却下は両スコープとも、申請者の users を ID 順にロックしてから判定する（§2.3。高-1）。
 * 順序づけは、先行側を取引の中で止め（{@link #holdInTransaction}）、後続側が users 行（または チーム行）のロック待ちに
 * 入ったことを {@code performance_schema} で観測してから先行側をコミットする。先行側が HTTP の承認・却下・取消のときは、
 * MockMvc の呼び出しごと外側の取引に入れて止める（業務の {@code @Transactional} は外側に参加し、ロックはコミットまで保たれる）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1128 承認とブロック・招待承諾・却下・取消・メンバー限定化の競合（AC-1128-19b〜19e）")
class SupporterApprovalRaceIT extends RestrictedSupporterItSupport {

    static final int REPEAT = 5;

    @Autowired private BlockService blockService;
    @Autowired private MembershipGrantService membershipGrantService;

    static Stream<Arguments> scopesAndModes() {
        List<Arguments> list = new ArrayList<>();
        for (Scope scope : Scope.values()) {
            list.add(Arguments.of(scope, false));
            list.add(Arguments.of(scope, true));
        }
        return list.stream();
    }

    // ───────── 順序づけの部品 ─────────

    /** {@code first} を取引の中で止め、{@code second} が users 行のロック待ちに入ってから {@code first} をコミットする。 */
    private <A, B> Pair<A, B> firstHoldsUsers(Long userId, Callable<A> first, Callable<B> second) throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<A> firstFuture = holdInTransaction(first, held, release);
        try {
            assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(firstFuture.isDone()).as("先行側は止めた位置で待つ").isFalse();
            Future<B> secondFuture = async(second);
            awaitUsersRowLockWait(userId, secondFuture);
            release.countDown();
            return new Pair<>(firstFuture, secondFuture);
        } finally {
            release.countDown();
        }
    }

    /** 先行側・後続側の結果。 */
    record Pair<A, B>(Future<A> first, Future<B> second) {
        Resp firstResp() throws Exception {
            return (Resp) first.get(60, TimeUnit.SECONDS);
        }

        Resp secondResp() throws Exception {
            return (Resp) second.get(60, TimeUnit.SECONDS);
        }
    }

    private Resp approveOrBulk(Scope scope, boolean bulk, List<Long> ids) throws Exception {
        return bulk ? bulkApprove(scope, ids) : approve(scope, ids.get(0));
    }

    private Long supporterRoleId() {
        return roleId("SUPPORTER");
    }

    private void restrictForApproval(Scope scope) {
        setColumn(scope, "visibility", scope == Scope.TEAM ? "SUPPORTERS_AND_ABOVE" : "PRIVATE");
    }

    // ───────── AC-19b ブロックと承認 ─────────

    @ParameterizedTest(name = "{0} 一括={1}")
    @MethodSource("scopesAndModes")
    @DisplayName("AC-1128-19b: ブロックが先に users を握り承認が待つ → 承認は 403 TEAM_004、申請は PENDING（一括は全件）、在籍 0")
    void ブロックが先(Scope scope, boolean bulk) throws Exception {
        restrictForApproval(scope);
        for (int i = 0; i < REPEAT; i++) {
            Long blocked = newUser();
            Long other = newUser();
            Long blockedApp = insertPending(scope, blocked);
            Long otherApp = insertPending(scope, other);
            List<Long> ids = bulk ? List.of(otherApp, blockedApp) : List.of(blockedApp);
            Pair<Object, Resp> pair = firstHoldsUsers(blocked,
                    () -> blockService.blockUser(fixture.scopeId(scope), scope.name(), new BlockRequest(blocked, null),
                            fixture.user(scope, Actor.ADMIN)),
                    () -> approveOrBulk(scope, bulk, ids));
            assertThat(errorCodeOf(pair.first())).isNull();
            Resp resp = pair.secondResp();
            assertThat(resp.status()).as("%s 回目 %d %s", scope, i, resp).isEqualTo(403);
            assertThat(resp.code()).isEqualTo("TEAM_004");
            assertThat(applicationStatus(blockedApp)).isEqualTo("PENDING");
            assertThat(applicationStatus(otherApp)).as("一括は全件巻き戻し").isEqualTo("PENDING");
            assertThat(activeMemberships(scope, blocked) + activeMemberships(scope, other)).isZero();
        }
    }

    @ParameterizedTest(name = "{0} 一括={1}")
    @MethodSource("scopesAndModes")
    @DisplayName("AC-1128-19b: 承認が先 → 承認 204・在籍 1、続くブロックは除名で在籍を終える")
    void 承認が先でブロック(Scope scope, boolean bulk) throws Exception {
        restrictForApproval(scope);
        for (int i = 0; i < REPEAT; i++) {
            Long applicant = newUser();
            Long app = insertPending(scope, applicant);
            Pair<Resp, Resp> pair = firstHoldsUsers(applicant, () -> approveOrBulk(scope, bulk, List.of(app)),
                    () -> block(scope, applicant));
            assertThat(pair.firstResp().status()).as("承認 %s", pair.firstResp()).isEqualTo(204);
            assertThat(pair.secondResp().status()).as("ブロック %s", pair.secondResp()).isBetween(200, 299);
            awaitEventPoolIdle();
            assertThat(applicationStatus(app)).isEqualTo("APPROVED");
            assertThat(activeMemberships(scope, applicant)).as("除名で在籍が終わる").isZero();
        }
    }

    // ───────── AC-19b 招待承諾と承認 ─────────

    @ParameterizedTest(name = "{0} 一括={1}")
    @MethodSource("scopesAndModes")
    @DisplayName("AC-1128-19b: SUPPORTER 招待の承諾が先に users を握り承認が待つ → 承認 204、SUPPORTER 在籍は 1 行のまま、申請は APPROVED（D1）")
    void 招待承諾が先(Scope scope, boolean bulk) throws Exception {
        restrictForApproval(scope);
        for (int i = 0; i < REPEAT; i++) {
            Long applicant = newUser();
            Long app = insertPending(scope, applicant);
            Pair<Object, Resp> pair = firstHoldsUsers(applicant,
                    () -> membershipGrantService.grantRole(scope.name(), fixture.scopeId(scope), applicant,
                            supporterRoleId(), fixture.user(scope, Actor.ADMIN), "INVITE_TOKEN"),
                    () -> approveOrBulk(scope, bulk, List.of(app)));
            assertThat(errorCodeOf(pair.first())).isNull();
            Resp resp = pair.secondResp();
            assertThat(resp.status()).as("%s 回目 %d %s", scope, i, resp).isEqualTo(204);
            assertThat(activeSupporterMemberships(scope, applicant)).isEqualTo(1);
            assertThat(allMemberships(scope, applicant)).as("在籍の行を増やさない").isEqualTo(1);
            assertThat(applicationStatus(app)).isEqualTo("APPROVED");
        }
    }

    @ParameterizedTest(name = "{0} 一括={1}")
    @MethodSource("scopesAndModes")
    @DisplayName("AC-1128-19b: 承認が先 → 承認 204・在籍 1、続く招待承諾は 409 TEAM_003、在籍は増えず、その承諾による使用回数の純増なし")
    void 承認が先で招待承諾(Scope scope, boolean bulk) throws Exception {
        restrictForApproval(scope);
        String token = issueInvite(scope, "SUPPORTER");
        for (int i = 0; i < REPEAT; i++) {
            Long applicant = newUser();
            Long app = insertPending(scope, applicant);
            Long usedBefore = inviteUsedCount(token);
            Pair<Resp, Resp> pair = firstHoldsUsers(applicant, () -> approveOrBulk(scope, bulk, List.of(app)),
                    () -> joinInvite(token, applicant));
            assertThat(pair.firstResp().status()).as("承認 %s", pair.firstResp()).isEqualTo(204);
            Resp join = pair.secondResp();
            assertThat(join.status()).as("招待承諾 %s", join).isEqualTo(409);
            assertThat(join.code()).isEqualTo("TEAM_003");
            assertThat(activeSupporterMemberships(scope, applicant)).isEqualTo(1);
            assertThat(allMemberships(scope, applicant)).isEqualTo(1);
            assertThat(inviteUsedCount(token)).as("使用回数の純増なし").isEqualTo(usedBefore);
        }
    }

    // ───────── AC-19c 却下・取消と承認 ─────────

    @ParameterizedTest(name = "{0} 一括={1}")
    @MethodSource("scopesAndModes")
    @DisplayName("AC-1128-19c: 却下が先に users を握り承認が待つ → 承認 409 SUPPORTER_004、申請は REJECTED のまま、在籍 0")
    void 却下が先(Scope scope, boolean bulk) throws Exception {
        restrictForApproval(scope);
        for (int i = 0; i < REPEAT; i++) {
            Long applicant = newUser();
            Long app = insertPending(scope, applicant);
            Pair<Resp, Resp> pair = firstHoldsUsers(applicant, () -> reject(scope, app),
                    () -> approveOrBulk(scope, bulk, List.of(app)));
            assertThat(pair.firstResp().status()).as("却下 %s", pair.firstResp()).isEqualTo(204);
            Resp resp = pair.secondResp();
            assertThat(resp.status()).as("承認 %s", resp).isEqualTo(409);
            assertThat(resp.code()).isEqualTo("SUPPORTER_004");
            assertThat(applicationStatus(app)).as("上書きしない").isEqualTo("REJECTED");
            assertThat(activeMemberships(scope, applicant)).isZero();
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-19c: 承認が先に users を握り却下が待つ → 却下 409 SUPPORTER_004、申請は APPROVED")
    void 承認が先で却下(Scope scope) throws Exception {
        restrictForApproval(scope);
        for (int i = 0; i < REPEAT; i++) {
            Long applicant = newUser();
            Long app = insertPending(scope, applicant);
            Pair<Resp, Resp> pair = firstHoldsUsers(applicant, () -> approve(scope, app), () -> reject(scope, app));
            assertThat(pair.firstResp().status()).isEqualTo(204);
            assertThat(pair.secondResp().status()).as("却下 %s", pair.secondResp()).isEqualTo(409);
            assertThat(pair.secondResp().code()).isEqualTo("SUPPORTER_004");
            assertThat(applicationStatus(app)).isEqualTo("APPROVED");
        }
    }

    @ParameterizedTest(name = "{0} 一括={1}")
    @MethodSource("scopesAndModes")
    @DisplayName("AC-1128-19c: 本人の取消が先に users を握り承認が待つ → 承認 404 SUPPORTER_003、在籍 0")
    void 取消が先(Scope scope, boolean bulk) throws Exception {
        restrictForApproval(scope);
        for (int i = 0; i < REPEAT; i++) {
            Long applicant = newUser();
            Long app = insertPending(scope, applicant);
            Pair<Resp, Resp> pair = firstHoldsUsers(applicant, () -> unfollowAs(scope, applicant),
                    () -> approveOrBulk(scope, bulk, List.of(app)));
            assertThat(pair.firstResp().status()).as("取消 %s", pair.firstResp()).isEqualTo(204);
            Resp resp = pair.secondResp();
            assertThat(resp.status()).as("承認 %s", resp).isEqualTo(404);
            assertThat(resp.code()).isEqualTo("SUPPORTER_003");
            assertThat(activeMemberships(scope, applicant)).isZero();
            assertThat(applicationStatus(app)).isNull();
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-19c: 承認が先に users を握り取消が待つ → 承認 204、取消は SUPPORTER 在籍を終え、申請行は APPROVED のまま残る")
    void 承認が先で取消(Scope scope) throws Exception {
        restrictForApproval(scope);
        for (int i = 0; i < REPEAT; i++) {
            Long applicant = newUser();
            Long app = insertPending(scope, applicant);
            Pair<Resp, Resp> pair = firstHoldsUsers(applicant, () -> approve(scope, app),
                    () -> unfollowAs(scope, applicant));
            assertThat(pair.firstResp().status()).isEqualTo(204);
            assertThat(pair.secondResp().status()).as("取消 %s", pair.secondResp()).isEqualTo(204);
            assertThat(activeMemberships(scope, applicant)).isZero();
            assertThat(applicationStatus(app)).isEqualTo("APPROVED");
        }
    }

    // ───────── AC-19c メンバー限定化と解除・取消・承認（チーム） ─────────

    private Resp toMembersOnly() throws Exception {
        return perform(patchJson(Scope.TEAM, fixture.teamSlug, body("visibility", "MEMBERS_AND_ABOVE",
                "version", version(Scope.TEAM), "confirmSupporterRemoval", true)), Scope.TEAM, Actor.ADMIN);
    }

    private void resetTeam() {
        awaitEventPoolIdle();
        jdbc.update("UPDATE teams SET visibility = 'SUPPORTERS_AND_ABOVE', supporter_enabled = 1 WHERE id = ?",
                fixture.teamId);
    }

    @Test
    @DisplayName("AC-1128-19c (i): メンバー限定化がチーム行を握り、解除がチーム行の FOR SHARE で待つ → 解除は 404 SUPPORTER_007、終了時に SUPPORTER 在籍 0・PENDING 0")
    void メンバー限定化が先で解除() throws Exception {
        for (int i = 0; i < REPEAT; i++) {
            resetTeam();
            Long supporter = newUser();
            Long pending = newUser();
            tx.executeWithoutResult(t -> MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM,
                    fixture.teamId, RoleKind.SUPPORTER));
            insertPending(Scope.TEAM, pending);
            for (Long target : List.of(supporter, pending)) {
                CountDownLatch held = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                Future<Resp> change = holdInTransaction(this::toMembersOnly, held, release);
                Resp leave;
                try {
                    assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                    Future<Resp> unfollow = async(() -> unfollowAs(Scope.TEAM, target));
                    awaitScopeRowLockWait(Scope.TEAM, unfollow);
                    release.countDown();
                    assertThat(change.get(60, TimeUnit.SECONDS).status()).isEqualTo(200);
                    leave = unfollow.get(60, TimeUnit.SECONDS);
                } finally {
                    release.countDown();
                }
                assertThat(leave.status()).as("回目 %d %s", i, leave).isEqualTo(404);
                assertThat(leave.code()).isEqualTo("SUPPORTER_007");
                awaitEventPoolIdle();
                resetTeam();
            }
            assertThat(activeSupporterMemberships(Scope.TEAM, supporter)).isZero();
            assertThat(applications(Scope.TEAM, pending, "PENDING")).isZero();
        }
    }

    @Test
    @DisplayName("AC-1128-19c (ii): 解除が先にチーム行の共有ロックを握り変更が待つ → 解除 204（退会理由 SELF・PENDING は削除）、続く変更は 200、終了時に SUPPORTER 在籍 0・PENDING 0")
    void 解除が先でメンバー限定化() throws Exception {
        for (int i = 0; i < REPEAT; i++) {
            resetTeam();
            Long supporter = newUser();
            tx.executeWithoutResult(t -> MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM,
                    fixture.teamId, RoleKind.SUPPORTER));
            Long pendingApp = insertPending(Scope.TEAM, supporter);
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Future<Resp> leave = holdInTransaction(() -> unfollowAs(Scope.TEAM, supporter), held, release);
            Resp change;
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                Future<Resp> changeFuture = async(this::toMembersOnly);
                awaitScopeRowLockWait(Scope.TEAM, changeFuture);
                release.countDown();
                assertThat(leave.get(60, TimeUnit.SECONDS).status()).as("解除").isEqualTo(204);
                change = changeFuture.get(60, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertThat(change.status()).as("変更 %s", change).isEqualTo(200);
            awaitEventPoolIdle();
            assertThat(jdbc.queryForList("SELECT leave_reason FROM memberships WHERE scope_type = 'TEAM' AND scope_id = ? "
                    + "AND user_id = ?", String.class, fixture.teamId, supporter)).containsExactly("SELF");
            assertThat(applicationStatus(pendingApp)).as("PENDING は削除").isNull();
            assertThat(activeSupporterMemberships(Scope.TEAM, supporter)).isZero();
        }
    }

    @Test
    @DisplayName("AC-1128-19c: メンバー限定化が先 → 承認 403 TEAM_073・在籍 0。承認が先 → 承認 204、続く変更が SUPPORTER 在籍を終える")
    void メンバー限定化と承認() throws Exception {
        for (int i = 0; i < REPEAT; i++) {
            resetTeam();
            Long first = newUser();
            Long firstApp = insertPending(Scope.TEAM, first);
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Future<Resp> change = holdInTransaction(this::toMembersOnly, held, release);
            Resp approval;
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                Future<Resp> approveFuture = async(() -> approve(Scope.TEAM, firstApp));
                awaitScopeRowLockWait(Scope.TEAM, approveFuture);
                release.countDown();
                assertThat(change.get(60, TimeUnit.SECONDS).status()).isEqualTo(200);
                approval = approveFuture.get(60, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertThat(approval.status()).as("変更が先 %s", approval).isEqualTo(403);
            assertThat(approval.code()).isEqualTo("TEAM_073");
            assertThat(activeMemberships(Scope.TEAM, first)).isZero();

            resetTeam();
            Long second = newUser();
            Long secondApp = insertPending(Scope.TEAM, second);
            // 承認が先: 承認（users → チーム行 FOR SHARE）を取引の中で止め、変更がチーム行のロック待ちに入ってから承認をコミットする
            CountDownLatch approvalHeld = new CountDownLatch(1);
            CountDownLatch approvalRelease = new CountDownLatch(1);
            Future<Resp> approveFirst = holdInTransaction(() -> approve(Scope.TEAM, secondApp), approvalHeld,
                    approvalRelease);
            Resp later;
            try {
                assertThat(approvalHeld.await(30, TimeUnit.SECONDS)).isTrue();
                Future<Resp> changeFuture = async(this::toMembersOnly);
                awaitScopeRowLockWait(Scope.TEAM, changeFuture);
                approvalRelease.countDown();
                assertThat(approveFirst.get(60, TimeUnit.SECONDS).status()).isEqualTo(204);
                later = changeFuture.get(60, TimeUnit.SECONDS);
            } finally {
                approvalRelease.countDown();
            }
            assertThat(later.status()).as("変更 %s", later).isEqualTo(200);
            awaitEventPoolIdle();
            assertThat(activeSupporterMemberships(Scope.TEAM, second)).as("変更が在籍を終える").isZero();
        }
    }

    // ───────── AC-19d 永続化コンテキスト ─────────

    @ParameterizedTest(name = "{0} 一括={1}")
    @MethodSource("scopesAndModes")
    @DisplayName("AC-1128-19d: 承認が users のロック待ちに入った後で別の取引が申請を REJECTED にコミットすると、承認はロック後に最新値を見て 409 SUPPORTER_004（APPROVED で上書きしない）")
    void ロック前に実体を読まない(Scope scope, boolean bulk) throws Exception {
        restrictForApproval(scope);
        for (int i = 0; i < REPEAT; i++) {
            Long target = newUser();
            Long targetApp = insertPending(scope, target);
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Future<Object> holder = holdInTransaction(() -> {
                jdbc.queryForObject("SELECT id FROM users WHERE id = ? FOR UPDATE", Long.class, target);
                jdbc.update("UPDATE supporter_applications SET status = 'REJECTED', updated_at = NOW() WHERE id = ?",
                        targetApp);
                return null;
            }, held, release);
            Resp approval;
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                Future<Resp> approveFuture = async(() -> approveOrBulk(scope, bulk, List.of(targetApp)));
                awaitUsersRowLockWait(target, approveFuture);
                release.countDown();
                assertThat(errorCodeOf(holder)).isNull();
                approval = approveFuture.get(60, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertThat(approval.status()).as("%s 回目 %d %s", scope, i, approval).isEqualTo(409);
            assertThat(approval.code()).isEqualTo("SUPPORTER_004");
            assertThat(applicationStatus(targetApp)).as("APPROVED で上書きしない").isEqualTo("REJECTED");
            assertThat(activeMemberships(scope, target)).isZero();
        }
    }

    // ───────── AC-19e（HTTP で確かめられる部分） ─────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-19e: 運営アカウントの申請を混ぜた一括は 403 MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN で全体を拒否（判定漏れの 500 なし）")
    void 運営アカウント混在の一括(Scope scope) throws Exception {
        restrictForApproval(scope);
        Long sys = fixture.user(scope, Actor.SYSTEM_ADMIN);
        Long general = newUser();
        Long sysApp = insertPending(scope, sys);
        Long generalApp = insertPending(scope, general);
        Resp resp = bulkApprove(scope, List.of(generalApp, sysApp));
        assertThat(resp.status()).as("%s", resp).isEqualTo(403);
        assertThat(resp.code()).isEqualTo("MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN");
        assertThat(applicationStatus(sysApp)).isEqualTo("PENDING");
        assertThat(applicationStatus(generalApp)).isEqualTo("PENDING");
        assertThat(allMemberships(scope, general) + allMemberships(scope, sys)).isZero();
        jdbc.update("DELETE FROM supporter_applications WHERE id = ?", sysApp);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("platformWithMembership")
    @DisplayName("AC-1128-19e (ii): 既に SUPPORTER／MEMBER 在籍を持つ運営アカウントの申請は、個別承認も、混ぜた一括も 403 MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN（204・409 にならない）、申請は PENDING・書き込みなし")
    void 運営アカウントと在籍の併存(Scope scope, RoleKind kind) throws Exception {
        restrictForApproval(scope);
        Long sys = fixture.user(scope, Actor.SYSTEM_ADMIN);
        tx.executeWithoutResult(t -> MembershipTestHelper.insertMembership(em, sys,
                scope == Scope.TEAM ? ScopeType.TEAM : ScopeType.ORGANIZATION, fixture.scopeId(scope), kind));
        try {
            Long sysApp = insertPending(scope, sys);
            Long general = newUser();
            Long generalApp = insertPending(scope, general);
            long membershipsBefore = allMemberships(scope, sys);
            List<String> rolesBefore = userRoleNames(scope, sys);
            for (Resp resp : List.of(approve(scope, sysApp), bulkApprove(scope, List.of(generalApp, sysApp)))) {
                assertThat(resp.status()).as("%s", resp).isEqualTo(403);
                assertThat(resp.code()).isEqualTo("MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN");
            }
            assertThat(applicationStatus(sysApp)).isEqualTo("PENDING");
            assertThat(applicationStatus(generalApp)).isEqualTo("PENDING");
            assertThat(allMemberships(scope, sys)).isEqualTo(membershipsBefore);
            assertThat(userRoleNames(scope, sys)).isEqualTo(rolesBefore);
            assertThat(allMemberships(scope, general)).isZero();
        } finally {
            jdbc.update("DELETE FROM supporter_applications WHERE user_id = ?", sys);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", sys);
            String column = scope == Scope.TEAM ? "team_id" : "organization_id";
            jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + column + " = ?", sys, fixture.scopeId(scope));
        }
    }

    static Stream<Arguments> platformWithMembership() {
        List<Arguments> list = new ArrayList<>();
        for (Scope scope : Scope.values()) {
            list.add(Arguments.of(scope, RoleKind.SUPPORTER));
            list.add(Arguments.of(scope, RoleKind.MEMBER));
        }
        return list.stream();
    }
}
