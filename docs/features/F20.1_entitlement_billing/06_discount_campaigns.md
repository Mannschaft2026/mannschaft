# 割引キャンペーン設計

> **ステータス**: 🟢 設計完了。#6090。現行ベース `f42afef7`。独立精査2パスと実機E2E耐性の検分を実施。隔離Stripeでの実装前ゲート、実装、実機試験は未実施。

## 方針

運営は施策ごとに購入可能な有償 ADDON / PLAN の実商品識別子、受付期間、割引率、適用方法を設定する。受付は `[開始, 終了)`、UTC 保存・JST 表示。割引率は整数 1〜10000 bps。会計の4月20%、予約の7月10%などを同じ仕組みで表す。税抜1,000円の満月ならそれぞれ800円・900円（税・端数は既存課金契約に従う）。併用なし。

対象は新規契約のみ。同 scope×商品で過去または現在に支払確定済み契約がある場合、無料期間、契約切替、再契約は対象外。使用者と契約 scope を区別し、購入者の所属だけで判定しない。既存契約の割引率や計算は変更しない。施策ごとに初回請求のみか指定月数を選ぶ。初回は最初の新規発行請求1件。固定月数は適用開始から Stripe の暦 N か月内の対象請求であり N 回の請求を保証しない。日割りも対象。既に適用した条件は施策停止後も継続する。

F10.1 の管理 CRUD / usages を入口とし、F20.1 を金額の正本とする。現行の見積は日割り初回と次回満額を別表示し、Checkout は継続課金の Price を受け取る。本設計では後述の Stripe Coupon を Checkout に渡し、実装着手前に既存の日割り・税を含めて三者の金額一致を確認する。

## データ・API契約

概念テーブルは `campaign`（id、状態 DRAFT/PUBLISHED/STOPPED、現 revision、version、作成更新者・時刻）、`campaign_revision`（campaign ID、版、対象商品・scope 種別、受付開始終了、bps、初回／月数、公開時刻）、`campaign_claim`（revision、owner scope 種別・ID、商品、quote/contract/invoice ID、スナップショット、予約期限、RESERVED/APPLIED/RELEASED、照合 PENDING/MATCHED/REVIEW、操作キー）。公開版は不変。開始 < 終了、bps 範囲、月数正値、必須列、施策内 revision 一意を制約する。claim 再試行は一意な操作キーで冪等にし、同一券は異なる適格 scope で利用可能。同 scope×商品と請求履歴の競合を原子的に防ぐ。施策・状態・受付期間、scope×商品、期限切れ予約、invoice/event ID、usages の campaign×時刻×ID に索引を設計する。利用上限を設ける場合は同じ DB 行の原子的更新で予約数を管理する。返金による自動復活はしない（初版設計判断）。公開・停止と予約も同じ行で直列化する。

| API | 必須 request | response・認可 |
|---|---|---|
| POST `/api/v1/system-admin/discount-campaigns` | 商品 `(productKind, productKey)` 配列、scope種別、開始終了日時、bps、適用方法と月数（選択時） | ID・DRAFT・version。SYSTEM_ADMIN |
| PUT `.../{id}` | 条件と期待 version | 更新版。SYSTEM_ADMIN、公開済みは新 revision |
| POST `.../{id}/publish` / `.../stop` | 期待 version、冪等キー | 状態・revision。SYSTEM_ADMIN |
| GET `...` / `.../{id}/usages` | ID（usages） | カーソル付き一覧。SYSTEM_ADMIN、監査対象 |
| POST `/api/v1/me/billing/quotes` | 既存の有償商品・購入 scope、`Idempotency-Key` ヘッダー | 通常額・割引・税・初回／次回額、条件 revision、期限。既存 BillingAccessGuard |
| POST `/api/v1/me/billing/checkout-sessions` | quote ID（本文）、`Idempotency-Key` ヘッダー | Checkout URL・状態。既存 BillingAccessGuard |

