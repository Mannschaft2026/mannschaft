const test = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const { emailLookupForTest } = require('./e2e-email-lookup');

const key = Buffer.alloc(32, 7);
const keyCheck = crypto.createHmac('sha256', key).update('users.email.lookup-key-check:v1').digest('hex');
const original = {
  key: process.env.MANNSCHAFT_USER_EMAIL_LOOKUP_KEY,
  id: process.env.MANNSCHAFT_USER_EMAIL_LOOKUP_KEY_ID,
  ci: process.env.MANNSCHAFT_E2E_CI_PROFILE,
};
function restore(name, value) { if (value === undefined) delete process.env[name]; else process.env[name] = value; }
test.after(() => {
  restore('MANNSCHAFT_USER_EMAIL_LOOKUP_KEY', original.key);
  restore('MANNSCHAFT_USER_EMAIL_LOOKUP_KEY_ID', original.id);
  restore('MANNSCHAFT_E2E_CI_PROFILE', original.ci);
});
function connection(overrides = {}) {
  const calls = [];
  const state = { active_slot: 'A', migration_state: 'SINGLE', active_key_id: 'test-v1',
    lookup_key_check: keyCheck, pending_key_id: null, pending_key_check: null, ...overrides };
  return { calls, async execute(sql) {
    calls.push(sql);
    if (sql.startsWith('SELECT active_slot')) return [[state]];
    if (sql.startsWith('SELECT WEIGHT_STRING')) return [[{ weight: Buffer.from([1, 2, 3]) }]];
    throw new Error('unexpected SQL');
  } };
}

test('明示鍵とDB状態が一致した場合だけ照合値を作る', async () => {
  process.env.MANNSCHAFT_USER_EMAIL_LOOKUP_KEY = key.toString('base64');
  process.env.MANNSCHAFT_USER_EMAIL_LOOKUP_KEY_ID = 'test-v1';
  delete process.env.MANNSCHAFT_E2E_CI_PROFILE;
  const conn = connection();
  const result = await emailLookupForTest(conn, 'synthetic@example.test');
  const expected = crypto.createHmac('sha256', key).update('users.email:v1:AQID').digest('hex');
  assert.equal(result, expected);
  assert.equal(conn.calls.length, 2);
});

test('鍵ID・確認値・状態の不一致は重み取得や書込み前に停止する', async () => {
  process.env.MANNSCHAFT_USER_EMAIL_LOOKUP_KEY = key.toString('base64');
  process.env.MANNSCHAFT_USER_EMAIL_LOOKUP_KEY_ID = 'test-v1';
  for (const mismatch of [{ active_key_id: 'wrong' }, { lookup_key_check: '0'.repeat(64) },
    { migration_state: 'DUAL' }, { active_slot: 'B' }, { pending_key_id: 'v2' }]) {
    const conn = connection(mismatch);
    await assert.rejects(() => emailLookupForTest(conn, 'synthetic@example.test'), /一致しません/);
    assert.equal(conn.calls.length, 1);
    assert.ok(conn.calls.every((sql) => sql.startsWith('SELECT ')));
  }
});

test('専用鍵が不完全なら暗黙にCI鍵を使わずDBを触らない', async () => {
  delete process.env.MANNSCHAFT_E2E_CI_PROFILE;
  delete process.env.MANNSCHAFT_USER_EMAIL_LOOKUP_KEY;
  process.env.MANNSCHAFT_USER_EMAIL_LOOKUP_KEY_ID = 'test-v1';
  const conn = connection();
  await assert.rejects(() => emailLookupForTest(conn, 'synthetic@example.test'), /設定が不完全/);
  assert.deepEqual(conn.calls, []);
});
