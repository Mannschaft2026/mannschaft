/**
 * 異議申立て・フィードバック管理画面の FE/BE 契約 — 実機 E2E
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる（操作と確認は画面。API は前提データ・認可の確認だけに使う）。
 *   - /admin/appeals: 通報番号・申請者名・理由・作成日の表示、状態の絞り込み、ページ送り、退会者の表示、承認・却下
 *   - /admin/feedbacks: 「未対応」の絞り込みと状態変更、ページ送り、チーム・組織の両スコープ
 *   - /system-admin/feedbacks: 状態の選択肢と「未対応」の絞り込み
 *   - ロール横断: 一般・チーム ADMIN・別チームの ADMIN・SYSTEM_ADMIN・未ログイン
 *
 * 異議申立ては作成する API が無いので、検証用 DB へ SQL で入れる。フィードバックは API・画面で投稿するが、
 * 削除する API が無いので後始末は SQL で行う。どちらも消すのは RUN_TAG の付いた自分の行だけ。
 *
 * 実行（DB は検証専用のコンテナを指すこと）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   E2E_MYSQL_CONTAINER=<コンテナ名> E2E_MYSQL_USER=<user> E2E_MYSQL_PASSWORD=<password> \
 *   npx playwright test tests/e2e/real/admin-appeals-feedbacks-contract.real.spec.ts \
 *     -c playwright-real.config.ts --project chromium-real
 */
import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { expect, test, type BrowserContext, type Page, type Response } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'
import { BE, OPERATOR, PASSWORD, messages, shot } from './helpers/admin-i18n'

test.describe.configure({ mode: 'serial' })
test.setTimeout(240_000)

const RUN_TAG = `appeal-fb-${randomUUID().slice(0, 8)}`
const PAGE_SIZE = 20
const APPEALS_API = '/api/v1/system-admin/appeals'
const FEEDBACKS_API = '/api/v1/admin/feedbacks'
const GENERAL_API = '/api/v1/system-admin/feedbacks'

const ACCOUNTS = {
  operator: OPERATOR,
  /** FC東京U-18 と 東京FA の ADMIN */
  teamAdmin: 'e2e-dummy-1@test.mannschaft.local',
  /** FC東京U-18 の MEMBER */
  member: 'e2e-user@test.mannschaft.local',
  /** FC東京U-15 だけの ADMIN（FC東京U-18 には属さない） */
  otherTeamAdmin: 'e2e-dummy-6@test.mannschaft.local',
} as const
type Role = keyof typeof ACCOUNTS

const support = messages('ja', 'admin_support')
const ap = support.appeals!
const fb = support.feedbacks!
const general = messages('ja', 'feedback') as unknown as {
  nav_tooltip: string
  submit: { title: string; success: string }
  status: Record<string, string>
  inbox: { title: string; filter: { all: string }; statusChange: { success: string } }
}

// ─── DB（前提データの投入・期待値の取得・後始末） ─────────────────────────────
const MYSQL_CONTAINER = process.env.E2E_MYSQL_CONTAINER ?? ''
const MYSQL_USER = process.env.E2E_MYSQL_USER ?? ''
const MYSQL_PASSWORD = process.env.E2E_MYSQL_PASSWORD ?? ''

function mysql(sql: string): string[][] {
  if (!MYSQL_CONTAINER || !MYSQL_USER || !MYSQL_PASSWORD) {
    throw new Error('E2E_MYSQL_CONTAINER / E2E_MYSQL_USER / E2E_MYSQL_PASSWORD（検証専用 DB）が必要です')
  }
  const out = execFileSync(
    'docker',
    [
      'exec', '-i', '-e', 'MYSQL_PWD', MYSQL_CONTAINER, 'mysql', `-u${MYSQL_USER}`,
      '--default-character-set=utf8mb4', '--batch', '--skip-column-names', process.env.E2E_MYSQL_DATABASE ?? 'mannschaft',
    ],
    { input: sql, encoding: 'utf8', env: { ...process.env, MYSQL_PWD: MYSQL_PASSWORD }, stdio: ['pipe', 'pipe', 'pipe'] },
  )
  return out.trim() === '' ? [] : out.trimEnd().split('\n').map((line) => line.split('\t'))
}
const ids = (sql: string) => mysql(sql).map((row) => row[0]!)

type AppealStatus = 'INVITED' | 'PENDING' | 'ACCEPTED' | 'REJECTED'
type Appeal = { id: string; reportId: string }

