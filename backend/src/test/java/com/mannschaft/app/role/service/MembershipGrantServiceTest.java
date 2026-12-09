package com.mannschaft.app.role.service;

import com.mannschaft.app.common.MembersOnlyTeamEntryGuard;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.dto.MembershipCreateRequest;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.role.RoleErrorCode;
import com.mannschaft.app.role.dto.InviteClaimLock;
import com.mannschaft.app.role.entity.RoleEntity;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.role.repository.InviteTokenRepository;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.role.service.MembershipGrantService.GrantOutcome;
import com.mannschaft.app.team.TeamErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link MembershipGrantService} の単体テスト。
 *
 * <p>招待承諾（{@code InviteAcceptanceFacade}）と参加申請承認（柱③-A・CMP-260901-1538）の
 * 双方が経由する共通のロール付与・入会経路であることを検証する。CMP-260826-1457 で、
 * 全経路の user 行ロック先行、招待のみ ACTIVE 確認・user_roles ∪ memberships の現在読み、
 * 戻り値 {@link GrantOutcome} を追加した。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MembershipGrantService 単体テスト")
class MembershipGrantServiceTest {

    @Mock
    private UserRoleRepository userRoleRepository;

    @Mock
    private RoleRepository roleRepository;

    @Mock
    private MembershipService membershipService;

    @Mock
    private UserRowLockService userRowLockService;

    @Mock
    private InviteTokenRepository inviteTokenRepository;

    @org.mockito.Mock
    private com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    /** CMP-261124-0159: 入口の関所の判定（既定は公開チーム扱い＝false・何もしない）。 */
    @Mock private MembersOnlyTeamEntryGuard membersOnlyTeamEntryGuard;
    @Mock private ExtendedScopeGate extendedScopeGate;

    @InjectMocks
    private MembershipGrantService service;

    private static final Long TEAM_ID = 10L;
    private static final Long ORG_ID = 20L;
    private static final Long USER_ID = 1L;
    private static final Long GRANTED_BY = 2L;
    private static final Long ROLE_ID = 3L;

    private void userIs(UserRowLockService.UserState state) {
        given(userRowLockService.lock(USER_ID)).willReturn(state);
    }

    /** 招待ロール（ROLE_ID）の名前を決める。 */
    private void inviteRoleIs(String name) {
        given(roleRepository.findById(ROLE_ID))
                .willReturn(Optional.of(RoleEntity.builder().id(ROLE_ID).name(name).build()));
    }

    private MembershipCreateRequest joinedRequest() {
        ArgumentCaptor<MembershipCreateRequest> captor = ArgumentCaptor.forClass(MembershipCreateRequest.class);
        verify(membershipService).join(captor.capture());
        return captor.getValue();
    }

    @Nested
    @DisplayName("grantRole（招待）")
    class GrantRole {

        @Test
        @DisplayName("CMP-261124-0157: SUPPORTER 招待は memberships に SUPPORTER として入会させ、user_roles を作らない")
        void SUPPORTER招待は所属のみ() {
            userIs(UserRowLockService.UserState.ACTIVE);
            inviteRoleIs("SUPPORTER");

            GrantOutcome outcome = service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN");

            assertThat(outcome).isEqualTo(GrantOutcome.GRANTED);
            verify(userRoleRepository, never()).save(any(UserRoleEntity.class));
            MembershipCreateRequest req = joinedRequest();
            assertThat(req.getRoleKind()).isEqualTo(RoleKind.SUPPORTER);
            assertThat(req.getScopeType()).isEqualTo(ScopeType.TEAM);
            assertThat(req.getScopeId()).isEqualTo(TEAM_ID);
            assertThat(req.getInvitedBy()).isEqualTo(GRANTED_BY);
            assertThat(req.getSource()).isEqualTo("INVITE_TOKEN");
        }

