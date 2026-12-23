/**
 * CMP-261124-0159 実機 E2E の後始末（F00 §20.9「実機 E2E の前提データ」(c)）。
 *
 * seed-cmp0159-e2e.js が書いた記録ファイルにある ID だけを対象にする（テスト作成データの削除はマスター事前許可済み）。
 * 既存の利用者データ・作成元不明のデータは消さない。テストユーザー 991783 / 991784 には触れない。
 *
 *   node backend/scripts/cleanup-cmp0159-e2e.js --run-id 2612121530 [--record <path>] [--dry-run]
 *
 * 処理（1 トランザクション。途中で失敗したら全て巻き戻して終了コード 1）:
 *   1. 記録の検証: ユーザーはメールが e2e-0159-<役割>-<実行ID>@test.mannschaft.local のまま、チームは slug が
 *      e2e-0159-<実行ID> で始まるままであること（違えば作成元を確かめられないので中断）。
 *   2. 記録したチームの残骸を削除: 招待トークンの承諾記録・招待トークン・サポーター申請・共有ファイルリンク・サイネージのトークン。
 *   3. 記録したユーザーの通知・在籍・ロール、記録したフィクスチャの行を削除し、記録したユーザーを削除する。
 *   4. 記録したチームを論理削除する（deleted_at）。
 */

const fs = require("fs");
const crypto = require("crypto");
const os = require("os");
const path = require("path");

const F18_KEY_BYTES = Buffer.from(
  process.env.E2E_F18_ENCRYPTION_KEY_BASE64 ?? "pE8ozQmki8gdQ1nCFC86zcK1SSNJuVRLd7uhdpO4ihc=", "base64");

function matchesEmail(ciphertext, expected) {
  try {
    if (F18_KEY_BYTES.length !== 32 || typeof ciphertext !== "string" ||
        !/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/.test(ciphertext)) return false;
    const bytes = Buffer.from(ciphertext, "base64");
    if (bytes.length <= 28 || bytes.toString("base64") !== ciphertext) return false;
    const decipher = crypto.createDecipheriv("aes-256-gcm", F18_KEY_BYTES, bytes.subarray(0, 12));
    decipher.setAuthTag(bytes.subarray(-16));
    const plain = Buffer.concat([decipher.update(bytes.subarray(12, -16)), decipher.final()]);
    return plain.equals(Buffer.from(expected, "utf8"));
  } catch (_) { return false; }
}

const PROTECTED_USER_IDS = new Set([991783, 991784]);

function parseArgs(argv) {
  const opts = { "dry-run": false };
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--dry-run") {
      opts["dry-run"] = true;
      continue;
    }
    if (!argv[i].startsWith("--")) throw new Error("不明な引数: " + argv[i]);
    opts[argv[i].slice(2)] = argv[i + 1];
    i++;
  }
  return opts;
}

function placeholders(ids) {
  return ids.map(() => "?").join(", ");
}

async function verifyRecord(conn, record) {
  const runId = record.runId;
  const userIds = [];
  for (const [role, id] of Object.entries(record.users)) {
    if (PROTECTED_USER_IDS.has(id)) throw new Error("保護対象のテストユーザー ID が記録にある: " + id);
    const [rows] = await conn.execute("SELECT email_ciphertext FROM users WHERE id = ?", [id]);
    if (rows.length === 0) continue; // 既に消えている
    const expected = "e2e-0159-" + role + "-" + runId + "@test.mannschaft.local";
    if (!matchesEmail(rows[0].email_ciphertext, expected)) throw new Error("ユーザーの所有確認に失敗");
    userIds.push(id);
  }
  const teamIds = [];
  for (const [slug, id] of Object.entries(record.teams)) {
    if (!slug.startsWith("e2e-0159-" + runId)) throw new Error("使い捨てチームではない slug が記録にある: " + slug);
    const [rows] = await conn.execute("SELECT slug FROM teams WHERE id = ?", [id]);
    if (rows.length === 0) continue;
    if (rows[0].slug !== slug) throw new Error("チーム " + id + " の slug が記録と違う（作成元不明）: " + rows[0].slug);
    teamIds.push(id);
  }
  return { userIds, teamIds };
}

async function run(conn, sql, params, dryRun, label, report) {
  if (dryRun) {
    const countSql = sql.replace(/^DELETE (\w+ )?FROM/, "SELECT COUNT(*) AS n FROM").replace(/^UPDATE (\w+) SET .* WHERE/, "SELECT COUNT(*) AS n FROM $1 WHERE");
    const [[row]] = await conn.execute(countSql, params);
    report[label] = Number(row.n);
    return;
  }
  const [res] = await conn.execute(sql, params);
  report[label] = res.affectedRows;
}

/**
 * 記録ファイルにある、作成元を確かめられた行だけを消す（1 トランザクション。途中で失敗したら全て巻き戻す）。
 * 削除の条件には、照合を通った（メール・slug が記録どおりの）ユーザー ID・チーム ID と、フィクスチャの種類（サポーターの在籍・
 * GUEST のロール）を必ず含める。別の DB に古い記録を使っても、照合に通らなかったものは何も消さない（CMP-261124-0159 PR-Z）。
 *
 * @param conn   mysql2/promise の接続（試験では同じ形の偽物）
 * @param record seed-cmp0159-e2e.js が書いた記録
 * @param opts   { dryRun }
 * @returns 表ごとの件数
 */
