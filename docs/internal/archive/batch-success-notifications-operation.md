# BATCH_COMPLETED 成功通知の一回限り退避手順

対象は `notification_type` が `BATCH_COMPLETED`、`source_type` が `BATCH_JOB_LOG`、`scope_type` が `SYSTEM` の**文字単位で完全一致**であり、`organization_id`、`scope_id`、`actor_id` が NULL の通知だけである。`source_id` は NULL を許容する。標準の保持バッチへの組込みや Flyway による自動実行はしない。

この手順は検証専用 DB に限定する。本番データ、実利用者データ、共有開発 DB では実行しない。

## 実行前の確認

1. 全インスタンスで旧 producer を停止し、進行中の配送を排出し切ったことを確認する。PK 窓が安全なのは、対象の型・ソースが永続後に変わらず、producer 停止後に上限を固定する場合だけである。
2. 接続先を環境変数で指定する。DB 利用者には `notifications` と `notifications_archive` の SELECT/INSERT/DELETE 権限だけを与える。
3. まず既定の dry-run を実行する。接続先、件数、上限候補を JSON で記録する。

```bash
export DB_HOST=127.0.0.1 DB_PORT=3306 DB_NAME=batch_success_archive_test
export DB_USER=archive_trial DB_PASSWORD='...'
/tmp/cmp-260910-1608-node.JEe9Xp/bin/node backend/scripts/archive-batch-success-notifications.cjs
```

4. 全 dry-run を終えるまで上限 `throughId` を変更しない。最初の出力の `throughId` を控え、接続先と件数が想定どおりであることを別途 SQL でも照合する。

```sql
SELECT DATABASE();
SELECT COUNT(*) FROM notifications
WHERE BINARY notification_type = BINARY 'BATCH_COMPLETED'
  AND BINARY source_type = BINARY 'BATCH_JOB_LOG'
  AND BINARY scope_type = BINARY 'SYSTEM'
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
NODE=/tmp/cmp-260910-1608-node.JEe9Xp/bin/node
$NODE backend/scripts/archive-batch-success-notifications.cjs \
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
/tmp/cmp-260910-1608-node.JEe9Xp/bin/node --test backend/scripts/archive-batch-success-notifications.test.cjs
```

試練は dry-run、巨大な BIGINT ID、対象外を含む再開、DB 名確認、既退避の完全一致／不一致、削除途中のロールバックを検証する。さらに MySQL 8 の dry `EXPLAIN` で主キー range 走査と `limit` 上限を確認し、JSON 大整数・JSON null・SQL NULL と引用符／バックスラッシュを含む本文を DB 内コピーでバイト保持することを検証する。終了後、ラベル `io.mannschaft.test=cmp-260910-1608` の試練コンテナが残っていないことを確認する。
