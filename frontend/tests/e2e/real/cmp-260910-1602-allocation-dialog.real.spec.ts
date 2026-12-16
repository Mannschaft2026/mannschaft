/**
 * CMP-260910-1602 実機 E2E — 予算割当ダイアログの必須検証と、保存失敗理由（BE の理由）の表示
 *
 * 対象画面: /admin/shift-budget/allocations（ダイアログ: AllocationFormModal）
 *
 * 受け入れ条件（台帳の完了条件 + PR #4736 の修正内容）
 *   AC-a 必須候補が未選択なら保存不可（disabled）となり、候補選択後に期間が未入力なら送信されず項目にエラーが出る
 *   AC-b BE が保存を拒否したとき、BE が返した理由（message）が画面に表示される
 *        - 通貨欄を空にして送信 → BE 400 COMMON_001「入力内容に不備があります」（fieldErrors: currency）
 *        - 同一スコープ・同一期間を重複作成 → BE 409 SHIFT_BUDGET_011「同一スコープのシフト予算割当が既に存在します」
 *   AC-c 終了日 < 開始日は送信前に止まる
 *   AC-d 正常な入力では保存でき、一覧に出る（作成 → 備考を保持したまま金額を更新）
 *   ロール横断: 組織 ADMIN / BUDGET_ADMIN を委譲された MEMBER / BUDGET_VIEW のみの MEMBER / 非所属
 *
 * 方針: 対象操作（候補の選択・ダイアログの入力・保存・一覧確認）は全て画面で行う。API はログイン・前提データ
 *       （会計年度・費目・MEMBER 加入）の作成・結果の裏取り・後始末にだけ使う。
 *       page.route などによる API 横取りは使わない。
 *
 * 前提: feature.shift-budget.enabled=true の BE（既定は OFF のため、検証用 BE を別ポートで起動して実施する）
 *
 * 実行例:
 *   BASE_URL=http://localhost:3002 API_BASE_URL=http://localhost:8081 \
 *     npx playwright test tests/e2e/real/cmp-260910-1602-allocation-dialog.real.spec.ts
 */

import {
  test,
  expect,
  request as pwRequest,
  type APIRequestContext,
  type Browser,
  type Locator,
  type Page,
} from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import { createActor, createOrg, joinAsMember, openAs as openActorAs, type Actor } from './helpers/n1p1-world'

test.use({ storageState: { cookies: [], origins: [] } })

const API_BASE_URL = process.env.API_BASE_URL ?? 'http://localhost:8080'
const BE_API = `${API_BASE_URL}/api/v1`
const SHOT = process.env.EVIDENCE_DIR ?? '../docs/evidence/CMP-260910-1602'
const RUN_TAG = `R${Date.now().toString(36)}`
const NOTE = `${RUN_TAG} 備考(更新後も保持されること)`
const PERIOD_START = '2045-04-01'
const PERIOD_END = '2045-04-30'
const MEMBER_PERIOD_START = '2045-05-01'
// 0 は有効な配分額。任意の team/project と併せ、選択しない値が null のまま保存されることを実機で固定する。
const AMOUNT = 0
const AMOUNT_UPDATED = 150000

test.describe.configure({ mode: 'serial' })
test.setTimeout(120_000)

let api: APIRequestContext
let adminToken = ''
let orgId = 0
let orgSlug = ''
let orgName = ''
let fiscalYearId = 0
let categoryId = 0
let organizationProjectId = 0
let adminActor: Actor
let memberActor: Actor
let viewerActor: Actor
let outsiderActor: Actor
const permissionGroupIds = new Set<number>()
let adminPage: Page
let memberPage: Page
let viewerPage: Page
let outsiderPage: Page
const createdAllocationIds = new Set<number>()

function bearer(token: string, withOrg = false): Record<string, string> {
  return {
    Authorization: `Bearer ${token}`,
    'Content-Type': 'application/json',
    ...(withOrg ? { 'X-Organization-Id': String(orgId) } : {}),
  }
}

