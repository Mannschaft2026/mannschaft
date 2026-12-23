package com.mannschaft.app.support.test;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 実JDBCの成功後に観測・保持する並行試験が、構成キーを増やさずに接続を観測するための差し込み口。
 *
 * <p>{@link AbstractFlywaySchemaIntegrationTest} が {@link Configuration} を取り込み、アプリの Hikari データソースを
 * 常にこの薄い委譲で包む。{@link #install} されていない間は接続をそのまま返し（SQL・戻り値・例外・commit を置換しない）、
 * 試験が観測者を入れている間だけ、その観測者が接続を包む。専用の {@code @Import} や {@code @SpringBootTest(properties)} を
 * 試験ごとに足すと構成キーが増える（ContextOverrideCensusGuardTest のラチェット。規約 31）ため、観測の有無は
 * 実行時の切替にする。</p>
 */
public final class SwitchableSqlObservation {

    private static final AtomicReference<Observer> ACTIVE = new AtomicReference<>();

    private SwitchableSqlObservation() {
    }

    /** 接続の取得ごとに呼ばれ、観測用に包んだ接続（または受け取った接続そのもの）を返す。 */
    @FunctionalInterface
    public interface Observer {
        Connection observe(Connection connection) throws SQLException;
    }

    /** 観測者を入れる。同時に入れられるのは 1 つだけ（試験は同一スレッド実行）。 */
    public static void install(Observer observer) {
        if (!ACTIVE.compareAndSet(null, observer)) {
            throw new IllegalStateException("別の SQL 観測者が残存している");
        }
    }

    /** 自分が入れた観測者だけを外す。 */
    public static void uninstall(Observer observer) {
        ACTIVE.compareAndSet(observer, null);
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Configuration {
        @Bean
        static BeanPostProcessor switchableSqlObservation() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    return bean instanceof HikariDataSource pool && "dataSource".equals(beanName)
                            ? new SwitchableDataSource(pool) : bean;
                }
            };
        }
    }

    static final class SwitchableDataSource extends DelegatingDataSource implements AutoCloseable {
        private final HikariDataSource pool;

        SwitchableDataSource(HikariDataSource pool) {
            super(pool);
            this.pool = pool;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return observe(pool.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return observe(pool.getConnection(username, password));
        }

        private static Connection observe(Connection connection) throws SQLException {
            Observer observer = ACTIVE.get();
            return observer == null ? connection : observer.observe(connection);
        }

        @Override
        public void close() {
            pool.close();
        }
    }
}
