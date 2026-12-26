package com.mannschaft.app.supporter.service;

import static com.mannschaft.app.role.service.PlatformAccountJudgedFixture.judged;
import static com.mannschaft.app.role.service.PlatformAccountJudgedFixture.general;
import static com.mannschaft.app.role.service.PlatformAccountJudgedFixture.run;
import com.mannschaft.app.common.MembersOnlyTeamEntryGuard;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.membership.domain.LeaveReason;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.dto.MembershipCreateRequest;
import com.mannschaft.app.membership.dto.MembershipLeaveRequest;
import com.mannschaft.app.membership.entity.MembershipEntity;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.provisioning.service.ProvisioningGate;
import com.mannschaft.app.supporter.SupporterApplicationStatus;
import com.mannschaft.app.supporter.SupporterErrorCode;
import com.mannschaft.app.supporter.dto.BulkApproveRequest;
import com.mannschaft.app.supporter.dto.FollowStatusResponse;
import com.mannschaft.app.supporter.entity.SupporterApplicationEntity;
import com.mannschaft.app.supporter.entity.SupporterSettingsEntity;
import com.mannschaft.app.supporter.repository.SupporterApplicationRepository;
import com.mannschaft.app.supporter.repository.SupporterSettingsRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link SupporterService} 単体テスト。
 *
 * <p>F00.5 Phase 5: SupporterService の承認フローが
 * MembershipService 経由（memberships テーブル）に移管されたことを検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SupporterService 単体テスト")
class SupporterServiceTest {

    @Mock
    private SupporterApplicationRepository applicationRepository;

    @Mock
    private SupporterSettingsRepository settingsRepository;

    @Mock
    private MembershipService membershipService;

    @Mock
    private MembershipRepository membershipRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private MediaUrlResolver mediaUrlResolver;

    @Mock
    private ProvisioningGate provisioningGate;

    @org.mockito.Mock
    private com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    /** CMP-261124-0159: 入口の関所の判定（既定は公開チーム扱い＝false・何もしない）。 */
    @Mock private MembersOnlyTeamEntryGuard membersOnlyTeamEntryGuard;

    @InjectMocks
    private SupporterService service;

    /**
     * CMP-261010-1128: 自己登録の関所は判定結果（enum）を返す。既定は PUBLIC × ON の許可（従来の「関所が何もしない」モックに相当）。
     * 個別の試験は given(...) で上書きする。
     */
    @org.junit.jupiter.api.BeforeEach
    void allowSelfRegistrationByDefault() {
        org.mockito.Mockito.lenient().when(membersOnlyTeamEntryGuard.lockUsersThenAssertSelfRegistrationAllowed(any(), any(), any()))
                .thenReturn(MembersOnlyTeamEntryGuard.SelfRegistrationDecision.ALLOW_PUBLIC);
    }


    // ============================================================
    // follow()
    // ============================================================

    @Nested
    @DisplayName("follow() — サポーター申請")
    class FollowTest {

        @Test
        @DisplayName("自動承認ON: membershipService.join() が SUPPORTER で呼ばれる")
        void autoApprove_calls_membershipService_join() {
            given(membershipRepository.existsActiveByUserAndScope(10L, ScopeType.TEAM, 20L))
                    .willReturn(false);
            given(settingsRepository.findByScopeTypeAndScopeId("TEAM", 20L))
                    .willReturn(Optional.of(settingsEntity(true)));

            // MembershipService.join() は MembershipDto を返すが、戻り値は使わないので null で OK
            given(membershipService.join(any(MembershipCreateRequest.class))).willReturn(null);

            ApiResponse<FollowStatusResponse> resp = judged(general(10L), () -> service.follow(10L, "TEAM", 20L));

            assertThat(resp.getData().status()).isEqualTo("APPROVED");

            ArgumentCaptor<MembershipCreateRequest> captor =
                    ArgumentCaptor.forClass(MembershipCreateRequest.class);
            verify(membershipService).join(captor.capture());
            MembershipCreateRequest req = captor.getValue();
            assertThat(req.getUserId()).isEqualTo(10L);
            assertThat(req.getScopeType()).isEqualTo(ScopeType.TEAM);
            assertThat(req.getScopeId()).isEqualTo(20L);
            assertThat(req.getRoleKind()).isEqualTo(RoleKind.SUPPORTER);
            assertThat(req.getSource()).isEqualTo("SELF_SUPPORTER_REGISTRATION");
        }

