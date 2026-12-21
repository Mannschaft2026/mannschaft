import {
  expect,
  test,
  type APIRequestContext,
  type Browser,
  type BrowserContext,
  type Page,
} from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * CMP-261201-2347 陣 A4-1 T5: 先行リリースの範囲外ルート閉鎖の実機E2E（実BE・実FE・MySQL・Valkey。モックなし）。
 *
 * 陣立て書の受け入れ条件のうち、実機でしか確かめられないものを踏む。
 * - AC-10: 閉鎖中の HTTP 応答（ブラウザでなく HTTP）が 404・閉鎖文言・範囲外画面の枠なし（SSR／ssr:false／大文字小文字）
 * - AC-11: 閉鎖中でも範囲内（/features/{範囲内}・/use-cases/school・/teams/{slug}・/）は 200 で従来どおり
 * - AC-9 : ブラウザで URL 直打ち → 閉鎖表示が同一（未ログイン／チーム管理者／一般メンバー／他テナントの slug／
 *          存在しない slug／SYSTEM_ADMIN）。未ログインでもログイン画面へ飛ばない
 * - AC-13: SPA 内遷移（範囲内ページから Nuxt ルーターで範囲外へ）でも閉鎖。公開フラグ API のブラウザからの取得は
 *          1 セッション 1 回、SSR 引き継ぎなら 0 回。A4-2 T1 以降は範囲内ページの SSR でも Nitro middleware が閉鎖状態を
 *          引き継ぐ（beforeAll で FE サーバーの閉鎖判定を温めているので確定値）ため、ブラウザからは 0 回になる。
 *          閉鎖中は範囲内ページに範囲外へのリンクが無い（A4-2）ので、SPA 内遷移はルーターへの push で起こす
 * - AC-12: 閉鎖キーを管理 API で開くと、機能別キー OFF のパスは従来どおりトースト＋/dashboard、両方 ON なら表示（AND）
 *
 * 【前提】seed-e2e-data.js 投入済み（e2e-operator / e2e-admin / e2e-user、チーム fc-u-18・fc-a）。閉鎖キーは
 * seed の既定（OFF＝閉鎖中）を想定するが、開始時に管理 API で OFF に揃え、終了時に開始前の値へ戻す。
 * 切り替えた機能別キー（FEATURE_MATCHING_ENABLED）も開始前の値へ戻す。
 * FE のサーバー middleware は閉鎖状態を 5 秒使い回すので、切り替え後は HTTP 応答が変わるまで待つ。
 */

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })

const API = process.env.API_BASE_URL ?? 'http://localhost:8081'
const PASSWORD = 'TestPass2026!'
const CLOSURE_KEY = 'FEATURE_EXTENDED_SCOPE_ENABLED'
const MATCHING_KEY = 'FEATURE_MATCHING_ENABLED'
const PUBLIC_FLAGS_PATH = '/api/v1/public/feature-flags'

/** 閉鎖文言（ja の loadErrorState.states.featureDisabled）。 */
const CLOSED_TITLE = '現在この機能は提供していません'
const CLOSED_MESSAGE = 'この機能は現在提供しておりません。提供を開始するまでお待ちください。'
/** 機能別キー拒否のトースト（ja の featureGate.blocked.title）。 */
const BLOCKED_TOAST = '非公開の機能です'

/** 自チーム（e2e-admin が ADMIN、e2e-user が MEMBER）。 */
const OWN_TEAM = 'fc-u-18'
/** 他テナントのチーム（e2e-user・e2e-admin とも非所属。実在は前提テストで確かめる）。 */
const OTHER_TEAM = 'fc-a'
/** 存在しない slug。 */
const MISSING_TEAM = 'cmp2347-no-such-team'

interface Account {
  label: string
  email: string
}
const OPERATOR: Account = { label: 'SYSTEM_ADMIN', email: 'e2e-operator@test.mannschaft.local' }
const TEAM_ADMIN: Account = {
  label: 'チーム管理者（権限あり）',
  email: 'e2e-admin@test.mannschaft.local',
}
const MEMBER: Account = {
  label: '一般メンバー（権限なし）',
  email: 'e2e-user@test.mannschaft.local',
}

/** 閉鎖中の HTML の #__nuxt 内に出てよい data-testid（error.vue の閉鎖表示だけ）。 */
const ERROR_PAGE_TESTIDS = new Set([
  'error-page',
  'error-page-feature-disabled',
  'error-page-title',
  'error-page-description',
  'error-page-home',
])

