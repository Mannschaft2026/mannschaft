# F08.7 月次締め障害対応 Runbook（Phase 10-β）

## 1. 目的

F08.7 シフト予算の月次締めバッチ（`MonthlyShiftBudgetCloseBatchJob` / API `POST /api/v1/shift-budget/monthly-close`）で
組織単位の失敗が発生した場合の復旧手順を定める。

Phase 9-δ までは 1 組織失敗で全体停止していたが、Phase 10-β 以降は **closeAll 経路** で
1 組織失敗を他組織から隔離して続行 + `shift_budget_failed_events` テーブルに失敗イベントを永続化する。
組織別の機能フラグの取得（DB 読み取り）も組織単位の隔離の内側にあり、取得の失敗もその組織の失敗イベント（`MONTHLY_CLOSE`・`operation`=`CLOSE_FAILED`）になって後続の組織は続く（CMP-260909-2152 r13）。

---

## 2. 対象システム

- バックエンド: `MonthlyShiftBudgetCloseCoordinator`（段取り役。CMP-260909-2152 で旧 `MonthlyShiftBudgetCloseService` を置換）、`MonthlyShiftBudgetCloseBatchJob`、`ShiftBudgetFailedEventService`
- DB テーブル: `shift_budget_failed_events`、`shift_budget_allocations`、`shift_budget_consumptions`、`budget_transactions`
- フィーチャーフラグ: `feature.shift-budget.enabled` / `monthly-close-cron-enabled` / `retry-batch-enabled`

---

## 3. 検知

### 3.1 cron バッチ起動後のログ

毎月 1 日 02:00 JST（`monthly-close-cron-enabled=true` 時）に起動。完了時に下記ログが出る:

```
F08.7 月次締め cron 完了: 対象月=YYYY-MM, processedOrgs=N, failedOrgs=M, ...
```

`failedOrgs > 0` であれば対応が必要。

### 3.2 API #11 のレスポンス

手動起動した場合、レスポンスの `failed_organization_ids` 配列が空でなければ復旧対象。

```json
{
  "data": {
    "year_month": "2026-04",
    "closed_allocations": 12,
    "failed_organization_ids": [42, 99],
    "processed_organization_ids": [1, 2, 3, ...]
  }
}
```

### 3.3 `shift_budget_failed_events` テーブル

```sql
SELECT id, organization_id, event_type, source_id, error_message, retry_count, status, last_retried_at
  FROM shift_budget_failed_events
 WHERE status IN ('PENDING', 'RETRYING', 'EXHAUSTED')
   AND event_type = 'CONSUMPTION_RECORD'   -- 月次締めは CONSUMPTION_RECORD 枠で記録（payload.operation = 'MONTHLY_CLOSE'）
 ORDER BY created_at DESC;
```

`payload->>'$.operation' = 'MONTHLY_CLOSE'` で月次締め失敗のみに絞り込み可能。

### 3.4 管理 API

```
GET /api/v1/shift-budget/failed-events?status=EXHAUSTED
X-Organization-Id: <org_id>
```

権限: `BUDGET_VIEW`

---

## 4. 復旧手順

### 4.1 個別組織の月次締めを再実行する

最も標準的な復旧手段。失敗組織 ID を指定して API #11 を再叩きする。

```
POST /api/v1/shift-budget/monthly-close
X-Organization-Id: <org_id>
Authorization: Bearer <BUDGET_ADMIN token>

{
  "organization_id": 42,
  "year_month": "2026-04",
  "expected_period_start": "2026-04-01",
  "expected_period_end": "2026-04-30"
}
```

`expected_period_start`／`expected_period_end` は**必須**（CMP-260909-2152 r18）。締める期間の現在の境界を `GET /api/v1/shift-budget/close-periods?from=YYYY-MM&to=YYYY-MM`
（`X-Organization-Id`）で確認し、その `period_start`／`period_end` をそのまま送る。境界が食い違う（確認後に締め日が変わった）と HTTP 409 `SHIFT_BUDGET_040` で
何も書き込まずに拒否されるので、期間を取り直して送り直す。手動締めは指定期間より前の未締め期間も古い順に先に締める。

