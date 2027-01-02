import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { expect, test, type BrowserContext, type Locator, type Page } from '@playwright/test'
import { waitForHydration } from './helpers/wait'
import { mockExtendedScopeOpen } from './helpers/feature-flags'
// 閉鎖先の判定は、実装と同じ生成定数（正本 scope-out-routes.txt から生成）と判定関数をそのまま使う。
// パターンをこの spec に手書きで写すと、閉鎖表が変わったときに番人だけが古いままになるため。
import type { components } from '../../app/types/generated'
import { GATE_ROUTE_MAP, matchesExtendedScopeClosure } from '../../app/constants/featureGates'

/**
 * 先行リリースの動的番人（戦役 CMP-261201-2347・陣 A4-2 T8）。
 *
 * 静的番人（`docs/features/early_release/scripts/scope_in_closed_links.py`）はソースの文字列を見るので、
 * 名前付きルート・別ファイルの定数・props で受けた基底パス・テキスト補間で作る遷移先を取りこぼす。
 * ここでは範囲内の代表画面を実際に描画し、描画後の `a[href]` を見る。
 *
 * 検証（受け入れ条件 AC-1・AC-2・AC-4）:
 *  1. 閉鎖中（公開フラグ API が閉鎖キー OFF を返す）: 閉鎖先を指す `a[href]` が 0 件。
 *  2. 開放中（`mockExtendedScopeOpen`）: 従来の範囲外リンクを出していた画面では、その閉鎖先リンクが出る。
 *     判定が常に隠すだけの壊れ方（閉鎖中も開放中も出ない）を検出する。
 *  3. 公開フラグ API の失敗（500）: 閉鎖中と同じく 0 件（fail-closed）。
 *
 * 画面が空のまま 0 件になる偽の緑を防ぐため、どの状態でも画面固有の要素（`ready`。`<main>` 内の見出し・data-testid・
 * 画面本体のリンク）が描かれ、範囲内リンク（`inScope`）が `<main>` 内に出ていることを先に待つ。共通ナビのリンクは根拠にしない。機能別キー（GATE_ROUTE_MAP）は全て ON にして、隠れる原因を閉鎖キーだけに絞る。
 *
 * SSR 側の閉鎖状態取得（Nitro middleware が BE の公開フラグ API を叩く）は BE が無いので失敗し、`unknown`（隠す側）で
 * 描画される。クライアントが `app:mounted` 後にブラウザ経由で取り直すので、その取得をここのモックが決める。
 * 公開チーム・公開組織ページは SSR が BE を直接叩く（page.route で傍受できない）うえ、閉鎖先の出し分けが
 * リンクでなくタブ・節なので、この巡回の対象にせず単体テスト（`public-pages-closure.spec.ts`）に任せる。
 *
 * 陣 A4-5 T11 で、リンクでない範囲外部品の代表画面を足した（陣立て書 §5.3・AC-9）:
 *  - LP（`/`・`/product`・`/use-cases/school`。未ログイン）: 閉鎖中・取得失敗は閉鎖先への `a[href]` が 0 件で、
 *    工事中の札（`under-construction-badge`）が 1 件以上。開放中は札 0 件で閉鎖先リンクが出る。SSR（unknown）の HTML には
 *    札が出て、クライアントの取得が開放を返すと再読込なしで札が消える（AC-8p）。LP は `<main>` を持たないので文書全体を見る。
 *  - `/settings/seals`: 閉鎖中も描画されてプレビューと再生成が出る。既定・押印履歴のタブは無く、範囲外の印鑑 API
 *    （既定・個別取得・押印履歴・運営の一括操作）を要求しない。開放中はタブが出て既定・押印履歴を取りに行く（対照）。
 *  - `/activities/{id}`（添付 2 件）: どの状態でも添付名が出て、添付は活動記録の口（一括 1 本・download-url）だけを呼び、
 *    汎用のファイル共有 API（`/api/v1/files`）を 1 本も要求しない。
 *
 * 陣 A4-7 T10（S17。CMP-261217-2355）で、管理・案内の画面の直打ちを足した:
 *  - 機能設定（チーム・組織の `/modules`）・ご利用ガイド（`/guide`）・通知設定（`/settings/notifications`）・
 *    ダッシュボード（`/dashboard`）・組織の翻訳管理（`/organizations/{slug}/translations`。範囲外にした画面）。
 *  - 状態は開放・閉鎖・取得失敗に加え、「BE は開放・FE は失敗」（GET の応答は表示版 `OPEN` の開放版なのに、
 *    FE の公開フラグの取得だけが失敗する）。範囲の絞り込みは BE が持つので、BE の一覧はそのまま表示し、
 *    FE 側の出し分け（有料の案内・容量カード・翻訳管理の画面）は閉鎖側に倒れることを確かめる。
 *
 * 陣 A4-7 T15（マスター裁可 2026-12-30）で、ご利用ガイドの容量の問い・導線・使用量 API を開放のときだけにし、
 * 設定のストレージ画面（`/settings/storage`。範囲外にした画面）の直打ちを足した。
 */

test.use({ storageState: { cookies: [], origins: [] } })

test.beforeEach(async ({ context, baseURL }) => {
  if (!baseURL) return

  // Nuxt 4 の開発用エラー通知は SSE 接続を維持する。アプリの通信が落ち着くまで待てるよう、
  // このテストでは同一オリジンのエラー通知ストリームだけを HTTP 204 で終了させる。
  const errorEvents = new URL('/__nuxt_dev__/error/events', baseURL)
  await context.route(
    url => url.origin === errorEvents.origin && url.pathname === errorEvents.pathname,
    route => route.fulfill({ status: 204 }),
  )
})

type ClosureMode = 'open' | 'closed' | 'fail'

interface PatrolScreen {
  /** 巡回する画面のパス。 */
  path: string
  /** 診断メッセージ用の画面名。 */
  name: string
  /** SYSTEM_ADMIN で入る画面。 */
  systemAdmin?: boolean
  /**
   * 画面本体が描画されたことを示す、その画面固有の要素（`<main>` の中の見出し・data-testid）。
   * 共通ナビ（グローバルサイドバー）だけが残って画面本体が描かれていない状態を、3 状態とも合格にしないため。
   */
  ready: (page: Page) => Locator
  /** どの状態でも `<main>` の中に描かれているべき範囲内リンク（画面本体のリンク）。 */
  inScope: string[]
  /** 開放中に `<main>` の中へ出るべき閉鎖先リンク（従来から出していたもの。根拠は各行のコメント）。 */
  openLinks: string[]
  /** `openLinks` が空の画面について、画面固有の閉鎖先 `a[href]` を作れない理由。 */
  noOpenLinksReason?: string
}

const heading = (name: string) => (page: Page) => page.locator('main').getByRole('heading', { level: 1, name })
const mainLink = (href: string) => (page: Page) => page.locator(`main a[href="${href}"]`).first()
const testId = (id: string) => (page: Page) => page.locator('main').getByTestId(id).first()

