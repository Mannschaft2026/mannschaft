import {
  expect,
  request as pwRequest,
  test,
  type APIRequestContext,
  type Browser,
  type BrowserContext,
  type Locator,
  type Page,
} from '@playwright/test'
import { execFileSync } from 'node:child_process'
import { appendFileSync, mkdirSync } from 'node:fs'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * 実機E2E（モックなし・実 BE・実 DB・画面操作）: CMP-261224-1538 オンボーディングの根治。
 *
 * 前提: `backend/scripts/seed-e2e-data.js` 投入済みの専用検証 DB（オンボーディングのテーブルは空）・BE・FE・S3 互換。
 *   チーム fc-u-18(id=1): ADMIN=e2e-admin / MEMBER=e2e-user / SUPPORTER=e2e-supporter
 *   チーム fc-u-15(id=2): ADMIN=e2e-dummy-6（= 他テナント） / 組織1: ADMIN=e2e-admin
 *   新しく加入する人: チーム1・組織1 に所属しない e2e-dummy-11〜18（画像は未登録）
 *
 * 対象操作は画面から踏む。API はログイン・前提データ・後始末と、URL を持たない境界
 * （他人の進捗 ID・完了記録のあるテンプレートの削除）だけに使う。永続化は DB を直接読む。
 * 後始末は、この実行で作ったテンプレート・進捗・招待・所属と、登録した画像だけを戻す。
 */

const API = process.env.API_BASE_URL ?? 'http://localhost:18080'
const MYSQL = process.env.E2E_MYSQL_CONTAINER ?? 'onb-e2e-mysql'
const SHOTS = process.env.E2E_SHOT_DIR ?? 'test-results/cmp261224-1538'
const PASSWORD = 'TestPass2026!'
const mail = (name: string) => `${name}@test.mannschaft.local`
const U = {
  admin: mail('e2e-admin'),
  member: mail('e2e-user'),
  supporter: mail('e2e-supporter'),
  outsider: mail('e2e-outsider'),
  operator: mail('e2e-operator'),
  team2Admin: mail('e2e-dummy-6'),
}
const JOINERS = [11, 12, 13, 14, 15, 16, 17, 18].map((n) => mail(`e2e-dummy-${n}`))
const TEAM = { id: 1, slug: 'fc-u-18', type: 'TEAM', kind: 'teams' } as const
const ORG = { id: 1, slug: 's-f78916b0', type: 'ORGANIZATION', kind: 'organizations' } as const
type Scope = typeof TEAM | typeof ORG
const ROLE_MEMBER = 4
const ROLE_SUPPORTER = 5
const sfx = Date.now().toString(36)
const PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==',
  'base64',
)

// ── DB ──────────────────────────────────────────────────────────
function sql(query: string): string[][] {
  const out = execFileSync(
    'docker',
    ['exec', MYSQL, 'mysql', '-umannschaft', '-pmannschaft', 'mannschaft', '--default-character-set=utf8mb4', '-N', '-B', '-e', query],
    { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] },
  )
  return out.split('\n').filter(Boolean).map((l) => l.split('\t'))
}
const one = (query: string) => sql(query)[0]?.[0] ?? null
const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "''")}'`

// ── API（ログイン・前提・後始末） ─────────────────────────────────
let api: APIRequestContext
const tokens: Record<string, string> = {}
const userIds: Record<string, number> = {}
let runStartedAt = ''

async function login(email: string): Promise<void> {
  if (tokens[email]) return
  const res = await api.post('/api/v1/auth/login', { data: { email, password: PASSWORD } })
  expect(res.status(), `${email} のログイン`).toBe(200)
  tokens[email] = ((await res.json()).data as { accessToken: string }).accessToken
  const me = await api.get('/api/v1/users/me', { headers: auth(email) })
  userIds[email] = ((await me.json()).data as { id: number }).id
}
const auth = (email: string) => ({ Authorization: `Bearer ${tokens[email]}` })
const uid = (email: string): number => {
  const id = userIds[email]
  if (id === undefined) throw new Error(`${email} の ID が未取得`)
  return id
}

const issuedInvites: { scope: Scope; id: number }[] = []
async function invite(scope: Scope, roleId = ROLE_MEMBER): Promise<string> {
  const res = await api.post(`/api/v1/${scope.kind}/${scope.slug}/invite-tokens`, {
    headers: auth(U.admin),
    data: { roleId, maxUses: 1, expiresIn: '1d' },
  })
  expect(res.status(), '招待トークン作成').toBe(201)
  const data = (await res.json()).data as { token: string; id: number }
  issuedInvites.push({ scope, id: data.id })
  return data.token
}

interface StepSeed { title: string; stepType?: string; referenceUrl?: string }
/** 前提としてのテンプレート（対象操作でない場面だけで使う）。 */
async function seedTemplate(scope: Scope, name: string, steps: StepSeed[], activate = true, extra: object = {}): Promise<number> {
  const res = await api.post(`/api/v1/${scope.kind}/${scope.id}/onboarding/templates`, {
    headers: auth(U.admin),
    data: {
      name,
      isOrderEnforced: false,
      steps: steps.map((s, i) => ({ title: s.title, stepType: s.stepType ?? 'MANUAL', referenceUrl: s.referenceUrl ?? null, sortOrder: i })),
      ...extra,
    },
  })
  expect(res.status(), `テンプレート作成 ${await res.text()}`).toBe(201)
  const id = ((await res.json()).data as { id: number }).id
  if (activate) {
    const a = await api.post(`/api/v1/onboarding/templates/${id}/activate`, { headers: auth(U.admin) })
    expect(a.status(), '有効化').toBe(200)
  }
  return id
}
function insertProgress(templateId: number, userId: number, scope: Scope, total: number, status = 'IN_PROGRESS', ageMinutes = 0) {
  sql(`insert into onboarding_progresses(template_id,user_id,scope_type,scope_id,status,total_steps,completed_steps,started_at,completed_at)
    values(${templateId},${userId},'${scope.type}',${scope.id},'${status}',${total},${status === 'COMPLETED' ? total : 0},
    now() - interval ${ageMinutes} minute, ${status === 'COMPLETED' ? 'now()' : 'null'})`)
}
const progressRows = (userId: number, scope: Scope) =>
  sql(`select id,template_id,status,completed_steps,total_steps from onboarding_progresses
       where user_id=${userId} and scope_type='${scope.type}' and scope_id=${scope.id} order by id`)

