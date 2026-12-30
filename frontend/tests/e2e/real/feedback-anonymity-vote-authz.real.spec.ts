/**
 * 目安箱（フィードバック）の匿名・投票の認可・運営用操作の範囲 — 実機 E2E（CMP-261225-1452）
 *
 * API モックなし。実 BE・実 FE・実ブラウザ・実 MySQL で次を確かめる。
 *   - 匿名の投稿者 ID が、ブラウザが受け取る一覧・回答・状態変更の応答と、本人への応答に出ない（非匿名は従来どおり出る）
 *   - 投票は、その意見を見られる人だけができる。見られない人への応答は存在しない番号と本文まで同じ
 *   - 同じ利用者の同時の投票は1件だけ入り、もう1件は 409 になる
 *   - 取消は、脱退した後も自分の票に対してできる
 *   - 運営用の回答・状態変更は運営宛てだけに効く。運営ダッシュボードの未対応件数は DB と一致する
 *   - 匿名の投稿と投票の BE ログに利用者 ID が出ない
 *
 * 回答・状態変更・運営宛ての投稿・未対応件数の確認は画面で行う。次は画面が無いので API を直接呼ぶ:
 * チーム・組織宛ての投稿、投票と取消、本人の投稿一覧。
 *
 * 前提の在籍・ロールと後始末は検証用 DB へ SQL で行う。消すのは自分が足した行だけ。
 *
 * 実行例（検証専用の BE・FE・DB で。BE の標準出力をファイルへ書いておく）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> E2E_BACKEND_LOG=<BE のログ> \
 *   E2E_MYSQL_CONTAINER=<コンテナ名> E2E_MYSQL_USER=<user> E2E_MYSQL_PASSWORD=<password> \
 *   npx playwright test tests/e2e/real/feedback-anonymity-vote-authz.real.spec.ts \
 *     -c playwright-real.config.ts --project chromium-real
 */
import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { expect, test, type APIResponse, type BrowserContext, type Locator, type Page, type Response } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'
import { BE, OPERATOR, PASSWORD, TEAM_ADMIN, messages, shot } from './helpers/admin-i18n'

test.describe.configure({ mode: 'serial' })
test.setTimeout(240_000)

const RUN_TAG = `fb-anon-${randomUUID().slice(0, 8)}`
const API = '/api/v1/feedbacks'
const ADMIN_API = '/api/v1/admin/feedbacks'
const SYSTEM_API = '/api/v1/system-admin/feedbacks'
const NONEXISTENT_ID = 987_654_321_012

const ACCOUNTS = {
  operator: OPERATOR,
  /** 対象のチームと組織の ADMIN */
  admin: TEAM_ADMIN,
  /** 以下3人は対象のチームの MEMBER。組織の在籍と副管理者のロールは beforeAll で足す */
  submitter: 'e2e-user@test.mannschaft.local',
  deputy: 'e2e-dummy-2@test.mannschaft.local',
  member: 'e2e-dummy-3@test.mannschaft.local',
  /** 対象のチームの SUPPORTER。組織の在籍は beforeAll で足す */
  supporter: 'e2e-supporter@test.mannschaft.local',
  /** 別のチームだけの MEMBER。対象に在籍させてから、API で脱退する */
  leaver: 'e2e-dummy-20@test.mannschaft.local',
  /** 別のチームの ADMIN */
  otherAdmin: 'e2e-dummy-6@test.mannschaft.local',
  outsider: 'e2e-outsider@test.mannschaft.local',
} as const
type Role = keyof typeof ACCOUNTS
const ROLES = Object.keys(ACCOUNTS) as Role[]

const fb = messages('ja', 'admin_support').feedbacks!
const general = messages('ja', 'feedback') as unknown as {
  nav_tooltip: string
  submit: { title: string; success: string }
  anonymous: { label: string }
  status: Record<string, string>
  kpi: { open: string }
  inbox: {
    title: string
    anonymous: string
    requestSupportAccess: string
    respond: { title: string; publicResponse: string; submit: string; success: string }
    statusChange: { success: string }
  }
}

// ─── DB・BE ログ ────────────────────────────────────────────────────────────
function env(name: string): string {
  const value = process.env[name]
  if (!value) throw new Error(`${name} が必要です（検証専用の環境でだけ実行する）`)
  return value
}

