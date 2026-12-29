package com.mannschaft.app.role;

import com.mannschaft.app.common.event.ReliableEvent;
import com.mannschaft.app.membership.domain.LeaveReason;
import com.mannschaft.app.membership.dto.MembershipLeaveRequest;
import com.mannschaft.app.membership.event.MemberJoinedReliableEvent;
import com.mannschaft.app.membership.event.MemberLeftReliableEvent;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.role.dto.BlockRequest;
import com.mannschaft.app.role.dto.RoleChangeRequest;
import com.mannschaft.app.role.event.RolePurgeEventListener;
import com.mannschaft.app.role.service.BlockService;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.supporter.service.SupporterService;
import com.mannschaft.app.support.test.CommittedEventRecorder;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.team.dto.UpdateTeamRequest;
import com.mannschaft.app.team.service.TeamVisibilityTransitionFacade;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 送信 Webhook（F09.9・CMP-261225-1649）の「参加」「退出」の元になる確実配信イベントを、業務の入口ごとに実 MySQL・実 commit で
 * 数える契約テスト。
 *
 * <p>外部へ知らせるのは「正式メンバーが新しく参加した」「正式メンバーの在籍が実際に終わった」だけ。サポーター、役割変更に伴う
 * 在籍の付け替え、オーナー譲渡の補填、非公開化の一括終了は 0 件であることを固定する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261225-1649 参加・退出の確実配信イベントの発行")
class MembershipReliableEventIT extends InviteAcceptanceItSupport {

    @Autowired private RoleService roleService;
    @Autowired private MembershipService membershipService;
    @Autowired private BlockService blockService;
    @Autowired private SupporterService supporterService;
    @Autowired private TeamVisibilityTransitionFacade visibilityFacade;
    @Autowired private PlatformAccountAffiliationPolicy affiliationPolicy;
    @Autowired private RolePurgeEventListener rolePurgeEventListener;

    private final List<Scope> eventScopes = new ArrayList<>();
    private final List<AutoCloseable> recorders = new ArrayList<>();

    @AfterEach
    void cleanUpEventRows() throws Exception {
        for (AutoCloseable recorder : recorders) {
            recorder.close();
        }
        for (Scope scope : eventScopes) {
            String column = "TEAM".equals(scope.type()) ? "team" : "organization";
            jdbc.update("DELETE FROM " + column + "_blocks WHERE " + column + "_id = ?", scope.id());
            jdbc.update("DELETE FROM role_permission_cache_generations WHERE scope_type = ? AND scope_id = ?",
                    scope.type(), scope.id());
            jdbc.update("DELETE FROM supporter_applications WHERE scope_type = ? AND scope_id = ?",
                    scope.type(), scope.id());
        }
    }

