package com.mannschaft.app.onboarding;



import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryResult;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import com.mannschaft.app.onboarding.entity.OnboardingProgressEntity;
import com.mannschaft.app.onboarding.event.OnboardingReminderNotificationEvent;
import com.mannschaft.app.onboarding.event.OnboardingReminderNotificationListener;
import com.mannschaft.app.onboarding.repository.OnboardingProgressRepository;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.team.service.TeamService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Issue #2834 / CMP-056 第1群ロットA — {@link OnboardingReminderNotificationListener} のユニットテスト。
 *
 * <p><b>複数受信者</b>側の金型（型確立PR #2910 の {@code EventAdvanceNoticeNotificationListener} と同型）
 * の番人。AC-3「1受信者の失敗が他受信者の通知を消さない」を、配送失敗・組み立て失敗の両方について
 * 検証する。是正前は同一トランザクション内でループしていたため、1件の DB 例外が rollback-only を残し、
 * catch して続行した他受信者の通知もコミット時にまとめて消えていた。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OnboardingReminderNotificationListener ユニットテスト")
class OnboardingReminderNotificationListenerTest {

    private static final Long SCOPE_ID = 10L;
    private static final Long USER_A = 101L;
    private static final Long USER_B = 102L;
    private static final Long USER_C = 103L;

    @Mock
    private NotificationDeliveryRunner notificationDeliveryRunner;

    @Mock
    private OnboardingProgressRepository progressRepository;

    @Mock
    private UserLocaleCache userLocaleCache;

    @Mock
    private MessageSource messageSource;

    /** 陣 A2b AC6: 期限超過通知の管理者宛先解決（role ドメインの照会 Service）。 */
    @Mock
    private RoleService roleService;

    @Mock
    private NameResolverService nameResolverService;

    @Mock
    private TeamService teamService;

    @Mock
    private OrganizationService organizationService;

    private OnboardingReminderNotificationListener listener;

    @BeforeEach
    void setUp() {
        listener = new OnboardingReminderNotificationListener(
                notificationDeliveryRunner, progressRepository, userLocaleCache, messageSource, roleService,
                nameResolverService, teamService, organizationService);
        lenient().when(userLocaleCache.getLocales(any())).thenReturn(Map.of());
        lenient().when(messageSource.getMessage(anyString(), any(), anyString(), any(Locale.class)))
                .thenAnswer(inv -> inv.getArgument(2));
        lenient().when(notificationDeliveryRunner.sendOne(any()))
                .thenReturn(NotificationDeliveryResult.DELIVERED);
    }

    private OnboardingReminderNotificationEvent event(String scopeType) {
        return new OnboardingReminderNotificationEvent(scopeType, SCOPE_ID, List.of(
                new OnboardingReminderNotificationEvent.Recipient(USER_A, 1L),
                new OnboardingReminderNotificationEvent.Recipient(USER_B, 2L),
                new OnboardingReminderNotificationEvent.Recipient(USER_C, 3L)));
    }

