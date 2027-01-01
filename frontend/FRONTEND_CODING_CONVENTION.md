# FRONTEND_CODING_CONVENTION.md

## 1. 基本方針 (Core Principles)
- **Nuxt 3 / Vue 3 (Composition API)**: 全てのコンポーネントで `<script setup lang="ts">` を必須とする。
- **TypeScript First**: 全ての変数、プロパティ、関数に型定義を行い、`any` の使用を原則禁止する。
- **Auto-imports**: Nuxt 3 の自動インポート機能を活用し、明示的な `import` 文を最小限に抑える。
- **Single Responsibility**: 1つのコンポーネントや関数には1つの責務のみを持たせる。
- **インデント**: **半角スペース2つ**を使用してください。

## 2. 命名規則 (Naming Conventions)
- **Components**: `PascalCase` で命名し、2語以上の単語を組み合わせる（例: `TeamList.vue`, `UserBaseButton.vue`）。
- **Variables / Functions**: `camelCase` を使用する。
- **Constants**: `UPPER_SNAKE_CASE` を使用する。
- **Files / Directories**: 原則 `kebab-case` とする。ただし以下は例外:
    - `components/` 配下の `.vue` ファイル: **PascalCase**（例: `TeamList.vue`, `UserBaseButton.vue`）。Nuxt の Auto-import でコンポーネント名として認識させるため。
    - `composables/` 配下: `use[Feature].ts`（例: `useAuth.ts`, `useErrorHandler.ts`）
    - `stores/` 配下: `use[Name]Store.ts`（例: `useAuthStore.ts`）
    - `plugins/` 配下: `camelCase` + 実行環境サフィックス（例: `errorHandler.client.ts`, `dayjs.ts`）。`.client.ts` はクライアント専用、`.server.ts` はサーバー専用、サフィックスなしは両方で実行。
- **Stores**: `use[Name]Store` 形式で命名する（例: `useAuthStore`）。

## 3. スタイリング
- **Tailwind CSS**: スタイリングには **Tailwind CSS** を使用してください。
- **ユーティリティ優先**: インラインの `<style>` は最小限にし、可能な限り Tailwind のユーティリティクラスで完結させること。
- **ダークモード**: Tailwind の `dark:` バリアントで実装する。`tailwind.config` の `darkMode: 'class'` を使用し、`<html>` 要素へのクラス付与で切替を制御する。ユーザー設定（`user_appearance_settings`）に応じて `useAppearance` composable が自動付与する。OS設定追従（SYSTEM）には `window.matchMedia('(prefers-color-scheme: dark)')` を使用する。
- **背景色プリセット・シーズナル壁紙**: CSS カスタムプロパティ（`--bg-color`, `--bg-image`）を `<html>` または `<body>` に付与し、Tailwind の任意値（`bg-[var(--bg-color)]`）で参照する。シーズナル壁紙はAPIから取得した `image_url` を設定する。

## 3a. 共通化ルール **【必須】**

> **なぜ共通化するのか**: 同じUIパターンを各ファイルに直書きすると、デザイン変更・バグ修正のたびに数十〜百以上のファイルを修正する羽目になる。共通コンポーネント・composable に一元化することで、1箇所直せば全体に反映される。

### 共通コンポーネント（既存）— 新規実装時は必ずこれを使うこと

| 用途 | 使うコンポーネント | 直書き禁止パターン |
|---|---|---|
| ダッシュボードウィジェット | `<DashboardWidgetCard>` | `rounded-xl border border-surface-* bg-surface-0 ...` の直書き |
| ページ内セクション・カード | `<SectionCard>` | 同上 |
| ページヘッダー（タイトル+説明） | `<PageHeader>` | `<h1 class="text-2xl font-bold ...">` の直書き |
| ローディング表示 | `<PageLoading>` | `<ProgressSpinner>` や独自スピナーの直書き |
| 空状態表示（取得成功・0件） | `<DashboardEmptyState>` | `flex flex-col items-center text-center ...` の直書き |
| エラー状態表示（取得失敗） | `<DashboardErrorState>` | 空状態コンポーネントへのフォールバック・エラーの握りつぶし |
| 削除・操作確認 | `<ConfirmDialog>`（PrimeVue）または `useConfirm()` | ネイティブ `confirm()` の使用禁止 |
| 太い外枠（カード・入力欄・タブ・チップ等） | `field-bordered` クラス（`app/assets/css/main.css`。3px・surface-400／ダーク surface-500） | `border-[3px] border-surface-400` 等、枠の太さ・色の直書き |

> **group 無しの `<ConfirmDialog>` は `app.vue` の1つだけ【必須】**: `app.vue` が default（group 無し）の `<ConfirmDialog />` を常設している。ページ・コンポーネントは `useConfirm().require()` を呼ぶだけでよく、group 無しの `<ConfirmDialog />` を重ねて置くと確認ダイアログが二重表示される（CMP-261016-2102）。個別に置く必要があるときは固有の `group` を付け、`confirm.require({ group })` で呼ぶこと。番人: `frontend/tests/unit/guards/confirm-dialog-default-single-mount-guard.spec.ts`。

> **取得失敗を空状態へフォールバックさせてはならない【必須】**: 一覧・詳細の取得が失敗した場合、`catch` でデータを空にリセットするだけで済ませると、権限エラー・通信断が「未登録」「該当なし」として誤読される（CMP-260922-2045）。取得状態（`loading`/`error`/`empty`/`loaded` 等）を持ち、`catch` では空状態ではなく `<DashboardErrorState>`（再試行ボタン付き）を描画すること。手本: `frontend/app/pages/my/shift-availability.vue`。
>
> **`<DashboardErrorState>` の再試行は、初回表示と同じ取得処理を呼ぶこと【必須】**: 初回表示（`onMounted`）が「A取得→成功なら依存するB取得」のように複数の取得を連鎖させている場合、`@retry` が A だけを呼ぶ実装にすると、A失敗→再試行で復旧してもBが未取得のまま欠落する（CMP-260922-2045 検分差し戻し・`teams/[slug]/jobs/[jobId]/index.vue` で発生）。初回と再試行は同じ1つの関数（例: `loadPage`）を通すこと。

### 共通 Composable（既存）— 新規実装時は必ずこれを使うこと

| 用途 | 使う Composable | 直書き禁止パターン |
|---|---|---|
| API エラー処理 | `useErrorHandler()` | `try/catch` + `console.error` の直書き |
| フィールドバリデーションエラー表示 | `useErrorHandler().getFieldErrors()` | `fieldErrors.value = {}` の独自管理 |
| トースト通知 | `useNotification()` | `useToast()` の直接呼び出し |
| ページネーション状態 | `usePagination()`（未実装なら作って共通化） | `page`, `rows`, `totalRecords` を各ページで個別管理 |

### スコープ管理者向け `/admin/*` 画面を新設したら管理メニューへ載せる **【必須】**（CMP-260902-1016）

チーム・組織の管理者（ADMIN / DEPUTY_ADMIN）が使う `app/pages/admin/` 配下の画面を新設したら、`composables/useScopeAdminMenuItems.ts` の `getScopeAdminMenuItems` に項目を足す（設定ハブとサイドバーの両方に出る。TeamSidebar / OrganizationSidebar に `/admin/*` の絶対パスを直書きしない）。載せない画面（運営専用・スコープ外・別の入口を持つ画面）は、`tests/unit/guards/fixtures/admin-menu-page-exclusions.json` へ**理由付き**で載せる。どちらにも無いと番人 `admin-menu-coverage-guard.spec.ts` が CI で赤になる。共通定義を変えたら、その実行結果のスナップショット `tests/unit/guards/scope-admin-menu-items.json` を `SCOPE_ADMIN_MENU_SNAPSHOT_REGENERATE=1 npx vitest run tests/unit/guards/scope-admin-menu-items-snapshot.spec.ts` で再生成してコミットする（BE の到達性の番人 `SidebarModuleReachabilityIT` がサイドバーの `...adminItems('<key>')` をこの JSON で解決する。不一致は同 spec が赤）。可視判定は `isSidebarItemVisible`（`composables/useSidebarItemVisibility.ts`）を通し、画面側で権限・モジュールの判定を組み直さない。判定順は **機能の表示設定・閉鎖（リンク先）→ ロールの許可リスト（MEMBER・DEPUTY_ADMIN・ADMIN。それ以外は null・未知・SYSTEM_ADMIN 単独を含め一律に非表示）→ モジュール → `access` の個別判定 → メンバーレンズ・`requiredRole`** で固定する（CMP-261020-1531。番人 `SidebarModuleReachabilityIT`。運営の素通し入力は持たない）。項目の資格（表示）と画面の入口（`requiredRole`・入口ガード）は別で、掲示板カテゴリは入口が DEPUTY_ADMIN 以上・表示が `content-manage`（ADMIN か MANAGE_CONTENT を持つ DEPUTY_ADMIN）、組織の支払い管理は表示も入口も ADMIN だけ。サイドバーの項目はリンクにする（受け手の無い `tabNavigate` の項目を作らない。ダッシュボードはスコープのトップへのリンク）。遷移先が数値スコープ ID を要るときは、所属一覧から解決する（slug を `scopeId` に流さない）。ルートの識別子は slug 一致を先に、無ければ数値 ID の文字列として所属一覧の `id` と照合する（`useMyScopeNumericId`。`/teams/42/admin/settings` でも項目が消えない）。`/admin/*` 画面は `useScopeStore().current` で操作対象を決めるため、リンクを出す部品は `useAlignedScopeNumericId` を使い、current を部品のスコープへ揃えたうえで、current が「部品のスコープの種別＋数値 ID」と一致している間だけ `/admin/*` 項目を出す（`alignedNumericScopeId`。current への書き込みは破棄後・別団体のルートへ移った後には行わない）。所属一覧の取得失敗は通知だけで項目を消さず、再試行できるエラーとして箇所ごとに出す（サイドバーは `useSidebarAdminMenuScope` の `loadError`・`retry` を BaseSidebar の `notices` 枠の `DashboardErrorState` に渡す）。エラー状態は部品自身の取得結果ではなく、所属一覧ストア（`useTeamStore` / `useOrganizationStore`）の最新の取得成否 `lastFetchError` から導く（`useMyScopeNumericId` の `loadError`。どの経路の取得でも更新され、古い応答はストアの世代で捨てる）＝別経路の再取得の失敗で項目が消えればエラーが出て、別経路で復旧すればエラーも消える。部分取得エラー（モジュール・所属一覧）は箇所ごとに別の `DashboardErrorState` で出し、403・404 でも再試行できるよう `:show-retry="true"` を明示する（既定判定は 403・404 で再試行を隠す）。リンクは対象スコープを `?scope=teams|organizations&scopeId=<数値 ID>` で運び（共通定義が付ける。新しいタブは共有 localStorage から別タブの団体を復元するため、リンクの側で対象を決める）、遷移先ページは `definePageMeta({ middleware: ['auth', 'admin-scope-query'], key: adminScopePageKey })` を指定する（ミドルウェアはクエリのスコープの所属・ロールを確かめ、その遷移が確定したときだけ current を揃える。応答待ちに別の画面へ移ったら古い応答は捨てる。遷移の世代は named middleware の中で読まず、先頭のグローバルミドルウェア `00.admin-navigation-generation.global.ts` が遷移の先頭で `to` ごとに刻んだもの（`utils/navigationGeneration.ts` の `navigationSupersededChecker`）を使う＝動的 import 待ちの間に始まった後発の遷移を取り違えない。値なし・空文字のクエリや共通定義に無いページは拒否する。afterEach の登録は自分の遷移の終わりか他の遷移の正常確定でだけ解除する。current がクエリと一致していても登録し、確定時に照合して揃え、表示中は同期 watcher で current をクエリのスコープに保つ。アプリ初期化完了後の同じ画面のままのスコープ変更で所属取得に失敗したら、fatal にせず遷移を中断して入力を残し、再試行を促すトーストを出す（ルートミドルウェアは `onBeforeRouteUpdate` より先に走るため）。初回表示（Nuxt が app:created で同じ URL へ force の replace をする＝`nuxtApp.isHydrating` 中、または遷移元が `START_LOCATION`）は同じ画面に見えても 503 にする。クエリの配列形式（単要素を含む）は不正として拒否し、画面でスコープを読むときは `route.query.scope` / `scopeId` を独自に解釈せず共通パーサー `parseAdminScopeQuery` の結果（または揃えた current）を使う（番人 `tests/unit/pages/admin/vendors-scope-query.spec.ts`）。所属一覧の role がスコープ内ロール以外（SYSTEM_ADMIN 表示を含む）なら、権限 API も呼ばず部外者と同じく拒否する＝`useAdminScopeAccessCheck`。根拠 `docs/security/03_role_authority_model.md` §3.6。番人 `tests/unit/middleware/admin-scope-query.spec.ts`）。`key: adminScopePageKey`（`composables/useAdminScopePageKey.ts`）は current の種別＋ID ごとにページを作り直すためのもので、画面ごとに `scopeId` だけを監視して読み直す実装に頼らない（種別だけ変わると旧団体の表示のまま新団体へ保存できる。番人 `tests/unit/pages/admin/admin-scope-page-key.spec.ts`）。作り直しで入力が失われるため、未保存の確認を持つ `/admin/*` 画面は `useAdminScopeUnsavedGuard`（`composables/useAdminScopeUnsavedGuard.ts`）で離脱とスコープ変更（`changesAdminScopeQuery(to, from)` が true）の両方を確認する。Nuxt の自動インポートの `onBeforeRouteLeave` / `onBeforeRouteUpdate` はどちらも `beforeEach` に登録され併用すると同じ確認が 2 回出るため、画面で直接使わず vue-router 本体を明示 import した同 composable を通す（番人 `tests/unit/composables/useAdminScopeUnsavedGuard.spec.ts`）。i18n キーは 6 言語に入れる（`admin-menu-locale-parity.spec.ts`）。

