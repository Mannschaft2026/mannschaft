import { test, expect } from '@playwright/test'
import type { Page, Route } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import { TEAM_ID, mockTeam } from '../teams/helpers'
import type { components } from '../../../app/types/generated'

/**
 * F07.4 カルテ — Playwright E2E テスト（API 境界のみモック）
 *
 * テストID: CHART-001 〜 CHART-008
 *
 * 仕様書: docs/features/F07.4_chart.md
 *
 * CMP-261204-1816 AC-10: fixture は BE の DTO（生成型）に `satisfies` で当てる。
 * 旧 fixture は clientName / staffName / status / notes / sections など BE に無いキーで書かれており、
 * 壊れた実装を緑にしていた。生成型に当てることで、型と実装がずれれば typecheck で落ちる。
 */
type Schemas = components['schemas']

const CHART_ID = 1

const MOCK_SUMMARY = {
  id: CHART_ID,
  teamId: TEAM_ID,
  customerUserId: 10,
  customerDisplayName: '佐藤花子',
  staffUserId: 2,
  staffDisplayName: '山田スタッフ',
  visitDate: '2026-04-10',
  chiefComplaint: '肩こり・首の張り',
  isPinned: false,
  isSharedToCustomer: false,
  hasAllergyInfo: false,
  photoCount: 0,
  createdAt: '2026-04-10T00:00:00Z',
} satisfies Schemas['ChartRecordSummaryResponse']

const MOCK_SUMMARY_ANONYMIZED = {
  id: 2,
  teamId: TEAM_ID,
  // 退会で匿名化されたカルテ（customerUserId・顧客名なし）
  staffUserId: 2,
  staffDisplayName: '山田スタッフ',
  visitDate: '2026-04-12',
  chiefComplaint: '腰痛',
  isPinned: false,
} satisfies Schemas['ChartRecordSummaryResponse']

const MOCK_DETAIL = {
  id: CHART_ID,
  teamId: TEAM_ID,
  customerUserId: 10,
  customerDisplayName: '佐藤花子',
  staffUserId: 2,
  staffDisplayName: '山田スタッフ',
  visitDate: '2026-04-10',
  chiefComplaint: '肩こり・首の張り',
  treatmentNote: '施術後、症状改善',
  nextRecommendation: '2週間後',
  nextVisitRecommendedDate: '2026-04-24',
  allergyInfo: '',
  isPinned: false,
  isSharedToCustomer: false,
  sectionsEnabled: {},
  photos: [],
  formulas: [],
  bodyMarks: [],
  customFields: [],
  version: 1,
  createdAt: '2026-04-10T00:00:00Z',
} satisfies Schemas['ChartRecordResponse']

const MOCK_CHARTS_LIST = {
  data: [MOCK_SUMMARY, MOCK_SUMMARY_ANONYMIZED],
  meta: { page: 0, size: 20, total: 2, totalPages: 1 },
} satisfies Schemas['PagedResponseChartRecordSummaryResponse']

const MOCK_MEMBERS = [
  { userId: 10, displayName: '佐藤花子', avatarUrl: null, roleName: 'MEMBER', joinedAt: '2026-01-01T00:00:00Z' },
  { userId: 2, displayName: '山田スタッフ', avatarUrl: null, roleName: 'ADMIN', joinedAt: '2026-01-01T00:00:00Z' },
]

const json = (route: Route, body: unknown, status = 200) =>
  route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) })

interface Captured {
  post?: Record<string, unknown>
  put?: Record<string, unknown>
}

async function mockChartApis(page: Page, captured: Captured = {}): Promise<void> {
  // キャッチオール
  await page.route('**/api/v1/**', route => json(route, { data: [] }))
  await mockTeam(page)

  await page.route(`**/api/v1/teams/${TEAM_ID}/members/all`, route => json(route, { data: MOCK_MEMBERS }))

  // カルテ一覧・作成
  await page.route(new RegExp(`/api/v1/teams/${TEAM_ID}/charts(\\?.*)?$`), async (route) => {
    const method = route.request().method()
    if (method === 'GET') return json(route, MOCK_CHARTS_LIST)
    if (method === 'POST') {
      captured.post = route.request().postDataJSON()
      return json(route, { data: { ...MOCK_DETAIL, id: 99 } }, 201)
    }
    return route.continue()
  })

  // カルテ詳細・更新
  await page.route(`**/api/v1/teams/${TEAM_ID}/charts/${CHART_ID}`, async (route) => {
    const method = route.request().method()
    if (method === 'GET') return json(route, { data: MOCK_DETAIL })
    if (method === 'PUT') {
      captured.put = route.request().postDataJSON()
      return json(route, { data: { ...MOCK_DETAIL, treatmentNote: '更新されたメモ', version: 2 } })
    }
    return route.continue()
  })
}

