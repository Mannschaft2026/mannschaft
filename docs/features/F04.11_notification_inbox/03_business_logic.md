# F04.11: ビジネスロジック

> **ステータス**: 🟢 設計確定（完了・未解決事項ゼロ）
> **最終更新**: 2027-01-01
> **関連ドキュメント**:
> - [README.md](./README.md) — 機能概要・A/B 案比較
> - [01_data_model.md](./01_data_model.md) — DB / DTO
> - [02_api_design.md](./02_api_design.md) — API
> - [F02.2_dashboard.md](../F02.2_dashboard.md) — `DashboardService`（集約パターンの手本）

---

## 1. サービス層構成

| サービス | 責務 | 手本 |
|---------|------|------|
| `InboxAggregationService` | 5 ソースを読み取り集約し `InboxItem` に正規化。全件の判定と、表示する 1 ページ分の中身の取得の 2 段で読む（§4） | `DashboardService.getPersonalDashboard` |
| `InboxTriageService`（`@Transactional`）| snooze/unsnooze/archive/unarchive の upsert・遅延削除 | — |
| `InboxSnoozeService`（トランザクションなし）| スヌーズの入口。1 枚に畳まれる相手を引いて `InboxTriageService.snooze` へ渡し、知らせる通知を未読へ戻す（通知ドメインの `NotificationSnoozeService`）| — |
| `InboxLabelService`（`@Transactional`）| ラベル CRUD・付与/解除・上限検証 | `ActionMemoTagService` |

`@Transactional` はすべて inbox ドメイン内に閉じる（原則 5）。ソース読み取りは各ドメインの窓口サービス（`NotificationInboxQueryService`・`AnnouncementInboxQueryService`・`MentionInboxQueryService`・`ConfirmableInboxQueryService`・`TodoDueQueryService`）を**読み取り専用**で呼ぶ（書き込み越境なし。お知らせの単件の可視性検証だけは従来どおり `AnnouncementFeedRepository` を読む）。

---

## 2. 5 ソースアダプタ仕様

各ソースを `InboxItem` に変換する **アダプタ・インターフェース** `InboxSourceAdapter` を定義し、ソースごとに実装する。新ソース追加は「アダプタ 1 実装の追加」で済む（保守性・[04](./04_security_operations.md) §6）。

```
interface InboxSourceAdapter {
  InboxSourceType sourceType();
  InboxSourceRows fetchRows(Long userId, int maxItems);                       // 1 段目: いま見える全項目の、判定に要る列だけ
  Map<Long, InboxItemContent> fetchContents(Long userId, List<Long> sourceIds); // 2 段目: 表示する項目の題名・本文・行き先
  boolean isVisibleTo(Long userId, Long sourceId);    // IDOR 防止（triage 書き込み前検証）
}
```

> **2 段の読み取り（CMP-270101-0901）**: 1 段目の `InboxItemRow` は、ソース種別・id・優先度・日時・既読・スコープ・名寄せキー・行き先の有無だけを持つ。2 段目も 1 段目と同じ可視性の条件で絞る。上限（§4.1）より 1 件多く読んで超過を検知し、`InboxSourceRows.truncated` で知らせる。

| アダプタ | ソース表 / リポジトリ | 取得条件 | title / excerpt | actionUrl | occurredAt |
|---------|--------------------|---------|----------------|-----------|-----------|
| `NotificationInboxAdapter` | `notifications`（F04.3）| `user_id` 一致・親チームの開示上限（`TEAM_CONTENT_CAP`）・復帰 push の種別を除く | title / body | `action_url`（`source_type=CONFIRMABLE_NOTIFICATION` で空なら `/confirmations/{source_id}` で補う・CMP-261002-1602） | created_at |
| `AnnouncementInboxAdapter` | `AnnouncementInboxQueryService`（`AnnouncementFeedQueryRepository.findInboxRows` / `findInboxContents`＋`announcement_read_status`）| 本人の所属スコープ・未失効 | title_cache / excerpt_cache | 導出 `/announcements/{id}` | created_at |
| `MentionInboxAdapter` | `mentions`（F04.1）| `mentioned_user_id` 一致 | content_snippet | `MentionService.resolveUrl` 流用 | created_at |
| `ConfirmableInboxAdapter` | `confirmable_notification_recipients`（F04.9）| `user_id` 一致・`is_confirmed = false`・`excluded_at IS NULL`・**親 `status = ACTIVE`**（CMP-261002-1602） | 親.title / 親.body | `action_url`（空でなければ）or `/confirmations/{親id}`（正本 `ConfirmableNotificationLinks.receiverPath`） | 親.created_at |
| `TodoDueInboxAdapter` | `todos`（F02.3）| 本人担当・`status IN (OPEN,IN_PROGRESS)`・`due_date` が近接/超過 | title | `/todos/{id}` | due_date |

