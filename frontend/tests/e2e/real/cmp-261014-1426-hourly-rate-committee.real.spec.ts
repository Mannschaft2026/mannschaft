import { mkdirSync, rmSync } from 'node:fs'
import path from 'node:path'
import { test } from '@playwright/test'
import type { Browser, BrowserContext, Locator, Page } from '@playwright/test'
import {
  API, FE, RUN, apiAs, createActor, createOrg, createTeam, expect, gotoAndHydrate, joinAsMember, must, openAs,
  readAssets, refreshActorToken, sql, writeAssets, type Actor, type AssetRecord, type Scope,
} from './helpers/n1p1-world'
import { joinDeputy } from './helpers/cmp261125-2114-world'

/**
 * 戦役 CMP-261014-1426 の実機E2E（モックなし・実BE・実DB）。
 *
 * - 時給画面: 適用開始日が未来の時給が「未設定」ではなく「適用開始前」と金額・開始日で出る。
 * - 時給の閲覧認可（画面と GET /shifts/hourly-rates/upcoming）。権限なしは共通の「見つかりません」。
 * - 委員会詳細: 403/404 は再試行・トーストなしの同一表示。5xx は汎用エラー＋再試行。
 *
 * API を使うのは、ログイン・前提データの作成・後始末と、認可の補助確認だけ。
 * page.route は失敗（500）の注入にだけ使う（成功応答は差し替えない）。
 *
 * 実行（cd frontend。BE 8113・FE 3033）:
 *   BASE_URL=http://localhost:3033 API_BASE_URL=http://localhost:8113 \
 *   N1P1_MYSQL_CONTAINER=cmp1426-mysql N1P1_VALKEY_CONTAINER=cmp1426-valkey \
 *     npx playwright test -c playwright-cmp261014-1426.config.ts
 * 後始末: 作成した組織・チームと SYSTEM_ADMIN ロール行を afterAll で消す。利用者はテスト専用ドメインのまま残る。
 */
const EVID_DIR = process.env.EVID_DIR || path.resolve('test-results', 'cmp261014-1426')
const LEDGER = path.resolve('tests', 'e2e', '.auth', 'cmp261014-1426-assets.json')

/** チーム（timezone 未設定 = Asia/Tokyo）の今日から n 日後の YYYY-MM-DD。 */
function jstDate(offsetDays: number): string {
  return new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Tokyo' }).format(new Date(Date.now() + offsetDays * 86_400_000))
}
const TODAY = jstDate(0)
const FUTURE = jstDate(30)
const LATER = jstDate(60)

interface World {
  admin: Actor
  depMng: Actor
  depView: Actor
  member: Actor
  chair: Actor
  otherAdmin: Actor
  sysAdmin: Actor
  team: Scope
  org: Scope
  nameOnly: { id: number; name: string }
  hidden: { id: number; name: string }
}
let W: World
const sessions = new Map<string, { context: BrowserContext; page: Page }>()

async function sessionOf(browser: Browser, actor: Actor): Promise<Page> {
  const hit = sessions.get(actor.email)
  if (hit) return hit.page
  const { context, page } = await openAs(browser, actor)
  sessions.set(actor.email, { context, page })
  return page
}

/** createActor が登録する姓名。 */
const fullName = (actor: Actor) => `検証 ${actor.label}`

async function shot(page: Page, name: string) {
  await page.screenshot({ path: path.join(EVID_DIR, `${name}.png`), fullPage: true })
}

const hourlyUrl = () => `/teams/${W.team.slug}/settings/hourly-rate`
const ratesApi = (kind: '' | '/upcoming') => `/api/v1/shifts/hourly-rates${kind}?teamId=${W.team.numericId}&date=${TODAY}`
const rowOf = (page: Page, actor: Actor) =>
  page.getByTestId('hourly-rate-table').locator('tbody tr').filter({ hasText: actor.nickname })