// ---------------------------------------------------------------------------
// テストケース
// ---------------------------------------------------------------------------

test.describe('CHART-001〜006: F07.4 カルテ', () => {
  test.beforeEach(async ({ page }) => {
    await page.addInitScript(() => {
      localStorage.setItem(
        'accessToken',
        'eyJhbGciOiJIUzM4NCJ9.e2UyZV90ZXN0X3VzZXJ9.placeholder_for_e2e',
      )
      localStorage.setItem('refreshToken', 'e2e-refresh-token-placeholder')
      localStorage.setItem(
        'currentUser',
        JSON.stringify({
          id: 2,
          email: 'e2e-user@example.com',
          displayName: 'e2e_user',
          profileImageUrl: null,
        }),
      )
    })
  })

  test('CHART-001: カルテページが表示される', async ({ page }) => {
    await mockChartApis(page)
    await page.goto(`/teams/${TEAM_ID}/charts`)
    await waitForHydration(page)
    await expect(page.getByRole('heading', { name: 'カルテ管理' })).toBeVisible({ timeout: 10_000 })
  })

  test('CHART-002: 一覧に顧客名・担当名が出て、匿名化カルテは代わりの表記になる（status バッジは無い）', async ({ page }) => {
    await mockChartApis(page)
    await page.goto(`/teams/${TEAM_ID}/charts`)
    await waitForHydration(page)

    await expect(page.getByText('佐藤花子')).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('山田スタッフ').first()).toBeVisible()
    await expect(page.getByText('顧客情報なし')).toBeVisible()
    await expect(page.getByText('確定')).toHaveCount(0)
  })

  test('CHART-003: 顧客を選んでカルテを作成できる（POST 本文が BE の形）', async ({ page }) => {
    const captured: Captured = {}
    await mockChartApis(page, captured)
    await page.goto(`/teams/${TEAM_ID}/charts`)
    await waitForHydration(page)

    await page.getByTestId('chart-list-create').click()
    const submit = page.getByTestId('chart-form-submit')
    await expect(submit).toBeDisabled()

    await page.getByTestId('chart-form-customer').click()
    await page.getByRole('option', { name: '佐藤花子' }).click()
    await expect(submit).toBeEnabled()
    await submit.click()

    await expect.poll(() => captured.post).toBeTruthy()
    expect(captured.post).toMatchObject({ customerUserId: 10, staffUserId: 2 })
    expect(captured.post!.visitDate).toMatch(/^\d{4}-\d{2}-\d{2}$/)
    expect(captured.post).not.toHaveProperty('clientName')
    expect(captured.post).not.toHaveProperty('sections')
  })

  test('CHART-004: 詳細から編集し、version と既存値を PUT する', async ({ page }) => {
    const captured: Captured = {}
    await mockChartApis(page, captured)
    await page.goto(`/teams/${TEAM_ID}/charts`)
    await waitForHydration(page)

    await page.getByText('佐藤花子').click()
    await expect(page.getByTestId('chart-detail')).toBeVisible({ timeout: 10_000 })
    await page.getByTestId('chart-detail-edit').click()
    await page.getByTestId('chart-form-submit').click()

    await expect.poll(() => captured.put).toBeTruthy()
    expect(captured.put).toMatchObject({
      version: 1,
      visitDate: '2026-04-10',
      staffUserId: 2,
      chiefComplaint: '肩こり・首の張り',
      treatmentNote: '施術後、症状改善',
      nextRecommendation: '2週間後',
      nextVisitRecommendedDate: '2026-04-24',
    })
  })

  test('CHART-005: 個人カルテページが BE 形式（担当名 null）で表示される（/my/charts）', async ({ page }) => {
    await page.route('**/api/v1/**', route => json(route, { data: [], meta: { total: 0 } }))
    await page.route('**/api/v1/charts/me**', route =>
      json(route, {
        data: [{ ...MOCK_SUMMARY, staffDisplayName: undefined }],
        meta: { page: 0, size: 20, total: 1, totalPages: 1 },
      } satisfies Schemas['PagedResponseChartRecordSummaryResponse']),
    )

    await page.goto('/my/charts')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: 'マイカルテ' })).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('担当者未設定')).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('肩こり・首の張り')).toBeVisible()
  })

  test('CHART-007: MEMBER にはチームのカルテ一覧 API を呼ばずに「権限がありません」を出し、マイカルテへ案内する（CMP-261205-2113 AC-16）', async ({ page }) => {
    const listCalls: string[] = []
    await mockChartApis(page)
    await page.route(`**/api/v1/teams/${TEAM_ID}/me/permissions`, route =>
      json(route, { data: { roleName: 'MEMBER', permissions: [] } }))
    page.on('request', (req) => {
      if (new RegExp(`/api/v1/teams/${TEAM_ID}/charts(\\?.*)?$`).test(req.url())) listCalls.push(req.url())
    })
    await page.goto(`/teams/${TEAM_ID}/charts`)
    await waitForHydration(page)

    await expect(page.getByTestId('chart-forbidden')).toBeVisible({ timeout: 10_000 })
    await expect(page.getByTestId('chart-forbidden')).toContainText('権限がありません')
    await expect(page.getByTestId('chart-list-create')).toHaveCount(0)
    await page.getByTestId('chart-forbidden-my-charts').click()
    await expect(page).toHaveURL(/\/my\/charts$/)
    expect(listCalls).toEqual([])
  })

  test('CHART-008: マイカルテの詳細は /api/v1/charts/me/{id} で取り、チームのカルテ詳細 API は呼ばない（CMP-261205-2113 AC-15）', async ({ page }) => {
    const teamDetailCalls: string[] = []
    await page.route('**/api/v1/**', route => json(route, { data: [], meta: { total: 0 } }))
    await page.route(/\/api\/v1\/charts\/me(\?.*)?$/, route =>
      json(route, {
        data: [MOCK_SUMMARY],
        meta: { page: 0, size: 20, total: 1, totalPages: 1 },
      } satisfies Schemas['PagedResponseChartRecordSummaryResponse']),
    )
    await page.route(`**/api/v1/charts/me/${CHART_ID}`, route =>
      json(route, {
        data: {
          id: CHART_ID,
          teamId: TEAM_ID,
          customerUserId: 2,
          visitDate: '2026-04-10',
          staffDisplayName: '山田スタッフ',
          chiefComplaint: '肩こり・首の張り',
          treatmentNote: '本人向けの施術メモ',
          allergyInfo: 'ラテックス',
          photos: [{ id: 5, photoType: 'AFTER', signedUrl: 'https://cdn.example.test/shared.png' }],
        },
      } satisfies Schemas['ApiResponseMyChartDetailResponse']),
    )
    page.on('request', (req) => {
      if (/\/api\/v1\/teams\/[^/]+\/charts\/\d+/.test(req.url())) teamDetailCalls.push(req.url())
    })

    await page.goto('/my/charts')
    await waitForHydration(page)
    await page.getByTestId(`my-chart-${CHART_ID}`).click()
    await expect(page.getByText('本人向けの施術メモ')).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('ラテックス')).toBeVisible()
    expect(teamDetailCalls).toEqual([])
  })

  test('CHART-006: モバイル幅 375px でページが横にはみ出さない（AC-17）', async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 812 })
    await mockChartApis(page)
    await page.goto(`/teams/${TEAM_ID}/charts`)
    await waitForHydration(page)
    await expect(page.getByText('佐藤花子')).toBeVisible({ timeout: 10_000 })

    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)
    expect(overflow).toBeLessThanOrEqual(0)

    await page.getByText('佐藤花子').click()
    await expect(page.getByTestId('chart-detail')).toBeVisible({ timeout: 10_000 })
    const detailOverflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)
    expect(detailOverflow).toBeLessThanOrEqual(0)
  })
})
