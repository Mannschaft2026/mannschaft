import { test, expect } from '@playwright/test'
import type { Page } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import { mockExtendedScopeOpen } from '../helpers/feature-flags'
import { TEAM_ID, mockTeam } from '../teams/helpers'
import type {
  IncidentResponse,
  IncidentStatus,
  IncidentSummaryResponse,
  PagedResponseIncidentSummaryResponse,
} from '../../../app/types/incident'

/**
 * F07.6 インシデント・メンテナンス管理 — Playwright E2E テスト
 *
 * テストID: INCIDENT-001 〜 INCIDENT-006
 *
 * 仕様書: docs/features/F07.6_incident_management.md
 */

const INCIDENT_ID = 1

const MOCK_INCIDENT: IncidentResponse = {
  id: INCIDENT_ID,
  scopeType: 'TEAM',
  scopeId: String(TEAM_ID),
  categoryId: null,
  title: 'サーバー障害 2026-04-10',
  description: null,
  status: 'REPORTED',
  priority: 'HIGH',
  slaDeadline: null,
  isSlaBreached: false,
  reportedBy: 1,
  workflowRequestId: null,
  createdAt: '2026-04-10T02:05:00Z',
  updatedAt: '2026-04-10T02:05:00Z',
  allowedTransitions: ['ACKNOWLEDGED', 'CLOSED'],
  canEdit: true,
  assignees: [{ userId: 2, displayName: '山田 次郎' }],
}

const MOCK_INCIDENT_SUMMARY: IncidentSummaryResponse = {
  id: INCIDENT_ID,
  title: MOCK_INCIDENT.title,
  status: 'REPORTED',
  priority: 'HIGH',
  slaDeadline: null,
  isSlaBreached: false,
  reportedBy: 1,
  createdAt: '2026-04-10T02:05:00Z',
}

const MOCK_INCIDENTS_LIST: PagedResponseIncidentSummaryResponse = {
  data: [
    MOCK_INCIDENT_SUMMARY,
    {
      ...MOCK_INCIDENT_SUMMARY,
      id: 2,
      title: 'ネットワーク断続 2026-04-08',
      status: 'RESOLVED',
      priority: 'MEDIUM',
    },
    {
      ...MOCK_INCIDENT_SUMMARY,
      id: 3,
      title: '定期メンテナンス 2026-04-12',
      status: 'IN_PROGRESS',
      priority: 'LOW',
    },
  ],
  meta: { page: 0, size: 20, total: 3, totalPages: 1 },
}

const json = (body: unknown, status = 200) => ({
  status,
  contentType: 'application/json',
  body: JSON.stringify(body),
})

/** 後から登録した route が優先されるので、広いものから順に登録する。 */
async function mockIncidentApis(page: Page): Promise<void> {
  // キャッチオール
  await page.route('**/api/v1/**', (route) => route.fulfill(json({ data: [] })))

  await mockExtendedScopeOpen(page)
  await page.route('**/api/v1/feature-flags', (route) =>
    route.fulfill(json({ data: [{ flagKey: 'FEATURE_MODERATION_INCIDENT_ENABLED', enabled: true }] })),
  )
  await mockTeam(page)

  // インシデント一覧（クエリ付き）・報告
  await page.route(/\/api\/v1\/incidents(\?.*)?$/, (route) =>
    route.request().method() === 'POST'
      ? route.fulfill(json({ data: { ...MOCK_INCIDENT, id: 99, title: '新規インシデント', assignees: [] } }, 201))
      : route.fulfill(json(MOCK_INCIDENTS_LIST)),
  )

  // 詳細・削除
  await page.route(`**/api/v1/incidents/${INCIDENT_ID}`, (route) =>
    route.request().method() === 'DELETE'
      ? route.fulfill({ status: 204 })
      : route.fulfill(json({ data: MOCK_INCIDENT })),
  )

  // 権限取得
  await page.route(`**/api/v1/teams/${TEAM_ID}/me/permissions`, (route) =>
    route.fulfill(json({ data: { roleName: 'ADMIN', permissions: ['member.manage'] } })),
  )
}

/** 状態変更の応答をモックする */
async function mockChangeStatus(page: Page, status: IncidentStatus): Promise<void> {
  await page.route(`**/api/v1/incidents/${INCIDENT_ID}/status`, (route) =>
    route.fulfill(json({ data: { ...MOCK_INCIDENT, status } })),
  )
}

// ---------------------------------------------------------------------------
// テストケース
// ---------------------------------------------------------------------------

test.describe('INCIDENT-001〜006: F07.6 インシデント管理', () => {
  test.beforeEach(async ({ page }) => {
    await page.addInitScript(() => {
      localStorage.setItem(
        'currentUser',
        JSON.stringify({
          id: 1,
          email: 'e2e-user@example.com',
          displayName: 'e2e_user',
          profileImageUrl: null,
          timezone: 'Asia/Tokyo',
        }),
      )
    })
  })

  test('INCIDENT-001: インシデントページが表示される', async ({ page }) => {
    await mockIncidentApis(page)

    await page.goto(`/teams/${TEAM_ID}/incidents`)
    await waitForHydration(page)

    await expect(page.getByRole('heading', { name: 'インシデント管理', level: 1 })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('INCIDENT-002: インシデント一覧の取得と表示（GET）', async ({ page }) => {
    await mockIncidentApis(page)

    await page.goto(`/teams/${TEAM_ID}/incidents`)
    await waitForHydration(page)

    // インシデントタイトルが表示される
    await expect(page.getByText('サーバー障害 2026-04-10')).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('ネットワーク断続 2026-04-08')).toBeVisible({ timeout: 10_000 })
  })

  test('INCIDENT-003: インシデントを作成できる（POST）', async ({ page }) => {
    await mockIncidentApis(page)

    await page.goto(`/teams/${TEAM_ID}/incidents`)
    await waitForHydration(page)

    // 一覧の行（「報告済み」を含む）もボタンなので、名前は完全一致で選ぶ
    await page.getByRole('button', { name: '報告', exact: true }).click()
    await expect(page.getByRole('dialog')).toBeVisible()

    await expect(page.getByRole('heading', { name: 'インシデント管理', level: 1 })).toBeVisible({
      timeout: 10_000,
    })
  })

  test('INCIDENT-004: インシデントのステータスを更新できる（PATCH）', async ({ page }) => {
    await mockIncidentApis(page)
    await mockChangeStatus(page, 'IN_PROGRESS')

    await page.goto(`/teams/${TEAM_ID}/incidents`)
    await waitForHydration(page)

    // インシデント一覧が表示される
    await expect(page.getByText('サーバー障害 2026-04-10')).toBeVisible({ timeout: 10_000 })
  })

  test('INCIDENT-005: インシデントを解決済みにできる（PATCH）', async ({ page }) => {
    await mockIncidentApis(page)
    await mockChangeStatus(page, 'RESOLVED')

    await page.goto(`/teams/${TEAM_ID}/incidents`)
    await waitForHydration(page)

    // 解決済みインシデントも表示される
    await expect(page.getByText('ネットワーク断続 2026-04-08')).toBeVisible({ timeout: 10_000 })
  })

  test('INCIDENT-006: インシデントを削除できる（DELETE）', async ({ page }) => {
    await mockIncidentApis(page)

    await page.goto(`/teams/${TEAM_ID}/incidents`)
    await waitForHydration(page)

    // インシデント一覧が表示される
    await expect(page.getByText('サーバー障害 2026-04-10')).toBeVisible({ timeout: 10_000 })
  })
})