        @Test
        @DisplayName("閉鎖中: SUPPORTER 招待の付与は 403 FEATURE_GATE_001 で何も書かない（陣 A3-4 追補）")
        void 閉鎖中のSUPPORTER招待は付与しない() {
            userIs(UserRowLockService.UserState.ACTIVE);
            inviteRoleIs("SUPPORTER");
            given(extendedScopeGate.isClosed()).willReturn(true);

            assertThatThrownBy(() -> service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN"))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode().getCode()).isEqualTo("FEATURE_GATE_001"));
            verify(userRoleRepository, never()).save(any(UserRoleEntity.class));
            verify(membershipService, never()).join(any());
        }

        @Test
        @DisplayName("CMP-261124-0157: MEMBER 招待は memberships に MEMBER として入会させる（暫定で user_roles の MEMBER 行も従来どおり作る。除名・ロール変更が行を前提にするため）")
        void MEMBER招待は従来どおり() {
            userIs(UserRowLockService.UserState.ACTIVE);
            inviteRoleIs("MEMBER");
            given(userRoleRepository.save(any(UserRoleEntity.class))).willAnswer(inv -> inv.getArgument(0));

            GrantOutcome outcome = service.grantRole("ORGANIZATION", ORG_ID, USER_ID, ROLE_ID, GRANTED_BY,
                    "INVITE_TOKEN");

            assertThat(outcome).isEqualTo(GrantOutcome.GRANTED);
            ArgumentCaptor<UserRoleEntity> roleCaptor = ArgumentCaptor.forClass(UserRoleEntity.class);
            verify(userRoleRepository).save(roleCaptor.capture());
            assertThat(roleCaptor.getValue().getRoleId()).isEqualTo(ROLE_ID);
            assertThat(roleCaptor.getValue().getOrganizationId()).isEqualTo(ORG_ID);
            MembershipCreateRequest req = joinedRequest();
            assertThat(req.getRoleKind()).isEqualTo(RoleKind.MEMBER);
            assertThat(req.getScopeType()).isEqualTo(ScopeType.ORGANIZATION);
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(strings = {"GUEST", "SYSTEM_ADMIN"})
        @DisplayName("CMP-261124-0157: 招待で付与できないロール（GUEST / SYSTEM_ADMIN）は 422 ROLE_009 で何も書かない")
        void 付与できないロールは拒否(String roleName) {
            userIs(UserRowLockService.UserState.ACTIVE);
            inviteRoleIs(roleName);

            assertThatThrownBy(() -> service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN"))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo(RoleErrorCode.ROLE_009);
                        assertThat(e.getHttpStatusOverride()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    });
            verify(userRoleRepository, never()).save(any(UserRoleEntity.class));
            verify(membershipService, never()).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("権限ロール（DEPUTY_ADMIN）は TEAM スコープで user_roles 割当と membership（MEMBER）入会の両方を行い GRANTED を返す")
        void チーム() {
            userIs(UserRowLockService.UserState.ACTIVE);
            inviteRoleIs("DEPUTY_ADMIN");
            given(userRoleRepository.save(any(UserRoleEntity.class))).willAnswer(inv -> inv.getArgument(0));

            GrantOutcome outcome = service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN");

            assertThat(outcome).isEqualTo(GrantOutcome.GRANTED);
            ArgumentCaptor<UserRoleEntity> roleCaptor = ArgumentCaptor.forClass(UserRoleEntity.class);
            verify(userRoleRepository).save(roleCaptor.capture());
            assertThat(roleCaptor.getValue().getTeamId()).isEqualTo(TEAM_ID);
            assertThat(roleCaptor.getValue().getRoleId()).isEqualTo(ROLE_ID);
            assertThat(roleCaptor.getValue().getUserId()).isEqualTo(USER_ID);

            ArgumentCaptor<MembershipCreateRequest> membershipCaptor =
                    ArgumentCaptor.forClass(MembershipCreateRequest.class);
            verify(membershipService).join(membershipCaptor.capture());
            MembershipCreateRequest req = membershipCaptor.getValue();
            assertThat(req.getUserId()).isEqualTo(USER_ID);
            assertThat(req.getScopeType()).isEqualTo(ScopeType.TEAM);
            assertThat(req.getScopeId()).isEqualTo(TEAM_ID);
            assertThat(req.getRoleKind()).isEqualTo(RoleKind.MEMBER);
            assertThat(req.getInvitedBy()).isEqualTo(GRANTED_BY);
            assertThat(req.getSource()).isEqualTo("INVITE_TOKEN");
        }

        @Test
        @DisplayName("権限ロール（ADMIN）は ORGANIZATION スコープでも同様に動作する")
        void 組織() {
            userIs(UserRowLockService.UserState.ACTIVE);
            inviteRoleIs("ADMIN");
            given(userRoleRepository.save(any(UserRoleEntity.class))).willAnswer(inv -> inv.getArgument(0));

            service.grantRole("ORGANIZATION", ORG_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN");

            ArgumentCaptor<UserRoleEntity> roleCaptor = ArgumentCaptor.forClass(UserRoleEntity.class);
            verify(userRoleRepository).save(roleCaptor.capture());
            assertThat(roleCaptor.getValue().getOrganizationId()).isEqualTo(ORG_ID);
            assertThat(roleCaptor.getValue().getTeamId()).isNull();
        }

        @Test
        @DisplayName("ロック順: user 行 → user_roles → memberships の順に現在読みし、その後に付与する")
        void ロック順() {
            userIs(UserRowLockService.UserState.ACTIVE);
            inviteRoleIs("DEPUTY_ADMIN");
            given(userRoleRepository.save(any(UserRoleEntity.class))).willAnswer(inv -> inv.getArgument(0));

            service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN");

            InOrder order = inOrder(userRowLockService, userRoleRepository, membershipService);
            order.verify(userRowLockService).lock(USER_ID);
            order.verify(userRoleRepository).findByUserIdAndTeamIdForUpdate(USER_ID, TEAM_ID);
            order.verify(membershipService).isActiveMemberForUpdate(USER_ID, ScopeType.TEAM, TEAM_ID);
            order.verify(userRoleRepository).save(any(UserRoleEntity.class));
            order.verify(membershipService).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("AC-0159-41/91: 非公開チームへの SUPPORTER 招待は、在籍のロック付き読み取りの前にチーム行を判定し、403 TEAM_073 で何も書かない")
        void 非公開チームのSUPPORTER招待は付与しない() {
            userIs(UserRowLockService.UserState.ACTIVE);
            inviteRoleIs("SUPPORTER");
            given(membersOnlyTeamEntryGuard.lockAndCheckMembersOnly(TEAM_ID)).willReturn(true);

            assertThatThrownBy(() -> service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN"))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(TeamErrorCode.TEAM_073));

            InOrder order = inOrder(userRowLockService, membersOnlyTeamEntryGuard, userRoleRepository);
            order.verify(userRowLockService).lock(USER_ID);
            order.verify(membersOnlyTeamEntryGuard).lockAndCheckMembersOnly(TEAM_ID);
            order.verify(userRoleRepository).findByUserIdAndTeamIdForUpdate(USER_ID, TEAM_ID);
            verify(userRoleRepository, never()).save(any(UserRoleEntity.class));
            verify(membershipService, never()).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("AC-0159-41: 非公開チームでも既に在籍なら従来どおり ALREADY_JOINED（TEAM_073 にしない）")
        void 非公開チームでも在籍済みは従来どおり() {
            userIs(UserRowLockService.UserState.ACTIVE);
            inviteRoleIs("SUPPORTER");
            given(membersOnlyTeamEntryGuard.lockAndCheckMembersOnly(TEAM_ID)).willReturn(true);
            given(membershipService.isActiveMemberForUpdate(USER_ID, ScopeType.TEAM, TEAM_ID)).willReturn(true);

            assertThat(service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN"))
                    .isEqualTo(GrantOutcome.ALREADY_JOINED);
            verify(membershipService, never()).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("AC-0159-41: 非公開チームでも MEMBER 招待は判定しない（チーム行を読まない）")
        void 非公開チームのMEMBER招待は判定しない() {
            userIs(UserRowLockService.UserState.ACTIVE);
            inviteRoleIs("MEMBER");
            given(userRoleRepository.save(any(UserRoleEntity.class))).willAnswer(inv -> inv.getArgument(0));

            assertThat(service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN"))
                    .isEqualTo(GrantOutcome.GRANTED);
            verifyNoInteractions(membersOnlyTeamEntryGuard);
        }

        @Test
        @DisplayName("user が ACTIVE でなければ ROLE_002（何も書かない）")
        void 非ACTIVEはROLE_002() {
            userIs(UserRowLockService.UserState.INELIGIBLE_EXISTING);

            assertThatThrownBy(() -> service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN"))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(RoleErrorCode.ROLE_002));
            verify(userRoleRepository, never()).save(any(UserRoleEntity.class));
            verify(membershipService, never()).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("memberships に在籍していれば ALREADY_JOINED（二重付与防止・P1-2）")
        void membershipsに在籍ならALREADY_JOINED() {
            userIs(UserRowLockService.UserState.ACTIVE);
            given(membershipService.isActiveMemberForUpdate(USER_ID, ScopeType.TEAM, TEAM_ID)).willReturn(true);

            GrantOutcome outcome = service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN");

            assertThat(outcome).isEqualTo(GrantOutcome.ALREADY_JOINED);
            verify(userRoleRepository, never()).save(any(UserRoleEntity.class));
            verify(membershipService, never()).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("user_roles だけが残っていても ALREADY_JOINED（和集合の現在読み）")
        void userRolesだけ残っていてもALREADY_JOINED() {
            userIs(UserRowLockService.UserState.ACTIVE);
            given(userRoleRepository.findByUserIdAndOrganizationIdForUpdate(USER_ID, ORG_ID))
                    .willReturn(Optional.of(UserRoleEntity.builder().userId(USER_ID).roleId(ROLE_ID).build()));

            GrantOutcome outcome = service.grantRole("ORGANIZATION", ORG_ID, USER_ID, ROLE_ID, GRANTED_BY,
                    "INVITE_TOKEN");

            assertThat(outcome).isEqualTo(GrantOutcome.ALREADY_JOINED);
            verify(userRoleRepository, never()).save(any(UserRoleEntity.class));
        }

        @Test
        @DisplayName("付与中の一意制約違反は 409 TEAM_003 の業務エラーへ変換する（呼び出し側が確保を戻せる）")
        void 一意制約違反は業務エラー() {
            userIs(UserRowLockService.UserState.ACTIVE);
            inviteRoleIs("DEPUTY_ADMIN");
            given(userRoleRepository.save(any(UserRoleEntity.class)))
                    .willThrow(new DataIntegrityViolationException("duplicate"));

            assertThatThrownBy(() -> service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN"))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo(TeamErrorCode.TEAM_003);
                        assertThat(e.getHttpStatusOverride()).isEqualTo(HttpStatus.CONFLICT);
                    });
        }

        @Test
        @DisplayName("所属ロールのみの付与でも、memberships の一意制約違反は 409 TEAM_003 の業務エラーへ変換する")
        void 所属のみの一意制約違反も業務エラー() {
            userIs(UserRowLockService.UserState.ACTIVE);
            inviteRoleIs("SUPPORTER");
            Mockito.doThrow(new DataIntegrityViolationException("duplicate")).when(userRoleRepository).flush();

            assertThatThrownBy(() -> service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN"))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(TeamErrorCode.TEAM_003));
        }
    }

    @Nested
    @DisplayName("grantRole（付与の元の claim あり。CMP-261107-1833・Codex 検分 P1/P2）")
    class GrantRoleWithClaim {

        private final UUID claimId = UUID.fromString("00000000-0000-7000-8000-0000000000c1");

        private GrantOutcome grantWithClaim() {
            return InviteClaimGrantScope.call(claimId,
                    () -> service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN"));
        }

        private void claimIs(String status, boolean grantCommitted) {
            given(inviteTokenRepository.lockClaim(claimId))
                    .willReturn(Optional.of(new InviteClaimLock(claimId, status, grantCommitted)));
        }

        @Test
        @DisplayName("付与したら同じTXで claim に付与印を立てる。ロック順は user 行 → claim → user_roles → memberships")
        void 付与と同時に付与印() {
            userIs(UserRowLockService.UserState.ACTIVE);
            claimIs("CLAIMED", false);
            inviteRoleIs("DEPUTY_ADMIN");
            given(userRoleRepository.save(any(UserRoleEntity.class))).willAnswer(inv -> inv.getArgument(0));
            given(inviteTokenRepository.markClaimGrantCommitted(claimId)).willReturn(1);

            assertThat(grantWithClaim()).isEqualTo(GrantOutcome.GRANTED);

            InOrder order = inOrder(userRowLockService, inviteTokenRepository, userRoleRepository, membershipService);
            order.verify(userRowLockService).lock(USER_ID);
            order.verify(inviteTokenRepository).lockClaim(claimId);
            order.verify(userRoleRepository).findByUserIdAndTeamIdForUpdate(USER_ID, TEAM_ID);
            order.verify(userRoleRepository).save(any(UserRoleEntity.class));
            order.verify(membershipService).join(any(MembershipCreateRequest.class));
            order.verify(inviteTokenRepository).markClaimGrantCommitted(claimId);
        }

        @Test
        @DisplayName("P1: claim の付与印が既にある（別 attempt がこの claim で付与済み）→ 何も書かず ALREADY_JOINED")
        void 付与印ありはALREADY_JOINED() {
            userIs(UserRowLockService.UserState.ACTIVE);
            claimIs("CLAIMED", true);

            assertThat(grantWithClaim()).isEqualTo(GrantOutcome.ALREADY_JOINED);

            verify(userRoleRepository, never()).save(any(UserRoleEntity.class));
            verify(membershipService, never()).join(any(MembershipCreateRequest.class));
            verify(inviteTokenRepository, never()).markClaimGrantCommitted(any());
        }

        @Test
        @DisplayName("P2: 別経路で在籍済み → ALREADY_JOINED で付与印を立てない（呼び出し元が claim を戻せる）")
        void 別経路の在籍は付与印なし() {
            userIs(UserRowLockService.UserState.ACTIVE);
            claimIs("CLAIMED", false);
            given(membershipService.isActiveMemberForUpdate(USER_ID, ScopeType.TEAM, TEAM_ID)).willReturn(true);

            assertThat(grantWithClaim()).isEqualTo(GrantOutcome.ALREADY_JOINED);

            verify(inviteTokenRepository, never()).markClaimGrantCommitted(any());
            verify(userRoleRepository, never()).save(any(UserRoleEntity.class));
        }

        @Test
        @DisplayName("付与の前に別 attempt が claim を戻していた（RELEASED）→ ROLE_002 で付与しない")
        void 戻されたclaimでは付与しない() {
            userIs(UserRowLockService.UserState.ACTIVE);
            claimIs("RELEASED", false);

            assertThatThrownBy(this::grantWithClaim)
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(RoleErrorCode.ROLE_002));
            verify(userRoleRepository, never()).save(any(UserRoleEntity.class));
            verify(membershipService, never()).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("claim の範囲外（直接呼び出し）では claim を読まない。範囲は呼び出し後に必ず外れる")
        void 範囲外はclaimを読まない() {
            userIs(UserRowLockService.UserState.ACTIVE);
            inviteRoleIs("MEMBER");

            service.grantRole("TEAM", TEAM_ID, USER_ID, ROLE_ID, GRANTED_BY, "INVITE_TOKEN");

            verifyNoInteractions(inviteTokenRepository);
            assertThat(InviteClaimGrantScope.current()).isEmpty();
        }
    }

    @Nested
    @DisplayName("grantMemberRole（参加申請承認）")
    class GrantMemberRole {

        @Test
        @DisplayName("user 行ロックを最初に取り、MEMBER ロールを解決して付与する")
        void MEMBERロール解決() {
            userIs(UserRowLockService.UserState.ACTIVE);
            given(roleRepository.findByName("MEMBER"))
                    .willReturn(Optional.of(RoleEntity.builder().id(ROLE_ID).name("MEMBER").build()));
            given(userRoleRepository.save(any(UserRoleEntity.class))).willAnswer(inv -> inv.getArgument(0));

            service.grantMemberRole("TEAM", TEAM_ID, USER_ID, GRANTED_BY, "JOIN_REQUEST");

            InOrder order = inOrder(userRowLockService, roleRepository);
            order.verify(userRowLockService).lock(USER_ID);
            order.verify(roleRepository).findByName("MEMBER");
            ArgumentCaptor<UserRoleEntity> roleCaptor = ArgumentCaptor.forClass(UserRoleEntity.class);
            verify(userRoleRepository).save(roleCaptor.capture());
            assertThat(roleCaptor.getValue().getRoleId()).isEqualTo(ROLE_ID);
            verify(membershipService).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("非 ACTIVE ユーザーでも現行どおり付与する（requireActive=false）")
        void 非ACTIVEでも付与する() {
            userIs(UserRowLockService.UserState.INELIGIBLE_EXISTING);
            given(roleRepository.findByName("MEMBER"))
                    .willReturn(Optional.of(RoleEntity.builder().id(ROLE_ID).name("MEMBER").build()));
            given(userRoleRepository.save(any(UserRoleEntity.class))).willAnswer(inv -> inv.getArgument(0));

            service.grantMemberRole("TEAM", TEAM_ID, USER_ID, GRANTED_BY, "JOIN_REQUEST");

            verify(membershipService).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("在籍判定は現行維持（memberships のみ・スナップショット読み。user_roles は現在読みしない）")
        void 在籍判定は現行維持() {
            userIs(UserRowLockService.UserState.ACTIVE);
            given(membershipService.isActiveMember(USER_ID, ScopeType.TEAM, TEAM_ID)).willReturn(true);

            service.grantMemberRole("TEAM", TEAM_ID, USER_ID, GRANTED_BY, "JOIN_REQUEST");

            verify(userRoleRepository, never()).findByUserIdAndTeamIdForUpdate(any(), any());
            verify(membershipService, never()).isActiveMemberForUpdate(any(), any(), any());
            verify(userRoleRepository, never()).save(any(UserRoleEntity.class));
            verify(membershipService, never()).join(any(MembershipCreateRequest.class));
        }

        @Test
        @DisplayName("MEMBER ロールがマスタに存在しなければ例外で入会もしない")
        void ロール不在() {
            userIs(UserRowLockService.UserState.ACTIVE);
            given(roleRepository.findByName("MEMBER")).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.grantMemberRole("TEAM", TEAM_ID, USER_ID, GRANTED_BY, "JOIN_REQUEST"))
                    .isInstanceOf(BusinessException.class);
            verify(userRoleRepository, never()).save(any(UserRoleEntity.class));
            verify(membershipService, never()).join(any(MembershipCreateRequest.class));
        }
    }
}