async function openHourly(page: Page) {
  await gotoAndHydrate(page, hourlyUrl())
  await expect(page.getByTestId('hourly-rate-table')).toBeVisible({ timeout: 60_000 })
}

async function setRate(actor: Actor, amount: number, from: string) {
  await must(W.admin, 'POST', `/api/v1/shifts/hourly-rate?teamId=${W.team.numericId}`, {
    userId: actor.id, hourlyRate: amount, effectiveFrom: from,
  })
}

async function setDeputyRateView(enabled: boolean) {
  await must(W.admin, 'PATCH', `/api/v1/teams/${W.team.slug}/shift-settings`, { deputyHourlyRateViewEnabled: enabled })
}

/** 画面のダイアログから時給を登録する。 */
async function registerViaUi(page: Page, actor: Actor, amount: number, from: string) {
  await page.getByTestId(`hourly-rate-edit-${actor.id}`).click()
  await page.getByTestId('hourly-rate-input').locator('input').fill(String(amount))
  await page.getByTestId('hourly-rate-input').locator('input').press('Tab')
  const date = page.locator('#hourly-rate-effective-from-input')
  await date.fill(from)
  await date.press('Tab')
  await saveDialog(page, actor, amount, from)
}

/** 開いているダイアログを保存し、送信内容と 201 を確かめる。 */
async function saveDialog(page: Page, actor: Actor, amount: number, from: string) {
  const saved = page.waitForResponse((r) => r.request().method() === 'POST' && new URL(r.url()).pathname === '/api/v1/shifts/hourly-rate')
  await page.getByTestId('hourly-rate-save-btn').click()
  const response = await saved
  expect(response.status(), '画面からの時給登録は 201').toBe(201)
  expect(response.request().postDataJSON()).toEqual({ userId: actor.id, hourlyRate: amount, effectiveFrom: from })
}

/** 現在のみ・現在＋未来・適用開始前・未設定が混在した一覧（member の登録後の状態）。 */
async function expectMixedList(page: Page, memberAmount: string) {
  const member = rowOf(page, W.member)
  await expect(member.getByTestId('hourly-rate-upcoming')).toContainText('適用開始前')
  await expect(member.getByTestId('hourly-rate-upcoming')).toContainText(`${memberAmount}円/h`)
  await expect(member.getByTestId('hourly-rate-upcoming-from')).toHaveText(FUTURE)
  await expect(member.getByTestId('hourly-rate-unset')).toHaveCount(0)

  // 現在＋未来の両方がある人は現在の時給だけ
  const both = rowOf(page, W.depMng)
  await expect(both.getByTestId('hourly-rate-value')).toContainText('1,500円/h')
  await expect(both.getByTestId('hourly-rate-upcoming')).toHaveCount(0)
  await expect(both).not.toContainText('1,800')
  await expect(both).not.toContainText(LATER)

  await expect(rowOf(page, W.depView).getByTestId('hourly-rate-value')).toContainText('1,400円/h')
  await expect(rowOf(page, W.admin).getByTestId('hourly-rate-unset')).toHaveText('未設定')
  await expect(page.getByTestId('hourly-rate-missing-banner')).toContainText('未設定のメンバーが 1 名')
  await expect(page.getByTestId('hourly-rate-upcoming-banner')).toContainText('まだ来ていないメンバーが 1 名')
  await expect(page.getByTestId('hourly-rate-upcoming-banner')).toContainText('公開できません')
}

test.describe.configure({ mode: 'serial' })

