package com.mannschaft.app.supporter;

import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.organization.dto.UpdateOrganizationRequest;
import com.mannschaft.app.organization.service.OrganizationDetailFacade;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.supporter.service.SupporterService;
import com.mannschaft.app.support.test.scopecontent.AbstractSupporterScopeIT;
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
 * CMP-261010-1127: 自己登録と、受け入れ OFF・公開範囲の変更・論理削除・アーカイブとの競合（実 MySQL・実スレッド。
 * AC-1127-17・18）。
 *
 * <p>陣立て書 §2.3 の関所: 自己登録は申請者の users を FOR UPDATE → 対象スコープの行を
 * {@code deleted_at IS NULL} 条件の FOR SHARE で読み、ロックして読んだ値だけで判定する（不在 404・アーカイブ 403
 * VISIBILITY_001・チームのメンバー限定 403 TEAM_073・PUBLIC 以外 403 VISIBILITY_001・OFF 403
 * MEMBERSHIP_SUPPORTER_DISABLED）。設定側（チームの PATCH・組織の PATCH〔findByIdForUpdate〕・削除・アーカイブ）は
 * スコープ行を FOR UPDATE で取る。</p>
 *
 * <p>順序づけ（sleep を使わない）:</p>
 * <ul>
 *   <li>(a) 変更が先: 変更を取引の中で止め（ラッチ）、登録を走らせて、登録がスコープ行のロック待ちに入ったことを
 *       {@code performance_schema.data_lock_waits} で観測してから変更をコミットする。登録はコミット後の値で拒否される。</li>
 *   <li>(b) 登録が先: 登録を取引の中で止め、変更を走らせて、変更がスコープ行のロック待ちに入ったことを観測してから
 *       登録をコミットする。登録は成り立ち、変更はその後に適用される。</li>
 * </ul>
 * <p>登録側は Controller と同じ順（閲覧の事前検査 → 受け入れの事前検査 → 運営アカウントの判定 → follow）で呼ぶ。
 * 各組み合わせを {@value #REPEAT} 回繰り返し、デッドロックは 0 件（デッドロックは例外として失敗に出る）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1127 自己登録と OFF・公開範囲の変更・削除・アーカイブの競合（AC-1127-17/18）")
class SupporterSelfRegistrationRaceIT extends AbstractSupporterScopeIT {

    static final int REPEAT = 20;

    @Autowired private SupporterService supporterService;
    @Autowired private PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    @Autowired private ContentVisibilityChecker contentVisibilityChecker;
    @Autowired private TeamService teamService;
    @Autowired private OrganizationService organizationService;
    @Autowired private TeamVisibilityTransitionFacade teamFacade;
    @Autowired private OrganizationDetailFacade organizationDetailFacade;
    @Autowired private CacheManager cacheManager;

    /** 競合させる変更。 */
    enum Change {
        OFF, PRIVATE, GUESTS_AND_ABOVE, SUPPORTERS_AND_ABOVE, MEMBERS_AND_ABOVE, DELETE, ARCHIVE
    }

    record Case(Scope scope, Change change, boolean autoApprove) {
        @Override
        public String toString() {
            return scope + " " + change + " autoApprove=" + autoApprove;
        }
    }

    /** 変更が先で、登録が拒否される変更（OFF・メンバー限定・削除・アーカイブ）。 */
    static Stream<Case> changeFirstCases() {
        List<Case> cases = new ArrayList<>();
        for (boolean auto : new boolean[]{true, false}) {
            for (Change c : List.of(Change.OFF, Change.MEMBERS_AND_ABOVE, Change.DELETE, Change.ARCHIVE)) {
                cases.add(new Case(Scope.TEAM, c, auto));
            }
            for (Change c : List.of(Change.OFF, Change.DELETE, Change.ARCHIVE)) {
                cases.add(new Case(Scope.ORGANIZATION, c, auto));
            }
        }
        return cases.stream();
    }

    /**
     * CMP-261010-1128 AC-05: 変更が先でも登録が成り立つ変更（受け入れ ON のまま限定公開 3 種へ）。ロックして読んだ値が限定公開なので、
     * 自動承認の設定によらず PENDING（A1）。
     */
    static Stream<Case> changeFirstAcceptedCases() {
        List<Case> cases = new ArrayList<>();
        for (boolean auto : new boolean[]{true, false}) {
            for (Change c : List.of(Change.GUESTS_AND_ABOVE, Change.SUPPORTERS_AND_ABOVE)) {
                cases.add(new Case(Scope.TEAM, c, auto));
            }
            cases.add(new Case(Scope.ORGANIZATION, Change.PRIVATE, auto));
        }
        return cases.stream();
    }

    static Stream<Case> followFirstCases() {
        List<Case> cases = new ArrayList<>();
        for (boolean auto : new boolean[]{true, false}) {
            for (Change c : List.of(Change.OFF, Change.GUESTS_AND_ABOVE, Change.SUPPORTERS_AND_ABOVE,
                    Change.MEMBERS_AND_ABOVE)) {
                cases.add(new Case(Scope.TEAM, c, auto));
            }
            for (Change c : List.of(Change.OFF, Change.PRIVATE)) {
                cases.add(new Case(Scope.ORGANIZATION, c, auto));
            }
        }
        return cases.stream();
    }

    // ───────── (a) 変更が先 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("changeFirstCases")
    @DisplayName("AC-1127-17(a)/18(a)/18(c): 変更が先にスコープ行を握っている間の登録は、変更のコミットを待って拒否され、在籍も申請も作られない")
    void 変更が先なら登録は拒否される(Case c) throws Exception {
        for (int i = 0; i < REPEAT; i++) {
            reset(c);
            Long applicant = newUser();
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Future<Object> change = holdInTransaction(() -> applyChange(c), held, release);
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                Future<Object> registration = async(() -> register(c.scope(), applicant));
                awaitScopeRowLockWait(c.scope(), registration);
                release.countDown();
                change.get(60, TimeUnit.SECONDS);
                assertThat(errorCodeOf(registration)).as("%s 回目 %d", c, i).isEqualTo(expectedRejection(c));
            } finally {
                release.countDown();
            }
            assertThat(allApplications(c.scope(), applicant)).as("%s 回目 %d 申請", c, i).isZero();
            assertThat(activeMemberships(c.scope(), applicant)).as("%s 回目 %d 在籍", c, i).isZero();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("changeFirstAcceptedCases")
    @DisplayName("CMP-261010-1128 AC-05: 限定公開への変更（受け入れ ON のまま）が先なら、登録は変更のコミットを待って PENDING 1 件で成り立ち、在籍は作られない（自動承認 ON でも）")
    void 限定公開への変更が先なら登録はPENDINGで成り立つ(Case c) throws Exception {
        for (int i = 0; i < REPEAT; i++) {
            reset(c);
            Long applicant = newUser();
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Future<Object> change = holdInTransaction(() -> applyChange(c), held, release);
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                Future<Object> registration = async(() -> register(c.scope(), applicant));
                awaitScopeRowLockWait(c.scope(), registration);
                release.countDown();
                change.get(60, TimeUnit.SECONDS);
                assertThat(errorCodeOf(registration)).as("%s 回目 %d", c, i).isNull();
            } finally {
                release.countDown();
            }
            assertThat(applications(c.scope(), applicant, "PENDING")).as("%s 回目 %d PENDING", c, i).isEqualTo(1);
            assertThat(activeMemberships(c.scope(), applicant)).as("%s 回目 %d 在籍", c, i).isZero();
        }
    }

    // ───────── (b) 登録が先 ─────────

    @ParameterizedTest(name = "{0}")
    @MethodSource("followFirstCases")
    @DisplayName("AC-1127-17(b)/18(b): 登録が先に共有ロックを取っていれば、変更は登録のコミットを待ち、登録は成り立つ（その後の DB の状態は変更の種類どおり）")
    void 登録が先なら登録は成り立つ(Case c) throws Exception {
        for (int i = 0; i < REPEAT; i++) {
            reset(c);
            Long applicant = newUser();
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Future<Object> registration = holdInTransaction(() -> register(c.scope(), applicant), held, release);
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                assertThat(registration.isDone()).as("%s 回目 %d: 登録は止めた位置で待っている", c, i).isFalse();
                Future<Object> change = async(() -> tx.execute(t -> {
                    try {
                        return applyChange(c);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }));
                awaitScopeRowLockWait(c.scope(), change);
                release.countDown();
                assertThat(errorCodeOf(registration)).as("%s 回目 %d 登録", c, i).isNull();
                assertThat(errorCodeOf(change)).as("%s 回目 %d 変更", c, i).isNull();
            } finally {
                release.countDown();
            }
            awaitEventPoolIdle();
            assertStateAfterFollowFirst(c, applicant, i);
        }
    }

    private void assertStateAfterFollowFirst(Case c, Long applicant, int i) {
        String label = c + " 回目 " + i;
        if (c.change() == Change.MEMBERS_AND_ABOVE) {
            if (c.autoApprove()) {
                assertThat(activeMemberships(c.scope(), applicant)).as("%s: SUPPORTER の在籍は終わる", label).isZero();
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE scope_type = ? AND scope_id = ? "
                        + "AND user_id = ? AND left_at IS NOT NULL", Long.class, c.scope().name(),
                        fixture.scopeId(c.scope()), applicant)).as("%s: left_at が入る", label).isEqualTo(1);
            } else {
                assertThat(applications(c.scope(), applicant, "REJECTED")).as("%s: PENDING は REJECTED", label)
                        .isEqualTo(1);
            }
            return;
        }
        if (c.autoApprove()) {
            assertThat(activeMemberships(c.scope(), applicant)).as("%s: 在籍を保つ", label).isEqualTo(1);
        } else {
            assertThat(applications(c.scope(), applicant, "PENDING")).as("%s: PENDING を保つ", label).isEqualTo(1);
        }
        if (c.change() == Change.OFF) {
            assertThat(supporterEnabled(c.scope())).as(label).isFalse();
        } else {
            assertThat(visibility(c.scope())).as(label).isEqualTo(c.change().name());
        }
    }

    // ───────── 補助 ─────────

    /** 各回の前に、公開・ON・未削除・未アーカイブへ戻し、自動承認を置き、キャッシュを落とす。 */
    private void reset(Case c) {
        awaitEventPoolIdle();
        for (Scope scope : Scope.values()) {
            jdbc.update("UPDATE " + table(scope) + " SET visibility = 'PUBLIC', supporter_enabled = 1, deleted_at = NULL, "
                    + "archived_at = NULL WHERE id = ?", fixture.scopeId(scope));
        }
        setAutoApprove(c.scope(), c.autoApprove());
        cacheManager.getCacheNames().forEach(name -> {
            var cache = cacheManager.getCache(name);
            if (cache != null) {
                cache.clear();
            }
        });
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

    /** 設定側の変更を、実際の更新経路（PATCH の Facade・削除・アーカイブの Service）で行う。 */
    private Object applyChange(Case c) {
        Long admin = fixture.user(c.scope(), Actor.ADMIN);
        Long scopeId = fixture.scopeId(c.scope());
        long version = version(c.scope());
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
            default -> {
                Map<String, Object> body = c.change() == Change.OFF
                        ? body("supporterEnabled", false, "version", version)
                        : body("visibility", c.change().name(), "version", version,
                                "confirmSupporterRemoval", c.change() == Change.MEMBERS_AND_ABOVE);
                if (team) {
                    return teamFacade.updateTeam(scopeId, objectMapper.convertValue(body, UpdateTeamRequest.class), admin);
                }
                return organizationDetailFacade.updateOrganization(scopeId,
                        objectMapper.convertValue(body, UpdateOrganizationRequest.class));
            }
        }
    }

    private static String expectedRejection(Case c) {
        return switch (c.change()) {
            case OFF -> "MEMBERSHIP_SUPPORTER_DISABLED";
            case MEMBERS_AND_ABOVE -> "VISIBILITY_001"; // CMP-261010-1128: 自己登録では TEAM_073 を出さない
            case DELETE -> c.scope() == Scope.TEAM ? "TEAM_001" : "ORG_001";
            default -> "VISIBILITY_001";
        };
    }
}
