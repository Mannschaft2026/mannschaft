# F08.9 — 01 データモデル

> [README](README.md) の中核モデル（払い手≠受益者／後見切替／継続課金／協会請求／税からくり）を DB に落とす。
> money 移動は F22.1 `payment.escrow`/`payment.connect` を再利用し、本書は **membership ドメインの意味づけ**と**協会請求**を定義する。

---

## 0. 設計原則（CLAUDE.md 準拠）

- **新規テーブルは `UuidV7Entity` 継承（`BINARY(16)` 主キー・UUIDv7）**。既存テーブル（`member_payments` 等の BIGINT）は主キーを変えず列追加のみ。
- **クロスドメイン FK は作らない**。`user_id`/`team_id`/`organization_id` 等は**論理参照（インデックスのみ）**。整合性はアプリ層で保証。
- **CASCADE は同一ドメイン内のみ**。membership ドメイン内（例：subscription→請求明細）に限り `ON DELETE CASCADE` 可。
- **テナントは `organization_id`** を持ち、Repository は `AbstractTenantAwareRepository` を継承。
- **コア/金銭記録は論理削除**（`deleted_at`）。退会時は匿名化（GDPR・§6）。
- `@Query` 内コメント厳禁。予約語カラムはバッククォート。

---

## 1. 既存テーブルの最小拡張

> ⚠️ **本章の「追加列」は origin/main 時点では未実装**。すべて V74.xxx Flyway（§5）で新規追加する設計上の目標スキーマである。既存（origin/main）の `member_payments` は V8.012 のカラムのみを持つ。

### 1.1 `member_payments`（払い手分離・money rail 連結）

既存（V8.012・BIGINT）へ**新規列を追加**（V74.001）。**主キー・既存列は不変**。`grace_period_days` は本テーブルでなく既存 `payment_items.grace_period_days`（V8.010・実在）を引き続き用いる。

| 追加列 | 型 | NULL | 説明 |
|---|---|---|---|
| `payer_user_id` | BIGINT UNSIGNED | YES→将来NOT NULL | **払い手**（実際に決済した人）。論理参照・FKなし・INDEX。NULL は手動記録の移行期のみ許容、新規は必須 |
| `payer_relationship` | VARCHAR(16) | YES | 払い手と受益者の関係スナップショット：`SELF`/`GUARDIAN`/`GUARDIAN_PROXY`（後見切替セッション中の代理払い）/`ADMIN_MANUAL`（監査・表示用） |
| `escrow_transaction_id` | BINARY(16) | YES | F22.1 money rail への連結（Connect 決済時）。手動記録は NULL |
| `membership_subscription_id` | BINARY(16) | YES | 継続課金由来の支払いを親サブスクへ連結 |

- 既存の `user_id` は**受益者（beneficiary）**として意味を固定（ペイウォール・所属判定キー）。
- `existsValidPaidPayment(beneficiaryUserId, paymentItemId)` は不変（`user_id` で引く）。**払い手では引かない**。
- 追加インデックス：`idx_mp_payer (payer_user_id, status)`、`idx_mp_escrow (escrow_transaction_id)`、`idx_mp_subscription (membership_subscription_id)`。

#### `payment_method`（手動入金管理の実用化・V124.001）

会費の手動入金を実用化するため、`payment_method` ENUM に **`CASH`（現金）・`BANK_TRANSFER`（銀行振込）** を追加する（V124.001）。`MANUAL` は「その他／不明」として温存（既存データ互換のため削除しない）。

| 値 | 意味 | 返金 / 再同期 |
|---|---|---|
| `STRIPE` | オンライン自動決済 | **可**（返金 `refundPayment`・再同期 `reconcile` の対象） |
| `CASH` | 現金手渡し（手動記録） | 不可（取り消しで運用） |
| `BANK_TRANSFER` | 銀行振込（手動記録） | 不可（取り消しで運用） |
| `MANUAL` | その他／不明（手動記録の既定値） | 不可（取り消しで運用） |

- 手動記録（`POST payments` / `payments/bulk`）は `CreateManualPaymentRequest.paymentMethod` で手段を選べる。**任意・未指定時は `MANUAL` にフォールバック**。**`STRIPE` 指定は 400 で禁止**（オンライン決済の手動詐称防止・`@AssertTrue`）。手段の訂正は「取り消し＋再記録」で運用（PATCH では手段不変）。
- 返金可否・再同期可否は「`paymentMethod == STRIPE` か」で判定する（`!= STRIPE` は `MANUAL_PAYMENT_NOT_REFUNDABLE` / `STRIPE_PAYMENT_ONLY`）。`MemberPaymentEntity.paymentMethod` 列長は `length=16`（`BANK_TRANSFER`=13文字対応）。
- **クロスドメイン FK は追加しない**（既存 `user_id` の FK は legacy。`payer_user_id` は論理参照のみ）。

### 1.2 `payment_items`（継続/期別・税からくり）

