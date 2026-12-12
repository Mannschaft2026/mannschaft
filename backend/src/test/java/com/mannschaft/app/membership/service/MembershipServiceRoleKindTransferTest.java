package com.mannschaft.app.membership.service;

import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.common.MembersOnlyTeamEntryGuard;
import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.membership.domain.EffortShareDisposition;
import com.mannschaft.app.membership.domain.LeaveReason;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.entity.MembershipEntity;
import com.mannschaft.app.membership.event.MembershipEndedEvent;
import com.mannschaft.app.membership.event.MembershipRoleKindTransferredEvent;
import com.mannschaft.app.membership.repository.MemberPositionRepository;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.membership.repository.PositionRepository;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.service.AdminRoleMutationLockService;
import com.mannschaft.app.role.service.RolePermissionCleanupService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261124-0159 PR-RC: ロール変更に伴う在籍の区分の付け替え（{@link MembershipService#endForRoleKindChange}）と、
 * ギャップをロックしない在籍の読み取り（{@link MembershipService#findActiveRoleKindForUpdate}）の単体テスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MembershipService 区分の付け替え（PR-RC）")
class MembershipServiceRoleKindTransferTest {

    private static final Long USER_ID = 7L;
    private static final Long TEAM_ID = 70L;
    private static final Long MEMBERSHIP_ID = 700L;
    private static final Long ACTOR_ID = 1L;

    @Mock private MembershipRepository membershipRepository;
    @Mock private MembershipScopeQueryService membershipScopeQueryService;
    @Mock private MemberPositionRepository memberPositionRepository;
    @Mock private PositionRepository positionRepository;
    @Mock private RoleRepository roleRepository;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private UserRowLockService userRowLockService;
    @Mock private AdminRoleMutationLockService adminRoleMutationLockService;
    @Mock private EntityManager entityManager;
    @Mock private RolePermissionCleanupService rolePermissionCleanupService;
    @Mock private MembersOnlyTeamEntryGuard membersOnlyTeamEntryGuard;

    @InjectMocks
    private MembershipService membershipService;

    private MembershipEntity active(RoleKind kind) {
        MembershipEntity entity = MembershipEntity.builder()
                .id(MEMBERSHIP_ID).userId(USER_ID).scopeType(ScopeType.TEAM).scopeId(TEAM_ID).roleKind(kind).build();
        given(membershipRepository.findActiveByUserAndScope(USER_ID, ScopeType.TEAM, TEAM_ID))
                .willReturn(Optional.of(entity));
        given(membershipRepository.findByIdForUpdate(MEMBERSHIP_ID)).willReturn(Optional.of(entity));
        return entity;
    }

    private List<Object> publishedEvents() {
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture());
        return captor.getAllValues();
    }

    @Test
    @DisplayName("降格（MEMBER → SUPPORTER）: TRANSFER で終え、REVOKED・役職の離任・REMOVED・MembershipEndedEvent を発行する")
    void 降格は退出と同じ後始末を出す() {
        MembershipEntity entity = active(RoleKind.MEMBER);

        boolean ended = membershipService.endForRoleKindChange(USER_ID, ScopeType.TEAM, TEAM_ID, RoleKind.SUPPORTER, ACTOR_ID);

        assertThat(ended).isTrue();
        assertThat(entity.getLeftAt()).isNotNull();
        assertThat(entity.getLeaveReason()).isEqualTo(LeaveReason.TRANSFER);
        assertThat(entity.getEffortShareDisposition()).isEqualTo(EffortShareDisposition.REVOKED);
        verify(entityManager).refresh(entity, LockModeType.PESSIMISTIC_WRITE);
        // 番人 G4: 所属行の生成シンク（save）を増やさない。新しい行の INSERT より前に UPDATE を確定させる
        verify(membershipRepository, never()).save(any());
        verify(membershipRepository).flush();
        List<Object> events = publishedEvents();
        assertThat(events).anyMatch(e -> e instanceof MembershipRoleKindTransferredEvent t
                && t.membershipId().equals(MEMBERSHIP_ID));
        assertThat(events).anyMatch(e -> e instanceof MembershipChangedEvent c
                && c.changeType() == MembershipChangedEvent.ChangeType.REMOVED);
        assertThat(events).anyMatch(e -> e instanceof MembershipEndedEvent);
        // D-3T: 役職・ロール・利用者の Repository / Service に触れない
        verifyNoInteractions(memberPositionRepository, rolePermissionCleanupService, adminRoleMutationLockService,
                userRowLockService);
    }

    @Test
    @DisplayName("昇格（SUPPORTER → MEMBER）: TRANSFER で終えるが、REMOVED・MembershipEndedEvent は出さない")
    void 昇格はREMOVEDを出さない() {
        MembershipEntity entity = active(RoleKind.SUPPORTER);

        membershipService.endForRoleKindChange(USER_ID, ScopeType.TEAM, TEAM_ID, RoleKind.MEMBER, ACTOR_ID);

        assertThat(entity.getLeaveReason()).isEqualTo(LeaveReason.TRANSFER);
        List<Object> events = publishedEvents();
        assertThat(events).anyMatch(e -> e instanceof MembershipRoleKindTransferredEvent);
        assertThat(events).noneMatch(e -> e instanceof MembershipChangedEvent);
        assertThat(events).noneMatch(e -> e instanceof MembershipEndedEvent);
    }

    @Test
    @DisplayName("在籍が無いときは主キーのロックも取らず（ギャップをロックしない）、何もしない")
    void 在籍が無いときはロックを取らない() {
        given(membershipRepository.findActiveByUserAndScope(USER_ID, ScopeType.TEAM, TEAM_ID)).willReturn(Optional.empty());

        assertThat(membershipService.findActiveRoleKindForUpdate(USER_ID, ScopeType.TEAM, TEAM_ID)).isEmpty();
        assertThat(membershipService.endForRoleKindChange(USER_ID, ScopeType.TEAM, TEAM_ID, RoleKind.SUPPORTER, ACTOR_ID))
                .isFalse();

        verify(membershipRepository, never()).findByIdForUpdate(any());
        verify(membershipRepository, never()).findActiveByUserAndScopeForUpdate(any(), any(), any());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    @DisplayName("スナップショットで見えた在籍が、主キーのロック後の最新行では終わっていれば空（非公開化が先に終えた場合）")
    void ロック後に終わっていれば空() {
        MembershipEntity entity = active(RoleKind.SUPPORTER);
        org.mockito.Mockito.doAnswer(inv -> {
            entity.setLeftAt(java.time.LocalDateTime.now());
            return null;
        }).when(entityManager).refresh(entity, LockModeType.PESSIMISTIC_WRITE);

        assertThat(membershipService.findActiveRoleKindForUpdate(USER_ID, ScopeType.TEAM, TEAM_ID)).isEmpty();
    }
}
