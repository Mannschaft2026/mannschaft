# CMP-261008-1407 実機E2E・アリシゼーション記録（2026-12-17）

対象: PR #5835（シフト4表 `shift_assignments`・`shift_assignment_runs`・`shift_change_requests`・`shift_swap_requests` の `version` を SIGNED BIGINT 化＋変更依頼審査 API の `version` を Long 化。2026-12-15 マージ済み）。検証した製品コードは main `f18b1d3270c45b71821e9c0e775d44ceb73d6a72`（BE jar・FE とも）。

## 環境（共有開発 DB へは書き込んでいない）

- DB: 共有開発 DB（3306 の `mannschaft`）を `mysqldump --single-transaction`（読み取りのみ）で複製した schema `mannschaft_e2e1407`（取り込みは `sql_log_bin=0`）。876 表・users 件数が複製元と一致することを確かめた。終了後に DROP。
- V296 の適用確認: 共有開発 DB には V296（`296.20261215050643`）が開発 BE により適用済みだったため、複製 schema の上だけで4列を旧定義（`INT UNSIGNED NOT NULL DEFAULT 0`・CHECK なし）へ戻し、`flyway_schema_history` の V296 行を消してから BE を起動した。起動ログに `Migrating schema \`mannschaft_e2e1407\` to version "296.20261215050643 - align shift version columns to bigint" [out of order]` が出て成功し、4列が `bigint NOT NULL DEFAULT 0`、非負 CHECK 4件（`chk_<表名>_version_nonnegative`）が付いた。複製時点の既存行（assignments 280・runs 4・change_requests 23・swap_requests 11）を持ったままの移行である。
- BE: 8083（8081 は別の検証が使用中だったため）。WSL native の検証コピー（`scripts/verification-run.mjs` で `bootJar`）から `java -jar`。DB URL・Valkey DB 番号（8）・CORS（`http://localhost:3005,http://localhost:8083`）を起動引数／環境変数で上書き。暗号鍵は本陣の `application-local.yml`。
- FE: 3005（3001 は別セッションの FE が使用中だったため）。main の worktree で `nuxt dev`、`NUXT_PUBLIC_API_BASE`・`NUXT_INTERNAL_API_BASE` を `http://localhost:8083` に。
- 外部送信の遮断: 最初の起動から JVM に `-Djdk.net.hosts.file`（localhost だけを解決）と `http(s).proxyHost=127.0.0.1:9`（localhost は除外）を指定し、Stripe キーも起動引数でダミーに差し替えた。起動直後の `EscrowLifecycleBatch` の Stripe 呼び出しは「決済サービスとの通信に失敗」で終わり、外部へは出ていない。メール outbox worker と AI エラー報告も環境変数で止めた。
- 機能フラグ: 変更依頼・交代依頼・自動割当の API と画面は `FEATURE_EXTENDED_SCOPE_ENABLED`（自動割当は加えて `FEATURE_SHIFT_AUTO_ASSIGN_ENABLED`）の閉鎖対象。前者は複製元の共有 DB で既に 1（2026-12-16 20:41 UTC 更新、本検証の開始前）だったため複製でも 1 のまま、後者（既定 0）は複製 schema 上だけで ON にした。共有 DB の値は触っていない。
- 途中で WSL の VM が2回落ちた（1回目は Windows 側の空き容量逼迫と重なった時刻、2回目は dockerd の異常終了）。BE を起動し直し、spec 全体を最初から流し直した。下の結果はその再実行（7/7 合格）である。

## 実機E2E（7/7 合格）

spec: `frontend/tests/e2e/real/cmp-261008-1407-shift-version-bigint.real.spec.ts`（設定 `frontend/playwright-cmp2610081407.config.ts`、前提 `helpers/cmp2610081407-world.ts`）。結果の生データは [results.json](CMP-261008-1407/jikki-20261217/results.json)。
変更依頼の作成・承認・却下、交代依頼の承諾・承認は画面のクリックで行った。API を使ったのは、ログイン、前提作成・後始末、別端末からの更新の再現、永続化の裏取り、権限の無い者による直打ち、自動割当（③-3）だけ。版を大きくするのは複製 schema 上の自作行だけを SQL で更新して行った。

