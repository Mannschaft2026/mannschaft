package com.mannschaft.app.membership.service;

import static com.mannschaft.app.role.service.PlatformAccountJudgedFixture.judged;
import static com.mannschaft.app.role.service.PlatformAccountJudgedFixture.general;
import com.mannschaft.app.common.MembersOnlyTeamEntryGuard;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.role.service.AdminRoleMutationLockService;
import com.mannschaft.app.membership.domain.LeaveReason;
import com.mannschaft.app.membership.domain.MembershipBasisErrorCode;
import com.mannschaft.app.membership.domain.MembershipJoinCause;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.dto.AssignPositionRequest;
import com.mannschaft.app.membership.dto.EndPositionRequest;
import com.mannschaft.app.membership.dto.MemberPositionDto;
import com.mannschaft.app.membership.dto.MembershipCreateRequest;
import com.mannschaft.app.membership.dto.MembershipDto;
import com.mannschaft.app.membership.dto.MembershipLeaveRequest;
import com.mannschaft.app.membership.entity.MemberPositionEntity;
import com.mannschaft.app.membership.entity.MembershipEntity;
import com.mannschaft.app.membership.entity.PositionEntity;
import com.mannschaft.app.membership.event.MemberJoinedReliableEvent;
import com.mannschaft.app.membership.event.MemberLeftReliableEvent;
import com.mannschaft.app.membership.repository.MemberPositionRepository;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.membership.repository.PositionRepository;
import com.mannschaft.app.role.entity.RoleEntity;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.role.service.RolePermissionCleanupService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.inOrder;