// ── ブラウザ ─────────────────────────────────────────────────────
type State = Awaited<ReturnType<BrowserContext['storageState']>>
const states = new Map<string, State>()
const problems: string[] = []

function watch(page: Page, who: string) {
  const at = () => `[${who}] ${new URL(page.url() || API).pathname}`
  page.on('console', (m) => {
    if (m.type() === 'error') problems.push(`console ${at()}: ${m.text().slice(0, 300)} ${m.location().url}`)
  })
  page.on('pageerror', (e) => problems.push(`pageerror ${at()}: ${String(e).slice(0, 300)}`))
  page.on('response', (r) => {
    if (r.status() >= 500) problems.push(`5xx ${at()}: ${r.status()} ${r.request().method()} ${r.url()}`)
    if (r.status() >= 400 && r.url().includes('onboarding')) problems.push(`4xx ${at()}: ${r.status()} ${r.request().method()} ${r.url()}`)
  })
}

async function openAs(browser: Browser, email: string, opts: { locale?: string; width?: number } = {}): Promise<Page> {
  const cached = states.get(email)
  const context = await browser.newContext({
    ...(cached ? { storageState: cached } : {}),
    viewport: { width: opts.width ?? 1280, height: opts.width === 360 ? 740 : 800 },
    ...(opts.width === 360 ? { isMobile: true, hasTouch: true } : {}),
  })
  const page = await context.newPage()
  if (!cached) {
    await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: API })
    states.set(email, await context.storageState())
  }
  if (opts.locale) {
    await context.addCookies([{ name: 'i18n_locale', value: opts.locale, url: process.env.BASE_URL! }])
    await context.addInitScript((locale) => {
      const raw = localStorage.getItem('currentUser')
      if (raw) localStorage.setItem('currentUser', JSON.stringify({ ...JSON.parse(raw), locale }))
    }, opts.locale)
  }
  watch(page, email.split('@')[0]!)
  // 初回の管理者に出る権限初期設定の案内（本件外）は、出たら閉じる
  const later = page.getByRole('button', { name: 'あとで決める' })
  await page.addLocatorHandler(later, async () => { await later.click() })
  return page
}
async function close(page: Page, email: string) {
  // リフレッシュトークンが回転しても次の場面で使えるよう、閉じる前に取り直す
  const state = await page.context().storageState()
  for (const origin of state.origins) {
    for (const item of origin.localStorage) {
      if (item.name === 'currentUser') item.value = JSON.stringify({ ...JSON.parse(item.value), locale: 'ja' })
    }
  }
  state.cookies = state.cookies.filter((c) => c.name !== 'i18n_locale')
  states.set(email, state)
  await page.context().close()
}

async function visit(page: Page, path: string) {
  await page.goto(path)
  await waitForHydration(page)
}

const row = (page: Page, name: string) => page.getByRole('row').filter({ hasText: name })
const card = (page: Page, templateName: string) =>
  page.locator('.p-card').filter({ has: page.getByRole('heading', { level: 3, name: templateName, exact: true }) })
const dialog = (page: Page) => page.getByRole('dialog')

async function fillNumber(input: Locator, value: string) {
  await input.click()
  await input.press('ControlOrMeta+a')
  await input.press('Backspace')
  if (value) await input.pressSequentially(value)
  await input.press('Tab')
}

async function selectType(page: Page, step: Locator, label: string) {
  await step.getByRole('combobox').click()
  await page.getByRole('option', { name: label }).click()
}

/** ダイアログの保存を押して、保存 API の応答を返す。 */
async function submit(page: Page, button: '作成' | '更新') {
  const res = page.waitForResponse((r) => /\/onboarding\/(.*\/)?templates(\/\d+)?$/.test(new URL(r.url()).pathname) && ['POST', 'PUT'].includes(r.request().method()))
  await dialog(page).getByRole('button', { name: button, exact: true }).click()
  const r = await res
  expect(r.status(), await r.text()).toBeLessThan(300)
  await expect(dialog(page)).toHaveCount(0)
}

async function activateByUi(page: Page, name: string) {
  await row(page, name).getByRole('button', { name: '有効化' }).click()
  await expect(row(page, name).getByText('有効', { exact: true })).toBeVisible()
}

/** 招待リンクの画面から加入する。 */
async function joinByUi(browser: Browser, scope: Scope, email: string, roleId = ROLE_MEMBER) {
  const token = await invite(scope, roleId)
  const page = await openAs(browser, email)
  await visit(page, `/invite/${token}`)
  const res = page.waitForResponse((r) => r.url().endsWith(`/api/v1/invite/${token}/join`))
  await page.getByTestId('invite-join-button').click()
  expect((await res).status()).toBe(200)
  await expect(page).toHaveURL(/\/dashboard/)
  await close(page, email)
}

/** 非同期の自動開始を待つ。 */
async function waitProgress(email: string, scope: Scope, count = 1) {
  await expect.poll(() => progressRows(uid(email), scope).length, { timeout: 20_000 }).toBe(count)
}
/** 「作られない」ことの確認は、非同期処理が走り切る時間を置いてから数える。 */
const settle = () => new Promise((r) => setTimeout(r, 4_000))

