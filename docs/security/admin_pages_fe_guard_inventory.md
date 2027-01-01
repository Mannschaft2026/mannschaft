# `pages/admin/` FE ガード棚卸し（CMP-261012-2343・CMP-261121-2127）

> 対象: `frontend/app/pages/admin/` 配下の全 41 ページ。
> 状況: SYSTEM_ADMIN 専用22ページ（CMP-261012-2343）と、スコープ系の残り12ページ（CMP-261121-2127。最低ロールを §3.2 のとおり決定し入口ガード適用）の全41ページに入口ガードがある。消費税設定 `/admin/tax-settings` は CMP-261224-1648 で画面を廃止した（税率は `/system-admin/price-revisions` の税コードで管理する）。
> 前提: FE ガードは UX（誤遷移の早期遮断）であり認可の最終判断ではない。BE が各 API で必ず認可する。
> 番人: `frontend/tests/unit/middleware/admin-pages-guard.spec.ts`（全ページの分類漏れと、SYSTEM_ADMIN 専用ページの `system-admin` ミドルウェア欠落を検出する）。

## 1. 調査結果の要旨

- 全 42 ページが `middleware: 'auth'`（ログイン確認のみ）で、ロール判定は無かった。
- `/system-admin` 配下は CMP-260930-1933 で `['auth', 'system-admin']` に揃っている（前例）。
- 想定ロールは、各ページが呼ぶ API の BE 認可で決めた。
  - SYSTEM_ADMIN: `/api/v1/system-admin/**`（`SecurityConfig` の `hasRole("SYSTEM_ADMIN")`）、`/api/v1/admin/{reports,moderation,warning-re-reviews,users}/**`（同 hasRole）、`/api/v1/admin/audit-logs`（`AuditLogQueryService`）、`/api/v1/admin/point-cards/synonyms`（Service 層 `checkSystemAdmin`）。
  - スコープ ADMIN 系: `AdminFeedbackController` 等（`accessControlService.checkAdminOrAbove`）。

## 2. 是正済み（22 ページ: `['auth', 'system-admin']` を追加）

ad-credit-limit-requests / ad-rate-cards / advertiser-accounts / affiliate-settings / announcements / appeals / audit-logs / campaigns / feature-flags / maintenance / moderation / module-pricing / modules / organizations / packages / point-card-synonyms / reports / seasonal-wallpapers / storage-plans / templates / users / villages/creation-requests

（villages/creation-requests はページ内にも `isSystemAdmin` 判定があるが、ミドルウェアでも早期遮断する。）

## 3. スコープ ADMIN 系ページ（19 ページ）

入口ガード（権限が無ければ遷移を止める）の有無で分ける。`useShiftBudgetAdminAccess` は導線（ボタン等）の出し分けだけで遷移を止めないため、入口ガードには数えない。

### 3.1 入口ガードあり（スコープ系 19 ページ）と最低ロール

| ページ | 最低ロール | 入口ガード | 根拠 |
|---|---|---|---|
| bulletin-categories / line-settings / receipt-settings / receipts / schedule-settings / sns-settings | スコープの ADMIN / DEPUTY_ADMIN | `useAdminScopeGuard('DEPUTY_ADMIN')` | 従来どおり |
| vendors/index | 同上（URL クエリのスコープ） | `useAdminScopeGuard('DEPUTY_ADMIN', source)` | 従来どおり |

**メニューに出す資格は入口ガードの最低ロールより狭いことがある**（CMP-261020-1531）。表示判定は `isSidebarItemVisible` で、順序は機能の表示設定・閉鎖 → ロールの許可リスト（MEMBER・DEPUTY_ADMIN・ADMIN）→ モジュール → `access` → レンズ・`requiredRole`。

| 項目 | 入口ガードの最低ロール | サイドバー・設定ハブに出す資格 |
|---|---|---|
| bulletin-categories | DEPUTY_ADMIN（委任なしでも一覧を閲覧できる。作成・更新・削除は BE が 403） | ADMIN、または MANAGE_CONTENT を持つ DEPUTY_ADMIN（`content-manage`）。bulletin モジュール有効が前提 |
| 組織の支払い管理（`/organizations/{slug}/payments`。`/admin/*` 外） | ADMIN（画面側の判定） | ADMIN だけ。payment モジュール有効が前提 |
| クイック確認（`/teams/{slug}/settings/confirmable-notifications`・`/organizations/{slug}/settings/confirmable-notifications`。`/admin/*` 外） | middleware `confirmable-notification-guard`（`useRoleAccess().canManageConfirmable`） | BE の判定値 `/me/permissions.canManageConfirmable`（送信・宛先プレビューの門 `hasAdminOrPermissionInScope(…, SEND_NOTIFICATION)` と同じ。`confirmable-manage`）。新 BE では ADMIN と委任なしを含む DEPUTY_ADMIN が true、SEND_NOTIFICATION を持つ MEMBER は false。旧 BE は `isScopeAdmin \|\| (DEPUTY_ADMIN && SEND_NOTIFICATION)` で代用。入口ガード・回覧板の案内・サイドバーで同じ値を使い、メンバーレンズで隠すのはサイドバーだけ（CMP-261020-1531 PR-A2） |

