import { mkdirSync, rmSync } from 'node:fs'
import path from 'node:path'
import { test } from '@playwright/test'
import type { Browser, BrowserContext, Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import {
  API, FE, RUN, apiAs, createActor, createTeam, expect, gotoAndHydrate, joinAsMember, must, openAs,
  readAssets, refreshActorToken, sql, writeAssets, type Actor, type AssetRecord, type Scope,
} from './helpers/n1p1-world'
import { joinDeputy } from './helpers/cmp261125-2114-world'

/**
 * 戦役 CMP-261223-1612 の実機E2E（モックなし・実BE・実DB）。
 *
 * - 時給の上限 100,000 円（ちょうどは可）。超過は欄を離れた時点で案内し、送信しない。値は丸めない。
 * - 時給欄をクリック・タップ・Tab で選んで打つと置き換わり、もう一度クリックすると途中の桁を直せる。
 * - 上限を設ける前に登録された超過行の表示・訂正、保存失敗後の再試行、ロール横断。
 *
 * 金額欄は fill() を使わず 1 文字ずつ打鍵する（PrimeVue の欄は打鍵とカーソル位置で値を組み立てるため）。
 * 保存値は必ず API と DB で照合する。page.route は失敗（500）の注入にだけ使う（成功応答は差し替えない）。
 *
 * 実行（cd frontend。BE 8123・FE 3043）:
 *   BASE_URL=http://localhost:3043 API_BASE_URL=http://localhost:8123 \
 *   N1P1_MYSQL_CONTAINER=cmp1612-mysql N1P1_VALKEY_CONTAINER=cmp1612-valkey \
 *     npx playwright test -c playwright-cmp261223-1612.config.ts
 * 後始末: 作成したチーム・時給行と SYSTEM_ADMIN ロール行を afterAll で消す。利用者はテスト専用ドメインのまま残る。
 */
const EVID_DIR = process.env.EVID_DIR || path.resolve('test-results', 'cmp261223-1612')
const LEDGER = path.resolve('tests', 'e2e', '.auth', 'cmp261223-1612-assets.json')
const RATE_PATH = '/api/v1/shifts/hourly-rate'

/** チーム（timezone 未設定 = Asia/Tokyo）の今日から n 日後の YYYY-MM-DD。 */
function jstDate(offsetDays: number): string {
  return new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Tokyo' }).format(new Date(Date.now() + offsetDays * 86_400_000))
}
const TODAY = jstDate(0)
const FUTURE = jstDate(30)
const PAST = '2026-01-01'

interface World {
  admin: Actor
  depMng: Actor
  depView: Actor
  member: Actor
  otherAdmin: Actor
  sysAdmin: Actor
  team: Scope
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

/** タッチ端末の文脈でログインする（openAs はマウス端末の文脈なので別に作る）。 */
async function openTouch(browser: Browser, actor: Actor): Promise<Page> {
  const context = await browser.newContext({
    baseURL: FE, storageState: { cookies: [], origins: [] }, locale: 'ja-JP', timezoneId: 'Asia/Tokyo',
    viewport: { width: 390, height: 844 }, hasTouch: true, isMobile: true,
  })
  const page = await context.newPage()
  sessions.set(`touch-${actor.email}`, { context, page })
  await page.goto(`${FE}/robots.txt`)
  await loginViaApi(page, actor, { apiBaseUrl: API, deferNavigation: true })
  return page
}

async function shot(page: Page, name: string) {
  await page.screenshot({ path: path.join(EVID_DIR, `${name}.png`) })
}

// ── 前提データと保存値の照合 ─────────────────────────────

/** member の時給を 1 行だけ（または 0 行）にする。上限超過の行は API では作れないので DB へ直接置く。 */
function seedRate(amount: number | null, from = PAST) {
  sql(`DELETE FROM shift_hourly_rates WHERE team_id=${W.team.numericId} AND user_id=${W.member.id};`)
  if (amount === null) return
  sql(`INSERT INTO shift_hourly_rates (user_id, team_id, hourly_rate, effective_from) VALUES (${W.member.id}, ${W.team.numericId}, ${amount}, '${from}');`)
}

/** DB にある member の時給（適用開始日の昇順）。 */
function dbRates(): Array<{ id: number; rate: string; from: string }> {
  const out = sql(`SELECT id, hourly_rate, effective_from FROM shift_hourly_rates WHERE team_id=${W.team.numericId} AND user_id=${W.member.id} ORDER BY effective_from;`)
  return out === '' ? [] : out.split('\n').map((line) => {
    const [id, rate, from] = line.split('\t')
    return { id: Number(id), rate: rate!, from: from! }
  })
}

/** 指定日の保存値が DB と API の両方で一致することを確かめる。 */
async function expectSaved(amount: number, from: string) {
  expect(dbRates().find((r) => r.from === from)?.rate, `DB の ${from} の時給`).toBe(amount.toFixed(2))
  const body = await must(W.admin, 'GET', `${RATE_PATH}?teamId=${W.team.numericId}&userId=${W.member.id}`)
  const row = (body.data as Array<{ hourlyRate: string; effectiveFrom: string }>).find((r) => r.effectiveFrom === from)
  expect(Number(row?.hourlyRate), `API の ${from} の時給`).toBe(amount)
}

const postRate = (actor: Actor | null, amount: number, from: string) =>
  apiAs(actor, 'POST', `${RATE_PATH}?teamId=${W.team.numericId}`, { userId: W.member.id, hourlyRate: amount, effectiveFrom: from })

// ── 画面操作 ─────────────────────────────

const hourlyUrl = () => `/teams/${W.team.slug}/settings/hourly-rate`
const amountOf = (page: Page) => page.getByTestId('hourly-rate-input').locator('input')
const errorOf = (page: Page) => page.getByTestId('hourly-rate-error')
const editOf = (page: Page) => page.getByTestId(`hourly-rate-edit-${W.member.id}`)
const memberRow = (page: Page) => page.getByTestId('hourly-rate-table').locator('tbody tr').filter({ hasText: W.member.nickname })

async function openList(page: Page) {
  await gotoAndHydrate(page, hourlyUrl())
  await expect(page.getByTestId('hourly-rate-table')).toBeVisible({ timeout: 60_000 })
}

/** 一覧を開き直して member の編集ダイアログを開く。時給欄にはまだフォーカスが無い。 */
async function openDialog(page: Page, touch = false) {
  await openList(page)
  if (touch) await editOf(page).tap()
  else await editOf(page).click()
  await expect(amountOf(page)).toBeVisible()
  await expect(page.getByRole('dialog').locator('.p-dialog-close-button')).toBeFocused()
  await expect(amountOf(page)).not.toBeFocused()
}

async function typeKeys(page: Page, text: string) {
  await expect(amountOf(page)).toBeFocused()
  await page.keyboard.type(text, { delay: 40 })
}

/** 画面が送った時給の POST を数える。 */
function countPosts(page: Page): { count: () => number } {
  let n = 0
  page.on('request', (r) => {
    if (r.method() === 'POST' && new URL(r.url()).pathname === RATE_PATH) n++
  })
  return { count: () => n }
}

async function expectLimitError(page: Page) {
  const error = errorOf(page)
  await expect(error).toBeVisible()
  await expect(error).toContainText(/100,000|10万/)
  const id = await error.getAttribute('id')
  expect(id).toBeTruthy()
  await expect(amountOf(page)).toHaveAttribute('aria-describedby', id!)
}

/** 保存して 201 と送信内容を確かめ、ダイアログが閉じるのを待つ。 */
async function save(page: Page, amount: number, from: string, touch = false) {
  const saved = page.waitForResponse((r) => r.request().method() === 'POST' && new URL(r.url()).pathname === RATE_PATH)
  const button = page.getByTestId('hourly-rate-save-btn')
  if (touch) await button.tap()
  else await button.click()
  const response = await saved
  expect(response.status(), '画面からの時給登録は 201').toBe(201)
  expect(response.request().postDataJSON()).toEqual({ userId: W.member.id, hourlyRate: amount, effectiveFrom: from })
  await expect(page.getByTestId('hourly-rate-save-btn')).toHaveCount(0)
  await expectSaved(amount, from)
}

test.describe.configure({ mode: 'serial' })

test.beforeAll(async () => {
  test.setTimeout(900_000)
  mkdirSync(EVID_DIR, { recursive: true })
  const admin = await createActor('c1612adm')
  const depMng = await createActor('c1612dmg')
  const depView = await createActor('c1612dvw')
  const member = await createActor('c1612mem')
  const otherAdmin = await createActor('c1612oth')
  const sysAdmin = await createActor('c1612sys')

  const team = await createTeam(admin, `1612チーム${RUN}`, 'PUBLIC', LEDGER)
  await createTeam(otherAdmin, `1612他チーム${RUN}`, 'PUBLIC', LEDGER)
  await joinDeputy(admin, team.slug, depMng)
  await joinDeputy(admin, team.slug, depView)
  await joinAsMember('teams', admin, team.slug, member)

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
  W = { admin, depMng, depView, member, otherAdmin, sysAdmin, team }
})

test.afterAll(async () => {
  test.setTimeout(300_000)
  // 権限の残留が最も重いので、ほかの後始末が失敗しても残らないよう最初に外す。
  // beforeAll の途中失敗でも消せるよう、この実行の合成表示名で SYSTEM_ADMIN 行を特定する
  sql(`DELETE ur FROM user_roles ur JOIN users u ON u.id=ur.user_id WHERE ur.role_id=1 AND BINARY u.display_name='n1p1c1612sys${RUN}';`)
  // 上限超過の行は画面からは作れない値なので、論理削除されるチームと一緒に残さない
  if (W) sql(`DELETE FROM shift_hourly_rates WHERE team_id=${W.team.numericId};`)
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

test('AC-7: 100001 は Tab・欄外クリックで離れると案内が出て値は残り、保存・Enter でも送信されない', async ({ browser }) => {
  const page = await sessionOf(browser, W.admin)
  const posts = countPosts(page)
  const leaveBy: Array<[string, () => Promise<void>]> = [
    ['tab', () => page.keyboard.press('Tab')],
    ['outside', () => page.getByRole('dialog').locator('.p-dialog-title').click()],
    ['save', () => page.getByTestId('hourly-rate-save-btn').click()],
    ['enter', () => page.keyboard.press('Enter')],
  ]
  for (const [label, leave] of leaveBy) {
    await test.step(label, async () => {
      seedRate(null)
      await openDialog(page)
      await amountOf(page).click()
      await typeKeys(page, '100001')
      await expect(errorOf(page), '打鍵中は案内を出さない').toHaveCount(0)
      await leave()
      await expectLimitError(page)
      await expect(amountOf(page)).toHaveValue(/100,001$/)
      await shot(page, `ac7-${label}`)
      // 案内が出たあとの保存ボタンでも送信しない（Tab で開いたカレンダーは先に閉じる）
      if (label === 'outside') {
        await page.getByTestId('hourly-rate-save-btn').click()
        await expectLimitError(page)
        await expect(amountOf(page)).toHaveValue(/100,001$/)
      }
      await page.waitForTimeout(1_000)
      expect(posts.count(), `${label}: POST は 0 件`).toBe(0)
      expect(dbRates()).toEqual([])
    })
  }
})

test('AC-7: 負数を 1 文字ずつ打っても負号が消えず、正の金額に化けて保存されない', async ({ browser }) => {
  const page = await sessionOf(browser, W.admin)
  const posts = countPosts(page)
  const outside = page.getByRole('dialog').locator('.p-dialog-title')
  for (const [label, withError] of [['plain', false], ['after-limit-error', true]] as const) {
    await test.step(label, async () => {
      seedRate(1150)
      await openDialog(page)
      await amountOf(page).click()
      if (withError) {
        await typeKeys(page, '100001')
        await outside.click()
        await expectLimitError(page)
        await amountOf(page).click()
      }
      await typeKeys(page, '-1200')
      await outside.click()
      await expect(amountOf(page), label).toHaveValue(/^-[¥￥]1,200$/)
      await shot(page, `ac7-negative-${label}`)
      await page.getByTestId('hourly-rate-save-btn').click()
      await expect(errorOf(page)).toContainText('1円以上')
      await page.waitForTimeout(1_000)
      expect(posts.count(), `${label}: POST は 0 件`).toBe(0)
      expect(dbRates().map((r) => r.rate)).toEqual(['1150.00'])
    })
  }
})

test('AC-8: 打ち直すと案内が消え、再び超過して離れると再表示され、上限ちょうどは保存できる', async ({ browser }) => {
  const page = await sessionOf(browser, W.admin)
  seedRate(null)
  await openDialog(page)
  const outside = page.getByRole('dialog').locator('.p-dialog-title')
  await amountOf(page).click()
  await typeKeys(page, '100001')
  await outside.click()
  await expectLimitError(page)

  // 1 打鍵で案内と関連付けが消える
  await amountOf(page).click()
  await typeKeys(page, '2')
  await expect(errorOf(page)).toHaveCount(0)
  await expect(amountOf(page)).not.toHaveAttribute('aria-describedby', /.+/)
  await typeKeys(page, '00000')
  await expect(amountOf(page)).toHaveValue(/200,000$/)
  await outside.click()
  await expectLimitError(page)
  await shot(page, 'ac8-shown-again')

  await amountOf(page).click()
  await typeKeys(page, '100000')
  await outside.click()
  await expect(amountOf(page)).toHaveValue(/100,000$/)
  await expect(errorOf(page)).toHaveCount(0)
  await save(page, 100_000, TODAY)
  await expect(memberRow(page).getByTestId('hourly-rate-value')).toContainText('100,000円/h')
  await shot(page, 'ac8-saved-limit')
})

test('AC-9: 1,150 の欄をクリック（数字の上・余白）または Tab で選んで 1200 と打つと 1,200 で保存される', async ({ browser }) => {
  const page = await sessionOf(browser, W.admin)
  const selectBy: Array<[string, () => Promise<void>]> = [
    ['click-digits', async () => {
      const { x, y } = await caretPoint(page, 4)
      await page.mouse.click(x, y)
    }],
    ['click-blank', async () => {
      const box = (await amountOf(page).boundingBox())!
      await page.mouse.click(box.x + box.width - 20, box.y + box.height / 2)
    }],
    ['click-after-leaving', async () => {
      // 一度選んで欄を離れたあとも、同じ数字の上を押せば選び直せる
      const { x, y } = await caretPoint(page, 4)
      await page.mouse.click(x, y)
      await page.getByRole('dialog').locator('.p-dialog-title').click()
      await page.mouse.click(x, y)
    }],
    ['tab', async () => {
      // 開いた直後のフォーカスは閉じるボタン。そこから Tab だけで時給欄へ移る
      for (let i = 0; i < 5 && !(await amountOf(page).evaluate((el) => el === document.activeElement)); i++) {
        await page.keyboard.press('Tab')
      }
    }],
  ]
  for (const [label, select] of selectBy) {
    await test.step(label, async () => {
      seedRate(1150)
      await openDialog(page)
      await expect(amountOf(page)).toHaveValue(/1,150$/)
      await select()
      await typeKeys(page, '1200')
      await expect(amountOf(page), label).toHaveValue(/^[¥￥]1,200$/)
      await shot(page, `ac9-${label}`)
      await save(page, 1200, TODAY)
      // 過去の行は書き換わらない
      await expectSaved(1150, PAST)
    })
  }
})

test('AC-9: タッチ端末でも 1,150 の欄をタップして 1200 と打つと 1,200 で保存され、超過の案内も読める', async ({ browser }) => {
  const page = await openTouch(browser, W.admin)
  const posts = countPosts(page)
  seedRate(1150)
  await openDialog(page, true)
  await amountOf(page).tap()
  await typeKeys(page, '100001')
  await expect(amountOf(page)).toHaveValue(/^[¥￥]100,001$/)
  await page.getByRole('dialog').locator('.p-dialog-title').tap()
  await expectLimitError(page)
  await shot(page, 'ac7-touch')
  await page.getByTestId('hourly-rate-save-btn').tap()
  await page.waitForTimeout(1_000)
  expect(posts.count()).toBe(0)

  await openDialog(page, true)
  await expect(amountOf(page)).toHaveValue(/1,150$/)
  await amountOf(page).tap()
  await typeKeys(page, '1200')
  await expect(amountOf(page)).toHaveValue(/^[¥￥]1,200$/)
  await shot(page, 'ac9-touch')
  await save(page, 1200, TODAY, true)
})

/** 時給欄の先頭から count 文字目の直後の画面座標（描画フォントで実測する）。 */
async function caretPoint(page: Page, count: number): Promise<{ x: number; y: number }> {
  return amountOf(page).evaluate((element, n) => {
    const input = element as HTMLInputElement
    const style = getComputedStyle(input)
    const context = document.createElement('canvas').getContext('2d')!
    context.font = `${style.fontStyle} ${style.fontWeight} ${style.fontSize} ${style.fontFamily}`
    const rect = input.getBoundingClientRect()
    const left = rect.left + parseFloat(style.borderLeftWidth) + parseFloat(style.paddingLeft)
    return { x: left + context.measureText(input.value.slice(0, n)).width, y: rect.top + rect.height / 2 }
  }, count)
}

const selectionOf = (page: Page) =>
  amountOf(page).evaluate((el) => [(el as HTMLInputElement).selectionStart, (el as HTMLInputElement).selectionEnd])

test('AC-10: フォーカス済みの欄をもう一度クリックするとその位置にカーソルが置け、途中の桁を直せる', async ({ browser }) => {
  const page = await sessionOf(browser, W.admin)
  seedRate(1150)
  await openDialog(page)
  await expect(amountOf(page)).toHaveValue(/^[¥￥]1,150$/)
  await amountOf(page).click()
  await expect(amountOf(page)).toBeFocused()
  // ダブルクリック（語の選択）と判定されない間隔を空ける
  await page.waitForTimeout(1_000)
  // 「¥1,1|50」。5 の手前の 1 を消して 2 を入れる
  const { x, y } = await caretPoint(page, 4)
  await page.mouse.click(x, y)
  expect(await selectionOf(page), 'クリックした位置にカーソルがある').toEqual([4, 4])
  await page.keyboard.press('Backspace')
  await expect(amountOf(page)).toHaveValue(/^[¥￥]150$/)
  await typeKeys(page, '2')
  await expect(amountOf(page)).toHaveValue(/^[¥￥]1,250$/)
  await shot(page, 'ac10-middle-digit')
  await save(page, 1250, TODAY)
})

test('AC-10: 空欄への入力と Backspace は従来どおり', async ({ browser }) => {
  const page = await sessionOf(browser, W.admin)
  seedRate(null)
  await openDialog(page)
  await expect(amountOf(page)).toHaveValue('')
  await amountOf(page).click()
  await typeKeys(page, '1200')
  await expect(amountOf(page)).toHaveValue(/^[¥￥]1,200$/)
  await page.keyboard.press('Backspace')
  await expect(amountOf(page)).toHaveValue(/^[¥￥]120$/)
  await typeKeys(page, '5')
  await expect(amountOf(page)).toHaveValue(/^[¥￥]1,205$/)
  await save(page, 1205, TODAY)
})

test('AC-12: 既存の上限超過の時給は一覧・履歴・欄に元額で出て、超過のままは保存できず、上限額へ同じ行のまま訂正できる', async ({ browser }) => {
  const page = await sessionOf(browser, W.admin)
  const posts = countPosts(page)
  const cases: Array<[string, string, 'hourly-rate-value' | 'hourly-rate-upcoming']> = [
    ['current', TODAY, 'hourly-rate-value'],
    ['upcoming', FUTURE, 'hourly-rate-upcoming'],
  ]
  for (const [label, from, cell] of cases) {
    await test.step(label, async () => {
      seedRate(150_000, from)
      const [seeded] = dbRates()
      const before = posts.count()
      await openDialog(page)
      await expect(memberRow(page).getByTestId(cell)).toContainText('150,000円/h')
      await expect(page.getByTestId('hourly-rate-history')).toContainText('150,000円/h')
      await expect(amountOf(page)).toHaveValue(/^[¥￥]150,000$/)
      await expect(page.locator('#hourly-rate-effective-from-input')).toHaveValue(from)
      await shot(page, `ac12-${label}-before`)

      await page.getByTestId('hourly-rate-save-btn').click()
      await expectLimitError(page)
      await page.waitForTimeout(1_000)
      expect(posts.count(), `${label}: 超過のままは送信しない`).toBe(before)
      const rejected = await postRate(W.admin, 150_000, from)
      expect(rejected.status, `${label}: API でも 400`).toBe(400)
      expect(rejected.body.error.code).toBe('COMMON_001')
      expect(rejected.body.error.fieldErrors[0].field).toBe('hourlyRate')
      expect(rejected.body.error.fieldErrors[0].message).toMatch(/時給.*(100,000|10万)/)
      expect(dbRates()).toEqual([seeded])

      await amountOf(page).click()
      await typeKeys(page, '100000')
      await save(page, 100_000, from)
      expect(dbRates(), `${label}: 同じ行の訂正`).toEqual([{ id: seeded!.id, rate: '100000.00', from }])
      await expect(memberRow(page).getByTestId(cell)).toContainText('100,000円/h')
      await shot(page, `ac12-${label}-after`)
    })
  }
})

test('AC-13: 保存が 500 で失敗してもダイアログと入力値が残り、再試行で保存できる', async ({ browser }) => {
  const page = await sessionOf(browser, W.admin)
  seedRate(null)
  await openDialog(page)
  await amountOf(page).click()
  await typeKeys(page, '1200')

  // 失敗の注入。CORS ヘッダが無いと通信断扱いになるので付ける
  const matcher = (url: URL) => url.origin === new URL(API).origin && url.pathname === RATE_PATH
  await page.route(matcher, async (route) => {
    if (route.request().method() !== 'POST') return route.fallback()
    await route.fulfill({
      status: 500,
      contentType: 'application/json',
      headers: { 'access-control-allow-origin': new URL(FE).origin, 'access-control-allow-credentials': 'true' },
      body: JSON.stringify({ error: { code: 'COMMON_999', message: 'injected failure' } }),
    })
  })
  try {
    const failed = page.waitForResponse((r) => r.request().method() === 'POST' && new URL(r.url()).pathname === RATE_PATH)
    await page.getByTestId('hourly-rate-save-btn').click()
    expect((await failed).status()).toBe(500)
    await expect(page.getByText('時給の保存に失敗しました').first()).toBeVisible()
    await expect(amountOf(page)).toHaveValue(/^[¥￥]1,200$/)
    await expect(page.locator('#hourly-rate-effective-from-input')).toHaveValue(TODAY)
    await shot(page, 'ac13-failed')
    expect(dbRates()).toEqual([])
  } finally {
    await page.unroute(matcher)
  }
  await save(page, 1200, TODAY)
})

test('ロール: MANAGE_SHIFTS 付き副管理者は上限ちょうどまで登録でき、閲覧だけの副管理者は見るだけ', async ({ browser }) => {
  seedRate(1150)
  const mng = await sessionOf(browser, W.depMng)
  const posts = countPosts(mng)
  await openDialog(mng)
  await amountOf(mng).click()
  await typeKeys(mng, '100001')
  await mng.getByRole('dialog').locator('.p-dialog-title').click()
  await expectLimitError(mng)
  expect(posts.count()).toBe(0)
  await amountOf(mng).click()
  await typeKeys(mng, '100000')
  await save(mng, 100_000, TODAY)
  await shot(mng, 'role-deputy-manage')

  await must(W.admin, 'PATCH', `/api/v1/teams/${W.team.slug}/shift-settings`, { deputyHourlyRateViewEnabled: true })
  try {
    const before = dbRates()
    const view = await sessionOf(browser, W.depView)
    await openList(view)
    await expect(memberRow(view).getByTestId('hourly-rate-value')).toContainText('100,000円/h')
    await expect(view.getByTestId('hourly-rate-readonly-notice')).toBeVisible()
    await expect(view.locator('[data-testid^="hourly-rate-edit-"]')).toHaveCount(0)
    await shot(view, 'role-deputy-view-only')
    expect((await postRate(W.depView, 1200, TODAY)).status).toBe(403)
    expect(dbRates()).toEqual(before)
  } finally {
    await must(W.admin, 'PATCH', `/api/v1/teams/${W.team.slug}/shift-settings`, { deputyHourlyRateViewEnabled: false })
  }
})

test('ロール: MEMBER・切替 OFF の副管理者・他チーム ADMIN・SYSTEM_ADMIN は URL 直打ちで「見つかりません」、登録も拒否', async ({ browser }) => {
  test.setTimeout(600_000)
  seedRate(1150)
  const before = dbRates()
  const denied: Array<[string, Actor]> = [
    ['deputy-off', W.depView], ['member', W.member], ['other-admin', W.otherAdmin], ['system-admin', W.sysAdmin],
  ]
  for (const [label, actor] of denied) {
    await test.step(label, async () => {
      const page = await sessionOf(browser, actor)
      await gotoAndHydrate(page, hourlyUrl())
      await expect(page.getByTestId('scope-not-found')).toBeVisible({ timeout: 60_000 })
      await page.waitForTimeout(2_000)
      await expect(page.getByTestId('hourly-rate-table')).toHaveCount(0)
      await expect(page.locator('body')).not.toContainText('円/h')
      await shot(page, `role-denied-${label}`)

      expect((await postRate(actor, 1200, PAST)).status, `${label}: 正しい金額は 403`).toBe(403)
      expect((await postRate(actor, 100_001, PAST)).status, `${label}: 超過額は入力検証が先で 400`).toBe(400)
      expect(dbRates(), `${label}: DB 不変`).toEqual(before)
    })
  }
  expect((await postRate(null, 1200, PAST)).status, '未認証').toBe(401)
  expect(dbRates()).toEqual(before)
})
