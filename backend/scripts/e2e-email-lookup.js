// 合成 fixture 専用。アプリと同じ専用照合鍵・DB 状態であることを確認する。
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');

function configuredKey() {
  let encoded = process.env.MANNSCHAFT_USER_EMAIL_LOOKUP_KEY;
  let keyId = process.env.MANNSCHAFT_USER_EMAIL_LOOKUP_KEY_ID;
  if (!encoded && !keyId && process.env.MANNSCHAFT_E2E_CI_PROFILE === 'true') {
    const config = fs.readFileSync(path.join(__dirname, '../src/main/resources/application-ci.yml'), 'utf8');
    encoded = config.match(/^\s+lookup-key:\s*([^\s#]+)\s*$/m)?.[1];
    keyId = config.match(/^\s+lookup-key-id:\s*([^\s#]+)\s*$/m)?.[1];
  }
  if (!encoded || !keyId || !/^[A-Za-z0-9+/]+={0,2}$/.test(encoded)) {
    throw new Error('E2Eメール照合鍵の設定が不完全です');
  }
  const bytes = Buffer.from(encoded, 'base64');
  if (bytes.length < 32 || bytes.toString('base64').replace(/=+$/, '') !== encoded.replace(/=+$/, '')) {
    throw new Error('E2Eメール照合鍵の設定が不正です');
  }
  return { bytes, keyId };
}

async function verifyEmailLookupState(conn) {
  const configured = configuredKey();
  const [states] = await conn.execute(
    'SELECT active_slot, migration_state, active_key_id, lookup_key_check, pending_key_id, pending_key_check ' +
      'FROM user_email_key_metadata WHERE singleton_key = 1'
  );
  return verifyEmailLookupRows(states, configured);
}

function verifyEmailLookupRows(states, { bytes, keyId } = configuredKey()) {
  const expected = crypto.createHmac('sha256', bytes).update('users.email.lookup-key-check:v1', 'utf8').digest('hex');
  if (states.length !== 1 || states[0].active_slot !== 'A' || states[0].migration_state !== 'SINGLE' ||
      states[0].active_key_id !== keyId || states[0].lookup_key_check !== expected ||
      states[0].pending_key_id !== null || states[0].pending_key_check !== null) {
    throw new Error('E2Eメール照合鍵またはDB状態が一致しません');
  }
  return bytes;
}

async function emailLookupForTest(conn, email) {
  const bytes = await verifyEmailLookupState(conn);
  const [[row]] = await conn.execute(
    'SELECT WEIGHT_STRING(CONVERT(? USING utf8mb4) COLLATE utf8mb4_0900_ai_ci) AS weight', [email]
  );
  return emailLookupFromWeight(bytes, row.weight);
}

function emailLookupFromWeight(bytes, weight) {
  if (!Buffer.isBuffer(weight)) throw new Error('E2Eメール照合重みを取得できません');
  return crypto.createHmac('sha256', bytes)
    .update('users.email:v1:' + weight.toString('base64'), 'utf8').digest('hex');
}

module.exports = { emailLookupForTest, verifyEmailLookupState, verifyEmailLookupRows, emailLookupFromWeight };
