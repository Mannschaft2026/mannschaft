package com.mannschaft.app.committee;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.activity.repository.ActivityResultRepository;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.committee.controller.CommitteeController;
import com.mannschaft.app.committee.controller.CommitteeDistributionController;
import com.mannschaft.app.committee.controller.CommitteeInvitationController;
import com.mannschaft.app.committee.controller.CommitteeMinutesController;
import com.mannschaft.app.committee.dto.CommitteeDistributeRequest;
import com.mannschaft.app.committee.dto.InviteByTokenRequest;
import com.mannschaft.app.committee.dto.UpdateMemberRoleRequest;
import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.entity.CommitteeInvitationEntity;
import com.mannschaft.app.committee.entity.CommitteeMemberEntity;
import com.mannschaft.app.committee.entity.CommitteeRole;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.entity.CommitteeVisibility;
import com.mannschaft.app.committee.entity.ConfirmationMode;
import com.mannschaft.app.committee.error.CommitteeErrorCode;
import com.mannschaft.app.committee.repository.CommitteeDistributionLogRepository;
import com.mannschaft.app.committee.repository.CommitteeInvitationRepository;
import com.mannschaft.app.committee.repository.CommitteeMemberRepository;
import com.mannschaft.app.committee.repository.CommitteeRepository;
import com.mannschaft.app.committee.service.CommitteeAccessGuard;
import com.mannschaft.app.committee.service.CommitteeDistributionService;
import com.mannschaft.app.committee.service.CommitteeInvitationService;
import com.mannschaft.app.committee.service.CommitteeInviteeNameResolver;
import com.mannschaft.app.committee.service.CommitteeMinutesService;
import com.mannschaft.app.committee.service.CommitteeService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationService;
import com.mannschaft.app.social.announcement.AnnouncementFeedService;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 委員会の存在オラクル封じ: 不可視ターゲットへの要求で行ロック・副作用を起こさないこと（CMP-261125-2349 AC X5）。
 *
 * <p>判定（可視性・委員会メンバーであるか）は {@code findByIdForUpdate}・{@link UserRowLockService} による行ロック、
 * お知らせ・確認通知の生成、伝達ログ・招集状・メンバー行・活動記録の保存より<b>前</b>に置く。
 * 不可視の要求でロックを取ると、ロック待ちの時間差が実在の答えになり、他人の正当な操作も詰まらせる。</p>
 *
 * <p>主体: 他テナント（組織 A に在籍せず、委員会のメンバーでもなく、ADMIN でもない）と、
 * 組織 A の一般メンバーで委員会の非メンバー（NAME_ONLY で委員会は可視だが書込は 404）。</p>
 *
 * <p>本テストは実物の Controller・{@link CommitteeAccessGuard}・業務サービスを、その下のリポジトリと
 * {@link AccessControlService} をモックにして組み立て、Controller メソッドを直接呼ぶ。
 * 判定（{@code requireVisible} / {@code requireWritable} / {@code requireInvitationCanceller}）は組織の在籍・ロール
 * （他ドメイン）を読むため、D-3T により業務サービスの {@code @Transactional} の中には置けない。Controller が tx の外で、
 * ロック・通知・保存を伴うサービス呼び出しより前に通す。したがって本テストは、Controller 経由の呼び出しで
 * ロック・副作用が起きないことを固定する（Controller がゲートを通さなくなれば、ここが赤になる）。
 * 実装で判定部品の依存が増えた場合は、ここでの組み立てを合わせて更新すること（期待値は変えない）。</p>
 *
 * <p>監査ログ・レート制限カウンタは現時点で委員会ドメインに存在しないため対象外（足すときは本テストに追加する）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("委員会の存在オラクル封じ X5: 不可視ターゲットでロック・副作用なし")
class CommitteeExistenceOracleLockOrderTest {

