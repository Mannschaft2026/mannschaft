import { expect, request as pwRequest, test, type APIRequestContext, type BrowserContext } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

// 専用隔離DB以外では実行しない。外部配信・予約・課金APIは呼ばない。
const enabled = process.env.CMP_0121_ISOLATED_DB === '1'
const closed = process.env.CMP_0121_SCOPE_CLOSED === '1'
const featureOff = process.env.CMP_0121_FEATURE_OFF === '1'
const API = process.env.API_BASE_URL ?? 'http://localhost:8080'
const tag = `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`
const accounts = { admin: 'e2e-user@test.mannschaft.local', deputy: 'e2e-dummy-6@test.mannschaft.local', member: 'e2e-dummy-7@test.mannschaft.local', outsider: 'e2e-outsider@test.mannschaft.local', operator: 'e2e-operator@test.mannschaft.local' } as const
type Actor = keyof typeof accounts
type Scope = { kind: 'teams' | 'organizations'; slug: string; numericId: number }
const clients: Partial<Record<Actor, APIRequestContext>> = {}
const ids: Partial<Record<Actor, number>> = {}
const scopes: Scope[] = []
const drafts: { scope: Scope; id: number }[] = []
const invitations: { scope: Scope; id: number }[] = []
const contexts = new Set<BrowserContext>()
let cleaned = false
function api(actor: Actor): APIRequestContext { const value = clients[actor]; if (!value) throw new Error(`missing ${actor}`); return value }
function password(): string { const value = process.env.TEST_USER_PASSWORD; if (!value) throw new Error('TEST_USER_PASSWORD 未設定'); return value }
function base(scope: Scope): string { return `/api/v1/${scope.kind}/${scope.numericId}/promotions` }
async function signIn(actor: Actor) {
  const auth = await pwRequest.newContext({ baseURL: API })
  try {
    const login = await auth.post('/api/v1/auth/login', { data: { email: accounts[actor], password: password() } })
    expect(login.status()).toBe(200)
    const token = (await login.json()).data.accessToken as string
    clients[actor] = await pwRequest.newContext({ baseURL: API, extraHTTPHeaders: { Authorization: `Bearer ${token}` } })
    const me = await api(actor).get('/api/v1/users/me')
    expect(me.status()).toBe(200)
    const value = (await me.json()).data as { id: number; email: string; systemRole: string | null }
    expect(value.email).toBe(accounts[actor])
    expect(value.systemRole === 'SYSTEM_ADMIN').toBe(actor === 'operator')
    ids[actor] = value.id
  } finally { await auth.dispose() }
}
async function makeScope(kind: Scope['kind']): Promise<Scope> {
  const slug = `cmp0121-${kind === 'teams' ? 't' : 'o'}-${tag}`
  const data = kind === 'teams' ? { name: `CMP0121 ${tag}`, slug, visibility: 'MEMBERS_AND_ABOVE' } : { name: `CMP0121 ${tag}`, slug, orgType: 'OTHER', visibility: 'PRIVATE' }
  const response = await api('admin').post(`/api/v1/${kind}`, { data })
  expect(response.status()).toBe(201)
  const result = (await response.json()).data as { slug: string; numericId: number }
  expect(result.slug).toBe(slug)
  const scope = { kind, ...result }
  scopes.push(scope)
  for (const actor of ['deputy', 'member'] as const) {
    const invitation = await api('admin').post(`/api/v1/${kind}/${slug}/invite-tokens`, { data: { roleId: 4, expiresIn: '1d', maxUses: 1 } })
    expect(invitation.status()).toBe(201)
    const value = (await invitation.json()).data as { id: number; token: string }
    invitations.push({ scope, id: value.id })
    expect((await api(actor).post(`/api/v1/invite/${value.token}/join`)).status()).toBe(200)
    if (actor === 'deputy') expect((await api('admin').patch(`/api/v1/${kind}/${slug}/members/${ids.deputy}/role`, { data: { roleId: 3 } })).status()).toBe(200)
  }
  return scope
}
async function addDraft(scope: Scope, title: string): Promise<number> {
  const response = await api('admin').post(base(scope), { data: { title, body: null, expiresAt: null } })
  expect(response.status()).toBe(201)
  const value = (await response.json()).data as { id: number; status: string; title: string }
  expect(value.status).toBe('DRAFT')
  expect(value.title).toBe(title)
  drafts.push({ scope, id: value.id })
  return value.id
}
async function cleanup(): Promise<string[]> {
  if (cleaned) return []
  cleaned = true
  const errors: string[] = []
  if (clients.admin) {
    for (const item of drafts) try { expect([204, 404]).toContain((await api('admin').delete(`${base(item.scope)}/${item.id}`)).status()) } catch { errors.push(`draft:${item.id}`) }
    for (const item of invitations) try { expect([204, 404]).toContain((await api('admin').delete(`/api/v1/${item.scope.kind}/${item.scope.slug}/invite-tokens/${item.id}`)).status()) } catch { errors.push(`invite:${item.id}`) }
    if (!errors.length) for (const scope of scopes) try {
      const detail = await api('admin').get(`/api/v1/${scope.kind}/${scope.slug}`)
      expect(detail.status()).toBe(200)
      expect((await detail.json()).data.numericId).toBe(scope.numericId)
      expect((await api('admin').delete(`/api/v1/${scope.kind}/${scope.slug}`)).status()).toBe(204)
    } catch { errors.push(`scope:${scope.slug}`) }
  }
  for (const [name, client] of Object.entries(clients)) try { await client.dispose() } catch { errors.push(`client:${name}`) }
  return errors
}
test.skip(!enabled, 'CMP_0121_ISOLATED_DB=1 の専用 DB が必要')
test.use({ storageState: { cookies: [], origins: [] }, trace: 'off', video: 'off', screenshot: 'off' })
test.describe.configure({ mode: 'serial' })
test.setTimeout(240_000)
test.beforeAll(async ({ request }) => {
  test.setTimeout(240_000)
  const flagsResponse = await request.get(`${API}/api/v1/public/feature-flags`)
  expect(flagsResponse.status()).toBe(200)
  const flags = (await flagsResponse.json()).data as { flagKey: string; enabled: boolean }[]
  expect(flags.find(f => f.flagKey === 'FEATURE_EXTENDED_SCOPE_ENABLED')?.enabled).toBe(!closed)
  if (closed) return
  if (featureOff) {
    await signIn('operator')
    const response = await api('operator').get('/api/v1/system-admin/feature-flags')
    expect(response.status()).toBe(200)
    const all = (await response.json()).data as { flagKey: string; isEnabled: boolean }[]
    expect(all.find(f => f.flagKey === 'FEATURE_PROMOTION_ENABLED')?.isEnabled).toBe(false)
    return
  }
  try {
    for (const actor of Object.keys(accounts) as Actor[]) await signIn(actor)
    const adminFlags = await api('operator').get('/api/v1/system-admin/feature-flags')
    expect(adminFlags.status()).toBe(200)
    const allFlags = (await adminFlags.json()).data as { flagKey: string; isEnabled: boolean }[]
    expect(allFlags.find(f => f.flagKey === 'FEATURE_PROMOTION_ENABLED')?.isEnabled).toBe(true)
    await makeScope('teams')
    await makeScope('organizations')
  } catch (error) { const failures = await cleanup(); throw new AggregateError([error, ...failures.map(f => new Error(f))], 'fixture 準備失敗') }
})
test.afterAll(async () => { expect(await cleanup(), '所有 fixture の後始末').toEqual([]) })
test.afterEach(async () => { for (const context of contexts) await context.close(); contexts.clear() })

