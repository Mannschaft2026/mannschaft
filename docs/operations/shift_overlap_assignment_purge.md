# シフトの重なり割当の一回きり削除 Runbook（CMP-261125-2115）

## 1. 目的

同じシフト表の中で、同じ人が時間の重なる 2 つ以上の枠に割り当てられている既存データを、一回だけ片付ける。
新しい割当は CMP-261125-2115 の規則（409 `SHIFT_042`）で拒否されるようになったので、残っているのは規則の導入前に入ったものだけである。

マスター裁定:

| 裁定 | 内容 |
|---|---|
| R1 | 重なりの判定は**同じシフト表の中だけ**。別のシフト表・別チームとは突き合わせない |
| R2 | 既存の重なり割当は削除する |
| R3 | 削除するのは**未来日（`slot_date >= 実行日（JST）`）かつ ARCHIVED 以外のシフト表**だけ。過去日・ARCHIVED は記録だけ残す |
| R4 | 予算消化（PLANNED）と ToDo は正規の Service を通して片付ける。CONFIRMED（締め済み）の予算消化は触らず、件数を記録する |
| R5 / M5 | 周知は本 Runbook で管理者へ行う。アプリ内の通知は出さない |
| R5 / M6 | OPEN の変更依頼は EXPIRED にする |

## 2. 対象システム

- 入口（管理用の一回きりバッチ。`@Scheduled` なし・起動時 Runner なし）
  - 削除: `shift-overlap-assignment-purge-once`（`ShiftOverlapAssignmentPurgeBatchService#purge`）
  - 復元: `shift-overlap-assignment-restore-once`（`ShiftOverlapAssignmentPurgeBatchService#restore`）
- 本体: `ShiftOverlapAssignmentPurgeService`（走査）、`ShiftOverlapAssignmentPurgeWorker`（シフト表ごとのトランザクション）
- 記録表: `shift_overlap_assignment_purges`（`V277.20261202030245`。1 行 = 外した（外すはずだった）（枠, ユーザー）1 組。`UNIQUE(slot_id, user_id)`）
- 書き換える表: `shift_slots.assigned_user_ids`（と `version`）、`shift_assignments`、`shift_swap_requests`、`shift_change_requests`、
  `shift_budget_consumptions` / `shift_budget_allocations`（`ShiftBudgetAssignmentRemovalService` 経由）、`todos`（`ShiftSlotTodoCancelService` 経由）

### どれを残し、どれを外すか

- （シフト表, ユーザー）ごとに、**先に割り当てられた枠を残し、後から入った枠を外す**。
- 割当時刻 = 履歴 `shift_assignments` の REVOKED 以外・`deleted_at IS NULL` の行の最小時刻。行の時刻は `created_at`、ただし CONFIRMED 行は `updated_at` と比べて遅い方（自動割当の確定行の `created_at` は提案の時刻のため）。履歴が無ければ枠の `created_at`。同じ時刻なら `slot_id` の小さい方を残す。
- 割当時刻の昇順に枠を見て、すでに残すと決めた枠と重なれば外し、重ならなければ残す（区間の貪欲法）。A-B と B-C が重なり A-C が重ならない連鎖では、B が最古でなければ B だけを外す。
- 重なりは半開区間で判定する（15:00 終了と 15:00 開始は重ならない）。日またぎ（`ends_next_day`、または `end_time <= start_time`）は翌日まで延ばす。論理削除済みの枠・シフト表は対象外。

### 外したときに行うこと（PURGED）

| 対象 | 扱い |
|---|---|
| 枠の割当 JSON | その人だけを外す（順序は保つ）。空になれば NULL。`version` が 1 進み、古い画面からの操作は 409 になる |
| 割当履歴 `shift_assignments` | その（枠, 人）の REVOKED 以外の行を REVOKED にする |
| 交代依頼 `shift_swap_requests` | その枠でその人が**申請者**の PENDING / ACCEPTED / OPEN_CALL / CLAIMED を CANCELLED にする。受諾側は触らない |
| 変更依頼 `shift_change_requests` | その枠でその人が出した OPEN を EXPIRED にする（`version` +1） |
| 予算消化 | PLANNED を `ShiftBudgetAssignmentRemovalService` 経由で取消（`consumed_amount` の減算・監査ログ。理由 `USER_UNASSIGNED`）。CONFIRMED は触らず件数を `consumptions_confirmed_left` に記録 |
| 個人 ToDo | その枠に紐づくその人の OPEN / IN_PROGRESS を `ShiftSlotTodoCancelService` 経由で CANCELLED にする |