test.beforeAll(async () => {
  test.setTimeout(900_000)
  mkdirSync(EVID_DIR, { recursive: true })
  const admin = await createActor('c1426adm')
  const depMng = await createActor('c1426dmg')
  const depView = await createActor('c1426dvw')
  const member = await createActor('c1426mem')
  const chair = await createActor('c1426chr')
  const otherAdmin = await createActor('c1426oth')
  const sysAdmin = await createActor('c1426sys')

  const team = await createTeam(admin, `1426チーム${RUN}`, 'PUBLIC', LEDGER)
  await createTeam(otherAdmin, `1426他チーム${RUN}`, 'PUBLIC', LEDGER)
  const org = await createOrg(admin, `1426組織${RUN}`, 'PUBLIC', LEDGER)
  await joinDeputy(admin, team.slug, depMng)
  await joinDeputy(admin, team.slug, depView)
  await joinAsMember('teams', admin, team.slug, member)
  // member は組織の非委員、chair は委員長。otherAdmin は組織にも所属しない（他組織の利用者）。
  for (const u of [member, chair]) await joinAsMember('organizations', admin, org.slug, u)

  const catalog = await must(admin, 'GET', `/api/v1/permissions?scopeType=TEAM&scopeId=${team.numericId}`)
  const permissionId = (catalog.data as Array<{ id: number; name: string }>).find((p) => p.name === 'MANAGE_SHIFTS')?.id
  if (!permissionId) throw new Error('権限カタログに MANAGE_SHIFTS が無い')
  const group = await must(admin, 'POST', `/api/v1/teams/${team.slug}/permission-groups`, {
    name: `前提シフト管理${RUN}`, targetRole: 'DEPUTY_ADMIN', permissionIds: [permissionId],
  })
  await must(admin, 'PUT', `/api/v1/teams/${team.slug}/members/${depMng.id}/permission-groups`, { groupIds: [group.data.id] })

  // チームロールの無い SYSTEM_ADMIN（付与する画面も API も無いので SQL）
  sql(`INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, updated_at) VALUES (${sysAdmin.id}, 1, NULL, NULL, NOW(), NOW());`)
  await refreshActorToken(sysAdmin)

  // 委員会は作成直後 DRAFT（委員以外に見えない）ので、委員長が活動開始する
  const committee = async (name: string, visibilityToOrg: string) => {
    const created = await must(admin, 'POST', `/api/v1/organizations/${org.numericId}/committees`, {
      name, visibilityToOrg, initialChairUserId: chair.id,
    })
    await must(chair, 'POST', `/api/v1/committees/${created.data.id}/status`, { action: 'ACTIVATE' })
    return { id: created.data.id as number, name }
  }
  const nameOnly = await committee(`夏祭り実行委員会${RUN}`, 'NAME_ONLY')
  const hidden = await committee(`役員選考委員会${RUN}`, 'HIDDEN')

  W = { admin, depMng, depView, member, chair, otherAdmin, sysAdmin, team, org, nameOnly, hidden }
  await setRate(depMng, 1500, '2026-01-01')
  await setRate(depMng, 1800, LATER)
  await setRate(depView, 1400, '2026-01-01')
})

test.afterAll(async () => {
  test.setTimeout(300_000)
  // 権限の残留が最も重いので、ほかの後始末が失敗しても残らないよう最初に外す。
  // beforeAll の途中失敗でも消せるよう、この実行の合成表示名で SYSTEM_ADMIN 行を特定する
  sql(`DELETE ur FROM user_roles ur JOIN users u ON u.id=ur.user_id WHERE ur.role_id=1 AND BINARY u.display_name='n1p1c1426sys${RUN}';`)
  const failures: string[] = []
  // 消せなかった資産は台帳に残し、手で追えるようにする
  const remaining: AssetRecord[] = []
  for (const record of [...readAssets(LEDGER)].reverse()) {
    const status = await apiAs(record.owner, 'DELETE', record.path).then((r) => r.status, (e: unknown) => String(e))
    if (status === 200 || status === 204 || status === 404) continue
    failures.push(`${record.label} -> ${status}`)
    remaining.unshift(record)
  }
  if (remaining.length > 0) writeAssets(remaining, LEDGER)
  else rmSync(LEDGER, { force: true })
  for (const { context } of sessions.values()) await context.close()
  expect(failures, `削除失敗: ${failures.join(' / ')}`).toEqual([])
})