        @Test
        @DisplayName("自動承認OFF: PENDING 申請レコードが作成される（membershipService.join() は呼ばれない）")
        void manualApprove_creates_pending_application() {
            given(membershipRepository.existsActiveByUserAndScope(10L, ScopeType.TEAM, 20L))
                    .willReturn(false);
            given(settingsRepository.findByScopeTypeAndScopeId("TEAM", 20L))
                    .willReturn(Optional.of(settingsEntity(false)));
            given(applicationRepository.existsByScopeTypeAndScopeIdAndUserId("TEAM", 20L, 10L)).willReturn(false);
            given(applicationRepository.save(any(SupporterApplicationEntity.class)))
                    .willAnswer(inv -> inv.getArgument(0));

            ApiResponse<FollowStatusResponse> resp = judged(general(10L), () -> service.follow(10L, "TEAM", 20L));

            assertThat(resp.getData().status()).isEqualTo("PENDING");
            verify(membershipService, never()).join(any());
        }

        @Test
        @DisplayName("既にアクティブなメンバーシップあり → SUPPORTER_002 例外")
        void alreadyMember_throws() {
            given(membershipRepository.existsActiveByUserAndScope(10L, ScopeType.TEAM, 20L))
                    .willReturn(true);

            assertThatThrownBy(() -> judged(general(10L), () -> service.follow(10L, "TEAM", 20L)))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", SupporterErrorCode.SUPPORTER_002);
            verify(membershipService, never()).join(any());
        }

        @Test
        @DisplayName("CMP-261010-1127: 在籍中の 409 SUPPORTER_002 は自己登録の関所より前に返す（関所を呼ばない）")
        void alreadyMember_beforeSelfRegistrationGuard() {
            given(membershipRepository.existsActiveByUserAndScope(10L, ScopeType.ORGANIZATION, 20L))
                    .willReturn(true);

            assertThatThrownBy(() -> judged(general(10L), () -> service.follow(10L, "ORGANIZATION", 20L)))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", SupporterErrorCode.SUPPORTER_002);
            verify(membersOnlyTeamEntryGuard, never()).lockUsersThenAssertSelfRegistrationAllowed(any(), any(), any());
        }

        @Test
        @DisplayName("CMP-261010-1127: 自己登録の関所が拒否すれば申請も在籍も作らない（承認用の 0159 の関所は呼ばない）")
        void selfRegistrationGuardRejects_noWrites() {
            given(membershipRepository.existsActiveByUserAndScope(10L, ScopeType.ORGANIZATION, 20L))
                    .willReturn(false);
            // CMP-261010-1128: 関所は例外を投げず判定結果を返す（限定公開 × OFF の拒否 → follow が 403 VISIBILITY_001 に変換）
            given(membersOnlyTeamEntryGuard.lockUsersThenAssertSelfRegistrationAllowed("ORGANIZATION", 20L, 10L))
                    .willReturn(MembersOnlyTeamEntryGuard.SelfRegistrationDecision.DISABLED_RESTRICTED);

            assertThatThrownBy(() -> judged(general(10L), () -> service.follow(10L, "ORGANIZATION", 20L)))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode",
                            com.mannschaft.app.common.visibility.VisibilityErrorCode.VISIBILITY_001);
            verify(membershipService, never()).join(any());
            verify(applicationRepository, never()).save(any());
            verify(membersOnlyTeamEntryGuard, never()).lockUsersThenAssertSupporterEntryAllowed(any(), any(Long[].class));
        }

        @Test
        @DisplayName("CMP-261010-1127 検分: users 行のロック後の在籍の読み直しで在籍済みなら 409 SUPPORTER_002（申請も在籍も作らない）")
        void enrolledWhileWaitingForUserLock_conflict() {
            given(membershipRepository.existsActiveByUserAndScope(10L, ScopeType.TEAM, 20L)).willReturn(false);
            given(membershipService.isActiveMember(10L, ScopeType.TEAM, 20L)).willReturn(true);

            assertThatThrownBy(() -> judged(general(10L), () -> service.follow(10L, "TEAM", 20L)))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", SupporterErrorCode.SUPPORTER_002);
            org.mockito.InOrder order = org.mockito.Mockito.inOrder(membersOnlyTeamEntryGuard, membershipRepository,
                    membershipService);
            order.verify(membershipRepository).existsActiveByUserAndScope(10L, ScopeType.TEAM, 20L);
            order.verify(membersOnlyTeamEntryGuard).lockUsersThenAssertSelfRegistrationAllowed("TEAM", 20L, 10L);
            order.verify(membershipService).isActiveMember(10L, ScopeType.TEAM, 20L);
            verify(membershipService, never()).join(any());
            verify(applicationRepository, never()).save(any());
        }

