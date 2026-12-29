package com.mannschaft.app.admin.batch;

import com.mannschaft.app.admin.service.MaintenanceScheduleService;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.config.ClockConfig;
import com.mannschaft.app.config.SchedulingConfig;
import com.mannschaft.app.config.websocket.TerminalCloseWebSocketBrokerConfig;
import jakarta.annotation.PreDestroy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

import java.time.LocalDateTime;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * 自動遷移の定期実行が、ほかの {@code @Scheduled} と別のスレッドで動くこと。test プロファイルでは定期実行が無効なので、
 * 本番と同じ定期実行・WebSocket ブローカー・Boot のスケジューラ構成だけを起動して、実際に発火させる。
 */
@DisplayName("自動遷移の専用スケジューラ")
class MaintenanceTransitionSchedulerTest {

    private static final long LIMIT_MILLIS = 5_000;

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withPropertyValues("spring.threads.virtual.enabled=true")
            .withConfiguration(AutoConfigurations.of(TaskExecutionAutoConfiguration.class,
                    TaskSchedulingAutoConfiguration.class))
            .withUserConfiguration(ScheduledSlice.class);

    @Test
    @DisplayName("ほかの長い処理が共有スケジューラの全スレッドを埋めていても、自動遷移は待たされず JST の壁時計で動く")
    void 共有側が埋まっていても動く() {
        runner.withUserConfiguration(SharedPoolOccupier.class).run(context -> {
            LocalDateTime before = LocalDateTime.now(UserZoneLocalDateTimeParser.SERVER_ZONE);
            assertThat(context.getBean("messageBrokerTaskScheduler", ThreadPoolTaskScheduler.class).getActiveCount())
                    .as("前提: 共有側の空きスレッドが無い").isEqualTo(Runtime.getRuntime().availableProcessors());

            ArgumentCaptor<LocalDateTime> now = ArgumentCaptor.forClass(LocalDateTime.class);
            verify(context.getBean(MaintenanceScheduleService.class), timeout(LIMIT_MILLIS)).findDueScheduleIds(now.capture());
            assertThat(now.getValue()).as("壁時計").isBetween(before.minusMinutes(1), before.plusMinutes(1));
        });
    }

    @Test
    @DisplayName("ほかの @Scheduled は、これまでどおり WebSocket ブローカーのスケジューラで動く")
    void ほかの定期実行は変わらない() {
        runner.withUserConfiguration(OtherScheduledConfig.class).run(context -> {
            assertThat(context.getBean(OtherScheduled.class).threads.poll(LIMIT_MILLIS, TimeUnit.MILLISECONDS))
                    .isNotNull().startsWith("MessageBroker-");
            assertThat(context).as("Boot の既定のスケジューラは、これまでどおり作られない").doesNotHaveBean("taskScheduler");
            assertThat(context.getBean(TaskScheduler.class)).as("型で受け取る側に渡るもの")
                    .isSameAs(context.getBean("messageBrokerTaskScheduler"));
        });
    }

    @Configuration
    @Import({SchedulingConfig.class, ClockConfig.class, TerminalCloseWebSocketBrokerConfig.class,
            MaintenanceModeTransitionBatch.class, MaintenanceTransitionSchedulerConfig.class})
    static class ScheduledSlice {
        @Bean
        MaintenanceScheduleService maintenanceScheduleService() {
            return mock(MaintenanceScheduleService.class);
        }

        /** 接続先が無いとブローカーの構成が起動しないため、本番と同じ種類の接続先を1つ置く。 */
        @Bean
        WebSocketMessageBrokerConfigurer endpoint() {
            return new WebSocketMessageBrokerConfigurer() {
                @Override
                public void registerStompEndpoints(StompEndpointRegistry registry) {
                    registry.addEndpoint("/ws").withSockJS();
                }
            };
        }
    }

    @Configuration
    static class SharedPoolOccupier {
        @Bean
        Occupier occupier(@Qualifier("messageBrokerTaskScheduler") ThreadPoolTaskScheduler shared) {
            return new Occupier(shared);
        }
    }

    /** 定期実行の登録（コンテキストの起動完了）より前に、共有側の全スレッドを終わらない処理で埋める。 */
    static class Occupier implements InitializingBean {
        private final ThreadPoolTaskScheduler shared;
        private final CountDownLatch release = new CountDownLatch(1);

        Occupier(ThreadPoolTaskScheduler shared) {
            this.shared = shared;
        }

        @Override
        public void afterPropertiesSet() throws InterruptedException {
            int threads = shared.getScheduledThreadPoolExecutor().getCorePoolSize();
            CountDownLatch occupied = new CountDownLatch(threads);
            for (int i = 0; i < threads; i++) {
                shared.execute(() -> {
                    occupied.countDown();
                    awaitRelease();
                });
            }
            assertThat(occupied.await(LIMIT_MILLIS, TimeUnit.MILLISECONDS)).as("前提: 共有側を埋める").isTrue();
        }

        private void awaitRelease() {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @PreDestroy
        void release() {
            release.countDown();
        }
    }

    @Configuration
    static class OtherScheduledConfig {
        @Bean
        OtherScheduled otherScheduled() {
            return new OtherScheduled();
        }
    }

    static class OtherScheduled {
        private final BlockingQueue<String> threads = new LinkedBlockingQueue<>();

        @Scheduled(fixedDelay = 60_000)
        void run() {
            threads.add(Thread.currentThread().getName());
        }
    }
}
