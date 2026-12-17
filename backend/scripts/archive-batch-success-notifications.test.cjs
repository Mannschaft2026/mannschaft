'use strict';

const assert = require('node:assert/strict');
const { spawnSync } = require('node:child_process');
const { randomBytes } = require('node:crypto');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const { after, before, beforeEach, test } = require('node:test');
const { setTimeout: wait } = require('node:timers/promises');
const mysql = require('mysql2/promise');

const cli = join(__dirname, 'archive-batch-success-notifications.cjs');
const migrations = join(__dirname, '../src/main/resources/db/migration');
const database = 'batch_success_archive_test';
const columns = [
  'id', 'user_id', 'organization_id', 'notification_type', 'priority', 'title',
  'body', 'source_type', 'source_id', 'scope_type', 'scope_id', 'action_url',
  'actor_id', 'is_read', 'read_at', 'channels_sent', 'snoozed_until', 'created_at',
];
const selection = columns.join(', ');

let containerId;
let connection;
let cliEnv;

function docker(...args) {
  const result = spawnSync('docker', args, { encoding: 'utf8', timeout: 55_000 });
  assert.ifError(result.error);
  assert.equal(result.status, 0, result.stderr);
  return result.stdout.trim();
}

async function connectWhenReady(options) {
  let lastError;
  for (let attempt = 0; attempt < 40; attempt++) {
    try {
      return await mysql.createConnection(options);
    } catch (error) {
      lastError = error;
      await wait(500);
    }
  }
  throw new Error('試練専用 MySQL の起動を確認できませんでした', { cause: lastError });
}

function readMigration(file) {
  return readFileSync(join(migrations, file), 'utf8');
}

before(async () => {
  const password = randomBytes(18).toString('hex');
  containerId = docker(
    'run', '--rm', '--detach', '--publish', '127.0.0.1::3306',
    '--label', 'io.mannschaft.test=cmp-260910-1608',
    '--env', `MYSQL_ROOT_PASSWORD=${randomBytes(18).toString('hex')}`,
    '--env', `MYSQL_DATABASE=${database}`,
    '--env', 'MYSQL_USER=archive_trial',
    '--env', `MYSQL_PASSWORD=${password}`,
    'mysql:8.0', '--log-bin-trust-function-creators=ON',
  );
  const binding = docker('port', containerId, '3306/tcp').match(/^127\.0\.0\.1:(\d+)$/);
  assert.ok(binding, '試練専用コンテナはループバックの自動採番ポートにだけ接続する');
  const port = Number(binding[1]);

  connection = await connectWhenReady({
    host: '127.0.0.1',
    port,
    database,
    user: 'archive_trial',
    password,
    connectTimeout: 1000,
    multipleStatements: true,
    supportBigNumbers: true,
    bigNumberStrings: true,
    dateStrings: true,
  });
  cliEnv = {
    DB_HOST: '127.0.0.1',
    DB_PORT: String(port),
    DB_NAME: database,
    DB_USER: 'archive_trial',
    DB_PASSWORD: password,
    TZ: 'UTC',
  };

  // 通知に必要なマイグレーションだけを実行し、本体と退避先の型・索引・照合順序を使う。
  await connection.query('CREATE TABLE users (id BIGINT UNSIGNED PRIMARY KEY)');
  await connection.query(readMigration('V4.019__create_notifications_table.sql'));
  await connection.query(readMigration('V65.001__phase4b_notifications_add_org_id.sql'));
  await connection.query(
    'ALTER TABLE notifications DROP FOREIGN KEY fk_notifications_user, DROP FOREIGN KEY fk_notifications_actor',
  );
  await connection.query('ALTER TABLE notifications MODIFY COLUMN organization_id BIGINT UNSIGNED NULL');
  await connection.query(readMigration('V173.20260730033807__create_notifications_archive_and_read_index.sql'));
  const scopeIdMigration = readMigration('V180.20260811135837__unify_notification_scope_id_columns_unsigned.sql');
  const archiveMigration = scopeIdMigration.match(/^ALTER TABLE notifications_archive\b[^;]+;/m);
  assert.ok(archiveMigration, 'アーカイブ側のスコープ ID 型を現行の定義に揃える');
  await connection.query(archiveMigration[0]);
});

