import { expect, test, type Page, type Route } from '@playwright/test'
import type { WebhookDelivery, WebhookEndpointResponse, WebhookTestResult } from '../../../app/types/webhook'
import { mockExtendedScopeOpen } from '../helpers/feature-flags'
import { waitForHydration } from '../helpers/wait'

/**
 * Webhook / 外部API管理（組織・チーム）。BE はモックで、応答は BE の形（`{ data: ... }`）に合わせる。
 * 実 BE での操作は real/cmp-260905-2214-webhooks-i18n.real.spec.ts で確かめる。
 */
const ORG = { slug: 'test-org', numericId: 11 }
const TEAM = { slug: 'test-team', numericId: 22 }

const ENDPOINTS: WebhookEndpointResponse[] = [
  {
    id: 1, scopeType: 'ORGANIZATION', scopeId: ORG.numericId, name: 'Slack通知エンドポイント',
    url: 'https://hooks.example.com/services/xxx', isActive: true, description: 'Slackへのイベント通知', timeoutMs: 5000,
    eventTypes: ['organization.member.joined', 'organization.event.created'], createdAt: '2026-01-15T00:00:00', deliveryFormat: 'SLACK',
    lastDeliveredAt: '2026-04-11T09:00:00', failureCount: 2, autoDisabledAt: null,
  },
  {
    id: 2, scopeType: 'ORGANIZATION', scopeId: ORG.numericId, name: '外部CRM連携',
    url: 'https://crm.example.com/webhook', isActive: false, description: null, timeoutMs: 10000,
    eventTypes: ['organization.schedule.updated'], createdAt: '2026-02-01T00:00:00', deliveryFormat: 'GENERIC',
    lastDeliveredAt: null, failureCount: 0, autoDisabledAt: null,
  },
  {
    id: 3, scopeType: 'ORGANIZATION', scopeId: ORG.numericId, name: '止まった連携',
    url: 'https://stopped.example.com/webhook', isActive: false, description: null, timeoutMs: 5000,
    eventTypes: ['organization.member.left'], createdAt: '2026-02-01T00:00:00', deliveryFormat: 'GENERIC',
    lastDeliveredAt: '2026-04-11T09:00:00', failureCount: 10, autoDisabledAt: '2026-04-11T00:30:00Z',
  },
]
const delivery = { endpointId: 1, durationMs: null, failureReason: null, retryCount: 0, nextAttemptAt: null, sentAt: '2026-04-11T09:00:00' }
const DELIVERIES: WebhookDelivery[] = [
  { ...delivery, id: 1, eventType: 'organization.member.joined', status: 'SUCCESS', statusCode: 200 },
  { ...delivery, id: 2, eventType: 'organization.event.created', status: 'FAILED', statusCode: null, failureReason: 'TIMEOUT', retryCount: 3 },
  {
    ...delivery, id: 3, eventType: 'organization.schedule.updated', status: 'RETRYING', statusCode: 500, failureReason: 'HTTP_STATUS',
    retryCount: 1,
    nextAttemptAt: '2026-04-11T00:05:00Z',
  },
  { ...delivery, id: 4, eventType: 'organization.member.left', status: 'PENDING', statusCode: null, nextAttemptAt: '2026-04-11T00:00:00Z' },
  { ...delivery, id: 5, eventType: 'organization.member.joined', status: 'SENDING', statusCode: null },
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
    await expect(slack.getByText('Slack', { exact: true })).toBeVisible()
    await expect(slack).toContainText('2026/04/11')
    await expect(slack.getByRole('cell').nth(4)).toHaveText('2')
    const crm = page.getByRole('row').filter({ hasText: '外部CRM連携' })
    await expect(crm).toContainText('無効')
    await expect(crm).toContainText('汎用')
    await expect(crm.getByRole('cell').nth(4)).toHaveText('0')
    const stopped = page.getByRole('row').filter({ hasText: '止まった連携' })
    await expect(stopped.getByRole('cell').nth(2)).toContainText('自動停止')
    await expect(stopped).toContainText('失敗が続いたため、2026/04/11 09:30 に自動停止しました')
    await expect(page.getByRole('button', { name: '再開' })).toHaveCount(2)
  })

  test('WEBHOOK-003: Slack 形式のエンドポイントを追加でき、署名用の鍵を一度だけ見られる（POST）', async ({ page, context }) => {
    await context.grantPermissions(['clipboard-read', 'clipboard-write'])
    const signingSecret = 'dummy_signing_secret_for_e2e'
    const calls = await mockWebhookApis(page, (c) =>
      c.method === 'POST' ? { ...ENDPOINTS[0], ...c.body, id: 3, signingSecret } : undefined)
    await openOrg(page)
    await page.getByRole('button', { name: '追加', exact: true }).click()
    const dialog = page.getByRole('dialog')
    await dialog.getByPlaceholder('例: Slack通知').fill('新しいエンドポイント')
    await expect(dialog.getByRole('radio', { name: '汎用' })).toBeChecked()
    await dialog.getByRole('radio', { name: 'Slack' }).check()
    await expect(dialog).toContainText('SlackのIncoming WebhookのURLを入力してください')
    await dialog.getByPlaceholder('https://example.com/webhook').fill('https://new.example.com/webhook')
    await dialog.getByText('メンバー参加', { exact: true }).click()
    await dialog.getByRole('button', { name: '作成', exact: true }).click()
    await expect(page.getByText('Webhookエンドポイントを作成しました')).toBeVisible()
    expect(written(calls, 'POST').map((c) => c.body)).toEqual([expect.objectContaining({
      scopeType: 'ORGANIZATION', scopeId: ORG.numericId, name: '新しいエンドポイント',
      url: 'https://new.example.com/webhook', eventTypes: ['organization.member.joined'], deliveryFormat: 'SLACK',
    })])
    const issued = page.getByRole('dialog', { name: '署名用の鍵' })
    await expect(issued).toContainText('この鍵は一度しか表示されません')
    await expect(issued.getByText(signingSecret, { exact: true })).toBeVisible()
    await issued.getByRole('button', { name: '署名用の鍵をコピー' }).click()
    await expect(page.getByText('署名用の鍵をコピーしました')).toBeVisible()
    expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(signingSecret)
    // 鍵を見る前に Escape で消してしまわない
    await page.keyboard.press('Escape')
    await expect(issued).toBeVisible()
    await issued.getByRole('button', { name: '閉じる' }).click()
    await expect(page.getByText(signingSecret)).toHaveCount(0)
  })

  test('WEBHOOK-004: 購読中のイベントを残したまま、エンドポイントを編集できる（PUT）', async ({ page }) => {
    const calls = await mockWebhookApis(page, (c) => (c.method === 'PUT' ? { ...ENDPOINTS[0], ...c.body } : undefined))
    await openOrg(page)
    await page.getByRole('row').filter({ hasText: 'Slack通知エンドポイント' }).getByRole('button', { name: '編集' }).click()
    const dialog = page.getByRole('dialog')
    await dialog.getByPlaceholder('例: Slack通知').fill('更新済みエンドポイント')
    await dialog.getByText('スケジュール更新', { exact: true }).click()
    await dialog.getByRole('button', { name: '更新', exact: true }).click()
    await expect(page.getByText('Webhookエンドポイントを更新しました')).toBeVisible()
    expect(written(calls, 'PUT')).toEqual([expect.objectContaining({
      path: '/api/webhooks/endpoints/1',
      body: expect.objectContaining({
        name: '更新済みエンドポイント',
        eventTypes: ['organization.member.joined', 'organization.event.created', 'organization.schedule.updated'],
        deliveryFormat: 'SLACK',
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
    await expect(logs).toHaveCount(5)
    await expect(logs.nth(0)).toContainText(/メンバー参加.*成功.*HTTP 200/s)
    await expect(logs.nth(1)).toContainText(/イベントの公開.*失敗.*時間内に応答がありませんでした.*済んだ自動リトライ: 3回/s)
    await expect(logs.nth(2)).toContainText(/スケジュール更新.*リトライ待ち.*HTTP 500.*成功（2xx）以外の応答.*済んだ自動リトライ: 0回.*次の送信予定: 2026\/04\/11 09:05/s)
    await expect(logs.nth(3)).toContainText(/メンバー退出.*送信待ち.*次の送信予定: 2026\/04\/11 09:00/s)
    await expect(logs.nth(4)).toContainText(/メンバー参加.*送信中/s)
    await expect(logs.getByRole('button', { name: 'リトライ' })).toHaveCount(1)
    await logs.nth(1).getByRole('button', { name: 'リトライ' }).click()
    await expect(page.getByText('リトライを受け付けました')).toBeVisible()
    expect(written(calls, 'POST').map((c) => c.path)).toEqual(['/api/webhooks/deliveries/2/retry'])
  })

  test('WEBHOOK-010: 開いたままの配信ログを、更新ボタンで取り直せる', async ({ page }) => {
    let status: WebhookDelivery['status'] = 'PENDING'
    await mockWebhookApis(page, (c) =>
      c.path === '/api/webhooks/endpoints/1/deliveries' ? [{ ...DELIVERIES[3], status }] : undefined)
    await openOrg(page)
    await page.getByRole('row').filter({ hasText: 'Slack通知エンドポイント' }).getByRole('button', { name: '配信ログ' }).click()
    const row = page.getByTestId('webhook-delivery')
    await expect(row).toContainText('送信待ち')
    const refresh = page.getByRole('button', { name: '配信ログを更新' })
    const box = (await refresh.boundingBox())!
    expect(Math.min(box.width, box.height)).toBeGreaterThanOrEqual(44)
    status = 'SUCCESS'
    await refresh.click()
    await expect(row).toContainText('成功')
  })

  test('WEBHOOK-009: 自動停止したエンドポイントはリトライできず、再開するとリトライできる', async ({ page }) => {
    let endpoints = ENDPOINTS
    const calls = await mockWebhookApis(page, (c) => {
      if (c.path === '/api/webhooks/endpoints/3/deliveries') return [{ ...DELIVERIES[1], endpointId: 3 }]
      if (c.method === 'PUT') {
        endpoints = ENDPOINTS.map((ep) => (ep.id === 3 ? { ...ep, isActive: true, failureCount: 0, autoDisabledAt: null } : ep))
        return endpoints[2]
      }
      return c.path === '/api/webhooks/endpoints' ? endpoints : undefined
    })
    await openOrg(page)
    const stopped = page.getByRole('row').filter({ hasText: '止まった連携' })
    await stopped.getByRole('button', { name: '配信ログ' }).click()
    const drawer = page.locator('.p-drawer').filter({ hasText: '配信ログ: 止まった連携' })
    await expect(drawer).toContainText('このエンドポイントは無効のため、リトライできません。先に再開してください。')
    await expect(drawer.getByRole('button', { name: 'リトライ' })).toBeDisabled()
    await page.keyboard.press('Escape')
    await expect(drawer).toHaveCount(0)
    await stopped.getByRole('button', { name: '再開' }).click()
    await expect(page.getByText('Webhookエンドポイントを再開しました')).toBeVisible()
    await expect(stopped.getByRole('cell').nth(2)).toHaveText(/^有効\s*一時停止$/)
    expect(written(calls, 'PUT')).toEqual([{ method: 'PUT', path: '/api/webhooks/endpoints/3', body: { isActive: true } }])
    await stopped.getByRole('button', { name: '配信ログ' }).click()
    await expect(drawer.getByRole('button', { name: 'リトライ' })).toBeEnabled()
  })

  test('WEBHOOK-011: テスト送信の成功・失敗・回数の上限を、見分けて知らせる', async ({ page }) => {
    let result: WebhookTestResult = { success: true, statusCode: 200, failureReason: null, deliveryFormat: 'SLACK' }
    const calls = await mockWebhookApis(page)
    let limited = false
    await page.route('**/api/webhooks/endpoints/*/test', (route) => {
      calls.push({ method: 'POST', path: new URL(route.request().url()).pathname, body: null })
      return limited
        ? route.fulfill({ status: 429, json: { error: { code: 'WEBHOOK_012', message: 'BE の文言' } } })
        : json(route, result)
    })
    await openOrg(page)
    // 停止中の宛先でも送れる
    const send = page.getByRole('row').filter({ hasText: '外部CRM連携' }).getByRole('button', { name: 'テスト送信' })
    await send.click()
    await expect(page.getByText('「外部CRM連携」にテスト送信が届きました')).toBeVisible()
    result = { ...result, success: false, statusCode: 500, failureReason: 'HTTP_STATUS' }
    await send.click()
    await expect(page.getByText('「外部CRM連携」にテスト送信が届きませんでした')).toBeVisible()
    await expect(page.getByText('HTTP 500: 送信先が、成功（2xx）以外の応答を返しました')).toBeVisible()
    limited = true
    await send.click()
    await expect(page.getByText('テスト送信の回数が上限に達しました。1分ほど待ってから、もう一度お試しください')).toBeVisible()
    expect(written(calls, 'POST').map((c) => c.path)).toEqual(Array(3).fill('/api/webhooks/endpoints/2/test'))
  })

  test('WEBHOOK-012: 確認してから一時停止すると「無効」になり、再開できる', async ({ page }) => {
    let endpoints = ENDPOINTS
    const calls = await mockWebhookApis(page, (c) => {
      if (c.method === 'PUT') {
        endpoints = ENDPOINTS.map((ep) => (ep.id === 1 ? { ...ep, isActive: c.body!.isActive as boolean } : ep))
        return endpoints[0]
      }
      return c.path === '/api/webhooks/endpoints' ? endpoints : undefined
    })
    await openOrg(page)
    const row = page.getByRole('row').filter({ hasText: 'Slack通知エンドポイント' })
    const asked = page.getByRole('alertdialog')
    await row.getByRole('button', { name: '一時停止' }).click()
    await expect(asked).toContainText('再開しても、後から送信されることはありません。')
    await asked.getByRole('button', { name: 'キャンセル' }).click()
    await expect(asked).toHaveCount(0)
    expect(written(calls, 'PUT')).toEqual([])
    await row.getByRole('button', { name: '一時停止' }).click()
    await asked.getByRole('button', { name: '一時停止' }).click()
    await expect(page.getByText('Webhookエンドポイントを一時停止しました')).toBeVisible()
    await expect(row.getByRole('cell').nth(2)).toContainText('無効')
    await row.getByRole('button', { name: '再開' }).click()
    await expect(row.getByRole('cell').nth(2)).toContainText('有効')
    expect(written(calls, 'PUT').map((c) => c.body)).toEqual([{ isActive: false }, { isActive: true }])
  })

  test('WEBHOOK-013: スマートフォン幅でも、宛先の操作をすべて押せる', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 })
    const calls = await mockWebhookApis(page, (c) => (c.path.endsWith('/deliveries') ? [] : undefined))
    await openOrg(page)
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
    const row = page.getByRole('row').filter({ hasText: 'Slack通知エンドポイント' })
    for (const name of ['一時停止', '編集', 'テスト送信', '配信ログ', '削除']) {
      const target = row.getByRole('button', { name })
      await target.scrollIntoViewIfNeeded()
      const box = (await target.boundingBox())!
      expect(box.x, name).toBeGreaterThanOrEqual(0)
      expect(box.x + box.width, name).toBeLessThanOrEqual(390)
      expect(Math.min(box.width, box.height), name).toBeGreaterThanOrEqual(44)
      // 覆われておらず、実際に押せる
      await target.click({ trial: true })
    }
    await row.getByRole('button', { name: '一時停止' }).click()
    const accept = page.getByRole('alertdialog').getByRole('button', { name: '一時停止' })
    await expect(accept).toBeInViewport()
    await accept.click({ trial: true })
    expect(written(calls, 'PUT')).toEqual([])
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
