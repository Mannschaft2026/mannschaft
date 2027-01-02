# F03.5 シフト管理 — §4 API設計

> このファイルは [F03.5_shift/README.md](README.md) の一部です。

## 4. API設計

### エンドポイント一覧
| メソッド | パス | 認証 | 説明 |
|---------|-----|------|------|
| GET | `/api/v1/shifts/schedules` | 必要 | シフトスケジュール一覧取得 |
| POST | `/api/v1/shifts/schedules` | 必要 | シフトスケジュール作成 |
| POST | `/api/v1/shifts/schedules/{id}/duplicate` | 必要 | シフトスケジュール複製（前月コピー等） |
| GET | `/api/v1/shifts/schedules/{id}` | 必要 | シフトスケジュール詳細取得 |
| PATCH | `/api/v1/shifts/schedules/{id}` | 必要 | シフトスケジュール更新（部分更新、PUT から PATCH へ変更） |
| DELETE | `/api/v1/shifts/schedules/{id}` | 必要 | シフトスケジュール削除（論理削除） |
| POST | `/api/v1/shifts/schedules/{id}/transition` | 必要 | ステータス遷移統合（DRAFT→COLLECTING→ADJUSTING→PUBLISHED→ARCHIVED。後戻りは公開取消 PUBLISHED→ADJUSTING と希望収集への差し戻し ADJUSTING→COLLECTING の2つだけ。表に無い遷移は 409 `SHIFT_012`。正本は §5「ステータス遷移表」）。遷移先はクエリパラメータ `status` で指定（旧 PATCH `/status` + PATCH `/publish` を統合。リクエストボディの `target_status` は使わない）。**ARCHIVED → PUBLISHED は本 API では行えず（409 `SHIFT_012`）、専用の `POST /schedules/{id}/unarchive` で行う**（期限・公開履歴の検査を迂回させないため） |
| POST | `/api/v1/shifts/schedules/{id}/unarchive` | 必要 | アーカイブ解除（ARCHIVED → PUBLISHED。期間終了から7日以内・公開履歴ありのときだけ。ADMIN / MANAGE_SHIFTS 付き DEPUTY_ADMIN。他チームは 404 `SHIFT_001`、権限不足は 403、ARCHIVED でない 409 `SHIFT_012`、期限切れ 409 `SHIFT_051`、一度も公開されていない 409 `SHIFT_052`、時給の検証落ち 400 `SHIFT_047`。公開通知は出さない。正本は 03_business_logic.md「アーカイブ解除」）（CMP-261203-1211 PR-2） |
| GET | `/api/v1/shifts/schedules/{id}/status-impact?action=ARCHIVE\|UNARCHIVE` | 必要 | アーカイブ／アーカイブ解除の影響件数（ToDo の取消件数・再開件数。実行時と同じ述語で数える。権限は解除と同じ。状態に合わない action は 409 `SHIFT_012`、不正な action は 400 `COMMON_001`）（CMP-261203-1211 PR-2） |
| GET | `/api/v1/shifts/schedules/{id}/slots` | 必要 | スロット一覧取得 |
| POST | `/api/v1/shifts/schedules/{id}/slots` | 必要 | スロット作成 |
| POST | `/api/v1/shifts/schedules/{id}/slots/bulk` | 必要 | スロット一括作成 |
| PATCH | `/api/v1/shifts/slots/{id}` | 必要 | スロット更新（部分更新、PUT から PATCH へ変更） |
| DELETE | `/api/v1/shifts/slots/{id}` | 必要 | スロット削除（論理削除） |
| PATCH | `/api/v1/shifts/slots/{id}/assignments` | 必要 | **【v2】D&D UI 用の差分割当 API（個別ユーザー追加・削除）** |
| POST | `/api/v1/shifts/slots/{id}/assignments/move` | 必要 | **【CMP-261010-1432】枠間移動（1 トランザクションで移動元から外し移動先へ入れる）** |
| GET | `/api/v1/shifts/schedules/{id}/break-warnings` | 必要 | **【CMP-260909-2155】労基法34条の休憩不足の警告**（メンバー・勤務日ごと。管理者の形の閲覧に限る。警告のみで保存・公開は止めない。判定は [`06_manual_authoring.md`](06_manual_authoring.md) §11.3.6） |
| GET | `/api/v1/shifts/schedules/{id}/authoring-candidates?date=YYYY-MM-DD` | 必要 | **【CMP-260909-1142】作成日の勤務候補**。枠ごとの希望・日単位の希望・曜日別の既定時間を返す。シフト表の管理権限が必要。候補の取得条件は [手動シフト作成支援](06_manual_authoring.md#候補表示の使い方cmp-260909-1142)。 |
| GET | `/api/v1/shifts/requests` | 必要 | 希望一覧取得（管理者用、クエリパラメータ `scheduleId` でスケジュール絞り込み。旧 `GET /shifts/schedules/{id}/requests` を統合） |
| GET | `/api/v1/shifts/requests/summary` | 必要 | 希望集計サマリー取得（管理者用） |
| POST | `/api/v1/shifts/requests` | 必要 | 希望提出 |
| POST | `/api/v1/shifts/requests/admin-input` | 必要 | **【CMP-261204-2259】シフト管理者がメンバーの希望を新規入力（「管理者入力」）** |
| PATCH | `/api/v1/shifts/requests/{id}` | 必要 | 希望編集（部分更新、PUT から PATCH へ変更） |
| DELETE | `/api/v1/shifts/requests/{id}` | 必要 | 希望取り下げ |
| GET | `/api/v1/shifts/my/swap-requests` | 必要 | 本人が提出した交代申請の保存履歴（親公開状態非依存、引数なし） |
| GET | `/api/v1/shifts/my/requests` | 必要 | 自分の希望提出一覧取得（旧 `GET /shifts/my` を改名） |
| GET | `/api/v1/shifts/schedules/{id}/summary` | 必要 | 日付別・ポジション別の充足状況サマリー **【🟢 実装済 Phase 11 第二陣 2-α / N+1 修正 Phase 11 事後検分 fixup / 2026-05-17】** |
| POST | `/api/v1/shifts/schedules/{id}/remind` | 必要 | 未提出者への手動リマインド送信（管理者用） **【🟢 実装済 Phase 11 第二陣 2-α / Valkey ロック追加 Phase 11 事後検分 fixup / 2026-05-17】** |
| GET | `/api/v1/shifts/positions` | 必要 | ポジションマスター一覧取得 |
| POST | `/api/v1/shifts/positions` | 必要 | ポジション作成 |
| PATCH | `/api/v1/shifts/positions/{id}` | 必要 | ポジション更新（部分更新、PUT から PATCH へ変更） |
| DELETE | `/api/v1/shifts/positions/{id}` | 必要 | ポジション削除（is_active=FALSE） |
| GET | `/api/v1/shifts/swap-requests` | 必要 | シフト交代リクエスト一覧（`teamId` 必須。管理者は全件、一般メンバーは**自分に関係する依頼のみ**） **【🟢 可視範囲を是正 CMP-260908-2116 / 2026-09-08】** |
| POST | `/api/v1/shifts/swap-requests` | 必要 | シフト交代リクエスト作成 |
| POST | `/api/v1/shifts/swap-requests/{id}/accept` | 必要 | シフト交代を引き受ける（旧 PATCH → POST に変更） |
| POST | `/api/v1/shifts/swap-requests/{id}/resolve` | 必要 | シフト交代の承認/却下統合（管理者用、リクエストボディの `action` で **大文字** `APPROVE`/`REJECT` を指定。旧 PATCH `/approve` + PATCH `/reject` を統合） |
| DELETE | `/api/v1/shifts/swap-requests/{id}` | 必要 | シフト交代リクエスト取り下げ |
| GET | `/api/v1/shifts/availability` | 必要 | 自分のデフォルト可否プロファイル取得 |
| PUT | `/api/v1/shifts/availability` | 必要 | デフォルト可否プロファイル一括更新 |
| DELETE | `/api/v1/shifts/availability` | 必要 | デフォルト可否プロファイルを削除（既定値に戻す） |
| GET | `/api/v1/shifts/hourly-rate` | 必要 | 自分の時給設定取得 |
| POST | `/api/v1/shifts/hourly-rate` | 必要 | 管理者によるメンバーの時給登録・訂正（Service 側 upsert 動作） |
| GET | `/api/v1/shifts/hourly-rates` | 必要 | チームメンバーの有効時給を一括取得（ADMIN/DEPUTY_ADMIN 用・CMP-260912-1525 で実装） |
| GET | `/api/v1/shifts/hourly-rates/upcoming` | 必要 | チームメンバーの適用開始前の時給を一括取得（認可は `/hourly-rates` と同じ・CMP-261014-1426） |
| PUT | `/api/v1/shifts/hourly-rates/{userId}` | 必要 | メンバーの時給設定（管理者用） **【v2 計画、現状未実装】** |
| POST | `/api/v1/shifts/schedules/{id}/auto-assign` | 必要 | **【v2】自動割当を実行（PROPOSED 状態で shift_assignments にドラフト書き込み）** |
| POST | `/api/v1/shifts/schedules/{id}/auto-assign/confirm` | 必要 | **【v2】自動割当の提案を確定（PROPOSED → CONFIRMED、shift_slots.assigned_user_ids を更新）** |
| DELETE | `/api/v1/shifts/schedules/{id}/auto-assign` | 必要 | **【v2】未確定の自動割当提案を破棄（REVOKED 化）** |
| GET | `/api/v1/shifts/schedules/{id}/assignment-runs` | 必要 | **【v2】自動割当の実行履歴一覧** |
| GET | `/api/v1/shifts/assignment-runs/{runId}` | 必要 | **【v2】自動割当実行の詳細（スコアリング内訳・警告）** |
| PATCH | `/api/v1/shifts/slots/{id}/assignments` | 必要 | **【v2】D&D UI 用の差分割当 API（個別ユーザー追加・削除）** |
| POST | `/api/v1/shifts/slots/{id}/assignments/move` | 必要 | **【CMP-261010-1432】枠間移動（1 トランザクションで移動元から外し移動先へ入れる）** |
| GET | `/api/v1/shifts/schedules/{id}/break-warnings` | 必要 | **【CMP-260909-2155】労基法34条の休憩不足の警告**（メンバー・勤務日ごと。管理者の形の閲覧に限る。警告のみで保存・公開は止めない。判定は [`06_manual_authoring.md`](06_manual_authoring.md) §11.3.6） |
| GET | `/api/v1/shifts/schedules/{id}/authoring-candidates?date=YYYY-MM-DD` | 必要 | **【CMP-260909-1142】作成日の勤務候補**。枠ごとの希望・日単位の希望・曜日別の既定時間を返す。シフト表の管理権限が必要。候補の取得条件は [手動シフト作成支援](06_manual_authoring.md#候補表示の使い方cmp-260909-1142)。 |
| GET | `/api/v1/shifts/teams/{teamId}/work-constraints` | 必要 | **【v2】チームの勤務制約一覧（デフォルト + 個別、チームスコープ化）** |
| GET | `/api/v1/shifts/teams/{teamId}/work-constraints/default` | 必要 | **【v2】チームデフォルト勤務制約を取得** |
| PUT | `/api/v1/shifts/teams/{teamId}/work-constraints/default` | 必要 | **【v2】チームデフォルト勤務制約を作成・更新（upsert）** |
| DELETE | `/api/v1/shifts/teams/{teamId}/work-constraints/default` | 必要 | **【v2】チームデフォルト勤務制約を削除** |
| GET | `/api/v1/shifts/teams/{teamId}/work-constraints/members/{userId}` | 必要 | **【v2】メンバー個別の勤務制約を取得** |
| PUT | `/api/v1/shifts/teams/{teamId}/work-constraints/members/{userId}` | 必要 | **【v2】メンバー個別の勤務制約を作成・更新（upsert）** |
| DELETE | `/api/v1/shifts/teams/{teamId}/work-constraints/members/{userId}` | 必要 | **【v2】メンバー個別の勤務制約を削除（デフォルトに戻す）** |
| POST | `/api/v1/shifts/change-requests` | 必要 | **【v2.1】確定前の変更依頼を作成（MEMBER/DEPUTY_ADMIN が自分に関する範囲で）** |
| GET | `/api/v1/shifts/change-requests` | 必要 | **【v2.1】変更依頼一覧取得（MEMBER は自分の、ADMIN は担当スケジュール全件）** |
| GET | `/api/v1/shifts/change-requests/{id}` | 必要 | **【v2.1】変更依頼の詳細取得** |
| PATCH | `/api/v1/shifts/change-requests/{id}/review` | 必要 | **【v2.1】管理者が変更依頼を受諾（ACCEPTED）または却下（REJECTED）** |
| DELETE | `/api/v1/shifts/change-requests/{id}` | 必要 | **【v2.1】依頼者本人が変更依頼を取下（WITHDRAWN）** |
| POST | `/api/v1/shifts/assignment-runs/{runId}/confirm-visual-review` | 必要 | **【v2.1】自動割当結果の目視確認を承認（PUBLISHED 遷移の前提条件）** |
| GET | `/api/v1/shifts/schedules/{id}/pdf` | 必要 | **【v2.2】シフト表PDF出力（`layout=team` チーム全体マトリクス / `layout=personal` 個人タイムライン）** |

### リクエスト／レスポンス仕様

#### 入力検証の共通規則（CMP-260910-1607）

シフト系の更新 API は、契約にない入力を黙って無視せず、利用者の入力エラーとして **400 `COMMON_001`** で拒否する。拒否した場合はデータを一切変更しない。認可（401/403/404 の隠蔽）の判定は常にこれらの検証より先に行うため、権限のない呼び出し元には従来どおりの拒否が返る。

| 条件 | 対象 | 応答 |
|---|---|---|
| 不正な `status`（定義外の値・空・空白・小文字） | `POST /schedules/{id}/transition?status=`、`GET /swap-requests?status=` | 400 `COMMON_001`、`fieldErrors[0].field = "status"` |
| 不正な `action`（`APPROVE` / `REJECT` 以外・小文字・空） | `POST /swap-requests/{id}/resolve` | 400 `COMMON_001`、`fieldErrors[0].field = "action"`（旧: 409 `SHIFT_013`） |
| 未知のリクエストフィールド | 更新系 11 DTO（差分割当 PATCH・割当移動・枠更新・スケジュール更新・希望更新・ポジション更新・勤務制約・勤務可能時間の一括／要素・交代処理・変更依頼審査） | 400 `COMMON_001`（フィールド名の大小違いも未知として拒否） |
| `PATCH /slots/{id}/assignments` で `addUserIds` と `removeUserIds` が両方 null／空 | 差分割当 | 400 `COMMON_001`、`fieldErrors` に「割り当てる人か外す人を1人以上指定してください」（6 言語） |

- `PATCH /schedules/{id}` のリクエストから `status` フィールドを削除した。ステータスの変更は `POST /schedules/{id}/transition` のみで行う（`status` を送ると未知フィールドとして 400）。
- 未知フィールドの拒否はサーバ側の共通部品 `StrictShiftRequest`（`@JsonAnySetter`）で実装する。

#### `GET /api/v1/shifts/schedules`

チーム内のシフトスケジュール一覧を取得する。

**認可**（認可根治 Wave6 追加戦 / 実装は `ShiftScheduleService#checkTeamReadAccess`）

シフト表の閲覧は一般メンバーの日常操作のため、管理者に限定せず**当該チームのメンバー**を粒度とする。
`ShiftSlotService#checkScheduleReadAccess`・`ShiftPdfService` と同一方針（PDF で SUPPORTER に
伏せている情報を生 API から取得できては意味がないため、SUPPORTER は除外する）。

| 呼び出し元 | 判定 |
|---|---|
| SYSTEM_ADMIN（チームロール無し） | `COMMON_002`（403）。CMP-261125-2114 で短絡を廃止（[ロール・権限モデル §3.6](../../security/03_role_authority_model.md#36-system_admin-とテナント業務情報の分離2026-11-15-マスター判断)） |
| 当該チームの ADMIN / DEPUTY_ADMIN / MEMBER | 許可（ADMIN／`MANAGE_SHIFTS` 付き DEPUTY_ADMIN〔閲覧切替 ON なら DEPUTY_ADMIN〕は未公開も含む全件、それ以外は公開済みのみ） |
| 当該チームの SUPPORTER | `COMMON_002`（403）|
| 他チームのユーザー（ADMIN 含む）・無所属ユーザー | `COMMON_002`（403）|

`from` / `to` を指定した期間検索も同一の認可を経由する（迂回経路を作らない）。

**クエリパラメータ**
| パラメータ | 型 | 必須 | 説明 |
|-----------|---|------|------|
| `team_id` | Long | 必須 | チーム ID |
| `status` | String | — | ステータスでフィルタ（カンマ区切りで複数指定可） |
| `from` | String | — | 指定日以降に期間が重なるシフトに絞り込み（`end_date >= from`） |
| `to` | String | — | 指定日以前に期間が重なるシフトに絞り込み（`start_date <= to`） |
| `cursor` | String | — | ページネーションカーソル |
| `limit` | Integer | — | 取得件数（デフォルト: 20、最大: 50） |

**レスポンス（200 OK）**
```json
{
  "data": [
    {
      "id": 1,
      "team_id": 5,
      "title": "2026年3月第2週シフト",
      "period_type": "WEEKLY",
      "start_date": "2026-03-09",
      "end_date": "2026-03-15",
      "status": "COLLECTING",
      "request_deadline": "2026-03-05T23:59:00+09:00",
      "slot_count": 21,
      "request_count": 8,
      "member_count": 12,
      "created_by": { "id": 10, "display_name": "田中太郎" },
      "version": 1,
      "created_at": "2026-03-01T09:00:00+09:00"
    }
  ],
  "meta": {
    "next_cursor": "eyJpZCI6MX0",
    "has_more": true
  }
}
```

- `slot_count`: スロット総数（`LEFT JOIN shift_slots + COUNT` でスケジュール取得クエリに結合し N+1 を回避）
- `request_count`: 希望提出済みメンバー数（`LEFT JOIN shift_requests + COUNT(DISTINCT user_id)` で同様に結合）
- `member_count`: チームの対象メンバー総数（希望提出率の分母）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | チームへのアクセス権限がない |

**非メンバー応答の不変条件（CMP-260923-1642 / 2026-09-24 明文化）**

`GET /api/v1/shifts/schedules/{id}` は越境（実在するが非メンバー）と不在（存在しない ID）で
応答を同一の 404 `SHIFT_001` へ畳んでいる（CMP-260917-1137）のに対し、本エンドポイントは
非メンバーへ一律 403 `COMMON_002` を返す点でステータスが異なる。この非対称は意図した仕様である
（判断の理由は `docs/security/01_authorization_baseline.md` §3.3.1 参照）。

| `team_id` の状態 | 非メンバーの応答 |
|---|---|
| 実在・`visibility=PUBLIC` | 403 `COMMON_002` |
| 実在・`visibility` が PUBLIC 以外（GUESTS_AND_ABOVE 等） | 403 `COMMON_002`（PUBLICと本文まで同一） |
| 存在しない `team_id` | 403 `COMMON_002`（同上、本文まで同一） |

いずれの場合も応答（ステータス・`error.code`・本文）が一致するため、`team_id` の実在・非公開の別を
一覧 API から読み取ることはできない。契約テストは `ShiftScheduleScopeContractIT` の
`9. GET /shifts/schedules?teamId=（非メンバー応答の不変条件／CMP-260923-1642）`
（`ListNonMemberResponseInvariant`）が固定する。

---

#### `POST /api/v1/shifts/schedules`

シフトスケジュールを新規作成する。初期状態は `DRAFT`。

対象は必須query `teamId` で指定する。在籍中の対象チーム ADMIN または MANAGE_SHIFTS を持つ DEPUTY_ADMIN の認可後に、未削除チームの存在を確認する。権限不足・不在・論理削除済みはいずれも `403 COMMON_002` とし、スケジュールを保存しない。ACTIVE限定などの新条件は設けない。query欠落/空文字は `400 COMMON_001`、文字列 `null` は既存teamId解決の `404 COMMON_005`。

**リクエストボディ**
```json
{
  "team_id": 5,
  "title": "2026年3月第2週シフト",
  "period_type": "WEEKLY",
  "start_date": "2026-03-09",
  "end_date": "2026-03-15",
  "request_deadline": "2026-03-05T23:59:00+09:00",
  "note": "来週は繁忙期のため人数多めでお願いします",
  "copy_from_schedule_id": 1
}
```

- `title`: 必須・1〜200文字
- `period_type`: 必須
- `start_date` / `end_date`: 必須。`end_date >= start_date`
- `request_deadline`: 任意（NULL = 管理者が手動で締め切る）。指定時は現在日時より未来であること（過去日時は 400 エラー）
- `note`: 任意・最大5,000文字
- `copy_from_schedule_id`: 任意。指定時はコピー元スケジュールのスロットを日付読み替えて自動コピー（同一チームの ADJUSTING / PUBLISHED / ARCHIVED スケジュールのみ指定可能。DRAFT / COLLECTING はスロット構成が未確定のためコピー元として不可）。`assigned_user_ids` はコピーしない

**レスポンス（201 Created）**
```json
{
  "data": {
    "id": 1,
    "team_id": 5,
    "title": "2026年3月第2週シフト",
    "period_type": "WEEKLY",
    "start_date": "2026-03-09",
    "end_date": "2026-03-15",
    "status": "DRAFT",
    "request_deadline": "2026-03-05T23:59:00+09:00",
    "note": "来週は繁忙期のため人数多めでお願いします",
    "copied_slot_count": 21,
    "version": 0,
    "created_by": { "id": 10, "display_name": "田中太郎" },
    "created_at": "2026-03-01T09:00:00+09:00"
  }
}
```

- `copied_slot_count`: `copy_from_schedule_id` 指定時のみ返却。コピーされたスロット数。未指定時は `null`
- `version`: 楽観的ロックバージョン（新規作成時は `0`）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー（期間不正等） |
| 403 | 作成権限がない、または対象チームが不在・論理削除済み（COMMON_002） |
| 404 | 非数値teamIdの解決失敗（COMMON_005）、または `copy_from_schedule_id` に指定されたスケジュールが存在しない / 同一チームではない |

---

#### `GET /api/v1/shifts/schedules/{id}`

シフトスケジュールの詳細を取得する。スロット一覧と希望提出状況のサマリーを含む。

**認可**（認可根治 Wave6 追加戦 / 実装は `ShiftScheduleService#checkTeamReadAccess`）

一覧と同一の粒度（当該チームのメンバー。SUPPORTER は不可）。
scope は**パス変数でなくスケジュール実体の `team_id` から解決**してから判定するため、
他チームの `id` を直接指定する BOLA は `COMMON_002`（403）で拒否される。

**レスポンス（200 OK）**
```json
{
  "data": {
    "id": 1,
    "team_id": 5,
    "title": "2026年3月第2週シフト",
    "period_type": "WEEKLY",
    "start_date": "2026-03-09",
    "end_date": "2026-03-15",
    "status": "COLLECTING",
    "request_deadline": "2026-03-05T23:59:00+09:00",
    "note": "来週は繁忙期のため人数多めでお願いします",
    "published_at": null,
    "published_by": null,
    "slots": [
      {
        "id": 101,
        "slot_date": "2026-03-09",
        "start_time": "09:00",
        "end_time": "17:00",
        "position": { "id": 1, "name": "ホール" },
        "required_count": 3,
        "assigned_users": null,
        "note": null,
        "version": 0,
        "request_summary": {
          "preferred": 2,
          "available": 3,
          "weak_rest": 1,
          "strong_rest": 0,
          "absolute_rest": 1
        }
      }
    ],
    "request_stats": {
      "total_members": 12,
      "submitted_count": 8,
      "not_submitted_count": 4
    },
    "version": 1,
    "created_by": { "id": 10, "display_name": "田中太郎" },
    "created_at": "2026-03-01T09:00:00+09:00",
    "updated_at": "2026-03-01T09:00:00+09:00"
  }
}
```

- `version`（`integer` / `int64`）はスケジュールの行バージョン。PUT / PATCH で使用し、ボードは自動割当の確定要求の `scheduleVersion` にもこの値を送信する。
- `slots[].request_summary`: スロット別の希望集計（ADMIN/DEPUTY_ADMIN のみ表示。MEMBER には非表示）
- `slots[].assigned_users`: `PUBLISHED` 状態の場合のみ割り当て済みユーザーを返却。それ以外は `null`（ADMIN は `ADJUSTING` 以降で閲覧可能）
- `request_stats`: 希望提出の進捗（ADMIN/DEPUTY_ADMIN のみ表示）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | チームへのアクセス権限がない |
| 404 | シフトスケジュールが存在しない |

---

#### `PATCH /api/v1/shifts/schedules/{id}`

> ※ 旧設計は PUT。Phase 2 以降の実装でフィールド部分更新 (PATCH) に統一。


シフトスケジュールの情報を更新する。`DRAFT` または `COLLECTING` 状態のみ更新可能。

**リクエストボディ**
```json
{
  "title": "【変更】2026年3月第2週シフト",
  "request_deadline": "2026-03-06T23:59:00+09:00",
  "note": "締切を1日延長しました",
  "version": 1
}
```

- `version`: 必須。取得時の version をそのまま送信（楽観的ロック）
- `team_id`, `period_type`, `start_date`, `end_date` は変更不可（スロットの日付整合性が崩れるため。変更する場合は新規作成 + コピーで対応）

**レスポンス（200 OK）**: GET 詳細と同一形式（slots は除く。`version` は更新後の値を返却）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | シフトスケジュールが存在しない |
| 409 | `ADJUSTING` 以降のステータスで更新不可 / 楽観的ロック競合（version 不一致） |

---

#### `DELETE /api/v1/shifts/schedules/{id}`

シフトスケジュールを論理削除する。`PUBLISHED` / `ARCHIVED` 状態のシフトは削除不可（アーカイブで対応）。`COLLECTING` / `ADJUSTING` 状態で削除した場合は希望提出済みメンバーに中止通知を送信（ApplicationEvent: ShiftScheduleDeletedEvent）。

**レスポンス（200 OK）**
```json
{
  "data": {
    "id": 1,
    "deleted_at": "2026-03-13T15:00:00+09:00"
  }
}
```

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | シフトスケジュールが存在しない |
| 409 | `PUBLISHED` / `ARCHIVED` 状態のシフトは削除不可 |

---

#### `POST /api/v1/shifts/schedules/{id}/transition`

クエリパラメータ `status` で遷移先を指定する。公開は `POST /api/v1/shifts/schedules/{id}/transition?status=PUBLISHED` を使用する。

**公開時の自動割当ガード（CMP-261202-1610）**

`SUCCEEDED`・`CONFIRMED`・`REVOKED` の実行履歴から開始日時が最新の実行を選ぶ。同時刻は ID が大きい実行を選ぶ。目視未確認の `SUCCEEDED`、または割当が未反映の `PROPOSED` を持つ `CONFIRMED` では、`409 SHIFT_025`（`VISUAL_REVIEW_REQUIRED`）を返す。この場合は枠・公開状態を変更せず、公開イベントも発行しない。

最新の実行が `REVOKED`、または `PROPOSED` が残っていない `CONFIRMED` であれば、このガードを通過する。該当する実行がない場合も通過する。失敗した `FAILED` と実行中の `RUNNING` は選択の対象外とする。

> ※ 旧設計は `PATCH /status` + `PATCH /publish` の 2 本。Phase 2 で `POST /transition` 1 本に統合し、クエリパラメータ `status`（`POST /schedules/{id}/transition?status=PUBLISHED` 等）で遷移先を指定する方式に変更した（`target_status` というボディ項目は存在しない）。以降のサブセクションの `PATCH /status` 等の記述は旧設計の参考情報として残す。なお ARCHIVED → PUBLISHED（アーカイブ解除）はこの API では行えず、専用の `POST /schedules/{id}/unarchive` を使う（下記）。

**公開時の時給必須ガード（CMP-261115-1821）**

`ADJUSTING → PUBLISHED` の遷移では、予算連動の勤務日に割り当てられた全メンバーに、勤務日時点で有効な**正数の時給**があることを検証する。予算連動とは、勤務日が有効な予算割当（チーム個別優先・組織共通フォールバック）の期間に入り、かつ予算機能が有効な日を指す。予算連動の勤務日が1日もない、または割当者がいないシフト表は従来どおり公開できる。一般参加者には時給を要求しない。

| ステータス | エラーコード | 条件 |
|-----------|-------------|------|
| 400 | `SHIFT_047`（`HOURLY_RATE_MISSING_FOR_PUBLICATION`） | 予算連動の勤務日の割当者に、有効な正数時給（null・0・負数は不可）が無い。公開は全体がロールバックされ、公開イベントも発行されない |
| 409 | `COMMON_003` | 公開の検証後から確定までの間に、勤務日が検証範囲の外へ出た、または空だった割当が非空へ変わった。更新・イベントとも0件で拒否する。画面を読み込み直してから再操作する |

400 の応答は、時給を確認できなかった（userId, 勤務日）を重複なしで昇順に全件返す。金額は載せない。

```json
{
  "error": {
    "code": "SHIFT_047",
    "message": "...",
    "fieldErrors": [],
    "details": {
      "missingHourlyRates": [
        { "userId": 7, "slotDate": "2026-11-20" }
      ]
    }
  }
}
```

応答スキーマは OpenAPI の `ShiftHourlyRateMissingErrorResponse`。公開時と、公開後の予算消化額の実計上（非同期）との間の原子性は保証しない。計上側も正数時給を必須とし、時給が無い場合は計上せず失敗として記録する。

FE は公開操作（シフト表一覧の公開ボタン、シフト詳細の「確定公開」）で 400 を受けると、対象者名と勤務日の一覧を表示し、ADMIN には時給設定画面（`/teams/{slug}/settings/hourly-rate`）への導線を出す。409 では読み込み直してから再操作するよう案内する。

#### `POST /api/v1/shifts/schedules/{id}/unarchive`（CMP-261203-1211 PR-2）

ARCHIVED のシフト表を PUBLISHED に戻す。リクエストボディなし。ARCHIVED → PUBLISHED は `POST /transition` では行えない（`SHIFT_012`）。

| ステータス | エラーコード | 条件 |
|-----------|-------------|------|
| 400 | `SHIFT_047` | 予算連動の勤務日の割当者に有効な正数時給が無い（公開時と同じ検証・同じ応答 `ShiftHourlyRateMissingErrorResponse`）。シフト表は ARCHIVED のまま |
| 403 | `COMMON_002` | 同チームの管理者でない |
| 404 | `SHIFT_001` | 不在・他チーム |
| 409 | `SHIFT_012` | ARCHIVED でない |
| 409 | `SHIFT_052` | 一度も公開されていない（`published_at` が NULL） |
| 409 | `SHIFT_051` | 期間終了（`end_date`）から7日を過ぎている（`end_date < today(JST) - 7`。自動アーカイブと同じ定数 `ShiftArchivePolicy`） |

成功すると 200 で `ShiftScheduleResponse`（`status.status = PUBLISHED`）を返し、`publication_generation` が +1 される。ToDo の再開・予算の再計上は AFTER_COMMIT の非同期処理で、応答の時点では完了していない。公開通知は出さず、アーカイブで取り下げた変更依頼は復元しない。

#### `GET /api/v1/shifts/schedules/{id}/status-impact?action=ARCHIVE|UNARCHIVE`（CMP-261203-1211 PR-2）

アーカイブ／アーカイブ解除を実行したときの ToDo への影響件数を返す確認画面向けの API（実行までに割当や枠の終了が変われば実行結果とずれうる見込み値）。

```json
{ "data": { "action": "UNARCHIVE", "todoCancelCount": 0, "todoReopenCount": 3 } }
```

- `ARCHIVE`（PUBLISHED のシフト表）: `todoCancelCount` = アーカイブで取り消される ToDo（未完了・未削除のシフト連動 ToDo）の件数。
- `UNARCHIVE`（ARCHIVED のシフト表）: `todoReopenCount` = 解除で OPEN に戻る ToDo の件数（理由 `SHIFT_ARCHIVED`・いまも担当・枠が終わっていない）。期限（`SHIFT_051`）は判定しない。
- シフト表の状態に合わない action は 409 `SHIFT_012`。予算の影響は返さない。
- **【CMP-260905-1630】未公開のシフト表**（DRAFT・公開を経ずに ARCHIVED）: 閲覧権限（`canView`）の無い同チームの一般メンバーには、不在 ID と同じ 404 `SHIFT_001`（本文・Content-Type まで一致）を返す。この秘匿は action 不正の 400・状態不一致の 409 `SHIFT_012`・管理権限不足の 403 より**先**に行う（未公開×不正 action でも 404）。SUPPORTER・user_roles のみの ADMIN は従来どおり 403、閲覧切替 ON の DEPUTY_ADMIN（MANAGE_SHIFTS 無し）は 403。詳細は [05_unpublished_visibility.md §3.7](05_unpublished_visibility.md#37-参照系の未公開存在秘匿cmp-260905-1630)（EP 表は §3.7.1）

#### 【旧】`PATCH /api/v1/shifts/schedules/{id}/status`

シフトスケジュールのステータスを変更する。許可される遷移のみ受け付ける。

**リクエストボディ**
```json
{
  "status": "COLLECTING",
  "version": 1
}
```

- `version`: 必須。取得時の version をそのまま送信（楽観的ロック）

**許可されるステータス遷移**
| 現在 | → | 遷移先 | 説明 |
|------|---|--------|------|
| DRAFT | → | COLLECTING | 希望収集開始。メンバーに通知 |
| COLLECTING | → | ADJUSTING | 希望締切。管理者調整フェーズへ |
| COLLECTING | → | DRAFT | 希望収集を一旦中止（既存希望は保持。`is_reminder_sent` を `FALSE` にリセット） |
| ADJUSTING | → | COLLECTING | 追加希望を受け付ける場合（差し戻し。`is_reminder_sent` を `FALSE` にリセット。全メンバーに再収集開始通知を送信） |
| ADJUSTING | → | PUBLISHED | シフト確定・公開（`PATCH /publish` で遷移。全メンバーに通知） |
| PUBLISHED | → | ARCHIVED | 期間終了後のアーカイブ |

- `DRAFT → COLLECTING`: スロットが1件以上存在することを検証。0件の場合は 400 エラー
- `COLLECTING → ADJUSTING`: `request_deadline` 前でも手動で遷移可能

**レスポンス（200 OK）**
```json
{
  "data": {
    "id": 1,
    "status": "COLLECTING",
    "previous_status": "DRAFT",
    "version": 2
  }
}
```

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | 許可されていないステータス遷移 / スロットが0件（DRAFT → COLLECTING） |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | シフトスケジュールが存在しない |
| 409 | 楽観的ロック競合（version 不一致） |

---

#### 【旧】`PATCH /api/v1/shifts/schedules/{id}/publish`

シフトを確定・公開する。`ADJUSTING` 状態からのみ遷移可能。全メンバーにプッシュ通知を配信する。

**リクエストボディ**
```json
{
  "version": 3,
  "visual_review_acknowledged": true
}
```

- `version`: 必須。取得時の version をそのまま送信（楽観的ロック）
- `visual_review_acknowledged`: **【v2.1 新規】** 必須（`true` のみ受理）。UI の確認ダイアログで「すべての割当を目視で確認しましたか？」に同意した証跡を明示的にリクエストへ含める。`false` または省略時は 400 を返す

**レスポンス（200 OK）**
```json
{
  "data": {
    "id": 1,
    "status": "PUBLISHED",
    "published_at": "2026-03-07T10:00:00+09:00",
    "published_by": { "id": 10, "display_name": "田中太郎" },
    "notified_count": 12,
    "version": 4
  },
  "warnings": [
    {
      "type": "CROSS_TEAM_CONFLICT",
      "user": { "id": 10, "display_name": "田中太郎" },
      "conflict_team": "カフェ渋谷店",
      "conflict_date": "2026-03-09",
      "conflict_time": "09:00-17:00",
      "message": "同日に他チームのシフトが割り当てられています"
    }
  ]
}
```

- `notified_count`: 通知を送信したメンバー数
- `warnings`: 公開はブロックしないが注意が必要な事項。複数チーム兼務メンバーの時間帯重複チェック結果。重複がない場合は空配列

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | `ADJUSTING` 以外のステータスから公開しようとした / 全スロットの `assigned_user_ids` が NULL（1件も割り当てなし。一部欠員は警告のみで公開可能）/ **【v2.1】** `visual_review_acknowledged != true` |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | シフトスケジュールが存在しない |
| 409 | 楽観的ロック競合（version 不一致）/ **【v2.1】** `VISUAL_REVIEW_REQUIRED`（自動割当履歴ありで最新 run が目視未確認） |

---

#### `GET /api/v1/shifts/schedules/{id}/slots`

スケジュール内のスロット一覧を日付順で取得する。

**クエリパラメータ**
| パラメータ | 型 | 必須 | 説明 |
|-----------|---|------|------|
| `date` | String | — | 特定日付のスロットに絞り込み |
| `position_id` | Long | — | ポジション ID でフィルタ |

**レスポンス（200 OK）**
```json
{
  "data": [
    {
      "id": 101,
      "slot_date": "2026-03-09",
      "start_time": "09:00",
      "end_time": "17:00",
      "position": { "id": 1, "name": "ホール" },
      "required_count": 3,
      "assigned_users": [
        { "id": 10, "display_name": "田中太郎" },
        { "id": 11, "display_name": "佐藤花子" }
      ],
      "note": null,
      "version": 1,
      "vacancy": 1
    }
  ]
}
```

- `assigned_users`: `PUBLISHED` 後は全員に表示。`ADJUSTING` 中は ADMIN/DEPUTY_ADMIN のみ表示
- `vacancy`: `required_count - assigned_users.length`（欠員数。0以下の場合は0）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | チームへのアクセス権限がない |
| 404 | シフトスケジュールが存在しない |

---

#### `POST /api/v1/shifts/schedules/{id}/slots`

スロットを1件作成する。

**リクエストボディ**
```json
{
  "slot_date": "2026-03-09",
  "start_time": "09:00",
  "end_time": "17:00",
  "position_id": 1,
  "required_count": 3,
  "note": null
}
```

- `slot_date`: 必須。`shift_schedules` の `start_date` 〜 `end_date` の範囲内であること
- `start_time` / `end_time`: 必須
- `position_id`: 任意（NULL = ポジション指定なし）。指定時は同一チームの `shift_positions` に存在し `is_active = TRUE` であること
- `required_count`: 必須・1〜50

**レスポンス（201 Created）**: スロット単体を返却（`version: 0` を含む）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー（日付範囲外、時間不正等） |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | シフトスケジュールが存在しない |
| 409 | `PUBLISHED` / `ARCHIVED` 状態ではスロット追加不可 |

---

#### `POST /api/v1/shifts/schedules/{id}/slots/bulk`

スロットを一括作成する。テンプレート的な使用（毎週同じ枠を設定）を想定。

**リクエストボディ**
```json
{
  "slots": [
    {
      "slot_date": "2026-03-09",
      "start_time": "09:00",
      "end_time": "17:00",
      "position_id": 1,
      "required_count": 3
    },
    {
      "slot_date": "2026-03-09",
      "start_time": "09:00",
      "end_time": "17:00",
      "position_id": 2,
      "required_count": 2
    }
  ]
}
```

- 最大100件まで一括作成可能
- 全件バリデーション通過後にバッチ INSERT（1件でもエラーがあれば全件ロールバック）

**レスポンス（201 Created）**
```json
{
  "data": {
    "created_count": 2,
    "slots": [...]
  }
}
```

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー（100件超過含む） |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | シフトスケジュールが存在しない |
| 409 | `PUBLISHED` / `ARCHIVED` 状態ではスロット追加不可 |

---

#### `PATCH /api/v1/shifts/slots/{id}`

> ※ 旧設計は PUT。実装は PATCH に統一。

スロットを更新する。`ADJUSTING` 状態では `assigned_user_ids` の設定も可能。

**リクエストボディ**
```json
{
  "start_time": "10:00",
  "end_time": "18:00",
  "position_id": 1,
  "required_count": 4,
  "assigned_user_ids": [10, 11, 12, 13],
  "note": "繁忙のため1名増員",
  "version": 1
}
```

- `assigned_user_ids`: `ADJUSTING` / `PUBLISHED` 状態でのみ設定可能。配列内の user_id はチームメンバーであることを検証。`DRAFT` / `COLLECTING` 状態でリクエストに含まれた場合は 400 エラー（フロントエンドのバグ検知のため無視ではなくエラーにする）
- `PUBLISHED` 状態でのスロット更新は `assigned_user_ids` と `note` のみ変更可能（時間帯・ポジション・必要人数の変更は不可）。変更時に該当メンバーに再通知
- `version`: 必須。取得時の version をそのまま送信（楽観的ロック）

**レスポンス（200 OK）**: スロット単体を返却（`version` は更新後の値を返却）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー / `assigned_user_ids` にチームメンバー以外が含まれる |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | スロットが存在しない |
| 409 | `PUBLISHED` 状態で時間帯・ポジション・必要人数を変更しようとした / 楽観的ロック競合（version 不一致） / **【CMP-261125-2115】** `assigned_user_ids` の置換で新しく入る人、または日付・時刻の変更後に枠にいる人が、同じシフト表の別の枠と時間が重なる（`SHIFT_042`。`error.details.conflicts` に相手の枠。何も保存しない） |

---

#### `DELETE /api/v1/shifts/slots/{id}`

`DRAFT`・`COLLECTING`・`ADJUSTING` のシフト表では、スロットを論理削除し、枠指定希望・割当へ削除日時を連鎖する。希望の行は保持するが、`SLOT_DELETED` の希望は通常一覧・本人履歴には返さない。日単位希望は対象外。枠編集画面は確認ダイアログを開く際に希望一覧APIで対象枠の希望件数を取得し、件数（希望・割当）と通常操作で復元できないことを警告して、明示的な承諾後に本APIを呼ぶ（件数0なら素の確認のみ）（CMP-260909-2153）。枠編集画面の削除操作も管理権限と上記3状態が揃う場合にのみ表示する。

認可後のトランザクションで親シフト表を行ロックし、公開予約の競合、親の現在状態の順に判定する。公開予約の競合中、または親が `PUBLISHED`・`ARCHIVED` の場合は枠・希望・割当のどれも変更しない。

**レスポンス（204 No Content）**

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | スロットまたは親表が存在しない、または他チームの枠（`SHIFT_002`） |
| 409 | 公開予約との競合（`SHIFT_018`）、または親が `PUBLISHED`・`ARCHIVED`（`SHIFT_012`） |

---

#### `GET /api/v1/shifts/requests?scheduleId={id}`

> ※ 旧設計は `GET /shifts/schedules/{id}/requests` の階層パス。実装は `GET /shifts/requests?scheduleId=` のクエリパラメータ方式に統一（`ShiftRequestController#listRequests`）。

#### 【旧パス】`GET /api/v1/shifts/schedules/{id}/requests`

管理者用の希望一覧取得。全メンバーの希望をスロット別・ユーザー別にマトリクス表示するためのデータを返す。

**クエリパラメータ**
| パラメータ | 型 | 必須 | 説明 |
|-----------|---|------|------|
| `date` | String | — | 特定日付に絞り込み |

**レスポンス（200 OK）**
```json
{
  "data": {
    "schedule_id": 1,
    "members": [
      {
        "user": { "id": 10, "display_name": "田中太郎" },
        "submitted": true,
        "requests": [
          {
            "id": 201,
            "slot_id": 101,
            "slot_date": "2026-03-09",
            "preference": "PREFERRED",
            "note": null
          },
          {
            "id": 202,
            "slot_id": 102,
            "slot_date": "2026-03-09",
            "preference": "STRONG_REST",
            "note": "通院のため"
          }
        ]
      },
      {
        "user": { "id": 12, "display_name": "鈴木一郎" },
        "submitted": false,
        "requests": []
      }
    ]
  }
}
```

- `submitted`: メンバーが1件以上の希望を提出したかどうか
- 未提出メンバーも `submitted: false` で一覧に含める（未提出者の把握用）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS、または閲覧切替 ON）ではない同チームの所属者（公開済みのシフト表） |
| 404 | シフトスケジュールが存在しない／越境 |
| 404 `SHIFT_001` | 【CMP-260905-1630】未公開のシフト表（DRAFT・公開を経ずに ARCHIVED）を、閲覧権限の無い同チームの一般メンバーが指定した（不在 ID と同じ応答。SUPPORTER・user_roles のみの ADMIN は 403 のまま） |

`GET /api/v1/shifts/requests/summary?scheduleId=` も同じ認可・同じ未公開の秘匿（404 `SHIFT_001`）。詳細は [05_unpublished_visibility.md §3.7](05_unpublished_visibility.md#37-参照系の未公開存在秘匿cmp-260905-1630)（EP 表は §3.7.1）

---

#### `POST /api/v1/shifts/requests`

メンバーが自分のシフト希望を提出する。複数枠の希望を一括で送信可能。

**リクエストボディ**
```json
{
  "schedule_id": 1,
  "requests": [
    {
      "slot_id": 101,
      "slot_date": "2026-03-09",
      "preference": "PREFERRED",
      "note": null
    },
    {
      "slot_id": 102,
      "slot_date": "2026-03-09",
      "preference": "ABSOLUTE_REST",
      "note": "通院のため"
    },
    {
      "slot_id": null,
      "slot_date": "2026-03-10",
      "preference": "WEAK_REST",
      "note": "できれば休みたいが緊急なら出られます"
    }
  ]
}
```

- `schedule_id`: 必須。対象スケジュールが `COLLECTING` 状態 かつ `request_deadline` が未来（または NULL）であること
- `requests`: 必須。1件以上、最大200件。同一 `schedule_id + slot_id + slot_date` の既存希望がある場合は 400 エラー（既存希望の変更は `PUT /requests/{id}` を使用）
- `slot_id`: 任意（NULL = 日付レベルの希望）。指定時は `schedule_id` に属するスロットであることを検証（他スケジュールの slot_id を指定した場合は 400 エラー）
- `preference`: 必須。**v2 の5値** `PREFERRED / AVAILABLE / WEAK_REST / STRONG_REST / ABSOLUTE_REST` のいずれか（それ以外は 400 エラー）
- `note`: 任意・最大200文字

**レスポンス（201 Created）**
```json
{
  "data": {
    "schedule_id": 1,
    "submitted_count": 3,
    "requests": [...]
  }
}
```

**エラーレスポンス**（実装準拠。`06_manual_authoring.md` §11.5.1.1 / §11.5.1.2）
| ステータス | エラーコード | 条件 |
|-----------|------|------|
| 400 | （bean validation） | バリデーションエラー |
| 400 | `SHIFT_037` (`REQUEST_SLOT_DATE_MISMATCH`) | `slot_id` の枠が持つ日付と `slot_date` が食い違う（越境ではなくクライアントの自己矛盾） |
| 403 | `COMMON_002` | チームメンバーではない / SUPPORTER は希望提出不可 |
| 403 | `SHIFT_019` (`ACCESS_DENIED`) | `slot_id` が**他スケジュール配下**、または**存在しない**。<br>404 と畳まないのは ID の存否を漏らさないため（存在オラクルの封鎖） |
| 404 | `SHIFT_001` | シフトスケジュールが存在しない |
| 409 | `SHIFT_015` (`REQUEST_ALREADY_EXISTS`) | **同一枠**（`slot_id` 非 NULL）または**同一日**（`slot_id` = NULL）の希望が既にある。<br>同時提出は DB の UNIQUE `uq_sr_schedule_user_slot` が最後の砦となり、こちらも 409（500 にはしない） |
| 409 | `SHIFT_012` / `SHIFT_011` | `COLLECTING` 以外のステータス / `request_deadline` が過去（希望提出期限切れ） |

> **一意性の単位（CMP-260909-1143 是正・PR A3）**: `slot_id` 非 NULL は `(schedule_id, user_id, slot_id)`、
> `slot_id` NULL は `(schedule_id, user_id, slot_date)`。
> **同一日でも枠が違えば希望は複数件並ぶ**（旧実装は日付だけで判定しており、同一日に 1 件しか出せなかった）。

---

#### `POST /api/v1/shifts/requests/admin-input` 【CMP-261204-2259】

シフト管理者（チーム ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN）がメンバーの希望を新規入力する。入力した希望には「管理者入力」の印（`inputSource=ADMIN`）が付き、操作は監査ログ（`SHIFT_REQUEST_ADMIN_CREATED`）に残り、対象メンバーへ通知（`SHIFT_REQUEST_ADMIN_INPUT`、遷移先 `/my/shifts`）が届く。

- 受け付ける状態: `COLLECTING`（受付中）・`ADJUSTING`（調整中）。希望提出期限（`request_deadline`）を過ぎていても入力できる
- 枠ごとの希望は `slotId` を渡す（同じ日に枠が複数あっても枠ごとに別の希望）。日単位の希望は `slotId` を省略する
- 自動割当は管理者入力を本人の希望と同じに扱う

**リクエストボディ**
```json
{ "scheduleId": 1, "userId": 23, "slotId": 301, "slotDate": "2026-12-10", "preference": "ABSOLUTE_REST", "note": "電話で確認" }
```

**レスポンス（201 Created）**: 希望単体（`inputSource: "ADMIN"`, `adminInputBy`, `adminInputAt` 付き）

**エラーレスポンス**
| ステータス | コード | 条件 |
|-----------|------|------|
| 400 | `COMMON_001` | バリデーションエラー（`note` 200 文字超など） |
| 400 | `SHIFT_050` | 対象が希望を出せるメンバーでない（SUPPORTER・GUEST・非所属・凍結/退会） |
| 401 | — | 未認証 |
| 403 | `COMMON_002` | 同じチームだがシフト管理権限が無い（MEMBER・SUPPORTER・閲覧だけの DEPUTY_ADMIN） |
| 404 | `SHIFT_001` | シフト表が無い、または他チームの利用者（存在を明かさない） |
| 409 | `SHIFT_012` | `DRAFT` / `PUBLISHED` / `ARCHIVED` |
| 409 | `SHIFT_015` | 同じ枠（日単位なら同じ日）に有効な希望が既にある（変更は PATCH を使う） |

---

#### `PATCH /api/v1/shifts/requests/{id}`

> ※ 旧設計は PUT。実装は PATCH に統一。

> **【CMP-261204-2259】持ち主でないシフト管理者が呼ぶと「管理者入力」になる。** `COLLECTING` / `ADJUSTING` で受け付け（期限切れでも可）、`inputSource=ADMIN` を記録し、監査ログ（`SHIFT_REQUEST_ADMIN_UPDATED`）と本人への通知を残す。本人が呼んだときは従来どおり（`COLLECTING` かつ期限内のみ）で、`inputSource` は `SELF` に戻る。

提出済みの希望を編集する。`COLLECTING` 状態のみ可能。`slot_id` / `slot_date` は変更不可（変更する場合は DELETE + 再提出で対応）。

**リクエストボディ**
```json
{
  "preference": "AVAILABLE",
  "note": "午前なら出られます"
}
```

**レスポンス（200 OK）**: 希望単体を返却

**エラーレスポンス**（CMP-261229-1304。判定の順は「希望と親の生存 → 認可 → 状態・期限 → 入力値」で、認可で拒否される人は 409・400 に届かない）
| ステータス | 条件 |
|-----------|------|
| 400 `COMMON_001` | 本文の検証違反（`preference` 欠落・`note` 200 字超・未知の項目。認可より前で全主体・実在/不在とも同じ）／`preference` の不正値（本人・管理者だけ。状態・期限の確認の後） |
| 403 `COMMON_002` | 持ち主以外で、他人の希望を閲覧だけできる人（閲覧切替 ON の `MANAGE_SHIFTS` 無し DEPUTY_ADMIN）だけ |
| 404 `SHIFT_003` | 希望が存在しない・論理削除済み・親のシフト表が論理削除済み。**持ち主以外で他人の希望を閲覧できない人**（同チームの一般メンバー・SUPPORTER・閲覧切替 OFF の `MANAGE_SHIFTS` 無し DEPUTY_ADMIN・`user_roles` にだけ ADMIN/DEPUTY_ADMIN が残る元管理者・他チーム・部外者・チームロールの無い SYSTEM_ADMIN）も、親の状態に依らず不在の ID と status・本文・Content-Type まで同一 |
| 409 `SHIFT_012` | 本人: `COLLECTING` 以外のステータス。管理者入力: `COLLECTING`・`ADJUSTING` 以外のステータス |
| 409 `SHIFT_011` | 本人: `request_deadline` が過去（希望提出期限切れ。管理者入力は期限を問わない） |

---

#### `DELETE /api/v1/shifts/requests/{id}`

希望を取り下げる（論理削除。`deleted_at` を立て、本人の取り下げは `delete_reason=WITHDRAWN`）。設計上は `COLLECTING` 状態のみ可能。

> **【注記・別件】** 実装の本人の取り下げは親の状態・提出期限を見ていない（`ShiftRequestService#deleteRequest`。本書と `03_business_logic.md` の「希望編集可能期間」と食い違う）。CMP-261229-1304 では本人の DELETE の振る舞いを変えず、この食い違いは別の台帳行で扱う（マスター裁定 2026-12-31 Q1）。

> **【CMP-261204-2259】持ち主でないシフト管理者が呼ぶと「管理者入力」の削除になる。** `COLLECTING` / `ADJUSTING` だけ受け付け（それ以外は 409 `SHIFT_012`）、`delete_reason=ADMIN_DELETED` の論理削除とし、監査ログ（`SHIFT_REQUEST_ADMIN_DELETED`）と本人への通知を残す。

**レスポンス（204 No Content）**

**エラーレスポンス**（CMP-261229-1304。判定の順は「希望と親の生存 → 認可 → 状態」）
| ステータス | 条件 |
|-----------|------|
| 403 `COMMON_002` | 持ち主以外で、他人の希望を閲覧だけできる人（閲覧切替 ON の `MANAGE_SHIFTS` 無し DEPUTY_ADMIN）だけ |
| 404 `SHIFT_003` | 希望が存在しない・論理削除済み・親のシフト表が論理削除済み。持ち主以外で他人の希望を閲覧できない人も、PATCH と同じく親の状態に依らず不在の ID と同一 |
| 409 `SHIFT_012` | 管理者入力: `COLLECTING`・`ADJUSTING` 以外のステータス（本人の取り下げは上の注記のとおり状態を見ていない） |

---

#### `GET /api/v1/shifts/my/swap-requests`

認証本人が提出した交代申請を作成日時の降順で取得する。クエリ・パスに利用者やチームの指定はない。200は `ApiResponse<List<SwapRequestResponse>>`（0件は `data: []`）、未認証は401。親シフト表の公開状態・公開歴・不在に依存せず保存済みDTOを返し、親表や枠・氏名を補完しない。親詳細・他人割当の閲覧権限は変えない。[本人履歴の境界](05_unpublished_visibility.md#b-3-本人希望交代申請履歴cmp-260903-0653)を参照。

#### `GET /api/v1/shifts/my/requests`

認証本人の提出済みシフト希望履歴を取得する（`ShiftRequestController#listMyRequests`）。旧設計の `/shifts/my` にあった確定シフト・給与集計の複合レスポンスではなく、現行の応答は `ApiResponse<List<ShiftRequestResponse>>`。クエリパラメータはなく、対象利用者・チームや日付範囲をクエリで指定しても検索条件には使用しない。確定割当の照会は別の `GET /api/v1/shifts/my/confirmed-slots` を使う。

200の `data` は本人希望の配列（0件は `[]`）。既存DTOの `id` / `scheduleId` / `userId` / `slotId` / `slotDate` / `preference` / `note` / `submittedAt` と、管理者入力の `inputSource` / `adminInputBy` / `adminInputAt`、親削除の `scheduleDeleted` を返す。未認証は401。

親シフト表の公開状態・公開歴による除外は行わない。親削除によって保持された本人希望は `scheduleDeleted=true` で返し、本人取下げ・枠削除等の既決除外は維持する。親表の内容・割当を新たに取得せず、詳細・更新の閲覧権限も変えない。[本人履歴の境界](05_unpublished_visibility.md#b-3-本人希望交代申請履歴cmp-260903-0653)を参照。

---

#### `GET /api/v1/shifts/schedules/{id}/summary` 【🟢 実装済（Phase 11 第二陣 2-α / 2026-05-17）】

> ※ 実装: `ShiftScheduleController#getScheduleSummary` / `ShiftScheduleService#getScheduleSummary`（PR #829 main マージ済）。Controller に `@PreAuthorize("hasRole('ADMIN')")` を宣言済（`@EnableMethodSecurity` 付与フェーズで実機認可が効く）。
>
> **N+1 修正（Phase 11 事後検分 fixup / 2026-05-17）:**
> 初版は slot ごとに `findAllBySlotId()` を呼び出す N+1 クエリだった。`ShiftAssignmentRepository#findAllByScheduleId(scheduleId)`（JPQL JOIN）を追加して 1 回 SQL に統合し、Java 側で `slotId` でグルーピングする形に改修した。slot 数 N に対して SQL は 1 回（schedule 1 + slot 1 + assignment 1 + request 1 + position 1）。

日付別・ポジション別の充足状況サマリーを取得する。管理者のシフト調整画面で使用。

**レスポンス（200 OK）**
```json
{
  "data": {
    "schedule_id": 1,
    "dates": [
      {
        "date": "2026-03-09",
        "positions": [
          {
            "position": { "id": 1, "name": "ホール" },
            "required": 3,
            "assigned": 2,
            "preference_counts": {
              "preferred": 4,
              "available": 2,
              "weak_rest": 1,
              "strong_rest": 1,
              "absolute_rest": 0
            },
            "vacancy": 1
          },
          {
            "position": { "id": 2, "name": "キッチン" },
            "required": 2,
            "assigned": 2,
            "preference_counts": {
              "preferred": 3,
              "available": 1,
              "weak_rest": 0,
              "strong_rest": 2,
              "absolute_rest": 0
            },
            "vacancy": 0
          }
        ],
        "total_required": 5,
        "total_assigned": 4
      }
    ]
  }
}
```

- `position` が NULL のスロットは `"position": null` として集計に含める（「ポジション指定なし」枠）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | シフトスケジュールが存在しない |

---

#### `POST /api/v1/shifts/schedules/{id}/remind` 【🟢 実装済（Phase 11 第二陣 2-α / 2026-05-17）】

> ※ 実装: `ShiftScheduleController#remindUnsubmitted` / `ShiftPreferenceReminderBatchService#triggerManualReminder`（PR #829 main マージ済）。Controller に `@PreAuthorize("hasRole('ADMIN')")` を宣言済（`@EnableMethodSecurity` 付与フェーズで実機認可が効く）。
>
> **二重起動防止（Phase 11 事後検分 fixup / 2026-05-17）:**
> cron バッチ (`processReminders`) は `@SchedulerLock` で保護されているが、初版の手動 API は無保護で ADMIN 連打により重複通知のリスクがあった。`triggerManualReminder()` 冒頭で Valkey SET NX EX（キー `shift:manual-reminder:lock:{scheduleId}`、TTL 15 秒）を取得する形に改修した。連打時は `SHIFT_036 MANUAL_REMINDER_THROTTLED` で 400 を返す。cron 側ロックとは別の名前空間のため業務的に衝突しない。

管理者が未提出メンバーに手動でリマインド通知を送信する。自動リマインド（24時間前）とは別に、任意のタイミングで送信可能。

**レスポンス（200 OK）**
```json
{
  "data": {
    "schedule_id": 1,
    "reminded_count": 4,
    "reminded_users": [
      { "id": 12, "display_name": "鈴木一郎" },
      { "id": 15, "display_name": "山田次郎" }
    ]
  }
}
```

- `reminded_count`: リマインド送信対象の未提出メンバー数。0件の場合は全員提出済み
- `COLLECTING` 状態でのみ実行可能

**エラーレスポンス**
| ステータス | エラーコード | 条件 |
|-----------|---|------|
| 400 | `SHIFT_036` (`MANUAL_REMINDER_THROTTLED`) | 同一スケジュールへの 15 秒以内の連打（Valkey ロック取得失敗） |
| 403 | - | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | `SHIFT_001` | シフトスケジュールが存在しない |
| 409 | `SHIFT_012` | `COLLECTING` 以外のステータス |

---

#### `GET /api/v1/shifts/positions`

チームのポジションマスター一覧を取得する。

**クエリパラメータ**
| パラメータ | 型 | 必須 | 説明 |
|-----------|---|------|------|
| `team_id` | Long | 必須 | チーム ID |
| `is_active` | Boolean | — | 有効フラグでフィルタ（デフォルト: true のみ表示） |

**レスポンス（200 OK）**
```json
{
  "data": [
    { "id": 1, "name": "ホール", "display_order": 1, "is_active": true },
    { "id": 2, "name": "キッチン", "display_order": 2, "is_active": true },
    { "id": 3, "name": "レジ", "display_order": 3, "is_active": true }
  ]
}
```

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | チームへのアクセス権限がない |

---

#### `POST /api/v1/shifts/positions`

ポジションを作成する。

**リクエストボディ**
```json
{
  "team_id": 5,
  "name": "ホール",
  "display_order": 1
}
```

- `name`: 必須・1〜50文字。同一チーム内で重複不可
- `display_order`: 任意（デフォルト: 0）

**レスポンス（201 Created）**: ポジション単体を返却

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー / 同一チーム内の名前重複 |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |

---

#### `PATCH /api/v1/shifts/positions/{id}`

> ※ 旧設計は PUT。実装は PATCH に統一。

ポジションの名前・表示順・有効フラグを更新する。

**リクエストボディ**
```json
{
  "name": "ホール担当",
  "display_order": 1,
  "is_active": true
}
```

**レスポンス（200 OK）**: ポジション単体を返却

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー / 同一チーム内の名前重複 |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | ポジションが存在しない |

---

#### `DELETE /api/v1/shifts/positions/{id}`

ポジションを無効化する（`is_active = FALSE` に更新。物理削除ではない）。既存スロットの参照は維持される。

**レスポンス（200 OK）**
```json
{
  "data": { "id": 1, "name": "ホール", "is_active": false }
}
```

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | ポジションが存在しない |

---

#### `GET /api/v1/shifts/swap-requests`

指定チームの交代リクエスト一覧を取得する。**クエリ `teamId`（数値 ID）は必須**、`status` は任意のフィルタ。

**可視範囲（CMP-260908-2116 で是正 / 2026-09-08）**

| 閲覧者 | 見える範囲 |
|---|---|
| 当該チームの管理者の形（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN・閲覧切替 ON の DEPUTY_ADMIN。SYSTEM_ADMIN は特別扱いしない） | 当該チームの**全件** |
| 当該チームの一般メンバー（SUPPORTER を除く） | **自分に関係する依頼のみ**（① `recipient_mode=SPECIFIC` かつ `target_user_ids` に自分が含まれる ② `recipient_mode=OPEN_CALL`（指名なし。誰でも承諾できる） ③ 自分が申請した ④ 自分が承諾済み）。**ただし未公開シフト表（DRAFT・公開を経ない ARCHIVED）の枠の依頼は、自分の申請でも返さない**（CMP-260903-0701。[05 §3.7.4](05_unpublished_visibility.md)） |
| SUPPORTER / チーム外 | 403 |

- **是正の背景**: 従来この API は ADMIN 限定であり、一般メンバーは 403 で一覧を引けなかった。
  一方 `accept` は（当時の実装では）「同一チームの非 SUPPORTER メンバーなら申請者以外の誰でも承諾できる」ため、
  **承諾できる相手が承諾すべき依頼を一覧できない**という矛盾があり、UI から承諾操作へ到達できなかった。
  ※ この「誰でも承諾できる」は当時の実装の書き写しで、設計（[03 §2](03_business_logic.md)「指名相手以外は拒否」）と食い違っていた。
  CMP-261223-1753 で実装を設計へ寄せ、相手を指名した依頼は指名された人だけが承諾できる（下記 `accept` 節）。
  一覧の関係者判定①②と承諾資格は同じ宛先判定を使うので、「一般メンバーの一覧の `PENDING` から自分の申請を除いた集合」＝「承諾できる依頼の集合」になる。
- **絞り込みは必ず BE 側で行う**。`reason` には体調・家庭の事情など私的な内容が書かれうるため、
  FE で表示を隠すだけでは他人の理由がレスポンス本文に乗って漏れる。関係のない依頼は**返さない**。
- テナント越境は起こらない（`teamId` に対する認可が先に走り、取得も当該チームに閉じる）。

**一覧の表示情報（CMP-261021-0650）**

返却対象の依頼に、申請者と承諾済みの交代相手の氏名（`requesterName`、`accepterName`）、勤務日と枠の時刻（`slotDate`、`startTime`、`endTime`、`endsNextDay`）を付ける。参照が欠けている場合、表示用の値は null になる。承諾前は画面に「未定」を表示する。表示用の情報は一覧に含まれる依頼を対象に一括取得する。

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | `teamId` 未指定 / 数値でない |
| 403 | 当該チームのメンバーではない、または SUPPORTER |

---

#### `POST /api/v1/shifts/swap-requests`

メンバーがシフト交代リクエストを作成する。`PUBLISHED` 状態のスケジュールに属する、自分がアサインされているスロットのみ対象。**v2.1 より 2 つのモードをサポート**: (A-2) 特定メンバー指名、(A-3) オープンコール（全体募集）。

**受付資格（CMP-261021-0647）**: 現在の`assigned_user_ids`に本人を含むことを、スコープ認可後の業務TXで状態・割当変更と直列化して確認する。ADMIN / DEPUTY_ADMIN / SYSTEM_ADMINにも同じ資格を適用する。未割当は拒否し、公開履歴があってもARCHIVEDは受け付けない。

**未決重複（CMP-261021-0649）**: 同一枠・同一申請者に`PENDING` / `ACCEPTED`があれば409 `SHIFT_013`。宛先・順序・理由・募集モードを変えても再作成できない。別の現在担当者の依頼は共存でき、`APPROVED` / `REJECTED` / `CANCELLED`だけなら現在の作成資格を満たす限り新規作成できる。既存依頼は変更・修復しない。

**リクエストボディ（A-2 個別指名）**
```json
{
  "slot_id": 101,
  "reason": "体調不良のため",
  "target_user_id": 11,
  "is_open_call": false
}
```

**リクエストボディ（A-3 オープンコール = 全体募集）**【v2.1】
```json
{
  "slot_id": 101,
  "reason": "急な通院で出られません。代わりに入れる方を募集します",
  "target_user_id": null,
  "is_open_call": true
}
```

- `slot_id`: 必須。自分が `assigned_user_ids` に含まれるスロットであること
- `reason`: 任意・最大500文字（オープンコール時はメッセージ訴求のため実質必須運用）
- `target_user_id`: **【v2.1】** 任意。指名交代の場合に相手ユーザー ID を指定。オープンコール時は `null`
- `is_open_call`: **【v2.1】** 任意（デフォルト `false`）。`true` の場合は `target_user_id` を `null` にすること（Service 層で排他チェック）。両方指定した場合は 400

**レスポンス（201 Created）**: 交代リクエスト単体を返却

- **A-2**: 指名相手にプッシュ + アプリ内通知（「田中さんが3/9 ホール 09:00-17:00 の交代を依頼しています」）。既存 `ShiftSwapRequestedEvent` 継続
- **A-3**【v2.1】: チーム全員（SUPPORTER/GUEST 除く、依頼者自身除く、通知オプトアウト設定者除く）にプッシュ + アプリ内通知（「田中さんが3/9 ホール 09:00-17:00 の代打を募集しています」）。`ShiftOpenCallCreatedEvent` を発行

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | `is_open_call=true` かつ `target_user_id` 指定（排他違反） |
| 403 | スコープ認可で拒否（SUPPORTER等は`COMMON_002`）/ 本人外・未割当（`SHIFT_019`） |
| 404 | スロットが存在しない・越境・親スケジュールが存在しない（いずれも `SHIFT_002`。CMP-260903-0657 で親の不在も入力枠の不在コードへ畳んだ）/ **閲覧権限の無い人（一般メンバー・閲覧切替 OFF の権限なし DEPUTY_ADMIN）が未公開シフト表（DRAFT・公開を経ない ARCHIVED）の枠を指定（`SHIFT_002`。不在の枠と status・本文・Content-Type が一致。担当・担当外とも。CMP-260903-0701）** / 指名した `target_user_id` がチームメンバーではない（既存設計条件、本件では未変更・未検証） |
| 409 | `PUBLISHED` 以外のステータス（`SHIFT_012`。未公開シフト表の枠は閲覧権限のある人だけがここへ届く）/ 同一枠・同一申請者に未決依頼が既存（`SHIFT_013`） |
| 429 | **【v2.1】** オープンコール月間上限（3件/月/ユーザー）超過 |

**検証範囲（CMP-261021-0647）**: 本件は作成者の状態・担当資格とスコープ境界を検証した。指名対象のチーム所属条件、400の既存条件、429の月間上限は変更・検証していない別条件として保持する。上記ボディの `target_user_id` / `is_open_call` は既存設計の記述であり、現DTOの `targetUserIds` / `openCall` との乖離も本件では変更しない。

---

#### `POST /api/v1/shifts/swap-requests/{id}/accept`

> ※ 旧設計は PATCH。実装は POST に変更。

他メンバーがシフト交代を引き受ける。

**承諾できる人（CMP-261223-1753）**: 当該チームに在籍する SUPPORTER 以外の人で、申請者本人でなく、次のどちらかを満たすこと。

- 全体募集（`recipientMode=OPEN_CALL`。`isOpenCall=true` だけが立つ旧行を含む）: 誰でも。
- 相手を指名した依頼（`recipientMode=SPECIFIC`）: `targetUserIds` に自分が含まれるときだけ。管理者（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN）も指名されていなければ承諾できない。
  `targetUserIds` が null・空・壊れた値の SPECIFIC（後方互換で作れる行）は誰も承諾できない。

承諾資格の無い人は、依頼を閲覧できる（管理者の形。`canView`）なら 403 `COMMON_002`、閲覧できなければ存在しない依頼と同じ 404 `SHIFT_005`（status・本文・Content-Type まで同一）。
この判定は状態（409）より前に行い、指名外の人が `ACCEPTED` 等の依頼を叩いても 409 にせず 404（閲覧できる人は 403）にする（状態の差で実在を読ませない）。
拒否は DB を変えない。書き込み TX でも読み直した依頼で同じ判定をする。宛先は作成後に変わらない。

**レスポンス（200 OK）**
```json
{
  "data": {
    "id": 1,
    "status": "ACCEPTED",
    "accepter": { "id": 11, "display_name": "佐藤花子" }
  }
}
```

- 依頼者と管理者にプッシュ通知（「佐藤花子さんがシフト交代を引き受けました。管理者の承認をお待ちください」）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | 依頼者本人は引き受け不可（`SHIFT_016`。`PENDING` 以外なら状態の 409 が先） |
| 403 | **承諾資格の無い（指名されていない）人のうち依頼を管理者の形で閲覧できる人（`COMMON_002`。CMP-261223-1753）** / 管理者の形で閲覧できる SUPPORTER（memberships は SUPPORTER・user_roles は DEPUTY_ADMIN といった食い違いの人。`COMMON_002`） |
| 404 | 交代リクエストが存在しない・越境（`SHIFT_005`）/ **依頼者本人以外で閲覧権限の無い人に対し、親シフト表が未公開（`SHIFT_005`。不在と同一。CMP-260903-0701、[05 §3.7.4](05_unpublished_visibility.md)）** / **承諾資格の無い（指名されていない）人のうち依頼を閲覧できない人（`SHIFT_005`。不在と同一。CMP-261223-1753）** / **SUPPORTER・在籍の無い所属者（user_roles だけの元管理者）（`SHIFT_005`。公開状態・指名の有無に依らず不在と同一。CMP-261224-1608。是正前は 403 `COMMON_002`）** |
| 409 | `PENDING` 以外のステータス（`SHIFT_013`。承諾資格のある人と申請者本人だけがここへ届く）/ 楽観ロック競合（`COMMON_003`。複数指名の同時承諾は 1 人だけ成功） |

---

#### `POST /api/v1/shifts/swap-requests/{id}/resolve`

> ※ 旧設計は `PATCH /approve` + `PATCH /reject` の 2 本。実装は `POST /resolve` 1 本に統合し、リクエストボディの `action: "APPROVE" | "REJECT"` で分岐する方式に変更。以降のサブセクションは旧設計の参考情報として残す。

**リクエストボディ**
```json
{ "action": "APPROVE", "adminNote": "承認します" }
```

- フィールド名は `action`（旧設計の `decision` ではない）。
- 値は**大文字**の `APPROVE` / `REJECT` のみ。BE は文字列を大文字のまま比較するため、
  小文字（`approve` / `reject`）を送ると必ず失敗する（CMP-260908-2116 で FE の小文字送信を是正）。
- 対象は **`ACCEPTED` の依頼のみ**。`PENDING` の依頼は承認・却下できない
  （UI もこの契約に合わせ、承認・却下ボタンは管理者かつ `ACCEPTED` の行にだけ出す）。
- **未公開シフト表の枠の依頼（CMP-260903-0701）**: 管理者は却下でき、承認は PUBLISHED 以外なので 409 `SHIFT_012`
  （[05 §3.7.4](05_unpublished_visibility.md)）。
- **拒否の応答（CMP-261224-1608、マスター裁定 2026-12-29）**: 依頼者本人以外で、依頼を管理者の形で閲覧できない人（一般メンバー・指名された相手・
  承諾者・閲覧切替 OFF の権限なし DEPUTY_ADMIN・SUPPORTER・user_roles だけの元管理者・他チーム・部外者・チームロールの無い SYSTEM_ADMIN）には、
  公開状態・依頼の状態・`action` に依らず存在しない依頼と同じ 404 `SHIFT_005`（status・本文・Content-Type まで同一。是正前は同チームの所属者に 403 `COMMON_002`）。
  状態の 409・`action` の不正値の 400 より前に判定するので、拒否される人はそれらに届かない。403 `COMMON_002` は、閲覧切替 ON の権限なし DEPUTY_ADMIN
  （一覧で全件を見ており実在を知っている）と、依頼者本人（管理者でない）にだけ返す。本文の検証違反（未知の項目・`action` の欠落）は認可より前の 400 `COMMON_001`。
- **承認時の指名確認（CMP-261223-1753、マスター裁可 2026-12-23）**: 受諾者に承諾資格が無い `ACCEPTED`（SPECIFIC で受諾者が `targetUserIds` に含まれない。
  是正前に指名外の人が承諾した既存データ）は、`APPROVE` を 403 `COMMON_002` で拒否し、依頼・枠の担当・割当履歴を変えない。`REJECT` はできる。
  既存データは移行しない（この確認で承認に進めない）。01 の「管理者は別候補に差し替えられる」は廃止済みの全体募集の先着（claim）の記述で、指名した依頼には当てはまらない。

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | 本文の検証違反（`COMMON_001`。認可より前。実在・不在で同じ）/ `action` の不正値（`COMMON_001`。管理操作のできる人だけが届く） |
| 403 | 閲覧切替 ON の権限なし DEPUTY_ADMIN・依頼者本人（管理者でない）（`COMMON_002`）/ 指名外の受諾者の `APPROVE`（`COMMON_002`） |
| 404 | 交代リクエストが存在しない・越境・親の不在（`SHIFT_005`）/ **依頼者本人以外で依頼を管理者の形で閲覧できない人（`SHIFT_005`。不在と同一。CMP-261224-1608）** |
| 409 | `ACCEPTED` 以外（`SHIFT_013`）/ PUBLISHED 以外の承認（`SHIFT_012`）/ 受諾者の資格喪失・すり替わり（`SHIFT_018`）/ 時間の重なる割当（`SHIFT_042`） |

#### 【旧】`PATCH /api/v1/shifts/swap-requests/{id}/approve`

管理者がシフト交代を承認する。`assigned_user_ids` の自動更新を含む。

**リクエストボディ**
```json
{
  "admin_note": "承認します",
  "slot_version": 2
}
```

- `slot_version`: 必須。スロットの楽観的ロック（`assigned_user_ids` 更新時の競合防止）

**レスポンス（200 OK）**
```json
{
  "data": {
    "id": 1,
    "status": "APPROVED",
    "resolved_by": { "id": 10, "display_name": "田中太郎" },
    "resolved_at": "2026-03-10T10:00:00+09:00"
  }
}
```

- 承認時の処理（1トランザクション）: スロットの `assigned_user_ids` から `requester_id` を除去 → `accepter_id` を追加 → 両メンバーにプッシュ通知
- ApplicationEvent: `ShiftSwapApprovedEvent`

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | 交代リクエストが存在しない |
| 409 | `ACCEPTED` 以外のステータス / 楽観的ロック競合 / **【CMP-261125-2115】** 承認時に、受諾者が同じシフト表の時間が重なる別の枠、またはその枠にすでにいる（`SHIFT_042`。`error.details.conflicts` に相手の枠。交代依頼・枠・履歴のどれも変えない）。交代は承認時にだけ判定する |

---

#### 【旧】`PATCH /api/v1/shifts/swap-requests/{id}/reject`

管理者がシフト交代を却下する。

**リクエストボディ**
```json
{
  "admin_note": "当日は人員が不足するため交代不可"
}
```

**レスポンス（200 OK）**: 交代リクエスト単体を返却（`status: "REJECTED"`）

- 依頼者と引き受け者にプッシュ通知

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | 交代リクエストが存在しない |
| 409 | `PENDING` / `ACCEPTED` 以外のステータス |

---

#### `DELETE /api/v1/shifts/swap-requests/{id}`

交代リクエストを取り下げる（`status = CANCELLED` に更新）。

**レスポンス（204 No Content）**: 本文なし（`status` は `CANCELLED` になる）。取り下げられるのは `PENDING` だけ。

- ~~**オープンコールの取下時（v2.1）**: 既に `CLAIMED` 状態でも依頼者本人なら取下可能~~ → **廃止（CMP-260903-0655）**。`CLAIMED` へ遷移する経路が削除されたため、この分岐に入る行は発生しない

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | 依頼者本人ではなく管理操作の権限も無いが、依頼を管理者の形で閲覧できる（閲覧切替 ON の権限なし DEPUTY_ADMIN。`COMMON_002`） |
| 404 | 交代リクエストが存在しない・越境（`SHIFT_005`）/ **依頼者本人以外で依頼を管理者の形で閲覧できない人（一般メンバー・指名された相手・承諾者・閲覧切替 OFF の権限なし DEPUTY_ADMIN・SUPPORTER・user_roles だけの元管理者。公開状態・依頼の状態に依らず `SHIFT_005`。不在と同一。CMP-260903-0701・CMP-261224-1608、[05 §3.7.4](05_unpublished_visibility.md)）** / 非公開チームで親チーム上限を越える依頼者本人（`SHIFT_005`） |
| 409 | `PENDING` 以外（`ACCEPTED` / `APPROVED` / `REJECTED` / `CANCELLED`）は取り下げ不可（`SHIFT_013`。依頼者本人と管理操作のできる人だけが届く） |

---

#### `POST /api/v1/shifts/swap-requests/{id}/claim` / `select-claimer`【v2.1 → 廃止（CMP-260903-0655）】

**この2エンドポイントは削除済み。実装・呼び出し元ともに存在しない。**

理由: 交代リクエストの作成経路（`POST /api/v1/shifts/swap-requests`）は `is_open_call=true` でも
status を既定の `PENDING` のままにしており、`OPEN_CALL` へ遷移させる経路がどこにも無かった。
`claim` は `status != 'OPEN_CALL'` を 409 で弾くため、本番データでは**一度も成功し得ない**死んだ API だった
（`CLAIMED` 行も同じ理由で発生しない）。半実装のまま残すと、到達不能なコードが認可レビューの対象に
残り続けるため、BE / FE / ロケール / OpenAPI から一式削除した。

**撤退範囲（どこまで消したか）**:
- 消したもの: 手挙げ（claim）と候補者選定（select-claimer）という**status 遷移の2段階**、および対応する
  FE の `useOpenCall` / `ShiftOpenCallBadge` / `claimSwap` / `selectClaimer`
- 残したもの: 交代リクエストの**受信者モードとしての `OPEN_CALL`**（`is_open_call=true` での作成、
  チーム全員への通知、月次上限3件）。こちらは作成〜承認まで生きている
- `SwapRequestStatus` の定数 `OPEN_CALL` / `CLAIMED` は**削除していない**。永続 enum のため、
  万一の既存行の読み出しが落ちるのを避ける目的で残置している（新規に書き込む経路は無い）

**現行のオープンコール依頼の扱い**: `is_open_call=true` で作られた依頼は `accepter_id` が NULL のまま
`PENDING` で並ぶ。承諾の導線を通すかどうかは別途 CMP-260907-1531 で扱う。

#### `GET /api/v1/shifts/availability`

ログインユーザーの週間デフォルト可否プロファイルを取得する。

**クエリパラメータ**
| パラメータ | 型 | 必須 | 説明 |
|-----------|---|------|------|
| `team_id` | Long | 必須 | チーム ID |

**レスポンス（200 OK）**
```json
{
  "data": [
    {
      "id": 1,
      "day_of_week": 0,
      "start_time": null,
      "end_time": null,
      "preference": "AVAILABLE",
      "note": null
    },
    {
      "id": 2,
      "day_of_week": 2,
      "start_time": "09:00",
      "end_time": "12:00",
      "preference": "ABSOLUTE_REST",
      "note": "大学の授業のため"
    }
  ]
}
```

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | チームメンバーではない |

---

#### `PUT /api/v1/shifts/availability`

週間デフォルト可否プロファイルを一括更新する。既存レコードを全削除して全件 INSERT する置換方式。

**リクエストボディ**
```json
{
  "team_id": 5,
  "availabilities": [
    { "day_of_week": 0, "start_time": null, "end_time": null, "preference": "AVAILABLE", "note": null },
    { "day_of_week": 2, "start_time": "09:00", "end_time": "12:00", "preference": "ABSOLUTE_REST", "note": "大学の授業のため" },
    { "day_of_week": 4, "start_time": null, "end_time": null, "preference": "PREFERRED", "note": "金曜は終日可" },
    { "day_of_week": 6, "start_time": null, "end_time": null, "preference": "WEAK_REST", "note": "日曜は家族と過ごしたいができれば休みたい" }
  ]
}
```

- `availabilities`: 最大50件。空配列の場合は全件削除（プロファイルなし = 全曜日の初期値なし）
- `day_of_week`: 0〜6（月〜日）

**レスポンス（200 OK）**: 更新後の全プロファイルを返却

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー（50件超過、day_of_week 範囲外等） |
| 403 | チームメンバーではない |

---

#### `GET /api/v1/shifts/hourly-rate`

ログインユーザーの時給設定を取得する。

**クエリパラメータ**
| パラメータ | 型 | 必須 | 説明 |
|-----------|---|------|------|
| `team_id` | Long | 必須 | チーム ID |

**レスポンス（200 OK）**
```json
{
  "data": {
    "current_rate": {
      "id": 1,
      "hourly_rate": 1200.00,
      "effective_from": "2026-01-01"
    },
    "history": [
      { "id": 1, "hourly_rate": 1200.00, "effective_from": "2026-01-01" },
      { "id": 0, "hourly_rate": 1100.00, "effective_from": "2025-04-01" }
    ]
  }
}
```

- `current_rate`: `effective_from <= TODAY` の最新レコード。未設定の場合は `null`
- `history`: 時給改定履歴（新しい順）

**認可**（認可根治 Wave6 追加戦 / CMP-261125-2114 で `ShiftHourlyRateFacade`（tx の外）＋ `ShiftHourlyRateAuthorizer#checkHourlyRateAccess` へ移設。時給閲覧切替を読むため tx の中では行わない）

`01_db_design.md` の「時給の閲覧権限: 本人 + ADMIN / DEPUTY_ADMIN のみ」に準拠する。

| 呼び出し元 | `user_id` が本人 | `user_id` が他メンバー |
|---|---|---|
| SYSTEM_ADMIN（チームロール無し） | **403**（CMP-261125-2114: SYSTEM_ADMIN を特別扱いしない） | **403** |
| 当該チームの ADMIN / `MANAGE_SHIFTS` 付き DEPUTY_ADMIN | 許可 | 許可（対象も当該チームのメンバーである場合のみ）|
| `MANAGE_SHIFTS` 無しの DEPUTY_ADMIN | 許可 | 時給閲覧切替（`deputyHourlyRateViewEnabled`）が ON のときだけ許可（既定 OFF は **403**） |
| 当該チームの一般メンバー | 許可 | **403** |
| 当該チームの非メンバー（別チーム ADMIN 含む）| **403** | **403** |

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | チームメンバーではない / 他メンバーの時給を管理権限なしで参照した |

---

#### `POST /api/v1/shifts/hourly-rate`

> ※ 旧設計は PUT。実装は POST に変更（`ShiftAvailabilityController#createHourlyRate`、Service 側で upsert）。

管理者が対象メンバーの時給を登録・訂正する。本人による閲覧は引き続き可能だが、一般メンバーの自己登録・自己訂正は許可しない（CMP-261021-0659）。

**クエリパラメータ**
| パラメータ | 型 | 必須 | 説明 |
|-----------|---|------|------|
| `teamId` | Long | 必須 | チーム ID |

**リクエストボディ**
```json
{
  "userId": 12,
  "hourlyRate": 1200.00,
  "effectiveFrom": "2026-04-01"
}
```

- `userId`: 必須。時給を設定する対象メンバー
- `hourlyRate`: 必須。正の数（0 と負数は不可）で、上限は 100,000 円/時（ちょうどは可。CMP-261223-1612）
- `effectiveFrom`: 必須。未来日も過去日も指定可能（過去日指定で「入社時の時給を遡って登録」に対応）
- 同一 `effectiveFrom` のレコードが既存の場合は上書き更新
- 上限を超える値は 400（`COMMON_001`）で、`fieldErrors` の `hourlyRate` に利用者の言語で上限額入りの文言が付く。何も登録・変更しない
- 上限を設ける前に登録された超過額の行は書き換えない。読み取りも給与概算などの計算も元の額のまま扱う（同日訂正する場合は上限以下の額にする）

**レスポンス（201 Created）**: 設定した時給を単票（`HourlyRateResponse`）で返却

**認可**（CMP-261021-0659 / 実装は `ShiftHourlyRateAuthorizer#checkHourlyRateWriteAccess`）

登録・同日訂正は、対象が本人か他人かにかかわらず、呼び出し元が当該チームの ADMIN または `MANAGE_SHIFTS` を持つ DEPUTY_ADMIN であり、
かつ**対象ユーザーも当該チームのメンバーである**ことを要求する（対象側 BOLA 封鎖）。
CMP-261125-2114 で SYSTEM_ADMIN の短絡と「DEPUTY_ADMIN 一律許可」を廃止した（判定は `ShiftManageAccessGate#requireManage`）。時給閲覧切替が ON でも登録・訂正・削除は許可しない。
拒否は upsert より前に行い、時給・履歴を変更しない。参照は従来の本人 + 管理者という判定を維持する。

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー（`COMMON_001`。時給の上限超過を含む） |
| 401 | 未認証 |
| 403 | 当該チームの管理権限がない（本人への登録・訂正を含む） / 対象ユーザーが当該チームの非メンバー |

---

#### `GET /api/v1/shifts/hourly-rates`（CMP-260912-1525 で実装）

チームメンバーの「基準日時点で有効な時給」を**一括で**取得する。時給設定画面が
全メンバーの現在時給を並べるための経路。

**なぜ単数 `/hourly-rate` の反復ではだめか**: 1 人ずつ引くとメンバー数ぶんの HTTP 往復と
クエリが出る。本 EP は相関副問い合わせで「ユーザーごとに基準日以下で最新の適用開始日の行」を
選ぶ 1 クエリにまとめており、処理量はメンバー数 N に比例する（`ShiftHourlyRateRepository#findEffectiveRatesByTeam`）。

**クエリパラメータ**
| パラメータ | 型 | 必須 | 説明 |
|-----------|---|------|------|
| `teamId` | Long | 必須 | チーム ID |
| `date` | LocalDate (ISO) | 必須 | 基準日。この日時点で有効な時給を返す |

**レスポンス（200 OK）** — 単数 EP と同じ `HourlyRateResponse` の配列。
**基準日時点で時給が未設定のユーザーは含まれない**（画面側は返ってきた `userId` で突き合わせ、
含まれないメンバーを「未設定」として表示する）。

```json
{
  "data": [
    { "id": 100, "userId": 10, "teamId": 3, "hourlyRate": 1200.00,
      "effectiveFrom": "2026-01-01", "createdAt": "2026-01-01T00:00:00" },
    { "id": 101, "userId": 11, "teamId": 3, "hourlyRate": 1100.00,
      "effectiveFrom": "2025-10-01", "createdAt": "2025-10-01T00:00:00" }
  ]
}
```

**認可は 2 軸ある。どちらか一方では足りない。**

1. **誰が呼べるか（ロールの検査）**: 返す内容に他メンバーの時給（金銭情報）が必ず含まれるため、
   単数 EP の「本人 + 当該チームの ADMIN/DEPUTY_ADMIN」のうち
   **ADMIN／`MANAGE_SHIFTS` 付き DEPUTY_ADMIN（時給閲覧切替 ON の DEPUTY_ADMIN を含む）だけ**を許可する（SYSTEM_ADMIN は特別扱いしない）。
   一般メンバーは自分の時給を単数 EP で従来どおり読めるため、本 EP を一律拒否しても機能は失われない。
2. **誰の時給を返すか（対象の絞り込み）**: **在籍中のメンバーに限る**
   （`AccessControlService#listActiveMemberIds` が `memberships.left_at IS NULL` で 1 クエリ取得し、
   その ID 集合でクエリを絞る）。

> ⚠️ 2 を落とすと認可の回帰になる。単数 EP は `checkHourlyRateAccess` が
> **対象ユーザーの現在の所属**まで確認していた（`checkMembership(targetUserId, ...)`）。
> 一括取得を `teamId` だけで引くと、**時給を設定されたあとに脱退した元メンバーの金銭情報まで返る**。
> 「1 件ずつなら効いていた対象側のチェックが、まとめて取ると効かなくなる」典型であり、
> 性能改善のための一括化では必ず起きうる（CMP-260912-1525 の Codex 検分 P1 で検出）。

**インデックス**: `idx_shr_team_user_from (team_id, user_id, effective_from)`（`V213` で追加）。
既存の一意インデックス `uq_shr_user_team_from` は左端が `user_id` のため `team_id = ?` を絞れず、
履歴が複数チームに蓄積すると `shift_hourly_rates` 全体の走査になる
（＝一括化による性能改善が全テナントの履歴件数に比例して劣化する）。
外側の検索条件と相関副問い合わせの `MAX(effective_from)` の両方をこの 1 本で支える。

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | 当該チームの ADMIN でも `MANAGE_SHIFTS` を持つ DEPUTY_ADMIN でもない（時給閲覧切替 ON の DEPUTY_ADMIN は閲覧のみ可） |

---

#### `GET /api/v1/shifts/hourly-rates/upcoming`（CMP-261014-1426 で実装）

在籍中のメンバーごとに、**基準日より後（`effective_from > date`）で最も近い 1 行**を一括で取得する。
時給設定画面が、現在の時給が無く未来の時給だけがある人を「未設定」ではなく「適用開始前」と表示するための経路。
`/hourly-rates` の「含まれない＝基準日時点で有効な時給が無い」契約は変えない。

**クエリパラメータ**
| パラメータ | 型 | 必須 | 説明 |
|-----------|---|------|------|
| `teamId` | Long | 必須 | チーム ID |
| `date` | LocalDate (ISO) | 必須 | 基準日。この日より後に適用が始まる時給を返す（当日は含まない） |

**レスポンス（200 OK）** — `/hourly-rates` と同じ `HourlyRateResponse` の配列。
未来の時給が複数ある人は、適用開始日が最も近い 1 行だけ。未来の時給が無い人は含まれない。在籍者が 0 人なら空配列。
現在の時給と未来の時給の両方がある人も含まれる（どちらを表示するかは画面側が決める）。
時給設定画面は、現在の時給が無い人だけに「適用開始前」と金額・開始日を出し、「編集」を開くとその金額と開始日が入る（保存すると同じ日の訂正になる）。

**認可**は `/hourly-rates` と同じ（`ShiftHourlyRateFacade` が `ShiftManageAccessGate#requireHourlyRateViewOrDeny` で判定し、
`AccessControlService#listActiveMemberIds` の在籍中メンバーに対象を限る。脱退した元メンバー・他チームの時給は返さない）。
時給の取得は在籍者 ID の取得とは別の 1 クエリ（`ShiftHourlyRateRepository#findUpcomingRatesByTeam`）で、
在籍者が 0 人なら実行しない。索引は `idx_shr_team_user_from` を使う（DB 変更なし）。

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | `teamId`・`date` の欠落、`date` の形式不正 |
| 401 | 未認証 |
| 403 | `/hourly-rates` と同じ（一般メンバー、時給閲覧切替 OFF の権限なし DEPUTY_ADMIN、他チームの ADMIN、脱退済みの管理者、チームロールの無い SYSTEM_ADMIN） |

---

#### `PUT /api/v1/shifts/hourly-rates/{userId}` 【v2 計画・現状未実装】

> ※ 管理者によるメンバー時給設定 API。現状未実装、v2 で対応予定。

管理者がメンバーの時給を設定する。メンバー本人が設定していない場合に管理者が代理登録するケースを想定。

**リクエストボディ**
```json
{
  "team_id": 5,
  "hourly_rate": 1300.00,
  "effective_from": "2026-04-01"
}
```

**レスポンス（200 OK）**: 対象ユーザーの時給履歴を返却

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | ユーザーがチームメンバーではない |

---

#### `POST /api/v1/shifts/schedules/{id}/auto-assign`【v2 新規】

自動割当は `ADJUSTING` のシフト表で実行する。新しい実行が成功すると、新規提案の保存と同じトランザクションで旧実行の未反映提案を `REVOKED` にする。新規提案が0件の場合も同様。失敗した実行や実行中の処理が既存の有効な提案セットを置換することはない。確定済みの割当と手動の担当は保持する。

**リクエストボディ**
```json
{
  "strategy": "GREEDY_V1",
  "parameters": {
    "preference_weight": 1.0,
    "fairness_weight": 0.5,
    "consecutive_penalty_weight": 0.8,
    "respect_work_constraints": true,
    "overwrite_existing": false
  }
}
```

- `strategy`: 必須。`GREEDY_V1` のみサポート（MVP）。将来 `CSP_V1` 等を追加
- `parameters`: 任意。省略時は Java 側の `GreedyShiftAssignmentStrategy` のデフォルト値を使用
  - `preference_weight`: 希望強度スコアの重み（デフォルト 1.0）
  - `fairness_weight`: 夜勤公平性スコアの重み（デフォルト 0.5）
  - `consecutive_penalty_weight`: 連勤ペナルティ重み（デフォルト 0.8）
  - `respect_work_constraints`: true = ハード制約として扱う（デフォルト true）。false = ソフト制約（警告のみ）
  - `overwrite_existing`: true = 既存の `CONFIRMED` 割当も提案対象に含める（上書き）。false = 空きスロットのみ対象（デフォルト）

**レスポンス（201 Created / 同期完了時）**
```json
{
  "data": {
    "run_id": 1024,
    "status": "SUCCEEDED",
    "strategy": "GREEDY_V1",
    "schedule_id": 1,
    "started_at": "2026-04-23T10:00:00+09:00",
    "finished_at": "2026-04-23T10:00:02+09:00",
    "duration_ms": 2150,
    "slots_total": 100,
    "slots_filled": 95,
    "warnings_summary": { "vacancy": 5, "constraint_violations": 2 }
  }
}
```

**レスポンス（202 Accepted / 非同期受付時・将来拡張用）**
```json
{
  "data": {
    "run_id": 1024,
    "status": "RUNNING",
    "strategy": "GREEDY_V1",
    "schedule_id": 1,
    "started_at": "2026-04-23T10:00:00+09:00"
  }
}
```

- 実行は同期処理（MVP）。100スロット×100名規模なら3秒以内で `201 Created` を返却。詳細な割当結果は `GET /shifts/assignment-runs/{runId}` で取得
- 将来 CSP ソルバ等で処理が長引く場合は `202 Accepted` を返して非同期化。クライアントは `status` フィールドで分岐（`SUCCEEDED` / `RUNNING`）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー / 未対応の strategy |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | シフトスケジュールが存在しない |
| 409 | `ADJUSTING` 以外のステータス / 既に `RUNNING` 中の実行がある |
| 429 | レートリミット超過（同一スケジュールで1分以内に3回実行） |

---

#### `POST /api/v1/shifts/schedules/{id}/auto-assign/confirm`【v2 新規】

目視確認済みの実行（`CONFIRMED`）について、指定された `PROPOSED` の提案を `CONFIRMED` に変更し、対象枠の現在の担当に追加する。確定はスケジュール単位のロック内で行い、手動の担当と既存の確定済み割当を保持する。

**リクエストボディ**
```json
{
  "runId": 1024,
  "assignmentIds": [50001],
  "scheduleVersion": 3
}
```

3項目とも必須。対象実行の詳細 GET から確定する提案 ID を選び、1件以上を `assignmentIds` に指定する。ボードはスケジュール詳細 GET の `version` を `scheduleVersion` として送る。確定対象が0件ならボードはこの要求を送らない。

**レスポンス（200 OK）**

ボディなし。既に確定した提案を再送しても担当の追加は行わない。確定後に手動で外した担当もそのままとする。

**エラーレスポンス**

| ステータス | 条件 |
|-----------|------|
| 400 | 必須項目の欠落、空の `assignmentIds` などのバリデーションエラー |
| 404 | 対象実行が存在しない、パスのシフト表と一致しない、または対象の管理権限がない |
| 409 | 実行が目視確認済みの `CONFIRMED` 状態にない（`SHIFT_025`）。今回確定する提案が同じシフト表の既存割当や他の確定対象提案と時間帯で重なる場合は `SHIFT_042` と `error.details.conflicts` を返し、提案の状態と枠の割当を保持する |

---

#### `DELETE /api/v1/shifts/schedules/{id}/auto-assign`【v2 新規】

対象実行を明示的に破棄し、その実行に残る `PROPOSED` の提案を `REVOKED` にする。確定済みの割当と手動の担当は保持し、以前の実行の提案は復活しない。

**リクエストボディ**

実行 ID を JSON の数値で指定する。

```json
1024
```

**レスポンス（204 No Content）**

対象実行が存在しない、パスのシフト表と一致しない、または対象の管理権限がない場合は 404。

---

#### `GET /api/v1/shifts/schedules/{id}/assignment-runs`【v2 新規】

自動割当の実行履歴を開始日時と ID の降順で取得する。割当明細は対象の実行を選んだ時点で詳細 GET から取得する。

**レスポンス（200 OK）**

```json
{
  "data": [
    {
      "id": 1024,
      "scheduleId": 1,
      "strategy": "GREEDY_V1",
      "status": "SUCCEEDED",
      "triggeredBy": 10,
      "startedAt": "2026-04-23T10:00:00",
      "completedAt": "2026-04-23T10:00:02",
      "slotsTotal": 100,
      "slotsFilled": 95
    }
  ]
}
```

対象シフト表が存在しない、または越境の場合は 404。同チームの所属者で管理権限（MANAGE_SHIFTS）が無い場合は 403。

**【CMP-260905-1630】未公開のシフト表**（DRAFT・公開を経ずに ARCHIVED）: 閲覧権限（`canView`）の無い同チームの一般メンバーには、不在 ID と同じ 404 `SHIFT_001` を返す（管理権限の 403 より先に秘匿）。閲覧切替 ON の DEPUTY_ADMIN（MANAGE_SHIFTS 無し）・SUPPORTER・user_roles のみの ADMIN は 403。詳細は [05_unpublished_visibility.md §3.7](05_unpublished_visibility.md#37-参照系の未公開存在秘匿cmp-260905-1630)（EP 表は §3.7.1）

---

#### `GET /api/v1/shifts/assignment-runs/{runId}`【v2 新規】

対象実行の詳細を取得する。`assignments` は `PROPOSED`・`CONFIRMED`・`REVOKED` の明細を含む。ボードはこの明細で担当者と枠の目視確認を行い、確定時には `PROPOSED` の提案 ID だけを送る。途中から再開する場合は目視確認日時も参照する。

**レスポンス（200 OK）**

```json
{
  "data": {
    "id": 1024,
    "scheduleId": 1,
    "strategy": "GREEDY_V1",
    "status": "CONFIRMED",
    "visualReviewConfirmedBy": 10,
    "visualReviewConfirmedAt": "2026-04-23T10:15:00",
    "visualReviewNote": "担当者の配置を確認",
    "assignments": [
      {
        "id": 50001,
        "slotId": 101,
        "userId": 10,
        "status": "PROPOSED",
        "score": 45
      }
    ]
  }
}
```

対象実行が存在しない、または対象の管理権限がない場合は 404。

---

#### `PATCH /api/v1/shifts/slots/{id}/assignments`【v2 新規】

D&D UI 用の差分割当 API。個別ユーザーの追加・削除を `shift_slots.assigned_user_ids` に即時反映する。**楽観的更新（optimistic UI）対応**: クライアント側で即座に UI を更新し、サーバ検証で失敗したら差し戻す。

**リクエストボディ**
```json
{
  "add_user_ids": [12],
  "remove_user_ids": [10],
  "slot_version": 3
}
```

- `add_user_ids`: 追加する user_id の配列（0件可）
- `remove_user_ids`: 削除する user_id の配列（0件可）
- `slot_version`: 必須。スロットの楽観的ロック。**【CMP-261008-1253】** 64 bit 整数（`Long`・OpenAPI `int64`）。`shift_slots.version`（BIGINT）と同じ幅で、2^31 以上の版もそのまま送れる。欠落は 400、現行値と不一致は 409 `SHIFT_018`（どちらも書き込まない）
- 両配列が空の場合は 400 エラー

**レスポンス（200 OK）**
```json
{
  "data": {
    "slot_id": 101,
    "assigned_user_ids": [11, 12, 13],
    "slot_version": 4,
    "warnings": [
      {
        "type": "CONSTRAINT_VIOLATION",
        "user_id": 12,
        "constraint": "MAX_CONSECUTIVE_DAYS",
        "expected": 5,
        "actual": 6,
        "message": "田中太郎さんが6連勤になります"
      }
    ]
  }
}
```

- `warnings`: ハード制約違反（`ABSOLUTE_REST`）は 409 で失敗。ソフト制約（連勤・月次時間等）は警告のみで成功

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー（add/remove 両方空、無効な user_id 等）/ **【CMP-261123-1821】** 新たに入る者に、枠のシフト表のチームの現役メンバーでない者（他チーム所属・非所属・SUPPORTER・存在しない・非 ACTIVE・論理削除済み）が含まれる（`SHIFT_049`。`PATCH /slots/{id}` の `assignedUserIds` 置換と `/move` も同じ） |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | スロットが存在しない |
| 409 | 楽観ロック（`SHIFT_018`）/ 必要人数超過（`SHIFT_017`）/ **【CMP-261125-2115】** 追加する人が、同じシフト表の時間が重なる別の枠、またはこの枠にすでにいる（`SHIFT_042`）。`error.details.conflicts` に相手の枠（`userId`・`slotId`・`slotDate`・`startTime`・`endTime`・`endsNextDay`、`slotId` 昇順）を返し、何も保存しない。部分重なり・包含・日またぎを含む。端点が接するだけ・別のシフト表は重ならない |

**【CMP-261125-2115】重なりの扱い**: 旧仕様の `warnings[].code = "ASSIGNMENT_OVERLAP"`（200＋警告）は廃止した。規則の詳細は [06_manual_authoring.md §11.3.5](06_manual_authoring.md)。解除した人の予算消化（PLANNED）と個人 ToDo は、コミット後に Listener が取消す（§03）。

**【CMP-261123-1821】追加先の所属検証**: 枠の割当に**新たに入る**ユーザーは、**枠が属するシフト表のチーム**の現役メンバー（`isRegularMemberOrAbove`＝MEMBER 以上・SUPPORTER でない、かつ `users.status = ACTIVE` で論理削除されていない）でなければならない。1人でも満たさなければ全体を 400 `SHIFT_049` で拒否し、何も保存しない。操作者の権限（当該チームの ADMIN/DEPUTY_ADMIN）とは別の検査で、操作者自身のチームに属する者でも、枠のチームに属さなければ拒否する。**存在オラクル防止**: 存在しないユーザーと他チームのユーザーは同一の応答（status・code・message）にする。検査は version 照合・人数超過の判定より前に行う。

塞いだ経路（すべて枠起点の管理操作で、認可の後に検査する）:
1. `PATCH /slots/{id}/assignments` の `addUserIds`（`addUserIds` / `removeUserIds` は各 200 件まで。超過は 400）。
2. `PATCH /slots/{id}` の `assignedUserIds`（割当の丸ごと置換）。**親・枠のロック取得後の現在の割当に無い人（差分）だけ**を、書き込みと同じトランザクションの中で検査する（並行する `removeUserIds` で外れたばかりの不適格者が、古い一覧との比較で「既存」扱いになるのを防ぐ。検査本体は Facade が関数として渡し、Service は `AccessControlService` に依存しない）。既に入っている人は、その後に脱退・凍結していても置換で残せる（外す操作を妨げない）。
3. `POST /slots/{id}/assignments/move` の `userId`（移動先に新たに入る人。移動元で適格だった人が、その後に不適格になっていても持ち込めない）。
- `PATCH /slots/{id}` の `assignedUserIds` は 200 件まで（超過は 400）。
- 枠の作成・一括作成（`POST /schedules/{id}/slots` ほか）は初期割当を受け取らない（`assignedUserIds` を持たない）ため対象外。

範囲外（意図的）:
- 自動割当の確定（`/confirm`）時の再検査は行わない。候補は希望の提出者に限られ、提出時に所属を検証している。提出後に脱退した人が候補に残りうる件は別件（越境ではない）。
- 検査（`ShiftSlotFacade`）と書き込み（`ShiftSlotService` の tx）は別トランザクション。検査後・書き込み前に脱退・資格変更があった場合の窓は許容する（シフト表の親ロックは所属を保護しない。`ShiftSwapFacade` の受諾者再検査と同じ割り切り）。

**【CMP-261010-1432】version の返却**: 枠の応答（`GET /schedules/{id}/slots` の各要素・`PATCH /slots/{id}`・本 API）はトップレベルに `version`（`shift_slots.version` の更新後の値）を返す。クライアントは次の操作でその値を `slotVersion` に送る（`0` 固定送信は 2 回目以降の操作で 409 `SHIFT_018` になる）。

#### `POST /api/v1/shifts/slots/{id}/assignments/move`【CMP-261010-1432 新規】

ボードの D&D で「枠 X の割当メンバーを枠 Y へ移す」操作を **1 トランザクション** で行う。削除と追加を 2 回の `PATCH /assignments` に分けると、追加が拒否されたときに移動元の割当だけが失われるため、本 API を使う。

**リクエストボディ**
```json
{
  "targetSlotId": 102,
  "userId": 12,
  "sourceSlotVersion": 3,
  "targetSlotVersion": 5
}
```

- パスの `{id}` が移動元の枠。`targetSlotId` は**同じシフト表**の別の枠であること
- `sourceSlotVersion` / `targetSlotVersion`: 必須。両枠の楽観的ロック（現行値と一致しなければ 409）

**レスポンス（200 OK）**: `{ "source": <ShiftSlotResponse>, "target": <ShiftSlotResponse> }`。両枠とも更新後の `version` を含む。移動先の枠が、同じシフト表の別の枠（移動元は除く）と時間が重なる場合は 409 `SHIFT_042` で拒否する（【CMP-261125-2115】旧: `target.warnings` に警告）

**認可・存在秘匿**: `PATCH /slots/{id}/assignments` と同じ（当該チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN。SYSTEM_ADMIN は特別扱いしない）。移動先の検査は認可の後に行い、別シフト表（同チーム）・別チームの枠・不在の枠は**いずれも不在と同一の 404 `SHIFT_002`**（status・code・message まで一致）

**エラーレスポンス**（いずれの拒否でも両枠とも変更しない）
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー / 移動元と移動先が同じ枠（`COMMON_001`）/ 移動先が満員（`SHIFT_017`） |
| 403 | 同チームの一般メンバー・SUPPORTER（`COMMON_002`） |
| 404 | 移動元・移動先の枠が不在、越境、移動先が別シフト表（`SHIFT_002`） |
| 409 | version 不一致（`SHIFT_018`）/ 移動元に当該メンバーが割り当てられていない（`SHIFT_046`）/ 移動先に既に割り当て済み・同じシフト表の時間が重なる別枠に割当済み（`SHIFT_042`。`error.details.conflicts` に相手の枠。【CMP-261125-2115】部分重なり・包含・日またぎも拒否） |
| 409 | 楽観的ロック競合 / 追加対象ユーザーが ABSOLUTE_REST を提出している / PUBLISHED 状態で時間帯・必要人数変更に該当する操作 |

---

#### `GET /api/v1/shifts/teams/{teamId}/work-constraints`

> ※ 旧設計は `/shifts/work-constraints`（フラット）。実装は `/shifts/teams/{teamId}/work-constraints` のチームスコープに変更（`MemberWorkConstraintController`、複数チーム所属時の制約管理に対応）。

#### 【旧パス】`GET /api/v1/shifts/work-constraints`【v2 新規】

チームの勤務制約一覧（デフォルト + 個別オーバーライド）を取得する。

**クエリパラメータ**
| パラメータ | 型 | 必須 | 説明 |
|-----------|---|------|------|
| `team_id` | Long | 必須 | チーム ID |

**レスポンス（200 OK）**
```json
{
  "data": {
    "default": {
      "max_monthly_hours": 160.00,
      "max_monthly_days": 23,
      "max_consecutive_days": 5,
      "max_night_shifts_per_month": 8,
      "min_rest_hours_between_shifts": 11.00,
      "note": null
    },
    "overrides": [
      {
        "user": { "id": 10, "display_name": "田中太郎" },
        "max_monthly_hours": 80.00,
        "max_monthly_days": null,
        "max_consecutive_days": null,
        "max_night_shifts_per_month": null,
        "min_rest_hours_between_shifts": null,
        "note": "学生のため月80時間まで"
      }
    ]
  }
}
```

- `default`: チームデフォルト（`user_id IS NULL` のレコード）。未設定なら `null`
- `overrides`: 個別オーバーライド（`user_id IS NOT NULL`）の配列
- 本人（非管理者）は **自分の制約のみ閲覧可能**（フィルタ後の `overrides` を返却）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | チームメンバーではない |

---

#### `PUT /api/v1/shifts/teams/{teamId}/work-constraints/default`

> ※ 旧設計は `/shifts/work-constraints`（フラット）。実装は `/shifts/teams/{teamId}/work-constraints/default` のチームスコープ。

#### 【旧パス】`PUT /api/v1/shifts/work-constraints`【v2 新規】

チームデフォルトの勤務制約を更新する。ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）のみ。

**リクエストボディ**
```json
{
  "team_id": 5,
  "max_monthly_hours": 160.00,
  "max_monthly_days": 23,
  "max_consecutive_days": 5,
  "max_night_shifts_per_month": 8,
  "min_rest_hours_between_shifts": 11.00,
  "note": null
}
```

- 全項目が NULL 可能。NULL を明示的に送信するとその制約は適用されない
- 全項目 NULL の場合はデフォルトレコードを削除（`DELETE` 相当の挙動）

**レスポンス（200 OK）**: 更新後の `default` オブジェクトを返却

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー（負値、上限超過等） |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |

---

#### `PUT /api/v1/shifts/teams/{teamId}/work-constraints/members/{userId}`

> ※ 旧設計は `/shifts/work-constraints/{userId}`（フラット）。実装は `/shifts/teams/{teamId}/work-constraints/members/{userId}` のチームスコープ。

#### 【旧パス】`PUT /api/v1/shifts/work-constraints/{userId}`【v2 新規】

メンバー個別の勤務制約を設定・更新する。

**リクエストボディ**: `PUT /api/v1/shifts/work-constraints` と同一スキーマ（`team_id` 必須）

**レスポンス（200 OK）**: 更新後の個別制約オブジェクトを返却

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | ユーザーがチームメンバーではない |

---

#### `DELETE /api/v1/shifts/teams/{teamId}/work-constraints/members/{userId}`

> ※ 旧設計は `/shifts/work-constraints/{userId}`（フラット）。実装は `/shifts/teams/{teamId}/work-constraints/members/{userId}` のチームスコープ。

#### 【旧パス】`DELETE /api/v1/shifts/work-constraints/{userId}`【v2 新規】

メンバー個別の勤務制約を削除し、チームデフォルトに戻す。

**レスポンス（204 No Content）**

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 404 | 個別制約レコードが存在しない |

---

#### `POST /api/v1/shifts/change-requests`【v2.1 新規】

確定前（`COLLECTING / ADJUSTING`）のスケジュールに対して、メンバーが変更依頼を作成する。`DRAFT`（未公開）は CMP-260905-1630 で受付対象から外した（閲覧権限の無いメンバーには不在と同じ 404 `SHIFT_001`、閲覧権限のある管理者の形には 409 `SHIFT_012`。詳細は [05_unpublished_visibility.md §3.7](05_unpublished_visibility.md#37-参照系の未公開存在秘匿cmp-260905-1630)）。

**リクエストボディ**
```json
{
  "schedule_id": 1,
  "slot_id": 101,
  "request_type": "SWAP_SELF",
  "target_user_id": 12,
  "target_slot_id": null,
  "target_slot_date": null,
  "reason": "その日は通院予約が入ってしまいました。誰かと交代してもらえないでしょうか"
}
```

- `schedule_id`: 必須。`status ∈ {COLLECTING, ADJUSTING}` のスケジュールであること（CMP-260905-1630 で DRAFT を除外）
- `slot_id`: 任意。特定スロットを対象にする場合のみ。NULL は日付/スケジュール全体に対する依頼
- `request_type`: 必須。`SWAP_SELF / CHANGE_DATE / CHANGE_SLOT / CANCEL_SELF / OTHER` のいずれか
- `target_user_id`: 任意（`SWAP_SELF` のヒント）
- `target_slot_id`: 任意（`CHANGE_SLOT` のヒント）
- `target_slot_date`: 任意（`CHANGE_DATE` のヒント）
- `reason`: 必須・最大1000文字。理由のテンプレートボタン（「通院」「家族の用事」「大学の試験」等）から選べる UI を提供（ADHD 配慮で入力摩擦ゼロ）

**レスポンス（201 Created）**: 作成された change_request を返却（`status: "OPEN"`）

- 管理者全員（ADMIN + `MANAGE_SHIFTS` を持つ DEPUTY_ADMIN）にプッシュ + アプリ内通知（「田中さんから変更依頼が届いています」）
- ApplicationEvent: `ShiftChangeRequestCreatedEvent`
- 依頼者本人（管理者が自分で出した依頼）には送らない（自己通知なし）。宛先・遷移先・文言の確定事項は `01_db_design.md` の `shift_change_requests`「通知」を参照
- 監査ログ: `SHIFT_CHANGE_REQUEST_CREATED`

**権限モデル（IDOR 防止）**
- MEMBER / DEPUTY_ADMIN の依頼範囲は **自分に関する範囲のみ**:
  - `request_type = SWAP_SELF / CANCEL_SELF / CHANGE_DATE / CHANGE_SLOT`: 対象 slot の `assigned_user_ids` に自分が含まれる、または自分が未割当で当該日に関する依頼のみ可。他人の割当スロットを指定した場合は 403
  - `request_type = OTHER`: `slot_id = NULL` のみ許可（特定他者のスロットを指すには必ず 403）
- ADMIN は全範囲可能（ただし管理者は通常 API を使わず直接編集する運用）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | バリデーションエラー（reason 空、request_type 不正、target_slot_id が他スケジュール等） |
| 403 | チームメンバーではない / 他人の割当に対する依頼 / SUPPORTER・GUEST |
| 404 | schedule_id / slot_id が存在しない |
| 409 | `status` が `PUBLISHED / ARCHIVED`（shift_swap_requests の管轄に案内）。`SHIFT_012`（INVALID_SCHEDULE_STATUS）。**【CMP-261010-1432】で実装**（それまで状態を見ずに作成していた）。認可（非メンバーは不在と同一の 404）の後に判定し、行は作らない |
| 429 | 同一スケジュールに対する自分の `OPEN` 状態の依頼数が 5 件を超過 |

---

#### `GET /api/v1/shifts/change-requests`【v2.1 新規】

変更依頼の一覧を取得する。

**クエリパラメータ**
| パラメータ | 型 | 必須 | 説明 |
|-----------|---|------|------|
| `schedule_id` | Long | 必須 | 対象スケジュール |
| `status` | String | — | `OPEN,ACCEPTED,REJECTED,WITHDRAWN` カンマ区切り（デフォルト: 全件） |
| `request_type` | String | — | 種別フィルタ |
| `requester_user_id` | Long | — | 依頼者フィルタ（ADMIN のみ指定可。非管理者は強制的に自分の ID で絞り込まれる） |
| `cursor` / `limit` | — | — | ページネーション（limit デフォルト 20、最大 50） |

**レスポンス（200 OK）**
```json
{
  "data": [
    {
      "id": 501,
      "schedule_id": 1,
      "slot_id": 101,
      "requester": { "id": 10, "display_name": "田中太郎" },
      "request_type": "SWAP_SELF",
      "target_user": { "id": 12, "display_name": "高橋次郎" },
      "target_slot_id": null,
      "target_slot_date": null,
      "reason": "通院予約のため",
      "status": "OPEN",
      "reviewed_by": null,
      "reviewed_at": null,
      "admin_note": null,
      "version": 0,
      "created_at": "2026-04-23T10:00:00+09:00"
    }
  ],
  "meta": { "next_cursor": null, "has_more": false }
}
```

- **【CMP-261010-1432】実装上の応答形**: 各要素のトップレベルに `requesterName`（依頼者の表示名。退会者など解決できない場合は `null`）を持つ。名前解決は一覧 1 回のバッチ（`NameResolverService#resolveUserDisplayNames`）で行い、件数に依らずクエリ数は一定。`requestInfo.requestedBy`（userId）は従来どおり残す
- **権限フィルタ**: MEMBER は自分の依頼のみ返却（バックエンドで強制適用。URL 直打ちで他人の一覧は取得不可）。ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）はスケジュール全体を閲覧可能
- **管理画面ソート**: `status = OPEN` を先頭に、続いて `created_at DESC` の複合ソート（未処理を優先表示）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | 在籍の無い所属者（user_roles のみの ADMIN） |
| 404 `SHIFT_001` | schedule_id が存在しない／越境（チームに所属していない） |
| 404 `SHIFT_001` | 【CMP-260905-1630】未公開のシフト表（DRAFT・公開を経ずに ARCHIVED）を、閲覧権限（`canView`）の無い人（一般メンバー・SUPPORTER。自分の依頼が残っていても）が指定した。不在 ID と同じ応答。詳細は [05_unpublished_visibility.md §3.7](05_unpublished_visibility.md#37-参照系の未公開存在秘匿cmp-260905-1630)（EP 表は §3.7.1） |

---

#### `GET /api/v1/shifts/change-requests/{id}`【v2.1 新規】

変更依頼の詳細を取得する。

**レスポンス（200 OK）**: 一覧の1要素と同一スキーマ

- MEMBER は自分の依頼のみ閲覧可能（他人の ID を URL に入れると 403）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | 自分の依頼ではない（非管理者） |
| 404 | 依頼が存在しない |

---

#### `PATCH /api/v1/shifts/change-requests/{id}/review`【v2.1 新規】

管理者が変更依頼を受諾（ACCEPTED）または却下（REJECTED）する。

**リクエストボディ**
```json
{
  "action": "ACCEPTED",
  "admin_note": "別日で調整しました。ご確認ください",
  "version": 0
}
```

- `action`: 必須。`ACCEPTED` または `REJECTED`
- `admin_note`: 任意（`REJECTED` の場合は実質必須運用。「理由なし却下は避ける」旨を UI で促す）
- `version`: 必須。楽観的ロック。一覧・詳細で取得した実版（`integer` / `int64`、Java `Long`）をそのまま送る。2^31 以上も受け付ける（CMP-261008-1407）。欠落は 400、不一致は 409 `SHIFT_018` で、どちらも依頼と関連割当を変更しない

**レスポンス（200 OK）**: 更新後の change_request を返却

- **重要（ACCEPTED の運用）**: 本 API は `status` フラグの更新のみで、**実スロットの変更は別途管理者が D&D UI や `PATCH /slots/{id}/assignments` で実施する**。本ボタンは「その作業が終わった」宣言として使う設計。理由: 依頼内容が多岐にわたる（単純な交代 / 別日移動 / スロット削除等）ため、画面上で自由に編集してから「この依頼を受諾した」と記録する方が柔軟
- 依頼者にプッシュ + アプリ内通知（「変更依頼が承認されました」「変更依頼が却下されました: {admin_note}」）
- ApplicationEvent: `ShiftChangeRequestReviewedEvent`
- 監査ログ: `SHIFT_CHANGE_REQUEST_REVIEWED`（`action`, `reviewed_by`, `admin_note` を記録）

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 400 | `action` が ACCEPTED / REJECTED 以外 |
| 403 | ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS）ではない |
| 403 | **【CMP-261010-1432】** `SHIFT_045`: 依頼者本人による審査（自己審査）。SYSTEM_ADMIN も例外なし。自分の依頼は取下げ（`DELETE`）で代替する。判定は `status`・`version` の照合より先に行う（version が古い自己審査も 403 `SHIFT_045`） |
| 404 | 依頼が存在しない |
| 409 | `status != 'OPEN'`（二重審査防止）/ 楽観的ロック競合 |

---

#### `DELETE /api/v1/shifts/change-requests/{id}`【v2.1 新規】

依頼者本人が自分の変更依頼を取下（WITHDRAWN）する。論理フラグ更新のみ（物理削除しない）。

**リクエストボディ**
```json
{
  "version": 0
}
```

**レスポンス（200 OK）**: 更新後の change_request を返却（`status: "WITHDRAWN"`）

- 管理者全員（ADMIN + `MANAGE_SHIFTS` を持つ DEPUTY_ADMIN。依頼者本人が管理者でも本人は除く）にプッシュ + アプリ内通知（未処理一覧から消える旨）
- ApplicationEvent: `ShiftChangeRequestWithdrawnEvent`
- 監査ログ: `SHIFT_CHANGE_REQUEST_WITHDRAWN`

**エラーレスポンス**
| ステータス | 条件 |
|-----------|------|
| 403 | 依頼者本人ではない |
| 404 | 依頼が存在しない |
| 409 | `status != 'OPEN'` / 楽観的ロック競合 |

---

#### `POST /api/v1/shifts/assignment-runs/{runId}/confirm-visual-review`【v2.1 新規】

対象実行の目視確認を記録する。`SUCCEEDED` の実行を `CONFIRMED` にし、確認者・確認日時・任意のメモを保存する。枠への反映は後続の確定操作で行う。

**リクエストボディ**

ボディは任意。メモを残すときは最大500文字の `note` を指定する。

```json
{
  "note": "17時台の有資格者の配置と繁忙時の担当を確認"
}
```

**レスポンス（200 OK）**

ボディなし。成功の応答を受け取れなかった場合や画面を再読込した場合は、対象実行の詳細で目視確認の状態を確認する。既に目視確認済みなら、残存する `PROPOSED` の確定から再開する。

**エラーレスポンス**

| ステータス | 条件 |
|-----------|------|
| 400 | メモが500文字を超えるなどのバリデーションエラー |
| 404 | 対象実行が存在しない、または対象の管理権限がない |
| 409 | 対象実行の状態が `SUCCEEDED` 以外（`SHIFT_026`） |

#### `GET /api/v1/shifts/schedules/{id}/pdf`【v2.2 新規】

確定または確定予定のシフト表を PDF として生成・ダウンロードする。F12.1「PDF 生成共通基盤」の `PdfGeneratorService`・`PdfFileNameBuilder`・`PdfResponseHelper` を利用した同期生成。印刷・紙掲示・メンバー配布（整骨院・飲食店・美容室等の実店舗運営想定）・個人配布を用途とする。

**権限**
- `layout=team`: ADMIN / DEPUTY_ADMIN（`MANAGE_SHIFTS`）のみ
- `layout=personal`:
  - MEMBER: `member_id` が**自分自身の user_id と一致する場合のみ**出力可（未指定時は自動的に自分を対象）
  - ADMIN / DEPUTY_ADMIN: 任意メンバーの個人PDFを出力可
  - SUPPORTER / GUEST: 常に 403（確定シフト閲覧権限はあっても PDF 化は情報の二次配布リスクが高いため不可）

**クエリパラメータ**
| パラメータ | 型 | 必須 | 説明 |
|-----------|---|------|------|
| `layout` | String | 必須 | `team`（チーム全体マトリクス）/ `personal`（個人タイムライン）。その他値は 400 |
| `member_id` | Long | 条件付き | `layout=personal` 時のみ有効・任意。未指定時は認証ユーザー自身。MEMBER は他人 ID 指定で 403 |
| `include_draft_watermark` | Boolean | — | 省略時 FALSE。TRUE かつ schedule.status ∈ {DRAFT, COLLECTING, ADJUSTING} のとき「内部確認用」ウォーターマーク付きで出力（ADMIN/DEPUTY_ADMIN のみ、MEMBER は常に 403）。PUBLISHED の場合はこのフラグに関わらずウォーターマークは付与しない |
| `locale` | String | — | 省略時は `Accept-Language` ヘッダに従う。明示指定可（`ja / en / zh / ko / es / de`）。未対応ロケールは 400 ではなく `ja` フォールバック |

**レスポンス（200 OK）**
```
HTTP 200 OK
Content-Type: application/pdf
Content-Disposition: attachment;
  filename="20260423_shift_team.pdf";
  filename*=UTF-8''20260423_%E3%82%B7%E3%83%95%E3%83%88%E8%A1%A8_...pdf
Content-Length: {バイト数}

{PDFバイナリ}
```

**ファイル名規則（F12.1 命名規約に追加）**
- `layout=team`: `{発行日}_シフト表_{チーム名}_{開始日}-{終了日}.pdf`
  - 例: `20260423_シフト表_〇〇整骨院_20260501-20260507.pdf`
- `layout=personal`: `{発行日}_個人シフト_{対象者氏名}_{開始日}-{終了日}.pdf`
  - 例: `20260423_個人シフト_山田花子_20260501-20260507.pdf`
- 内部確認用（`include_draft_watermark=true`）: 上記のファイル名末尾に `_内部確認用` を付与（例: `..._20260501-20260507_内部確認用.pdf`）
- 日付は `yyyyMMdd` 形式。使用不可文字（`/\:*?"<>|`）は `_` に置換（F12.1 §2 に準拠）。個人氏名に「様」敬称は付与しない（内部帳票扱い）
- チーム名・氏名が長大で合計 100 文字を超える場合は末尾を切り詰めて `.pdf` で終端（F12.1 §2 に準拠）

**レスポンスヘッダー**
- `Cache-Control: private, no-store` を必須設定（個人情報を含むため中間キャッシュ禁止）
- `X-Frame-Options: DENY`（クリックジャッキング対策で PDF ビューア埋め込みを抑止）
- `Pragma: no-cache` / `Expires: 0`（旧 HTTP/1.0 プロキシ対策）

**エラーレスポンス**
| ステータス | エラーコード | 条件 |
|-----------|------------|------|
| 400 | `COMMON_001` | `layout` が `team`/`personal` 以外、`member_id` が数値でない、`locale` 形式不正 |
| 400 | `COMMON_001` | `layout=personal` かつ `member_id` 指定ユーザーが当該スケジュールの期間内いずれのスロットにも割当されていない（ゼロ件PDFは生成拒否。空の個人PDFが流出するのを防ぐ） |
| 401 | 各既存コード | 未認証 |
| 403 | `COMMON_002` | SUPPORTER / GUEST、または MEMBER による他人の個人PDF取得、または `include_draft_watermark=true` を MEMBER が指定、または SUPPORTER が team PDF を要求 |
| 404 | — | スケジュールが存在しない／論理削除済み／他チーム所属 |
| 409 | `SHIFT_PDF_001` | `include_draft_watermark=false` にもかかわらず status が `DRAFT` / `COLLECTING` / `ADJUSTING` のいずれか（これらは通常PDF不可）。`PUBLISHED` および `ARCHIVED` は通常 PDF 出力可（`ARCHIVED` は期間終了後の確定版の最終形態として扱う） |
| 429 | `COMMON_029` | レートリミット超過（1ユーザー1分10件） |
| 500 | `PDF_002` | PDF 生成失敗（F12.1 エラーコードに準拠） |
| 500 | `PDF_003` | フォント読み込み失敗（F12.1） |

**含まれる情報**
- ヘッダ: チーム名・期間（`start_date`〜`end_date`）・バージョン文言（例: 「v1 - 2026-04-23 公開」）・出力日時・生成者氏名
- 出力項目の実装（`layout=team`・CMP-261005-2105）: チーム名（`NameResolverService#resolveTeamNames`）、担当者は氏名（`resolveUserFullNames`。外部公開用 displayName は使わない。複数担当者は全員を「, 」区切りで表示）、時刻は `HH:mm`（翌日終了の枠は終了時刻に「（翌日）」を付す）、ポジション未設定・参照欠損は「未設定」、担当者 0 人は「—」、退会者・解決できない ID は「退会したユーザー」（ID は出さない）、枠 0 件でも生成する。氏名・ポジション名は一括取得し（枠数に依らない SQL 本数）、氏名解決の障害は退会者扱いにせず PDF 生成を失敗させる。出力言語は ja 固定
- 本文（`layout=team`）: 横軸＝日付（曜日付き）、縦軸＝メンバー。セル＝その日のスロット時間帯＋ポジション。必要人数未達スロットは赤系記号（✕）と「欠員N名」表記で視覚的に警告
- 本文（`layout=personal`）: 対象者氏名・期間内の全スロット時系列（日付・曜日・開始-終了時刻・ポジション・備考）、合計勤務時間
- 注意書き: 管理者が事前に `schedule.note` または PDF 出力時オプションで設定したカスタム文言（未設定時は既定文「本シフトは YYYY-MM-DD 時点の確定版。変更がある場合は追って連絡します」）
- 管理者署名欄（`layout=team` 時のみ表示、固定 1 行分の罫線 + 「管理者署名」ラベル。押印/サインを想定。v2.2 MVP ではクエリパラメータで ON/OFF せず、team レイアウト時のみ常時表示する既定運用。個人レイアウトでは表示しない）
- フッター: 生成日時 / 生成者氏名 / `{pageN} / {pageTotal}`
- **絶対に含めない情報（個人情報配慮）**: 変更依頼 `shift_change_requests.reason`・`admin_note`・自動割当スコア・勤務制約の個別上限値・時給（`shift_hourly_rates`）・希望 `note`・電話番号/住所等。PDF に含めるのは氏名とシフト情報のみ（§6 セキュリティ参照）

**リクエスト例**
```
GET /api/v1/shifts/schedules/42/pdf?layout=team HTTP/1.1
Authorization: Bearer ...
Accept-Language: ja

GET /api/v1/shifts/schedules/42/pdf?layout=personal&member_id=77 HTTP/1.1
Authorization: Bearer ...
```

**関連**
- **ApplicationEvent**: 発行しない（読取系 API、副作用最小）
- **監査ログ**: `SHIFT_PDF_EXPORTED`（§6 参照）
- **レートリミット**: 1ユーザー1分10件（§6 参照）
- **権限ゲート**: `AccessControlService.checkAdminOrAbove(userId, teamId, "TEAM")`（team レイアウト時）/ `AccessControlService.checkTeamMember(userId, teamId)`（personal レイアウト時・本人チェックは Service 層で追加実施）
- **ウォーターマーク挙動**: `PUBLISHED` 以外は赤系の「内部確認用 / CONFIRMATION ONLY」文字列を各ページ中央に 45° 回転・半透明で描画。**Flying Saucer は `transform` 未サポート**のため、F12.1 §7.2 方式 A（OpenPDF 後処理で `PdfContentByte` によりオーバーレイテキスト）か、方式 B（事前に回転済 PNG を `<img>` で配置）を採用。本設計は方式 A を既定とする（画像リソースを増やさない）。なお MEMBER は常に 403 なのでメンバー個人 PDF にウォーターマーク版は発生しない

---


---

*前: [01_db_design.md](01_db_design.md) | 次: [03_business_logic.md](03_business_logic.md)*

---

### チームシフト設定（副管理者への閲覧許可の切替・CMP-261125-2114）

#### `GET /api/v1/teams/{slug}/shift-settings`

チームのシフト設定を取得する（チームの在籍メンバー）。設定行が無ければ既定値で自動作成する。

**レスポンス**
```json
{
  "teamId": 5,
  "reminder48hEnabled": true,
  "reminder24hEnabled": true,
  "reminder12hEnabled": false,
  "deputyShiftViewEnabled": false,
  "deputyHourlyRateViewEnabled": false
}
```

#### `PATCH /api/v1/teams/{slug}/shift-settings`

チームのシフト設定を更新する。**当該チームに在籍中の** ADMIN と `MANAGE_SHIFTS` を持つ DEPUTY_ADMIN だけ（それ以外は 403 `COMMON_002`。退会＝チーム離脱済みでロール（user_roles）だけ残った ADMIN も不可）。**ただし `deputyHourlyRateViewEnabled`（時給を見せる切替）は在籍中のチーム ADMIN だけが変更できる**（マスター裁定 2026-11-25）。

| 項目 | 型 | 必須 | 説明 |
|---|---|---|---|
| `reminder48hEnabled` / `reminder24hEnabled` / `reminder12hEnabled` | Boolean | — | リマインド。省略（null）なら変更しない（部分更新）。**保存後の状態で**少なくとも 1 つは true（満たさない更新は 400 `COMMON_001`・保存しない） |
| `deputyShiftViewEnabled` | Boolean | — | `MANAGE_SHIFTS` を持たない DEPUTY_ADMIN にシフトの閲覧（未公開シフト表・割当の非マスク・他人の交代/変更依頼・希望一覧/サマリー・PDF の管理者出力・ダッシュボードのシフト希望）を許すか。**既定 false**。省略（null）なら変更しない |
| `deputyHourlyRateViewEnabled` | Boolean | — | 同じく他メンバーの時給の閲覧を許すか。**既定 false**。省略（null）なら変更しない。**null 以外を送ると、MANAGE_SHIFTS を持つ DEPUTY_ADMIN でも 403 `COMMON_002`（現在値と同じ値の再送でも拒否。リマインド等の他項目も保存しない）**。金額の開示範囲を決める設定のため ADMIN だけに限る |

全項目が任意の部分更新。切替だけを送ってもリマインド 3 項目は現在値のまま維持される（CMP-261125-2114: 以前はリマインド 3 項目が必須の primitive で、切替だけの送信が 400 になる・省略項目が false で上書きされる不具合があった）。

切替が ON でも許されるのは閲覧だけで、操作（作成・更新・削除・承認・時給の登録・訂正など）は常に `MANAGE_SHIFTS` が必要。DB 列は `team_shift_settings.deputy_shift_view_enabled` / `deputy_hourly_rate_view_enabled`（BOOLEAN NOT NULL DEFAULT FALSE。Flyway V269）。