/** 通報の対象（実在しない投稿）。同じ対象への通報は1人1件なので、行ごとに変える */
let reportTargetId = Date.now()

/** 通報・対応・異議申立てを1組作る。createdAt は UTC（DB の基準）。 */
function insertAppeal(row: { userId: number; status: AppealStatus; reason: string | null; createdAt: string }): Appeal {
  const reason = row.reason === null ? 'NULL' : `'${row.reason}'`
  const reviewed = row.status === 'ACCEPTED' || row.status === 'REJECTED'
  const [result] = mysql(`
    INSERT INTO content_reports (target_type, target_id, reported_by, scope_type, scope_id, target_user_id, reason, description)
      VALUES ('TIMELINE_POST', ${reportTargetId++}, ${userIds.member}, 'TEAM', ${team.id}, ${row.userId}, 'HARASSMENT', '${RUN_TAG}');
    SET @report = LAST_INSERT_ID();
    INSERT INTO report_actions (report_id, action_type, action_by, note)
      VALUES (@report, 'WARNING', ${userIds.operator}, '${RUN_TAG}');
    INSERT INTO moderation_appeals (user_id, report_id, action_id, appeal_token, appeal_token_expires_at, appeal_reason,
        status, reviewed_by, reviewed_at, created_at, updated_at)
      VALUES (${row.userId}, @report, LAST_INSERT_ID(), '${RUN_TAG}-${randomUUID()}', '${row.createdAt}' + INTERVAL 7 DAY, ${reason},
        '${row.status}', ${reviewed ? userIds.operator : 'NULL'}, ${reviewed ? `'${row.createdAt}'` : 'NULL'},
        '${row.createdAt}', '${row.createdAt}');
    SELECT LAST_INSERT_ID(), @report;`)
  return { id: result![0]!, reportId: result![1]! }
}

function cleanup(): void {
  mysql(`
    DELETE FROM moderation_appeals WHERE appeal_token LIKE '${RUN_TAG}-%';
    DELETE FROM report_actions WHERE note = '${RUN_TAG}';
    DELETE FROM content_reports WHERE description = '${RUN_TAG}';
    DELETE FROM feedback_submissions WHERE title LIKE '${RUN_TAG}%';
    DELETE FROM users WHERE display_name = '${WITHDRAWN_NAME}' AND deleted_at IS NOT NULL;`)
}

// ─── 前提 ───────────────────────────────────────────────────────────────────
const contexts = {} as Record<Role, BrowserContext>
let anonymous: BrowserContext
const userIds = {} as Record<Role, number>
let applicant: { id: number; name: string }
let withdrawnUserId: number
const WITHDRAWN_NAME = `退会${RUN_TAG}`
/** 物理削除済みを表す、users に存在しない ID */
const PURGED_USER_ID = 987_654_321
type Scope = { type: 'team' | 'organization'; id: number; name: string }
let team: Scope
let organization: Scope

const REASON = `${RUN_TAG} 規約に反する投稿ではないため、警告の取り消しを求めます。`
// 既存の行より必ず上に来るよう、未来の時刻にする。UTC 15:30 は JST では翌日 00:30。
const TARGET_CREATED_AT_UTC = '2037-12-20 15:30:00'
const TARGET_CREATED_AT_JST = '2037/12/21 00:30'
const appeals = {} as Record<AppealStatus | 'withdrawn' | 'purged', Appeal>

