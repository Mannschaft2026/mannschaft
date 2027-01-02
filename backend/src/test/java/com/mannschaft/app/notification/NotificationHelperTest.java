package com.mannschaft.app.notification;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.service.NotificationDispatchService;
import com.mannschaft.app.notification.service.NotificationHelper;
import com.mannschaft.app.notification.service.NotificationService;
import org.junit.jupiter.api.AfterEach;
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
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link NotificationHelper} の単体テスト。
 * 各モジュールからの通知作成・配信ファサードを検証する。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("NotificationHelper 単体テスト")
class NotificationHelperTest {

    @Mock
    private NotificationService notificationService;

    @Mock
    private NotificationDispatchService dispatchService;

    /**
     * F00 Phase F セキュリティガード用の visibility checker (mock)。
     * 既存テストは「visibility 通過済み」を前提とした配信ロジック検証なので、
     * デフォルトで全ユーザー allow とする。
     */
    @Mock
    private ContentVisibilityChecker visibilityChecker;

    /**
     * {@link NotificationHelper#notifyAllLocalized} が受信者ごとの locale を
     * 一括解決するために用いる（N+1 防止の検証対象）。
     */
    @Mock
    private UserLocaleCache userLocaleCache;

    @InjectMocks
    private NotificationHelper notificationHelper;

    @BeforeEach
    void setUpVisibilityCheckerDefaults() {
        // sourceType=SCHEDULE は ReferenceType.SCHEDULE に解決され
        // canView が呼ばれる。既存テストの主旨はガード対象外なので allow 固定。
        given(visibilityChecker.canView(any(ReferenceType.class), any(), any())).willReturn(true);
    }

    // ========================================
    // テスト用定数・ヘルパー
    // ========================================

    private static final Long USER_ID = 1L;
    private static final Long ACTOR_ID = 2L;
    private static final String NOTIFICATION_TYPE = "SCHEDULE_REMINDER";
    private static final String TITLE = "リマインド";
    private static final String BODY = "出欠未回答です";
    private static final String SOURCE_TYPE = "SCHEDULE";
    private static final Long SOURCE_ID = 10L;
    private static final Long SCOPE_ID = 5L;
    private static final String ACTION_URL = "/schedules/10";

    private NotificationEntity createNotificationEntity() {
        return NotificationEntity.builder()
                .userId(USER_ID)
                .notificationType(NOTIFICATION_TYPE)
                .priority(NotificationPriority.NORMAL)
                .title(TITLE)
                .body(BODY)
                .sourceType(SOURCE_TYPE)
                .sourceId(SOURCE_ID)
                .scopeType(NotificationScopeType.TEAM)
                .scopeId(SCOPE_ID)
                .actionUrl(ACTION_URL)
                .actorId(ACTOR_ID)
                .build();
    }

    // ========================================
    // notify (デフォルト優先度)
    // ========================================

    @Nested
    @DisplayName("notify (デフォルト優先度)")
    class NotifyDefault {

        @Test
        @DisplayName("単一通知_正常_作成と配信が実行される")
        void 単一通知_正常_作成と配信が実行される() {
            // Given
            NotificationEntity entity = createNotificationEntity();

            given(notificationService.createNotification(
                    USER_ID, NOTIFICATION_TYPE, NotificationPriority.NORMAL,
                    TITLE, BODY, SOURCE_TYPE, SOURCE_ID,
                    NotificationScopeType.TEAM, SCOPE_ID, ACTION_URL, ACTOR_ID))
                    .willReturn(entity);

            // When
            notificationHelper.notify(USER_ID, NOTIFICATION_TYPE, TITLE, BODY,
                    SOURCE_TYPE, SOURCE_ID, NotificationScopeType.TEAM, SCOPE_ID,
                    ACTION_URL, ACTOR_ID);

            // Then
            verify(notificationService).createNotification(
                    USER_ID, NOTIFICATION_TYPE, NotificationPriority.NORMAL,
                    TITLE, BODY, SOURCE_TYPE, SOURCE_ID,
                    NotificationScopeType.TEAM, SCOPE_ID, ACTION_URL, ACTOR_ID);
            verify(dispatchService).dispatch(entity);
        }
    }

