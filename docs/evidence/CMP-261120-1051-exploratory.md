# CMP-261120-1051　シフト希望の初期値と再提出

[初回実装 #4729](https://github.com/Mannschaft2026/mannschaft/pull/4729)、[実機 #4771](https://github.com/Mannschaft2026/mannschaft/pull/4771)、[追加修正 #6553](https://github.com/Mannschaft2026/mannschaft/pull/6553)。今回の検証対象は `e3f4fb31975d9352d619d7bf331dad42c5cd8c1e`。

## 受け入れ条件

既存の提出済み希望を初期値として表示し、未入力日で既存希望を上書きしない

## 独立検分と回帰試験

別画面が既存希望を変更した場合と、初回提出を先に済ませた場合の両方を確認した。修正前は、再取得後の比較基準だけが変わり、再試行で未編集の枠にも古い値を PATCH した。初回の重複では既定の STRONG_REST が別画面の出勤希望を上書きする再現も確認した。

希望とメモを別々に比較する。新規登録が競合した枠は、希望を選んだかをメモの編集と区別して扱う。最終版でページ43件と送信計画3件が成功。Nuxt の初期化待ちだけを延長した。初回重複は単体試験、既存希望の更新は実画面でも確認した。

## 2026年12月27日の確認範囲

Chromium と専用 MySQL・Valkey、実 BE（18177）と FE（13177）を使用した。main `6df860e13` に #6553・#6556・#6557 の各画面を適用し、対象ファイルの内容を各 PR と照合した。独立探索は利用者ごとに別アカウント・別ブラウザーコンテキストで実施した。通信障害の再現はブラウザー側の一時中断で、成功時は実際の応答を確認した。

### 実機
main 6df860e13 上で本PRのシフト希望と、別途検証中の価格改定・カレンダーの画面差分を使用。対象の Vue ファイルは PR head と一致。実BEとChromiumを使い、2タブで同じ3日分を表示。後のタブで12/30の希望とメモを変更し、先のタブで12/31の更新通信を一度中断。再試行では12/31のPATCHだけが再送され、再表示後も12/30の変更とメモが残りました。初回重複の競合は単体で確認しています。権限別の確認は docs/evidence/CMP-261120-1051-real.md も参照。

### 独立探索
3人で異なるログイン・ブラウザーを使用し、各自の PATCH を一時中断する条件も確認しました。
- スマホで12/31を「絶対休み」から「出れなくはない」に変更。失敗後も未送信の警告と内訳を保持。再送は対象だけ200、再表示で初日のメモと他の日を保持。
- PCでも12/31の変更に対して各試行で対象のPATCHが1件ずつ。再表示で12/30と1/1は変わらず。
- 複数チーム管理者で12/31の変更をいったん保存し、元に戻す操作で通信を中断。3件のプレビューと未送信案内を保持し、復旧後の再送で元の3件を確認。

## テストの対応

[従来の実機記録](https://github.com/Mannschaft2026/mannschaft/blob/e3f4fb31975d9352d619d7bf331dad42c5cd8c1e/docs/evidence/CMP-261120-1051-real.md)

- [frontend/app/pages/my/shift-request.spec.ts](https://github.com/Mannschaft2026/mannschaft/blob/e3f4fb31975d9352d619d7bf331dad42c5cd8c1e/frontend/app/pages/my/shift-request.spec.ts)
- [frontend/app/utils/shiftRequestPlan.spec.ts](https://github.com/Mannschaft2026/mannschaft/blob/e3f4fb31975d9352d619d7bf331dad42c5cd8c1e/frontend/app/utils/shiftRequestPlan.spec.ts)
- [frontend/tests/e2e/real/cmp-261120-1051-shift-request-preserve.real.spec.ts](https://github.com/Mannschaft2026/mannschaft/blob/e3f4fb31975d9352d619d7bf331dad42c5cd8c1e/frontend/tests/e2e/real/cmp-261120-1051-shift-request-preserve.real.spec.ts)

## GitHub での検査

修正 PR の検査は19件成功、6件スキップ、失敗なし。次の2実行は上記と同一のコミットで成功を確認した。

- [Frontend — CI (PR Check) (52117094218)](https://github.com/Mannschaft2026/mannschaft/actions/runs/52117094218)
- [Frontend — E2E (PR Check) (52117094265)](https://github.com/Mannschaft2026/mannschaft/actions/runs/52117094265)
