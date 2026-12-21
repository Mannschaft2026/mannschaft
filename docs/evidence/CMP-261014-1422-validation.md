# CMP-261014-1422 検証記録

実装は [PR #5137](https://github.com/Mannschaft2026/mannschaft/pull/5137) の head `89146f184394f95576096d0c31d40656e7464ba4`。実装開始の実効台帳は [PR #5139](https://github.com/Mannschaft2026/mannschaft/pull/5139) で登録した。

| 受け入れ条件 | 実装と検証 |
| --- | --- |
| 同じ確認依頼と送信者への未確認アラートは1件 | ACTIVE・送信者の一致を親行ロックで確認し、条件付き更新と通知行INSERTを同じトランザクションで確定する。反復・並行claimのMySQL契約試験を用意した。実機では後続の定期バッチ2回を含む約128秒、13回の観測すべてで1件だった。 |
| 送信済みか判定できない既存依頼に送らず、既知の送信済み依頼にも再送しない | V279の既定値はfalse。通常の新規送信だけtrueを設定する。専用MySQLに旧スキーマを再現し、既存依頼2件を残してV279のDDLを実適用した。履歴なし0件、履歴あり1件を保持し、再起動後の定期バッチでも増えなかった。 |
| 通知の保存失敗後に正しく再試行できる | claimとINSERTを同時にロールバックする。保存失敗を起こした回で通知0件とpending=true、次回の正常な保存で通知1件をMySQL契約試験で検査する。 |
| 受信者への通常通知や閲覧権限を維持する | 送信者・受信者・非所属の別セッションで、通知一覧、確認詳細、管理画面の直打ちを確認した。 |

## 実機

固定headから生成したJARを実MySQL 8.0とValkeyで起動し、NuxtとChromiumで確認した。モックなし。テストアカウントとDBは専用環境に限定した。対象の新規依頼はチームの確認通知設定で入力し、送信ボタンからHTTP 202を確認した。前提作成とログインだけAPIを利用した。

新規依頼は最初にpending=true・アラート0件で、自然起動したバッチでpending=false・1件になった。後続の2回でも増えず、送信者の通知画面に表示された。受信者には通常通知と「確認する」が表示され、非所属者には通常通知が見えず、同じ詳細URLで「確認通知が見つかりません」が表示された。管理権限のない利用者には管理・送信操作が出ず、設定URLの直打ちではアクセスが拒否された。

主シナリオの最後で非所属者の応答を404画面に限定した期待が失敗した。実際の公開チームページへの遷移と権限不足表示を仕様と照合し、同じ依頼で境界試験を訂正して再実行し、1件成功した。

## 独立探索と検分

別担当が通知、チームメニュー、回覧板、発信履歴をたどった。設定と回覧板を往復し、発信履歴で未確認6名を表示して絞り込み、画面離脱後も同じ対象を再展開できた。最終探索1件成功、対象APIのHTTPエラーとJavaScript例外は0件だった。関連URLが空の送信者アラートは通知一覧に留まる既存の挙動を確認した。別担当のコード検分では重大な指摘はなかった。

## 自動検査

- 対象単体・Flyway規約検査は21件成功。実MySQL統合試験は宛先展開11件とリマインド・送信者アラート10件の計21件が成功した（失敗・スキップ0件）。初回はDockerの容量不足で初期化前に止まり、実機終了後の再実行で完走した。
- 修正前のCIでは、Hibernateの生成スキーマに既定値がなく既存テスト10件が失敗し、既存の受信者リマインド検査1件は送信者アラートを同じ件数に数えて失敗した。Hibernateと本番DDLの既定値を揃え、通知種別を分けて検査した。
- [修正前のBackend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/46830040786)
- [修正後のBackend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47235171224)
- [ER図検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/47235171203)・[OpenAPI検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/47235171287)
- Backend CI の3回目は全8シャード、ArchUnit、非JST契約、公開診断の検証を含む集約が成功した。[集約ジョブ](https://github.com/Mannschaft2026/mannschaft/actions/runs/47235171224/job/144940588156)
- 実装PR #5137 は 2026-12-04 15:01 UTC に通常のマージキューから `main` に反映された。合成コミット `81ccd7c8f7247172b463fd6f3aecbba235cfe842` で Backend CI、台帳ゲート、ER図検査、OpenAPI検査がすべてマージ前に成功した。[Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47343889932)・[台帳ゲート](https://github.com/Mannschaft2026/mannschaft/actions/runs/47343890275)・[ER図検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/47343890271)・[OpenAPI検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/47343890026)
