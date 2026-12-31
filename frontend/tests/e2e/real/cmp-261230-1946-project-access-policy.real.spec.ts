/**
 * プロジェクトの可否 — 実機 E2E（CMP-261230-1946）
 *
 * 期待値は docs/security/project_access_policy_design.md §2 の表と断り方から作る。食い違いが出ても実装へ寄せない。
 * 画面の操作は画面から行い、再読込後と DB の両方を見る。API の照合は実際のログインの認証で直接叩き、
 * 拒まれたときに DB の行が変わらないことまで見る。API・SQL のその他の用途は前提データの作成・後始末だけ。
 *
 * 実行（使い捨ての DB を使うこと）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   N1P1_MYSQL_CONTAINER=<MySQL コンテナ> N1P1_VALKEY_CONTAINER=<Valkey コンテナ> \
 *   SHOT_DIR=<リポジトリ外の保存先> npx playwright test --config=playwright-cmp261230-1946.config.ts
 */
import path from 'node:path'
import { expect, test, type Browser, type BrowserContext, type Locator, type Page } from '@playwright/test'
import { API, FE, RUN, apiAs, createActor, createOrg, createTeam, gotoAndHydrate, must, openAs, refreshActorToken, sql, type Actor, type ApiBody } from './helpers/n1p1-world'
import { LEDGER, seedTodo, teardownWorld, withPaths, type SeedTodo, type SharedScopeType, type TodoScope } from './helpers/cmp261227-0056-world'
import { PERSONAL_PROJECTS, buildPolicyWorld, join, purgeRows, seedProject, type PolicyWorld } from './helpers/cmp261230-1248-world'

const SCOPES: [string, SharedScopeType][] = [['チーム', 'TEAM'], ['組織', 'ORGANIZATION']]
const VIEWPORTS = { pc: { width: 1280, height: 900 }, phone: { width: 390, height: 844 } }
type Device = keyof typeof VIEWPORTS
const DEVICES = Object.keys(VIEWPORTS) as Device[]
type Visibility = 'PUBLIC' | 'MEMBERS_ONLY'

let world: PolicyWorld
/** SYSTEM_ADMIN（どのチーム・組織にも入っていない）。 */
let sysadmin: Actor
/** 非公開チーム。world.supporter がサポーター、world.outsider は部外者。 */
let privateTeam: TodoScope
/** L-1 で状態を変えるチーム・組織。 */
const extraScopes: Record<SharedScopeType, TodoScope[]> = { TEAM: [], ORGANIZATION: [] }
/** ログインは1人1回にする（ログインの回数制限に当てない）。 */
const contexts = new Map<string, BrowserContext>()
let opened: Page[] = []
/** 5xx・未捕捉の例外・検証用以外の接続先。 */
let problems: string[] = []

const scopeOf = (type: SharedScopeType): TodoScope => (type === 'TEAM' ? world.team : world.org)
const otherScopeOf = (type: SharedScopeType): TodoScope => (type === 'TEAM' ? world.otherTeam : world.otherOrg)
const aggregateOf = (type: SharedScopeType) => `/api/v1/me/${type === 'TEAM' ? 'team' : 'org'}-projects`
const projectsApi = (scope: TodoScope) => `${scope.api}/projects`

async function call(actor: Actor | null, method: string, url: string, body?: unknown): Promise<{ status: number; body: ApiBody }> {
  const result = await apiAs(actor, method, url, body)
  if (result.status >= 500) problems.push(`${result.status} ${method} ${url} ${JSON.stringify(result.body)}`)
  return result
}

// ── 前提データと DB の照合 ─────────────────────────────────────────────

interface Seed {
  id: number
  title: string
  /** 完了済みの節目。 */
  done: number
  /** 未完了の節目（TODO を2件持つ）。 */
  first: number
  /** first が未完了のあいだ、ゲートを初期化するとロックされる節目。 */
  second: number
  todos: SeedTodo[]
}
/** 節目を3つ持つプロジェクトを管理者（個人なら持ち主）が作り、作成者を author に付け替える（この変更より前に作られたデータの再現）。 */
async function seed(owner: Actor, scope: TodoScope | null, visibility?: Visibility, author = owner): Promise<Seed> {
  const api = scope ? `${scope.api}/projects` : PERSONAL_PROJECTS
  const { id, title, milestoneId } = await seedProject(owner, api, visibility)
  const milestone = async (name: string, sortOrder: number) =>
    (await must(owner, 'POST', `${api}/${id}/milestones`, { title: `${name} ${RUN}`, sortOrder })).data.id as number
  const first = await milestone('途中の節目', 1)
  const second = await milestone('次の節目', 2)
  await must(owner, 'PATCH', `${api}/${id}/milestones/${milestoneId}/complete`)
  const todos = [
    await seedTodo(owner, scope, '企画の仕事A', { projectId: id, milestoneId: first }),
    await seedTodo(owner, scope, '企画の仕事B', { projectId: id, milestoneId: first }),
  ]
  if (author !== owner) sql(`UPDATE projects SET created_by=${author.id} WHERE id=${id};`)
  return { id, title, done: milestoneId, first, second, todos }
}
/** second をロックする。組織にはゲートの API が無い。 */
const lockGate = (owner: Actor, base: string, project: Seed) => must(owner, 'PATCH', `${base}/${project.id}/milestones/${project.first}/initialize-gate`)

/** プロジェクトに関わる行の全列。「DB が変わっていない」ことの照合に使う。 */
const snapshot = (...projects: { id: number }[]): string => {
  const ids = projects.map(project => project.id).join(',')
  return sql(`SELECT * FROM projects WHERE id IN (${ids}) ORDER BY id; SELECT '--';
    SELECT * FROM project_milestones WHERE project_id IN (${ids}) ORDER BY id; SELECT '--';
    SELECT * FROM todos WHERE project_id IN (${ids}) ORDER BY id;`)
}
const scopeRows = (type: string, scopeId: number) => sql(`SELECT COUNT(*) FROM projects WHERE scope_type='${type}' AND scope_id=${scopeId};`)
/** 進行中で、見られる公開範囲の件数。一覧の total の期待値。 */
const activeRows = (scope: TodoScope, publicOnly: boolean) => Number(sql(`SELECT COUNT(*) FROM projects WHERE scope_type='${scope.type}'
  AND scope_id=${scope.numericId} AND status='ACTIVE' AND deleted_at IS NULL${publicOnly ? ` AND visibility='PUBLIC'` : ''};`))
const projectColumn = (id: number, column: string) => sql(`SELECT ${column} FROM projects WHERE id=${id};`)
const milestoneColumn = (id: number, column: string) => sql(`SELECT ${column} FROM project_milestones WHERE id=${id};`)
/** その節目を名指しする監査の件数。 */
const auditRows = (milestoneId: number) => Number(sql(`SELECT COUNT(*) FROM audit_logs WHERE event_type LIKE 'MILESTONE%'
  AND (JSON_EXTRACT(metadata, '$.milestoneId')=${milestoneId} OR JSON_CONTAINS(metadata, '${milestoneId}', '$.affectedMilestoneIds'));`))

// ── 画面の補助 ───────────────────────────────────────────────────────

