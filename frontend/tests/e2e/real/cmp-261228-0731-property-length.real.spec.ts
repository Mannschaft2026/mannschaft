import { expect, test, type Browser, type BrowserContext, type Page, type Response } from '@playwright/test'
import { execFileSync } from 'node:child_process'
import { mkdirSync } from 'node:fs'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * 実機E2E（モックなし・実 BE・実 DB・画面操作）: CMP-261228-0731
 * 物件履歴の手動作成・更新で、上限を超える入力を 500 にせず入力エラー（400・PROPERTY_004）にする。
 * CMP-261229-1251: 題名・説明は平文のまま保存する（& や <a> を含んでも上限内なら 201/200）。
 *
 * 前提: `backend/scripts/seed-e2e-data.js` 投入済みの専用検証 DB・BE・FE。
 *   FEATURE_EXTENDED_SCOPE_ENABLED が ON（既定は OFF で、物件履歴は画面も API も 404）。
 *   チーム fc-u-18(id=1): ADMIN=e2e-admin / MEMBER=e2e-user / SUPPORTER=e2e-supporter
 *   チーム fc-u-15(id=2): ADMIN=e2e-dummy-6（= 他テナント） / 組織1: ADMIN=e2e-admin
 *
 * 対象操作（作成・更新）は画面から踏む。API はログインだけに使い、永続化は DB を直接読む。
 * 画面に入力欄の無い項目（事故の経緯・タグなど）は DB に前提データとして置き、更新で失われないことを見る。
 * 後始末は、この実行の印（RUN）を題名に含む行だけを消す。
 */

const API = process.env.API_BASE_URL!
const MYSQL = process.env.E2E_MYSQL_CONTAINER!
const SHOTS = process.env.SHOT_DIR
const PASSWORD = 'TestPass2026!'
const mail = (name: string) => `${name}@test.mannschaft.local`
const TEAM = { scope: 'teams', id: 1, type: 'TEAM' } as const
const ORG = { scope: 'organizations', id: 1, type: 'ORGANIZATION' } as const
type Scope = typeof TEAM | typeof ORG

const RUN = `L${Date.now().toString(36)}`
/** この実行の印を先頭に付け、指定の文字数ちょうどに「あ」で埋める。 */
const pad = (length: number, tail = '') => `${RUN}${'あ'.repeat(length - RUN.length - tail.length)}${tail}`

function sql(query: string): string[][] {
  const out = execFileSync(
    'docker',
    ['exec', '-i', MYSQL, 'mysql', '-umannschaft', '-pmannschaft', 'mannschaft', '--default-character-set=utf8mb4', '-N', '-B'],
    { encoding: 'utf8', input: query, stdio: ['pipe', 'pipe', 'pipe'] },
  )
  return out.split('\n').filter(Boolean).map((l) => l.split('\t'))
}
const countRows = () => Number(sql(`select count(*) from property_work_packages where title like '${RUN}%'`)[0]![0])
const rowOf = (id: number) =>
  sql(`select title, char_length(title), ifnull(length(description),0), ifnull(category,''), ifnull(incident_narrative,''), version
       from property_work_packages where id=${id}`)[0]!

const listUrl = (s: Scope) => `/property-history?scope=${s.scope}&scopeId=${s.id}`
const detailUrl = (s: Scope, id: number) => `/property-history/${id}?scope=${s.scope}&scopeId=${s.id}`

const states = new Map<string, Awaited<ReturnType<BrowserContext['storageState']>>>()
const serverErrors: string[] = []

async function openAs(browser: Browser, user: string): Promise<Page> {
  const cached = states.get(user)
  const context = await browser.newContext(cached ? { storageState: cached } : {})
  const page = await context.newPage()
  if (!cached) {
    await loginViaApi(page, { email: mail(user), password: PASSWORD }, { apiBaseUrl: API })
    states.set(user, await context.storageState())
  }
  page.on('response', (r) => {
    if (r.status() >= 500) serverErrors.push(`${r.status()} ${r.request().method()} ${r.url()}`)
  })
  // 初回の管理者に出る権限初期設定の案内（本件外）は、出たら閉じる
  const later = page.getByRole('button', { name: 'あとで決める' })
  await page.addLocatorHandler(later, async () => { await later.click() })
  return page
}
async function close(page: Page, user: string) {
  states.set(user, await page.context().storageState())
  await page.context().close()
}
async function visit(page: Page, path: string) {
  await page.goto(path)
  await waitForHydration(page)
}
async function shot(page: Page, name: string) {
  if (!SHOTS) return
  mkdirSync(SHOTS, { recursive: true })
  await page.screenshot({ path: `${SHOTS}/${name}.png` })
}

