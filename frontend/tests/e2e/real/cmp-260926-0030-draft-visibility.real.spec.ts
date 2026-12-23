import { expect, request as pwRequest, test, type APIRequestContext, type Browser, type BrowserContext, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration, waitForSpinnerGone } from '../helpers/wait'
import { dismissPermissionSetupDialogIfShown } from '../helpers/circulation-real'

// 実 API・実 DB・実ブラウザ。副管理者の実効権限はグループの付与と空設定で検証する。
const API = process.env.API_BASE_URL ?? 'http://localhost:8080'
const tag = `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`
const credentials = {
  admin: 'e2e-user@test.mannschaft.local',
  delegated: 'e2e-dummy-6@test.mannschaft.local',
  plain: 'e2e-dummy-7@test.mannschaft.local',
  outsider: 'e2e-outsider@test.mannschaft.local',
  crossDeputy: 'e2e-dummy-8@test.mannschaft.local',
} as const
type Actor = keyof typeof credentials
const clients: Partial<Record<Actor, APIRequestContext>> = {}
const ids: Partial<Record<Actor, number>> = {}
const contexts = new Set<BrowserContext>()
const orgs: { slug: string; numericId: number; owner: Actor }[] = []
const pages: { id: number; slug: string }[] = []
const profiles: { id: number; pageId: number }[] = []
const invites: { id: number; slug: string; owner: Actor }[] = []
let crossGroupId = 0
let otherOrg: { slug: string; numericId: number; owner: Actor }
let groupId = 0
let cleaned = false
let org: { slug: string; numericId: number; owner: Actor }
let draftId = 0
let publishedId = 0
let draftProfile = 0
let publishedProfile = 0
const draftTitle = `下書き年度 ${tag}`
const publishedTitle = `公開年度 ${tag}`
const draftBio = `下書き紹介 ${tag}`
const publishedBio = `公開紹介 ${tag}`