async function removeMember(scope: Scope, email: string) {
  const res = await api.delete(`/api/v1/${scope.kind}/${scope.slug}/members/${uid(email)}`, { headers: auth(U.admin) })
  return res.status()
}

/** 画面の導線（サイドバー）から管理画面へ入る。 */
async function openAdminBySidebar(page: Page, scope: Scope) {
  await visit(page, `/${scope.kind}/${scope.slug}`)
  await page.getByTestId('scope-sidebar-toggle').click()
  const link = page.locator(`a[href="/${scope.kind}/${scope.slug}/onboarding"]`)
  // 「メンバー」区分は既定で開いている。閉じて保存されていた場合だけ開く
  await expect(page.locator('.p-drawer nav a').first()).toBeAttached()
  await expect(page.locator('.p-drawer nav button', { hasText: 'メンバー' })).toBeVisible()
  await expect(link).toBeAttached()
  await link
    .waitFor({ state: 'visible', timeout: 5_000 })
    .catch(() => page.locator('.p-drawer nav button', { hasText: 'メンバー' }).click())
  await link.click()
  await expect(page).toHaveURL(new RegExp(`/${scope.kind}/${scope.slug}/onboarding$`))
  await expect(page.getByRole('tab', { name: 'テンプレート' })).toBeVisible()
}

async function cleanup() {
  const ids = JOINERS.map(uid).join(',')
  for (const email of JOINERS) {
    for (const scope of [TEAM, ORG] as const) {
      const active = one(`select count(*) from memberships where user_id=${uid(email)} and scope_type='${scope.type}' and scope_id=${scope.id} and role_kind='MEMBER' and left_at is null`)
      if (active !== '0') expect([200, 204], '所属の後始末').toContain(await removeMember(scope, email))
    }
  }
  for (const inv of issuedInvites.splice(0)) {
    const res = await api.delete(`/api/v1/${inv.scope.kind}/${inv.scope.slug}/invite-tokens/${inv.id}`, { headers: auth(U.admin) })
    expect([200, 204], '招待の失効').toContain(res.status())
  }
  // サポーターの所属はメンバー削除 API の対象外なので、下の SQL でこの実行で作った行ごと消す
  const mine = `select id from onboarding_templates where scope_id=1 and scope_type in ('TEAM','ORGANIZATION') and created_at >= ${q(runStartedAt)}`
  sql(`delete from onboarding_step_completions where progress_id in (select id from onboarding_progresses where template_id in (${mine}));
       delete from onboarding_progresses where template_id in (${mine});
       delete from onboarding_template_steps where template_id in (${mine});
       delete from onboarding_templates where scope_id=1 and scope_type in ('TEAM','ORGANIZATION') and created_at >= ${q(runStartedAt)};
       delete from memberships where user_id in (${ids}) and scope_id=1 and created_at >= ${q(runStartedAt)};
       update users set avatar_url=null where id in (${ids});`)
}

test.beforeAll(async () => {
  mkdirSync(SHOTS, { recursive: true })
  api = await pwRequest.newContext({ baseURL: API })
  for (const email of [...Object.values(U), ...JOINERS]) await login(email)
  runStartedAt = one('select date_format(now() - interval 1 second, "%Y-%m-%d %H:%i:%s")')!
  for (const email of JOINERS) {
    expect(one(`select count(*) from memberships where user_id=${uid(email)} and scope_id=1 and left_at is null`), `${email} は未所属`).toBe('0')
    expect(one(`select ifnull(avatar_url,'NULL') from users where id=${uid(email)}`), `${email} は画像未登録`).toBe('NULL')
  }
})

test.afterEach(async () => {
  if (problems.length) appendFileSync(`${SHOTS}/problems.log`, `### ${test.info().title}\n${problems.splice(0).join('\n')}\n`)
  await cleanup()
})

test.afterAll(async () => {
  await api.dispose()
})