> **announcement の注意**: `PersonalAnnouncementController.getPersonalFeed` は未実装（空返却）のため依存しない。`findByScope`（`DashboardService` が使用中）と同じ可視性の条件（`VISIBLE_CONDITION` を共有）を使い、複数スコープをまとめて読む受信箱専用の問い合わせを `AnnouncementFeedQueryRepository` に置く。`findByScope` の挙動は変えない。
>
> **Inboxの最新ロール一括解決（CMP-261026-1912）**: ACTIVE・非削除利用者の `user_roles ∪ current memberships` によるTEAM/ORGANIZATION列挙を維持し、`RoleResolver.resolveViewerRolesFresh` から既存 `MembershipBatchQueryService.snapshotForUser` をdirectスコープだけで1回呼ぶ。親組織・配下組織の所属を暗黙に継承しない。SYSTEM_ADMINを最優先とし、それ以外は利用者の活性を一度確認して既存ViewerRole正規化（GUEST・null・未知値はPUBLIC）を共有する。
>
> Inboxは毎回最新値で判定し、役割解除・降格を次の取得からタイトル・本文の可視性へ反映する。既存Dashboardの単件解決・60秒キャッシュ・失効処理は変更しない。feedは、種別と可視性の集合が同じスコープをまとめて読む（スコープ1000件ずつ）。SQLの本数は所属数に比例しない。payment gateの判定と既読の照会は1000件ずつに分ける（payment gateはSQLが失敗すると全件を非表示にするため、件数が多いだけで黙って消えるのを防ぐ）。
>
> 同値性の前提は固定6ロールの正準priorityと、[F01.2 DB設計のuser_rolesスコープ規則](../F01.2_org_team_member_role/01_db_design.md)（team_idとorganization_idの同時非NULLを禁止）。既存snapshot全体の意味やDB制約は本対応で変更しない。
>
> **既読の取得**: 各アダプタはソース固有の既読（`is_read` / `announcement_read_status` の有無 / `is_confirmed`）を `InboxItemRaw.sourceRead` に載せる。TODO は既読概念がないため「完了=対象外」で表現。

---

## 3. priority 正規化（自動緊急度）

[01](./01_data_model.md) §3.2 の `InboxPriorityNormalizer`（純粋関数）で単一 `InboxPriority` に写像。種類（sourceType）はアダプタが自明に付与。**いずれも永続化せず、毎リクエスト導出**する（手作業ゼロ・要件 6）。

> **タイムゾーン（重要）**: TODO_DUE の境界判定（期限切れ/当日/3 日内）と confirmable の「締切 24h 以内」昇格は、**ユーザーのアカウントタイムゾーン**（タイムゾーン基盤・FE は `useDatetime`）で評価する。「当日」はサーバ UTC ではなくユーザー TZ の暦日で判定する。スヌーズプリセット（今晩/明日の朝/来週）の `snoozedUntil` 計算も同様にユーザー TZ で行い、API には絶対時刻（ISO8601・オフセット付き）で送る。サーバ側の `snoozed_until <= now` 比較は UTC 絶対時刻同士で行うため TZ 非依存。

---

## 4. 状態マージ（LEFT JOIN 相当）と一覧フロー — 2 段で読む（CMP-270101-0901）

```
【1 段目: 全件の判定。題名・本文・ラベルは読まない】
1. 各アダプタの fetchRows で、いま見える項目の判定に要る列だけを集める（ソース種別ごとに上限 20,000 件）
2. inbox_item_states を user_id + source_type + 出現 source_id で取得し、状態を決める
     （source_type 別に source_id を重複排除し、1000 件ずつ IN 句へ渡す。空なら SQL なし）
     archived_at != null              → ARCHIVED
     snoozed_until > now              → SNOOZED
     上記以外 かつ 既読               → READ
     それ以外                         → UNREAD
   閉鎖中は、対象外のスコープの項目をここで除く
3. 名寄せで畳む（§8）
4. state（INBOX/SNOOZED/ARCHIVED/ALL）・priority・sourceType・labelId で絞り込む
     labelId は、そのラベルが付いた項目の集合を 1 回引き、畳んだメンバーのどれかが含まれれば当たり
5. 完全な全順序（priority DESC → occurredAt DESC → sourceType 名 → sourceId）で並べ、[page*size, (page+1)*size) を切り出す
     totalEstimated = 絞り込み後の件数、hasMore = その件数 > (page+1)*size
【2 段目: 表示する 1 ページ分だけ】
6. 代表の題名・本文・行き先をソース種別ごとに、ラベルを全メンバー分まとめて読み、提案（§10）を付ける
     1 段目のあとに消えた項目のカードは出さない（エラーにしない）
```

サマリ（`getSummary`）と名寄せの索引（`buildFoldIndex`・`companionsOf`）は 1〜3 だけを使う。サマリは全画面のヘッダーから 60 秒ごとに呼ばれるため、題名・本文・ラベルを読まない。

