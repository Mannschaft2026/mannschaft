import { expect, test } from '@playwright/test'

const locale = 'ja'
const user = { id: 1, email: 'event-layout@example.invalid', fullName: '表示試験', systemRole: 'USER', timezone: 'Asia/Tokyo', locale }
const scope = { id: '1', slug: '1', numericId: 1, name: 'イベント表示試験', visibility: 'PUBLIC', role: 'ADMIN', template: 'SPORTS', memberCount: 5, version: 1 }
const scenarios = [
  { path: '/teams/1/events', width: 390 },
  { path: '/organizations/1/events', width: 390 },
  { path: '/teams/1/events', width: 1280 },
] as const
const examples = [
  { title: '日曜の合同ミーティングと新規メンバー説明会', visibility: 'MEMBERS_ONLY', label: 'メンバーのみ' },
  { title: '夏のイベント参加案内', visibility: 'SUPPORTERS_AND_ABOVE', label: 'サポーター以上' },
  { title: '秋のイベント参加案内', visibility: 'PUBLIC', label: 'パブリック（外部公開）' },
] as const
const meta = { page: 0, size: 20, total: 0, totalPages: 0 }

test.use({ storageState: { cookies: [], origins: [] }, serviceWorkers: 'block' })
test.setTimeout(90_000)

for (const { path, width } of scenarios) {
  test(`イベント一覧 ${path} ${width}px で公開範囲が画面幅に合う`, async ({ page }) => {
    await page.setViewportSize({ width, height: 844 })
    await page.addInitScript(({ user: signedInUser, scopeType }) => {
      localStorage.setItem('currentUser', JSON.stringify(signedInUser))
      localStorage.setItem('currentScope', JSON.stringify({ type: scopeType, id: '1', name: 'イベント表示試験' }))
      localStorage.setItem('tokenExpiresAt', String(Date.now() + 600_000))
    }, { user, scopeType: path.startsWith('/teams') ? 'team' : 'organization' })

    await page.route('**/api/v1/**', async (route) => {
      const request = route.request()
      const pathname = new URL(request.url()).pathname
      const origin = request.headers().origin
      const headers: Record<string, string> = origin ? {
        'access-control-allow-origin': origin,
        'access-control-allow-credentials': 'true',
        'access-control-allow-headers': request.headers()['access-control-request-headers'] ?? 'content-type',
      } : {}
      const send = (json: unknown) => route.fulfill({ json, headers })
      if (request.method() === 'OPTIONS') return route.fulfill({ status: 204, headers })
      if (pathname === `/api/v1${path}`) {
        const data = examples.map(({ title, visibility }, index) => ({
          id: index + 1, subtitle: title, status: 'PUBLISHED', visibility,
          registrationCount: 3, maxCapacity: 12,
          registrationStartsAt: '2026-10-15T00:00:00Z', createdAt: '2026-10-12T00:00:00Z',
        }))
        return send({ data, meta: { ...meta, total: data.length, totalPages: 1 } })
      }
      if (pathname === '/api/v1/teams/1' || pathname === '/api/v1/organizations/1') return send({ data: scope })
      if (pathname.endsWith('/me/permissions')) return send({ data: { roleName: 'ADMIN', scopeAdmin: true, permissions: [] } })
      if (pathname.endsWith('/me')) return send({ data: user })
      if (/\/(?:my\/(?:teams|organizations)|(?:teams|organizations)\/my)$/.test(pathname)) return send({ data: [scope] })
      if (pathname.includes('/appearance')) return send({ data: { locale, timezone: 'Asia/Tokyo', mode: 'LIGHT' } })
      return send({ data: [], meta })
    })

    await Promise.all([
      page.waitForResponse(response => new URL(response.url()).pathname === `/api/v1${path}`
        && response.request().method() === 'GET' && response.ok(), { timeout: 60_000 }),
      page.goto(path, { waitUntil: 'domcontentloaded' }),
    ])
    const header = page.getByRole('columnheader', { name: '公開範囲', exact: true })
    await expect(header).toBeVisible({ timeout: 20_000 })
    for (const [index, { title, label }] of examples.entries()) {
      const link = page.getByRole('link', { name: title, exact: true })
      await expect(link).toHaveAttribute('href', `${path}/${index + 1}`)
      const row = page.getByRole('row').filter({ has: link })
      const labelNode = row.getByText(label, { exact: true })
      await expect(labelNode).toBeVisible()
      if (width >= 768) {
        await expect(labelNode).toHaveCSS('white-space', 'normal')
        continue
      }
      const lines = await labelNode.evaluate(async node => {
        await document.fonts.ready
        const text = Array.from(node.childNodes).find(child => child.nodeType === Node.TEXT_NODE && child.textContent?.trim())
        if (!text) throw new Error('公開範囲のラベル本文がありません')
        const range = document.createRange()
        range.selectNodeContents(text)
        return new Set(Array.from(range.getClientRects(), rect => Math.round(rect.top))).size
      })
      expect.soft(lines, `公開範囲「${label}」の行数`).toBe(1)
    }
    await expect(page.getByRole('columnheader', { name: '作成日', exact: true })).toBeAttached()
    const documentWidth = await page.evaluate(() => document.documentElement.scrollWidth)
    expect(documentWidth, 'ページ全体に横スクロールが発生しない').toBeLessThanOrEqual(width)
  })
}
