# F10.1.1 / 01: 管理コンソール ルート設計・既存ルート再編

> **ステータス**: 🟢 設計完了
> **最終更新**: 2026-06-17
> **関連**: [README.md](./README.md) / [04_security_authorization.md](./04_security_authorization.md)

本書は L2/L3 管理コンソールのルート構成、各セクションの画面要件、既存の散在ルート（トップ直下の `reservations`/`budget`/`payments`/`matching`/`shifts`・`member-*`・`settings/*`）の取込・再編マッピングを定義する。

> **偵察に基づく事実確定（2026-06-17）**: ルートパラメータは全て **`[slug]`**（`[id]` ではない）。既存のトップ直下ルートは `teams/[slug]/reservations.vue` / `budget.vue` / `payments.vue` / `matching.vue` / `shifts.vue`、`organizations/[slug]/budget.vue` / `payments.vue` などが**実在**し、メンバー系は `member-cards.vue` / `member-profiles.vue` 等の**フラットファイル**（`members/` ディレクトリではない）として実在する。先行版が前提とした「member-* は members/ サブディレクトリへ移設」「budget は admin 配下にのみ新設」は実態と乖離していたため、本書で実在ルートに整合させた（§4）。

---

## 1. ルート全体像

> **現行メンバー導線の修正（2026-10-15）**: 管理ハブの「メンバー管理」と管理者レンズのメンバー統計は、チーム・組織とも既存 `/{teams|organizations}/{slug}/members` へ直結する。会員証管理の `member-cards` は別機能のため、メンバー管理の代用にしない。将来の `/admin/members` 整備は本修正に含めない。

```
/teams/[slug]/admin                          ← L2 ハブ（NEW）
  ├ /admin/reservations                      ← L3 予約管理（独立ページ・既存 TeamReservationsPanel を再利用）
  ├ /admin/budget                            ← L3 予算管理（既存 budget.vue を admin 配下へ再配置/リダイレクト）
  ├ /admin/approvals                         ← L3 横断承認待ち（NEW・集約API）
  ├ /admin/members                           ← L3 メンバー管理/統計（既存 member-* を集約・導線）
  └ /admin/settings                          ← L3 設定集約ハブ（既存 settings/* を導線集約）
      ├ shift / faq-settings / public-settings / care-overrides / todo-status-labels（既存ページへの導線）
      └ /admin/settings/modules             ← モジュール ON/OFF（admin/modules API）

/organizations/[slug]/admin                  ← L2 ハブ（index は NEW。point-cards はその配下に既存）
  ├ /admin/point-cards/*                     ← 既存（F18 Phase2）。ハブのカードから導線
  ├ /admin/budget                            ← L3 予算管理（既存 budget.vue を admin 配下へ再配置/リダイレクト）
  ├ /admin/payments                          ← L3 支払（既存 payments.vue を admin 配下へ再配置/リダイレクト）
  ├ /admin/approvals                         ← NEW・集約API（org は PAYMENT のみ集約・[03](./03_admin_action_required_api.md) §3.2）
  ├ /admin/members                           ← 既存 member-* を集約・導線
  └ /admin/settings                          ← faq-settings / notification-credits / public-settings / todo-status-labels への導線
```

> **注**: チームと組織はルート接頭辞（`/teams/[slug]` vs `/organizations/[slug]`）とレイアウト（`team` / `organization`）が異なるだけで、`/admin` 配下のセクション構成は概ね同型。ただし**スコープにより有効なセクションが異なる**（reservations/matching/shifts は team のみ、point-cards/payments の組織発行は org のみ）。コンポーネントは `scopeType` を prop で受けて共通化する。

---

## 2. L2 ハブページ設計

### 2.1 ファイル

| ルート | 新規/既存 | ファイル |
|--------|----------|---------|
| `/teams/[slug]/admin` | **新規** | `frontend/app/pages/teams/[slug]/admin/index.vue` |
| `/organizations/[slug]/admin` | **新規（インデックスのみ）** | `frontend/app/pages/organizations/[slug]/admin/index.vue` |

> `/organizations/[slug]/admin/point-cards/` は既に存在するが、`/organizations/[slug]/admin/index.vue`（ハブのトップ）は未整備のため新設する。point-cards はハブの1カードとして導線を張る。

### 2.2 ハブ UI 要件（新規標準作法 `admin-console`）【C4 根治・point-cards「踏襲」を撤回】

> **偵察結果（R4）に基づく訂正**: 先行版は「point-cards/index.vue の作法を踏襲」と書いたが、**point-cards は共通のアクセス制御作法を持たない**。実態は `definePageMeta({ layout, middleware: 'auth' })` ＋ ページ内で `orgStore.myOrganizations.find(o => String(o.id) === slug).role` を直接見て `canAccess` を算出し、非権限時は**リダイレクトも 404 もせず amber 警告ボックスを表示**するだけ（useRoleAccess も専用ミドルウェアも使っていない）。よって「point-cards 作法踏襲」は虚偽であり撤回する。

本機能は**新しい標準作法 `admin-console`** を定義し、`/admin` 配下の全ページに適用する（point-cards の既存実装は据え置く・[05](./05_decisions.md) §6）:

- `definePageMeta({ layout: 'team' | 'organization', middleware: ['auth', 'admin-console'] })`
- アクセス権は **ミドルウェア `admin-console`（§5）**で判定し、`useRoleAccess(scopeType, slug)` を使う。
- ページ本体では二重防御として `useRoleAccess` の `isAdminOrDeputy` でカード表示を制御。
- カテゴリ別アクションカードをグリッド表示（`grid gap-4 sm:grid-cols-2 lg:grid-cols-3`）。
- 各カードに「要対応件数バッジ」を表示（承認待ち集約 API のサマリを使用）。

