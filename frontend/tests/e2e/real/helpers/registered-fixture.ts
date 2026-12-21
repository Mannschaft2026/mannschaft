type FixtureSql = (statement: string) => string

function ownName(nickname: string): string {
  if (!/^[a-zA-Z0-9]{1,50}$/.test(nickname)) {
    throw new Error('合成登録の表示名が不正です')
  }
  return `BINARY display_name = '${nickname}'`
}

/** 登録前に今回の合成表示名の不在を確認する。 */
export function assertUnusedFixtureName(sql: FixtureSql, nickname: string): void {
  if (sql(`SELECT COUNT(*) FROM users WHERE ${ownName(nickname)};`) !== '0') {
    throw new Error('合成登録の表示名を既存利用者が使用しています')
  }
}

/** 登録 API が成功した直後の専用 DB で、今回準備した1行だけを有効化する。 */
export function activateRegisteredFixture(sql: FixtureSql, nickname: string): number {
  const match = ownName(nickname)
  const rawId = sql(`SELECT id FROM users WHERE ${match} LIMIT 2;`)
  const id = Number(rawId)
  if (!/^[1-9][0-9]*$/.test(rawId) || !Number.isSafeInteger(id)) {
    throw new Error('登録した合成利用者を一意に識別できません')
  }
  const affected = sql(
    `UPDATE users SET status='ACTIVE' WHERE id=${id} AND ${match} AND status='PENDING_VERIFICATION' AND deleted_at IS NULL; SELECT ROW_COUNT();`,
  )
  if (affected !== '1') {
    throw new Error('登録した合成利用者だけを有効化できませんでした')
  }
  return id
}