### 範囲外・未公開機能への導線は共通部品を通す **【必須】**（CMP-261201-2347 A4-2）

先行リリースの閉鎖表（`constants/extendedScopeRoutes.generated.ts`）や機能別キー（`GATE_ROUTE_MAP`）の対象へ向く可能性があるリンク・タブ・カード・ナビ項目は、次の共通部品を通して出し分ける。閉鎖中・閉鎖状態が未取得（取得失敗を含む）・機能別キーが OFF の先には導線を出さない（押すと閉鎖表示・ダッシュボードへ戻される導線を作らない）。

| 用途 | 使う部品 | 禁止パターン |
|---|---|---|
| 単独のリンク | `<GuardedLink :to>`（`NuxtLink` のラッパ。不可ならリンクごと描かない） | 範囲外へ向く `<NuxtLink>` の直書き |
| 配列で並べる導線・囲み要素ごと消す場合 | `useRouteAvailability().filterAvailable(items, getPath)` / `isRouteAvailable(to)` | `matchGateKey`・`matchesExtendedScopeClosure`・`useFeatureFlagStore().isEnabled` を画面で組み合わせる判定 |
| リンク以外の範囲外要素（ボタン・取得処理） | `useExtendedScopeOpen()`（閉鎖状態が `open` のときだけ `true`） | `closureState` の直接参照 |

**LP（公開の紹介面: `/`・`/product`・`/use-cases/*`）は閉鎖中も範囲外の項目を隠さず、工事中の札（`<UnderConstructionBadge>`）を付けて押せなくする（`a[href]`・`button` を出さず `<div aria-disabled="true">` 等で描く。対象表は `utils/lpUnderConstruction.ts`）。アプリ内の画面は従来どおり隠す**（CMP-261201-2347 A4-5）。

`matchGateKey` を直接使ってよいのは定義元 `constants/featureGates.ts` だけ（番人 `tests/unit/composables/useRouteAvailability.single-entry.spec.ts`）。閉鎖状態は起動時プラグイン `plugins/extended-scope-closure.ts` が SSR・クライアントの両方で取る。詳細は `docs/features/early_release/README.md` の「A4-2」節。

### 操作の資格は BE の判定値を `useRoleAccess` 経由で使う **【必須】**（CMP-261020-1531 PR-A2）

BE の門と同じ判定値を `/me/permissions` が返す資格（`scopeAdminOrDeputy`・`canCreateVoteSession`・`canManageReservations`・`canManageConfirmable` など）は、画面・middleware・サイドバーでロールや権限名から組み立て直さず、`useRoleAccess()` が返す値を使う。`useRoleAccess` は API の値を優先し、明示的な false を代用の式で上書きしない。値を返さない旧 BE だけ代用の式を使う。取得結果を反映するたびに新しい値か null で上書きし、取得失敗・`invalidatePermissions()`（スコープ・本人の切替）では null に戻す（旧い true を残さない）。判定値は取得元スコープと組で持ち、`watchScope: false` でスコープが変わった後、再取得までは使わない（予約の `canManageReservationsFromApi`・クイック確認の `canManageConfirmable`。クイック確認はスコープが変わった時点で失効させ、元のスコープへ戻っても切替前の要求の応答でも復元しない）。

- クイック確認（確認通知）の資格は `useRoleAccess().canManageConfirmable`（BE の `canManageConfirmable` = `hasAdminOrPermissionInScope(…, "SEND_NOTIFICATION")`。旧 BE は `isScopeAdmin || (DEPUTY_ADMIN && can('SEND_NOTIFICATION'))`）。サイドバーは access `'confirmable-manage'` で判定し（`isSidebarItemVisible` の ctx `canManageConfirmable`。メンバーレンズ中は出さない）、middleware `confirmable-notification-guard` と回覧板画面の案内は同じ値だけで判定する（レンズを受け取らない）。番人 `SidebarModuleReachabilityIT` が分岐の文字列と位置（許可リストの後・ロール段より前）を照合する。
- テストで `useRoleAccess` をモックするときは、サイドバー・設定ハブが読む値（`canManageScope`・`canManageConfirmable` など）もモックに含める。

### 判断基準
- **同じコードが2箇所以上に出現したら共通化する**。コピペで済ませない。
- 共通コンポーネントが要件に合わない場合は、直書きせずコンポーネント自体を拡張する（props を追加するなど）。

## 3b. レスポンシブ / モバイル **【必須】**

- **タップターゲットは最小 44x44px**: `<button>` 等のインタラクティブ要素はヒット領域を 44x44px 以上確保する。アイコンの視覚サイズ（`text-xs` / `pi` のフォントサイズ等）はそのままでよく、`min-h-11 min-w-11`（`2.75rem` = 44px）＋ `flex items-center justify-center` でパディング側だけ拡大する。密集したアイコン列（通知の既読/スヌーズ、投稿カードのアクションバー等）はこのパターンで統一する。
  - デスクトップの視覚密度を崩さない範囲であればブレークポイント指定なしで適用してよい。タブバーの「＋」ボタンのようにチュラム（chrome）自体の高さが変わり密度が崩れる場合のみ `max-md:` を付けてモバイル限定にする。
- **横スクロール（横パン）禁止**: 390px 幅（iPhone SE 相当）でページ全体が横に伸びてはならない。flex の子要素には `min-w-0` を付けて縮小可能にし、本来横に伸びる要素（テーブル・タブ列・コード表示等）は自コンテナ内に `overflow-x-auto` を付けて横スクロールを閉じ込める。
- **ブレークポイント境界**: `md`（768px）を FE のモバイル/デスクトップの正の境界とする。レイアウト切り替え（サイドバーの折りたたみ等）の判定はこれに揃える。
  - 共通PrimeVue Button/InputText/Paginator/ToggleSwitchの操作領域は `main.css` の `screen`・767px以下で44pxを下限とし、768px以上と印刷には適用しない。ToggleSwitchは透明inputの領域を広げ、既存slider/handleの視覚サイズとchecked位置を維持する。領収書一覧の見出しと操作群は同じ境界で縦積みにし、長い翻訳と操作領域の合算による横はみ出しを防ぐ。
  - `main.css` の下限が効かない操作は各画面で確保する（CMP-261021-1344。2FA 画面で是正）: 単独で置くテキストリンクは `inline-flex min-h-11 items-center`、SelectButton は `:pt="{ pcToggleButton: { root: { class: 'min-h-11 min-w-11' } } }"`、Checkbox は文言を含む行全体を `<label for=… class="flex min-h-11 items-center">` にする、Password の `toggle-mask` は `#maskicon` / `#unmaskicon` スロットで `aria-label` 付きの 44px ボタン（`input-class="pe-12"` で入力欄の右余白を確保）に置き換える。
  - 寸法と通常操作の回帰は `tests/e2e/mobile/common-controls.spec.ts` を既存Smoke E2Eで検証する。API境界をstubしたviewport・mouse/keyboardの試験であり、モックなしの認可・自然導線・実タッチ確認は別途行う。
- **入力要素のフォントサイズは 16px 以上**: `<input>` / `<textarea>` 等の `font-size` が 16px 未満だと iOS Safari がフォーカス時に自動ズームする。Tailwind の `text-sm`（デフォルト14px）を入力欄に直接使わず、`text-base` 以上を使うか、`tailwind.config.ts` の `fontSize.xs` のように明示的に上書きされたスケールを使うこと。

## 4. ディレクトリ構成と責務 (Directory Structure)
| ディレクトリ | 役割・責務 |
| :--- | :--- |
| `components/` | 再利用可能なUI部品。機能単位のサブディレクトリで管理。 |
| `composables/` | 状態を持つロジック、および共通APIクライアント。 |
| `pages/` | ファイルシステムルーティングに基づく各画面。 |
| `layouts/` | 共通のページ外装。 |
| `middleware/` | ルートガード（認証チェック、ロール制御、モジュール有効化チェック）。 |
| `plugins/` | Nuxt プラグイン。グローバルエラーハンドラー等のアプリ初期化処理。 |
| `stores/` | Piniaによるグローバル状態管理。 |
| `utils/` | 状態を持たない純粋な関数（Helper）。 |
| `types/` | TypeScript型定義。`types/generated/` にOpenAPI Generator自動生成型を配置。 |
| `assets/` | CSSや画像などの静的リソース。 |

### 状態管理の使い分け
- **Pinia stores**: ログイン情報やカート情報など、アプリケーション全体で共有し画面を跨いで保持すべき状態に使用する。
- **Composables**: 各機能（ページ）に閉じたロジックや、その画面内だけで使う一時的な状態に使用する。
- **画面の開閉など、タブ内で保持すればよい UI 状態**: `useSessionOpenSections()`（sessionStorage）を使う。キーにスコープと userId を含め、別組織・別ユーザーで状態を混ぜない。SSR では読まず、ハイドレーション中は onMounted で、それ以外は setup で同期的に読む。
- 基本方針: **Composables を優先**し、グローバルな管理が必要になった時のみ Pinia を導入する。

## 4a. 描画方針（SSR と SPA）**【必須】**

> 原則の正本は `backend/.claudecode.md` §2。ここでは FE の実装規則を定める（2026-11-17 マスター確認）。

**方針: 未ログインで開ける公開ページ（LP、ログイン画面、ブログ、チーム紹介など。§10）は SSR。ログイン後の画面は、例外なく、ページ遷移をなるべく発生させない SPA に統一する。**（LP の SSR とログイン後の SPA 統一は 2026-11-17 マスター決定）

理由は2つある。サーバ側の描画では、ブラウザが持つ認証の情報（メモリ上のトークンと Cookie）を BE へ中継していないので、利用者を識別できない。また、ログイン後は画面を切り替えるたびに全体を読み直さないほうが速く、入力中の状態も失われない。

### 実装規則

- **アプリ内の遷移は `<NuxtLink>` か `navigateTo()` で行う。** `<a href>`、`window.location`、`location.reload()` でアプリ内の画面へ移らない（全体の再読み込みが起きる）。例外は、外部サイトへの遷移と、決済など外部から戻ってくる導線だけとする
- **スコープ配下の画面は「永続シェル」に載せる。** 親ルート（`pages/teams/[slug].vue`、`pages/organizations/[slug].vue`、`pages/villages/[id].vue` など）が `<NuxtPage />` とヘッダー・タブを持ち続け、子ルートだけを差し替える。子画面へ移るたびに親のデータを取り直さない
- **永続シェルの下に兄弟ルートを足すときは、親に `<NuxtPage />` が要る。** 無いと URL だけ変わって画面が変わらない
- **ページのルート要素は1つにする。** ページ遷移のアニメーション（`pageTransition`）は、ルート要素が複数だと遷移が止まる
- **ログイン後の画面のデータは、ブラウザ側で取得する。** 取得中はスケルトンを出す。サーバ側の描画で、認証が前提の中身を HTML に出さない
- **公開ページの SSR には、本人の情報を埋め込まない。** 本人の所属や権限に依存する表示は、ブラウザ側で認証を復元してから取得する
- **同じ画面の中の切り替え（タブ、表示モード）は、クエリか子ルートで表し、全体の再読み込みにしない**

### 現状と未整備の点

- `nuxt.config.ts` は SSR を有効にし、`/activities/**` など一部の経路に `ssr: false` を指定する。チームの請求設定は Nitro で閉鎖状態と旧 slug のリダイレクトを判定し、ブラウザ側で描画する（CMP-261221-0954）。ページ種別ごとの全体方針は `docs/refactoring/proposals/` の提案 P6 で扱う（台帳 CMP-261117-1026）
- 先行リリースの範囲外ルート（閉鎖表 `app/constants/extendedScopeRoutes.generated.ts`）は、`feature-gate.global.ts` が **SSR でも**閉鎖キーを公開フラグ API（`GET /api/v1/public/feature-flags`。匿名可）から取って判定し、閉鎖中は HTTP 404 の全画面表示（`error.vue` の `data.reason === 'FEATURE_DISABLED'`）を返す（先行リリース A4-1。`docs/features/early_release/README.md` の「A4-1」節）。`ssr: false` の経路でも 404 にするため、閉鎖表に当たるページ要求は Nitro のサーバー middleware（`server/middleware/extended-scope-closure.ts`）が先に判定する。SSR で取得できたら pinia の state でクライアントへ引き継ぎ、取り直さない。ルートの照合は大文字小文字を区別しない（vue-router に合わせる）。ほかの未公開機能（`GATE_ROUTE_MAP`）の判定は従来どおりクライアントだけで行う
- どのページを「公開ページ」として SSR の対象にするかの一覧は未整備である（`docs/testing/public-pages.md` として作る予定。台帳 CMP-261117-1026）。未ログインで開けるのは、`middleware: 'auth'` を付けていないページである。新しい公開ページを足すときは、SSR が要るか（検索エンジンに載せるか、共有時に見出しを出すか）を仕様書に書く
- **SSR とクライアントで同じ文字列を出す（hydration mismatch を出さない）。** 日時・乱数・クライアントだけの状態に加え、`Intl` の出力も実行環境の ICU の版で変わることがある（例: `formatRange` の区切り「–」の前後が Node の ICU 78 では細いスペース U+2009、ブラウザでは通常の空白）。公開ページで使う整形は `utils/localDate.ts` を通し、ICU の版で変わる空白はそこでそろえる（CMP-261216-1827。番人 `tests/unit/utils/localDate.spec.ts`）