test('A: ADMIN が画面から未来日の時給を登録すると「適用開始前」が即時に出て、同日訂正と再読込後も一致する', async ({ browser }) => {
  const page = await sessionOf(browser, W.admin)
  await openHourly(page)

  // 登録前: 未来の時給が無い member は未設定。適用開始前の案内は出ない
  await expect(rowOf(page, W.member).getByTestId('hourly-rate-unset')).toHaveText('未設定')
  await expect(rowOf(page, W.depMng).getByTestId('hourly-rate-value')).toContainText('1,500円/h')
  await expect(page.getByTestId('hourly-rate-missing-banner')).toContainText('未設定のメンバーが 2 名')
  await expect(page.getByTestId('hourly-rate-upcoming-banner')).toHaveCount(0)
  await shot(page, 'a1-before')

  await registerViaUi(page, W.member, 1300, FUTURE)
  await expectMixedList(page, '1,300')
  await shot(page, 'a2-registered')

  // 同日訂正: 「編集」で開くと予定の金額と開始日が入っている。日付に触れず金額だけ直す
  const edit = page.getByTestId(`hourly-rate-edit-${W.member.id}`)
  await expect(edit).toHaveText('編集')
  await edit.click()
  const amountInput = page.getByTestId('hourly-rate-input').locator('input')
  await expect(amountInput).toHaveValue(/1,?300/)
  await expect(page.locator('#hourly-rate-effective-from-input')).toHaveValue(FUTURE)
  // Tab で日付欄へ移るとカレンダーが開いて保存を覆うので、入力したらそのまま保存を押す
  await amountInput.fill('1350')
  await saveDialog(page, W.member, 1350, FUTURE)
  await expectMixedList(page, '1,350')
  await expect(rowOf(page, W.member)).not.toContainText('1,300')
  await shot(page, 'a3-corrected')

  // 訂正なので履歴はその日の 1 件だけ（今日付けの別の行が増えない）
  await edit.click()
  const history = page.getByTestId('hourly-rate-history').locator('li')
  await expect(history).toHaveCount(1)
  await expect(history).toContainText(FUTURE)
  await expect(history).toContainText('1,350円/h')
  await page.keyboard.press('Escape')
  await expect(page.getByTestId('hourly-rate-save-btn')).toHaveCount(0)

  await page.reload()
  await openHourly(page)
  await expectMixedList(page, '1,350')
  await shot(page, 'a4-reloaded')
})

test('B-1: MANAGE_SHIFTS 付き DEPUTY は閲覧・編集でき、切替 ON の権限なし DEPUTY は閲覧だけできる', async ({ browser }) => {
  const mng = await sessionOf(browser, W.depMng)
  await openHourly(mng)
  await expectMixedList(mng, '1,350')
  await expect(mng.getByTestId('hourly-rate-readonly-notice')).toHaveCount(0)
  await registerViaUi(mng, W.member, 1360, FUTURE)
  await expectMixedList(mng, '1,360')
  await shot(mng, 'b1-deputy-manage')

  await setDeputyRateView(true)
  try {
    const view = await sessionOf(browser, W.depView)
    await openHourly(view)
    await expectMixedList(view, '1,360')
    await expect(view.getByTestId('hourly-rate-readonly-notice')).toBeVisible()
    await expect(view.locator('[data-testid^="hourly-rate-edit-"]')).toHaveCount(0)
    await shot(view, 'b2-deputy-view-only')
    for (const actor of [W.admin, W.depMng, W.depView]) {
      for (const kind of ['', '/upcoming'] as const) {
        expect((await apiAs(actor, 'GET', ratesApi(kind))).status, `${actor.label} ${kind}`).toBe(200)
      }
    }
    // 切替 ON でも MEMBER は拒否
    expect((await apiAs(W.member, 'GET', ratesApi('/upcoming'))).status).toBe(403)
  } finally {
    await setDeputyRateView(false)
  }
})

