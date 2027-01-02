#!/usr/bin/env python3
"""範囲内画面が叩く範囲外 API を機械抽出する（戦役 CMP-261201-2347、陣 A3-0）。

FE の画面（pages/*.vue と共通シェル）→ コンポーネント（タグ名で自動 import を解決）→ composable / utils / stores
（識別子で自動 import を解決し、関数単位で絞る）→ API パス（文字列・テンプレート文字列の /api/v1/...）→
BE の Controller（@RequestMapping 系の連結）→ パッケージ（範囲内／外、scope-in.txt）を突き合わせる。

使い方（リポジトリルートで）:
    # inventory.md の (f) 節は extract_inventory.py が本モジュールを呼んで出す（単独では出さない）
    python3 docs/features/early_release/scripts/extract_inventory.py > docs/features/early_release/inventory.md
    # 閉鎖中の範囲内 API 巡回 IT（ExtendedScopeInScopePatrolIT）の入力
    python3 docs/features/early_release/scripts/extract_screen_api_deps.py --tsv \
        --out docs/features/early_release/scope-in-screen-apis.tsv   # `>` ではなく --out（PowerShell の `>` は UTF-16）

標準ライブラリのみ。ファイルは一切書き換えず、標準出力へ出す。出力は OS に依らず UTF-8・LF（Windows の py / python でも Linux と同じバイト列。
実行時間は数十秒かかる）。

近似の性質（inventory.md (f) の「抽出規則」にも書く）:
- 画面の範囲判定: 陣 A4-0 のページ棚卸しの正本（scope-in-routes.txt / scope-out-routes.txt。page_inventory.py が生成）を
  優先する。ページのルートパターンが scope-out-routes.txt にあれば範囲外画面（A4-1 がルートごと閉じる側）、
  scope-in-routes.txt にあれば範囲内画面。どちらにも無い（要判断）ページだけ、以下の近似で決める:
  pages 直下ディレクトリの写像（extract_inventory.FE_MAP）が範囲内で、かつ到達する API に範囲内のものが
  1 本以上ある（または API を 1 本も叩かない）画面を「範囲内画面」とする。範囲外 API だけを叩く画面は「範囲外画面候補」
  （A4 で閉じる側）として件数だけ数える。ルート直下の .vue（dashboard.vue 等）は写像が無いので API で判定する。
  （近似だけだと、範囲外機能の画面が文脈取得の範囲内 API を 1 本呼ぶだけで範囲内画面に化ける。
  例: teams/[slug]/school-attendance/ の各画面。A4-0 の正本はこの基盤 API を判定から外している。）
- composable は関数単位で絞る（画面側が名前を使った関数と、その関数が同じファイル内で呼ぶ関数だけを数える）。
  名前の衝突（list・create 等）で過大に拾うことはあるが、取りこぼしよりは安全側に倒す。
- 先頭が未解決の変数（`${base}/x` で base がファイル内の文字列で解けないもの）は数えず、件数だけ出す。
- HTTP メソッドは呼び出しの引数の中だけで決める（陣 A4-5 T1。以前は URL の後ろ 300 文字を見て次の関数のメソッドを拾っていた）。
"""
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import extract_inventory as inv  # noqa: E402

ROOT = inv.ROOT
APP = inv.APP
# パスは「画面ファイルの辞書キー」「import の解決結果（normpath）」「os.walk の列挙」を文字列で突き合わせる。Windows では
# os.path.join(ROOT, "frontend/app") が "\\" と "/" の混在になり、normpath を通る import の解決結果とキーが一致せず
# 画面から composable へ辿れなくなる（範囲外 API が丸ごと消える）。基準のパスは必ず normpath で正規化する。
def base_paths(root, pm=os.path):
    """FE と FE_PAGES の基準パス（pm はパス規則。テストが ntpath を渡して Windows の挙動を Linux でも検証する）。"""
    return pm.normpath(pm.join(root, "frontend/app")), pm.normpath(pm.join(root, "frontend/app/pages"))


FE, FE_PAGES = base_paths(ROOT)
SCOPE_IN_ROUTES = os.path.join(ROOT, "docs/features/early_release/scope-in-routes.txt")
SCOPE_OUT_ROUTES = os.path.join(ROOT, "docs/features/early_release/scope-out-routes.txt")
SCOPE_IN, SCOPE_CONTROLLER_EXCEPTIONS = inv.SCOPE_IN, inv.SCOPE_CONTROLLER_EXCEPTIONS

# マスター裁可（2026-12-06）で範囲内へ編入するもの（A3-6）の印。判定（範囲内／外）には使わない。
#   1: scopefolder、5: Guardianship が依存する family の CareLink と proxy、README「残る懸念」: mail / health / i18n
# 陣 A3-6 で scope-in.txt へ反映した（scopefolder・proxy・mail・health はパッケージ、family は CareLink 系 3 Controller）。
# 以後これらは範囲内として判定されるため、印が付く行は残らない（新たに範囲外の CareLink 系 API が増えたときだけ付く）。
ANNEX_PACKAGES = {"scopefolder", "proxy", "mail", "health"}
ANNEX_FAMILY_PATH = re.compile(r"care-?link", re.I)

# 範囲内画面→範囲外 API の担当陣（陣立て書 2026-12-06）。上から最初に当たった行を採る。
# (パッケージ集合 or None, パス正規表現 or None, 画面パス正規表現 or None, 陣, 理由)
CAMP_RULES = [
    ({"committee"}, None, None, "A3-1", "告知の committee 切り離し"),
    ({"payment", "billing", "receipt"}, None, None, "A3-2", "決済無効＝無料扱い"),
    (None, None, "WIDGET_ONLY", "A3-3", "ダッシュボードの範囲外ウィジェット非表示（ウィジェット経由でだけ叩く）"),
    ({"event"}, r"^/api/v1/public/", None, "A3-4", "公開ページの events 閉鎖"),
    # follow/supporter は陣 A3-4 で BE を閉鎖済み（scope-in-method-closures.txt）。閉鎖後に画面が叩き続ける分は A4（既定）が外す。
]
DEFAULT_CAMP = ("A4", "画面側の導線・要素の非表示")

# 範囲内 Controller のメソッド単位の閉鎖（陣 A3-2 で新設）。正本は scope-in-method-closures.txt（番人
# EarlyReleaseClosureGuardTest (b)(h) が実ファイルと完全一致で照合する）。載っているメソッドの API は閉鎖側（scope=out）。
METHOD_CLOSURES_FILE = os.path.join(ROOT, "docs/features/early_release/scope-in-method-closures.txt")


def read_method_closures(path=METHOD_CLOSURES_FILE):
    """scope-in-method-closures.txt を読む（1 行 1 要素「パス#メソッド名」。空白以降は理由、# 行はコメント）。"""
    out = set()
    with open(path, encoding="utf-8") as f:
        for raw in f:
            line = raw.strip()
            if not line or line.startswith("#"):
                continue
            out.add(line.split()[0])
    return out


METHOD_CLOSURES = read_method_closures()

# 範囲内ディレクトリにあるが、画面の機能そのものが範囲外のもの（陣 A3-2 で新設）。ディレクトリ写像・ルート語の
# 規則で拾えないものだけを、理由つきで個別に載せる（A4 で閉じる側。本節・巡回の対象外）。
OUT_SCREENS = {
    "pages/me/recruitment-payments.vue":
        "募集（recruitment）の謝礼決済の受取・返金管理（F22.1）。FE の GATE_ROUTE_MAP でも FEATURE_RECRUITMENT_ENABLED に束縛済み",
}