async function openPage(browser: Browser, actor: Actor, device: Device): Promise<Page> {
  let context = contexts.get(actor.email)
  if (!context) {
    const session = await openAs(browser, actor)
    context = session.context
    // ログイン状態の復元は次の遷移で行われる。以後のタブは同じ保存領域を使う
    await session.page.goto(`${FE}/robots.txt`)
    await session.page.close()
    contexts.set(actor.email, context)
  }
  const page = await context.newPage()
  opened.push(page)
  watch(page)
  await page.setViewportSize(VIEWPORTS[device])
  return page
}
function watch(page: Page): void {
  page.on('pageerror', error => problems.push(`pageerror ${page.url()} ${error.message}`))
  page.on('response', (response) => {
    if (response.status() >= 500) problems.push(`${response.status()} ${response.request().method()} ${response.url()}`)
  })
  page.on('request', (request) => {
    const url = new URL(request.url())
    if (url.pathname.startsWith('/api/v1/') && ![new URL(API).origin, new URL(FE).origin].includes(url.origin)) problems.push(`想定外の接続先 ${request.url()}`)
  })
}
/** 操作し、その操作で画面が送った要求の応答を確かめる。 */
async function during(page: Page, method: string, pathname: string, status: number, action: () => Promise<unknown>): Promise<void> {
  const [response] = await Promise.all([
    page.waitForResponse(r => r.request().method() === method && new URL(r.url()).pathname === pathname, { timeout: 60_000 }),
    action(),
  ])
  expect(response.status(), `${method} ${response.url()}`).toBe(status)
}
async function shot(page: Page, name: string): Promise<void> {
  if (process.env.SHOT_DIR) await page.screenshot({ path: path.join(process.env.SHOT_DIR, `1946-${name}.png`), fullPage: true })
}
/** アイコンの字形が名前に混ざるため、見えている文字で引く。 */
const buttonByText = (root: Page | Locator, text: string): Locator =>
  root.getByRole('button').filter({ hasText: new RegExp(`^\\s*${text}\\s*$`) })
const heading = (page: Page, title: string) => page.getByRole('heading', { name: title, exact: true })
/** 本文のカード（一覧のプロジェクト・詳細のマイルストーン）のうち、その題名を持つもの。 */
const card = (page: Page, title: string) => page.locator('.cursor-pointer').filter({ has: page.getByRole('heading', { name: title, exact: true }) })
const milestoneCard = (page: Page, title: string) => page.locator('div.rounded-xl').filter({ has: page.getByText(title, { exact: true }) })
const milestoneCheck = (page: Page, title: string) => page.getByRole('checkbox', { name: `「${title}」の完了` })
const confirmDelete = (page: Page) => buttonByText(page.getByRole('alertdialog'), '削除')
const loadDetail = (page: Page, api: string, pathname: string) => during(page, 'GET', api, 200, () => gotoAndHydrate(page, pathname))
const expectNoSideScroll = async (page: Page) =>
  expect(await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth), '横にはみ出さない').toBeLessThanOrEqual(0)

/** 変更の入口が1つも無いこと。権限の取得を含めて画面が落ち着いた後に見る。 */
async function expectReadOnly(page: Page): Promise<void> {
  await page.waitForLoadState('networkidle')
  const main = page.getByRole('main')
  for (const label of ['プロジェクト作成', '編集', '完了にする', '再開', '作成', 'ゲート初期化']) await expect(buttonByText(main, label), label).toHaveCount(0)
  await expect(main.locator('button:has(.pi-trash), button:has(.pi-pencil), button:has(.pi-unlock)')).toHaveCount(0)
  await expect(page.getByTestId('completion-mode-toggle')).toHaveCount(0)
  await expect(page.locator('[draggable="true"]')).toHaveCount(0)
}
/** 完了を変えられない人の案内。すべてのチェックから読み上げで結ばれていること。 */
async function expectCompleteNotice(page: Page): Promise<void> {
  const notice = page.getByText('完了にできるのは管理者と副管理者です', { exact: true })
  await expect(notice).toHaveCount(1)
  await expect(notice).toBeVisible()
  const boxes = page.getByRole('checkbox', { name: /」の完了$/ })
  await expect(boxes).toHaveCount(3)
  for (const box of await boxes.all()) await expect(box).toHaveAccessibleDescription('完了にできるのは管理者と副管理者です')
}
/** 題名・節目・仕事のどれも出ていないこと。 */
async function expectHidden(page: Page, project: Seed): Promise<void> {
  await page.waitForLoadState('networkidle')
  const text = await page.locator('body').innerText()
  for (const secret of [project.title, '途中の節目', '次の節目', '企画の仕事']) expect(text).not.toContain(secret)
}

test.beforeAll(async () => {
  test.setTimeout(300_000)
  world = await buildPolicyWorld()
  sysadmin = await createActor('c1946sys')
  sql(`INSERT INTO user_roles (user_id, role_id, created_at, updated_at) VALUES (${sysadmin.id}, 1, NOW(), NOW());`)
  await refreshActorToken(sysadmin)
  privateTeam = withPaths('TEAM', await createTeam(world.admin, `1946非公開チーム${RUN}`, 'MEMBERS_AND_ABOVE', LEDGER))
  // サポーターになる入口は先行リリースで閉じているため、在籍の行を直接作る
  sql(`INSERT INTO memberships (user_id, scope_type, scope_id, role_kind) VALUES (${world.supporter.id}, 'TEAM', ${privateTeam.numericId}, 'SUPPORTER');`)
})
test.beforeEach(() => {
  opened = []
  problems = []
})
test.afterEach(async () => {
  for (const page of opened) await page.close({ runBeforeUnload: false })
  // 一覧の画面は先頭の20件だけを出すので、次の試験のプロジェクトが隠れないように消す
  const scopes = [world.team, world.org, world.otherTeam, world.otherOrg, privateTeam].map(scope => `(scope_type='${scope.type}' AND scope_id=${scope.numericId})`)
  sql(`UPDATE projects SET deleted_at=NOW() WHERE deleted_at IS NULL AND (${scopes.join(' OR ')});`)
  expect(problems, '想定外の 5xx・例外・接続先').toEqual([])
})
test.afterAll(async () => {
  test.setTimeout(300_000)
  for (const context of contexts.values()) await context.close()
  contexts.clear()
  expect(await teardownWorld(), '後始末').toEqual([])
  if (!world) return
  expect(purgeRows(world), '残ったテストデータ').toBe(0)
  if (privateTeam) expect(purgeRows({ ...world, team: privateTeam, outsider: sysadmin }), '残ったテストデータ（非公開チーム・SYSTEM_ADMIN）').toBe(0)
  for (const team of extraScopes.TEAM) expect(purgeRows({ ...world, team }), '残ったテストデータ（状態を変えたチーム）').toBe(0)
  for (const org of extraScopes.ORGANIZATION) expect(purgeRows({ ...world, org }), '残ったテストデータ（状態を変えた組織）').toBe(0)
})

test('前提: 副管理者は MANAGE_TODO を持たない', async () => {
  for (const scope of [world.team, world.org]) {
    const { data } = await must(world.deputy, 'GET', `${scope.api}/me/permissions`)
    expect(data.roleName).toBe('DEPUTY_ADMIN')
    expect(data.permissions).not.toContain('MANAGE_TODO')
  }
})

// ── 1. 管理者・副管理者・個人の持ち主の画面操作 ─────────────────────────

