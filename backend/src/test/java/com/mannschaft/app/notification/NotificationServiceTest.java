package com.mannschaft.app.notification;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.notification.dto.NotificationResponse;
import com.mannschaft.app.notification.dto.NotificationStatsResponse;
import com.mannschaft.app.notification.dto.SnoozeRequest;
import com.mannschaft.app.notification.dto.UnreadCountResponse;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRecipientRepository;
import com.mannschaft.app.notification.repository.NotificationRepository;
import com.mannschaft.app.notification.repository.PushSubscriptionRepository;
import com.mannschaft.app.scopefolder.service.MyScopeFolderQueryService;
import com.mannschaft.app.notification.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

/**
 * {@link NotificationService} の単体テスト。
 * 通知のCRUD・既読管理・スヌーズ・統計を検証する。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("NotificationService 単体テスト")
class NotificationServiceTest {

    @Mock
    private NotificationRepository notificationRepository;

    @Mock
    private PushSubscriptionRepository pushSubscriptionRepository;

    @Mock
    private NotificationMapper notificationMapper;

    @Mock
    private ConfirmableNotificationRecipientRepository confirmableNotificationRecipientRepository;

    /**
     * F00 Phase F セキュリティガード用の visibility checker (mock)。
     * 既存テストは「visibility 通過済み」を前提とするため、デフォルトで allow。
     */
    @Mock
    private ContentVisibilityChecker visibilityChecker;

    @Mock
    private MyScopeFolderQueryService myScopeFolderQueryService;

    /** 陣 A3-5b: 既定（モックの空集合・何もしない）は開放中と同じ振る舞い。閉鎖中は ExtendedScopeClosure で固める。 */
    @Mock
    private com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard extendedScopeTypeGuard;

    /** CMP-261124-0159 PR-N: 親チーム上限（既定のモックは「上限を越えない」＝従来どおり）。 */
    @Mock
    private com.mannschaft.app.notification.service.NotificationTeamContentCap notificationTeamContentCap;

    @InjectMocks
    private NotificationService notificationService;

    @BeforeEach
    void setUpVisibilityCheckerDefaults() {
        given(visibilityChecker.canView(any(ReferenceType.class), any(), any())).willReturn(true);
    }

    // ========================================
    // テスト用定数・ヘルパー
    // ========================================

    private static final Long USER_ID = 1L;
    private static final Long NOTIFICATION_ID = 100L;

    private NotificationEntity createUnreadNotification() {
        return NotificationEntity.builder()
                .userId(USER_ID)
                .notificationType("SCHEDULE_REMINDER")
                .priority(NotificationPriority.NORMAL)
                .title("リマインド")
                .body("出欠未回答です")
                .sourceType("SCHEDULE")
                .sourceId(10L)
                .scopeType(NotificationScopeType.TEAM)
                .scopeId(5L)
                .actionUrl("/schedules/10")
                .actorId(2L)
                .build();
    }

    private NotificationEntity createReadNotification() {
        NotificationEntity entity = createUnreadNotification();
        entity.markAsRead();
        return entity;
    }

    private NotificationResponse createNotificationResponse() {
        return NotificationResponse.builder()
                .id(NOTIFICATION_ID)
                .userId(USER_ID)
                .notificationType("SCHEDULE_REMINDER")
                .priority("NORMAL")
                .title("リマインド")
                .body("出欠未回答です")
                .actionUrl("/schedules/10")
                .sourceType("SCHEDULE")
                .sourceId(10L)
                .scopeType("TEAM")
                .scopeId(5L)
                .actorId(2L)
                .isRead(false)
                .readAt(null)
                .channelsSent(null)
                .snoozedUntil(null)
                .createdAt(LocalDateTime.now())
                .build();
    }

    private NotificationEntity createConfirmableNotification(Long confirmableNotificationId) {
        return NotificationEntity.builder()
                .userId(USER_ID)
                .notificationType("RECRUITMENT_PENALTY_APPLIED")
                .priority(NotificationPriority.URGENT)
                .title("確認が必要です")
                .body("本文")
                .sourceType("CONFIRMABLE_NOTIFICATION")
                .sourceId(confirmableNotificationId)
                .scopeType(NotificationScopeType.TEAM)
                .scopeId(5L)
                .build();
    }

    private NotificationResponse createConfirmableResponse(Long confirmableNotificationId) {
        return NotificationResponse.builder()
                .id(NOTIFICATION_ID)
                .userId(USER_ID)
                .notificationType("RECRUITMENT_PENALTY_APPLIED")
                .priority("URGENT")
                .title("確認が必要です")
                .body("本文")
                .sourceType("CONFIRMABLE_NOTIFICATION")
                .sourceId(confirmableNotificationId)
                .scopeType("TEAM")
                .scopeId(5L)
                .isRead(false)
                .isConfirmed(null)
                .createdAt(LocalDateTime.now())
                .build();
    }

    // ========================================
    // listNotifications
    // ========================================

    @Nested
    @DisplayName("listNotifications")
    class ListNotifications {

        @Test
        @DisplayName("通知一覧取得_正常_ページ返却")
        void 通知一覧取得_正常_ページ返却() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            NotificationEntity entity = createUnreadNotification();
            Page<NotificationEntity> page = new PageImpl<>(List.of(entity), pageable, 1);
            NotificationResponse response = createNotificationResponse();

            given(notificationRepository.findByUserIdOrderByCreatedAtDesc(USER_ID, pageable))
                    .willReturn(page);
            given(notificationMapper.toNotificationResponse(entity)).willReturn(response);

            // When
            Page<NotificationResponse> result = notificationService.listNotifications(USER_ID, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
            assertThat(result.getContent().get(0).getTitle()).isEqualTo("リマインド");
            verify(notificationRepository).findByUserIdOrderByCreatedAtDesc(USER_ID, pageable);
        }

        @Test
        @DisplayName("通知一覧取得_通知なし_空ページ返却")
        void 通知一覧取得_通知なし_空ページ返却() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            Page<NotificationEntity> emptyPage = new PageImpl<>(List.of(), pageable, 0);

            given(notificationRepository.findByUserIdOrderByCreatedAtDesc(USER_ID, pageable))
                    .willReturn(emptyPage);

            // When
            Page<NotificationResponse> result = notificationService.listNotifications(USER_ID, pageable);

            // Then
            assertThat(result.getContent()).isEmpty();
            assertThat(result.getTotalElements()).isZero();
        }

        @Test
        @DisplayName("通知一覧取得_複数件_マッピングされて返却")
        void 通知一覧取得_複数件_マッピングされて返却() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            NotificationEntity entity1 = createUnreadNotification();
            NotificationEntity entity2 = createReadNotification();
            Page<NotificationEntity> page = new PageImpl<>(List.of(entity1, entity2), pageable, 2);
            NotificationResponse response = createNotificationResponse();

            given(notificationRepository.findByUserIdOrderByCreatedAtDesc(USER_ID, pageable))
                    .willReturn(page);
            given(notificationMapper.toNotificationResponse(any(NotificationEntity.class)))
                    .willReturn(response);

            // When
            Page<NotificationResponse> result = notificationService.listNotifications(USER_ID, pageable);

            // Then
            assertThat(result.getContent()).hasSize(2);
            assertThat(result.getTotalElements()).isEqualTo(2);
        }

        @Test
        @DisplayName("確認通知の本人状態を一括照会し、通常・他人・除外済みはnullのまま返す")
        void 確認通知の本人状態を一括照会する() {
            Pageable pageable = PageRequest.of(0, 10);
            NotificationEntity pending = createConfirmableNotification(901L);
            NotificationEntity normal = createUnreadNotification();
            Page<NotificationEntity> page = new PageImpl<>(List.of(pending, normal), pageable, 2);
            NotificationResponse pendingResponse = createConfirmableResponse(901L);
            NotificationResponse normalResponse = createNotificationResponse();

            given(notificationRepository.findByUserIdOrderByCreatedAtDesc(USER_ID, pageable)).willReturn(page);
            given(notificationMapper.toNotificationResponse(pending)).willReturn(pendingResponse);
            given(notificationMapper.toNotificationResponse(normal)).willReturn(normalResponse);
            given(confirmableNotificationRecipientRepository.findConfirmationStatesByUserIdAndNotificationIdIn(
                    USER_ID, List.of(901L))).willReturn(List.<Object[]>of(new Object[] {901L, false}));

            Page<NotificationResponse> result = notificationService.listNotifications(USER_ID, pageable);

            assertThat(result.getContent().get(0).getIsConfirmed()).isFalse();
            assertThat(result.getContent().get(1).getIsConfirmed()).isNull();
            verify(confirmableNotificationRecipientRepository)
                    .findConfirmationStatesByUserIdAndNotificationIdIn(USER_ID, List.of(901L));
        }

        @Test
        @DisplayName("重複sourceIdは一度だけ照会し、他人・除外済みの行が無い通知はnullを返す")
        void 重複sourceIdを一度だけ照会し本人状態だけ補充する() {
            Pageable pageable = PageRequest.of(0, 10);
            NotificationEntity pending1 = createConfirmableNotification(901L);
            NotificationEntity pending2 = createConfirmableNotification(901L);
            NotificationEntity excludedOrForeign = createConfirmableNotification(902L);
            Page<NotificationEntity> page = new PageImpl<>(List.of(pending1, pending2, excludedOrForeign), pageable, 3);
            given(notificationRepository.findByUserIdOrderByCreatedAtDesc(USER_ID, pageable)).willReturn(page);
            given(notificationMapper.toNotificationResponse(pending1)).willReturn(createConfirmableResponse(901L));
            given(notificationMapper.toNotificationResponse(pending2)).willReturn(createConfirmableResponse(901L));
            given(notificationMapper.toNotificationResponse(excludedOrForeign)).willReturn(createConfirmableResponse(902L));
            // 902 の本人行は除外済み、999 は別人の行を想定し、Repository結果には含めない。
            given(confirmableNotificationRecipientRepository.findConfirmationStatesByUserIdAndNotificationIdIn(
                    USER_ID, List.of(901L, 902L))).willReturn(List.<Object[]>of(new Object[] {901L, true}));

            Page<NotificationResponse> result = notificationService.listNotifications(USER_ID, pageable);

            assertThat(result.getContent()).extracting(NotificationResponse::getIsConfirmed)
                    .containsExactly(true, true, null);
            verify(confirmableNotificationRecipientRepository, times(1))
                    .findConfirmationStatesByUserIdAndNotificationIdIn(USER_ID, List.of(901L, 902L));
        }

        @Test
        @DisplayName("空ページと確認通知なしページではrecipient照会をしない")
        void 確認通知が無いページではrecipient照会をしない() {
            Pageable pageable = PageRequest.of(0, 10);
            NotificationEntity normal = createUnreadNotification();
            given(notificationRepository.findByUserIdOrderByCreatedAtDesc(USER_ID, pageable))
                    .willReturn(new PageImpl<>(List.of(normal), pageable, 1));
            given(notificationMapper.toNotificationResponse(normal)).willReturn(createNotificationResponse());

            notificationService.listNotifications(USER_ID, pageable);

            verify(confirmableNotificationRecipientRepository, never())
                    .findConfirmationStatesByUserIdAndNotificationIdIn(any(), any());
        }

        @Test
        @DisplayName("フォルダ一覧も本人の確認状態を一括補充する")
        void フォルダ一覧も本人の確認状態を一括補充する() {
            Pageable pageable = PageRequest.of(0, 10);
            NotificationEntity pending = createConfirmableNotification(901L);
            given(myScopeFolderQueryService.getScopeIdsInFolder(USER_ID, 77L)).willReturn(List.of(5L));
            given(notificationRepository.findByUserIdAndScopeTypeAndScopeIdInOrderByCreatedAtDesc(
                    USER_ID, NotificationScopeType.TEAM, List.of(5L), pageable))
                    .willReturn(new PageImpl<>(List.of(pending), pageable, 1));
            given(notificationMapper.toNotificationResponse(pending)).willReturn(createConfirmableResponse(901L));
            given(confirmableNotificationRecipientRepository.findConfirmationStatesByUserIdAndNotificationIdIn(
                    USER_ID, List.of(901L))).willReturn(List.<Object[]>of(new Object[] {901L, false}));

            Page<NotificationResponse> result = notificationService.listNotificationsByFolder(
                    USER_ID, 77L, com.mannschaft.app.scopefolder.entity.enums.ScopeType.TEAM, pageable);

            assertThat(result.getContent()).extracting(NotificationResponse::getIsConfirmed).containsExactly(false);
        }
    }

    // ========================================
    // getUnreadCount
    // ========================================

    @Nested
    @DisplayName("getUnreadCount")
    class GetUnreadCount {

        @Test
        @DisplayName("未読件数取得_正常_件数返却")
        void 未読件数取得_正常_件数返却() {
            // Given
            given(notificationRepository.countByUserIdAndIsReadFalse(USER_ID)).willReturn(5L);

            // When
            UnreadCountResponse result = notificationService.getUnreadCount(USER_ID);

            // Then
            assertThat(result.getUnreadCount()).isEqualTo(5L);
        }

        @Test
        @DisplayName("未読件数取得_未読なし_ゼロ返却")
        void 未読件数取得_未読なし_ゼロ返却() {
            // Given
            given(notificationRepository.countByUserIdAndIsReadFalse(USER_ID)).willReturn(0L);

            // When
            UnreadCountResponse result = notificationService.getUnreadCount(USER_ID);

            // Then
            assertThat(result.getUnreadCount()).isZero();
        }
    }

    // ========================================
    // markAsRead
    // ========================================

    @Nested
    @DisplayName("markAsRead")
    class MarkAsRead {

        @Test
        @DisplayName("既読化_正常_既読状態に更新")
        void 既読化_正常_既読状態に更新() {
            // Given
            NotificationEntity entity = createUnreadNotification();
            NotificationResponse response = createNotificationResponse();

            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID))
                    .willReturn(Optional.of(entity));
            given(notificationRepository.save(entity)).willReturn(entity);
            given(notificationMapper.toNotificationResponse(entity)).willReturn(response);

            // When
            NotificationResponse result = notificationService.markAsRead(USER_ID, NOTIFICATION_ID);

            // Then
            assertThat(result).isNotNull();
            verify(notificationRepository).save(entity);
        }

        @Test
        @DisplayName("確認待ち通知を既読にしても本人の未確認状態を返す")
        void 確認待ち通知を既読にしても未確認状態を返す() {
            NotificationEntity entity = createConfirmableNotification(901L);
            NotificationResponse response = createConfirmableResponse(901L);
            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID)).willReturn(Optional.of(entity));
            given(notificationRepository.save(entity)).willReturn(entity);
            given(notificationMapper.toNotificationResponse(entity)).willReturn(response);
            given(confirmableNotificationRecipientRepository.findConfirmationStatesByUserIdAndNotificationIdIn(
                    USER_ID, List.of(901L))).willReturn(List.<Object[]>of(new Object[] {901L, false}));

            NotificationResponse result = notificationService.markAsRead(USER_ID, NOTIFICATION_ID);

            assertThat(result.getIsConfirmed()).isFalse();
        }

        @Test
        @DisplayName("AC-1/AC-4 既読化_既に既読_例外なしで200相当・saveしない（CMP-261030-0652）")
        void 既読化_既に既読_冪等でsaveしない() {
            NotificationEntity entity = createReadNotification();
            NotificationResponse response = createNotificationResponse();
            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID))
                    .willReturn(Optional.of(entity));
            given(notificationMapper.toNotificationResponse(entity)).willReturn(response);

            NotificationResponse result = notificationService.markAsRead(USER_ID, NOTIFICATION_ID);

            assertThat(result).isNotNull();
            verify(notificationRepository, never()).save(any());
        }

        @Test
        @DisplayName("AC-6a 既読の確認通知で本人が未確認なら isConfirmed=false")
        void 既読の確認通知_未確認はfalse() {
            NotificationEntity entity = createConfirmableNotification(901L);
            entity.markAsRead();
            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID)).willReturn(Optional.of(entity));
            given(notificationMapper.toNotificationResponse(entity)).willReturn(createConfirmableResponse(901L));
            given(confirmableNotificationRecipientRepository.findConfirmationStatesByUserIdAndNotificationIdIn(
                    USER_ID, List.of(901L))).willReturn(List.<Object[]>of(new Object[] {901L, false}));

            NotificationResponse result = notificationService.markAsRead(USER_ID, NOTIFICATION_ID);

            assertThat(result.getIsConfirmed()).isFalse();
            verify(notificationRepository, never()).save(any());
        }

        @Test
        @DisplayName("AC-6b 既読の確認通知で本人が確認済みなら isConfirmed=true")
        void 既読の確認通知_確認済みはtrue() {
            NotificationEntity entity = createConfirmableNotification(901L);
            entity.markAsRead();
            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID)).willReturn(Optional.of(entity));
            given(notificationMapper.toNotificationResponse(entity)).willReturn(createConfirmableResponse(901L));
            given(confirmableNotificationRecipientRepository.findConfirmationStatesByUserIdAndNotificationIdIn(
                    USER_ID, List.of(901L))).willReturn(List.<Object[]>of(new Object[] {901L, true}));

            NotificationResponse result = notificationService.markAsRead(USER_ID, NOTIFICATION_ID);

            assertThat(result.getIsConfirmed()).isTrue();
        }

        /** Mapper が古い値 true を返しても、補完の結果（行なし＝null）で上書きされることを確かめる。 */
        private NotificationResponse staleConfirmedResponse(Long sourceId) {
            return createConfirmableResponse(901L).toBuilder().sourceId(sourceId).isConfirmed(true).build();
        }

        @Test
        @DisplayName("AC-6c 既読の確認通知で本人が受信者でない／除外済み（状態行なし）なら補完で isConfirmed=null になる")
        void 既読の確認通知_受信者でなければnull() {
            NotificationEntity entity = createConfirmableNotification(901L);
            entity.markAsRead();
            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID)).willReturn(Optional.of(entity));
            given(notificationMapper.toNotificationResponse(entity)).willReturn(staleConfirmedResponse(901L));
            given(confirmableNotificationRecipientRepository.findConfirmationStatesByUserIdAndNotificationIdIn(
                    USER_ID, List.of(901L))).willReturn(List.<Object[]>of());

            NotificationResponse result = notificationService.markAsRead(USER_ID, NOTIFICATION_ID);

            assertThat(result.getIsConfirmed()).isNull();
            verify(confirmableNotificationRecipientRepository).findConfirmationStatesByUserIdAndNotificationIdIn(
                    USER_ID, List.of(901L));
        }

        @Test
        @DisplayName("AC-6c 既読の確認通知で他人の状態行しか無いなら補完で isConfirmed=null になる")
        void 既読の確認通知_他人の行のみはnull() {
            NotificationEntity entity = createConfirmableNotification(901L);
            entity.markAsRead();
            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID)).willReturn(Optional.of(entity));
            given(notificationMapper.toNotificationResponse(entity)).willReturn(staleConfirmedResponse(901L));
            // 本人の行は無く、別の確認通知(902)の行だけが返る。
            given(confirmableNotificationRecipientRepository.findConfirmationStatesByUserIdAndNotificationIdIn(
                    USER_ID, List.of(901L))).willReturn(List.<Object[]>of(new Object[] {902L, true}));

            NotificationResponse result = notificationService.markAsRead(USER_ID, NOTIFICATION_ID);

            assertThat(result.getIsConfirmed()).isNull();
            verify(confirmableNotificationRecipientRepository).findConfirmationStatesByUserIdAndNotificationIdIn(
                    USER_ID, List.of(901L));
        }

        @Test
        @DisplayName("AC-6c 既読の確認通知で sourceId が無ければ補完は問い合わせず isConfirmed=null のまま")
        void 既読の確認通知_sourceIdなしはnull() {
            NotificationEntity entity = createConfirmableNotification(901L);
            entity.markAsRead();
            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID)).willReturn(Optional.of(entity));
            given(notificationMapper.toNotificationResponse(entity))
                    .willReturn(createConfirmableResponse(901L).toBuilder().sourceId(null).isConfirmed(null).build());

            NotificationResponse result = notificationService.markAsRead(USER_ID, NOTIFICATION_ID);

            assertThat(result.getIsConfirmed()).isNull();
            verify(confirmableNotificationRecipientRepository, never())
                    .findConfirmationStatesByUserIdAndNotificationIdIn(any(), any());
        }

        @Test
        @DisplayName("既読化_通知不在_NOTIFICATION_001例外")
        void 既読化_通知不在_NOTIFICATION001例外() {
            // Given
            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID))
                    .willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> notificationService.markAsRead(USER_ID, NOTIFICATION_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("NOTIFICATION_001"));
        }
    }

    // ========================================
    // markAsUnread
    // ========================================

    @Nested
    @DisplayName("markAsUnread")
    class MarkAsUnread {

        @Test
        @DisplayName("確認済み通知を未読に戻しても本人の確認済み状態を保つ")
        void 確認済み通知を未読に戻しても確認済み状態を返す() {
            NotificationEntity entity = createConfirmableNotification(901L);
            entity.markAsRead();
            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID))
                    .willReturn(Optional.of(entity));
            given(notificationRepository.save(entity)).willReturn(entity);
            given(notificationMapper.toNotificationResponse(entity)).willAnswer(invocation ->
                    createConfirmableResponse(901L).toBuilder().isRead(entity.getIsRead()).build());
            given(confirmableNotificationRecipientRepository.findConfirmationStatesByUserIdAndNotificationIdIn(
                    USER_ID, List.of(901L))).willReturn(List.<Object[]>of(new Object[] {901L, true}));

            NotificationResponse result = notificationService.markAsUnread(USER_ID, NOTIFICATION_ID);

            assertThat(entity.getIsRead()).isFalse();
            assertThat(result.getIsRead()).isFalse();
            assertThat(result.getIsConfirmed()).isTrue();
            verify(notificationRepository).save(entity);
        }

        @Test
        @DisplayName("未読戻し_正常_未読状態に更新")
        void 未読戻し_正常_未読状態に更新() {
            // Given
            NotificationEntity entity = createReadNotification();
            NotificationResponse response = createNotificationResponse();

            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID))
                    .willReturn(Optional.of(entity));
            given(notificationRepository.save(entity)).willReturn(entity);
            given(notificationMapper.toNotificationResponse(entity)).willReturn(response);

            // When
            NotificationResponse result = notificationService.markAsUnread(USER_ID, NOTIFICATION_ID);

            // Then
            assertThat(result).isNotNull();
            verify(notificationRepository).save(entity);
        }

        @Test
        @DisplayName("未読戻し_既に未読_NOTIFICATION_007例外")
        void 未読戻し_既に未読_NOTIFICATION007例外() {
            // Given
            NotificationEntity entity = createUnreadNotification();

            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID))
                    .willReturn(Optional.of(entity));

            // When / Then
            assertThatThrownBy(() -> notificationService.markAsUnread(USER_ID, NOTIFICATION_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("NOTIFICATION_007"));
        }

        @Test
        @DisplayName("未読戻し_通知不在_NOTIFICATION_001例外")
        void 未読戻し_通知不在_NOTIFICATION001例外() {
            // Given
            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID))
                    .willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> notificationService.markAsUnread(USER_ID, NOTIFICATION_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("NOTIFICATION_001"));
        }
    }

    // ========================================
    // snoozeNotification
    // ========================================

    @Nested
    @DisplayName("snoozeNotification")
    class SnoozeNotification {

        @Test
        @DisplayName("スヌーズ_正常_スヌーズ設定")
        void スヌーズ_正常_スヌーズ設定() {
            // Given
            NotificationEntity entity = createUnreadNotification();
            NotificationResponse response = createNotificationResponse();
            // JST(+09:00) で未来時刻を表す絶対時刻。JST 壁時計へ変換されて保存される。
            OffsetDateTime futureTime = OffsetDateTime.now(ZoneOffset.ofHours(9)).plusHours(1);
            LocalDateTime expectedJst =
                    futureTime.atZoneSameInstant(java.time.ZoneId.of("Asia/Tokyo")).toLocalDateTime();
            SnoozeRequest request = new SnoozeRequest(futureTime);

            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID))
                    .willReturn(Optional.of(entity));
            given(notificationRepository.save(entity)).willReturn(entity);
            given(notificationMapper.toNotificationResponse(entity)).willReturn(response);

            // When
            NotificationResponse result = notificationService.snoozeNotification(USER_ID, NOTIFICATION_ID, request);

            // Then
            assertThat(result).isNotNull();
            assertThat(entity.getSnoozedUntil()).isEqualTo(expectedJst);
            verify(notificationRepository).save(entity);
        }

        @Test
        @DisplayName("TZ根治_UTC入力_JST壁時計で保存")
        void スヌーズ_UTC入力_JST壁時計で保存() {
            // Given: UTC 未来時刻で JST に変換したときオフセットが正しく反映されることを検証。
            // 旧実装（LocalDateTime 受け）なら Z が捨てられ UTC の時刻そのままが保存されて赤くなる。
            // 固定日時は日付経過で過去になりフレーキーになるため、動的に「来週の月曜 14:00 UTC」を使用。
            NotificationEntity entity = createUnreadNotification();
            NotificationResponse response = createNotificationResponse();
            // 来週月曜 14:00 UTC == 来週月曜 23:00 JST（TZ変換の正しさを検証）
            java.time.LocalDate nextMonday = java.time.LocalDate.now().plusWeeks(1)
                    .with(java.time.DayOfWeek.MONDAY);
            OffsetDateTime utcInput = OffsetDateTime.of(nextMonday.getYear(), nextMonday.getMonthValue(),
                    nextMonday.getDayOfMonth(), 14, 0, 0, 0, ZoneOffset.UTC);
            LocalDateTime expectedJst = utcInput.atZoneSameInstant(java.time.ZoneId.of("Asia/Tokyo"))
                    .toLocalDateTime();
            SnoozeRequest request = new SnoozeRequest(utcInput);

            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID))
                    .willReturn(Optional.of(entity));
            given(notificationRepository.save(entity)).willReturn(entity);
            given(notificationMapper.toNotificationResponse(entity)).willReturn(response);

            // When
            notificationService.snoozeNotification(USER_ID, NOTIFICATION_ID, request);

            // Then
            assertThat(entity.getSnoozedUntil()).isEqualTo(expectedJst);
        }

        @Test
        @DisplayName("スヌーズ_過去日時_NOTIFICATION_008例外")
        void スヌーズ_過去日時_NOTIFICATION008例外() {
            // Given
            NotificationEntity entity = createUnreadNotification();
            OffsetDateTime pastTime = OffsetDateTime.now(ZoneOffset.ofHours(9)).minusHours(1);
            SnoozeRequest request = new SnoozeRequest(pastTime);

            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID))
                    .willReturn(Optional.of(entity));

            // When / Then
            assertThatThrownBy(() -> notificationService.snoozeNotification(USER_ID, NOTIFICATION_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("NOTIFICATION_008"));
        }

        @Test
        @DisplayName("スヌーズ_通知不在_NOTIFICATION_001例外")
        void スヌーズ_通知不在_NOTIFICATION001例外() {
            // Given
            SnoozeRequest request = new SnoozeRequest(OffsetDateTime.now(ZoneOffset.ofHours(9)).plusHours(1));

            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID))
                    .willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> notificationService.snoozeNotification(USER_ID, NOTIFICATION_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("NOTIFICATION_001"));
        }
    }

    // ========================================
    // 先行リリースの閉鎖中（陣 A3-5b）
    // ========================================

    @Nested
    @DisplayName("閉鎖中（範囲外スコープ＝委員会の通知。陣 A3-5b）")
    class ExtendedScopeClosure {

        private final java.util.Set<NotificationScopeType> closed = java.util.EnumSet.of(NotificationScopeType.COMMITTEE);

        @Test
        @DisplayName("一覧・未読件数・全件既読は委員会を除く照会を使う")
        void 一覧系は委員会を除く() {
            Pageable pageable = PageRequest.of(0, 20);
            given(extendedScopeTypeGuard.closedConstantsOf(NotificationScopeType.class)).willReturn(closed);
            given(notificationRepository.findByUserIdAndScopeTypeNotInOrderByCreatedAtDescIdDesc(USER_ID, closed, pageable))
                    .willReturn(Page.empty(pageable));
            given(notificationRepository.countByUserIdAndIsReadFalseAndScopeTypeNotIn(USER_ID, closed)).willReturn(2L);
            given(notificationRepository.markAllAsReadByUserIdExcludingScopeTypes(USER_ID, closed)).willReturn(2);

            notificationService.listNotifications(USER_ID, null, pageable);
            assertThat(notificationService.getUnreadCount(USER_ID).getUnreadCount()).isEqualTo(2L);
            assertThat(notificationService.markAllAsRead(USER_ID)).isEqualTo(2);

            verify(notificationRepository, never()).findByUserIdOrderByCreatedAtDesc(any(), any());
            verify(notificationRepository, never()).countByUserIdAndIsReadFalse(any());
            verify(notificationRepository, never()).markAllAsReadByUserId(any());
        }

        @Test
        @DisplayName("ID 指定の既読化は、本人宛ての確認の後に範囲外スコープを判定する（他人宛は従来の 404）")
        void ID指定は所有者確認の後に判定() {
            NotificationEntity entity = createUnreadNotification();
            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID, USER_ID)).willReturn(Optional.of(entity));
            org.mockito.BDDMockito.willThrow(new BusinessException(
                            com.mannschaft.app.common.featuregate.FeatureGateErrorCode.FEATURE_GATE_001))
                    .given(extendedScopeTypeGuard).requireInScope(entity.getScopeType());

            assertThatThrownBy(() -> notificationService.markAsRead(USER_ID, NOTIFICATION_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("FEATURE_GATE_001"));
            verify(notificationRepository, never()).save(any());

            given(notificationRepository.findByIdAndUserId(NOTIFICATION_ID + 1, USER_ID)).willReturn(Optional.empty());
            assertThatThrownBy(() -> notificationService.markAsRead(USER_ID, NOTIFICATION_ID + 1))
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("NOTIFICATION_001"));
        }
    }

    // ========================================
    // markAllAsRead
    // ========================================

    @Nested
    @DisplayName("markAllAsRead")
    class MarkAllAsRead {

        @Test
        @DisplayName("全件既読_正常_更新件数返却")
        void 全件既読_正常_更新件数返却() {
            // Given
            given(notificationRepository.markAllAsReadByUserId(USER_ID)).willReturn(3);

            // When
            int count = notificationService.markAllAsRead(USER_ID);

            // Then
            assertThat(count).isEqualTo(3);
            verify(notificationRepository).markAllAsReadByUserId(USER_ID);
        }

        @Test
        @DisplayName("全件既読_未読なし_ゼロ返却")
        void 全件既読_未読なし_ゼロ返却() {
            // Given
            given(notificationRepository.markAllAsReadByUserId(USER_ID)).willReturn(0);

            // When
            int count = notificationService.markAllAsRead(USER_ID);

            // Then
            assertThat(count).isZero();
        }
    }

    // ========================================
    // createNotification
    // ========================================

    @Nested
    @DisplayName("createNotification")
    class CreateNotification {

        @Test
        @DisplayName("通知作成_正常_エンティティ返却")
        void 通知作成_正常_エンティティ返却() {
            // Given
            given(notificationRepository.save(any(NotificationEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));

            // When
            NotificationEntity result = notificationService.createNotification(
                    USER_ID, "SCHEDULE_REMINDER", NotificationPriority.NORMAL,
                    "リマインド", "出欠未回答です", "SCHEDULE", 10L,
                    NotificationScopeType.TEAM, 5L, "/schedules/10", 2L);

            // Then
            assertThat(result.getUserId()).isEqualTo(USER_ID);
            assertThat(result.getNotificationType()).isEqualTo("SCHEDULE_REMINDER");
            assertThat(result.getPriority()).isEqualTo(NotificationPriority.NORMAL);
            assertThat(result.getTitle()).isEqualTo("リマインド");
            assertThat(result.getBody()).isEqualTo("出欠未回答です");
            assertThat(result.getScopeType()).isEqualTo(NotificationScopeType.TEAM);
            verify(notificationRepository).save(any(NotificationEntity.class));
        }

        @Test
        @DisplayName("通知作成_HIGH優先度_エンティティ返却")
        void 通知作成_HIGH優先度_エンティティ返却() {
            // Given
            given(notificationRepository.save(any(NotificationEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));

            // When
            NotificationEntity result = notificationService.createNotification(
                    USER_ID, "SYSTEM_ALERT", NotificationPriority.HIGH,
                    "緊急通知", "システムメンテナンス", "SYSTEM", null,
                    NotificationScopeType.PERSONAL, null, null, null);

            // Then
            assertThat(result.getPriority()).isEqualTo(NotificationPriority.HIGH);
            assertThat(result.getNotificationType()).isEqualTo("SYSTEM_ALERT");
            assertThat(result.getSourceId()).isNull();
            assertThat(result.getActorId()).isNull();
        }

        @Test
        @DisplayName("通知作成_組織スコープ_エンティティ返却")
        void 通知作成_組織スコープ_エンティティ返却() {
            // Given
            given(notificationRepository.save(any(NotificationEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));

            // When
            NotificationEntity result = notificationService.createNotification(
                    USER_ID, "ORG_UPDATE", NotificationPriority.LOW,
                    "組織更新", "組織情報が更新されました", "ORGANIZATION", 20L,
                    NotificationScopeType.ORGANIZATION, 20L, "/orgs/20", 3L);

            // Then
            assertThat(result.getScopeType()).isEqualTo(NotificationScopeType.ORGANIZATION);
            assertThat(result.getScopeId()).isEqualTo(20L);
            assertThat(result.getActionUrl()).isEqualTo("/orgs/20");
        }

        @Test
        @DisplayName("AC-23（CMP-261030-0648）: 遷移先が /notifications に落ちても、閲覧できない受信者には保存しない")
        void ac23_fallback_action_url_still_passes_visibility_gate() {
            // Given: 問い合わせメッセージを閲覧できない受信者
            given(visibilityChecker.canView(ReferenceType.CHAT_MESSAGE, 5001L, USER_ID)).willReturn(false);

            // When: slug 解決に失敗したリスナーが /notifications で作成を要求する
            NotificationEntity inquiry = notificationService.createNotification(
                    USER_ID, "INQUIRY_RECEIVED", NotificationPriority.HIGH,
                    "問い合わせが届きました", "本文", "CHAT_MESSAGE", 5001L,
                    NotificationScopeType.TEAM, 5L, "/notifications", 2L);

            // Then: 作られず（null）、保存もされない（遷移先の値は可視性判定を緩めない）
            assertThat(inquiry).isNull();
            verify(notificationRepository, never()).save(any(NotificationEntity.class));
        }
    }

    // ========================================
    // createNotification（organizationId あり版）
    // ========================================

    @Nested
    @DisplayName("createNotification_organizationId")
    class CreateNotificationWithOrganizationId {

        @Test
        @DisplayName("organizationId あり_通知が組織IDつきで保存される")
        void organizationIdあり_通知が組織IDつきで保存される() {
            // Given
            Long organizationId = 99L;
            given(notificationRepository.save(any(NotificationEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));

            // When
            NotificationEntity result = notificationService.createNotification(
                    USER_ID, "ORG_ANNOUNCEMENT", NotificationPriority.NORMAL,
                    "組織からのお知らせ", "本文テスト", "ORGANIZATION", 99L,
                    NotificationScopeType.ORGANIZATION, 99L, "/orgs/99/announcements", 3L,
                    organizationId);

            // Then
            assertThat(result).isNotNull();
            assertThat(result.getOrganizationId()).isEqualTo(organizationId);
            assertThat(result.getUserId()).isEqualTo(USER_ID);
            verify(notificationRepository).save(any(NotificationEntity.class));
        }

        @Test
        @DisplayName("organizationId なし_通知が保存される（後方互換）")
        void organizationIdなし_通知が保存される後方互換() {
            // Given
            given(notificationRepository.save(any(NotificationEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));

            // When（organizationId を受け取らない既存オーバーロードを呼ぶ）
            NotificationEntity result = notificationService.createNotification(
                    USER_ID, "SCHEDULE_REMINDER", NotificationPriority.NORMAL,
                    "リマインド", "出欠未回答です", "SCHEDULE", 10L,
                    NotificationScopeType.TEAM, 5L, "/schedules/10", 2L);

            // Then
            assertThat(result).isNotNull();
            assertThat(result.getOrganizationId()).isNull();
            verify(notificationRepository).save(any(NotificationEntity.class));
        }

        @Test
        @DisplayName("organizationId あり_visibilityDeny_通知作成スキップ")
        void organizationIdあり_visibilityDeny_通知作成スキップ() {
            // Given（visibility 拒否）
            given(visibilityChecker.canView(any(ReferenceType.class), any(), any())).willReturn(false);

            // When
            NotificationEntity result = notificationService.createNotification(
                    USER_ID, "ORG_UPDATE", NotificationPriority.LOW,
                    "組織更新", "本文", "ORGANIZATION", 99L,
                    NotificationScopeType.ORGANIZATION, 99L, "/orgs/99", 3L,
                    99L);

            // Then
            assertThat(result).isNull();
        }
    }

    // ========================================
    // getStats
    // ========================================

    @Nested
    @DisplayName("getStats")
    class GetStats {

        @Test
        @DisplayName("統計取得_正常_統計レスポンス返却")
        void 統計取得_正常_統計レスポンス返却() {
            // Given
            given(notificationRepository.count()).willReturn(100L);
            given(notificationRepository.countByIsReadFalse()).willReturn(30L);
            given(pushSubscriptionRepository.count()).willReturn(15L);

            // When
            NotificationStatsResponse result = notificationService.getStats();

            // Then
            assertThat(result.getTotalNotifications()).isEqualTo(100L);
            assertThat(result.getUnreadCount()).isEqualTo(30L);
            assertThat(result.getReadCount()).isEqualTo(70L);
            assertThat(result.getTotalSubscriptions()).isEqualTo(15L);
        }

        @Test
        @DisplayName("統計取得_データなし_ゼロ返却")
        void 統計取得_データなし_ゼロ返却() {
            // Given
            given(notificationRepository.count()).willReturn(0L);
            given(notificationRepository.countByIsReadFalse()).willReturn(0L);
            given(pushSubscriptionRepository.count()).willReturn(0L);

            // When
            NotificationStatsResponse result = notificationService.getStats();

            // Then
            assertThat(result.getTotalNotifications()).isZero();
            assertThat(result.getUnreadCount()).isZero();
            assertThat(result.getReadCount()).isZero();
            assertThat(result.getTotalSubscriptions()).isZero();
        }

        @Test
        @DisplayName("統計取得_全件既読_readCountがtotalに一致")
        void 統計取得_全件既読_readCountがtotalに一致() {
            // Given
            given(notificationRepository.count()).willReturn(50L);
            given(notificationRepository.countByIsReadFalse()).willReturn(0L);
            given(pushSubscriptionRepository.count()).willReturn(10L);

            // When
            NotificationStatsResponse result = notificationService.getStats();

            // Then
            assertThat(result.getReadCount()).isEqualTo(50L);
            assertThat(result.getUnreadCount()).isZero();
        }
    }
}