    private static final Long ORG_ID = 10L;
    private static final Long COMMITTEE_ID = 100L;
    private static final Long INVITATION_ID = 300L;
    private static final Long RECORD_ID = 400L;
    private static final Long CHAIR_ID = 1_001L;
    private static final Long TARGET_MEMBER_ID = 1_002L;
    private static final Long INVITEE_ID = 1_003L;
    /** 他テナント。 */
    private static final Long OUTSIDER_ID = 9_001L;
    /** 組織 A の一般メンバーで委員会の非メンバー。 */
    private static final Long ORG_NON_MEMBER_ID = 9_002L;
    /** 委員会の現役委員のまま組織 A を離れた者（残存所属。PR #4424）。 */
    private static final Long RESIDUAL_ID = 9_003L;
    /** SYSTEM_ADMIN（組織に所属しない。戦役Z により他テナントと同じ扱い）。 */
    private static final Long SYSTEM_ADMIN_ID = 9_004L;
    /** 組織 A の一般メンバーで、HIDDEN の委員会 H の非委員。 */
    private static final Long HIDDEN_NON_MEMBER_ID = 9_005L;
    private static final Long HIDDEN_COMMITTEE_ID = 101L;
    private static final String TOKEN = "valid-token-of-invitee";

    @Mock private CommitteeRepository committeeRepository;
    @Mock private CommitteeMemberRepository committeeMemberRepository;
    @Mock private CommitteeInvitationRepository committeeInvitationRepository;
    @Mock private CommitteeDistributionLogRepository distributionLogRepository;
    @Mock private ActivityResultRepository activityResultRepository;
    @Mock private AccessControlService accessControlService;
    @Mock private UserRowLockService userRowLockService;
    @Mock private AnnouncementFeedService announcementFeedService;
    @Mock private ConfirmableNotificationService confirmableNotificationService;

    /** 招集トークンは平文を保存せずハッシュで照合する（#4878）。 */
    private final SecretTokenVault vault = new SecretTokenVault();

    @Mock private NameResolverService nameResolverService;
    /** 運営アカウントの判定は本物の Policy に user_roles のモック（未設定は「運営でない」）を差して通す。 */
    @Mock private com.mannschaft.app.role.repository.UserRoleRepository userRoleRepository;

    private CommitteeController committeeController;
    private CommitteeInvitationController invitationController;
    private CommitteeDistributionController distributionController;
    private CommitteeMinutesController minutesController;