購入認可後に owner scope ID・商品・quote・contract・invoice を照合し、別 scope の usages を漏らさない。見積には条件と金額の不変スナップショットを保存する。予約時点で受付期間を判定し、Checkout 前に再検証する。既存認可エラーを維持し、新規エラーの予約番号はマージ時に再確認する。

## 決済と復旧

有効 Checkout の予約を決済結果の照合前に解放しない。Stripe 成功後の通信断は結果を照合するまで保持し、期限切れ解放後に支払済み通知が届いた場合は REVIEW に移す。支払い済みの金額等が不一致なら権利発行を保留し、支払済みの事実と運営照合状態を別に記録、再課金せず復旧する。`invoice.paid` は subscription・商品・scope・税・通貨・金額・revision を照合し、既存フローの権利確定点を維持。イベント重複・順不同・再送は冪等に扱う。運営操作、予約・解放、照合、手動復旧の主体・時刻・前後状態・相関IDを監査する。

## 移行・画面・性能

Flyway は既存最大番号と規約を確認して追加、旧契約・既存請求・未割引 quote を互換維持する。展開時は機能を閉じたままスキーマ追加し、旧経路と共存して検証後に開放する。ロールバックは新規受付を停止し、予約・外部請求を照合してからアプリを戻す。確定済み請求・監査は削除しない。DB の破壊的巻戻しは別手順とする。

運営画面で条件・公開／停止・利用状況・照合待ちを表示し、利用者の見積と決済後の契約・請求明細に対象、通常額、割引、税、次回額を一貫表示する。例: `discountCampaign.acceptancePeriod`、`discountCampaign.rate`、`discountCampaign.reconciliationPending`、`billing.quote.discount.initial`、`billing.quote.discount.next`。6言語とキーボード操作に対応する。

usages 1,000万件を全件読み込まず索引付きカーソルで取得する。集計の再構築・監視・保持期間と整合性を設計し、実データ相当件数で実行計画、応答時間、競合を測定する。許容遅延と数値基準は実装前に定める。

## 受け入れ条件

1. 商品・scope・新規条件、受付開始・終了境界、1/10000 bps、併用なし、過去支払・無料期間・切替・再契約を検証する。同券の異なる適格 scope での利用と同一 claim 再試行の非二重消費を確認する。
2. 初回1請求と暦 N か月、日割り、100%の0円請求、停止後の既適用継続を検証する。既存プラン変更の日割りと混同しない。税・端数と返金の扱いを請求と突き合わせる。
3. 同時予約・上限・停止競合、期限切れ、通信断、遅延支払、Webhook 重複・順不同、不一致と再送を試し、再課金・二重消費なしに照合・復旧できる。
4. 管理公開→見積→Checkout→invoice.paid→権利・明細を campaign revision / quote / contract / invoice の識別子と金額で追跡する。施策なしの基準も同様に検証。権限あり／なし、他テナント、直接 URL、UI の空・失敗を実アプリ・DB・Chromium で確認する。Stripe は専用テスト環境で別途承認の上で検証し、前述の実装前ゲートを満たす。

既存の新規 Checkout の price hold・税・不整合時の照合境界と共存する。別 PR の課金フロー修正を本施策の見積に含めず、最新 main の契約と差分を実装前に照合する。

## 共有コードと契約の具体化

公開 revision ごとに共有コードを1個発行する。サーバーの標準ライブラリの暗号学的乱数で十分な長さの値を生成し、一意制約で衝突を検出して再生成する。運営のみ発行時に全値を表示・コピーでき、通常の照会・usages・ログ・監査ではマスクする。保存は照合用の安全な値を保持し、生コードをログに残さない。停止すると新規使用を拒否し、既適用条件は継続する。コードは revision と1対1で、再発行履歴は別 revision で保持する。

利用者の申込には任意 `couponCode: string | null` を追加する。空・未指定は既存の無割引経路。入力時は資格・受付・停止・期限を明示的に確認する。対象外・失効なら理由を返し、勝手に通常価格へフォールバックしない。利用者がコードを解除して再見積する。コードを入力した quote の有効期限切れや条件変更も再見積を求める。