test('閉鎖時は旧管理画面が 404 で販促 API を呼ばない', async ({ page }) => {
  test.skip(!closed, '閉鎖環境で検証')
  const calls: string[] = []
  page.on('request', r => { if (/\/api\/v1\/.*\/promotions/.test(new URL(r.url()).pathname)) calls.push(r.method()) })
  const response = await page.goto('/admin/promotions?scopeType=team&scopeId=1', { waitUntil: 'domcontentloaded' })
  expect(response?.status()).toBe(404)
  await expect(page.getByTestId('error-page-feature-disabled')).toHaveCount(1)
  expect(calls).toEqual([])
})

test('販促フラグ閉鎖時は管理画面に入らず販促 API を呼ばない', async ({ browser, baseURL }) => {
  test.skip(!featureOff, '販促フラグ閉鎖環境で検証')
  const context = await browser.newContext({ baseURL, locale: 'ja-JP' })
  contexts.add(context)
  const page = await context.newPage()
  const calls: string[] = []
  page.on('request', r => { if (/\/api\/v1\/.*\/promotions/.test(new URL(r.url()).pathname)) calls.push(r.method()) })
  await loginViaApi(page, { email: accounts.admin, password: password() }, { apiBaseUrl: API, deferNavigation: true })
  await page.goto('/admin/promotions?scopeType=team&scopeId=1', { waitUntil: 'domcontentloaded' })
  await expect(page).toHaveURL(/\/dashboard(?:\?|$)/, { timeout: 60_000 })
  await expect(page.getByTestId('promotion-create')).toHaveCount(0)
  expect(calls).toEqual([])
})