# 範囲内画面が「閉鎖キーが開いているときだけ」呼ぶ API（陣 A3-2 で新設）。静的抽出は条件分岐を見ないため、
# (画面, メソッド, BE のパス) を理由つきで載せ、範囲内画面→範囲外 API の集計から外す。載せる画面は閉鎖判定の
# composable（useExtendedScope）を使っていなければならない（使っていなければ抽出を止める）。閉鎖中に呼ばないことは
# 画面の vitest が固める。
CLOSURE_GUARDED_CALLS = {
    ("pages/organizations/[slug]/settings/notification-credits.vue", "GET", "/api/v1/notification-credits/packages"):
        "閉鎖中は購入カードを出さずパッケージ一覧を呼ばない（notification-credits.spec.ts）",
    ("pages/organizations/[slug]/settings/notification-credits.vue", "POST",
     "/api/v1/organizations/{orgId}/notification-credits/approvals/prepare"):
        "閉鎖中は購入ボタンを出さず購入準備を呼ばない（notification-credits.spec.ts）",
    ("pages/organizations/[slug]/settings/notification-credits.vue", "POST",
     "/api/v1/organizations/{orgId}/notification-credits/checkout"):
        "閉鎖中は購入ボタンを出さない（notification-credits.spec.ts）",
    ("pages/my/index.vue", "GET", "/api/v1/onboarding/progresses/me"):
        "閉鎖中（未取得・取得失敗を含む）はオンボーディングのカードを出さず進捗を取らない（pages/my/index.spec.ts）",
    # フォロー（サポーター）は範囲外機能（陣 A4-2 T5）。シェルページは閉鎖判定を useScopeFollowWiring へ渡し、
    # 閉鎖中は状態取得・応援・解除を呼ばない（useScopeFollowWiring.closure.spec.ts・scopeHeaderFollow.closure.spec.ts）。
    # follow/status は getFollowStatus の名前がチーム・組織で同じため、チーム画面からは組織側の API にも届く（名前の衝突）。
    # 組織画面からは、拒否時の入口部品（ScopeDeniedEntry）が import する useTeamAccessGate 経由でチーム側の API にも
    # 届く（同じ名前の衝突。組織画面はチーム側の状態を呼ばない）。
    ("pages/teams/[slug].vue", "GET", "/api/v1/teams/{slug}/follow/status"):
        "閉鎖中はフォロー状態を取得しない（useScopeFollowWiring.closure.spec.ts）",
    ("pages/teams/[slug].vue", "GET", "/api/v1/organizations/{slug}/follow/status"):
        "名前の衝突で届く。閉鎖中はフォロー状態を取得しない（useScopeFollowWiring.closure.spec.ts）",
    ("pages/teams/[slug].vue", "POST", "/api/v1/teams/{slug}/follow"):
        "閉鎖中はフォローのボタンを出さず応援しない（useScopeFollowWiring.closure.spec.ts）",
    ("pages/teams/[slug].vue", "DELETE", "/api/v1/teams/{slug}/follow"):
        "閉鎖中はフォロー解除のボタンを出さず解除しない（useScopeFollowWiring.closure.spec.ts）",
    ("pages/organizations/[slug].vue", "GET", "/api/v1/organizations/{slug}/follow/status"):
        "閉鎖中はフォロー状態を取得しない（useScopeFollowWiring.closure.spec.ts）",
    ("pages/organizations/[slug].vue", "GET", "/api/v1/teams/{slug}/follow/status"):
        "名前の衝突で届く。閉鎖中はフォロー状態を取得しない（useScopeFollowWiring.closure.spec.ts）",
    ("pages/organizations/[slug].vue", "POST", "/api/v1/organizations/{slug}/follow"):
        "閉鎖中はフォローのボタンを出さず応援しない（useScopeFollowWiring.closure.spec.ts）",
    ("pages/organizations/[slug].vue", "DELETE", "/api/v1/organizations/{slug}/follow"):
        "閉鎖中はフォロー解除のボタンを出さず解除しない（useScopeFollowWiring.closure.spec.ts）",
    ("pages/teams/search.vue", "POST", "/api/v1/teams/{slug}/follow"):
        "閉鎖中は「サポーターになる」を出さず応援しない（scopeSearchFollow.closure.spec.ts）",
    ("pages/organizations/search.vue", "POST", "/api/v1/organizations/{slug}/follow"):
        "閉鎖中は「サポーターになる」を出さず応援しない（scopeSearchFollow.closure.spec.ts）",
    ("pages/teams/[slug]/index.vue", "GET", "/api/v1/teams/{teamId}/attendance/permissions"):
        "閉鎖中は学校出欠の導線を出さず権限 API を呼ばない（index-school-attendance-closure.spec.ts）",
    ("pages/public/teams/[slug]/index.vue", "GET", "/api/v1/public/teams/{teamId}/events"):
        "閉鎖中は公開イベントのタブを出さず取得しない（public-pages-closure.spec.ts）",
    ("pages/public/teams/[slug]/index.vue", "GET", "/api/v1/public/teams/{teamId}/faqs"):
        "閉鎖中は FAQ 節と FAQPage JSON-LD を出さず取得しない（public-pages-closure.spec.ts）",
    ("pages/public/organizations/[slug]/index.vue", "GET", "/api/v1/public/organizations/{slug}/events"):
        "閉鎖中は公開イベントのタブを出さず取得しない（public-pages-closure.spec.ts）",
    ("pages/public/organizations/[slug]/index.vue", "GET", "/api/v1/public/organizations/{slug}/faqs"):
        "閉鎖中は FAQ 節と FAQPage JSON-LD を出さず取得しない（public-pages-closure.spec.ts）",
    # 大会（tournament）は範囲外（CMP-261216-1827）。公開組織ページの大会タブは閉鎖中・未取得のときタブを出さず取得しない。
    ("pages/public/organizations/[slug]/index.vue", "GET", "/api/v1/public/organizations/{orgId}/tournaments"):
        "閉鎖中・未取得は大会タブを出さず公開大会一覧を取得しない（public-pages-closure.spec.ts）",
    # 広告枠 Spotlight は範囲外（陣 A4-5 T2）。チームのお知らせ画面は閉鎖中に枠もスケルトンも出さず取得しない。
    ("pages/teams/[slug]/announcements.vue", "GET", "/api/v1/spotlight/content"):
        "閉鎖中は広告枠もスケルトンも出さず取得しない（announcements.spotlightClosure.spec.ts）",
    # 求人のチェックイン待ち行列は範囲外（陣 A4-5 T8）。プラグインは閉鎖中（未取得・取得失敗を含む）に起動時・再接続時・
    # 開放確定時のどの経路でも送らず、開放が確定したらオンラインのときだけ再送する。
    ("plugins/jobCheckInOnlineFlush.client.ts", "POST", "/api/v1/jobs/check-ins"):
        "閉鎖中は求人チェックインの待ち行列を送らず保持する（tests/unit/plugins/jobCheckInOnlineFlush.spec.ts）",
    ("pages/settings/seals.vue", "GET", "/api/v1/users/{userId}/stamps"):
        "陣 A4-5 T9: 閉鎖中は押印履歴タブ（StampLog）を描かず取得しない（settings-seals-closure.spec.ts）",
}
# 範囲内画面から部品・composable を経て「閉鎖キーが開いているときだけ」呼ぶ API（陣 A4-5 T1 で新設。Codex P2-7）。
# (閉鎖判定を持つ部品・composable の FE 相対パス, メソッド, BE のパス): 理由。CLOSURE_GUARDED_CALLS が画面単位なのに対し、
# こちらは**呼び出し経路単位**で外す: 画面からその部品を切った経路でもなお API に届く画面（判定の無い経路が残る画面）では外さない。
# 部品は閉鎖判定（下の印）を使っていなければならない（使っていなければ抽出を止める）。どの画面の経路も外さなくなった行
# （陳腐化）も抽出を止める。閉鎖中に呼ばないことは部品の vitest が固める。各陣（A4-5 の T2〜T9）が部品を直すときに足す。
CLOSURE_GUARDED_SOURCES = {
    # サポーターの申請・入口は範囲外機能（CMP-261010-1128）。詳細が拒否された画面の入口判定は、閉鎖中（未取得・取得失敗を含む）に
    # 入口・状態の取得も申請・取消も呼ばない。composable は両スコープ共通なので、チーム・組織の双方の API を載せる。
    ("composables/useSupporterEntry.ts", "GET", "/api/v1/teams/{slug}/supporter-entry"):
        "閉鎖中は入口を取得しない（useSupporterEntry.closure.spec.ts）",
    ("composables/useSupporterEntry.ts", "GET", "/api/v1/teams/{slug}/follow/status"):
        "閉鎖中は本人の申請状態を取得しない（useSupporterEntry.closure.spec.ts）",
    ("composables/useSupporterEntry.ts", "POST", "/api/v1/teams/{slug}/follow"):
        "閉鎖中は入口カードを出さず申請しない（useSupporterEntry.closure.spec.ts）",
    ("composables/useSupporterEntry.ts", "DELETE", "/api/v1/teams/{slug}/follow"):
        "閉鎖中は取消カードを出さず取り消さない（useSupporterEntry.closure.spec.ts）",
    ("composables/useSupporterEntry.ts", "GET", "/api/v1/organizations/{slug}/supporter-entry"):
        "閉鎖中は入口を取得しない（useSupporterEntry.closure.spec.ts）",
    ("composables/useSupporterEntry.ts", "GET", "/api/v1/organizations/{slug}/follow/status"):
        "閉鎖中は本人の申請状態を取得しない（useSupporterEntry.closure.spec.ts）",
    ("composables/useSupporterEntry.ts", "POST", "/api/v1/organizations/{slug}/follow"):
        "閉鎖中は入口カードを出さず申請しない（useSupporterEntry.closure.spec.ts）",
    ("composables/useSupporterEntry.ts", "DELETE", "/api/v1/organizations/{slug}/follow"):
        "閉鎖中は取消カードを出さず取り消さない（useSupporterEntry.closure.spec.ts）",
    # 広告枠 Spotlight は範囲外（陣 A4-5 T2）。ダッシュボードの 2 部品は閉鎖中（未取得・取得失敗を含む）に枠を描かず取得しない。
    ("components/ScopeDashboard.vue", "GET", "/api/v1/spotlight/content"):
        "閉鎖中は広告枠を描かず取得しない（ScopeDashboard.spotlightClosure.spec.ts）",
    ("components/dashboard/DashboardPersonalPanel.vue", "GET", "/api/v1/spotlight/content"):
        "閉鎖中は広告枠を描かず取得しない（DashboardPersonalPanel.spotlightClosure.spec.ts）",
    # 広告のケバブ（広告主の非表示）は閉鎖中は出さず、広告設定を取得・更新しない（Q4。SpotlightSlot.closure.spec.ts）。
    ("components/spotlight/SpotlightSlot.vue", "GET", "/api/v1/me/ad-preferences"):
        "閉鎖中は広告主の非表示メニューを出さず広告設定を取得しない（SpotlightSlot.closure.spec.ts）",
    # お気に入りは範囲外（陣 A4-5 T3）。トグルボタンは閉鎖中（未取得・取得失敗を含む）に描かず、状態取得・登録・解除を呼ばない。
    ("components/favorites/FavoriteToggleButton.vue", "GET", "/api/v1/me/favorites/check"):
        "閉鎖中はお気に入りボタンを描かず状態を取得しない（FavoriteToggleButton.closure.spec.ts）",
    ("components/favorites/FavoriteToggleButton.vue", "POST", "/api/v1/me/favorites"):
        "閉鎖中はお気に入りボタンを描かず登録しない（FavoriteToggleButton.closure.spec.ts）",
    ("components/favorites/FavoriteToggleButton.vue", "DELETE", "/api/v1/me/favorites/{favoriteId}"):
        "閉鎖中はお気に入りボタンを描かず解除しない（FavoriteToggleButton.closure.spec.ts）",
    # LINE 連携は範囲外機能（陣 A4-5 T4）。account.vue・linked-accounts.vue は composable 経由で LINE の状態取得・解除を呼ぶが、
    # 閉鎖中（未取得・取得失敗を含む）は呼ばない。OAuth の取得・解除は範囲内で、LINE とは独立に呼ぶ。
    ("composables/useAccountLinkedAccounts.ts", "GET", "/api/v1/users/me/line/status"):
        "閉鎖中は LINE の状態を取得しない（useAccountLinkedAccounts.closure.spec.ts）",
    ("composables/useAccountLinkedAccounts.ts", "DELETE", "/api/v1/users/me/line/link"):
        "閉鎖中は LINE の連携を解除しない（useAccountLinkedAccounts.closure.spec.ts）",
    # 連携節は emit 名 `unlinkLine` が API 関数名と衝突して account.vue から DELETE に届くと数えられる（名前の衝突）。節自体は API を呼ばず、
    # 閉鎖中は LINE の節を描かない（SettingsLinkedAccountsSection.closure.spec.ts）。
    ("components/settings/SettingsLinkedAccountsSection.vue", "DELETE", "/api/v1/users/me/line/link"):
        "名前の衝突（emit 名）。閉鎖中は LINE の節を描かない（SettingsLinkedAccountsSection.closure.spec.ts）",
    # 帰省は範囲外（陣 A4-5 T5）。メンバー表は閉鎖中（未取得・取得失敗を含む）に帰省の列を描かず、一括取得を呼ばない。
    ("components/MemberTable.vue", "GET", "/api/v1/teams/{slug}/members/return-stay-plans"):
        "閉鎖中は帰省の列を描かず一括取得しない（MemberTable.closure.spec.ts）",
    # 試合は範囲外（陣 A4-5 T6）。予定詳細の「この試合を記録」は閉鎖中（未取得・取得失敗を含む）に描かず、
    # 組織解決・既存試合の照会（by-schedule）・作成（POST matches）を呼ばない（EventDetailPanel.matchClosure.spec.ts）。
    ("components/schedule/EventDetailPanel.vue", "GET", "/api/v1/organizations/{orgId}/teams/{teamId}/matches/by-schedule/{scheduleId}"):
        "閉鎖中は試合記録の UI を描かず既存試合を照会しない（EventDetailPanel.matchClosure.spec.ts）",
    ("components/schedule/EventDetailPanel.vue", "GET", "/api/v1/teams/{teamId}/matches/by-schedule/{scheduleId}"):
        "閉鎖中は試合記録の UI を描かず既存試合を照会しない（EventDetailPanel.matchClosure.spec.ts）",
    ("components/schedule/EventDetailPanel.vue", "POST", "/api/v1/organizations/{orgId}/teams/{teamId}/matches"):
        "閉鎖中は試合記録の UI を描かず試合を作らない（EventDetailPanel.matchClosure.spec.ts）",
    ("components/schedule/EventDetailPanel.vue", "POST", "/api/v1/teams/{teamId}/matches"):
        "閉鎖中は試合記録の UI を描かず試合を作らない（EventDetailPanel.matchClosure.spec.ts）",
    # ロイヤルティは範囲外（陣 A4-5 T8）。導線判定（useLoyaltyStaffAccess）のカタログ取得は戦役 Z-A PR5 で
    # SYSTEM_ADMIN の救済分岐ごと撤去したため、ここには載せない（取得 0 件は useLoyaltyStaffAccess.closure.spec.ts）。
    ("composables/useAccountSeals.ts", "GET", "/api/v1/users/{userId}/seals/scope-defaults"):
        "陣 A4-5 T9: 一覧と別に取り、閉鎖中・未取得・失敗は既定を取得しない（useAccountSeals.spec.ts・settings-seals-closure.spec.ts）",
    ("composables/useAccountSeals.ts", "PUT", "/api/v1/users/{userId}/seals/scope-defaults"):
        "陣 A4-5 T9: 既定の保存は閉鎖中は描かない「デフォルト設定」タブからだけ呼ぶ（settings-seals-closure.spec.ts）",
    ("components/settings/SettingsSealSection.vue", "GET", "/api/v1/users/{userId}/stamps"):
        "陣 A4-5 T9: 閉鎖中は押印履歴タブ（StampLog）を描かず取得しない（settings-seals-closure.spec.ts）",
}
CLOSURE_GUARD_MARKS = ("useExtendedScope(", "useExtendedScopeOpen(")
CLOSURE_GUARD_MARK = " / ".join(CLOSURE_GUARD_MARKS)