### 4.1 ページング方針 — なぜ全件を判定するか（方針更新 2027-01-01・CMP-270101-0901）

> **旧方針（2026-06-01〜2026-12-31・境界付きウィンドウ）**: 各ソースの上位 `(page+1)*size + 20` 件だけを読み、そのあとで状態などで絞る。サマリと名寄せの索引は上位 500 件で打ち切る。「無制限 fetch を根絶」することを優先した。
> **新方針**: 全項目を、判定に要る列だけ読んでから絞る。題名・本文などの重い列は、表示する 1 ページ分だけ読む。

**変えた理由**: 絞り込みの前に件数を切っていたため、切った窓の中が対象外の項目で埋まると、窓の外の項目が画面から消えた。

- 新しい 40 件を保管すると、未読が 63 件残っていても受信箱が 0 件・`hasMore=false` になった。
- 新しい順で 100 番目の通知をスヌーズすると「スヌーズ中」に出ず、時刻が来るまで解除できなかった。
- 閉鎖中に対象外のスコープを除くと、1 ページが `size` に満たず、続きも欠けた（CMP-261209-1525）。
- サマリ（500 件）と一覧の件数が食い違い、500 件より奥の名寄せの相手は畳まれず、一緒にスヌーズもされなかった。
- お知らせ・確認通知は取得順が優先度と独立で、古い高優先度の項目が窓の外へ落ちた。

窓を広げても同じことが起きる件数が増えるだけなので、判定を全件に対して行う。旧方針が避けたかったメモリと SQL の負担は、読む列を絞ることと下記の上限で抑える。

**上限**: ソース種別ごとに 20,000 件（お知らせは全スコープの合計）。`mannschaft.inbox.max-items-per-source`（環境変数 `MANNSCHAFT_INBOX_MAX_ITEMS_PER_SOURCE`）で変えられる。1 件多く読んで超過を検知し、警告ログを出し、一覧とサマリの応答の `truncated` を true にする。受信箱の画面はこのとき案内を出す。上限を超えたときに残すのは、通知・お知らせは優先度の高い順 → 新しい順、メンション・確認通知は新しい順、TODO は期限の早い順。お知らせは課金で題名も秘匿のものを除く前の件数で数える。

**SQL の本数**: 項目の件数に比例しない。IN 句に ID を渡す照会（状態・お知らせの既読・課金の判定・スコープ）だけは 1000 件ずつに分けるので、その分割数に比例する。

**複合キーセットカーソルを採らない理由**: 5 ソース横断で「真のカーソル」（複合キーセット）を持つと、各ソースの順序キーが異なる（priority・occurredAt・タイブレークの混在）ため境界条件のバグ温床になり、`{items, page, size, totalEstimated, hasMore}` という既存の応答の契約も壊す。名寄せと状態の判定を SQL の外で行うため、DB 側だけではページを切り出せない。

**入力の検証**: `page < 0`・`size < 1`・`size > 100`・位置が int に収まらない `page` は 400（`PageRequests.offsetRejectingLargeSize`）。

**限界**: ページは取得した時点の並びに対するオフセットで切り出す。一覧を開いたまま別のタブや端末で保管・スヌーズすると、後ろの項目が前へ詰まり、続きを読んだときに数件飛ぶことがある（開き直せば出る）。同じ画面での操作は、FE が手元の件数から次のページを決めて補う（[04](./04_security_operations.md) §4）。

**閲覧の範囲**: 可視性の条件は旧方針から変えていない（読む件数だけが変わった）。

- **孤児の除外**: アダプタが返すのは生存ソースのみ。オーバーレイにあってソースが消えた `(sourceType,sourceId)` はマージで自然に脱落（表示されない）。物理掃除は任意（Phase 3）。

---

## 5. スヌーズ自動復帰（一覧へ戻すバッチは不要）

B 案では復帰は **集約時判定** で実現する：