    @BeforeEach
    void setUp() {
        CommitteeAccessGuard guard = new CommitteeAccessGuard(committeeMemberRepository, committeeRepository,
                committeeInvitationRepository, accessControlService,
                new ScopeContentAccessGate(accessControlService, mock(MembersOnlyTeamQuery.class)));
        com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy affiliationPolicy =
                new com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy(userRoleRepository);
        CommitteeService committeeService = new CommitteeService(committeeRepository, committeeMemberRepository,
                accessControlService, userRowLockService, guard, affiliationPolicy);
        CommitteeInvitationService invitationService = new CommitteeInvitationService(committeeRepository,
                committeeMemberRepository, committeeInvitationRepository, accessControlService, userRowLockService,
                vault, guard);
        CommitteeDistributionService distributionService = new CommitteeDistributionService(committeeRepository,
                committeeMemberRepository, distributionLogRepository, guard, new ObjectMapper(),
                announcementFeedService, confirmableNotificationService);
        CommitteeMinutesService minutesService = new CommitteeMinutesService(committeeRepository,
                activityResultRepository, new ObjectMapper(), guard);
        committeeController = new CommitteeController(committeeService, guard, nameResolverService);
        invitationController = new CommitteeInvitationController(invitationService, affiliationPolicy, guard,
                nameResolverService,
                new CommitteeInviteeNameResolver(committeeRepository, accessControlService, nameResolverService));
        distributionController = new CommitteeDistributionController(distributionService, guard, new ObjectMapper());
        minutesController = new CommitteeMinutesController(minutesService, guard);

        CommitteeEntity committee = CommitteeEntity.builder()
                .organizationId(ORG_ID)
                .name("委員会")
                .status(CommitteeStatus.ACTIVE)
                .visibilityToOrg(CommitteeVisibility.NAME_ONLY)
                .createdBy(CHAIR_ID)
                .build();
        ReflectionTestUtils.setField(committee, "id", COMMITTEE_ID);
        given(committeeRepository.findById(COMMITTEE_ID)).willReturn(Optional.of(committee));
        given(committeeRepository.findByIdForUpdate(COMMITTEE_ID)).willReturn(Optional.of(committee));

        CommitteeEntity hidden = CommitteeEntity.builder()
                .organizationId(ORG_ID)
                .name("非公開の委員会")
                .status(CommitteeStatus.ACTIVE)
                .visibilityToOrg(CommitteeVisibility.HIDDEN)
                .createdBy(CHAIR_ID)
                .build();
        ReflectionTestUtils.setField(hidden, "id", HIDDEN_COMMITTEE_ID);
        given(committeeRepository.findById(HIDDEN_COMMITTEE_ID)).willReturn(Optional.of(hidden));
        given(committeeRepository.findByIdForUpdate(HIDDEN_COMMITTEE_ID)).willReturn(Optional.of(hidden));

        CommitteeMemberEntity chair = member(CHAIR_ID, CommitteeRole.CHAIR);
        CommitteeMemberEntity target = member(TARGET_MEMBER_ID, CommitteeRole.MEMBER);
        given(committeeMemberRepository.findByCommitteeIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(COMMITTEE_ID))
                .willReturn(List.of(chair, target));
        given(committeeMemberRepository.findByCommitteeIdAndLeftAtIsNull(COMMITTEE_ID))
                .willReturn(List.of(chair, target));
        given(committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, CHAIR_ID))
                .willReturn(Optional.of(chair));
        given(committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, TARGET_MEMBER_ID))
                .willReturn(Optional.of(target));
        given(committeeMemberRepository.existsByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, CHAIR_ID))
                .willReturn(true);
        given(committeeMemberRepository.existsByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, TARGET_MEMBER_ID))
                .willReturn(true);

        // 組織 A: ORG_NON_MEMBER は在籍、OUTSIDER は非在籍。どちらも ADMIN・SYSTEM_ADMIN ではない。
        given(accessControlService.isMember(ORG_NON_MEMBER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);
        given(accessControlService.isMember(OUTSIDER_ID, ORG_ID, "ORGANIZATION")).willReturn(false);
        given(accessControlService.isMember(HIDDEN_NON_MEMBER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);
        // 残存所属: 委員会の現役委員だが組織に在籍しない。SYSTEM_ADMIN: 組織に所属せず、短絡も置かない。
        given(accessControlService.isMember(RESIDUAL_ID, ORG_ID, "ORGANIZATION")).willReturn(false);
        given(accessControlService.isSystemAdmin(SYSTEM_ADMIN_ID)).willReturn(true);
        CommitteeMemberEntity residual = member(RESIDUAL_ID, CommitteeRole.CHAIR);
        given(committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(COMMITTEE_ID, RESIDUAL_ID))
                .willReturn(Optional.of(residual));
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(accessControlService).checkMembership(OUTSIDER_ID, ORG_ID, "ORGANIZATION");

        CommitteeInvitationEntity invitation = CommitteeInvitationEntity.builder()
                .committeeId(COMMITTEE_ID)
                .inviteeUserId(INVITEE_ID)
                .proposedRole(CommitteeRole.MEMBER)
                .inviteTokenHash(vault.hash(TOKEN))
                .invitedBy(CHAIR_ID)
                .expiresAt(LocalDateTime.now().plusDays(7))
                .build();
        ReflectionTestUtils.setField(invitation, "id", INVITATION_ID);
        given(committeeInvitationRepository.findById(INVITATION_ID)).willReturn(Optional.of(invitation));
        given(committeeInvitationRepository.findByInviteTokenHash(vault.hash(TOKEN))).willReturn(Optional.of(invitation));
        given(committeeInvitationRepository.findByIdForUpdate(INVITATION_ID)).willReturn(Optional.of(invitation));
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    /** Controller が読む現在の利用者を設定する（本番は JWT フィルタが設定する）。 */
    private static void loginAs(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private static UpdateMemberRoleRequest roleRequest(CommitteeRole role) {
        UpdateMemberRoleRequest request = new UpdateMemberRoleRequest();
        ReflectionTestUtils.setField(request, "role", role);
        return request;
    }

    private static InviteByTokenRequest tokenRequest(String token) {
        InviteByTokenRequest request = new InviteByTokenRequest();
        request.setInviteToken(token);
        return request;
    }

    @Nested
    @DisplayName("メンバー管理（FOR UPDATE を取る経路）")
    class MemberManagement {

        @Test
        @DisplayName("X5: 他テナントのロール変更は404で、委員会・メンバー行のロックも保存もしない")
        void X5_他テナントのロール変更はロックせず404() {
            loginAs(OUTSIDER_ID);
            assertNotFound(() -> committeeController.updateMemberRole(
                    COMMITTEE_ID, TARGET_MEMBER_ID, roleRequest(CommitteeRole.SECRETARY)),
                    CommitteeErrorCode.NOT_FOUND);
            assertNoCommitteeLockNorMemberWrite();
        }

        @Test
        @DisplayName("X5: 他テナントの解任は404で、ロックも保存もしない")
        void X5_他テナントの解任はロックせず404() {
            loginAs(OUTSIDER_ID);
            assertNotFound(() -> committeeController.removeMember(COMMITTEE_ID, TARGET_MEMBER_ID),
                    CommitteeErrorCode.NOT_FOUND);
            assertNoCommitteeLockNorMemberWrite();
        }

        @Test
        @DisplayName("X5: 他テナントの離脱は404で、ロックも保存もしない")
        void X5_他テナントの離脱はロックせず404() {
            loginAs(OUTSIDER_ID);
            assertNotFound(() -> committeeController.leaveCommittee(COMMITTEE_ID),
                    CommitteeErrorCode.NOT_FOUND);
            assertNoCommitteeLockNorMemberWrite();
        }

        @Test
        @DisplayName("X3/X5: 組織メンバーの非委員の解任は（委員会が可視でも）404で、ロックも保存もしない")
        void X3_X5_組織メンバー非委員の解任はロックせず404() {
            loginAs(ORG_NON_MEMBER_ID);
            assertNotFound(() -> committeeController.removeMember(COMMITTEE_ID, TARGET_MEMBER_ID),
                    CommitteeErrorCode.NOT_FOUND);
            assertNoCommitteeLockNorMemberWrite();
        }

        @Test
        @DisplayName("X3/X5: 組織メンバーの非委員の離脱は404で、ロックも保存もしない")
        void X3_X5_組織メンバー非委員の離脱はロックせず404() {
            loginAs(ORG_NON_MEMBER_ID);
            assertNotFound(() -> committeeController.leaveCommittee(COMMITTEE_ID),
                    CommitteeErrorCode.NOT_FOUND);
            assertNoCommitteeLockNorMemberWrite();
        }
    }

    @Nested
    @DisplayName("N4: 残存所属・SYSTEM_ADMIN・HIDDEN の非委員")
    class OtherSubjects {

        @Test
        @DisplayName("N4: 残存所属（現役委員のまま組織を離れた者）の解任はロックせず404")
        void N4_残存所属の解任はロックせず404() {
            loginAs(RESIDUAL_ID);
            assertNotFound(() -> committeeController.removeMember(COMMITTEE_ID, TARGET_MEMBER_ID),
                    CommitteeErrorCode.NOT_FOUND);
            assertNoCommitteeLockNorMemberWrite();
        }

        @Test
        @DisplayName("N4: 残存所属の離脱・ロール変更もロックせず404")
        void N4_残存所属の離脱とロール変更はロックせず404() {
            loginAs(RESIDUAL_ID);
            assertNotFound(() -> committeeController.leaveCommittee(COMMITTEE_ID), CommitteeErrorCode.NOT_FOUND);
            assertNotFound(() -> committeeController.updateMemberRole(
                    COMMITTEE_ID, TARGET_MEMBER_ID, roleRequest(CommitteeRole.SECRETARY)),
                    CommitteeErrorCode.NOT_FOUND);
            assertNoCommitteeLockNorMemberWrite();
        }

        @Test
        @DisplayName("N4: SYSTEM_ADMIN（組織非所属）の解任・離脱は短絡せず404で、ロックも保存もしない")
        void N4_SYSTEM_ADMINはロックせず404() {
            loginAs(SYSTEM_ADMIN_ID);
            assertNotFound(() -> committeeController.removeMember(COMMITTEE_ID, TARGET_MEMBER_ID),
                    CommitteeErrorCode.NOT_FOUND);
            assertNotFound(() -> committeeController.leaveCommittee(COMMITTEE_ID), CommitteeErrorCode.NOT_FOUND);
            assertNoCommitteeLockNorMemberWrite();
        }

        @Test
        @DisplayName("N4: HIDDEN の委員会の非委員（組織メンバー）の解任・離脱はロックせず404")
        void N4_HIDDEN委員会の非委員はロックせず404() {
            loginAs(HIDDEN_NON_MEMBER_ID);
            assertNotFound(() -> committeeController.removeMember(HIDDEN_COMMITTEE_ID, TARGET_MEMBER_ID),
                    CommitteeErrorCode.NOT_FOUND);
            assertNotFound(() -> committeeController.leaveCommittee(HIDDEN_COMMITTEE_ID),
                    CommitteeErrorCode.NOT_FOUND);
            assertNoCommitteeLockNorMemberWrite();
        }

        @Test
        @DisplayName("N4: 不可視・非存在の委員会への招集状送付は、運営アカウントが宛先でも404で、運営アカウント判定（user_roles）に触れない")
        void N4_招集状送付は認可が先で運営アカウント判定に触れない() {
            com.mannschaft.app.committee.dto.CommitteeInviteRequest request =
                    new com.mannschaft.app.committee.dto.CommitteeInviteRequest();
            request.setInviteeUserIds(List.of(INVITEE_ID, 9_999L));

            // 他テナント（不可視）
            loginAs(OUTSIDER_ID);
            assertNotFound(() -> invitationController.sendInvitations(COMMITTEE_ID, request),
                    CommitteeErrorCode.NOT_FOUND);
            // 組織の一般メンバーで HIDDEN の委員会の非委員（不可視）
            loginAs(HIDDEN_NON_MEMBER_ID);
            assertNotFound(() -> invitationController.sendInvitations(HIDDEN_COMMITTEE_ID, request),
                    CommitteeErrorCode.NOT_FOUND);
            // 非存在の委員会
            loginAs(CHAIR_ID);
            assertNotFound(() -> invitationController.sendInvitations(COMMITTEE_ID + 12_345, request),
                    CommitteeErrorCode.NOT_FOUND);

            verifyNoInteractions(userRoleRepository);
            verify(committeeInvitationRepository, never()).save(any());
        }

        @Test
        @DisplayName("N4: 残存所属の招集者（招集者本人）の取り下げは招集状不在と同じ404で、保存しない")
        void N4_残存所属の招集者の取り下げは404() {
            CommitteeInvitationEntity own = CommitteeInvitationEntity.builder()
                    .committeeId(COMMITTEE_ID)
                    .inviteeUserId(INVITEE_ID)
                    .proposedRole(CommitteeRole.MEMBER)
                    .inviteTokenHash(vault.hash("residual-token"))
                    .invitedBy(RESIDUAL_ID)
                    .expiresAt(LocalDateTime.now().plusDays(7))
                    .build();
            ReflectionTestUtils.setField(own, "id", INVITATION_ID + 1);
            given(committeeInvitationRepository.findById(INVITATION_ID + 1)).willReturn(Optional.of(own));

            loginAs(RESIDUAL_ID);
            assertNotFound(() -> invitationController.cancelInvitation(INVITATION_ID + 1),
                    CommitteeErrorCode.INVITATION_NOT_FOUND);
            verify(committeeInvitationRepository, never()).findByIdForUpdate(anyLong());
            verify(committeeInvitationRepository, never()).save(any());
        }
    }

    @Nested
    @DisplayName("招集状（トークン・招集状 ID）")
    class Invitations {

        @Test
        @DisplayName("X5/X7: 宛先でない利用者の受諾は無効トークンと同じ応答で、利用者行・委員会・招集状のロックを取らない")
        void X5_X7_宛先でない利用者の受諾はロックせず無効トークン() {
            loginAs(OUTSIDER_ID);
            assertNotFound(() -> invitationController.acceptInvitation(tokenRequest(TOKEN)),
                    CommitteeErrorCode.INVITATION_TOKEN_INVALID);
            verifyNoInteractions(userRowLockService);
            verify(committeeRepository, never()).findByIdForUpdate(anyLong());
            verify(committeeInvitationRepository, never()).findByIdForUpdate(anyLong());
            verify(committeeInvitationRepository, never()).save(any());
            verify(committeeMemberRepository, never()).save(any());
        }

        @Test
        @DisplayName("X5/X7: 宛先でない利用者の辞退は無効トークンと同じ応答で、招集状を保存しない")
        void X5_X7_宛先でない利用者の辞退は無効トークン() {
            loginAs(ORG_NON_MEMBER_ID);
            assertNotFound(() -> invitationController.declineInvitation(tokenRequest(TOKEN)),
                    CommitteeErrorCode.INVITATION_TOKEN_INVALID);
            verify(committeeInvitationRepository, never()).findByIdForUpdate(anyLong());
            verify(committeeInvitationRepository, never()).save(any());
        }

        @Test
        @DisplayName("X5/X6: 他テナントの招集状取り下げは招集状不在と同じ404で、招集状を保存しない")
        void X5_X6_他テナントの取り下げは不在と同じ404() {
            loginAs(OUTSIDER_ID);
            assertNotFound(() -> invitationController.cancelInvitation(INVITATION_ID),
                    CommitteeErrorCode.INVITATION_NOT_FOUND);
            verify(committeeInvitationRepository, never()).findByIdForUpdate(anyLong());
            verify(committeeInvitationRepository, never()).save(any());
        }
    }

    @Nested
    @DisplayName("伝達・議事録（通知・お知らせ生成を伴う経路）")
    class SideEffects {

        @Test
        @DisplayName("X5: 他テナントの伝達実行は404で、お知らせ・確認通知を生成せず伝達ログも保存しない")
        void X5_他テナントの伝達実行は通知を出さず404() {
            CommitteeDistributeRequest request = new CommitteeDistributeRequest();
            ReflectionTestUtils.setField(request, "contentType", "CUSTOM_MESSAGE");
            ReflectionTestUtils.setField(request, "customTitle", "伝達");
            ReflectionTestUtils.setField(request, "customBody", "本文");
            ReflectionTestUtils.setField(request, "announcementEnabled", true);
            ReflectionTestUtils.setField(request, "confirmationMode", ConfirmationMode.REQUIRED);

            loginAs(OUTSIDER_ID);
            assertNotFound(() -> distributionController.distribute(COMMITTEE_ID, request),
                    CommitteeErrorCode.NOT_FOUND);
            verifyNoInteractions(announcementFeedService, confirmableNotificationService);
            verify(distributionLogRepository, never()).save(any());
        }

        @Test
        @DisplayName("X3/X5: 組織メンバーの非委員の議事録確定は404で、活動記録を読まず保存もしない")
        void X3_X5_組織メンバー非委員の議事録確定は404() {
            loginAs(ORG_NON_MEMBER_ID);
            assertNotFound(() -> minutesController.confirmMinutes(COMMITTEE_ID, RECORD_ID),
                    CommitteeErrorCode.NOT_FOUND);
            verifyNoInteractions(activityResultRepository);
        }
    }

    // ─────────────────────────────────────────────
    // ヘルパー
    // ─────────────────────────────────────────────

    private void assertNotFound(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .as("不可視ターゲットは不在と同じコードで拒否する")
                        .isEqualTo(expected));
    }

    private void assertNoCommitteeLockNorMemberWrite() {
        verify(committeeRepository, never()).findByIdForUpdate(anyLong());
        verify(committeeMemberRepository, never()).findByCommitteeIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(anyLong());
        verify(committeeMemberRepository, never()).save(any());
    }

    private static CommitteeMemberEntity member(Long userId, CommitteeRole role) {
        return CommitteeMemberEntity.builder()
                .committeeId(COMMITTEE_ID)
                .userId(userId)
                .role(role)
                .joinedAt(LocalDateTime.now())
                .build();
    }
}
