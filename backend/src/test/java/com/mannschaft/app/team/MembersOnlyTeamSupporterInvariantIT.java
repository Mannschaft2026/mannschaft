package com.mannschaft.app.team;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.dto.RoleChangeRequest;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.supporter.SupporterApplicationStatus;
import com.mannschaft.app.supporter.entity.SupporterApplicationEntity;
import com.mannschaft.app.supporter.repository.SupporterApplicationRepository;
import com.mannschaft.app.supporter.service.SupporterService;
import com.mannschaft.app.team.dto.UpdateTeamRequest;
import com.mannschaft.app.team.service.TeamVisibilityTransitionFacade;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261124-0159 PR-T: 非公開チームにサポーター・ゲストが在籍しない不変条件の番人（F00 §20.6 {@code MembersOnlyTeamSupporterInvariantIT}）と、
 * 非公開化の後始末の問い合わせ本数が人数に比例しないことの番人（AC-0159-106）。
 *
 * <p>非公開化・申請承認・ロール変更の操作列の後、非公開チームに在籍中の SUPPORTER（{@code memberships.role_kind='SUPPORTER'
 * AND left_at IS NULL}）と GUEST（{@code user_roles}）、PENDING のサポーター申請、未失効の SUPPORTER 招待トークンが 0 件であること。
 * 招待承諾との並行は {@code MembersOnlyTransitionRaceIT}。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-T 非公開チームの不変条件と後始末の問い合わせ本数（AC-0159-53/106・F00 §20.6）")
class MembersOnlyTeamSupporterInvariantIT extends AbstractMySqlIntegrationTest {

    @Autowired private TeamVisibilityTransitionFacade facade;
    @Autowired private SupporterService supporterService;
    @Autowired private PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    @Autowired private RoleService roleService;
    @Autowired private RoleRepository roleRepository;
    @Autowired private SupporterApplicationRepository applicationRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired @Qualifier("event-pool") private ThreadPoolTaskExecutor eventPool;
    @PersistenceContext private EntityManager em;

    private final List<ScopeContentFixture> fixtures = new ArrayList<>();
    private final List<Long> extraUsers = new ArrayList<>();

    private TransactionTemplate tx() {
        return new TransactionTemplate(transactionManager);
    }

    @AfterEach
    void tearDown() {
        try {
            await().atMost(Duration.ofSeconds(60)).until(() -> eventPool.getThreadPoolExecutor().getQueue().isEmpty()
                    && eventPool.getActiveCount() == 0);
        } finally {
            tx().executeWithoutResult(t -> {
                for (ScopeContentFixture fixture : fixtures) {
                    jdbc.update("DELETE FROM supporter_applications WHERE scope_type = 'TEAM' AND scope_id = ?",
                            fixture.teamId);
                    jdbc.update("DELETE FROM role_permission_cache_generations WHERE scope_type = 'TEAM' AND scope_id = ?",
                            fixture.teamId);
                    for (Long userId : fixture.users.values()) {
                        jdbc.update("DELETE FROM notifications WHERE user_id = ?", userId);
                    }
                    fixture.delete(em);
                }
                for (Long userId : extraUsers) {
                    jdbc.update("DELETE FROM notifications WHERE user_id = ?", userId);
                    jdbc.update("DELETE FROM memberships WHERE user_id = ?", userId);
                    jdbc.update("DELETE FROM users WHERE id = ?", userId);
                }
            });
        }
    }

    /** 公開チーム（SUPPORTERS_AND_ABOVE）のフィクスチャ（在籍サポーター 1・GUEST 1 を含む）。 */
    private ScopeContentFixture publicTeam() {
        ScopeContentFixture fixture = tx().execute(t -> {
            ScopeContentFixture f = ScopeContentFixture.create(em);
            ScopeContentFixture.setTeamVisibility(em, f.teamId, "SUPPORTERS_AND_ABOVE");
            return f;
        });
        fixtures.add(fixture);
        return fixture;
    }

    private Long newUser() {
        Long id = 9_599_000_000L + ThreadLocalRandom.current().nextLong(0, 900_000_000L);
        MembershipTestHelper.insertActiveUser(em, id);
        extraUsers.add(id);
        return id;
    }

    private Long pendingApplication(Long teamId) {
        return tx().execute(t -> {
            Long applicant = newUser();
            return applicationRepository.saveAndFlush(SupporterApplicationEntity.builder()
                    .scopeType("TEAM").scopeId(teamId).userId(applicant)
                    .status(SupporterApplicationStatus.PENDING).build()).getId();
        });
    }

    private void transition(Long teamId, Long actor) {
        UpdateTeamRequest req = new UpdateTeamRequest();
        req.setVisibility("MEMBERS_AND_ABOVE");
        req.setConfirmSupporterRemoval(true);
        req.setVersion(jdbc.queryForObject("SELECT version FROM teams WHERE id = ?", Long.class, teamId));
        facade.updateTeam(teamId, req, actor);
    }

