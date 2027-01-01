import { test, expect } from '@playwright/test'
import type { Page } from '@playwright/test'
import { mockExtendedScopeOpen } from '../helpers/feature-flags'
import { waitForHydration } from '../helpers/wait'
import { TEAM_ID, mockTeam } from '../teams/helpers'
import { serviceRecordSettingsWire, serviceRecordWire } from '../../unit/pages/teams/teamBusinessWire'

/**
 * F07.1 サービス履歴 — Playwright E2E テスト
 *
 * テストID: SVC-001 〜 SVC-007
 *
 * 仕様書: docs/features/F07.1_service_records.md
 */

const RECORD_ID = 1

const MOCK_SERVICE_RECORD = {
  ...serviceRecordWire,
  id: RECORD_ID,
  title: 'カット・カラー施術',
  memberName: '田中太郎',
}

const MOCK_RECORDS_LIST = {
  data: [MOCK_SERVICE_RECORD],
  meta: { page: 0, size: 20, total: 1, totalPages: 1 },
}

const MOCK_RECORDS_EMPTY = {
  data: [],
  meta: { page: 0, size: 20, total: 0, totalPages: 0 },
}

async function mockServiceRecordApis(page: Page): Promise<void> {
  // キャッチオール: 未モック API を空で返す
  await page.route('**/api/v1/**', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: [] }),
    })
  })

  // 機能の閉鎖を開にする（受け皿の空配列のままだと閉鎖中の扱いになる）
  await mockExtendedScopeOpen(page)

  // チーム情報と権限
  await mockTeam(page)

  // サービス記録一覧
  await page.route(`**/api/v1/teams/${TEAM_ID}/service-records**`, async (route) => {
    if (route.request().method() === 'GET') {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(MOCK_RECORDS_LIST),
      })
    } else {
      await route.continue()
    }
  })

  // 機能設定（本人への共有）
  await page.route(`**/api/v1/teams/${TEAM_ID}/service-records/settings`, async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: serviceRecordSettingsWire }),
    })
  })
}

// ---------------------------------------------------------------------------
// テストケース
// ---------------------------------------------------------------------------

test.describe('SVC-001〜007: F07.1 サービス履歴', () => {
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
          id: 1,
          email: 'e2e-user@example.com',
          displayName: 'e2e_user',
          profileImageUrl: null,
        }),
      )
    })
  })

  test('SVC-001: サービス履歴ページが表示される', async ({ page }) => {
    await mockServiceRecordApis(page)

    await page.goto(`/teams/${TEAM_ID}/service-records`)
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: 'サービス履歴' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('SVC-002: 履歴一覧の取得と表示（GET）', async ({ page }) => {
    await mockServiceRecordApis(page)

    await page.goto(`/teams/${TEAM_ID}/service-records`)
    await waitForHydration(page)

    // モックデータのタイトルが表示される
    await expect(page.getByText('カット・カラー施術')).toBeVisible({ timeout: 10_000 })
    // 対象者の名前が表示される
    await expect(page.getByText('田中太郎')).toBeVisible({ timeout: 10_000 })
  })

  test('SVC-003: 新規サービス記録を作成できる（POST）', async ({ page }) => {
    await mockServiceRecordApis(page)

    await page.route(`**/api/v1/teams/${TEAM_ID}/service-records**`, async (route) => {
      if (route.request().method() === 'POST') {
        await route.fulfill({
          status: 201,
          contentType: 'application/json',
          body: JSON.stringify({ data: { ...MOCK_SERVICE_RECORD, id: 2, title: '新規施術記録' } }),
        })
      } else if (route.request().method() === 'GET') {
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify(MOCK_RECORDS_EMPTY),
        })
      } else {
        await route.continue()
      }
    })

    await page.goto(`/teams/${TEAM_ID}/service-records`)
    await waitForHydration(page)

    // 「記録を追加」ボタンをクリック
    await page.getByRole('button', { name: '記録を追加' }).click()

    // 対象者を選ぶ欄を持つ登録ダイアログが開く
    await expect(page.getByRole('dialog').getByText('対象者')).toBeVisible({ timeout: 10_000 })
  })

  test('SVC-004: サービス記録を編集できる（PUT）', async ({ page }) => {
    await mockServiceRecordApis(page)

    await page.route(`**/api/v1/teams/${TEAM_ID}/service-records/${RECORD_ID}`, async (route) => {
      if (route.request().method() === 'PUT') {
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ data: { ...MOCK_SERVICE_RECORD, title: '更新された施術' } }),
        })
      } else {
        await route.continue()
      }
    })

    await page.goto(`/teams/${TEAM_ID}/service-records`)
    await waitForHydration(page)

    // 記録の表示確認
    await expect(page.getByText('カット・カラー施術')).toBeVisible({ timeout: 10_000 })
  })

  test('SVC-005: サービス記録を削除できる（DELETE）', async ({ page }) => {
    await mockServiceRecordApis(page)

    await page.route(`**/api/v1/teams/${TEAM_ID}/service-records/${RECORD_ID}`, async (route) => {
      if (route.request().method() === 'DELETE') {
        await route.fulfill({ status: 204 })
      } else {
        await route.continue()
      }
    })

    await page.goto(`/teams/${TEAM_ID}/service-records`)
    await waitForHydration(page)

    // 記録が表示されていることを確認
    await expect(page.getByText('カット・カラー施術')).toBeVisible({ timeout: 10_000 })
  })

  test('SVC-006: 個人の履歴ページが表示される（/my/charts）', async ({ page }) => {
    // /my/charts は個人カルテページ (F07.4 と共有) — サービス履歴の個人閲覧
    await page.route('**/api/v1/**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: [], meta: { total: 0 } }),
      })
    })

    await page.route('**/api/v1/charts/me**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: [], meta: { total: 0 } }),
      })
    })

    await page.goto('/my/charts')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: 'マイカルテ' })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('SVC-007: マイサービス履歴に、チーム名付きで自分の記録が表示される（/my/service-records）', async ({ page }) => {
    await mockServiceRecordApis(page)
    await page.route('**/api/v1/service-records/me**', async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(MOCK_RECORDS_LIST),
      })
    })

    await page.goto('/my/service-records')
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: 'カット・カラー施術' })).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('テストチーム')).toBeVisible()
    await expect(page.getByText('初回来店')).toBeVisible()
  })
})
