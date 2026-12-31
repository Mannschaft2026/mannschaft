package com.mannschaft.app.notification.fanout;

/**
 * fan-out 通知の文面テンプレート種別（Issue #2871）。
 *
 * <p>enqueue は「描画済みの文字列」ではなく<b>本 enum ＋ 型付き引数</b>を受け取り、
 * その場で 6 配信ロケールぶんの文面を描画して子表 {@code notification_fanout_job_messages} に保存する。
 * ジョブ表に {@code title_key} / {@code body_key} という<b>キー文字列の列を持たせない</b>のは、
 * 「存在しないキーが列に入りうる」状態を作らないためである（enum なら参照時点でコンパイル時に閉じる）。</p>
 *
 * <h2>村の 4 分岐をキーで表す理由</h2>
 * <p>行事追加 / 明日開催 / 寄合日程確定 / 祭り開始は、語順・文意・助詞まで異なる別テンプレートであり、
 * 「種別」を引数として properties に渡すと properties 側に分岐ロジックを持ち込むことになる
 * （{@code choice} 形式の温床）。そこで 4 種を別の {@link FanoutMessageKind} として持ち、
 * <b>引数は行事名ただ 1 つ</b>に保つ。</p>
 *
 * <h2>引数は「利用者が書いた中身」だけ</h2>
 * <p>{@code arg0} / {@code arg1} に載せるのはアンケート名・行事名・予定名といった
 * <b>利用者が書いた文字列</b>のみであり、これらは翻訳せずそのまま配る。翻訳するのは
 * properties 側の「枠」だけである。引数はすべて {@code String}（数値・日時は 1 つも無い）ため、
 * {@code MessageFormat} の数値既定書式（3 桁区切り）の影響を受けない。</p>
 */
public enum FanoutMessageKind {

    /** L1-M: 継続遅延の固定文面。診断・業務入力は含めない。 */
    MODULE_EVENT_DELAYED("notification.fanout.moduleEvent.delayed.title",
            "notification.fanout.moduleEvent.delayed.body", 0),
    /** L1-M: 隔離の固定文面。 */
    MODULE_EVENT_QUARANTINED("notification.fanout.moduleEvent.quarantined.title",
            "notification.fanout.moduleEvent.quarantined.body", 0),
    /** L1-M: 全 listener と業務の完了が確認された復旧の固定文面。 */
    MODULE_EVENT_RECOVERED("notification.fanout.moduleEvent.recovered.title",
            "notification.fanout.moduleEvent.recovered.body", 0),

    /** アンケート公開（組織スコープ×ALL）。{@code arg0} = アンケート名。 */
    SURVEY_PUBLISHED("notification.fanout.survey.published.title",
            "notification.fanout.survey.published.body", 1),

    /** キープ→予定 変換（TEAM スコープ）。{@code arg0} = キープ（予定）のタイトル。 */
    SCHEDULE_KEEP_CONVERTED("notification.fanout.scheduleKeep.converted.title",
            "notification.fanout.scheduleKeep.converted.body", 1),

    /** シフト公開。可変部分なし＝全文がアプリの文言。 */
    SHIFT_PUBLISHED("notification.fanout.shift.published.title",
            "notification.fanout.shift.published.body", 0),

    /** シフト公開時に時給未設定を検出したときの固定文面。 */
    SHIFT_BUDGET_HOURLY_RATE_MISSING("notification.shiftBudget.hourlyRateMissing.title",
            "notification.shiftBudget.hourlyRateMissing.body", 0),

    /** 公開予算が閾値に到達したときの文面。{@code arg0} = タイトルの閾値。 */
    SHIFT_BUDGET_THRESHOLD_80("notification.shiftBudget.thresholdAlert.title",
            "notification.shiftBudget.thresholdAlert.body80", 1),
    SHIFT_BUDGET_THRESHOLD_100("notification.shiftBudget.thresholdAlert.title",
            "notification.shiftBudget.thresholdAlert.body100", 1),
    SHIFT_BUDGET_THRESHOLD_120("notification.shiftBudget.thresholdAlert.title",
            "notification.shiftBudget.thresholdAlert.body120", 1),

