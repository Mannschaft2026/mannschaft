# 📜家老の独立静的検分 — CMP-261021-1343 / PR #4232

**静的検分の所見は0件。** 採用差分は未使用の MFA メール OTP 要求イベント型、その型だけをインスタンス化するテストと関連 import、機能設計書の旧型への言及を削除する。既存の稼働経路と配信・ログの6テストは差分に含まれない。ビルド、テストの実行成否、実機および住民探索は本記録の確認範囲外。

## 対象

- リポジトリは `Mannschaft2026/mannschaft`。PR head は `0c64408ef8817933152c3841de1e3efa446e0a14`、採用コミットは `b63ef498f0c158626e403971a571b45c3642c258`、その親は `0912c834783d2996e795a9baf58b5d566f1569e0`。
- PR の merge-base `3fbccf1465b5775200fce56d42412261ac439bcf` から PR head までと、採用親から採用コミットまでの通常のテキスト diff は同一 SHA-256 `e0d61f74d1307dea2181c58f1e88f70988e58222c7e75655b5774a82f91d8826`、同一 stable patch ID `65906f328e096b8b5c2897bd36b7d49c77cf81b2`。3ファイルを照合した。
- `AGENTS.md` と `.claude/commands/検分.md` に沿い、呼び出し側から分離した独立検分者が読み取り専用で調査した。以下の行番号は採用コミット基準。

## 5観点

| 観点 | 結果と根拠 |
| --- | --- |
| コンパイル | 採用前の `backend` 内で同名型が現れるのは型宣言と削除対象テストのみ。採用後の `git grep` は `backend` 全体で該当0件。削除対象の import 2件も除去され、`git diff --check` は終了コード0。コンパイルの実行確認は別工程。 |
| セキュリティ・認可 | `Auth2faService.java:468` のログイン送信は IP レート制限、MFA セッション照合、ロック確認を経て本人のIDで送る。`MfaEmailTwoFactorService.java:90,156` の設定用と本人確認用も同じ送信サービスを使う。`EmailOutboxServiceImpl.java:90` の暗号化と `MfaEmailOutboxDeliveryIT.java:294` の実送信経路ログの非露出アサーションは既存のまま。アクセス制御、Controller、DB スキーマ変更は差分なし。 |
| 仕様整合 | `ValkeyMfaEmailOtpService.java:110,126,291` は本人宛・`MFA_EMAIL_OTP` の同期 enqueue を引き続き行い、送信ごとの ID を生成する。配信 Worker は `EmailOutboxWorker.java:64` から行を処理し、`EmailOutboxServiceImpl.java:360` で既存 renderer に振り分ける。滞留回収は `EmailOutboxStuckRecoveryBatch.java:39,48` と `EmailOutboxRepository.java:68` で、時刻と行の `SENDING` 状態により `PENDING` へ戻す。これらの経路は削除型を参照しない。`docs/features/F09.18_email_delivery_infrastructure.md:879` は現行処理を記載し、タスク一覧とプロトタイプの作業台帳に残る語句はタスク名・受け入れ条件の記録。 |
| 過剰実装 | 型、対応する単独テストと説明の削除に限定。型の代替や依存は追加されていない。 |
| AC完全性 | `docs/task-list.md:648` の条件は未使用型を削除し、ビルド・テストが通ること。削除は静的に確認。正常系は配送3用途と本文、空・null相当は削除型のバックエンド参照0件、境界は連続送信の別IDと失敗後の枠上限、途中失敗は enqueue 例外からの回復を照合。認可は既存のセッション・本人スコープに変更がなく、性能は実行時経路・SQLに差分がないため追加条件なし。採用コミットの実行結果が合格判定に必要。 |

## 残った6テスト

同クラスの @Test は採用親で7件、採用後は6件。差分のテスト側削除は、廃止型の `toString()` だけを検査する1テストと使わなくなった import 2件。以下は `backend/src/test/java/com/mannschaft/app/auth/mfa/MfaEmailOutboxDeliveryIT.java` の @Test 行で、各本文とアサーションは差分上保持されている。

| 行 | 対応する既存契約 |
| --- | --- |
| 152 | AC-50 ログイン用OTPを処理すると SENT、本人宛でコード入りが1通 |
| 171 | AC-50 設定用・本人確認用とも SENT、本人宛でコード入りが1通ずつ |
| 198 | AC-50 enqueue失敗時のエラーと送信枠・待ちの回復 |
| 243 | AC-26 コード・期限・案内を含み、ログインリンクとセッショントークンを含まない本文 |
| 269 | AC-26 同一セッションからの2送信で異なる source event ID と冪等キー |
| 293 | AC-26 実際に Worker のログが捕捉されたことを確認し、コードが含まれないことを検査 |

クラスの Docker 可用性ゲートは61行目。実行証跡の確認時は、ビルドの終了コードに加え、このクラスの実行数とスキップ数を区別できる結果が必要。

## 実行した静的確認

対象 clone の `git --git-dir=<専用のbare clone>` を使った。

- `git log -1 --format='%H%n%P%n%s' b63ef498f0`、`git log -1 --format='%H %P %s' 0c64408ef8`、`git merge-base 0912c83478 0c64408ef8`。
- `git diff --name-status 0912c83478 b63ef498f0`、`git diff --check 0912c83478 b63ef498f0`、`git diff --no-ext-diff 0912c83478 b63ef498f0` と `git diff --no-ext-diff 3fbccf1465 0c64408ef8` を目視・`sha256sum` で照合。両範囲の `git diff` を `git patch-id --stable` でも照合。
- `git grep -n 'MfaEmailOtpRequestedEvent' <revision> -- backend docs` を採用前後で比較。採用後、範囲を `backend` に絞った結果は0件（終了コード1）。`git grep -n 'MFA_EMAIL_OTP' b63ef498f0 -- backend/src/main/java backend/src/main/resources` で実装を追跡。
- `git ls-tree -r --name-only`、`git show <revision>:<path>`、`nl -ba`、`rg` を使い、規約、設計・タスク台帳、送信サービス、Worker、滞留回収のバッチと SQL、および統合テストの実体を確認。

静的証拠では MySQL、Valkey、Worker の実際の配送、外部送信境界の動作やテストの green は判定できない。成果物分類は本番 Java パスを含むため、完了証拠の `scope` は `app`。この文書は `review` の証跡。