test('管理者の画面: 空一覧から DRAFT を作成し reload 後も確認する', async ({ browser, baseURL }) => {
  test.skip(closed || featureOff, '両フラグ開放環境で検証')
  const scope = scopes[0]!
  const context = await browser.newContext({ baseURL, locale: 'ja-JP' })
  contexts.add(context)
  const page = await context.newPage()
  await loginViaApi(page, { email: accounts.admin, password: password() }, { apiBaseUrl: API, deferNavigation: true })
  await page.goto(`/admin/promotions?scopeType=team&scopeId=${scope.numericId}`, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await expect(page.getByText('プロモーションがありません')).toBeVisible({ timeout: 60_000 })
  await page.getByTestId('promotion-create').click()
  const dialog = page.getByRole('dialog', { name: '新規作成' })
  await expect(dialog).toBeVisible()
  const title = `画面 DRAFT ${tag}`
  await dialog.getByLabel(/タイトル/).fill(title)
  const created = page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === base(scope))
  await dialog.getByRole('button', { name: '新規作成', exact: true }).click()
  const response = await created
  expect(response.status()).toBe(201)
  const value = (await response.json()).data as { id: number; status: string }
  drafts.push({ scope, id: value.id })
  expect(value.status).toBe('DRAFT')
  await expect(page.getByText(title)).toBeVisible()
  await page.reload({ waitUntil: 'domcontentloaded' })
  await expect(page.getByText(title)).toBeVisible({ timeout: 60_000 })
  expect((await api('admin').delete(`${base(scope)}/${value.id}`)).status()).toBe(204)
})

for (const actor of ['deputy', 'member', 'outsider', 'operator', 'anonymous'] as const) {
  test(`${actor}: 画面入口の権限`, async ({ browser, baseURL }) => {
    test.skip(closed || featureOff, '両フラグ開放環境で検証')
    for (const scope of scopes) {
      const context = await browser.newContext({ baseURL, locale: 'ja-JP' })
      contexts.add(context)
      const page = await context.newPage()
      const calls: string[] = []
      page.on('request', r => { if (new URL(r.url()).pathname === base(scope)) calls.push(r.method()) })
      if (actor !== 'anonymous') await loginViaApi(page, { email: accounts[actor], password: password() }, { apiBaseUrl: API, deferNavigation: true })
      const scopeType = scope.kind === 'teams' ? 'team' : 'organization'
      await page.goto(`/admin/promotions?scopeType=${scopeType}&scopeId=${scope.numericId}`, { waitUntil: 'domcontentloaded' })
      if (actor === 'deputy') {
        await expect(page.getByTestId('promotion-create')).toBeEnabled({ timeout: 60_000 })
        await expect(page.getByText('プロモーションがありません')).toBeVisible({ timeout: 60_000 })
      } else {
        await expect(page).toHaveURL(actor === 'anonymous' ? /\/login(?:\?|$)/ : /\/dashboard(?:\?|$)/, { timeout: 60_000 })
        expect(calls).toEqual([])
      }
      await context.close()
      contexts.delete(context)
    }
  })
}

