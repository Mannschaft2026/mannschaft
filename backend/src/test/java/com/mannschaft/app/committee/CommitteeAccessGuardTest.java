package com.mannschaft.app.committee;

import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.entity.CommitteeInvitationEntity;
import com.mannschaft.app.committee.entity.CommitteeMemberEntity;
import com.mannschaft.app.committee.entity.CommitteeRole;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.entity.CommitteeVisibility;
import com.mannschaft.app.committee.repository.CommitteeInvitationRepository;
import com.mannschaft.app.committee.repository.CommitteeMemberRepository;
import com.mannschaft.app.committee.repository.CommitteeRepository;
import com.mannschaft.app.committee.service.CommitteeAccessGuard;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.committee.error.CommitteeErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link CommitteeAccessGuard} の単体テスト。
 *
 * <p>委員会メンバーシップ・委員会内ロール・招集状の宛先本人性という 3 つの判定軸が、
 * それぞれ<b>実体（{@code committee_members} の現役行 / 招集状エンティティ）</b>に基づくことを固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CommitteeAccessGuard 単体テスト")
class CommitteeAccessGuardTest {

    private static final Long COMMITTEE_ID = 1L;
    private static final Long OTHER_COMMITTEE_ID = 2L;
    private static final Long ORG_ID = 10L;
    private static final Long INVITATION_ID = 77L;
    private static final Long USER_ID = 900_000_001L;
    private static final Long OTHER_USER_ID = 900_000_002L;

    @Mock
    private CommitteeMemberRepository committeeMemberRepository;

    @Mock
    private CommitteeRepository committeeRepository;

    @Mock
    private CommitteeInvitationRepository committeeInvitationRepository;

    /**
     * CMP-261125-2349: 拒否を「可視の非許可者 403 / 非委員・不可視 404」に分けるため、
     * 組織の ADMIN・在籍の判定に使う（既定では全て false = 権限なし・非在籍）。SYSTEM_ADMIN の短絡は置かない（戦役Z）。
     */
    @Mock
    private AccessControlService accessControlService;

    private CommitteeAccessGuard guard;

    @BeforeEach
    void setUpGuard() {
        guard = new CommitteeAccessGuard(committeeMemberRepository, committeeRepository,
                committeeInvitationRepository, accessControlService,
                new ScopeContentAccessGate(accessControlService, mock(MembersOnlyTeamQuery.class)));
    }

    @Nested
    @DisplayName("requireCommitteeMember / requireCommitteeRole")
    class Membership {

        @Test
        @DisplayName("現役メンバーでなければ COMMON_002 で拒否される")
        void 非メンバーは拒否される() {
            given(committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, USER_ID))
                    .willReturn(Optional.empty());

            assertThatThrownBy(() -> guard.requireCommitteeMember(COMMITTEE_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
        }

        @Test
        @DisplayName("現役メンバーならメンバー行が返る")
        void メンバーは通過する() {
            given(committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, USER_ID))
                    .willReturn(Optional.of(member(CommitteeRole.MEMBER)));

            CommitteeMemberEntity result = guard.requireCommitteeMember(COMMITTEE_ID, USER_ID);

            assertThat(result.getRole()).isEqualTo(CommitteeRole.MEMBER);
        }

        @Test
        @DisplayName("要求ロールを満たさないメンバーは COMMON_002 で拒否される")
        void ロール不足は拒否される() {
            given(committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, USER_ID))
                    .willReturn(Optional.of(member(CommitteeRole.MEMBER)));

            assertThatThrownBy(() -> guard.requireCommitteeRole(
                    COMMITTEE_ID, USER_ID, CommitteeRole.CHAIR, CommitteeRole.VICE_CHAIR))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
        }

        @Test
        @DisplayName("要求ロールのいずれかを満たすメンバーは通過する")
        void ロールを満たすと通過する() {
            given(committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, USER_ID))
                    .willReturn(Optional.of(member(CommitteeRole.VICE_CHAIR)));

            assertThatCode(() -> guard.requireCommitteeRole(
                    COMMITTEE_ID, USER_ID, CommitteeRole.CHAIR, CommitteeRole.VICE_CHAIR))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("hasCommitteeRole は非メンバーに対して false を返す")
        void hasCommitteeRoleは非メンバーでfalse() {
            given(committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, USER_ID))
                    .willReturn(Optional.empty());

