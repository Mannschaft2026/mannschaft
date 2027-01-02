# 基本機能の先行リリース戦役（CMP-261201-2347）

- 台帳: [`docs/task-list/2026-12.md`](../../task-list/2026-12.md) の `CMP-261201-2347`（状態 `P2 実装中`）
- 依存: `CMP-260826-2129`（本番構築）。**本番構築は保留のまま**であり、本戦役では本番へ触れない。
- 完了条件: 下表の陣がすべて完了すること。
- 範囲の正本: [`scope-in.txt`](scope-in.txt)（範囲内パッケージと Controller 単位の例外。抽出スクリプト・閉鎖キーの一括付与スクリプト・番人テストが共通に読む）
- 画面（FE ページ）の範囲の正本: [`scope-in-routes.txt`](scope-in-routes.txt)（範囲内ルートパターン）と [`scope-out-routes.txt`](scope-out-routes.txt)（範囲外ルートパターン。陣 A4-1 の閉鎖プレフィクス）。陣 A4-0 で全ページを棚卸しして生成した（[`inventory.md`](inventory.md) の (g)）
- 範囲の機械抽出結果: [`inventory.md`](inventory.md)（再生成: `python3 docs/features/early_release/scripts/extract_inventory.py > docs/features/early_release/inventory.md`）

## 目的

範囲内の基本機能だけを先行リリースできる状態にする。そのために、範囲外機能を API・バックグラウンド・イベント・画面の各層で閉鎖し、範囲内から範囲外への依存を切り離し、閉鎖の妨げになる課題を消化し、migration を集約する。

## 範囲（マスター裁可 2026-12-01、補正 2026-12-01）

### 範囲内パッケージ

`backend/src/main/java/com/mannschaft/app/` 配下。

| 区分 | パッケージ |
|---|---|
| 範囲内（当初 48 + 補正で 3 + 戦役 Z-B で 1） | `auth` `user` `profile` `organization` `team` `member` `memberinfo` `role` `membership` `joinrequest` `notification` `mention` `dashboard` `social` `bulletin` `timeline` `schedule` `todo` `quickmemo` `actionmemo` `chat` `gallery` `circulation` `cms` `survey` `proxyvote` `activity` `effortrecord` `search` `safetycheck` `contact` `weather` `common` `config` `files` `websocket` `gdpr` `moduleevent` `template` `admin` `navsettings` `appearance` `digest` `inbox` `errorreport` `cspreport` `visibility` `translation`、補正で追加 `publicview` `landing` `postal`、戦役 Z-B で追加 `supportaccess`（F10.9 サポート閲覧。本人側はマスター裁可 2026-12-06、運営側の依頼・閲覧開始は同 2026-12-07 で範囲へ含めた。認可は変えず運営側は SYSTEM_ADMIN のみ） |
| 範囲内（Controller 単位） | `matching` のうち `controller/MasterDataController.java`（都道府県マスタ API `/api/v1/master/prefectures` のみ）。`matching` の他の Controller は範囲外。 |
| 範囲内（陣 A3-6 で編入） | `scopefolder`（裁可1）、`proxy`（裁可5: Guardianship の代理操作）、`mail`・`health`（基盤）。`family` はパッケージ単位では範囲外のまま、CareLink 系の `controller/CareLinkController.java`・`PublicCareLinkController.java`・`TeamCareOverrideController.java` だけを Controller 単位で範囲内にした（裁可5: Guardianship の子アカウント切替・代理操作が依存する部分）。 |
| 範囲内（陣 A4-5 で編入） | `seal` はパッケージ単位では範囲外のまま、`controller/SealController.java` だけを Controller 単位で範囲内にした（マスター裁可 2026-12-17 Q1: 回覧板の押印に要る自分の印鑑）。範囲内は一覧 `GET /users/{userId}/seals` と再生成 `POST /users/{userId}/seals/regenerate` の 2 メソッドだけで、`@AlwaysReachable(CORE)` を付けた。残り 6 メソッド（スコープ別の既定の取得・更新、印鑑の詳細・作成・更新・削除）は [`scope-in-method-closures.txt`](scope-in-method-closures.txt) でメソッド単位に閉じる（既定は押印で読まれない、作成・更新は任意の表示文字で印影を作れるため）。`SealStampController`（押印ログ）・`SealAdminController`（運営の一括再生成）は範囲外のまま。契約は `SealSelfScopeContractIT`。画面 `/settings/seals` は T9 で画面側の直し（一覧と既定の取得の分離、閉鎖中は既定・押印履歴のタブを出さない、`/settings/seal` の誤リンク修正）と同じ変更で範囲内へ編入した。回覧板の押印は押印者本人の有効な印鑑に限る（SPI `seal/spi/OwnedSealLookup`、他人・不在・削除済みは 400 `CIRCULATION_023`。契約は `CirculationStampRecipientAclScopeContractIT`）。再生成は 1 時間 3 回（429 `SEAL_011`）。 |
| 範囲内（陣 A4-5 で新設の口） | 活動記録の添付の閲覧口 `activity/controller/ActivityAttachmentController.java`（`GET /api/v1/activities/{activityId}/attachments`・`GET /api/v1/activities/{activityId}/attachments/{fileId}/download-url`）。`activity` は範囲内なので `scope-in.txt` は変えない。ファイル共有 `filesharing` は範囲外のまま（汎用の `/api/v1/files/*` は閉鎖中 403）。 |
| 範囲内（表記の確定） | `i18n`: 直下に存在しない（`common/i18n` が実体）ため `common` で範囲内に含まれる。陣 A3-6 で `scope-in.txt` から実在しない `i18n` 行を外した（実在しない名前は番人 `EarlyReleaseClosureGuardTest` (h) が赤にする）。 |

### 範囲外パッケージ

上記以外の全パッケージ。境界上の `event`、`corkboard`、`moderation`、`committee`、`incident`、`webhook`、`payment`、`line` なども範囲外とする。

件数: 67 パッケージ（陣 A3-6 の編入後。戦役 Z-B で新設した `supportaccess` は機能全体を範囲内へ加えたため含まない）。内訳と機械抽出の数値は [`inventory.md`](inventory.md) を参照。

## 決定事項

1. **閉鎖の方法**: 範囲外 Controller にクラス単位で `@RequireFeature` を付与し、番人テストで付与漏れを検出する。閉鎖中の応答は **403**。
2. **決済無効時の扱い**: 決済が無効な間、有料設定のコンテンツは無料扱いにする。
3. **本番構築**（`CMP-260826-2129`）は保留のまま。
4. **FE の構成**: ハイブリッド（公開ページは SSR、ログイン後は SPA）を維持する。
5. **migration**: 旧 V ファイルは残し、Flyway の baseline migration（B プレフィックス）としてベースライン1本を追加する方式（マージ凍結・開発 DB 作り直しは不要の見込み）。実施は別陣（PR #5066）。
6. **補正 1（範囲内へ移す）**: `publicview`（`/api/v1/public/teams/*`、`/api/v1/public/organizations/*` 系、`/sitemap.xml`、`/robots.txt`）、`landing`（`/api/v1/public/stats`）、`postal`（`/api/v1/postal-code/*`）、`matching` の都道府県マスタ API（`MasterDataController` のみ）。
7. **補正 2（範囲外のまま閉じる）**: `payment` の `/api/v1/webhooks/stripe`、`line` の `/api/v1/line/webhook/*`、`webhook` の `/api/v1/webhooks/incoming/*`（決済・LINE を使わないため）。A1 で他の範囲外と同じくクラス単位の閉鎖キーで閉じる（署名検証より前に 403、副作用なし）。
8. **補正 3（CMP-261126-2258 の裁可、docs/master-confirmations.md の MC-261201-1917）**: 論点1〜3とも (a)。下書きを見られるのは作成者と管理権限者（アンケートは MANAGE_SURVEYS を持つ DEPUTY_ADMIN 以上、回覧板は DEPUTY_ADMIN 以上）。それ以外の非著者・他テナントには不在と同じ **404**。下書き中のスレッドは残して隠す。出力系まで一括で扱う。
9. **年齢判定（CMP-261122-2356）**: メール確認時の未成年判定は、利用者ごとのタイムゾーン（users.timezone）で行う。
10. **CMP-261123-2129**（管理 API が権限なしで 400）は FE の呼び出し不備のため、CMP-261121-2127（管理画面の入口ガード、PR #5091）にまとめる。
11. **A1 の裁可（マスター 2026-12-04）**:
    1. 閉鎖キーは `FEATURE_EXTENDED_SCOPE_ENABLED`（台帳 `feature-inventory.yaml` の `feature_key` は `extended-scope`）。範囲外全体を1キーで閉じる。既存の機能別キーは残し、クラス・メソッドの両方を AND で評価する。
    2. 既定値は本番・開発 DB とも閉鎖（seed で `is_enabled = 0`）。自動テストは全体の `TestExecutionListener` で既定 ON、閉鎖を検証するテストだけ `@ExtendedScopeClosed` 札で OFF。
    3. 範囲外 Controller の `@AlwaysReachable`（33 件）は残す。番人 `ApiGateDeclarationGuardTest` は「クラス単位の value が閉鎖キーだけの場合に限り共存を許す」に絞って緩める（他キーを併記したゲートは共存不可）。閉鎖キーは常時到達より優先する。
    4. 範囲内パッケージ一覧を [`scope-in.txt`](scope-in.txt) に切り出し、抽出スクリプトと番人テストの共通正本にする。新パッケージは既定で範囲外（閉鎖側）。
    5. 公開 FAQ（`/api/v1/public/{teams|organizations}/*/faqs`）も閉じる。公開ページの FAQ 欄は A4 で「機能無効だから出さない」形で明示的に外す（A1 では FE に触れない）。
    6. 公開プラン一覧 `/api/v1/public/billing/plans` も A1 で閉じる。`/pricing` ページと LP からのリンクは A4 で外す。
    7. `page-views` は範囲外の `teams/[slug]/analytics.vue` からしか呼ばれておらず、範囲内に影響なし。
    8. 補正 2（Stripe・LINE・`/api/v1/webhooks/incoming/*`）も閉じる（403）。`matching/controller/MasterDataController` だけは付与しない（範囲内の例外）。
    9. 閉じた機能は誰が叩いても `FEATURE_GATE_001` の 403 にする。そのため `FeatureGateAspect` をメソッドセキュリティ（`@PreAuthorize`）より先に評価する（既存の機能別キーにも効く契約変更）。
12. **A2 の裁可（マスター 2026-12-04）**:
    1. 範囲外 `@Scheduled` 100 件のうち、`SKIP_WHEN_DISABLED` の 41 件は gateKeys の末尾に閉鎖キーを足して閉鎖中は止める（AND 評価。手動実行 `POST /system-admin/batch/{name}/trigger` も 409 `FEATURE_DISABLED`）。一括追記は [`scripts/apply_background_closure_key.py`](scripts/apply_background_closure_key.py)。
    2. `ALWAYS` の 59 件は止めない。区分 K1（`FORBIDDEN_TO_STOP` 29 件）と K2（実質理由 5 件）は**閉鎖中も動かし続ける**。区分 F（gate_key が無いだけの 25 件）も A2 の時点では動かし（A2b で整理済み。下記 3・4）、一覧 [`background-keep-running.txt`](background-keep-running.txt) で管理する。
    3. **A2b**（F 区分 25 件を 1 件ずつ監査し、安全か下限を直したものから SKIP＋閉鎖キーへ切り替える）は**先行リリース前に別 PR で終える**。
    4. **A2b の結果（マスター裁可 2026-12-05）**: F 25 件のうち 21 件（S 13 ＋ D 8）を `SKIP_WHEN_DISABLED`＋閉鎖キー単独へ切り替えた。D 8 件は A2b-1 で再開時の下限（鮮度下限・1 回限り・枠開始が未来のみ等）を入れてから切り替えている。#6 PointCardRematch の `@ConditionalOnProperty` は残す。消去・保持期限系 4 件（コルクボードの物理削除・KB 孤立画像削除・居住者アクティビティの回転・村のご縁集計）は K2 として動かし続ける。これで区分 F の行は 0 になった（`background-keep-running.txt` は K1 29 件＋K2 9 件の計 38 件）。閉鎖キーは画面導線を持たない背景処理の切替のため、実機 E2E・アリシゼーションの対象外（検証は `ExtendedScopeBackgroundClosureIT` の 21 件全件）。
    5. STOMP は範囲内の `config/websocket/ExtendedScopeStompClosureInterceptor` で閉じる。閉鎖中、範囲外宛先（corkboard・試合ライブ・臨時休業の確認状況・サイネージ・村）の SUBSCRIBE／SEND は ERROR フレーム `x-error-code=FEATURE_DISABLED`、既存購読への配信は破棄。範囲内の宛先では閉鎖キーを評価しない。
    6. 範囲外の EventListener（範囲内→範囲外の消去・匿名化・整合が大半）は A2 では触らない。

## 陣の一覧

| 陣 | 内容 | 状態 |
|---|---|---|
| A0 | 起票と索敵: 台帳起票、範囲の正本化（本 README と `inventory.md`、抽出スクリプト） | 本 PR で完了 |
| A1 | API 閉鎖: 範囲外 Controller へのクラス単位 `@RequireFeature` 付与と番人テスト（403） | 実装中（PR #5295） |
| A2 | バックグラウンド・STOMP 停止: 範囲外の `@Scheduled`（100 件。A2 の時点で SKIP 41 件を閉鎖、ALWAYS 59 件は keep-running 一覧で管理。A2b-2 後は SKIP 62 件・ALWAYS 38 件）と WebSocket 配信の停止 | 実装済み（PR #5320） |
| A2b | keep-running 一覧の F 区分（gate_key 無し 25 件）の監査と停止。A2b-1（再開時の下限是正: #5348 予約、#5341 村・単発）と A2b-2（閉鎖キーへの切替）の 2 段。先行リリース前に終える | A2b-1 マージ済み／A2b-2 実装中 |
| A3 | 範囲内→範囲外の依存の切り離し（下記「残る懸念」を含む）。A3-0 偵察・`ExtendedScopeGate`・閉鎖中の範囲内 API 巡回 IT → A3-1 告知 committee 切り離し（実装済み: 下記「A3-1」） / A3-2 決済無効＝無料扱い / A3-3 ダッシュボード（実装済み: 下記「A3-3」） → A3-4 follow・supporter・支援者名の開示（実装済み: 下記「A3-4」） / A3-5 範囲外 ScopeType の裏口（実装済み。下記「A3-5」） → A3-6 範囲確定（編入。下記「A3-6」節） | 実装中（A3-6 は本 PR、A3-0 は PR #5411 でマージ済み。A3-1: PR #5425、A3-3 ダッシュボードは PR #5434） |
| A4-0 | FE 全ページ（562）の棚卸し: ルートパターンごとに範囲内／範囲外を付け（要判断はマスター裁可 2026-12-06 で 0 件。チーム間フレンドは範囲内、課金設定系 admin 5 画面は範囲外で確定）、正本 `scope-in-routes.txt`・`scope-out-routes.txt` を作る（`inventory.md` の (g)） | 実装済み（PR #5407） |
| A4 | FE 閉鎖: 範囲外ページ（`scope-out-routes.txt`）の閉鎖と導線の確認 | A4-1（ルート閉鎖）・A4-2（導線の除去）・A4-4（文言）は実装済み。A4-5 は実装済み（下の「A4-5」節）。実機 E2E とアリシゼーションは A4-5 分が未実施（モック巡回への LP 追加 T11 も未実施） |
| A4-5 | 範囲確定の追補（リンク以外の部品・印鑑と活動記録の添付の閲覧の編入・LP 工事中）。T0 印鑑の編入、T1 抽出の是正、T2〜T8 リンク以外の範囲外部品の閉鎖、T7 添付の閲覧口、T9 印鑑画面と回覧板の本人印鑑照合、T10 LP の工事中の札、T13 本ドキュメント | 実装済み（#5930・#5934・#5928・#5967 ほか）。実機 E2E・アリシゼーションは未実施 |
| A4-7 | 範囲内の管理画面に残る範囲外の表示を閉鎖中は隠す（下の「A4-7」節） | 完了（T0〜T6・T8a・T8b・T3b＋T11・T9・T10・T12・T13・T14・T15、実機 E2E・アリシゼーション済み。完了証拠 [`CMP-261217-2355.json`](../../evidence/CMP-261217-2355.json)） |
| B1〜B5 | 阻害課題の消化（5 陣。内容は A0 の索敵結果に基づき別途確定） | 実装中 |
| 集約陣 | migration のベースライン（B プレフィックス）追加 | 実装中（PR #5066） |
| C | 本番構築（`CMP-260826-2129`） | **保留** |

## A2 への申し送り（A2 で対応済み）

- STOMP の範囲外購読口は Controller の `@RequireFeature` では閉じない。A2 で閉じる対象: `signage/websocket/SignageDeliveryInterceptor`・`SignageSubscriptionInterceptor`、`match/live/MatchLiveSubscriptionInterceptor`、`reservation/ws/EmergencyClosureSubscriptionInterceptor`。
  → A2 で `ExtendedScopeStompClosureInterceptor` を inbound の認証直後（各購読認可より前）と outbound の先頭に置いて閉じた。`/ws/signage` 端点もチャンネルを共有するため同じ判定で閉じる。
- A1 の漏れ: `village/controller/VillageLobbyPresenceController` は素の `@Controller` で A1 の番人に掛からず、`GET /api/v1/villages/{id}/lobby/presence` が開いていた。
  → A2 でクラス単位の閉鎖キーを付け、A1 番人 (a) を `@RequestMapping` 系を持つ `@Controller` にも広げた（(g)）。
