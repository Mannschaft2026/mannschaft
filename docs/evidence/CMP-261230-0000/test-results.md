# CMP-261230-0000 回帰の red / green 記録

実機・探索で見つけて直した3件について、実装時の実行結果を書き残す。red の件数は実装時の記録の転記で、この記録を作る際に再実行はしていない。

| 回帰 | 修正前（red） | 修正コミット（green） |
|---|---|---|
| 村ロビー・大会チャットの更新・削除・アーカイブが行の有無を根拠にする | 対象 IT 19件中2件失敗（MEMBER 行は 403、OWNER 行は改名が 200） | b526cfe177 |
| 個人設定・既読の応答で未読件数が分かる | 対象 IT 21件中1件失敗（不正行の試験） | a800dd8686 |
| 招待発行の応答の差 | 対象 IT 22件中1件失敗（422 CHAT_016） | 715b20b44c |

対象 IT は `backend/src/test/java/com/mannschaft/app/chat/ChatNonGatedChannelConcealmentContractIT.java`。

実装 PR #7018 の最終 head 3d4156e24ac371c8a85d538461fdced00e571417（上の3コミットを含む）の Backend — CI（PR Check）は success（[run 52930753848](https://github.com/Mannschaft2026/mannschaft/actions/runs/52930753848)）。