> point-cards 配下を新作法へ寄せるか据え置くかは [05](./05_decisions.md) §6 で「**据え置く**（基盤改修を本機能に持ち込まない。新規ページのみ `admin-console` で統一）」と決定した。

```
┌─────────────────── /teams/[slug]/admin（ハブ） ──────────────────┐
│  チーム管理コンソール                                              │
│  〇〇チーム                                                        │
│  ┌──────────┐ ┌──────────┐ ┌──────────┐                          │
│  │ 予約      │ │ 予算      │ │ 承認待ち  ●5│  ← バッジ            │
│  │ confirm…  │ │ 会計年度… │ │ 横断…     │                          │
│  └──────────┘ └──────────┘ └──────────┘                          │
│  ┌──────────┐ ┌──────────┐                                        │
│  │ メンバー  │ │ 設定      │                                        │
│  └──────────┘ └──────────┘                                        │
└──────────────────────────────────────────────────────────────────┘
```

### 2.3 表示カードと導線

| カード | 遷移先 | バッジ | 表示条件 |
|--------|--------|--------|---------|
| 予約（team のみ） | `/admin/reservations` | 承認待ち予約件数 | reservation モジュール有効 + ADMIN/DEPUTY |
| 予算 | `/admin/budget` | 超過カテゴリ数（あれば赤） | budget モジュール有効 + 予算閲覧権（ADMIN 無条件・DEPUTY は `BUDGET_VIEW`） |
| 承認待ち | `/admin/approvals` | `total_pending`（集約API・スコープ別ドメイン） | ADMIN/DEPUTY |
| 管理者ダッシュボード | `/admin/dashboard?scope=teams\|organizations&scopeId=<数値ID>`（[F10.1](../F10.1_admin_dashboard.md)） | なし | ADMIN/DEPUTY。所属一覧から数値 ID が確定するまで出さない（取得に失敗したら理由と再試行を表示） |
| メンバー | `/admin/members` | （入会申請バッジは team/org に該当機能が無いため出さない・[03](./03_admin_action_required_api.md) §3.2） | ADMIN/DEPUTY |
| 設定 | `/admin/settings` | なし | ADMIN（DEPUTY は権限グループ依存） |
| 支払（org のみ） | `/admin/payments` | 未収請求件数 | ADMIN/DEPUTY |
| ポイントカード（組織のみ） | `/admin/point-cards` | なし | F18 既存条件（`orgStore.myOrganizations.role`・据え置き） |

---

## 3. L3 セクション設計

### 3.1 予約確認 `/admin/reservations`（team のみ）

- **データソース（既存流用）**: `GET /api/v1/teams/{teamId}/reservations`（`?status=PENDING` で承認待ち抽出）。`TeamReservationController` が実在。**組織スコープの予約 API は存在しない**（`ReservationEntity` に `organization_id` 無し）ため、組織ハブに予約カードは出さない。
- **操作（既存流用）**: `POST .../confirm` `/cancel` `/complete` `/no-show` `/reschedule` `PATCH .../admin-note`。
- **画面**: `TeamReservationsPanel` を独立ページで再利用し、既存の予約・一覧・管理タブと空状態を維持する。管理コンソールへ戻るリンクを設け、ダッシュボードのヘッダー・タブ・サイドバーでは包まない。
- **ルート**: `teams/[slug]/admin/reservations.vue` を新設し、ハブカード・管理者レンズの予約サマリから `NuxtLink` でSPA遷移する。旧 `teams/[slug]/reservations.vue` は予約タブとして保持し、転送しない（2026-10-17 ユーザー指示・[05 §16](./05_decisions.md)）。新規 API は不要。
- **初期取得**: `useTeamApi.getTeam(slug)` 成功後のみパネルを表示し、取得したチームのtimezoneを明示propsで渡す。取得中は `PageLoading`、失敗時は `DashboardErrorState` を表示し、初回と同じ `loadPage` で再試行する。別slugはNuxt既定の子ページkeyで再生成し、親shellに残る別チームのtimezoneには依存しない。
- **認可**: 既存 `auth`・`admin-console` middlewareを適用し、ADMIN/DEPUTYのみ通す。予約操作の認可は既存パネルとBE APIで維持する。

### 3.2 予算管理 `/admin/budget`【budget 二重定義の解消】

- **データソース（既存流用）**: budget ドメインの既存 Controller 群（会計年度・配分・カテゴリ・取引・サマリ・レポート/CSV・設定）。
- **既存ルート**: `teams/[slug]/budget.vue` および `organizations/[slug]/budget.vue` が**実在**する。先行版は「admin/budget を新規ハブ画面として新設」とし既存 budget.vue を無視していた（二重定義）。**これを解消する**: 既存 `budget.vue` を正本（実装）として温存し、`/admin/budget` は**既存 budget.vue へのリダイレクト**とする（§4）。admin ハブのカードは `/admin/budget` を指し、リダイレクトで既存ページに着地する。新規の予算画面は作らない（実装重複を避ける）。
- **超過アラート**: サマリ API の超過フラグをそのまま表示（独自の閾値判定を FE/新APIで作らない）。
- **DEPUTY 解放ゲート**: 予算閲覧は ADMIN 無条件・DEPUTY は `BUDGET_VIEW` 保有時のみ（[04](./04_security_authorization.md) §4）。新規 API は不要。

### 3.3 横断承認待ち `/admin/approvals`