test.describe.configure({ mode: 'serial' })
test.use({ trace: 'off', video: 'off', screenshot: 'off', storageState: { cookies: [], origins: [] } })
function api(actor: Actor): APIRequestContext {
  const result = clients[actor]
  if (!result) throw new Error(`${actor} is not signed in`)
  return result
}
function password(): string {
  if (!process.env.TEST_USER_PASSWORD) throw new Error('TEST_USER_PASSWORD が未設定')
  return process.env.TEST_USER_PASSWORD
}
async function signIn(actor: Actor) {
  const anonymous = await pwRequest.newContext({ baseURL: API })
  try {
    const login = await anonymous.post('/api/v1/auth/login', { data: { email: credentials[actor], password: password() } })
    expect(login.status()).toBe(200)
    const token = (await login.json()).data.accessToken as string
    clients[actor] = await pwRequest.newContext({ baseURL: API, extraHTTPHeaders: { Authorization: `Bearer ${token}` } })
    const me = await api(actor).get('/api/v1/users/me')
    expect(me.status()).toBe(200)
    const identity = (await me.json()).data as { id: number; email: string; systemRole: string | null }
    expect(identity.email).toBe(credentials[actor])
    expect(identity.systemRole).not.toBe('SYSTEM_ADMIN')
    ids[actor] = identity.id
  } finally { await anonymous.dispose() }
}
async function createOrg(owner: Actor, slug: string) {
  const response = await api(owner).post('/api/v1/organizations', { data: { name: `CMP0030 ${slug}`, slug, orgType: 'OTHER', visibility: 'PRIVATE' } })
  expect(response.status()).toBe(201)
  const value = (await response.json()).data as { slug: string; numericId: number }
  expect(value.slug).toBe(slug)
  const result = { ...value, owner }
  orgs.push(result)
  return result
}
async function createPage(title: string, slug: string, year: number, publish: boolean) {
  const response = await api('admin').post('/api/v1/team/pages', { data: { organizationId: org.numericId, title, slug, pageType: 'YEARLY', year, visibility: 'MEMBERS_ONLY' } })
  expect(response.status()).toBe(201)
  const value = (await response.json()).data as { id: number; organizationId: number; slug: string; status: string }
  pages.push({ id: value.id, slug })
  expect(value.organizationId).toBe(org.numericId)
  expect(value.status).toBe('DRAFT')
  if (publish) expect((await api('admin').patch(`/api/v1/team/pages/${value.id}/publish`, { data: { status: 'PUBLISHED' } })).status()).toBe(200)
  return value.id
}
async function createProfile(pageId: number, bio: string) {
  const response = await api('admin').post('/api/v1/team/members', { data: { teamPageId: pageId, userId: null, displayName: `紹介 ${tag}`, bio, position: '検証担当' } })
  expect(response.status()).toBe(201)
  const value = (await response.json()).data as { id: number; teamPageId: number }
  profiles.push({ id: value.id, pageId })
  expect(value.teamPageId).toBe(pageId)
  return value.id
}
async function cleanup(): Promise<string[]> {
  if (cleaned) return []
  cleaned = true
  const errors: string[] = []
  const admin = clients.admin
  if (org && admin) {
    for (const item of profiles) try {
      const detail = await admin.get(`/api/v1/team/members/${item.id}`)
      if (detail.status() === 200) {
        expect((await detail.json()).data.teamPageId).toBe(item.pageId)
        expect((await admin.delete(`/api/v1/team/members/${item.id}`)).status()).toBe(204)
      } else expect(detail.status()).toBe(404)
    } catch { errors.push(`profile:${item.id}`) }
    for (const item of pages) try {
      const detail = await admin.get(`/api/v1/team/pages/${item.id}`)
      if (detail.status() === 200) {
        const value = (await detail.json()).data
        expect(value.organizationId).toBe(org.numericId)
        expect(value.slug).toBe(item.slug)
        expect((await admin.delete(`/api/v1/team/pages/${item.id}`)).status()).toBe(204)
      } else expect(detail.status()).toBe(404)
    } catch { errors.push(`page:${item.id}`) }
    if (groupId && ids.delegated) try {
      expect((await admin.put(`/api/v1/organizations/${org.slug}/members/${ids.delegated}/permission-groups`, { data: { groupIds: [] } })).status()).toBe(200)
      expect((await admin.delete(`/api/v1/organizations/${org.slug}/permission-groups/${groupId}`)).status()).toBe(204)
    } catch { errors.push(`group:${groupId}`) }
    if (crossGroupId && otherOrg && ids.crossDeputy) try {
      expect((await api('outsider').put(`/api/v1/organizations/${otherOrg.slug}/members/${ids.crossDeputy}/permission-groups`, { data: { groupIds: [] } })).status()).toBe(200)
      expect((await api('outsider').delete(`/api/v1/organizations/${otherOrg.slug}/permission-groups/${crossGroupId}`)).status()).toBe(204)
    } catch { errors.push(`group:${crossGroupId}`) }
    for (const item of invites) try {
      expect([204, 404]).toContain((await api(item.owner).delete(`/api/v1/organizations/${item.slug}/invite-tokens/${item.id}`)).status())
    } catch { errors.push(`invite:${item.id}`) }
  }
  if (!errors.length) for (const item of orgs.reverse()) try {
    const detail = await api(item.owner).get(`/api/v1/organizations/${item.slug}`)
    expect(detail.status()).toBe(200)
    expect((await detail.json()).data.numericId).toBe(item.numericId)
    expect((await api(item.owner).delete(`/api/v1/organizations/${item.slug}`)).status()).toBe(204)
  } catch { errors.push(`organization:${item.slug}`) }
  for (const [name, client] of Object.entries(clients)) try { await client.dispose() } catch { errors.push(`client:${name}`) }
  return errors
}
async function openAs(browser: Browser, actor: Actor): Promise<Page> {
  const context = await browser.newContext({ baseURL: test.info().project.use.baseURL, storageState: { cookies: [], origins: [] } })
  contexts.add(context)
  const page = await context.newPage()
  await loginViaApi(page, { email: credentials[actor], password: password() }, { apiBaseUrl: API })
  const me = await page.request.get(`${API}/api/v1/users/me`)
  expect(me.status()).toBe(200)
  expect((await me.json()).data.id).toBe(ids[actor])
  return page
}
async function openIntroduction(page: Page) {
  await page.goto(`/organizations/${org.slug}`, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await waitForSpinnerGone(page)
  await dismissPermissionSetupDialogIfShown(page)
  const members = page.getByRole('tablist').getByRole('link', { name: /メンバー$/ }).first()
  await expect(members).toBeVisible({ timeout: 30_000 })
  await members.click()
  await page.getByTestId('scope-member-subnav-member-profiles').click()
  await expect(page.getByTestId('scope-member-subnav-member-profiles')).toHaveAttribute('aria-current', 'page')
}

test.beforeAll(async () => {
  test.setTimeout(240_000)
  try {
    for (const actor of Object.keys(credentials) as Actor[]) await signIn(actor)
    org = await createOrg('admin', `cmp0030-a-${tag}`)
    otherOrg = await createOrg('outsider', `cmp0030-b-${tag}`)
    for (const actor of ['delegated', 'plain'] as const) {
      const invite = await api('admin').post(`/api/v1/organizations/${org.slug}/invite-tokens`, { data: { roleId: 4, expiresIn: '1d', maxUses: 1 } })
      expect(invite.status()).toBe(201)
      const invitation = (await invite.json()).data as { id: number; token: string }
      invites.push({ id: invitation.id, slug: org.slug, owner: 'admin' })
      expect((await api(actor).post(`/api/v1/invite/${invitation.token}/join`)).status()).toBe(200)
      expect((await api('admin').patch(`/api/v1/organizations/${org.slug}/members/${ids[actor]}/role`, { data: { roleId: 3 } })).status()).toBe(200)
      expect((await api('admin').put(`/api/v1/organizations/${org.slug}/members/${ids[actor]}/permission-groups`, { data: { groupIds: [] } })).status()).toBe(200)
    }
    const catalog = await api('admin').get(`/api/v1/permissions?scopeType=ORGANIZATION&scopeId=${org.numericId}`)
    expect(catalog.status()).toBe(200)
    const permission = ((await catalog.json()).data as { id: number; name: string }[]).find(p => p.name === 'MANAGE_CONTENT')
    expect(permission).toBeDefined()
    const group = await api('admin').post(`/api/v1/organizations/${org.slug}/permission-groups`, { data: { name: `content-${tag}`, targetRole: 'DEPUTY_ADMIN', permissionIds: [permission!.id] } })
    expect(group.status()).toBe(201)
    groupId = (await group.json()).data.id
    expect((await api('admin').put(`/api/v1/organizations/${org.slug}/members/${ids.delegated}/permission-groups`, { data: { groupIds: [groupId] } })).status()).toBe(200)
    for (const actor of ['delegated', 'plain'] as const) {
      const response = await api(actor).get(`/api/v1/organizations/${org.slug}/me/permissions`)
      expect(response.status()).toBe(200)
      const value = (await response.json()).data as { roleName: string; permissions: string[] }
      expect(value.roleName).toBe('DEPUTY_ADMIN')
      if (actor === 'delegated') expect(value.permissions).toContain('MANAGE_CONTENT')
      else expect(value.permissions, '権限グループを空にした副管理者の実効権限').not.toContain('MANAGE_CONTENT')
    }
    const crossInvite = await api('outsider').post(`/api/v1/organizations/${otherOrg.slug}/invite-tokens`, { data: { roleId: 4, expiresIn: '1d', maxUses: 1 } })
    expect(crossInvite.status()).toBe(201)
    const crossInvitation = (await crossInvite.json()).data as { id: number; token: string }
    invites.push({ id: crossInvitation.id, slug: otherOrg.slug, owner: 'outsider' })
    expect((await api('crossDeputy').post(`/api/v1/invite/${crossInvitation.token}/join`)).status()).toBe(200)
    expect((await api('outsider').patch(`/api/v1/organizations/${otherOrg.slug}/members/${ids.crossDeputy}/role`, { data: { roleId: 3 } })).status()).toBe(200)
    const crossGroup = await api('outsider').post(`/api/v1/organizations/${otherOrg.slug}/permission-groups`, { data: { name: `content-${tag}`, targetRole: 'DEPUTY_ADMIN', permissionIds: [permission!.id] } })
    expect(crossGroup.status()).toBe(201)
    crossGroupId = (await crossGroup.json()).data.id
    expect((await api('outsider').put(`/api/v1/organizations/${otherOrg.slug}/members/${ids.crossDeputy}/permission-groups`, { data: { groupIds: [crossGroupId] } })).status()).toBe(200)
    const crossPermissions = await api('crossDeputy').get(`/api/v1/organizations/${otherOrg.slug}/me/permissions`)
    expect(crossPermissions.status()).toBe(200)
    const crossValue = (await crossPermissions.json()).data as { roleName: string; permissions: string[] }
    expect(crossValue.roleName).toBe('DEPUTY_ADMIN')
    expect(crossValue.permissions).toContain('MANAGE_CONTENT')
    draftId = await createPage(draftTitle, `draft-${tag}`, 2024, false)
    publishedId = await createPage(publishedTitle, `published-${tag}`, 2025, true)
    draftProfile = await createProfile(draftId, draftBio)
    publishedProfile = await createProfile(publishedId, publishedBio)
  } catch (error) {
    const failures = await cleanup()
    throw new AggregateError([error, ...failures.map(f => new Error(f))], 'fixture 準備失敗')
  }
})
test.afterAll(async () => { expect(await cleanup(), '所有 fixture の後始末').toEqual([]) })
test.afterEach(async () => { for (const context of contexts) await context.close(); contexts.clear() })

for (const actor of ['admin', 'delegated', 'plain', 'outsider', 'crossDeputy'] as const) {
  test(`${actor}: 年度一覧・詳細・関連紹介と画面導線`, async ({ browser }) => {
    test.setTimeout(180_000)
    const allowed = actor === 'admin' || actor === 'delegated'
    const list = await api(actor).get(`/api/v1/team/pages?organizationId=${org.numericId}&size=100`)
    if ((actor === 'outsider' || actor === 'crossDeputy')) expect([403, 404]).toContain(list.status())
    else {
      expect(list.status()).toBe(200)
      const values = (await list.json()).data as { id: number }[]
      expect(values.some(p => p.id === draftId)).toBe(allowed)
      expect(values.some(p => p.id === publishedId)).toBe(true)
      const pagedIds: number[] = []
      for (let index = 0; index < values.length; index++) {
        const one = await api(actor).get(`/api/v1/team/pages?organizationId=${org.numericId}&size=1&page=${index}`)
        expect(one.status()).toBe(200)
        const body = (await one.json()) as { data: { id: number }[]; meta: { total: number; page: number; size: number; totalPages: number } }
        expect(body.meta).toMatchObject({ total: values.length, page: index, size: 1, totalPages: values.length })
        expect(body.data).toHaveLength(1)
        pagedIds.push(body.data[0]!.id)
      }
      expect(pagedIds.sort((a, b) => a - b)).toEqual(values.map(p => p.id).sort((a, b) => a - b))
    }
    for (const path of [`/api/v1/team/pages/${draftId}`, `/api/v1/team/members?teamPageId=${draftId}`, `/api/v1/team/members/${draftProfile}`]) {
      const response = await api(actor).get(path)
      expect(response.status(), path).toBe(allowed ? 200 : 404)
      if (allowed) expect(JSON.stringify(await response.json())).toContain(path.includes('/pages/') ? draftTitle : draftBio)
    }
    const draftSections = await api(actor).get(`/api/v1/team/pages/${draftId}/sections`)
    expect(draftSections.status()).toBe(allowed ? 200 : 404)
    const publishedSections = await api(actor).get(`/api/v1/team/pages/${publishedId}/sections`)
    expect(publishedSections.status()).toBe((actor === 'outsider' || actor === 'crossDeputy') ? 404 : 200)
    for (const path of [`/api/v1/team/pages/${publishedId}`, `/api/v1/team/members?teamPageId=${publishedId}`, `/api/v1/team/members/${publishedProfile}`]) {
      const response = await api(actor).get(path)
      expect(response.status(), path).toBe((actor === 'outsider' || actor === 'crossDeputy') ? 404 : 200)
    }
    const page = await openAs(browser, actor)
    if ((actor === 'outsider' || actor === 'crossDeputy')) {
      await page.goto(`/organizations/${org.slug}/member-profiles`, { waitUntil: 'domcontentloaded' })
      await waitForHydration(page)
      await expect(page.getByText(draftTitle)).toHaveCount(0)
      await expect(page.getByText(draftBio)).toHaveCount(0)
      return
    }
    await openIntroduction(page)
    const draftCard = page.locator('.p-card').filter({ hasText: draftTitle })
    await expect(draftCard).toHaveCount(allowed ? 1 : 0)
    const publishedCard = page.locator('.p-card').filter({ hasText: publishedTitle })
    await expect(publishedCard).toBeVisible()
    if (allowed) {
      await draftCard.getByRole('button', { name: 'メンバーを見る' }).click()
      await page.getByTestId(`member-profile-card-open-${draftProfile}`).click()
      await expect(page.getByTestId('member-profile-detail')).toContainText(draftBio)
      await page.keyboard.press('Escape')
      await page.getByRole('button', { name: 'ページ一覧に戻る' }).click()
    }
    await page.locator('.p-card').filter({ hasText: publishedTitle }).getByRole('button', { name: 'メンバーを見る' }).click()
    await page.getByTestId(`member-profile-card-open-${publishedProfile}`).click()
    await expect(page.getByTestId('member-profile-detail')).toContainText(publishedBio)
  })
}


test('付与した権限の剥奪後は下書きだけが見えなくなる', async () => {
  const revoked = await api('admin').put(`/api/v1/organizations/${org.slug}/members/${ids.delegated}/permission-groups`, { data: { groupIds: [] } })
  expect(revoked.status()).toBe(200)
  const permissions = await api('delegated').get(`/api/v1/organizations/${org.slug}/me/permissions`)
  expect(permissions.status()).toBe(200)
  expect((await permissions.json()).data.permissions).not.toContain('MANAGE_CONTENT')
  const list = await api('delegated').get(`/api/v1/team/pages?organizationId=${org.numericId}&size=100`)
  expect(list.status()).toBe(200)
  const values = (await list.json()).data as { id: number }[]
  expect(values.some(p => p.id === draftId)).toBe(false)
  expect(values.some(p => p.id === publishedId)).toBe(true)
  for (const path of [`/api/v1/team/pages/${draftId}`, `/api/v1/team/members?teamPageId=${draftId}`, `/api/v1/team/members/${draftProfile}`]) {
    expect((await api('delegated').get(path)).status(), path).toBe(404)
  }
})