# 範囲外ウィジェットの部品表（陣 A3-3）。範囲外の機能に属するダッシュボードウィジェットは、ここで遅延読み込み
# （`import('~/components/...vue')`）にまとめ、`DashboardExtendedScopeWidget` 経由で、BE のウィジェット一覧
# （閉鎖中は範囲外キーを載せない）に載ったときだけ描画する。範囲内画面からは静的に到達しないので本抽出の到達にも
# 入らないが、黙って消えないよう別掲し（inventory.md (f) の「BE のウィジェット一覧で閉鎖中は描画しない部品」）、
# 範囲内画面から静的に到達していないことを test_screen_api_deps.py で確かめる。
GATED_WIDGET_REGISTRY = "utils/extendedScopeWidgets.ts"
GATED_WIDGET_RE = re.compile(r"""['"]?([\w-]+)['"]?\s*:\s*defineAsyncComponent\(\s*\(\)\s*=>\s*import\(\s*['"]~/([^'"]+\.vue)['"]\s*\)""")


def gated_widgets():
    """閉鎖中に遅延読み込みしない部品の (キー, FE の絶対パス) の一覧。"""
    path = os.path.join(FE, GATED_WIDGET_REGISTRY)
    if not os.path.isfile(path):
        return []
    # Windows では FE（\\ 区切り）に / 区切りを足すと混在し、load_fe の正規化済みキーと一致せず部品から何も辿れなくなる
    return [(m.group(1), os.path.normpath(os.path.join(FE, m.group(2)))) for m in GATED_WIDGET_RE.finditer(rd(path))]

KEYWORDS = {"if", "for", "while", "switch", "catch", "function", "return", "typeof", "await", "new", "else",
            "do", "try", "with", "super", "this", "constructor", "get", "set"}

FN_DEF_RES = [
    re.compile(r"\bfunction\s*\*?\s*([A-Za-z_$][\w$]*)\s*(?:<[^>]*>)?\s*\("),
    re.compile(r"\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*(?::[^=]{0,200})?=\s*(?:async\s*)?(?:\([^()]*(?:\([^()]*\)[^()]*)*\)|[A-Za-z_$][\w$]*)\s*(?::[^=]{0,200})?=>"),
    re.compile(r"\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*=\s*(?:async\s+)?function\b"),
    re.compile(r"(?:^|[,{]\s*)([A-Za-z_$][\w$]*)\s*:\s*(?:async\s*)?(?:\([^()]*\)|[A-Za-z_$][\w$]*)\s*=>", re.M),
    re.compile(r"(?:^|[,{;]\s*)(?:async\s+)?([A-Za-z_$][\w$]*)\s*\([^()]*\)\s*(?::\s*[^{=;]{1,200})?\{", re.M),
]
EXPORT_RES = [
    re.compile(r"\bexport\s+(?:default\s+)?(?:async\s+)?function\s*\*?\s*([A-Za-z_$][\w$]*)"),
    re.compile(r"\bexport\s+(?:const|let|var|class)\s+([A-Za-z_$][\w$]*)"),
]
IMPORT_RE = re.compile(r"""import\s+(?:type\s+)?(?:[^'";]*?\s+from\s+)?['"]([^'"]+)['"]""")
IMPORT_CLAUSE_RE = re.compile(r"""import\s+(?P<type>type\s+)?(?:(?P<clause>[^'";]*?)\s+from\s+)?['"](?P<spec>[^'"]+)['"]""")


def _is_type_only_import(m):
    clause = m.group("clause")
    if m.group("type"):
        return True
    if clause and "{" in clause:
        head, _, rest = clause.partition("{")
        members = [x.strip() for x in rest.rpartition("}")[0].split(",") if x.strip()]
        return not head.strip().strip(",") and bool(members) and all(re.match(r"type\s", x) for x in members)
    return False


def value_import_specs(text):
    """値の import の指定子（型だけの import は含めない。陣 A4-5 T5）。型だけの import は実行時に何も束縛せず、
    その先のファイルへの到達を作らない: `import type ...`、および `import { type A, type B } from`（全指定子が type）。
    副作用 import（`import 'x'`）は値として数える。"""
    return [m.group("spec") for m in IMPORT_CLAUSE_RE.finditer(text) if not _is_type_only_import(m)]


def strip_type_only_imports(text):
    """型だけの import 文を取り除いた本文。.vue の識別子は素の本文から拾うので、型の import の指定子の文字列
    （`~/composables/useXxxApi` の `useXxxApi` など）が識別子として到達を作らないようにする。"""
    return IMPORT_CLAUSE_RE.sub(lambda m: " " if _is_type_only_import(m) else m.group(0), text)


IDENT_RE = re.compile(r"[A-Za-z_$][\w$]*")
TAG_RE = re.compile(r"<([A-Za-z][\w-]*)")
CALL_RE = re.compile(r"([A-Za-z_$][\w$]*)\s*(?:<[^<>()]*>)?\s*\(")
MEMBER_RE = re.compile(r"\.\s*([A-Za-z_$][\w$]*)")


def rd(p):
    with open(p, encoding="utf-8") as f:
        return f.read()


# ---------------------------------------------------------------------------------------------
# JS/TS の字句（コメント・文字列を伏せた本文と、文字列リテラルの位置と内容）
# ---------------------------------------------------------------------------------------------

def lex(text):
    """(masked, literals) を返す。masked はコメント・文字列を空白で伏せた同じ長さの本文。
    literals は (start, end, value) で、テンプレート文字列の ${...} は \\x00 に置き換える（中の文字列は別に拾わない）。"""
    out = list(text)
    lits = []
    i, n = 0, len(text)
    prev_sig = ""

    def blank(a, b):
        for k in range(a, b):
            if out[k] != "\n":
                out[k] = " "

    while i < n:
        c = text[i]
        if c == "/" and i + 1 < n and text[i + 1] == "/":
            j = text.find("\n", i)
            j = n if j < 0 else j
            blank(i, j)
            i = j
            continue
        if c == "/" and i + 1 < n and text[i + 1] == "*":
            j = text.find("*/", i + 2)
            j = n if j < 0 else j + 2
            blank(i, j)
            i = j
            continue
        if c in "'\"":
            j = i + 1
            buf = []
            while j < n and text[j] != c and text[j] != "\n":
                if text[j] == "\\":
                    buf.append(text[j:j + 2])
                    j += 2
                    continue
                buf.append(text[j])
                j += 1
            lits.append((i, j + 1, "".join(buf)))
            blank(i, min(j + 1, n))
            i = j + 1
            prev_sig = "x"
            continue
        if c == "`":
            j = i + 1
            buf = []
            while j < n and text[j] != "`":
                if text[j] == "\\":
                    buf.append(text[j:j + 2])
                    j += 2
                    continue
                if text[j] == "$" and j + 1 < n and text[j + 1] == "{":
                    depth = 1
                    k = j + 2
                    while k < n and depth:
                        ch = text[k]
                        if ch in "'\"":
                            q = ch
                            k += 1
                            while k < n and text[k] != q:
                                k += 2 if text[k] == "\\" else 1
                        elif ch == "`":
                            k += 1
                            while k < n and text[k] != "`":
                                k += 2 if text[k] == "\\" else 1
                        elif ch == "{":
                            depth += 1
                        elif ch == "}":
                            depth -= 1
                        k += 1
                    buf.append("\x00" + text[j + 2:k - 1].strip() + "\x01")
                    j = k
                    continue
                buf.append(text[j])
                j += 1
            lits.append((i, j + 1, "".join(buf)))
            blank(i, min(j + 1, n))
            i = j + 1
            prev_sig = "x"
            continue
        if not c.isspace():
            prev_sig = c
        i += 1
    return "".join(out), lits


def expression_end(masked, start):
    """矢印関数の式本体（start から）の終わりの位置。括弧の外（depth 0）の改行・`;`、または式を囲む括弧の閉じで終わる。"""
    depth = 0
    for k in range(start, len(masked)):
        ch = masked[k]
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            depth -= 1
            if depth < 0:
                return k
        elif depth == 0 and ch == ";":
            return k
        elif depth == 0 and ch == "\n":
            # 次の行が三項・メソッド連鎖・論理演算の続き（`? a` / `: b` / `.x` / `&&` / `||`）なら式は続く
            # （`(o, t) => o === null\n ? `/api/v1/teams/..`\n : `/api/v1/organizations/..``。useMatchApi の base。陣 A4-5 T1）
            nxt = masked[k + 1:k + 200].lstrip(" \t\r\n")
            if nxt[:1] in ("?", ":", ".") or nxt[:2] in ("&&", "||"):
                continue
            return k
    return len(masked)


def match_brace(masked, open_idx):
    depth = 0
    for k in range(open_idx, len(masked)):
        ch = masked[k]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return k
    return len(masked) - 1


def functions(masked, expr=None):
    """名前付き関数の (name, start, end)。end は本体の閉じ括弧（式本体の矢印関数は行末）。
    expr（集合）を渡すと、式本体の矢印関数の (name, start) をそこへ足す（三項式を返す基底パス関数の解決に使う）。"""
    fns = []
    seen = set()
    for i_rx, rx in enumerate(FN_DEF_RES):
        for m in rx.finditer(masked):
            name = m.group(1)
            # get / set は getter・setter の構文と紛れるので外すが、`function get<T>(url)`・`const get = ...` の
            # 明示の定義（先頭 3 つの規則）は関数として切り出す（useTeamLoyaltyApi のラッパー。陣 A4-5 T1）
            if name in KEYWORDS and not (i_rx < 3 and name in ("get", "set")):
                continue
            # 本体の始まり: シグネチャ直後の { か、=> の後
            k = m.end()
            if masked[m.end() - 1] == "{":
                body_open = m.end() - 1
            elif masked.startswith("=>", m.end() - 2):
                # シグネチャが `=>` で終わる（矢印関数）。`{` が続けばブロック本体、続かなければ式本体で、
                # 式本体は depth 0 の改行で終わる（後ろの `{` まで走査すると無関係な範囲を巻き込む。陣 A4-2 T5 検分）。
                # 式が次の行から始まる書き方（`name: (x) =>` の改行の後に式）もあるので、先頭の空白・改行は飛ばす。
                k3 = k
                while k3 < len(masked) and masked[k3] in " \t\r\n":
                    k3 += 1
                if k3 < len(masked) and masked[k3] == "{":
                    body_open = k3
                else:
                    key = (name, m.start())
                    if key not in seen:
                        seen.add(key)
                        fns.append((name, m.start(), expression_end(masked, k3)))
                        if expr is not None:
                            expr.add(key)
                    continue
            else:
                # 引数リストを飛ばして { / => を探す
                depth, k2 = 0, (k - 1 if masked[k - 1] == "(" else k)
                while k2 < len(masked):
                    ch = masked[k2]
                    if ch == "(":
                        depth += 1
                    elif ch == ")":
                        depth -= 1
                    elif depth <= 0 and ch == "{":
                        break
                    elif depth <= 0 and masked.startswith("=>", k2):
                        k3 = k2 + 2
                        while k3 < len(masked) and masked[k3] in " \t":
                            k3 += 1
                        if k3 < len(masked) and masked[k3] == "{":
                            k2 = k3
                            break
                        e = masked.find("\n", k3)
                        k2 = -(e if e >= 0 else len(masked))  # 式本体
                        break
                    # 引数の中の `;`（`params?: { page?: number; size?: number }` のようなオブジェクト型）では打ち切らない。
                    # 打ち切ると本体の API 呼び出しが外側の関数に帰属し、過大に数える（陣 A4-2 T5）。
                    elif depth < 0 or (depth <= 0 and ch == ";"):
                        k2 = None
                        break
                    k2 += 1
                if k2 is None or k2 >= len(masked):
                    continue
                if k2 < 0:
                    key = (name, m.start())
                    if key not in seen:
                        seen.add(key)
                        fns.append((name, m.start(), -k2))
                        if expr is not None:
                            expr.add(key)
                    continue
                body_open = k2
            end = match_brace(masked, body_open)
            key = (name, m.start())
            if key not in seen:
                seen.add(key)
                fns.append((name, m.start(), end))
    return fns


