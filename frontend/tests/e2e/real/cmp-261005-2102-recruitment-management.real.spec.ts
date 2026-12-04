import { randomUUID } from 'node:crypto'
import { expect, test as base, type Locator, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * 所有者が専用チームの募集一覧から設定・起票できることを、実 API とブラウザで確認する。
 * API はアカウント認証、専用チームと所属の準備、スナップショットの読取確認、後始末に使う。
 */
const API_ORIGIN = process.env.API_BASE_URL ?? 'http://localhost:8080'
const API = `${API_ORIGIN}/api/v1`
const PASSWORD = 'TestPass2026!'
const OWNER = { email: 'e2e-dummy-1@test.mannschaft.local', password: PASSWORD }
const MEMBER = { email: 'e2e-supporter@test.mannschaft.local', password: PASSWORD }
const OUTSIDER = { email: 'e2e-outsider@test.mannschaft.local', password: PASSWORD }

interface World {
  slug: string
  scopeId: number
  headers: { Authorization: string }
  policyId?: number
  templateId?: number
  listingId?: number
  snapshotId?: number
}

const test = base.extend<{ world: World }>({
  world: async ({ request }, use) => {
    const ownerLogin = await request.post(`${API}/auth/login`, { data: OWNER })
    expect(ownerLogin.status(), '専用チーム管理者のログイン').toBe(200)
    const { data: owner } = (await ownerLogin.json()) as { data: { accessToken: string } }
    const headers = { Authorization: `Bearer ${owner.accessToken}` }
    const slug = `cmp-2102-${randomUUID().slice(0, 12)}`

    const created = await request.post(`${API}/teams`, {
      headers,
      data: { name: slug, slug, visibility: 'MEMBERS_AND_ABOVE' },
    })
    expect(created.status(), '専用チームの作成').toBe(201)
    const { data: team } = (await created.json()) as { data: { slug: string; numericId: number } }
    const world: World = { slug: team.slug, scopeId: team.numericId, headers }

    try {
      expect(world.scopeId).toBeGreaterThan(0)
      await use(world)
    } finally {
      // 募集のアーカイブ後も参照されるスナップショットは募集と一緒に保持し、隔離DBの破棄で回収する。
      for (const [resource, id] of [
        ['recruitment-listings', world.listingId],
        ['recruitment-templates', world.templateId],
        ['cancellation-policies', world.policyId],
      ] as const) {
        if (id == null) continue
        const response = await request.post(`${API}/${resource}/${id}/archive`, { headers })
        expect.soft(response.status(), `作成した ${resource}/${id} を後始末: ${await response.text()}`).toBe(204)
      }
      const removed = await request.delete(`${API}/teams/${world.slug}`, { headers })
      expect.soft(removed.status(), `専用チームの後始末: ${await removed.text()}`).toBe(204)
    }
  },
})

test.use({ storageState: { cookies: [], origins: [] } })
test.setTimeout(150_000)

async function openListings(page: Page, slug: string) {
  await page.goto(`/teams/${slug}/recruitment-listings`)
  await waitForHydration(page)
}

async function setNumber(input: Locator, value: number) {
  await input.press('ControlOrMeta+A')
  await input.press('Backspace')
  await input.pressSequentially(String(value))
  await input.press('Tab')
}

async function selectOption(page: Page, field: string, label: string) {
  await page.locator(field).click()
  await page.getByRole('option', { name: label, exact: true }).click()
}

async function submitAndObserve(page: Page, method: string, path: string, button: Locator, status: number) {
  const [response] = await Promise.all([
    page.waitForResponse(r => new URL(r.url()).pathname === path && r.request().method() === method),
    button.click(),
  ])
  expect(response.status(), `${method} ${path}`).toBe(status)
  return response
}

function policyRow(page: Page, name: string) {
  return page.getByRole('listitem').filter({ has: page.getByText(name, { exact: true }) })
}

test('管理者は募集一覧からポリシーとテンプレートを作成し、参照中の保護と募集への複製を確認できる', async ({ page, request, world }) => {
  const name = `ポリシー ${world.slug}`
  const template = `テンプレート ${world.slug}`
  const title = `募集 ${world.slug}`
  const policiesLink = page.getByRole('link', { name: 'キャンセルポリシー', exact: true })
  const templatesLink = page.getByRole('link', { name: '募集テンプレート', exact: true })
  const listingsLink = page.getByRole('link', { name: '募集枠管理', exact: true })
  const save = page.getByRole('button', { name: '保存', exact: true })
  const path = `/api/v1/teams/${world.scopeId}`

  await loginViaApi(page, OWNER, { apiBaseUrl: API_ORIGIN, deferNavigation: true })
  await openListings(page, world.slug)
  await policiesLink.click()
  await expect(page).toHaveURL(`/teams/${world.slug}/cancellation-policies`)
  await page.getByRole('button', { name: 'ポリシー作成', exact: true }).click()
  await page.locator('#policy-name').fill(name)
  await setNumber(page.locator('#policy-free-hours'), 48)
  await page.getByRole('button', { name: '段階を追加', exact: true }).click()
  await setNumber(page.locator('#policy-tier-hours-0'), 24)
  await setNumber(page.locator('#policy-tier-value-0'), 50)
  const createdPolicy = await submitAndObserve(page, 'POST', `${path}/cancellation-policies`, save, 201)
  world.policyId = (await createdPolicy.json()).data.id
  await expect(policyRow(page, name)).toBeVisible()

  await listingsLink.click()
  await templatesLink.click()
  await expect(page).toHaveURL(`/teams/${world.slug}/recruitment-templates`)
  await page.getByRole('button', { name: 'テンプレートを作成', exact: true }).click()
  await page.locator('#template-name').fill(template)
  await page.locator('#template-title').fill(title)
  await page.locator('#template-location').fill('実機検証コート')
  await selectOption(page, '#template-category', '練習試合相手募集')
  const defaults = { capacity: 8, minCapacity: 4, duration: 60, deadline: 24, autoCancel: 6 }
  for (const [field, value] of Object.entries(defaults)) {
    await setNumber(page.locator(`#template-${field}`), value)
  }
  await selectOption(page, '#template-policy', name)
  const createdTemplate = await submitAndObserve(page, 'POST', `${path}/recruitment-templates`, save, 201)
  world.templateId = (await createdTemplate.json()).data.id
  await expect(policyRow(page, template)).toBeVisible()

  await listingsLink.click()
  await policiesLink.click()
  const inUse = policyRow(page, name)
  await expect(inUse).toContainText('このポリシーは参照中のため変更できません')
  await expect(inUse.getByRole('button', { name: '編集', exact: true })).toBeDisabled()
  await expect(inUse.getByRole('button', { name: 'アーカイブ', exact: true })).toBeDisabled()

  await listingsLink.click()
  await page.getByRole('button', { name: '作成', exact: true }).click()
  await page.getByRole('button', { name: 'テンプレートから作成', exact: true }).click()
  await page.getByRole('button', { name: template, exact: true }).click()
  const start = new Intl.DateTimeFormat('sv-SE', {
    timeZone: 'Asia/Tokyo', year: 'numeric', month: '2-digit', day: '2-digit',
    hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
  }).format(new Date(Date.now() + 3 * 24 * 3600_000))
  await page.locator('#template-apply-startAt').fill(start)
  await page.locator('#template-apply-startAt').press('Tab')
  const createdListing = await submitAndObserve(
    page, 'POST', `${path}/recruitment-listings/from-template`,
    page.locator('form').filter({ has: page.locator('#template-apply-startAt') }).getByRole('button', { name: '作成', exact: true }),
    201,
  )
  const { data: listing } = (await createdListing.json()) as { data: { id: number; cancellationPolicyId: number } }
  world.listingId = listing.id
  world.snapshotId = listing.cancellationPolicyId
  expect(world.snapshotId).toBeGreaterThan(0)
  expect(world.snapshotId).not.toBe(world.policyId)
  await expect(page).toHaveURL(`/recruitment-listings/${listing.id}`)
  await expect(page.getByRole('heading', { name: title, exact: true })).toBeVisible()

  await openListings(page, world.slug)
  await templatesLink.click()
  await policyRow(page, template).getByRole('button', { name: '編集', exact: true }).click()
  await selectOption(page, '#template-policy', 'ポリシーなし')
  const updatedTemplate = await submitAndObserve(page, 'PATCH', `/api/v1/recruitment-templates/${world.templateId}`, save, 200)
  expect((await updatedTemplate.json()).data.defaultResource.defaultCancellationPolicyId).toBeNull()
  await expect(save).toBeHidden()
  await listingsLink.click()
  await policiesLink.click()
  const editPolicy = policyRow(page, name).getByRole('button', { name: '編集', exact: true })
  await expect(editPolicy).toBeEnabled()
  await editPolicy.click()
  await setNumber(page.locator('#policy-tier-value-0'), 75)
  const updatedPolicy = await submitAndObserve(page, 'PATCH', `/api/v1/cancellation-policies/${world.policyId}`, save, 200)
  expect((await updatedPolicy.json()).data.tiers).toMatchObject([expect.objectContaining({ feeValue: 75 })])

  const snapshot = await request.get(`${API}/cancellation-policies/${world.snapshotId}`, { headers: world.headers })
  expect(snapshot.status(), '作成済み募集に保存されたポリシーの読取').toBe(200)
  expect((await snapshot.json()).data).toMatchObject({
    isTemplatePolicy: false,
    freeUntilHoursBefore: 48,
    tiers: [expect.objectContaining({ feeValue: 50 })],
  })
})

test('一般メンバーには管理導線がなく、一般メンバーと部外者の直打ちは拒否される', async ({ page, browser, baseURL, request, world }) => {
  const memberLogin = await request.post(`${API}/auth/login`, { data: MEMBER })
  expect(memberLogin.status(), '専用チームに参加する一般メンバーのログイン').toBe(200)
  const { data: member } = (await memberLogin.json()) as { data: { accessToken: string } }
  const invitation = await request.post(`${API}/teams/${world.slug}/invite-tokens`, {
    headers: world.headers,
    data: { roleId: 4, expiresIn: '1d', maxUses: 1 },
  })
  expect(invitation.status(), '非公開の専用チームへの MEMBER 招待').toBe(201)
  const { data: invite } = (await invitation.json()) as { data: { token: string } }
  const joined = await request.post(`${API}/invite/${invite.token}/join`, {
    headers: { Authorization: `Bearer ${member.accessToken}` },
  })
  expect(joined.status(), '専用チームへ一般メンバーとして参加').toBe(200)

  await loginViaApi(page, MEMBER, { apiBaseUrl: API_ORIGIN, deferNavigation: true })
  const permission = page.waitForResponse(r => new URL(r.url()).pathname === `/api/v1/teams/${world.slug}/me/permissions`)
  await openListings(page, world.slug)
  const response = await permission
  expect(response.status()).toBe(200)
  expect((await response.json()).data.roleName).toBe('MEMBER')
  await expect(page.getByRole('heading', { name: '募集枠管理', exact: true })).toBeVisible()
  await expect(page.getByRole('link', { name: '募集テンプレート', exact: true })).toBeHidden()
  await expect(page.getByRole('link', { name: 'キャンセルポリシー', exact: true })).toBeHidden()

  const outsiderContext = await browser.newContext({ baseURL, locale: 'ja-JP', timezoneId: 'Asia/Tokyo' })
  try {
    const outsiderPage = await outsiderContext.newPage()
    await loginViaApi(outsiderPage, OUTSIDER, { apiBaseUrl: API_ORIGIN, deferNavigation: true })
    for (const actor of [page, outsiderPage]) {
      for (const section of ['recruitment-templates', 'cancellation-policies']) {
        await actor.goto(`/teams/${world.slug}/${section}`)
        await waitForHydration(actor)
        await expect(actor.getByTestId('scope-not-found')).toBeVisible()
      }
    }
  } finally {
    await outsiderContext.close()
  }
})
