# BATCH_COMPLETED 成功通知の一回限り退避手順

対象は `notification_type` が `BATCH_COMPLETED`、`source_type` が `BATCH_JOB_LOG`、`scope_type` が `SYSTEM` の**文字単位で完全一致**であり、`organization_id`、`scope_id`、`actor_id` が NULL の通知だけである。`source_id` は NULL を許容する。標準の保持バッチへの組込みや Flyway による自動実行はしない。

この検証は専用 DB に限定する。稼働 DB での実行には、接続先・対象範囲・停止計画を添えた別途の御裁可が必要である。

## 実行前の確認

1. 全インスタンスで旧 producer を停止し、進行中の配送を排出し切ったことを確認する。PK 窓が安全なのは、対象の型・ソースが永続後に変わらず、producer 停止後に上限を固定する場合だけである。
2. 接続先を環境変数で指定する。検証用のローカル公開ポートは他の MySQL と競合しない値を使う。dry-run は `notifications` の SELECT、適用は `notifications` の SELECT/DELETE と `notifications_archive` の SELECT/INSERT を必要とする。
3. まず既定の dry-run を実行する。接続先、件数、上限候補を JSON で記録する。

```bash
export DB_HOST=127.0.0.1 DB_PORT=33316 DB_NAME=batch_success_archive_test
export DB_USER=archive_trial
read -rs DB_PASSWORD; export DB_PASSWORD; echo
node backend/scripts/archive-batch-success-notifications.cjs
```

4. 全 dry-run を終えるまで上限 `throughId` を変更しない。最初の出力の `throughId` を控え、接続先と件数が想定どおりであることを別途 SQL でも照合する。

```sql
SELECT DATABASE();
SELECT COUNT(*) FROM notifications
WHERE CAST(notification_type AS BINARY) = CAST('BATCH_COMPLETED' AS BINARY)
  AND CAST(source_type AS BINARY) = CAST('BATCH_JOB_LOG' AS BINARY)
  AND CAST(scope_type AS BINARY) = CAST('SYSTEM' AS BINARY)
  AND organization_id IS NULL AND scope_id IS NULL AND actor_id IS NULL
  AND id <= <throughId>;
```

必要なら窓に対して `EXPLAIN` を採り、主キー範囲走査と `limit` が効いていることを検証する。

```sql
EXPLAIN SELECT id FROM notifications
WHERE id > <afterId> AND id <= <throughId> ORDER BY id LIMIT <limit>;
```

## 段階適用と再開

既定は dry-run である。書込みには `--apply`、固定済みの `--through-id`、さらに `SELECT DATABASE()` と厳密照合する `--confirm-database` が全て必要である。`--after-id` の既定は 0、`--limit` の既定は 1000、最大は 10000。

```bash
node backend/scripts/archive-batch-success-notifications.cjs \
  --apply --confirm-database "$DB_NAME" --through-id 123456 --after-id 0 --limit 1000
```

出力 JSON の `nextAfterId` を次回の `--after-id` に渡し、同じ `throughId` と接続先確認値を使い続ける。`done: true` まで反復する。一回の実行は主キーの連続窓を最大 `limit` 行だけ走査する。対象外の行しかなくてもカーソルは進む。

途中で失敗した場合は、その失敗した実行に使った `afterId` から、同じ `throughId` で再開する。対象行は短い単一トランザクションで行ロック、退避、削除される。既に退避済みの同一 ID は全業務列が完全一致するときだけ再実行可能で、不一致・挿入失敗・削除失敗ならロールバックして本体を保護する。

標準保持バッチまたは退会削除と同時に走らせない。やむを得ず競合し得る運用では、双方を同じロック順・同一トランザクションで扱える実装にするか、ロック待ち／デッドロックを失敗として再試行する調停を事前に用意する。この一回限り CLI はその調停を代替しない。

## 専用 DB の検証

専用 MySQL 8 コンテナだけを起動して、実スキーマ migration を使う試練を実行する。

```bash
cd backend/scripts
npm ci --ignore-scripts
cd ../..
node --test backend/scripts/archive-batch-success-notifications.test.cjs
```

試練は dry-run、巨大な BIGINT ID、対象外を含む再開、DB 名確認、既退避の完全一致／不一致、削除途中のロールバックを検証する。さらに MySQL 8 の dry `EXPLAIN` で主キー range 走査と `limit` 上限を確認し、JSON 大整数・JSON null・SQL NULL と引用符／バックスラッシュを含む本文を DB 内コピーでバイト保持することを検証する。終了後、ラベル `io.mannschaft.test=cmp-260910-1608` の試練コンテナが残っていないことを確認する。

## AC5 の専用環境実測（参考）

専用 Docker MySQL 8 に、現行に近い両通知表・主キー・通知索引と固定短文の合成 1,700,000 行（10 行に 1 行が対象）を作成して測定した。対象／非対象が混在する 1,000 行窓では `EXPLAIN` は `PRIMARY` の `range`、dry-run は 0.238 秒（100 件一致）、apply は 0.174 秒（100 件退避）だった。本体は 1,700,000 件から 1,699,900 件、archive は 0 件から 100 件へ変化した。これは専用コンテナ上の一回限りの合成測定であり、稼働DBの容量・負荷・ロック待ちを代表する値ではない。