**期待レスポンス**:
- 成功: `{ "closed_allocations": >0, "processed_organization_ids": [42] }`
- 既に締め済: HTTP 409 `MONTHLY_ALREADY_CLOSED`（このエラーが出る場合は復旧完了 — 別経路で締めが走った可能性）
- 再失敗: `failed_organization_ids: [42]` + ログを確認して原因切り分け

> **注意（当月の再実行は拒否される）**: 締められるのは期間の終了日当日以降だけ。未終了の期間を指定すると HTTP 409 `SHIFT_BUDGET_032` で拒否される。終了日当日以降になってから再実行すること。

### 4.2 失敗イベントの個別再実行（リトライバッチ自動分以外）

リトライバッチが PENDING/RETRYING を 15 分毎に拾うが、即時対応したい場合は管理 API で個別起動。

```
POST /api/v1/shift-budget/failed-events/<failed_event_id>/retry
X-Organization-Id: <org_id>
Authorization: Bearer <BUDGET_ADMIN token>
```

**注意**:
- `event_type = CONSUMPTION_RECORD` / `CONSUMPTION_CANCEL` は再実行非対応。画面に再実行を表示せず、API直呼びは409で元行の全列を保持する。バッチは元診断・試行回数・最終試行日時を保持してEXHAUSTEDへ退避する
- 月次締め失敗イベントは `event_type = CONSUMPTION_RECORD` のため、本APIは409を返す
- → 月次締め失敗の復旧は §4.1 の **API #11 再起動** を使うこと。本 API は `THRESHOLD_ALERT` / `WORKFLOW_START` / `NOTIFICATION_SEND` 系の個別再実行用
- 対応種別のEXHAUSTEDは手動再試行できる。再失敗しても初回診断を保持するため、最新の例外はイベントIDをキーにERRORログから確認する。SUCCEEDED / MANUAL_RESOLVEDは再実行不可
- `RETRYING` で `last_retried_at` から 10 分以内の行は実行中（リース内）なので 409 `SHIFT_BUDGET_031` になる（CMP-260909-2152 β2）。10 分待ってから再実行する。実行中に §4.3 で手動補正済みにした場合、実行の結果は捨てられ `MANUAL_RESOLVED` が残る
- `WORKFLOW_START` の再実行は保存済みの警告に対して起票し、同じ警告の下書き申請が残っていればその提出を再開する（新しい申請は作らない）。警告に結び付いた申請が削除されていれば作り直さない。警告そのものが無い行は閾値を判定し直す
- `WORKFLOW_START` の `PENDING`・`retry_count=0` の行は「起票待ち」を含む。起票に成功すれば自動で消え、残っていればバッチが起票する

### 4.3 手動補正済マーク

DB 直接修正やオフライン対応で問題を解消した後、失敗イベントを終端状態 (MANUAL_RESOLVED) にしてバッチ対象から外す。

```
POST /api/v1/shift-budget/failed-events/<failed_event_id>/resolve
X-Organization-Id: <org_id>
Authorization: Bearer <BUDGET_ADMIN token>
```

監査ログ `FAILED_EVENT_RESOLVED` が記録される。

---

## 5. 原因別の対応

### 5.1 `MONTHLY_ALREADY_CLOSED` (409)

別経路（手動 API + cron 重複など）で既に締め済。`failed_event` を `MANUAL_RESOLVED` してクローズ。

### 5.2 `BUDGET_ADMIN_REQUIRED` (403)

cron バッチは SecurityContext 不在で動くため発生しないが、API #11 で発生した場合は呼出ユーザーの権限を確認。

### 5.3 DB 接続喪失 / トランザクション競合

リトライバッチで自動回復する想定。15 分待って `status` を確認。3 回失敗で EXHAUSTED 化したらインフラ側調査。

### 5.4 `budget_transactions` への INSERT 失敗