// ---------------------------------------------------------------------------
// ログイン状態（AuthService の「同一メール・IP で 1 分 10 回」に当たらないよう、アカウントごとに 1 回だけ作る）
// ---------------------------------------------------------------------------
type SessionState = Awaited<ReturnType<BrowserContext['storageState']>>
const sessionStates = new Map<string, Promise<SessionState>>()

async function createSession(browser: Browser, account: Account): Promise<SessionState> {
  const ctx = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  try {
    await loginViaApi(
      await ctx.newPage(),
      { email: account.email, password: PASSWORD },
      { apiBaseUrl: API },
    )
    return await ctx.storageState()
  } finally {
    await ctx.close()
  }
}

function stateOf(browser: Browser, account: Account): Promise<SessionState> {
  let p = sessionStates.get(account.email)
  if (!p) {
    p = createSession(browser, account)
    sessionStates.set(account.email, p)
  }
  return p
}

/** 未ログイン（account 省略）またはログイン済みの独立コンテキストで fn を実行する。 */
async function withPage(
  browser: Browser,
  account: Account | null,
  fn: (page: Page) => Promise<void>,
): Promise<void> {
  const ctx = await browser.newContext({
    storageState: account ? await stateOf(browser, account) : { cookies: [], origins: [] },
  })
  try {
    const page = await ctx.newPage()
    page.setDefaultTimeout(30_000)
    page.setDefaultNavigationTimeout(120_000)
    await fn(page)
  } finally {
    await ctx.close()
  }
}

// ---------------------------------------------------------------------------
// フラグの読み書き（SYSTEM_ADMIN の管理 API）
// ---------------------------------------------------------------------------
async function operatorRequest(
  browser: Browser,
): Promise<{ ctx: BrowserContext; req: APIRequestContext }> {
  const ctx = await browser.newContext({ storageState: await stateOf(browser, OPERATOR) })
  return { ctx, req: ctx.request }
}

async function readFlag(browser: Browser, key: string): Promise<boolean> {
  const { ctx, req } = await operatorRequest(browser)
  try {
    const res = await req.get(`${API}/api/v1/system-admin/feature-flags`)
    expect(res.status(), '管理 API のフラグ一覧').toBe(200)
    const flags = ((await res.json()) as { data: { flagKey: string; isEnabled: boolean }[] }).data
    const flag = flags.find((f) => f.flagKey === key)
    expect(flag, `${key} の行が DB にある`).toBeDefined()
    return flag!.isEnabled
  } finally {
    await ctx.close()
  }
}

async function writeFlag(browser: Browser, key: string, enabled: boolean): Promise<void> {
  const { ctx, req } = await operatorRequest(browser)
  try {
    const res = await req.put(`${API}/api/v1/system-admin/feature-flags/${key}`, {
      data: { isEnabled: enabled },
    })
    expect(res.status(), `${key} を ${enabled} に更新`).toBe(200)
  } finally {
    await ctx.close()
  }
}

/** 公開 API（匿名）の閉鎖キー。 */
async function publicClosureEnabled(request: APIRequestContext): Promise<boolean> {
  const res = await request.get(`${API}${PUBLIC_FLAGS_PATH}`)
  expect(res.status()).toBe(200)
  const data = ((await res.json()) as { data: { flagKey: string; enabled: boolean }[] }).data
  return data.find((f) => f.flagKey === CLOSURE_KEY)?.enabled === true
}

/** ブラウザと同じく HTML を要求する（Accept なしだと Nuxt はエラーを JSON で返す）。 */
function getHtml(request: APIRequestContext, path: string) {
  return request.get(path, { headers: { Accept: 'text/html' }, maxRedirects: 0 })
}

/** FE サーバー middleware の 5 秒キャッシュが切り替わり、/pricing の HTTP 応答が期待値になるまで待つ。 */
async function waitForSsrClosure(request: APIRequestContext, expected: 404 | 200): Promise<void> {
  await expect
    .poll(async () => (await getHtml(request, '/pricing')).status(), {
      message: `FE サーバーの閉鎖判定が切り替わる（/pricing が ${expected}）`,
      timeout: 60_000,
      intervals: [1_000, 2_000],
    })
    .toBe(expected)
}

