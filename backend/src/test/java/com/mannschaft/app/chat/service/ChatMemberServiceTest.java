package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.ChatErrorCode;
import com.mannschaft.app.chat.ChatMapper;
import com.mannschaft.app.chat.dto.AddMemberRequest;
import com.mannschaft.app.chat.dto.ChangeRoleRequest;
import com.mannschaft.app.chat.dto.ChannelSettingsRequest;
import com.mannschaft.app.chat.dto.MemberResponse;
import com.mannschaft.app.chat.dto.UpdateMyChannelSettingsRequest;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.service.MembershipService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link ChatMemberService} の単体テスト。
 * メンバー追加・除外・ロール変更・個人設定・既読処理を検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChatMemberService 単体テスト")
class ChatMemberServiceTest {

    @Mock
    private ChatChannelMemberRepository memberRepository;

    @Mock
    private ChatChannelService channelService;

    @Mock
    private ChatMapper chatMapper;

    @Mock
    private ChatChannelEventPublisher eventPublisher;

    @Mock
    private MembershipService membershipService;

    // 認可（OWNER / ADMIN・自己参加の可否・存在秘匿）は tx の外の ChatChannelFacade が担う（CMP-261105-1507）。
    // 本テストは認可を通過した後の tx 本体のドメインロジックを検証し、認可の配線は ChatChannelFacadeTest、
    // 可否そのものは ChatChannelAccessGuardTest が検証する。

    @InjectMocks
    private ChatMemberService chatMemberService;

    private static final Long CHANNEL_ID = 1L;
    /** 認可根治 Wave6: 公開チャンネル自己参加のスコープ所属検証で使うチームID。 */
    private static final Long JOIN_TEAM_ID = 10L;
    private static final Long USER_ID = 100L;
    private static final Long TARGET_USER_ID = 200L;

    private ChatChannelMemberEntity createMember(ChannelMemberRole role) {
        return ChatChannelMemberEntity.builder()
                .channelId(CHANNEL_ID)
                .userId(USER_ID)
                .role(role)
                .build();
    }

    // ========================================
    // joinChannel
    // ========================================
    @Nested
    @DisplayName("joinChannel")
    class JoinChannel {

        @Test
        @DisplayName("正常系: チャンネルに参加できる")
        void チャンネルに参加できる() {
            // given
            // 公開チャンネルの自己参加は、事前判定（Facade）の後に tx 本体が行ロックつきでチーム在籍を再確認する。
            ChatChannelEntity channel = ChatChannelEntity.builder()
                    .channelType(ChannelType.TEAM_PUBLIC).teamId(JOIN_TEAM_ID).name("test").build();
            ChatChannelMemberEntity saved = createMember(ChannelMemberRole.MEMBER);
            MemberResponse expected = new MemberResponse(1L, CHANNEL_ID, USER_ID, "MEMBER",
                    0, null, false, false, null, null);

            given(channelService.findChannelOrThrow(CHANNEL_ID)).willReturn(channel);
            given(membershipService.isActiveMemberForUpdate(USER_ID, ScopeType.TEAM, JOIN_TEAM_ID))
                    .willReturn(true);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(false);
            given(memberRepository.save(any(ChatChannelMemberEntity.class))).willReturn(saved);
            given(chatMapper.toMemberResponse(any(ChatChannelMemberEntity.class), anyInt())).willReturn(expected);

            // when
            MemberResponse result = chatMemberService.joinChannel(CHANNEL_ID, USER_ID);

            // then
            assertThat(result).isEqualTo(expected);
        }

        @Test
        @DisplayName("異常系: 既にメンバーの場合はエラー")
        void 既にメンバーの場合はエラー() {
            // given
            ChatChannelEntity channel = ChatChannelEntity.builder()
                    .channelType(ChannelType.TEAM_PUBLIC).teamId(JOIN_TEAM_ID).name("test").build();
            given(channelService.findChannelOrThrow(CHANNEL_ID)).willReturn(channel);
            given(membershipService.isActiveMemberForUpdate(USER_ID, ScopeType.TEAM, JOIN_TEAM_ID))
                    .willReturn(true);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(true);

            // when & then
            assertThatThrownBy(() -> chatMemberService.joinChannel(CHANNEL_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ChatErrorCode.ALREADY_MEMBER));
        }

