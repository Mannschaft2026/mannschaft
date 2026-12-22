import { expect, test, type Browser, type BrowserContext, type Page } from '@playwright/test'
import { loginViaApi } from '../../fixtures/auth'
import { waitForHydration } from '../../helpers/wait'
import { TEAM_ACCESS_LEDGER } from '../../../unit/pages/teamAccessLedger'

/**
 * CMP-261124-0159 PR-F2d / AC-0159-88: チーム配下の全画面（FE 画面台帳 teamAccessLedger.ts の系統 1・2 全行）を、
 * 権限のない閲覧者が URL 直打ちすると、共通部品 ScopeNotFound の「見つかりません」が出ることを表駆動で踏む（実BE・実FE。モックなし）。
 * 台帳に行が増えれば対象が自動で増える（台帳は pages の glob と突き合わせる番人 teamAccessLedger.spec.ts が守る）。
 *
 * 【実行に必要な前提（/実機 で用意する。未充足のときは「前提の充足」テストが赤になり、未実施であることが明示される）】
 * 1. 検証用 BE / FE が起動していること（playwright-cmp261124-0159.config.ts の既定は BE 8081・FE 3001）。
 * 2. 非公開チーム: 閲覧上限が MEMBERS_AND_ABOVE のチームを seed し、その slug を AC88_PRIVATE_TEAM_SLUG に指定する。
 * 3. 閲覧者 4 種を seed し、AC88_VIEWERS に JSON 配列で指定する。role は次の 4 つを必ず含める。
 *    SUPPORTER（是正前データを模したフィクスチャ。非公開チームに在籍中のサポーター）／ GUEST ／ OUTSIDER（部外者）／ OTHER_TEAM_ADMIN（他チームの ADMIN）
 *    例: AC88_VIEWERS='[{"role":"SUPPORTER","email":"...","password":"..."},{"role":"GUEST",...},{"role":"OUTSIDER",...},{"role":"OTHER_TEAM_ADMIN",...}]'
 * 4. 不在 slug との区別: 各閲覧者で GET /api/v1/teams/{AC88_PRIVATE_TEAM_SLUG} が **403**、不在 slug が **404** であることを確かめる
 *    （非公開チームの slug が実在せず 404 のまま合格する、を防ぐ）。
 *
 * 各画面で確かめること: 「見つかりません」が出る・クラッシュ（pageerror）しない・無限スピナーにならない。
 * 本文 API の遮断: 画面ごとに、レイアウト・親シェルが呼ぶ共通の通信（LAYOUT_API_ALLOW）を除くすべての /api/v1/ への通信を
 * 本文 API とみなし、0 件であること（URL 接頭辞の絞り込みでは /api/v1/shifts/… 等を取りこぼす・layouts/team.vue の
 * /teams/{slug}/me/permissions を誤検出するため、許可リスト方式にした）。未知の共通通信で赤になったら LAYOUT_API_ALLOW へ理由付きで足す。
 */
test.use({ storageState: { cookies: [], origins: [] } })

const API = process.env.API_BASE_URL ?? 'http://localhost:8081'
const PASSWORD = 'TestPass2026!'
const MISSING_SLUG = 'ac88-no-such-team'
const PRIVATE_SLUG = process.env.AC88_PRIVATE_TEAM_SLUG ?? ''

interface Viewer { role: string, email: string, password: string }
const REQUIRED_ROLES = ['SUPPORTER', 'GUEST', 'OUTSIDER', 'OTHER_TEAM_ADMIN'] as const

function parseViewers(): Viewer[] {
  const raw = process.env.AC88_VIEWERS
  if (!raw) return []
  return (JSON.parse(raw) as Partial<Viewer>[]).map(v => ({
    role: String(v.role),
    email: String(v.email),
    password: v.password ?? PASSWORD,
  }))
}
const VIEWERS = parseViewers()
// 不在 slug の確認は、部外者（未指定なら既定の e2e-outsider）で常時行う。
const MISSING_SLUG_VIEWER: Viewer = VIEWERS.find(v => v.role === 'OUTSIDER') ?? {
  role: 'OUTSIDER',
  email: process.env.TEST_OUTSIDER_EMAIL ?? 'e2e-outsider@test.mannschaft.local',
  password: PASSWORD,
}

/**
 * レイアウト（layouts/team.vue）・親シェル・認証基盤が画面とは無関係に呼ぶ共通の通信。本文 API とはみなさない。
 * パスは /api/v1 以降。{slug} は対象チームの slug。
 */
/** クエリ文字列が空（スコープ指定なし）であること。 */
const NO_QUERY = (q: URLSearchParams) => [...q.keys()].length === 0