// ---------------------------------------------------------------------------
// 判定
// ---------------------------------------------------------------------------
/** HTML の #__nuxt 内（アプリの描画部分）の data-testid を抜き出す。 */
function appTestIds(html: string): string[] {
  const start = html.indexOf('<div id="__nuxt">')
  const end = html.indexOf('<div id="teleports">')
  expect(start, '#__nuxt がある').toBeGreaterThanOrEqual(0)
  const app = html
    .slice(start, end > start ? end : undefined)
    .replace(/<script[\s\S]*?<\/script>/g, '')
  return [...app.matchAll(/data-testid="([^"]+)"/g)].map((m) => m[1]!)
}

/** HTTP 応答が閉鎖（404・閉鎖文言・閉鎖表示以外の枠なし）であること。 */
async function expectClosedHtml(request: APIRequestContext, path: string): Promise<void> {
  const res = await getHtml(request, path)
  expect(res.status(), `${path} は HTTP 404`).toBe(404)
  const html = await res.text()
  const ids = appTestIds(html)
  expect(ids, `${path} は閉鎖表示`).toContain('error-page-feature-disabled')
  expect(
    ids.filter((id) => !ERROR_PAGE_TESTIDS.has(id)),
    `${path} の HTML に閉鎖表示以外の画面の枠が出ていない`,
  ).toEqual([])
  expect(html).toContain(CLOSED_TITLE)
  expect(html).toContain(CLOSED_MESSAGE)
}

/** HTTP 応答が範囲内として従来どおり（200・閉鎖表示でない）であること。 */
async function expectOpenHtml(request: APIRequestContext, path: string): Promise<void> {
  const res = await getHtml(request, path)
  expect(res.status(), `${path} は HTTP 200`).toBe(200)
  const ids = appTestIds(await res.text())
  expect(ids, `${path} は閉鎖表示でもエラー表示でもない`).not.toContain('error-page')
}

/** ブラウザ上で閉鎖表示（ログイン画面にも /dashboard にも飛ばず、アプリの枠なし）であること。 */
async function expectClosedInBrowser(page: Page, path: string): Promise<void> {
  const expectedPath = new URL(path, 'http://x').pathname
  await expect(page.getByTestId('error-page-feature-disabled')).toBeAttached()
  await expect(page.getByTestId('error-page-title')).toHaveText(CLOSED_TITLE)
  await expect(page.getByTestId('error-page-description')).toHaveText(CLOSED_MESSAGE)
  await expect(page.getByTestId('error-page-home')).toBeVisible()
  expect(new URL(page.url()).pathname, 'URL はそのまま（/login・/dashboard へ飛ばない）').toBe(
    expectedPath,
  )
  // 全画面の閉鎖表示: アプリのサイドバー・チームのヘッダーは残さない。
  await expect(page.locator('a[href="/dashboard"]')).toHaveCount(0)
  await expect(page.locator(`a[href^="/teams/"]`)).toHaveCount(0)
}

async function gotoAndExpectClosed(page: Page, path: string): Promise<void> {
  const errors: string[] = []
  page.on('pageerror', (e) => errors.push(String(e)))
  const res = await page.goto(path, { waitUntil: 'domcontentloaded' })
  expect(res?.status(), `${path} の直打ちは HTTP 404`).toBe(404)
  const nav = watchNavigations(page)
  await waitForHydration(page)
  await expectClosedInBrowser(page, path)
  // ハイドレーション後のクライアント判定で別画面へ流れない（通信が落ち着くまで /login・/dashboard を要求せず、
  // URL も動かない）。
  await expectNoNavigationAway(page, nav, path)
  expect(errors, '画面がクラッシュしていない').toEqual([])
}

/**
 * Nuxt のハイドレーション完了（`nuxtApp.isHydrating === false`）を待つ。
 * SPA 内遷移の検証は「表示し終えたページからの遷移」に揃えるため、クリック前にこれを待つ
 * （ハイドレーション中のクリックは別のテストで踏む）。
 */
async function waitForNuxtReady(page: Page): Promise<void> {
  await waitForHydration(page)
  await page.waitForFunction(
    () => {
      const el = document.querySelector('#__nuxt') as
        | (Element & {
            __vue_app__?: { config: { globalProperties: { $nuxt?: { isHydrating?: boolean } } } }
          })
        | null
      return el?.__vue_app__?.config.globalProperties.$nuxt?.isHydrating === false
    },
    undefined,
    { timeout: 60_000 },
  )
}