async function loginToken(cred: { email: string; password: string }): Promise<{ token: string; id: number }> {
  for (let attempt = 0; attempt < 6; attempt++) {
    const res = await api.post(`${BE_API}/auth/login`, { data: cred })
    if (res.status() === 429) {
      await new Promise(r => setTimeout(r, 15_000))
      continue
    }
    expect(res.status(), `login(${cred.email}) は 200`).toBe(200)
    const token = ((await res.json()) as { data: { accessToken: string } }).data.accessToken
    const me = await api.get(`${BE_API}/users/me`, { headers: bearer(token) })
    return { token, id: ((await me.json()) as { data: { id: number } }).data.id }
  }
  throw new Error(`login(${cred.email}) が 429 のまま`)
}

/** 実ログイン済み・専用組織スコープ注入済みの Page を作る。 */
async function openAs(browser: Browser, actor: Actor): Promise<Page> {
  const { page } = await openActorAs(browser, actor)
  await page.evaluate(({ id, name }) => {
    localStorage.setItem('currentScope', JSON.stringify({ type: 'organization', id: String(id), name }))
  }, { id: orgId, name: orgName })
  return page
}

async function gotoAllocations(page: Page) {
  await page.goto('/admin/shift-budget/allocations')
  await waitForHydration(page)
}

/** ダイアログ内で、ラベル文言を含む項目の入力欄を返す。 */
function field(dialog: Locator, label: string): Locator {
  return dialog
    .locator(`xpath=.//label[contains(normalize-space(.),"${label}")]/following-sibling::*[1]`)
    .locator('xpath=self::input | .//input | .//textarea | self::textarea')
    .first()
}

/** InputNumber に入力する。null は欄を空にする。 */
async function setNumber(input: Locator, value: number | null) {
  await input.click()
  await input.fill(value === null ? '' : String(value))
  await input.press('Tab')
}

/** 作成ダイアログの数値以外の項目に入力する。候補 ID は UI の select 経由で選ぶ。 */
async function fillCreate(
  dialog: Locator,
  v: { start?: string; end?: string; amount?: number; currency?: string; note?: string },
) {
  if (v.start !== undefined) await field(dialog, '開始日').fill(v.start)
  if (v.end !== undefined) await field(dialog, '終了日').fill(v.end)
  if (v.amount !== undefined) await setNumber(field(dialog, '配分額'), v.amount)
  if (v.currency !== undefined) await field(dialog, '通貨').fill(v.currency)
  if (v.note !== undefined) await field(dialog, '備考').fill(v.note)
}

/**
 * 正規 UI の候補を名前ではなく fixture が作った ID で選ぶ。
 * 年度を選ぶと費目候補が再読込されるため、その応答を待ってから費目を選択する。
 */
async function selectRequiredOptions(dialog: Locator) {
  const fiscal = dialog.getByTestId('allocation-fiscal-year')
  const category = dialog.getByTestId('allocation-category')
  await expect(fiscal, '会計年度は生 ID 欄ではなく選択欄').toBeVisible()
  await expect(category, '費目は生 ID 欄ではなく選択欄').toBeVisible()
  await fiscal.selectOption(String(fiscalYearId))
  await expect.poll(async () => category.locator(`option[value="${categoryId}"]`).count()).toBe(1)
  await category.selectOption(String(categoryId))
}

/** 作成候補の初期ロード完了を待ち、任意のチーム・プロジェクトが未選択であることを確認する。 */
async function expectOptionsReady(dialog: Locator) {
  await expect(dialog.getByTestId('allocation-options-loading')).toHaveCount(0)
  await expect(dialog.getByTestId('allocation-fiscal-year')).toBeEnabled()
  await expect(dialog.getByTestId('allocation-team').locator('option:checked')).toHaveText('組織全体')
  await expect(dialog.getByTestId('allocation-project').locator('option:checked')).toHaveText('プロジェクトなし')
}

/** 組織スコープのプロジェクト候補を正規の select で選ぶ。 */
async function selectOrganizationProject(dialog: Locator) {
  const project = dialog.getByTestId('allocation-project')
  await expect.poll(async () => project.locator(`option[value="${organizationProjectId}"]`).count()).toBe(1)
  await project.selectOption(String(organizationProjectId))
}