- ~~A1 の閉鎖は Aspect で行うため、Aspect より前に決まる応答は閉鎖より先に返り得るが許容する: パス変数 Converter の 404 `COMMON_005`、`@Valid` の 400、範囲外の前段フィルタ（`loyalty/LoyaltyBodyLimitFilter` の 413、`repairplan/filter/RepairPlanSimulateRateLimitFilter` の 429、`proxy/ProxyInputContextFilter`）。~~
  → **CMP-261012-2339 で許容を改定**: 閉鎖・機能ゲートの判定の主を `FeatureGateHandlerInterceptor`（`preHandle`。ハンドラ決定後・引数解決前）へ移し、`FeatureGateAspect` は二重防御として残した。対象 HandlerMethod が決まり MVC の引数解決に進む要求では、引数解決由来の 400（`@Valid` 本文、JSON 読取失敗、型変換、必須パラメータ欠落、`HandlerMethodValidationException`、クラス単位 `@Validated` の制約違反）とパス変数 Converter の 404 `COMMON_005` は、閉鎖 403 `FEATURE_GATE_001` より**後**になる（閉鎖中は入力の妥当性に関わらず 403）。個別仕様（F01.2 サポーター申請入口の「401 → 429 → 閉鎖 403 → 資格」）にあった閉鎖優先を横断規約へ広げたもの。
  → 閉鎖より**先**に残るもの（MVC 到達前・ハンドラ決定前。本行の対象外で現行維持）:
    - 前段フィルタ: `loyalty/LoyaltyBodyLimitFilter` の本文 4,096 バイト超は 400 `COMMON_001`（旧記述の「413」は誤記）、`SupportAccessFilter` の旧代理ヘッダー 400 と代理閲覧の前段拒否（EXPORT_LIKE の 403 `SUPPORT_ACCESS_004`）、`proxy/ProxyInputContextFilter` の 400、`repairplan/filter/RepairPlanSimulateRateLimitFilter` 等の 429。
    - Security: 未認証の 401 と URL 単位の認可（役割制限の 403・公開経路の扱い）。
    - ハンドラ決定前の不一致（実測値）: 対応しない HTTP メソッドは 405 `COMMON_004`。内容交渉の不一致（406 相当）と `consumes` の不一致（415 相当）は現行 500 `COMMON_999` で返る（既存の不具合。本行では直さず別行で扱う）。
    - multipart の解析失敗・容量超過。
  → 優先順位の正本は `backend/BACKEND_CODING_CONVENTION.md`（`@RequireFeature` の項）。番人は `FeatureGatePreHandlePatrolIT`（ゲート宣言のある全ハンドラを閉鎖中に不正入力で叩き全件 403）。

## A4 への申し送り（検分指摘。A2 では FE に触れない）

- STOMP の閉鎖は ERROR フレームの `x-error-code=FEATURE_DISABLED` で返るが、FE の STOMP クライアントは現状これを権限拒否（`DENIED`）として表示する。意味がずれる（機能が無効なだけで、利用者の権限は足りている）。A4 で `FEATURE_DISABLED` を「現在提供していない」表示に分けて扱う。
  → **A4-4 で解消**（PR #5415）: `FEATURE_DISABLED` を `CLOSED` 状態として `DENIED` と分け、試合観戦・緊急休診・コルクボード・チャットの表示を「現在提供していない」にした。HTTP の 403 + `FEATURE_GATE_001` も共通部品（`loadError`・`resolveApiErrorMessage`・`DashboardErrorState`）で `featureDisabled` 種別に分け、権限拒否・「見つかりません」と区別する（`isScopeNotFound` は閉鎖の 403 で false）。チャットは BE の閉鎖宛先表に `/topic/channels/**` が無く、閉鎖表示は多重防御のみ。
  → **範囲**: 共通部品のみ。画面ごとの `status === 403` 判定（`VillageEditDialog`・`villages/[id]/members`・`VillageMemberProfileDialog`・`IncidentDetail`・`AllocationFormModal`・`teams/[slug]/shifts`・`shifts/[scheduleId]/board`・`FileShareLinkDialog`・`committees/[id]` など）は範囲外ページ側の判定で、A4-1/A4-2 の導線閉鎖により到達できなくなるため、A4-4 では直さない。

## 残る懸念（A3 で扱う）

- ~~`mail`（`EmailOutbox`。MFA・確認メール）と `health` は範囲外パッケージだが基盤で、閉鎖中も動かす（keep-running の K1/K2）。scope-in への編入を A3 で確定する。~~
  → **陣 A3-6 で解消**: `mail`・`health` を `scope-in.txt` へ編入した。その `@Scheduled`（mail 3 件・health 1 件）は範囲内の背景処理になり、keep-running 一覧から外した。
- ~~`ranch` の源 outbox に範囲内（`timeline`・`schedule`・`cms`）が閉鎖中も書き続ける。配達側 `RanchRewardDeliveryScheduler` は K2 で動かしているが、範囲内からの書込みの切り離しを A3 で扱う。~~
  → **陣 A3-6 で解消**（止める側を選んだ）: 範囲内の 3 源の受付キュー（`TimelineRanchCaptureQueue`・`ScheduleRanchCaptureQueue`・`BlogRanchCaptureQueue`）が、閉鎖中（`ExtendedScopeGate#isClosed()`）は源 outbox（`*_ranch_witnesses`・`*_ranch_outboxes`）へ書かず、未受付の理由 `EXTENDED_SCOPE_CLOSED` を計測（`ranch.source.capture.lost`）に残す。判定の読取に失敗したら閉鎖キーの既定（フェイルクローズ）に合わせて書かず `EXTENDED_SCOPE_UNKNOWN` を残す。本体の保存は妨げない。「書いても無害」を選ばなかった理由: 閉鎖中に積んだ fact は配達側（K2 で動かし続けている）が閉鎖中の ranch へ配り、範囲外の表へ書き込みが続く。閉鎖中の操作は報酬の対象にせず、再開後もさかのぼって付与しない（A2b で範囲外の背景処理を再開時の下限つきで止めたのと同じ扱い）。配達側は閉鎖前に積まれた分の lease 回収・再配達のため K2 のまま動かす。源の表（`timeline_posts` 等）に付く報酬の資格メタデータ（`ranch_qualified_at` 等）は範囲内の表の列で、範囲外へは書かない。
- `PlatformReceiptIssueListener` の到達性（閉鎖中に範囲内の起点から呼ばれ得るか）を A3 で確認する。
  → A3-2 で確認済み: 範囲内の起点は通知クレジットの Checkout だけで、A3-2 でメソッド単位に閉じたため到達しない（`ExtendedScopeClosureIT` の `NOTIFICATION_CREDIT_CHECKOUT`）。
- `/topic/corkboard/{id}` には購読認可が無い（既存の穴。閉鎖中は A2 の STOMP 閉鎖で誰も購読できないが、閉鎖キーを開ける前に購読認可を入れる必要がある）。別起票する。

- 範囲外の受信口（補正 2）は A1 で閉じた（裁可 11-8）。閉鎖中は外部サービスからの通知が 403 で失敗するため、決済・LINE を使い始めるときは閉鎖キーを開ける前に各サービス側の再送設定を確認する。
- 範囲外に残る公開 GET: `faq`（`/api/v1/public/teams/*/faqs`、`/api/v1/public/organizations/*/faqs`）、`market`（`/api/v1/public/market/*`）、`tournament` の公開 API、`billing` の `/api/v1/public/billing/plans` と `/billing/*` の戻り先、`advertising` の広告クリック・配信。範囲内の公開ページから呼ばれていないかを A3 で確認する。
- ~~照合できなかった permitAll パス 6 件（`/swagger-ui/**`、`/swagger-ui.html`、`/v3/api-docs/**`、`/sitemap-*.xml`、`/api/v1/webhooks/stripe/*`、`/ws/**`）。範囲の内外を A3 で確定する。~~
  → **陣 A3-6 で解消**（[`inventory.md`](inventory.md) の (d) 節）: 照合の不備（`*` を 1 セグメント内の任意文字列として扱っていなかった）を直し、`/sitemap-*.xml` は `publicview`（`/sitemap-{page}.xml`。補正 1 で範囲内）、`/api/v1/webhooks/stripe/*` は `payment` の Connect 受信口と `advertising` の広告請求受信口で**範囲外（閉鎖キーで 403。決定 7・11-8 のとおり）**と機械判定した。決済は陣 A3-2 で「無効＝無料扱い」にしており、閉鎖中は Stripe の決済・Connect を作らないので受信口を閉じても整合する（使い始めるときは閉鎖キーを開ける前に Stripe 側の再送設定を確認する。上の受信口の項と同じ）。Controller を持たない 4 件は手動判定表 `PERMIT_NON_CONTROLLER` に理由つきで載せた: `/ws/**` は範囲内（STOMP 端点。範囲外の宛先は A2 の STOMP 閉鎖で拒否）、`/swagger-ui/**`・`/swagger-ui.html`・`/v3/api-docs/**` は基盤（開発用文書。本番は `application-prod.yml` で無効）で範囲判定の対象外。照合不能が新たに増えると `scripts/test_extract_inventory.py`（PR 軽量検査）が赤にする。
- ~~`i18n` は直下に存在しない。範囲定義の表記を A3 で確定する。~~
  → **陣 A3-6 で解消**: `common/i18n` が実体で `common` に含まれるため、`scope-in.txt` から `i18n` 行を外した。
- `matching` の都道府県マスタ API（補正 1）は、`matching` パッケージ内で他の機能と依存関係があり得る。切り離しの影響を A3 で確認する。

## A3-6（範囲確定・編入）

マスター裁可（2026-12-06）1・5 と上の「残る懸念」に基づき、範囲の正本 [`scope-in.txt`](scope-in.txt) を直した（「編入」＝閉鎖キー OFF でも範囲内画面から使えて壊れないこと）。

- **編入したもの**: パッケージ `scopefolder`・`proxy`・`mail`・`health`、Controller 単位の `family/controller/CareLinkController.java`・`PublicCareLinkController.java`・`TeamCareOverrideController.java`。`family` の他の機能（記念日・当番・買い物リスト・プレゼンス・壁紙等）と見守り通知の背景処理は範囲外のまま閉じる。
- **入口の宣言**: 閉鎖キーを外した分、API の gate 宣言（番人 `ApiGateDeclarationGuardTest` の凍結台帳）が未宣言へ戻らないよう、A1 より前と同じ振る舞い（クラス単位の機能別キーなし）のまま各メソッドを `@AlwaysReachable(CORE)` で宣言した（CareLink 系 12 本・proxy 9 本・scopefolder 10 本。見守り者一覧 `GET /me/care-links/watchers` だけは A1 より前からのメソッド単位 `FEATURE_FAMILY_CARE_ENABLED` を残す）。機能別キー（family-care・succession-proxy）をクラス単位で新たに課す案は、A1 より前に無かった閉じ方を増やし、行の無い試験環境や既存契約 IT を一斉に 403 にするため採らなかった。巡回 IT は本番 seed と同じく `FEATURE_FAMILY_CARE_ENABLED` を有効にして走らせる（閉鎖キーは OFF のまま）。
- **背景処理**: `ProxyConsentExpiryJob` の gateKeys から閉鎖キーを外した（`FEATURE_SUCCESSION_PROXY_ENABLED` だけで止まる）。mail 3 件・health 1 件・proxy 3 件（K1）は範囲内になったので keep-running 一覧から外した（38 → 31 件）。番人 `EarlyReleaseBackgroundClosureGuardTest` の走査下限は実測（101 → 93 件）に合わせて 90 件にした。
- **巡回 IT**: 既知の失敗台帳から A3-6 の 6 行（care-links の invitations・recipients・watchers、care-overrides、proxy-input-consents の一覧・active）を消した。入力 TSV を再生成し、これらは `scope=in` になった。
- **試験**: 既存の契約 IT（`CareLinkInvitationScopeContractIT` の CareLink 部分、`ProxyInputAdminApiContractIT`、`ProxyMonthlySummaryScopeContractIT`、`ScopeFolderAuthzScopeContractIT`）を `@ExtendedScopeClosed`（閉鎖キー OFF）で走らせ、権限あり／なし／他テナントの契約が閉鎖中も成り立つことを固めた。境界の対照として、閉鎖中に family のプレゼンスは 403 `FEATURE_GATE_001` のままであることも確かめる。
- **範囲外のまま**: `PresenceController` 等の family の残り。`/me/guardianship/bulk-payment`（決済。A4-0 で範囲外）。

## A3-0（偵察・閉鎖判定の入口・巡回 IT）

- **偵察**: 範囲内画面が叩く範囲外 API を [`inventory.md`](inventory.md) の (f) 節に機械抽出した（[`scripts/extract_screen_api_deps.py`](scripts/extract_screen_api_deps.py)。画面→コンポーネント→composable→API→Controller→パッケージ）。範囲内画面かどうかは陣 A4-0 のページ棚卸しの正本（[`scope-in-routes.txt`](scope-in-routes.txt)／[`scope-out-routes.txt`](scope-out-routes.txt)）に従う（範囲外ページは A4-1 がルートごと閉じるので巡回しない。正本を直したら TSV も再生成する）。行ごとに直す陣（A3-1〜A3-6・A4）を規則で付け、マスター裁可（2026-12-06）で範囲内へ編入するもの（`scopefolder`、Guardianship の子アカウント切替・代理操作が依存する `family` の CareLink と `proxy`、`mail`・`health`）には「編入予定（A3-6）」の印を付ける。
- **閉鎖判定の入口**: 範囲内のコードが「範囲外が閉じているか」で振る舞いを変えるときは `common/featuregate/ExtendedScopeGate#isOpen()` を使う（`FeatureFlagService#isEnabled` のキャッシュ経由。`FeatureGateHandlerInterceptor`・`FeatureGateAspect`（判定は共用の `FeatureGateEvaluator`）・`BackgroundFeaturePolicyEvaluator`・STOMP の閉鎖と同じ判定。閉鎖キーの名前の正本は `ExtendedScopeGate.CLOSURE_KEY`）。
- **閉鎖中の範囲内 API 巡回 IT**: `ExtendedScopeInScopePatrolIT` が、閉鎖キー OFF で (f) の入力 [`scope-in-screen-apis.tsv`](scope-in-screen-apis.tsv) の GET を権限ありユーザーで叩き、5xx と 403 `FEATURE_GATE_001` が既知の失敗台帳 `backend/src/test/resources/early_release/scope_in_patrol_known_failures.tsv` と完全一致することを確かめる。A3-1〜A3-6・A4 は直した行を台帳から消す（消すと以後は green が必須）。FE を直して範囲内画面が範囲外 API を呼ばなくなったら、TSV を再生成する（`python3 docs/features/early_release/scripts/extract_screen_api_deps.py --tsv --out docs/features/early_release/scope-in-screen-apis.tsv`。`>` のリダイレクトは PowerShell 5.1 で UTF-16 になるので使わない（--out なら Windows でも Linux と同じバイト列）。再生成漏れは `test_screen_api_deps.py`（抽出結果 == コミット済み TSV）が赤にする。 PR 軽量検査は `run_light_tests.py` で `test_*.py` を自動発見し、この必須チェック側の試験だけを除いて重複を避ける。この照合は必須チェック `Compile & Test`（`backend-ci.yml` の detect ジョブへ同居した step `screen_api_list`。backend の変更有無・変更パスに関わらず全 PR・全 merge group で常に走り、gate が success 以外を赤にする。CMP-261212-1245）にあり、API を足した・動かした PR が一覧を作り直さずに main へ入ることを止める（以前は必須でない PR 軽量検査にあり、素通りして全 PR の軽量検査が赤になる事故が繰り返された）。TSV だけを変えた PR でも backend CI（巡回 IT）が走る。
  - パス変数・必須の `@RequestParam` は、実コンテキストの `RequestMappingHandlerMapping` から引いた Controller の引数の名前と型でダミー値を埋める（導入当時は閉鎖判定が引数束縛の後の `FeatureGateAspect` だけで、必須クエリの欠落が 400 で止まったため。CMP-261012-2339 以降は閉鎖判定の主が `preHandle` の `FeatureGateHandlerInterceptor` になり、必須クエリが欠けていても閉鎖 403 が先に返る。ダミー値の簡素化は別行）。
  - 入力の `scope=out` の GET は、台帳の `FEATURE_GATE_001` 行か、観測不能リスト `backend/src/test/resources/early_release/scope_in_patrol_unobservable.tsv`（ダミー値でも閉鎖判定まで届かない理由を書く）のどちらかに必ず載る。台帳・観測不能リストの陣は入力 TSV の陣と一致させる。
  - **巡回の限界**: GET だけを、存在しない ID 等のダミー値で叩く。範囲内の GET は 404（存在しない対象）・400（業務上の検証）で止まる行が多く、その先の業務処理での 5xx までは見ていない（status ごとの件数と 400・404 止まりの行は巡回のログ `[A3-0 巡回]` に出る）。更新系（POST 等）と画面表示は対象外（画面は A4 の Playwright 巡回）。
  - 試験スキーマ（ddl-auto: create）に無い本番のビューは `backend/src/test/resources/test-schema-views.sql` で補う（公開統計の件数ビュー。前例は `test-schema-fulltext-indexes.sql`）。
- 画面の範囲判定は近似（(f) 節の規則）。全ページの精密な棚卸しは A4-0 で行う。

## A3-1（告知・通知設定の committee 切り離し）

マスター裁可（2026-12-06）: 告知は範囲内、委員会（committee）は範囲外。告知から委員会への依存を、閉鎖中だけ `ExtendedScopeGate#isClosed()` で切る（ON では従来どおり）。

- 告知作成: `AnnouncementSourceResolver#resolveSourceInfo` が、`scopeType = COMMITTEE` または出典 `COMMITTEE_DECISION` / `COMMITTEE_MINUTES` なら委員会の配信ログを引く前に 403 `FEATURE_GATE_001`。
- 告知フィード: `AnnouncementFeedService` の COMMITTEE スコープの取得・削除・ピン留めを、委員会メンバー照会へ届く前に 403 `FEATURE_GATE_001`。個人横断フィード・ダッシュボード・inbox は元から TEAM / ORGANIZATION だけを引く。
- 通知設定: `NotificationPreferenceService#authorizeScope` の COMMITTEE スコープを、委員会の資格検証へ届く前に 403 `FEATURE_GATE_001`。
- 試験: `AnnouncementCommitteeClosureTest`（単体: 閉鎖で拒否・委員会側 `verify(never)`・ON 回帰）、`NotificationPreferenceCommitteeClosureTest`（同）、`CommitteeDecouplingClosureIT`（実コンテキスト・`@ExtendedScopeClosed`・存在しない委員会 ID で閉鎖が資格検証より先に効くこと）。
- **巡回台帳の行 `GET /api/v1/committees/{committeeId}/members` の原因は告知ではなかった**: 抽出が `MemberTable.vue`・`ScheduleTargetPicker.vue` の `/api/v1/${base}/${scopeId}/members`（`base` は `'teams'` か `'organizations'`）の先頭の変数を何にでも合う語として扱い、同じ形のパス `/committees/{id}/members` まで「範囲内画面が叩く」と過大に拾っていた。`extract_screen_api_deps.py` の `narrow_first_var` で、同じファイルの `const x = 条件 ? 'a' : 'b'` の束縛を 2 通りに展開して照合するよう直し（根治）、(f) 節と入力 TSV を再生成した。同じ過大検出だった `GET/POST /api/v1/events/{eventId}/invite-tokens`（`InviteTokenList.vue`）も入力から消え、台帳の該当行も消した。

