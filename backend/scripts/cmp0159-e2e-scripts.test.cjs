/**
 * CMP-261124-0159 PR-Z: 実機 E2E の seed と後始末の安全性の試験（DB は偽物。node --test で実行）。
 *
 *   node --test backend/scripts/cmp0159-e2e-scripts.test.cjs
 *
 * - 後始末: 別の DB に古い記録を使っても、照合（メール・slug が記録どおり）に通らなかったものは何も消さない。フィクスチャの行は、
 *   記録の ID に加えて照合済みのユーザー・チーム・種類（サポーターの在籍・GUEST のロール）と一致するものだけを消す。
 * - seed: 記録ファイルを DB のコミットより前に書いて保存を確かめる。保存できなければ DB をロールバックする。
 */
const test = require("node:test");
const crypto = require("node:crypto");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { cleanup } = require("./cleanup-cmp0159-e2e.js");
const { run } = require("./seed-cmp0159-e2e.js");

const F18_KEY_BYTES = Buffer.from(
  process.env.E2E_F18_ENCRYPTION_KEY_BASE64 ?? "pE8ozQmki8gdQ1nCFC86zcK1SSNJuVRLd7uhdpO4ihc=", "base64");
function encryptFixture(value) {
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv("aes-256-gcm", F18_KEY_BYTES, iv);
  const body = Buffer.concat([cipher.update(value, "utf8"), cipher.final()]);
  return Buffer.concat([iv, body, cipher.getAuthTag()]).toString("base64");
}

const RUN = "2612160001";
const LOOKUP_KEY = Buffer.alloc(32, 7);
process.env.MANNSCHAFT_USER_EMAIL_LOOKUP_KEY = LOOKUP_KEY.toString("base64");
process.env.MANNSCHAFT_USER_EMAIL_LOOKUP_KEY_ID = "cmp0159-test";
const LOOKUP_CHECK = crypto.createHmac("sha256", LOOKUP_KEY)
  .update("users.email.lookup-key-check:v1").digest("hex");

/** users / teams の行だけを持つ偽の接続。実行した SQL とトランザクションの操作を記録する。 */
function fakeConn({ users = {}, teams = {}, invalidEmailState = false } = {}) {
  const log = { sql: [], begin: 0, commit: 0, rollback: 0 };
  return {
    log,
    async beginTransaction() { log.begin++; },
    async commit() { log.commit++; },
    async rollback() { log.rollback++; },
    async execute(sql, params) {
      log.sql.push({ sql, params });
      if (sql.startsWith("SELECT active_slot")) return [[{ active_slot: "A", migration_state: "SINGLE",
        active_key_id: invalidEmailState ? "other" : "cmp0159-test", lookup_key_check: LOOKUP_CHECK,
        pending_key_id: null, pending_key_check: null }]];
      if (sql.startsWith("SELECT email_ciphertext FROM users")) return [users[params[0]] ? [{ email_ciphertext: encryptFixture(users[params[0]]) }] : []];
      if (sql.startsWith("SELECT slug FROM teams")) return [teams[params[0]] ? [{ slug: teams[params[0]] }] : []];
      if (sql.startsWith("SELECT id, visibility FROM teams")) {
        const id = Object.keys(teams).find((k) => teams[k] === params[0]);
        return [id ? [{ id: Number(id), visibility: "MEMBERS_AND_ABOVE" }] : []];
      }
      if (sql.startsWith("SELECT COUNT(*)")) return [[{ n: 0 }]];
      return [{ affectedRows: 1, insertId: 1 }];
    },
  };
}

const mutations = (log) => log.sql.filter((s) => /^(DELETE|UPDATE|INSERT)/.test(s.sql));

function record() {
  return {
    runId: RUN,
    users: { supporter: 101, guest: 102 },
    teams: { ["e2e-0159-" + RUN + "-private"]: 201 },
    membershipIds: [301],
    userRoleIds: [401],
  };
}

test("seed: DBのメール鍵状態が異なる場合は書込み前に巻き戻す", async () => {
  const conn = fakeConn({ invalidEmailState: true });
  const file = path.join(os.tmpdir(), "unused-cmp0159-" + process.pid);
  await assert.rejects(() => run("register-team", { "run-id": RUN, slug: "synthetic" }, conn, file, record()),
    /一致しません/);
  assert.equal(mutations(conn.log).length, 0);
  assert.equal(conn.log.commit, 0);
  assert.equal(conn.log.rollback, 1);
});

test("後始末: DBのメール鍵状態が異なる場合は削除せず巻き戻す", async () => {
  const conn = fakeConn({ invalidEmailState: true });
  await assert.rejects(() => cleanup(conn, record()), /一致しません/);
  assert.equal(mutations(conn.log).length, 0);
  assert.equal(conn.log.commit, 0);
  assert.equal(conn.log.rollback, 1);
});