/**
 * {@link MembershipService} 単体テスト。
 *
 * <p>設計書 §14.1 のスコープに対応:</p>
 * <ul>
 *   <li>入会・退会・再加入の状態遷移</li>
 *   <li>last admin 保護の発火</li>
 *   <li>役職割当・終了・スコープ越境拒否</li>
 *   <li>バリデーションエラー</li>
 * </ul>
 *
 * <p>Phase 4 完了: 二重書き込み（dualWrite）関連テストを削除済み。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MembershipService 単体テスト")
class MembershipServiceTest {

    @Mock private RolePermissionCleanupService rolePermissionCleanupService;

    @Mock
    private MembershipRepository membershipRepository;

    @Mock
    private MembershipScopeQueryService membershipScopeQueryService;

    @Mock
    private MemberPositionRepository memberPositionRepository;

    @Mock
    private PositionRepository positionRepository;

    @Mock
    private UserRoleRepository userRoleRepository;

    @Mock
    private RoleRepository roleRepository;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private UserRowLockService userRowLockService;

    @Mock
    private AdminRoleMutationLockService adminRoleMutationLockService;

    @Mock
    private EntityManager entityManager;

    @org.mockito.Mock
    private com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    /** CMP-261124-0159: 入口の関所の判定（既定は公開チーム扱い＝false・何もしない）。 */
    @Mock private MembersOnlyTeamEntryGuard membersOnlyTeamEntryGuard;

    @InjectMocks
    private MembershipService service;

    @Nested
    @DisplayName("所属スコープ列挙の互換窓口")
    class ScopeEnumerationCompatibilityTest {

        @Test
        @DisplayName("従来のteam getterはmembership直結の正本メソッドへ委譲する")
        void teamGetterDelegatesToCurrentMembershipQuery() {
            given(membershipScopeQueryService.findCurrentMembershipTeamIds(99L))
                    .willReturn(List.of(10L, 20L));

            assertThat(service.getActiveTeamIdsByUser(99L)).containsExactly(10L, 20L);
            verify(membershipScopeQueryService).findCurrentMembershipTeamIds(99L);
        }

        @Test
        @DisplayName("IncludingRoleAssignmentsは従来どおりACTIVE UNIONとmembership直結を合成する")
        void includingRoleAssignmentsPreservesMixedPopulation() {
            given(membershipScopeQueryService.findActiveTeamIds(99L))
                    .willReturn(List.of(10L, 20L));
            given(membershipScopeQueryService.findCurrentMembershipTeamIds(99L))
                    .willReturn(List.of(20L, 30L));

            assertThat(service.getActiveTeamIdsIncludingRoleAssignments(99L))
                    .containsExactly(10L, 20L, 30L);
        }
    }

    @Nested
    @DisplayName("join() — 入会")
    class JoinTest {

        @Test
        @DisplayName("正常系: 新規入会で memberships に INSERT され、ASSIGNED イベント発火")
        void newJoin() {
            MembershipCreateRequest req = req(99L, ScopeType.TEAM, 100L, RoleKind.MEMBER, null);
            given(membershipRepository.findActiveByUserAndScope(99L, ScopeType.TEAM, 100L))
                    .willReturn(Optional.empty());
            given(membershipRepository.findHistoryByUserAndScope(99L, ScopeType.TEAM, 100L))
                    .willReturn(List.of());
            given(membershipRepository.save(any(MembershipEntity.class)))
                    .willAnswer(inv -> {
                        MembershipEntity e = inv.getArgument(0);
                        ReflectionTestUtils.setField(e, "id", 555L);
                        return e;
                    });

            MembershipDto dto = judged(general(req.getUserId()), () -> service.join(req));

            assertThat(dto.id()).isEqualTo(555L);
            assertThat(dto.userId()).isEqualTo(99L);
            assertThat(dto.scopeType()).isEqualTo(ScopeType.TEAM);
            assertThat(dto.scopeId()).isEqualTo(100L);
            assertThat(dto.roleKind()).isEqualTo(RoleKind.MEMBER);
            assertThat(dto.isRejoin()).isFalse();

            ArgumentCaptor<MembershipChangedEvent> ev = ArgumentCaptor.forClass(MembershipChangedEvent.class);
            verify(eventPublisher).publishEvent(ev.capture());
            assertThat(ev.getValue().changeType()).isEqualTo(MembershipChangedEvent.ChangeType.ASSIGNED);
        }

        @Test
        @DisplayName("冪等性: 既存 active 同 role_kind ならそのまま返却")
        void idempotent() {
            MembershipCreateRequest req = req(99L, ScopeType.TEAM, 100L, RoleKind.MEMBER, null);
            MembershipEntity existing = MembershipEntity.builder()
                    .userId(99L).scopeType(ScopeType.TEAM).scopeId(100L)
                    .roleKind(RoleKind.MEMBER).joinedAt(LocalDateTime.now()).build();
            ReflectionTestUtils.setField(existing, "id", 777L);
            given(membershipRepository.findActiveByUserAndScope(99L, ScopeType.TEAM, 100L))
                    .willReturn(Optional.of(existing));

            MembershipDto dto = judged(general(req.getUserId()), () -> service.join(req));

            assertThat(dto.id()).isEqualTo(777L);
            verify(membershipRepository, never()).save(any());
            verify(eventPublisher, never()).publishEvent(any());
        }

        @Test
        @DisplayName("AC-0159-48: 関所 — 非公開チームへの SUPPORTER 入会は 403 TEAM_073 で行を作らない（判定は在籍の読み取りより前）")
        void 非公開チームのSUPPORTER入会は拒否() {
            MembershipCreateRequest req = req(99L, ScopeType.TEAM, 100L, RoleKind.SUPPORTER, null);
            given(membersOnlyTeamEntryGuard.lockAndCheckMembersOnly(100L)).willReturn(true);
            given(membershipRepository.findActiveByUserAndScope(99L, ScopeType.TEAM, 100L))
                    .willReturn(Optional.empty());

            assertThatThrownBy(() -> judged(general(req.getUserId()), () -> service.join(req)))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", com.mannschaft.app.team.TeamErrorCode.TEAM_073);

            org.mockito.InOrder order = org.mockito.Mockito.inOrder(membersOnlyTeamEntryGuard, membershipRepository);
            order.verify(membersOnlyTeamEntryGuard).lockAndCheckMembersOnly(100L);
            order.verify(membershipRepository).findActiveByUserAndScope(99L, ScopeType.TEAM, 100L);
            verify(membershipRepository, never()).save(any());
            verify(eventPublisher, never()).publishEvent(any());
        }

        @Test
        @DisplayName("AC-0159-48: 関所 — MEMBER の入会・組織の SUPPORTER 入会はチーム行を判定しない")
        void MEMBERと組織は判定しない() {
            given(membershipRepository.findActiveByUserAndScope(any(), any(), any())).willReturn(Optional.empty());
            given(membershipRepository.findHistoryByUserAndScope(any(), any(), any())).willReturn(List.of());
            given(membershipRepository.save(any(MembershipEntity.class))).willAnswer(inv -> {
                MembershipEntity e = inv.getArgument(0);
                ReflectionTestUtils.setField(e, "id", 555L);
                return e;
            });

            judged(general(99L), () -> service.join(req(99L, ScopeType.TEAM, 100L, RoleKind.MEMBER, null)));
            judged(general(99L), () -> service.join(req(99L, ScopeType.ORGANIZATION, 200L, RoleKind.SUPPORTER, null)));

            verifyNoInteractions(membersOnlyTeamEntryGuard);
        }

        @Test
        @DisplayName("既存 active の role_kind が異なれば 409 ACTIVE_EXISTS")
        void conflictDifferentRoleKind() {
            MembershipCreateRequest req = req(99L, ScopeType.TEAM, 100L, RoleKind.SUPPORTER, null);
            MembershipEntity existing = MembershipEntity.builder()
                    .userId(99L).scopeType(ScopeType.TEAM).scopeId(100L)
                    .roleKind(RoleKind.MEMBER).joinedAt(LocalDateTime.now()).build();
            given(membershipRepository.findActiveByUserAndScope(99L, ScopeType.TEAM, 100L))
                    .willReturn(Optional.of(existing));

            assertThatThrownBy(() -> judged(general(req.getUserId()), () -> service.join(req)))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", MembershipBasisErrorCode.MEMBERSHIP_ACTIVE_EXISTS);
        }

        @Test
        @DisplayName("再加入: 履歴行があれば isRejoin=true")
        void rejoin() {
            MembershipCreateRequest req = req(99L, ScopeType.TEAM, 100L, RoleKind.MEMBER, null);
            MembershipEntity past = MembershipEntity.builder()
                    .userId(99L).scopeType(ScopeType.TEAM).scopeId(100L)
                    .roleKind(RoleKind.MEMBER)
                    .joinedAt(LocalDateTime.now().minusYears(1))
                    .leftAt(LocalDateTime.now().minusMonths(11))
                    .leaveReason(LeaveReason.SELF)
                    .build();
            given(membershipRepository.findActiveByUserAndScope(99L, ScopeType.TEAM, 100L))
                    .willReturn(Optional.empty());
            given(membershipRepository.findHistoryByUserAndScope(99L, ScopeType.TEAM, 100L))
                    .willReturn(List.of(past));
            given(membershipRepository.save(any(MembershipEntity.class)))
                    .willAnswer(inv -> {
                        MembershipEntity e = inv.getArgument(0);
                        ReflectionTestUtils.setField(e, "id", 888L);
                        return e;
                    });

            MembershipDto dto = judged(general(req.getUserId()), () -> service.join(req));
            assertThat(dto.isRejoin()).isTrue();
        }

        @Test
        @DisplayName("リクエストNULLは副作用前に拒否する")
        void nullRequestRejectedBeforeWork() {
            assertThatThrownBy(() -> service.join(null))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("req");
            verifyNoInteractions(userRowLockService, membershipRepository, eventPublisher);
        }

        @Test
        @DisplayName("userId NULLは副作用前に拒否する")
        void nullUserIdRejectedBeforeWork() {
            MembershipCreateRequest req = req(null, ScopeType.TEAM, 100L, RoleKind.MEMBER, null);
            assertThatThrownBy(() -> judged(general(req.getUserId()), () -> service.join(req)))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("userId");
            verifyNoInteractions(userRowLockService, membershipRepository, eventPublisher);
        }

        @Test
        @DisplayName("scopeType NULLは副作用前に拒否する")
        void nullScopeTypeRejectedBeforeWork() {
            MembershipCreateRequest req = req(99L, null, 100L, RoleKind.MEMBER, null);
            assertThatThrownBy(() -> judged(general(req.getUserId()), () -> service.join(req)))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("scopeType");
            verifyNoInteractions(userRowLockService, membershipRepository, eventPublisher);
        }

        @Test
        @DisplayName("scopeId NULLは副作用前に拒否する")
        void nullScopeIdRejectedBeforeWork() {
            MembershipCreateRequest req = req(99L, ScopeType.TEAM, null, RoleKind.MEMBER, null);
            assertThatThrownBy(() -> judged(general(req.getUserId()), () -> service.join(req)))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("scopeId");
            verifyNoInteractions(userRowLockService, membershipRepository, eventPublisher);
        }
    }

    @Nested
    @DisplayName("leave() — 退会")
    class LeaveTest {
        @Test
        @DisplayName("リクエストNULLは副作用前に拒否する")
        void nullRequestRejectedBeforeWork() {
            assertThatThrownBy(() -> service.leave(11L, null))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("req");
            verifyNoInteractions(membershipRepository, userRowLockService, entityManager,
                    adminRoleMutationLockService, memberPositionRepository,
                    rolePermissionCleanupService, eventPublisher);
        }

        @Test
        @DisplayName("leaveReason NULLは副作用前に拒否する")
        void nullLeaveReasonRejectedBeforeWork() {
            MembershipLeaveRequest req = new MembershipLeaveRequest();
            assertThatThrownBy(() -> service.leave(11L, req))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("leaveReason");
            verifyNoInteractions(membershipRepository, userRowLockService, entityManager,
                    adminRoleMutationLockService, memberPositionRepository,
                    rolePermissionCleanupService, eventPublisher);
        }

        @Test
        @DisplayName("正常系: left_at と leave_reason がセットされる")
        void normalLeave() {
            MembershipEntity entity = activeMembership(11L, 99L, ScopeType.TEAM, 100L, RoleKind.MEMBER);
            given(membershipRepository.findUserIdById(11L)).willReturn(Optional.of(99L));
            given(membershipRepository.findByIdForUpdate(11L)).willReturn(Optional.of(entity));
            given(memberPositionRepository.findCurrentByMembership(11L)).willReturn(List.of());
            given(adminRoleMutationLockService.lockScopeAdminRows(100L, "TEAM", 99L))
                    .willReturn(List.of(101L));

            MembershipLeaveRequest req = new MembershipLeaveRequest();
            req.setLeaveReason(LeaveReason.SELF);

            MembershipDto dto = service.leave(11L, req);

            assertThat(entity.getLeftAt()).isNotNull();
            assertThat(entity.getLeaveReason()).isEqualTo(LeaveReason.SELF);
            assertThat(dto.leaveReason()).isEqualTo(LeaveReason.SELF);
            verify(adminRoleMutationLockService).lockScopeAdminRows(100L, "TEAM", 99L);
        }

        @Test
        @DisplayName("既に退会済みなら 409 ALREADY_LEFT")
        void alreadyLeft() {
            MembershipEntity entity = activeMembership(11L, 99L, ScopeType.TEAM, 100L, RoleKind.MEMBER);
            entity.setLeftAt(LocalDateTime.now().minusDays(1));
            entity.setLeaveReason(LeaveReason.SELF);
            given(membershipRepository.findUserIdById(11L)).willReturn(Optional.of(99L));
            given(membershipRepository.findByIdForUpdate(11L)).willReturn(Optional.of(entity));

            MembershipLeaveRequest req = new MembershipLeaveRequest();
            req.setLeaveReason(LeaveReason.SELF);

            assertThatThrownBy(() -> service.leave(11L, req))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", MembershipBasisErrorCode.MEMBERSHIP_ALREADY_LEFT);
        }

        @Test
        @DisplayName("最後の ADMIN 兼任で 409 LAST_ADMIN_BLOCKED")
        void lastAdminBlocked() {
            MembershipEntity entity = activeMembership(11L, 99L, ScopeType.TEAM, 100L, RoleKind.MEMBER);
            given(membershipRepository.findUserIdById(11L)).willReturn(Optional.of(99L));
            given(membershipRepository.findByIdForUpdate(11L)).willReturn(Optional.of(entity));

            given(adminRoleMutationLockService.lockScopeAdminRows(100L, "TEAM", 99L))
                    .willReturn(List.of(99L));

            MembershipLeaveRequest req = new MembershipLeaveRequest();
            req.setLeaveReason(LeaveReason.SELF);

            assertThatThrownBy(() -> service.leave(11L, req))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", MembershipBasisErrorCode.MEMBERSHIP_LAST_ADMIN_BLOCKED);
        }

        @Test
        @DisplayName("ADMINが2人ならロック読取集合を根拠に退会できる")
        void twoAdminsAllowLeaveFromLockedRows() {
            MembershipEntity entity = activeMembership(11L, 99L, ScopeType.TEAM, 100L, RoleKind.MEMBER);
            given(membershipRepository.findUserIdById(11L)).willReturn(Optional.of(99L));
            given(membershipRepository.findByIdForUpdate(11L)).willReturn(Optional.of(entity));
            given(memberPositionRepository.findCurrentByMembership(11L)).willReturn(List.of());
            given(adminRoleMutationLockService.lockScopeAdminRows(100L, "TEAM", 99L))
                    .willReturn(List.of(99L, 101L));

            MembershipLeaveRequest req = new MembershipLeaveRequest();
            req.setLeaveReason(LeaveReason.SELF);
            service.leave(11L, req);

            assertThat(entity.getLeftAt()).isNotNull();
            verify(userRoleRepository, never()).countByTeamIdAndRoleId(100L, 2L);
        }

        @Test
        @DisplayName("退会時に紐付く現役 member_positions が自動 ended_at セット")
        void positionsAutoEnded() {
            MembershipEntity entity = activeMembership(11L, 99L, ScopeType.TEAM, 100L, RoleKind.MEMBER);
            MemberPositionEntity mp = MemberPositionEntity.builder()
                    .membershipId(11L).positionId(31L).startedAt(LocalDateTime.now().minusMonths(3)).build();
            given(membershipRepository.findUserIdById(11L)).willReturn(Optional.of(99L));
            given(membershipRepository.findByIdForUpdate(11L)).willReturn(Optional.of(entity));
            given(memberPositionRepository.findCurrentByMembership(11L)).willReturn(List.of(mp));
            given(adminRoleMutationLockService.lockScopeAdminRows(100L, "TEAM", 99L))
                    .willReturn(List.of());

            MembershipLeaveRequest req = new MembershipLeaveRequest();
            req.setLeaveReason(LeaveReason.SELF);
            service.leave(11L, req);

            assertThat(mp.getEndedAt()).isNotNull();
            verify(memberPositionRepository, times(1)).save(mp);
        }

        @Test
        @DisplayName("退会判定は user row lock 後に membership を悲観ロック読取する")
        void leaveLocksMembershipAfterUserLock() {
            MembershipEntity afterLock = activeMembership(11L, 99L, ScopeType.TEAM, 100L, RoleKind.MEMBER);
            given(membershipRepository.findUserIdById(11L)).willReturn(Optional.of(99L));
            given(membershipRepository.findByIdForUpdate(11L)).willReturn(Optional.of(afterLock));
            given(memberPositionRepository.findCurrentByMembership(11L)).willReturn(List.of());
            given(adminRoleMutationLockService.lockScopeAdminRows(100L, "TEAM", 99L))
                    .willReturn(List.of());

            MembershipLeaveRequest req = new MembershipLeaveRequest();
            req.setLeaveReason(LeaveReason.SELF);
            service.leave(11L, req);

            var order = inOrder(membershipRepository, userRowLockService);
            order.verify(membershipRepository).findUserIdById(11L);
            order.verify(userRowLockService).lock(99L);
            order.verify(membershipRepository).findByIdForUpdate(11L);
            verify(entityManager).refresh(afterLock, LockModeType.PESSIMISTIC_WRITE);
            verify(membershipRepository).save(afterLock);
        }
    }

    @Nested
    @DisplayName("leaveByUserAndScope() — 内部退会")
    class LeaveByUserAndScopeTest {

        @Test
        @DisplayName("leaveReason NULLは自己呼出の副作用前に拒否する")
        void nullLeaveReasonRejectedBeforeWork() {
            assertThatThrownBy(() ->
                    service.leaveByUserAndScope(99L, ScopeType.TEAM, 100L, null, null))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("leaveReason");
            verifyNoInteractions(userRowLockService, membershipRepository, eventPublisher);
        }
    }
    @Nested
    @DisplayName("leaveMemberByUserAndScope() — user_roles無し会員の自主退会")
    class LeaveMemberByUserAndScopeTest {

        @Test
        @DisplayName("MEMBERなら行ロック後にSELF退会する")
        void memberLeavesWithSelfReasonAfterLock() {
            MembershipEntity entity = activeMembership(11L, 99L, ScopeType.TEAM, 100L, RoleKind.MEMBER);
            given(membershipRepository.findActiveByUserAndScopeForUpdate(
                    99L, ScopeType.TEAM, 100L)).willReturn(Optional.of(entity));
            given(membershipRepository.findUserIdById(11L)).willReturn(Optional.of(99L));
            given(membershipRepository.findByIdForUpdate(11L)).willReturn(Optional.of(entity));
            given(memberPositionRepository.findCurrentByMembership(11L)).willReturn(List.of());
            given(adminRoleMutationLockService.lockScopeAdminRows(100L, "TEAM", 99L))
                    .willReturn(List.of());

            boolean left = service.leaveMemberByUserAndScope(99L, ScopeType.TEAM, 100L);

            assertThat(left).isTrue();
            assertThat(entity.getLeaveReason()).isEqualTo(LeaveReason.SELF);
            assertThat(entity.getLeftAt()).isNotNull();
            var order = inOrder(userRowLockService, membershipRepository);
            order.verify(userRowLockService).lock(99L);
            order.verify(membershipRepository).findActiveByUserAndScopeForUpdate(
                    99L, ScopeType.TEAM, 100L);
        }

        @Test
        @DisplayName("SUPPORTERなら退会せずfalseを返す")
        void supporterDoesNotLeave() {
            MembershipEntity entity = activeMembership(
                    11L, 99L, ScopeType.ORGANIZATION, 100L, RoleKind.SUPPORTER);
            given(membershipRepository.findActiveByUserAndScopeForUpdate(
                    99L, ScopeType.ORGANIZATION, 100L)).willReturn(Optional.of(entity));

            boolean left = service.leaveMemberByUserAndScope(99L, ScopeType.ORGANIZATION, 100L);

            assertThat(left).isFalse();
            assertThat(entity.getLeftAt()).isNull();
            verify(membershipRepository, never()).findUserIdById(any());
            verify(membershipRepository, never()).save(any());
        }

        @Test
        @DisplayName("アクティブメンバーシップが無ければfalseを返す")
        void missingMembershipReturnsFalse() {
            given(membershipRepository.findActiveByUserAndScopeForUpdate(
                    99L, ScopeType.TEAM, 100L)).willReturn(Optional.empty());

            boolean left = service.leaveMemberByUserAndScope(99L, ScopeType.TEAM, 100L);

            assertThat(left).isFalse();
            verify(membershipRepository, never()).findUserIdById(any());
        }
    }

    @Nested
    @DisplayName("assignPosition() — 役職割当")
    class AssignPositionTest {
        @Test
        @DisplayName("リクエストNULLは副作用前に拒否する")
        void nullRequestRejectedBeforeWork() {
            assertThatThrownBy(() -> service.assignPosition(11L, null))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("req");
            verifyNoInteractions(membershipRepository, positionRepository, memberPositionRepository);
        }

        @Test
        @DisplayName("positionId NULLは副作用前に拒否する")
        void nullPositionIdRejectedBeforeWork() {
            AssignPositionRequest req = new AssignPositionRequest();
            assertThatThrownBy(() -> service.assignPosition(11L, req))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessageContaining("positionId");
            verifyNoInteractions(membershipRepository, positionRepository, memberPositionRepository);
        }

        @Test
        @DisplayName("正常系: 同スコープ内の position を割り当て")
        void normalAssign() {
            MembershipEntity m = activeMembership(11L, 99L, ScopeType.TEAM, 100L, RoleKind.MEMBER);
            PositionEntity p = PositionEntity.builder()
                    .scopeType(ScopeType.TEAM).scopeId(100L)
                    .name("TREASURER").displayName("会計係").build();
            ReflectionTestUtils.setField(p, "id", 31L);
            given(membershipRepository.findById(11L)).willReturn(Optional.of(m));
            given(positionRepository.findById(31L)).willReturn(Optional.of(p));
            given(memberPositionRepository.save(any(MemberPositionEntity.class)))
                    .willAnswer(inv -> {
                        MemberPositionEntity e = inv.getArgument(0);
                        ReflectionTestUtils.setField(e, "id", 12001L);
                        return e;
                    });

            AssignPositionRequest req = new AssignPositionRequest();
            req.setPositionId(31L);
            req.setAssignedBy(7L);

            MemberPositionDto dto = service.assignPosition(11L, req);
            assertThat(dto.id()).isEqualTo(12001L);
            assertThat(dto.positionId()).isEqualTo(31L);
        }

        @Test
        @DisplayName("スコープ越境は不在と同一の MEMBERSHIP_POSITION_CATALOG_NOT_FOUND")
        void crossScopeRejected() {
            MembershipEntity m = activeMembership(11L, 99L, ScopeType.TEAM, 100L, RoleKind.MEMBER);
            PositionEntity p = PositionEntity.builder()
                    .scopeType(ScopeType.TEAM).scopeId(999L)
                    .name("TREASURER").displayName("会計係").build();
            ReflectionTestUtils.setField(p, "id", 31L);
            given(membershipRepository.findById(11L)).willReturn(Optional.of(m));
            given(positionRepository.findById(31L)).willReturn(Optional.of(p));

            AssignPositionRequest req = new AssignPositionRequest();
            req.setPositionId(31L);

            assertThatThrownBy(() -> service.assignPosition(11L, req))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode",
                            MembershipBasisErrorCode.MEMBERSHIP_POSITION_CATALOG_NOT_FOUND);
        }

        @Test
        @DisplayName("退会済 membership には割り当て不可")
        void cannotAssignToLeftMembership() {
            MembershipEntity m = activeMembership(11L, 99L, ScopeType.TEAM, 100L, RoleKind.MEMBER);
            m.setLeftAt(LocalDateTime.now().minusDays(1));
            m.setLeaveReason(LeaveReason.SELF);
            given(membershipRepository.findById(11L)).willReturn(Optional.of(m));

            AssignPositionRequest req = new AssignPositionRequest();
            req.setPositionId(31L);

            assertThatThrownBy(() -> service.assignPosition(11L, req))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode",
                            MembershipBasisErrorCode.MEMBERSHIP_ALREADY_LEFT);
        }
    }

    @Nested
    @DisplayName("endPosition() — 役職終了")
    class EndPositionTest {

        @Test
        @DisplayName("正常系: ended_at がセットされる")
        void normalEnd() {
            MemberPositionEntity mp = MemberPositionEntity.builder()
                    .membershipId(11L).positionId(31L)
                    .startedAt(LocalDateTime.now().minusMonths(3)).build();
            ReflectionTestUtils.setField(mp, "id", 12001L);
            given(memberPositionRepository.findById(12001L)).willReturn(Optional.of(mp));

            EndPositionRequest req = new EndPositionRequest();
            req.setEndedAt(LocalDateTime.now());

            MemberPositionDto dto = service.endPosition(12001L, req);
            assertThat(mp.getEndedAt()).isNotNull();
            assertThat(dto.endedAt()).isNotNull();
        }

        @Test
        @DisplayName("ended_at < started_at なら MEMBERSHIP_PERIOD_INVERTED")
        void periodInverted() {
            LocalDateTime started = LocalDateTime.now();
            MemberPositionEntity mp = MemberPositionEntity.builder()
                    .membershipId(11L).positionId(31L).startedAt(started).build();
            ReflectionTestUtils.setField(mp, "id", 12001L);
            given(memberPositionRepository.findById(12001L)).willReturn(Optional.of(mp));

            EndPositionRequest req = new EndPositionRequest();
            req.setEndedAt(started.minusDays(1));

            assertThatThrownBy(() -> service.endPosition(12001L, req))
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode",
                            MembershipBasisErrorCode.MEMBERSHIP_PERIOD_INVERTED);
        }
    }

    // ========================================
    // ヘルパー
    // ========================================

    private static MembershipCreateRequest req(Long userId, ScopeType st, Long scopeId,
                                                RoleKind rk, Long invitedBy) {
        MembershipCreateRequest r = new MembershipCreateRequest();
        r.setUserId(userId);
        r.setScopeType(st);
        r.setScopeId(scopeId);
        r.setRoleKind(rk);
        r.setInvitedBy(invitedBy);
        r.setSource("TEST");
        return r;
    }

    private static MembershipEntity activeMembership(Long id, Long userId, ScopeType st,
                                                      Long scopeId, RoleKind rk) {
        MembershipEntity e = MembershipEntity.builder()
                .userId(userId).scopeType(st).scopeId(scopeId).roleKind(rk)
                .joinedAt(LocalDateTime.now().minusMonths(1))
                .build();
        ReflectionTestUtils.setField(e, "id", id);
        return e;
    }

    private static RoleEntity role(Long id, String name) {
        RoleEntity r = RoleEntity.builder()
                .name(name)
                .displayName(name)
                .priority(0)
                .isSystem(false)
                .build();
        ReflectionTestUtils.setField(r, "id", id);
        return r;
    }

    // ========================================
    // Phase 3 → Phase 4 イベント発火テスト
    // ========================================

    @Nested
    @DisplayName("EventTest — MembershipChangedEvent 発火確認")
    class EventTest {

        @Test
        @DisplayName("join() で MembershipChangedEvent(ASSIGNED) が発火される")
        void join_fires_membership_changed_event() {
            MembershipCreateRequest req = req(10L, ScopeType.TEAM, 20L, RoleKind.MEMBER, null);
            given(membershipRepository.findActiveByUserAndScope(10L, ScopeType.TEAM, 20L))
                    .willReturn(Optional.empty());
            given(membershipRepository.findHistoryByUserAndScope(10L, ScopeType.TEAM, 20L))
                    .willReturn(List.of());
            given(membershipRepository.save(any(MembershipEntity.class)))
                    .willAnswer(inv -> {
                        MembershipEntity e = inv.getArgument(0);
                        ReflectionTestUtils.setField(e, "id", 100L);
                        return e;
                    });

            judged(general(req.getUserId()), () -> service.join(req));

            ArgumentCaptor<MembershipChangedEvent> captor =
                    ArgumentCaptor.forClass(MembershipChangedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().changeType())
                    .isEqualTo(MembershipChangedEvent.ChangeType.ASSIGNED);
            assertThat(captor.getValue().userId()).isEqualTo(10L);
            assertThat(captor.getValue().scopeId()).isEqualTo(20L);
        }

        @Test
        @DisplayName("leave() で MembershipChangedEvent(REMOVED) が発火される")
        void leave_fires_membership_changed_event() {
            MembershipEntity entity = activeMembership(200L, 10L, ScopeType.TEAM, 20L, RoleKind.MEMBER);
            given(membershipRepository.findUserIdById(200L)).willReturn(Optional.of(10L));
            given(membershipRepository.findByIdForUpdate(200L)).willReturn(Optional.of(entity));
            given(memberPositionRepository.findCurrentByMembership(200L)).willReturn(List.of());
            given(adminRoleMutationLockService.lockScopeAdminRows(20L, "TEAM", 10L))
                    .willReturn(List.of());
            given(membershipRepository.save(any(MembershipEntity.class))).willAnswer(inv -> inv.getArgument(0));
            MembershipLeaveRequest req = new MembershipLeaveRequest();
            req.setLeaveReason(LeaveReason.SELF);

            service.leave(200L, req);

            ArgumentCaptor<MembershipChangedEvent> captor =
                    ArgumentCaptor.forClass(MembershipChangedEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().changeType())
                    .isEqualTo(MembershipChangedEvent.ChangeType.REMOVED);
            assertThat(captor.getValue().userId()).isEqualTo(10L);
            assertThat(captor.getValue().scopeId()).isEqualTo(20L);
        }

        @Test
        @DisplayName("join() で userRoleRepository.save() は呼ばれない（二重書き込み廃止済み）")
        void join_no_dual_write() {
            MembershipCreateRequest req = req(10L, ScopeType.TEAM, 20L, RoleKind.MEMBER, null);
            given(membershipRepository.findActiveByUserAndScope(10L, ScopeType.TEAM, 20L))
                    .willReturn(Optional.empty());
            given(membershipRepository.findHistoryByUserAndScope(10L, ScopeType.TEAM, 20L))
                    .willReturn(List.of());
            given(membershipRepository.save(any(MembershipEntity.class)))
                    .willAnswer(inv -> {
                        MembershipEntity e = inv.getArgument(0);
                        ReflectionTestUtils.setField(e, "id", 100L);
                        return e;
                    });

            judged(general(req.getUserId()), () -> service.join(req));

            verify(userRoleRepository, never()).save(any());
        }
    }

    // ========================================
    // 外部へ知らせる参加・退出（送信 Webhook。F09.9）
    // ========================================

    @Nested
    @DisplayName("MemberJoinedReliableEvent / MemberLeftReliableEvent の発行")
    class ReliableEventTest {

        @Test
        @DisplayName("正式メンバーの新しい参加（NEW）だけが参加を発行し、役割変更・補填・サポーターは発行しない")
        void joinedOnlyForNewMember() {
            given(membershipRepository.findActiveByUserAndScope(any(), any(), any())).willReturn(Optional.empty());
            given(membershipRepository.findHistoryByUserAndScope(any(), any(), any())).willReturn(List.of());
            given(membershipRepository.save(any(MembershipEntity.class))).willAnswer(inv -> {
                MembershipEntity e = inv.getArgument(0);
                ReflectionTestUtils.setField(e, "id", 555L);
                return e;
            });

            join(RoleKind.MEMBER, MembershipJoinCause.ROLE_KIND_CHANGE);
            join(RoleKind.MEMBER, MembershipJoinCause.BACKFILL);
            join(RoleKind.SUPPORTER, MembershipJoinCause.NEW);
            verify(eventPublisher, never()).publishEvent(any(MemberJoinedReliableEvent.class));

            join(RoleKind.MEMBER, MembershipJoinCause.NEW);
            ArgumentCaptor<MemberJoinedReliableEvent> captor = ArgumentCaptor.forClass(MemberJoinedReliableEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().membershipId()).isEqualTo(555L);
            assertThat(captor.getValue().organizationId()).isEqualTo(200L);
            assertThat(captor.getValue().teamId()).isNull();
        }

        @Test
        @DisplayName("匿名化済み（userId が null）の在籍とサポーターの終了は退出を発行しない")
        void leftNotPublishedForAnonymizedOrSupporter() {
            leave(activeMembership(11L, null, ScopeType.TEAM, 100L, RoleKind.MEMBER));
            leave(activeMembership(12L, 99L, ScopeType.TEAM, 100L, RoleKind.SUPPORTER));

            verify(eventPublisher, never()).publishEvent(any(MemberLeftReliableEvent.class));
        }

        private void join(RoleKind roleKind, MembershipJoinCause cause) {
            MembershipCreateRequest request = req(99L, ScopeType.ORGANIZATION, 200L, roleKind, null);
            request.setJoinCause(cause);
            judged(general(99L), () -> service.join(request));
        }

        private void leave(MembershipEntity entity) {
            // 利用者のロックを待つ間に匿名化されると、ロック後に読み直した行の userId は null になる
            given(membershipRepository.findUserIdById(entity.getId())).willReturn(Optional.of(99L));
            given(membershipRepository.findByIdForUpdate(entity.getId())).willReturn(Optional.of(entity));
            MembershipLeaveRequest request = new MembershipLeaveRequest();
            request.setLeaveReason(LeaveReason.SELF);
            service.leave(entity.getId(), request);
            assertThat(entity.getLeftAt()).isNotNull();
        }
    }
}
