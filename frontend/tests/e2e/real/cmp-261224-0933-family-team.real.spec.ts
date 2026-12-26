/**
 * 戦役 CMP-261224-0933（チームの家族向け画面: 当番・コイントス共有・近日の記念日）の実機E2E。
 * モックなし・実BE・実FE・実DB。対象操作は画面のクリックと入力で行い、API はログイン・前提データ・
 * 後始末・結果の裏取りにだけ使う。
 *
 * 前提（検証専用の seed 済み環境。共有 DB では流さない）:
 * - チーム id=1 に e2e-admin@（ADMIN）/ e2e-user@（MEMBER）/ e2e-supporter@（SUPPORTER）。e2e-outsider@ は無所属。
 * - チームのチャンネルへの参加は e2e-admin が「全体連絡」の1件だけ、e2e-user は0件。
 * - 閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED が開いている（対象の3画面は範囲外ルートのため）。
 *
 * 実行（cd frontend。ポートは確保した組を指定する）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> E2E_DB_CONTAINER=<MySQL コンテナ名> \
 *     npx playwright test -c playwright-cmp-261224-0933.config.ts
 */
import { execFileSync } from 'node:child_process'
import path from 'node:path'
import { test, expect } from '@playwright/test'
import type { Browser, BrowserContext, Locator, Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration, waitForSpinnerGone } from '../helpers/wait'

const FE = process.env.BASE_URL!
const API = process.env.API_BASE_URL!
const DB_CONTAINER = process.env.E2E_DB_CONTAINER!
const DB_USER = process.env.E2E_MYSQL_USER || 'mannschaft'
const DB_PASSWORD = process.env.E2E_MYSQL_PASSWORD || 'mannschaft'
const DB_NAME = process.env.E2E_MYSQL_DATABASE || 'mannschaft'
const TEAM_ID = Number(process.env.E2E_TEAM_ID || 1)
const PASSWORD = 'TestPass2026!'
const EVID_DIR = path.resolve('test-results', 'cmp-261224-0933')

/** 作成データの目印。SQL にそのまま埋めるため英数字だけにする。 */
const RUN = `E2E0933${Date.now().toString(36)}`

const USERS = {
  admin: 'e2e-admin@test.mannschaft.local',
  member: 'e2e-user@test.mannschaft.local',
  outsider: 'e2e-outsider@test.mannschaft.local',
} as const
type Who = keyof typeof USERS

interface Member { userId: number; displayName: string; roleName: string }
interface Channel { id: number; identity: { teamId: number | null; channelType: string }; meta: { name: string | null } }
interface Duty { id: number; dutyName: string; rotationType: string; memberOrder: number[]; startDate: string; icon: string; enabled: boolean }
interface Toss { id: number; result: string; sharedToChat: boolean }

const DESKTOP = { width: 1280, height: 800 }
const NARROW = { width: 360, height: 740 }

const sessions = new Map<string, { context: BrowserContext; page: Page }>()
let slug = ''

// ── ログイン・API・DB（前提・裏取り・後始末だけに使う） ─────────────────

async function sessionOf(browser: Browser, who: Who, viewport = DESKTOP): Promise<Page> {
  const key = `${who}-${viewport.width}`
  const hit = sessions.get(key)
  if (hit) return hit.page
  const context = await browser.newContext({
    baseURL: FE, viewport, deviceScaleFactor: 2, locale: 'ja-JP', timezoneId: 'Asia/Tokyo',
    storageState: { cookies: [], origins: [] },
  })
  const page = await context.newPage()
  await loginViaApi(page, { email: USERS[who], password: PASSWORD }, { apiBaseUrl: API, deferNavigation: true })
  sessions.set(key, { context, page })
  return page
}

async function apiCall<T>(page: Page, method: 'GET' | 'POST' | 'DELETE', apiPath: string, data?: unknown): Promise<{ status: number; data: T; code?: string }> {
  const res = await page.request.fetch(`${API}/api/v1${apiPath}`, { method, data })
  const text = await res.text()
  const body = (text ? JSON.parse(text) : {}) as { data?: T; error?: { code?: string } }
  return { status: res.status(), data: body.data as T, code: body.error?.code }
}

async function apiOk<T>(page: Page, method: 'GET' | 'POST' | 'DELETE', apiPath: string, data?: unknown): Promise<T> {
  const res = await apiCall<T>(page, method, apiPath, data)
  expect([200, 201, 204], `${method} ${apiPath} -> ${res.status} ${res.code ?? ''}`).toContain(res.status)
  return res.data
}

