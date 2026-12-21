/**
 * CMP-261124-0159 実機 E2E の前提データ（F00 §20.9「実機 E2E の前提データ」(b)(c)(d)）を作る seed スクリプト。
 *
 * テスト用のデータだけを作り、作った行の ID を記録ファイル（既定 ~/.mannschaft-e2e/cmp0159-<実行ID>.json）へ残す。
 * 後始末は cleanup-cmp0159-e2e.js が記録ファイルにある ID だけを消す（既存の利用者データには触れない）。
 *
 * 使い方（実行 ID は JST の YYMMDDHHmm など、実行ごとに一意の英数字）:
 *   node backend/scripts/seed-cmp0159-e2e.js users --run-id 2612121530
 *       ログインアカウント（管理者・メンバー・サポーター・ゲスト・部外者・他テナントの管理者・ロールだけ残った元管理者・副管理者）を作る。
 *       メールは e2e-0159-<役割>-<実行ID>@test.mannschaft.local。パスワードは E2E_PASSWORD（既定 TestPass2026!）。
 *   node backend/scripts/seed-cmp0159-e2e.js register-team --run-id 2612121530 --slug e2e-0159-2612121530-private
 *       UI / API で作った使い捨てチーム（slug は e2e-0159-<実行ID> で始まること）を記録する（チームは変更しない）。
 *   node backend/scripts/seed-cmp0159-e2e.js fixture --run-id 2612121530 --slug e2e-0159-2612121530-private
 *       是正前データを模したフィクスチャ（(b)）。記録済みの非公開チーム（visibility = MEMBERS_AND_ABOVE）に、
 *       サポーターの在籍（memberships の role_kind = SUPPORTER・left_at IS NULL。user_roles は作らない）と
 *       ゲストのロール（user_roles の GUEST。memberships は作らない）を入れる。roles.id は名前で引く。
 *   node backend/scripts/seed-cmp0159-e2e.js guest --run-id 2612121530 --slug e2e-0159-2612121530-pub
 *       記録済みのチーム（公開範囲は問わない）に、guest アカウントの GUEST ロール（user_roles の GUEST だけ）を入れる。
 *       GUEST を付与する画面の流れが無いため（招待で付与できるのは MEMBER / SUPPORTER だけ）、アリシゼーションの前提データ用。
 *   node backend/scripts/seed-cmp0159-e2e.js stale-admin --run-id 2612121530 --slug e2e-0159-2612121530-private
 *       在籍を失ってロールだけ残った元管理者（user_roles の ADMIN だけ。memberships は作らない）を、記録済みのチームに作る。
 *       ユーザーは users で作った staleadmin。作った行の ID は記録の staleAdminRoleIds に残す（後始末は記録したユーザーのロールとして消える）。
 *
 * 接続先: E2E_DB_HOST（既定 127.0.0.1）/ E2E_DB_PORT（3306）/ E2E_DB_USER / E2E_DB_PASSWORD / E2E_DB_NAME（mannschaft）。
 * 記録ファイルの場所は --record <path> で変えられる（scratchpad など数日で消える場所には置かない）。
 * 冪等: 同じ実行 ID で再実行しても行を重複させない（既存の行は記録済みの ID をそのまま使う）。
 */

const crypto = require("crypto");
const fs = require("fs");
const os = require("os");
const path = require("path");

const ROLES = ["admin", "member", "supporter", "guest", "outsider", "otheradmin", "staleadmin", "deputy", "admin2", "supporter2"];
/** 後始末で残すと決まっている既存のテストユーザー（触れない。2026-11-21 マスター裁定）。 */
const PROTECTED_USER_IDS = new Set([991783, 991784]);
// ローカル開発環境の F18 暗号鍵（seed-f087-visibility-e2e.js と同じ開発用の値。本番鍵ではない）
const F18_KEY_BYTES = Buffer.from(
  process.env.E2E_F18_ENCRYPTION_KEY_BASE64 ?? "pE8ozQmki8gdQ1nCFC86zcK1SSNJuVRLd7uhdpO4ihc=", "base64");

