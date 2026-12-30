package com.mannschaft.app.safetycheck;

import com.mannschaft.app.common.NameResolverService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.config.JacksonConfig;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.service.NotificationHelper;
import com.mannschaft.app.notification.service.WebPushPayloadFactory;
import com.mannschaft.app.safetycheck.event.SafetyCheckNotificationEvent;
import com.mannschaft.app.safetycheck.event.SafetyCheckNotificationKind;
import com.mannschaft.app.safetycheck.event.SafetyCheckNotificationListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.params.provider.Arguments.arguments;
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
import static org.mockito.Mockito.times;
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
    /** MessageFormat の特殊文字を含む名前（B-4）。 */
    private static final String SCOPE_NAME = "O'Brien {0} FC";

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
        lenient().when(nameResolverService.resolveTeamNames(anyCollection()))
                .thenReturn(Map.of(SCOPE_ID, SCOPE_NAME));
        lenient().when(nameResolverService.resolveOrganizationNames(anyCollection()))
                .thenReturn(Map.of(SCOPE_ID, SCOPE_NAME));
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

    // ── CMP-261229-0547: 本文に種別と名前を入れる ─────────────────────────

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("namedBodies")
    @DisplayName("B-1/B-2/B-4: 発動・リマインドの本文は、種別と名前が先頭でタイトルが続く（特殊文字はそのまま）")
    void 本文に種別と名前が入る(String locale, SafetyCheckNotificationKind kind, String scopeType, String expected) {
        given(userLocaleCache.getLocales(anyCollection())).willReturn(Map.of(1L, locale));

        listener.onSafetyCheckNotification(event(kind, false, scopeType, 1L));

        assertThat(deliveredBody()).isEqualTo(expected.replace("{name}", SCOPE_NAME).replace("{title}", TITLE));
    }

    static Stream<Arguments> namedBodies() {
        SafetyCheckNotificationKind a = SafetyCheckNotificationKind.ACTIVATED;
        SafetyCheckNotificationKind r = SafetyCheckNotificationKind.REMINDER;
        return Stream.of(
                arguments("ja", a, "TEAM", "チーム「{name}」の安否確認「{title}」が届きました。至急回答をお願いします。"),
                arguments("ja", a, "ORGANIZATION", "組織「{name}」の安否確認「{title}」が届きました。至急回答をお願いします。"),
                arguments("ja", r, "TEAM", "チーム「{name}」の安否確認「{title}」に未回答です。至急回答をお願いします。"),
                arguments("ja", r, "ORGANIZATION", "組織「{name}」の安否確認「{title}」に未回答です。至急回答をお願いします。"),
                arguments("fr", a, "TEAM", "チーム「{name}」の安否確認「{title}」が届きました。至急回答をお願いします。"),
                arguments("en", a, "TEAM", "Team \"{name}\": you have received a safety check: \"{title}\". Please respond urgently."),
                arguments("en", a, "ORGANIZATION", "Organization \"{name}\": you have received a safety check: \"{title}\". Please respond urgently."),
                arguments("en", r, "TEAM", "Team \"{name}\": you have not responded to the safety check: \"{title}\". Please respond urgently."),
                arguments("en", r, "ORGANIZATION", "Organization \"{name}\": you have not responded to the safety check: \"{title}\". Please respond urgently."),
                arguments("de", a, "TEAM", "Team „{name}“: Du hast einen Sicherheitscheck erhalten: „{title}“. Bitte antworte umgehend."),
                arguments("de", a, "ORGANIZATION", "Organisation „{name}“: Du hast einen Sicherheitscheck erhalten: „{title}“. Bitte antworte umgehend."),
                arguments("de", r, "TEAM", "Team „{name}“: Du hast auf den Sicherheitscheck noch nicht geantwortet: „{title}“. Bitte antworte umgehend."),
                arguments("de", r, "ORGANIZATION", "Organisation „{name}“: Du hast auf den Sicherheitscheck noch nicht geantwortet: „{title}“. Bitte antworte umgehend."),
                arguments("es", a, "TEAM", "Equipo «{name}»: has recibido una verificación de seguridad: «{title}». Responde con urgencia."),
                arguments("es", a, "ORGANIZATION", "Organización «{name}»: has recibido una verificación de seguridad: «{title}». Responde con urgencia."),
                arguments("es", r, "TEAM", "Equipo «{name}»: no has respondido a la verificación de seguridad: «{title}». Responde con urgencia."),
                arguments("es", r, "ORGANIZATION", "Organización «{name}»: no has respondido a la verificación de seguridad: «{title}». Responde con urgencia."),
                arguments("ko", a, "TEAM", "팀 「{name}」의 안전 확인 「{title}」이(가) 도착했습니다. 즉시 응답해 주세요."),
                arguments("ko", a, "ORGANIZATION", "조직 「{name}」의 안전 확인 「{title}」이(가) 도착했습니다. 즉시 응답해 주세요."),
                arguments("ko", r, "TEAM", "팀 「{name}」의 안전 확인 「{title}」에 아직 응답하지 않았습니다. 즉시 응답해 주세요."),
                arguments("ko", r, "ORGANIZATION", "조직 「{name}」의 안전 확인 「{title}」에 아직 응답하지 않았습니다. 즉시 응답해 주세요."),
                arguments("zh", a, "TEAM", "团队“{name}”向您发送了安全确认“{title}”，请立即回复。"),
                arguments("zh", a, "ORGANIZATION", "组织“{name}”向您发送了安全确认“{title}”，请立即回复。"),
                arguments("zh", r, "TEAM", "您尚未回复团队“{name}”的安全确认“{title}”，请立即回复。"),
                arguments("zh", r, "ORGANIZATION", "您尚未回复组织“{name}”的安全确认“{title}”，请立即回复。"));
    }

    @Test
    @DisplayName("B-3: 同じ名前のチームと組織から同じタイトルで届いても、本文が異なる")
    void 同名のチームと組織は本文が異なる() {
        listener.onSafetyCheckNotification(event(SafetyCheckNotificationKind.ACTIVATED, false, "TEAM", 1L));
        listener.onSafetyCheckNotification(event(SafetyCheckNotificationKind.ACTIVATED, false, "ORGANIZATION", 1L));

        ArgumentCaptor<String> bodies = ArgumentCaptor.forClass(String.class);
        verify(notificationHelper, times(2)).notifyAllPreAuthorized(any(), any(), any(), any(), bodies.capture(),
                any(), any(), any(), any(), any(), any());
        assertThat(bodies.getAllValues()).doesNotHaveDuplicates().allSatisfy(b -> assertThat(b).contains(SCOPE_NAME));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ja", "en", "de", "es", "ko", "zh"})
    @DisplayName("B-5: 名前100字・タイトル200字でも、本文は1000字以内で、プッシュ通知の本文に名前が全部残る")
    void 長い名前はプッシュ通知に残る(String locale) throws Exception {
        String longName = "名".repeat(100);
        given(nameResolverService.resolveOrganizationNames(anyCollection())).willReturn(Map.of(SCOPE_ID, longName));
        given(userLocaleCache.getLocales(anyCollection())).willReturn(Map.of(1L, locale));
        ObjectMapper objectMapper = new JacksonConfig().objectMapper(Jackson2ObjectMapperBuilder.json());
        WebPushPayloadFactory factory = new WebPushPayloadFactory(objectMapper, "https://app.example.com");

        for (SafetyCheckNotificationKind kind : SafetyCheckNotificationKind.values()) {
            listener.onSafetyCheckNotification(new SafetyCheckNotificationEvent(
                    kind, CHECK_ID, "題".repeat(200), false, "ORGANIZATION", SCOPE_ID, ACTOR_ID, List.of(1L)));
        }

        ArgumentCaptor<String> bodies = ArgumentCaptor.forClass(String.class);
        verify(notificationHelper, times(2)).notifyAllPreAuthorized(any(), any(), any(), any(), bodies.capture(),
                any(), any(), any(), any(), any(), any());
        for (String body : bodies.getAllValues()) {
            assertThat(body.length()).isLessThanOrEqualTo(1000);
            String push = factory.build(NotificationEntity.builder()
                    .id(1L).userId(1L).priority(NotificationPriority.URGENT).title("t").body(body).build());
            assertThat(objectMapper.readTree(push).path("body").asText()).contains(longName);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"absent", "blank", "error"})
    @DisplayName("B-6: 名前を引けない（無い・空・例外）ときは名前なしの文面で全員に届き、「不明な…」は混ざらない")
    void 名前を引けなくても全員に届ける(String mode) {
        switch (mode) {
            case "absent" -> given(nameResolverService.resolveTeamNames(anyCollection())).willReturn(Map.of());
            case "blank" -> given(nameResolverService.resolveTeamNames(anyCollection()))
                    .willReturn(Map.of(SCOPE_ID, " "));
            default -> given(nameResolverService.resolveTeamNames(anyCollection()))
                    .willThrow(new RuntimeException("模擬照会失敗"));
        }
        given(userLocaleCache.getLocales(anyCollection())).willReturn(Map.of(1L, "ja", 2L, "en"));

        listener.onSafetyCheckNotification(event(SafetyCheckNotificationKind.ACTIVATED, false, "TEAM", 1L, 2L));

        verify(notificationHelper).notifyAllPreAuthorized(eq(List.of(1L)), any(), any(), any(),
                eq("「" + TITLE + "」の安否確認が届きました。至急回答をお願いします。"), any(), any(), any(), any(), any(), any());
        verify(notificationHelper).notifyAllPreAuthorized(eq(List.of(2L)), any(), any(), any(),
                eq("You have received a safety check: \"" + TITLE + "\". Please respond urgently."),
                any(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("B-7: 宛先の人数と言語が増えても、名前を引くのは1回だけ")
    void 名前を引くのは1回(String scopeType) {
        given(userLocaleCache.getLocales(anyCollection()))
                .willReturn(Map.of(1L, "ja", 2L, "en", 3L, "de", 4L, "ko", 5L, "zh"));

        listener.onSafetyCheckNotification(
                event(SafetyCheckNotificationKind.ACTIVATED, false, scopeType, 1L, 2L, 3L, 4L, 5L));

        verify(nameResolverService, times("TEAM".equals(scopeType) ? 1 : 0)).resolveTeamNames(anyCollection());
        verify(nameResolverService, times("TEAM".equals(scopeType) ? 0 : 1)).resolveOrganizationNames(anyCollection());
    }

    private String deliveredBody() {
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(notificationHelper).notifyAllPreAuthorized(any(), any(), any(), any(), body.capture(), any(), any(),
                any(), any(), any(), any());
        return body.getValue();
    }
}