- **データソース（新規）**: `GET /api/v1/dashboard/{team|organization}/{id}/admin-action-required`（[03](./03_admin_action_required_api.md)）。**team は RESERVATION/SHIFT_REQUEST/MATCHING、org は PAYMENT のみ**を集約（スコープ別動的ドメイン・[03](./03_admin_action_required_api.md) §3.2）。
- **操作（既存流用）**: 各ドメインの承認/却下 API（予約 confirm/cancel、シフトリクエスト承認、マッチング承認）。
- **画面**: レスポンスの `domains` 配列をそのまま順に描画（固定枠を仮定しない）。各セクションは件数＋直近数件のプレビュー＋「すべて見る」で当該ドメインの一覧ページへ遷移。`degraded: true` のドメインは「集計失敗（再試行）」を 0 件と区別して表示する（[03](./03_admin_action_required_api.md) §4.3）。承認実行は各ドメインの既存 API を呼ぶ。

### 3.4 メンバー管理/統計 `/admin/members`

- **データソース（既存流用）**:
  - 一覧: `GET /api/v1/admin/dashboard/users?scope_type&scope_id`（F10.1 母体既存）
  - ロール変更: `PATCH /api/v1/admin/dashboard/users/{id}/role`（最後の ADMIN 自己降格防止は F10.1 母体既存ロジック）
  - 招待: 既存の招待 API（`InviteService`。team/org は招待方式のみで「入会申請」ドメインは存在しない・[03](./03_admin_action_required_api.md) §3.2）
  - 会員証/プロフィール/フィールド/情報: 既存 `member-cards`・`member-profiles`・`member-fields`・`member-info` 系ページ
  - 統計: `GET /api/v1/admin/dashboard` の `totalMembers`・`activeMembers`（直近30日に利用したメンバー）
- **画面**: 上部にメンバー数のサマリカード。下部にメンバー一覧（ロールバッジ・ロール変更・招待ボタン）。会員証/プロフィール/フィールド/情報は既存ページへの導線（サブタブまたはリンク）。
- **PII・退会中メンバーの扱い**: [04](./04_security_authorization.md) §6 に従う（匿名化済みは匿名表示・退会申請中（撤回可能）の区別含む）。
- **新規 API は不要**。

### 3.5 設定集約 `/admin/settings`

- 既存の `settings/*` 個別ルートを内包するハブ。各設定は既存ページをそのまま導線集約する（§4 再編マッピング）。
- DEPUTY_ADMIN の可否はセクションごとに権限グループで分岐（[04](./04_security_authorization.md) §4）。

**2026-10-16 導線補完**: チームの設定カードがシフト設定1ページに直結し、シフト未公開時に設定全体へ到達できなかったため、チーム・組織の `/admin/settings` に既存設定へのリンク集約を整備する（[05](./05_decisions.md) §16）。P4時点のサブページ未新設方針は当時の段階措置として維持し、今回整備する設定ハブに限り解除する。各設定ページ・API・認可・公開ゲートは変更しない。

| 設定 | チーム | 組織 | 既存ページに合わせた導線条件 |
|---|---|---|---|
| シフト通知 | `settings/shift` | なし | スコープの ADMIN/DEPUTY_ADMIN、シフト機能の公開時のみ（サイドバーの「シフト設定」は MANAGE_SHIFTS 必須でより厳しい。ハブが DEPUTY_ADMIN にも出すのは従来挙動の維持で、定義側コメントに明記） |
| FAQ | `settings/faq-settings` | 同左 | スコープの ADMIN のみ |
| 公開設定 | `settings/public-settings` | 同左 | スコープの ADMIN/DEPUTY_ADMIN |
| TODOラベル | `settings/todo-status-labels` | 同左 | チームは ADMIN 編集・DEPUTY_ADMIN 閲覧のみ（「閲覧のみ」注記）、組織は ADMIN 限定 |
| 通知クレジット | なし | `settings/notification-credits` | スコープの ADMIN のみ |

`settings/care-overrides` は本人の見守り関係に対する個別設定であり、管理者向け設定集約には含めない。ハブの権限は `auth`・`admin-console` と本体表示の二重で確認する。権限の取得失敗は空一覧へ倒さず再試行可能なエラー表示とする。新しい権限名やAPIは追加しない。

#### 管理メニューへの格上げ（CMP-260902-1016）

設定ハブを、スコープ管理者（ADMIN / DEPUTY_ADMIN）向けの**管理メニュー**として、サイドバーと同じ項目・同じ可視判定で提供する。

