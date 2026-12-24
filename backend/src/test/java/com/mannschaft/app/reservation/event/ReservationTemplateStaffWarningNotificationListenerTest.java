package com.mannschaft.app.reservation.event;

import com.mannschaft.app.admin.service.AdminBusinessAlertService;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationService;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * CMP-261216-1048 PR-3 AC3-13: テンプレの担当者の警告の通知リスナー。
 *
 * <ul>
 *   <li>宛先ごとに 1 件。本文の件数は確保できたテンプレの件数。sourceType=RESERVATION・sourceId=null・スコープはチーム。</li>
 *   <li>先の宛先の保存に失敗しても、後の宛先には届く。</li>
 *   <li>slug を解決できない・例外なら遷移先は {@code /notifications}（通知は送る）。</li>
 *   <li>宛先の言語で本文を作る（6 言語の辞書に鍵がある）。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261216-1048 PR-3 テンプレの担当者の警告の通知リスナー")
class ReservationTemplateStaffWarningNotificationListenerTest {

    private static final Long TEAM_ID = 7L;
    private static final String TYPE = "RESERVATION_TEMPLATE_STAFF_UNASSIGNABLE";

    @Mock private NotificationService notificationService;
    @Mock private UserLocaleCache userLocaleCache;
    @Mock private TeamService teamService;
    @Mock private AdminBusinessAlertService adminBusinessAlertService;

    private ReservationTemplateStaffWarningNotificationListener listener;

    @BeforeEach
    void setUp() {
        ReloadableResourceBundleMessageSource messageSource = new ReloadableResourceBundleMessageSource();
        messageSource.setBasenames("classpath:messages");
        messageSource.setDefaultEncoding("UTF-8");
        messageSource.setFallbackToSystemLocale(false);
        listener = new ReservationTemplateStaffWarningNotificationListener(
                notificationService, messageSource, userLocaleCache, teamService, adminBusinessAlertService);
        given(userLocaleCache.getLocale(anyLong())).willReturn("ja");
        given(teamService.getSlugById(TEAM_ID)).willReturn("team-a");
    }

    @Test
    @DisplayName("宛先ごとに 1 件、本文に確保できた件数、遷移先はチームの予約画面")
    void onePerRecipient() {
        listener.onUnassignable(event(List.of(1L, 2L), 3));

        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(notificationService).createNotification(eq(1L), eq(TYPE), eq(NotificationPriority.NORMAL),
                title.capture(), body.capture(), eq("RESERVATION"), isNull(), eq(NotificationScopeType.TEAM),
                eq(TEAM_ID), eq("/teams/team-a/reservations"), isNull());
        verify(notificationService).createNotification(eq(2L), eq(TYPE), any(), any(), any(), any(), isNull(), any(),
                any(), any(), isNull());
        assertThat(title.getValue()).isNotBlank().doesNotContain("notification.");
        assertThat(body.getValue()).contains("3").contains("担当なし");
    }

    @Test
    @DisplayName("宛先の言語で本文を作る（英語）")
    void localized() {
        given(userLocaleCache.getLocale(1L)).willReturn("en");
        listener.onUnassignable(event(List.of(1L), 2));
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(notificationService).createNotification(eq(1L), eq(TYPE), any(), any(), body.capture(), any(), any(),
                any(), any(), any(), any());
        assertThat(body.getValue()).contains("2").doesNotContain("担当");
    }

    @Test
    @DisplayName("先の宛先の保存に失敗しても、後の宛先には届く")
    void failureIsolatedPerRecipient() {
        given(notificationService.createNotification(eq(1L), anyString(), any(), any(), any(), any(), any(), any(),
                any(), any(), any())).willThrow(new IllegalStateException("保存の失敗"));

        listener.onUnassignable(event(List.of(1L, 2L), 1));

        verify(notificationService).createNotification(eq(2L), eq(TYPE), any(), any(), any(), any(), any(), any(),
                any(), any(), any());
    }

    @Test
    @DisplayName("slug の解決が例外・null なら遷移先は /notifications（通知は送る）")
    void slugFailure_fallsBack() {
        given(teamService.getSlugById(TEAM_ID)).willThrow(new IllegalStateException("slug"));
        listener.onUnassignable(event(List.of(1L), 1));
        // 例外を投げるスタブの上書きは do 形式で（given 形式だと上書きの時点でスタブが呼ばれて投げる）
        org.mockito.BDDMockito.willReturn(null).given(teamService).getSlugById(TEAM_ID);
        listener.onUnassignable(event(List.of(2L), 1));

        verify(notificationService, times(1)).createNotification(eq(1L), eq(TYPE), any(), any(), any(), any(), any(),
                any(), any(), eq("/notifications"), any());
        verify(notificationService, times(1)).createNotification(eq(2L), eq(TYPE), any(), any(), any(), any(), any(),
                any(), any(), eq("/notifications"), any());
    }

    private static ReservationTemplateStaffUnassignableEvent event(List<Long> recipients, int templates) {
        List<UUID> ids = new java.util.ArrayList<>();
        for (int i = 0; i < templates; i++) {
            ids.add(UUID.randomUUID());
        }
        return new ReservationTemplateStaffUnassignableEvent(TEAM_ID, recipients, ids);
    }
}
