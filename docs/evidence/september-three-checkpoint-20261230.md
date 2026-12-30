# 9月CMPマージ済み3件の証拠照合（2026-12-30）

照合main: `1181398b169991e1c1656673b615b32f1a21799b`。これは既存証拠を確認した台帳更新であり、当日に新しい実機や探索を実行した記録ではない。

## CMP-260905-0514

[PR #4445](https://github.com/Mannschaft2026/mannschaft/pull/4445) は2026-12-19T18:52:22Zにマージ。実装headは `d3cd0e1dbc519396eca8d4fdcbb6d67471391b79`、mergeは `8e0668d1c9c827bb134296f2df0d4d60ae3155cd`。GitHub APIでhead一致とmerge済みを確認した。同headの [Backend CI 50510161417](https://github.com/Mannschaft2026/mannschaft/actions/runs/50510161417) はsuccess。check-runs全件はsuccess/skippedのみ、commit statusesは0件で、取得できたcheckはすべてマージ前に完了した。

実機・探索は[既存検証記録](CMP-260905-0514/verification-20261220.md)と[選別観測](CMP-260905-0514/resident-observations-20261220.json)、最終PR本文のRoot採択を照合した。旧source `7828999f8d2ca62a295249493105f2935caeff37` の近接UI2login・再読込・誤入力回復・匿名・別本人と、その後のfresh3住民を採用する。認証製品3ファイルとlogin入口/FE認証処理は採択sourceから最終統合headまで不変と最終PR本文に記録され、統合headの実DB/HTTP対象95件成功は別の世代として採択されている。今回旧実機を新headで再実施したとは扱わない。SQL1213の実発生、全dashboard機能、長時間expiryも成功扱いにしない。正式Claude検分の不足は既存記録どおりCodex自身が補完済み。新しい外部Claude起動はしていない。B0全体generator/validatorの既存失敗は未解消のまま残し、認証回帰の合格へ換算しない。

## CMP-260903-0653: 未完

[PR #6038](https://github.com/Mannschaft2026/mannschaft/pull/6038) は2026-12-24T09:17:07Zにマージ。head `48a23f6bb0dd9690e811d57950cc609ab4b71424`、merge `0c842028f2861ee56e6d6c8e8870ac284c281782`。同headのBackend CI 51499368962、Frontend CI 51499368868、Frontend E2E 51499369002を含む取得workflowはsuccess。しかしPR本文は正式検分実施中・実機と独立3fresh未実施を明記し、非bot後続コメントは無い。CMP ID全state検索は#6038/#6031/#3625/#3087、関連head検索は#6038だけで、完了証拠の追加PRは見つからなかった。mainのdocs/evidenceに本件の実機証跡も見つからない。参照不能な非公開セッションまで不存在とは断定しない。

再開正本は `docs/features/F03.5_shift/05_unpublished_visibility.md` §8 B-3と `backend/src/test/java/com/mannschaft/app/shift/ShiftOwnHistoryContractIT.java`。まず正式検分の未記録分を確認する。実機は固定SHAの専用実BE/FE/MySQL/Valkeyで、起動前にWindows/WSL双方の空きと所有PID世代を確認した専有ポート組を使う。本人A/別本人B・対象ADMIN/他テナントADMIN/SYSTEM_ADMIN/匿名を用意する。既存データは変更せず所有fixtureを作る。

- 画面からログインし /my → /my/shifts を通常クリック。希望/交代の独立読込・空・片側失敗/再試行と他方表示を確認する。
- DRAFT/COLLECTING/ADJUSTING/PUBLISHED/ARCHIVED、公開取消後、過去相当DRAFT+公開歴、削除親/親不在の保存履歴を本人に返す。既決希望除外とscheduleDeletedを維持する。交代7状態と長文/null/多数の表示を確認する。
- 本人束縛と偽装query、匿名401、ADMIN/SYSTEM_ADMINでも対象拡大なし、履歴を読んだ後も未公開親詳細/枠404、他人割当・親内容を補完しないことを実HTTPで確認する。GET前後のDB不変と1/21件の定数回検索は既存ITと区別して記録する。
- 実機後に手順・行き先・既知指摘を渡さない独立fresh3住民で、希望と交代履歴の発見・読み分けを探索する。失敗/部分達成を全目的達成へ読み替えない。最後に選別証跡と所有fixture/プロセスの撤収記録を正本化する。

## CMP-260909-1141: 元30ルートは未完

[PR #6036](https://github.com/Mannschaft2026/mannschaft/pull/6036) は2026-12-23T13:28:51Zにマージ。head `c2b16296df77414934e1369746669ac8c854966c`、merge `a1fdc7bfcdd5937feae09afe05ff2565e53e2a15`。4一覧と直接consumerの修正であり、本文自身が元30ルートの完了判定と区別している。正式検分・実機・3fresh未完の記録を解消した非bot後続コメントは無い。旧sourceの探索は1人未達・2人部分達成であり、フォロー修正のmergeによって遡及して合格にはならない。

元ACは全30ルート（21+5+4。ACセルの旧28枚表現は後続裁可で30へ訂正済み）それぞれの導線/理由付き直打ち専用/削除を決め、追加した導線の実機到達と孤立番人（永久非表示も対象）を確認すること。下表は固定mainで元30ルートを照合した現マニフェスト分類と元Vueファイル（単体またはindex.vue）の存在であり、実機合格の表ではない。移設・削除済みの項目の登録なしを新たな孤立欠陥とは扱わない。

| 元ルート | 現マニフェスト分類 | 元Vue存在 |
|---|---|---|
| `/admin/vendors` | reachable | あり |
| `/admin/villages/creation-requests` | reachable | あり |
| `/admin/campaigns` | be-pending | あり |
| `/admin/promotions` | be-pending | あり |
| `/admin/seasonal-wallpapers` | reachable | あり |
| `/admin/packages` | intentional-direct-only | あり |
| `/admin/point-card-synonyms` | reachable | あり |
| `/admin/blog-management` | 現マニフェスト登録なし | なし |
| `/admin/appeals` | reachable | あり |
| `/admin/module-pricing` | intentional-direct-only | あり |
| `/admin/equipment` | 現マニフェスト登録なし | なし |
| `/admin/org-billing` | 現マニフェスト登録なし | なし |
| `/admin/bulletin-categories` | reachable | あり |
| `/admin/google-calendar` | 現マニフェスト登録なし | なし |
| `/admin/line-settings` | reachable | あり |
| `/admin/member-permissions` | reachable | あり |
| `/admin/member-profiles` | 現マニフェスト登録なし | なし |
| `/admin/reservation-settings` | 現マニフェスト登録なし | なし |
| `/admin/schedule-settings` | reachable | あり |
| `/admin/sns-settings` | reachable | あり |
| `/admin/tax-settings` | 現マニフェスト登録なし | なし |
| `/my/shift-availability` | reachable | あり |
| `/my/shifts` | reachable | あり |
| `/me/payments/receipts` | reachable | あり |
| `/me/guardianship/bulk-payment` | reachable | あり |
| `/me/tournament-fees` | reachable | あり |
| `/profile/followers` | reachable | あり |
| `/profile/following` | reachable | あり |
| `/settings/profile-visibility` | reachable | あり |
| `/parental-consent/manage` | reachable | あり |

少なくとも /admin/campaigns と /admin/promotions はbe-pending（CMP-260917-0121）で、現マニフェストは未確定設計/契約不一致の残務を記録している。親CMP-260912-0909も未完。第一段PR #6066の一覧・ページング・下書き是正だけを元30ルート完了へ換算しない。残る分類の履歴根拠・閉鎖キー既定OFF・導線の実機到達・番人の最新greenを各々照合し、フォローの修正後実機とfresh3探索を完了してから再判定する。本更新では製品やマニフェストを書き換えず、元戦役を未完のまま保持する。