- **項目の共通定義**: `frontend/app/composables/useScopeAdminMenuItems.ts`（`getScopeAdminMenuItems`）。上表の 5 項目に加え、サイドバーが持っていた `/admin/*` 設定 8 種（LINE 連携 `/admin/line-settings`・SNS フィード `/admin/sns-settings`・予定カテゴリ `/admin/schedule-settings`・掲示板カテゴリ `/admin/bulletin-categories`・領収書 `/admin/receipts`・領収書の発行者設定 `/admin/receipt-settings`・メンバー権限 `/admin/member-permissions`・業者マスタ `/admin/vendors`）を載せる。TeamSidebar / OrganizationSidebar もこの定義から `/admin/*` 項目を組み立てる。サイドバー項目の到達性の番人 `SidebarModuleReachabilityIT`（BE）は、この定義の TS を解析せず、実行結果のスナップショット `frontend/tests/unit/guards/scope-admin-menu-items.json`（スコープ → 展開キー → path・moduleSlug・requiredRole・access）で `...adminItems('<key>')` を解決する。スナップショットと定義の一致は `scope-admin-menu-items-snapshot.spec.ts` が検査する（再生成: `cd frontend && SCOPE_ADMIN_MENU_SNAPSHOT_REGENERATE=1 npx vitest run tests/unit/guards/scope-admin-menu-items-snapshot.spec.ts`）。
- **グループ**: 運営・設定 / 連絡・公開 / メンバー / お金 / 施設の 5 区画（`SCOPE_ADMIN_MENU_GROUPS`）。表示は `AdminMenuCardGroups.vue`（項目 0 件の区画は見出しごと出さず、全体 0 件は空状態）。
- **可視判定**: `useSidebarItemVisibility.ts` の `isSidebarItemVisible`（BaseSidebar から抽出した純関数）をサイドバーとハブが共有する。ロール・モジュール有効状態・領収書の個別権限（`receipt-manage`）・閉鎖/機能ゲートを同じ順序で判定する。`receipt-manage` と `scope-admin-or-deputy`（権限グループ・住民台帳）は、`moduleSlug` を持つ項目ならモジュールが有効なときだけ出す（CMP-261226-0545）。判定順は閉鎖・機能ゲート → ロールの許可リスト（MEMBER・DEPUTY_ADMIN・ADMIN）→ モジュール → `access` → レンズ・`requiredRole`。運営の素通しは持たない（CMP-261020-1531）。
- **数値スコープ ID**: `/admin/*` 画面は現在スコープの数値 ID で動く。ハブとサイドバーは所属一覧（`/api/v1/me/teams`・`/me/organizations`）から数値 ID を解決し（ルートの識別子は slug を先に照合し、無ければ数値 ID の文字列として一覧の `id` と照合する。`/teams/42/admin/settings` のように数値 ID で開いても項目が消えない。数字だけの slug は BE の SlugValidator が禁止するので曖昧さは生じない。Codex 10 回目検分 P2-a）、数値 ID が確定・変化するたびに（別経路の所属一覧再取得で確定した場合も）現在スコープ（`useScopeStore`）を自分のスコープへ揃え、現在スコープが「自スコープの種別＋数値 ID」と一致している間だけ `/admin/*` 項目を出す（`useAlignedScopeNumericId`）。揃える書き込みは、部品が破棄された後・現在のルート（URL のスコープ種別と slug）が別団体へ移った後には行わない（遅れて届いた応答が別団体へ同期済みの現在スコープと localStorage を巻き戻さない。ルート同期 `plugins/scope.client.ts` と同じ原則）。ハブは権限取得でスコープ管理者と確認できたときだけ書き込む。未解決・解決失敗の間は `/admin/*` を出さず（slug を scopeId に流さない）、失敗は再試行可能なエラーで示す。所属一覧に slug はあるのに id が正の安全整数でない場合も取得済みとはみなさず取り直し、取り直しても不正なら理由付きの再試行可能エラー（`ScopeNumericIdUnresolvedError`。文言 `adminConsole.settingsHub.scopeIdUnresolved`）を出す（黙って項目を消さない）。業者マスタの `scopeId` も数値（従来サイドバーは slug を流していた不具合を是正）。
- **数値 ID の URL は slug へ寄せる**: `/teams|organizations/<数値 ID>/admin/*` を直打ち・router push したときは、ミドルウェア `admin-console` が権限判定（`me/permissions` は slug 専用で数値 ID だと 404 になる）より前に、所属一覧から該当スコープの slug を解決し、同じ path 後半・query・hash を保った slug 版へリダイレクトする。`replace` は指定せず、元の遷移の replace/push を引き継ぐ（ハードロード直打ちは数値 ID 版が履歴に残らず、SPA の push では直前のページが残る。`replace: true` を付けると push 前の現在エントリを上書きして戻れなくなる）（数字だけの slug は BE が禁止するので取り違えない）。所属外・存在しない ID は権限なしと同じ扱い（エラートースト＋スコープトップ。`me/permissions`・管理 API は呼ばない）、所属一覧の取得失敗は 503。slug の URL の挙動は変えない。置き換えは生のパスのセグメント境界（`['', 'teams', <識別子>, ...]`）で識別子セグメントだけを行い（`to.params.slug` はデコード済み・`to.path` はエンコード済みのため、長さで slice しない。`/teams/%31/admin/...` はエンコード済みの数値 ID として同じく解決し、別の URL は作らない）、所属一覧・権限情報の取得中に別の遷移が始まったら（`navigationSupersededChecker`）古い応答ではリダイレクト・拒否トースト・503 のいずれもしない（Codex 11 回目検分 P2）。管理メニューの定義（`getScopeAdminMenuItems`）は閉鎖先・機能別キー OFF の `/admin/*` 項目を自身で絞る（`isRouteAvailable` を受け取る。先行リリース AC-8）。
- **リンクが対象スコープを運ぶ（Codex 再検分 P1）**: `/admin/*` 項目のリンクはすべて `?scope=teams|organizations&scopeId=<数値 ID>` を付ける（業者マスタの既存形式に統一。slug は運ばない）。新しいタブでは現在スコープが共有 localStorage（＝別タブで最後に開いた団体）から復元されるため、リンクにスコープが無いと「団体 A のメニューから開いた画面が団体 B を操作する」。遷移先の各ページは `definePageMeta({ middleware: ['auth', 'admin-scope-query'] })` を持ち、ミドルウェア `middleware/admin-scope-query.ts` がクエリのスコープについて所属一覧で所属と必要ロール（共通定義の `requiredRole`。メンバー権限は ADMIN、他は DEPUTY_ADMIN 以上）を確かめてから現在スコープをそのスコープへ揃え、ページ（管理 API）へ進める。クエリ不正（slug・0・負数・片方だけ）・所属なし（他テナントの ID への差し替えを含む）・ロール不足は部外者と同じ拒否（エラートースト＋`/dashboard`。`useAdminScopeGuard` と同じ導線）、所属一覧の取得失敗は 503（権限なしに倒さない）で、いずれも現在スコープは書き換えない。SYSTEM_ADMIN を理由に素通しさせない。クエリの無い直打ち・ブックマークは従来どおり現在スコープで動く（ページ内の `useAdminScopeGuard` が判定する）。揃えた現在スコープは従来のルート同期と同じく localStorage にも保存されるが、リンクから開くタブはクエリで対象が決まるため、localStorage の値に左右されない。
- **遷移の競合・種別の切替・正規化（Codex 3 回目検分）**: ① 所属確認の応答待ちに別の画面へ移ったら、遅れて返った応答では current の反映・拒否トースト・`/dashboard` 誘導・エラー画面のいずれもせず中断する（Nuxt が各遷移の先頭で呼ぶ `page:loading:start` で世代を進めて判定。遷移の世代は先頭のグローバルミドルウェア `00.admin-navigation-generation.global.ts` が遷移の先頭で `to` ごとに刻み、named middleware の動的 import 待ちの間に始まった後発の遷移の世代を取り違えない。Codex 6 回目検分 P2-a）。current の書き換えはその遷移が失敗なしに確定した afterEach でだけ行い、キャンセル・中断・別の遷移の確定では捨てる（P1-a）。② 9 画面（管理メニューの 8 画面と、管理コンソールのカードから開く `/admin/dashboard`。後者の必要ロールは `composables/useScopeAdminMenuItems.ts` の `UNLISTED_ADMIN_PAGE_ROLES` に定義）は `definePageMeta` の `key: adminScopePageKey`（`composables/useAdminScopePageKey.ts`。current の種別＋ID とクエリの `scope`・`scopeId` を含む）で統一し、同じパスのまま `?scope=teams&scopeId=7` → `?scope=organizations&scopeId=7` のように種別か ID が変わるとページを作り直す（フォーム・取得状態・ダイアログを初期化して新しいスコープで取り直す。画面ごとの監視には頼らない）（P1-b）。③ 必要ロールはルートの一致レコードのパス（無ければ to.path をルーターと同じ規則＝末尾スラッシュ 1 つ・英字の大小を無視して正規化）で共通定義から引き、共通定義に無いページでクエリが使われたら拒否する（低い権限へフォールバックしない）（P2-a）。④ クエリはキーが無いときだけ「指定なし」とし、値なし（`?scope`・`?scope&scopeId`。Vue Router は null を渡す）・空文字は不正値として拒否する（P2-b）。
- **取得失敗の再試行と古い応答の破棄（Codex 6 回目検分）**: サイドバー（TeamSidebar / OrganizationSidebar）は所属一覧の取得だけが失敗したとき、通知だけで `/admin/*` 項目を消さず、サイドバー内に再試行ボタン付きのエラー（`DashboardErrorState`。BaseSidebar の `notices` 枠）を出し、同じスコープで所属一覧を取り直せる（`composables/useSidebarAdminMenuScope.ts`。古い応答はストアの世代で捨て、表示を書き換えない。Codex 7 回目でエラー状態をストアの最新の取得成否へ同期する形に改めた）（P2-b）。設定ハブの `loadPage` は公開フラグ取得の待機後にも現在の読み込みかを確かめ、別スコープへ移った・破棄された後は旧 slug のモジュール取得・所属確認を始めない（P3）。
- **取得成否の共有と部分エラーの個別表示（Codex 7 回目検分）**: 所属一覧ストア（`useTeamStore` / `useOrganizationStore`）は最新の取得（後から始めた取得が優先）の失敗を `lastFetchError` に持ち、どの経路（ScopeNavDropdown の再取得を含む）の取得でも更新する（成功・`clear` で null）。失敗時に一覧を空にする既存挙動は維持する（約 280 箇所の利用者が「取得失敗時は空」を前提にし、古い所属を残すと脱退済みスコープへのリンクを出し得るため）。ハブとサイドバーのエラー表示は自身の `ensureLoaded()` の結果ではなく `useMyScopeNumericId` の `loadError`（`lastFetchError`、または最新の一覧に slug はあるのに id が不正なら `ScopeNumericIdUnresolvedError`）に同期し、表示成功後に別経路の再取得が失敗して `/admin/*` 項目が消えれば再試行付きのエラーを出し、別経路で復旧すればエラーを消す（P2-a）。設定ハブはモジュール取得の失敗（`admin-settings-hub-modules-error`。再試行は `loadPage`）と所属一覧の失敗（`admin-settings-hub-scope-list-error`。再試行は所属一覧だけを取り直す）を別々に出し、どちらも 403・404 でも再試行ボタンを出す（P2-b）。
- **遷移の所有・運営兼任・未保存（Codex 4 回目検分）**: ① ミドルウェアが登録する afterEach は、自分の遷移の終わり（確定・キャンセル）か他の遷移の正常確定でだけ解除し、他の遷移のキャンセルでは解除しない（古い遷移 A のキャンセルが、後から始まった遷移 B の登録まで消して B の確定で current が反映されない、を防ぐ）。② 所属一覧の role がスコープ内ロール（ADMIN / DEPUTY_ADMIN / MEMBER / GUEST / SUPPORTER）以外（SYSTEM_ADMIN 表示を含む）なら、権限 API も呼ばず部外者と同じく拒否する（`useAdminScopeAccessCheck`。ミドルウェアとページ内ガード `useAdminScopeGuard` が共有。根拠 `docs/security/03_role_authority_model.md` §3.6: SYSTEM_ADMIN は運営専用で通常のチーム・組織に所属しないため、兼任向けの分岐は持たない。Codex 5 回目検分 P2）。③ 発行者設定（receipt-settings）は、同じ画面のまま別スコープへクエリ遷移（戻る・進む等）するとページが作り直されて入力が失われるため、`onBeforeRouteUpdate` でスコープが変わるときにも未保存の確認を出し、拒否すれば遷移を中断する（current も変わらない）。未編集でも確認が出ていた dirty 判定（読み込み直後に watch が立て直す）は、読み込み・保存時点のスナップショットとの比較に改めた。
- **確定時照合・未保存保護（Codex 8 回目検分）**: ① ミドルウェアは所属確認の時点で current がクエリと一致していても afterEach を登録し、遷移の確定時に照合して異なれば揃える（例: チーム A が current のまま組織 B の所属取得を待つ間に履歴からチーム A の管理画面へ戻ると、通過後〜確定前に `useScopeRouteSync` が組織 B を書き得た）。確定後は画面の表示中（`router.currentRoute` がその遷移の `to` の間）だけ同期 watcher で current を見張り、他系統が別スコープへ書き換えたら直後にクエリのスコープへ戻す（ページキーが current を含むため、戻さないと URL と異なるスコープで作り直されて管理 API を呼ぶ）（P1）。② 同じ画面のままスコープを変える遷移（発行者設定の編集中に別種別スコープへ移る等）で所属一覧の取得が失敗したら、503 のエラー画面にせず遷移を中断し、入力中のフォームを残したまま再試行を促すエラートースト（`adminConsole.middleware.scopeSwitchFailed*`。6 言語）を出す。ルートミドルウェアは `onBeforeRouteUpdate` の未保存確認より先に走るため。直打ち・別の画面からの遷移の 503 は維持する（P2）。
- **未保存の確認は 1 遷移につき 1 回（Codex 10 回目検分 P2-b）**: Nuxt の自動インポートの `onBeforeRouteLeave` / `onBeforeRouteUpdate` はどちらもルーターの `beforeEach` に登録されるため、併用すると別スコープ／別ページへの移動で同じ確認が 2 回出る。未保存の確認を持つ画面は `composables/useAdminScopeUnsavedGuard.ts`（vue-router 本体のガードを明示 import。離脱とスコープ変更が排他に発火する）を使う。番人 `tests/unit/composables/useAdminScopeUnsavedGuard.spec.ts`（実ルーター遷移で確認回数を検証）。
- **初回表示・配列クエリ（Codex 9 回目検分）**: ① Nuxt 3.21 は初回表示でもルーター準備後に app:created で現在ルートへ `force: true` の replace を行うため、直打ち・新しいタブでも遷移元と遷移先が同じ画面になる。同じ画面の中断（Codex 8 回目 P2）はアプリ初期化完了後の遷移に限り、初期化中（`nuxtApp.isHydrating`。await 前に読む）や遷移元が `START_LOCATION` の初回遷移での所属取得失敗は 503 のエラー画面にする（P1）。② クエリの `scope` / `scopeId` が配列（単要素を含む）なら不正として拒否する。業者マスタは独自解釈（配列だとチームに倒れた）をやめて共通パーサー `parseAdminScopeQuery` の結果で API を呼び、他 7 画面はミドルウェアがそれで揃えた current を使う（P2）。
- **API 呼び出し**: 権限・モジュール・所属一覧は各 1 回で、項目数に比例しない。スコープ切替後に旧スコープの応答が遅れて届いても破棄する。
- **番人**: `frontend/tests/unit/guards/admin-menu-coverage-guard.spec.ts`。共通定義の全リンク先が `app/pages` に実在すること、`app/pages/admin` 配下の全ページが「共通定義に掲載」か「理由付き除外リスト（`tests/unit/guards/fixtures/admin-menu-page-exclusions.json`。運営専用・スコープ外の画面など）」のどちらかにあることを検査する。i18n は `tests/unit/i18n/admin-menu-locale-parity.spec.ts`。
- シフト予算（`/admin/shift-budget/*`）は別戦役の担当で、本メニューには載せていない（除外リスト参照）。

