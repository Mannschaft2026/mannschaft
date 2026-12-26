import {
  expect,
  test,
  type APIRequestContext,
  type Browser,
} from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * CMP-261217-2355 陣 A4-7 T5: ダッシュボードの容量カードの実機E2E（実BE・実FE。モックなし）。
 *
 * - DASHBOARD-STORAGE-001: 開放時は、容量カードから使用量の画面へ遷移できる
 * - DASHBOARD-STORAGE-002: 閉鎖時は、容量カードを出さず、使用量 API を呼ばない
 *
 * 閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED を SYSTEM_ADMIN の管理 API で切り替え、終了時に開始前の値へ戻す。
 * BE を共有する他の spec の前提を壊すので、専用設定 playwright-cmp261201-2347-closure.config.ts でだけ流す。
 *
 * 【前提】seed-e2e-data.js 投入済み（e2e-operator / e2e-user）。
 *
 * 実行例: npx playwright test -c playwright-cmp261201-2347-closure.config.ts cmp-261217-2355 --trace off
 */

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })

const API = process.env.API_BASE_URL ?? 'http://localhost:8081'
const PASSWORD = 'TestPass2026!'
const CLOSURE_KEY = 'FEATURE_EXTENDED_SCOPE_ENABLED'
const OPERATOR_EMAIL = 'e2e-operator@test.mannschaft.local'
const USER_EMAIL = 'e2e-user@test.mannschaft.local'

/** SYSTEM_ADMIN の独立コンテキストで fn を実行する。 */
async function withOperator<T>(
  browser: Browser,
  fn: (request: APIRequestContext) => Promise<T>,
): Promise<T> {
  const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  try {
    await loginViaApi(
      await context.newPage(),
      { email: OPERATOR_EMAIL, password: PASSWORD },
      { apiBaseUrl: API },
    )
    return await fn(context.request)
  } finally {
    await context.close()
  }
}

/**
 * 閉鎖キーを切り替え、FE サーバーの閉鎖判定（5 秒使い回し）が追従するまで待つ。
 * 追従は範囲外ページ /pricing の HTTP 応答（開放 200・閉鎖 404）で確かめる。
 */
async function setClosureOpen(browser: Browser, open: boolean): Promise<void> {
  await withOperator(browser, async (request) => {
    const res = await request.put(`${API}/api/v1/system-admin/feature-flags/${CLOSURE_KEY}`, {
      data: { isEnabled: open },
    })
    expect(res.status(), `${CLOSURE_KEY} を ${open} に更新`).toBe(200)
  })
  const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  try {
    await expect
      .poll(
        async () =>
          (await context.request.get('/pricing', { headers: { Accept: 'text/html' }, maxRedirects: 0 })).status(),
        {
          message: `FE サーバーの閉鎖判定が切り替わる（開放=${open}）`,
          timeout: 60_000,
          intervals: [1_000, 2_000],
        },
      )
      .toBe(open ? 200 : 404)
  } finally {
    await context.close()
  }
}

let originalClosure: boolean | undefined

test.beforeAll(async ({ browser }) => {
  originalClosure = await withOperator(browser, async (request) => {
    const res = await request.get(`${API}/api/v1/system-admin/feature-flags`)
    expect(res.status(), '管理 API のフラグ一覧').toBe(200)
    const flags = ((await res.json()) as { data: { flagKey: string; isEnabled: boolean }[] }).data
    const flag = flags.find((f) => f.flagKey === CLOSURE_KEY)
    expect(flag, `${CLOSURE_KEY} の行が DB にある`).toBeDefined()
    return flag!.isEnabled
  })
})

test.afterAll(async ({ browser }) => {
  if (originalClosure !== undefined) await setClosureOpen(browser, originalClosure)
})

test.beforeEach(async ({ page }) => {
  await loginViaApi(page, { email: USER_EMAIL, password: PASSWORD }, { apiBaseUrl: API })
})

test('DASHBOARD-STORAGE-001: 開放時は実APIの容量カードからストレージへ遷移', async ({ browser, page }) => {
  await setClosureOpen(browser, true)

  const storageRes = await page.request.get(`${API}/api/v1/me/storage/usage`)
  expect(storageRes.status()).toBe(200)
  const storageData = (await storageRes.json()) as Array<{
    scopeType: string
    includedBytes: number
    usagePercent: number
  }>
  const personalUsage = storageData.find((usage) => usage.scopeType === 'PERSONAL')
  const shouldWarn = Boolean(
    personalUsage && personalUsage.includedBytes > 0 && personalUsage.usagePercent >= 90,
  )
  console.log(`DASHBOARD-STORAGE-001: PERSONAL usage=${personalUsage?.usagePercent ?? 'none'}%, warning=${shouldWarn}`)

  const usageResponse = page.waitForResponse((response) =>
    response.url().includes('/api/v1/me/storage/usage'),
  )
  await page.goto('/dashboard', { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  expect((await usageResponse).status()).toBe(200)

  const personalCard = page.getByTestId('storage-card-0')
  await expect(personalCard).toBeVisible()
  await personalCard.click()

  if (shouldWarn) {
    await expect(page.getByRole('dialog')).toBeVisible()
    await page.getByRole('button', { name: 'ストレージを確認' }).click()
  }

  await page.waitForURL(/\/settings\/storage/)
  expect(page.url()).toContain('/settings/storage')
})

test('DASHBOARD-STORAGE-002: 閉鎖時は容量カードを出さず、使用量 API を呼ばない', async ({ browser, page }) => {
  await setClosureOpen(browser, false)

  const usageRequests: string[] = []
  page.on('request', (request) => {
    if (request.url().includes('/api/v1/me/storage/usage')) usageRequests.push(request.url())
  })
  await page.goto('/dashboard', { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  // ダッシュボード本体が描画され、初期取得が落ち着いてから「無いこと」を確かめる
  await expect(page.getByTestId('scope-carousel')).toBeVisible()
  await page.waitForLoadState('networkidle')

  await expect(page.getByTestId('dashboard-storage-summary')).toHaveCount(0)
  expect(usageRequests).toEqual([])
})
