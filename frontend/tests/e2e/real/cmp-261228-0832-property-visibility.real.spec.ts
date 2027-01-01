/**
 * CMP-261228-0832 物件履歴パッケージの公開範囲 — 実機 E2E
 *
 * API モックなし。実 BE・実 FE・実ブラウザで、F09.13 §5.5 の表どおりに見える／見えないことを画面から確かめる。
 * API を使うのは、ログイン・公開フラグ・前提（業者とパッケージ）・後始末と、画面に入口が無いもの
 * （単票出力の不可視・カテゴリ候補・組織の一覧以外の確認）だけ。
 * 副管理者と組織の一般メンバーは seed に居ないため、専用 DB へ SQL で足し、終了時に消す。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> MYSQL_CONTAINER=<専用コンテナ> npx playwright test \
 *   tests/e2e/real/cmp-261228-0832-property-visibility.real.spec.ts -c playwright-real.config.ts --project chromium-real --no-deps
 */
import { execFileSync } from 'node:child_process'
import { expect, test, type Browser, type BrowserContext, type Page, type Response } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { BE, OPERATOR, PASSWORD, TEAM_ADMIN, messages, open } from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.setTimeout(900_000)

const email = (name: string) => `e2e-${name}@test.mannschaft.local`
const MEMBER = email('user')
const SUPPORTER = email('supporter')
const OUTSIDER = email('outsider')
const DEPUTY_MANAGE = email('dummy-19')
const DEPUTY_VIEW = email('dummy-20')
const ORG_MEMBER = email('dummy-18')

const VISIBILITIES = ['ADMINS_ONLY', 'MEMBERS_ONLY', 'MEMBERS_MASKED', 'PUBLIC_MASKED'] as const
type Visibility = (typeof VISIBILITIES)[number]
/** §5.5 の表。full＝金額が出る、masked＝金額を伏せる、none＝不可視。 */
type Cell = 'full' | 'masked' | 'none'
const ALL_FULL: Record<Visibility, Cell> = { ADMINS_ONLY: 'full', MEMBERS_ONLY: 'full', MEMBERS_MASKED: 'full', PUBLIC_MASKED: 'full' }
const ROLES: { role: string; account: string; cells: Record<Visibility, Cell> }[] = [
  { role: '管理者', account: TEAM_ADMIN, cells: ALL_FULL },
  { role: '副管理者（MANAGE）', account: DEPUTY_MANAGE, cells: ALL_FULL },
  { role: '副管理者（権限なし）', account: DEPUTY_VIEW, cells: { ADMINS_ONLY: 'masked', MEMBERS_ONLY: 'masked', MEMBERS_MASKED: 'masked', PUBLIC_MASKED: 'masked' } },
  { role: '一般メンバー', account: MEMBER, cells: { ADMINS_ONLY: 'none', MEMBERS_ONLY: 'full', MEMBERS_MASKED: 'masked', PUBLIC_MASKED: 'masked' } },
  { role: 'サポーター', account: SUPPORTER, cells: { ADMINS_ONLY: 'none', MEMBERS_ONLY: 'none', MEMBERS_MASKED: 'none', PUBLIC_MASKED: 'masked' } },
]
/** ページ表示の確認用に足す件数。一般メンバーは 3+19=22 件（2ページ）、サポーターはちょうど 20 件、管理者は 4+40=44 件になる。 */
const BULK = { PUBLIC_MASKED: 19, ADMINS_ONLY: 21 }
const MISSING_ID = 999_999_999
const AMOUNTS = { estimatedAmount: 1_111_111, contractAmount: 2_222_222, actualAmount: 3_333_333 }

type Scope = { id: number; slug: string; role: string }
type Kind = 'teams' | 'organizations'
type Pkg = { id: number; title: string; visibility: Visibility }

const property = messages('ja', 'property') as unknown as Record<string, string & Record<string, string>>
const incident = messages('ja', 'incident')
const [common, list, form, detail] = [incident.page!, incident.list!, incident.form!, incident.detail!]
const named = (page: Page, name: string) => page.getByRole('button', { name, exact: true })
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })

// ログインの回数制限に当たらないよう、アクセストークンの有効期間内は同じ利用者の認証状態を使い回す。
const sessions = new Map<string, { at: number; state: Awaited<ReturnType<BrowserContext['storageState']>> }>()

async function login(browser: Browser, account: string): Promise<Page> {
  const cached = sessions.get(account)
  const usable = cached && Date.now() - cached.at < 8 * 60_000
  const context = await browser.newContext({
    storageState: usable ? cached.state : { cookies: [], origins: [] },
    viewport: { width: 1280, height: 1000 },
  })
  const page = await context.newPage()
  if (!usable) {
    await loginViaApi(page, { email: account, password: PASSWORD }, { apiBaseUrl: BE })
    sessions.set(account, { at: Date.now(), state: await context.storageState() })
  }
  return page
}

async function adminScope(page: Page, kind: Kind): Promise<Scope> {
  const res = await page.request.get(`${BE}/api/v1/me/${kind}`)
  expect(res.ok()).toBe(true)
  const scope = ((await res.json()) as { data: Scope[] }).data.find((s) => s.role === 'ADMIN')
  expect(scope, `ADMIN を務める ${kind}`).toBeDefined()
  return scope!
}

async function userId(browser: Browser, account: string): Promise<number> {
  const page = await login(browser, account)
  const res = await page.request.get(`${BE}/api/v1/users/me`)
  const id = ((await res.json()) as { data: { id: number } }).data.id
  await page.context().close()
  return id
}

function sql(statement: string): string {
  return execFileSync('docker', ['exec', process.env.MYSQL_CONTAINER ?? 'cmp0832-mysql', 'mysql', '-umannschaft', '-pmannschaft',
    'mannschaft', '-N', '-e', statement], { encoding: 'utf-8', stdio: ['ignore', 'pipe', 'pipe'] })
}

const apiBase = (kind: Kind, scope: Scope) => `${BE}/api/v1/${kind}/${scope.id}/property-history`
const listPath = (kind: Kind, scope: Scope) => `/property-history?scope=${kind}&scopeId=${scope.id}`
const detailPath = (kind: Kind, scope: Scope, id: number) => `/property-history/${id}?scope=${kind}&scopeId=${scope.id}`

/** 画面を開き、その画面が呼んだ物件履歴の GET の応答を返す。 */
async function openWithApi(page: Page, path: string, kind: Kind, scope: Scope, packageId?: number): Promise<Response> {
  const wanted = new URL(apiBase(kind, scope) + (packageId === undefined ? '' : `/${packageId}`)).pathname
  const [response] = await Promise.all([
    page.waitForResponse((r) => r.request().method() === 'GET' && new URL(r.url()).pathname === wanted, { timeout: 180_000 }),
    open(page, path, 'ja'),
  ])
  return response
}

/** 不可視の直打ち: 応答は不在の ID と同じ 404 で、画面にも本文にも中身が無い。 */
async function expectHidden(page: Page, kind: Kind, scope: Scope, packageId: number, marker: string, shot: string) {
  const bodies: { status: number; body: unknown }[] = []
  for (const id of [packageId, MISSING_ID]) {
    const response = await openWithApi(page, detailPath(kind, scope, id), kind, scope, id)
    const text = await response.text()
    expect(text, '応答本文').not.toContain(marker)
    bodies.push({ status: response.status(), body: JSON.parse(text) })
    await toast(page, (property.errors as Record<string, string>).loadFailed!)
    await expect(page.getByText(marker)).toHaveCount(0)
    await expect(page.locator('article')).toHaveCount(0)
    await expect(page.getByTestId('property-edit-btn')).toHaveCount(0)
    await expect(page.getByTestId('property-export-button')).toHaveCount(0)
    if (id === packageId) await page.screenshot({ path: test.info().outputPath(`${shot}.png`), fullPage: true })
  }
  expect(bodies[0]!.status).toBe(404)
  expect(bodies[0], '存在しない ID の応答と同一').toEqual(bodies[1])
}