F08.6 側のスキーマ変更や FK 違反が原因のことが多い。Spring Boot ログで該当例外を特定 → DDL 修正後 §4.1 で再起動。

### 5.5 `confirmed_amount` が 0 円のまま固着し、月次仕訳も作られていない（CMP-260910-1556・是正済）

**症状**: 月次締めが初回必ず 500 (`COMMON_999`)。2 回目以降は 200 が返るが
`shift_budget_allocations.confirmed_amount` は永久に 0 のまま、
`shift_budget_consumptions` だけが `CONFIRMED` になっている。
さらに `budget_transactions` に当該 allocation の月次仕訳が**存在しない**。

**原因**: `MonthlyShiftBudgetCloseService#doCloseForOrg` が同一 Bean 内の
`closeOneAllocation`（`@Transactional(propagation = REQUIRES_NEW)`）を自己呼び出ししており、
Spring の AOP プロキシを経由しないため `REQUIRES_NEW` が効いていなかった。
呼び出し元が `Propagation.NEVER` であることと相まって**トランザクション不在**で実行され、
`@Modifying` クエリ `incrementConfirmedAmount` が
`InvalidDataAccessApiUsageException: Executing an update/delete query` で必ず落ちた。
その時点で直前の `consumptionRepository.save` は Spring Data 既定の `@Transactional` で
単独コミット済みだったため、巻き戻らない部分適用が残った。
**その先にある月次仕訳の INSERT は一度も実行されていない**点が重要である。

**恒久対策**: `ObjectProvider` 経由で自己プロキシを取得して呼ぶよう是正済み
（回帰検知は `MonthlyShiftBudgetCloseTransactionIT`）。

#### 既存データの回復（2 段階。migration だけでは終わらない）

会計の本体は `budget_transactions` の月次仕訳であり、`confirmed_amount` はその写しに過ぎない。

とくに注意すべきなのは、**500 を食らった運用者が再実行して 200 を得た状態**である。
再実行時は PLANNED が 0 件なので、同じ source に対して**金額 0 の月次仕訳が正常に保存される**。
その結果「消化は CONFIRMED・確定額 0・仕訳 0 円」という金額の食い違いが固定され、
以後は締め直しても `MONTHLY_ALREADY_CLOSED` で弾かれて永久に直らない。
現場で最も普通に起きているのはこの姿なので、回復は「仕訳の有無」ではなく
**「CONFIRMED 合計と仕訳金額の食い違い」**で対象を拾う。

1. **Flyway `V209.20260911213923__repair_shift_budget_monthly_close_partial_apply.sql`**（デプロイ時に自動適用）
   - 検出条件は `生存 CONFIRMED 消化の合計 > 生存する月次仕訳の金額合計（無ければ 0）`
   - 対象を `shift_budget_failed_events` へ `payload.operation = 'MONTHLY_CLOSE_RECOVERY'` として記録
   - 食い違っている自動記帳の月次仕訳を**論理削除**（物理削除しない＝監査証跡を残す。
     `BudgetTransactionEntity` は `@SQLRestriction("deleted_at IS NULL")` を持つので、
     論理削除すれば締めの重複チェックからは外れて再締めが通る）
   - 対象 allocation の `CONFIRMED` 消化を `PLANNED` へ差し戻し、`confirmed_amount` を再計算
   - 金額が一致している allocation（正常に締め済み）は対象外なので巻き戻さない
2. **運用者による月次締めの再実行**（§4.1 の API #11）
   - §6.6 の SQL または管理 API (`GET /failed-events?status=EXHAUSTED`) で対象を一覧する
   - 差し戻された allocation について、正しい金額の月次仕訳・監査ログ・`confirmed_amount` が
     アプリケーションの正規の経路で作り直される
   - 済んだ行は §4.3 の手動補正済マーク (`MANUAL_RESOLVED`) でキューから落とす

