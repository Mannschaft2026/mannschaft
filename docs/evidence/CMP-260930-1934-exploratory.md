# CMP-260930-1934　価格改定の入力と狭幅表示

[初回実装 #4742](https://github.com/Mannschaft2026/mannschaft/pull/4742)、[実機 #4778](https://github.com/Mannschaft2026/mannschaft/pull/4778)、[追加修正 #6556](https://github.com/Mannschaft2026/mannschaft/pull/6556)。今回の検証対象は `a627abdf2b9cb71c875b29278b20bd8c05316179`。

## 受け入れ条件

商品キー・税コードを有効な選択肢から選べ、税率を％で入力でき、存在しない値を送信前に防ぐ

## 独立検分と回帰試験

390×844 の税コードマスタで 8.5% を入力して Tab で次の欄へ移動すると、左端が −109.0625px になり、税率と見出しが画面外に出た。修正前の Playwright で左端の検査が失敗した。

ダイアログと入力欄を画面内に収め、狭い画面の入力欄を1列にした。修正後の FORM-狭幅 は金額 1,234 と税率 8.5% の表示、両ダイアログと入力欄の左右の座標を確認して成功した。商品・税コードの選択、無効値の防止、換算と登録は従来の実機9件も参照。

## 2026年12月27日の確認範囲

Chromium と専用 MySQL・Valkey、実 BE（18177）と FE（13177）を使用した。main `6df860e13` に #6553・#6556・#6557 の各画面を適用し、対象ファイルの内容を各 PR と照合した。独立探索は利用者ごとに別アカウント・別ブラウザーコンテキストで実施した。通信障害の再現はブラウザー側の一時中断で、成功時は実際の応答を確認した。

### 実機

Chromium とローカル実BE・FEで修正前の左端 -109.0625px を再現。修正後の実機テスト FORM-狭幅 は成功。390×844 で金額 1,234 と税率 8.5% がフォーカス移動後も表示され、両ダイアログ、入力欄と次の税コード欄が画面の左右に収まりました。登録・決済はしていません。

### 独立探索

運営テストユーザー3人が別々のブラウザーで価格・税率を入力し、登録せずに確認しました。

- 幅390px。別欄へ移っても 8,192 と 8.5% が表示され、各入力欄は316×44px。税コード一覧だけを横スクロールしてもタイトル・閉じるボタン・税率が画面内に残りました。
- 375×720。入力後に 12,345 と 8.25% を確認。外税10%のプレビューは税額1,235、税込13,580。左右16pxの余白があり入力欄は301×44pxでした。
- 幅375px。8桁を入力して税コードを選んでも 12,345,678 と全桁表示。税率 8.25% も表示名へ移動後に保持。入力欄は301×44px。プレビュー全体の確認には縦スクロールが必要でした。

## テストの対応

[従来の実機記録](https://github.com/Mannschaft2026/mannschaft/blob/a627abdf2b9cb71c875b29278b20bd8c05316179/docs/evidence/CMP-260930-1934-real.md)

- [frontend/tests/e2e/real/price-revisions-form-options-real.spec.ts](https://github.com/Mannschaft2026/mannschaft/blob/a627abdf2b9cb71c875b29278b20bd8c05316179/frontend/tests/e2e/real/price-revisions-form-options-real.spec.ts)
- [frontend/tests/unit/pages/system-admin/price-revisions-datetime-dst.spec.ts](https://github.com/Mannschaft2026/mannschaft/blob/a627abdf2b9cb71c875b29278b20bd8c05316179/frontend/tests/unit/pages/system-admin/price-revisions-datetime-dst.spec.ts)
- [frontend/tests/unit/pages/system-admin/price-revisions-datetime-payload.spec.ts](https://github.com/Mannschaft2026/mannschaft/blob/a627abdf2b9cb71c875b29278b20bd8c05316179/frontend/tests/unit/pages/system-admin/price-revisions-datetime-payload.spec.ts)
- [frontend/tests/unit/pages/system-admin/price-revisions-dst-validation.spec.ts](https://github.com/Mannschaft2026/mannschaft/blob/a627abdf2b9cb71c875b29278b20bd8c05316179/frontend/tests/unit/pages/system-admin/price-revisions-dst-validation.spec.ts)
- [frontend/tests/unit/utils/priceRevisionForm.spec.ts](https://github.com/Mannschaft2026/mannschaft/blob/a627abdf2b9cb71c875b29278b20bd8c05316179/frontend/tests/unit/utils/priceRevisionForm.spec.ts)

修正前の価格改定日時テストは既定の制限で最初のタイムアウトと次のテストで通知重複があり、ローカルで準備待ち360秒・テスト20秒に延長して14件成功した。CI設定は変更していない。

## GitHub での検査

修正 PR の検査は19件成功、6件スキップ、失敗なし。次の2実行は上記と同一のコミットで成功を確認した。

- [Frontend — CI (PR Check) (52117622764)](https://github.com/Mannschaft2026/mannschaft/actions/runs/52117622764)
- [Frontend — E2E (PR Check) (52117622641)](https://github.com/Mannschaft2026/mannschaft/actions/runs/52117622641)
