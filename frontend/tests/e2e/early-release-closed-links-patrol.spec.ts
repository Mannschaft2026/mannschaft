import { expect, test, type BrowserContext, type Locator, type Page } from '@playwright/test'
import { waitForHydration } from './helpers/wait'
import { mockExtendedScopeOpen } from './helpers/feature-flags'
// 閉鎖先の判定は、実装と同じ生成定数（正本 scope-out-routes.txt から生成）と判定関数をそのまま使う。
// パターンをこの spec に手書きで写すと、閉鎖表が変わったときに番人だけが古いままになるため。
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
 */

test.use({ storageState: { cookies: [], origins: [] } })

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
      id: 1, handle: 'yamada', displayName: '山田', avatarUrl: null, bio: null, isActive: true,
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

async function openScreen(context: BrowserContext, screen: PatrolScreen, mode: ClosureMode): Promise<Page> {
  const page = await context.newPage()
  const actor = { id: 1, email: 'patrol-fixture@example.invalid', fullName: 'Patrol Fixture', systemRole: screen.systemAdmin ? 'SYSTEM_ADMIN' : null, timezone: 'Asia/Tokyo' }
  // 通知の STOMP 接続は外部境界。BE なしで Nuxt へ実接続させない。
  await page.routeWebSocket('**/ws/**', socket => socket.close())
  await page.addInitScript((user) => {
    localStorage.setItem('currentUser', JSON.stringify(user))
    localStorage.setItem('tokenExpiresAt', String(Date.now() + 3600000))
  }, actor)
  const known = fixtures(actor)
  await page.route('**/api/v1/**', async (route) => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    if (request.method() !== 'GET') {
      await route.fulfill({ json: { data: null } })
      return
    }
    // 未指定の読み取りは空配列（一覧系の形）。画面固有に必要な形は fixtures で与える。
    await route.fulfill({ json: { data: path in known ? known[path] : [] } })
  })
  await mockClosure(page, mode)
  const flagsSettled = page.waitForResponse(res => new URL(res.url()).pathname === '/api/v1/public/feature-flags')
  await page.goto(screen.path)
  await waitForHydration(page)
  await flagsSettled
  return page
}

/**
 * 描画後の `<main>` 内の `a[href]`（自サイトのパスのみ）。クエリ・ハッシュは落とす。
 * 共通ナビ（サイドバー・ヘッダー）は画面ごとの出し分けでなく全画面共通なので数えない（画面本体のリンクだけを見る）。
 */
async function renderedPaths(page: Page): Promise<string[]> {
  const origin = new URL(page.url()).origin
  const hrefs = await page.$$eval('main a[href]', anchors => anchors.map(a => a.getAttribute('href') ?? ''))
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
