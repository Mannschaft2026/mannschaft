import { test, expect } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import { mockAdminApis } from './helpers'

test.describe('ADMIN-020〜043: 管理画面表示確認（拡張）', () => {
  test.beforeEach(async ({ page }) => {
    await mockAdminApis(page)

    await page.route('**/api/v1/system-admin/**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          data: [],
          meta: { page: 0, size: 20, total: 0, totalPages: 0 },
        }),
      })
    })
  })

  test('ADMIN-020: 与信枠 増額申請管理ページが表示される', async ({ page }) => {
    await page.goto('/admin/ad-credit-limit-requests')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: /与信枠/ })).toBeVisible({ timeout: 10_000 })
  })

  test('ADMIN-021: 広告料金カード管理ページが表示される', async ({ page }) => {
    await page.goto('/admin/ad-rate-cards')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: '広告料金カード管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-022: アフィリエイト設定ページが表示される', async ({ page }) => {
    await page.goto('/admin/affiliate-settings')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'アフィリエイト設定' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-023: 異議申立て管理ページが表示される', async ({ page }) => {
    await page.goto('/admin/appeals')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: '異議申立て管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  // ADMIN-024（旧: /admin/blog-management 表示確認）は CMP-260917-0041 で削除。
  // 機能は BlogPostList.vue へ移植済み（PR #3350）で teams/[slug]/blog.vue・
  // organizations/[slug]/blog.vue から到達可能。実機E2E側は BLOG-SCOPE-001
  // （frontend/tests/e2e/real/blog/blog-full-e2e.spec.ts）が /teams/{id}/blog への
  // 到達とAPI疎通を既に担保しているため、二重管理を避けて本テストは移設せず削除する。

  test('ADMIN-025: 掲示板カテゴリ管理ページが表示される', async ({ page }) => {
    await page.goto('/admin/bulletin-categories')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: '掲示板カテゴリ管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-026: 割引キャンペーンページが表示される', async ({ page }) => {
    await page.goto('/admin/campaigns')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: /割引キャンペーン/ })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-029: LINE設定ページが表示される', async ({ page }) => {
    await page.goto('/admin/line-settings')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'LINE設定' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-030: MEMBER権限設定ページが表示される', async ({ page }) => {
    await page.goto('/admin/member-permissions')
    await waitForHydration(page)
    await expect(
      page.getByRole('heading', { name: /MEMBER権限|権限設定/ }),
    ).toBeVisible({ timeout: 10_000 })
  })

  test('ADMIN-032: 旧モジュール価格 URL は価格改定画面へ遷移し旧 API を呼ばない', async ({ page }) => {
    const oldApi: string[] = []
    page.on('request', request => {
      if (request.url().includes('/api/v1/system-admin/module-pricing')) oldApi.push(request.url())
    })
    await page.goto('/admin/module-pricing')
    await expect(page).toHaveURL(/\/system-admin\/price-revisions(?:[?#]|$)/)
    await waitForHydration(page)
    expect(oldApi).toEqual([])
  })

  // ADMIN-033（旧: 組織数課金設定ページが表示される）は CMP-260909-1141・マスター裁可で
  // ページごと削除（お蔵入り）。確定設計 F20.1 は org_type による課金額変更を採用しておらず、
  // BE も未実装のため復活の予定は無い（将来取り入れる場合は docs/task-list.md 参照）。

  test('ADMIN-034: パッケージ管理ページが表示される', async ({ page }) => {
    await page.goto('/admin/packages')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'パッケージ管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-035: 権限グループ管理ページが表示される', async ({ page }) => {
    await page.goto('/admin/permission-groups')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: '権限グループ管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-036: プロモーション管理ページが表示される', async ({ page }) => {
    await page.goto('/admin/promotions')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'プロモーション管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-037: 領収書管理ページが表示される', async ({ page }) => {
    await page.goto('/admin/receipts')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: '領収書管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  // ADMIN-038（旧: 予約管理設定ページが表示される）は CMP-260909-1141 でページごと削除。
  // 予約ラインCRUDはLineManager.vue経由でteams/[slug]/reservationsから、確認通知は
  // teams/organizations配下のsettings/confirmable-notificationsから到達可能（テストは
  // frontend/tests/e2e/admin/confirmable-notification.spec.ts の ADMIN-018〜020 へ移設済み）。

  test('ADMIN-039: スケジュール設定ページが表示される', async ({ page }) => {
    await page.goto('/admin/schedule-settings')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'スケジュール設定' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-040: シーズナル壁紙管理ページが表示される', async ({ page }) => {
    await page.goto('/admin/seasonal-wallpapers')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'シーズナル壁紙管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-041: SNS設定ページが表示される', async ({ page }) => {
    await page.goto('/admin/sns-settings')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'SNS設定' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-042: ストレージプラン管理ページが表示される', async ({ page }) => {
    await page.goto('/admin/storage-plans')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'ストレージプラン管理' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('ADMIN-043: 消費税設定ページが表示される', async ({ page }) => {
    await page.goto('/admin/tax-settings')
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: '消費税設定' })).toBeVisible({
      timeout: 10_000,
    })
  })
})