function parseArgs(argv) {
  const [command, ...rest] = argv;
  const opts = {};
  for (let i = 0; i < rest.length; i++) {
    if (!rest[i].startsWith("--")) throw new Error("不明な引数: " + rest[i]);
    opts[rest[i].slice(2)] = rest[i + 1];
    i++;
  }
  return { command, opts };
}

function requireRunId(opts) {
  const runId = opts["run-id"];
  if (!runId || !/^[a-z0-9]{4,32}$/.test(runId)) {
    throw new Error("--run-id は英小文字・数字 4〜32 文字で指定する（例: 2612121530）");
  }
  return runId;
}

function recordPath(opts, runId) {
  return opts.record ?? path.join(os.homedir(), ".mannschaft-e2e", "cmp0159-" + runId + ".json");
}

function loadRecord(file, runId) {
  if (!fs.existsSync(file)) {
    return { runId, createdAt: new Date().toISOString(), users: {}, teams: {}, membershipIds: [], userRoleIds: [] };
  }
  const record = JSON.parse(fs.readFileSync(file, "utf8"));
  if (record.runId !== runId) throw new Error("記録ファイルの実行 ID が違う: " + record.runId + " != " + runId);
  return record;
}

function saveRecord(file, record) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, JSON.stringify(record, null, 2) + "\n", "utf8");
}

/** 記録を書き、読み戻して同じ内容であることを確かめる（保存できなければ例外。DB のコミットより前に呼ぶ）。 */
function saveRecordVerified(file, record) {
  saveRecord(file, record);
  const saved = JSON.parse(fs.readFileSync(file, "utf8"));
  if (JSON.stringify(saved) !== JSON.stringify(record)) {
    throw new Error("記録ファイルを確かに保存できなかった（読み戻した内容が違う）: " + file);
  }
}

function emailOf(role, runId) {
  return "e2e-0159-" + role + "-" + runId + "@test.mannschaft.local";
}

function encryptForTest(plain) {
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv("aes-256-gcm", F18_KEY_BYTES, iv);
  const enc = Buffer.concat([cipher.update(plain, "utf8"), cipher.final()]);
  return Buffer.concat([iv, enc, cipher.getAuthTag()]).toString("base64");
}

async function connect() {
  const mysql = require("mysql2/promise");
  return mysql.createConnection({
    host: process.env.E2E_DB_HOST ?? "127.0.0.1",
    port: Number(process.env.E2E_DB_PORT ?? 3306),
    user: process.env.E2E_DB_USER ?? "mannschaft",
    password: process.env.E2E_DB_PASSWORD ?? "mannschaft",
    database: process.env.E2E_DB_NAME ?? "mannschaft",
    charset: "utf8mb4",
  });
}

async function seedUsers(conn, runId, record) {
  const { emailLookupForTest } = require("./e2e-email-lookup");
  const bcrypt = require("bcryptjs");
  const password = bcrypt.hashSync(process.env.E2E_PASSWORD ?? "TestPass2026!", 8).replace("$2b$", "$2a$");
  for (const role of ROLES) {
    const email = emailOf(role, runId);
    const lookup = await emailLookupForTest(conn, email);
    const [found] = await conn.execute("SELECT id FROM users WHERE email_lookup = ?", [lookup]);
    let id;
    if (found.length > 0) {
      id = Number(found[0].id);
      if (record.users[role] !== id) {
        // 記録に無い同名の行は、このスクリプトが作ったと確かめられないので使わない（後始末の対象にもしない）
        throw new Error("記録に無い既存ユーザーがある（作成元不明のため中断）: " + "id=" + id);
      }
    } else {
      const [res] = await conn.execute(
        "INSERT INTO users (email_ciphertext, email_lookup, password_hash, last_name, first_name, display_name, is_searchable, "
          + "encryption_key_version, locale, timezone, status, reporting_restricted, created_at, updated_at) "
          + "VALUES (?, ?, ?, ?, ?, ?, 0, 1, 'ja', 'Asia/Tokyo', 'ACTIVE', 0, UTC_TIMESTAMP(), UTC_TIMESTAMP())",
        [encryptForTest(email), lookup, password, encryptForTest("E2E0159"), encryptForTest(role), "E2E0159 " + role + " " + runId]);
      id = Number(res.insertId);
    }
    if (PROTECTED_USER_IDS.has(id)) throw new Error("保護対象のテストユーザー ID に当たった: " + id);
    record.users[role] = id;
  }
}