const SCREENS: PatrolScreen[] = [
  // マイページのカード（pages/my/index.vue の filterAvailable）。
  {
    path: '/my', name: 'マイページ', ready: heading('マイページ'),
    inScope: ['/my/join-requests', '/my/projects'], openLinks: ['/my/charts', '/my/reservations', '/my/onboarding'],
  },
  // 設定ハブ（pages/settings/index.vue の filterAvailable。牧場の入口）。
  { path: '/settings', name: '設定ハブ', ready: heading('設定'), inScope: ['/settings/account'], openLinks: ['/my/ranch'] },
  // カレンダー: 閉鎖先への遷移（振り返り）は予定データのクリックで router.push するだけで、`a[href]` が無い。
  {
    path: '/calendar', name: 'カレンダー', ready: testId('calendar-body'), inScope: [], openLinks: [],
    noOpenLinksReason: '画面固有の閉鎖先 a[href] が無い（振り返りへの遷移はクリックハンドラ。判定は単体テストが担う）',
  },
  // ヘルプ Q&A のチュートリアル誘導バナー（pages/help/qa.vue の isRouteAvailable）。
  { path: '/help/qa', name: 'ヘルプ Q&A', ready: heading('よくある質問（Q&A）'), inScope: [], openLinks: ['/my/onboarding'] },
  // ソーシャルプロフィールのフォロワー・フォロー中（GuardedLink）。
  { path: '/social/yamada', name: 'ソーシャルプロフィール', ready: heading('山田'), inScope: [], openLinks: ['/users/1/followers', '/users/1/following'] },
  // チーム詳細のタブ（pages/teams/[slug].vue の filterAvailable。サポーター・予約）とヘッダーの課金導線。
  {
    path: '/teams/midori', name: 'チーム詳細', ready: mainLink('/teams/midori/members'),
    inScope: ['/teams/midori/members', '/teams/midori/info'],
    openLinks: ['/teams/midori/supporters', '/teams/midori/reservations', '/teams/midori/settings/billing'],
  },
  // チーム管理系の画面（情報タブ。管理者のタブ群が並ぶ）。
  {
    path: '/teams/midori/info', name: 'チーム情報', ready: mainLink('/teams/midori/members'),
    inScope: ['/teams/midori/members', '/teams/midori/modules'],
    openLinks: ['/teams/midori/supporters', '/teams/midori/reservations'],
  },
  // 組織詳細のタブ（pages/organizations/[slug].vue。サポーター）。
  {
    path: '/organizations/org1', name: '組織詳細', ready: mainLink('/organizations/org1/members'),
    inScope: ['/organizations/org1/members', '/organizations/org1/info'],
    openLinks: ['/organizations/org1/supporters'],
  },
  {
    path: '/organizations/org1/info', name: '組織情報', ready: mainLink('/organizations/org1/members'),
    inScope: ['/organizations/org1/members', '/organizations/org1/modules'],
    openLinks: ['/organizations/org1/supporters'],
  },
  // 運営コンソールのクイックリンク（SystemAdminQuickLinks の filterAvailable）。広告・課金・通報・村など範囲外が多い。
  {
    path: '/system-admin', name: '運営コンソール', systemAdmin: true, ready: heading('システム管理ダッシュボード'),
    inScope: ['/admin/users', '/admin/feature-flags', '/admin/audit-logs'],
    openLinks: ['/admin/reports', '/admin/advertiser-accounts', '/admin/moderation', '/system-admin/billing'],
  },
  // 管理ダッシュボード: 画面固有の閉鎖先は通報タブ（ボタン）で `a[href]` が無い。
  {
    path: '/admin/dashboard', name: '管理ダッシュボード', systemAdmin: true, ready: heading('管理者ダッシュボード'),
    inScope: ['/teams', '/organizations'], openLinks: [],
    noOpenLinksReason: '画面固有の閉鎖先 a[href] が無い（通報タブはボタン。判定は単体テストが担う）',
  },
  // ダッシュボード（個人ウィジェット群を載せるシェル）。閉鎖先リンクを出すウィジェットはデータ依存で、モックでは作れない。
  {
    path: '/dashboard', name: 'ダッシュボード', ready: testId('scope-carousel'), inScope: ['/notifications'], openLinks: [],
    noOpenLinksReason: '閉鎖先リンクを出すウィジェットは API データ依存で、この巡回のモックでは出せない',
  },
]

const PERMISSIONS = { roleName: 'ADMIN', permissions: [], scopeAdmin: true, scopeAdminOrDeputy: true, canGrant: true }

function fixtures(actor: { id: number }): Record<string, unknown> {
  const reservationModule = [{ moduleSlug: 'reservation', isEnabled: true }]
  return {
    '/api/v1/users/me': actor,
    // 機能別キーは全て ON。隠れる原因を閉鎖キーだけにする。
    '/api/v1/feature-flags': Object.keys(GATE_ROUTE_MAP).map(flagKey => ({ flagKey, enabled: true })),
    '/api/v1/dashboard/todos': { items: [] },
    '/api/v1/social/profiles/handle/yamada': {
      id: 1, userId: actor.id, handle: 'yamada', displayName: '山田', avatarUrl: null, bio: null, isActive: true,
      followerCount: 3, followingCount: 2, createdAt: '2026-01-01T00:00:00Z',
    },
    '/api/v1/teams/midori': {
      id: 'midori', slug: 'midori', numericId: 11, basicInfo: { name: 'みどりチーム' }, location: { template: 'SPORTS' },
      visibility: { visibility: 'PUBLIC', supporterEnabled: true }, metadata: { version: 1 }, timestamps: {},
    },
    '/api/v1/teams/midori/me/permissions': PERMISSIONS,
    '/api/v1/teams/midori/modules': reservationModule,
    '/api/v1/organizations/org1': {
      id: 'org1', slug: 'org1', numericId: 21, basicInfo: { name: 'みどり組織' }, location: {}, hierarchy: {},
      visibility: { visibility: 'PUBLIC', supporterEnabled: true }, metadata: { version: 1 }, timestamps: {},
    },
    '/api/v1/organizations/org1/me/permissions': PERMISSIONS,
    '/api/v1/organizations/org1/modules': reservationModule,
  }
}

/** 公開フラグ API（閉鎖キー）を状態ごとに返す。catch-all（`**\/api/v1/**`）より後に登録して優先させる。 */
async function mockClosure(page: Page, mode: ClosureMode): Promise<void> {
  if (mode === 'open') {
    await mockExtendedScopeOpen(page)
    return
  }
  await page.route('**/api/v1/public/feature-flags', async (route) => {
    if (mode === 'fail') {
      await route.fulfill({ status: 500, json: { error: { code: 'TEST_FLAGS_FAILED', message: 'feature flags unavailable' } } })
      return
    }
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      headers: { 'Cache-Control': 'no-cache' },
      body: JSON.stringify({ data: [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: false }] }),
    })
  })
}

interface OpenOptions {
  path: string
  mode: ClosureMode
  /** ログインした利用者として開く（null は未ログイン。LP は guest ミドルウェアなので未ログインで開く）。 */
  actor: { id: number; systemRole: string | null } | null
  /** 画面固有の応答（パス → data）。共通の fixtures より優先する。 */
  extraFixtures?: Record<string, unknown>
  /**
   * ハイドレーション待ちが時間切れのとき再読込するか（既定 true。helpers/wait の既定どおり）。
   * 再読込の有無そのものを確かめるテスト（AC-8p）では false にし、待ちの再読込で判定が緩まないようにする。
   */
  reloadOnTimeout?: boolean
  /** 応答ヘッダ `X-Extended-Scope-View` を付けるパス → BE が返す表示版。 */
  viewHeaders?: Record<string, 'OPEN' | 'CLOSED'>
  /** `{ data }` で包まずにそのまま返す応答（パス → 本文）。 */
  rawBodies?: Record<string, unknown>
  /** 書き込み（GET 以外）の応答（パス → data）。指定の無いパスは `data: null`。 */
  writeFixtures?: Record<string, unknown>
  /** 応答を保留するパス → 解けたら応答する Promise。 */
  holds?: Record<string, Promise<void>>
}

interface OpenedPage {
  page: Page
  /** ブラウザが要求した API（`METHOD /api/v1/...`。クエリは落とす）。 */
  apiCalls: () => string[]
  /** 応答待ちの公開フラグの要求の数。 */
  pendingFlagRequests: () => number
  /** 最初の文書応答（SSR の HTML）。 */
  ssrHtml: string
  /** 最初の goto を含む、主フレームの文書遷移の回数（goto の前から数える。1 なら再読込していない）。 */
  documentNavigations: () => number
}