---

## 4. 既存ルート再編マッピング表

既存の散在ルートを `/admin` ハブ配下に**論理的に集約**する。物理移設（ファイル移動）とリダイレクト（旧パス温存・転送）の2方式を機能ごとに使い分ける。実在ルートを全件反映した（R3 偵察）。

### 4.1 チーム（`teams/[slug]/`）

| 既存ルート（実在） | 再編後の位置 | 方式 | 根拠 |
|-----------|-------------|------|------|
| `reservations.vue` | `/admin/reservations` | 独立ページ追加・旧予約タブ保持（転送しない） | 共通パネル再利用・管理導線のみ変更（2026-10-17） |
| `budget.vue` | `/admin/budget` | リダイレクト | 同上。実装は既存 budget.vue を正本に温存（§3.2・二重定義解消） |
| `payments.vue` | `/admin/payments` | リダイレクト | 同上 |
| `matching.vue` | `/admin/matching` | リダイレクト | 同上 |
| `shifts.vue` | `/admin/shifts` | リダイレクト | 同上 |
| `member-cards.vue` | `/admin/members`（会員証サブ導線） | リダイレクト | 被リンク保護 |
| `member-profiles.vue` | `/admin/members`（プロフィールサブ導線） | リダイレクト | 同上 |
| `member-fields.vue` | `/admin/members`（フィールドサブ導線） | リダイレクト | 同上 |
| `member-info.vue` | `/admin/members`（情報サブ導線） | リダイレクト | 同上 |
| `settings/shift.vue` | `/admin/settings`（導線） | 導線追加（物理移設なし） | 設定群はハブ index からリンク集約 |
| `settings/faq-settings.vue` | `/admin/settings`（導線） | 導線追加 | 同上 |
| `settings/member-info.vue` | `/admin/members/info` への重複案内（導線） | 導線追加（重複は案内のみ。物理統合しない） | member-info の二重ルートはリンクで一本化案内 |
| `settings/public-settings.vue` | `/admin/settings`（導線） | 導線追加 | 同上 |
| `settings/care-overrides.vue` | `/admin/settings`（導線） | 導線追加 | 同上 |
| `settings/todo-status-labels.vue` | `/admin/settings`（導線） | 導線追加 | 同上 |