| # | 確かめたこと | 結果 | 証跡 |
|---|---|---|---|
| ① | 申請者（MEMBER）が変更依頼を画面から作成 | `POST /api/v1/shifts/change-requests` 201 ×2。一覧に「申請中」で出る。自分の依頼には審査ボタンが出ない | [作成後](CMP-261008-1407/jikki-20261217/ac1-member-created.png) |
| ① | 管理者（ADMIN）が承認・却下 | 審査ダイアログからコメント付きで `PATCH …/review` 200（送信 `version: 0`、応答 1）。承認・却下とも開き直しても保持、DB は `1|ACCEPTED`・`1|REJECTED`、審査者・コメントも一致 | [前](CMP-261008-1407/jikki-20261217/ac1-admin-before.png) / [後](CMP-261008-1407/jikki-20261217/ac1-admin-after.png) |
| ② | 古い版で審査（依頼は OPEN のまま版だけ進んだ） | **409 `SHIFT_018`**。トースト「他の人が先に更新しました。一覧を再読み込みしました。最新の状態をご確認ください」。ダイアログとコメントは残り、再送は最新の版（1）で 200 | [409](CMP-261008-1407/jikki-20261217/ac2-conflict-open.png) |
| ② | 古い版で審査（別端末で先に却下済み） | **409 `SHIFT_031`**、同じ案内。ダイアログは閉じ、一覧は再読込されて「却下」を表示。DB は別端末の却下のまま | [409](CMP-261008-1407/jikki-20261217/ac2-conflict-reviewed.png) |
| ③ | 版 2^31+3・2^32+5 の変更依頼を画面から承認・却下 | PATCH が `version: 2147483650`・`4294967300` を送り 200。応答・DB とも 2147483651・4294967301 | [画面](CMP-261008-1407/jikki-20261217/ac3-bigversion-change-requests.png) |
| ③ | 版 2^32+10 の交代依頼を相手が画面で承諾、管理者が画面で承認 | accept 200（版 4294967306）、resolve 200（4294967307・APPROVED）。枠の割当が申請者→相手へ入れ替わった | [承諾](CMP-261008-1407/jikki-20261217/ac3-swap-accepted.png) / [承認](CMP-261008-1407/jikki-20261217/ac3-swap-approved.png) |
| ③ | 版 2^32+20 の自動割当（実行ログ・割当） | API で目視確認 200（run 4294967316・CONFIRMED）→ 確定 200（割当2件 4294967316・CONFIRMED）。別の実行は破棄 204（run・割当とも 4294967316・REVOKED） | results.json `ac3AutoAssign` |
| ④ | 一般メンバー | 一覧に他人の依頼は出ず、承認・却下ボタン 0。API 直打ちの審査は **403 `COMMON_002`**（詳細 GET は 404 `SHIFT_030`）。依頼は不変 | [画面](CMP-261008-1407/jikki-20261217/ac4-member-list.png) |
| ④ | 他テナント ADMIN の URL 直打ち（相手チームの slug／自チームの slug＋相手のシフト表 ID） | どちらも「見つかりません」で依頼の文言は出ない | [相手slug](CMP-261008-1407/jikki-20261217/ac4-other-tenant-url-teamA.png) / [自slug](CMP-261008-1407/jikki-20261217/ac4-other-tenant-url-own-slug.png) |
| ④ | 他テナント ADMIN の API 直打ち | 審査（版 2^32+1 でも）・詳細とも **404 `SHIFT_030`**、一覧は 404 `SHIFT_001`。実在しない ID と同じステータス・コード・文言。逆向き（チーム A の ADMIN がチーム B の依頼を審査）も 404 `SHIFT_030`。両テナントの依頼は不変 | results.json `ac4` |

後始末: 作成したシフト表・チームを API で削除し、残件 0（teams・shift_schedules）を確認。

## アリシゼーション（標的: シフト変更依頼・交代依頼、住民3体・sonnet、1住民1ログイン、画面のログインフォームから入場）

| 住民 | 人格×攻め口 | 目的 | 結果 |
|---|---|---|---|
| 1 | 審査者（ADMIN）・一般×素直＋並行編集、1440x900 | 届いた変更依頼・交代依頼を見つけて処理し、2タブで同じ依頼を審査 | 通知「シフト変更依頼が届いています」から変更依頼画面へ到達し、承認・却下（コメント付き）とも 200、開き直しても保持。古いタブからの承認は 409 と案内のあと一覧が最新へ更新され、二重承認なし（[画面](CMP-261008-1407/jikki-20261217/alicization/r1-stale-tab-409.png)）。交代依頼の一覧（チームのシフト管理の「シフト交換」タブ）には辿り着けなかった |
| 2 | 申請者（MEMBER）・ADHD傾向×中断・放棄、1280x720 | 3/3 の変更依頼を出し、過去の依頼と交代依頼の状況を確認 | シフト管理→調整中の表→「変更依頼」で 201。別タブへ移って戻っても入力は残る。ページを離れて戻ると理由欄は空。過去2件の承認・却下とコメントは一覧・通知で確認できた。自分の交代依頼の状況を見る画面は見つけられなかった |
| 3 | 交代相手（MEMBER）・スマホ片手×素直、390x844・360x800 | 自分宛ての交代依頼に気づいて承諾 | 通知・ダッシュボードに交代依頼は出ず、シフト管理→チームのシフト画面→「シフト交換」タブで見つけて承諾 200（「承認待ち」へ）。両幅で横はみ出しなし（[一覧](CMP-261008-1407/jikki-20261217/alicization/r3-swaps-tab-390.png) / [承諾後](CMP-261008-1407/jikki-20261217/alicization/r3-after-accept-390.png)） |

