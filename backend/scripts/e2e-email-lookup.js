// CI の合成 fixture 専用。UserEmailLookup と同じ照合キーを生成する。
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');

// application-ci.yml のメール専用のテスト鍵を参照する。
const ciConfig = fs.readFileSync(path.join(__dirname, '../src/main/resources/application-ci.yml'), 'utf8');
const ciHmacKey = ciConfig.match(/^\s+lookup-key:\s*([^\s#]+)\s*$/m)?.[1];
const lookupKeyBytes = Buffer.from(ciHmacKey || '', 'base64');
if (lookupKeyBytes.length < 32) throw new Error('E2E email lookup key must decode to at least 32 bytes');

async function emailLookupForTest(conn, email) {
  // UserEmailLookup と同じ照合順序・表現を DB から取得する。
  const [[row]] = await conn.execute(
    'SELECT WEIGHT_STRING(CONVERT(? USING utf8mb4) COLLATE utf8mb4_0900_ai_ci) AS weight', [email]
  );
  if (!Buffer.isBuffer(row.weight)) throw new Error('E2E email collation weight unavailable');
  return crypto.createHmac('sha256', lookupKeyBytes)
    .update('users.email:v1:' + row.weight.toString('base64'), 'utf8').digest('hex');
}

module.exports = { emailLookupForTest };
