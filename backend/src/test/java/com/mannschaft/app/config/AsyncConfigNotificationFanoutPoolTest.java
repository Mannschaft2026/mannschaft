package com.mannschaft.app.config;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159: 非公開化の通知リスナーを載せる {@code notification-fanout-pool} が、満杯のときタスクを捨てず
 * （AbortPolicy の例外で失わず）呼び出し元のスレッドで実行し、飽和回数をメトリクスに残すこと。
 */
@DisplayName("AsyncConfig notification-fanout-pool: 満杯でもタスクを失わない（CMP-261124-0159）")
class AsyncConfigNotificationFanoutPoolTest {

    @Test
    @DisplayName("スレッドと待ち行列が埋まっていても、次のタスクは呼び出し元のスレッドで実行され、飽和回数が数えられる")
    void 満杯でも呼び出し元で実行する() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("meterRegistry", registry);
        ThreadPoolTaskExecutor executor = (ThreadPoolTaskExecutor) new AsyncConfig()
                .notificationFanoutPool(beanFactory.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
        CountDownLatch release = new CountDownLatch(1);
        try {
            int capacity = executor.getMaxPoolSize() + executor.getQueueCapacity();
            for (int i = 0; i < capacity; i++) {
                executor.execute(() -> {
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            AtomicReference<Thread> ranOn = new AtomicReference<>();
            Executor asExecutor = executor;
            asExecutor.execute(() -> ranOn.set(Thread.currentThread()));

            assertThat(ranOn.get()).as("満杯のときは呼び出し元のスレッドで実行される（捨てない）").isSameAs(Thread.currentThread());
            assertThat(registry.counter("mannschaft.notification.fanout.pool.saturated").count()).isEqualTo(1.0);
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }
}
