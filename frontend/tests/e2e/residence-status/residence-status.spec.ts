import { test, expect } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import {
  ADMIN_USER,
  DEFAULT_ORG_ID,
  setupAuth,
  setupLayoutMocks,
  setupResidenceStatusMocks,
  buildDashboard,
  buildAnnualReview,
  buildMonitoringVisit,
} from './helpers'

/**
 * F09.16 居住実態管理・見守り E2E テスト
 *
 * テストID: RS-001〜RS-025
 *
 * 方針:
 * - API モックを使用してバックエンドへの依存を排除（page.route() を使用）
 * - repair-plan の E2E テストパターンに倣った構成
 * - dashboard / monitoring-visit-form / monitoring-visits-review / committee-management
 *   の 4 ページを網羅する
 *
 * 仕様書: docs/features/F09.16_residence_status_management.md
 */

const ORG_ID = DEFAULT_ORG_ID

test.describe('RS: F09.16 居住実態管理・見守り', () => {
  // ==========================================================================
  // ダッシュボードページ（dashboard.vue）
  // ==========================================================================

  test.describe('ダッシュボード', () => {
    // ------------------------------------------------------------------------
    // RS-001: ダッシュボードページに遷移できる
    // ------------------------------------------------------------------------
    test('RS-001: ダッシュボードページが表示される', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/dashboard`)
      await waitForHydration(page)

      // ページタイトルが表示される
      await expect(page.getByRole('heading', { name: '居住実態管理' })).toBeVisible({
        timeout: 10_000,
      })
    })

    // ------------------------------------------------------------------------
    // RS-002: ダッシュボードタブ — 統計カード（高リスク・中リスク・低リスク）が表示される
    // ------------------------------------------------------------------------
    test('RS-002: ダッシュボードタブに統計カードが表示される', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID, {
        dashboard: buildDashboard({
          highRiskCount: 5,
          midRiskCount: 18,
          lowRiskCount: 97,
          unresponsiveCount: 8,
        }),
      })

      await page.goto(`/organizations/${ORG_ID}/residence-status/dashboard`)
      await waitForHydration(page)

      // 高リスク・中リスク・低リスクのラベルが表示される
      await expect(page.getByText('高リスク').first()).toBeVisible({ timeout: 10_000 })
      await expect(page.getByText('中リスク').first()).toBeVisible({ timeout: 10_000 })
      await expect(page.getByText('低リスク').first()).toBeVisible({ timeout: 10_000 })
      await expect(page.getByText('未応答').first()).toBeVisible({ timeout: 10_000 })
    })

    // ------------------------------------------------------------------------
    // RS-003: ダッシュボードタブ — タブ（ダッシュボード・年次更新・訪問記録）が表示される
    // ------------------------------------------------------------------------
    test('RS-003: ダッシュボード・年次更新・訪問記録の 3 タブが表示される', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/dashboard`)
      await waitForHydration(page)

      // 3 つのタブが表示される
      await expect(page.getByText('ダッシュボード').first()).toBeVisible({ timeout: 10_000 })
      await expect(page.getByText('年次更新').first()).toBeVisible({ timeout: 10_000 })
      await expect(page.getByText('訪問記録').first()).toBeVisible({ timeout: 10_000 })
    })

    // ------------------------------------------------------------------------
    // RS-004: ダッシュボードタブ — ダッシュボード API が呼ばれる
    // ------------------------------------------------------------------------
    test('RS-004: ページ表示時にダッシュボード API が呼ばれる', async ({ page }) => {
      let dashboardApiCalled = false

      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      // ダッシュボード API のみ個別に上書き登録してコール確認する（後から登録した route が優先される）
      await page.route(
        `**/api/v1/organizations/${ORG_ID}/residence-status/dashboard**`,
        async (route) => {
          dashboardApiCalled = true
          await route.fulfill({
            status: 200,
            json: { data: buildDashboard() },
          })
        },
      )

      await page.goto(`/organizations/${ORG_ID}/residence-status/dashboard`)
      await waitForHydration(page)

      // ページが描画されたら API が呼ばれているはず
      await expect(page.getByRole('heading', { name: '居住実態管理' })).toBeVisible({
        timeout: 10_000,
      })
      await expect.poll(() => dashboardApiCalled).toBe(true)
    })
  })

  // ==========================================================================
  // 年次更新タブ（dashboard.vue 内）
  // ==========================================================================

  test.describe('年次更新タブ', () => {
    // ------------------------------------------------------------------------
    // RS-005: 年次更新タブをクリックするとフォームが表示される
    // ------------------------------------------------------------------------
    test('RS-005: 年次更新タブをクリックすると一覧と新規作成ボタンが表示される', async ({
      page,
    }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID, {
        reviews: [buildAnnualReview()],
      })

      await page.goto(`/organizations/${ORG_ID}/residence-status/dashboard`)
      await waitForHydration(page)

      // 年次更新タブをクリック
      await page.getByText('年次更新').first().click()

      // 新規作成ボタンが表示される
      await expect(page.getByRole('button', { name: '新規作成' })).toBeVisible({ timeout: 10_000 })
    })

    // ------------------------------------------------------------------------
    // RS-006: 年次更新タブ — 年次更新一覧が表示される
    // ------------------------------------------------------------------------
    test('RS-006: 年次更新タブに一覧データが表示される', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID, {
        reviews: [
          buildAnnualReview({ reviewYear: 2026, deadlineAt: '2026-06-30T23:59:59+09:00' }),
        ],
      })

      await page.goto(`/organizations/${ORG_ID}/residence-status/dashboard`)
      await waitForHydration(page)

      // 年次更新タブをクリック
      await page.getByText('年次更新').first().click()

      // 一覧データが表示される
      const row = page.getByRole('row').filter({ hasText: '2026/06/30' })
      await expect(row.getByRole('cell', { name: '2026', exact: true })).toBeVisible({ timeout: 10_000 })
      await expect(row.getByText('受付中')).toBeVisible()
      await expect(row.getByRole('button', { name: 'クローズ' })).toBeEnabled()
    })

    // ------------------------------------------------------------------------
    // RS-007: 年次更新タブ — 新規作成ダイアログが開く
    // ------------------------------------------------------------------------
    test('RS-007: 新規作成ボタンをクリックするとダイアログが開く', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/dashboard`)
      await waitForHydration(page)

      // 年次更新タブをクリック
      await page.getByText('年次更新').first().click()

      // 新規作成ボタンをクリック
      await page.getByRole('button', { name: '新規作成' }).click()

      // ダイアログが開く（タイトル・締切日フィールドが表示される）
      await expect(page.getByText('年次更新を新規作成')).toBeVisible({ timeout: 10_000 })
    })

    // ------------------------------------------------------------------------
    // RS-024: 年次更新タブ — 作成は BE の項目名で送る
    // ------------------------------------------------------------------------
    test('RS-024: 年次更新を作成すると reviewYear と deadlineAt を送る', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/dashboard`)
      await waitForHydration(page)
      await page.getByText('年次更新').first().click()
      await page.getByRole('button', { name: '新規作成' }).click()

      const dialog = page.getByRole('dialog')
      await dialog.locator('input[type="number"]').fill('2099')
      await dialog.locator('input[type="date"]').fill('2099-06-30')
      const request = page.waitForRequest(
        r => r.method() === 'POST' && r.url().endsWith('/residence-status/annual-reviews'),
      )
      await dialog.getByRole('button', { name: '作成' }).click()

      const body = (await request).postDataJSON() as Record<string, unknown>
      expect(Object.keys(body).sort()).toEqual(['deadlineAt', 'reviewYear'])
      expect(body.reviewYear).toBe(2099)
      expect(body.deadlineAt).toMatch(/^2099-06-30T23:59:59[+-]\d{2}:\d{2}$/)
      await expect(dialog).toBeHidden()
    })

    // ------------------------------------------------------------------------
    // RS-025: 年次更新タブ — 受付中の回を締め切る
    // ------------------------------------------------------------------------
    test('RS-025: 受付中の年次更新を締め切れる', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID, { reviews: [buildAnnualReview()] })

      await page.goto(`/organizations/${ORG_ID}/residence-status/dashboard`)
      await waitForHydration(page)
      await page.getByText('年次更新').first().click()

      const request = page.waitForRequest(
        r => r.method() === 'POST' && r.url().endsWith('/annual-reviews/review-uuid-001/close'),
      )
      await page.getByRole('row').getByRole('button', { name: 'クローズ' }).click()
      await request
    })

    // ------------------------------------------------------------------------
    // RS-023: 年次更新タブ — 作成失敗を画面に出し、入力を残す
    // ------------------------------------------------------------------------
    test('RS-023: 作成に失敗すると理由が表示され、ダイアログが残る', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)
      await page.route(`**/api/v1/organizations/${ORG_ID}/residence-status/annual-reviews`, async (route) => {
        if (route.request().method() === 'POST') {
          await route.fulfill({
            status: 409,
            json: { error: { code: 'RESIDENCE_STATUS_003', message: '同じ年度のキャンペーンが既に存在します' } },
          })
        } else {
          await route.fallback()
        }
      })

      await page.goto(`/organizations/${ORG_ID}/residence-status/dashboard`)
      await waitForHydration(page)
      await page.getByText('年次更新').first().click()
      await page.getByRole('button', { name: '新規作成' }).click()

      const dialog = page.getByRole('dialog')
      await dialog.locator('input[type="date"]').fill('2099-06-30')
      await dialog.getByRole('button', { name: '作成' }).click()

      await expect(page.getByText('同じ年度のキャンペーンが既に存在します')).toBeVisible({ timeout: 10_000 })
      await expect(dialog.locator('input[type="date"]')).toHaveValue('2099-06-30')
    })
  })

  // ==========================================================================
  // 訪問記録タブ（dashboard.vue 内）
  // ==========================================================================

  test.describe('訪問記録タブ', () => {
    // ------------------------------------------------------------------------
    // RS-008: 訪問記録タブをクリックするとフィルタUIが表示される
    // ------------------------------------------------------------------------
    test('RS-008: 訪問記録タブをクリックするとフィルタUIが表示される', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/dashboard`)
      await waitForHydration(page)

      // 訪問記録タブをクリック
      await page.getByText('訪問記録').first().click()

      // 委員会ID の入力フィールドと検索ボタンが表示される
      await expect(page.getByText('委員会ID').first()).toBeVisible({ timeout: 10_000 })
      await expect(page.getByRole('button', { name: '検索' })).toBeVisible({ timeout: 10_000 })
    })

    // ------------------------------------------------------------------------
    // RS-009: 訪問記録タブ — 横展開安否確認ボタンが表示される
    // ------------------------------------------------------------------------
    test('RS-009: 訪問記録タブに横展開安否確認ボタンが表示される', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/dashboard`)
      await waitForHydration(page)

      // 訪問記録タブをクリック
      await page.getByText('訪問記録').first().click()

      // 横展開安否確認ボタンが表示される
      await expect(page.getByRole('button', { name: '横展開安否確認を発動' })).toBeVisible({
        timeout: 10_000,
      })
    })
  })

  // ==========================================================================
  // 訪問記録入力フォームページ（monitoring-visit-form.vue）
  // ==========================================================================

  test.describe('訪問記録フォームページ', () => {
    // ------------------------------------------------------------------------
    // RS-010: 訪問記録フォームページに遷移できる
    // ------------------------------------------------------------------------
    test('RS-010: 訪問記録フォームページが表示される', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/monitoring-visit-form`)
      await waitForHydration(page)

      // ページタイトルが表示される
      await expect(page.getByRole('heading', { name: '訪問記録の新規登録' })).toBeVisible({
        timeout: 10_000,
      })
    })

    // ------------------------------------------------------------------------
    // RS-011: 訪問記録フォーム — 訪問日時・接触結果・メモのフィールドがある
    // ------------------------------------------------------------------------
    test('RS-011: 訪問記録フォームに必須フィールドが表示される', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/monitoring-visit-form`)
      await waitForHydration(page)

      // 訪問日時ラベルが表示される
      await expect(page.getByText('訪問日時').first()).toBeVisible({ timeout: 10_000 })
      // 接触結果ラベルが表示される
      await expect(page.getByText('接触結果').first()).toBeVisible({ timeout: 10_000 })
      // 考慮メモラベルが表示される
      await expect(page.getByText('考慮メモ').first()).toBeVisible({ timeout: 10_000 })
      // 住戸・居住者・委員会は一覧から選ぶ欄で、必須と分かる。番号の手入力欄は無い
      for (const name of ['住戸 *', '居住者 *', '委員会 *']) {
        await expect(page.getByRole('combobox', { name, exact: true })).toHaveAttribute('aria-required', 'true')
      }
      await expect(page.locator('main input[type="number"]')).toHaveCount(0)
      // 0件のときは、選べない理由が出る
      await expect(page.getByText('この組織には住戸が登録されていません', { exact: false })).toBeVisible()
      await expect(page.getByText('この組織には委員会がありません', { exact: false })).toBeVisible()
    })

    // ------------------------------------------------------------------------
    // RS-012: 訪問記録フォーム — 登録ボタンは必須項目未入力時に無効
    // ------------------------------------------------------------------------
    test('RS-012: 必須項目が未入力の場合は登録ボタンが無効になる', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/monitoring-visit-form`)
      await waitForHydration(page)

      // 登録ボタンが表示される（初期状態では必須項目未入力なので disabled）
      const submitButton = page.getByRole('button', { name: '登録する' })
      await expect(submitButton).toBeVisible({ timeout: 10_000 })
      await expect(submitButton).toBeDisabled()
    })

    // ------------------------------------------------------------------------
    // RS-021: 一覧から選んで登録する（360px 幅・101件目の住戸・失敗後の送り直し）
    // ------------------------------------------------------------------------
    test('RS-021: スマートフォンの幅で住戸・居住者・委員会を選び、失敗の理由を見て送り直せる', async ({ page }) => {
      await page.setViewportSize({ width: 360, height: 800 })
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      const longName = '高齢者見守りと居住実態の確認を担当するとても長い名前の合同委員会'
      await setupResidenceStatusMocks(page, ORG_ID, {
        units: Array.from({ length: 101 }, (_, i) => ({ id: i + 1, unitNumber: `U-${i + 1}` })),
        residents: { 101: [
          { id: 1001, lastName: '山田', firstName: '太郎', moveOutDate: null },
          { id: 1002, lastName: '佐藤', firstName: '花子', moveOutDate: '2026-01-31' },
        ] },
        committees: [{ id: 5, name: longName, viewLevel: 'LIMITED' }],
      })
      const bodies: Record<string, unknown>[] = []
      await page.route(`**/api/v1/organizations/${ORG_ID}/residence-status/monitoring-visits`, async (route) => {
        if (route.request().method() !== 'POST') return route.fallback()
        bodies.push(route.request().postDataJSON())
        if (bodies.length > 1) return route.fallback()
        await route.fulfill({ status: 409, json: { error: { code: 'RESIDENCE_STATUS_011', message: 'x' } } })
      })

      await page.goto(`/organizations/${ORG_ID}/residence-status/monitoring-visit-form`)
      await waitForHydration(page)
      const noOverflow = async () =>
        expect(await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)).toBeLessThanOrEqual(0)

      await page.getByRole('combobox', { name: '住戸 *', exact: true }).click()
      await page.getByRole('searchbox').fill('U-101')
      await page.getByRole('option', { name: 'U-101', exact: true }).click()
      await page.getByRole('combobox', { name: '居住者 *', exact: true }).click()
      await expect(page.getByRole('option')).toHaveText(['山田 太郎', '佐藤 花子（転出済み）'])
      await page.getByRole('option', { name: '山田 太郎', exact: true }).click()
      await page.getByRole('combobox', { name: '委員会 *', exact: true }).click()
      await noOverflow()
      await page.getByRole('option', { name: longName }).click()
      await noOverflow()

      const visitedAt = page.getByLabel('訪問日時')
      await visitedAt.fill('12/01/2026 10:30')
      await visitedAt.press('Tab')
      await expect(visitedAt).toHaveValue('12/01/2026 10:30')

      const submitButton = page.getByRole('button', { name: '登録する' })
      await submitButton.click()
      await expect(page.getByRole('alert').filter({ hasText: '見守りの同意を撤回しています' })).toBeVisible()
      await expect(page.getByRole('combobox', { name: '居住者 *', exact: true })).toHaveText('山田 太郎')
      await noOverflow()

      await submitButton.click()
      await expect(page).toHaveURL(/\/residence-status\/dashboard$/)
      await expect(page.getByText('訪問記録を登録しました')).toBeVisible()
      expect(bodies).toHaveLength(2)
      expect(bodies[1]).toEqual({
        committeeId: 5,
        residentRegistryId: 1001,
        visitedAt: await page.evaluate(() => new Date(2026, 11, 1, 10, 30).toISOString()),
        contactResult: 'MET',
        considerationMemo: null,
        nextVisitRecommendedAt: null,
      })
    })

    // ------------------------------------------------------------------------
    // RS-022: 一般メンバーには住戸・居住者を読み込まず、権限が無い旨だけを出す
    // ------------------------------------------------------------------------
    test('RS-022: 一般メンバーには権限が無い旨を出し、住戸・居住者・委員会を読み込まない', async ({ page }) => {
      const member = { userId: 2, displayName: 'E2E Member', role: 'MEMBER' } as const
      await page.setViewportSize({ width: 360, height: 800 })
      await setupAuth(page, member)
      await setupLayoutMocks(page, member)
      await setupResidenceStatusMocks(page, ORG_ID)
      const loaded: string[] = []
      page.on('request', (r) => { if (/\/api\/.*\/(dwelling-units|residents|committees)(\/|\?|$)/.test(r.url())) loaded.push(r.url()) })

      await page.goto(`/organizations/${ORG_ID}/residence-status/monitoring-visit-form`)
      await waitForHydration(page)
      await expect(page.getByTestId('visit-access-denied')).toContainText('訪問記録を登録する権限がありません')
      await expect(page.getByRole('combobox', { name: '住戸 *', exact: true })).toHaveCount(0)
      await expect(page.getByRole('button', { name: '登録する' })).toHaveCount(0)
      expect(await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)).toBeLessThanOrEqual(0)
      expect(loaded).toEqual([])
      await page.getByTestId('visit-access-back').click()
      await expect(page).toHaveURL(new RegExp(`/organizations/${ORG_ID}/?$`))
    })
  })

  // ==========================================================================
  // 訪問記録レビューページ（monitoring-visits-review.vue）
  // ==========================================================================

  test.describe('訪問記録レビューページ（管理者）', () => {
    // ------------------------------------------------------------------------
    // RS-013: 訪問記録レビューページに遷移できる
    // ------------------------------------------------------------------------
    test('RS-013: 訪問記録レビューページが表示される', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/monitoring-visits-review`)
      await waitForHydration(page)

      // ページタイトルが表示される
      await expect(
        page.getByRole('heading', { name: '訪問履歴レビュー（管理者）' }),
      ).toBeVisible({ timeout: 10_000 })
    })

    // ------------------------------------------------------------------------
    // RS-014: 訪問記録レビューページ — フィルター（委員会ID/居住者ID）切り替えができる
    // ------------------------------------------------------------------------
    test('RS-014: 委員会ID・居住者ID の検索モード切り替えができる', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/monitoring-visits-review`)
      await waitForHydration(page)

      // 委員会ID モードボタンが表示される
      await expect(page.getByRole('button', { name: '委員会ID' })).toBeVisible({
        timeout: 10_000,
      })
      // 居住者ID モードボタンが表示される
      await expect(page.getByRole('button', { name: '居住者ID' })).toBeVisible({
        timeout: 10_000,
      })

      // 居住者ID モードに切り替える
      await page.getByRole('button', { name: '居住者ID' }).click()

      // 居住者台帳ID のラベルが表示される
      await expect(page.getByText('居住者台帳ID').first()).toBeVisible({ timeout: 10_000 })
    })
  })

  // ==========================================================================
  // 委員会管理ページ（committee-management.vue）
  // ==========================================================================

  test.describe('委員会管理ページ', () => {
    // ------------------------------------------------------------------------
    // RS-015: 委員会管理ページに遷移できる
    // ------------------------------------------------------------------------
    test('RS-015: 委員会管理ページが表示される', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/committee-management`)
      await waitForHydration(page)

      // ページタイトルが表示される
      await expect(page.getByRole('heading', { name: '見守り委員会管理' })).toBeVisible({
        timeout: 10_000,
      })
    })

    // ------------------------------------------------------------------------
    // RS-016: 委員会管理ページ — リスク分布サマリが表示される
    // ------------------------------------------------------------------------
    test('RS-016: 委員会管理ページにリスク分布サマリが表示される', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID, {
        dashboard: buildDashboard({
          highRiskCount: 5,
          midRiskCount: 18,
          lowRiskCount: 97,
          totalResidents: 120,
        }),
      })

      await page.goto(`/organizations/${ORG_ID}/residence-status/committee-management`)
      await waitForHydration(page)

      // リスク分布サマリのラベルが表示される
      await expect(page.getByText('リスク分布サマリ')).toBeVisible({ timeout: 10_000 })
      await expect(page.getByText('高リスク住民数').first()).toBeVisible({ timeout: 10_000 })
      await expect(page.getByText('中リスク住民数').first()).toBeVisible({ timeout: 10_000 })
      await expect(page.getByText('低リスク住民数').first()).toBeVisible({ timeout: 10_000 })
    })

    // ------------------------------------------------------------------------
    // RS-017: 委員会管理ページ — 訪問記録作成ボタンが表示される
    // ------------------------------------------------------------------------
    test('RS-017: 委員会管理ページに新規訪問記録作成ボタンが表示される', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/committee-management`)
      await waitForHydration(page)

      // 新規訪問記録作成ボタンが表示される
      await expect(page.getByRole('button', { name: '新規訪問記録を作成' })).toBeVisible({
        timeout: 10_000,
      })
    })

    // ------------------------------------------------------------------------
    // RS-018: 委員会管理ページ — ActivityScoreCard が表示される
    // ------------------------------------------------------------------------
    test('RS-018: 委員会管理ページに ActivityScoreCard が表示される', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/committee-management`)
      await waitForHydration(page)

      // リスクスコア表示例のセクションが表示される
      await expect(page.getByText('リスクスコア表示例')).toBeVisible({ timeout: 10_000 })
      // ActivityScoreCard に表示されるデモデータ（見本 太郎）が表示される
      await expect(page.getByText('見本 太郎').first()).toBeVisible({ timeout: 10_000 })
    })

    // ------------------------------------------------------------------------
    // RS-019: 委員会管理ページ — 委員会IDを入力して訪問履歴ボタンが有効になる
    // ------------------------------------------------------------------------
    test('RS-019: 委員会ID を入力すると訪問履歴を見るボタンが有効になる', async ({ page }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID)

      await page.goto(`/organizations/${ORG_ID}/residence-status/committee-management`)
      await waitForHydration(page)

      // 訪問履歴を見るボタンは初期状態で無効
      const visitHistoryButton = page.getByRole('button', { name: '訪問履歴を見る' })
      await expect(visitHistoryButton).toBeVisible({ timeout: 10_000 })
      await expect(visitHistoryButton).toBeDisabled()

      // 委員会IDを入力する
      await page.getByPlaceholder('委員会IDを入力').fill('10')

      // 入力後はボタンが有効になる
      await expect(visitHistoryButton).toBeEnabled()
    })
  })

  // ==========================================================================
  // 訪問記録データ表示（dashboard.vue 訪問記録タブ）
  // ==========================================================================

  test.describe('訪問記録データ表示', () => {
    // ------------------------------------------------------------------------
    // RS-020: 訪問記録タブ — 検索結果が表示される
    // ------------------------------------------------------------------------
    test('RS-020: 訪問記録タブで検索すると結果が表示される（レビューページ）', async ({
      page,
    }) => {
      await setupAuth(page, ADMIN_USER)
      await setupLayoutMocks(page, ADMIN_USER)
      await setupResidenceStatusMocks(page, ORG_ID, {
        visits: [
          buildMonitoringVisit({
            contactResult: 'MET',
            considerationMemo: '元気そうでした',
          }),
        ],
      })

      await page.goto(`/organizations/${ORG_ID}/residence-status/monitoring-visits-review`)
      await waitForHydration(page)

      // 委員会ID を入力して検索
      await page.getByPlaceholder('委員会IDを入力').fill('10')
      await page.getByRole('button', { name: '検索' }).click()

      // 訪問記録が表示される（対面確認タグ）
      await expect(page.getByText('対面確認').first()).toBeVisible({ timeout: 10_000 })
    })
  })
})