function mysql(sql: string): string[][] {
  const out = execFileSync(
    'docker',
    [
      'exec', '-i', '-e', 'MYSQL_PWD', env('E2E_MYSQL_CONTAINER'), 'mysql', `-u${env('E2E_MYSQL_USER')}`,
      '--default-character-set=utf8mb4', '--batch', '--skip-column-names', process.env.E2E_MYSQL_DATABASE ?? 'mannschaft',
    ],
    { input: sql, encoding: 'utf8', env: { ...process.env, MYSQL_PWD: env('E2E_MYSQL_PASSWORD') }, stdio: ['pipe', 'pipe', 'pipe'] },
  )
  return out.trim() === '' ? [] : out.trimEnd().split('\n').map((line) => line.split('\t'))
}
const count = (sql: string) => Number(mysql(`SELECT COUNT(*) FROM ${sql}`)[0]![0])
const row = (id: number) => mysql(`SELECT * FROM feedback_submissions WHERE id = ${id}`)
const votesOf = (id: number) => count(`feedback_votes WHERE feedback_id = ${id}`)
const openGeneral = () => count(`feedback_submissions WHERE scope_type = 'GENERAL' AND scope_id IS NULL AND status = 'OPEN'`)

const backendLog = () => readFileSync(env('E2E_BACKEND_LOG'), 'utf8')
/** BE のログのうち、語句を含む行の本文（時刻・スレッド・クラス名を除く）。 */
const logged = (text: RegExp) =>
  backendLog().split('\n').filter((line) => text.test(line)).map((line) => line.replace(/^.*? - /, ''))

// ─── 前提 ───────────────────────────────────────────────────────────────────
type ScopeType = 'TEAM' | 'ORGANIZATION'
type Scope = { type: ScopeType; id: number; name: string; slug: string }
const contexts = {} as Record<Role, BrowserContext>
let anonymous: BrowserContext
const userIds = {} as Record<Role, number>
const scopes = {} as Record<ScopeType, Scope>
const added = { memberships: [] as string[], user_roles: [] as string[] }

/** 無ければ足し、足した行だけを後始末の対象に覚える。 */
function addRow(table: keyof typeof added, columns: string, values: string, exists: string): void {
  const [inserted] = mysql(`
    INSERT INTO ${table} (${columns}, created_at, updated_at)
      SELECT ${values}, NOW(), NOW() FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM ${table} WHERE ${exists});
    SELECT IF(ROW_COUNT() > 0, LAST_INSERT_ID(), '');`)
  if (inserted?.[0]) added[table].push(inserted[0])
}

function join(role: Role, scope: Scope, kind: 'MEMBER' | 'SUPPORTER' = 'MEMBER'): void {
  const key = [['user_id', userIds[role]], ['scope_type', `'${scope.type}'`], ['scope_id', scope.id]] as const
  addRow('memberships', 'user_id, scope_type, scope_id, role_kind, joined_at',
    `${key.map(([, v]) => v).join(', ')}, '${kind}', NOW()`,
    `${key.map(([c, v]) => `${c} = ${v}`).join(' AND ')} AND left_at IS NULL`)
}

function appointDeputy(role: Role, scope: Scope): void {
  const column = scope.type === 'TEAM' ? 'team_id' : 'organization_id'
  addRow('user_roles', `user_id, role_id, ${column}`,
    `${userIds[role]}, (SELECT id FROM roles WHERE name = 'DEPUTY_ADMIN'), ${scope.id}`,
    `user_id = ${userIds[role]} AND ${column} = ${scope.id}`)
}

test.beforeAll(async ({ browser }) => {
  mysql('SELECT 1')
  expect(logged(/Started \w+ in/), 'E2E_BACKEND_LOG は検証中の BE のログ').not.toEqual([])
  const options = { baseURL: process.env.BASE_URL, locale: 'ja-JP', timezoneId: 'Asia/Tokyo', storageState: { cookies: [], origins: [] } }
  anonymous = await browser.newContext(options)
  for (const role of ROLES) {
    contexts[role] = await browser.newContext(options)
    const page = await contexts[role].newPage()
    await loginViaApi(page, { email: ACCOUNTS[role], password: PASSWORD }, { apiBaseUrl: BE })
    userIds[role] = ((await (await page.request.get(`${BE}/api/v1/users/me`)).json()) as { data: { id: number } }).data.id
    await page.close()
  }
  for (const [type, path] of [['TEAM', 'teams'], ['ORGANIZATION', 'organizations']] as const) {
    const res = await contexts.admin.request.get(`${BE}/api/v1/me/${path}`)
    expect(res.ok()).toBe(true)
    const mine = ((await res.json()) as { data: { id: number; name: string; role: string }[] }).data.find((s) => s.role === 'ADMIN')!
    scopes[type] = { type, id: mine.id, name: mine.name, slug: mysql(`SELECT slug FROM ${path} WHERE id = ${mine.id}`)[0]![0]! }
    for (const role of ['submitter', 'deputy', 'member', 'leaver'] as const) join(role, scopes[type])
    join('supporter', scopes[type], 'SUPPORTER')
    appointDeputy('deputy', scopes[type])
  }
})

