"""FE ページ棚卸しの人手判定（戦役 CMP-261201-2347・陣 A4-0）。page_inventory.py が読む。

判定を変えるときはここを直し、`python3 docs/features/early_release/scripts/page_inventory.py --write` で
scope-in-routes.txt / scope-out-routes.txt を再生成する（正本 2 ファイルを手で書き換えない）。
"""

IN, OUT, UNDECIDED = "in", "out", "undecided"

# 裁可で範囲内へ編入するが、scope-in.txt への反映が後続の陣になるパッケージ。ページ判定では範囲内として扱う。
# 陣 A3-6 で scopefolder を scope-in.txt へ反映したので空（scope-in.txt が正本）。
EXTRA_IN_PACKAGES = {}

# (パターン, 判定, 理由)。パターンはルートパターンと同じ書式で、末尾 `/**` は配下すべて（自身を含む）。
# 上から順に最初に一致したものを使い、機械判定（API の BE パッケージ）より優先する。
# 機械判定で足りるページはここに書かない。ここに書くのは次のどれか:
#   - マスター裁可で決まったもの
#   - API を呼ばない（静的・リダイレクト・子ルートの殻）
#   - 範囲内と範囲外の API が混在する、または facade composable の巻き込みで機械判定が誤るもの
ROUTE_RULES = [
    # --- マスター裁可（2026-12-06）---
    ("/me/guardianship/bulk-payment", OUT, "決済（payment）。決済は使わない"),
    ("/me/guardianship/**", IN, "裁可5: Guardianship の子アカウント切替・見守り・自立手続きは残す"),
    ("/teams/*/settings/care-overrides", IN, "マスター裁可5（2026-12-06）: 保護者の見守り・切替・代理は範囲内。チーム別ケア通知上書きは同じ CareLink 機能の一部（殿判断）"),
    ("/me/care-links/**", IN, "裁可5: 子アカウント切替・代理操作が使う family CareLink の画面部分は範囲内"),
    ("/care-links/invitations/*", IN, "裁可5: CareLink 招待の受諾（子アカウント切替・代理操作の前提）"),
    ("/my/proxy-requests", IN, "裁可5: 代理操作（proxy）の依頼一覧は範囲内"),
    ("/admin/proxy-desk", IN, "裁可5: 代理操作（proxy）の窓口は範囲内"),
    ("/admin/proxy/**", IN, "裁可5: 代理操作（proxy）の同意・記録は範囲内"),
    ("/profile/followers", OUT, "裁可2: follow は範囲外"),
    ("/profile/following", OUT, "裁可2: follow は範囲外"),
    ("/users/*/followers", OUT, "裁可2: follow は範囲外"),
    ("/users/*/following", OUT, "裁可2: follow は範囲外"),
    ("/teams/*/supporters", OUT, "裁可2: supporter は範囲外"),
    ("/organizations/*/supporters", OUT, "裁可2: supporter は範囲外"),
    ("/teams/*/settings/faq-settings", OUT, "A1 裁可 11-5: 公開 FAQ は閉じる"),
    ("/organizations/*/settings/faq-settings", OUT, "A1 裁可 11-5: 公開 FAQ は閉じる"),
    ("/pricing", OUT, "A1 裁可 11-6: 公開プラン一覧（billing）は閉じる"),
    # 裁可1 の scopefolder は /api/v1/me/scope-folders（チーム・組織一覧のフォルダ分け）。
    # pages/scopes/ は名前が似ているだけで recruitment の無断欠席・ペナルティ画面（機械判定で範囲外）。
    ("/teams", IN, "チーム一覧（team・scopefolder。裁可1）"),
    ("/organizations", IN, "組織一覧（organization・scopefolder。裁可1）"),
    # --- 公開・静的ページ（API を呼ばない。用途で判定）---
    ("/", IN, "LP（landing）。範囲外の紹介は A4-2 で外す"),
    ("/product", IN, "製品紹介（landing）。範囲外の紹介は A4-2 で外す"),
    ("/features/*", IN, "機能紹介（landing）。範囲外の slug は「具体値の閉鎖」で範囲外"),
    ("/use-cases/*", IN, "業種事例（landing）。範囲外機能が主の5事例は閉じる。残す事例中の範囲外機能の記述（school の会費・決済/時間割、alumni のオンライン決済）は A4-2 で外す"),
    ("/terms", IN, "規約（静的）"),
    ("/privacy", IN, "プライバシーポリシー（静的）"),
    ("/commerce-disclosure", IN, "特定商取引法に基づく表記（静的。法定表示）"),
    ("/help/**", IN, "ヘルプ（静的）"),
    ("/account-restore", IN, "退会取消（auth）"),
    ("/account/**", IN, "ログインセッション管理（auth）"),
    ("/dashboard", IN, "個人ダッシュボード（範囲外ウィジェットは A3-3 で非表示）"),
    ("/calendar", IN, "個人カレンダー（schedule）。シフト・成績の重ね表示は範囲外側で閉じる"),
    ("/inbox", IN, "受信箱（inbox）"),
    ("/notifications", IN, "通知一覧（notification）。facade の巻き込みで範囲外 API が混ざる"),
    ("/confirmations/*", IN, "確認通知（notification）。facade の巻き込みで範囲外 API が混ざる"),
    ("/action-memo/**", IN, "行動メモ（actionmemo）"),
    # --- 保留 12 件の確定（A4-0）。/discover・/shared・/wallet は機械判定のまま ---
    ("/blog/**", IN, "保留確定: ブログ（cms）は範囲内（有料記事の決済ゲートは A3-2 で無料扱い）"),
    ("/me/blog/**", IN, "ブログ（cms）の個人設定"),
    ("/users/*/blog/**", IN, "ブログ（cms）の個人公開ページ"),
    ("/invite/*", IN, "保留確定: 招待トークンの受諾（role の InviteController）"),
    ("/my", IN, "保留確定: マイページのトップ（範囲外ウィジェットは A3-3 で非表示）"),
    ("/my/join-requests", IN, "参加申請（joinrequest）。村の参加申請の併記は範囲外側で閉じる"),
    # --- 個人設定 ---
    ("/settings/seals", IN, "A4-5 Q1 裁可: 印鑑の一覧・再生成のみ範囲内。既定・押印履歴は画面内で閉鎖中に隠す"),
    ("/settings/billing", OUT, "課金（billing）は範囲外"),
    ("/billing/campaign-purchase/*", OUT, "CMP-260917-0121: 割引購入の確認・決済手段登録後の復帰。既存 /billing/plans と同じ課金（billing）の範囲外"),
    ("/settings/ad-preferences", OUT, "広告（advertising）は範囲外"),
    ("/settings/storage", OUT, "マスター裁可 2026-12-30「どちらも閉鎖中は隠す」: 容量（ストレージ）の使用量の画面は閉鎖中は出さない（ダッシュボードの容量カード（陣 A4-7 T5）と同じ扱い。CMP-261217-2355 T15）"),
    ("/settings/**", IN, "個人設定（auth・user・notification など）。facade の巻き込みで範囲外 API が混ざる"),
    # --- チーム・組織配下: 範囲内の機能（範囲外の API が併記・巻き込みで混ざるもの）---
    ("/teams/search", IN, "チーム検索（team）"),
    ("/organizations/search", IN, "組織検索（organization）"),
    ("/teams/*", IN, "チームのトップ（範囲外ウィジェットは A3-3 で非表示）"),
    ("/organizations/*", IN, "組織のトップ（範囲外ウィジェットは A3-3 で非表示）"),
    ("/organizations/*/teams/search", IN, "組織内チーム検索（team ＋都道府県マスタ。matching の範囲内例外）"),
    ("/teams/*/info", IN, "チーム情報（team）"),
    ("/organizations/*/info", IN, "組織情報（organization）"),
    ("/organizations/*/children", IN, "下位組織タブ（organization）"),
    ("/teams/*/members", IN, "メンバー（member）。帰省・滞在予定の併記は範囲外側で閉じる"),
    ("/organizations/*/members", IN, "メンバー（member）。帰省・滞在予定の併記は範囲外側で閉じる"),
    ("/teams/*/join-requests", IN, "参加申請（joinrequest）"),
    ("/organizations/*/join-requests", IN, "参加申請（joinrequest）"),
    ("/teams/*/admin", IN, "チーム管理のトップ（範囲外の管理項目は A4-2 で外す）"),
    ("/organizations/*/admin", IN, "組織管理のトップ（範囲外の管理項目は A4-2 で外す）"),
    ("/teams/*/bulletin", IN, "掲示板（bulletin）"),
    ("/organizations/*/bulletin", IN, "掲示板（bulletin）"),
    ("/admin/bulletin-categories", IN, "掲示板カテゴリ（bulletin）"),
    ("/teams/*/announcements", IN, "告知（bulletin・social）。広告・決済ゲートの併記は範囲外側で閉じる"),
    ("/teams/*/circulation", IN, "回覧板（circulation）。電子印鑑の併記は範囲外側で閉じる"),
    ("/organizations/*/circulation", IN, "回覧板（circulation）。電子印鑑の併記は範囲外側で閉じる"),
    ("/teams/*/schedule", IN, "スケジュール（schedule）。シフト・成績の併記は範囲外側で閉じる"),
    ("/organizations/*/schedule", IN, "スケジュール（schedule）。シフト・成績の併記は範囲外側で閉じる"),
    ("/teams/*/schedule-attendance/**", IN, "出欠（schedule）"),
    ("/organizations/*/schedule-attendance/**", IN, "出欠（schedule）"),
    ("/admin/schedule-settings", IN, "スケジュール設定（schedule）"),
    ("/activities/*", IN, "活動記録（activity）"),
    ("/public/teams/*", IN, "公開ページ（publicview）。FAQ 欄は A4 で外す（A1 裁可 11-5）"),
    ("/public/organizations/*/tournaments/**", OUT, "CMP-261216-1827: 大会（tournament）の公開ページ（一覧・詳細）。大会は範囲外。組織ページの大会タブは画面内で閉じる"),
    ("/public/organizations/*", IN, "公開ページ（publicview）。FAQ 欄は A4 で外す（A1 裁可 11-5）"),
    ("/public/users/*", IN, "公開プロフィール（publicview）。人への通報の入口は画面内で閉じる"),
    # --- 範囲外の機能（API を呼ばない／範囲内 API と混在するもの）---
    ("/organizations/*/translations", OUT, "マスター裁可 2026-12-18: 翻訳管理の機能は不要。組織の翻訳管理画面を閉じる（機能の撤去は別起票。CMP-261217-2355）"),
    ("/teams/*/admin/person-reports", OUT, "人への通報（moderation）は範囲外"),
    ("/organizations/*/admin/person-reports", OUT, "人への通報（moderation）は範囲外"),
    ("/teams/*/webhooks", OUT, "Webhook（webhook）は範囲外"),
    ("/organizations/*/webhooks", OUT, "Webhook（webhook）は範囲外"),
    ("/teams/*/settings/shift", OUT, "シフト設定（shift）は範囲外"),
    ("/teams/*/kb", OUT, "ナレッジベース（knowledgebase）は範囲外"),
    ("/organizations/*/kb", OUT, "ナレッジベース（knowledgebase）は範囲外"),
    ("/teams/*/corkboards", OUT, "コルクボード（corkboard）は範囲外"),
    ("/organizations/*/corkboards", OUT, "コルクボード（corkboard）は範囲外"),
    ("/teams/*/matches/**", OUT, "試合（match）は範囲外"),
    ("/teams/*/match-analytics", OUT, "試合分析（match）は範囲外"),
    ("/teams/*/members/*/match-analytics", OUT, "試合分析（match）は範囲外"),
    ("/me/match-analytics", OUT, "試合分析（match）は範囲外"),
    ("/organizations/*/tournaments/**", OUT, "大会（tournament）は範囲外"),
    ("/teams/*/performance", OUT, "成績（performance）は範囲外"),
    ("/my/performance", OUT, "成績（performance）は範囲外"),
    ("/my/ranch/**", OUT, "牧場（ranch）は範囲外"),
    ("/my/school-attendance/*", OUT, "児童別の学校出欠（school）は範囲外。児童の選択に使う family CareLink（範囲内の例外 Controller）は文脈取得で主機能ではない"),
    ("/system-admin/ranch", OUT, "牧場（ranch）は範囲外"),
    ("/system-admin/recruitment-waivers", OUT, "募集（recruitment）の免除操作は範囲外"),
    ("/villages/**", OUT, "村（village）は範囲外"),
    ("/property-history/**", OUT, "物件履歴（property）は範囲外"),
    ("/reflections/**", OUT, "振り返り（reflection）は範囲外"),
    ("/teams/*/advertiser/**", OUT, "広告主（advertising）は範囲外"),
    ("/organizations/*/advertiser/**", OUT, "広告主（advertising）は範囲外"),
    # --- システム管理 ---
    ("/admin/affiliate-settings", OUT, "アフィリエイト（advertising）は範囲外"),
    ("/admin/moderation", OUT, "通報・モデレーション（moderation）は範囲外"),
    ("/admin/reports", OUT, "通報（moderation）は範囲外"),
    ("/admin/campaigns", OUT, "マスター裁可 2026-12-06: 範囲外で確定。割引キャンペーン・クーポン（課金）。照合する BE API が無い"),
    ("/admin/packages", OUT, "マスター裁可 2026-12-06: 範囲外で確定。販売パッケージ（課金）。照合する BE API が無い"),
    ("/admin/module-pricing", OUT, "マスター裁可 2026-12-06: 範囲外で確定。モジュール価格（課金設定）。決済を使わないため閉じる（API は admin で開いたまま）"),
    ("/admin/storage-plans", OUT, "マスター裁可 2026-12-06: 範囲外で確定。ストレージプラン（課金設定）。決済を使わないため閉じる（API は admin で開いたまま）"),
    ("/admin/feedbacks", IN, "フィードバック（admin）"),
    ("/admin/announcements", IN, "運営のお知らせ（admin）。useSystemAdminApi の巻き込みで範囲外 API が混ざる"),
    ("/admin/feature-flags", IN, "機能フラグ（admin）。閉鎖キーの操作画面"),
    ("/admin/maintenance", IN, "メンテナンス（admin）"),
    ("/admin/modules", IN, "モジュール管理（admin）"),
    ("/admin/organizations", IN, "組織管理（admin）"),
    ("/admin/seasonal-wallpapers", OUT, "テンプレート壁紙の管理（API は範囲外の family。CMP-261224-1648）"),
    ("/admin/templates", IN, "テンプレート（admin・template）"),
    ("/admin/users", IN, "ユーザー管理（admin）"),
    ("/system-admin", IN, "システム管理のトップ（admin）。範囲外の KPI は A4-2 で外す"),
    ("/system-admin/beta-restriction", IN, "β 制限（admin）"),
    ("/system-admin/teams/deleted", IN, "削除済みチーム（admin）"),
    ("/system-admin/email-outbox/**", IN, "メール送信箱（admin。mail は keep-running）"),
    ("/system-admin/batch-jobs/**", IN, "旧バッチ画面 URL の互換転送（CMP-261202-1953）。API は呼ばず、範囲内の /system-admin/batches へ replace 転送するだけ。配信済みの BATCH_FAILED 通知の旧 actionUrl 救済"),
    # --- マスター裁可 2026-12-06: チーム間フレンドは範囲内 ---
    ("/teams/*/nav", IN, "チーム間フレンド（social の TeamFriends）。マスター裁可 2026-12-06: チーム間フレンドは範囲内。個人→チーム/組織の follow/supporter は範囲外のまま"),
    ("/teams/*/friends", IN, "チーム間フレンドの旧 URL（nav.vue への救済リダイレクト）。マスター裁可 2026-12-06: チーム間フレンドは範囲内。個人→チーム/組織の follow/supporter は範囲外のまま"),
    ("/teams/*/friend-feed", IN, "フレンドチームの投稿フィード。マスター裁可 2026-12-06: チーム間フレンドは範囲内。個人→チーム/組織の follow/supporter は範囲外のまま"),
    ("/teams/*/friend-folders", IN, "フレンドチームのフォルダ。マスター裁可 2026-12-06: チーム間フレンドは範囲内。個人→チーム/組織の follow/supporter は範囲外のまま"),
    ("/teams/*/friend-forward-exports", IN, "フレンドチーム投稿の転送履歴。マスター裁可 2026-12-06: チーム間フレンドは範囲内。個人→チーム/組織の follow/supporter は範囲外のまま"),
]

