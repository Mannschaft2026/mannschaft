import { test, expect, type Page, type Route } from '@playwright/test'
import { mockExtendedScopeOpen } from '../helpers/feature-flags'
import { waitForHydration } from '../helpers/wait'

/**
 * 組織の Webhook 画面（API はモック）。応答は BE の DTO と同じ形で返す。
 * 実 BE での確認は real/cmp-260905-2214-webhooks-i18n.real.spec.ts が行う。
 */
const ORG_ID = 1
const PAGE_URL = `/organizations/${ORG_ID}/webhooks`

const MOCK_ENDPOINTS = [
  {
    id: 1,
    scopeType: 'ORGANIZATION',
    scopeId: ORG_ID,
    name: 'Slack通知エンドポイント',
    url: 'https://hooks.example.com/services/xxx',
    isActive: true,
    description: null,
    timeoutMs: 5000,
    eventTypes: ['organization.member.joined', 'organization.event.created'],
    createdAt: '2026-01-15T00:00:00Z',
  },
  {
    id: 2,
    scopeType: 'ORGANIZATION',
    scopeId: ORG_ID,
    name: '外部CRM連携',
    url: 'https://crm.example.com/webhook',
    isActive: true,
    description: null,
    timeoutMs: 10000,
    eventTypes: ['organization.payment.received'],
    createdAt: '2026-02-01T00:00:00Z',
  },
]

const MOCK_DELIVERIES = [
  {
    id: 1,
    endpointId: 1,
    eventType: 'organization.member.joined',
    status: 'SUCCESS',
    statusCode: 200,
    durationMs: null,
    sentAt: '2026-04-10T10:00:00Z',
  },
  {
    id: 2,
    endpointId: 1,
    eventType: 'organization.event.created',
    status: 'FAILED',
    statusCode: 500,
    durationMs: null,
    sentAt: '2026-04-11T09:00:00Z',
  },
]

const ISSUED_KEY = {
  id: 9,
  scopeType: 'ORGANIZATION',
  scopeId: ORG_ID,
  name: '外部システム',
  keyPrefix: 'mft_dumm',
  description: null,
  permissions: ['read:members'],
  expiresAt: null,
  createdAt: '2026-04-12T00:00:00Z',
}

const json = (route: Route, data: unknown, status = 200) =>
  route.fulfill({ status, contentType: 'application/json', body: JSON.stringify({ data }) })

/** 画面が送った作成・更新・削除の要求（url は `/api/` 以降）。 */
type Sent = { method: string; path: string; body: Record<string, unknown> | null }

async function openPage(page: Page, endpoints: unknown[] = MOCK_ENDPOINTS): Promise<Sent[]> {
  const sent: Sent[] = []
  let apiKeys: unknown[] = []
  await page.addInitScript(() => {
    localStorage.setItem('currentUser', JSON.stringify({
      id: 1, email: 'webhook-admin@example.invalid', displayName: '組織管理者', systemRole: 'USER',
      timezone: 'Asia/Tokyo', locale: 'ja',
    }))
    localStorage.setItem('tokenExpiresAt', String(Date.now() + 60 * 60 * 1000))
  })
  // 後から登録した route が優先される。画面の周辺（通知・ヘッダー等）は空で返す
  await page.route('**/api/v1/**', (route) => json(route, []))
  await page.route(`**/api/v1/organizations/${ORG_ID}`, (route) =>
    json(route, { id: String(ORG_ID), numericId: ORG_ID, slug: String(ORG_ID), name: 'テスト組織' }))
  await page.route(`**/api/v1/organizations/${ORG_ID}/me/permissions`, (route) =>
    json(route, { roleName: 'ADMIN', permissions: [], scopeAdmin: true, scopeAdminOrDeputy: true }))
  await page.route('**/api/v1/feature-flags', (route) =>
    json(route, [{ flagKey: 'FEATURE_WEBHOOK_SYNC_ENABLED', enabled: true }]))
  await mockExtendedScopeOpen(page)

  const manage = (list: () => unknown[], created: Record<string, unknown>) => async (route: Route) => {
    const request = route.request()
    if (request.method() === 'GET') {
      return json(route, request.url().includes('/deliveries') ? MOCK_DELIVERIES : list())
    }
    sent.push({ method: request.method(), path: new URL(request.url()).pathname, body: request.postDataJSON() })
    if (request.method() === 'DELETE') return route.fulfill({ status: 204 })
    if (request.url().includes('/api-keys')) apiKeys = [{ ...ISSUED_KEY, isActive: true, lastUsedAt: null }]
    return json(route, created, request.method() === 'POST' ? 201 : 200)
  }
  await page.route('**/api/webhooks/endpoints**', manage(() => endpoints, MOCK_ENDPOINTS[0]!))
  await page.route('**/api/webhooks/endpoints/**', manage(() => endpoints, MOCK_ENDPOINTS[0]!))
  await page.route('**/api/webhooks/incoming**', manage(() => [], {}))
  await page.route('**/api/api-keys**', manage(() => apiKeys, { ...ISSUED_KEY, rawKey: 'mft_dummy-raw-key' }))

  await page.goto(PAGE_URL)
  await waitForHydration(page)
  await expect(page.getByRole('heading', { name: 'Webhook / 外部API管理', exact: true })).toBeVisible({ timeout: 30_000 })
  return sent
}

