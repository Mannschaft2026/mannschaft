# 範囲外機能の棚卸し（戦役 CMP-261201-2347）

本表は範囲外パッケージの閉鎖作業（陣 A1〜A4）の出発点である。数値は `scripts/extract_inventory.py` の機械抽出結果で、手作業で書き換えない。範囲の定義を変えたら [`scope-in.txt`](scope-in.txt) を直して再生成する。全体の位置づけは [README](README.md) を参照。

## 抽出規則

- 範囲内: `backend/src/main/java/com/mannschaft/app/` 直下のうち、[`scope-in.txt`](scope-in.txt) に載るパッケージ（補正後の 51 実在）。`publicview`、`landing`、`postal` は補正で範囲内へ移した。`matching/controller/MasterDataController.java` は都道府県マスタ API だけ範囲内とし、`matching` の他は範囲外。`supportaccess/controller/MySupportAccessController.java` は本人側のサポート閲覧 API（`/api/v1/me/support-access`）だけ範囲内とし（戦役 Z-B・マスター裁可 2026-12-06）、運営側の `supportaccess` は範囲外。
- 対象: 範囲外パッケージ 72 件。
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
| `supportaccess` | 1 | 1 | 0 | 3 | 3 | 7 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `supporter` | 0 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `sync` | 1 | 1 | 0 | 1 | 1 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `ticket` | 5 | 5 | 0 | 3 | 3 | 2 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `timetable` | 17 | 17 | 0 | 0 | 0 | 7 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `tournament` | 23 | 23 | 0 | 0 | 0 | 3 | 11 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `venue` | 1 | 1 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `village` | 29 | 29 | 0 | 9 | 9 | 4 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope` |
| `webhook` | 4 | 4 | 0 | 0 | 0 | 0 | 1 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_WEBHOOK_SYNC_ENABLED` → `webhook-sync` |
| `workflow` | 6 | 6 | 0 | 0 | 0 | 0 | 0 | `FEATURE_EXTENDED_SCOPE_ENABLED` → `extended-scope`<br>`FEATURE_WORKFLOW_FORMS_ENABLED` → `workflow-forms` |
| **合計（72 パッケージ）** | **507** | **507** | **0** | **103** | **103** | **160** | **32** | |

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

(e) は A0 のディレクトリ名からの写像で、保留を含む。ページ単位の判定の正本は (g)（陣 A4-0）。

## (g) frontend/app/pages の全ページ棚卸し（陣 A4-0）

- 対象: `frontend/app/pages/` の全 `.vue`（`e2e/` を除く）。ファイルパスから Nuxt のルートを作り、動的セグメントを `*`、catch-all を `**` に正規化したルートパターンごとに判定した。生成は [`scripts/page_inventory.py`](scripts/page_inventory.py)。
- 機械判定: ページ本体と、そこから辿る composable（推移的）・コンポーネント（基盤 API しか見つからないときだけ 1〜2 段）の `/api/v1/...` リテラルを、BE の全 `@RestController` のエンドポイントとセグメント単位で照合して BE パッケージを得る。範囲外 API だけ→範囲外、範囲内 API だけ→範囲内、混在・API なし→人手判定。
- 人手判定: [`scripts/page_route_rules.py`](scripts/page_route_rules.py)（マスター裁可・用途による判定。理由つき）。機械判定より優先する。
- 正本: [`scope-in-routes.txt`](scope-in-routes.txt)（範囲内）と [`scope-out-routes.txt`](scope-out-routes.txt)（範囲外。A4-1 の閉鎖プレフィクス）。全ページがどちらか一方にだけ属することを `scripts/test_page_inventory.py` が検査する（PR 軽量検査で実行）。

| 区分 | 範囲内 | 範囲外 | 要判断 | 計 |
|---|---:|---:|---:|---:|
| 全ページ | 232 | 334 | 0 | 566 |
| うちチーム・組織配下（`teams/`・`organizations/`） | 98 | 166 | 0 | 264 |
| うちその他 | 134 | 168 | 0 | 302 |
| ルートパターン | 230 | 334 | 0 | 564 |

判定の出どころ（ページ数）: 機械判定 326、人手判定 240。範囲外にはこのほか、範囲内の動的ページのうち特定の値だけ閉じる「具体値の閉鎖」9 件（`/features/*` の shift・billing・matching・forms、`/use-cases/*` の範囲外事例）を載せる。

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
| 範囲外パッケージ数 | 72 | 補正後の範囲内（実在 51）を除く全 top-level パッケージ |
| (a) 範囲外 `@RestController` ファイル数 | 507 | クラス単位 `@RequireFeature` 済 507、メソッド単位のみ 0、未付与 0 |
| (b) 範囲外 `@Scheduled` メソッド数 | 103 | `@BackgroundFeaturePolicy` 済 103（未付与 0）。(b'') 閉鎖キー入り SKIP 62、keep-running 41（ALWAYS。[一覧](background-keep-running.txt)） |
| (c) 範囲外 EventListener 数 | 160 | |
| (d) permitAll の範囲外パス | 32 | 重複を除いた数。範囲内と判定したパス 51 は除く。照合不能 6 |
| (e) 範囲外ページディレクトリ | 20 | 判定保留 12 は件数に含めない。範囲内ページ 25 |
| (g) ページ棚卸し（ページ数） | 566 | 範囲内 232・範囲外 334・要判断 0（チーム・組織配下 264: 範囲内 98・範囲外 166・要判断 0） |

### 注意事項

- (b') が全件 policy 済みかどうかは注釈ブロックの検出結果。閉鎖（A2）の前に実ファイルで `DROP_WHEN_DISABLED` の動作を確認すること。
- (a') の 507 件はクラス単位の付与がある。うち閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` を含むもの 507 件（A1 の完了条件は (a) と同数。番人 `EarlyReleaseClosureGuardTest`）。
- `matching` は都道府県マスタ API のみ範囲内。残りの `matching` Controller と `matching` ページ（`pages/matching/`）は範囲外として数える。
- `supportaccess` は本人側 `MySupportAccessController`（画面 `/settings/support-access`）のみ範囲内。運営側 `SystemAdminSupportAccessController`（画面 `/system-admin/support-access`）は範囲外として数える。
- 照合不能の permitAll パスは手動確認が必要（`/swagger-ui/**` などは範囲の外か内かを A3 で確定する）。