test.afterAll(async () => {
  for (const context of [...Object.values(contexts), anonymous]) await context?.close()
  const own = `SELECT id FROM feedback_submissions WHERE title LIKE '${RUN_TAG}%'`
  mysql(`
    DELETE FROM feedback_votes WHERE feedback_id IN (${own});
    DELETE FROM feedback_submissions WHERE title LIKE '${RUN_TAG}%';`)
  for (const [table, ids] of Object.entries(added)) {
    if (ids.length > 0) mysql(`DELETE FROM ${table} WHERE id IN (${ids.join(',')})`)
  }
})

// ─── API ────────────────────────────────────────────────────────────────────
type Feedback = { id: number; title: string; isAnonymous: boolean; submittedBy: number | null } & Record<string, unknown>

const data = async (res: APIResponse | Response) => ((await res.json()) as { data: Feedback }).data
const vote = (role: Role, id: number) => contexts[role].request.post(`${BE}${API}/${id}/votes`)
const unvote = (role: Role, id: number) => contexts[role].request.delete(`${BE}${API}/${id}/votes`)

/** 投稿者が意見を出し、投稿直後の応答と本人の一覧での見え方も確かめる。 */
async function post(scope: Scope | null, title: string, isAnonymous: boolean): Promise<number> {
  const res = await contexts.submitter.request.post(`${BE}${API}`, {
    data: {
      scopeType: scope?.type ?? 'GENERAL', scopeId: scope?.id ?? null, category: 'IMPROVEMENT', title: `${RUN_TAG} ${title}`,
      body: '練習の予定をもう少し早く知りたいです。', isAnonymous,
    },
  })
  expect(res.status(), await res.text()).toBe(201)
  const created = await data(res)
  expectSubmitter(created, isAnonymous)
  await expectOwnList(created.id, isAnonymous)
  return created.id
}

async function expectOwnList(id: number, isAnonymous: boolean): Promise<void> {
  const mine = await contexts.submitter.request.get(`${BE}${API}/me?page=0&size=100`)
  expect(mine.status()).toBe(200)
  expectSubmitter(((await mine.json()) as { data: Feedback[] }).data.find((f) => f.id === id), isAnonymous)
}

/** 匿名なら投稿者 ID がどの項目にも無い。非匿名なら投稿者 ID が出る。 */
function expectSubmitter(feedback: Feedback | undefined, isAnonymous: boolean): void {
  expect(feedback).toBeDefined()
  expect(feedback).toHaveProperty('submittedBy', isAnonymous ? null : userIds.submitter)
  expect(feedback!.isAnonymous).toBe(isAnonymous)
  // 件数・意見や宛先の番号は、投稿者 ID と偶然同じ値になりうるので除く
  const holders = Object.entries(feedback!)
    .filter(([key, value]) => !['id', 'scopeId', 'voteCount'].includes(key) && String(value) === String(userIds.submitter))
    .map(([key]) => key)
  expect(holders).toEqual(isAnonymous ? [] : ['submittedBy'])
}

/** 状態コードと本文が、存在しない番号への同じ操作と一致する。 */
async function expectSameAsNonexistent(actual: APIResponse, nonexistent: APIResponse, code: string, label: string): Promise<void> {
  const body = await nonexistent.text()
  expect(nonexistent.status()).toBe(404)
  expect((JSON.parse(body) as { error: { code: string } }).error.code).toBe(code)
  expect({ status: actual.status(), body: await actual.text() }, label).toEqual({ status: 404, body })
}

async function expectVote(role: Role, id: number, allowed: boolean): Promise<void> {
  const label = `${role} → ${mysql(`SELECT title FROM feedback_submissions WHERE id = ${id}`)[0]![0]}`
  const before = votesOf(id)
  const res = await vote(role, id)
  if (allowed) expect(res.status(), label).toBe(201)
  else await expectSameAsNonexistent(res, await vote(role, NONEXISTENT_ID), 'ADMIN_FB_003', label)
  expect(votesOf(id), label).toBe(before + (allowed ? 1 : 0))
}