## A3-2（決済無効＝閉鎖中は無料扱い）

- **有料コンテンツの判定**: `payment/service/PaymentGateService` の全入口（プレビュー判定・旧 `checkAccess`・一括判定・`findGatedContentIds`・`hasGate`）は、閉鎖中は「誰でも閲覧可・題名を隠さない・必要な支払いなし」を返し、決済系テーブルを読まない（対象が不正なときの HIDDEN はそのまま）。閉鎖中は支払い項目の妥当性を見ず無料扱い。ON に戻すと従来の fail-closed（HIDDEN）に戻る（支払い項目の消失・論理削除・DONATION 型・別スコープの項目のゲートも無料扱い。可視性が別に効くので許容する。マスター裁可 2026-12-06）。PUBLIC（外部公開を含む）の有料記事は閉鎖中は未ログインにも全文を見せる（同裁可）。
- **有料会員限定（visibility=CUSTOM）の記事・お知らせ**（検分【高】・マスター裁可 2026-12-06）: 閉鎖中の無料扱いは所属者だけ。`BlogPostVisibilityResolver`・`AnnouncementFeedVisibilityResolver` の `evaluateCustom` は、閉鎖中は課金ゲートの結果ではなく `payment/spi/ClosedPaywallAudience`（所有スコープの MEMBER 以上、組織は配下チームの MEMBER 以上。購入できる受益者の既定判定と同じ）で決め、非所属・他テナントには存在を伏せる（404）。判定は可視性判定が組み立て済みのロールのスナップショットだけで行い DB を引かない（D-3T）。作成者本人は常に可（個人ブログを含む。個人コンテンツには「所属者」が無いため、閉鎖中は作成者本人と SYSTEM_ADMIN 以外には見せない。殿判断 2026-12-07）。「会員のみ」OFF のスコープの応援者は閉鎖中は含めない（狭める側にだけずれる。安全側として許容・殿判断 2026-12-07）。実 HTTP は `AnnouncementPreviewScopeContractIT` の `[A3-2 …]`。閉鎖キー ON では従来どおり。`ContentGateCheckController` は範囲内のブログ・お知らせの閲覧可否判定のため閉じない（[`scope-in.txt`](scope-in.txt) の例外節に載せ、`@AlwaysReachable` を付けた）。
- **通知クレジット**（マスター裁可 3）: パッケージ一覧、購入の本人確認、決済、購入用の保存カード管理をメソッド単位で閉じる。残高・購入履歴は参照できる。メソッド単位の閉鎖は [`scope-in-method-closures.txt`](scope-in-method-closures.txt) に `パス#メソッド名 理由` で載せ、番人 `EarlyReleaseClosureGuardTest` (b) が「範囲内ファイルの閉鎖キーはこの一覧のメソッドにだけ付く」こと、(h) が一覧の実在を照合する。無料枠の予告（90% と上限到達＝72 時間後に停止）と画面表示は [F09.13](../F09.13_notification_prepaid_credits.md) の「先行リリース中の扱い」。
- **退会**: 退会の同期処理は Stripe を呼ばず、`WithdrawalStripeHandler` は AFTER_COMMIT の非同期で失敗を握って記録するだけなので、Stripe 未設定・閉鎖中でも退会は成功する（`PaymentDisabledClosureIT`）。コード変更は無し。
- **抽出の扱い**: メソッド単位で閉じた API は閉鎖側（範囲外）として数える。範囲内画面が閉鎖キーの開いているときだけ呼ぶ API は `extract_screen_api_deps.py` の `CLOSURE_GUARDED_CALLS` に画面ごとに載せて (f) から外す（画面が `useExtendedScope(` を含むことを抽出時に確かめ、使われなくなった項目は抽出を止める）。`pages/me/recruitment-payments.vue` は範囲内ディレクトリにあるが募集（`FEATURE_RECRUITMENT_ENABLED`）の画面なので `OUT_SCREENS` で範囲外の画面として扱う（A4-0 の正本による画面判定より先に当てる）。

## A3-3（ダッシュボード・集約）

- 範囲外の機能に属するダッシュボードウィジェット 25 種を `WidgetKey` に印付けし、閉鎖中は非表示にする（マスター裁可・殿判断 6）。保存済みの設定は消さず、閉鎖キーを ON にすれば復活する。詳細は [F02.2 §1「先行リリースの範囲外ウィジェット」](../F02.2_dashboard.md)。
- 集約（要対応・管理者レンズ・予定・管理者ダッシュボードの通報件数）は閉鎖中に範囲外の QueryService を呼ばず、項目を 0 で埋めずに外す。
- FE は範囲外ウィジェットを部品表 `frontend/app/utils/extendedScopeWidgets.ts` から遅延読み込みし、BE の一覧に載ったときだけ描画する。範囲内画面から静的に到達しないため (f) 節の表から A3-3 の 50 件が消え、部品表は (f) 節に別掲する。巡回台帳の A3-3 行（20 行）は削除し、巡回 IT は green。
- 管理者レンズの範囲外カード（支払・通報・予約サマリ・予算）も部品表（`EXTENDED_SCOPE_ADMIN_WIDGET_COMPONENTS`、キーは BE の `WidgetKey`）に載せ、BE のウィジェット一覧に載ったときだけ描画する。支払・通報は一覧に対応キーが無かったため `ADMIN_ORG_PAYMENTS`・`ADMIN_TEAM_REPORTS`・`ADMIN_ORG_REPORTS` を足した。
- 人への通報ダイアログも同じ部品表に載せる。公開・ソーシャルプロフィールは閉鎖キーが開のときだけ通報部品を遅延読み込みする。閉鎖中も公開プロフィールは表示し、通報部品から呼ぶ受付・宛先候補APIは閉鎖中の巡回対象に入らない。
- **抽出の盲点（解消済み）**: 抽出スクリプトは (1) `<Lazy*>` タグを辿らず（スコープダッシュボードのパネル `LazyDashboardTeamPanel`／`LazyDashboardOrgPanel` 配下が丸ごと見えなかった）、(2) パスの途中の `${base}`（`const base = c ? `team/${slug}` : `organization/${slug}``）を 1 セグメントの変数と見て BE の 2 セグメントと照合できなかった。このため管理者レンズの単品 API（`/api/v1/dashboard/{team|organization}/{slug}/admin-*`）が `useScopeTabApi` 経由で辿れず、閉鎖中 403 の範囲外カードの API が範囲内画面から届くことを見落としていた。両方を辿るように直し、範囲内の 29 行が TSV に加わった（範囲外カードの単品 API は部品表経由でだけ届く「部品からだけ届く範囲内 API」として (f) 節に別掲）。副次的に、`${base}` の誤照合による偽陽性 3 行（`events/{eventId}/invite-tokens` の GET・POST、`committees/{committeeId}/members/{userId}` の DELETE）が消え、巡回台帳の該当行も削除した。

## A3-5（範囲外 ScopeType の裏口閉鎖）

範囲内の汎用 API（掲示板・タイムライン・アンケート・アクティビティ・通知設定など）は `scopeType` をパラメータに取る。値に範囲外のスコープ種別を渡すと、範囲外の Controller を通らずに範囲外の中身を読み書きできてしまうため、閉鎖中は塞ぐ。

- **範囲外のスコープ種別**: `VILLAGE`（村。`bulletin.ScopeType`・`PostScopeType`・`StorageAclScopeType`）、`TOURNAMENT`・`TOURNAMENT_DIVISION`（大会・ディビジョン。`bulletin.ScopeType`・`FileScopeType`・`StorageAclScopeType`）、`COMMITTEE`（委員会。`ActivityScopeType`・`NotificationScopeType`・`membership.ScopeType`）。複数形・小文字・ハイフン区切り（パス用）も同じ扱い。範囲内（TEAM / ORGANIZATION / PERSONAL / PUBLIC / FRIEND_* 等）は閉鎖中も従来どおり。
- **判定の正本は 1 箇所**: `common/featuregate/ExtendedScopeTypeGuard`（正本は同クラスの `OUT_OF_SCOPE`。村・大会・ディビジョン・委員会・広告主広告・村ロビー・イベント／大会／ディビジョンのチャット種別）。閉鎖中に範囲外が渡されたら 403 `FEATURE_GATE_001`、開放中は何もしない。入口は次の 3 系統に分かれる（「3 入口ですべて塞がる」ではない。ID 指定の経路は個別のゲートが要る）。
  - **値で渡る経路**（共通の入口 2 つ）: `ExtendedScopeTypeInterceptor`（`/api/**` のパス変数 `scopeType`、クエリ `scopeType` / `scope_type`）、`ExtendedScopeTypeBodyAdvice`（リクエストボディの `scopeType`）。業務の認可より先に判定する。
  - **ID 指定の経路**（資源の実スコープを引いて判定する個別ゲート。**L1: 先に既存の存在・可視性の判定を通し、見えない人は従来どおりの 404 / 403。見える人にだけ 403 `FEATURE_GATE_001`**）:
    - 掲示板スレッド（グローバル詳細・返信・既読・リアクション・添付・大会スレッド）: `bulletin/service/BulletinThreadScopeGate`（独立コンポーネント。`BulletinTournamentScopeAccessGuard`・`BulletinReadFacade` から呼ぶ。村は `VillageBulletinAccessService` の閲覧判定の後）。
    - タイムライン投稿（`/timeline/posts/{id}/**`・`/timeline/bookmarks/**`: 詳細・返信・リアクション・投票・ブックマーク・PATCH / DELETE）: `TimelinePostScopeInterceptor` → `TimelinePostScopeGate`（`TimelinePostVisibilityAccessGuard#isVisible` が真の人にだけ判定）。投稿作成の `parentId`・リポスト・引用の元が村投稿なら `TimelinePostService` が拒否。
    - チャット（チャンネル ID 指定の全経路）: `ChatChannelAccessGuard`（閲覧可の後に `ChannelType` を判定）。メッセージの編集・削除は `ChatMessageFacade` が `requireScopeOpenForMessageActor` を呼ぶ。WebSocket（STOMP）の購読は `ChatChannelStompAccess` が `canViewChannel` の後に判定し、閉鎖中は `FEATURE_DISABLED`（ネイティブヘッダ `x-error-code`）で拒否する。
  - **書き込みの持ち主**（元村民など、もう見えない持ち主）: 書き込み（PATCH / DELETE / pin、スレッド・返信・添付の削除、メッセージの編集・削除）は「見える人 **または** 持ち主」に 403 `FEATURE_GATE_001` を返す（見えない持ち主が閉鎖中に自分の村の投稿を書き換えられる穴を塞ぐ）。持ち主でも見えない人でもない場合は従来どおりの応答（状態コード・エラーコードとも同一）。読み取りは従来どおり「見える人」だけ。
  - **入口の fail-closed**: `ExtendedScopeTypeBodyAdvice`（`ObjectProvider.getObject()`）・`ExtendedScopeTypeInterceptor`・`TimelinePostScopeInterceptor` はゲート Bean が無ければ起動／リクエストで失敗する（黙って素通りしない）。Interceptor の登録は `@Component` ではなく `WebMvcConfigurer` を返す `@Configuration` の `@Bean`（スライステストに巻き込まれない）。
  - すべて `@Transactional` の外側（Controller・Facade・Interceptor）から呼ぶ読み取り専用ゲート。ArchUnit D-3T（`CrossDomainTransactionalTransitiveArchTest`）の `AUTHORIZATION_BOUNDARIES`（#5430 と同一）に載せてある。
- **集約系は拒否ではなく除外**（閉鎖中。村の所属・可視性の照会も行わない。開放中は従来どおり）: `GET /api/v1/timeline/my`、`GET /api/v1/users/{userId}/posts`（`TimelinePostRepository#findByUserIdVisibleToCaller` の `excludeVillage`）、タイムラインのブックマーク一覧（`findByUserIdExcludingVillagePosts`）、チャットのブックマーク一覧 `GET /api/v1/chat/bookmarks`（`ChatBookmarkService`。村ロビー・イベント・大会のメッセージを除く）、チャンネル一覧（`ChatChannelListingService` が範囲外種別を除く）。
- **棚卸し（scopeType を受ける範囲内 EP）**: 掲示板（`/{scopeType}/{scopeId}/bulletin/**` と `/bulletin/**`）、アンケート、アクティビティ・テンプレート・統計、タイムライン（フィード・投稿作成）、安否確認、ダイジェスト、管理（ダッシュボード・権限・フィードバック）、検索、プロキシ投票、マイカレンダーレイヤ、スコープフォルダ、通知（フォルダ絞込・設定）。値で渡る経路は共通の入口 2 つで塞がる。**該当なし**: 全文検索の横断（`SearchContributor` は TEAM / ORGANIZATION のみ）、ダッシュボード（`dashboard.ScopeType` は PERSONAL / TEAM / ORGANIZATION のみ。範囲外ウィジェットは A3-3）。
- **残りの ID 指定経路（陣 A3-5b）**: 同じ判定部品 `ExtendedScopeTypeGuard` を再利用する（新しい仕組みは作らない）。見えない人は従来どおり（不在 404・業務の 403。状態コード・エラーコードとも開放中と同一）、見える人（本人・所属者・トークンの持ち主）だけ 403 `FEATURE_GATE_001`、一覧は除外。
  - **通知（委員会 `NotificationScopeType.COMMITTEE`）**: `NotificationService` — 一覧（`GET /notifications`）・未読件数・全件既読は閉鎖中に委員会を除く照会（`ScopeTypeNotIn`）。ID 指定の既読・未読戻し・スヌーズは本人宛の確認（他人宛は 404）の後に 403。
  - **確認通知（委員会 `membership.ScopeType.COMMITTEE`）**: 保留中一覧（`ConfirmableNotificationQueryService#listPending`）から除外。本人の 1 件取得・確認（`MyConfirmableNotificationReader#assertNotDeliveredBeforeLeaving`。受信者でなければ 404 の後）と、公開のトークン確認（`PublicConfirmationController` が `NotificationExtendedScopeGate#requireConfirmTokenInScope` を確認処理の前に呼ぶ。無効トークンは従来の 400）は 403。
  - **受信箱**: `InboxAggregationService` が名寄せの前に範囲外スコープの項目を除く（一覧・サマリ）。スヌーズ・アーカイブ・解除・ラベル付与（一括操作を含む）は `InboxAccessGuard#requireSourceInScope` を `InboxController`・`InboxBulkService` から inbox のトランザクションの外で呼ぶ（notification の Repository を照会するため。D-3T）（`NotificationExtendedScopeGate` で本人の通知・確認通知の所属スコープを引く。本人に可視でなければ従来の 404）。
  - **翻訳の原文種別（contentType）**: `KNOWLEDGE_BASE`（ナレッジベースは範囲外パッケージ）はスコープ種別ではなくコンテンツ種別なので、スコープ種別の集合 `OUT_OF_SCOPE` とは別の `OUT_OF_SCOPE_CONTENT_TYPES` に置き、`requireContentTypeInScope`・`closedContentTypesOf` で判定する（閉鎖判定の内部は共用）。インターセプタ・ボディ検査（`scopeType`）は `KNOWLEDGE_BASE` を拒否せず、同名の別列挙（`OnboardingStepType.KNOWLEDGE_BASE` 等）も巻き込まない。`ContentTranslationService` が作成・ID 指定の取得／更新／状態変更／公開／削除・原文指定の取得・stale 化を 403、一覧（`findByScopeExcludingSourceTypes`）・ダッシュボード集計から除外する。除外は保存値を `ExtendedScopeTypeGuard#normalize` と同じ正規化（`UPPER(REPLACE(TRIM(source_type), '-', '_'))`）にかけて比べ、表記揺れの行も外す。翻訳アサインの作成・一覧（`TranslationAssignmentService`。翻訳 ID を指定する）も、ナレッジベースの翻訳なら 403。自分のアサイン一覧は翻訳に紐づかないので対象外。所属確認は Controller が先（非所属・他テナントは従来の 403）。
  - **リアクションの対象**: 掲示板（`BulletinTournamentScopeAccessGuard#checkReactionTarget`）・タイムライン・チャット（`checkMessageViewAccess`）は A3-5 で塞がっていた（`ExtendedScopeTypeIdRouteIT` にリアクションの追加・一覧・削除の経路を足して固めた）。ブログのリアクションはチーム・組織・個人のスコープだけ。
  - **対応不要（根拠を `ExtendedScopeByIdNotApplicableTest`・`ExtendedScopeTypeGuardTest` で固定）**: スケジュール（`ScheduleEntity` は team / organization / user の列だけ。`CalendarSyncScopeType`・`ScheduleKeepScopeType`・`CrossRefTargetType` も範囲内）、ファイル（分割アップロードの宛先解決はブログ・スケジュールの 2 つだけで `StorageScopeType` は範囲内）、コメント（活動記録の委員会スコープは `ActivityScopeAccessGuard` が閉鎖と無関係に常に 403 COMMON_002。スケジュール・回覧・ブログのコメントは範囲内スコープだけ）。
  - **メンション（村の投稿由来）**: 対応不要のまま。メンションはスコープ種別を持たず、村の投稿からメンションを書き込む側がまだ無い。**mentions の書込み側ができた時点で、閉鎖中は村由来のメンションを受信箱から除外する**（受信箱の `InboxAggregationService` の除外に村由来の判定を足す）。
  - **STOMP**: 対象の経路に新しい購読先は無い（通知の個人キューは範囲内。範囲外の購読は A2 の `ExtendedScopeStompClosureInterceptor` が `FEATURE_DISABLED`）。
  - 試験: `ExtendedScopeByIdRemainderIT`（本人・部外者・他テナント × 閉鎖／開放、一覧の除外と開放中の回帰、全件既読）、`NotificationServiceTest`・`ContentTranslationServiceTest`・`TranslationAssignmentServiceTest`（閉鎖中の照会の切り替え・判定の順序）、`ExtendedScopeTypeGuardTest`・`ExtendedScopeTypeBodyAdviceTest`（コンテンツ種別の別集合。スコープ種別の検査が `KNOWLEDGE_BASE` を拒否しないこと）。
