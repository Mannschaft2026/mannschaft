/**
 * 安否確認の存在秘匿 — 実機 E2E（CMP-261226-0028）
 *
 * API モックなし。実 BE・実 DB・実ブラウザで、チームと組織の両方について次を確かめる。
 *   - 見せない相手（他スコープの ADMIN・在籍行の残る GUEST・在籍行の無い GUEST・脱退した人・どこにも属さない人・SYSTEM_ADMIN のみ）は、
 *     管理 5 操作（results / unresponded / respond/bulk / remind / close）を実在 ID で呼んでも存在しない ID で呼んでも同じ 404 SAFETY_001 になり、
 *     安否確認（受付中・リマインド直後・終了済み）の状態が変わらない。画面を ?check=<実在 ID> で直接開いても、存在しない ID と同じ表示になる
 *   - 一般メンバーは管理操作が 403 のまま。フォローアップの更新は実在・不在とも 404 SAFETY_008。テンプレートは読めるが書けない
 *   - GUEST はテンプレートの一覧・詳細を読めない
 *   - 管理者は、画面から結果の閲覧・リマインド・終了ができる。在籍行の無い ADMIN も管理 5 操作は通る
 *   - scopeType=GROUP では発動できず、残っている GROUP の安否確認への回答は存在しない ID と同じ 404 SAFETY_001 になる
 *
 * 画面に入口の無い操作（見せない相手の管理操作・一括回答・フォローアップ・テンプレート）は、ログイン済みの画面の中から fetch で呼ぶ
 * （実利用と同じ Cookie・CORS を通る）。SQL は前提データの作成と、保存結果の確認だけに使う。
 *
 * 実行（使い捨ての DB を使うこと）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   N1P1_MYSQL_CONTAINER=<MySQL コンテナ> N1P1_VALKEY_CONTAINER=<Valkey コンテナ> \
 *   npx playwright test tests/e2e/real/cmp-261226-0028-safety-conceal.real.spec.ts \
 *     -c playwright-real.config.ts --project chromium-real --no-deps
 * SHOT_DIR を指定すると、主な状態の画面をそのフォルダーへ保存する。
 */
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { expect, test, type Browser, type BrowserContext, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { API, FE, ROLE_ID, apiAs, createActor, must, sql, type Actor } from './helpers/n1p1-world'
import {
  buildWorld, createSafetyScope, joinScope, recipients, resetErrorReportLimit, seedCheck, teardownWorld,
  type SafetyScope, type ScopeType, type World,
} from './helpers/cmp261226-0027-world'

test.use({ storageState: { cookies: [], origins: [] } })
test.setTimeout(420_000)

const API_PATH = '/api/v1/safety-checks'
const MISSING_ID = 999_999_999
const SCOPES: ScopeType[] = ['TEAM', 'ORGANIZATION']
const RUN = Date.now().toString(36)
const label = (type: ScopeType) => (type === 'TEAM' ? 'チーム' : '組織')

type Tree = { [key: string]: string | Tree }
const messages = JSON.parse(readFileSync(path.resolve('app/locales/ja/safety_check.json'), 'utf-8')) as Tree
function ja(key: string): string {
  const value = key.split('.').reduce<string | Tree | undefined>((node, k) => (typeof node === 'object' ? node[k] : undefined), messages.safetyCheck)
  if (typeof value !== 'string') throw new Error(`safetyCheck.${key} が無い`)
  return value
}

// ── 前提データ ────────────────────────────────────────────────────────

let world: World
/** outsider（他チームの ADMIN）が ADMIN の組織。 */
let otherOrg: SafetyScope
/** どこにも属さない人。 */
let stranger: Actor
/** チーム・組織とも、いったん入ってから脱退した人。 */
let left: Actor
/** user_roles では ADMIN だが在籍行の無い人（過去のデータの形）。管理操作は今までどおり通る。 */
let bareAdmin: Actor
const templateIds: number[] = []
const groupCheckIds: number[] = []

const scopeOf = (type: ScopeType) => (type === 'TEAM' ? world.team : world.org)
const ownScopeOfOutsider = (type: ScopeType) => (type === 'TEAM' ? world.otherTeam : otherOrg)

test.beforeAll(async () => {
  world = await buildWorld()
  otherOrg = await createSafetyScope(world.outsider, 'ORGANIZATION', '0028他組織', [])
  stranger = await createActor('c0028str')
  left = await createActor('c0028lft')
  bareAdmin = await createActor('c0028bad')
  for (const type of SCOPES) {
    const scope = scopeOf(type)
    await joinScope(world.admin, scope, left)
    await must(left, 'DELETE', `/api/v1/${type === 'TEAM' ? 'teams' : 'organizations'}/${scope.slug}/me`)
    const column = type === 'TEAM' ? 'team_id' : 'organization_id'
    sql(`INSERT INTO user_roles (user_id, role_id, ${column}, created_at, updated_at) VALUES (${bareAdmin.id}, ${ROLE_ID.ADMIN}, ${scope.numericId}, NOW(), NOW());`)
    // 前提そのものの確認: 在籍中の行があるのは enrolledGuest だけ
    const enrolled = sql(`SELECT user_id FROM memberships WHERE scope_type='${type}' AND scope_id=${scope.numericId} AND left_at IS NULL
      AND user_id IN (${[world.outsider, world.enrolledGuest, world.guest, left, stranger, world.operator, bareAdmin].map((a) => a.id).join(',')});`)
    expect(enrolled, `${type} の在籍`).toBe(String(world.enrolledGuest.id))
  }
})

test.afterAll(async () => {
  const failures: string[] = []
  // テンプレートの削除は運営の入口にしか無い
  for (const id of templateIds.splice(0)) {
    const r = await apiAs(world.operator, 'DELETE', `/api/v1/system-admin/safety-checks/templates/${id}`)
    if (r.status !== 204) failures.push(`template ${id} -> ${r.status}`)
  }
  if (groupCheckIds.length > 0) sql(`DELETE FROM safety_checks WHERE id IN (${groupCheckIds.splice(0).join(',')});`)
  failures.push(...await teardownWorld(world))
  expect(failures, '後始末').toEqual([])
})

// ── 画面と API ────────────────────────────────────────────────────────

interface Session {
  context: BrowserContext
  page: Page
  /** この文脈で起きた API の 4xx/5xx（`404 GET /api/...`）。 */
  failures: string[]
  /** 未捕捉の例外とコンソールのエラー（失敗した通信が自動で出す行と、画面が捕まえた失敗の内部報告を除く）。 */
  errors: string[]
  /** 安否確認 API への要求（`GET /api/v1/safety-checks/1`）。 */
  calls: string[]
}
const sessions: Session[] = []

async function signIn(browser: Browser, actor: Actor): Promise<Session> {
  const context = await browser.newContext({
    baseURL: FE, storageState: { cookies: [], origins: [] }, locale: 'ja-JP', timezoneId: 'Asia/Tokyo',
    viewport: { width: 1280, height: 900 },
  })
  const page = await context.newPage()
  page.setDefaultTimeout(20_000)
  const session: Session = { context, page, failures: [], errors: [], calls: [] }
  sessions.push(session)
  await loginViaApi(page, actor, { apiBaseUrl: API })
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
    if (m.type() !== 'error' || /^(Failed to load resource|\[ErrorReport:quiet\])/.test(m.text())) return
    session.errors.push(`console ${m.text()}`)
  })
  return session
}