> **なぜ復旧対象をキューに記録するのか**: 手順 1 を適用すると対象は
> 「PLANNED・確定額 0・仕訳なし」という**未締めと見分けのつかない姿**になる。
> §6.4 の差額検出にも §6.5 の仕訳欠損検出にも現れなくなるため、記録しておかないと
> 「どの組織のどの月を締め直すべきか」を見つける手段が消え、仕訳欠損がそのまま残る。
> 専用テーブルを新設せず既存の `shift_budget_failed_events` を使うのは、
> このテーブルが「運用者が後から再実行するための失敗キュー」そのものであり、
> 一覧・手動補正済マークの管理 API と運用手順が既に存在するため。

> SQL で仕訳を直接再構成する案も検討したが、scope 判定・title 生成・`recorded_by` の
> フォールバック・監査ログといった業務ロジックを SQL に二重実装することになり、
> 監査証跡も残らないため採らなかった。

### 5.5.1 確定額 0 円なのに「確定済みの消化レコードが残存」で割当を削除できない（CMP-260910-1558）

**症状**: `DELETE /api/v1/shift-budget/allocations/{id}` が 409 `SHIFT_BUDGET_013`
（確定済みの消化レコードが残存しているため割当を削除できません）になるが、以前の画面・API では確定額が 0 円と表示されていた。

**原因**: §5.5 の部分適用で、消化だけ `CONFIRMED` になり、集計列 `allocation.confirmed_amount`（写し）は 0 のまま、
月次仕訳は無いか 0 円で残った。表示は集計列を、削除判定は消化の状態を読んでいたため、同じ「確定済み」を
2 つの定義で判定して矛盾が見えていた。現在は表示（一覧・詳細・消化サマリ）も削除判定も**生存 CONFIRMED 消化**
から導くため、この割当は「確定済み N 件・確定額 X 円」と表示される。

**後始末（締め直したい場合）**: §5.5 の回復 migration と締めの再実行を使う（会計へ正しい金額の月次仕訳が立つ）。

**後始末（割当ごと消したい場合）**: 管理画面 `/admin/shift-budget/allocations` の「確定済み消化を見る」、または API で行う。

```
GET  /api/v1/shift-budget/allocations/<id>/confirmed-consumptions          # 一覧・posted_amount・releasable
POST /api/v1/shift-budget/allocations/<id>/confirmed-consumptions/release  # {"reason": "..."}（必須・500 文字以内）
X-Organization-Id: <org_id>
Authorization: Bearer <BUDGET_ADMIN token>
```

- 解除できるのは**会計未計上**（`posted_amount = 0`。生存する月次仕訳が無いか 0 円）の割当だけ。
  計上済みは 409 `SHIFT_BUDGET_034` で拒否し何も変えない（月次仕訳と消化の帳簿が食い違うため）。
  締め期間（CMP-260909-2152）の締めイベント（PREPARED／CLOSED。旧締めの取り込み LEGACY_IMPORT を含む）が残る割当も、月次仕訳が 0 円でも同じ 409 `SHIFT_BUDGET_034` で拒否する（締め済み期間は不変。締めイベントの残る割当はそもそも削除も 409 `SHIFT_BUDGET_013`）。
  複数の期間に跨る割当（締め期間の導入後は月次仕訳が複数ありうる）は、生存する月次仕訳の合計で判定する（どれか 1 件でも金額が立っていれば拒否）
- 解除すると、対象の消化は `CANCELLED`（`cancel_reason = MANUAL_REVERSE`）になり、`consumed_amount` から差し引かれ、
  `confirmed_amount` は生存 CONFIRMED 消化の合計（0）で上書きされる。物理削除はしない。0 円の月次仕訳はそのまま残る（金額 0 で会計に影響しない）
- 監査ログ `SHIFT_BUDGET_CONFIRMED_CONSUMPTIONS_RELEASED`（`allocation_id`・`released_count`・`consumption_ids`・`reason`）が残る。解除額は監査ログに残さない
  （解除額は解除 API の応答の `released_amount` で確認する。後から確かめる場合は `shift_budget_consumptions` の `consumption_ids` の番号の行の `amount` を参照する。取消後も行は残る）
- その後 `DELETE /api/v1/shift-budget/allocations/<id>` が 204 で通る（PLANNED 消化が残っていれば従来どおり 409 `SHIFT_BUDGET_012`）

