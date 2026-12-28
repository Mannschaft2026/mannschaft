package com.mannschaft.app.safetycheck;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationHelper;
import com.mannschaft.app.safetycheck.event.SafetyCheckNotificationEvent;
import com.mannschaft.app.safetycheck.event.SafetyCheckNotificationKind;
import com.mannschaft.app.safetycheck.event.SafetyCheckNotificationListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.support.ResourceBundleMessageSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * {@link SafetyCheckNotificationListener} の単体テスト（CMP-261226-0027 AC-8 / AC-14）。
 *
 * <p>文面は本番のメッセージファイルで組み立てる。実 DB での宛先の照合は {@link SafetyCheckNotificationCommittedIT}。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SafetyCheckNotificationListener 単体テスト")
class SafetyCheckNotificationListenerTest {

    private static final Long CHECK_ID = 1L;
    private static final Long SCOPE_ID = 10L;
    private static final Long ACTOR_ID = 99L;
    private static final String TITLE = "It's 地震 {0}";

    @Mock
    private NotificationHelper notificationHelper;

    @Mock
    private UserLocaleCache userLocaleCache;

    @Mock
    private NameResolverService nameResolverService;

    private SafetyCheckNotificationListener listener;

    @BeforeEach
    void setUp() {
        ResourceBundleMessageSource messageSource = new ResourceBundleMessageSource();
        messageSource.setBasename("messages");
        messageSource.setDefaultEncoding("UTF-8");
        messageSource.setFallbackToSystemLocale(false);
        listener = new SafetyCheckNotificationListener(
                notificationHelper, userLocaleCache, messageSource, nameResolverService);
        lenient().when(nameResolverService.resolveScopeSlug(anyString(), anyLong())).thenReturn("my-scope");
        lenient().when(userLocaleCache.getLocales(anyCollection())).thenReturn(Map.of(1L, "ja", 2L, "ja"));
    }

    private static SafetyCheckNotificationEvent event(SafetyCheckNotificationKind kind, boolean drill,
                                                      String scopeType, Long... recipients) {
        return new SafetyCheckNotificationEvent(
                kind, CHECK_ID, TITLE, drill, scopeType, SCOPE_ID, ACTOR_ID, List.of(recipients));
    }

    @ParameterizedTest
    @CsvSource({
            "ACTIVATED, SAFETY_CHECK, TEAM, 緊急安否確認, /teams/my-scope/safety?check=1",
            "ACTIVATED, SAFETY_CHECK, ORGANIZATION, 緊急安否確認, /organizations/my-scope/safety?check=1",
            "REMINDER, SAFETY_CHECK_REMINDER, TEAM, 安否確認リマインド, /teams/my-scope/safety?check=1"})
    @DisplayName("発動・リマインドとも、緊急の優先度と実在の画面へのリンクで一括配送する")
    void 種別と画面リンク(SafetyCheckNotificationKind kind, String type, String scopeType, String title, String url) {
        listener.onSafetyCheckNotification(event(kind, false, scopeType, 1L, 2L));

        verify(notificationHelper).notifyAllPreAuthorized(eq(List.of(1L, 2L)), eq(type),
                eq(NotificationPriority.URGENT), eq(title), anyString(), eq("SAFETY_CHECK"), eq(CHECK_ID),
                eq(NotificationScopeType.valueOf(scopeType)), eq(SCOPE_ID), eq(url), eq(ACTOR_ID));
        verifyNoMoreInteractions(notificationHelper);
    }

