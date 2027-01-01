package com.mannschaft.app.support.test;

import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.context.event.ApplicationEventMulticaster;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/**
 * 発行された確実配信イベントのうち、業務トランザクションが実際に commit されたものだけを数える観測器。
 *
 * <p>受け手（{@code @ModuleEventListener}）の有無に左右されずに発行側を検査する。共有のテスト用 context を割らないよう、
 * Bean を足さず実行中の multicaster へ一時的に登録し、{@link #close()} で必ず外す。</p>
 *
 * <p>確実配信の台帳（{@code RestrictedEventPublicationRegistry#store}）は書き込みトランザクションの外での発行を拒否する。
 * 受け手がまだ無い段階でもその違反を見つけられるよう、同じ条件をここで検査して発行元へ例外を返す。</p>
 */
public final class CommittedEventRecorder<E> implements AutoCloseable {

    private final List<E> committed = new CopyOnWriteArrayList<>();
    private final ApplicationEventMulticaster multicaster;
    private final ApplicationListener<PayloadApplicationEvent<?>> listener;

    /** 他テストの遅れて届くイベントを数えないよう、対象のスコープ・ID に絞る条件を渡す。 */
    public CommittedEventRecorder(ApplicationContext context, Class<E> type, Predicate<E> target) {
        this.multicaster = context.getBean("applicationEventMulticaster", ApplicationEventMulticaster.class);
        // ラムダでは購読する型が消去され、全イベントが届いて ClassCastException になる。匿名クラスで型を残す。
        this.listener = new ApplicationListener<PayloadApplicationEvent<?>>() {
            @Override
            public void onApplicationEvent(PayloadApplicationEvent<?> event) {
                record(event.getPayload(), type, target);
            }
        };
        multicaster.addApplicationListener(listener);
    }

    private void record(Object event, Class<E> type, Predicate<E> target) {
        if (!type.isInstance(event)) {
            return;
        }
        E payload = type.cast(event);
        if (!target.test(payload)) {
            return;
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("確実配信イベントが書き込みトランザクションの外で発行された: " + payload);
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                committed.add(payload);
            }
        });
    }

    public List<E> events() {
        return List.copyOf(committed);
    }

    @Override
    public void close() {
        multicaster.removeApplicationListener(listener);
    }
}
