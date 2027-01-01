package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.event.ChatUnreadInvalidatedEvent;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 実SpringのAFTER_COMMIT時は元接続がまだ5本保持される。通知の照会がcommit側を待たせない契約。 */
class ChatUnreadNotificationConnectionTest {
    @Configuration
    @EnableAsync
    @EnableTransactionManagement
    static class Infrastructure { }

    @Test
    void 五つのcommitは通知の二本目待ちを起こさずrollbackは配送タスクを投入しない() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:chat-unread-notification;DB_CLOSE_DELAY=-1");
        config.setMaximumPoolSize(5);
        config.setMinimumIdle(5);
        config.setConnectionTimeout(300);
        try (var pool = new HikariDataSource(config); var workers = Executors.newFixedThreadPool(5);
             var context = new AnnotationConfigApplicationContext()) {
            JdbcTemplate jdbc = new JdbcTemplate(pool);
            var manager = new DataSourceTransactionManager(pool);
            var members = mock(ChatChannelMemberRepository.class);
            var guard = mock(ChatChannelAccessGuard.class);
            var messaging = mock(SimpMessagingTemplate.class);
            when(members.existsByChannelIdAndUserId(anyLong(), anyLong())).thenAnswer(invocation ->
                    jdbc.queryForObject("SELECT 1", Integer.class) == 1);
            when(guard.filterStompViewers(eq(7L), any())).thenReturn(Set.of(42L));
            AtomicInteger delivered = new AtomicInteger();
            AtomicInteger bodyDelivered = new AtomicInteger();
            AtomicInteger groupDelivered = new AtomicInteger();
            AtomicInteger retainedAtAfterCommit = new AtomicInteger();
            var publisher = mock(ChatMessagePublisher.class);
            var local = mock(ChatUnreadLocalDelivery.class);
            doAnswer(invocation -> {
                jdbc.queryForObject("SELECT 1", Integer.class);
                bodyDelivered.incrementAndGet();
                return null;
            }).when(publisher).publishDeleted(eq(7L), anyLong(), any());
            doAnswer(invocation -> {
                jdbc.queryForObject("SELECT 1", Integer.class);
                groupDelivered.incrementAndGet();
                return null;
            }).when(local).deliver(7L);
            doAnswer(invocation -> { delivered.incrementAndGet(); return null; }).when(messaging)
                    .convertAndSendToUser(eq("42"), eq("/queue/chat-unread"), any());
            ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
            executor.setCorePoolSize(2);
            executor.setMaxPoolSize(5);
            executor.setQueueCapacity(100);
            executor.setRejectedExecutionHandler(new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
            context.register(Infrastructure.class);
            context.registerBean("event-pool", ThreadPoolTaskExecutor.class, () -> executor);
            context.registerBean(PlatformTransactionManager.class, () -> manager);
            context.registerBean(ChatUnreadNotificationListener.class, () -> new ChatUnreadNotificationListener(
                    members, guard, messaging, manager, publisher, local));
            context.refresh();
            CountDownLatch occupied = new CountDownLatch(5);
            CountDownLatch commit = new CountDownLatch(1);
            var futures = IntStream.range(0, 5).mapToObj(index -> workers.submit(() ->
                    new TransactionTemplate(manager).execute(status -> {
                        jdbc.queryForObject("SELECT 1", Integer.class);
                        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                                new org.springframework.transaction.support.TransactionSynchronization() {
                                    @Override public void afterCommit() {
                                        if (org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(pool)) {
                                            retainedAtAfterCommit.incrementAndGet();
                                        }
                                    }
                                });
                        context.publishEvent(new com.mannschaft.app.chat.event.ChatMessageDeletedEvent(7L, 9L, "now"));
                        context.publishEvent(new ChatUnreadInvalidatedEvent(7L));
                        context.publishEvent(new ChatUnreadInvalidatedEvent(7L, 42L));
                        occupied.countDown();
                        try {
                            if (!commit.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("commit待機切れ");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                        return 1;
                    }))).toList();
            try {
                assertThat(occupied.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(5);
                assertThat(delivered).hasValue(0);
            } finally {
                commit.countDown();
            }
            for (var future : futures) assertThat(future.get(5, TimeUnit.SECONDS)).isEqualTo(1);
            assertThat(retainedAtAfterCommit).hasValue(5);
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
                assertThat(delivered).hasValue(5);
                assertThat(bodyDelivered).hasValue(5);
                assertThat(groupDelivered).hasValue(5);
            });
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                context.publishEvent(new com.mannschaft.app.chat.event.ChatMessageDeletedEvent(7L, 9L, "now"));
                context.publishEvent(new ChatUnreadInvalidatedEvent(7L));
                context.publishEvent(new ChatUnreadInvalidatedEvent(7L, 42L));
                status.setRollbackOnly();
            });
            assertThat(executor.getThreadPoolExecutor().getTaskCount()).isEqualTo(15);
            assertThat(delivered).hasValue(5);
        }
    }
}
