package com.mannschaft.app.social.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.notification.NotificationMapper;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.dto.NotificationResponse;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.social.event.FriendNotificationSendEvent;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.social.SocialErrorCode;
import com.mannschaft.app.social.dto.FriendNotificationDeliveryResponse;
import com.mannschaft.app.social.dto.FriendNotificationSendRequest;
import com.mannschaft.app.social.entity.TeamFriendEntity;
import com.mannschaft.app.social.entity.TeamFriendFolderEntity;
import com.mannschaft.app.social.entity.TeamFriendFolderMemberEntity;
import com.mannschaft.app.social.repository.TeamFriendFolderMemberRepository;
import com.mannschaft.app.social.repository.TeamFriendFolderRepository;
import com.mannschaft.app.social.repository.TeamFriendRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

/**
 * {@link FriendNotificationService} の単体テスト（F01.5 Phase 2）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("FriendNotificationService 単体テスト")
class FriendNotificationServiceTest {

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private NotificationRepository notificationRepository;

    @Mock
    private NotificationMapper notificationMapper;

    @Mock
    private TeamFriendRepository teamFriendRepository;

    @Mock
    private TeamFriendFolderRepository teamFriendFolderRepository;

    @Mock
    private TeamFriendFolderMemberRepository folderMemberRepository;

    @Mock
    private UserRoleRepository userRoleRepository;

    @InjectMocks
    private FriendNotificationService friendNotificationService;

    private static final Long USER_ID = 1L;
    private static final Long TEAM_ID = 10L;
    private static final Long TARGET_TEAM_ID = 20L;

    // ─────────────────────────────────────────────
    // listFriendNotifications
    // ─────────────────────────────────────────────

    @Nested
    @DisplayName("listFriendNotifications")
    class ListFriendNotifications {

        @Test
        @DisplayName("正常系: 権限あり・isRead=null → 全件ページが返る")
        void 権限あり_既読フィルタなし_ページが返る() {
            // given
            Pageable pageable = PageRequest.of(0, 20);
            NotificationEntity entity = buildNotificationEntity(1L);
            NotificationResponse response = buildNotificationResponse(1L);
            Page<NotificationEntity> entityPage = new PageImpl<>(List.of(entity));

            doNothing().when(accessControlService)
                    .checkPermission(USER_ID, TEAM_ID, "TEAM", "MANAGE_FRIEND_TEAMS");
            // scope_type は enum で渡すこと（.name() の String はリポジトリ層で型不一致 → 実行時 500）。
            // 実 DB での回帰は FriendNotificationScopeQueryContractIT が担保する。
            given(notificationRepository.findByScopeTypeAndScopeIdOrderByCreatedAtDesc(
                    NotificationScopeType.FRIEND_TEAM, TEAM_ID, pageable))
                    .willReturn(entityPage);
            given(notificationMapper.toNotificationResponse(entity)).willReturn(response);

            // when
            Page<NotificationResponse> result =
                    friendNotificationService.listFriendNotifications(TEAM_ID, USER_ID, null, pageable);

            // then
            assertThat(result.getContent()).hasSize(1);
            assertThat(result.getContent().get(0).getId()).isEqualTo(1L);
            verify(notificationRepository).findByScopeTypeAndScopeIdOrderByCreatedAtDesc(
                    NotificationScopeType.FRIEND_TEAM, TEAM_ID, pageable);
        }

        @Test
        @DisplayName("正常系: 権限あり・isRead=false → 未読フィルタ付きクエリが呼ばれる")
        void 権限あり_isRead_false_未読のみ返る() {
            // given
            Pageable pageable = PageRequest.of(0, 20);
            Page<NotificationEntity> emptyPage = Page.empty();

            doNothing().when(accessControlService)
                    .checkPermission(USER_ID, TEAM_ID, "TEAM", "MANAGE_FRIEND_TEAMS");
            given(notificationRepository.findByScopeTypeAndScopeIdAndIsReadOrderByCreatedAtDesc(
                    NotificationScopeType.FRIEND_TEAM, TEAM_ID, false, pageable))
                    .willReturn(emptyPage);

            // when
            Page<NotificationResponse> result =
                    friendNotificationService.listFriendNotifications(TEAM_ID, USER_ID, false, pageable);

            // then
            assertThat(result.isEmpty()).isTrue();
            verify(notificationRepository).findByScopeTypeAndScopeIdAndIsReadOrderByCreatedAtDesc(
                    NotificationScopeType.FRIEND_TEAM, TEAM_ID, false, pageable);
            verify(notificationRepository, never()).findByScopeTypeAndScopeIdOrderByCreatedAtDesc(
                    any(), any(), any());
        }
    }

    // ─────────────────────────────────────────────
    // sendFriendNotification
    // ─────────────────────────────────────────────

    @Nested
    @DisplayName("sendFriendNotification")
    class SendFriendNotification {

        @Test
        @DisplayName("正常系(TEAMS): フレンド関係あり → DeliveryResponse が返る")
        void TEAMS指定_正常_DeliveryResponseが返る() {
            // given
            FriendNotificationSendRequest request = buildTeamsRequest(List.of(TARGET_TEAM_ID));

            doNothing().when(accessControlService)
                    .checkPermission(USER_ID, TEAM_ID, "TEAM", "MANAGE_FRIEND_TEAMS");
            // サービスは countFriendsWithTeams で一括フレンド検証する
            given(teamFriendRepository.countFriendsWithTeams(TEAM_ID, List.of(TARGET_TEAM_ID)))
                    .willReturn(1L);
            // Object[]{teamId, userId} 形式のモックデータ（サービスは findAdminsByTeamIds を使用）
            java.util.ArrayList<Object[]> teamsAdminRows = new java.util.ArrayList<>();
            teamsAdminRows.add(new Object[]{TARGET_TEAM_ID, 100L});
            teamsAdminRows.add(new Object[]{TARGET_TEAM_ID, 101L});
            given(userRoleRepository.findAdminsByTeamIds(List.of(TARGET_TEAM_ID)))
                    .willReturn(teamsAdminRows);

            // when
            FriendNotificationDeliveryResponse result =
                    friendNotificationService.sendFriendNotification(TEAM_ID, USER_ID, request);

            // then
            assertThat(result.getQueuedTeamsCount()).isEqualTo(1);
            assertThat(result.getQueuedAdminsCount()).isEqualTo(2);
            assertThat(result.getDeliveryId()).startsWith("frdl_");
            assertThat(result.getQueuedAt()).isNotNull();
            // CMP-261002-1603: 業務TX内では通知を作らず、宛先ごとの配送要求をイベントで publish するだけ
            ArgumentCaptor<FriendNotificationSendEvent> captor =
                    ArgumentCaptor.forClass(FriendNotificationSendEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            FriendNotificationSendEvent event = captor.getValue();
            assertThat(event.sourceTeamId()).isEqualTo(TEAM_ID);
            assertThat(event.deliveryId()).isEqualTo(result.getDeliveryId());
            assertThat(event.requests()).extracting(NotificationDeliveryRequest::recipientUserId)
                    .containsExactly(100L, 101L);
            NotificationDeliveryRequest first = event.requests().get(0);
            assertThat(first.notificationType()).isEqualTo("FRIEND_ANNOUNCEMENT");
            assertThat(first.priority()).isEqualTo(NotificationPriority.NORMAL);
            assertThat(first.title()).isEqualTo("テスト通知タイトル");
            assertThat(first.body()).isEqualTo("テスト本文");
            assertThat(first.sourceType()).isEqualTo("FRIEND_TEAM");
            assertThat(first.sourceId()).isEqualTo(TEAM_ID);
            assertThat(first.scopeType()).isEqualTo(NotificationScopeType.FRIEND_TEAM);
            assertThat(first.scopeId()).isEqualTo(TARGET_TEAM_ID);
            assertThat(first.actionUrl()).isNull();
            assertThat(first.actorId()).isEqualTo(USER_ID);
        }

        @Test
        @DisplayName("正常系(FOLDER): フォルダメンバーからチームを解決 → DeliveryResponse が返る")
        void FOLDER指定_正常_DeliveryResponseが返る() {
            // given
            FriendNotificationSendRequest request = buildFolderRequest(50L);
            TeamFriendFolderEntity folder = buildFolder(50L, TEAM_ID);
            TeamFriendFolderMemberEntity member = buildFolderMember(50L, 1L);
            TeamFriendEntity friend = buildTeamFriend(TEAM_ID, TARGET_TEAM_ID, 1L);

            doNothing().when(accessControlService)
                    .checkPermission(USER_ID, TEAM_ID, "TEAM", "MANAGE_FRIEND_TEAMS");
            given(teamFriendFolderRepository.findByIdAndOwnerTeamIdAndDeletedAtIsNull(50L, TEAM_ID))
                    .willReturn(Optional.of(folder));
            given(folderMemberRepository.findByFolderId(50L))
                    .willReturn(List.of(member));
            // フォルダメンバーの teamFriendId=1L でフレンドエンティティを取得
            given(teamFriendRepository.findAllById(List.of(1L)))
                    .willReturn(List.of(friend));
            // フォルダ経由で解決した TARGET_TEAM_ID のフレンド数検証
            given(teamFriendRepository.countFriendsWithTeams(TEAM_ID, List.of(TARGET_TEAM_ID)))
                    .willReturn(1L);
            // Object[]{teamId, userId} 形式。Java では Object[][] ではなく明示的に ArrayList を使う
            java.util.ArrayList<Object[]> folderAdminRows = new java.util.ArrayList<>();
            folderAdminRows.add(new Object[]{TARGET_TEAM_ID, 100L});
            given(userRoleRepository.findAdminsByTeamIds(List.of(TARGET_TEAM_ID)))
                    .willReturn(folderAdminRows);

            // when
            FriendNotificationDeliveryResponse result =
                    friendNotificationService.sendFriendNotification(TEAM_ID, USER_ID, request);

            // then
            assertThat(result.getQueuedTeamsCount()).isEqualTo(1);
            assertThat(result.getQueuedAdminsCount()).isEqualTo(1);
            assertThat(result.getDeliveryId()).startsWith("frdl_");
            verify(eventPublisher).publishEvent(any(FriendNotificationSendEvent.class));
        }

        @Test
        @DisplayName("異常系: フレンド関係にないチームを指定 → BusinessException(FRIEND_NOTIFICATION_TARGET_NOT_FRIEND)")
        void フレンドでないチーム_BusinessException() {
            // given
            FriendNotificationSendRequest request = buildTeamsRequest(List.of(TARGET_TEAM_ID));

            doNothing().when(accessControlService)
                    .checkPermission(USER_ID, TEAM_ID, "TEAM", "MANAGE_FRIEND_TEAMS");
            // countFriendsWithTeams が 0 を返す → フレンド関係なし
            given(teamFriendRepository.countFriendsWithTeams(TEAM_ID, List.of(TARGET_TEAM_ID)))
                    .willReturn(0L);

            // when & then
            assertThatThrownBy(() ->
                    friendNotificationService.sendFriendNotification(TEAM_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(SocialErrorCode.FRIEND_NOTIFICATION_TARGET_NOT_FRIEND));
            verify(eventPublisher, never()).publishEvent(any());
        }
    }

    // ─────────────────────────────────────────────
    // ヘルパー
    // ─────────────────────────────────────────────

    private NotificationEntity buildNotificationEntity(Long id) {
        NotificationEntity entity = NotificationEntity.builder()
                .userId(USER_ID)
                .notificationType("FRIEND_ANNOUNCEMENT")
                .title("テスト通知")
                .body("本文")
                .sourceType("FRIEND_TEAM")
                .sourceId(TEAM_ID)
                .scopeType(NotificationScopeType.FRIEND_TEAM)
                .scopeId(TARGET_TEAM_ID)
                .build();
        ReflectionTestUtils.setField(entity, "id", id);
        return entity;
    }

    private NotificationResponse buildNotificationResponse(Long id) {
        return NotificationResponse.builder()
                .id(id)
                .userId(USER_ID)
                .notificationType("FRIEND_ANNOUNCEMENT")
                .priority("NORMAL")
                .title("テスト通知")
                .body("本文")
                .actionUrl(null)
                .sourceType("FRIEND_TEAM")
                .sourceId(TEAM_ID)
                .scopeType("FRIEND_TEAM")
                .scopeId(TARGET_TEAM_ID)
                .actorId(USER_ID)
                .isRead(false)
                .readAt(null)
                .channelsSent(null)
                .snoozedUntil(null)
                .createdAt(LocalDateTime.now())
                .build();
    }

    private FriendNotificationSendRequest buildTeamsRequest(List<Long> teamIds) {
        FriendNotificationSendRequest request = new FriendNotificationSendRequest();
        ReflectionTestUtils.setField(request, "targetType", "TEAMS");
        ReflectionTestUtils.setField(request, "targetTeamIds", teamIds);
        ReflectionTestUtils.setField(request, "title", "テスト通知タイトル");
        ReflectionTestUtils.setField(request, "body", "テスト本文");
        return request;
    }

    private FriendNotificationSendRequest buildFolderRequest(Long folderId) {
        FriendNotificationSendRequest request = new FriendNotificationSendRequest();
        ReflectionTestUtils.setField(request, "targetType", "FOLDER");
        ReflectionTestUtils.setField(request, "targetFolderId", folderId);
        ReflectionTestUtils.setField(request, "title", "テスト通知タイトル");
        ReflectionTestUtils.setField(request, "body", "テスト本文");
        return request;
    }

    private TeamFriendEntity buildTeamFriend(Long teamAId, Long teamBId, Long id) {
        long aId = Math.min(teamAId, teamBId);
        long bId = Math.max(teamAId, teamBId);
        TeamFriendEntity entity = TeamFriendEntity.builder()
                .teamAId(aId)
                .teamBId(bId)
                .aFollowId(100L)
                .bFollowId(200L)
                .establishedAt(LocalDateTime.now())
                .isPublic(false)
                .build();
        ReflectionTestUtils.setField(entity, "id", id);
        return entity;
    }

    private TeamFriendFolderEntity buildFolder(Long folderId, Long ownerTeamId) {
        TeamFriendFolderEntity entity = TeamFriendFolderEntity.builder()
                .ownerTeamId(ownerTeamId)
                .name("テストフォルダ")
                .color("#6B7280")
                .isDefault(false)
                .folderOrder(0)
                .build();
        ReflectionTestUtils.setField(entity, "id", folderId);
        return entity;
    }

    private TeamFriendFolderMemberEntity buildFolderMember(Long folderId, Long teamFriendId) {
        TeamFriendFolderMemberEntity entity = TeamFriendFolderMemberEntity.builder()
                .folderId(folderId)
                .teamFriendId(teamFriendId)
                .addedBy(USER_ID)
                .addedAt(LocalDateTime.now())
                .build();
        ReflectionTestUtils.setField(entity, "id", 1L);
        return entity;
    }
}
