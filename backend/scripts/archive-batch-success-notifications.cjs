'use strict';

// BATCH_COMPLETED のうち、過去の配送実績だけを一回限り退避するための運用 CLI。
// stdout は機械可読な進捗 JSON のみとし、診断は stderr に出す。
const mysql = require('mysql2/promise');

const columns = [
  'id', 'user_id', 'organization_id', 'notification_type', 'priority', 'title',
  'body', 'source_type', 'source_id', 'scope_type', 'scope_id', 'action_url',
  'actor_id', 'is_read', 'read_at', 'channels_sent', 'snoozed_until', 'created_at',
];
const maximumLimit = 10_000;
const decimalId = /^(?:0|[1-9][0-9]*)$/;
const maximumUnsignedBigInt = 18_446_744_073_709_551_615n;

function fail(message) {
  throw new Error(message);
}

function parseId(value, name) {
  if (typeof value !== 'string' || !decimalId.test(value)) {
    fail(`${name} は 0 以上の10進整数で指定してください`);
  }
  if (BigInt(value) > maximumUnsignedBigInt) fail(`${name} は BIGINT UNSIGNED の範囲で指定してください`);
  return value;
}

function parseArguments(argv) {
  const options = { mode: 'dry-run', afterId: '0', limit: 1000 };
  let requestedMode;
  for (let index = 0; index < argv.length; index++) {
    const argument = argv[index];
    if (argument === '--apply' || argument === '--dry-run') {
      const mode = argument.slice(2);
      if (requestedMode && requestedMode !== mode) fail('--apply と --dry-run は同時に指定できません');
      requestedMode = mode;
      options.mode = mode;
    }
    else if (argument === '--through-id') options.throughId = parseId(argv[++index], '--through-id');
    else if (argument === '--after-id') options.afterId = parseId(argv[++index], '--after-id');
    else if (argument === '--limit') {
      const value = argv[++index];
      if (!/^[1-9][0-9]*$/.test(value || '')) fail('--limit は 1 以上の整数で指定してください');
      options.limit = Number(value);
      if (!Number.isSafeInteger(options.limit) || options.limit > maximumLimit) {
        fail(`--limit は 1 から ${maximumLimit} の範囲で指定してください`);
      }
    } else if (argument === '--confirm-database') {
      options.confirmDatabase = argv[++index];
      if (!options.confirmDatabase) fail('--confirm-database にはデータベース名が必要です');
    } else {
      fail(`未対応の引数です: ${argument}`);
    }
  }
  if (options.mode === 'apply' && (!options.throughId || !options.confirmDatabase)) {
    fail('--apply には --through-id と --confirm-database が必要です');
  }
  if (options.throughId && BigInt(options.afterId) > BigInt(options.throughId)) {
    fail('--after-id は --through-id 以下で指定してください');
  }
  return options;
}

const targetWhere = `
  CAST(notification_type AS BINARY) = CAST('BATCH_COMPLETED' AS BINARY)
  AND CAST(source_type AS BINARY) = CAST('BATCH_JOB_LOG' AS BINARY)
  AND CAST(scope_type AS BINARY) = CAST('SYSTEM' AS BINARY)
  AND organization_id IS NULL AND scope_id IS NULL AND actor_id IS NULL`;

const exactBusinessRow = columns.map((column) =>
  `CAST(n.${column} AS BINARY) <=> CAST(a.${column} AS BINARY)`,
).join(' AND ');

function unsignedIds(ids) {
  return `(${ids.map(() => 'CAST(? AS UNSIGNED)').join(', ')})`;
}

async function selectedDatabase(connection) {
  const [rows] = await connection.query('SELECT DATABASE() AS selected_database');
  return rows[0].selected_database;
}

async function maxId(connection) {
  const [rows] = await connection.query('SELECT CAST(MAX(id) AS CHAR) AS id FROM notifications');
  return rows[0].id;
}

async function countTargets(connection, ids) {
  if (ids.length === 0) return 0;
  const [rows] = await connection.query(
    `SELECT COUNT(*) AS count FROM notifications WHERE id IN ${unsignedIds(ids)} AND ${targetWhere}`, ids,
  );
  return Number(rows[0].count);
}