after(async () => {
  try {
    if (connection) await connection.end();
  } finally {
    if (containerId) docker('stop', '--time', '5', containerId);
  }
});

beforeEach(async () => {
  await connection.query('TRUNCATE TABLE notifications_archive');
  await connection.query('TRUNCATE TABLE notifications');
});

async function seed(...fixtures) {
  const data = fixtures.map(({ id, ...attributes }) => {
    const row = {
      id,
      user_id: '24',
      organization_id: null,
      notification_type: 'BATCH_COMPLETED',
      priority: 'LOW',
      title: 'バッチ完了',
      body: '処理件数 2 件',
      source_type: 'BATCH_JOB_LOG',
      source_id: '71',
      scope_type: 'SYSTEM',
      scope_id: null,
      action_url: '/system-admin/batches',
      actor_id: null,
      is_read: 0,
      read_at: null,
      channels_sent: '["IN_APP"]',
      snoozed_until: '2026-01-18 03:04:05',
      created_at: '2026-01-17 03:04:05',
      ...attributes,
    };
    return columns.map((column) => row[column]);
  });
  await connection.query(`INSERT INTO notifications (${selection}) VALUES ?`, [data]);
}

async function rows(table = 'notifications') {
  const [found] = await connection.query(`SELECT ${selection} FROM ${table} ORDER BY id`);
  return found;
}

async function binaryBusinessValues(table, id) {
  const [found] = await connection.query(
    `SELECT HEX(CAST(body AS BINARY)) AS body, HEX(CAST(channels_sent AS BINARY)) AS channels_sent
     FROM ${table} WHERE id = ?`, [id],
  );
  return found[0];
}

function runCli(...args) {
  const result = spawnSync(process.execPath, [cli, ...args], {
    encoding: 'utf8',
    env: cliEnv,
    timeout: 20_000,
  });
  assert.ifError(result.error);
  assert.doesNotMatch(result.stderr, /MODULE_NOT_FOUND/, '退避 CLI の入口が必要です');
  return result;
}

function complete(...args) {
  const result = runCli(...args);
  assert.equal(result.status, 0, result.stderr);
  return JSON.parse(result.stdout);
}

function apply(throughId, ...args) {
  return complete('--apply', '--confirm-database', database, '--through-id', throughId, ...args);
}

test('既定の dry-run は上限 ID を取得し、走査した対象を数える', async () => {
  await seed(
    { id: '10' },
    { id: '11', notification_type: 'BATCH_FAILED' },
    { id: '12', source_id: null },
    { id: '13', notification_type: '業務通知' },
  );
  const original = await rows();

  assert.deepEqual(complete(), {
    database,
    mode: 'dry-run',
    throughId: '13',
    nextAfterId: '13',
    scanned: 4,
    matched: 2,
    archived: 0,
    done: true,
  });
  assert.deepEqual(await rows(), original);
  assert.deepEqual(await rows('notifications_archive'), []);
});

test('通知が空なら明示 dry-run は走査なしで終了する', async () => {
  const result = complete('--dry-run');
  assert.equal(result.mode, 'dry-run');
  assert.equal(result.scanned, 0);
  assert.equal(result.matched, 0);
  assert.equal(result.archived, 0);
  assert.equal(result.done, true);
  assert.deepEqual(await rows(), []);
  assert.deepEqual(await rows('notifications_archive'), []);
});

test('主キー窓の dry EXPLAIN は limit 付きの range 走査を使う', async () => {
  await seed({ id: '10' }, { id: '11' }, { id: '12' });
  const [plan] = await connection.query(
    'EXPLAIN SELECT id FROM notifications FORCE INDEX (PRIMARY) WHERE id > CAST(? AS UNSIGNED) AND id <= CAST(? AS UNSIGNED) ORDER BY id LIMIT ?',
    ['0', '12', 2],
  );
  assert.equal(plan[0].key, 'PRIMARY');
  assert.equal(plan[0].type, 'range');
  assert.ok(Number(plan[0].rows) <= 2, '少なくとも limit 行だけを見積もる');
});