async function openPage(context: BrowserContext, options: OpenOptions): Promise<OpenedPage> {
  const page = await context.newPage()
  // 主フレームの文書遷移を goto の前から数える（開放の確定やハイドレーション待ちで起きた再読込も取りこぼさない）。
  // 同一文書内の履歴操作（pushState 等）は Playwright の framenavigated にも出るので、文書の要求で数える。
  let documentNavigations = 0
  page.on('request', (request) => {
    if (request.isNavigationRequest() && request.frame() === page.mainFrame()) documentNavigations += 1
  })
  // 通知の STOMP 接続は外部境界。BE なしで Nuxt へ実接続させない。
  await page.routeWebSocket('**/ws/**', socket => socket.close())
  const actor = options.actor
    ? { id: options.actor.id, email: 'patrol-fixture@example.invalid', fullName: 'Patrol Fixture', systemRole: options.actor.systemRole, timezone: 'Asia/Tokyo' }
    : null
  if (actor) {
    await page.addInitScript((user) => {
      localStorage.setItem('currentUser', JSON.stringify(user))
      localStorage.setItem('tokenExpiresAt', String(Date.now() + 3600000))
    }, actor)
  }
  const base = fixtures(actor ?? { id: 0 })
  // 未ログインでは自分の利用者情報を返さない（ログイン済みと取り違えない）。
  if (!actor) delete base['/api/v1/users/me']
  const known: Record<string, unknown> = { ...base, ...options.extraFixtures }
  const calls: string[] = []
  page.on('request', (request) => {
    const url = new URL(request.url())
    if (url.pathname.startsWith('/api/v1/')) calls.push(`${request.method()} ${url.pathname}`)
  })
  const pendingFlags = new Set<unknown>()
  page.on('request', (request) => {
    if (new URL(request.url()).pathname === '/api/v1/public/feature-flags') pendingFlags.add(request)
  })
  page.on('requestfinished', request => pendingFlags.delete(request))
  page.on('requestfailed', request => pendingFlags.delete(request))
  await page.route('**/api/v1/**', async (route) => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    if (request.method() !== 'GET') {
      await route.fulfill({ json: { data: options.writeFixtures?.[path] ?? null } })
      return
    }
    // 未指定の読み取りは空配列（一覧系の形）。画面固有に必要な形は fixtures で与える。
    const view = options.viewHeaders?.[path]
    const headers: Record<string, string> = view
      ? { 'X-Extended-Scope-View': view, 'Access-Control-Expose-Headers': 'X-Extended-Scope-View' }
      : {}
    const raw = options.rawBodies?.[path]
    await options.holds?.[path]
    await route.fulfill({ headers, json: raw ?? { data: path in known ? known[path] : [] } })
  })
  await mockClosure(page, options.mode)
  const flagsSettled = page.waitForResponse(res => new URL(res.url()).pathname === '/api/v1/public/feature-flags')
  const response = await page.goto(options.path)
  const ssrHtml = (await response?.text()) ?? ''
  await waitForHydration(page, { reloadOnTimeout: options.reloadOnTimeout ?? true })
  await flagsSettled
  return { page, apiCalls: () => [...calls], pendingFlagRequests: () => pendingFlags.size, ssrHtml, documentNavigations: () => documentNavigations }
}

async function openScreen(context: BrowserContext, screen: PatrolScreen, mode: ClosureMode): Promise<Page> {
  const actor = { id: 1, systemRole: screen.systemAdmin ? 'SYSTEM_ADMIN' : null }
  return (await openPage(context, { path: screen.path, mode, actor })).page
}

/**
 * 描画後の `<main>` 内の `a[href]`（自サイトのパスのみ）。クエリ・ハッシュは落とす。
 * 共通ナビ（サイドバー・ヘッダー）は画面ごとの出し分けでなく全画面共通なので数えない（画面本体のリンクだけを見る）。
 */
async function renderedPaths(page: Page, selector = 'main a[href]'): Promise<string[]> {
  const origin = new URL(page.url()).origin
  const hrefs = await page.$$eval(selector, anchors => anchors.map(a => a.getAttribute('href') ?? ''))
  const paths = new Set<string>()
  for (const href of hrefs) {
    const url = new URL(href, page.url())
    if (url.origin === origin) paths.add(url.pathname)
  }
  return [...paths]
}

function closedPaths(paths: string[]): string[] {
  return paths.filter(path => matchesExtendedScopeClosure(path))
}

test.describe('先行リリース動的番人: 範囲内の代表画面に閉鎖先リンクを出さない（CMP-261201-2347 A4-2 T8）', () => {
  for (const screen of SCREENS) {
    test(`${screen.name}（${screen.path}）: 閉鎖中・取得失敗は閉鎖先リンク 0 件、開放中は従来の閉鎖先リンクが出る`, async ({ context }) => {
      // 見ている画面が閉鎖先でない（番人の対象として正しい）ことも確かめる。
      expect(matchesExtendedScopeClosure(screen.path), `${screen.path} は範囲内の画面であること`).toBe(false)
      // 期待する閉鎖先リンクが、生成定数の閉鎖表に実際に当たること（テストの前提が古くなっていないか）。
      for (const link of screen.openLinks) {
        expect(matchesExtendedScopeClosure(link), `${link} は閉鎖先であること（閉鎖表が変わったなら期待を見直す）`).toBe(true)
      }

      // AC-2: 開放中は従来どおり閉鎖先リンクが出る（常に隠すだけの壊れ方を検出する）。
      const open = await openScreen(context, screen, 'open')
      await expect(screen.ready(open), `${screen.path}（open）: 画面本体が描画されること`).toBeVisible()
      await expect.poll(async () => closedPaths(await renderedPaths(open)), { message: `${screen.path}: 開放中に出るべき閉鎖先リンク` })
        .toEqual(expect.arrayContaining(screen.openLinks))
      await expect.poll(() => renderedPaths(open), { message: `${screen.path}: 開放中も範囲内リンクが描かれていること` }).toEqual(expect.arrayContaining(screen.inScope))
      await open.close()

      // AC-1（閉鎖中）と AC-4（取得失敗）: 範囲内リンクが描かれたうえで、閉鎖先リンクが 0 件。
      for (const mode of ['closed', 'fail'] as const) {
        const page = await openScreen(context, screen, mode)
        await expect(screen.ready(page), `${screen.path}（${mode}）: 画面本体が描画されること`).toBeVisible()
        await expect.poll(() => renderedPaths(page), { message: `${screen.path}（${mode}）: 範囲内リンクが描かれるまで待つ` })
          .toEqual(expect.arrayContaining(screen.inScope))
        // 閉鎖状態が反映される猶予（クライアントの取り直し・再描画）を待ってから数える。
        await page.waitForLoadState('networkidle')
        expect(closedPaths(await renderedPaths(page)), `${screen.path}（${mode}）に閉鎖先リンクが出ている`).toEqual([])
        await page.close()
      }
    })
  }
})

// ---------------------------------------------------------------------------
// 陣 A4-5 T11: リンクでない範囲外部品の代表画面（LP の工事中の札・印鑑設定・活動記録の添付）
// ---------------------------------------------------------------------------

const BADGE = 'under-construction-badge'

interface LpScreen {
  path: string
  name: string
  /** 画面本体が描画されたことを示す要素（すべて表示されるまで待つ）。 */
  ready: ((page: Page) => Locator)[]
  /** どの状態でも出ているべき範囲内リンク（LP は <main> を持たないので文書全体の a[href] で見る）。 */
  inScope: string[]
  /** 開放中に出るべき閉鎖先リンク。 */
  openLinks: string[]
}