function sql(statement: string): string {
  const args = [
    'exec', '-i', '-e', `MYSQL_PWD=${DB_PASSWORD}`, DB_CONTAINER,
    'mysql', `-u${DB_USER}`, '--default-character-set=utf8mb4', '-N', '-B', `--database=${DB_NAME}`,
  ]
  const file = process.platform === 'win32' ? 'wsl.exe' : 'docker'
  const fullArgs = process.platform === 'win32' ? ['-e', 'docker', ...args] : args
  return execFileSync(file, fullArgs, { input: statement, encoding: 'utf8', stdio: ['pipe', 'pipe', 'pipe'], timeout: 60_000 }).trim()
}

const sqlIds = (statement: string): number[] => sql(statement).split('\n').filter(Boolean).map(Number)

const teamMembers = (page: Page) => apiOk<Member[]>(page, 'GET', `/teams/${slug}/members?size=50`)
const listDuties = (page: Page) => apiOk<Duty[]>(page, 'GET', `/teams/${slug}/duties`)
const dutyNamed = async (page: Page, name: string) => (await listDuties(page)).find((d) => d.dutyName === name)

async function teamChannels(page: Page): Promise<Channel[]> {
  const all = await apiOk<Channel[]>(page, 'GET', `/chat/channels?teamId=${TEAM_ID}`)
  return all.filter((c) => c.identity.teamId === TEAM_ID && ['TEAM_PUBLIC', 'TEAM_PRIVATE'].includes(c.identity.channelType))
}

// ── 後始末 ─────────────────────────────

let extraChannelId: number | null = null

async function cleanup(admin: Page) {
  for (const duty of (await listDuties(admin)).filter((d) => d.dutyName.includes(RUN))) {
    await apiOk(admin, 'DELETE', `/teams/${slug}/duties/${duty.id}`)
  }
  const anniversaries = await apiOk<Array<{ id: number; name: string }>>(admin, 'GET', `/teams/${slug}/anniversaries`)
  for (const item of anniversaries.filter((a) => a.name.includes(RUN))) {
    await apiOk(admin, 'DELETE', `/teams/${slug}/anniversaries/${item.id}`)
  }
  // チャット投稿とコイントスは削除 API が無いので、この実行が作った行を ID で消す。
  const messageIds = sqlIds(`SELECT id FROM chat_messages WHERE body LIKE '%${RUN}%';`)
  if (messageIds.length > 0) {
    sql(`DELETE FROM chat_messages WHERE id IN (${messageIds.join(',')});`)
    sql(`UPDATE chat_channels SET last_message_at=NULL, last_message_preview=NULL WHERE team_id=${TEAM_ID} AND last_message_preview LIKE '%${RUN}%';`)
  }
  const tossIds = sqlIds(`SELECT id FROM coin_toss_results WHERE question LIKE '%${RUN}%';`)
  if (tossIds.length > 0) sql(`DELETE FROM coin_toss_results WHERE id IN (${tossIds.join(',')});`)
  if (extraChannelId !== null) {
    await apiOk(admin, 'DELETE', `/chat/channels/${extraChannelId}`)
    sql(`DELETE FROM chat_channel_members WHERE channel_id=${extraChannelId}; DELETE FROM chat_channels WHERE id=${extraChannelId};`)
    extraChannelId = null
  }
}

// ── 画面操作 ─────────────────────────────