const cards = (page: Page) => page.locator('[data-testid^="property-package-card-"]')
const cardIds = async (page: Page) =>
  (await cards(page).evaluateAll((nodes) => nodes.map((n) => Number(n.getAttribute('data-testid')!.split('-').pop())))).sort((a, b) => a - b)

const packageBody = (title: string, visibility: Visibility, extra: Record<string, unknown> = {}) => ({
  workType: 'REPAIR', title, visibility, isDisclosable: true, version: 0, ...extra,
})

async function createPackage(admin: Page, kind: Kind, scope: Scope, data: Record<string, unknown>): Promise<number> {
  const res = await admin.request.post(apiBase(kind, scope), { data })
  expect(res.status(), await res.text()).toBe(201)
  return ((await res.json()) as { data: { id: number } }).data.id
}

async function removeByPrefix(admin: Page, kind: Kind, scope: Scope, prefix: string) {
  const res = await admin.request.get(`${apiBase(kind, scope)}?size=200`)
  for (const p of ((await res.json()) as { data: Pkg[] }).data.filter((x) => x.title.startsWith(prefix))) {
    expect((await admin.request.delete(`${apiBase(kind, scope)}/${p.id}`)).ok(), `後始末: package ${p.id}`).toBe(true)
  }
}

let deputyIds: number[] = []
let orgMemberId = 0

function removeActors(teamId: number, orgId: number) {
  sql(`DELETE FROM user_permission_groups WHERE group_id IN (SELECT id FROM permission_groups WHERE name='cmp0832' AND team_id=${teamId});
    DELETE FROM permission_group_permissions WHERE group_id IN (SELECT id FROM permission_groups WHERE name='cmp0832' AND team_id=${teamId});
    DELETE FROM permission_groups WHERE name='cmp0832' AND team_id=${teamId};
    DELETE FROM user_roles WHERE team_id=${teamId} AND role_id=3 AND user_id IN (${deputyIds.join(',')});
    DELETE FROM memberships WHERE scope_type='TEAM' AND scope_id=${teamId} AND user_id IN (${deputyIds.join(',')});
    DELETE FROM memberships WHERE scope_type='ORGANIZATION' AND scope_id=${orgId} AND user_id=${orgMemberId};`)
}

let team: Scope
let org: Scope

test.beforeAll(async ({ browser }) => {
  const operator = await login(browser, OPERATOR)
  const res = await operator.request.put(`${BE}/api/v1/system-admin/feature-flags/FEATURE_EXTENDED_SCOPE_ENABLED`, {
    data: { isEnabled: true },
  })
  expect(res.ok(), `物件履歴の公開フラグ: ${res.status()} ${await res.text()}`).toBe(true)
  await operator.context().close()

  const admin = await login(browser, TEAM_ADMIN)
  team = await adminScope(admin, 'teams')
  org = await adminScope(admin, 'organizations')
  await admin.context().close()

  const [manage, view] = [await userId(browser, DEPUTY_MANAGE), await userId(browser, DEPUTY_VIEW)]
  deputyIds = [manage, view]
  orgMemberId = await userId(browser, ORG_MEMBER)
  const adminId = await userId(browser, TEAM_ADMIN)
  removeActors(team.id, org.id)
  for (const id of deputyIds) {
    sql(`INSERT INTO user_roles (user_id, role_id, team_id, granted_by, created_at, updated_at) VALUES (${id},3,${team.id},${adminId},NOW(),NOW());
      INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, invited_by) VALUES (${id},'TEAM',${team.id},'MEMBER',${adminId});`)
  }
  sql(`INSERT INTO permission_groups (team_id, target_role, name, created_by, created_at, updated_at) VALUES (${team.id},'DEPUTY_ADMIN','cmp0832',${adminId},NOW(),NOW());
    SET @g = LAST_INSERT_ID();
    INSERT INTO permission_group_permissions (group_id, permission_id, created_at) SELECT @g, id, NOW() FROM permissions WHERE name='PROPERTY_HISTORY_MANAGE';
    INSERT INTO user_permission_groups (user_id, group_id, assigned_by, created_at) VALUES (${manage}, @g, ${adminId}, NOW());
    INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, invited_by) VALUES (${orgMemberId},'ORGANIZATION',${org.id},'MEMBER',${adminId});`)
})