        @Test
        @DisplayName("異常系: 事前判定の後に離脱した利用者は、行ロックつきの再確認で COMMON_002（参加させない）")
        void 行ロックつき再確認でスコープ非在籍なら参加させない() {
            // given: 事前判定（Facade）は通ったが、同じ tx の行ロックつき再確認ではチームを離脱済み
            ChatChannelEntity channel = ChatChannelEntity.builder()
                    .channelType(ChannelType.TEAM_PUBLIC).teamId(JOIN_TEAM_ID).name("test").build();
            given(channelService.findChannelOrThrow(CHANNEL_ID)).willReturn(channel);
            given(membershipService.isActiveMemberForUpdate(USER_ID, ScopeType.TEAM, JOIN_TEAM_ID))
                    .willReturn(false);

            // when & then: 事前判定を通った利用者なのでチャンネルの存在は既に知り得る（COMMON_002 は実在を漏らさない）
            assertThatThrownBy(() -> chatMemberService.joinChannel(CHANNEL_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            verify(memberRepository, never()).save(any(ChatChannelMemberEntity.class));
        }

        @Test
        @DisplayName("境界: 村ロビー等メンバーシップで判定しない種別はスコープ在籍を再確認しない")
        void 村ロビーはスコープ在籍を再確認しない() {
            ChatChannelEntity lobby = ChatChannelEntity.builder()
                    .channelType(ChannelType.VILLAGE_LOBBY).name("lobby").build();
            given(channelService.findChannelOrThrow(CHANNEL_ID)).willReturn(lobby);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(false);
            given(memberRepository.save(any(ChatChannelMemberEntity.class)))
                    .willReturn(createMember(ChannelMemberRole.MEMBER));

            chatMemberService.joinChannel(CHANNEL_ID, USER_ID);

            verify(membershipService, never()).isActiveMemberForUpdate(any(), any(), any());
        }
    }

    // ========================================
    // removeMember
    // ========================================
    @Nested
    @DisplayName("removeMember")
    class RemoveMember {

        @Test
        @DisplayName("正常系: メンバーを除外できる")
        void メンバーを除外できる() {
            // given
            ChatChannelMemberEntity member = createMember(ChannelMemberRole.MEMBER);
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member));

            // when
            chatMemberService.removeMember(CHANNEL_ID, USER_ID, USER_ID);

            // then
            verify(memberRepository).deleteByChannelIdAndUserId(CHANNEL_ID, USER_ID);
            // F04.2.1 §3.10.1: kick イベントが発出されることを検証
            verify(eventPublisher).publishMemberKicked(CHANNEL_ID, USER_ID);
        }

        @Test
        @DisplayName("異常系: オーナーは退出不可")
        void オーナーは退出不可() {
            // given
            ChatChannelMemberEntity member = createMember(ChannelMemberRole.OWNER);
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member));

