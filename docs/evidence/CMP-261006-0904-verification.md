# CMP-261006-0904 実機検証

- 対象: `d156e24650125193b8815e13a7a78d0679b5f0f8`、clean HEAD。対象 spec は `frontend/tests/e2e/real/cmp-261001-0630-school-attendance-authz.real.spec.ts`。
- 結果: 実 Spring、Nuxt、専用 MySQL 8.0.46・Valkey 8、Chromium による Playwright 実機 E2E は **26 passed**（11.0 分、retries 0、trace on）。runner receipt の test6 は exit 0、cleanup `removed`。テストの後始末も成功。
- 環境: Debian GNU/Linux 13、Node.js 22.23.2、Java 21、Playwright 1.60.0、Playwright Chromium 148.0.7778.96。BE `18091`、FE `13091`、専用 MySQL `13371`、専用 Valkey `16371` を使用。起動前に Linux 上の空きを確認した。Windows/WSL 対向環境はない。BE health は UP、DB は MySQL と確認。
- BE runner は clean baseline `f33e7a9fa1846a334f52391a1820fb29f2a3f6af`、FE runner は `036d355c545fca9fa919a0c0a5142dfc2bec7578`。それぞれ対象 SHA と `backend` / `frontend` を比較し、差分は対象 spec のみで製品コードが同一と確認した。専用 DB に標準 E2E seed を投入した。
- 初回は専用 MySQL の migration が function 作成権限設定不足で失敗。専用コンテナを作り直し設定を修正して migration を通した。次に初期状態で閉じていた extended-scope 機能ゲートにより権限グループ作成が拒否されたため、専用 DB 上で管理 API により開放し、読戻しを確認した。初回途中失敗では未作成の他チームを後始末失敗と誤報する問題も確認し、その後対象 spec で修正された。
- `64b2b8bbb` では委任者の日次送信ボタンの実装どおりの非表示を期待するよう修正し、非所属保護者の画面に対するチーム先行ゲートを確認。別の専用 probe で非所属4ロールともチーム詳細 403、画面に scope-not-found、画面由来の出欠 API 呼出なしを観測し、probe チーム DELETE 204 を確認した。
- 最終 SHA の先行試行 test5 は DEPUTY の `page.goto` が 180 秒で停止し、1 passed・1 failed・24 未実行。直後の FE/BE 応答は正常で、FE ログに Vite 再最適化の記録はなく原因は未確定。同じ SHA を trace 付きで再実行した test6 では同ケースを含む全件が通過した。タイムアウトや skip は変更していない。
- 撤収: FE runner は SIGINT 後 cleanup `removed`。BE runner は停止直後に参照監査で一時保持されたが、該当プロセスの終了・所有 marker・全同 UID の参照ゼロを確認して当該領域だけを撤去。`verification-run.mjs --check` は要処置なし。専用 MySQL/Valkey コンテナと専用 volume を削除し、4 ポートの listener 消滅を確認。既存の共有 DB と Valkey は使用・停止していない。

## 検分

受け入れ条件とテストの前提を独立に照合した。拒否POSTを共通処理に移す際に外れていた生徒ID非露出の検査を復元した。日次・時限の認可拒否は、権限のないロールから既存値と異なる内容を送り、管理者による取得結果の全体を前後比較する。月次統計とCSVは、同一の使い捨てチームの既知の1行を基準に照合する。後始末は作成済みの各チームを対象とし、削除に失敗しても残りの削除と全ブラウザーコンテキストの終了を試みる。