- スヌーズ＝`inbox_item_states.snoozed_until = 指定時刻` を upsert。
- 一覧 `state=INBOX` のクエリ条件に `(snoozed_until IS NULL OR snoozed_until <= now)` を含めるため、**時刻到来で自動的に受信箱へ復帰**（行の書き換え・バッチ不要）。
- `state=SNOOZED` は `snoozed_until > now` のみ。
- 復帰時の **push 再通知** はバッチが行う（§5.1）。
- **通知一覧（F04.3）にも効く**（CMP-261231-2120）: `source_type='NOTIFICATION'` の行がスヌーズ中の間は、通知一覧・ベル・フォルダ別・ホームの件数・「すべて既読」からも外れる（`NotificationRepository.NOT_SNOOZED`）。解除・時刻到来で元の日時の位置へ戻る。
- **1 枚に畳まれる相手も一緒にスヌーズする**（CMP-261231-2120）: 畳んだカードの状態は未処理側が勝つ（§8.2）ので、1 件だけスヌーズするとカードが受信箱に残る。`InboxSnoozeService` が同じ `canonicalRef` の項目を引いて同じ時刻までスヌーズする。相手の索引は §4 の 1 段目（全項目）から作る。解除は従来どおり、受信箱の画面が `groupMembers` の全員へ送る（同時に送るのは 5 件まで。CMP-270101-0901）。
- **保管済みの項目をスヌーズしたら保管を解く**（CMP-261231-2120）: 通知一覧には保管済みの通知も並ぶ。あとからのスヌーズを正とし、`InboxTriageService.snooze` が対象の `archived_at` を NULL に戻す（「スヌーズ中」に出て、時刻に受信箱へ戻り、知らせる）。対象が保管済みだったときは、保管済みの相手も保管を解いて一緒にスヌーズする。対象が保管済みでなければ、保管済みの相手は触らない（一括操作でその相手も選ばれていれば、それ自身を対象としてスヌーズする）。逆に、スヌーズしたあとに保管したものは知らせない。
- **既読の通知は未読へ戻す**（CMP-261231-2120）: 時刻が来たときに知らせる 1 件（下記）が既読なら、スヌーズした時点で未読へ戻す。相手の通知の既読・未読は変えない。

### 5.1 スヌーズ復帰 push 再通知（Phase 3 ②・実装済み）

MVP の「開いたら戻っている」だけでは能動的な催促が無いため、Phase 3 ② で **復帰 push 再通知バッチ**を追加した。

- **バッチ**: `inbox/batch/InboxSnoozeRevivalBatchService`（`@BatchEndpoint(name="inbox-snooze-revival")`）。
  - スケジュール: 5 分毎（`cron="0 */5 * * * *" zone="Asia/Tokyo"`）。`@SchedulerLock(lockAtMostFor="PT15M", lockAtLeastFor="PT10S")` で多重起動を防ぐ。
  - 横断クエリ: `InboxItemStateRepository.findDueForRevival(now, Pageable)` が **全ユーザー横断**で
    `snoozed_until <= now AND snooze_notified_at IS NULL AND archived_at IS NULL` を `snoozed_until` 昇順に 500 件ずつ取得し、**対象が無くなるまで繰り返す**（1 件も確保できない回があれば止める）。
  - **送る前に確保する**: 各行は `claimRevival`（同じ条件つきの UPDATE で `snooze_notified_at` を刻む）で 1 行ずつ取り、取れた行だけを送る。取得のあとに再スヌーズされた行や別の実行が取った行は送らない。1 件の失敗で他を止めない。
  - **送り方**: `NOTIFICATION` は元の通知の行を `NotificationSnoozeService.redeliverIfUnread` で送り直す（元の題名・行き先。通知の行は増やさない。スヌーズ中に既読になった＝用が済んだもの、行が無いものは送らずに完了扱い）。それ以外のソースは下記の専用種別で送る。
  - **カードにつき 1 回**: 一緒にスヌーズした相手の行には、スヌーズした時点で `snooze_notified_at` を刻み、バッチが拾わないようにする。知らせるのは原則として対象自身。対象が確認通知の受信者行（`CONFIRMABLE`）のときだけ、相手のうち受信者向けの通知（配信・リマインド）が代わりに知らせる（元の題名・行き先で知らせ、確認済みなら知らせないため）。送信者向けの未確認アラートは、確認しても既読にならないので選ばない。メンション・お知らせ・TODO は、相手に通知があっても従来の総称文で知らせる。
  - **復帰 push はベストエフォート 1 回**: 各行へ push を **1 度だけ**試行し、送る前に `snooze_notified_at = now` を刻む（成否に関わらず戻さない）。これにより **2 回目以降の実行では再送しない（冪等・上限 1 回）**。
    push 送信が例外でも `snooze_notified_at` を刻んで再送しない（旧仕様の「失敗行は stamp せず次回バッチで再試行」は **5 分毎の無限再試行**を招くため反転した）。
    失敗した事実は `log.error` に必ず残す（症状を隠さない＝根治原則）。`sent` カウンタは成功時のみ加算する。
    **恒久失敗のサブスク掃除は委譲**: 送信先が無効（HTTP 410/404）な Web Push サブスクは `WebPushService` が `deleteByEndpoint` で失効掃除し、429/5xx は内部で `MAX_RETRY_COUNT` までリトライしてから諦める。
    したがって本バッチ側に **DLQ・リトライ上限列は設けない**（恒久失敗の後始末は push 基盤に集約）。
- **再スヌーズ時のリセット**: `InboxTriageService.snooze` が upsert 時に `snooze_notified_at` を NULL に戻す。
  これにより新しい `snoozed_until` 到来時に再度 1 度だけ push できる。

#### 二重 push / 自己増殖の回避（最重要設計判断）