### 5.6 `shift_budget_consumptions` のロック競合

並行する CRUD と衝突した可能性。リトライで解消する場合が多いが、頻発する場合は `closeOneAllocation` の `REQUIRES_NEW` トランザクション境界を見直す。

---

## 6. 確認用 SQL

### 6.1 当月の締め状況サマリ

```sql
SELECT
    a.organization_id,
    a.id AS allocation_id,
    a.period_start,
    a.allocated_amount,
    a.consumed_amount,
    a.confirmed_amount,
    EXISTS (SELECT 1 FROM budget_transactions t
             WHERE t.source_type = 'SHIFT_BUDGET_MONTHLY'
               AND t.source_id = a.id) AS is_closed
  FROM shift_budget_allocations a
 WHERE a.deleted_at IS NULL
   AND a.period_start >= '2026-04-01'
   AND a.period_start <  '2026-05-01';
```

### 6.2 失敗イベントの統計

```sql
SELECT status, event_type, COUNT(*) AS cnt
  FROM shift_budget_failed_events
 GROUP BY status, event_type
 ORDER BY status, event_type;
```

### 6.3 EXHAUSTED 滞留の検出

```sql
SELECT id, organization_id, event_type, source_id,
       LEFT(error_message, 200) AS error_msg, retry_count, last_retried_at
  FROM shift_budget_failed_events
 WHERE status = 'EXHAUSTED'
 ORDER BY updated_at DESC
 LIMIT 50;
```

### 6.4 `confirmed_amount` のズレ検出（CMP-260910-1556）

```sql
SELECT a.id AS allocation_id,
       a.organization_id,
       a.confirmed_amount AS stored,
       COALESCE(c.confirmed_total, 0) AS expected
  FROM shift_budget_allocations a
  LEFT JOIN (SELECT allocation_id, SUM(amount) AS confirmed_total
               FROM shift_budget_consumptions
              WHERE status = 'CONFIRMED' AND deleted_at IS NULL
              GROUP BY allocation_id) c
         ON c.allocation_id = a.id
 WHERE a.deleted_at IS NULL
   AND a.confirmed_amount <> COALESCE(c.confirmed_total, 0);
```

0 件であれば健全。1 件でも返る場合は §5.5 の是正 migration が未適用か、
別経路のバグを疑う（migration は適用済みでも将来のバグでズレは再発しうるため、
本 SQL は定点観測に使える）。
### 6.5 月次仕訳の欠損検出（CMP-260910-1556）

```sql
SELECT a.id AS allocation_id,
       a.organization_id,
       a.period_start,
       a.confirmed_amount,
       COUNT(c.id) AS confirmed_consumptions
  FROM shift_budget_allocations a
  JOIN shift_budget_consumptions c
    ON c.allocation_id = a.id
   AND c.status = 'CONFIRMED'
   AND c.deleted_at IS NULL
 WHERE a.deleted_at IS NULL
   AND NOT EXISTS (SELECT 1 FROM budget_transactions t
                    WHERE t.source_type = 'SHIFT_BUDGET_MONTHLY'
                      AND t.source_id = a.id
                      AND t.deleted_at IS NULL)
 GROUP BY a.id, a.organization_id, a.period_start, a.confirmed_amount;
```

「消化は確定しているのに会計へ仕訳が立っていない」allocation を返す。
0 件であれば健全。1 件でも返る場合は §5.5 の 2 段階の回復（migration 適用 + 締めの再実行）が
未完了である。

### 6.6 復旧キューに残っている締め直し対象（CMP-260910-1556）

```sql
SELECT e.id,
       e.organization_id,
       e.source_id AS allocation_id,
       JSON_UNQUOTE(JSON_EXTRACT(e.payload, '$.year_month')) AS year_month,
       JSON_UNQUOTE(JSON_EXTRACT(e.payload, '$.confirmed_total')) AS confirmed_total,
       e.status,
       e.created_at
  FROM shift_budget_failed_events e
 WHERE JSON_UNQUOTE(JSON_EXTRACT(e.payload, '$.operation')) = 'MONTHLY_CLOSE_RECOVERY'
   AND e.status <> 'MANUAL_RESOLVED'
 ORDER BY e.organization_id, e.created_at;
```