### チーム配下画面の 403 / 404 表示（CMP-261124-0159）

- チーム詳細（`GET /teams/{slug}`）が **403** でも **404**（slug 移転の解決が不成立）でも、空表示にもトーストにもせず、共通部品 `ScopeNotFound` の中立な「見つかりません」を出す（権限の有無・存在の有無を示さない。CMP-261125-1108。2026-11-27 マスター裁定で、403 の理由を出す AC-0159-86・87 は取り下げ）。5xx・通信失敗は従来どおり再試行表示とトースト
- 親シェル `pages/teams/[slug].vue` の配下（`SHELL_SEGMENTS`）は親が一括で対応する。親は 403/404 の間 `<NuxtPage/>` を描かず、同じチームのシェル内遷移のたびにチーム詳細を再判定し、判定が終わるまで子ページを描かない
- シェル対象外の個別ページは、最初に `useTeamAccessGate(slug)` を通し、`state === 'ok'` になるまで本文の API を呼ばない。対象ページの一覧と対応状況は `frontend/tests/unit/pages/teamAccessLedger.ts`（`pages/teams/[slug]/**` と突き合わせる番人あり）。新しいページを足したら台帳にも足す。`onMounted` で本文を読み込む既存の書き方は、`useTeamAccessGate` が返す `onOk(fn)` に置き換える（403/404/判定中/通信失敗の間は呼ばれない）

## 5. API通信規約 (API Client & Fetch Settings)
Nuxt 3 標準の `ofetch` をベースにした共通クライアントを使用する。

- **書き込みは 1 画面で 1 つずつ**: 競合が壊れ方につながる書き込みは、進行中にほかの書き込みを始めさせない（詳細は表示版の節の単一進行）。

### 共通クライアント (`composables/useApi.ts`) の実装指針
- **Base URL**: `runtimeConfig.public.apiBase` から取得する。
- **Authentication**: リクエストヘッダーに `Authorization: Bearer <JWT>` を自動付与する（AuthStoreから取得）。
- **Method Usage**:
    - `useFetch` / `useAsyncData`: SSRが必要なページ初期データの取得に使用。
    - `$fetch`: ユーザー操作に伴うデータ送信（POST/PUT/DELETE等）に使用。
- **Error Handling**: 401 (Unauthorized) 発生時は Refresh Token ローテーション（後述）を試行し、復旧できない場合のみ認証ストアをクリアしてログイン画面へリダイレクトする。
- **SSR と認証の制約**: サーバー側の描画（SSR）では、ブラウザが持つ認証の情報（メモリ上のトークンと Cookie）を BE へ中継していない。**SSR で実行されるリクエストに認証の情報は付かない**。SSR は公開ページ（SEO目的。LP・ログイン画面を含む）にのみ使用し、認証が必要なページは SPA として動作させること（§4a）。

### `ofetch` インターセプターの活用
`useApi.ts` では `ofetch.create` で共通クライアントを生成し、以下のインターセプターフックを設定する:
- **`onRequest`**: `Authorization: Bearer` ヘッダーの自動付与（AuthStore からトークン取得）
- **`onResponseError`**: 401 受信時の Refresh Token ローテーション処理（下記フロー参照）、5xx 受信時のトースト通知

### 401 受信時の Refresh Token ローテーションフロー
Access Token の期限切れで 401 が返った場合、即座にログイン画面へ遷移せず、以下のフローで自動復旧を試みる:
```
1. 401 受信
2. Refresh Token で POST /api/v1/auth/refresh を呼ぶ
   ├── 'refreshed'（成功）→ 新しい Access Token + Refresh Token を保存（Cookie / in-memory）
   │                        → 元のリクエストを新トークンで自動リトライ + 先回りタイマーを再武装
   ├── 'auth_failed'（401/403。Refresh Token が無効・失効済み）
   │                        → AuthStore をクリア + /login?reason=session_expired へリダイレクト
   └── 'transient'（timeout / ネットワーク断 / 5xx）
                            → ログアウトしない（回線が遅いだけのユーザーを落とさない）
```
- **返り値は 3 状態**: `performTokenRefresh` は boolean ではなく `'refreshed' | 'auth_failed' | 'transient'` を返す。boolean だと「本物の認証失敗」と「一時的な失敗」が区別できず、回線が遅いだけのユーザーを誤ってログアウトさせてしまう
- **`auth_failed` の判定は 401/403**: バックエンドは無効な refresh_token に対し `AUTH_007` を **401** で返す（`GlobalExceptionHandler.ERROR_CODE_STATUS_MAP`。`docs/security/06` §7.5）。`400` も認証失敗として受理するが、これは旧 BE・旧モバイルクライアント互換の後方互換措置であり、新規実装が 400 に依存してはならない
- **二重リフレッシュ防止**: 複数リクエストが同時に 401 を受けた場合、リフレッシュ処理は1回だけ実行し、他のリクエストはその結果を待つ（Promise の共有パターン）
- **二重ログアウト防止**: `auth_failed` は「先回りリフレッシュ経路」と「401 interceptor 経路」の双方から同時に観測され得るため、ログアウトは `handleAuthFailureLogout()` の single-flight ガードを必ず経由する（`navigateTo` の二重発火を防ぐ）

### 先回り（proactive）リフレッシュ
`armProactiveRefresh()` が access_token 失効の 60 秒前にリフレッシュを発火し、背景ポーラーが 401 ノイズを出す前にトークンを新鮮に保つ。発火結果による分岐は上記 3 状態と対応する:

| 結果 | 挙動 |
|---|---|
| `refreshed` | 新しい失効時刻でタイマーを再武装する |
| `transient` | 30 秒後に再武装してリトライする（ログアウトしない）|
| `auth_failed` | **再武装せず**ログアウトする。リトライしても永久に回復しないため、再武装すると確実に失敗するリクエストを 30 秒おきに投げ続けるゾンビセッションになる |

タイマーは常に 1 本のみ武装し、SSR では張らない（`import.meta.client` ガード）。ログアウト時は `disarmProactiveRefresh()` で解除する。

### 型安全な API 呼び出し
OpenAPI Generator で自動生成された型を活用し、API レスポンスに型パラメータを付与する:
```ts
// composables/useTeam.ts
// useApi() は ofetch.create で生成したインスタンスを返す
// 呼び出しは $fetch と同じシグネチャ（第1引数: URL, 第2引数: オプション）
const api = useApi()

// GET
const data = await api<ApiResponse<TeamDetailResponse>>(
  `/api/v1/teams/${teamId}`
)
// data.data は TeamDetailResponse として型推論される

// POST
const created = await api<ApiResponse<TeamDetailResponse>>(
  '/api/v1/teams',
  { method: 'POST', body: createTeamRequest }
)
```

### API通信ロジックの配置ルール
- **`useApi.ts` の役割**: 共通の通信設定（BaseURL、認証ヘッダーの付与、共通エラーハンドリング、Refresh Token ローテーション）のみを記述し、特定のビジネスロジックを持たせない。
- **機能別 Composable への分散**: 具体的・機能的なAPI呼び出し（例：`fetchOrders`, `updateProfile` 等）は、各機能ごとの `composables/use[Feature].ts` に定義する。
- **理由**: `useApi.ts` が巨大な一枚岩（モノリス）になるのを防ぎ、機能単位でのテストやメンテナンスを容易にするため。

### APIクエリ文字列の共通化

通常APIのクエリは `utils/apiQuery.ts` の `buildApiQuery` を使う（`Record<string, unknown>`、null/undefinedのみ省略、空文字・0・falseを保持、`?`なし）。引数省略可のAPIは呼び出し側で `params ?? {}` を渡す。完成URLに空時の `?` を付けるかは各APIの既存契約を保つ。チャットの `chatQuery.buildQuery` は同関数の再公開。

フレンドAPIのように空文字を保持し非空時のみ `?` を付ける場合は `buildApiQuerySuffix` を使う。村・翻訳APIのように空文字も省略し非空時のみ `?` を付ける場合は `buildNonEmptyApiQuerySuffix` を使う（引数省略/null可）。村の `composables/village/villageQuery.ts` は既存名 `buildVillageApiQuery` で再公開する。配列は既存どおり `String` 変換し、変換失敗は伝搬する。Inboxの配列appendなど、異なる省略・配列規則のAPIへ一律適用しない。

### 表示版（`X-Extended-Scope-View`）を持つ API **【必須】**（CMP-261217-2355）

BE が範囲外の内容を隠して返す GET は、応答ヘッダで取得時の開閉（`OPEN`／`CLOSED`）を示す。部品は `composables/useExtendedScopeView.ts`。

