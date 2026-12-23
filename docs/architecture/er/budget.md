# budget ドメイン ER 図

> このファイルは自動生成されます。手で編集しないでください。再生成: `cd backend && ./gradlew generateErDiagrams`

- テーブル数: 10
- ビュー数: 0

## ER 図

実線 = 外部キー、点線 = ID参照(FKなし)。図中の `FK` は実外部キーの列だけ（ID参照列は `FK` を付けず "ID参照" と注記）。図にはキー列（PK / FK / 参照推定列 / 単一列 UNIQUE）のみを描く。全列は下の「テーブル定義」を参照。

```mermaid
erDiagram
    budget_allocations {
        bigint id PK
        bigint fiscal_year_id FK
        bigint category_id FK
    }
    budget_categories {
        bigint id PK
        bigint fiscal_year_id FK
        bigint parent_id FK
    }
    budget_configs {
        bigint id PK
        bigint workflow_template_id "ID参照"
        bigint default_income_category_id FK
    }
    budget_fiscal_years {
        bigint id PK
        bigint created_by "ID参照"
    }
    budget_monthly_close_corrections {
        binary id PK
        binary close_record_id FK
        binary reverses_correction_id UK
        bigint user_id "ID参照"
        bigint actor_user_id "ID参照"
        binary command_id UK
        bigint budget_transaction_id FK, UK
    }
    budget_monthly_close_records {
        binary id PK
        bigint original_transaction_id FK, UK
        bigint close_actor_user_id "ID参照"
        bigint original_recorded_by "ID参照"
    }
    budget_reports {
        bigint id PK
        bigint fiscal_year_id FK
        bigint generated_by "ID参照"
    }
    budget_shift_close_postings {
        binary id PK
        binary close_event_id UK
        bigint journal_transaction_id FK
    }
    budget_transaction_attachments {
        bigint id PK
        bigint transaction_id FK
    }
    budget_transactions {
        bigint id PK
        bigint fiscal_year_id FK
        bigint category_id FK
        bigint reversal_of_id FK
        bigint workflow_request_id "ID参照"
        bigint recorded_by "ID参照"
    }
    users
    workflow_requests
    workflow_templates
    budget_categories ||--o{ budget_allocations : "category_id"
    budget_fiscal_years ||--o{ budget_allocations : "fiscal_year_id"
    budget_categories |o--o{ budget_categories : "parent_id"
    budget_fiscal_years ||--o{ budget_categories : "fiscal_year_id"
    budget_categories |o--o{ budget_configs : "default_income_category_id"
    workflow_templates |o..o{ budget_configs : "ID参照(FKなし) workflow_template_id"
    users ||..o{ budget_fiscal_years : "ID参照(FKなし) created_by"
    budget_monthly_close_records ||--o{ budget_monthly_close_corrections : "close_record_id"
    budget_transactions |o--o| budget_monthly_close_corrections : "budget_transaction_id"
    users ||..o{ budget_monthly_close_corrections : "ID参照(FKなし) actor_user_id"
    users ||..o{ budget_monthly_close_corrections : "ID参照(FKなし) user_id"
    budget_transactions ||--o| budget_monthly_close_records : "original_transaction_id"
    users |o..o{ budget_monthly_close_records : "ID参照(FKなし) close_actor_user_id"
    users ||..o{ budget_monthly_close_records : "ID参照(FKなし) original_recorded_by"
    budget_fiscal_years ||--o{ budget_reports : "fiscal_year_id"
    users ||..o{ budget_reports : "ID参照(FKなし) generated_by"
    budget_transactions |o--o{ budget_shift_close_postings : "journal_transaction_id"
    budget_transactions ||--o{ budget_transaction_attachments : "transaction_id"
    budget_categories ||--o{ budget_transactions : "category_id"
    budget_fiscal_years ||--o{ budget_transactions : "fiscal_year_id"
    budget_transactions |o--o{ budget_transactions : "reversal_of_id"
    users ||..o{ budget_transactions : "ID参照(FKなし) recorded_by"
    workflow_requests |o..o{ budget_transactions : "ID参照(FKなし) workflow_request_id"
```

## 被参照（他ドメインから）

このドメインのテーブルを参照している他ドメインの側（実 FK と ID参照のみ。多態参照と推定不能参照は含まない。同一ドメイン内の参照は上の図を参照）。