def template_text(text):
    """.vue のテンプレート部（最初の `<template` から最後の `</template>` まで）。無ければ空。
    タグ名（自動 import のコンポーネント）はここからだけ拾う。`<script>` の型引数（`ref<EventDetail>()`）を
    タグと誤認すると、使っていないコンポーネントの API まで画面から届くことになる（陣 A4-5 T1。calendar.vue）。"""
    i = text.find("<template")
    if i < 0:
        return ""
    j = text.rfind("</template>")
    return text[i:j] if j > i else text[i:]


class Src:
    """FE の 1 ファイル。fe は rel の基準（既定は実リポジトリの FE）。text を渡すとファイルを読まない（試験用）。"""

    def __init__(self, path, fe=None, text=None):
        self.path = path
        self.rel = os.path.relpath(path, FE if fe is None else fe).replace(os.sep, "/")
        text = rd(path) if text is None else text
        self.is_vue = path.endswith(".vue")
        self.text = text
        self.masked, self.lits = lex(text)
        self.expr_fns = set()
        self.fns = [] if self.is_vue else functions(self.masked, self.expr_fns)
        self.exports = set()
        for rx in EXPORT_RES:
            self.exports.update(rx.findall(self.masked))
        self.imports = value_import_specs(text)
        # .vue はテンプレートの属性値（文字列）にも識別子が出るので素の本文から拾う
        self.idents = set(IDENT_RE.findall(strip_type_only_imports(text) if self.is_vue else self.masked))
        self.tags = set(TAG_RE.findall(template_text(text))) if self.is_vue else set()
        self.layout = None
        if self.is_vue:
            m = re.search(r"layout\s*:\s*['\"]([\w-]+)['\"]", text)
            self.layout = m.group(1) if m else None
        self.api_calls = []  # (owner or None, normalized path, method or None, hits)
        self.unresolved = 0
        self._fn_ids = {}
        self._wrapper = {}

    @classmethod
    def from_text(cls, text, rel):
        """本文から作る（試験用。rel は FE からの相対パス）。"""
        return cls(os.path.join(FE, rel), text=text)

    def owner_span(self, pos):
        best = None
        for name, s, e in self.fns:
            if s <= pos <= e and (best is None or (e - s) < (best[2] - best[1])):
                best = (name, s, e)
        return best

    def owner_of(self, pos):
        best = None
        for name, s, e in self.fns:
            if s <= pos <= e and (best is None or (e - s) < (best[2] - best[1])):
                best = (name, s, e)
        return best[0] if best else None

    def wrapper_method(self, name):
        """同じファイルの関数 name が、引数の URL をそのまま API 呼び出しに渡すラッパー（`get<T>(url)` 等）なら、
        その呼び出しのメソッド。ラッパーでない・メソッドが一つに決まらなければ None。"""
        if name not in self._wrapper:
            self._wrapper[name] = None  # 再帰の止め
            self._wrapper[name] = self._wrapper_method(name)
        return self._wrapper[name]

    def _wrapper_method(self, name):
        found = set()
        for n, s, e in self.fns:
            if n != name:
                continue
            sig_end = self.masked.find("(", s)
            params = self.masked[sig_end:self.masked.find(")", sig_end) + 1] if sig_end >= 0 else ""
            for m in WRAPPED_CALL_RE.finditer(self.masked, s, e + 1):
                if m.group(1) in KEYWORDS or not re.search(r"\b%s\b" % re.escape(m.group(2)), params):
                    continue
                if m.group(1) == name:
                    continue
                found.add(call_method(self, m.end(1) + self.masked[m.end(1):m.end()].index("(")))
        return found.pop() if len(found) == 1 else None

    def fn_idents(self, name):
        if name not in self._fn_ids:
            self._fn_ids[name] = self._fn_idents(name)
        return self._fn_ids[name]

    def _fn_idents(self, name):
        """関数 name の本体の識別子。入れ子の名前付き関数の本体は除く（使われたときだけ別に辿る）。
        入れ子の関数名そのもの（定義の名前）は残すので、本体から呼ばれた入れ子関数は呼び出し側で拾える。"""
        ids = set()
        for n, s, e in self.fns:
            if n != name:
                continue
            chars = list(self.masked[s:e + 1])
            for n2, s2, e2 in self.fns:
                if s < s2 and e2 <= e and (s2, e2) != (s, e):
                    for k in range(s2 - s, e2 - s + 1):
                        chars[k] = " "
            body = "".join(chars)
            # 呼び出し（name(…) / name<T>(…)）とメンバー参照（.name）だけを数える。
            # return { a, b } の短縮記法の列挙は「使った」ことにしない（ファサードが全関数を並べるため）。
            ids.update(CALL_RE.findall(body))
            ids.update(MEMBER_RE.findall(body))
        return ids


# ---------------------------------------------------------------------------------------------
# API パスの正規化
# ---------------------------------------------------------------------------------------------

API_PREFIX = "/api/v1/"
METHOD_RE = re.compile(r"method\s*:\s*['\"`](GET|POST|PUT|PATCH|DELETE)['\"`]", re.I)
# 第 1 引数の URL だけで呼ぶと GET になる呼び出し（useApi の api・$fetch など）
API_CALLEES = {"api", "$fetch", "fetch", "apiFetch", "useFetch", "useLazyFetch", "request"}
# ラッパー関数の本体で、引数の識別子を第 1 引数にして API を呼ぶ形（`api<{ data: T }>(url, ...)`）
# 型引数（入れ子 2 段まで。`<` と `>` の釣り合いを取り、`Promise<X> { ... api<Y>(` のように型と呼び出しを跨がない）
TYPE_ARGS = r"<(?:[^<>()]|<(?:[^<>()]|<[^<>()]*>)*>)*>"
BOUND_ARG_RE = re.compile(r"([A-Za-z_$][\w$]*)\s*(?:%s)?\(\s*([A-Za-z_$][\w$]*)" % TYPE_ARGS)
WRAPPED_CALL_RE = re.compile(r"([A-Za-z_$][\w$]*)\s*(?:%s)?\(\s*([A-Za-z_$][\w$]*)\s*[,)]" % TYPE_ARGS)


def match_paren(masked, open_idx):
    depth = 0
    for k in range(open_idx, len(masked)):
        ch = masked[k]
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
            if depth == 0:
                return k
    return len(masked) - 1


def callee_of(masked, open_idx):
    """呼び出しの開き括弧の直前の関数名（型引数 `<...>` は飛ばす）。名前でなければ None。"""
    j = open_idx - 1
    while j >= 0 and masked[j] in " \t\r\n":
        j -= 1
    if j >= 0 and masked[j] == ">":
        depth = 0
        while j >= 0:
            if masked[j] == ">":
                depth += 1
            elif masked[j] == "<":
                depth -= 1
                if depth == 0:
                    break
            j -= 1
        j -= 1
        while j >= 0 and masked[j] in " \t\r\n":
            j -= 1
    e = j + 1
    while j >= 0 and (masked[j].isalnum() or masked[j] in "_$"):
        j -= 1
    name = masked[j + 1:e]
    return name if IDENT_RE.fullmatch(name or "-") else None


def literal_call(src, st):
    """文字列リテラル（開始位置 st）が呼び出しの第 1 引数なら、その呼び出しの開き括弧の位置。違えば None。"""
    k = st - 1
    while k >= 0 and src.masked[k] in " \t\r\n":
        k -= 1
    return k if k >= 0 and src.masked[k] == "(" else None


def call_method(src, open_idx):
    """呼び出し（開き括弧 open_idx）の HTTP メソッド。判定は**その呼び出しの引数の中だけ**で行う（陣 A4-5 T1）。
    以前は URL の後ろ 300 文字から `method:` を探しており、次の関数の別の呼び出しのメソッドを拾っていた
    （例: useSealApi の一覧 GET の直後の createSeal の POST）。
    - 引数に `method: '<METHOD>'` があればそれ。`method` が変数・短縮記法なら決めない（None）。
    - 無ければ、API_CALLEES の呼び出しは GET、同じファイルのラッパー関数ならラッパーの中の呼び出しのメソッド。"""
    if open_idx is None:
        return None
    close = match_paren(src.masked, open_idx)
    mm = METHOD_RE.search(src.text, open_idx, close)
    if mm:
        return mm.group(1).upper()
    if re.search(r"\bmethod\b", src.masked[open_idx:close]):
        return None
    callee = callee_of(src.masked, open_idx)
    if callee is None:
        return None
    if callee in API_CALLEES:
        return "GET"
    return src.wrapper_method(callee)


TERNARY_ARM_RE = re.compile(r"(?:\?|(?:^|[^\w$])\s*:)\s*$")


def returns_directly(masked, fn_start, pos):
    """式本体の矢印関数（fn_start から）の本体が、pos の文字列を括弧の外（深さ 0）に置く＝戻り値そのものの三項式か。
    `() => api(flag ? '/a' : '/b')` のように呼び出しの引数の中の三項は基底パスではない（Codex #5934 所見 2）。"""
    arrow = masked.find("=>", fn_start, pos)
    if arrow < 0:
        return False
    depth = 0
    for ch in masked[arrow + 2:pos]:
        if ch in "([{":
            depth += 1
        elif ch in ")]}":
            depth -= 1
    return depth == 0


def literal_bases(src, bound_pos=None):
    """ファイル内で名前に束縛された API パスの文字列（const X = '/api/v1/..'、関数 X が返す '/api/v1/..'）。
    式本体の矢印関数が三項式で返す 2 通り（`const base = (o, t) => o === null ? `/api/v1/teams/..` : `/api/v1/organizations/..``）も
    関数 X の候補に入れる（陣 A4-5 T1。useMatchApi の by-schedule が抜けていた）。
    bound_pos（集合）を渡すと、束縛に使われた文字列リテラルの開始位置をそこへ足す（束縛そのものは呼び出しとして数えない）。"""
    bases = {}
    for (s, e, v) in src.lits:
        if API_PREFIX not in v and not v.startswith("/api/v1"):
            continue
        head = src.masked[max(0, s - 160):s]
        m = re.search(r"\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*(?::[^=]{0,80})?=\s*(?:computed\(\s*\(\)\s*=>\s*)?$", head)
        if m:
            bases.setdefault(m.group(1), set()).add(v)
            if bound_pos is not None:
                bound_pos.add(s)
            continue
        m = re.search(r"\breturn\s*$|=>\s*$", head)
        if m:
            owner = src.owner_of(s)
            if owner:
                bases.setdefault(owner, set()).add(v)
                if bound_pos is not None:
                    bound_pos.add(s)
            continue
        if TERNARY_ARM_RE.search(head):
            span = src.owner_span(s)
            if span and (span[0], span[1]) in getattr(src, "expr_fns", ()) and returns_directly(src.masked, span[1], s):
                bases.setdefault(span[0], set()).add(v)
                if bound_pos is not None:
                    bound_pos.add(s)
    return bases


def expand(v, bases, depth=0):
    """先頭の ${X} / ${X(...)} をファイル内の束縛で展開する。展開できなければ None。"""
    if v.startswith("/api/v1"):
        return [v]
    m = re.match(r"\x00([^\x01]*)\x01", v)
    if not m or depth > 3:
        return None
    expr = m.group(1)
    mm = re.match(r"([A-Za-z_$][\w$]*)(?:\.value)?\s*(\(.*\))?$", expr, re.S)
    if not mm or mm.group(1) not in bases:
        return None
    rest = v[m.end():]
    out = []
    for b in bases[mm.group(1)]:
        e = expand(b, bases, depth + 1)
        if e:
            out += [x + rest for x in e]
    return out or None


TERNARY_BINDING_RE = (r"\b(?:const|let|var)\s+%s\s*(?::[^=]{0,80})?=\s*(?:computed\(\s*\(\)\s*=>\s*)?"
                      r"[^;\n?]*\?\s*'([^'\\]+)'\s*:\s*'([^'\\]+)'")