/**
 * 監視開始後のページ遷移を記録する。/login・/dashboard への要求（文書・データとも）と、
 * メインフレームの URL 変化（history API による同一文書の遷移を含む）。
 */
function watchNavigations(page: Page): { requests: () => string[]; urls: () => string[] } {
  const requests: string[] = []
  const urls: string[] = []
  page.on('request', (r) => {
    // BE の API は /api/ 配下なので、ここに掛かるのは FE の画面（文書・ペイロード）への要求だけ。
    const { pathname } = new URL(r.url())
    if (/^\/(login|dashboard)(\/|$)/.test(pathname)) requests.push(pathname)
  })
  page.on('framenavigated', (f) => {
    if (f === page.mainFrame()) urls.push(new URL(f.url()).pathname)
  })
  return { requests: () => [...requests], urls: () => [...urls] }
}

/**
 * 否定の確認（固定時間の待機の代わり）: 通信が落ち着くまで待ち、その間に /login・/dashboard を要求せず、
 * URL が path から動いていないこと。
 */
async function expectNoNavigationAway(
  page: Page,
  nav: ReturnType<typeof watchNavigations>,
  path: string,
): Promise<void> {
  const expectedPath = new URL(path, 'http://x').pathname
  await page.waitForLoadState('networkidle')
  expect(nav.requests(), '/login・/dashboard を要求しない').toEqual([])
  expect(
    nav.urls().filter((u) => u !== expectedPath),
    `URL が ${expectedPath} から動かない`,
  ).toEqual([])
  expect(new URL(page.url()).pathname).toBe(expectedPath)
}

/**
 * SPA 内遷移（クライアント遷移）で path へ移る。
 *
 * 閉鎖中は範囲内ページに範囲外ページへのリンクが無い（A4-2 T7: トップの料金リンクも隠す）ので、画面上のリンクに頼らず
 * Nuxt のルーターへ直接 push する（先例: join-request-roles.spec.ts・cmp-261012-2343-admin-guard.real.spec.ts）。
 * NuxtLink のクリックも同じ router.push を通るため、検証する経路（クライアント middleware）は変わらない。
 * ルーターが取れなければ例外にして明示的に失敗させる（無言の no-op にしない）。
 * 閉鎖は middleware の fatal エラーで遷移を中断するので push の完了は待たず、閉鎖表示を expectClosedInBrowser で待つ。
 */
async function spaNavigate(page: Page, path: string): Promise<void> {
  await page.evaluate((to) => {
    type Router = { push: (p: string) => Promise<unknown> }
    const el = document.querySelector('#__nuxt') as
      | (Element & { __vue_app__?: { config: { globalProperties: { $router?: Router } } } })
      | null
    const router = el?.__vue_app__?.config.globalProperties.$router
    if (!router) throw new Error('Nuxt の $router を取得できない')
    void router.push(to)
  }, path)
}

/** ブラウザから公開フラグ API への要求を数える。 */
function countPublicFlagRequests(page: Page): () => number {
  let n = 0
  page.on('request', (r) => {
    if (new URL(r.url()).pathname === PUBLIC_FLAGS_PATH) n += 1
  })
  return () => n
}

// ---------------------------------------------------------------------------
// 開始時・終了時のフラグ（開始前の値を覚えて戻す）
// ---------------------------------------------------------------------------
let originalClosure: boolean | null = null
let originalMatching: boolean | null = null

test.beforeAll(async ({ browser, request }) => {
  originalClosure = await readFlag(browser, CLOSURE_KEY)
  originalMatching = await readFlag(browser, MATCHING_KEY)
  if (originalClosure) await writeFlag(browser, CLOSURE_KEY, false)
  if (!originalMatching) await writeFlag(browser, MATCHING_KEY, true)
  expect(await publicClosureEnabled(request), '公開 API で閉鎖中').toBe(false)
  await waitForSsrClosure(request, 404)
})

/**
 * 後始末の各手順を最後まで走らせる。1 つが失敗してもほかの手順（とくに閉鎖キーの復元）を止めず、
 * 失敗はすべて集めて最後にまとめて投げる（握りつぶさず、テストとしては赤にする）。
 */
