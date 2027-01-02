package com.mannschaft.app.notification;

import lombok.Getter;

import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

/**
 * F04.3 通知種別カタログ（設計書 §5 通知種別一覧）。
 *
 * <p>各種別は優先度（{@link NotificationPriority}）・ソース種別・表示ラベルキー
 * （{@code MessageSource} キー）・既定 ON/OFF を保持する。</p>
 *
 * <p><b>ロック種別</b>: {@code priority == URGENT} の種別はユーザー設定で無効化できない
 * （{@link #isLocked()} が true）。配信判定では全チャネル強制配信となる。</p>
 *
 * <p><b>既定 OFF</b>: {@code DAILY_DIGEST} のみ opt-in 方式で既定 OFF
 * （{@link #isDefaultEnabled()} が false）。それ以外は既定 ON。</p>
 *
 * <p>VARCHAR 永続化との後方互換のため、{@code notification_type_preferences.notification_type}
 * は本 enum の {@code name()} を文字列として保存する。</p>
 */
@Getter
public enum NotificationType {

    SCHEDULE_CREATED(NotificationPriority.NORMAL, "SCHEDULE"),
    SCHEDULE_UPDATED(NotificationPriority.NORMAL, "SCHEDULE"),
    SCHEDULE_CANCELLED(NotificationPriority.HIGH, "SCHEDULE"),
    ATTENDANCE_REMINDER(NotificationPriority.HIGH, "SCHEDULE"),
    ATTENDANCE_RESPONDED(NotificationPriority.LOW, "SCHEDULE"),
    RESERVATION_REMINDER(NotificationPriority.HIGH, "RESERVATION"),
    RESERVATION_CONFIRMED(NotificationPriority.NORMAL, "RESERVATION"),
    RESERVATION_CANCELLED(NotificationPriority.HIGH, "RESERVATION"),
    CHAT_MENTION(NotificationPriority.NORMAL, "CHAT_MESSAGE"),
    CHAT_DM(NotificationPriority.NORMAL, "CHAT_MESSAGE"),
    TIMELINE_MENTION(NotificationPriority.NORMAL, "TIMELINE_POST"),
    TIMELINE_REPLY(NotificationPriority.LOW, "TIMELINE_POST"),
    BLOG_PUBLISHED(NotificationPriority.NORMAL, "BLOG_POST"),
    /** 個人記事の掲載申請が届いた旨のスコープ管理者向け通知（CMP-261207-0834）。 */
    BLOG_PUBLICATION_REQUESTED(NotificationPriority.NORMAL, "BLOG_POST"),
    /** 承認不要設定により個人記事が即時に掲載された旨のスコープ管理者向け通知（CMP-261207-0834）。 */
    BLOG_PUBLICATION_AUTO_PUBLISHED(NotificationPriority.NORMAL, "BLOG_POST"),
    /** 掲載申請が承認された旨の申請者向け通知（CMP-261207-0834）。 */
    BLOG_PUBLICATION_APPROVED(NotificationPriority.NORMAL, "BLOG_POST"),
    /** 掲載申請が却下された旨の申請者向け通知（理由つき。CMP-261207-0834）。 */
    BLOG_PUBLICATION_REJECTED(NotificationPriority.NORMAL, "BLOG_POST"),
    ANNOUNCEMENT(NotificationPriority.HIGH, "BLOG_POST"),
    SURVEY_CREATED(NotificationPriority.NORMAL, "SURVEY"),
    SAFETY_CHECK(NotificationPriority.URGENT, "SAFETY_CHECK"),
    MEMBER_JOINED(NotificationPriority.LOW, "USER"),
    MODULE_AVAILABLE(NotificationPriority.LOW, "MODULE"),
    SYSTEM_NOTICE(NotificationPriority.NORMAL, "SYSTEM"),
    /** L1-M: 承認済み業務操作の遅延・隔離・実復旧。 */
    MODULE_EVENT_NOTICE(NotificationPriority.NORMAL, "MODULE_EVENT_NOTICE"),
    RESERVATION_RECEIVED(NotificationPriority.HIGH, "RESERVATION"),
    RESERVATION_PENDING_APPROVAL(NotificationPriority.HIGH, "RESERVATION"),
    RESERVATION_CANCELLED_BY_MEMBER(NotificationPriority.NORMAL, "RESERVATION"),
    /** F03.4.5 §6.1: 満席枠のキャンセルで空きが出たときのキャンセル待ち一斉通知（HIGH）。 */
    RESERVATION_WAITLIST_OPENING(NotificationPriority.HIGH, "RESERVATION"),
    /**
     * F03.4.5 §6.3: 仮押さえ(PENDING)が承認されないまま期限切れになり自動キャンセルされた旨の
     * 申込者向け通知（NORMAL）。管理者の不作為による失効であり緊急性は無いため HIGH にしない。
     */
    RESERVATION_PENDING_EXPIRED(NotificationPriority.NORMAL, "RESERVATION"),
    /**
     * CMP-261216-1048 PR-3: 予約枠テンプレの担当者が担当スタッフになれないことの管理者向け通知（NORMAL）。
     * 同じテンプレについて直るまで 1 回だけ送る（最大 1 回）。枠は担当なしで作られ、予約受付は止まらないため HIGH にしない。
     */
    RESERVATION_TEMPLATE_STAFF_UNASSIGNABLE(NotificationPriority.NORMAL, "RESERVATION"),
    /** F09.9: 送信 Webhook の宛先が、最終失敗の連続で自動停止したことの ADMIN 向け通知。 */
    WEBHOOK_ENDPOINT_DISABLED(NotificationPriority.HIGH, "WEBHOOK_ENDPOINT"),
    /** F07.6: インシデントの報告（管理者向け。緊急度 CRITICAL の報告は URGENT で送る。以下 INCIDENT_* は CMP-261230-0855）。 */
    INCIDENT_REPORTED(NotificationPriority.NORMAL, "INCIDENT"),
    /** F07.6: インシデントの割当（割り当てられた担当者向け）。 */
    INCIDENT_ASSIGNED(NotificationPriority.NORMAL, "INCIDENT"),
    /** F07.6: インシデントの受付（報告者向け）。 */
    INCIDENT_ACKNOWLEDGED(NotificationPriority.NORMAL, "INCIDENT"),
    /** F07.6: インシデントの解決（報告者向け。確認を依頼する）。 */
    INCIDENT_RESOLVED(NotificationPriority.NORMAL, "INCIDENT"),
    /** F07.6: インシデントの再オープン（担当者と管理者向け。理由つき）。 */
    INCIDENT_REOPENED(NotificationPriority.HIGH, "INCIDENT"),
    /** F07.6: 報告者の確認後のクローズ（報告者向け）。 */
    INCIDENT_CLOSED(NotificationPriority.LOW, "INCIDENT"),
    /** F07.6: 報告者の確認を待たないクローズ（報告者と担当者向け）。 */
    INCIDENT_FORCE_CLOSED(NotificationPriority.HIGH, "INCIDENT"),
    /**
     * F07.6: SLA 超過（管理者と担当者向け）。送るときは URGENT だが、ここを URGENT にすると {@link #isLocked()} になり
     * 利用者が受信を切れなくなるため、HIGH に置く。
     */
    INCIDENT_SLA_BREACHED(NotificationPriority.HIGH, "INCIDENT"),
    INQUIRY_RECEIVED(NotificationPriority.HIGH, "CHAT_MESSAGE"),
    /** 日次ダイジェスト。opt-in 方式のため既定 OFF。 */
    DAILY_DIGEST(NotificationPriority.LOW, "SYSTEM", false),
    TODO_HANDED_OFF(NotificationPriority.NORMAL, "TODO"),
    /**
     * F01.2: オーナー委譲（承諾型）の打診が指名相手に届いたことの到達通知（HIGH）。
     * 宛先が承諾/辞退画面（{@code /teams|organizations/{slug}/members?offerId=...}）へ到達するための導線。
     */
    OWNERSHIP_TRANSFER_OFFERED(NotificationPriority.HIGH, "USER"),
    /** F01.2: オーナー委譲の打診が指名相手に辞退されたことの発行者向け通知（NORMAL・設計書 step 辞退）。 */
    OWNERSHIP_TRANSFER_DECLINED(NotificationPriority.NORMAL, "USER"),