// ── 1. 管理者の作成・並べ替え・編集・有効化 ─────────────────────────
test('1-チーム: サイドバーから入り、作成・並べ替え・編集・期限を空に戻す・有効化', async ({ browser }) => {
  const name = `e2e1538 手作り ${sfx}`
  const page = await openAs(browser, U.admin)
  await openAdminBySidebar(page, TEAM)
  await page.getByRole('button', { name: 'テンプレート作成' }).click()
  const d = dialog(page)
  await d.getByPlaceholder('新メンバー向けオンボーディング').fill(name)
  await d.locator('textarea[maxlength="500"]').fill('説明文A')
  await d.locator('textarea[maxlength="1000"]').first().fill('歓迎文A\n2行目')
  await fillNumber(d.getByPlaceholder('未設定').nth(0), '10')
  await fillNumber(d.getByPlaceholder('未設定').nth(1), '3')
  const steps = d.locator('[data-step]')
  for (const [i, title] of ['手順あ', '手順い', '手順う'].entries()) {
    await d.getByRole('button', { name: 'ステップ追加' }).click()
    await steps.nth(i).getByRole('textbox', { name: 'ステップのタイトル' }).fill(title)
  }
  await selectType(page, steps.nth(1), 'URL確認')
  await steps.nth(1).getByRole('textbox', { name: '参照URL' }).fill('https://example.com/rule')
  await steps.nth(1).getByRole('textbox', { name: 'ステップの説明' }).fill('規約を読む')
  await steps.nth(2).getByRole('button', { name: '上へ移動' }).click() // あ,う,い
  await submit(page, '作成')

  const id = one(`select id from onboarding_templates where name=${q(name)} and deleted_at is null`)
  expect(id).not.toBeNull()
  const dbSteps = () => sql(`select title,step_type,ifnull(reference_url,'NULL') from onboarding_template_steps where template_id=${id} order by sort_order`)
  const dbHead = () => sql(`select ifnull(welcome_message,'NULL'),ifnull(deadline_days,'NULL'),ifnull(reminder_days_before,'NULL'),ifnull(description,'NULL') from onboarding_templates where id=${id}`)[0]
  expect(dbSteps()).toEqual([['手順あ', 'MANUAL', 'NULL'], ['手順う', 'MANUAL', 'NULL'], ['手順い', 'URL', 'https://example.com/rule']])
  expect(dbHead()).toEqual(['歓迎文A\\n2行目', '10', '3', '説明文A'])

  // 再読込して編集。値が残っていること
  await page.reload()
  await waitForHydration(page)
  await row(page, name).getByRole('button', { name: 'テンプレート編集' }).click()
  await expect(d.getByPlaceholder('新メンバー向けオンボーディング')).toHaveValue(name)
  await expect(d.locator('textarea[maxlength="500"]')).toHaveValue('説明文A')
  await expect(d.locator('textarea[maxlength="1000"]').first()).toHaveValue('歓迎文A\n2行目')
  await expect(d.getByPlaceholder('未設定').nth(0)).toHaveValue('10')
  await expect(d.getByPlaceholder('未設定').nth(1)).toHaveValue('3')
  await expect(steps.nth(2).getByRole('textbox', { name: '参照URL' })).toHaveValue('https://example.com/rule')
  await expect(steps.nth(2).getByRole('textbox', { name: 'ステップの説明' })).toHaveValue('規約を読む')
  await steps.nth(2).getByRole('textbox', { name: 'ステップの説明' }).fill('規約を最後まで読む')
  await steps.nth(0).getByRole('button', { name: '下へ移動' }).click() // う,あ,い
  await submit(page, '更新')
  expect(one(`select description from onboarding_template_steps where template_id=${id} and title='手順い'`)).toBe('規約を最後まで読む')
  expect(dbSteps().map((s) => s[0])).toEqual(['手順う', '手順あ', '手順い'])
  expect(dbSteps()[2]![2]).toBe('https://example.com/rule')
  expect(dbHead()).toEqual(['歓迎文A\\n2行目', '10', '3', '説明文A'])

  // 期限とリマインドを空に戻す
  await row(page, name).getByRole('button', { name: 'テンプレート編集' }).click()
  await fillNumber(d.getByPlaceholder('未設定').nth(0), '')
  await fillNumber(d.getByPlaceholder('未設定').nth(1), '')
  await submit(page, '更新')
  expect(dbHead()).toEqual(['歓迎文A\\n2行目', 'NULL', 'NULL', '説明文A'])
  await page.reload()
  await waitForHydration(page)
  await row(page, name).getByRole('button', { name: 'テンプレート編集' }).click()
  await expect(d.getByPlaceholder('未設定').nth(0)).toHaveValue('')
  await d.getByRole('button', { name: 'キャンセル' }).click()

  await activateByUi(page, name)
  await page.reload()
  await waitForHydration(page)
  await expect(row(page, name).getByText('有効', { exact: true })).toBeVisible()
  expect(one(`select status from onboarding_templates where id=${id}`)).toBe('ACTIVE')
  await close(page, U.admin)
})

test('1-組織: サイドバーから入り、作成・有効化', async ({ browser }) => {
  const name = `e2e1538 組織 ${sfx}`
  const page = await openAs(browser, U.admin)
  await openAdminBySidebar(page, ORG)
  await page.getByRole('button', { name: 'テンプレート作成' }).click()
  const d = dialog(page)
  await d.getByPlaceholder('新メンバー向けオンボーディング').fill(name)
  await d.getByRole('button', { name: 'ステップ追加' }).click()
  await d.getByRole('textbox', { name: 'ステップのタイトル' }).fill('組織の手順')
  await submit(page, '作成')
  await activateByUi(page, name)
  await page.reload()
  await waitForHydration(page)
  await expect(row(page, name).getByText('有効', { exact: true })).toBeVisible()
  expect(sql(`select status,scope_type,scope_id from onboarding_templates where name=${q(name)}`)).toEqual([['ACTIVE', 'ORGANIZATION', '1']])
  await close(page, U.admin)
})

