package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.ChatErrorCode;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.event.service.EventScopeAccessGuard;
import com.mannschaft.app.tournament.ContactSpaceKind;
import com.mannschaft.app.tournament.ContactSpaceScopeType;
import com.mannschaft.app.tournament.TournamentErrorCode;
import com.mannschaft.app.tournament.service.TournamentContactSpaceAccessGate;
import com.mannschaft.app.village.service.PostingIdentityService;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ChatChannelAccessGuard} の単体テスト。
 *
 * <p>チャットドメインの認可判定はすべて本クラスに集約されているため、
 * 「誰がこの操作をしてよいか」の可否そのものはここで検証する。
 * Facade（{@link ChatChannelFacade} / {@link ChatMessageFacade}）側のテストは、
 * 認可が tx 本体より先に走り、拒否されれば tx 本体に入らないこと（配線）を検証する役割分担とする。</p>
 *
 * <p>エンティティを受け取る判定はパッケージ内からだけ呼ぶ（Service API にエンティティを公開しない）ため、
 * 本テストは {@code chat.service} パッケージに置く。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChatChannelAccessGuard 単体テスト")
class ChatChannelAccessGuardTest {

    /** CMP-261124-0159: 共通の門（親チーム上限）。公開側のチームでは従来の所属判定と同じ。 */
    @org.mockito.Mock
    private com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;

    @org.junit.jupiter.api.BeforeEach
    void delegateScopeContentAccessGate() {
        com.mannschaft.app.support.test.ScopeContentAccessGateDelegation.delegateTo(scopeContentAccessGate, accessControlService);
    }

    @Mock
    private ChatChannelMemberRepository memberRepository;

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private ChatChannelRepository channelRepository;

    @Mock
    private TournamentContactSpaceAccessGate tournamentContactSpaceAccessGate;

    @Mock
    private EventScopeAccessGuard eventScopeAccessGuard;

    @Mock
    private PostingIdentityService postingIdentityService;

    @Mock

    private com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard scopeTypeGuard;


    @InjectMocks
    private ChatChannelAccessGuard guard;

    private static final Long CHANNEL_ID = 1L;
    private static final Long USER_ID = 100L;
    private static final Long OTHER_USER_ID = 200L;
    private static final Long TEAM_ID = 10L;
    private static final Long ORG_ID = 20L;

    private ChatChannelEntity channel(ChannelType type, Long teamId, Long organizationId) {
        ChatChannelEntity ch = ChatChannelEntity.builder()
                .channelType(type)
                .teamId(teamId)
                .organizationId(organizationId)
                .name("テストチャンネル")
                .build();
        ReflectionTestUtils.setField(ch, "id", CHANNEL_ID);
        return ch;
    }

    private ChatChannelMemberEntity member(ChannelMemberRole role) {
        return ChatChannelMemberEntity.builder()
                .channelId(CHANNEL_ID).userId(USER_ID).role(role).build();
    }

