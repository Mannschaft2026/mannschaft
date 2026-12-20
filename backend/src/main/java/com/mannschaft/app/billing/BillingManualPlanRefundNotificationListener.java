package com.mannschaft.app.billing;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.event.ModuleEventListener;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import lombok.RequiredArgsConstructor;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** プランの差額が元のカードへ返金されたことを、購入操作の本人に通知する。 */
@Component
@RequiredArgsConstructor
public class BillingManualPlanRefundNotificationListener {
    private final NotificationDeliveryRunner deliveries;
    private final UserLocaleCache locales;
    private final MessageSource messages;

    private final BillingContractChangeRepository changes;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "決済入口の閉鎖後に成立した返金も、元の操作者に通知するため")
    @ModuleEventListener(id = "billing.manual-plan-change-refunded")
    public void notifyRefund(BillingManualPlanRefundedEvent event) {
        Long actorId = changes.findByOperationIdAndDeletedAtIsNull(event.operationId())
                .filter(change -> change.getStatus() == BillingContractChangeStatus.FAILED)
                .filter(change -> Objects.equals(change.getOrganizationId(), event.organizationId()))
                .map(BillingContractChangeEntity::getCreatedBy)
                .orElse(null);
        if (actorId == null) return;
        String tag = locales.getLocales(List.of(actorId)).getOrDefault(actorId, "ja");
        Locale locale = Locale.forLanguageTag(tag);
        deliveries.sendOne(new NotificationDeliveryRequest(actorId, "BILLING_PLAN_CHANGE_REFUNDED",
                NotificationPriority.HIGH, messages.getMessage("notification.billing.plan_refund.title", null, locale),
                messages.getMessage("notification.billing.plan_refund.body", null, locale), null, null,
                NotificationScopeType.PERSONAL, null, "/billing", null));
    }
}