const dialog = (page: Page) => page.getByRole('dialog')
/** ラベルと入力欄が for で結ばれていないので、同じ囲みの中の入力欄を取る。 */
const field = (page: Page, label: string) =>
  dialog(page).locator('div:has(> label)').filter({ has: page.getByText(label, { exact: true }) }).locator('input, textarea')

/** 保存を押し、対象 API の応答を返す。 */
async function save(page: Page, method: 'POST' | 'PUT'): Promise<Response> {
  const [res] = await Promise.all([
    page.waitForResponse((r) => r.request().method() === method && r.url().includes('/property-history')),
    dialog(page).getByRole('button', { name: '保存' }).click(),
  ])
  return res
}
async function expectRejected(page: Page, res: Response) {
  expect(res.status()).toBe(400)
  expect(JSON.stringify(await res.json())).toContain('PROPERTY_004')
  await expect(page.getByText('保存に失敗しました').first()).toBeVisible()
  await expect(dialog(page), '入力したままの画面が残る').toBeVisible()
}
async function openCreate(page: Page, scope: Scope) {
  await visit(page, listUrl(scope))
  await page.getByTestId('property-new-package-btn').click()
  await expect(dialog(page)).toBeVisible()
}

/** 画面に入力欄の無い項目も持つ既存パッケージ（更新の前提データ）。 */
function seedPackage(title: string): number {
  sql(`insert into property_work_packages
         (scope_type, scope_id, work_type, category, title, description, incident_narrative, visibility, is_disclosable, status, created_by, version, created_at, updated_at)
       select 'TEAM', 1, 'REPAIR', '給排水', '${title}', '元の説明', '元の経緯', 'MEMBERS_MASKED', 0, 'PLANNED',
              (select user_id from user_roles where team_id=1 and role_id=2 order by user_id limit 1), 0, now(6), now(6)`)
  return Number(sql(`select id from property_work_packages where title='${title}'`)[0]![0])
}

test.describe.configure({ mode: 'serial' })

test.afterAll(() => {
  sql(`delete from property_work_packages where title like '${RUN}%'`)
  expect(countRows(), '後始末').toBe(0)
})

/** 更新で保たれるべき値まで含めて読む（改行を含まない値だけを置く前提）。 */
const titleOf = (id: number) => sql(`select title from property_work_packages where id=${id}`)[0]![0]
const descriptionOf = (id: number) => sql(`select description from property_work_packages where id=${id}`)[0]![0]
/** HTML として解釈され得る文字列。平文のまま保存・表示される。 */
const MARKUP = '&<a>"\''

for (const scope of [TEAM, ORG]) {
  test(`1-作成(${scope.type}): 201 字の題名は拒否され、& や <a> を含む 200 字は平文のまま保存できる`, async ({ browser }) => {
    const page = await openAs(browser, 'e2e-admin')
    await openCreate(page, scope)
    const before = countRows()

    await field(page, '案件名').fill(pad(201, MARKUP))
    await expectRejected(page, await save(page, 'POST'))
    expect(countRows(), '何も保存されない').toBe(before)
    await expect(field(page, '案件名'), '入力が消えない').toHaveValue(pad(201, MARKUP))
    await shot(page, `1-create-rejected-${scope.type}`)

    const title = pad(200, MARKUP)
    await field(page, '案件名').fill(title)
    const ok = await save(page, 'POST')
    expect(ok.status()).toBe(201)
    await expect(dialog(page)).toBeHidden()
    const id = ((await ok.json()).data as { id: number }).id
    expect(rowOf(id)[1], '列の上限ちょうど').toBe('200')
    expect(titleOf(id), 'エスケープせず保存する').toBe(title)
    await expect(page.getByTestId(`property-package-card-${id}`)).toContainText(title)
    await shot(page, `1-create-saved-${scope.type}`)
    await close(page, 'e2e-admin')
  })
}

test('2-作成: 10,001 字の説明は拒否され、& や <a> を含む 10,000 字は平文のまま残る', async ({ browser }) => {
  const page = await openAs(browser, 'e2e-admin')
  await openCreate(page, TEAM)
  const title = pad(20)
  await field(page, '案件名').fill(title)
  await field(page, '説明').fill('説'.repeat(10_001))
  await expectRejected(page, await save(page, 'POST'))
  expect(Number(sql(`select count(*) from property_work_packages where title='${title}'`)[0]![0])).toBe(0)

  const description = '<a>'.repeat(3333) + '&'
  await field(page, '説明').fill(description)
  const ok = await save(page, 'POST')
  expect(ok.status()).toBe(201)
  const id = ((await ok.json()).data as { id: number }).id
  expect(descriptionOf(id), '10,000 字がそのまま残る').toBe(description)
  await close(page, 'e2e-admin')
})