過去日・ARCHIVED（RECORDED_ONLY）は、上のどれにも触らず記録だけ残す（`recorded_only_reason` = `PAST_DATE` / `ARCHIVED`）。

---

## 3. 事前確認

### 3.1 MySQL のバージョンが 8.0.14 以上であること

検出 SQL と本処理は `JSON_TABLE` と、`JSON_TABLE` の中で外側の列を参照する書き方（8.0.14 以上）を使う。docker-compose の `mysql:8.0` は浮動タグなので、本番の実体で確かめる。

```sql
SELECT VERSION();  -- 8.0.14 以上であること（例: 8.0.36）。満たさなければ実行しない
```

### 3.2 前提のデプロイ

- CMP-261125-2115 の 409 `SHIFT_042`（新しい重なりの拒否）が**すべての Pod に行き渡ってから**実行する。古い Pod が残っていると、実行後に新しい重なりが入りうる。
- migration `V277.20261202030245__create_shift_overlap_assignment_purges.sql` が適用済みであること。

```sql
SELECT version, success FROM flyway_schema_history WHERE version = '277.20261202030245';  -- success = 1
SELECT COUNT(*) FROM shift_overlap_assignment_purges;  -- 初回は 0
```

### 3.3 事前の件数集計（読み取りだけ）

以下はすべて SELECT だけで、データを変えない。結果を控え、マスターへの報告と事後の照合に使う。
`@today` には実行日（JST）を入れる。

```sql
SET @today = DATE(CONVERT_TZ(UTC_TIMESTAMP(), '+00:00', '+09:00'));  -- 実行日（JST）
```

**(a) 重なっている組の一覧**（同じシフト表・同じ人・時間の重なる 2 枠）

```sql
WITH au AS (
  SELECT s.id AS slot_id, s.schedule_id, sc.team_id, sc.status AS schedule_status, s.slot_date, jt.user_id,
         TIMESTAMP(s.slot_date, s.start_time) AS st,
         TIMESTAMP(s.slot_date, s.end_time)
           + INTERVAL IF(s.ends_next_day OR s.end_time <= s.start_time, 1, 0) DAY AS en
  FROM shift_slots s
  JOIN shift_schedules sc ON sc.id = s.schedule_id AND sc.deleted_at IS NULL
  CROSS JOIN JSON_TABLE(s.assigned_user_ids, '$[*]' COLUMNS (user_id BIGINT UNSIGNED PATH '$')) jt
  WHERE s.deleted_at IS NULL AND JSON_TYPE(s.assigned_user_ids) = 'ARRAY')
SELECT a.team_id, a.schedule_id, a.schedule_status, a.user_id,
       a.slot_id AS slot_a, a.st AS a_start, a.en AS a_end,
       b.slot_id AS slot_b, b.st AS b_start, b.en AS b_end
FROM au a JOIN au b
  ON a.schedule_id = b.schedule_id AND a.user_id = b.user_id
 AND a.slot_id < b.slot_id AND a.st < b.en AND b.st < a.en      -- 半開区間。接するだけは除く
ORDER BY a.team_id, a.schedule_id, a.user_id, a.st;
```

**(b) 集計: シフト表の状態 × 過去日／未来日ごとの組数**（R3 の削除対象は「未来日かつ ARCHIVED 以外」）

```sql
WITH au AS (
  SELECT s.id AS slot_id, s.schedule_id, sc.status AS schedule_status, s.slot_date, jt.user_id,
         TIMESTAMP(s.slot_date, s.start_time) AS st,
         TIMESTAMP(s.slot_date, s.end_time)
           + INTERVAL IF(s.ends_next_day OR s.end_time <= s.start_time, 1, 0) DAY AS en
  FROM shift_slots s
  JOIN shift_schedules sc ON sc.id = s.schedule_id AND sc.deleted_at IS NULL
  CROSS JOIN JSON_TABLE(s.assigned_user_ids, '$[*]' COLUMNS (user_id BIGINT UNSIGNED PATH '$')) jt
  WHERE s.deleted_at IS NULL AND JSON_TYPE(s.assigned_user_ids) = 'ARRAY')
SELECT a.schedule_status,
       IF(GREATEST(a.slot_date, b.slot_date) >= @today, 'FUTURE', 'PAST') AS later_slot_side,
       COUNT(*) AS pairs,
       COUNT(DISTINCT a.schedule_id) AS schedules,
       COUNT(DISTINCT a.user_id) AS users
FROM au a JOIN au b
  ON a.schedule_id = b.schedule_id AND a.user_id = b.user_id
 AND a.slot_id < b.slot_id AND a.st < b.en AND b.st < a.en
GROUP BY a.schedule_status, later_slot_side
ORDER BY a.schedule_status, later_slot_side;
```