test.afterAll(() => {
  if (team && org && deputyIds.length) removeActors(team.id, org.id)
})

test('インシデント確認で自動作成された管理者限定パッケージは、一般メンバーとサポーターの URL 直打ちで見えない', async ({ browser }) => {
  const admin = await login(browser, TEAM_ADMIN)
  const reporter = await login(browser, MEMBER)
  const id = `vis-inc${Date.now()}`
  let incidentId = 0
  const changeStatus = async (page: Page, to: string) => {
    const dialog = page.getByRole('dialog')
    await named(page, detail.change_status!).click()
    await dialog.locator('.p-select').click()
    await page.getByRole('option', { name: to, exact: true }).click()
    await dialog.getByRole('button', { name: detail.change!, exact: true }).click()
    await expect(dialog).toHaveCount(0)
    await expect(page.getByTestId('incident-status')).toHaveText(to)
  }
  try {
    await open(reporter, `/teams/${team.slug}/incidents`, 'ja')
    await named(reporter, list.report!).click()
    const dialog = reporter.getByRole('dialog')
    await dialog.getByPlaceholder(form.title_placeholder!, { exact: true }).fill(`${id} 漏水の件名`)
    await dialog.getByPlaceholder(form.description_placeholder!, { exact: true }).fill(`${id} 漏水の説明と経緯`)
    await dialog.getByRole('button', { name: list.report!, exact: true }).click()
    await toast(reporter, form.reported!)
    await reporter.getByRole('button').filter({ hasText: id }).click()
    await reporter.waitForURL(/[?&]incidentId=\d+/)
    incidentId = Number(new URL(reporter.url()).searchParams.get('incidentId'))
    const path = `/teams/${team.slug}/incidents?incidentId=${incidentId}`
    await open(admin, path, 'ja')
    for (const to of [common.status_acknowledged!, common.status_in_progress!, common.status_resolved!]) await changeStatus(admin, to)
    await open(reporter, path, 'ja')
    await changeStatus(reporter, common.status_confirmed!)

    const res = await admin.request.get(`${apiBase('teams', team)}?workType=INCIDENT&size=100`)
    const created = ((await res.json()) as { data: Pkg[] }).data.filter((p) => p.title.startsWith(id))
    expect(created).toHaveLength(1)
    const packageId = created[0]!.id

    // 管理者は画面の一覧と詳細で全部見える
    await openWithApi(admin, listPath('teams', team), 'teams', team)
    await admin.getByTestId(`property-package-card-${packageId}`).click()
    await expect(admin.getByRole('heading', { level: 2 }).filter({ hasText: id })).toBeVisible()
    await expect(admin.locator('article').getByText(`${id} 漏水の説明と経緯`).first()).toBeVisible()
    const own = await openWithApi(admin, detailPath('teams', team, packageId), 'teams', team, packageId)
    const ownData = ((await own.json()) as { data: { visibility: string; incidentNarrative: string } }).data
    expect(ownData.visibility).toBe('ADMINS_ONLY')
    await admin.screenshot({ path: test.info().outputPath('admin-detail.png'), fullPage: true })

    for (const [account, shot] of [[MEMBER, 'member'], [SUPPORTER, 'supporter']] as const) {
      const other = await login(browser, account)
      await openWithApi(other, listPath('teams', team), 'teams', team)
      await expect(other.getByText(id)).toHaveCount(0)
      await expectHidden(other, 'teams', team, packageId, id, `incident-direct-${shot}`)
      await other.context().close()
    }

    const outsider = await login(browser, OUTSIDER)
    for (const target of [packageId, MISSING_ID]) {
      const response = await openWithApi(outsider, detailPath('teams', team, target), 'teams', team, target)
      expect(response.status()).toBe(403)
      expect(await response.text()).not.toContain(id)
      await expect(outsider.getByText(id)).toHaveCount(0)
    }
    await outsider.screenshot({ path: test.info().outputPath('incident-direct-outsider.png'), fullPage: true })
    await outsider.context().close()
  } finally {
    await removeByPrefix(admin, 'teams', team, id)
    if (incidentId) expect((await admin.request.delete(`${BE}/api/v1/incidents/${incidentId}`)).ok()).toBe(true)
    await admin.context().close()
    await reporter.context().close()
  }
})

