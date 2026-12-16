# CMP-260909-2148 割当正本の同期

サマリーを含む現在状態の読み出しは PR #3175 で `shift_slots.assigned_user_ids` へ移行済みだった。本件に残っていたのは、自動確定の書き戻しが全 `CONFIRMED` 履歴から JSON を再構築する処理である。現在 JSON を先頭に保持し、今回選択された `CONFIRMED` 担当だけを一意に追加する。履歴・手動記録・認可・TX・ロック・version・DB schema・予算 listener は変更しない。

## 受け入れ条件と先行試練

`ShiftAutoAssignCurrentSourceContractIT` の実 Service・実 MySQL 試験。テスト TX で所有 fixture を作り、保存後は flush/clear して再読する。通知配送は観測しない。

| AC | 検査 | red | green |
|---|---|---|---|
| 1 | PROPOSED A/B → 正規の手動差分割当 A → Bだけ確定でA/Bを保持 | A消失 | 成功 |
| 2 | 履歴なしJSON-only Aを保持 | A消失 | 成功 |
| 3 | 現在JSONにいない古いCONFIRMED Cを復活させない | A消失・C復活 | 成功 |
| 4 | 選択REVOKEDは追加せず、現在担当を保持 | 現在担当が空へ | 成功 |
| 4 | 内部emptyは更新せず、反復確定で重複を作らない（2件） | 既存成功 | 成功 |
| 5 | 既存JSON順序を先に保ち、今回担当を一意に追加 | 先頭の既存担当消失 | 成功 |
| 6 | サマリーが履歴でなく現在JSONを数える | 既存成功 | 成功 |

HTTPのemptyは DTO の `@Size(min=1)` を維持し、公開APIの仕様を変えていない。

先行redは [red-results](CMP-260909-2148/red-results.json) に担当者記号による5保存値差分とdigestを保存した。8件中5失敗・3成功・error/skip 0。修正後は同じ試練blobで新8件と関連127件、合計135件が成功し、failure/error/skip 0、Gradle exit 0。対象7クラスとdigestは [green-results](CMP-260909-2148/green-results.json) に記録した。両runの検証コピーは自然終了後に `cleanup=removed` を確認した。

## 全読み出しの走査

製品ソース全体から `ShiftAssignmentRepository`、`shift_assignments`、`assigned_user_ids`、`getAssignedUserIds` を走査し、呼出元と変換先を確認した。

| 現在状態の利用経路 | 参照元 |
|---|---|
| 枠・ボード用レスポンス | `ShiftSlotService#toSlotResponse` が枠JSONを復元 |
| 自分のシフト | `ShiftMyService#getMyConfirmedSlots` → `ShiftSlotRepository#findAllAssignedToUser` の `JSON_CONTAINS` |
| 個人ダッシュボードの今後の予定 | `ShiftMyService#getUpcomingAssignedSlots` → `ShiftSlotRepository#findUpcomingAssignedByUserIdBetween` の `JSON_CONTAINS` |
| 充足サマリー | `ShiftScheduleService#getScheduleSummary` が枠JSONの要素数を集計 |
| PDF | `ShiftPdfService` が枠JSON由来のDTO担当リストを利用 |
| タスク生成 | `ShiftToTaskService` が枠JSONを復元 |
| 人件費計上 | `ShiftBudgetConsumptionRecordListener` が公開対象枠JSONを復元 |
| 交代の依頼資格・承認差替 | `ShiftSwapService` が枠JSONを確認し、承認は `ShiftSlotService#replaceAssignmentForSwap` で同JSONと履歴を更新 |
| 自動確定の書き戻し（今回修正） | `ShiftAutoAssignService#updateSlotAssignedUsers` が現在枠JSON＋今回選択されたCONFIRMED担当を利用 |

`ShiftAssignmentRepository` の利用は自動提案・実行詳細・履歴更新・親／枠削除の連鎖に限られる。現在状態問い合わせ用の旧3クエリは削除済み。自動確定で全履歴から現在状態を組み直す残存経路を今回除去した。

