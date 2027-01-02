/**
 * TODO の可否 — 実機 E2E（CMP-261230-1248）
 *
 * 期待値は docs/security/todo_access_policy_design.md §2.1 の表と §5 の決定から作る。食い違いが出ても実装へ寄せない。
 * 画面の操作は画面から行い、再読込後と DB の両方を見る。API の照合は実際のログインの認証で直接叩き、
 * 拒まれたときに DB の行が変わらないことまで見る。API・SQL のその他の用途は前提データの作成・後始末だけ。
 *
 * 実行（使い捨ての DB を使うこと）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   N1P1_MYSQL_CONTAINER=<MySQL コンテナ> N1P1_VALKEY_CONTAINER=<Valkey コンテナ> \
 *   SHOT_DIR=<リポジトリ外の保存先> npx playwright test --config=playwright-cmp261230-1248.config.ts
 */
import path from 'node:path'
import { expect, test, type Browser, type BrowserContext, type Locator, type Page } from '@playwright/test'
import { API, FE, apiAs, gotoAndHydrate, must, openAs, sql, type Actor, type ApiBody } from './helpers/n1p1-world'
import { day, seedTodo, teardownWorld, todoRow, type SeedTodo, type SharedScopeType, type TodoScope } from './helpers/cmp261227-0056-world'
import {
  PERSONAL_PROJECTS, assigneeIds, buildPolicyWorld, forceAssign, isDeleted, join, leave, purgeRows, seedProject, snapshot, titleInDb, type PolicyWorld,
} from './helpers/cmp261230-1248-world'

const SCOPES: [string, SharedScopeType][] = [['チーム', 'TEAM'], ['組織', 'ORGANIZATION']]
const VIEWPORTS = { pc: { width: 1280, height: 900 }, phone: { width: 390, height: 844 } }
type Device = keyof typeof VIEWPORTS
const DEVICES = Object.keys(VIEWPORTS) as Device[]
const SYSTEM_IN_PROGRESS_ID = 2

let world: PolicyWorld
/** ログインは1人1回にする（ログインの回数制限に当てない）。 */
const contexts = new Map<string, BrowserContext>()
let opened: Page[] = []
/** 5xx・未捕捉の例外・検証用以外の接続先。 */
let problems: string[] = []

const scopeOf = (type: SharedScopeType): TodoScope => (type === 'TEAM' ? world.team : world.org)
const otherScopeOf = (type: SharedScopeType): TodoScope => (type === 'TEAM' ? world.otherTeam : world.otherOrg)
const detailPath = (scope: TodoScope, todo: SeedTodo) => `${scope.page}/todos/${todo.id}`
const scopeApi = (scope: TodoScope, todo: SeedTodo) => `${scope.api}/todos/${todo.id}`
const personalApi = (todo: SeedTodo) => `/api/v1/todos/${todo.id}`
/** 作成者 creator・担当者 assignee の、今日が期間の TODO。 */
const seedShared = (scope: TodoScope, name: string, assignees: Actor[] = [world.assignee], creator = world.creator) =>
  seedTodo(creator, scope, name, { assignees, startDate: day(), dueDate: day() })

async function call(actor: Actor | null, method: string, url: string, body?: unknown): Promise<{ status: number; body: ApiBody }> {
  const result = await apiAs(actor, method, url, body)
  if (result.status >= 500) problems.push(`${result.status} ${method} ${url} ${JSON.stringify(result.body)}`)
  return result
}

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
  expect(response.status(), `${method} ${pathname}`).toBe(status)
}
async function shot(page: Page, name: string): Promise<void> {
  if (process.env.SHOT_DIR) await page.screenshot({ path: path.join(process.env.SHOT_DIR, `1248-${name}.png`) })
}
/** アイコンの字形が名前に混ざるため、見えている文字で引く。 */
const buttonByText = (root: Page | Locator, text: string): Locator =>
  root.getByRole('button').filter({ hasText: new RegExp(`^\\s*${text}\\s*$`) })

const loadDetail = (page: Page, scope: TodoScope, todo: SeedTodo) =>
  during(page, 'GET', scopeApi(scope, todo), 200, () => gotoAndHydrate(page, detailPath(scope, todo)))
const heading = (page: Page, title: string) => page.getByRole('heading', { name: title, exact: true })
const editButton = (page: Page) => buttonByText(page, '編集')
const modeSwitch = (page: Page) => page.getByTestId('todo-progress-mode-switch')
const assigneeCard = (page: Page) => page.locator('span.text-sm')

test.beforeAll(async () => {
  test.setTimeout(300_000)
  world = await buildPolicyWorld()
})
test.beforeEach(() => {
  opened = []
  problems = []
})
test.afterEach(async () => {
  for (const page of opened) await page.close({ runBeforeUnload: false })
  expect(problems, '想定外の 5xx・例外・接続先').toEqual([])
})
test.afterAll(async () => {
  test.setTimeout(300_000)
  for (const context of contexts.values()) await context.close()
  contexts.clear()
  expect(await teardownWorld(), '後始末').toEqual([])
  if (world) expect(purgeRows(world), '残ったテストデータ').toBe(0)
})

// ── 1・5. その他の一般メンバー ──────────────────────────────────────────