test.beforeAll(async ({ browser }) => {
  mysql('SELECT 1')
  const options = { baseURL: process.env.BASE_URL, locale: 'ja-JP', timezoneId: 'Asia/Tokyo', storageState: { cookies: [], origins: [] } }
  for (const role of Object.keys(ACCOUNTS) as Role[]) {
    contexts[role] = await browser.newContext(options)
    const page = await contexts[role].newPage()
    await loginViaApi(page, { email: ACCOUNTS[role], password: PASSWORD }, { apiBaseUrl: BE })
    const me = (await (await page.request.get(`${BE}/api/v1/users/me`)).json()) as { data: { id: number } }
    userIds[role] = me.data.id
    await page.close()
  }
  anonymous = await browser.newContext(options)

  const mine = async (path: string) => {
    const res = await contexts.teamAdmin.request.get(`${BE}/api/v1/me/${path}`)
    expect(res.ok()).toBe(true)
    return ((await res.json()) as { data: { id: number; name: string; role: string }[] }).data.find((s) => s.role === 'ADMIN')!
  }
  const t = await mine('teams')
  const o = await mine('organizations')
  team = { type: 'team', id: t.id, name: t.name }
  organization = { type: 'organization', id: o.id, name: o.name }

  // 申請者は、ログインに使わない実在の利用者
  const [row] = mysql(
    `SELECT id, display_name FROM users WHERE deleted_at IS NULL AND display_name IS NOT NULL
      AND id NOT IN (${Object.values(userIds).join(',')}) ORDER BY id DESC LIMIT 1`,
  )
  applicant = { id: Number(row![0]), name: row![1]! }
  // 退会者: 申請者と同じ形の行を deleted_at 付きで作る（ログインはさせない）
  withdrawnUserId = Number(
    mysql(`
      INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, is_searchable,
          encryption_key_version, locale, timezone, status, reporting_restricted, created_at, updated_at, deleted_at)
        SELECT email_ciphertext, SHA2('${RUN_TAG}', 256), last_name, first_name, '${WITHDRAWN_NAME}', 0,
          encryption_key_version, locale, timezone, status, 0, created_at, updated_at, UTC_TIMESTAMP()
        FROM users WHERE id = ${applicant.id};
      SELECT LAST_INSERT_ID();`)[0]![0],
  )

  appeals.PENDING = insertAppeal({ userId: applicant.id, status: 'PENDING', reason: REASON, createdAt: TARGET_CREATED_AT_UTC })
  appeals.INVITED = insertAppeal({ userId: applicant.id, status: 'INVITED', reason: null, createdAt: '2037-12-20 15:29:00' })
  appeals.ACCEPTED = insertAppeal({ userId: applicant.id, status: 'ACCEPTED', reason: `${RUN_TAG} 承認済み`, createdAt: '2037-12-20 15:28:00' })
  appeals.REJECTED = insertAppeal({ userId: applicant.id, status: 'REJECTED', reason: `${RUN_TAG} 却下済み`, createdAt: '2037-12-20 15:27:00' })
  appeals.withdrawn = insertAppeal({ userId: withdrawnUserId, status: 'PENDING', reason: `${RUN_TAG} 退会前の申立て`, createdAt: '2037-12-20 15:26:00' })
  appeals.purged = insertAppeal({ userId: PURGED_USER_ID, status: 'PENDING', reason: `${RUN_TAG} 削除済み`, createdAt: '2037-12-20 15:25:00' })
  // ページの境目をまたぐ同時刻の行
  for (let i = 0; i < 22; i++) {
    insertAppeal({ userId: applicant.id, status: 'PENDING', reason: `${RUN_TAG} 同時刻 ${i}`, createdAt: '2037-12-20 14:00:00' })
  }
})

test.afterAll(async () => {
  for (const context of [...Object.values(contexts), anonymous]) await context?.close()
  if (MYSQL_CONTAINER) cleanup()
})

// ─── 画面の操作 ─────────────────────────────────────────────────────────────
const rows = (page: Page) => page.locator('main tbody tr:not(.p-datatable-empty-message)')
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
const listed = (page: Page, api: string) =>
  page.waitForResponse((r) => new URL(r.url()).pathname === api && r.request().method() === 'GET', { timeout: 60_000 })
const query = (res: Response) => new URL(res.url()).searchParams

async function openPage(page: Page, path: string, api: string, title: string): Promise<Response> {
  const [res] = await Promise.all([
    listed(page, api),
    page.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 }),
  ])
  await waitForHydration(page)
  await expect(page.getByRole('heading', { name: title, exact: true })).toBeVisible({ timeout: 60_000 })
  expect(res.status()).toBe(200)
  await expect(page.locator('main .p-datatable-mask')).toHaveCount(0)
  return res
}

/** 絞り込みの選択肢を選び、その一覧の応答を返す。 */
async function filterBy(page: Page, label: string, api: string): Promise<Response> {
  await page.locator('main .p-select').first().click()
  const [res] = await Promise.all([listed(page, api), page.getByRole('option', { name: label, exact: true }).click()])
  await expect(page.locator('main .p-datatable-mask')).toHaveCount(0)
  return res
}

async function turnPage(page: Page, button: 'next' | 'prev' | 'last', api: string): Promise<Response> {
  const [res] = await Promise.all([listed(page, api), page.locator(`main .p-paginator-${button}`).click()])
  await expect(page.locator('main .p-datatable-mask')).toHaveCount(0)
  return res
}