test('対象外の窓を越えて再開し、固定上限までを精度を落とさず全ユーザー分移す', async () => {
  const ids = Array.from({ length: 11 }, (_, index) => String(9007199254740992n + BigInt(index)));
  await seed(
    { id: ids[0], notification_type: 'BATCH_FAILED' },
    { id: ids[1], source_type: 'OTHER_JOB_LOG' },
    { id: ids[2], source_id: null },
    { id: ids[3], scope_type: 'ORGANIZATION' },
    { id: ids[4], scope_id: '5' },
    { id: ids[5], organization_id: '6' },
    { id: ids[6], actor_id: '7' },
    { id: ids[7], notification_type: 'batch_completed' },
    { id: ids[8], notification_type: '業務通知' },
    { id: ids[9], user_id: '25', is_read: 1, read_at: '2026-01-17 04:00:00' },
    { id: ids[10] },
  );
  const original = await rows();

  const first = apply(ids[9], '--limit', '2');
  assert.deepEqual(first, {
    database,
    mode: 'apply',
    throughId: ids[9],
    nextAfterId: ids[1],
    scanned: 2,
    matched: 0,
    archived: 0,
    done: false,
  });
  const second = apply(ids[9], '--after-id', first.nextAfterId, '--limit', '7');
  assert.equal(second.nextAfterId, ids[8]);
  assert.equal(second.scanned, 7);
  assert.equal(second.matched, 1);
  assert.equal(second.archived, 1);
  assert.equal(second.done, false);
  const last = apply(ids[9], '--after-id', second.nextAfterId, '--limit', '2');
  assert.equal(last.nextAfterId, ids[9]);
  assert.equal(last.scanned, 1);
  assert.equal(last.archived, 1);
  assert.equal(last.done, true);

  const archivedIds = [ids[2], ids[9]];
  assert.deepEqual(await rows('notifications_archive'), original.filter(({ id }) => archivedIds.includes(id)));
  assert.deepEqual(await rows(), original.filter(({ id }) => !archivedIds.includes(id)));

  const repeated = apply(ids[9], '--after-id', last.nextAfterId, '--limit', '2');
  assert.equal(repeated.scanned, 0);
  assert.equal(repeated.archived, 0);
  assert.equal(repeated.done, true);
  assert.deepEqual(await rows('notifications_archive'), original.filter(({ id }) => archivedIds.includes(id)));
});

test('適用の接続先確認と走査範囲の検証に失敗したら行を保持する', async () => {
  await seed({ id: '10' });
  const original = await rows();
  const valid = ['--apply', '--confirm-database', database, '--through-id', '10'];

  for (const args of [
    ['--apply', '--through-id', '10'],
    ['--apply', '--confirm-database', 'other_database', '--through-id', '10'],
    ['--apply', '--confirm-database', database],
    [...valid, '--limit', '0'],
    [...valid, '--limit', '10001'],
    [...valid, '--after-id', '11'],
    ['--apply', '--confirm-database', database, '--through-id', '18446744073709551616'],
    ['--apply', '--confirm-database', database, '--through-id', '10', '--after-id', '18446744073709551616'],
  ]) {
    assert.notEqual(runCli(...args).status, 0, args.join(' '));
  }
  assert.deepEqual(await rows(), original);
  assert.deepEqual(await rows('notifications_archive'), []);
});

test('同一内容が既に退避済みなら重複を作らず本体を除外できる', async () => {
  await seed({ id: '10' }, { id: '11', is_read: 1, read_at: '2026-01-17 04:00:00' });
  const original = await rows();
  await connection.query(`INSERT INTO notifications_archive (${selection}) SELECT ${selection} FROM notifications WHERE id = 11`);

  apply('11');

  assert.deepEqual(await rows(), []);
  assert.deepEqual(await rows('notifications_archive'), original);
});