push 基盤（`NotificationDispatchService.dispatch` → WebSocket `/user/{userId}/queue/notifications` ＋ Web Push）は
`NotificationEntity` を引数に取る設計で、**「通知行を作らず push のみ送る」クリーンな経路は存在しない**
（`sendViaWebSocket`/`sendViaPush` ともに `NotificationMapper.toNotificationResponse(entity)` で DTO 化するため、
永続化されていない transient entity を渡すのは脆い）。通知の行を持つ `NOTIFICATION` は元の行をそのまま渡せる。
通知の行を持たないソース（TODO 等）は設計書 §5 が提示する **方針 2** を採用した:

- 通知以外のソースの復帰 push は `NotificationHelper.notify` で **専用通知種別 `INBOX_SNOOZE_REVIVAL`** として発行する
  （定数: `com.mannschaft.app.inbox.InboxNotificationTypes.INBOX_SNOOZE_REVIVAL`）。
  - `source_type="INBOX_REVIVAL"` / `source_id=null` とし、`NotificationService` の visibility ガードは
    fail-soft で通過する（元項目の可視性はスヌーズ時に検証済み）。`actionUrl="/inbox"`。
- **`NotificationInboxAdapter` はこの種別を 1 段目の読み取りから除外**する（`NotificationInboxRowRepository.findRows`）。
  → 復帰 push は**ベル/通知一覧には出る**（「あとで見るがそろそろ」の催促）が、
  **インボックス受信箱には新規カードを生まない**。受信箱には元のスヌーズ項目が §4・§5 の集約時判定で
  自然に復帰するのみ。これにより push 通知が NOTIFICATION ソースの inbox 項目を増殖させる二重化を根治する。

---

## 6. 通知一覧のスヌーズとの一本化（CMP-261231-2120）

以前は通知一覧（ベル）のスヌーズが `POST /api/v1/notifications/{id}/snooze` で `notifications.snoozed_until` に保存するだけで、一覧からも件数からも隠れず、時刻に知らせもしなかった。受信箱のスヌーズとも互いに効かなかった。

1. スヌーズの状態は `inbox_item_states` だけに持つ。通知一覧も `POST /api/v1/inbox/snooze`（`sourceType=NOTIFICATION`）を呼び、旧 API は廃止した。
2. `snoozedUntil`（ISO 日時・オフセット必須）は、フロントがプリセットから計算して送る。
3. 旧列 `notifications.snoozed_until` は読み書きしない（列は残す）。まだ来ていない時刻の分は `V318.20261231131642` で `inbox_item_states` へ移した（既に受信箱の状態がある通知は上書きしない）。
4. 通知の行に触る処理（未読へ戻す・送り直す）は、通知ドメインの窓口 `NotificationSnoozeService` に置く。受信箱は通知の Entity・Repository を触らない。

---

## 7. confirmable（確認必須通知）の二重持ち回避

確認状態の正本は `confirmable_notification_recipients.is_confirmed`（F04.9）。インボックスの archive/snooze は **確認状態とは独立**：

- インボックス上で「アーカイブ」してもタスク（確認）は完了しない。
- 「確認する」操作は F04.9 の確認 API（`action_url` 経由）へ誘導する。UI で「確認はこちら」を明示し、アーカイブ＝視界から消すだけ、確認＝義務の履行、を区別する（[04](./04_security_operations.md) §4 UX）。

### 7.1 確認通知の受信側（CMP-261002-1602）

