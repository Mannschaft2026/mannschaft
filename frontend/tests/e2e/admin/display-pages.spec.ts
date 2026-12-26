import { test, expect } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'

test.describe('ADMIN-009〜017: 管理画面表示確認', () => {
  test('ADMIN-009: モジュール管理ページが表示される', async ({ page }) => {
    await page.route('**/api/v1/system-admin/modules**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: [] }),
      })
    })

    await page.goto('/admin/modules')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: 'モジュール管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-010: テンプレート管理ページが表示される', async ({ page }) => {
    await page.goto('/admin/templates')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: 'テンプレート管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-011: 組織管理ページが表示される', async ({ page }) => {
    await page.route('**/api/v1/system-admin/dashboard/organizations**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: { content: [], totalElements: 0, totalPages: 0 } }),
      })
    })

    await page.goto('/admin/organizations')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: '組織管理' })).toBeVisible({ timeout: 10_000 })
  })

  test('ADMIN-012: フィードバック管理ページが表示される', async ({ page }) => {
    await page.route('**/api/v1/admin/feedbacks**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } }),
      })
    })

    await page.goto('/admin/feedbacks')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: 'フィードバック管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-013: メンテナンス管理ページが表示される', async ({ page }) => {
    await page.route('**/api/v1/system-admin/maintenance-schedules**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: [] }),
      })
    })

    await page.goto('/admin/maintenance')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: 'メンテナンス予定管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-014: 旧 /admin/moderation は未対応で絞った /admin/reports へ転送される', async ({ page }) => {
    // 通報画面は /admin/reports に一本化（CMP-260924-0011）。
    let listQuery: string | null = null
    await page.route('**/api/v1/system-admin/reports?**', async (route) => {
      listQuery = new URL(route.request().url()).search
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: [], meta: { total: 0 } }),
      })
    })
    await page.route('**/api/v1/admin/reports/stats**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          data: { pendingCount: 0, reviewingCount: 0, escalatedCount: 0, resolvedCount: 0, dismissedCount: 0, totalCount: 0 },
        }),
      })
    })

    await page.goto('/admin/moderation')
    await waitForHydration(page)

    await expect(page).toHaveURL(/\/admin\/reports\?status=PENDING$/, { timeout: 10_000 })
    await expect(page.getByRole('heading', { name: 'レポート管理' })).toBeVisible({
      timeout: 10_000,
    })
    // 一覧リクエストは描画後に飛ぶため、固定の一回判定ではなく到達まで待って検証する
    await expect.poll(() => listQuery).toContain('status=PENDING')
  })

  test('ADMIN-015: 監査ログページが表示される', async ({ page }) => {
    await page.route('**/api/v1/admin/audit-logs**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: [], meta: { total: 0 } }),
      })
    })

    await page.goto('/admin/audit-logs')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: '監査ログ' })).toBeVisible({ timeout: 10_000 })
  })

  test('ADMIN-016: レポート管理ページが表示される', async ({ page }) => {
    await page.route('**/api/v1/admin/reports/stats**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: {} }),
      })
    })
    await page.route('**/api/v1/system-admin/reports**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: [] }),
      })
    })

    await page.goto('/admin/reports')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: 'レポート管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-017: 広告主アカウント管理ページが表示される', async ({ page }) => {
    await page.route('**/api/v1/system-admin/**advertiser**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: [] }),
      })
    })

    await page.goto('/admin/advertiser-accounts')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: '広告主アカウント管理' })).toBeVisible({
      timeout: 10_000,
    })
  })
})