FIRST_VAR_RE = re.compile(r"^(/api/v1/)\x00([^\x01]*)\x01(.*)$", re.S)


def narrow_first_var(v, src):
    """/api/v1/ 直後の先頭セグメントが ${ident}（ident は同じファイルの `const ident = 条件 ? 'a' : 'b'`）なら、
    a・b の 2 通りに展開する（例: MemberTable.vue の `base`＝teams / organizations）。展開できなければそのまま 1 件。

    展開しないと先頭セグメントが何にでも合う変数になり、同じ形のパス（`/{x}/{id}/members`）を持つ別パッケージの
    Controller（committee の `/committees/{id}/members` 等）まで「範囲内画面が叩く」と過大に拾う（陣 A3-1）。"""
    m = FIRST_VAR_RE.match(v)
    if not m:
        return [v]
    mm = re.match(r"([A-Za-z_$][\w$]*)(?:\.value)?$", m.group(2).strip())
    if not mm:
        return [v]
    # 関数ごとに同じ束縛を書き直すファイルがあるので、同名の束縛を全部数え、全部が三項式で同じ 2 値のときだけ採る。
    # 三項式でない束縛が 1 つでも混ざる（別の関数で `const base = props.base` 等）・値が食い違うときは展開しない（過大検出の側）。
    ident = re.escape(mm.group(1))
    declared = len(re.findall(r"\b(?:const|let|var)\s+%s\b" % ident, src.text))
    ternaries = re.findall(TERNARY_BINDING_RE % ident, src.text)
    if declared == 0 or len(ternaries) != declared or len(set(ternaries)) != 1:
        return [v]
    binds = [ternaries[0]]
    return [m.group(1) + lit + m.group(3) for lit in binds[0]]


ALT_BINDING_RE = re.compile(r"\b(?:const|let)\s+([A-Za-z_$][\w$]*)\s*(?::[^=\n]{0,80})?=\s*([^\n;]*)")


def alt_bindings(src):
    """関数内で三項演算子の文字列に束縛された名前（const base = c ? `team/${slug}` : `organization/${slug}`）。
    {(所属関数, 名前): [候補の文字列, ...]} を返す。パスの途中の ${base} を候補ごとに展開するために使う
    （展開しないと 1 セグメントの変数扱いになり、BE の 2 セグメント（team/{teamSlug}）と照合できない）。"""
    out = {}
    for m in ALT_BINDING_RE.finditer(src.masked):
        es, ee = m.start(2), m.end(2)
        q = src.masked.find("?", es, ee)
        if q < 0:
            continue
        alts = [(s, e, v) for (s, e, v) in src.lits if q < s and e <= ee]
        if len(alts) != 2:
            continue
        # 候補の間と前後は空白と ':' だけ（ネストした三項や関数呼び出しは扱わない）
        gaps = src.masked[q + 1:alts[0][0]] + src.masked[alts[0][1]:alts[1][0]] + src.masked[alts[1][1]:ee]
        if gaps.replace(":", "").strip():
            continue
        if any("/api/v1" in v for _, _, v in alts):
            continue
        out[(src.owner_of(m.start()), m.group(1))] = [v for _, _, v in alts]
    return out


def expand_inner(v, owner, alts, depth=0):
    """パスの途中の ${X} を、同じ関数内の三項束縛（alt_bindings）の候補ごとに展開する。"""
    for m in re.finditer(r"\x00([A-Za-z_$][\w$]*)\x01", v):
        key = (owner, m.group(1))
        if key in alts and depth < 3:
            out = []
            for a in alts[key]:
                out += expand_inner(v[:m.start()] + a + v[m.end():], owner, alts, depth + 1)
            return out
    return [v]


def normalize(v):
    """'/api/v1/teams/\\x00id\\x01/x?y' → セグメントごとの正規表現片のタプル。"""
    # 埋め込み式を先に伏せてからクエリを切る（`stamps${qs ? `?${qs}` : ''}` の式の中の `?` で切ると、
    # パスの末尾が消えて別の API に当たる。陣 A4-5 T1。GET /users/{userId}/stamps が抜けていた）
    v = re.sub(r"\x00[^\x01]*\x01", "\x00", v)
    v = v.split("?", 1)[0].split("#", 1)[0]
    segs = [s for s in v.split("/") if s]
    return tuple(segs)


def seg_regex(seg):
    if seg == "\x00":
        return re.compile(r"[^/]+$")
    parts = [re.escape(p) for p in seg.split("\x00")]
    return re.compile("^" + "[^/]*".join(parts) + "$")


# ---------------------------------------------------------------------------------------------
# BE のエンドポイント
# ---------------------------------------------------------------------------------------------

MEDIA_RE = re.compile(r"^(application|text|image|multipart|audio|video)/")


def be_endpoints():
    eps = []  # dict(method, path, segs, pkg, rel, cls, in_scope)
    for fp in inv.scan_java():
        rel = inv.rel_of(fp)
        pkg = rel.split("/")[0]
        text = rd(fp)
        lines = text.split("\n")
        if not any(inv.is_annot(l, "RestController") or inv.is_annot(l, "Controller") for l in lines):
            continue
        m = inv.CLASS_RE.search(text)
        if not m:
            continue
        head_text = text[:m.start()]
        bases = []
        for mm in inv.MAP_RE.finditer(head_text):
            bases += [s for s in re.findall(r'"([^"]*)"', mm.group(3) or "") if is_path(s)] or [""]
        bases = bases or [""]
        body = text[m.start():]
        for mm in inv.MAP_RE.finditer(body):
            kind = mm.group(1)
            closed_method = f"{rel}#{mapped_method_name(body, mm.end())}" in METHOD_CLOSURES
            args = mm.group(3) or ""
            if kind == "Request":
                mt = re.findall(r"RequestMethod\.(\w+)", args)
                methods = mt or ["*"]
            else:
                methods = [kind.upper()]
            strs = [s for s in re.findall(r'"([^"]*)"', args) if is_path(s)] or [""]
            for mp in strs:
                for b in bases:
                    full = "/" + "/".join(x for x in [b.strip("/"), mp.strip("/")] if x)
                    for meth in methods:
                        eps.append(dict(method=meth, path=full, segs=tuple(x for x in full.split("/") if x), pkg=pkg,
                                        rel=rel, cls=os.path.basename(rel)[:-5],
                                        in_scope=(not closed_method
                                                  and (rel in SCOPE_CONTROLLER_EXCEPTIONS or pkg in SCOPE_IN)),
                                        closed_method=closed_method))
    return eps


ANNOT_RE = re.compile(r"@[\w.]+(?:\s*\((?:[^()]|\([^()]*\))*\))?")
METHOD_NAME_RE = re.compile(r"([A-Za-z_$][\w$]*)\s*\(")


def mapped_method_name(body, start):
    """*Mapping 注釈の直後から、注釈を除いて最初の「名前(」をメソッド名とする（宣言の { か ; まで）。"""
    rest = ANNOT_RE.sub(" ", body[start:start + 4000])
    cut = min([i for i in (rest.find("{"), rest.find(";")) if i >= 0] or [len(rest)])
    m = METHOD_NAME_RE.search(rest[:cut])
    return m.group(1) if m else ""


def is_path(s):
    return not MEDIA_RE.match(s) and "=" not in s and " " not in s


def match_endpoints(segs, method, eps_by_len):
    rxs = [seg_regex(s) for s in segs]
    cands = []
    for ep in eps_by_len.get(len(segs), []):
        if method and ep["method"] not in (method, "*"):
            continue
        ok = True
        score = 0
        crossed = 0  # FE の変数だけのセグメントが BE の固定語に当たった数（少ないほど確か）
        swapped = 0  # FE の固定語が BE のパス変数に当たった数
        for be, rx, fe in zip(ep["segs"], rxs, segs):
            if be.startswith("{") and be.endswith("}"):
                if "\x00" not in fe and not fe:
                    ok = False
                    break
                if "\x00" not in fe:
                    swapped += 1
                continue
            if not rx.match(be):
                ok = False
                break
            if "\x00" not in fe:
                score += 1
            elif fe == "\x00":
                crossed += 1
        # FE の変数が BE の固定語に当たり、かつ FE の固定語が BE のパス変数に当たる「たすき掛け」は別の API
        # （`/timeline/posts/${id}/edits` が `/{scopeType}/{scopeId}/form-submissions/{submissionId}` に当たっていた。陣 A4-5 T1）
        if ok and not (crossed and swapped):
            cands.append(((score, -crossed), ep))
    if not cands:
        return []
    # 固定語の一致が多い順、同点なら FE の変数を BE のパス変数に当てたもの（陣 A4-5 T1）。`/files/${id}` が
    # `/files/{fileId}` と `/files/folders` に同点で当たり、変数が固定語に化けて別の API を拾っていた。
    top = max(s for s, _ in cands)
    return [ep for s, ep in cands if s == top]


# ---------------------------------------------------------------------------------------------
# 画面→API の到達
# ---------------------------------------------------------------------------------------------

def file_api_calls(s, eps_by_len):
    """ファイル s の API 呼び出し（展開・正規化・照合済み）の [(所属関数, セグメント, メソッド, 当たった BE)]。
    先頭の変数が解けず数えなかった `/api/v1` 入りの文字列の数を s.unresolved に入れる。

    - 文字列は `/api/v1` を含むものに加え、先頭の `${X}` / `${X(...)}` がファイル内の束縛（基底パス文字列・基底パス関数）で
      `/api/v1/...` に解けるものも数える（陣 A4-5 T1。`${team(id)}/operation-catalog` が丸ごと抜けていた）。
    - メソッドは呼び出し単位で決める（call_method）。"""
    out = []
    s.unresolved = 0
    bound_pos = set()
    bases = literal_bases(s, bound_pos)
    alts = alt_bindings(s)
    for (st, en, v) in s.lits:
        if "/api/v1" in v:
            cands = expand(v, bases)
            if cands is None:
                s.unresolved += 1
                continue
        elif v.startswith("\x00"):
            cands = expand(v, bases)
            if cands is None:
                continue  # API のパスかどうか分からない文字列（数えない）
        else:
            continue
        if st in bound_pos:
            continue  # 束縛そのもの（const BASE = '/api/v1/x'、関数が返す基底パス）は呼び出しとして数えない
        cands = [x for c in cands for x in narrow_first_var(c, s)]
        method = call_method(s, literal_call(s, st))
        owner = s.owner_of(st)
        cands = [x for c in cands for x in expand_inner(c, owner, alts)]
        for c in cands:
            segs = normalize(c)
            hits = match_endpoints(segs, method, eps_by_len)
            if not hits and method:
                hits = match_endpoints(segs, None, eps_by_len)
            out.append((owner, segs, method, hits))
    # 束縛した名前をそのまま第 1 引数に渡す呼び出し（`api(base(orgId, teamId), { method: 'POST' })`・`api(URL)`）。
    # 呼び出し先は API_CALLEES かラッパー関数に限る（陣 A4-5 T1。試合の作成 POST が抜けていた）
    for m in BOUND_ARG_RE.finditer(s.masked):
        callee, name = m.group(1), m.group(2)
        if name not in bases:
            continue
        # get / set は KEYWORDS だが、明示定義のラッパー（wrapper_method が決まる）なら除外しない（Codex #5934 所見 3）
        if callee in KEYWORDS and not (callee in ("get", "set") and s.wrapper_method(callee) is not None):
            continue
        open_idx = s.masked.index("(", m.start(1) + len(callee))
        k = m.end(2)
        while k < len(s.masked) and s.masked[k] in " \t\r\n":
            k += 1
        if s.masked.startswith(".value", k):
            k += len(".value")
        elif k < len(s.masked) and s.masked[k] == "(":
            k = match_paren(s.masked, k) + 1
        while k < len(s.masked) and s.masked[k] in " \t\r\n":
            k += 1
        if k >= len(s.masked) or s.masked[k] not in ",)":
            continue
        if callee not in API_CALLEES and s.wrapper_method(callee) is None:
            continue
        method = call_method(s, open_idx)
        owner = s.owner_of(m.start())
        cands = [x for b in sorted(bases[name]) for x in (expand(b, bases) or [])]
        cands = [x for c in cands for x in narrow_first_var(c, s)]
        cands = [x for c in cands for x in expand_inner(c, owner, alts)]
        for c in cands:
            segs = normalize(c)
            hits = match_endpoints(segs, method, eps_by_len)
            if not hits and method:
                hits = match_endpoints(segs, None, eps_by_len)
            out.append((owner, segs, method, hits))
    return out


