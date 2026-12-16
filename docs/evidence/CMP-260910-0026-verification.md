# CMP-260910-0026 検証記録

## アリシゼーションテスト

| 受け入れ条件 | 確認した内容 |
| --- | --- |
| AC-1 イベントと夜次バッチの実並行 | `checkoutCompletionAndNightlyReconcileOverlap` は `ExecutorService` と `CountDownLatch` を使用。Checkout 完了イベントが `SWITCHING` を DB に確定して外部決済呼び出しを待つ間に、別スレッドで実際の夜次照合を完了させる。同一引継 ID をキーにした両経路の予約呼び出しの後、イベント再送と再照合で追加の呼び出しがないことを確認。 |
| AC-2 実 Repository による状態保持 | 同じ並行試験で、旧契約 `ACTIVE`、新契約 `PENDING_HANDOVER`、引継 `SWITCHING` と旧契約を指す唯一の pointer を MySQL の実 Repository で再取得し、照合だけでは期末切替を行わないことを確認。既存の同クラスの切替試験も実行。 |
| AC-3 RESUME の認可 | `BillingPayerHandoverResumeAuthzIT` はチームと組織の両方で、同一スコープの非管理者 `403`、他スコープの管理者 `404`、対象スコープの管理者による再開成功を確認。拒否後の引継状態と契約は不変。 |
| AC-4 スケジュールとロックの契約 | `switchBatch_scheduleAndLockContract` と `nightlyReconcile_scheduleAndLockContract` は毎時切替・夜次照合それぞれの `@Scheduled` と `@SchedulerLock` の契約を確認。 |

実機相当は Testcontainers の MySQL と Spring の実 Repository・サービス・HTTP 認可経路を使用。引継はサービス経由で準備し、トランザクションのモックや引継状態を作る SQL 直書きは使用していない。外部決済だけをテストダブルに置き換え、実決済は行っていない。

実装差分はテストのみ。既存仕様を回帰検証する追加試験で、製品不具合の修正は含まない。利用者向け動作に差分がないため、別途のブラウザー探索は対象外。

## ローカル検証

実装 head `eac4dabdfbf35dcf1b3933f20ced66bb19aa103e` でアリシゼーション対象の計36件が成功、失敗・スキップともに0件（状態遷移23、RESUME認可2、バッチ11）。ArchUnit 38件と凍結台帳整合性2件もすべて成功。

初回 CI の `verifyShardCoverage` は重み表未掲載が101件となり、上限100件を超えたため後続試験を起動しなかった。正規の重み表再生成が採用された `main` を取り込んだ後、同じ8シャード構成で `verifyShardCoverage` を実行し、未掲載79件で全プロファイルが成功した。上限や判定を変更していない。

## GitHub CI と main 反映

[実装 PR #5334](https://github.com/Mannschaft2026/mannschaft/pull/5334) は 2026-12-06 18:20:08 JST に通常のマージキューで反映。反映コミットは `f9843c727f2f830c13bbb4f0089a573da42f5a0c` で、`origin/main` の祖先であることを確認した。

- [PR head の Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47590678797) は8シャード、非 JST、ArchUnit、集約 `Compile & Test` がすべて成功。JSON の CI は同じ PR head の成功ランのみを記録した。
- キュー内の最終合成コミットでも [Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47625870505)、[台帳ゲート](https://github.com/Mannschaft2026/mannschaft/actions/runs/47625870609)、[ER 図](https://github.com/Mannschaft2026/mannschaft/actions/runs/47625870539)、[OpenAPI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47625870643) がすべて成功した。