    /** {@link BusinessException} が指定のエラーコードで送出されることを表明する。 */
    private static void assertDenied(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode()).isEqualTo(expected));
    }

    // ========================================
    // requireChannelMembership（存在秘匿つき・CMP-261105-1507）
    // ========================================
    @Nested
    @DisplayName("requireChannelMembership — メンバーシップ管理種別のみメンバー行を要求し、拒否は存在秘匿つき")
    class RequireChannelMembership {

        @Test
        @DisplayName("正常系: メンバーシップ管理種別（TEAM_PUBLIC）でメンバー行があれば通過する")
        void メンバーなら通過する() {
            ChatChannelEntity ch = channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(true);

            assertThatCode(() -> guard.requireChannelMembership(ch, USER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("異常系: 公開チャンネルの同スコープ所属者（存在は既知）は CHANNEL_ACCESS_DENIED")
        void 公開チャンネルの同スコープ所属者は403() {
            ChatChannelEntity ch = channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(false);
            given(accessControlService.isMember(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

            assertDenied(() -> guard.requireChannelMembership(ch, USER_ID),
                    ChatErrorCode.CHANNEL_ACCESS_DENIED);
        }

        @Test
        @DisplayName("異常系: 他スコープの利用者は不在と同一の CHANNEL_NOT_FOUND")
        void 他スコープの利用者は不在と同一() {
            ChatChannelEntity ch = channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(false);

            assertDenied(() -> guard.requireChannelMembership(ch, USER_ID),
                    ChatErrorCode.CHANNEL_NOT_FOUND);
        }

        @Test
        @DisplayName("異常系: 非公開チャンネルは同チームの一般所属者にも秘匿（CHANNEL_NOT_FOUND）")
        void 非公開チャンネルは同チームの一般所属者にも秘匿() {
            ChatChannelEntity ch = channel(ChannelType.TEAM_PRIVATE, TEAM_ID, null);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(false);

            assertDenied(() -> guard.requireChannelMembership(ch, USER_ID),
                    ChatErrorCode.CHANNEL_NOT_FOUND);
            verify(accessControlService, never()).isMember(USER_ID, TEAM_ID, "TEAM");
        }

        @Test
        @DisplayName("異常系: DM の第三者は不在と同一の CHANNEL_NOT_FOUND（会話関係グラフの列挙を閉塞する）")
        void DMの第三者は不在と同一() {
            ChatChannelEntity dm = channel(ChannelType.DM, null, null);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, OTHER_USER_ID)).willReturn(false);

            assertDenied(() -> guard.requireChannelMembership(dm, OTHER_USER_ID),
                    ChatErrorCode.CHANNEL_NOT_FOUND);
        }

        @Test
        @DisplayName("異常系: userId が null なら CHANNEL_NOT_FOUND（メンバー照会せず fail-closed）")
        void userIdがnullなら拒否される() {
            ChatChannelEntity ch = channel(ChannelType.GROUP_DM, null, null);

            assertDenied(() -> guard.requireChannelMembership(ch, null),
                    ChatErrorCode.CHANNEL_NOT_FOUND);
            verifyNoInteractions(memberRepository);
        }

        @Test
        @DisplayName("異常系: 村ロビー非メンバーは不在と同一の CHANNEL_NOT_FOUND")
        void 村ロビー非メンバーは不在と同一() {
            ChatChannelEntity lobby = channel(ChannelType.VILLAGE_LOBBY, null, null);
            UUID villageId = UUID.randomUUID();
            ReflectionTestUtils.setField(lobby, "villageId", villageId);
            given(postingIdentityService.isUserVillageMember(villageId, USER_ID)).willReturn(false);

            assertDenied(() -> guard.requireChannelMembership(lobby, USER_ID), ChatErrorCode.CHANNEL_NOT_FOUND);
            verifyNoInteractions(memberRepository);
        }

        @Test
        @DisplayName("異常系: イベント非参加者は不在と同一の CHANNEL_NOT_FOUND")
        void イベント非参加者は不在と同一() {
            ChatChannelEntity event = channel(ChannelType.EVENT_CHAT, null, null);
            ReflectionTestUtils.setField(event, "sourceId", 77L);
            given(eventScopeAccessGuard.isEventScopeMember(USER_ID, 77L)).willReturn(false);

            assertDenied(() -> guard.requireChannelMembership(event, USER_ID), ChatErrorCode.CHANNEL_NOT_FOUND);
            verifyNoInteractions(memberRepository);
        }

        @Test
        @DisplayName("AC-10: 大会チャットは連絡スペースの閲覧ゲートに委ね、閲覧権なしは不在 CHANNEL_NOT_FOUND と同一")
        void 大会チャットは閲覧ゲートに委ねる() {
            ChatChannelEntity tournament = channel(ChannelType.TOURNAMENT_CHAT, null, null);
            ReflectionTestUtils.setField(tournament, "sourceId", 55L);
            given(tournamentContactSpaceAccessGate.canView(ContactSpaceScopeType.TOURNAMENT, 55L, ContactSpaceKind.CHAT,
                    USER_ID)).willReturn(false);

            assertDenied(() -> guard.requireChannelMembership(tournament, USER_ID), ChatErrorCode.CHANNEL_NOT_FOUND);
            verifyNoInteractions(memberRepository);
        }

        @Test
        @DisplayName("AC-10: 大会チャットの閲覧可（ゲート通過）は通過する。ディビジョンチャットも同様")
        void 大会チャットの閲覧可は通過する() {
            ChatChannelEntity division = channel(ChannelType.TOURNAMENT_DIVISION_CHAT, null, null);
            ReflectionTestUtils.setField(division, "sourceId", 56L);
            given(tournamentContactSpaceAccessGate.canView(ContactSpaceScopeType.TOURNAMENT_DIVISION, 56L,
                    ContactSpaceKind.CHAT, USER_ID)).willReturn(true);

            assertThatCode(() -> guard.requireChannelMembership(division, USER_ID)).doesNotThrowAnyException();
        }
    }

    // ========================================
    // requireMembershipRowOrConceal / isAwareOfChannel
    // ========================================
    @Nested
    @DisplayName("requireMembershipRowOrConceal — 種別を問わずメンバー行を要求し、不在コードは引数で決まる")
    class RequireMembershipRowOrConceal {

        @Test
        @DisplayName("正常系: メンバー行があれば通過する")
        void メンバーなら通過する() {
            ChatChannelEntity dm = channel(ChannelType.DM, null, null);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(true);

            assertThatCode(() -> guard.requireMembershipRowOrConceal(dm, USER_ID, ChatErrorCode.CHANNEL_NOT_FOUND))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("異常系: メッセージ ID 指定系では不在コードに MESSAGE_NOT_FOUND を使う")
        void 子リソースの不在コードを使う() {
            ChatChannelEntity dm = channel(ChannelType.DM, null, null);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(false);

            assertDenied(() -> guard.requireMembershipRowOrConceal(dm, USER_ID, ChatErrorCode.MESSAGE_NOT_FOUND),
                    ChatErrorCode.MESSAGE_NOT_FOUND);
        }

        @Test
        @DisplayName("境界: メンバーでない SYSTEM_ADMIN は部外者と同じく存在を知り得ない（CHANNEL_NOT_FOUND）")
        void SYSTEM_ADMINも存在を知り得ない() {
            ChatChannelEntity dm = channel(ChannelType.DM, null, null);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(false);

            assertDenied(() -> guard.requireMembershipRowOrConceal(dm, USER_ID, ChatErrorCode.CHANNEL_NOT_FOUND),
                    ChatErrorCode.CHANNEL_NOT_FOUND);
            verify(accessControlService, never()).isSystemAdmin(USER_ID);
        }

        @Test
        @DisplayName("境界: スコープ ADMIN は非公開チャンネルの存在も知り得るため 403")
        void スコープADMINは非公開チャンネルも知り得る() {
            ChatChannelEntity ch = channel(ChannelType.TEAM_PRIVATE, TEAM_ID, null);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(false);
            given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

            assertDenied(() -> guard.requireMembershipRowOrConceal(ch, USER_ID, ChatErrorCode.CHANNEL_NOT_FOUND),
                    ChatErrorCode.CHANNEL_ACCESS_DENIED);
        }
    }

    // ========================================
    // requireChannelManagerRole
    // ========================================
    @Nested
    @DisplayName("requireChannelManagerRole — OWNER / ADMIN を要求する")
    class RequireChannelManagerRole {

        @Test
        @DisplayName("正常系: OWNER は通過する")
        void OWNERは通過する() {
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member(ChannelMemberRole.OWNER)));

            assertThatCode(() -> guard.requireChannelManagerRole(
                    channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), USER_ID, ChatErrorCode.CHANNEL_ACCESS_DENIED))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("正常系: ADMIN も通過する")
        void ADMINは通過する() {
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member(ChannelMemberRole.ADMIN)));

            assertThatCode(() -> guard.requireChannelManagerRole(
                    channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), USER_ID, ChatErrorCode.CHANNEL_ACCESS_DENIED))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("異常系: 一般 MEMBER は拒否される（自己昇格・他人のロール変更を閉塞する）")
        void 一般MEMBERは拒否される() {
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member(ChannelMemberRole.MEMBER)));

            assertDenied(() -> guard.requireChannelManagerRole(
                            channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), USER_ID,
                            ChatErrorCode.CHANNEL_ACCESS_DENIED),
                    ChatErrorCode.CHANNEL_ACCESS_DENIED);
        }

        @Test
        @DisplayName("異常系: 存在を知り得ない非メンバーは不在と同一の CHANNEL_NOT_FOUND")
        void 非メンバーは不在と同一() {
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.empty());

            assertDenied(() -> guard.requireChannelManagerRole(
                            channel(ChannelType.DM, null, null), USER_ID, ChatErrorCode.CHANNEL_ACCESS_DENIED),
                    ChatErrorCode.CHANNEL_NOT_FOUND);
        }

        @Test
        @DisplayName("契約: 拒否時のエラーコードは引数で指定したものになる（経路ごとの API 契約に追随する）")
        void 拒否コードは引数で決まる() {
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member(ChannelMemberRole.MEMBER)));

            assertDenied(() -> guard.requireChannelManagerRole(
                            channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), USER_ID,
                            ChatErrorCode.CHANNEL_ICON_PERMISSION_DENIED),
                    ChatErrorCode.CHANNEL_ICON_PERMISSION_DENIED);
        }
    }

    // ========================================
    // requireChannelAdminAccess
    // ========================================
    @Nested
    @DisplayName("requireChannelAdminAccess — スコープ ADMIN 以上 / DM はチャンネル OWNER")
    class RequireChannelAdminAccess {

        @Test
        @DisplayName("異常系: 所属の無い SYSTEM_ADMIN は部外者と同じく CHANNEL_NOT_FOUND で、SYSTEM_ADMIN かどうかを見ない（CMP-261229-2358）")
        void 所属の無いSYSTEM_ADMINはCHANNEL_NOT_FOUND() {
            ChatChannelEntity ch = channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null);
            // SYSTEM_ADMIN である利用者（判定に使われないことを never で固定する）
            lenient().when(accessControlService.isSystemAdmin(USER_ID)).thenReturn(true);

            assertDenied(() -> guard.requireChannelAdminAccess(ch, USER_ID), ChatErrorCode.CHANNEL_NOT_FOUND);
            verify(accessControlService, never()).isSystemAdmin(any());
        }

        @Test
        @DisplayName("正常系: チームチャンネルは当該チームの ADMIN 以上なら通過する")
        void チームADMINは通過する() {
            ChatChannelEntity ch = channel(ChannelType.TEAM_PRIVATE, TEAM_ID, null);
            given(accessControlService.hasAdminOrPermissionInScope(USER_ID, TEAM_ID, "TEAM", "MANAGE_CHAT")).willReturn(true);

            assertThatCode(() -> guard.requireChannelAdminAccess(ch, USER_ID)).doesNotThrowAnyException();
            verifyNoInteractions(memberRepository);
        }

        @Test
        @DisplayName("異常系: 公開チャンネルの同チーム一般所属者（存在は既知）は COMMON_002")
        void 同チーム一般所属者はCOMMON_002() {
            ChatChannelEntity ch = channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(false);
            given(accessControlService.isMember(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

            assertDenied(() -> guard.requireChannelAdminAccess(ch, USER_ID), CommonErrorCode.COMMON_002);
        }

        @Test
        @DisplayName("異常系: 他チームの利用者は不在と同一の CHANNEL_NOT_FOUND")
        void 他チームの利用者は不在と同一() {
            ChatChannelEntity ch = channel(ChannelType.TEAM_PRIVATE, TEAM_ID, null);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(false);

            assertDenied(() -> guard.requireChannelAdminAccess(ch, USER_ID), ChatErrorCode.CHANNEL_NOT_FOUND);
        }

        @Test
        @DisplayName("正常系: 組織チャンネル（teamId 無し）は組織スコープの ADMIN 判定に委ねる")
        void 組織チャンネルは組織ADMIN判定に委譲する() {
            ChatChannelEntity ch = channel(ChannelType.ORG_PRIVATE, null, ORG_ID);
            given(accessControlService.hasAdminOrPermissionInScope(USER_ID, ORG_ID, "ORGANIZATION", "MANAGE_CHAT")).willReturn(true);

            assertThatCode(() -> guard.requireChannelAdminAccess(ch, USER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("正常系: DM はチャンネル OWNER のみ通過する")
        void DMはOWNERのみ通過する() {
            ChatChannelEntity dm = channel(ChannelType.DM, null, null);
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member(ChannelMemberRole.OWNER)));

            assertThatCode(() -> guard.requireChannelAdminAccess(dm, USER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("異常系: DM の一般 MEMBER は拒否される（他人の DM のグループ変換・削除を閉塞する）")
        void DMの一般MEMBERは拒否される() {
            ChatChannelEntity dm = channel(ChannelType.DM, null, null);
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member(ChannelMemberRole.MEMBER)));

            assertDenied(() -> guard.requireChannelAdminAccess(dm, USER_ID),
                    ChatErrorCode.CHANNEL_ACCESS_DENIED);
        }

        @Test
        @DisplayName("異常系: DM の ADMIN ロールでも拒否される（DM の管理操作は OWNER に限る）")
        void DMのADMINロールは拒否される() {
            ChatChannelEntity dm = channel(ChannelType.DM, null, null);
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member(ChannelMemberRole.ADMIN)));

            assertDenied(() -> guard.requireChannelAdminAccess(dm, USER_ID),
                    ChatErrorCode.CHANNEL_ACCESS_DENIED);
        }

        @Test
        @DisplayName("異常系: DM の非メンバーは不在と同一の CHANNEL_NOT_FOUND")
        void DMの非メンバーは不在と同一() {
            ChatChannelEntity dm = channel(ChannelType.DM, null, null);
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.empty());

            assertDenied(() -> guard.requireChannelAdminAccess(dm, USER_ID),
                    ChatErrorCode.CHANNEL_NOT_FOUND);
        }
    }

    // ========================================
    // requireMessageDeletable（F04.2 §5 メッセージ削除権限）
    // ========================================
    @Nested
    @DisplayName("requireMessageDeletable — 投稿者本人 / チャンネル OWNER・ADMIN / スコープ ADMIN")
    class RequireMessageDeletable {

        private ChatMessageEntity messageBy(Long senderId) {
            return ChatMessageEntity.builder()
                    .channelId(CHANNEL_ID).senderId(senderId).body("本文").build();
        }

        @Test
        @DisplayName("正常系: 投稿者本人は通過し、モデレーション削除ではない（false）")
        void 本人は通過する() {
            assertThat(guard.requireMessageDeletable(
                    channel(ChannelType.DM, null, null), messageBy(USER_ID), USER_ID)).isFalse();
            verifyNoInteractions(memberRepository);
        }

        @Test
        @DisplayName("正常系: チャンネル OWNER は他人の投稿を削除できる（true）")
        void チャンネルOWNERは削除できる() {
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member(ChannelMemberRole.OWNER)));

            assertThat(guard.requireMessageDeletable(
                    channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), messageBy(OTHER_USER_ID), USER_ID)).isTrue();
        }

        @Test
        @DisplayName("正常系: チーム ADMIN はチャンネル未参加でも削除できる")
        void チームADMINは削除できる() {
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(Optional.empty());
            given(accessControlService.hasAdminOrPermissionInScope(USER_ID, TEAM_ID, "TEAM", "MANAGE_CHAT")).willReturn(true);

            assertThat(guard.requireMessageDeletable(
                    channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), messageBy(OTHER_USER_ID), USER_ID)).isTrue();
        }

        @Test
        @DisplayName("異常系: MANAGE_CHAT を持たないチーム DEPUTY_ADMIN は他人の投稿を削除できない")
        void チームDEPUTY_ADMINは削除できない() {
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(Optional.empty());
            given(accessControlService.hasAdminOrPermissionInScope(USER_ID, TEAM_ID, "TEAM", "MANAGE_CHAT")).willReturn(false);
            // DEPUTY_ADMIN はスコープ管理者なので存在を知り得る（拒否は 403）
            given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

            assertDenied(() -> guard.requireMessageDeletable(
                            channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), messageBy(OTHER_USER_ID), USER_ID),
                    ChatErrorCode.MESSAGE_DELETE_DENIED);
            verify(accessControlService).hasAdminOrPermissionInScope(USER_ID, TEAM_ID, "TEAM", "MANAGE_CHAT");
        }

        @Test
        @DisplayName("正常系: MANAGE_CHAT を持つチーム DEPUTY_ADMIN は他人の投稿を削除できる")
        void MANAGE_CHAT保持者は削除できる() {
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(Optional.empty());
            given(accessControlService.hasAdminOrPermissionInScope(USER_ID, TEAM_ID, "TEAM", "MANAGE_CHAT"))
                    .willReturn(true);

            assertThat(guard.requireMessageDeletable(
                    channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), messageBy(OTHER_USER_ID), USER_ID)).isTrue();
        }

        @Test
        @DisplayName("異常系: チャンネルの一般 MEMBER は MESSAGE_DELETE_DENIED")
        void 一般MEMBERは拒否される() {
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID))
                    .willReturn(Optional.of(member(ChannelMemberRole.MEMBER)));
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(true);

            assertDenied(() -> guard.requireMessageDeletable(
                            channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), messageBy(OTHER_USER_ID), USER_ID),
                    ChatErrorCode.MESSAGE_DELETE_DENIED);
        }

        @Test
        @DisplayName("異常系: 所属の無い SYSTEM_ADMIN は他人の投稿を消せず MESSAGE_NOT_FOUND で、SYSTEM_ADMIN かどうかを見ない（CMP-261229-2358）")
        void 所属の無いSYSTEM_ADMINはMESSAGE_NOT_FOUND() {
            lenient().when(accessControlService.isSystemAdmin(USER_ID)).thenReturn(true);

            assertDenied(() -> guard.requireMessageDeletable(
                            channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), messageBy(OTHER_USER_ID), USER_ID),
                    ChatErrorCode.MESSAGE_NOT_FOUND);
            verify(accessControlService, never()).isSystemAdmin(any());
        }

        @Test
        @DisplayName("異常系: 他人の DM の第三者は不在と同一の MESSAGE_NOT_FOUND")
        void DMの第三者は不在と同一() {
            given(memberRepository.findByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(Optional.empty());

            assertDenied(() -> guard.requireMessageDeletable(
                            channel(ChannelType.DM, null, null), messageBy(OTHER_USER_ID), USER_ID),
                    ChatErrorCode.MESSAGE_NOT_FOUND);
        }
    }

    // ========================================
    // requireChannelCreationScope
    // ========================================
    @Nested
    @DisplayName("requireChannelCreationScope — 作成者のスコープ所属を要求する")
    class RequireChannelCreationScope {

        @Test
        @DisplayName("正常系: 公開チームチャンネルはチーム所属（checkMembership）を要求する")
        void 公開チームチャンネルは所属を要求する() {
            guard.requireChannelCreationScope(ChannelType.TEAM_PUBLIC, TEAM_ID, null, false, USER_ID);

            verify(accessControlService).checkMembership(USER_ID, TEAM_ID, "TEAM");
            verify(accessControlService, never()).checkAdminOrAbove(USER_ID, TEAM_ID, "TEAM");
        }

        @Test
        @DisplayName("正常系: isPrivate=true の公開種別はチーム ADMIN 以上を要求する")
        void 非公開指定はADMIN以上を要求する() {
            guard.requireChannelCreationScope(ChannelType.TEAM_PUBLIC, TEAM_ID, null, true, USER_ID);

            verify(accessControlService).checkAdminOrHasPermissionInScope(USER_ID, TEAM_ID, "TEAM", "MANAGE_CHAT");
            verify(accessControlService, never()).checkMembership(USER_ID, TEAM_ID, "TEAM");
        }

        @Test
        @DisplayName("正常系: TEAM_PRIVATE は isPrivate 指定によらずチーム ADMIN 以上を要求する")
        void 非公開種別はADMIN以上を要求する() {
            guard.requireChannelCreationScope(ChannelType.TEAM_PRIVATE, TEAM_ID, null, false, USER_ID);

            verify(accessControlService).checkAdminOrHasPermissionInScope(USER_ID, TEAM_ID, "TEAM", "MANAGE_CHAT");
        }

        @Test
        @DisplayName("正常系: 組織公開チャンネル（teamId 無し）は組織所属を要求する")
        void 組織公開チャンネルは組織所属を要求する() {
            guard.requireChannelCreationScope(ChannelType.ORG_PUBLIC, null, ORG_ID, false, USER_ID);

            verify(accessControlService).checkMembership(USER_ID, ORG_ID, "ORGANIZATION");
        }

        @Test
        @DisplayName("正常系: 組織非公開チャンネルは組織 ADMIN 以上を要求する")
        void 組織非公開チャンネルはADMIN以上を要求する() {
            guard.requireChannelCreationScope(ChannelType.ORG_PRIVATE, null, ORG_ID, false, USER_ID);

            verify(accessControlService).checkAdminOrHasPermissionInScope(USER_ID, ORG_ID, "ORGANIZATION", "MANAGE_CHAT");
        }

        @Test
        @DisplayName("境界: teamId と organizationId の双方がある場合はチームスコープを優先する")
        void 双方指定時はチームを優先する() {
            guard.requireChannelCreationScope(ChannelType.TEAM_PUBLIC, TEAM_ID, ORG_ID, false, USER_ID);

            verify(accessControlService).checkMembership(USER_ID, TEAM_ID, "TEAM");
            verify(accessControlService, never()).checkMembership(USER_ID, ORG_ID, "ORGANIZATION");
        }

        @Test
        @DisplayName("異常系: スコープ種別なのにスコープ識別子が無ければ CHANNEL_ACCESS_DENIED（fail-closed）")
        void スコープ識別子が無ければ拒否される() {
            assertDenied(() -> guard.requireChannelCreationScope(
                            ChannelType.TEAM_PUBLIC, null, null, false, USER_ID),
                    ChatErrorCode.CHANNEL_ACCESS_DENIED);
            verifyNoInteractions(accessControlService);
        }

        @Test
        @DisplayName("境界: スコープを持たない種別（DM）は対象外として素通しする")
        void DMは対象外として素通しする() {
            assertThatCode(() -> guard.requireChannelCreationScope(
                    ChannelType.DM, null, null, false, USER_ID)).doesNotThrowAnyException();
            verifyNoInteractions(accessControlService);
        }

        @Test
        @DisplayName("境界: GROUP_DM も対象外として素通しする")
        void GROUP_DMは対象外として素通しする() {
            assertThatCode(() -> guard.requireChannelCreationScope(
                    ChannelType.GROUP_DM, null, null, true, USER_ID)).doesNotThrowAnyException();
            verifyNoInteractions(accessControlService);
        }
    }

    // ========================================
    // checkChannelViewAccess / checkChannelPostAccess（種別ごとの正準判定・存在秘匿つき）
    // ========================================
    @Nested
    @DisplayName("checkChannelViewAccess — 種別ごとの正準判定へ委譲し、非該当は不在コードと同一")
    class CheckChannelViewAccess {

        private static final Long TOURNAMENT_ID = 777L;

        private ChatChannelEntity tournament() {
            ChatChannelEntity ch = ChatChannelEntity.builder()
                    .channelType(ChannelType.TOURNAMENT_CHAT).name("大会連絡").isPrivate(true)
                    .sourceType("TOURNAMENT").sourceId(TOURNAMENT_ID).build();
            ReflectionTestUtils.setField(ch, "id", CHANNEL_ID);
            return ch;
        }

        @Test
        @DisplayName("大会チャット: 閲覧可なら通過し、連絡スペースの閲覧判定へ CHAT 種別で委譲する")
        void 大会はゲートの閲覧判定へ委譲する() {
            given(tournamentContactSpaceAccessGate.canView(ContactSpaceScopeType.TOURNAMENT, TOURNAMENT_ID,
                    ContactSpaceKind.CHAT, USER_ID)).willReturn(true);
            assertThatCode(() -> guard.checkChannelViewAccess(tournament(), USER_ID, ChatErrorCode.CHANNEL_NOT_FOUND))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("大会チャット: 閲覧権限なしは渡された不在コード（メッセージ ID 指定なら CHAT_002）と同一")
        void 大会の閲覧不可は不在と同一() {
            given(tournamentContactSpaceAccessGate.canView(ContactSpaceScopeType.TOURNAMENT, TOURNAMENT_ID,
                    ContactSpaceKind.CHAT, USER_ID)).willReturn(false);

            assertDenied(() -> guard.checkChannelViewAccess(tournament(), USER_ID, ChatErrorCode.MESSAGE_NOT_FOUND),
                    ChatErrorCode.MESSAGE_NOT_FOUND);
        }

        @Test
        @DisplayName("村ロビー: 当該村の現役メンバーでなければ不在と同一")
        void 村ロビーの非メンバーは不在と同一() {
            UUID villageId = UUID.randomUUID();
            ChatChannelEntity lobby = channel(ChannelType.VILLAGE_LOBBY, null, null);
            ReflectionTestUtils.setField(lobby, "villageId", villageId);
            given(postingIdentityService.isUserVillageMember(villageId, USER_ID)).willReturn(false);

            assertDenied(() -> guard.checkChannelViewAccess(lobby, USER_ID, ChatErrorCode.CHANNEL_NOT_FOUND),
                    ChatErrorCode.CHANNEL_NOT_FOUND);
        }

        @Test
        @DisplayName("イベントチャット: イベントスコープのメンバーなら通過する")
        void イベントのメンバーは通過する() {
            ChatChannelEntity event = channel(ChannelType.EVENT_CHAT, null, null);
            ReflectionTestUtils.setField(event, "sourceId", 55L);
            given(eventScopeAccessGuard.isEventScopeMember(USER_ID, 55L)).willReturn(true);

            assertThatCode(() -> guard.checkChannelViewAccess(event, USER_ID, ChatErrorCode.CHANNEL_NOT_FOUND))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("メンバーシップ管理種別: 他スコープの利用者は不在と同一、公開チャンネルの同スコープ所属者は 403")
        void メンバーシップ管理種別は存在秘匿つき() {
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(false);
            assertDenied(() -> guard.checkChannelViewAccess(
                            channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), USER_ID, ChatErrorCode.CHANNEL_NOT_FOUND),
                    ChatErrorCode.CHANNEL_NOT_FOUND);

            given(accessControlService.isMember(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
            assertDenied(() -> guard.checkChannelViewAccess(
                            channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), USER_ID, ChatErrorCode.CHANNEL_NOT_FOUND),
                    ChatErrorCode.CHANNEL_ACCESS_DENIED);
        }

        @Test
        @DisplayName("投稿: 大会チャットで閲覧はできるが投稿できない利用者は大会の 403 をそのまま返す")
        void 大会の投稿不可で閲覧可なら403() {
            willThrow(new BusinessException(TournamentErrorCode.CONTACT_SPACE_POST_FORBIDDEN))
                    .given(tournamentContactSpaceAccessGate).requirePost(ContactSpaceScopeType.TOURNAMENT,
                            TOURNAMENT_ID, ContactSpaceKind.CHAT, USER_ID, ChatErrorCode.CHANNEL_NOT_FOUND);

            assertDenied(() -> guard.checkChannelPostAccess(tournament(), USER_ID, ChatErrorCode.CHANNEL_NOT_FOUND),
                    TournamentErrorCode.CONTACT_SPACE_POST_FORBIDDEN);
        }

        @Test
        @DisplayName("投稿: 大会チャットで閲覧もできない利用者は不在と同一")
        void 大会の閲覧も不可なら不在と同一() {
            willThrow(new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND))
                    .given(tournamentContactSpaceAccessGate).requirePost(ContactSpaceScopeType.TOURNAMENT,
                            TOURNAMENT_ID, ContactSpaceKind.CHAT, USER_ID, ChatErrorCode.MESSAGE_NOT_FOUND);

            assertDenied(() -> guard.checkChannelPostAccess(tournament(), USER_ID, ChatErrorCode.MESSAGE_NOT_FOUND),
                    ChatErrorCode.MESSAGE_NOT_FOUND);
        }

        @Test
        @DisplayName("ID 指定の投稿認可: チャンネルが不在なら CHAT_001（越境の拒否と同一）")
        void ID指定で不在ならCHAT_001() {
            given(channelRepository.findById(CHANNEL_ID)).willReturn(Optional.empty());

            assertDenied(() -> guard.requireChannelPostAccess(CHANNEL_ID, USER_ID), ChatErrorCode.CHANNEL_NOT_FOUND);
        }

        @Test
        @DisplayName("メッセージの所属チャンネルが不在（論理削除済み）なら、メッセージも不在として CHAT_002")
        void 所属チャンネル不在はメッセージ不在() {
            given(channelRepository.findById(CHANNEL_ID)).willReturn(Optional.empty());
            ChatMessageEntity message = ChatMessageEntity.builder()
                    .channelId(CHANNEL_ID).senderId(USER_ID).body("本文").build();

            assertDenied(() -> guard.channelOfMessage(message), ChatErrorCode.MESSAGE_NOT_FOUND);
        }
    }

    // ========================================
    // requireSelfJoinable（自己参加・存在秘匿つき）
    // ========================================
    @Nested
    @DisplayName("requireSelfJoinable — 公開スコープチャンネルのスコープ所属者だけが自己参加できる")
    class RequireSelfJoinable {

        @Test
        @DisplayName("正常系: 公開チームチャンネルのチーム所属者は通過する")
        void 公開チャンネルの所属者は通過する() {
            given(accessControlService.isMember(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

            assertThatCode(() -> guard.requireSelfJoinable(channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), USER_ID))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("異常系: 他スコープの利用者は不在と同一（CHAT_001）")
        void 他スコープの利用者は不在と同一() {
            assertDenied(() -> guard.requireSelfJoinable(channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), USER_ID),
                    ChatErrorCode.CHANNEL_NOT_FOUND);
        }

        @Test
        @DisplayName("異常系: 他人の DM は不在と同一（招待制の種別差で実在を漏らさない）")
        void 他人のDMは不在と同一() {
            assertDenied(() -> guard.requireSelfJoinable(channel(ChannelType.DM, null, null), USER_ID),
                    ChatErrorCode.CHANNEL_NOT_FOUND);
        }

        @Test
        @DisplayName("異常系: 非公開チャンネルを知り得るスコープ ADMIN でも招待制なので CHANNEL_ACCESS_DENIED")
        void 非公開チャンネルは招待制() {
            given(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

            assertDenied(() -> guard.requireSelfJoinable(channel(ChannelType.TEAM_PRIVATE, TEAM_ID, null), USER_ID),
                    ChatErrorCode.CHANNEL_ACCESS_DENIED);
        }

        @Test
        @DisplayName("異常系: スコープ非所属の SYSTEM_ADMIN は部外者と同じく CHANNEL_NOT_FOUND")
        void スコープ非所属のSYSTEM_ADMINはCHANNEL_NOT_FOUND() {
            assertDenied(() -> guard.requireSelfJoinable(channel(ChannelType.ORG_PUBLIC, null, ORG_ID), USER_ID),
                    ChatErrorCode.CHANNEL_NOT_FOUND);
            verify(accessControlService, never()).isSystemAdmin(USER_ID);
        }

        @Test
        @DisplayName("境界: 村ロビー等メンバーシップで判定しない種別は、閲覧できる人だけが通る（CMP-261230-0000）")
        void 村ロビーは村民だけが通る() {
            ChatChannelEntity lobby = channel(ChannelType.VILLAGE_LOBBY, null, null);
            java.util.UUID villageId = java.util.UUID.randomUUID();
            ReflectionTestUtils.setField(lobby, "villageId", villageId);
            given(postingIdentityService.isUserVillageMember(villageId, USER_ID)).willReturn(true, false);

            assertThatCode(() -> guard.requireSelfJoinable(lobby, USER_ID)).doesNotThrowAnyException();
            assertDenied(() -> guard.requireSelfJoinable(lobby, USER_ID), ChatErrorCode.CHANNEL_NOT_FOUND);
            verifyNoInteractions(accessControlService);
        }
    }

    // ========================================
    // requireInquiryChannelAdmin（F10.7）
    // ========================================
    @Nested
    @DisplayName("requireInquiryChannelAdmin — 当該チームの ADMIN / MANAGE_CHAT 保持者のみ")
    class RequireInquiryChannelAdmin {

        @Test
        @DisplayName("正常系: チーム ADMIN は通過する")
        void チームADMINは通過する() {
            given(accessControlService.hasAdminOrPermissionInScope(USER_ID, TEAM_ID, "TEAM", "MANAGE_CHAT")).willReturn(true);

            assertThatCode(() -> guard.requireInquiryChannelAdmin(
                    channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), USER_ID)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("異常系: 公開チャンネルの同チーム一般所属者は存在を知り得るので COMMON_002")
        void 同チーム一般所属者はCOMMON_002() {
            given(accessControlService.isMember(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

            assertDenied(() -> guard.requireInquiryChannelAdmin(
                    channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), USER_ID), CommonErrorCode.COMMON_002);
        }

        @Test
        @DisplayName("異常系: 所属の無い SYSTEM_ADMIN は部外者と同じく CHAT_001 で、SYSTEM_ADMIN かどうかを見ない（CMP-261229-2358）")
        void 所属の無いSYSTEM_ADMINは不在と同一() {
            lenient().when(accessControlService.isSystemAdmin(USER_ID)).thenReturn(true);

            assertDenied(() -> guard.requireInquiryChannelAdmin(
                    channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), USER_ID), ChatErrorCode.CHANNEL_NOT_FOUND);
            verify(accessControlService, never()).isSystemAdmin(any());
        }

        @Test
        @DisplayName("異常系: 他チームの利用者は不在と同一（CHAT_001）")
        void 他チームの利用者は不在と同一() {
            assertDenied(() -> guard.requireInquiryChannelAdmin(
                    channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), USER_ID), ChatErrorCode.CHANNEL_NOT_FOUND);
        }
    }

    // ========================================
    // requireMessageOwner
    // ========================================
    @Nested
    @DisplayName("requireMessageOwner — 送信者本人のみを許可する")
    class RequireMessageOwner {

        private ChatMessageEntity message(Long senderId) {
            return ChatMessageEntity.builder()
                    .channelId(CHANNEL_ID).senderId(senderId).body("本文").build();
        }

        @Test
        @DisplayName("正常系: 送信者本人は通過する")
        void 送信者本人は通過する() {
            assertThatCode(() -> guard.requireMessageOwner(dm(), message(USER_ID), USER_ID))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("異常系: 存在を知り得るチャンネルメンバーの他人は MESSAGE_EDIT_DENIED")
        void 他人は拒否される() {
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, OTHER_USER_ID)).willReturn(true);
            assertDenied(() -> guard.requireMessageOwner(dm(), message(USER_ID), OTHER_USER_ID),
                    ChatErrorCode.MESSAGE_EDIT_DENIED);
        }

        @Test
        @DisplayName("異常系: 存在を知り得ない第三者は不在と同一の MESSAGE_NOT_FOUND")
        void 第三者は不在と同一() {
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, OTHER_USER_ID)).willReturn(false);
            assertDenied(() -> guard.requireMessageOwner(dm(), message(USER_ID), OTHER_USER_ID),
                    ChatErrorCode.MESSAGE_NOT_FOUND);
        }

        @Test
        @DisplayName("異常系: userId が null なら MESSAGE_NOT_FOUND")
        void userIdがnullなら拒否される() {
            assertDenied(() -> guard.requireMessageOwner(dm(), message(USER_ID), null),
                    ChatErrorCode.MESSAGE_NOT_FOUND);
        }

        @Test
        @DisplayName("異常系: 送信者が null のメッセージは誰も編集できない")
        void 送信者nullのメッセージは拒否される() {
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(true);
            assertDenied(() -> guard.requireMessageOwner(dm(), message(null), USER_ID),
                    ChatErrorCode.MESSAGE_EDIT_DENIED);
        }

        private ChatChannelEntity dm() {
            return channel(ChannelType.DM, null, null);
        }
    }

    // ========================================
    // canViewChannel（STOMP 向けの真偽値版。REST の checkChannelViewAccess と同一述語・CMP-261205-1531）
    // ========================================
    @Nested
    @DisplayName("canViewChannel — STOMP の購読・入力中通知の判定が REST の閲覧認可と同じ述語である")
    class CanViewChannelMatchesRest {

        /**
         * STOMP 向けの {@code canViewChannel(id, userId)} と REST の {@code checkChannelViewAccess} が
         * 同じ可否を返すことを表明する（片方だけ許可する述語のずれを検出する）。
         */
        private void assertSamePredicate(ChatChannelEntity ch, Long userId, boolean expected) {
            given(channelRepository.findById(CHANNEL_ID)).willReturn(Optional.of(ch));
            assertThat(guard.canViewChannel(CHANNEL_ID, userId)).as("STOMP（canViewChannel）").isEqualTo(expected);
            boolean restAllowed;
            try {
                guard.checkChannelViewAccess(ch, userId, ChatErrorCode.CHANNEL_NOT_FOUND);
                restAllowed = true;
            } catch (BusinessException e) {
                restAllowed = false;
            }
            assertThat(restAllowed).as("REST（checkChannelViewAccess）").isEqualTo(expected);
        }

        private ChatChannelEntity sourced(ChannelType type, Long sourceId) {
            ChatChannelEntity ch = channel(type, null, null);
            ReflectionTestUtils.setField(ch, "sourceId", sourceId);
            return ch;
        }

        @Test
        @DisplayName("EVENT_CHAT: イベントスコープのメンバーは許可、非参加者は拒否（REST と一致）")
        void イベントチャット() {
            given(eventScopeAccessGuard.isEventScopeMember(USER_ID, 55L)).willReturn(true);
            assertSamePredicate(sourced(ChannelType.EVENT_CHAT, 55L), USER_ID, true);

            given(eventScopeAccessGuard.isEventScopeMember(OTHER_USER_ID, 55L)).willReturn(false);
            assertSamePredicate(sourced(ChannelType.EVENT_CHAT, 55L), OTHER_USER_ID, false);
        }

        @Test
        @DisplayName("TOURNAMENT_CHAT: 連絡スペースを閲覧できる参加者は許可、非参加者は拒否（REST と一致）")
        void 大会チャット() {
            given(tournamentContactSpaceAccessGate.canView(ContactSpaceScopeType.TOURNAMENT, 77L,
                    ContactSpaceKind.CHAT, USER_ID)).willReturn(true);
            assertSamePredicate(sourced(ChannelType.TOURNAMENT_CHAT, 77L), USER_ID, true);

            given(tournamentContactSpaceAccessGate.canView(ContactSpaceScopeType.TOURNAMENT, 77L,
                    ContactSpaceKind.CHAT, OTHER_USER_ID)).willReturn(false);
            assertSamePredicate(sourced(ChannelType.TOURNAMENT_CHAT, 77L), OTHER_USER_ID, false);
            verifyNoInteractions(memberRepository);
        }

        @Test
        @DisplayName("TOURNAMENT_DIVISION_CHAT: ディビジョンの連絡スペースで判定する（REST と一致）")
        void ディビジョンチャット() {
            given(tournamentContactSpaceAccessGate.canView(ContactSpaceScopeType.TOURNAMENT_DIVISION, 78L,
                    ContactSpaceKind.CHAT, USER_ID)).willReturn(true);
            assertSamePredicate(sourced(ChannelType.TOURNAMENT_DIVISION_CHAT, 78L), USER_ID, true);

            given(tournamentContactSpaceAccessGate.canView(ContactSpaceScopeType.TOURNAMENT_DIVISION, 78L,
                    ContactSpaceKind.CHAT, OTHER_USER_ID)).willReturn(false);
            assertSamePredicate(sourced(ChannelType.TOURNAMENT_DIVISION_CHAT, 78L), OTHER_USER_ID, false);
        }

        @Test
        @DisplayName("VILLAGE_LOBBY: 村の現役メンバーは許可、非メンバーは拒否、村 ID 欠落は fail-closed（REST と一致）")
        void 村ロビー() {
            UUID villageId = UUID.randomUUID();
            ChatChannelEntity lobby = channel(ChannelType.VILLAGE_LOBBY, null, null);
            ReflectionTestUtils.setField(lobby, "villageId", villageId);
            given(postingIdentityService.isUserVillageMember(villageId, USER_ID)).willReturn(true);
            given(postingIdentityService.isUserVillageMember(villageId, OTHER_USER_ID)).willReturn(false);

            assertSamePredicate(lobby, USER_ID, true);
            assertSamePredicate(lobby, OTHER_USER_ID, false);
            assertSamePredicate(channel(ChannelType.VILLAGE_LOBBY, null, null), USER_ID, false);
        }

        @Test
        @DisplayName("メンバーシップ管理種別: メンバー行があれば許可、なければ拒否（REST と一致）")
        void メンバーシップ管理種別() {
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, USER_ID)).willReturn(true);
            given(memberRepository.existsByChannelIdAndUserId(CHANNEL_ID, OTHER_USER_ID)).willReturn(false);

            assertSamePredicate(channel(ChannelType.TEAM_PRIVATE, TEAM_ID, null), USER_ID, true);
            assertSamePredicate(channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), OTHER_USER_ID, false);
        }

        @Test
        @DisplayName("不在・論理削除済みは false（存在を漏らさない）")
        void 不在と削除済み() {
            given(channelRepository.findById(CHANNEL_ID)).willReturn(Optional.empty());
            assertThat(guard.canViewChannel(CHANNEL_ID, USER_ID)).isFalse();

            ChatChannelEntity deleted = channel(ChannelType.TEAM_PRIVATE, TEAM_ID, null);
            ReflectionTestUtils.setField(deleted, "deletedAt", LocalDateTime.now());
            given(channelRepository.findById(CHANNEL_ID)).willReturn(Optional.of(deleted));
            assertThat(guard.canViewChannel(CHANNEL_ID, USER_ID)).isFalse();
            verifyNoInteractions(memberRepository);
        }
    }

    @Nested
    @DisplayName("A3-5: メッセージ ID 指定の書き込みの閉鎖（見える人・送信者本人）")
    class MessageActorClosure {

        private com.mannschaft.app.chat.entity.ChatMessageEntity message(Long senderId) {
            return com.mannschaft.app.chat.entity.ChatMessageEntity.builder()
                    .channelId(CHANNEL_ID).senderId(senderId).body("x").build();
        }

        @Test
        @DisplayName("閉鎖中の範囲外チャンネルでは、見えなくなった送信者本人にも 403 を投げる")
        void 送信者本人は閉鎖の403() {
            org.mockito.BDDMockito.given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);
            org.mockito.Mockito.doThrow(new BusinessException(
                            com.mannschaft.app.common.featuregate.FeatureGateErrorCode.FEATURE_GATE_001))
                    .when(scopeTypeGuard).requireInScope(ChannelType.VILLAGE_LOBBY);

            assertDenied(() -> guard.requireScopeOpenForMessageActor(
                            channel(ChannelType.VILLAGE_LOBBY, null, null), message(USER_ID), USER_ID),
                    com.mannschaft.app.common.featuregate.FeatureGateErrorCode.FEATURE_GATE_001);
        }

        @Test
        @DisplayName("送信者でも見える人でもなければ閉鎖コードを返さない（従来の応答に任せる）")
        void 見えない他人は素通し() {
            org.mockito.BDDMockito.given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);

            guard.requireScopeOpenForMessageActor(
                    channel(ChannelType.VILLAGE_LOBBY, null, null), message(OTHER_USER_ID), USER_ID);

            org.mockito.Mockito.verify(scopeTypeGuard, org.mockito.Mockito.never()).requireInScope(org.mockito.ArgumentMatchers.any());
        }

        @Test
        @DisplayName("開放中・範囲内の種別は何もしない")
        void 開放中と範囲内は何もしない() {
            guard.requireScopeOpenForMessageActor(
                    channel(ChannelType.VILLAGE_LOBBY, null, null), message(USER_ID), USER_ID);
            guard.requireScopeOpenForMessageActor(
                    channel(ChannelType.TEAM_PUBLIC, TEAM_ID, null), message(USER_ID), USER_ID);

            org.mockito.Mockito.verify(scopeTypeGuard, org.mockito.Mockito.never()).requireInScope(org.mockito.ArgumentMatchers.any());
        }
    }
    @Test
    @DisplayName("未読queueは現在の参加行とACLを両方要求し、非参加者と権限喪失した残留行を除く")
    void 未読queueは参加行と現在の村資格を一括候補から確認する() {
        UUID village = UUID.randomUUID();
        ChatChannelEntity channel = ChatChannelEntity.builder().channelType(ChannelType.VILLAGE_LOBBY)
                .villageId(village).createdBy(USER_ID).build();
        ReflectionTestUtils.setField(channel, "id", CHANNEL_ID);
        given(channelRepository.findById(CHANNEL_ID)).willReturn(Optional.of(channel));
        ChatChannelMemberEntity stale = ChatChannelMemberEntity.builder().channelId(CHANNEL_ID)
                .userId(OTHER_USER_ID).build();
        given(memberRepository.findByChannelIdAndUserIdIn(org.mockito.ArgumentMatchers.eq(CHANNEL_ID),
                org.mockito.ArgumentMatchers.anyCollection())).willReturn(
                        java.util.List.of(member(ChannelMemberRole.MEMBER), stale), java.util.List.of());
        given(postingIdentityService.isUserVillageMember(village, USER_ID)).willReturn(true);
        given(postingIdentityService.isUserVillageMember(village, OTHER_USER_ID)).willReturn(false);

        assertThat(guard.filterUnreadQueueViewers(CHANNEL_ID, java.util.Set.of(USER_ID, OTHER_USER_ID, 300L)))
                .containsExactly(USER_ID);
        // 参加行を失った次のintentでは、古い許可を再利用しない。
        assertThat(guard.filterUnreadQueueViewers(CHANNEL_ID, java.util.Set.of(USER_ID, OTHER_USER_ID, 300L))).isEmpty();
        verify(postingIdentityService, never()).isUserVillageMember(village, 300L);
        verify(postingIdentityService).isUserVillageMember(village, USER_ID);
    }

}
