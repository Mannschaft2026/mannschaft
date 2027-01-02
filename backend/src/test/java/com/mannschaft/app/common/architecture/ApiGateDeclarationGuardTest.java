package com.mannschaft.app.common.architecture;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.mannschaft.app.common.architecture.JavaSourceScanningUtils.maskCommentsAndLiterals;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * API の mapped method が feature gate または明示的な常時到達理由を宣言することを監査する番人。
 * HTTP の総数は下記の実測値と対応する、
 * STOMP は Chat の 2 件と VillageLobbyPresenceController の 3 件、計 5 件を走査する。
 */
class ApiGateDeclarationGuardTest {

    private static final Pattern CLASS_ANNOTATIONS = Pattern.compile("(?s)((?:\\s*@(?:[\\w.]+)(?:\\s*\\([^)]*\\))?\\s*)+)(?:public\\s+)?(?:final\\s+)?class\\s+");
    private static final Pattern ANNOTATION = Pattern.compile("@([\\w.]+)(?:\\s*\\(([^)]*)\\))?");
    private static final Pattern REASON = Pattern.compile("\\breason\\s*=\\s*\\\"([^\\\"]*)\\\"");
    private static final Pattern CATEGORY = Pattern.compile("\\bcategory\\s*=\\s*(?:[\\w.]+\\.)?(CORE|PUBLIC_LIFELINE|GATE_CONTROL_PLANE|PLATFORM_INFRA)\\b");
    /** 先行リリースの範囲外 API 全体を閉じる閉鎖キー（陣 A1）。クラス単位に含むときだけ @AlwaysReachable と共存できる。 */
    static final String CLOSURE_KEY = "FEATURE_EXTENDED_SCOPE_ENABLED";
    private static final Path FREEZE = Paths.get("src/test/resources/api_gate/api_gate_declaration_freeze.txt");

