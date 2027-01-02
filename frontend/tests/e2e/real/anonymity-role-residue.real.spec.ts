/**
 * サポート閲覧中の匿名の保護と、非公開チームの元管理者の目安箱 — 実機 E2E（CMP-261228-0549）
 *
 * API モックなし。実 BE・実 FE・実ブラウザ・実 MySQL で次を確かめる。
 *   - 運営が申請 → 本人が許可 → 閲覧開始、を画面で通す。閲覧中は、目安箱の自分の投稿と匿名アンケートの自分の回答が
 *     403 になり、ブラウザが受け取るどの応答にも匿名で書いた本文が載らない。記名アンケートは従来どおり
 *   - 閲覧中の匿名アンケートは、詳細・結果・回答者一覧の応答が、回答済みの人・未回答の人のどちらを見ていても同じ。
 *     作成者（チームの管理者）を見ていても結果と回答者一覧は 403。画面は、答えたかどうかによらず伏せている説明だけを出し、
 *     拒否される API を呼ばない。本人のログインと記名アンケートは従来どおり
 *   - 閲覧中の投票は、投稿者本人として見ていても別人として見ていても同じ 403
 *   - 本人のログインでは、投稿一覧も匿名アンケートの回答も従来どおり
 *   - 非公開チームで在籍を失いロールだけが残った元管理者は、目安箱では部外者と同じ（一覧 403・番号指定は不在と同じ 404・DB 不変）
 *   - 在籍中の管理者と、公開チーム・組織の管理者（元管理者を含む）は従来どおり。それ以外の人は入れない
 *
 * 画面が無いので API を直接呼ぶもの: 目安箱の自分の投稿一覧、投票、チーム・組織宛ての投稿。
 * 前提（在籍・ロール・公開範囲）は検証用 DB へ SQL で作る。元管理者の状態を作る画面操作が無いため。
 * 後始末は自分が足した行と、変えた公開範囲だけを戻す。登録した利用者3人は論理削除にし、サポート閲覧の記録は残す。
 *
 * 実行例（検証専用の BE・FE・DB で）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   E2E_MYSQL_CONTAINER=<コンテナ名> E2E_MYSQL_USER=<user> E2E_MYSQL_PASSWORD=<password> \
 *   npx playwright test tests/e2e/real/anonymity-role-residue.real.spec.ts \
 *     -c playwright-real.config.ts --project chromium-real --no-deps
 */
import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { expect, test, type APIResponse, type BrowserContext, type Page, type TestInfo } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'
import { BE, OPERATOR, PASSWORD, TEAM_ADMIN, messages, shot } from './helpers/admin-i18n'

test.describe.configure({ mode: 'serial' })
test.setTimeout(240_000)

const RUN_TAG = `anon-residue-${randomUUID().slice(0, 8)}`
const MY_FEEDBACKS = '/api/v1/feedbacks/me'
const ADMIN_API = '/api/v1/admin/feedbacks'
const GRANT_HEADER = 'X-Support-Access-Grant-Id'
const NONEXISTENT_ID = 987_654_321_012

const dummy = (n: number) => `e2e-dummy-${n}@test.mannschaft.local`
const ACCOUNTS = {
  operator: OPERATOR,
  /**
   * 匿名の意見と回答を書く本人と、公開チーム・組織の別の MEMBER。サポート閲覧の依頼には生年月日が要り、
   * seed の利用者には無いので、この2人とアンケートの作成者はその場で登録する
   */
  writer: `${RUN_TAG}-writer@test.mannschaft.local`,
  other: `${RUN_TAG}-other@test.mannschaft.local`,
  /** アンケートの作成者。公開チームの ADMIN */
  creator: `${RUN_TAG}-creator@test.mannschaft.local`,
  /** 公開チームと組織の ADMIN */
  publicAdmin: TEAM_ADMIN,
  /** 非公開にするチームの ADMIN と MEMBER（在籍中） */
  privateAdmin: dummy(19),
  privateMember: dummy(20),
  /** 別のチームの ADMIN */
  otherAdmin: dummy(6),
  /** 以下2人は、対象の全スコープで ADMIN のロールだけが残る。前者は在籍行なし、後者は脱退済み */
  roleOnlyAdmin: dummy(14),
  leftAdmin: dummy(16),
} as const
type Role = keyof typeof ACCOUNTS
type Registered = 'writer' | 'other' | 'creator'
const ROLES = Object.keys(ACCOUNTS) as Role[]

const fb = messages('ja', 'admin_support').feedbacks!
const surveyText = (messages('ja', 'surveys') as unknown as {
  detail: { answeredBadge: string; form: { alreadyResponded: string; submitUpdate: string; submitFailed: string } }
}).detail

// ─── DB ─────────────────────────────────────────────────────────────────────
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
const feedbackRow = (id: number) => mysql(`SELECT * FROM feedback_submissions WHERE id = ${id}`)
const votesOf = (id: number) => Number(mysql(`SELECT COUNT(*) FROM feedback_votes WHERE feedback_id = ${id}`)[0]![0])

// ─── 前提 ───────────────────────────────────────────────────────────────────
type Scope = { type: 'TEAM' | 'ORGANIZATION'; id: number; name: string; slug: string }
type SurveyKind = 'anonymousEditable' | 'anonymousOnce' | 'anonymousUnanswered' | 'anonymousAfterResponse' | 'named'