組数は「重なっている 2 枠の組」の数で、外す枠の数とは一致しない（連鎖では 2 組で 1 枠だけ外す）。

**(c) 重なりに関わる予算消化の状態**（CONFIRMED は触らず手動確認に回る）

```sql
WITH au AS (
  SELECT s.id AS slot_id, s.schedule_id, jt.user_id,
         TIMESTAMP(s.slot_date, s.start_time) AS st,
         TIMESTAMP(s.slot_date, s.end_time)
           + INTERVAL IF(s.ends_next_day OR s.end_time <= s.start_time, 1, 0) DAY AS en
  FROM shift_slots s
  JOIN shift_schedules sc ON sc.id = s.schedule_id AND sc.deleted_at IS NULL
  CROSS JOIN JSON_TABLE(s.assigned_user_ids, '$[*]' COLUMNS (user_id BIGINT UNSIGNED PATH '$')) jt
  WHERE s.deleted_at IS NULL AND JSON_TYPE(s.assigned_user_ids) = 'ARRAY'),
pairs AS (
  SELECT a.slot_id, a.user_id FROM au a JOIN au b
    ON a.schedule_id = b.schedule_id AND a.user_id = b.user_id AND a.slot_id <> b.slot_id
   AND a.st < b.en AND b.st < a.en
  GROUP BY a.slot_id, a.user_id)
SELECT c.status, COUNT(*) AS consumptions, SUM(c.amount) AS amount
FROM pairs p
JOIN shift_budget_consumptions c ON c.slot_id = p.slot_id AND c.user_id = p.user_id AND c.deleted_at IS NULL
GROUP BY c.status;
```

**(d) 予算の不変条件（実行前の基準）**: 割当ごとに `consumed_amount` と有効な消化行の合計が一致していること。実行後にも同じ SQL で確かめる。

```sql
SELECT a.id, a.consumed_amount, COALESCE(SUM(c.amount), 0) AS live_sum
FROM shift_budget_allocations a
LEFT JOIN shift_budget_consumptions c
  ON c.allocation_id = a.id AND c.status <> 'CANCELLED' AND c.deleted_at IS NULL
WHERE a.deleted_at IS NULL
GROUP BY a.id, a.consumed_amount
HAVING a.consumed_amount <> live_sum;  -- 実行前に出ていた行は、本処理と無関係の既存の乖離として控える
```

集計の結果をマスターへ報告し、実行の Go を得てから 4 章へ進む。

---

## 4. 実行

システム管理者（SYSTEM_ADMIN）で、汎用バッチキック API から起動する。**起動時 Runner も定期実行もない**ので、押さない限り走らない。

```bash
# 同期実行（完了まで待つ。結果は batch_job_logs にも残る）
curl -X POST -H "Authorization: Bearer <SYSTEM_ADMIN のトークン>" \
  "https://<host>/api/v1/system-admin/batch/shift-overlap-assignment-purge-once/trigger?sync=true"

# 直近の実行結果
curl -H "Authorization: Bearer <SYSTEM_ADMIN のトークン>" \
  "https://<host>/api/v1/system-admin/batch/shift-overlap-assignment-purge-once/status"
```

- 実行日は JST で決まる（`slot_date >= 実行日（JST）` が未来日）。日付が変わる 0 時前後の実行は避ける。
- 二重に押した場合: ShedLock（`shift_overlap_assignment_purge_once`）で同時には 1 つしか走らない（管理画面は 409 を返す）。終わった後に押し直しても、記録表の `UNIQUE(slot_id, user_id)` により同じ組を二度処理しない（冪等）。
- シフト表ごとに独立したトランザクションでコミットする（親スケジュールを `FOR UPDATE` → 枠を `FOR SHARE`。実行時の割当操作と同じ順序なので、新しいデッドロックは生まない）。
- **1 つのシフト表で例外が出ても、他のシフト表は処理を続ける**。失敗したシフト表はトランザクションがロールバックされ、記録表にも行が残らない（次の起動で最初からやり直す）。
- 予算消化・ToDo の後始末は、枠のトランザクションがコミットされた後に、**シフト表の処理が途中で失敗しても必ず**行う（`finally`）。後始末で予算消化か ToDo の取消に失敗した組は、`aftermath_completed_at` を埋めずに `NULL` のまま残し、次の起動で再試行する（取消は冪等なので、成功していた側を二重に減算しない）。
- **部分失敗があると、バッチは FAILED で終わる**。成功した分はコミット済み。`batch_job_logs.error_message` に「失敗したシフト表の件数と ID」「後始末が未了の組の数」が残る。原因（`[ShiftOverlapPurge]` の ERROR ログ）を直してからもう一度起動すれば、失敗した分だけをやり直す（冪等）。