test.describe('公開範囲4種（チーム）', () => {
  const prefix = `vis${Date.now()}`
  const vendorSecrets = [`090-0832-0832`, `vendor0832@example.test`, `${prefix}住所`, `${prefix}担当`]
  const ids = {} as Record<Visibility, number>
  const bulkPublic: number[] = []
  const bulkAdmins: number[] = []
  let vendorId = 0

  test.beforeAll(async ({ browser }) => {
    const admin = await login(browser, TEAM_ADMIN)
    const res = await admin.request.post(`${BE}/api/v1/teams/${team.id}/vendors`, {
      data: { name: `${prefix}工務店`, category: 'CONSTRUCTION', phone: vendorSecrets[0], email: vendorSecrets[1], address: vendorSecrets[2], contactPerson: vendorSecrets[3] },
    })
    expect(res.status(), await res.text()).toBe(201)
    vendorId = ((await res.json()) as { data: { id: number } }).data.id
    for (const v of VISIBILITIES) {
      ids[v] = await createPackage(admin, 'teams', team, packageBody(`${prefix} ${v} 件名`, v, {
        category: `${prefix}-${v}`, description: `${prefix}-${v}-説明`, incidentNarrative: `${prefix}-${v}-経緯`, vendorId, ...AMOUNTS,
      }))
    }
    // 見えるものと見えないものが id の順で交互に混ざるように作る
    for (let i = 0; i < BULK.ADMINS_ONLY; i++) {
      bulkAdmins.push(await createPackage(admin, 'teams', team, packageBody(`${prefix} 隠し${i}`, 'ADMINS_ONLY')))
      if (i < BULK.PUBLIC_MASKED) bulkPublic.push(await createPackage(admin, 'teams', team, packageBody(`${prefix} 公開${i}`, 'PUBLIC_MASKED')))
    }
    await admin.context().close()
  })

  test.afterAll(async ({ browser }) => {
    const admin = await login(browser, TEAM_ADMIN)
    await removeByPrefix(admin, 'teams', team, prefix)
    if (vendorId) expect((await admin.request.delete(`${BE}/api/v1/teams/${team.id}/vendors/${vendorId}`)).ok()).toBe(true)
    await admin.context().close()
  })

  const visibleIds = (cells: Record<Visibility, Cell>) => [
    ...VISIBILITIES.filter((v) => cells[v] !== 'none').map((v) => ids[v]),
    ...(cells.PUBLIC_MASKED === 'none' ? [] : bulkPublic),
    ...(cells.ADMINS_ONLY === 'none' ? [] : bulkAdmins),
  ].sort((a, b) => a - b)

  for (const { role, account, cells } of ROLES) {
    test(`${role}: 一覧の件数・詳細の直打ち・単票出力・カテゴリ候補が表どおり`, async ({ browser }) => {
      const page = await login(browser, account)
      const expected = visibleIds(cells)

      const response = await openWithApi(page, listPath('teams', team), 'teams', team)
      expect(response.status()).toBe(200)
      const body = (await response.json()) as { data: Pkg[]; meta: { total: number; totalPages: number } }
      expect(body.meta.total, 'meta.total').toBe(expected.length)
      expect(body.meta.totalPages).toBe(Math.ceil(expected.length / 20))
      await expect(cards(page)).toHaveCount(Math.min(20, expected.length))
      expect(await cardIds(page)).toEqual(expected.slice(0, 20))
      const pageButtons = page.locator('.p-paginator-page')
      await expect(pageButtons).toHaveCount(expected.length > 20 ? Math.ceil(expected.length / 20) : 0)
      for (const v of VISIBILITIES) {
        const card = page.getByTestId(`property-package-card-${ids[v]}`)
        if (cells[v] === 'none') {
          await expect(card).toHaveCount(0)
          await expect(page.getByText(`${prefix} ${v}`)).toHaveCount(0)
        } else {
          await expect(card).toContainText(`${prefix} ${v} 件名`)
          await expect(card).toContainText(cells[v] === 'full' ? '3,333,333' : property.masked!)
          if (cells[v] === 'masked') await expect(card).not.toContainText('3,333,333')
        }
      }
      await page.screenshot({ path: test.info().outputPath('list.png'), fullPage: true })

      // 全ページ分（画面は2ページ目以降が出ないため API で）: 見えるものがちょうど1回ずつ
      const all: number[] = []
      for (let n = 0; n < body.meta.totalPages; n++) {
        const res = await page.request.get(`${apiBase('teams', team)}?page=${n}&size=20`)
        all.push(...((await res.json()) as { data: Pkg[] }).data.map((p) => p.id))
      }
      expect(all).toEqual(expected)

      for (const v of VISIBILITIES) {
        if (cells[v] === 'none') {
          await expectHidden(page, 'teams', team, ids[v], `${prefix}`, `direct-${v}`)
          continue
        }
        const res = await openWithApi(page, detailPath('teams', team, ids[v]), 'teams', team, ids[v])
        expect(res.status()).toBe(200)
        const text = await res.text()
        for (const secret of vendorSecrets) expect(text, '詳細の応答に業者の連絡先は無い').not.toContain(secret)
        const article = page.locator('article')
        await expect(article.getByRole('heading', { level: 2 })).toHaveText(`${prefix} ${v} 件名`)
        await expect(article).toContainText(`${prefix}-${v}-説明`)
        await expect(article).toContainText(`${prefix}-${v}-経緯`)
        await expect(article).toContainText(`${prefix}工務店`)
        for (const amount of ['1,111,111', '2,222,222', '3,333,333']) {
          await expect(article.getByText(amount, { exact: true })).toHaveCount(cells[v] === 'full' ? 1 : 0)
        }
        await expect(article.getByText(property.masked!, { exact: true })).toHaveCount(cells[v] === 'full' ? 0 : 3)
        const canEdit = role === '管理者' || role.startsWith('副管理者')
        await expect(page.getByTestId('property-edit-btn')).toHaveCount(canEdit ? 1 : 0)
        await expect(page.getByTestId('property-delete-btn')).toHaveCount(canEdit ? 1 : 0)
        await page.screenshot({ path: test.info().outputPath(`detail-${v}.png`), fullPage: true })
      }

      // 単票出力: 不可視は画面にボタンが無いので API で。不在と同じ 404
      for (const v of VISIBILITIES.filter((x) => cells[x] === 'none')) {
        const [hidden, missing] = await Promise.all([ids[v], MISSING_ID].map(async (target) => {
          const res = await page.request.post(`${apiBase('teams', team)}/${target}/export?format=pdf`)
          return { status: res.status(), body: await res.json() }
        }))
        expect(hidden!.status).toBe(404)
        expect(hidden).toEqual(missing)
      }
      // 可視は画面のボタンを押す。FE と BE の origin が違うこの構成では、出力の要求に Cookie が付かず 401 になる
      // （本戦役より前からの FE の作り。結果は記録だけする）ため、出力できることは API で確かめる。
      const shown = VISIBILITIES.find((v) => cells[v] !== 'none')!
      await openWithApi(page, detailPath('teams', team, ids[shown]), 'teams', team, ids[shown])
      const [clicked] = await Promise.all([
        page.waitForResponse((r) => r.request().method() === 'POST' && r.url().includes(`/property-history/${ids[shown]}/export`)),
        page.getByTestId('property-export-button').locator('button').first().click(),
      ])
      test.info().annotations.push({ type: '画面の単票出力ボタン', description: String(clicked.status()) })
      for (const v of VISIBILITIES.filter((x) => cells[x] !== 'none')) {
        const res = await page.request.post(`${apiBase('teams', team)}/${ids[v]}/export?format=xlsx`)
        expect(res.status(), `単票出力 ${v}`).toBe(200)
      }

      const suggestions = await page.request.get(`${apiBase('teams', team)}/categories/suggestions`)
      const categories = ((await suggestions.json()) as { data: { category: string }[] }).data
        .map((c) => c.category).filter((c) => c?.startsWith(prefix)).sort()
      expect(categories).toEqual(VISIBILITIES.filter((v) => cells[v] !== 'none').map((v) => `${prefix}-${v}`).sort())

      // 参考（本戦役の対象外）: 業者 API が返す連絡先
      const vendor = await page.request.get(`${BE}/api/v1/teams/${team.id}/vendors/${vendorId}`)
      test.info().annotations.push({
        type: '業者 API（参考）',
        description: `${vendor.status()} 連絡先がそのまま入る=${(await vendor.text()).includes(vendorSecrets[0]!)}`,
      })
      await page.context().close()
    })
  }

  test('部外者: 一覧・詳細の直打ち・単票出力・カテゴリ候補が 403 で、ID の実在で変わらない', async ({ browser }) => {
    const page = await login(browser, OUTSIDER)
    const response = await openWithApi(page, listPath('teams', team), 'teams', team)
    expect(response.status()).toBe(403)
    await expect(cards(page)).toHaveCount(0)
    await expect(page.getByText(prefix)).toHaveCount(0)
    for (const target of [...VISIBILITIES.map((v) => ids[v]), MISSING_ID]) {
      const res = await openWithApi(page, detailPath('teams', team, target), 'teams', team, target)
      expect(res.status()).toBe(403)
      expect(await res.text()).not.toContain(prefix)
      await expect(page.getByText(prefix)).toHaveCount(0)
      expect((await page.request.post(`${apiBase('teams', team)}/${target}/export?format=pdf`)).status()).toBe(403)
    }
    expect((await page.request.get(`${apiBase('teams', team)}/categories/suggestions`)).status()).toBe(403)
    await page.screenshot({ path: test.info().outputPath('outsider.png'), fullPage: true })
    await page.context().close()
  })

  // 画面の Paginator は行の位置（first=20）をそのままページ番号として送るため、2ページ目が空になる（本戦役より前からの不具合）。
  test('一般メンバー: 2ページ目を押すと残りの2件が出る（既知の不具合のため失敗を期待する）', async ({ browser }) => {
    test.fail()
    const page = await login(browser, MEMBER)
    await openWithApi(page, listPath('teams', team), 'teams', team)
    await expect(cards(page)).toHaveCount(20)
    const [second] = await Promise.all([
      page.waitForResponse((r) => r.request().method() === 'GET' && r.url().startsWith(`${apiBase('teams', team)}?`)),
      page.locator('.p-paginator-page').nth(1).click(),
    ])
    test.info().annotations.push({ type: '2ページ目の要求', description: new URL(second.url()).search })
    await page.waitForLoadState('networkidle')
    await page.screenshot({ path: test.info().outputPath('page2.png'), fullPage: true })
    await expect(cards(page)).toHaveCount(2, { timeout: 10_000 })
  })

  test('管理者: 画面から編集・状態変更・削除ができる', async ({ browser }) => {
    const admin = await login(browser, TEAM_ADMIN)
    const target = ids.MEMBERS_MASKED
    await openWithApi(admin, detailPath('teams', team, target), 'teams', team, target)

    await admin.getByTestId('property-edit-btn').click()
    const dialog = admin.getByRole('dialog')
    await dialog.locator('input.p-inputtext').first().fill(`${prefix} 編集後の件名`)
    const [put] = await Promise.all([
      admin.waitForResponse((r) => r.request().method() === 'PUT' && r.url().endsWith(`/property-history/${target}`)),
      dialog.getByRole('button', { name: (property.actions as Record<string, string>).save!, exact: true }).click(),
    ])
    expect(put.status()).toBe(200)
    await expect(admin.getByRole('heading', { level: 2 })).toHaveText(`${prefix} 編集後の件名`)

    await admin.getByTestId('property-status-dropdown').click()
    const [patch] = await Promise.all([
      admin.waitForResponse((r) => r.request().method() === 'PATCH' && r.url().endsWith(`/property-history/${target}/status`)),
      admin.getByRole('option', { name: (property.status as Record<string, string>).IN_PROGRESS!, exact: true }).click(),
    ])
    expect(patch.status()).toBe(200)
    await openWithApi(admin, detailPath('teams', team, target), 'teams', team, target)
    await expect(admin.getByRole('heading', { level: 2 })).toHaveText(`${prefix} 編集後の件名`)
    await expect(admin.getByTestId('property-status-dropdown')).toContainText((property.status as Record<string, string>).IN_PROGRESS!)
    await expect(admin.locator('article').getByText('3,333,333', { exact: true })).toHaveCount(1)

    admin.once('dialog', (d) => void d.accept())
    const [del] = await Promise.all([
      admin.waitForResponse((r) => r.request().method() === 'DELETE' && r.url().endsWith(`/property-history/${target}`)),
      admin.getByTestId('property-delete-btn').click(),
    ])
    expect(del.status()).toBe(204)
    await admin.waitForURL((url) => url.pathname === '/property-history')
    await expect(cards(admin)).toHaveCount(20)
    await expect(admin.getByTestId(`property-package-card-${target}`)).toHaveCount(0)
    expect((await admin.request.get(`${apiBase('teams', team)}/${target}`)).status()).toBe(404)
    await admin.context().close()
  })
})

