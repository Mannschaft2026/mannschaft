# CMP-261225-0240 実機E2E 記録（予約管理を ADMIN と MANAGE_RESERVATIONS を持つ在籍中の DEPUTY_ADMIN に絞る）

> 本書が名前を挙げるスクリーンショット・スクリプト・生出力は作業環境にのみあり、リポジトリには含めない。

- 検証した SHA: origin/main `ddb48649817e8c5dd5a4a7ad7ee71e8d0c5a65b4`（#6399 BE・#6373 FE を含む）。worktree `.claude/worktrees/agent-a8ac1f3140f94dd11` を `git checkout --detach` で合わせ、`git status --porcelain` は 0 行（開始時・終了時とも）。
- 実施: 2026-12-27 05:45〜06:25 JST（2026-12-26 UTC）
- 環境: WSL ではない Linux コンテナ（Windows 側なし）。起動前に `/proc/net/tcp` で 8081・3001 に listener が無いことを確認（既存は 2024・36395・42189 の 3 つだけ）。
  - BE: `./gradlew bootRun --no-daemon --init-script <ミラー設定の init script>`、プロファイル ci、`--server.port=8081`、`LC_ALL=C.UTF-8`、`SPRING_DATASOURCE_URL=jdbc:mysql://127.0.0.1:3367/...`、`SPRING_DATA_REDIS_PORT=6437`、`MANNSCHAFT_ALLOWED_ORIGINS=http://localhost:3001,http://127.0.0.1:3001,http://localhost:8081`。health UP（db UP）。
  - FE: `npm ci` → `npm run dev -- --port 3001 --host 127.0.0.1`、`NUXT_PUBLIC_API_BASE`・`NUXT_INTERNAL_API_BASE=http://localhost:8081`。ブラウザは preinstalled の Playwright chromium headless shell 1243（install なし）、viewport 1366x900・deviceScaleFactor 1。
  - DB: 検証専用 MySQL 8.0 `e2e0240-mysql`（127.0.0.1:3367、`mirror.gcr.io/library/mysql:8.0`）、Valkey 8 `e2e0240-valkey`（127.0.0.1:6437）。dockerd は停止していたので自分で起動し、終了時に止めた。
    - 1 回目の MySQL は Flyway の baseline（関数定義）で `SUPER privilege and binary logging is enabled` により起動失敗。自分のコンテナを削除し `--log-bin-trust-function-creators=1` 付きで作り直して解決（アプリの不具合ではなく検証用 DB の設定）。
  - 既存コンテナ stoic_perlman・flamboyant_wright・musing_spence には触れていない（condescending_goldwasser・exciting_darwin は存在しなかった）。
- データ: 利用者は `backend/scripts/seed-e2e-data.js`（`E2E_DB_PORT=3367 MANNSCHAFT_E2E_CI_PROFILE=true`、検証 DB のみ）。それ以外（チーム・招待・ロール変更・権限グループ・脱退・予約モジュール有効化・ライン・枠・メニュー・テンプレ・休業・宛先・予約・グループ）はすべて API と画面で作った。DB は SELECT（と CHECKSUM TABLE）だけ。
- 拡大範囲フラグ `FEATURE_EXTENDED_SCOPE_ENABLED`: 初期 false → SYSTEM_ADMIN の API で true → 終了時 false に戻した（API の GET・DB の SELECT とも false、予約 API が 403 FEATURE_GATE_001 に戻ることも確認）。

## 登場人物

| 呼び名 | 利用者 | 立場 |
|---|---|---|
| admin | e2e-admin（id 4） | チームA「E2E0240 美容室A」（id 11、slug e2e0240-a、salon、PUBLIC）の ADMIN（作成者） |
| depP | e2e-dummy-1（id 8 田中太郎） | チームA DEPUTY_ADMIN＋権限グループ「予約管理（副）」（target DEPUTY_ADMIN・MANAGE_RESERVATIONS） |
| depN | e2e-dummy-2（id 9 佐藤花子） | チームA DEPUTY_ADMIN（グループなし＝権限なし） |
| member | e2e-dummy-3（id 10 鈴木一郎） | チームA MEMBER（予約するお客さん） |
| leftDep | e2e-dummy-4（id 11） | DEPUTY_ADMIN にして「予約管理（副）」に入れた後、`DELETE /teams/e2e0240-a/me` 204 で脱退 |
| leftAdmin | e2e-dummy-5（id 12） | ADMIN にした後、同じく脱退 |
| teamBAdmin | e2e-dummy-10（id 17） | チームB「E2E0240 美容室B」（id 12）の ADMIN |
| outsider | e2e-outsider（id 7） | どこにも所属しない |
| sysadmin | e2e-operator（id 5） | SYSTEM_ADMIN（チームに入らない） |

