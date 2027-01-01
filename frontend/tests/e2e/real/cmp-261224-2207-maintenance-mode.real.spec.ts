import { expect, request as playwrightRequest, test } from '@playwright/test'
import type { APIRequestContext, Browser, Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * CMP-261224-2207 第3陣（画面）の実機E2E（モックなし・実BE・実DB）。AC-28〜32。
 *
 * 稼働モードを切り替えるので、専用の BE・FE・DB・Valkey でだけ実行する。
 *   BASE_URL=http://localhost:3047 API_BASE_URL=http://localhost:8127 \
 *   E2E_SYSADMIN_EMAIL=... E2E_SYSADMIN_PASSWORD=... E2E_MEMBER_EMAIL=... E2E_MEMBER_PASSWORD=... \
 *   E2E_ORG_ADMIN_EMAIL=... E2E_ORG_ADMIN_PASSWORD=... \
 *     npx playwright test -c playwright-cmp261224-2207.config.ts
 * 利用者の前提: SYSTEM_ADMIN（2FA なし・所属なし）、権限の無い一般利用者、組織の管理者。タイムゾーンはいずれも Asia/Tokyo。
 * 後始末: 各テストの後で稼働モードを NORMAL に戻し、作った予定を取り消す。
 */
const API = process.env.API_BASE_URL!
const FE = process.env.BASE_URL!
const PHONE = { width: 390, height: 844 }
const DESKTOP = { width: 1280, height: 800 }
const MODE_PATH = '/api/v1/system-admin/maintenance-mode'

function credentials(kind: 'SYSADMIN' | 'MEMBER' | 'ORG_ADMIN') {
  const email = process.env[`E2E_${kind}_EMAIL`]
  const password = process.env[`E2E_${kind}_PASSWORD`]
  // 前提が無いときは skip せず赤にする（未実施を緑に見せない）
  if (!email || !password) throw new Error(`E2E_${kind}_EMAIL / E2E_${kind}_PASSWORD が未設定です`)
  return { email, password }
}

let operator: APIRequestContext
let operatorToken: string
const createdSchedules: number[] = []

async function asOperator(method: 'get' | 'put' | 'post' | 'delete' | 'patch', path: string, data?: unknown) {
  const response = await operator[method](`${API}${path}`, {
    headers: { Authorization: `Bearer ${operatorToken}` }, ...(data ? { data } : {}),
  })
  if (!response.ok()) throw new Error(`${method} ${path}: ${response.status()} ${await response.text()}`)
  return response
}
const setMode = (mode: 'NORMAL' | 'READ_ONLY' | 'MAINTENANCE') => asOperator('put', MODE_PATH, { mode })
const currentMode = async () => (await (await asOperator('get', MODE_PATH)).json()).data.mode as string

/** 全サーバーへの反映（最大5秒）を待つ。 */
async function waitPublicMode(mode: string) {
  await expect.poll(async () => {
    const res = await operator.get(`${API}/api/v1/public/maintenance-status`)
    return (await res.json()).data.mode
  }, { timeout: 40_000 }).toBe(mode)
}

async function openAs(browser: Browser, who: Parameters<typeof credentials>[0], viewport = DESKTOP) {
  const context = await browser.newContext({
    baseURL: FE, storageState: { cookies: [], origins: [] }, locale: 'ja-JP', timezoneId: 'Asia/Tokyo', viewport,
  })
  const page = await context.newPage()
  await loginViaApi(page, credentials(who), { apiBaseUrl: API })
  return { context, page }
}
async function goto(page: Page, path: string) {
  await page.goto(`${FE}${path}`)
  await waitForHydration(page)
}

async function expectFits(page: Page, testid: string) {
  const target = page.getByTestId(testid).first()
  await expect(target).toBeVisible()
  const box = (await target.boundingBox())!
  const width = page.viewportSize()!.width
  expect(box.x).toBeGreaterThanOrEqual(0)
  expect(box.x + box.width).toBeLessThanOrEqual(width + 0.5)
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
  expect(overflow).toBeLessThanOrEqual(0)
}

test.beforeAll(async () => {
  operator = await playwrightRequest.newContext()
  const res = await operator.post(`${API}/api/v1/auth/login`, { data: credentials('SYSADMIN') })
  if (!res.ok()) throw new Error(`運営のログインに失敗: ${res.status()} ${await res.text()}`)
  operatorToken = (await res.json()).data.accessToken
})
test.afterEach(async () => {
  await setMode('NORMAL')
  for (const id of createdSchedules.splice(0)) {
    await asOperator('delete', `/api/v1/system-admin/maintenance-schedules/${id}`)
  }
  await waitPublicMode('NORMAL')
})
test.afterAll(async () => {
  await operator.dispose()
})

for (const [label, viewport] of [['390px', PHONE], ['デスクトップ', DESKTOP]] as const) {
  test(`AC-28 予告バナーが ${label} で崩れず、利用者のタイムゾーンで日時が出る（message なし）`, async ({ browser }) => {
    const startsAt = new Date(Math.ceil((Date.now() + 2 * 3600_000) / 60_000) * 60_000)
    const title = `E2E予告-${Date.now()}-折り返しを確かめるための長めの題名です`
    const created = await asOperator('post', '/api/v1/system-admin/maintenance-schedules', {
      title, mode: 'READ_ONLY', startsAt: startsAt.toISOString(), endsAt: new Date(startsAt.getTime() + 3600_000).toISOString(),
    })
    createdSchedules.push((await created.json()).data.id)

    const { context, page } = await openAs(browser, 'MEMBER', viewport)
    await goto(page, '/dashboard')
    const notice = page.getByTestId('maintenance-notice').filter({ hasText: title })
    await expect(notice).toBeVisible()
    const clock = new Intl.DateTimeFormat('ja-JP', { timeZone: 'Asia/Tokyo', hour: '2-digit', minute: '2-digit' }).format(startsAt)
    await expect(notice).toContainText(clock)
    await expect(notice).not.toContainText('null')
    await expectFits(page, 'maintenance-notice')
    await context.close()
  })

  test(`AC-28/29 閲覧のみと完全メンテナンスの表示が ${label} で崩れない`, async ({ browser }) => {
    const { context, page } = await openAs(browser, 'MEMBER', viewport)
    await setMode('READ_ONLY')
    await waitPublicMode('READ_ONLY')
    await goto(page, '/dashboard')
    await expectFits(page, 'maintenance-read-only-banner')
    await setMode('MAINTENANCE')
    await waitPublicMode('MAINTENANCE')
    await page.reload()
    await expectFits(page, 'maintenance-screen')
    await context.close()
  })
}

test('AC-29 完全メンテナンスで案内画面になり、復旧後60秒以内に同じ画面へ戻る。ログアウトも汎用トーストも出ない', async ({ browser }) => {
  const { context, page } = await openAs(browser, 'MEMBER')
  await goto(page, '/dashboard')
  await expect(page.getByTestId('maintenance-screen')).toHaveCount(0)

  await setMode('MAINTENANCE')
  // 開いたままの画面は次の見直し（60秒）で切り替わる
  await expect(page.getByTestId('maintenance-screen')).toBeVisible({ timeout: 75_000 })
  await expect(page).toHaveURL(/\/dashboard$/)
  await expect(page.locator('.p-toast-message-error')).toHaveCount(0)

  await setMode('NORMAL')
  // 反映の5秒と画面の60秒
  await expect(page.getByTestId('maintenance-screen')).toHaveCount(0, { timeout: 66_000 })
  await expect(page).toHaveURL(/\/dashboard$/)
  expect(await page.evaluate(() => localStorage.getItem('currentUser'))).not.toBeNull()
  await page.reload()
  await waitForHydration(page)
  await expect(page).toHaveURL(/\/dashboard$/)
  await context.close()
})

test('AC-29 閲覧のみから完全メンテナンス・復旧まで、入力中の下書きが残る', async ({ browser }) => {
  const { context, page } = await openAs(browser, 'MEMBER')
  await goto(page, '/settings/profile')
  const field = page.locator('input[type="text"]').first()
  await expect(field).toBeVisible()
  const draft = `下書き-${Date.now()}`
  await field.fill(draft)

  await setMode('READ_ONLY')
  await expect(page.getByTestId('maintenance-read-only-banner')).toBeVisible({ timeout: 75_000 })
  await expect(field).toHaveValue(draft)
  await setMode('MAINTENANCE')
  await expect(page.getByTestId('maintenance-screen')).toBeVisible({ timeout: 75_000 })
  await setMode('NORMAL')
  await expect(page.getByTestId('maintenance-screen')).toHaveCount(0, { timeout: 66_000 })
  await expect(page.getByTestId('maintenance-read-only-banner')).toHaveCount(0)
  await expect(field).toHaveValue(draft)
  await context.close()
})

test('AC-29 公開ページは SSR の HTML（JavaScript 無効）でも案内を出す', async ({ browser }) => {
  await setMode('MAINTENANCE')
  await waitPublicMode('MAINTENANCE')
  const context = await browser.newContext({ baseURL: FE, javaScriptEnabled: false, storageState: { cookies: [], origins: [] } })
  const page = await context.newPage()
  // SSR 側の短時間キャッシュが切れるまで取り直す
  await expect(async () => {
    await page.goto(`${FE}/help`)
    await expect(page.getByTestId('maintenance-screen')).toBeVisible({ timeout: 2_000 })
  }).toPass({ timeout: 40_000 })
  await context.close()
})

test('AC-29 閲覧のみでは書き込みが ADMIN_010 になり、画面はバナーを出したままログアウトしない', async ({ browser }) => {
  const { context, page } = await openAs(browser, 'MEMBER')
  await goto(page, '/settings')
  await setMode('READ_ONLY')
  await waitPublicMode('READ_ONLY')
  // 保存操作は画面の構成に依存しないよう、ブラウザの Cookie で書き込みを1本送る（保存失敗の文言は use-api-503.spec.ts で見る）
  const write = await page.request.put(`${API}/api/v1/users/me/profile`, { data: {} })
  expect(write.status()).toBe(503)
  expect((await write.json()).error.code).toBe('ADMIN_010')
  await page.reload()
  await waitForHydration(page)
  await expect(page.getByTestId('maintenance-read-only-banner')).toBeVisible()
  await expect(page).toHaveURL(/\/settings/)
  await context.close()
})

test('AC-30 完全メンテナンス中に /login から /admin/maintenance まで進み、通常へ戻せる', async ({ browser }) => {
  await setMode('MAINTENANCE')
  await waitPublicMode('MAINTENANCE')
  const context = await browser.newContext({ baseURL: FE, storageState: { cookies: [], origins: [] }, locale: 'ja-JP', timezoneId: 'Asia/Tokyo' })
  const page = await context.newPage()
  await goto(page, '/login')
  await expect(page.getByTestId('maintenance-screen')).toHaveCount(0)
  const { email, password } = credentials('SYSADMIN')
  await page.locator('#email').fill(email)
  await page.locator('#password input, input#password').first().fill(password)
  await page.locator('#login-form button[type="submit"]').click()
  await expect(page).not.toHaveURL(/\/login/)
  await goto(page, '/admin/maintenance')
  await expect(page).toHaveURL(/\/admin\/maintenance$/)
  await expect(page.getByTestId('maintenance-screen')).toHaveCount(0)
  await expect(page.getByTestId('maintenance-current-mode')).toContainText('完全メンテナンス')
  await page.getByTestId('maintenance-mode-switch-NORMAL').click()
  const dialog = page.getByRole('alertdialog')
  // 通常へ戻すときも確認ダイアログは必ず出る
  await expect(dialog).toBeVisible()
  await dialog.getByRole('button').last().click()
  await expect.poll(currentMode).toBe('NORMAL')
  await expect(page.getByTestId('maintenance-current-mode')).toContainText('通常')
  await context.close()
})

test('AC-31 権限の無い利用者と組織の管理者は、URL 直打ちでも切り替えられない（運営には出る）', async ({ browser }) => {
  // 先に運営で切替が出ることを確かめる（下の「出ない」が空振りでないこと）
  const admin = await openAs(browser, 'SYSADMIN')
  await goto(admin.page, '/admin/maintenance')
  await expect(admin.page.getByTestId('maintenance-mode-switch-MAINTENANCE')).toBeVisible()
  await admin.context.close()

  for (const who of ['MEMBER', 'ORG_ADMIN'] as const) {
    const { context, page } = await openAs(browser, who)
    await goto(page, '/admin/maintenance')
    await expect(page, who).not.toHaveURL(/\/admin\/maintenance/)
    await expect(page.getByTestId('maintenance-mode-switch-MAINTENANCE'), who).toHaveCount(0)
    const put = await page.request.put(`${API}${MODE_PATH}`, { data: { mode: 'MAINTENANCE' } })
    expect(put.status(), who).toBe(403)
    await context.close()
  }
  expect(await currentMode()).toBe('NORMAL')
})

test('AC-32 即時切替と「開始」は、確認を取り消すと何も送らない', async ({ browser }) => {
  const startsAt = new Date(Date.now() + 30 * 24 * 3600_000)
  const title = `E2E確認-${Date.now()}`
  const created = await asOperator('post', '/api/v1/system-admin/maintenance-schedules', {
    title, mode: 'READ_ONLY', startsAt: startsAt.toISOString(), endsAt: new Date(startsAt.getTime() + 3600_000).toISOString(),
  })
  createdSchedules.push((await created.json()).data.id)

  const { context, page } = await openAs(browser, 'SYSADMIN')
  const sent: string[] = []
  page.on('request', (r) => {
    if (r.method() !== 'GET' && r.method() !== 'OPTIONS' && /\/system-admin\/maintenance/.test(r.url())) sent.push(r.url())
  })
  await goto(page, '/admin/maintenance')
  const dialog = page.getByRole('alertdialog')
  for (const open of [
    () => page.getByTestId('maintenance-mode-switch-READ_ONLY').click(),
    () => page.getByTestId('maintenance-mode-switch-MAINTENANCE').click(),
    () => page.getByRole('row').filter({ hasText: title }).getByRole('button', { name: '開始' }).click(),
  ]) {
    await open()
    await expect(dialog).toBeVisible()
    await dialog.getByRole('button', { name: 'キャンセル' }).click()
    await expect(dialog).toBeHidden()
  }
  expect(sent).toEqual([])
  expect(await currentMode()).toBe('NORMAL')
  await context.close()
})