- **既定の行き先**: 関連ページ（`action_url`）がある確認通知はそちらへ移る。無ければ受信者のページ `/confirmations/{親id}`（F04.9。BE の正本は `ConfirmableNotificationLinks.receiverPath`）。受信者本人が読む API は `GET /api/v1/me/confirmable-notifications/{id}`。
- **行き先の補完は受信者向けだけ**: 通知テーブルの行（`source_type=CONFIRMABLE_NOTIFICATION`）で `action_url` が空のとき `/confirmations/{親id}` で補うのは、受信者向けの通知種別（`ConfirmableNotificationLinks.RECIPIENT_NOTIFICATION_TYPES`: `CONFIRMABLE_NOTIFICATION` / `RECRUITMENT_PENALTY_APPLIED` / `CONFIRMABLE_NOTIFICATION_REMINDER` / `_REMINDER_1` / `_REMINDER_2`）だけ。送信者向けの未確認アラート（`CONFIRMABLE_NOTIFICATION_SENDER_ALERT`）は補わない（送信者は受信者ではないため、確認画面は 404 になる）。送信者アラートの行き先は、送信時の `action_url`（親の関連ページ）のまま。送信者の管理画面（FE の `/teams/{slug}/settings/confirmable-notifications` 等）は slug で表され、BE から組み立てる規約が無いため使わない。
- **ACTIVE で絞る**: 親が `CANCELLED` / `EXPIRED` / `COMPLETED` の確認通知は、もう確認できないため確認必須（CONFIRMABLE ソース）に出さない（`ConfirmableNotificationRecipientRepository.INBOX_WHERE` が `n.status = 'ACTIVE'` で絞る）。
- **確認したあと**: CONFIRMABLE の行は消える（未確認だけを読むため）。あわせて、配信・リマインドで本人に作られた通知テーブルの行（`source_type=CONFIRMABLE_NOTIFICATION`・`source_id=親id`・`user_id=本人`、通知種別 `CONFIRMABLE_NOTIFICATION` / `RECRUITMENT_PENALTY_APPLIED` / `CONFIRMABLE_NOTIFICATION_REMINDER` / `_REMINDER_1` / `_REMINDER_2`）を、確認と同じトランザクションでまとめて既読にする（確認時に発行される `ConfirmableNotificationConfirmedEvent` を素の `@EventListener` の `ConfirmableNotificationConfirmedReadListener` が同期に受け、`NotificationRepository#markAsReadByUserIdAndSource` を呼ぶ。notifications は確認通知と同じ notification ドメインなので越境ではない。確認が巻き戻れば既読化も巻き戻る）。行は消さずに残り、インボックスのカードは既読（READ）として見える（行き先は上の既定の行き先）。アプリ内の確認・トークン URL の確認のどちらでも同じ。送信者向けの未確認アラート（`CONFIRMABLE_NOTIFICATION_SENDER_ALERT`）は送信者への別の知らせなので既読にしない。
- **取り消し・期限切れになったとき**（マスター裁定）: 親が `CANCELLED` / `EXPIRED` になると、もう確認できないため、配信・リマインドで**全受信者**に作られた通知テーブルの行（`source_type=CONFIRMABLE_NOTIFICATION`・`source_id=親id`、受信者向けの通知種別 `ConfirmableNotificationLinks.RECIPIENT_NOTIFICATION_TYPES`）を、状態を変えたトランザクションの中でまとめて既読にする。取り消し（`ConfirmableNotificationConfirmService#cancel`）と期限切れ（`ConfirmableNotificationExpiryBatchService#expireOneWithLock`）が `ConfirmableNotificationClosedEvent` を発行し、素の `@EventListener` の `ConfirmableNotificationClosedReadListener` が同期に受けて `NotificationRepository#markAsReadBySource` を呼ぶ（確認したあとの既読化と同じ考え方。notification ドメインの中で閉じる。状態の変更が巻き戻れば既読化も巻き戻る）。UPDATE は `idx_notifications_source (source_type, source_id)` で 1 つの確認通知の行だけに絞った 1 文（行数は受信者数 × 受信者向け種別の数で頭打ち。チャンクに分けても同じトランザクションの中ではロック量が減らないため分けない）。送信者向けの未確認アラート（`CONFIRMABLE_NOTIFICATION_SENDER_ALERT`）とほかの確認通知の行は既読にしない。行は消さないので、インボックスのカードは既読（READ）として残る。
- **脱退した人**: チーム・組織を脱退すると、そのスコープの確認通知について、受信者の行が除外扱いになり（CONFIRMABLE の行が消える）、ベルの通知の行（NOTIFICATION）も削除されるため、インボックスから両方が消える（CMP-261002-1602 AC1-11）。抜けたスコープを含む上位の組織スコープの確認通知も、抜けたことで宛先になれなくなったなら同じく両方が消える（例: 組織の配下のチームにだけいた人がそのチームを抜けた。配下の別のチームに残っていれば消えない）。宛先になれるかは配信と同じ展開で判定する（`ConfirmableRecipientReachService`。詳細は F04.9「脱退した人の扱い」）。
- **FE（PR2）**: インボックスのカードは BE が返す `actionUrl` へそのまま移る（FE 側で行き先を組み立て直さない）。行き先 `/confirmations/{親id}` の画面は `frontend/app/pages/confirmations/[id].vue`（F04.9「受信者のページ」）。
- **サマリの種類別件数**: `GET /inbox/summary` の `bySourceType` は、一覧の種類フィルタと同じく、畳んだカードの中に含まれる種類（代表＋構成メンバー）でカードを数える。1 枚のカードが複数の種類に数えられることがある（確認通知のカードは CONFIRMABLE と NOTIFICATION の両方に 1 件ずつ）。

---

## 8. 名寄せ（重複）方針 — Phase 3 ① 実装済み

同一終端実体が複数ソースに現れる場合（例: 同じブログ記事が announcement と notification 両方）に、1 カードへ畳んで「N 件」とバッジ表示する。誤突合は ADHD ユーザーを最も混乱させる最高リスク領域のため、**「正規化に成功し、かつ終端実体キーが一致するときに限り畳む」**ことを厳守する。

### 8.1 正規化キー解決（`InboxDedupeKeyResolver`）

各ソース通知が指す**終端実体**を `canonicalRef`（文字列 `"{ReferenceType}:{terminalId}"`）へ正規化する。正規化辞書は既存の `NotificationSourceTypeMapper.resolve(String) → Optional<ReferenceType>` を流用する（語彙の二重管理を避ける）。