const currentPage = (page: Page) => page.locator('main .p-paginator-page-selected')
const appealRow = (page: Page, appeal: Appeal) =>
  rows(page).filter({ has: page.locator('td:first-child').getByText(appeal.id, { exact: true }) })
const shownAppealIds = (page: Page) => rows(page).locator('td:first-child').allInnerTexts()
/** 画面と同じ並びの ID を DB から取る。 */
const appealIds = (where: string, offset = 0) =>
  ids(`SELECT id FROM moderation_appeals WHERE ${where} ORDER BY created_at DESC, id DESC LIMIT ${PAGE_SIZE} OFFSET ${offset}`)

/** 選択中のスコープを固定してページを開く。 */
async function newScopedPage(role: Role, scope: Scope): Promise<Page> {
  const page = await contexts[role].newPage()
  await page.addInitScript(
    (s) => localStorage.setItem('currentScope', JSON.stringify({ type: s.type, id: String(s.id), name: s.name })),
    scope,
  )
  return page
}

// ─── 異議申立て（SYSTEM_ADMIN） ──────────────────────────────────────────────
test('異議申立て: 通報番号・申請者名・理由・作成日が一覧と審査ダイアログに出る', async ({ browserName: _ }, info) => {
  const page = await contexts.operator.newPage()
  await openPage(page, '/admin/appeals', APPEALS_API, ap.title!)
  const reportRef = ap.report_ref!.replace('{id}', appeals.PENDING.reportId)
  const cells = appealRow(page, appeals.PENDING).locator('td')
  await expect(cells.nth(1)).toHaveText(reportRef)
  await expect(cells.nth(2)).toHaveText(new RegExp(`^${applicant.name}\\s*\\(ID: ${applicant.id}\\)$`))
  await expect(cells.nth(3)).toHaveText(REASON)
  await expect(cells.nth(4)).toHaveText(ap.pending!)
  await expect(cells.nth(5)).toHaveText(TARGET_CREATED_AT_JST)
  await shot(page, info, 'appeals')

  for (const [button, title] of [[ap.accept!, ap.dialog_accept_title!], [ap.reject!, ap.dialog_reject_title!]] as const) {
    await cells.nth(6).getByRole('button', { name: button, exact: true }).click()
    const dialog = page.getByRole('dialog', { name: title })
    await expect(dialog).toContainText(reportRef)
    await expect(dialog).toContainText(applicant.name)
    await expect(dialog.getByText(REASON, { exact: true })).toBeVisible()
    await shot(page, info, `appeal-dialog-${button}`)
    await dialog.getByRole('button', { name: 'キャンセル', exact: true }).click()
    await expect(dialog).toBeHidden()
  }
  await page.close()
})

test('異議申立て: 4つの状態それぞれで該当する行だけになり、申立て待ちには審査ボタンが無い', async () => {
  const page = await contexts.operator.newPage()
  await openPage(page, '/admin/appeals', APPEALS_API, ap.title!)
  for (const [status, label] of [
    ['INVITED', ap.invited!], ['PENDING', ap.pending!], ['ACCEPTED', ap.accepted!], ['REJECTED', ap.rejected!],
  ] as const) {
    const res = await filterBy(page, label, APPEALS_API)
    expect(res.status()).toBe(200)
    expect(query(res).get('status')).toBe(status)
    await expect.poll(() => shownAppealIds(page)).toEqual(appealIds(`status = '${status}'`))
    expect([...new Set(await rows(page).locator('td:nth-child(5)').allInnerTexts())]).toEqual([label])
    await expect(appealRow(page, appeals[status])).toHaveCount(1)
    // 審査できるのは未対応だけ
    await expect(rows(page).locator('td:last-child button')).toHaveCount(status === 'PENDING' ? PAGE_SIZE * 2 : 0)
  }
  // 「すべて」へ戻すと状態の指定が消え、申立て待ちも含めて出る
  const all = await filterBy(page, ap.all!, APPEALS_API)
  expect(query(all).has('status')).toBe(false)
  await expect(appealRow(page, appeals.INVITED)).toHaveCount(1)
  await page.close()
})

