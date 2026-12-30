/**
 * 安否確認（/teams/{slug}/safety・/organizations/{slug}/safety）— 実機 E2E（CMP-261226-0027）
 *
 * API モックなし。実 BE・実 DB・実ブラウザで、チームと組織の両方について次を確かめる。
 *   - 管理者が画面から発動（通常・訓練）→ メンバーがお知らせから開いて回答 → 管理者の結果と一覧に反映
 *     → リマインダーが未回答者だけに届く → 終了 → 終了後の未回答メンバーの表示
 *   - タイトル空・二重回答（2 タブ）・終了と競合した回答・再読込・直リンク・存在しない／他チームの ID・記録 0 件・管理者 1 人だけ
 *   - 発動後・終了後の加入者は未回答者とリマインドの宛先に入らない。退会した回答者は「退会済みユーザー」
 *   - リマインドの 5 分以内の再送は理由を出して断る。送信中に別の行を選んでも一覧の札が更新される
 *   - ロール横断（URL 直打ち）: ADMIN / DEPUTY_ADMIN / MEMBER / SUPPORTER / GUEST / 他チームの利用者 / SYSTEM_ADMIN / 未ログイン
 *   - 360px とデスクトップ、6 言語の表示。どの画面でもコンソールエラーと想定外の 4xx/5xx が無い
 *
 * 操作の検証は必ず画面から行う。API・SQL は前提データの作成・後始末と、通知の受信者・保存結果の確認だけに使う。
 *
 * 実行（使い捨ての DB を使うこと）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   N1P1_MYSQL_CONTAINER=<MySQL コンテナ> N1P1_VALKEY_CONTAINER=<Valkey コンテナ> \
 *   npx playwright test tests/e2e/real/cmp-261226-0027-safety-check.real.spec.ts \
 *     -c playwright-real.config.ts --project chromium-real --no-deps
 * SHOT_DIR を指定すると、主な状態の画面をそのフォルダーへ保存する。
 */
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { expect, test, type Browser, type BrowserContext, type Locator, type Page, type Response } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { LANGS, type Lang } from './helpers/admin-i18n'
import { API, FE, createActor, must, sql, type Actor } from './helpers/n1p1-world'
import {
  TARGET_COUNT, buildWorld, createSafetyScope, ids, joinScope, recipients, resetErrorReportLimit, seedCheck, teardownWorld,
  type SafetyScope, type ScopeType, type World,
} from './helpers/cmp261226-0027-world'

test.use({ storageState: { cookies: [], origins: [] } })
test.setTimeout(240_000)

const API_PATH = '/api/v1/safety-checks'
const DESKTOP = { width: 1280, height: 900 }
const MOBILE = { width: 360, height: 800 }
const SCOPES: ScopeType[] = ['TEAM', 'ORGANIZATION']
const RUN = Date.now().toString(36)

type Tree = { [key: string]: string | Tree }
const texts = (lang: Lang) => {
  const tree = JSON.parse(readFileSync(path.resolve('app/locales', lang, 'safety_check.json'), 'utf-8')) as Tree
  return (key: string, params: Record<string, string | number> = {}): string => {
    const value = key.split('.').reduce<string | Tree | undefined>((node, k) => (typeof node === 'object' ? node[k] : undefined), tree.safetyCheck)
    if (typeof value !== 'string') throw new Error(`${lang} の safetyCheck.${key} が無い`)
    return Object.entries(params).reduce((text, [name, v]) => text.replace(`{${name}}`, String(v)), value)
  }
}
const ja = texts('ja')
const en = texts('en')

let world: World
const scopeOf = (type: ScopeType) => (type === 'TEAM' ? world.team : world.org)
const label = (type: ScopeType) => (type === 'TEAM' ? 'チーム' : '組織')

test.beforeAll(async () => {
  world = await buildWorld()
})
test.afterAll(async () => {
  expect(await teardownWorld(world), '後始末').toEqual([])
})

// ── 画面を開く・見張る ────────────────────────────────────────────────

interface Session {
  context: BrowserContext
  page: Page
  /** この文脈で起きた API の 4xx/5xx（`409 POST /api/...`）。想定したものは expectProblems で受け取る。 */
  failures: string[]
  /** 未捕捉の例外とコンソールのエラー（失敗した通信が自動で出す行を除く）。 */
  errors: string[]
  /** 画面が捕まえた失敗の内部報告（`[ErrorReport:quiet]`）。想定した 4xx のときだけ出てよい。 */
  reports: string[]
  /** 安否確認 API への要求（`GET /api/v1/safety-checks/1/results`）。 */
  calls: string[]
  dialogs: string[]
}
const sessions: Session[] = []

function watchPage(session: Session, page: Page): void {
  page.on('response', (r) => {
    const url = new URL(r.url())
    if (url.origin === new URL(API).origin && r.status() >= 400) session.failures.push(`${r.status()} ${r.request().method()} ${url.pathname}`)
  })
  page.on('request', (r) => {
    const url = new URL(r.url())
    if (r.method() !== 'OPTIONS' && url.pathname.startsWith(API_PATH)) session.calls.push(`${r.method()} ${url.pathname}`)
  })
  page.on('pageerror', (e) => session.errors.push(`pageerror ${e.message}`))
  page.on('console', (m) => {
    // 「Failed to load resource」は失敗した通信をブラウザが写したもの。API の失敗は failures で数える
    if (m.type() !== 'error' || m.text().startsWith('Failed to load resource')) return
    if (m.text().startsWith('[ErrorReport:quiet]')) session.reports.push(m.text())
    else session.errors.push(`console ${m.text()}`)
  })
}

async function signIn(
  browser: Browser, actor: Actor | null,
): Promise<Session> {
  resetErrorReportLimit()
  const context = await browser.newContext({
    baseURL: FE, storageState: { cookies: [], origins: [] }, locale: 'ja-JP', timezoneId: 'Asia/Tokyo',
    viewport: DESKTOP, deviceScaleFactor: 2,
  })
  const page = await context.newPage()
  page.setDefaultTimeout(20_000)
  const session: Session = { context, page, failures: [], errors: [], reports: [], calls: [], dialogs: [] }
  sessions.push(session)
  if (actor) await loginViaApi(page, actor, { apiBaseUrl: API })
  watchPage(session, page)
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
}

/** 想定した失敗だけが起き、それ以外の 4xx/5xx と画面のエラーが無い。 */
function expectProblems(session: Session, expected: string[] = []): void {
  expect.soft([...session.failures].sort(), '4xx/5xx の応答').toEqual([...expected].sort())
  expect.soft(session.errors, 'コンソールエラー').toEqual([])
  if (expected.length === 0) expect.soft(session.reports, '失敗の内部報告').toEqual([])
  session.reports.length = 0
  session.failures.length = 0
  session.errors.length = 0
}

