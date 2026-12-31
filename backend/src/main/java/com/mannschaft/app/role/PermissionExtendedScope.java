package com.mannschaft.app.role;

import java.util.Collection;
import java.util.Set;

/**
 * 権限名の<b>範囲内／範囲外</b>の分類表（陣 A4-7 T3a。先行リリース 戦役 CMP-261201-2347）。
 *
 * <p>範囲外の機能（閉鎖キー {@code FEATURE_EXTENDED_SCOPE_ENABLED} で閉じる機能）に属する権限を {@link #OUT_OF_SCOPE}、
 * 範囲内の機能に属する権限を {@link #IN_SCOPE} に載せる。正本は陣立て書 §3。Flyway 適用後の {@code permissions} の全行が、
 * どちらか一方の表にだけ載っていることを {@code PermissionExtendedScopeCoverageIT}（S5a）が照合する
 * （権限を足す migration を書いたら、本表にも足さないと赤になる）。</p>
 *
 * <h2>閉鎖中の扱い（陣立て書 §2-4）</h2>
 * <ul>
 *   <li>(A) 保持: 既に保存されている紐付け・割当・既定権限の値は、閉鎖中も変えない。</li>
 *   <li>(B) 新規の実効を生まない: 範囲外の権限について新しく選ぶ操作（作成・追加・複製・新規割当・対象ロールの変更・
 *       既定権限での {@code MANAGE_FILES} の有効化）は 403 {@code FEATURE_GATE_001}。</li>
 *   <li>名前の絞り込み（T3b）: 閉鎖中は権限グループの応答とカタログに範囲外の名前を出さない（{@link #isVisible}）。</li>
 *   <li>(B の例外) 既定権限への戻り: MEMBER が一致する割当を失うと、保存済みの既定権限（{@code MANAGE_FILES}・
 *       {@code VIEW_OWN_HOURLY_RATE}）に戻る。範囲内の業務操作で効く箇所が無いので許容する
 *       （{@code PermissionExtendedScopeUsageGuardTest}（S5d）が固定する）。</li>
 * </ul>
 *
 * <h2>分類で判断したもの（T3a が確定）</h2>
 * <ul>
 *   <li>{@code SEND_PAID_TIMELINE}・{@code VIEW_TIMELINE_COST}: 有料配信（F09.14 前払いクレジット）は範囲外。</li>
 *   <li>{@code SEND_SAFETY_CONFIRMATION}: 安否確認（safetycheck）は範囲内。</li>
 *   <li>{@code jobs.manage}: 求人（jobmatching）は範囲外。陣立て書 §3 の調査で漏れていた（小文字の名前）。</li>
 *   <li>{@code SERVE_AS_STAFF}: カルテ（chart）とサービス記録（service）の担当者判定にだけ使う（CMP-261216-1048）。
 *       どちらも範囲外なので範囲外。</li>
 * </ul>
 */
public final class PermissionExtendedScope {

    /** 範囲内の機能に属する権限。 */
    public static final Set<String> IN_SCOPE = Set.of(
            "MANAGE_SCHEDULES", "MANAGE_POSTS", "MANAGE_CONTENT", "MANAGE_SURVEYS", "MANAGE_VOTES",
            "MANAGE_FRIEND_TEAMS", "MANAGE_ORG_AFFILIATION", "SEND_NOTIFICATION", "DELETE_OTHERS_CONTENT",
            "DASHBOARD_WIDGET_VISIBILITY_MANAGE", "MEMBER_SUBTAB_VISIBILITY_MANAGE",
            "MANAGE_TIMETABLE", "MANAGE_CHAT",
            "PROXY_CONSENT_APPROVE", "PROXY_INPUT_EXECUTE", "INVITE_MEMBERS", "CHANGE_MEMBER_ROLES",
            "REMOVE_MEMBERS", "EDIT_TEAM_SETTINGS", "MANAGE_INVITE_TOKENS", "MANAGE_ANNOUNCEMENTS",
            "SEND_SAFETY_CONFIRMATION");

    /** 範囲外の機能に属する権限。 */
    public static final Set<String> OUT_OF_SCOPE = Set.of(
            // 範囲内 API で参照のあるもの（陣立て書 §3 の表）
            "MANAGE_SHIFTS", "MANAGE_RESERVATIONS", "TEAM_BUDGET_VIEW", "BUDGET_VIEW", "MANAGE_FILES",
            "VIEW_OWN_HOURLY_RATE", "MANAGE_TEAM_BILLING", "MANAGE_ORGANIZATION_BILLING",
            "MANAGE_RECRUITMENT_PENALTIES", "RECEIPT_MANAGE",
            // 範囲内に参照の無いもの
            "MANAGE_CHARTS", "MANAGE_COMMITTEE", "MANAGE_PARKING", "MANAGE_RECRUITMENTS",
            "POINT_CARD_STAMP_ISSUE", "POINT_CARD_BALANCE_OPERATE", "POINT_CARD_BALANCE_REFUND",
            "PROPERTY_HISTORY_MANAGE", "PROPERTY_HISTORY_VIEW", "TEAM_LOYALTY_OPERATE", "VIEW_ATTENDANCE",
            "MANAGE_SUCCESSION_UNSEAL", "MANAGE_MEMBER", "MANAGE_TOURNAMENT", "BUDGET_ADMIN", "BUDGET_MANAGE",
            "TEAM_BUDGET_MANAGE", "MANAGE_TODO", "MANAGE_RESIDENCE_STATUS", "MANAGE_ADS",
            // T3a が確定したもの
            "SEND_PAID_TIMELINE", "VIEW_TIMELINE_COST", "jobs.manage", "SERVE_AS_STAFF");

    /** MEMBER の既定権限のうち、範囲外のもの（閉鎖中の既定権限の画面と保存から外す）。 */
    public static final String MEMBER_DEFAULT_OUT_OF_SCOPE = "MANAGE_FILES";

    private PermissionExtendedScope() {
    }

    /** 範囲外の権限か。表に無い名前は false（S5a が表の漏れを検出する）。 */
    public static boolean isOutOfScope(String permissionName) {
        return permissionName != null && OUT_OF_SCOPE.contains(permissionName);
    }

    /**
     * 応答に権限名を出してよいか（陣 A4-7 T3b・AC-8 (7)）。閉鎖中は範囲外の権限名を出さない。開放中はすべて出す。
     *
     * <p>権限グループの GET・書き込みの応答（{@code PermissionGroupService}）と権限カタログ（{@code PermissionCatalogService}）が
     * 共用する唯一の判定。名前を隠すと FE は範囲外の ID を送れなくなるので、権限グループの更新は表示版ヘッダを必須にし
     * （{@code ExtendedScopeViewTargets}）、閉鎖の版の更新では保存済みの範囲外の紐付けをサーバーが合成して残す。
     * 例外として、{@code GET /{slug}/me/permissions} は実効権限をそのまま返す（既定権限への戻りの許容。陣立て書 §2-4）。</p>
     *
     * @param permissionName 権限名
     * @param closed         閉鎖中か（{@code ExtendedScopeView#isClosed()}。1 要求の中で 1 回だけ評価した値を渡す）
     */
    public static boolean isVisible(String permissionName, boolean closed) {
        return !closed || !isOutOfScope(permissionName);
    }

    /** 1 つでも範囲外の権限を含むか。 */
    public static boolean containsOutOfScope(Collection<String> permissionNames) {
        return permissionNames != null && permissionNames.stream().anyMatch(PermissionExtendedScope::isOutOfScope);
    }
}