interface Place {
  api: string
  page: string
  row: string
}
/** 画面から作成・編集・完了・再開・マイルストーンの作成/編集/完了/削除・削除を通し、そのつど再読込後と DB を見る。 */
async function manageOnScreen(page: Page, place: Place, name: string, shotName: string): Promise<void> {
  const title = `${name} ${RUN}-${Date.now()}`
  const loadList = () => during(page, 'GET', place.api, 200, () => gotoAndHydrate(page, place.page))
  await loadList()
  await buttonByText(page, 'プロジェクト作成').click()
  const dialog = page.getByRole('dialog')
  await dialog.getByPlaceholder('プロジェクト名').fill(title)
  await shot(page, `${shotName}-create`)
  await during(page, 'POST', place.api, 201, () => buttonByText(dialog, '作成').click())
  await expect(dialog).toHaveCount(0)
  await loadList()
  await expect(card(page, title), '作成して再読込').toBeVisible()
  await expectNoSideScroll(page)
  await shot(page, `${shotName}-list`)
  const id = Number(sql(`SELECT id FROM projects WHERE title='${title}';`))
  expect(projectColumn(id, `CONCAT(scope_type, '/', scope_id)`)).toBe(place.row)
  const api = `${place.api}/${id}`
  const reload = () => loadDetail(page, api, `${place.page}/${id}`)

  await during(page, 'GET', api, 200, () => card(page, title).click())
  const renamed = `${title} 改`
  await buttonByText(page, '編集').click()
  await expect(dialog.getByRole('textbox').first()).toHaveValue(title)
  await dialog.getByRole('textbox').first().fill(renamed)
  await during(page, 'PUT', api, 200, () => buttonByText(dialog, '更新').click())
  await reload()
  await expect(heading(page, renamed), '編集して再読込').toBeVisible()
  expect(projectColumn(id, 'title')).toBe(renamed)

  await during(page, 'PATCH', `${api}/complete`, 200, () => buttonByText(page, '完了にする').click())
  await reload()
  await expect(buttonByText(page, '再開'), '完了して再読込').toBeVisible()
  expect(projectColumn(id, 'status')).toBe('COMPLETED')
  await during(page, 'PATCH', `${api}/reopen`, 200, () => buttonByText(page, '再開').click())
  await reload()
  await expect(buttonByText(page, '完了にする'), '再開して再読込').toBeVisible()
  expect(projectColumn(id, 'status')).toBe('ACTIVE')

  const milestones = ['一つ目', '二つ目'].map(step => `${step} ${RUN}`)
  for (const milestone of milestones) {
    await buttonByText(page.getByRole('main'), '作成').click()
    await page.getByTestId('milestone-title-input').fill(milestone)
    await during(page, 'POST', `${api}/milestones`, 201, () => page.getByTestId('milestone-save-button').click())
    await expect(milestoneCard(page, milestone)).toBeVisible()
  }
  const [first, second] = milestones.map(milestone => Number(sql(`SELECT id FROM project_milestones WHERE project_id=${id} AND title='${milestone}';`)))
  await reload()
  await during(page, 'PATCH', `${api}/milestones/${first}/complete`, 200, () => milestoneCheck(page, milestones[0]!).click())
  await reload()
  await expect(milestoneCheck(page, milestones[0]!), 'マイルストーンを完了して再読込').toBeChecked()
  await expect(milestoneCheck(page, milestones[1]!)).not.toBeChecked()
  expect(milestoneColumn(first!, 'is_completed')).toBe('1')

  const milestoneRenamed = `${milestones[1]} 改`
  await milestoneCard(page, milestones[1]!).locator('button:has(.pi-pencil)').click()
  await expect(page.getByTestId('milestone-title-input')).toHaveValue(milestones[1]!)
  await page.getByTestId('milestone-title-input').fill(milestoneRenamed)
  await during(page, 'PUT', `${api}/milestones/${second}`, 200, () => page.getByTestId('milestone-save-button').click())
  await reload()
  await expect(milestoneCard(page, milestoneRenamed), 'マイルストーンを編集して再読込').toBeVisible()
  await page.waitForLoadState('networkidle')
  await expectNoSideScroll(page)
  await shot(page, `${shotName}-detail`)
  await milestoneCard(page, milestoneRenamed).locator('button:has(.pi-trash)').click()
  await during(page, 'DELETE', `${api}/milestones/${second}`, 204, () => confirmDelete(page).click())
  await reload()
  await expect(milestoneCard(page, milestones[0]!)).toBeVisible()
  await expect(milestoneCard(page, milestoneRenamed), 'マイルストーンを消して再読込').toHaveCount(0)
  expect(sql(`SELECT COUNT(*) FROM project_milestones WHERE id=${second};`)).toBe('0')

  await loadList()
  await card(page, renamed).locator('button:has(.pi-trash)').click()
  await during(page, 'DELETE', api, 204, () => confirmDelete(page).click())
  await loadList()
  await page.waitForLoadState('networkidle')
  await expect(card(page, renamed), '消して再読込').toHaveCount(0)
  expect(projectColumn(id, 'deleted_at IS NOT NULL')).toBe('1')
}

/** 画面からゲートを初期化する。 */
async function initializeOnScreen(page: Page, base: string, pathname: string, project: Seed, shotName: string): Promise<void> {
  const reload = () => loadDetail(page, `${base}/${project.id}`, `${pathname}/${project.id}`)
  const second = milestoneCard(page, `次の節目 ${RUN}`)
  await reload()
  await page.getByTestId('initialize-gate-button').click()
  await page.getByTestId('initialize-gate-submit').click()
  await expect(page.locator('.p-toast-message').first()).toBeVisible()
  await shot(page, `${shotName}-initialized`)
  await expect(page.locator('.p-toast-message').first()).toContainText('ゲートを初期化しました')
  await reload()
  await expect(second, '初期化して再読込').toContainText('ロック中')
  await shot(page, `${shotName}-locked`)
  expect(milestoneColumn(project.second, 'is_locked')).toBe('1')
}

/** ロック中の節目を画面から強制解除し、完了モードを変える。 */
async function unlockOnScreen(page: Page, base: string, pathname: string, project: Seed, shotName: string): Promise<void> {
  const reload = () => loadDetail(page, `${base}/${project.id}`, `${pathname}/${project.id}`)
  const gate = (milestoneId: number, action: string) => `${base}/${project.id}/milestones/${milestoneId}/${action}`
  const second = milestoneCard(page, `次の節目 ${RUN}`)
  await reload()
  await page.getByTestId(`force-unlock-trigger-${project.second}`).click()
  await page.getByTestId('force-unlock-reason-input').fill('画面からの強制解除')
  await shot(page, `${shotName}-force`)
  await during(page, 'PATCH', gate(project.second, 'force-unlock'), 200, () => page.getByTestId('force-unlock-submit').click())
  await reload()
  await expect(second, '強制解除して再読込').toContainText('強制解放済')
  expect(milestoneColumn(project.second, `CONCAT(is_locked, '/', force_unlocked)`)).toBe('0/1')
  await expect.poll(() => auditRows(project.second), { message: '強制解除の監査' }).toBeGreaterThan(0)
  await during(page, 'PATCH', gate(project.second, 'completion-mode'), 200, () => second.getByTestId('completion-mode-toggle').getByText('手動完了').click())
  await reload()
  expect(milestoneColumn(project.second, 'completion_mode')).toBe('MANUAL')
  await shot(page, `${shotName}-unlocked`)
}