async function shot(page: Page, name: string): Promise<void> {
  if (process.env.SHOT_DIR) await page.screenshot({ path: path.join(process.env.SHOT_DIR, `${name}.png`), fullPage: true })
}

// ── 画面の部品 ────────────────────────────────────────────────────────

const detail = (page: Page) => page.getByTestId('safety-check-detail')
const item = (page: Page, id: number) => page.getByTestId(`safety-check-item-${id}`)
const toast = (page: Page, text: string) => page.locator('.p-toast-message', { hasText: text })
/** 失敗の通知は 1 枚だけで、中身はこの文言。遅れて重なる 2 枚目も拾えるよう、少し待ってから数える。 */
async function expectSingleToast(page: Page, text: string, where: string): Promise<void> {
  await expect(toast(page, text), where).toBeVisible()
  await page.waitForTimeout(1_500)
  expect.soft(await page.locator('.p-toast-message').allInnerTexts(), `${where} の通知`).toEqual([expect.stringContaining(text)])
}
const checkUrl = (scope: SafetyScope, id: number | string) => `${scope.path}?check=${id}`

async function openCheck(page: Page, scope: SafetyScope, id: number): Promise<void> {
  await openPage(page, checkUrl(scope, id))
  await expect(detail(page)).toBeVisible({ timeout: 30_000 })
}

function sent(page: Page, method: string, suffix: RegExp): Promise<Response> {
  return page.waitForResponse((r) => {
    const { pathname } = new URL(r.url())
    return r.request().method() === method && pathname.startsWith(API_PATH) && suffix.test(pathname)
  })
}

async function expectSummary(page: Page, n: { rate: number; safe: number; support: number; other: number; unresponded: number }): Promise<void> {
  await expect(page.getByTestId('safety-result-rate').locator('p').first()).toHaveText(`${n.rate}%`)
  await expect(page.getByTestId('safety-result-safe').locator('p').first()).toHaveText(String(n.safe))
  await expect(page.getByTestId('safety-result-need-support').locator('p').first()).toHaveText(String(n.support))
  await expect(page.getByTestId('safety-result-other').locator('p').first()).toHaveText(String(n.other))
  await expect(page.getByTestId('safety-result-unresponded').locator('p').first()).toHaveText(String(n.unresponded))
}

/** 未回答者の一覧（氏名の集合）と見出しの人数。 */
async function expectUnresponded(page: Page, actors: Actor[]): Promise<void> {
  const region = page.getByTestId('safety-result-unresponded-users')
  if (actors.length === 0) {
    await expect(region).toHaveCount(0)
    return
  }
  await expect(region).toContainText(ja('results.unresponded_count', { count: actors.length }))
  for (const actor of [world.admin, world.deputy, world.member, world.silent, world.supporter, world.guest, world.enrolledGuest]) {
    await expect(region.getByText(actor.nickname, { exact: true }), actor.label).toHaveCount(actors.includes(actor) ? 1 : 0)
  }
}

async function trigger(page: Page, input: { title: string; message?: string; drill?: boolean }): Promise<{ id: number; response: Response }> {
  await page.getByTestId('safety-check-start').click()
  await page.getByTestId('safety-trigger-title').fill(input.title)
  if (input.message) await page.getByTestId('safety-trigger-message').fill(input.message)
  if (input.drill) await page.getByTestId('safety-trigger-drill').click()
  const [response] = await Promise.all([sent(page, 'POST', /safety-checks$/), page.getByTestId('safety-trigger-submit').click()])
  expect(response.status()).toBe(201)
  return { id: ((await response.json()) as { data: { id: number } }).data.id, response }
}

async function respond(page: Page, status: 'SAFE' | 'NEED_SUPPORT' | 'OTHER', message?: string): Promise<number> {
  await page.getByTestId(`safety-respond-${status}`).check()
  if (message) await page.getByTestId('safety-respond-message').fill(message)
  const [response] = await Promise.all([sent(page, 'POST', /\/respond$/), page.getByTestId('safety-respond-submit').click()])
  return response.status()
}

/** お知らせの一覧から、この安否確認の通知を押して開く。同じ安否確認の発動とリマインドの通知が並ぶので、行は最新の通知の ID で特定する。 */
async function openFromNotification(page: Page, actor: Actor, title: string, body: string, scope: SafetyScope, id: number): Promise<void> {
  const notificationId = sql(`SELECT MAX(id) FROM notifications WHERE user_id=${actor.id} AND source_type='SAFETY_CHECK' AND source_id=${id};`)
  await openPage(page, '/notifications')
  const row = page.locator(`[data-notification-id="${notificationId}"]`)
  await expect(row).toContainText(title, { timeout: 30_000 })
  await expect(row).toContainText(body)
  await row.click()
  await page.waitForURL((url) => `${url.pathname}${url.search}` === checkUrl(scope, id))
  await expect(detail(page)).toBeVisible({ timeout: 30_000 })
}

async function closeCheck(page: Page, answer: 'accept' | 'dismiss'): Promise<void> {
  const [dialog] = await Promise.all([
    page.waitForEvent('dialog').then(async (d) => {
      const message = d.message()
      await (answer === 'accept' ? d.accept() : d.dismiss())
      return message
    }),
    page.getByTestId('safety-check-close').click(),
  ])
  expect(dialog).toBe(ja('results.end_confirm'))
}

/** 管理の操作・集計が画面に無く、結果の API も呼んでいない。 */
async function expectNoManagement(session: Session): Promise<void> {
  for (const id of ['safety-check-start', 'safety-check-remind', 'safety-check-close', 'safety-result-rate', 'safety-result-responses', 'safety-result-unresponded-users']) {
    await expect(session.page.getByTestId(id)).toHaveCount(0)
  }
  expect(session.calls.filter((c) => /\/(results|unresponded|remind|close)$/.test(c))).toEqual([])
}

// ── 発動から終了まで ──────────────────────────────────────────────────