const contexts = {} as Record<Role, BrowserContext>
let anonymous: BrowserContext
const userIds = {} as Record<Role, number>
let publicTeam: Scope
let organization: Scope
let privateTeam: Scope
let originalVisibility = ''
const surveys = {} as Record<SurveyKind, number>
const grants: string[] = []
const added = { memberships: [] as string[], user_roles: [] as string[] }

/** 匿名で書いた本文と、匿名の意見の題。閲覧中の運営に届いてはいけない。 */
const SECRET = `ひみつの回答-${RUN_TAG}`
const SECRET_FEEDBACK = `${RUN_TAG} ひみつの意見`
const NAMED_ANSWER = `記名の回答-${RUN_TAG}`

function addRow(table: keyof typeof added, columns: string, values: string): void {
  const [inserted] = mysql(`
    INSERT INTO ${table} (${columns}, created_at, updated_at) VALUES (${values}, NOW(), NOW());
    SELECT LAST_INSERT_ID();`)
  added[table].push(inserted![0]!)
}
const join = (role: Role, scope: Scope, left = false) =>
  addRow('memberships', 'user_id, scope_type, scope_id, role_kind, joined_at, left_at, leave_reason',
    `${userIds[role]}, '${scope.type}', ${scope.id}, 'MEMBER', NOW() - INTERVAL 30 DAY, ${left ? "NOW(), 'SELF'" : 'NULL, NULL'}`)
const appointAdmin = (role: Role, scope: Scope) =>
  addRow('user_roles', `user_id, role_id, ${scope.type === 'TEAM' ? 'team_id' : 'organization_id'}`,
    `${userIds[role]}, (SELECT id FROM roles WHERE name = 'ADMIN'), ${scope.id}`)

/** 利用者を登録する。メール確認の代わりに SQL で有効にする。 */
async function register(role: Registered, firstName: string): Promise<void> {
  const res = await anonymous.request.post(`${BE}/api/v1/auth/register`, {
    data: {
      email: ACCOUNTS[role], password: PASSWORD, lastName: '匿名', firstName, nickname: `匿名${firstName}`,
      postalCode: '1000001', birth_date: '1990-04-01', privacyPolicyAccepted: true, privacyPolicyVersion: '1.1.1',
      locale: 'ja', timezone: 'Asia/Tokyo',
    },
  })
  expect(res.ok(), await res.text()).toBe(true)
  // メールアドレスは暗号化されているため、直列に登録して直前の行を使う
  const id = mysql(`SELECT MAX(id) FROM users WHERE status = 'PENDING_VERIFICATION'`)[0]![0]!
  mysql(`UPDATE users SET status = 'ACTIVE', email_verified_at = UTC_TIMESTAMP() WHERE id = ${id}`)
}

async function adminScope(role: Role, type: Scope['type']): Promise<Scope> {
  const path = type === 'TEAM' ? 'teams' : 'organizations'
  const res = await contexts[role].request.get(`${BE}/api/v1/me/${path}`)
  expect(res.ok()).toBe(true)
  const mine = ((await res.json()) as { data: { id: number; name: string; role: string }[] }).data.find((s) => s.role === 'ADMIN')!
  return { type, id: mine.id, name: mine.name, slug: mysql(`SELECT slug FROM ${path} WHERE id = ${mine.id}`)[0]![0]! }
}

async function createSurvey(kind: SurveyKind, answer: string | null): Promise<void> {
  const base = `${BE}/api/v1/teams/${publicTeam.slug}/surveys`
  const created = await contexts.creator.request.post(base, {
    data: {
      title: `${RUN_TAG} ${kind}`, isAnonymous: kind !== 'named', allowMultipleSubmissions: kind !== 'anonymousOnce' && kind !== 'anonymousAfterResponse',
      resultsVisibility: kind === 'anonymousAfterResponse' ? 'AFTER_RESPONSE' : 'ADMINS_ONLY', distributionMode: 'ALL',
      questions: [{ questionType: 'FREE_TEXT', questionText: 'コーチへの要望', isRequired: true, displayOrder: 1 }],
    },
  })
  expect(created.status(), await created.text()).toBe(201)
  const survey = ((await created.json()) as { data: { id: number; questions: { id: number }[] } }).data
  expect((await contexts.creator.request.post(`${base}/${survey.id}/publish`)).ok()).toBe(true)
  surveys[kind] = survey.id
  if (answer === null) return
  const answered = await contexts.writer.request.post(`${BE}/api/v1/surveys/${survey.id}/responses`, {
    data: { answers: [{ questionId: survey.questions[0]!.id, textResponse: answer }] },
  })
  expect(answered.status(), await answered.text()).toBe(201)
}

async function postFeedback(role: Role, scope: Scope | null, title: string): Promise<number> {
  const res = await contexts[role].request.post(`${BE}/api/v1/feedbacks`, {
    data: {
      scopeType: scope?.type ?? 'GENERAL', scopeId: scope?.id ?? null, category: 'IMPROVEMENT', title,
      body: '練習の予定をもう少し早く知りたいです。', isAnonymous: true,
    },
  })
  expect(res.status(), await res.text()).toBe(201)
  return ((await res.json()) as { data: { id: number } }).data.id
}