- 版付きの関数は API composable に足し（`fetchWithView` で `{ data, view }` を返す。例: `getModuleCatalogWithView`）、既存の関数の返却型は変えない。
- 表示版はデータと同じ単位で持ち、保存に `extendedScopeViewHeaders(view)` で添える。古い要求の応答は捨てる。
- 受け取った表示版は `syncClosure(view)` に渡す（公開フラグと食い違えば強制で取り直す）。
- 保存の失敗は `extendedScopeRejection(error)` で判定し、開閉由来（409 `FEATURE_GATE_002`・400 `FEATURE_GATE_003`・403 `FEATURE_GATE_001`）なら `refreshClosure()` の後に取り直して知らせる。
- 画面の出し分けは、BE が絞る一覧では応答の表示版に、FE だけで隠す要素では `useExtendedScopeOpen()`（未取得・失敗は閉鎖側）に従う。
- 権限グループの画面は「ページ単位の単一進行」（`providePageFlight`）にする。書き込み（照合・取り直しを含む）の進行中は、ほかの書き込みの開始ボタンを無効にし、保存中のダイアログは閉じさせず入力欄も無効にする。保存状態を解くのは書き込みの完了だけ（`useSavingDialog`。入力や監視の変化では解かない）。並行させて競合を個別に直すより、並行させない。
- 一覧の取り直し（`load`／`refresh`／`reloadSince`）は、反映できたかを `ReloadResult`（`applied`／`discarded`／`failed`）で返す。`applied` 以外では照合・ロックの解除・書き込みをしない。送る直前の照合は `run` の `verify` に書く（照合の間に画面の破棄か `invalidate` があれば、`run` が送らない）。送ってよい前提（対象の行がある・同じ対象・操作権限がある）は、書き込みごとに `run` の `sendable` に 1 つの条件として渡す（型で必須。画面側に前提の監視を足さない）。表示中の情報（一覧・対象・権限）を取り直している間は送らない（`useViewWriteOperations` の `reloading`。型で必須で、`run` が全書き込みの前提に足す。保存ボタンも止める）。取り直し中には、ダイアログに値を渡している親（対象の行・操作権限）の取得状態も含める。送る直前の照合は、内容だけでなく選択肢の妥当性を決める属性（対象のロール・グループの対象ロールと制限）も開始時と比べる。失効した取得は共有ロックを書き換えない。`run` の結末は「未送信・成功・失敗または不明」で、ロックと印を書き換えるのは送信した場合だけ（送信前の中止は開始前の状態に戻す。照合で対象の値そのものが違うと分かった場合だけ、取り直すまでの印を残す）。取り直して得た対象の属性（ロールなど選択肢や判定に使うもの）は親の値より正とし、表示と判定の両方に使う。ダイアログの読み込みは「要るものをすべて取る → 取り終えた全体を 1 回確かめる（後の要求が無い・表示版と現在の開閉）→ 反映、合わなければ回数を限って取り直す」の 1 本にする（`fetchConsistent` の `fetcher` に取得をまとめ、途中の await ごとの確認を足さない）。「取っていない」と「取ったが居ない」は型で区別する。取り直して得た値は別の変数に持ち続けず「最後に成功した取得」の中に置き、取得元のスコープと親の取得世代を持たせて、どちらかが変われば使わない。権限グループは `utils/permissionGroupFingerprint` の指紋を `sameGroupContent` で比べる。指紋に入れるのは保存される内容だけ（同ファイルの許可リスト）で、表示版（開閉）から決まる属性は入れない。開閉で属性が変わったときは入力を持ち越し、必要な選択だけを調整して知らせる。選べるかを左右する入力（表示版・対象ロール・カタログ）のどれかで自動的に選べなくなって外れた選択は `utils/autoHiddenSelection` に記録し、閉鎖中に何を編集しても、どの理由で再び選べるようになっても、その時点で選択へ戻す（対象ロールの変更で外れた課金権限なども「自動で外れた」に入れる。これらの入力の変化は 1 つの watch から `adjustInput` を通す。開放を確認できない間の退避を戻すときは、退避した時点の記録も戻す。利用者が自分で外したものだけが保存で消えてよい。開放版の更新は BE が合成しないので、戻し忘れると既存の範囲外の権限が消える。自動調整は `adjustInput` の 1 か所だけで行う。番人 `tests/unit/pages/teams/permission-groups.view-retention.spec.ts`）。同意の基準は開いた時に初めて見た内容か利用者が選んだ（確定した）時点の指紋で、取り直し（再試行・照合を含むどの経路）でも書き換えない（書くのは 1 か所にする。内容が変わった分は再確認を求める）。差分の基準は `composables/useConsentBasis` だけで持ち、利用者の操作（選ぶ・送ろうとして食い違いが確定する）で必ずその内容へ進める。書き込みの結末と印の扱いは `useViewWriteOperations` の `MARKS`（結末 × hold の 1 つの表）で決め、持ち主のいない引き継ぎの印は成功・結果不明・照合の食い違いのときだけ作り、確定した拒否と送らなかった書き込みは前の印を保つだけにする（閉じた後の拒否を取り直すための、画面の破棄で消える印は残してよい）。失効した要求は新しい通信を始めない。「待ってから次を取る」連鎖は `useGenerationActivity` の `liveRequest` で `await live(() => 取得)` と書く（番人 `tests/unit/pages/permission-groups.chain.spec.ts`）。開いたダイアログを持つ画面の `useDialogRetention` は `loadError` 必須で、403・404 は入力を捨てる。権限グループの GET は一覧（`usePermissionGroupList`）か `useScopeFetch` を通し、403・404 は入力を捨てて操作可否を取り直す。応答を画面へ反映する直前（`await` の直後）に同期して失効を確かめ、確認と反映の間に `await` を挟まない。同じ取得の並行する GET は `utils/joinFetches` で束ね、権限喪失・操作不可・対象消失の確定を一時的な失敗より優先する（`Promise.all` を使わない）。確定した喪失は `onLost` でその時点に `usePermissionGroupList` の `losses` へ残し、表示版の不一致による再試行・後の取得で消さない（再試行のたびにフラグを戻さない）。ダイアログに「今の内容」として出すグループは、最新の一覧から ID で引く（`useRetainedRow`）。同意の比較基準にする開いたときの写しは別に持ち、表示に使わない。同意を記録するグループは、今の内容（`PermissionGroupContent`）を必ず出す。送り直すと重複ができる書き込み（作成・複製）の結果が分からないときは、拒否の確定と同じ文言・同じ再送導線にせず、利用者が明示的に選んだときだけ送る。その記録は排他のロックと分けて作成内容ごとに持ち（`composables/unknownCreations`）、一覧の内容や開き直しに関係なく確認を求め、その内容が送った後の一覧で確認できた・利用者が消した場合だけ解消する。一覧の 1 グループ（ID）で解消する記録は 1 件だけ（古い順）。解消に使えるのは、権限の集合が完全に一致すると確かめられた行だけ（`utils/permissionGroupFingerprint` の `fullPermissionNames` が null でない行）。範囲外の名前が隠れた行（`restrictedByExtendedScope`）は一致とも別物とも判定せず、記録を残す（別の管理者が開放中に作った同名・同ロールで範囲外も持つグループを、閉鎖中の一覧で自分の作成と取り違えない。番人 `tests/unit/pages/permission-groups.resend.spec.ts` の「名前が隠れた行を…」）。送る前から存在したグループは、それまでに取得した全部の一覧で決める（グループ一覧の取得は応答を `observeGroupList` に渡し、採用する一覧は `confirmAdopted` に渡して照合する）。記録は 1 件ずつ送ったときの対象ロールと権限を示す（`UnknownCreationRecord`。開放が確かめられないときは範囲外の名前を出さない）。記録はその利用者のセッションのもので、ログアウト（強制を含む）と利用者の切替では全部消し、前の利用者の応答が後から届いても作り直さない（`useAuthStore`）。同じ利用者のセッションの中では、スコープや画面を離れても消さず、そのスコープの画面にだけ出す（ページの読み込み直しでは残らない）。後から確認できた作成で成功の表示に切り替えるのは、今の入力が送った内容のままのときだけにし、違えば入力を残して知らせる（`onUnknownCreationConfirmed`）。権限グループの内容は `PermissionGroupContent` に表示版（`view`、必須）を渡し、範囲外の名前を出すかは部品側の 1 か所で決める。ID の入力は `utils/digitText` の `parseIdText`（半角・全角の数字だけ。NFKC は使わない）で読む。取り直しをまたいで残す未保存の入力は、取り直しが成功して照合されるか利用者が捨てるまで持ち続ける（呼び出し側の引数に頼らず、失敗・再試行・重なりでも引き継ぐ）。取り直しで選択中の内容が変わったら、その選択を取り消して知らせ、選び直すまで保存させない（付いたままの割当は外さない。開いたダイアログの対象が変わったら閉じて知らせる）。保存を止める条件には、利用者が画面上の操作で解消できる状態だけを使う（選び直せなくなった項目は変更を戻して知らせるだけにし、保存を止めない）。表示の分岐も同じで、復旧の操作がある状態をほかの表示に隠させない（優先順位は 1 か所にまとめる）。非同期の結果は、開始時の対象・親の行の世代・操作が今も有効かを確かめてから状態へ書く（失効した操作は知らせるだけ）。非同期の応答から得た識別子・状態（slug と ID の対応付け・所属・行ストアへの登録を含む）は、取得を始めたときのスコープが今も同じときだけ反映する。照合は `utils/captureScope`（最初の `await` の前に呼ぶ）を使う。別の方法でよい例外は次だけ: スコープ・対象の切替で必ず進む要求番号を比べる取得（`usePermissionGroupList` の `requestSeq`、割当・作成編集ダイアログの `requestSeq`、`useAdminScopeGuard` の `latestCheck`、`MemberTable` のメンバー一覧・帰省の予定・紹介プロフィール。切替の監視が番号を進めるので同じ照合になる）と、値を取得元のスコープと組で持ち、読むときにキーを比べるもの（`usePermissionGroupList` の `extra`、`MemberTable` の `listScope`。書き込みは取得元のキーで残るので混ざらない）。開いているダイアログを利用者の操作でなく閉じる・初期化するときは `useDialogDismissal` を通し、理由を知らせる（黙って閉じない。取得失敗の表示が出る場合と、利用者のキャンセル・移動・スコープ切替は除く）。入力の一部を自動で戻す・外すときは、直した後の入力全体が画面の操作で保存可能な状態に到達できるようにする（関連する項目も一緒に戻して知らせる。自動調整は 1 つの関数にまとめ、その出口で項目どうしの整合を取る）。送る入力は、画面に表示している選択肢にすべて含まれるものに限り（保存の可否と送信直前の両方で確かめる）、本来 0 件にならない選択肢が 0 件で返ったら取得の失敗として扱う。照合は一致・不一致・判定不能の 3 値にする。保存直前の照合の食い違いは `utils/classifyStaleBaseline` で分類し、画面は結果の `kind` だけで扱いを分ける（`target`: 割当・編集対象そのものの変更は入力を捨てて基準を取り直す。`groups`: グループの定義の変更は入力を持ち越して変わった分だけ選び直させ、削除はその分だけ外して知らせる。`unknown`: 持ち越して読めた時点で見直してもらう）。前提（割当・対象行・権限など）が分からないときは空や false とみなさず判定不能とし、保存させず、退避した入力は判定できるまで持つ（消すのは 1 つの関数に集約し、照合が確定したとき・利用者が捨てたときに限る。書き込みの結末が確定して初期化を知らせる場合を含む）。親の一覧は取得成功・取得失敗・取得中を区別して公開し、「対象の行が消えた」は取得成功のときだけ判定する（失敗は空の一覧にせず、一覧とダイアログに再試行を出す。`usePermissionGroupTarget`）。退避した入力と画面の選択を二重に持つときは、画面の選択を唯一の正として退避を追従させる（古い退避を優先しない）。保存中に届いた親の更新は、保存が解けた時点で操作の結末にかかわらず反映する。「保存中」を 1 つの真偽値で扱わず、送る前（照合中）・応答待ち・結末確定の段階で判定し（`outcomeSettled`）、入力を初期化してよいのは結末が確定したときだけにする（送らずに中止した場合は入力を残し、次の保存で照合し直す）。取得済みの内容を失敗の後も保つのは、行を取ったときの問い合わせ（スコープ・ページ・件数・絞り込み）が画面の表示条件と同じで、失敗が一時的（`isTransientLoadError`。許可リスト方式で、通信エラー・タイムアウト・408・429・5xx と `token_refresh_transient` だけ。認証の例外や未知の例外は含めない）なときだけにする。保った内容は最後の書き込みより後に取得したものに限って操作させる。書き込んだら（結果が分からない一時的な失敗を含む）手元の行に古い印を付け、その後に始めた取得を反映するまで操作を止め、取り直しに失敗したら全部の行を止めて再試行を出す（`MemberTable` の `rowStale`。一覧を空にする `usePermissionGroupList` はこの印を持たなくてよい）。書き込みの結末は「成功／送信前の中止／結果が分からない（`isUnknownWriteOutcome`: 応答なし・タイムアウト・5xx）／確定した拒否（4xx）」で扱い、結果が分からないものは `useViewWriteOperations` の共通の出口で対象と一覧を古い印にして取り直し、取り直せるまで同じ対象へ送らない（画面の `onFailure` に任せない）。結果待ちの印とロックの解除は、応答が画面に採用された（要求番号・世代・表示版の検査をすべて通って表示に反映した）時点でだけ行い、取得の成功だけでは行わない。権限グループの一覧は、取得を始めるときに番号（`nextLoadTick`）を控え、採用が確定したところで `confirmAdopted` に渡す（書き込みより後に始めた取得なら、どの経路でも解消する）。`fetchLatest` の `fetcher` は、採用しない応答には null を返す。書き込みの結果の分類は、サーバーが受け付けたかで決める（`isUnknownWriteOutcome`）。401 の後の認証更新の失敗は再送していないので未処理（拒否）として入力を保つ。読み込みの失敗の判定（`isTransientLoadError`）とは別の関数にする。押した操作が取り直しだけで終わるときは、`run` が理由を知らせる（無言で終わらせない）。メンバー 1 人の行への書き込みは画面をまたいで同時に 1 つまでで、モジュール共有のストア `useMemberRowWrites` の `beginMemberRowWrite` を通して始める（`run` では `row` にスコープ種別・分かる識別子（slug と数値 ID）・利用者を渡す。メンバーに書き込む経路を足すときも必ず通す）。成功と結果不明は同じストアに番号つきの印を残し、一覧はその監視で取り直す（一覧は `registerMemberList` で登録する。印はスコープごとに持ち、表示中のどの一覧も待っていないものは回収する）（画面の実体へのコールバックや emit を再同期の経路にしない。後から開いた一覧にも届く）。書き込み中と古い印は別の状態として両方を見る。403/404 は保たず `useScopeNotFound().markIfDenied` へ渡す。取得の 403/404 は経路ごとに呼び分けず、ダイアログの取得はすべて `useScopeFetch` の `scopeFetch` を通す（開く・取り直し・対象の行・送る直前の照合・権限カタログ）。チーム・組織の画面の一覧は `usePermissionGroupList` の `loadError`、メンバー一覧は `MemberTable` の取得の失敗で渡す。`markIfDenied` を通さない例外は次だけ: `/me/permissions` による操作可否の確認（補助取得。403/404 は閲覧専用にする）、メンバー一覧の紹介プロフィールと帰省の予定（補助の表示）、管理画面 `/admin/permission-groups` の一覧（画面の取得失敗の表示で示す）と照合（`markPage: false` で入力を捨てて取り直す）。ページや件数の切替が失敗したら表示条件を最後に成功した問い合わせへ戻し（再試行は失敗した条件を取り直す）、行は問い合わせが表示条件と一致するときだけ出して操作させる（`MemberTable` の `shownMembers`）。ダイアログ内の取得失敗の表示には、入力を残したまま再試行できる操作を必ず出す（`TeamDialogLoadError`）。後の取り直しが一時的に失敗しても取れている内容は消さず、読み込み直すまで保存させない。開いたままのダイアログが持つ一覧も `subscribeScopeWrites` で更新し、開くときに同じスコープの書き込みが進行中なら `pendingScopeWrites` で待つ。一覧の取得を始めた後に終わった書き込みは完了の通知の `mark` で比べて取り直す（残ったロックを見て取り直さない）。ロックの後始末は画面の寿命に依存させず `run` が行う（ロックには持ち主があり、持ち主が破棄されれば、どの段階で離れても印を残さない。解除の判定は「持ち主が破棄済みで応答待ちでない」の 1 つにし、段階ごとに分岐させない。持ち主の無い引き継ぎの印は、値を持つ画面が取り直すまで残す）。すべてのロックは ①書き込みの結末の確定 ②再取得の反映 ③持ち主の破棄・スコープ離脱 のいずれかで解放し、解放は `useViewWriteOperations` の共通の出口（`sweep`・`fetchLatest`）にだけ書く。対象の値を持つ画面が無い `write` のロックは持ち主が画面で、結果が分からないときは一覧の再取得を反映できた時点かスコープを離れた時点で解放する。持ち主の無いロックを作ってよいのは、解放経路が値を持つ画面の `fetchLatest` であるもの（`foreign`・`reloadOnSuccess: false` の `refetch`）だけ（対象キーごとに 1 件を超えず、失敗を繰り返しても増えない）。
- 進行中の表示は、結果が採用されうる要求にだけ結びつける。同じ役割の取得を引き継ぎ合う場合は `useLatestRequest`（待つ側は最後の要求だけを待ち、古い要求の完了は待たない）、再確認は `useGenerationActivity` の `begin` の `isCurrent()` で反映を絞り、役目を引き継ぐ取得の開始で `cancel()` する
- **書き込みの完了・結果不明の通知は、BE がその書き込みで変えるデータを表示しているすべての一覧に届ける**。権限グループ系は `composables/writeResync.ts` の対応表（`run` の `effect`）に足し、画面ごとに通知を書かない
- **「入力があるか」は打ち込み途中の値まで含めて判定する**。値の確定が blur・Enter まで遅れる部品（`InputNumber` 等）を、入力の有無で閉じる判定を持つ画面に使わない
- **同じスコープの排他は、どちらを先に始めても対称にする**。メンバー行の書き込みと全行の書き込みの組み合わせは `useMemberRowWrites` の表に足し、拒否するときは理由を知らせる
- **表示は判定できた事実だけを言い切る**。隠れている・取得できない権限があるときは「無い」「N 件」と断定しない（`permissionCountSummary`）
- 照合の根拠（権限・対象ロール）が片側でも読めなければ、指紋が一致していても `unknown` にして書き込まない（`isReadableFingerprint` を先に確かめる）。照合（`verify`）の `isLapsed` は照合が終わった時点で true になる（並行取得の残りは副作用を起こさない）
- ダイアログの入力を捨ててよいのは、対象が変わった・操作権限を失ったことが確定したときだけ（対応表は `useDialogDismissal` の `DISMISSALS`）。一覧や操作可否の一時的な失敗の間は、`useDialogRetention` で隠して入力を保つ
- 一時的な失敗で残ったロックは、次の取得の成功で必ず解く。一覧が値を持つロックは `confirmAdopted`（一覧の応答の採用。全画面共通の入口）が解き、値の変化の監視に解消を頼らない。一覧が値を持たないロック（メンバーの割当）は、親のメンバー一覧の取り直しの完了で読み直す
- 進行中・無効化などの UI の状態は、現在の世代（対象・要求番号・スコープ）の操作にだけ紐付ける（`composables/useGenerationActivity`。共有の件数や真偽値を通信の終了で戻す形にしない）。失効した取得は現在の操作を止めない（送った書き込みの応答待ちは取得ではないので、完了まで保存中のまま）。書き込みを送る前の待機（照合・前提の取得・取り直し・ロック待ち）は、条件が失効した時点（送信条件の崩れ・対象の切り替え・スコープの離脱・破棄）で `useViewWriteOperations` の `expire` を通して解く。保存中・進行中が操作を止めてよいのは、送った書き込みが応答待ちの間（と応答後の同じ対象の取り直し）だけ。応答後の取り直し（公開フラグ・一覧）の待ちも、スコープの離脱・破棄で解き、共有の進行を切替先へ持ち越さない（`useViewWriteOperations` の `run` は操作の全体を失効付きの 1 か所で待ち、例外は送った書き込みの応答だけ。`run` に別の待機を足さない。番人 `tests/unit/composables/useViewWriteOperations.lapse.spec.ts`）。モジュールで持つ状態への登録は `isClientRuntime()` のときだけ行う（SSR では破棄が走らない）
- 同意（再確認）を求めるときは、同意の対象の内容（変更後の権限一覧と前回との差分。隠れていて出せないものはその旨）をその場で見せる（`components/team/PermissionGroupContent`）。照合の案内文は分類（`target`／`groups`／`unknown`）と 1 対 1 で対応させ、対応表は `utils/classifyStaleBaseline` の `STALE_MESSAGE_KEYS` だけに置く。確かめられていないことを「変わった」と言わない
- 判定できない（`unknown`）照合は「変わった」と扱わない。入力を保持して送らせず、取り直しで確定してから分類に応じて扱う。失効した要求（スコープ離脱だけでなく、閉じて開き直す前・後の要求がある読み込み）は `markIfDenied` を含む副作用を起こさない（`useScopeFetch` の失効判定は必須引数）
- モジュールで持つ状態（購読・ロック・入力中の登録）は、クライアントでだけ登録する（SSR は破棄が走らず溜まる）。
- ダイアログや一覧の操作から書き込むときは `useViewWriteOperations` を使う。書き込みは必ず `run({ target, hold, write, onSuccess, onFailure, onFinish })` で行う（画面で書き込み API を直接呼ばない。番人 `tests/unit/pages/permission-groups.writes.spec.ts`）。開閉・対象切替で `invalidate()` し、古い応答で今の入力を書き換えない。同じ対象の応答を待つ間は `isWriting` でボタンを止める。`hold: 'refetch'` は画面が対象の値を持つ書き込み（編集・置き換え・削除）、`'write'` は値がどこにも無い追加の操作（複製）、`'foreign'` は画面が値を持たない対象の書き換え（管理画面のメンバーへの割当追加。値を持つ画面が取り直すまでロックを残す）。対象キーは `viewTargetKeys` で作る（文字列で組み立てない）。同じメンバーの割当を書き換える経路は、すべて `memberAssignment(スコープ, userId)` を使う。スコープを切り替えた後の成功・失敗は `run` が通知しない（ダイアログを閉じただけの失敗は知らせる）。保存中に届いた親の更新は、失敗の後に照合し直す。対象キー（スコープ種別・スコープ ID・対象種別・対象 ID）が `isLocked` の間は保存させず、書き込みの完了と最新の値の取り直しを待って初期化する。ロックがある対象の値を使う操作（作成・編集・複製・削除・割当）は、すべて `fetchLatest`（`settle`）を通して取り直せた値だけを使う（完了でロックが消えたことを「親の値が最新」とみなさない）。取り直しは `reloadSince` で行い、開閉の監視と同じ GET を重ねない。
- ダイアログを開くときの props の固定は、複数の props の反映がそろった後（監視は既定の pre。`flush: 'sync'` は使わない）に行う。書き込み・取り直しは開始時にスコープと対象を不変の値に固定し、待った後に props を読み直さない。切り替わった後は今の画面もロックも書き換えない（`scopeKey`）。入力を持つダイアログは `useInputRegistration` に登録し、どれかの入力中は一覧の取り直しを閉じた後に回す。
- 一覧を書き換える書き込みは `listScopes`（`groupListScopes`）で完了を知らせ、一覧側は `subscribeScopeWrites` で受ける。保存中に画面を離れて戻っても、古い内容のままにしない。1 件の値を取り直すために一覧の全ページを順に取らない。
- 全置換する書き込み（メンバーの権限グループ割当の PUT・権限グループの更新）は、`write` の中で送る直前に対象の今の値を 1 回取り直し、利用者が編集を始めた値と一致するときだけ送る。不一致・対象が見つからないときは `StaleBaselineError` を投げて送らず、再読込ボタンを出す。取得に失敗したときも送らない。取り直した表示版が編集開始時と違うときも送らず、表示版の拒否と同じ扱い（`ViewMismatchError`。知らせて取り直す）にする。古い画面の状態による上書きはこの照合で止める（ロックを最後の砦にしない）。
- ある対象の内容を使う別の操作（グループの割当・複製）は、対象の書き込み中と成功後の取り直しまで（`isBusy`）始めさせない。開いているダイアログは完了を待ち、対象を取り直してから操作させる。権限グループの一覧の取り直しは `usePermissionGroupList`（`load`／`refresh`）だけを通し、表示版を捨てる取得を作らない。
- 開いているダイアログの対象は、クリック時のコピーではなく、一覧の今の行を ID で引いた `computed` にする。行が消えたらクリック時の値へ戻さず、操作不能にして読み込み直しを出す。操作可否は一覧の取り直しと同じ取得で揃える（`usePermissionGroupList` の `extra`。チーム・組織は `fetchGroupsWithGrant`）。確認に失敗したら操作させない。対象の行が固定したページに無いときは、親の一覧を取り直す導線を必ず出す。
- 利用者が今いるスコープは `plugins/view-scope.client` の 1 か所で定める。書き込みは開始時と完了時のスコープが一致するときだけ通知する（スコープを持たないページへ移った場合も出さない）。画面ごとに切り替わりを数えない。
- 対象に未解消のロック（`isLocked`）があるまま、その内容を使う操作をしない。一覧を取り直し、見ていた内容と同じときだけ続ける。対象を変更・削除する操作（複製・削除）は共通の入口（管理画面の `withResolvedGroup`）を通し、確認ダイアログもその後に出す。