async function scanAndApply(connection, options) {
  await connection.beginTransaction();
  try {
    // 主キー順の連続窓を先にロックする。対象外も必ず cursor を前進させる。
    const [window] = await connection.query(
      `SELECT id FROM notifications FORCE INDEX (PRIMARY)
       WHERE id > CAST(? AS UNSIGNED) AND id <= CAST(? AS UNSIGNED)
       ORDER BY id ASC LIMIT ? FOR UPDATE`,
      [options.afterId, options.throughId, options.limit],
    );
    const windowIds = window.map((row) => row.id);
    let matched = [];
    if (windowIds.length > 0) {
      const [targetRows] = await connection.query(
        `SELECT id FROM notifications WHERE id IN ${unsignedIds(windowIds)} AND ${targetWhere} FOR UPDATE`, windowIds,
      );
      matched = targetRows.map((row) => row.id);
    }
    if (matched.length > 0) {
      const [mismatched] = await connection.query(
        `SELECT n.id FROM notifications n JOIN notifications_archive a ON a.id = n.id
         WHERE n.id IN ${unsignedIds(matched)} AND NOT (${exactBusinessRow}) FOR UPDATE`, matched,
      );
      if (mismatched.length > 0) fail(`退避先に同一 ID の異なる行があります: ${mismatched[0].id}`);
      await connection.query(
        `INSERT INTO notifications_archive (${columns.join(', ')})
         SELECT ${columns.map((column) => `n.${column}`).join(', ')}
         FROM notifications n LEFT JOIN notifications_archive a ON a.id = n.id
         WHERE n.id IN ${unsignedIds(matched)} AND a.id IS NULL`, matched,
      );
      const [postInsertFailure] = await connection.query(
        `SELECT n.id FROM notifications n LEFT JOIN notifications_archive a ON a.id = n.id
         WHERE n.id IN ${unsignedIds(matched)} AND (a.id IS NULL OR NOT (${exactBusinessRow})) FOR UPDATE`, matched,
      );
      if (postInsertFailure.length > 0) fail(`退避後の完全一致を確認できません: ${postInsertFailure[0].id}`);
      const [deleted] = await connection.query(`DELETE FROM notifications WHERE id IN ${unsignedIds(matched)}`, matched);
      if (deleted.affectedRows !== matched.length) fail('通知本体の削除件数が退避対象と一致しません');
    }
    await connection.commit();
    const lastId = window.length === 0 ? options.afterId : String(window[window.length - 1].id);
    return {
      nextAfterId: lastId,
      scanned: window.length,
      matched: matched.length,
      archived: matched.length,
      done: window.length < options.limit,
    };
  } catch (error) {
    await connection.rollback();
    throw error;
  }
}

async function scanDryRun(connection, options) {
  const [window] = await connection.query(
    `SELECT id FROM notifications FORCE INDEX (PRIMARY)
     WHERE id > CAST(? AS UNSIGNED) AND id <= CAST(? AS UNSIGNED)
     ORDER BY id ASC LIMIT ?`,
    [options.afterId, options.throughId, options.limit],
  );
  const lastId = window.length === 0 ? options.afterId : String(window[window.length - 1].id);
  return {
    nextAfterId: lastId,
    scanned: window.length,
    matched: await countTargets(connection, window.map((row) => row.id)),
    archived: 0,
    done: window.length < options.limit,
  };
}

async function main() {
  const options = parseArguments(process.argv.slice(2));
  const connection = await mysql.createConnection({
    host: process.env.DB_HOST || '127.0.0.1',
    port: Number(process.env.DB_PORT || 3306),
    user: process.env.DB_USER,
    password: process.env.DB_PASSWORD,
    database: process.env.DB_NAME,
    supportBigNumbers: true,
    bigNumberStrings: true,
    dateStrings: true,
  });
  try {
    const database = await selectedDatabase(connection);
    if (options.mode === 'apply' && database !== options.confirmDatabase) {
      fail(`接続先データベースが確認値と一致しません: ${database}`);
    }
    if (!options.throughId) options.throughId = (await maxId(connection)) || options.afterId;
    if (BigInt(options.afterId) > BigInt(options.throughId)) fail('--after-id は --through-id 以下で指定してください');
    const result = options.mode === 'apply'
      ? await scanAndApply(connection, options)
      : await scanDryRun(connection, options);
    process.stdout.write(`${JSON.stringify({ database, mode: options.mode, throughId: options.throughId, ...result })}\n`);
  } finally {
    await connection.end();
  }
}

main().catch((error) => {
  process.stderr.write(`${error.message}\n`);
  process.exitCode = 1;
});
