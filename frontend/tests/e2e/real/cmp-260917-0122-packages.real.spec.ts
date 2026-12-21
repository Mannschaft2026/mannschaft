import { expect, test, type BrowserContext } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'

// この spec は専用 DB のフラグを変更する。共有環境では動かさない。
const api = process.env.API_BASE_URL!
const flag = 'FEATURE_EXTENDED_SCOPE_ENABLED'
const password = 'TestPass2026!'
const empty = { cookies: [], origins: [] }
const operator = 'e2e-operator@test.mannschaft.local'
const member = process.env.CMP0122_MEMBER_EMAIL!
const otherAdmin = 'e2e-dummy-1@test.mannschaft.local'

test.describe.configure({ mode: 'serial' })

test('旧 URL は保留案内と既存管理画面への導線を表示し、権限・閉鎖を維持する', async ({ browser, request }) => {
  expect(member, '専用 seed の一般会員を明示する').toBeTruthy()
  const contexts: BrowserContext[] = []
  let original: boolean | undefined
  async function session(email?: string) {
    const ctx = await browser.newContext({ storageState: empty, locale: 'ja-JP' })
    contexts.push(ctx)
    const page = await ctx.newPage()
    if (email) await loginViaApi(page, { email, password }, { apiBaseUrl: api })
    return { ctx, page }
  }
  async function setFlag(ctx: BrowserContext, enabled: boolean) {
    const response = await ctx.request.put(`${api}/api/v1/system-admin/feature-flags/${flag}`, { data: { isEnabled: enabled } })
    expect(response.status()).toBe(200)
    await expect.poll(async () => {
      const response = await request.get('/admin/packages', { headers: { Accept: 'text/html' }, maxRedirects: 0 })
      return response.status()
    }, { timeout: 120_000, intervals: [1000, 2000] }).toBe(enabled ? 200 : 404)
  }
  try {
    const admin = await session(operator)
    const flags = await admin.ctx.request.get(`${api}/api/v1/system-admin/feature-flags`)
    expect(flags.status()).toBe(200)
    const data = (await flags.json()).data as { flagKey: string; isEnabled: boolean }[]
    const row = data.find(item => item.flagKey === flag)
    expect(row).toBeDefined()
    original = row!.isEnabled
    await setFlag(admin.ctx, true)
    const obsolete: string[] = []
    const recordObsolete = (req: import('@playwright/test').Request) => {
      if (/\/api\/v1\/system-admin\/(packages|modules)(?:[/?]|$)/.test(req.url())) obsolete.push(req.url())
    }
    admin.page.on('request', recordObsolete)
    await admin.page.goto('/admin/packages')
    await expect(admin.page.getByRole('heading', { name: 'パッケージ管理' })).toBeVisible()
    await expect(admin.page.getByText('パッケージ販売は現在保留しています。')).toBeVisible()
    await expect(admin.page.getByRole('button', { name: '新規作成' })).toHaveCount(0)
    const billing = admin.page.getByRole('link', { name: 'プラン・機能の管理' })
    const revisions = admin.page.getByRole('link', { name: '価格改定の管理' })
    await expect(billing).toHaveAttribute('href', '/system-admin/billing')
    await expect(revisions).toHaveAttribute('href', '/system-admin/price-revisions')
    await admin.page.waitForLoadState('networkidle')
    admin.page.off('request', recordObsolete)
    expect(obsolete).toEqual([])
    await billing.click()
    await expect(admin.page).toHaveURL(/\/system-admin\/billing$/)
    await admin.page.goto('/admin/packages')
    await revisions.click()
    await expect(admin.page).toHaveURL(/\/system-admin\/price-revisions$/)
    for (const email of [member, otherAdmin]) {
      const { page } = await session(email)
      await page.goto('/admin/packages')
      await expect(page).toHaveURL(/\/dashboard/)
      await expect(page.getByText('パッケージ販売は現在保留しています。')).toHaveCount(0)
    }
    const anonymous = await session()
    await anonymous.page.goto('/admin/packages')
    await expect(anonymous.page).toHaveURL(/\/login/)
    await setFlag(admin.ctx, false)
    await admin.page.goto('/admin/packages')
    await expect(admin.page.getByText('現在この機能は提供していません')).toBeVisible()
    for (const email of [undefined, member, otherAdmin]) {
      const { page } = await session(email)
      await page.goto('/admin/packages')
      await expect(page.getByText('現在この機能は提供していません')).toBeVisible()
      await expect(page.getByText('パッケージ販売は現在保留しています。')).toHaveCount(0)
    }
  } finally {
    if (original !== undefined && contexts.length) await setFlag(contexts[0]!, original)
    await Promise.all(contexts.map(ctx => ctx.close()))
  }
})
