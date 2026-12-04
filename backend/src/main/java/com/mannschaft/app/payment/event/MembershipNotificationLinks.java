package com.mannschaft.app.payment.event;

import com.mannschaft.app.payment.connect.ScopeKind;

/**
 * 会費（継続課金）の通知が指す FE の遷移先（{@code actionUrl}）の<b>唯一の定義</b>（CMP-261203-1520 ALC-1）。
 *
 * <p>通知の遷移先が FE に実在しないページ（404）を指す事故（{@code /me/membership-subscriptions} は FE に無く、
 * 実在するのは {@code /me/payments/subscriptions}）を防ぐため、遷移先はここの定数だけを使い、
 * 単体テスト {@code MembershipNotificationLinksTest} が FE の {@code frontend/app/pages} に実在することを検査する。
 * {@code {slug}} はチーム／組織の URL 識別子の置換位置。</p>
 */
public final class MembershipNotificationLinks {

    /** 払い手・受益者の遷移先: 自分の継続課金一覧（FE: {@code pages/me/payments/subscriptions.vue}）。 */
    public static final String MY_SUBSCRIPTIONS = "/me/payments/subscriptions";

    /**
     * 管理者の遷移先（チーム）: メンバー管理（FE: {@code pages/teams/[slug]/members.vue}）。
     * FE に管理者向けの会費画面は無いため、所属を失った会員を確かめられるメンバー管理へ導く。
     */
    public static final String TEAM_MEMBERS = "/teams/{slug}/members";

    /** 管理者の遷移先（組織）: メンバー管理（FE: {@code pages/organizations/[slug]/members.vue}）。 */
    public static final String ORG_MEMBERS = "/organizations/{slug}/members";

    /** スコープの slug が解決できないとき（削除済みなど）の遷移先: 通知一覧（FE: {@code pages/notifications}）。 */
    public static final String NOTIFICATIONS = "/notifications";

    private MembershipNotificationLinks() {
    }

    /**
     * 払い手・受益者の遷移先（S1）。自分の継続課金一覧は<b>払い手の契約しか出さない</b>ため、払い手でない受益者
     * （保護者払いの子）には空の一覧が開いてしまう。払い手には継続課金一覧、そうでなければ通知一覧。
     */
    public static String forContractParty(Long recipientUserId, Long payerUserId) {
        return recipientUserId != null && recipientUserId.equals(payerUserId) ? MY_SUBSCRIPTIONS : NOTIFICATIONS;
    }

    /** 管理者の遷移先。slug が解決できなければ通知一覧。 */
    public static String adminMembers(ScopeKind scopeKind, String slug) {
        if (slug == null || slug.isBlank() || scopeKind == null) {
            return NOTIFICATIONS;
        }
        String template = scopeKind == ScopeKind.ORG ? ORG_MEMBERS : TEAM_MEMBERS;
        return template.replace("{slug}", slug);
    }
}