    /** F20.3 ベータ特典: 付与（本人・02 §3 / §6.5）。 */
    BETA_PERK_GRANTED(NotificationPriority.NORMAL, "BETA_PERK"),
    /** F20.3 ベータ特典: 取消（本人・02 §4.2 / §6.5）。 */
    BETA_PERK_REVOKED(NotificationPriority.HIGH, "BETA_PERK"),
    /** F20.3 ベータ特典: 期間延長（本人・02 §4.3 / §6.5）。 */
    BETA_PERK_EXTENDED(NotificationPriority.NORMAL, "BETA_PERK"),
    /** F20.3 ベータ特典: 審査フラグ設定（運営向け・02 §5 / §6.5・notifyAll）。 */
    BETA_PERK_REVIEW_FLAGGED(NotificationPriority.NORMAL, "BETA_PERK"),

    /**
     * 柱①ADMINゼロ根治: 退会purge経路（承諾スキップの強制委譲）で管理者に自動指名されたことの通知。
     * 正本: docs/architecture/account_purge_last_admin_succession.md §11。
     */
    ADMIN_SUCCESSION_FORCED(NotificationPriority.HIGH, "USER"),

    /** 柱③-A: MEMBER 参加申請を受理した旨の ADMIN/DEPUTY_ADMIN 向け通知（CMP-260901-1538）。 */
    JOIN_REQUEST_RECEIVED(NotificationPriority.NORMAL, "USER"),
    /** 柱③-A: 参加申請が承認された旨の申請者向け通知（CMP-260901-1538）。 */
    JOIN_REQUEST_APPROVED(NotificationPriority.NORMAL, "USER"),
    /** 柱③-A: 参加申請が却下された旨の申請者向け通知（CMP-260901-1538）。 */
    JOIN_REQUEST_REJECTED(NotificationPriority.NORMAL, "USER"),
    /** 失効した招待から登録した利用者が再招待を依頼した旨の招待権限者向け通知（CMP-261107-1833）。 */
    INVITE_REISSUE_REQUESTED(NotificationPriority.NORMAL, "USER"),
    /** 再招待の依頼に応じて新しい招待が発行された旨の依頼者向け通知（CMP-261107-1833 PR3）。 */
    INVITE_REISSUED(NotificationPriority.NORMAL, "USER"),
    /** 再招待の依頼が見送られた旨の依頼者向け通知（CMP-261107-1833 PR3）。 */
    INVITE_REISSUE_DECLINED(NotificationPriority.NORMAL, "USER"),
    NEW_DEVICE_LOGIN(NotificationPriority.HIGH, "USER"),

