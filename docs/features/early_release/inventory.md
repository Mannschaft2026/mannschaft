# 範囲外機能の棚卸し（戦役 CMP-261201-2347）

本表は範囲外パッケージの閉鎖作業（陣 A1〜A4）の出発点である。数値は機械抽出の結果で、手作業の列挙を含まない。全体の位置づけは [README](README.md) を参照。

## 抽出規則

- 対象: `backend/src/main/java/com/mannschaft/app/` 直下のうち、範囲内一覧（README の表）に無いパッケージすべて（74 パッケージ）。
- (a) `@RestController` を付けた Java ファイル数（ファイル＝クラスとして数える）。(a') はクラス宣言より前の注釈に `@RequireFeature` があるもの（クラス単位の付与）。(a'') はメソッドにだけ付いているもの。
- (b) 行頭の `@Scheduled` の数。(b') はそのメソッドの注釈ブロック、またはクラス単位に `@BackgroundFeaturePolicy` があるもの。
- (c) 行頭の `@EventListener` / `@TransactionalEventListener` の数。
- (d) `config/SecurityConfig.java` の `requestMatchers(...).permitAll()` の文字列パスを、全 `@RestController` のエンドポイント（クラスの `@RequestMapping` とメソッドの各 `*Mapping` の連結）と**セグメント単位で完全照合**した結果。`*` と `{x}` は互いに一致、`/**` は前方一致。照合先が範囲外パッケージのものを数えた。
- 既存 gate_key: 範囲外パッケージのコントローラで使われる `@RequireFeature("…")` のキーと、その `feature-inventory.yaml` 上の `feature_key`。
- (e) `frontend/app/pages/` 直下のディレクトリを、名前から対応パッケージへ写像した結果。写像に確信が持てないものは「要確認」に分けて、範囲外件数には含めない。`e2e/` はテスト用のため除外。

## (a)〜(c)（範囲外パッケージ別）


| パッケージ | (a) @RestController | (a') クラス単位 @RequireFeature 済 | (a'') メソッド単位のみ | (b) @Scheduled | (b') @BackgroundFeaturePolicy 済 | (c) @(Transactional)EventListener | (d) permitAll 範囲外パス | 既存 gate_key（台帳 feature_key） |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| `advertising` | 31 | 0 | 1 | 10 | 10 | 2 | 3 | `FEATURE_PROMOTION_ENABLED` → `promotion` |
| `analytics` | 6 | 0 | 0 | 5 | 5 | 1 | 1 | — |
| `billing` | 17 | 0 | 1 | 4 | 4 | 9 | 5 | `FEATURE_BILLING_PAYMENT_ENABLED` → `billing-payment` |
| `budget` | 13 | 0 | 0 | 0 | 0 | 3 | 0 | — |
| `chart` | 7 | 0 | 0 | 1 | 1 | 1 | 0 | — |
| `committee` | 4 | 0 | 0 | 0 | 0 | 1 | 0 | — |
| `corkboard` | 7 | 0 | 0 | 3 | 3 | 1 | 0 | — |
| `devtools` | 0 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `diagnosis` | 1 | 0 | 0 | 0 | 0 | 2 | 0 | — |
| `directmail` | 5 | 0 | 0 | 0 | 0 | 1 | 0 | — |
| `disclosure` | 4 | 0 | 0 | 1 | 1 | 1 | 0 | — |
| `equipment` | 3 | 0 | 1 | 0 | 0 | 0 | 0 | `FEATURE_FACILITY_ENABLED` → `facility` |
| `event` | 13 | 0 | 0 | 0 | 0 | 7 | 0 | — |
| `facility` | 6 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `family` | 12 | 0 | 1 | 6 | 6 | 1 | 0 | `FEATURE_FAMILY_CARE_ENABLED` → `family-care` |
| `faq` | 2 | 0 | 0 | 0 | 0 | 0 | 2 | — |
| `favorite` | 1 | 0 | 0 | 0 | 0 | 2 | 0 | — |
| `filesharing` | 12 | 0 | 0 | 0 | 0 | 1 | 2 | — |
| `forms` | 9 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `gamification` | 6 | 0 | 1 | 3 | 3 | 2 | 0 | `FEATURE_GAMIFICATION_ENABLED` → `gamification` |
| `health` | 0 | 0 | 0 | 1 | 1 | 0 | 0 | — |
| `incident` | 3 | 0 | 0 | 1 | 1 | 0 | 0 | — |
| `incidentbanner` | 1 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `jobmatching` | 5 | 0 | 0 | 0 | 0 | 1 | 0 | — |
| `knowledgebase` | 5 | 0 | 0 | 1 | 1 | 1 | 0 | — |
| `landing` | 1 | 0 | 0 | 0 | 0 | 0 | 1 | — |
| `line` | 4 | 0 | 0 | 0 | 0 | 0 | 1 | — |
| `loyalty` | 1 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `mail` | 0 | 0 | 0 | 3 | 3 | 0 | 0 | — |
| `market` | 1 | 0 | 1 | 0 | 0 | 0 | 5 | `FEATURE_MARKET_ENABLED` → `market` |
| `match` | 9 | 0 | 0 | 0 | 0 | 2 | 0 | — |
| `matching` | 7 | 0 | 1 | 0 | 0 | 0 | 2 | `FEATURE_MATCHING_ENABLED` → `matching` |
| `moderation` | 9 | 0 | 1 | 0 | 0 | 0 | 0 | `FEATURE_MODERATION_INCIDENT_ENABLED` → `moderation-incident` |
| `onboarding` | 9 | 0 | 0 | 1 | 1 | 5 | 0 | — |
| `parking` | 14 | 0 | 0 | 0 | 0 | 1 | 0 | — |
| `payment` | 33 | 0 | 0 | 6 | 6 | 12 | 1 | — |
| `performance` | 5 | 0 | 0 | 1 | 1 | 0 | 0 | — |
| `pointcard` | 9 | 0 | 0 | 1 | 1 | 4 | 0 | — |
| `postal` | 1 | 0 | 0 | 0 | 0 | 0 | 1 | — |
| `promotion` | 8 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `property` | 2 | 0 | 0 | 0 | 0 | 2 | 0 | — |
| `provisioning` | 2 | 0 | 0 | 0 | 0 | 1 | 0 | — |
| `proxy` | 2 | 0 | 0 | 4 | 4 | 2 | 0 | — |
| `publicview` | 12 | 0 | 0 | 0 | 0 | 1 | 18 | — |
| `queue` | 6 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `ranch` | 7 | 0 | 0 | 1 | 1 | 2 | 0 | — |
| `receipt` | 6 | 0 | 0 | 0 | 0 | 2 | 0 | — |
| `recruitment` | 16 | 1 | 1 | 7 | 7 | 13 | 0 | `FEATURE_RECRUITMENT_ENABLED` → `recruitment` |
| `reflection` | 9 | 0 | 0 | 1 | 1 | 1 | 0 | — |
| `repairplan` | 8 | 0 | 1 | 2 | 2 | 0 | 0 | `FEATURE_PROPERTY_REPAIRPLAN_ENABLED` → `property-repairplan` |
| `reservation` | 13 | 0 | 0 | 5 | 5 | 11 | 0 | — |
| `residencestatus` | 5 | 0 | 0 | 3 | 3 | 0 | 0 | — |
| `resident` | 9 | 0 | 0 | 0 | 0 | 1 | 0 | — |
| `resume` | 1 | 0 | 1 | 0 | 0 | 1 | 0 | `FEATURE_SKILL_RESUME_ENABLED` → `skill-resume` |
| `returnstayplan` | 2 | 0 | 0 | 1 | 1 | 2 | 0 | — |
| `school` | 13 | 0 | 0 | 2 | 2 | 5 | 0 | — |
| `scopefolder` | 1 | 0 | 0 | 0 | 0 | 4 | 0 | — |
| `seal` | 3 | 0 | 0 | 0 | 0 | 1 | 0 | — |
| `securityincident` | 1 | 0 | 0 | 1 | 1 | 0 | 0 | — |
| `service` | 3 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `shift` | 11 | 1 | 1 | 4 | 4 | 9 | 0 | `FEATURE_SHIFT_AUTO_ASSIGN_ENABLED` → `shift-auto-assign`<br>`FEATURE_SHIFT_ENABLED` → `shift` |
| `shiftbudget` | 7 | 7 | 0 | 3 | 3 | 5 | 0 | `FEATURE_SHIFT_ENABLED` → `shift` |
| `signage` | 3 | 0 | 0 | 0 | 0 | 1 | 0 | — |
| `skill` | 4 | 0 | 0 | 2 | 2 | 0 | 0 | — |
| `succession` | 4 | 0 | 1 | 2 | 2 | 1 | 0 | `FEATURE_SUCCESSION_PROXY_ENABLED` → `succession-proxy` |
| `supporter` | 0 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `sync` | 1 | 0 | 0 | 1 | 1 | 0 | 0 | — |
| `ticket` | 5 | 0 | 0 | 3 | 3 | 2 | 0 | — |
| `timetable` | 17 | 0 | 0 | 0 | 0 | 7 | 0 | — |
| `tournament` | 23 | 0 | 0 | 0 | 0 | 3 | 11 | — |
| `venue` | 1 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `village` | 29 | 0 | 0 | 9 | 9 | 4 | 0 | — |
| `webhook` | 4 | 0 | 1 | 0 | 0 | 0 | 1 | `FEATURE_WEBHOOK_SYNC_ENABLED` → `webhook-sync` |
| `workflow` | 6 | 0 | 1 | 0 | 0 | 0 | 0 | `FEATURE_WORKFLOW_FORMS_ENABLED` → `workflow-forms` |
| **合計（74 パッケージ）** | **520** | **9** | **15** | **99** | **99** | **142** | **54** | |


## (d) SecurityConfig.java の permitAll に載る範囲外パス

| 公開パス | 所属パッケージ（エンドポイント照合） |
|---|---|
| `/api/v1/postal-code/policies` | `postal` |
| `/api/v1/page-views` | `analytics` |
| `/api/v1/master/prefectures` | `matching` |
| `/api/v1/master/prefectures/*/cities` | `matching` |
| `/sitemap.xml` | `publicview` |
| `/robots.txt` | `publicview` |
| `/api/v1/tournaments/*/folders` | `tournament` |
| `/api/v1/tournaments/*/divisions/*/folders` | `tournament` |
| `/api/v1/public/file-links/*/access` | `filesharing` |
| `/api/v1/public/file-links/*/download-url` | `filesharing` |
| `/api/v1/public/billing/plans` | `billing` |
| `/api/v1/public/teams/*/posts` | `publicview` |
| `/api/v1/public/teams/*/posts/*` | `publicview` |
| `/api/v1/public/teams/*/events` | `publicview` |
| `/api/v1/public/teams/*/timeline-posts` | `publicview` |
| `/api/v1/public/organizations/*` | `publicview` |
| `/api/v1/public/organizations/*/posts` | `publicview` |
| `/api/v1/public/organizations/*/posts/*` | `publicview` |
| `/api/v1/public/organizations/*/events` | `publicview` |
| `/api/v1/public/organizations/*/timeline-posts` | `publicview` |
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
| `/api/v1/public/teams/search` | `publicview` |
| `/api/v1/public/organizations/search` | `publicview` |
| `/api/v1/public/teams/slug-resolve` | `publicview` |
| `/api/v1/public/organizations/slug-resolve` | `publicview` |
| `/api/v1/public/market/listings` | `market` |
| `/api/v1/public/market/listings/*` | `market` |
| `/api/v1/public/market/regions` | `market` |
| `/api/v1/public/market/summary` | `market` |
| `/api/v1/public/market/categories` | `market` |
| `/api/v1/public/stats` | `landing` |
| `/api/v1/public/users/*` | `publicview` |
| `/api/v1/public/users/*/posts` | `publicview` |
| `/api/v1/public/blog-posts/*/comments` | `publicview` |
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

照合できなかった permitAll パス（手動確認が必要）: `/swagger-ui/**`, `/swagger-ui.html`, `/v3/api-docs/**`, `/sitemap-*.xml`, `/api/v1/webhooks/stripe/*`, `/ws/**`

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
| `pages/public/` | `publicview` | publicview |
| `pages/recruitment-listings/` | `recruitment` | recruitment |
| `pages/reflections/` | `reflection` | reflection |
| `pages/scopes/` | `scopefolder` | scopefolder(推定) |
| `pages/shift/` | `shift` | shift |
| `pages/sync/` | `sync` | sync |
| `pages/villages/` | `village` | village |

判定保留（対応パッケージを名前から特定できない。範囲外件数には含めない）: `pages/blog/`（要確認（パッケージ不明））, `pages/care-links/`（要確認（パッケージ不明））, `pages/discover/`（要確認（パッケージ不明））, `pages/features/`（要確認（パッケージ不明））, `pages/help/`（要確認（静的ページ））, `pages/invite/`（要確認（招待系 推定））, `pages/me/`（要確認（profile 推定））, `pages/my/`（要確認（profile 推定））, `pages/shared/`（要確認（パッケージ不明））, `pages/use-cases/`（要確認（静的ページ））, `pages/wallet/`（要確認（パッケージ不明））

## 全体合計

| 項目 | 件数 | 内訳・備考 |
|---|---:|---|
| 範囲外パッケージ数 | 74 | 範囲内 48 パッケージ（実在分）を除く全 top-level パッケージ |
| (a) 範囲外 `@RestController` ファイル数 | 520 | クラス単位 `@RequireFeature` 済 9、メソッド単位のみ 15、未付与 496 |
| (b) 範囲外 `@Scheduled` メソッド数 | 99 | `@BackgroundFeaturePolicy` 済 99（未付与 0） |
| (c) 範囲外 `@(Transactional)EventListener` 数 | 142 | |
| (d) SecurityConfig の permitAll に載る範囲外パス | 54 | 重複を除いた数。`/**`（全体共通の OPTIONS）は範囲外とはしない。照合不能 6（下記） |
| (e) 範囲外ページディレクトリ | 21 | 名前から判定できたもの。判定保留 11 は下記 |

### 注意事項

- (b') が全件 policy 済みなのは、注釈ブロックの検出結果である。閉鎖（A2 の BG/STOMP 停止）の前に、実ファイルで `DROP_WHEN_DISABLED` の動作を確認すること。
- (a') の 9 件はクラス単位の付与が既にある。残る 496 件はクラス単位の付与が無く、A1 の対象になる。
- (d) の照合不能 6 件は手動確認が必要: `/swagger-ui/**`、`/swagger-ui.html`、`/v3/api-docs/**`、`/sitemap-*.xml`、`/api/v1/webhooks/stripe/*`、`/ws/**`。
- `/api/v1/webhooks/stripe/*` のように、範囲外の公開パスが範囲内のコードに照合されるものは、README の「懸念」節を参照。
- (e) の判定保留 11 件（`blog`、`care-links`、`discover`、`features`、`help`、`invite`、`me`、`my`、`shared`、`use-cases`、`wallet`）は、対応パッケージ名を特定してから件数に含めること。

