package com.mannschaft.app.notification;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.notification.dto.NotificationResponse;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationPreferenceRepository;
import com.mannschaft.app.notification.repository.NotificationTypePreferenceRepository;
import com.mannschaft.app.notification.repository.PushSubscriptionRepository;
import com.mannschaft.app.notification.service.NotificationDispatchService;
import com.mannschaft.app.notification.service.NotificationPreferenceService;
import com.mannschaft.app.notification.service.PushSubscriptionService;
import com.mannschaft.app.notification.service.WebPushPayloadFactory;
import com.mannschaft.app.notification.service.WebPushService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.util.List;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261124-0159 PR-N: 通知の送出抑止（F00 §20.3.1・§20.5.5 の {@code /user/queue/notifications}・AC-0159-35）。
 *
 * <p>送り元が非公開チームで受信者がそのチームの正式メンバー以上でない通知は、WebSocket（{@code /user/queue/notifications}）
 * にも Web Push にも送出しない。確認通知の強制配信でも送らない。受信者の資格判定なので門の区分 (b)
 * （{@link ScopeContentAccessGate#isBeyondTeamContentCap}・{@link ScopeContentAccessGate#findUserIdsBeyondTeamContentCap}）。
 * 公開側・TEAM 以外は従来どおり。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261124-0159 PR-N: 通知の送出抑止（AC-0159-35）")
class NotificationDispatchTeamContentCapTest {

    private static final Long TEAM_ID = 5L;

    @Mock private PushSubscriptionService pushSubscriptionService;
    @Mock private NotificationPreferenceService preferenceService;
    @Mock private SimpMessagingTemplate messagingTemplate;
    @Mock private NotificationMapper notificationMapper;
    @Mock private WebPushService webPushService;
    @Mock private WebPushPayloadFactory webPushPayloadFactory;
    @Mock private NotificationPreferenceRepository preferenceRepository;
    @Mock private NotificationTypePreferenceRepository typePreferenceRepository;
    @Mock private PushSubscriptionRepository pushSubscriptionRepository;
    @Mock private ContentVisibilityChecker visibilityChecker;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private NotificationDispatchService dispatchService;

    @BeforeEach
    void setUp() {
        given(visibilityChecker.canView(any(ReferenceType.class), any(), any())).willReturn(true);
        given(preferenceService.isNotificationEnabled(any(), anyString(), any())).willReturn(true);
        given(preferenceService.isTypeEnabled(any(), anyString())).willReturn(true);
        given(notificationMapper.toNotificationResponse(any())).willReturn(NotificationResponse.builder().build());
        given(pushSubscriptionService.listSubscriptions(any())).willReturn(List.of());
    }

    private static NotificationEntity notification(Long userId, NotificationScopeType scopeType, Long scopeId,
                                                   String type) {
        return NotificationEntity.builder()
                .userId(userId).notificationType(type).title("t").body("b")
                .sourceType("SYSTEM").scopeType(scopeType).scopeId(scopeId).build();
    }

    @Test
    @DisplayName("V-0159-35-1: 送り元が非公開チームで受信者が正式メンバー未満なら、WebSocket・Push とも送らない（確認通知の強制配信でも）")
    void 上限を越える受信者には送出しない() {
        given(scopeContentAccessGate.isBeyondTeamContentCap(10L, TEAM_ID, "TEAM")).willReturn(true);

        dispatchService.dispatch(notification(10L, NotificationScopeType.TEAM, TEAM_ID, "BULLETIN_THREAD_CREATED"));
        dispatchService.dispatch(notification(10L, NotificationScopeType.TEAM, TEAM_ID, "CONFIRMABLE_NOTIFICATION"));

        verify(messagingTemplate, never()).convertAndSendToUser(any(), any(), any());
        verify(pushSubscriptionService, never()).listSubscriptions(any());
    }

    @Test
    @DisplayName("V-0159-35-2: 正式メンバー以上・TEAM 以外のスコープには従来どおり送る")
    void 権限ありとTEAM以外は従来どおり送る() {
        given(scopeContentAccessGate.isBeyondTeamContentCap(11L, TEAM_ID, "TEAM")).willReturn(false);

        dispatchService.dispatch(notification(11L, NotificationScopeType.TEAM, TEAM_ID, "BULLETIN_THREAD_CREATED"));
        dispatchService.dispatch(notification(12L, NotificationScopeType.PERSONAL, null, "TEAM_MEMBERS_ONLY_TRANSITION"));

        verify(messagingTemplate).convertAndSendToUser(eq("11"), eq("/queue/notifications"), any());
        verify(messagingTemplate).convertAndSendToUser(eq("12"), eq("/queue/notifications"), any());
        verify(scopeContentAccessGate, never()).isBeyondTeamContentCap(eq(12L), any(), any());
    }

    @Test
    @DisplayName("V-0159-35-3: チャンク配信は上限を越える受信者だけを一括判定で外す（判定はチャンクにつき 1 回）")
    void チャンク配信は上限を越える受信者だけを外す() {
        given(scopeContentAccessGate.findUserIdsBeyondTeamContentCap(eq(TEAM_ID), any())).willReturn(Set.of(21L));

        dispatchService.dispatchBatch(List.of(
                notification(20L, NotificationScopeType.TEAM, TEAM_ID, "BULLETIN_THREAD_CREATED"),
                notification(21L, NotificationScopeType.TEAM, TEAM_ID, "BULLETIN_THREAD_CREATED"),
                notification(22L, NotificationScopeType.TEAM, TEAM_ID, "BULLETIN_THREAD_CREATED")));

        verify(messagingTemplate).convertAndSendToUser(eq("20"), eq("/queue/notifications"), any());
        verify(messagingTemplate).convertAndSendToUser(eq("22"), eq("/queue/notifications"), any());
        verify(messagingTemplate, never()).convertAndSendToUser(eq("21"), any(), any());
        verify(scopeContentAccessGate).findUserIdsBeyondTeamContentCap(eq(TEAM_ID), any());
    }

    @Test
    @DisplayName("V-0159-35-4: チャンクに先頭と異なるチームの行が混ざったら、その行は送らない（一括判定の対象外は fail-closed）")
    void 異なるチームの行は送らない() {
        given(scopeContentAccessGate.findUserIdsBeyondTeamContentCap(eq(TEAM_ID), any())).willReturn(Set.of());

        dispatchService.dispatchBatch(List.of(
                notification(30L, NotificationScopeType.TEAM, TEAM_ID, "BULLETIN_THREAD_CREATED"),
                notification(31L, NotificationScopeType.TEAM, 99L, "BULLETIN_THREAD_CREATED")));

        verify(messagingTemplate).convertAndSendToUser(eq("30"), eq("/queue/notifications"), any());
        verify(messagingTemplate, never()).convertAndSendToUser(eq("31"), any(), any());
    }
}