回復 migration が差し戻した allocation の一覧。**この行が残っている限り、
その組織・その月の月次仕訳はまだ作り直されていない。**
§4.1 で締めを再実行し、成功したら §4.3 で `MANUAL_RESOLVED` にしてキューから落とす。
`year_month` をそのまま API #11 の `year_month` に渡せる。

---

## 7. エスカレーション基準

- `failed_event` が同月内で 10 件以上同時発生した場合 → インフラ側障害の可能性、SRE へエスカレーション
- 同一 organization_id で 3 ヶ月連続失敗 → 該当組織のデータ整合性チェック（`shift_budget_consumptions` の orphan 検出）
- 全組織で `failedOrgs == organizations.count` → 共通基盤障害（DB / Spring Boot / Flyway）、緊急対応

---

## 8. 関連ドキュメント

- 設計書: `docs/features/F08.7_shift_budget_integration.md` v1.3 (Phase 10-β 追補)
- バックエンドコード:
  - `app/shiftbudget/service/MonthlyShiftBudgetCloseCoordinator.java`（3段締めの段取り役）
  - `app/shiftbudget/service/ShiftBudgetCloseStageService.java`（Prepare／Commit／Abort）
  - `app/budget/service/ShiftBudgetMonthlyJournalService.java`（段2 Post）
  - `app/shiftbudget/service/ShiftBudgetFailedEventService.java`
  - `app/shiftbudget/batch/MonthlyShiftBudgetCloseBatchJob.java`
  - `app/shiftbudget/batch/ShiftBudgetRetryBatchJob.java`
  - `app/shiftbudget/controller/ShiftBudgetFailedEventController.java`
- 監査ログイベント: `FAILED_EVENT_RETRIED` / `FAILED_EVENT_RESOLVED` / `SHIFT_BUDGET_MONTHLY_CLOSED`

---

## 9. 期間締め（CMP-260909-2152 PR-α）の運用

締めの単位は暦月から**組織の締め期間**（締め日 `closing_day`、0＝末日）になった。`year_month` は「期間キー（締め日が属する月）」で、
API #11 の応答に `period_start`／`period_end`／`closing_day` が付く。日次バッチは毎日 02:00 JST（既定 OFF）。
割当ごとの締めは**先頭の期間から途切れない**: ある期間の締めが失敗（例外・ABORTED・仕訳衝突・割当消滅）したら、同じ割当の後続期間へは進まない（日次バッチも手動の追いつきも同じ）。失敗した期間が締まれば翌日の日次バッチ（または手動締めの追いつき）が古い順に再開する。
日次バッチは組織あたり新規36キー＋再試行12件まで締める。締めの失敗イベント（`MONTHLY_CLOSE`）が記録された割当×期間は再試行の別枠で数えるので、
失敗し続ける古い期間（閉鎖・削除済みの年度など）があっても、後続の別割当は翌日以降の実行で締まる（r20）。再試行枠は最後の失敗が古い順に配り、試すたびに後ろへ回るので、
失敗し続ける特定の期間が枠を独占せず、失敗の原因を除いた期間にも数日のうちに順番が回って収束する（r21）。

### 9.1 3段締めの途中停止からの復旧

締めは割当×期間ごとに Prepare → Post → Commit（または Abort）の3段で、各段は独立 TX。途中で止まっても**同じ API／バッチを再実行すれば**
次回が PREPARED イベントを見つけて段2 Post から再開し、1回だけ収束する（冪等。仕訳・確定額は増えない）。

```sql
-- 途中停止（PREPARED のまま）の締めイベントと、印の付いた PLANNED の件数
SELECT e.allocation_id, e.target_month, e.state, e.line_count, e.planned_total, e.prepared_at,
       (SELECT COUNT(*) FROM shift_budget_consumptions c WHERE c.close_event_id = e.id) AS marked
  FROM shift_budget_monthly_close_events e
 WHERE e.state = 'PREPARED' ORDER BY e.prepared_at;
```