    // ========================================
    // notify (優先度指定)
    // ========================================

    @Nested
    @DisplayName("notifyAfterCommitのDB作成と配信投入の境界")
    class NotifyAfterCommit {
        @AfterEach
        void 同期状態を残さない() {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.clearSynchronization();
            }
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        private void beginSynchronization() {
            assertThat(TransactionSynchronizationManager.isSynchronizationActive()).isFalse();
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            TransactionSynchronizationManager.initSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(true);
        }

        private NotificationEntity stubNotification() {
            var entity = createNotificationEntity();
            given(notificationService.createNotification(USER_ID, NOTIFICATION_TYPE, NotificationPriority.NORMAL,
                    TITLE, BODY, SOURCE_TYPE, SOURCE_ID, NotificationScopeType.TEAM, SCOPE_ID, ACTION_URL, ACTOR_ID))
                    .willReturn(entity);
            return entity;
        }

        private void notifyAfterCommit() {
            notificationHelper.notifyAfterCommit(USER_ID, NOTIFICATION_TYPE, TITLE, BODY,
                    SOURCE_TYPE, SOURCE_ID, NotificationScopeType.TEAM, SCOPE_ID, ACTION_URL, ACTOR_ID);
        }

        @Test
        void 実TXなしは同じ引数で即配信する() {
            var entity = stubNotification();
            notifyAfterCommit();
            verify(dispatchService).dispatch(entity);
        }

        @Test
        void commit前は配信せずcommit成立後に一度投入する() {
            var entity = stubNotification();
            beginSynchronization();
            notifyAfterCommit();
            verifyNoInteractions(dispatchService);
            var synchronizations = TransactionSynchronizationManager.getSynchronizations();
            assertThat(synchronizations).hasSize(1);
            synchronizations.forEach(TransactionSynchronization::afterCommit);
            verify(dispatchService, times(1)).dispatch(entity);
        }

        @Test
        void rollbackでは配信を投入しない() {
            stubNotification();
            beginSynchronization();
            notifyAfterCommit();
            TransactionSynchronizationManager.getSynchronizations().forEach(
                    sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            verifyNoInteractions(dispatchService);
        }

        @Test
        void visibility拒否では同期登録も配信もしない() {
            beginSynchronization();
            notifyAfterCommit();
            assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
            verifyNoInteractions(dispatchService);
        }

        @Test
        void 実TXがあるのに同期がなければDB作成前に拒否する() {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            assertThatThrownBy(this::notifyAfterCommit).isInstanceOf(IllegalStateException.class)
                    .hasMessage("notification transaction synchronization is required");
            verifyNoInteractions(notificationService, dispatchService);
        }

        @Test
        void commit後投入失敗は原因付きERRORを残し再throwしない() {
            var entity = stubNotification();
            var failure = new java.util.concurrent.RejectedExecutionException("owned dispatch rejection");
            doThrow(failure).when(dispatchService).dispatch(entity);
            Logger logger = (Logger) LoggerFactory.getLogger(NotificationHelper.class);
            var appender = new ListAppender<ILoggingEvent>();
            appender.start();
            logger.addAppender(appender);
            try {
                beginSynchronization();
                notifyAfterCommit();
                assertThatCode(() -> TransactionSynchronizationManager.getSynchronizations()
                        .forEach(TransactionSynchronization::afterCommit)).doesNotThrowAnyException();
                assertThat(appender.list).anySatisfy(event -> {
                    assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                    assertThat(event.getFormattedMessage()).contains("notificationId=", "userId=1", NOTIFICATION_TYPE);
                    assertThat(event.getThrowableProxy().getClassName()).isEqualTo(failure.getClass().getName());
                });
            } finally {
                logger.detachAppender(appender);
                appender.stop();
            }
        }
    }