### 役割だけ残る ADMIN / DEPUTY は API で作れなかった
脱退の後に SELECT すると、memberships は `left_at` が入り、**user_roles の行（11 DEPUTY_ADMIN・12 ADMIN）と user_permission_groups の行（11→グループ1）はどちらも消えていた**。脱退前は `4 ADMIN / 8,9,11 DEPUTY_ADMIN / 10 MEMBER / 12 ADMIN`、脱退後は `4 ADMIN / 8,9 DEPUTY_ADMIN / 10 MEMBER`。API の範囲では「役割の行だけが残り在籍していない」状態を作る手段が見つからなかったので、Q3 の「役割だけ残る」人の確認は実施していない（DB 直接操作はしていない）。脱退者 2 名は「元 ADMIN／元 権限あり DEPUTY の部外者」として全項目に含めた。

## 結果の一覧

| # | 項目 | 合否 |
|---|---|---|
| 1 | 予約の管理系 API 代表 31〜41 本 × 9 ロール、拒否時 DB 不変 | 合格 |
| 2 | Q1: 権限なし DEPUTY の呼び方だけの PATCH は 200、他項目混在は 403、脱退者・他は呼び方も 403 | 合格 |
| 3 | 他人の予約詳細: 部外者・SYSTEM_ADMIN・他チーム ADMIN・脱退者は 404（存在しない ID と同一応答） | 合格 |
| 4 | ダッシュボード（承認待ち集約 チーム／個人・管理者レンズ・業務アラート・FE 予約サマリ） | 合格 |
| 5 | 予約通知の宛先（ADMIN と権限あり DEPUTY のみ） | 合格 |
| 6 | 画面の出し分け・案内文・ガイド・URL 直打ち | 合格（範囲外の観察 2 件） |
| 7 | `/me/permissions` の canManageReservations | 合格 |
| — | Q3「役割だけ残る ADMIN/DEPUTY」 | 未実施（API で作れない。上記） |

## 項目別の詳細

### 1. 管理系 API（スクリプト `js/ops.js`・`js/t1.js`・`js/t2.js`、生出力 `t1.txt`・`t2.txt`）

**拒否側（depN・member・leftDep・leftAdmin・teamBAdmin・outsider・sysadmin）× 31 操作**: 予約一覧／承認／却下（管理者キャンセル）／管理メモ／統計／リマインド一覧・作成／ライン作成・更新／枠作成・更新・スタッフ割当（staffUserId の PATCH）・休止／テンプレ一覧・作成・更新／メニュー作成・更新／予約不可日作成・更新／定期休み作成／営業時間 PUT／通知宛先 一覧・追加／臨時休業 一覧・プレビュー／予約設定 PATCH（approvalMode）・（remindBeforeHours）／グループ承認／グループ取消／キャンセル待ち件数。

| 結果 | 内容 |
|---|---|
| 30 操作 × 7 人 | すべて **403 COMMON_002** |
| グループ取消 | 6 人 **404 RESERVATION_040**（member は予約の本人なので対象外。1 回目の実行で member が本人として取消し 200・cancelled_by=USER になったのを確認したうえで、新しいグループで取り直した） |
| 存在しない ID（depN・outsider） | 同じ 403 COMMON_002／グループ取消は 404 RESERVATION_040。存在する ID と同じ応答で漏えいなし |
| DB | 拒否 210 件＋存在しない ID 62 件の前後で、`CHECKSUM TABLE` reservations・reservation_slots・reservation_lines・reservation_menus・reservation_slot_templates・reservation_blocked_times・reservation_recurring_blocked_times・reservation_notification_recipients・reservation_business_hours・reservation_team_settings・reservation_reminders・emergency_closures が一致（`DB unchanged: true`、`t1-fp.txt`） |

**許可側（admin・depP）× 41 操作**（上の操作に加え、枠再開・枠削除・ライン削除・テンプレ削除・メニュー削除・予約不可日削除・定期休み削除・宛先削除）: 全件 2xx（201/200/204）。depP の結果は admin と全く同じ（Q2）。DB: 予約 8・12 が CONFIRMED（admin_note「常連 by admin」「常連 by depP」）、9・11 が CANCELLED/ADMIN、グループ取消は応答 `cancelledBy=ADMIN`（13・15 が CANCELLED/ADMIN）、グループ承認で 10・14 が CONFIRMED。

### 2. Q1 呼び方 PATCH（`js/t3.js`、`t3.txt`）

`PATCH /teams/11/reservation-settings`。DB は `reservation_team_settings` と `reservation_policies` を前後で SELECT。

