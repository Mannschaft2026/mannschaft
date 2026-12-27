/**
 * インシデント（F07.6）の既存不備の修正 — 実機 E2E（CMP-261225-2346）
 *
 * API モックなし（絞り込みの追い越しだけは、page.route で実 BE への要求を遅らせる）。実 BE・実 FE・実 MySQL・実ブラウザで次を確かめる。対象の操作は画面から行う。
 *   - チームと組織の一般メンバーが画面から報告でき、「報告済み」と表示され、「報告済み」の絞り込みで出る。カテゴリ管理は出ない
 *   - チームと組織の管理者が候補から名前（姓 名）で担当者を割り当て、再読込後も残る。状態は、管理者に許された遷移だけを
 *     選べ、報告済みからクローズまで進められる（報告者だけの確認・再オープンは incident-lifecycle.real.spec.ts で確かめる）
 *   - インシデントとカテゴリの削除は、確認ダイアログでキャンセルすると消えず、承諾すると消える
 *   - 他テナント・SYSTEM_ADMIN・未ログインは URL を直打ちしても情報を得られない（一覧 403・詳細 404）
 *   - チームと組織の SUPPORTER には報告もカテゴリ管理も出ない
 *   - 空白の無い200字の件名でも、一覧・詳細・削除の確認ダイアログが 390px と 1280px の画面からはみ出さない
 *   - 絞り込みを続けて切り替え、先の応答が後から届いても、一覧は最後の選択と一致する
 *   - 削除の確認を出したままブラウザの「戻る」で一覧へ戻ると、確認も消え、削除されない
 *   - 削除の承諾をダブルクリックしても、削除の要求は1回で、失敗の通知は出ない
 *
 * API はログイン・前提データ・後始末と、拒否の応答コードの確認にだけ使う。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   E2E_MYSQL_USER=... E2E_MYSQL_PASSWORD=... [E2E_MYSQL_CONTAINER=mannschaft-mysql] npx playwright test \
 *   tests/e2e/real/cmp-261225-2346-incident-fixes.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import {
  expect,
  request as pwRequest,
  test,
  type APIRequestContext,
  type Browser,
  type Locator,
  type Page,
} from '@playwright/test'
import { execFileSync } from 'node:child_process'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.describe.configure({ mode: 'serial' })
test.setTimeout(900_000)

const BE = process.env.API_BASE_URL ?? 'http://localhost:8080'
const API = `${BE}/api/v1`
const MYSQL_USER = process.env.E2E_MYSQL_USER ?? ''
const MYSQL_PASSWORD = process.env.E2E_MYSQL_PASSWORD ?? ''
const MYSQL_CONTAINER = process.env.E2E_MYSQL_CONTAINER ?? 'mannschaft-mysql'
const PASSWORD = 'TestPass2026!'
/** チーム・組織の ADMIN（SYSTEM_ADMIN ではない）。 */
const ADMIN = 'e2e-dummy-1@test.mannschaft.local'
/** そのチームの一般メンバー。組織には属さないので、在籍を一時的に入れる。 */
const MEMBER = 'e2e-user@test.mannschaft.local'
const OUTSIDER = 'e2e-outsider@test.mannschaft.local'
const SUPPORTER = 'e2e-supporter@test.mannschaft.local'
const SYSTEM_ADMIN = 'e2e-operator@test.mannschaft.local'
/** 長い件名の先頭にも使うので、折り返せる記号を含めない。 */
const RUN_TAG = `CMP2346x${Date.now()}x${Math.random().toString(36).slice(2, 8)}`
/** 報告者でない管理者が進める状態と、そのとき選べる遷移先。 */
const ADMIN_STEPS = [
  { options: ['受付済み', 'クローズ'], next: '受付済み' },
  { options: ['対応中', 'クローズ'], next: '対応中' },
  { options: ['解決済み', 'クローズ'], next: '解決済み' },
  { options: ['クローズ'], next: 'クローズ' },
]
const LIST_FAILED = 'インシデント一覧を表示できませんでした'
const NOT_VISIBLE = '見つからないか閲覧権限がありません'

type Session = { token: string; userId: number }
type Scope = { id: number; slug: string; role: string }
type Membership = { userId: number; scopeType: Target['type']; scopeId: number; roleKind: 'MEMBER' | 'SUPPORTER' }
type Target = { type: 'TEAM' | 'ORGANIZATION'; base: string; scope: Scope }