// ─── 画面 ───────────────────────────────────────────────────────────────────
const rows = (page: Page) => page.locator('main tbody tr:not(.p-datatable-empty-message)')
const rowOf = (page: Page, title: string) => rows(page).filter({ hasText: `${RUN_TAG} ${title}` })
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })

async function newScopedPage(role: Role, scope: Scope): Promise<Page> {
  const page = await contexts[role].newPage()
  await page.addInitScript(
    (s) => localStorage.setItem('currentScope', JSON.stringify(s)),
    { type: scope.type.toLowerCase(), id: String(scope.id), name: scope.name },
  )
  return page
}

/** 一覧を開き、ブラウザが実際に受け取った行を返す。 */
async function openList(page: Page, path: string, api: string, heading: string): Promise<Feedback[]> {
  const [res] = await Promise.all([
    page.waitForResponse((r) => new URL(r.url()).pathname === api && r.request().method() === 'GET', { timeout: 60_000 }),
    page.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 }),
  ])
  await waitForHydration(page)
  await expect(page.getByRole('heading', { name: heading, exact: true })).toBeVisible({ timeout: 60_000 })
  expect(res.status()).toBe(200)
  await expect(page.locator('main .p-datatable-mask')).toHaveCount(0)
  return ((await res.json()) as { data: Feedback[] }).data
}
const openScoped = (page: Page) => openList(page, '/admin/feedbacks', ADMIN_API, fb.title!)
const openSystem = (page: Page) => openList(page, '/system-admin/feedbacks', SYSTEM_API, general.inbox.title)

/** 画面の操作で飛ぶ PATCH の応答（ブラウザが受け取ったもの）を返す。 */
async function patched(page: Page, id: number, action: 'status' | 'respond', operate: () => Promise<void>): Promise<Feedback> {
  const [res] = await Promise.all([
    page.waitForResponse((r) => r.url().endsWith(`/feedbacks/${id}/${action}`) && r.request().method() === 'PATCH'),
    operate(),
  ])
  expect(res.status()).toBe(200)
  return data(res)
}

async function fillResponse(dialog: Locator, publicLabel: string, isPublic: boolean): Promise<void> {
  await dialog.locator('textarea').fill('ご意見ありがとうございます。来月から早めに公開します。')
  await dialog.getByLabel(publicLabel, { exact: true }).setChecked(isPublic)
}

// ─── 匿名（チーム・組織の管理者） ─────────────────────────────────────────────
for (const [type, label] of [['TEAM', 'チーム'], ['ORGANIZATION', '組織']] as const) {
  test(`${label}宛て: 匿名の投稿者 ID は、管理者のブラウザが受ける一覧・状態変更・回答の応答に出ない`, async ({ browserName: _ }, info) => {
    const scope = scopes[type]
    const cases = [
      { title: '匿名の意見', isAnonymous: true, id: await post(scope, '匿名の意見', true) },
      { title: '記名の意見', isAnonymous: false, id: await post(scope, '記名の意見', false) },
    ]
    for (const role of ['deputy', 'admin'] as const) {
      const page = await newScopedPage(role, scope)
      const listed = await openScoped(page)
      for (const { title, isAnonymous, id } of cases) {
        expectSubmitter(listed.find((f) => f.id === id), isAnonymous)
        // 「匿名」列の印
        await expect(rowOf(page, title).locator('td').nth(4).locator(isAnonymous ? '.pi-check' : '.pi-minus')).toBeVisible()
      }
      await shot(page, info, `${type}-${role}`)
      await page.close()
    }

    const page = await newScopedPage('admin', scope)
    await openScoped(page)
    for (const { title, isAnonymous, id } of cases) {
      await rowOf(page, title).getByRole('button', { name: 'ステータス', exact: true }).click()
      const status = page.getByRole('dialog', { name: fb.status_dialog_title! })
      await status.locator('.p-select').click()
      await page.getByRole('option', { name: fb.status_in_progress!, exact: true }).click()
      expectSubmitter(await patched(page, id, 'status', () =>
        status.getByRole('button', { name: fb.change_submit!, exact: true }).click()), isAnonymous)
      await expect(status).toBeHidden()
      await expect(rowOf(page, title)).toContainText(fb.status_in_progress!)

      await rowOf(page, title).getByRole('button', { name: fb.respond!, exact: true }).click()
      const respond = page.getByRole('dialog', { name: fb.respond_dialog_title! })
      await fillResponse(respond, fb.public_response!, true)
      if (isAnonymous) await shot(page, info, `${type}-respond-dialog`)
      expectSubmitter(await patched(page, id, 'respond', () =>
        respond.getByRole('button', { name: fb.respond_submit!, exact: true }).click()), isAnonymous)
      await expect(respond).toBeHidden()
      await expect(rowOf(page, title)).toContainText(fb.status_responded!)
      await expectOwnList(id, isAnonymous)
      expect(mysql(`SELECT status, is_public_response, submitted_by FROM feedback_submissions WHERE id = ${id}`))
        .toEqual([['RESPONDED', '1', String(userIds.submitter)]])
    }
    await page.close()
  })
}