test.beforeAll(async ({ browser }) => {
  mysql('SELECT 1')
  const options = { baseURL: process.env.BASE_URL, locale: 'ja-JP', timezoneId: 'Asia/Tokyo', storageState: { cookies: [], origins: [] } }
  anonymous = await browser.newContext(options)
  await register('writer', '花子')
  await register('other', '太郎')
  await register('creator', '監督')
  for (const role of ROLES) {
    contexts[role] = await browser.newContext(options)
    const page = await contexts[role].newPage()
    await loginViaApi(page, { email: ACCOUNTS[role], password: PASSWORD }, { apiBaseUrl: BE })
    userIds[role] = ((await (await page.request.get(`${BE}/api/v1/users/me`)).json()) as { data: { id: number } }).data.id
    await page.close()
  }
  publicTeam = await adminScope('publicAdmin', 'TEAM')
  organization = await adminScope('publicAdmin', 'ORGANIZATION')
  privateTeam = await adminScope('privateAdmin', 'TEAM')
  expect(mysql(`SELECT visibility FROM teams WHERE id = ${publicTeam.id}`)).toEqual([['PUBLIC']])
  originalVisibility = mysql(`SELECT visibility FROM teams WHERE id = ${privateTeam.id}`)[0]![0]!
  mysql(`UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = ${privateTeam.id}`)

  for (const scope of [publicTeam, organization, privateTeam]) {
    for (const role of ['roleOnlyAdmin', 'leftAdmin'] as const) appointAdmin(role, scope)
    join('leftAdmin', scope, true)
  }
  for (const scope of [publicTeam, organization, privateTeam]) join('writer', scope)
  for (const scope of [publicTeam, organization]) join('other', scope)
  join('creator', publicTeam)
  appointAdmin('creator', publicTeam)
  await createSurvey('anonymousEditable', SECRET)
  await createSurvey('anonymousOnce', SECRET)
  await createSurvey('anonymousUnanswered', null)
  await createSurvey('anonymousAfterResponse', SECRET)
  await createSurvey('named', NAMED_ANSWER)
})

test.afterAll(async () => {
  const own = `SELECT id FROM feedback_submissions WHERE title LIKE '${RUN_TAG}%'`
  if (originalVisibility) mysql(`UPDATE teams SET visibility = '${originalVisibility}' WHERE id = ${privateTeam.id}`)
  for (const id of grants) {
    await contexts.operator.request.post(`${BE}/api/v1/system-admin/support-access/grants/${id}/cancel`)
  }
  for (const id of Object.values(surveys)) {
    await contexts.creator.request.delete(`${BE}/api/v1/teams/${publicTeam.slug}/surveys/${id}`)
  }
  mysql(`
    DELETE FROM feedback_votes WHERE feedback_id IN (${own});
    DELETE FROM feedback_submissions WHERE title LIKE '${RUN_TAG}%';`)
  for (const [table, ids] of Object.entries(added)) {
    if (ids.length > 0) mysql(`DELETE FROM ${table} WHERE id IN (${ids.join(',')})`)
  }
  const registered = [userIds.writer, userIds.other, userIds.creator].filter(Boolean)
  if (registered.length > 0) mysql(`UPDATE users SET deleted_at = NOW() WHERE id IN (${registered.join(',')})`)
  for (const context of [...Object.values(contexts), anonymous]) await context?.close()
})

// ─── 画面 ───────────────────────────────────────────────────────────────────
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text).first()).toBeVisible({ timeout: 30_000 })

async function gotoReady(page: Page, path: string): Promise<void> {
  await page.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
  await waitForHydration(page)
}

/** 画面に出ている文字を、そのまま証跡に残す。 */
async function record(page: Page, info: TestInfo, name: string): Promise<string> {
  const text = await page.locator('main').last().innerText()
  await shot(page, info, name)
  // スマホ幅でも撮る
  const desktop = page.viewportSize()!
  await page.setViewportSize({ width: 375, height: 812 })
  await shot(page, info, `${name}-375`)
  await page.setViewportSize(desktop)
  await info.attach(`${name}.txt`, { body: text, contentType: 'text/plain' })
  return text
}

/** 運営が申請し、本人が許可し、運営が閲覧を始めるまでを画面で行う。閲覧中の運営の画面と許可の番号を返す。 */
async function startViewing(target: Registered, reason: string): Promise<{ page: Page; grantId: string }> {
  const page = await contexts.operator.newPage()
  await gotoReady(page, '/system-admin/support-access')
  await page.getByTestId('support-access-request').click()
  await page.locator('#sa-target').fill(String(userIds[target]))
  await page.getByTestId('support-access-reason').fill(reason)
  const [requested] = await Promise.all([
    page.waitForResponse((r) => r.url().endsWith('/support-access/grants') && r.request().method() === 'POST'),
    page.getByTestId('support-access-submit').click(),
  ])
  expect(requested.status()).toBe(201)
  const grantId = mysql(`SELECT BIN_TO_UUID(id) FROM support_access_grants
    WHERE target_user_id = ${userIds[target]} AND request_reason = '${reason}'`)[0]![0]!
  grants.push(grantId)

  const own = await contexts[target].newPage()
  await gotoReady(own, '/settings/support-access')
  await own.getByTestId('support-access-pending-item').filter({ hasText: reason }).getByTestId('support-access-approve').click()
  await own.locator('input[id^="sa-pw-"]').fill(PASSWORD)
  await own.getByTestId('support-access-approve-password').click()
  await expect(own.getByTestId('support-access-active-item').filter({ hasText: reason })).toBeVisible({ timeout: 30_000 })
  await own.close()

  await gotoReady(page, '/system-admin/support-access')
  await page.getByTestId('support-access-start').first().click()
  await page.waitForURL('**/dashboard')
  await expect(page.getByTestId('support-access-banner')).toContainText('さんの画面を閲覧中')
  return { page, grantId }
}

