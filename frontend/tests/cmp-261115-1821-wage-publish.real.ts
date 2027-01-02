import { expect, test, type BrowserContext } from '@playwright/test'
import { API, RUN, gotoAndHydrate, openAs, sql, type ApiBody, type Scope } from './e2e/real/helpers/n1p1-world'

type Actor = { id: number, email: string, password: string, token: string, nickname: string, label: string }
const state: { admin?: Actor, member?: Actor, org?: Scope, team?: Scope, year?: number, category?: number, allocation?: number, position?: number, schedule?: number, slot?: number, context?: BrowserContext } = {}
const date = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Tokyo' }).format(new Date(Date.now() + 10 * 86400_000))
function positiveId(value: unknown): number {
  if (typeof value !== 'number' || !Number.isSafeInteger(value) || value <= 0) throw new Error('作成した資産のIDが不正です')
  return value
}

async function request(actor: Actor, method: string, endpoint: string, body?: unknown, orgId?: number): Promise<{ status: number, body: ApiBody }> {
  const headers: Record<string, string> = { 'content-type': 'application/json', authorization: `Bearer ${actor.token}` }
  if (orgId) headers['X-Organization-Id'] = String(orgId)
  const response = await fetch(`${API}${endpoint}`, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) })
  const text = await response.text()
  return { status: response.status, body: text ? JSON.parse(text) : null }
}
async function must(actor: Actor, method: string, endpoint: string, body?: unknown): Promise<ApiBody> {
  const response = await request(actor, method, endpoint, body)
  if (![200, 201, 204].includes(response.status)) throw new Error(`前提API失敗: ${response.status}`)
  return response.body
}
async function existingActor(email: string, password: string): Promise<Actor> {
  const login = await fetch(`${API}/api/v1/auth/login`, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ email, password }) })
  if (!login.ok) throw new Error(`専用利用者の認証失敗: ${login.status}`)
  const token = (await login.json()).data.accessToken as string
  const response = await fetch(`${API}/api/v1/users/me`, { headers: { authorization: `Bearer ${token}` } })
  if (!response.ok) throw new Error(`専用利用者の確認失敗: ${response.status}`)
  const user = (await response.json()).data
  if (!Number.isSafeInteger(user.id) || user.id <= 0 || user.systemRole === 'SYSTEM_ADMIN') throw new Error('専用利用者の状態が不正')
  return { id: user.id, email, password, token, nickname: user.nickname, label: 'dedicated' }
}
async function orgApi(method: string, endpoint: string, body?: unknown): Promise<{ status: number, body: ApiBody }> {
  if (!state.admin || !state.org) throw new Error('組織の前提が未作成')
  return request(state.admin, method, endpoint, body, state.org.numericId)
}
test.use({ storageState: { cookies: [], origins: [] } })
test.beforeAll(async () => {
  test.setTimeout(600_000)
  for (const key of ['BASE_URL', 'API_BASE_URL', 'N1P1_MYSQL_CONTAINER', 'N1P1_MYSQL_DATABASE', 'N1P1_VALKEY_CONTAINER']) {
    if (!process.env[key]) throw new Error(`隔離検証環境の ${key} が必要です`)
  }
  if (process.env.CMP1821_ISOLATED !== '1') throw new Error('隔離環境であることの明示 CMP1821_ISOLATED=1 が必要です')
  if (process.env.N1P1_MYSQL_CONTAINER === 'mannschaft-mysql' || process.env.N1P1_VALKEY_CONTAINER === 'mannschaft-valkey') {
    throw new Error('共有開発コンテナは使用できません')
  }
  for (const key of ['BASE_URL', 'API_BASE_URL']) {
    const url = new URL(process.env[key]!)
    if (url.protocol !== 'http:' || url.username || url.password || !['localhost', '127.0.0.1'].includes(url.hostname) || !url.port || ['3000', '8080', '8082'].includes(url.port)) {
      throw new Error(`${key} には隔離環境のローカル専用ポートが必要です`)
    }
  }
  if (new URL(process.env.BASE_URL!).hostname !== new URL(process.env.API_BASE_URL!).hostname) throw new Error('FEとBEのホストを一致させてください')
  if (sql("SELECT is_enabled FROM feature_flags WHERE flag_key='FEATURE_EXTENDED_SCOPE_ENABLED';") !== '1') {
    throw new Error('隔離環境の FEATURE_EXTENDED_SCOPE_ENABLED を事前に有効にしてください')
  }
  if (process.env.CMP1821_DEDICATED_USERS !== '1') throw new Error('専用利用者の明示 CMP1821_DEDICATED_USERS=1 が必要です')
  const keys = ['TEST_ADMIN_EMAIL', 'TEST_ADMIN_PASSWORD', 'TEST_USER_EMAIL', 'TEST_USER_PASSWORD', 'CMP1821_ADMIN_NICKNAME', 'CMP1821_USER_NICKNAME'] as const
  if (keys.some(key => !process.env[key])) throw new Error('専用利用者の認証設定が必要です')
  if (process.env.TEST_ADMIN_EMAIL === process.env.TEST_USER_EMAIL || ['e2e-admin@test.mannschaft.local', 'e2e-user@test.mannschaft.local'].includes(process.env.TEST_ADMIN_EMAIL!) || ['e2e-admin@test.mannschaft.local', 'e2e-user@test.mannschaft.local'].includes(process.env.TEST_USER_EMAIL!)) throw new Error('共有利用者は使用できません')
  if (![process.env.TEST_ADMIN_EMAIL!, process.env.TEST_USER_EMAIL!].every(email => /^e2e-cmp1821-[a-z0-9-]+@test\.mannschaft\.local$/.test(email))) throw new Error('CMP1821専用のダミー利用者が必要です')
  const admin = state.admin = await existingActor(process.env.TEST_ADMIN_EMAIL!, process.env.TEST_ADMIN_PASSWORD!)
  const member = state.member = await existingActor(process.env.TEST_USER_EMAIL!, process.env.TEST_USER_PASSWORD!)
  for (const [actor, marker] of [[admin, process.env.CMP1821_ADMIN_NICKNAME!], [member, process.env.CMP1821_USER_NICKNAME!]] as const) {
    if (!/^cmp1821[a-z0-9]+$/.test(marker) || actor.nickname !== marker) throw new Error('専用利用者のマーカーが不正です')
    if (sql(`SELECT display_name FROM users WHERE id=${actor.id} AND deleted_at IS NULL;`) !== marker) throw new Error('APIとDBの専用利用者が一致しません')
  }
  if (admin.nickname === member.nickname) throw new Error('専用利用者のマーカーは別々にしてください')
  if (admin.id === member.id || Number(sql(`SELECT COUNT(*) FROM user_roles ur LEFT JOIN teams t ON t.id=ur.team_id LEFT JOIN organizations o ON o.id=ur.organization_id WHERE ur.user_id IN (${admin.id}, ${member.id}) AND ((ur.team_id IS NOT NULL AND t.deleted_at IS NULL) OR (ur.organization_id IS NOT NULL AND o.deleted_at IS NULL) OR ur.role_id=1);`)) !== 0) throw new Error('専用利用者は未所属である必要があります')
  const orgBody = await must(admin, 'POST', '/api/v1/organizations', { slug: `c1821o-${RUN}`, name: `1821組織${RUN}`, visibility: 'PRIVATE', orgType: 'ASSOCIATION' })
  if (orgBody.data.slug !== `c1821o-${RUN}`) throw new Error('作成した組織の識別子が不正です')
  const org = state.org = { slug: orgBody.data.slug, numericId: positiveId(orgBody.data.numericId), name: orgBody.data.name }
  if (Number(sql(`SELECT COUNT(*) FROM organizations WHERE id=${org.numericId} AND slug='c1821o-${RUN}' AND deleted_at IS NULL;`)) !== 1) throw new Error('組織のAPIとDBが一致しません')
  const teamBody = await must(admin, 'POST', '/api/v1/teams', { slug: `c1821t-${RUN}`, name: `1821チーム${RUN}`, visibility: 'PUBLIC' })
  if (teamBody.data.slug !== `c1821t-${RUN}`) throw new Error('作成したチームの識別子が不正です')
  const team = state.team = { slug: teamBody.data.slug, numericId: positiveId(teamBody.data.numericId), name: teamBody.data.name }
  if (Number(sql(`SELECT COUNT(*) FROM teams WHERE id=${team.numericId} AND slug='c1821t-${RUN}' AND deleted_at IS NULL;`)) !== 1) throw new Error('チームのAPIとDBが一致しません')
  for (const [kind, scopeId] of [['ORGANIZATION', org.numericId], ['TEAM', team.numericId]] as const) {
    const query = `scopeType=${kind}&scopeId=${scopeId}`
    const current = await must(admin, 'GET', `/api/v1/admin/member-permissions?${query}`)
    const permissions = (current.data.permissions as Array<{ name: string, enabled: boolean }>).map(({ name, enabled }) => ({ name, enabled }))
    await must(admin, 'PUT', `/api/v1/admin/member-permissions?${query}`, { permissions })
  }
  const inviteToken = await must(admin, 'POST', `/api/v1/teams/${team.slug}/invite-tokens`, { roleId: 4 })
  await must(member, 'POST', `/api/v1/invite/${inviteToken.data.token}/join`)
  const members = await must(admin, 'GET', `/api/v1/teams/${team.slug}/members/all`)
  const match = (members.data as Array<{ userId: number, displayName: string }>).find(item => item.userId === member.id)
  if (!match?.displayName) throw new Error('専用メンバーの表示名を確認できません')
  member.nickname = match.displayName
  await must(admin, 'POST', `/api/v1/organizations/${org.slug}/team-invites`, { teamSlug: team.slug })
  const invites = await must(admin, 'GET', `/api/v1/teams/${team.slug}/org-invites`)
  const invite = (invites.data as Array<{ id: string, organization?: { slug: string } }>).find(item => item.organization?.slug === org.slug)
  if (!invite) throw new Error('作成した組織の招待が見つかりません')
  await must(admin, 'POST', `/api/v1/teams/${team.slug}/org-invites/${invite.id}/accept`)
  const [year, month] = date.split('-').map(Number)
  const fy = await orgApi('POST', `/api/v1/organizations/${org.numericId}/budget/fiscal-years`, { name: `年度${RUN}`, startDate: `${year}-01-01`, endDate: `${year}-12-31` })
  expect(fy.status).toBe(201)
  state.year = positiveId(fy.body.data.id)
  const cat = await orgApi('POST', `/api/v1/budget/fiscal-years/${state.year}/categories?scopeId=${org.numericId}&scopeType=ORGANIZATION`, { fiscalYearId: state.year, name: `人件費${RUN}`, categoryType: 'EXPENSE' })
  expect(cat.status).toBe(201)
  state.category = positiveId(cat.body.data.id)
  const alloc = await orgApi('POST', '/api/v1/shift-budget/allocations', { team_id: team.numericId, fiscal_year_id: state.year, budget_category_id: state.category, period_start: `${date.slice(0, 7)}-01`, period_end: new Date(Date.UTC(year!, month!, 0)).toISOString().slice(0, 10), allocated_amount: 1000000 })
  expect(alloc.status).toBe(201)
  state.allocation = positiveId(alloc.body.data.id)
  const pos = await must(admin, 'POST', `/api/v1/shifts/positions?teamId=${team.numericId}`, { name: `受付${RUN}`, displayOrder: 1 })
  state.position = positiveId(pos.data.id)
  const schedule = await must(admin, 'POST', `/api/v1/shifts/schedules?teamId=${team.numericId}`, { title: `時給公開${RUN}`, startDate: date, endDate: date })
  state.schedule = positiveId(schedule.data.id)
  const slot = await must(admin, 'POST', `/api/v1/shifts/schedules/${state.schedule}/slots`, { slotDate: date, startTime: '09:00:00', endTime: '12:00:00', positionId: state.position, requiredCount: 1, note: null })
  state.slot = positiveId(slot.data.id)
  await must(admin, 'PATCH', `/api/v1/shifts/slots/${state.slot}/assignments`, { addUserIds: [member.id], slotVersion: slot.data.version })
  await must(admin, 'POST', `/api/v1/shifts/schedules/${state.schedule}/transition?status=COLLECTING`)
  await must(admin, 'POST', `/api/v1/shifts/schedules/${state.schedule}/transition?status=ADJUSTING`)
})

