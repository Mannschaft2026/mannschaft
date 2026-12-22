package com.mannschaft.app.committee;

import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.committee.entity.CommitteeInvitationEntity;
import com.mannschaft.app.committee.entity.CommitteeMemberEntity;
import com.mannschaft.app.committee.entity.CommitteeRole;
import com.mannschaft.app.committee.repository.CommitteeInvitationRepository;
import com.mannschaft.app.committee.repository.CommitteeMemberRepository;
import com.mannschaft.app.committee.repository.CommitteeRepository;
import com.mannschaft.app.committee.service.CommitteeAccessGuard;
import com.mannschaft.app.committee.service.CommitteeInvitationService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.token.SecretTokenVault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link CommitteeInvitationService#cancelInvitation} のサービス内認可（CMP-261125-2349 S2）。
 *
 * <p>Controller の関門（{@code requireInvitationCanceller}）を通らずサービスが直接呼ばれても、
 * 委員会ドメインの情報だけで「招集者本人かつ現役委員、または CHAIR」を再判定することを固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CommitteeInvitationService.cancelInvitation のサービス内認可（S2）")
class CommitteeInvitationCancelAuthzTest {

    private static final Long COMMITTEE_ID = 100L;
    private static final Long INVITATION_ID = 300L;
    private static final Long INVITER_ID = 1_001L;
    private static final Long OTHER_ID = 1_002L;

    @Mock private CommitteeRepository committeeRepository;
    @Mock private CommitteeMemberRepository committeeMemberRepository;
    @Mock private CommitteeInvitationRepository committeeInvitationRepository;
    @Mock private AccessControlService accessControlService;
    @Mock private UserRowLockService userRowLockService;

    private CommitteeInvitationService service;
    private CommitteeInvitationEntity invitation;

    @BeforeEach
    void setUp() {
        CommitteeAccessGuard guard = new CommitteeAccessGuard(committeeMemberRepository, committeeRepository,
                committeeInvitationRepository, accessControlService,
                new ScopeContentAccessGate(accessControlService, mock(MembersOnlyTeamQuery.class)));
        service = new CommitteeInvitationService(committeeRepository, committeeMemberRepository,
                committeeInvitationRepository, accessControlService, userRowLockService, new SecretTokenVault(), guard);
        invitation = CommitteeInvitationEntity.builder()
                .committeeId(COMMITTEE_ID)
                .inviteeUserId(2_000L)
                .proposedRole(CommitteeRole.MEMBER)
                .inviteTokenHash("hash")
                .invitedBy(INVITER_ID)
                .expiresAt(LocalDateTime.now().plusDays(7))
                .build();
        ReflectionTestUtils.setField(invitation, "id", INVITATION_ID);
        given(committeeInvitationRepository.findById(INVITATION_ID)).willReturn(Optional.of(invitation));
    }

    private void activeMember(Long userId, CommitteeRole role) {
        given(committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, userId))
                .willReturn(Optional.of(CommitteeMemberEntity.builder()
                        .committeeId(COMMITTEE_ID).userId(userId).role(role).joinedAt(LocalDateTime.now()).build()));
    }

    private static void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(CommonErrorCode.COMMON_002));
    }

    @Test
    @DisplayName("招集者本人かつ現役委員は取り下げられる")
    void 招集者本人の現役委員は取り下げられる() {
        activeMember(INVITER_ID, CommitteeRole.VICE_CHAIR);

        assertThatCode(() -> service.cancelInvitation(INVITATION_ID, INVITER_ID)).doesNotThrowAnyException();
        verify(committeeInvitationRepository).save(invitation);
    }

    @Test
    @DisplayName("招集者本人でも委員会を離れていれば COMMON_002 で拒否され、保存しない")
    void 委員会を離れた招集者は拒否される() {
        assertForbidden(() -> service.cancelInvitation(INVITATION_ID, INVITER_ID));
        verify(committeeInvitationRepository, never()).save(any());
    }

    @Test
    @DisplayName("招集者でない CHAIR は取り下げられる")
    void CHAIRは取り下げられる() {
        activeMember(OTHER_ID, CommitteeRole.CHAIR);

        assertThatCode(() -> service.cancelInvitation(INVITATION_ID, OTHER_ID)).doesNotThrowAnyException();
        verify(committeeInvitationRepository).save(invitation);
    }

    @Test
    @DisplayName("招集者でない VICE_CHAIR・非委員は COMMON_002 で拒否され、保存しない")
    void 招集者でないCHAIR以外は拒否される() {
        activeMember(OTHER_ID, CommitteeRole.VICE_CHAIR);

        assertForbidden(() -> service.cancelInvitation(INVITATION_ID, OTHER_ID));
        assertForbidden(() -> service.cancelInvitation(INVITATION_ID, 9_999L));
        verify(committeeInvitationRepository, never()).save(any());
    }
}