- **Commit の件数・合計不一致（失敗イベント `COMMIT_MISMATCH`）**: Commit TX はロールバック済みでイベントは PREPARED・投稿判定は POSTED のまま残る（自動再試行の対象外）。
  印付き PLANNED の金額・件数を手作業で Prepare 時（`line_count`／`planned_total`）へ戻してから、手動締めを再実行して Commit をやり直す。
- **年度 CLOSED（`POST_FY_CLOSED`）**: 判定 ABORTED・イベント ABORTED・印外れ。年度を reopen したあとの再締めが新しい試行として CLOSED に収束する（ABORTED は履歴に残る）。
- **年度が論理削除済み（`POST_FY_DELETED`）**: 割当が残ったまま会計年度が削除された（取引履歴が無い年度は削除できる）。判定 ABORTED（`FY_DELETED`）・イベント ABORTED・印外れで、
  締め途中（PREPARED）のまま止まらない（r20。年度の削除と Post は年度行の FOR UPDATE で直列化し、Post が先なら仕訳が残るので削除は取引履歴ありで拒否される。
  削除側の取引履歴の確認はロック読みで最新の確定値を見る。r21）。
  割当の計上先の年度が無いので、割当を正しい年度へ付け替える（または割当を削除する）まで締めは毎回中止になる。日次バッチは再試行の別枠で数えるので、他の割当の締めは止まらない。
- **仕訳衝突（`JOURNAL_CONFLICT`）**: 同じ割当・同じ仕訳日の生存仕訳が既にある。日次バッチはこの割当×期間の新しい締めを自動では始めない。
  既存仕訳を確認・解消してから**手動で**再締めする。管理画面の締めダイアログは初期表示が直近12か月の期間なので、それより前の期間は「前の期間を表示」で遡って
  その期間を選ぶ（より新しい期間を選ぶと、それまでの未締め期間もまとめて確定してしまう。r20）。手動の再締めが Commit 前に止まって PREPARED が残った場合は、衝突の履歴があっても日次バッチ（または同じ手動締めの再実行）が再開して収束させる。
- **締め後の取消（`CANCEL_AFTER_CLOSE`）**: 締め済みの CONFIRMED は取消さない。訂正（β）の CANCEL で対応する。
- **勤務枠の移動（`SLOT_MOVED_OUT_OF_ALLOCATION`／取消理由 `SLOT_MOVED_TO_CLOSED_PERIOD`）**: 移動先が割当範囲外・締め済み期間の PLANNED は取消される。
  締め済み期間への移動は未計上候補（`GET /allocations/{id}/monthly-closes/{期間キー}/uncounted-shifts`）に出る。
  割当範囲外への移動の失敗イベント `SLOT_MOVED_OUT_OF_ALLOCATION` は取消と同じ Prepare TX で保存する。Prepare がロールバックした場合は取消も失敗イベントも残らず、
  失敗イベントがある勤務は実際に取り消されている（再試行で通知が重複しない）。
- **旧締めの取り込みで生じた期間の抜け**: 旧締め（LEGACY_IMPORT）が割当の後ろの期間だけを CLOSED にしていた場合（例: 4〜5月の割当で5月だけ旧締め）、
  前の期間の PLANNED は日次バッチが候補に含めて古い順に回収する（取り込み済みの最終期間だけで割当を完了扱いにしない）。

### 9.2 遅延記録（`shift_budget_record_deferrals`）の回収

