package com.mannschaft.app.payment.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryResult;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.role.service.RoleService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 受益者の適格喪失による会費契約の期末解約を、払い手・受益者・スコープの管理者へ通知するリスナー
 * （CMP-261203-1520・AC10）。
 *
 * <p>金型は {@link MembershipPayerWithdrawalNotificationListener}。業務トランザクションの commit 後
 * （{@code AFTER_COMMIT}）に非同期（{@code event-pool}）で発火する。宛先は
 * <ul>
 *   <li>払い手・受益者（別人なら両方）— 個人向けの文面（{@code notification.membership.eligibility_lost.*}）</li>
 *   <li>スコープの管理者（TEAM は {@code RoleService#getAdminUserIdsByTeamId}、ORG は
 *       {@code getAdminUserIdsByOrganizationId}。ADMIN/DEPUTY_ADMIN）— 管理者向けの文面
 *       （{@code notification.membership.eligibility_lost.admin.*}）</li>
 * </ul>
 * 同じ人が複数の役を兼ねるときは 1 通だけ（個人向けを優先）。locale は別スレッドで動くため
 * {@link UserLocaleCache} で受信者ごとに解決する。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MembershipEligibilityLossNotificationListener {

    /** 通知種別。 */
    private static final String NOTIFICATION_TYPE = "MEMBERSHIP_ELIGIBILITY_LOST";

    /** sourceType（F00 visibility マッパー未登録＝fail-soft で素通り。{@code sourceId} も null）。 */
    private static final String SOURCE_TYPE = "MEMBERSHIP_SUBSCRIPTION";

    /** 払い手・受益者の遷移先（払い手の継続課金一覧。受益者は一覧に出ないが共通導線として同じ URL）。 */
    private static final String ACTION_URL = "/me/membership-subscriptions";

    private final NotificationDeliveryRunner notificationDeliveryRunner;
    private final RoleService roleService;
    private final UserLocaleCache userLocaleCache;
    private final MessageSource messageSource;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.DROP_WHEN_DISABLED,
            gateKeys = "FEATURE_BILLING_PAYMENT_ENABLED",
            reason = "決済・課金を閉栓すれば継続課金そのものが動かず、この通知は期末解約の付随予告に過ぎない。再生されず失われても Stripe 側の期末解約予約と DB の状態は壊れない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onMembershipEligibilityLossNotification(MembershipEligibilityLossNotificationEvent event) {
        // 宛先: 個人向け（払い手・受益者）を先に、管理者向けを後に。重複は個人向けを優先して 1 通にする。
        Set<Long> personal = new LinkedHashSet<>();
        if (event.payerUserId() != null) {
            personal.add(event.payerUserId());
        }
        if (event.beneficiaryUserId() != null) {
            personal.add(event.beneficiaryUserId());
        }
        Set<Long> admins = new LinkedHashSet<>(resolveAdmins(event));
        admins.removeAll(personal);

        List<Long> allRecipients = new ArrayList<>(personal);
        allRecipients.addAll(admins);
        if (allRecipients.isEmpty()) {
            log.debug("適格喪失の期末解約通知: 宛先なし subscriptionId={}", event.subscriptionId());
            return;
        }

        Map<Long, String> locales;
        try {
            locales = userLocaleCache.getLocales(allRecipients);
        } catch (Exception e) {
            log.warn("適格喪失の期末解約通知の locale 解決に失敗（既定 locale で継続）: subscriptionId={}, error={}",
                    event.subscriptionId(), e.getMessage());
            locales = Map.of();
        }

        for (Long recipientUserId : allRecipients) {
            boolean admin = admins.contains(recipientUserId);
            Locale locale = Locale.forLanguageTag(locales.getOrDefault(recipientUserId, "ja"));
            try {
                NotificationDeliveryResult result =
                        notificationDeliveryRunner.sendOne(buildRequest(recipientUserId, admin, event, locale));
                if (result == NotificationDeliveryResult.VISIBILITY_DENIED) {
                    log.warn("適格喪失の期末解約通知が visibility deny によりスキップされました: "
                            + "recipientUserId={}, subscriptionId={}", recipientUserId, event.subscriptionId());
                }
            } catch (Exception e) {
                // 1 人の失敗で他の宛先を止めない。
                log.error("適格喪失の期末解約通知の配送に失敗しました: recipientUserId={}, subscriptionId={}",
                        recipientUserId, event.subscriptionId(), e);
            }
        }
    }

    /** スコープの管理者を引く。解決に失敗しても個人向けの配送は続ける。 */
    private List<Long> resolveAdmins(MembershipEligibilityLossNotificationEvent event) {
        if (event.scopeId() == null || event.scopeKind() == null) {
            return List.of();
        }
        try {
            List<Long> admins = event.scopeKind() == ScopeKind.ORG
                    ? roleService.getAdminUserIdsByOrganizationId(event.scopeId())
                    : roleService.getAdminUserIdsByTeamId(event.scopeId());
            return admins == null ? List.of() : admins;
        } catch (Exception e) {
            log.error("適格喪失の期末解約通知: スコープ管理者の解決に失敗しました（個人向けは継続） "
                    + "subscriptionId={}, scopeKind={}, scopeId={}",
                    event.subscriptionId(), event.scopeKind(), event.scopeId(), e);
            return List.of();
        }
    }

    /** 通知配送要求を組み立てる（業務 tx 外・AFTER_COMMIT 後に実行される）。 */
    private NotificationDeliveryRequest buildRequest(Long recipientUserId, boolean admin,
                                                    MembershipEligibilityLossNotificationEvent event,
                                                    Locale locale) {
        // 期末日が未確定のときは、受信者のロケールの語（messages の ...period_end_unset）を差し込む。
        String periodEndText = event.currentPeriodEnd() != null
                ? event.currentPeriodEnd().toString()
                : messageSource.getMessage("notification.membership.eligibility_lost.period_end_unset", null,
                        "期末", locale);
        Object[] args = {periodEndText};
        String keyPrefix = admin
                ? "notification.membership.eligibility_lost.admin"
                : "notification.membership.eligibility_lost";
        String defaultTitle = admin
                ? "所属を終えた会員の会費契約が期末で終了します"
                : "メンバーシップが期末で終了します";
        String defaultBody = admin
                ? "所属を終えた会員の会費の継続課金は、現在の期間の終了（" + periodEndText + "）をもって終了します。"
                : "所属の終了に伴い、メンバーシップは現在の期間の終了（" + periodEndText
                        + "）をもって終了します。継続をご希望の場合は、あらためてお申し込みください。";
        return new NotificationDeliveryRequest(
                recipientUserId,
                NOTIFICATION_TYPE,
                NotificationPriority.HIGH,
                messageSource.getMessage(keyPrefix + ".title", null, defaultTitle, locale),
                messageSource.getMessage(keyPrefix + ".body", args, defaultBody, locale),
                SOURCE_TYPE,
                null,
                toNotificationScopeType(event.scopeKind()),
                event.scopeId(),
                ACTION_URL,
                event.beneficiaryUserId());
    }

    /** {@code ORG} → {@code ORGANIZATION} の綴り変換（{@code valueOf("ORG")} は不一致で即死する）。 */
    private NotificationScopeType toNotificationScopeType(ScopeKind scopeKind) {
        return scopeKind == ScopeKind.ORG ? NotificationScopeType.ORGANIZATION : NotificationScopeType.TEAM;
    }
}