// ── 2. プリセット5種: 作成→有効化→加入→全ステップ完了 ────────────────
const PRESETS = [
  { name: 'スポーツチーム新メンバー向け', steps: 5, clearWelcome: true },
  { name: 'マンション管理組合新住民向け', steps: 5, clearWelcome: false },
  { name: 'ビジネスチーム新メンバー向け', steps: 4, clearWelcome: false },
  { name: '医療チーム新スタッフ向け', steps: 5, clearWelcome: false },
  { name: '教育機関新メンバー向け', steps: 5, clearWelcome: false },
]
for (const [index, preset] of PRESETS.entries()) {
  test(`2-プリセット「${preset.name}」を画面で作成し、新メンバーが最後まで完了する`, async ({ browser }) => {
    const joiner = JOINERS[index]!
    const admin = await openAs(browser, U.admin)
    await visit(admin, `/teams/${TEAM.slug}/onboarding`)
    await admin.getByRole('button', { name: 'テンプレート作成' }).click()
    await dialog(admin).getByRole('button', { name: preset.name }).click()
    const welcome = dialog(admin).locator('textarea[maxlength="1000"]').first()
    await expect(welcome).not.toHaveValue('')
    const welcomeText = await welcome.inputValue()
    if (preset.clearWelcome) await welcome.fill('')
    await expect(dialog(admin).locator('[data-step]')).toHaveCount(preset.steps)
    await submit(admin, '作成')
    const tid = one(`select id from onboarding_templates where name=${q(preset.name)} and deleted_at is null and created_at >= ${q(runStartedAt)}`)
    expect(one(`select ifnull(welcome_message,'NULL') from onboarding_templates where id=${tid}`)).toBe(preset.clearWelcome ? 'NULL' : welcomeText)
    await activateByUi(admin, preset.name)
    await close(admin, U.admin)

    await joinByUi(browser, TEAM, joiner)
    await waitProgress(joiner, TEAM)
    const titles = sql(`select title from onboarding_template_steps where template_id=${tid} order by sort_order`).map((r) => r[0]!)

    const page = await openAs(browser, joiner)
    await visit(page, '/my/onboarding')
    const c = card(page, preset.name)
    await expect(c.getByText('チーム: FC東京U-18（テスト）')).toBeVisible()
    if (preset.clearWelcome) await expect(c.getByText(welcomeText)).toHaveCount(0)
    else await expect(c.getByText(welcomeText)).toBeVisible()
    for (const title of titles) await expect(c.getByText(title, { exact: true })).toBeVisible()
    await expect(c.getByText(`0 / ${preset.steps} ステップ完了`)).toBeVisible()
    await expect(c.getByRole('button', { name: '完了にする' })).toHaveCount(0)
    await expect(c.getByText('前のステップを終えると進めます')).toHaveCount(preset.steps - 1)

    // プロフィール: 画面から画像を登録すると自動で完了する
    await c.getByRole('link', { name: 'プロフィール設定を開く' }).click()
    await expect(page).toHaveURL(/\/settings\/profile$/)
    await expect(page.getByText('画像を変更')).toBeVisible()
    await page.locator('input[type="file"][accept="image/*"]').setInputFiles({ name: 'face.png', mimeType: 'image/png', buffer: PNG })
    await expect(page.getByText('アバターを更新しました')).toBeVisible()
    await expect.poll(() => progressRows(uid(joiner), TEAM)[0]![3], { timeout: 20_000 }).toBe('1')
    await visit(page, '/my/onboarding')

    for (let done = 1; done < preset.steps; done++) {
      await expect(c.getByText(`${done} / ${preset.steps} ステップ完了`)).toBeVisible()
      await expect(c.getByText('前のステップを終えると進めます')).toHaveCount(preset.steps - done - 1)
      await expect(c.getByRole('button', { name: '完了にする' })).toHaveCount(1)
      await c.getByRole('button', { name: '完了にする' }).click()
    }
    await expect(c.getByText(`${preset.steps} / ${preset.steps} ステップ完了`)).toBeVisible()
    await page.reload()
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: '完了済み' })).toBeVisible()
    await expect(c.getByText('完了', { exact: true })).toBeVisible()
    await page.screenshot({ path: `${SHOTS}/preset-${index + 1}-completed.png`, fullPage: true })
    expect(progressRows(uid(joiner), TEAM).map((r) => r.slice(2))).toEqual([['COMPLETED', String(preset.steps), String(preset.steps)]])
    await close(page, joiner)
  })
}

// ── 3. 加入・再加入・サポーター・組織 ──────────────────────────────
test('3-招待の画面から加入→退会（画面）→再加入で進捗は1件のまま', async ({ browser }) => {
  const joiner = JOINERS[5]!
  await seedTemplate(TEAM, `e2e1538 加入 ${sfx}`, [{ title: '一' }])
  await joinByUi(browser, TEAM, joiner)
  await waitProgress(joiner, TEAM)
  const first = progressRows(uid(joiner), TEAM)[0]![0]

  const page = await openAs(browser, joiner)
  await visit(page, `/teams/${TEAM.slug}`)
  await page.getByTestId('team-leave-button').click()
  await dialog(page).getByRole('button', { name: '退出', exact: false }).click()
  await expect(page).toHaveURL(/\/dashboard/)
  await close(page, joiner)
  expect(one(`select count(*) from memberships where user_id=${uid(joiner)} and scope_type='TEAM' and scope_id=1 and left_at is null`)).toBe('0')

  await joinByUi(browser, TEAM, joiner)
  await settle()
  expect(progressRows(uid(joiner), TEAM).map((r) => r[0])).toEqual([first])
})

test('3-サポーターとしての招待加入では進捗が作られない', async ({ browser }) => {
  const joiner = JOINERS[6]!
  await seedTemplate(TEAM, `e2e1538 サポ ${sfx}`, [{ title: '一' }])
  await seedTemplate(ORG, `e2e1538 サポ組織 ${sfx}`, [{ title: '一' }])
  await joinByUi(browser, TEAM, joiner, ROLE_SUPPORTER)
  await joinByUi(browser, ORG, joiner, ROLE_SUPPORTER)
  await settle()
  expect(progressRows(uid(joiner), TEAM)).toEqual([])
  expect(progressRows(uid(joiner), ORG)).toEqual([])
})

test('3-組織への招待加入でも進捗が1件作られ、本人の画面に組織名が出る', async ({ browser }) => {
  const joiner = JOINERS[7]!
  const name = `e2e1538 組織加入 ${sfx}`
  await seedTemplate(ORG, name, [{ title: '組織の一歩' }])
  await joinByUi(browser, ORG, joiner)
  await waitProgress(joiner, ORG)
  await settle()
  expect(progressRows(uid(joiner), ORG)).toHaveLength(1)
  const page = await openAs(browser, joiner)
  await visit(page, '/my/onboarding')
  const orgName = one('select name from organizations where id=1')!
  await expect(card(page, name).getByText(`組織: ${orgName}`)).toBeVisible()
  await card(page, name).getByRole('button', { name: '完了にする' }).click()
  await expect(card(page, name).getByText('1 / 1 ステップ完了')).toBeVisible()
  expect(progressRows(uid(joiner), ORG)[0]![2]).toBe('COMPLETED')
  await close(page, joiner)
})