async function runCleanupSteps(steps: { name: string; run: () => Promise<void> }[]): Promise<void> {
  const failures: string[] = []
  for (const step of steps) {
    try {
      await step.run()
    } catch (error) {
      failures.push(`${step.name}: ${error instanceof Error ? error.message : String(error)}`)
    }
  }
  if (failures.length > 0) {
    throw new Error(`後始末に失敗した手順があります（${failures.length} 件）:\n${failures.join('\n')}`)
  }
}

test.afterAll(async ({ browser, request }) => {
  // 機能別キーの復元が失敗しても閉鎖キーは必ず戻す（finally）。失敗は集めて最後に投げる。
  const original = originalClosure
  try {
    await runCleanupSteps(
      originalMatching === null
        ? []
        : [{ name: `${MATCHING_KEY} を開始前へ戻す`, run: () => writeFlag(browser, MATCHING_KEY, originalMatching!) }],
    )
  } finally {
    if (original !== null) {
      await writeFlag(browser, CLOSURE_KEY, original)
      await waitForSsrClosure(request, original ? 200 : 404)
    }
  }
})

// ---------------------------------------------------------------------------
test.describe('前提', () => {
  test('他テナントの slug は実在し閲覧者は非所属、存在しない slug は 404（ラベルだけを信じない）', async ({
    browser,
  }) => {
    for (const account of [TEAM_ADMIN, MEMBER]) {
      await withPage(browser, account, async (page) => {
        const teams = (
          (await (await page.request.get(`${API}/api/v1/me/teams`)).json()) as {
            data: { slug?: string }[]
          }
        ).data
        const slugs = teams.map((t) => t.slug)
        expect(slugs, `${account.label} は ${OWN_TEAM} に所属`).toContain(OWN_TEAM)
        expect(slugs, `${account.label} は ${OTHER_TEAM} に非所属`).not.toContain(OTHER_TEAM)
        expect((await page.request.get(`${API}/api/v1/teams/${MISSING_TEAM}`)).status()).toBe(404)
      })
    }
    // 他テナントのチームは匿名でも実在が分かる公開チーム（404 ではない）
    await withPage(browser, null, async (page) => {
      expect((await page.request.get(`${API}/api/v1/teams/${OTHER_TEAM}`)).status()).not.toBe(404)
    })
    // 権限の別: e2e-admin は ADMIN、e2e-user は MEMBER
    for (const [account, role] of [
      [TEAM_ADMIN, 'ADMIN'],
      [MEMBER, 'MEMBER'],
    ] as const) {
      await withPage(browser, account, async (page) => {
        const perm = (await (
          await page.request.get(`${API}/api/v1/teams/${OWN_TEAM}/me/permissions`)
        ).json()) as {
          data?: { roleName?: string }
        }
        expect(perm.data?.roleName, `${account.label} の実ロール`).toBe(role)
      })
    }
  })
})

test.describe('AC-10 閉鎖中の HTTP 応答は 404＋閉鎖文言で、範囲外画面の枠を出さない', () => {
  for (const path of [
    '/pricing',
    '/PRICING',
    '/features/shift',
    `/teams/${OWN_TEAM}/shifts`,
    '/jobs',
    '/market',
  ]) {
    test(path, async ({ request }) => {
      await expectClosedHtml(request, path)
    })
  }
})

test.describe('AC-11 閉鎖中でも範囲内のページは 200 で従来どおり', () => {
  for (const path of [
    '/',
    '/features/team',
    '/features/calendar',
    '/use-cases/school',
    `/teams/${OWN_TEAM}`,
  ]) {
    test(path, async ({ request }) => {
      await expectOpenHtml(request, path)
    })
  }

  test(`ブラウザ: チーム管理者が /teams/${OWN_TEAM} を開くとチームページ（閉鎖表示でない）`, async ({
    browser,
  }) => {
    await withPage(browser, TEAM_ADMIN, async (page) => {
      const res = await page.goto(`/teams/${OWN_TEAM}`, { waitUntil: 'domcontentloaded' })
      expect(res?.status()).toBe(200)
      await waitForHydration(page)
      await expect(page.locator(`a[href="/teams/${OWN_TEAM}/members"]`).first()).toBeVisible()
      await expect(page.getByTestId('error-page')).toHaveCount(0)
    })
  })
})

