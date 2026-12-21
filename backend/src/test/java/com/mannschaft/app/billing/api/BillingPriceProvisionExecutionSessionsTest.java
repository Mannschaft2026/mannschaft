package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingPriceProvisionHeartbeatService;
import com.mannschaft.app.billing.api.dto.PriceRevisionResponse;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Stripe待機とは独立したheartbeatと、所有喪失時の通信停止・原子的完了を固定する。 */
class BillingPriceProvisionExecutionSessionsTest {
    private final UUID revisionId = UUID.randomUUID();
    private final BillingPriceProvisionHeartbeatService heartbeat = mock(BillingPriceProvisionHeartbeatService.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    private final AtomicReference<Runnable> periodic = new AtomicReference<>();

    private BillingPriceProvisionExecutionSessions sessions(boolean enabled) {
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        if (enabled) {
            when(heartbeat.renew(revisionId, 7L)).thenReturn(true);
            doAnswer(invocation -> {
                periodic.set(invocation.getArgument(0));
                return null;
            }).when(scheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), eq(TimeUnit.SECONDS));
        }
        return new BillingPriceProvisionExecutionSessions(heartbeat, transactions, enabled, () -> scheduler);
    }

    @Test
    void heartbeat_APIから版の順で独立更新する() {
        List<String> calls = new ArrayList<>();
        var sessions = sessions(true);
        when(heartbeat.renew(revisionId, 7L)).thenAnswer(invocation -> {
            calls.add("revision");
            return true;
        });
        var api = new BillingPriceProvisionExecutionSessions.ApiLease(() -> {
            calls.add("api");
            return true;
        }, response -> calls.add("response"));

        try (var session = sessions.start(revisionId, 7L, api)) {
            periodic.get().run();
            session.checkOwnership();
        }

        assertThat(calls).containsExactly("api", "revision", "api", "revision", "api", "revision");
        verify(scheduler).shutdown();
    }

    @Test
    void 失権_版heartbeatと終局保存へ進まない() {
        var sessions = sessions(true);
        AtomicBoolean owner = new AtomicBoolean(true);
        AtomicBoolean completed = new AtomicBoolean();
        var api = new BillingPriceProvisionExecutionSessions.ApiLease(owner::get, response -> completed.set(true));
        try (var session = sessions.start(revisionId, 7L, api)) {
            owner.set(false);
            assertThatThrownBy(session::checkOwnership)
                    .isInstanceOf(BillingPriceProvisionExecutionSessions.OwnershipLostException.class);
            assertThatThrownBy(() -> session.complete(() -> {
                completed.set(true);
                return null;
            })).isInstanceOf(BillingPriceProvisionExecutionSessions.OwnershipLostException.class);
        }
        assertThat(completed).isFalse();
        verify(heartbeat).renew(revisionId, 7L);
        verify(transactions, never()).commit(any());
    }

    @Test
    void 終局状態と応答を一度のcommitで保存する() {
        var sessions = sessions(true);
        List<String> calls = new ArrayList<>();
        doAnswer(invocation -> {
            calls.add("commit");
            return null;
        }).when(transactions).commit(any());
        PriceRevisionResponse expected = PriceRevisionResponse.builder().id(revisionId).build();
        var api = new BillingPriceProvisionExecutionSessions.ApiLease(() -> true,
                response -> calls.add("response"));
        try (var session = sessions.start(revisionId, 7L, api)) {
            assertThat(session.complete(() -> {
                calls.add("state");
                return expected;
            })).isSameAs(expected);
            periodic.get().run();
        }
        assertThat(calls).containsExactly("state", "response", "commit");
        verify(heartbeat, org.mockito.Mockito.times(2)).renew(revisionId, 7L);
        verify(scheduler).shutdown();
    }

    @Test
    void OFF_既存経路を保ちheartbeatを開始しない() {
        var sessions = sessions(false);
        AtomicBoolean responseSaved = new AtomicBoolean();
        var api = new BillingPriceProvisionExecutionSessions.ApiLease(() -> {
            throw new AssertionError("無効期間にleaseを更新しない");
        }, response -> responseSaved.set(true));
        try (var session = sessions.start(revisionId, 7L, api)) {
            session.checkOwnership();
            session.complete(() -> PriceRevisionResponse.builder().id(revisionId).build());
        }
        assertThat(responseSaved).isTrue();
        verify(heartbeat, never()).renew(any(), anyLong());
        verify(scheduler, never()).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any());
    }

    @Test
    void 通信待機中も別スレッドのheartbeatが進む() throws Exception {
        var sessions = sessions(true);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        try (var session = sessions.start(revisionId, 7L, null)) {
            var call = worker.submit(() -> session.callStripe(() -> {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("通信待機の解除に失敗しました");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return "stripe-response";
            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            periodic.get().run();
            verify(heartbeat, org.mockito.Mockito.atLeast(3)).renew(revisionId, 7L);
            release.countDown();
            assertThat(call.get(5, TimeUnit.SECONDS)).isEqualTo("stripe-response");
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }
}
