/** 実BE/FEと破棄可能DB専用。APIはログイン・前提データ・片付けのみ。
 * 組織ボードに削除APIがないため、テスト終了後にDBを破棄する。
 * CORKBOARD_MODE=open|closed と CORKBOARD_TEAM_ID/SLUG、CORKBOARD_ORG_ID/SLUG が必要。
 * closed時は事前作成したボードの CORKBOARD_CLOSED_BOARD_ID/NAME も指定する。
 */
import { expect, test, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'
const required = (key: string) => {
  const v = process.env[key]
  if (!v) throw new Error(`${key} required`)
  return v
}
const baseURL = required('BASE_URL')
const api = required('API_BASE_URL'),
  mode = required('CORKBOARD_MODE')
const teamId = required('CORKBOARD_TEAM_ID'),
  teamSlug = required('CORKBOARD_TEAM_SLUG')
const orgId = required('CORKBOARD_ORG_ID'),
  orgSlug = required('CORKBOARD_ORG_SLUG')
if (!['open', 'closed'].includes(mode)) throw new Error('CORKBOARD_MODE must be open or closed')
const password = process.env.TEST_USER_PASSWORD ?? 'TestPass2026!'
const admin = { email: process.env.TEST_ADMIN_EMAIL ?? 'e2e-admin@test.mannschaft.local', password }
const member = { email: process.env.TEST_USER_EMAIL ?? 'e2e-user@test.mannschaft.local', password }
const outsider = {
  email: process.env.TEST_OUTSIDER_EMAIL ?? 'e2e-outsider@test.mannschaft.local',
  password,
}
const teamPath = `/teams/${teamSlug}`,
  orgPath = `/organizations/${orgSlug}`
const tag = `CB-${Date.now()}`
test.use({ storageState: { cookies: [], origins: [] } })
async function visit(page: Page, path: string) {
  await page.goto(path, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
}

async function dismissPermissionSetup(page: Page) {
  await page.addLocatorHandler(
    page.getByRole('button', { name: 'あとで決める', exact: true }),
    async (later) => {
      await later.click()
    },
  )
}

async function openScopeSidebar(page: Page) {
  const toggle = page.getByTestId('scope-sidebar-toggle')
  const drawer = page.getByRole('dialog').filter({ has: page.getByRole('navigation') })
  await expect(async () => {
    if (!(await drawer.isVisible())) await toggle.click()
    await expect(drawer.getByRole('button', { name: 'ホーム' })).toBeVisible()
  }).toPass({ timeout: 25_000 })
  return drawer
}

test('開放: 作成・スコープ導線・共有一覧と越境拒否', async ({ browser }) => {
  test.skip(mode !== 'open', '開放状態で実行')
  const contextOptions = { baseURL, locale: 'ja-JP' }
  const ac = await browser.newContext(contextOptions)
  const mc = await browser.newContext(contextOptions)
  const oc = await browser.newContext(contextOptions)
  const a = await ac.newPage(),
    m = await mc.newPage(),
    o = await oc.newPage()
  let teamBoard = 0,
    personalBoard = 0
  const teamName = `${tag} team`,
    orgName = `${tag} org`,
    personalName = `${tag} personal`
  try {
    await dismissPermissionSetup(a)
    await loginViaApi(a, admin, { apiBaseUrl: api })
    await loginViaApi(m, member, { apiBaseUrl: api })
    await loginViaApi(o, outsider, { apiBaseUrl: api })
    const create = async (path: string, name: string) => {
      const res = await a.request.post(`${api}${path}`, { data: { name } })
      expect(res.status(), await res.text()).toBe(201)
      return ((await res.json()) as { data: { id: number } }).data.id
    }
    teamBoard = await create(`/api/v1/teams/${teamId}/corkboards`, teamName)
    await create(`/api/v1/organizations/${orgId}/corkboards`, orgName)
    for (const [page, role] of [
      [a, 'ADMIN'],
      [m, 'MEMBER'],
    ] as const) {
      const scopes = [
        { path: teamPath, category: 'タスク・進行', name: teamName },
        { path: orgPath, category: '業務・運用', name: orgName },
      ]
      for (const { path, category, name } of scopes) {
        await test.step(`${role} ${path} のナビから一覧と詳細を開く`, async () => {
          await visit(page, path)
          const drawer = await openScopeSidebar(page)
          await drawer.getByRole('button', { name: category }).click()
          await drawer.getByRole('link', { name: 'コルクボード' }).click()
          await expect(page).toHaveURL(new RegExp(`${path}/corkboards`))
          await page.getByRole('link', { name }).click()
          await expect(page.getByText(name, { exact: true }).first()).toBeVisible()
        })
      }
    }
    await visit(m, '/corkboard')
    await expect(m.getByRole('link', { name: new RegExp(teamName) })).toBeVisible()
    await m.getByRole('textbox', { name: /名前|ボード名/ }).fill(personalName)
    const created = m.waitForResponse(
      (r) => r.url().endsWith('/api/v1/users/me/corkboards') && r.request().method() === 'POST',
    )
    await m.getByRole('button', { name: /作成/ }).click()
    const response = await created
    expect(response.status()).toBe(201)
    personalBoard = ((await response.json()) as { data: { id: number } }).data.id
    await expect(m).toHaveURL(new RegExp(`/corkboard/${personalBoard}`))
    await expect(m.getByText(personalName, { exact: true }).first()).toBeVisible()
    await visit(m, '/corkboard')
    await expect(m.getByRole('link', { name: new RegExp(personalName) })).toBeVisible()
    await visit(o, '/corkboard')
    await expect(o.getByText(teamName, { exact: true })).toHaveCount(0)
    await visit(o, `/corkboard/${teamBoard}`)
    await expect(o.getByText(teamName, { exact: true })).toHaveCount(0)
    await expect(o.locator('main')).toContainText(/見つか|取得|エラー|権限/)
    await visit(o, `${teamPath}/corkboards`)
    await expect(o.getByText(teamName, { exact: true })).toHaveCount(0)
  } finally {
    if (personalBoard)
      expect
        .soft((await m.request.delete(`${api}/api/v1/users/me/corkboards/${personalBoard}`)).ok())
        .toBeTruthy()
    if (teamBoard)
      expect
        .soft(
          (await a.request.delete(`${api}/api/v1/teams/${teamId}/corkboards/${teamBoard}`)).ok(),
        )
        .toBeTruthy()
    await Promise.all([ac.close(), mc.close(), oc.close()])
  }
})

test('閉鎖: 入口と直URLから名前を漏らさない', async ({ page }) => {
  test.skip(mode !== 'closed', '閉鎖状態で実行')
  const id = required('CORKBOARD_CLOSED_BOARD_ID'),
    name = required('CORKBOARD_CLOSED_BOARD_NAME')
  await loginViaApi(page, member, { apiBaseUrl: api })
  for (const path of [teamPath, orgPath]) {
    await visit(page, path)
    const drawer = await openScopeSidebar(page)
    await expect(drawer.locator(`a[href="${path}/corkboards"]`)).toHaveCount(0)
    await visit(page, `${path}/corkboards`)
    await expect(page.getByText(name, { exact: true })).toHaveCount(0)
  }
  await visit(page, `/corkboard/${id}`)
  await expect(page.getByText(name, { exact: true })).toHaveCount(0)
  await visit(page, '/corkboard')
  await expect(page.getByText(name, { exact: true })).toHaveCount(0)
  // 閉鎖APIの防御契約を画面確認に加えて直接確認する。
  const closed = await page.request.get(`${api}/api/v1/users/me/corkboards/shared-teams`)
  expect(closed.status()).toBe(403)
  expect(await closed.text()).not.toContain(name)
})
