# CMP-260916-1348 OpenAPI 識別子の観測記録

同じHTTPメソッドとパスを照合する実Node CLIに、合成した2つのOpenAPI文書を入力した。探索時の修正前は `8d0a95fb`、修正後は `980857ae` を使った。復旧済みmainを取り込んだ `abe82c9f` との間で、検査スクリプト、ワークフロー、回帰テスト、手順書の差分がないことも確認した。

| 観測 | 比較元のGET操作 | 比較先のGET操作 | 修正前の終了値 | 修正後の終了値 |
|---|---|---|---:|---:|
| 二重枝番を付与 | `/a find_1` | `/a find_1_1` | 0 | 1 |
| 二重枝番を除去 | `/a find_1_1` | `/a find_1` | 0 | 1 |
| IDを保持したルート移設 | `/a find_1`、`/b find_2` | `/moved find_1`、`/b find_2` | 1 | 0 |
| 旧ルートが残る重複 | `/a find_1`、`/b find_2` | `/a find_1`、`/moved find_1`、`/b find_2` | 1 | 1 |

終了値0は検査通過、1は検査拒否。枝番追加・除去の見逃しと、同じIDを引き継ぐ移設の誤検出を確認し、修正後はそれぞれ期待した終了値を得た。旧ルートが残る重複は引き続き拒否された。

復旧済みmainを取り込んだ版で、OpenAPI検査、ワークフローの差分検出、マージキュー、OpenAPI事前検査の関連Nodeテスト120件が成功した。GitHub Actionsの検査入口と結果は実装PRを参照。 [実装PR #5158](https://github.com/Mannschaft2026/mannschaft/pull/5158)

マージキューでもOpenAPIの生成と差分検査が成功し、2026年12月3日に #5158 が main に反映された。 [マージキューのOpenAPI検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/47050598742)
