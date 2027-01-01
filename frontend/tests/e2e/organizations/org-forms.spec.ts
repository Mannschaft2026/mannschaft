import { test, expect } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import { mockFeatureFlags } from '../helpers/feature-flags'
import { ORG_ID, mockOrg, mockOrgFeatureApis } from './helpers'

test.describe('ORG-FEAT-022〜025: 組織フォーム', () => {
  test.beforeEach(async ({ page }) => {
    // 認証ミドルウェアを通すためのログイン状態（storageState は未ログインの空なので、ここで作る）。
    await page.addInitScript(() => {
      localStorage.setItem('currentUser', JSON.stringify({
        id: 1, email: 'org-forms@example.invalid', fullName: 'E2Eユーザー',
        profileImageUrl: null, systemRole: 'USER', timezone: 'Asia/Tokyo', locale: 'ja',
      }))
      localStorage.setItem('tokenExpiresAt', String(Date.now() + 60 * 60 * 1000))
    })
    // 後から登録した route が優先されるので、catch-all を最初に登録する（BE は立てない）。
    await page.route('**/api/v1/**', route => route.fulfill({
      json: { data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } },
    }))
    // フォーム画面は先行リリースの範囲外ルート（閉鎖キー）で、機能キーの門もある。両方を開にする。
    await mockFeatureFlags(page, ['FEATURE_WORKFLOW_FORMS_ENABLED'])
    await mockOrg(page)
    await mockOrgFeatureApis(page)
    await page.route(`**/api/v1/organizations/${ORG_ID}/form-templates**`, async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          data: [{
            id: 1,
            status: 'PUBLISHED',
            content: { name: 'テストフォーム', description: null, icon: null, color: null },
            stats: { submissionCount: 3, targetCount: 0 },
            timeline: { deadline: null },
          }],
          meta: { page: 0, size: 20, total: 1, totalPages: 1 },
        }),
      })
    })
  })

  test('ORG-FEAT-022: フォーム一覧が表示される', async ({ page }) => {
    await page.goto(`/organizations/${ORG_ID}/forms`)
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'フォーム', exact: true })).toBeVisible({ timeout: 10_000 })
  })

  test('ORG-FEAT-023: フォームが一覧に表示される', async ({ page }) => {
    await page.goto(`/organizations/${ORG_ID}/forms`)
    await waitForHydration(page)
    await expect(page.getByText('テストフォーム')).toBeVisible({ timeout: 10_000 })
  })

  test('ORG-FEAT-024: フォーム作成ボタンが表示される', async ({ page }) => {
    // テンプレート作成ボタンはテンプレート管理ページに存在する
    await page.goto(`/organizations/${ORG_ID}/forms/templates`)
    await waitForHydration(page)
    const btn = page.getByRole('button', { name: /作成|追加|新規/ })
    await expect(btn.first()).toBeVisible({ timeout: 10_000 })
  })

  test('ORG-FEAT-025: フォームテンプレートページが表示される', async ({ page }) => {
    await page.goto(`/organizations/${ORG_ID}/forms/templates`)
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'フォームテンプレート' })).toBeVisible({ timeout: 10_000 })
  })
})