            // when & then
            assertThatThrownBy(() -> chatMemberService.removeMember(CHANNEL_ID, USER_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ChatErrorCode.OWNER_CANNOT_LEAVE));
        }

        @Test
        @DisplayName("異常系: メンバーが見つからない場合はエラー")
        void メンバーが見つからない場合はエラー() {
            // given
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> chatMemberService.removeMember(CHANNEL_ID, USER_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ChatErrorCode.MEMBER_NOT_FOUND));
        }
    }

    // ========================================
    // changeRole（認可根治 Wave 1 束2: 操作者OWNER/ADMIN検証）
    // ========================================
    @Nested
    @DisplayName("changeRole")
    class ChangeRole {

        @Test
        @DisplayName("正常系: 管理権限を満たす操作者は他メンバーのロールを変更できる")
        void 管理権限のある操作者はロールを変更できる() {
            // given
            ChatChannelMemberEntity member = createMember(ChannelMemberRole.MEMBER);
            ChangeRoleRequest req = new ChangeRoleRequest("ADMIN");
            MemberResponse expected = new MemberResponse(1L, CHANNEL_ID, TARGET_USER_ID, "ADMIN",
                    0, null, false, false, null, null);

            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, TARGET_USER_ID))
                    .willReturn(Optional.of(member));
            given(memberRepository.save(any(ChatChannelMemberEntity.class))).willReturn(member);
            given(chatMapper.toMemberResponse(any(ChatChannelMemberEntity.class), anyInt())).willReturn(expected);

            // when
            MemberResponse result = chatMemberService.changeRole(CHANNEL_ID, TARGET_USER_ID, req, USER_ID);

            // then
            assertThat(result.getRole()).isEqualTo("ADMIN");
        }

    }

    // ========================================
    // updateSettings
    // ========================================
    @Nested
    @DisplayName("updateSettings")
    class UpdateSettings {

        @Test
        @DisplayName("正常系: チャンネル個人設定を更新できる")
        void チャンネル個人設定を更新できる() {
            // given
            ChatChannelMemberEntity member = createMember(ChannelMemberRole.MEMBER);
            ChannelSettingsRequest req = new ChannelSettingsRequest(true, true, "仕事");
            MemberResponse expected = new MemberResponse(1L, CHANNEL_ID, USER_ID, "MEMBER",
                    0, null, true, true, "仕事", null);

            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member));
            given(memberRepository.save(any(ChatChannelMemberEntity.class))).willReturn(member);
            given(chatMapper.toMemberResponse(any(ChatChannelMemberEntity.class), anyInt())).willReturn(expected);

            // when
            MemberResponse result = chatMemberService.updateSettings(CHANNEL_ID, USER_ID, req);

            // then
            assertThat(result).isEqualTo(expected);
        }
    }

    // ========================================
    // updateMySettings (F04.2 Phase 11 第二陣 2-β)
    // ========================================
    @Nested
    @DisplayName("updateMySettings (Phase 11 2-β)")
    class UpdateMySettings {

        @Test
        @DisplayName("正常系: 自分のミュート・ピン・カテゴリを更新できる")
        void 自分の個人設定を更新できる() {
            // given
            ChatChannelMemberEntity member = createMember(ChannelMemberRole.MEMBER);
            UpdateMyChannelSettingsRequest req = new UpdateMyChannelSettingsRequest();
            req.setIsMuted(true);
            req.setIsPinned(true);
            req.setCategory("プロジェクト");
            MemberResponse expected = new MemberResponse(1L, CHANNEL_ID, USER_ID, "MEMBER",
                    0, null, true, true, "プロジェクト", null);

            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member));
            given(memberRepository.save(any(ChatChannelMemberEntity.class))).willReturn(member);
            given(chatMapper.toMemberResponse(any(ChatChannelMemberEntity.class), anyInt())).willReturn(expected);

            // when
            MemberResponse result = chatMemberService.updateMySettings(CHANNEL_ID, USER_ID, req);

            // then
            assertThat(result).isEqualTo(expected);
            assertThat(member.getIsMuted()).isTrue();
            assertThat(member.getIsPinned()).isTrue();
            assertThat(member.getCategory()).isEqualTo("プロジェクト");
        }

        @Test
        @DisplayName("正常系: 指定したフィールドのみ更新される（PATCH セマンティクス）")
        void 指定したフィールドのみ更新される() {
            // given
            ChatChannelMemberEntity member = createMember(ChannelMemberRole.MEMBER);
            // 元値: isPinned=true / category="既存"
            member.setPinned(true);
            member.updateCategory("既存カテゴリ");

            UpdateMyChannelSettingsRequest req = new UpdateMyChannelSettingsRequest();
            req.setIsMuted(true); // muted のみ指定

            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member));
            given(memberRepository.save(any(ChatChannelMemberEntity.class))).willReturn(member);
            given(chatMapper.toMemberResponse(any(ChatChannelMemberEntity.class), anyInt()))
                    .willReturn(new MemberResponse(1L, CHANNEL_ID, USER_ID, "MEMBER",
                            0, null, true, true, "既存カテゴリ", null));

            // when
            chatMemberService.updateMySettings(CHANNEL_ID, USER_ID, req);

            // then
            assertThat(member.getIsMuted()).isTrue();
            assertThat(member.getIsPinned()).isTrue(); // 既存値が温存される
            assertThat(member.getCategory()).isEqualTo("既存カテゴリ");
        }

        @Test
        @DisplayName("異常系: 自分がチャンネルメンバーでない場合は MEMBER_NOT_FOUND")
        void メンバーでない場合は例外() {
            // given
            UpdateMyChannelSettingsRequest req = new UpdateMyChannelSettingsRequest();
            req.setIsMuted(true);
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.empty());

            // when & then
            assertThatThrownBy(() -> chatMemberService.updateMySettings(CHANNEL_ID, USER_ID, req))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ChatErrorCode.MEMBER_NOT_FOUND));
        }
    }

    // ========================================
    // markAsRead
    // ========================================
    @Nested
    @DisplayName("markAsRead")
    class MarkAsRead {

        @Test
        @DisplayName("正常系: 既読処理ができる")
        void 既読処理ができる() {
            // given
            ChatChannelMemberEntity member = createMember(ChannelMemberRole.MEMBER);
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member));

            given(channelService.initialUnreadBoundary(CHANNEL_ID)).willReturn(null);

            // when
            chatMemberService.markAsRead(CHANNEL_ID, USER_ID);

            // then
            verify(memberRepository).markLegacyRead(eq(CHANNEL_ID), eq(USER_ID), any());
            verify(eventPublisher).publishUnreadInvalidated(CHANNEL_ID, USER_ID);
        }

        @Test
        @DisplayName("切替後の既読は現在の連番へ進め、旧countを更新しない")
        void 切替後の既読は連番境界を保存する() {
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(createMember(ChannelMemberRole.MEMBER)));
            given(channelService.initialUnreadBoundary(CHANNEL_ID)).willReturn(7L);

            chatMemberService.markAsRead(CHANNEL_ID, USER_ID);

            verify(memberRepository).markSequenceRead(eq(CHANNEL_ID), eq(USER_ID), eq(7L), any());
            verify(memberRepository, never()).markLegacyRead(any(), any(), any());
            verify(eventPublisher).publishUnreadInvalidated(CHANNEL_ID, USER_ID);
        }
    }

    // ========================================
    // addMembers
    // ========================================
    @Nested
    @DisplayName("addMembers")
    class AddMembers {

        @Test
        @DisplayName("正常系: 既存メンバーはスキップして新規メンバーのみ追加される")
        void 既存メンバーはスキップして新規メンバーのみ追加される() {
            // given
            Long newUser = 300L;
            Long existingUser = 400L;
            AddMemberRequest req = new AddMemberRequest(List.of(newUser, existingUser));
            ChatChannelEntity channel = ChatChannelEntity.builder()
                    .channelType(ChannelType.DM).name("test").build();

            given(channelService.findChannelOrThrow(CHANNEL_ID)).willReturn(channel);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, newUser)).willReturn(false);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, existingUser)).willReturn(true);
            given(memberRepository.save(any(ChatChannelMemberEntity.class)))
                    .willReturn(ChatChannelMemberEntity.builder().build());
            given(chatMapper.toMemberResponseList(any(), anyMap())).willReturn(List.of());

            // when
            chatMemberService.addMembers(CHANNEL_ID, USER_ID, req);

            // then
            verify(memberRepository).save(any(ChatChannelMemberEntity.class));
        }

        @Test
        @DisplayName("CMP-261124-0159: 追加対象の在籍行はリクエスト順ではなく、重複を除いて利用者 ID の昇順でロックする（チャンネル作成と同じ順序）")
        void 追加対象の在籍行を昇順でロックする() {
            ChatChannelEntity channel = ChatChannelEntity.builder()
                    .channelType(ChannelType.TEAM_PRIVATE).teamId(JOIN_TEAM_ID).name("昇順").build();
            given(channelService.findChannelOrThrow(CHANNEL_ID)).willReturn(channel);
            given(membershipService.isActiveMemberForUpdate(org.mockito.ArgumentMatchers.anyLong(),
                    org.mockito.ArgumentMatchers.eq(ScopeType.TEAM), org.mockito.ArgumentMatchers.eq(JOIN_TEAM_ID)))
                    .willReturn(true);
            given(memberRepository.existsByChannelIdAndUserId(org.mockito.ArgumentMatchers.eq(CHANNEL_ID),
                    org.mockito.ArgumentMatchers.anyLong())).willReturn(true);
            given(chatMapper.toMemberResponseList(any(), anyMap())).willReturn(List.of());

            chatMemberService.addMembers(CHANNEL_ID, USER_ID, new AddMemberRequest(List.of(500L, 300L, 500L, 400L)));

            org.mockito.InOrder order = org.mockito.Mockito.inOrder(membershipService);
            // 在籍行より先にチーム行を FOR SHARE で取る（非公開化と同じ teams → memberships の順。GUEST とサポーターの順の食い違いで循環待ちにしない）
            order.verify(membershipService).lockTeamRowBeforeMembershipCheck(JOIN_TEAM_ID);
            order.verify(membershipService).isActiveMemberForUpdate(300L, ScopeType.TEAM, JOIN_TEAM_ID);
            order.verify(membershipService).isActiveMemberForUpdate(400L, ScopeType.TEAM, JOIN_TEAM_ID);
            order.verify(membershipService).isActiveMemberForUpdate(500L, ScopeType.TEAM, JOIN_TEAM_ID);
            verify(membershipService, org.mockito.Mockito.times(1)).isActiveMemberForUpdate(500L, ScopeType.TEAM, JOIN_TEAM_ID);
        }

        @Test
        @DisplayName("TEAM channel に非在籍ユーザーは追加できない")
        void teamOutsiderIsRejected() {
            Long outsiderId = 300L;
            AddMemberRequest req = new AddMemberRequest(List.of(outsiderId));
            ChatChannelEntity channel = ChatChannelEntity.builder()
                    .channelType(ChannelType.TEAM_PRIVATE).teamId(JOIN_TEAM_ID).build();
            given(channelService.findChannelOrThrow(CHANNEL_ID)).willReturn(channel);
            given(membershipService.isActiveMemberForUpdate(outsiderId, ScopeType.TEAM, JOIN_TEAM_ID))
                    .willReturn(false);

            assertThatThrownBy(() -> chatMemberService.addMembers(CHANNEL_ID, USER_ID, req))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            verify(memberRepository, never()).save(any(ChatChannelMemberEntity.class));
        }

        @Test
        @DisplayName("ORG channel に非在籍ユーザーは追加できない")
        void organizationOutsiderIsRejected() {
            Long organizationId = 20L;
            Long outsiderId = 300L;
            AddMemberRequest req = new AddMemberRequest(List.of(outsiderId));
            ChatChannelEntity channel = ChatChannelEntity.builder()
                    .channelType(ChannelType.ORG_PRIVATE).organizationId(organizationId).build();
            given(channelService.findChannelOrThrow(CHANNEL_ID)).willReturn(channel);
            given(membershipService.isActiveMemberForUpdate(outsiderId, ScopeType.ORGANIZATION, organizationId))
                    .willReturn(false);

            assertThatThrownBy(() -> chatMemberService.addMembers(CHANNEL_ID, USER_ID, req))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            verify(memberRepository, never()).save(any(ChatChannelMemberEntity.class));
        }

        @Test
        @DisplayName("DM への追加ではスコープ在籍を確認しない")
        void dmAdditionDoesNotCheckScopeMembership() {
            Long inviteeId = 300L;
            AddMemberRequest req = new AddMemberRequest(List.of(inviteeId));
            ChatChannelEntity channel = ChatChannelEntity.builder().channelType(ChannelType.DM).build();
            given(channelService.findChannelOrThrow(CHANNEL_ID)).willReturn(channel);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, inviteeId)).willReturn(false);
            given(memberRepository.save(any(ChatChannelMemberEntity.class)))
                    .willReturn(ChatChannelMemberEntity.builder().build());
            given(chatMapper.toMemberResponseList(any(), anyMap())).willReturn(List.of());

            chatMemberService.addMembers(CHANNEL_ID, USER_ID, req);

            verify(membershipService, never()).isActiveMemberForUpdate(any(), any(), any());
            verify(memberRepository).save(any(ChatChannelMemberEntity.class));
        }
    }
}