### API へ渡すスコープ ID は数値 **【必須】**（CMP-261126-1100）
- BE は slug（URL 識別子）を解決するのを、パスの **`/teams/{x}` `/organizations/{x}` 直後**だけに限る。クエリ（`?scopeId=` `?teamId=` `?organizationId=` `?scope_id=`）・ヘッダ（`X-Organization-Id`）・種類が変数のパス（`/scopes/${scopeType}/${scopeId}`、`/${scope}/${scopeId}`）に slug を送ると 400 になる（別テナントの同名スコープへ誤解決する越境を防ぐため）。
- API 関数のスコープ ID 引数は `number` にし、呼び出し側が画面の slug を数値 ID へ解決して渡す。解決は `useScopeNumericId()`（`resolveTeamNumericId` / `resolveOrgNumericId`。同一 slug は 1 回だけ解決。数値はそのまま返す）か、ページが既に持つ数値 ID を使う。解決失敗は握りつぶさずエラー表示にする。
- 画面のアドレス欄（`/teams/{slug}/...`）の slug は変えない。`/teams/${slug}/...` `/organizations/${slug}/...` のパスで API を呼ぶのは従来どおり可。
- 画面遷移用のクエリでも ID でない値（slug）を `scopeId` という名で運ばない（例: `?scopeSlug=`）。
- 静的番人 `tests/unit/guards/api-scope-id-numeric-guard.spec.ts` が、クエリ・ヘッダ・種類が変数のパスへ string 型の ID を送る箇所を検出する。BE が `String` で受けて自前で解決する API（ファイル共有・掲示板・タイムライン・ダッシュボード・ブログ）は範囲外（同 spec の `OUT_OF_SCOPE` に理由付きで列挙）。
- 番人の限界（静的・名前と型だけで判定するため素通りするもの）: ①型検査は noLib のため Nuxt の自動 import や外部型は unresolved になり、unresolved の値は式に `slug` を含むときだけ検出する（slug と名前に出ない string は見逃す）。②クエリ文字列を返すヘルパーの戻り値に入る ID は追わない（ヘルパーへ渡すオブジェクトだけ検査）。③`Number(x)` は x が `slug` 名・`route.params` 由来のときだけ「数値化したつもりの slug（NaN）」として違反にし、それ以外は数値化済みとみなす。限界の外は `useScopeNumericId` の単体テストとレビューで担保する。

## 6. コンポーネント設計 (Component Design)
- **SFC セクション順序**: `<script setup>` → `<template>` → `<style>` の順で記述する。`<script setup>` を先頭に置くことで、テンプレートで参照される変数・関数の定義を先に読める。
- **Template**: HTML構造は意味論的（Semantic HTML）に記述する。
- **Script**: `defineProps` および `defineEmits` を用いて、コンポーネントの入出力を型定義する。
- **Styles**: 原則 `<style scoped>` を使用。共通変数は `assets/css` から読み込む。
- **Line Limit**: 1つのコンポーネントが **300行** を超える場合は、ロジックを `composables` に、UIをサブコンポーネントに分割する。

## 7. セキュリティ (Security)
- **`/admin/*` ページの入口ガード（CMP-261121-2127）**: `pages/admin/` に置く SYSTEM_ADMIN 専用以外のページは、スコープの管理ロールを要求する入口ガードを必ず付ける。選択中スコープで判定するなら `useAdminScopeGuard(minRole)`、スコープ切替に依らず所属先で判定するなら `useAdminAnyScopeGuard(kind)`。最低ロールはページごとに決めて `docs/security/admin_pages_fe_guard_inventory.md` に記録する（BE の最低ロールは `docs/security/03_role_authority_model.md` に合わせる）。admin API は `scopeType`・`scopeId` が必須のため、スコープが決まる画面だけ付けて呼び、個人スコープでは API を呼ばず `PersonalScopeUnsupportedNotice` を出す。ガードは `{ ready }` を返すので、本文を `v-if="ready"` で隠し、初回読み込みは `whenAdminGuardReady(ready, load)` で判定後に走らせる（描画後に弾くだけだと権限なしでも admin API に届く）。所属一覧の取得失敗（`loadError`）のとき `ready` は false のままなので、`ready` だけで本文を隠すと空白のまま戻れなくなる。ガードの `loadError` を読んで失敗を表示し、`retry` で判定をやり直せるようにする（通れば `whenAdminGuardReady` の読み込みが走り、再読み込みなしで回復する。CMP-261225-0902。例: `/admin/permission-groups`）。予算管理（`/admin/shift-budget/*`）は BE が在籍＋BUDGET_VIEW で判定するため `useShiftBudgetViewGuard` を使う。番人: `tests/unit/middleware/admin-pages-guard.spec.ts`・`tests/unit/pages/admin/admin-guard-before-api.spec.ts`。
- **URL パスにトークンを載せるページ（CMP-261212-1303）**: 招待・共有・プレビューのように capability をパスで受けるページは、パラメータを `[token]` と名付ける（`[id]`・`[slug]` で受けない）。ページを足したら BE の `CapabilityUrlPaths` のルート表にも足す。CSP 違反レポートの URL からトークンを伏せる表で、漏れると番人 `CapabilityPageRouteCoverageGuardTest`（BE）が赤になる。詳細は `docs/security/03_security_headers_and_csp.md` §4.1。
- **XSS対策**: `v-html` は原則禁止。使う場合は `app/utils/sanitizeHtml.ts` の `sanitizeHtml()` を必ず通す（詳細: `docs/security/05_injection_and_input_validation.md` §2）。
    - 許可リスト方式。許可表の正本は `app/utils/sanitizePolicy.ts`。`class`・`id`・`data-*` は落ちる（Tailwind の `class` だけで画面を覆えるため）。本文の見た目は親要素からのスタイルで付ける。
    - サーバー（SSR）では `sanitizeHtml()` は空を返す。SSR で本文を出す画面は `htmlToPlainText()` を `{{ }}` で出し、mount 後に切り替える。
    - 消毒の試験は happy-dom ではなく実 Chromium（`tests/e2e/sanitize/`）で行う。