    /** 不変条件の 4 種（在籍サポーター・GUEST・PENDING 申請・未失効の SUPPORTER 招待トークン）。 */
    private Map<String, Long> invariant(Long teamId) {
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("activeSupporters", jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE scope_type = 'TEAM' "
                + "AND scope_id = ? AND role_kind = 'SUPPORTER' AND left_at IS NULL", Long.class, teamId));
        counts.put("guests", jdbc.queryForObject("SELECT COUNT(*) FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                + "WHERE ur.team_id = ? AND r.name = 'GUEST'", Long.class, teamId));
        counts.put("pendingApplications", jdbc.queryForObject("SELECT COUNT(*) FROM supporter_applications "
                + "WHERE scope_type = 'TEAM' AND scope_id = ? AND status = 'PENDING'", Long.class, teamId));
        counts.put("supporterTokens", jdbc.queryForObject("SELECT COUNT(*) FROM invite_tokens t JOIN roles r "
                + "ON r.id = t.role_id WHERE t.team_id = ? AND r.name = 'SUPPORTER' AND t.revoked_at IS NULL",
                Long.class, teamId));
        return counts;
    }

    private static Map<String, Long> zero() {
        Map<String, Long> zero = new LinkedHashMap<>();
        zero.put("activeSupporters", 0L);
        zero.put("guests", 0L);
        zero.put("pendingApplications", 0L);
        zero.put("supporterTokens", 0L);
        return zero;
    }

    private static BusinessException business(Runnable call) {
        try {
            call.run();
        } catch (BusinessException e) {
            return e;
        }
        return fail("BusinessException が投げられなかった");
    }

    /**
     * Controller（TeamController#approveSupporterApplication）と同じく、申請者の運営アカウント判定（戦役 Z-A PR2）を
     * 取引の外で済ませてから承認する。
     */
    private void approve(Long applicationId, Long teamId) {
        // CMP-261010-1128: スコープで絞った投影の申請者を判定し、同じ投影を承認へ渡す（本番の Controller と同じ配線）
        com.mannschaft.app.supporter.service.ApplicantProjection projection = supporterService.findApplicantProjection(List.of(applicationId), "TEAM", teamId);
        PlatformAccountAffiliationPolicy.runJudged(
                platformAccountAffiliationPolicy.judge(projection.userIds()),
                () -> supporterService.approve(applicationId, "TEAM", teamId, projection));
    }

    private Long roleId(String name) {
        return roleRepository.findByName(name).orElseThrow().getId();
    }

    @Test
    @DisplayName("F00 §20.6: 申請承認でサポーターを増やした後に非公開化し、その後の承認・降格・GUEST 付与を試みても、非公開チームの在籍サポーター・GUEST・PENDING・SUPPORTER トークンは 0")
    void 操作列の後も不変条件が成り立つ() {
        ScopeContentFixture team = publicTeam();
        Long admin = team.user(Actor.ADMIN);
        // 公開チームの間に正規の入口でサポーター・ゲストを増やす
        approve(pendingApplication(team.teamId), team.teamId);
        Long leftoverApplication = pendingApplication(team.teamId);

        transition(team.teamId, admin);
        assertThat(invariant(team.teamId)).isEqualTo(zero());
        assertThat(jdbc.queryForObject("SELECT status FROM supporter_applications WHERE id = ?", String.class,
                leftoverApplication)).isEqualTo("REJECTED");

        // 非公開化の後の入口はすべて関所で拒否され、不変条件は崩れない（是正前データを模した PENDING を置いて承認を試みる）
        Long lateApplication = pendingApplication(team.teamId);
        business(() -> approve(lateApplication, team.teamId));
        business(() -> roleService.changeRole(team.teamId, "TEAM", team.user(Actor.MEMBER),
                new RoleChangeRequest(roleId("SUPPORTER")), admin));
        business(() -> roleService.assignRole(team.teamId, "TEAM", team.user(Actor.OTHER_ORG_MEMBER),
                roleId("GUEST"), admin));
        Map<String, Long> after = invariant(team.teamId);
        assertThat(after.get("activeSupporters")).isZero();
        assertThat(after.get("guests")).isZero();
        assertThat(after.get("supporterTokens")).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM supporter_applications WHERE id = ?", String.class,
                lateApplication)).as("関所で拒否され承認されない").isEqualTo("PENDING");
    }

    @Test
    @DisplayName("AC-0159-106: 非公開化の後始末の SQL 本数は在籍サポーター 1 人・100 人・1,000 人で同一（AFTER_COMMIT の通知作成は除く）")
    void 後始末の問い合わせ本数は人数に比例しない() {
        Map<Integer, Integer> counts = new LinkedHashMap<>();
        for (int supporters : new int[]{1, 100, 1000}) {
            ScopeContentFixture team = publicTeam();
            tx().executeWithoutResult(t -> {
                for (int i = 1; i < supporters; i++) {
                    Long id = newUser();
                    MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, team.teamId, RoleKind.SUPPORTER);
                }
            });
            int statements;
            try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
                transition(team.teamId, team.user(Actor.ADMIN));
                statements = capture.totalCount();
            }
            assertThat(invariant(team.teamId).get("activeSupporters")).isZero();
            counts.put(supporters, statements);
        }
        assertThat(counts.values()).as("人数ごとの SQL 本数 %s", counts).containsOnly(counts.get(1));
    }
}