test('B-2: 切替 OFF の DEPUTY・MEMBER・他チーム ADMIN・SYSTEM_ADMIN は URL 直打ちで「見つかりません」。時給も氏名も出ない', async ({ browser }) => {
  test.setTimeout(600_000)
  const denied: Array<[string, Actor]> = [
    ['deputy-off', W.depView], ['member', W.member], ['other-admin', W.otherAdmin], ['system-admin', W.sysAdmin],
  ]
  for (const [label, actor] of denied) {
    const { context, page } = await openAs(browser, actor)
    sessions.set(`denied-${label}`, { context, page })
    const bodies: Array<Promise<string>> = []
    page.on('response', (r) => {
      // 本文を持たない応答（preflight 等）は対象外
      if (r.request().method() !== 'GET') return
      if (/\/api\/v1\/(shifts\/hourly-rate|teams\/[^/]+\/members)/.test(r.url())) bodies.push(r.text())
    })
    await gotoAndHydrate(page, hourlyUrl())
    const notFound = page.getByTestId('scope-not-found')
    await expect(notFound, label).toBeVisible({ timeout: 60_000 })
    await expect(notFound).toContainText('見つかりません')
    await page.waitForTimeout(2_000)
    await expect(page.getByTestId('hourly-rate-table')).toHaveCount(0)
    await expect(page.locator('.p-toast-message'), `${label}: トーストなし`).toHaveCount(0)

    const screen = await page.locator('body').innerText()
    const received = (await Promise.all(bodies)).join('\n')
    expect(screen, `${label}: 時給が画面に出ない`).not.toContain('円/h')
    expect(received, `${label}: 時給が応答に出ない`).not.toContain('"hourlyRate"')
    for (const other of [W.admin, W.depMng, W.depView, W.member].filter((a) => a.id !== actor.id)) {
      for (const shown of [other.nickname, fullName(other)]) {
        expect(screen, `${label}: 氏名が画面に出ない`).not.toContain(shown)
        expect(received, `${label}: 氏名が応答に出ない`).not.toContain(shown)
      }
    }
    await shot(page, `b3-${label}`)

    for (const kind of ['', '/upcoming'] as const) {
      const r = await apiAs(actor, 'GET', ratesApi(kind))
      expect(r.status, `${label} ${kind}`).toBe(403)
      expect(JSON.stringify(r.body), `${label} ${kind}`).not.toContain('hourlyRate')
    }
  }
  expect((await apiAs(null, 'GET', ratesApi('/upcoming'))).status, '未認証').toBe(401)
})

