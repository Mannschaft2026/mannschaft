package com.mannschaft.app.role;

import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.role.entity.InviteTokenEntity;
import com.mannschaft.app.supporter.SupporterApplicationStatus;
import com.mannschaft.app.supporter.entity.SupporterApplicationEntity;
import com.mannschaft.app.supporter.repository.SupporterApplicationRepository;
import com.mannschaft.app.supporter.service.SupporterService;
import com.mannschaft.app.team.dto.UpdateTeamRequest;
import com.mannschaft.app.team.service.TeamVisibilityTransitionFacade;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-T: 非公開化と入口（申請承認・招待承諾 Saga）の並行（実 MySQL・2 スレッド × 20 回）。
 *
 * <p>F01.2 03「並行・二重実行」: 非公開化はチーム行を最初に {@code FOR UPDATE} で取り、入口の関所は同じチーム行を
 * 非公開化も取る行より前に {@code FOR SHARE} で読む（招待承諾は grant TX の claim ロックの後・在籍付与の前）。
 * どちらの順で終わっても非公開チームの在籍サポーターは 0 で、デッドロック（MySQL 1213）は 1 回も起きないこと。
 * 招待承諾では、トークンの使用回数と claim の状態（付与済み／戻し）が在籍の有無と一致すること（取りこぼし・二重計上なし）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-T 非公開化と入口の並行（AC-0159-45/92）")
class MembersOnlyTransitionRaceIT extends InviteAcceptanceItSupport {

    private static final int ROUNDS = 20;

    @Autowired private TeamVisibilityTransitionFacade facade;
    @Autowired private SupporterService supporterService;
    @Autowired private com.mannschaft.app.role.service.RoleService roleService;
    @Autowired private com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    @Autowired private SupporterApplicationRepository applicationRepository;
    @Autowired @Qualifier("event-pool") private ThreadPoolTaskExecutor eventPool;

    private final List<Scope> raceTeams = new ArrayList<>();
    private final List<Long> raceUsers = new ArrayList<>();