test('異議申立て: 2ページ目が1ページ目と重複・欠落せず、絞り込みで1ページ目に戻る', async () => {
  const page = await contexts.operator.newPage()
  await openPage(page, '/admin/appeals', APPEALS_API, ap.title!)
  const first = await shownAppealIds(page)
  expect(first).toEqual(appealIds('TRUE'))
  const res = await turnPage(page, 'next', APPEALS_API)
  expect(query(res).get('page')).toBe('1')
  await expect(currentPage(page)).toHaveText('2')
  await expect.poll(() => shownAppealIds(page)).toEqual(appealIds('TRUE', PAGE_SIZE))
  const seen = [...first, ...(await shownAppealIds(page))]
  expect(new Set(seen).size).toBe(seen.length)
  // 自分の28件がすべて2ページ以内に1回ずつ出る（同時刻の22件は境目をまたぐ）
  const own = ids(`SELECT id FROM moderation_appeals WHERE appeal_token LIKE '${RUN_TAG}-%'`)
  expect(own).toHaveLength(28)
  expect(own.filter((id) => !seen.includes(id))).toEqual([])

  const filtered = await filterBy(page, ap.pending!, APPEALS_API)
  expect(query(filtered).get('page')).toBe('0')
  await expect(currentPage(page)).toHaveText('1')
  await expect(appealRow(page, appeals.PENDING)).toHaveCount(1)
  await page.close()
})

test('異議申立て: 退会・削除済みの申請者は「退会済みユーザー」と出て、一覧は壊れない', async ({ browserName: _ }, info) => {
  const page = await contexts.operator.newPage()
  await openPage(page, '/admin/appeals', APPEALS_API, ap.title!)
  await expect(rows(page)).toHaveCount(PAGE_SIZE)
  for (const [appeal, userId] of [[appeals.withdrawn, withdrawnUserId], [appeals.purged, PURGED_USER_ID]] as const) {
    await expect(appealRow(page, appeal).locator('td').nth(2)).toHaveText(new RegExp(`^退会済みユーザー\\s*\\(ID: ${userId}\\)$`))
  }
  await expect(page.locator('main')).not.toContainText(WITHDRAWN_NAME)
  await appealRow(page, appeals.withdrawn).getByRole('button', { name: ap.accept!, exact: true }).click()
  await expect(page.getByRole('dialog', { name: ap.dialog_accept_title! })).toContainText('退会済みユーザー')
  await shot(page, info, 'appeal-dialog-withdrawn')
  await page.close()
})

/** 一覧の審査ボタンからダイアログを開き、コメントを付けて確定する。 */
async function review(page: Page, appeal: Appeal, decision: 'accept' | 'reject', note: string): Promise<void> {
  await appealRow(page, appeal).getByRole('button', { name: ap[decision]!, exact: true }).click()
  const dialog = page.getByRole('dialog', { name: ap[`dialog_${decision}_title`]! })
  await dialog.locator('textarea').fill(note)
  const patched = page.waitForResponse((r) => r.url().endsWith(`${APPEALS_API}/${appeal.id}/review`))
  await dialog.getByRole('button', { name: ap[`${decision}_submit`]!, exact: true }).click()
  expect((await patched).status()).toBe(200)
  await toast(page, ap[`${decision}_done`]!)
  await expect(dialog).toBeHidden()
}

test('異議申立て: 画面から承認・却下でき、再読込しても反映されている', async () => {
  const page = await contexts.operator.newPage()
  await openPage(page, '/admin/appeals', APPEALS_API, ap.title!)
  const note = `${RUN_TAG} 審査コメント`
  await review(page, appeals.PENDING, 'accept', note)
  await review(page, appeals.withdrawn, 'reject', note)
  await openPage(page, '/admin/appeals', APPEALS_API, ap.title!)
  for (const [appeal, label, status] of [
    [appeals.PENDING, ap.accepted!, 'ACCEPTED'], [appeals.withdrawn, ap.rejected!, 'REJECTED'],
  ] as const) {
    await expect(appealRow(page, appeal).locator('td').nth(4)).toHaveText(label)
    await expect(appealRow(page, appeal).locator('td').nth(6)).toHaveText(ap.handled!)
    expect(mysql(`SELECT status, reviewed_by, review_note FROM moderation_appeals WHERE id = ${appeal.id}`))
      .toEqual([[status, String(userIds.operator), note]])
  }
  await page.close()
})