My／Dashboard／サマリー／手動履歴は既存 `ShiftManualAssignmentSourceContractIT` 12件で実MySQLを確認し、人件費のJSON読取は無変更の `ShiftBudgetPublishedEventListenerTest` 10件を再実行した。PDF・タスク生成・交代の製品実装は読取監査の対象であり、今回この3経路の実機完了を主張しない。JSONの重複入力を他の更新APIで禁止する仕様変更も行わない。

## 残る検証

### 補助JSON配置の是正

初回 Harness CI（run `42288011055`）は、top-level の `CMP-*.json` を正式な完了証拠と判定する既存 AC-3 により、補助結果JSONの配置を拒否した。validatorや試験を緩めず、red/green結果を `CMP-260909-2148/` 配下へ内容100%一致で移動し、参照を更新した。最新main `977c3df5` への通常追従も含め、製品・8試練・red/green原本内容は不変である。

公式verification-runの全Git treeコピーで `node --test scripts/completion-evidence.test.mjs` を実行し、実AC-3を含む22件が成功、failure/cancel/skip 0だった。Gitを使う既存検査のため、検証コピー内だけにnative Gitの一時metadataを作成した。一時treeと元source treeの完全一致を確認し、元NTFS sourceは変更していない。検査と後処理の詳細は [harness-results](CMP-260909-2148/harness-results.json) に記録した。

原receiptは短命Git maintenance参照による `retained` を保持する。記録PIDの自然消滅後、正本のUID/marker/inode・全参照0確認を用いて自分の検証コピーだけを撤去し、別の閉鎖記録を保存した。正式CIの再実行成功や実機完了とは区別する。

当初の記録時点では全CI・最終検分・権限あり／なし／他テナントでの実機・住民探索が未完了だった。ローカルの選択実行では ArchUnit 2タスクを除外したが、正式CIの必須検査は変更していない。

## 2026-12-03 の再検分

- 採用済み #4346 の最終HEAD `a2f3d8ab7716e198c8a427d924620ab345707a58` で [Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/44585164847) が成功した。マージ時点の check/status 全件を現行の完了証拠検査に入力し、成功25件・skip 1件を確認した。
- 固定 main `7d6f90fdefd0591f1cc1b020fbd909cf1497bb7b` では、実 MySQL の割当契約3スイート27件と予算計上リスナー試験15件がすべて成功した。標準の ArchUnit 38件、凍結ストア整合2件も成功。詳細は [現行試練の集計](CMP-260909-2148/20261203-targeted-results.json)。現在割当を読む枠、充足サマリー、人件費の経路は枠JSONを参照している。

### 通常画面での受入

専用 Spring Boot、Nuxt、MySQL 8.0、Valkey、Chromium を使用し、検証専用の合成データDBだけで既定停止の自動割当を有効にした。実行ツリー `91eddbeac9626c378643bca2ce1452a0b8a5e99a`（HEAD `190d5f23cce865260808f975e71f8314468d49d9`）は枠削除の別案件の文言を含む。自動割当・充足・計上の対象コードは固定 main と一致する。

チーム管理者の通常画面から手動担当Aを追加し、自動割当を実行して目視確認から確定を選んだ。実行一覧の GET は2回、実行詳細の GET は0回。画面からの確定 POST の `assignmentIds` は空で、HTTP 400 だった。この画面操作の結果では、自動提案Bの保存、保存後のAとBの保持、充足と人件費の実画面での一致は確認できなかった。

管理権限のないメンバーと別テナントの利用者は、自動割当の導線と未割当メンバー欄が非表示だった。別テナントからの直接遷移では対象の担当者名も表示されなかった。試験ごとに合成シフト表とポジションを削除した。

観測は既出の CMP-261202-1610 と一致する。自動割当を画面で確定する導線の是正が、この戦役の実機受入と独立探索の前提となる。台帳の状態は `P1 実装中`。 [先行の実機記録](CMP-260908-2117-real.md) · [依存案件の台帳](../task-list/2026-12.md)