/** 保存ボタンを押し、その間に飛んだ割当作成 POST（無ければ null）を返す。 */
async function clickSaveAndCapturePost(page: Page, dialog: Locator): Promise<{ status: number; body: string } | null> {
  let captured: { status: number; body: string } | null = null
  const waiter = (async () => {
    try {
      const res = await page.waitForResponse(
        r => r.request().method() === 'POST' && /\/shift-budget\/allocations$/.test(new URL(r.url()).pathname),
        { timeout: 4_000 },
      )
      captured = { status: res.status(), body: await res.text() }
    }
    catch {
      // 送信されなかった（= クライアント検証で止まった）場合はタイムアウトする。captured は null のまま返す。
    }
  })()
  await dialog.getByRole('button', { name: '保存' }).click()
  await waiter
  return captured
}

/** disabled の保存ボタンでは割当作成 POST が発火しないことを短時間観測する。 */
async function expectNoCreatePost(page: Page) {
  let observed = false
  const listener = (request: { method(): string; url(): string }) => {
    if (request.method() === 'POST' && /\/shift-budget\/allocations$/.test(new URL(request.url()).pathname)) observed = true
  }
  page.on('request', listener)
  await page.waitForTimeout(300)
  page.off('request', listener)
  expect(observed, 'disabled の保存ボタンでは割当作成 POST は発火しない').toBe(false)
}