- **A3-1 の領分**: 告知（お知らせフィード）の committee 依存は A3-1 が扱う。通知一覧・確認通知・受信箱に混ざる委員会スコープの要素は A3-5b で除外・拒否する（上記）。
- 試験: `ExtendedScopeTypeGuardTest`（判定・列挙の取りこぼし検知。`AnnouncementScopeType`・`ContactSpaceScopeType`・`FavoriteEntityType`・`ChannelType` を含む）、`ExtendedScopeTypeBackdoorIT`（値で渡る経路の 403 を権限あり・なし・他テナントで、範囲内 TEAM は従来どおり、開放中の回帰）、`ExtendedScopeTypeIdRouteIT`（ID 指定経路・集約を権限者・所属者・非所属者・他テナント × 閉鎖／開放で）、`ExtendedScopeTypeTournamentRouteIT`（大会・ディビジョンのスレッド、イベント／大会チャット。見えない人は閉鎖中と開放中で状態コード・エラーコードが同一であることを照合）、`ChatChannelSubscriptionClosureTest`・`ChatChannelStompAccessTest`・`ChatChannelAccessGuardTest`・`ChatChannelListingServiceTest`・`ChatBookmarkServiceTest`、`TimelinePostScopeGateTest`・`BulletinThreadScopeGateTest`・`TimelinePostServiceTest`・`TimelineBookmarkServiceTest`（除外・L1 順序）。

## A3-4（個人→チーム/組織のフォロー・サポーター・支援者名の開示）

マスター裁可（2026-12-06 論点2）: 個人→チーム/組織のフォロー・サポーター（応援者）と、公開ページでの支援者名の開示は**範囲外（閉じる）**。チーム間フレンドは**範囲内（残す）**。

| 区分 | 対象 | 閉鎖中の挙動 |
|---|---|---|
| 閉じる（メソッド単位 `@RequireFeature`。[`scope-in-method-closures.txt`](scope-in-method-closures.txt)） | `TeamController`・`OrganizationController` の `POST/DELETE /{slug}/follow`、`GET /{slug}/follow/status`、`GET /{slug}/supporters`、`GET /{slug}/supporter-applications`、`POST …/supporter-applications/{id}/approve｜reject`、`POST …/bulk-approve`、`GET/PUT /{slug}/supporter-settings`、`GET /{slug}/supporter-entry`（CMP-261010-1128。各 11 本） | 403 `FEATURE_GATE_001`（権限の有無・他テナントに関わらず業務判定より先） |
| 閉じる | `GET /api/v1/users/me/followed-teams`（自分がフォローしているチーム一覧） | 同上 |
| 閉じる | `AdminSupporterNameDisclosureController` の 4 本（サポーター氏名開示モードの切替 PATCH ×2・変更履歴 GET ×2） | 同上 |
| 閉じる（種別で分岐。判定は `FollowController` の 1 箇所） | `/api/v1/social/follows` のうち対象種別が `TEAM`・`ORGANIZATION` のもの: `POST`・`DELETE`・`GET /check` は 403 `FEATURE_GATE_001`。`GET /following`・`/followers` は TEAM・ORGANIZATION 宛て／発の関係を結果から除く（`ExtendedScopeGate`） | `USER` 宛て（ソーシャルプロフィール）は範囲内なので従来どおり。一覧は USER の関係だけを返す |
| 閉じる | `GET /api/v1/public/teams/{teamId}/events`・`GET /api/v1/public/organizations/{slug}/events`（公開イベント。event は範囲外。殿裁可 2026-12-07） | 未ログイン・ログイン済み非所属・所属者のいずれも 403 `FEATURE_GATE_001` |
| 支援者名の開示を止める | 公開ページの投稿者表示（F19.1 §4.6.1）。開示の決定点 `IdentityVisibilityResolver` が、閉鎖中は SUPPORTER の閲覧者に「サポーター」行を適用しない（`ExtendedScopeGate`） | 支援者にも表示名・本名を返さず、汎用ラベル「投稿者」（`DisplayIdentity.anonymized=true`）。スコープ設定は DISPLAY_NAME・REAL_NAME のどちらでも同じ。MEMBER・本人・未ログイン・SYSTEM_ADMIN・MINOR 上書きは不変 |
| 残す（範囲内） | チーム間フレンド: `/teams/{id}/friends`（フォロー・フォロー操作ID・解除・一覧・公開設定）、`/teams/{teamId}/friends/pending`・`/incoming`、`GET /teams/{slug}/followers`、`/friend-feed`・`/friend-folders`・`/friend-forward-exports` | 閉鎖の影響を受けない。巻き込まないことを `FollowSupporterClosureIT` で固定 |

- 公開ページ（チーム・組織の公開トップ等）のレスポンスにはイベント一覧の要素が無い（`publicEventsEnabled` の真偽値のみ）ので、閉鎖中に空にする対象は無い。範囲内の公開ページは閉鎖中も 200 のまま（`FollowSupporterClosureIT` ほか）。
- 閉鎖後も範囲内画面（`teams/[slug].vue`・`organizations/[slug].vue`・`teams/search.vue`・`organizations/search.vue` ほか、`useTeamSupporters`/`useOrganizationApi` 経由）がこれらを叩く。巡回 IT の台帳に陣 A4（導線を外す）として 6 行を載せた。FE の導線除去は A4-2 T5 で行い、6 行を台帳から消した（下の「A4-2」節）。
- **新しい応援者は作らせない（検分 H2）**: 閉鎖中は SUPPORTER ロールの発行（共有招待 `InviteService`・個人指名 `MembershipInviteService`）・再招待（`InviteReissueRequestService`）・承諾（`InviteAcceptanceWriter`）・参加申請承認を含む付与の共通口（`MembershipGrantService`）を 403 `FEATURE_GATE_001` で拒否する。判定は `InviteRolePolicy#requireOpenFor`（`ExtendedScopeGate`）に集約。MEMBER は影響なし。`SupporterInviteClosureIT`・`SupporterInviteClosureUnitTest` で固定。
  - **ロール変更も同じ（CMP-261212-1852）**: CMP-261124-0159 PR-RC（#5696）で `RoleService#changeRole` が SUPPORTER への変更で本物のサポーター在籍（`memberships.role_kind = 'SUPPORTER'`）を作るようになったため、ロール変更の 3 入口（`PATCH /api/v1/teams/{slug}/members/{userId}/role`・`PATCH /api/v1/organizations/{slug}/members/{userId}/role`・`PATCH /api/v1/admin/dashboard/users/{userId}/role`。どれも `RoleService#changeRole`）でも、閉鎖中の SUPPORTER への変更を 403 `FEATURE_GATE_001` で拒否し、ロール・在籍・認可キャッシュの世代を変えない（判定は同じ `InviteRolePolicy#requireOpenFor`）。判定順は操作者の認可（入口の `checkAdminOrAbove`・Service の ADMIN/DEPUTY_ADMIN 確認・ADMIN の降格は ADMIN だけ・ADMIN 専用権限の剥奪）→ 閉鎖 → 非公開チームの関所（`TEAM_073`）。権限のない人・他テナントの ADMIN には閉鎖の状態を示さず従来どおり 403 `COMMON_002`。閉鎖は全体にかかるので、非公開チームでも `TEAM_073` より `FEATURE_GATE_001` を先に返す。MEMBER⇔DEPUTY_ADMIN・→GUEST などほかのロール間の変更は影響なし。`RoleChangeSupporterGateIT`・`RoleServiceTest$ChangeRoleSupporterClosure` で固定
- **フォロー関係の除外は DB 側で種別を絞る（検分 M1・M3〜M5）**: 閉鎖中の `/social/follows/following|followers`・`GET /users/{id}/following|followers`（`UserFollowListReader`）・`GET /teams/{slug}/followers`（TEAM 発のみ＝チーム間フレンド）・プロフィールのフォロー数は、対象種別を DB 側で絞って取得・集計する（取得後に除くと 1 ページが size に満たない）。閉鎖の判定は D-3/D-5 凍結の鍵を動かさないよう、`FollowService`・`TeamService` ではなく、ゲートをコンストラクタ注入で持つ別部品（`FollowController`・`UserFollowListReader`・`TeamClosurePolicy`）が行い、結果を引数で渡す。
- **サポーター数（検分 M2）**: 閉鎖中はチーム・組織の詳細の `social.supporterCount` を 0 にする。チーム詳細はキャッシュ（`team-detail`）を通った後ろの層（`TeamClosurePolicy`。Controller から適用）で 0 にするため、開放中に温めた値が残っていても閉鎖中は 0 を返す。組織は `OrganizationDetailFacade`。
- 既存データ: 支援者（SUPPORTER ロール・フォロー行）は削除しない。開放すれば従来どおり使える。**閉鎖中に新規の応援者は発生しない。既存の応援者は対象外**（本番に既存の応援者は無い。既存の SUPPORTER が限定コンテンツ・告知を受け取ること、メンバー一覧に表示されることは本陣では扱わず、既知の許容事項とする。検分 L1・L2）。
- **受け入れの切替・自己登録の関所（CMP-261010-1127）**: スイッチ（チーム・組織の supporterEnabled）は閉鎖中は出さない（操作欄だけ隠す）。`PATCH`（公開範囲・supporterEnabled・version 照合）は範囲内で、閉鎖中も使える。自己登録の関所（`MembersOnlyTeamEntryGuard#lockUsersThenAssertSelfRegistrationAllowed`）は follow 経由のみで、閉鎖中の follow は従来どおり 403 `FEATURE_GATE_001`。申請一覧の `status` はゲートの対象（閉鎖中は 403）。詳細は F01.2 の 02・03。
- **限定公開へのサポーター申請の入口（CMP-261010-1128）**: `TeamController#getSupporterEntry`・`OrganizationController#getSupporterEntry`（`GET /{slug}/supporter-entry`）を**メソッド単位で閉じる 2 本**として [`scope-in-method-closures.txt`](scope-in-method-closures.txt) に載せた（A3-4 の閉じるメソッドは各 10 本から各 11 本。`EarlyReleaseClosureGuardTest` (b)(h) が台帳と完全一致で照合する）。閉鎖中は 403 `FEATURE_GATE_001`（応答の優先順位は 未認証 401 → 上限超過 429 → 閉鎖中 403 → 資格なし 404／資格あり 200）。FE は閉鎖中（未取得・取得失敗を含む）に入口 API・`follow/status` を**一切呼ばず**従来の「見つかりません」を出す（`useSupporterEntry.closure.spec.ts`）。呼ぶ部品 `composables/useSupporterEntry.ts` は `extract_screen_api_deps.py` の `CLOSURE_GUARDED_SOURCES` に理由付きで登録し（経路単位で外すので、親ページ経由で届く分もこの登録で外れる）、[`scope-in-screen-apis.tsv`](scope-in-screen-apis.tsv) を再生成しても新 GET の行が出ない（既知の失敗台帳・観測不能一覧は増やさない。巡回 IT `ExtendedScopeInScopePatrolIT` と `test_screen_api_deps.py` が緑）。実機番人 `cmp-261201-2347-closed-links.real.spec.ts` の `CLOSED_APIS` にも `supporter-entry` を足した。限定公開への申請は閉鎖中は成立せず、本番はサポーター閉鎖中なので新しい挙動は開放後に初めて現れる。詳細は F01.2 の 02・03。

## A4-1（範囲外ルートの閉鎖）

マスター裁可（2026-12-11）の見え方: 閉鎖ページは全画面の「現在この機能は提供していません」＋ホームへ戻るボタン（HTTP 404）。ロールの抜け道なし（SYSTEM_ADMIN も同じ）。未ログインでログイン必須の範囲外ページを直打ちしても、ログインさせず先に閉鎖表示。チーム・組織画面の範囲外タブも全画面の閉鎖表示（ヘッダーは残さない）。

