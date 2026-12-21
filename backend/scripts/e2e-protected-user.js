// 既存の合成シードから、別の暗号化メールを持つ実機試験用ユーザーを作る。
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { verifyEmailLookupRows, emailLookupFromWeight } = require('./e2e-email-lookup');

function encryptionKey() {
  let encoded = process.env.MANNSCHAFT_ENCRYPTION_KEY ?? process.env.E2E_F18_ENCRYPTION_KEY_BASE64;
  if (!encoded && process.env.MANNSCHAFT_E2E_CI_PROFILE === 'true') {
    const config = fs.readFileSync(path.join(__dirname, '../src/main/resources/application-ci.yml'), 'utf8');
    encoded = config.match(/^  encryption:[ ]*\n    key:[ ]*([^\s#]+)/m)?.[1];
  }
  if (!encoded || !/^[A-Za-z0-9+/]{43}=$/.test(encoded)) {
    throw new Error('E2Eメール暗号鍵を試験対象アプリと同じ値で設定してください');
  }
  const key = Buffer.from(encoded, 'base64');
  if (key.length !== 32 || key.toString('base64') !== encoded) throw new Error('E2Eメール暗号鍵が不正です');
  return key;
}

function verifyTemplateEmail(ciphertext, email, key) {
  try {
    if (typeof ciphertext !== 'string') throw new Error();
    const value = Buffer.from(ciphertext, 'base64');
    if (value.length < 28 || value.toString('base64') !== ciphertext) throw new Error();
    const decipher = crypto.createDecipheriv('aes-256-gcm', key, value.subarray(0, 12));
    decipher.setAuthTag(value.subarray(-16));
    const plaintext = Buffer.concat([decipher.update(value.subarray(12, -16)), decipher.final()]);
    if (!plaintext.equals(Buffer.from(email, 'utf8'))) throw new Error();
  } catch {
    throw new Error('合成シード利用者とアプリの暗号鍵を確認できません');
  }
}

function encryptEmail(email, key) {
  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv('aes-256-gcm', key, iv);
  return Buffer.concat([iv, cipher.update(email, 'utf8'), cipher.final(), cipher.getAuthTag()]).toString('base64');
}

/** scalar は単一列、insert は affectedRows と insertId を返す。 */
async function cloneProtectedUser(db, { email, templateEmail, displayName, passwordHash = null, searchable }) {
  if (![email, templateEmail].every(value => /^[a-z0-9-]+@test\.mannschaft\.local$/.test(value))
      || email === templateEmail) {
    throw new Error('実機試験専用の合成利用者を指定してください');
  }

  const metadata = await db.scalar(
    "SELECT CAST(JSON_OBJECT('active_slot', active_slot, 'migration_state', migration_state, "
      + "'active_key_id', active_key_id, 'lookup_key_check', lookup_key_check, "
      + "'pending_key_id', pending_key_id, 'pending_key_check', pending_key_check) AS CHAR) AS fixture_value "
      + 'FROM user_email_key_metadata WHERE singleton_key = 1', []
  );
  if (typeof metadata !== 'string') throw new Error('E2Eメール照合状態がありません');
  const state = JSON.parse(metadata);
  const lookupKey = verifyEmailLookupRows([state]);
  const key = encryptionKey();
  try {
    const lookup = async value => {
      const weight = await db.scalar(
        'SELECT HEX(WEIGHT_STRING(CONVERT(? USING utf8mb4) COLLATE utf8mb4_0900_ai_ci)) AS fixture_value', [value]
      );
      if (typeof weight !== 'string' || !/^(?:[0-9a-f]{2})+$/i.test(weight)) {
        throw new Error('E2Eメール照合重みを取得できません');
      }
      return emailLookupFromWeight(lookupKey, Buffer.from(weight, 'hex'));
    };
    const templateLookup = await lookup(templateEmail);
    const templateCiphertext = await db.scalar(
      'SELECT email_ciphertext AS fixture_value FROM users WHERE email_lookup = ? AND deleted_at IS NULL', [templateLookup]
    );
    verifyTemplateEmail(templateCiphertext, templateEmail, key);
    const result = await db.insert(
      'INSERT INTO users (email_ciphertext, email_lookup, password_hash, last_name, first_name, display_name, '
        + 'is_searchable, encryption_key_version, locale, timezone, status, reporting_restricted, created_at, updated_at) '
        + "SELECT ?, ?, COALESCE(?, template.password_hash), template.last_name, template.first_name, ?, "
        + "?, template.encryption_key_version, 'ja', 'Asia/Tokyo', 'ACTIVE', 0, UTC_TIMESTAMP(), UTC_TIMESTAMP() "
        + 'FROM users template JOIN user_email_key_metadata m ON m.singleton_key = 1 '
        + 'WHERE template.email_lookup = ? AND BINARY template.email_ciphertext = BINARY ? '
        + 'AND template.deleted_at IS NULL '
        + "AND m.active_slot = 'A' AND m.migration_state = 'SINGLE' "
        + 'AND BINARY m.active_key_id = BINARY ? AND m.lookup_key_check = ? '
        + 'AND m.pending_key_id IS NULL AND m.pending_key_check IS NULL',
      [encryptEmail(email, key), await lookup(email), passwordHash, displayName, searchable ? 1 : 0,
        templateLookup, templateCiphertext, state.active_key_id, state.lookup_key_check]
    );
    if (result.affectedRows !== 1 || !Number.isSafeInteger(result.insertId) || result.insertId <= 0) {
      throw new Error('合成シード利用者の作成を確認できません');
    }
    return result.insertId;
  } finally {
    lookupKey.fill(0);
    key.fill(0);
  }
}

module.exports = { cloneProtectedUser };