test.afterEach(async () => {
  for (const session of sessions.splice(0)) await session.context.close()
})

async function openPage(page: Page, target: string): Promise<void> {
  resetErrorReportLimit()
  await page.goto(target, { waitUntil: 'domcontentloaded' })
  await page.waitForFunction(() => {
    const el = document.querySelector('#__nuxt')
    return el !== null && '__vue_app__' in el && el.childElementCount > 0
  }, undefined, { timeout: 30_000 })
}

async function shot(page: Page, name: string): Promise<void> {
  if (process.env.SHOT_DIR) await page.screenshot({ path: path.join(process.env.SHOT_DIR, `0028-${name}.png`), fullPage: true })
}

interface Reply {
  status: number
  code: string | null
  message: string | null
  /** 応答本文の全体。 */
  body: string
}

/** ログイン済みの画面の中から API を呼ぶ。 */
async function call(session: Session, method: string, target: string, body?: unknown): Promise<Reply> {
  const raw = await session.page.evaluate(async ([m, url, payload]) => {
    const r = await fetch(url!, {
      method: m!, credentials: 'include',
      headers: payload === null ? {} : { 'content-type': 'application/json' }, body: payload,
    })
    return { status: r.status, body: await r.text() }
  }, [method, `${API}${target}`, body === undefined ? null : JSON.stringify(body)] as const)
  const error = raw.body ? (JSON.parse(raw.body) as { error?: { code: string; message: string } }).error : undefined
  return { ...raw, code: error?.code ?? null, message: error?.message ?? null }
}