- **Validation**: フォーム入力は **Zod** と **VeeValidate** を併用する。Zod でバリデーションスキーマ（ルール）を定義し、VeeValidate の `useForm` 等に渡してフォーム管理を行う。Zod の `z.infer<>` を活用して TypeScript 型も抽出すること。
- **Environment Variables**: APIキー等の機密情報は `runtimeConfig` を介し、ブラウザに公開するもの（public）とサーバー側限定のもの（private）を厳密に区別する。

### 認証トークン管理ルール
- **保存先**: トークン（access / refresh）は **メモリ上（Pinia の AuthStore）にだけ**持つ。`localStorage` と `sessionStorage` には**トークンを保存しない**。`localStorage` に置くのは、利用者の情報（`currentUser`）と有効期限（`tokenExpiresAt`）だけである。ブラウザには、BE が発行する `HttpOnly`・`SameSite=Strict` の Cookie（`access_token` と `refresh_token`）が別に保存される。JavaScript からは読めない（2026-11-17 マスター裁可により、実装と `docs/features/F01.1_auth.md`・`docs/security/02_cookie_and_session.md` に合わせて改訂）。
- **起動時の認証復元**: `AuthStore` は初期化時に、`localStorage` から利用者の情報と有効期限を復元する。トークンの本体は復元しない。再読み込みの直後はメモリにトークンが無いが、API へは Cookie が送られるので認証される。有効期限が近ければ、Refresh Token ローテーション（§5 参照）で更新し、返ってきたトークンをメモリに載せる。
- **送信方法**: API へのリクエストは、すべて `credentials: 'include'` で送る（Cookie が付く）。メモリにトークンがあるときは、`Authorization: Bearer <token>` ヘッダーも付ける。BE は Bearer を優先し、無ければ Cookie の `access_token` を読む。この共通処理は `useApi.ts` にあり、各画面で書かない。
- **Cookie の扱い**: Web の認証は、BE が発行する `HttpOnly` の Cookie が担う。**FE のコードから認証の Cookie を読み書きしない**（`document.cookie` や `useCookie` でトークンを扱わない）。CSRF は、Cookie の `SameSite=Strict` と、FE と BE が同一オリジンであることで防ぐ（CSRF トークンは使わない）。そのため、FE と BE を別サイトに分けてはならない。ネイティブアプリ（将来）は Cookie を使わず、Bearer ヘッダーで認証する。
- **XSS対策との併用**: トークンを `localStorage` に置かず、Cookie を `HttpOnly` にすることで、XSS があってもトークンを盗み出しにくくしている。加えて、Access Token の有効期限を短く（15分）し、Refresh Token Rotation を併用する。
- **⚠️ 開発環境の罠（Refresh 用 Cookie は `SameSite=Strict`）**: `Authorization: Bearer` の他に、Refresh Token ローテーション用の `access_token` / `refresh_token` は BE から `SameSite=Strict` の Cookie としても発行される。SameSite の同一サイト判定はホスト名の文字列一致で行われるため、開発時にアプリを `http://127.0.0.1:3000` で開くと `http://localhost:8080` からの `Set-Cookie` が保存されない。ログイン直後は body のトークンが in-memory に載るため正常に見えるが、15分後の先回りリフレッシュ（`armProactiveRefresh`）が Cookie 送信できず 401 となり強制ログアウトされる。**dev サーバーの URL は必ず `http://localhost:3000` を使うこと（`127.0.0.1` は使わない）**。`nuxt.config.ts` の `devServer.host` を `'::'`（デュアルスタック bind）にしてあるため、`localhost` / `127.0.0.1` / `[::1]` のいずれで叩いても正常に 200 が返る。再発防止テスト: `frontend/tests/e2e/real/auth-cookie-origin.spec.ts`。

### フロント・バック間のバリデーション同期
- **方針**: バックエンドが提供する OpenAPI (Swagger) 仕様書を正（Single Source of Truth）とする。
- **自動生成の導入**: `openapi-zod-client` 等のツールを活用し、OpenAPI 定義からフロントエンド用の Zod スキーマを自動生成するワークフローを構築する。
- **目的**: 二重定義による実装漏れや、フロントとバックでのバリデーションルールの乖離を防止し、メンテナンスコストを削減するため。

## 8. 静的解析・フォーマッター (ESLint + Prettier)
- **ESLint**: TypeScript / Vue ファイルのコード品質チェックに使用する。バックエンドにおける Checkstyle に相当する役割。
    - **設定ベース**: `@nuxt/eslint-config` をベースに、本規約に合わせてカスタマイズする。
    - **主な検査項目**:
        - `any` 型の使用禁止（`@typescript-eslint/no-explicit-any`）
        - 未使用変数の検出（`@typescript-eslint/no-unused-vars`）
        - `v-html` の使用警告（`vue/no-v-html`）
        - コンポーネント命名の PascalCase 強制（`vue/component-name-in-template-casing`）
    - **CI 統合**: GitHub Actions の CI パイプラインに `npx eslint .` を組み込み、エラーがある場合はビルドを失敗させる。
- **Prettier**: コードフォーマットの自動統一に使用する。ESLint とはルールが競合しないよう `eslint-config-prettier` で Prettier 側を優先する。
    - **主な設定**: `semi: false`, `singleQuote: true`, `tabWidth: 2`, `trailingComma: 'all'`（Nuxt 3 コミュニティの標準に準拠）。
    - **保存時自動整形**: IDE（VS Code 等）の設定で保存時に Prettier を自動実行し、手動フォーマットの手間を排除する。
- **抑制**: やむを得ず規約に従えない箇所は `// eslint-disable-next-line ルール名 -- 理由` で1行単位で抑制すること。ファイル単位の `/* eslint-disable */` は原則禁止する。

### 設定ファイル一覧
プロジェクトルートに以下の設定ファイルを配置し、チーム全体で統一する。

**`eslint.config.mjs`**（Flat Config 形式）:
```js
import { createConfigForNuxt } from '@nuxt/eslint-config/flat'

export default createConfigForNuxt({
  features: { tooling: true, stylistic: true },
}).append({
  rules: {
    '@typescript-eslint/no-explicit-any': 'error',
    '@typescript-eslint/no-unused-vars': ['error', { argsIgnorePattern: '^_' }],
    'vue/no-v-html': 'warn',
    'vue/component-name-in-template-casing': ['error', 'PascalCase'],
  },
})
```

**`.prettierrc`**:
```json
{
  "semi": false,
  "singleQuote": true,
  "tabWidth": 2,
  "trailingComma": "all",
  "printWidth": 100,
  "endOfLine": "lf"
}
```

**`.prettierignore`**:
```
dist/
.nuxt/
.output/
node_modules/
types/generated/
```

### IDE 設定（フロントエンド）
開発者がコーディング中にリアルタイムでミスに気づけるよう、以下の IDE 設定を整備する。

#### VS Code
**`.vscode/extensions.json`**（推奨拡張機能）:
```json
{
  "recommendations": [
    "vue.volar",
    "dbaeumer.vscode-eslint",
    "esbenp.prettier-vscode",
    "editorconfig.editorconfig",
    "bradlc.vscode-tailwindcss"
  ]
}
```

**`.vscode/settings.json`**（ワークスペース設定）:
```json
{
  "editor.defaultFormatter": "esbenp.prettier-vscode",
  "editor.formatOnSave": true,
  "editor.codeActionsOnSave": {
    "source.fixAll.eslint": "explicit"
  },
  "[vue]": {
    "editor.defaultFormatter": "esbenp.prettier-vscode"
  },
  "[typescript]": {
    "editor.defaultFormatter": "esbenp.prettier-vscode"
  },
  "eslint.validate": ["javascript", "typescript", "vue"],
  "files.eol": "\n",
  "files.trimTrailingWhitespace": true,
  "files.insertFinalNewline": true,
  "typescript.tsdk": "node_modules/typescript/lib"
}
```

上記により、保存時に Prettier によるフォーマットと ESLint による自動修正が同時に実行される。

### pre-commit フック セットアップ手順
コミット前に ESLint / Prettier を自動実行し、規約違反がリポジトリに混入するのを防止する。

1. **依存インストールと Husky 初期化**:
```bash
npm install -D husky lint-staged
npx husky init
```

2. **`package.json` に prepare スクリプトを確認**（`npx husky init` で自動追加される）:
```json
{
  "scripts": {
    "prepare": "husky"
  }
}
```

3. **`.husky/pre-commit` を編集**:
```bash
npx lint-staged
```

4. **`package.json` に lint-staged 設定を追加**:
```json
{
  "lint-staged": {
    "*.{ts,vue}": ["eslint --fix", "prettier --write"],
    "*.{json,md,yml,css}": ["prettier --write"]
  }
}
```

5. **動作確認**: `git add` でステージしたファイルのみを対象にチェックが実行される。全ファイルを対象にしないことで高速性を維持する。

6. **新規開発者のオンボーディング**: `npm install` 実行時に `prepare` スクリプト経由で Husky が自動セットアップされるため、追加の手順は不要。

- **強制力**: フックのスキップ（`git commit --no-verify`）は緊急時のみに限定し、通常の開発では禁止する。

## 9. ドラッグ＆ドロップ (Drag & Drop)

コルクボード機能など、カードの自由配置が必要な画面では **`@vueuse/core` の `useDraggable`** を使用する。

- **採用理由**: Nuxt 3 / Vue 3 の Composition API と親和性が高く、リスト並び替えではなく**自由座標配置**に適している。SSR との相性も問題なし（`client-only` ラッパーを使用）
- **位置の保存**: ドラッグ終了時（`pointerup`）にのみ `PATCH /corkboards/{id}/cards/{cardId}/position` を呼び出す。ドラッグ中は CSS transform でリアルタイム移動させ、APIコールは行わない（過剰なリクエストを防止）
- **リスト並び替え**（TODO、シフト管理等）が必要な場合は `vue-draggable-next`（Sortable.js ベース）を使用する

```ts
// 使用例: コルクボードカードの自由配置
const cardEl = ref<HTMLElement | null>(null)
const { x, y, isDragging } = useDraggable(cardEl, {
  initialValue: { x: card.pos_x, y: card.pos_y },
})

// ドラッグ終了の検知: isDragging を watch し、true → false の変化で API を呼ぶ
// useDraggable の onEnd オプションはバージョンで API が不安定なため、watch を使う
watch(isDragging, (dragging, wasDragging) => {
  if (wasDragging && !dragging) {
    updateCardPosition(card.id, x.value, y.value)
  }
})
```

## 10. パフォーマンス (Performance)
- **LCP 目標**: SSR ページ（ブログ、チーム紹介等）は **LCP < 2.5s** を目標とする（README.md 記載の基準）。
- **NuxtImg**: 画像には `NuxtImg` モジュールを活用し、フォーマット最適化を行う。
- **Lazy Loading**: ページ下部の重いコンポーネントは `Lazy` プレフィックスコンポーネント（例: `<LazyHeavyChart />`）として読み込む。
- **チームTODOの初回取得**: 親の初回ゲートは認証済みTODO一覧に限りclient setup末尾で開始する。認証・同意待ち・ルート拒否・SSRの条件は省かない。親シェルの承認後に生成される `TodoListTable` のclient setupで開始し、表の初期描画を待たせない。組織は従来のmounted、SSRは取得なし。要求の世代・失敗回復・権限再確認は維持する。詳細: [`todo-initial-load.md`](../docs/development/todo-initial-load.md)。
- **`<ClientOnly>`**: SSR 不要なコンポーネント（チャート、地図、WebSocket 接続 UI 等）は `<ClientOnly>` でラップし、サーバー側レンダリングをスキップする。
- **SEO メタタグ**: SSR ページでは `useHead` / `useSeoMeta` を使用して `title`, `description`, OGP タグを設定する。SPA ページでも `useHead` で基本的な `title` を設定すること。
- **STOMP（WebSocket）接続の認証**: CONNECT ヘッダは `~/composables/stomp/stompAuth` の `buildStompConnectHeaders(accessToken)` で組み立てる。`Authorization: Bearer ${token ?? ''}` のような**空 Bearer の直書きは禁止**（トークンが無いときはヘッダを付けず Cookie 認証に任せる）。ERROR フレームは `x-error-code` を `handleStompErrorFrame` / `readStompErrorCode` で読み分け、`FORBIDDEN` / `INVALID_DESTINATION` は再接続を止めて「閲覧権限なし」、`UNAUTHENTICATED` は既存の `performTokenRefresh` で 1 回だけ更新して再接続（失敗時は `handleAuthFailureLogout`）、未知のコードは従来どおり自動再接続とする。匿名で成り立つ接続ではログアウトさせない。詳細: `docs/architecture/websocket_external_broker_valkey.md` §2.3.3。
- **型検査は分割して流す（`npm run typecheck`）**: 全体を1つの `vue-tsc` で検査すると old space 上限 8192MB に届く（OOM）ため、`scripts/typecheck/run.mjs` が検査対象を `app-1..M`（テスト以外）/ `unit-1..N`（`tests/**`（`tests/e2e` を除く）と `app/**` の同居テスト）/ `e2e` に分け、分割ごとに別プロセスで検査する。`.d.ts` と `.nuxt` の生成物は全分割に入る。**上限 8192MB は上げない**（`NODE_OPTIONS` の `--max-old-space-size` は子プロセスでは無視される）。
  - **閾値**: 各分割の全 GC 後の最大生存ヒープが上限の7割（5734MB）超で `::warning::`、9割（7373MB）超で失敗。指標が取れないときは `::warning::`。閾値と上限は環境変数では下げる方向にしか変えられない。
  - **分割数の増やし方**: 7割を超えたら `scripts/typecheck/shards.mjs` の `DEFAULT_COUNTS`（`unit` が N、`app` が M）を増やす。CI の matrix と番人は自動で追従する。手元の試行は `TYPECHECK_UNIT_SHARDS` / `TYPECHECK_APP_SHARDS` で上書きできる（CI では設定しない）。
  - **番人**（`scripts/typecheck/guard.mjs`。`npm run typecheck` は型検査の前に実行する。単独なら `npm run typecheck:guard`）: 生成した分割 tsconfig を読み、分割の和集合が `tsconfig.json` の対象と一致すること（漏れ・余分なし）、テストがちょうど1分割に入ることなどを検査する。回帰試験は `node --test scripts/typecheck/guard.test.mjs`。
  - **`declare module` / `declare global` は `.d.ts` に置く**: 分割すると、別の分割の `.ts` / `.vue` に書いた型拡張は見えない。`.d.ts` 以外に書くと番人が失敗する（例: `app/types/primevue-toast.d.ts`）。
