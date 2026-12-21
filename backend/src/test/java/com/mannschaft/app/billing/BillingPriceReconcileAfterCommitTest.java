package com.mannschaft.app.billing;

import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import com.mannschaft.app.role.service.RoleService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListenerFactory;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

/** Spring の実イベント登録で rollback 時の誤通知と、コミット前の外部照合を検出する。 */
class BillingPriceReconcileAfterCommitTest {
    @Test
    void listenersRunOnlyAfterCommitAndNeverAfterRollback() {
        try (var context = new AnnotationConfigApplicationContext(Config.class)) {
            var runner = context.getBean(NotificationDeliveryRunner.class);
            var service = context.getBean(BillingContractPriceReconcileService.class);
            var transaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
            UUID id = UUID.randomUUID();
            var recoveryFinished = new AtomicBoolean();
            doAnswer(invocation -> {
                assertThat(recoveryFinished).isTrue();
                return null;
            }).when(service).reconcile(id);
            var hold = new BillingContractPriceHoldEvent(id, EntitlementScopeKind.USER, 1L, "ITEM_MISMATCH", Instant.EPOCH);
            transaction.executeWithoutResult(status -> {
                context.publishEvent(hold);
                context.publishEvent(new BillingContractPriceReconcileRequestedEvent(id));
                verifyNoInteractions(runner, service);
                // Webhook 内の回収が終わる前に、起こしイベントの照合は実行されない。
                recoveryFinished.set(true);
            });
            verify(runner).sendOne(any());
            verify(service).reconcile(id);
            clearInvocations(runner, service);
            transaction.executeWithoutResult(status -> {
                context.publishEvent(hold);
                context.publishEvent(new BillingContractPriceReconcileRequestedEvent(id));
                status.setRollbackOnly();
            });
            verifyNoInteractions(runner, service);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean static TransactionalEventListenerFactory transactionalEvents() { return new TransactionalEventListenerFactory(); }
        @Bean NotificationDeliveryRunner runner() { return mock(NotificationDeliveryRunner.class); }
        @Bean BillingContractPriceReconcileService service() { return mock(BillingContractPriceReconcileService.class); }
        @Bean RoleService roles() {
            var roles = mock(RoleService.class);
            given(roles.getSystemAdminUserIds()).willReturn(List.of(1L));
            return roles;
        }
        @Bean UserLocaleCache locales() {
            var locales = mock(UserLocaleCache.class);
            given(locales.getLocales(List.of(1L))).willReturn(Map.of(1L, "en"));
            return locales;
        }
        @Bean StaticMessageSource messageSource() {
            var messages = new StaticMessageSource();
            messages.addMessage("notification.billing.priceReconcileHeld.title", Locale.ENGLISH, "Pricing needs review");
            messages.addMessage("notification.billing.priceReconcileHeld.body", Locale.ENGLISH, "Check pricing review");
            return messages;
        }
        @Bean BillingContractPriceHoldNotificationListener listener(NotificationDeliveryRunner runner,
                RoleService roles, UserLocaleCache locales, StaticMessageSource messages,
                BillingContractPriceReconcileService service) {
            var featureFlags = mock(FeatureFlagService.class);
            given(featureFlags.isEnabled("FEATURE_EXTENDED_SCOPE_ENABLED")).willReturn(true);
            given(featureFlags.isEnabled("FEATURE_BILLING_PAYMENT_ENABLED")).willReturn(true);
            return new BillingContractPriceHoldNotificationListener(runner, roles, locales, messages, service,
                    mock(com.mannschaft.app.billing.api.BillingAccessGuard.class),
                    mock(com.mannschaft.app.team.service.TeamService.class),
                    mock(com.mannschaft.app.organization.service.OrganizationService.class),
                    new BillingPriceHoldOperationsRecipients(roles), featureFlags);
        }
        @Bean PlatformTransactionManager transactionManager() {
            // この試練は永続化ではなく Spring のコミット/ロールバック同期登録だけを検証する。
            return new AbstractPlatformTransactionManager() {
                protected Object doGetTransaction() { return new Object(); }
                protected void doBegin(Object transaction, TransactionDefinition definition) { }
                protected void doCommit(DefaultTransactionStatus status) { }
                protected void doRollback(DefaultTransactionStatus status) { }
            };
        }
    }
}