test('異議申立て: 未対応で絞り、最後のページの最後の1件を審査すると前のページへ戻る', async () => {
  // 未対応が「20の倍数+1」件になるまで最も古い行を足し、最後のページを自分の1件だけにする
  const pendingCount = () => Number(ids(`SELECT COUNT(*) FROM moderation_appeals WHERE status = 'PENDING'`)[0])
  let last: Appeal
  do {
    last = insertAppeal({ userId: applicant.id, status: 'PENDING', reason: `${RUN_TAG} 最後`, createdAt: '2000-01-01 00:00:00' })
  } while (pendingCount() % PAGE_SIZE !== 1)
  // 同時刻は id の降順なので、最後の行は最初に足した行
  last.id = ids(`SELECT id FROM moderation_appeals WHERE status = 'PENDING' ORDER BY created_at, id LIMIT 1`)[0]!
  const lastPage = Math.ceil(pendingCount() / PAGE_SIZE)

  const page = await contexts.operator.newPage()
  await openPage(page, '/admin/appeals', APPEALS_API, ap.title!)
  await filterBy(page, ap.pending!, APPEALS_API)
  await turnPage(page, 'last', APPEALS_API)
  await expect(currentPage(page)).toHaveText(String(lastPage))
  await expect.poll(() => shownAppealIds(page)).toEqual([last.id])

  await review(page, last, 'accept', '')
  await expect(currentPage(page)).toHaveText(String(lastPage - 1))
  await expect.poll(() => shownAppealIds(page)).toEqual(appealIds(`status = 'PENDING'`, (lastPage - 2) * PAGE_SIZE))
  await expect(rows(page)).toHaveCount(PAGE_SIZE)
  await page.close()
})

// ─── フィードバック（チーム・組織の ADMIN） ───────────────────────────────────
async function postFeedback(role: Role, scope: Scope, title: string): Promise<number> {
  const res = await contexts[role].request.post(`${BE}/api/v1/feedbacks`, {
    data: {
      scopeType: scope.type.toUpperCase(), scopeId: scope.id, category: 'IMPROVEMENT', title,
      body: '練習の予定をもう少し早く知りたいです。', isAnonymous: false,
    },
  })
  expect(res.status(), await res.text()).toBe(201)
  return ((await res.json()) as { data: { id: number } }).data.id
}
const feedbackRow = (page: Page, title: string) =>
  rows(page).filter({ has: page.locator('td:nth-child(2)').getByText(title, { exact: true }) })
const feedbackTitles = (where: string, offset = 0) =>
  ids(`SELECT title FROM feedback_submissions WHERE ${where} ORDER BY created_at DESC, id DESC LIMIT ${PAGE_SIZE} OFFSET ${offset}`)

/** 状態変更ダイアログを開き、初期値を確かめてから変更する。 */
async function changeStatus(page: Page, title: string, from: string, to: string, onDialog?: () => Promise<void>): Promise<void> {
  await feedbackRow(page, title).getByRole('button', { name: 'ステータス', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: fb.status_dialog_title! })
  await expect(dialog.locator('.p-select-label')).toHaveText(from)
  await onDialog?.()
  await dialog.locator('.p-select').click()
  await expect(page.getByRole('option')).toHaveText(
    [fb.status_open!, fb.status_in_progress!, fb.status_responded!, fb.status_closed!],
  )
  await page.getByRole('option', { name: to, exact: true }).click()
  const patched = page.waitForResponse((r) => /\/admin\/feedbacks\/\d+\/status$/.test(r.url()) && r.request().method() === 'PATCH')
  await dialog.getByRole('button', { name: fb.change_submit!, exact: true }).click()
  expect((await patched).status()).toBe(200)
  await toast(page, fb.status_changed!)
  await expect(dialog).toBeHidden()
}

let teamFeedbackId: number

test('フィードバック（チーム）: 未対応で絞り込み、対応中へ変えて未対応へ戻せる', async ({ browserName: _ }, info) => {
  const title = `${RUN_TAG} 予定の連絡`
  teamFeedbackId = await postFeedback('member', team, title)
  const page = await newScopedPage('teamAdmin', team)
  await openPage(page, '/admin/feedbacks', FEEDBACKS_API, fb.title!)
  await shot(page, info, 'feedbacks')

  const open = await filterBy(page, fb.status_open!, FEEDBACKS_API)
  expect(open.status()).toBe(200)
  expect(query(open).get('status')).toBe('OPEN')
  await expect(feedbackRow(page, title)).toContainText(fb.status_open!)
  expect([...new Set(await rows(page).locator('td:nth-child(3)').allInnerTexts())]).toEqual([fb.status_open!])

  await changeStatus(page, title, fb.status_open!, fb.status_in_progress!, () => shot(page, info, 'feedback-status-dialog'))
  // 未対応の絞り込みから外れる
  await expect(feedbackRow(page, title)).toHaveCount(0)
  const inProgress = await filterBy(page, fb.status_in_progress!, FEEDBACKS_API)
  expect(inProgress.status()).toBe(200)
  await expect(feedbackRow(page, title)).toContainText(fb.status_in_progress!)

  await openPage(page, '/admin/feedbacks', FEEDBACKS_API, fb.title!)
  await changeStatus(page, title, fb.status_in_progress!, fb.status_open!)
  await openPage(page, '/admin/feedbacks', FEEDBACKS_API, fb.title!)
  await expect(feedbackRow(page, title)).toContainText(fb.status_open!)
  await page.close()
})

