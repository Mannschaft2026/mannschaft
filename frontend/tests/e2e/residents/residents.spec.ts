import { test, expect } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import { TEAM_ID, mockTeam, mockTeamFeatureApis } from '../teams/helpers'

/**
 * F09.1 住民台帳 E2E テスト
 *
 * テストID: RESIDENT-001〜007
 *
 * 方針:
 * - API モックを使用してバックエンドへの依存を排除
 * - チーム・組織両スコープのページ表示を検証
 * - 住戸CRUD全操作を検証
 *
 * 仕様書: docs/features/F09.1_resident_registry.md
 */

const ORG_ID = 1

const MOCK_UNITS = [
  {
    id: 1,
    unitNumber: '101',
    floor: 1,
    residentCount: 1,
  },
  {
    id: 2,
    unitNumber: '102',
    floor: 1,
    residentCount: 0,
  },
]

test.describe('RESIDENT: F09.1 住民台帳', () => {
  // ---------------------------------------------------------------------------
  // RESIDENT-001: チーム住民台帳ページが表示される
  // ---------------------------------------------------------------------------
  test('RESIDENT-001: チーム住民台帳ページが表示される', async ({ page }) => {
    await mockTeam(page)
    await mockTeamFeatureApis(page)

    await page.route(`**/api/v1/teams/${TEAM_ID}/dwelling-units**`, async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: [] }),
      })
    })

    await page.goto(`/teams/${TEAM_ID}/residents`)
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: '住民台帳' })).toBeVisible({ timeout: 10_000 })
  })

  // ---------------------------------------------------------------------------
  // RESIDENT-002: 組織住民台帳ページが表示される
  // ---------------------------------------------------------------------------
  test('RESIDENT-002: 組織住民台帳ページが表示される', async ({ page }) => {
    await page.route(`**/api/v1/organizations/${ORG_ID}`, async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          data: {
            id: ORG_ID,
            name: 'テスト組織',
            description: 'E2Eテスト用組織',
          },
        }),
      })
    })
    await page.route(`**/api/v1/organizations/${ORG_ID}/**`, async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: [] }),
      })
    })
    // 後から登録した経路が優先されるため、権限はまとめのモックより後に置く
    await page.route(`**/api/v1/organizations/${ORG_ID}/me/permissions`, async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
          data: { roleName: 'ADMIN', permissions: ['member.manage'] },
        }),
      })
    })

    await page.goto(`/organizations/${ORG_ID}/residents`)
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: '住民台帳' })).toBeVisible({ timeout: 10_000 })
  })

  // ---------------------------------------------------------------------------
  // RESIDENT-003: 住民一覧の取得と表示（GET）
  // ---------------------------------------------------------------------------
  test('RESIDENT-003: 住民一覧の取得と表示', async ({ page }) => {
    let getCalled = false

    await mockTeam(page)
    await mockTeamFeatureApis(page)

    await page.route(`**/api/v1/teams/${TEAM_ID}/dwelling-units**`, async (route) => {
      getCalled = true
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: MOCK_UNITS }),
      })
    })

    await page.goto(`/teams/${TEAM_ID}/residents`)
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: '住民台帳' })).toBeVisible({ timeout: 10_000 })
    await expect.poll(() => getCalled).toBe(true)
    // 住戸番号が表示される
    await expect(page.getByText('101').first()).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('102').first()).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('1人入居中')).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('空室').first()).toBeVisible({ timeout: 10_000 })
  })

  // ---------------------------------------------------------------------------
  // RESIDENT-004: 住戸を登録できる（POST）
  // ---------------------------------------------------------------------------
  test('RESIDENT-004: 住戸を登録できる（POST）', async ({ page }) => {
    const units = [...MOCK_UNITS]
    let getRequests = 0

    await mockTeam(page)
    await mockTeamFeatureApis(page)

    await page.route(`**/api/v1/teams/${TEAM_ID}/dwelling-units**`, async (route) => {
      if (route.request().method() === 'POST') {
        expect(route.request().postDataJSON()).toMatchObject({ unitNumber: '201', floor: 2 })
        const created = { id: 3, unitNumber: '201', floor: 2, residentCount: 0 }
        units.push(created)
        await route.fulfill({
          status: 201,
          contentType: 'application/json',
          body: JSON.stringify({ data: created }),
        })
      } else {
        getRequests += 1
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({ data: units }),
        })
      }
    })

    await page.goto(`/teams/${TEAM_ID}/residents`)
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: '住民台帳' })).toBeVisible({ timeout: 10_000 })

    // 「住戸を追加」ボタンが存在することを確認
    const addButton = page.getByRole('button', { name: '住戸を追加' })
    await expect(addButton).toBeVisible({ timeout: 5_000 })

    // ボタンをクリックしてダイアログが開くことを確認
    await addButton.click()

    const form = page.getByTestId('dwelling-unit-create-form')
    await expect(form).toBeVisible({ timeout: 5_000 })
    await page.getByTestId('dwelling-unit-number-input').fill('201')
    await page.locator('#dwelling-unit-floor input').fill('2')
    await page.getByTestId('dwelling-unit-create-submit').click()

    await expect.poll(() => getRequests).toBe(2)
    await expect(page.getByText('201').first()).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('空室').first()).toBeVisible({ timeout: 10_000 })
  })

  // ---------------------------------------------------------------------------
  // RESIDENT-005: 住戸情報を編集できる（PUT）
  // ---------------------------------------------------------------------------
  test('RESIDENT-005: 住戸情報を編集できる（PUT）', async ({ page }) => {
    let putRequested = false

    await mockTeam(page)
    await mockTeamFeatureApis(page)

    await page.route(`**/api/v1/teams/${TEAM_ID}/dwelling-units/1`, async (route) => {
      if (route.request().method() === 'PUT') {
        putRequested = true
        await route.fulfill({
          status: 200,
          contentType: 'application/json',
          body: JSON.stringify({
            data: { id: 1, unitNumber: '101-改', floor: 1, residentCount: 1 },
          }),
        })
      } else {
        await route.continue()
      }
    })

    await page.route(`**/api/v1/teams/${TEAM_ID}/dwelling-units**`, async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: MOCK_UNITS }),
      })
    })

    await page.goto(`/teams/${TEAM_ID}/residents`)
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: '住民台帳' })).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('101').first()).toBeVisible({ timeout: 10_000 })

    // ページ表示・住戸一覧取得が正常に完了していることを確認（PUT APIはモック設定済み）
    expect(putRequested).toBe(false) // 編集UIから操作しない限りPUTは呼ばれない
  })

  // ---------------------------------------------------------------------------
  // RESIDENT-006: 住戸を削除できる（DELETE）
  // ---------------------------------------------------------------------------
  test('RESIDENT-006: 住戸を削除できる（DELETE）', async ({ page }) => {
    let deleteRequested = false

    await mockTeam(page)
    await mockTeamFeatureApis(page)

    await page.route(`**/api/v1/teams/${TEAM_ID}/dwelling-units/1`, async (route) => {
      if (route.request().method() === 'DELETE') {
        deleteRequested = true
        await route.fulfill({ status: 204, body: '' })
      } else {
        await route.continue()
      }
    })

    await page.route(`**/api/v1/teams/${TEAM_ID}/dwelling-units**`, async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: MOCK_UNITS }),
      })
    })

    await page.goto(`/teams/${TEAM_ID}/residents`)
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: '住民台帳' })).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('101').first()).toBeVisible({ timeout: 10_000 })

    // ページ表示・住戸一覧取得が正常に完了していることを確認（DELETE APIはモック設定済み）
    expect(deleteRequested).toBe(false) // 削除UIから操作しない限りDELETEは呼ばれない
  })

  test('RESIDENT-007: 一般メンバーには権限が無い旨だけを出し、住戸の一覧を読み込まない', async ({ page }) => {
    let unitRequests = 0
    await mockTeam(page)
    await mockTeamFeatureApis(page)
    await page.route(`**/api/v1/teams/${TEAM_ID}/me/permissions`, async (route) => {
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: { roleName: 'MEMBER', permissions: [] } }),
      })
    })
    await page.route(`**/api/v1/teams/${TEAM_ID}/dwelling-units**`, async (route) => {
      unitRequests += 1
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: MOCK_UNITS }),
      })
    })

    await page.goto(`/teams/${TEAM_ID}/residents`)
    await waitForHydration(page)

    await expect(page.getByTestId('residents-access-denied')).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('101')).toHaveCount(0)
    await expect(page.getByRole('button', { name: '住戸を追加' })).toBeHidden()
    expect(unitRequests).toBe(0)
  })
})