for (const type of SCOPES) {
  test(`${label(type)}: 発動 → お知らせから回答 → 結果 → リマインダー → 終了を画面から通せる`, async ({ browser }) => {
    test.setTimeout(420_000)
    const scope = scopeOf(type)
    const title = `Quake-${type}-${RUN}`
    const adminMessage = '震度5の地震が発生しました。\n全員の安否を確認します。'
    const memberMessage = '足をけがしました。<b>救助</b>を希望します'
    const admin = await signIn(browser, world.admin)

    // 発動。入口はスコープの画面のメニュー
    await openPage(admin.page, scope.path.replace(/\/safety$/, ''))
    // 親ページは権限を取り直す間、枠ごと読み込み表示に替わり、その間に開いたメニューは閉じる（安否確認とは別の既存の挙動）。
    // 通信が落ち着いてから押す
    await admin.page.waitForLoadState('networkidle')
    await admin.page.locator('button:has(.pi-bars)').first().click()
    if (type === 'ORGANIZATION') await admin.page.locator('.p-drawer').getByText('業務・運用', { exact: true }).click()
    await admin.page.locator('.p-drawer').locator(`a[href="${scope.path}"]`).click()
    await admin.page.waitForURL(`**${scope.path}`)
    await expect(admin.page.locator('.p-drawer')).toHaveCount(0)
    await expect(admin.page.getByRole('heading', { name: ja('title'), exact: true })).toBeVisible()

    // タイトルが空なら案内を出し、送らない
    await admin.page.getByTestId('safety-check-start').click()
    await expect(admin.page.getByRole('dialog')).toContainText(ja('trigger.warning'))
    await admin.page.getByTestId('safety-trigger-title').fill('   ')
    await admin.page.getByTestId('safety-trigger-submit').click()
    await expect(admin.page.getByTestId('safety-trigger-title-error')).toHaveText(ja('trigger.title_required'))
    expect(admin.calls.filter((c) => c === `POST ${API_PATH}`)).toEqual([])
    await shot(admin.page, `${type}-01-title-required`)
    await admin.page.getByRole('dialog').getByRole('button', { name: 'キャンセル', exact: true }).click()
    await expect(admin.page.getByRole('dialog')).toHaveCount(0)

    const { id, response } = await trigger(admin.page, { title, message: adminMessage })
    expect(response.request().postDataJSON()).toMatchObject({ title, scopeType: type, scopeId: scope.numericId, isDrill: false })
    await expect(toast(admin.page, ja('trigger.started'))).toBeVisible()
    await expect(admin.page.getByRole('dialog')).toHaveCount(0)
    await expect(admin.page).toHaveURL(new RegExp(`\\?check=${id}$`))
    await expect(detail(admin.page).getByRole('heading', { level: 2 })).toHaveText(title)
    await expect(detail(admin.page)).toContainText('震度5の地震が発生しました。')
    await expect(item(admin.page, id)).toContainText(ja('active'))
    await expect(item(admin.page, id)).toContainText(ja('list_rate', { rate: 0 }))
    await expectSummary(admin.page, { rate: 0, safe: 0, support: 0, other: 0, unresponded: TARGET_COUNT })
    await expect(admin.page.getByTestId('safety-result-responses')).toContainText(ja('results.empty'))
    await expectUnresponded(admin.page, [world.admin, world.deputy, world.member, world.silent, world.supporter])
    await shot(admin.page, `${type}-02-triggered`)

    // 対象者全員だけに通知が届く
    await expect.poll(() => recipients(id, 'SAFETY_CHECK'), { timeout: 30_000 })
      .toEqual(ids(world.admin, world.deputy, world.member, world.silent, world.supporter))

    // 一般メンバーがお知らせを押して開き、回答する
    const member = await signIn(browser, world.member)
    await openFromNotification(member.page, world.member, '緊急安否確認', `${label(type)}「${scope.name}」の安否確認「${title}」が届きました。`, scope, id)
    await expect(item(member.page, id)).toContainText(ja('results.unresponded'))
    await expect(item(member.page, id)).not.toContainText('%')
    await shot(member.page, `${type}-03-member-form`)
    await member.page.getByTestId('safety-respond-submit').click()
    await expect(member.page.getByTestId('safety-respond-status-error')).toHaveText(ja('respond.status_required'))
    expect(member.calls.filter((c) => c.endsWith('/respond'))).toEqual([])
    expect(await respond(member.page, 'NEED_SUPPORT', memberMessage)).toBe(201)
    await expect(toast(member.page, ja('respond.submitted'))).toBeVisible()
    const mine = member.page.getByTestId('safety-my-response')
    await expect(mine).toContainText(ja('response.NEED_SUPPORT'))
    await expect(mine).toContainText(memberMessage)
    await expect(member.page.getByTestId('safety-respond-submit')).toHaveCount(0)
    await expect(item(member.page, id)).toContainText(ja('responded'))
    await expectNoManagement(member)
    await shot(member.page, `${type}-04-member-responded`)
    // 再読込しても回答は残る
    await member.page.reload()
    await expect(mine).toContainText(memberMessage, { timeout: 30_000 })
    expectProblems(member)

    // 管理者の結果に反映される
    await admin.page.reload()
    await expectSummary(admin.page, { rate: 20, safe: 0, support: 1, other: 0, unresponded: 4 })
    const answers = admin.page.getByTestId('safety-result-responses').getByRole('listitem')
    await expect(answers).toHaveCount(1)
    await expect(answers).toContainText(world.member.nickname)
    await expect(answers).toContainText(memberMessage)
    await expect(answers).toContainText(ja('response.NEED_SUPPORT'))
    await expectUnresponded(admin.page, [world.admin, world.deputy, world.silent, world.supporter])
    await expect(item(admin.page, id)).toContainText(ja('list_rate', { rate: 20 }))

    // 管理者自身も同じ画面から回答でき、結果と一覧がその場で変わる
    expect(await respond(admin.page, 'SAFE')).toBe(201)
    await expect(admin.page.getByTestId('safety-my-response')).toContainText(ja('response.SAFE'))
    await expectSummary(admin.page, { rate: 40, safe: 1, support: 1, other: 0, unresponded: 3 })
    await expect(answers).toHaveCount(2)
    await expect(item(admin.page, id)).toContainText(ja('list_rate', { rate: 40 }))
    await expectUnresponded(admin.page, [world.deputy, world.silent, world.supporter])

    // 副管理者がリマインダーを送る。未回答者だけに届く
    const deputy = await signIn(browser, world.deputy)
    await openCheck(deputy.page, scope, id)
    const [reminded] = await Promise.all([sent(deputy.page, 'POST', /\/remind$/), deputy.page.getByTestId('safety-check-remind').click()])
    expect(reminded.status()).toBe(204)
    await expect(toast(deputy.page, ja('results.reminded'))).toBeVisible()
    await expect.poll(() => recipients(id, 'SAFETY_CHECK_REMINDER'), { timeout: 30_000 })
      .toEqual(ids(world.deputy, world.silent, world.supporter))
    await shot(deputy.page, `${type}-05-reminded`)
    expectProblems(deputy)

    // 5 分以内の再送は、理由を出して断る。5 分を過ぎれば送れる
    const remindAgain = () => Promise.all([sent(deputy.page, 'POST', /\/remind$/), deputy.page.getByTestId('safety-check-remind').click()])
    await expect(toast(deputy.page, ja('results.reminded'))).toHaveCount(0, { timeout: 15_000 })
    expect((await remindAgain())[0].status()).toBe(409)
    await expect(toast(deputy.page, ja('error.remind_too_frequent'))).toBeVisible()
    await shot(deputy.page, `${type}-05b-remind-too-frequent`)
    expect(recipients(id, 'SAFETY_CHECK_REMINDER')).toHaveLength(3)
    expectProblems(deputy, [`409 POST ${API_PATH}/${id}/remind`])
    sql(`UPDATE safety_checks SET last_reminder_at = last_reminder_at - INTERVAL 5 MINUTE WHERE id=${id};`)
    expect((await remindAgain())[0].status()).toBe(204)
    await expect(toast(deputy.page, ja('results.reminded'))).toBeVisible()
    await expect.poll(() => new Set(recipients(id, 'SAFETY_CHECK_REMINDER')), { timeout: 30_000 })
      .toEqual(new Set(ids(world.deputy, world.silent, world.supporter)))
    await expect.poll(() => recipients(id, 'SAFETY_CHECK_REMINDER').length, { timeout: 30_000 }).toBe(6)
    expectProblems(deputy)

    // サポーターも対象者として回答できる（メッセージなし）
    const supporter = await signIn(browser, world.supporter)
    await openFromNotification(supporter.page, world.supporter, '安否確認リマインド', `${label(type)}「${scope.name}」の安否確認「${title}」に未回答です。`, scope, id)
    expect(await respond(supporter.page, 'OTHER')).toBe(201)
    await expect(supporter.page.getByTestId('safety-my-response')).toContainText(ja('response.OTHER'))
    await expectNoManagement(supporter)
    expectProblems(supporter)

    // 終了。確認で取り消せば受付中のまま、承諾すると終了する
    await admin.page.reload()
    await expectSummary(admin.page, { rate: 60, safe: 1, support: 1, other: 1, unresponded: 2 })
    await closeCheck(admin.page, 'dismiss')
    expect(sql(`SELECT status FROM safety_checks WHERE id=${id};`)).toBe('ACTIVE')
    const [closed] = await Promise.all([sent(admin.page, 'POST', /\/close$/), closeCheck(admin.page, 'accept')])
    expect(closed.status()).toBe(200)
    await expect(toast(admin.page, ja('results.ended'))).toBeVisible()
    await expect(admin.page.getByTestId('safety-check-status')).toHaveText(ja('closed'))
    await expect(item(admin.page, id)).toContainText(ja('closed'))
    await expect(item(admin.page, id)).not.toContainText(ja('active'))
    await expect(admin.page.getByTestId('safety-check-remind')).toHaveCount(0)
    await expect(admin.page.getByTestId('safety-check-close')).toHaveCount(0)
    await expectSummary(admin.page, { rate: 60, safe: 1, support: 1, other: 1, unresponded: 2 })
    await expectUnresponded(admin.page, [world.deputy, world.silent])
    await shot(admin.page, `${type}-06-closed-admin`)
    expectProblems(admin)

    // 終了後に開いた未回答のメンバー（表示言語は英語）には、受付終了の案内だけが出る
    const silent = await signIn(browser, world.silent)
    await openFromNotification(silent.page, world.silent, 'Safety check reminder', `${type === 'TEAM' ? 'Team' : 'Organization'} "${scope.name}": you have not responded to the safety check: "${title}".`, scope, id)
    await expect(silent.page.getByTestId('safety-respond-closed')).toHaveText(en('respond.closed'))
    await expect(silent.page.getByTestId('safety-check-status')).toHaveText(en('closed'))
    await expect(silent.page.getByTestId('safety-respond-submit')).toHaveCount(0)
    await expect(item(silent.page, id)).toContainText(en('results.unresponded'))
    await expectNoManagement(silent)
    await shot(silent.page, `${type}-07-closed-unanswered-en`)
    expectProblems(silent)

    // 保存された回答は 3 件だけ
    expect(sql(`SELECT user_id, status FROM safety_responses WHERE safety_check_id=${id} ORDER BY user_id;`).split('\n').sort())
      .toEqual([`${world.admin.id}\tSAFE`, `${world.member.id}\tNEED_SUPPORT`, `${world.supporter.id}\tOTHER`].sort())
  })

  test(`${label(type)}: 訓練で発動すると、画面とお知らせに訓練と出る`, async ({ browser }) => {
    const scope = scopeOf(type)
    const title = `Drill-${type}-${RUN}`
    const admin = await signIn(browser, world.admin)
    await openPage(admin.page, scope.path)
    await admin.page.getByTestId('safety-check-start').click()
    await admin.page.getByTestId('safety-trigger-title').fill(title)
    await admin.page.getByTestId('safety-trigger-drill').click()
    await expect(admin.page.getByTestId('safety-trigger-submit')).toHaveText(ja('trigger.submit_drill'))
    await shot(admin.page, `${type}-08-drill-dialog`)
    const [response] = await Promise.all([sent(admin.page, 'POST', /safety-checks$/), admin.page.getByTestId('safety-trigger-submit').click()])
    expect(response.status()).toBe(201)
    const id = ((await response.json()) as { data: { id: number } }).data.id
    await expect(toast(admin.page, ja('trigger.started_drill'))).toBeVisible()
    await expect(detail(admin.page).getByRole('heading', { level: 2 })).toContainText(ja('drill'))
    await expect(item(admin.page, id)).toContainText(ja('drill'))
    expect(sql(`SELECT is_drill+0 FROM safety_checks WHERE id=${id};`)).toBe('1')
    // 次に開いた発動ダイアログは訓練のまま残らない
    await admin.page.getByTestId('safety-check-start').click()
    await expect(admin.page.getByTestId('safety-trigger-submit')).toHaveText(ja('trigger.submit'))
    expectProblems(admin)

    const member = await signIn(browser, world.member)
    await openFromNotification(member.page, world.member, '【訓練】緊急安否確認', title, scope, id)
    await expect(detail(member.page).getByRole('heading', { level: 2 })).toContainText(ja('drill'))
    expect(await respond(member.page, 'SAFE', '訓練で回答')).toBe(201)
    await expect(member.page.getByTestId('safety-my-response')).toContainText('訓練で回答')
    expectProblems(member)

    const silent = await signIn(browser, world.silent)
    await openFromNotification(silent.page, world.silent, '[Drill] Emergency safety check', title, scope, id)
    await expect(detail(silent.page).getByRole('heading', { level: 2 })).toContainText(en('drill'))
    expectProblems(silent)
  })

  test(`${label(type)}: 2 つのタブからの二重回答と、終了と競合した回答は、理由を出して最新の状態になる`, async ({ browser }) => {
    const scope = scopeOf(type)
    const doubled = await seedCheck(world.admin, scope, `Twice-${type}-${RUN}`)
    const raced = await seedCheck(world.admin, scope, `Race-${type}-${RUN}`)

    const member = await signIn(browser, world.member)
    const second = await member.context.newPage()
    watchPage(member, second)
    await openCheck(member.page, scope, doubled)
    await openCheck(second, scope, doubled)
    expect(await respond(member.page, 'SAFE', 'first')).toBe(201)
    expect(await respond(second, 'NEED_SUPPORT', 'second')).toBe(409)
    await expect(toast(second, ja('error.already_responded'))).toBeVisible()
    await expect(second.getByTestId('safety-my-response')).toContainText('first')
    await expect(item(second, doubled)).toContainText(ja('responded'))
    await shot(second, `${type}-09-double-response`)
    expect(sql(`SELECT status, message FROM safety_responses WHERE safety_check_id=${doubled};`)).toBe('SAFE\tfirst')
    expectProblems(member, [`409 POST ${API_PATH}/${doubled}/respond`])

    // 回答欄を開いている間に管理者が終了する
    await openCheck(second, scope, raced)
    const admin = await signIn(browser, world.admin)
    const adminSecond = await admin.context.newPage()
    watchPage(admin, adminSecond)
    await openCheck(admin.page, scope, raced)
    await openCheck(adminSecond, scope, raced)
    await Promise.all([sent(admin.page, 'POST', /\/close$/), closeCheck(admin.page, 'accept')])
    await expect(admin.page.getByTestId('safety-check-status')).toHaveText(ja('closed'))
    expect(await respond(second, 'SAFE')).toBe(409)
    await expect(toast(second, ja('error.closed'))).toBeVisible()
    await expect(second.getByTestId('safety-respond-closed')).toHaveText(ja('respond.closed'))
    await expect(item(second, raced)).toContainText(ja('closed'))
    await shot(second, `${type}-10-respond-after-close`)
    expect(sql(`SELECT COUNT(*) FROM safety_responses WHERE safety_check_id=${raced};`)).toBe('0')
    expectProblems(member, [`409 POST ${API_PATH}/${raced}/respond`])

    // 別のタブに残っていた管理者の画面から送ったリマインダーも、理由を出して終了の表示になる
    const [late] = await Promise.all([sent(adminSecond, 'POST', /\/remind$/), adminSecond.getByTestId('safety-check-remind').click()])
    expect(late.status()).toBe(409)
    await expect(toast(adminSecond, ja('error.closed'))).toBeVisible()
    await expect(adminSecond.getByTestId('safety-check-status')).toHaveText(ja('closed'))
    expect(recipients(raced, 'SAFETY_CHECK_REMINDER')).toEqual([])
    expectProblems(admin, [`409 POST ${API_PATH}/${raced}/remind`])
  })
}