| 追加列 | 型 | NULL | 説明 |
|---|---|---|---|
| `type`（既存 ENUM 拡張） | ENUM | NO | 既存 `ANNUAL_FEE`/`MONTHLY_FEE`/`ITEM`/`DONATION` に **`TERM`** を追加（期別＝有効期限つき単発） |
| `is_recurring` | BOOLEAN | NO | DEFAULT FALSE。継続課金（Stripe Subscription 管理）か |
| `billing_interval` | VARCHAR(8) | YES | `MONTHLY`/`YEARLY`（`is_recurring=true` 時）。`MONTHLY_FEE`/`ANNUAL_FEE` と整合 |
| `term_starts_on` | DATE | YES | `type=TERM` の有効期間開始 |
| `term_ends_on` | DATE | YES | `type=TERM` の有効期間終了 |
| `tax_category` | VARCHAR(16) | YES | **税からくり**：`STANDARD_10`/`REDUCED_8`/`EXEMPT`/`NON_TAXABLE`。NULL=税なし扱い（現挙動） |
| `tax_rate` | DECIMAL(5,4) | YES | 税率（将来計算用）。NULL=未設定 |
| `price_includes_tax` | BOOLEAN | YES | 税込/税抜（総額表示）。NULL=未設定 |

- `tax_*` は**列を置くが今は埋めず・強制せず**（`NoOpTaxPolicy` が既定で税額0を返す）。
- **後方互換（既存クエリ非破壊）**：`tax_*` が NULL の間、`face_amount = amount`（税考慮なし）で**現挙動と完全一致**。`PaymentFeeCalculator` の額面導出は `price_includes_tax==true` のときのみ税抜換算を行い、NULL/未設定では既存どおり `amount` をそのまま額面とする。既存 `PaymentSummaryService` 等の集計は税列を参照しないため影響なし。`tax_*` を実際に埋めるのは将来の国別 `TaxPolicy` 導入時のみ。
- `is_recurring=true` の項目は本機能 P5 で Stripe Subscription を作成する対象。

### 1.3 `connect_accounts`（受領者の税属性・からくり）

F22.1 のテーブル（V72.004）へ列追加。

| 追加列 | 型 | NULL | 説明 |
|---|---|---|---|
| `tax_registration_number` | VARCHAR(20) | YES | 適格請求書発行事業者の登録番号（T番号）。領収書拡張用・onboarding で収集 |
| `tax_status` | VARCHAR(16) | YES | `TAXABLE`（課税事業者）/`EXEMPT`（免税事業者）/NULL（未設定） |

- 暗号化不要（登録番号は公開情報）。NULL 既定で現挙動不変。

---

## 2. 新規テーブル（UuidV7・BINARY(16)）

### 2.1 `membership_subscriptions`（継続課金）

ガワだけの `team_subscriptions`(V9.055) とは別に、**会員（受益者）単位の継続課金**を表す新規テーブル。