test.beforeAll(async ({ browser }) => {
  api = await pwRequest.newContext()
  // 共有 seed 組織・利用者を変更しない。権限を含む全前提を今回の RUN_TAG 専用データで閉じる。
  adminActor = await createActor(`allocadm${RUN_TAG}`)
  memberActor = await createActor(`allocmem${RUN_TAG}`)
  viewerActor = await createActor(`allocview${RUN_TAG}`)
  outsiderActor = await createActor(`allocout${RUN_TAG}`)
  const org = await createOrg(adminActor, `${RUN_TAG} 予算割当E2E`, 'PRIVATE')
  orgId = org.numericId
  orgSlug = org.slug
  orgName = org.name
  adminToken = (await loginToken(adminActor)).token

  await joinAsMember('organizations', adminActor, orgSlug, memberActor)
  await joinAsMember('organizations', adminActor, orgSlug, viewerActor)

  // MEMBER への委譲はロール昇格ではなく、組織内の権限グループで行う。
  const catalog = await api.get(`${BE_API}/permissions?scopeType=ORGANIZATION&scopeId=${orgId}`, { headers: bearer(adminToken) })
  expect(catalog.status(), `組織権限カタログ取得は 200（${await catalog.text()}）`).toBe(200)
  const permissions = ((await catalog.json()) as { data: Array<{ id: number; name: string }> }).data
  const permissionId = (name: 'BUDGET_ADMIN' | 'BUDGET_VIEW') => {
    const id = permissions.find((permission) => permission.name === name)?.id
    expect(id, `${name} が組織権限カタログにある`).toBeTruthy()
    return id!
  }
  const budgetAdmin = await api.post(`${BE_API}/organizations/${orgSlug}/permission-groups`, {
    headers: bearer(adminToken),
    data: { name: `${RUN_TAG} budget-admin`, targetRole: 'MEMBER', permissionIds: [permissionId('BUDGET_ADMIN'), permissionId('BUDGET_VIEW')] },
  })
  expect(budgetAdmin.status(), `BUDGET_ADMIN 権限グループ作成は 201（${await budgetAdmin.text()}）`).toBe(201)
  const budgetAdminGroupId = ((await budgetAdmin.json()) as { data: { id: number } }).data.id
  permissionGroupIds.add(budgetAdminGroupId)
  const member = await loginToken(memberActor)
  const assignAdmin = await api.put(`${BE_API}/organizations/${orgSlug}/members/${member.id}/permission-groups`, {
    headers: bearer(adminToken), data: { groupIds: [budgetAdminGroupId] },
  })
  expect(assignAdmin.status(), `MEMBER への BUDGET_ADMIN 委譲は 200（${await assignAdmin.text()}）`).toBe(200)

  const budgetView = await api.post(`${BE_API}/organizations/${orgSlug}/permission-groups`, {
    headers: bearer(adminToken),
    data: { name: `${RUN_TAG} budget-view`, targetRole: 'MEMBER', permissionIds: [permissionId('BUDGET_VIEW')] },
  })
  expect(budgetView.status(), `BUDGET_VIEW 権限グループ作成は 201（${await budgetView.text()}）`).toBe(201)
  const budgetViewGroupId = ((await budgetView.json()) as { data: { id: number } }).data.id
  permissionGroupIds.add(budgetViewGroupId)
  const viewer = await loginToken(viewerActor)
  const assignView = await api.put(`${BE_API}/organizations/${orgSlug}/members/${viewer.id}/permission-groups`, {
    headers: bearer(adminToken), data: { groupIds: [budgetViewGroupId] },
  })
  expect(assignView.status(), `MEMBER への BUDGET_VIEW 付与は 200（${await assignView.text()}）`).toBe(200)

  const permissionsOf = async (actor: Actor) => {
    const token = (await loginToken(actor)).token
    const res = await api.get(`${BE_API}/organizations/${orgSlug}/me/permissions`, { headers: bearer(token) })
    expect(res.status(), `${actor.label} の組織権限照会は 200`).toBe(200)
    return ((await res.json()) as { data: { permissions: string[] } }).data.permissions
  }
  expect(await permissionsOf(adminActor), 'ADMIN は BUDGET_ADMIN を持つ').toContain('BUDGET_ADMIN')
  expect(await permissionsOf(memberActor), '委譲された MEMBER は BUDGET_ADMIN を持つ').toContain('BUDGET_ADMIN')
  const viewerPermissions = await permissionsOf(viewerActor)
  expect(viewerPermissions, '閲覧専用 MEMBER は BUDGET_VIEW を持つ').toContain('BUDGET_VIEW')
  expect(viewerPermissions, '閲覧専用 MEMBER は BUDGET_ADMIN を持たない').not.toContain('BUDGET_ADMIN')

  // --- 前提データ: 会計年度・費目（BE は存在を FK で見ないが、実運用に近い実在 ID を使う） ---
  const fy = await api.post(`${BE_API}/organizations/${orgId}/budget/fiscal-years`, {
    headers: bearer(adminToken),
    data: { name: `${RUN_TAG} 会計年度`, startDate: '2045-04-01', endDate: '2046-03-31' },
  })
  expect(fy.status(), `会計年度作成は 201（${await fy.text()}）`).toBe(201)
  fiscalYearId = ((await fy.json()) as { data: { id: number } }).data.id

  const cat = await api.post(
    `${BE_API}/budget/fiscal-years/${fiscalYearId}/categories?scopeId=${orgId}&scopeType=ORGANIZATION`,
    {
      headers: bearer(adminToken),
      data: { fiscalYearId, name: `${RUN_TAG} 費目`, categoryType: 'EXPENSE' },
    },
  )
  expect(cat.status(), `費目作成は 201（${await cat.text()}）`).toBe(201)
  categoryId = ((await cat.json()) as { data: { id: number } }).data.id

  // チーム所属の準備は本試験の認可主題から外れるため、組織プロジェクトを通常 API で作成して候補選択を実証する。
  const project = await api.post(`${BE_API}/organizations/${orgSlug}/projects`, {
    headers: bearer(adminToken), data: { title: `${RUN_TAG} 割当用プロジェクト` },
  })
  expect(project.status(), `組織プロジェクト作成は 201（${await project.text()}）`).toBe(201)
  organizationProjectId = ((await project.json()) as { data: { id: number } }).data.id

  adminPage = await openAs(browser, adminActor)
  memberPage = await openAs(browser, memberActor)
  viewerPage = await openAs(browser, viewerActor)
  outsiderPage = await openAs(browser, outsiderActor)
})

/** 後始末は失敗しても残りを続けるが、握りつぶさず警告に残す。 */
async function cleanup(label: string, run: () => Promise<{ status(): number }>) {
  try {
    const res = await run()
    if (![200, 204, 404].includes(res.status())) console.warn(`[後始末] ${label}: ${res.status()}`)
  }
  catch (e) {
    console.warn(`[後始末] ${label} に失敗: ${String(e)}`)
  }
}