    /** メンテナンスの事前通知（登録時・閲覧のみ）。{@code arg0} = 予定の題名。 */
    MAINTENANCE_REGISTERED_READ_ONLY("notification.fanout.maintenance.registered.readOnly.title",
            "notification.fanout.maintenance.registered.readOnly.body", 1),

    /** メンテナンスの事前通知（登録時・利用できない）。{@code arg0} = 予定の題名。 */
    MAINTENANCE_REGISTERED_FULL("notification.fanout.maintenance.registered.full.title",
            "notification.fanout.maintenance.registered.full.body", 1),

    /** メンテナンスの事前通知（24時間前・閲覧のみ）。{@code arg0} = 予定の題名。 */
    MAINTENANCE_DAY_BEFORE_READ_ONLY("notification.fanout.maintenance.dayBefore.readOnly.title",
            "notification.fanout.maintenance.dayBefore.readOnly.body", 1),

    /** メンテナンスの事前通知（24時間前・利用できない）。{@code arg0} = 予定の題名。 */
    MAINTENANCE_DAY_BEFORE_FULL("notification.fanout.maintenance.dayBefore.full.title",
            "notification.fanout.maintenance.dayBefore.full.body", 1),

    /** メンテナンスの事前通知（1時間前・閲覧のみ）。{@code arg0} = 予定の題名。 */
    MAINTENANCE_HOUR_BEFORE_READ_ONLY("notification.fanout.maintenance.hourBefore.readOnly.title",
            "notification.fanout.maintenance.hourBefore.readOnly.body", 1),

    /** メンテナンスの事前通知（1時間前・利用できない）。{@code arg0} = 予定の題名。 */
    MAINTENANCE_HOUR_BEFORE_FULL("notification.fanout.maintenance.hourBefore.full.title",
            "notification.fanout.maintenance.hourBefore.full.body", 1),

    /** 村: 新しい行事が追加された。{@code arg0} = 行事名。 */
    VILLAGE_EVENT_ADDED("notification.fanout.village.eventAdded.title",
            "notification.fanout.village.eventAdded.body", 1),

    /** 村: 明日その行事が開催される。{@code arg0} = 行事名。 */
    VILLAGE_EVENT_TOMORROW("notification.fanout.village.eventTomorrow.title",
            "notification.fanout.village.eventTomorrow.body", 1),

    /** 村: 寄合の日程が決まった。{@code arg0} = 寄合名。 */
    VILLAGE_MEETING_CONFIRMED("notification.fanout.village.meetingConfirmed.title",
            "notification.fanout.village.meetingConfirmed.body", 1),

    /** 村: 祭りが始まった。{@code arg0} = 祭り名。 */
    VILLAGE_FESTIVAL_STARTED("notification.fanout.village.festivalStarted.title",
            "notification.fanout.village.festivalStarted.body", 1),

    // ---------------------------------------------------------------------
    // F01.2.1 §6.7・§14.2: チームの組織加盟の通知。引数は組織名・チーム名・グループ名・理由
    // （いずれも利用者が書いた文字列）。notification_type と 1 対 1 に対応する
    // （拒否だけは理由の有無で本文キーが分かれるため2種）。
    // ---------------------------------------------------------------------

    /** 加盟申請が届いた（TEAM_ORG_APPLICATION_RECEIVED）。{@code arg0} = チーム名、{@code arg1} = 組織名。 */
    TEAM_ORG_APPLICATION_RECEIVED("notification.teamAffiliation.applicationReceived.title",
            "notification.teamAffiliation.applicationReceived.body", 2),