for (const device of DEVICES) {
  for (const [label, type] of SCOPES) {
    for (const role of ['admin', 'deputy'] as const) {
      test(`E-1 ${label} ${device} ${role}: 画面から作成・編集・完了・再開・マイルストーンの操作・削除ができ、再読込後も残る`, async ({ browser }) => {
        const scope = scopeOf(type)
        const page = await openPage(browser, world[role], device)
        await manageOnScreen(page, { api: `${scope.api}/projects`, page: `${scope.page}/projects`, row: `${type}/${scope.numericId}` },
          `${label}の${role}の企画`, `e1-${type}-${role}-${device}`)
      })
    }
  }

  test(`E-2 チーム ${device} 管理者: 画面からゲートの初期化・強制解除・完了モードの変更ができ、再読込後も残る`, async ({ browser }) => {
    const project = await seed(world.admin, world.team)
    const page = await openPage(browser, world.admin, device)
    await initializeOnScreen(page, projectsApi(world.team), `${world.team.page}/projects`, project, `e2-${device}`)
    await unlockOnScreen(page, projectsApi(world.team), `${world.team.page}/projects`, project, `e2-${device}`)
  })

  test(`E-3 チーム ${device} 副管理者: 画面からゲートを初期化でき、再読込後も残る。強制解除のボタンは出ない`, async ({ browser }) => {
    const project = await seed(world.admin, world.team)
    const page = await openPage(browser, world.deputy, device)
    await initializeOnScreen(page, projectsApi(world.team), `${world.team.page}/projects`, project, `e3-${device}`)
    await page.waitForLoadState('networkidle')
    await expect(milestoneCard(page, `次の節目 ${RUN}`).locator('button:has(.pi-pencil)')).toBeVisible()
    await expect(milestoneCard(page, `次の節目 ${RUN}`)).toContainText('ロック中')
    await expect(page.locator('button:has(.pi-unlock)')).toHaveCount(0)
    await shot(page, `e3-${device}`)
  })

  test(`P-1 個人 ${device} 持ち主: 画面からプロジェクトとマイルストーンの全操作・強制解除・完了モードの変更ができ、再読込後も残る`, async ({ browser }) => {
    const page = await openPage(browser, world.member, device)
    await manageOnScreen(page, { api: PERSONAL_PROJECTS, page: '/my/projects', row: `PERSONAL/${world.member.id}` }, '個人の企画', `p1-${device}`)
    const project = await seed(world.member, null)
    await lockGate(world.member, PERSONAL_PROJECTS, project)
    await unlockOnScreen(page, PERSONAL_PROJECTS, '/my/projects', project, `p1-gate-${device}`)
  })

  test(`P-3 個人 ${device} 持ち主: 画面からゲートを初期化でき、再読込後も残る`, async ({ browser }) => {
    const project = await seed(world.member, null)
    const page = await openPage(browser, world.member, device)
    await initializeOnScreen(page, PERSONAL_PROJECTS, '/my/projects', project, `p3-${device}`)
  })

  test(`P-2 個人 ${device} 他人: URL で直接開いても中身が出ず、自分の一覧にも出ない`, async ({ browser }) => {
    const project = await seed(world.member, null)
    for (const [role, actor] of [['admin', world.admin], ['creator', world.creator], ['sysadmin', sysadmin]] as const) {
      const page = await openPage(browser, actor, device)
      await during(page, 'GET', `${PERSONAL_PROJECTS}/${project.id}`, 404, () => gotoAndHydrate(page, `/my/projects/${project.id}`))
      await expectHidden(page, project)
      await shot(page, `p2-${role}-${device}`)
      await during(page, 'GET', PERSONAL_PROJECTS, 200, () => gotoAndHydrate(page, '/my/projects'))
      await expect(heading(page, 'チームのプロジェクト')).toBeVisible()
      await expectHidden(page, project)
    }
  })
}

// ── 1b. マイルストーンの完了チェックと、解除の通知の行き先 ───────────────

for (const device of DEVICES) {
  for (const [label, type] of [...SCOPES, ['個人', null]] as [string, SharedScopeType | null][]) {
    const name = type ?? 'PERSONAL'
    test(`C-1 ${label} ${device} 変更できる人: 素早く2度押しても完了は1度だけ送られ、完了済みは押せず、案内は出ない`, async ({ browser }) => {
      const scope = type ? scopeOf(type) : null
      const actor = scope ? world.deputy : world.member
      const project = await seed(scope ? world.admin : world.member, scope)
      const api = scope ? projectsApi(scope) : PERSONAL_PROJECTS
      const page = await openPage(browser, actor, device)
      await loadDetail(page, `${api}/${project.id}`, `${scope ? scope.page : '/my'}/projects/${project.id}`)
      await page.waitForLoadState('networkidle')
      await expect(page.getByTestId('milestone-complete-notice')).toHaveCount(0)
      const completes: string[] = []
      page.on('request', (request) => {
        if (request.method() === 'PATCH' && request.url().endsWith('/complete')) completes.push(new URL(request.url()).pathname)
      })
      const first = milestoneCheck(page, `途中の節目 ${RUN}`)
      const path = `${api}/${project.id}/milestones/${project.first}/complete`
      await during(page, 'PATCH', path, 200, () => first.evaluate((input: HTMLInputElement) => {
        input.click()
        input.click()
      }))
      await page.waitForLoadState('networkidle')
      expect(completes, '2度押しで送られた完了').toEqual([path])
      await expect(page.locator('.p-toast-message-error')).toHaveCount(0)
      expect(milestoneColumn(project.first, 'is_completed')).toBe('1')
      const before = snapshot(project)
      for (const title of [`途中の節目 ${RUN}`, `節目 ${RUN}`]) {
        await expect(milestoneCheck(page, title)).toBeChecked()
        await expect(milestoneCheck(page, title), '完了済みは押せない').toBeDisabled()
        await milestoneCard(page, title).locator('.p-checkbox').click({ force: true })
        await expect(milestoneCheck(page, title), '押しても外れて見えない').toBeChecked()
      }
      expect(completes, '完了済みを押したとき').toHaveLength(1)
      expect(snapshot(project)).toBe(before)
      await shot(page, `c1-${name}-${device}`)
    })

    test(`C-2 ${label} ${device} 変更できる人: 別の画面で先に完了されていたら、伝えて読み直し、チェックは DB と同じになる`, async ({ browser }) => {
      const scope = type ? scopeOf(type) : null
      const project = await seed(scope ? world.admin : world.member, scope)
      const api = scope ? projectsApi(scope) : PERSONAL_PROJECTS
      const path = `${api}/${project.id}/milestones/${project.first}/complete`
      const page = await openPage(browser, scope ? world.admin : world.member, device)
      await loadDetail(page, `${api}/${project.id}`, `${scope ? scope.page : '/my'}/projects/${project.id}`)
      await page.waitForLoadState('networkidle')
      await must(scope ? world.admin : world.member, 'PATCH', path)
      await during(page, 'PATCH', path, 409, () => milestoneCheck(page, `途中の節目 ${RUN}`).click())
      await expect(page.locator('.p-toast-message-error').first(), '失敗を伝える').toBeVisible()
      await expect(milestoneCheck(page, `途中の節目 ${RUN}`)).toBeChecked()
      await expect(milestoneCheck(page, `途中の節目 ${RUN}`)).toBeDisabled()
      expect(milestoneColumn(project.first, 'is_completed')).toBe('1')
      await shot(page, `c2-${name}-${device}`)
    })
  }

  test(`C-3 ${device} 一般メンバー: マイルストーンが0件なら案内を出さない`, async ({ browser }) => {
    for (const [, type] of SCOPES) {
      const scope = scopeOf(type)
      const { id, milestoneId } = await seedProject(world.admin, projectsApi(scope))
      await must(world.admin, 'DELETE', `${projectsApi(scope)}/${id}/milestones/${milestoneId}`)
      const page = await openPage(browser, world.member, device)
      await loadDetail(page, `${projectsApi(scope)}/${id}`, `${scope.page}/projects/${id}`)
      await page.waitForLoadState('networkidle')
      await expect(page.getByRole('heading', { name: 'マイルストーン', exact: true })).toBeVisible()
      await expect(page.getByTestId('milestone-complete-notice')).toHaveCount(0)
      await shot(page, `c3-${type}-${device}`)
    }
  })

  for (const [label, personal] of [['個人', true], ['チーム', false]] as const) {
    test(`N-1 ${label} ${device}: マイルストーンの解除の通知を押すと、そのプロジェクトの詳細が開く`, async ({ browser }) => {
      const actor = personal ? world.member : world.admin
      const base = personal ? PERSONAL_PROJECTS : projectsApi(world.team)
      const pathname = `${personal ? '/my' : world.team.page}/projects`
      const project = await seed(actor, personal ? null : world.team)
      await lockGate(actor, base, project)
      const page = await openPage(browser, actor, device)
      await loadDetail(page, `${base}/${project.id}`, `${pathname}/${project.id}`)
      await page.getByTestId(`force-unlock-trigger-${project.second}`).click()
      await page.getByTestId('force-unlock-reason-input').fill('通知の確認')
      await during(page, 'PATCH', `${base}/${project.id}/milestones/${project.second}/force-unlock`, 200, () => page.getByTestId('force-unlock-submit').click())
      const received = () => sql(`SELECT action_url FROM notifications WHERE user_id=${actor.id} AND source_type='MILESTONE' AND source_id=${project.second};`)
      await expect.poll(received, { message: '通知の行き先' }).toBe(`${pathname}/${project.id}?milestone=${project.second}`)

      await gotoAndHydrate(page, '/notifications')
      // 新しい順に並ぶので、いま届いたものが先頭になる
      const notice = page.getByText(`「次の節目 ${RUN}」が操作可能になりました`).first()
      await expect(notice).toBeVisible()
      await shot(page, `n1-list-${personal ? 'PERSONAL' : 'TEAM'}-${device}`)
      await during(page, 'GET', `${base}/${project.id}`, 200, () => notice.click())
      await expect(page).toHaveURL(`${FE}${pathname}/${project.id}?milestone=${project.second}`)
      await expect(heading(page, project.title)).toBeVisible()
      await expect(milestoneCard(page, `次の節目 ${RUN}`)).toBeVisible()
      await shot(page, `n1-detail-${personal ? 'PERSONAL' : 'TEAM'}-${device}`)
    })
  }
}

