import { test, expect, type Browser, type BrowserContext, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * 実機E2E: CMP-261224-1541 見守りの訪問記録の登録（/organizations/[slug]/residence-status/monitoring-visit-form）。
 *
 * モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 管理者が住戸 → 居住者 → 委員会を一覧から選んで登録でき、対象者・住戸・訪問者をサーバーが正しく決めている
 *   - アカウントの無い居住者（対象者は null）も登録できる
 *   - 登録をダブルクリックしても1件だけ。画面を開き直して同じ分・同じ内容で登録しても 409 で1件のまま
 *   - 副管理者も登録できる
 *   - 別組織の居住者・委員会の番号を API へ直接送ると 404
 *   - 一般メンバー・別組織の管理者・未ログインは登録できない（一般メンバーには権限が無い旨だけを出し、住戸・居住者を読み込まない）
 *
 * 前提データは API で RUN 付きに作る（自前の組織・住戸・居住者・委員会）。共有 DB への直接 DML は行わない。
 *   組織A（非公開）: e2e-user（ADMIN）、e2e-dummy-3（MEMBER。住戸の居住者でもある）、e2e-dummy-2（DEPUTY_ADMIN）
 *   組織B（非公開）: e2e-outsider（ADMIN。組織A とは無関係）
 * 後始末: 居住者・住戸・組織を消し、委員会は ARCHIVE する（自分が作った分だけ）。訪問記録は削除 API が無いため残る。
 *
 * 前提: BE の FEATURE_EXTENDED_SCOPE_ENABLED を開けておく（閉じていると対象の画面と API が 403 になる）。
 * 実行（cd frontend）: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-261224-1541-monitoring-visit.real.spec.ts -c playwright-real.config.ts --project chromium-real --no-deps --trace off
 */
const API = process.env.API_BASE_URL ?? 'http://localhost:8080'
const PASSWORD = 'TestPass2026!'
const RUN = Date.now().toString(36)

// 実ログインで認証を作るため storageState には依存しない
test.use({ storageState: { cookies: [], origins: [] } })
test.setTimeout(180_000)

const ACCOUNTS = {
  admin: 'e2e-user@test.mannschaft.local',
  member: 'e2e-dummy-3@test.mannschaft.local',
  deputy: 'e2e-dummy-2@test.mannschaft.local',
  otherAdmin: 'e2e-outsider@test.mannschaft.local',
}
type Who = keyof typeof ACCOUNTS
interface Session { ctx: BrowserContext, page: Page, token: string, userId: number }
interface World { slug: string, id: number, unitId: number, committeeId: number, residents: Record<string, number> }
interface Visit {
  committeeId: number
  residentRegistryId: number
  dwellingUnitId: number
  subjectUserId: number | null
  visitorUserId: number
  contactResult: string
  considerationMemo: string | null
}

const sessions = {} as Record<Who, Session>
const worlds: Partial<Record<'a' | 'b', World>> = {}

async function openSession(browser: Browser, who: Who): Promise<Session> {
  const ctx = await browser.newContext({ locale: 'ja-JP', timezoneId: 'Asia/Tokyo' })
  const page = await ctx.newPage()
  // 429（email+IP で1分10回）は待って再試行
  for (let i = 0; ; i++) {
    try {
      await loginViaApi(page, { email: ACCOUNTS[who], password: PASSWORD }, { apiBaseUrl: API })
      break
    }
    catch (e) {
      if (i >= 4 || !String(e).includes('429')) throw e
      await page.waitForTimeout(15_000)
    }
  }
  const token = (await ctx.cookies()).find(c => c.name === 'access_token')?.value
  if (!token) throw new Error(`access_token Cookie が無い: ${who}`)
  const me = await page.request.get(`${API}/api/v1/users/me`)
  return { ctx, page, token, userId: (await me.json()).data.id as number }
}

interface Reply<T> { status: number, data: T, code: string | undefined, text: string }
async function api<T>(who: Who, method: 'get' | 'post' | 'patch' | 'delete', path: string, data?: unknown): Promise<Reply<T>> {
  const { page, token } = sessions[who]
  const res = await page.request[method](`${API}/api/v1${path}`, {
    headers: { Authorization: `Bearer ${token}` },
    ...(data === undefined ? {} : { data }),
  })
  const text = await res.text()
  let body: { data?: T, error?: { code?: string } } = {}
  try { body = JSON.parse(text) }
  catch { /* 本文なし */ }
  return { status: res.status(), data: body.data as T, code: body.error?.code, text }
}
async function create<T>(who: Who, path: string, data: unknown): Promise<T> {
  const res = await api<T>(who, 'post', path, data)
  expect(res.status, `${path}: ${res.text}`).toBe(201)
  return res.data
}

/** 組織・住戸・委員会を1つずつ作る。作れた分から worlds に載せ、途中で失敗しても後始末できるようにする。 */
async function buildWorld(key: 'a' | 'b', who: Who): Promise<World> {
  const org = await create<{ slug: string, numericId: number }>(who, '/organizations', {
    name: `MV1541${key}-${RUN}`, slug: `mv-${key}-${RUN}`, orgType: 'COMMUNITY', visibility: 'PRIVATE',
  })
  const world: World = { slug: org.slug, id: org.numericId, unitId: 0, committeeId: 0, residents: {} }
  worlds[key] = world
  world.unitId = (await create<{ id: number }>(who, `/organizations/${world.id}/dwelling-units`, { unitNumber: `${key}-101` })).id
  world.committeeId = (await create<{ id: number }>(who, `/organizations/${world.id}/committees`, {
    name: `見守り${key}-${RUN}`, initialChairUserId: sessions[who].userId,
  })).id
  // 発足前の委員会は一般メンバーの一覧に出ないため、発足させる
  const activated = await api(who, 'post', `/committees/${world.committeeId}/status`, { action: 'ACTIVATE' })
  expect(activated.status, activated.text).toBe(200)
  return world
}
async function addResident(key: 'a' | 'b', who: Who, lastName: string, userId: number | null = null) {
  const world = worlds[key]!
  world.residents[lastName] = (await create<{ id: number }>(who, `/organizations/${world.id}/dwelling-units/${world.unitId}/residents`, {
    userId, residentType: 'TENANT', lastName, firstName: '試験', moveInDate: '2026-01-01', phone: '090-1541-0000',
  })).id
}

const visitsPath = () => `/organizations/${worlds.a!.id}/residence-status/monitoring-visits`
async function visitsOf(lastName: string): Promise<Visit[]> {
  const res = await api<Visit[]>('admin', 'get', `${visitsPath()}?residentRegistryId=${worlds.a!.residents[lastName]}`)
  expect(res.status, res.text).toBe(200)
  return res.data
}
/** API へ直接送る本文。 */
const body = (over: Record<string, unknown> = {}) => ({
  committeeId: worlds.a!.committeeId,
  residentRegistryId: worlds.a!.residents['拒否'],
  visitedAt: '2026-12-01T01:00:00.000Z',
  contactResult: 'MET',
  ...over,
})

const formPath = () => `/organizations/${worlds.a!.slug}/residence-status/monitoring-visit-form`
const combobox = (page: Page, name: string) => page.getByRole('combobox', { name: `${name} *`, exact: true })
async function pick(page: Page, name: string, option: string) {
  await combobox(page, name).click()
  await page.getByRole('option', { name: option, exact: true }).click()
  await expect(combobox(page, name)).toHaveText(option)
}
/** 画面を開き、登録の直前まで入力する。 */
async function fillForm(page: Page, lastName: string, memo: string) {
  await page.goto(formPath(), { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await expect(page.getByRole('heading', { name: '訪問記録の新規登録' })).toBeVisible({ timeout: 60_000 })
  // 管理者の初回案内が覆う場合は閉じる
  const later = page.getByRole('button', { name: 'あとで決める' })
  if (await later.isVisible().catch(() => false)) await later.click()
  await pick(page, '住戸', 'a-101')
  await pick(page, '居住者', `${lastName} 試験`)
  await pick(page, '委員会', `見守りa-${RUN}`)
  await page.getByLabel('考慮メモ').fill(memo)
}
/** 訪問日時を固定値で手入力する（分をまたいで結果が揺れないようにする）。 */
async function fillVisitedAt(page: Page) {
  const input = page.getByLabel('訪問日時')
  await input.fill('12/01/2026 10:30')
  await input.press('Tab')
  await expect(input).toHaveValue('12/01/2026 10:30')
}
const submit = (page: Page) => page.getByRole('button', { name: '登録する', exact: true })
/** 利用者と同じく、ホイールで下端まで動かし、止まってから押す。滑らかなスクロールの途中で押すと、画面が動いてクリックがボタンから外れる。 */
async function scrollToSubmit(page: Page) {
  await page.mouse.move(640, 400)
  let last = -1
  await expect.poll(async () => {
    const { y, bottom } = await page.evaluate(() => ({
      y: window.scrollY, bottom: document.documentElement.scrollHeight - window.innerHeight,
    }))
    const settled = y === last && y >= bottom - 1
    if (y === last && !settled) await page.mouse.wheel(0, 2000)
    last = y
    return settled
  }, { intervals: [300], timeout: 20_000 }).toBe(true)
}
const isCreate = (r: { url(): string, method(): string }) =>
  r.method() === 'POST' && new URL(r.url()).pathname.endsWith('/residence-status/monitoring-visits')

test.describe.serial('CMP-261224-1541 見守りの訪問記録の登録', () => {
  test.beforeAll(async ({ browser }) => {
    for (const who of Object.keys(ACCOUNTS) as Who[]) sessions[who] = await openSession(browser, who)
    const a = await buildWorld('a', 'admin')
    await buildWorld('b', 'otherAdmin')
    for (const who of ['member', 'deputy'] as const) {
      const invite = await create<{ token: string }>('admin', `/organizations/${a.slug}/invite-tokens`, { roleId: 4, maxUses: 1, expiresIn: '1d' })
      const join = await api(who, 'post', `/invite/${invite.token}/join`)
      expect(join.status, join.text).toBe(200)
    }
    const promoted = await api('admin', 'patch', `/organizations/${a.slug}/members/${sessions.deputy.userId}/role`, { roleId: 3 }) // 3 = DEPUTY_ADMIN
    expect(promoted.status, promoted.text).toBe(200)
    await addResident('a', 'admin', '会員', sessions.member.userId)
    for (const lastName of ['未登録', '二度', '副管理', '拒否']) await addResident('a', 'admin', lastName)
    await addResident('b', 'otherAdmin', '他組織')
  })

  test.afterAll(async () => {
    const failed: string[] = []
    const clean = async (what: string, run: () => Promise<Reply<unknown>>) => {
      const res = await run()
      if (res.status >= 300) failed.push(`${what}: ${res.status} ${res.text}`)
    }
    try {
      for (const [key, who] of [['a', 'admin'], ['b', 'otherAdmin']] as const) {
        const w = worlds[key]
        if (!w) continue
        for (const id of Object.values(w.residents)) await clean(`居住者${id}`, () => api(who, 'delete', `/organizations/${w.id}/residents/${id}`))
        if (w.unitId) await clean('住戸', () => api(who, 'delete', `/organizations/${w.id}/dwelling-units/${w.unitId}`))
        if (w.committeeId) await clean('委員会', () => api(who, 'post', `/committees/${w.committeeId}/status`, { action: 'ARCHIVE' }))
        if (key === 'a') {
          for (const member of ['member', 'deputy'] as const) await clean(`組織aの脱退(${member})`, () => api(member, 'delete', `/organizations/${w.slug}/me`))
        }
        await clean(`組織${key}`, () => api(who, 'delete', `/organizations/${w.slug}`))
      }
    }
    finally {
      for (const s of Object.values(sessions)) await s?.ctx.close()
    }
    expect(failed, '後始末の失敗').toEqual([])
  })

  for (const [lastName, what] of [['会員', 'アカウントのある居住者'], ['未登録', 'アカウントの無い居住者']] as const) {
    test(`管理者は画面から登録でき、対象者・住戸・訪問者が正しい（${what}）`, async () => {
      const { page, userId } = sessions.admin
      const memo = `${lastName}-${RUN}`
      await fillForm(page, lastName, memo)
      const [request] = await Promise.all([page.waitForRequest(isCreate), submit(page).click()])
      expect((await request.response())!.status()).toBe(201)
      expect(Object.keys(request.postDataJSON()).sort()).toEqual([
        'committeeId', 'considerationMemo', 'contactResult', 'nextVisitRecommendedAt', 'residentRegistryId', 'visitedAt',
      ])
      await expect(page.getByText('訪問記録を登録しました')).toBeVisible({ timeout: 20_000 })
      await expect(page).toHaveURL(/\/residence-status\/dashboard$/, { timeout: 60_000 })

      const visits = await visitsOf(lastName)
      expect(visits).toHaveLength(1)
      expect(visits[0]).toMatchObject({
        committeeId: worlds.a!.committeeId,
        residentRegistryId: worlds.a!.residents[lastName],
        dwellingUnitId: worlds.a!.unitId,
        visitorUserId: userId,
        contactResult: 'MET',
        considerationMemo: memo,
      })
      expect(visits[0]!.subjectUserId ?? null).toBe(lastName === '会員' ? sessions.member.userId : null)
    })
  }

  test('副管理者も画面から登録できる', async () => {
    const { page, userId } = sessions.deputy
    await fillForm(page, '副管理', `deputy-${RUN}`)
    const [request] = await Promise.all([page.waitForRequest(isCreate), submit(page).click()])
    expect((await request.response())!.status()).toBe(201)
    const visits = await visitsOf('副管理')
    expect(visits).toHaveLength(1)
    expect(visits[0]).toMatchObject({ visitorUserId: userId, considerationMemo: `deputy-${RUN}` })
  })

  test('登録をダブルクリックしても、画面を開き直して同じ訪問を登録しても、1件だけになる', async () => {
    const { page } = sessions.admin
    await fillForm(page, '二度', `double-${RUN}`)
    await fillVisitedAt(page)
    const sent: { visitedAt: string }[] = []
    page.on('request', (r) => { if (isCreate(r)) sent.push(r.postDataJSON()) })
    await scrollToSubmit(page)
    await submit(page).dblclick({ delay: 50 })
    await expect(page).toHaveURL(/\/residence-status\/dashboard$/, { timeout: 60_000 })
    expect(sent).toHaveLength(1)
    expect(await visitsOf('二度')).toHaveLength(1)

    // 画面を開き直し、同じ分・同じ内容で登録する
    await fillForm(page, '二度', `double-${RUN}`)
    await fillVisitedAt(page)
    await scrollToSubmit(page)
    const [response] = await Promise.all([page.waitForResponse(r => isCreate(r.request())), submit(page).click()])
    expect(response.status()).toBe(409)
    await expect(page.getByTestId('visit-submit-error')).toContainText('同じ訪問がすでに登録されています')
    expect(sent.map(s => s.visitedAt)).toEqual(['2026-12-01T01:30:00.000Z', '2026-12-01T01:30:00.000Z'])
    expect(await visitsOf('二度')).toHaveLength(1)
  })

  test('別組織の居住者・委員会の番号を直接送ると404になる', async () => {
    const other = worlds.b!
    const resident = await api('admin', 'post', visitsPath(), body({ residentRegistryId: other.residents['他組織'] }))
    expect([resident.status, resident.code], resident.text).toEqual([404, 'RESIDENCE_STATUS_018'])
    const committee = await api('admin', 'post', visitsPath(), body({ committeeId: other.committeeId }))
    expect([committee.status, committee.code], committee.text).toEqual([404, 'RESIDENCE_STATUS_016'])
    expect(await visitsOf('拒否')).toEqual([])
  })

  test('一般メンバーには権限が無い旨だけを出し、住戸・居住者を読み込まない。APIへ直接送っても403になる', async () => {
    const { page } = sessions.member
    const loaded: string[] = []
    page.on('request', (r) => { if (/\/(dwelling-units|residents)(\/|\?|$)/.test(r.url().replace(/^https?:\/\/[^/]+/, ''))) loaded.push(r.url()) })
    await page.goto(formPath(), { waitUntil: 'domcontentloaded' })
    await waitForHydration(page)
    await expect(page.getByTestId('visit-access-denied')).toContainText('訪問記録を登録する権限がありません', { timeout: 60_000 })
    await page.waitForTimeout(2_000) // 遅れて読み込みが始まらないことも見る
    expect(loaded).toEqual([])
    await expect(combobox(page, '住戸')).toHaveCount(0)
    await expect(submit(page)).toHaveCount(0)

    const direct = await api('member', 'post', visitsPath(), body())
    expect(direct.status, direct.text).toBe(403)
    expect(await visitsOf('拒否')).toEqual([])
    await page.getByTestId('visit-access-back').click()
    await expect(page).toHaveURL(new RegExp(`/organizations/${worlds.a!.slug}/?$`), { timeout: 60_000 })
  })

  test('別組織の管理者は画面で住戸を見られず、APIでも登録できない', async () => {
    const { page } = sessions.otherAdmin
    await page.goto(formPath(), { waitUntil: 'domcontentloaded' })
    await expect(page.getByTestId('scope-not-found')).toBeVisible({ timeout: 60_000 })
    await expect(combobox(page, '住戸')).toHaveCount(0)
    const direct = await api('otherAdmin', 'post', visitsPath(), body())
    expect([403, 404], direct.text).toContain(direct.status)
    expect(await visitsOf('拒否')).toEqual([])
  })

  test('未ログインはログイン画面へ送られ、APIは401になる', async ({ browser }) => {
    const ctx = await browser.newContext({ locale: 'ja-JP' })
    try {
      const page = await ctx.newPage()
      await page.goto(formPath(), { waitUntil: 'domcontentloaded' })
      await expect(page).toHaveURL(/\/login/, { timeout: 60_000 })
      const direct = await ctx.request.post(`${API}/api/v1${visitsPath()}`, { data: body() })
      expect(direct.status()).toBe(401)
    }
    finally {
      await ctx.close()
    }
    expect(await visitsOf('拒否')).toEqual([])
  })
})