for (const type of SCOPES) {
  test(`${label(type)}: 発動後・終了後に加入した人は未回答者とリマインドの宛先に入らず、退会した回答者は退会済みと出る`, async ({ browser }) => {
    const suffix = type === 'TEAM' ? 't' : 'o'
    const [stay, leaver, late, afterClose] = [
      await createActor(`c1334sty${suffix}`), await createActor(`c1334lev${suffix}`),
      await createActor(`c1334lat${suffix}`), await createActor(`c1334aft${suffix}`),
    ]
    // 残る人は独語、後から入る人は西語。お知らせの文面も確かめる
    sql(`UPDATE users SET locale='de' WHERE id=${stay.id}; UPDATE users SET locale='es' WHERE id=${late.id};`)
    const scope = await createSafetyScope(world.admin, type, `1334出入り`, [stay, leaver])
    const title = `Flux-${type}-${RUN}`
    const id = await seedCheck(world.admin, scope, title)
    await expect.poll(() => recipients(id, 'SAFETY_CHECK'), { timeout: 30_000 }).toEqual(ids(world.admin, stay, leaver))
    // 在籍の判定は 1 秒単位なので、発動と同じ秒に入らないようにする
    await expect.poll(() => Number(sql(`SELECT NOW() > created_at + INTERVAL 2 SECOND FROM safety_checks WHERE id=${id};`))).toBe(1)
    await joinScope(world.admin, scope, late)

    const leaving = await signIn(browser, leaver)
    await openCheck(leaving.page, scope, id)
    expect(await respond(leaving.page, 'SAFE', 'leaving')).toBe(201)
    expectProblems(leaving)
    await must(leaver, 'DELETE', '/api/v1/users/me', { currentPassword: leaver.password })

    const admin = await signIn(browser, world.admin)
    await openCheck(admin.page, scope, id)
    const answers = admin.page.getByTestId('safety-result-responses').getByRole('listitem')
    await expect(answers).toHaveCount(1)
    await expect(answers).toContainText('退会済みユーザー')
    await expect(answers).toContainText('leaving')
    await expect(answers).not.toContainText(leaver.nickname)
    const waiting = admin.page.getByTestId('safety-result-unresponded-users')
    await expect(waiting).toContainText(ja('results.unresponded_count', { count: 2 }))
    await expect(waiting).toContainText(world.admin.nickname)
    await expect(waiting).toContainText(stay.nickname)
    await expect(waiting).not.toContainText(late.nickname)
    await shot(admin.page, `${type}-17-withdrawn`)
    await Promise.all([sent(admin.page, 'POST', /\/remind$/), admin.page.getByTestId('safety-check-remind').click()])
    await expect.poll(() => recipients(id, 'SAFETY_CHECK_REMINDER'), { timeout: 30_000 }).toEqual(ids(world.admin, stay))

    // 独語のお知らせ
    const german = await signIn(browser, stay)
    await openFromNotification(german.page, stay, 'Erinnerung an den Sicherheitscheck', `Du hast auf den Sicherheitscheck noch nicht geantwortet: „${title}“.`, scope, id)
    await openPage(german.page, '/notifications')
    await expect(german.page.locator('[data-notification-id]', { hasText: 'Dringender Sicherheitscheck' })).toContainText(`„${title}“`)
    await shot(german.page, `${type}-18-notification-de`)
    expectProblems(german)

    // 発動後に入った人も、受付中なら画面から回答できる
    const joined = await signIn(browser, late)
    await openPage(joined.page, scope.path)
    await item(joined.page, id).click()
    expect(await respond(joined.page, 'SAFE', 'joined later')).toBe(201)
    await expect(joined.page.getByTestId('safety-my-response')).toContainText('joined later')
    expectProblems(joined)

    // 終了後に入った人も出ない。西語のお知らせは次の発動で届く
    await admin.page.reload()
    await expect(answers).toHaveCount(2)
    await Promise.all([sent(admin.page, 'POST', /\/close$/), closeCheck(admin.page, 'accept')])
    await joinScope(world.admin, scope, afterClose)
    await admin.page.reload()
    await expect(admin.page.getByTestId('safety-check-status')).toHaveText(ja('closed'), { timeout: 30_000 })
    await expect(waiting).toContainText(ja('results.unresponded_count', { count: 2 }))
    await expect(waiting).not.toContainText(afterClose.nickname)
    await expect(admin.page.getByTestId('safety-result-unresponded').locator('p').first()).toHaveText('2')
    await shot(admin.page, `${type}-19-late-joiner`)
    expectProblems(admin)
    const next = await seedCheck(world.admin, scope, `${title}-next`)
    await expect.poll(() => recipients(next, 'SAFETY_CHECK'), { timeout: 30_000 }).toEqual(ids(world.admin, stay, late, afterClose))
    await openFromNotification(joined.page, late, 'Verificación de seguridad urgente', `${type === 'TEAM' ? 'Equipo' : 'Organización'} «${scope.name}»: has recibido una verificación de seguridad: «${title}-next»`, scope, next)
    expectProblems(joined)
  })

  test(`${label(type)}: 回答や終了の送信中に別の行を選んでも、一覧の札が更新される`, async ({ browser }) => {
    const scope = scopeOf(type)
    const first = await seedCheck(world.admin, scope, `Busy-${type}-${RUN}`)
    const other = await seedCheck(world.admin, scope, `Idle-${type}-${RUN}`)
    /** 応答は作らず、実 BE への送信を release まで遅らせるだけ（遅い回線の再現）。 */
    const hold = async (page: Page, suffix: string) => {
      let release = () => {}
      const gate = new Promise<void>((resolve) => { release = resolve })
      await page.route(`**${API_PATH}/${first}/${suffix}`, async (route) => { await gate; await route.continue() })
      return () => release()
    }

    const member = await signIn(browser, world.member)
    await openCheck(member.page, scope, first)
    const releaseAnswer = await hold(member.page, 'respond')
    await member.page.getByTestId('safety-respond-SAFE').check()
    const answered = sent(member.page, 'POST', /\/respond$/)
    await member.page.getByTestId('safety-respond-submit').click()
    await expect(member.page.getByTestId('safety-respond-submit')).toBeDisabled()
    await item(member.page, other).click()
    await expect(detail(member.page).getByRole('heading', { level: 2 })).toHaveText(`Idle-${type}-${RUN}`)
    await expect(member.page.getByTestId('safety-respond-submit')).toBeEnabled()
    releaseAnswer()
    expect((await answered).status()).toBe(201)
    await expect(item(member.page, first)).toContainText(ja('responded'))
    await expect(item(member.page, other)).toContainText(ja('results.unresponded'))
    await expect(detail(member.page).getByRole('heading', { level: 2 })).toHaveText(`Idle-${type}-${RUN}`)
    expectProblems(member)

    const admin = await signIn(browser, world.admin)
    await openCheck(admin.page, scope, first)
    const releaseClose = await hold(admin.page, 'close')
    const closed = sent(admin.page, 'POST', /\/close$/)
    await closeCheck(admin.page, 'accept')
    await item(admin.page, other).click()
    await expect(detail(admin.page).getByRole('heading', { level: 2 })).toHaveText(`Idle-${type}-${RUN}`)
    releaseClose()
    expect((await closed).status()).toBe(200)
    await expect(item(admin.page, first)).toContainText(ja('closed'))
    await expect(admin.page.getByTestId('safety-check-status')).toHaveText(ja('active'))
    await expect(admin.page.getByTestId('safety-check-close')).toBeEnabled()
    expectProblems(admin)
  })
}

