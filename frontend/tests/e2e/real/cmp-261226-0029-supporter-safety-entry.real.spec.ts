/**
 * サポーターの安否確認の入口（CMP-261226-0029）と、チーム名・組織名の表示（CMP-261229-0547）— 実機 E2E
 *
 * 実 BE・実 DB・実ブラウザで、設計書 docs/design/CMP-261226-0029_CMP-261229-0547_safety_check_entry_and_scope_name.md の
 * 受け入れ条件（A-1〜A-13、B-1〜B-12）のうち、画面と配送で確かめられるものを踏む。テスト名の先頭に条件の番号を付ける。
 *
 * - 対象の操作（メニューを開く・安否確認を開く・回答・発動・リマインド・サポーターになる・やめる）は必ず画面から行う。
 *   API・SQL は、前提データの作成・後始末と、保存結果・通知の受信者の確認だけに使う。
 * - 通信の差し替えは、取得の一時的な失敗だけで使う（`page.route` で 503 にする）。権限の取得（me/permissions）は A-9 と
 *   A-13 の登録直後の取り直しの失敗、フォロー状態の取得（follow/status）は A-13 の登録直後の状態の取得の失敗。
 * - サポーターの新規登録は先行リリースで閉鎖中のため、A-13 だけは閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED を開けて行い、
 *   終わったら元に戻す。それ以外は閉鎖したまま、在籍行を SQL で作ったサポーターで確かめる。
 * - プッシュ通知（B-5）は、この spec が立てる受信口を購読先として登録し、BE が実際に送った暗号文を復号して件名と本文を確かめる。
 *   端末での見え方は確かめない。BE に VAPID_PUBLIC_KEY / VAPID_PRIVATE_KEY が要る（無ければ送信されず赤になる）。
 *
 * 実行（使い捨ての DB を使うこと）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   N1P1_MYSQL_CONTAINER=<MySQL コンテナ> N1P1_VALKEY_CONTAINER=<Valkey コンテナ> \
 *   npx playwright test tests/e2e/real/cmp-261226-0029-supporter-safety-entry.real.spec.ts \
 *     -c playwright-real.config.ts --project chromium-real --no-deps --trace off
 * SHOT_DIR を指定すると、主な状態の画面と、ロールごとのメニューの項目一覧（menus.jsonl）をそのフォルダーへ保存する。
 */
