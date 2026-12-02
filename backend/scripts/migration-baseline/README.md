# migration ベースライン集約: 生成・同値性検証スクリプト

CMP-261201-2347。Flyway の旧 V（約 1260 本）の全適用結果を、Flyway の **baseline migration（`B` プレフィックス）1 本**
`backend/src/main/resources/db/migration-baseline/B{基準版}__baseline.sql` にまとめるための**生成と同値性検証の仕組み**。
**旧 V は削除しない**（マスター裁可 2026-12-01）。空 DB では B が旧 V を代替して構築が約 2 分半 → 約 20 秒になり、履歴のある DB では B は無視される。
このディレクトリのスクリプトは `db/migration`・`db/migration-baseline` を変更しない（生成物は `backend/build/migration-baseline/`）。置き換えは下記「再生成手順」で手で行う。

## 前提

Docker（デーモン起動済み）、bash、python3（標準ライブラリのみ）、curl。MySQL クライアントはホスト不要（コンテナ内の `mysql` / `mysqldump` を使う）。

## 使い方

```bash
cd backend
BASELINE_PREFIX=B BASELINE_VERSION=<基準 SHA の最大版> scripts/migration-baseline/run-all.sh   # 通し（約 5 分）。--keep で検証用コンテナを残す
```

個別実行（`OUT_DIR` 既定 `backend/build/migration-baseline/`、`.gitignore` 済み）:

| スクリプト | 役割 |
|---|---|
| `01-apply-old.sh` | `mysql:8.0` を起動し、旧 V 全部＋`R__` を Flyway で fresh 適用（所要 `time-old.txt`） |
| `02-generate-baseline.sh` | 旧適用済み DB から `V0.0__baseline.sql`（既定名）を生成 |
| `03-apply-baseline.sh` | ベースライン（`B`/`V` どちらでも）＋`R__` だけを fresh な MySQL に Flyway CLI で適用（所要 `time-new.txt`） |
| `04-verify-equivalence.sh` | 旧 DB と新 DB を diff。差分 0 なら exit 0、あれば `verify/*.diff` を出して exit 1 |
| `extract_seed_tables.py` / `dump_rows.py` / `infoschema.sql` / `lib.sh` | 部品 |

環境変数: `BASELINE_PREFIX`（既定 `V`＝単独適用の検証用。実際に使う生成物は `B`）、`BASELINE_VERSION`（既定 `0.0`。実運用は基準 SHA の `db/migration` の最大版と同じ値）、`BASE_SHA`（既定は HEAD。ヘッダに記録）、`MIG_DIR`、`OUT_DIR`、`FLYWAY_IMAGE`、`MYSQL_IMAGE`。

## 再現条件（テスト・本番と揃えたもの）

- MySQL: `mysql:8.0`、`--character-set-server=utf8mb4 --collation-server=utf8mb4_0900_ai_ci --default-time-zone=+00:00 --log_bin_trust_function_creators=1`
  （`SchemaCollationPolicy` と `infra/terraform/modules/data/main.tf` の RDS パラメータグループ、Testcontainers 系テストの起動引数）。
- Flyway: アプリ組込みと同じ **11.7.2**（Spring Boot 3.5.13 の BOM 管理）を公式 CLI イメージ `flyway/flyway:11.7.2` で実行、`outOfOrder=true`。
- JDBC ドライバ: **MySQL Connector/J**（BOM 管理の 9.6.0）を Maven Central から取得してマウントする。CLI イメージ同梱の MariaDB ドライバだと接続照合順序が `utf8mb4_unicode_ci` になり、V215 等が `Illegal mix of collations` で落ちる（アプリと挙動が違う）ため。Maven Central が 429 の場合は別ミラーへフォールバックする。

## ベースラインの中身

1. スキーマ: `mysqldump --no-data --routines --triggers --events`（`DEFINER` と `AUTO_INCREMENT=` 値を除去、`flyway_schema_history` を除外）。
2. seed: 「migration 内で `INSERT`/`REPLACE` される表」∩「最終 DB に存在する表」から `tmp_*`・`collation_precheck_findings`・`flyway_schema_history` を除いた表を、主キー順・1 行 1 `INSERT`（`--complete-insert --hex-blob`）で出力。
3. 安全網: seed 対象外なのに行が残っている表があれば生成を失敗させる（動的 SQL 等による抽出漏れの検出）。
4. `R__` は存続。ベースライン適用後に Flyway が `R__` を実行する。