def load_fe(fe=None):
    fe = FE if fe is None else fe
    files = {}
    for dp, _, fs in os.walk(fe):
        if "/types" in dp.replace(os.sep, "/") or "/locales" in dp.replace(os.sep, "/"):
            continue
        for f in fs:
            if not (f.endswith(".vue") or f.endswith(".ts")) or ".spec." in f or f.endswith(".d.ts"):
                continue
            p = os.path.join(dp, f)
            files[p] = Src(p, fe=fe)
    return files


_IMPORT_CACHE = {}


def resolve_import(spec, src_path):
    key = (spec, os.path.dirname(src_path))
    if key not in _IMPORT_CACHE:
        _IMPORT_CACHE[key] = _resolve_import(spec, src_path)
    return _IMPORT_CACHE[key]


def _resolve_import(spec, src_path, pm=os.path, fe=None, isfile=None):
    fe = FE if fe is None else fe
    isfile = pm.isfile if isfile is None else isfile
    if spec.startswith("~/") or spec.startswith("@/"):
        base = pm.normpath(pm.join(fe, spec[2:]))
    elif spec.startswith("."):
        base = pm.normpath(pm.join(pm.dirname(src_path), spec))
    else:
        return None
    for cand in (base, base + ".ts", base + ".vue", pm.join(base, "index.ts")):
        if isfile(cand):
            return cand
    return None


def norm_word(w):
    """ルートのセグメント・API のセグメントを比べるための正規化（小文字・区切り除去・複数形の s/es/ies を落とす）。"""
    w = w.lower().replace("-", "").replace("_", "")
    for suf in ("ies", "es", "s"):
        if w.endswith(suf) and len(w) > 4:
            return w[:-len(suf)] + ("y" if suf == "ies" else "")
    return w


SCOPE_BASE_SEGS = {"teams", "organizations", "public", "me", "users", "system-admin", "admin", "embed", "scopes"}


def out_route_words(eps):
    """範囲外の機能を表すルート語: 範囲外パッケージ名と、各範囲外パッケージの API でスコープ基底の直後に来る資源名のうち
    範囲内の API に一度も出ない語（多い順に 4 つ）。"""
    ins, outs = set(), set()
    for e in eps:
        for sg in e["segs"]:
            if not sg.startswith("{"):
                (ins if e["in_scope"] else outs).add(norm_word(sg))
    excl = outs - ins
    first = {}
    words = set()
    for e in eps:
        if e["in_scope"]:
            continue
        words.add(norm_word(e["pkg"]))
        sg = list(e["segs"])
        i = 2
        while i < len(sg) and (sg[i] in SCOPE_BASE_SEGS or sg[i].startswith("{")):
            i += 1
        if i < len(sg):
            c = first.setdefault(e["pkg"], {})
            w = norm_word(sg[i])
            c[w] = c.get(w, 0) + 1
    for pkg, c in first.items():
        top = sorted(c.items(), key=lambda kv: (-kv[1], kv[0]))[:4]
        words |= {w for w, _ in top if w in excl}
    return words - {norm_word(p) for p in SCOPE_IN}


def is_widget(path):
    p = path.replace(os.sep, "/")
    return "/components/widgets/" in p or os.path.basename(p).startswith("Widget")


def component_index(paths):
    """コンポーネント名 → .vue の絶対パス（Nuxt の自動 import。nuxt.config.ts は `pathPrefix: false` なので
    タグ名＝ファイル名。同名があれば列挙順で先に出たものを採る）。"""
    comp_by_name = {}
    for p in paths:
        if p.endswith(".vue") and "/components/" in p.replace(os.sep, "/"):
            comp_by_name.setdefault(os.path.basename(p)[:-4], p)
    return comp_by_name


def tag_component(tag, comp_by_name):
    """テンプレートのタグ名 → コンポーネント名（ケバブはパスカルへ。解決できなければ None）。"""
    pas = tag if "-" not in tag else "".join(x[:1].upper() + x[1:] for x in tag.split("-"))
    # Nuxt の遅延読み込み接頭辞（<LazyFoo> は Foo と同じ部品。辿らないと Lazy 配下の依存が見えない）
    if pas not in comp_by_name and pas.startswith("Lazy") and pas[4:] in comp_by_name:
        pas = pas[4:]
    return pas if pas in comp_by_name else None


def walk_components(entry, info, comp_by_name, resolve, skip=None):
    """entry（.vue）から静的に到達する .vue を辿る（タグ名による自動 import と、静的 import）。
    動的 import（`import('~/x.vue')`）は辿らない（A3-3 の部品表はこれで範囲内画面から外れる）。

    info(path) はファイルの tags / imports / idents を持つ物（未知のパスは None）、resolve(spec, path) は import の解決。
    skip(path) が真の .vue は辿らない。戻り値は (到達した .vue の集合, 出てきた識別子の集合, import された .ts の集合)。
    陣 A3-0 の画面→API 抽出（本モジュール）と陣 A4-2 の閉鎖先リンク番人（scope_in_closed_links.py）が共用する。"""
    vue_seen, ts_seen = set(), set()
    names = set()
    stack = [entry]
    while stack:
        p = stack.pop()
        if p in vue_seen:
            continue
        s = info(p)
        if s is None:
            continue
        vue_seen.add(p)
        names |= s.idents
        for t in s.tags:
            pas = tag_component(t, comp_by_name)
            if pas is not None:
                if skip and skip(comp_by_name[pas]):
                    continue
                stack.append(comp_by_name[pas])
                names.add(pas)
        for spec in s.imports:
            r = resolve(spec, p)
            if r and r.endswith(".vue"):
                if skip and skip(r):
                    continue
                stack.append(r)
            elif r:
                ts_seen.add(r)
    return vue_seen, names, ts_seen


def page_scope_verdicts():
    """陣 A4-0 の正本（コミット済みの scope-in-routes.txt / scope-out-routes.txt）から、ルートパターン → 'in' / 'out'。
    要判断（`#?` 行）と「具体値の閉鎖」（範囲内の動的ページのうち特定の値だけ閉じるもの。ページ単位では範囲内）は入れない。"""
    import page_inventory as pi  # 循環 import を避けるため遅延（page_inventory は extract_inventory を使う）
    verdicts = {}
    for path, v in ((SCOPE_IN_ROUTES, "in"), (SCOPE_OUT_ROUTES, "out")):
        text = rd(path)
        if v == "out":
            text = text.split("# --- 具体値の閉鎖", 1)[0]
        pats, _ = pi.parse_routes(text)
        for pat in pats:
            verdicts[pat] = v
    return verdicts, pi.route_pattern


class Graph:
    """FE のファイル群の到達（画面 → コンポーネント → composable / utils / stores の関数 → API 呼び出し）。"""

    def __init__(self, files, fe=None):
        self.files = files
        self.fe = FE if fe is None else fe
        self.comp_by_name = component_index(files)
        auto_dirs = [os.path.join(self.fe, d) for d in ("composables", "composables/jobs", "composables/wallet-group-show",
                                                         "composables/match", "composables/returnStayPlan", "utils", "stores")]
        self.export_index = {}
        for p, s in files.items():
            if p.endswith(".ts") and (os.path.dirname(p) in auto_dirs or "/stores/" in p.replace(os.sep, "/")
                                      or "/composables/" in p.replace(os.sep, "/") or "/utils/" in p.replace(os.sep, "/")):
                for e in s.exports:
                    self.export_index.setdefault(e, set()).add(p)
        self._resolve = {}

    def resolve(self, spec, src_path):
        key = (spec, os.path.dirname(src_path))
        if key not in self._resolve:
            self._resolve[key] = _resolve_import(spec, src_path, fe=self.fe)
        return self._resolve[key]

    def reach(self, entry, skip_widgets=False, seen_out=None, cut=None):
        """entry から到達する API 呼び出しの [(ファイル, 呼び出し)]。skip_widgets ならダッシュボードのウィジェット（components/widgets/ と
        Widget で始まるコンポーネント）を辿らない（ウィジェット経由だけで叩く API を見分けるため）。
        seen_out を渡すと、到達した .vue をそこへ足す（部品表の部品が範囲内画面から静的に届かないことの確認用）。
        cut（ファイルの絶対パス、またはその集合）を渡すと、それらを通らない経路だけを辿る（CLOSURE_GUARDED_SOURCES の経路判定）。"""
        files = self.files

        cuts = set() if cut is None else ({cut} if isinstance(cut, str) else set(cut))

        def skip(p):
            return p in cuts or (skip_widgets and is_widget(p))

        vue_seen, names, ts_seen = walk_components(entry, files.get, self.comp_by_name, self.resolve,
                                                   skip=skip if (skip_widgets or cut) else None)
        ts_seen -= cuts
        # ts の到達（名前の集合が増えなくなるまで）
        included = {}  # ts path -> set(owner names included)
        changed = True
        while changed:
            changed = False
            for name in list(names):
                for p in self.export_index.get(name, ()):
                    if p not in ts_seen and p not in cuts:
                        ts_seen.add(p)
                        changed = True
            for p in list(ts_seen):
                s = files.get(p)
                if s is None:
                    continue
                for spec in s.imports:
                    r = self.resolve(spec, p)
                    if (r and r.endswith(".ts") and r not in ts_seen and r not in cuts
                            and (set(files[r].exports) & names if r in files else False)):
                        ts_seen.add(r)
                        changed = True
                inc = included.setdefault(p, set())
                fn_names = {n for n, _, _ in s.fns}
                want = (fn_names & names) - inc
                # 同じファイル内の呼び出しを辿る
                while want:
                    n = want.pop()
                    if n in inc:
                        continue
                    inc.add(n)
                    ids = s.fn_idents(n)
                    new = ids - names
                    if new:
                        names |= new
                        changed = True
                    want |= (ids & fn_names) - inc
        if seen_out is not None:
            seen_out |= vue_seen
        calls = []
        for p in vue_seen:
            calls += [(p, c) for c in files[p].api_calls]
        for p in ts_seen:
            s = files.get(p)
            if s is None:
                continue
            inc = included.get(p, set())
            for c in s.api_calls:
                if c[0] is None or c[0] in inc:
                    calls.append((p, c))
        return calls


def call_keys(calls):
    """到達した呼び出しの (メソッド, BE のパス) の集合（集計のキー）。"""
    return {(ep["method"] if ep["method"] != "*" else (method or "*"), ep["path"])
            for _, (owner, segs, method, hits) in calls for ep in hits}


def apply_guarded_sources(screens, full, registry, graph, fe=None):
    """CLOSURE_GUARDED_SOURCES（registry）を呼び出し経路単位で当てる（陣 A4-5 T1、Codex P2-7）。
    screens は [(画面の表示名, 入口の絶対パス)]、full は 画面 → graph.reach(入口) の結果。
    API ごとに、その API に登録した部品をまとめて切った経路（graph.reach(入口, cut=部品の集合)）でもなお届く画面では
    外さない（判定の無い経路が残っている）。まとめて切ると届かなくなる画面でだけ外す。
    戻り値は ({画面: 外した (メソッド, パス) の集合}, 1 画面以上で外した登録の集合)。"""
    fe = FE if fe is None else fe
    excluded, used = {}, set()
    by_api = {}
    for (comp, m, path) in registry:
        by_api.setdefault((m, path), []).append(comp)
    if not by_api:
        return excluded, used
    for screen, entry in screens:
        keys = call_keys(full[screen])
        cut_cache = {}

        def keys_without(comps):
            k = frozenset(os.path.normpath(os.path.join(fe, c)) for c in comps)
            if k not in cut_cache:
                cut_cache[k] = call_keys(graph.reach(entry, cut=k))
            return cut_cache[k]

        for api_key, comps in by_api.items():
            if api_key not in keys:
                continue
            # API ごとに登録済みの部品をまとめて切る。片方ずつ切ると、並んだ別の判定済み部品から届いて外れない（Codex #5934 所見 1）
            if api_key in keys_without(comps):
                continue  # 判定の無い経路が残っている
            excluded.setdefault(screen, set()).add(api_key)
            for comp in comps:
                # その部品を経て届く（他の登録部品をすべて切っても届く）ものを使われた登録とする
                if api_key in keys_without([c for c in comps if c != comp]):
                    used.add((comp,) + api_key)
    return excluded, used