const LAYOUT_API_ALLOW: { method: string, pattern: RegExp, query: (q: URLSearchParams, slug: string) => boolean, reason: string }[] = [
  { method: 'POST', pattern: /^\/auth\/(login|refresh)$/, query: NO_QUERY, reason: '認証（ログイン・トークン更新）' },
  { method: 'GET', pattern: /^\/users\/me(\/[^/]+)*$/, query: NO_QUERY, reason: '自分のプロフィール・設定（ヘッダ・ロケール）' },
  { method: 'GET', pattern: /^\/teams\/{slug}$/, query: NO_QUERY, reason: 'チーム詳細（useTeamAccessGate / 親シェルの可否判定そのもの）' },
  { method: 'GET', pattern: /^\/teams\/{slug}\/me\/permissions$/, query: NO_QUERY, reason: 'layouts/team.vue のサイドバー用の権限取得（useRoleAccess）' },
  { method: 'GET', pattern: /^\/public\/(teams|organizations)\/slug-resolve$/, query: (q, slug) => [...q.keys()].join() === 'slug' && q.get('slug') === slug, reason: '404 時の slug 移転の解決（useSlugRedirect。slug だけを渡す）' },
  { method: 'GET', pattern: /^\/inbox\/summary$/, query: NO_QUERY, reason: 'layouts/default.vue の受信箱バッジ（ログイン中は直打ちでも必ず出る）' },
  { method: 'GET', pattern: /^\/notifications\/unread-count$/, query: NO_QUERY, reason: 'ヘッダの通知ベル（NotificationBell）' },
  { method: 'GET', pattern: /^\/mentions$/, query: NO_QUERY, reason: 'ヘッダの通知ベル（メンション）' },
  // NotificationBell はスコープ指定なし。チーム画面の ChatChannelList は同じパスに team_id を付けるため、クエリ無しだけを許可する。
  { method: 'GET', pattern: /^\/chat\/channels$/, query: NO_QUERY, reason: 'ヘッダの通知ベル（チャット未読。スコープ指定なし）' },
  { method: 'GET', pattern: /^\/me\/(teams|organizations)$/, query: NO_QUERY, reason: 'グローバルサイドバーの所属スコープ（useTeamStore / useOrganizationStore）' },
  { method: 'GET', pattern: /^\/feature-flags$/, query: NO_QUERY, reason: '起動時プラグイン feature-flags.client の公開フラグ取得（useFeatureFlagStore.loadPublicFlags）' },
  { method: 'GET', pattern: /^\/public\/feature-flags$/, query: NO_QUERY, reason: 'middleware feature-gate.global の閉鎖キーの遅延取得（公開フラグ。チームの中身ではない）' },
  { method: 'GET', pattern: /^\/dashboard\/scope-tabs$/, query: q => q.get('scopeType') === 'TEAM' && /^\d+$/.test(q.get('page') ?? '') && [...q.keys()].every(k => ['scopeType', 'page', 'folderId'].includes(k)), reason: '起動時プラグイン scope-dashboard.client のチームタグ取得（useScopeDashboardStore.loadTabs）' },
  { method: 'GET', pattern: /^\/settings\/nav$/, query: NO_QUERY, reason: '起動時プラグインのナビ設定（useNavSettingsApi.getNavSettings）' },
  { method: 'GET', pattern: /^\/active-incidents$/, query: q => [...q.keys()].join() === 'lang', reason: 'app.vue の障害告知バナー（ActiveIncidentBanner。表示言語だけを渡す）' },
  { method: 'GET', pattern: /^\/me\/pending-invite$/, query: NO_QUERY, reason: 'layouts/default.vue の保留中の招待ダイアログ（PendingInviteDialog。自分宛ての保留招待）' },
  { method: 'POST', pattern: /^\/security\/csp-reports$/, query: NO_QUERY, reason: 'ブラウザが自動で送る CSP 違反レポート（report-uri。中身の取得ではない）' },
]

/** 台帳の相対パス（'jobs/[jobId]/edit.vue' など）を URL に直す。動的セグメントは存在しない ID にする。 */
const pathOf = (file: string) =>
  file.replace(/\.vue$/, '').replace(/(^|\/)index$/, '').replace(/\[[^\]]+\]/g, '999999')

/**
 * 閲覧者ごとにログイン済みの storageState を 1 回だけ作り、各ケースはそれを使う独立コンテキストで実行する。
 * （全ケースで毎回ログインすると AuthService の「同一メール・IP で 1 分 10 回」の上限に当たり、画面へ遷移する前に失敗する。）
 * アクセストークンの期限を持たせ、期限前（余裕 2 分）に作り直す。
 */