test.afterAll(async () => {
  test.setTimeout(300_000)
  const errors: string[] = []
  try { await state.context?.close() } catch { errors.push('context close failed') }
  const admin = state.admin
  async function remove(label: string, operation: () => Promise<{ status: number }>) {
    try {
      const r = await operation()
      if (![200, 204, 404].includes(r.status)) errors.push(`${label} ${r.status}`)
    } catch {
      errors.push(`${label} request failed`)
    }
  }
  if (admin && state.schedule) await remove('schedule', () => request(admin, 'DELETE', `/api/v1/shifts/schedules/${state.schedule}`))
  if (state.schedule && errors.length === 0) {
    try {
      await expect.poll(() => Number(sql(`SELECT COUNT(*) FROM shift_budget_consumptions WHERE shift_id=${state.schedule} AND status='PLANNED' AND deleted_at IS NULL;`)), { timeout: 60_000 }).toBe(0)
    } catch (error) { errors.push(`consumption cancellation ${String(error)}`) }
  }
  if (admin && state.position) {
    await remove('position', () => request(admin, 'DELETE', `/api/v1/shifts/positions/${state.position}`))
  }
  if (state.org && admin) {
    for (const endpoint of [state.allocation && `/api/v1/shift-budget/allocations/${state.allocation}`, state.category && `/api/v1/budget/categories/${state.category}?scopeId=${state.org.numericId}&scopeType=ORGANIZATION`, state.year && `/api/v1/budget/fiscal-years/${state.year}?scopeId=${state.org.numericId}&scopeType=ORGANIZATION`]) {
      if (!endpoint) continue
      await remove(endpoint, () => orgApi('DELETE', endpoint))
    }
  }
  if (admin && state.team) await remove('team', () => request(admin, 'DELETE', `/api/v1/teams/${state.team!.slug}`))
  if (admin && state.org) await remove('organization', () => request(admin, 'DELETE', `/api/v1/organizations/${state.org!.slug}`))
  expect(errors, '作成したデータの後始末').toEqual([])
})