test('組織: 一般メンバーは管理者限定が見えず、金額マスクの公開範囲は金額を伏せて見える', async ({ browser }) => {
  const admin = await login(browser, TEAM_ADMIN)
  const member = await login(browser, ORG_MEMBER)
  const prefix = `vis-org${Date.now()}`
  try {
    const hidden = await createPackage(admin, 'organizations', org, packageBody(`${prefix} 隠し件名`, 'ADMINS_ONLY', AMOUNTS))
    const masked = await createPackage(admin, 'organizations', org, packageBody(`${prefix} 見える件名`, 'MEMBERS_MASKED', AMOUNTS))

    const response = await openWithApi(member, listPath('organizations', org), 'organizations', org)
    expect(((await response.json()) as { meta: { total: number } }).meta.total).toBe(1)
    await expect(cards(member)).toHaveCount(1)
    await expect(member.getByTestId(`property-package-card-${masked}`)).toContainText(property.masked!)
    await expectHidden(member, 'organizations', org, hidden, prefix, 'org-direct-hidden')
    await openWithApi(member, detailPath('organizations', org, masked), 'organizations', org, masked)
    await expect(member.getByRole('heading', { level: 2 })).toHaveText(`${prefix} 見える件名`)
    await expect(member.locator('article').getByText(property.masked!, { exact: true })).toHaveCount(3)
    await member.screenshot({ path: test.info().outputPath('org-detail-masked.png'), fullPage: true })

    await openWithApi(admin, listPath('organizations', org), 'organizations', org)
    await expect(cards(admin)).toHaveCount(2)
    await openWithApi(admin, detailPath('organizations', org, hidden), 'organizations', org, hidden)
    await expect(admin.locator('article').getByText('3,333,333', { exact: true })).toHaveCount(1)
  } finally {
    await removeByPrefix(admin, 'organizations', org, prefix)
    await admin.context().close()
    await member.context().close()
  }
})