// ── 4. メンバーの画面 ───────────────────────────────────────────
test('4-ロック案内・完了ボタンの連打', async ({ browser }) => {
  const ordered = `e2e1538 順序 ${sfx}`
  const tid = await seedTemplate(TEAM, ordered, [{ title: '最初' }, { title: '次' }, { title: '最後' }], true, {
    isOrderEnforced: true, welcomeMessage: 'ようこそ連打確認',
  })
  insertProgress(tid, uid(U.member), TEAM, 3)
  const page = await openAs(browser, U.member)
  await visit(page, '/my/onboarding')
  const c = card(page, ordered)
  await expect(c.getByText('ようこそ連打確認')).toBeVisible()
  await expect(c.getByText('前のステップを終えると進めます')).toHaveCount(2)
  await expect(c.getByRole('button', { name: '完了にする' })).toHaveCount(1)
  const posts: number[] = []
  page.on('response', (r) => {
    if (r.request().method() === 'POST' && r.url().includes('/complete')) posts.push(r.status())
  })
  await c.getByRole('button', { name: '完了にする' }).dblclick()
  await expect(c.getByText('1 / 3 ステップ完了')).toBeVisible()
  await settle()
  await expect(c.getByText('1 / 3 ステップ完了')).toBeVisible()
  await expect(page.getByText('ステップの完了に失敗しました')).toHaveCount(0)
  const pid = progressRows(uid(U.member), TEAM)[0]![0]
  expect(one(`select count(*) from onboarding_step_completions where progress_id=${pid}`), `POST=${posts.join(',')}`).toBe('1')
  expect(progressRows(uid(U.member), TEAM)[0]![3]).toBe('1')
  await close(page, U.member)
})

for (const width of [1280, 360]) {
  test(`4-導線: メンバーがダッシュボードから画面の操作だけで /my/onboarding へ行ける（幅${width}）`, async ({ browser }) => {
    const name = `e2e1538 導線 ${sfx}`
    const tid = await seedTemplate(TEAM, name, [{ title: '一' }])
    insertProgress(tid, uid(U.member), TEAM, 1)
    const page = await openAs(browser, U.member, { width })
    await visit(page, '/dashboard')
    const myPage = page.locator('a[href="/my"]:visible')
    if ((await myPage.count()) === 0 && width === 360) {
      await page.locator('header button.md\\:hidden').first().click()
    }
    await expect(myPage.first(), 'マイページへの入口').toBeVisible()
    await myPage.first().click()
    await expect(page).toHaveURL(/\/my$/)
    await page.screenshot({ path: `${SHOTS}/nav-my-${width}.png`, fullPage: true })
    await page.getByText('オンボーディング', { exact: true }).last().click()
    await expect(page).toHaveURL(/\/my\/onboarding$/)
    await expect(card(page, name)).toBeVisible()
    await close(page, U.member)
  })
}

// ── 5. 管理者の進捗一覧 ─────────────────────────────────────────
test('5-実名と進捗が出て、21人以上をページ送りし、状態で絞り込める', async ({ browser }) => {
  const tid = await seedTemplate(TEAM, `e2e1538 一覧 ${sfx}`, [{ title: '一' }, { title: '二' }])
  const users = sql(`select id from users where id between 3 and 27 order by id`).map((r) => Number(r[0]))
  expect(users.length).toBe(25)
  // 古いほど後ろ。id=3〜5 が完了、6〜7 がスキップ、残り20件が進行中
  users.forEach((u, i) => insertProgress(tid, u, TEAM, 2, i < 3 ? 'COMPLETED' : i < 5 ? 'SKIPPED' : 'IN_PROGRESS', i + 1))
  const page = await openAs(browser, U.admin)
  await visit(page, `/teams/${TEAM.slug}/onboarding`)
  await page.getByRole('tab', { name: 'メンバー進捗' }).click()
  const rows = page.locator('.p-datatable-tbody:visible tr')
  await expect(rows).toHaveCount(20)
  await expect(page.getByText('（名前を表示できないメンバー）')).toHaveCount(0)
  await expect(rows.first()).toContainText(/E2Eユーザー\s*一般/)
  await expect(rows.first()).toContainText('2/2')
  await page.screenshot({ path: `${SHOTS}/progress-page1.png`, fullPage: true })
  await page.getByRole('button', { name: /^(Next Page|次のページ)$/ }).click()
  await expect(rows).toHaveCount(5)
  await expect(rows.last()).toContainText('藤田')
  await page.getByRole('button', { name: '完了', exact: true }).click()
  await expect(rows).toHaveCount(3)
  await expect(rows.filter({ hasText: '完了' })).toHaveCount(3)
  await page.getByRole('button', { name: 'スキップ', exact: true }).click()
  await expect(rows).toHaveCount(2)
  await page.getByRole('button', { name: '進行中', exact: true }).click()
  await expect(rows).toHaveCount(20)
  await page.getByRole('button', { name: 'すべて', exact: true }).click()
  await expect(rows).toHaveCount(20)
  await close(page, U.admin)
})

