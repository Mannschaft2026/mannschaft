import { createRequire } from 'node:module'
import { request } from '@playwright/test'

/** 別ユーザーの ID は、呼出元のブラウザの認証を変えず、その本人として取得する。 */
export async function authenticatedFixtureUserId(
  api: string,
  credentials: { email: string, password: string },
): Promise<number> {
  const context = await request.newContext()
  try {
    const login = await context.post(`${api}/auth/login`, { data: credentials })
    if (!login.ok()) throw new Error(`試験用利用者のログインに失敗しました (${login.status()})`)
    const response = await context.get(`${api}/users/me`)
    if (!response.ok()) throw new Error(`試験用利用者の本人確認に失敗しました (${response.status()})`)
    const { data } = await response.json() as { data?: { id: number, email: string } }
    if (!data || !Number.isSafeInteger(data.id) || data.id <= 0 || data.email !== credentials.email) {
      throw new Error('試験用利用者の ID を確認できません')
    }
    return data.id
  } finally {
    await context.dispose()
  }
}

const setupRequire = createRequire(new URL('../../../../backend/scripts/e2e-email-lookup.js', import.meta.url))
const { verifyEmailLookupRows, emailLookupFromWeight } = setupRequire('./e2e-email-lookup.js') as {
  verifyEmailLookupRows(rows: unknown[]): Buffer
  emailLookupFromWeight(key: Buffer, weight: Buffer): string
}

/** 登録直後など未認証の合成利用者を、照合方式が一致する試験 DB 内で解決する。 */
export function unverifiedFixtureEmailLookup(sql: (statement: string) => string, email: string): string {
  const address = Buffer.from(email, 'utf8').toString('hex')
  const state = sql(
    "SELECT JSON_OBJECT('active_slot', active_slot, 'migration_state', migration_state, "
    + "'active_key_id', active_key_id, 'lookup_key_check', lookup_key_check, "
    + "'pending_key_id', pending_key_id, 'pending_key_check', pending_key_check) "
    + 'FROM user_email_key_metadata WHERE singleton_key = 1',
  )
  const key = verifyEmailLookupRows(state ? [JSON.parse(state)] : [])
  try {
    const weight = sql(`SELECT HEX(WEIGHT_STRING(CONVERT(X'${address}' USING utf8mb4) COLLATE utf8mb4_0900_ai_ci))`)
    if (!/^(?:[0-9a-f]{2})+$/i.test(weight)) throw new Error('試験 DB のメール照合重みを取得できません')
    return emailLookupFromWeight(key, Buffer.from(weight, 'hex'))
  } finally {
    key.fill(0)
  }
}