| 人 | 呼び方だけ `{resourceNameType:CUSTOM,resourceNameCustom:施術台}` | 呼び方＋approvalMode／＋remindBeforeHours／＋allowPublicReservation |
|---|---|---|
| depN | **200**、resource_name_type=CUSTOM・custom=施術台 に変わる（行はこの時点で新規作成） | 3 種とも **403 COMMON_002**、呼び方を含め何も変わらない |
| leftDep・leftAdmin・member・teamBAdmin・outsider・sysadmin | 403 COMMON_002、不変 | 403 COMMON_002、不変 |

admin・depP は 1 の「予約設定 PATCH」2 種が 200（DB 反映: cancel_deadline_hours・remind_before_hours が変わる）。

### 3. 予約詳細（`t3.txt`）

`GET /teams/11/reservations/1`（member 本人の予約）と `/reservations/99999999`:

| 人 | 他人の予約 | 存在しない ID | 本文が同一 |
|---|---|---|---|
| admin・depP | 200 | 404 RESERVATION_003 | — |
| member（本人） | 200 | 404 | — |
| depN | 403 RESERVATION_021 | 404 RESERVATION_003 | 否（チーム内の人。仕様どおり＝試練 AC-5） |
| leftDep・leftAdmin・teamBAdmin・outsider・sysadmin | **404 RESERVATION_003** | 404 RESERVATION_003 | **同一** |

### 4. ダッシュボード（`js/t4.js`・`js/t4b.js`・`js/ui3.js`、`t4.txt`・`t4b.txt`）

予約モジュールを ADMIN の API（`PATCH /teams/e2e0240-a/modules/31/toggle`）で有効にしてから確認（無効のままだと業務アラートは誰にも予約件数を数えないため）。業務アラートの集計は 60 秒キャッシュがあるので待ってから取り直した。

| API | admin | depP | depN | member・leftDep・outsider・sysadmin | teamBAdmin |
|---|---|---|---|---|---|
| `GET /dashboard/team/e2e0240-a/admin-reservation-summary` | `{pending_count:6,today_count:6}` | 同じ | **`{}`**（件数を省略） | 403 | 403 |
| `.../admin-business-alert` | new_reservations=0（数値） | 同じ | **new_reservations キー無し**（unread_inquiries のみ） | 403 | 403 |
| `.../admin-action-required`（チーム） | RESERVATION:8・SHIFT_REQUEST・MATCHING・INVITE_REISSUE | RESERVATION:8・MATCHING | **MATCHING のみ** | 403 | 403 |
| `GET /dashboard/admin-action-required`（個人） | RESERVATION の項目あり | あり | **items 空** | 空 | 空 |
| `GET /admin/business-alerts/summary` のチームA | pendingApproval=8 | 8 | **0**（newReservations 0） | 403 | チームA の行が無い |

FE（`/dashboard` → チームパネル → 管理者レンズ）:
- depN: 予約カードに **「予約の件数を見る権限がありません」**、件数（0 など）は出ない。`04-depN-reservation-summary-widget.png`、全体 `04-depN-admin-lens.png`。承認待ちカードは「承認待ちはありません／マッチング 0」で予約の行が無い。
- depP・admin: 予約カード「6／承認待ち 6／本日の予約 10」。承認待ちカードに予約 6。`04-depP-reservation-summary-widget.png`・`04-depP-admin-lens.png`・`04-admin-admin-lens.png`。

### 5. 通知（`js/t5.js`、`t5.txt`、SELECT notifications）

member が予約・グループを作るたびに RESERVATION_PENDING_APPROVAL が **user 4（admin）と 8（depP）にだけ** 1 件ずつ作られた（最初の 4 件の作成直後: 4×4・8×4。最終: 4・8 とも PENDING_APPROVAL 15・CANCELLED_BY_MEMBER 1）。`GET /notifications` でも admin・depP は同数、depN・member・leftDep・leftAdmin・teamBAdmin・outsider・sysadmin は RESERVATION_* 0 件。遷移先は `/teams/e2e0240-a/reservations`。テンプレ警告（RESERVATION_TEMPLATE_STAFF_UNASSIGNABLE）の宛先は今回は発生させていない（前回 1048 で同じ宛先計算を確認済み。本件で宛先の選び方は `listActiveTeamAdminRecipients(MANAGE_RESERVATIONS)` に統一）。

### 6. 画面（`js/ui1.js`・`js/ui2.js`・`js/ui4.js`、`ui1.txt`・`ui2.txt`）