// ── 2. 一般メンバー・サポーター・見られない人の画面 ─────────────────────

for (const [label, type] of SCOPES) {
  for (const device of DEVICES) {
    test.describe(`${label} ${device}`, () => {
      for (const role of ['member', 'creator'] as const) {
        test(`M-1 一般メンバー（${role === 'creator' ? '作成者本人' : '作成者ではない'}）: 一覧と詳細が見え、変更の入口が無く、チェックは押せない`, async ({ browser }) => {
          const scope = scopeOf(type)
          const project = await seed(world.admin, scope, 'MEMBERS_ONLY', role === 'creator' ? world.creator : world.admin)
          if (type === 'TEAM') await lockGate(world.admin, projectsApi(scope), project)
          const page = await openPage(browser, world[role], device)
          const before = snapshot(project)
          const writes: string[] = []
          page.on('request', (request) => {
            if (request.method() !== 'GET' && request.url().includes(`/projects`)) writes.push(`${request.method()} ${request.url()}`)
          })
          await during(page, 'GET', `${scope.api}/projects`, 200, () => gotoAndHydrate(page, `${scope.page}/projects`))
          await expect(card(page, project.title)).toBeVisible()
          await expectReadOnly(page)
          await expectNoSideScroll(page)
          await shot(page, `m1-${role}-list-${type}-${device}`)

          await during(page, 'GET', `${scope.api}/projects/${project.id}`, 200, () => card(page, project.title).click())
          await expect(heading(page, project.title)).toBeVisible()
          await expectReadOnly(page)
          await expect(page.getByTestId('project-related-todos')).toContainText(project.todos[0]!.title)
          for (const [name, checked] of [[`節目 ${RUN}`, true], [`途中の節目 ${RUN}`, false], [`次の節目 ${RUN}`, false]] as const) {
            const box = milestoneCheck(page, name)
            await expect(box, `${name} の状態は見える`).toBeChecked({ checked })
            await expect(box, name).toBeDisabled()
            // 利用者が押したのと同じ位置を叩く
            await milestoneCard(page, name).locator('.p-checkbox').click({ force: true })
          }
          if (type === 'TEAM') await expect(milestoneCard(page, `次の節目 ${RUN}`)).toContainText('ロック中')
          await expectCompleteNotice(page)
          await expectNoSideScroll(page)
          await shot(page, `m1-${role}-detail-${type}-${device}`)

          await during(page, 'GET', aggregateOf(type), 200, () => gotoAndHydrate(page, '/my/projects'))
          await expect(page.getByTestId(`${type === 'TEAM' ? 'team' : 'org'}-project-card-${project.id}`), 'マイページの集約').toBeVisible()
          expect(writes, '画面から出た変更の要求').toEqual([])
          expect(snapshot(project)).toBe(before)
        })
      }

      test('S-1 サポーター: 公開のものだけ一覧・詳細・集約に出る。メンバーのみは URL 直打ちでも中身が出ない', async ({ browser }) => {
        const scope = scopeOf(type)
        const open = await seed(world.admin, scope, 'PUBLIC')
        const secret = await seed(world.admin, scope, 'MEMBERS_ONLY', world.supporter)
        const page = await openPage(browser, world.supporter, device)
        await during(page, 'GET', `${scope.api}/projects`, 200, () => gotoAndHydrate(page, `${scope.page}/projects`))
        await expect(card(page, open.title)).toBeVisible()
        await expectReadOnly(page)
        await expect(page.locator('body')).not.toContainText(secret.title)
        await shot(page, `s1-list-${type}-${device}`)

        await during(page, 'GET', `${scope.api}/projects/${open.id}`, 200, () => card(page, open.title).click())
        await expect(heading(page, open.title)).toBeVisible()
        await expectReadOnly(page)
        await expect(milestoneCheck(page, `途中の節目 ${RUN}`)).toBeDisabled()
        await expectCompleteNotice(page)
        await expect(page.getByTestId('project-related-todos-denied')).toContainText('所属メンバーだけが見られます')
        await expect(page.locator('body')).not.toContainText('企画の仕事')
        await expectNoSideScroll(page)
        await shot(page, `s1-detail-${type}-${device}`)

        await during(page, 'GET', `${scope.api}/projects/${secret.id}`, 404, () => gotoAndHydrate(page, `${scope.page}/projects/${secret.id}`))
        await expect(page.locator('.p-toast-message').or(page.getByTestId('scope-not-found')).first(), '開けないことを伝える').toBeVisible()
        await shot(page, `s1-secret-${type}-${device}`)
        await expectHidden(page, secret)

        await during(page, 'GET', aggregateOf(type), 200, () => gotoAndHydrate(page, '/my/projects'))
        const prefix = type === 'TEAM' ? 'team' : 'org'
        await expect(page.getByTestId(`${prefix}-project-card-${open.id}`)).toBeVisible()
        await expect(page.getByTestId(`${prefix}-project-card-${secret.id}`)).toHaveCount(0)
        await expect(page.locator('body')).not.toContainText(secret.title)
        await shot(page, `s1-my-${type}-${device}`)
      })

      for (const role of ['outsider', 'left', 'guest', 'sysadmin'] as const) {
        test(`X-1 ${role}: 一覧・詳細を URL で直接開いても中身が出ず、集約にも出ない`, async ({ browser }) => {
          const scope = scopeOf(type)
          const actor = role === 'sysadmin' ? sysadmin : world[role]
          const open = await seed(world.admin, scope, 'PUBLIC', actor)
          const secret = await seed(world.admin, scope, 'MEMBERS_ONLY', actor)
          const page = await openPage(browser, actor, device)
          for (const [name, pathname] of [['list', ''], ['public', `/${open.id}`], ['members', `/${secret.id}`]] as const) {
            await gotoAndHydrate(page, `${scope.page}/projects${pathname}`)
            await expect(page.locator('.p-toast-message').or(page.getByTestId('scope-not-found')).first(), '開けないことを伝える').toBeVisible()
            await shot(page, `x1-${role}-${name}-${type}-${device}`)
            for (const project of [open, secret]) await expectHidden(page, project)
          }
          await during(page, 'GET', aggregateOf(type), 200, () => gotoAndHydrate(page, '/my/projects'))
          await expect(heading(page, 'チームのプロジェクト')).toBeVisible()
          for (const project of [open, secret]) await expectHidden(page, project)
        })
      }

      test('X-2 未ログイン: 一覧・詳細を直接開くとログイン画面へ移り、中身は出ない', async ({ browser }) => {
        const scope = scopeOf(type)
        const project = await seed(world.admin, scope, 'PUBLIC')
        const context = await browser.newContext({ baseURL: FE, viewport: VIEWPORTS[device], locale: 'ja-JP' })
        try {
          const page = await context.newPage()
          watch(page)
          for (const pathname of ['', `/${project.id}`]) {
            await gotoAndHydrate(page, `${scope.page}/projects${pathname}`)
            await expect(page).toHaveURL(/\/login/)
            await expectHidden(page, project)
          }
        } finally {
          await context.close()
        }
      })
    })
  }
}