### 3.2 CMP-261121-2127 で入口ガードを付けた12ページ（最低ロールの決定）

| ページ | 最低ロール | 入口ガード | 根拠 |
|---|---|---|---|
| dashboard | スコープの ADMIN / DEPUTY_ADMIN | `useAdminScopeGuard('DEPUTY_ADMIN')` | 03_role_authority_model.md §3.7 |
| feedbacks | 同上 | `useAdminScopeGuard('DEPUTY_ADMIN')` | §3.7（GET は ADMIN / DEPUTY_ADMIN） |
| permission-groups | 同上 | `useAdminScopeGuard('DEPUTY_ADMIN')` | §3.7 |
| member-permissions | **ADMIN のみ** | `useAdminScopeGuard('ADMIN')` | §3.7（`checkScopeAdminOnly`。DEPUTY_ADMIN は不可） |
| promotions | 開いた時点のスコープの ADMIN / DEPUTY_ADMIN | `useAdminScopeGuard('DEPUTY_ADMIN', source)` | BE の PromotionService は `checkAdminOrAbove`。スコープ入力欄は自由入力のため、入力途中の値ではなく開いた時点（クエリ→選択中スコープ）で判定する |
| proxy/consents・proxy/records | いずれかの組織の ADMIN / DEPUTY_ADMIN | `useAdminAnyScopeGuard('organization')` | BE の ProxyInputConsentService は `checkAdminOrAbove`。ページ内で管理対象の組織を選ぶ設計のため、スコープ切替ではなく所属先で判定 |
| proxy-desk | NEIGHBORHOOD / CONDO チームの ADMIN / DEPUTY_ADMIN | `useAdminAnyScopeGuard('proxy-desk-team')` | 導線の出し分け（useAppNavGroups）と同じ条件 |
| shift-budget/{alerts,allocations,close-corrections,dashboard,failed-events} | 組織に在籍し **BUDGET_VIEW を持つ**（組織ロールでは判定しない） | `useShiftBudgetViewGuard(useShiftBudgetAdminAccess())` | BE の閲覧系 API（`ShiftBudgetSummaryService#hasOrgPermission`）は在籍＋BUDGET_VIEW。DEPUTY_ADMIN でも BUDGET_VIEW が無ければ BE は 403、MEMBER でも BUDGET_VIEW があれば通る。ロール判定だと BE と食い違うため、導線出し分けと同じ `useShiftBudgetAdminAccess`（権限 API）で判定する。先行リリースでは範囲外（閉鎖予定）だが URL 直打ちを止めるため付ける |

- 個人スコープ（チーム・組織でない）ではガードは何もしない。ページ自身が「対象外」の案内（`PersonalScopeUnsupportedNotice`）を出し、読み込み中のまま固まらせない。
- 権限不足は `adminConsole.middleware.accessDeniedTitle` / `accessDeniedBody` のトーストを出して `/dashboard` へ戻す（既存の慣習）。所属一覧の取得失敗（通信失敗・5xx）は権限ありと見なさない（`ready` を立てず本文も読み込みも出さない＝fail closed）が、権限なしとも断定しないため `/dashboard` へは戻さず、`adminConsole.error.fetchFailedTitle` / `fetchFailedBody` のトーストで知らせて `loadError` を立てる（CMP-261208-1107。ページが自前でエラーを出す場合は `silentLoadError` でトーストを省く。例: `/admin/receipts`）。`ready` で本文を隠すページは `loadError` を読んで本文の代わりに取得失敗を出し、ガードの `retry` で判定をやり直せるようにする（トーストだけだと本文が空白のまま再読み込みでしか戻らない。CMP-261225-0902。例: `/admin/permission-groups`。未対応のページは同 ID の PR に記録）。所属一覧に対象が無ければ一度取り直し、取得に成功して所属が無い（他テナント）・ロール不足は従来どおり戻す。`useAdminAnyScopeGuard` は従来どおり（取得失敗も戻す）。
- admin API（`/api/v1/admin/feedbacks`・`permission-groups`・`dashboard`・`member-permissions`）は `scopeType`（TEAM / ORGANIZATION）と `scopeId` が必須（欠落は BE が 400）。スコープが決まる画面だけ付けて呼び、決まらない画面（個人スコープ）では呼ばない（CMP-261123-2129）。
- **判定が通るまで API を呼ばない（ready ゲート）**: ガードは `{ ready }` を返す（判定が通った、または対象外のときだけ true）。ページは本文を `v-if="ready"` で隠し、初回読み込みを `whenAdminGuardReady(ready, load)`（`ready` が true になってから）で走らせ、`load()` の先頭でも `ready` を確認する。onMounted 内で描画後に弾くだけだと、ページの onMounted(load) が判定と並走して権限なしでも admin API に届き、エラートーストも二重に出るため。**route middleware 化は採らない**（スコープが slug を持たない横断ルートの既存ページ全体に波及するため）。先行の7ページ（3.1）は従来の onMounted 方式のまま、別件で段階移行する。実ガードで「権限なし・他テナントでは API が1回も呼ばれない」ことを `tests/unit/pages/admin/admin-guard-before-api.spec.ts` が固定する。
- 番人 `admin-pages-guard.spec.ts` はページごとの最低ロールを表で持ち、入口ガードの欠落・ロールの緩みを赤で検出する。

