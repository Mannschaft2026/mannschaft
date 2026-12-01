# 範囲外機能の棚卸し（戦役 CMP-261201-2347）

本表は範囲外パッケージの閉鎖作業（陣 A1〜A4）の出発点である。数値は `scripts/extract_inventory.py` の機械抽出結果で、手作業で書き換えない。範囲の定義を変えたらスクリプトを直して再生成する。全体の位置づけは [README](README.md) を参照。

## 抽出規則

- 範囲内: `backend/src/main/java/com/mannschaft/app/` 直下のうち、README の範囲内表のパッケージ（補正後の 51 実在）。`publicview`、`landing`、`postal` は補正で範囲内へ移した。`matching/controller/MasterDataController.java` は都道府県マスタ API だけ範囲内とし、`matching` の他は範囲外。
- 対象: 範囲外パッケージ 71 件。
- (a) `@RestController` を付けた Java ファイル数（ファイル＝クラスとして数える）。(a') クラス宣言より前の注釈に `@RequireFeature` があるもの。(a'') メソッドにだけ付いているもの。
- (b) 行頭の `@Scheduled` の数。(b') そのメソッドの注釈ブロック、またはクラス単位に `@BackgroundFeaturePolicy` があるもの。
- (c) 行頭の `@EventListener` / `@TransactionalEventListener` の数。
- (d) `config/SecurityConfig.java` の `requestMatchers(...).permitAll()` の文字列パスを、全 `@RestController` のエンドポイント（クラスの `@RequestMapping` とメソッドの `*Mapping` の連結）とセグメント単位で照合した結果。照合先が範囲外のものだけを範囲外とした（1 本でも範囲内の Controller に照合すれば範囲内）。`/**`（全体共通の OPTIONS）は対象外。
- 既存 gate_key: 範囲外パッケージの Controller が使う `@RequireFeature("…")` のキーと、`feature-inventory.yaml` 上の `feature_key`。
- (e) `frontend/app/pages/` 直下のディレクトリを名前から対応パッケージへ写像した結果。確信が持てないものは「要確認」に分け、件数に含めない。`e2e/` はテスト用のため除外。

## (a)〜(c)（範囲外パッケージ別）

| パッケージ | (a) @RestController | (a') クラス単位 @RequireFeature 済 | (a'') メソッド単位のみ | (b) @Scheduled | (b') @BackgroundFeaturePolicy 済 | (c) EventListener | (d) permitAll 範囲外パス | 既存 gate_key（台帳 feature_key） |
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
| `line` | 4 | 0 | 0 | 0 | 0 | 0 | 1 | — |
| `loyalty` | 1 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `mail` | 0 | 0 | 0 | 3 | 3 | 0 | 0 | — |
| `market` | 1 | 0 | 1 | 0 | 0 | 0 | 5 | `FEATURE_MARKET_ENABLED` → `market` |
| `match` | 9 | 0 | 0 | 0 | 0 | 2 | 0 | — |
| `matching` | 6 | 0 | 1 | 0 | 0 | 0 | 0 | `FEATURE_MATCHING_ENABLED` → `matching` |
| `moderation` | 9 | 0 | 1 | 0 | 0 | 0 | 0 | `FEATURE_MODERATION_INCIDENT_ENABLED` → `moderation-incident` |
| `onboarding` | 9 | 0 | 0 | 1 | 1 | 5 | 0 | — |
| `parking` | 14 | 0 | 0 | 0 | 0 | 1 | 0 | — |
| `payment` | 33 | 0 | 0 | 6 | 6 | 12 | 1 | — |
| `performance` | 5 | 0 | 0 | 1 | 1 | 0 | 0 | — |
| `pointcard` | 9 | 0 | 0 | 1 | 1 | 4 | 0 | — |
| `promotion` | 8 | 0 | 0 | 0 | 0 | 0 | 0 | — |
| `property` | 2 | 0 | 0 | 0 | 0 | 2 | 0 | — |
| `provisioning` | 2 | 0 | 0 | 0 | 0 | 1 | 0 | — |
| `proxy` | 2 | 0 | 0 | 4 | 4 | 2 | 0 | — |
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
| **合計（71 パッケージ）** | **505** | **9** | **15** | **99** | **99** | **141** | **32** | |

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

閉じずに残す範囲外パス（補正 2: 決済・LINE・受信口）: `/api/v1/webhooks/stripe`, `/api/v1/line/webhook/*`, `/incoming/*`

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

判定保留（件数に含めない）: `pages/blog/`（要確認（パッケージ不明））, `pages/care-links/`（要確認（パッケージ不明））, `pages/discover/`（要確認（パッケージ不明））, `pages/features/`（要確認（パッケージ不明））, `pages/help/`（要確認（静的ページ））, `pages/invite/`（要確認（招待系 推定））, `pages/me/`（要確認（profile 推定））, `pages/my/`（要確認（profile 推定））, `pages/shared/`（要確認（パッケージ不明））, `pages/use-cases/`（要確認（静的ページ））, `pages/wallet/`（要確認（パッケージ不明））

## 全体合計

| 項目 | 件数 | 内訳・備考 |
|---|---:|---|
| 範囲外パッケージ数 | 71 | 補正後の範囲内（実在 51）を除く全 top-level パッケージ |
| (a) 範囲外 `@RestController` ファイル数 | 505 | クラス単位 `@RequireFeature` 済 9、メソッド単位のみ 15、未付与 481 |
| (b) 範囲外 `@Scheduled` メソッド数 | 99 | `@BackgroundFeaturePolicy` 済 99（未付与 0） |
| (c) 範囲外 EventListener 数 | 141 | |
| (d) permitAll の範囲外パス | 32 | 重複を除いた数。範囲内と判定したパス 51 は除く。照合不能 6 |
| (e) 範囲外ページディレクトリ | 20 | 判定保留 11 は件数に含めない。範囲内ページ 25 |

### 注意事項

- (b') が全件 policy 済みかどうかは注釈ブロックの検出結果。閉鎖（A2）の前に実ファイルで `DROP_WHEN_DISABLED` の動作を確認すること。
- (a') の 9 件はクラス単位の付与が既にある。未付与 481 件が A1 の対象。
- `matching` は都道府県マスタ API のみ範囲内。残りの `matching` Controller と `matching` ページ（`pages/matching/`）は範囲外として数える。
- 照合不能の permitAll パスは手動確認が必要（`/swagger-ui/**` などは範囲の外か内かを A3 で確定する）。