### DTO と永続化

- 運営 create/update: `name: string`、`products: { productKind: PLAN | ADDON, productKey: string }[]`、`scopeKinds: string[]`、`startsAt: ISO-8601 UTC string`、`endsAt: ISO-8601 UTC string`、`discountBps: integer`、`duration: FIRST_INVOICE | MONTHS`、`months: integer | null`（MONTHS なら正数必須）、`usageLimit: integer | null`。update は `expectedVersion: integer` 必須。応答は `id: string`、`status`、`version: integer`、`revision: integer | null`。
- publish は `expectedVersion: integer` と `idempotencyKey: string` 必須、応答は revision と発行時のみの `couponCode: string`。通常 GET・usages は `maskedCode: string` のみ。stop は version と冪等キー必須。
- quote は既存の商品・scope DTO と任意 `couponCode: string | null`。応答は `quoteId: string`、`expiresAt: ISO-8601 string`、`campaignRevision: string | null`、初回・次回の通常額、割引額、税、合計を通貨付き整数最小単位で返す。checkout は本文 `quoteId: string` のみとし `Idempotency-Key` ヘッダー必須、応答は session ID・URL・状態。users の確認画面は quote と契約・invoice の照合済み明細を用い、コード原文を返さない。
- `campaign` は UUID 主キー、状態 enum、整数 version、UTC 時刻・操作者。`campaign_revision` は UUID、campaign ID・正整数版の複合一意、商品・scope、UTC 受付、整数 bps、duration enum・月数と公開日時。公開後不変。`campaign_code` は revision ID 一意、照合用値一意、マスク、発行・停止日時。`claim` は UUID、revision、owner scope 種別と ID、商品、quote ID 一意、contract/invoice 参照、金額スナップショット、予約状態と照合状態、期限、冪等キーと時刻。DB 制約で bps・日時・月数の組合せを検証し、公開停止と予約を同じ campaign 行で直列化する。既存契約の対象外判定は永続的な支払確定履歴を参照する。

候補エラーのコード名は `CAMPAIGN_INVALID_INPUT`、`CAMPAIGN_FORBIDDEN`、`CAMPAIGN_INELIGIBLE`、`CAMPAIGN_EXPIRED`、`CAMPAIGN_CONFLICT`、`CAMPAIGN_RECONCILIATION_PENDING`、`CAMPAIGN_PROVIDER_UNAVAILABLE` とし、既存コード・予約済み番号をマージ時に照合して採番する: 無効入力 400 WARN、認証なし 401 INFO、権限なし 403 WARN、対象外・無効コード 422 INFO、受付終了・停止・失効済み quote 409 INFO、version / 予約競合 409 WARN、請求照合保留 409 WARN、Stripe 利用不能 503 ERROR。詳細は他 scope の存在を漏らさない。運営は発行・停止・マスク済み状況を扱い、対象 scope の課金権限保持者は見積・申込、一般メンバー・別 scope・匿名は各既存境界で拒否する。

現行 Stripe の見積・Checkout・実 invoice の三者一致を立証できない場合、割引 Checkout は閉じる。対応できない条件の施策は公開を拒否し、無割引経路を誤って変更しない。実環境の確認ゲートを満たすまで実装可能と見なさない。

## 隔離 Stripe テストの必須ゲート

実装着手前に、現行 Acacia / SDK の専用隔離テスト環境で、初回・暦 N か月・月末日割り・端数・税・100%割引の0円を検証する。合格条件は、quote・Checkout 表示・確定 invoice の同一通貨最小単位の合計と、該当明細・割引・税が完全一致し、期間終了後の次請求が通常額になること。確認不能も不合格とし、Stripe で表現できない値・条件の施策は公開と割引 Checkout を拒否する。これは予定されたゲートであり、実行済みではない。

0円 invoice が Stripe 上 paid の場合も、資格消費・claim・権利をそれぞれ1回分だけ確定する。イベント欠落は外部状態を照合して復旧する。同じ所有者でも異なる適格 scope が同じ商品・同じコードを使う場合、それぞれ別の権利と invoice に正しく対応することを確認する。

