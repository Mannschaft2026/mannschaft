import { expect, request as pwRequest, test, type APIRequestContext, type Browser, type BrowserContext, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration, waitForSpinnerGone } from '../helpers/wait'
import { dismissPermissionSetupDialogIfShown } from '../helpers/circulation-real'

/** 実 API・実 DB・実ブラウザ。所有組織の fixture のみ作成し、API で回収する。 */
const API = process.env.API_BASE_URL ?? 'http://localhost:8080'
const TEAM = process.env.CMP_1140_TEAM_SLUG ?? 'fc-u-18'
const suffix = `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`
const orgSlug = `cmp1140-${suffix}`
const sameName = `同姓同名 ${suffix}`
const mainAdminBio = `メイン管理者 ${suffix}`
const mainMemberBio = `メイン会員 ${suffix}`
const yearlyBio = `年度会員 ${suffix}`
const hiddenBio = `非公開紹介 ${suffix}`
const credentials = {
  admin: 'e2e-user@test.mannschaft.local',
  member: 'e2e-dummy-6@test.mannschaft.local',
  noProfile: 'e2e-dummy-7@test.mannschaft.local',
  outsider: 'e2e-outsider@test.mannschaft.local',
} as const
type Actor = keyof typeof credentials
const clients: Partial<Record<Actor, APIRequestContext>> = {}
const ids: Partial<Record<Actor, number>> = {}
const pages = new Map<number, string>()
const profiles = new Map<number, number>()
const invites: number[] = []
const browsers = new Set<BrowserContext>()
let organization: { numericId: number; slug: string } | undefined
let mainId = 0
let yearlyId = 0
let mainAdminId = 0
let mainMemberId = 0
let yearlyMemberId = 0
let hiddenId = 0

test.describe.configure({ mode: 'default' })
test.use({ trace: 'off', video: 'off', storageState: { cookies: [], origins: [] } })