    @Nested
    @DisplayName("notify (優先度指定)")
    class NotifyWithPriority {

        @Test
        @DisplayName("優先度指定通知_URGENT_指定優先度で作成される")
        void 優先度指定通知_URGENT_指定優先度で作成される() {
            // Given
            NotificationEntity entity = createNotificationEntity();

            given(notificationService.createNotification(
                    USER_ID, NOTIFICATION_TYPE, NotificationPriority.URGENT,
                    TITLE, BODY, SOURCE_TYPE, SOURCE_ID,
                    NotificationScopeType.TEAM, SCOPE_ID, ACTION_URL, ACTOR_ID))
                    .willReturn(entity);

            // When
            notificationHelper.notify(USER_ID, NOTIFICATION_TYPE, NotificationPriority.URGENT,
                    TITLE, BODY, SOURCE_TYPE, SOURCE_ID,
                    NotificationScopeType.TEAM, SCOPE_ID, ACTION_URL, ACTOR_ID);

            // Then
            verify(notificationService).createNotification(
                    USER_ID, NOTIFICATION_TYPE, NotificationPriority.URGENT,
                    TITLE, BODY, SOURCE_TYPE, SOURCE_ID,
                    NotificationScopeType.TEAM, SCOPE_ID, ACTION_URL, ACTOR_ID);
            verify(dispatchService).dispatch(entity);
        }
    }

    // ========================================
    // notifyAll (デフォルト優先度)
    // ========================================

    @Nested
    @DisplayName("notifyAll (デフォルト優先度)")
    class NotifyAllDefault {

        @Test
        @DisplayName("一括通知_複数ユーザー_全員に通知が送信される")
        void 一括通知_複数ユーザー_全員に通知が送信される() {
            // Given
            List<Long> userIds = List.of(1L, 2L, 3L);
            NotificationEntity entity = createNotificationEntity();

            given(notificationService.createNotification(
                    any(), eq(NOTIFICATION_TYPE), eq(NotificationPriority.NORMAL),
                    eq(TITLE), eq(BODY), eq(SOURCE_TYPE), eq(SOURCE_ID),
                    eq(NotificationScopeType.TEAM), eq(SCOPE_ID), eq(ACTION_URL), eq(ACTOR_ID)))
                    .willReturn(entity);

            // When
            notificationHelper.notifyAll(userIds, NOTIFICATION_TYPE, TITLE, BODY,
                    SOURCE_TYPE, SOURCE_ID, NotificationScopeType.TEAM, SCOPE_ID,
                    ACTION_URL, ACTOR_ID);

            // Then
            verify(notificationService, times(3)).createNotification(
                    any(), eq(NOTIFICATION_TYPE), eq(NotificationPriority.NORMAL),
                    eq(TITLE), eq(BODY), eq(SOURCE_TYPE), eq(SOURCE_ID),
                    eq(NotificationScopeType.TEAM), eq(SCOPE_ID), eq(ACTION_URL), eq(ACTOR_ID));
            verify(dispatchService, times(3)).dispatch(entity);
        }

        @Test
        @DisplayName("一括通知_空リスト_通知なし")
        void 一括通知_空リスト_通知なし() {
            // Given
            List<Long> userIds = List.of();

            // When
            notificationHelper.notifyAll(userIds, NOTIFICATION_TYPE, TITLE, BODY,
                    SOURCE_TYPE, SOURCE_ID, NotificationScopeType.TEAM, SCOPE_ID,
                    ACTION_URL, ACTOR_ID);

            // Then
            verify(notificationService, never()).createNotification(
                    any(), any(), any(NotificationPriority.class),
                    any(), any(), any(), any(),
                    any(), any(), any(), any());
            verify(dispatchService, never()).dispatch(any());
        }