// ── 6. 権限 ─────────────────────────────────────────────────────
const DENIED: [string, string, Scope[]][] = [
  ['MEMBER', U.member, [TEAM, ORG]],
  ['SUPPORTER', U.supporter, [TEAM, ORG]],
  ['部外者', U.outsider, [TEAM, ORG]],
  ['他チームADMIN', U.team2Admin, [TEAM, ORG]],
  ['SYSTEM_ADMIN', U.operator, [TEAM, ORG]],
]
for (const [label, email, scopes] of DENIED) {
  test(`6-${label}: 管理画面の URL 直打ちは操作できず、サイドバーにも入口が無い`, async ({ browser }) => {
    const names = { TEAM: `e2e1538 秘密T ${sfx}`, ORGANIZATION: `e2e1538 秘密O ${sfx}` }
    await seedTemplate(TEAM, names.TEAM, [{ title: '一' }])
    await seedTemplate(ORG, names.ORGANIZATION, [{ title: '一' }])
    const page = await openAs(browser, email)
    for (const scope of scopes) {
      await visit(page, `/${scope.kind}/${scope.slug}/onboarding`)
      await page.waitForLoadState('networkidle')
      await expect(page.getByTestId('scope-not-found')).toBeVisible()
      await page.screenshot({ path: `${SHOTS}/denied-${label}-${scope.type}.png`, fullPage: true })
      const main = (await page.locator('main').first().innerText()).replace(/\s+/g, ' ')
      appendFileSync(`${SHOTS}/denied.txt`, `${label} ${scope.type}: ${new URL(page.url()).pathname} :: ${main.slice(0, 400)}\n`)
      await expect(page.getByRole('button', { name: 'テンプレート作成' })).toHaveCount(0)
      await expect(page.getByText(names[scope.type])).toHaveCount(0)
      // サイドバー
      await visit(page, `/${scope.kind}/${scope.slug}`)
      await page.waitForLoadState('networkidle')
      const toggle = page.getByTestId('scope-sidebar-toggle')
      if (await toggle.isVisible()) {
        await toggle.click()
        const drawer = page.locator('.p-drawer')
        await expect(drawer).toBeVisible()
        // メニューの読み込みが終わるまで待つ。サポーターは項目が 0 件のこともあり、そのときは空の案内が出る（CMP-261226-0029）
        const loaded = label === 'SUPPORTER'
          ? drawer.locator('nav a').or(drawer.getByTestId('scope-sidebar-empty'))
          : drawer.locator('nav a')
        await expect(loaded.first()).toBeAttached()
        await expect(drawer.locator(`a[href="/${scope.kind}/${scope.slug}/onboarding"]`)).toHaveCount(0)
      }
    }
    await close(page, email)
  })
}

test('6-他人の進捗 ID は 404、管理 API は拒否', async () => {
  const tid = await seedTemplate(TEAM, `e2e1538 IDOR ${sfx}`, [{ title: '一' }])
  insertProgress(tid, uid(U.member), TEAM, 1)
  const pid = progressRows(uid(U.member), TEAM)[0]![0]
  const sid = one(`select id from onboarding_template_steps where template_id=${tid}`)
  const got: Record<string, number> = {}
  for (const email of [U.supporter, U.outsider, U.team2Admin, U.operator, U.admin]) {
    const who = email.split('@')[0]!
    got[`${who} GET me`] = (await api.get(`/api/v1/onboarding/progresses/me/${pid}`, { headers: auth(email) })).status()
    got[`${who} complete me`] = (await api.post(`/api/v1/onboarding/progresses/me/${pid}/steps/${sid}/complete`, { headers: auth(email) })).status()
  }
  expect(got).toEqual(Object.fromEntries(Object.keys(got).map((k) => [k, 404])))
  for (const email of [U.member, U.supporter, U.outsider, U.team2Admin, U.operator]) {
    const statuses = [
      (await api.get(`/api/v1/onboarding/progresses/${pid}`, { headers: auth(email) })).status(),
      (await api.post(`/api/v1/onboarding/progresses/${pid}/skip`, { headers: auth(email) })).status(),
      (await api.get(`/api/v1/teams/1/onboarding/progresses`, { headers: auth(email) })).status(),
      (await api.post(`/api/v1/onboarding/templates/${tid}/archive`, { headers: auth(email) })).status(),
    ]
    for (const s of statuses) expect([403, 404], `${email}: ${statuses.join(',')}`).toContain(s)
  }
  expect(progressRows(uid(U.member), TEAM)[0]!.slice(2)).toEqual(['IN_PROGRESS', '0', '1'])
})

// ── 7. 完了記録のあるテンプレートの削除 ───────────────────────────
test('7-完了記録のあるアーカイブ済みテンプレートを削除できる', async () => {
  const tid = await seedTemplate(TEAM, `e2e1538 削除 ${sfx}`, [{ title: '一' }])
  insertProgress(tid, uid(U.member), TEAM, 1)
  const pid = progressRows(uid(U.member), TEAM)[0]![0]
  const sid = one(`select id from onboarding_template_steps where template_id=${tid}`)
  expect((await api.post(`/api/v1/onboarding/progresses/me/${pid}/steps/${sid}/complete`, { headers: auth(U.member) })).status()).toBe(200)
  expect((await api.post(`/api/v1/onboarding/templates/${tid}/archive`, { headers: auth(U.admin) })).status()).toBe(200)
  const del = await api.delete(`/api/v1/onboarding/templates/${tid}`, { headers: auth(U.admin) })
  expect([200, 204], await del.text()).toContain(del.status())
  expect(one(`select deleted_at is not null from onboarding_templates where id=${tid}`)).toBe('1')
  const mine = await api.get('/api/v1/onboarding/progresses/me', { headers: auth(U.member) })
  expect(mine.status()).toBe(200)
})

// ── 8. 6言語・幅 ────────────────────────────────────────────────
/** はみ出し（横スクロール）と、画面外にはみ出た操作要素を返す。 */
async function overflow(page: Page, rootSelector: string) {
  return page.evaluate((selector) => {
    const vw = document.documentElement.clientWidth
    const out: string[] = []
    if (document.documentElement.scrollWidth > vw + 1) out.push(`document ${document.documentElement.scrollWidth}>${vw}`)
    for (const root of document.querySelectorAll(selector)) {
      for (const el of root.querySelectorAll<HTMLElement>('button, input, textarea, h1, h2, h3, a, .p-select, .p-badge, .p-selectbutton')) {
        const r = el.getBoundingClientRect()
        if (!r.width || el.closest('.p-datatable-table-container, .p-tablist')) continue
        if (r.right > vw + 1 || r.left < -1) out.push(`${el.tagName} "${(el.textContent || el.getAttribute('aria-label') || '').trim().slice(0, 30)}" ${Math.round(r.left)}..${Math.round(r.right)}>${vw}`)
      }
    }
    return out
  }, rootSelector)
}

