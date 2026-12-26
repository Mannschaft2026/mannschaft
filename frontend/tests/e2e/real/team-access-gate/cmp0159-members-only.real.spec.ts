import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { expect, test, type Browser, type BrowserContext, type Page, type Request, type Response } from '@playwright/test'
import { loginViaApi } from '../../fixtures/auth'
import { waitForHydration } from '../../helpers/wait'

/**
 * CMP-261124-0159 実機 E2E（マスターへの引き渡し前の最終確認）。
 * チームの公開範囲を「メンバー限定」（MEMBERS_AND_ABOVE）にすると、それが中身の閲覧上限になることを、
 * 実 BE・実 FE・実ブラウザで、ロールごとの実ログインセッションから画面操作で確かめる（モックなし・page.route なし）。
 *
 * API を使うのはログイン・前提データ（チーム・在籍・中身の作成、seed）・後始末だけ。対象の操作（公開範囲の変更・
 * 画面の閲覧・URL 直打ち・通知からの遷移・チャットの送受信）はすべて画面で行う。
 *
 * 前提データ（F00 §20.9「実機 E2E の前提データ」）:
 *   - ログインアカウントは backend/scripts/seed-cmp0159-e2e.js users で作る（実行 ID ごと。後始末で消す）
 *   - チーム 3 つ（公開→非公開化する PUB・最初から非公開の PRIV・他テナントの OTHER）を各管理者が API で作り、register-team で記録する
 *   - PUB のサポーターは正規フロー（管理者が画面で招待を発行し、サポーターが画面で承諾）で作る
 *   - PRIV には是正前データを模したフィクスチャ（在籍サポーター・GUEST）と、在籍を失ってロールだけ残った元管理者を seed で入れる
 *   - 後始末は afterAll で、作った中身を API で消したあと backend/scripts/cleanup-cmp0159-e2e.js で記録した行だけを消す
 *
 * 実行: npx playwright test --config=playwright-cmp261124-0159.config.ts（BE 8081 / FE 3001）。SYSTEM_ADMIN の視点は
 * CMP0159_SYSADMIN_EMAIL / CMP0159_SYSADMIN_PASSWORD（チームのロール割当の無いシステム管理者）で指定する。未指定ならその視点のテストは赤になる。
 * seed の DB 接続は E2E_DB_*（既定 127.0.0.1:3306 mannschaft）。mysql2 が backend/scripts/node_modules に無い環境では NODE_PATH で渡す。
 */
test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })

const API = process.env.API_BASE_URL ?? 'http://localhost:8081'
const PASSWORD = process.env.E2E_PASSWORD ?? 'TestPass2026!'
const REPO = path.resolve(process.cwd(), '..')
const pad = (n: number) => String(n).padStart(2, '0')
const d = new Date()
// 実行 ID は実行ごとに一意（分単位の時刻に乱数 4 文字を足す）。後始末はこの実行 ID の記録ファイルにある行だけを消す
const RUN = process.env.CMP0159_RUN_ID
  ?? String(d.getFullYear()).slice(2) + pad(d.getMonth() + 1) + pad(d.getDate()) + pad(d.getHours()) + pad(d.getMinutes())
  + Math.random().toString(36).slice(2, 6).padEnd(4, '0')
/** seed-cmp0159-e2e.js が書く記録ファイル（既定の場所）。この実行で新しく作られたものだけを後始末の対象にする。 */
const RECORD = path.join(os.homedir(), '.mannschaft-e2e', 'cmp0159-' + RUN + '.json')
/** この実行の seed が記録ファイルを作り、users が成功したか（false のまま afterAll に来たら何も消さない）。 */
let seedOwned = false
type TeamKey = 'pub' | 'priv' | 'other'
const SLUG: Record<TeamKey, string> = { pub: 'e2e-0159-' + RUN + '-pub', priv: 'e2e-0159-' + RUN + '-priv', other: 'e2e-0159-' + RUN + '-other' }
const MARK = 'CMP0159-' + RUN
const ROLES = ['admin', 'member', 'deputy', 'supporter', 'guest', 'outsider', 'otheradmin', 'staleadmin'] as const
type Role = typeof ROLES[number]
const emailOf = (role: Role) => 'e2e-0159-' + role + '-' + RUN + '@test.mannschaft.local'

function runScript(script: string, args: string[]): string {
  return execFileSync(process.execPath, [path.join(REPO, 'backend', 'scripts', script), ...args], { cwd: REPO, encoding: 'utf8', env: process.env })
}
const seed = (...args: string[]) => runScript('seed-cmp0159-e2e.js', [...args, '--run-id', RUN])

interface Actor { role: string, ctx: BrowserContext, page: Page, id: number }
const actors = new Map<string, Actor>()
function actor(role: string): Actor {
  const a = actors.get(role)
  if (!a) throw new Error('未ログイン: ' + role)
  return a
}

/** 1 ロール = 1 ログイン = 1 コンテキスト（ファイル全体で使い回し、トークンの回転を他と混ぜない）。 */
async function login(browser: Browser, role: string, email: string, password: string): Promise<Actor> {
  const ctx = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  const page = await newPage(ctx)
  await loginViaApi(page, { email, password }, { apiBaseUrl: API })
  const me = (await (await page.request.get(API + '/api/v1/users/me')).json()) as { data: { id: number } }
  const a = { role, ctx, page, id: me.data.id }
  actors.set(role, a)
  return a
}

/** 前提・後始末の API 呼び出し（対象の操作には使わない）。失敗はその場で赤にする。 */
async function api<T = unknown>(a: Actor, method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE', p: string, data?: unknown): Promise<T> {
  const res = await a.page.request.fetch(API + '/api/v1' + p, { method, data })
  if (!res.ok()) throw new Error('前提の API 失敗 ' + a.role + ' ' + method + ' ' + p + ': ' + res.status() + ' ' + (await res.text()))
  const text = await res.text()
  return (text ? JSON.parse(text) : {}) as T
}

const world = {
  teamId: {} as Record<TeamKey, number>,
  privThreadTitle: MARK + ' 非公開チームの掲示板',
  privScheduleTitle: MARK + ' 非公開チームの予定',
  pubThreadTitle: MARK + ' 公開チームの掲示板',
  blogTitle: MARK + ' 非公開チームのブログ下書き',
  previewToken: '',
  pubChannelId: 0,
  created: [] as { role: string, path: string }[],
  /** 非公開化の前にサポーターが開いておくページ（AC-0159-98・36・37）。 */
  supporterStaleTeamPage: null as Page | null,
  supporterStaleNotifPage: null as Page | null,
  supporterChatPage: null as Page | null,
  memberChatPage: null as Page | null,
  chatSetupError: '',
  /** WebSocket の受信フレーム（非公開化の前から記録）。 */
  supFrames: [] as WsFrame[],
  memFrames: [] as WsFrame[],
  /** 公開範囲の変更の PATCH が 200 で返った時刻（コミット確定）。 */
  privatizedAt: 0,
  /** 非公開化の前にサポーターへ届いていた、公開チームの中身の通知（応答から title・actionUrl で特定）。 */
  oldNotifs: [] as Notif[],
  memoText: '',
  pubScheduleId: 0,
  spinnerDefects: [] as string[],
  notifSetupError: '',
  pubScheduleTitle: MARK + ' 公開チームの予定',
}

async function createTeam(a: Actor, key: TeamKey, visibility: string) {
  const res = await api<{ data: { id: string, numericId?: number } }>(a, 'POST', '/teams', { name: MARK + ' ' + key, slug: SLUG[key], visibility })
  // 応答の id は公開 ID（slug）。数値 ID は numericId（チャット・ブログ・活動統計の API は数値 ID を受け取る）
  expect(typeof res.data.numericId, 'チームの数値 ID（numericId）').toBe('number')
  world.teamId[key] = res.data.numericId!
  seed('register-team', '--slug', SLUG[key])
}

