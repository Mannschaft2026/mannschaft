/**
 * 個人用 API の削除・復元を個人の TODO に限る — 実機 E2E（CMP-261229-1259）
 *
 * 画面には、個人用 API でチーム・組織の TODO を消す導線が無い。そこで「消せないこと」は実際のログインで得た
 * 認証で実 BE へ直接要求して確かめ、「担当中の TODO を従来どおり扱えること」は画面の操作で確かめる。
 * 結果は毎回 DB とも照合する。
 *
 * 実行（使い捨ての DB を使うこと）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   N1P1_MYSQL_CONTAINER=<MySQL コンテナ> N1P1_VALKEY_CONTAINER=<Valkey コンテナ> \
 *   SHOT_DIR=<リポジトリ外の保存先> npx playwright test --config=playwright-cmp261229-1259.config.ts
 */
import path from 'node:path'
import { expect, test, type BrowserContext, type Page } from '@playwright/test'
import { API, FE, apiAs, gotoAndHydrate, openAs, sql, type Actor } from './helpers/n1p1-world'
import {
  buildWorld, day, seedTodo, teardownWorld, todoRow, type SeedTodo, type SharedScopeType, type TodoScope, type World,
} from './helpers/cmp261227-0056-world'

const SCOPES: [string, SharedScopeType][] = [['チーム', 'TEAM'], ['組織', 'ORGANIZATION']]
const VIEWPORTS = { pc: { width: 1280, height: 900 }, phone: { width: 390, height: 844 } }
const ABSENT_ID = 999_999_999

let world: World
/** member のブラウザ。ログインは1回だけにする（ログインの回数制限に当てない）。 */
let browserSession: { context: BrowserContext; page: Page; apiOrigins: Set<string> }
/** 5xx・未捕捉の例外。 */
let problems: string[] = []

const scopeOf = (type: SharedScopeType): TodoScope => (type === 'TEAM' ? world.team : world.org)
const personalApi = (id: number) => `/api/v1/todos/${id}`
const myRow = (page: Page, todo: SeedTodo) => page.getByRole('link', { name: todo.title, exact: true })
const isDeleted = (todo: SeedTodo): boolean => sql(`SELECT deleted_at IS NOT NULL FROM todos WHERE id=${todo.id};`) === '1'
/** TODO の全列と担当者。「DB が変わっていない」ことの照合に使う。 */
const snapshot = (todo: SeedTodo): string =>
  sql(`SELECT * FROM todos WHERE id=${todo.id}; SELECT * FROM todo_assignees WHERE todo_id=${todo.id} ORDER BY id;`)

/** 個人用 API の削除・復元が拒まれ、本文が不在 ID と同じで、DB の行が変わらないことを確かめる。 */
async function expectRejected(actor: Actor | null, todo: SeedTodo, status: number): Promise<void> {
  const before = snapshot(todo)
  expect(before, '照合する行がある').not.toBe('')
  for (const [method, suffix] of [['DELETE', ''], ['POST', '/restore']] as const) {
    const actual = await apiAs(actor, method, `${personalApi(todo.id)}${suffix}`)
    const absent = await apiAs(actor, method, `${personalApi(ABSENT_ID)}${suffix}`)
    expect(actual.status, `${method} ${suffix}`).toBe(status)
    if (status === 404) expect(actual.body.error.code).toBe('TODO_010')
    expect(actual, '不在 ID の応答と区別できない').toEqual(absent)
    expect(snapshot(todo), `${method} ${suffix} の後の DB`).toBe(before)
  }
}

/** チーム・組織用 API で消す・戻す（作成者の admin）。 */
async function scopedDelete(scope: TodoScope, todo: SeedTodo): Promise<void> {
  expect((await apiAs(world.admin, 'DELETE', `${scope.api}/todos/${todo.id}`)).status, 'スコープ用の削除').toBe(204)
  expect(isDeleted(todo)).toBe(true)
}
async function scopedRestore(scope: TodoScope, todo: SeedTodo): Promise<void> {
  expect((await apiAs(world.admin, 'POST', `${scope.api}/todos/${todo.id}/restore`)).status, 'スコープ用の復元').toBe(200)
  expect(isDeleted(todo)).toBe(false)
}

/** 操作し、その操作で画面が送った要求の応答を確かめる。 */
async function during(page: Page, method: string, pathname: string, status: number, action: () => Promise<unknown>): Promise<void> {
  const [response] = await Promise.all([
    page.waitForResponse(r => r.request().method() === method && new URL(r.url()).pathname === pathname, { timeout: 60_000 }),
    action(),
  ])
  expect(response.status(), `${method} ${pathname}`).toBe(status)
}
const loadMyTodos = (page: Page) => during(page, 'GET', '/api/v1/todos/my', 200, () => gotoAndHydrate(page, '/todos'))
const loadDetail = (page: Page, todo: SeedTodo) =>
  during(page, 'GET', personalApi(todo.id), 200, () => gotoAndHydrate(page, `/todos/${todo.id}`))