type SessionState = Awaited<ReturnType<BrowserContext['storageState']>>
interface CachedSession { state: SessionState, expiresAtMs: number }
const sessionStates = new Map<string, Promise<CachedSession>>()
/** アクセストークン期限の何ミリ秒前になったらログイン状態を作り直すか（期限間際の失敗と、refresh トークンのローテーションで古い状態を使い回すことを避ける）。 */
const SESSION_REFRESH_MARGIN_MS = 120_000

async function createSession(browser: Browser, v: Viewer): Promise<CachedSession> {
  const ctx = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  try {
    await loginViaApi(await ctx.newPage(), v, { apiBaseUrl: API })
    const state = await ctx.storageState()
    const token = state.cookies.find(c => c.name === 'access_token')
    if (!token || token.expires <= 0) throw new Error(`${v.email}: access_token Cookie に有効期限がありません`)
    return { state, expiresAtMs: token.expires * 1000 }
  }
  finally {
    await ctx.close()
  }
}

/** 閲覧者ごとのログイン状態。期限（余裕を見て）が近ければ作り直す。 */
async function stateOf(browser: Browser, v: Viewer): Promise<SessionState> {
  let p = sessionStates.get(v.email)
  let cached = p ? await p : null
  if (!p || !cached || Date.now() > cached.expiresAtMs - SESSION_REFRESH_MARGIN_MS) {
    p = createSession(browser, v)
    sessionStates.set(v.email, p)
    cached = await p
  }
  return cached.state
}
async function asViewer(browser: Browser, v: Viewer, fn: (page: Page) => Promise<void>) {
  const ctx = await browser.newContext({ storageState: await stateOf(browser, v) })
  try {
    const page = await ctx.newPage()
    page.setDefaultTimeout(20_000)
    page.setDefaultNavigationTimeout(60_000)
    await fn(page)
  }
  finally {
    await ctx.close()
  }
}

function isLayoutApi(method: string, url: URL, slug: string): boolean {
  const rest = url.pathname.replace(/^\/api\/v1/, '')
  return LAYOUT_API_ALLOW.some(a =>
    a.method === method
    && new RegExp(a.pattern.source.replaceAll('{slug}', slug)).test(rest)
    && a.query(url.searchParams, slug))
}