## 同値性検証の内容

旧 全適用 DB と「ベースライン＋`R__`」DB を比較し、すべて差分 0 で成功。

- `information_schema`: SCHEMATA / TABLES（charset・collation・comment・engine・row_format）/ COLUMNS（生成列式含む全属性）/ STATISTICS（FULLTEXT・式インデックス・可視性）/ TABLE_CONSTRAINTS / KEY_COLUMN_USAGE / REFERENTIAL_CONSTRAINTS / CHECK_CONSTRAINTS / TRIGGERS / ROUTINES / PARAMETERS / VIEWS / EVENTS / PARTITIONS
- `SHOW CREATE` 相当: `mysqldump --no-data --routines --triggers --events` の全文（FULLTEXT の `WITH PARSER` もここで比較）
- 全表の行数、seed 表の全行（主キー順）

比較から意図的に外すもの: `AUTO_INCREMENT` カウンタ、`CREATE_TIME`/`UPDATE_TIME`/`TABLE_ROWS`/`CARDINALITY` 等の揮発値、`DEFAULT CURRENT_TIMESTAMP` / `ON UPDATE` 列の値（実行時刻依存のため `<masked>`）、`flyway_schema_history`。

検証器自体の健全性は、新 DB に意図的な差分（表コメント変更・seed 行削除）を入れて差分検出されることを確認済み。

## 再生成手順

再生成は**必須ではない**（古い B は壊れず、基準以降の V は空 DB でも B の後に通常適用される）。空 DB の構築が気になる程度に V が溜まったら行う。

1. origin/main の最新を checkout する（作業は worktree + PR）。`db/migration` の最大版を確認する:
   `ls backend/src/main/resources/db/migration | grep ^V | sort -V | tail -1`（例: `V276.20261201041636__...` → 版 `276.20261201041636`）。
2. `cd backend && BASELINE_PREFIX=B BASELINE_VERSION=276.20261201041636 BASE_SHA=$(git rev-parse HEAD) scripts/migration-baseline/run-all.sh` が差分 0（exit 0）で終わること。
3. 生成物 `backend/build/migration-baseline/B<版>__baseline.sql` を `db/migration-baseline/` へコピーし、旧 B を `git rm`（B は常に 1 本。`FlywayBaselineEquivalenceTest` が 1 本であることを確認する）。
4. `FlywayBaselineEquivalenceTest` を実行して緑を確認する（`cd backend && ./gradlew test --tests '*FlywayBaselineEquivalenceTest'`）。

版名を基準 SHA の最大版と同じにする理由: その V 自身は B に含まれるので Flyway が重複適用せず（B の版以下は飛ばす）、より新しい V だけが B の後に適用される。

## B の挙動（実測: Flyway 11.7.2・Spring Boot 組込み・`out-of-order: true`・MySQL 8.0）

| 状況 | 結果 |
|---|---|
| 空 DB（B + 旧 V + `R__` + より新しい V） | B（履歴の type は `SQL_BASELINE`）→ より新しい V → `R__`。旧 V は適用されない。約 23 秒（旧 V 全適用は約 146 秒） |
| 履歴ありの DB（旧 V 全適用済み）に B を足す | validate 失敗なし。B は無視、何も再適用されない。その後の新しい V は通常適用 |
| 途中まで適用済みの DB（例: V230 まで）に B を足す | B は無視。残りの旧 V（V230 以降）が通常適用される |
| 空 DB で B と同じ版・より古い版を `target` に指定 | **B が適用される**（`target(100.001)` でも B を適用。B 以下の最新を選ぶ仕様ではなかった）。このため B は `db/migration` と別ディレクトリに置き、`target` で旧版を作る既存テストの `classpath:db/migration` に入れない |

## 注意

- 生成物の B は**手編集しない**（再生成で置き換える）。`backend/build/migration-baseline/` 配下の生成物は `.gitignore` 済み。
- seed 内の `created_at` 等は旧適用時刻の値が入る（同値性検証ではマスク）。
- 空 DB で B を適用すると、B が作った表・seed の上に `R__` が再実行されるが、`R__` は冪等（同値性検証で差分 0 を確認済み）。