async function registerTeam(conn, runId, slug, record) {
  if (!slug || !slug.startsWith("e2e-0159-" + runId)) {
    throw new Error("--slug は e2e-0159-" + runId + " で始まる使い捨てチームに限る: " + slug);
  }
  const [rows] = await conn.execute("SELECT id, visibility FROM teams WHERE slug = ? AND deleted_at IS NULL", [slug]);
  if (rows.length !== 1) throw new Error("チームが見つからない（UI / API で先に作る）: " + slug);
  record.teams[slug] = Number(rows[0].id);
  return rows[0];
}

async function roleId(conn, name) {
  const [rows] = await conn.execute("SELECT id FROM roles WHERE name = ?", [name]);
  if (rows.length !== 1) throw new Error("roles に " + name + " が無い");
  return Number(rows[0].id);
}

async function seedFixture(conn, runId, slug, record) {
  const teamId = record.teams[slug];
  if (!teamId) throw new Error("先に register-team で記録する: " + slug);
  const [[team]] = await conn.execute("SELECT slug, visibility FROM teams WHERE id = ?", [teamId]);
  if (team.slug !== slug) throw new Error("記録したチーム ID の slug が変わっている: " + team.slug);
  if (team.visibility !== "MEMBERS_AND_ABOVE") {
    throw new Error("フィクスチャは非公開チーム（MEMBERS_AND_ABOVE）にだけ入れる: " + team.visibility);
  }
  const supporterId = record.users.supporter;
  const guestId = record.users.guest;
  if (!supporterId || !guestId) throw new Error("先に users を実行する");

  const [memberships] = await conn.execute(
    "SELECT id FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' AND scope_id = ? AND left_at IS NULL",
    [supporterId, teamId]);
  if (memberships.length === 0) {
    const [res] = await conn.execute(
      "INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, created_at, updated_at) "
        + "VALUES (?, 'TEAM', ?, 'SUPPORTER', UTC_TIMESTAMP(), UTC_TIMESTAMP(), UTC_TIMESTAMP())",
      [supporterId, teamId]);
    record.membershipIds.push(Number(res.insertId));
  } else if (!memberships.every((m) => record.membershipIds.includes(Number(m.id)))) {
    throw new Error("記録に無いサポーターの在籍がある（作成元不明のため中断）");
  }

  const guestRoleId = await roleId(conn, "GUEST");
  const [roles] = await conn.execute(
    "SELECT id FROM user_roles WHERE user_id = ? AND role_id = ? AND team_id = ?", [guestId, guestRoleId, teamId]);
  if (roles.length === 0) {
    const [res] = await conn.execute(
      "INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, updated_at) "
        + "VALUES (?, ?, ?, NULL, UTC_TIMESTAMP(), UTC_TIMESTAMP())",
      [guestId, guestRoleId, teamId]);
    record.userRoleIds.push(Number(res.insertId));
  } else if (!roles.every((r) => record.userRoleIds.includes(Number(r.id)))) {
    throw new Error("記録に無いゲストのロールがある（作成元不明のため中断）");
  }
}

async function seedStaleAdmin(conn, runId, slug, record) {
  const teamId = record.teams[slug];
  if (!teamId) throw new Error("先に register-team で記録する: " + slug);
  const [[team]] = await conn.execute("SELECT slug FROM teams WHERE id = ?", [teamId]);
  if (team.slug !== slug) throw new Error("記録したチーム ID の slug が変わっている: " + team.slug);
  const userId = record.users.staleadmin;
  if (!userId) throw new Error("先に users を実行する");
  const [memberships] = await conn.execute(
    "SELECT id FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' AND scope_id = ? AND left_at IS NULL", [userId, teamId]);
  if (memberships.length > 0) throw new Error("元管理者に在籍がある（ロールだけ残った状態にならない）");
  record.staleAdminRoleIds = record.staleAdminRoleIds ?? [];
  const adminRoleId = await roleId(conn, "ADMIN");
  const [roles] = await conn.execute(
    "SELECT id FROM user_roles WHERE user_id = ? AND role_id = ? AND team_id = ?", [userId, adminRoleId, teamId]);
  if (roles.length === 0) {
    const [res] = await conn.execute(
      "INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, updated_at) "
        + "VALUES (?, ?, ?, NULL, UTC_TIMESTAMP(), UTC_TIMESTAMP())",
      [userId, adminRoleId, teamId]);
    record.staleAdminRoleIds.push(Number(res.insertId));
  } else if (!roles.every((r) => record.staleAdminRoleIds.includes(Number(r.id)))) {
    throw new Error("記録に無い元管理者のロールがある（作成元不明のため中断）");
  }
}