def check_guarded_sources(registry, used, fe=None):
    """CLOSURE_GUARDED_SOURCES の整合の問題の一覧（空なら整合）。部品が実在し閉鎖判定の印を持つこと（登録漏れ＝印なしの拒否）、
    画面そのものでないこと（画面は CLOSURE_GUARDED_CALLS）、1 画面以上の経路を外していること（陳腐化の検出）。"""
    fe = FE if fe is None else fe
    problems = []
    for key in sorted(registry):
        comp = key[0]
        path = os.path.join(fe, comp)
        if comp.startswith("pages/"):
            problems.append(f"CLOSURE_GUARDED_SOURCES に画面そのものは載せない（画面は CLOSURE_GUARDED_CALLS へ）: {key}")
        elif not os.path.isfile(path) or not any(m in rd(path) for m in CLOSURE_GUARD_MARKS):
            problems.append(f"CLOSURE_GUARDED_SOURCES の部品が実在しないか、閉鎖判定（{CLOSURE_GUARD_MARK}）を使っていない: {key}")
        elif key not in used:
            problems.append(f"CLOSURE_GUARDED_SOURCES の行が、どの範囲内画面の経路も外していない（陳腐化。消すこと）: {key}")
    return problems


def analyze():
    page_v, route_pattern = page_scope_verdicts()
    files = load_fe()
    eps = be_endpoints()
    route_words = out_route_words(eps)
    eps_by_len = {}
    for ep in eps:
        eps_by_len.setdefault(len(ep["segs"]), []).append(ep)

    # 各ファイルの API 呼び出し（展開・正規化・照合済み）
    unresolved = 0
    for p, s in files.items():
        s.api_calls = file_api_calls(s, eps_by_len)
        unresolved += s.unresolved
    graph = Graph(files)
    reach = graph.reach

    # 画面
    screens = []
    for dp, _, fs in os.walk(FE_PAGES):
        for f in fs:
            if f.endswith(".vue"):
                screens.append(os.path.join(dp, f))
    shell = [os.path.join(FE, "app.vue")] + [os.path.join(FE, "layouts", f) for f in os.listdir(os.path.join(FE, "layouts"))
                                              if f.endswith(".vue")]
    shell += [os.path.join(FE, "plugins", f) for f in os.listdir(os.path.join(FE, "plugins"))
              if f.endswith(".ts") and ".spec." not in f]
    shell += [os.path.join(FE, "middleware", f) for f in os.listdir(os.path.join(FE, "middleware"))
              if f.endswith(".global.ts")]

    def page_dir(rel_page):
        parts = rel_page.split("/")
        return parts[0] if len(parts) > 1 else None

    results = []  # (screen_rel, scope_class, calls, direct)
    entries = {}  # screen_rel -> 入口の絶対パス
    in_static_vue = set()  # 範囲内画面・共通シェルから静的に届く .vue
    for sp in sorted(screens):
        rel = os.path.relpath(sp, FE_PAGES).replace(os.sep, "/")
        d = page_dir(rel)
        if d == "e2e":
            continue
        seen = set()
        calls = reach(sp, seen_out=seen)
        direct = {(ep["method"], ep["path"]) for _, c in reach(sp, skip_widgets=True) for ep in c[3]}
        hit_eps = [ep for _, c in calls for ep in c[3]]
        has_in = any(ep["in_scope"] for ep in hit_eps)
        has_out = any(not ep["in_scope"] for ep in hit_eps)
        mapped = inv.FE_MAP.get(d, (None, None))[1] if d else None
        static = [x[:-4] if x.endswith(".vue") else x for x in rel.split("/")[1 if d else 0:]]
        static = [norm_word(x) for x in static if x and not x.startswith("[") and x != "index.vue" and x != "index"]
        a4 = page_v.get(route_pattern(rel))
        if "pages/" + rel in OUT_SCREENS:
            cls = "out-named"  # 範囲内ディレクトリにあるが機能が範囲外（OUT_SCREENS に理由つきで個別に載せる。A4-0 の正本より先に当てる）
        elif a4 == "out":
            cls = "out-page"  # A4-0 のページ棚卸しで範囲外（A4-1 がルートごと閉じる）
        elif a4 == "in":
            cls = "in"  # A4-0 のページ棚卸しで範囲内
        elif d and mapped not in SCOPE_IN and mapped is not None:
            cls = "out-dir"  # ディレクトリ単位で範囲外（(e) 節）
        elif any(w in route_words for w in static):
            cls = "out-route"  # ルートの語が範囲外の機能（例: teams/[slug]/shift/）
        elif has_out and not has_in:
            cls = "out-api"  # 範囲外 API だけを叩く＝範囲外画面候補
        else:
            cls = "in"
        results.append(("pages/" + rel, cls, calls, direct))
        entries["pages/" + rel] = sp
        if cls == "in":
            in_static_vue.update(seen)
    for sp in shell:
        calls = reach(sp, seen_out=in_static_vue)
        direct = {(ep["method"], ep["path"]) for _, c in reach(sp, skip_widgets=True) for ep in c[3]}
        results.append((os.path.relpath(sp, FE).replace(os.sep, "/"), "in", calls, direct))
        entries[os.path.relpath(sp, FE).replace(os.sep, "/")] = sp

    for rel in OUT_SCREENS:
        if not os.path.isfile(os.path.join(FE, "pages", rel[len("pages/"):])):
            raise SystemExit(f"OUT_SCREENS の画面が実在しない: {rel}")
    for (screen, _, _) in CLOSURE_GUARDED_CALLS:
        sp = os.path.join(FE, screen)
        if not os.path.isfile(sp) or not any(m in rd(sp) for m in CLOSURE_GUARD_MARKS):
            raise SystemExit(f"CLOSURE_GUARDED_CALLS の画面が実在しないか、閉鎖判定（{CLOSURE_GUARD_MARK}）を使っていない: {screen}")

    # 閉鎖判定を持つ部品・composable 経由の経路（CLOSURE_GUARDED_SOURCES。呼び出し経路単位）
    in_results = [(screen, calls) for screen, cls, calls, _ in results if cls == "in"]
    guarded_excluded, guarded_sources_used = apply_guarded_sources(
        [(screen, entries[screen]) for screen, _ in in_results], dict(in_results), CLOSURE_GUARDED_SOURCES, graph)
    source_problems = check_guarded_sources(CLOSURE_GUARDED_SOURCES, guarded_sources_used)
    if source_problems:
        raise SystemExit("\n".join(source_problems))

    # 範囲内画面 → API の集計（api_raw は閉鎖判定による除外の前。抽出の回帰を除外と切り分けて確かめるため）
    api = {}  # (method, path) -> dict
    api_raw = {}  # (method, path) -> 範囲内画面の集合
    guarded_hits = set()
    for screen, cls, calls, direct in results:
        if cls != "in":
            continue
        for src_path, (owner, segs, method, hits) in calls:
            for ep in hits:
                key = (ep["method"] if ep["method"] != "*" else (method or "*"), ep["path"])
                api_raw.setdefault(key, set()).add(screen)
                if key in guarded_excluded.get(screen, ()):
                    continue
                if (screen,) + key in CLOSURE_GUARDED_CALLS:
                    guarded_hits.add((screen,) + key)
                    continue
                a = api.setdefault(key, dict(ep=ep, screens=set(), sources=set(), direct_screens=set()))
                a["screens"].add(screen)
                a["sources"].add(files[src_path].rel)
                if (ep["method"], ep["path"]) in direct:
                    a["direct_screens"].add(screen)
    # 部品表の部品（BE のウィジェット一覧で閉鎖中は描画しない）。部品から届く範囲外 API と、範囲内画面から静的に
    # 届いていないか（届いていれば部品表の意味が無い＝閉鎖中も読み込まれ得る）を記録する。
    # 範囲内パッケージの API でも、範囲内画面から静的に届かず部品からだけ届くもの（例: 管理者レンズの単品 API。
    # BE は閉鎖中 403 を返す）を only に記録する（閉鎖中は叩かなくなる API として別掲する）。
    gated = []
    for key, comp in gated_widgets():
        out_eps, only_eps = {}, {}
        for _, (owner, segs, method, hits) in reach(comp):
            for ep in hits:
                k = (ep["method"] if ep["method"] != "*" else (method or "*"), ep["path"])
                if not ep["in_scope"]:
                    out_eps[k] = ep["pkg"]
                elif k not in api:
                    only_eps[k] = ep["pkg"]
        gated.append(dict(key=key, comp=os.path.relpath(comp, FE).replace(os.sep, "/"), out=out_eps, only=only_eps,
                          static=comp in in_static_vue))
    stale = set(CLOSURE_GUARDED_CALLS) - guarded_hits
    if stale:
        raise SystemExit(f"CLOSURE_GUARDED_CALLS に、画面から呼ばれなくなった行がある（消すこと）: {sorted(stale)}")
    return dict(results=results, api=api, api_raw=api_raw, unresolved=unresolved, n_eps=len(eps), n_files=len(files),
                gated=gated, guarded_sources_used=guarded_sources_used)


def annex_of(ep):
    if ep["in_scope"]:
        return ""
    if ep["pkg"] in ANNEX_PACKAGES or (ep["pkg"] == "family" and ANNEX_FAMILY_PATH.search(ep["path"])):
        return "編入予定（A3-6）"
    return ""


def camp_of(ep, a):
    if ep["in_scope"]:
        return ""
    if annex_of(ep):
        return "A3-6"
    for pkgs, path_rx, screen_rx, camp, _ in CAMP_RULES:
        if pkgs is not None and ep["pkg"] not in pkgs:
            continue
        if path_rx is not None and not re.search(path_rx, ep["path"]):
            continue
        if screen_rx == "WIDGET_ONLY" and a["direct_screens"]:
            continue
        return camp
    return DEFAULT_CAMP[0]


def out_rows(d):
    rows = []
    for (method, path), a in sorted(d["api"].items(), key=lambda kv: (kv[1]["ep"]["pkg"], kv[0][1], kv[0][0])):
        ep = a["ep"]
        if ep["in_scope"]:
            continue
        rows.append(dict(method=method, path=path, pkg=ep["pkg"], cls=ep["cls"], screens=sorted(a["screens"]),
                         sources=sorted(a["sources"]), annex=annex_of(ep), camp=camp_of(ep, a)))
    return rows


def in_rows(d):
    rows = []
    for (method, path), a in sorted(d["api"].items(), key=lambda kv: (kv[1]["ep"]["pkg"], kv[0][1], kv[0][0])):
        ep = a["ep"]
        if not ep["in_scope"]:
            continue
        rows.append(dict(method=method, path=path, pkg=ep["pkg"], cls=ep["cls"], screens=sorted(a["screens"])))
    return rows