        @Test
        @DisplayName("一括通知_一部失敗_残りは継続して送信される")
        void 一括通知_一部失敗_残りは継続して送信される() {
            // Given
            List<Long> userIds = List.of(1L, 2L, 3L);
            NotificationEntity entity = createNotificationEntity();

            // 1人目は成功、2人目は失敗、3人目は成功
            given(notificationService.createNotification(
                    eq(1L), eq(NOTIFICATION_TYPE), eq(NotificationPriority.NORMAL),
                    eq(TITLE), eq(BODY), eq(SOURCE_TYPE), eq(SOURCE_ID),
                    eq(NotificationScopeType.TEAM), eq(SCOPE_ID), eq(ACTION_URL), eq(ACTOR_ID)))
                    .willReturn(entity);
            given(notificationService.createNotification(
                    eq(2L), eq(NOTIFICATION_TYPE), eq(NotificationPriority.NORMAL),
                    eq(TITLE), eq(BODY), eq(SOURCE_TYPE), eq(SOURCE_ID),
                    eq(NotificationScopeType.TEAM), eq(SCOPE_ID), eq(ACTION_URL), eq(ACTOR_ID)))
                    .willThrow(new RuntimeException("通知作成失敗"));
            given(notificationService.createNotification(
                    eq(3L), eq(NOTIFICATION_TYPE), eq(NotificationPriority.NORMAL),
                    eq(TITLE), eq(BODY), eq(SOURCE_TYPE), eq(SOURCE_ID),
                    eq(NotificationScopeType.TEAM), eq(SCOPE_ID), eq(ACTION_URL), eq(ACTOR_ID)))
                    .willReturn(entity);

            // When
            notificationHelper.notifyAll(userIds, NOTIFICATION_TYPE, TITLE, BODY,
                    SOURCE_TYPE, SOURCE_ID, NotificationScopeType.TEAM, SCOPE_ID,
                    ACTION_URL, ACTOR_ID);

            // Then - 3人全員分のcreateNotificationが呼ばれ、成功した2人分のdispatchが実行される
            verify(notificationService, times(3)).createNotification(
                    any(), eq(NOTIFICATION_TYPE), eq(NotificationPriority.NORMAL),
                    eq(TITLE), eq(BODY), eq(SOURCE_TYPE), eq(SOURCE_ID),
                    eq(NotificationScopeType.TEAM), eq(SCOPE_ID), eq(ACTION_URL), eq(ACTOR_ID));
            verify(dispatchService, times(2)).dispatch(entity);
        }
    }

    // ========================================
    // notifyAll (優先度指定)
    // ========================================

    @Nested
    @DisplayName("notifyAll (優先度指定)")
    class NotifyAllWithPriority {

        @Test
        @DisplayName("優先度指定一括通知_HIGH_指定優先度で全員に送信される")
        void 優先度指定一括通知_HIGH_指定優先度で全員に送信される() {
            // Given
            List<Long> userIds = List.of(1L, 2L);
            NotificationEntity entity = createNotificationEntity();

            given(notificationService.createNotification(
                    any(), eq(NOTIFICATION_TYPE), eq(NotificationPriority.HIGH),
                    eq(TITLE), eq(BODY), eq(SOURCE_TYPE), eq(SOURCE_ID),
                    eq(NotificationScopeType.TEAM), eq(SCOPE_ID), eq(ACTION_URL), eq(ACTOR_ID)))
                    .willReturn(entity);

            // When
            notificationHelper.notifyAll(userIds, NOTIFICATION_TYPE, NotificationPriority.HIGH,
                    TITLE, BODY, SOURCE_TYPE, SOURCE_ID,
                    NotificationScopeType.TEAM, SCOPE_ID, ACTION_URL, ACTOR_ID);

            // Then
            verify(notificationService, times(2)).createNotification(
                    any(), eq(NOTIFICATION_TYPE), eq(NotificationPriority.HIGH),
                    eq(TITLE), eq(BODY), eq(SOURCE_TYPE), eq(SOURCE_ID),
                    eq(NotificationScopeType.TEAM), eq(SCOPE_ID), eq(ACTION_URL), eq(ACTOR_ID));
            verify(dispatchService, times(2)).dispatch(entity);
        }
    }

