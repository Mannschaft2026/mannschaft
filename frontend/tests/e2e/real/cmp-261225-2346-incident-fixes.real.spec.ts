/**
 * インシデント（F07.6）の既存不備の修正 — 実機 E2E（CMP-261225-2346）
 *
 * API モックなし。実 BE・実 FE・実 MySQL・実ブラウザで次を確かめる。対象の操作は画面から行う。
 *   - チームの一般メンバーが画面から報告でき、「報告済み」と表示され、「報告済み」の絞り込みで出る。カテゴリ管理は出ない
 *   - チームと組織の管理者が候補から名前で担当者を割り当て、再読込後も残る。状態を変えられる
 *   - インシデントとカテゴリの削除は、確認ダイアログでキャンセルすると消えず、承諾すると消える
 *   - 他テナント・SYSTEM_ADMIN・未ログインは URL を直打ちしても情報を得られない（一覧 403・詳細 404）
 *   - SUPPORTER には報告もカテゴリ管理も出ない
 *
 * API はログイン・前提データ・後始末と、拒否の応答コードの確認にだけ使う。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   E2E_MYSQL_USER=... E2E_MYSQL_PASSWORD=... npx playwright test \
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
const PASSWORD = 'TestPass2026!'
/** チーム・組織の ADMIN（SYSTEM_ADMIN ではない）。 */
const ADMIN = 'e2e-dummy-1@test.mannschaft.local'
/** そのチームの一般メンバー。組織には属さない。 */
const MEMBER = 'e2e-user@test.mannschaft.local'
const OUTSIDER = 'e2e-outsider@test.mannschaft.local'
const SUPPORTER = 'e2e-supporter@test.mannschaft.local'
const SYSTEM_ADMIN = 'e2e-operator@test.mannschaft.local'
const RUN_TAG = `CMP2346_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`
const LIST_FAILED = 'インシデント一覧を表示できませんでした'
const NOT_VISIBLE = '見つからないか閲覧権限がありません'

type Session = { token: string; userId: number; displayName: string }
type Scope = { id: number; slug: string; role: string }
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
    'exec', 'mannschaft-mysql', 'mysql', `-u${MYSQL_USER}`, `-p${MYSQL_PASSWORD}`, 'mannschaft',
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
  const data = ((await me.json()) as { data: { id: number; displayName: string } }).data
  return { token, userId: data.id, displayName: data.displayName }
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

  for (const status of ['受付済み', '対応中']) {
    await button(page, 'ステータス変更').click()
    await choose(page, dialog.locator('.p-select'), status)
    await button(dialog, '変更').click()
    await expect(dialog).toHaveCount(0)
    await expect(page.getByRole('main').last().getByText(status, { exact: true })).toBeVisible()
  }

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

test('CMP-261225-2346: 報告・担当者の割当・削除の確認と、ロール横断の秘匿', async ({ browser }) => {
  const api = await pwRequest.newContext()
  let insertedSupporter: { userId: number; teamId: number } | null = null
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
    expect((await scopes(api, supporter.token, 'teams')).some((s) => s.id === team!.id), 'SUPPORTERは事前に未所属').toBe(false)
    mysql(`INSERT INTO memberships (user_id,scope_type,scope_id,role_kind,joined_at,created_at,updated_at)
      VALUES (${supporter.userId},'TEAM',${team!.id},'SUPPORTER',UTC_TIMESTAMP(),UTC_TIMESTAMP(),UTC_TIMESTAMP())`)
    insertedSupporter = { userId: supporter.userId, teamId: team!.id }

    // 一般メンバー: 画面から報告し、「報告済み」で表示・絞り込みできる
    const teamTitle = `${RUN_TAG} member-report`
    await withPage(browser, MEMBER, async (page) => {
      await openWithPermissions(page, teamTarget.base)
      await expect(button(page, '報告')).toBeVisible({ timeout: 60_000 })
      await expect(button(page, 'カテゴリ管理')).toHaveCount(0)
      await button(page, '報告').click()
      const dialog = page.getByRole('dialog')
      await dialog.getByPlaceholder('インシデントのタイトル', { exact: true }).fill(teamTitle)
      await button(dialog, '報告').click()
      await toast(page, 'インシデントを報告しました')
      const row = page.getByRole('button').filter({ hasText: teamTitle })
      await expect(row).toContainText('報告済み')

      const filter = page.getByRole('main').last().locator('.p-select').first()
      await choose(page, filter, 'クローズ')
      await expect(row).toHaveCount(0)
      const filtered = page.waitForResponse((r) => r.url().includes('/api/v1/incidents?') && r.url().includes('status=REPORTED'))
      await choose(page, filter, '報告済み')
      expect((await filtered).status()).toBe(200)
      await expect(row).toBeVisible()
    })

    // 組織の前提データ（拒否の確認にも使う）
    const orgTitle = `${RUN_TAG} org-incident`
    const orgIncidentId = await create(api, admin.token, '/incidents', {
      scopeType: 'ORGANIZATION', scopeId: org!.id, title: orgTitle, priority: 'MEDIUM',
    })
    const categoryName = `${RUN_TAG} category`
    await create(api, admin.token, '/incidents/categories', {
      scopeType: 'TEAM', scopeId: team!.id, name: categoryName,
    })
    const hiddenTitle = `${RUN_TAG} hidden`
    const hiddenIds = {
      TEAM: await create(api, admin.token, '/incidents', {
        scopeType: 'TEAM', scopeId: team!.id, title: hiddenTitle, priority: 'MEDIUM',
      }),
      ORGANIZATION: orgIncidentId,
    }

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
      await openWithPermissions(page, teamTarget.base)
      await expect(page.getByText(LIST_FAILED, { exact: true })).toBeVisible({ timeout: 60_000 })
      await expect(button(page, '報告')).toHaveCount(0)
      await expect(button(page, 'カテゴリ管理')).toHaveCount(0)
    })

    // 管理者: 担当者の割当・状態の変更・削除の確認（チーム・組織）、カテゴリの削除の確認
    await withPage(browser, ADMIN, async (page) => {
      for (const [target, title, assigneeName] of [
        [teamTarget, teamTitle, member.displayName],
        [orgTarget, orgTitle, admin.displayName],
      ] as const) {
        await openWithPermissions(page, target.base)
        await page.getByRole('button').filter({ hasText: title }).click()
        await operateDetail(page, title, assigneeName)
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
    if (insertedSupporter) {
      clean('SUPPORTER membership', `DELETE FROM memberships WHERE user_id=${insertedSupporter.userId} AND scope_type='TEAM' AND scope_id=${insertedSupporter.teamId} AND role_kind='SUPPORTER'`)
    }
    await api.dispose()
  }
  if (testFailure) throw testFailure
  if (cleanupErrors.length > 0) throw new Error(`CMP-261225-2346 fixture cleanup failed\n${cleanupErrors.join('\n')}`)
})