    @Test
    @org.junit.jupiter.api.DisplayName("API Gate 宣言台帳: type|FQCN|未宣言|総数の凍結と常時到達宣言を検証する")
    void mappedApisMatchThePerClassFreeze() throws IOException {
        Scan scan = scan();
        assertThat(scan.sourceCount()).isPositive();
        assertThat(scan.entries()).isNotEmpty();
        assertThat(scan.entries().stream().filter(entry -> entry.type() == Type.HTTP).count())
                .as("HTTP mapped method の走査総数。parser 退行を台帳比較とは独立に検知する")
                .isEqualTo(4050);   // 4050 = 3923 + 支払い再認証等122本 + 割引購入の再認証5本。
                                    // 3923 = 3924 (main) − CMP-261231-2120 通知の旧スヌーズ API POST /notifications/{id}/snooze 1本
                                    //   （受信箱の POST /inbox/snooze へ一本化。NotificationController 6|6 → 5|5）。
                                    // 3924 = 3921 (main) + CMP-261216-1827 公開大会ページの部門一覧・参加チーム一覧・節ごとの結果の3本
                                    //   （PublicTournamentController。クラス単位の閉鎖キーで宣言済み、未宣言増加0。0|6 → 0|9。番人の実測で確認）。
                                    // 3921 = 3912 + 割引購入 GET/confirm 2本と運営 API 7本（全て宣言済み）
                                    // 3912 = 3911 (main) + CMP-261225-1649 送信 Webhook のテスト送信（WebhookEndpointController）1本。
                                    //   （同クラスはクラス単位の閉鎖キーで宣言済み。0|5 → 0|6）。
                                    // 3911 = 3910 + CMP-261105-0350 所属チームの共有コルクボード一覧1本。
                                    // 3910 = 3898 (main) + CMP Z-B サポート閲覧 supportaccess の12本（運営側 SystemAdminSupportAccessController 7本・本人側
                                    //   MySupportAccessController 5本。全て @AlwaysReachable(CORE) を宣言済みで未宣言増加0。0|7・0|5）。
                                    // 3898 = 3895 + CMP-261224-2207 稼働モードの取得・切替と公開状態の3本
                                    //   （SystemAdminMaintenanceModeController 0|2・PublicMaintenanceStatusController 0|1。
                                    //   3本とも @AlwaysReachable(GATE_CONTROL_PLANE) で宣言済み、未宣言増加 0）。
                                    // 3895 = 3894 + CMP-261225-1536 回覧の添付のダウンロード URL
                                    //   GET /circulations/{documentId}/attachments/{attachmentId}/download-url 1本
                                    //   （CirculationAttachmentController は同クラスの既存 API と同じく feature gate 未宣言。4|4 → 5|5）。
                                    // 3894 = 3875 + CMP-261227-1423 組織のナレッジベース API 19本
                                    //   （OrganizationKb{Page,Revision,Favorite,Search}Controller。クラス単位の閉鎖キーで宣言済み）。
                                    // 3875 = 3874 + CMP-261226-0548 インシデントのステータス変更履歴 GET /incidents/{id}/status-histories 1本
                                    //   （IncidentController はクラス単位の閉鎖キーで宣言済み。0|9 → 0|10）。
                                    // 3874 = 3873 + CMP-261225-2346 インシデントの担当者候補 GET /incidents/{id}/assignee-candidates 1本
                                    //   （IncidentController はクラス単位の閉鎖キーで宣言済み。0|8 → 0|9）。
                                    // 3873 = 3870 + CMP-261224-1648 運営のストレージプラン一覧・変更・使用状況の3本
                                    //   （SystemAdminStoragePlanController。全て @AlwaysReachable(PLATFORM_INFRA) で宣言済み、新規 0|3）。
                                    // 3870 = 3868 + CMP-261224-1648 壁紙のアップロード URL 発行・公開切替の2本
                                    //   （SystemAdminWallpaperController。クラス単位の閉鎖キーで宣言済み。0|3 → 0|5）。
                                    // 3868 = 3867 + CMP-261224-1648 運営のテンプレート一覧 GET /system-admin/templates 1本
                                    //   （SystemAdminTemplateController。運営専用で同クラスの既存 API と同じく feature gate 未宣言。3|3 → 4|4）。
                                    // 3867 = 3865 + CMP-261010-1128 サポーター申請の入口 GET 2本
                                    //   （TeamController・OrganizationController の getSupporterEntry。メソッド単位の閉鎖キー
                                    //   @RequireFeature(FEATURE_EXTENDED_SCOPE_ENABLED) で宣言済み、未宣言増加 0。29|40 → 29|41、30|40 → 30|41）。
                                    // 3865 = 3864 + CMP-260903-0653 本人の交代申請履歴 GET /api/v1/shifts/my/swap-requests 1本
                                    //   （ShiftMyController はクラス単位の閉鎖キーで宣言済み。0|1 → 0|2）。
                                    // 3864 = 3863 + CMP-261014-1426 適用開始前の時給の一括取得 GET /shifts/hourly-rates/upcoming 1本
                                    //   （ShiftAvailabilityController。クラス単位の閉鎖キーで宣言済み。0|6 → 0|7）。
                                    // 3863 = 3860 + CMP-260909-2152 β 月次締め後訂正 3本（下記 3852 の行の注記）
                                    // 3860 = 3855 + CMP-260930-2355 運営の料金再照合2本・担当スコープの料金再照合3本
                                    //   5本ともクラス単位の閉鎖キーで宣言済み（0|2・0|3）。
                                    // 3855 = 3851 + CMP-260929-2235 運営宛ての人通報受付・管理の4本
                                    // 3851 = 3850 + CMP-261008-1704 USER フォロー状態 GET /users/{id}/follow-state 1本
                                    //   （UserFollowController。同クラスの既存フォロー API と同じく feature gate 未宣言の流儀で 4|5 → 5|6。
                                    //   @SelfScopedEndpoint＋契約テスト UserFollowBlockContractIT で自己スコープを固定）。
                                    // 3850 = 3852 − CMP-261216-1649 旧共有 API の共有 POST・取消 DELETE の2本
                                    //   （PersonalBlogController。掲載申請へ移行済みの旧経路を撤去。13|13 → 11|11）。
                                    // 3852 = 3850 + CMP-261201-2347 陣 A4-5 T7 活動記録の添付の一括メタ GET・DL URL GET の2本
                                    //   （ActivityAttachmentController。両メソッドとも @AlwaysReachable(CORE) で宣言済み、新規 0|2。
                                    //   汎用の /files/* は閉鎖のまま、範囲内の activity の口から添付だけを見せる）
                                    //   + CMP-260909-2152 β 月次締め後訂正 3本（MonthlyShiftBudgetCorrectionController の訂正 POST・取消 POST・履歴 GET。
                                    //   クラスに @RequireFeature を宣言済みで未宣言増加0。0|3。未計上勤務の GET は α の ShiftBudgetClosePeriodController と同じ URL のため β 側は持たない）。
                                    // 先行リリース 陣 A4-5 T0（CMP-261201-2347）: SealController のクラス単位の閉鎖キーを外し、
                                    //   一覧・再生成の 2 本に @AlwaysReachable(CORE)、残り 6 本にメソッド単位の閉鎖キーを付けた。
                                    //   本数は増えず（3850 のまま）、未宣言も 0 のまま（SealController 0|8 不変）。
                                    // 3850 = 3845 + CMP-261207-0834 ブログ掲載申請の申請 POST・取消 DELETE・承認 PATCH・却下 PATCH・取り下げ DELETE の5本
                                    //   （BlogPublicationController。cms の既存コントローラと同じく feature gate 未宣言の流儀で新規 5|5。
                                    //   認可は @AuthorizedInService＋BlogPublicationRequestService の門）。
                                    // 3845 = 3844 + CMP-261207-0105 カルテの担当者候補 GET 1本
                                    //   （ChartRecordController。クラス単位の @RequireFeature で宣言済み、未宣言増加0。0|11 → 0|12）。
                                    // 3844 = 3831 + CMP-260902-1454 購入承認5本・PaymentIntent 3本・保存カード5本。
                                    //   新規13本は閉鎖キーを宣言済み。通知クレジット既存4本で未宣言の2本は維持。
                                    // 3831 = 3823 + CMP-260929-2235 人通報の候補・受付2本とスコープ管理6本。
                                    // 3823 = 3820 + CMP-261021-1338 パスキー管理再認証の手段取得・要素確認・メールOTP発行3本。
                                    // 3820 = 3819 + CMP-260916-0336 上位プラン変更の取消 POST 1本。
                                    // 3819 = 3817 + CMP-260904-1003 受領者の入力候補 GET・手動確定発行 POST 各1本。
                                    //   （ReceiptAdminController。クラス単位の @RequireFeature で宣言済み、未宣言増加0。0|15 → 0|17）。
                                    // 3817 = 3816 + CMP-261001-0631 児童別学校出欠 GET 1本。
                                    // 3816 = 3812 (main) + CMP-261207-0833 チーム・組織のブログ設定 GET/PUT 各2本
                                    //   （BlogScopeSettingsController。cms の既存コントローラと同じく feature gate 未宣言の流儀で新規 4|4。
                                    //   認可は BlogScopeSettingsAccessGuard#requireScopeManager）。
                                    // 3812 = 3811 (main) + CMP-261202-1736 ブログ下書きのプレビュー閲覧 GET /api/v1/public/blog-posts/preview/{token} 1本
                                    //   （BlogPreviewController。ログイン不要で @IntentionallyPublic。contact-invite の公開プレビューと同じく
                                    //   feature gate 未宣言の流儀で 新規 1|1。発行 POST・取消 DELETE は main 既存。旧 getBySlugWithPreviewToken は BlogPostController 内の分岐で別 mapping ではない）。
                                    // 3811 = 3810 (main) + CMP-261124-0159 PR-T 公開範囲変更の事前問い合わせ GET /api/v1/teams/{slug}/visibility-change-preview 1本
                                    //   （TeamController。メソッドの @AlwaysReachable(CORE) で宣言済みのため未宣言増加0。29|39 → 29|40）。
                                    // 3810 = 3806 (main) + CMP-260918-0508: 本文 PATCH・写真 GET/POST・本人編集設定 PATCH の4本。既存の紹介APIと同じ feature gate 方針。
                                    // 3806 = 3805 (main) + 先行リリース A4-1 匿名公開フラグ GET /api/v1/public/feature-flags 1本
                                    //   （PublicFeatureFlagController。@AlwaysReachable(GATE_CONTROL_PLANE) で宣言済み、未宣言増加0。新規 0|1）。
                                    // 3805 = 3803 (main) + CMP-261124-0159 PR-A1b 活動統計の設定 GET/PUT（ActivityStatsController）2本（@AlwaysReachable(CORE) 宣言済み）。
                                    // 3803 = 3802 (main) + CMP-261205-2113 マイカルテ詳細 GET /api/v1/charts/me/{id} 1本
                                    //   （ChartMyController。クラスの @RequireFeature(閉鎖キー) で宣言済みのため未宣言増加0。0|1 → 0|2）。
                                    // 3802 = 3800 (main) + CMP-261203-1211 PR-2 シフト表のアーカイブ解除 POST /{scheduleId}/unarchive と影響件数 GET /{scheduleId}/status-impact の2本
                                    //   （ShiftScheduleController。どちらもメソッドの @RequireFeature("FEATURE_SHIFT_ENABLED") で宣言済み、未宣言増加0。0|9 → 0|11）。
                                    // 3800 = 3795 (main) + CMP-260909-2152 α 5本（ShiftBudgetClosePeriodController 3本・ShiftBudgetClosingSettingController 2本）。main 取り込み（14回目）。3795 = 3794 + CMP-261204-2259 シフト希望の管理者入力 POST /api/v1/shifts/requests/admin-input 1本
                                    // 3795 = 3794 + CMP-261204-2259 シフト希望の管理者入力 POST /api/v1/shifts/requests/admin-input 1本
                                    //   （ShiftRequestController。先行リリースの閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED のクラス単位
                                    //   @RequireFeature で既存6本と同じく閉じられ、未宣言増加0で 0|6 → 0|7。
                                    //   認可は ShiftRequestFacade → ShiftManageAccessGate）。
                                    // 3794 = 3793 + CMP-261202-1953: バッチ実行履歴 GET /system-admin/batch/{name}/history 1本（@AlwaysReachable(PLATFORM_INFRA) 宣言済みで未宣言増加0。SystemAdminBatchController 3|3 → 3|4）。
                                    // 3793 = 3792 + CMP-261021-1328 フレンド操作ID発行1本（CORE宣言済み。未宣言4件は維持）。
                                    // 3792 = 3791 + CMP-260909-2155 休憩不足の警告 GET /api/v1/shifts/schedules/{scheduleId}/break-warnings
                                    //   （ShiftBreakWarningController。メソッドの @RequireFeature("FEATURE_SHIFT_ENABLED")＋クラス単位の閉鎖キーで宣言済み、未宣言増加0。新規 0|1）。
                                    // （α側の旧記述）3798/3797/3796 = main 側の増分に α 5本を足した値。break-warnings は main にも同じ1本が入っており二重計上していない。
                                    // 3791 = 3789 + CMP-260910-1558 確定済み消化の一覧 GET・解除 POST の2本
                                    //   （ShiftBudgetAllocationController。クラスの @RequireFeature で宣言済みのため未宣言増加0。0|6 → 0|8）。
                                    // 3789 = 3788 + CMP-260910-1118 申請者本人の参加申請一覧 GET /api/v1/me/join-requests 1本
                                    //   （JoinRequestController#listAllMine。@AlwaysReachable(CORE) 宣言済みで未宣言増加0。10|12 → 10|13）。
                                    // 3788 = 3787 + CMP-261202-1046 ブログ編集用の記事取得 GET /api/v1/blog/posts/{id}/edit-source
                                    //   （BlogPostController 15|15 → 16|16。feature gate 未宣言の流儀。認可は @AuthorizedInService＋書込の門 assertWritableOrHide）。
                                    // 3787 = 3785 + CMP-260909-1033 参加申請の本人取消 POST 2本
                                    //   （JoinRequestController の teams/organizations 各 .../join-requests/{id}/withdraw。
                                    //   どちらも @AlwaysReachable(CORE) 宣言済みで未宣言増加0。10|10 → 10|12）。
                                    // 3785 = 3784 + CMP-261002-1602 受信者本人の確認通知1件取得 GET /api/v1/me/confirmable-notifications/{id}
                                    //   （ConfirmableNotificationRecipientController。既存2本と同じく feature gate 未宣言の流儀で 2|2 → 3|3。
                                    //   認可は @AuthorizedInService＋受信者行の user 一致）。
                                    // 3784 = 3776 + F06.4.1 PR-3b EffortShareController 4本・EffortTeamRecordController 4本（@AlwaysReachable(CORE) 宣言済み）。
                                    // 3776 = 3774 + CMP-260930-2346 点呼開始候補GET 2本。
                                    // 3774 = 3773 + CMP-261201-2239 試合メンバー表の選手候補GET（FixtureRosterController 5|5 → 6|6）。
                                    // 3773 = 3763 + CMP-261126-1558 確認通知の下書き Team/OrgConfirmableNotificationDraftController 各5本（@AlwaysReachable(CORE) 宣言済み）。CMP-260910-1601: シフト予算割当の作成候補GETを追加（3762→3763）。
                                    // 3756 = 3757 - CMP-260826-1457 W2 連絡先招待QR（GET /contact-invite-tokens/{token}/qr）廃止 1本。3757 = 3751 + CMP-261107-1833 PR3 再招待依頼の受け手側 InviteReissueRequestController 6本
                                    //   （TEAM/ORG 別メソッド × GET 一覧・POST reissue・POST decline。main 側の増減は実測で上書き）
                                    // 3751 = 3746 + CMP-261107-1833 招待付き新規登録の保留承認 MePendingInviteController 5本
                                    //   （GET /api/v1/me/pending-invite・POST accept|decline|reissue-request|dismiss。feature gate 未宣言の流儀で 新規 5|5。
                                    //   認可は @PreAuthorize("isAuthenticated()")＋本人の保留行のみ）。
                                    // 3746 = 3745 + CMP-261118-0900 参加者向け連絡スペース一覧 ParticipantContactSpaceController GET 1本（feature gate 未宣言 1|1）。
                                    // 3745 = 3741 + F06.4.1 PR-2 の3本 + CMP-261116-0722 PR-1 の1本。
                                    //   (α) CMP-260909-2152 α 締め期間GET3本（ShiftBudgetClosePeriodController）・締め日設定GET1本＋POST1本（ShiftBudgetClosingSettingController）。
                                    //   α はクラス単位 @RequireFeature("FEATURE_SHIFT_ENABLED") 宣言済みで未宣言増加0（0|3・0|2）。
                                    //   (F06.4.1 PR-2) CMP-261115-2145 F06.4.1 PR-2 の3本（EffortRecordMeController の definition-snapshots 1本・
                                    //   EffortTeamTemplateSettingsController の指標設定 GET/PUT 2本）。3本とも @AlwaysReachable(CORE) を
                                    //   宣言済みで未宣言増加0（7|7 → 7|8、新規 0|2）。
                                    //   (検索) CMP-261116-0722 PR-1 保存済み検索の個別削除 SearchHistoryController DELETE /saved/{savedQueryId} 1本
                                    //   （既存5本と同じく feature gate 未宣言の流儀で 5|5 → 6|6。認可は @AuthorizedInService＋findByIdAndUserId の所有者照合）。
                                    // 3741 = 3734 + CMP-261115-2145 F06.4.1 個人の頑張り記録 EffortRecordMeController 7本（feature gate 未宣言の流儀で 7|7）。
                                    // 3734 = 3732 + L1-M モジュールイベント管理GET/POST各1本。未宣言増加0。
                                    // 3732 = 3730 + CMP-260826-1457 W1 P1 招待IDでの承諾・辞退2本（InviteController の POST invitations/{tokenId}/accept|decline。
                                    //   どちらも @AlwaysReachable(CORE) を宣言済みで未宣言増加0。3|4 → 3|6）。QR-PDF は旧 GET を POST へ置換（1|1 のまま・純増0）。
                                    // 3730 = 3729 + CMP-261011-0035 ALIC-1 組織告知の一括既読 POST read-batch 1本（AnnouncementFeedOrgController・
                                    //   @AuthorizedInService＋@AlwaysReachable(CORE) 宣言済みで未宣言増加0。6|6 → 6|7）。
                                    // 3729 = 3725 + CMP-261025-2202 TEAM/ORG表示設定GET/PUT各2本。未宣言増加0。
                                    // ネストSwagger注釈へのclass mapping誤帰属2件は自己試験で防ぐ。
                                    // 3725 = 3723 + CMP-261024-2051 申請元候補・受信申請の2GET。CORE宣言済みで未宣言増加0。
                                    // 3723 = main 3722 + CMP-261021-0020 pending一覧1本。CORE宣言済みで未宣言増加0。
                                    // main 3716 + CMP-261012-0910 多要素認証の穴埋め 6（Auth2faController の
                                    //   email/send・email/setup・email/enable・reauth/email/send・disable・status）。
                                    //   6本とも @AlwaysReachable(CORE) を宣言済みのため未宣言数は増えない（6|6 → 6|12）
                                    // 3716 = 最新main統合後の実走査: 3688 + 管理公開設定2 + 削除済みチーム一覧1 + 共通本人QR1 + チームポイント24。
                                    // 3688 = main 3646 + 牧場/診断42本。双方のHTTP台帳を保持。
                                    // 新GETは理由付き@AlwaysReachable(GATE_CONTROL_PLANE)宣言済み。既存未宣言6件は維持（6|7）。
                                    // 新 GET は CORE 宣言済みのため未宣言は既存 PATCH 2本のまま（AdminPublicSettingsController: 2|4）。
                                    // 3646 = 3645 + F01.2.1 8-D 権限カタログ GET /api/v1/permissions 1本（PermissionCatalogController・@AlwaysReachable(CORE) 宣言済みで未宣言数は増えない 0|1）
                                    // 3645 = main 3643 + F01.2.1 2-D 離脱1（TeamOrgMembershipLeaveController）・除名1（OrgTeamMembershipRemovalController）
                                    // main 3643 = 3642 + CMP-261010-1432 シフト枠間移動1（ShiftSlotController の既存 EP と同じく未宣言 7|7）
                                    // main 3642 = 3639 + F01.2.1 2-B2 組織側の受信申請3（OrgTeamApplicationController: 一覧・承認・拒否）
                                    // main 3639 = 3638 + CMP-260826-1456 本人参加申請履歴1
                                    // main 3638 = 3637 + F01.2.1 6-A 組織告知の宛先プレビュー1
                                    // main 3637 = 3632 + CMP-261007-1510 予定由来作成1 + TEAM/ORGリンク・同期preview各2
                                    // 既存内訳: 3566 + 2 + 2 + 3 + 3 + 2 + 12 + 11 + 1 + 2（CMP-260919-1140 Phase 1）+ 5（F01.2.1 4-A）+ 3（F01.2.1 2-B1）+ 4（F01.2.1 2-A）+ 1（F01.2.1 3-D）+ 2（F01.2.1 4-B）+ 10（F01.2.1 2-C）= 3629
                                    // + F01.2.1 部隊 2-A の4エンドポイント（TeamAffiliationSettingsController の
                                    //   設定 GET/PUT・申請フォーム GET の3本 + OrgAffiliationEligibilityController の1本。
                                    //   いずれも @AlwaysReachable(CORE) を宣言済みのため未宣言数は増えない（0|3・0|1））
                                    // + CMP-261001-0630 学校出欠の認可是正 第1段の AttendancePermissionController（権限判定結果 GET の1本）。
                                    //   学校出欠の既存流儀に揃えて feature gate は未宣言（1|1）
                                    //   main 3566（ブログ・スケジュール画像の完了確認2本を含む）
                                    // + Billing Center PR6a の解約/撤回2エンドポイント（D6・正本 05:334-335）
                                    // + CMP-260912-1525 のメンバー一括取得・チーム時給一括取得の2エンドポイント
                                    // + Billing Center PR6b-1 の見積り/実行/3DS payment-action の3エンドポイント（AC-142/145・第13隊）
                                    // + CMP-011 の会費チェックアウト状態取得・領収書PDF・手数料明細PDFの3エンドポイント
                                    // + CMP-260919-1140 Phase 1 のメンバーサブタブ可視性 GET/PUT 2エンドポイント
                                    // + CMP-260912-0910 の MEMBER 既定権限取得・更新2エンドポイント
                                    // + CMP-260920-1040 F04.9「宛先指定」戦役の12エンドポイント
                                    //   （Org/TeamConfirmableNotificationController の受信者ページング取得×2
                                    //    + Org/TeamConfirmableRecipientGroupController 新設×2クラス×4メソッド=8
                                    //    + TEAM/ORGANIZATION の宛先プレビュー各1件=2）
                                    // + 価格改定（price-revisions）11エンドポイント（出陣隊第4陣・2026-09-23）:
                                    //   PriceRevisionController 7本（create/get/list/provision/
                                    //   retry-provision/reconcile-provision/activate）+
                                    //   SystemAdminTaxCodeController 4本（list/create/update/delete）。
                                    //   旧 PUT /plans/{planKey}/price-bands は410化のみでマッピング自体は
                                    //   従来どおり残っているため、この11本は純増分
                                    // + 価格改定の取り消し POST /price-revisions/{id}/cancel 1本（2026-09-24 御裁可）。
                                    //   @AlwaysReachable(GATE_CONTROL_PLANE) を宣言済みのため未宣言数は増えない（7|8）
                                    // + F01.2.1 3-D の SystemAdminBillingController GET /teams/{teamId}/parent-organizations 1本
                                    //   （親組織の候補一覧。未宣言のまま 14|14 → 15|15）
                                    // + F01.2.1 部隊 4-A のチームグループ管理 OrgTeamGroupController 5本
                                    //   （一覧・作成・変更・削除・並び替え。認可は各 EP 本体の AccessControlService 直接呼び出し）
                                    // + F01.2.1 2-B1 チームの加盟申請（TeamOrgApplicationController: 申請・申請中一覧・取下げの3本）。
                                    //   チーム系コントローラの既存流儀に揃えて feature gate は未宣言（3|3）
                                    // + F01.2.1 4-B 加盟チームのグループ割当 OrgTeamGroupAssignmentController 2本（単体・一括）。
                                    //   @AlwaysReachable(CORE) を宣言済みのため未宣言数は増えない（0|2）
                                    // + F01.2.1 2-C 招待と制限の解除10本（OrgTeamInviteController 3本・
                                    //   OrgTeamAffiliationRestrictionController 2本・TeamOrgInviteController 3本・
                                    //   TeamOrgAffiliationRestrictionController 2本）。全メソッドに
                                    //   @AlwaysReachable(CORE) を宣言済みのため未宣言数は増えない（0|N）
                                    // + CMP-261001-0630 学校出欠の認可是正 第1段の AttendancePermissionController（権限判定結果 GET の1本）。
                                    //   学校出欠の既存流儀に揃えて feature gate は未宣言（1|1）
                                    // + F01.2.1 6-A 組織告知の宛先プレビュー（AnnouncementBroadcastController の audience-preview 1本）。
                                    //   @AlwaysReachable(CORE) を宣言済みのため未宣言数は増えない（2|3）
                                    // + F01.2.1 2-B2 組織側の受信申請（OrgTeamApplicationController: 一覧・承認・拒否の3本）。
                                    //   3本とも @AlwaysReachable(CORE) を宣言済みのため未宣言数は増えない（0|3）
                                    // + F01.2.1 2-D 離脱（TeamOrgMembershipLeaveController: DELETE /teams/{teamSlug}/organizations/{orgSlug}）と
                                    //   除名（OrgTeamMembershipRemovalController: DELETE /organizations/{slug}/teams/{teamSlug}）の2本。
                                    //   どちらも @AlwaysReachable(CORE) を宣言済みのため未宣言数は増えない（0|1・0|1）
                                    // + 基本機能の先行リリース 陣 A2: VillageLobbyPresenceController（素の @Controller）に
                                    //   クラス単位の閉鎖キー @RequireFeature を付与（HTTP 1|1 → 0|1、STOMP 3|3 → 0|3）
        assertThat(scan.entries().stream().filter(entry -> entry.type() == Type.STOMP).count())
                .as("STOMP @MessageMapping の走査総数。Chat 2件と VillageLobbyPresence 3件")
                .isEqualTo(5);
        assertThat(scan.violations()).as("AlwaysReachable declaration violations: %s", scan.violations()).isEmpty();
        String actual = String.join("\n", freeze(scan.entries()));
        String expected = String.join("\n", readFreeze());
        if (!actual.equals(expected)) {
            throw new AssertionError("type|FQCN|undeclared|total の全台帳が不一致\nACTUAL_FREEZE_BEGIN\n"
                    + actual + "\nACTUAL_FREEZE_END");
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("合成陽性対照: class/method feature gate と常時到達を coverage として認める")
    void positiveControlsAcceptClassAndMethodFeatureGatesAndAlwaysReachable() {
        assertThat(analyze("sample.ClassGate", """
                @RequireFeature("FEATURE_A") public class ClassGate {
                  @GetMapping public void get() {} @PostMapping public void post() {}
                }""")).allMatch(Entry::declared);
        assertThat(analyze("sample.MethodGate", """
                public class MethodGate {
                  @RequireFeature("FEATURE_A") @GetMapping public void get() {}
                  @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "bootstrap")
                  @MessageMapping("/send") public void send() {}
                }""")).allMatch(Entry::declared);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("合成対照: 他のController注釈に挟まれたclass-level宣言を認識する")
    void classLevelDeclarationsSurviveOtherControllerAnnotations() {
        assertThat(analyze("sample.ClassGate", """
                @RequireFeature("FEATURE_A") @RestController @RequestMapping("/api")
                public class ClassGate { @GetMapping public void get() {} }"""))
                .allMatch(Entry::declared);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("合成対照: class-level RequestMapping を最初の非 mapping method へ誤帰属しない")
    void classRequestMappingIsNotAssignedToTheFirstNonMappedMethod() {
        assertThat(analyze("sample.NoFalsePositive", """
                @RequestMapping("/base") public class NoFalsePositive {
                  public void helper() {} @GetMapping("/real") public void endpoint() {}
                }""")).extracting(Entry::type).containsExactly(Type.HTTP);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("合成対照: ネストしたSwagger応答注釈をHTTP methodとして数えない")
    void nestedSwaggerAnnotationsDoNotCreateMappedMethods() {
        assertThat(analyze("sample.SwaggerResponses", """
                @RequestMapping("/base")
                @ApiResponses({
                  @ApiResponse(responseCode = "200", useReturnTypeSchema = true),
                  @ApiResponse(responseCode = "403")
                })
                public class SwaggerResponses {
                  @GetMapping public void get() {}
                  @PutMapping public void put() {}
                }""")).extracting(Entry::type).containsExactly(Type.HTTP, Type.HTTP);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("合成対照: 可視性・複数行・他annotation・入れ子括弧を越えて mapping と method を結ぶ")
    void mappingAnnotationAndMethodAreBoundPrecisely() {
        assertThat(analyze("sample.Multiline", """
                @RequestMapping("/base") class Multiline {
                  @Deprecated
                  @GetMapping(path = {"/a", "/b"})
                  protected String endpoint(
                      String value) { return value; }
                  @PostMapping(value = "/nested", consumes = {"application/json"})
                  private void nested() {}
                }""")).extracting(Entry::type).containsExactly(Type.HTTP, Type.HTTP);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("合成対照: Windows/Linux のパス区切りを同じFQCNへ正規化する")
    void sourcePathsUsePortableFqcnSeparators() {
        assertThat(fqcnFromRelativePath("com\\mannschaft\\app\\SampleController.java"))
                .isEqualTo("com.mannschaft.app.SampleController");
        assertThat(fqcnFromRelativePath("com/mannschaft/app/SampleController.java"))
                .isEqualTo("com.mannschaft.app.SampleController");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("合成陰性対照: 不正な常時到達宣言を拒否する")
    void negativeControlsRejectInvalidAlwaysReachableDeclarations() {
        assertThat(violations("sample.Bad", """
                @RequireFeature("FEATURE_A") public class Bad {
                  @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "") @GetMapping public void gated() {}
                  @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "helper") public void helper() {}
                }"""))
                .anySatisfy(v -> assertThat(v).contains("reason"))
                .anySatisfy(v -> assertThat(v).contains("class gate"))
                .anySatisfy(v -> assertThat(v).contains("mapped method"));
        assertThat(violations("sample.BadCategory", """
                public class BadCategory {
                  @AlwaysReachable(reason = "missing category") @GetMapping public void get() {}
                }""")).anySatisfy(v -> assertThat(v).contains("category"));
        assertThat(violations("sample.ClassAlways", """
                @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "class declaration")
                @RestController @RequestMapping("/api") public class ClassAlways {
                  @GetMapping public void get() {}
                }""")).anySatisfy(v -> assertThat(v).contains("method-level only"));
        assertThat(violations("sample.Double", """
                public class Double {
                  @RequireFeature("FEATURE_A") @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "double")
                  @GetMapping public void get() {}
        }""")).anySatisfy(v -> assertThat(v).contains("cannot share a method"));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("合成対照: クラス単位の value が閉鎖キーだけの場合に限り AlwaysReachable と共存できる（陣 A1）")
    void closureKeyClassGateMayCoexistWithAlwaysReachable() {
        assertThat(violations("sample.ClosedOutOfScope", """
                @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
                @RestController @RequestMapping("/api") public class ClosedOutOfScope {
                  @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "core of the feature")
                  @GetMapping public void get() {}
                }""")).isEmpty();
        assertThat(violations("sample.ClosedWithFeatureKey", """
                @RequireFeature({"FEATURE_SHIFT_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"})
                @RestController public class ClosedWithFeatureKey {
                  @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "core") @GetMapping public void get() {}
                }""")).anySatisfy(v -> assertThat(v).contains("class gate"));
        assertThat(violations("sample.NamedValueClosureOnly", """
                @RequireFeature(value = {"FEATURE_EXTENDED_SCOPE_ENABLED"})
                @RestController public class NamedValueClosureOnly {
                  @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "core") @GetMapping public void get() {}
                }""")).isEmpty();
        assertThat(violations("sample.OtherKeyOnly", """
                @RequireFeature("FEATURE_SHIFT_ENABLED")
                @RestController public class OtherKeyOnly {
                  @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "core") @GetMapping public void get() {}
                }""")).anySatisfy(v -> assertThat(v).contains("class gate"));
        assertThat(violations("sample.ClosureKeyOnlyInComment", """
                // @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
                @RequireFeature("FEATURE_SHIFT_ENABLED")
                @RestController public class ClosureKeyOnlyInComment {
                  @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "core") @GetMapping public void get() {}
                }""")).anySatisfy(v -> assertThat(v).contains("class gate"));
        assertThat(violations("sample.ClosureKeyOnMethod", """
                @RequireFeature("FEATURE_SHIFT_ENABLED")
                @RestController public class ClosureKeyOnMethod {
                  @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") @GetMapping public void gated() {}
                  @AlwaysReachable(category = AlwaysReachableCategory.CORE, reason = "core") @GetMapping public void get() {}
                }""")).anySatisfy(v -> assertThat(v).contains("class gate"));
    }

    static Scan scan() throws IOException {
        List<Entry> entries = new ArrayList<>();
        List<String> violations = new ArrayList<>();
        int[] sourceCount = {0};
        Path sourceRoot = sourceRoot();
        try (Stream<Path> paths = Files.walk(sourceRoot)) {
            paths.filter(Files::isRegularFile).filter(path -> path.toString().endsWith(".java")).forEach(path -> {
                try {
                    sourceCount[0]++;
                    String source = Files.readString(path, StandardCharsets.UTF_8);
                    if (!mightContainMappedApi(source)) return;
                    String fqcn = fqcn(sourceRoot, path);
                    entries.addAll(analyze(fqcn, source));
                    if (source.contains("AlwaysReachable")) {
                        violations.addAll(violations(fqcn, source));
                    }
                } catch (IOException exception) {
                    throw new UncheckedIOException(exception);
                }
            });
        }
        return new Scan(entries, violations, sourceCount[0]);
    }

    private static boolean mightContainMappedApi(String source) {
        return source.contains("RequestMapping") || source.contains("GetMapping")
                || source.contains("PostMapping") || source.contains("PutMapping")
                || source.contains("PatchMapping") || source.contains("DeleteMapping")
                || source.contains("MessageMapping") || source.contains("AlwaysReachable");
    }

    static List<Entry> analyze(String fqcn, String source) {
        String masked = maskCommentsAndLiterals(source);
        boolean classGate = hasClassAnnotation(masked, "RequireFeature");
        List<Entry> entries = new ArrayList<>();
        for (MethodAnnotations method : methodAnnotations(masked).values()) {
            Type type = typeOf(method.names());
            if (type != null) {
                entries.add(new Entry(type, fqcn,
                        classGate || method.names().contains("RequireFeature") || method.names().contains("AlwaysReachable")));
            }
        }
        return entries;
    }

    private static MethodAnnotations methodAfter(int offset, String masked) {
        int cursor = skipAnnotationArguments(offset, masked);
        List<String> names = new ArrayList<>();
        while (true) {
            cursor = skipWhitespace(cursor, masked);
            if (cursor >= masked.length() || masked.charAt(cursor) != '@') break;
            Matcher annotation = ANNOTATION.matcher(masked);
            if (!annotation.find(cursor) || annotation.start() != cursor) break;
            names.add(simpleName(annotation.group(1)));
            cursor = skipAnnotationArguments(annotation.start() + 1 + annotation.group(1).length(), masked);
        }
        int wordStart = cursor;
        for (int i = cursor; i < masked.length(); i++) {
            char c = masked.charAt(i);
            if (c == '(') return new MethodAnnotations(names, i, Set.of());
            if (c == '{' || c == ';' || c == '=' || c == '}') return null;
            if (Character.isWhitespace(c)) {
                String word = masked.substring(wordStart, i).trim();
                if (word.equals("class") || word.equals("interface") || word.equals("record") || word.equals("enum")) return null;
                wordStart = i + 1;
            }
        }
        return null;
    }

    private static int skipAnnotationArguments(int cursor, String text) {
        cursor = skipWhitespace(cursor, text);
        if (cursor >= text.length() || text.charAt(cursor) != '(') return cursor;
        int depth = 0;
        for (int i = cursor; i < text.length(); i++) {
            if (text.charAt(i) == '(') depth++;
            if (text.charAt(i) == ')' && --depth == 0) return i + 1;
        }
        return text.length();
    }

    private static int skipWhitespace(int cursor, String text) {
        while (cursor < text.length() && Character.isWhitespace(text.charAt(cursor))) cursor++;
        return cursor;
    }

    static List<String> violations(String fqcn, String source) {
        String masked = maskCommentsAndLiterals(source);
        List<String> violations = new ArrayList<>();
        if (hasClassAnnotation(masked, "AlwaysReachable")) violations.add(fqcn + ": AlwaysReachable is method-level only");
        boolean classGate = hasClassAnnotation(masked, "RequireFeature");
        Map<Integer, MethodAnnotations> methods = methodAnnotations(masked);
        Matcher always = ANNOTATION.matcher(masked);
        while (always.find()) {
            if (!simpleName(always.group(1)).equals("AlwaysReachable")) continue;
            MethodAnnotations owner = methods.values().stream()
                    .filter(method -> method.annotationOffsets().contains(always.start()))
                    .findFirst().orElse(null);
            if (owner == null || typeOf(owner.names()) == null) {
                violations.add(fqcn + ": AlwaysReachable requires a mapped method");
                continue;
            }
            String args = source.substring(always.start(2), always.end(2));
            Matcher reason = REASON.matcher(args);
            if (!reason.find() || reason.group(1).isBlank()) violations.add(fqcn + ": AlwaysReachable reason must be nonblank");
            if (!CATEGORY.matcher(args).find()) violations.add(fqcn + ": AlwaysReachable category is invalid");
            // 先行リリースの閉鎖キー（範囲外 API 全体を閉じる）だけをクラス単位の value とする場合に限り共存を許す
            // （陣 A1・マスター裁可 2026-12-04 の 3）。範囲外 Controller の @AlwaysReachable は「その機能の中では
            // 機能別ゲートの外に置く」宣言であり、範囲外全体の閉鎖はそれより外側で効く（Aspect はクラス・メソッドの
            // value を AND 評価するので、@AlwaysReachable のメソッドも閉鎖キーで閉じる）。それ以外のクラス単位ゲートとの
            // 共存は、常時到達の宣言がゲートで黙って無効化されるため従来どおり拒否する。
            if (classGate && !classGateContainsClosureKey(source, masked)) {
                violations.add(fqcn + ": class gate cannot be overridden by AlwaysReachable");
            }
            if (owner.names().contains("RequireFeature")) violations.add(fqcn + ": RequireFeature and AlwaysReachable cannot share a method");
        }
        return violations;
    }

    /**
     * クラス単位の {@code @RequireFeature} の value が閉鎖キー {@value #CLOSURE_KEY} <b>だけ</b>か（他キー併記は不可）。
     * {@code masked} は文字列リテラルを伏せているため、注釈の位置は {@code masked} で探し、引数は同じ添字で原文から読む。
     */
    static boolean classGateContainsClosureKey(String source, String masked) {
        Matcher classAnnotations = CLASS_ANNOTATIONS.matcher(masked);
        if (!classAnnotations.find()) return false;
        Matcher annotation = ANNOTATION.matcher(masked);
        annotation.region(classAnnotations.start(1), classAnnotations.end(1));
        while (annotation.find()) {
            if (!simpleName(annotation.group(1)).equals("RequireFeature") || annotation.group(2) == null) continue;
            String args = source.substring(annotation.start(2), annotation.end(2));
            // value が閉鎖キー1つだけの場合に限る（他のキーを併記したゲートは機能別ゲートとして常時到達を無効化する）。
            String rest = args.replace("\"" + CLOSURE_KEY + "\"", "").replaceAll("[\\s{}=,]|value", "");
            if (args.contains("\"" + CLOSURE_KEY + "\"") && rest.isEmpty()) return true;
        }
        return false;
    }

    private static Map<Integer, MethodAnnotations> methodAnnotations(String masked) {
        Map<Integer, List<String>> names = new TreeMap<>();
        Map<Integer, Set<Integer>> offsets = new TreeMap<>();
        Matcher annotations = ANNOTATION.matcher(masked);
        while (annotations.find()) {
            MethodAnnotations method = methodAfter(annotations.start() + 1 + annotations.group(1).length(), masked);
            if (method == null) continue;
            names.computeIfAbsent(method.openParen(), ignored -> new ArrayList<>()).add(simpleName(annotations.group(1)));
            offsets.computeIfAbsent(method.openParen(), ignored -> new HashSet<>()).add(annotations.start());
        }
        Map<Integer, MethodAnnotations> result = new TreeMap<>();
        names.forEach((openParen, methodNames) -> result.put(openParen,
                new MethodAnnotations(methodNames, openParen, offsets.get(openParen))));
        return result;
    }

    private static List<String> freeze(List<Entry> entries) {
        Map<String, int[]> counts = new TreeMap<>();
        for (Entry entry : entries) {
            int[] count = counts.computeIfAbsent(entry.type() + "|" + entry.fqcn(), ignored -> new int[2]);
            if (!entry.declared()) count[0]++;
            count[1]++;
        }
        return counts.entrySet().stream().map(e -> e.getKey() + "|" + e.getValue()[0] + "|" + e.getValue()[1]).toList();
    }

    private static List<String> readFreeze() throws IOException {
        Path path = Files.exists(FREEZE) ? FREEZE : Paths.get("backend").resolve(FREEZE);
        return Files.readAllLines(path, StandardCharsets.UTF_8).stream().filter(line -> !line.isBlank() && !line.startsWith("#")).sorted().toList();
    }

    private static List<String> annotationNames(String annotations) {
        List<String> names = new ArrayList<>();
        Matcher matcher = ANNOTATION.matcher(annotations);
        while (matcher.find()) names.add(simpleName(matcher.group(1)));
        return names;
    }

    private static boolean hasClassAnnotation(String masked, String annotation) {
        Matcher matcher = CLASS_ANNOTATIONS.matcher(masked);
        return matcher.find() && annotationNames(matcher.group(1)).contains(annotation);
    }

    private static Type typeOf(List<String> names) {
        if (names.contains("MessageMapping")) return Type.STOMP;
        return names.stream().anyMatch(name -> switch (name) {
            case "RequestMapping", "GetMapping", "PostMapping", "PutMapping", "PatchMapping", "DeleteMapping" -> true;
            default -> false;
        }) ? Type.HTTP : null;
    }

    private static String simpleName(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? name : name.substring(dot + 1);
    }

    private static Path sourceRoot() {
        for (String candidate : List.of("src/main/java", "backend/src/main/java")) {
            Path path = Paths.get(candidate);
            if (Files.isDirectory(path)) return path;
        }
        throw new IllegalStateException("src/main/java was not found");
    }

    private static String fqcn(Path sourceRoot, Path path) {
        return fqcnFromRelativePath(sourceRoot.relativize(path).toString());
    }

    private static String fqcnFromRelativePath(String relativePath) {
        String name = relativePath.replace('\\', '.').replace('/', '.');
        return name.substring(0, name.length() - ".java".length());
    }

    enum Type { HTTP, STOMP }
    record Entry(Type type, String fqcn, boolean declared) { }
    record MethodAnnotations(List<String> names, int openParen, Set<Integer> annotationOffsets) { }
    record Scan(List<Entry> entries, List<String> violations, int sourceCount) { }
}
