# 範囲外機能の棚卸し（戦役 CMP-261201-2347）

本表は範囲外パッケージの閉鎖作業（陣 A1〜A4）の出発点である。数値は `scripts/extract_inventory.py` の機械抽出結果で、手作業で書き換えない。範囲の定義を変えたら [`scope-in.txt`](scope-in.txt) を直して再生成する。全体の位置づけは [README](README.md) を参照。

## 抽出規則

- 範囲内: `backend/src/main/java/com/mannschaft/app/` 直下のうち、[`scope-in.txt`](scope-in.txt) に載るパッケージ（補正後の 51 実在）。`publicview`、`landing`、`postal` は補正で範囲内へ移した。`matching/controller/MasterDataController.java` は都道府県マスタ API だけ範囲内とし、`matching` の他は範囲外。
- 対象: 範囲外パッケージ 71 件。
- (a) `@RestController` を付けた Java ファイル数（ファイル＝クラスとして数える）。(a') クラス宣言より前の注釈に `@RequireFeature` があるもの。(a'') メソッドにだけ付いているもの。
- (b) 行頭の `@Scheduled` の数。(b') そのメソッドの注釈ブロック、またはクラス単位に `@BackgroundFeaturePolicy` があるもの。(b'') 陣 A2 の閉鎖: `SKIP_WHEN_DISABLED` で gateKeys に閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` を含むもの（閉鎖中は止まる）と、`ALWAYS` のもの（閉鎖中も動かし続ける。陣 A2b で F 区分 25 件を監査し、21 件を前者へ切り替え 4 件を K2 へ移したため、区分 F の行は 0。[`background-keep-running.txt`](background-keep-running.txt) と完全一致。番人 `EarlyReleaseBackgroundClosureGuardTest`）。
- (c) 行頭の `@EventListener` / `@TransactionalEventListener` の数。
- (d) `config/SecurityConfig.java` の `requestMatchers(...).permitAll()` の文字列パスを、全 `@RestController` のエンドポイント（クラスの `@RequestMapping` とメソッドの `*Mapping` の連結）とセグメント単位で照合した結果。照合先が範囲外のものだけを範囲外とした（1 本でも範囲内の Controller に照合すれば範囲内）。`/**`（全体共通の OPTIONS）は対象外。
- 既存 gate_key: 範囲外パッケージの Controller が使う `@RequireFeature("…")` のキーと、`feature-inventory.yaml` 上の `feature_key`。
- (e) `frontend/app/pages/` 直下のディレクトリを名前から対応パッケージへ写像した結果。確信が持てないものは「要確認」に分け、件数に含めない。`e2e/` はテスト用のため除外。
- (g) `frontend/app/pages/` の全ページをルートパターン単位で判定した結果（陣 A4-0。`scripts/page_inventory.py`）。規則は (g) 節に書く。

## (a)〜(c)（範囲外パッケージ別）

| パッケージ | (a) @RestController | (a') クラス単位 @RequireFeature 済 | (a'') メソッド単位のみ | (b) @Scheduled | (b') @BackgroundFeaturePolicy 済 | (c) EventListener | (d) permitAll 範囲外パス | 既存 gate_key（台帳 feature_key） |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| `advertising` | 31 | 31 | 0 | 10 | 10 | 2 | 3 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_PROMOTION_ENABLED` → `promotion` |
| `analytics` | 6 | 6 | 0 | 5 | 5 | 1 | 1 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `billing` | 17 | 17 | 0 | 4 | 4 | 9 | 5 | `FEATURE_BILLING_PAYMENT_ENABLED` → `billing-payment`<br>`FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `budget` | 13 | 13 | 0 | 0 | 0 | 3 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `chart` | 7 | 7 | 0 | 1 | 1 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `committee` | 4 | 4 | 0 | 0 | 0 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `corkboard` | 7 | 7 | 0 | 3 | 3 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `devtools` | 0 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `diagnosis` | 1 | 1 | 0 | 0 | 0 | 2 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `directmail` | 5 | 5 | 0 | 0 | 0 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `disclosure` | 4 | 4 | 0 | 1 | 1 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `equipment` | 3 | 3 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_FACILITY_ENABLED` → `facility` |
| `event` | 13 | 13 | 0 | 0 | 0 | 7 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `facility` | 6 | 6 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `family` | 12 | 12 | 0 | 6 | 6 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_FAMILY_CARE_ENABLED` → `family-care` |
| `faq` | 2 | 2 | 0 | 0 | 0 | 0 | 2 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `favorite` | 1 | 1 | 0 | 0 | 0 | 2 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `filesharing` | 12 | 12 | 0 | 0 | 0 | 1 | 2 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `forms` | 9 | 9 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `gamification` | 6 | 6 | 0 | 3 | 3 | 2 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_GAMIFICATION_ENABLED` → `gamification` |
| `health` | 0 | 0 | 0 | 1 | 1 | 0 | 0 | — |
| `incident` | 3 | 3 | 0 | 1 | 1 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `incidentbanner` | 1 | 1 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `jobmatching` | 5 | 5 | 0 | 0 | 0 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `knowledgebase` | 5 | 5 | 0 | 1 | 1 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `line` | 4 | 4 | 0 | 0 | 0 | 0 | 1 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `loyalty` | 1 | 1 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `mail` | 0 | 0 | 0 | 3 | 3 | 0 | 0 | — |
| `market` | 1 | 1 | 0 | 0 | 0 | 0 | 5 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_MARKET_ENABLED` → `market` |
| `match` | 9 | 9 | 0 | 0 | 0 | 2 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `matching` | 6 | 6 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_MATCHING_ENABLED` → `matching` |
| `moderation` | 9 | 9 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_MODERATION_INCIDENT_ENABLED` → `moderation-incident` |
| `onboarding` | 9 | 9 | 0 | 1 | 1 | 5 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `parking` | 14 | 14 | 0 | 0 | 0 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `payment` | 33 | 33 | 0 | 7 | 7 | 20 | 1 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `performance` | 5 | 5 | 0 | 1 | 1 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `pointcard` | 9 | 9 | 0 | 1 | 1 | 4 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `promotion` | 8 | 8 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `property` | 2 | 2 | 0 | 0 | 0 | 2 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `provisioning` | 2 | 2 | 0 | 0 | 0 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `proxy` | 2 | 2 | 0 | 4 | 4 | 2 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `queue` | 6 | 6 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `ranch` | 7 | 7 | 0 | 1 | 1 | 2 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `receipt` | 6 | 6 | 0 | 0 | 0 | 2 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `recruitment` | 16 | 16 | 0 | 7 | 7 | 13 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_RECRUITMENT_ENABLED` → `recruitment` |
| `reflection` | 9 | 9 | 0 | 1 | 1 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `repairplan` | 8 | 8 | 0 | 2 | 2 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_PROPERTY_REPAIRPLAN_ENABLED` → `property-repairplan` |
| `reservation` | 13 | 13 | 0 | 5 | 5 | 11 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `residencestatus` | 5 | 5 | 0 | 3 | 3 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `resident` | 9 | 9 | 0 | 0 | 0 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `resume` | 1 | 1 | 0 | 0 | 0 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_SKILL_RESUME_ENABLED` → `skill-resume` |
| `returnstayplan` | 2 | 2 | 0 | 1 | 1 | 2 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `school` | 13 | 13 | 0 | 2 | 2 | 5 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `scopefolder` | 1 | 1 | 0 | 0 | 0 | 4 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `seal` | 3 | 3 | 0 | 0 | 0 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `securityincident` | 1 | 1 | 0 | 1 | 1 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `service` | 3 | 3 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `shift` | 12 | 12 | 0 | 4 | 4 | 13 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_SHIFT_AUTO_ASSIGN_ENABLED` → `shift-auto-assign`<br>`FEATURE_SHIFT_ENABLED` → `shift` |
| `shiftbudget` | 7 | 7 | 0 | 3 | 3 | 5 | 0 | `FEATURE_SHIFT_ENABLED` → `shift` |
| `signage` | 3 | 3 | 0 | 0 | 0 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `skill` | 4 | 4 | 0 | 2 | 2 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `succession` | 4 | 4 | 0 | 2 | 2 | 1 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_SUCCESSION_PROXY_ENABLED` → `succession-proxy` |
| `supporter` | 0 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `sync` | 1 | 1 | 0 | 1 | 1 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `ticket` | 5 | 5 | 0 | 3 | 3 | 2 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `timetable` | 17 | 17 | 0 | 0 | 0 | 7 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `tournament` | 23 | 23 | 0 | 0 | 0 | 3 | 11 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `venue` | 1 | 1 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `village` | 29 | 29 | 0 | 9 | 9 | 4 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `webhook` | 4 | 4 | 0 | 0 | 0 | 0 | 1 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_WEBHOOK_SYNC_ENABLED` → `webhook-sync` |
| `workflow` | 6 | 6 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_WORKFLOW_FORMS_ENABLED` → `workflow-forms` |
| **合計（71 パッケージ）** | **506** | **506** | **0** | **100** | **100** | **153** | **32** | |

## (d) SecurityConfig.java の permitAll に載る範囲外パス

| 公開パス | 所属パッケージ（照合先） |
|---|---|
| `/api/v1/page-views` | `analytics` |
| `/api/v1/tournaments/*/folders` | `tournament` |
| `/api/v1/tournaments/*/divisions/*/folders` | `tournament` |
| `/api/v1/public/file-links/*/access` | `filesharing` |
| `/api/v1/public/file-links/*/download-url` | `filesharing` |
| `/api/v1/public/billing/plans` | `billing` |
| `/api/v1/public/organizations/*/tournaments` | `tournament` |
| `/api/v1/public/organizations/*/tournaments/*` | `tournament` |
| `/api/v1/public/organizations/*/tournaments/*/divisions/*/standings` | `tournament` |
| `/api/v1/public/organizations/*/tournaments/*/divisions/*/matrix` | `tournament` |
| `/api/v1/public/organizations/*/tournaments/*/rankings/*` | `tournament` |
| `/api/v1/public/organizations/*/tournaments/*/bracket` | `tournament` |
| `/api/v1/embed/organizations/*/tournaments/*/standings/*` | `tournament` |
| `/api/v1/embed/organizations/*/tournaments/*/bracket` | `tournament` |
| `/api/v1/embed/organizations/*/tournaments/*/rankings/*` | `tournament` |
| `/api/v1/public/teams/*/faqs` | `faq` |
| `/api/v1/public/organizations/*/faqs` | `faq` |
| `/api/v1/public/market/listings` | `market` |
| `/api/v1/public/market/listings/*` | `market` |
| `/api/v1/public/market/regions` | `market` |
| `/api/v1/public/market/summary` | `market` |
| `/api/v1/public/market/categories` | `market` |
| `/api/v1/ads/*/click` | `advertising` |
| `/api/v1/ads/unsubscribe` | `advertising` |
| `/api/v1/ads/pixels/open` | `advertising` |
| `/api/v1/webhooks/stripe` | `payment` |
| `/api/v1/line/webhook/*` | `line` |
| `/incoming/*` | `webhook` |
| `/billing/checkout/success` | `billing` |
| `/billing/checkout/cancel` | `billing` |
| `/billing/portal/return` | `billing` |
| `/billing/payment-action/return` | `billing` |

照合できなかった permitAll パス（手動確認）: `/swagger-ui/**`, `/swagger-ui.html`, `/v3/api-docs/**`, `/sitemap-*.xml`, `/api/v1/webhooks/stripe/*`, `/ws/**`

範囲外のまま閉じる受信口（補正 2: 決済・LINE・受信口。A1 で他の範囲外と同じくクラス単位の閉鎖キーで 403）: `/api/v1/webhooks/stripe`, `/api/v1/line/webhook/*`, `/incoming/*`

## (e) frontend/app/pages 配下の範囲外ページディレクトリ

| ディレクトリ | 対応パッケージ | 判定根拠 |
|---|---|---|
| `pages/ads/` | `advertising` | advertising |
| `pages/billing/` | `billing` | billing |
| `pages/committee-invitations/` | `committee` | committee |
| `pages/committees/` | `committee` | committee |
| `pages/contracts/` | `jobmatching` | jobmatching(推定) |
| `pages/corkboard/` | `corkboard` | corkboard |
| `pages/families/` | `family` | family |
| `pages/jobs/` | `jobmatching` | jobmatching |
| `pages/market/` | `market` | market |
| `pages/matching/` | `matching` | matching |
| `pages/payments/` | `payment` | payment |
| `pages/property-disclosure/` | `property` | property |
| `pages/property-history/` | `property` | property |
| `pages/provisioning/` | `provisioning` | provisioning |
| `pages/recruitment-listings/` | `recruitment` | recruitment |
| `pages/reflections/` | `reflection` | reflection |
| `pages/scopes/` | `scopefolder` | scopefolder(推定) |
| `pages/shift/` | `shift` | shift |
| `pages/sync/` | `sync` | sync |
| `pages/villages/` | `village` | village |

判定保留（件数に含めない）: `pages/blog/`（要確認（パッケージ不明））, `pages/care-links/`（要確認（パッケージ不明））, `pages/confirmations/`（未分類）, `pages/discover/`（要確認（パッケージ不明））, `pages/features/`（要確認（パッケージ不明））, `pages/help/`（要確認（静的ページ））, `pages/invite/`（要確認（招待系 推定））, `pages/me/`（要確認（profile 推定））, `pages/my/`（要確認（profile 推定））, `pages/shared/`（要確認（パッケージ不明））, `pages/use-cases/`（要確認（静的ページ））, `pages/wallet/`（要確認（パッケージ不明））

## (f) 範囲内画面が叩く範囲外 API（陣 A3-0）

抽出: [`scripts/extract_screen_api_deps.py`](scripts/extract_screen_api_deps.py)（本節は `extract_inventory.py` が呼んで出す）。画面（`pages/**/*.vue` と共通シェル＝`app.vue`・`layouts/`・`plugins/`・グローバル `middleware/`）→ コンポーネント（タグ名。`pathPrefix: false` の自動 import）→ composable / utils / stores（識別子の自動 import と明示 import。関数単位で、画面側が使う名前の関数とその関数が同じファイル内で呼ぶ関数だけ）→ API パス（`/api/v1/` の文字列・テンプレート文字列。先頭の `${base}` はファイル内の束縛で展開）→ BE の Controller（クラスとメソッドの `*Mapping` の連結、HTTP メソッド込み）→ パッケージ（[`scope-in.txt`](scope-in.txt)）。

- 範囲内画面: pages 直下ディレクトリの写像（(e) 節）が範囲内で、到達する API に範囲内のものが 1 本以上ある（または API を叩かない）画面と、共通シェル。範囲内画面 289。本節の対象外（A4 で閉じる側）: (e) の範囲外ディレクトリの画面 62、ルートの語が範囲外の機能を指す画面 202（範囲外パッケージ名と、範囲外 API に固有の資源名。例: `teams/[slug]/shift/`）、範囲外 API だけを叩く画面 38。精密な画面棚卸しは A4-0。
- 範囲内 Controller のメソッド単位の閉鎖（[`scope-in-method-closures.txt`](scope-in-method-closures.txt)、陣 A3-2）に載るメソッドの API は閉鎖側（範囲外）として数える。
- 照合: FE 2317 ファイル、BE エンドポイント 3816。先頭の変数が解けず数えなかった API 文字列 4。名前の衝突で過大に拾うことはある（取りこぼしより安全側）。
- 陣: 陣立て書（2026-12-06）の割り当てを規則で付ける（`CAMP_RULES`）。committee → A3-1、payment・billing・receipt → A3-2、ダッシュボード／ウィジェットからだけ呼ばれるもの → A3-3、follow・supporter と公開の events → A3-4、マスター裁可で範囲内へ編入するもの（`scopefolder`、Guardianship が依存する `family` の CareLink と `proxy`、`mail`・`health`）→ A3-6（**編入予定**）、それ以外 → A4（画面側の導線・要素の非表示）。
- 閉鎖中の範囲内 API 巡回 IT（`ExtendedScopeInScopePatrolIT`）の入力 [`scope-in-screen-apis.tsv`](scope-in-screen-apis.tsv) も同じスクリプトで出す（`--tsv`）。再生成漏れは PR 軽量検査（`test_screen_api_deps.py`）が赤にする。
- 巡回の限界: 叩くのは GET だけで、パス変数・必須クエリは Controller の引数の名前と型から埋めたダミー値（存在しない ID 等）。閉鎖の 403 は引数束縛の後（`FeatureGateAspect`）で出るので、範囲外の GET は必須クエリを埋めて閉鎖判定まで届かせ、届かないものは観測不能リスト（`scope_in_patrol_unobservable.tsv`、理由つき）に載せる（範囲外の GET は台帳か観測不能リストのどちらかに必ず載る）。範囲内の GET は存在しない対象の 404・業務上の 400 で止まる行が多く、その先の業務処理（実データでの 5xx）までは見ていない（件数と行は巡回のログ `[A3-0 巡回]` に出る）。POST 等の更新系と画面の表示は対象外（画面は陣 A4 の Playwright 巡回）。

範囲内画面→範囲外 API: **211 件**（HTTP メソッドとパスの組）。陣別: A3-1 2、A3-2 9、A3-3 48、A3-6 5、A4 147

パッケージ別: `recruitment` 38、`advertising` 36、`line` 14、`filesharing` 13、`event` 12、`forms` 8、`property` 8、`seal` 8、`workflow` 8、`payment` 6、`organization` 5、`shift` 5、`team` 5、`faq` 4、`match` 4、`school` 4、`tournament` 4、`village` 4、`billing` 3、`family` 3、`favorite` 3、`returnstayplan` 3、`committee` 2、`corkboard` 2、`matching` 2、`performance` 2、`proxy` 2、`jobmatching` 1、`loyalty` 1、`moderation` 1

| 陣 | 印 | メソッド | API | パッケージ（Controller） | 範囲内画面数 | 呼び出し元の画面（先頭 3） | 呼び出し元のファイル（先頭 2） |
|---|---|---|---|---|---:|---|---|
| A3-1 |  | GET | `/api/v1/committees/{committeeId}/members` | `committee`（CommitteeController） | 7 | `pages/calendar.vue`, `pages/organizations/[slug]/index.vue`, `pages/organizations/[slug]/members.vue` ほか | `components/MemberTable.vue`, `components/schedule/ScheduleTargetPicker.vue` |
| A3-1 |  | DELETE | `/api/v1/committees/{committeeId}/members/{userId}` | `committee`（CommitteeController） | 2 | `pages/organizations/[slug]/members.vue`, `pages/teams/[slug]/members.vue` | `components/MemberTable.vue` |
| A3-2 |  | POST | `/api/v1/me/billing/contracts` | `billing`（BillingContractController） | 1 | `app.vue` | `composables/useBillingApi.ts` |
| A3-2 |  | POST | `/api/v1/organizations/{orgId}/billing/contracts` | `billing`（BillingContractController） | 1 | `app.vue` | `composables/useBillingApi.ts` |
| A3-2 |  | POST | `/api/v1/teams/{teamId}/billing/contracts` | `billing`（BillingContractController） | 1 | `app.vue` | `composables/useBillingApi.ts` |
| A3-2 |  | POST | `/api/v1/admin/stripe/reconcile/{paymentId}` | `payment`（AdminPaymentController） | 2 | `pages/system-admin/index.vue`, `pages/system-admin/teams/deleted.vue` | `composables/system-admin/useSystemAdminDashboard.ts` |
| A3-2 |  | GET | `/api/v1/content-gates/check` | `payment`（ContentGateCheckController） | 3 | `pages/blog/posts/[slug].vue`, `pages/teams/[slug]/announcements.vue`, `pages/users/[userId]/blog/posts/[slug].vue` | `composables/useContentGateApi.ts` |
| A3-2 |  | POST | `/api/v1/payment/connect/onboarding-link` | `payment`（ConnectOnboardingController） | 1 | `pages/me/recruitment-payments.vue` | `composables/useMarketPaymentApi.ts` |
| A3-2 |  | GET | `/api/v1/payment/connect/status` | `payment`（ConnectOnboardingController） | 1 | `pages/me/recruitment-payments.vue` | `composables/useMarketPaymentApi.ts` |
| A3-2 |  | GET | `/api/v1/payment/escrow/received` | `payment`（EscrowPaymentController） | 1 | `pages/me/recruitment-payments.vue` | `composables/useMarketPaymentApi.ts` |
| A3-2 |  | POST | `/api/v1/payment/escrow/{id}/refund` | `payment`（EscrowRefundController） | 1 | `pages/me/recruitment-payments.vue` | `composables/useMarketPaymentApi.ts` |
| A3-3 |  | PATCH | `/api/v1/corkboards/{boardId}/cards/{cardId}/pin` | `corkboard`（CorkboardCardController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `components/widgets/WidgetMyCorkboard.vue` |
| A3-3 |  | GET | `/api/v1/users/me/corkboards/pinned-cards` | `corkboard`（MyPinnedCardsController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `components/widgets/WidgetMyCorkboard.vue` |
| A3-3 |  | PATCH | `/api/v1/cancellation-policies/{id}` | `recruitment`（CancellationPolicyController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | POST | `/api/v1/cancellation-policies/{id}/archive` | `recruitment`（CancellationPolicyController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | POST | `/api/v1/me/market/listings` | `recruitment`（PersonalMarketListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | PATCH | `/api/v1/me/market/listings/{id}` | `recruitment`（PersonalMarketListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | POST | `/api/v1/me/market/listings/{id}/cancel` | `recruitment`（PersonalMarketListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | GET | `/api/v1/me/market/listings/{id}/matches` | `recruitment`（PersonalMarketListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | POST | `/api/v1/me/market/listings/{id}/publish` | `recruitment`（PersonalMarketListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | GET | `/api/v1/me/recruitment-feed` | `recruitment`（MyRecruitmentController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentApplications.ts` |
| A3-3 |  | GET | `/api/v1/me/recruitment-listings` | `recruitment`（MyRecruitmentController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentApplications.ts` |
| A3-3 |  | POST | `/api/v1/organizations/{orgId}/recruitment-listings` | `recruitment`（OrganizationRecruitmentListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | GET | `/api/v1/recruitment-cancellation-records` | `recruitment`（RecruitmentCancellationRecordController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCancellationFee.ts` |
| A3-3 |  | POST | `/api/v1/recruitment-cancellation-records/{recordId}/waive` | `recruitment`（RecruitmentCancellationRecordController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCancellationFee.ts` |
| A3-3 |  | GET | `/api/v1/recruitment-categories` | `recruitment`（RecruitmentCategoryController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | GET | `/api/v1/recruitment-listings/search` | `recruitment`（RecruitmentListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | PATCH | `/api/v1/recruitment-listings/{id}` | `recruitment`（RecruitmentListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | POST | `/api/v1/recruitment-listings/{id}/archive` | `recruitment`（RecruitmentListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | POST | `/api/v1/recruitment-listings/{id}/cancel` | `recruitment`（RecruitmentListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | GET | `/api/v1/recruitment-listings/{id}/cancellation-fee-estimate` | `recruitment`（RecruitmentListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | PUT | `/api/v1/recruitment-listings/{id}/distribution-targets` | `recruitment`（RecruitmentListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentApplications.ts` |
| A3-3 |  | POST | `/api/v1/recruitment-listings/{id}/publish` | `recruitment`（RecruitmentListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | POST | `/api/v1/recruitment-listings/{listingId}/applications` | `recruitment`（RecruitmentApplicationController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentApplications.ts` |
| A3-3 |  | DELETE | `/api/v1/recruitment-listings/{listingId}/applications/me` | `recruitment`（RecruitmentApplicationController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentApplications.ts` |
| A3-3 |  | GET | `/api/v1/recruitment-listings/{listingId}/participants` | `recruitment`（RecruitmentApplicationController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentApplications.ts` |
| A3-3 |  | PATCH | `/api/v1/recruitment-listings/{listingId}/participants/{participantId}/attend` | `recruitment`（RecruitmentApplicationController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentApplications.ts` |
| A3-3 |  | POST | `/api/v1/recruitment-listings/{listingId}/participants/{participantId}/confirm` | `recruitment`（RecruitmentListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentApplications.ts` |
| A3-3 |  | GET | `/api/v1/recruitment/no-shows/me` | `recruitment`（RecruitmentNoShowController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentMatching.ts` |
| A3-3 |  | POST | `/api/v1/recruitment/no-shows/{noShowId}/dispute` | `recruitment`（RecruitmentNoShowController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentMatching.ts` |
| A3-3 |  | GET | `/api/v1/recruitment/penalties/me` | `recruitment`（RecruitmentPenaltyController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentMatching.ts` |
| A3-3 |  | GET | `/api/v1/scopes/{scopeType}/{scopeId}/no-shows` | `recruitment`（RecruitmentNoShowController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentMatching.ts` |
| A3-3 |  | PATCH | `/api/v1/scopes/{scopeType}/{scopeId}/no-shows/{noShowId}/dispute` | `recruitment`（RecruitmentNoShowController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentMatching.ts` |
| A3-3 |  | GET | `/api/v1/scopes/{scopeType}/{scopeId}/penalties` | `recruitment`（RecruitmentPenaltyController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentMatching.ts` |
| A3-3 |  | PUT | `/api/v1/scopes/{scopeType}/{scopeId}/penalty-settings` | `recruitment`（RecruitmentPenaltyController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentMatching.ts` |
| A3-3 |  | POST | `/api/v1/scopes/{scopeType}/{scopeId}/recruitment-listings/{listingId}/participants/{participantId}/no-show` | `recruitment`（RecruitmentNoShowController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentMatching.ts` |
| A3-3 |  | POST | `/api/v1/teams/{teamId}/cancellation-policies` | `recruitment`（TeamCancellationPolicyController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | GET | `/api/v1/teams/{teamId}/recruitment-listings` | `recruitment`（TeamRecruitmentListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | POST | `/api/v1/teams/{teamId}/recruitment-listings` | `recruitment`（TeamRecruitmentListingController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | POST | `/api/v1/teams/{teamId}/recruitment-subcategories` | `recruitment`（TeamRecruitmentSubcategoryController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | POST | `/api/v1/teams/{teamId}/recruitment-subcategories/{subcategoryId}/archive` | `recruitment`（TeamRecruitmentSubcategoryController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/recruitment/useRecruitmentCrud.ts` |
| A3-3 |  | GET | `/api/v1/organizations/{orgId}/tournaments/summary` | `tournament`（OrganizationTournamentSummaryController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/useTournamentWidgetApi.ts` |
| A3-3 |  | GET | `/api/v1/organizations/{orgId}/tournaments/{tId}/divisions/{divId}/standings` | `tournament`（StandingsController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/useTournamentWidgetApi.ts` |
| A3-3 |  | GET | `/api/v1/teams/{teamId}/tournament-history` | `tournament`（StandingsController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/useTournamentWidgetApi.ts` |
| A3-3 |  | GET | `/api/v1/teams/{teamId}/tournament-stats` | `tournament`（StandingsController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/useTournamentWidgetApi.ts` |
| A3-3 |  | POST | `/api/v1/me/pilgrimage/{recommendationId}/visit` | `village`（VillagePilgrimageController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/village/useVillagePhase3Api.ts` |
| A3-3 |  | GET | `/api/v1/me/village-feed` | `village`（VillageFeedController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/village/useVillageApi.ts` |
| A3-3 |  | GET | `/api/v1/villages/{villageId}/lobby/presence` | `village`（VillageLobbyPresenceController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/village/useVillageApi.ts` |
| A3-3 |  | POST | `/api/v1/villages/{villageId}/reports` | `village`（VillageReportController） | 2 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/index.vue` | `composables/village/useVillageFeatureApi.ts` |
| A3-6 | 編入予定（A3-6） | POST | `/api/v1/care-links/invitations/{token}/accept` | `family`（PublicCareLinkController） | 1 | `pages/care-links/invitations/[token].vue` | `composables/useCareLinkApi.ts` |
| A3-6 | 編入予定（A3-6） | POST | `/api/v1/care-links/invitations/{token}/reject` | `family`（PublicCareLinkController） | 1 | `pages/care-links/invitations/[token].vue` | `composables/useCareLinkApi.ts` |
| A3-6 | 編入予定（A3-6） | GET | `/api/v1/me/care-links/recipients` | `family`（CareLinkController） | 1 | `pages/calendar.vue` | `composables/useCareLinkApi.ts` |
| A3-6 | 編入予定（A3-6） | GET | `/api/v1/organizations/{orgId}/proxy-input-consents` | `proxy`（ProxyInputConsentController） | 1 | `pages/admin/proxy-desk.vue` | `composables/useProxyInputApi.ts` |
| A3-6 | 編入予定（A3-6） | GET | `/api/v1/proxy-input-consents/active` | `proxy`（ProxyInputConsentController） | 1 | `pages/admin/proxy-desk.vue` | `composables/useProxyInputApi.ts` |
| A4 |  | GET | `/api/v1/advertiser/account` | `advertising`（AdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | PATCH | `/api/v1/advertiser/account` | `advertising`（AdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | GET | `/api/v1/advertiser/credit-limit-requests` | `advertising`（AdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | POST | `/api/v1/advertiser/credit-limit-requests` | `advertising`（AdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | GET | `/api/v1/advertiser/invoices` | `advertising`（AdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | GET | `/api/v1/advertiser/overview` | `advertising`（AdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | GET | `/api/v1/advertiser/rate-cards` | `advertising`（AdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | GET | `/api/v1/advertiser/rate-simulator` | `advertising`（AdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | POST | `/api/v1/advertiser/register` | `advertising`（AdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | GET | `/api/v1/advertiser/report-schedules` | `advertising`（AdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | POST | `/api/v1/advertiser/report-schedules` | `advertising`（AdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | PUT | `/api/v1/me/ad-preferences` | `advertising`（UserAdPreferencesController） | 3 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/announcements.vue`, `pages/teams/[slug]/index.vue` | `composables/useAdPreferencesApi.ts` |
| A4 |  | POST | `/api/v1/me/ad-reports` | `advertising`（MeAdReportController） | 3 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/announcements.vue`, `pages/teams/[slug]/index.vue` | `composables/useAdDeliveriesApi.ts` |
| A4 |  | GET | `/api/v1/spotlight/content` | `advertising`（SpotlightController） | 3 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/announcements.vue`, `pages/teams/[slug]/index.vue` | `composables/useSpotlightApi.ts` |
| A4 |  | POST | `/api/v1/spotlight/{creativeId}/view` | `advertising`（SpotlightController） | 3 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/announcements.vue`, `pages/teams/[slug]/index.vue` | `composables/useSpotlightApi.ts` |
| A4 |  | POST | `/api/v1/spotlight/{creativeId}/visit` | `advertising`（SpotlightController） | 3 | `pages/organizations/[slug]/index.vue`, `pages/teams/[slug]/announcements.vue`, `pages/teams/[slug]/index.vue` | `composables/useSpotlightApi.ts` |
| A4 |  | GET | `/api/v1/system-admin/ad-credit-limit-requests` | `advertising`（AdvertiserAdminController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | PATCH | `/api/v1/system-admin/ad-credit-limit-requests/{id}/approve` | `advertising`（AdvertiserAdminController） | 1 | `pages/admin/ad-credit-limit-requests.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | PATCH | `/api/v1/system-admin/ad-credit-limit-requests/{id}/reject` | `advertising`（AdvertiserAdminController） | 1 | `pages/admin/ad-credit-limit-requests.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | POST | `/api/v1/system-admin/ad-rate-cards` | `advertising`（AdvertiserAdminController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | DELETE | `/api/v1/system-admin/ad-rate-cards/{id}` | `advertising`（AdvertiserAdminController） | 1 | `pages/admin/ad-rate-cards.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | GET | `/api/v1/system-admin/advertiser-accounts` | `advertising`（AdvertiserAdminController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | PATCH | `/api/v1/system-admin/advertiser-accounts/{id}/approve` | `advertising`（AdvertiserAdminController） | 1 | `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | PATCH | `/api/v1/system-admin/advertiser-accounts/{id}/credit-limit` | `advertising`（AdvertiserAdminController） | 1 | `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | PATCH | `/api/v1/system-admin/advertiser-accounts/{id}/suspend` | `advertising`（AdvertiserAdminController） | 1 | `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | GET | `/api/v1/teams/{teamId}/advertiser/account` | `advertising`（TeamAdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | PATCH | `/api/v1/teams/{teamId}/advertiser/account` | `advertising`（TeamAdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | GET | `/api/v1/teams/{teamId}/advertiser/ad-campaigns` | `advertising`（TeamAdvertiserOperationalAdCampaignController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | POST | `/api/v1/teams/{teamId}/advertiser/ad-campaigns` | `advertising`（TeamAdvertiserOperationalAdCampaignController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | GET | `/api/v1/teams/{teamId}/advertiser/credit-limit-requests` | `advertising`（TeamAdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | POST | `/api/v1/teams/{teamId}/advertiser/credit-limit-requests` | `advertising`（TeamAdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | GET | `/api/v1/teams/{teamId}/advertiser/invoices` | `advertising`（TeamAdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | GET | `/api/v1/teams/{teamId}/advertiser/overview` | `advertising`（TeamAdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | POST | `/api/v1/teams/{teamId}/advertiser/register` | `advertising`（TeamAdvertiserAccountController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | GET | `/api/v1/teams/{teamId}/advertiser/report-schedules` | `advertising`（TeamAdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | POST | `/api/v1/teams/{teamId}/advertiser/report-schedules` | `advertising`（TeamAdvertiserDashboardController） | 3 | `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue`, `pages/admin/advertiser-accounts.vue` | `composables/useAdvertiserApi.ts` |
| A4 |  | POST | `/api/v1/events/checkin` | `event`（EventCheckinController） | 1 | `pages/calendar.vue` | `composables/useEventApi.ts` |
| A4 |  | GET | `/api/v1/events/{eventId}/channel` | `event`（EventChatController） | 1 | `pages/calendar.vue` | `composables/useEventChatChannel.ts` |
| A4 |  | GET | `/api/v1/events/{eventId}/checkins` | `event`（EventCheckinController） | 1 | `pages/calendar.vue` | `composables/useEventApi.ts` |
| A4 |  | GET | `/api/v1/events/{eventId}/delegations` | `event`（EventDelegationController） | 1 | `pages/calendar.vue` | `composables/useEventDelegationApi.ts` |
| A4 |  | POST | `/api/v1/events/{eventId}/delegations/{delegationId}/checkin` | `event`（EventDelegationController） | 1 | `pages/calendar.vue` | `composables/useEventDelegationApi.ts` |
| A4 |  | GET | `/api/v1/events/{eventId}/invite-tokens` | `event`（EventInviteTokenController） | 2 | `pages/organizations/[slug]/invites.vue`, `pages/teams/[slug]/invites.vue` | `components/InviteTokenList.vue` |
| A4 |  | POST | `/api/v1/events/{eventId}/invite-tokens` | `event`（EventInviteTokenController） | 2 | `pages/organizations/[slug]/invites.vue`, `pages/teams/[slug]/invites.vue` | `components/InviteTokenList.vue` |
| A4 |  | POST | `/api/v1/events/{eventId}/registrations` | `event`（EventRegistrationController） | 1 | `pages/calendar.vue` | `composables/useEventApi.ts` |
| A4 |  | POST | `/api/v1/events/{eventId}/registrations/{registrationId}/approve` | `event`（EventRegistrationController） | 1 | `pages/calendar.vue` | `composables/useEventApi.ts` |
| A4 |  | POST | `/api/v1/events/{eventId}/registrations/{registrationId}/reject` | `event`（EventRegistrationController） | 1 | `pages/calendar.vue` | `composables/useEventApi.ts` |
| A4 |  | GET | `/api/v1/events/{eventId}/tickets` | `event`（EventTicketController） | 1 | `pages/calendar.vue` | `composables/useEventApi.ts` |
| A4 |  | POST | `/api/v1/events/{eventId}/timetable` | `event`（EventTimetableController） | 1 | `pages/calendar.vue` | `composables/useEventApi.ts` |
| A4 |  | PUT | `/api/v1/admin/organizations/{orgId}/faqs` | `faq`（AdminFaqController） | 2 | `pages/organizations/[slug]/settings/faq-settings.vue`, `pages/teams/[slug]/settings/faq-settings.vue` | `composables/useFaqApi.ts` |
| A4 |  | PUT | `/api/v1/admin/teams/{teamId}/faqs` | `faq`（AdminFaqController） | 2 | `pages/organizations/[slug]/settings/faq-settings.vue`, `pages/teams/[slug]/settings/faq-settings.vue` | `composables/useFaqApi.ts` |
| A4 |  | GET | `/api/v1/public/organizations/{slug}/faqs` | `faq`（PublicFaqController） | 1 | `pages/public/organizations/[slug]/index.vue` | `composables/useFaqApi.ts` |
| A4 |  | GET | `/api/v1/public/teams/{teamId}/faqs` | `faq`（PublicFaqController） | 1 | `pages/public/teams/[slug]/index.vue` | `composables/useFaqApi.ts` |
| A4 |  | POST | `/api/v1/me/favorites` | `favorite`（FavoriteController） | 5 | `pages/organizations/[slug].vue`, `pages/organizations/[slug]/kb.vue`, `pages/teams/[slug].vue` ほか | `composables/useFavoritesApi.ts` |
| A4 |  | GET | `/api/v1/me/favorites/check` | `favorite`（FavoriteController） | 5 | `pages/organizations/[slug].vue`, `pages/organizations/[slug]/kb.vue`, `pages/teams/[slug].vue` ほか | `composables/useFavoritesApi.ts` |
| A4 |  | DELETE | `/api/v1/me/favorites/{favoriteId}` | `favorite`（FavoriteController） | 5 | `pages/organizations/[slug].vue`, `pages/organizations/[slug]/kb.vue`, `pages/teams/[slug].vue` ほか | `composables/useFavoritesApi.ts` |
| A4 |  | POST | `/api/v1/files` | `filesharing`（SharedFileController） | 2 | `pages/organizations/[slug]/files.vue`, `pages/teams/[slug]/files.vue` | `composables/useFileSharingApi.ts` |
| A4 |  | POST | `/api/v1/files/folders` | `filesharing`（SharedFolderController） | 3 | `pages/activities/[id].vue`, `pages/organizations/[slug]/files.vue`, `pages/teams/[slug]/files.vue` | `composables/useFileSharingApi.ts` |
| A4 |  | POST | `/api/v1/files/presign-upload` | `filesharing`（SharedFileController） | 3 | `pages/activities/[id].vue`, `pages/organizations/[slug]/files.vue`, `pages/teams/[slug]/files.vue` | `composables/useFileSharingApi.ts` |
| A4 |  | DELETE | `/api/v1/files/{fileId}` | `filesharing`（SharedFileController） | 2 | `pages/organizations/[slug]/files.vue`, `pages/teams/[slug]/files.vue` | `composables/useFileSharingApi.ts` |
| A4 |  | PATCH | `/api/v1/files/{fileId}` | `filesharing`（SharedFileController） | 2 | `pages/organizations/[slug]/files.vue`, `pages/teams/[slug]/files.vue` | `composables/useFileSharingApi.ts` |
| A4 |  | POST | `/api/v1/files/{fileId}/comments` | `filesharing`（FileCommentController） | 2 | `pages/organizations/[slug]/files.vue`, `pages/teams/[slug]/files.vue` | `composables/useFileSharingApi.ts` |
| A4 |  | GET | `/api/v1/files/{fileId}/download-url` | `filesharing`（SharedFileController） | 3 | `pages/activities/[id].vue`, `pages/organizations/[slug]/files.vue`, `pages/teams/[slug]/files.vue` | `composables/useFileSharingApi.ts` |
| A4 |  | POST | `/api/v1/files/{fileId}/links` | `filesharing`（FileLinkController） | 2 | `pages/organizations/[slug]/files.vue`, `pages/teams/[slug]/files.vue` | `composables/useFileSharingApi.ts` |
| A4 |  | DELETE | `/api/v1/files/{fileId}/links/{linkId}` | `filesharing`（FileLinkController） | 2 | `pages/organizations/[slug]/files.vue`, `pages/teams/[slug]/files.vue` | `composables/useFileSharingApi.ts` |
| A4 |  | POST | `/api/v1/files/{fileId}/stars` | `filesharing`（FileStarController） | 2 | `pages/organizations/[slug]/files.vue`, `pages/teams/[slug]/files.vue` | `composables/useFileSharingApi.ts` |
| A4 |  | POST | `/api/v1/files/{fileId}/tags` | `filesharing`（FileTagController） | 2 | `pages/organizations/[slug]/files.vue`, `pages/teams/[slug]/files.vue` | `composables/useFileSharingApi.ts` |
| A4 |  | POST | `/api/v1/files/{fileId}/versions` | `filesharing`（FileVersionController） | 2 | `pages/organizations/[slug]/files.vue`, `pages/teams/[slug]/files.vue` | `composables/useFileSharingApi.ts` |
| A4 |  | POST | `/api/v1/me/folders` | `filesharing`（PersonalFolderController） | 2 | `pages/organizations/[slug]/files.vue`, `pages/teams/[slug]/files.vue` | `composables/useFileSharingApi.ts` |
| A4 |  | POST | `/api/v1/{scopeType}/{scopeId}/form-submissions` | `forms`（FormSubmissionController） | 13 | `pages/admin/schedule-settings.vue`, `pages/calendar.vue`, `pages/care-links/invitations/[token].vue` ほか | `composables/schedule/useSchedulePersonal.ts`, `composables/useCareLinkApi.ts` ほか |
| A4 |  | DELETE | `/api/v1/{scopeType}/{scopeId}/form-submissions/{submissionId}` | `forms`（FormSubmissionController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinAttachments.ts`, `composables/bulletin/useBulletinReplies.ts` ほか |
| A4 |  | GET | `/api/v1/{scopeType}/{scopeId}/form-submissions/{submissionId}` | `forms`（FormSubmissionController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinReplies.ts`, `composables/useTimelineApi.ts` |
| A4 |  | PUT | `/api/v1/{scopeType}/{scopeId}/form-submissions/{submissionId}` | `forms`（FormSubmissionController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinReplies.ts`, `composables/useTimelineApi.ts` |
| A4 |  | POST | `/api/v1/{scopeType}/{scopeId}/form-templates` | `forms`（FormTemplateController） | 13 | `pages/admin/schedule-settings.vue`, `pages/calendar.vue`, `pages/care-links/invitations/[token].vue` ほか | `composables/schedule/useSchedulePersonal.ts`, `composables/useCareLinkApi.ts` ほか |
| A4 |  | DELETE | `/api/v1/{scopeType}/{scopeId}/form-templates/{templateId}` | `forms`（FormTemplateController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinAttachments.ts`, `composables/bulletin/useBulletinReplies.ts` ほか |
| A4 |  | GET | `/api/v1/{scopeType}/{scopeId}/form-templates/{templateId}` | `forms`（FormTemplateController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinReplies.ts`, `composables/useTimelineApi.ts` |
| A4 |  | PUT | `/api/v1/{scopeType}/{scopeId}/form-templates/{templateId}` | `forms`（FormTemplateController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinReplies.ts`, `composables/useTimelineApi.ts` |
| A4 |  | POST | `/api/v1/jobs/check-ins` | `jobmatching`（JobCheckInController） | 1 | `plugins/jobCheckInOnlineFlush.client.ts` | `composables/jobs/useJobCheckInApi.ts` |
| A4 |  | DELETE | `/api/v1/organizations/{orgId}/line/config` | `line`（LineBotConfigController） | 1 | `pages/admin/line-settings.vue` | `composables/useLineConfigApi.ts` |
| A4 |  | GET | `/api/v1/organizations/{orgId}/line/config` | `line`（LineBotConfigController） | 1 | `pages/admin/line-settings.vue` | `composables/useLineConfigApi.ts` |
| A4 |  | POST | `/api/v1/organizations/{orgId}/line/config` | `line`（LineBotConfigController） | 1 | `pages/admin/line-settings.vue` | `composables/useLineConfigApi.ts` |
| A4 |  | PUT | `/api/v1/organizations/{orgId}/line/config` | `line`（LineBotConfigController） | 1 | `pages/admin/line-settings.vue` | `composables/useLineConfigApi.ts` |
| A4 |  | GET | `/api/v1/organizations/{orgId}/sns/feeds` | `line`（SnsFeedConfigController） | 1 | `pages/admin/sns-settings.vue` | `composables/useSnsFeedApi.ts` |
| A4 |  | POST | `/api/v1/organizations/{orgId}/sns/feeds` | `line`（SnsFeedConfigController） | 1 | `pages/admin/sns-settings.vue` | `composables/useSnsFeedApi.ts` |
| A4 |  | DELETE | `/api/v1/teams/{teamId}/line/config` | `line`（LineBotConfigController） | 1 | `pages/admin/line-settings.vue` | `composables/useLineConfigApi.ts` |
| A4 |  | GET | `/api/v1/teams/{teamId}/line/config` | `line`（LineBotConfigController） | 1 | `pages/admin/line-settings.vue` | `composables/useLineConfigApi.ts` |
| A4 |  | POST | `/api/v1/teams/{teamId}/line/config` | `line`（LineBotConfigController） | 1 | `pages/admin/line-settings.vue` | `composables/useLineConfigApi.ts` |
| A4 |  | PUT | `/api/v1/teams/{teamId}/line/config` | `line`（LineBotConfigController） | 1 | `pages/admin/line-settings.vue` | `composables/useLineConfigApi.ts` |
| A4 |  | GET | `/api/v1/teams/{teamId}/sns/feeds` | `line`（SnsFeedConfigController） | 1 | `pages/admin/sns-settings.vue` | `composables/useSnsFeedApi.ts` |
| A4 |  | POST | `/api/v1/teams/{teamId}/sns/feeds` | `line`（SnsFeedConfigController） | 1 | `pages/admin/sns-settings.vue` | `composables/useSnsFeedApi.ts` |
| A4 |  | DELETE | `/api/v1/users/me/line/link` | `line`（UserLineController） | 2 | `pages/settings/account.vue`, `pages/settings/linked-accounts.vue` | `composables/useUserSettingsApi.ts` |
| A4 |  | GET | `/api/v1/users/me/line/status` | `line`（UserLineController） | 2 | `pages/settings/account.vue`, `pages/settings/linked-accounts.vue` | `composables/useUserSettingsApi.ts` |
| A4 |  | POST | `/api/v1/loyalty/award-requests/{requestId}/cancel/me` | `loyalty`（LoyaltyController） | 2 | `pages/organizations/[slug].vue`, `pages/teams/[slug].vue` | `composables/useTeamLoyaltyApi.ts` |
| A4 |  | GET | `/api/v1/organizations/{orgId}/teams/{teamId}/matches` | `match`（MatchRecordController） | 5 | `pages/calendar.vue`, `pages/organizations/[slug]/index.vue`, `pages/organizations/[slug]/schedule.vue` ほか | `composables/match/useMatchApi.ts` |
| A4 |  | POST | `/api/v1/organizations/{orgId}/teams/{teamId}/matches` | `match`（MatchRecordController） | 5 | `pages/calendar.vue`, `pages/organizations/[slug]/index.vue`, `pages/organizations/[slug]/schedule.vue` ほか | `composables/match/useMatchApi.ts` |
| A4 |  | GET | `/api/v1/teams/{teamId}/matches` | `match`（MatchRecordController） | 5 | `pages/calendar.vue`, `pages/organizations/[slug]/index.vue`, `pages/organizations/[slug]/schedule.vue` ほか | `composables/match/useMatchApi.ts` |
| A4 |  | POST | `/api/v1/teams/{teamId}/matches` | `match`（MatchRecordController） | 5 | `pages/calendar.vue`, `pages/organizations/[slug]/index.vue`, `pages/organizations/[slug]/schedule.vue` ほか | `composables/match/useMatchApi.ts` |
| A4 |  | GET | `/api/v1/matching/requests/{id}/proposals` | `matching`（MatchProposalController） | 7 | `pages/organizations/[slug]/info.vue`, `pages/organizations/[slug]/teams/search.vue`, `pages/organizations/index.vue` ほか | `composables/useMatchingApi.ts` |
| A4 |  | POST | `/api/v1/teams/{teamId}/matching/requests` | `matching`（MatchRequestController） | 7 | `pages/organizations/[slug]/info.vue`, `pages/organizations/[slug]/teams/search.vue`, `pages/organizations/index.vue` ほか | `composables/useMatchingApi.ts` |
| A4 |  | GET | `/api/v1/system-admin/reports` | `moderation`（SystemAdminReportController） | 1 | `pages/admin/feedbacks.vue` | `composables/useAdminReportApi.ts` |
| A4 |  | DELETE | `/api/v1/organizations/{slug}/follow` | `organization`（OrganizationController） | 1 | `pages/organizations/[slug].vue` | `composables/useOrganizationApi.ts` |
| A4 |  | POST | `/api/v1/organizations/{slug}/follow` | `organization`（OrganizationController） | 2 | `pages/organizations/[slug].vue`, `pages/organizations/search.vue` | `composables/useOrganizationApi.ts` |
| A4 |  | GET | `/api/v1/organizations/{slug}/follow/status` | `organization`（OrganizationController） | 2 | `pages/organizations/[slug].vue`, `pages/teams/[slug].vue` | `composables/useOrganizationApi.ts` |
| A4 |  | GET | `/api/v1/organizations/{slug}/supporter-applications` | `organization`（OrganizationController） | 40 | `pages/activities/[id].vue`, `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue` ほか | `composables/useOrganizationApi.ts` |
| A4 |  | GET | `/api/v1/organizations/{slug}/supporters` | `organization`（OrganizationController） | 40 | `pages/activities/[id].vue`, `pages/admin/ad-credit-limit-requests.vue`, `pages/admin/ad-rate-cards.vue` ほか | `composables/useOrganizationApi.ts` |
| A4 |  | GET | `/api/v1/teams/{teamId}/schedules/{scheduleId}/performance` | `performance`（PerformanceStatsController） | 10 | `pages/admin/schedule-settings.vue`, `pages/calendar.vue`, `pages/organizations/[slug]/index.vue` ほか | `composables/schedule/useScheduleAnalytics.ts` |
| A4 |  | POST | `/api/v1/teams/{teamId}/schedules/{scheduleId}/performance/records/bulk` | `performance`（PerformanceScheduleController） | 10 | `pages/admin/schedule-settings.vue`, `pages/calendar.vue`, `pages/organizations/[slug]/index.vue` ほか | `composables/schedule/useScheduleAnalytics.ts` |
| A4 |  | POST | `/api/v1/{scope}/{scopeId}/property-history` | `property`（PropertyWorkPackageController） | 13 | `pages/admin/schedule-settings.vue`, `pages/calendar.vue`, `pages/care-links/invitations/[token].vue` ほか | `composables/schedule/useSchedulePersonal.ts`, `composables/useCareLinkApi.ts` ほか |
| A4 |  | DELETE | `/api/v1/{scope}/{scopeId}/property-history/{packageId}` | `property`（PropertyWorkPackageController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinAttachments.ts`, `composables/bulletin/useBulletinReplies.ts` ほか |
| A4 |  | GET | `/api/v1/{scope}/{scopeId}/property-history/{packageId}` | `property`（PropertyWorkPackageController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinReplies.ts`, `composables/useTimelineApi.ts` |
| A4 |  | PUT | `/api/v1/{scope}/{scopeId}/property-history/{packageId}` | `property`（PropertyWorkPackageController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinReplies.ts`, `composables/useTimelineApi.ts` |
| A4 |  | POST | `/api/v1/{scope}/{scopeId}/vendors` | `property`（VendorController） | 13 | `pages/admin/schedule-settings.vue`, `pages/calendar.vue`, `pages/care-links/invitations/[token].vue` ほか | `composables/schedule/useSchedulePersonal.ts`, `composables/useCareLinkApi.ts` ほか |
| A4 |  | DELETE | `/api/v1/{scope}/{scopeId}/vendors/{vendorId}` | `property`（VendorController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinAttachments.ts`, `composables/bulletin/useBulletinReplies.ts` ほか |
| A4 |  | GET | `/api/v1/{scope}/{scopeId}/vendors/{vendorId}` | `property`（VendorController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinReplies.ts`, `composables/useTimelineApi.ts` |
| A4 |  | PUT | `/api/v1/{scope}/{scopeId}/vendors/{vendorId}` | `property`（VendorController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinReplies.ts`, `composables/useTimelineApi.ts` |
| A4 |  | DELETE | `/api/v1/me/return-stay-plans/{planId}` | `returnstayplan`（ReturnStayPlanController） | 2 | `pages/organizations/[slug]/members.vue`, `pages/teams/[slug]/members.vue` | `composables/returnStayPlan/useReturnStayPlanApi.ts` |
| A4 |  | PUT | `/api/v1/me/return-stay-plans/{planId}` | `returnstayplan`（ReturnStayPlanController） | 2 | `pages/organizations/[slug]/members.vue`, `pages/teams/[slug]/members.vue` | `composables/returnStayPlan/useReturnStayPlanApi.ts` |
| A4 |  | GET | `/api/v1/teams/{slug}/members/return-stay-plans` | `returnstayplan`（ReturnStayPlanTeamController） | 2 | `pages/organizations/[slug]/members.vue`, `pages/teams/[slug]/members.vue` | `composables/returnStayPlan/useReturnStayPlanTeamApi.ts` |
| A4 |  | GET | `/api/v1/me/attendance/statistics/term` | `school`（AttendanceStatisticsController） | 1 | `pages/teams/[slug]/school-attendance/statistics.vue` | `composables/useAttendanceStatisticsApi.ts` |
| A4 |  | GET | `/api/v1/teams/{teamId}/attendance/export` | `school`（AttendanceStatisticsController） | 1 | `pages/teams/[slug]/school-attendance/statistics.vue` | `composables/useAttendanceStatisticsApi.ts` |
| A4 |  | GET | `/api/v1/teams/{teamId}/attendance/permissions` | `school`（AttendancePermissionController） | 2 | `pages/teams/[slug]/index.vue`, `pages/teams/[slug]/school-attendance/statistics.vue` | `composables/useAttendancePermissionsApi.ts` |
| A4 |  | GET | `/api/v1/teams/{teamId}/attendance/statistics/monthly` | `school`（AttendanceStatisticsController） | 1 | `pages/teams/[slug]/school-attendance/statistics.vue` | `composables/useAttendanceStatisticsApi.ts` |
| A4 |  | POST | `/api/v1/users/{userId}/seals` | `seal`（SealController） | 3 | `pages/organizations/[slug]/circulation.vue`, `pages/settings/account.vue`, `pages/teams/[slug]/circulation.vue` | `composables/useSealApi.ts` |
| A4 |  | POST | `/api/v1/users/{userId}/seals/regenerate` | `seal`（SealController） | 1 | `pages/settings/account.vue` | `composables/useSealApi.ts` |
| A4 |  | GET | `/api/v1/users/{userId}/seals/scope-defaults` | `seal`（SealController） | 1 | `pages/settings/account.vue` | `composables/useSealApi.ts` |
| A4 |  | PUT | `/api/v1/users/{userId}/seals/scope-defaults` | `seal`（SealController） | 3 | `pages/organizations/[slug]/circulation.vue`, `pages/settings/account.vue`, `pages/teams/[slug]/circulation.vue` | `composables/useSealApi.ts` |
| A4 |  | DELETE | `/api/v1/users/{userId}/seals/{sealId}` | `seal`（SealController） | 3 | `pages/organizations/[slug]/circulation.vue`, `pages/settings/account.vue`, `pages/teams/[slug]/circulation.vue` | `composables/useSealApi.ts` |
| A4 |  | GET | `/api/v1/users/{userId}/seals/{sealId}` | `seal`（SealController） | 3 | `pages/organizations/[slug]/circulation.vue`, `pages/settings/account.vue`, `pages/teams/[slug]/circulation.vue` | `composables/useSealApi.ts` |
| A4 |  | PUT | `/api/v1/users/{userId}/seals/{sealId}` | `seal`（SealController） | 3 | `pages/organizations/[slug]/circulation.vue`, `pages/settings/account.vue`, `pages/teams/[slug]/circulation.vue` | `composables/useSealApi.ts` |
| A4 |  | POST | `/api/v1/users/{userId}/stamps` | `seal`（SealStampController） | 2 | `pages/organizations/[slug]/circulation.vue`, `pages/teams/[slug]/circulation.vue` | `composables/useSealApi.ts` |
| A4 |  | GET | `/api/v1/shifts/hourly-rate` | `shift`（ShiftAvailabilityController） | 1 | `pages/teams/[slug]/settings/hourly-rate.vue` | `composables/shift/useShiftHourlyRateApi.ts` |
| A4 |  | POST | `/api/v1/shifts/hourly-rate` | `shift`（ShiftAvailabilityController） | 1 | `pages/teams/[slug]/settings/hourly-rate.vue` | `composables/shift/useShiftHourlyRateApi.ts` |
| A4 |  | GET | `/api/v1/shifts/hourly-rates` | `shift`（ShiftAvailabilityController） | 1 | `pages/teams/[slug]/settings/hourly-rate.vue` | `composables/shift/useShiftHourlyRateApi.ts` |
| A4 |  | GET | `/api/v1/shifts/positions` | `shift`（ShiftPositionController） | 1 | `pages/my/shift-request.vue` | `composables/shift/useShiftPositionApi.ts` |
| A4 |  | GET | `/api/v1/shifts/schedules/{scheduleId}/slots` | `shift`（ShiftSlotController） | 1 | `pages/my/shift-request.vue` | `composables/useShiftSlotApi.ts` |
| A4 |  | DELETE | `/api/v1/teams/{slug}/follow` | `team`（TeamController） | 1 | `pages/teams/[slug].vue` | `composables/team/useTeamSupporters.ts` |
| A4 |  | POST | `/api/v1/teams/{slug}/follow` | `team`（TeamController） | 2 | `pages/teams/[slug].vue`, `pages/teams/search.vue` | `composables/team/useTeamSupporters.ts` |
| A4 |  | GET | `/api/v1/teams/{slug}/follow/status` | `team`（TeamController） | 2 | `pages/organizations/[slug].vue`, `pages/teams/[slug].vue` | `composables/team/useTeamSupporters.ts` |
| A4 |  | GET | `/api/v1/teams/{slug}/supporter-applications` | `team`（TeamController） | 44 | `layouts/organization.vue`, `layouts/team.vue`, `pages/activities/[id].vue` ほか | `composables/team/useTeamSupporters.ts` |
| A4 |  | GET | `/api/v1/teams/{slug}/supporters` | `team`（TeamController） | 44 | `layouts/organization.vue`, `layouts/team.vue`, `pages/activities/[id].vue` ほか | `composables/team/useTeamSupporters.ts` |
| A4 |  | POST | `/api/v1/{scopeType}/{scopeId}/workflow-requests` | `workflow`（WorkflowRequestController） | 13 | `pages/admin/schedule-settings.vue`, `pages/calendar.vue`, `pages/care-links/invitations/[token].vue` ほか | `composables/schedule/useSchedulePersonal.ts`, `composables/useCareLinkApi.ts` ほか |
| A4 |  | DELETE | `/api/v1/{scopeType}/{scopeId}/workflow-requests/{requestId}` | `workflow`（WorkflowRequestController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinAttachments.ts`, `composables/bulletin/useBulletinReplies.ts` ほか |
| A4 |  | GET | `/api/v1/{scopeType}/{scopeId}/workflow-requests/{requestId}` | `workflow`（WorkflowRequestController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinReplies.ts`, `composables/useTimelineApi.ts` |
| A4 |  | PUT | `/api/v1/{scopeType}/{scopeId}/workflow-requests/{requestId}` | `workflow`（WorkflowRequestController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinReplies.ts`, `composables/useTimelineApi.ts` |
| A4 |  | POST | `/api/v1/{scopeType}/{scopeId}/workflow-templates` | `workflow`（WorkflowTemplateController） | 13 | `pages/admin/schedule-settings.vue`, `pages/calendar.vue`, `pages/care-links/invitations/[token].vue` ほか | `composables/schedule/useSchedulePersonal.ts`, `composables/useCareLinkApi.ts` ほか |
| A4 |  | DELETE | `/api/v1/{scopeType}/{scopeId}/workflow-templates/{templateId}` | `workflow`（WorkflowTemplateController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinAttachments.ts`, `composables/bulletin/useBulletinReplies.ts` ほか |
| A4 |  | GET | `/api/v1/{scopeType}/{scopeId}/workflow-templates/{templateId}` | `workflow`（WorkflowTemplateController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinReplies.ts`, `composables/useTimelineApi.ts` |
| A4 |  | PUT | `/api/v1/{scopeType}/{scopeId}/workflow-templates/{templateId}` | `workflow`（WorkflowTemplateController） | 8 | `pages/admin/bulletin-categories.vue`, `pages/organizations/[slug]/bulletin.vue`, `pages/organizations/[slug]/timeline.vue` ほか | `composables/bulletin/useBulletinReplies.ts`, `composables/useTimelineApi.ts` |

(e) は A0 のディレクトリ名からの写像で、保留を含む。ページ単位の判定の正本は (g)（陣 A4-0）。

## (g) frontend/app/pages の全ページ棚卸し（陣 A4-0）

- 対象: `frontend/app/pages/` の全 `.vue`（`e2e/` を除く）。ファイルパスから Nuxt のルートを作り、動的セグメントを `*`、catch-all を `**` に正規化したルートパターンごとに判定した。生成は [`scripts/page_inventory.py`](scripts/page_inventory.py)。
- 機械判定: ページ本体と、そこから辿る composable（推移的）・コンポーネント（基盤 API しか見つからないときだけ 1〜2 段）の `/api/v1/...` リテラルを、BE の全 `@RestController` のエンドポイントとセグメント単位で照合して BE パッケージを得る。範囲外 API だけ→範囲外、範囲内 API だけ→範囲内、混在・API なし→人手判定。
- 人手判定: [`scripts/page_route_rules.py`](scripts/page_route_rules.py)（マスター裁可・用途による判定。理由つき）。機械判定より優先する。
- 正本: [`scope-in-routes.txt`](scope-in-routes.txt)（範囲内）と [`scope-out-routes.txt`](scope-out-routes.txt)（範囲外。A4-1 の閉鎖プレフィクス）。全ページがどちらか一方にだけ属することを `scripts/test_page_inventory.py` が検査する（PR 軽量検査で実行）。

| 区分 | 範囲内 | 範囲外 | 要判断 | 計 |
|---|---:|---:|---:|---:|
| 全ページ | 231 | 333 | 0 | 564 |
| うちチーム・組織配下（`teams/`・`organizations/`） | 98 | 166 | 0 | 264 |
| うちその他 | 133 | 167 | 0 | 300 |
| ルートパターン | 229 | 333 | 0 | 562 |

判定の出どころ（ページ数）: 機械判定 326、人手判定 238。範囲外にはこのほか、範囲内の動的ページのうち特定の値だけ閉じる「具体値の閉鎖」9 件（`/features/*` の shift・billing・matching・forms、`/use-cases/*` の範囲外事例）を載せる。

### (e) の判定保留 12 件の確定

| ディレクトリ | 範囲内 | 範囲外 | 要判断 | 確定内容 |
|---|---:|---:|---:|---|
| `pages/blog/` | 3 | 0 | 0 | ブログ（cms）。範囲内 |
| `pages/care-links/` | 1 | 0 | 0 | CareLink 招待の受諾。裁可5 で範囲内 |
| `pages/confirmations/` | 1 | 0 | 0 | 確認通知（notification）。範囲内 |
| `pages/discover/` | 2 | 0 | 0 | チーム・組織の公開検索（publicview・team）。範囲内 |
| `pages/features/` | 1 | 0 | 0 | LP の機能紹介。範囲内。範囲外の slug 4 件は具体値で閉じる |
| `pages/help/` | 2 | 0 | 0 | 静的ヘルプ。範囲内 |
| `pages/invite/` | 1 | 0 | 0 | 招待トークンの受諾（role）。範囲内 |
| `pages/me/` | 7 | 19 | 0 | ページ単位に判定（Guardianship・CareLink・ブログは範囲内。決済・募集・村・学校出欠・時間割・広告・市場・求人・大会・試合分析は範囲外） |
| `pages/my/` | 7 | 28 | 0 | ページ単位に判定（トップ・参加申請・活動記録・プロジェクト・会員証・代理依頼は範囲内、他は範囲外） |
| `pages/shared/` | 0 | 1 | 0 | ファイル共有リンク（filesharing）。範囲外 |
| `pages/use-cases/` | 1 | 0 | 0 | LP の業種事例。範囲内。範囲外の事例 5 件は具体値で閉じる |
| `pages/wallet/` | 0 | 8 | 0 | ポイントカード財布（pointcard）。範囲外 |

### 要判断

なし。

### 注意事項

- 裁可1 の `scopefolder` は `/api/v1/me/scope-folders`（チーム・組織一覧のフォルダ分け）で、`/teams`・`/organizations` の一覧が使う。`pages/scopes/`（A0 の (e) で `scopefolder(推定)` とした）は実際には `recruitment` の無断欠席・ペナルティ画面で、範囲外と判定した。
- 範囲内のページでも、範囲外の要素（ウィジェット・併記・決済ゲート・FAQ 欄）を含むものがある。画面内の要素の除去は A3-3・A4-2 で扱う（本棚卸しはページ単位）。
- facade composable（`useTeamApi`・`useUserSettingsApi`・`useSystemAdminApi` など）は使わない関数の API まで巻き込むため、混在の多くは見かけ上のもの。人手判定の理由に明記した。

## 全体合計

| 項目 | 件数 | 内訳・備考 |
|---|---:|---|
| 範囲外パッケージ数 | 71 | 補正後の範囲内（実在 51）を除く全 top-level パッケージ |
| (a) 範囲外 `@RestController` ファイル数 | 506 | クラス単位 `@RequireFeature` 済 506、メソッド単位のみ 0、未付与 0 |
| (b) 範囲外 `@Scheduled` メソッド数 | 100 | `@BackgroundFeaturePolicy` 済 100（未付与 0）。(b'') 閉鎖キー入り SKIP 62、keep-running 38（ALWAYS。[一覧](background-keep-running.txt)） |
| (c) 範囲外 EventListener 数 | 153 | |
| (d) permitAll の範囲外パス | 32 | 重複を除いた数。範囲内と判定したパス 51 は除く。照合不能 6 |
| (e) 範囲外ページディレクトリ | 20 | 判定保留 12 は件数に含めない。範囲内ページ 25 |
| (g) ページ棚卸し（ページ数） | 564 | 範囲内 231・範囲外 333・要判断 0（チーム・組織配下 264: 範囲内 98・範囲外 166・要判断 0） |

### 注意事項

- (b') が全件 policy 済みかどうかは注釈ブロックの検出結果。閉鎖（A2）の前に実ファイルで `DROP_WHEN_DISABLED` の動作を確認すること。
- (a') の 506 件はクラス単位の付与がある。うち閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` を含むもの 506 件（A1 の完了条件は (a) と同数。番人 `EarlyReleaseClosureGuardTest`）。
- `matching` は都道府県マスタ API のみ範囲内。残りの `matching` Controller と `matching` ページ（`pages/matching/`）は範囲外として数える。
- 照合不能の permitAll パスは手動確認が必要（`/swagger-ui/**` などは範囲の外か内かを A3 で確定する）。