    // ───────── 参加 ─────────

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("招待の受諾で参加が 1 件だけ発行される（在籍行・スコープを指し、もう一度受諾しても増えない）")
    void 招待の受諾で参加が1件(String type) {
        Scope scope = eventScope(type);
        Long joiner = user();
        CommittedEventRecorder<MemberJoinedReliableEvent> joined = joined(scope);
        CommittedEventRecorder<MemberLeftReliableEvent> left = left(scope);

        accept(plaintext(token(scope, 0L)), joiner);

        assertThat(joined.events()).hasSize(1);
        MemberJoinedReliableEvent event = joined.events().get(0);
        assertThat(event.eventId()).isNotNull();
        assertThat(event.membershipId()).isEqualTo(activeMembershipId(joiner, scope));
        assertThat(event.teamId()).isEqualTo("TEAM".equals(type) ? scope.id() : null);
        assertThat(event.organizationId()).isEqualTo("TEAM".equals(type) ? null : scope.id());
        assertThat(event.occurredAtInstant()).isCloseTo(Instant.now(), within(Duration.ofMinutes(1)));

        business(() -> accept(plaintext(token(scope, 0L)), joiner));
        assertThat(joined.events()).as("在籍済みの再受諾では増えない").hasSize(1);
        assertThat(left.events()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("サポーターの登録・承認・解除では参加も退出も発行されない")
    void サポーターは0件(String type) {
        Scope scope = eventScope(type);
        Long follower = user();
        List<CommittedEventRecorder<? extends ReliableEvent>> recorded = List.of(joined(scope), left(scope));

        follow(scope, follower);
        assertThat(activeKinds(follower, scope)).containsExactly("SUPPORTER");
        supporterService.unfollow(follower, type, scope.id());
        assertThat(activeKinds(follower, scope)).isEmpty();

        Long applicant = user();
        jdbc.update("INSERT INTO supporter_applications (scope_type, scope_id, user_id, status, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'PENDING', UTC_TIMESTAMP(), UTC_TIMESTAMP())", type, scope.id(), applicant);
        Long applicationId = jdbc.queryForObject("SELECT id FROM supporter_applications WHERE scope_type = ? "
                + "AND scope_id = ? AND user_id = ?", Long.class, type, scope.id(), applicant);
        var projection = supporterService.findApplicantProjection(List.of(applicationId), type, scope.id());
        PlatformAccountAffiliationPolicy.runJudged(affiliationPolicy.judge(List.of(applicant)),
                () -> supporterService.approve(applicationId, type, scope.id(), projection));
        assertThat(activeKinds(applicant, scope)).containsExactly("SUPPORTER");

        assertNothingPublished(recorded);
    }

    // ───────── 役割変更・オーナー譲渡 ─────────

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("役割変更（SUPPORTER→MEMBER、MEMBER→SUPPORTER、MEMBER→GUEST、GUEST→MEMBER）では参加も退出も発行されない")
    void 役割変更は0件(String type) {
        Scope scope = eventScope(type);
        Long admin = admin(scope);
        Long target = user();
        insertMembership(scope, target, "SUPPORTER");
        List<CommittedEventRecorder<? extends ReliableEvent>> recorded = List.of(joined(scope), left(scope));

        changeRole(scope, target, "MEMBER", admin);
        assertThat(activeKinds(target, scope)).containsExactly("MEMBER");
        changeRole(scope, target, "SUPPORTER", admin);
        assertThat(activeKinds(target, scope)).containsExactly("SUPPORTER");
        changeRole(scope, target, "MEMBER", admin);
        changeRole(scope, target, "GUEST", admin);
        assertThat(activeKinds(target, scope)).isEmpty();
        changeRole(scope, target, "MEMBER", admin);
        assertThat(activeKinds(target, scope)).containsExactly("MEMBER");

        assertNothingPublished(recorded);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("オーナー譲渡で欠けていた在籍行が補填されても、参加は発行されない")
    void オーナー譲渡は0件(String type) {
        Scope scope = eventScope(type);
        // どちらも user_roles だけで在籍行が無い（移行前の欠落データ）。譲渡で 2 行が補填される。
        Long owner = admin(scope);
        Long successor = user();
        insertUserRole(scope, successor);
        List<CommittedEventRecorder<? extends ReliableEvent>> recorded = List.of(joined(scope), left(scope));

        roleService.transferOwnership(scope.id(), type, owner, successor);

        assertThat(activeKinds(owner, scope)).as("在籍行は補填される").containsExactly("MEMBER");
        assertThat(activeKinds(successor, scope)).containsExactly("MEMBER");
        assertNothingPublished(recorded);
    }

    // ───────── 退出 ─────────

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("除名・自主退会・ブロック・退会後の所属整理で、退出が各 1 件発行される")
    void 退出は各1件(String type) {
        Scope scope = eventScope(type);
        Long admin = admin(scope);

        Long removed = member(scope);
        assertLeftOnce(scope, removed, () -> roleService.removeMember(scope.id(), type, removed, admin));

        Long leaver = member(scope);
        assertLeftOnce(scope, leaver, () -> roleService.leaveScope(leaver, scope.id(), type));

        Long bareLeaver = user();
        insertMembership(scope, bareLeaver, "MEMBER");
        assertLeftOnce(scope, bareLeaver, () -> roleService.leaveScope(bareLeaver, scope.id(), type));

        Long blocked = member(scope);
        assertLeftOnce(scope, blocked,
                () -> blockService.blockUser(scope.id(), type, new BlockRequest(blocked, "試験"), admin));

        Long purged = member(scope);
        assertLeftOnce(scope, purged, () -> roleService.removeMemberWithoutAdminCheck(scope.id(), type, purged));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("退会の物理削除で users 行が消えた後に整理が走っても、退出が 1 件発行される")
    void users行を消した後の退会整理でも退出が1件(String type) {
        Scope scope = eventScope(type);
        Long purged = member(scope);
        // 本番の順: AccountPurgeService が users 行を消して commit し、その後に role ドメインの整理が走る
        jdbc.update("DELETE FROM users WHERE id = ?", purged);

        assertLeftOnce(scope, purged, () -> assertThat(rolePurgeEventListener.retryPurge(purged)).isTrue());
    }

    @Test
    @DisplayName("退会後の所属整理で終わった在籍を後から明示終了しても（共有の扱いの上書きだけ）、退出は増えない")
    void 共有の扱いの上書きは0件() {
        Scope team = eventScope("TEAM");
        Long purged = member(team);
        Long membershipId = activeMembershipId(purged, team);
        CommittedEventRecorder<MemberLeftReliableEvent> left = left(team);
        roleService.removeMemberWithoutAdminCheck(team.id(), "TEAM", purged);
        assertThat(left.events()).hasSize(1);

        MembershipLeaveRequest explicit = new MembershipLeaveRequest();
        explicit.setLeaveReason(LeaveReason.REMOVED);
        membershipService.leave(membershipId, explicit);

        assertThat(jdbc.queryForObject("SELECT effort_share_disposition FROM memberships WHERE id = ?", String.class,
                membershipId)).isEqualTo("REVOKED");
        assertThat(left.events()).hasSize(1);
    }

    @Test
    @DisplayName("非公開化でサポーターとゲストの在籍が一括で終わっても、退出は発行されない")
    void 非公開化の一括退出は0件() {
        Scope team = eventScope("TEAM");
        Long admin = admin(team);
        Long supporter = user();
        insertMembership(team, supporter, "SUPPORTER");
        Long guest = guestWithMembership(team);
        CommittedEventRecorder<MemberLeftReliableEvent> left = left(team);

        UpdateTeamRequest req = new UpdateTeamRequest();
        req.setVisibility("MEMBERS_AND_ABOVE");
        req.setConfirmSupporterRemoval(true);
        req.setVersion(jdbc.queryForObject("SELECT version FROM teams WHERE id = ?", Long.class, team.id()));
        visibilityFacade.updateTeam(team.id(), req, admin);

        assertThat(activeKinds(supporter, team)).as("一括で外れている").isEmpty();
        assertThat(activeKinds(guest, team)).isEmpty();
        assertThat(left.events()).isEmpty();
    }

    // ───────── 巻き戻し ─────────

    @Test
    @DisplayName("参加・退出の業務が巻き戻れば、どちらも 0 件")
    void 巻き戻れば0件() {
        Scope team = eventScope("TEAM");
        Long joiner = user();
        Long leaver = member(team);
        var grantService = context.getBean(com.mannschaft.app.role.service.MembershipGrantService.class);
        CommittedEventRecorder<MemberJoinedReliableEvent> joined = joined(team);
        CommittedEventRecorder<MemberLeftReliableEvent> left = left(team);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            grantService.grantMemberRole("TEAM", team.id(), joiner, leaver, "JOIN_REQUEST");
            roleService.leaveScope(leaver, team.id(), "TEAM");
            status.setRollbackOnly();
        });

        assertThat(activeKinds(joiner, team)).isEmpty();
        assertThat(activeKinds(leaver, team)).containsExactly("MEMBER");
        assertThat(joined.events()).isEmpty();
        assertThat(left.events()).isEmpty();
    }

    // ───────── 補助 ─────────

    private Scope eventScope(String type) {
        Scope scope = scope(type);
        eventScopes.add(scope);
        for (String role : List.of("ADMIN", "MEMBER", "SUPPORTER", "GUEST")) {
            inTx(() -> {
                RoleSeedSupport.ensureCanonical(jdbc, role);
                return null;
            });
        }
        return scope;
    }

    private CommittedEventRecorder<MemberJoinedReliableEvent> joined(Scope scope) {
        CommittedEventRecorder<MemberJoinedReliableEvent> recorder = new CommittedEventRecorder<>(context,
                MemberJoinedReliableEvent.class, e -> matches(scope, e.teamId(), e.organizationId()));
        recorders.add(recorder);
        return recorder;
    }

    private CommittedEventRecorder<MemberLeftReliableEvent> left(Scope scope) {
        CommittedEventRecorder<MemberLeftReliableEvent> recorder = new CommittedEventRecorder<>(context,
                MemberLeftReliableEvent.class, e -> matches(scope, e.teamId(), e.organizationId()));
        recorders.add(recorder);
        return recorder;
    }

    /** 種別を取り違えたイベントも数えられるよう、どちらかの ID が一致すれば対象にする。 */
    private static boolean matches(Scope scope, Long teamId, Long organizationId) {
        return scope.id().equals("TEAM".equals(scope.type()) ? teamId : organizationId);
    }

    private static void assertNothingPublished(List<CommittedEventRecorder<? extends ReliableEvent>> recorders) {
        for (CommittedEventRecorder<? extends ReliableEvent> recorder : recorders) {
            assertThat(recorder.events()).isEmpty();
        }
    }

    private void assertLeftOnce(Scope scope, Long userId, Runnable action) {
        Long membershipId = activeMembershipId(userId, scope);
        try (CommittedEventRecorder<MemberLeftReliableEvent> left = left(scope);
             CommittedEventRecorder<MemberJoinedReliableEvent> joined = joined(scope)) {
            action.run();
            assertThat(activeKinds(userId, scope)).isEmpty();
            assertThat(left.events()).extracting(MemberLeftReliableEvent::membershipId).containsExactly(membershipId);
            assertThat(joined.events()).isEmpty();
        }
    }

    /** 招待で参加した人と同じ形（在籍行＋ user_roles の MEMBER 行）。 */
    private Long member(Scope scope) {
        Long id = user();
        insertMembership(scope, id, "MEMBER");
        insertUserRole(scope, id);
        return id;
    }

    private Long guestWithMembership(Scope scope) {
        Long id = actorWithRole(scope, "GUEST", RoleSeedSupport.priorityOf("GUEST", 6));
        insertMembership(scope, id, "MEMBER");
        return id;
    }

    private void follow(Scope scope, Long userId) {
        PlatformAccountAffiliationPolicy.runJudged(affiliationPolicy.judge(List.of(userId)),
                () -> supporterService.follow(userId, scope.type(), scope.id()));
    }

    private void changeRole(Scope scope, Long target, String role, Long actor) {
        roleService.changeRole(scope.id(), scope.type(), target,
                new RoleChangeRequest(roles.findByName(role).orElseThrow().getId()), actor);
    }

    private Long activeMembershipId(Long userId, Scope scope) {
        return jdbc.queryForObject("SELECT id FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ? "
                + "AND left_at IS NULL", Long.class, userId, scope.type(), scope.id());
    }

    private List<String> activeKinds(Long userId, Scope scope) {
        return jdbc.queryForList("SELECT role_kind FROM memberships WHERE user_id = ? AND scope_type = ? "
                + "AND scope_id = ? AND left_at IS NULL", String.class, userId, scope.type(), scope.id());
    }
}