for (const device of DEVICES) {
  test(`S-2 ${device} 非公開チームのサポーター: 公開のプロジェクトも URL 直打ち・集約のどちらにも出ない`, async ({ browser }) => {
    const open = await seed(world.admin, privateTeam, 'PUBLIC')
    const secret = await seed(world.admin, privateTeam, 'MEMBERS_ONLY')
    // 集約の画面が空なだけの合格を防ぐ
    const shown = await seed(world.admin, world.team, 'PUBLIC')
    const page = await openPage(browser, world.supporter, device)
    for (const pathname of ['', `/${open.id}`, `/${secret.id}`]) {
      await gotoAndHydrate(page, `${privateTeam.page}/projects${pathname}`)
      await expect(page.locator('.p-toast-message').or(page.getByTestId('scope-not-found')).first(), '開けないことを伝える').toBeVisible()
      for (const project of [open, secret]) await expectHidden(page, project)
    }
    await shot(page, `s2-${device}`)
    await during(page, 'GET', aggregateOf('TEAM'), 200, () => gotoAndHydrate(page, '/my/projects'))
    await expect(page.getByTestId(`team-project-card-${shown.id}`)).toBeVisible()
    for (const project of [open, secret]) await expect(page.getByTestId(`team-project-card-${project.id}`)).toHaveCount(0)
  })

  test(`H-1 ${device} 使い方の説明: 見るのは全員、変更は管理者・副管理者と書いてある`, async ({ browser }) => {
    const page = await openPage(browser, world.member, device)
    await gotoAndHydrate(page, `${world.team.page}/projects`)
    await page.waitForLoadState('networkidle')
    await buttonByText(page, '使い方').or(page.getByRole('button', { name: '使い方' })).first().click()
    const dialog = page.getByRole('dialog')
    const text = dialog.getByText('チームの管理者・副管理者が行います')
    await text.scrollIntoViewIfNeeded()
    await expect(text).toBeVisible()
    await expect(dialog).not.toContainText('共同管理')
    await shot(page, `h1-${device}`)
  })
}

// ── 在籍の行が残る、削除済み・承認前・アーカイブ済みのチームと組織 ─────────

for (const [label, type] of SCOPES) {
  test(`L-1 ${label}: 在籍の行が残っていても、削除済み・承認前のものはマイページの集約と件数に出ない。アーカイブ済みは出る`, async ({ browser }) => {
    const table = type === 'TEAM' ? 'teams' : 'organizations'
    const states = { 削除済み: 'deleted_at=NOW()', 承認前: `lifecycle_status='PROVISIONED'`, アーカイブ済み: 'archived_at=NOW()' }
    const targets: { scope: TodoScope; project: Seed }[] = []
    for (const state of Object.keys(states)) {
      const create = type === 'TEAM' ? createTeam : createOrg
      const scope = withPaths(type, await create(world.admin, `1946${state}${RUN}`, 'PUBLIC', LEDGER))
      extraScopes[type].push(scope)
      await join(world, scope, world.member)
      // サポーターになる入口は先行リリースで閉じているため、在籍の行を直接作る
      sql(`INSERT INTO memberships (user_id, scope_type, scope_id, role_kind) VALUES (${world.supporter.id}, '${type}', ${scope.numericId}, 'SUPPORTER');`)
      targets.push({ scope, project: await seed(world.admin, scope, 'PUBLIC') })
    }
    const ids = targets.map(target => target.scope.numericId).join(',')
    const all = targets.map(target => target.project)
    const archived = all.slice(2)
    /** 正式メンバーとサポーターの、集約の応答と画面。 */
    const expectShown = async (shown: Seed[], name: string) => {
      for (const actor of [world.member, world.supporter]) {
        const body = await must(actor, 'GET', `${aggregateOf(type)}?size=100`)
        expect(body.data.map((row: { id: number }) => row.id).sort(), `${name} ${actor.label}`).toEqual(shown.map(project => project.id).sort())
        expect(body.meta.total, `${name} ${actor.label} の件数`).toBe(shown.length)
        for (const device of DEVICES) {
          const page = await openPage(browser, actor, device)
          await during(page, 'GET', aggregateOf(type), 200, () => gotoAndHydrate(page, '/my/projects'))
          const cards = page.locator(`[data-testid^="${type === 'TEAM' ? 'team' : 'org'}-project-card-"]`)
          await expect(cards, `${name} ${actor.label} ${device}`).toHaveCount(shown.length)
          for (const project of shown) await expect(card(page, project.title)).toBeVisible()
          await shot(page, `l1-${name}-${actor.label}-${type}-${device}`)
        }
      }
    }
    await expectShown(all, 'before')
    try {
      for (const [index, change] of Object.values(states).entries()) sql(`UPDATE ${table} SET ${change} WHERE id=${targets[index]!.scope.numericId};`)
      expect(sql(`SELECT COUNT(*) FROM memberships WHERE scope_type='${type}' AND scope_id IN (${ids}) AND left_at IS NULL
        AND user_id IN (${world.member.id},${world.supporter.id});`), '在籍の行は残っている').toBe('6')
      await expectShown(archived, 'after')
    } finally {
      // 後始末の API から消せるように戻す
      sql(`UPDATE ${table} SET deleted_at=NULL, lifecycle_status='ACTIVE', archived_at=NULL WHERE id IN (${ids});
        UPDATE projects SET deleted_at=NOW() WHERE id IN (${all.map(project => project.id).join(',')});`)
    }
  })
}