function mysql(statement: string): void {
  if (!MYSQL_USER || !MYSQL_PASSWORD) {
    throw new Error('CMP-261225-2346 real E2Eには E2E_MYSQL_USER/E2E_MYSQL_PASSWORD が必要です')
  }
  const jdbcJar = process.env.E2E_MYSQL_JDBC_JAR
  if (jdbcJar) {
    execFileSync('java', ['--class-path', jdbcJar, 'tests/e2e/real/MysqlExec.java', statement], {
      cwd: process.cwd(),
      env: process.env,
      stdio: 'pipe',
    })
    return
  }
  const args = [
    'exec', MYSQL_CONTAINER, 'mysql', `-u${MYSQL_USER}`, `-p${MYSQL_PASSWORD}`, 'mannschaft',
    `--execute=${statement}`,
  ]
  if (process.platform === 'win32') execFileSync('wsl.exe', ['-e', 'docker', ...args], { stdio: 'pipe' })
  else execFileSync('docker', args, { stdio: 'pipe' })
}

const headers = (token: string) => ({ Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' })

async function loginApi(api: APIRequestContext, email: string): Promise<Session> {
  const response = await api.post(`${API}/auth/login`, { data: { email, password: PASSWORD } })
  expect(response.status(), `${email} のAPIログイン`).toBe(200)
  const token = ((await response.json()) as { data: { accessToken: string } }).data.accessToken
  const me = await api.get(`${API}/users/me`, { headers: headers(token) })
  expect(me.status(), `${email} のユーザー情報`).toBe(200)
  return { token, userId: ((await me.json()) as { data: { id: number } }).data.id }
}

async function scopes(api: APIRequestContext, token: string, kind: 'teams' | 'organizations'): Promise<Scope[]> {
  const response = await api.get(`${API}/me/${kind}?limit=200`, { headers: headers(token) })
  expect(response.status(), `/me/${kind}`).toBe(200)
  return ((await response.json()) as { data: Scope[] }).data
}

async function create(api: APIRequestContext, token: string, path: string, data: object): Promise<number> {
  const response = await api.post(`${API}${path}`, { headers: headers(token), data })
  expect(response.status(), `前提データ作成 ${path}`).toBe(201)
  return ((await response.json()) as { data: { id: number } }).data.id
}

/** 担当者候補に出る名前（姓 名）。/users/me の displayName はニックネームなので使えない。 */
async function candidateName(api: APIRequestContext, token: string, incidentId: string, userId: number): Promise<string> {
  const response = await api.get(`${API}/incidents/${incidentId}/assignee-candidates`, { headers: headers(token) })
  expect(response.status(), '担当者候補').toBe(200)
  const { data } = (await response.json()) as { data: { userId: number; displayName: string | null }[] }
  const name = data.find((candidate) => candidate.userId === userId)?.displayName
  expect(name, `候補に利用者 ${userId} の名前がある`).toBeTruthy()
  return name!
}

async function withPage(browser: Browser, email: string | null, action: (page: Page) => Promise<void>) {
  const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  try {
    const page = await context.newPage()
    if (email) await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: BE, deferNavigation: true })
    await action(page)
  } finally {
    await context.close()
  }
}

async function open(page: Page, path: string): Promise<void> {
  await page.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
  await waitForHydration(page)
}

/** ボタンの出し分けは権限の取得後に決まるので、応答を待つ。 */
async function openWithPermissions(page: Page, path: string): Promise<void> {
  const permissions = page.waitForResponse((r) => r.url().endsWith('/me/permissions'), { timeout: 120_000 })
  await open(page, path)
  await permissions
}

const button = (scope: Page | Locator, name: string) => scope.getByRole('button', { name, exact: true })
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
async function choose(page: Page, select: Locator, name: string): Promise<void> {
  await select.click()
  await page.getByRole('option', { name, exact: true }).first().click()
}

