# 基本機能の先行リリース戦役（CMP-261201-2347）

- 台帳: [`docs/task-list/2026-12.md`](../../task-list/2026-12.md) の `CMP-261201-2347`（状態 `P2 実装中`）
- 依存: `CMP-260826-2129`（本番構築）。**本番構築は保留のまま**であり、本戦役では本番へ触れない。
- 完了条件: 下表の陣がすべて完了すること。
- 範囲の機械抽出結果: [`inventory.md`](inventory.md)（再生成: `python3 docs/features/early_release/scripts/extract_inventory.py > docs/features/early_release/inventory.md`）

## 目的

範囲内の基本機能だけを先行リリースできる状態にする。そのために、範囲外機能を API・バックグラウンド・イベント・画面の各層で閉鎖し、範囲内から範囲外への依存を切り離し、閉鎖の妨げになる課題を消化し、migration を集約する。

## 範囲（マスター裁可 2026-12-01、補正 2026-12-01）

### 範囲内パッケージ

`backend/src/main/java/com/mannschaft/app/` 配下。

| 区分 | パッケージ |
|---|---|
| 範囲内（当初 48 + 補正で 3） | `auth` `user` `profile` `organization` `team` `member` `memberinfo` `role` `membership` `joinrequest` `notification` `mention` `dashboard` `social` `bulletin` `timeline` `schedule` `todo` `quickmemo` `actionmemo` `chat` `gallery` `circulation` `cms` `survey` `proxyvote` `activity` `effortrecord` `search` `safetycheck` `contact` `weather` `common` `config` `files` `websocket` `gdpr` `moduleevent` `template` `admin` `navsettings` `appearance` `digest` `inbox` `errorreport` `cspreport` `visibility` `translation`、補正で追加 `publicview` `landing` `postal` |
| 範囲内（Controller 単位） | `matching` のうち `controller/MasterDataController.java`（都道府県マスタ API `/api/v1/master/prefectures` のみ）。`matching` の他の Controller は範囲外。 |
| 範囲内（要確認） | `i18n`: 直下に存在しない（`common/i18n` が実体）。範囲内として扱い、扱いは A3 で確定する。 |

### 範囲外パッケージ

上記以外の全パッケージ。境界上の `event`、`corkboard`、`moderation`、`committee`、`incident`、`webhook`、`payment`、`line` なども範囲外とする。

件数: 71 パッケージ。内訳と機械抽出の数値は [`inventory.md`](inventory.md) を参照。

## 決定事項

1. **閉鎖の方法**: 範囲外 Controller にクラス単位で `@RequireFeature` を付与し、番人テストで付与漏れを検出する。閉鎖中の応答は **403**。
2. **決済無効時の扱い**: 決済が無効な間、有料設定のコンテンツは無料扱いにする。
3. **本番構築**（`CMP-260826-2129`）は保留のまま。
4. **FE の構成**: ハイブリッド（公開ページは SSR、ログイン後は SPA）を維持する。
5. **migration**: 旧 V ファイルは残し、Flyway の baseline migration（B プレフィックス）としてベースライン1本を追加する方式（マージ凍結・開発 DB 作り直しは不要の見込み）。実施は別陣（PR #5066）。
6. **補正 1（範囲内へ移す）**: `publicview`（`/api/v1/public/teams/*`、`/api/v1/public/organizations/*` 系、`/sitemap.xml`、`/robots.txt`）、`landing`（`/api/v1/public/stats`）、`postal`（`/api/v1/postal-code/*`）、`matching` の都道府県マスタ API（`MasterDataController` のみ）。
7. **補正 2（範囲外のまま閉じる）**: `payment` の `/api/v1/webhooks/stripe`、`line` の `/api/v1/line/webhook/*`、`webhook` の `/incoming/*`（決済・LINE を使わないため）。
8. **補正 3（CMP-261126-2258 の裁可、docs/master-confirmations.md の MC-261201-1917）**: 論点1〜3とも (a)。下書きを見られるのは作成者と管理権限者（アンケートは MANAGE_SURVEYS を持つ DEPUTY_ADMIN 以上、回覧板は DEPUTY_ADMIN 以上）。それ以外の非著者・他テナントには不在と同じ **404**。下書き中のスレッドは残して隠す。出力系まで一括で扱う。
9. **年齢判定（CMP-261122-2356）**: メール確認時の未成年判定は、利用者ごとのタイムゾーン（users.timezone）で行う。
10. **CMP-261123-2129**（管理 API が権限なしで 400）は FE の呼び出し不備のため、CMP-261121-2127（管理画面の入口ガード、PR #5091）にまとめる。

## 陣の一覧

| 陣 | 内容 | 状態 |
|---|---|---|
| A0 | 起票と索敵: 台帳起票、範囲の正本化（本 README と `inventory.md`、抽出スクリプト） | 本 PR で完了 |
| A1 | API 閉鎖: 範囲外 Controller へのクラス単位 `@RequireFeature` 付与と番人テスト（403） | 未着手 |
| A2 | バックグラウンド・STOMP 停止: 範囲外の `@Scheduled`（99 件）と WebSocket 配信の停止 | 未着手 |
| A3 | 範囲内→範囲外の依存の切り離し（下記「残る懸念」を含む） | 未着手 |
| A4 | FE 閉鎖: 範囲外ページ（`inventory.md` の (e)）の閉鎖と導線の確認 | 未着手 |
| B1〜B5 | 阻害課題の消化（5 陣。内容は A0 の索敵結果に基づき別途確定） | 実装中 |
| 集約陣 | migration のベースライン（B プレフィックス）追加 | 実装中（PR #5066） |
| C | 本番構築（`CMP-260826-2129`） | **保留** |

## 残る懸念（A3 で扱う）

- 範囲外に残る公開パス: `payment` / `line` / `webhook` の受信口（補正 2）。閉鎖すると外部サービスの処理が失敗するため、閉鎖の仕方（署名検証を残すか、受信口だけ別扱いにするか）を A1 の前に決める。
- 範囲外に残る公開 GET: `faq`（`/api/v1/public/teams/*/faqs`、`/api/v1/public/organizations/*/faqs`）、`market`（`/api/v1/public/market/*`）、`tournament` の公開 API、`billing` の `/api/v1/public/billing/plans` と `/billing/*` の戻り先、`advertising` の広告クリック・配信。範囲内の公開ページから呼ばれていないかを A3 で確認する。
- 照合できなかった permitAll パス 6 件（`/swagger-ui/**`、`/swagger-ui.html`、`/v3/api-docs/**`、`/sitemap-*.xml`、`/api/v1/webhooks/stripe/*`、`/ws/**`）。範囲の内外を A3 で確定する。
- `i18n` は直下に存在しない。範囲定義の表記を A3 で確定する。
- `matching` の都道府県マスタ API（補正 1）は、`matching` パッケージ内で他の機能と依存関係があり得る。切り離しの影響を A3 で確認する。

## 機械抽出について

- 数値は [`inventory.md`](inventory.md) の「抽出規則」の手順で得た。手作業の列挙は含まない。
- 抽出スクリプトは [`scripts/extract_inventory.py`](scripts/extract_inventory.py)（標準ライブラリのみ）。範囲を変えるときは同スクリプトの `SCOPE_*` 定数を直して再生成する。
- 注釈の検出は行頭一致で行う。Javadoc の記述は対象外。