const LP_SCREENS: LpScreen[] = [
  // 描画完了は機能チップ節の見出しと最後の CTA 節（陣立て書 §5.3）。料金への導線は開放中だけリンクになる。
  {
    path: '/', name: 'LP', inScope: ['/register'], openLinks: ['/pricing'],
    ready: [page => page.locator('#lp-features h2'), page => page.locator('#lp-cta h2')],
  },
  // 8 件のうち範囲内 4 件はリンク、範囲外 4 件は札付き。料金節は閉鎖中も札付きで出る。
  {
    path: '/product', name: '/product', inScope: ['/', '/features/team', '/features/calendar'], openLinks: ['/pricing', '/features/shift'],
    ready: [page => page.locator('h1'), page => page.getByTestId('product-feature-card').nth(7)],
  },
  // 学校の用途ページ: story・chips の範囲外の項目（会費・フォーム・時間割）に札。閉鎖先へのリンクは開放中も無い。
  {
    path: '/use-cases/school', name: '/use-cases/school', inScope: ['/', '/register'], openLinks: [],
    ready: [page => page.locator('h1'), page => page.getByTestId('lp-usecase-chip').first()],
  },
]

async function expectReady(page: Page, ready: ((page: Page) => Locator)[], label: string): Promise<void> {
  for (const locate of ready) await expect(locate(page), `${label}: 画面本体が描画されること`).toBeVisible()
}

test.describe('先行リリース動的番人: LP の範囲外は隠さず工事中の札、閉鎖先リンクは出さない（CMP-261201-2347 A4-5 T11。AC-8l・AC-8p・AC-9）', () => {
  for (const screen of LP_SCREENS) {
    test(`${screen.name}（${screen.path}）: 閉鎖中・取得失敗は札 1 件以上で閉鎖先リンク 0 件、開放中は札 0 件`, async ({ context }) => {
      expect(matchesExtendedScopeClosure(screen.path), `${screen.path} は範囲内の画面であること`).toBe(false)
      for (const link of screen.inScope) expect(matchesExtendedScopeClosure(link), `${link} は範囲内であること`).toBe(false)
      for (const link of screen.openLinks) expect(matchesExtendedScopeClosure(link), `${link} は閉鎖先であること`).toBe(true)

      // AC-8l（閉鎖中・取得失敗）: 範囲内リンクが描かれたうえで、閉鎖先リンク 0 件・札 1 件以上。
      for (const mode of ['closed', 'fail'] as const) {
        const { page } = await openPage(context, { path: screen.path, mode, actor: null })
        await expectReady(page, screen.ready, `${screen.path}（${mode}）`)
        await expect.poll(() => renderedPaths(page, 'a[href]'), { message: `${screen.path}（${mode}）: 範囲内リンクが描かれるまで待つ` })
          .toEqual(expect.arrayContaining(screen.inScope))
        await page.waitForLoadState('networkidle')
        expect(closedPaths(await renderedPaths(page, 'a[href]')), `${screen.path}（${mode}）に閉鎖先リンクが出ている`).toEqual([])
        expect(await page.getByTestId(BADGE).count(), `${screen.path}（${mode}）: 工事中の札が 1 件以上`).toBeGreaterThan(0)
        await page.close()
      }

      // AC-8p（unknown→open）: SSR は BE が無く閉鎖状態を取れない（unknown＝隠す側）ので、SSR の HTML には札が出る。
      // ハイドレーション後にクライアントの取得が開放を返すと、再読込なしで札が消え、閉鎖先リンクが出る。
      // 遷移は openPage が goto の前から数える。最初の goto（1 回）だけを除き、再読込があれば赤にする。
      const open = await openPage(context, { path: screen.path, mode: 'open', actor: null, reloadOnTimeout: false })
      expect(open.ssrHtml, `${screen.path}: SSR（unknown）の HTML に工事中の札が出る`).toContain(`data-testid="${BADGE}"`)
      await expectReady(open.page, screen.ready, `${screen.path}（open）`)
      await expect(open.page.getByTestId(BADGE), `${screen.path}（open）: 工事中の札が消える`).toHaveCount(0)
      await expect.poll(async () => closedPaths(await renderedPaths(open.page, 'a[href]')), { message: `${screen.path}: 開放中に出るべき閉鎖先リンク` })
        .toEqual(expect.arrayContaining(screen.openLinks))
      expect(await renderedPaths(open.page, 'a[href]'), `${screen.path}（open）: 範囲内リンク`).toEqual(expect.arrayContaining(screen.inScope))
      await open.page.waitForLoadState('networkidle')
      expect(open.documentNavigations(), `${screen.path}: 札が消えるまでに再読込していない（最初の goto の 1 回だけ）`).toBe(1)
      await open.page.close()
    })
  }

  test('LP（/）: 閉鎖中は範囲外チップが札付きで押せず、開放が確定すると同じチップが押せるボタンになる（AC-8b・AC-8p）', async ({ context }) => {
    const closed = await openPage(context, { path: '/', mode: 'closed', actor: null })
    await expect(closed.page.locator('#lp-features h2')).toBeVisible()
    const closedChip = closed.page.locator('#lp-features [aria-disabled="true"]').filter({ hasText: 'シフト管理' })
    await expect(closedChip.getByTestId(BADGE)).toHaveCount(1)
    await expect(closed.page.locator('#lp-features button').filter({ hasText: 'シフト管理' })).toHaveCount(0)
    // 範囲内チップ（偽の緑の防止）は閉鎖中も押せる
    await expect(closed.page.locator('#lp-features button').filter({ hasText: 'チャット' })).toHaveCount(1)
    await closedChip.click()
    await expect(closed.page.getByRole('dialog'), '札付きチップを押してもダイアログが開かない').toHaveCount(0)
    await closed.page.close()

    const open = await openPage(context, { path: '/', mode: 'open', actor: null })
    await expect(open.page.locator('#lp-features h2')).toBeVisible()
    const openChip = open.page.locator('#lp-features button').filter({ hasText: 'シフト管理' })
    await expect(openChip, '開放が確定すると押せるボタンになる').toHaveCount(1)
    await openChip.click()
    await expect(open.page.getByRole('dialog'), '開放中は押すとダイアログが開く').toBeVisible()
    await open.page.close()
  })
})

// ---- 印鑑設定（陣 A4-5 T9。Q1 で一覧・再生成は範囲内、既定・押印履歴は範囲外のまま） ----
const SEAL_USER_ID = 1
const PATROL_SEALS = [
  { sealId: 801, variant: 'LAST_NAME', displayText: '巡回', svgData: '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10"></svg>', createdAt: '2026-01-01T00:00:00Z', updatedAt: '2026-01-01T00:00:00Z' },
  { sealId: 802, variant: 'FULL_NAME', displayText: '巡回太郎', svgData: '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10"></svg>', createdAt: '2026-01-01T00:00:00Z', updatedAt: '2026-01-01T00:00:00Z' },
]
const SEAL_LIST_API = `GET /api/v1/users/${SEAL_USER_ID}/seals`
/**
 * 範囲外の印鑑 API への要求か（"METHOD /api/v1/..." 形式）。印鑑・押印・運営の印鑑 API のうち、
 * 範囲内は一覧（GET .../seals）と再生成（POST .../seals/regenerate）の 2 本だけで、
 * 作成（POST .../seals）・既定・個別の取得/更新/削除・押印履歴・運営の一括操作はメソッドを問わず範囲外。閉鎖中は 1 本も要求しない。
 */
function isOutOfScopeSealCall(call: string): boolean {
  const [method, path = ''] = call.split(' ')
  const sealApi = /^\/api\/v1\/(users\/\d+\/(seals|stamps)(\/.*)?|admin\/seals(\/.*)?)$/
  if (!sealApi.test(path)) return false
  if (method === 'GET' && /^\/api\/v1\/users\/\d+\/seals$/.test(path)) return false
  if (method === 'POST' && /^\/api\/v1\/users\/\d+\/seals\/regenerate$/.test(path)) return false
  return true
}

