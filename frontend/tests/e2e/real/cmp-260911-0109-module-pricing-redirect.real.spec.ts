import { expect, test } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

// 専用 seed と実 API・実ブラウザを使用。閉鎖環境は別プロセスで実行する。
const API = process.env.API_BASE_URL ?? 'http://localhost:8080'
const closed = process.env.CMP_0109_SCOPE_CLOSED === '1'
const password = process.env.TEST_USER_PASSWORD
const accounts = {
  operator: 'e2e-operator@test.mannschaft.local',
  user: 'e2e-user@test.mannschaft.local',
  tenantAdmin: 'e2e-dummy-1@test.mannschaft.local',
} as const

test.use({ storageState: { cookies: [], origins: [] }, trace: 'off', video: 'off', screenshot: 'off' })
test.setTimeout(180_000)

test.beforeAll(async ({ request }) => {
  const response = await request.get(`${API}/api/v1/public/feature-flags`)
  expect(response.status()).toBe(200)
  const flags = (await response.json()).data as { flagKey: string; enabled: boolean }[]
  const scope = flags.find(flag => flag.flagKey === 'FEATURE_EXTENDED_SCOPE_ENABLED')
  expect(scope, '公開範囲フラグが存在する').toBeDefined()
  expect(scope!.enabled, '実行環境の公開範囲設定').toBe(!closed)
})

for (const actor of ['operator', 'user', 'tenantAdmin', 'anonymous'] as const) {
  test(`${actor}: 旧 URL のアクセス制御と旧 API 非呼出`, async ({ browser, baseURL }) => {
    const context = await browser.newContext({ baseURL, locale: 'ja-JP' })
    const page = await context.newPage()
    const oldRequests: string[] = []
    const destinationRequests: string[] = []
    page.on('request', request => {
      if (new URL(request.url()).pathname.startsWith('/system-admin/price-revisions')) destinationRequests.push(request.method())
      if (new URL(request.url()).pathname.startsWith('/api/v1/system-admin/module-pricing')) oldRequests.push(request.method())
    })
    try {
      if (actor !== 'anonymous') {
        if (!password) throw new Error('TEST_USER_PASSWORD が未設定')
        await loginViaApi(page, { email: accounts[actor], password }, { apiBaseUrl: API, deferNavigation: true })
        const me = await page.request.get(`${API}/api/v1/users/me`)
        expect(me.status()).toBe(200)
        const identity = (await me.json()).data as { email: string; systemRole: string | null }
        expect(identity.email).toBe(accounts[actor])
        if (actor === 'operator') expect(identity.systemRole).toBe('SYSTEM_ADMIN')
        else expect(identity.systemRole).not.toBe('SYSTEM_ADMIN')
      }
      if (!closed) {
        const ssr = await context.request.get('/admin/module-pricing', { maxRedirects: 0, headers: { Accept: 'text/html' } })
        expect(ssr.status()).toBe(200)
        expect(ssr.headers().location ?? '').not.toContain('/system-admin/price-revisions')
        expect(await ssr.text()).not.toContain('価格改定一覧')
      }
      const response = await page.goto('/admin/module-pricing', { waitUntil: 'domcontentloaded' })
      if (closed) {
        expect(response?.status()).toBe(404)
        await expect(page.getByTestId('error-page-feature-disabled')).toHaveCount(1)
        expect(destinationRequests).toEqual([])
        await expect(page.getByRole('heading', { name: '価格改定一覧' })).toHaveCount(0)
      } else if (actor === 'operator') {
        await expect(page).toHaveURL(/\/system-admin\/price-revisions\/?$/, { timeout: 60_000 })
        await waitForHydration(page)
        await expect(page.getByRole('heading', { name: '価格改定一覧' })).toBeVisible({ timeout: 60_000 })
      } else {
        await expect(page).toHaveURL(actor === 'anonymous' ? /\/login(?:\?|$)/ : /\/dashboard(?:\?|$)/, { timeout: 60_000 })
        await waitForHydration(page)
        await expect(page.getByRole('heading', { name: '価格改定一覧' })).toHaveCount(0)
        await expect(page.getByRole('button', { name: 'create-price-revision' })).toHaveCount(0)
        expect(destinationRequests).toEqual([])
      }
      expect(oldRequests).toEqual([])
    } finally { await context.close() }
  })
}

