package com.mannschaft.app.billing;

import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import org.junit.jupiter.api.Test;
import org.springframework.context.MessageSource;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingManualPlanRefundNotificationListenerTest {
    private final UUID operation = UUID.randomUUID();
    private final BillingManualPlanRefundedEvent event =
            new BillingManualPlanRefundedEvent(operation, 76L, Instant.parse("2026-12-19T03:00:00Z"));
    private final NotificationDeliveryRunner deliveries = mock(NotificationDeliveryRunner.class);
    private final UserLocaleCache locales = mock(UserLocaleCache.class);
    private final MessageSource messages = mock(MessageSource.class);
    private final BillingContractChangeRepository changes = mock(BillingContractChangeRepository.class);
    private final BillingManualPlanRefundNotificationListener listener =
            new BillingManualPlanRefundNotificationListener(deliveries, locales, messages, changes);

    @Test
    void 操作参照から返金元の操作者を解決して通知する() {
        when(changes.findByOperationIdAndDeletedAtIsNull(operation)).thenReturn(Optional.of(
                BillingContractChangeEntity.builder().createdBy(42L).organizationId(76L)
                        .status(BillingContractChangeStatus.FAILED).build()));
        when(locales.getLocales(List.of(42L))).thenReturn(Map.of(42L, "en"));
        when(messages.getMessage("notification.billing.plan_refund.title", null, Locale.ENGLISH)).thenReturn("Refunded");
        when(messages.getMessage("notification.billing.plan_refund.body", null, Locale.ENGLISH)).thenReturn("Full refund");

        listener.notifyRefund(event);

        verify(deliveries).sendOne(new NotificationDeliveryRequest(42L, "BILLING_PLAN_CHANGE_REFUNDED",
                NotificationPriority.HIGH, "Refunded", "Full refund", null, null,
                NotificationScopeType.PERSONAL, null, "/billing", null));
    }

    @Test
    void 異なる組織や未確定操作には通知しない() {
        when(changes.findByOperationIdAndDeletedAtIsNull(operation)).thenReturn(
                Optional.of(BillingContractChangeEntity.builder().createdBy(42L).organizationId(78L)
                        .status(BillingContractChangeStatus.FAILED).build()),
                Optional.of(BillingContractChangeEntity.builder().createdBy(42L).organizationId(76L)
                        .status(BillingContractChangeStatus.PENDING_PAYMENT).build()));

        listener.notifyRefund(event);
        listener.notifyRefund(event);

        verifyNoInteractions(deliveries, locales, messages);
    }
}