test('フィードバック（チーム）: 21件目以降へページ送りでき、重複・欠落しない', async () => {
  for (let i = 0; i < 21; i++) await postFeedback('member', team, `${RUN_TAG} 連投 ${i}`)
  const scoped = `scope_type = 'TEAM' AND scope_id = ${team.id}`
  const page = await newScopedPage('teamAdmin', team)
  await openPage(page, '/admin/feedbacks', FEEDBACKS_API, fb.title!)
  const titles = () => rows(page).locator('td:nth-child(2)').allInnerTexts()
  const first = await titles()
  expect(first).toEqual(feedbackTitles(scoped))
  await turnPage(page, 'next', FEEDBACKS_API)
  await expect(currentPage(page)).toHaveText('2')
  await expect.poll(titles).toEqual(feedbackTitles(scoped, PAGE_SIZE))
  const seen = [...first, ...(await titles())].filter((t) => t.startsWith(RUN_TAG))
  expect(seen).toHaveLength(22)
  expect(new Set(seen).size).toBe(22)
  // 絞り込みで1ページ目へ戻る
  const filtered = await filterBy(page, fb.status_open!, FEEDBACKS_API)
  expect(query(filtered).get('page')).toBe('0')
  await expect(currentPage(page)).toHaveText('1')
  await page.close()
})

test('フィードバック（組織）: 一覧と未対応の絞り込みが通り、チームの分は混ざらない', async () => {
  const title = `${RUN_TAG} 組織あて`
  await postFeedback('teamAdmin', organization, title)
  const page = await newScopedPage('teamAdmin', organization)
  const all = await openPage(page, '/admin/feedbacks', FEEDBACKS_API, fb.title!)
  expect(query(all).get('scopeType')).toBe('ORGANIZATION')
  await expect(feedbackRow(page, title)).toHaveCount(1)
  await expect(rows(page).filter({ hasText: `${RUN_TAG} 連投` })).toHaveCount(0)
  const open = await filterBy(page, fb.status_open!, FEEDBACKS_API)
  expect(open.status()).toBe(200)
  await expect(feedbackRow(page, title)).toContainText(fb.status_open!)
  await page.close()
})

// ─── 目安箱（SYSTEM_ADMIN） ──────────────────────────────────────────────────
test('目安箱: 画面から投稿した意見を SYSTEM_ADMIN が「未対応」で絞り込める。「新規」の選択肢は無い', async ({ browserName: _ }, info) => {
  const title = `${RUN_TAG} 運営あて`
  const poster = await contexts.member.newPage()
  await poster.goto('/dashboard', { waitUntil: 'domcontentloaded', timeout: 180_000 })
  await waitForHydration(poster)
  await poster.getByRole('button', { name: general.nav_tooltip, exact: true }).first().click()
  const form = poster.getByRole('dialog', { name: general.submit.title })
  await form.locator('.p-select').click()
  await poster.getByRole('option').first().click()
  await form.locator('input[type="text"]').fill(title)
  await form.locator('textarea').fill('使い方の説明を増やしてほしいです。')
  await form.getByRole('button', { name: '送信', exact: true }).click()
  await toast(poster, general.submit.success)
  await poster.close()

  const page = await contexts.operator.newPage()
  await openPage(page, '/system-admin/feedbacks', GENERAL_API, general.inbox.title)
  await page.locator('main .p-select').first().click()
  await expect(page.getByRole('option')).toHaveText([
    general.inbox.filter.all, general.status.OPEN!, general.status.IN_PROGRESS!, general.status.RESPONDED!, general.status.CLOSED!,
  ])
  await page.keyboard.press('Escape')
  await expect(page.locator('.p-select-overlay')).toHaveCount(0)
  const res = await filterBy(page, general.status.OPEN!, GENERAL_API)
  expect(res.status()).toBe(200)
  expect(query(res).get('status')).toBe('OPEN')
  const row = rows(page).filter({ hasText: title })
  await expect(row.locator('.p-select-label')).toHaveText(general.status.OPEN!)
  await shot(page, info, 'general-feedbacks')

  // 行の選択肢から対応中へ変えると、未対応の絞り込みから外れる
  await row.locator('.p-select').click()
  await page.getByRole('option', { name: general.status.IN_PROGRESS!, exact: true }).click()
  await toast(page, general.inbox.statusChange.success)
  await expect(row).toHaveCount(0)
  expect(ids(`SELECT status FROM feedback_submissions WHERE title = '${title}'`)).toEqual(['IN_PROGRESS'])
  await page.close()
})