受付期間内に DB 予約し、Checkout の有効期間内に完了が確定した取引に限り、受付終了後に届いた支払通知でもその予約を照合する。Checkout 有効期限を越えた確定や、解放済み予約への遅延入金は REVIEW とし、自動で権利を付与せず再課金もしない。時刻・Stripe の状態と内部予約の対応を監査可能にする。

割引経路も既存 `requireScopeSaleAllowed` を必ず通し、scope price hold 中の販売を拒否する。現行の RETIRED band 検査は `discountAmount == 0` の行を対象とするため、割引後 invoice の一致確認の代用にはできない。基準 Price drift の既存照合・解除と、本施策の割引条件・invoice の照合は分け、それぞれの解除条件を満たすまで販売・権利確定を進めない。


## 公開応答と複数請求の確定契約

公開の初回応答が失われた場合、同じ冪等キーの再送は公開済み状態とマスクコードだけを返し、新コードを発行しない。原文を初回応答で確認できなかった運営者は既存 revision を停止し、同条件を複製した新 revision を明示的に作成・公開して新コードを取得する。停止した旧コードは新規受付を拒否し、既適用条件は継続する。コードは revision と1対1、発行・停止と複製元は別 revision の履歴として監査する。

claim は条件スナップショットと初回 invoice・確定状態を保持する。複数請求は別の `campaign_claim_invoice` 行で管理し、claim ID、provider invoice ID・line ID、対象期間、base price revision、通貨、税、割引、額、照合状態を保持する。provider invoice / line の組合せを一意とし、順不同や再送で同じ明細を二重保存しない。月数終了後の次請求も通常額として照合する。商品変更・解約時に割引を別商品へ移管せず、元の対象明細だけを対象とする。

追加 AC: 公開応答喪失後の同キー再送で原文・新コードが返らず、停止・複製・新公開で新コードだけが新規受付可能となり旧適用が継続する。複数 invoice の順不同・重複配信で明細が一意に保持され、対象期間と基準価格・金額が一致し、期間終了後の次回は通常額となる。商品変更・解約で割引が他商品へ移管されない。


## 決済方式と既存課金基盤との統合

アプリ管理の共有コードを承認した後だけ、Stripe Coupon の `once` または `repeating`（指定月数）を Checkout の `discounts` に1件渡す方式を採用する。Price 自体は既存 ACTIVE 価格を使う。課金サイクル・日割り・額は既存 F20.1 の規則を保ち、同条件の Stripe 請求プレビューを経由して quote と一致を検証する。Acacia / SDK での API 互換性と実際の受理・一致は実装・リリース前ゲートであり、実証できないモード・商品は公開／割引 Checkout を閉じる。SDK は更新しない。根拠: [Stripe Coupon](https://docs.stripe.com/api/coupons/create)、[Checkout Session 作成](https://docs.stripe.com/api/checkout/sessions/create)、[Stripe 請求プレビュー](https://docs.stripe.com/api/invoices/create_preview)、[既存課金センター](05_billing_center.md)。

商品は有償 `(productKind=PLAN|ADDON, productKey)` の複合キーとし、quote と checkout はともに `Idempotency-Key` ヘッダー必須、checkout 本文は既存どおり `quoteId` のみ。既存 `ENTITLEMENT_019`（販売不可）と `ENTITLEMENT_021`（競合）を維持し、新エラーは最新 `ENTITLEMENT_041` の次の 042 以降を候補予約、マージ時に最新採番と他の予約を再照合する。

業務 ID は UUIDv7 / BINARY(16)。既存課金の scope 種別を持つ partition 原則に従い、ORG は `organization_id` と tenant repository を用いる。クロスドメイン FK は作らず、参照整合性をサービスと照合で担保する。上記の campaign / revision / code / claim / claim_invoice の必須列・一意制約と索引を migration に反映する。REVIEW は既存課金照合の運用へ接続しても、基準 Price drift の解除や割引照合完了と同一視しない。