test.afterAll(async () => {
  // 自分が作った分だけ削除する
  for (const id of createdAllocationIds) {
    await cleanup('delete', () => api.delete(`${BE_API}/shift-budget/allocations/${id}`, { headers: bearer(adminToken, true) }))
  }
  for (const actor of [memberActor, viewerActor]) {
    if (actor) await cleanup(`permission-unassign:${actor.label}`, () => api.put(`${BE_API}/organizations/${orgSlug}/members/${actor.id}/permission-groups`, { headers: bearer(adminToken), data: { groupIds: [] } }))
  }
  for (const id of permissionGroupIds) {
    await cleanup(`permission-group:${id}`, () => api.delete(`${BE_API}/organizations/${orgSlug}/permission-groups/${id}`, { headers: bearer(adminToken) }))
  }
  for (const actor of [memberActor, viewerActor]) {
    if (actor) await cleanup(`member:${actor.label}`, () => api.delete(`${BE_API}/organizations/${orgSlug}/members/${actor.id}`, { headers: bearer(adminToken) }))
  }
  if (categoryId) {
    await cleanup('category', () => api.delete(`${BE_API}/budget/categories/${categoryId}?scopeId=${orgId}&scopeType=ORGANIZATION`, { headers: bearer(adminToken) }))
  }
  if (fiscalYearId) {
    await cleanup('fiscal-year', () => api.delete(`${BE_API}/budget/fiscal-years/${fiscalYearId}?scopeId=${orgId}&scopeType=ORGANIZATION`, { headers: bearer(adminToken) }))
  }
  if (organizationProjectId) {
    await cleanup('project', () => api.delete(`${BE_API}/organizations/${orgSlug}/projects/${organizationProjectId}`, { headers: bearer(adminToken) }))
  }
  if (orgSlug) await cleanup('organization', () => api.delete(`${BE_API}/organizations/${orgSlug}`, { headers: bearer(adminToken) }))
  for (const p of [adminPage, memberPage, viewerPage, outsiderPage]) await p?.context().close()
  await api?.dispose()
})

test('ALLOC-01 (AC-a・権限あり): 必須候補が未選択なら保存不可で、候補選択後に期間が未入力なら送信されずエラーになる', async () => {
  const page = adminPage
  await gotoAllocations(page)

  const create = page.getByRole('button', { name: '新規割当' })
  await expect(create, '組織 ADMIN には「新規割当」ボタンが見える').toBeVisible({ timeout: 30_000 })
  await create.click()

  const dialog = page.getByRole('dialog')
  await expect(dialog).toBeVisible()
  await expectOptionsReady(dialog)
  const save = dialog.getByRole('button', { name: '保存' })
  await expect(save, '会計年度・費目が未選択の間は保存できない').toBeDisabled()
  await expectNoCreatePost(page)

  // 年度・費目は select で選択し、期間は空のまま保存する。team/project は null のまま。
  await selectRequiredOptions(dialog)
  await fillCreate(dialog, { amount: AMOUNT })
  const posted = await clickSaveAndCapturePost(page, dialog)

  expect(posted, '必須項目が欠けているので割当作成 POST は送信されない').toBeNull()
  await expect(dialog, 'ダイアログは開いたまま').toBeVisible()
  await expect(page.getByTestId('allocation-error-period_start')).toHaveText('開始日を入力してください')
  await expect(page.getByTestId('allocation-error-period_end')).toHaveText('終了日を入力してください')
  await page.screenshot({ path: SHOT + '/alloc-01-required.png', fullPage: false })
})

test('ALLOC-02 (AC-c): 終了日が開始日より前なら送信前に止まり、終了日の項目にエラーが出る', async () => {
  const page = adminPage
  const dialog = page.getByRole('dialog')
  await expect(dialog).toBeVisible()
  await selectRequiredOptions(dialog)
  await fillCreate(dialog, { start: '2045-04-30', end: '2045-04-01' })
  const posted = await clickSaveAndCapturePost(page, dialog)

  expect(posted, '期間が逆転しているので POST は送信されない').toBeNull()
  await expect(dialog).toBeVisible()
  await expect(page.getByTestId('allocation-error-period_end')).toHaveText('終了日は開始日以降にしてください')
  await expect(page.getByTestId('allocation-error-period_start'), '開始日欄は入力済みなのでエラーなし').toHaveCount(0)
})