            assertThat(guard.hasCommitteeRole(COMMITTEE_ID, USER_ID, CommitteeRole.CHAIR)).isFalse();
        }
    }

    @Nested
    @DisplayName("requireInvitee")
    class Invitee {

        @Test
        @DisplayName("X7/X8: 宛先でない利用者は無効トークンと同じ INVITATION_TOKEN_INVALID で拒否される")
        void 宛先でない利用者は無効トークンと同じコードで拒否される() {
            // CMP-261125-2349 X7/X8: 旧期待値は COMMON_002（403）。403 だと他人の有効トークンであることが
            // 無効トークン（400 COMMITTEE_INVITATION_TOKEN_INVALID）との応答差で判別できるため、等価にする。
            assertThatThrownBy(() -> guard.requireInvitee(invitation(COMMITTEE_ID, OTHER_USER_ID), USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommitteeErrorCode.INVITATION_TOKEN_INVALID));
        }

        @Test
        @DisplayName("宛先本人は通過する")
        void 宛先本人は通過する() {
            assertThatCode(() -> guard.requireInvitee(invitation(COMMITTEE_ID, USER_ID), USER_ID))
                    .doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("requireInvitationCanceller（招集状 ID 指定の取り下げ。CMP-261125-2349 X6）")
    class InvitationCanceller {

        private void stubInvitation(Long invitedBy) {
            given(committeeInvitationRepository.findById(INVITATION_ID))
                    .willReturn(Optional.of(CommitteeInvitationEntity.builder()
                            .committeeId(COMMITTEE_ID)
                            .inviteeUserId(OTHER_USER_ID)
                            .invitedBy(invitedBy)
                            .inviteTokenHash("token-hash")
                            .expiresAt(LocalDateTime.now().plusDays(1))
                            .build()));
            given(committeeRepository.findById(COMMITTEE_ID)).willReturn(Optional.of(committee(
                    CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE, 1L)));
        }

        private void assertNotFound() {
            assertThatThrownBy(() -> guard.requireInvitationCanceller(INVITATION_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommitteeErrorCode.INVITATION_NOT_FOUND));
        }

        @Test
        @DisplayName("招集状が不在なら INVITATION_NOT_FOUND")
        void 招集状不在は404() {
            given(committeeInvitationRepository.findById(INVITATION_ID)).willReturn(Optional.empty());

            assertNotFound();
        }

        @Test
        @DisplayName("S1: 招集者本人でも、親組織に在籍する現役委員なら取り下げられる")
        void 在籍する現役委員の招集者は取り下げられる() {
            stubInvitation(USER_ID);
            committeeRole(CommitteeRole.VICE_CHAIR);
            given(accessControlService.isMember(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);

            assertThatCode(() -> guard.requireInvitationCanceller(INVITATION_ID, USER_ID))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("S1: 組織を離れた招集者（残存所属・現役委員のまま）は招集者本人でも招集状不在と同じ 404")
        void 残存所属の招集者は404() {
            stubInvitation(USER_ID);
            committeeRole(CommitteeRole.VICE_CHAIR);

            assertNotFound();
        }

        @Test
        @DisplayName("S1: 組織を離れ委員でもない招集者本人も招集状不在と同じ 404（委員会・組織を見ずに通さない）")
        void 組織を離れた招集者は404() {
            stubInvitation(USER_ID);

            assertNotFound();
            verify(committeeRepository).findById(COMMITTEE_ID);
        }

        @Test
        @DisplayName("S1: 委員会が不在（招集状だけ残る）なら招集者本人でも招集状不在と同じ 404")
        void 委員会不在の招集者は404() {
            given(committeeInvitationRepository.findById(INVITATION_ID))
                    .willReturn(Optional.of(CommitteeInvitationEntity.builder()
                            .committeeId(COMMITTEE_ID)
                            .inviteeUserId(OTHER_USER_ID)
                            .invitedBy(USER_ID)
                            .inviteTokenHash("token-hash")
                            .expiresAt(LocalDateTime.now().plusDays(1))
                            .build()));
            given(committeeRepository.findById(COMMITTEE_ID)).willReturn(Optional.empty());

            assertNotFound();
        }

        @Test
        @DisplayName("X6/X8: 招集状の委員会の非メンバー（ADMIN でもない・組織メンバー）は招集状不在と同じ INVITATION_NOT_FOUND")
        void 委員会の非メンバーは招集状不在と同じコードで拒否される() {
            // CMP-261125-2349 X6/X8: 旧期待値は COMMON_002（403）。招集状 ID は連番のため、非委員に 403 を返すと
            // 招集状 ID の実在を列挙できる。不在（COMMITTEE_INVITATION_NOT_FOUND / 404）と等価にする。
            stubInvitation(OTHER_USER_ID);
            given(accessControlService.isMember(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);

            assertNotFound();
        }

        @Test
        @DisplayName("X3: 招集状の委員会のメンバーで CHAIR でない利用者（招集者でもない）は COMMON_002 で拒否される")
        void 委員会メンバーの役職不足は403のまま() {
            stubInvitation(OTHER_USER_ID);
            committeeRole(CommitteeRole.MEMBER);
            given(accessControlService.isMember(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);

            assertThatThrownBy(() -> guard.requireInvitationCanceller(INVITATION_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
        }

        @Test
        @DisplayName("X4/X6: 組織 ADMIN（委員会の非メンバー）は招集者でも CHAIR でもなければ 403（不在とは区別される）")
        void 組織ADMINは403() {
            stubInvitation(OTHER_USER_ID);
            given(accessControlService.isAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);

            assertThatThrownBy(() -> guard.requireInvitationCanceller(INVITATION_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
        }

        @Test
        @DisplayName("X9: 委員会の現役 CHAIR でも親組織に在籍しなければ（残存所属）招集状不在と同じ 404")
        void 残存所属のCHAIRは404() {
            stubInvitation(OTHER_USER_ID);
            committeeRole(CommitteeRole.CHAIR);

            assertNotFound();
        }

        @Test
        @DisplayName("X4/X6: SYSTEM_ADMIN（組織非所属）は他テナントと同じ招集状不在と同じ 404（短絡なし）")
        void SYSTEM_ADMINは404() {
            stubInvitation(OTHER_USER_ID);

            assertNotFound();
            verify(accessControlService, never()).isSystemAdmin(USER_ID);
        }

        @Test
        @DisplayName("組織に在籍する委員会の CHAIR は招集者でなくても取り下げられる")
        void 在籍するCHAIRは通過する() {
            stubInvitation(OTHER_USER_ID);
            committeeRole(CommitteeRole.CHAIR);
            given(accessControlService.isMember(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);

            assertThatCode(() -> guard.requireInvitationCanceller(INVITATION_ID, USER_ID))
                    .doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("requireVisible / requireWritable（CMP-261125-2349 X2/X3/X9・SYSTEM_ADMIN 短絡なし）")
    class Visibility {

        private CommitteeEntity stub(CommitteeVisibility visibility, CommitteeStatus status, Long createdBy) {
            CommitteeEntity committee = committee(visibility, status, createdBy);
            given(committeeRepository.findById(COMMITTEE_ID)).willReturn(Optional.of(committee));
            return committee;
        }

        private void orgMember(boolean value) {
            given(accessControlService.isMember(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(value);
        }

        private void assertNotFound(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
            assertThatThrownBy(call).isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommitteeErrorCode.NOT_FOUND));
        }

        @Test
        @DisplayName("委員会が不在なら不可視と同じ NOT_FOUND")
        void 委員会不在() {
            given(committeeRepository.findById(COMMITTEE_ID)).willReturn(Optional.empty());

            assertNotFound(() -> guard.requireVisible(COMMITTEE_ID, USER_ID));
            assertNotFound(() -> guard.requireWritable(COMMITTEE_ID, USER_ID));
        }

        @Test
        @DisplayName("X2: 親組織に在籍せず ADMIN でもない者（他テナント・SYSTEM_ADMIN を含む）は不可視で NOT_FOUND")
        void 組織非所属は不可視() {
            stub(CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE, 1L);

            assertNotFound(() -> guard.requireVisible(COMMITTEE_ID, USER_ID));
            assertNotFound(() -> guard.requireWritable(COMMITTEE_ID, USER_ID));
            // SYSTEM_ADMIN の短絡が無いこと（isSystemAdmin を一度も問い合わせない）
            verify(accessControlService, never()).isSystemAdmin(USER_ID);
        }

        @Test
        @DisplayName("X9: 委員会の現役メンバーでも親組織に在籍しなければ（残存所属）不可視で NOT_FOUND")
        void 残存所属は不可視() {
            committeeRole(CommitteeRole.MEMBER);
            stub(CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE, 1L);

            assertNotFound(() -> guard.requireVisible(COMMITTEE_ID, USER_ID));
            assertNotFound(() -> guard.requireWritable(COMMITTEE_ID, USER_ID));
        }

        @Test
        @DisplayName("X3: 組織メンバーの非委員は NAME_ONLY なら読取は可視、書込の入口は NOT_FOUND")
        void 組織メンバー非委員は読取のみ() {
            orgMember(true);
            stub(CommitteeVisibility.NAME_ONLY, CommitteeStatus.ACTIVE, 1L);

            assertThatCode(() -> guard.requireVisible(COMMITTEE_ID, USER_ID)).doesNotThrowAnyException();
            assertNotFound(() -> guard.requireWritable(COMMITTEE_ID, USER_ID));
        }

        @Test
        @DisplayName("X2: HIDDEN は組織メンバーの非関係者に NOT_FOUND、現役委員には可視")
        void HIDDENは非関係者に不可視() {
            orgMember(true);
            stub(CommitteeVisibility.HIDDEN, CommitteeStatus.ACTIVE, 1L);

            assertNotFound(() -> guard.requireVisible(COMMITTEE_ID, USER_ID));

            committeeRole(CommitteeRole.MEMBER);
            assertThatCode(() -> guard.requireVisible(COMMITTEE_ID, USER_ID)).doesNotThrowAnyException();
            assertThatCode(() -> guard.requireWritable(COMMITTEE_ID, USER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("X2: 草案は組織メンバーの非関係者に NOT_FOUND、草案の作成者には読取だけ可視（書込の入口は不可）")
        void 草案は非関係者に不可視() {
            orgMember(true);
            stub(CommitteeVisibility.NAME_ONLY, CommitteeStatus.DRAFT, 1L);
            assertNotFound(() -> guard.requireVisible(COMMITTEE_ID, USER_ID));

            stub(CommitteeVisibility.HIDDEN, CommitteeStatus.DRAFT, USER_ID);
            assertThatCode(() -> guard.requireVisible(COMMITTEE_ID, USER_ID)).doesNotThrowAnyException();
            // 作成者でも委員でなければ書込の入口には立てない
            assertNotFound(() -> guard.requireWritable(COMMITTEE_ID, USER_ID));
        }

        @Test
        @DisplayName("X4: 組織 ADMIN（user_roles のみを含む・在籍の有無を問わない）は HIDDEN の草案でも読取・書込の入口に立てる")
        void 組織ADMINは常に可視() {
            given(accessControlService.isAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);
            stub(CommitteeVisibility.HIDDEN, CommitteeStatus.DRAFT, 1L);

            assertThatCode(() -> guard.requireVisible(COMMITTEE_ID, USER_ID)).doesNotThrowAnyException();
            assertThatCode(() -> guard.requireWritable(COMMITTEE_ID, USER_ID)).doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("requireSameCommittee")
    class SameCommittee {

        @Test
        @DisplayName("パスの委員会と実体の委員会が食い違う場合は NOT_FOUND で拒否される")
        void 委員会不一致は拒否される() {
            assertThatThrownBy(() -> guard.requireSameCommittee(COMMITTEE_ID, OTHER_COMMITTEE_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommitteeErrorCode.NOT_FOUND));
        }

        @Test
        @DisplayName("一致する場合は通過する")
        void 一致すれば通過する() {
            assertThatCode(() -> guard.requireSameCommittee(COMMITTEE_ID, COMMITTEE_ID))
                    .doesNotThrowAnyException();
        }
    }

    // ─────────────────────────────────────────────
    // フィクスチャ
    // ─────────────────────────────────────────────

    private static CommitteeEntity committee(CommitteeVisibility visibility, CommitteeStatus status, Long createdBy) {
        return CommitteeEntity.builder().id(COMMITTEE_ID).organizationId(ORG_ID).name("委員会")
                .status(status).visibilityToOrg(visibility).createdBy(createdBy).build();
    }

    private void committeeRole(CommitteeRole role) {
        given(committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, USER_ID))
                .willReturn(Optional.of(member(role)));
    }

    private static CommitteeMemberEntity member(CommitteeRole role) {
        return CommitteeMemberEntity.builder()
                .committeeId(COMMITTEE_ID)
                .userId(USER_ID)
                .role(role)
                .joinedAt(LocalDateTime.now())
                .build();
    }

    private static CommitteeInvitationEntity invitation(Long committeeId, Long inviteeUserId) {
        return CommitteeInvitationEntity.builder()
                .committeeId(committeeId)
                .inviteeUserId(inviteeUserId)
                .invitedBy(OTHER_USER_ID)
                .inviteTokenHash("token-hash")
                .expiresAt(LocalDateTime.now().plusDays(1))
                .build();
    }
}
