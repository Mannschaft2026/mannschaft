# migration ベースライン集約: 生成・同値性検証スクリプト

CMP-261201-2347 の試練。本番 DB 未作成の今のうちに、Flyway の旧 V（1259 本）を 1 本のベースライン V へ集約するための**生成物と検証の仕組み**。
このディレクトリのスクリプトは `db/migration` を一切変更しない。旧 V の撤去・番人改修は凍結の御裁可後に別途行う。

## 前提

Docker（デーモン起動済み）、bash、python3（標準ライブラリのみ）、curl。MySQL クライアントはホスト不要（コンテナ内の `mysql` / `mysqldump` を使う）。

## 使い方

```bash
cd backend
scripts/migration-baseline/run-all.sh          # 通し（約 5 分）。--keep で検証用コンテナを残す
```

個別実行（`OUT_DIR` 既定 `backend/build/migration-baseline/`、`.gitignore` 済み）:

| スクリプト | 役割 |
|---|---|
| `01-apply-old.sh` | `mysql:8.0` を起動し、旧 V 全部＋`R__` を Flyway で fresh 適用（所要 `time-old.txt`） |
| `02-generate-baseline.sh` | 旧適用済み DB から `V0.0__baseline.sql`（既定名）を生成 |
| `03-apply-baseline.sh` | ベースライン＋`R__` だけを fresh な MySQL に Flyway で適用（所要 `time-new.txt`） |
| `04-verify-equivalence.sh` | 旧 DB と新 DB を diff。差分 0 なら exit 0、あれば `verify/*.diff` を出して exit 1 |
| `extract_seed_tables.py` / `dump_rows.py` / `infoschema.sql` / `lib.sh` | 部品 |

環境変数: `BASELINE_VERSION`（既定 `0.0`。最終版名は凍結時に決める）、`BASE_SHA`（既定は HEAD。ヘッダに記録）、`MIG_DIR`、`OUT_DIR`、`FLYWAY_IMAGE`、`MYSQL_IMAGE`。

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

## 基準 SHA の決め方（案）

ベースラインは「その時点の main の `db/migration` 全適用結果」なので、凍結後に main へ入った V は含まれない。

1. 凍結宣言（migration を追加する PR の merge を止める）を出す。
2. 凍結時点の main HEAD を `BASE_SHA` とし、その checkout で `BASE_SHA=$(git rev-parse HEAD) run-all.sh` を実行する。
3. 生成物のヘッダに `BASE_SHA` が入る。ベースラインの版名は「基準 SHA 時点の最大 major を上回る値」を `BASELINE_VERSION` で指定する。

## 凍結時の段取り案

1. 凍結宣言。open PR のうち migration を含むものを洗い出し、基準 SHA 確定前に merge するか、集約後に新ベースライン上へ作り直す。
2. 基準 SHA で `run-all.sh` を実行し、差分 0 を確認する。
3. 同一 PR で、旧 V 全撤去（`rollback/` 配下含む）、ベースライン V 追加、`R__` 存続、migration 番人テスト（`FlywayTimestampNamingGuardTest`、`MigrationCollationDeclarationGuardTest` 等 V の個別ファイルを前提とするもの）の改修、ER 図再生成、`backend/.claudecode.md` §18 と README の更新を行う。
4. 開発 DB は作り直し（`docker compose down -v` で `mysql-data` を破棄）。本番 DB は未作成。
5. CI（backend の migration 再生テスト）が新ベースラインで緑になることを確認して merge。凍結解除。

### B プレフィックスについて

Flyway 11.7.2 の OSS CLI では `B<version>__*.sql` のベースライン migration が動作することを実測した（空 DB では B 以下の V を飛ばして B と以降の V のみ適用、`baselineMigrationPrefix` 既定は `B`）。
採るなら旧 V を残したまま B を足す案も可能だが、今回の方針（旧 V 全撤去）では不要。アプリ組込み（Spring Boot）側の挙動は同一 `flyway-core` jar だが、未検証。

## 注意

- 生成物（`V*__baseline.sql`）はコミットしない（基準 SHA が凍結時に決まるため）。
- seed 内の `created_at` 等は旧適用時刻の値が入る（同値性検証ではマスク）。