```sql
-- 直近の実行結果（FAILED なら error_message に失敗したシフト表の ID と後始末未了の件数）
SELECT id, status, processed_count, error_message, started_at, finished_at
FROM batch_job_logs WHERE job_name = 'shift-overlap-assignment-purge-once' ORDER BY id DESC LIMIT 5;
```

- ログ: `[ShiftOverlapPurge]` で始まる行（シフト表ごとの件数、完了時の合計、失敗したシフト表、後始末が未了の組）。
- **このバッチが何度失敗しても、予算消化・ToDo の取りこぼしは最終的に収束する**。毎日 03:30（JST）の整合バッチ `shift-budget-consumption-reconcile`（`ShiftBudgetConsumptionReconcileBatchService`）が、「割当 JSON にいない人に残った PLANNED 消化」と「担当していない人の、枠に紐づいた OPEN / IN_PROGRESS の個人 ToDo」を、状態だけを見て Service 経由で取り消す（実行時の割当解除で後始末のリスナーが落ちた・イベントが捨てられた場合も同じ受け皿で拾う）。ただし記録表の `aftermath_completed_at` を埋めるのは本バッチだけなので、記録表を完了にするには本バッチを再実行する。

---

## 5. 事後確認

### 5.1 削除対象の重なりが 0 件であること

```sql
WITH au AS (
  SELECT s.id AS slot_id, s.schedule_id, sc.status AS schedule_status, s.slot_date, jt.user_id,
         TIMESTAMP(s.slot_date, s.start_time) AS st,
         TIMESTAMP(s.slot_date, s.end_time)
           + INTERVAL IF(s.ends_next_day OR s.end_time <= s.start_time, 1, 0) DAY AS en
  FROM shift_slots s
  JOIN shift_schedules sc ON sc.id = s.schedule_id AND sc.deleted_at IS NULL
  CROSS JOIN JSON_TABLE(s.assigned_user_ids, '$[*]' COLUMNS (user_id BIGINT UNSIGNED PATH '$')) jt
  WHERE s.deleted_at IS NULL AND JSON_TYPE(s.assigned_user_ids) = 'ARRAY')
SELECT COUNT(*) AS remaining_pairs_to_purge
FROM au a JOIN au b
  ON a.schedule_id = b.schedule_id AND a.user_id = b.user_id
 AND a.slot_id < b.slot_id AND a.st < b.en AND b.st < a.en
WHERE a.schedule_status <> 'ARCHIVED'
  AND a.slot_date >= @today AND b.slot_date >= @today;   -- 0 であること
```

過去日・ARCHIVED の重なりは R3 により残る（3.3 (a) から除外せずに数えると 0 にはならない）。それらは記録表に RECORDED_ONLY として載っていることを 5.2 で確かめる。
0 にならないときは、実行後に古い Pod 等から新しい重なりが入った可能性がある。もう一度 4 章を実行し（冪等）、再度 0 件を確かめる。

### 5.2 記録表の件数

```sql
SELECT action, recorded_only_reason, COUNT(*) AS pairs,
       SUM(assignment_rows_revoked) AS revoked, SUM(swaps_cancelled) AS swaps,
       SUM(change_requests_expired) AS change_requests, SUM(consumptions_cancelled) AS consumptions,
       SUM(consumptions_confirmed_left) AS confirmed_left, SUM(todos_cancelled) AS todos,
       SUM(action = 'PURGED' AND aftermath_completed_at IS NULL) AS aftermath_pending
FROM shift_overlap_assignment_purges
GROUP BY action, recorded_only_reason;
```