# 動的ページのうち、特定の値だけ範囲外にするもの（A4-1 の閉鎖プレフィクス）。
# (具体パターン, 範囲内の親パターン, 理由)。親パターンは範囲内に属していること（番人が検査）。
CONCRETE_OUT = [
    ("/features/shift", "/features/*", "裁可: LP の範囲外機能紹介（shift）を外す"),
    ("/features/billing", "/features/*", "裁可: LP の範囲外機能紹介（billing）を外す"),
    ("/features/matching", "/features/*", "裁可: LP の範囲外機能紹介（matching・tournament）を外す"),
    ("/features/forms", "/features/*", "裁可: LP の範囲外機能紹介（forms）を外す"),
    ("/use-cases/clinic", "/use-cases/*", "範囲外事例: 主機能（予約・カルテ・順番待ち・サービス履歴）が範囲外"),
    ("/use-cases/salon", "/use-cases/*", "範囲外事例: 主機能（予約・サービス履歴・シフト）が範囲外"),
    ("/use-cases/gym", "/use-cases/*", "範囲外事例: 主機能（予約・決済・シフト）が範囲外"),
    ("/use-cases/restaurant", "/use-cases/*", "範囲外事例: 主機能（シフト・順番待ち・予約）が範囲外"),
    ("/use-cases/mansion", "/use-cases/*", "範囲外事例: 主機能（住民台帳・駐車場・共用施設予約）が範囲外"),
]