4xx/5xx は住民1の意図した 409 だけ。住民の画面操作で 5xx・版の型に起因する失敗は出ていない。

なお、最初の住民3体は、実機 spec の後始末がアリシゼーション用の前提（同じ作成物台帳に記録していた）まで消したため、チームが無い状態で探索していた。前提を別台帳で作り直して3体を出し直し、上表はその再実行である。

### 裏取り結果（確定不備: 本 PR 起因なし。以下は気づき・未修正）

| ID | 内容 | 裏取り | 判定 |
|---|---|---|---|
| A1 | 交代依頼を作っても、相手（と管理者）に通知が届かない。相手はチームのシフト管理の「シフト交換」タブを自分で開くまで気づけない | 複製 DB の `notifications` に作成時の通知が無いことを確認（相手には「シフトが公開されました」だけ）。`ShiftSwapService#createSwapRequest` に通知発行が無く、通知リスナーは期限切れ（`SHIFT_SWAP_EXPIRED`）だけ | 気づき（既存、本 PR 外） |
| A2 | 交代依頼の一覧・承認は `/teams/{slug}/shifts` の「シフト交換」タブにしかなく、サイドバーの「シフト管理」（`/shift`）やシフト表の詳細タブ（`ShiftDetailTabs`）からは辿れない。審査者・申請者とも見つけられなかった | `ShiftDetailTabs.vue` のタブは概要・編集・希望・制約・ボード・変更依頼だけ | 気づき（既存、本 PR 外） |
| A3 | 交代依頼の作成ダイアログの「交代候補者」に申請者自身が並ぶ | 住民2の画像で確認（[画面](CMP-261008-1407/jikki-20261217/alicization/r2-swap-dialog-self-candidate.png)）。BE は本人の承諾を拒否する（`SWAP_SELF_REQUEST`） | 気づき（既存、本 PR 外） |
| A4 | 変更依頼フォームに対象の日付・枠を選ぶ欄が無く、一覧にも対象枠の列が無い（変更依頼ページからの作成は常にシフト表全体への依頼） | `ShiftChangeRequestForm` は `slotId` を親から受け取るだけで、変更依頼ページは渡していない | 気づき（既存、本 PR 外） |
| A5 | 一般メンバーにもシフト表の詳細で「編集」タブが見える | `ShiftDetailTabs.vue` が編集タブを権限で出し分けていない（遷移先での拒否は未確認） | 気づき（既存、本 PR 外） |
| A6 | 変更依頼ページを離れて戻ると、入力途中の理由が消える | 住民2の観測のみ（下書き保存の仕様は無い） | 気づき（既存、本 PR 外） |
| A7 | 一般メンバーの審査直打ちは 403 `COMMON_002`、詳細 GET は 404 `SHIFT_030` とコードが揃っていない | 実機 spec の results.json `ac4`。同じチームのメンバーなので存在の秘匿は要らない範囲だが、他経路との一貫性は未確認 | 気づき（既存、本 PR 外） |

棄却: 住民3の「承諾後もマイシフトに出ない」は、管理者の承認前で割当がまだ入れ替わっていないため仕様どおり。44px 未満の操作要素（ダッシュボードのタブ・変更依頼ページの種別タブ 42px 等）は本 PR の変更外の既存画面。

気づき箱（B0 ランナー）への登録はしていない（本記録が一次記録）。

## 後始末

BE（8083）・FE（3005）を停止、複製 schema `mannschaft_e2e1407` を DROP、WSL の検証コピー（`~/src-1407`・`~/verify-1407`、鍵入り設定のコピーを含む）を撤去。作成したテストデータは複製 schema ごと消えた。テストユーザー 991783/991784 と共有開発 DB には触れていない。