async function open(page: Page, url: string) {
  await page.goto(url, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await waitForSpinnerGone(page)
}

async function shot(page: Page, name: string) {
  await page.screenshot({ path: path.join(EVID_DIR, `${name}.png`) })
}

/** 当番カードのうち、編集・削除ボタンを含む一番内側の行。 */
const dutyRow = (page: Page, name: string) => page.locator('div').filter({ hasText: name })
  .filter({ has: page.locator('button:has(.pi-pencil)') }).last()

async function openDutyCreate(page: Page): Promise<Locator> {
  await page.getByRole('button', { name: '当番を追加', exact: true }).click()
  const dialog = page.getByRole('dialog')
  await expect(dialog).toBeVisible()
  await expect(dialog.getByTestId('duty-members-loading')).toHaveCount(0)
  return dialog
}

async function openDutyEdit(page: Page, name: string): Promise<Locator> {
  await dutyRow(page, name).locator('button:has(.pi-pencil)').click()
  const dialog = page.getByRole('dialog')
  await expect(dialog).toBeVisible()
  await expect(dialog.getByTestId('duty-members-loading')).toHaveCount(0)
  return dialog
}

async function pickMembers(dialog: Locator, members: Member[]) {
  for (const m of members) await dialog.getByTestId(`duty-add-${m.userId}`).click()
}

/** 担当にできる正式メンバーを先頭から取る。 */
async function regularMembers(page: Page, count: number): Promise<Member[]> {
  const regular = (await teamMembers(page)).filter((m) => m.roleName !== 'SUPPORTER' && m.roleName !== 'GUEST')
  expect(regular.length).toBeGreaterThanOrEqual(count)
  return regular.slice(0, count)
}

async function toss(page: Page, question: string): Promise<Toss> {
  await page.getByPlaceholder('例: 今日のランチは？').fill(question)
  const [res] = await Promise.all([
    page.waitForResponse((r) => r.request().method() === 'POST' && /\/coin-toss$/.test(new URL(r.url()).pathname)),
    page.getByRole('button', { name: 'トス！', exact: true }).click(),
  ])
  expect(res.status()).toBe(200)
  await expect(page.getByTestId('coin-share-open')).toBeVisible()
  return ((await res.json()) as { data: Toss }).data
}

async function openShare(page: Page): Promise<Locator> {
  await page.getByTestId('coin-share-open').click()
  const dialog = page.getByRole('dialog', { name: 'チャットに共有' })
  await expect(dialog).toBeVisible()
  await expect(dialog.getByTestId('coin-share-loading')).toHaveCount(0)
  return dialog
}

async function expectShared(page: Page) {
  await expect(page.getByTestId('coin-shared')).toHaveText('共有済み')
  await expect(page.getByTestId('coin-share-open')).toHaveCount(0)
  await expect(page.getByRole('dialog', { name: 'チャットに共有' })).toHaveCount(0)
}

async function expectOneMessage(page: Page, channelId: number, question: string, result: string, senderName: string) {
  await open(page, `/teams/${slug}/chat?channel=${channelId}`)
  const message = page.getByTestId('chat-message').filter({ hasText: question })
  await expect(message).toHaveCount(1)
  await expect(message).toContainText(`Q: ${question} → ${result}`)
  await expect(message).toContainText(senderName)
}

async function expectNoHorizontalOverflow(page: Page, dialog: Locator) {
  const pageOverflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
  expect(pageOverflow, 'ページ全体の横はみ出し(px)').toBeLessThanOrEqual(0)
  const box = (await dialog.boundingBox())!
  expect(box.x).toBeGreaterThanOrEqual(0)
  expect(box.x + box.width).toBeLessThanOrEqual(NARROW.width)
  const inner = await dialog.evaluate((el) => Math.max(...[el, ...el.querySelectorAll('.p-dialog-content')].map((n) => n.scrollWidth - n.clientWidth)))
  expect(inner, 'ダイアログ内の横はみ出し(px)').toBeLessThanOrEqual(0)
}

// ── 日付（利用者のタイムゾーン Asia/Tokyo の今日を基準にする） ─────────

const DAY_MS = 86_400_000
const todayJst = () => new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Tokyo' }).format(new Date())
const utc = (ymd: string) => Date.parse(`${ymd}T00:00:00Z`)
const addDays = (ymd: string, days: number) => new Date(utc(ymd) + days * DAY_MS).toISOString().slice(0, 10)
/** 同じ月日の過去の年。4年戻すので 2/29 もそのまま実在する。 */
const pastYear = (ymd: string) => `${Number(ymd.slice(0, 4)) - 4}${ymd.slice(4)}`

async function addAnniversary(page: Page, name: string, date: string, repeat: boolean) {
  await page.getByRole('button', { name: '記念日を追加', exact: true }).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByPlaceholder('例: 創立記念日').fill(name)
  await dialog.locator('input[type="date"]').fill(date)
  if (!repeat) await dialog.getByText('毎年繰り返す', { exact: true }).click()
  await expect(dialog.locator('#repeatAnnually')).toBeChecked({ checked: repeat })
  await dialog.getByRole('button', { name: '作成', exact: true }).click()
  await expect(dialog).toBeHidden()
}

// ── テスト ─────────────────────────────

test.describe('CMP-261224-0933 チームの家族向け画面', () => {
  test.beforeAll(async ({ browser }) => {
    const admin = await sessionOf(browser, 'admin')
    const teams = await apiOk<Array<{ id: number; slug: string }>>(admin, 'GET', '/me/teams')
    slug = teams.find((t) => t.id === TEAM_ID)!.slug
    const flags = await apiOk<Array<{ flagKey: string; enabled: boolean }>>(admin, 'GET', '/public/feature-flags')
    expect(flags.find((f) => f.flagKey === 'FEATURE_EXTENDED_SCOPE_ENABLED')?.enabled, '閉鎖キーが開いていること').toBe(true)
  })

  test.afterEach(async ({ browser }) => {
    await cleanup(await sessionOf(browser, 'admin'))
  })

  test.afterAll(async () => {
    for (const { context } of sessions.values()) await context.close()
    sessions.clear()
  })

  // ── 1. ADMIN の当番 ─────────────────

  test('S1-1 ADMIN は担当を並べ替えて当番を作れ、再読込後の編集でも順番が保たれる', async ({ browser }) => {
    const page = await sessionOf(browser, 'admin')
    const [a, b, c] = await regularMembers(page, 3)
    const name = `${RUN}ゴミ出し`
    await open(page, `/teams/${slug}/duties`)
    const dialog = await openDutyCreate(page)
    await dialog.getByTestId('duty-name').fill(name)
    await pickMembers(dialog, [a!, b!, c!])
    await dialog.getByTestId(`duty-up-${c!.userId}`).click() // a, c, b
    await dialog.getByTestId(`duty-down-${a!.userId}`).click() // c, a, b
    const names = [c!.displayName, a!.displayName, b!.displayName]
    await expect(dialog.getByTestId('duty-selected-name')).toHaveText(names)
    await shot(page, 's1-1-dialog')
    await dialog.getByTestId('duty-save').click()
    await expect(dialog).toBeHidden()
    await expect(dutyRow(page, name)).toBeVisible()
    await shot(page, 's1-1-list')

    await page.reload({ waitUntil: 'domcontentloaded' })
    await waitForHydration(page)
    const edit = await openDutyEdit(page, name)
    await expect(edit.getByTestId('duty-selected-name')).toHaveText(names)
    await shot(page, 's1-1-reopen')
    expect((await dutyNamed(page, name))?.memberOrder).toEqual([c!.userId, a!.userId, b!.userId])
  })

  test('S1-2 ローテーション種別は日替わり・週替わりだけで、どれも保存できる', async ({ browser }) => {
    const page = await sessionOf(browser, 'admin')
    const members = await regularMembers(page, 2)
    await open(page, `/teams/${slug}/duties`)
    let dialog = await openDutyCreate(page)
    await dialog.locator('.p-select').click()
    const labels = (await page.getByRole('option').allInnerTexts()).map((s) => s.trim())
    await shot(page, 's1-2-options')
    expect(labels).toEqual(['日替わり', '週替わり'])
    expect(labels).not.toContain('月替わり')
    // 選択肢の一覧を開いたままにしないよう、画面を開き直してから保存に進む
    await open(page, `/teams/${slug}/duties`)

    const expected: Record<string, string> = { 日替わり: 'DAILY', 週替わり: 'WEEKLY' }
    for (const label of labels) {
      const name = `${RUN}種別${label}`
      dialog = await openDutyCreate(page)
      await dialog.getByTestId('duty-name').fill(name)
      await dialog.locator('.p-select').click()
      await page.getByRole('option', { name: label, exact: true }).click()
      await pickMembers(dialog, members)
      await dialog.getByTestId('duty-save').click()
      await expect(dialog).toBeHidden()
      await expect(dutyRow(page, name)).toContainText(label)
      expect((await dutyNamed(page, name))?.rotationType).toBe(expected[label])
    }
    await shot(page, 's1-2-saved')
  })

  test('S1-3 担当が0人では保存できない', async ({ browser }) => {
    const page = await sessionOf(browser, 'admin')
    const [a] = await regularMembers(page, 1)
    await open(page, `/teams/${slug}/duties`)
    const dialog = await openDutyCreate(page)
    await dialog.getByTestId('duty-name').fill(`${RUN}担当なし`)
    await expect(dialog.getByTestId('duty-members-required')).toBeVisible()
    await expect(dialog.getByTestId('duty-save')).toBeDisabled()
    // 1人足して外すと、また保存できなくなる
    await pickMembers(dialog, [a!])
    await expect(dialog.getByTestId('duty-save')).toBeEnabled()
    await dialog.getByTestId(`duty-remove-${a!.userId}`).click()
    await expect(dialog.getByTestId('duty-save')).toBeDisabled()
    await shot(page, 's1-3-no-member')
    expect(await dutyNamed(page, `${RUN}担当なし`)).toBeUndefined()
  })

  test('S1-4 編集で値を保持したまま更新できる', async ({ browser }) => {
    const page = await sessionOf(browser, 'admin')
    const members = await regularMembers(page, 2)
    const name = `${RUN}保持`
    const startDate = addDays(todayJst(), -3)
    await open(page, `/teams/${slug}/duties`)
    const dialog = await openDutyCreate(page)
    await dialog.getByTestId('duty-name').fill(name)
    await dialog.locator('.p-select').click()
    await page.getByRole('option', { name: '週替わり', exact: true }).click()
    await dialog.getByTestId('duty-start-date').fill(startDate)
    await dialog.locator('input.w-20').fill('🧹')
    await dialog.getByText('有効', { exact: true }).click() // 無効にして、更新で有効に戻らないことを見る
    await pickMembers(dialog, members)
    await dialog.getByTestId('duty-save').click()
    await expect(dialog).toBeHidden()
    const before = await dutyNamed(page, name)
    expect(before).toMatchObject({ rotationType: 'WEEKLY', startDate, icon: '🧹', enabled: false })

    const edit = await openDutyEdit(page, name)
    await expect(edit.getByTestId('duty-name')).toHaveValue(name)
    await expect(edit.getByTestId('duty-start-date')).toHaveValue(startDate)
    await expect(edit.locator('#dutyEnabled')).not.toBeChecked()
    await edit.getByRole('button', { name: '更新', exact: true }).click()
    await expect(edit).toBeHidden()
    await expect(dutyRow(page, name)).toContainText('週替わり')
    await shot(page, 's1-4-updated')
    const after = await dutyNamed(page, name)
    expect(after).toMatchObject({
      id: before!.id, rotationType: 'WEEKLY', startDate, icon: '🧹', enabled: false, memberOrder: before!.memberOrder,
    })
  })

  test('S1-5 SUPPORTER は担当の候補に出ない', async ({ browser }) => {
    const page = await sessionOf(browser, 'admin')
    const supporters = (await teamMembers(page)).filter((m) => m.roleName === 'SUPPORTER')
    expect(supporters.length).toBeGreaterThan(0)
    const [regular] = await regularMembers(page, 1)
    await open(page, `/teams/${slug}/duties`)
    const dialog = await openDutyCreate(page)
    await expect(dialog.getByTestId(`duty-add-${regular!.userId}`)).toBeVisible()
    for (const s of supporters) {
      await expect(dialog.getByTestId(`duty-add-${s.userId}`)).toHaveCount(0)
      await expect(dialog.getByText(s.displayName, { exact: true })).toHaveCount(0)
    }
    await shot(page, 's1-5-candidates')
  })

  // ── 2. 一般メンバー ─────────────────

  test('S2 一般メンバーには当番の追加・編集・削除のボタンが無い', async ({ browser }) => {
    const admin = await sessionOf(browser, 'admin')
    const [a] = await regularMembers(admin, 1)
    const name = `${RUN}閲覧用`
    await apiOk(admin, 'POST', `/teams/${slug}/duties`, {
      dutyName: name, rotationType: 'DAILY', memberOrder: [a!.userId], startDate: todayJst(), icon: '📋', isEnabled: true,
    })
    const page = await sessionOf(browser, 'member')
    await open(page, `/teams/${slug}/duties`)
    await expect(page.getByText(name).first()).toBeVisible()
    // ボタンの出し分けは権限取得の後に決まるので、通信が落ち着いてから「無い」ことを見る
    await page.waitForLoadState('networkidle')
    await expect(page.getByRole('button', { name: '当番を追加' })).toHaveCount(0)
    await expect(page.locator('button:has(.pi-pencil)')).toHaveCount(0)
    await expect(page.locator('button:has(.pi-trash)')).toHaveCount(0)
    await shot(page, 's2-member')
  })

  // ── 3. コイントスの共有 ─────────────

  test('S3-1 参加チャンネルが1件なら選択済みで、連打しても投稿は1件になる', async ({ browser }) => {
    const page = await sessionOf(browser, 'admin')
    const channels = await teamChannels(page)
    expect(channels.map((c) => c.meta.name), '前提: 管理者の参加チャンネルは全体連絡の1件').toEqual(['全体連絡'])
    const me = await apiOk<{ id: number }>(page, 'GET', '/users/me')
    const myName = (await teamMembers(page)).find((m) => m.userId === me.id)!.displayName
    const question = `${RUN} 1件の共有`

    await open(page, `/teams/${slug}/coin-toss`)
    const result = await toss(page, question)
    const dialog = await openShare(page)
    await expect(dialog.getByRole('radio')).toHaveCount(1)
    await expect(dialog.getByRole('radio')).toBeChecked()
    await shot(page, 's3-1-dialog')
    await dialog.getByTestId('coin-share-submit').dblclick()
    await expect(page.getByText('チャットに共有しました').first()).toBeVisible()
    await expectShared(page)
    await expect(page.getByRole('link', { name: 'チャットで見る' }))
      .toHaveAttribute('href', `/teams/${slug}/chat?channel=${channels[0]!.id}`)
    await shot(page, 's3-1-shared')

    await page.getByRole('button', { name: '履歴', exact: true }).click()
    const history = page.getByRole('dialog', { name: 'コイントス履歴' })
    const item = history.locator('div.rounded-lg').filter({ hasText: question })
    await expect(item.getByTestId('coin-history-shared')).toHaveText('共有済み')
    await shot(page, 's3-1-history')

    await expectOneMessage(page, channels[0]!.id, question, result.result, myName)
    await shot(page, 's3-1-chat')
  })

  test('S3-2 参加チャンネルが2件以上なら選んで送信し、選んだ方にだけ投稿される', async ({ browser }) => {
    const page = await sessionOf(browser, 'admin')
    const [first] = await teamChannels(page)
    const channelName = `${RUN}共有先`
    const created = await apiOk<{ id: number }>(page, 'POST', '/chat/channels', {
      channelType: 'TEAM_PUBLIC', teamId: TEAM_ID, name: channelName,
    })
    extraChannelId = created.id
    const me = await apiOk<{ id: number }>(page, 'GET', '/users/me')
    const myName = (await teamMembers(page)).find((m) => m.userId === me.id)!.displayName
    const question = `${RUN} 2件から選ぶ`

    await open(page, `/teams/${slug}/coin-toss`)
    const result = await toss(page, question)
    const dialog = await openShare(page)
    await expect(dialog.getByRole('radio')).toHaveCount(2)
    for (const radio of await dialog.getByRole('radio').all()) await expect(radio).not.toBeChecked()
    await expect(dialog.getByTestId('coin-share-submit')).toBeDisabled()
    await shot(page, 's3-2-unselected')
    await dialog.getByRole('radio', { name: channelName }).check()
    await dialog.getByTestId('coin-share-submit').click()
    await expect(page.getByText('チャットに共有しました').first()).toBeVisible()
    await expectShared(page)

    await expectOneMessage(page, created.id, question, result.result, myName)
    await shot(page, 's3-2-chat')
    const others = sql(`SELECT COUNT(*) FROM chat_messages WHERE channel_id=${first!.id} AND body LIKE '%${question}%';`)
    expect(Number(others), '選ばなかったチャンネルには投稿されない').toBe(0)
  })

  test('S3-3 参加チャンネルが0件なら案内とチャットへのリンクが出る', async ({ browser }) => {
    const page = await sessionOf(browser, 'member')
    expect(await teamChannels(page), '前提: 一般メンバーは参加チャンネル0件').toEqual([])
    await open(page, `/teams/${slug}/coin-toss`)
    await toss(page, `${RUN} 0件`)
    const dialog = await openShare(page)
    await expect(dialog.getByTestId('coin-share-empty')).toContainText('共有できるチームのチャンネルがありません')
    await expect(dialog.getByTestId('coin-share-submit')).toBeDisabled()
    await shot(page, 's3-3-empty')
    await dialog.getByRole('link', { name: 'チームのチャットを開く' }).click()
    await expect(page).toHaveURL(new RegExp(`/teams/${slug}/chat$`))
    await shot(page, 's3-3-chat')
  })

  // ── 4. 二重共有 ─────────────────

  test('S4 別の要求で共有済みになった結果を送ると 409 になり、共有済みに変わる', async ({ browser }) => {
    // 投げた結果は投げた画面だけが持ち、履歴にも共有ボタンが無いため、2つ目のタブでは同じ結果を開けない。
    // 画面で共有ダイアログを開いた後、競合する側（もう一方のタブ相当）を API で先に通してから、画面で送信する。
    const page = await sessionOf(browser, 'admin')
    const [channel] = await teamChannels(page)
    const question = `${RUN} 二重共有`
    await open(page, `/teams/${slug}/coin-toss`)
    const result = await toss(page, question)
    const dialog = await openShare(page)
    await dialog.getByRole('radio', { name: channel!.meta.name! }).check()
    await apiOk(page, 'POST', `/teams/${slug}/coin-toss/${result.id}/share`, { channelId: channel!.id })

    const [res] = await Promise.all([
      page.waitForResponse((r) => r.request().method() === 'POST' && r.url().endsWith(`/coin-toss/${result.id}/share`)),
      dialog.getByTestId('coin-share-submit').click(),
    ])
    expect(res.status()).toBe(409)
    expect(((await res.json()) as { error: { code: string } }).error.code).toBe('FAMILY_009')
    await expect(page.getByText('この結果は既に共有されています').first()).toBeVisible()
    await expectShared(page)
    await shot(page, 's4-already')
    await open(page, `/teams/${slug}/chat?channel=${channel!.id}`)
    await expect(page.getByTestId('chat-message').filter({ hasText: question })).toHaveCount(1)
  })

  // ── 5. 記念日 ─────────────────

  test('S5 近日には今日から30日後まで（年またぎを含む）が近い順に出る', async ({ browser }) => {
    const page = await sessionOf(browser, 'admin')
    const today = todayJst()
    const year = Number(today.slice(0, 4))
    const rows = [
      // 登録順はわざと日付順にしない
      { name: `${RUN}30日後`, date: pastYear(addDays(today, 30)), repeat: true, days: 30 as number | null },
      { name: `${RUN}今日`, date: pastYear(today), repeat: true, days: 0 },
      { name: `${RUN}31日後`, date: pastYear(addDays(today, 31)), repeat: true, days: null },
      { name: `${RUN}過去の単発`, date: addDays(today, -1), repeat: false, days: null },
    ]
    // 年またぎの行は「次の 1/3 が来年で、かつ30日以内」の時期（12/4〜12/31）にだけ足す。それ以外の時期は成り立たない。
    const nextJan3 = `${year + 1}-01-03`
    const untilJan3 = (utc(nextJan3) - utc(today)) / DAY_MS
    if (untilJan3 <= 30) rows.unshift({ name: `${RUN}年またぎ`, date: `${year - 4}-01-03`, repeat: true, days: untilJan3 })
    else test.info().annotations.push({ type: '未確認', description: `年またぎの行は ${today} では作れないため省略` })

    await open(page, `/teams/${slug}/anniversaries`)
    for (const row of rows) await addAnniversary(page, row.name, row.date, row.repeat)

    await open(page, `/teams/${slug}/anniversaries`)
    for (const row of rows) await expect(page.getByText(row.name, { exact: true }).first()).toBeVisible()
    const section = page.locator('div.mb-6').filter({ has: page.getByRole('heading', { name: '近日の記念日' }) })
    const cards = section.locator('div.rounded-xl').filter({ hasText: RUN })
    const expected = rows.filter((r) => r.days !== null).sort((x, y) => x.days! - y.days!)
    await expect(cards).toHaveCount(expected.length)
    await shot(page, 's5-upcoming')
    for (const [i, row] of expected.entries()) {
      await expect(cards.nth(i)).toContainText(row.name)
      await expect(cards.nth(i).locator('.p-tag')).toHaveText(row.days === 0 ? '今日' : `あと${row.days}日`)
    }
    await expect(section).not.toContainText('あと365日')
    for (const row of rows.filter((r) => r.days === null)) await expect(section).not.toContainText(row.name)
  })

  // ── 6. 無所属・未ログイン ───────────

  // 公開チームでは、無所属の利用者にも画面の枠と空表示が出る（useTeamAccessGate はチーム詳細の可否だけを見る）。
  // 枠が出ること自体は別件として台帳で扱い、ここでは中身が漏れないことと操作できないことを確かめる。
  for (const target of [
    { key: 'duties', api: 'duties' },
    { key: 'coin-toss', api: 'coin-toss/history' },
    { key: 'anniversaries', api: 'anniversaries' },
  ]) {
    test(`S6-1 無所属の利用者が ${target.key} を直打ちしても中身が漏れない`, async ({ browser }) => {
      const admin = await sessionOf(browser, 'admin')
      const mark = `${RUN}非公開の中身`
      if (target.key === 'duties') {
        const [member] = await regularMembers(admin, 1)
        await apiOk(admin, 'POST', `/teams/${slug}/duties`, {
          dutyName: mark, rotationType: 'DAILY', memberOrder: [member!.userId], startDate: todayJst(), icon: '📋', isEnabled: true,
        })
      } else if (target.key === 'anniversaries') {
        await apiOk(admin, 'POST', `/teams/${slug}/anniversaries`, { name: mark, date: pastYear(todayJst()), repeatAnnually: true })
      } else {
        await apiOk(admin, 'POST', `/teams/${slug}/coin-toss`, { mode: 'COIN', question: mark })
      }

      const page = await sessionOf(browser, 'outsider')
      expect((await apiCall(page, 'GET', `/teams/${slug}/${target.api}`)).status, '裏取り: API は拒否する').toBe(403)
      await open(page, `/teams/${slug}/${target.key}`)
      await page.waitForLoadState('networkidle')

      if (target.key === 'coin-toss') {
        const [res] = await Promise.all([
          page.waitForResponse((r) => r.request().method() === 'POST' && /\/coin-toss$/.test(new URL(r.url()).pathname)),
          page.getByRole('button', { name: 'トス！', exact: true }).click(),
        ])
        expect(res.status()).toBe(403)
        await expect(page.getByText('コイントスに失敗しました').first()).toBeVisible()
        await expect(page.getByTestId('coin-share-open')).toHaveCount(0)
        const [history] = await Promise.all([
          page.waitForResponse((r) => r.request().method() === 'GET' && /\/coin-toss\/history$/.test(new URL(r.url()).pathname)),
          page.getByRole('button', { name: '履歴', exact: true }).click(),
        ])
        expect(history.status()).toBe(403)
      } else {
        await expect(page.getByRole('button', { name: /当番を追加|記念日を追加/ })).toHaveCount(0)
        await expect(page.locator('button:has(.pi-pencil), button:has(.pi-trash)')).toHaveCount(0)
      }
      await expect(page.getByText(mark)).toHaveCount(0)
      await shot(page, `s6-1-outsider-${target.key}`)
    })

    test(`S6-2 未ログインで ${target.key} を開くとログイン画面になる`, async ({ browser }) => {
      const context = await browser.newContext({
        baseURL: FE, storageState: { cookies: [], origins: [] }, deviceScaleFactor: 2, locale: 'ja-JP', timezoneId: 'Asia/Tokyo',
      })
      try {
        const page = await context.newPage()
        await page.goto(`/teams/${slug}/${target.key}`, { waitUntil: 'domcontentloaded' })
        await expect(page).toHaveURL(/\/login\?redirect=/, { timeout: 60_000 })
        await expect(page.locator('input#email')).toBeVisible()
        await shot(page, `s6-2-anonymous-${target.key}`)
      } finally {
        await context.close()
      }
    })
  }

  // ── 7. 幅360px ─────────────────

  test('S7-1 幅360pxの担当選択ダイアログは横にはみ出さず、保存できる', async ({ browser }) => {
    const page = await sessionOf(browser, 'admin', NARROW)
    const members = await regularMembers(page, 3)
    const name = `${RUN}狭い画面`
    await open(page, `/teams/${slug}/duties`)
    const dialog = await openDutyCreate(page)
    await dialog.getByTestId('duty-name').fill(name)
    await pickMembers(dialog, members)
    await expectNoHorizontalOverflow(page, dialog)
    await shot(page, 's7-1-duty-dialog')
    const save = dialog.getByTestId('duty-save')
    await save.scrollIntoViewIfNeeded()
    await expect(save).toBeInViewport({ ratio: 1 })
    await save.click()
    await expect(dialog).toBeHidden()
    expect(await dutyNamed(page, name)).toBeDefined()
  })

  test('S7-2 幅360pxの共有ダイアログは横にはみ出さず、送信できる', async ({ browser }) => {
    const page = await sessionOf(browser, 'admin', NARROW)
    await open(page, `/teams/${slug}/coin-toss`)
    await toss(page, `${RUN} 狭い画面`)
    const dialog = await openShare(page)
    await dialog.getByRole('radio').first().check()
    await expectNoHorizontalOverflow(page, dialog)
    await shot(page, 's7-2-share-dialog')
    const submit = dialog.getByTestId('coin-share-submit')
    await expect(submit).toBeInViewport({ ratio: 1 })
    await submit.click()
    await expectShared(page)
  })

  test('S7-3 幅360pxで区切りの無い長い質問があっても、結果と履歴は横にはみ出さない', async ({ browser }) => {
    const page = await sessionOf(browser, 'admin', NARROW)
    const question = `${RUN}${'abcdefghij'.repeat(10)}`
    await open(page, `/teams/${slug}/coin-toss`)
    const result = await toss(page, question)
    const shownQuestion = (await page.getByText(question, { exact: true }).boundingBox())!
    expect(shownQuestion.x, '結果の質問の左端').toBeGreaterThanOrEqual(0)
    expect(shownQuestion.x + shownQuestion.width, '結果の質問の右端').toBeLessThanOrEqual(NARROW.width)
    await shot(page, 's7-3-result')

    const [channel] = await teamChannels(page)
    await apiOk(page, 'POST', `/teams/${slug}/coin-toss/${result.id}/share`, { channelId: channel!.id })
    await page.getByRole('button', { name: '履歴', exact: true }).click()
    const history = page.getByRole('dialog', { name: 'コイントス履歴' })
    const shared = history.locator('div.rounded-lg').filter({ hasText: question }).getByTestId('coin-history-shared')
    await expect(shared).toHaveText('共有済み')
    await shot(page, 's7-3-history')
    await expectNoHorizontalOverflow(page, history)
    const dialogBox = (await history.boundingBox())!
    const sharedBox = (await shared.boundingBox())!
    expect(sharedBox.x, '「共有済み」の左端').toBeGreaterThanOrEqual(dialogBox.x)
    expect(sharedBox.x + sharedBox.width, '「共有済み」の右端').toBeLessThanOrEqual(dialogBox.x + dialogBox.width)
  })
})