// ─── 匿名（運営） ───────────────────────────────────────────────────────────
/** 利用者の画面の投稿モーダルから運営宛てに送り、投稿直後の応答を返す。 */
async function submitFromModal(title: string, isAnonymous: boolean, onFilled?: (page: Page) => Promise<void>): Promise<number> {
  const page = await contexts.submitter.newPage()
  await page.goto('/dashboard', { waitUntil: 'domcontentloaded', timeout: 180_000 })
  await waitForHydration(page)
  await page.getByRole('button', { name: general.nav_tooltip, exact: true }).first().click()
  const form = page.getByRole('dialog', { name: general.submit.title })
  await form.locator('.p-select').click()
  await page.getByRole('option').first().click()
  await form.locator('input[type="text"]').fill(`${RUN_TAG} ${title}`)
  await form.locator('textarea').fill('使い方の説明を増やしてほしいです。')
  await form.getByLabel(general.anonymous.label, { exact: true }).setChecked(isAnonymous)
  await onFilled?.(page)
  const [res] = await Promise.all([
    page.waitForResponse((r) => new URL(r.url()).pathname === API && r.request().method() === 'POST'),
    form.getByRole('button', { name: '送信', exact: true }).click(),
  ])
  expect(res.status()).toBe(201)
  const created = await data(res)
  expectSubmitter(created, isAnonymous)
  await toast(page, general.submit.success)
  await page.close()
  return created.id
}

test('運営宛て: 投稿モーダルからの匿名の意見は「匿名」と出て、投稿者 ID は応答にも BE ログにも出ない。記名は従来どおり', async ({ browserName: _ }, info) => {
  const cases = [
    { title: '匿名の要望', isAnonymous: true, id: await submitFromModal('匿名の要望', true, (p) => shot(p, info, 'submit-modal')) },
    { title: '記名の要望', isAnonymous: false, id: await submitFromModal('記名の要望', false) },
  ]
  const page = await contexts.operator.newPage()
  const listed = await openSystem(page)
  for (const { title, isAnonymous, id } of cases) {
    await expectOwnList(id, isAnonymous)
    expectSubmitter(listed.find((f) => f.id === id), isAnonymous)
    const target = rowOf(page, title)
    await expect(target.locator('td').nth(2)).toHaveText(isAnonymous ? general.inbox.anonymous : `User #${userIds.submitter}`)
    await expect(target.getByRole('button', { name: general.inbox.requestSupportAccess, exact: true })).toHaveCount(isAnonymous ? 0 : 1)
  }
  await shot(page, info, 'general-list')

  for (const { title, isAnonymous, id } of cases) {
    await rowOf(page, title).locator('.p-select').click()
    expectSubmitter(await patched(page, id, 'status', () =>
      page.getByRole('option', { name: general.status.IN_PROGRESS!, exact: true }).click()), isAnonymous)
    await toast(page, general.inbox.statusChange.success)
    await expect(rowOf(page, title).locator('.p-tag')).toHaveText(general.status.IN_PROGRESS!)

    await rowOf(page, title).getByRole('button', { name: general.inbox.respond.title, exact: true }).click()
    const dialog = page.getByRole('dialog', { name: general.inbox.respond.title })
    await fillResponse(dialog, general.inbox.respond.publicResponse, true)
    expectSubmitter(await patched(page, id, 'respond', () =>
      dialog.getByRole('button', { name: general.inbox.respond.submit, exact: true }).click()), isAnonymous)
    await toast(page, general.inbox.respond.success)
    await expect(rowOf(page, title).locator('.p-tag')).toHaveText(general.status.RESPONDED!)
    expect(mysql(`SELECT status, responded_by, is_public_response FROM feedback_submissions WHERE id = ${id}`))
      .toEqual([['RESPONDED', String(userIds.operator), '1']])
  }
  await page.close()

  // BE ログ: 本人が自分の匿名の意見に投票しても、投稿と投票のどちらの行にも利用者 ID が無い
  const [anonymousId, namedId] = cases.map((c) => c.id) as [number, number]
  await expectVote('submitter', anonymousId, true)
  expect((await unvote('submitter', anonymousId)).status()).toBe(204)
  expect(logged(new RegExp(`フィードバック投稿.*: id=${anonymousId},`))).toEqual([`フィードバック投稿（匿名）: id=${anonymousId}, scopeType=GENERAL`])
  expect(logged(new RegExp(`フィードバック投票.*feedbackId=${anonymousId}\\b`))).toEqual([
    `フィードバック投票: feedbackId=${anonymousId}`, `フィードバック投票取消: feedbackId=${anonymousId}`,
  ])
  expect(logged(new RegExp(`フィードバック投稿.*: id=${namedId},`)))
    .toEqual([`フィードバック投稿: id=${namedId}, scopeType=GENERAL, userId=${userIds.submitter}`])
})

