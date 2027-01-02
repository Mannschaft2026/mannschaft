# CMP-261021-1340 検証記録

## 範囲

起票元は CMP-261012-0910 の MFA 派生案件。

MFA の有効化（TOTP・メール）、無効化、バックアップコードの使用と再生成、回復要求と確定。成功監査・通知・永続状態のコミット境界を点検した。パスキー登録や他機能の通知整理は起票元の MFA 操作に直接対応しないため対象外。製品コード、公開 API、画面、データ移行に差分はない。

## ローカル検証

基準は `bacaf7d122ec80a6d1547ab73f342304f297f21f`。固定 JDK と Gradle の共用 turnstile を使用した。

| 受け入れ条件 | 検証 |
| --- | --- |
| AC1 操作と責務 | 対象操作、監査イベント、Outbox の対応を transaction-map.md に記録 |
| AC2 コミット | 独立した実 MySQL 接続からコミット前の副作用ゼロ、コミット後の成功監査・本人宛 Outbox の厳密差分と別利用者不変を確認 |
| AC3 ロールバック | 同一利用者のコミット対照。MFA・回復・refresh の対象行の復元、成功監査と対象 Outbox の増加なしを確認 |
| AC4 通知不能 | 対象宛先での enqueue 省略／拒否と、外部メール送信境界の一時失敗を分け、確定済み状態と成功監査を保持して Outbox を SENT にしないことを観測 |
| AC5 DB 外の状態 | 通常操作の代表例で実 MySQL と専用実 Valkey を使用し、コミット・明示ロールバック時に DB と期限付き Valkey 状態を別々に確認 |

- `MfaTransactionBoundaryIT` は `d20becb80b1e9525a85f47cdd1e5209da66c175d` で 10 件成功、失敗・skip 0。実 Spring と実 MySQL を利用し、Valkey は既存代役。メール送信失敗試験は外部送信境界を代役に一時的に差し替え、実 Outbox と実データを観測した。
- `MfaValkeyTransactionObservationIT` は `aafb176eb27d308aa13874a56e897e8ec766cd58` の試験を含む最終ソースの合同実行で 2 件成功、失敗・skip 0。実 Spring・実 MySQL と専用実 Valkey を使い、Spring テスト基底の Redis テンプレートの対象操作を実 Lettuce 接続に委譲した。DB のロールバックに連動しない期限付き状態は現行の観測結果として記録した。画面を起動する実機 E2E は適用外。
- `archUnitTest` 41件と `archUnitFreezeStoreIntegrityTest` 2件が成功した。既存 freeze store の自動更新22行はコミットの差分に含めなかった。
- 初回の合同実行は TX 7/10。rollback 後の空の Outbox に宛先の実在を要求していた試験側の条件を修正した。rollback の厳密な増分ゼロを維持し、本人宛の実在は commit 対照で観測した。最終 TX は10/10。
- 独立検分では独立接続、非同期待機、コミット対照、配送失敗、清掃、試験構成の限界を照合した。最終差分に修正必須の指摘はなかった。

## 公式 CI

実装 [#7123](https://github.com/Mannschaft2026/mannschaft/pull/7123) の head は `d20becb80b1e9525a85f47cdd1e5209da66c175d`。公式 [Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/53079060661) で全8分割、ArchUnit、非 JST タイムゾーン、Docker ビルド、集約の Compile & Test が成功した。対象外の Sidebar module reachability は予定どおり skip。[軽量検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/53079060664)、[OpenAPI](https://github.com/Mannschaft2026/mannschaft/actions/runs/53079060688)、[ER](https://github.com/Mannschaft2026/mannschaft/actions/runs/53079060669)、[台帳ゲート](https://github.com/Mannschaft2026/mannschaft/actions/runs/53079102616) も成功した。

| クラス | 公式 Backend CI のテスト終了ログ |
| --- | --- |
| `MfaTransactionBoundaryIT` | [shard 5](https://github.com/Mannschaft2026/mannschaft/actions/runs/53079060661/job/164365466742)、03:17:28 UTC、`[ci-class-end] result=SUCCESS`、24,840 ms |
| `MfaValkeyTransactionObservationIT` | [shard 2](https://github.com/Mannschaft2026/mannschaft/actions/runs/53079060661/job/164365466912)、03:19:02 UTC、`[ci-class-end] result=SUCCESS`、67,298 ms |

JUnit XML は GitHub の保存先からこの環境へのダウンロードが拒否されたため、公式 CI での実行はジョブログのクラス開始・終了行で照合した。10件・2件の内訳と skip 0 はローカル JUnit の集計を記録した。

`3a382c9fc454685c8d17c8a1df841971eb67e2c2` の[マージキュー側 Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/53127739579) も全8分割と Compile & Test が成功した。#7123 の同 SHA が main の履歴に入り、試験2ファイルが PR head と同じ内容であることを確認した。