test.describe('先行リリース動的番人: 印鑑設定は閉鎖中もプレビューを出し、範囲外のタブと API は出さない（CMP-261201-2347 A4-5 T11。AC-3l・AC-9）', () => {
  test('/settings/seals: 閉鎖中・取得失敗はプレビューと再生成だけ、開放中は既定・押印履歴のタブが出て取得する', async ({ context }) => {
    expect(matchesExtendedScopeClosure('/settings/seals'), '/settings/seals は範囲内（A4-5 Q1）').toBe(false)
    const extraFixtures = { [`/api/v1/users/${SEAL_USER_ID}/seals`]: PATROL_SEALS }
    const actor = { id: SEAL_USER_ID, systemRole: null }

    for (const mode of ['closed', 'fail'] as const) {
      const { page, apiCalls } = await openPage(context, { path: '/settings/seals', mode, actor, extraFixtures })
      await expect(page.getByTestId('seal-tab-preview'), `（${mode}）プレビューのタブ`).toBeVisible()
      // 範囲内 API の応答が画面に出ている（空描画の偽の緑を防ぐ）
      await expect(page.locator('main').getByText('巡回太郎', { exact: true }), `（${mode}）印鑑のプレビュー`).toBeVisible()
      await expect(page.getByTestId('seal-regenerate'), `（${mode}）再生成ボタン`).toBeVisible()
      await page.waitForLoadState('networkidle')
      await expect(page.getByTestId('seal-tab-defaults'), `（${mode}）既定のタブを出さない`).toHaveCount(0)
      await expect(page.getByTestId('seal-tab-history'), `（${mode}）押印履歴のタブを出さない`).toHaveCount(0)
      expect(apiCalls(), `（${mode}）一覧は取りに行く`).toContain(SEAL_LIST_API)
      expect(apiCalls().filter(isOutOfScopeSealCall), `（${mode}）範囲外の印鑑 API を要求しない`).toEqual([])
      await page.close()
    }

    // 対照: 開放中は既定・押印履歴のタブが出て、既定を取りに行き、履歴タブで押印履歴を取りに行く
    const { page, apiCalls } = await openPage(context, { path: '/settings/seals', mode: 'open', actor, extraFixtures })
    await expect(page.locator('main').getByText('巡回太郎', { exact: true })).toBeVisible()
    await expect(page.getByTestId('seal-tab-defaults'), '（open）既定のタブ').toBeVisible()
    await expect(page.getByTestId('seal-tab-history'), '（open）押印履歴のタブ').toBeVisible()
    await expect.poll(apiCalls, { message: '（open）既定を取りに行く' }).toContain(`GET /api/v1/users/${SEAL_USER_ID}/seals/scope-defaults`)
    await page.getByTestId('seal-tab-history').click()
    await expect.poll(() => apiCalls().filter(c => c.startsWith(`GET /api/v1/users/${SEAL_USER_ID}/stamps`)), { message: '（open）押印履歴を取りに行く' })
      .not.toEqual([])
    await page.close()
  })
})

// ---- 活動記録の添付（陣 A4-5 T7。Q3 で添付の閲覧は範囲内、汎用のファイル共有 API は閉じたまま） ----
const ACTIVITY_ID = 77
const PATROL_ATTACHMENTS = [
  { fileId: 501, available: true, name: '巡回の練習メニュー.pdf', downloadDisabled: false },
  { fileId: 502, available: true, name: '巡回の集合写真.jpg', downloadDisabled: false },
]
const PATROL_ACTIVITY = {
  id: ACTIVITY_ID, scopeType: 'TEAM', scopeId: 11, scopePublicId: 'midori', templateId: null, title: '巡回の活動記録',
  activityDate: '2026-12-01', activityEndDate: null, activityTimeStart: null, activityTimeEnd: null, location: null, venueId: null,
  description: null, fieldValues: null, attachments: JSON.stringify({ file_ids: [501, 502] }), visibility: 'MEMBERS_ONLY',
  status: 'PUBLISHED', autoGeneratedFromSchedule: false, isPlanned: false, metadataOnly: false, scheduleId: null, createdBy: 1,
  createdAt: '2026-12-01T00:00:00Z', updatedAt: '2026-12-01T00:00:00Z', version: 1, canEdit: false, canPublish: false,
  canDelete: false, sourceSchedule: null, participants: [], templateFields: [],
}
const ACTIVITY_ATTACHMENTS_API = `GET /api/v1/activities/${ACTIVITY_ID}/attachments`
const ACTIVITY_DOWNLOAD_API = `GET /api/v1/activities/${ACTIVITY_ID}/attachments/501/download-url`

test.describe('先行リリース動的番人: 活動記録の添付は閉鎖中も活動記録の口で出し、汎用のファイル API を呼ばない（CMP-261201-2347 A4-5 T11。AC-4a・AC-4h・AC-4j・AC-9）', () => {
  for (const mode of ['closed', 'fail', 'open'] as const) {
    test(`/activities/${ACTIVITY_ID}（${mode}）: 添付 2 件の名前が出て、/api/v1/files を 1 本も要求しない`, async ({ context }) => {
      expect(matchesExtendedScopeClosure(`/activities/${ACTIVITY_ID}`), '活動記録の詳細は範囲内').toBe(false)
      const { page, apiCalls } = await openPage(context, {
        path: `/activities/${ACTIVITY_ID}`, mode, actor: { id: 1, systemRole: null },
        extraFixtures: {
          [`/api/v1/activities/${ACTIVITY_ID}`]: PATROL_ACTIVITY,
          [`/api/v1/activities/${ACTIVITY_ID}/attachments`]: PATROL_ATTACHMENTS,
          [`/api/v1/activities/${ACTIVITY_ID}/attachments/501/download-url`]: { downloadUrl: 'about:blank', expiresInSeconds: 300 },
        },
      })
      await expect(page.locator('main').getByRole('heading', { level: 1, name: '巡回の活動記録' }), '画面本体が描画されること').toBeVisible()
      await expect(page.getByTestId('activity-datetime')).toBeVisible()
      const attachments = page.getByTestId('activity-attachment')
      await expect(attachments, '添付 2 件が出る').toHaveCount(2)
      await expect(attachments.nth(0)).toContainText('巡回の練習メニュー.pdf')
      await expect(attachments.nth(1)).toContainText('巡回の集合写真.jpg')
      await expect(attachments.nth(0)).toBeEnabled()
      // DL も活動記録の口だけを呼ぶ（新しいタブは about:blank）
      const popup = context.waitForEvent('page')
      await attachments.nth(0).click()
      await (await popup).close()
      await expect.poll(apiCalls, { message: 'DL は活動記録の download-url を呼ぶ' }).toContain(ACTIVITY_DOWNLOAD_API)
      await page.waitForLoadState('networkidle')
      // 一括 1 本（AC-4h。ファイルごとに取りに行かない）
      expect(apiCalls().filter(c => c === ACTIVITY_ATTACHMENTS_API), '添付は一括 1 本で取る').toHaveLength(1)
      expect(apiCalls().filter(c => / \/api\/v1\/files(\/|$)/.test(c)), '汎用のファイル共有 API（/api/v1/files）を要求しない').toEqual([])
      await page.close()
    })
  }
})

// ---------------------------------------------------------------------------
// 陣 A4-7 T10（S17）: 管理・案内の画面の直打ち（機能設定・ご利用ガイド・通知設定・ダッシュボード・翻訳管理）
// ---------------------------------------------------------------------------