### 4.2 組織（`organizations/[slug]/`）

| 既存ルート（実在） | 再編後の位置 | 方式 | 根拠 |
|-----------|-------------|------|------|
| `budget.vue` | `/admin/budget` | リダイレクト | 被リンク保護。実装は既存 budget.vue を正本に温存 |
| `payments.vue` | `/admin/payments` | リダイレクト | 同上 |
| `member-cards.vue` | `/admin/members`（会員証サブ導線） | リダイレクト | 被リンク保護。組織側は `member-cards.vue` / `member-profiles.vue` のみ実在（member-fields/info は組織側に無い） |
| `member-profiles.vue` | `/admin/members`（プロフィールサブ導線） | リダイレクト | 同上 |
| `admin/point-cards/*` | 現状維持（`/admin` ハブに導線追加のみ） | 導線追加 | 既に `/admin` 配下にあり再編不要。認可作法も据え置き（[05](./05_decisions.md) §6） |
| `settings/faq-settings.vue` | `/admin/settings`（導線） | 導線追加 | 設定群集約 |
| `settings/notification-credits.vue` | `/admin/settings`（導線） | 導線追加 | 同上 |
| `settings/public-settings.vue` | `/admin/settings`（導線） | 導線追加 | 同上 |
| `settings/todo-status-labels.vue` | `/admin/settings`（導線） | 導線追加 | 同上 |