// ─── 投票 ───────────────────────────────────────────────────────────────────
type Votable = { open: number; privateResponse: number; publicResponse: number }

/** 回答なし・非公開の回答付き・公開の回答付きの3件を用意する（いずれも匿名）。 */
async function votables(scope: Scope | null): Promise<Votable> {
  const [role, api] = scope ? (['admin', ADMIN_API] as const) : (['operator', SYSTEM_API] as const)
  const ids = {} as Votable
  for (const [key, title] of [['open', '投票 回答なし'], ['privateResponse', '投票 非公開の回答'], ['publicResponse', '投票 公開の回答']] as const) {
    ids[key] = await post(scope, title, true)
    if (key === 'open') continue
    const res = await contexts[role].request.patch(`${BE}${api}/${ids[key]}/respond`, {
      data: { adminResponse: '検討します。', isPublicResponse: key === 'publicResponse' },
    })
    expect(res.status()).toBe(200)
  }
  return ids
}

for (const [type, label, segment] of [['TEAM', 'チーム', 'teams'], ['ORGANIZATION', '組織', 'organizations']] as const) {
  test(`${label}宛ての投票: 管理者・投稿者と、公開の回答付きなら在籍者（応援者を含む）だけができる。脱退後も自分の票は取り消せる`, async ({ browserName: _ }, info) => {
    const scope = scopes[type]
    const ids = await votables(scope)

    // 在籍中に投票してから、利用者用の API で脱退する
    await expectVote('leaver', ids.publicResponse, true)
    expect((await contexts.leaver.request.delete(`${BE}/api/v1/${segment}/${scope.slug}/me`)).status()).toBe(204)
    expect(count(`memberships WHERE user_id = ${userIds.leaver} AND scope_type = '${type}' AND scope_id = ${scope.id} AND left_at IS NULL`)).toBe(0)
    // 投票済みでも 409 にならず、見えない意見と同じ 404
    await expectVote('leaver', ids.publicResponse, false)
    expect((await unvote('leaver', ids.publicResponse)).status()).toBe(204)
    expect(votesOf(ids.publicResponse)).toBe(0)
    for (const id of Object.values(ids)) {
      await expectSameAsNonexistent(await unvote('leaver', id), await unvote('leaver', NONEXISTENT_ID), 'ADMIN_FB_006', '票の無い取消')
    }

    for (const role of ['admin', 'deputy', 'submitter'] as const) {
      for (const id of Object.values(ids)) await expectVote(role, id, true)
    }
    expect(mysql(`SELECT role_kind FROM memberships WHERE user_id = ${userIds.supporter}
      AND scope_type = '${type}' AND scope_id = ${scope.id} AND left_at IS NULL`)).toEqual([['SUPPORTER']])
    for (const role of ['member', 'supporter'] as const) {
      await expectVote(role, ids.open, false)
      await expectVote(role, ids.privateResponse, false)
      await expectVote(role, ids.publicResponse, true)
    }
    for (const role of ['leaver', 'otherAdmin', 'outsider', 'operator'] as const) {
      for (const id of Object.values(ids)) await expectVote(role, id, false)
    }
    // 見える人の二重投票は 409
    const duplicate = await vote('member', ids.publicResponse)
    expect(duplicate.status()).toBe(409)

    // 投票数が管理画面に出る
    const page = await newScopedPage('admin', scope)
    await openScoped(page)
    await expect(rowOf(page, '投票 回答なし').locator('td').nth(3)).toHaveText('3')
    await expect(rowOf(page, '投票 公開の回答').locator('td').nth(3)).toHaveText('5')
    await shot(page, info, `${type}-votes`)
    expect((await unvote('member', ids.publicResponse)).status()).toBe(204)
    await openScoped(page)
    await expect(rowOf(page, '投票 公開の回答').locator('td').nth(3)).toHaveText('4')
    await page.close()
  })
}