test('時給未設定は公開を拒否し、設定後に同じシフトを公開できる', async ({ browser }) => {
  test.setTimeout(300_000)
  if (!state.admin || !state.member || !state.team || !state.schedule) throw new Error('前提作成に失敗')
  const oldContexts = new Set(browser.contexts())
  let session: Awaited<ReturnType<typeof openAs>>
  try {
    session = await openAs(browser, state.admin)
  } catch {
    for (const context of browser.contexts()) if (!oldContexts.has(context)) await context.close()
    throw new Error('画面認証に失敗しました')
  }
  const { context, page, apiOrigins } = session
  state.context = context
  const transition = () => page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === `/api/v1/shifts/schedules/${state.schedule}/transition` && new URL(r.url()).searchParams.get('status') === 'PUBLISHED')
  await gotoAndHydrate(page, `/shift/${state.schedule}`)
  await page.getByTestId('shift-transition-PUBLISHED').click()
  const rejected = transition()
  await page.locator('.p-confirmdialog').getByRole('button', { name: '公開する' }).click()
  const failure = await rejected
  expect(failure.status()).toBe(400)
  const body = await failure.json()
  expect(body.error.code).toBe('SHIFT_047')
  expect(body.error.details.missingHourlyRates).toEqual(expect.arrayContaining([expect.objectContaining({ userId: state.member.id, slotDate: date })]))
  const dialog = page.getByTestId('shift-publish-error-dialog')
  await expect(dialog.getByTestId('shift-publish-error-missing-list')).toContainText(state.member.nickname)
  await expect(dialog.getByTestId('shift-publish-error-missing-list')).toContainText(date.replaceAll('-', '/'))
  expect(sql(`SELECT status FROM shift_schedules WHERE id=${state.schedule};`)).toBe('ADJUSTING')
  expect(Number(sql(`SELECT COUNT(*) FROM shift_budget_consumptions WHERE shift_id=${state.schedule} AND deleted_at IS NULL;`))).toBe(0)
  expect(Number(sql(`SELECT consumed_amount FROM shift_budget_allocations WHERE id=${state.allocation};`))).toBe(0)
  const link = dialog.getByTestId('shift-publish-error-settings-link')
  await expect(link).toHaveAttribute('href', `/teams/${state.team.slug}/settings/hourly-rate`)
  await link.click()
  await expect(page).toHaveURL(new RegExp(`/teams/${state.team.slug}/settings/hourly-rate`))
  await page.getByTestId(`hourly-rate-edit-${state.member.id}`).click()
  await page.getByTestId('hourly-rate-input').locator('input').fill('1200')
  await page.getByTestId('hourly-rate-input').locator('input').press('Tab')
  const input = page.locator('#hourly-rate-effective-from-input')
  await input.fill(date)
  await input.press('Tab')
  const saved = page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === '/api/v1/shifts/hourly-rate')
  await page.getByTestId('hourly-rate-save-btn').click()
  const result = await saved
  expect(result.status()).toBe(201)
  expect(result.request().postDataJSON()).toEqual({ userId: state.member.id, hourlyRate: 1200, effectiveFrom: date })
  await gotoAndHydrate(page, `/shift/${state.schedule}`)
  await page.getByTestId('shift-transition-PUBLISHED').click()
  const published = transition()
  await page.locator('.p-confirmdialog').getByRole('button', { name: '公開する' }).click()
  expect((await published).status()).toBe(200)
  await expect(page.getByText('確定済み').first()).toBeVisible()
  expect(sql(`SELECT status FROM shift_schedules WHERE id=${state.schedule};`)).toBe('PUBLISHED')
  await expect.poll(() => Number(sql(`SELECT IFNULL(SUM(amount),0) FROM shift_budget_consumptions WHERE shift_id=${state.schedule} AND status='PLANNED' AND deleted_at IS NULL;`)), { timeout: 60_000 }).toBe(3600)
  expect(Number(sql(`SELECT COUNT(*) FROM shift_budget_consumptions WHERE shift_id=${state.schedule} AND status='PLANNED' AND deleted_at IS NULL;`))).toBe(1)
  expect(Number(sql(`SELECT consumed_amount FROM shift_budget_allocations WHERE id=${state.allocation};`))).toBe(3600)
  expect(Number(sql(`SELECT COUNT(*) FROM shift_budget_consumptions WHERE shift_id=${state.schedule} AND slot_id=${state.slot} AND allocation_id=${state.allocation} AND user_id=${state.member.id} AND work_date='${date}' AND hourly_rate_snapshot=1200 AND hours=3 AND amount=3600 AND status='PLANNED' AND deleted_at IS NULL;`))).toBe(1)
  expect([...apiOrigins]).toEqual([new URL(API).origin])
})
