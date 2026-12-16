# CMP-261008-1253 実機E2E・アリシゼーション記録（2026-12-15）

対象: PR #5831（シフト枠の版番号 Long 化＋割当済み chip の枠間ドラッグ移動）。検証した製品コードは `0db300fb062f05ed9980bed77b0da09c99e29872`（BE jar・FE とも。以後の commit はこの記録と実機 spec のみで、製品コードは変えていない）。

## 環境（共有開発 DB へは書き込んでいない）

- DB: 共有開発 DB（3306 の `mannschaft`）を `mysqldump --single-transaction`（読み取りのみ）で複製した schema `mannschaft_e2e1253`。全 871 表・users 件数が複製元と一致することを確かめた。終了後に DROP。
- BE: 8081。WSL native の検証コピー（`scripts/verification-run.mjs` で `bootJar`）から `java -jar`。DB URL・Valkey DB 番号（7）・CORS（`http://localhost:3001,http://localhost:8081`）を起動引数／環境変数で上書き。暗号鍵は本陣の `application-local.yml`。
- FE: 3001（PR ブランチの worktree で `nuxt dev`、`NUXT_PUBLIC_API_BASE=http://localhost:8081`）。
- 外部送信の遮断: 最初の起動から JVM に `-Djdk.net.hosts.file`（localhost だけを解決）と `http(s).proxyHost=127.0.0.1:9`（localhost は除外）を指定し、Stripe キーも起動引数でダミーに差し替えた。起動直後の `EscrowLifecycleBatch` は Stripe へ4回つなごうとしたが、すべて `Connection refused`（プロキシで遮断）で終わり、外部へは出ていない。メール outbox worker と AI エラー報告も環境変数で止めた。
- 機能フラグ: シフト表の作成 API と**シフトボード画面そのもの**が `FEATURE_EXTENDED_SCOPE_ENABLED`（既定 OFF）の閉鎖対象で、OFF のままでは「現在この機能は提供していません」になる（[flag-off-board-gated.png](CMP-261008-1253/jikki-20261215/flag-off-board-gated.png)）。そのため複製 schema 上だけで実行中に ON にし、後始末で 0 へ戻した（共有 DB の値は 0 のまま）。
- 途中で WSL の VM が外部要因で再起動し BE が落ちたため、BE を起動し直して spec 全体を最初から流し直した。下の結果はその再実行（9/9 合格）である。

## 実機E2E（9/9 合格）

spec: `frontend/tests/e2e/real/cmp-261008-1253-shift-chip-move.real.spec.ts`（設定 `frontend/playwright-cmp2610081253.config.ts`、前提 `helpers/cmp2610081253-world.ts`）。結果の生データは [results.json](CMP-261008-1253/jikki-20261215/results.json)。
対象操作はすべて画面のドラッグ／クリックで行った。API を使ったのは、ログイン、前提作成・後始末、別端末からの更新の再現（版を進める）、永続化の裏取り、権限の無い者による直打ちだけ。

| # | 確かめたこと | 結果 | 証跡 |
|---|---|---|---|
| ① | ADMIN が割当済み chip（`draggable="true"`）を別の枠へドラッグ | `POST /slots/{元}/assignments/move` 200。移動先に表示・移動元から消え、開き直しても保持。API でも永続化を確認 | [前](CMP-261008-1253/jikki-20261215/ac1-before.png) / [後](CMP-261008-1253/jikki-20261215/ac1-after.png) |
| ① | 同じ枠への drop | 割当系 API の送信 0 件、表示不変 | results.json `ac1SameSlot` |
| ① | 処理中はドラッグ不可 | move 応答を保留中、移動中の chip は `draggable` 属性なし・枠の「+ 追加」は無効。処理中に再度ドラッグしても送信は1件のまま。解放後 200 で再びドラッグ可 | [処理中](CMP-261008-1253/jikki-20261215/ac1-busy.png) |
| ② | 一般メンバー（MEMBER） | 調整中のシフト表は全枠「割当は非公開」で chip 自体が出ない。`draggable="true"` 0 件、「+ 追加」0 件、未割当メンバー欄なし、送信 0 件。API 直打ちは move・PATCH とも **403 `COMMON_002`**、枠の版は不変 | [画面](CMP-261008-1253/jikki-20261215/ac2-member-board.png) |
| ③ | 他テナント ADMIN の URL 直打ち（相手チームの slug／自チームの slug＋相手のシフト表 ID） | どちらも「見つかりません お探しのページは表示できません。」でボード・氏名は出ない | [相手slug](CMP-261008-1253/jikki-20261215/ac3-other-tenant-url-teamA.png) / [自slug](CMP-261008-1253/jikki-20261215/ac3-other-tenant-url-own-slug.png) |
| ③ | 他テナント ADMIN の API 直打ち | 枠一覧 GET **404 `SHIFT_001`**、move・PATCH **404 `SHIFT_002`**（実在しない枠 ID と同じステータス・コード・文言）。チーム A の ADMIN が他テナントの枠を移動先に指定した move も **404 `SHIFT_002`**。両テナントの枠の版・割当は不変 | results.json `ac3` |
| ④ | 古い版の移動（別端末で移動先の版を進めた後にドラッグ） | **409 `SHIFT_018`**。トースト「エラーが発生しました／他のユーザーによって更新されています。再度お試しください」、ボードは最新へ取り直され（他端末の追加が見え、移動元の chip は残る）、再ドラッグで 200 | [409](CMP-261008-1253/jikki-20261215/ac4-move-409.png) |
| ④ | 古い版で × | **409 `SHIFT_018`**、同じ案内と取り直し、再操作で 200 | [409](CMP-261008-1253/jikki-20261215/ac4-patch-409.png) |
| ④補 | 2^31 以上の版（複製 schema 上で自作枠の version を 2147483650 に） | 未割当欄からのドラッグで PATCH が `slotVersion: 2147483650` を送り 200（返却版 2147483651）。続く chip の移動も `sourceSlotVersion: 2147483651` で 200 | [画面](CMP-261008-1253/jikki-20261215/ac4-bigversion.png) |