- `aftermath_pending` が 0 であること（0 でなければ、ERROR ログの原因を確かめてから 4 章をもう一度実行する。未了の組だけが再試行される）。
- 予算の後始末は組織の F08.7 フラグが OFF なら取り消さない（実行時の解除と同じ）。PLANNED の残りは次で確かめる。

```sql
SELECT p.slot_id, p.user_id, c.id, c.status, c.amount
FROM shift_overlap_assignment_purges p
JOIN shift_budget_consumptions c ON c.slot_id = p.slot_id AND c.user_id = p.user_id
 AND c.status = 'PLANNED' AND c.deleted_at IS NULL
WHERE p.action = 'PURGED';   -- 0 件が期待値。残れば組織のフラグとログ（F08.7 割当解除の予算消化取消に失敗）を確認
```

#### 取りこぼしの検出（記録表に依らない。実行時の割当解除の分も含む）

割当 JSON にいない人に残った PLANNED 消化と、担当していない人の未完了の個人 ToDo を数える。整合バッチ（4 章末尾）が拾う条件と同じ。整合バッチの実行後（翌朝）に 0 件であること。残り続ける場合は、計上先の組織が F08.7 を明示的に OFF にしている（取り消さない）か、整合バッチの ERROR ログ（`割当解除の取りこぼし`）を確認する。

```sql
-- (1) 割当 JSON にいない人の PLANNED 消化（生存して ARCHIVED でないシフト表・生存している枠）
SELECT c.id AS consumption_id, c.shift_id, c.slot_id, c.user_id, c.amount, a.organization_id
FROM shift_budget_consumptions c
JOIN shift_slots sl ON sl.id = c.slot_id AND sl.deleted_at IS NULL
JOIN shift_schedules s ON s.id = sl.schedule_id AND s.deleted_at IS NULL AND s.status <> 'ARCHIVED'
JOIN shift_budget_allocations a ON a.id = c.allocation_id
WHERE c.status = 'PLANNED' AND c.deleted_at IS NULL
  AND COALESCE(JSON_CONTAINS(sl.assigned_user_ids, CAST(c.user_id AS JSON)), 0) = 0
  AND COALESCE(JSON_CONTAINS(sl.assigned_user_ids, JSON_QUOTE(CAST(c.user_id AS CHAR))), 0) = 0;

-- (2) 担当していない人の、枠に紐づいた未完了の個人 ToDo
SELECT t.id AS todo_id, t.linked_shift_slot_id AS slot_id, t.scope_id AS user_id, t.status
FROM todos t
JOIN shift_slots sl ON sl.id = t.linked_shift_slot_id AND sl.deleted_at IS NULL
JOIN shift_schedules s ON s.id = sl.schedule_id AND s.deleted_at IS NULL AND s.status <> 'ARCHIVED'
WHERE t.scope_type = 'PERSONAL' AND t.status IN ('OPEN', 'IN_PROGRESS') AND t.deleted_at IS NULL
  AND COALESCE(JSON_CONTAINS(sl.assigned_user_ids, CAST(t.scope_id AS JSON)), 0) = 0
  AND COALESCE(JSON_CONTAINS(sl.assigned_user_ids, JSON_QUOTE(CAST(t.scope_id AS CHAR))), 0) = 0;
```

翌朝を待たずに回収するときは、整合バッチを手動で起動する（SYSTEM_ADMIN。Service 経由で取り消す。Flyway・SQL での直接 UPDATE はしない）:

```bash
curl -X POST -H "Authorization: Bearer <SYSTEM_ADMIN のトークン>" \
  "https://<host>/api/v1/system-admin/batch/shift-budget-consumption-reconcile/trigger?sync=true"
```

### 5.3 予算の不変条件

3.3 (d) の SQL をもう一度流し、実行前に控えた行以外が増えていないこと。

### 5.4 締め済み予算消化の手動確認

`consumptions_confirmed_left > 0` の行は、外した枠に月次締め済み（CONFIRMED）の予算消化が残っている。会計に届いているので本処理は触らない。経理へ一覧を渡して扱いを確認する。

```sql
SELECT p.schedule_id, p.slot_id, p.user_id, p.slot_date, c.id AS consumption_id, c.amount
FROM shift_overlap_assignment_purges p
JOIN shift_budget_consumptions c ON c.slot_id = p.slot_id AND c.user_id = p.user_id
 AND c.status = 'CONFIRMED' AND c.deleted_at IS NULL
WHERE p.action = 'PURGED';
```

---

