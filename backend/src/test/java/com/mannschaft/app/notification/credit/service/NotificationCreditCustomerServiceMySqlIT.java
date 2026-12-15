package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 実 migration の表とトランザクションで組織 Customer の解決を検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class NotificationCreditCustomerServiceMySqlIT extends AbstractMySqlIntegrationTest {
    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    private StripePaymentProvider stripe;
    private NotificationCreditCustomerService service;

    @BeforeEach
    void setUp() {
        // 共通 test profile は ddl-auto=create / Flyway 無効。実 migration を明示適用する。
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/V296.20261215010000__create_notification_credit_customers.sql"))
                .execute(dataSource);
        stripe = mock(StripePaymentProvider.class);
        service = new NotificationCreditCustomerService(jdbc, stripe, transactionManager);
    }

    @AfterEach
    void tearDown() {
        jdbc.execute("DROP TABLE IF EXISTS notification_credit_customers");
    }

    @Test
    void 同じ組織は再利用し別組織は分離する() {
        when(stripe.createNotificationCreditCustomer(eq(1L), anyString())).thenReturn("cus_org_1");
        when(stripe.createNotificationCreditCustomer(eq(2L), anyString())).thenReturn("cus_org_2");

        assertThat(service.resolve(1L)).isEqualTo("cus_org_1");
        assertThat(service.resolve(1L)).isEqualTo("cus_org_1");
        assertThat(service.resolve(2L)).isEqualTo("cus_org_2");
        verify(stripe, times(1)).createNotificationCreditCustomer(eq(1L), anyString());
        verify(stripe, times(1)).createNotificationCreditCustomer(eq(2L), anyString());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notification_credit_customers", Integer.class))
                .isEqualTo(2);
    }

    @Test
    void 同時初回は一つのCustomerに収束する() throws Exception {
        CountDownLatch enteredStripe = new CountDownLatch(1);
        CountDownLatch releaseStripe = new CountDownLatch(1);
        when(stripe.createNotificationCreditCustomer(eq(1L), anyString())).thenAnswer(invocation -> {
            enteredStripe.countDown();
            if (!releaseStripe.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Stripe 応答待ちがタイムアウトしました");
            }
            return "cus_org_1";
        });
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = executor.submit(() -> service.resolve(1L));
            assertThat(enteredStripe.await(10, TimeUnit.SECONDS)).isTrue();
            Future<String> second = executor.submit(() -> service.resolve(1L));
            // 2 番目の接続が実際に対象行のロック待ちに入ってから応答を返す。
            Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(jdbc.queryForObject("""
                            SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                            JOIN performance_schema.data_locks l
                              ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                            WHERE l.OBJECT_SCHEMA = DATABASE()
                              AND l.OBJECT_NAME = 'notification_credit_customers'
                            """, Integer.class)).isGreaterThan(0));
            releaseStripe.countDown();
            assertThat(first.get(30, TimeUnit.SECONDS)).isEqualTo("cus_org_1");
            assertThat(second.get(30, TimeUnit.SECONDS)).isEqualTo("cus_org_1");
            verify(stripe, times(1)).createNotificationCreditCustomer(eq(1L), anyString());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notification_credit_customers", Integer.class))
                    .isEqualTo(1);
        } finally {
            releaseStripe.countDown();
            executor.shutdownNow();
            executor.awaitTermination(15, TimeUnit.SECONDS);
        }
    }

    @Test
    void Stripe応答喪失後は保存済みキーで再試行する() {
        when(stripe.createNotificationCreditCustomer(eq(1L), anyString()))
                .thenThrow(new IllegalStateException("応答喪失"))
                .thenReturn("cus_org_1");
        assertThatThrownBy(() -> service.resolve(1L)).isInstanceOf(IllegalStateException.class);
        String savedKey = jdbc.queryForObject(
                "SELECT idempotency_key FROM notification_credit_customers WHERE organization_id = 1", String.class);
        assertThat(savedKey).isNotBlank();
        assertThat(service.resolve(1L)).isEqualTo("cus_org_1");
        assertThat(service.resolve(1L)).isEqualTo("cus_org_1");
        verify(stripe, times(2)).createNotificationCreditCustomer(1L, savedKey);
        verify(stripe, times(2)).createNotificationCreditCustomer(anyLong(), anyString());
        assertThat(jdbc.queryForList("SELECT stripe_customer_id FROM notification_credit_customers", String.class))
                .isEqualTo(List.of("cus_org_1"));
    }
}