test('ALLOC-03 (AC-b): BE が項目エラー(400)で拒否したら、BE の理由がダイアログに表示される（通貨欄を空にした送信）', async () => {
  const page = adminPage
  const dialog = page.getByRole('dialog')
  await expect(dialog).toBeVisible()
  await selectRequiredOptions(dialog)
  // 画面の検証を通る正当な入力で、BE の検証(@Size(min=3) の通貨)だけが拒否する
  await fillCreate(dialog, {
    start: PERIOD_START, end: PERIOD_END,
    amount: AMOUNT, currency: '', note: NOTE,
  })
  const posted = await clickSaveAndCapturePost(page, dialog)

  expect(posted, '割当作成 POST が BE へ送信される').not.toBeNull()
  expect(posted!.status, 'BE は 400 で拒否する').toBe(400)
  const beMessage = (JSON.parse(posted!.body) as { error: { code: string; message: string } }).error
  expect(beMessage.code).toBe('COMMON_001')

  const formError = page.getByTestId('allocation-form-error')
  await expect(formError, 'BE が返した message がダイアログ内に出る').toHaveText(beMessage.message)
  await expect(formError).toHaveText('入力内容に不備があります')
  await expect(dialog, '拒否されたのでダイアログは開いたまま（入力は保持）').toBeVisible()
  await expect(field(dialog, '備考')).toHaveValue(NOTE)
  await formError.scrollIntoViewIfNeeded()
  await page.screenshot({ path: SHOT + '/alloc-03-be-400.png' })
})

test('ALLOC-04 (AC-d): 正常な入力で保存でき、ダイアログが閉じて一覧に出る（永続化は API でも裏取り）', async () => {
  const page = adminPage
  const dialog = page.getByRole('dialog')
  await expect(dialog).toBeVisible()
  await selectRequiredOptions(dialog)
  await fillCreate(dialog, { currency: 'JPY' })
  const posted = await clickSaveAndCapturePost(page, dialog)

  expect(posted?.status, '作成は 201').toBe(201)
  const id = (JSON.parse(posted!.body) as { data: { id: number } }).data.id
  createdAllocationIds.add(id)

  await expect(page.getByText('割当を作成しました').first(), '成功通知').toBeVisible()
  await expect(dialog, '保存後にダイアログが閉じる').toBeHidden()
  const row = page.locator('tbody tr', { hasText: `${PERIOD_START} 〜 ${PERIOD_END}` })
  await expect(row, '一覧に新しい割当が 1 行出る').toHaveCount(1)
  await expect(row).toContainText(`${AMOUNT.toLocaleString('en-US')} JPY`)
  await page.screenshot({ path: SHOT + '/alloc-04-created.png' })

  // 裏取り（結果確認のみ）: BE に保存されている
  const get = await api.get(`${BE_API}/shift-budget/allocations/${id}`, { headers: bearer(adminToken, true) })
  const saved = ((await get.json()) as { data: {
    allocated_amount: number; note: string; fiscal_year_id: number; budget_category_id: number
    team_id: number | null; project_id: number | null
  } }).data
  expect(saved.allocated_amount).toBe(AMOUNT)
  expect(saved.note).toBe(NOTE)
  expect(saved.fiscal_year_id).toBe(fiscalYearId)
  expect(saved.budget_category_id).toBe(categoryId)
  expect(saved.team_id, '任意のチームを選ばないと組織全体(null)で保存される').toBeNull()
  expect(saved.project_id, '任意のプロジェクトを選ばないと null で保存される').toBeNull()
})