test('直リンク・再読込・戻るで同じ安否確認が出て、無い ID・他のスコープの ID では中身を出さない', async ({ browser }) => {
  const title = `Link-${RUN}`
  const first = await seedCheck(world.admin, world.team, title)
  const newer = await seedCheck(world.admin, world.team, `${title}-newer`)
  const orgCheck = await seedCheck(world.admin, world.org, `${title}-org`)
  const foreign = await seedCheck(world.outsider, world.otherTeam, `${title}-foreign`)

  for (const actor of [world.admin, world.member]) {
    const session = await signIn(browser, actor)
    const { page } = session
    await openCheck(page, world.team, first)
    await expect(detail(page).getByRole('heading', { level: 2 })).toHaveText(title)
    await expect(item(page, first)).toHaveAttribute('aria-current', 'true')
    await item(page, newer).click()
    await expect(detail(page).getByRole('heading', { level: 2 })).toHaveText(`${title}-newer`)
    await page.reload()
    await expect(detail(page).getByRole('heading', { level: 2 })).toHaveText(`${title}-newer`, { timeout: 30_000 })
    await page.goBack()
    await expect(detail(page).getByRole('heading', { level: 2 })).toHaveText(title, { timeout: 30_000 })
    expectProblems(session)

    // 存在しない・他チーム・同じ人が見られる別スコープの ID
    for (const [name, id] of [['missing', 999_999_999], ['foreign', foreign], ['org', orgCheck]] as const) {
      await openPage(page, checkUrl(world.team, id))
      await expect(page.getByTestId('safety-check-detail-error')).toContainText('お探しの情報を表示できませんでした', { timeout: 30_000 })
      await expect(detail(page)).toHaveCount(0)
      // 別スコープの ID は取得自体は成功するので、通知は出さず、欄の案内だけで知らせる
      if (name === 'org') await expect(page.locator('.p-toast-message')).toHaveCount(0)
      else await expectSingleToast(page, ja('error.not_found'), name)
      await expect(page.getByText(`${title}-${name}`)).toHaveCount(0)
      await expect(item(page, first)).toBeVisible()
      expect.soft(session.errors, `${name} のコンソールエラー`).toEqual([])
      expect.soft(session.failures.filter((f) => !new RegExp(`^404 GET ${API_PATH}/${id}$`).test(f)), name).toEqual([])
      expect.soft(session.reports.filter((r) => !/: 40[34]\b/.test(r)), `${name} の内部報告`).toEqual([])
      session.failures.length = 0
      session.reports.length = 0
      await shot(page, `TEAM-11-${name}-${actor === world.admin ? 'admin' : 'member'}`)
    }

    // 数でない値は選択なしとして扱う
    await openPage(page, checkUrl(world.team, 'abc'))
    await expect(page.getByText(ja('select'))).toBeVisible({ timeout: 30_000 })
    await expect(item(page, first)).toBeVisible()
    expectProblems(session)
  }
})