for (const index of [0, 1]) {
  test(`${index === 0 ? 'TEAM' : 'ORG'}: API 所属境界・ページング・DRAFT`, async () => {
    test.skip(closed || featureOff, '両フラグ開放環境で検証')
    const scope = scopes[index]!
    for (const actor of ['admin', 'deputy', 'member'] as const) expect((await api(actor).get(base(scope))).status(), actor).toBe(200)
    for (const actor of ['outsider', 'operator'] as const) expect([403, 404]).toContain((await api(actor).get(base(scope))).status())
    const anon = await pwRequest.newContext({ baseURL: API })
    try { expect([401, 403]).toContain((await anon.get(base(scope))).status()) } finally { await anon.dispose() }
    const empty = await api('admin').get(`${base(scope)}?page=0&size=20`)
    expect(empty.status()).toBe(200)
    expect((await empty.json()).meta.total).toBe(0)
    for (let i = 0; i < 51; i++) {
      await addDraft(scope, `CMP0121 ${tag} ${i}`)
      if (i === 20 || i === 50) {
        const list = await api('admin').get(`${base(scope)}?page=0&size=20`)
        expect(list.status()).toBe(200)
        const body = await list.json()
        expect(body.meta.total).toBe(i + 1)
        expect(body.data).toHaveLength(20)
      }
    }
    const last = await api('admin').get(`${base(scope)}?page=2&size=20`)
    const value = await last.json()
    expect(last.status()).toBe(200)
    expect(value.meta).toMatchObject({ total: 51, page: 2, size: 20, totalPages: 3 })
    expect(value.data).toHaveLength(11)
    const capped = await api('admin').get(`${base(scope)}?page=1&size=100`)
    const capValue = await capped.json()
    expect(capped.status()).toBe(200)
    expect(capValue.meta).toMatchObject({ total: 51, page: 1, size: 50, totalPages: 2 })
    expect(capValue.data).toHaveLength(1)
    const id = drafts.filter(d => d.scope === scope).at(-1)!.id
    const detail = await api('member').get(`${base(scope)}/${id}`)
    expect(detail.status()).toBe(200)
    expect((await detail.json()).data.status).toBe('DRAFT')
    expect([403, 404]).toContain((await api('outsider').get(`${base(scope)}/${id}`)).status())
    expect([403, 404]).toContain((await api('member').post(base(scope), { data: { title: `forbidden ${tag}` } })).status())
    const cancelled = await api('deputy').post(`${base(scope)}/${id}/cancel`)
    expect([400, 409, 422]).toContain(cancelled.status())
    expect((await api('deputy').delete(`${base(scope)}/${id}`)).status()).toBe(204)
  })
}

test('画面ページングとスコープ切替で一覧を再取得する', async ({ browser, baseURL }) => {
  test.skip(closed || featureOff, '両フラグ開放環境で検証')
  const team = scopes[0]!
  const org = scopes[1]!
  const context = await browser.newContext({ baseURL, locale: 'ja-JP' })
  contexts.add(context)
  const page = await context.newPage()
  const calls: string[] = []
  page.on('request', r => {
    const url = new URL(r.url())
    if (/\/api\/v1\/(teams|organizations)\/\d+\/promotions/.test(url.pathname)) calls.push(`${r.method()} ${url.pathname}`)
  })
  await loginViaApi(page, { email: accounts.admin, password: password() }, { apiBaseUrl: API, deferNavigation: true })
  await page.goto(`/admin/promotions?scopeType=team&scopeId=${team.numericId}`, { waitUntil: 'domcontentloaded' })
  const pager = page.getByTestId('promotion-pagination')
  await expect(pager).toContainText('1 / 3 (50)', { timeout: 60_000 })
  await pager.getByRole('button', { name: '次へ' }).click()
  await expect(pager).toContainText('2 / 3 (50)')
  await page.getByRole('combobox', { name: '対象種別' }).click()
  await page.getByRole('option', { name: '組織', exact: true }).click()
  await page.getByPlaceholder('スコープID').fill(String(org.numericId))
  await page.getByTestId('promotion-load').click()
  await expect(pager).toContainText('1 / 3 (50)', { timeout: 60_000 })
  expect(calls.every(call => /^GET \/api\/v1\/(teams|organizations)\/\d+\/promotions$/.test(call))).toBe(true)
})