    // ========================================
    // notifyAllLocalized (受信者別 locale 一括通知: 前段フィルタ ＋ locale 一括解決)
    // ========================================
    //
    // 注記(2026-08-14訂正): 「notify 逐次ループは可視性フィルタを迂回し情報漏洩する」という
    // 当初の検分判断は誤りだった。NotificationService#createNotification が単発経路でも
    // canView による可視性ガードを担保しているため、notify 直呼びループでも漏洩は無かった。
    // notifyAllLocalized の filterAccessibleRecipients はその前段に置かれる多層防御の一層であり、
    // 主目的は「閲覧不可ユーザー分の本文組み立て・createNotification 呼び出しを無駄に行わないこと」
    // である。以下のテストも「可視性が無いと漏洩する」ではなく「前段フィルタで除外される」という
    // 実態に合わせた名称・説明にしてある。

    @Nested
    @DisplayName("notifyAllLocalized (受信者別 locale 一括通知)")
    class NotifyAllLocalized {

        @Test
        @DisplayName("canView が false の受信者は前段フィルタで除外され createNotification が呼ばれない")
        void canViewがfalseの受信者は前段フィルタで除外される() {
            // Given: userId=2 のみ canView=false（前段の filterAccessibleRecipients で除外される）
            given(visibilityChecker.canView(eq(ReferenceType.SCHEDULE), eq(SOURCE_ID), eq(1L))).willReturn(true);
            given(visibilityChecker.canView(eq(ReferenceType.SCHEDULE), eq(SOURCE_ID), eq(2L))).willReturn(false);
            given(visibilityChecker.canView(eq(ReferenceType.SCHEDULE), eq(SOURCE_ID), eq(3L))).willReturn(true);
            given(userLocaleCache.getLocales(any())).willReturn(Map.of(1L, "ja", 3L, "ja"));
            given(notificationService.createNotification(
                    any(), eq(NOTIFICATION_TYPE), eq(NotificationPriority.NORMAL), eq(TITLE), eq(BODY),
                    eq(SOURCE_TYPE), eq(SOURCE_ID),
                    eq(NotificationScopeType.TEAM), eq(SCOPE_ID), eq(ACTION_URL), eq(ACTOR_ID)))
                    .willReturn(createNotificationEntity());

            // When
            notificationHelper.notifyAllLocalized(List.of(1L, 2L, 3L), NOTIFICATION_TYPE,
                    SOURCE_TYPE, SOURCE_ID, NotificationScopeType.TEAM, SCOPE_ID,
                    ACTION_URL, ACTOR_ID,
                    (userId, locale) -> new NotificationHelper.LocalizedMessage(TITLE, BODY));

            // Then: canView=false だった userId=2 は前段フィルタで除外され createNotification が一切呼ばれない
            verify(notificationService, never()).createNotification(
                    eq(2L), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
            // canView=true の 1L・3L は作られる
            verify(notificationService, times(1)).createNotification(
                    eq(1L), eq(NOTIFICATION_TYPE), eq(NotificationPriority.NORMAL), eq(TITLE), eq(BODY),
                    eq(SOURCE_TYPE), eq(SOURCE_ID),
                    eq(NotificationScopeType.TEAM), eq(SCOPE_ID), eq(ACTION_URL), eq(ACTOR_ID));
            verify(notificationService, times(1)).createNotification(
                    eq(3L), eq(NOTIFICATION_TYPE), eq(NotificationPriority.NORMAL), eq(TITLE), eq(BODY),
                    eq(SOURCE_TYPE), eq(SOURCE_ID),
                    eq(NotificationScopeType.TEAM), eq(SCOPE_ID), eq(ACTION_URL), eq(ACTOR_ID));
        }

        @Test
        @DisplayName("優先度を指定すると、その優先度で作られる（CMP-261230-0855）")
        void 優先度を指定できる() {
            given(userLocaleCache.getLocales(any())).willReturn(Map.of(1L, "ja"));

            notificationHelper.notifyAllLocalized(List.of(1L), NOTIFICATION_TYPE, NotificationPriority.URGENT,
                    SOURCE_TYPE, SOURCE_ID, NotificationScopeType.TEAM, SCOPE_ID,
                    ACTION_URL, ACTOR_ID,
                    (userId, locale) -> new NotificationHelper.LocalizedMessage(TITLE, BODY));

            verify(notificationService, times(1)).createNotification(
                    eq(1L), eq(NOTIFICATION_TYPE), eq(NotificationPriority.URGENT), eq(TITLE), eq(BODY),
                    eq(SOURCE_TYPE), eq(SOURCE_ID),
                    eq(NotificationScopeType.TEAM), eq(SCOPE_ID), eq(ACTION_URL), eq(ACTOR_ID));
        }

        @Test
        @DisplayName("受信者N人でも locale 解決の bulk クエリ相当呼び出しは1回のみ（N+1防止）")
        void locale解決はgetLocalesを1回だけ呼ぶ() {
            // Given: 5人全員 canView=true
            given(visibilityChecker.canView(any(ReferenceType.class), any(), any())).willReturn(true);
            List<Long> userIds = List.of(1L, 2L, 3L, 4L, 5L);
            given(userLocaleCache.getLocales(anyCollection())).willReturn(
                    Map.of(1L, "ja", 2L, "en", 3L, "ja", 4L, "en", 5L, "ja"));
            given(notificationService.createNotification(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .willReturn(createNotificationEntity());

            // When
            notificationHelper.notifyAllLocalized(userIds, NOTIFICATION_TYPE,
                    SOURCE_TYPE, SOURCE_ID, NotificationScopeType.TEAM, SCOPE_ID,
                    ACTION_URL, ACTOR_ID,
                    (userId, locale) -> new NotificationHelper.LocalizedMessage(TITLE, BODY));

            // Then: 受信者数(5)に比例せず、bulk 解決は1回のみ
            verify(userLocaleCache, times(1)).getLocales(anyCollection());
            verify(userLocaleCache, never()).getLocale(any());
            verify(notificationService, times(5)).createNotification(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("空リストなら getLocales も createNotification も呼ばれない")
        void 空リスト_何も呼ばれない() {
            notificationHelper.notifyAllLocalized(List.of(), NOTIFICATION_TYPE,
                    SOURCE_TYPE, SOURCE_ID, NotificationScopeType.TEAM, SCOPE_ID,
                    ACTION_URL, ACTOR_ID,
                    (userId, locale) -> new NotificationHelper.LocalizedMessage(TITLE, BODY));

            verify(userLocaleCache, never()).getLocales(any());
            verify(notificationService, never()).createNotification(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("1件の失敗が他の受信者を巻き込まない")
        void 一部失敗しても残りは継続して送信される() {
            given(visibilityChecker.canView(any(ReferenceType.class), any(), any())).willReturn(true);
            given(userLocaleCache.getLocales(any())).willReturn(Map.of(1L, "ja", 2L, "ja", 3L, "ja"));
            NotificationEntity entity = createNotificationEntity();
            given(notificationService.createNotification(
                    eq(1L), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .willReturn(entity);
            given(notificationService.createNotification(
                    eq(2L), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .willThrow(new RuntimeException("通知作成失敗"));
            given(notificationService.createNotification(
                    eq(3L), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .willReturn(entity);

            notificationHelper.notifyAllLocalized(List.of(1L, 2L, 3L), NOTIFICATION_TYPE,
                    SOURCE_TYPE, SOURCE_ID, NotificationScopeType.TEAM, SCOPE_ID,
                    ACTION_URL, ACTOR_ID,
                    (userId, locale) -> new NotificationHelper.LocalizedMessage(TITLE, BODY));

            verify(dispatchService, times(2)).dispatch(entity);
        }
    }
}