test('3-更新: 超過は拒否されて元の値が残り、上限内なら他の項目を保ったまま平文で更新できる', async ({ browser }) => {
  const original = pad(24)
  const id = seedPackage(original)
  const page = await openAs(browser, 'e2e-admin')
  await visit(page, detailUrl(TEAM, id))
  await page.getByTestId('property-edit-btn').click()
  await expect(field(page, '案件名')).toHaveValue(original)

  await field(page, '案件名').fill(pad(201, MARKUP))
  await expectRejected(page, await save(page, 'PUT'))
  expect(rowOf(id)).toEqual([original, '24', String(Buffer.byteLength('元の説明')), '給排水', '元の経緯', '0'])

  await field(page, '案件名').fill(original)
  await field(page, '説明').fill('説'.repeat(10_001))
  await expectRejected(page, await save(page, 'PUT'))
  expect(rowOf(id)[2]).toBe(String(Buffer.byteLength('元の説明')))
  await shot(page, '3-update-rejected')

  const title = pad(200, MARKUP)
  const description = '<a>'.repeat(3333) + '&'
  await field(page, '案件名').fill(title)
  await field(page, '説明').fill(description)
  expect((await save(page, 'PUT')).status()).toBe(200)
  await expect(dialog(page)).toBeHidden()
  const saved = rowOf(id)
  expect([saved[1], saved[3], saved[4]], '入力欄の無い項目も保つ').toEqual(['200', '給排水', '元の経緯'])
  expect([titleOf(id), descriptionOf(id)]).toEqual([title, description])
  await expect(page.getByRole('heading', { level: 2 }).filter({ hasText: RUN })).toHaveText(title)
  await shot(page, '3-update-saved')

  // 保存した値を変えずにもう一度保存しても、エスケープが重ならない
  await page.getByTestId('property-edit-btn').click()
  expect((await save(page, 'PUT')).status()).toBe(200)
  expect([titleOf(id), descriptionOf(id)]).toEqual([title, description])
  await close(page, 'e2e-admin')
})

for (const user of ['e2e-user', 'e2e-supporter']) {
  test(`4-権限なし(${user}): 作成は 403 で保存されず、詳細に編集・削除の入口が無い`, async ({ browser }) => {
    const id = seedPackage(pad(30, user === 'e2e-user' ? 'M' : 'S'))
    const page = await openAs(browser, user)
    await visit(page, detailUrl(TEAM, id))
    if (user === 'e2e-user') await expect(page.getByRole('heading', { level: 2 }).filter({ hasText: RUN })).toBeVisible()
    else await expect(page.getByTestId('property-new-package-btn').or(page.getByRole('button', { name: '戻る' })).first()).toBeVisible()
    await expect(page.getByTestId('property-edit-btn')).toHaveCount(0)
    await expect(page.getByTestId('property-delete-btn')).toHaveCount(0)
    await shot(page, `4-detail-${user}`)

    await visit(page, listUrl(TEAM))
    const before = countRows()
    const create = page.getByTestId('property-new-package-btn')
    await expect(create).toBeVisible()
    await create.click()
    await field(page, '案件名').fill(pad(197, '&'))
    expect((await save(page, 'POST')).status(), '長さより先に権限で拒否する').toBe(403)
    expect(countRows()).toBe(before)
    await shot(page, `4-create-${user}`)
    await close(page, user)
  })
}

test('5-他テナント: 一覧・詳細の URL を直接開いても中身が出ない', async ({ browser }) => {
  const title = pad(40, 'T')
  const id = seedPackage(title)
  const page = await openAs(browser, 'e2e-dummy-6')
  for (const [path, name] of [[detailUrl(TEAM, id), 'detail'], [listUrl(TEAM), 'list'], [`/property-history/${id}?scope=teams&scopeId=2`, 'cross']] as const) {
    const got = page.waitForResponse((r) => r.request().method() === 'GET' && /\/property-history(\/|\?|$)/.test(new URL(r.url()).pathname + new URL(r.url()).search) && r.url().startsWith(API))
    await visit(page, path)
    const status = (await got).status()
    expect([403, 404], `${name}: ${status}`).toContain(status)
    await expect(page.getByText('読み込みに失敗しました').first()).toBeVisible()
    await expect(page.getByText(title)).toHaveCount(0)
    await expect(page.getByTestId('property-edit-btn')).toHaveCount(0)
    await shot(page, `5-other-tenant-${name}`)
  }
  await close(page, 'e2e-dummy-6')
})

test('6-未ログイン: ログイン画面へ送られる', async ({ browser }) => {
  const context = await browser.newContext()
  const page = await context.newPage()
  await page.goto(listUrl(TEAM))
  await expect(page).toHaveURL(/\/login/)
  await context.close()
})

test('9-この実行中に 5xx が 1 件も無い', () => {
  expect(serverErrors).toEqual([])
})