test('C: 委員会詳細。委員長は全表示、名前のみ公開の非委員は縮小表示、不可視と不在は同一の「表示できません」', async ({ browser }) => {
  test.setTimeout(600_000)
  const chair = await sessionOf(browser, W.chair)
  await gotoAndHydrate(chair, `/committees/${W.nameOnly.id}`)
  await expect(chair.getByText(W.nameOnly.name).first()).toBeVisible({ timeout: 60_000 })
  await expect(chair.getByTestId('committee-detail-status')).toHaveText('活動中')
  // 委員一覧はニックネームではなく姓名を出す
  await expect(chair.getByTestId('committee-detail-members')).toContainText(fullName(W.chair))
  await expect(chair.getByTestId('committee-edit-open')).toBeVisible()
  await shot(chair, 'c1-chair')

  const member = await sessionOf(browser, W.member)
  await gotoAndHydrate(member, `/committees/${W.nameOnly.id}`)
  await expect(member.getByText(W.nameOnly.name).first()).toBeVisible({ timeout: 60_000 })
  for (const id of ['committee-detail-members', 'committee-edit-open', 'committee-detail-status', 'committee-detail-distributions-link', 'committee-detail-error-state']) {
    await expect(member.getByTestId(id), id).toHaveCount(0)
  }
  await shot(member, 'c2-limited')

  const other = await sessionOf(browser, W.otherAdmin)
  const cases: Array<[string, Page, number]> = [
    ['hidden-non-member', member, W.hidden.id],
    ['other-org', other, W.nameOnly.id],
    ['missing-id', member, 999_999_999],
  ]
  const texts: string[] = []
  for (const [label, page, id] of cases) {
    await gotoAndHydrate(page, `/committees/${id}`)
    const state = page.getByTestId('committee-detail-error-state')
    await expect(state, label).toBeVisible({ timeout: 60_000 })
    await expect(state).toContainText('お探しの情報を表示できませんでした')
    await page.waitForTimeout(2_000)
    await expect(page.getByTestId('committee-detail-error-state-retry'), `${label}: 再試行なし`).toHaveCount(0)
    await expect(page.locator('.p-toast-message'), `${label}: トーストなし`).toHaveCount(0)
    const body = await page.locator('body').innerText()
    expect(body).not.toContain(W.nameOnly.name)
    expect(body).not.toContain(W.hidden.name)
    texts.push(await state.innerText())
    await shot(page, `c3-${label}`)
  }
  expect(new Set(texts).size, `3 者の表示は同一: ${texts.join(' | ')}`).toBe(1)
})

/** 指定パスの GET を 500 にする。戻り値で解除する。CORS ヘッダが無いと通信断扱いになるので付ける。 */
async function failWith500(page: Page, pathname: string): Promise<() => Promise<void>> {
  const matcher = (url: URL) => url.origin === new URL(API).origin && url.pathname === pathname
  await page.route(matcher, async (route) => {
    if (route.request().method() !== 'GET') return route.fallback()
    await route.fulfill({
      status: 500,
      contentType: 'application/json',
      headers: { 'access-control-allow-origin': new URL(FE).origin, 'access-control-allow-credentials': 'true' },
      body: JSON.stringify({ error: { code: 'COMMON_999', message: 'injected failure' } }),
    })
  })
  return () => page.unroute(matcher)
}

test('D-1: 適用開始前の時給の取得が 500 なら一覧と人数を出さず再試行を出し、再試行で復帰する（保存後も同じ）', async ({ browser }) => {
  const page = await sessionOf(browser, W.admin)
  const error = page.getByTestId('hourly-rate-load-error')
  const expectFailed = async () => {
    await expect(error).toBeVisible({ timeout: 60_000 })
    await expect(error).toContainText('ただいまデータを読み込めません')
    for (const id of ['hourly-rate-table', 'hourly-rate-missing-banner', 'hourly-rate-upcoming-banner']) {
      await expect(page.getByTestId(id), id).toHaveCount(0)
    }
  }
  const recover = async (restore: () => Promise<void>) => {
    await restore()
    await page.getByTestId('hourly-rate-load-error-retry').click()
    await expect(page.getByTestId('hourly-rate-table')).toBeVisible({ timeout: 60_000 })
    await expect(error).toHaveCount(0)
  }

  // 初回
  let restore = await failWith500(page, '/api/v1/shifts/hourly-rates/upcoming')
  await gotoAndHydrate(page, hourlyUrl())
  await expectFailed()
  await shot(page, 'd1-hourly-load-error')
  await recover(restore)

  // 保存後の取り直し
  restore = await failWith500(page, '/api/v1/shifts/hourly-rates/upcoming')
  await registerViaUi(page, W.member, 1370, FUTURE)
  await expectFailed()
  await shot(page, 'd2-hourly-reload-error')
  await recover(restore)
  await expectMixedList(page, '1,370')
})