test('運営宛ての投票: 運営と投稿者と、公開の回答付きなら誰でもできる', async ({ browserName: _ }, info) => {
  const ids = await votables(null)
  for (const role of ROLES) {
    const insider = role === 'operator' || role === 'submitter'
    await expectVote(role, ids.open, insider)
    await expectVote(role, ids.privateResponse, insider)
    await expectVote(role, ids.publicResponse, true)
  }
  const page = await contexts.operator.newPage()
  await openSystem(page)
  await expect(rowOf(page, '投票 回答なし').locator('td').nth(3)).toHaveText('2')
  await expect(rowOf(page, '投票 公開の回答').locator('td').nth(3)).toHaveText(String(ROLES.length))
  await shot(page, info, 'general-votes')
  await page.close()
})

test('同じ利用者が同時に2回投票すると、201 と 409 が1つずつで票は1件。BE ログに利用者 ID も例外も出ない', async () => {
  const id = await post(scopes.TEAM, '同時の投票', true)
  const start = backendLog().length
  for (let i = 0; i < 10; i++) {
    const responses = await Promise.all([vote('submitter', id), vote('submitter', id)])
    expect(responses.map((r) => r.status()).sort(), `${i + 1}回目`).toEqual([201, 409])
    const rejected = responses.find((r) => r.status() === 409)!
    expect(((await rejected.json()) as { error: { code: string } }).error.code).toBe('ADMIN_FB_005')
    expect(votesOf(id)).toBe(1)
    expect((await unvote('submitter', id)).status()).toBe(204)
  }
  const added = backendLog().slice(start)
  expect(added.match(new RegExp(`フィードバック投票: feedbackId=${id}\\b`, 'g'))).toHaveLength(10)
  // 一意制約違反まで進むと、MySQL の文言に「意見の番号-利用者 ID」が載る
  expect(added.split('\n').filter((line) =>
    line.includes(`${id}-${userIds.submitter}`) || /Duplicate entry|DataIntegrityViolation|uq_fv_feedback_user|Unhandled|userId=/i.test(line),
  )).toEqual([])
})

test('未ログイン: 投稿・本人の一覧・投票・取消は 401', async () => {
  const id = Number(mysql(`SELECT MAX(id) FROM feedback_submissions WHERE title LIKE '${RUN_TAG}%'`)[0]![0])
  const before = votesOf(id)
  for (const target of [id, NONEXISTENT_ID]) {
    expect((await anonymous.request.post(`${BE}${API}/${target}/votes`)).status()).toBe(401)
    expect((await anonymous.request.delete(`${BE}${API}/${target}/votes`)).status()).toBe(401)
  }
  expect((await anonymous.request.get(`${BE}${API}/me`)).status()).toBe(401)
  expect((await anonymous.request.post(`${BE}${API}`, { data: {} })).status()).toBe(401)
  expect(votesOf(id)).toBe(before)
})

// ─── 運営用の操作 ───────────────────────────────────────────────────────────
test('運営用の回答・状態変更は、チーム・組織宛ての番号では存在しない番号と同じ 404 になり、DB は変わらない', async () => {
  const requests = [
    ['respond', { adminResponse: '運営から', isPublicResponse: true }], ['status', { status: 'CLOSED' }],
  ] as const
  for (const scope of Object.values(scopes)) {
    const open = await post(scope, '運営が触れない', true)
    const responded = Number(mysql(`SELECT id FROM feedback_submissions
      WHERE title = '${RUN_TAG} 投票 公開の回答' AND scope_type = '${scope.type}'`)[0]![0])
    for (const id of [open, responded]) {
      const before = row(id)
      for (const [action, body] of requests) {
        const send = (target: number) => contexts.operator.request.patch(`${BE}${SYSTEM_API}/${target}/${action}`, { data: body })
        await expectSameAsNonexistent(await send(id), await send(NONEXISTENT_ID), 'ADMIN_FB_003', `${scope.type} ${action}`)
      }
      expect(row(id)).toEqual(before)
    }
  }
})

