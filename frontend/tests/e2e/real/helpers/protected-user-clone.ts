import { createRequire } from 'node:module'

export type FixtureSqlValue = number | string | null

type FixtureDb = {
  scalar(sql: string, params: FixtureSqlValue[]): string | null | Promise<string | null>
  insert(sql: string, params: FixtureSqlValue[]): { affectedRows: number, insertId: number }
    | Promise<{ affectedRows: number, insertId: number }>
}

type FixtureUser = {
  email: string
  templateEmail: string
  displayName: string
  passwordHash?: string
  searchable: boolean
}

const setupRequire = createRequire(new URL('../../../../../backend/scripts/e2e-protected-user.js', import.meta.url))
export const { cloneProtectedUser } = setupRequire('./e2e-protected-user.js') as {
  cloneProtectedUser(db: FixtureDb, user: FixtureUser): Promise<number>
}