/**
 * BE の版（表示版と中身）と FE の公開フラグの取得結果の組。
 * `beOpenFeFail` は BE が開放版を返すのに、FE の公開フラグの取得だけが失敗する場合。
 */
const STATES = [
  { id: 'open', title: '開放', be: 'OPEN', fe: 'open' },
  { id: 'closed', title: '閉鎖', be: 'CLOSED', fe: 'closed' },
  { id: 'fail', title: '取得失敗', be: 'CLOSED', fe: 'fail' },
  { id: 'beOpenFeFail', title: 'BE は開放・FE は失敗', be: 'OPEN', fe: 'fail' },
] as const

const SCOPES = [
  { label: 'チーム', scopeType: 'team', slug: 'midori', base: '/teams/midori', api: '/api/v1/teams/midori' },
  { label: '組織', scopeType: 'organization', slug: 'org1', base: '/organizations/org1', api: '/api/v1/organizations/org1' },
] as const

const ADMIN_ACTOR = { id: 1, systemRole: null }
const FLAGS_API = 'GET /api/v1/public/feature-flags'
const STORAGE_API = 'GET /api/v1/me/storage/usage'

/** 応答の保留と、その解除。 */
function deferred(): { promise: Promise<void>, release: () => void } {
  let release = () => {}
  const promise = new Promise<void>((done) => { release = done })
  return { promise, release }
}

/**
 * 保留している表示版付きの一覧の応答を、公開フラグの初回の取得と自動の再試行が終わってから返し、
 * 返した後に始まった公開フラグの要求を数える関数を返す（起動時の取得や再試行を「取り直し」に数えない）。
 */
async function releaseAfterFlagsSettled(opened: OpenedPage, listApi: string, release: () => void): Promise<() => number> {
  let seen = -1
  await expect.poll(() => {
    const calls = opened.apiCalls()
    const count = calls.filter(c => c === FLAGS_API).length
    // 一覧を要求済みで、公開フラグの応答待ちが無く、前回の確認（500ms 前）から要求が増えていないこと。
    const settled = calls.includes(`GET ${listApi}`) && count > 0 && count === seen && opened.pendingFlagRequests() === 0
    seen = count
    return settled
  }, { message: '公開フラグの初回の取得と再試行の完了', intervals: [500] }).toBe(true)
  const releasedAt = opened.apiCalls().length
  release()
  return () => opened.apiCalls().slice(releasedAt).filter(c => c === FLAGS_API).length
}

/**
 * モックが返すモジュール。slug・名前・説明・番号は BE の実在するカタログの値（下の契約の試験で突き合わせる）。
 * 既定の範囲内モジュールに有料のものは無いが、有料の指定は SYSTEM_ADMIN が変更できるので、札の出し分けを見るために有料にする。
 */
const IN_SCOPE_MODULE = { moduleId: 1, slug: 'gallery', name: 'ギャラリー', description: '写真・動画ギャラリー', moduleNumber: 34, isEnabled: false, requiresPaidPlan: true, levelAvailable: true }
const OUT_OF_SCOPE_MODULE = { moduleId: 2, slug: 'equipment', name: '備品管理', description: '備品・設備管理', moduleNumber: 33, isEnabled: false, requiresPaidPlan: false, levelAvailable: true }

/** BE の絞り込みを再現する。開放版だけが範囲外の項目を含む。 */
function catalog(be: 'OPEN' | 'CLOSED') {
  const modules = be === 'OPEN' ? [IN_SCOPE_MODULE, OUT_OF_SCOPE_MODULE] : [IN_SCOPE_MODULE]
  return { modules, planLimit: 10, enabledCount: 0, hasPaidPlan: false }
}

type Schemas = components['schemas']

const STORAGE_USAGES: Schemas['StorageScopeUsage'][] = [
  { scopeType: 'PERSONAL', scopeId: 1, scopeName: '個人', slug: undefined, usedBytes: 1024, fileCount: 1, includedBytes: 1048576, maxBytes: 2097152, usagePercent: 0.1 },
  { scopeType: 'TEAM', scopeId: 11, scopeName: 'みどりFC', slug: 'midori', usedBytes: 2048, fileCount: 2, includedBytes: 1048576, maxBytes: 2097152, usagePercent: 0.2 },
  { scopeType: 'ORGANIZATION', scopeId: 21, scopeName: '巡回組織', slug: 'org1', usedBytes: 3072, fileCount: 3, includedBytes: 1048576, maxBytes: 2097152, usagePercent: 0.3 },
]

test.describe('先行リリース動的番人: 機能設定の直打ち（CMP-261217-2355 陣 A4-7 T10）', () => {
  for (const scope of SCOPES) {
    for (const state of STATES) {
      test(`${scope.label}の機能設定（${state.title}）: BE の表示版の一覧と有料の文言を出す`, async ({ context }) => {
        const catalogApi = `${scope.api}/modules/catalog`
        const policyApi = `${scope.api}/feature-display-policies`
        // 公開フラグが取れない状態では、一覧の応答を保留して「受け取った後の取り直し」だけを数える。
        const held = state.fe === 'fail' ? deferred() : null
        const opened = await openPage(context, {
          path: `${scope.base}/modules`, mode: state.fe, actor: ADMIN_ACTOR,
          holds: held ? { [catalogApi]: held.promise } : {},
          extraFixtures: { [catalogApi]: catalog(state.be), [policyApi]: { features: [] } },
          viewHeaders: { [catalogApi]: state.be, [policyApi]: state.be },
        })
        const { page } = opened
        const refetched = held ? await releaseAfterFlagsSettled(opened, catalogApi, held.release) : null
        const main = page.locator('main')
        await expect(main.getByText(IN_SCOPE_MODULE.name, { exact: true }), '一覧が描画されること').toBeVisible()
        expect(opened.apiCalls(), 'モジュールカタログを要求する').toContain(`GET ${catalogApi}`)
        await page.waitForLoadState('networkidle')
        await expect(main.getByText(OUT_OF_SCOPE_MODULE.name, { exact: true }), '範囲外の機能は BE が開放版を返すときだけ出る')
          .toHaveCount(state.be === 'OPEN' ? 1 : 0)
        await expect(main.getByText('有料プラン', { exact: true }), '有料の札は開放版だけ').toHaveCount(state.be === 'OPEN' ? 1 : 0)
        await expect(main.getByText('利用できません', { exact: true }), '閉鎖版は閉鎖中の文言').toHaveCount(state.be === 'OPEN' ? 0 : 1)
        // 公開フラグが未確定のまま表示版を受け取ったら、公開フラグを取り直す。
        if (refetched) await expect.poll(refetched, { message: '公開フラグの取り直し' }).toBeGreaterThan(0)
        await page.close()
      })
    }
  }
})

