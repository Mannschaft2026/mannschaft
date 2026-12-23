import { test, expect, type Page } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'

/**
 * CMP-261201-2347 A4-5 T10: LP の「工事中」の札がスマホ幅（390px）ではみ出さないこと（DOM 寸法 E2E。BE 不要）。
 *
 * 閉鎖中の LP（/。範囲別タブ・用途 school と機能 schedule のダイアログを含む）、/product、用途ページ（/use-cases/school）を、6 言語すべて（とくに札の訳が長い en・de・es）で開き、
 * - 札が 1 件以上出ている（閉鎖中の描画の確認。空描画の偽の緑の防止）
 * - 各札が、それを載せている部品（チップ・用途カード・用途の機能チップ・一覧の行・段落）の境界内に収まる
 * - ページが横にはみ出さない（`document.documentElement.scrollWidth <= 390`）
 * を確かめる。公開フラグ API は「閉鎖キー OFF」で返す（SSR は BE に届かず fail-closed で同じく閉鎖扱い）。
 */

test.use({ storageState: { cookies: [], origins: [] }, viewport: { width: 390, height: 844 } })

const WIDTH = 390
const LOCALES = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
/** 札を載せている部品（境界の判定に使う最も近い祖先）。 */
const HOST = '[aria-disabled="true"], [data-testid="lp-usecase-chip"], li, p, h2'

async function mockClosed(page: Page): Promise<void> {
  await page.route('**/api/v1/public/feature-flags', (route) =>
    route.fulfill({
      status: 200,
      contentType: 'application/json',
      headers: { 'Cache-Control': 'no-cache' },
      body: JSON.stringify({ data: [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: false }] }),
    }),
  )
}

async function open(page: Page, locale: string, path: string): Promise<void> {
  await page.context().addCookies([{ name: 'i18n_locale', value: locale, url: test.info().project.use.baseURL ?? 'http://localhost:3000' }])
  await mockClosed(page)
  const res = await page.goto(path, { waitUntil: 'domcontentloaded' })
  expect(res?.status()).toBe(200)
  await waitForHydration(page)
}

async function overflows(page: Page): Promise<{ scrollWidth: number; badges: number; outside: string[] }> {
  return page.evaluate(
    ({ host, width }) => {
      const outside: string[] = []
      const badges = Array.from(document.querySelectorAll<HTMLElement>('[data-testid="under-construction-badge"]'))
        .filter((b) => b.getClientRects().length > 0)
      for (const b of badges) {
        const r = b.getBoundingClientRect()
        const parent = b.parentElement?.closest<HTMLElement>(host)
        const label = `${parent?.textContent?.trim().slice(0, 40) ?? '?'}`
        if (r.left < -0.5 || r.right > width + 0.5) outside.push(`画面外: ${label}`)
        if (parent) {
          const pr = parent.getBoundingClientRect()
          if (r.left < pr.left - 0.5 || r.right > pr.right + 0.5) outside.push(`部品外: ${label}`)
        }
      }
      return { scrollWidth: document.documentElement.scrollWidth, badges: badges.length, outside }
    },
    { host: HOST, width: WIDTH },
  )
}

for (const locale of LOCALES) {
  test(`(${locale}) LP（/）: 工事中の札がチップ・用途カードからはみ出さず、横スクロールしない`, async ({ page }) => {
    await open(page, locale, '/')
    await expect(page.locator('#lp-features h2')).toBeVisible()
    await expect(page.locator('#lp-cta')).toBeAttached()
    await expect(page.locator('#lp-usecases [aria-disabled="true"]')).toHaveCount(5)
    const m = await overflows(page)
    expect(m.badges).toBeGreaterThan(0)
    expect(m.outside).toEqual([])
    expect(m.scrollWidth).toBeLessThanOrEqual(WIDTH)

    // 範囲別タブ（個人・組織）の札
    for (const tab of await page.locator('[role="tab"]').all()) {
      await tab.click()
      const t = await overflows(page)
      expect(t.outside).toEqual([])
      expect(t.scrollWidth).toBeLessThanOrEqual(WIDTH)
    }

    // ダイアログ内の札（用途 school の story・chips、機能 schedule の points）
    for (const opener of [page.locator('#lp-usecases button').nth(1), page.locator('#lp-features button').nth(1)]) {
      await opener.click()
      const dialog = page.getByRole('dialog')
      await expect(dialog.locator('[data-testid="under-construction-badge"]').first()).toBeVisible()
      const d = await overflows(page)
      expect(d.outside).toEqual([])
      expect(d.scrollWidth).toBeLessThanOrEqual(WIDTH)
      await page.keyboard.press('Escape')
      await expect(dialog).toHaveCount(0)
    }
  })

  test(`(${locale}) /product: 工事中の札が機能カード・料金節からはみ出さず、横スクロールしない`, async ({ page }) => {
    await open(page, locale, '/product')
    await expect(page.locator('h1')).toBeVisible()
    await expect(page.getByTestId('product-feature-card')).toHaveCount(8)
    const m = await overflows(page)
    expect(m.badges).toBe(6)
    expect(m.outside).toEqual([])
    expect(m.scrollWidth).toBeLessThanOrEqual(WIDTH)
  })

  test(`(${locale}) /use-cases/school: 工事中の札が story・機能チップからはみ出さず、横スクロールしない`, async ({ page }) => {
    await open(page, locale, '/use-cases/school')
    await expect(page.locator('h1')).toBeVisible()
    await expect(page.getByTestId('lp-usecase-chip')).toHaveCount(5)
    const m = await overflows(page)
    expect(m.badges).toBe(5)
    expect(m.outside).toEqual([])
    expect(m.scrollWidth).toBeLessThanOrEqual(WIDTH)
  })
}