test('D-2: 委員会詳細の 500 は汎用エラー＋再試行で、再試行で復帰する', async ({ browser }) => {
  const page = await sessionOf(browser, W.chair)
  const restore = await failWith500(page, `/api/v1/committees/${W.nameOnly.id}`)
  await gotoAndHydrate(page, `/committees/${W.nameOnly.id}`)
  const state = page.getByTestId('committee-detail-error-state')
  await expect(state).toContainText('ただいまデータを読み込めません', { timeout: 60_000 })
  await expect(page.getByTestId('committee-detail-error-state-retry')).toBeVisible()
  await shot(page, 'd3-committee-500')
  await restore()
  await page.getByTestId('committee-detail-error-state-retry').click()
  await expect(page.getByTestId('committee-detail-members')).toBeVisible({ timeout: 60_000 })
  await expect(state).toHaveCount(0)
})

/** 要素の文字が何行に折り返されたかを実測する（文字の描画矩形の縦位置の種類数）。 */
async function expectSingleLine(target: Locator, label: string) {
  const lines = await target.evaluate((element) => {
    const walker = document.createTreeWalker(element, NodeFilter.SHOW_TEXT)
    const centers: number[] = []
    for (let node = walker.nextNode(); node; node = walker.nextNode()) {
      const range = document.createRange()
      range.selectNodeContents(node)
      for (const rect of range.getClientRects()) {
        const center = rect.top + rect.height / 2
        if (rect.width > 0 && !centers.some((c) => Math.abs(c - center) < rect.height / 2)) centers.push(center)
      }
    }
    return centers.length
  })
  expect.soft(lines, `${label} は 1 行に収まる`).toBe(1)
}

test('E: スマホ幅 390x844 でも適用開始前の表示が読め、ページが横に溢れない', async ({ browser }) => {
  const page = await sessionOf(browser, W.admin)
  await page.setViewportSize({ width: 390, height: 844 })
  try {
    await openHourly(page)
    await expectMixedList(page, '1,370')
    await expect(page.getByTestId('hourly-rate-upcoming-banner')).toBeVisible()
    const [scrollWidth, innerWidth] = await page.evaluate(() => [document.documentElement.scrollWidth, window.innerWidth])
    expect(scrollWidth, `横溢れ scrollWidth=${scrollWidth} innerWidth=${innerWidth}`).toBeLessThanOrEqual(innerWidth! + 1)
    await shot(page, 'e1-mobile')
    const member = rowOf(page, W.member)
    const table = page.getByTestId('hourly-rate-table')
    await expectSingleLine(member.getByTestId('hourly-rate-upcoming').locator('.p-tag'), '適用開始前タグ')
    await expectSingleLine(member.getByTestId('hourly-rate-upcoming').locator(':scope > span:last-child'), '適用開始前の金額')
    await expectSingleLine(member.getByTestId('hourly-rate-upcoming-from'), '適用開始前の開始日')
    await expectSingleLine(rowOf(page, W.admin).getByTestId('hourly-rate-unset'), '未設定タグ')
    await expectSingleLine(rowOf(page, W.depMng).getByTestId('hourly-rate-value'), '現在の金額')
    await expectSingleLine(rowOf(page, W.depMng).locator('td').nth(2), '現在の開始日')
    await expectSingleLine(table.locator('thead th').filter({ hasText: '適用開始日' }), '見出し「適用開始日」')
    await expectSingleLine(rowOf(page, W.admin).getByTestId(`hourly-rate-edit-${W.admin.id}`), '操作ボタン「設定」')
    await expectSingleLine(rowOf(page, W.depMng).getByTestId(`hourly-rate-edit-${W.depMng.id}`), '操作ボタン「編集」')
    await rowOf(page, W.member).getByTestId('hourly-rate-upcoming-from').scrollIntoViewIfNeeded()
    await page.screenshot({ path: path.join(EVID_DIR, 'e2-mobile-row.png') })
  } finally {
    await page.setViewportSize({ width: 1280, height: 900 })
  }
})