test("後始末: 別の DB に古い記録を使う（同じ ID のユーザーのメールが違う）と、何も消さずに巻き戻す", async () => {
  const conn = fakeConn({ users: { 101: "real.person@example.com", 102: "e2e-0159-guest-" + RUN + "@test.mannschaft.local" },
    teams: { 201: "e2e-0159-" + RUN + "-private" } });
  await assert.rejects(() => cleanup(conn, record()), /所有確認に失敗/);
  assert.equal(mutations(conn.log).length, 0);
  assert.equal(conn.log.commit, 0);
  assert.equal(conn.log.rollback, 1);
});

test("後始末: 同じ ID のチームの slug が記録と違う DB では、何も消さずに巻き戻す", async () => {
  const conn = fakeConn({ users: { 101: "e2e-0159-supporter-" + RUN + "@test.mannschaft.local" }, teams: { 201: "real-team" } });
  await assert.rejects(() => cleanup(conn, record()), /slug が記録と違う/);
  assert.equal(mutations(conn.log).length, 0);
  assert.equal(conn.log.commit, 0);
});

test("後始末: 記録の行が DB に無い（別の DB）なら、フィクスチャの在籍・ロールを ID だけで消さない", async () => {
  const conn = fakeConn();
  await cleanup(conn, record());
  assert.equal(mutations(conn.log).length, 0);
});

test("後始末: フィクスチャの在籍・ロールは、照合済みのユーザー・チーム・種類と一致するものだけを消す", async () => {
  const conn = fakeConn({
    users: { 101: "e2e-0159-supporter-" + RUN + "@test.mannschaft.local", 102: "e2e-0159-guest-" + RUN + "@test.mannschaft.local" },
    teams: { 201: "e2e-0159-" + RUN + "-private" },
  });
  await cleanup(conn, record());
  const m = conn.log.sql.find((s) => s.sql.startsWith("DELETE FROM memberships WHERE id IN"));
  assert.ok(m, "フィクスチャの在籍の削除がある");
  assert.match(m.sql, /AND user_id IN \(\?, \?\) AND scope_type = 'TEAM' AND scope_id IN \(\?\) AND role_kind = 'SUPPORTER'/);
  assert.deepEqual(m.params, [301, 101, 102, 201]);
  const r = conn.log.sql.find((s) => s.sql.startsWith("DELETE FROM user_roles WHERE id IN"));
  assert.ok(r, "フィクスチャのロールの削除がある");
  assert.match(r.sql, /AND user_id IN \(\?, \?\) AND team_id IN \(\?\) AND role_id IN \(SELECT r\.id FROM roles r WHERE r\.name = 'GUEST'\)/);
  assert.deepEqual(r.params, [401, 101, 102, 201]);
  assert.equal(conn.log.commit, 1);
});

test("seed: 記録ファイルを保存できないときは DB をロールバックしてコミットしない", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "cmp0159-"));
  const file = path.join(dir, "as-dir");
  fs.mkdirSync(file); // ディレクトリを記録ファイルの場所にして書き込みを失敗させる
  const conn = fakeConn({ teams: { 201: "e2e-0159-" + RUN + "-private" } });
  const rec = { runId: RUN, createdAt: "x", users: {}, teams: {}, membershipIds: [], userRoleIds: [] };
  await assert.rejects(() => run("register-team", { "run-id": RUN, slug: "e2e-0159-" + RUN + "-private" }, conn, file, rec));
  assert.equal(conn.log.commit, 0);
  assert.equal(conn.log.rollback, 1);
});

test("seed: 記録ファイルを書いて読み戻せたあとにだけコミットする", async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "cmp0159-"));
  const file = path.join(dir, "record.json");
  const conn = fakeConn({ teams: { 201: "e2e-0159-" + RUN + "-private" } });
  const commit = conn.commit;
  conn.commit = async () => {
    assert.ok(fs.existsSync(file), "コミットの時点で記録ファイルが保存済み");
    assert.equal(JSON.parse(fs.readFileSync(file, "utf8")).teams["e2e-0159-" + RUN + "-private"], 201);
    await commit();
  };
  const rec = { runId: RUN, createdAt: "x", users: {}, teams: {}, membershipIds: [], userRoleIds: [] };
  await run("register-team", { "run-id": RUN, slug: "e2e-0159-" + RUN + "-private" }, conn, file, rec);
  assert.equal(conn.log.commit, 1);
});


test("後始末: 不正な認証タグは削除せず巻き戻す", async () => {
  const conn = fakeConn();
  const execute = conn.execute;
  conn.execute = async (sql, params) => {
    if (sql.startsWith("SELECT email_ciphertext FROM users")) {
      const bytes = Buffer.from(encryptFixture("e2e-0159-supporter-" + RUN + "@test.mannschaft.local"), "base64");
      bytes[bytes.length - 1] ^= 1;
      return [[{ email_ciphertext: bytes.toString("base64") }]];
    }
    return execute(sql, params);
  };
  await assert.rejects(() => cleanup(conn, record()), /所有確認に失敗/);
  assert.equal(mutations(conn.log).length, 0);
  assert.equal(conn.log.rollback, 1);
  assert.equal(conn.log.commit, 0);
});