| ソース | 終端実体の取り方 | canonicalRef |
|---|---|---|
| NOTIFICATION | `notifications.sourceType`（VARCHAR）+ `sourceId` を正規化 | 成功時 `"BLOG_POST:123"` 等／不能時は自分自身 `"NOTIFICATION:{id}"` |
| ANNOUNCEMENT | `announcement_feeds.sourceType`（enum `AnnouncementSourceType`）+ `sourceId` を正規化（**feed は終端 sourceType+sourceId を保持する**） | 成功時 `"BLOG_POST:123"` 等／不能時は `"ANNOUNCEMENT_FEED:{feedId}"`（畳まれない） |
| MENTION | `mentions.targetType`（VARCHAR）+ `targetId` を正規化 | 成功時 `"TIMELINE_POST:42"` 等／不能時（`TIMELINE_COMMENT` 等 ReferenceType 未マッピング語）は自分自身 `"MENTION:{id}"` |
| TODO_DUE | 固有実体（畳む相手なし） | 常に自分自身 `"TODO_DUE:{id}"` |
| CONFIRMABLE | 親（`confirmable_notifications.id`）を終端実体とする（CMP-261002-1602） | 常に `"CONFIRMABLE_NOTIFICATION:{親id}"`（`InboxDedupeKeyResolver.confirmableNotificationKey`）。`id`・`sourceId` は受信者行のまま |

**確認通知の名寄せ（CMP-261002-1602・インボックス限定の特別扱い）**: 確認通知を配信すると、同じ人に受信者行（CONFIRMABLE）と通知テーブルの行（NOTIFICATION・`source_type=CONFIRMABLE_NOTIFICATION`・`source_id=親id`）の 2 行が届く。以前は CONFIRMABLE を「固有実体」とし、通知の `CONFIRMABLE_NOTIFICATION` も `NotificationSourceTypeMapper` に対応が無かったため名寄せされず、インボックスに 2 行出ていた。いまは `InboxDedupeKeyResolver` が `CONFIRMABLE_NOTIFICATION` を特別扱いして `"CONFIRMABLE_NOTIFICATION:{親id}"` に正規化し、受信者行も同じキーを持つので 1 枚に畳まれる。`NotificationSourceTypeMapper`（可視性解決の正本）には足さない（確認通知は `ReferenceType` の可視性解決の対象ではなく、受信者行そのものが ACL のため）。親 id が違えば別キー、親 id が null なら自分自身キーへフォールバックする。

**誤突合の安全弁**: `terminalId` が null、または `sourceType` が `ReferenceType` に未マッピングの場合は正規化不能（`Optional.empty()`）とし、各アダプタが**自分自身キー**（当該項目に固有・他項目と決して衝突しない値）を `canonicalRef` に詰める。よって正規化不能な項目は決して他項目と同一グループにならない。

### 8.2 畳み込み（`InboxAggregationService.fold`）

1 段目（§4）で全項目の状態を決めたあと、 `canonicalRef` でグルーピングし、**2 件以上のグループのみ** 1 代表へ畳む（単一はアダプタ既定 `groupCount=1`・`groupMembers` 自分 1 件のまま）。

- **代表**: グループ内で **`actionUrl` が空でない（null・空白のみでない）行を優先**し、その中で `ITEM_ORDER` 最上位（priority 最優先 → 新着）。全員が空なら `ITEM_ORDER` 最上位（CMP-261002-1602: 畳んだカードのリンクが空になる事故を防ぐ）。
- **種類フィルタ（`sourceType`）**: 畳んだカードは、構成メンバー（`groupMembers`）の中に指定の種類の行が 1 つでもあれば出す。代表の行の種類だけでは判定しない（代表を `actionUrl` で選ぶため、例えば CONFIRMABLE で絞ったときに代表が NOTIFICATION のカードが消えないようにする・CMP-261002-1602）。
- **`groupCount`**（`InboxItemDto.groupCount`・int）: 構成メンバー件数。FE の「N 件」バッジ用。
- **`groupMembers`**（`List<InboxItemRef{sourceType, sourceId}>`）: 全構成メンバーの `(sourceType, sourceId)` を公開。FE は **Phase 2 の bulk triage API** で各メンバーへ一括適用し（50 件を超える束は分けて送る。[04](./04_security_operations.md) §4）「片方だけ既読/アーカイブ」を防ぐ（BE triage API は単一のまま＝今回はデータ公開のみ）。
- **state**: 構成メンバーの最も未処理側（UNREAD > READ > SNOOZED > ARCHIVED の優先順）。
- **labels**: 全メンバーのラベル和集合（`labelId` で重複排除）。

`InboxItemDto` に `canonicalRef`（String）・`groupCount`（int）・`groupMembers`（List<InboxItemRef>）の 3 フィールドを追加した。`InboxItemRef` は新規小 record（`{InboxSourceType sourceType, Long sourceId}`）。`sourceId` は各ソースのチャネル行 PK（triage オーバーレイ `inbox_item_states` のキー）であり終端実体 ID ではない点に注意。

