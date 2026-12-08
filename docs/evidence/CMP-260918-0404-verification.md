# CMP-260918-0404 検証記録

実装PR #5489、更新 head `3e4afe280b1d2efa966f1d2f07c2f2e7fc01ab0e`。着手登録 #5444 は main 採用済み。製品コードは変更せず、既存のリンク存在検査を維持して、モジュールと通常スコープロールの表示可能性を試験する。

| 受け入れ条件 | 検証 |
| --- | --- |
| チーム・組織の現行定義を検査 | `actualSidebars()`。チーム48、組織58の項目。実 Flyway の MySQL に対し実 Spring Data Repository と `ModuleService` の応答を照合。 |
| 非対応 OPTIONAL、通常ロールが成立しない条件、欠落・無効 DEFAULT を落とす | `mutationsAndControls()`。OPTIONAL 未設定や正当な DEFAULT を通す。 |
| 解析と画面側の利用条件を反証する | `actualDefinitionMutationIsDetected()`。実ソース由来の未知 slug、有効一覧のフィルター反転、画面の表示否定除去を検出。 |
| FE だけの関連変更でも必須検査を行う | `test_sidebar_ci_paths.py`、`test_regen_shard_weights.py`。差分不明、通常 backend 差分、限定ジョブ未実行、実サイドバー試験がないXML、skip・失敗を検査。 |

実行結果は MySQL の3件、CI回帰39件が成功。8シャード判定 `verifyShardCoverage` で重み未掲載67件（上限100件）、成功。CIのJUnit XML検証器に対象試験の実XMLを渡し、成功も確認した。ローカルの範囲は実DBとサービス契約であり、ブラウザーから実環境を操作したり、UIの導線を変更したりはしていない。

初回 head `e7f67ba74497d51026a664f2a87c598545cc7567` の限定実MySQLジョブは成功。軽量検査では既存の差分判定回帰が新しい `sidebar_changed` 出力を期待していなかったため失敗した。PR／merge_group のフロント関連のみ、番人本体・CI設定の変更、差分判定不能の出力を契約に追加し、`4b285233` で Node の対象67件、および軽量検査と同じローカル Harness 一式で960成功・失敗0・既存skip9を確認。Python の39件も成功。

`4b285233` の CI shard 0 は独自の Spring 構成により構成キーが基準337から338へ増えて失敗した。`3e4afe28` では既存の `AbstractFlywaySchemaIntegrationTest` と `DataSource` を共有し、上限・凍結ファイルは変更していない。最終版の実 MySQL 試験3件と構成キー番人10件が成功し、試験の実 XML 検証にも成功した。基底の Docker 条件で未実行になる場合は限定CIが XML の skip を拒否する。

## GitHub CI と main 反映

[実装PR #5489](https://github.com/Mannschaft2026/mannschaft/pull/5489) は2026-12-08 14:45:42 JSTに通常のマージキューで main に反映された。採用コミット `7af99624cb20a9a0672ebcafd65e6ae63df4337d` が `origin/main` の祖先であることを確認した。

- [PR head のBackend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47891016997) は8シャード、非JST環境、ArchUnit、実MySQLのサイドバー限定試験、集約チェックがすべて成功。完了証拠JSONのCIは同じPR headの成功ランだけを採った。
- キューで採用された合成コミットの [Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47982930725)、[軽量検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/47982930556)、[台帳ゲート](https://github.com/Mannschaft2026/mannschaft/actions/runs/47982930571)、[ER図](https://github.com/Mannschaft2026/mannschaft/actions/runs/47982930610)、[OpenAPI](https://github.com/Mannschaft2026/mannschaft/actions/runs/47982930444) も成功。Backend CIで実MySQLの限定試験が起動し、成功したことも確認した。