def emit_section(d):
    """inventory.md の (f) 節（extract_inventory.py から呼ぶ）。"""
    rows = out_rows(d)
    results = d["results"]
    n_in = sum(1 for _, c, _, _ in results if c == "in")
    n_out_dir = sum(1 for _, c, _, _ in results if c == "out-dir")
    n_out_api = sum(1 for _, c, _, _ in results if c == "out-api")
    n_out_route = sum(1 for _, c, _, _ in results if c == "out-route")
    n_out_page = sum(1 for _, c, _, _ in results if c == "out-page")
    n_out_named = sum(1 for _, c, _, _ in results if c == "out-named")
    camps = {}
    for r in rows:
        camps[r["camp"]] = camps.get(r["camp"], 0) + 1
    o = []
    o.append("## (f) 範囲内画面が叩く範囲外 API（陣 A3-0）\n")
    o.append("抽出: [`scripts/extract_screen_api_deps.py`](scripts/extract_screen_api_deps.py)（本節は `extract_inventory.py` が呼んで出す）。"
             "画面（`pages/**/*.vue` と共通シェル＝`app.vue`・`layouts/`・`plugins/`・グローバル `middleware/`）→ コンポーネント（タグ名。`pathPrefix: false` の自動 import。`<LazyFoo>` は `Foo`）→ "
             "composable / utils / stores（識別子の自動 import と明示 import。関数単位で、画面側が使う名前の関数とその関数が同じファイル内で呼ぶ関数だけ）→ "
             "API パス（`/api/v1/` の文字列・テンプレート文字列。先頭の `${base}` はファイル内の三項束縛（`const base = c ? 'teams' : 'organizations'`）で、途中の `${base}` は同じ関数内の三項の文字列"
             "（`c ? `team/${slug}` : `organization/${slug}``）で候補ごとに展開）→ BE の Controller（クラスとメソッドの `*Mapping` の連結、HTTP メソッド込み）→ パッケージ（[`scope-in.txt`](scope-in.txt)）。\n")
    o.append("- 範囲内画面: (g) 節（陣 A4-0 のページ棚卸し）の正本 [`scope-in-routes.txt`](scope-in-routes.txt) にある画面と、共通シェル。"
             "(g) の要判断のページだけは近似で決める（pages 直下ディレクトリの写像（(e) 節）が範囲内で、到達する API に範囲内のものが 1 本以上ある（または API を叩かない）画面）。"
             f"範囲内画面 {n_in}。本節の対象外（A4 で閉じる側）: (g) の正本 [`scope-out-routes.txt`](scope-out-routes.txt) にある画面 {n_out_page}、"
             f"要判断のページのうち (e) の範囲外ディレクトリの画面 {n_out_dir}、"
             f"ルートの語が範囲外の機能を指す画面 {n_out_route}（範囲外パッケージ名と、範囲外 API に固有の資源名。例: `teams/[slug]/shift/`）、"
             f"範囲外 API だけを叩く画面 {n_out_api}、範囲内ディレクトリにあるが機能が範囲外の画面 {n_out_named}"
             "（`OUT_SCREENS` に理由つきで個別に載せる）。精密な画面棚卸しは A4-0。")
    o.append("- 範囲内 Controller のメソッド単位の閉鎖（[`scope-in-method-closures.txt`](scope-in-method-closures.txt)、陣 A3-2）"
             "に載るメソッドの API は閉鎖側（範囲外）として数える。範囲内画面が閉鎖キーの開いているときだけ呼ぶ API"
             "（`CLOSURE_GUARDED_CALLS`。画面は `useExtendedScope` で分岐し、vitest で閉鎖中に呼ばないことを固める）は本節から外す: "
             + "、".join(f"`{m} {pa}`（`{sc}`）" for (sc, m, pa) in sorted(CLOSURE_GUARDED_CALLS)) + "。"
             "部品・composable が閉鎖判定を持つものは `CLOSURE_GUARDED_SOURCES`（呼び出し経路単位。部品を切った経路でも届く画面では外さない）で外す"
             + (": " + "、".join(f"`{m} {pa}`（`{c}`）" for (c, m, pa) in sorted(CLOSURE_GUARDED_SOURCES)) if CLOSURE_GUARDED_SOURCES else "（現在 0 件）")
             + "。")
    o.append("- メソッドは呼び出しの引数の中だけで判定する（`method:` が無ければ `api`・`$fetch` 等は GET、同じファイルのラッパー関数はその中の呼び出しのメソッド）。"
             "先頭が `${X}`・`${X(...)}` の文字列はファイル内の基底パス（定数・関数・三項式を返す関数）で解き、束縛名を第 1 引数に渡す呼び出しも数える。"
             "タグ名は `.vue` のテンプレート部からだけ拾う。照合は FE の変数を BE のパス変数に優先して当て、変数と固定語のたすき掛けは捨てる（陣 A4-5 T1）。")
    o.append(f"- 照合: FE {d['n_files']} ファイル、BE エンドポイント {d['n_eps']}。先頭の変数が解けず数えなかった API 文字列 {d['unresolved']}。"
             "名前の衝突で過大に拾うことはある（取りこぼしより安全側）。")
    o.append("- 陣: 陣立て書（2026-12-06）の割り当てを規則で付ける（`CAMP_RULES`）。committee → A3-1、payment・billing・receipt → A3-2、"
             "ダッシュボード／ウィジェットからだけ呼ばれるもの → A3-3、follow・supporter と公開の events → A3-4、"
             "マスター裁可で範囲内へ編入するもの（`scopefolder`、Guardianship が依存する `family` の CareLink と `proxy`、`mail`・`health`）→ A3-6（陣 A3-6 で `scope-in.txt` へ反映済みのため、本節には出ない）、"
             "それ以外 → A4（画面側の導線・要素の非表示）。")
    o.append("- 閉鎖中の範囲内 API 巡回 IT（`ExtendedScopeInScopePatrolIT`）の入力 [`scope-in-screen-apis.tsv`](scope-in-screen-apis.tsv) も同じスクリプトで出す（`--tsv`）。"
             "再生成漏れは必須チェック Compile & Test の同居検査（`test_screen_api_deps.py`）が赤にする。")
    o.append("- 巡回の限界: 叩くのは GET だけで、パス変数・必須クエリは Controller の引数の名前と型から埋めたダミー値（存在しない ID 等）。"
             "閉鎖の 403 は引数束縛の後（`FeatureGateAspect`）で出るので（※CMP-261012-2339 以降は `preHandle` の `FeatureGateHandlerInterceptor` で引数束縛より先に出る。ダミー値の簡素化は別行）、範囲外の GET は必須クエリを埋めて閉鎖判定まで届かせ、"
             "届かないものは観測不能リスト（`scope_in_patrol_unobservable.tsv`、理由つき）に載せる（範囲外の GET は台帳か観測不能リストの"
             "どちらかに必ず載る）。範囲内の GET は存在しない対象の 404・業務上の 400 で止まる行が多く、その先の業務処理（実データでの 5xx）までは"
             "見ていない（件数と行は巡回のログ `[A3-0 巡回]` に出る）。POST 等の更新系と画面の表示は対象外（画面は陣 A4 の Playwright 巡回）。\n")
    o.append(f"範囲内画面→範囲外 API: **{len(rows)} 件**（HTTP メソッドとパスの組）。陣別: "
             + "、".join(f"{k} {v}" for k, v in sorted(camps.items())) + "\n")
    pk = {}
    for r in rows:
        pk[r["pkg"]] = pk.get(r["pkg"], 0) + 1
    o.append("パッケージ別: " + "、".join(f"`{k}` {v}" for k, v in sorted(pk.items(), key=lambda kv: (-kv[1], kv[0]))) + "\n")
    o.append("| 陣 | 印 | メソッド | API | パッケージ（Controller） | 範囲内画面数 | 呼び出し元の画面（先頭 3） | 呼び出し元のファイル（先頭 2） |")
    o.append("|---|---|---|---|---|---:|---|---|")
    for r in sorted(rows, key=lambda r: (r["camp"], r["pkg"], r["path"], r["method"])):
        sc = ", ".join(f"`{x}`" for x in r["screens"][:3]) + (" ほか" if len(r["screens"]) > 3 else "")
        so = ", ".join(f"`{x}`" for x in r["sources"][:2]) + (" ほか" if len(r["sources"]) > 2 else "")
        o.append(f"| {r['camp']} | {r['annex']} | {r['method']} | `{r['path']}` | `{r['pkg']}`（{r['cls']}） | {len(r['screens'])} | {sc} | {so} |")
    o.append("")
    gated = d.get("gated", [])
    if gated:
        o.append("### 閉鎖中は描画しない遅延読み込み部品\n")
        o.append(f"部品表 [`frontend/app/{GATED_WIDGET_REGISTRY}`](../../../frontend/app/{GATED_WIDGET_REGISTRY}) の範囲外ウィジェット。"
                 "BE は閉鎖中これらをウィジェット一覧（`GET /api/v1/dashboard/widgets`）から外し（`WidgetKey#isExtendedScope`）、"
                 "FE は一覧に載ったときだけ `DashboardExtendedScopeWidget` で遅延読み込みして描画する。範囲内画面からは静的に到達しないので"
                 "上の表には出ないが、開けば下の範囲外 API を叩く（閉鎖中は部品の読み込みも API 呼び出しも起きない）。"
                 "管理者レンズの範囲外カード（キーは BE の `WidgetKey`）も同じ部品表に載り、`useAdminLensWidgetAvailability` で一覧に従う。"
                 "「部品からだけ届く範囲内 API」は範囲内パッケージ（`dashboard` 等）にあるが範囲内画面から静的に届かない API"
                 "（管理者レンズの単品 API は閉鎖中 403 `FEATURE_GATE_001`）。"
                 "プロフィールの人通報部品は閉鎖フラグが開のときだけ FE が描画する。範囲内画面から静的に到達していないことは `test_screen_api_deps.py` が確かめる。\n")
        o.append("| 部品キー（管理者レンズは BE キー） | 部品 | 範囲外 API 数 | パッケージ | 部品からだけ届く範囲内 API | 範囲内画面から静的に到達 |")
        o.append("|---|---|---:|---|---|---|")
        for g in gated:
            pk = sorted(set(g["out"].values()))
            only = ", ".join(f"`{m} {p}`" for m, p in sorted(g["only"]))
            o.append(f"| `{g['key']}` | `{g['comp']}` | {len(g['out'])} | {', '.join(f'`{x}`' for x in pk) or '—'} | {only or '—'} | "
                     f"{'**到達する（要修正）**' if g['static'] else 'しない'} |")
        o.append("")
    return "\n".join(o)


def emit_tsv(d):
    """巡回 IT の入力。範囲内画面が叩く API（範囲内・範囲外の両方）。"""
    o = ["# 範囲内画面が叩く API（戦役 CMP-261201-2347、陣 A3-0）。機械生成: "
         "python3 docs/features/early_release/scripts/extract_screen_api_deps.py --tsv --out docs/features/early_release/scope-in-screen-apis.tsv",
         "# 手で書き換えない。閉鎖中の範囲内 API 巡回 IT（ExtendedScopeInScopePatrolIT）が GET の行を読む。",
         "# method\tpath\tscope\tpackage\tcontroller\tcamp\tscreens"]
    for r in in_rows(d):
        o.append("\t".join([r["method"], r["path"], "in", r["pkg"], r["cls"], "", str(len(r["screens"]))]))
    for r in out_rows(d):
        o.append("\t".join([r["method"], r["path"], "out", r["pkg"], r["cls"], r["camp"], str(len(r["screens"]))]))
    return "\n".join(o) + "\n"


if __name__ == "__main__":
    data = analyze()
    if "--tsv" in sys.argv:
        # OS・シェルの既定（Windows は CP932、PowerShell 5.1 の `>` は BOM 付き UTF-16LE・CRLF）に依らず、
        # --out <path> で UTF-8・LF のバイト列をファイルへ直接書く（`>` は使わない）。--out なしは標準出力へ UTF-8・LF。
        text = emit_tsv(data)
        if "--out" in sys.argv:
            with open(sys.argv[sys.argv.index("--out") + 1], "wb") as f:
                f.write(text.encode("utf-8"))
        else:
            sys.stdout.reconfigure(encoding="utf-8", newline="\n")
            sys.stdout.write(text)
    else:
        sys.stdout.reconfigure(encoding="utf-8", newline="\n")
        print(emit_section(data))