    @AfterEach
    void removeRaceRows() {
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(60)).until(() ->
                eventPool.getThreadPoolExecutor().getQueue().isEmpty() && eventPool.getActiveCount() == 0);
        for (Scope team : raceTeams) {
            jdbc.update("DELETE FROM supporter_applications WHERE scope_type = 'TEAM' AND scope_id = ?", team.id());
            jdbc.update("DELETE FROM role_permission_cache_generations WHERE scope_type = 'TEAM' AND scope_id = ?",
                    team.id());
        }
        for (Long userId : raceUsers) {
            jdbc.update("DELETE FROM notifications WHERE user_id = ?", userId);
        }
    }

    private Scope raceTeam() {
        Scope team = scope("TEAM");
        raceTeams.add(team);
        return team;
    }

    private Long raceUser() {
        Long id = user();
        raceUsers.add(id);
        return id;
    }

    private long version(Scope team) {
        return jdbc.queryForObject("SELECT version FROM teams WHERE id = ?", Long.class, team.id());
    }

    private String visibility(Scope team) {
        return jdbc.queryForObject("SELECT visibility FROM teams WHERE id = ?", String.class, team.id());
    }

    private long activeSupporters(Scope team) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE scope_type = 'TEAM' AND scope_id = ? "
                + "AND role_kind = 'SUPPORTER' AND left_at IS NULL", Long.class, team.id());
    }

    private UpdateTeamRequest toMembersOnly(Scope team) {
        UpdateTeamRequest req = new UpdateTeamRequest();
        req.setVisibility("MEMBERS_AND_ABOVE");
        req.setConfirmSupporterRemoval(true);
        req.setVersion(version(team));
        return req;
    }

    /** デッドロック（MySQL 1213）・ロック待ちの打ち切りに当たる例外か。 */
    private static boolean isDeadlock(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof PessimisticLockingFailureException || t instanceof CannotAcquireLockException) {
                return true;
            }
            if (t instanceof SQLException sql && (sql.getErrorCode() == 1213 || sql.getErrorCode() == 1205)) {
                return true;
            }
            if (t.getMessage() != null && t.getMessage().contains("Deadlock found")) {
                return true;
            }
        }
        return false;
    }

    private record Outcomes(Throwable entry, Throwable transition) { }

    private Outcomes race(Runnable entry, Runnable transition) {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            Future<?> a = pool.submit(() -> {
                await(start);
                entry.run();
            });
            Future<?> b = pool.submit(() -> {
                await(start);
                transition.run();
            });
            start.countDown();
            return new Outcomes(outcome(a), outcome(b));
        } finally {
            pool.shutdownNow();
            try {
                pool.awaitTermination(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    @DisplayName("AC-0159-45: 申請承認と非公開化を 2 スレッドで 20 回並行しても、終了時の在籍サポーターは 0・デッドロック 0 回")
    void 申請承認と非公開化の並行() {
        int deadlocks = 0;
        for (int round = 0; round < ROUNDS; round++) {
            Scope team = raceTeam();
            Long admin = admin(team);
            Long applicant = raceUser();
            Long application = inTx(() -> applicationRepository.saveAndFlush(SupporterApplicationEntity.builder()
                    .scopeType("TEAM").scopeId(team.id()).userId(applicant)
                    .status(SupporterApplicationStatus.PENDING).build()).getId());
            UpdateTeamRequest req = toMembersOnly(team);

            // Controller と同じく申請者の運営アカウント判定（戦役 Z-A PR2）を取引の外で済ませてから承認する
            // （CMP-261010-1128: スコープで絞った投影の申請者を判定し、同じ投影を承認へ渡す）
            com.mannschaft.app.supporter.service.ApplicantProjection projection = supporterService.findApplicantProjection(List.of(application), "TEAM", team.id());
            Outcomes outcomes = race(() -> com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy.runJudged(
                            platformAccountAffiliationPolicy.judge(projection.userIds()),
                            () -> supporterService.approve(application, "TEAM", team.id(), projection)),
                    () -> facade.updateTeam(team.id(), req, admin));
            assertThat(outcomes.entry()).as("round=%s 承認は成功するか業務上の拒否（関所の TEAM_073 等）だけ", round)
                    .satisfiesAnyOf(e -> assertThat(e).isNull(),
                            e -> assertThat(e).isInstanceOf(com.mannschaft.app.common.BusinessException.class));

            if (isDeadlock(outcomes.entry()) || isDeadlock(outcomes.transition())) {
                deadlocks++;
            }
            assertThat(outcomes.transition()).as("round=%s 非公開化は成功する", round).isNull();
            assertThat(visibility(team)).isEqualTo("MEMBERS_AND_ABOVE");
            assertThat(activeSupporters(team)).as("round=%s 非公開チームの在籍サポーター", round).isZero();
        }
        assertThat(deadlocks).as("デッドロック（MySQL 1213）の回数").isZero();
    }

    @Test
    @DisplayName("AC-0159-45/92: 招待承諾（claim TX → grant TX の Saga）と非公開化を 2 スレッドで 20 回並行しても、在籍サポーター 0・デッドロック 0 回・使用回数と claim の状態が在籍の有無と一致")
    void 招待承諾と非公開化の並行() {
        int deadlocks = 0;
        for (int round = 0; round < ROUNDS; round++) {
            Scope team = raceTeam();
            Long admin = admin(team);
            Long supporterRole = roleId(scope("TEAM"), "SUPPORTER", 5);
            String plain = UUID.randomUUID().toString();
            long generation = jdbc.queryForObject("SELECT closure_generation FROM teams WHERE id = ?", Long.class,
                    team.id());
            Long tokenId = inTx(() -> tokens.saveAndFlush(InviteTokenEntity.builder()
                    .tokenHash(new SecretTokenVault().hash(plain)).roleId(supporterRole).teamId(team.id())
                    .scopeClosureGeneration(generation).usedCount(0).build()).getId());
            Long joiner = raceUser();
            UpdateTeamRequest req = toMembersOnly(team);

            Outcomes outcomes = race(() -> accept(plain, joiner), () -> facade.updateTeam(team.id(), req, admin));

            if (isDeadlock(outcomes.entry()) || isDeadlock(outcomes.transition())) {
                deadlocks++;
            }
            assertThat(outcomes.transition()).as("round=%s 非公開化は成功する", round).isNull();
            assertThat(activeSupporters(team)).as("round=%s 非公開チームの在籍サポーター", round).isZero();
            long memberships = jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ? "
                    + "AND scope_type = 'TEAM' AND scope_id = ?", Long.class, joiner, team.id());
            if (claimsTableExists()) {
                long live = claims(tokenId).stream().filter(c -> !"RELEASED".equals(c.status())).count();
                long granted = jdbc.queryForObject("SELECT COUNT(*) FROM invite_token_claims WHERE token_id = ? "
                        + "AND grant_committed_at IS NOT NULL", Long.class, tokenId);
                assertThat(usedCount(tokenId)).as("round=%s 使用回数＝戻していない claim の数", round).isEqualTo((int) live);
                assertThat(granted).as("round=%s 付与印＝在籍の有無", round).isEqualTo(memberships);
            }
            assertThat(usedCount(tokenId)).as("round=%s 使用回数＝在籍の有無（二重計上なし）", round)
                    .isEqualTo((int) memberships);
            assertThat(revokedAt(tokenId)).as("非公開化で SUPPORTER トークンは失効").isNotNull();
        }
        assertThat(deadlocks).as("デッドロック（MySQL 1213）の回数").isZero();
    }

    @Test
    @DisplayName("AC-0159-45/53: GUEST から DEPUTY_ADMIN への昇格と非公開化を 2 スレッドで 20 回並行しても、昇格した人の在籍は残り（外された人はロールも在籍も無い）、デッドロック 0 回")
    void GUESTからの昇格と非公開化の並行() {
        Long deputyRole = roleId(scope("TEAM"), "DEPUTY_ADMIN", 3);
        int deadlocks = 0;
        for (int round = 0; round < ROUNDS; round++) {
            Scope team = raceTeam();
            Long admin = admin(team);
            Long guest = actorWithRole(team, "GUEST", 0);
            raceUsers.add(guest);
            insertMembership(team, guest, "MEMBER"); // GUEST の割当が作った在籍（joinMembershipForRoleGrant）を模す
            UpdateTeamRequest req = toMembersOnly(team);

            Outcomes outcomes = race(() -> roleService.changeRole(team.id(), "TEAM", guest,
                            new com.mannschaft.app.role.dto.RoleChangeRequest(deputyRole), admin),
                    () -> facade.updateTeam(team.id(), req, admin));

            if (isDeadlock(outcomes.entry()) || isDeadlock(outcomes.transition())) {
                deadlocks++;
            }
            assertThat(outcomes.transition()).as("round=%s 非公開化は成功する", round).isNull();
            assertThat(outcomes.entry()).as("round=%s 昇格は成功するか業務上の拒否（非公開化が先なら ROLE_001）", round)
                    .satisfiesAnyOf(e -> assertThat(e).isNull(),
                            e -> assertThat(e).isInstanceOf(com.mannschaft.app.common.BusinessException.class));
            List<String> roles = jdbc.queryForList("SELECT r.name FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                    + "WHERE ur.user_id = ? AND ur.team_id = ?", String.class, guest, team.id());
            long active = jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' "
                    + "AND scope_id = ? AND left_at IS NULL", Long.class, guest, team.id());
            if (roles.contains("DEPUTY_ADMIN")) {
                assertThat(active).as("round=%s 昇格した人の在籍は残る", round).isEqualTo(1);
            } else {
                assertThat(roles).as("round=%s 外された人の GUEST の割当は消える", round).isEmpty();
                assertThat(active).as("round=%s 外された人の在籍は終わる", round).isZero();
            }
        }
        assertThat(deadlocks).as("デッドロック（MySQL 1213）の回数").isZero();
    }

    @Test
    @DisplayName("AC-0159-53: 非公開化がチーム行を持って GUEST の割当を消している間に昇格が待ち、非公開化の確定後は最新のロール行を読んで ROLE_001 になる（順序を固定）")
    void 非公開化が先に確定したGUESTの昇格はROLE_001() throws Exception {
        Long deputyRole = roleId(scope("TEAM"), "DEPUTY_ADMIN", 3);
        Scope team = raceTeam();
        Long admin = admin(team);
        Long guest = actorWithRole(team, "GUEST", 0);
        raceUsers.add(guest);
        insertMembership(team, guest, "MEMBER");
        UpdateTeamRequest req = toMembersOnly(team);

        // 非公開化のトランザクションを、チーム行の排他ロックと GUEST の削除を済ませた状態で止める
        CountDownLatch transitionHolding = new CountDownLatch(1);
        CountDownLatch releaseTransition = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            org.springframework.transaction.support.TransactionTemplate tx =
                    new org.springframework.transaction.support.TransactionTemplate(transactionManager);
            Future<?> transition = pool.submit(() -> tx.executeWithoutResult(status -> {
                facade.updateTeam(team.id(), req, admin);
                transitionHolding.countDown();
                await(releaseTransition);
            }));
            await(transitionHolding);
            Future<?> promotion = pool.submit(() -> roleService.changeRole(team.id(), "TEAM", guest,
                    new com.mannschaft.app.role.dto.RoleChangeRequest(deputyRole), admin));
            // 昇格がチーム行の共有ロックを待っていることを確かめてから、非公開化を確定させる
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(20)).until(() ->
                    jdbc.queryForObject("SELECT COUNT(*) FROM performance_schema.data_lock_waits", Long.class) > 0);
            releaseTransition.countDown();

            assertThat(outcome(transition)).as("非公開化は成功する").isNull();
            Throwable denied = outcome(promotion);
            assertThat(denied).as("昇格は最新のロール行を読み ROLE_001（楽観ロック競合・500 にならない）")
                    .isInstanceOf(com.mannschaft.app.common.BusinessException.class);
            assertThat(((com.mannschaft.app.common.BusinessException) denied).getErrorCode().getCode())
                    .isEqualTo("ROLE_001");
        } finally {
            releaseTransition.countDown();
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForList("SELECT ur.id FROM user_roles ur WHERE ur.user_id = ? AND ur.team_id = ?",
                Long.class, guest, team.id())).as("ロールは残らない").isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' "
                + "AND scope_id = ? AND left_at IS NULL", Long.class, guest, team.id())).isZero();
    }

    @Test
    @DisplayName("AC-0159-45: GUEST の除名・自主退会と非公開化を 2 スレッドで 20 回ずつ並行しても、デッドロック 0 回・GUEST の割当も在籍も残らない")
    void GUESTの除名と自主退会と非公開化の並行() {
        int deadlocks = 0;
        for (int round = 0; round < ROUNDS * 2; round++) {
            boolean selfLeave = round % 2 == 1;
            Scope team = raceTeam();
            Long admin = admin(team);
            Long guest = actorWithRole(team, "GUEST", 0);
            raceUsers.add(guest);
            insertMembership(team, guest, "MEMBER"); // GUEST の割当が作った在籍（joinMembershipForRoleGrant）を模す
            UpdateTeamRequest req = toMembersOnly(team);

            Outcomes outcomes = race(selfLeave
                            ? () -> roleService.leaveScope(guest, team.id(), "TEAM")
                            : () -> roleService.removeMember(team.id(), "TEAM", guest, admin),
                    () -> facade.updateTeam(team.id(), req, admin));

            if (isDeadlock(outcomes.entry()) || isDeadlock(outcomes.transition())) {
                deadlocks++;
            }
            assertThat(outcomes.transition()).as("round=%s 非公開化は成功する", round).isNull();
            assertThat(outcomes.entry()).as("round=%s 除名・退会は成功するか業務上の拒否（非公開化が先なら ROLE_001）", round)
                    .satisfiesAnyOf(e -> assertThat(e).isNull(),
                            e -> assertThat(e).isInstanceOf(com.mannschaft.app.common.BusinessException.class));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_roles WHERE user_id = ? AND team_id = ?",
                    Long.class, guest, team.id())).as("round=%s GUEST の割当は残らない", round).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' "
                    + "AND scope_id = ? AND left_at IS NULL", Long.class, guest, team.id()))
                    .as("round=%s 在籍は残らない", round).isZero();
        }
        assertThat(deadlocks).as("デッドロック（MySQL 1213）の回数").isZero();
    }
}