test('記録 0 件と管理者 1 人だけのチームで崩れず、発動から全員回答まで進む', async ({ browser }) => {
  const session = await signIn(browser, world.admin)
  const { page } = session
  await openPage(page, world.soloTeam.path)
  await expect(page.getByText(ja('empty'))).toBeVisible({ timeout: 30_000 })
  await expect(page.getByText(ja('select'))).toBeVisible()
  await shot(page, 'TEAM-12-empty')

  const { id } = await trigger(page, { title: `Solo-${RUN}` })
  await expectSummary(page, { rate: 0, safe: 0, support: 0, other: 0, unresponded: 1 })
  await expect.poll(() => recipients(id, 'SAFETY_CHECK'), { timeout: 30_000 }).toEqual(ids(world.admin))

  // メッセージは 200 字で打ち止めになり、200 字はそのまま保存される
  await page.getByTestId('safety-respond-SAFE').check()
  await page.getByTestId('safety-respond-message').click()
  await page.keyboard.insertText('あ'.repeat(210))
  await expect(page.getByTestId('safety-respond-message')).toHaveValue('あ'.repeat(200))
  const [response] = await Promise.all([sent(page, 'POST', /\/respond$/), page.getByTestId('safety-respond-submit').click()])
  expect(response.status()).toBe(201)
  await expectSummary(page, { rate: 100, safe: 1, support: 0, other: 0, unresponded: 0 })
  await expectUnresponded(page, [])
  await expect(item(page, id)).toContainText(ja('list_rate', { rate: 100 }))
  // 送る相手がいないのでリマインダーは押せない
  await expect(page.getByTestId('safety-check-remind')).toBeDisabled()
  expect(sql(`SELECT CHAR_LENGTH(message) FROM safety_responses WHERE safety_check_id=${id};`)).toBe('200')
  await shot(page, 'TEAM-13-solo-complete')
  expectProblems(session)
})