async function endViewing(page: Page): Promise<void> {
  await page.getByTestId('support-access-banner-end').click()
  await page.waitForURL('**/system-admin/support-access', { timeout: 30_000 })
  await page.close()
}

/** 閲覧中は全読み込みで状態が消えるため、画面内のリンクだけで公開チームのアンケート一覧まで行く。 */
async function openSurveyListInApp(page: Page): Promise<void> {
  // 管理者が初めてチームを開くと出る、権限の初期設定の案内は「あとで決める」で閉じる
  const later = page.getByRole('button', { name: 'あとで決める', exact: true })
  await page.addLocatorHandler(later, () => later.click())
  await page.locator('header').getByText('チーム', { exact: true }).click()
  await page.locator('.p-popover').getByText(publicTeam.name).first().click()
  await page.waitForURL(`**/teams/${publicTeam.slug}`)
  await page.getByText('やること・確認').click()
  await page.locator(`a[href="/teams/${publicTeam.slug}/surveys"]`).first().click()
  await page.waitForURL(`**/teams/${publicTeam.slug}/surveys`)
  await expect(page.getByTestId(`survey-item-${surveys.named}`)).toBeVisible({ timeout: 30_000 })
}

/** 一覧からアンケートを開き、ブラウザが受け取った「自分の回答」の状態コードを返す。 */
async function openSurveyInApp(page: Page, kind: SurveyKind, mode = 'response'): Promise<number> {
  const [mine] = await Promise.all([
    page.waitForResponse((r) => r.url().endsWith(`/surveys/${surveys[kind]}/responses/me`)),
    page.getByTestId(`survey-item-${surveys[kind]}`).getByRole('button').first().click(),
  ])
  await expect(page.getByTestId('survey-detail-page').getByText(`${RUN_TAG} ${kind}`)).toBeVisible({ timeout: 30_000 })
  await expect(page.getByTestId(`survey-mode-${mode}`)).toBeVisible()
  return mine.status()
}

/**
 * サポート閲覧中に匿名アンケートを開く。伏せている説明だけが出て、回答・結果・内訳・回答者は出ず、
 * 拒否される API（自分の回答・結果・内訳・回答者一覧）は1回も呼ばれない。
 */
async function openConcealedSurveyInApp(page: Page, kind: SurveyKind): Promise<void> {
  const calls: string[] = []
  const collect = (r: { url: () => string }) => {
    if (new RegExp(`/surveys/${surveys[kind]}/(responses|results|respondents)`).test(r.url())) calls.push(r.url())
  }
  page.on('request', collect)
  await page.getByTestId(`survey-item-${surveys[kind]}`).getByRole('button').first().click()
  const detail = page.getByTestId('survey-detail-page')
  await expect(detail.getByText(`${RUN_TAG} ${kind}`)).toBeVisible({ timeout: 30_000 })
  await expect(detail.getByTestId('survey-support-access-concealed'))
    .toHaveText('匿名アンケートのため、サポート閲覧中は回答・結果・回答者を表示しません')
  // 遅れて呼ばれる要求も拾うために待つ（外部の Stripe の枠が通信を続け、networkidle は成立しないことがある）
  await page.waitForTimeout(2_000)
  for (const id of ['survey-response-form', 'survey-already-responded', 'survey-results-panel',
    'survey-mode-results-forbidden', 'survey-team-breakdown-section', 'survey-respondents-section']) {
    await expect(page.getByTestId(id), id).toHaveCount(0)
  }
  await expect(detail.getByText(surveyText.answeredBadge, { exact: true })).toHaveCount(0)
  page.off('request', collect)
  expect(calls).toEqual([])
}

/** 閲覧中の人の立場で、アンケートの詳細・結果・内訳・回答者一覧を取る。 */
async function surveyResponses(grantId: string, kind: SurveyKind): Promise<Record<string, { status: number; body: string }>> {
  const scoped = `${BE}/api/v1/teams/${publicTeam.slug}/surveys/${surveys[kind]}`
  const plain = `${BE}/api/v1/surveys/${surveys[kind]}`
  const got: Record<string, { status: number; body: string }> = {}
  for (const [name, url] of Object.entries({
    detail: scoped, respondents: `${scoped}/respondents`, mine: `${plain}/responses/me`,
    results: `${plain}/results`, teamBreakdown: `${plain}/results/team-breakdown`,
  })) {
    const res = await contexts.operator.request.get(url, { headers: { [GRANT_HEADER]: grantId } })
    got[name] = { status: res.status(), body: await res.text() }
  }
  return got
}

/** 詳細のほかは、すべて同じ 403 で断られている。 */
function expectConcealed(got: Record<string, { status: number; body: string }>): void {
  const { detail, ...denied } = got
  expect(detail!.status).toBe(200)
  expect((JSON.parse(detail!.body) as { data: { viewerCanViewResults: boolean } }).data.viewerCanViewResults).toBe(false)
  for (const [name, { status, body }] of Object.entries(denied)) {
    expect(status, name).toBe(403)
    expect((JSON.parse(body) as { error: { code: string } }).error.code, name).toBe('SUPPORT_ACCESS_004')
  }
}

