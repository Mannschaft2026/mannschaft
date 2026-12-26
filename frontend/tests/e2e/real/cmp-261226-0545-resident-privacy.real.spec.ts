import { test, expect, type Browser, type BrowserContext, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * 実機E2E: CMP-261226-0545 住民台帳の個人情報を、管理者・副管理者と本人の範囲に限る（/organizations|teams/[slug]/residents）。
 *
 * モックなし。実 BE・実 FE・実ブラウザで、組織とチームの両方について次を確かめる。
 *   - 管理者・副管理者は画面で居室の一覧が見え、API で居住者の全項目（退去者も含む）を取れる
 *   - 自室の会員は API で自室だけを、見せる項目に限って取れる。他室・居室の一覧・書類・問い合わせの一覧は 403
 *   - 会員・サポーターは画面を URL 直打ちしても権限が無い旨だけで、居室の一覧を要求しない
 *   - 組織メニューの居住者の項目（入居者管理）は管理者・副管理者にだけ出る（チームのメニューには項目が無い）
 *   - 別スコープの管理者と未ログインは見られない。別スコープの番号は、不在の番号と同じ 404
 *   - 本人用 API は電話番号を返し、備考を返さない
 *
 * 前提データは API で RUN 付きに作る。共有 DB への直接 DML は行わない。
 *   スコープA（公開）: e2e-user（ADMIN）、e2e-dummy-2（DEPUTY_ADMIN）、e2e-dummy-3（MEMBER。101号室の居住者）、e2e-dummy-5（SUPPORTER）
 *   スコープB（公開）: e2e-outsider（ADMIN。スコープA とは無関係）
 * 本人用 API は居住中の部屋が1つである前提なので、組織とチームの前提データは同時に置かず、種類ごとに作って消す。
 * 後始末: 物件の掲示・居住者・住戸・組織とチームを消す（自分が作った分だけ）。問い合わせは削除 API が無いため残る。
 *
 * 前提: BE の FEATURE_EXTENDED_SCOPE_ENABLED を開けておく（閉じていると対象の画面と API が 403 になる）。
 *       e2e-dummy-3 が、ほかの組織・チームで居住中になっていない。
 * 実行（cd frontend）: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-261226-0545-resident-privacy.real.spec.ts -c playwright-real.config.ts --project chromium-real --no-deps --trace off
 */
const API = process.env.API_BASE_URL ?? 'http://localhost:8080'
const PASSWORD = 'TestPass2026!'
const RUN = Date.now().toString(36)
/** 存在しない番号。 */
const MISSING = 999_999_999

// 実ログインで認証を作るため storageState には依存しない
test.use({ storageState: { cookies: [], origins: [] } })
test.setTimeout(180_000)

const ACCOUNTS = {
  admin: 'e2e-user@test.mannschaft.local',
  deputy: 'e2e-dummy-2@test.mannschaft.local',
  member: 'e2e-dummy-3@test.mannschaft.local',
  supporter: 'e2e-dummy-5@test.mannschaft.local',
  otherAdmin: 'e2e-outsider@test.mannschaft.local',
}
type Who = keyof typeof ACCOUNTS
type Kind = 'organizations' | 'teams'
type Row = Record<string, unknown>
interface Session { ctx: BrowserContext, page: Page, token: string, userId: number }
interface World { slug: string, id: number, units: Record<string, number>, residents: Record<string, number>, listingId?: number }

/** 他の人に見えてはならない値。応答の本文に含まれないことも見る。 */
const SECRET = {
  lastNameKana: 'ヒミツミョウジ',
  firstNameKana: 'ヒミツナマエ',
  phone: '090-0545-0001',
  email: `secret-${RUN}@example.com`,
  emergencyContact: '緊急 090-0545-9999',
  notes: `居住者の備考-${RUN}`,
}
const UNIT_NOTES = `住戸の備考-${RUN}`

const sessions = {} as Record<Who, Session>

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
async function api<T>(who: Who, method: 'get' | 'post' | 'put' | 'patch' | 'delete', path: string, data?: unknown): Promise<Reply<T>> {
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
async function ok<T>(status: number, ...args: Parameters<typeof api>): Promise<T> {
  const res = await api<T>(...args)
  expect(res.status, `${args[0]} ${args[1]} ${args[2]}: ${res.text}`).toBe(status)
  return res.data
}
async function expectForbidden(who: Who, path: string) {
  const res = await api(who, 'get', path)
  expect([res.status, res.code], `${who} ${path}: ${res.text}`).toEqual([403, 'COMMON_002'])
}
function expectNoSecret(text: string) {
  for (const [key, value] of Object.entries(SECRET)) {
    expect(text, `${key} が応答に含まれる`).not.toContain(value)
  }
  expect(text, '住戸の備考が応答に含まれる').not.toContain(UNIT_NOTES)
}
/** 値のある項目が visible とちょうど一致する（ほかは null か、項目なし）。 */
function expectOnly(row: Row, visible: Row) {
  expect(Object.fromEntries(Object.entries(row).filter(([, value]) => value !== null))).toEqual(visible)
}

test.beforeAll(async ({ browser }) => {
  for (const who of Object.keys(ACCOUNTS) as Who[]) sessions[who] = await openSession(browser, who)
})
test.afterAll(async () => {
  for (const s of Object.values(sessions)) await s?.ctx.close()
})

for (const [kind, label] of [['organizations', '組織'], ['teams', 'チーム']] as const satisfies readonly (readonly [Kind, string])[]) {
  test.describe.serial(`CMP-261226-0545 住民台帳の個人情報（${label}）`, () => {
    const worlds: Partial<Record<'a' | 'b', World>> = {}
    const a = () => worlds.a!
    const scope = (key: 'a' | 'b' = 'a') => `/${kind}/${worlds[key]!.id}`
    const residentsOf = (unit: string) => `${scope()}/dwelling-units/${a().units[unit]}/residents`
    const screen = () => `/${kind}/${a().slug}/residents`

    /** スコープを1つ作る。作れた分から worlds に載せ、途中で失敗しても後始末できるようにする。 */
    async function buildWorld(key: 'a' | 'b', who: Who) {
      const created = await ok<{ slug: string, numericId: number }>(201, who, 'post', `/${kind}`, {
        name: `RP0545${key}-${RUN}`,
        slug: `rp-${kind[0]}${key}-${RUN}`,
        visibility: 'PUBLIC',
        ...(kind === 'organizations' ? { orgType: 'COMMUNITY' } : {}),
      })
      worlds[key] = { slug: created.slug, id: created.numericId, units: {}, residents: {} }
    }
    async function addUnit(key: 'a' | 'b', who: Who, unitNumber: string) {
      worlds[key]!.units[unitNumber] = (await ok<{ id: number }>(201, who, 'post', `${scope(key)}/dwelling-units`, {
        unitNumber, notes: UNIT_NOTES,
      })).id
    }
    async function addResident(unit: string, lastName: string, over: Row = {}) {
      a().residents[lastName] = (await ok<{ id: number }>(201, 'admin', 'post', residentsOf(unit), {
        residentType: 'TENANT', lastName, firstName: '試験', moveInDate: '2026-01-01', ...SECRET, ...over,
      })).id
    }

    /** 画面を URL 直打ちで開く。戻り値は、その間に出た居室の一覧の要求。 */
    async function openScreen(page: Page): Promise<string[]> {
      const requested: string[] = []
      page.on('request', (r) => { if (/\/dwelling-units(\/|$)/.test(new URL(r.url()).pathname)) requested.push(r.url()) })
      await page.goto(screen(), { waitUntil: 'domcontentloaded' })
      await waitForHydration(page)
      return requested
    }
    /** 組織メニューを開き、読み込みが終わった（「スケジュール」が出た）ところまで待つ。 */
    async function openMenu(page: Page) {
      // 管理者の初回案内が覆う場合は閉じる
      const later = page.getByRole('button', { name: 'あとで決める' })
      if (await later.isVisible().catch(() => false)) await later.click()
      await page.getByTestId('scope-sidebar-toggle').click({ timeout: 60_000 })
      const drawer = page.getByRole('dialog').filter({ hasText: 'スケジュール' })
      await expect(drawer.getByRole('button').filter({ hasText: /^\s*スケジュール\s*$/ })).toBeVisible({ timeout: 60_000 })
      return drawer
    }

    test.beforeAll(async () => {
      await buildWorld('a', 'admin')
      await buildWorld('b', 'otherAdmin')
      const base = `/${kind}/${a().slug}`

      for (const who of ['member', 'deputy'] as const) {
        const invite = await ok<{ token: string }>(201, 'admin', 'post', `${base}/invite-tokens`, { roleId: 4, maxUses: 1, expiresIn: '1d' })
        await ok(200, who, 'post', `/invite/${invite.token}/join`)
      }
      await ok(200, 'admin', 'patch', `${base}/members/${sessions.deputy.userId}/role`, { roleId: 3 }) // 3 = DEPUTY_ADMIN
      await ok(200, 'admin', 'patch', base, { supporterEnabled: true, version: 0 })
      await ok(200, 'admin', 'put', `${base}/supporter-settings`, { autoApprove: true })
      expect((await ok<{ status: string }>(201, 'supporter', 'post', `${base}/follow`)).status).toBe('APPROVED')

      // 前提のロールを確かめる（ここが違うと、以降の 403 が別の理由で通ってしまう）
      for (const [who, role] of [['admin', 'ADMIN'], ['deputy', 'DEPUTY_ADMIN'], ['member', 'MEMBER'], ['supporter', 'SUPPORTER'], ['otherAdmin', null]] as const) {
        const mine = await ok<{ roleName?: string | null }>(200, who, 'get', `${base}/me/permissions`)
        expect(mine.roleName ?? null, `${who} の前提ロール`).toBe(role)
      }

      if (kind === 'organizations') {
        // 組織メニューの居住者の項目（入居者管理）は、住民台帳の機能が有効な組織にだけ出る
        const { modules } = await ok<{ modules: { moduleId: number, slug: string, isEnabled: boolean }[] }>(200, 'admin', 'get', `${base}/modules/catalog`)
        const register = modules.find(m => m.slug === 'resident_register')!
        if (!register.isEnabled) {
          await ok(200, 'admin', 'patch', `${base}/modules/${register.moduleId}/toggle`, { moduleId: register.moduleId, enabled: true })
        }
      }

      for (const unit of ['101', '102']) await addUnit('a', 'admin', unit)
      await addUnit('b', 'otherAdmin', 'B-1')
      // 持分は設計書では 50=50% だが、列が DECIMAL(5,4) で 10 以上を保存できない（既存の別の不具合）ため 0.5 を使う
      await addResident('101', '本人', { userId: sessions.member.userId, ownershipRatio: 0.5 })
      await addResident('101', '同居', { residentType: 'FAMILY' })
      await addResident('101', '退去')
      await ok(200, 'admin', 'patch', `${scope()}/residents/${a().residents['退去']}/move-out`)
      await addResident('102', '隣室')

      a().listingId = (await ok<{ id: number }>(201, 'admin', 'post', `${scope()}/property-listings`, {
        dwellingUnitId: a().units['102'], listingType: 'RENT', title: `掲示-${RUN}`,
      })).id
      await ok(201, 'member', 'post', `${scope()}/property-listings/${a().listingId}/inquiries`, { message: `問い合わせ-${RUN}` })
    })

    test.afterAll(async () => {
      const failed: string[] = []
      const clean = async (what: string, who: Who, path: string) => {
        const res = await api(who, 'delete', path)
        if (res.status >= 300) failed.push(`${what}: ${res.status} ${res.text}`)
      }
      for (const [key, who] of [['a', 'admin'], ['b', 'otherAdmin']] as const) {
        const w = worlds[key]
        if (!w) continue
        if (w.listingId) await clean('物件の掲示', who, `${scope(key)}/property-listings/${w.listingId}`)
        for (const [name, id] of Object.entries(w.residents)) await clean(`居住者（${name}）`, who, `${scope(key)}/residents/${id}`)
        for (const [name, id] of Object.entries(w.units)) await clean(`住戸（${name}）`, who, `${scope(key)}/dwelling-units/${id}`)
        if (key === 'a') {
          for (const member of ['member', 'deputy'] as const) await clean(`脱退（${member}）`, member, `/${kind}/${w.slug}/me`)
          await clean('サポーターの解除', 'supporter', `/${kind}/${w.slug}/follow`)
        }
        await clean(`${label}${key}`, who, `/${kind}/${w.slug}`)
      }
      expect(failed, '後始末の失敗').toEqual([])
    })

    for (const who of ['admin', 'deputy'] as const) {
      const role = who === 'admin' ? '管理者' : '副管理者'

      test(`${role}は画面で居室の一覧が見える`, async () => {
        const { page } = sessions[who]
        const requested = await openScreen(page)
        await expect(page.getByText('101', { exact: true }).first()).toBeVisible({ timeout: 60_000 })
        await expect(page.getByText('102', { exact: true }).first()).toBeVisible()
        await expect(page.getByTestId('dwelling-unit-create-button')).toBeVisible()
        await expect(page.getByTestId('residents-access-denied')).toHaveCount(0)
        expect(requested.length).toBeGreaterThan(0)
      })

      test(`${role}は API で退去者を含む全項目を取れる`, async () => {
        const rows = await ok<Row[]>(200, who, 'get', residentsOf('101'))
        expect(rows.map(r => r.lastName).sort()).toEqual(['同居', '本人', '退去'].sort())
        expect(rows.find(r => r.lastName === '本人')).toMatchObject({
          ...SECRET, userId: sessions.member.userId, residentType: 'TENANT', moveInDate: '2026-01-01',
        })
        expect(rows.find(r => r.lastName === '退去')!.moveOutDate).toBeTruthy()

        const list = await ok<Row[]>(200, who, 'get', `${scope()}/dwelling-units`)
        expect(list.map(u => u.unitNumber).sort()).toEqual(['101', '102'])
        expect((await ok<Row>(200, who, 'get', `${scope()}/dwelling-units/${a().units['101']}`)).notes).toBe(UNIT_NOTES)
        await ok(200, who, 'get', `${scope()}/residents/${a().residents['本人']}/documents`)
        const inquiries = await ok<Row[]>(200, who, 'get', `${scope()}/property-listings/${a().listingId}/inquiries`)
        expect(inquiries.map(i => i.message)).toEqual([`問い合わせ-${RUN}`])
      })
    }

    test('自室の会員は API で自室だけを、見せる項目に限って取れる', async () => {
      const res = await api<Row[]>('member', 'get', residentsOf('101'))
      expect(res.status, res.text).toBe(200)
      expect(res.data.map(r => r.lastName).sort()).toEqual(['同居', '本人'].sort()) // 退去者は含めない
      const unitId = a().units['101']
      expectOnly(res.data.find(r => r.lastName === '本人')!, {
        id: a().residents['本人'], dwellingUnitId: unitId, lastName: '本人', firstName: '試験',
        residentType: 'TENANT', moveInDate: '2026-01-01', ownershipRatio: 0.5, isVerified: false,
      })
      expectOnly(res.data.find(r => r.lastName === '同居')!, {
        id: a().residents['同居'], dwellingUnitId: unitId, lastName: '同居', firstName: '試験', residentType: 'FAMILY',
      })
      expectNoSecret(res.text)

      const unit = await api<Row>('member', 'get', `${scope()}/dwelling-units/${unitId}`)
      expect(unit.status, unit.text).toBe(200)
      expect(unit.data.unitNumber).toBe('101')
      expect(unit.data.notes ?? null).toBeNull()
      expectNoSecret(unit.text)
    })

    test('会員の他室・居室の一覧・書類・問い合わせの一覧は403になる', async () => {
      await expectForbidden('member', residentsOf('102'))
      await expectForbidden('member', `${scope()}/dwelling-units/${a().units['102']}`)
      await expectForbidden('member', `${scope()}/dwelling-units`)
      for (const name of ['本人', '隣室']) await expectForbidden('member', `${scope()}/residents/${a().residents[name]}/documents`)
      await expectForbidden('member', `${scope()}/property-listings/${a().listingId}/inquiries`)
    })

    test('サポーターは住民台帳の読み取り API がすべて403になる', async () => {
      await expectForbidden('supporter', residentsOf('101'))
      await expectForbidden('supporter', `${scope()}/dwelling-units/${a().units['101']}`)
      await expectForbidden('supporter', `${scope()}/dwelling-units`)
      await expectForbidden('supporter', `${scope()}/residents/${a().residents['本人']}/documents`)
      await expectForbidden('supporter', `${scope()}/property-listings/${a().listingId}/inquiries`)
    })

    for (const [who, role] of [['member', '会員'], ['supporter', 'サポーター']] as const) {
      test(`${role}が URL 直打ちで開いても権限が無い旨だけで、居室の一覧を要求しない`, async () => {
        const { page } = sessions[who]
        const requested = await openScreen(page)
        await expect(page.getByTestId('residents-access-denied')).toContainText('この画面をご利用いただけません', { timeout: 60_000 })
        await page.waitForTimeout(2_000) // 遅れて読み込みが始まらないことも見る
        expect(requested).toEqual([])
        await expect(page.getByTestId('dwelling-unit-create-button')).toHaveCount(0)
        await expect(page.getByText('101', { exact: true })).toHaveCount(0)
      })
    }

    test('メニューの居住者の項目は組織の管理者・副管理者にだけ出る', async () => {
      const link = `a[href="${screen()}"]`
      for (const who of ['admin', 'deputy', 'member'] as const) {
        const { page } = sessions[who]
        await openScreen(page)
        const drawer = await openMenu(page)
        // 居住者の項目だけを持つ分類なので、項目が出ない人には分類ごと出ない
        const category = drawer.getByRole('button').filter({ hasText: /^\s*住民・利用者\s*$/ })
        if (kind === 'organizations' && who !== 'member') {
          await category.click()
          await expect(drawer.locator(link)).toBeVisible()
        }
        else {
          if (kind === 'organizations') await expect(category).toHaveCount(0)
          await expect(drawer.locator(link)).toHaveCount(0)
        }
      }
    })

    test('別スコープの管理者は画面でも API でも見られず、番号の有無も分からない', async () => {
      const { page } = sessions.otherAdmin
      const requested = await openScreen(page)
      await expect(page.getByTestId('scope-not-found')).toBeVisible({ timeout: 60_000 })
      expect(requested).toEqual([])

      await expectForbidden('otherAdmin', `${scope()}/dwelling-units`)
      for (const unit of [a().units['101'], MISSING]) {
        await expectForbidden('otherAdmin', `${scope()}/dwelling-units/${unit}`)
        await expectForbidden('otherAdmin', `${scope()}/dwelling-units/${unit}/residents`)
      }
      for (const resident of [a().residents['本人'], MISSING]) await expectForbidden('otherAdmin', `${scope()}/residents/${resident}/documents`)
      for (const listing of [a().listingId, MISSING]) await expectForbidden('otherAdmin', `${scope()}/property-listings/${listing}/inquiries`)

      // 自分のスコープの URL に、よそのスコープの番号を入れても、不在の番号と同じ応答になる
      const own = `${scope('b')}`
      for (const path of [
        (id: number) => `${own}/dwelling-units/${id}`,
        (id: number) => `${own}/dwelling-units/${id}/residents`,
      ]) {
        const others = await api('otherAdmin', 'get', path(a().units['101']!))
        const missing = await api('otherAdmin', 'get', path(MISSING))
        expect(others.status, others.text).toBe(404)
        expect([others.status, others.code]).toEqual([missing.status, missing.code])
      }
      for (const [target, path] of [
        [a().residents['本人']!, (id: number) => `${own}/residents/${id}/documents`],
        [a().listingId!, (id: number) => `${own}/property-listings/${id}/inquiries`],
      ] as const) {
        const others = await api('otherAdmin', 'get', path(target))
        const missing = await api('otherAdmin', 'get', path(MISSING))
        expect(others.status, others.text).toBe(404)
        expect([others.status, others.code]).toEqual([missing.status, missing.code])
      }
    })

    test('未ログインはログイン画面へ送られ、API は401になる', async ({ browser }) => {
      const ctx = await browser.newContext({ locale: 'ja-JP' })
      try {
        const page = await ctx.newPage()
        await page.goto(screen(), { waitUntil: 'domcontentloaded' })
        await expect(page).toHaveURL(/\/login/, { timeout: 60_000 })
        for (const path of [`${scope()}/dwelling-units`, residentsOf('101'), `${scope()}/property-listings/${a().listingId}/inquiries`]) {
          expect((await ctx.request.get(`${API}/api/v1${path}`)).status(), path).toBe(401)
        }
      }
      finally {
        await ctx.close()
      }
    })

    test('本人用 API は自分の電話番号を返し、備考を返さない', async () => {
      const info = await api<Row>('member', 'get', '/users/me/resident-info')
      expect(info.status, info.text).toBe(200)
      expect(info.data).toMatchObject({ id: a().residents['本人'], phone: SECRET.phone })
      expect(info.data.notes ?? null).toBeNull()
      expect(info.text).not.toContain(SECRET.notes)

      const unit = await api<Row>('member', 'get', '/users/me/dwelling-unit')
      expect(unit.status, unit.text).toBe(200)
      expect(unit.data.id).toBe(a().units['101'])
      expect(unit.data.notes ?? null).toBeNull()
      expect(unit.text).not.toContain(UNIT_NOTES)
    })
  })
}