test('ALLOC-05 (AC-b): 同一スコープ・同一期間の重複作成を BE が 409 で拒否し、その理由がダイアログに表示される', async () => {
  const page = adminPage
  await page.getByRole('button', { name: '新規割当' }).click()
  const dialog = page.getByRole('dialog')
  await expect(dialog).toBeVisible()
  await expectOptionsReady(dialog)
  await selectRequiredOptions(dialog)
  await fillCreate(dialog, {
    start: PERIOD_START, end: PERIOD_END, amount: AMOUNT, currency: 'JPY',
  })
  const posted = await clickSaveAndCapturePost(page, dialog)

  expect(posted?.status, 'BE は重複を 409 で拒否する').toBe(409)
  const err = (JSON.parse(posted!.body) as { error: { code: string; message: string } }).error
  expect(err.code).toBe('SHIFT_BUDGET_011')

  const formError = page.getByTestId('allocation-form-error')
  await expect(formError, 'BE が返した理由がダイアログ内に残る').toHaveText(err.message)
  await expect(formError).toHaveText('同一スコープのシフト予算割当が既に存在します')
  await expect(dialog, 'ダイアログは開いたまま').toBeVisible()
  await formError.scrollIntoViewIfNeeded()
  await page.screenshot({ path: SHOT + '/alloc-05-be-409.png' })

  // 閉じた後も一覧は 1 行のまま（二重作成されていない）
  await dialog.getByRole('button', { name: 'キャンセル' }).click()
  await expect(dialog).toBeHidden()
  await expect(page.locator('tbody tr', { hasText: `${PERIOD_START} 〜 ${PERIOD_END}` })).toHaveCount(1)
})

test('ALLOC-06 (AC-d): 作成した割当を、備考を保持したまま金額だけ更新でき、一覧に反映される', async () => {
  const page = adminPage
  const row = page.locator('tbody tr', { hasText: `${PERIOD_START} 〜 ${PERIOD_END}` })
  await row.getByRole('button', { name: '割当を編集' }).click()

  const dialog = page.getByRole('dialog')
  await expect(dialog).toBeVisible()
  await expect(field(dialog, '備考'), '編集ダイアログに既存の備考が保持されている').toHaveValue(NOTE)
  await setNumber(field(dialog, '配分額'), AMOUNT_UPDATED)

  let captured: { status: number } | null = null
  const waiter = page
    .waitForResponse(r => r.request().method() === 'PUT' && /\/shift-budget\/allocations\/\d+$/.test(new URL(r.url()).pathname))
    .then((r) => { captured = { status: r.status() } })
  await dialog.getByRole('button', { name: '保存' }).click()
  await waiter
  expect(captured!.status, '更新は 200').toBe(200)

  await expect(page.getByText('割当を更新しました').first()).toBeVisible()
  await expect(dialog).toBeHidden()
  await expect(
    page.locator('tbody tr', { hasText: `${PERIOD_START} 〜 ${PERIOD_END}` }),
    '一覧の金額が更新後の値になる',
  ).toContainText(`${AMOUNT_UPDATED.toLocaleString('en-US')} JPY`)

  const [id] = [...createdAllocationIds]
  const get = await api.get(`${BE_API}/shift-budget/allocations/${id}`, { headers: bearer(adminToken, true) })
  const saved = ((await get.json()) as { data: { allocated_amount: number; note: string; version: number } }).data
  expect(saved.allocated_amount).toBe(AMOUNT_UPDATED)
  expect(saved.note, '更新後も備考が保持されている').toBe(NOTE)
  expect(saved.version, '楽観ロックの version が進んでいる').toBeGreaterThan(0)
})