const row = (page: Page, name: string) => page.getByRole('row').filter({ hasText: name })
const button = (scope: Page | ReturnType<Page['getByRole']>, name: string) => scope.getByRole('button', { name, exact: true })

test.describe('WEBHOOK: Webhook/外部連携API', () => {
  test('WEBHOOK-001: Webhookページが表示される', async ({ page }) => {
    await openPage(page, [])

    for (const name of ['送信Webhook', '受信Webhook', 'APIキー']) {
      await expect(page.getByRole('tab', { name, exact: true })).toBeVisible()
    }
    await expect(page.getByText('エンドポイントがありません')).toBeVisible()
  })

  test('WEBHOOK-002: エンドポイント一覧の取得と表示（GET）', async ({ page }) => {
    await openPage(page)

    await expect(row(page, 'Slack通知エンドポイント')).toContainText('2件')
    await expect(row(page, '外部CRM連携')).toContainText('有効')
  })

  test('WEBHOOK-003: エンドポイントを追加できる（POST）', async ({ page }) => {
    const sent = await openPage(page)

    await button(page, '追加').click()
    const dialog = page.getByRole('dialog')
    await dialog.getByPlaceholder('例: Slack通知').fill('新しいエンドポイント')
    await dialog.getByPlaceholder('https://example.com/webhook').fill('https://new.example.com/webhook')
    await dialog.getByText('メンバー参加', { exact: true }).click()
    await button(dialog, '作成').click()

    await expect(page.getByText('Webhookエンドポイントを作成しました')).toBeVisible()
    expect(sent).toEqual([{
      method: 'POST',
      path: '/api/webhooks/endpoints',
      body: expect.objectContaining({
        scopeType: 'ORGANIZATION',
        scopeId: ORG_ID,
        name: '新しいエンドポイント',
        url: 'https://new.example.com/webhook',
        eventTypes: ['organization.member.joined'],
      }),
    }])
  })

  test('WEBHOOK-004: 購読中のイベントを残したままエンドポイントを編集できる（PUT）', async ({ page }) => {
    const sent = await openPage(page)

    await button(row(page, 'Slack通知エンドポイント'), '編集').click()
    const dialog = page.getByRole('dialog')
    await dialog.getByPlaceholder('例: Slack通知').fill('更新済みエンドポイント')
    await button(dialog, '更新').click()

    await expect(page.getByText('Webhookエンドポイントを更新しました')).toBeVisible()
    expect(sent).toEqual([{
      method: 'PUT',
      path: '/api/webhooks/endpoints/1',
      body: expect.objectContaining({
        name: '更新済みエンドポイント',
        eventTypes: ['organization.member.joined', 'organization.event.created'],
      }),
    }])
  })

  test('WEBHOOK-005: エンドポイントを削除できる（DELETE）', async ({ page }) => {
    const sent = await openPage(page)

    page.once('dialog', (dialog) => dialog.accept())
    await button(row(page, 'Slack通知エンドポイント'), '削除').click()

    await expect(page.getByText('Webhookエンドポイントを削除しました')).toBeVisible()
    expect(sent.map(({ method, path }) => `${method} ${path}`)).toEqual(['DELETE /api/webhooks/endpoints/1'])
  })

  test('WEBHOOK-006: 配信ログが表示される（GET /deliveries）', async ({ page }) => {
    await openPage(page)

    await button(row(page, 'Slack通知エンドポイント'), '配信ログ').click()

    const drawer = page.locator('.p-drawer')
    await expect(drawer).toContainText(/organization\.member\.joined\s*成功\s*HTTP 200/)
    await expect(drawer).toContainText(/organization\.event\.created\s*失敗\s*HTTP 500/)
    await expect(button(drawer, 'リトライ')).toHaveCount(1)
  })

  test('WEBHOOK-007: 発行したAPIキーの値が表示され、一覧に権限と状態が出る（POST）', async ({ page }) => {
    await openPage(page)

    await page.getByRole('tab', { name: 'APIキー', exact: true }).click()
    await button(page, '発行').click()
    const dialog = page.getByRole('dialog')
    await dialog.getByPlaceholder('例: 外部連携システム').fill('外部システム')
    await dialog.getByText('メンバー読み取り', { exact: true }).click()
    await button(dialog, '発行').click()

    const issued = dialog.filter({ hasText: 'APIキーが発行されました' })
    await expect(issued.locator('code')).toHaveText('mft_dummy-raw-key')
    await button(issued, '閉じる').click()
    await expect(row(page, '外部システム')).toContainText(/read:members.*無期限.*未使用.*有効/s)
  })
})
