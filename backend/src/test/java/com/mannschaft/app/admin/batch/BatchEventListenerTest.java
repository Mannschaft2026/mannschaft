package com.mannschaft.app.admin.batch;

import com.mannschaft.app.admin.batch.event.BatchFailedEvent;
import com.mannschaft.app.admin.entity.BatchJobLogEntity;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.errorreport.ErrorReportSeverity;
import com.mannschaft.app.errorreport.service.ErrorReportAsyncExecutor;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import com.mannschaft.app.role.repository.UserRoleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.context.event.EventListener;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link BatchEventListener} の単体テスト。
 *
 * <p>失敗イベントを受けて、SYSTEM_ADMIN 通知配信（{@link NotificationDeliveryRunner#sendOne}）および
 * F12.5 起票が期待通り呼ばれることを Mockito で検証する。実DB・実TXでの切り離しは
 * {@code BatchNotificationTransactionIT}（Issue #2997 G7-b）が担う。</p>
 */
@DisplayName("BatchEventListener 単体テスト")
class BatchEventListenerTest {

    private NotificationDeliveryRunner notificationDeliveryRunner;
    private UserRoleRepository userRoleRepository;
    private ErrorReportAsyncExecutor errorReportAsyncExecutor;
    private BatchEventListener listener;

    @BeforeEach
    void setUp() {
        notificationDeliveryRunner = mock(NotificationDeliveryRunner.class);
        userRoleRepository = mock(UserRoleRepository.class);
        errorReportAsyncExecutor = mock(ErrorReportAsyncExecutor.class);
        // MessageSource は実物を使う（モックが引数をそのまま返す形だと鍵の欠落もフォーマット崩れも検出できないため）。
        ResourceBundleMessageSource messageSource = new ResourceBundleMessageSource();
        messageSource.setBasenames("messages");
        messageSource.setDefaultEncoding("UTF-8");
        UserLocaleCache userLocaleCache = mock(UserLocaleCache.class);
        given(userLocaleCache.getLocales(any())).willReturn(Map.of());
        listener = new BatchEventListener(
                notificationDeliveryRunner, userRoleRepository, errorReportAsyncExecutor, messageSource, userLocaleCache);
    }

    @Test
    @DisplayName("AC1: 成功の通知は廃止した。リスナーに完了イベントの受け口は無い（成功は batch_job_logs の履歴で見る）")
    void shouldHaveNoCompletionListener() {
        assertThat(BatchEventListener.class.getDeclaredMethods())
                .extracting(Method::getName)
                .as("成功通知の受け口を復活させない")
                .doesNotContain("onCompleted");
        assertThat(Arrays.stream(BatchEventListener.class.getDeclaredFields()).map(f -> f.getName()))
                .doesNotContain("NOTIFICATION_TYPE_BATCH_COMPLETED");
    }

    @Test
    @DisplayName("AC3: 失敗通知の遷移先は FE の実ルート /system-admin/batches で、バッチ名がクエリで渡る（ログ行が無くても有効）")
    void shouldPointActionUrlAtExistingFrontendRoute() throws Exception {
        given(userRoleRepository.findSystemAdminUserIds()).willReturn(List.of(10L));

        listener.onFailed(new BatchFailedEvent("sample-foo", BatchJobLogEntity.builder().build(),
                new RuntimeException("x"), Instant.now()));
        listener.onFailed(new BatchFailedEvent("a b/c", null, new RuntimeException("x"), Instant.now()));

        List<NotificationDeliveryRequest> sent = sentRequests(2);
        assertThat(sent.get(0).actionUrl()).isEqualTo("/system-admin/batches?job=sample-foo");
        assertThat(sent.get(1).actionUrl()).as("log=null でも有効・名前は URL エンコード")
                .isEqualTo("/system-admin/batches?job=a+b%2Fc");
        assertThat(BatchEventListener.actionUrl(null)).isEqualTo("/system-admin/batches");
        assertThat(sent.get(0).actionUrl()).doesNotContain("batch-jobs");

        // 遷移先の FE ページが実在すること（死んだ URL を再発させない）。frontend が見えない実行環境では検査しない。
        Path page = Paths.get("..", "frontend", "app", "pages", "system-admin", "batches.vue");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isDirectory(Paths.get("..", "frontend", "app", "pages")));
        assertThat(page).as("通知の遷移先ページ").exists();
    }

    @Test
    @DisplayName("onFailed で F12.5 起票と HIGH 通知が走る")
    void shouldRecordErrorAndNotifyOnFailed() {
        given(userRoleRepository.findSystemAdminUserIds()).willReturn(List.of(10L));

        BatchJobLogEntity log = BatchJobLogEntity.builder().build();
        RuntimeException cause = new RuntimeException("kaboom!");
        BatchFailedEvent event = new BatchFailedEvent("sample-foo", log, cause, Instant.now());

        listener.onFailed(event);

        verify(errorReportAsyncExecutor).recordBackendException(
                org.mockito.ArgumentMatchers.eq(cause),
                org.mockito.ArgumentMatchers.eq("batch://sample-foo"),
                org.mockito.ArgumentMatchers.eq("system-batch"),
                isNull(),
                isNull(),
                org.mockito.ArgumentMatchers.eq(ErrorReportSeverity.HIGH));

        NotificationDeliveryRequest request = sentRequests(1).get(0);
        assertThat(request.recipientUserId()).isEqualTo(10L);
        assertThat(request.notificationType()).isEqualTo(BatchEventListener.NOTIFICATION_TYPE_BATCH_FAILED);
        assertThat(request.priority()).isEqualTo(NotificationPriority.HIGH);
        assertThat(request.title()).contains("sample-foo");
        assertThat(request.body()).contains("kaboom");
        assertThat(request.scopeType()).isEqualTo(NotificationScopeType.SYSTEM);
    }

    @Test
    @DisplayName("AC2: 失敗通知の宛先は findSystemAdminUserIds の全員だけ（1人1件）。F12.5 起票も1回")
    void shouldNotifyExactlySystemAdmins() {
        given(userRoleRepository.findSystemAdminUserIds()).willReturn(List.of(10L, 20L));

        listener.onFailed(new BatchFailedEvent("sample-foo", BatchJobLogEntity.builder().build(),
                new RuntimeException("x"), Instant.now()));

        assertThat(sentRequests(2)).extracting(NotificationDeliveryRequest::recipientUserId)
                .containsExactly(10L, 20L);
        verify(userRoleRepository).findSystemAdminUserIds();
        verify(errorReportAsyncExecutor, times(1)).recordBackendException(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("SYSTEM_ADMIN が 0 名でも例外を出さず、通知は0件・F12.5 起票は行う")
    void shouldNotThrowWhenNoAdmins() {
        given(userRoleRepository.findSystemAdminUserIds()).willReturn(List.of());
        BatchJobLogEntity log = BatchJobLogEntity.builder().build();

        listener.onFailed(new BatchFailedEvent("sample-foo", log, new RuntimeException("x"), Instant.now()));

        verify(notificationDeliveryRunner, never()).sendOne(any());
        verify(errorReportAsyncExecutor, times(1)).recordBackendException(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("管理者1人への配送が失敗しても、残りの管理者への配送を続ける")
    void shouldIsolateFailurePerAdmin() {
        given(userRoleRepository.findSystemAdminUserIds()).willReturn(List.of(10L, 20L, 30L));
        willThrow(new IllegalStateException("配送失敗（検証用）"))
                .given(notificationDeliveryRunner).sendOne(
                        org.mockito.ArgumentMatchers.argThat(r -> r != null && Long.valueOf(10L).equals(r.recipientUserId())));
        BatchJobLogEntity log = BatchJobLogEntity.builder().build();

        listener.onFailed(new BatchFailedEvent("sample-foo", log, new RuntimeException("x"), Instant.now()));

        // 失敗対象(10)への到達も含めて、3 人分すべてに試行している。
        verify(notificationDeliveryRunner, times(3)).sendOne(any());
    }

    @Test
    @DisplayName("原因が null の失敗は「(no cause)」を本文にする")
    void shouldUseNoCauseWhenCauseIsNull() {
        given(userRoleRepository.findSystemAdminUserIds()).willReturn(List.of(10L));

        listener.onFailed(new BatchFailedEvent("sample-foo", BatchJobLogEntity.builder().build(), null, Instant.now()));

        assertThat(sentRequests(1).get(0).body()).contains("(no cause)");
    }

    @Test
    @DisplayName("原因のメッセージが null なら例外クラス名を本文にする")
    void shouldUseClassNameWhenMessageIsNull() {
        given(userRoleRepository.findSystemAdminUserIds()).willReturn(List.of(10L));

        listener.onFailed(new BatchFailedEvent("sample-foo", BatchJobLogEntity.builder().build(),
                new IllegalStateException(), Instant.now()));

        assertThat(sentRequests(1).get(0).body()).contains("IllegalStateException");
    }

    @Test
    @DisplayName("原因メッセージは200字ちょうどまでそのまま、201字は200字に切り詰める")
    void shouldTruncateCauseAtBoundary() {
        given(userRoleRepository.findSystemAdminUserIds()).willReturn(List.of(10L));
        String exactly200 = "a".repeat(200);
        String over201 = "b".repeat(200) + "c";

        listener.onFailed(new BatchFailedEvent("n", BatchJobLogEntity.builder().build(),
                new RuntimeException(exactly200), Instant.now()));
        listener.onFailed(new BatchFailedEvent("n", BatchJobLogEntity.builder().build(),
                new RuntimeException(over201), Instant.now()));

        List<NotificationDeliveryRequest> sent = sentRequests(2);
        assertThat(sent.get(0).body()).contains(exactly200);
        assertThat(sent.get(1).body()).contains("b".repeat(200)).doesNotContain("c");
    }

    @Test
    @DisplayName("TX 境界の宣言: 素の @EventListener ではなく @Async(event-pool) + AFTER_COMMIT(fallbackExecution=true)")
    void shouldDeclareAfterCommitBoundary() throws NoSuchMethodException {
        for (Method m : List.of(
                BatchEventListener.class.getMethod("onFailed", BatchFailedEvent.class))) {
            assertThat(m.getAnnotation(EventListener.class)).as(m.getName() + " は素の @EventListener にしない").isNull();
            TransactionalEventListener tel = m.getAnnotation(TransactionalEventListener.class);
            assertThat(tel).as(m.getName()).isNotNull();
            assertThat(tel.phase()).isEqualTo(TransactionPhase.AFTER_COMMIT);
            assertThat(tel.fallbackExecution()).isTrue();
            Async async = m.getAnnotation(Async.class);
            assertThat(async).as(m.getName()).isNotNull();
            assertThat(async.value()).isEqualTo("event-pool");
        }
    }

    private List<NotificationDeliveryRequest> sentRequests(int expected) {
        ArgumentCaptor<NotificationDeliveryRequest> captor = ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, times(expected)).sendOne(captor.capture());
        return captor.getAllValues();
    }
}