    RECRUITMENT_PENALTY_LIFTED(NotificationPriority.NORMAL, "RECRUITMENT_PENALTY"),
    RECRUITMENT_WAIVER_RESULT(NotificationPriority.NORMAL, "RECRUITMENT_WAIVER_RESULT"),
    RECRUITMENT_WAIVER_REPEAT_ALERT(NotificationPriority.HIGH, "RECRUITMENT_WAIVER_REPEAT_ALERT"),
    /** F03.11: ペナルティ発動時に本人が確認する緊急通知。 */
    RECRUITMENT_PENALTY_APPLIED(NotificationPriority.URGENT, "CONFIRMABLE_NOTIFICATION"),

    /** F01.2.1 §6.7: チーム加盟（申請・招待・離脱・除名等）の通知。sourceType は TEAM_ORG_MEMBERSHIP。 */
    TEAM_ORG_APPLICATION_RECEIVED(NotificationPriority.NORMAL, "TEAM_ORG_MEMBERSHIP"),
    TEAM_ORG_APPLICATION_APPROVED(NotificationPriority.NORMAL, "TEAM_ORG_MEMBERSHIP"),
    TEAM_ORG_APPLICATION_REJECTED(NotificationPriority.NORMAL, "TEAM_ORG_MEMBERSHIP"),
    TEAM_ORG_INVITE_RECEIVED(NotificationPriority.NORMAL, "TEAM_ORG_MEMBERSHIP"),
    TEAM_ORG_INVITE_ACCEPTED(NotificationPriority.NORMAL, "TEAM_ORG_MEMBERSHIP"),
    TEAM_ORG_PENDING_EXPIRED(NotificationPriority.NORMAL, "TEAM_ORG_MEMBERSHIP"),
    TEAM_ORG_PENDING_CANCELLED_BY_SYSTEM(NotificationPriority.NORMAL, "TEAM_ORG_MEMBERSHIP"),
    TEAM_ORG_MEMBERSHIP_LEFT(NotificationPriority.NORMAL, "TEAM_ORG_MEMBERSHIP"),
    TEAM_ORG_MEMBERSHIP_REMOVED(NotificationPriority.NORMAL, "TEAM_ORG_MEMBERSHIP"),

