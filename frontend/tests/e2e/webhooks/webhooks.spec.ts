import { expect, test, type Page, type Route } from '@playwright/test'
import { mockExtendedScopeOpen } from '../helpers/feature-flags'
import { waitForHydration } from '../helpers/wait'

/**
 * Webhook / 外部API管理（組織・チーム）。BE はモックで、応答は BE の形（`{ data: ... }`）に合わせる。
 * 実 BE での操作は real/cmp-260905-2214-webhooks-i18n.real.spec.ts で確かめる。
 */
const ORG = { slug: 'test-org', numericId: 11 }
const TEAM = { slug: 'test-team', numericId: 22 }

const ENDPOINTS = [
  {
    id: 1, scopeType: 'ORGANIZATION', scopeId: ORG.numericId, name: 'Slack通知エンドポイント',
    url: 'https://hooks.example.com/services/xxx', isActive: true, description: 'Slackへのイベント通知', timeoutMs: 5000,
    eventTypes: ['organization.member.joined', 'organization.event.created'], createdAt: '2026-01-15T00:00:00',
    lastDeliveredAt: '2026-04-11T09:00:00', failureCount: 2,
  },
  {
    id: 2, scopeType: 'ORGANIZATION', scopeId: ORG.numericId, name: '外部CRM連携',
    url: 'https://crm.example.com/webhook', isActive: false, description: null, timeoutMs: 10000,
    eventTypes: ['organization.payment.received'], createdAt: '2026-02-01T00:00:00',
    lastDeliveredAt: null, failureCount: 0,
  },
]
const delivery = { endpointId: 1, durationMs: null, sentAt: '2026-04-11T09:00:00' }
const DELIVERIES = [
  { ...delivery, id: 1, eventType: 'organization.member.joined', status: 'SUCCESS', statusCode: 200 },
  { ...delivery, id: 2, eventType: 'organization.event.created', status: 'FAILED', statusCode: null },
  { ...delivery, id: 3, eventType: 'organization.payment.received', status: 'RETRYING', statusCode: null },
]

const json = (route: Route, data: unknown, status = 200) =>
  route.fulfill({ status, contentType: 'application/json', body: JSON.stringify({ data }) })

type Call = { method: string; path: string; body: Record<string, unknown> | null }
type Reply = (call: Call) => unknown

/** Webhook 系の API を返し、呼ばれた内容を残す。reply が undefined を返したら既定の一覧を返す。 */
async function mockWebhookApis(page: Page, reply: Reply = () => undefined): Promise<Call[]> {
  const calls: Call[] = []
  await page.route(/\/api\/(webhooks|api-keys)([/?]|$)/, async (route) => {
    const request = route.request()
    const call: Call = {
      method: request.method(), path: new URL(request.url()).pathname, body: request.postDataJSON() as Call['body'],
    }
    calls.push(call)
    const data = reply(call)
    if (data !== undefined) return json(route, data, call.method === 'POST' ? 201 : 200)
    if (call.method === 'DELETE') return route.fulfill({ status: 204 })
    return json(route, call.method === 'GET' && call.path === '/api/webhooks/endpoints' ? ENDPOINTS : [])
  })
  return calls
}
const written = (calls: Call[], method: string) => calls.filter((c) => c.method === method)

async function mockScope(page: Page, kind: 'organizations' | 'teams', roleName: string | null) {
  const scope = kind === 'teams' ? TEAM : ORG
  await page.route(`**/api/v1/${kind}/${scope.slug}`, (route) =>
    json(route, { id: scope.slug, slug: scope.slug, numericId: scope.numericId, basicInfo: { name: 'テスト' } }))
  await page.route(`**/api/v1/${kind}/${scope.slug}/me/permissions`, (route) => json(route, { roleName, permissions: [] }))
}

async function open(page: Page, path: string) {
  await page.goto(path)
  await waitForHydration(page)
}
const openOrg = async (page: Page) => {
  await open(page, `/organizations/${ORG.slug}/webhooks`)
  await expect(page.getByText('Slack通知エンドポイント')).toBeVisible({ timeout: 30_000 })
}