    @ParameterizedTest
    @CsvSource({"ja,【訓練】", "en,[Drill]", "de,[Übung]", "es,[Simulacro]", "ko,[훈련]", "zh,【演练】"})
    @DisplayName("訓練は件名に各言語の印が付き、本文に確認のタイトルがそのまま入る")
    void 訓練の印は各言語(String locale, String mark) {
        given(userLocaleCache.getLocales(anyCollection())).willReturn(Map.of(1L, locale));

        listener.onSafetyCheckNotification(event(SafetyCheckNotificationKind.ACTIVATED, true, "TEAM", 1L));

        verify(notificationHelper).notifyAllPreAuthorized(eq(List.of(1L)), eq("SAFETY_CHECK"),
                eq(NotificationPriority.URGENT), startsWith(mark), contains(TITLE), eq("SAFETY_CHECK"), eq(CHECK_ID),
                eq(NotificationScopeType.TEAM), eq(SCOPE_ID), anyString(), eq(ACTOR_ID));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ja", "en", "de", "es", "ko", "zh", "fr"})
    @DisplayName("リマインドの本文にも確認のタイトルがそのまま入る（受付中が複数あっても、どれへの催促か分かる）")
    void リマインドの本文にタイトルが入る(String locale) {
        given(userLocaleCache.getLocales(anyCollection())).willReturn(Map.of(1L, locale));

        listener.onSafetyCheckNotification(event(SafetyCheckNotificationKind.REMINDER, false, "TEAM", 1L));

        verify(notificationHelper).notifyAllPreAuthorized(eq(List.of(1L)), eq("SAFETY_CHECK_REMINDER"),
                eq(NotificationPriority.URGENT), anyString(), contains(TITLE), eq("SAFETY_CHECK"), eq(CHECK_ID),
                eq(NotificationScopeType.TEAM), eq(SCOPE_ID), anyString(), eq(ACTOR_ID));
    }

    @Test
    @DisplayName("受信者を言語ごとにまとめ、1つの言語の失敗は他の言語の配送を止めず、呼び出し元にも伝わらない")
    void 言語ごとの失敗は隔離される() {
        given(userLocaleCache.getLocales(anyCollection())).willReturn(Map.of(1L, "ja", 2L, "en", 3L, "ja"));
        given(notificationHelper.notifyAllPreAuthorized(eq(List.of(1L, 3L)), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any())).willThrow(new RuntimeException("模擬配送失敗"));

        assertThatCode(() -> listener.onSafetyCheckNotification(
                event(SafetyCheckNotificationKind.ACTIVATED, false, "TEAM", 1L, 2L, 3L))).doesNotThrowAnyException();

        verify(notificationHelper).notifyAllPreAuthorized(eq(List.of(2L)), eq("SAFETY_CHECK"),
                eq(NotificationPriority.URGENT), eq("Emergency safety check"), contains(TITLE), eq("SAFETY_CHECK"), eq(CHECK_ID),
                eq(NotificationScopeType.TEAM), eq(SCOPE_ID), anyString(), eq(ACTOR_ID));
    }

    @Test
    @DisplayName("言語を引けないときは既定の言語（日本語）で全員に届ける")
    void 言語の照会失敗でも届ける() {
        given(userLocaleCache.getLocales(anyCollection())).willThrow(new RuntimeException("模擬照会失敗"));

        listener.onSafetyCheckNotification(event(SafetyCheckNotificationKind.ACTIVATED, false, "TEAM", 1L, 2L));

        verify(notificationHelper).notifyAllPreAuthorized(eq(List.of(1L, 2L)), eq("SAFETY_CHECK"),
                eq(NotificationPriority.URGENT), eq("緊急安否確認"), anyString(), eq("SAFETY_CHECK"), eq(CHECK_ID),
                eq(NotificationScopeType.TEAM), eq(SCOPE_ID), anyString(), eq(ACTOR_ID));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("リンク先の slug が引けないとき（なし・例外）はリンクなしで届ける")
    void リンク先が無くても届ける(boolean throwsException) {
        if (throwsException) {
            given(nameResolverService.resolveScopeSlug("TEAM", SCOPE_ID)).willThrow(new RuntimeException("模擬照会失敗"));
        } else {
            given(nameResolverService.resolveScopeSlug("TEAM", SCOPE_ID)).willReturn(null);
        }

        listener.onSafetyCheckNotification(event(SafetyCheckNotificationKind.ACTIVATED, false, "TEAM", 1L, 2L));

        verify(notificationHelper).notifyAllPreAuthorized(eq(List.of(1L, 2L)), any(), any(), any(), any(), any(), any(),
                any(), any(), isNull(), any());
    }

    @Test
    @DisplayName("宛先が0人なら何もしない")
    void 宛先0人() {
        listener.onSafetyCheckNotification(event(SafetyCheckNotificationKind.REMINDER, false, "TEAM"));

        verifyNoInteractions(notificationHelper, userLocaleCache, nameResolverService);
    }
}