async function shot(page: Page, name: string): Promise<void> {
  if (process.env.SHOT_DIR) await page.screenshot({ path: path.join(process.env.SHOT_DIR, `1259-${name}.png`) })
}

test.beforeAll(async ({ browser }) => {
  test.setTimeout(300_000)
  world = await buildWorld()
  browserSession = await openAs(browser, world.member)
  browserSession.page.on('pageerror', error => problems.push(`pageerror ${error.message}`))
  browserSession.page.on('response', (response) => {
    if (response.status() >= 500) problems.push(`${response.status()} ${response.request().method()} ${response.url()}`)
  })
})
test.beforeEach(() => {
  problems = []
})
test.afterEach(() => {
  expect(problems, '想定外の 5xx・例外').toEqual([])
})
test.afterAll(async () => {
  test.setTimeout(300_000)
  await browserSession?.context.close()
  expect(await teardownWorld(), '後始末').toEqual([])
})

for (const [label, type] of SCOPES) {
  test.describe(`${label}の TODO（API）`, () => {
    for (const role of ['member', 'outsider', 'anonymous'] as const) {
      const status = role === 'anonymous' ? 401 : 404
      test(`P-1 ${role}: 個人用の削除・復元は ${status}、DB は変わらない`, async () => {
        const scope = scopeOf(type)
        const actor = role === 'anonymous' ? null : world[role]
        const todo = await seedTodo(world.admin, scope, `${label}の仕事`, { assignees: [world.member] })
        await expectRejected(actor, todo, status)
        await scopedDelete(scope, todo)
        await expectRejected(actor, todo, status)
      })
    }

    test('P-2 admin（作成者かつ担当者）: 個人用は404、スコープ用なら消せて戻せる', async () => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, `${label}の管理者の仕事`, { assignees: [world.admin] })
      await expectRejected(world.admin, todo, 404)
      await scopedDelete(scope, todo)
      await expectRejected(world.admin, todo, 404)
      await scopedRestore(scope, todo)
    })
  })
}

for (const [device, viewport] of Object.entries(VIEWPORTS)) {
  test.describe(`画面 ${device}`, () => {
    test.beforeEach(async () => {
      await browserSession.page.setViewportSize(viewport)
    })

    for (const [label, type] of SCOPES) {
      test(`P-3 担当中の${label}の TODO: 一覧に出て削除ボタンは無く、詳細を直接開いて状態を変えると再読込後も残る`, async () => {
        const { page } = browserSession
        const todo = await seedTodo(world.admin, scopeOf(type), `${label}の担当${device}`, { assignees: [world.member], dueDate: day() })
        await loadMyTodos(page)
        await expect(myRow(page, todo)).toBeVisible()
        await expect(page.getByTestId(`todo-delete-${todo.id}`)).toHaveCount(0)
        await expect(myRow(page, todo).getByRole('button', { name: 'このTODOを削除' })).toHaveCount(0)
        await shot(page, `p3-list-${type}-${device}`)

        await loadDetail(page, todo)
        const card = page.getByTestId('todo-detail-status-card')
        await expect(page.getByText(todo.title).first()).toBeVisible()
        await expect(card).toContainText('未着手')
        await page.getByRole('combobox', { name: '未着手', exact: true }).click()
        await page.getByRole('option', { name: '着手中', exact: true }).click()
        await during(page, 'PATCH', `${personalApi(todo.id)}/status`, 200, () => page.getByRole('button', { name: '変更', exact: true }).click())
        await expect(card).toContainText('着手中')
        expect(todoRow(todo.id)).toMatch(/^IN_PROGRESS\//)

        await loadDetail(page, todo)
        await expect(card, '再読込後').toContainText('着手中')
        await shot(page, `p3-detail-${type}-${device}`)
        await loadMyTodos(page)
        await expect(myRow(page, todo), '一覧の再読込後').toContainText('着手中')
        expect(isDeleted(todo)).toBe(false)
      })
    }

    test('P-4 個人の TODO: 削除して元に戻すと、再読込後も残る', async () => {
      const { page } = browserSession
      const todo = await seedTodo(world.member, null, `個人の用事${device}`, { dueDate: day() })
      await loadMyTodos(page)
      await during(page, 'DELETE', personalApi(todo.id), 204, () => page.getByTestId(`todo-delete-${todo.id}`).click())
      await expect(myRow(page, todo)).toHaveCount(0)
      expect(isDeleted(todo)).toBe(true)
      await shot(page, `p4-undo-${device}`)
      await during(page, 'POST', `${personalApi(todo.id)}/restore`, 200, () => page.getByTestId('undo-toast-button').click())
      await expect(myRow(page, todo)).toBeVisible()
      expect(isDeleted(todo)).toBe(false)
      await loadMyTodos(page)
      await expect(myRow(page, todo), '再読込後').toBeVisible()
    })
  })
}

test('画面が呼んだ API は検証用の BE だけ', () => {
  expect([...browserSession.apiOrigins].filter(origin => ![new URL(API).origin, new URL(FE).origin].includes(origin))).toEqual([])
})
