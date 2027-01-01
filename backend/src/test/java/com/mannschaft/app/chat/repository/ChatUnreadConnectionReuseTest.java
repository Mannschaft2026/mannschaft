package com.mannschaft.app.chat.repository;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 実Hikariの全5接続をreadOnly外側TXへ固定し、未読照会の二本目待ちを再現する。 */
class ChatUnreadConnectionReuseTest {
    @Test
    void 五つの同時readは外側の五接続だけで完了する() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:chat-unread-pool;DB_CLOSE_DELAY=-1");
        config.setMaximumPoolSize(5);
        config.setMinimumIdle(5);
        config.setConnectionTimeout(300);
        try (var pool = new HikariDataSource(config); var workers = Executors.newFixedThreadPool(5)) {
            JdbcTemplate jdbc = new JdbcTemplate(pool);
            var manager = new DataSourceTransactionManager(pool);
            EntityManager em = mock(EntityManager.class);
            Query query = mock(Query.class);
            when(em.createNativeQuery(anyString())).thenReturn(query);
            when(query.setParameter(anyString(), any())).thenReturn(query);
            // SQL構文でなく接続保持・伝播の契約。queryは実TXに束縛されたJDBC接続を使う。
            when(query.getSingleResult()).thenAnswer(invocation -> jdbc.queryForObject("SELECT 0", Integer.class));
            var repository = new ChatUnreadCountRepositoryImpl(em, manager);
            CountDownLatch occupied = new CountDownLatch(5);
            CountDownLatch read = new CountDownLatch(1);
            var futures = IntStream.range(0, 5).mapToObj(index -> workers.submit(() -> {
                var outer = new TransactionTemplate(manager);
                outer.setReadOnly(true);
                return outer.execute(status -> {
                    jdbc.queryForObject("SELECT 1", Integer.class);
                    occupied.countDown();
                    await(read);
                    return repository.sumUnreadCountByUserIdAndChannelIds(1L, List.of(2L));
                });
            })).toList();
            try {
                assertThat(occupied.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(5);
            } finally {
                read.countDown();
            }
            for (var future : futures) assertThat(future.get(5, TimeUnit.SECONDS)).isZero();
            assertThat(pool.getHikariPoolMXBean().getTotalConnections()).isEqualTo(5);
        }
    }

    private static void await(CountDownLatch read) {
        try {
            if (!read.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("同時readを開始できません");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