| 参照元ドメイン | 参照元テーブル | 列 | 種別 | 参照先テーブル |
| --- | --- | --- | --- | --- |
| [property](property.md) | `property_work_packages` | `budget_transaction_id` | ID参照 | `budget_transactions` |
| [shiftbudget](shiftbudget.md) | `shift_budget_allocations` | `budget_category_id` | ID参照 | `budget_categories` |

## 自己参照

mermaid は同一テーブルの自己参照を複数描けず 1 本に畳むため、図に線が欠けることがある。自己参照はこの表を正とする。

| テーブル | 列 | 種別 |
| --- | --- | --- |
| `budget_categories` | `parent_id` | 外部キー |
| `budget_transactions` | `reversal_of_id` | 外部キー |

## 多態参照（線を引かない）

| テーブル | 種別列 | ID列 |
| --- | --- | --- |
| `budget_configs` | `scope_type` | `scope_id` |
| `budget_fiscal_years` | `scope_type` | `scope_id` |
| `budget_reports` | `scope_type` | `scope_id` |
| `budget_transactions` | `scope_type` | `scope_id` |
| `budget_transactions` | `source_type` | `source_id` |

## 推定不能参照

| テーブル | 列 | 理由 |
| --- | --- | --- |
| `budget_configs` | `over_limit_workflow_id` | 参照先テーブルを特定できない |
| `budget_monthly_close_corrections` | `added_line_id` | 参照先テーブルを特定できない |
| `budget_monthly_close_corrections` | `command_id` | 参照先テーブルを特定できない |
| `budget_monthly_close_corrections` | `consumption_id` | 参照先テーブルを特定できない |
| `budget_monthly_close_corrections` | `reverses_correction_id` | 参照先テーブルを特定できない |
| `budget_monthly_close_corrections` | `shift_id` | 参照先テーブルを特定できない |
| `budget_monthly_close_corrections` | `slot_id` | 参照先テーブルを特定できない |
| `budget_monthly_close_records` | `allocation_id` | 参照先テーブルを特定できない |
| `budget_shift_close_postings` | `allocation_id` | 参照先テーブルを特定できない |
| `budget_shift_close_postings` | `close_event_id` | 型が参照先 events.id と不一致（binary ≠ bigint） |
| `budget_shift_close_postings` | `fiscal_year_id` | 参照先テーブルを特定できない |

## テーブル定義

### `budget_allocations`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `bigint unsigned` | NO | （なし） auto_increment |  |
| `fiscal_year_id` | `bigint unsigned` | NO | （なし） |  |
| `category_id` | `bigint unsigned` | NO | （なし） |  |
| `amount` | `decimal(12,0)` | NO | （なし） |  |
| `note` | `varchar(500)` | YES | NULL |  |
| `version` | `bigint` | NO | `0` |  |
| `created_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `updated_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |

### `budget_categories`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `bigint unsigned` | NO | （なし） auto_increment |  |
| `fiscal_year_id` | `bigint unsigned` | NO | （なし） |  |
| `parent_id` | `bigint unsigned` | YES | NULL |  |
| `name` | `varchar(100)` | NO | （なし） |  |
| `category_type` | `varchar(20)` | NO | （なし） |  |
| `description` | `varchar(500)` | YES | NULL |  |
| `sort_order` | `int` | NO | `0` |  |
| `version` | `bigint` | NO | `0` |  |
| `created_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `updated_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `deleted_at` | `datetime` | YES | NULL |  |
| `active_unique_key` | `tinyint` | YES | NULL |  |

### `budget_configs`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `bigint unsigned` | NO | （なし） auto_increment |  |
| `scope_type` | `varchar(20)` | NO | （なし） |  |
| `scope_id` | `bigint unsigned` | NO | （なし） |  |
| `approval_threshold` | `decimal(12,0)` | YES | NULL |  |
| `workflow_template_id` | `bigint unsigned` | YES | NULL |  |
| `auto_record_payments` | `tinyint(1)` | NO | `1` |  |
| `default_income_category_id` | `bigint unsigned` | YES | NULL |  |
| `budget_warning_threshold` | `smallint` | NO | `80` |  |
| `budget_critical_threshold` | `smallint` | NO | `95` |  |
| `version` | `bigint` | NO | `0` |  |
| `created_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `updated_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `over_limit_workflow_id` | `bigint unsigned` | YES | NULL |  |
| `shift_budget_enabled` | `tinyint(1)` | YES | NULL |  |

