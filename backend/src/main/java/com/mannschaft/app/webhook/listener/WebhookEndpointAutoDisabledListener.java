package com.mannschaft.app.webhook.listener;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.event.ModuleEventListener;
import com.mannschaft.app.notification.NotificationType;
import com.mannschaft.app.notification.fanout.FanoutMessageKind;
import com.mannschaft.app.notification.fanout.NotificationFanoutJobService;
import com.mannschaft.app.role.fanout.OrganizationAdminsFanoutRecipientSource;
import com.mannschaft.app.role.fanout.TeamAdminsFanoutRecipientSource;
import com.mannschaft.app.webhook.entity.WebhookEndpointEntity;
import com.mannschaft.app.webhook.event.WebhookEndpointAutoDisabledReliableEvent;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 宛先の自動停止を、その scope の ADMIN だけに通知する（F09.9）。
 *
 * <p>通知は耐久の fan-out ジョブに登録する。出来事の識別子が冪等キーになるので、同じイベントが再投入されても
 * 通知は1回だけ届く。副管理者は宛先の画面を開けないので含めない。</p>
 */
@Component
@RequiredArgsConstructor
public class WebhookEndpointAutoDisabledListener {

    private final WebhookEndpointRepository endpointRepository;
    private final NameResolverService nameResolverService;
    private final NotificationFanoutJobService fanoutJobService;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "宛先は既に止まっており、通知を落とすと管理者が配信の停止に気づけないため")
    @ModuleEventListener(id = "webhook.endpoint-auto-disabled")
    public void onAutoDisabled(WebhookEndpointAutoDisabledReliableEvent event) {
        boolean team = event.teamId() != null;
        String scopeType = team ? "TEAM" : "ORGANIZATION";
        Long scopeId = team ? event.teamId() : event.organizationId();
        Optional<WebhookEndpointEntity> endpoint = endpointRepository.findById(event.endpointId());
        String slug = nameResolverService.resolveScopeSlug(scopeType, scopeId);
        if (endpoint.isEmpty() || slug == null) {
            // 宛先かチーム・組織が既に削除されていて、知らせても対処できることが無い
            return;
        }
        NotificationType type = NotificationType.WEBHOOK_ENDPOINT_DISABLED;
        fanoutJobService.enqueue(
                team ? TeamAdminsFanoutRecipientSource.SCOPE_TYPE : OrganizationAdminsFanoutRecipientSource.SCOPE_TYPE,
                String.valueOf(scopeId), type.name(), event.eventId(), event.organizationId(),
                FanoutMessageKind.WEBHOOK_ENDPOINT_DISABLED, new String[] {endpoint.get().getName()},
                type.getPriority(), type.getSourceType(), event.endpointId(),
                (team ? "/teams/" : "/organizations/") + slug + "/webhooks", null);
    }
}