test.describe('WEBHOOK: Webhook/外部連携API', () => {
  test.beforeEach(async ({ page }) => {
    await page.addInitScript(() => {
      localStorage.setItem('currentUser', JSON.stringify({ id: 1, email: 'e2e-user@example.com', displayName: 'e2e_user' }))
      localStorage.setItem('tokenExpiresAt', String(Date.now() + 3_600_000))
    })
    await page.route('**/api/v1/**', (route) => json(route, []))
    // 画面は公開フラグの後ろにある（constants/featureGates.ts）。閉じているとダッシュボードへ戻される
    await page.route('**/api/v1/feature-flags', (route) =>
      json(route, [{ flagKey: 'FEATURE_WEBHOOK_SYNC_ENABLED', enabled: true }]))
    await mockExtendedScopeOpen(page)
    await mockScope(page, 'organizations', 'ADMIN')
  })

  test('WEBHOOK-001: Webhookページが表示される', async ({ page }) => {
    await mockWebhookApis(page)
    await open(page, `/organizations/${ORG.slug}/webhooks`)
    await expect(page.getByRole('heading', { name: 'Webhook / 外部API管理', exact: true })).toBeVisible({ timeout: 30_000 })
    await expect(page.getByRole('tab')).toHaveText(['送信Webhook', '受信Webhook', 'APIキー'])
  })

  test('WEBHOOK-002: エンドポイント一覧の取得と表示（GET）', async ({ page }) => {
    await mockWebhookApis(page)
    await openOrg(page)
    const slack = page.getByRole('row').filter({ hasText: 'Slack通知エンドポイント' })
    await expect(slack).toContainText('2件')
    await expect(slack).toContainText('有効')
    await expect(slack).toContainText('2026/04/11')
    await expect(slack.getByRole('cell').nth(4)).toHaveText('2')
    const crm = page.getByRole('row').filter({ hasText: '外部CRM連携' })
    await expect(crm).toContainText('無効')
    await expect(crm.getByRole('cell').nth(4)).toHaveText('0')
  })

  test('WEBHOOK-003: エンドポイントを追加できる（POST）', async ({ page }) => {
    const calls = await mockWebhookApis(page, (c) =>
      c.method === 'POST' ? { ...ENDPOINTS[0], ...c.body, id: 3, signingSecret: 'dummy' } : undefined)
    await openOrg(page)
    await page.getByRole('button', { name: '追加', exact: true }).click()
    const dialog = page.getByRole('dialog')
    await dialog.getByPlaceholder('例: Slack通知').fill('新しいエンドポイント')
    await dialog.getByPlaceholder('https://example.com/webhook').fill('https://new.example.com/webhook')
    await dialog.getByText('メンバー参加', { exact: true }).click()
    await dialog.getByRole('button', { name: '作成', exact: true }).click()
    await expect(page.getByText('Webhookエンドポイントを作成しました')).toBeVisible()
    expect(written(calls, 'POST').map((c) => c.body)).toEqual([expect.objectContaining({
      scopeType: 'ORGANIZATION', scopeId: ORG.numericId, name: '新しいエンドポイント',
      url: 'https://new.example.com/webhook', eventTypes: ['organization.member.joined'],
    })])
  })

  test('WEBHOOK-004: 購読中のイベントを残したまま、エンドポイントを編集できる（PUT）', async ({ page }) => {
    const calls = await mockWebhookApis(page, (c) => (c.method === 'PUT' ? { ...ENDPOINTS[0], ...c.body } : undefined))
    await openOrg(page)
    await page.getByRole('row').filter({ hasText: 'Slack通知エンドポイント' }).getByRole('button', { name: '編集' }).click()
    const dialog = page.getByRole('dialog')
    await dialog.getByPlaceholder('例: Slack通知').fill('更新済みエンドポイント')
    await dialog.getByText('投稿公開', { exact: true }).click()
    await dialog.getByRole('button', { name: '更新', exact: true }).click()
    await expect(page.getByText('Webhookエンドポイントを更新しました')).toBeVisible()
    expect(written(calls, 'PUT')).toEqual([expect.objectContaining({
      path: '/api/webhooks/endpoints/1',
      body: expect.objectContaining({
        name: '更新済みエンドポイント',
        eventTypes: ['organization.member.joined', 'organization.event.created', 'organization.post.published'],
      }),
    })])
  })

  test('WEBHOOK-005: エンドポイントを削除できる（DELETE）', async ({ page }) => {
    const calls = await mockWebhookApis(page)
    page.on('dialog', (d) => void d.accept())
    await openOrg(page)
    await page.getByRole('row').filter({ hasText: 'Slack通知エンドポイント' }).getByRole('button', { name: '削除' }).click()
    await expect(page.getByText('Webhookエンドポイントを削除しました')).toBeVisible()
    expect(written(calls, 'DELETE').map((c) => c.path)).toEqual(['/api/webhooks/endpoints/1'])
  })

  test('WEBHOOK-006: 配信ログが表示され、失敗だけを再送できる（GET /deliveries）', async ({ page }) => {
    const calls = await mockWebhookApis(page, (c) => {
      if (c.path === '/api/webhooks/endpoints/1/deliveries') return DELIVERIES
      return c.method === 'POST' ? null : undefined
    })
    await openOrg(page)
    await page.getByRole('row').filter({ hasText: 'Slack通知エンドポイント' }).getByRole('button', { name: '配信ログ' }).click()
    const logs = page.getByTestId('webhook-delivery')
    await expect(logs).toHaveCount(3)
    await expect(logs.nth(0)).toContainText(/メンバー参加.*成功.*HTTP 200/s)
    await expect(logs.nth(1)).toContainText(/イベント作成.*失敗.*応答なし/s)
    await expect(logs.nth(2)).toContainText(/支払い受取.*送信中/s)
    await expect(logs.getByRole('button', { name: 'リトライ' })).toHaveCount(1)
    await logs.nth(1).getByRole('button', { name: 'リトライ' }).click()
    await expect(page.getByText('配信をリトライしました')).toBeVisible()
    expect(written(calls, 'POST').map((c) => c.path)).toEqual(['/api/webhooks/deliveries/2/retry'])
  })

  test('WEBHOOK-007: チームの管理者が API キーを発行し、値を一度だけ見られる', async ({ page }) => {
    const rawKey = 'mft_dummy_value_for_e2e'
    const keys: unknown[] = []
    await mockScope(page, 'teams', 'ADMIN')
    const calls = await mockWebhookApis(page, (c) => {
      if (c.path !== '/api/api-keys') return []
      if (c.method === 'GET') return keys
      const key = {
        ...c.body, id: 5, keyPrefix: 'mft_dumm', isActive: true, lastUsedAt: null, expiresAt: null,
        createdAt: '2026-04-11T09:00:00',
      }
      keys.push(key)
      return { ...key, rawKey }
    })
    await open(page, `/teams/${TEAM.slug}/webhooks`)
    await page.getByRole('tab', { name: 'APIキー' }).click({ timeout: 30_000 })
    await page.getByRole('button', { name: '発行', exact: true }).click()
    const dialog = page.getByRole('dialog', { name: 'APIキー発行' })
    await expect(dialog.getByRole('radio', { name: '読み取り専用' })).toBeChecked()
    await dialog.getByRole('radio', { name: '読み書き' }).check()
    await dialog.getByPlaceholder('例: 外部連携システム').fill('連携キー')
    await dialog.getByRole('button', { name: '発行', exact: true }).click()
    const issued = page.getByRole('dialog', { name: 'APIキーが発行されました' })
    await expect(issued.getByText(rawKey, { exact: true })).toBeVisible()
    await issued.getByRole('button', { name: '閉じる' }).click()
    await expect(page.getByText(rawKey)).toHaveCount(0)
    const row = page.getByRole('row').filter({ hasText: '連携キー' })
    for (const shown of ['mft_dumm', '読み書き', '未使用', '有効']) await expect(row).toContainText(shown)
    expect(written(calls, 'POST').map((c) => c.body)).toEqual([expect.objectContaining({
      scopeType: 'TEAM', scopeId: TEAM.numericId, scopePermission: 'READ_WRITE',
    })])
  })

  for (const kind of ['teams', 'organizations'] as const) {
    test(`WEBHOOK-008: ADMIN 以外は「見つかりません」になり、Webhook の API を呼ばない（${kind}）`, async ({ page }) => {
      const calls = await mockWebhookApis(page)
      for (const roleName of ['MEMBER', 'DEPUTY_ADMIN', null]) {
        await mockScope(page, kind, roleName)
        await open(page, `/${kind}/${kind === 'teams' ? TEAM.slug : ORG.slug}/webhooks`)
        await expect(page.getByTestId('scope-not-found')).toBeVisible({ timeout: 30_000 })
        await expect(page.getByRole('tab', { name: '送信Webhook' })).toHaveCount(0)
      }
      expect(calls).toEqual([])
    })
  }
})
