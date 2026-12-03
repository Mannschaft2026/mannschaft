package com.mannschaft.app.payment.event;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryResult;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.team.service.TeamService;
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
 * （{@code AFTER_COMMIT}）に非同期（{@code event-pool}）で発火する。宛先ごとに文面を分ける（ALC-3）:</p>
 * <ul>
 *   <li><b>受益者</b>（払い手を兼ねる場合を含む）— 「{団体名}の会費」。キー {@code ...eligibility_lost.beneficiary.*}</li>
 *   <li><b>払い手（受益者とは別人）</b>— 保護者向け。「{受益者名}さんの{団体名}の会費」。キー {@code ...eligibility_lost.payer.*}</li>
 *   <li><b>スコープの管理者</b>（ADMIN/DEPUTY_ADMIN）— 「{会員名}さんの…」。キー {@code ...eligibility_lost.admin.*}</li>
 * </ul>
 * <p>きっかけに合わせて文言も分ける: 団体（チーム／組織）がアーカイブ・削除されているときは {@code scope_ended}、
 * それ以外（所属の終了・降格）は {@code membership_ended}（「所属の終了」と書かない）。きっかけは通知の時点の
 * スコープの状態（アーカイブ済み・削除済み）から判定する。
 * 同じ人が複数の役を兼ねるときは 1 通だけ（個人向けを優先）。locale は別スレッドで動くため
 * {@link UserLocaleCache} で受信者ごとに解決する。</p>
 *
 * <p>遷移先は {@link MembershipNotificationLinks}（FE に実在するページ）。払い手・受益者は自分の継続課金一覧、
 * 管理者はスコープのメンバー管理。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MembershipEligibilityLossNotificationListener {

    /** 通知種別。 */
    private static final String NOTIFICATION_TYPE = "MEMBERSHIP_ELIGIBILITY_LOST";

    /** sourceType（F00 visibility マッパー未登録＝fail-soft で素通り。{@code sourceId} も null）。 */
    private static final String SOURCE_TYPE = "MEMBERSHIP_SUBSCRIPTION";

    /** 受信者の役。訳キーの一部になる。 */
    private enum Audience {
        BENEFICIARY("beneficiary"), PAYER("payer"), ADMIN("admin");

        private final String keySegment;

        Audience(String keySegment) {
            this.keySegment = keySegment;
        }
    }

    /** 通知の時点のスコープの状態。 */
    private record ScopeInfo(String name, boolean ended, String slug) {
    }

    private static final String KEY_BASE = "notification.membership.eligibility_lost.";

    private final NotificationDeliveryRunner notificationDeliveryRunner;
    private final RoleService roleService;
    private final UserLocaleCache userLocaleCache;
    private final MessageSource messageSource;
    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final NameResolverService nameResolverService;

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

        ScopeInfo scope = resolveScope(event);
        String beneficiaryName = resolveBeneficiaryName(event);

        for (Long recipientUserId : allRecipients) {
            Audience audience = admins.contains(recipientUserId) ? Audience.ADMIN
                    : recipientUserId.equals(event.beneficiaryUserId()) ? Audience.BENEFICIARY : Audience.PAYER;
            Locale locale = Locale.forLanguageTag(locales.getOrDefault(recipientUserId, "ja"));
            try {
                NotificationDeliveryResult result = notificationDeliveryRunner.sendOne(
                        buildRequest(recipientUserId, audience, event, scope, beneficiaryName, locale));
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

    /**
     * スコープ（チーム／組織）の名前・存続状態・URL 識別子を引く。アーカイブ済み・論理削除済み（サマリが空）は
     * {@code ended}。引けなくても通知は止めない（名前は訳の既定語、URL は通知一覧へ退避）。
     */
    private ScopeInfo resolveScope(MembershipEligibilityLossNotificationEvent event) {
        if (event.scopeId() == null || event.scopeKind() == null) {
            return new ScopeInfo(null, false, null);
        }
        try {
            // 削除済みも含めて名前と終了状態を引く（論理削除をきっかけにした通知でも団体名を出すため・S2）。
            if (event.scopeKind() == ScopeKind.ORG) {
                var summary = organizationService.findOrganizationClosureSummaryIncludingDeleted(event.scopeId());
                // URL 用の slug は存続中の組織だけ。削除済みは引けず、管理者は通知一覧へ退避する。
                String slug = organizationService.getSlugsByIds(List.of(event.scopeId())).get(event.scopeId());
                return new ScopeInfo(summary.map(OrganizationService.OrganizationClosureSummary::name).orElse(null),
                        summary.isEmpty() || summary.get().closed(), slug);
            }
            var summary = teamService.findTeamClosureSummaryIncludingDeleted(event.scopeId());
            String slug = teamService.getSlugsByIds(List.of(event.scopeId())).get(event.scopeId());
            return new ScopeInfo(summary.map(TeamService.TeamClosureSummary::name).orElse(null),
                    summary.isEmpty() || summary.get().closed(), slug);
        } catch (Exception e) {
            log.warn("適格喪失の期末解約通知: スコープの情報を引けませんでした（既定語・通知一覧で継続） subscriptionId={}",
                    event.subscriptionId(), e);
            return new ScopeInfo(null, false, null);
        }
    }

    /** 受益者の表示名（払い手・管理者向けの文面に入れる）。引けなければ null（訳の既定語を使う）。 */
    private String resolveBeneficiaryName(MembershipEligibilityLossNotificationEvent event) {
        if (event.beneficiaryUserId() == null) {
            return null;
        }
        try {
            return nameResolverService.resolveUserDisplayNames(List.of(event.beneficiaryUserId()))
                    .get(event.beneficiaryUserId());
        } catch (Exception e) {
            log.warn("適格喪失の期末解約通知: 受益者の表示名を引けませんでした（既定語で継続） subscriptionId={}",
                    event.subscriptionId(), e);
            return null;
        }
    }

    /** 通知配送要求を組み立てる（業務 tx 外・AFTER_COMMIT 後に実行される）。 */
    private NotificationDeliveryRequest buildRequest(Long recipientUserId, Audience audience,
                                                    MembershipEligibilityLossNotificationEvent event,
                                                    ScopeInfo scope, String beneficiaryName, Locale locale) {
        // 期末日が未確定のときは、受信者のロケールの語（messages の ...period_end_unset）を差し込む。
        String periodEndText = event.currentPeriodEnd() != null
                ? event.currentPeriodEnd().toString()
                : messageSource.getMessage(KEY_BASE + "period_end_unset", null, "期末", locale);
        String scopeName = scope.name() != null ? scope.name()
                : messageSource.getMessage(KEY_BASE + "scope_unknown", null, "所属先", locale);
        String memberName = beneficiaryName != null ? beneficiaryName
                : messageSource.getMessage(KEY_BASE + "member_unknown", null, "会員", locale);

        // 引数: 受益者向け {団体名, 期末}、払い手・管理者向け {受益者名, 団体名, 期末}。
        Object[] args = audience == Audience.BENEFICIARY
                ? new Object[] {scopeName, periodEndText}
                : new Object[] {memberName, scopeName, periodEndText};
        String keyPrefix = KEY_BASE + audience.keySegment + "." + (scope.ended() ? "scope_ended" : "membership_ended");
        // 管理者はメンバー管理。受益者は払い手でなければ継続課金一覧が空になるため通知一覧（S1）。払い手は継続課金一覧。
        // 団体が終了（アーカイブ・削除）しているときは、アーカイブ済みでも管理者の GET が 403 VISIBILITY_001 になり
        // FE が Not found を出すため、メンバー管理へは導かず通知一覧へ（D1）。
        String actionUrl = audience == Audience.ADMIN
                ? MembershipNotificationLinks.adminMembers(event.scopeKind(), scope.ended() ? null : scope.slug())
                : MembershipNotificationLinks.forContractParty(recipientUserId, event.payerUserId());
        return new NotificationDeliveryRequest(
                recipientUserId,
                NOTIFICATION_TYPE,
                NotificationPriority.HIGH,
                messageSource.getMessage(keyPrefix + ".title", args, defaultTitle(audience), locale),
                messageSource.getMessage(keyPrefix + ".body", args, defaultBody(audience, scope.ended(), args), locale),
                SOURCE_TYPE,
                null,
                toNotificationScopeType(event.scopeKind()),
                event.scopeId(),
                actionUrl,
                event.beneficiaryUserId());
    }

    /** 訳が欠けたときの既定の件名（日本語）。 */
    private static String defaultTitle(Audience audience) {
        return audience == Audience.BENEFICIARY ? "会費が期末で終了します" : "会員の会費が期末で終了します";
    }

    /** 訳が欠けたときの既定の本文（日本語）。きっかけ（団体の終了／所属の終了）に合わせる。 */
    private static String defaultBody(Audience audience, boolean scopeEnded, Object[] args) {
        String periodEnd = String.valueOf(args[args.length - 1]);
        String cause = scopeEnded ? "団体のアーカイブ・削除に伴い" : "所属の終了に伴い";
        return cause + "、会費の継続課金は現在の期間の終了（" + periodEnd + "）をもって終了します。";
    }

    /** {@code ORG} → {@code ORGANIZATION} の綴り変換（{@code valueOf("ORG")} は不一致で即死する）。 */
    private NotificationScopeType toNotificationScopeType(ScopeKind scopeKind) {
        return scopeKind == ScopeKind.ORG ? NotificationScopeType.ORGANIZATION : NotificationScopeType.TEAM;
    }
}