---

## 9. 主要フロー（まとめ）

```
[一覧]   GET /inbox → 全項目の判定用の列を読取 → 状態マージ → 名寄せ → フィルタ → ソート → ページスライス
         → 表示する 1 ページ分の題名・本文・行き先・ラベルを読取（§4）
[退避]   POST /inbox/snooze|archive → inbox_item_states upsert（楽観更新で即UI反映）
[復帰]   時刻到来 → 次回 GET /inbox（state=INBOX）で自動的に再表示
         ＋ Phase3 ②: 5分毎バッチが復帰pushを1度だけ送る（通知は元の行を送り直し、他のソースは INBOX_SNOOZE_REVIVAL。受信箱には増殖させない・§5.1）
[ラベル] POST /inbox/labels/{id}/assign → inbox_label_links insert（重複は冪等）
[提案]   GET /inbox の各カードに suggestedLabels[] を導出（非永続）
         → 提案チップ 1 タップ → POST /inbox/labels/suggest-apply（find-or-create + assign・冪等）
```

---

## 10. 自動ラベリング提案（案C「提案＋1タップ付与」・Phase 4）

マスター御裁可＝**案C**。AI/ヒューリスティックで**自動付与はしない**。代わりに静的ルールで「提案」を**読み取り時に導出（非永続・DDL なし）**し、ユーザーが提案チップを **1 タップ**したときだけ実ラベルを find-or-create して付与する。入力摩擦ゼロ・誤分類リスクなし（ADHD 要件）。

### 10.1 提案ルール表（最終形）

`InboxLabelSuggestionRules.suggest(sourceType, priority)` が `(InboxSourceType, InboxPriority)` から提案キー（`InboxLabelSuggestion` enum）を導出する**純関数**。**1 アイテムあたり提案は最大 1 件**に絞る（提案過多を避ける）。

| sourceType | priority 条件 | 提案キー（enum） | 既定色 |
|---|---|---|---|
| `MENTION` | 不問 | `REPLY_NEEDED` | `#2563EB` |
| `CONFIRMABLE` | `URGENT` または `HIGH` | `ACTION_NEEDED` | `#DC2626` |
| `TODO_DUE` | `URGENT`（期限切れ） | `URGENT` | `#EA580C` |
| `ANNOUNCEMENT` | 不問 | `READ_LATER` | `#6B7280` |
| `NOTIFICATION` | `URGENT` | `ACTION_NEEDED` | `#DC2626` |
| 上記以外 | — | （提案なし＝空リスト） | — |

- **suggestionKey は enum**。UI 表示名は **BE に持たせない**（FE が i18n で解決する）。BE は提案キー・既定色・名寄せ用の既定名（ja）だけを持つ。
- **既定色**は `InboxLabelSuggestion.defaultColor()`（CHAR(7) hex）。ユーザーは付与後に変更可。

### 10.2 提案の導出（読み取り時・`InboxAggregationService`）

`InboxItemDto` に **`suggestedLabels: List<SuggestedLabelDto>`** を追加（`SuggestedLabelDto{ suggestionKey(enum), color, existingLabelId(UUID|null) }`）。名寄せ畳み込み後の各カードへルールを適用して算出する。**DB には保存しない**。

- **抑制条件（重複提案回避）**: ユーザーが既に同義ラベル（提案キーの既定名と一致する手作成ラベル）を持ち、かつ**そのラベルが当該カードに付与済み**なら提案を外す。付与済みでなければ `existingLabelId` にその id を埋めて提案する（FE は再 create せず既存 id を使える）。同義ラベルが無ければ `existingLabelId=null`（FE は suggest-apply の find-or-create に倒す）。
- **N+1 を増やさない**: ユーザーの現役ラベルは提案が出るカードがあるときに **1 回だけ**まとめ取りして名前→id 写像を作る（カード件数に依らず定数回）。

### 10.3 1 タップ付与 API（冪等・find-or-create）

`POST /api/v1/inbox/labels/suggest-apply`（body `SuggestApplyRequest{ name, color, sourceType, sourceId }`・API 仕様は 02 §3.5a）。`InboxLabelService.suggestApply(userId, name, color, sourceType, sourceId)`:

1. ユーザーの**現役同名ラベルを探す（find）。無ければ `createLabel` で作成**（上限 20 超は既存 `INBOX_LABEL_LIMIT_EXCEEDED`／色形式不正は `COMMON_001`）。
2. そのラベルを `assignLabel` で当該カードに付与（可視性検証・1 通知 10 ラベル上限 `INBOX_LABEL_PER_ITEM_EXCEEDED`）。
3. **冪等**: 既に同ラベルが付いていれば二重付与せず正常（200）で付与後の `LabelDto` を返す。

**新規エラーコードは設けず既存を再利用**する。レスポンスは付与済みの `LabelDto`。