async function joinAsMember(teamKey: 'pub' | 'priv', roles: Role[]) {
  const res = await api<{ data: { token: string } }>(actor('admin'), 'POST', '/teams/' + SLUG[teamKey] + '/invite-tokens', { roleId: 4, expiresIn: '1d', maxUses: null })
  for (const r of roles) await api(actor(r), 'POST', '/invite/' + res.data.token + '/join', {})
}

async function open(page: Page, url: string) {
  await page.goto(url, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
}

/**
 * 管理者の画面に新しいメンバーの権限設定を促すダイアログ（MemberPermissionSetupDialog）が非同期に被さることがあるので、
 * 出たら「あとで」で閉じる（本題の操作とは無関係。Playwright の addLocatorHandler で、操作の前に毎回確かめる）。
 */
async function newPage(ctx: BrowserContext): Promise<Page> {
  const page = await ctx.newPage()
  page.setDefaultTimeout(20_000)
  page.setDefaultNavigationTimeout(60_000)
  await page.addLocatorHandler(page.getByTestId('member-permission-setup'), async () => {
    await page.getByTestId('member-permission-setup-later').click()
  })
  return page
}

/** 画面が「見つかりません」（ScopeNotFound）になり、本文が 1 件も出ず、クラッシュも無限スピナーも無いこと。 */
async function expectScopeNotFound(page: Page, url: string | null, mustNotContain: string[] = []) {
  const errors: string[] = []
  const onError = (e: Error) => errors.push(String(e))
  page.on('pageerror', onError)
  if (url) await open(page, url)
  const nf = page.getByTestId('scope-not-found')
  // 範囲外機能（ファイル共有など）は、閉鎖キーが閉じている間は先に共通の「現在この機能は提供していません」になる（誰が開いても同じ画面で、
  // チームの存否も中身も出ない）。閉鎖中はこれも「中身に入れない」画面として受け入れ、どちらだったかを記録する
  const closed = page.getByRole('heading', { name: '現在この機能は提供していません' })
  await expect(nf.or(closed), (url ?? page.url()) + ' が「見つかりません」（閉鎖中の範囲外機能は「提供していません」）').toBeVisible({ timeout: 30_000 })
  if (await closed.isVisible()) {
    expect(closureOpened || originalClosure === true, (url ?? page.url()) + ': 閉鎖キーが開いているのに「提供していません」').toBe(false)
    console.log('[cmp0159] 閉鎖中の範囲外機能: ' + (url ?? page.url()))
  }
  else {
    await expect(nf).toContainText('見つかりません')
  }
  // 無限スピナー: 60 秒待っても消えないスピナーは欠陥として記録する（serial のため、その場で止めず最後のテストで赤にする）
  const spinner = page.locator('.pi-spin, .p-progressspinner')
  try {
    await expect(spinner).toHaveCount(0, { timeout: 60_000 })
  }
  catch {
    const where = await spinner.first().evaluate((el) => {
      const path: string[] = []
      let n: Element | null = el
      for (let i = 0; n && i < 10; i++, n = n.parentElement) {
        const tid = n.getAttribute('data-testid')
        path.push(n.tagName.toLowerCase() + (tid ? '[data-testid=' + tid + ']' : '') + (n.className && typeof n.className === 'string' ? '.' + n.className.split(' ').slice(0, 3).join('.') : ''))
      }
      return path.join(' < ')
    })
    const defect = (url ?? page.url()) + ' : 「見つかりません」の下に 60 秒以上スピナーが残る（' + where + '）'
    console.log('[cmp0159] スピナー: ' + defect)
    world.spinnerDefects.push(defect)
  }
  for (const s of mustNotContain) await expect(page.getByText(s), '本文が出ていない: ' + s).toHaveCount(0)
  page.off('pageerror', onError)
  expect(errors, (url ?? page.url()) + ' がクラッシュしていない').toEqual([])
}

interface WsFrame { at: number, dir: 'in' | 'out', payload: string }
interface Notif { id: number, title: string, actionUrl: string }

/** ページの WebSocket の受信フレームを記録する（接続より前に呼ぶ）。 */
function recordFrames(page: Page, frames: WsFrame[]) {
  page.on('websocket', (ws) => {
    const text = (p: string | Buffer) => typeof p === 'string' ? p : p.toString('utf8')
    ws.on('framereceived', f => frames.push({ at: Date.now(), dir: 'in', payload: text(f.payload) }))
    ws.on('framesent', f => frames.push({ at: Date.now(), dir: 'out', payload: text(f.payload) }))
  })
}

/** STOMP の MESSAGE フレームのうち、宛先がちょうど dest のもの（SockJS の JSON 包みでも \\n で区切られる）。 */
function messageFramesTo(frames: WsFrame[], dest: string): WsFrame[] {
  const re = new RegExp('destination:' + dest.replace(/[/]/g, '\\/') + '(\\\\n|\\n)')
  return frames.filter(f => f.dir === 'in' && f.payload.includes('MESSAGE') && re.test(f.payload))
}

/** ページが dest を SUBSCRIBE し終えるまで待つ（購読の前に送ると、受信の有無を判定できない）。 */
async function waitSubscribed(frames: WsFrame[], dest: string, who: string) {
  const re = new RegExp('destination:' + dest.replace(/[/]/g, '\\/') + '(\\\\n|\\n)')
  await expect.poll(() => frames.some(f => f.dir === 'out' && f.payload.includes('SUBSCRIBE') && re.test(f.payload)), { message: who + ' が ' + dest + ' を購読した', timeout: 30_000 }).toBe(true)
}

/** 通知一覧の応答から通知を取り出す（data が配列・ページのどちらでも）。 */
function notifsOf(json: unknown): Notif[] {
  const data = (json as { data?: unknown }).data
  const arr = Array.isArray(data) ? data : ((data as { content?: unknown[], items?: unknown[] } | undefined)?.content ?? (data as { items?: unknown[] } | undefined)?.items ?? [])
  return (arr as Record<string, unknown>[]).map(n => ({ id: Number(n.id), title: String(n.title ?? ''), actionUrl: String(n.actionUrl ?? '') }))
}

/** 通知の actionUrl の種類ごとの本文 API（この API が呼ばれたら中身に入ろうとした）。 */
function bodyApiOf(actionUrl: string): RegExp {
  if (/\/schedule/.test(actionUrl)) return /\/api\/v1\/(teams\/[^/]+\/)?schedules/
  if (/\/bulletin/.test(actionUrl)) return /\/api\/v1\/(teams\/[^/]+\/)?bulletin/
  return /\/api\/v1\/teams\/[^/]+\/(?!me\/permissions$)[^?]+/
}

/**
 * チームの外の URL（例: 出欠依頼の通知の /schedules/{id}）も含めて、中身に入れないこと。チーム配下なら共通の「見つかりません」、
 * それ以外の画面でも拒否・不在の表示になり、本文（タイトル）が出ず、クラッシュしない。
 */
async function expectDenied(page: Page, url: string | null, mustNotContain: string[]) {
  if ((url ?? new URL(page.url()).pathname).startsWith('/teams/')) return expectScopeNotFound(page, url, mustNotContain)
  const errors: string[] = []
  const onError = (e: Error) => errors.push(String(e))
  page.on('pageerror', onError)
  if (url) await open(page, url)
  await expect(page.getByTestId('scope-not-found').or(page.getByText(/見つかりません|表示できません|権限がありません|アクセスできません/).first()),
    (url ?? page.url()) + ' が拒否・不在の表示').toBeVisible({ timeout: 30_000 })
  for (const s of mustNotContain) await expect(page.getByText(s), '本文が出ていない: ' + s).toHaveCount(0)
  page.off('pageerror', onError)
  expect(errors, (url ?? page.url()) + ' がクラッシュしていない').toEqual([])
}

function recordRequests(page: Page) {
  const reqs: Request[] = []
  const on = (r: Request) => { if (r.url().includes('/api/v1/')) reqs.push(r) }
  page.on('request', on)
  return { reqs, stop: () => page.off('request', on) }
}

/** PrimeVue の Select（testid）を開いて選択肢を選ぶ。権限設定ダイアログの割り込みで選択肢が閉じた場合はやり直す。 */
async function chooseOption(page: Page, testId: string, name: string) {
  await expect(async () => {
    if (!(await page.getByRole('option', { name }).isVisible())) await page.getByTestId(testId).click()
    await page.getByRole('option', { name }).click({ timeout: 3000 })
    await expect(page.getByTestId(testId)).toContainText(name, { timeout: 2000 })
  }).toPass({ timeout: 30_000 })
}

/** PrimeVue の Select を開き、表示された選択肢の文言を返す（閉じてから返す）。 */
async function selectOptions(page: Page, testId: string): Promise<string[]> {
  let labels: string[] = []
  await expect(async () => {
    if (!(await page.getByRole('option').first().isVisible())) await page.getByTestId(testId).click()
    await expect(page.getByRole('option').first()).toBeVisible({ timeout: 3000 })
    labels = (await page.getByRole('option').allInnerTexts()).map(s => s.trim())
  }).toPass({ timeout: 30_000 })
  await page.keyboard.press('Escape')
  return labels
}

const CLOSURE_KEY = 'FEATURE_EXTENDED_SCOPE_ENABLED'
/** 範囲外機能（サポーター）の閉鎖キーの元の値。サポーターの正規フロー（招待の発行・承諾）は閉鎖中は FEATURE_GATE_001 で拒否されるため、
 * この spec の間だけ開け、afterAll で元に戻す（cmp-261201-2347-route-closure と同じく管理 API で切り替える。前提の操作）。 */
let originalClosure: boolean | null = null
/** この spec が閉鎖キーを開けたままか（開けておくのはサポーターの招待の発行・承諾の間だけ）。 */
let closureOpened = false

/**
 * 閉鎖キーを切り替える。毎回新しいコンテキストで SYSTEM_ADMIN として認証し直し（長い実行の途中でトークンが切れていても戻せるように）、
 * 切り替えたあと一覧を読み直して値が変わったことを確かめる。失敗はその場で例外（試験を赤にする）。
 */
async function setClosure(browser: Browser, enabled: boolean) {
  const ctx = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  try {
    const login = await ctx.request.post(API + '/api/v1/auth/login', {
      data: { email: process.env.CMP0159_SYSADMIN_EMAIL, password: process.env.CMP0159_SYSADMIN_PASSWORD },
    })
    expect(login.status(), '閉鎖キーの切り替え: SYSTEM_ADMIN の再認証').toBe(200)
    const put = await ctx.request.put(API + '/api/v1/system-admin/feature-flags/' + CLOSURE_KEY, { data: { isEnabled: enabled } })
    expect(put.status(), '閉鎖キーを ' + enabled + ' にする').toBe(200)
    const list = (await (await ctx.request.get(API + '/api/v1/system-admin/feature-flags')).json()) as { data: { flagKey: string, isEnabled: boolean }[] }
    expect(list.data.find(f => f.flagKey === CLOSURE_KEY)?.isEnabled, '閉鎖キーが ' + enabled + ' になったことを読み直して確かめる').toBe(enabled)
  }
  finally {
    await ctx.close()
  }
}

async function closureFlag(a: Actor): Promise<boolean> {
  const res = await api<{ data: { flagKey: string, isEnabled: boolean }[] }>(a, 'GET', '/system-admin/feature-flags')
  const flag = res.data.find(f => f.flagKey === CLOSURE_KEY)
  expect(flag, CLOSURE_KEY + ' の行が DB にある').toBeDefined()
  return flag!.isEnabled
}

test.beforeAll(async ({ browser }) => {
  test.setTimeout(300_000)
  const sysEmail = process.env.CMP0159_SYSADMIN_EMAIL
  const sysPassword = process.env.CMP0159_SYSADMIN_PASSWORD
  if (!sysEmail || !sysPassword) throw new Error('前提が足りない: CMP0159_SYSADMIN_EMAIL / CMP0159_SYSADMIN_PASSWORD（ロール割当の無い SYSTEM_ADMIN）')
  const sys = await login(browser, 'sysadmin', sysEmail, sysPassword)
  originalClosure = await closureFlag(sys)
  if (fs.existsSync(RECORD)) throw new Error('実行 ID ' + RUN + ' の記録ファイルが既にある（別の実行のもの。後始末の対象を取り違えないよう中断する）: ' + RECORD)
  seed('users')
  const record = JSON.parse(fs.readFileSync(RECORD, 'utf8')) as { runId: string, users: Record<string, number> }
  expect(record.runId, '記録ファイルはこの実行のもの').toBe(RUN)
  seedOwned = true
  for (const r of ROLES) await login(browser, r, emailOf(r), PASSWORD)
  await createTeam(actor('admin'), 'pub', 'SUPPORTERS_AND_ABOVE')
  await createTeam(actor('admin'), 'priv', 'MEMBERS_AND_ABOVE')
  await createTeam(actor('otheradmin'), 'other', 'PUBLIC')
  await joinAsMember('pub', ['member', 'deputy'])
  await joinAsMember('priv', ['member', 'deputy'])
  for (const k of ['pub', 'priv'] as const) {
    await api(actor('admin'), 'PATCH', '/teams/' + SLUG[k] + '/members/' + actor('deputy').id + '/role', { roleId: 3 })
  }
  // 非公開チームの中身（権限ありには見え、権限なしには 1 件も出ないことを確かめる対象）
  const t = await api<{ data: { id: number } }>(actor('admin'), 'POST', '/teams/' + SLUG.priv + '/bulletin/threads', { title: world.privThreadTitle, body: MARK + ' 本文' })
  world.created.push({ role: 'admin', path: '/teams/' + SLUG.priv + '/bulletin/threads/' + t.data.id })
  const startAt = new Date(Date.now() + 3 * 86400_000)
  const s = await api<{ data: { id: number } }>(actor('admin'), 'POST', '/teams/' + SLUG.priv + '/schedules', {
    title: world.privScheduleTitle, startAt: startAt.toISOString(), endAt: new Date(startAt.getTime() + 3600_000).toISOString(),
    allDay: false, eventType: 'PRACTICE', attendanceRequired: false,
  })
  world.created.push({ role: 'admin', path: '/teams/' + SLUG.priv + '/schedules/' + s.data.id })
  const b = await api<{ data: { id: number } }>(actor('admin'), 'POST', '/blog/posts', { teamId: String(world.teamId.priv), title: world.blogTitle, body: MARK + ' ブログ本文' })
  world.created.push({ role: 'admin', path: '/blog/posts/' + b.data.id })
  const pt = await api<{ data: Record<string, unknown> }>(actor('admin'), 'POST', '/blog/posts/' + b.data.id + '/preview-token')
  world.previewToken = String(pt.data.token ?? pt.data.previewToken ?? '')
  expect(world.previewToken, 'プレビュートークンを発行できた').not.toBe('')
  // 別の在籍者（MEMBER）が作り、非公開チームへ投稿した識別できる行動メモ（WORK）。元管理者に見えないことを確かめる対象
  world.memoText = MARK + ' 行動メモ（非公開チームへの投稿）'
  const memo = await api<{ data: { id: number } }>(actor('member'), 'POST', '/action-memos', { content: world.memoText, category: 'WORK' })
  await api(actor('member'), 'POST', '/action-memos/' + memo.data.id + '/publish-to-team', { team_id: world.teamId.priv })
  // 是正前データを模したフィクスチャ（在籍サポーター・GUEST）と、在籍を失ってロールだけ残った元管理者
  seed('fixture', '--slug', SLUG.priv)
  seed('stale-admin', '--slug', SLUG.priv)
})

test.afterAll(async ({ browser }) => {
  test.setTimeout(180_000)
  const errors: string[] = []
  // 安全網: 招待のテストの途中で落ちて閉鎖キーが開いたままなら、認証し直して閉じ、閉じたことを確かめる
  if (closureOpened) {
    await setClosure(browser, false).then(() => { closureOpened = false }).catch(e => errors.push('閉鎖キーを戻せなかった: ' + String(e)))
  }
  if (!seedOwned) {
    // この実行の seed が記録を作れなかった（または既存の記録と衝突した）ので、何も消さない
    for (const a of actors.values()) await a.ctx.close()
    expect(errors, '閉鎖キーの復元').toEqual([])
    return
  }
  if (process.env.CMP0159_KEEP_DATA === '1') {
    // ac-0159-88.real.spec.ts（FE 画面台帳の全画面）を同じ前提データで続けて流すときだけ残す。流し終えたら必ず
    // node backend/scripts/cleanup-cmp0159-e2e.js --run-id <実行ID> で後始末する（作った中身はチームの論理削除で見えなくなる）
    console.log('[cmp0159] 前提データを残した: run-id=' + RUN + ' AC88_PRIVATE_TEAM_SLUG=' + SLUG.priv)
    for (const a of actors.values()) await a.ctx.close()
    expect(errors, '閉鎖キーの復元').toEqual([])
    return
  }
  for (const c of [...world.created].reverse()) {
    const a = actors.get(c.role)
    if (a) await api(a, 'DELETE', c.path).catch(e => errors.push(String(e)))
  }
  for (const a of actors.values()) await a.ctx.close()
  console.log('[cmp0159] 後始末: ' + runScript('cleanup-cmp0159-e2e.js', ['--run-id', RUN]))
  expect(errors, '作った中身の後始末').toEqual([])
})

test('前提: SUPPORTER 招待を管理者が画面で発行し、サポーターが画面で承諾して公開チームに加わる（F00 §20.9 (a)）', async ({ browser }) => {
  // サポーターの正規フロー（招待の発行・承諾）と、サポーターへの WebSocket 配信は、範囲外機能の閉鎖中は拒否・停止される。
  // そのため、ここで閉鎖キーを開け、AC-0159-37（非公開化の確定後の受信を観測し終えたとき）で閉じる。開けておくのは
  // 招待〜非公開化〜AC-0159-37 の連続した数分だけで、他の観測（AC-0159-60 の表示権限など）は閉じてから行う。
  // 途中で落ちたら afterAll が認証し直して閉じる
  if (originalClosure === false) {
    closureOpened = true
    await setClosure(browser, true)
  }
  await issueAndAcceptSupporterInvite()
})

async function issueAndAcceptSupporterInvite() {
  const admin = actor('admin').page
  await open(admin, '/teams/' + SLUG.pub + '/invites')
  await admin.getByTestId('invite-token-header').getByRole('button', { name: '新規作成' }).click()
  const dialog = admin.getByRole('dialog', { name: '招待リンクを作成' })
  await expect(dialog).toBeVisible()
  await expect(async () => {
    if (!(await admin.getByRole('option', { name: 'サポーター' }).isVisible())) await dialog.getByRole('combobox').first().click()
    await admin.getByRole('option', { name: 'サポーター' }).click({ timeout: 3000 })
    await expect(dialog.getByRole('combobox').first()).toContainText('サポーター', { timeout: 2000 })
  }).toPass({ timeout: 30_000 })
  await dialog.getByRole('button', { name: '作成' }).click()
  const url = (await admin.getByTestId('secret-issued-dialog-url').inputValue().catch(async () => admin.getByTestId('secret-issued-dialog-url').innerText())).trim()
  expect(url).toMatch(/\/invite\/[A-Za-z0-9_-]+$/)
  await admin.getByTestId('secret-issued-dialog-close').click()

  const sup = actor('supporter').page
  await open(sup, new URL(url).pathname)
  await sup.getByTestId('invite-join-button').click()
  // 参加後は招待先のチームへ着地する（CMP-261010-1128 AC-1128-37）
  await expect(sup).toHaveURL(new RegExp('/teams/' + SLUG.pub + '(\\?|$)'))
  // 加入直後はチームの中身が見える（非公開化の前の正の対照）
  await open(sup, '/teams/' + SLUG.pub)
  await expect(sup.getByTestId('scope-not-found')).toHaveCount(0)
}

test('AC-0159-60: 公開範囲の編集は ADMIN・DEPUTY_ADMIN にだけ出て、MEMBER・サポーター・ロール割当の無い SYSTEM_ADMIN には出ない', async () => {
  for (const r of ['admin', 'deputy'] as const) {
    const p = actor(r).page
    await open(p, '/teams/' + SLUG.pub + '/info')
    await expect(p.getByTestId('team-visibility-current'), r + ' に現在の公開範囲').toBeVisible()
    await expect(p.getByTestId('team-visibility-section'), r + ' には編集が出る').toBeVisible()
  }
  for (const r of ['member', 'supporter'] as const) {
    const p = actor(r).page
    await open(p, '/teams/' + SLUG.pub + '/info')
    await expect(p.getByTestId('team-visibility-current'), r + ' にも現在の公開範囲は見える').toBeVisible()
    await expect(p.getByTestId('team-visibility-section'), r + ' には編集が出ない').toHaveCount(0)
  }
  const sys = actor('sysadmin')
  await open(sys.page, '/teams/' + SLUG.pub + '/info')
  await expect(sys.page.getByTestId('team-visibility-section'), 'ロール割当の無い SYSTEM_ADMIN には編集が出ない').toHaveCount(0)
})

test('前提: 非公開化の前に、サポーターがチーム・通知・チャットのタブを開いておく（AC-0159-98・36・37 の準備）', async () => {
  const admin = actor('admin')
  const t = await api<{ data: { id: number } }>(admin, 'POST', '/teams/' + SLUG.pub + '/bulletin/threads', { title: world.pubThreadTitle, body: MARK + ' 公開本文' })
  world.created.push({ role: 'admin', path: '/teams/' + SLUG.pub + '/bulletin/threads/' + t.data.id })
  const ch = await api<{ data: { id: number } }>(admin, 'POST', '/chat/channels', { channelType: 'TEAM_PUBLIC', teamId: world.teamId.pub, name: MARK + ' ch', memberUserIds: [actor('member').id, actor('supporter').id] })
  world.pubChannelId = ch.data.id
  world.created.push({ role: 'admin', path: '/chat/channels/' + ch.data.id })

  const supCtx = actor('supporter').ctx
  const teamTab = await newPage(supCtx)
  await open(teamTab, '/teams/' + SLUG.pub + '/bulletin')
  await expect(teamTab.getByText(world.pubThreadTitle).first()).toBeVisible()
  world.supporterStaleTeamPage = teamTab

  // 掲示板の新規スレッドの通知は非同期の一斉配信で届くので、届くまで通知一覧を開き直す（届いた状態のタブを非公開化の後まで開いたままにする）
  // 予定（出欠あり）も作る（出欠依頼の通知が、チームの在籍者へ一斉配信で届く）
  const startAt = new Date(Date.now() + 5 * 86400_000)
  const sch = await api<{ data: { id: number } }>(admin, 'POST', '/teams/' + SLUG.pub + '/schedules', {
    title: world.pubScheduleTitle, startAt: startAt.toISOString(), endAt: new Date(startAt.getTime() + 3600_000).toISOString(),
    allDay: false, eventType: 'PRACTICE', attendanceRequired: true,
  })
  world.created.push({ role: 'admin', path: '/teams/' + SLUG.pub + '/schedules/' + sch.data.id })
  world.pubScheduleId = sch.data.id
  const notifTab = await newPage(supCtx)
  // 通知はタイトルか actionUrl で特定する（画面の一覧取得の応答を観測する。API を代わりに叩かない）
  let lastSeen: Notif[] = []
  // 出欠依頼の通知は actionUrl が /schedules/{予定 ID}（チームの slug を含まない）なので、作った予定の ID で特定する
  const isOld = (n: Notif) => n.actionUrl.startsWith('/teams/' + SLUG.pub + '/') || n.actionUrl === '/schedules/' + world.pubScheduleId
    || n.title.includes(world.pubThreadTitle) || n.title.includes(world.pubScheduleTitle)
  try {
    await expect.poll(async () => {
      const [res] = await Promise.all([
        notifTab.waitForResponse(r => /\/api\/v1\/notifications(\?|$)/.test(r.url()) && r.request().method() === 'GET'),
        open(notifTab, '/notifications'),
      ])
      lastSeen = notifsOf(await res.json())
      world.oldNotifs = lastSeen.filter(isOld)
      await expect(notifTab.locator('[data-notification-id]').first()).toBeVisible()
      return world.oldNotifs.length
    }, { timeout: 60_000, intervals: [3000] }).toBeGreaterThan(0)
    console.log('[cmp0159] AC-36 非公開化の前の通知: ' + JSON.stringify(world.oldNotifs))
    world.supporterStaleNotifPage = notifTab
  }
  catch (e) {
    // 公開チームの中身の通知がサポーターに届かない場合は AC-0159-36 (a) を観測できない（AC-0159-36 のテストがこの理由で赤になる）
    world.notifSetupError = '非公開化の前に、公開チームの掲示板・予定の通知がサポーターに 1 件も届かなかった: ' + String(e).slice(0, 300)
    console.log('[cmp0159] AC-36 診断: 一覧の通知 ' + JSON.stringify(lastSeen))
  }

})

test('前提: AC-0159-37 の準備（MEMBER とサポーターが同じチャンネルを開き、受信フレームを記録する）', async ({ browser }) => {
  // 範囲外機能の閉鎖中はサポーターへ WebSocket の配信が届かない（閉鎖の送出ガード）ので、閉鎖キーは開いたまま（最初のテストで開けた）
  expect(originalClosure === true || closureOpened, '閉鎖キーが開いている').toBe(true)
  void browser
  const supCtx = actor('supporter').ctx
  // チャット（WebSocket）: MEMBER とサポーターが同じチャンネルを開き、非公開化の前はサポーターにも届くこと（正の対照）
  const chatUrl = '/teams/' + SLUG.pub + '/chat?channel=' + world.pubChannelId
  const memChat = await newPage(actor('member').ctx)
  recordFrames(memChat, world.memFrames)
  await open(memChat, chatUrl)
  world.memberChatPage = memChat
  const chatTab = await newPage(supCtx)
  recordFrames(chatTab, world.supFrames)
  await open(chatTab, chatUrl)
  const chDest = '/topic/channels/' + world.pubChannelId
  await waitSubscribed(world.memFrames, chDest, 'MEMBER のタブ')
  await waitSubscribed(world.supFrames, chDest, 'サポーターのタブ')
  await chatTab.waitForTimeout(1000)
  const before = MARK + ' before-' + Date.now()
  await memChat.getByTestId('team-chat-input').fill(before)
  await memChat.getByTestId('chat-send-btn').click()
  await expect(memChat.getByTestId('chat-message').filter({ hasText: before })).toBeVisible()
  try {
    await expect(chatTab.getByTestId('chat-message').filter({ hasText: before })).toBeVisible({ timeout: 15_000 })
    // フレームの単位でも、サポーターのタブがこのチャンネルの MESSAGE を受け取っていたこと（対照）
    expect(messageFramesTo(world.supFrames, '/topic/channels/' + world.pubChannelId).some(f => f.payload.includes(before)), 'サポーターのタブが非公開化の前の MESSAGE フレームを受信').toBe(true)
    world.supporterChatPage = chatTab
  }
  catch (e) {
    // 公開チームでもサポーターがチャンネルを受信できない場合は AC-0159-37 の観測ができない（AC-0159-37 のテストがこの理由で赤になる）
    world.chatSetupError = String(e).slice(0, 500)
    console.log('[cmp0159] WS 診断: sup=' + world.supFrames.length + ' mem=' + world.memFrames.length + ' sample=' + JSON.stringify(world.supFrames.slice(-6).map(f => f.dir + ' ' + f.payload.slice(0, 300))))
  }
})

test('AC-0159-60: 管理者が「メンバー限定」へ変える（人数つき確認・注意書き・キャンセル・了承・外した人数のトースト）', async () => {
  const p = actor('admin').page
  await open(p, '/teams/' + SLUG.pub + '/info')
  await expect(p.getByTestId('team-visibility-current')).toHaveText('サポーター以上')
  const labels = await selectOptions(p, 'team-visibility-select')
  expect(labels).toEqual(['公開', 'ゲスト以上', 'サポーター以上', 'メンバー限定'])
  await chooseOption(p, 'team-visibility-select', 'メンバー限定')
  const rec = recordRequests(p)
  await p.getByTestId('team-visibility-save').click()
  const dialog = p.getByTestId('team-visibility-confirm-dialog')
  await expect(dialog).toBeVisible()
  await expect(p.getByTestId('team-visibility-confirm-counts')).toContainText('サポーター 1 人とゲスト 0 人がチームから外れ')
  await expect(p.getByTestId('team-visibility-confirm-tokens-notice')).toHaveText('チームのファイル共有リンクとサイネージのアクセストークンも無効になります（人数にかかわらず）。')
  // キャンセル: PATCH は送られない
  await p.getByTestId('team-visibility-confirm-cancel').click()
  await expect(dialog).toHaveCount(0)
  await p.waitForTimeout(1500)
  expect(rec.reqs.filter(r => r.method() === 'PATCH').length, 'キャンセルでは PATCH を送らない').toBe(0)
  // キャンセルすると選択欄も保存済みの値に戻り、保存ボタンは押せない（ALIC-5）
  await expect(p.getByTestId('team-visibility-select')).toContainText('サポーター以上')
  await expect(p.getByTestId('team-visibility-save')).toBeDisabled()
  // 了承: もう一度選び直して保存すると、PATCH は confirmSupporterRemoval: true と version を付けて送られる
  await chooseOption(p, 'team-visibility-select', 'メンバー限定')
  await p.getByTestId('team-visibility-save').click()
  await expect(dialog).toBeVisible()
  const patchWait = p.waitForRequest(r => r.method() === 'PATCH' && /\/api\/v1\/teams\//.test(r.url()))
  const respWait = p.waitForResponse(r => r.request().method() === 'PATCH' && /\/api\/v1\/teams\//.test(r.url()))
  await p.getByTestId('team-visibility-confirm-ok').click()
  const body = (await patchWait).postDataJSON() as Record<string, unknown>
  expect(body.visibility).toBe('MEMBERS_AND_ABOVE')
  expect(body.confirmSupporterRemoval).toBe(true)
  expect(typeof body.version).toBe('number')
  expect((await respWait).status()).toBe(200)
  world.privatizedAt = Date.now()
  rec.stop()
  await expect(p.locator('.p-toast-message').filter({ hasText: '公開範囲を変更しました（サポーター 1 人・ゲスト 0 人を外しました）' })).toBeVisible()
  await expect(p.getByTestId('team-visibility-current')).toHaveText('メンバー限定')
  await expect(p.getByTestId('team-supporter-setting-inactive')).toBeVisible()
  // AC-0159-61: サポーター数の表示が 0 になる（再読込しても）
  await open(p, '/teams/' + SLUG.pub + '/info')
  await expect(p.getByTestId('team-visibility-current')).toHaveText('メンバー限定')
  await expect(p.getByText('サポーター数').locator('xpath=following-sibling::p[1]')).toHaveText('0人')
})

test('AC-0159-37: サポーターがチャットを開いたまま非公開化されると、確定の直後から送ったメッセージはフレームの単位で 1 件も届かない（MEMBER には全件届く）', async ({ browser }) => {
  try {
    await observeAc37()
  }
  finally {
    if (closureOpened) {
      await setClosure(browser, false)
      closureOpened = false
    }
  }
})

async function observeAc37() {
  expect(world.chatSetupError, '非公開化の前にサポーターがチームのチャットを受信できていた（正の対照）').toBe('')
  expect(world.privatizedAt, '公開範囲の変更が確定した時刻').toBeGreaterThan(0)
  const sup = world.supporterChatPage!
  const mem = world.memberChatPage!
  const dest = '/topic/channels/' + world.pubChannelId
  // 確定の直後から 1 秒ごとに 5 件、MEMBER のタブの画面から送る
  const texts: string[] = []
  for (let i = 0; i < 5; i++) {
    const text = MARK + ' after-' + i + '-' + Date.now()
    texts.push(text)
    await mem.getByTestId('team-chat-input').fill(text)
    await mem.getByTestId('chat-send-btn').click()
    await expect(mem.getByTestId('chat-message').filter({ hasText: text })).toBeVisible()
    await mem.waitForTimeout(1000)
  }
  await sup.waitForTimeout(5000)
  // 権限のある側（MEMBER）: 確定以後に送った全件を MESSAGE フレームで受け取っている
  const memAfter = messageFramesTo(world.memFrames, dest).filter(f => f.at >= world.privatizedAt)
  for (const text of texts) {
    expect(memAfter.some(f => f.payload.includes(text)), 'MEMBER のタブが受信: ' + text).toBe(true)
  }
  // 外された側（サポーター）: 確定以後、このチャンネル宛ての MESSAGE フレームは 0 件・送った本文を含むフレームも 0 件
  const supAfter = world.supFrames.filter(f => f.at >= world.privatizedAt)
  expect(messageFramesTo(supAfter, dest).map(f => f.payload.slice(0, 200)), '非公開化の確定以後、サポーターのタブが受けたこのチャンネルの MESSAGE フレーム').toEqual([])
  expect(supAfter.filter(f => texts.some(t => f.payload.includes(t))).length, '送った本文を含むフレーム').toBe(0)
  for (const text of texts) await expect(sup.getByText(text), 'サポーターの画面に出ない').toHaveCount(0)
}

test('AC-0159-60b: 外れる人が 0 人なら確認ダイアログは「外れる人はいません」で、キャンセルすると PATCH は送られない', async () => {
  const p = actor('otheradmin').page
  await open(p, '/teams/' + SLUG.other + '/info')
  await chooseOption(p, 'team-visibility-select', 'メンバー限定')
  const rec = recordRequests(p)
  await p.getByTestId('team-visibility-save').click()
  await expect(p.getByTestId('team-visibility-confirm-dialog')).toBeVisible()
  await expect(p.getByTestId('team-visibility-confirm-counts')).toHaveText('外れる人はいません。承認待ちのサポーター申請とサポーター招待もありません。公開範囲を「メンバー限定」にしますか。')
  await p.getByTestId('team-visibility-confirm-cancel').click()
  await expect(p.getByTestId('team-visibility-confirm-dialog')).toHaveCount(0)
  await p.waitForTimeout(1500)
  rec.stop()
  expect(rec.reqs.filter(r => r.method() === 'PATCH').map(r => r.url()), 'キャンセルでは PATCH を送らない').toEqual([])
  await expect(p.getByTestId('team-visibility-current')).toHaveText('公開')
})

test('AC-0159-60c: 確認ダイアログを開いている間に別タブでチーム名が更新されると、了承は 409 で「最新の状態で確認し直して」のトーストになり、事前問い合わせからやり直せる', async () => {
  const oa = actor('otheradmin')
  const p = oa.page
  await open(p, '/teams/' + SLUG.other + '/info')
  await chooseOption(p, 'team-visibility-select', 'メンバー限定')
  await p.getByTestId('team-visibility-save').click()
  await expect(p.getByTestId('team-visibility-confirm-dialog')).toBeVisible()
  // 別タブの更新（前提の操作）: 同じ管理者がチーム名を変える
  const cur = await api<{ data: { version: number } }>(oa, 'GET', '/teams/' + SLUG.other + '/visibility-change-preview?visibility=PUBLIC')
  await api(oa, 'PATCH', '/teams/' + SLUG.other, { name: MARK + ' other 改', version: cur.data.version })
  const rec = recordRequests(p)
  const respWait = p.waitForResponse(r => r.request().method() === 'PATCH' && /\/api\/v1\/teams\//.test(r.url()))
  await p.getByTestId('team-visibility-confirm-ok').click()
  expect((await respWait).status(), '古い version の了承は 409').toBe(409)
  await expect(p.locator('.p-toast-message').filter({ hasText: '他の人がチームを更新しました。最新の状態で確認し直してください' })).toBeVisible()
  await expect(p.getByTestId('team-visibility-confirm-dialog')).toHaveCount(0)
  await p.waitForTimeout(1500)
  rec.stop()
  expect(rec.reqs.filter(r => r.method() === 'PATCH').length, '古い version で再送しない（PATCH は 1 回だけ）').toBe(1)
  // やり直し: 事前問い合わせから（確認ダイアログが再び出る）。ここではキャンセルして公開のまま残す
  await open(p, '/teams/' + SLUG.other + '/info')
  await expect(p.getByTestId('team-visibility-current')).toHaveText('公開')
  await chooseOption(p, 'team-visibility-select', 'メンバー限定')
  await p.getByTestId('team-visibility-save').click()
  await expect(p.getByTestId('team-visibility-confirm-dialog')).toBeVisible()
  await p.getByTestId('team-visibility-confirm-cancel').click()
  await expect(p.getByTestId('team-visibility-current')).toHaveText('公開')
})

test('AC-0159-98: 非公開化の前に開いていたタブから同じチームの別ページへ移ると、再判定で「見つかりません」になる', async () => {
  const tab = world.supporterStaleTeamPage!
  // サポーターのタブに描画済みのチーム内のタブ「基本情報」（非公開化の前に描画したまま。再読込しない）
  const link = tab.getByText('基本情報', { exact: true }).first()
  await expect(link, '非公開化の前に描画済みのチーム内リンク').toBeVisible()
  await link.click()
  await expect(tab).toHaveURL(new RegExp('/teams/' + SLUG.pub + '/info'))
  await expectScopeNotFound(tab, null, [world.pubThreadTitle])
})

test('AC-0159-61: 外されたサポーターの「マイチーム」からそのチームが消え、URL 直打ちは「見つかりません」', async () => {
  const p = actor('supporter').page
  await open(p, '/teams')
  await expect(p.getByText('所属チーム').first()).toBeVisible()
  await expect(p.getByText(MARK + ' pub'), '外されたチームは一覧に出ない').toHaveCount(0)
  await expectScopeNotFound(p, '/teams/' + SLUG.pub, [world.pubThreadTitle])
  await expectScopeNotFound(p, '/teams/' + SLUG.pub + '/bulletin', [world.pubThreadTitle])
  // 権限あり（MEMBER）は引き続き見える
  const m = actor('member').page
  await open(m, '/teams/' + SLUG.pub + '/bulletin')
  await expect(m.getByText(world.pubThreadTitle).first()).toBeVisible()
})

test('AC-0159-60d: 非公開チームでは招待のロールにサポーターが出ず、ロール変更は DEPUTY_ADMIN ⇔ MEMBER だけ。権限の無い人には操作が出ない', async () => {
  const p = actor('admin').page
  await open(p, '/teams/' + SLUG.priv + '/invites')
  await p.getByTestId('invite-token-header').getByRole('button', { name: '新規作成' }).click()
  const dialog = p.getByRole('dialog', { name: '招待リンクを作成' })
  await expect(dialog.getByTestId('invite-supporter-disabled')).toHaveText('メンバー限定のチームではサポーター招待を発行できません')
  let inviteRoles: string[] = []
  await expect(async () => {
    if (!(await p.getByRole('option').first().isVisible())) await dialog.getByRole('combobox').first().click()
    await expect(p.getByRole('option').first()).toBeVisible({ timeout: 3000 })
    inviteRoles = (await p.getByRole('option').allInnerTexts()).map(s => s.trim())
  }).toPass({ timeout: 30_000 })
  await p.keyboard.press('Escape')
  expect(inviteRoles).toContain('メンバー')
  expect(inviteRoles).not.toContain('サポーター')
  await p.keyboard.press('Escape')

  await open(p, '/teams/' + SLUG.priv + '/members')
  const memberId = actor('member').id
  const opts = await selectOptions(p, 'member-role-select-' + memberId)
  expect(opts.sort()).toEqual(['メンバー', '副管理者'].sort())

  // 権限の無い人（MEMBER）には操作が出ない（招待は管理者以外にはチームのトップへ戻される）
  const m = actor('member').page
  await open(m, '/teams/' + SLUG.priv + '/members')
  await expect(m.locator('[data-testid^="member-role-select-"]')).toHaveCount(0)
  await open(m, '/teams/' + SLUG.priv + '/invites')
  await expect(m).toHaveURL(new RegExp('/teams/' + SLUG.priv + '$'))
  await expect(m.getByTestId('invite-token-header')).toHaveCount(0)
})

// AC-0159-88 の表の主要画面（全画面の表駆動は ac-0159-88.real.spec.ts が FE 画面台帳から行う）。'' はチームのトップ（ダッシュボード）
const PRIV_PAGES = ['', '/bulletin', '/schedule', '/annual-plan', '/files', '/chat', '/timeline', '/activities', '/gallery', '/surveys', '/circulation', '/kb', '/todos', '/forms', '/info', '/members', '/activity-stats']
const DENIED = ['supporter', 'guest', 'outsider', 'otheradmin', 'staleadmin'] as const

test('AC-0159-88: 不在 slug の管理画面（admin/*）も「見つかりません」（エラー画面にならない）', async () => {
  const p = actor('outsider').page
  for (const sub of ['/admin', '/admin/settings', '/admin/reservations', '/admin/matching', '/admin/person-reports']) {
    await expectScopeNotFound(p, '/teams/ac88-no-such-team' + sub)
    await expect(p.getByRole('heading', { name: 'エラーが発生しました' }), sub + ' がエラー画面にならない').toHaveCount(0)
  }
})

test('AC-0159-86・87・88: 非公開チームの各ページを権限の無い視点で URL 直打ちすると「見つかりません」で中身は 1 件も出ない', async () => {
  test.setTimeout(1_200_000)
  for (const r of DENIED) {
    const p = actor(r).page
    // 拒否のときは、判定の前にチームの機能表示設定（feature-display-policies）を取りに行かない（PR-E2EFIX）
    const rec = recordRequests(p)
    for (const sub of PRIV_PAGES) {
      console.log('[cmp0159] AC-88 ' + r + ' ' + sub)
      await expectScopeNotFound(p, '/teams/' + SLUG.priv + sub, [world.privThreadTitle, world.privScheduleTitle])
    }
    rec.stop()
    expect(rec.reqs.map(q => q.url()).filter(u => u.includes('/feature-display-policies')), r + ': 拒否の画面で feature-display-policies を呼ばない').toEqual([])
  }
})

test('AC-0159-86・87・88（正の視点）: MEMBER・ADMIN には非公開チームの掲示板・予定が見える', async () => {
  for (const r of ['member', 'admin', 'deputy'] as const) {
    const p = actor(r).page
    await open(p, '/teams/' + SLUG.priv + '/bulletin')
    await expect(p.getByText(world.privThreadTitle).first(), r + ' に掲示板が見える').toBeVisible()
    await expect(p.getByTestId('scope-not-found')).toHaveCount(0)
    await open(p, '/teams/' + SLUG.priv + '/files')
    await expect(p.getByTestId('scope-not-found'), r + ' はファイル共有を開ける').toHaveCount(0)
  }
})

test('SYSTEM_ADMIN（チームのロール割当なし・§3.6）: 非公開チームの業務データは見えない', async () => {
  const sys = actor('sysadmin')
  for (const sub of ['/bulletin', '/schedule']) {
    await open(sys.page, '/teams/' + SLUG.priv + sub)
    await sys.page.waitForTimeout(2000)
    await expect(sys.page.getByText(world.privThreadTitle), 'SYSTEM_ADMIN に掲示板の本文が出ない').toHaveCount(0)
    await expect(sys.page.getByText(world.privScheduleTitle), 'SYSTEM_ADMIN に予定が出ない').toHaveCount(0)
  }
})

test('AC-0159-85: 活動統計（管理者に CSV・設定、MEMBER には出ず設定 GET も呼ばれない、権限なしの直打ちは「見つかりません」）', async () => {
  for (const r of ['admin', 'deputy'] as const) {
    const p = actor(r).page
    await open(p, '/teams/' + SLUG.priv + '/activity-stats')
    await expect(p.getByTestId('activity-stats-export-csv'), r + ' に CSV').toBeVisible()
    await expect(p.getByTestId('activity-stats-top-visible-switch'), r + ' に設定').toBeVisible()
  }
  const m = actor('member').page
  const rec = recordRequests(m)
  await open(m, '/teams/' + SLUG.priv + '/activity-stats')
  await expect(m.getByTestId('activity-stats-total')).toBeVisible()
  await m.waitForTimeout(1500)
  rec.stop()
  await expect(m.getByTestId('activity-stats-export-csv'), 'MEMBER に CSV は出ない').toHaveCount(0)
  await expect(m.getByTestId('activity-stats-top-visible-switch'), 'MEMBER に設定は出ない').toHaveCount(0)
  expect(rec.reqs.filter(r => r.url().includes('/activities/stats/settings')).length, 'MEMBER は設定 GET を呼ばない').toBe(0)
  const statsReq = rec.reqs.find(r => /\/activities\/stats(\?|$)/.test(r.url()))
  expect(statsReq, '統計 API を呼んでいる').toBeTruthy()
  expect(new URL(statsReq!.url()).searchParams.get('scope_id')).toBe(String(world.teamId.priv))
  for (const r of ['supporter', 'guest', 'outsider'] as const) {
    await expectScopeNotFound(actor(r).page, '/teams/' + SLUG.priv + '/activity-stats')
  }
})

test('ブログ下書きのプレビュートークン: 非公開チームでは MEMBER 以上でログインしている人だけが読める', async ({ browser }) => {
  const url = '/blog/preview/' + world.previewToken
  const anon = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  try {
    const p = await anon.newPage()
    await open(p, url)
    await expect(p.getByTestId('blog-preview-invalid'), '未ログインは無効と同じ表示').toBeVisible({ timeout: 30_000 })
    await expect(p.getByText(world.blogTitle)).toHaveCount(0)
  }
  finally { await anon.close() }
  for (const r of ['outsider', 'supporter', 'guest', 'otheradmin', 'staleadmin'] as const) {
    const p = actor(r).page
    await open(p, url)
    await expect(p.getByTestId('blog-preview-invalid'), r + ' は無効と同じ表示').toBeVisible({ timeout: 30_000 })
    await expect(p.getByText(world.blogTitle)).toHaveCount(0)
  }
  for (const r of ['member', 'admin'] as const) {
    const p = actor(r).page
    await open(p, url)
    await expect(p.getByTestId('blog-preview-content'), r + ' は読める').toBeVisible({ timeout: 30_000 })
    await expect(p.getByText(world.blogTitle).first()).toBeVisible()
  }
})

test('ロールだけ残った元管理者: 管理者向けの画面を URL 直打ちしても中身が出ない', async () => {
  const p = actor('staleadmin').page
  for (const sub of ['/audit-logs', '/advertiser', '/admin', '/admin/settings', '/invites', '/members', '/info']) {
    await expectScopeNotFound(p, '/teams/' + SLUG.priv + sub, [world.privThreadTitle, world.privScheduleTitle])
  }

  // 行動メモ: 別の在籍者が非公開チームへ投稿したメモ。閲覧できる人（チームの ADMIN の管理職ダッシュボード・MEMBER のチームタイムライン）に
  // 見えることを先に確かめてから、元管理者には見えないことを確かめる
  const memberId = String(actor('member').id)
  // 見える人: 投稿先チームの ADMIN と、投稿した MEMBER 本人に、チームタイムラインで見える
  const adm = actor('admin').page
  await open(adm, '/teams/' + SLUG.priv + '/timeline')
  await expect(adm.getByText(world.memoText).first(), 'ADMIN のチームタイムラインに見える').toBeVisible({ timeout: 30_000 })
  const mem = actor('member').page
  await open(mem, '/teams/' + SLUG.priv + '/timeline')
  await expect(mem.getByText(world.memoText).first(), 'MEMBER のチームタイムラインに見える').toBeVisible({ timeout: 30_000 })

  await open(p, '/action-memo/dashboard')
  await p.waitForTimeout(2000)
  const teamOptions = (await p.getByTestId('dashboard-team-select').locator('option').allInnerTexts()).map(t => t.trim())
  console.log('[cmp0159] 元管理者の管理職ダッシュボードの投稿先候補: ' + JSON.stringify(teamOptions))
  expect(teamOptions, '元管理者の投稿先の候補に非公開チームが出ない（PR-E2EFIX）').not.toContain(MARK + ' priv')
  void memberId
  await expect(p.getByTestId('dashboard-memo-item'), '元管理者に他人のメモが出ない').toHaveCount(0)
  await expect(p.getByText(world.memoText)).toHaveCount(0)
  await open(p, '/action-memo/team/' + world.teamId.priv)
  await p.waitForTimeout(2000)
  await expect(p.getByText(world.memoText), '行動メモのチームタイムラインに他人のメモが出ない').toHaveCount(0)
  await expectScopeNotFound(p, '/teams/' + SLUG.priv + '/timeline', [world.memoText])
  await open(p, '/teams')
  await expect(p.getByText(MARK + ' priv'), 'マイチームに出ない').toHaveCount(0)
})

// AC-0159-36 は最後に置く（serial のため、ここで赤になっても他の AC の観測を止めない）
test('AC-0159-36: 通知から非公開チームの中身に入れない（開いたままの通知タブのクリック・actionUrl の直打ち・再取得で旧通知が消える・外した通知はチームのトップへ）', async () => {
  expect(world.notifSetupError, '(a) の前提: 非公開化の前に、公開チームの中身の通知がサポーターに届いて一覧に出ていた').toBe('')
  const tab = world.supporterStaleNotifPage!
  const p = actor('supporter').page
  const titles = [world.pubThreadTitle, world.pubScheduleTitle]
  // 記録は直打ちまで止めない（クリックと直打ちの両方で、通知の種類ごとの本文 API の応答とトーストを確かめる）
  const resTab: { url: string, status: number }[] = []
  const resP: { url: string, status: number }[] = []
  const onTab = (r: Response) => { if (r.url().includes('/api/v1/')) resTab.push({ url: r.url(), status: r.status() }) }
  const onP = (r: Response) => { if (r.url().includes('/api/v1/')) resP.push({ url: r.url(), status: r.status() }) }
  tab.on('response', onTab)
  p.on('response', onP)
  /** 本文 API が呼ばれていても、中身を返していない（2xx でない）こと。 */
  const bodyServed = (list: { url: string, status: number }[], from: number, re: RegExp) =>
    list.slice(from).filter(x => re.test(x.url) && x.status >= 200 && x.status < 300).map(x => x.status + ' ' + x.url)
  for (const n of world.oldNotifs) {
    const bodyApi = bodyApiOf(n.actionUrl)
    // (a) 非公開化の前から開いたままの通知タブで、その通知（id で特定）を開く
    const row = tab.locator('[data-notification-id="' + n.id + '"]')
    if (await row.count() > 0) {
      const from = resTab.length
      await row.first().click()
      const actionPath = n.actionUrl.split('?')[0]
      if (actionPath === undefined) throw new Error('通知 ' + n.id + ' の actionUrl からパスを取り出せない: ' + n.actionUrl)
      await expect(tab).toHaveURL(new RegExp(actionPath.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '([/?]|$)'))
      await expectDenied(tab, null, titles)
      expect(bodyServed(resTab, from, bodyApi), '(a) クリックで本文 API（' + n.actionUrl + '）が中身を返さない').toEqual([])
      await expect(tab.locator('.p-toast-message'), '(a) トーストは出ない').toHaveCount(0)
      await tab.goBack()
    }
    else {
      // 開いたままのタブの一覧が、非公開化の後に自動で取り直されて既に消えている（AC-0159-39 と同じ述語）
      console.log('[cmp0159] AC-36 (a) 開いたままのタブから旧通知 ' + n.id + '（' + n.actionUrl + '）は自動で消えていた')
    }
    // (b) 非公開化の前に控えた actionUrl の直打ち
    const from = resP.length
    await expectDenied(p, n.actionUrl, titles)
    console.log('[cmp0159] AC-36 (b) ' + n.actionUrl + ' の本文 API: ' + JSON.stringify(resP.slice(from).filter(x => bodyApi.test(x.url))))
    expect(bodyServed(resP, from, bodyApi), '(b) 直打ちで本文 API（' + n.actionUrl + '）が中身を返さない').toEqual([])
    await expect(p.locator('.p-toast-message'), '(b) トーストは出ない').toHaveCount(0)
  }
  tab.off('response', onTab)
  p.off('response', onP)

  // (c) 再取得すると旧通知は消え、外したことを知らせる通知（actionUrl がチームのトップ）は残り、開くと「見つかりません」
  const [res] = await Promise.all([
    p.waitForResponse(r => /\/api\/v1\/notifications(\?|$)/.test(r.url()) && r.request().method() === 'GET'),
    open(p, '/notifications'),
  ])
  const now = notifsOf(await res.json())
  for (const n of world.oldNotifs) {
    expect(now.some(x => x.id === n.id), '再取得した一覧に旧通知 ' + n.id + ' は無い').toBe(false)
    await expect(p.locator('[data-notification-id="' + n.id + '"]')).toHaveCount(0)
  }
  const removed = now.find(x => x.actionUrl === '/teams/' + SLUG.pub)
  expect(removed, '外したことを知らせる通知（actionUrl = /teams/' + SLUG.pub + '）').toBeDefined()
  await p.locator('[data-notification-id="' + removed!.id + '"]').click()
  await expect(p).toHaveURL(new RegExp('/teams/' + SLUG.pub + '$'))
  await expectScopeNotFound(p, null, titles)
})

test('「見つかりません」の画面に無限スピナーが残らない（各テストで観測したものをまとめて判定）', () => {
  expect(world.spinnerDefects, '「見つかりません」と同時に 60 秒以上消えないスピナー').toEqual([])
})