for (const locale of ['ja', 'en', 'zh', 'ko', 'es', 'de']) {
  test(`8-${locale}: 管理画面・作成ダイアログ・/my/onboarding に生キー・日本語混入・横はみ出しが無い`, async ({ browser }) => {
    const name = `L10N ${sfx}`
    const tid = await seedTemplate(TEAM, name, [
      { title: 'Alpha' }, { title: 'Beta', stepType: 'PROFILE_COMPLETION' }, { title: 'Gamma', stepType: 'URL', referenceUrl: 'https://example.com' },
    ], true, { isOrderEnforced: true, welcomeMessage: 'Welcome', deadlineDays: 7 })
    insertProgress(tid, uid(U.member), TEAM, 3)
    const presetNames = PRESETS.map((p) => p.name)
    const faults: string[] = []
    const inspect = async (page: Page, label: string, selector: string) => {
      const text = (await page.locator(selector).allInnerTexts()).join('\n')
      const keys = text.match(/\b(onboarding|button|common|teamSidebar|label)\.[A-Za-z_.]+/g)
      if (keys) faults.push(`${label} 生キー: ${keys.join(',')}`)
      if (locale !== 'ja') {
        let rest = text
        for (const data of ['FC東京U-18（テスト）', 'E2Eユーザー 一般', ...presetNames]) rest = rest.split(data).join('')
        const ja = rest.split('\n').filter((l) => /[ぁ-んァ-ヶ]/.test(l))
        if (ja.length) faults.push(`${label} 日本語混入: ${ja.slice(0, 5).join(' / ')}`)
      }
      const o = await overflow(page, selector)
      if (o.length) faults.push(`${label} はみ出し: ${o.slice(0, 6).join(' | ')}`)
    }
    for (const width of [1280, 360]) {
      const admin = await openAs(browser, U.admin, { locale, width })
      await visit(admin, `/teams/${TEAM.slug}/onboarding`)
      await expect(row(admin, name)).toBeVisible()
      await expect.poll(() => admin.evaluate(() => document.documentElement.lang)).toContain(locale)
      const root = 'div.mx-auto.max-w-6xl'
      await admin.screenshot({ path: `${SHOTS}/${locale}-${width}-admin.png`, fullPage: true })
      await inspect(admin, `${width} 管理`, root)
      await admin.locator(`${root} [role=tab]`).nth(1).click()
      await expect(admin.locator(`${root} .p-datatable:visible tbody tr`).first()).toBeVisible()
      await admin.screenshot({ path: `${SHOTS}/${locale}-${width}-progress.png`, fullPage: true })
      await inspect(admin, `${width} 進捗一覧`, root)
      await admin.locator(`${root} [role=tab]`).nth(0).click()
      await admin.locator(`${root} button:has(.pi-plus):visible`).first().click()
      await expect(dialog(admin)).toBeVisible()
      await dialog(admin).locator('button:has(.pi-plus)').click()
      await admin.waitForTimeout(500)
      await admin.screenshot({ path: `${SHOTS}/${locale}-${width}-dialog-top.png` })
      await inspect(admin, `${width} ダイアログ`, '[role=dialog]')
      await dialog(admin).locator('[data-step]').last().scrollIntoViewIfNeeded()
      await admin.screenshot({ path: `${SHOTS}/${locale}-${width}-dialog-bottom.png` })
      await close(admin, U.admin)

      const mine = await openAs(browser, U.member, { locale, width })
      await visit(mine, '/my/onboarding')
      await expect(card(mine, name)).toBeVisible()
      await expect.poll(() => mine.evaluate(() => document.documentElement.lang)).toContain(locale)
      await mine.screenshot({ path: `${SHOTS}/${locale}-${width}-mine.png`, fullPage: true })
      await inspect(mine, `${width} マイ`, 'div.mx-auto.max-w-3xl')
      await close(mine, U.member)
    }
    expect(faults).toEqual([])
  })
}

/** 表のセルのうち、1 行あたり 2 文字未満まで潰れて縦書きのようになっているもの。 */
async function crushedCells(page: Page) {
  return page.evaluate(() => {
    const out: string[] = []
    for (const cell of document.querySelectorAll<HTMLElement>('.p-datatable th, .p-datatable tbody td')) {
      const text = cell.innerText.trim()
      if (!cell.offsetParent || text.length < 4) continue
      const range = document.createRange()
      range.selectNodeContents(cell)
      const lines = new Set([...range.getClientRects()].filter((r) => r.width > 0 && r.height > 8 && r.height < 40).map((r) => Math.round(r.top / 8))).size
      if (lines >= 3 && text.length / lines < 2) out.push(`「${text}」が ${lines} 行`)
    }
    return out
  })
}

for (const width of [360, 768]) test(`8-幅${width}: 名前が長くても、管理画面の表の見出し・氏名が1文字ずつ縦に潰れない`, async ({ browser }) => {
  const name = `L10N ${sfx} ${'あ'.repeat(80)}`
  const tid = await seedTemplate(TEAM, name, [{ title: 'Alpha' }])
  insertProgress(tid, uid(U.member), TEAM, 1)
  const page = await openAs(browser, U.admin, { width })
  await visit(page, `/teams/${TEAM.slug}/onboarding`)
  await expect(row(page, name)).toBeVisible()
  await page.screenshot({ path: `${SHOTS}/crushed-templates-${width}.png`, fullPage: true })
  const templates = await crushedCells(page)
  await page.getByRole('tab', { name: 'メンバー進捗' }).click()
  await expect(page.locator('.p-datatable-tbody:visible tr').first()).toContainText('E2Eユーザー')
  await page.screenshot({ path: `${SHOTS}/crushed-progress-${width}.png`, fullPage: true })
  const progresses = await crushedCells(page)
  await close(page, U.admin)
  expect({ templates, progresses }).toEqual({ templates: [], progresses: [] })
})
