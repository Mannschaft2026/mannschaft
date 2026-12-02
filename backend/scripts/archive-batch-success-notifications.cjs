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

function fail(message) {
  throw new Error(message);
}

function parseId(value, name) {
  if (typeof value !== 'string' || !decimalId.test(value)) {
    fail(`${name} は 0 以上の10進整数で指定してください`);
  }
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

function isTarget(row) {
  // BINARY は既定の case-insensitive collation を迂回する。対象は業務列が後から変わらず、
  // 全 producer を停止した固定上限までを処理する運用に限定する。
  return row.notification_type === 'BATCH_COMPLETED'
    && row.source_type === 'BATCH_JOB_LOG'
    && row.scope_type === 'SYSTEM'
    && row.organization_id === null
    && row.scope_id === null
    && row.actor_id === null;
}

function sameBusinessRow(left, right) {
  return columns.every((column) => comparableValue(left[column]) === comparableValue(right[column]));
}

function comparableValue(value) {
  if (value === null || typeof value !== 'object') return value;
  return JSON.stringify(value);
}

function insertValue(column, value) {
  // mysql2 は JSON 列を object に復元する。プレースホルダへそのまま渡すと
  // "[object Object]" になり JSON 制約を破るので、DB に戻すときだけ文字列化する。
  return column === 'channels_sent' && value !== null && typeof value === 'object'
    ? JSON.stringify(value)
    : value;
}

async function selectedDatabase(connection) {
  const [rows] = await connection.query('SELECT DATABASE() AS selected_database');
  return rows[0].selected_database;
}

async function maxId(connection) {
  const [rows] = await connection.query('SELECT CAST(MAX(id) AS CHAR) AS id FROM notifications');
  return rows[0].id;
}

async function scanAndApply(connection, options) {
  await connection.beginTransaction();
  try {
    // 主キー順の連続窓を先にロックする。対象外も必ず cursor を前進させる。
    const [window] = await connection.query(
      `SELECT ${columns.join(', ')} FROM notifications
       WHERE id > CAST(? AS UNSIGNED) AND id <= CAST(? AS UNSIGNED)
       ORDER BY id ASC LIMIT ? FOR UPDATE`,
      [options.afterId, options.throughId, options.limit],
    );
    const matched = window.filter(isTarget);
    if (matched.length > 0) {
      const ids = matched.map((row) => row.id);
      const [archived] = await connection.query(
        `SELECT ${columns.join(', ')} FROM notifications_archive WHERE id IN (?) FOR UPDATE`, [ids],
      );
      const byId = new Map(archived.map((row) => [row.id, row]));
      for (const row of matched) {
        const existing = byId.get(row.id);
        if (existing && !sameBusinessRow(row, existing)) {
          fail(`退避先に同一 ID の異なる行があります: ${row.id}`);
        }
      }
      const newRows = matched.filter((row) => !byId.has(row.id));
      if (newRows.length > 0) {
        await connection.query(
          `INSERT INTO notifications_archive (${columns.join(', ')}) VALUES ?`,
          [newRows.map((row) => columns.map((column) => insertValue(column, row[column])))],
        );
      }
      const [deleted] = await connection.query('DELETE FROM notifications WHERE id IN (?)', [ids]);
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
    `SELECT ${columns.join(', ')} FROM notifications
     WHERE id > CAST(? AS UNSIGNED) AND id <= CAST(? AS UNSIGNED)
     ORDER BY id ASC LIMIT ?`,
    [options.afterId, options.throughId, options.limit],
  );
  const lastId = window.length === 0 ? options.afterId : String(window[window.length - 1].id);
  return {
    nextAfterId: lastId,
    scanned: window.length,
    matched: window.filter(isTarget).length,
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