| 人 | `/teams/e2e0240-a/admin/reservations` 直打ち | `/teams/e2e0240-a/reservations` | 証跡 |
|---|---|---|---|
| admin | 開く。タブ「予約する／予約一覧／予約対象の管理／緊急休業」、管理ボタン（予約対象を追加・メニューを追加・テンプレートを追加・予約不可を追加 等） | 同じ | `06-admin-*.png` |
| depP | admin と同じタブ・ボタン（Q2）。ガイドは管理の手順（①営業時間〜） | 同じ | `06-depP-*.png`・`06-depP-guide.png` |
| depN | 開くがタブは「予約する／自分の予約／予約対象の管理」だけ（予約一覧・緊急休業なし）。「予約対象の管理」には **案内文「予約の管理権限がないため、予約対象の呼び方のみ変更できます。ライン・メニュー・枠・予約の管理には、管理者が権限グループで『予約の管理』を付与する必要があります。」** と「予約対象の呼び方」＋保存だけ。ガイドも呼び方のカードだけ。`?tab=closure` 直打ちは `?tab=book`（予約する）へ戻る | 同じタブ | `06-depN-manage-tab.png`・`06-depN-guide.png`・`06-depN-tab-closure.png` |
| member | チームのトップ `/teams/e2e0240-a` へ戻される | 「予約する／自分の予約」だけ、管理ボタン無し | `06-member-*.png` |
| teamBAdmin・outsider・sysadmin・leftDep | チームのトップへ戻される（管理画面は出ない） | 「このチームの予約は所属メンバー専用です」 | `06-*-*.png` |

いずれも画面が壊れたり白画面になったりはしなかった。コンソールのエラーは、権限の無い人で `GET /teams/e2e0240-a/modules`・`/reservation-settings` の 403 と、遷移中に中断された fetch（`<no response> Failed to fetch`）のみ。

### 7. `/me/permissions`（`t3.txt`）

`GET /teams/e2e0240-a/me/permissions`: admin **true**／depP **true**／depN false／member false／leftDep false／leftAdmin false／teamBAdmin false／outsider false／sysadmin false（全員 200）。

## 不具合候補・観察（いずれも本件の受け入れ条件の外。観測事実のみ）

1. （導線・範囲外の可能性）承認待ち集約の予約の項目のリンク先 `detail_route` が `/teams/{slug}/admin/reservations/{id}` だが、FE に該当ページが無く「このページは見つかりませんでした」になる。再現: admin で `/dashboard` を開き、承認待ちカードの「予約申請」を押す → `/teams/e2e0240-a/admin/reservations/7` で 404 画面（`obs-admin-click-pending-item.png`、`06-admin-direct-detail9.png`）。URL を作っているのは `ReservationAdminQueryService.java:81`、遷移は `WidgetCommandCenter.vue:99`。`list_route`（`?status=PENDING`）も「予約する」タブが開き、承認待ちの一覧には絞られない。
2. （文言・範囲外）予約の管理者通知のタイトルが「承認待**て**の予約があります」（「承認待ちの」の誤字と思われる）。`messages_ja.properties:188`・`messages.properties:160`・`ReservationAdminNotificationEventListener.java:76`。
3. （参考）管理者が承認・管理者キャンセルした後、予約の本人（member）の通知一覧に RESERVATION_CONFIRMED / RESERVATION_CANCELLED は届いていなかった（SELECT でも user 10 は NEW_DEVICE_LOGIN のみ）。仕様上メール等だけの可能性があり、未調査。
4. （参考）予約サマリの「本日の予約」は、予約日ではなく booked_at（申込日時）が今日の件数（`ReservationAdminQueryService` 109〜116 行）。今回は 2027 年の予約しか無いのに「本日の予約 10」と出た。仕様どおりかは未確認。

## 実施できなかったこと

- Q3「役割だけ残った（在籍していない）ADMIN／DEPUTY」: 脱退で user_roles・user_permission_groups が消えるため API では作れなかった（上記）。
- 他チームの権限グループで MANAGE_RESERVATIONS を持つ DEPUTY（試練の DEPUTY_WITH_OTHER_TEAM_PERMISSION）は用意しなかった。
- 臨時休業の送信・確認状況（WS）とテンプレ警告通知は、拒否／許可の代表に含めていない（一覧・プレビューのみ）。
- en など他言語の画面は見ていない（ja のみ）。
- `scripts/verification-run.mjs` は使わず worktree から直接起動（クラウドコンテナで worktree が固定 SHA・clean のため。前回と同じ）。

## 後始末・終了の確認

- flag を false に戻した（上記）。
- テストデータは検証専用の MySQL コンテナごと削除した（API での個別削除はしていない。seed の利用者も同様）。
- BE（gradlew・Gradle daemon・アプリ本体）と FE（npm/nuxt dev）を止めた。8081・3001・3367・6437 の listener は消え、残るのは起動前からの 3 つだけ。
- `docker rm -f -v e2e0240-mysql e2e0240-valkey`（名前を確認してから。1 回目に作った MySQL も自分のもので削除済み）。残るコンテナは既存の 3 つ（stoic_perlman・flamboyant_wright・musing_spence）だけ。自分で起動した dockerd を停止。
- worktree の `git status --porcelain` は 0 行、HEAD は ddb48649。commit・push・PR はしていない。
