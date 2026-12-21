package com.mannschaft.app.billing;

import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.billing.api.BillingAccessGuard;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryResult;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.organization.service.OrganizationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;

/**
 * 初回停止を対象団体の料金担当へ知らせ、subscription 更新の外部照合を Webhook のコミット後へ分離する。
 * 初回通知自体は耐久キューではない。配送に失敗しても停止理由は契約に残り、運営一覧から確認できる。
 * 外部照合の起こしは高速化だけを担い、照合依頼の正本は契約の requestedAt と定期バッチである。
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class BillingContractPriceHoldNotificationListener {
    private final NotificationDeliveryRunner deliveryRunner;
    private final RoleService roleService;
    private final UserLocaleCache localeCache;
    private final MessageSource messageSource;
    private final BillingContractPriceReconcileService reconcileService;
    private final BillingAccessGuard billingAccessGuard;
    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final BillingPriceHoldOperationsRecipients operationsRecipients;
    private final FeatureFlagService featureFlagService;

    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "価格不一致の停止通知は停止を維持したまま担当者へ障害を知らせる重要通知であり、機能の閉栓を理由に失わない")
    public void onHold(BillingContractPriceHoldEvent event) {
        List<Long> recipients;
        String actionUrl;
        try {
            recipients = recipients(event);
            if (recipients.isEmpty()) {
                return;
            }
            actionUrl = actionUrl(event);
        } catch (RuntimeException e) {
            log.warn("料金確認待ちの宛先を取得できませんでした。運営一覧に停止理由を保持します contractId={}", event.contractId());
            return;
        }
        if (actionUrl == null) {
            log.warn("料金確認待ちの課金画面を解決できませんでした。運営一覧に停止理由を保持します contractId={}", event.contractId());
            return;
        }
        NotificationScopeType scopeType = event.scopeKind() == EntitlementScopeKind.TEAM ? NotificationScopeType.TEAM
                : event.scopeKind() == EntitlementScopeKind.ORG ? NotificationScopeType.ORGANIZATION : NotificationScopeType.SYSTEM;
        Map<Long, String> locales;
        try {
            locales = localeCache.getLocales(recipients);
        } catch (RuntimeException e) {
            locales = Map.of();
        }
        for (Long recipient : recipients) {
            try {
                Locale locale = Locale.forLanguageTag(locales.getOrDefault(recipient, "ja"));
                var request = new NotificationDeliveryRequest(recipient, "BILLING_PRICE_RECONCILE_HELD",
                        NotificationPriority.HIGH,
                        messageSource.getMessage("notification.billing.priceReconcileHeld.title", null, locale),
                        messageSource.getMessage("notification.billing.priceReconcileHeld.body", null, locale),
                        "BILLING_PRICE_RECONCILE", null, scopeType,
                        scopeType == NotificationScopeType.SYSTEM ? null : event.scopeId(), actionUrl, null);
                if (deliveryRunner.sendOne(request) == NotificationDeliveryResult.VISIBILITY_DENIED) {
                    log.warn("料金確認待ちの運営通知が閲覧権限で拒否されました contractId={}", event.contractId());
                }
            } catch (RuntimeException e) {
                log.warn("料金確認待ちの運営通知に失敗しました。運営一覧に停止理由を保持します contractId={}", event.contractId());
            }
        }
    }

    private List<Long> recipients(BillingContractPriceHoldEvent event) {
        if (event.scopeKind() == EntitlementScopeKind.USER) {
            // 個人宛先は今回拡張しない。従来の運営警報と運営一覧を維持する。
            return operationsRecipients.forScope(event.scopeKind());
        }
        if (event.scopeId() == null) {
            return List.of();
        }
        List<Long> candidates;
        if (event.scopeKind() == EntitlementScopeKind.TEAM) {
            candidates = roleService.getAdminUserIdsByTeamId(event.scopeId());
        } else if (event.scopeKind() == EntitlementScopeKind.ORG) {
            candidates = roleService.getAdminUserIdsByOrganizationId(event.scopeId());
        } else {
            return List.of();
        }
        List<Long> authorized = new ArrayList<>();
        for (Long candidate : new LinkedHashSet<>(candidates)) {
            try {
                // 候補はADMIN/DEPUTY。許可の正本は通常課金APIと同じ、キャッシュを使わない明示権限判定。
                if (billingAccessGuard.canManageByActorId(candidate, event.scopeKind(), event.scopeId())) {
                    authorized.add(candidate);
                }
            } catch (RuntimeException failure) {
                log.warn("料金確認待ちの通知権限を確認できない宛先を除外します contractId={}", event.contractId());
            }
        }
        return authorized;
    }

    private String actionUrl(BillingContractPriceHoldEvent event) {
        if (event.scopeKind() == EntitlementScopeKind.USER) {
            return "/system-admin/billing?tab=price-reconcile&contractId=" + event.contractId();
        }
        String slug = event.scopeKind() == EntitlementScopeKind.TEAM
                ? teamService.getSlugById(event.scopeId()) : organizationService.getSlugById(event.scopeId());
        if (slug == null || slug.isBlank()) {
            return null;
        }
        String prefix = event.scopeKind() == EntitlementScopeKind.TEAM ? "/teams/" : "/organizations/";
        return prefix + slug + "/settings/billing?priceReconcileContractId=" + event.contractId();
    }

    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "決済機能が閉じていてもWebhookが受け付けた照合依頼は契約行に保持する。閉栓中の即時照合は見送り、再開後のバッチが依頼を拾う")
    public void onSubscriptionUpdated(BillingContractPriceReconcileRequestedEvent event) {
        try {
            if (!featureFlagService.isEnabled("FEATURE_EXTENDED_SCOPE_ENABLED")
                    || !featureFlagService.isEnabled("FEATURE_BILLING_PAYMENT_ENABLED")) {
                return;
            }
            reconcileService.reconcile(event.contractId());
        } catch (RuntimeException e) {
            log.warn("更新後の料金照合を完了できませんでした contractId={}", event.contractId());
        }
    }
}