- **公開フラグ API（T1）**: `GET /api/v1/public/feature-flags`（匿名可・`Cache-Control: no-cache`）。返すのは匿名許可リストのキー（閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` の 1 件）だけで、行が無くても `enabled:false` を返す。
- **閉鎖表（T2）**: `scope-out-routes.txt` から生成する `frontend/app/constants/extendedScopeRoutes.generated.ts`（下の「機械抽出について」）。
- **判定（T4）**: `frontend/app/constants/featureGates.ts` の `matchesExtendedScopeClosure`（`prefixCovers` によるセグメント単位の前置き一致）と `decideGate`（入力 `closure: 'open' | 'closed' | 'unknown'`、結果 `ensure-closure`・`deny-closed` を追加）。ルートが開くのは「閉鎖表に当たるなら閉鎖キーが開」かつ「`GATE_ROUTE_MAP` に当たるならその機能別キーが ON」のときだけ（AND。閉鎖キーを先に評価）。どちらにも当たらないパスはストアに触れない。
- **middleware（T4）**: `feature-gate.global.ts` は閉鎖表に当たるパスだけ SSR・未ログイン・保護者同意待ちでも判定し、閉なら `createError({ statusCode: 404, fatal: true, data: { reason: 'FEATURE_DISABLED' } })`。グローバル middleware はページの named middleware（`auth`）より先に走るので、/login へ誘導される前に閉鎖表示になる。閉鎖状態は `useFeatureFlagStore().loadClosureState()` が公開フラグ API から取る（同時呼び出しは 1 本に束ね、pinia の SSR state でクライアントへ引き継ぐので 1 セッション 1 回、SSR で取れたらクライアントは 0 回）。取得失敗は SSR では判定をクライアントへ持ち越してサーバーログに出し、クライアントでは 503（閉鎖にも素通しにもしない）。閉鎖が開のときの機能別キーの判定（トースト＋/dashboard）は従来どおり。
- **サーバー側の閉鎖（T4）**: 閉鎖表のうち `GATE_ROUTE_MAP` の静的プレフィクス配下（`/jobs`・`/market`・`/billing/plans` など 71 件）は `buildGateRouteRules()` の `ssr: false` で SSR が動かず、Vue の middleware だけでは閉鎖中も HTTP 200 の SPA 殻になる。そこで Nitro のサーバー middleware `frontend/server/middleware/extended-scope-closure.ts` が、閉鎖表に当たるページ要求（GET/HEAD。`/api/`・`/_nuxt/` など内部パスと拡張子付きの静的資産は除く）について公開フラグ API の閉鎖状態を引き（5 秒だけ使い回す）、閉なら `createError({ statusCode: 404, data: { reason: 'FEATURE_DISABLED' } })` を投げる。Nuxt のエラーハンドラがこれを error.vue の閉鎖表示として HTTP 404 で描く（data を復元するため `nuxt.config.ts` で `experimental.parseErrorData: true`）。`ssr: false` は外さないので、開いているときに未公開機能の枠を HTML に出さない性質（Issue #2888）は保つ。
- **大文字小文字**: vue-router はパスの大文字小文字を区別しないので、照合（`prefixCovers`）はパスを小文字にしてから行う（`/Pricing`・`/teams/x/Shifts` もすり抜けない。束縛表は全て小文字で、動的セグメントは `*` なので slug の小文字化は結果に影響しない）。機能別キー（`GATE_ROUTE_MAP`）の照合も同じ。
- **AC-10 の範囲**: SSR の HTTP 404 と枠を HTML に出さないことは、公開フラグ API を取得できた正常系での保証である。SSR（サーバー middleware・SSR の Vue middleware）で取得に失敗したときは素通しにしてサーバーログに残し、クライアントでの判定（失敗なら 503）に任せる。
- **表示（T4）**: `frontend/app/error.vue` が `error.data.reason === 'FEATURE_DISABLED'` のときだけ閉鎖文言（既存の `loadErrorState.states.featureDisabled.title/message`、6 言語）と「ホームへ戻る」（`error_page.back_home`）を出す。reason 以外の data は描画しない。
- **モック E2E**: BE を立てないモック E2E で範囲外ページを開く spec は、`tests/e2e/helpers/feature-flags.ts` の `mockExtendedScopeOpen(page)`（`mockFeatureFlags` も内部で呼ぶ）で閉鎖を開にする。spec 独自の catch-all より後に登録する。
- **API 依存 TSV**: middleware が公開フラグ API を呼ぶため、`scope-in-screen-apis.tsv` に `GET /api/v1/public/feature-flags` の行が加わった（巡回 IT では 200 で、既知の失敗台帳は変えない）。
- **実機 E2E（T5）**: `frontend/tests/e2e/real/cmp-261201-2347-route-closure.real.spec.ts`（専用設定 `frontend/playwright-cmp261201-2347-closure.config.ts`。BE 8081・FE 3001・seed-e2e-data.js 投入済みが前提）。閉鎖キーと機能別キーを管理 API で切り替えるので `playwright-real.config.ts` からは外し、この設定でだけ流す（開始時に閉鎖へ揃え、終了時に開始前の値へ戻す）。範囲外 API を開いて回す e2e-real-smoke とは別枠。踏むもの: HTTP の 404＋閉鎖文言・枠なし（AC-10）、範囲内の 200（AC-11）、ロール・slug 横断の直打ち（AC-9）、SPA 内遷移と公開フラグ取得回数（AC-13）、閉鎖キー ON での機能別キーとの AND（AC-12）。
- **未ログインの `/teams/{slug}/**` でログイン画面へ飛ぶ不具合（T5 で是正）**: `plugins/scope.client.ts` の `useScopeRouteSync` が未ログインでも認証必須の `/api/v1/me/teams` を叩き、401 を受けた `useApi` が `/login` へ誘導していた（閉鎖表示がハイドレーション直後にログイン画面で上書きされる）。所属スコープはログイン済みにしか無いので、未ログインでは同期しない。
- **SPA 内遷移の閉鎖で URL と画面が食い違う不具合（T5 で是正）**: クライアント遷移の middleware で閉鎖（fatal エラー）になると、Nuxt はルーターの遷移を中断したまま表示だけをエラーにし、ルーターの現在地は遷移元に残る。そのため (1) ハイドレーション完了前のクリックでは URL が遷移元のまま（Nuxt の `pushErroredRoute` が `isHydrating` 中は URL を書き換えない）、(2)「進む／戻る」で閉鎖ページへ戻ると vue-router が中断を受けて `go(-delta, false)` で URL を遷移元へ巻き戻す、(3)「ホームへ戻る」の `clearError({ redirect: '/' })` が遷移元と同じ地点（`/`、ログイン済みは `/dashboard`）への遷移として何もせず URL が閉鎖ページに残っていた。是正: `app/utils/closedRouteUrl.ts`（プラグイン `extended-scope-closure-url.client.ts`）が閉鎖エラー（`router.onError`）のときだけ URL を閉鎖ページへ合わせる（(1) は vue-router の履歴 API で積む、(2) は巻き戻しの popstate の後に `go(delta, false)` で戻す。戻る／進むの判定は vue-router の履歴リスナー（`history.listen`）が記録した行き先と `onError` の `to.fullPath` を照合して行う。戻し直しの予約は、次の利用者の「戻る／進む」が来たら捨てる。URL の比較は `router.resolve()` で正規化した値どうし（`%20` と `+` の違いで誤って積まない）。初回ナビゲーション（直打ち・再読み込み）では積まない）。error.vue は閉鎖表示のときだけ `router.replace({ path: '/', force: true })` → `clearError()` にした（一般のエラーは従来どおり `clearError({ redirect: '/' })`）。replace が NavigationFailure を返したらエラー表示を残し、例外は `showError` に渡す。「ホームへ戻る」は replace なので、ログイン済みでダッシュボードから閉鎖した場合の履歴は [/dashboard, /dashboard] になる（`clearError({ redirect })` と同じ契約）。遷移を完了させてからエラーを出す方式は、Nuxt の afterEach がエラーを消し、named middleware（`auth` の /login 誘導）も走るため採らない。

## A4-2（範囲内ページの閉鎖先導線）

### 静的番人（T2）: 閉鎖先への直書きリンクの凍結台帳

- **番人**: [`scripts/scope_in_closed_links.py`](scripts/scope_in_closed_links.py)。範囲内ページ（`scope-in-routes.txt` のパターンに当たる `frontend/app/pages/**`）と `layouts/*.vue`・`app.vue`・`error.vue` を起点に、タグ名（Nuxt の自動 import。`pathPrefix: false` なのでタグ名＝ファイル名）・静的 import で届く `.vue`（到達判定は `extract_screen_api_deps.walk_components` を共用）と、そこから静的 import・自動 import（composables / utils / stores の export 名）で届く `.ts` を辿り、閉鎖表（`extendedScopeRoutes.generated.ts`。`featureGates.ts` の `prefixCovers` と同じセグメント単位の前置き・大文字小文字を区別しない照合）に当たる文字列を列挙する。
- **位置を問わず数える（保守側）**: スクリプトの全ての文字列と、テンプレートの属性値（静的な値と、`:` / `@` / `v-` 束縛の式の中の文字列）を候補にする。`linkTo()` の対応表（`Record<string, string>`）のように、遷移先の位置から離れた値も取りこぼさないため。遷移先でない文字列（STOMP の宛先・比較など）は台帳の理由欄に書いて残す。出力の種別（`navigate` / `to:` / `:to` / `literal` 等）は確認用の目印で、判定には使わない。
  - `${base}/x` は先頭の変数を同じファイルの束縛（`const base = '/teams/..'`、`computed(() => ...)` の値・`return`・三項の枝、`const base = basePath.value!` のような別名）で展開してから照合する。解けないもの（props で受け取る基底パスなど）は数えず件数だけ出す（`--unresolved`）。
  - `'/teams/' + slug + '/x'` の `+` 連結は 1 つの値にまとめる。自ドメインの絶対 URL（`https://mannschaft.app/x`、`${location.origin}/x` など origin・baseUrl・siteUrl を含む先頭変数）はパス部分で照合する。動的セグメント `${id}` は閉鎖表の `*` にだけ当たる。
- **違反にしないもの（共通部品を通している）**。T3〜T7 はこの型で直す。ガードの型（下の 3〜6）は、**ガードの引数と導線が同じ閉鎖パターンに当たるときだけ**除外する（`<NuxtLink v-if="isRouteAvailable('/teams')" to="/pricing">` は除外しない）。否定（`!isRouteAvailable(..)`）は 6 の早期 return 以外ではガードと見なさない。
  1. `<GuardedLink>` の属性。
  2. `isRouteAvailable(` / `filterAvailable(` の引数の中（入れ子も含む）。`filterAvailable(NAME)` に渡される・`NAME.filter(.. isRouteAvailable ..)` で絞られる配列 NAME の要素、`[..].filter(.. isRouteAvailable ..)` の要素。
  3. 自身または祖先の要素の `v-if` / `v-show` / `v-else-if` が `isRouteAvailable('/p')` を呼ぶ（`<section v-if="isRouteAvailable(`${base}/x`)"><div><NuxtLink :to="`${base}/x`">`）。
  4. `const canX = computed(() => isRouteAvailable('/p'))` を `v-if="canX"` や `if (canX.value)` で使う。
  5. `if (isRouteAvailable('/p')) navigateTo('/p')`（波括弧の本体も可。条件に `||` を含むものは除外しない）。
  6. `if (!isRouteAvailable('/p')) return`（`throw` も可）の後ろ、囲むブロックの終わりまで（条件に `&&` を含むものは除外しない）。
- **サイドバー定義**: `<BaseSidebar>` に項目を渡すファイル（`TeamSidebar.vue`・`OrganizationSidebar.vue`）の `path:` / `absolutePath:` は、`BaseSidebar.vue` が `isRouteAvailable(` を通している（T1 で `isItemVisible` を一本化した）ときだけ違反にしない。通していない間は違反として台帳に載り、T1 のマージ後に台帳から消す（陳腐化で赤になるので消し忘れない）。相対パス（`path: 'shifts'`）は閉鎖表に当たらないので数えない。
- **除外**: 陣 A3-3 のウィジェット部品表（`utils/extendedScopeWidgets.ts`）に載る部品は辿らない（BE のウィジェット一覧で閉鎖中は描画しない）。
- **凍結台帳**: [`scope-in-closed-links.tsv`](scope-in-closed-links.tsv)（列: ファイル・リテラル・件数・理由。照合キーは (ファイル, リテラル)。行番号は揺れるので持たない）。作成時点（2026-12-11）で 117 件・113 行・43 ファイル。T3〜T7 が直すたびに行を消し（件数を減らし）、目標 0 行（A4-5 の統合後は 0 行）。
- **検査（PR 軽量検査 `.github/workflows/pr-light-checks.yml`）**:
  - `--check`: 台帳に無い違反（新規の直書き・件数の増加）と、台帳にあるのに実体が無い行（陳腐化・件数の減少）のどちらでも非 0（AC-6）。
  - `--no-increase-from <基点の SHA>`: 基点（pull_request は PR の base、merge_group は `merge_group.base_sha`）の台帳より行・件数が増えたら非 0。`--write` で黙って増やせないようにするためで、逃げ道は設けない。基点に台帳が無い（新設）ときは比較を飛ばす。閉鎖表が広がって正当に増える場合も赤になるので、その PR で導線を共通部品に置き換える。
  - 単体テスト `scripts/test_scope_in_closed_links.py`。
- **再生成**: `python3 docs/features/early_release/scripts/scope_in_closed_links.py --write`（既存行の理由は保ち、新しい行には既定の理由を入れる）。直したら行が消えるだけなので、増やす方向に使わない。引数なしで違反一覧（`ファイル:行: リテラル`）。
- **既知の取りこぼし（T8 の Playwright 巡回で補う）**: 名前付きルート（`{ name: 'teams-slug-shifts' }`）、別ファイルの export 定数を導線に渡すもの、props で受け取る基底パスに足すもの、`{{ }}` のテキスト補間。

## A4-2（範囲内画面から範囲外への導線を消す）

マスター裁可（2026-12-11）: 閉鎖状態が未取得・取得失敗のときは、範囲外への導線を隠す（fail-closed）。開放中は従来どおり出す。

- **規則（全画面共通）**: 範囲外（閉鎖表・機能別キーの対象）へ向く可能性があるリンク・タブ・カード・ナビ項目は、必ず共通部品を通して出し分ける。画面ごとに `matchGateKey`・`matchesExtendedScopeClosure`・`isEnabled` を組み合わせない（規約は `frontend/FRONTEND_CODING_CONVENTION.md` §3a）。
  - `<GuardedLink :to>`（`frontend/app/components/GuardedLink.vue`）: `NuxtLink` のラッパ。遷移先が不可ならリンクごと描かない。
  - `useRouteAvailability()`（`frontend/app/composables/useRouteAvailability.ts`）: `isRouteAvailable(to)`（文字列・`RouteLocationRaw`。クエリ・ハッシュは落とす。アプリ外の URL は対象外で、自ドメインの絶対 URL も外部扱い。名前付き・相対はルーターで解決し、ルーターは composable の生成時に取る）と `filterAvailable(items, getPath)`。判定は純関数 `isLinkTargetOpen`（`featureGates.ts`）で、「閉鎖表に当たらない、または閉鎖が `open`」かつ「`GATE_ROUTE_MAP` に当たらない、またはその機能別キーが ON」のとき可。route 層の feature-gate ミドルウェアが通す先とそろえ、見えるものは必ず踏める。
  - `useExtendedScopeOpen()`: 閉鎖状態が `open` のときだけ `true`。リンク以外の範囲外要素（ボタン・取得処理）の出し分けに使う。
- **起動時の取得（T1）**: プラグイン `frontend/app/plugins/extended-scope-closure.ts` がどの画面でも閉鎖状態を確定させる（A4-1 までは閉鎖表に当たるパスを開いたときだけ取っていたため、範囲内ページでは `unknown` のまま残っていた）。
  - SSR では API を叩かない。Nitro のサーバー middleware（`frontend/server/middleware/extended-scope-closure.ts`）がページ要求ごとに閉鎖状態を `event.context.extendedScopeClosure` に置き、プラグインはそれを pinia に入れてクライアントへ引き継ぐ（Nitro と Vue で二重に取らない）。middleware は閉鎖表に当たるページでは取得を待って 404 を判定し（A4-1。5 秒 TTL・5 秒タイムアウト）、範囲内ページでは待たずに最後に取れた値を置く（古ければ裏で取り直す。一度も取れていない・直近が失敗なら `unknown` = 導線は隠す）。BE が遅くても LP を含む範囲内ページの SSR は止まらない。
  - クライアントは引き継いだ値が確定済みなら取り直さない。`unknown` で引き継いだときはハイドレーション後（`app:mounted`）に取り直す。失敗は console.error に出して `unknown` のまま保持し、直前の試行から 30 秒以上空いた画面遷移（`page:finish`）で再試行する。
  - この取得は利用者の操作ではないので、5xx でも共通の「サーバーエラー」トーストを出さない（`useFeatureFlagsApi().getAnonymousFlags` は `useApi` を通さず、認証不要の公開 API 用の薄い ofetch 呼び出しにした。`useActivityPublicApi` と同じ方針。失敗は console.error に残し、閉鎖表に当たるパスでは feature-gate ミドルウェアが従来どおり 503 にする）。単体テストで `useApi` をモックしている spec にこの起動時の取得が混ざらない利点もある。
- **5 出口の一本化（T1）**: グローバルナビ（`useAppNavGroups`）・スコープサイドバー（`BaseSidebar` の `isItemVisible`。相対パスはスコープの絶対パスを組み立てて判定）・スコープのタブとメンバー導線（`ScopePageShell`）・マイページのカード（`pages/my/index.vue`）・設定ハブ（`AdminSettingsHub`）を `isRouteAvailable` / `filterAvailable` に寄せた。スコープサイドバーの項目に手書きしていた機能別キー（`SidebarItem.gateKey`）は廃止し、パスから解決する。番人 `frontend/tests/unit/composables/useRouteAvailability.single-entry.spec.ts` が、5 出口が共通部品を通ること・`matchGateKey` を定義元（`featureGates.ts`）の外で直接使わないこと・`isLinkTargetOpen` と `matchesExtendedScopeClosure` を許可したファイル（定義元・composable・サーバー側の 404 判定）でしか使わないことを検査する。
- **モック E2E への影響**: 起動時プラグインがどの画面でも公開フラグ API（`/api/v1/public/feature-flags`）を呼ぶ。モック E2E で範囲外への導線を検証する spec は、A4-1 と同じく `mockExtendedScopeOpen(page)` で閉鎖を開にする（返さないと取得失敗で `unknown` となり、範囲外への導線が隠れる）。
- **API 依存 TSV**: 抽出が拾う公開フラグ API の画面数が 1 → 2 に増えたため `scope-in-screen-apis.tsv` を再生成した（行の増減なし。巡回 IT の既知の失敗台帳は変えない）。
- **個人・設定系の置き換え（T3）**: 設定ハブ（`pages/settings/index.vue`。`filterAvailable` で billing・ad-preferences・seals を外す）、`pages/social/[handle].vue`・`SocialProfileCard`（followers・following）、`pages/calendar.vue`・`WidgetMyCalendar`（振り返り）、`pages/help/qa.vue`（チュートリアル誘導バナー）、`pages/my/member-qr.vue`、`PaywallModal`（プラン CTA）・`PaywallLock`（購入ボタン）、`AnnouncementItem`（広告停止メニュー）、`SpotlightSlot`・`SyncProgressIndicator`・`SettingsRanchSection`・`TimelinePostCard`（村バッジ）・`DashboardPersonalWidgetGrid`・`DashboardStorageSummary`・`WidgetMyTeams` を共通部品経由にした。凍結台帳は 27 行減った（86 行・90 件 → 59 行・63 件）。
  - **オンボーディング進捗**: `pages/my/index.vue` は閉鎖中（未取得・取得失敗を含む）カードを出さず、`GET /api/v1/onboarding/progresses/me` も呼ばない（`useExtendedScopeOpen()` が true になったとき 1 回だけ取る）。`CLOSURE_GUARDED_CALLS` に登録し、抽出の閉鎖判定の目印に `useExtendedScopeOpen(` も認めた（`CLOSURE_GUARD_MARKS`）。`scope-in-screen-apis.tsv`・`inventory.md` を再生成し、巡回台帳の該当 1 行を削除した。
- **スコープ・管理系の置き換え（T4）**: チーム・組織・管理（`/teams`・`/organizations`・`/admin`・`/system-admin` 配下）の画面の直書きを共通部品に寄せた。凍結台帳 `scope-in-closed-links.tsv` から該当行を除いた（86 行・90 件 → 36 行・36 件）。置き方の型: 配列は `filterAvailable`（`SystemAdminQuickLinks`・`ScopeDashboard` のウィジェット遷移表・管理コンソールのカード）、リンク 1 本は `GuardedLink`（`MemberProfileCard`・`ScopeGuideContent`・学校出欠）、リンクとボタンが混在する出口は `isRouteAvailable` を通した computed を `v-if` に使う（`TeamPageHeader`・`OrgPageHeader` の市・札・免除申請、`EventDetail` の点呼タブ、`system-admin/index` のモデレーション欄、`admin/dashboard` の通報タブ、監査ログの免除監査リンク、`TimelinePostCard` の村）。学校出欠（`pages/teams/[slug]/index.vue`）は閉鎖中に権限 API（`/attendance/permissions`）も呼ばない。テストは `tests/unit/components/scope-admin-closed-links.spec.ts`。
- **公開チーム・組織ページ（T6）**: `pages/public/teams/[slug]/index.vue` と `pages/public/organizations/[slug]/index.vue` は、`useExtendedScopeOpen()` が `false`（閉鎖中・未取得・取得失敗）のとき、公開イベントのタブと取得（`fetchPublicTeamEvents`・`fetchPublicOrgEvents`）、FAQ 節・FAQPage の JSON-LD と取得（`fetchPublicTeamFaqs`・`fetchPublicOrgFaqs`）を出さず呼ばない。ページは 200 のまま。SSR でも起動時プラグインの閉鎖状態が反映される。4 件を `CLOSURE_GUARDED_CALLS` に載せ（閉鎖判定の印は `useExtendedScope(` に加え `useExtendedScopeOpen(` も認める）、入力 TSV を再生成し、巡回 IT の既知の失敗台帳から公開イベント 2 行・FAQ 2 行を消した。閉鎖中に呼ばないことは `frontend/tests/unit/pages/public/public-pages-closure.spec.ts` が固める。
- **フォロー・サポーター（T5）**: フォロー（サポーター）は範囲外機能なので、閉鎖中（未取得・取得失敗を含む）は次を出さない・呼ばない。開放中は従来どおり。
  - チーム・組織のシェル（`pages/teams/[slug].vue`・`pages/organizations/[slug].vue`）は `useScopeFollowWiring` に `extendedScopeOpen: useExtendedScopeOpen()` を渡す。閉の間はフォロー状態の取得（`GET .../follow/status`）・応援・解除を呼ばず、状態は `UNKNOWN` のまま。未取得のあいだに頼まれた状態取得は、開放が確定したら同じスコープに限り 1 回だけ行う（`useScopeFollowWiring.closure.spec.ts`）。
  - ヘッダー（`TeamPageHeader`・`OrgPageHeader`）はフォロー系のボタン・状態表示とサポーター数を出さない（`scopeHeaderFollow.closure.spec.ts`）。検索（`pages/teams/search.vue`・`pages/organizations/search.vue`）は「サポーターになる」を出さず応援しない（`tests/unit/pages/scopeSearchFollow.closure.spec.ts`）。
  - スコープのタブ表（両シェルの `tabs`）は `filterAvailable` で絞る（`supporters`・`reservations` などの閉鎖先。`ScopePageShell` も同じ判定で絞る）。静的番人の台帳から 3 行を消した。
  - 呼び出しは `CLOSURE_GUARDED_CALLS` に登録し（閉鎖判定の印は `useExtendedScope(` と `useExtendedScopeOpen(` のどちらでもよい）、`scope-in-screen-apis.tsv` を再生成した。巡回 IT の既知の失敗台帳から follow/supporter の 6 行を消した。
  - **抽出の過大計上の是正**: `extract_screen_api_deps.py` の関数の切り出しが、引数の型の `;`（`params?: { page?: number; size?: number }`）で打ち切られ、その関数の API 呼び出しを外側の composable 関数（`useTeamSupporters` など）に帰属させていた。そのため composable を使う全画面（supporters は 55 画面）から届くと数えていた。引数の中の `;` では打ち切らないよう直した（`test_screen_api_deps.py`）。同じ理由で過大に数えていた範囲外の GET 4 本（`/events/{eventId}/tickets`・`/matching/requests/{id}/proposals`・`/system-admin/reports`・`/users/{userId}/seals/{sealId}`。いずれも呼ぶ関数を範囲内画面が使っていない）も入力から消えたので、巡回台帳から消した（計 10 行）。範囲内 API の画面数も実態に合わせて変わった。巡回の入力から外れた範囲内の GET 5 本（`/admin/dashboard/users`・`/feedbacks/me`・`/me/circulations/created`・`/teams/{teamId}/members/contactable`・`/organizations/{orgId}/members/contactable`）も、呼ぶ関数を範囲内画面が使っていない過大計上の是正である。あわせて、式本体の矢印関数（`=> expr`）の本体を depth 0 の改行（次の行から始まる式は先頭の改行を飛ばす）で閉じるようにした。後ろの `{` まで走査して無関係な範囲（`CalendarGrid.vue` の `isMultiDay` など）を巻き込んでいたため。これで `useScheduleCrud` の一覧取得が実際に使う画面から届くようになり（1→11 画面）、名前の衝突（`create`）で `POST /me/return-stay-plans` が 2 画面に載る（POST なので巡回の対象外）。
- **LP・/product・料金の導線と文言（T7。A4-3 兼務）**: 閉鎖中・閉鎖状態が未取得のあいだ、次を隠す（SSR でも起動時プラグインが閉鎖状態を入れるので同じ。開放中は従来どおり）。
  - `LpFeatureChips`: 範囲外機能のチップ 7 件（shift・survey（/features/forms）・billing・matching・wallet・karte・village）。`/features/{slug}` を持つものは `isRouteAvailable`、slug の無いものは `useExtendedScopeOpen()` で判定する。
  - `LpUseCaseRow`: 閉じた用途の行 5 件（clinic・salon・gym・restaurant・mansion。`/use-cases/{key}` の閉鎖で判定）。
  - `LpFinalCta` の「料金プランを見る」、`pages/product.vue` の料金 CTA（/pricing）と範囲外の `/features/{slug}` カード、旧テーマ `LandingFeatures` の範囲外カード。
  - 文言の差し替え（閉鎖中だけ。6 言語）: LP の料金注記（`landing.v2.features.pricing_note_closed_segments`）、v2 FAQ 0（`landing.v2.cta.faq.0.a_closed`）、旧テーマ FAQ の有料プラン 2 問（`landing.faq.items.{0,1}.a_closed`）を「現在は基本機能を無料で提供しており、有料プランは準備中」の趣旨にする。
  - 実機 E2E `frontend/tests/e2e/real/pricing-public-page.spec.ts` は閉鎖キー ON の環境が前提（開始時に公開フラグ API で確認し、閉のときは理由つきで失敗）。閉鎖中の 404 は A4-1 の `cmp-261201-2347-route-closure.real.spec.ts` が検証する。
  - 台帳 `scope-in-closed-links.tsv` から `LpFinalCta.vue`・`product.vue` の `/pricing` 2 行を消した（この時点の件数は他の T との統合前の値。最終値は下の「A4-5」節の「巡回台帳の消し込み」）。
  - **A4-5 で工事中の札へ置き換え**（T10。マスター判断 2026-12-17）: LP（公開の紹介面: `/`・`/product`・`/use-cases/*`）では、上の「隠す」をやめ、閉鎖中・未取得は範囲外の項目を**隠さず「工事中」の札（`UnderConstructionBadge`、`data-testid="under-construction-badge"`）を付けて押せなく**する（`<div aria-disabled="true">`・`<span>` で描き、`a[href]`・`button` を出さない。押してもダイアログも遷移も無い）。札の対象は `/features/{slug}` の閉鎖ではなく**機能の BE パッケージが範囲内か**で決め、棚卸し表 `frontend/app/utils/lpUnderConstruction.ts` に置く（札あり: 予約・シフト・ファイル共有・会費/決済・マッチング・ウォレット・カルテ・ビレッジと、それに触れる用途の story・chips・旧用途の benefits・features_used、範囲別タブ 4 項目、スケジュールの Google カレンダー同期。札なし: アンケート・投票（survey）・回覧板・電子印鑑）。用途 10 件・チップ 16 件はすべて出し、`/product`・旧 `LandingFeatures` はリンク 4＋札 4、`/product` の料金節と LP の「料金プランを見る」は札付きの文言（`/pricing` へのリンクなし）。文言は「準備中」を「工事中」にそろえ、v2 FAQ 8（会費の代理支払い）・9（到着・退場と不在アラート）と旧用途の desc・detail に閉鎖中の文言（`a_closed`・`*_closed`）を足した（6 言語）。アプリ内の画面は従来どおり隠す。静的番人・凍結台帳は変えていない（LP の行は増えない）。単体は `LandingScopeClosure.spec.ts`・`tests/unit/utils/lpUnderConstruction.spec.ts`、実機は `cmp-261201-2347-closed-links.real.spec.ts` の LP 部。
- **広告の範囲外部品（A4-5 T2。マスター確定 Q4）**: 広告枠 Spotlight（`ScopeDashboard`・`DashboardPersonalPanel`・`pages/teams/[slug]/announcements.vue`）は、`useExtendedScopeOpen()` が `false`（閉鎖中・未取得・取得失敗）のとき枠もスケルトンも描かず `GET /spotlight/content` を呼ばない。すでに配信された「広告」ラベル付きのお知らせ（`AnnouncementItem`）と掲載面の広告（`SpotlightSlot`）は、本文と「広告」ラベルを閉鎖中も出し、メニューの起動ボタン・通報モーダル（`AdReportModal`）・広告主の非表示だけを隠す（`POST /me/ad-reports`・`GET/PUT /me/ad-preferences` は 0 件）。判定済みの部品を `extract_screen_api_deps.py` の `CLOSURE_GUARDED_SOURCES`（ダッシュボード 2 部品の spotlight/content、`SpotlightSlot` の ad-preferences）と `CLOSURE_GUARDED_CALLS`（お知らせ画面の spotlight/content）に登録し、`scope-in-screen-apis.tsv`・`inventory.md` を再生成、巡回 IT の既知の失敗台帳から `GET /me/ad-preferences`・`GET /spotlight/content` の 2 行を消した。閉鎖中に呼ばないことは各部品の `*.closure.spec.ts` / `*.spotlightClosure.spec.ts` が固める。
- **お気に入りの範囲外部品（A4-5 T3）**: `FavoriteToggleButton`（チーム・組織・KB ページ・ブログ著者の各画面に置く）は、`useExtendedScopeOpen()` が `false`（閉鎖中・未取得・取得失敗）のときボタンを描かず、状態取得（`GET /me/favorites/check`）・登録（`POST /me/favorites`）・解除（`DELETE /me/favorites/{id}`）を呼ばない。未取得→開放が確定したら状態を取り直し、開放→閉鎖になったら旧状態を捨てる。部品を `extract_screen_api_deps.py` の `CLOSURE_GUARDED_SOURCES` に登録し、`scope-in-screen-apis.tsv`・`inventory.md` を再生成（件数の最終値は下の「A4-5」節）、巡回 IT の既知の失敗台帳から `GET /me/favorites/check` の行を消した。閉鎖中に呼ばないことは `FavoriteToggleButton.closure.spec.ts` が固める。
- **LINE 連携の範囲外部品（A4-5 T4。AC-2a〜2e・P2-13）**: LINE 連携は範囲外だが、OAuth（Google 等）は範囲内なので、`useAccountLinkedAccounts`（account.vue の連携節）と `/settings/linked-accounts` は OAuth 一覧を LINE とは独立に取得し、LINE の失敗・閉鎖に巻き込まれない（OAuth の失敗は `load_error`、LINE の失敗は `line_load_error` で別に通知。OAuth が 0 件は通知なしの空表示）。`useExtendedScopeOpen()` が `false`（閉鎖中・未取得・取得失敗）の間は、LINE の節（`SettingsLinkedAccountsSection`・linked-accounts）、ヘルプ（`LinkedAccountsGuideModal`）の LINE 説明を描かず、`GET /users/me/line/status`・`DELETE /users/me/line/link` を呼ばない。LINE の節は取得に成功して未連携と確定したときだけ「未連携」の案内を出し、取得中は `line_loading`、失敗は `line_load_failed` を出す（`lineLoadState`）。設定ハブの連携項目は説明を LINE を含まない `settings.hub.linkedAccounts.descriptionOauthOnly` に切り替える。未取得→開放で LINE を取り直し、開放→閉鎖で状態を捨てる（古い取得の結果は世代で捨てる）。判定済みの部品を `extract_screen_api_deps.py` の `CLOSURE_GUARDED_SOURCES`（`useAccountLinkedAccounts.ts` の 2 API と、emit 名 `unlinkLine` の名前衝突で届く `SettingsLinkedAccountsSection.vue` の DELETE）へ登録し、`scope-in-screen-apis.tsv`・`inventory.md` を再生成、巡回 IT の既知の失敗台帳から `GET /users/me/line/status` の行を消した。単体は `useAccountLinkedAccounts.closure.spec.ts`・`SettingsLinkedAccountsSection.closure.spec.ts`・`LinkedAccountsGuideModal.closure.spec.ts`・`linked-accounts.closure.spec.ts`・`pages/settings/index.spec.ts`。
- **帰省の範囲外部品（A4-5 T5）**: チームのメンバー表（`MemberTable`。`pages/teams/[slug]/members.vue`・`pages/organizations/[slug]/members.vue` から使う）の「帰省」列は、`useExtendedScopeOpen()` が `false`（閉鎖中・未取得・取得失敗）のとき描かず、一括取得（`GET /api/v1/teams/{slug}/members/return-stay-plans`）を呼ばない（メンバー一覧そのものは範囲内なので取る）。メンバー 0 件のときは開放中でも取得 0。未取得→開放が確定したら取得済みのメンバーに対して 1 回取り直し（開放中は 400 件で 1 回、401 件で 2 回）、開放→閉鎖になったら列と旧結果を捨てる。部品を `extract_screen_api_deps.py` の `CLOSURE_GUARDED_SOURCES` に登録し、巡回台帳 `scope_in_patrol_known_failures.tsv` から該当の 1 行を消した。あわせて抽出器を直した: 型だけの import（`import type`・`import { type X }`）は到達を作らない（.vue の識別子からも除く）。これで、メンバー表が型 import（`TeamReturnStayPlan`）と名前衝突（`create`・`update`・`remove`）で `useReturnStayPlanApi.ts` を到達に入れ、`POST/PUT/DELETE /api/v1/me/return-stay-plans` を過大に数えていた誤りが消えた（登録で隠さず抽出で解決。回帰試験は `test_screen_api_deps.py` の `TypeOnlyImportTest`）。他の画面でも型 import 由来の過大計上が消え、範囲内 API の「範囲内画面数」が数件減った（行の増減なし）。単体は `frontend/app/components/MemberTable.closure.spec.ts`（要求回数はモックの呼び出し回数）。
- **試合・成績の範囲外部品（A4-5 T6）**: 試合（`match`）と成績（`performance`）は範囲外。
  - 予定詳細 `EventDetailPanel` の「この試合を記録」（ボタン・組織選択・補足）は、`useExtendedScopeOpen()` が `false`（閉鎖中・未取得・取得失敗）のとき描かず、組織解決（`/me/teams`）・既存試合の照会（`GET .../matches/by-schedule/{scheduleId}`）・作成（`POST .../matches`）を呼ばない。未取得→開放が確定したら組織解決を取り直し、開放→閉鎖では選択肢・選択を捨てる。解決・照会の await 中に閉鎖へ変わったら、旧結果で先へ進まない。live 画面へ移る前にも共通の判定 `isRouteAvailable` を通す（閉鎖先の直書きを凍結台帳から外すため）。開放中は既存試合があれば作成せず既存の live へ、無ければ 1 件作って新しい live へ移る。単体は `EventDetailPanel.matchClosure.spec.ts`。
  - 部品を `extract_screen_api_deps.py` の `CLOSURE_GUARDED_SOURCES` に登録（`EventDetailPanel.vue` が実際に呼ぶ by-schedule の GET 2 本・`POST matches` 2 本）。`scope-in-screen-apis.tsv` を再生成し、`inventory.md` を更新した。
  - 未使用の成績 API 関数 `getSchedulePerformance`・`bulkCreatePerformanceRecords`（`useScheduleAnalytics`）と、`useScheduleApi` の転送を削除した（呼び出し元ゼロを grep で確認。`usePerformanceApi` の同名関数は残す）。これで `schedules/{id}/performance` の 2 行が TSV から消える。
  - 巡回 IT の既知の失敗台帳から by-schedule 2 行・`schedules/{id}/performance` 1 行を消し込み、凍結台帳 `scope-in-closed-links.tsv` から `EventDetailPanel` の live 2 行を消した（`--check`・`--no-increase-from origin/main` OK）。
- **チャット宛先・ロイヤルティ・求人キューの範囲外部品（A4-5 T8）**:
  - ロイヤルティ（`useLoyaltyStaffAccess`。`BaseSidebar` が SYSTEM_ADMIN 兼任の導線判定に使う）は、`useExtendedScopeOpen()` が `false`（閉鎖中・未取得・取得失敗）の間、チーム取得（`GET /teams/{slug}`）もカタログ取得（`GET /teams/{teamId}/loyalty/operation-catalog`）も行わず、導線を許可しない。開放が確定したら 1 回だけ取り直し、開放→閉鎖で許可を捨てる（飛行中の応答は世代で無効化）。`CLOSURE_GUARDED_SOURCES` に登録し、巡回 IT の既知の失敗台帳から該当 1 行を消した。単体は `useLoyaltyStaffAccess.closure.spec.ts`。
  - 求人チェックインの待ち行列（`plugins/jobCheckInOnlineFlush.client.ts`）は、閉鎖中・未取得・取得失敗の間、起動時・再接続（`online`）時・開放確定時のどの経路でも `POST /jobs/check-ins` を送らず、IndexedDB の保存済みの項目も変えない。開放が確定したらオンラインのときだけ再送し（再接続時に閉鎖状態が未取得・失敗のままなら、ストアの `loadClosureState` で取り直す。画面遷移を待たない。同時取得は 1 本に束ねられる）、送信の途中で閉鎖に変わったら残りを送らず保持する。3 件中 2 件目が失敗したら 1 件目だけを削除する（従来どおり）。進行中の送信は 1 本だけで、起動・再接続・開放確定が重なっても二重に送らない。待ち行列 0 件では全経路で送信 0（0 件→ありの遷移も含む）。画面ではなくプラグインなので `CLOSURE_GUARDED_CALLS` に登録した。単体は `tests/unit/plugins/jobCheckInOnlineFlush.spec.ts`（実際の待ち行列＝fake-indexeddb と、`useApi` の呼び出し回数）。
  - チャットの STOMP 宛先: `useChatWebSocket` の村ロビー在席の拒否グループが `/villages/...` だけの基底文字列を組み立てていたため、静的番人（`scope_in_closed_links.py`）が画面遷移と誤認して凍結台帳に誤検出の 1 行を持っていた。宛先を完全な文字列（`/topic/villages/{id}/lobby/presence`・`/app/villages/{id}/lobby/presence/{join|heartbeat|leave}`）で書いて誤検出を消し、台帳の行を削除した（3 行 → 2 行。`test_scope_in_closed_links.py` が再発を拒む）。
  - 消し込んだ範囲内画面→範囲外 API は `GET /teams/{teamId}/loyalty/operation-catalog`・`POST /jobs/check-ins`（件数の最終値は下の「A4-5」節）。
- **動的番人: Playwright 巡回（T8）**: [`frontend/tests/e2e/early-release-closed-links-patrol.spec.ts`](../../../frontend/tests/e2e/early-release-closed-links-patrol.spec.ts)。静的番人が取りこぼす遷移先（名前付きルート・別ファイルの定数・props の基底パス・テキスト補間）を、実際に描画した DOM の `a[href]` で補う。モック E2E（BE 不要）で、`frontend-e2e-ci.yml` の smoke に載せている。
  - **代表画面（12）**: `/my`・`/settings`・`/calendar`・`/help/qa`・`/social/{handle}`・`/teams/{slug}`・`/teams/{slug}/info`・`/organizations/{slug}`・`/organizations/{slug}/info`・`/system-admin`（SYSTEM_ADMIN）・`/admin/dashboard`（SYSTEM_ADMIN）・`/dashboard`。機能別キー（`GATE_ROUTE_MAP`）は全て ON にし、隠れる原因を閉鎖キーだけにする。
  - **検証（画面ごと）**: リンクは共通ナビ（サイドバー・ヘッダー）を除き、`<main>`（画面本体）の中の `a[href]` だけを数える。共通ナビは全画面共通で、画面本体が描かれなくても残るため。(1) 閉鎖中（公開フラグ API が閉鎖キー OFF）と (3) 取得失敗（500。fail-closed）では、閉鎖先（生成定数 `EXTENDED_SCOPE_CLOSED_ROUTES` を `matchesExtendedScopeClosure` で照合。パターンは spec に写さない）を指す `a[href]` が 0 件。(2) 開放中（`mockExtendedScopeOpen`）では、従来出していた閉鎖先リンクが `<main>` に出る（`/my` の `/my/charts`・`/my/reservations`・`/my/onboarding`、設定ハブの `/my/ranch`、ヘルプ Q&A の `/my/onboarding`、ソーシャルの followers・following、チーム・組織のサポーター・予約・課金タブ、運営コンソールの通報・広告・モデレーションなど）。常に隠すだけの壊れ方を検出する。
  - **描画完了の確認（3 状態すべて）**: リンクを数える前に、画面固有の要素が見えることを待つ（`/my`・`/settings`・ヘルプ・ソーシャル・運営コンソール・管理ダッシュボードは `<main>` 内の見出し、`/calendar` は `calendar-body`、`/dashboard` は `scope-carousel`、チーム・組織は `<main>` 内のメンバータブのリンク）。あわせて範囲内の画面本体リンク（`inScope`）が出ていることも確かめる（空描画の偽の緑の防止）。
  - **開放中の閉鎖先リンクを持たない画面**: `/calendar`（振り返りへの遷移はクリックハンドラで `a[href]` が無い）、`/admin/dashboard`（通報はタブのボタン）、`/dashboard`（閉鎖先リンクを出すウィジェットが API データ依存でモックでは出せない）は AC-1・AC-4（0 件）と描画完了のみを見る。開放中の出し分けはほかの画面と単体テストが担う。
  - **対象外**: 公開チーム・公開組織ページは SSR が BE を直接叩く（`page.route` で傍受できない）うえ、閉鎖先の出し分けがリンクでなくタブ・節なので、`public-pages-closure.spec.ts`（単体）に任せる。LP は T7 の後で加える。
  - **確認**: 判定（`isLinkTargetOpen`）を一時的に常に true にすると、開放中の閉鎖先リンクを持つ 9 画面で 0 件の検査が赤になる。残る 3 画面（上記の開放中の閉鎖先リンクを持たない画面）は描画完了と閉鎖中・取得失敗時の 0 件だけを見るので赤にならない（確認後に戻した）。
- **実機 E2E**: [`frontend/tests/e2e/real/cmp-261201-2347-closed-links.real.spec.ts`](../../../frontend/tests/e2e/real/cmp-261201-2347-closed-links.real.spec.ts)（実 BE・実 FE・MySQL・Valkey。閉鎖キーを切り替えるので `playwright-cmp261201-2347-closure.config.ts` で A4-1 の実機 E2E と並べて回す）。未ログインの LP（チップ・用途行・料金 CTA・料金注記・FAQ の閉鎖文言。英語の文間の空白を含む）と公開チーム・公開組織ページ（行事タブ・FAQ 節・FAQPage JSON-LD）、チームの一般メンバー・組織の一般メンバー・チーム管理者・組織管理者・SYSTEM_ADMIN・他テナントのメンバーで代表画面の `<main>` とサイドバー・ナビに閉鎖先への `a[href]` が 0 件・フォロー系の表示なし・閉鎖中に呼ばない API（follow/status・supporters・onboarding/progresses/me・公開 events・公開 faqs）をブラウザが要求しないこと、閉鎖先の URL 直打ちが閉鎖表示（404）になることを確かめる。偽の緑を防ぐため、閉鎖キーを開いて同じ導線・API が出ることを対照として確かめ、公開 FAQ・公開設定を置いたまま閉じ直しても公開ページに出ないことも確かめる。結果は [`docs/evidence/CMP-261201-2347-a4-2-real.md`](../../evidence/CMP-261201-2347-a4-2-real.md)。
  - A4-1 の実機 E2E の AC-13 は、A4-2 T1 で範囲内ページの SSR でも閉鎖状態を引き継ぐようになったため、ブラウザからの公開フラグの取得が 0 回になる期待へ改めた。閉鎖中はサイドバーに範囲外への項目が無いので、SPA 内遷移はルーターへの push で起こす。
- **未着手（A4-2 の後続）**: LP（`/`）を巡回の代表画面に加えること。A4-5 の T11（モック巡回の拡張）で扱う。T10 の工事中の札は実装済みだが、巡回 spec への LP の追加は未実施（LP は閉鎖中に札が 1 件以上あることを見る形になる）。

## A4-5（範囲確定の追補・リンク以外の部品・LP 工事中）

マスター裁可（2026-12-17）Q1・Q3・Q4 と、リンクでない範囲外の部品（ボタン・列・取得処理）の閉鎖、LP の工事中の札。DB の変更は無い（`electronic_seals`・`circulation_recipients.seal_id`・`activity_results.attachments` は既存）。

- **編入したもの**: `seal/controller/SealController.java` の一覧 `GET /api/v1/users/{userId}/seals`・再生成 `POST /api/v1/users/{userId}/seals/regenerate` の 2 メソッド（Controller 単位で範囲内、残り 6 メソッドはメソッド単位で閉鎖）。活動記録の添付の閲覧口 `ActivityAttachmentController` の 2 メソッド（上の範囲表）。画面 `/settings/seals` も範囲内へ。
- **入口の宣言**: 上の 4 メソッドに `@AlwaysReachable(CORE)` を付けた（A3-6 と同じ流儀）。`api_gate_declaration_freeze.txt` に `ActivityAttachmentController`（未宣言 0・2 本）を足した。
- **閉じたままのもの**: `SealController` の `getScopeDefaults`・`updateScopeDefaults`（既定は押印で読まれない）、`getSeal`・`createSeal`・`updateSeal`・`deleteSeal`（`createSeal`・`updateSeal` は任意の表示文字で印影を作れる）。`SealStampController` 全体（押印ログの照合 `verifyStamp` に本人の突合が無い）、`SealAdminController` 全体（運営の一括再生成）。メソッド単位の閉鎖は [`scope-in-method-closures.txt`](scope-in-method-closures.txt) の「陣 A4-5」節。
- **回覧板の押印者本人の印鑑照合**: 押印は押印される受信者行の本人（代理確認でも本人）の有効な印鑑に限る。他人の印鑑・存在しない ID・論理削除済みは区別せず 400 `CIRCULATION_023`（`CirculationErrorCode.INVALID_SEAL`。SPI `seal/spi/OwnedSealLookup`）。`StampRequest.sealId` は `@NotNull` のまま（FE の `CirculationStampRequest.sealId` も必須で、契約は閉鎖の有無で変わらない）。`sealVariant` は送られても使わず、BE が印鑑の値を記録する。
- **再生成のレート制限**: 1 時間 3 回まで、超えたら 429 `SEAL_011`（`Retry-After` 付き。`SealRegenerateRateLimit`）。他人の userId への要求（403）は本人の枠を消費しない。
- **添付の口の認可**: 活動記録の閲覧権限（詳細と同じ 403/404。metadata のみの閲覧者・他人の DRAFT は不可）とファイル共有の ACL の AND。ファイルのフォルダのスコープ（種別＋ID）が記録と一致すること（テナント一致）、`fileId` が記録の添付に含まれること（含まれなければ 404 `ACTIVITY_027`）、対象は先頭 10 件。見られない添付は `available:false` だけを返し名前を出さない。作成・更新の `fileIds` は 10 件まで（重複 400 `ACTIVITY_028`、別スコープ・不在・閲覧不可 403 `ACTIVITY_026`）。仕様は [F06.4 §13.9](../F06.4_activity_records.md)。
- **部品ごとの閉鎖**: 広告（T2）・お気に入り（T3）・LINE 連携（T4）・帰省（T5）・試合と成績（T6）・チャット宛先／ロイヤルティ／求人キュー（T8）は上の「A4-2」節の各項。閉鎖判定の印は `extract_screen_api_deps.py` の `CLOSURE_GUARDED_SOURCES`（呼び出し経路単位）に登録し、登録漏れ・陳腐化を `test_screen_api_deps.py` が検査する。
- **巡回台帳の消し込み（統合後の最終値。生成物から数えた）**:
  - 範囲内画面→範囲外 API: **50 件**（[`inventory.md`](inventory.md) (f) 節・[`scope-in-screen-apis.tsv`](scope-in-screen-apis.tsv) の `scope=out` 行。陣別は A3-1 1・A3-2 6・A4 43）。
  - 巡回 IT の既知の失敗台帳 `backend/src/test/resources/early_release/scope_in_patrol_known_failures.tsv`: **19 行**（A3-1 1・A3-2 1・A4 16・ENV 1 の `system-logs`）。A4-5 の担当分（spotlight・favorites・LINE・帰省・by-schedule・performance・フォーム・property-history・vendors・workflow・チェックイン・scope-defaults ほか）は消し込み済み。A4 の残り 16 行は理由欄どおり陣 A4-6（範囲外 API 依存の整理）へ送る。
  - 凍結台帳 [`scope-in-closed-links.tsv`](scope-in-closed-links.tsv): **0 行**（目標達成）。
  - 各 T の項に書いていた件数は、統合前の各ブランチ単独の値だったので外し、最終値はここに 1 か所にまとめた。
- **LP 工事中の規則**: LP（公開の紹介面: `/`・`/product`・`/use-cases/*`）は、閉鎖中・未取得・取得失敗（fail-closed）に範囲外の項目を隠さず、`UnderConstructionBadge`（`data-testid="under-construction-badge"`）を付けて押せなくする。`<div aria-disabled="true">`・`<span>` で描き、`a[href]`・`button` を出さない（押してもダイアログも遷移も無い）。札の対象は `/features/{slug}` の閉鎖ではなく機能の BE パッケージが範囲内かで決め、棚卸し表は `frontend/app/utils/lpUnderConstruction.ts`。札を付けない: アンケート・投票・回覧板・電子印鑑。開放中は札 0 で従来どおり。アプリ内の画面は従来どおり隠す。静的番人・凍結台帳は変えない。詳細は上の「A4-2」節の T10 の項。規約は `frontend/FRONTEND_CODING_CONVENTION.md` §3a。
- **試験**: BE は `SealSelfScopeContractIT`（印鑑の範囲内 2 メソッドと閉鎖 6 メソッド）、`SealRegenerateRateLimitTest`、`OwnedSealLookupServiceTest`、`CirculationStampRecipientAclScopeContractIT`（本人印鑑照合）、`ActivityAttachmentContractIT`（添付の口）、`ApiGateDeclarationGuardTest`、`EarlyReleaseClosureGuardTest`。FE は各部品の `*.closure.spec.ts`・`useAccountSeals.spec.ts`・`pages/activities/[id].spec.ts`・`tests/unit/components/LandingScopeClosure.spec.ts`・`tests/unit/utils/lpUnderConstruction.spec.ts`、実機は `cmp-261201-2347-closed-links.real.spec.ts` の LP 部。抽出は `scripts/test_screen_api_deps.py`。
- **未実施**: A4-5 分の実機 E2E（権限あり／なし／他テナントのロール横断・URL 直打ち）、アリシゼーション、モック巡回への LP 追加（T11）。

## A4-7（範囲内の管理画面に残る範囲外の表示を閉鎖中は隠す。CMP-261217-2355）

範囲内の管理画面・案内画面に残っていた範囲外の機能の表示と操作を、閉鎖中は隠す（マスター裁可 2026-12-17「閉鎖中は隠す」）。DB の変更は無い。開放中は従来どおり（単件の割当・解除の修正と、更新ヘッダの必須化を除く）。

### 裁可

| # | 論点 | 裁可 |
|---|---|---|
| Q1 | チーム基本情報のタイムゾーン・地図の 2 項目 | 両方とも残す。予約・店舗の前提を外した文言にし、予約の補足は開放中だけ出す |
| Q2 | 組織の翻訳管理 | 機能は不要。画面を範囲外にして閉じる（撤去は別の課題） |
| Q3 | ダッシュボードの容量カード | 閉鎖中・未取得・取得失敗では隠す |
| Q4 | 範囲外モジュールの切替 | 有効化・無効化とも 403 |
| Q5 | 「有効な機能 X/10」 | 数え方は変えない（非表示の分も含み、上限を消費する） |
| Q6 | 旧モジュール経路 | ADMIN 限定＋在籍確認＋パスと本文の ID の一致＋閉鎖 |
| Q7 | 解除・削除・ロール変更で範囲外の既定権限に戻ること | 許容する（下の「許容した事項」） |
| Q8 | ご利用ガイドの「ストレージの上限は？」と設定の「ストレージ」画面（T15） | どちらも閉鎖中は隠す（2026-12-30） |

権限グループ（作成・複製・割当・保持・開閉をまたぐ保存）と、範囲外モジュールの単件取得（403）は推奨どおりで裁可。

### 表示版（`X-Extended-Scope-View`）

範囲外を隠した一覧を取得したときの開閉（`OPEN`／`CLOSED`）を応答ヘッダで FE に持たせ、保存のときに要求ヘッダとして返させる。保存の時点で開閉が変わっていれば、更新せずに 409 を返す。「閉鎖中の画面から開放後に保存して非表示の値を消す」事故と、その逆向きを防ぐためのもので、楽観ロックの代わりではない（同じ状態に戻る間の別の利用者の編集は検出しない）。

対象の一覧は `common/featuregate/ExtendedScopeViewTargets.java` の 1 か所（これ以外の API には付けない）。

| 区分 | 対象 |
|---|---|
| 応答ヘッダだけ（GET。`Cache-Control: no-store`） | team・org の `/modules`・`/modules/catalog`、通知種別の一覧、`GET /api/v1/permissions`、権限グループの一覧（team・org・admin）、既定権限の GET、`/feature-display-policies` の GET、横断検索 `GET /api/v1/search`（T14） |
| 要求ヘッダは任意（送られたら照合） | 権限グループの作成・複製・割当（admin の単件割当・解除を含む）、既定権限の PUT、通知種別の一括 PUT、`/feature-display-policies` の PUT |
| 要求ヘッダは必須 | 権限グループの更新（team PATCH・org PATCH・admin PUT） |

- 評価の順序は、Bean Validation（400）→ スコープの実在 → 認可・越境の秘匿（403／404）→ 表示版ヘッダの形式（400 `FEATURE_GATE_003`）→ 照合（409 `FEATURE_GATE_002`）→ 閉鎖（403 `FEATURE_GATE_001`）→ 業務の検証。拒否したときは 1 件も更新しない。
- HTTP 要求のない呼び出し（Service を直接呼ぶ試験・バッチ）はヘッダを照合しないが、認可と閉鎖の判定は行う。
- CORS は `X-Extended-Scope-View` を公開ヘッダにしている（[`docs/security/03_security_headers_and_csp.md`](../../security/03_security_headers_and_csp.md) §6）。
- FE の部品と画面の作法は `frontend/FRONTEND_CODING_CONVENTION.md` の「表示版」の節。

### 移行の手順（更新ヘッダの必須化）

閉鎖中の GET・カタログから範囲外の権限名を消すと、ヘッダを送らない旧い画面は範囲外の ID を落として保存してしまう。そのため、**名前の絞り込み（T3b）と更新ヘッダの必須化（T11）は同じ PR で同時に有効にした**。順序は次のとおり。

1. 権限の BE の前半（T3a）。更新ヘッダは任意で、GET は範囲外の名前を返し続ける（保存値はサーバーの合成で残る）。
2. FE が権限グループの全操作でヘッダを送る（T8a）。
3. 名前の絞り込みと必須化を同時に有効にする（T3b＋T11）。

**必須の要求ヘッダは破壊的な契約変更**である。ヘッダを送らない旧画面・旧 PWA・将来のネイティブアプリの更新は 400 になる（保存値は変わらない）。本番は未構築なので、猶予期間は置いていない。

### 閉鎖中に隠すもの・拒否するもの

| 対象 | 閉鎖中の扱い | 実装の場所 |
|---|---|---|
| 機能設定のモジュール（チーム・組織）・テンプレート | 範囲外を一覧から除き、切替は 403。適用は範囲外を飛ばす。有料・上限の文言は閉鎖用（[F01.3 §6-1](../F01.3_template_module.md)） | BE（T1）・FE（T8b） |
| 通知種別 | 範囲外の種別を返さず、含む更新は 403（[F04.3](../F04.3_push_notification.md)） | BE（T2） |
| 権限グループ・権限カタログ | 範囲外の名前を返さない。範囲外を含むグループの新規作成・複製・新規割当・対象ロール変更は 403。保存済みの紐付けは残す（[F01.2 02_api_design](../F01.2_org_team_member_role/02_api_design.md)） | BE（T3a・T3b）・FE（T8a） |
| MEMBER の既定権限 | 2 件（`MANAGE_SCHEDULES`・`MANAGE_POSTS`）。`MANAGE_FILES` の保存値は変えない | BE（T3a）・FE（T8b） |
| 一般機能の表示設定 | 範囲外キーを応答から除き、含む PUT は 403（SYSTEM_ADMIN も。[F01.3.1](../F01.3.1_scope_feature_display_policy.md)） | BE（T4） |
| ご利用ガイド | 有料の札・料金の Q&A・プランへの導線を出さず、範囲外の語を含む文言は `_closed` にする | FE（T5） |
| ダッシュボード | 容量カードを描かず使用量 API も呼ばない。「チームを探す」の説明はサポーターに触れない文言 | FE（T5） |
| ご利用ガイドの容量・ストレージ画面・所在地の注記 | ガイドの「ストレージの上限は？」の問い・「使用量を確認」の導線・組織の Q&A「チームとストレージ容量は共通ですか？」を出さず、使用量 API も呼ばない（見出しは容量に触れない `limitsTitle_closed`）。`/settings/storage` は範囲外ルートとして閉じ、設定一覧の入口も出さない。チーム基本情報の所在地の注記は札立て（募集）に触れない `team.regionCode.help_closed` | FE（T15） |
| チーム基本情報 | 予約の補足を出さない | FE（T8b） |
| 組織の翻訳管理画面 | 範囲外ルートとして閉じる。閉鎖中は閉鎖の表示（404）、閉鎖状態の取得に失敗したときは取得失敗のエラー画面（503） | T6 |
| 横断検索（`/search`・ヘッダーの検索候補） | 範囲外の種別（FILE＝ファイル共有）を結果・件数・`typeCounts` のキー・`meta.total`・サジェストから外す（Contributor を呼ばない。`type=FILE` の指定は 0 件）。FE は開放が確かめられたときだけ「ファイル」のタブ・結果カード・タイムアウトの種別名を出す（[F04.6](../F04.6_search.md)） | BE・FE（T14） |

FE の公開フラグが未取得・取得失敗のとき、BE が絞る一覧は応答の表示版に従い（公開フラグは取り直す）、FE だけで出し分ける要素は隠す。ご利用ガイドは、公開フラグと表示版の両方が開放でなければ開放側の案内を出さない。

管理用の単件割当・解除（`/admin/permission-groups/{id}/assign|unassign/{userId}`）は、指定した 1 件だけを足し引きする差分操作に直した（従来はほかの割当が消えていた。開閉に関係ない既存の欠陥）。

### 範囲内の API に残る範囲外の権限

範囲内のパッケージが参照する範囲外の権限名は、`role/PermissionExtendedScopeUsageGuardTest` の凍結表と完全一致させる（増えたら赤）。分類の正本は `role/PermissionExtendedScope.java`。

| 権限 | 範囲内の参照 | 閉鎖中の実効 |
|---|---|---|
| `MANAGE_SHIFTS` | `TeamShiftSettingsController`（`PATCH /teams/{slug}/shift-settings`） | ある。既存の保持者はそのまま、新規の付与は拒否 |
| `MANAGE_RESERVATIONS` | `AdminBusinessAlertService`（予約件数の対象判定） | ある。同上 |
| `BUDGET_VIEW`・`TEAM_BUDGET_VIEW` | `AdminLensSummaryFacade` | なし（先に閉鎖の判定） |
| `MANAGE_TEAM_BILLING`・`MANAGE_ORGANIZATION_BILLING` | `BillingPermissionGroupGuard`（付与の守り） | なし |
| `MANAGE_FILES` | `MemberDefaultPermissionService`（定義だけ） | なし |
| `BUDGET_ADMIN` | 予算超過の通知の宛先解決（呼び出し元は範囲外） | なし |
| `SERVE_AS_STAFF` | `TeamRecipientAccessQuery`（呼び出し元は範囲外） | なし |

### 許容した事項

- **既定権限への戻り**: MEMBER が、対象ロールの一致する割当を 1 つも持たなくなると（解除・削除・ロール変更）、保存済みの既定権限に戻る。範囲外の `MANAGE_FILES`・`VIEW_OWN_HOURLY_RATE` も戻り、閉鎖中でも `GET /{slug}/me/permissions` に**名前が返る**。範囲内の業務の認可には使われていないことを番人が固定する。
- **X/10 の消費**: 非表示の範囲外モジュールも有効なら数え、上限を消費する（本番は未構築で該当するテナントが無い）。
- **範囲外の権限だけのグループ**は、閉鎖中は選べる権限が 0 件になり保存できない（名前だけの変更は 400）。
- **既存の実効は変えない**: すでに付与されている範囲外の権限は、閉鎖中もそのまま効く（`MANAGE_SHIFTS` を持つ DEPUTY_ADMIN は `shift-settings` を更新できる）。

### 試験と未実施

- モック巡回 `frontend/tests/e2e/early-release-closed-links-patrol.spec.ts`（機能設定・ご利用ガイド・通知設定・ダッシュボード・翻訳管理の直打ち。開放・閉鎖・取得失敗・「BE は開放・FE は失敗」）。BE は各タスクの試験（`ExtendedScopeViewIT`・`ModuleExtendedScopeClosureIT`・`NotificationTypePreferenceClosureIT`・`PermissionGroupClosureIT`・`PermissionGroupScopeViewIT`・`ScopeFeatureDisplayClosureIT` ほか）。
- 範囲外の言及の洗い出しの番人（T9。AC-14）は [`scripts/scope_out_mentions.py`](scripts/scope_out_mentions.py)。範囲内のページから届く i18n キーのうち範囲外の機能に触れる文言・展開できない動的キー・BE カタログの印の漏れ・範囲内の FE が参照する範囲外の権限名を、凍結台帳 [`scope-out-mentions.tsv`](scope-out-mentions.tsv) と完全一致させる（台帳に無い行も、台帳にだけ残った行も赤。上限やベースラインは無い）。動的キーは同じファイルの束縛を TypeScript の記号で辿って解き、解けないものは展開規則の表 `EXPANSION_RULES`（規則ごとに当てる記号の宣言を持つ）で展開する。それでも解けないものは理由つきで台帳に載せる。PR 軽量検査が `--check` と試験 `scripts/test_scope_out_mentions.py` を流す。行を直したら `python3 docs/features/early_release/scripts/scope_out_mentions.py --write` で台帳を再生成する。
- 番人が T9 で「要対応」と報告した、閉鎖中も表示される範囲外の文言 9 件は T12 で直した。開放中（`closureState` が `open`）は従来の文言のまま、閉鎖中・未取得・取得失敗は範囲外の語を含まない閉鎖用の文言に差し替える（管理コンソールの見出しの説明 `adminConsole.{team,organization}.subtitle_closed`・承認待ちカードの説明 `adminConsole.cards.approvals.desc_closed`・サイドバーと機能の表示設定のガイドの項目名 `teamSidebar.item.guide_closed`／`orgSidebar.guide_closed`（サイドバーの項目は `SidebarItem.closedLabelKey`）・初期設定ダイアログの注記 `scopeGuide.setup.note_closed`・機能設定ガイドの制限の項目 `module_settings_guide.restrictions.closedItems.{paid,limit}`）。チームの公開範囲変更の確認ダイアログにある、ファイル共有・サイネージのトークン無効化の注意書きは範囲外だけの説明なので、閉鎖中・未取得・取得失敗では出さない。番人は閉鎖中に描画されるかまでは見ないので、9 行は台帳に残し、理由欄を「開放中だけ使う文言」「閉鎖中・未取得・取得失敗は描画しない」に書き直した。試験は各部品の `*.closure.spec.ts`（`ModuleSettingsGuideContent`・`ScopeSidebarGuide`・`pages/teams/[slug]/admin/index`・`MemberPermissionSetupDialog`）と `TeamDetailInfo.visibility.spec.ts`・`FeatureDisplaySettingsPanel.spec.ts`。
- 実機 E2E（A47R-09a・A47R-15）で見つかった、閉鎖中も表示される範囲外の文言 2 件は T13 で直した（開放中は従来の文言、閉鎖中・未取得・取得失敗は閉鎖用の文言。6 言語）。権限グループ作成ダイアログ（チーム・組織・運営の権限グループ画面が共用する `TeamPermissionGroupFormDialog`）の「メンバー向けのグループ」の注記 `teamAffiliations.group_form.member_group_notice_closed`（既定の権限の例から「ファイル」を外す。表示版の食い違いも閉鎖側）と、サポート閲覧の使い方の「できないこと」`supportAccess.help.limits.body_closed`（「決済の操作」を外す）。試験は `TeamPermissionGroupFormDialog.closure.spec.ts`・`SupportAccessHelpDialog.closure.spec.ts`。
  - **番人の取りこぼし（T13 で是正）**: 前者のキーが凍結台帳に無かったのは、範囲外の語（`WORDS`）の「ファイル」をファイル共有の複合語（ファイル共有・共有ファイル・ファイル管理 など）に限り、単独の「ファイル」を「添付ファイルは範囲内」として採っていなかったため（「スケジュール・ファイル・投稿の管理」のような機能名の列挙を拾えない）。単独の「ファイル」を範囲外の語に足し、範囲内の複合語（添付ファイル・ファイル添付・画像／動画ファイル・ファイルを選択・ファイル名・ファイル形式・ファイルサイズ・ログファイル・関連ファイル・プロファイル）は `WORD_EXCLUSIONS` に置き、語の出現がその内側にあるときだけ数えない（出現の位置で判定し、文字列から先に消さない。除外語に重なる範囲外の複合語「共有ファイルを選択」の「共有ファイル」は消えない。Codex 検分 P2）。複合語に含まれる短い語は複合語の外に現れたときだけ数える（`words_in`）。これで新たに 12 行（531 → 543 行）を拾い、台帳に理由つきで載せた。閉鎖中に範囲内画面で描画されうるのは横断検索の種別名 `globalSearch.types.FILE` で、BE の `SharedFileSearchContributor`（範囲外の filesharing）に閉鎖の判定が無いため「要確認」として残した（BE 側の閉鎖が要る）。サイドバーの項目は閉鎖中に出さず、LP は既存の LP の行と同じ扱い、`scopeGuide.team.qa1Answer` は T5 の `_closed` がある。掲示板の添付・ストレージのファイル数は範囲内の語。再発防止は `test_scope_out_mentions.py` の `WordsInTest` と `test_ファイル単独の言及も拾う_列挙の中の機能名`。
- **T14（横断検索の範囲外の種別）**: T13 の実機で、横断検索の `SharedFileSearchContributor`（範囲外の filesharing）に閉鎖の判定が無く、閉鎖中もファイル共有の結果・件数を返すことが分かった（返せば範囲内の検索画面に「ファイル」のタブ・結果カードが出る）。全 Contributor 9 件を範囲表と照合し、範囲外は FILE（filesharing）だけ（POST＝timeline・MESSAGE＝chat・THREAD＝bulletin・ARTICLE＝cms・USER＝auth・TEAM＝team・ORGANIZATION＝organization・ACTIVITY＝activity は範囲内）。範囲外の印は `search/SearchType#isExtendedScope()` の 1 か所に寄せ、`GlobalSearchQueryService` が要求ごとに表示版 `ExtendedScopeView#current()` を 1 回読んで、閉鎖中は範囲外の種別の Contributor を呼ばず結果・件数・`typeCounts` のキー・サジェストから外す。番人 `SearchTypeExtendedScopeTest` が、本番の全 Contributor の所属パッケージの範囲内外（`scope-in.txt`）と担当種別の印の一致を確かめる（範囲外のパッケージに Contributor を足して印を付け忘れると赤）。FE は種別の一覧を `types/search.ts` に持つため、`useSearchContentTypes`（`EXTENDED_SCOPE_CONTENT_TYPES`）で `closureState` が `open` のときだけ範囲外の種別を出す。検索画面は、要求と開閉から「今ほしい検索の鍵」（検索語・実効の種別・ページ）を導く。表示は、その鍵の結果のときだけ出す。URL・開閉・「戻る」・失敗後の遷移は、鍵の変化を見る 1 本の監視で扱う。URL の `type=FILE` は閉鎖状態では書き換えない。URL へは応答の到着時点で最新の要求を書き戻す。語の検証と種別の指定は分けて持つ（q 無しの `?type=FILE` からの送信も FILE。検証を通らない候補は出さない）。利用者の操作（送信・タブ・候補選択・ページ送り）は、表示中の結果をそのまま使う場合も含めて、その場で URL を最新の要求へ同期する。最小文字数はコードポイントで数える（BE と同じ）。`GET /api/v1/search` を表示版の対象（応答ヘッダだけ）に加え、FE は検索を始めたときの開閉と食い違う応答を捨てて `syncClosure` で公開フラグを取り直し、検索し直す（取り直しても食い違えば 1 回で打ち切って失敗を知らせる。サジェストは範囲内の種別しか返さないので対象外）。状態と遷移の総当たりは `tests/unit/pages/search/state-machine.spec.ts`、表示版の食い違いの全組み合わせは `tests/unit/pages/search/view-sync.spec.ts`。試験は `GlobalSearchFileVisibilityIT` の `ExtendedScopeClosure`／`ExtendedScopeOpen`（表示版ヘッダを含む）と `tests/unit/pages/search/closure.spec.ts`。
- **T15（容量の表示と札立て。マスター裁可 2026-12-30「どちらも閉鎖中は隠す」）**: アリシゼーションで、閉鎖中も容量（ストレージ）の表示が 2 か所と、範囲外の募集の言葉「札立て」が 1 か所残っていると分かった。容量は範囲内のチャット・掲示板・ギャラリーなども使うが、ダッシュボードの容量カード（Q3・T5）と同じく閉鎖中は隠す。閉鎖中・未取得・取得失敗（ご利用ガイドは表示版の食い違いを含む）は次のとおり。開放中は従来どおり。
  - **ご利用ガイド**（`/teams/{slug}/guide`・`/organizations/{slug}/guide` の `ScopeGuideContent`）: 「ストレージの上限は？」の問いと「使用量を確認」の導線を描かず、使用量 API（`GET /api/v1/me/storage/usage`）を呼ばない。組織の Q&A「チームとストレージ容量は共通ですか？」も出さない。「選択式の機能はいくつ使えますか？」は残し、節の見出しは容量に触れない `scopeGuide.limitsTitle_closed`（「使える機能の数」）、チームの Q&A は `scopeGuide.team.qa3Answer_closed` から容量枠を外した。容量の取得は開放側の案内を出せるようになってから行い（未取得→開放の確定で 1 回）、閉鎖側になったら取得済みの値と応答待ちを捨てる。引かれなくなった `storageUsage_closed`・`storageDynamic_closed` は 6 言語から消した。
  - **設定の「ストレージ」画面**（`/settings/storage`）: `scripts/page_route_rules.py` の人手判定で範囲外ルートにした（閉鎖中は直打ちで閉鎖の表示）。設定一覧の入口は既存の `filterAvailable` で出ない。ダッシュボードの容量カードの「詳細」リンク・警告ダイアログの「ストレージを確認」・個人のカードの遷移も閉鎖表の判定（`GuardedLink`・`isRouteAvailable`）を通した（カードは閉鎖中は描かないので見た目は変わらない）。使用量 API はダッシュボードとガイドが閉鎖中は呼ばない形で範囲内に残り、`scope-in-screen-apis.tsv` の範囲内画面数が 4 → 3 になった。
  - **チーム基本情報の所在地の注記**: 「地域検索や札立ての初期値に使われます」を、閉鎖中は `team.regionCode.help_closed`（地域検索だけに触れる。6 言語）にした。
  - **番人の取りこぼし（T15 で是正）**: 範囲外の語（`WORDS`）に募集の呼び名「札立て」が無く、`team.regionCode.help` を拾えなかった。「札立て」を足し、新たに拾った 1 行を「開放中だけ使う文言」として凍結台帳に載せた。ストレージ画面が範囲外になって届かなくなった `settings.storage.file_count` と、ガイドの容量の動的キー 2 行は台帳から消えた（553 → 551 行。1 行増・3 行減）。
  - 試験はモック巡回 `frontend/tests/e2e/early-release-closed-links-patrol.spec.ts`（ご利用ガイドの容量の問いと使用量 API・`/settings/storage` の直打ち。開放・閉鎖・取得失敗・「BE は開放・FE は失敗」）と、`ScopeGuideContent.closure.spec.ts`・`DashboardStorageSummary.spec.ts`・`TeamDetailInfo.closure.spec.ts`・`pages/settings/index.spec.ts`・`tests/unit/i18n/scope-guide-closed-wording.spec.ts`・`scripts/test_page_inventory.py`・`scripts/test_scope_out_mentions.py`。
- 実機 E2E は [`CMP-261217-2355-real.md`](../../evidence/CMP-261217-2355-real.md)（#6823。23 件緑）、アリシゼーションは [`CMP-261217-2355-exploratory.md`](../../evidence/CMP-261217-2355-exploratory.md)（確定不備 2 件は T15 で是正し、T15 の実機確認は全ロール・閉鎖／開放で合格）。T14・実機 E2E の Codex 検分は 5 回、T9 は 11 回で打ち切り、最後の直しは未検分（real の「検分の打ち切り」）。
- Cloudflare が応答ヘッダ `X-Extended-Scope-View` を転送することは、本番が未構築のため未確認。

## 機械抽出について

- 数値は [`inventory.md`](inventory.md) の「抽出規則」の手順で得た。手作業の列挙は含まない。
- 抽出スクリプトは [`scripts/extract_inventory.py`](scripts/extract_inventory.py)（標準ライブラリのみ）。範囲を変えるときは [`scope-in.txt`](scope-in.txt) を直して再生成する。
- 範囲外 Controller への閉鎖キーの一括付与は [`scripts/apply_closure_annotation.py`](scripts/apply_closure_annotation.py)（冪等。`--check` で付与漏れの列挙だけ）。付与漏れは番人 `EarlyReleaseClosureGuardTest` が CI で検出する。
- 注釈の検出は行頭一致で行う。Javadoc の記述は対象外。
- FE 全ページの棚卸しは [`scripts/page_inventory.py`](scripts/page_inventory.py)（`--write` で正本 2 ファイルを再生成、`--check` で一致検査、`--report` でページ単位の根拠）。機械判定はページが呼ぶ API の BE パッケージ、人手判定（裁可・用途）は [`scripts/page_route_rules.py`](scripts/page_route_rules.py) に理由つきで置く。ページを足した・消したら再生成する。全ページがちょうど一方に属すること・範囲外パターンが範囲内パターンの前置きにならないことは `scripts/test_page_inventory.py`（PR 軽量検査）が検出する。
- **範囲外ルートの FE 定数（陣 A4-1 T2）**: `page_inventory.py --write` は正本 2 ファイルに加え、`scope-out-routes.txt` の閉鎖対象パターン（具体値の閉鎖を含む。`#?` の要判断行は除く）を [`frontend/app/constants/extendedScopeRoutes.generated.ts`](../../../frontend/app/constants/extendedScopeRoutes.generated.ts)（`export const EXTENDED_SCOPE_CLOSED_ROUTES = [...] as const`）へ出力する。自動生成・手書き禁止で、再生成は `python3 docs/features/early_release/scripts/page_inventory.py --write`（`--check` で一致検査）。`**` が混ざる・0 件のときは生成失敗。生成 TS と正本の完全一致は `scripts/test_page_inventory.py`（PR 軽量検査）が、閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` を「route 束縛あり」と認める条件（閉鎖表が空でなく正本と一致し `**` を含まない）は BE の番人 `FeatureGateRouteMapGuardTest` が検査する（閉鎖表が壊れると閉鎖キーの束縛漏れ (ii)・不一致 (viii) で赤。`feature-inventory.yaml` の `route_binding_exclusions` から閉鎖キーの除外行は削除済みで、残すと陳腐化 (v) で赤）。閉鎖表は `GATE_ROUTE_MAP` には混ぜない（機能別キーとは別表で AND 評価する）。FE の判定・表示は A4-1 T4（上の「A4-1」節）。
- **翻訳管理の範囲外化（陣 A4-7 T6。CMP-261217-2355）**: 翻訳管理は不要というマスター裁可（2026-12-18）により、組織の翻訳管理画面 `/organizations/*/translations` を人手判定で範囲外にした。閉鎖中は URL の直打ちで閉鎖の表示になり（閉鎖状態の取得に失敗したときは取得失敗のエラー画面）、閉鎖中・未取得・取得失敗はサイドバーの入口も出ない（開放中は従来どおり、機能別キー `FEATURE_TRANSLATION_SEARCH_ENABLED` の判定も受ける）。入口のコードは変えていない。画面しか呼ばない翻訳 API 4 本は `scope-in-screen-apis.tsv` から消えた。BE の `translation` パッケージと API は範囲内のまま変えていない（`SupportedLocalesController` が依存する）。機能そのものの撤去は別の課題とする。試験は `scripts/test_page_inventory.py` と `frontend/tests/unit/components/scope-admin-closed-links.spec.ts`。
- **範囲外の言及の番人の構文解析の依存（陣 A4-7 T9）**: 番人 [`scripts/scope_out_mentions.py`](scripts/scope_out_mentions.py)（凍結台帳 [`scope-out-mentions.tsv`](scope-out-mentions.tsv)。台帳の扱いは「A4-7」節の「試験と未実施」）は、FE の `.vue` / `.ts` を [`scripts/ast/extract.mjs`](scripts/ast/extract.mjs) で構文解析する（TypeScript のコンパイラ API と `@vue/compiler-sfc`。束縛とスコープは TypeScript の記号で取り、文字列はパーサーが復号した値を使う。手書きの字句解析はしない）。依存は番人専用の [`scripts/ast/package.json`](scripts/ast/package.json) と lockfile に置き、版は `frontend/package-lock.json` と同じに固定する（今は `typescript@5.9.3`・`@vue/compiler-sfc@3.5.43`。依存はこの 2 つと推移的依存だけ）。手元でも CI と同じく `npm ci --ignore-scripts --no-audit --no-fund --prefix docs/features/early_release/scripts/ast` で入れてから番人を走らせる。PR 軽量検査は、この `npm ci`（lockfile と食い違えば赤）・版の検査 [`scripts/ast/check_versions.mjs`](scripts/ast/check_versions.mjs)（frontend の lockfile と食い違えば赤）・`npm audit --audit-level=high`（門番。例外なし）を番人の前に走らせる。**更新の手順**: frontend の `typescript`・`@vue/compiler-sfc` を上げたら、同じ PR で `scripts/ast/package.json` の版を同じ値にし、`npm install --ignore-scripts --no-audit --no-fund --prefix docs/features/early_release/scripts/ast` で lockfile を作り直し、`--check` で台帳の差を確かめる。Dependabot は `/docs/features/early_release/scripts/ast` も見るが、frontend と揃わない更新は版の検査で赤になるので、frontend 側の更新と揃えて取り込む（`docs/security/04_dependency_and_supply_chain.md` §3・§4）。
- 範囲外の `SKIP_WHEN_DISABLED` への閉鎖キーの一括追記は [`scripts/apply_background_closure_key.py`](scripts/apply_background_closure_key.py)（冪等。`--check` で追記漏れの列挙だけ）。範囲外 `@Scheduled` の閉鎖・keep-running 一覧・STOMP 宛先表の整合は番人 `EarlyReleaseBackgroundClosureGuardTest` が CI で検出する。