### 3.3 管理メニューのリンクで開いたときのスコープ確認（`admin-scope-query` ミドルウェア。CMP-260902-1016 AC-6/AC-7）

管理メニュー（設定ハブ・TeamSidebar・OrganizationSidebar。共通定義 `composables/useScopeAdminMenuItems.ts`）のリンクは `?scope=teams|organizations&scopeId=<数値 ID>` で対象スコープを運ぶ。遷移先は `definePageMeta({ middleware: ['auth', 'admin-scope-query'], key: adminScopePageKey })` を持ち、ページ内ガード（§3.1・§3.2）より前に route middleware `middleware/admin-scope-query.ts` が判定する。

| 項目 | 内容 |
|---|---|
| 対象 9 画面 | line-settings / sns-settings / schedule-settings / bulletin-categories / receipts / receipt-settings / member-permissions / vendors / dashboard（番人 `tests/unit/middleware/admin-scope-query.spec.ts` が共通定義の全 `/admin/*` 項目に対し欠落を検出）。dashboard は管理メニューに出さず、管理コンソールのカードから開く |
| 判定 | クエリのスコープについて所属一覧（`/api/v1/me/teams`・`/me/organizations`）のスコープ内ロールが共通定義の `requiredRole`（member-permissions は ADMIN、他は DEPUTY_ADMIN 以上）を満たすか。管理メニューに出さない画面（dashboard。DEPUTY_ADMIN 以上）の必要ロールは、同じ `useScopeAdminMenuItems.ts` の `UNLISTED_ADMIN_PAGE_ROLES` に定義する。必要ロールはルートの一致レコードのパス、無ければ to.path をルーターと同じ規則（末尾スラッシュ・英字の大小）で正規化して引く。共通定義に無いページでクエリが使われたら必要ロール不明として拒否する（低い権限へフォールバックしない）。SYSTEM_ADMIN の素通しは無い: スコープ内ロール（ADMIN / DEPUTY_ADMIN / MEMBER / GUEST / SUPPORTER）以外の role（SYSTEM_ADMIN 表示を含む）は、権限 API も呼ばず部外者と同じく拒否する（`useAdminScopeAccessCheck`。ページ内ガード `useAdminScopeGuard` も同じ判定。根拠 `03_role_authority_model.md` §3.6: SYSTEM_ADMIN は運営専用で通常のチーム・組織に所属しないため兼任向けの分岐は持たない。CMP-260902-1016 Codex5 P2）。番人 `tests/unit/middleware/admin-scope-query.spec.ts`・`tests/unit/composables/useAdminScopeGuard.sysadmin-display-role.spec.ts` |
| 通過時 | current（`useScopeStore`。localStorage にも保存）をクエリのスコープへ揃える。書き換えはその遷移が失敗なしに確定した afterEach でだけ行う（キャンセル・中断・別遷移の確定では捨てる）。afterEach の登録は自分の遷移の終わり（確定・キャンセル）か他の遷移の正常確定でだけ解除し、他の遷移のキャンセルでは解除しない（古い遷移のキャンセルが後発の正常遷移の反映を止めない。Codex4 P1-a）。所属確認の時点で current がクエリと一致していても afterEach を登録し、確定時に照合して異なれば揃える（ミドルウェア通過後〜確定前に `useScopeRouteSync` 等が別スコープを書き得るため。Codex8 P1）。確定後、その画面が表示されている間（`router.currentRoute` がその遷移の `to` の間）は同期 watcher で current を見張り、他系統が別スコープへ書き換えたら直後（ページキーの再評価・描画より前）にクエリのスコープへ戻す＝画面が URL と異なるスコープで作り直されて管理 API を呼ぶことはない。画面が切り替われば監視を外す（Codex8 P1） |
| 拒否（部外者と同一） | クエリ不正（slug・0・負数・小数・片方だけ・値なしの `?scope`・空文字・配列形式〔単要素の `?scope=organizations` の配列化を含む。Codex9 P2〕）・所属なし（他テナントの ID への差し替えを含む）・ロール不足・未知のページ → エラートースト（`adminConsole.middleware.accessDenied*`）＋`/dashboard`。current は書き換えない。所属一覧の取得失敗は 503（権限なしに倒さない）で、current は書き換えない。ただし同じ画面のまま（遷移元と遷移先のルートの一致レコードのパスが同じ）スコープを変える遷移での取得失敗は、エラー画面に切り替えず遷移を中断し（URL・current・入力中のフォームはそのまま）、再試行を促すエラートースト（`adminConsole.middleware.scopeSwitchFailed*`）を出す。ルートミドルウェアは画面の `onBeforeRouteUpdate`（未保存確認）より先に走るため、ここで fatal にすると未保存の入力が確認なしに失われるため（Codex8 P2）。直打ち・別の画面からの遷移は従来どおり 503。初回表示（Nuxt 3.21 の router プラグインが app:created で現在ルートへ `force: true` の replace を行い、遷移元も同じ画面に見える）は、アプリ初期化中（`nuxtApp.isHydrating`）または遷移元が `START_LOCATION` なら同じ画面の中断の対象外とし、503 にする（中断すると SPA 初期化では 404、hydration では対象スコープ未確定のまま既存ルートが残る。Codex9 P1）。9 画面のスコープ解釈は共通パーサー `parseAdminScopeQuery` の結果（業者マスタ）か、ミドルウェアがそれで揃えた current（他 8 画面）に統一し、画面で `route.query.scope` / `scopeId` を独自に解釈しない（番人 `tests/unit/pages/admin/vendors-scope-query.spec.ts`） |
| 遷移の競合 | 所属確認の応答待ちに別の画面へ移ったら（Nuxt が各遷移の先頭で呼ぶ `page:loading:start` で世代を進める）、遅れて返った応答では反映・トースト・誘導・エラー画面のいずれもせず中断する。その遷移の世代は遷移の先頭で `to` ごとに刻む（先頭のグローバルミドルウェア `middleware/00.admin-navigation-generation.global.ts`、仕組みは `utils/navigationGeneration.ts`）。`admin-scope-query` 自身は他のグローバルミドルウェアの await と動的 import を待ってから動くため、自分の実行時点で世代を読むと後発の遷移の世代を取り違え、古い遷移の拒否・誘導・503 を後発の画面で起こし得る（CMP-260902-1016 Codex6 P2-a）。クエリ不正・共通定義に無いページの即時拒否も、後発の遷移が始まっていれば行わない |
| ページの作り直し | ページキー `adminScopePageKey`（`composables/useAdminScopePageKey.ts`）が current の種別＋ID とクエリの `scope`・`scopeId` を含むため、同じパスのまま `teams/7` → `organizations/7` のように種別か ID が変わるとページを作り直す（旧団体の表示・入力のまま新団体へ保存させない）。番人 `tests/unit/pages/admin/admin-scope-page-key.spec.ts`。未保存の確認を持つ画面（9 画面のうち receipt-settings のみ）は、同じパスのクエリ遷移では `onBeforeRouteLeave` が走らないため、スコープ（`scope`・`scopeId`）が変わる `onBeforeRouteUpdate` でも確認し（`changesAdminScopeQuery`）、拒否すれば遷移を中断する（current も変わらない。Codex4 P2。番人 `tests/unit/pages/admin/receipt-settings-unsaved-scope-change.spec.ts`） |
| クエリなし | 直打ち・ブックマークは従来どおり current で動き、ページ内ガードが判定する |

FE の判定は UX のための早期遮断で、認可の最終判断は BE が各 API で行う。

## 4. 残課題

1. BE が admin API を実際に守っているかは CMP-261121-2126（PR #5075）で別途確認する。
2. `permission-groups` ページの作成・更新は BE の `PermissionGroupRequest`（`targetRole`・`permissionIds`）と形が合っていない（本件では一覧・複製・割当・スコープ付与のみ是正）。