async function cleanup(conn, record, { dryRun = false } = {}) {
  const report = {};
  try {
    await conn.beginTransaction();
    await require("./e2e-email-lookup").verifyEmailLookupState(conn);
    const { userIds, teamIds } = await verifyRecord(conn, record);
    if (teamIds.length > 0) {
      const t = placeholders(teamIds);
      await run(conn, "DELETE FROM invite_token_claims WHERE token_id IN (SELECT id FROM invite_tokens WHERE team_id IN (" + t + "))",
        teamIds, dryRun, "invite_token_claims", report);
      await run(conn, "DELETE FROM invite_tokens WHERE team_id IN (" + t + ")", teamIds, dryRun, "invite_tokens", report);
      await run(conn, "DELETE FROM supporter_applications WHERE scope_type = 'TEAM' AND scope_id IN (" + t + ")",
        teamIds, dryRun, "supporter_applications", report);
      await run(conn, "DELETE FROM shared_file_links WHERE file_id IN (SELECT f.id FROM shared_files f "
        + "JOIN shared_folders d ON d.id = f.folder_id WHERE d.team_id IN (" + t + "))", teamIds, dryRun,
        "shared_file_links", report);
      await run(conn, "DELETE FROM signage_access_tokens WHERE screen_id IN (SELECT id FROM signage_screens "
        + "WHERE scope_type = 'TEAM' AND scope_id IN (" + t + "))", teamIds, dryRun, "signage_access_tokens", report);
    }
    const fixtureMemberships = record.membershipIds ?? [];
    const fixtureRoles = record.userRoleIds ?? [];
    // フィクスチャの行は、記録の ID に加えて「照合済みのユーザー・照合済みのチーム・フィクスチャの種類」と一致するものだけ
    if (fixtureMemberships.length > 0 && userIds.length > 0 && teamIds.length > 0) {
      await run(conn, "DELETE FROM memberships WHERE id IN (" + placeholders(fixtureMemberships) + ")"
          + " AND user_id IN (" + placeholders(userIds) + ") AND scope_type = 'TEAM' AND scope_id IN (" + placeholders(teamIds) + ")"
          + " AND role_kind = 'SUPPORTER'",
        [...fixtureMemberships, ...userIds, ...teamIds], dryRun, "fixture_memberships", report);
    }
    if (fixtureRoles.length > 0 && userIds.length > 0 && teamIds.length > 0) {
      await run(conn, "DELETE FROM user_roles WHERE id IN (" + placeholders(fixtureRoles) + ")"
          + " AND user_id IN (" + placeholders(userIds) + ") AND team_id IN (" + placeholders(teamIds) + ")"
          + " AND role_id IN (SELECT r.id FROM roles r WHERE r.name = 'GUEST')",
        [...fixtureRoles, ...userIds, ...teamIds], dryRun, "fixture_user_roles", report);
    }
    if (userIds.length > 0) {
      const u = placeholders(userIds);
      await run(conn, "DELETE FROM notifications WHERE user_id IN (" + u + ")", userIds, dryRun, "notifications", report);
      await run(conn, "DELETE FROM memberships WHERE user_id IN (" + u + ")", userIds, dryRun, "memberships", report);
      await run(conn, "DELETE FROM user_roles WHERE user_id IN (" + u + ")", userIds, dryRun, "user_roles", report);
    }
    if (teamIds.length > 0) {
      await run(conn, "UPDATE teams SET deleted_at = UTC_TIMESTAMP() WHERE id IN (" + placeholders(teamIds)
        + ") AND deleted_at IS NULL", teamIds, dryRun, "teams_soft_deleted", report);
    }
    if (userIds.length > 0) {
      // 使い捨てチームの論理削除の後に消す（チームの作成者・付与者として参照されている行は上で消すか、論理削除のまま残る）
      await run(conn, "DELETE FROM users WHERE id IN (" + placeholders(userIds) + ")", userIds, dryRun, "users", report);
    }
    if (dryRun) {
      await conn.rollback();
    } else {
      await conn.commit();
    }
  } catch (e) {
    await conn.rollback();
    throw e;
  }
  return report;
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  const runId = opts["run-id"];
  if (!runId || !/^[a-z0-9]{4,32}$/.test(runId)) throw new Error("--run-id を指定する");
  const file = opts.record ?? path.join(os.homedir(), ".mannschaft-e2e", "cmp0159-" + runId + ".json");
  const record = JSON.parse(fs.readFileSync(file, "utf8"));
  if (record.runId !== runId) throw new Error("記録ファイルの実行 ID が違う: " + record.runId);
  const dryRun = opts["dry-run"];

  const mysql = require("mysql2/promise");
  const conn = await mysql.createConnection({
    host: process.env.E2E_DB_HOST ?? "127.0.0.1",
    port: Number(process.env.E2E_DB_PORT ?? 3306),
    user: process.env.E2E_DB_USER ?? "mannschaft",
    password: process.env.E2E_DB_PASSWORD ?? "mannschaft",
    database: process.env.E2E_DB_NAME ?? "mannschaft",
    charset: "utf8mb4",
  });
  try {
    const report = await cleanup(conn, record, { dryRun });
    console.log((dryRun ? "[dry-run] " : "") + "後始末の件数: " + JSON.stringify(report));
  } finally {
    await conn.end();
  }
}

module.exports = { cleanup, verifyRecord };

if (require.main === module) {
  main().catch((e) => {
    console.error("失敗（全て巻き戻した）: " + e.message);
    process.exit(1);
  });
}
