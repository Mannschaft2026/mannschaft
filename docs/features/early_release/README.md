# 基本機能の先行リリース戦役（CMP-261201-2347）

- 台帳: [`docs/task-list/2026-12.md`](../../task-list/2026-12.md) の `CMP-261201-2347`（状態 `P2 実装中`）
- 依存: `CMP-260826-2129`（本番構築）。**本番構築は保留のまま**であり、本戦役では本番へ触れない。
- 完了条件: 下表の陣がすべて完了すること。
- 範囲の機械抽出結果: [`inventory.md`](inventory.md)

## 目的

範囲内の基本機能だけを先行リリースできる状態にする。そのために、範囲外機能を API・バックグラウンド・イベント・画面の各層で閉鎖し、範囲内から範囲外への依存を切り離し、閉鎖の妨げになる課題を消化し、migration を集約する。

## 範囲（マスター裁可 2026-12-01）

### 範囲内パッケージ

`backend/src/main/java/com/mannschaft/app/` 配下。

| 区分 | パッケージ |
|---|---|
| 範囲内（実在 48） | `auth` `user` `profile` `organization` `team` `member` `memberinfo` `role` `membership` `joinrequest` `notification` `mention` `dashboard` `social` `bulletin` `timeline` `schedule` `todo` `quickmemo` `actionmemo` `chat` `gallery` `circulation` `cms` `survey` `proxyvote` `activity` `effortrecord` `search` `safetycheck` `contact` `weather` `common` `config` `files` `websocket` `gdpr` `moduleevent` `template` `admin` `navsettings` `appearance` `digest` `inbox` `errorreport` `cspreport` `visibility` `translation` |
| 範囲内（要確認） | `i18n`: 直下に存在しない（`common/i18n` が実体）。範囲内として扱い、扱いは A3 で確定する。 |

### 範囲外パッケージ

上記以外の全パッケージ。境界上の `event`、`corkboard`、`moderation`、`committee`、`incident`、`webhook` なども既定で範囲外とする。

件数: 74 パッケージ。内訳と機械抽出の数値は [`inventory.md`](inventory.md) を参照。

## 決定事項

1. **閉鎖の方法**: 範囲外 Controller にクラス単位で `@RequireFeature` を付与し、番人テストで付与漏れを検出する。閉鎖中の応答は **403**。
2. **決済無効時の扱い**: 決済が無効な間、有料設定のコンテンツは無料扱いにする。
3. **本番構築**（`CMP-260826-2129`）は保留のまま。
4. **FE の構成**: ハイブリッド（公開ページは SSR、ログイン後は SPA）を維持する。
5. **migration**: 戦役内の migration は集約する（別陣で実施）。

## 陣の一覧

| 陣 | 内容 | 状態 |
|---|---|---|
| A0 | 起票と索敵: 台帳起票、範囲の正本化（本 README と `inventory.md`） | 本 PR で完了 |
| A1 | API 閉鎖: 範囲外 Controller へのクラス単位 `@RequireFeature` 付与と番人テスト（403） | 未着手 |
| A2 | バックグラウンド・STOMP 停止: 範囲外の `@Scheduled`（99 件）と WebSocket 配信の停止 | 未着手 |
| A3 | 範囲内→範囲外の依存の切り離し: 範囲内コードが範囲外を呼ぶ箇所の解消（下記「懸念」を含む） | 未着手 |
| A4 | FE 閉鎖: 範囲外ページ（`inventory.md` の (e)）の閉鎖と導線の確認 | 未着手 |
| B1〜B5 | 阻害課題の消化（5 陣。内容は A0 の索敵結果に基づき別途確定） | 未着手 |
| 集約陣 | migration の集約 | 未着手 |
| C | 本番構築（`CMP-260826-2129`） | **保留** |

## 懸念（A0 の索敵で見つけたもの）

機械抽出の結果、範囲外パッケージに属する `permitAll` の公開パスのうち、**範囲内の公開機能が依存していると思われるもの**がある。これを閉鎖すると範囲内の機能が落ちるため、A1 の前に A3 で扱いを決める必要がある。

- `publicview`（範囲外）の `/api/v1/public/teams/*`、`/api/v1/public/organizations/*` 系、`/sitemap.xml`、`/robots.txt`。公開 SSR（ハイブリッドの公開側）の基盤に当たる可能性が高い。
- `matching`（範囲外）の `/api/v1/master/prefectures`。登録系の都道府県マスタに当たる可能性がある。
- `postal`（範囲外）の `/api/v1/postal-code/policies`。
- `landing`（範囲外）の `/api/v1/public/stats`。トップページの統計に当たる可能性がある。
- `payment`（範囲外）の `/api/v1/webhooks/stripe`、`line`（範囲外）の `/api/v1/line/webhook/*`、`webhook`（範囲外）の `/incoming/*`。外部からの受信口で、閉鎖すると外部サービスの処理が失敗する。
- `analytics`（範囲外）の `/api/v1/page-views`。

照合できなかった `permitAll` パスが 6 件ある（`inventory.md` の (d) 参照）。

## 機械抽出について

- 数値は [`inventory.md`](inventory.md) の「抽出規則」の手順で得た。手作業の列挙は含まない。
- 抽出のための使い捨てスクリプトは本 PR に含めていない（コード変更を含めないため）。再現が必要になれば、同じ規則で作り直すこと。
- 注釈の検出は行頭一致で行う。Javadoc の記述は対象外。
