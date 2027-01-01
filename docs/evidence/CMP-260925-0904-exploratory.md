# CMP-260925-0904　予定と補助情報の同時取得失敗

[初回実装 #4740](https://github.com/Mannschaft2026/mannschaft/pull/4740)、[実機 #4786](https://github.com/Mannschaft2026/mannschaft/pull/4786)、[追加修正 #6557](https://github.com/Mannschaft2026/mannschaft/pull/6557)。今回の検証対象は `5d2c24c439fc8e12db500ee74608005599e96087`。

## 受け入れ条件

`calendar.vue`・`board.vue`・`join-request.vue` の各取得失敗時の挙動を是正すること

## 独立検分と回帰試験

予定と TODO・レイヤーの取得が同時に失敗すると、本体に失敗案内が出ているのに「予定は表示されています」とも表示された。再試行でレイヤーの警告だけが残った。修正前は追加テストを含む13件中1件失敗した。

予定を取得できた場合だけ部分失敗の案内を出し、レイヤーも失敗していた場合は既存の初期化処理で再取得する。ページの13件が成功。ボードと村の参加申請は今回の変更対象外で、従来の実機17件と各ページの単体試験を照合した。

## 2026年12月27日の確認範囲

Chromium と専用 MySQL・Valkey、実 BE（18177）と FE（13177）を使用した。main `6df860e13` に #6553・#6556・#6557 の各画面を適用し、対象ファイルの内容を各 PR と照合した。独立探索は利用者ごとに別アカウント・別ブラウザーコンテキストで実施した。通信障害の再現はブラウザー側の一時中断で、成功時は実際の応答を確認した。

### 実機

Chromium 390px、実BE・FEで予定2種・TODO・レイヤーの GET をブラウザー側で中断。「ただいまデータを読み込めません」と再試行ボタンが出て、矛盾した案内なし。中断解除後「再試行」で4種とも200、カレンダーとレイヤーが復帰。中断時の一時的なエラー通知は別に表示されました。

### 独立探索

3人が別々のログインで /calendar を開き、翌月を確認しました。端末側の通信中断を用いた補助試験です。

- 390pxでは翌月の予定2種とTODOの取得を同時中断。本文は「ただいまデータを読み込めません」と再試行の案内。復旧して再試行すると3種が200、2027年1月の空表示に復帰。
- PCでは予定とTODOの取得を中断。本文に矛盾なし。再試行で1月11日の成人の日と5レイヤーを確認。個別の一時通知で「エラーが発生しました」が繰り返されることは残ります。
- 複数チーム管理者は /me/schedules のみを中断。他の2種が成功していても失敗を明示。復旧後12/27〜2/6の3種が200、1月の元日・成人の日と6レイヤーに戻りました。

## テストの対応

[従来の実機記録](https://github.com/Mannschaft2026/mannschaft/blob/5d2c24c439fc8e12db500ee74608005599e96087/docs/evidence/CMP-260925-0904-real.md)

- [frontend/app/pages/calendar.spec.ts](https://github.com/Mannschaft2026/mannschaft/blob/5d2c24c439fc8e12db500ee74608005599e96087/frontend/app/pages/calendar.spec.ts)
- [frontend/app/pages/teams/[slug]/shifts/[scheduleId]/board.spec.ts](https://github.com/Mannschaft2026/mannschaft/blob/5d2c24c439fc8e12db500ee74608005599e96087/frontend/app/pages/teams/%5Bslug%5D/shifts/%5BscheduleId%5D/board.spec.ts)
- [frontend/app/pages/villages/[id]/join-request.spec.ts](https://github.com/Mannschaft2026/mannschaft/blob/5d2c24c439fc8e12db500ee74608005599e96087/frontend/app/pages/villages/%5Bid%5D/join-request.spec.ts)
- [frontend/tests/e2e/real/cmp-260925-0904-load-failure.real.spec.ts](https://github.com/Mannschaft2026/mannschaft/blob/5d2c24c439fc8e12db500ee74608005599e96087/frontend/tests/e2e/real/cmp-260925-0904-load-failure.real.spec.ts)

## GitHub での検査

修正 PR の検査は19件成功、6件スキップ、失敗なし。次の2実行は上記と同一のコミットで成功を確認した。

- [Frontend — CI (PR Check) (52117695537)](https://github.com/Mannschaft2026/mannschaft/actions/runs/52117695537)
- [Frontend — E2E (PR Check) (52117695478)](https://github.com/Mannschaft2026/mannschaft/actions/runs/52117695478)