締めの PREPARED を理由に記録・取消ができなかったシフトは、遅延行（シフト×イベントごとに PENDING 1件）に入り、Commit／Abort 直後に段取り役が再実行する。
取りこぼし（再実行前の停止・リース切れ）は15分ごとの遅延記録回収バッチ（`ShiftBudgetDeferralRecoveryBatchJob`。日次締め cron・失敗イベント再試行バッチの有効化とは独立に動く。先行リリースの閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` が無効な間は止まり、PENDING は残って閉鎖の解除後に回収される）と、日次バッチ（有効時）が回収する。

```sql
SELECT shift_id, state, attempt_count, last_error, next_attempt_at, claimed_by, lease_until, created_at
  FROM shift_budget_record_deferrals WHERE state = 'PENDING' ORDER BY COALESCE(next_attempt_at, created_at);
```

`last_error` が残る PENDING は再実行が失敗している（失敗イベント `DEFERRAL_REPLAY_FAILED`）。失敗した行は `next_attempt_at`
（失敗時刻 ＋ 2^min(attempt_count,10) 分。2分〜1024分）まで回収バッチの対象から外れ（確保の UPDATE も同じ条件で検査する）、失敗し続ける行だけで1回の回収枠（200件）が埋まらない（CMP-260909-2152 r13）。
原因を除去すれば `next_attempt_at` の後の回収で REPLAYED になる。待たずに回収させたいときは、原因を除去したうえで対象行の `next_attempt_at` を NULL に戻す
（`UPDATE shift_budget_record_deferrals SET next_attempt_at = NULL WHERE id = UUID_TO_BIN('<id>') AND state = 'PENDING'`）。

- 孤児消化の整合バッチ（`shift-budget-consumption-reconcile`）は、締めが PREPARED のまま止まって遅延行（PENDING）が既にある印付きの孤児を候補に選び直さない（r18）。
  そうした孤児は締めの再開（Commit／Abort）後の再実行か、この回収で処理される。公開中のシフトでは整合バッチは削除された勤務枠の消化だけを取り消す。
- 公開中のシフトの回収は、整合取消を**機能有効組織の行に限る**（機能 OFF 組織の旧世代 PLANNED と消化額は残る）。
- 回収で実際に取り消した消化は、通常の取消と同じ監査 `SHIFT_BUDGET_CONSUMPTION_CANCELLED`（`source`=`DEFERRAL_REPLAY`）を組織ごとに残す。監査の投入失敗は組織ごとに隔離して ERROR ログのみとし、他の組織の監査と閾値の再判定は続ける。回収結果（取消は確定済み）は変えない。

### 9.3 migration の事前検査と開発DBの作り直し

α の migration（V276 系の複数ファイル。説明に `shift_budget_close_periods` を含む作成ファイルの major）の適用前に、起動時の事前検査（repair より前）が読み取りだけで検査し、
**異常があれば異常行 ID を示して起動を止める**（スキーマ・データ・Flyway 履歴は変わらない）。

| 異常 | 対応 |
|---|---|
| 勤務枠が無く `work_date` を復元できない消化行（`shift_budget_consumptions.id`） | 推測値は入れない。開発DBは該当行を削除するか DB を作り直す |
| 月末日以外・同割当同月2件以上・割当なしの生存旧月次仕訳（`budget_transactions.id`） | 該当仕訳を確認・是正（V209 が論理削除した行は対象外） |
| 旧 #4560 の V261 で作られた表（`shift_budget_monthly_close_events` など）が残っている | 旧版の開発DBは作り直す（β は別 major の migration） |

- 適用は**保守停止中**（全インスタンス停止・cron OFF）に行う。途中障害は失敗ファイルが未適用のまま残り、原因を除去して再起動すれば（自動 repair → 再適用）同じ最終状態に収束する。
- CLI／Gradle で Flyway を直接実行する場合は事前検査が走らないため、上の異常を同じ SELECT で事前に確認する。migration 内の一時表＋CHECK が防御として残り、異常なら失敗する。
- 事前検査の対象は未適用のファイルに加えて **Flyway の FAILED のファイル**（CLI で取り込みが失敗して履歴に `success = 0` が残った状態）。データを直さずにアプリを起動しても、
  事前検査が異常行 ID を示して起動を止め、repair は走らない（FAILED の履歴は残る）。異常を是正して再起動すれば、自動 repair → 再適用で収束する（CMP-260909-2152 r13）。