function password(): string {
  const value = process.env.TEST_USER_PASSWORD
  if (!value) throw new Error('TEST_USER_PASSWORD が未設定')
  return value
}
function client(actor: Actor): APIRequestContext {
  const value = clients[actor]
  if (!value) throw new Error(`${actor} の認証が未完了`)
  return value
}
async function signIn(actor: Actor): Promise<void> {
  const request = await pwRequest.newContext({ baseURL: API })
  try {
    const login = await request.post('/api/v1/auth/login', { data: { email: credentials[actor], password: password() } })
    expect(login.status(), `${actor} ログイン`).toBe(200)
    const token = (await login.json()).data.accessToken as string
    clients[actor] = await pwRequest.newContext({ baseURL: API, extraHTTPHeaders: { Authorization: `Bearer ${token}` } })
    const me = await client(actor).get('/api/v1/users/me')
    expect(me.status()).toBe(200)
    const identity = (await me.json()).data as { id: number; email: string; systemRole: string | null }
    expect(identity.email).toBe(credentials[actor])
    expect(identity.systemRole).not.toBe('SYSTEM_ADMIN')
    ids[actor] = identity.id
  } finally {
    await request.dispose()
  }
}
async function createPage(pageType: 'MAIN' | 'YEARLY', slug: string, year?: number): Promise<number> {
  const res = await client('admin').post('/api/v1/team/pages', {
    data: { organizationId: organization!.numericId, title: `検証 ${slug}`, slug, pageType, year, visibility: 'MEMBERS_ONLY' },
  })
  expect(res.status(), '検証ページ作成').toBe(201)
  const value = (await res.json()).data as { id: number; organizationId: number; slug: string }
  expect(value.organizationId).toBe(organization!.numericId)
  expect(value.slug).toBe(slug)
  pages.set(value.id, slug)
  const published = await client('admin').patch(`/api/v1/team/pages/${value.id}/publish`, { data: { status: 'PUBLISHED' } })
  expect(published.status()).toBe(200)
  return value.id
}
async function createProfile(pageId: number, userId: number | null, bio: string, visible = true): Promise<number> {
  const res = await client('admin').post('/api/v1/team/members', {
    data: { teamPageId: pageId, userId, displayName: sameName, bio, position: '検証担当' },
  })
  expect(res.status(), '検証紹介作成').toBe(201)
  const value = (await res.json()).data as { id: number; teamPageId: number; userId: number | null }
  expect(value.teamPageId).toBe(pageId)
  expect(value.userId).toBe(userId)
  profiles.set(value.id, pageId)
  if (!visible) {
    const update = await client('admin').put(`/api/v1/team/members/${value.id}`, {
      data: { displayName: sameName, bio, position: '検証担当', isVisible: false },
    })
    expect(update.status()).toBe(200)
  }
  return value.id
}
async function cleanup(): Promise<string[]> {
  const errors: string[] = []
  const admin = clients.admin
  if (organization && admin) {
    for (const [profileId, pageId] of profiles) {
      try {
        const detail = await admin.get(`/api/v1/team/members/${profileId}`)
        if (detail.status() === 200) {
          expect((await detail.json()).data.teamPageId).toBe(pageId)
          expect((await admin.delete(`/api/v1/team/members/${profileId}`)).status()).toBe(204)
        } else expect(detail.status()).toBe(404)
      } catch { errors.push(`profile:${profileId}`) }
    }
    if (!errors.length) for (const [pageId, slug] of pages) {
      try {
        const detail = await admin.get(`/api/v1/team/pages/${pageId}`)
        if (detail.status() === 200) {
          const value = (await detail.json()).data
          expect(value.organizationId).toBe(organization.numericId)
          expect(value.slug).toBe(slug)
          expect((await admin.delete(`/api/v1/team/pages/${pageId}`)).status()).toBe(204)
        } else expect(detail.status()).toBe(404)
      } catch { errors.push(`page:${pageId}`) }
    }
    for (const id of invites) {
      try { expect([204, 404]).toContain((await admin.delete(`/api/v1/organizations/${organization.slug}/invite-tokens/${id}`)).status()) }
      catch { errors.push(`invite:${id}`) }
    }
    if (!errors.length) {
      try {
        const detail = await admin.get(`/api/v1/organizations/${organization.slug}`)
        expect(detail.status()).toBe(200)
        expect((await detail.json()).data.numericId).toBe(organization.numericId)
        expect((await admin.delete(`/api/v1/organizations/${organization.slug}`)).status()).toBe(204)
      } catch { errors.push(`organization:${organization.numericId}`) }
    }
  }
  for (const [name, api] of Object.entries(clients)) {
    try { await api.dispose() } catch { errors.push(`api:${name}`) }
  }
  return errors
}
async function openAs(browser: Browser, actor: Actor): Promise<Page> {
  const context = await browser.newContext({ baseURL: test.info().project.use.baseURL, storageState: { cookies: [], origins: [] } })
  browsers.add(context)
  const page = await context.newPage()
  await loginViaApi(page, { email: credentials[actor], password: password() }, { apiBaseUrl: API })
  const me = await page.request.get(`${API}/api/v1/users/me`)
  expect(me.status()).toBe(200)
  expect((await me.json()).data.id).toBe(ids[actor])
  return page
}
async function openMembers(page: Page, scope: 'organizations' | 'teams', slug: string): Promise<void> {
  await page.goto(`/${scope}/${slug}`, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await waitForSpinnerGone(page)
  await dismissPermissionSetupDialogIfShown(page)
  const memberLink = page.getByRole('tablist').getByRole('link', { name: /メンバー$/ }).first()
  await expect(memberLink).toBeVisible({ timeout: 30_000 })
  await memberLink.click({ timeout: 15_000 })
  await expect(page.getByTestId('scope-member-subnav-members')).toHaveAttribute('aria-current', 'page')
}

test.beforeAll(async () => {
  test.setTimeout(240_000)
  try {
    for (const actor of Object.keys(credentials) as Actor[]) await signIn(actor)
    const res = await client('admin').post('/api/v1/organizations', { data: { name: `CMP1140 ${suffix}`, slug: orgSlug, orgType: 'OTHER', visibility: 'PRIVATE' } })
    expect(res.status()).toBe(201)
    const value = (await res.json()).data as { numericId: number; slug: string }
    expect(value.slug).toBe(orgSlug)
    organization = value
    for (const actor of ['member', 'noProfile'] as const) {
      const invite = await client('admin').post(`/api/v1/organizations/${orgSlug}/invite-tokens`, { data: { roleId: 4, expiresIn: '1d', maxUses: 1 } })
      expect(invite.status()).toBe(201)
      const invitation = (await invite.json()).data as { id: number; token: string }
      invites.push(invitation.id)
      const joined = await client(actor).post(`/api/v1/invite/${invitation.token}/join`)
      expect(joined.status(), `${actor} 参加`).toBe(200)
    }
    mainId = await createPage('MAIN', `main-${suffix}`)
    yearlyId = await createPage('YEARLY', `year-${suffix}`, 2024)
    mainAdminId = await createProfile(mainId, ids.admin!, mainAdminBio)
    mainMemberId = await createProfile(mainId, ids.member!, mainMemberBio)
    yearlyMemberId = await createProfile(yearlyId, ids.member!, yearlyBio)
    hiddenId = await createProfile(mainId, null, hiddenBio, false)
  } catch (error) {
    const failures = await cleanup()
    throw new AggregateError([error, ...failures.map((f) => new Error(f))], 'fixture準備失敗')
  }
})
test.afterAll(async () => {
  const failures = await cleanup()
  expect(failures, '所有fixtureの後始末').toEqual([])
})
test.afterEach(async () => {
  for (const context of browsers) await context.close()
  browsers.clear()
})

test('組織の名簿はIDでメイン紹介へ紐づき、年度は別の詳細を開く', async ({ browser }) => {
  test.setTimeout(240_000)
  const page = await openAs(browser, 'admin')
  await openMembers(page, 'organizations', orgSlug)
  await expect(page.getByTestId(`member-profile-open-${ids.noProfile}`)).toHaveCount(0)
  const opener = page.getByTestId(`member-profile-open-${ids.member}`)
  await expect(opener).toBeVisible({ timeout: 30_000 })
  await opener.click({ timeout: 15_000 })
  const dialog = page.getByTestId('member-profile-detail')
  await expect(dialog).toBeVisible()
  await expect(dialog).toContainText(mainMemberBio)
  await expect(dialog).not.toContainText(mainAdminBio)
  await expect(dialog).not.toContainText(yearlyBio)
  await page.keyboard.press('Escape')
  await expect(dialog).not.toBeVisible()
  await expect(opener).toBeFocused()
  await page.getByTestId(`member-profile-open-${ids.admin}`).click({ timeout: 15_000 })
  await expect(dialog).toContainText(mainAdminBio)
  await page.keyboard.press('Escape')
  await page.getByTestId('scope-member-subnav-member-profiles').click({ timeout: 15_000 })
  await expect(page.getByTestId('scope-member-subnav-member-profiles')).toHaveAttribute('aria-current', 'page')
  const mainPage = page.locator('.p-card').filter({ hasText: `検証 main-${suffix}` })
  await mainPage.getByRole('button', { name: 'メンバーを見る' }).click({ timeout: 15_000 })
  await expect(page.getByTestId(`member-profile-card-open-${mainMemberId}`)).toBeVisible()
  await expect(page.getByTestId(`member-profile-card-open-${mainAdminId}`)).toBeVisible()
  await expect(page.getByTestId(`member-profile-card-open-${hiddenId}`)).toBeDisabled()
  // 年度ページはUIから選択し、そのカードの詳細がメインと混ざらないことを確認する。
  await page.getByRole('button', { name: 'ページ一覧に戻る' }).click({ timeout: 15_000 })
  const yearlyPage = page.locator('.p-card').filter({ hasText: `検証 year-${suffix}` })
  await yearlyPage.getByRole('button', { name: 'メンバーを見る' }).click({ timeout: 15_000 })
  await page.getByTestId(`member-profile-card-open-${yearlyMemberId}`).click({ timeout: 15_000 })
  await expect(dialog).toContainText(yearlyBio)
  await expect(dialog).not.toContainText(mainMemberBio)
  await page.keyboard.press('Escape')
})

test('チームの上部メンバーから一覧と紹介へ移動できる', async ({ browser }) => {
  test.setTimeout(240_000)
  const page = await openAs(browser, 'admin')
  await openMembers(page, 'teams', TEAM)
  await page.getByTestId('scope-member-subnav-member-profiles').click({ timeout: 15_000 })
  await expect(page).toHaveURL(new RegExp(`/teams/${TEAM}/member-profiles`))
  await expect(page.getByTestId('scope-member-subnav-member-profiles')).toHaveAttribute('aria-current', 'page')
  await page.getByTestId('scope-member-subnav-members').click({ timeout: 15_000 })
  await expect(page.getByTestId('scope-member-subnav-members')).toHaveAttribute('aria-current', 'page')
})

test('非所属は他組織の紹介データと直URLへ到達できない', async ({ browser }) => {
  test.setTimeout(240_000)
  const hidden = await client('member').get(`/api/v1/team/members/${hiddenId}`)
  expect(hidden.status()).toBe(404)
  const direct = await client('outsider').get(`/api/v1/team/members/${mainMemberId}`)
  expect([403, 404]).toContain(direct.status())
  const page = await openAs(browser, 'outsider')
  await page.goto(`/organizations/${orgSlug}/member-profiles`, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await expect(page.getByTestId(`member-profile-card-open-${mainMemberId}`)).toHaveCount(0)
  await expect(page.getByText(mainMemberBio)).toHaveCount(0)
})