- **型検査のメモリ**: 分割しても、型の総量が増えれば分割ごとの上限に近づく。数千行を超える生成データ・素材台帳を TS に置くときは `as const` を付けず `satisfies` か型注釈で受ける（要素ごとに readonly タプルとリテラル型が作られ、数百MB 単位でメモリを食う）。巨大な JSON を `import` しても推論型を使わない場合は、同名の `*.d.json.ts`（`allowArbitraryExtensions`）で必要な形だけ宣言する（例: `app/utils/ranch-development-*-manifest.d.json.ts`）。`*.d.json.ts` は実体を持たないので `nuxt.config.ts` の `ignore` で自動インポートの走査から外してある。

## 11. テスト (Testing)
- **基本ツール**: **Vitest** と **Vue Test Utils** を採用する。
- **テスト対象の優先順位**:
    1. **Composables**: 共通ロジック（`useApi.ts`, `useErrorHandler.ts` 等）
    2. **Zodバリデーション定義**: スキーマの正常系・異常系
    3. **Piniaストア**: 状態管理のアクション・ゲッター
    4. **UIコンポーネント**: 重要な操作フロー（フォーム送信、条件分岐表示等）
- **テストファイルの配置ルール**:
    - テストファイル（`.spec.ts`）は必ず対象ソースファイルと**同一ディレクトリ**に配置すること（例: `composables/useAuth.spec.ts`）。
    - 同一ディレクトリ内であっても、`__tests__/` などのサブディレクトリを作成してテストを分離することは**禁止**する。
    - プロジェクト全体でテスト配置のパターンを1つに絞り、ディレクトリ構造の迷いを完全に排除する。
- **E2Eテスト**: **Playwright** を将来的に導入予定。現時点では方針策定のみとし、プロジェクト成熟後に着手する。

## 12. トースト通知 (Toast Notifications)

API 通信結果のフィードバックやエラー通知に使用する共通パターンを定義する。

### 実装方針
- **`composables/useToast.ts`** に共通の通知 composable を実装する。
- 内部実装は **`vue-sonner`**（Nuxt 3 対応のトーストライブラリ）を使用する。ライブラリ変更時は `useToast` の内部だけを差し替える。
- 全ページ・全レイアウトで使えるよう、**`app.vue`** に `<Toaster />` コンポーネントを1箇所だけ配置する（`layouts/` に置くとカスタムレイアウトやエラーページでトーストが表示されないため）。

### 使い分け
| 種類 | 用途 | 例 |
|------|------|-----|
| **success** | CUD 操作の成功フィードバック | 「チームを作成しました」 |
| **error** | API エラー（5xx）、ネットワークエラー | 「サーバーに接続できません」 |
| **warning** | 注意喚起（操作に支障はないが確認が必要） | 「ストレージ容量が残り10%です」 |
| **info** | 副次的な通知（メール送信完了等） | 「確認メールを送信しました」 |

### ルール
- トーストは **自動消滅**（5秒）を基本とする。エラー系のみ手動で閉じるまで表示を維持する。
- 同一メッセージの重複表示を防止する（同じ内容のトーストが連続で出ないよう制御する）。
- トーストに**アクションボタン**（「再試行」「詳細を見る」等）を含める場合は、クリック後にトーストを自動で閉じること。
- **5xx のエラートーストは `useApi` が一元的に表示する**（業務コードの文言を含む。500ms 集約）。`handleApiError` は 5xx では表示せずエラーレポートのみ行い、4xx・業務コード・ネットワーク断を担当する（CMP-261125-1951。文言の解決規則は `utils/resolveApiErrorMessage.ts` を共有する）。
- 障害が続く間も 5xx トーストは1枚に置き換え、累計件数を出す（表示中に次の集約が確定したら前のトーストを `$toast.remove` で消す。life 経過後は累計をリセットする）。
- **ルートミドルウェア・初期化処理からのトーストは `useNuxtApp().$toast.add` をそのまま呼ぶ**。URL 直打ち（ハードロード）では初回ガードが `app.vue` の `<Toast>` の購読開始より先に走るが、`$toast`（`plugins/toast-provider.client.ts`）が `app:suspense:resolve` まで通知を保留して配信する。呼び出し側で `onNuxtReady`・`setTimeout`・`requestIdleCallback` による遅延を足さない（遅延の仕組みが分散すると、遅延を忘れた箇所だけ通知が消える。CMP-261013-0823。番人 `tests/unit/middleware/deny-toast-hard-load.spec.ts`）。

### スコープ子ページの 403/404 は「見つかりません」に寄せる **【必須】**（CMP-261125-1108）
チーム／組織の子ページ（`pages/teams/[slug]/**`・`pages/organizations/[slug]/**`）で、非所属・権限なし・不存在により**ページを成立させる主 API** が 403/404 を返したときは、トーストを出さず本文を共通の `ScopeNotFound` に置き換える。権限・所属・存在の有無を示唆しないためである。

- 子ページは主 API の catch の先頭で `if (markIfDenied(e)) return` とする（`useScopeNotFound()` は setup で呼ぶ）。403/404 なら `true` が返るので、トーストもエラー表示も出さずに終える。5xx・通信断は `false` が返るので従来どおり汎用エラー／トーストで扱う
- API エラーを介さずに非メンバーと判明した場合（権限情報から判定する等）は `markDenied()` を使う。`notFound` へ直接代入しない
- 本文の置き換えはシェル（`pages/teams/[slug].vue`・`pages/organizations/[slug].vue`）が行う。シェルはマウント時・パス変更時に `reset()`、アンマウント時に `releaseOnUnmount()` する（シェルは slug ごとに別インスタンスで、スコープ切替・ブラウザバックでは新しいシェルと子ページの setup が古いシェルの破棄より先に走る。破棄時に無条件で `reset()` すると新しい子ページの 403 を捨てるため、自分の後に別のシェルが `reset()` していないときだけ下ろす）。`reset()` は世代を進め、それ以前に setup した画面の `markIfDenied` を失効させる（遷移後に届いた古い 403 が遷移先を置き換えない）。クエリだけの変更（ブラウザバックを含む `route.fullPath` の変化でパスは同一）では世代を進めず `clear()` で下ろすだけにする（再マウントされない同一ページの取り直しが 403 なら、現世代のまま立てられるようにするため）
- ルートミドルウェア（`org-role-guard` 等）がページの描画前に非所属・権限なし・不存在（権限情報の 403/404 を含む）と判明させた場合は、トースト・リダイレクト・`createError` を出さず `setRouteDenied(to.path, true)` でルートを拒否する（許可なら `false` で解除）。シェルはそのパスで子ページを描画せず ScopeNotFound を出す。5xx・通信断は従来どおり 503 のフルページエラー
- シェル自身のスコープ詳細が 403/404 のときは、補助取得（所属チーム・上位/下位組織・フォロー状態等）を呼ばない（トースト・エラー報告を出さない）
- **補助 API**（安全側フォールバックの設定取得、件数バッジ、任意の付帯情報等）と**操作系**（作成・更新・削除）の 403/404 は対象外。ページ全体を置き換えず、従来の扱いのままにする。複数の主取得で認可が異なる場合（例: 一部だけ機能フラグを要する）は、全取得が 403/404 のときだけ寄せ、それ以外は部分表示にする
- シェル外（独立管理画面・公開ページ等）でも使う部品は、既定では寄せない。シェル配下の子ページから使うときだけ `scopeNotFoundOnDenied` prop で有効化する

---

## 13. エラーレポート (Error Reporting)

アプリケーション全体で発生した予期せぬエラーをユーザー経由で開発者へ通知するための仕組みを設ける。

### グローバルエラーハンドラーの設置

**`plugins/errorHandler.client.ts`** にクライアント専用プラグインを作成し、以下2つのエラーソースを捕捉する。

**注意**: エラーハンドラーのコールバックは Vue の `setup()` コンテキスト外で実行されるため、composable を直接呼び出せない。プラグイン初期化時に composable のインスタンスを取得し、コールバックではそのインスタンスを参照する。

```ts
export default defineNuxtPlugin((nuxtApp) => {
  // プラグイン初期化時（setup コンテキスト内）に composable を取得
  const errorReport = useErrorReport()

  // Vue コンポーネント内の同期・非同期エラー
  nuxtApp.vueApp.config.errorHandler = (error, instance, info) => {
    errorReport.capture(error, { context: info })
  }

  // Promise の未処理 rejection（fetch失敗等）
  window.addEventListener('unhandledrejection', (event) => {
    errorReport.capture(event.reason)
  })
})
```

### `useErrorReport` composable

**`composables/useErrorReport.ts`** に実装する。

- **`capture(error, meta?)`**: エラーを受け取り、エラー報告バッジ（`ErrorReportDialog.vue`）を表示状態にする。詳細は自動展開せず、利用者が選択した場合だけ展開する（CMP-260920-1042）。自動収集情報（エラーメッセージ・スタックトレース・URL・UA・タイムスタンプ）を内部 state に保持する。
- **`submitComment(userComment)`**: 利用者が詳細パネルで入力した任意の追加コメントを `POST /api/v1/error-reports` へ送信する。エラー情報は `capture` 時に自動報告し、追加コメントの送信後は詳細パネルにお礼を表示して閉じる。
- **エラー連鎖の防止**: `capture` 内でさらにエラーが発生した場合は `console.error` に留め、再帰的なパネル表示を行わない。

### `ErrorReportDialog.vue` コンポーネント

- **`app.vue` の `<ClientOnly>` 内に単一インスタンスを配置する**。layoutにも置くと二重表示になり、default layoutだけに置くと認証・公開ページで報告UIが欠落する。
- エラー発生時は右上の44x44pxバッジだけを表示し、利用者が選択した場合のみ詳細パネルを展開する（CMP-260920-1042）。画面全体を覆うモーダルや自動展開で主要操作を塞がない。
- `Teleport` で `<body>` 直下に描画する。バッジと詳細パネルは右上（`top-20 right-4`）に置き、右下の操作領域を避ける。
- 自動報告と任意の追加コメント送信を維持する。エラー報告状態は `useErrorReport` が保持し、layoutの切替で報告UIを重複させない。
- エラーの技術的詳細（スタックトレース等）はユーザーに表示しない。

### 送信データ仕様

| フィールド | 取得方法 |
| :--- | :--- |
| `error_message` | `error.message` |
| `stack_trace` | `error.stack`（先頭2,000文字） |
| `page_url` | `window.location.href` |
| `user_agent` | `navigator.userAgent` |
| `user_comment` | ユーザー入力（任意） |
| `user_id` | AuthStore から取得（未ログイン時は null） |
| `occurred_at` | `dayjs().format('YYYY-MM-DDTHH:mm:ss')` — JST 前提のタイムゾーンオフセットなし ISO 8601 文字列（`.claudecode.md` §20 日時統一規約に準拠。`toISOString()` は UTC になるため使用しない） |

### 注意事項
- エラーレポートの送信エンドポイントは認証不要（`POST /api/v1/error-reports` は公開）。ただしレート制限をバックエンドで実施する。
- **バックエンド設計書**: `docs/features/F12.5_frontend_error_tracking.md` を参照。レート制限（IP単位10回/分）、エラーメッセージ正規化による重複集約、リグレッション検知（RESOLVED→REOPENED）、既知の不具合バナーAPI（`GET /api/v1/active-incidents`）、X-Request-Id 相関などの仕様が定義されている。

## 14. メール送信フィードバック (Email Send Feedback)

**メールを送信するすべての操作は、送信完了を画面でユーザーへ通知すること。**
APIが 200/201/202 を返した時点で、以下のルールに従いフィードバックを表示する。

### 表示方針

| 状況 | UIパターン | 理由 |
|------|-----------|------|
| フォーム送信後にページ遷移しない（例: パスワードリセット申請） | **インラインメッセージ**（フォームの下部に差し込む） | トーストより視線が近く、次のアクションを促しやすい |
| フォーム送信後にページが切り替わる（例: 会員登録完了画面） | **専用の完了ページ**またはページ上部のバナー | 送信先や有効期限を詳しく伝えられる |
| 操作中に副次的にメールが送られる（例: OAuth衝突時） | **トースト通知**（画面上部または下部） | 主要フローを妨げずに通知できる |

### メッセージに含める情報