/** 一般メンバー: 画面から報告し、「報告済み」で表示・絞り込みできる。カテゴリ管理は出ない。 */
async function reportFromScreen(page: Page, target: Target, title: string): Promise<void> {
  await openWithPermissions(page, target.base)
  await expect(button(page, '報告')).toBeVisible({ timeout: 60_000 })
  await expect(button(page, 'カテゴリ管理')).toHaveCount(0)
  await button(page, '報告').click()
  const dialog = page.getByRole('dialog')
  await dialog.getByPlaceholder('インシデントのタイトル', { exact: true }).fill(title)
  await button(dialog, '報告').click()
  await toast(page, 'インシデントを報告しました')
  const row = page.getByRole('button').filter({ hasText: title })
  await expect(row).toContainText('報告済み')

  const filter = page.getByRole('main').last().locator('.p-select').first()
  await choose(page, filter, 'クローズ')
  await expect(row).toHaveCount(0)
  const filtered = page.waitForResponse((r) => r.url().includes('/api/v1/incidents?') && r.url().includes('status=REPORTED'))
  await choose(page, filter, '報告済み')
  expect((await filtered).status()).toBe(200)
  await expect(row).toBeVisible()
}

/** 要素の中身が要素からはみ出さず、要素が画面の左右に収まり、ページ全体の横スクロールも出ない。 */
async function expectNoOverflow(page: Page, target: Locator, label: string): Promise<void> {
  await expect(target, label).toBeVisible()
  await expect.poll(() => target.evaluate((element) => {
    const rect = element.getBoundingClientRect()
    const root = document.documentElement
    return {
      content: element.scrollWidth <= element.clientWidth,
      left: rect.left >= 0,
      right: rect.right <= root.clientWidth,
      page: root.scrollWidth <= root.clientWidth,
    }
  }), { message: label }).toEqual({ content: true, left: true, right: true, page: true })
}

/** 空白の無い長い件名で、一覧・詳細・削除の確認ダイアログが画面の幅に収まる。削除はしない。 */
async function expectLongTitleFits(page: Page, base: string, title: string): Promise<void> {
  for (const viewport of [{ width: 390, height: 844 }, { width: 1280, height: 800 }]) {
    const at = (name: string) => `${viewport.width}px ${name}`
    await page.setViewportSize(viewport)
    await openWithPermissions(page, base)
    const row = page.getByRole('button').filter({ hasText: title })
    await expect(row).toBeVisible({ timeout: 60_000 })
    await expectNoOverflow(page, row, at('一覧の行'))
    await expectNoOverflow(page, row.locator('h3'), at('一覧の件名'))

    await row.click()
    await expectNoOverflow(page, page.getByRole('heading', { name: title, exact: true }), at('詳細の件名'))
    await button(page, '削除').click()
    const confirm = page.locator('.p-confirmdialog')
    await expect(confirm).toContainText(title)
    await expectNoOverflow(page, confirm, at('確認ダイアログ'))
    await expectNoOverflow(page, confirm.locator('.p-confirmdialog-message'), at('確認文'))
    for (const name of ['キャンセル', '削除']) {
      await expect(button(confirm, name), at(name)).toBeInViewport({ ratio: 1 })
    }
    await button(confirm, 'キャンセル').click()
    await expect(confirm).toHaveCount(0)
  }
}