test('JSON の大整数・JSON null と SQL NULL、本文の引用符とバックスラッシュを DB 内でビット保持する', async () => {
  const json = '{"number":9007199254740993,"jsonNull":null,"quoted":"\\\\\\\""}';
  const body = '本文: "引用" と \\backslash\\ を含む';
  await seed({ id: '10', body, channels_sent: json }, { id: '11', channels_sent: null });
  const before = await binaryBusinessValues('notifications', '10');

  apply('11');

  assert.deepEqual(await binaryBusinessValues('notifications_archive', '10'), before);
  const archived = await rows('notifications_archive');
  assert.equal(archived.find((row) => row.id === '11').channels_sent, null, 'SQL NULL は JSON null と混同しない');
});

test('2^53 超から signed 上限までの狭い UNSIGNED 窓を誤って丸めない', async () => {
  await seed(
    { id: '9007199254740992' },
    { id: '9007199254740993' },
    { id: '9223372036854775807' },
  );
  const result = apply('9007199254740993', '--after-id', '9007199254740992', '--limit', '1');
  assert.equal(result.scanned, 1);
  assert.equal(result.nextAfterId, '9007199254740993');
  assert.deepEqual((await rows('notifications_archive')).map((row) => row.id), ['9007199254740993']);
  assert.deepEqual((await rows()).map((row) => row.id), ['9007199254740992', '9223372036854775807']);
});

test('退避 INSERT をトリガーが改変したら削除前照合で全体をロールバックする', async () => {
  await seed({ id: '10', body: '原文' });
  const original = await rows();
  await connection.query(`
    CREATE TRIGGER archive_trial_insert_tamper BEFORE INSERT ON notifications_archive
    FOR EACH ROW SET NEW.body = '改変済み'
  `);
  try {
    const failure = runCli('--apply', '--confirm-database', database, '--through-id', '10');
    assert.notEqual(failure.status, 0);
    assert.match(failure.stderr, /退避後の完全一致/);
    assert.deepEqual(await rows(), original);
    assert.deepEqual(await rows('notifications_archive'), []);
  } finally {
    await connection.query('DROP TRIGGER archive_trial_insert_tamper');
  }
});

test('退避先の同一 ID が異なる本文を持つ場合はチャンク全体を保持する', async () => {
  await seed({ id: '10', body: 'BATCH' }, { id: '11', body: 'BATCH' });
  const original = await rows();
  await connection.query(`INSERT INTO notifications_archive (${selection}) SELECT ${selection} FROM notifications WHERE id = 11`);
  await connection.query("UPDATE notifications_archive SET body = 'batch' WHERE id = 11");
  const preexisting = await rows('notifications_archive');

  const failure = runCli('--apply', '--confirm-database', database, '--through-id', '11');
  assert.notEqual(failure.status, 0);

  assert.deepEqual(await rows(), original);
  assert.deepEqual(await rows('notifications_archive'), preexisting);
});

test('本体の削除途中で失敗したら退避先へのコピーも巻き戻り、同じ範囲から再実行できる', async () => {
  await seed({ id: '10' }, { id: '11' });
  const original = await rows();
  await connection.query(`
    CREATE TRIGGER archive_trial_delete_error BEFORE DELETE ON notifications
    FOR EACH ROW
    BEGIN
      IF OLD.id = 11 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'archive trial delete error';
      END IF;
    END
  `);

  try {
    const failure = runCli('--apply', '--confirm-database', database, '--through-id', '11');
    assert.notEqual(failure.status, 0);
    assert.match(failure.stderr, /archive trial delete error/);
    assert.deepEqual(await rows(), original);
    assert.deepEqual(await rows('notifications_archive'), []);
  } finally {
    await connection.query('DROP TRIGGER archive_trial_delete_error');
  }

  apply('11');
  assert.deepEqual(await rows(), []);
  assert.deepEqual(await rows('notifications_archive'), original);
});