const errorCode = async (res: APIResponse) => ((await res.json()) as { error: { code: string } }).error.code

// ─── サポート閲覧 ───────────────────────────────────────────────────────────
test('サポート閲覧中: 匿名のものは 403 で、画面には説明だけが出て、匿名で書いた文がブラウザに届かない。記名アンケートは見える', async ({ browserName: _ }, info) => {
  const feedbackId = await postFeedback('writer', null, SECRET_FEEDBACK)
  const { page, grantId } = await startViewing('writer', `${RUN_TAG} 表示の確認のため`)

  // 閲覧中にブラウザが受け取った BE の応答をすべて集める
  const bodies: Promise<{ url: string; text: string }>[] = []
  page.on('response', (r) => {
    if (r.url().startsWith(BE)) bodies.push(r.text().then((text) => ({ url: r.url(), text }), () => ({ url: r.url(), text: '' })))
  })
  const pageErrors: string[] = []
  page.on('pageerror', (e) => pageErrors.push(e.message))

  const shown = {} as Record<SurveyKind, string>
  await openSurveyListInApp(page)
  await record(page, info, 'viewing-survey-list')
  for (const kind of ['anonymousEditable', 'anonymousOnce', 'anonymousUnanswered', 'anonymousAfterResponse'] as const) {
    await openConcealedSurveyInApp(page, kind)
    shown[kind] = await record(page, info, `viewing-${kind}`)
    expect(shown[kind]).not.toContain(SECRET)
    await page.goBack()
    await page.waitForURL(`**/teams/${publicTeam.slug}/surveys`)
  }
  // 答えたアンケートも答えていないアンケートも、題名と回答数（他の人も含む数）のほかは同じ画面
  const masked = (kind: SurveyKind) =>
    shown[kind].replaceAll(`${RUN_TAG} ${kind}`, '(題名)').replace(/回答: \d+ \//, '回答: N /')
  expect(masked('anonymousOnce')).toBe(masked('anonymousUnanswered'))
  expect(masked('anonymousEditable')).toBe(masked('anonymousUnanswered'))
  expect(masked('anonymousAfterResponse')).toBe(masked('anonymousUnanswered'))

  expect(await openSurveyInApp(page, 'named')).toBe(200)
  await expect(page.getByTestId('survey-response-form').locator('textarea')).toHaveValue(NAMED_ANSWER)
  await expect(page.getByTestId('survey-detail-page').getByText(surveyText.answeredBadge, { exact: true })).toBeVisible()
  await record(page, info, 'viewing-named')
  await page.goBack()

  // 回答欄が残る記名アンケートで送信してみても、ボタンはマウスで押せず、キーで押しても要求を送らない。
  // API を直接呼んでも、記名・匿名とも拒まれ、本人の回答は変わらない
  await openSurveyInApp(page, 'named')
  const answers = (kind: SurveyKind = 'anonymousEditable') => mysql(`SELECT * FROM survey_responses WHERE survey_id = ${surveys[kind]}`)
  const namedBefore = answers('named')
  expect(namedBefore).toHaveLength(1)
  const before = answers()
  expect(before).toHaveLength(1)
  const writes: string[] = []
  page.on('request', (r) => { if (r.url().startsWith(BE) && r.method() !== 'GET') writes.push(`${r.method()} ${r.url()}`) })
  const form = page.getByTestId('survey-response-form')
  await form.locator('textarea').fill('運営が書いた回答')
  const submit = form.getByRole('button', { name: surveyText.form.submitUpdate, exact: true })
  await expect(submit).toHaveCSS('pointer-events', 'none')
  await submit.press('Enter')
  await toast(page, '閲覧のみ（変更はできません）')
  await shot(page, info, 'viewing-submit-blocked')
  expect(writes).toEqual([])
  const headers = { [GRANT_HEADER]: grantId }
  for (const [kind, rows] of [['anonymousEditable', before], ['named', namedBefore]] as const) {
    const direct = await contexts.operator.request.post(`${BE}/api/v1/surveys/${surveys[kind]}/responses`, {
      headers, data: { answers: [{ questionId: Number(rows[0]![2]), textResponse: '運営が書いた回答' }] },
    })
    expect(direct.status(), kind).toBe(403)
    expect(await errorCode(direct), kind).toBe('SUPPORT_ACCESS_003')
    expect(answers(kind), kind).toEqual(rows)
  }

  // 画面に無い API は、同じ許可の番号を付けて直接呼ぶ
  const get = (path: string) => contexts.operator.request.get(`${BE}${path}`, { headers })
  for (const path of [MY_FEEDBACKS, ...(['anonymousEditable', 'anonymousOnce', 'anonymousUnanswered'] as const).map((k) => `/api/v1/surveys/${surveys[k]}/responses/me`)]) {
    const res = await get(path)
    expect(res.status(), path).toBe(403)
    expect(await errorCode(res), path).toBe('SUPPORT_ACCESS_004')
    expect(Number(mysql(`SELECT COUNT(*) FROM support_access_logs
      WHERE grant_id = UUID_TO_BIN('${grantId}') AND request_path = '${path}' AND http_status = 403`)[0]![0]), path).toBeGreaterThan(0)
  }
  const named = await get(`/api/v1/surveys/${surveys.named}/responses/me`)
  expect(named.status()).toBe(200)
  expect(await named.text()).toContain(NAMED_ANSWER)
  const asWriter = await contexts.operator.request.post(`${BE}/api/v1/feedbacks/${feedbackId}/votes`, { headers })

  const answeredResponses = await surveyResponses(grantId, 'anonymousAfterResponse')
  expectConcealed(answeredResponses)

  const received = await Promise.all(bodies)
  expect(received.length).toBeGreaterThan(0)
  expect(received.filter(({ text }) => text.includes(SECRET) || text.includes(SECRET_FEEDBACK)).map(({ url }) => url)).toEqual([])
  expect(pageErrors).toEqual([])
  await endViewing(page)

  // 未回答で、投稿者でもない人を見ていても、アンケートの応答・画面と投票の応答は同じ
  const second = await startViewing('other', `${RUN_TAG} 別の人の表示の確認のため`)
  expect(await surveyResponses(second.grantId, 'anonymousAfterResponse')).toEqual(answeredResponses)
  await openSurveyListInApp(second.page)
  await openConcealedSurveyInApp(second.page, 'anonymousAfterResponse')
  expect(await record(second.page, info, 'viewing-other-anonymousAfterResponse')).toBe(shown.anonymousAfterResponse)
  const asOther = await contexts.operator.request.post(`${BE}/api/v1/feedbacks/${feedbackId}/votes`, {
    headers: { [GRANT_HEADER]: second.grantId },
  })
  expect(asWriter.status()).toBe(403)
  expect(await errorCode(asWriter)).toBe('SUPPORT_ACCESS_003')
  expect({ status: asOther.status(), body: await asOther.text() }).toEqual({ status: 403, body: await asWriter.text() })
  expect(votesOf(feedbackId)).toBe(0)
  await endViewing(second.page)
})

test('サポート閲覧中（作成者・チームの管理者）: 匿名アンケートの結果と回答者一覧は 403 で画面には説明だけが出て、記名アンケートは従来どおり', async ({ browserName: _ }, info) => {
  const { page, grantId } = await startViewing('creator', `${RUN_TAG} 管理者の表示の確認のため`)
  const pageErrors: string[] = []
  page.on('pageerror', (e) => pageErrors.push(e.message))
  const respondentCalls: number[] = []
  page.on('response', (r) => { if (r.url().endsWith('/respondents')) respondentCalls.push(r.status()) })

  await openSurveyListInApp(page)
  for (const kind of ['anonymousAfterResponse', 'anonymousEditable'] as const) {
    expectConcealed(await surveyResponses(grantId, kind))
    await openConcealedSurveyInApp(page, kind)
    await expect(page.getByText('管理者として管理中')).toBeVisible()
    await record(page, info, `viewing-creator-${kind}`)
    await page.goBack()
    await page.waitForURL(`**/teams/${publicTeam.slug}/surveys`)
  }

  respondentCalls.length = 0
  await openSurveyInApp(page, 'named', 'results')
  await expect(page.getByTestId('survey-results-panel')).toContainText(NAMED_ANSWER)
  await page.getByTestId('survey-respondents-toggle').click()
  await expect(page.getByTestId(`respondent-item-${userIds.writer}`)).toBeVisible()
  expect(respondentCalls).toEqual([200])
  await record(page, info, 'viewing-creator-named')
  expect(pageErrors).toEqual([])
  await endViewing(page)
})

test('作成者（チームの管理者）本人のログイン: 匿名アンケートの結果と回答者一覧は従来どおり見える', async ({ browserName: _ }, info) => {
  const page = await contexts.creator.newPage()
  await gotoReady(page, '/dashboard')
  await openSurveyListInApp(page)
  await openSurveyInApp(page, 'anonymousAfterResponse', 'results')
  await expect(page.getByTestId('survey-results-panel')).toContainText(SECRET)
  await page.getByTestId('survey-respondents-toggle').click()
  await expect(page.getByTestId(`respondent-item-${userIds.writer}`)).toBeVisible()
  await record(page, info, 'own-creator-anonymousAfterResponse')
  await page.close()
})

test('本人のログイン: 自分の意見の一覧と、匿名アンケートの自分の回答は従来どおり', async ({ browserName: _ }, info) => {
  const mine = await contexts.writer.request.get(`${BE}${MY_FEEDBACKS}?page=0&size=100`)
  expect(mine.status()).toBe(200)
  const listed = ((await mine.json()) as { data: { title: string; submittedBy: number | null }[] }).data
  expect(listed.find((f) => f.title === SECRET_FEEDBACK)).toMatchObject({ submittedBy: null })

  const page = await contexts.writer.newPage()
  await gotoReady(page, '/dashboard')
  await openSurveyListInApp(page)
  expect(await openSurveyInApp(page, 'anonymousEditable')).toBe(200)
  await expect(page.getByTestId('survey-response-form').locator('textarea')).toHaveValue(SECRET)
  await expect(page.getByTestId('survey-detail-page').getByText(surveyText.answeredBadge, { exact: true })).toBeVisible()
  await record(page, info, 'own-anonymousEditable')
  await page.goBack()
  expect(await openSurveyInApp(page, 'anonymousOnce')).toBe(200)
  await expect(page.getByTestId('survey-already-responded')).toContainText(surveyText.form.alreadyResponded)
  await record(page, info, 'own-anonymousOnce')
  await page.goBack()
  expect(await openSurveyInApp(page, 'anonymousUnanswered')).toBe(200)
  await expect(page.getByTestId('survey-response-form').locator('textarea')).toHaveValue('')
  await record(page, info, 'own-anonymousUnanswered')
  await page.goBack()
  // 回答した人にだけ結果を見せるアンケートは、回答済みの本人には結果が出て、未回答の人には出ない
  expect(await openSurveyInApp(page, 'anonymousAfterResponse', 'results')).toBe(200)
  await expect(page.getByTestId('survey-results-panel')).toContainText(SECRET)
  await record(page, info, 'own-anonymousAfterResponse')
  expect((await contexts.other.request.get(`${BE}/api/v1/surveys/${surveys.anonymousAfterResponse}/results`)).status()).toBe(403)
  await page.close()
})

// ─── 目安箱の管理者 ─────────────────────────────────────────────────────────
const rowOf = (page: Page, title: string) => page.locator('main tbody tr').filter({ hasText: title })

async function openAdminList(context: BrowserContext, scope: Scope): Promise<{ page: Page; listStatuses: number[] }> {
  const page = await context.newPage()
  await page.addInitScript(
    (s) => localStorage.setItem('currentScope', JSON.stringify(s)),
    { type: scope.type.toLowerCase(), id: String(scope.id), name: scope.name },
  )
  const listStatuses: number[] = []
  page.on('response', (r) => {
    if (new URL(r.url()).pathname === ADMIN_API && r.request().method() === 'GET') listStatuses.push(r.status())
  })
  await gotoReady(page, '/admin/feedbacks')
  return { page, listStatuses }
}

/** 画面で状態を変え、回答する。応答の状態コードを返す。 */
async function operate(page: Page, id: number, title: string): Promise<{ status: number; respond: number }> {
  const patch = async (action: string, submit: () => Promise<void>) => {
    const [res] = await Promise.all([
      page.waitForResponse((r) => r.url().endsWith(`${ADMIN_API}/${id}/${action}`) && r.request().method() === 'PATCH'),
      submit(),
    ])
    return res.status()
  }
  await rowOf(page, title).getByRole('button', { name: 'ステータス', exact: true }).click()
  const statusDialog = page.getByRole('dialog', { name: fb.status_dialog_title! })
  await statusDialog.locator('.p-select').click()
  await page.getByRole('option', { name: fb.status_in_progress!, exact: true }).click()
  const status = await patch('status', () => statusDialog.getByRole('button', { name: fb.change_submit!, exact: true }).click())
  await toast(page, status === 200 ? fb.status_changed! : fb.status_change_failed!)
  if (status !== 200) await statusDialog.getByRole('button', { name: 'キャンセル', exact: true }).click()
  await expect(statusDialog).toBeHidden()

  await rowOf(page, title).getByRole('button', { name: fb.respond!, exact: true }).click()
  const respondDialog = page.getByRole('dialog', { name: fb.respond_dialog_title! })
  await respondDialog.locator('textarea').fill('ご意見ありがとうございます。')
  const respond = await patch('respond', () => respondDialog.getByRole('button', { name: fb.respond_submit!, exact: true }).click())
  await toast(page, respond === 200 ? fb.responded! : fb.respond_failed!)
  return { status, respond }
}

async function expectManageable(role: Role, scope: Scope, info: TestInfo): Promise<void> {
  const title = `${RUN_TAG} ${scope.type} ${role}`
  const id = await postFeedback('writer', scope, title)
  const { page, listStatuses } = await openAdminList(contexts[role], scope)
  await expect(rowOf(page, title)).toBeVisible({ timeout: 60_000 })
  expect(listStatuses).toContain(200)
  expect(await operate(page, id, title)).toEqual({ status: 200, respond: 200 })
  await expect(rowOf(page, title)).toContainText(fb.status_responded!)
  await record(page, info, `${scope.type}-${role}`)
  expect(mysql(`SELECT status, responded_by FROM feedback_submissions WHERE id = ${id}`)).toEqual([['RESPONDED', String(userIds[role])]])
  expect((await contexts[role].request.post(`${BE}/api/v1/feedbacks/${id}/votes`)).status()).toBe(201)
  await page.close()
}

/** URL を直接開いてもダッシュボードへ戻され、「アクセスできません」と出る。一覧の API は呼ばれない。 */
async function expectTurnedAway(role: Role, scope: Scope, info: TestInfo, name: string): Promise<void> {
  const { page, listStatuses } = await openAdminList(contexts[role], scope)
  await page.waitForURL((url) => url.pathname === '/dashboard', { timeout: 60_000 })
  await toast(page, 'アクセスできません')
  await expect(page.getByRole('heading', { name: fb.title!, exact: true })).toHaveCount(0)
  expect(listStatuses, role).toEqual([])
  await shot(page, info, name)
  await page.close()
}

/** 一覧は 403。番号指定の3つの操作は存在しない番号と本文まで同じ 404 で、行も票も変わらない。 */
async function expectOutsiderApi(role: Role, scope: Scope, id: number): Promise<void> {
  const { request } = contexts[role]
  const list = await request.get(`${BE}${ADMIN_API}?scopeType=${scope.type}&scopeId=${scope.id}`)
  expect(list.status(), role).toBe(403)
  expect(await errorCode(list)).toBe('COMMON_002')
  const before = feedbackRow(id)
  const operations = {
    respond: (n: number) => request.patch(`${BE}${ADMIN_API}/${n}/respond`, { data: { adminResponse: '回答', isPublicResponse: true } }),
    status: (n: number) => request.patch(`${BE}${ADMIN_API}/${n}/status`, { data: { status: 'CLOSED' } }),
    vote: (n: number) => request.post(`${BE}/api/v1/feedbacks/${n}/votes`),
  }
  for (const [name, send] of Object.entries(operations)) {
    const missing = await send(NONEXISTENT_ID)
    expect(missing.status()).toBe(404)
    expect(await errorCode(missing)).toBe('ADMIN_FB_003')
    const actual = await send(id)
    expect({ status: actual.status(), body: await actual.text() }, `${role} ${name}`).toEqual({ status: 404, body: await missing.text() })
  }
  expect(feedbackRow(id)).toEqual(before)
  expect(votesOf(id)).toBe(0)
}

let privateFeedbackId = 0
const PRIVATE_TITLE = `${RUN_TAG} 非公開チームの意見`

test('非公開チーム: 在籍中の ADMIN は一覧・状態変更・回答ができる', async ({ browserName: _ }, info) => {
  privateFeedbackId = await postFeedback('writer', privateTeam, PRIVATE_TITLE)
  await expectManageable('privateAdmin', privateTeam, info)
})

for (const [role, label] of [['roleOnlyAdmin', '在籍行なし'], ['leftAdmin', '脱退済み']] as const) {
  test(`非公開チームの元管理者（${label}）: URL 直打ちではダッシュボードへ戻され、API は部外者と同じ`, async ({ browserName: _ }, info) => {
    await expectTurnedAway(role, privateTeam, info, `private-${role}`)
    await expectOutsiderApi(role, privateTeam, privateFeedbackId)
  })
}

test('非公開チーム: 一覧を開いたまま在籍を失った管理者は、状態変更も回答も失敗し、DB は変わらない', async ({ browserName: _ }, info) => {
  const membership = mysql(`SELECT id FROM memberships WHERE user_id = ${userIds.leftAdmin}
    AND scope_type = 'TEAM' AND scope_id = ${privateTeam.id}`)[0]![0]!
  mysql(`UPDATE memberships SET left_at = NULL, leave_reason = NULL WHERE id = ${membership}`)
  const { page } = await openAdminList(contexts.leftAdmin, privateTeam)
  await expect(rowOf(page, PRIVATE_TITLE)).toBeVisible({ timeout: 60_000 })
  mysql(`UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' WHERE id = ${membership}`)

  const before = feedbackRow(privateFeedbackId)
  expect(await operate(page, privateFeedbackId, PRIVATE_TITLE)).toEqual({ status: 404, respond: 404 })
  await shot(page, info, 'private-left-while-open')
  expect(feedbackRow(privateFeedbackId)).toEqual(before)
  await page.close()
})

for (const [scopeName, scopeOf] of [['公開チーム', () => publicTeam], ['組織', () => organization]] as const) {
  for (const [role, label] of [['publicAdmin', '在籍中の ADMIN'], ['roleOnlyAdmin', '元管理者（在籍行なし）'], ['leftAdmin', '元管理者（脱退済み）']] as const) {
    test(`${scopeName}: ${label} は従来どおり一覧・状態変更・回答・投票ができる`, async ({ browserName: _ }, info) => {
      await expectManageable(role, scopeOf(), info)
    })
  }
}

// ─── 権限の無い人 ───────────────────────────────────────────────────────────
for (const [scopeName, scopeOf, member] of [
  ['非公開チーム', () => privateTeam, 'privateMember'], ['公開チーム', () => publicTeam, 'other'], ['組織', () => organization, 'other'],
] as const) {
  test(`${scopeName}: 一般メンバー・他チームの管理者・運営・未ログインは、URL 直打ちでも API でも拒否される`, async ({ browserName: _ }, info) => {
    const scope = scopeOf()
    const id = await postFeedback('writer', scope, `${RUN_TAG} 拒否の確認 ${scope.type} ${scope.id}`)
    for (const role of [member, 'otherAdmin', 'operator'] as const) {
      await expectTurnedAway(role, scope, info, `denied-${role}`)
      await expectOutsiderApi(role, scope, id)
    }
    const { page } = await openAdminList(anonymous, scope)
    await page.waitForURL(/\/login/, { timeout: 60_000 })
    await page.close()
    const before = feedbackRow(id)
    expect((await anonymous.request.get(`${BE}${ADMIN_API}?scopeType=${scope.type}&scopeId=${scope.id}`)).status()).toBe(401)
    expect((await anonymous.request.patch(`${BE}${ADMIN_API}/${id}/status`, { data: { status: 'CLOSED' } })).status()).toBe(401)
    expect((await anonymous.request.patch(`${BE}${ADMIN_API}/${id}/respond`, { data: { adminResponse: '回答', isPublicResponse: true } })).status()).toBe(401)
    expect((await anonymous.request.post(`${BE}/api/v1/feedbacks/${id}/votes`)).status()).toBe(401)
    expect(feedbackRow(id)).toEqual(before)
  })
}