/** 開いている詳細で、担当者を候補から名前で割り当て、状態を変え、削除を確認ダイアログ経由で行う。 */
async function operateDetail(page: Page, title: string, assigneeName: string): Promise<void> {
  const heading = page.getByRole('heading', { name: title, exact: true })
  const assignees = page.getByTestId('incident-assignees')
  const dialog = page.getByRole('dialog')
  const confirm = page.locator('.p-confirmdialog')
  await expect(heading).toBeVisible({ timeout: 60_000 })
  await expect(assignees).toContainText('未割り当て')

  await button(page, '担当者割当').click()
  await choose(page, dialog.locator('.p-select'), assigneeName)
  await button(dialog, '割当').click()
  await toast(page, '担当者を割り当てました')
  await expect(assignees).toContainText(assigneeName)
  await page.reload({ waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await expect(assignees).toContainText(assigneeName, { timeout: 60_000 })

  await expect(page.getByTestId('incident-status')).toHaveText('報告済み')
  for (const { options, next } of ADMIN_STEPS) {
    await button(page, 'ステータス変更').click()
    await dialog.locator('.p-select').click()
    await expect(page.getByRole('option')).toHaveText(options)
    await page.getByRole('option', { name: next, exact: true }).click()
    await button(dialog, '変更').click()
    await expect(dialog).toHaveCount(0)
    await expect(page.getByTestId('incident-status')).toHaveText(next)
  }
  await expect(button(page, 'ステータス変更')).toHaveCount(0)

  await button(page, '削除').click()
  await button(confirm, 'キャンセル').click()
  await expect(confirm).toHaveCount(0)
  await page.reload({ waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await expect(heading, 'キャンセルした削除は行われない').toBeVisible({ timeout: 60_000 })

  await button(page, '削除').click()
  await button(confirm, '削除').click()
  await toast(page, 'インシデントを削除しました')
  await expect(page.getByRole('button').filter({ hasText: title })).toHaveCount(0)
}

/** 先に選んだ「クローズ」の応答だけを遅らせ、後から届いても、最後に選んだ「報告済み」の一覧のまま。 */
async function expectLastFilterWins(page: Page, base: string, title: string): Promise<void> {
  const filter = page.getByRole('main').last().locator('.p-select').first()
  const row = page.getByRole('button').filter({ hasText: title })
  const isList = (url: string, status: string) => url.includes('/api/v1/incidents?') && url.includes(`status=${status}`)
  let release: () => void = () => {}
  const held = new Promise<void>((resolve) => { release = resolve })
  await openWithPermissions(page, base)
  await expect(row).toBeVisible({ timeout: 60_000 })
  await page.route((url) => isList(url.href, 'CLOSED'), async (route) => {
    await held
    await route.continue()
  })
  try {
    const olderRequest = page.waitForRequest((r) => isList(r.url(), 'CLOSED'))
    const olderResponse = page.waitForResponse((r) => isList(r.url(), 'CLOSED'))
    await choose(page, filter, 'クローズ')
    await olderRequest
    await choose(page, filter, '報告済み')
    await expect(row).toBeVisible()
    release()
    const response = await olderResponse
    expect(response.status()).toBe(200)
    await response.finished()
    // 古い応答が画面に反映されるならされ終わるだけの間を置く
    await page.waitForTimeout(1_000)
    await expect(filter).toContainText('報告済み')
    await expect(row).toBeVisible()
  } finally {
    release()
    await page.unrouteAll({ behavior: 'wait' })
  }
}

/** 削除の確認を出したまま「戻る」と確認も消えて案件が残り、承諾をダブルクリックしても削除は1回だけ。 */
async function expectConfirmIsSafe(page: Page, base: string, title: string): Promise<void> {
  const row = page.getByRole('button').filter({ hasText: title })
  const heading = page.getByRole('heading', { name: title, exact: true })
  const confirm = page.locator('.p-confirmdialog')
  const deletes: string[] = []
  page.on('request', (r) => { if (r.method() === 'DELETE' && r.url().includes('/api/v1/incidents/')) deletes.push(r.url()) })
  await openWithPermissions(page, base)
  await row.click()
  await expect(heading).toBeVisible({ timeout: 60_000 })
  await button(page, '削除').click()
  await expect(confirm).toBeVisible()
  await page.goBack()
  await expect(row).toBeVisible({ timeout: 60_000 })
  await expect(confirm).toHaveCount(0)
  await page.reload({ waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await expect(row, '戻っただけでは削除されない').toBeVisible({ timeout: 60_000 })
  expect(deletes).toEqual([])

  await row.click()
  await expect(heading).toBeVisible({ timeout: 60_000 })
  await button(page, '削除').click()
  await button(confirm, '削除').dblclick()
  await toast(page, 'インシデントを削除しました')
  await expect(row).toHaveCount(0)
  await page.waitForTimeout(1_000)
  expect(deletes, 'DELETE は1回だけ').toHaveLength(1)
  await expect(page.locator('.p-toast').getByText('削除に失敗しました', { exact: true })).toHaveCount(0)
}

test('CMP-261225-2346: 報告・担当者の割当・削除の確認と、ロール横断の秘匿', async ({ browser }) => {
  const api = await pwRequest.newContext()
  const insertedMemberships: Membership[] = []
  let testFailure: unknown
  const cleanupErrors: string[] = []

  try {
    const admin = await loginApi(api, ADMIN)
    const member = await loginApi(api, MEMBER)
    const outsider = await loginApi(api, OUTSIDER)
    const supporter = await loginApi(api, SUPPORTER)
    const operator = await loginApi(api, SYSTEM_ADMIN)

    const memberTeamIds = new Set((await scopes(api, member.token, 'teams')).map((s) => s.id))
    const team = (await scopes(api, admin.token, 'teams')).find((s) => s.role === 'ADMIN' && memberTeamIds.has(s.id))
    expect(team, 'ADMIN とメンバーが共に属するチーム').toBeDefined()
    const org = (await scopes(api, admin.token, 'organizations')).find((s) => s.role === 'ADMIN')
    expect(org, 'ADMIN を務める組織').toBeDefined()
    const teamTarget: Target = { type: 'TEAM', base: `/teams/${team!.slug}/incidents`, scope: team! }
    const orgTarget: Target = { type: 'ORGANIZATION', base: `/organizations/${org!.slug}/incidents`, scope: org! }

    for (const [name, session] of [['他テナント', outsider], ['SYSTEM_ADMIN', operator]] as const) {
      expect((await scopes(api, session.token, 'teams')).some((s) => s.id === team!.id), `${name}は対象チームに未所属`).toBe(false)
      expect((await scopes(api, session.token, 'organizations')).some((s) => s.id === org!.id), `${name}は対象組織に未所属`).toBe(false)
    }
    // 一般メンバー・SUPPORTER の在籍は memberships の行だけで決まる（user_roles は管理者ロール用）
    for (const { session, target, roleKind } of [
      { session: supporter, target: teamTarget, roleKind: 'SUPPORTER' },
      { session: supporter, target: orgTarget, roleKind: 'SUPPORTER' },
      { session: member, target: orgTarget, roleKind: 'MEMBER' },
    ] as const) {
      const kind = target.type === 'TEAM' ? 'teams' : 'organizations'
      const existing = (await scopes(api, session.token, kind)).find((s) => s.id === target.scope.id)
      if (existing) {
        // 見本データで既に同じ役割の在籍がある（SUPPORTER のチーム）。足さず、後始末でも消さない
        expect(existing.role, `${target.type} の既存の在籍`).toBe(roleKind)
        continue
      }
      const row: Membership = { userId: session.userId, scopeType: target.type, scopeId: target.scope.id, roleKind }
      mysql(`INSERT INTO memberships (user_id,scope_type,scope_id,role_kind,joined_at,created_at,updated_at)
        VALUES (${row.userId},'${row.scopeType}',${row.scopeId},'${row.roleKind}',UTC_TIMESTAMP(),UTC_TIMESTAMP(),UTC_TIMESTAMP())`)
      insertedMemberships.push(row)
    }

    const teamTitle = `${RUN_TAG} member-report`
    const orgTitle = `${RUN_TAG} org-member-report`
    await withPage(browser, MEMBER, async (page) => {
      await reportFromScreen(page, teamTarget, teamTitle)
      await reportFromScreen(page, orgTarget, orgTitle)
    })

    // 前提データ（長い件名と、拒否の確認）
    const categoryName = `${RUN_TAG} category`
    await create(api, admin.token, '/incidents/categories', {
      scopeType: 'TEAM', scopeId: team!.id, name: categoryName,
    })
    const hiddenTitle = `${RUN_TAG} hidden`
    const hiddenIds = {
      TEAM: await create(api, admin.token, '/incidents', {
        scopeType: 'TEAM', scopeId: team!.id, title: hiddenTitle, priority: 'MEDIUM',
      }),
      ORGANIZATION: await create(api, admin.token, '/incidents', {
        scopeType: 'ORGANIZATION', scopeId: org!.id, title: hiddenTitle, priority: 'MEDIUM',
      }),
    }
    const longTitle = `${RUN_TAG}LONG`.padEnd(200, 'Ab1')
    await create(api, admin.token, '/incidents', {
      scopeType: 'TEAM', scopeId: team!.id, title: longTitle, priority: 'MEDIUM',
    })

    const confirmTitle = `${RUN_TAG} confirm`
    await create(api, admin.token, '/incidents', {
      scopeType: 'TEAM', scopeId: team!.id, title: confirmTitle, priority: 'MEDIUM',
    })

    // 他テナント・SYSTEM_ADMIN・未ログイン: URL を直打ちしても情報を得られない
    for (const [email, session] of [[OUTSIDER, outsider], [SYSTEM_ADMIN, operator], [null, null]] as const) {
      for (const target of [teamTarget, orgTarget]) {
        const incidentId = hiddenIds[target.type]
        if (session) {
          const list = await api.get(`${API}/incidents?scopeType=${target.type}&scopeId=${target.scope.id}`, { headers: headers(session.token) })
          expect(list.status(), `${email} の一覧 ${target.type}`).toBe(403)
          const detail = await api.get(`${API}/incidents/${incidentId}`, { headers: headers(session.token) })
          expect(detail.status(), `${email} の詳細 ${target.type}`).toBe(404)
        }
        for (const [path, denied] of [[target.base, LIST_FAILED], [`${target.base}?incidentId=${incidentId}`, NOT_VISIBLE]] as const) {
          await withPage(browser, email, async (page) => {
            const allowed: string[] = []
            page.on('response', (r) => { if (r.url().includes('/api/v1/incidents') && r.ok()) allowed.push(r.url()) })
            await page.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
            if (!email) await page.waitForURL(/\/login/, { timeout: 90_000 })
            // 画面ごと「見つかりません」になるか、画面は開いても BE が拒む
            else await expect(page.getByTestId('scope-not-found').or(page.getByText(denied, { exact: true }))).toBeVisible({ timeout: 90_000 })
            await expect(page.getByText(RUN_TAG)).toHaveCount(0)
            expect(allowed, `${email} ${path}`).toEqual([])
          })
        }
      }
    }

    // SUPPORTER: 報告もカテゴリ管理も出ない
    await withPage(browser, SUPPORTER, async (page) => {
      for (const target of [teamTarget, orgTarget]) {
        await openWithPermissions(page, target.base)
        await expect(page.getByText(LIST_FAILED, { exact: true })).toBeVisible({ timeout: 60_000 })
        await expect(button(page, '報告')).toHaveCount(0)
        await expect(button(page, 'カテゴリ管理')).toHaveCount(0)
      }
    })

    await withPage(browser, ADMIN, (page) => expectLongTitleFits(page, teamTarget.base, longTitle))
    await withPage(browser, ADMIN, async (page) => {
      await expectLastFilterWins(page, teamTarget.base, confirmTitle)
      await expectConfirmIsSafe(page, teamTarget.base, confirmTitle)
    })

    // 管理者: 担当者の割当・状態の変更・削除の確認（チーム・組織）、カテゴリの削除の確認
    await withPage(browser, ADMIN, async (page) => {
      for (const [target, title, assignee] of [
        [teamTarget, teamTitle, member],
        [orgTarget, orgTitle, admin],
      ] as const) {
        await openWithPermissions(page, target.base)
        await page.getByRole('button').filter({ hasText: title }).click()
        await page.waitForURL(/[?&]incidentId=\d+/)
        const incidentId = new URL(page.url()).searchParams.get('incidentId')!
        await operateDetail(page, title, await candidateName(api, admin.token, incidentId, assignee.userId))
      }

      await openWithPermissions(page, teamTarget.base)
      await button(page, 'カテゴリ管理').click()
      const dialog = page.getByRole('dialog').filter({ hasText: 'カテゴリ管理' })
      const card = dialog.locator('div.rounded-lg.border').filter({ hasText: categoryName })
      const confirm = page.locator('.p-confirmdialog')
      await card.locator('button:has(.pi-trash)').click()
      await button(confirm, 'キャンセル').click()
      await expect(confirm).toHaveCount(0)
      await expect(card).toBeVisible()
      await card.locator('button:has(.pi-trash)').click()
      await button(confirm, '削除').click()
      await toast(page, 'カテゴリを削除しました')
      await expect(card).toHaveCount(0)
    })
  } catch (error) {
    testFailure = error
  } finally {
    const clean = (label: string, statement: string): void => {
      try {
        mysql(statement)
      } catch (error) {
        cleanupErrors.push(`${label}: ${error instanceof Error ? error.message : String(error)}`)
      }
    }
    const incidents = `SELECT id FROM incidents WHERE LEFT(title, ${RUN_TAG.length}) = '${RUN_TAG}'`
    for (const table of ['incident_assignments', 'incident_comments', 'incident_status_histories']) {
      clean(table, `DELETE FROM ${table} WHERE incident_id IN (${incidents})`)
    }
    clean('incidents', `DELETE FROM incidents WHERE LEFT(title, ${RUN_TAG.length}) = '${RUN_TAG}'`)
    clean('incident_categories', `DELETE FROM incident_categories WHERE LEFT(name, ${RUN_TAG.length}) = '${RUN_TAG}'`)
    for (const { userId, scopeType, scopeId, roleKind } of insertedMemberships) {
      clean(`${roleKind} ${scopeType} membership`, `DELETE FROM memberships WHERE user_id=${userId} AND scope_type='${scopeType}' AND scope_id=${scopeId} AND role_kind='${roleKind}'`)
    }
    await api.dispose()
  }
  if (testFailure) throw testFailure
  if (cleanupErrors.length > 0) throw new Error(`CMP-261225-2346 fixture cleanup failed\n${cleanupErrors.join('\n')}`)
})
