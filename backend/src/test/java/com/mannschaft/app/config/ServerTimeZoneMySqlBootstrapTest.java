package com.mannschaft.app.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.TimeZone;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.aop.framework.Advised;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.testcontainers.containers.MySQLContainer;

/** 実 ShedLock 設定の起動時も、最初の物理接続より前に EPP が TZ を確定する。 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ServerTimeZoneMySqlBootstrapTest {
    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("timezone_bootstrap").withUsername("test").withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"));

    private static final AtomicReference<String> FIRST_CONNECTION_ZONE = new AtomicReference<>();
    private static final AtomicReference<String> INITIALIZER_ZONE = new AtomicReference<>();
    private static final AtomicBoolean SELECT_SUCCEEDED = new AtomicBoolean();

    @BeforeAll
    static void start() { MYSQL.start(); }

    @AfterAll
    static void stop() { MYSQL.stop(); }

    @Configuration(proxyBeanMethods = false)
    @Import({ShedLockConfig.class, TimeZoneConfig.class})
    static class BootstrapConfig {
        @Bean
        DataSource dataSource() throws SQLException {
            DataSource dataSource = new AbstractDataSource() {
                @Override
                public Connection getConnection() throws SQLException {
                    return connect(MYSQL.getUsername(), MYSQL.getPassword());
                }

                @Override
                public Connection getConnection(String username, String password) throws SQLException {
                    return connect(username, password);
                }

                private Connection connect(String username, String password) throws SQLException {
                    FIRST_CONNECTION_ZONE.compareAndSet(null, TimeZone.getDefault().getID());
                    return DriverManager.getConnection(MYSQL.getJdbcUrl(), username, password);
                }
            };
            try (Connection connection = dataSource.getConnection();
                 var statement = connection.createStatement();
                 var result = statement.executeQuery("SELECT 1")) {
                SELECT_SUCCEEDED.set(result.next() && result.getInt(1) == 1);
            }
            return dataSource;
        }

        @Bean
        Probe probe() { return new Probe(); }
    }

    static class Probe {
        @SchedulerLock(name = "timezone-bootstrap-probe", lockAtMostFor = "PT1M")
        public void run() { }
    }

    @Test
    void UTC起動から実MySQLの初回接続までにSERVER_ZONEへ確定する() throws SQLException {
        TimeZone original = TimeZone.getDefault();
        FIRST_CONNECTION_ZONE.set(null);
        INITIALIZER_ZONE.set(null);
        SELECT_SUCCEEDED.set(false);
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            assertThat(TimeZone.getDefault().getID()).isEqualTo("UTC")
                    .isNotEqualTo(UserZoneLocalDateTimeParser.SERVER_ZONE.getId());
            try (ConfigurableApplicationContext context = new SpringApplicationBuilder(BootstrapConfig.class)
                    .web(WebApplicationType.NONE)
                    .initializers(ctx -> INITIALIZER_ZONE.set(TimeZone.getDefault().getID()))
                    .run("--spring.profiles.active=timezone-bootstrap")) {
                assertThat(context.getBean(LockProvider.class)).isInstanceOf(JdbcTemplateLockProvider.class);
                assertThat(context.getBean(Probe.class)).isInstanceOf(Advised.class);
                Advised probe = (Advised) context.getBean(Probe.class);
                assertThat(probe.getAdvisors()).anySatisfy(advisor ->
                        assertThat(advisor.getClass().getSimpleName()).isEqualTo("MethodProxyScheduledLockAdvisor"));
                assertThat(INITIALIZER_ZONE.get()).isEqualTo(UserZoneLocalDateTimeParser.SERVER_ZONE.getId());
                assertThat(SELECT_SUCCEEDED.get()).isTrue();
                assertThat(FIRST_CONNECTION_ZONE.get()).isEqualTo(UserZoneLocalDateTimeParser.SERVER_ZONE.getId());
            }
        } finally {
            FIRST_CONNECTION_ZONE.set(null);
            INITIALIZER_ZONE.set(null);
            SELECT_SUCCEEDED.set(false);
            TimeZone.setDefault(original);
        }
    }
}
