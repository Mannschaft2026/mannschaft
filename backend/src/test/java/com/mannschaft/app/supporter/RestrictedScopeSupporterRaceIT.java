package com.mannschaft.app.supporter;

import com.mannschaft.app.organization.dto.UpdateOrganizationRequest;
import com.mannschaft.app.organization.service.OrganizationDetailFacade;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.dto.BlockRequest;
import com.mannschaft.app.role.service.BlockService;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import com.mannschaft.app.team.dto.UpdateTeamRequest;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.team.service.TeamVisibilityTransitionFacade;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261010-1128: 限定公開への申請と、メンバー限定化・受け入れ OFF・公開範囲の変更・削除・アーカイブ・ブロックとの競合
 * （実 MySQL・実スレッド。AC-1128-15・16・17・18・19a）。
 *
 * <p>申請は実 HTTP 経路（{@code POST …/follow}。Controller の「閲覧できる、または入口資格」の事前検査 → 運営アカウントの判定 →
 * {@code SupporterService#follow}）で投げる。順序づけは sleep を使わず、ラッチ（取引を開いたまま止める）と
 * {@code performance_schema.data_lock_waits}（相手がスコープ行・users 行のロック待ちに入ったことの観測）で行う。</p>
 * <ul>
 *   <li>変更が先: 変更を取引の中で止め、申請を投げ、申請がロック待ちに入ったことを観測してから変更をコミットする。</li>
 *   <li>申請が先: 申請を（MockMvc ごと）取引の中で止め、変更を投げ、変更がロック待ちに入ったことを観測してから申請をコミットする。</li>
 * </ul>
 * <p>各組合せを {@value #REPEAT} 回。デッドロック（1213）は例外・500 として失敗に出る。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1128 限定公開への申請と設定変更・削除・アーカイブ・ブロックの競合（AC-1128-15〜18・19a）")
class RestrictedScopeSupporterRaceIT extends RestrictedSupporterItSupport {

    static final int REPEAT = 20;

    @Autowired private TeamService teamService;
    @Autowired private OrganizationService organizationService;
    @Autowired private TeamVisibilityTransitionFacade teamFacade;
    @Autowired private OrganizationDetailFacade organizationDetailFacade;
    @Autowired private BlockService blockService;
    @Autowired private CacheManager cacheManager;

    enum Change {
        MEMBERS_AND_ABOVE, OFF, TO_PUBLIC, TO_RESTRICTED, DELETE, ARCHIVE, BLOCK
    }

    /** 競合の組合せ。{@code from} は初期の公開範囲、{@code autoApprove} は自動承認の設定。 */
    record Case(Scope scope, String from, Change change, boolean autoApprove) {
        @Override
        public String toString() {
            return scope + " " + from + " → " + change + " autoApprove=" + autoApprove;
        }

        boolean restrictedFrom() {
            return !"PUBLIC".equals(from);
        }

        /** 変更が先にコミットされた後の公開範囲が限定公開か。 */
        boolean restrictedAfter() {
            return switch (change) {
                case TO_PUBLIC -> false;
                case TO_RESTRICTED -> true;
                default -> restrictedFrom();
            };
        }
    }

    static Stream<Case> membersOnlyCases() {
        return Stream.of(new Case(Scope.TEAM, "GUESTS_AND_ABOVE", Change.MEMBERS_AND_ABOVE, true),
                new Case(Scope.TEAM, "SUPPORTERS_AND_ABOVE", Change.MEMBERS_AND_ABOVE, false));
    }

    static Stream<Case> offCases() {
        return Stream.of(new Case(Scope.TEAM, "GUESTS_AND_ABOVE", Change.OFF, true),
                new Case(Scope.TEAM, "SUPPORTERS_AND_ABOVE", Change.OFF, false),
                new Case(Scope.ORGANIZATION, "PRIVATE", Change.OFF, true));
    }

    static Stream<Case> visibilityCases() {
        return Stream.of(new Case(Scope.TEAM, "PUBLIC", Change.TO_RESTRICTED, true),
                new Case(Scope.TEAM, "SUPPORTERS_AND_ABOVE", Change.TO_PUBLIC, true),
                new Case(Scope.ORGANIZATION, "PUBLIC", Change.TO_RESTRICTED, true),
                new Case(Scope.ORGANIZATION, "PRIVATE", Change.TO_PUBLIC, true));
    }

    static Stream<Case> deleteArchiveCases() {
        List<Case> cases = new ArrayList<>();
        for (Change c : List.of(Change.DELETE, Change.ARCHIVE)) {
            cases.add(new Case(Scope.TEAM, "SUPPORTERS_AND_ABOVE", c, true));
            cases.add(new Case(Scope.ORGANIZATION, "PRIVATE", c, true));
        }
        return cases.stream();
    }

    static Stream<Case> blockCases() {
        return Stream.of(new Case(Scope.TEAM, "GUESTS_AND_ABOVE", Change.BLOCK, false),
                new Case(Scope.ORGANIZATION, "PRIVATE", Change.BLOCK, false),
                new Case(Scope.TEAM, "PUBLIC", Change.BLOCK, false),
                new Case(Scope.ORGANIZATION, "PUBLIC", Change.BLOCK, false));
    }

    // ───────── AC-15 メンバー限定化 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("membersOnlyCases")
    @DisplayName("AC-1128-15: メンバー限定化が先なら申請は 403 VISIBILITY_001・行なし。申請が先なら 201 PENDING の後、0159 の後始末が却下し、終了時の PENDING は 0")
    void メンバー限定化(Case c) throws Exception {
        for (int i = 0; i < REPEAT; i++) {
            changeFirst(c, i, "VISIBILITY_001");
            followFirst(c, i);
            assertThat(pendingApplications(c.scope())).as("%s 回目 %d 終了時の PENDING", c, i).isZero();
        }
    }

    // ───────── AC-16 受け入れ OFF ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("offCases")
    @DisplayName("AC-1128-16: OFF が先なら申請は 403 VISIBILITY_001・行なし。申請が先なら PENDING が残り、承認（204）・本人取消（204）ができる")
    void 受け入れOFF(Case c) throws Exception {
        for (int i = 0; i < REPEAT; i++) {
            changeFirst(c, i, "VISIBILITY_001");
            Long applicant = followFirst(c, i);
            assertThat(applications(c.scope(), applicant, "PENDING")).as("%s 回目 %d", c, i).isEqualTo(1);
            if (i % 2 == 0) {
                assertThat(approve(c.scope(), applicationIdOf(c.scope(), applicant)).status()).as("承認").isEqualTo(204);
                assertThat(activeSupporterMemberships(c.scope(), applicant)).isEqualTo(1);
            } else {
                assertThat(unfollowAs(c.scope(), applicant).status()).as("本人取消").isEqualTo(204);
                assertThat(allApplications(c.scope(), applicant)).isZero();
            }
        }
    }

    // ───────── AC-17 公開範囲の両方向 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("visibilityCases")
    @DisplayName("AC-1128-17: 自動承認 ON で公開範囲の両方向 × 両順序。ロックして読んだ公開範囲で決まり（限定公開なら PENDING・PUBLIC なら即時承認）、限定公開の値を読んだ申請が即時承認されることは 0 回")
    void 公開範囲の両方向(Case c) throws Exception {
        for (int i = 0; i < REPEAT; i++) {
            Long changeFirstApplicant = changeFirst(c, i, null);
            assertOutcome(c, changeFirstApplicant, c.restrictedAfter(), "変更が先 " + i);
            Long followFirstApplicant = followFirst(c, i);
            assertOutcome(c, followFirstApplicant, c.restrictedFrom(), "申請が先 " + i);
        }
    }

    private void assertOutcome(Case c, Long applicant, boolean restrictedRead, String label) {
        if (restrictedRead) {
            assertThat(applications(c.scope(), applicant, "PENDING")).as("%s %s PENDING", c, label).isEqualTo(1);
            assertThat(activeMemberships(c.scope(), applicant)).as("%s %s 即時承認されない", c, label).isZero();
        } else {
            assertThat(activeSupporterMemberships(c.scope(), applicant)).as("%s %s 即時承認", c, label).isEqualTo(1);
            assertThat(allApplications(c.scope(), applicant)).as("%s %s", c, label).isZero();
        }
    }

    // ───────── AC-18 削除・アーカイブ ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("deleteArchiveCases")
    @DisplayName("AC-1128-18: 削除が先は 404（TEAM_001／ORG_001）、アーカイブが先は 403 VISIBILITY_001、どちらも申請なし。申請が先は 201 PENDING で、その後の削除・アーカイブは申請行を変えない")
    void 削除とアーカイブ(Case c) throws Exception {
        String rejection = c.change() == Change.ARCHIVE ? "VISIBILITY_001"
                : c.scope() == Scope.TEAM ? "TEAM_001" : "ORG_001";
        for (int i = 0; i < REPEAT; i++) {
            changeFirst(c, i, rejection);
            // 申請が先: 申請（201 PENDING）のコミット後に削除・アーカイブしても申請行は変わらない（既存の処理のまま。片付けは別行 §6-5）
            reset(c);
            Long applicant = newUser();
            Resp resp = followAs(c.scope(), applicant);
            assertThat(resp.status()).as("%s 申請が先 回目 %d %s", c, i, resp).isEqualTo(201);
            tx.execute(t -> applyChange(c, applicant));
            awaitEventPoolIdle();
            assertThat(applications(c.scope(), applicant, "PENDING")).as("%s 回目 %d 申請行は変わらない", c, i)
                    .isEqualTo(1);
        }
    }

    // ───────── AC-19a ブロックと自己登録 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("blockCases")
    @DisplayName("AC-1128-19a: ブロックが先なら申請は C1 の外部応答（限定公開 403 VISIBILITY_001・PUBLIC 403 TEAM_004）で行なし。申請が先なら PENDING が残る。デッドロック 0")
    void ブロックと自己登録(Case c) throws Exception {
        String rejection = c.restrictedFrom() ? "VISIBILITY_001" : "TEAM_004";
        for (int i = 0; i < REPEAT; i++) {
            changeFirst(c, i, rejection);
            Long applicant = followFirst(c, i);
            assertThat(applications(c.scope(), applicant, "PENDING")).as("%s 回目 %d PENDING が残る", c, i).isEqualTo(1);
        }
    }

    // ───────── 順序づけ ─────────

    /**
     * 変更が先。{@code expectedRejection} が null なら申請は 201、そうでなければそのコードで拒否され行を作らない。
     *
     * @return 申請者
     */
    private Long changeFirst(Case c, int i, String expectedRejection) throws Exception {
        reset(c);
        Long applicant = newUser();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<Object> change = holdInTransaction(() -> applyChange(c, applicant), held, release);
        Resp resp;
        try {
            assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
            Future<Resp> follow = async(() -> followAs(c.scope(), applicant));
            awaitContention(c, applicant, follow);
            release.countDown();
            assertThat(errorCodeOf(change)).as("%s 回目 %d 変更", c, i).isNull();
            resp = follow.get(60, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
        awaitEventPoolIdle();
        String label = c + " 変更が先 回目 " + i;
        if (expectedRejection == null) {
            assertThat(resp.status()).as("%s %s", label, resp).isEqualTo(201);
        } else {
            assertThat(resp.status()).as("%s %s", label, resp).isIn(403, 404);
            assertThat(resp.code()).as(label).isEqualTo(expectedRejection);
            assertThat(allApplications(c.scope(), applicant)).as("%s 申請", label).isZero();
            assertThat(activeMemberships(c.scope(), applicant)).as("%s 在籍", label).isZero();
        }
        return applicant;
    }

    /** 申請が先。申請は 201 で成り立ち、変更はその後に成功する。 */
    private Long followFirst(Case c, int i) throws Exception {
        reset(c);
        Long applicant = newUser();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<Resp> follow = holdInTransaction(() -> followAs(c.scope(), applicant), held, release);
        try {
            assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
            assertThat(follow.isDone()).as("申請は止めた位置で待っている").isFalse();
            Future<Object> change = async(() -> tx.execute(t -> {
                try {
                    return applyChange(c, applicant);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
            awaitContention(c, applicant, change);
            release.countDown();
            Resp resp = follow.get(60, TimeUnit.SECONDS);
            assertThat(resp.status()).as("%s 申請が先 回目 %d %s", c, i, resp).isEqualTo(201);
            assertThat(errorCodeOf(change)).as("%s 申請が先 回目 %d 変更", c, i).isNull();
        } finally {
            release.countDown();
        }
        awaitEventPoolIdle();
        return applicant;
    }

    /** 後から来た側がロック待ちに入ったことを観測する（ブロックは users 行、それ以外はスコープ行）。 */
    private void awaitContention(Case c, Long applicant, Future<?> contender) throws Exception {
        if (c.change() == Change.BLOCK) {
            awaitUsersRowLockWait(applicant, contender);
        } else {
            awaitScopeRowLockWait(c.scope(), contender);
        }
    }

    private void reset(Case c) {
        awaitEventPoolIdle();
        for (Scope scope : Scope.values()) {
            jdbc.update("UPDATE " + table(scope) + " SET visibility = 'PUBLIC', supporter_enabled = 1, deleted_at = NULL, "
                    + "archived_at = NULL WHERE id = ?", fixture.scopeId(scope));
        }
        setColumn(c.scope(), "visibility", c.from());
        setAutoApprove(c.scope(), c.autoApprove());
        jdbc.update("DELETE FROM team_blocks WHERE team_id = ?", fixture.teamId);
        jdbc.update("DELETE FROM organization_blocks WHERE organization_id = ?", fixture.orgId);
        cacheManager.getCacheNames().forEach(name -> {
            var cache = cacheManager.getCache(name);
            if (cache != null) {
                cache.clear();
            }
        });
    }

    private Object applyChange(Case c, Long applicant) {
        Long admin = fixture.user(c.scope(), Actor.ADMIN);
        Long scopeId = fixture.scopeId(c.scope());
        boolean team = c.scope() == Scope.TEAM;
        switch (c.change()) {
            case DELETE -> {
                if (team) {
                    teamService.deleteTeam(scopeId, admin);
                } else {
                    organizationService.deleteOrganization(scopeId, admin);
                }
                return "deleted";
            }
            case ARCHIVE -> {
                if (team) {
                    teamService.archiveTeam(scopeId);
                } else {
                    organizationService.archiveOrganization(scopeId);
                }
                return "archived";
            }
            case BLOCK -> {
                return blockService.blockUser(scopeId, c.scope().name(), new BlockRequest(applicant, null), admin);
            }
            default -> {
                long version = version(c.scope());
                Map<String, Object> body = switch (c.change()) {
                    case OFF -> body("supporterEnabled", false, "version", version);
                    case MEMBERS_AND_ABOVE -> body("visibility", "MEMBERS_AND_ABOVE", "version", version,
                            "confirmSupporterRemoval", true);
                    case TO_PUBLIC -> body("visibility", "PUBLIC", "version", version);
                    case TO_RESTRICTED -> body("visibility", team ? "SUPPORTERS_AND_ABOVE" : "PRIVATE", "version", version);
                    default -> throw new IllegalStateException(c.change().name());
                };
                if (team) {
                    return teamFacade.updateTeam(scopeId, objectMapper.convertValue(body, UpdateTeamRequest.class), admin);
                }
                return organizationDetailFacade.updateOrganization(scopeId,
                        objectMapper.convertValue(body, UpdateOrganizationRequest.class));
            }
        }
    }
}
