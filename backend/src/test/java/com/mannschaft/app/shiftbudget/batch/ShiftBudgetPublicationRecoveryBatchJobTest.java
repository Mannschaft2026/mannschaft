package com.mannschaft.app.shiftbudget.batch;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator.RecoveryCursor;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator.RecoveryPage;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ShiftBudgetPublicationRecoveryBatchJobTest {

    private static final Instant NOW = Instant.parse("2026-12-08T09:00:00Z");
    private static final Instant CUTOFF = Instant.parse("2026-12-08T08:55:00Z");

    private final ShiftBudgetPublicationCoordinator coordinator = mock(ShiftBudgetPublicationCoordinator.class);
    private final Clock fixedClock = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void 毎分の定期入口は新規受付と独立し運用起動と分散排他を持つ() throws Exception {
        var method = ShiftBudgetPublicationRecoveryBatchJob.class.getMethod("run");
        assertThat(method.getAnnotation(Scheduled.class).cron()).isEqualTo("0 * * * * ?");
        assertThat(method.getAnnotation(SchedulerLock.class).name()).isEqualTo("ShiftBudgetPublicationRecoveryBatchJob");
        assertThat(method.getAnnotation(BatchEndpoint.class).name()).isEqualTo("shiftbudget-publication-recovery");
        var policy = method.getAnnotation(BackgroundFeaturePolicy.class);
        assertThat(policy.mode()).isEqualTo(BackgroundFeatureMode.ALWAYS);
        assertThat(policy.gateKeys()).isEmpty();
        assertThat(ShiftBudgetPublicationRecoveryBatchJob.class.getAnnotation(ConditionalOnProperty.class)).isNull();
    }

    @Test
    void ページあたりの取得上限は25件で一度に二ページまで処理する() {
        var afterFirst = mock(RecoveryCursor.class);
        var afterSecond = mock(RecoveryCursor.class);
        when(coordinator.recoverPage(CUTOFF, 25)).thenReturn(page(afterFirst));
        when(coordinator.recoverPage(afterFirst, 25)).thenReturn(page(afterSecond));
        when(coordinator.recoverPage(afterSecond, 25)).thenReturn(page(null));
        var job = new ShiftBudgetPublicationRecoveryBatchJob(coordinator, fixedClock);
        var order = inOrder(coordinator);

        job.run();

        order.verify(coordinator).recoverPage(CUTOFF, 25);
        order.verify(coordinator).recoverPage(afterFirst, 25);
        verifyNoMoreInteractions(coordinator);

        job.run();

        order.verify(coordinator).recoverPage(afterSecond, 25);
        verifyNoMoreInteractions(coordinator);
    }

    @Test
    void 部分失敗は後続ページを処理して続き位置を保存してから報告する() {
        var afterFirst = mock(RecoveryCursor.class);
        var afterSecond = mock(RecoveryCursor.class);
        var firstFailure = new IllegalStateException("予算試行Aの解放が失敗");
        var secondFailure = new IllegalStateException("予算試行Bの解放が失敗");
        when(coordinator.recoverPage(CUTOFF, 25)).thenReturn(page(afterFirst, firstFailure));
        when(coordinator.recoverPage(afterFirst, 25)).thenReturn(page(afterSecond, secondFailure));
        when(coordinator.recoverPage(afterSecond, 25)).thenReturn(page(null));
        var job = new ShiftBudgetPublicationRecoveryBatchJob(coordinator, fixedClock);

        assertThatIllegalStateException().isThrownBy(job::run).withCause(firstFailure)
                .satisfies(failure -> assertThat(failure.getSuppressed()).containsExactly(secondFailure));
        job.run();

        var order = inOrder(coordinator);
        order.verify(coordinator).recoverPage(CUTOFF, 25);
        order.verify(coordinator).recoverPage(afterFirst, 25);
        order.verify(coordinator).recoverPage(afterSecond, 25);
        verifyNoMoreInteractions(coordinator);
    }

    @Test
    void 次ページ取得例外は最後に保存した継続位置を失わない() {
        var continuation = mock(RecoveryCursor.class);
        var queryFailure = new IllegalStateException("DB接続が中断");
        when(coordinator.recoverPage(CUTOFF, 25)).thenReturn(page(continuation));
        when(coordinator.recoverPage(continuation, 25)).thenThrow(queryFailure).thenReturn(page(null));
        var job = new ShiftBudgetPublicationRecoveryBatchJob(coordinator, fixedClock);

        assertThatIllegalStateException().isThrownBy(job::run).withCause(queryFailure);
        job.run();

        var order = inOrder(coordinator);
        order.verify(coordinator).recoverPage(CUTOFF, 25);
        order.verify(coordinator, times(2)).recoverPage(continuation, 25);
        verifyNoMoreInteractions(coordinator);
    }

    @Test
    void 走査完了後とプロセス再起動後は新しい期限でDBの先頭から再開する() {
        var continuation = mock(RecoveryCursor.class);
        Instant nextNow = NOW.plusSeconds(60);
        Instant nextCutoff = CUTOFF.plusSeconds(60);
        Instant restartCutoff = CUTOFF.plusSeconds(120);
        var clock = mock(Clock.class);
        when(clock.instant()).thenReturn(NOW, nextNow);
        when(coordinator.recoverPage(CUTOFF, 25)).thenReturn(page(null));
        when(coordinator.recoverPage(nextCutoff, 25)).thenReturn(page(continuation));
        when(coordinator.recoverPage(continuation, 25)).thenReturn(page(continuation));
        when(coordinator.recoverPage(restartCutoff, 25)).thenReturn(page(null));
        var running = new ShiftBudgetPublicationRecoveryBatchJob(coordinator, clock);

        running.run();
        running.run();
        new ShiftBudgetPublicationRecoveryBatchJob(coordinator, Clock.fixed(NOW.plusSeconds(120), ZoneOffset.UTC)).run();

        var order = inOrder(coordinator);
        order.verify(coordinator).recoverPage(CUTOFF, 25);
        order.verify(coordinator).recoverPage(nextCutoff, 25);
        order.verify(coordinator).recoverPage(continuation, 25);
        order.verify(coordinator).recoverPage(restartCutoff, 25);
        verifyNoMoreInteractions(coordinator);
    }

    private static RecoveryPage page(RecoveryCursor next, RuntimeException... failures) {
        return new RecoveryPage(Optional.ofNullable(next), List.of(failures));
    }
}