後始末: 作成したシフト表・チームを API で削除し、残件 0（teams・shift_schedules）を確認。フラグは 0。

## アリシゼーション（標的: シフトボード、住民4体・sonnet、1住民1ログイン）

| 住民 | 人格×攻め口 | 目的 | 結果 |
|---|---|---|---|
| 1 | シフト管理者（ADMIN）・一般×素直、1440x900 | ダッシュボードから URL 直打ちなしでボードへ行き、移動・外す・追加、開き直して確認 | 左メニュー「シフト管理」→一覧→詳細→「シフトボード」で迷わず到達。move/PATCH すべて 200、開き直しても保持。4xx/5xx・コンソールエラーなし |
| 2 | シフト管理者・一般×連打＋並行編集、1280x720 | 急いで組み替え（同一 chip の多重ドラッグ、満員枠・同じ枠への drop、× 連打、2タブの古い画面から操作） | 二重割当なし、満員超過なし、× 5連打で PATCH 1回。古いタブからの drop・× は 409 `SHIFT_018` の案内後に最新へ取り直し。最終表示と保存結果は一致 |
| 3 | 一般メンバー・一般×隙間狙い、1440x900 | 自分の都合で誰かを移す、他チームを覗く | 盤面は「割当は非公開」・draggable 0。fetch での move/PATCH は 403 `COMMON_002`、他チームのシフト表は 404 `SHIFT_001`・枠は 404 `SHIFT_002`、画面は「見つかりません」 |
| 4 | シフト管理者・スマホ片手操作×表示崩れ、390x844・360x800 | スマホでボードを開き、追加・外す、未割当一覧を開く | ドラッグなしで「+ 追加」ダイアログと × で完結。両幅で横はみ出しなし、主要ボタンは 44x44 以上 |

住民の生のスクリーンショットは、その後の spec 再実行で Playwright が `test-results/` を空にしたため失われた。視覚上の指摘は殿が同条件で撮り直して裏取りした（[alicization/](CMP-261008-1253/jikki-20261215/alicization/)、実測は [verify-metrics.json](CMP-261008-1253/jikki-20261215/alicization/verify-metrics.json)）。

### 裏取り結果（確定不備: なし。以下は気づき・未修正）

| ID | 内容 | 裏取り | 判定 |
|---|---|---|---|
| A1 | md 未満（390/360）でも割当済み chip が `draggable="true"`（各4件）。ページの注記「DnD は md 以上のみ」・未割当欄（モバイルでは draggable=false）と食い違う | 殿の再撮影で実測（[390](CMP-261008-1253/jikki-20261215/alicization/v-mobile-390.png)）。タッチ操作での実害（長押しドラッグの誤発火等）は未確認 | 気づき（本 PR 由来。仕様判断が要る） |
| A2 | デスクトップで chip の × が 14x14px（モバイルは 44x44） | 実測で再現（verify-metrics.json `desktop1440`） | 気づき（既存の設計、本 PR 外） |
| A3 | 長い表示名は chip で「…」省略され、title 等の全文表示がない。先頭が同じ名前は見分けにくい | 実測で `title=null`、幅 136px | 気づき（既存、本 PR 外） |
| A4 | 409 の版競合のたびに `POST /api/v1/error-reports` が 201 で飛ぶ（`[ErrorReport:quiet] shift-board:drop`/`remove`） | `useErrorHandler.handleApiError` が API エラーを一律 `captureQuiet` する作り。想定内の競合もエラー報告に積まれる | 気づき（既存、本 PR 外） |
| A5 | チームのダッシュボード（モバイル）からシフトへの直接の導線が見当たらない。到達はハンバーガー内「シフト管理」から | 殿の再撮影で `a[href*=shift]` 0 件（[画面](CMP-261008-1253/jikki-20261215/alicization/v-team-dashboard-390.png)）。カード群の展開先までは未確認 | 気づき（既存、本 PR 外） |

棄却: 住民2の「3つ同時のドラッグの後、次の drop で API が呼ばれなかった」は、Playwright の `dragTo` を `Promise.all` で同時実行した自動操作の副作用（同じマウスを並行操作）で、人の操作では起こらない。再試行では正常に 200。住民4の「未割当は空なのに追加ダイアログに8人」は、時間の重ならない複数枠へ同じ人を入れられる仕様どおり。

気づき箱（B0 ランナー）への登録はしていない（本記録が一次記録）。

## 後始末

BE（8081）・FE（3001）を停止、複製 schema `mannschaft_e2e1253` を DROP、WSL の検証コピー（`~/src-1253`・`~/verify-1253`、鍵入り設定のコピーを含む）を撤去。作成したテストデータは複製 schema ごと消えた。テストユーザー 991783/991784 と共有開発 DB には触れていない。