test('管理者が他チームの ID を開いたとき、詳細の応答が結果より遅くても「見つからない」と案内する', async ({ browser }) => {
  // 他スコープの ID では詳細・結果・未回答者がどれも 404 を返す。詳細が遅くても案内は1つで、結果・未回答者は呼ばないこと
  const title = `Foreign-${RUN}`
  const id = await seedCheck(world.outsider, world.otherTeam, title)
  const session = await signIn(browser, world.admin)
  const { page } = session
  // 応答の中身は変えず、詳細だけを遅らせる
  await page.route((url) => url.pathname === `${API_PATH}/${id}`, async (route) => {
    await new Promise((resolve) => setTimeout(resolve, 1_000))
    await route.continue()
  })
  await openPage(page, checkUrl(world.team, id))
  await expect(page.getByTestId('safety-check-detail-error')).toBeVisible({ timeout: 30_000 })
  await expect(page.getByText(title)).toHaveCount(0)
  await shot(page, 'TEAM-11-foreign-admin-late')
  await expect(page.getByTestId('safety-check-detail-error')).toContainText('お探しの情報を表示できませんでした')
  await expectSingleToast(page, ja('error.not_found'), 'foreign-late')
  // 見られない ID の結果・未回答者は取りに行かない
  expectProblems(session, [`404 GET ${API_PATH}/${id}`])
  expect(session.calls.filter((c) => c.startsWith(`GET ${API_PATH}/${id}/`))).toEqual([])
})

test('英語で使う人には、無い ID を開いたときも英語だけで知らせる', async ({ browser }) => {
  const session = await signIn(browser, world.silent)
  await openPage(session.page, checkUrl(world.team, 999_999))
  await expect(session.page.getByTestId('safety-check-detail-error')).toBeVisible({ timeout: 30_000 })
  await expectSingleToast(session.page, en('error.not_found'), 'missing-en')
  await expectReadable(session.page.locator('body'), 'en', 'missing-en')
  await shot(session.page, 'TEAM-11-missing-en')
  expect.soft(session.errors, 'コンソールエラー').toEqual([])
  expect.soft(session.failures.filter((f) => !f.startsWith(`404 GET ${API_PATH}/999999`)), '4xx/5xx の応答').toEqual([])
})

// ── ロール横断（URL 直打ち） ─────────────────────────────────────────

for (const type of SCOPES) {
  test(`${label(type)}: ロールごとに、URL 直打ちで見えるもの・できることが決まっている`, async ({ browser }) => {
    test.setTimeout(420_000)
    const scope = scopeOf(type)
    const title = `Roles-${type}-${RUN}`
    const id = await seedCheck(world.admin, scope, title)

    for (const actor of [world.admin, world.deputy]) {
      const session = await signIn(browser, actor)
      await openCheck(session.page, scope, id)
      for (const testid of ['safety-check-start', 'safety-check-remind', 'safety-check-close', 'safety-respond-submit']) {
        await expect(session.page.getByTestId(testid), `${actor.label} ${testid}`).toBeEnabled()
      }
      await expectSummary(session.page, { rate: 0, safe: 0, support: 0, other: 0, unresponded: TARGET_COUNT })
      expectProblems(session)
    }

    for (const actor of [world.member, world.supporter]) {
      const session = await signIn(browser, actor)
      await openCheck(session.page, scope, id)
      await expect(session.page.getByTestId('safety-respond-submit'), actor.label).toBeEnabled()
      await expect(item(session.page, id)).toContainText(ja('results.unresponded'))
      await expectNoManagement(session)
      await shot(session.page, `${type}-14-role-${actor.label}`)
      expectProblems(session)
    }

    // GUEST（在籍行の有無を問わない）・他チームの利用者・運営: 記録も操作も出ない
    for (const [name, actor] of [['guest', world.guest], ['enrolled-guest', world.enrolledGuest], ['outsider', world.outsider], ['operator', world.operator]] as const) {
      const session = await signIn(browser, actor)
      await openPage(session.page, checkUrl(scope, id))
      const refused = session.page.getByTestId('scope-not-found')
        .or(session.page.getByTestId(type === 'TEAM' ? 'safety-team-list-error-state' : 'safety-org-list-error-state'))
      await expect(refused, name).toBeVisible({ timeout: 30_000 })
      await expect(session.page.getByText(title)).toHaveCount(0)
      await expectSingleToast(session.page, ja('error.access_denied'), name)
      await expect(detail(session.page)).toHaveCount(0)
      await expect(session.page.getByTestId('safety-respond-submit')).toHaveCount(0)
      await expectNoManagement(session)
      await shot(session.page, `${type}-16-role-${name}`)
      expect.soft(session.errors, `${name} のコンソールエラー`).toEqual([])
      expect.soft(session.failures.filter((f) => !/^40[34] /.test(f)), `${name} の応答`).toEqual([])
    }

    // 未ログイン: ログイン画面へ
    const anonymous = await signIn(browser, null)
    await openPage(anonymous.page, checkUrl(scope, id))
    await anonymous.page.waitForURL(/\/login/)
    await expect(anonymous.page.getByText(title)).toHaveCount(0)
    expect(anonymous.calls).toEqual([])
  })
}

