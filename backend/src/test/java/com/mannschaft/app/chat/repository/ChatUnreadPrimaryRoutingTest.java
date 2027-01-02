package com.mannschaft.app.chat.repository;

import com.mannschaft.app.config.DataSourceContextHolder;
import com.mannschaft.app.config.DataSourceType;
import com.mannschaft.app.config.ReplicaRoutingAspect;
import com.mannschaft.app.config.RoutingDataSource;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 実primary/replicaを異なる値のDBに分け、各未読rootのTX開始前の接続選択を固定する。 */
class ChatUnreadPrimaryRoutingTest {
    static class OrdinaryRead {
        @Transactional(readOnly = true)
        public void read() { }
    }

    @Test
    void 未読の八つの入口だけprimaryを読み通常のreadonlyはreplicaを読む() throws Throwable {
        try (var primary = pool("unread-primary", 11); var replica = pool("unread-replica", 22)) {
            RoutingDataSource routing = new RoutingDataSource();
            routing.setTargetDataSources(Map.of(DataSourceType.PRIMARY, primary, DataSourceType.REPLICA, replica));
            routing.setDefaultTargetDataSource(primary);
            routing.afterPropertiesSet();
            JdbcTemplate jdbc = new JdbcTemplate(routing);
            var manager = new DataSourceTransactionManager(routing);
            Method hubRead = com.mannschaft.app.dashboard.service.ChatHubService.class
                    .getDeclaredMethod("getChatHub", Long.class);
            assertThat(hubRead.getModifiers() & (Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE))
                    .as("連絡先を絞る ChatHubFacade のみを公開入口にする")
                    .isZero();
            List<Method> roots = List.of(
                    com.mannschaft.app.chat.service.ChatChannelService.class.getMethod("listMyChannels", Long.class),
                    com.mannschaft.app.chat.service.ChatChannelService.class.getMethod("getChannel", Long.class, Long.class),
                    com.mannschaft.app.chat.service.ChatMemberService.class.getMethod("listMembers", Long.class),
                    hubRead,
                    com.mannschaft.app.admin.service.AdminBusinessAlertService.class.getMethod("getSummary", Long.class),
                    com.mannschaft.app.chat.service.ChatMemberBatchQueryService.class.getMethod(
                            "findUnreadCountByChannelForMember", Long.class, Collection.class),
                    com.mannschaft.app.chat.service.InquiryAlertQueryService.class.getMethod(
                            "unreadInquiriesForTeam", Long.class, Long.class),
                    com.mannschaft.app.chat.service.InquiryAlertQueryService.class.getMethod(
                            "unreadInquiriesForOrg", Long.class, Long.class));
            for (Method method : roots) {
                assertThat(read(method, jdbc, manager)).as(method.toString()).isEqualTo(11);
                assertThat(DataSourceContextHolder.getDataSourceType()).isNull();
            }
            assertThat(read(OrdinaryRead.class.getMethod("read"), jdbc, manager)).isEqualTo(22);
            assertThat(DataSourceContextHolder.getDataSourceType()).isNull();
        }
    }

    private Object read(Method method, JdbcTemplate jdbc, DataSourceTransactionManager manager) throws Throwable {
        Transactional definition = method.getAnnotation(Transactional.class);
        assertThat(definition).isNotNull();
        assertThat(definition.readOnly()).isTrue();
        MethodSignature signature = mock(MethodSignature.class);
        when(signature.getMethod()).thenReturn(method);
        ProceedingJoinPoint call = mock(ProceedingJoinPoint.class);
        when(call.getSignature()).thenReturn(signature);
        when(call.proceed()).thenAnswer(invocation -> {
            var transaction = new TransactionTemplate(manager);
            transaction.setReadOnly(definition.readOnly());
            return transaction.execute(status -> {
                assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
                return jdbc.queryForObject("SELECT marker FROM route_marker", Integer.class);
            });
        });
        return new ReplicaRoutingAspect().routeDataSource(call);
    }

    private HikariDataSource pool(String name, int marker) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
        config.setMaximumPoolSize(1);
        HikariDataSource pool = new HikariDataSource(config);
        JdbcTemplate jdbc = new JdbcTemplate(pool);
        jdbc.execute("CREATE TABLE IF NOT EXISTS route_marker(marker INT)");
        jdbc.update("DELETE FROM route_marker");
        jdbc.update("INSERT INTO route_marker VALUES (?)", marker);
        return pool;
    }
}
