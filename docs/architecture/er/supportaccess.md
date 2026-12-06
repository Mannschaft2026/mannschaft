# supportaccess ドメイン ER 図

> このファイルは自動生成されます。手で編集しないでください。再生成: `cd backend && ./gradlew generateErDiagrams`

- テーブル数: 4
- ビュー数: 0

## ER 図

実線 = 外部キー、点線 = ID参照(FKなし)。図中の `FK` は実外部キーの列だけ（ID参照列は `FK` を付けず "ID参照" と注記）。図にはキー列（PK / FK / 参照推定列 / 単一列 UNIQUE）のみを描く。全列は下の「テーブル定義」を参照。

```mermaid
erDiagram
    support_access_audit_outbox {
        binary id PK
        bigint operator_user_id "ID参照"
        bigint target_user_id "ID参照"
    }
    support_access_grants {
        binary id PK
        bigint operator_user_id "ID参照"
        bigint target_user_id "ID参照"
        bigint guardian_user_id "ID参照"
    }
    support_access_logs {
        binary id PK
        binary grant_id FK
        bigint operator_user_id "ID参照"
        bigint target_user_id "ID参照"
    }
    support_access_notification_outbox {
        binary id PK
        varchar idempotency_key UK
        bigint recipient_user_id "ID参照"
        bigint target_user_id "ID参照"
    }
    users
    users |o..o{ support_access_audit_outbox : "ID参照(FKなし) operator_user_id"
    users |o..o{ support_access_audit_outbox : "ID参照(FKなし) target_user_id"
    users |o..o{ support_access_grants : "ID参照(FKなし) guardian_user_id"
    users ||..o{ support_access_grants : "ID参照(FKなし) operator_user_id"
    users ||..o{ support_access_grants : "ID参照(FKなし) target_user_id"
    support_access_grants |o--o{ support_access_logs : "grant_id"
    users ||..o{ support_access_logs : "ID参照(FKなし) operator_user_id"
    users |o..o{ support_access_logs : "ID参照(FKなし) target_user_id"
    users ||..o{ support_access_notification_outbox : "ID参照(FKなし) recipient_user_id"
    users |o..o{ support_access_notification_outbox : "ID参照(FKなし) target_user_id"
```

## 被参照（他ドメインから）

このドメインのテーブルを参照している他ドメインの側（実 FK と ID参照のみ。多態参照と推定不能参照は含まない。同一ドメイン内の参照は上の図を参照）。

なし

## 多態参照（線を引かない）

| テーブル | 種別列 | ID列 |
| --- | --- | --- |
| `support_access_grants` | `reference_type` | `reference_id` |
| `support_access_logs` | `scope_type` | `scope_id` |

## 推定不能参照

| テーブル | 列 | 理由 |
| --- | --- | --- |
| `support_access_audit_outbox` | `grant_id` | 参照先テーブルを特定できない |
| `support_access_notification_outbox` | `grant_id` | 参照先テーブルを特定できない |

## テーブル定義

### `support_access_audit_outbox`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `binary(16)` | NO | （なし） | UUIDv7 |
| `grant_id` | `binary(16)` | YES | NULL | support_access_grants.id(拒否の監査では無い場合がある・FKなし) |
| `event_type` | `varchar(50)` | NO | （なし） | audit_logs.event_type(SUPPORT_ACCESS_*) |
| `operator_user_id` | `bigint unsigned` | YES | NULL | 運営者(users.id・FKなし) |
| `target_user_id` | `bigint unsigned` | YES | NULL | 本人(users.id・FKなし) |
| `occurred_at` | `datetime(6)` | NO | （なし） | 遷移の時刻 |
| `attempt_count` | `int` | NO | `0` | audit_logs への反映の試行回数 |
| `next_attempt_at` | `datetime(6)` | NO | （なし） | 次に反映を試みてよい時刻(取得中の行はリースで先送り) |
| `last_error` | `varchar(500)` | YES | NULL | 直近の反映失敗の要約 |
| `published_at` | `datetime(6)` | YES | NULL | audit_logs へ反映した時刻。NULLなら未反映 |
| `created_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `updated_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |

### `support_access_grants`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `binary(16)` | NO | （なし） | UUIDv7 |
| `operator_user_id` | `bigint unsigned` | NO | （なし） | 依頼した運営専用アカウント(users.id・FKなし) |
| `target_user_id` | `bigint unsigned` | NO | （なし） | 代理される本人(users.id・FKなし) |
| `status` | `varchar(20)` | NO | （なし） | PENDING/APPROVED/DENIED/REVOKED/EXPIRED/CANCELLED |
| `request_reason` | `varchar(1000)` | NO | （なし） | 運営の依頼理由(必須・プレーンテキスト) |
| `reference_type` | `varchar(30)` | YES | NULL | 依頼の参照元種別(例 FEEDBACK) |
| `reference_id` | `bigint unsigned` | YES | NULL | 依頼の参照元ID |
| `requested_at` | `datetime(6)` | NO | （なし） | 依頼時刻 |
| `request_expires_at` | `datetime(6)` | NO | （なし） | PENDING の失効時刻(依頼+72h) |
| `decided_at` | `datetime(6)` | YES | NULL | 本人の許可/拒否の時刻 |
| `deny_comment` | `varchar(500)` | YES | NULL | 拒否時のコメント(任意) |
| `expires_at` | `datetime(6)` | YES | NULL | 許可の期限(最後の許可+24h・固定・延長不可) |
| `revoked_at` | `datetime(6)` | YES | NULL | 取消時刻 |
| `ended_reason` | `varchar(30)` | YES | NULL | USER_REVOKED/OPERATOR_CANCELLED/EXPIRED/WITHDRAWAL/OPERATOR_INELIGIBLE |
| `last_session_started_at` | `datetime(6)` | YES | NULL | 直近の閲覧開始時刻 |
| `active_session_started_at` | `datetime(6)` | YES | NULL | 閲覧開始(POST sessions)の時刻。NULLなら未開始でヘッダーは403 |
| `active_session_ended_at` | `datetime(6)` | YES | NULL | 閲覧終了の時刻。値があれば終了済みでヘッダーは403(閲覧開始で NULL に戻す) |
| `guardian_approval_required` | `tinyint(1)` | NO | `0` | 未成年・後見下の本人で保護者の承認も要るか |
| `guardian_user_id` | `bigint unsigned` | YES | NULL | 承認する保護者(users.id・FKなし) |
| `guardian_decided_at` | `datetime(6)` | YES | NULL | 保護者の許可時刻 |
| `open_flag` | `tinyint` | YES | NULL | 開いている依頼の一意制約用(生成列) |
| `created_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `updated_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |

### `support_access_logs`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `binary(16)` | NO | （なし） | UUIDv7 |
| `grant_id` | `binary(16)` | YES | NULL | support_access_grants.id(退会30日後の匿名化でNULL) |
| `operator_user_id` | `bigint unsigned` | NO | （なし） | 閲覧した運営者(users.id・FKなし) |
| `target_user_id` | `bigint unsigned` | YES | NULL | 閲覧された本人(users.id・FKなし。退会30日後の匿名化でNULL) |
| `event_kind` | `varchar(20)` | NO | （なし） | SESSION_START/VIEW/DENIED/SESSION_END |
| `http_method` | `varchar(10)` | YES | NULL |  |
| `request_path` | `varchar(512)` | YES | NULL | クエリ文字列は保存しない(PII回避) |
| `route_pattern` | `varchar(255)` | YES | NULL | Springの最適一致パターン |
| `scope_type` | `varchar(20)` | YES | NULL | TEAM/ORGANIZATION/PERSONAL 等(パスから推定) |
| `scope_id` | `bigint unsigned` | YES | NULL |  |
| `http_status` | `smallint` | YES | NULL |  |
| `deny_code` | `varchar(30)` | YES | NULL |  |
| `occurred_at` | `datetime(6)` | NO | （なし） |  |
| `created_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `updated_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |

### `support_access_notification_outbox`

| 列名 | 型 | NULL | 既定値 | コメント |
| --- | --- | --- | --- | --- |
| `id` | `binary(16)` | NO | （なし） | UUIDv7 |
| `idempotency_key` | `varchar(120)` | NO | （なし） | 冪等キー(種別:grantId:宛先[:閲覧開始時刻]) |
| `grant_id` | `binary(16)` | NO | （なし） | support_access_grants.id(FKなし) |
| `notification_kind` | `varchar(40)` | NO | （なし） | SupportAccessNotificationKind |
| `recipient_user_id` | `bigint unsigned` | NO | （なし） | 宛先(users.id・FKなし) |
| `target_user_id` | `bigint unsigned` | YES | NULL | 本人(users.id・FKなし。退会の強消去用) |
| `occurred_at` | `datetime(6)` | NO | （なし） | 遷移の時刻 |
| `attempt_count` | `int` | NO | `0` | 配送の試行回数 |
| `next_attempt_at` | `datetime(6)` | NO | （なし） | 次に配送を試みてよい時刻(取得中の行はリースで先送り) |
| `last_error` | `varchar(500)` | YES | NULL | 直近の配送失敗の要約 |
| `published_at` | `datetime(6)` | YES | NULL | 配送した時刻。NULLなら未配送 |
| `created_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
| `updated_at` | `datetime` | NO | `CURRENT_TIMESTAMP` （式） |  |