    @Test
    @DisplayName("受信者数ぶん sendOne が1件ずつ呼ばれ、locale はバルク解決される（N+1防止）")
    void 受信者数ぶんsendOneが1件ずつ呼ばれる() {
        listener.onOnboardingReminderNotification(event("TEAM"));

        verify(userLocaleCache, times(1)).getLocales(any());
        verify(userLocaleCache, never()).getLocale(anyLong());

        ArgumentCaptor<NotificationDeliveryRequest> captor =
                ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(3)).sendOne(captor.capture());
        assertThat(captor.getAllValues()).extracting(NotificationDeliveryRequest::recipientUserId)
                .containsExactlyInAnyOrder(USER_A, USER_B, USER_C);
        NotificationDeliveryRequest first = captor.getAllValues().get(0);
        assertThat(first.notificationType()).isEqualTo("ONBOARDING_REMINDER");
        assertThat(first.sourceType()).isEqualTo("ONBOARDING");
        assertThat(first.sourceId()).isEqualTo(1L);
        assertThat(first.scopeType()).isEqualTo(NotificationScopeType.TEAM);
        assertThat(first.scopeId()).isEqualTo(SCOPE_ID);
        assertThat(first.actionUrl()).isEqualTo("/my/onboarding");
        assertThat(first.actorId()).isNull();
    }

    @Test
    @DisplayName("scopeType が TEAM 以外なら通知スコープは ORGANIZATION になる（是正前の分岐を維持）")
    void 組織スコープではORGANIZATIONになる() {
        listener.onOnboardingReminderNotification(event("ORGANIZATION"));

        ArgumentCaptor<NotificationDeliveryRequest> captor =
                ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(3)).sendOne(captor.capture());
        assertThat(captor.getAllValues()).allMatch(
                r -> r.scopeType() == NotificationScopeType.ORGANIZATION);
    }

    @Test
    @DisplayName("AC-3: 1受信者の配送例外が他受信者の配送を止めない")
    void 一人の配送失敗が他を巻き添えにしない() {
        willThrow(new RuntimeException("模擬配送失敗")).given(notificationDeliveryRunner)
                .sendOne(argThat(r -> r != null && USER_B.equals(r.recipientUserId())));

        listener.onOnboardingReminderNotification(event("TEAM"));

        ArgumentCaptor<NotificationDeliveryRequest> captor =
                ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(3)).sendOne(captor.capture());
        assertThat(captor.getAllValues()).extracting(NotificationDeliveryRequest::recipientUserId)
                .containsExactlyInAnyOrder(USER_A, USER_B, USER_C);
    }

    @Test
    @DisplayName("AC-3: 1受信者の組み立て例外も他受信者を巻き添えにしない（組み立ても受信者単位で隔離）")
    void 一人の組み立て失敗が他を巻き添えにしない() {
        // 2人目（受信者B）ぶんの本文組み立てだけを失敗させる。
        given(messageSource.getMessage(eq("notification.onboarding.reminder.body"),
                any(), anyString(), any(Locale.class)))
                .willAnswer(inv -> inv.getArgument(2))
                .willThrow(new RuntimeException("模擬組み立て失敗"))
                .willAnswer(inv -> inv.getArgument(2));

        listener.onOnboardingReminderNotification(event("TEAM"));

        ArgumentCaptor<NotificationDeliveryRequest> captor =
                ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(2)).sendOne(captor.capture());
        assertThat(captor.getAllValues()).extracting(NotificationDeliveryRequest::recipientUserId)
                .containsExactlyInAnyOrder(USER_A, USER_C);
    }

    @Test
    @DisplayName("AC-4: visibility deny（null 復帰）は例外扱いせず、後続受信者の配送も続く")
    void denyは例外扱いされず後続も続く() {
        given(notificationDeliveryRunner.sendOne(
                argThat(r -> r != null && USER_B.equals(r.recipientUserId())))).willReturn(NotificationDeliveryResult.VISIBILITY_DENIED);

        assertThatCode(() -> listener.onOnboardingReminderNotification(event("TEAM")))
                .doesNotThrowAnyException();

        verify(notificationDeliveryRunner, times(3)).sendOne(any());
    }

    @Test
    @DisplayName("locale のバルク解決が失敗しても既定 locale で全員ぶん配送を続ける（PR #2873 の挙動を維持）")
    void バルクロケール解決失敗でも配送は続く() {
        given(userLocaleCache.getLocales(any())).willThrow(new RuntimeException("locale一括解決失敗"));

        listener.onOnboardingReminderNotification(event("TEAM"));

        verify(notificationDeliveryRunner, times(3)).sendOne(any());
    }

    @Test
    @DisplayName("受信者が空なら配送は一切試みられない")
    void 受信者が空なら何もしない() {
        listener.onOnboardingReminderNotification(
                new OnboardingReminderNotificationEvent("TEAM", SCOPE_ID, List.of()));

        verifyNoInteractions(notificationDeliveryRunner, userLocaleCache);
    }

    // ------------------------------------------------------------------
    // Kind ごとの分岐（手動経路とバッチ経路の一本化で新設された3分岐）
    // ------------------------------------------------------------------

    private static final LocalDateTime DEADLINE_A = LocalDateTime.of(2026, 6, 1, 9, 0);
    private static final LocalDateTime DEADLINE_C = LocalDateTime.of(2026, 7, 15, 9, 0);

    private OnboardingReminderNotificationEvent event(
            OnboardingReminderNotificationEvent.Kind kind, String scopeType) {
        return new OnboardingReminderNotificationEvent(kind, scopeType, SCOPE_ID, List.of(
                new OnboardingReminderNotificationEvent.Recipient(USER_A, 1L),
                new OnboardingReminderNotificationEvent.Recipient(USER_B, 2L),
                new OnboardingReminderNotificationEvent.Recipient(USER_C, 3L)));
    }

    private OnboardingProgressEntity progress(Long id, LocalDateTime deadlineAt) {
        return OnboardingProgressEntity.builder()
                .id(id)
                .deadlineAt(deadlineAt)
                .build();
    }

    @Test
    @DisplayName("DEADLINE_APPROACHING: 進捗を読み直して期限日を本文に埋める")
    void 期限前リマインドは本文に期限日が入る() {
        given(progressRepository.findAllById(any())).willReturn(List.of(
                progress(1L, DEADLINE_A),
                progress(2L, DEADLINE_A),
                progress(3L, DEADLINE_C)));

        listener.onOnboardingReminderNotification(
                event(OnboardingReminderNotificationEvent.Kind.DEADLINE_APPROACHING, "TEAM"));

        ArgumentCaptor<NotificationDeliveryRequest> captor =
                ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(3)).sendOne(captor.capture());
        assertThat(captor.getAllValues()).allMatch(
                r -> "ONBOARDING_REMINDER".equals(r.notificationType()));
        NotificationDeliveryRequest forUserA = captor.getAllValues().stream()
                .filter(r -> USER_A.equals(r.recipientUserId())).findFirst().orElseThrow();
        assertThat(forUserA.body()).contains("2026年6月1日");
        NotificationDeliveryRequest forUserC = captor.getAllValues().stream()
                .filter(r -> USER_C.equals(r.recipientUserId())).findFirst().orElseThrow();
        assertThat(forUserC.body()).contains("2026年7月15日");
    }

    @Test
    @DisplayName("DEADLINE_APPROACHING: 期限日が読み直せない受信者だけスキップされ、他は配送される")
    void 期限日が取れない受信者だけスキップされる() {
        captureLogs();
        // 受信者B（progressId=2）ぶんだけ読み直し結果に含めない。
        given(progressRepository.findAllById(any())).willReturn(List.of(
                progress(1L, DEADLINE_A),
                progress(3L, DEADLINE_C)));

        listener.onOnboardingReminderNotification(
                event(OnboardingReminderNotificationEvent.Kind.DEADLINE_APPROACHING, "TEAM"));

        ArgumentCaptor<NotificationDeliveryRequest> captor =
                ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(2)).sendOne(captor.capture());
        assertThat(captor.getAllValues()).extracting(NotificationDeliveryRequest::recipientUserId)
                .containsExactlyInAnyOrder(USER_A, USER_C);

        // スキップは failed として集計され、集計ログは ERROR になる。
        List<ILoggingEvent> summaries = summaryEvents();
        assertThat(summaries).hasSize(1);
        assertThat(summaries.get(0).getLevel()).isEqualTo(Level.ERROR);
        assertThat(summaries.get(0).getFormattedMessage()).contains("failed=1");
    }

    @Test
    @DisplayName("OVERDUE: 通知種別が ONBOARDING_OVERDUE に切り替わり、期限日の読み直しはしない")
    void 期限超過通知は種別が切り替わる() {
        listener.onOnboardingReminderNotification(
                event(OnboardingReminderNotificationEvent.Kind.OVERDUE, "TEAM"));

        ArgumentCaptor<NotificationDeliveryRequest> captor =
                ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(3)).sendOne(captor.capture());
        assertThat(captor.getAllValues()).allMatch(
                r -> "ONBOARDING_OVERDUE".equals(r.notificationType()));
        verifyNoInteractions(progressRepository);
    }

    // ------------------------------------------------------------------
    // 陣 A2b AC6（マスター裁可 2026-12-05）: 期限超過通知は本人とスコープ管理者の両方へ
    // ------------------------------------------------------------------

    private static final Long ADMIN_X = 201L;
    private static final Long ADMIN_Y = 202L;

    private OnboardingReminderNotificationEvent overdueFor(String scopeType, Long userId, Long progressId) {
        return new OnboardingReminderNotificationEvent(OnboardingReminderNotificationEvent.Kind.OVERDUE,
                scopeType, SCOPE_ID, List.of(new OnboardingReminderNotificationEvent.Recipient(userId, progressId)));
    }

    @Test
    @DisplayName("AC6: チームの期限超過は本人とチーム管理者の両方へ届き、管理者向けは管理者用の文言になる")
    void 期限超過通知_チーム_本人と管理者の両方へ届く() {
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(ADMIN_X, ADMIN_Y));

        listener.onOnboardingReminderNotification(overdueFor("TEAM", USER_A, 1L));

        ArgumentCaptor<NotificationDeliveryRequest> captor =
                ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(3)).sendOne(captor.capture());
        assertThat(captor.getAllValues()).extracting(NotificationDeliveryRequest::recipientUserId)
                .containsExactlyInAnyOrder(USER_A, ADMIN_X, ADMIN_Y);
        assertThat(captor.getAllValues()).allMatch(
                r -> "ONBOARDING_OVERDUE".equals(r.notificationType())
                        && Long.valueOf(1L).equals(r.sourceId())
                        && r.scopeType() == NotificationScopeType.TEAM);
        NotificationDeliveryRequest forMember = captor.getAllValues().stream()
                .filter(r -> USER_A.equals(r.recipientUserId())).findFirst().orElseThrow();
        NotificationDeliveryRequest forAdmin = captor.getAllValues().stream()
                .filter(r -> ADMIN_X.equals(r.recipientUserId())).findFirst().orElseThrow();
        assertThat(forMember.title()).isEqualTo("オンボーディング期限超過");
        assertThat(forAdmin.title()).isEqualTo("メンバーのオンボーディング期限超過");
        assertThat(forAdmin.body()).isNotEqualTo(forMember.body());
    }

    @Test
    @DisplayName("管理者向け本文にメンバー表示名が入り、遷移先は管理画面（チーム）、本人向けは /my/onboarding")
    void 期限超過通知_管理者向けは表示名と管理画面URL() {
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(ADMIN_X));
        given(nameResolverService.resolveUserFullNames(any())).willReturn(Map.of(USER_A, "山田 太郎"));
        given(teamService.getSlugsByIds(List.of(SCOPE_ID))).willReturn(Map.of(SCOPE_ID, "my-team"));

        listener.onOnboardingReminderNotification(overdueFor("TEAM", USER_A, 1L));

        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(messageSource).getMessage(eq("notification.onboarding.overdueAdmin.body"),
                argsCaptor.capture(), anyString(), any(Locale.class));
        assertThat(argsCaptor.getValue()).containsExactly("山田 太郎");
        ArgumentCaptor<NotificationDeliveryRequest> captor =
                ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(2)).sendOne(captor.capture());
        NotificationDeliveryRequest forAdmin = captor.getAllValues().stream()
                .filter(r -> ADMIN_X.equals(r.recipientUserId())).findFirst().orElseThrow();
        NotificationDeliveryRequest forMember = captor.getAllValues().stream()
                .filter(r -> USER_A.equals(r.recipientUserId())).findFirst().orElseThrow();
        assertThat(forAdmin.actionUrl()).isEqualTo("/teams/my-team/onboarding");
        assertThat(forAdmin.body()).contains("山田 太郎");
        assertThat(forMember.actionUrl()).isEqualTo("/my/onboarding");
    }

    @Test
    @DisplayName("組織スコープの管理者向け遷移先は /organizations/{slug}/onboarding")
    void 期限超過通知_組織の管理者向けURL() {
        given(roleService.getAdminUserIdsByOrganizationId(SCOPE_ID)).willReturn(List.of(ADMIN_Y));
        given(nameResolverService.resolveUserFullNames(any())).willReturn(Map.of(USER_A, "山田 太郎"));
        given(organizationService.getSlugsByIds(List.of(SCOPE_ID))).willReturn(Map.of(SCOPE_ID, "my-org"));

        listener.onOnboardingReminderNotification(overdueFor("ORGANIZATION", USER_A, 1L));

        ArgumentCaptor<NotificationDeliveryRequest> captor =
                ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(2)).sendOne(captor.capture());
        NotificationDeliveryRequest forAdmin = captor.getAllValues().stream()
                .filter(r -> ADMIN_Y.equals(r.recipientUserId())).findFirst().orElseThrow();
        assertThat(forAdmin.actionUrl()).isEqualTo("/organizations/my-org/onboarding");
        verify(teamService, never()).getSlugsByIds(any());
    }

    @Test
    @DisplayName("表示名が取れないときは代替語で本文を作り、配送は止めない")
    void 期限超過通知_表示名が取れなければ代替語() {
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(ADMIN_X));
        given(nameResolverService.resolveUserFullNames(any())).willReturn(Map.of());
        given(teamService.getSlugsByIds(List.of(SCOPE_ID))).willReturn(Map.of(SCOPE_ID, "my-team"));

        listener.onOnboardingReminderNotification(overdueFor("TEAM", USER_A, 1L));

        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(messageSource).getMessage(eq("notification.onboarding.overdueAdmin.body"),
                argsCaptor.capture(), anyString(), any(Locale.class));
        assertThat(argsCaptor.getValue()).containsExactly("メンバー");
        verify(notificationDeliveryRunner, times(2)).sendOne(any());
    }

    @Test
    @DisplayName("AC6: 本人が管理者でもある場合は本人向けの1通だけ（二重に届かない）")
    void 期限超過通知_本人が管理者_二重に届かない() {
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(USER_A, ADMIN_X));

        listener.onOnboardingReminderNotification(overdueFor("TEAM", USER_A, 1L));

        ArgumentCaptor<NotificationDeliveryRequest> captor =
                ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(2)).sendOne(captor.capture());
        assertThat(captor.getAllValues()).extracting(NotificationDeliveryRequest::recipientUserId)
                .containsExactlyInAnyOrder(USER_A, ADMIN_X);
    }

    @Test
    @DisplayName("AC6: 組織スコープの期限超過は組織管理者へ届く（他スコープの管理者解決は呼ばない）")
    void 期限超過通知_組織_組織管理者へ届く() {
        given(roleService.getAdminUserIdsByOrganizationId(SCOPE_ID)).willReturn(List.of(ADMIN_Y));

        listener.onOnboardingReminderNotification(overdueFor("ORGANIZATION", USER_A, 1L));

        ArgumentCaptor<NotificationDeliveryRequest> captor =
                ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(2)).sendOne(captor.capture());
        assertThat(captor.getAllValues()).extracting(NotificationDeliveryRequest::recipientUserId)
                .containsExactlyInAnyOrder(USER_A, ADMIN_Y);
        verify(roleService, never()).getAdminUserIdsByTeamId(anyLong());
    }

    @Test
    @DisplayName("AC6: 期限前リマインド・手動リマインドは従来どおり本人だけ（管理者解決を呼ばない）")
    void 期限前と手動リマインド_管理者へは送らない() {
        listener.onOnboardingReminderNotification(event("TEAM"));

        verify(notificationDeliveryRunner, times(3)).sendOne(any());
        verifyNoInteractions(roleService);
    }

    // ------------------------------------------------------------------
    // 集計ログのレベル（deny=WARN / 例外=ERROR の区別）
    // ------------------------------------------------------------------

    /** 集計ログを識別するための固定文言。 */
    private static final String SUMMARY_MARKER = "オンボーディングリマインド一括配送の結果";

    private Logger listenerLogger;
    private Level originalLevel;
    private ListAppender<ILoggingEvent> logAppender;

    /**
     * 集計ログを捕捉する。
     *
     * <p>ロガーレベルは<b>このテスト自身で明示設定する</b>。{@link ListAppender} はフォークをまたいで
     * ロガーレベルを継承するため、レベルを設定しないと単体実行では拾えて全体実行では拾えない
     * （あるいはその逆の）偽緑になる。</p>
     */
    private void captureLogs() {
        listenerLogger = (Logger) LoggerFactory.getLogger(OnboardingReminderNotificationListener.class);
        originalLevel = listenerLogger.getLevel();
        listenerLogger.setLevel(Level.WARN);
        logAppender = new ListAppender<>();
        logAppender.start();
        listenerLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDownLogCapture() {
        if (listenerLogger != null) {
            listenerLogger.detachAppender(logAppender);
            listenerLogger.setLevel(originalLevel);
            listenerLogger = null;
        }
    }

    private List<ILoggingEvent> summaryEvents() {
        return logAppender.list.stream()
                .filter(e -> e.getMessage() != null && e.getMessage().contains(SUMMARY_MARKER))
                .toList();
    }

    @Test
    @DisplayName("deny のみ（例外ゼロ）なら集計ログは WARN であり ERROR は出ない")
    void denyのみなら集計ログはWARN() {
        captureLogs();
        given(notificationDeliveryRunner.sendOne(any())).willReturn(NotificationDeliveryResult.VISIBILITY_DENIED);

        listener.onOnboardingReminderNotification(event("TEAM"));

        List<ILoggingEvent> summaries = summaryEvents();
        assertThat(summaries).hasSize(1);
        assertThat(summaries.get(0).getLevel()).isEqualTo(Level.WARN);
        assertThat(logAppender.list).noneMatch(e -> e.getLevel() == Level.ERROR);
    }

    @Test
    @DisplayName("例外が1件でもあれば集計ログは ERROR になる")
    void 例外が1件でもあれば集計ログはERROR() {
        captureLogs();
        willThrow(new RuntimeException("模擬配送失敗")).given(notificationDeliveryRunner)
                .sendOne(argThat(r -> r != null && USER_B.equals(r.recipientUserId())));

        listener.onOnboardingReminderNotification(event("TEAM"));

        List<ILoggingEvent> summaries = summaryEvents();
        assertThat(summaries).hasSize(1);
        assertThat(summaries.get(0).getLevel()).isEqualTo(Level.ERROR);
    }

    @Test
    @DisplayName("全件成功なら集計ログ自体が出ない")
    void 全件成功なら集計ログは出ない() {
        captureLogs();

        listener.onOnboardingReminderNotification(event("TEAM"));

        assertThat(summaryEvents()).isEmpty();
    }
}