async function seedGuest(conn, slug, record) {
  const teamId = record.teams[slug];
  if (!teamId) throw new Error("先に register-team で記録する: " + slug);
  const [[team]] = await conn.execute("SELECT slug FROM teams WHERE id = ?", [teamId]);
  if (team.slug !== slug) throw new Error("記録したチーム ID の slug が変わっている: " + team.slug);
  const guestId = record.users.guest;
  if (!guestId) throw new Error("先に users を実行する");
  record.guestRoleIds = record.guestRoleIds ?? [];
  const guestRoleId = await roleId(conn, "GUEST");
  const [roles] = await conn.execute(
    "SELECT id FROM user_roles WHERE user_id = ? AND role_id = ? AND team_id = ?", [guestId, guestRoleId, teamId]);
  if (roles.length === 0) {
    const [res] = await conn.execute(
      "INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, updated_at) "
        + "VALUES (?, ?, ?, NULL, UTC_TIMESTAMP(), UTC_TIMESTAMP())",
      [guestId, guestRoleId, teamId]);
    record.guestRoleIds.push(Number(res.insertId));
  } else if (!roles.every((r) => record.guestRoleIds.includes(Number(r.id)))) {
    throw new Error("記録に無いゲストのロールがある（作成元不明のため中断）");
  }
}

/**
 * サブコマンドを 1 トランザクションで実行する。作った行の ID を記録ファイルへ書いて確かに保存できたことを確かめてから
 * コミットする（記録に無い行を DB に残さない）。保存に失敗したら DB をロールバックし、記録も元の内容へ戻す（CMP-261124-0159 PR-Z）。
 */
async function run(command, opts, conn, file, record) {
  const before = JSON.stringify(record);
  try {
    await conn.beginTransaction();
    await require("./e2e-email-lookup").verifyEmailLookupState(conn);
    if (command === "users") await seedUsers(conn, opts["run-id"], record);
    if (command === "register-team") await registerTeam(conn, opts["run-id"], opts.slug, record);
    if (command === "fixture") await seedFixture(conn, opts["run-id"], opts.slug, record);
    if (command === "stale-admin") await seedStaleAdmin(conn, opts["run-id"], opts.slug, record);
    if (command === "guest") await seedGuest(conn, opts.slug, record);
    saveRecordVerified(file, record);
    await conn.commit();
  } catch (e) {
    await conn.rollback();
    // 記録は書けていても DB は巻き戻したので、書く前の内容へ戻す（戻せなければそのまま失敗を伝える）
    try {
      if (fs.existsSync(file)) fs.writeFileSync(file, JSON.stringify(JSON.parse(before), null, 2) + "\n", "utf8");
    } catch (restoreError) {
      e.message += "（記録ファイルの復元にも失敗: " + restoreError.message + "）";
    }
    throw e;
  }
}

async function main() {
  const { command, opts } = parseArgs(process.argv.slice(2));
  if (!["users", "register-team", "fixture", "stale-admin", "guest"].includes(command)) {
    throw new Error("サブコマンドは users / register-team / fixture / stale-admin / guest のどれか");
  }
  const runId = requireRunId(opts);
  const file = recordPath(opts, runId);
  const record = loadRecord(file, runId);
  const conn = await connect();
  try {
    await run(command, opts, conn, file, record);
  } finally {
    await conn.end();
  }
  console.log("記録ファイル: " + file);
  console.log(JSON.stringify(record, null, 2));
}

module.exports = { run, saveRecordVerified };

if (require.main === module) {
  main().catch((e) => {
    console.error("失敗: " + e.message);
    process.exit(1);
  });
}