test('ALLOC-07 (委譲 MEMBER): BUDGET_ADMIN を持つ MEMBER が年度・費目・組織プロジェクトを選択し、同日割当を作成できる', async () => {
  const page = memberPage
  await gotoAllocations(page)

  const create = page.getByRole('button', { name: '新規割当' })
  await expect(create, 'BUDGET_ADMIN を委譲された MEMBER に作成導線が見える').toBeVisible({ timeout: 30_000 })
  await create.click()
  const dialog = page.getByRole('dialog')
  await expectOptionsReady(dialog)
  await selectRequiredOptions(dialog)
  await selectOrganizationProject(dialog)
  await fillCreate(dialog, { start: MEMBER_PERIOD_START, end: MEMBER_PERIOD_START, amount: 0, currency: 'JPY', note: `${RUN_TAG} delegated member` })
  const posted = await clickSaveAndCapturePost(page, dialog)
  expect(posted?.status, '委譲 MEMBER の作成は 201').toBe(201)
  const created = (JSON.parse(posted!.body) as { data: { id: number; fiscal_year_id: number; budget_category_id: number; project_id: number | null; period_start: string; period_end: string } }).data
  const id = created.id
  createdAllocationIds.add(id)
  expect(created.fiscal_year_id, '応答の年度IDは select 選択値').toBe(fiscalYearId)
  expect(created.budget_category_id, '応答の費目IDは select 選択値').toBe(categoryId)
  expect(created.project_id, '応答のプロジェクトIDは select 選択値').toBe(organizationProjectId)
  expect(created.period_start, '開始日').toBe(MEMBER_PERIOD_START)
  expect(created.period_end, '開始日=終了日の同日割当を許容する').toBe(MEMBER_PERIOD_START)
  await expect(page.getByText('割当を作成しました').first()).toBeVisible()
  await expect(page.locator('tbody tr', { hasText: `${MEMBER_PERIOD_START} 〜 ${MEMBER_PERIOD_START}` })).toHaveCount(1)
  await page.screenshot({ path: SHOT + '/alloc-07-delegated-member.png' })
})

test('ALLOC-08 (閲覧のみ MEMBER): 一覧は見えるが新規割当の導線は出ない', async () => {
  const page = viewerPage
  await gotoAllocations(page)

  await expect(page.getByTestId('shift-budget-allocations-error-state'), 'BUDGET_VIEW だけなら一覧取得は拒否されない').toHaveCount(0)
  await expect(page.locator('tbody tr', { hasText: `${PERIOD_START} 〜 ${PERIOD_END}` }), 'ADMIN が作成した割当は閲覧できる').toHaveCount(1)
  await expect(page.getByRole('button', { name: '新規割当' }), 'BUDGET_ADMIN のない閲覧専用 MEMBER に作成導線は出ない').toHaveCount(0)
  await page.screenshot({ path: SHOT + '/alloc-08-viewer.png' })
})

test('ALLOC-09 (非所属): 専用組織スコープで直打ちしても拒否通知付きでダッシュボードへ戻り、一覧取得を起動しない', async () => {
  const page = outsiderPage
  const listRequests: string[] = []
  const captureListRequest = (request: { method(): string; url(): string }) => {
    // HTML の直打ちは含めず、実際の一覧 API だけを観測する。
    if (request.method() === 'GET' && new URL(request.url()).pathname === '/api/v1/shift-budget/allocations') {
      listRequests.push(request.url())
    }
  }
  page.on('request', captureListRequest)
  try {
    // 5 秒間の拒否トーストを捉えるため、別の hydration 待ちは挟まず遷移と表示を直接待つ。
    await page.goto('/admin/shift-budget/allocations')
    await expect(page, '閲覧権限がない非所属者はダッシュボードへ戻る').toHaveURL(/\/dashboard(?:\?|$)/, { timeout: 30_000 })
    const denialTitle = page.getByText('アクセスできません', { exact: true })
    const denialBody = page.getByText('管理者権限が必要です', { exact: true })
    await expect(denialTitle, '権限不足の拒否通知が出る').toBeVisible()
    await expect(denialBody, '拒否理由が表示される').toBeVisible()
    console.log(`[ALLOC-09 非所属の画面文言] ${page.url()} / ${await denialTitle.innerText()} / ${await denialBody.innerText()}`)
    await page.screenshot({ path: SHOT + '/alloc-09-outsider.png' })
    await expect(page.getByText('割当が登録されていません')).toHaveCount(0)
    await expect(page.getByText(`${PERIOD_START} 〜 ${PERIOD_END}`), '非所属者に専用組織の割当は見えない').toHaveCount(0)
    await expect(page.getByRole('button', { name: '新規割当' }), '「新規割当」の導線が出ない').toHaveCount(0)
    expect(listRequests, '入口ガードで拒否し、専用組織の割当一覧取得を起動しない').toEqual([])
  }
  finally {
    page.off('request', captureListRequest)
  }
})