> **組織側に存在しないルート（断定）**: `organizations/[slug]/reservations.vue` / `matching.vue` / `shifts.vue` / `member-fields.vue` / `member-info.vue` は**実在しない**。reservation/matching/shift は team 専用ドメインのため組織ハブにカードを出さない（[03](./03_admin_action_required_api.md) §3.2）。

### 4.3 再編方式の決定理由

- **リダイレクト方式（トップ直下の budget/payments/matching/shifts・member-*）**: 既存の被リンク・ブックマーク・他機能からのディープリンク・既存 E2E が多いルートは、旧パスを温存して `middleware`（または `definePageMeta` の `redirect`）で新パスへ転送する。旧パスを物理削除すると 404 が発生し既存 E2E・通知 URL を壊すため。
- **導線追加方式（settings/*）**: 設定群は被リンクが少なく、ハブの index ページからリンクを集約するだけで「散在解消」の目的を達成できる。物理移設はディレクトリ階層変更による import パス破壊リスクが大きいため避ける。
- いずれの方式も**既存ページの中身（実装）は変更しない**。本機能の主眼は「導線の統一」であり、各機能の挙動は不変。budget.vue は二重実装を作らず既存を正本とする（§3.2）。

> **段階適用（P2 → P4）**: P2 ではハブの index と導線追加（settings 系）を先に出し、P4 でトップ直下ルート・member-* のリダイレクト整理＋E2E を行う。リダイレクトは既存 E2E を壊しうるため、E2E 修正とセットで後段に回す。

> **P4 A-1 追記（2026-06-19）: L1 ウィジェット（管理者レンズ）の導線は既存正本ルートへ直結**。`/admin/*` サブページが未整備の現時点において、`DashboardAdmin*Widget.vue` の `:to` はハブカードと同じ「既存正本ルート直結」方式とする（詳細は [05_decisions.md §14](./05_decisions.md)）。上記 §4.1・§4.2 の「リダイレクト」方式（旧パス保護・段階適用）は `/admin/*` サブページが整備された後で適用する。**ウィジェット導線は `/admin/*` を経由しない・`/admin/*` サブページは P4 では新設しない**。ただし予約は2026-10-17のユーザー指示で独立管理ページを採用し、ハブ・予約サマリの導線を `/admin/reservations` に変更する（[05 §16](./05_decisions.md)）。

---

## 5. アクセス制御ミドルウェア `admin-console`

### 5.1 方針

- 新規ミドルウェア `frontend/app/middleware/admin-console.ts` を追加し、`/admin` 配下の**新規ページ**に適用する（既存 point-cards は据え置き・[05](./05_decisions.md) §6）。
- ミドルウェアはスコープのロールを `useRoleAccess(scopeType, slug)` で解決し（**第2引数は slug 文字列**・R8 偵察で確定）、`isAdminOrDeputy` を判定する。
- **「権限不足（正常に false）」と「取得失敗（例外・タイムアウト）」を区別する**【取得失敗の握りつぶし解消】:
  - `useRoleAccess.loadPermissions()` は現状、内部で例外を**無言 catch して `roleName=null`** にする実装（R8 偵察で確認）。これをそのまま使うと「BE 障害でロールが取れなかった」場合に「権限なし」と区別できず、管理者を誤って弾く。
  - 本機能では `loadPermissions` が**読み込み成否を返す**よう拡張する（`{ ok: boolean }` 等。無言 catch を廃し、失敗時は `ok:false` を返す）。ミドルウェアは「`ok:true` かつ `isAdminOrDeputy=false`」→ アクセス拒否（§5.3）、「`ok:false`（取得失敗）」→ エラー画面/再試行へ誘導（握りつぶさない・[05](./05_decisions.md) §5）。
- これは UX（誤遷移の早期遮断）のための表示制御であり、認可の最終判断ではない。BE は各 API で必ず `checkAdminOrAbove` を通す（[04](./04_security_authorization.md) §2）。

### 5.2 アクセス拒否時の挙動（R9 プロジェクト慣習に整合）

> **偵察結果（R9）に基づく確定**: プロジェクトの管理ページは、権限不足時に **404 でブラウザを弾く慣習を持たない**。point-cards 系は `canAccess=false` で **amber 警告ボックスを表示**（リダイレクト・404 なし）、公開リソースの不在のみ `createError(404)`、システム管理は BE が 403。先行版の「非管理者に 404（存在秘匿）」はこの慣習と矛盾するため**撤回**する。

- `admin-console` ミドルウェアは、権限不足（`ok:true` かつ `isAdminOrDeputy=false`）の場合、**当該スコープのトップ（`/teams/[slug]` / `/organizations/[slug]`）へリダイレクトし、`notification.error` で「管理者権限が必要です」を表示**する（point-cards の amber 表示と同等の「正直に弾く」UX を、ページ遷移前のミドルウェアで実現）。**404 による存在秘匿はしない**（プロジェクト慣習に無く、BE 認可で実害が無いため。列挙防止の本丸は BE の scope 絞り込み＋F00 認可）。
  初回の URL 直打ちでも拒否通知が消えないよう、共通の `$toast` provider は `app:suspense:resolve` 後の Vue `nextTick` で `<Toast>` の購読開始を待ち、保留した通知・取消の4操作を呼び出し順に一度だけ配信し、その後は即時配信する（通知内容・表示時間・認可判定は変更しない）。
- 取得失敗（`ok:false`）の場合は、エラー画面（再試行ボタン付き）を表示する（`createError({ statusCode: 503 })` 相当、または専用エラーコンポーネント）。「権限なし」へ倒さない。
- ただし `me/permissions` の **403/404**（不在 slug・閲覧できないスコープ）は取得失敗ではなく「権限なし」の結果として扱い、権限不足と同じくスコープのトップへ戻す（CMP-261124-0159 PR-E2EFIX）。不在 slug だけをエラー画面にすると、実在するスコープの拒否との見え方の差が存在オラクルになるため。トップではシェルが詳細取得の 403/404 を共通の「見つかりません」で出す。閉鎖の 403（`FEATURE_GATE_001`）・5xx・通信断は従来どおり 503。

### 5.3 擬似コード

```typescript
// frontend/app/middleware/admin-console.ts
export default defineNuxtRouteMiddleware(async (to) => {
  const slug = String(to.params.slug)
  const scopeType = to.path.startsWith('/organizations/') ? 'organization' : 'team'
  const access = useRoleAccess(scopeType, slug)   // 第2引数は slug 文字列（R8）
  const result = await access.loadPermissions()    // 拡張: { ok: boolean } を返す（無言 catch 廃止）

  if (!result.ok) {
    // 取得失敗（BE 障害等）。権限なしに倒さず、再試行へ
    throw createError({ statusCode: 503, statusMessage: 'permission_fetch_failed' })
  }
  if (!access.isAdminOrDeputy.value) {
    // 権限不足: プロジェクト慣習に従いスコープトップへ戻す（404 にしない）
    const { notify } = useNotification()
    notify.error(/* i18n: admin_required */)
    return navigateTo(scopeType === 'organization' ? `/organizations/${slug}` : `/teams/${slug}`)
  }
})
```

> `useRoleAccess` は `/api/v1/{teams|organizations}/{slug}/me/permissions` を呼ぶ（実在 EP・パスは **slug**）。当該 EP は BE で `resolveEffectiveRoleName` を用いて両系統統合のロールを返すため、memberships 専属の DEPUTY も正しく判定される。`isAdminOrDeputy` は SYSTEM_ADMIN でも true（R8）。SYSTEM_ADMIN の扱いは [04](./04_security_authorization.md) §2.1 を参照。

---

## 6. E2E テスト方針（P4）

- **ガード**: 非管理者（MEMBER）で `/teams/[slug]/admin` にアクセス → スコープトップへリダイレクト＋エラートースト（404 ではない）。ADMIN → ハブ表示。
- **取得失敗**: `me/permissions` が 503 を返すようモックし、`/admin` アクセス → エラー画面（再試行）。権限なし扱いに倒れないこと。
- **導線**: ハブの各カード押下 → 対応 L3 へ遷移。予約は独立管理画面へのSPA遷移・戻る・再読込と旧予約タブの保持を検証。ほかのリダイレクト系（budget 等）は旧パスからの転送も検証。
- **承認待ち**: team の `/admin/approvals` で `RESERVATION`/`SHIFT_REQUEST`/`MATCHING` のドメイン別件数が描画される。org では `PAYMENT` のみ描画される（モックではなく実 BE で件数 0 でないことを確認 — メモリ `feedback_e2e_real_full_crud` 準拠）。
- **再招待依頼（CMP-261107-1833 PR3）**: 招待権限者（ADMIN、または `INVITE_MEMBERS` を持つ DEPUTY）には承認待ちに `INVITE_REISSUE` が加わり、内訳行から `/{teams|organizations}/{slug}/invites#reissue-requests`（招待管理画面の再招待依頼の欄）へ遷移できる。権限の無い DEPUTY には出ない。
- **degraded**: 1ドメインの集計を一時障害にして `degraded` バッジが 0 件と区別表示されることを確認。
- **IDOR**: 別組織の slug で `/organizations/{other}/admin` → BE API が 403、FE はスコープトップへリダイレクト。

- **設定ハブ周りの戻る導線**: 設定ハブ（`AdminSettingsHub`）の「戻る」は `history.back` ではなく管理コンソール（`/teams|organizations/<slug>/admin`）への固定リンク（ブックマーク・新規タブで直接開いても外へ出ない）。ハブから入る公開設定・FAQ設定（チーム・組織とも）にも `BackButton` でハブ（`.../admin/settings`）へ戻る導線を置く。