import { createDecipheriv, createECDH, hkdfSync, randomBytes } from 'node:crypto'
import { appendFileSync, mkdirSync, readFileSync } from 'node:fs'
import { createServer, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import path from 'node:path'
import { expect, test, type Browser, type BrowserContext, type Locator, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { LANGS, type Lang } from './helpers/admin-i18n'
import { API, FE, createActor, createOrg, createTeam, joinAsMember, must, sql, type Actor } from './helpers/n1p1-world'
import {
  TAG, buildWorld, ids, recipients, resetErrorReportLimit, seedCheck, teardownWorld,
  type SafetyScope, type ScopeType, type World,
} from './helpers/cmp261226-0027-world'

test.use({ storageState: { cookies: [], origins: [] } })
test.setTimeout(420_000)

const DESKTOP = { width: 1280, height: 900 }
const MOBILE = { width: 360, height: 800 }
const MIN_TAP = 44
/** 0027 の土台と同じ台帳に記録し、後始末（teardownWorld）でまとめて消す。 */
const LEDGER = path.resolve('tests', 'e2e', '.auth', 'cmp261226-0027-assets.json')
const CLOSURE_KEY = 'FEATURE_EXTENDED_SCOPE_ENABLED'
/** チーム・組織のトップ（親シェルの枠）と、個別ページの枠（layouts/team・organization）で開くページ。 */
const FRAMES = [['トップ', ''], ['個別ページ', '/annual-plan']] as const

const common = (lang: Lang) => JSON.parse(readFileSync(path.resolve('app/locales', lang, 'common.json'), 'utf-8')) as { common: Record<string, string> }
const ja = common('ja').common
const FOLLOW_CONFIRM = 'やめる'
const ENTRY_LABEL = '安否確認'

/** 期待する文面。訳のファイルを読まずに書き下し、種別・名前・タイトルの並びを固定する。 */
const NOTICE: Record<Lang, { type: Record<ScopeType, string>; activated: Record<ScopeType, string>; reminder: Record<ScopeType, string> }> = {
  ja: {
    type: { TEAM: 'チーム', ORGANIZATION: '組織' },
    activated: { TEAM: 'チーム「%n」の安否確認「%t」が届きました。至急回答をお願いします。', ORGANIZATION: '組織「%n」の安否確認「%t」が届きました。至急回答をお願いします。' },
    reminder: { TEAM: 'チーム「%n」の安否確認「%t」に未回答です。至急回答をお願いします。', ORGANIZATION: '組織「%n」の安否確認「%t」に未回答です。至急回答をお願いします。' },
  },
  en: {
    type: { TEAM: 'Team', ORGANIZATION: 'Organization' },
    activated: { TEAM: 'Team "%n": you have received a safety check: "%t". Please respond urgently.', ORGANIZATION: 'Organization "%n": you have received a safety check: "%t". Please respond urgently.' },
    reminder: { TEAM: 'Team "%n": you have not responded to the safety check: "%t". Please respond urgently.', ORGANIZATION: 'Organization "%n": you have not responded to the safety check: "%t". Please respond urgently.' },
  },
  zh: {
    type: { TEAM: '团队', ORGANIZATION: '组织' },
    activated: { TEAM: '团队“%n”向您发送了安全确认“%t”，请立即回复。', ORGANIZATION: '组织“%n”向您发送了安全确认“%t”，请立即回复。' },
    reminder: { TEAM: '您尚未回复团队“%n”的安全确认“%t”，请立即回复。', ORGANIZATION: '您尚未回复组织“%n”的安全确认“%t”，请立即回复。' },
  },
  ko: {
    type: { TEAM: '팀', ORGANIZATION: '조직' },
    activated: { TEAM: '팀 「%n」의 안전 확인 「%t」이(가) 도착했습니다. 즉시 응답해 주세요.', ORGANIZATION: '조직 「%n」의 안전 확인 「%t」이(가) 도착했습니다. 즉시 응답해 주세요.' },
    reminder: { TEAM: '팀 「%n」의 안전 확인 「%t」에 아직 응답하지 않았습니다. 즉시 응답해 주세요.', ORGANIZATION: '조직 「%n」의 안전 확인 「%t」에 아직 응답하지 않았습니다. 즉시 응답해 주세요.' },
  },
  es: {
    type: { TEAM: 'Equipo', ORGANIZATION: 'Organización' },
    activated: { TEAM: 'Equipo «%n»: has recibido una verificación de seguridad: «%t». Responde con urgencia.', ORGANIZATION: 'Organización «%n»: has recibido una verificación de seguridad: «%t». Responde con urgencia.' },
    reminder: { TEAM: 'Equipo «%n»: no has respondido a la verificación de seguridad: «%t». Responde con urgencia.', ORGANIZATION: 'Organización «%n»: no has respondido a la verificación de seguridad: «%t». Responde con urgencia.' },
  },
  de: {
    type: { TEAM: 'Team', ORGANIZATION: 'Organisation' },
    activated: { TEAM: 'Team „%n“: Du hast einen Sicherheitscheck erhalten: „%t“. Bitte antworte umgehend.', ORGANIZATION: 'Organisation „%n“: Du hast einen Sicherheitscheck erhalten: „%t“. Bitte antworte umgehend.' },
    reminder: { TEAM: 'Team „%n“: Du hast auf den Sicherheitscheck noch nicht geantwortet: „%t“. Bitte antworte umgehend.', ORGANIZATION: 'Organisation „%n“: Du hast auf den Sicherheitscheck noch nicht geantwortet: „%t“. Bitte antworte umgehend.' },
  },
}
/** 名前・タイトルに `{0}` や `$` が入っても壊れないよう、置換は関数で行う。 */
const fill = (template: string, name: string, title: string): string => template.replace(/%[nt]/g, (m) => (m === '%n' ? name : title))

let world: World
/** 非公開の組織（サポーターも回答できる）と、正式メンバー限定のチーム（サポーターには入口なし）。 */
let privateOrg: SafetyScope
let privateTeam: SafetyScope
/** 他チーム（world.otherTeam）のサポーター。 */
let otherSupporter: Actor

const label = (type: ScopeType) => (type === 'TEAM' ? 'チーム' : '組織')
const kindOf = (type: ScopeType) => (type === 'TEAM' ? 'teams' : 'organizations')
const topOf = (scope: SafetyScope) => scope.path.replace(/\/safety$/, '')
const withPath = (type: ScopeType, scope: { slug: string; numericId: number; name: string }): SafetyScope => ({ ...scope, type, path: `/${kindOf(type)}/${scope.slug}/safety` })

async function newScope(owner: Actor, type: ScopeType, name: string, visibility = 'PUBLIC'): Promise<SafetyScope> {
  return withPath(type, await (type === 'TEAM' ? createTeam : createOrg)(owner, name, visibility, LEDGER))
}
/** サポーターの登録は閉鎖中なので、在籍行を直接作る（前提）。 */
function enrollSupporter(scope: SafetyScope, user: Actor): void {
  sql(`INSERT INTO memberships (user_id, scope_type, scope_id, role_kind) VALUES (${user.id}, '${scope.type}', ${scope.numericId}, 'SUPPORTER');`)
}

test.beforeAll(async () => {
  test.setTimeout(300_000)
  world = await buildWorld()
  otherSupporter = await createActor('c0029osp')
  enrollSupporter(world.otherTeam, otherSupporter)
  privateOrg = await newScope(world.admin, 'ORGANIZATION', `0029非公開組織${TAG}`, 'PRIVATE')
  privateTeam = await newScope(world.admin, 'TEAM', `0029非公開チーム${TAG}`, 'MEMBERS_AND_ABOVE')
  for (const scope of [privateOrg, privateTeam]) enrollSupporter(scope, world.supporter)
  await joinAsMember('teams', world.admin, privateTeam.slug, world.member)
  await joinAsMember('organizations', world.admin, privateOrg.slug, world.member)
})
test.afterAll(async () => {
  expect(await teardownWorld(world), '後始末').toEqual([])
})

// ── 画面を開く・見張る ────────────────────────────────────────────────

interface Session {
  context: BrowserContext
  page: Page
  /** API の 4xx/5xx（`409 POST /api/...`）。 */
  failures: string[]
  /** 未捕捉の例外と、コンソールのエラー（失敗した通信をブラウザが写した行を除く）。 */
  errors: string[]
  calls: string[]
}
const sessions: Session[] = []

async function signIn(browser: Browser, actor: Actor | null, viewport = DESKTOP): Promise<Session> {
  resetErrorReportLimit()
  const context = await browser.newContext({
    baseURL: FE, storageState: { cookies: [], origins: [] }, locale: 'ja-JP', timezoneId: 'Asia/Tokyo', viewport, deviceScaleFactor: 2,
  })
  const page = await context.newPage()
  page.setDefaultTimeout(20_000)
  const session: Session = { context, page, failures: [], errors: [], calls: [] }
  sessions.push(session)
  if (actor) await loginViaApi(page, actor, { apiBaseUrl: API })
  page.on('request', (r) => {
    const url = new URL(r.url())
    if (r.method() !== 'OPTIONS' && url.pathname.startsWith('/api/')) session.calls.push(`${r.method()} ${url.pathname}`)
  })
  page.on('response', (r) => {
    const url = new URL(r.url())
    if (url.origin === new URL(API).origin && r.status() >= 400) session.failures.push(`${r.status()} ${r.request().method()} ${url.pathname}`)
  })
  page.on('pageerror', (e) => session.errors.push(`pageerror ${e.message}`))
  page.on('console', (m) => {
    if (m.type() === 'error' && !m.text().startsWith('Failed to load resource')) session.errors.push(`console ${m.text()}`)
  })
  return session
}
test.afterEach(async () => {
  for (const session of sessions.splice(0)) await session.context.close()
})

async function openPage(page: Page, target: string): Promise<void> {
  await page.goto(target, { waitUntil: 'domcontentloaded' })
  await page.waitForFunction(() => {
    const el = document.querySelector('#__nuxt')
    return el !== null && '__vue_app__' in el && el.childElementCount > 0
  }, undefined, { timeout: 30_000 })
  await page.waitForLoadState('networkidle')
}
/** 失敗した通信も画面のエラーも無い。 */
function expectClean(session: Session, where: string): void {
  expect.soft(session.failures, `${where} 4xx/5xx の応答`).toEqual([])
  expect.soft(session.errors, `${where} コンソールエラー`).toEqual([])
  session.failures.length = 0
  session.errors.length = 0
}
async function shot(page: Page, name: string): Promise<void> {
  if (!process.env.SHOT_DIR) return
  // ドロワーなどの動きが終わった状態を撮る（回り続ける読み込み表示は待たない）
  await page.waitForTimeout(400)
  await page.screenshot({ path: path.join(process.env.SHOT_DIR, `${name}.png`) })
}
async function expectNoOverflow(page: Page, where: string): Promise<void> {
  expect.soft(await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth), `${where} 横はみ出し`).toBeLessThanOrEqual(0)
}
async function expectTapSize(target: Locator, where: string): Promise<void> {
  const box = (await target.boundingBox())!
  expect.soft(Math.round(box.width), `${where} の幅`).toBeGreaterThanOrEqual(MIN_TAP)
  expect.soft(Math.round(box.height), `${where} の高さ`).toBeGreaterThanOrEqual(MIN_TAP)
}
/** 以後、再読み込みが起きると消える印。 */
const markPage = (page: Page) => page.evaluate(() => { (window as unknown as { __e2eMark?: number }).__e2eMark = 1 })
const expectNotReloaded = async (page: Page) =>
  expect(await page.evaluate(() => (window as unknown as { __e2eMark?: number }).__e2eMark), '再読み込みしていない').toBe(1)

// ── 画面の部品 ────────────────────────────────────────────────────────

const toggleOf = (page: Page) => page.getByTestId('scope-sidebar-toggle')
const drawerOf = (page: Page) => page.locator('.p-drawer')
const navOf = (page: Page) => page.locator('.p-drawer nav')
const entryOf = (page: Page, scope: SafetyScope) => page.locator(`.p-drawer nav a[href="${scope.path}"]`)
const headerName = (page: Page) => page.getByTestId('safety-scope-name')
const detailName = (page: Page) => page.getByTestId('safety-detail-scope-name')
const detail = (page: Page) => page.getByTestId('safety-check-detail')
const item = (page: Page, id: number) => page.getByTestId(`safety-check-item-${id}`)

async function openMenu(page: Page): Promise<void> {
  await page.waitForLoadState('networkidle')
  await toggleOf(page).click()
  await expect(navOf(page)).toBeVisible()
}
async function closeMenu(page: Page): Promise<void> {
  await page.keyboard.press('Escape')
  await expect(drawerOf(page)).toHaveCount(0)
}
/** A-4・A-5: メニューは安否確認の1項目だけで、分類の見出しもほかの表示も無い。 */
async function expectOnlySafety(page: Page, scope: SafetyScope, entryLabel?: string): Promise<void> {
  await expect(entryOf(page, scope)).toBeVisible()
  await expect(navOf(page).locator('a')).toHaveCount(1)
  await expect(navOf(page).locator('button')).toHaveCount(0)
  if (entryLabel) await expect(navOf(page)).toHaveText(entryLabel)
  await expect(drawerOf(page).getByTestId('load-error-state')).toHaveCount(0)
}
async function expectEmptyMenu(page: Page): Promise<void> {
  await expect(navOf(page).getByTestId('scope-sidebar-empty')).toHaveText(ja.noAvailableMenu!)
  await expect(navOf(page).locator('a')).toHaveCount(0)
  await expect(navOf(page).locator('button')).toHaveCount(0)
}
async function respondSafe(page: Page): Promise<void> {
  await page.getByTestId('safety-respond-SAFE').check()
  const [response] = await Promise.all([
    page.waitForResponse((r) => r.request().method() === 'POST' && /\/safety-checks\/\d+\/respond$/.test(new URL(r.url()).pathname)),
    page.getByTestId('safety-respond-submit').click(),
  ])
  expect(response.status()).toBe(201)
  await expect(page.getByTestId('safety-my-response')).toBeVisible()
}
const savedResponse = (checkId: number, actor: Actor) =>
  sql(`SELECT status FROM safety_responses WHERE safety_check_id=${checkId} AND user_id=${actor.id};`)
const notificationId = (checkId: number, actor: Actor, type: 'SAFETY_CHECK' | 'SAFETY_CHECK_REMINDER') =>
  Number(sql(`SELECT MAX(id) FROM notifications WHERE user_id=${actor.id} AND source_type='SAFETY_CHECK' AND source_id=${checkId} AND notification_type='${type}';`))
const noticeRow = (page: Page, id: number) => page.locator(`[data-notification-id="${id}"]`)

/** 画面のヘッダーのベルからお知らせの一覧へ移る（再読み込みしない移動）。 */
async function goToNoticesByBell(page: Page): Promise<void> {
  await page.locator('button:has(.pi-bell)').first().click()
  await page.locator('.p-popover .notif-row').first().click()
  await page.waitForURL('**/notifications')
}

// ── A-1〜A-5・A-12: メニューから開いて回答する ─────────────────────────

const ENTRY_SCOPES: [string, () => SafetyScope][] = [
  ['公開チーム', () => world.team], ['公開組織', () => world.org], ['非公開組織', () => privateOrg],
]
for (const [name, get] of ENTRY_SCOPES) {
  test(`A-1〜A-5・A-12 ${name}: サポーターが、トップと個別ページのメニューから安否確認を開いて回答できる（PC・360px）`, async ({ browser }) => {
    const scope = get()
    const session = await signIn(browser, world.supporter)
    const { page } = session
    for (const viewport of [DESKTOP, MOBILE]) {
      await page.setViewportSize(viewport)
      for (const [frame, suffix] of FRAMES) {
        const where = `${name}-${frame}-${viewport.width}`
        const title = `Entry-${where}-${TAG}`
        const id = await seedCheck(world.admin, scope, title)
        await openPage(page, `${topOf(scope)}${suffix}`)
        await expectNoOverflow(page, `${where} 開いた直後`)
        await openMenu(page)
        await expectOnlySafety(page, scope, ENTRY_LABEL)
        await expectNoOverflow(page, `${where} メニュー`)
        await shot(page, `A1-menu-${where}`)
        if (viewport === MOBILE) {
          await expectTapSize(entryOf(page, scope), `${where} 安否確認の項目`)
          await expectTapSize(drawerOf(page).locator('.p-drawer-close-button'), `${where} 閉じるボタン`)
          await closeMenu(page)
          await expectTapSize(toggleOf(page), `${where} ハンバーガー`)
          await openMenu(page)
        }
        // 開いたページそのものの既存の失敗（個別ページは機能ごとの認可が掛かる）は対象外。安否確認へ移ってからを見る
        session.failures.length = 0
        session.errors.length = 0
        await entryOf(page, scope).click()
        await page.waitForURL(`**${scope.path}`)
        await expect(drawerOf(page)).toHaveCount(0)
        await expect(headerName(page)).toHaveText(`${label(scope.type)} ${scope.name}`)
        await item(page, id).click()
        await expect(detail(page).getByRole('heading', { level: 2 })).toHaveText(title)
        await expect(detailName(page)).toHaveText(`${label(scope.type)} ${scope.name}`)
        if (viewport === MOBILE) await expectTapSize(page.getByTestId('safety-respond-submit'), `${where} 回答ボタン`)
        await expectNoOverflow(page, `${where} 回答前`)
        await shot(page, `A1-form-${where}`)
        await respondSafe(page)
        expect(savedResponse(id, world.supporter)).toBe('SAFE')
        await expectNoOverflow(page, `${where} 回答後`)
        // 安否確認の画面でも、同じメニューが出る（A-3）
        await openMenu(page)
        await expectOnlySafety(page, scope, ENTRY_LABEL)
        await closeMenu(page)
        expectClean(session, where)
      }
    }
  })
}

// ── A-8: 表示設定で非表示・モジュール無効 ─────────────────────────────

for (const type of ['TEAM', 'ORGANIZATION'] as const) {
  /** サポーターのトップ・個別ページのメニューが空の案内になり、メンバーのメニューは残っている。 */
  const expectEmptyForSupporter = async (browser: Browser, scope: SafetyScope, state: string, memberSees: boolean): Promise<Session> => {
    const supporter = await signIn(browser, world.supporter, MOBILE)
    for (const [frame, suffix] of FRAMES) {
      await openPage(supporter.page, `${topOf(scope)}${suffix}`)
      await openMenu(supporter.page)
      await expectEmptyMenu(supporter.page)
      await expectNoOverflow(supporter.page, `${state} ${frame}`)
      await shot(supporter.page, `A8-${state}-${type}-${frame}`)
    }
    const { page } = await signIn(browser, world.member)
    await openPage(page, topOf(scope))
    await openMenu(page)
    await expect.poll(() => navOf(page).locator('a').count()).toBeGreaterThan(5)
    await expect(entryOf(page, scope)).toHaveCount(memberSees ? 1 : 0)
    return supporter
  }

  test(`A-8 ${label(type)}: 表示設定でサポーターに非表示なら空の案内になり、お知らせからの回答はできる`, async ({ browser }) => {
    const scope = type === 'TEAM' ? world.team : world.org
    const setPolicy = (supporterVisible: boolean) =>
      must(world.admin, 'PUT', `/api/v1/${kindOf(type)}/${scope.slug}/feature-display-policies`, { features: [{ featureKey: 'safety', memberVisible: true, supporterVisible }] })
    const id = await seedCheck(world.admin, scope, `Hidden-${type}-${TAG}`)
    let page: Page
    try {
      await setPolicy(false)
      page = (await expectEmptyForSupporter(browser, scope, 'policy', true)).page
      await openPage(page, '/notifications')
      await noticeRow(page, notificationId(id, world.supporter, 'SAFETY_CHECK')).click()
      await waitForCheck(page, scope, id)
      await respondSafe(page)
      expect(savedResponse(id, world.supporter)).toBe('SAFE')
    } finally {
      await setPolicy(true)
    }
    await openPage(page, topOf(scope))
    await openMenu(page)
    await expectOnlySafety(page, scope, ENTRY_LABEL)
  })

  test(`A-8 ${label(type)}: モジュールが無効なら空の案内になる`, async ({ browser }) => {
    // 安否確認は常時有効の種別で、チーム・組織ごとの切り替えは無い。無効になるのは運営がモジュールを止めたときだけ（全体に効く。必ず戻す）。
    // 停止は、開いたことのあるスコープのメニューには最大 30 分反映されない（teamModules・orgModules のキャッシュが消えない。main からある問題で本件の範囲外）。
    // ここではメニューの表示だけを確かめるため、まだ誰も開いていないスコープを使う。
    const scope = await newScope(world.admin, type, `0029停止${TAG}`)
    enrollSupporter(scope, world.supporter)
    await joinAsMember(kindOf(type), world.admin, scope.slug, world.member)
    const moduleId = Number(sql("SELECT id FROM module_definitions WHERE slug='safety_check';"))
    const setModule = (isActive: boolean) => must(world.operator, 'PATCH', `/api/v1/system-admin/modules/${moduleId}/active`, { isActive })
    try {
      await setModule(false)
      await expectEmptyForSupporter(browser, scope, 'module-off', false)
    } finally {
      await setModule(true)
    }
  })
}
async function waitForCheck(page: Page, scope: SafetyScope, id: number): Promise<void> {
  await page.waitForURL((url) => `${url.pathname}${url.search}` === `${scope.path}?check=${id}`)
  await expect(detail(page)).toBeVisible()
}

// ── A-9: 権限の取得の一時的な失敗（通信の差し替えを使う） ───

/** 権限（me/permissions）またはフォロー状態（follow/status）の取得を、`on` の間だけ 503 にする。通信の差し替えはこの 1 か所だけ。 */
async function failGet(page: Page, scope: SafetyScope, tail: 'me/permissions' | 'follow/status'): Promise<{ on: boolean }> {
  const outage = { on: true }
  await page.route((url) => url.pathname === `/api/v1/${kindOf(scope.type)}/${scope.slug}/${tail}`, async (route) => {
    if (!outage.on || route.request().method() !== 'GET') return route.continue()
    await route.fulfill({
      status: 503, contentType: 'application/json', body: JSON.stringify({ error: { code: 'COMMON_999', message: 'temporarily unavailable' } }),
      headers: { 'access-control-allow-origin': new URL(FE).origin, 'access-control-allow-credentials': 'true' },
    })
  })
  return outage
}

for (const type of ['TEAM', 'ORGANIZATION'] as const) {
  test(`A-9 ${label(type)}: 権限の取得が一時的に失敗したらエラーと再試行が出て、再試行でメニューが戻る【通信の差し替えあり】`, async ({ browser }) => {
    const scope = type === 'TEAM' ? world.team : world.org
    const session = await signIn(browser, world.supporter, MOBILE)
    const { page } = session
    const outage = await failGet(page, scope, 'me/permissions')
    for (const [frame, suffix] of FRAMES) {
      outage.on = true
      await openPage(page, `${topOf(scope)}${suffix}`)
      const notice = page.getByTestId('scope-menu-load-error')
      await expect(notice, frame).toHaveCount(1)
      await expect(notice).toContainText(ja.menuLoadFailed!)
      await expect(toggleOf(page)).toHaveCount(0)
      await expectNoOverflow(page, `${frame} エラー`)
      const retry = notice.getByRole('button')
      await expect(retry).toHaveCount(1)
      await expectTapSize(retry, `${label(type)} ${frame} 再試行`)
      await shot(page, `A9-error-${type}-${frame}`)
      outage.on = false
      await retry.click()
      await expect(toggleOf(page)).toBeVisible()
      await expect(notice).toHaveCount(0)
      await openMenu(page)
      await expectOnlySafety(page, scope, ENTRY_LABEL)
    }
  })
}

test('A-9 学校チーム: サポーターには出欠権限も所属一覧も取りに行かず、関係のないエラーを出さない', async ({ browser }) => {
  const scope = await newScope(world.admin, 'TEAM', `0029学校${TAG}`)
  sql(`UPDATE teams SET template='SCHOOL' WHERE id=${scope.numericId};`)
  enrollSupporter(scope, world.supporter)
  const session = await signIn(browser, world.supporter)
  for (const [frame, suffix] of FRAMES) {
    session.calls.length = 0
    await openPage(session.page, `${topOf(scope)}${suffix}`)
    await openMenu(session.page)
    await expectOnlySafety(session.page, scope, ENTRY_LABEL)
    expect(session.calls.filter((c) => /attendance.*permissions|permissions.*attendance/.test(c)), frame).toEqual([])
  }
})

// ── A-6・A-7・A-11・B-11: ロール横断と URL 直打ち ──────────────────────

/** メニューの全項目（分類が閉じていても DOM にはある）。 */
async function menuHrefs(page: Page): Promise<string[]> {
  await openMenu(page)
  await expect(navOf(page).locator('a').first()).toBeAttached()
  await page.waitForLoadState('networkidle')
  return navOf(page).locator('a').evaluateAll((nodes) => nodes.map((n) => n.getAttribute('href') ?? ''))
}

for (const type of ['TEAM', 'ORGANIZATION'] as const) {
  test(`A-7 ${label(type)}: 管理者・副管理者・一般メンバーには、従来どおり分類の見出しと安否確認以外の項目も出る`, async ({ browser }) => {
    const scope = type === 'TEAM' ? world.team : world.org
    const seen: Record<string, string[]> = {}
    for (const actor of [world.admin, world.deputy, world.member]) {
      const session = await signIn(browser, actor)
      const { page } = session
      for (const [frame, suffix] of FRAMES) {
        await openPage(page, `${topOf(scope)}${suffix}`)
        const hrefs = await menuHrefs(page)
        expect(hrefs, `${actor.label} ${frame}`).toContain(scope.path)
        expect(hrefs.length, `${actor.label} ${frame}`).toBeGreaterThan(5)
        expect(await navOf(page).locator('button').count(), `${actor.label} ${frame} の分類の見出し`).toBeGreaterThan(1)
        seen[`${actor.label}-${frame}`] = hrefs
        await shot(page, `A7-${type}-${actor.label}-${frame}`)
        if (process.env.SHOT_DIR) {
          mkdirSync(process.env.SHOT_DIR, { recursive: true })
          const texts = (await navOf(page).locator('a, button').allTextContents()).map((t) => t.trim())
          appendFileSync(path.join(process.env.SHOT_DIR, 'menus.jsonl'),
            `${JSON.stringify({ type, role: actor.label.replace('c1334', ''), frame, hrefs: hrefs.map((h) => h.replaceAll(scope.slug, '{slug}')), texts })}\n`)
        }
      }
    }
    // 管理者にだけ見える項目がある（ロールの段が保たれている）
    expect(seen['c1334adm-トップ']!.length).toBeGreaterThan(seen['c1334mem-トップ']!.length)
  })
}

const OUTSIDE_SCOPES: [string, () => SafetyScope, boolean][] = [
  ['公開チーム', () => world.team, true], ['公開組織', () => world.org, true],
  ['非公開チーム', () => privateTeam, false], ['非公開組織', () => privateOrg, false],
]
for (const [name, get, isPublic] of OUTSIDE_SCOPES) {
  test(`A-6・A-11・B-11 ${name}: GUEST・未所属・他チームのサポーター・運営・未ログインには、URL を直打ちしてもメニューも安否確認も出ない`, async ({ browser }) => {
    const scope = get()
    const title = `Outside-${scope.type}-${TAG}`
    const id = await seedCheck(world.admin, scope, title)
    const viewers: [string, Actor | null][] = [
      ['guest', world.guest], ['enrolled-guest', world.enrolledGuest], ['outsider', world.outsider],
      ['other-supporter', otherSupporter], ['operator', world.operator], ['anonymous', null],
    ]
    // 非公開チームのサポーターは、在籍していても入口なし（A-11）
    if (scope === privateTeam) viewers.unshift(['supporter', world.supporter])
    for (const [who, actor] of viewers) {
      const session = await signIn(browser, actor)
      const { page } = session
      for (const target of [topOf(scope), `${topOf(scope)}/annual-plan`, scope.path, `${scope.path}?check=${id}`]) {
        const where = `${name} ${who} ${target.replace(scope.slug, '{slug}').replace(String(id), '{id}')}`
        await openPage(page, target)
        await expect(page.locator('main, [data-testid="scope-not-found"]').first()).toBeVisible()
        await page.waitForLoadState('networkidle')
        // 在籍行の残る GUEST（過去のデータの形）は、権限の API が MEMBER を返すので以前からメンバーと同じメニューが出る。
        // 本件の変更ではないため、公開スコープのメニューの有無だけは対象外にし、安否確認の中身が出ないことは確かめる
        const servedAsMember = who === 'enrolled-guest' && isPublic
        if (!servedAsMember) await expect(toggleOf(page), `${where} ハンバーガー`).toHaveCount(0)
        await expect(page.getByTestId('scope-menu-load-error'), `${where} 権限エラー`).toHaveCount(0)
        await expect(page.locator(`a[href="${scope.path}"]`), `${where} 入口`).toHaveCount(0)
        await expect(page.getByText(title), `${where} 安否確認の題名`).toHaveCount(0)
        await expect(page.getByTestId('safety-respond-submit'), `${where} 回答欄`).toHaveCount(0)
        await expect(detailName(page), `${where} 詳細の名前`).toHaveCount(0)
        // 公開のチーム・組織は、名前そのものが誰にでも見える情報。見えてはならないのは非公開の名前
        if (!isPublic) await expect(page.getByText(scope.name), `${where} 名前`).toHaveCount(0)
        if (target === scope.path) {
          if (process.env.SHOT_DIR) appendFileSync(path.join(process.env.SHOT_DIR, 'outside.txt'), `${where}: ${new URL(page.url()).pathname} name=${await headerName(page).count()} :: ${(await page.locator('body').innerText()).replace(/\s+/g, ' ').slice(-260)}\n`)
          await shot(page, `A6-${name}-${who}`)
        }
      }
      expect(session.errors.filter((e) => e.startsWith('pageerror')), `${name} ${who}`).toEqual([])
    }
  })
}

// ── B-1〜B-3・B-9・B-10: 同名のチームと組織を見分ける（6 言語） ─────────

test('B-1〜B-3・B-9・B-10: 同名のチームと組織から同じ題名で届いた発動とリマインドを、6 言語のお知らせと画面で見分けられる', async ({ browser }) => {
  test.setTimeout(600_000)
  const name = `青空クラブ${TAG}`
  const title = `台風接近に伴う確認${TAG}`
  const readers = {} as Record<Lang, Actor>
  for (const lang of LANGS) {
    readers[lang] = await createActor(`c0029l${lang}`)
    sql(`UPDATE users SET locale='${lang}' WHERE id=${readers[lang].id};`)
  }
  const twins = { TEAM: await newScope(world.admin, 'TEAM', name), ORGANIZATION: await newScope(world.admin, 'ORGANIZATION', name) }
  for (const scope of Object.values(twins)) for (const reader of Object.values(readers)) enrollSupporter(scope, reader)

  // 発動とリマインドは管理者が画面から行う
  const admin = await signIn(browser, world.admin)
  const checkIds = {} as Record<ScopeType, number>
  for (const type of ['TEAM', 'ORGANIZATION'] as const) {
    const scope = twins[type]
    await openPage(admin.page, scope.path)
    // B-9: 記録が 0 件でも、見出しに種別と名前が出る
    await expect(headerName(admin.page)).toHaveText(`${label(type)} ${name}`)
    await expect(admin.page.locator('[data-testid^="safety-check-item-"]')).toHaveCount(0)
    await shot(admin.page, `B9-empty-${type}`)
    await admin.page.getByTestId('safety-check-start').click()
    await admin.page.getByTestId('safety-trigger-title').fill(title)
    const [created] = await Promise.all([
      admin.page.waitForResponse((r) => r.request().method() === 'POST' && new URL(r.url()).pathname === '/api/v1/safety-checks'),
      admin.page.getByTestId('safety-trigger-submit').click(),
    ])
    expect(created.status()).toBe(201)
    const id = ((await created.json()) as { data: { id: number } }).data.id
    checkIds[type] = id
    const everyone = ids(world.admin, ...Object.values(readers))
    await expect.poll(() => recipients(id, 'SAFETY_CHECK'), { timeout: 30_000 }).toEqual(everyone)
    await expect(detailName(admin.page)).toHaveText(`${label(type)} ${name}`)
    await admin.page.getByTestId('safety-check-remind').click()
    await expect.poll(() => recipients(id, 'SAFETY_CHECK_REMINDER'), { timeout: 30_000 }).toEqual(everyone)
  }
  expectClean(admin, '発動とリマインド')

  for (const lang of LANGS) {
    const reader = readers[lang]
    const session = await signIn(browser, reader, MOBILE)
    const { page } = session
    await openPage(page, '/notifications')
    await expect(page.locator('html')).toHaveAttribute('lang', new RegExp(`^${lang}`))
    for (const type of ['TEAM', 'ORGANIZATION'] as const) {
      for (const [kind, texts] of [['SAFETY_CHECK', NOTICE[lang].activated], ['SAFETY_CHECK_REMINDER', NOTICE[lang].reminder]] as const) {
        await expect(noticeRow(page, notificationId(checkIds[type], reader, kind)), `${lang} ${type} ${kind}`).toContainText(fill(texts[type], name, title))
      }
    }
    await expectNoOverflow(page, `お知らせ ${lang}`)
    await shot(page, `B1-notifications-${lang}`)
    await markPage(page)
    for (const type of ['TEAM', 'ORGANIZATION'] as const) {
      const expected = `${NOTICE[lang].type[type]} ${name}`
      // 2 つ目へは、安否確認の画面からベル → お知らせで移る（再読み込みなし）
      if (type === 'ORGANIZATION') await goToNoticesByBell(page)
      await noticeRow(page, notificationId(checkIds[type], reader, type === 'TEAM' ? 'SAFETY_CHECK' : 'SAFETY_CHECK_REMINDER')).click()
      await waitForCheck(page, twins[type], checkIds[type])
      await expect(headerName(page), `${lang} ${type} 見出し`).toHaveText(expected)
      await expect(detailName(page), `${lang} ${type} 詳細`).toHaveText(expected)
      await expectNoOverflow(page, `安否確認 ${lang} ${type}`)
      await shot(page, `B10-detail-${lang}-${type}`)
      await openMenu(page)
      await expectOnlySafety(page, twins[type])
      await closeMenu(page)
    }
    await expectNotReloaded(page)
    expectClean(session, lang)
  }
})

test('B-9: チーム A から B へ画面の中で移ると、見出しと詳細の名前が切り替わる', async ({ browser }) => {
  const a = await newScope(world.admin, 'TEAM', `切替A${TAG}`)
  const b = await newScope(world.admin, 'TEAM', `切替B${TAG}`)
  const checks = new Map<SafetyScope, number>()
  for (const scope of [a, b]) {
    enrollSupporter(scope, world.supporter)
    checks.set(scope, await seedCheck(world.admin, scope, `Switch-${TAG}`))
  }
  const session = await signIn(browser, world.supporter)
  const { page } = session
  const expectShown = async (scope: SafetyScope, other: SafetyScope) => {
    await expect(headerName(page)).toHaveText(`チーム ${scope.name}`)
    await expect(detailName(page)).toHaveText(`チーム ${scope.name}`)
    await expect(page.getByText(other.name)).toHaveCount(0)
  }
  await openPage(page, '/notifications')
  await markPage(page)
  await noticeRow(page, notificationId(checks.get(a)!, world.supporter, 'SAFETY_CHECK')).click()
  await waitForCheck(page, a, checks.get(a)!)
  await expectShown(a, b)
  await goToNoticesByBell(page)
  await noticeRow(page, notificationId(checks.get(b)!, world.supporter, 'SAFETY_CHECK')).click()
  await waitForCheck(page, b, checks.get(b)!)
  await expectShown(b, a)
  await openMenu(page)
  await expectOnlySafety(page, b, ENTRY_LABEL)
  await closeMenu(page)
  // お知らせを挟まず、同じ画面の部品のまま A へ移る場合（ルーターへの直接の遷移。補助の確認）
  await page.evaluate((to) => {
    const app = (document.querySelector('#__nuxt') as unknown as { __vue_app__: { config: { globalProperties: { $router: { push: (to: string) => Promise<unknown> } } } } }).__vue_app__
    return app.config.globalProperties.$router.push(to).then(() => undefined)
  }, `${a.path}?check=${checks.get(a)}`)
  await expectShown(a, b)
  await openMenu(page)
  await expectOnlySafety(page, a, ENTRY_LABEL)
  await expectNotReloaded(page)
  expectClean(session, '切り替え')
})

test('B-4: 名前や題名に {0} と \' が入っても、そのまま表示される', async ({ browser }) => {
  const name = `O'Neil {0} FC ${TAG}`
  const title = `It's {1} "check" ${TAG}`
  const scope = await newScope(world.admin, 'TEAM', name)
  enrollSupporter(scope, world.supporter)
  await joinAsMember('teams', world.admin, scope.slug, world.silent)
  const id = await seedCheck(world.admin, scope, title)
  for (const [actor, lang] of [[world.supporter, 'ja'], [world.silent, 'en']] as const) {
    const { page } = await signIn(browser, actor)
    await openPage(page, '/notifications')
    const row = noticeRow(page, notificationId(id, actor, 'SAFETY_CHECK'))
    await expect(row).toContainText(fill(NOTICE[lang].activated.TEAM, name, title))
    await row.click()
    await waitForCheck(page, scope, id)
    await expect(headerName(page)).toHaveText(`${NOTICE[lang].type.TEAM} ${name}`)
    await expect(detail(page).getByRole('heading', { level: 2 })).toHaveText(title)
  }
})

// ── B-5・B-12: 長い名前とプッシュ通知 ─────────────────────────────────

/** RFC 8188（aes128gcm）/ RFC 8291 の Web Push の暗号文を、購読者の鍵で復号する。 */
function decryptPush(body: Buffer, receiver: ReturnType<typeof createECDH>, auth: Buffer): string {
  const salt = body.subarray(0, 16)
  const keyLength = body[20]!
  const senderPublic = body.subarray(21, 21 + keyLength)
  const encrypted = body.subarray(21 + keyLength)
  const secret = receiver.computeSecret(senderPublic)
  const ikm = Buffer.from(hkdfSync('sha256', secret, auth, Buffer.concat([Buffer.from('WebPush: info\0'), receiver.getPublicKey(), senderPublic]), 32))
  const key = Buffer.from(hkdfSync('sha256', ikm, salt, Buffer.from('Content-Encoding: aes128gcm\0'), 16))
  const nonce = Buffer.from(hkdfSync('sha256', ikm, salt, Buffer.from('Content-Encoding: nonce\0'), 12))
  const decipher = createDecipheriv('aes-128-gcm', key, nonce)
  decipher.setAuthTag(encrypted.subarray(-16))
  const plain = Buffer.concat([decipher.update(encrypted.subarray(0, -16)), decipher.final()])
  return plain.subarray(0, plain.lastIndexOf(2)).toString('utf8')
}

for (const type of ['TEAM', 'ORGANIZATION'] as const) {
  test(`B-5・B-12 ${label(type)}: 100 字の名前と 200 字の題名でも、360px で横にはみ出さず、プッシュ通知の本文に名前が全部残る`, async ({ browser }) => {
    // チームは空白の無い英字、組織は日本語（折り返しの条件が違う）
    const name = (type === 'TEAM' ? `Long${TAG}${'W'.repeat(100)}` : `長い名前${TAG}${'漢'.repeat(100)}`).slice(0, 100)
    const title = (type === 'TEAM' ? `Title${TAG}${'x'.repeat(200)}` : `題名${TAG}${'字'.repeat(200)}`).slice(0, 200)
    const scope = await newScope(world.admin, type, name)
    const reader = await createActor(`c0029lng${type === 'TEAM' ? 't' : 'o'}`)
    enrollSupporter(scope, reader)

    const receiverKeys = createECDH('prime256v1')
    receiverKeys.generateKeys()
    const auth = randomBytes(16)
    const received: { encoding: string | undefined; body: Buffer }[] = []
    const server: Server = createServer((req, res) => {
      const chunks: Buffer[] = []
      req.on('data', (c: Buffer) => chunks.push(c))
      req.on('end', () => {
        received.push({ encoding: req.headers['content-encoding'], body: Buffer.concat(chunks) })
        res.writeHead(201).end()
      })
    })
    await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
    try {
      await must(reader, 'POST', '/api/v1/push-subscriptions', {
        endpoint: `http://127.0.0.1:${(server.address() as AddressInfo).port}/push/${TAG}`,
        p256dhKey: receiverKeys.getPublicKey().toString('base64url'), authKey: auth.toString('base64url'), userAgent: 'e2e',
      })
      const id = await seedCheck(world.admin, scope, title)
      const body = fill(NOTICE.ja.activated[type], name, title)
      await expect.poll(() => recipients(id, 'SAFETY_CHECK'), { timeout: 30_000 }).toEqual(ids(world.admin, reader))
      expect(sql(`SELECT body FROM notifications WHERE id=${notificationId(id, reader, 'SAFETY_CHECK')};`)).toBe(body)

      // 発動の確認より先に、購読の登録などの別の通知が届くことはない（この利用者は作ったばかり）
      await expect.poll(() => received.length, { timeout: 30_000, message: 'プッシュ通知の受信' }).toBeGreaterThan(0)
      const pushes = received.map((r) => {
        expect(r.encoding).toBe('aes128gcm')
        return JSON.parse(decryptPush(r.body, receiverKeys, auth)) as { title: string; body: string; data: { action_url: string } }
      })
      const push = pushes.find((p) => p.title === '緊急安否確認')
      expect(push, JSON.stringify(pushes)).toBeDefined()
      expect(push!.body).toContain(`${label(type)}「${name}」`)
      expect([...push!.body].length).toBe(200)
      expect(push!.body).toBe(`${[...body].slice(0, 199).join('')}…`)
      expect(push!.data.action_url).toBe(`${scope.path}?check=${id}`)
      if (process.env.SHOT_DIR) appendFileSync(path.join(process.env.SHOT_DIR, 'push.txt'), `${type}: ${JSON.stringify(push)}\n`)

      for (const [who, actor] of [['supporter', reader], ['admin', world.admin]] as const) {
        const { page } = await signIn(browser, actor, MOBILE)
        await openPage(page, '/notifications')
        const row = noticeRow(page, notificationId(id, actor, 'SAFETY_CHECK'))
        await expect(row).toContainText(name)
        await expectNoOverflow(page, `${type} ${who} お知らせ`)
        await shot(page, `B12-notifications-${type}-${who}`)
        await row.click()
        await waitForCheck(page, scope, id)
        for (const viewport of [MOBILE, DESKTOP]) {
          await page.setViewportSize(viewport)
          for (const target of [headerName(page), detailName(page)]) {
            await expect(target).toHaveText(`${label(type)} ${name}`)
            // 省略・切り取りなしで、枠の内側に収まっている
            const fits = await target.evaluate((el) => {
              const box = el.getBoundingClientRect()
              return { right: Math.ceil(box.right) <= window.innerWidth, left: box.left >= 0, uncut: getComputedStyle(el).textOverflow !== 'ellipsis' }
            })
            expect.soft(fits, `${type} ${who} ${viewport.width}`).toEqual({ right: true, left: true, uncut: true })
          }
          await expectNoOverflow(page, `${type} ${who} 安否確認 ${viewport.width}`)
          await shot(page, `B12-safety-${type}-${who}-${viewport.width}`)
        }
        await page.setViewportSize(MOBILE)
        await page.evaluate(() => window.scrollTo(0, 0))
        await shot(page, `B12-safety-top-${type}-${who}-360`)
        if (who === 'supporter') {
          await openPage(page, topOf(scope))
          await openMenu(page)
          await expectOnlySafety(page, scope, ENTRY_LABEL)
          await expectNoOverflow(page, `${type} トップのメニュー`)
          await shot(page, `B12-top-menu-${type}`)
        }
      }
    } finally {
      server.close()
    }
  })
}

// ── A-13: サポーターになった直後・やめた直後（閉鎖を解いて行う） ────────

test.describe('A-13 サポーターになった直後・やめた直後（先行リリースの閉鎖を解いた設定）', () => {
  let original = false
  const setClosure = async (isEnabled: boolean) => {
    await must(world.operator, 'PUT', `/api/v1/system-admin/feature-flags/${CLOSURE_KEY}`, { isEnabled })
    // FE のサーバーは閉鎖状態を 5 秒使い回し、期限後の最初の表示では古い値を返して裏で取り直す
    await new Promise((resolve) => setTimeout(resolve, 5_500))
    await fetch(`${FE}/login`)
    await new Promise((resolve) => setTimeout(resolve, 1_500))
  }
  test.beforeAll(async () => {
    original = sql(`SELECT is_enabled+0 FROM feature_flags WHERE flag_key='${CLOSURE_KEY}';`) === '1'
    await setClosure(true)
  })
  test.afterAll(async () => {
    await setClosure(original)
  })

  /** サポーターを受け付けるチーム・組織を作る。 */
  async function openScope(type: ScopeType, name: string, visibility: string): Promise<SafetyScope> {
    const scope = await newScope(world.admin, type, `${name}${TAG}`, visibility)
    const base = `/api/v1/${kindOf(type)}/${scope.slug}`
    const version = Number(sql(`SELECT version FROM ${kindOf(type)} WHERE id=${scope.numericId};`))
    await must(world.admin, 'PATCH', base, { supporterEnabled: true, version })
    await must(world.admin, 'PUT', `${base}/supporter-settings`, { autoApprove: true })
    return scope
  }

  for (const type of ['TEAM', 'ORGANIZATION'] as const) {
    test(`A-13 公開${label(type)}: トップで「サポーターになる」と、再読み込みなしでメニューが出て回答できる`, async ({ browser }) => {
      const scope = await openScope(type, '0029募集', 'PUBLIC')
      const fan = await createActor(`c0029fan${type === 'TEAM' ? 't' : 'o'}`)
      const id = await seedCheck(world.admin, scope, `Join-${type}-${TAG}`)
      const session = await signIn(browser, fan, MOBILE)
      const { page } = session
      await openPage(page, topOf(scope))
      await expect(toggleOf(page)).toHaveCount(0)
      await markPage(page)
      // 開いているタブのページの要素（トップの「ウィジェット設定」ボタン）に印を付け、登録後も同じ要素のままであることを確かめる
      // （本文が読み込み表示へ戻っていない。その下のウィジェットの一覧は、新しいロールの表示設定で作り直される）
      const bodyChild = await page.getByText('ウィジェット設定').first().elementHandle()
      session.calls.length = 0
      // 部外者として開いたときの応答（モジュール一覧の 403 は以前からの想定内）は対象外。押してからを見る
      session.failures.length = 0
      session.errors.length = 0
      await page.getByTestId('follow-apply-button').click()
      await expect(page.getByTestId('follow-unfollow-button')).toBeVisible()
      await page.waitForLoadState('networkidle')
      await shot(page, `A13-top-joined-${type}`)
      await expect(toggleOf(page), `サポーターになった後の通信: ${session.calls.join(' / ')}`).toBeVisible()
      expect(await bodyChild!.evaluate((el) => el.isConnected), '開いているタブのページを残している').toBe(true)
      await openMenu(page)
      await expectOnlySafety(page, scope, ENTRY_LABEL)
      await entryOf(page, scope).click()
      await page.waitForURL(`**${scope.path}`)
      await item(page, id).click()
      await respondSafe(page)
      expect(savedResponse(id, fan)).toBe('SAFE')
      await expectNotReloaded(page)
      expectClean(session, 'サポーターになった直後')
    })

    test(`A-13 公開${label(type)}: 登録直後の権限の取り直しが失敗しても登録は済み、エラーと再試行が 1 つだけ出て、再試行でメニューが出る【通信の差し替えあり】`, async ({ browser }) => {
      const scope = await openScope(type, '0029失敗', 'PUBLIC')
      const fan = await createActor(`c0029err${type === 'TEAM' ? 't' : 'o'}`)
      const { page } = await signIn(browser, fan, MOBILE)
      const outage = await failGet(page, scope, 'me/permissions')
      outage.on = false
      await openPage(page, topOf(scope))
      await markPage(page)
      outage.on = true
      await page.getByTestId('follow-apply-button').click()
      const error = page.getByTestId('follow-permission-sync-error')
      await expect(error).toBeVisible()
      await expect(error).toContainText('変更は完了しましたが、権限情報の更新に失敗しました。再試行してください。')
      await expect(page.getByTestId('scope-menu-load-error')).toHaveCount(0)
      await expect(toggleOf(page)).toHaveCount(0)
      await expect(page.getByTestId('follow-apply-button')).toHaveCount(0)
      await expectNoOverflow(page, '登録直後の失敗')
      const retry = page.getByTestId('follow-permission-sync-retry-button')
      await expectTapSize(retry, `${label(type)} 登録直後の再試行`)
      expect((await retry.boundingBox())!.height, '再試行の文字が折り返していない').toBeLessThan(60)
      await shot(page, `A13-top-sync-error-${type}`)
      expect(sql(`SELECT role_kind FROM memberships WHERE user_id=${fan.id} AND scope_type='${type}' AND scope_id=${scope.numericId} AND left_at IS NULL;`)).toBe('SUPPORTER')
      outage.on = false
      await retry.click()
      await expect(error).toHaveCount(0)
      await expect(page.getByTestId('follow-unfollow-button')).toBeVisible()
      await openMenu(page)
      await expectOnlySafety(page, scope, ENTRY_LABEL)
      await expectNotReloaded(page)
    })

    test(`A-13 公開${label(type)}: 登録直後に状態の取得だけが失敗しても、メニューは出て、再試行で「やめる」が戻る【通信の差し替えあり】`, async ({ browser }) => {
      const scope = await openScope(type, '0029状態', 'PUBLIC')
      const fan = await createActor(`c0029st${type === 'TEAM' ? 't' : 'o'}`)
      const { page } = await signIn(browser, fan, MOBILE)
      const outage = await failGet(page, scope, 'follow/status')
      outage.on = false
      await openPage(page, topOf(scope))
      await markPage(page)
      outage.on = true
      await page.getByTestId('follow-apply-button').click()
      const error = page.getByTestId('follow-fetch-error')
      await expect(error).toBeVisible()
      // 登録と権限の取り直しは済んでいるので、メニューは出る。「登録する」は再び出ない
      await expect(toggleOf(page)).toBeVisible()
      await expect(page.getByTestId('follow-apply-button')).toHaveCount(0)
      await expect(page.getByTestId('follow-permission-sync-error')).toHaveCount(0)
      expect(sql(`SELECT role_kind FROM memberships WHERE user_id=${fan.id} AND scope_type='${type}' AND scope_id=${scope.numericId} AND left_at IS NULL;`)).toBe('SUPPORTER')
      await expectNoOverflow(page, '登録直後の状態の取得の失敗')
      const retry = page.getByTestId('follow-retry-button')
      await expectTapSize(retry, `${label(type)} 状態の再試行`)
      expect((await retry.boundingBox())!.height, '再試行の文字が折り返していない').toBeLessThan(60)
      await shot(page, `A13-top-status-error-${type}`)
      outage.on = false
      await retry.click()
      await expect(error).toHaveCount(0)
      await expect(page.getByTestId('follow-unfollow-button')).toBeVisible()
      await shot(page, `A13-top-status-retried-${type}`)
      await openMenu(page)
      await expectOnlySafety(page, scope, ENTRY_LABEL)
      await closeMenu(page)
      // 戻った「やめる」が実際に使える
      await page.getByTestId('follow-unfollow-button').click()
      await page.getByRole('dialog').getByRole('button', { name: FOLLOW_CONFIRM, exact: true }).click()
      await expect(page.getByTestId('follow-apply-button')).toBeVisible()
      await expect(toggleOf(page)).toHaveCount(0)
      await expectNotReloaded(page)
    })

    test(`A-13 公開${label(type)}: トップで「やめる」と、再読み込みなしでメニューが消える`, async ({ browser }) => {
      const scope = await openScope(type, '0029解除', 'PUBLIC')
      const fan = await createActor(`c0029quit${type === 'TEAM' ? 't' : 'o'}`)
      enrollSupporter(scope, fan)
      const session = await signIn(browser, fan, MOBILE)
      const { page } = session
      await openPage(page, topOf(scope))
      await openMenu(page)
      await expectOnlySafety(page, scope, ENTRY_LABEL)
      await closeMenu(page)
      await markPage(page)
      await page.getByTestId('follow-unfollow-button').click()
      await page.getByRole('dialog').getByRole('button', { name: FOLLOW_CONFIRM, exact: true }).click()
      await expect(page.getByTestId('follow-apply-button')).toBeVisible()
      await expect(toggleOf(page)).toHaveCount(0)
      await expect(page.getByTestId('scope-menu-load-error')).toHaveCount(0)
      await shot(page, `A13-top-left-${type}`)
      await expectNotReloaded(page)
      expect(sql(`SELECT COUNT(*) FROM memberships WHERE user_id=${fan.id} AND scope_type='${type}' AND scope_id=${scope.numericId} AND left_at IS NULL;`)).toBe('0')
      expectClean(session, 'やめた直後')
    })
  }

  for (const [name, type, visibility] of [['限定公開チーム', 'TEAM', 'SUPPORTERS_AND_ABOVE'], ['非公開組織', 'ORGANIZATION', 'PRIVATE']] as const) {
    for (const [frame, suffix] of [['トップ', ''], ['個別ページ', type === 'TEAM' ? '/safety' : '/annual-plan']] as const) {
      test(`A-13 ${name}・${frame}: 入口カードから申し込み、承認後に「状態を更新」を押すと、再読み込みなしでメニューが出て回答できる`, async ({ browser }) => {
        const scope = await openScope(type, `0029入口${frame}`, visibility)
        const fan = await createActor(`c0029ent${type === 'TEAM' ? 't' : 'o'}${suffix ? 'p' : 'h'}`)
        const id = await seedCheck(world.admin, scope, `Card-${type}-${TAG}`)
        const session = await signIn(browser, fan)
        const { page } = session
        await openPage(page, `${topOf(scope)}${suffix}`)
        await expect(page.getByTestId('supporter-entry-card')).toBeVisible()
        await expect(toggleOf(page)).toHaveCount(0)
        await expect(page.getByTestId('scope-menu-load-error')).toHaveCount(0)
        await shot(page, `A13-card-${type}-${frame}`)
        await markPage(page)
        await page.getByTestId('supporter-entry-apply').click()
        await expect(page.getByTestId('supporter-entry-status')).toBeVisible()
        await expect(toggleOf(page)).toHaveCount(0)
        // 限定公開・非公開への申し込みは常に手動承認（CMP-261010-1128）。承認は管理者の別の操作なので API で行う
        const base = `/api/v1/${kindOf(type)}/${scope.slug}/supporter-applications`
        const applications = (await must(world.admin, 'GET', `${base}?status=PENDING`)).data as { id: number }[]
        expect(applications).toHaveLength(1)
        await must(world.admin, 'POST', `${base}/${applications[0]!.id}/approve`)
        // 組織のトップは、読み込みの最後にメンバーのサブタブの設定を取る間だけ本文を読み込み表示へ戻し、開いたメニューも閉じる
        // （main からある動き）。開いた直後と同じ読み込みが承認後にも走るので、それが済んでからメニューを開く
        const settled = type === 'ORGANIZATION' && !suffix
          ? page.waitForResponse((r) => new URL(r.url()).pathname.endsWith('/member-subtab-visibility'))
          : null
        await page.getByTestId('supporter-entry-refresh').click()
        await settled
        await expect(toggleOf(page)).toBeVisible()
        await openMenu(page)
        await expectOnlySafety(page, scope, ENTRY_LABEL)
        await shot(page, `A13-card-joined-${type}-${frame}`)
        await entryOf(page, scope).click()
        await page.waitForURL(`**${scope.path}`)
        if (await drawerOf(page).count()) await closeMenu(page)
        await item(page, id).click()
        await respondSafe(page)
        expect(savedResponse(id, fan)).toBe('SAFE')
        await expectNotReloaded(page)
        expect.soft(session.errors.filter((e) => e.startsWith('pageerror')), '例外').toEqual([])
      })
    }
  }
})