// ── 3. 操作の表の API 照合 ─────────────────────────────────────────────

type Row = 'view' | 'todos' | 'manage' | 'force'
interface Op {
  name: string
  row: Row
  method: string
  path: (project: Seed) => string
  body?: (project: Seed) => unknown
  /** ゲートの API はチームと個人にだけある。 */
  gate?: boolean
}
/** 許される人が順に流しても全部が効く並び（初期化で second がロックされ、強制解除で外れる）。 */
const OPS: Op[] = [
  { name: '詳細', row: 'view', method: 'GET', path: p => `/${p.id}` },
  { name: 'マイルストーン一覧', row: 'view', method: 'GET', path: p => `/${p.id}/milestones` },
  { name: 'ゲートの状態', row: 'view', method: 'GET', path: p => `/${p.id}/gates`, gate: true },
  { name: 'TODO 一覧', row: 'todos', method: 'GET', path: p => `/${p.id}/todos` },
  { name: '編集', row: 'manage', method: 'PUT', path: p => `/${p.id}`, body: p => ({ title: `${p.title} 書換` }) },
  { name: '完了', row: 'manage', method: 'PATCH', path: p => `/${p.id}/complete` },
  { name: '再開', row: 'manage', method: 'PATCH', path: p => `/${p.id}/reopen` },
  { name: 'マイルストーンの作成', row: 'manage', method: 'POST', path: p => `/${p.id}/milestones`, body: () => ({ title: '追加の節目', sortOrder: 9 }) },
  { name: 'マイルストーンの変更', row: 'manage', method: 'PUT', path: p => `/${p.id}/milestones/${p.first}`, body: () => ({ title: '書換えた節目' }) },
  { name: '完了モード', row: 'manage', method: 'PATCH', path: p => `/${p.id}/milestones/${p.first}/completion-mode`, body: () => ({ completionMode: 'MANUAL' }), gate: true },
  { name: 'TODO の並び替え', row: 'manage', method: 'PATCH', path: p => `/${p.id}/milestones/${p.first}/todos/reorder`, body: p => ({ todoIds: [p.todos[1]!.id, p.todos[0]!.id] }), gate: true },
  { name: 'ゲートの初期化', row: 'manage', method: 'PATCH', path: p => `/${p.id}/milestones/${p.first}/initialize-gate`, gate: true },
  { name: '強制解除', row: 'force', method: 'PATCH', path: p => `/${p.id}/milestones/${p.second}/force-unlock`, body: () => ({ reason: '表の照合' }), gate: true },
  { name: 'マイルストーンの完了', row: 'manage', method: 'PATCH', path: p => `/${p.id}/milestones/${p.first}/complete` },
  { name: 'マイルストーンの削除', row: 'manage', method: 'DELETE', path: p => `/${p.id}/milestones/${p.second}` },
  { name: '削除', row: 'manage', method: 'DELETE', path: p => `/${p.id}` },
]
/** 設計 §2 の表。空は「所属していない・ゲスト・脱退・部外者・SYSTEM_ADMIN」で全部×。 */
const TABLE = {
  admin: ['view', 'todos', 'manage', 'force'], deputy: ['view', 'todos', 'manage'],
  member: ['view', 'todos'], creator: ['view', 'todos'], supporter: ['view'],
  guest: [], left: [], outsider: [], sysadmin: [], anonymous: [],
} as const
type Role = keyof typeof TABLE
const actorOf = (role: Role): Actor | null => (role === 'anonymous' ? null : role === 'sysadmin' ? sysadmin : world[role])

/** その人・その公開範囲での期待。null は「できる」。 */
function deniedStatus(role: Role, visibility: Visibility, row: Row): number | null {
  if (role === 'anonymous') return 401
  if (TABLE[role].length === 0) return 403
  if (role === 'supporter' && visibility === 'MEMBERS_ONLY') return 404
  return (TABLE[role] as readonly string[]).includes(row) ? null : 403
}

for (const [label, type] of SCOPES) {
  const ops = OPS.filter(op => type === 'TEAM' || !op.gate)
  const urlOf = (scope: TodoScope, op: Op, project: Seed) => `${projectsApi(scope)}${op.path(project)}`

  for (const role of Object.keys(TABLE) as Role[]) {
    for (const visibility of ['PUBLIC', 'MEMBERS_ONLY'] as const) {
      test(`A-1 ${label} ${role} ${visibility}: 全操作が表のとおり。拒否では DB が変わらない`, async () => {
        const scope = scopeOf(type)
        const actor = actorOf(role)
        // 所属の弱い人は「自分が作った」ことにしても通らない
        const authored = ['creator', 'supporter', 'guest', 'left', 'sysadmin'].includes(role)
        const project = await seed(world.admin, scope, visibility, authored ? actor! : world.admin)
        const missing = authored && role === 'supporter' ? await call(actor, 'GET', `${scope.api}/projects/999999999`) : null
        for (const op of ops) {
          const denied = deniedStatus(role, visibility, op.row)
          if (op.name === '強制解除' && denied !== null) await lockGate(world.admin, projectsApi(scope), project)
          const before = snapshot(project)
          const result = await call(actor, op.method, urlOf(scope, op, project), op.body?.(project))
          if (denied === null) {
            expect(Math.floor(result.status / 100), `${op.name} ${result.status} ${JSON.stringify(result.body)}`).toBe(2)
            if (op.method !== 'GET') expect(snapshot(project), `${op.name} の後の DB`).not.toBe(before)
          } else {
            expect.soft(result.status, op.name).toBe(denied)
            if (denied === 404) expect.soft(result.body?.error, `${op.name}: 不存在と同じ応答`).toEqual(missing!.body.error)
            expect(snapshot(project), `${op.name} を拒否した後の DB`).toBe(before)
          }
        }
      })
    }

    test(`A-2 ${label} ${role}: 一覧・集約は見られるものだけで件数も合い、作成は表のとおり`, async () => {
      const scope = scopeOf(type)
      const actor = actorOf(role)
      const open = await seed(world.admin, scope, 'PUBLIC')
      const secret = await seed(world.admin, scope, 'MEMBERS_ONLY')
      const visible = role === 'supporter' ? [open.id] : TABLE[role].length > 0 ? [open.id, secret.id] : []
      const none = role === 'anonymous' ? 401 : 403

      const list = await call(actor, 'GET', `${scope.api}/projects?size=100`)
      if (visible.length === 0) expect(list.status, '一覧').toBe(none)
      else {
        expect(list.body.data.map((row: { id: number }) => row.id).sort(), '一覧').toEqual([...visible].sort())
        expect(list.body.meta.total, '一覧の件数').toBe(activeRows(scope, role === 'supporter'))
      }
      // 集約は断らず、見られない所のものを出さない。1件ずつ送っても件数が合う
      const aggregate = await call(actor, 'GET', `${aggregateOf(type)}?size=100`)
      if (role === 'anonymous') expect(aggregate.status, '集約').toBe(401)
      else {
        expect(aggregate.status, '集約').toBe(200)
        expect(aggregate.body.data.map((row: { id: number }) => row.id).sort(), '集約').toEqual([...visible].sort())
        expect(aggregate.body.meta.total, '集約の件数').toBe(visible.length)
        const paged = await call(actor, 'GET', `${aggregateOf(type)}?size=1`)
        expect([paged.body.data.length, paged.body.meta.total], '1件ずつの集約').toEqual([Math.min(1, visible.length), visible.length])
      }
      const count = scopeRows(type, scope.numericId)
      const created = await call(actor, 'POST', `${scope.api}/projects`, { title: `作成 ${role} ${RUN}` })
      const allowed = (TABLE[role] as readonly string[]).includes('manage')
      expect(created.status, '作成').toBe(allowed ? 201 : none)
      expect(Number(scopeRows(type, scope.numericId)) - Number(count), '作成後の行数').toBe(allowed ? 1 : 0)
    })
  }

  test(`A-3 ${label}: 別の所の入口からは両方の管理者にも404、別のプロジェクトのマイルストーンも404で、DB は変わらない`, async () => {
    const [scope, other] = [scopeOf(type), otherScopeOf(type)]
    const project = await seed(world.admin, scope, 'PUBLIC')
    const sibling = await seed(world.admin, scope, 'PUBLIC')
    if (type === 'TEAM') await lockGate(world.admin, projectsApi(scope), project)
    const before = snapshot(project, sibling)
    for (const op of ops) {
      expect.soft((await call(world.outsider, op.method, urlOf(other, op, project), op.body?.(project))).status, `別の所 ${op.name}`).toBe(404)
      if (op.path(project).split('/').length > 3) {
        const url = urlOf(scope, op, { ...project, id: sibling.id })
        expect.soft((await call(world.admin, op.method, url, op.body?.(project))).status, `別のプロジェクト ${op.name}`).toBe(404)
      }
      expect(snapshot(project, sibling), `${op.name} の後の DB`).toBe(before)
    }
  })
}