interface Operation { name: string; method: 'GET' | 'POST'; body?: unknown; success: number }
/** 管理 5 操作。終了は最後（管理者が同じ順で全部通せる並び）。 */
const operations = (respondent: Actor): Operation[] => [
  { name: 'results', method: 'GET', success: 200 },
  { name: 'unresponded', method: 'GET', success: 200 },
  { name: 'respond/bulk', method: 'POST', body: { items: [{ userId: respondent.id, status: 'SAFE', message: 'bulk' }] }, success: 201 },
  { name: 'remind', method: 'POST', success: 204 },
  { name: 'close', method: 'POST', success: 200 },
]
const operate = (session: Session, op: Operation, id: number) => call(session, op.method, `${API_PATH}/${id}/${op.name}`, op.body)

/** 安否確認・回答・フォローアップの全列と、リマインドの通知の件数。拒否された操作の前後で変わらないこと。 */
function stateOf(checkIds: number[]): string {
  const list = checkIds.join(',')
  return sql(`SELECT * FROM safety_checks WHERE id IN (${list}) ORDER BY id;
    SELECT * FROM safety_responses WHERE safety_check_id IN (${list}) ORDER BY id;
    SELECT f.* FROM safety_response_followups f JOIN safety_responses r ON r.id=f.safety_response_id WHERE r.safety_check_id IN (${list}) ORDER BY f.id;
    SELECT COUNT(*) FROM notifications WHERE source_type='SAFETY_CHECK' AND notification_type='SAFETY_CHECK_REMINDER' AND source_id IN (${list});`)
}

/** silent が「支援が必要」と回答した安否確認。フォローアップが 1 件できる。 */
async function seedNeedSupport(scope: SafetyScope, title: string): Promise<{ id: number; followupId: number }> {
  const id = await seedCheck(world.admin, scope, title)
  await must(world.silent, 'POST', `${API_PATH}/${id}/respond`, { status: 'NEED_SUPPORT', message: `help-${title}` })
  const followupId = Number(sql(`SELECT f.id FROM safety_response_followups f JOIN safety_responses r ON r.id=f.safety_response_id WHERE r.safety_check_id=${id};`))
  expect(followupId, 'フォローアップの前提').toBeGreaterThan(0)
  return { id, followupId }
}

const detail = (page: Page) => page.getByTestId('safety-check-detail')
const MANAGEMENT = ['safety-check-start', 'safety-check-remind', 'safety-check-close', 'safety-result-rate', 'safety-result-responses', 'safety-result-unresponded-users']

interface View { text: string; toasts: string[]; failures: string[]; calls: string[] }

/** ?check=<id> を直接開き、失敗の案内が出そろったときの画面の全文・通知・通信を返す。id そのものは比べられるように伏せる。 */
async function viewByUrl(session: Session, scope: SafetyScope, id: number, refusal: string): Promise<View> {
  const { page } = session
  session.failures.length = 0
  session.calls.length = 0
  await openPage(page, `${scope.path}?check=${id}`)
  await expect(page.locator('.p-toast-message', { hasText: refusal })).toBeVisible({ timeout: 30_000 })
  await expect(page.locator('main .p-skeleton')).toHaveCount(0)
  // 遅れて重なる通知も比べられるように、少し待ってから写す
  await page.waitForTimeout(1_500)
  const mask = (values: string[]) => values.map((v) => v.replace(new RegExp(`/${id}(?=/|$)`), '/{id}')).sort()
  return {
    text: await page.locator('body').innerText(),
    toasts: await page.locator('.p-toast-message').allInnerTexts(),
    failures: mask(session.failures),
    calls: mask(session.calls),
  }
}

