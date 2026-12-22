package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.support.perf.CountingDataSource;
import com.mannschaft.app.support.perf.SqlStatementCounter;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import javax.sql.DataSource;

/**
 * 確認通知の SQL 文数を数える ITs 共通の計測用構成（{@link ConfirmableFanoutChunkSinkInsertCountTest} と
 * {@link ConfirmableNotificationSyncSendBulkIT} が同じ {@code @Import} で共有し、構成キーを1つにまとめる）。
 * 入れ子の {@code @TestConfiguration} はそのクラスだけの構成キーを生むため、トップレベルに出している
 * （docs/conventions/backend/31-ci-shard-weighting.md、CMP-261111-0508）。
 * NotificationFanoutJobRedIT と同じ BeanPostProcessor 方式で DataSource を計測用にラップする。
 */
@TestConfiguration
public class ConfirmableCountingDsConfig {
    static final SqlStatementCounter COUNTER = new SqlStatementCounter();

    static {
        COUNTER.register("recipient_insert", sql -> sql.contains("insert")
                && sql.contains("confirmable_notification_recipients"));
        COUNTER.register("notification_insert", sql -> sql.contains("insert")
                && sql.contains("into notifications"));
        COUNTER.register("outbox_insert", sql -> sql.contains("insert")
                && sql.contains("email_outbox"));
    }

    @Bean
    SqlStatementCounter sqlStatementCounter() {
        return COUNTER;
    }

    @Bean
    static BeanPostProcessor confirmableFanoutCountingDataSourceWrapper() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof DataSource ds && !(bean instanceof CountingDataSource)) {
                    return new CountingDataSource(ds, COUNTER);
                }
                return bean;
            }
        };
    }
}