// ── 表示（幅・言語） ──────────────────────────────────────────────────

const KANA = /[぀-ヺー-ヿ]/
const KANA_OR_KANJI = /[぀-ヺー-ヿ一-鿿]/

/** 横にはみ出さず、キーの生表示も、その言語に無い日本語も無い。 */
async function expectReadable(region: Locator, lang: Lang, where: string): Promise<void> {
  const page = region.page()
  expect.soft(await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth), `${where} 横はみ出し`).toBeLessThanOrEqual(0)
  const placeholders = await region.locator('input, textarea').evaluateAll((nodes) => nodes.map((n) => n.getAttribute('placeholder') ?? ''))
  const lines = [await region.innerText(), ...placeholders].flatMap((t) => t.split(/[\n\t]/)).map((l) => l.trim()).filter(Boolean)
  expect(lines.length, where).toBeGreaterThan(3)
  expect.soft(lines.filter((l) => /safetyCheck\.|^(button|label|dialog)\.\w+/.test(l)), `${where} 未解決のキー`).toEqual([])
  // 見出しと詳細のチーム名・組織名（CMP-261229-0547）は利用者が付けた名前で、訳の対象ではない。その要素の文字だけを除く
  const names = await region.page().locator('[data-testid="safety-scope-name"], [data-testid="safety-detail-scope-name"]').allInnerTexts()
  if (lang !== 'ja') expect.soft(lines.filter((l) => !names.includes(l)).filter((l) => (lang === 'zh' ? KANA : KANA_OR_KANJI).test(l)), `${where} 日本語の残り`).toEqual([])
}

/** 文字が部品の枠からはみ出したり、切れたりしていない（共通シェルのメニューボタンはアイコンだけなので見ない）。 */
async function expectNoClipping(region: Locator, where: string): Promise<void> {
  const clipped = await region.locator('button:not([data-testid="scope-sidebar-toggle"]), .p-tag, h1, h2, h3, p, label, legend, li').evaluateAll((nodes) =>
    nodes.filter((n) => (n as HTMLElement).offsetParent !== null && n.scrollWidth - n.clientWidth > 1 && getComputedStyle(n).display !== 'inline')
      .map((n) => (n.textContent ?? '').trim().slice(0, 60) || n.outerHTML.slice(0, 300)))
  expect.soft(clipped, `${where} 枠からのはみ出し`).toEqual([])
}

for (const type of SCOPES) {
  test(`${label(type)}: 6 言語・360px とデスクトップで、管理者とメンバーの画面が読める`, async ({ browser }) => {
    test.setTimeout(600_000)
    const scope = scopeOf(type)
    // 折り返しの無い長いタイトルでも崩れないこと
    const id = await seedCheck(world.admin, scope, `Layout-${RUN}-${'x'.repeat(120)}`)
    const seeded = await signIn(browser, world.supporter)
    await openCheck(seeded.page, scope, id)
    expect(await respond(seeded.page, 'OTHER', `https://example.com/${'y'.repeat(150)}`)).toBe(201)

    const admin = await signIn(browser, world.admin)
    const member = await signIn(browser, world.member)
    // 端末に残した言語も合わせる（ログインし直すと 1 人あたりのログイン回数の上限に当たる）
    const useLang = (session: Session, lang: Lang) => session.page.evaluate((locale) => {
      localStorage.setItem('currentUser', JSON.stringify({ ...JSON.parse(localStorage.getItem('currentUser')!), locale }))
    }, lang)
    try {
      for (const lang of LANGS) {
        const t = texts(lang)
        sql(`UPDATE users SET locale='${lang}' WHERE id IN (${world.admin.id}, ${world.member.id});`)
        for (const session of [admin, member]) await useLang(session, lang)
        for (const viewport of [MOBILE, DESKTOP]) {
          const where = `${lang}-${viewport.width}`
          for (const session of [admin, member]) await session.page.setViewportSize(viewport)
          await openCheck(admin.page, scope, id)
          await expect(admin.page.locator('html')).toHaveAttribute('lang', new RegExp(`^${lang}`))
          await expect(admin.page.getByTestId('safety-check-start')).toHaveText(t('start'))
          await expect(admin.page.getByTestId('safety-check-remind')).toHaveText(t('results.remind'))
          await expect(item(admin.page, id)).toContainText(t('list_rate', { rate: 20 }))
          const main = admin.page.locator('main').last()
          await expectReadable(main, lang, `${where} 管理者`)
          await expectNoClipping(main, `${where} 管理者`)
          await shot(admin.page, `${type}-20-admin-${where}`)
          await admin.page.getByTestId('safety-check-start').click()
          await admin.page.getByTestId('safety-trigger-submit').click()
          await expect(admin.page.getByTestId('safety-trigger-title-error')).toHaveText(t('trigger.title_required'))
          const dialog = admin.page.getByRole('dialog')
          // 押した直後の波紋（ripple）はボタンの内側の幅を一時的に広げるので、中の部品の動きも終わってから測る
          await expect.poll(() => dialog.evaluate((el) => el.getAnimations({ subtree: true }).length)).toBe(0)
          await expectReadable(dialog, lang, `${where} 発動`)
          await expectNoClipping(dialog, `${where} 発動`)
          const box = (await dialog.boundingBox())!
          expect.soft(box.x, `${where} 発動の左端`).toBeGreaterThanOrEqual(0)
          expect.soft(box.x + box.width, `${where} 発動の右端`).toBeLessThanOrEqual(viewport.width)
          await shot(admin.page, `${type}-21-trigger-${where}`)
          expectProblems(admin)

          await openCheck(member.page, scope, id)
          await expect(member.page.getByTestId('safety-respond-submit')).toHaveText(t('respond.submit'))
          await expectReadable(member.page.locator('main').last(), lang, `${where} メンバー`)
          await expectNoClipping(member.page.locator('main').last(), `${where} メンバー`)
          if (viewport === MOBILE) {
            // 通知から開いた人は、一覧より先に回答欄が見える
            const [form, list] = [await member.page.getByTestId('safety-respond-submit').boundingBox(), await item(member.page, id).boundingBox()]
            expect.soft(form!.y, `${where} 回答欄は一覧より上`).toBeLessThan(list!.y)
          }
          await shot(member.page, `${type}-22-member-${where}`)
          expectProblems(member)
        }
      }
    } finally {
      sql(`UPDATE users SET locale='ja' WHERE id IN (${world.admin.id}, ${world.member.id});`)
    }
  })
}