test.describe('AC-9 URL 直打ちの閉鎖表示はロール・slug を問わず同一（未ログインでもログインさせない）', () => {
  const cases: { viewer: Account | null; paths: string[] }[] = [
    { viewer: null, paths: ['/pricing', `/teams/${OWN_TEAM}/shifts`, '/jobs', '/my/shift'] },
    { viewer: TEAM_ADMIN, paths: [`/teams/${OWN_TEAM}/shifts`, '/jobs', '/pricing'] },
    {
      viewer: MEMBER,
      paths: [
        `/teams/${OWN_TEAM}/shifts`,
        `/teams/${OTHER_TEAM}/shifts`,
        `/teams/${MISSING_TEAM}/shifts`,
        '/jobs',
      ],
    },
    {
      viewer: OPERATOR,
      paths: [`/teams/${OWN_TEAM}/shifts`, '/jobs', '/system-admin/billing', '/PRICING'],
    },
  ]
  for (const { viewer, paths } of cases) {
    for (const path of paths) {
      test(`${viewer?.label ?? '未ログイン'} ${path}`, async ({ browser }) => {
        await withPage(browser, viewer, async (page) => {
          await gotoAndExpectClosed(page, path)
        })
      })
    }
  }
})

test.describe('AC-13 SPA 内遷移でも閉鎖し、公開フラグの取得は 1 セッション 1 回（SSR 引き継ぎなら 0 回）', () => {
  test('未ログイン: トップから /pricing へ SPA 内遷移 → 閉鎖、戻る → トップ、再度 → 閉鎖、SSR 引き継ぎで取得は 0 回', async ({
    browser,
  }) => {
    await withPage(browser, null, async (page) => {
      const count = countPublicFlagRequests(page)
      const res = await page.goto('/', { waitUntil: 'domcontentloaded' })
      expect(res?.status()).toBe(200)
      await waitForNuxtReady(page)
      expect(count(), '範囲内ページの表示では取得しない').toBe(0)
      // A4-2 T7: 閉鎖中のトップには料金ページへのリンクを出さない。
      await expect(page.getByTestId('error-page')).toHaveCount(0)
      await expect(page.locator('a[href="/pricing"]'), '閉鎖中のトップに料金リンクが無い').toHaveCount(0)

      await spaNavigate(page, '/pricing')
      await expectClosedInBrowser(page, '/pricing')
      // A4-2 T1: トップの SSR で閉鎖状態（確定値）を引き継いでいるので、範囲外への SPA 内遷移でも取り直さない。
      expect(count(), 'SSR で引き継いだ確定値で判定し、ブラウザからは取得しない').toBe(0)

      // ブラウザの「戻る」→ トップ（範囲内）→ もう一度リンクから → 閉鎖、取り直さない
      await page.goBack()
      await expect(page).toHaveURL(/\/$/)
      await expect(page.getByTestId('error-page')).toHaveCount(0)
      await waitForNuxtReady(page)
      await spaNavigate(page, '/pricing')
      await expectClosedInBrowser(page, '/pricing')
      expect(count(), '同じセッションでは取り直さない').toBe(0)
    })
  })

  // SPA 内遷移の閉鎖で URL と画面をそろえる（T5 で根治。`~/utils/closedRouteUrl`・error.vue の閉鎖表示の「ホームへ戻る」）。
  // Nuxt はクライアント middleware の fatal エラーで遷移を中断し、ルーターの現在地は遷移元のまま残る。その状態でも
  // 閉鎖表示中の URL は閉鎖したページを指し、「ホームへ戻る」で画面と URL がそろってホームへ移ること。
  test('未ログイン: トップから SPA 内遷移で閉鎖 →「ホームへ戻る」で URL も / に戻り、「進む」でも URL が /pricing になる', async ({
    browser,
  }) => {
    await withPage(browser, null, async (page) => {
      await page.goto('/', { waitUntil: 'domcontentloaded' })
      await waitForNuxtReady(page)
      await spaNavigate(page, '/pricing')
      await expectClosedInBrowser(page, '/pricing')
      await page.getByTestId('error-page-home').click()
      await expect(page.getByTestId('error-page')).toHaveCount(0)
      await expect(page).toHaveURL(/\/$/)

      await waitForNuxtReady(page)
      await spaNavigate(page, '/pricing')
      await expectClosedInBrowser(page, '/pricing')
      // 戻る → トップが表示されてから進む（vue-router は巻き戻すが、keeper が URL を /pricing へ戻す）
      await page.goBack()
      await expect(page).toHaveURL(/\/$/)
      await expect(page.getByTestId('error-page')).toHaveCount(0)
      await waitForNuxtReady(page)
      const lengthBefore = await page.evaluate(() => history.length)
      const nav = watchNavigations(page)
      await page.goForward()
      await expectClosedInBrowser(page, '/pricing')
      // vue-router の巻き戻し（go(-1)）と keeper の戻し直し（go(+1)）が済んでも /pricing のまま
      await page.waitForLoadState('networkidle')
      expect(nav.requests(), '/login・/dashboard を要求しない').toEqual([])
      await expectClosedInBrowser(page, '/pricing')

      // もう一度「戻る」→ トップ。閉鎖表示は消え、履歴は増えていない（keeper は push しない）
      await page.goBack()
      await expect(page).toHaveURL(/\/$/)
      await expect(page.getByTestId('error-page')).toHaveCount(0)
      expect(await page.evaluate(() => history.length), '履歴の長さが増えていない').toBe(
        lengthBefore,
      )
    })
  })

  // 直打ち（初回ナビゲーション）の閉鎖では URL を積まない。クエリに %20 があっても（vue-router は + に正規化する）
  // 「戻る」1 回で直前のページへ出られる。
  test('未ログイン: %20 を含むクエリ付きで直打ち → 閉鎖、「戻る」1 回でトップへ戻れる', async ({
    browser,
  }) => {
    await withPage(browser, null, async (page) => {
      await page.goto('/', { waitUntil: 'domcontentloaded' })
      await waitForNuxtReady(page)
      const lengthBefore = await page.evaluate(() => history.length)
      await gotoAndExpectClosed(page, '/pricing?ref=a%20b')
      await waitForNuxtReady(page)
      expect(
        await page.evaluate(() => history.length),
        '直打ちで積まれるのはブラウザの 1 件だけ（keeper は積まない）',
      ).toBe(lengthBefore + 1)
      await page.goBack()
      await expect(page).toHaveURL(/\/$/)
      await expect(page.getByTestId('error-page')).toHaveCount(0)
    })
  })

  test('一般メンバー: ダッシュボードから SPA 内遷移で閉鎖 →「ホームへ戻る」で URL もダッシュボードに戻る', async ({
    browser,
  }) => {
    await withPage(browser, MEMBER, async (page) => {
      await page.goto('/dashboard', { waitUntil: 'domcontentloaded' })
      await waitForNuxtReady(page)
      await expect(page.locator('a[href="/dashboard"]').first()).toBeVisible()
      // A4-2: 閉鎖中はサイドバーに範囲外（/jobs）への項目を出さない。
      await expect(page.locator('a[href="/jobs"]')).toHaveCount(0)
      await spaNavigate(page, '/jobs')
      await expectClosedInBrowser(page, '/jobs')
      await page.getByTestId('error-page-home').click()
      await expect(page.getByTestId('error-page')).toHaveCount(0)
      await expect(page).toHaveURL(/\/dashboard$/)
      await expect(page.locator('a[href="/dashboard"]').first()).toBeVisible()
      await expect(page.locator('a[href="/jobs"]')).toHaveCount(0)
    })
  })

  test('一般メンバー: ハイドレーション完了を待たずにルーターで範囲外へ → 閉鎖表示中の URL は /jobs', async ({
    browser,
  }) => {
    await withPage(browser, MEMBER, async (page) => {
      await page.goto('/dashboard', { waitUntil: 'domcontentloaded' })
      // Vue のマウント直後（Suspense 解決前 = nuxtApp.isHydrating が true の間）に遷移する。
      // Nuxt の pushErroredRoute はこの間 URL を書き換えないので、keeper が積む。
      // 閉鎖中はサイドバーに /jobs の項目が無い（A4-2）ので、NuxtLink のクリックと同じ router.push で起こす。
      await waitForHydration(page)
      const lengthBefore = await page.evaluate(() => history.length)
      const documentRequests: string[] = []
      page.on('request', (r) => {
        if (r.resourceType() === 'document') documentRequests.push(new URL(r.url()).pathname)
      })
      await spaNavigate(page, '/jobs')
      await expectClosedInBrowser(page, '/jobs')
      await page.waitForLoadState('networkidle')
      // SPA 内の遷移で閉鎖した（ページ全体の再読み込み＝/jobs の HTTP 404 応答ではない）
      expect(documentRequests, 'ドキュメント要求が出ていない').toEqual([])
      expect(await page.evaluate(() => history.length), '閉鎖した URL を 1 つだけ積む').toBe(
        lengthBefore + 1,
      )
    })
  })

  test('一般メンバー: ダッシュボードから範囲外（/jobs・/market）へ SPA 内遷移 → 閉鎖、SSR 引き継ぎで取得は 0 回', async ({
    browser,
  }) => {
    await withPage(browser, MEMBER, async (page) => {
      const count = countPublicFlagRequests(page)
      await page.goto('/dashboard', { waitUntil: 'domcontentloaded' })
      await waitForNuxtReady(page)
      await expect(page.locator('a[href="/dashboard"]').first()).toBeVisible()
      // A4-2: 閉鎖中はサイドバーに範囲外（/jobs・/market）への項目を出さない。
      await expect(page.locator('a[href="/jobs"]')).toHaveCount(0)
      await expect(page.locator('a[href="/market"]')).toHaveCount(0)
      expect(count()).toBe(0)

      await spaNavigate(page, '/jobs')
      await expectClosedInBrowser(page, '/jobs')
      expect(count(), 'SSR で引き継いだ確定値で判定し、ブラウザからは取得しない').toBe(0)

      // ブラウザの「戻る」→ ダッシュボード → 同じセッションで別の範囲外へ → 閉鎖、取り直さない
      await page.goBack()
      await expect(page).toHaveURL(/\/dashboard$/)
      await expect(page.getByTestId('error-page')).toHaveCount(0)
      await waitForNuxtReady(page)
      await spaNavigate(page, '/market')
      await expectClosedInBrowser(page, '/market')
      expect(count(), '同じセッションでは取り直さない').toBe(0)
    })
  })
})