test('運営: 課金マスタの既存リンクから価格改定の作成フォームを開く', async ({ browser, baseURL }) => {
  test.skip(closed, '公開範囲閉鎖環境では導線を検証しない')
  if (!password) throw new Error('TEST_USER_PASSWORD が未設定')
  const context = await browser.newContext({ baseURL, locale: 'ja-JP' })
  const page = await context.newPage()
  const oldRequests: string[] = []
  page.on('request', request => {
    if (new URL(request.url()).pathname.startsWith('/api/v1/system-admin/module-pricing')) oldRequests.push(request.method())
  })
  try {
    await loginViaApi(page, { email: accounts.operator, password }, { apiBaseUrl: API, deferNavigation: true })
    await page.goto('/system-admin/billing', { waitUntil: 'domcontentloaded' })
    await waitForHydration(page)
    const link = page.locator('a[href="/system-admin/price-revisions"]').first()
    await expect(link).toBeVisible({ timeout: 60_000 })
    await link.click()
    await expect(page).toHaveURL(/\/system-admin\/price-revisions\/?$/)
    await expect(page.getByRole('heading', { name: '価格改定一覧' })).toBeVisible()
    await page.getByRole('button', { name: 'create-price-revision' }).click()
    await expect(page.getByRole('dialog', { name: '価格改定を作成' })).toBeVisible()
    expect(oldRequests).toEqual([])
  } finally { await context.close() }
})

test('運営: 390px の検索結果ゼロ件を表示する', async ({ browser, baseURL }) => {
  test.skip(closed, '開放環境で検証')
  if (!password) throw new Error('TEST_USER_PASSWORD が未設定')
  const context = await browser.newContext({ baseURL, locale: 'ja-JP', viewport: { width: 390, height: 844 } })
  const page = await context.newPage()
  const oldRequests: string[] = []
  page.on('request', request => {
    if (new URL(request.url()).pathname.startsWith('/api/v1/system-admin/module-pricing')) oldRequests.push(request.method())
  })
  try {
    await loginViaApi(page, { email: accounts.operator, password }, { apiBaseUrl: API, deferNavigation: true })
    await page.goto('/admin/module-pricing', { waitUntil: 'domcontentloaded' })
    await expect(page.getByRole('heading', { name: '価格改定一覧' })).toBeVisible({ timeout: 60_000 })
    await page.locator('#pr-filter-product-key').fill(`no-result-${Date.now()}`)
    const response = page.waitForResponse(r => new URL(r.url()).pathname === '/api/v1/system-admin/billing/price-revisions' && r.request().method() === 'GET')
    await page.getByRole('button', { name: '検索' }).click()
    expect((await response).status()).toBe(200)
    await expect(page.getByText('データがありません').filter({ visible: true })).toBeVisible()
    expect(oldRequests).toEqual([])
  } finally { await context.close() }
})

test('運営: 一覧 503 の後に検索すると実 API で復旧する', async ({ browser, baseURL }) => {
  test.skip(closed, '開放環境で検証')
  if (!password) throw new Error('TEST_USER_PASSWORD が未設定')
  const context = await browser.newContext({ baseURL, locale: 'ja-JP', viewport: { width: 390, height: 844 } })
  const page = await context.newPage()
  let injected = 0
  const oldRequests: string[] = []
  page.on('request', request => {
    if (new URL(request.url()).pathname.startsWith('/api/v1/system-admin/module-pricing')) oldRequests.push(request.method())
  })
  await page.route('**/api/v1/system-admin/billing/price-revisions**', async route => {
    if (route.request().method() === 'GET' && injected === 0) {
      injected++
      await route.fulfill({ status: 503, contentType: 'application/json', body: '{}' })
    } else await route.continue()
  })
  try {
    await loginViaApi(page, { email: accounts.operator, password }, { apiBaseUrl: API, deferNavigation: true })
    await page.goto('/admin/module-pricing', { waitUntil: 'domcontentloaded' })
    await expect(page.locator('p[role=alert]').filter({ hasText: '読み込みに失敗しました' })).toBeVisible({ timeout: 60_000 })
    await expect(page.getByText('データがありません').filter({ visible: true })).toHaveCount(0)
    await page.locator('#pr-filter-product-key').fill(`no-result-${Date.now()}`)
    const response = page.waitForResponse(r => new URL(r.url()).pathname === '/api/v1/system-admin/billing/price-revisions' && r.request().method() === 'GET' && r.status() === 200)
    await page.getByRole('button', { name: '検索' }).click()
    expect((await response).status()).toBe(200)
    await expect(page.locator('p[role=alert]').filter({ hasText: '読み込みに失敗しました' })).toHaveCount(0)
    await expect(page.getByText('データがありません').filter({ visible: true })).toBeVisible()
    expect(injected).toBe(1)
    expect(oldRequests).toEqual([])
  } finally { await context.close() }
})
