import { test, expect } from '@playwright/test'
import type { Page } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'

/**
 * F04.5 モデレーション — Playwright E2E テスト（CMP-260924-0011 で /admin/reports 一本化に合わせて更新）
 *
 * テストID: MOD-001 〜 MOD-006
 * - 旧 URL /admin/moderation は未対応（status=PENDING）で絞った /admin/reports へ replace 転送される
 * - 通報の対応操作（レビュー開始・却下・非表示化・解除）は /admin/reports で行う
 *
 * 仕様書: docs/features/F04.5_moderation.md
 */

const MOCK_REPORTS = [
  {
    id: 1,
    targetType: 'TIMELINE_POST',
    targetId: 100,
    reason: 'スパムコンテンツです',
    description: null,
    status: 'PENDING',
    contentHidden: false,
    createdAt: '2026-04-10T09:00:00Z',
  },
  {
    id: 2,
    // 非表示操作は BE が実装済みの RECRUITMENT_LISTING にだけ出る（他種別は操作・バッジを出さない）
    targetType: 'RECRUITMENT_LISTING',
    targetId: 200,
    reason: '誹謗中傷が含まれています',
    description: '調査中',
    status: 'REVIEWING',
    contentHidden: false,
    createdAt: '2026-04-09T10:00:00Z',
  },
]

const STATS = {
  pendingCount: 1,
  reviewingCount: 1,
  escalatedCount: 0,
  resolvedCount: 0,
  dismissedCount: 0,
  totalCount: 2,
}

const json = (body: unknown) => ({
  status: 200,
  contentType: 'application/json',
  body: JSON.stringify(body),
})

/** 認証状態をシミュレートする */
async function setupAuth(page: Page): Promise<void> {
  await page.addInitScript(() => {
    localStorage.setItem(
      'accessToken',
      'eyJhbGciOiJIUzM4NCJ9.e2UyZV90ZXN0X3VzZXJ9.placeholder_for_e2e',
    )
    localStorage.setItem('refreshToken', 'e2e-refresh-token-placeholder')
    localStorage.setItem(
      'currentUser',
      JSON.stringify({
        id: 1,
        email: 'admin@example.com',
        displayName: '管理者ユーザー',
        profileImageUrl: null,
      }),
    )
  })
}

/** 通報関連 API をモックし、呼ばれた PATCH のパスを記録する */
async function mockReportApis(page: Page, reports = MOCK_REPORTS) {
  const calls = { listQueries: [] as string[], patches: [] as string[] }
  await page.route('**/api/v1/**', async (route) => {
    await route.fulfill(json({ data: [] }))
  })
  await page.route('**/api/v1/system-admin/reports?**', async (route) => {
    calls.listQueries.push(new URL(route.request().url()).search)
    await route.fulfill(json({ data: reports, meta: { total: reports.length } }))
  })
  await page.route('**/api/v1/admin/reports/stats**', async (route) => {
    await route.fulfill(json({ data: STATS }))
  })
  await page.route('**/api/v1/admin/reports/*/notes', async (route) => {
    await route.fulfill(json({ data: [] }))
  })
  await page.route('**/api/v1/admin/reports/*/*', async (route) => {
    if (route.request().method() === 'PATCH') {
      calls.patches.push(new URL(route.request().url()).pathname)
      await route.fulfill(json({ data: null }))
    } else {
      await route.fallback()
    }
  })
  return calls
}

test.describe('MOD-001〜006: F04.5 モデレーション（/admin/reports に一本化）', () => {
  test.beforeEach(async ({ page }) => {
    await setupAuth(page)
  })

  test('MOD-001: 旧 URL は /admin/reports?status=PENDING へ転送され、通報画面が表示される', async ({ page }) => {
    await mockReportApis(page)

    await page.goto('/admin/moderation')
    await waitForHydration(page)

    await expect(page).toHaveURL(/\/admin\/reports\?status=PENDING$/, { timeout: 10_000 })
    await expect(page.getByRole('heading', { name: 'レポート管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('MOD-002: 転送後は未対応（PENDING）で一覧を取得し、通報が表示される', async ({ page }) => {
    const calls = await mockReportApis(page)

    await page.goto('/admin/moderation')
    await waitForHydration(page)

    await expect(page.getByText('スパムコンテンツです')).toBeVisible({ timeout: 10_000 })
    expect(calls.listQueries.some((q) => q.includes('status=PENDING'))).toBe(true)
  })

  test('MOD-003: レビュー開始（PATCH /review）を押すと API が呼ばれる', async ({ page }) => {
    const calls = await mockReportApis(page)

    await page.goto('/admin/reports')
    await waitForHydration(page)

    await expect(page.getByText('スパムコンテンツです')).toBeVisible({ timeout: 10_000 })
    await page.getByRole('button', { name: 'レビュー' }).first().click()

    await expect.poll(() => calls.patches).toContain('/api/v1/admin/reports/1/review')
  })

  test('MOD-004: 対応中の通報を却下（PATCH /dismiss）できる', async ({ page }) => {
    const calls = await mockReportApis(page)

    await page.goto('/admin/reports')
    await waitForHydration(page)

    await expect(page.getByText('誹謗中傷が含まれています')).toBeVisible({ timeout: 10_000 })
    await page.getByRole('button', { name: '却下' }).first().click()

    await expect.poll(() => calls.patches).toContain('/api/v1/admin/reports/2/dismiss')
  })

  test('MOD-005: 対応中の詳細から非表示化→解除（hide-content → unhide-content。restore-content は呼ばない）', async ({
    page,
  }) => {
    const calls = await mockReportApis(page)

    await page.goto('/admin/reports')
    await waitForHydration(page)

    await expect(page.getByText('誹謗中傷が含まれています')).toBeVisible({ timeout: 10_000 })
    // 2 行目（REVIEWING）の詳細を開く
    await page.locator('tr', { hasText: '誹謗中傷が含まれています' }).locator('button:has(.pi-eye)').click()

    await page.getByTestId('admin-report-hide-content').click()
    await expect.poll(() => calls.patches).toContain('/api/v1/admin/reports/2/hide-content')

    await page.getByTestId('admin-report-unhide-content').click()
    await expect.poll(() => calls.patches).toContain('/api/v1/admin/reports/2/unhide-content')
    expect(calls.patches.some((p) => p.endsWith('/restore-content'))).toBe(false)
  })

  test('MOD-006: ステータス絞り込みの Select が表示され、?status=PENDING が初期値になる', async ({ page }) => {
    const calls = await mockReportApis(page)

    await page.goto('/admin/reports?status=PENDING')
    await waitForHydration(page)

    const select = page.getByTestId('admin-report-status-filter')
    await expect(select).toBeVisible({ timeout: 10_000 })
    await expect(select).toContainText('未対応')
    expect(calls.listQueries.some((q) => q.includes('status=PENDING'))).toBe(true)
  })
})