test.describe('先行リリース動的番人: ご利用ガイドの直打ち（CMP-261217-2355 陣 A4-7 T10）', () => {
  for (const scope of SCOPES) {
    for (const state of STATES) {
      test(`${scope.label}のご利用ガイド（${state.title}）: 有料の案内・プランへの導線・容量の問いは両方が開放のときだけ`, async ({ context }) => {
        const catalogApi = `${scope.api}/modules/catalog`
        const { page, apiCalls } = await openPage(context, {
          path: `${scope.base}/guide`, mode: state.fe, actor: ADMIN_ACTOR,
          extraFixtures: { [catalogApi]: catalog(state.be) },
          viewHeaders: { [catalogApi]: state.be },
          rawBodies: { '/api/v1/me/storage/usage': STORAGE_USAGES },
        })
        const guide = page.locator('main').getByTestId('scope-guide')
        // 案内の本体（Q&A の節）が描画されるまで待つ
        await expect(guide.getByText(scope.scopeType === 'team' ? 'チームの Q&A' : '組織の Q&A', { exact: true }), '案内の描画').toBeVisible()
        await page.waitForLoadState('networkidle')
        const guideOpen = state.id === 'open'
        const unavailable = state.id === 'beOpenFeFail'
        expect(apiCalls(), 'モジュールカタログを要求する').toContain(`GET ${catalogApi}`)
        // 容量の問い・「使用量を確認」の導線・使用量 API は、開放側の案内を出せるときだけ（陣 A4-7 T15。マスター裁可 2026-12-30）
        expect(apiCalls().includes(STORAGE_API), '使用量 API の呼び出し').toBe(guideOpen)
        await expect(guide.getByRole('link', { name: '使用量を確認' }), '容量の画面への導線').toHaveCount(guideOpen ? 1 : 0)
        await expect(guide.getByText('ストレージの上限は？'), '容量の問い').toHaveCount(guideOpen ? 1 : 0)
        if (guideOpen) {
          // 表示中のチーム・組織の使用量（ほかのスコープのものではない）が本文に出る。
          const used = scope.scopeType === 'team' ? '2.0 KB' : '3.0 KB'
          await expect(guide, '使用量の描画').toContainText(`現在の使用量は ${used}`)
          await expect(guide, '最大容量の描画').toContainText('現在の最大容量は 2.0 MB です。')
        }
        await expect(guide.getByTestId('scope-guide-features-unavailable')).toHaveCount(unavailable ? 1 : 0)
        await expect(guide.getByText(IN_SCOPE_MODULE.name, { exact: true })).toHaveCount(unavailable ? 0 : 1)
        await expect(guide.getByText(OUT_OF_SCOPE_MODULE.name, { exact: true }), '範囲外の機能').toHaveCount(guideOpen ? 1 : 0)
        await expect(guide.getByText('有料プランが必要', { exact: true }), '有料の札').toHaveCount(guideOpen ? 1 : 0)
        await expect(guide.getByText('有料になるのはどんなときですか？'), '料金の Q&A').toHaveCount(guideOpen ? 1 : 0)
        await expect.poll(async () => closedPaths(await renderedPaths(page, '[data-testid="scope-guide"] a[href]')), { message: '閉鎖先（プラン）への導線' })
          .toEqual(guideOpen ? ['/billing/plans', '/settings/storage'] : [])
        await page.close()
      })
    }
  }
})

const NOTIFICATION_TYPES_API = '/api/v1/notification-type-preferences'

function notificationType(type: string, label: string) {
  return { notificationType: type, label, priority: 'NORMAL', isEnabled: true, channelOverride: false, inAppEnabled: true, pushEnabled: true, isLocked: false }
}

/** 通知種別は BE の `NotificationType` の値、表示名は `messages_ja.properties` の値（下の契約の試験で突き合わせる）。 */
const IN_SCOPE_NOTIFICATION = notificationType('SCHEDULE_CREATED', 'スケジュール作成通知')
const OUT_OF_SCOPE_NOTIFICATION = notificationType('RESERVATION_CONFIRMED', '予約確定通知')