test('運営ダッシュボードの未対応件数のカードは DB の運営宛ての未対応と一致し、画面で1件回答すると1減る', async ({ browserName: _ }, info) => {
  const id = await post(null, '件数の確認', false)
  const before = openGeneral()
  expect(before).toBeGreaterThan(0)

  const page = await contexts.operator.newPage()
  /** 運営ダッシュボードを開き、カードの数字を DB・応答と突き合わせる。 */
  const expectCard = async (expected: number) => {
    const [res] = await Promise.all([
      page.waitForResponse((r) => new URL(r.url()).pathname === '/api/v1/system-admin/dashboard', { timeout: 60_000 }),
      page.goto('/system-admin', { waitUntil: 'domcontentloaded', timeout: 180_000 }),
    ])
    expect(((await res.json()) as { data: { openFeedbacks: number } }).data.openFeedbacks).toBe(expected)
    await expect(page.getByTestId('system-admin-feedback-kpi-count')).toHaveText(String(expected), { timeout: 60_000 })
    expect(openGeneral()).toBe(expected)
  }
  await expectCard(before)
  await page.getByTestId('system-admin-feedback-kpi').scrollIntoViewIfNeeded()
  await shot(page, info, 'dashboard-card')

  // カードから一覧へ移り、そのまま回答する
  await page.getByTestId('system-admin-feedback-kpi').getByRole('link', { name: general.kpi.open }).click()
  await page.waitForURL((url) => url.pathname === '/system-admin/feedbacks', { timeout: 60_000 })
  await expect(page.getByRole('heading', { name: general.inbox.title, exact: true })).toBeVisible({ timeout: 60_000 })
  await rowOf(page, '件数の確認').getByRole('button', { name: general.inbox.respond.title, exact: true }).click()
  const dialog = page.getByRole('dialog', { name: general.inbox.respond.title })
  await fillResponse(dialog, general.inbox.respond.publicResponse, false)
  await patched(page, id, 'respond', () => dialog.getByRole('button', { name: general.inbox.respond.submit, exact: true }).click())
  await toast(page, general.inbox.respond.success)

  await expectCard(before - 1)
  await page.close()
})

// ─── URL 直打ち ─────────────────────────────────────────────────────────────
for (const [name, role] of [
  ['在籍メンバー', 'member'], ['脱退者', 'leaver'], ['別チームの ADMIN', 'otherAdmin'], ['所属なし', 'outsider'], ['SYSTEM_ADMIN', 'operator'],
] as const) {
  test(`${name}: 管理者でないチーム・組織の一覧に URL 直打ちで入れず、一覧 API は 403`, async () => {
    for (const scope of Object.values(scopes)) {
      const page = await newScopedPage(role, scope)
      const calls: string[] = []
      page.on('request', (r) => { if (r.url().includes(ADMIN_API)) calls.push(r.url()) })
      await page.goto('/admin/feedbacks', { waitUntil: 'domcontentloaded', timeout: 180_000 })
      await page.waitForURL((url) => /^\/(dashboard|admin|system-admin)\/?$/.test(url.pathname), { timeout: 60_000 })
      await expect(page.getByRole('heading', { name: fb.title!, exact: true })).toHaveCount(0)
      expect(calls).toEqual([])
      await page.close()
      const list = await contexts[role].request.get(`${BE}${ADMIN_API}?scopeType=${scope.type}&scopeId=${scope.id}`)
      expect(list.status()).toBe(403)
    }
  })
}

for (const [name, role] of [['チーム・組織の ADMIN', 'admin'], ['投稿者', 'submitter'], ['未ログイン', null]] as const) {
  test(`${name}: 運営の目安箱に URL 直打ちで入れず、API も拒否される`, async () => {
    const context = role ? contexts[role] : anonymous
    const page = await context.newPage()
    await page.goto('/system-admin/feedbacks', { waitUntil: 'domcontentloaded', timeout: 180_000 })
    await page.waitForURL(role ? /\/dashboard/ : /\/login/, { timeout: 60_000 })
    await expect(page.getByRole('heading', { name: general.inbox.title, exact: true })).toHaveCount(0)
    await page.close()

    const expected = role ? 403 : 401
    const id = Number(mysql(`SELECT id FROM feedback_submissions WHERE title = '${RUN_TAG} 投票 回答なし' AND scope_type = 'GENERAL'`)[0]![0])
    const before = row(id)
    expect((await context.request.get(`${BE}${SYSTEM_API}`)).status()).toBe(expected)
    const patch = await context.request.patch(`${BE}${SYSTEM_API}/${id}/status`, { data: { status: 'CLOSED' } })
    expect(patch.status()).toBe(expected)
    expect(row(id)).toEqual(before)
  })
}