### `budget_fiscal_years`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `bigint unsigned` | NO | （なし） auto_increment |  |
| `scope_type` | `varchar(20)` | NO | （なし） |  |
| `scope_id` | `bigint unsigned` | NO | （なし） |  |
| `name` | `varchar(100)` | NO | （なし） |  |
| `start_date` | `date` | NO | （なし） |  |
| `end_date` | `date` | NO | （なし） |  |
| `status` | `varchar(20)` | NO | `OPEN` |  |
| `created_by` | `bigint unsigned` | NO | （なし） |  |
| `version` | `bigint` | NO | `0` |  |
| `created_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `updated_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `deleted_at` | `datetime` | YES | NULL |  |
| `active_unique_key` | `tinyint` | YES | NULL |  |

### `budget_monthly_close_corrections`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `binary(16)` | NO | （なし） |  |
| `close_record_id` | `binary(16)` | NO | （なし） |  |
| `revision` | `bigint` | NO | （なし） | 締め記録内の通し番号（1 始まり） |
| `kind` | `varchar(10)` | NO | （なし） | MODIFY / CANCEL / ADD / REVERSAL |
| `line_kind` | `varchar(10)` | NO | （なし） | ORIGINAL=元の確定明細 / ADDED=締め後に追加した明細 |
| `consumption_id` | `bigint unsigned` | YES | NULL | ORIGINAL のとき対象の消化行ID |
| `added_line_id` | `binary(16)` | YES | NULL | ADDED のとき明細ID（ADD 行自身の ID） |
| `reverses_correction_id` | `binary(16)` | YES | NULL | REVERSAL のとき取り消す訂正の ID |
| `user_id` | `bigint unsigned` | NO | （なし） | 勤務者 |
| `work_date` | `date` | YES | NULL | ADDED の勤務日 |
| `slot_id` | `bigint unsigned` | YES | NULL | ADDED の勤務枠（FK なし） |
| `shift_id` | `bigint unsigned` | YES | NULL | ADDED のシフト（FK なし） |
| `before_hours` | `decimal(6,2)` | NO | （なし） |  |
| `before_hourly_rate` | `decimal(10,2)` | YES | NULL |  |
| `before_amount` | `decimal(12,2)` | NO | （なし） |  |
| `before_line_status` | `varchar(10)` | NO | （なし） | ABSENT / CONFIRMED / CANCELLED |
| `after_hours` | `decimal(6,2)` | NO | （なし） |  |
| `after_hourly_rate` | `decimal(10,2)` | YES | NULL |  |
| `after_amount` | `decimal(12,2)` | NO | （なし） |  |
| `after_line_status` | `varchar(10)` | NO | （なし） | ABSENT / CONFIRMED / CANCELLED |
| `exact_delta` | `decimal(12,2)` | NO | （なし） | 月合計（丸め前）の増減 |
| `posted_delta` | `decimal(12,0)` | NO | （なし） | 差額仕訳の金額（月合計を丸めた値の増減） |
| `exact_month_total_after` | `decimal(14,2)` | NO | （なし） | この訂正後の月合計（丸め前） |
| `content` | `varchar(500)` | YES | NULL | 訂正内容 |
| `reason` | `varchar(500)` | NO | （なし） | 訂正理由 |
| `actor_user_id` | `bigint unsigned` | NO | （なし） | 訂正した人 |
| `command_id` | `binary(16)` | NO | （なし） | 冪等キー |
| `request_hash` | `char(64)` | NO | （なし） | 要求内容のハッシュ（同 command の内容違い検出） |
| `budget_transaction_id` | `bigint unsigned` | YES | NULL | 差額仕訳（差額0 は NULL） |
| `created_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |

### `budget_monthly_close_records`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `binary(16)` | NO | （なし） |  |
| `original_transaction_id` | `bigint unsigned` | NO | （なし） | 原月次仕訳（SHIFT_BUDGET_MONTHLY） |
| `allocation_id` | `bigint unsigned` | NO | （なし） | 割当ID（他ドメインのため FK なし） |
| `target_month` | `varchar(7)` | NO | （なし） | 締め期間キー yyyy-MM（α の締めイベントの target_month と同じ意味） |
| `original_amount` | `decimal(12,0)` | NO | （なし） | 締めた時点の月合計（原仕訳の金額） |
| `original_line_count` | `int` | NO | （なし） | 締めた時点の確定明細件数 |
| `original_exact_total` | `decimal(14,2)` | NO | （なし） | 締めた時点の月合計（丸め前） |
| `close_actor_kind` | `varchar(10)` | NO | （なし） | MANUAL / BATCH / UNKNOWN |
| `close_actor_user_id` | `bigint unsigned` | YES | NULL | 手動締めの操作者。割当作成者・仕訳記録者は入れない |
| `original_recorded_by` | `bigint unsigned` | NO | （なし） | 原仕訳の記録者の写し（締め操作者とは区別する） |
| `closed_at` | `datetime` | NO | （なし） | 締めた日時 |
| `revision` | `bigint` | NO | `0` | 訂正の通し番号（楽観ロック。最新訂正の revision） |
| `posted_total` | `decimal(12,0)` | NO | （なし） | 訂正後の月合計（仕訳ベース） |
| `exact_total` | `decimal(14,2)` | NO | （なし） | 訂正後の月合計（丸め前） |
| `created_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `updated_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |

### `budget_reports`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `bigint unsigned` | NO | （なし） auto_increment |  |
| `fiscal_year_id` | `bigint unsigned` | NO | （なし） |  |
| `scope_type` | `varchar(20)` | NO | （なし） |  |
| `scope_id` | `bigint unsigned` | NO | （なし） |  |
| `report_type` | `varchar(20)` | NO | （なし） |  |
| `period_start` | `date` | NO | （なし） |  |
| `period_end` | `date` | NO | （なし） |  |
| `file_key` | `varchar(500)` | YES | NULL |  |
| `file_size` | `int unsigned` | YES | NULL |  |
| `status` | `varchar(20)` | NO | `GENERATING` |  |
| `generated_by` | `bigint unsigned` | NO | （なし） |  |
| `generated_at` | `datetime` | YES | NULL |  |
| `created_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `updated_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |

### `budget_shift_close_postings`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `binary(16)` | NO | （なし） |  |
| `close_event_id` | `binary(16)` | NO | （なし） |  |
| `allocation_id` | `bigint unsigned` | NO | （なし） |  |
| `fiscal_year_id` | `bigint unsigned` | NO | （なし） |  |
| `outcome` | `varchar(16)` | NO | （なし） |  |
| `journal_transaction_id` | `bigint unsigned` | YES | NULL |  |
| `reason` | `varchar(40)` | YES | NULL |  |
| `decided_at` | `datetime(6)` | NO | （なし） |  |

### `budget_transaction_attachments`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `bigint unsigned` | NO | （なし） auto_increment |  |
| `transaction_id` | `bigint unsigned` | NO | （なし） |  |
| `file_key` | `varchar(500)` | NO | （なし） |  |
| `original_filename` | `varchar(255)` | NO | （なし） |  |
| `file_size` | `int unsigned` | NO | （なし） |  |
| `mime_type` | `varchar(100)` | NO | （なし） |  |
| `sort_order` | `smallint` | NO | `0` |  |
| `created_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `updated_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |

### `budget_transactions`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `bigint unsigned` | NO | （なし） auto_increment |  |
| `fiscal_year_id` | `bigint unsigned` | NO | （なし） |  |
| `category_id` | `bigint unsigned` | NO | （なし） |  |
| `scope_type` | `varchar(20)` | NO | （なし） |  |
| `scope_id` | `bigint unsigned` | NO | （なし） |  |
| `transaction_type` | `varchar(20)` | NO | （なし） |  |
| `amount` | `decimal(12,0)` | NO | （なし） |  |
| `transaction_date` | `date` | NO | （なし） |  |
| `title` | `varchar(200)` | NO | （なし） |  |
| `description` | `text` | YES | NULL |  |
| `payment_method` | `varchar(30)` | YES | NULL |  |
| `reference_number` | `varchar(100)` | YES | NULL |  |
| `counterparty` | `varchar(200)` | YES | NULL |  |
| `is_auto_recorded` | `tinyint(1)` | NO | `0` |  |
| `source_type` | `varchar(50)` | YES | NULL |  |
| `source_id` | `bigint unsigned` | YES | NULL |  |
| `reversal_of_id` | `bigint unsigned` | YES | NULL |  |
| `workflow_request_id` | `bigint unsigned` | YES | NULL |  |
| `approval_status` | `varchar(20)` | NO | `APPROVED` |  |
| `recorded_by` | `bigint unsigned` | NO | （なし） |  |
| `version` | `bigint` | NO | `0` |  |
| `created_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `updated_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `deleted_at` | `datetime` | YES | NULL |  |