test.describe('先行リリース動的番人: モックの値と BE の契約（CMP-261217-2355 陣 A4-7 T10）', () => {
  const backend = (path: string) => readFileSync(resolve(process.cwd(), '../backend/src/main', path), 'utf8')

  /** `name = Map.ofEntries(...)` の中の slug。 */
  function scopeSlugs(source: string, name: 'IN_SCOPE' | 'OUT_OF_SCOPE'): string[] {
    const block = source.match(new RegExp(`> ${name} = Map\\.ofEntries\\(([\\s\\S]*?)\\);`))?.[1] ?? ''
    return [...block.matchAll(/Map\.entry\("([a-z_]+)"/g)].map(m => m[1]!)
  }

  test('モジュールの slug は BE の範囲内・範囲外の表とシードに実在する', () => {
    const scope = backend('java/com/mannschaft/app/template/ModuleExtendedScope.java')
    expect(scopeSlugs(scope, 'IN_SCOPE')).toContain(IN_SCOPE_MODULE.slug)
    expect(scopeSlugs(scope, 'OUT_OF_SCOPE')).toContain(OUT_OF_SCOPE_MODULE.slug)
    const seed = backend('resources/db/migration/V2.024__seed_module_definitions.sql')
    for (const m of [IN_SCOPE_MODULE, OUT_OF_SCOPE_MODULE]) {
      expect(seed).toContain(`('${m.name}', '${m.slug}', '${m.description}', 'OPTIONAL', ${m.moduleNumber},`)
    }
  })

  test('通知種別と表示名は BE に実在し、範囲内・範囲外の印が一致する', () => {
    const source = backend('java/com/mannschaft/app/notification/NotificationType.java')
    const types = [...source.matchAll(/^ {4}([A-Z0-9_]+)\(NotificationPriority\.([A-Z]+)/gm)]
    const extended = source.match(/EXTENDED_SCOPE = EnumSet\.of\(([\s\S]*?)\);/)?.[1] ?? ''
    const labels = backend('resources/messages_ja.properties').split(/\r?\n/)
    for (const [n, outOfScope] of [[IN_SCOPE_NOTIFICATION, false], [OUT_OF_SCOPE_NOTIFICATION, true]] as const) {
      expect(types.map(t => `${t[1]} ${t[2]}`)).toContain(`${n.notificationType} ${n.priority}`)
      expect(new RegExp(`\\b${n.notificationType}\\b`).test(extended), `${n.notificationType} の範囲外の印`).toBe(outOfScope)
      expect(labels).toContain(`notification.type.${n.notificationType}.label=${n.label}`)
    }
  })
})

const NOTIFICATION_SCOPE_PREFERENCE: Schemas['PreferenceResponse'] = {
  id: 1, userId: 1, scope: { scopeType: 'TEAM', scopeId: 11 }, scopeName: '巡回の受信設定チーム', isEnabled: false,
}
const NOTIFICATION_PREFERENCES_API = '/api/v1/notification-preferences'
const NOTIFICATION_SETTINGS_API = '/api/v1/notification-settings'

test.describe('先行リリース動的番人: 通知設定の直打ち（CMP-261217-2355 陣 A4-7 T10）', () => {
  for (const state of STATES) {
    test(`/settings/notifications（${state.title}）: BE の表示版の種別を出し、同じ版を添えて保存する`, async ({ context }) => {
      expect(matchesExtendedScopeClosure('/settings/notifications'), '通知設定は範囲内').toBe(false)
      const shown = state.be === 'OPEN' ? [IN_SCOPE_NOTIFICATION, OUT_OF_SCOPE_NOTIFICATION] : [IN_SCOPE_NOTIFICATION]
      const held = state.fe === 'fail' ? deferred() : null
      const opened = await openPage(context, {
        path: '/settings/notifications', mode: state.fe, actor: ADMIN_ACTOR,
        holds: held ? { [NOTIFICATION_TYPES_API]: held.promise } : {},
        extraFixtures: {
          [NOTIFICATION_TYPES_API]: shown,
          [NOTIFICATION_PREFERENCES_API]: [NOTIFICATION_SCOPE_PREFERENCE],
          // 画面の初期値（ON）と違う値を返して、応答が反映されることを見る。
          [NOTIFICATION_SETTINGS_API]: { priorityAutoDelivery: false },
        },
        viewHeaders: { [NOTIFICATION_TYPES_API]: state.be },
        writeFixtures: { [NOTIFICATION_TYPES_API]: { updatedCount: shown.length, ignoredLockedCount: 0 } },
      })
      const { page, apiCalls } = opened
      const refetched = held ? await releaseAfterFlagsSettled(opened, NOTIFICATION_TYPES_API, held.release) : null
      const main = page.locator('main')
      await expect(main.getByText(IN_SCOPE_NOTIFICATION.label, { exact: true }), '一覧が描画されること').toBeVisible()
      await page.waitForLoadState('networkidle')
      await expect(main.getByText(OUT_OF_SCOPE_NOTIFICATION.label, { exact: true }), '範囲外の種別は BE が開放版を返すときだけ出る')
        .toHaveCount(state.be === 'OPEN' ? 1 : 0)
      for (const api of [NOTIFICATION_TYPES_API, NOTIFICATION_PREFERENCES_API, NOTIFICATION_SETTINGS_API]) {
        expect(apiCalls(), '画面の取得').toContain(`GET ${api}`)
      }
      await expect(main.getByText('巡回の受信設定チーム'), 'スコープ別の受信設定の描画').toBeVisible()
      await expect(main.getByRole('switch').first(), '優先度による自動配信の値の描画').not.toBeChecked()
      const saved = page.waitForRequest(req => req.method() === 'PUT' && new URL(req.url()).pathname === NOTIFICATION_TYPES_API)
      await main.getByRole('button', { name: '設定を保存' }).click()
      const request = await saved
      expect(request.headers()['x-extended-scope-view'], '取得時の表示版を添える').toBe(state.be)
      expect(request.postDataJSON(), '表示している種別だけを送る').toEqual({
        preferences: shown.map(n => ({ notificationType: n.notificationType, channelOverride: false, isEnabled: true })),
      })
      if (refetched) await expect.poll(refetched, { message: '公開フラグの取り直し' }).toBeGreaterThan(0)
      await page.close()
    })
  }
})

test.describe('先行リリース動的番人: ダッシュボードの直打ち（CMP-261217-2355 陣 A4-7 T10）', () => {
  for (const state of STATES) {
    test(`/dashboard（${state.title}）: 容量カードと使用量 API は開放が確定したときだけ`, async ({ context }) => {
      const { page, apiCalls } = await openPage(context, {
        path: '/dashboard', mode: state.fe, actor: ADMIN_ACTOR,
        rawBodies: { '/api/v1/me/storage/usage': STORAGE_USAGES },
      })
      await expect(page.locator('main').getByTestId('scope-carousel'), '画面本体が描画されること').toBeVisible()
      await expect(page.locator('main').getByRole('button', { name: 'チームを探す' }), '個人パネルが描画されること').toBeVisible()
      await page.waitForLoadState('networkidle')
      const open = state.id === 'open'
      await expect(page.getByTestId('dashboard-storage-summary'), '容量カード').toHaveCount(open ? 1 : 0)
      expect(apiCalls().includes(STORAGE_API), '使用量 API の呼び出し').toBe(open)
      if (open) {
        const personal = page.getByTestId('storage-card-0')
        await expect(personal, '個人の使用率の描画').toContainText('0.1%')
        await expect(personal, '個人の使用量の描画').toContainText('1.0 KB / 1.0 MB')
      }
      await page.close()
    })
  }
})

const TRANSLATIONS_PATH = '/organizations/org1/translations'
const TRANSLATIONS_API = '/api/v1/organizations/org1/translations'
const TRANSLATION_DASHBOARD_API = `${TRANSLATIONS_API}/dashboard`

// BE の実際の応答の形。画面（`types/translation.ts`）は別の形を読むため、行と件数は描画されない
// （範囲外にする前からある不具合）。この巡回では 2 本の要求と画面本体の描画までを見る。
const TRANSLATION_LIST: Schemas['PagedResponseTranslationSummaryResponse'] = {
  data: [{ id: 1, contentType: 'BLOG_POST', contentId: 31, language: 'en', translatedTitle: 'Patrol translation', status: 'DRAFT', translatorId: 1, updatedAt: '2026-12-01T00:00:00Z' }],
  meta: { page: 0, size: 20, total: 1, totalPages: 1 },
}
const TRANSLATION_DASHBOARD: Schemas['TranslationDashboardResponse'] = { totalTranslations: 1, draft: 1, inReview: 0, published: 0, needsUpdate: 0 }

test.describe('先行リリース動的番人: 組織の翻訳管理の直打ち（CMP-261217-2355 陣 A4-7 T10）', () => {
  // BE の翻訳 API は範囲内のまま（画面だけを範囲外にした）ので、「BE は開放・FE は失敗」は取得失敗と同じ扱いになる。
  for (const state of STATES) {
    test(`${TRANSLATIONS_PATH}（${state.title}）: 画面と翻訳 API は開放のときだけ`, async ({ context }) => {
      expect(matchesExtendedScopeClosure(TRANSLATIONS_PATH), '翻訳管理は範囲外').toBe(true)
      const { page, apiCalls } = await openPage(context, {
        path: TRANSLATIONS_PATH, mode: state.fe, actor: ADMIN_ACTOR,
        rawBodies: { [TRANSLATIONS_API]: TRANSLATION_LIST },
        extraFixtures: { [TRANSLATION_DASHBOARD_API]: TRANSLATION_DASHBOARD },
      })
      // 翻訳一覧の表で画面本体の描画を見る（見出しの文言には依存しない）。
      const screenBody = page.locator('main').getByRole('table')
      const closedPage = page.getByText('現在この機能は提供していません')
      if (state.fe === 'open') await expect(screenBody).toBeVisible()
      else if (state.fe === 'closed') await expect(closedPage).toBeVisible()
      // 取得失敗は閉鎖にも素通しにも倒さず、503 のエラー画面にする（feature-gate ミドルウェア）。
      else await expect(page.getByText('エラーが発生しました')).toBeVisible()
      await page.waitForLoadState('networkidle')
      await expect(screenBody).toHaveCount(state.fe === 'open' ? 1 : 0)
      const translationCalls = apiCalls().filter(c => / \/api\/v1\/.*translations/.test(c))
      if (state.fe === 'open') {
        expect(translationCalls, '一覧を要求する').toContain(`GET ${TRANSLATIONS_API}`)
        expect(translationCalls, 'ダッシュボードの集計を要求する').toContain(`GET ${TRANSLATION_DASHBOARD_API}`)
      }
      else expect(translationCalls, '翻訳 API を要求しない').toEqual([])
      await page.close()
    })
  }
})

const STORAGE_SETTINGS_PATH = '/settings/storage'

// 陣 A4-7 T15（マスター裁可 2026-12-30「どちらも閉鎖中は隠す」）: 設定のストレージ画面は範囲外ルート。
// 使用量 API は範囲内のまま（ダッシュボード・ご利用ガイドが開放中に使う）なので、「BE は開放・FE は失敗」は取得失敗と同じ扱いになる。
test.describe('先行リリース動的番人: 設定のストレージ画面の直打ち（CMP-261217-2355 陣 A4-7 T15）', () => {
  for (const state of STATES) {
    test(`${STORAGE_SETTINGS_PATH}（${state.title}）: 画面と使用量 API は開放のときだけ`, async ({ context }) => {
      expect(matchesExtendedScopeClosure(STORAGE_SETTINGS_PATH), 'ストレージの画面は範囲外').toBe(true)
      const { page, apiCalls } = await openPage(context, {
        path: STORAGE_SETTINGS_PATH, mode: state.fe, actor: ADMIN_ACTOR,
        rawBodies: { '/api/v1/me/storage/usage': STORAGE_USAGES },
      })
      const screenBody = page.locator('main').getByRole('progressbar').first()
      if (state.fe === 'open') await expect(screenBody).toBeVisible()
      else if (state.fe === 'closed') await expect(page.getByText('現在この機能は提供していません')).toBeVisible()
      else await expect(page.getByText('エラーが発生しました')).toBeVisible()
      await page.waitForLoadState('networkidle')
      expect(apiCalls().includes(STORAGE_API), '使用量 API の呼び出し').toBe(state.fe === 'open')
      await page.close()
    })
  }
})