    /** 加盟が承認された（TEAM_ORG_APPLICATION_APPROVED）。{@code arg0} = 組織名、{@code arg1} = グループ名（未分類は既定の文言）。 */
    TEAM_ORG_APPLICATION_APPROVED("notification.teamAffiliation.applicationApproved.title",
            "notification.teamAffiliation.applicationApproved.body", 2),

    /** 加盟申請が承認されなかった・理由なし（TEAM_ORG_APPLICATION_REJECTED）。{@code arg0} = 組織名。 */
    TEAM_ORG_APPLICATION_REJECTED("notification.teamAffiliation.applicationRejected.title",
            "notification.teamAffiliation.applicationRejected.body", 1),

    /** 加盟申請が承認されなかった・理由あり（TEAM_ORG_APPLICATION_REJECTED）。{@code arg0} = 組織名、{@code arg1} = 理由。 */
    TEAM_ORG_APPLICATION_REJECTED_WITH_REASON("notification.teamAffiliation.applicationRejected.title",
            "notification.teamAffiliation.applicationRejected.bodyWithReason", 2),

    /** 組織から招待が届いた（TEAM_ORG_INVITE_RECEIVED）。{@code arg0} = 組織名、{@code arg1} = チーム名。 */
    TEAM_ORG_INVITE_RECEIVED("notification.teamAffiliation.inviteReceived.title",
            "notification.teamAffiliation.inviteReceived.body", 2),

    /** 招待が承諾された（TEAM_ORG_INVITE_ACCEPTED）。{@code arg0} = チーム名、{@code arg1} = 組織名。 */
    TEAM_ORG_INVITE_ACCEPTED("notification.teamAffiliation.inviteAccepted.title",
            "notification.teamAffiliation.inviteAccepted.body", 2),

    /** 申請・招待の期限切れ（TEAM_ORG_PENDING_EXPIRED）。{@code arg0}・{@code arg1} = 当事者の名前。 */
    TEAM_ORG_PENDING_EXPIRED("notification.teamAffiliation.pendingExpired.title",
            "notification.teamAffiliation.pendingExpired.body", 2),

    /** 相手の削除・アーカイブによる取消（TEAM_ORG_PENDING_CANCELLED_BY_SYSTEM）。{@code arg0} = 削除された側の名前。 */
    TEAM_ORG_PENDING_CANCELLED_BY_SYSTEM("notification.teamAffiliation.pendingCancelledBySystem.title",
            "notification.teamAffiliation.pendingCancelledBySystem.body", 1),

    /** チームが組織から離脱した（TEAM_ORG_MEMBERSHIP_LEFT）。{@code arg0} = チーム名、{@code arg1} = 組織名。 */
    TEAM_ORG_MEMBERSHIP_LEFT("notification.teamAffiliation.membershipLeft.title",
            "notification.teamAffiliation.membershipLeft.body", 2),

    /** チームが組織から除名された（TEAM_ORG_MEMBERSHIP_REMOVED）。{@code arg0} = チーム名、{@code arg1} = 組織名。 */
    TEAM_ORG_MEMBERSHIP_REMOVED("notification.teamAffiliation.membershipRemoved.title",
            "notification.teamAffiliation.membershipRemoved.body", 2),

    /** 送信 Webhook の宛先が失敗の連続で自動停止した（WEBHOOK_ENDPOINT_DISABLED）。{@code arg0} = 宛先の名前。 */
    WEBHOOK_ENDPOINT_DISABLED("notification.webhook.endpointDisabled.title",
            "notification.webhook.endpointDisabled.body", 1);

    private final String titleKey;
    private final String bodyKey;
    private final int argCount;

    FanoutMessageKind(String titleKey, String bodyKey, int argCount) {
        this.titleKey = titleKey;
        this.bodyKey = bodyKey;
        this.argCount = argCount;
    }

    public String titleKey() {
        return titleKey;
    }

    public String bodyKey() {
        return bodyKey;
    }

    /** 本種別が使う引数の本数（0〜2）。可観測性・テストの照合軸。 */
    public int argCount() {
        return argCount;
    }
}
