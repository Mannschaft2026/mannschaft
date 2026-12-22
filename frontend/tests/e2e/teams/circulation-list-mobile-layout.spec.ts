import { expect, test, type Locator, type Page } from '@playwright/test'

/**
 * CMP-261206-0223: 回覧板一覧（CirculationList）がスマホ幅（390/360px）で崩れない。
 * 通信は全て page.route でモックし、実ブラウザの DOM 寸法で検査する。
 * 修正前の症状: 題名 h3 の幅 0 / メタ情報が 1 字ずつ縦積み / 状態バッジが 2 行に折れる。
 */
const user = { id: 1, email: 'circulation-layout@example.invalid', fullName: '表示試験', systemRole: 'USER', timezone: 'Asia/Tokyo', locale: 'ja' }
const scope = { id: '1', slug: '1', numericId: 1, name: '回覧表示試験', visibility: 'PUBLIC', role: 'ADMIN', template: 'SPORTS', memberCount: 5, version: 1 }
const meta = { page: 0, size: 20, total: 4, totalPages: 1 }
const ago = (min: number) => new Date(Date.now() - min * 60_000).toISOString()
const base = { scopeType: 'TEAM', scopeId: 1, body: null, createdBy: 1, dueDate: null, stampDisplayStyle: 'CIRCLE', totalRecipientCount: 1, stampedCount: 0, updatedAt: ago(1) }
const circulations = [
  { ...base, id: 11, title: '下書きの回覧板サンプルです', status: 'DRAFT', createdByName: '佐藤花子', createdAt: ago(40) },
  { ...base, id: 12, title: 'CMP225 長い題名の回覧中の回覧板サンプル（スマホ幅で折り返し確認用）', status: 'ACTIVE', createdByName: '佐藤花子', createdAt: ago(60 * 5), dueDate: '2026-12-31' },
  { ...base, id: 13, title: '完了した回覧板', status: 'COMPLETED', createdByName: '佐藤花子', createdAt: ago(60 * 30), stampedCount: 1 },
  { ...base, id: 14, title: '取り消した回覧板', status: 'CANCELLED', createdByName: '佐藤花子', createdAt: ago(60 * 80) },
]
const statusLabel: Record<string, string> = { DRAFT: '下書き', ACTIVE: '回覧中', COMPLETED: '完了', CANCELLED: 'キャンセル' }

test.use({ storageState: { cookies: [], origins: [] }, serviceWorkers: 'block' })
test.setTimeout(120_000)

async function open(page: Page, width: number) {
  await page.setViewportSize({ width, height: 844 })
  await page.addInitScript((u) => {
    localStorage.setItem('currentUser', JSON.stringify(u))
    localStorage.setItem('currentScope', JSON.stringify({ type: 'team', id: '1', name: '回覧表示試験' }))
    localStorage.setItem('tokenExpiresAt', String(Date.now() + 600_000))
  }, user)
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
    if (pathname === '/api/v1/teams/1/circulations') return send({ data: circulations, meta })
    if (pathname === '/api/v1/teams/1') return send({ data: scope })
    if (pathname.endsWith('/me/permissions')) return send({ data: { roleName: 'ADMIN', scopeAdmin: true, permissions: [] } })
    if (pathname.endsWith('/me')) return send({ data: user })
    if (/\/(?:my\/(?:teams|organizations)|(?:teams|organizations)\/my)$/.test(pathname)) return send({ data: [scope] })
    if (pathname.includes('/appearance')) return send({ data: { locale: 'ja', timezone: 'Asia/Tokyo', mode: 'LIGHT' } })
    return send({ data: [], meta })
  })
  await page.goto('/teams/1/circulation', { waitUntil: 'domcontentloaded' })
  await expect(page.getByTestId('circulation-cancel-11')).toBeVisible({ timeout: 60_000 })
  await page.evaluate(() => document.fonts.ready)
  // 目視確認用（任意）。CMP0223_SHOT_PREFIX=<出力パス接頭辞> を付けたときだけ撮る。
  const shotPrefix = process.env.CMP0223_SHOT_PREFIX
  if (shotPrefix) await page.screenshot({ path: `${shotPrefix}-${width}.png`, fullPage: true })
}

/** 要素内テキストの行数（getClientRects の top の種類数）。 */
async function lineCount(node: Locator): Promise<number> {
  return node.evaluate((el) => {
    const range = document.createRange()
    range.selectNodeContents(el)
    return new Set(Array.from(range.getClientRects(), r => Math.round(r.top))).size
  })
}

for (const width of [390, 360]) {
  test(`回覧板一覧 ${width}px: 題名・メタ・バッジ・操作が崩れない`, async ({ page }) => {
    await open(page, width)
    for (const item of circulations) {
      const row = page.getByTestId(`circulation-item-${item.id}`)
      const h3 = row.locator('h3')
      const box = await h3.boundingBox()
      expect(box?.width ?? 0, `${item.title}: 題名 h3 の幅`).toBeGreaterThan(120)
      // line-clamp で隠れた行も Range には残るため、表示高さ（text-sm=20px 行 x 2）で 2 行までを見る
      expect(box?.height ?? 0, `${item.title}: 題名は 2 行まで`).toBeLessThanOrEqual(41)
      const label = statusLabel[item.status]
      if (!label) throw new Error(`状態ラベルが未定義です: ${item.status}`)
      const badge = row.getByText(label, { exact: true }).first()
      expect(await lineCount(badge), `${item.title}: 状態バッジは 1 行`).toBe(1)
      for (const span of await row.locator('[data-testid="circulation-meta"] > span').all()) {
        // 期限はアイコン付きで Range の top が揺れるため、高さ（text-xs 1 行分）で見る
        expect((await span.boundingBox())?.height ?? 0, `${item.title}: メタ情報は各 1 行`).toBeLessThanOrEqual(24)
      }
      // 押印数は「0/1 押印済み」が 1 行に収まる（高さ 1 行分。字体の違うインライン要素なので行数ではなく高さで見る）
      const stampBox = await row.getByTestId('circulation-stamp').boundingBox()
      expect(stampBox?.height ?? 0, `${item.title}: 押印数は 1 行分の高さ`).toBeLessThanOrEqual(24)
      for (const testid of [`circulation-cancel-${item.id}`, `circulation-delete-${item.id}`]) {
        const button = page.getByTestId(testid)
        if (await button.count() === 0) continue
        const b = await button.boundingBox()
        expect(b?.height ?? 0, `${testid}: タップ領域の高さ`).toBeGreaterThanOrEqual(44)
        expect(await lineCount(button.locator('.p-button-label')), `${testid}: ラベル 1 行`).toBe(1)
      }
    }
    const documentWidth = await page.evaluate(() => document.documentElement.scrollWidth)
    expect(documentWidth, 'ページ全体に横スクロールが発生しない').toBeLessThanOrEqual(width)
  })
}

test('回覧板一覧 1280px: 右側の押印数と操作が横並びのまま', async ({ page }) => {
  await open(page, 1280)
  const row = page.getByTestId('circulation-item-11')
  const h3 = await row.locator('h3').boundingBox()
  const stamp = await row.getByTestId('circulation-stamp').boundingBox()
  const cancel = await page.getByTestId('circulation-cancel-11').boundingBox()
  expect(h3 && stamp && cancel).toBeTruthy()
  // 押印数・操作は題名と同じ行帯（縦方向の重なり）にある
  expect(stamp!.y).toBeLessThan(h3!.y + h3!.height + 20)
  expect(cancel!.y).toBeLessThan(h3!.y + h3!.height + 20)
  expect(stamp!.x).toBeGreaterThan(h3!.x + 200)
})