test('A-4 非公開チームのサポーター: 公開のものも含めて全操作が部外者と同じ403で、DB は変わらず、集約の件数にも入らない', async () => {
  for (const visibility of ['PUBLIC', 'MEMBERS_ONLY'] as const) {
    const project = await seed(world.admin, privateTeam, visibility)
    await lockGate(world.admin, projectsApi(privateTeam), project)
    const before = snapshot(project)
    for (const op of OPS) {
      const url = `${projectsApi(privateTeam)}${op.path(project)}`
      const result = await call(world.supporter, op.method, url, op.body?.(project))
      expect.soft([result.status, result.body?.error?.code], `${visibility} ${op.name}`).toEqual([403, 'COMMON_002'])
      expect(snapshot(project)).toBe(before)
    }
  }
  expect((await call(world.supporter, 'GET', `${privateTeam.api}/projects`)).status, '一覧').toBe(403)
  const aggregate = await call(world.supporter, 'GET', `${aggregateOf('TEAM')}?size=100`)
  expect([aggregate.body.data, aggregate.body.meta.total], '集約').toEqual([[], 0])
})

test('A-5 個人のプロジェクト: 持ち主は全操作ができ、他人は404・未ログインは401で DB は変わらない', async () => {
  const project = await seed(world.member, null)
  await lockGate(world.member, PERSONAL_PROJECTS, project)
  const before = snapshot(project)
  for (const [actor, status] of [[world.creator, 404], [world.admin, 404], [world.outsider, 404], [sysadmin, 404], [null, 401]] as const) {
    for (const op of OPS) {
      expect.soft((await call(actor, op.method, `${PERSONAL_PROJECTS}${op.path(project)}`, op.body?.(project))).status, `${actor?.label} ${op.name}`).toBe(status)
      expect(snapshot(project), `${actor?.label} ${op.name} の後の DB`).toBe(before)
    }
  }
  const own = await seed(world.member, null)
  for (const op of OPS) {
    const previous = snapshot(own)
    const { status, body } = await call(world.member, op.method, `${PERSONAL_PROJECTS}${op.path(own)}`, op.body?.(own))
    expect(Math.floor(status / 100), `持ち主 ${op.name} ${status} ${JSON.stringify(body)}`).toBe(2)
    if (op.method !== 'GET') expect(snapshot(own), `持ち主 ${op.name} の後の DB`).not.toBe(previous)
  }
})

test('G-1 ゲートの越権: 自分の個人・自分が管理するチームのパスに他人のマイルストーンを入れても404で、相手のデータも監査も変わらない', async () => {
  const attacker = world.outsider
  const paths = {
    自分の個人: [PERSONAL_PROJECTS, await seed(attacker, null)],
    自分のチーム: [projectsApi(world.otherTeam), await seed(attacker, world.otherTeam)],
  } as const
  const victims = {
    他のチーム: [world.admin, projectsApi(world.team), await seed(world.admin, world.team)],
    他人の個人: [world.member, PERSONAL_PROJECTS, await seed(world.member, null)],
  } as const
  const org = await seed(world.admin, world.org)
  // 組織にはゲートの API が無いので、ロックの行を直接作る
  sql(`UPDATE project_milestones SET is_locked=1, locked_by_milestone_id=${org.first}, locked_at=NOW() WHERE id=${org.second};`)
  // 片方は未初期化（初期化されるとロックが付く）、もう片方はロック済み（強制解除されると外れる）で試す
  for (const [name, [owner, base, target]] of [...Object.entries(victims), ['他の組織', [null, '', org]] as const]) {
    for (const locked of owner ? [false, true] : [true]) {
      if (locked && owner) {
        await lockGate(owner, base, target)
        await expect.poll(() => auditRows(target.second), { message: '正規の初期化の監査' }).toBeGreaterThan(0)
      }
      const before = [snapshot(target), auditRows(target.first), auditRows(target.second)]
      for (const [from, [mine, own]] of Object.entries(paths)) {
        const ownBefore = snapshot(own)
        for (const milestoneId of [target.first, target.second]) {
          for (const [action, body] of [['force-unlock', { reason: '越権' }], ['initialize-gate', undefined], ['completion-mode', { completionMode: 'MANUAL' }]] as const) {
            const result = await call(attacker, 'PATCH', `${mine}/${own.id}/milestones/${milestoneId}/${action}`, body)
            expect.soft([result.status, result.body?.error?.code], `${from} → ${name} ${action}`).toEqual([404, 'TODO_007'])
          }
        }
        expect(snapshot(own), `${from} の自分のデータ`).toBe(ownBefore)
      }
      // 監査は非同期に書かれるので、少し待ってから数える
      await new Promise(resolve => setTimeout(resolve, 1_500))
      expect([snapshot(target), auditRows(target.first), auditRows(target.second)], name).toEqual(before)
    }
  }
})

test('T-1 変えないこと: 一般メンバーは TODO にプロジェクトを選べ、TODO を全部終えると進捗とマイルストーンの自動完了が進む', async () => {
  for (const [, type] of SCOPES) {
    const scope = scopeOf(type)
    const project = await seed(world.admin, scope, 'MEMBERS_ONLY')
    const todo = await seedTodo(world.member, scope, '一般メンバーの企画の仕事', { projectId: project.id, milestoneId: project.first })
    for (const { id } of [...project.todos, todo]) await must(world.member, 'PATCH', `${scope.api}/todos/${id}/status`, { status: 'COMPLETED' })
    expect(projectColumn(project.id, `CONCAT(completed_todos, '/', total_todos, '/', progress_rate)`), type).toBe('3/3/100.00')
    expect(milestoneColumn(project.first, 'is_completed'), type).toBe('1')
  }
})