## 6. 管理者への周知（アプリ内通知は出さない）

本処理は**通知を出さない**。特に次の点を管理者へ伝える。

- **交代依頼・変更依頼の状態変更では通知が出ない**。交代依頼の CANCELLED と変更依頼の EXPIRED は、通常の操作（取り下げ・却下・期限切れの各 Service）を通らず状態を直接変えるため、通知のイベントが発行されない。申請者本人も相手方も、画面を開くまで気づかない。
- 割当を外された本人にも通知は届かない。

周知の一覧（チームごと・シフト表ごと）:

```sql
SELECT sc.team_id, p.schedule_id, sc.title, p.user_id, p.action, p.recorded_only_reason,
       p.slot_id, p.slot_date, p.start_time, p.end_time, p.ends_next_day, p.kept_slot_id,
       p.swaps_cancelled, p.change_requests_expired, p.todos_cancelled
FROM shift_overlap_assignment_purges p
JOIN shift_schedules sc ON sc.id = p.schedule_id
ORDER BY sc.team_id, p.schedule_id, p.user_id, p.slot_date, p.start_time;
```

管理者へ伝える内容（例）:

- 同じシフト表の中で時間の重なる枠に同じ人が入っていたため、後から入った枠から外した（`PURGED`）。残した枠は `kept_slot_id`。
- 外れた枠の人員が足りなくなった場合は、管理者が割り当て直す（新しい規則により、重なる割当は 409 で拒否される）。
- 過去日・ARCHIVED のシフト表は勤務の実績を守るため外していない（`RECORDED_ONLY`）。
- ACCEPTED の交代依頼で、受諾者側が重なるために承認できない（承認時に 409 `SHIFT_042`）ものは、管理者が却下で片付けられる（M2）。

---

## 7. 復元

外した割当を戻す必要が出たときに使う。**記録表を消す前に**行うこと。

```bash
# 必ず sync=true で起動する（非同期起動では操作者が取れず、何もせずに FAILED になる）
curl -X POST -H "Authorization: Bearer <SYSTEM_ADMIN のトークン>" \
  "https://<host>/api/v1/system-admin/batch/shift-overlap-assignment-restore-once/trigger?sync=true"
```

- 復元は「**いまの割当 JSON にその人がいなければ末尾へ足す**」だけ。JSON を丸ごと書き戻さないので、削除の後に加わった人は消えない。
- 足す前に、同じシフト表の別の枠と重ならないかを判定する。重なるなら足さない（重なりを復活させない）。必要人数に達している枠にも足さない。どちらも、管理者が残した側を外した後にもう一度実行すれば足せる（冪等。復元済みの行は `restored_at` が入り、二度足さない）。
- すでに手動で戻されている人は足さない。
- **ARCHIVED のシフト表・過去日（`slot_date < 実行日 JST`）の枠には戻さない**（削除と同じく R3 の範囲の外には触れない）。数はログの「ARCHIVED・過去日」。これらの行は `restored_at` が NULL のまま残る。
- 足したときは割当履歴に CONFIRMED 行（note「重なり削除の復元」）を加える。**割当者（`assigned_by`）は復元を起動した SYSTEM_ADMIN**（本人ではない。本人を入れると「本人が自分で入った」と読めて履歴を偽る）。`assigned_by` は NOT NULL のため、操作者が取れない非同期起動（`sync=false`）では何も変えずに FAILED で終わる。
- **戻らないもの**: 取り消した予算消化・ToDo・交代依頼・変更依頼は戻さない。必要なら管理者が画面から作り直す（予算消化はシフト表の再公開で計上し直される）。

復元の状況:

```sql
SELECT action, restored_at IS NOT NULL AS restored, COUNT(*)
FROM shift_overlap_assignment_purges GROUP BY action, restored;
```

記録表そのものを撤去する手順は `backend/src/main/resources/db/rollback/V277.20261202030245_rollback.sql`（手動。表を落とすと復元の手がかりが失われる）。

---

## 8. 関連

- 陣立て: 台帳 CMP-261125-2115
- 割当の重なり判定: `ShiftAssignmentOverlapLedger`、`ShiftAssignmentOverlapDetector`（409 `SHIFT_042`）
- 解除の後始末: `ShiftAssignmentRemovalAftermathService`
- 退会時の扱い: `docs/architecture/account_purge_cross_domain_refactor.md` の個人所有表の判断一覧（`shift_overlap_assignment_purges` は保持）