        @Test
        @DisplayName("申請行が既にある（CMP-261010-1127 以降はステータスを問わない）→ SUPPORTER_001 例外")
        void alreadyPending_throws() {
            given(membershipRepository.existsActiveByUserAndScope(10L, ScopeType.TEAM, 20L))
                    .willReturn(false);
            given(settingsRepository.findByScopeTypeAndScopeId("TEAM", 20L))
                    .willReturn(Optional.of(settingsEntity(false)));
            given(applicationRepository.existsByScopeTypeAndScopeIdAndUserId("TEAM", 20L, 10L)).willReturn(true);

            assertThatThrownBy(() -> judged(general(10L), () -> service.follow(10L, "TEAM", 20L)))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", SupporterErrorCode.SUPPORTER_001);
        }
    }

    // ============================================================
    // CMP-261010-1128 AC-06: 自己登録の関所の判定結果（enum）→ 外部応答の変換（SupporterService#follow の一箇所）
    // ============================================================

    @Nested
    @DisplayName("CMP-261010-1128 AC-06: follow() は関所の判定結果を §2.1-4 の表どおりに外部応答へ変換する")
    class FollowDecisionConversionTest {

        private void decide(String scopeType, MembersOnlyTeamEntryGuard.SelfRegistrationDecision decision) {
            given(membershipRepository.existsActiveByUserAndScope(10L, ScopeType.valueOf(scopeType), 20L)).willReturn(false);
            given(membersOnlyTeamEntryGuard.lockUsersThenAssertSelfRegistrationAllowed(scopeType, 20L, 10L))
                    .willReturn(decision);
        }

        @org.junit.jupiter.params.ParameterizedTest(name = "{0} {1} → {2}")
        @org.junit.jupiter.params.provider.CsvSource({
                "TEAM, NOT_FOUND, TEAM_001",
                "ORGANIZATION, NOT_FOUND, ORG_001",
                "TEAM, ARCHIVED, VISIBILITY_001",
                "ORGANIZATION, ARCHIVED, VISIBILITY_001",
                "TEAM, MEMBERS_ONLY, VISIBILITY_001",
                "TEAM, BLOCKED_RESTRICTED, VISIBILITY_001",
                "ORGANIZATION, BLOCKED_RESTRICTED, VISIBILITY_001",
                "TEAM, BLOCKED_PUBLIC, TEAM_004",
                "ORGANIZATION, BLOCKED_PUBLIC, TEAM_004",
                "TEAM, DISABLED_RESTRICTED, VISIBILITY_001",
                "ORGANIZATION, DISABLED_RESTRICTED, VISIBILITY_001",
                "TEAM, DISABLED_PUBLIC, MEMBERSHIP_SUPPORTER_DISABLED",
                "ORGANIZATION, DISABLED_PUBLIC, MEMBERSHIP_SUPPORTER_DISABLED"})
        @DisplayName("拒否の判定は表どおりの外部コードになり（TEAM_073 を出さない）、申請も在籍も作らない")
        void 拒否の変換(String scopeType, MembersOnlyTeamEntryGuard.SelfRegistrationDecision decision, String expectedCode) {
            decide(scopeType, decision);

            assertThatThrownBy(() -> judged(general(10L), () -> service.follow(10L, scopeType, 20L)))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode().getCode()).isEqualTo(expectedCode));
            verify(membershipService, never()).join(any());
            verify(applicationRepository, never()).save(any());
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(strings = {"TEAM", "ORGANIZATION"})
        @DisplayName("ALLOW_RESTRICTED（限定公開 × ON）は自動承認の設定を読まずに PENDING を作る（A1。join は呼ばない）")
        void 限定公開は常にPENDING(String scopeType) {
            decide(scopeType, MembersOnlyTeamEntryGuard.SelfRegistrationDecision.ALLOW_RESTRICTED);
            org.mockito.Mockito.lenient().when(settingsRepository.findByScopeTypeAndScopeId(scopeType, 20L))
                    .thenReturn(Optional.of(settingsEntity(true)));
            given(applicationRepository.save(any(SupporterApplicationEntity.class))).willAnswer(inv -> inv.getArgument(0));

            ApiResponse<FollowStatusResponse> resp = judged(general(10L), () -> service.follow(10L, scopeType, 20L));

            assertThat(resp.getData().status()).isEqualTo("PENDING");
            verify(membershipService, never()).join(any());
            verify(settingsRepository, never()).findByScopeTypeAndScopeId(any(), any());
            ArgumentCaptor<SupporterApplicationEntity> saved = ArgumentCaptor.forClass(SupporterApplicationEntity.class);
            verify(applicationRepository).save(saved.capture());
            assertThat(saved.getValue().getStatus()).isEqualTo(SupporterApplicationStatus.PENDING);
        }

        @Test
        @DisplayName("ALLOW_PUBLIC（PUBLIC × ON）は従来どおり自動承認の設定に従う（ON なら即時承認）")
        void PUBLICは自動承認に従う() {
            decide("TEAM", MembersOnlyTeamEntryGuard.SelfRegistrationDecision.ALLOW_PUBLIC);
            given(settingsRepository.findByScopeTypeAndScopeId("TEAM", 20L)).willReturn(Optional.of(settingsEntity(true)));

            ApiResponse<FollowStatusResponse> resp = judged(general(10L), () -> service.follow(10L, "TEAM", 20L));

            assertThat(resp.getData().status()).isEqualTo("APPROVED");
            verify(membershipService).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("判定結果の定数は §2.2 の 9 種（限定公開かどうかを含む）")
        void 判定結果の定数() {
            assertThat(java.util.Arrays.stream(MembersOnlyTeamEntryGuard.SelfRegistrationDecision.values()).map(Enum::name))
                    .containsExactlyInAnyOrder("NOT_FOUND", "ARCHIVED", "MEMBERS_ONLY", "BLOCKED_RESTRICTED",
                            "BLOCKED_PUBLIC", "DISABLED_RESTRICTED", "DISABLED_PUBLIC", "ALLOW_RESTRICTED", "ALLOW_PUBLIC");
        }
    }

    // ============================================================
    // unfollow()
    // ============================================================

    @Nested
    @DisplayName("unfollow() — サポーター解除")
    class UnfollowTest {

        @Test
        @DisplayName("APPROVED: membershipService.leave() が SELF で呼ばれる")
        void approved_calls_leave_with_self() {
            MembershipEntity m = activeMembership(55L, 10L, ScopeType.TEAM, 20L);
            given(membershipRepository.findActiveByUserAndScope(10L, ScopeType.TEAM, 20L))
                    .willReturn(Optional.of(m));
            given(applicationRepository.findByScopeTypeAndScopeIdAndUserIdAndStatus(
                    "TEAM", 20L, 10L, SupporterApplicationStatus.PENDING))
                    .willReturn(Optional.empty());
            given(membershipService.leave(eq(55L), any(MembershipLeaveRequest.class))).willReturn(null);

            service.unfollow(10L, "TEAM", 20L);

            ArgumentCaptor<MembershipLeaveRequest> captor =
                    ArgumentCaptor.forClass(MembershipLeaveRequest.class);
            verify(membershipService).leave(eq(55L), captor.capture());
            assertThat(captor.getValue().getLeaveReason()).isEqualTo(LeaveReason.SELF);
        }

        @Test
        @DisplayName("PENDING のみ: PENDING 申請レコードが削除される（leave() は呼ばれない）")
        void pendingOnly_deletes_application() {
            given(membershipRepository.findActiveByUserAndScope(10L, ScopeType.TEAM, 20L))
                    .willReturn(Optional.empty());
            SupporterApplicationEntity app = pendingApp(10L, "TEAM", 20L);
            given(applicationRepository.findByScopeTypeAndScopeIdAndUserIdAndStatus(
                    "TEAM", 20L, 10L, SupporterApplicationStatus.PENDING))
                    .willReturn(Optional.of(app));

            service.unfollow(10L, "TEAM", 20L);

            verify(applicationRepository).delete(app);
            verify(membershipService, never()).leave(any(), any());
        }
    }

    // ============================================================
    // getFollowStatus()
    // ============================================================

    @Nested
    @DisplayName("getFollowStatus() — フォロー状態取得")
    class GetFollowStatusTest {

        @Test
        @DisplayName("SUPPORTER メンバーシップあり → APPROVED")
        void approvedStatus() {
            given(membershipRepository.existsActiveByUserAndScopeAndRoleKind(
                    10L, ScopeType.TEAM, 20L, RoleKind.SUPPORTER)).willReturn(true);

            ApiResponse<FollowStatusResponse> resp = service.getFollowStatus(10L, "TEAM", 20L);
            assertThat(resp.getData().status()).isEqualTo("APPROVED");
        }

        @Test
        @DisplayName("PENDING 申請あり → PENDING")
        void pendingStatus() {
            given(membershipRepository.existsActiveByUserAndScopeAndRoleKind(
                    10L, ScopeType.TEAM, 20L, RoleKind.SUPPORTER)).willReturn(false);
            given(applicationRepository.existsByScopeTypeAndScopeIdAndUserIdAndStatus(
                    "TEAM", 20L, 10L, SupporterApplicationStatus.PENDING)).willReturn(true);

            ApiResponse<FollowStatusResponse> resp = service.getFollowStatus(10L, "TEAM", 20L);
            assertThat(resp.getData().status()).isEqualTo("PENDING");
        }

        @Test
        @DisplayName("何もなし → NONE")
        void noneStatus() {
            given(membershipRepository.existsActiveByUserAndScopeAndRoleKind(
                    10L, ScopeType.TEAM, 20L, RoleKind.SUPPORTER)).willReturn(false);
            given(applicationRepository.existsByScopeTypeAndScopeIdAndUserIdAndStatus(
                    "TEAM", 20L, 10L, SupporterApplicationStatus.PENDING)).willReturn(false);

            ApiResponse<FollowStatusResponse> resp = service.getFollowStatus(10L, "TEAM", 20L);
            assertThat(resp.getData().status()).isEqualTo("NONE");
        }
    }

    // ============================================================
    // approve()
    // ============================================================

    @Nested
    @DisplayName("approve() — 個別承認")
    class ApproveTest {

        @Test
        @DisplayName("正常系: ステータス APPROVED + membershipService.join() が呼ばれる")
        void normalApprove() {
            SupporterApplicationEntity app = pendingApp(10L, "TEAM", 20L);
            ReflectionTestUtils.setField(app, "id", 1L);
            stubLockRead(List.of(1L), "TEAM", 20L, app);
            given(membershipService.join(any(MembershipCreateRequest.class))).willReturn(null);

            run(general(10L), () -> service.approve(1L, "TEAM", 20L, ApplicantProjection.of(java.util.Map.of(1L, 10L))));

            assertThat(app.getStatus()).isEqualTo(SupporterApplicationStatus.APPROVED);

            ArgumentCaptor<MembershipCreateRequest> captor =
                    ArgumentCaptor.forClass(MembershipCreateRequest.class);
            verify(membershipService).join(captor.capture());
            assertThat(captor.getValue().getUserId()).isEqualTo(10L);
            assertThat(captor.getValue().getRoleKind()).isEqualTo(RoleKind.SUPPORTER);
            assertThat(captor.getValue().getSource()).isEqualTo("SUPPORTER_APPLICATION");
        }

        @Test
        @DisplayName("AC-0159-42 / CMP-261010-1128 AC-05: 対象スコープに実在する申請の投影を渡しても、非公開チームでは 403 TEAM_073"
                + "（申請は PENDING のまま・入会しない）")
        void 非公開チームは承認しない() {
            SupporterApplicationEntity app = pendingApp(10L, "TEAM", 20L);
            ReflectionTestUtils.setField(app, "id", 1L);
            stubMembersOnlyRejection(20L);

            assertThatThrownBy(() -> run(general(10L),
                    () -> service.approve(1L, "TEAM", 20L, ApplicantProjection.of(java.util.Map.of(1L, 10L)))))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", com.mannschaft.app.team.TeamErrorCode.TEAM_073);
            assertThat(app.getStatus()).isEqualTo(SupporterApplicationStatus.PENDING);
            verify(membershipService, never()).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("CMP-261010-1128 AC-05/19e(i): 投影に無い ID とメンバー限定が重なれば 404 SUPPORTER_003 が先（関所も join も呼ばない）")
        void 投影欠落はメンバー限定より先に404() {
            stubMembersOnlyRejection(20L);

            assertThatThrownBy(() -> run(general(),
                    () -> service.approve(1L, "TEAM", 20L, ApplicantProjection.of(java.util.Map.of()))))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", SupporterErrorCode.SUPPORTER_003);
            verifyNoLock();
            verify(membershipService, never()).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("ロック順: 申請者の users 行 → チーム行（関所）→ 入会（join）。チーム行の共有ロックを持ったまま users 行を待たない")
        void ロック順はusersからteams() {
            SupporterApplicationEntity app = pendingApp(10L, "TEAM", 20L);
            ReflectionTestUtils.setField(app, "id", 1L);
            stubLockRead(List.of(1L), "TEAM", 20L, app);

            run(general(10L), () -> service.approve(1L, "TEAM", 20L, ApplicantProjection.of(java.util.Map.of(1L, 10L))));

            org.mockito.InOrder order = org.mockito.Mockito.inOrder(membersOnlyTeamEntryGuard, membershipService);
            order.verify(membersOnlyTeamEntryGuard).lockUsersThenAssertSupporterEntryAllowed(20L, 10L);
            order.verify(membershipService).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("CMP-261010-1128 AC-05: 他スコープの申請 ID（投影に無い）は 404 SUPPORTER_003 で、関所（users・チーム行のロック）も join も呼ばない")
        void スコープ外の申請者はロックしない() {
            SupporterApplicationEntity other = pendingApp(77L, "TEAM", 999L);
            ReflectionTestUtils.setField(other, "id", 1L);
            org.mockito.Mockito.lenient().when(applicationRepository.findById(1L)).thenReturn(Optional.of(other));

            assertThatThrownBy(() -> run(general(),
                    () -> service.approve(1L, "TEAM", 20L, ApplicantProjection.of(java.util.Map.of()))))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", SupporterErrorCode.SUPPORTER_003);
            verifyNoLock();
            verify(membershipService, never()).join(any(MembershipCreateRequest.class));
            assertThat(other.getStatus()).isEqualTo(SupporterApplicationStatus.PENDING);
        }

        @Test
        @DisplayName("AC-0159-42: 組織の申請承認はチーム行を判定しない")
        void 組織は判定しない() {
            SupporterApplicationEntity app = pendingApp(10L, "ORGANIZATION", 30L);
            ReflectionTestUtils.setField(app, "id", 1L);
            stubLockRead(List.of(1L), "ORGANIZATION", 30L, app);

            run(general(10L), () -> service.approve(1L, "ORGANIZATION", 30L,
                    ApplicantProjection.of(java.util.Map.of(1L, 10L))));

            verify(membersOnlyTeamEntryGuard, never()).lockUsersThenAssertSupporterEntryAllowed(any(), any(Long[].class));
        }
    }

    // ============================================================
    // bulkApprove()
    // ============================================================

    @Nested
    @DisplayName("bulkApprove() — 一括承認")
    class BulkApproveTest {

        @Test
        @DisplayName("正常系: 全件 membershipService.join() が SUPPORTER で呼ばれる")
        void bulkApprove_callsJoinForEach() {
            SupporterApplicationEntity app1 = pendingApp(10L, "TEAM", 20L);
            SupporterApplicationEntity app2 = pendingApp(11L, "TEAM", 20L);
            ReflectionTestUtils.setField(app1, "id", 1L);
            ReflectionTestUtils.setField(app2, "id", 2L);

            stubLockRead(List.of(1L, 2L), "TEAM", 20L, app1, app2);
            given(membershipService.join(any(MembershipCreateRequest.class))).willReturn(null);

            BulkApproveRequest req = new BulkApproveRequest();
            ReflectionTestUtils.setField(req, "applicationIds", List.of(1L, 2L));

            run(general(10L, 11L), () -> service.bulkApprove(req, "TEAM", 20L,
                    ApplicantProjection.of(java.util.Map.of(1L, 10L, 2L, 11L))));

            verify(membersOnlyTeamEntryGuard, org.mockito.Mockito.times(1)).lockUsersThenAssertSupporterEntryAllowed(20L, 10L, 11L);
            ArgumentCaptor<MembershipCreateRequest> captor =
                    ArgumentCaptor.forClass(MembershipCreateRequest.class);
            verify(membershipService, org.mockito.Mockito.times(2)).join(captor.capture());
            captor.getAllValues().forEach(r -> {
                assertThat(r.getRoleKind()).isEqualTo(RoleKind.SUPPORTER);
                assertThat(r.getSource()).isEqualTo("SUPPORTER_APPLICATION");
            });
        }
    }

    @Nested
    @DisplayName("一括承認のロック対象はスコープで絞る")
    class BulkApproveScopeTest {

        @Test
        @DisplayName("CMP-261010-1128 AC-05: 他スコープの申請 ID（投影に無い）が混ざれば 404 SUPPORTER_003 で全体を拒否し、誰の users 行もロックせず join も呼ばない")
        void 一括承認はスコープ内の申請者だけロック() {
            SupporterApplicationEntity mine = pendingApp(10L, "TEAM", 20L);
            ReflectionTestUtils.setField(mine, "id", 1L);
            org.mockito.Mockito.lenient().when(applicationRepository.findById(1L)).thenReturn(Optional.of(mine));

            BulkApproveRequest req = new BulkApproveRequest();
            ReflectionTestUtils.setField(req, "applicationIds", List.of(1L, 2L));

            assertThatThrownBy(() -> run(general(10L),
                    () -> service.bulkApprove(req, "TEAM", 20L, ApplicantProjection.of(java.util.Map.of(1L, 10L)))))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", SupporterErrorCode.SUPPORTER_003);
            verify(membersOnlyTeamEntryGuard, never()).lockUsersThenAssertSupporterEntryAllowed(20L, 10L);
            verifyNoLock();
            verify(membershipService, never()).join(any(MembershipCreateRequest.class));
            assertThat(mine.getStatus()).isEqualTo(SupporterApplicationStatus.PENDING);
        }
    }

    @Nested
    @DisplayName("ロック順（users → teams → 申請・在籍）")
    class LockOrderTest {

        @Test
        @DisplayName("bulkApprove(): 対象ユーザー全員の users 行を関所に渡す（関所が ID 昇順でロックしてからチーム行を取る）、その後に join")
        void 一括承認は全ユーザーをロックしてからチーム行() {
            SupporterApplicationEntity app1 = pendingApp(11L, "TEAM", 20L);
            SupporterApplicationEntity app2 = pendingApp(10L, "TEAM", 20L);
            ReflectionTestUtils.setField(app1, "id", 1L);
            ReflectionTestUtils.setField(app2, "id", 2L);
            stubLockRead(List.of(1L, 2L), "TEAM", 20L, app1, app2);

            BulkApproveRequest req = new BulkApproveRequest();
            ReflectionTestUtils.setField(req, "applicationIds", List.of(1L, 2L));

            run(general(10L, 11L), () -> service.bulkApprove(req, "TEAM", 20L,
                    ApplicantProjection.of(java.util.Map.of(1L, 11L, 2L, 10L))));

            org.mockito.InOrder order = org.mockito.Mockito.inOrder(membersOnlyTeamEntryGuard, membershipService);
            order.verify(membersOnlyTeamEntryGuard).lockUsersThenAssertSupporterEntryAllowed(20L, 11L, 10L);
            order.verify(membershipService, org.mockito.Mockito.times(2)).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("follow()（自動承認）: 申請者の users 行 → チーム行（自己登録の関所。CMP-261010-1127）→ join")
        void 自動承認フォローもusersからteams() {
            given(membershipRepository.existsActiveByUserAndScope(10L, ScopeType.TEAM, 20L)).willReturn(false);
            given(settingsRepository.findByScopeTypeAndScopeId("TEAM", 20L))
                    .willReturn(Optional.of(settingsEntity(true)));

            judged(general(10L), () -> service.follow(10L, "TEAM", 20L));

            org.mockito.InOrder order = org.mockito.Mockito.inOrder(membersOnlyTeamEntryGuard, membershipService);
            order.verify(membersOnlyTeamEntryGuard).lockUsersThenAssertSelfRegistrationAllowed("TEAM", 20L, 10L);
            order.verify(membershipService).join(any(MembershipCreateRequest.class));
        }
    }

    // ============================================================
    // reject()
    // ============================================================

    @Nested
    @DisplayName("reject() — 却下")
    class RejectTest {

        @Test
        @DisplayName("正常系: ステータス REJECTED（membershipService は呼ばれない）")
        void normalReject() {
            SupporterApplicationEntity app = pendingApp(10L, "TEAM", 20L);
            ReflectionTestUtils.setField(app, "id", 1L);
            given(applicationRepository.findApplicantsByIdInAndScope(List.of(1L), "TEAM", 20L))
                    .willReturn(List.of(applicantView(1L, 10L)));
            stubLockRead(List.of(1L), "TEAM", 20L, app);

            service.reject(1L, "TEAM", 20L);

            // CMP-261010-1128: 却下は申請者の users 行だけをロックし、メンバー限定の承認拒否（チーム行の判定）はかけない
            verify(membersOnlyTeamEntryGuard).lockUsersInIdOrder(10L);
            verify(membersOnlyTeamEntryGuard, never()).lockUsersThenAssertSupporterEntryAllowed(any(), any(Long[].class));

            assertThat(app.getStatus()).isEqualTo(SupporterApplicationStatus.REJECTED);
            verify(membershipService, never()).join(any());
            verify(membershipService, never()).leave(any(), any());
        }
    }

    // ============================================================
    // ヘルパー
    // ============================================================

    /** CMP-261010-1128: 承認の関所（0159 の判定メソッド）がメンバー限定で拒否する状態を置く（呼び出しの形に依らない）。 */
    private void stubMembersOnlyRejection(Long teamId) {
        BusinessException rejection = new BusinessException(com.mannschaft.app.team.TeamErrorCode.TEAM_073);
        org.mockito.Mockito.lenient().doThrow(rejection).when(membersOnlyTeamEntryGuard)
                .lockUsersThenAssertSupporterEntryAllowed(eq(teamId), any(Long[].class));
        org.mockito.Mockito.lenient().doThrow(rejection).when(membersOnlyTeamEntryGuard).assertSupporterEntryAllowed(teamId);
        org.mockito.Mockito.lenient().when(membersOnlyTeamEntryGuard.lockAndCheckMembersOnly(teamId)).thenReturn(true);
    }

    /** CMP-261010-1128: users 行・スコープ行のロックを一切取っていない（投影欠落は手順 1 で 404）。 */
    private void verifyNoLock() {
        verify(membersOnlyTeamEntryGuard, never()).lockUsersThenAssertSupporterEntryAllowed(any(), any(Long[].class));
        verify(membersOnlyTeamEntryGuard, never()).lockUsersInIdOrder(any(Long[].class));
        verify(membersOnlyTeamEntryGuard, never()).assertSupporterEntryAllowed(any());
        verify(membersOnlyTeamEntryGuard, never()).lockAndCheckMembersOnly(any());
    }

    /** CMP-261010-1128: 申請行のロック読み（IN の 1 本）が返す行を置く。 */
    private void stubLockRead(List<Long> ids, String scopeType, Long scopeId, SupporterApplicationEntity... apps) {
        given(applicationRepository.lockAllByIdInAndScope(ids, scopeType, scopeId)).willReturn(List.of(apps));
    }

    /** CMP-261010-1128: 申請の {@code (id, userId)} の投影の 1 行。 */
    private static com.mannschaft.app.supporter.repository.SupporterApplicantView applicantView(Long id, Long userId) {
        return new com.mannschaft.app.supporter.repository.SupporterApplicantView() {
            @Override
            public Long getId() {
                return id;
            }

            @Override
            public Long getUserId() {
                return userId;
            }
        };
    }

    private static SupporterSettingsEntity settingsEntity(boolean autoApprove) {
        return SupporterSettingsEntity.builder()
                .scopeType("TEAM")
                .scopeId(20L)
                .autoApprove(autoApprove)
                .build();
    }

    private static MembershipEntity activeMembership(Long id, Long userId, ScopeType st, Long scopeId) {
        MembershipEntity e = MembershipEntity.builder()
                .userId(userId).scopeType(st).scopeId(scopeId)
                .roleKind(RoleKind.SUPPORTER)
                .joinedAt(LocalDateTime.now().minusDays(5))
                .build();
        ReflectionTestUtils.setField(e, "id", id);
        return e;
    }

    private static SupporterApplicationEntity pendingApp(Long userId, String scopeType, Long scopeId) {
        return SupporterApplicationEntity.builder()
                .userId(userId)
                .scopeType(scopeType)
                .scopeId(scopeId)
                .status(SupporterApplicationStatus.PENDING)
                .build();
    }
}