// ── 見せない相手 ──────────────────────────────────────────────────────

for (const type of SCOPES) {
  test(`${label(type)}: 見せない相手には、実在する安否確認も存在しない ID と同じ応答・同じ画面になり、状態も変わらない`, async ({ browser }) => {
    test.setTimeout(900_000)
    const scope = scopeOf(type)
    const title = `Conceal-${type}-${RUN}`
    const { id: active, followupId } = await seedNeedSupport(scope, title)
    const reminded = await seedCheck(world.admin, scope, `${title}-reminded`)
    await must(world.admin, 'POST', `${API_PATH}/${reminded}/remind`)
    await expect.poll(() => recipients(reminded, 'SAFETY_CHECK_REMINDER').length, { timeout: 30_000 }).toBeGreaterThan(0)
    const closed = await seedCheck(world.admin, scope, `${title}-closed`)
    await must(world.admin, 'POST', `${API_PATH}/${closed}/close`)
    const checks = [['受付中', active], ['リマインド直後', reminded], ['終了済み', closed]] as const
    // リマインドの通知が全員分そろってから基準を取る
    await expect.poll(() => {
      const before = stateOf([active, reminded, closed])
      return new Promise<boolean>((resolve) => setTimeout(() => resolve(before === stateOf([active, reminded, closed])), 1_500))
    }, { timeout: 30_000 }).toBe(true)
    const before = stateOf([active, reminded, closed])

    const concealed = [
      ['他スコープの ADMIN', world.outsider], ['在籍行の残る GUEST', world.enrolledGuest], ['在籍行の無い GUEST', world.guest],
      ['脱退した人', left], ['どこにも属さない人', stranger], ['SYSTEM_ADMIN のみ', world.operator],
    ] as const
    for (const [name, actor] of concealed) {
      const session = await signIn(browser, actor)

      for (const op of operations(world.member)) {
        const missing = await operate(session, op, MISSING_ID)
        expect.soft({ status: missing.status, code: missing.code }, `${name} ${op.name} 不在`).toEqual({ status: 404, code: 'SAFETY_001' })
        expect.soft(missing.message, `${name} ${op.name} 不在の文言`).toMatch(/\S/)
        for (const [state, id] of checks) {
          expect.soft(await operate(session, op, id), `${name} ${op.name} ${state}`).toEqual(missing)
        }
      }

      // 回答も同じ（同じスコープの人なら回答できる・終了済みと案内される ID でも）
      const missingAnswer = await call(session, 'POST', `${API_PATH}/${MISSING_ID}/respond`, { status: 'SAFE' })
      expect.soft({ status: missingAnswer.status, code: missingAnswer.code }, `${name} 回答 不在`).toEqual({ status: 404, code: 'SAFETY_001' })
      for (const [state, id] of checks) {
        expect.soft(await call(session, 'POST', `${API_PATH}/${id}/respond`, { status: 'SAFE' }), `${name} 回答 ${state}`).toEqual(missingAnswer)
      }

      const followup = { followupStatus: 'COMPLETED', note: 'intruder' }
      const missingFollowup = await call(session, 'PATCH', `${API_PATH}/followups/${MISSING_ID}`, followup)
      expect.soft({ status: missingFollowup.status, code: missingFollowup.code }, `${name} フォローアップ 不在`).toEqual({ status: 404, code: 'SAFETY_008' })
      expect.soft(await call(session, 'PATCH', `${API_PATH}/followups/${followupId}`, followup), `${name} フォローアップ 実在`).toEqual(missingFollowup)

      expect(stateOf([active, reminded, closed]), `${name} の操作のあとの状態`).toBe(before)

      // 画面の URL 直打ち。このスコープの画面と、他スコープの ADMIN は自分の管理する画面でも試す
      const entrances: Array<[string, SafetyScope, string]> = [['対象のスコープ', scope, ja('error.access_denied')]]
      if (actor === world.outsider) entrances.push(['自分のスコープ', ownScopeOfOutsider(type), ja('error.not_found')])
      for (const [where, entrance, refusal] of entrances) {
        const real = await viewByUrl(session, entrance, active, refusal)
        await expect(detail(session.page), `${name} ${where}`).toHaveCount(0)
        await expect(session.page.getByTestId('safety-respond-submit'), `${name} ${where}`).toHaveCount(0)
        expect(real.text, `${name} ${where} の画面`).not.toContain(title)
        expect(await session.page.content(), `${name} ${where} の HTML`).not.toContain(title)
        expect(real.toasts, `${name} ${where} の通知`).toEqual([expect.stringContaining(refusal)])
        expect(real.calls.filter((c) => /\/(results|unresponded|remind|close|bulk)$/.test(c)), `${name} ${where} の管理 API`).toEqual([])
        if (entrance === scope) for (const id of MANAGEMENT) await expect(session.page.getByTestId(id), `${name} ${id}`).toHaveCount(0)
        else {
          // 自分のスコープでは、実際に詳細を取りに行って 404 になる
          expect(real.failures).toEqual([`404 GET ${API_PATH}/{id}`])
          await expect(session.page.getByTestId('safety-check-detail-error')).toBeVisible()
        }
        await shot(session.page, `${type}-${actor.label}-${entrance === scope ? 'target' : 'own'}-real`)
        const missing = await viewByUrl(session, entrance, MISSING_ID, refusal)
        await shot(session.page, `${type}-${actor.label}-${entrance === scope ? 'target' : 'own'}-missing`)
        expect(real, `${name} ${where}: 実在と不在の画面`).toEqual(missing)
      }
      expect.soft(session.errors, `${name} のコンソールエラー`).toEqual([])
      await session.context.close()
    }
    expect(stateOf([active, reminded, closed]), '全員の操作のあとの状態').toBe(before)

    // 同じ ID・同じ本文を管理者が送ると全部通る。上の 404 は、要求の不備ではなく相手による
    const admin = await signIn(browser, world.admin)
    for (const op of operations(world.member)) expect((await operate(admin, op, active)).status, `管理者 ${op.name}`).toBe(op.success)
    expect((await call(admin, 'PATCH', `${API_PATH}/followups/${followupId}`, { followupStatus: 'COMPLETED', note: 'done' })).status).toBe(200)
    expect(sql(`SELECT followup_status, note FROM safety_response_followups WHERE id=${followupId};`)).toBe('COMPLETED\tdone')
    expect(sql(`SELECT status FROM safety_checks WHERE id=${active};`)).toBe('CLOSED')
    expect(sql(`SELECT status, message FROM safety_responses WHERE safety_check_id=${active} AND user_id=${world.member.id};`)).toBe('SAFE\tbulk')
  })

  // ── 同じスコープの人 ────────────────────────────────────────────────

  test(`${label(type)}: 一般メンバーは管理操作が 403 のままで、フォローアップは有無が分からず、テンプレートは読めるが書けない。GUEST はテンプレートを読めない`, async ({ browser }) => {
    const scope = scopeOf(type)
    const title = `Member-${type}-${RUN}`
    const { id, followupId } = await seedNeedSupport(scope, title)
    const templateName = `Template-${type}-${RUN}`
    const template = await must(world.admin, 'POST', `${API_PATH}/templates`, {
      templateName, title: `${templateName}-title`, message: `${templateName}-message`, scopeType: type, scopeId: scope.numericId,
    })
    const templateId = template.data.id as number
    templateIds.push(templateId)
    const templateRow = () => sql(`SELECT * FROM safety_check_templates WHERE id=${templateId};`)
    const templateBefore = templateRow()
    const before = stateOf([id])
    const listPath = `${API_PATH}/templates?scopeType=${type}&scopeId=${scope.numericId}`
    const followup = { followupStatus: 'COMPLETED', note: 'member' }
    const edit = { templateName: 'changed', title: 'changed', message: 'changed' }

    const member = await signIn(browser, world.member)
    for (const op of operations(world.member)) {
      const denied = await operate(member, op, id)
      expect.soft({ status: denied.status, code: denied.code }, `メンバー ${op.name} 実在`).toEqual({ status: 403, code: 'COMMON_002' })
      const missing = await operate(member, op, MISSING_ID)
      expect.soft({ status: missing.status, code: missing.code }, `メンバー ${op.name} 不在`).toEqual({ status: 404, code: 'SAFETY_001' })
    }
    const missingFollowup = await call(member, 'PATCH', `${API_PATH}/followups/${MISSING_ID}`, followup)
    expect({ status: missingFollowup.status, code: missingFollowup.code }).toEqual({ status: 404, code: 'SAFETY_008' })
    expect(await call(member, 'PATCH', `${API_PATH}/followups/${followupId}`, followup), 'メンバー フォローアップ 実在').toEqual(missingFollowup)
    expect(stateOf([id]), 'メンバーの操作のあとの状態').toBe(before)

    const list = await call(member, 'GET', listPath)
    expect(list.status).toBe(200)
    const listed = (JSON.parse(list.body) as { data: Array<{ id: number; templateName: string }> }).data
    expect(listed.find((t) => t.id === templateId)?.templateName).toBe(templateName)
    const read = await call(member, 'GET', `${API_PATH}/templates/${templateId}`)
    expect(read.status).toBe(200)
    expect(read.body).toContain(`${templateName}-message`)
    expect((await call(member, 'PATCH', `${API_PATH}/templates/${templateId}`, edit)).status).toBe(403)
    expect(templateRow()).toBe(templateBefore)

    // 画面では安否確認を開けるが、管理の操作・集計は無く、他の人の回答も見えない
    member.failures.length = 0
    member.calls.length = 0
    await openPage(member.page, `${scope.path}?check=${id}`)
    await expect(detail(member.page).getByRole('heading', { level: 2 })).toHaveText(title, { timeout: 30_000 })
    await expect(member.page.getByTestId('safety-respond-submit')).toBeEnabled()
    for (const testid of MANAGEMENT) await expect(member.page.getByTestId(testid), testid).toHaveCount(0)
    await expect(member.page.getByText(`help-${title}`)).toHaveCount(0)
    expect(member.calls.filter((c) => /\/(results|unresponded)$/.test(c))).toEqual([])
    expect(member.failures).toEqual([])
    expect(member.errors).toEqual([])
    await shot(member.page, `${type}-member`)

    for (const [name, actor] of [['在籍行の残る GUEST', world.enrolledGuest], ['在籍行の無い GUEST', world.guest]] as const) {
      const guest = await signIn(browser, actor)
      const deniedList = await call(guest, 'GET', listPath)
      expect.soft(deniedList.status, `${name} 一覧`).toBe(403)
      expect.soft(deniedList.body, `${name} 一覧`).not.toContain(templateName)
      if (actor === world.enrolledGuest) expect.soft(deniedList.code, `${name} 一覧`).toBe('SAFETY_010')
      for (const [method, body] of [['GET', undefined], ['PATCH', edit]] as const) {
        const missing = await call(guest, method, `${API_PATH}/templates/${MISSING_ID}`, body)
        expect.soft({ status: missing.status, code: missing.code }, `${name} ${method} 不在`).toEqual({ status: 404, code: 'SAFETY_006' })
        expect.soft(await call(guest, method, `${API_PATH}/templates/${templateId}`, body), `${name} ${method} 実在`).toEqual(missing)
      }
      expect(templateRow(), `${name} の操作のあとのテンプレート`).toBe(templateBefore)
    }
  })

  test(`${label(type)}: 管理者は画面から結果の閲覧・リマインド・終了ができ、在籍行の無い ADMIN も管理 5 操作は通る`, async ({ browser }) => {
    const scope = scopeOf(type)
    const title = `Manage-${type}-${RUN}`
    const { id } = await seedNeedSupport(scope, title)
    const session = await signIn(browser, world.admin)
    const { page } = session
    await openPage(page, `${scope.path}?check=${id}`)
    await expect(detail(page).getByRole('heading', { level: 2 })).toHaveText(title, { timeout: 30_000 })

    // 結果と未回答者
    const answers = page.getByTestId('safety-result-responses').getByRole('listitem')
    await expect(answers).toHaveCount(1)
    await expect(answers).toContainText(world.silent.nickname)
    await expect(answers).toContainText(`help-${title}`)
    await expect(page.getByTestId('safety-result-need-support').locator('p').first()).toHaveText('1')
    const waiting = page.getByTestId('safety-result-unresponded-users')
    await expect(waiting).toContainText(world.member.nickname)
    await expect(waiting).not.toContainText(world.silent.nickname)

    // リマインド。未回答者にだけ届く
    await page.getByTestId('safety-check-remind').click()
    await expect(page.locator('.p-toast-message', { hasText: ja('results.reminded') })).toBeVisible()
    await expect.poll(() => recipients(id, 'SAFETY_CHECK_REMINDER'), { timeout: 30_000 }).toContain(world.member.id)
    expect(recipients(id, 'SAFETY_CHECK_REMINDER')).not.toContain(world.silent.id)

    // 終了
    page.once('dialog', (d) => void d.accept())
    await page.getByTestId('safety-check-close').click()
    await expect(page.locator('.p-toast-message', { hasText: ja('results.ended') })).toBeVisible()
    await expect(page.getByTestId('safety-check-status')).toHaveText(ja('closed'))
    expect(sql(`SELECT status, closed_by FROM safety_checks WHERE id=${id};`)).toBe(`CLOSED\t${world.admin.id}`)
    await shot(page, `${type}-manage`)
    expect(session.failures).toEqual([])
    expect(session.errors).toEqual([])

    // 一覧・詳細の閲覧には在籍が要るので、在籍行の無い ADMIN は画面からは開けない。管理 5 操作は今までどおり通る
    const { id: other } = await seedNeedSupport(scope, `Bare-${type}-${RUN}`)
    const bare = await signIn(browser, bareAdmin)
    for (const op of operations(world.member)) expect((await operate(bare, op, other)).status, `在籍行の無い ADMIN ${op.name}`).toBe(op.success)
    expect(sql(`SELECT status, closed_by FROM safety_checks WHERE id=${other};`)).toBe(`CLOSED\t${bareAdmin.id}`)
  })
}