// ─── ロール横断 ─────────────────────────────────────────────────────────────
for (const [name, role] of [['一般利用者', 'member'], ['チーム ADMIN', 'teamAdmin'], ['未ログイン', null]] as const) {
  test(`${name}: SYSTEM_ADMIN の画面に URL 直打ちで入れず、API も拒否される`, async () => {
    const context = role ? contexts[role] : anonymous
    const page = await context.newPage()
    const calls: string[] = []
    page.on('request', (r) => {
      if (/\/api\/v1\/system-admin\/(appeals|feedbacks)/.test(r.url())) calls.push(r.url())
    })
    for (const [path, title] of [['/admin/appeals', ap.title!], ['/system-admin/feedbacks', general.inbox.title]] as const) {
      await page.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
      await page.waitForURL(role ? /\/dashboard/ : /\/login/, { timeout: 60_000 })
      if (role) await expect(page.getByText('管理者権限が必要です', { exact: true }).first()).toBeVisible({ timeout: 30_000 })
      await expect(page.getByRole('heading', { name: title, exact: true })).toHaveCount(0)
    }
    expect(calls).toEqual([])

    const expected = role ? 403 : 401
    expect((await context.request.get(`${BE}${APPEALS_API}?status=PENDING`)).status()).toBe(expected)
    expect((await context.request.get(`${BE}${GENERAL_API}`)).status()).toBe(expected)
    const patch = await context.request.patch(`${BE}${APPEALS_API}/${appeals.purged.id}/review`, {
      data: { status: 'ACCEPTED', reviewNote: 'x' },
    })
    expect(patch.status()).toBe(expected)
    expect(ids(`SELECT status FROM moderation_appeals WHERE id = ${appeals.purged.id}`)).toEqual(['PENDING'])
    await page.close()
  })
}

for (const [name, role] of [
  ['別チームの ADMIN', 'otherTeamAdmin'], ['SYSTEM_ADMIN', 'operator'], ['チームの MEMBER', 'member'],
] as const) {
  test(`${name}: 権限の無いチームのフィードバックに URL 直打ちで入れず、API も拒否される`, async () => {
    const page = await newScopedPage(role, team)
    const calls: string[] = []
    page.on('request', (r) => { if (r.url().includes(FEEDBACKS_API)) calls.push(r.url()) })
    await page.goto('/admin/feedbacks', { waitUntil: 'domcontentloaded', timeout: 180_000 })
    await page.waitForURL(/\/(dashboard|admin|system-admin)(\/?$|\?)/, { timeout: 60_000 })
    await expect(page.getByRole('heading', { name: fb.title!, exact: true })).toHaveCount(0)
    expect(calls).toEqual([])

    const request = contexts[role].request
    const list = await request.get(`${BE}${FEEDBACKS_API}?scopeType=TEAM&scopeId=${team.id}&status=OPEN&page=0&size=20`)
    expect(list.status()).toBe(403)
    // ID を知っていても変更できない（存在を隠す 404）
    const patch = await request.patch(`${BE}${FEEDBACKS_API}/${teamFeedbackId}/status`, { data: { status: 'CLOSED' } })
    expect(patch.status()).toBe(404)
    expect(ids(`SELECT status FROM feedback_submissions WHERE id = ${teamFeedbackId}`)).toEqual(['OPEN'])
    await page.close()
  })
}

test('未ログイン: フィードバック管理は /login へ送られ、API は 401', async () => {
  const page = await anonymous.newPage()
  await page.goto('/admin/feedbacks', { waitUntil: 'domcontentloaded', timeout: 180_000 })
  await page.waitForURL(/\/login/, { timeout: 60_000 })
  expect((await anonymous.request.get(`${BE}${FEEDBACKS_API}?scopeType=TEAM&scopeId=${team.id}`)).status()).toBe(401)
  await page.close()
})