for (const [label, type] of SCOPES) {
  for (const device of DEVICES) {
    test.describe(`${label} ${device}`, () => {
      test('M-1 その他の一般メンバー: 他人の TODO を見て状態を変えると残る。内容の編集の操作は出ない', async ({ browser }) => {
        const scope = scopeOf(type)
        const todo = await seedShared(scope, `${label}の他人の仕事`)
        const page = await openPage(browser, world.member, device)
        await during(page, 'GET', `${scope.api}/todos`, 200, () => gotoAndHydrate(page, `${scope.page}/todos`))
        await expect(page.getByTestId(`team-todo-title-${todo.id}`)).toBeVisible()
        await expect(page.getByTestId(`team-todo-edit-${todo.id}`)).toHaveCount(0)
        await expect(page.getByTestId(`team-todo-delete-${todo.id}`)).toHaveCount(0)
        await shot(page, `m1-list-${type}-${device}`)

        await during(page, 'GET', scopeApi(scope, todo), 200, () => page.getByTestId(`team-todo-title-${todo.id}`).click())
        await expect(heading(page, todo.title)).toBeVisible()
        await expect(buttonByText(page, '他のメンバーに渡す')).toBeVisible()
        await page.getByRole('combobox', { name: '未着手', exact: true }).click()
        await page.getByRole('option', { name: '着手中', exact: true }).click()
        await buttonByText(page, '変更').click()
        await during(page, 'PATCH', `${scopeApi(scope, todo)}/status`, 200, () => buttonByText(page, '変更する').click())
        await loadDetail(page, scope, todo)
        await expect(page.getByRole('combobox', { name: '着手中', exact: true }), '再読込後').toBeVisible()
        expect(todoRow(todo.id)).toMatch(/^IN_PROGRESS\//)
        // 権限の取得を含めて画面が落ち着いた後に、編集の操作が無いことを見る
        await page.waitForLoadState('networkidle')
        await expect(editButton(page)).toHaveCount(0)
        await expect(modeSwitch(page)).toHaveCount(0)
        await shot(page, `m1-detail-${type}-${device}`)
      })

      test('M-2 その他の一般メンバー: 引き継ぎの候補は所属者だけで、渡すと再読込後も残る', async ({ browser }) => {
        const scope = scopeOf(type)
        const todo = await seedShared(scope, `${label}の引き継ぎ`)
        const page = await openPage(browser, world.member, device)
        await loadDetail(page, scope, todo)
        await during(page, 'GET', `${scope.api}/members`, 200, () => buttonByText(page, '他のメンバーに渡す').click())
        const dialog = page.getByRole('dialog').filter({ hasText: 'TODO を渡す' })
        await dialog.locator('.p-multiselect').click()
        const option = (actor: Actor) => page.getByRole('option').filter({ hasText: actor.nickname })
        for (const actor of [world.admin, world.deputy, world.creator, world.assignee, world.member]) await expect(option(actor), actor.label).toHaveCount(1)
        for (const actor of [world.supporter, world.guest, world.left, world.outsider]) await expect(option(actor), actor.label).toHaveCount(0)
        await shot(page, `m2-candidates-${type}-${device}`)
        await option(world.admin).click()
        await page.keyboard.press('Escape')
        await dialog.locator('.p-select').click()
        await page.getByRole('option', { name: '着手中', exact: true }).click()
        await buttonByText(dialog, '渡す').click()
        await expect(dialog).toContainText(world.admin.nickname)
        await during(page, 'POST', `${scopeApi(scope, todo)}/handoff`, 201, () => buttonByText(dialog, '渡す').click())
        await expect(dialog).toHaveCount(0)
        await loadDetail(page, scope, todo)
        await expect(assigneeCard(page).filter({ hasText: world.admin.nickname }).first(), '再読込後の担当者').toBeVisible()
        expect(assigneeIds(todo)).toBe(String(world.admin.id))
        expect(todoRow(todo.id)).toMatch(/^IN_PROGRESS\//)
        await shot(page, `m2-after-${type}-${device}`)
      })

      // ── 2. 内容を直せる人 ─────────────────────────────────────────────

      for (const role of ['admin', 'deputy', 'creator', 'assignee'] as const) {
        test(`E-1 ${role}: プロジェクトに属する TODO を${label}の詳細から直すと、再読込後も残り、プロジェクトから外れない`, async ({ browser }) => {
          const scope = scopeOf(type)
          const { id: projectId, milestoneId } = world.projects[type]
          const todo = await seedTodo(world.creator, scope, `${label}の内容${role}`, { assignees: [world.assignee], dueDate: day(), projectId, milestoneId })
          const page = await openPage(browser, world[role], device)
          await loadDetail(page, scope, todo)
          await page.waitForLoadState('networkidle')
          await shot(page, `e1-${role}-${type}-${device}`)
          await expect(editButton(page), '編集の入口').toBeVisible()
          await editButton(page).click()
          const title = page.getByPlaceholder('TODOのタイトル')
          await expect(title).toHaveValue(todo.title)
          const renamed = `${todo.title} 改`
          await title.fill(renamed)
          await during(page, 'PUT', scopeApi(scope, todo), 200, () => page.getByTestId('team-todo-form-submit').click())
          await expect(heading(page, renamed)).toBeVisible()
          await loadDetail(page, scope, todo)
          await expect(heading(page, renamed), '再読込後').toBeVisible()
          expect(titleInDb(todo)).toBe(renamed)
          expect(assigneeIds(todo), '担当者は変わらない').toBe(String(world.assignee.id))
          expect(sql(`SELECT CONCAT(project_id, '/', milestone_id) FROM todos WHERE id=${todo.id};`), 'プロジェクトとマイルストーン').toBe(`${projectId}/${milestoneId}`)
        })
      }

      for (const role of ['creator', 'assignee'] as const) {
        test(`E-5 ${role}: ${label}の一覧では自分の行にだけ編集が出て、直すと再読込後も残り、プロジェクトから外れない`, async ({ browser }) => {
          const scope = scopeOf(type)
          const { id: projectId, milestoneId } = world.projects[type]
          const todo = await seedTodo(world.creator, scope, `${label}の一覧から直す${role}`, { assignees: [world.assignee], dueDate: day(), projectId, milestoneId })
          const unrelated = await seedShared(scope, `${label}の一覧の他人の仕事${role}`, [world.admin], world.admin)
          const page = await openPage(browser, world[role], device)
          await during(page, 'GET', `${scope.api}/todos`, 200, () => gotoAndHydrate(page, `${scope.page}/todos`))
          const edit = page.getByTestId(`team-todo-edit-${todo.id}`)
          await expect(edit).toBeVisible()
          await expect(page.getByTestId(`team-todo-title-${unrelated.id}`)).toBeVisible()
          await expect(page.getByTestId(`team-todo-edit-${unrelated.id}`), '他人の行').toHaveCount(0)
          await edit.scrollIntoViewIfNeeded()
          await shot(page, `e5-${role}-${type}-${device}`)
          await edit.click()
          const title = page.getByPlaceholder('TODOのタイトル')
          await expect(title).toHaveValue(todo.title)
          const renamed = `${todo.title} 改`
          await title.fill(renamed)
          await during(page, 'PUT', scopeApi(scope, todo), 200, () => page.getByTestId('team-todo-form-submit').click())
          await during(page, 'GET', `${scope.api}/todos`, 200, () => gotoAndHydrate(page, `${scope.page}/todos`))
          await expect(page.getByTestId(`team-todo-title-${todo.id}`), '再読込後').toHaveText(renamed)
          expect(titleInDb(todo)).toBe(renamed)
          expect(assigneeIds(todo), '担当者は変わらない').toBe(String(world.assignee.id))
          expect(sql(`SELECT CONCAT(project_id, '/', milestone_id) FROM todos WHERE id=${todo.id};`), 'プロジェクトとマイルストーン').toBe(`${projectId}/${milestoneId}`)
        })
      }

      if (device === 'pc') {
        test('E-4 作成者: 削除済みのプロジェクトに属する TODO の題名を直せて、再読込後も残る', async ({ browser }) => {
          const scope = scopeOf(type)
          const project = await seedProject(world.admin, `${scope.api}/projects`)
          const todo = await seedTodo(world.creator, scope, `${label}の消えた企画の仕事`, { projectId: project.id, milestoneId: project.milestoneId })
          await must(world.admin, 'DELETE', `${scope.api}/projects/${project.id}`)
          const page = await openPage(browser, world.creator, device)
          await loadDetail(page, scope, todo)
          await editButton(page).click()
          const title = page.getByPlaceholder('TODOのタイトル')
          await expect(title).toHaveValue(todo.title)
          const renamed = `${todo.title} 改`
          await title.fill(renamed)
          await during(page, 'PUT', scopeApi(scope, todo), 200, () => page.getByTestId('team-todo-form-submit').click())
          await loadDetail(page, scope, todo)
          await expect(heading(page, renamed), '再読込後').toBeVisible()
          expect(titleInDb(todo)).toBe(renamed)
          expect(sql(`SELECT CONCAT(project_id, '/', milestone_id) FROM todos WHERE id=${todo.id};`), 'プロジェクトの紐付け').toBe(`${project.id}/${project.milestoneId}`)
          await shot(page, `e4-${type}-${device}`)
        })
      }

      test(`E-2 担当者: ダッシュボードから開いた詳細で内容を直すと、再読込後も残る`, async ({ browser }) => {
        const scope = scopeOf(type)
        // ダッシュボードの欄は期限の早い順に上限件数までなので、ほかの試験の TODO に押し出されない期限にする
        const todo = await seedTodo(world.creator, scope, `${label}の担当者が直す`, { assignees: [world.assignee], startDate: day(-1), dueDate: day(-1) })
        const page = await openPage(browser, world.assignee, device)
        await gotoAndHydrate(page, '/dashboard')
        await openTodoWidget(page)
        await during(page, 'GET', personalApi(todo), 200, () => widgetCard(page, todo).getByText(todo.title).click())
        await expect(page).toHaveURL(`${FE}/todos/${todo.id}`)
        await page.locator('button:has(.pi-pencil)').first().click()
        const title = page.locator('label:has-text("タイトル") + input')
        await expect(title).toHaveValue(todo.title)
        const renamed = `${todo.title} 改`
        await title.fill(renamed)
        await during(page, 'PUT', personalApi(todo), 200, () => buttonByText(page, '保存').click())
        await during(page, 'GET', personalApi(todo), 200, () => gotoAndHydrate(page, `/todos/${todo.id}`))
        await expect(heading(page, renamed), '再読込後').toBeVisible()
        expect(titleInDb(todo)).toBe(renamed)
        await shot(page, `e2-${type}-${device}`)
      })

      test('E-3 担当者・作成者: 進捗の計算方法を切り替えると、再読込後も残る', async ({ browser }) => {
        const scope = scopeOf(type)
        for (const role of ['assignee', 'creator'] as const) {
          const todo = await seedShared(scope, `${label}の計算方法${role}`)
          const page = await openPage(browser, world[role], device)
          await loadDetail(page, scope, todo)
          await during(page, 'PATCH', `${scopeApi(scope, todo)}/progress-mode`, 200, () => buttonByText(modeSwitch(page), '手動入力に切替').click())
          await loadDetail(page, scope, todo)
          await expect(buttonByText(modeSwitch(page), '自動算出に切替'), '再読込後').toBeVisible()
          expect(sql(`SELECT progress_manual+0 FROM todos WHERE id=${todo.id};`)).toBe('1')
        }
      })

      // ── 3. 見られない人の URL 直打ち ──────────────────────────────────

      for (const role of ['supporter', 'outsider', 'left'] as const) {
        test(`S-1 ${role}: 一覧・詳細を URL で直接開いても中身が見えず、「なし」とも見せない`, async ({ browser }) => {
          const scope = scopeOf(type)
          const todo = await seedShared(scope, `${label}の見せない仕事`)
          forceAssign(todo, world[role], world.creator)
          const page = await openPage(browser, world[role], device)
          for (const [name, pathname] of [['list', `${scope.page}/todos`], ['detail', detailPath(scope, todo)]] as const) {
            await gotoAndHydrate(page, pathname)
            await expect(page.getByTestId('scope-not-found')).toContainText('見つかりません')
            await expectHidden(page, todo)
            await shot(page, `s1-${role}-${name}-${type}-${device}`)
          }
          await during(page, 'GET', personalApi(todo), 404, () => gotoAndHydrate(page, `/todos/${todo.id}`))
          await expect(page.locator('.p-toast-message').first()).toBeVisible()
          await expectHidden(page, todo)
          await during(page, 'GET', '/api/v1/todos/my', 200, () => gotoAndHydrate(page, '/todos'))
          await expect(page.getByRole('heading', { name: 'マイTODO' })).toBeVisible()
          await expectHidden(page, todo, false)
        })
      }

      test('S-2 サポーター: カレンダーのガントで選ぶと「所属メンバーだけ」と伝え、空のガントに見せない', async ({ browser }) => {
        const scope = scopeOf(type)
        const todo = await seedShared(scope, `${label}のガントで見せない仕事`)
        const page = await openPage(browser, world.supporter, device)
        await during(page, 'GET', '/api/v1/todos/gantt', 200, () => gotoAndHydrate(page, '/calendar?tab=gantt'))
        await page.locator('.p-select').first().click()
        await during(page, 'GET', `${scope.api}/todos/gantt`, 403, () => page.getByRole('option', { name: scope.name }).click())
        await expect(page.getByTestId('calendar-gantt-denied')).toContainText('所属メンバーだけが見られます')
        await expectHidden(page, todo)
        await shot(page, `s2-${type}-${device}`)
      })

      // ── プロジェクト詳細の関連タスク ──────────────────────────────────

      test('J-1 サポーター: 公開のプロジェクトは本文が見え、関連タスクの欄だけ「所属メンバーだけ」と案内する', async ({ browser }) => {
        const scope = scopeOf(type)
        // サポーターが本文を見られるのは「公開」のプロジェクトだけ（CMP-261230-1946）
        const project = await seedProject(world.admin, `${scope.api}/projects`, 'PUBLIC')
        const todo = await seedTodo(world.creator, scope, `${label}の企画で見せない仕事`, { projectId: project.id })
        const page = await openPage(browser, world.supporter, device)
        await during(page, 'GET', `${scope.api}/projects/${project.id}/todos`, 403, () => gotoAndHydrate(page, `${scope.page}/projects/${project.id}`))
        await expect(heading(page, project.title)).toBeVisible()
        await expect(page.getByTestId('project-related-todos-denied')).toContainText('所属メンバーだけが見られます')
        await expectHidden(page, todo)
        await page.getByTestId('project-related-todos').scrollIntoViewIfNeeded()
        await shot(page, `j1-${type}-${device}`)
      })

      test('J-2 一般メンバー: 関連タスクが一覧に出て、TODO の詳細へ移れる。通信断は欄の中で伝え、再試行で戻る', async ({ browser }) => {
        const scope = scopeOf(type)
        const project = world.projects[type]
        const todo = await seedTodo(world.creator, scope, `${label}の企画の仕事`, { projectId: project.id })
        const page = await openPage(browser, world.member, device)
        const todosUrl = (url: URL) => url.pathname === `${scope.api}/projects/${project.id}/todos`
        const section = page.getByTestId('project-related-todos')
        const link = section.getByRole('link', { name: todo.title, exact: true })

        await page.route(todosUrl, route => route.abort('internetdisconnected'))
        await gotoAndHydrate(page, `${scope.page}/projects/${project.id}`)
        await expect(section.getByTestId('project-related-todos-error')).toBeVisible()
        await expect(heading(page, project.title), '本文は見える').toBeVisible()
        await expect(section).not.toContainText('関連するタスクはありません')
        await section.scrollIntoViewIfNeeded()
        await shot(page, `j2-error-${type}-${device}`)
        await page.unroute(todosUrl)
        await during(page, 'GET', `${scope.api}/projects/${project.id}/todos`, 200, () => section.getByRole('button').click())
        await expect(link).toBeVisible()
        await expect(section.getByTestId('project-related-todos-error')).toHaveCount(0)
        await shot(page, `j2-list-${type}-${device}`)
        await during(page, 'GET', scopeApi(scope, todo), 200, () => link.click())
        await expect(heading(page, todo.title)).toBeVisible()
      })

      // ── マイTODO の作成先 ───────────────────────────────────────────────

      test(`D-1 マイTODO の作成先: サポーターとして参加中の${label}は出ず、正式メンバーの${label}には作成できて、通知からその一覧へ移れ、再読込後も残る`, async ({ browser }) => {
        const scope = scopeOf(type)
        const own = type === 'TEAM' ? world.emptyTeam : world.emptyOrg
        const title = `作成先 ${own.slug} ${device}`
        const page = await openPage(browser, world.mixed, device)
        await during(page, 'GET', '/api/v1/todos/my', 200, () => gotoAndHydrate(page, '/todos'))
        await page.getByTestId('personal-todo-create').click()
        const dialog = page.getByRole('dialog')
        await dialog.getByTestId('todo-create-title').fill(title)
        await dialog.locator('details > summary').click()
        await dialog.getByTestId('todo-create-scope').click()
        const option = (name: string) => page.getByRole('option', { name, exact: true })
        for (const name of ['個人', world.emptyTeam.name, world.emptyOrg.name]) await expect(option(name), name).toHaveCount(1)
        for (const name of [world.team.name, world.org.name, scope.name]) await expect(option(name), name).toHaveCount(0)
        await shot(page, `d1-${type}-${device}`)
        await option(own.name).click()
        await during(page, 'POST', `${own.api}/todos`, 201, () => buttonByText(dialog, '作成').click())
        // 担当者なしで作るのでマイTODO には出ない。通知が作成先を伝え、その一覧へ移れること
        const toast = page.locator('.p-toast-message').filter({ hasText: `「${own.name}」にTODOを作成しました` })
        await expect(toast).toBeVisible()
        await during(page, 'GET', `${own.api}/todos`, 200, () => buttonByText(toast, 'TODO一覧を開く').click())
        await expect(page).toHaveURL(`${FE}${own.page}/todos`)
        await expect(page.getByRole('link', { name: title }).first(), '通知から移った先').toBeVisible()
        await shot(page, `d1-moved-${type}-${device}`)
        await during(page, 'GET', `${own.api}/todos`, 200, () => gotoAndHydrate(page, `${own.page}/todos`))
        await expect(page.getByRole('link', { name: title }).first(), '再読込後').toBeVisible()
        expect(sql(`SELECT CONCAT(scope_type, '/', scope_id, '/', created_by) FROM todos WHERE title='${title}';`)).toBe(`${type}/${own.numericId}/${world.mixed.id}`)
      })

      test('S-3 未ログイン: 詳細を直接開くとログイン画面へ移り、中身は見えない', async ({ browser }) => {
        const scope = scopeOf(type)
        const todo = await seedShared(scope, `${label}の未ログイン`)
        const context = await browser.newContext({ baseURL: FE, viewport: VIEWPORTS[device], locale: 'ja-JP' })
        try {
          const page = await context.newPage()
          watch(page)
          await gotoAndHydrate(page, detailPath(scope, todo))
          await expect(page).toHaveURL(/\/login/)
          await expectHidden(page, todo)
        } finally {
          await context.close()
        }
      })

      test('S-4 サポーター: ダッシュボードの欄で、見せない TODO を「TODO はありません」と見せない', async ({ browser }) => {
        const scope = scopeOf(type)
        const todo = await seedShared(scope, `${label}のダッシュボードで見せない仕事`)
        const page = await openPage(browser, world.supporter, device)
        await gotoAndHydrate(page, '/dashboard')
        await page.getByTestId(`scope-segment-${type}`).click()
        const grid = page.getByTestId(`swipe-widget-grid-${type}`)
        await expect(grid).toBeVisible()
        await page.waitForLoadState('networkidle')
        await expect(grid).not.toContainText(todo.title)
        await grid.evaluate(element => element.scrollIntoView({ block: 'end' }))
        await shot(page, `s4-${type}-${device}`)
        await expect(grid.getByText('TODO はありません')).toHaveCount(0)
        await expect(grid).toContainText('所属メンバーだけが見られます')
      })

      // ── 4. 脱退と再加入 ───────────────────────────────────────────────

      test('L-1 担当者が脱退すると、マイTODO・ガント・カレンダー・ダッシュボード・URL 直打ちのどこにも出ず、再加入で戻る', async ({ browser }) => {
        const scope = scopeOf(type)
        const other = scopeOf(type === 'TEAM' ? 'ORGANIZATION' : 'TEAM')
        const mine = await seedShared(scope, `${label}の脱退前の担当`, [world.leaver])
        const created = await seedShared(scope, `${label}の脱退前に作成`, [world.admin], world.leaver)
        const kept = await seedShared(other, `脱退しない側の担当${label}`, [world.leaver])
        const page = await openPage(browser, world.leaver, device)

        await expectEverywhere(page, scope, mine, kept, true, `before-${type}-${device}`)
        const before = [snapshot(mine), snapshot(created)]
        await leave(scope, world.leaver)
        try {
          await expectEverywhere(page, scope, mine, kept, false, `left-${type}-${device}`)
          for (const todo of [mine, created]) {
            await gotoAndHydrate(page, detailPath(scope, todo))
            await expect(page.getByTestId('scope-not-found')).toBeVisible()
            await expectHidden(page, todo)
            await during(page, 'GET', personalApi(todo), 404, () => gotoAndHydrate(page, `/todos/${todo.id}`))
            await expectHidden(page, todo)
          }
          expect([snapshot(mine), snapshot(created)], '担当の記録は残る').toEqual(before)
        } finally {
          await join(world, scope, world.leaver)
        }
        await expectEverywhere(page, scope, mine, kept, true, `rejoined-${type}-${device}`)
        await loadDetail(page, scope, mine)
        await expect(heading(page, mine.title)).toBeVisible()
        // カレンダーとダッシュボードは件数の上限で畳むので、次の L-1 の TODO が隠れないように消す
        for (const [owner, todo] of [[scope, mine], [scope, created], [other, kept]] as const) await must(world.admin, 'DELETE', scopeApi(owner, todo))
      })
    })
  }
}

/** 題名が出ていないこと。hideEmpty なら「TODO なし」の文言も出ていないこと。 */
async function expectHidden(page: Page, todo: SeedTodo, hideEmpty = true): Promise<void> {
  await page.waitForLoadState('networkidle')
  const text = await page.locator('body').innerText()
  expect(text).not.toContain(todo.title)
  if (hideEmpty) expect(text).not.toMatch(/TODO ?はありません|関連するタスクはありません|TODOはすべて完了|課題がありません/)
}

const widgetCard = (page: Page, todo: SeedTodo) =>
  page.locator('#personal-dashboard-section-todo div.cursor-pointer:has(input[type="checkbox"])').filter({ hasText: todo.title })
/** ダッシュボードの「やること」を開く。前回の開閉を画面が復元するので、閉じているときだけ押す。 */
async function openTodoWidget(page: Page): Promise<void> {
  const button = page.locator('#personal-dashboard-section-button-todo')
  await expect(async () => {
    if ((await button.getAttribute('aria-expanded', { timeout: 5_000 })) !== 'true') await button.click()
    await expect(page.locator('#personal-dashboard-section-todo')).toBeVisible({ timeout: 10_000 })
  }).toPass({ timeout: 60_000 })
}

/** 担当者の画面の全部で、mine が出る／出ないことを見る。kept は常に出る（画面が空なだけの合格を防ぐ）。 */
async function expectEverywhere(page: Page, scope: TodoScope, mine: SeedTodo, kept: SeedTodo, shown: boolean, name: string): Promise<void> {
  const check = async (where: string, locate: (todo: SeedTodo) => Locator) => {
    await expect(locate(kept).first(), `${where}: 脱退しない側`).toBeVisible()
    if (shown) await expect(locate(mine).first(), `${where}: 対象`).toBeVisible()
    else {
      await page.waitForLoadState('networkidle')
      await expect(locate(mine), `${where}: 対象`).toHaveCount(0)
    }
    await shot(page, `l1-${where}-${name}`)
  }
  await during(page, 'GET', '/api/v1/todos/my', 200, () => gotoAndHydrate(page, '/todos'))
  await check('my', todo => page.getByRole('link', { name: todo.title, exact: true }))

  const gantt = page.locator('button.rounded-md:has(i.pi-chart-bar)')
  await during(page, 'GET', '/api/v1/todos/gantt', 200, () => gantt.click())
  await gantt.locator('xpath=../..').getByRole('combobox').click()
  const option = page.getByRole('option', { name: scope.name, exact: true })
  await expect(page.getByRole('option', { name: scope.type === 'TEAM' ? world.org.name : world.team.name, exact: true })).toBeVisible()
  await expect(option, 'ガントの選択肢').toHaveCount(shown ? 1 : 0)
  if (shown) {
    await during(page, 'GET', `${scope.api}/todos/gantt`, 200, () => option.click())
    await expect(page.getByTitle(mine.title, { exact: true }).first(), 'ガント').toBeVisible()
  }
  await shot(page, `l1-gantt-${name}`)

  await during(page, 'GET', '/api/v1/todos/my/calendar', 200, () => gotoAndHydrate(page, '/calendar'))
  await check('calendar', todo => page.getByText(todo.title, { exact: false }).filter({ visible: true }))

  await during(page, 'GET', '/api/v1/dashboard/todos', 200, async () => {
    await gotoAndHydrate(page, '/dashboard')
    await openTodoWidget(page)
  })
  await check('dashboard', todo => widgetCard(page, todo))
  if (!shown) expect(await page.locator('body').innerText()).not.toContain(mine.title)
}

// ── 操作の表の API 照合 ─────────────────────────────────────────────────

type Op = [name: string, row: 'member' | 'edit' | 'delete', method: string, suffix: string, body?: (todo: SeedTodo) => unknown]
/** 所属者なら誰でも○（見る・状態と進捗・コメント・担当）→ 内容 → 消す・戻す の順。 */
const OPS: Op[] = [
  ['詳細', 'member', 'GET', ''],
  ['子の一覧', 'member', 'GET', '/children'],
  ['コメント一覧', 'member', 'GET', '/comments'],
  ['共有メモ一覧', 'member', 'GET', '/memos'],
  ['引き継ぎの履歴', 'member', 'GET', '/handoffs'],
  ['状態', 'member', 'PATCH', '/status', () => ({ status: 'IN_PROGRESS' })],
  ['進捗率', 'member', 'PATCH', '/progress', () => ({ progressRate: 40 })],
  ['コメント', 'member', 'POST', '/comments', () => ({ body: '追加' })],
  ['共有メモ', 'member', 'POST', '/memos', () => ({ memo: '追加' })],
  ['内容', 'edit', 'PUT', '', todo => ({ title: `${todo.title} 書換`, priority: 'HIGH' })],
  ['計算方法', 'edit', 'PATCH', '/progress-mode', () => ({ progressManual: false })],
  ['担当者の追加', 'member', 'POST', '/assignees', () => ({ userId: world.leaver.id })],
  ['引き継ぎ', 'member', 'POST', '/handoff', () => ({ toUserIds: [world.assignee.id], statusLabelId: SYSTEM_IN_PROGRESS_ID })],
  ['削除', 'delete', 'DELETE', ''],
  ['復元', 'delete', 'POST', '/restore'],
]
/** 設計 §2.1 の表。空は「所属していない・サポーター・ゲスト」で全部×。 */
const TABLE = {
  admin: ['member', 'edit', 'delete'], deputy: ['member', 'edit', 'delete'], creator: ['member', 'edit', 'delete'],
  assignee: ['member', 'edit'], member: ['member'], supporter: [], guest: [], left: [], outsider: [], anonymous: [],
} as const
type Role = keyof typeof TABLE
const actorOf = (role: Role): Actor | null => (role === 'anonymous' ? null : world[role])

/** 進捗率を直接変えられるよう手動にした TODO。担当の行だけが残る人も担当者にしておく。 */
async function seedForApi(scope: TodoScope, name: string): Promise<SeedTodo> {
  const todo = await seedShared(scope, name)
  await must(world.admin, 'PATCH', `${scopeApi(scope, todo)}/progress-mode`, { progressManual: true })
  forceAssign(todo, world.supporter, world.creator)
  forceAssign(todo, world.guest, world.creator)
  forceAssign(todo, world.left, world.creator)
  return todo
}

for (const [label, type] of SCOPES) {
  test.describe(`${label}（API）`, () => {
    for (const role of Object.keys(TABLE) as Role[]) {
      const denied = role === 'anonymous' ? 401 : 403
      test(`A-1 ${role}: ${label}の入口は表のとおり。拒否は${denied}で DB は変わらない`, async () => {
        const scope = scopeOf(type)
        const todo = await seedForApi(scope, `${label}の表${role}`)
        for (const [name, row, method, suffix, body] of OPS) {
          const allowed = (TABLE[role] as readonly string[]).includes(row)
          // 戻す操作は、消えている TODO に対して確かめる
          if (suffix === '/restore' && !allowed) await must(world.admin, 'DELETE', scopeApi(scope, todo))
          const before = snapshot(todo)
          const { status } = await call(actorOf(role), method, `${scopeApi(scope, todo)}${suffix}`, body?.(todo))
          if (allowed) {
            expect(status, name).toBeGreaterThanOrEqual(200)
            expect(status, name).toBeLessThan(300)
            if (method !== 'GET') expect(snapshot(todo), `${name} の後の DB`).not.toBe(before)
          } else {
            expect.soft(status, name).toBe(denied)
            expect(snapshot(todo), `${name} を拒否した後の DB`).toBe(before)
          }
        }
        // 対象の TODO が決まっていない入口
        const todos = `${scope.api}/todos`
        const count = () => sql(`SELECT COUNT(*) FROM todos WHERE scope_type='${type}' AND scope_id=${scope.numericId};`)
        const allowed = TABLE[role].length > 0
        const target = await seedShared(scope, `${label}の一括${role}`)
        for (const [name, method, url, body, ok] of [
          ['一覧', 'GET', todos, undefined, 200],
          ['ガント', 'GET', `${todos}/gantt?from=${day()}&to=${day()}`, undefined, 200],
          ['プロジェクトの TODO', 'GET', `${scope.api}/projects/${world.projects[type].id}/todos`, undefined, 200],
          ['作成', 'POST', todos, { title: `作成${role}`, priority: 'MEDIUM' }, 201],
          ['一括変更', 'PATCH', `${todos}/bulk-status`, { todoIds: [target.id], status: 'COMPLETED' }, 200],
        ] as const) {
          const before = [count(), snapshot(target)]
          expect.soft((await call(actorOf(role), method, url, body)).status, name).toBe(allowed ? ok : denied)
          if (!allowed) expect([count(), snapshot(target)], `${name} を拒否した後の DB`).toEqual(before)
        }
        expect(todoRow(target.id)).toMatch(allowed ? /^COMPLETED\// : /^OPEN\//)
      })

      test(`A-2 ${role}: 個人の入口は所属中の担当者だけ。消す・戻すは誰でも拒否`, async () => {
        const todo = await seedForApi(scopeOf(type), `${label}の個人の入口${role}`)
        const personalDenied = role === 'anonymous' ? 401 : 404
        for (const [name, row, method, suffix, body] of OPS) {
          if (!['', '/children', '/status', '/progress', '/progress-mode', '/restore'].includes(suffix)) continue
          const before = snapshot(todo)
          const { status } = await call(actorOf(role), method, `${personalApi(todo)}${suffix}`, body?.(todo))
          if (role === 'assignee' && row !== 'delete') expect.soft(status, name).toBe(200)
          else {
            expect.soft(status, name).toBe(personalDenied)
            expect(snapshot(todo), `${name} を拒否した後の DB`).toBe(before)
          }
        }
      })
    }

    test('A-3 別のチーム・組織の入口からは、そこの管理者でも404で DB は変わらない', async () => {
      const other = otherScopeOf(type)
      const todo = await seedForApi(scopeOf(type), `${label}の別の入口`)
      const before = snapshot(todo)
      for (const [name, , method, suffix, body] of OPS) {
        const { status } = await call(world.outsider, method, `${other.api}/todos/${todo.id}${suffix}`, body?.(todo))
        expect.soft(status, name).toBe(404)
        expect(snapshot(todo), `${name} の後の DB`).toBe(before)
      }
    })

    // ── スケジュール連携の親 ──────────────────────────────────────────

    test(`K-1 ${label}の TODO の親: 別の所・不在は同じ404、自分自身・子孫は拒否で DB は変わらない。同じ所の親なら通る`, async () => {
      const scope = scopeOf(type)
      const seedChild = (name: string, parentId?: number) => seedTodo(world.creator, scope, `${label}の${name}`, { parentId })
      const todo = await seedChild('連携する仕事')
      const child = await seedChild('子', todo.id)
      const grandchild = await seedChild('孫', child.id)
      const foreign = {
        '別の人の所': await seedTodo(world.outsider, otherScopeOf(type), '別の所の親'),
        '本人も所属する別の種類の所': await seedTodo(world.creator, scopeOf(type === 'TEAM' ? 'ORGANIZATION' : 'TEAM'), '別の種類の親'),
        '他人の個人 TODO': await seedTodo(world.member, null, '他人の個人の親'),
        '本人の個人 TODO': await seedTodo(world.creator, null, '本人の個人の親'),
      }
      const schedule = await seedSchedule(world.admin, `${scope.api}/schedules`)
      const link = (target: SeedTodo, parentId: number) => call(world.creator, 'POST', `${scopeApi(scope, target)}/link-schedule`, { scheduleId: schedule, parentId })
      await expectParentRules(link, schedule, todo, [todo, child, grandchild], foreign)

      const parent = await seedChild('正しい親')
      const moved = await seedChild('親を付ける仕事')
      const movedChild = await seedChild('一緒に動く子', moved.id)
      expect((await link(moved, parent.id)).status).toBe(200)
      expect(sql(`SELECT CONCAT(parent_id, '/', depth, '/', linked_schedule_id) FROM todos WHERE id=${moved.id};`)).toBe(`${parent.id}/1/${schedule}`)
      expect(sql(`SELECT CONCAT(parent_id, '/', depth) FROM todos WHERE id=${movedChild.id};`)).toBe(`${moved.id}/2`)
      expect(sql(`SELECT linked_todo_id FROM schedules WHERE id=${schedule};`)).toBe(String(moved.id))
    })

    // ── 5. 担当者にできる人 ────────────────────────────────────────────

    for (const role of ['supporter', 'guest', 'outsider', 'left'] as const) {
      test(`C-1 ${role} は担当者にできない: 作成・追加は TODO_082、引き継ぎは TODO_081 で、DB は変わらない`, async () => {
        const scope = scopeOf(type)
        const todo = await seedShared(scope, `${label}の指定できない人${role}`)
        const target = world[role].id
        const count = () => sql(`SELECT COUNT(*) FROM todos WHERE scope_type='${type}' AND scope_id=${scope.numericId};`)
        const before = [snapshot(todo), count()]
        for (const [method, url, body, code] of [
          ['POST', `${scope.api}/todos`, { title: '指定できない', priority: 'MEDIUM', assigneeIds: [target] }, 'TODO_082'],
          ['POST', `${scope.api}/todos`, { title: '混ぜる', priority: 'MEDIUM', assigneeIds: [world.member.id, target] }, 'TODO_082'],
          ['POST', `${scopeApi(scope, todo)}/assignees`, { userId: target }, 'TODO_082'],
          ['POST', `${scopeApi(scope, todo)}/handoff`, { toUserIds: [target], statusLabelId: SYSTEM_IN_PROGRESS_ID }, 'TODO_081'],
          ['POST', `${scopeApi(scope, todo)}/handoff`, { toUserIds: [world.member.id, target], statusLabelId: SYSTEM_IN_PROGRESS_ID }, 'TODO_081'],
        ] as const) {
          const result = await call(world.member, method, url, body)
          expect.soft([result.status, result.body?.error?.code], `${url} ${JSON.stringify(body)}`).toEqual([400, code])
          expect([snapshot(todo), count()]).toEqual(before)
        }
      })
    }
  })
}

async function seedSchedule(owner: Actor, api: string): Promise<number> {
  const start = `${day(1)}T10:00:00+09:00`
  const body = { title: '連携する予定', startAt: start, endAt: `${day(1)}T11:00:00+09:00`, allDay: false, eventType: 'OTHER', attendanceRequired: false }
  return (await must(owner, 'POST', api, body)).data.id as number
}

/** 指定できない親を順に渡し、応答と、TODO・渡した親・予定の行が変わらないことを見る。 */
async function expectParentRules(
  link: (target: SeedTodo, parentId: number) => ReturnType<typeof call>,
  schedule: number, todo: SeedTodo, family: SeedTodo[], foreign: Record<string, SeedTodo>,
): Promise<void> {
  const rows = () => [...family, ...Object.values(foreign)].map(snapshot).concat(sql(`SELECT * FROM schedules WHERE id=${schedule};`))
  const before = rows()
  const missing = await link(todo, 999_999_999)
  expect([missing.status, missing.body?.error?.code], '不在の ID').toEqual([404, 'TODO_010'])
  for (const [name, parent] of Object.entries(foreign)) {
    const result = await link(todo, parent.id)
    expect.soft([result.status, result.body?.error?.code, result.body?.error?.message], name).toEqual([404, 'TODO_010', missing.body.error.message])
  }
  for (const [index, parent] of family.entries()) {
    const result = await link(todo, parent.id)
    expect.soft(result.body?.error?.code, ['自分自身', '子', '孫'][index]).toBe('TODO_020')
    expect.soft(result.status).toBeGreaterThanOrEqual(400)
  }
  expect(rows(), '拒否した後の DB').toEqual(before)
}

test('K-2 個人の TODO の親: 他人・チーム・組織・不在は同じ404、自分自身・子孫は拒否。自分の TODO なら通る', async () => {
  const seedOwn = (name: string, parentId?: number) => seedTodo(world.creator, null, name, { parentId })
  const todo = await seedOwn('個人の連携')
  const child = await seedOwn('個人の子', todo.id)
  const grandchild = await seedOwn('個人の孫', child.id)
  const foreign = {
    他人の個人: await seedTodo(world.member, null, '他人の個人の親'),
    所属チーム: await seedTodo(world.creator, world.team, 'チームの親', { assignees: [world.creator] }),
    所属組織: await seedTodo(world.creator, world.org, '組織の親', { assignees: [world.creator] }),
  }
  const schedule = await seedSchedule(world.creator, '/api/v1/me/schedules')
  const link = (target: SeedTodo, parentId: number) => call(world.creator, 'POST', `${personalApi(target)}/link-schedule`, { scheduleId: schedule, parentId })
  await expectParentRules(link, schedule, todo, [todo, child, grandchild], foreign)
  const [parent, moved] = [await seedOwn('個人の正しい親'), await seedOwn('個人で親を付ける')]
  expect((await link(moved, parent.id)).status).toBe(200)
  expect(sql(`SELECT CONCAT(parent_id, '/', depth, '/', linked_schedule_id) FROM todos WHERE id=${moved.id};`)).toBe(`${parent.id}/1/${schedule}`)
})

// ── クイックメモの TODO 化 ────────────────────────────────────────────

test('Q-1 クイックメモの TODO 化: 他人・チーム・組織・不在のプロジェクトは同じ404で DB は変わらず、本人の個人プロジェクトなら通る', async () => {
  const owner = world.creator
  const memo = (await must(owner, 'POST', '/api/v1/quick-memos', { title: 'メモから TODO' })).data.id as number
  const convert = (projectId: number) => call(owner, 'POST', `/api/v1/quick-memos/${memo}/convert-to-todo`, { projectId })
  const own = await seedProject(owner, PERSONAL_PROJECTS)
  const denied = {
    他人の個人: await seedProject(world.member, PERSONAL_PROJECTS),
    別のチーム: await seedProject(world.outsider, `${world.otherTeam.api}/projects`),
    別の組織: await seedProject(world.outsider, `${world.otherOrg.api}/projects`),
    所属チーム: world.projects.TEAM,
    所属組織: world.projects.ORGANIZATION,
  }
  const projectIds = [own, ...Object.values(denied)].map(project => project.id).join(',')
  const rows = () => sql(`SELECT * FROM quick_memos WHERE id=${memo}; SELECT * FROM projects WHERE id IN (${projectIds}) ORDER BY id;
    SELECT COUNT(*) FROM todos WHERE created_by=${owner.id}; SELECT COUNT(*) FROM todos WHERE project_id IN (${projectIds});`)
  const before = rows()
  const missing = await convert(999_999_999)
  expect([missing.status, missing.body?.error?.code], '不在の ID').toEqual([404, 'TODO_001'])
  for (const [name, project] of Object.entries(denied)) {
    const result = await convert(project.id)
    expect.soft([result.status, result.body?.error?.code, result.body?.error?.message], name).toEqual([404, 'TODO_001', missing.body.error.message])
  }
  expect(rows(), '拒否した後の DB').toBe(before)

  expect((await convert(own.id)).status).toBe(201)
  expect(sql(`SELECT CONCAT(t.scope_type, '/', t.scope_id, '/', t.project_id, '/', m.status) FROM quick_memos m JOIN todos t ON t.id=m.converted_to_todo_id WHERE m.id=${memo};`))
    .toBe(`PERSONAL/${owner.id}/${own.id}/CONVERTED`)
})

// ── 6. 行動メモ ───────────────────────────────────────────────────────

test.describe('行動メモ', () => {
  const memoCount = (actor: Actor) => sql(`SELECT COUNT(*) FROM action_memos WHERE user_id=${actor.id};`)
  const memo = (todo: SeedTodo) => ({ content: `行動メモ ${todo.title}`, related_todo_id: todo.id, completes_todo: true })

  // 画面には TODO を紐付ける入口が無いので、完了の要求は API で送り、結果を画面で確かめる
  for (const device of DEVICES) {
    test(`N-1 ${device}: 担当中のチームの TODO を完了でき、行動メモとチームの画面に出る`, async ({ browser }) => {
      const todo = await seedShared(world.team, `行動メモで完了${device}`)
      expect((await call(world.assignee, 'POST', '/api/v1/action-memos', memo(todo))).status).toBe(201)
      expect(todoRow(todo.id)).toMatch(/^COMPLETED\//)
      const page = await openPage(browser, world.assignee, device)
      await gotoAndHydrate(page, '/action-memo')
      await expect(page.getByTestId('action-memo-card').filter({ hasText: todo.title })).toContainText(`関連TODO #${todo.id}`)
      await shot(page, `n1-${device}`)
      await loadDetail(page, world.team, todo)
      await expect(page.getByRole('combobox', { name: '完了', exact: true })).toBeVisible()
    })
  }

  test('N-2 脱退後は、新しいメモからも以前に紐付けたメモからも完了・進捗を書けない。再加入で書ける', async () => {
    const todo = await seedShared(world.team, '行動メモと脱退', [world.leaver])
    const linked = await must(world.leaver, 'POST', '/api/v1/action-memos', { content: '紐付けだけ', related_todo_id: todo.id })
    expect(todoRow(todo.id)).toMatch(/^OPEN\//)
    const patch = `/api/v1/action-memos/${linked.data.id}`
    await leave(world.team, world.leaver)
    try {
      const before = [snapshot(todo), memoCount(world.leaver)]
      for (const [method, url, body] of [
        ['POST', '/api/v1/action-memos', memo(todo)],
        ['PATCH', patch, { completes_todo: true }],
        ['PATCH', patch, { progress_rate: 50 }],
      ] as const) {
        expect.soft((await call(world.leaver, method, url, body)).status, `${method} ${JSON.stringify(body)}`).toBe(404)
        expect([snapshot(todo), memoCount(world.leaver)]).toEqual(before)
      }
    } finally {
      await join(world, world.team, world.leaver)
    }
    expect((await call(world.leaver, 'POST', '/api/v1/action-memos', memo(todo))).status, '再加入後').toBe(201)
    expect(todoRow(todo.id)).toMatch(/^COMPLETED\//)
  })

  test('N-3 サポーター・ゲスト・部外者は書けない。組織の TODO は担当者でも対象外', async () => {
    const team = await seedForApi(world.team, '行動メモの部外者')
    const org = await seedForApi(world.org, '行動メモの組織')
    for (const [actor, todo] of [[world.supporter, team], [world.guest, team], [world.outsider, team], [world.left, team], [world.assignee, org]] as const) {
      const before = [snapshot(todo), memoCount(actor)]
      expect.soft((await call(actor, 'POST', '/api/v1/action-memos', memo(todo))).status, actor.label).toBe(404)
      expect([snapshot(todo), memoCount(actor)]).toEqual(before)
    }
  })
})

// ── 7. 個人の TODO ────────────────────────────────────────────────────

for (const device of DEVICES) {
  test(`P-1 ${device}: 個人の TODO を作成・編集・完了・削除・復元でき、再読込後も残る`, async ({ browser }) => {
    const page = await openPage(browser, world.member, device)
    const loadMy = () => during(page, 'GET', '/api/v1/todos/my', 200, () => gotoAndHydrate(page, '/todos'))
    const title = `個人の用事${device} ${Date.now()}`
    const row = (name: string) => page.getByRole('link', { name, exact: true })
    await loadMy()
    await page.getByTestId('personal-todo-create').click()
    await page.getByTestId('todo-create-title').fill(title)
    await during(page, 'POST', '/api/v1/todos', 201, () => buttonByText(page.getByRole('dialog'), '作成').click())
    await expect(row(title)).toBeVisible()
    const todo: SeedTodo = { id: Number(sql(`SELECT id FROM todos WHERE title='${title}';`)), title }

    await during(page, 'GET', personalApi(todo), 200, () => row(title).getByText(title, { exact: true }).click())
    await page.locator('button:has(.pi-pencil)').first().click()
    const renamed = `${title} 改`
    await page.locator('label:has-text("タイトル") + input').fill(renamed)
    await during(page, 'PUT', personalApi(todo), 200, () => buttonByText(page, '保存').click())
    await loadMy()
    await expect(row(renamed), '編集して再読込').toBeVisible()

    await during(page, 'DELETE', personalApi(todo), 204, () => page.getByTestId(`todo-delete-${todo.id}`).click())
    await expect(row(renamed)).toHaveCount(0)
    expect(isDeleted(todo)).toBe(true)
    await during(page, 'POST', `${personalApi(todo)}/restore`, 200, () => page.getByTestId('undo-toast-button').click())
    await loadMy()
    await expect(row(renamed), '復元して再読込').toBeVisible()
    expect(isDeleted(todo)).toBe(false)

    await during(page, 'PATCH', `${personalApi(todo)}/status`, 200, () => row(renamed).getByRole('checkbox', { name: '完了状態を切り替え' }).click())
    await loadDetailOfPersonal(page, todo)
    await expect(page.getByTestId('todo-detail-status-card'), '完了して再読込').toContainText('完了')
    expect(todoRow(todo.id)).toMatch(/^COMPLETED\//)
    await shot(page, `p1-${device}`)
  })
}
const loadDetailOfPersonal = (page: Page, todo: SeedTodo) =>
  during(page, 'GET', personalApi(todo), 200, () => gotoAndHydrate(page, `/todos/${todo.id}`))

test('P-2 個人の TODO は持ち主だけのもの: 他人は404で DB は変わらず、他人を担当者に入れる作成は TODO_082', async () => {
  const todo = await seedTodo(world.member, null, '個人の用事', { dueDate: day() })
  forceAssign(todo, world.creator, world.member)
  const before = snapshot(todo)
  for (const [actor, status] of [[world.creator, 404], [world.admin, 404], [world.outsider, 404], [null, 401]] as const) {
    for (const [name, , method, suffix, body] of OPS) {
      if (!['', '/children', '/status', '/progress', '/progress-mode', '/restore'].includes(suffix)) continue
      expect.soft((await call(actor, method, `${personalApi(todo)}${suffix}`, body?.(todo))).status, `${actor?.label} ${name}`).toBe(status)
      expect(snapshot(todo), `${actor?.label} ${name} の後の DB`).toBe(before)
    }
  }
  const count = () => sql(`SELECT COUNT(*) FROM todos WHERE scope_type='PERSONAL' AND scope_id=${world.member.id};`)
  const personals = count()
  const created = await call(world.member, 'POST', '/api/v1/todos', { title: '他人を担当に', priority: 'MEDIUM', assigneeIds: [world.creator.id] })
  expect([created.status, created.body?.error?.code]).toEqual([400, 'TODO_082'])
  expect(count()).toBe(personals)
})