async function expectNotFound(page: Page, slug: string, file: string) {
  const errors: string[] = []
  const bodyCalls: string[] = []
  page.on('pageerror', e => errors.push(String(e)))
  page.on('request', (r) => {
    const u = new URL(r.url())
    if (u.pathname.startsWith('/api/v1/') && !isLayoutApi(r.method(), u, slug)) bodyCalls.push(`${r.method()} ${u.pathname}${u.search}`)
  })
  const tail = pathOf(file)
  await page.goto(`/teams/${slug}${tail ? `/${tail}` : ''}`, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  // 範囲外機能は、閉鎖キーが閉じている間は先に共通の「現在この機能は提供していません」になる（誰が開いても同じ画面で、チームの存否も中身も出ない）。
  // 閉鎖中はこれも拒否の画面として受け入れ、どの画面だったかを記録する（本文 API 0 件の確認はどちらでも行う）
  const notFound = page.getByTestId('scope-not-found')
  const closed = page.getByRole('heading', { name: '現在この機能は提供していません' })
  await expect(notFound.or(closed)).toBeVisible({ timeout: 30_000 })
  if (await closed.isVisible()) console.log('[ac88] 閉鎖中の範囲外機能: ' + page.url())
  await expect(page.locator('.pi-spin, .p-progressspinner')).toHaveCount(0)
  expect(errors, '画面がクラッシュしていない').toEqual([])
  return bodyCalls
}

async function detailStatus(page: Page, slug: string): Promise<number> {
  const res = await page.request.get(`${API}/api/v1/teams/${slug}`)
  return res.status()
}

test.describe('AC-0159-88 不在 slug を全画面で開くと「見つかりません」（404 と同じ表示）', () => {
  test.setTimeout(120_000)
  for (const entry of TEAM_ACCESS_LEDGER) {
    test(`${entry.id} ${entry.file}`, async ({ browser }) => {
      await asViewer(browser, MISSING_SLUG_VIEWER, async (page) => {
        expect(await detailStatus(page, MISSING_SLUG), '不在 slug の詳細取得は 404').toBe(404)
        const bodyCalls = await expectNotFound(page, MISSING_SLUG, entry.file)
        expect(bodyCalls, '本文の API を呼んでいない').toEqual([])
      })
    })
  }
})

test.describe('AC-0159-88 非公開チームを権限なしの閲覧者が開くと「見つかりません」（403 と不在 slug は同じ表示・本文 API は 0 件）', () => {
  test('前提の充足（未充足ならこのテストが赤＝非公開チームの検証は未実施）', () => {
    const missing: string[] = []
    if (!PRIVATE_SLUG) missing.push('AC88_PRIVATE_TEAM_SLUG')
    for (const role of REQUIRED_ROLES) {
      if (!VIEWERS.some(v => v.role === role)) missing.push(`AC88_VIEWERS の role=${role}`)
    }
    expect(missing, `未実施: 前提が足りない（実行に必要な環境変数・seed はこのファイルの冒頭を参照）: ${missing.join(', ')}`).toEqual([])
  })

  test('閲覧者の照合: アカウントが互いに別人で、実際のロールが宣言どおり（ラベルだけを信じない）', async ({ browser }) => {
    test.skip(!PRIVATE_SLUG || VIEWERS.length === 0, '前提の充足テストが未実施を報告する')
    const seen = new Map<number, string>()
    for (const v of VIEWERS) {
      const ctx = await browser.newContext({ storageState: await stateOf(browser, v) })
      try {
        const page = await ctx.newPage()
        const me = (await (await page.request.get(`${API}/api/v1/users/me`)).json()) as { data: { id: number } }
        expect(seen.get(me.data.id), `${v.role} は ${seen.get(me.data.id)} と同じアカウント（ユーザーID重複）`).toBeUndefined()
        seen.set(me.data.id, v.role)

        // 実際のロール: 当該チームの権限 API（roleName）。取れなければ自分の所属一覧（/me/teams）の role で補う。
        // 契約上の「非所属・不可視」は 403/404 だけ。500 などの予期しない失敗は非所属扱いにせず赤にする。
        const perm = await page.request.get(`${API}/api/v1/teams/${PRIVATE_SLUG}/me/permissions`)
        let permRole: string | null = null
        if (perm.ok()) {
          permRole = ((await perm.json()) as { data?: { roleName?: string | null } }).data?.roleName ?? null
        }
        else {
          expect([403, 404], `${v.email}: 権限 API が予期しない失敗（${perm.status()}）。非所属とは扱わない`).toContain(perm.status())
        }
        // 所属一覧は HTTP 成功と配列の存在が必須（エラー JSON を空の所属一覧とみなさない）。
        const teamsRes = await page.request.get(`${API}/api/v1/me/teams`)
        expect(teamsRes.ok(), `${v.email}: /me/teams が失敗（${teamsRes.status()}）`).toBe(true)
        const teamsBody = (await teamsRes.json()) as { data?: unknown }
        expect(Array.isArray(teamsBody.data), `${v.email}: /me/teams の data が配列ではない`).toBe(true)
        const mine = teamsBody.data as { slug: string, role: string }[]
        const effective = permRole ?? mine.find(t => t.slug === PRIVATE_SLUG)?.role ?? null

        if (v.role === 'SUPPORTER' || v.role === 'GUEST') {
          expect(effective, `${v.email} は ${v.role} として非公開チームに在籍していない`).toBe(v.role)
        }
        else {
          expect(effective, `${v.email} は ${v.role}（非所属）のはずが非公開チームに ${effective} で在籍している`).toBeNull()
          expect(mine.some(t => t.slug === PRIVATE_SLUG), '所属一覧に非公開チームが含まれている').toBe(false)
        }
        if (v.role === 'OTHER_TEAM_ADMIN') {
          expect(mine.some(t => t.role === 'ADMIN' && t.slug !== PRIVATE_SLUG), '他チームの ADMIN ではない（ADMIN の所属が無い）').toBe(true)
        }
      }
      finally {
        await ctx.close()
      }
    }
    expect(seen.size, '閲覧者のユーザーIDがロール数ぶん別人').toBe(VIEWERS.length)
  })

  test.setTimeout(120_000)
  for (const viewer of VIEWERS.filter(v => PRIVATE_SLUG && (REQUIRED_ROLES as readonly string[]).includes(v.role))) {
    test.describe(`閲覧者 ${viewer.role}`, () => {
      test('非公開チームの詳細取得は 403、不在 slug は 404（別物であることを確認）', async ({ browser }) => {
        await asViewer(browser, viewer, async (page) => {
          expect(await detailStatus(page, PRIVATE_SLUG), '実在する非公開チームは 403').toBe(403)
          expect(await detailStatus(page, MISSING_SLUG), '不在 slug は 404').toBe(404)
        })
      })

      for (const entry of TEAM_ACCESS_LEDGER) {
        test(`${entry.id} ${entry.file}`, async ({ browser }) => {
          await asViewer(browser, viewer, async (page) => {
            const bodyCalls = await expectNotFound(page, PRIVATE_SLUG, entry.file)
            expect(bodyCalls, '本文の API を呼んでいない').toEqual([])
          })
        })
      }
    })
  }
})