test.describe('AC-12 閉鎖キーを開くと、機能別キーとの AND で従来どおり', () => {
  test('閉鎖キー ON: 範囲外ページは表示、SSR で引き継いだ閉鎖状態は取り直さない（0 回）', async ({
    browser,
    request,
  }) => {
    await writeFlag(browser, CLOSURE_KEY, true)
    expect(await publicClosureEnabled(request), '公開 API に直後に反映').toBe(true)
    await waitForSsrClosure(request, 200)

    await withPage(browser, null, async (page) => {
      const count = countPublicFlagRequests(page)
      const res = await page.goto('/pricing', { waitUntil: 'domcontentloaded' })
      expect(res?.status()).toBe(200)
      const nav = watchNavigations(page)
      await waitForHydration(page)
      await expectNoNavigationAway(page, nav, '/pricing')
      await expect(page.getByTestId('error-page')).toHaveCount(0)
      expect(count(), 'SSR で取得した閉鎖状態を引き継ぐのでブラウザからは取得しない').toBe(0)
    })
  })

  test('閉鎖キー ON・機能別キー ON: /jobs を表示する', async ({ browser }) => {
    await withPage(browser, MEMBER, async (page) => {
      await page.goto('/jobs', { waitUntil: 'domcontentloaded' })
      const nav = watchNavigations(page)
      await waitForHydration(page)
      await expectNoNavigationAway(page, nav, '/jobs')
      await expect(page.getByTestId('error-page')).toHaveCount(0)
      await expect(page.locator('.p-toast-message').filter({ hasText: BLOCKED_TOAST })).toHaveCount(
        0,
      )
    })
  })

  test('閉鎖キー ON・機能別キー OFF: /jobs は従来どおりトースト＋/dashboard', async ({
    browser,
  }) => {
    await writeFlag(browser, MATCHING_KEY, false)
    await withPage(browser, MEMBER, async (page) => {
      await page.goto('/jobs', { waitUntil: 'domcontentloaded' })
      await expect(page).toHaveURL(/\/dashboard$/, { timeout: 60_000 })
      await expect(
        page.locator('.p-toast-message').filter({ hasText: BLOCKED_TOAST }),
      ).toBeVisible()
      await expect(page.getByTestId('error-page')).toHaveCount(0)
    })
    await writeFlag(browser, MATCHING_KEY, true)
  })

  test('閉鎖キーを戻すと再び閉鎖（数秒で反映）', async ({ browser, request }) => {
    await writeFlag(browser, CLOSURE_KEY, false)
    await waitForSsrClosure(request, 404)
    await expectClosedHtml(request, '/jobs')
  })
})