1. **送信先メールアドレス**（マスクせず表示する。ユーザー自身が送信先を把握できることが優先）
2. **有効期限**（例: 「24時間以内に」「30分以内に」）
3. **次のアクション**（例: 「メール内のリンクをクリックしてください」）
4. **届かない場合の対処法**（例: 「メールが届かない場合は迷惑メールフォルダを確認するか、再送信してください」）

### 再送信ボタン

- 「再送信する」ボタンを提供するフローでは、**送信後60秒間はボタンをdisabledにしてカウントダウンを表示**する。
  - 連打による過剰リクエストを防ぎつつ、ユーザーに待機が必要であることを伝える。
  - カウントダウン終了後にボタンをアクティブに戻す。

```vue
<!-- 再送信ボタンの実装例 -->
<script setup lang="ts">
const cooldown = ref(0)
const canResend = computed(() => cooldown.value === 0)
let timer: ReturnType<typeof setInterval> | null = null

const handleResend = async () => {
  try {
    await resendVerificationEmail()
    cooldown.value = 60
    timer = setInterval(() => {
      cooldown.value--
      if (cooldown.value <= 0) {
        clearInterval(timer!)
        timer = null
      }
    }, 1000)
  } catch {
    // useErrorHandler 等で通知（クールダウンは設定しない）
  }
}

// コンポーネントアンマウント時にインターバルをクリーンアップ
onUnmounted(() => {
  if (timer) clearInterval(timer)
})
</script>

<template>
  <button :disabled="!canResend" @click="handleResend">
    {{ canResend ? '再送信する' : `再送信まで ${cooldown}秒` }}
  </button>
</template>
```

### 各フローの表示例

| フロー | 表示メッセージ例 |
|-------|----------------|
| 会員登録 | 「確認メールを user@example.com に送信しました。24時間以内にメール内のリンクをクリックして登録を完了してください。」|
| 確認メール再送信 | 「確認メールを再送信しました。届かない場合は迷惑メールフォルダをご確認ください。」|
| パスワードリセット申請 | 「パスワードリセット用のメールを user@example.com に送信しました。30分以内に手続きを完了してください。」|
| メールアドレス変更 | 「確認メールを new@example.com に送信しました。24時間以内にメール内のリンクをクリックして変更を完了してください。」|
| OAuth衝突（統合確認） | 「このメールアドレスには既存のアカウントが存在します。連携承認メールを user@example.com に送信しました。メールを確認してください。」|

---

## 15. 国際化 (i18n)

UI に表示する文字列は **直書き禁止**。必ずロケールファイル（`app/locales/{ja,en,zh,ko,es,de}/*.json`）に追加してから `$t('key')` / `t('key')` で参照する。デフォルトロケールは `ja`。対応言語は日本語・英語・中国語（簡体）・韓国語・スペイン語・ドイツ語の 6 言語。

**PrimeVue 既定文言**（aria-label・日付・ページ送り等）は `app/utils/primevueLocales.ts` で 6 言語の完全辞書として管理し、`plugins/primevue-locale.ts` が `i18n.locale` に追従させる（SSR 対応）。`app/error.vue` の文言は `common.json` の `error_page.*`。

**初回の辞書登録**（CMP-261231-1932）は `plugins/i18nInitialMessages.client.ts` の宣言 hook で扱う。最初の `i18n:beforeLocaleSwitch` の対象言語だけ、実際の merge 時点でも辞書が空なら、vue-i18n と同じ `@intlify/shared.deepCopy` で plain object にコピーしてから公開 `setLocaleMessage` で登録する。既存訳があれば元の merge を使う。依存更新時は、直接依存の `@intlify/shared` と vue-i18n が同じ版のコピー処理を使うことを確認する。対象を呼んだ直後、未到達なら `app:created` / `app:error` で元の関数へ戻し、他 plugin による上書きは戻さない。`no_prefix` では後続も `initialSetup=true` になり得るため、app 単位で一度だけ適用する。SSR・言語切替・HMR・フォールバックの処理と辞書登録リストは維持する。空辞書の参照は初回登録で置き換わるため、初期化前に `getLocaleMessage` の返却値を保持せず、翻訳 API または辞書を取得する Vue watch を使う。Nuxt i18n / vue-i18n の公式実装が空辞書への Proxy 経由のコピーを不要にし、初期化・既存訳・切替・SSR の回帰と実測を通ったら、この限定処理を撤去する。

### ロケール別フォーマット関数を呼ぶ際の注意

`toLocaleDateString` / `toLocaleString` / `Intl.DateTimeFormat` 等にロケールを渡す場合、`useI18n()` から取り出した `locale` は `WritableComputedRef<string>` なので、**必ず `locale.value` を渡すこと**。`locale` をそのまま渡すと実行時に `Ref` オブジェクトが toString されて `[object Object]` となる、または `RangeError: Invalid language tag` を投げる恐れがある。

```ts
// NG — locale を直接渡している（実行時エラーのリスク）
const { locale } = useI18n()
date.toLocaleDateString(locale, { weekday: 'short' })

// OK — locale.value を渡す
const { locale } = useI18n()
date.toLocaleDateString(locale.value, { weekday: 'short' })
```

また、`'ja-JP'` などロケールをハードコードしないこと。ユーザーの言語設定に追従させるため、必ず `locale.value` を使用する。

### 日時の表示整形は共通関数を使う（自前で整形しない）**【必須】**

画面に出す日付・時刻・期間の整形は **`useDatetime()`**（`app/composables/useDatetime.ts`）と純関数群 `app/utils/localDate.ts` に一本化する。両者は現在の UI ロケールとユーザーTZ（`authStore.user.timezone`）に従う。**曜日配列・`m月d日`・`YYYY/MM/DD` 文字列の組み立て・「〜」の直書きを画面側に書いてはならない**（ロケールごとの書式が二重管理になり、ja 以外で日本語が残る。緊急休業 CMP-261104-0335 の実例）。

| 用途 | 使うもの |
|---|---|
| 瞬間（ISO-8601）の日付／日時／時刻 | `formatDate` / `formatDateTime` / `formatTime`（ja は `YYYY/MM/DD`・`YYYY/MM/DD HH:mm`・`HH:mm`、他言語は各言語の数値書式） |
| 暦日（`yyyy-MM-dd`）の曜日付き表示・範囲 | `formatCalendarDay` / `formatCalendarDayRange`（UTC 暦日として扱うので西側TZでも前日にならない。`new Date('YYYY-MM-DD')` を直接読まない） |
| 時刻（`HH:mm[:ss]`）の範囲（秒は出さない） | `formatTimeRange` |
| 範囲の区切りを画面で出す必要がある場合 | i18n キー（例: `emergency_closure.label.range_separator`）。直書きしない |

足りない書式は画面に自前実装せず、共通側（`utils/localDate.ts` の純関数 + `useDatetime` の薄いラッパ）に足す。

### 日本語の直書きを増やさない番人

`tests/unit/i18n/vue-no-hardcoded-japanese.spec.ts` が、`app/` 配下の全 `.vue` の日本語直書きを数え、`vue-hardcoded-japanese-baseline.json`（1ファイル1行、template と script は別の列）と比べる。**増えたら赤**。減ったのに基準値を下げていないときは、赤にせず警告を出す（番人を知らない PR が直書きを減らして main に入ると、無関係な PR まで赤になるため）。基準値に無いファイルは0件とみなすので、新しい画面に直書きは入れられない。画面ごとの直書き検査を新たに作らない。

| 項目 | 基準 |
|---|---|
| 数える単位 | 仮名・漢字を含むテキストノード、静的属性、文字列リテラル、テンプレートリテラルをそれぞれ1箇所とする。行数ではない |
| template | 本文、属性（`label` / `placeholder` / `aria-label` 等の種類を問わない）、`{{ }}` とディレクティブの式の中の文字列 |
| script | トースト・選択肢・確認文言・例外の文言など、すべての文字列。文言を template から script へ移しても増加として出る |
| 数えない | コメント、`<style>`、`console.*` と `captureQuiet` の引数（開発者向けログ）、`handleApiError` の第2引数（報告用の context。画面に出る第3引数は数える）、「・」「〜」など記号だけの文字列 |
| 正当な日本語 | `vue-hardcoded-japanese-allowlist.json` に、ファイル・文字列・理由を1件ずつ載せる（例: 言語の自称「日本語」）。未翻訳の文言は載せない。使われなくなった行は警告が出るので消す |
| 対象外 | `.ts`（composable・utils 等）の文言。`$t()` を使う規則は同じなので、レビューで見る |

- **赤（増えた）**: 表示された行の文言をロケールファイルへ移す。基準値を手で上げない。
- **警告（減った）**: 次を実行し、基準値の差分を同じ PR に含める。この更新は下げるだけで、増えた分は取り込まない。自分が減らしていないファイルが混ざってもよい。下げ忘れの間は、その件数までの直書きの戻りを検出できない。

```bash
HARDCODED_JA_BASELINE_LOWER=1 npx vitest run tests/unit/i18n/vue-no-hardcoded-japanese.spec.ts
```

- 基準値の JSON が main と競合したら、main の版を採ってから上のコマンドを実行し直す。
- この番人は merge queue では走らない。下げ忘れの残るファイルに、片方の PR が直書きを足し、もう片方が基準値を下げると、両方入った後の main が赤になりうる。赤になったら、足した側の文言をロケールへ移す。
- `.vue` を改名・移動したときだけ、基準値の行のパスを手で書き換える（件数は変えない）。
- 件数が同じままの文言の差し替え（1つ消して1つ足す）は検出できない。レビューで見る。

### i18n ファイル追加時のガードレール

新規ロケール JSON（例: `app/locales/ja/xxx.json`）を追加した際は、**必ず `nuxt.config.ts` の `i18n.locales[*].files` 配列にも登録すること**。登録漏れがあると `@nuxtjs/i18n` の lazy loading 機構が該当ファイルを一切ロードせず、UI にはキー文字列そのまま（例: `shift.index.title`）が表示される。この不具合は lint / unit test / backend CI では検出されない性質のため、機械的なチェックが効かない。

新規追加時の確認手順:

1. **6 言語すべて**（ja/en/zh/ko/es/de）に同じファイル名で JSON を配置し、各言語にその言語の訳を入れる（ja 以外に日本語を置かない。キー集合・プレースホルダ・複数形区切りも ja と揃える）。番人 `tests/unit/i18n/locale-no-japanese-residue.spec.ts` が CI で日本語の残存と構造の不一致を検出する。意図的に日本語を残す値（例: API へ日本語のまま送る入力例）は `tests/unit/i18n/locale-residue-allowlist.json` に理由付きで載せる。
2. `nuxt.config.ts` の各ロケール定義の `files:` 配列にファイル名を追加する（6 箇所）。
3. `npm run dev` で該当画面を目視し、キーが実テキストに解決されていることを確認する。

---

## 16. 日付入力（DatePicker）**【必須】**

日付・日時の入力欄は PrimeVue の **`<DatePicker>` を使う**。`<Calendar>` は PrimeVue 3 時代の名前で、v4 では `DatePicker` を継承した非推奨エイリアス（マウント時に `console.warn` を出す）にすぎない。新規に書かないこと。

### 手入力（キーボード入力）は共通パッチで担保されている

PrimeVue 4.5.4 の `DatePicker` には、**キーボードで日付を打つと桁が落ちる**欠陥がある（CMP-260910-1557）。

- 入力欄は `<InputText :defaultValue="inputFieldValue">` として描画され、`InputText` 側は `:value="d_value"` で DOM を完全制御している。
- 1打鍵ごとに `onInput` がモデルを更新すると `inputFieldValue`（ゼロ詰め済みの整形文字列）が変化し、**利用者が打っている途中の文字列が整形済み文字列で上書きされる**。さらに `DatePicker` の `updated()` が打鍵前のキャレット位置を復元するため、桁がずれた位置に次の文字が入る。
- 結果、`2026/09/30` と打つと `2026/09/03` が**無警告で保存される**（途中表示は `2026/09/003`）。

この欠陥は `app/plugins/primevue-datepicker-manual-input.client.ts` が `primevue/datepicker` のコンポーネント定義そのものにパッチを当てることで、**アプリ内の全 `<DatePicker>` に一括で効く**。実装は `app/utils/primevueDatePickerManualInput.ts`。

したがって:

- **画面ごとに `@input` を握って自前で整形し直すなどの個別対処をしないこと。** 共通パッチと二重に DOM を書き換えると再び桁ずれる。
- パッチは区切り文字も正規化するため、`dateFormat` が `yy/mm/dd` の欄に `2026-09-30` や `２０２６年９月３０日` と打っても受理される。
- 正規化は `selectionMode` を見て、**日付どうしの区切り**（範囲選択の ` - `、複数選択の `,`）で一旦分割してから各日付を個別に処理する。これをしないと `dateFormat="yy/mm/dd"` の範囲選択で `2026/09/01 - 2026/09/30` の ` - ` まで `/` に置換され、`parseValue()` が終了日を分割できず**モデルが無警告で更新されなくなる**。範囲選択の日付欄を新設する場合も画面側の対処は不要だが、この分割規則は PrimeVue の `parseValue()` 実装に追随させること。
- 保存フォームでは `isAcceptedDatePickerManualInput(event)` で最後の手入力の成否を確認できる。無効・途中入力は、フォーカスを外したあとも保存を止めて入力欄にエラーを出す。次の有効入力、明示的な消去、カレンダー選択でエラーを解除する。
- PrimeVue を更新した際は `tests/unit/components/datepicker/manualInput.spec.ts` が回帰の番人になる。上流が修正されたらパッチを外し、このテストだけ残すこと。