    PARKING_APPLICATION_APPROVED(NotificationPriority.NORMAL, "PARKING_APPLICATION"),
    PARKING_APPLICATION_REJECTED(NotificationPriority.NORMAL, "PARKING_APPLICATION"),
    PARKING_LOTTERY_RESULT(NotificationPriority.NORMAL, "PARKING_APPLICATION");

    /** 範囲外の機能に属する種別。 */
    private static final Set<NotificationType> EXTENDED_SCOPE = EnumSet.of(
            RESERVATION_REMINDER, RESERVATION_CONFIRMED, RESERVATION_CANCELLED, RESERVATION_RECEIVED,
            RESERVATION_PENDING_APPROVAL, RESERVATION_CANCELLED_BY_MEMBER, RESERVATION_WAITLIST_OPENING,
            RESERVATION_PENDING_EXPIRED, RESERVATION_TEMPLATE_STAFF_UNASSIGNABLE,
            BETA_PERK_GRANTED, BETA_PERK_REVOKED, BETA_PERK_EXTENDED, BETA_PERK_REVIEW_FLAGGED,
            RECRUITMENT_PENALTY_LIFTED, RECRUITMENT_WAIVER_RESULT, RECRUITMENT_WAIVER_REPEAT_ALERT,
            RECRUITMENT_PENALTY_APPLIED, WEBHOOK_ENDPOINT_DISABLED,
            INCIDENT_REPORTED, INCIDENT_ASSIGNED, INCIDENT_ACKNOWLEDGED, INCIDENT_RESOLVED, INCIDENT_REOPENED,
            INCIDENT_CLOSED, INCIDENT_FORCE_CLOSED, INCIDENT_SLA_BREACHED,
            PARKING_APPLICATION_APPROVED, PARKING_APPLICATION_REJECTED, PARKING_LOTTERY_RESULT);

    private final NotificationPriority priority;
    private final String sourceType;
    /** 既定で受信 ON か。DAILY_DIGEST のみ false（opt-in）。 */
    private final boolean defaultEnabled;

    NotificationType(NotificationPriority priority, String sourceType) {
        this(priority, sourceType, true);
    }

    NotificationType(NotificationPriority priority, String sourceType, boolean defaultEnabled) {
        this.priority = priority;
        this.sourceType = sourceType;
        this.defaultEnabled = defaultEnabled;
    }

    /**
     * 表示ラベルの {@code MessageSource} キー。
     * 例: {@code notification.type.SCHEDULE_CREATED.label}
     *
     * @return MessageSource ラベルキー
     */
    public String getLabelKey() {
        return "notification.type." + name() + ".label";
    }

    /**
     * ユーザー設定で無効化できない（ロックされた）種別か。
     * URGENT 種別は全チャネル強制配信のためロックされる。
     *
     * @return ロックされている場合 true
     */
    public boolean isLocked() {
        return priority == NotificationPriority.URGENT;
    }

    /**
     * 範囲外の機能（予約・ベータ特典・募集・送信 Webhook・インシデント）に属する種別か（陣 A4-7 T2。先行リリース 戦役 CMP-261201-2347）。
     *
     * <p>範囲外が閉じている間は、通知種別設定の一覧から外し、更新も拒否する（配信と保存値は変えない）。
     * 種別を足すときは、{@code NotificationTypeExtendedScopeTest} でも範囲内・範囲外のどちらかに分類する。</p>
     *
     * @return 範囲外なら true
     */
    public boolean isExtendedScope() {
        return EXTENDED_SCOPE.contains(this);
    }

    /**
     * 文字列（永続化された notification_type）から enum を安全に解決する。
     *
     * @param value notification_type 値
     * @return 該当する {@link NotificationType}。未知の値は空
     */
    public static Optional<NotificationType> fromValue(String value) {
        if (value == null) {
            return Optional.empty();
        }
        for (NotificationType type : values()) {
            if (type.name().equals(value)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }
}