test('scopeType=GROUP では、同じ番号のチーム・組織の管理者でも発動できない', async ({ browser }) => {
  const admin = await signIn(browser, world.admin)
  for (const type of SCOPES) {
    const { numericId } = scopeOf(type)
    const title = `Group-${type}-${RUN}`
    const denied = await call(admin, 'POST', API_PATH, { title, scopeType: 'GROUP', scopeId: numericId })
    expect({ status: denied.status, code: denied.code }, type).toEqual({ status: 403, code: 'SAFETY_010' })
    expect(sql(`SELECT COUNT(*) FROM safety_checks WHERE title='${title}';`)).toBe('0')
    // scopeType だけを替えた同じ要求は通る
    expect((await call(admin, 'POST', API_PATH, { title, scopeType: type, scopeId: numericId })).status, type).toBe(201)
  }
})

test('残っている scopeType=GROUP の安否確認へは誰も回答できず、存在しない ID と同じ応答になる', async ({ browser }) => {
  // 発動の入口はふさがっているので、過去に作られた行を直接入れる。番号は、回答する人が属するチーム・組織と同じにする
  const checks = SCOPES.map((type) => {
    const id = Number(sql(`INSERT INTO safety_checks (scope_type, scope_id, title, created_by)
      VALUES ('GROUP', ${scopeOf(type).numericId}, 'LegacyGroup-${type}-${RUN}', ${world.admin.id}); SELECT LAST_INSERT_ID();`))
    groupCheckIds.push(id)
    return id
  })
  const before = stateOf(checks)
  for (const [name, actor] of [['管理者', world.admin], ['一般メンバー', world.member], ['在籍行の残る GUEST', world.enrolledGuest], ['どこにも属さない人', stranger]] as const) {
    const session = await signIn(browser, actor)
    const answer = { status: 'NEED_SUPPORT', message: 'group' }
    const missing = await call(session, 'POST', `${API_PATH}/${MISSING_ID}/respond`, answer)
    expect({ status: missing.status, code: missing.code }, `${name} 不在`).toEqual({ status: 404, code: 'SAFETY_001' })
    for (const id of checks) expect.soft(await call(session, 'POST', `${API_PATH}/${id}/respond`, answer), `${name} 実在`).toEqual(missing)
  }
  expect(stateOf(checks), '回答は保存されない').toBe(before)
})