```sql
CREATE TABLE membership_subscriptions (
    id BINARY(16) NOT NULL,                          -- UUIDv7
    organization_id BIGINT UNSIGNED NULL,            -- テナント（シャードキー候補）
    payment_item_id BIGINT UNSIGNED NOT NULL,        -- 対象会費項目（論理参照）
    beneficiary_user_id BIGINT UNSIGNED NOT NULL,    -- 受益者（会員）・論理参照
    payer_user_id BIGINT UNSIGNED NOT NULL,          -- 払い手・論理参照
    scope_kind VARCHAR(8) NOT NULL,                  -- TEAM/ORG（受領主体）
    scope_id BIGINT UNSIGNED NOT NULL,
    payee_connect_account_id BINARY(16) NOT NULL,    -- 受領 Connect 口座（論理参照）
    stripe_subscription_id VARCHAR(64) NULL,         -- sub_xxx（Stripe 連携・PoC 成立時）
    stripe_customer_id VARCHAR(64) NULL,             -- cus_xxx（払い手の platform Customer）
    billing_interval VARCHAR(8) NOT NULL,            -- MONTHLY/YEARLY
    billing_anchor_day TINYINT UNSIGNED NULL,        -- ユーザ指定決済日（1-28 等）
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',   -- PENDING/ACTIVE/PAST_DUE/CANCELLED/EXPIRED
    fee_policy_key VARCHAR(40) NOT NULL DEFAULT 'DEFAULT', -- 加入時に解決した手数料パターン（遡及防止の焼き付け・F22.1 fee_policies）
    current_period_start DATE NULL,
    current_period_end DATE NULL,                    -- = 受益者の valid_until 同期
    cancel_at_period_end BOOLEAN NOT NULL DEFAULT FALSE,
    cancel_reason VARCHAR(32) NULL,                  -- 期末解約の由来 USER/PAYER_WITHDRAWAL/ELIGIBILITY_LOST。cancel_at_period_end=false のときは NULL（V279・CMP-261203-1520）
    eligibility_cancel_intent_id BINARY(16) NULL,    -- 適格喪失の期末解約を Stripe へ発行する意図（試行ごとの UUID。発行の前に永続化し DB 確定で NULL。冪等キーの世代）（V281・CMP-261203-1520 検分指摘 S1/S2）
    user_cancel_intent_id BINARY(16) NULL,           -- 利用者の期末解約を Stripe へ発行する意図（UUIDv7。発行の前に永続化し DB 確定で NULL。冪等キー sub-cancel-{意図} の世代）（V283・CMP-261203-2043）
    cancelled_at DATETIME NULL,
    skip_until DATE NULL,                            -- 今月スキップ（pause_collection resumes_at）。NULL=スキップなし。READMEのスキップ機構（§4.5）
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    deleted_at DATETIME NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ms_stripe_sub (stripe_subscription_id),
    KEY idx_ms_beneficiary (beneficiary_user_id, status),
    KEY idx_ms_payer (payer_user_id, status),
    KEY idx_ms_item (payment_item_id),
    KEY idx_ms_org (organization_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

- **クロスドメイン FK なし**（user/team/org/connect_account はすべて論理参照）。
- 退避策（自前バッチ）採用時も同テーブルで運用可：`stripe_subscription_id=NULL`・自前スケジューラが `current_period_end` を見て都度決済。
- `Repository` は `AbstractTenantAwareRepository<MembershipSubscriptionEntity, UUID>`。
- **`fee_policy_key`**: 加入時に `FeePolicyResolver(source_kind=MEMBERSHIP)` で解決した手数料パターンを焼き付け。各サイクルの invoice 固定手数料上書き（README §4.2）はこの値で算出し、料率改定は**新規加入のみに反映**（既存サブスクは固定＝遡及防止・F22.1 README §3.4.2）。
- **`skip_until`（今月スキップ・README §4.5）**: Stripe `pause_collection[behavior=void, resumes_at]` を設定した際の再開予定日を保持。NULL=スキップなし。スキップ月は invoice が **void** されるため `invoice.paid` が発火せず `valid_until` を延ばさない（閲覧も延びない＝ペイウォール無改修で整合）。`status` に専用値は設けず（`ACTIVE` のまま `skip_until` の有無で表現）、解約 `cancel_at_period_end` と独立。再開時は `pause_collection` 解除＋`skip_until` クリア。
- **`cancel_reason`（CMP-261203-1520・V279/V280）**: 期末解約の由来。`USER`＝払い手本人（後見保護者を含む）の明示解約（他の由来で上書きしない）、`PAYER_WITHDRAWAL`＝払い手の退会に伴う予約（退会取消で解除される）、`ELIGIBILITY_LOST`＝受益者がスコープの適格（所属・会員区分・スコープの存続）を失ったための予約（再加入は新規加入。退会取消では戻らない）。CHECK 制約 `chk_ms_cancel_reason`。V280 が既存の予約済み行を埋める（払い手退会の作業行が復旧対象なら `PAYER_WITHDRAWAL`、それ以外は `USER`）。
- **`eligibility_cancel_intent_id`（CMP-261203-1520 検分指摘 S1/S2・V281）**: 適格喪失の期末解約を Stripe へ発行する<b>前</b>に永続化する意図（試行ごとの UUID）。Stripe 成功後に DB 確定が失敗しても意図が残るため、受益者が適格を取り戻したときに Stripe へ `cancel_at_period_end=false` を発行して揃えられる（予告なしの期末解約を防ぐ）。DB 確定（予約の反映）または適格に戻って Stripe を揃えたときに NULL へ戻す。Stripe の冪等キー（`sub-elig-cancel-{意図}`・取り消しは `sub-elig-revert-{意図}`）の世代にもなる。Stripe 失敗後の再試行は同じ意図・同じキーで再送する。追加列のみ（NULL 許容）で旧バイナリは読み書きしない。
- **`user_cancel_intent_id`（CMP-261203-2043・V283）**: 利用者（払い手本人・後見保護者）の期末解約を Stripe へ発行する<b>前</b>に永続化する意図（UUIDv7）。解約 API は「意図の記録（tx1）→ Stripe `cancel_at_period_end=true`（冪等キー `sub-cancel-{意図}`）→ 行ロック下で DB 確定・意図の消去（tx2）」の順で、tx2 が失敗しても意図が残る。再試行は同じ意図・同じキーで送り、`customer.subscription.updated` と日次整合バッチが「意図あり かつ Stripe=予約中」を見て `USER` で確定する。Stripe が予約しないまま 24 時間（`mannschaft.payment.user-cancel.intent-expire-after`・既定 `PT24H`。UUIDv7 の先頭 48 ビットの時刻で判定）を過ぎた意図は日次整合が消す。払い手退会の取消（`prepareRestore`）は残っている意図を振り直す（遅れて届く tx2 を世代違いとして止める）。旧方式の固定キー `sub-cancel-{契約ID}` は使わない。追加列のみ（NULL 許容）で旧バイナリは読み書きしない。
- **状態と skip/cancel の独立**: `status`（PENDING/ACTIVE/PAST_DUE/CANCELLED/EXPIRED）はライフサイクル、`cancel_at_period_end`/`skip_until` は ACTIVE 内の利用者操作。期末解約は期末で `CANCELLED` 遷移、スキップは ACTIVE のまま次サイクル再開（02 §4.3）。

- **`membership_eligibility_reconcile_cursors`（CMP-261203-1520 再検分 SF3・SF-C・V282）**: 適格喪失の日次整合バッチのカーソル（`id` は UUIDv7・固有キー `cursor_key` の UNIQUE でキーごとに 1 行・`last_id BINARY(16) NULL`・`updated_at`）。キーは 2 つ: `ELIGIBILITY_RECONCILE`（未予約の契約の走査。1 回の上限で打ち切った位置＝最後に評価した契約 ID）と `ELIGIBILITY_RECONCILE_RESERVED`（予約中の契約の突き合わせ。期限・Stripe の連続失敗で打ち切ったときだけ位置が残る）。翌回はその次から評価し、末尾まで読み切ったら NULL（先頭から）に戻す。既存の設定表・ShedLock 表は値を保持できないため専用の最小表を足した。再計算可能で、落としてもデータ喪失の影響はない。

### 2.2 `payment_requests`（協会→加盟チーム請求）

```sql
CREATE TABLE payment_requests (
    id BINARY(16) NOT NULL,                          -- UUIDv7
    organization_id BIGINT UNSIGNED NOT NULL,        -- テナント（請求元の協会）
    issuer_scope_kind VARCHAR(8) NOT NULL,           -- ORG（将来 TEAM 内請求も）
    issuer_scope_id BIGINT UNSIGNED NOT NULL,        -- 請求元 ID
    payer_scope_kind VARCHAR(8) NOT NULL,            -- TEAM（請求先）
    payer_scope_id BIGINT UNSIGNED NOT NULL,         -- 請求先チーム ID
    payee_connect_account_id BINARY(16) NOT NULL,    -- 着金先（協会の Connect 口座・論理参照）
    title VARCHAR(120) NOT NULL,
    description VARCHAR(1000) NULL,
    face_amount INT UNSIGNED NOT NULL,               -- 額面（円整数）
    currency CHAR(3) NOT NULL DEFAULT 'JPY',
    tax_category VARCHAR(16) NULL,                   -- 税からくり（NULL=税なし）
    due_date DATE NOT NULL,                          -- 支払期限
    status VARCHAR(12) NOT NULL DEFAULT 'DRAFT',     -- DRAFT/SENT/VIEWED/PROCESSING/PAID/OVERDUE/CANCELLED
    current_payment_attempt_id BINARY(16) NULL,      -- 実行中の決済試行（論理参照）
    escrow_transaction_id BINARY(16) NULL,           -- 支払い時に money rail へ連結
    confirmable_notification_id BIGINT UNSIGNED NULL,-- 配信した確認必須通知（論理参照）
    superseded_by_id BINARY(16) NULL,                -- CANCELLED 後の再請求で新請求を指す（再発行の追跡）
    sent_at DATETIME NULL,
    viewed_at DATETIME NULL,
    paid_at DATETIME NULL,
    created_by BIGINT UNSIGNED NULL,                 -- 発行者（論理参照）
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    deleted_at DATETIME NULL,
    PRIMARY KEY (id),
    KEY idx_pr_payer (payer_scope_kind, payer_scope_id, status),
    KEY idx_pr_issuer (issuer_scope_kind, issuer_scope_id),
    KEY idx_pr_org (organization_id),
    KEY idx_pr_due (status, due_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

- escrow 側は `payer_scope_kind=TEAM`/`payee_kind=ORG`。V72.005 の per-column CHECK（`payer_scope_kind IN (USER,TEAM,ORG)`・`payee_kind IN (USER,TEAM,ORG)`）が**この組み合わせを禁じていない**ため、ALLOW の意味で**スキーマ改修なしに表現可能**（§3 の組み合わせ表・複合 CHECK 追加案を参照）。
- `OVERDUE` 遷移は @Scheduled バッチ（ShedLock）が `status IN (SENT,VIEWED) AND due_date < CURDATE()` を更新。
- **1請求＝1チームの全額支払い**を原則とする（部分支払いは扱わない＝単一 destination charge で全額）。協会側の「回収率」は**加盟チーム数に対する PAID 件数**で集計（請求ごとに status を数える）。
- **再請求**：誤キャンセル後は**新しい `payment_requests` 行を発行**し、旧 CANCELLED 行の `superseded_by_id` に新行を指す。チーム側 UI は superseded 済みの旧請求を「無効（新請求あり）」と表示し二重支払いを防ぐ。

### 2.2a `payment_request_payment_attempts`（協会請求の決済試行）

`payment_requests.current_payment_attempt_id` は実行中の試行だけを参照する。`payment_request_payment_attempts` は UUIDv7 を主キーとして、request、organization、payer、client key hash、Stripe idempotency key、PaymentIntent、escrow、開始前 status、試行 status を保存する。生の Idempotency-Key と client secret は永続化しない。request/key hash、Stripe key、PaymentIntent、escrow はそれぞれ UNIQUE とし、webhook と再送を一意に収束させる。

試行 status は `CREATING`、`REQUIRES_ACTION`、`SUCCEEDED`、`FAILED`。request status の `PROCESSING` は未収だが overdue バッチの対象外である。

### 2.3 非後見第三者への直接代理払い

第三者への直接grant・招待は、金銭的圧力、いじめ、招待スパム、関係性の露出を避けるため提供しない。支払者権原は本人、承認済み保護者・後見人、管理者手動記録に限定する。援助制度は将来、組織管理の補助・免除・クレジットとして別モデルで設計する。

### 2.5 `team_payment_advances`（協会請求の立替/精算記録・payer=TEAM 案3）

協会→チーム請求（§6）を**チーム ADMIN 個人の Stripe Customer で立替課金**（案3・README §6.3）した事実と、後にチームから精算された事実を記録する。新規・UUIDv7・テナント表。

```sql
CREATE TABLE team_payment_advances (
    id BINARY(16) NOT NULL,                          -- UUIDv7
    organization_id BIGINT UNSIGNED NULL,            -- テナント（シャードキー候補）
    team_id BIGINT UNSIGNED NOT NULL,                -- 立替の主体チーム（論理参照）
    payer_user_id BIGINT UNSIGNED NOT NULL,          -- 立替えた ADMIN 個人（論理参照）
    escrow_transaction_id BINARY(16) NULL,           -- F22.1 money rail への連結（論理参照）
    payment_request_id BINARY(16) NULL,              -- 対象の協会請求（論理参照）
    advanced_amount INT UNSIGNED NOT NULL,           -- 立替額（円整数・払い手が課金された請求額）
    currency CHAR(3) NOT NULL DEFAULT 'JPY',
    advanced_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,  -- 立替（協会請求支払い）日時
    settlement_status VARCHAR(12) NOT NULL DEFAULT 'PENDING', -- PENDING/SETTLED（チームからの精算状態）
    settled_at DATETIME NULL,                         -- 精算完了日時
    settled_confirmed_by BIGINT UNSIGNED NULL,        -- 精算を確認した者（チーム ADMIN・論理参照・F04.9 確認）
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    deleted_at DATETIME NULL,
    PRIMARY KEY (id),
    KEY idx_tpa_team (team_id, settlement_status),
    KEY idx_tpa_payer (payer_user_id),
    KEY idx_tpa_org (organization_id),
    KEY idx_tpa_request (payment_request_id),
    CONSTRAINT chk_tpa_settlement CHECK (settlement_status IN ('PENDING','SETTLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

- **クロスドメイン FK なし**（team/user/escrow/payment_request はすべて論理参照）。`escrow_transaction_id`/`payment_request_id` も payment ドメイン内だが、立替記録は監査証跡として保持し連鎖削除を避けるため論理参照とする。
- **実装同期（P7 第一波・2026-06-05）:** `payment_request_id` に `UNIQUE KEY uk_tpa_request` を付与した（**1請求＝1立替の冪等＝二重起票の物理防止**）。MySQL は UNIQUE の NULL 重複を許すため、`payment_request_id IS NULL` の記録（手動立替等）は UNIQUE の対象外で支障なし。冪等はアプリ層（`findByPaymentRequestId` 先行チェック）＋本 UNIQUE の二重防御。
- **フロー**: 協会請求支払い時（02 §7・payer=TEAM）に `PENDING` で起票（`payer_user_id`＝操作 ADMIN・`team_id`＝請求先チーム・`advanced_amount`＝課金額）。後にチームから精算されたら、**F04.9 確認必須通知**で精算確認を取り `settlement_status=SETTLED`・`settled_at`・`settled_confirmed_by` を記録。
- **領収書はチーム名義**（destination charge＋`on_behalf_of`＝役務提供者は協会・支払元名義はチーム名）。
- `Repository` は `AbstractTenantAwareRepository<TeamPaymentAdvanceEntity, UUID>`。
- チーム ADMIN 閲覧/確認画面は 04 §1。チーム残高直接払い（案2）は将来候補ゆえ本テーブルは案3（立替）前提（README §6.4）。

### 2.4 後見切替の年齢ポリシーは新規テーブル不要（からくりは code 解決）

後見切替のしきい値（国別）は **`GuardianshipAgePolicy`（code・戦略）** で `users.country_code`＋`birthDate` から解決し、**新規テーブルを要しない**（税 `TaxPolicy` と同型）。既定 `JapanGuardianshipAgePolicy` を bundle、未対応国は満13歳フォールバック。
- **将来拡張（任意）**：運用で国別しきい値を外部調整したくなった場合のみ、マスタ表 `guardianship_age_policies`（`country_code` 自然キー＝CLAUDE.md「マスタテーブル例外」・UUIDv7 不要）を追加し code 既定を上書きする。初期スコープでは作らない。

---

## 3. F22.1 escrow 側の前提（本機能の依存・別PRで F22.1 に実装）

本機能は以下が F22.1 P2-b/P2-e で整うことを前提とする（**本書では定義せず、依存として明記**）。

| 項目 | F22.1 側の状態 | 本機能の依存 |
|---|---|---|
| `escrow_transactions.face_amount`（INT UNSIGNED） | ✅ 実装済（V73.003・main） | 手数料折半計算の基準 |
| `escrow_transactions.capture_mode`（MANUAL/AUTOMATIC） | ✅ 実装済（V73.003・main） | 会費は `AUTOMATIC`（即時） |
| `EscrowSourceKind.MEMBERSHIP` | ✅ 実装済（V73.003・main） | 会費の source_kind |
| `ConnectChargeService`（authorize/capture/refund） | ✅ 実装済（P2-a/b/c・main） | 共通送金基盤 |
| `ConnectChargeService.charge(MembershipChargeCommand)`（即時 AUTOMATIC） | ✅ 本機能 P1 Wave0 で追加（2026-06-03） | 会費の即時 charge |
| `PaymentFeeCalculator`（手数料一元化） | ✅ 実装済（main・定数 0.025/0.05） | 折半計算（散在禁止・流用必須） |
| `fee_policies`/`fee_policy_assignments`/`escrow_transactions.fee_policy_key`／`FeePolicyResolver`（手数料ランク化） | ⏳ **F22.1 P2-f（本軍議で正典化・実装未着手）** | 会費・参加費の手数料パターン解決（DEFAULT で従来一致・遡及防止）。本機能 `membership_subscriptions.fee_policy_key` はこれに連結 |

> F22.1 P2-b/c は **main 済**（V73.003 でスキーマ・enum、`ConnectChargeService.authorize/capture/refund`・`PaymentFeeCalculator` 実装済）。会費が要する即時 `charge()` メソッドのみが欠けていたため、**F08.9 P1 Wave0 で escrow ドメインに追加**した（既存 authorize/capture は無改変・差分最小化で F22.1 並行作業との衝突を回避）。
> **手数料ランク化（F22.1 P2-f）は本軍議で正典化・実装未着手**: `PaymentFeeCalculator` は定数（0.025/0.05）撤廃→policy 注入へ改修予定（DEFAULT で既存挙動不変）。本機能の `membership_subscriptions.fee_policy_key`・各 invoice の固定手数料上書きはこの policy 値で算出する（README §4.2・F22.1 README §3.4）。

### 3.1 source_kind × scope の許可マッピング（整合性保証）

escrow の payer/payee 組み合わせは source_kind ごとに意味が決まる。DB の per-column CHECK は値域のみを縛るため、**source_kind に応じた組み合わせはアプリ層で検証**し、加えて防御的な複合 CHECK を V74 で追加する。

| source_kind | payer_scope_kind | payee_kind | 用途 |
|---|---|---|---|
| `MEMBERSHIP` | `USER` | `TEAM` / `ORG` | 会費（会員→チーム/組織） |
| `MEMBERSHIP`（協会請求） | `TEAM`（設計目標）／実装は `USER` | `ORG` | 協会→加盟チーム請求 |
| `RECRUITMENT`（F22.1） | `USER` | `USER`/`TEAM`/`ORG` | 謝礼 |

```sql
-- V74 で escrow_transactions に防御的複合 CHECK を追加（F22.1 と要調整）
CONSTRAINT chk_et_membership_payee
  CHECK (source_kind <> 'MEMBERSHIP' OR payee_kind IN ('TEAM','ORG'))
```
> 既存 V72.005 は組み合わせを**禁じていない**ので「協会→チーム請求（payer=TEAM/payee=ORG）」は現状スキーマで表現可能。複合 CHECK は誤起票の防御であり、追加は F22.1 側テーブルへの ALTER ゆえ F22.1 P2 と調整する。
>
> **実装同期（P7 第一波・2026-06-05）— escrow payer は `USER` で記録する:** 協会請求の money rail は consume 専用の
> `ConnectChargeService.charge(MembershipChargeCommand)`（無改変）へ橋渡しする。`charge()` は escrow を
> **`source_kind=MEMBERSHIP`・`payer_scope_kind=USER`（＝操作したチーム ADMIN 個人＝案3 の実際の Stripe Customer）**で
> 焼く（ハードコード）。よって本表の「協会請求 payer=TEAM」は**設計上の意味**であり、実 escrow 行の `payer_scope_kind` は
> `USER`（ADMIN）となる。これは案3（README §6.3「課金主体＝個人 Customer／請求主体＝チーム」）と整合し、業務上の
> 「請求主体＝チーム」は `payment_requests.payer_scope`（=TEAM）＋ `team_payment_advances.team_id` が担保する。
> `EscrowSourceKind` への新値追加（例 `ASSOCIATION_BILLING`）は (a) `source_kind` が VARCHAR(12) で長い値が載らない・
> (b) `charge()` が `MEMBERSHIP` をハードコードするため新値は死蔵・(c) F22.1 escrow テーブルの CHECK ALTER が必要——の
> 3 点から**採らず**、`MEMBERSHIP` を再利用する（`MembershipPaymentCaptureListener` は member_payments 不在で安全に no-op）。
> escrow `source_id` には**請求先 `team_id`** を渡す（payment_request の UUID は BIGINT の `source_id` に載らないため。
> 二重支払いの一次防御は `payment_requests.status` ゲート＋ `team_payment_advances.payment_request_id` UNIQUE＋ Stripe
> Idempotency-Key で担保し、`charge()` の `(source_kind, source_id)` 冪等は backstop）。

---

## 4. ER 図（論理）

```
users(既存)
  ├─(論理)─ memberships(既存: 受益者の所属)
  ├─(論理)─ parental_consent_links(F01.9) ─┐  後見＝代理払いの権原
  ├─(論理)─ user_care_links(F03.12) ───────┤  （保護者リンク）

payment_items(拡張: TERM/recurring/tax)
  ├─(論理)─ member_payments(拡張: payer_user_id/escrow_transaction_id/subscription_id)
  │              └─(論理)─ escrow_transactions(F22.1: source_kind=MEMBERSHIP)
  │                            ├─ ledger_entries(F22.1)
  │                            └─ refunds(F22.1)
  ├─(論理)─ membership_subscriptions(新) ──(論理)── stripe Subscription
  ├─(論理)─ content_payment_gates(既存: ペイウォール・受益者キー)
  └─(論理)─ *_access_requirements(既存)

payment_requests(新: 協会→チーム)
  ├─(論理)─ escrow_transactions(F22.1: payer=TEAM/payee=ORG)
  ├─(論理)─ team_payment_advances(新: 立替/精算・案3)─(論理)─ confirmable_notifications(F04.9: 精算確認)
  └─(論理)─ confirmable_notifications(F04.9: 配信・督促)

team_payment_advances(新: 案3 立替/精算)
  ├─(論理)─ escrow_transactions(F22.1: payer=TEAM/payee=ORG)
  └─(論理)─ payment_requests(対象請求)

fee_policies(F22.1: 手数料パターン・率%＋固定額) ─(論理・焼付)─ escrow_transactions.fee_policy_key
  └─(論理)─ membership_subscriptions.fee_policy_key

connect_accounts(F22.1・拡張: tax_registration_number/tax_status)
```

- 物理 FK は**同一ドメイン内のみ**（例：将来 `membership_subscription_invoices` を作る場合は subscription に CASCADE 可）。図中「(論理)」はすべて FK なし・INDEX のみ。

---

## 5. Flyway 計画

> **採番注意**（[[feedback_migration_version_collision]]）：origin/main 最大は **V73.003**（2026-06-03）。新規は **V74.xxx 系**を予定するが、**番号はマージ直前に origin/main 最大の次へ確定**する（並行PRと衝突するため）。from-scratch 番人テストで検知させる。

| 版（予定） | 内容 |
|---|---|
| `V74.001__alter_member_payments_add_payer.sql` | 履歴migration。払い手分離列等を追加（grant参照列は V218 で撤去） |
| `V74.20260605130020__alter_payment_items_add_recurring.sql`（**P5 第一波・実装済 2026-06-05**） | **継続課金列のみ**：`is_recurring`/`billing_interval` 追加（タイムスタンプ式採番）。`type` ENUM の `TERM`／`term_*`／`tax_*` は別スコープゆえ後続波で追加（本波には含めない） |
| `V74.002__alter_payment_items_add_term_tax.sql`（TERM/税は後続波・未着手） | `type` ENUM に `TERM` 追加／`term_starts_on`/`term_ends_on`/`tax_category`/`tax_rate`/`price_includes_tax` 追加（採番はマージ直前にタイムスタンプ式で確定） |
| `V74.003__alter_connect_accounts_add_tax.sql` | `tax_registration_number`/`tax_status` 追加（F22.1 テーブルへの追記・要 F22.1 側調整） |
| `V74.20260605130010__create_membership_subscriptions.sql`（**P5 第一波・実装済 2026-06-05**） | 継続課金テーブル（UUIDv7・`fee_policy_key`・`skip_until`・`face_amount`/`currency` price-lock 含む）。タイムスタンプ式採番（origin/main 最大 `V74.20260605120020` の後にソート） |
| `V74.20260605120010__create_payment_requests.sql`（**P7 第一波・実装済 2026-06-05**） | 協会請求テーブル（UUIDv7）。タイムスタンプ式採番（origin/main 最大 `V74.20260605000020` の後にソート） |
| `V74.006__create_payment_proxy_grants.sql`（履歴・変更禁止） | 旧第三者代理払い許可テーブル。V218 で撤去 |
| `V218.20260919101733__remove_payment_proxy_grants.sql` | 非後見第三者grantの参照列2本とテーブルを前進削除 |
| `V74.20260605120020__create_team_payment_advances.sql`（**P7 第一波・実装済 2026-06-05**） | 立替/精算記録テーブル（UUIDv7・案3・§2.5）。`payment_request_id` に UNIQUE（1請求＝1立替の冪等） |
| `V124.001__alter_member_payments_extend_payment_method.sql`（**手動入金管理の実用化・実装済**） | `member_payments.payment_method` ENUM に `CASH`/`BANK_TRANSFER` 追加（`STRIPE`/`MANUAL` は不変）。採番は origin/main 最大の次（確認時 V123 → V124） |

> **採番方式の改定（2026-06-05）:** 当初 `V74.004/005` 等の連番を予定したが、並行 PR との衝突を避けるため
> origin/main で既に採用済みのタイムスタンプ式（`V74.YYYYMMDDhhmmss`）に統一した。P7 第一波の 2 本は
> origin/main 最大 `V74.20260605000020` の直後にソートされる `V74.20260605120010/120020` で確定（[[feedback_migration_version_collision]]）。

> **proxy scope `PAYMENT` は DDL 不要**（§6）: 代理払いの組織代理経路は `proxy_input_consent_scopes.feature_scope`（VARCHAR(64)・V18.011・CHECK なし）に enum 値 `PAYMENT` を1つ足すだけで成立する。新規 migration・列追加は不要（enum 定数追加のみ）。

- ENUM 拡張（`payment_items.type` への `TERM`）は MySQL の `MODIFY COLUMN` で実施。H2 テスト互換に留意（[[project_mysql_reserved_word_column_fix]] と同様、ddl-auto:create テストで enum 文字列長/予約語に注意）。

---

## 6. GDPR・退会・暗号化

- **payer_user_id／beneficiary_user_id** は退会時、`user_id` の匿名化方針に従う（投稿・履歴・統計は残し PII のみ消去）。`member_payments`・`membership_subscriptions`・`team_payment_advances` は**金銭記録**ゆえ物理削除せず、ユーザー参照を NULL 化せずに匿名化（会計・税務保持義務）。`team_payment_advances`（立替/精算）は退会後も保持し、PENDING のまま残る立替は退会者の表示名のみ匿名化（精算確認の対象＝チームに帰属する金銭事実は消さない）。保持期間は F12.3／F09.18 の方針に整合（決済 payload 30日・to_address 13ヶ月・メタ7年相当を踏襲・§税務確定で再調整）。
- **後見切替セッション**の代理操作は `proxy_input_records`（F14.1）に記録。退会・年齢到達（中学進学）で切替権原は自動失効（`users.status` 連動・F14.1 の DECEASED/RELOCATED 失効と同型）。
  - **是正（P3c・2026-06-05）**：後見切替は紙の同意書（`proxy_input_consents`）を伴わないステートレス代理のため、`proxy_input_records.proxy_input_consent_id` を **NULLABLE 化**（V74.010）した。後見切替由来の記録は `proxy_input_consent_id=NULL`・`input_source='GUARDIANSHIP_SWITCH'`（新 enum 値・`input_source` は VARCHAR(32)・CHECK なしゆえ DDL 追加不要）・`feature_scope='PAYMENT'`・`target_entity_type='GUARDIANSHIP_SWITCH'`・`target_entity_id=childUserId` で追記する。FK は NULL を参照整合性チェックから除外するため支障なし。既存の紙運用（F14.1）の記録は従来どおり consent_id を持つ。
- **退会時の失効**：外部Stripe通信をDBトランザクション内へ持ち込まない。DBを先に終端化し、専用作業行と再試行バッチでStripeを収束させる。
  1. 当該ユーザーが受益者の `ACTIVE` / `PAST_DUE` 契約だけを即時 `CANCELLED` にし、`membership_beneficiary_withdrawal_cancellations` に作業行を保存してから Stripe Subscription を即時 cancel する。Stripe失敗・処理途中停止は同じ退会attempt由来の冪等キーで再試行する。他の受益者の契約は変更しない。退会取消後も有料契約を自動復旧せず、再加入は本人の明示操作とする。
  2. 当該ユーザーが払い手の契約は従来どおり期末解約を予約し、利用期間を即時に奪わない。
  3. 当該ユーザー関連の代理権スコープ `PAYMENT`（`proxy_input_consent_scopes.feature_scope='PAYMENT'` の同意行）を失効（F14.1 の scope 行失効と同型。**scope は VARCHAR に値1つ追加で実現＝専用テーブル/列なし**・§3.3 是正）
  4. 払い手が抜けた継続課金は受益者へ「支払者不在」を通知（別の払い手に切替を促す）
  - バッチ（日次）は**取りこぼしの掃き取り**（二重防御）であって主経路ではない。順序は user 失効より先に下流（subscription・代理権スコープ）を倒し、不整合を残さない。
- `connect_accounts.tax_registration_number` は公開情報ゆえ暗号化不要。会員 PII（氏名等）は領収書生成時に既存の暗号化済み `users` から都度復号（保存しない）。

---

## 6.5 受益者制限設定 `payment_beneficiary_settings`（会員のみ／応援者可）

会費の**受益者を会員(MEMBER)のみに限定するか**をチーム/組織ごとに保持する（1スコープ1行・`V130.001`）。

| 列 | 型 | 説明 |
|---|---|---|
| `id` | `BINARY(16)` | UUIDv7 主キー（原則6）|
| `team_id` | `BIGINT NULL` | チームスコープ（org とは排他・FK なし・UNIQUE）|
| `organization_id` | `BIGINT NULL` | 組織スコープ（team とは排他・FK なし・UNIQUE）|
| `beneficiary_member_only` | `BOOLEAN NOT NULL DEFAULT TRUE` | **既定 ON＝会員のみ（純 SUPPORTER 除外）**。OFF で応援者も受益者可 |
| `created_at`/`updated_at` | `DATETIME(6)` | |

- `CHECK (team_id XOR organization_id)` でスコープ排他を保証。
- **設定行が無いスコープは既定 `true`（会員のみ）として扱う**（後方互換・`PaymentBeneficiarySettingService.isMemberOnly` が行無し時 true）。
- 受益者判定（`MemberPaymentService.isBeneficiaryMember`・AC-6）はこの設定で分岐する（03_security §2 / 受益者合成ロジック）:
  - `memberOnly=false`: 従来 `AccessControlService.isMemberOrDescendant(..., false)`（TEAM は SUPPORTER 許容・ORG は配下 SUPPORTER 除外）。
  - `memberOnly=true`（既定）: TEAM=`hasRoleOrAbove(.., "MEMBER")`（priority で SUPPORTER 除外）／ORG=`hasRoleOrAbove(.., "MEMBER") || isInOrgDistributionAudience(.., false)`（組織直接/配下チームの MEMBER を許容・純 SUPPORTER 除外）。
- 設定 API（ADMIN 必須）: `GET|PUT /api/v1/teams/{id}/payment-beneficiary-setting`・`GET|PUT /api/v1/organizations/{id}/payment-beneficiary-setting`。

---

## 7. 整合性・アプリ層保証（クロスドメイン FK の代替）

物理 FK を張らない代わりにアプリ層で保証する不変条件：

1. `member_payments.payer_user_id` は実在 user（決済時に検証）。
2. `member_payments` の受益者×項目の有効重複は `existsValidPaidPayment` で防止（既存）。
3. `membership_subscriptions.payee_connect_account_id` は `onboarding_status=READY` を起票前に確認。
4. `payment_requests` の payer(TEAM)/payee(ORG) は加盟関係（`memberships` or 組織-チーム関係）を発行時に検証。
5. 代理払いは §3.3 の権原（保護者リンク／本人／ADMIN手動）のいずれかを決済時に必須検証（03_security §2）。
