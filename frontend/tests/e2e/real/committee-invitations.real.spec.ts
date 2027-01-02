import { test, expect, type Browser, type BrowserContext, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * 実機E2E: 委員会詳細（/committees/[id]）の「招集中」一覧。モックなし。
 *
 * 前提データは全て API で RUN_TAG 付きに作る（自前の組織・委員会）。DB への直接 DML は行わない。
 *   組織A: e2e-user(委員長/組織 ADMIN)、e2e-dummy-2(副委員長)、e2e-dummy-3(組織メンバー・招集される人)、
 *          e2e-dummy-1(組織メンバーだが委員ではない)
 *   e2e-dummy-5: 組織に入っていない宛先（実名を返してはならない）
 *   e2e-outsider: 他組織の利用者
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   npx playwright test -c playwright-committee-invitations.config.ts
 * SHOT_DIR を渡すと画面の画像をそこへ残す。
 */
const API = process.env.API_BASE_URL ?? 'http://localhost:8080'
const BASE = process.env.BASE_URL ?? 'http://localhost:3000'
const SHOT_DIR = process.env.SHOT_DIR
const PASSWORD = 'TestPass2026!'
const RUN_TAG = `R${Date.now().toString(36)}`
const mail = (n: string) => `${n}@test.mannschaft.local`

test.setTimeout(180_000)
// storageState を使わず、利用者ごとに自前でログインする。
test.use({ storageState: { cookies: [], origins: [] } })

type Who = 'chair' | 'vice' | 'invitee' | 'orgOnly' | 'stranger' | 'outsider'
const ACCOUNTS: Record<Who, string> = {
  chair: mail('e2e-user'),
  vice: mail('e2e-dummy-2'),
  invitee: mail('e2e-dummy-3'),
  orgOnly: mail('e2e-dummy-1'),
  stranger: mail('e2e-dummy-5'),
  outsider: mail('e2e-outsider'),
}

interface Session { ctx: BrowserContext, page: Page, token: string, userId: number, fullName: string }
const sessions = {} as Record<Who, Session>
let org = { slug: '', id: 0 }
const inviteTokenIds: number[] = []
let committeeId = 0
let strangerIssuedName: string | null | undefined

interface ApiResult { status: number, text: string, data: Record<string, unknown> }

async function openSession(browser: Browser, who: Who): Promise<Session> {
  const ctx = await browser.newContext({ baseURL: BASE, locale: 'ja-JP', timezoneId: 'Asia/Tokyo' })
  const page = await ctx.newPage()
  await loginViaApi(page, { email: ACCOUNTS[who], password: PASSWORD }, { apiBaseUrl: API })
  const login = await page.request.post(`${API}/api/v1/auth/login`, { data: { email: ACCOUNTS[who], password: PASSWORD } })
  expect(login.ok(), `login ${who}`).toBeTruthy()
  const token = ((await login.json()) as { data: { accessToken: string } }).data.accessToken
  const me = (await (await page.request.get(`${API}/api/v1/users/me`)).json()) as {
    data: { id: number, lastName: string, firstName: string }
  }
  return { ctx, page, token, userId: me.data.id, fullName: `${me.data.lastName} ${me.data.firstName}` }
}

async function api(who: Who, method: 'get' | 'post' | 'delete', path: string, data?: unknown): Promise<ApiResult> {
  const s = sessions[who]
  const res = await s.page.request[method](`${API}${path}`, {
    headers: { Authorization: `Bearer ${s.token}` },
    ...(data === undefined ? {} : { data }),
  })
  const text = await res.text()
  let parsed: { data?: Record<string, unknown> } = {}
  try { parsed = JSON.parse(text) as typeof parsed } catch { /* 本文なし */ }
  return { status: res.status(), text, data: parsed.data ?? {} }
}

async function openCommittee(who: Who) {
  const { page } = sessions[who]
  await page.goto(`/committees/${committeeId}`)
  await waitForHydration(page)
  const later = page.getByRole('button', { name: 'あとで決める' })
  if (await later.isVisible().catch(() => false)) await later.click()
  return page
}

async function invite(userId: number) {
  const r = await api('chair', 'post', `/api/v1/committees/${committeeId}/invitations`, {
    inviteeUserIds: [userId], proposedRole: 'MEMBER',
  })
  expect(r.status, r.text).toBe(201)
  return (r.data.invitations as { id: number, inviteToken: string, inviteeDisplayName?: string | null }[])[0]!
}

/** 表示言語を替える。画面はログイン中の利用者の言語（localStorage の currentUser）を Cookie より優先する。 */
async function setLocale({ page, ctx }: Session, locale: string) {
  await page.evaluate((value) => {
    const user = JSON.parse(localStorage.getItem('currentUser') ?? '{}') as Record<string, unknown>
    localStorage.setItem('currentUser', JSON.stringify({ ...user, locale: value }))
  }, locale)
  await ctx.addCookies([{ name: 'i18n_locale', value: locale, url: BASE }])
}

async function shot(page: Page, name: string) {
  if (SHOT_DIR) await page.screenshot({ path: `${SHOT_DIR}/${name}.png`, fullPage: true })
}

test.describe.serial('委員会詳細の招集中一覧 実機E2E', () => {
  test.beforeAll(async ({ browser }) => {
    for (const who of Object.keys(ACCOUNTS) as Who[]) sessions[who] = await openSession(browser, who)
    const o = await api('chair', 'post', '/api/v1/organizations', {
      name: `招集一覧-${RUN_TAG}`, slug: `ci-${RUN_TAG.toLowerCase()}`, orgType: 'COMMUNITY', visibility: 'PUBLIC',
    })
    expect(o.status, o.text).toBe(201)
    org = { slug: o.data.slug as string, id: o.data.numericId as number }
    for (const who of ['vice', 'invitee', 'orgOnly'] as Who[]) {
      const inv = await api('chair', 'post', `/api/v1/organizations/${org.slug}/invite-tokens`, { roleId: 4, maxUses: 1, expiresIn: '1d' })
      expect(inv.status, inv.text).toBe(201)
      inviteTokenIds.push(inv.data.id as number)
      const j = await api(who, 'post', `/api/v1/invite/${inv.data.token as string}/join`)
      expect(j.status, `${who} join: ${j.text}`).toBe(200)
    }
    // 委員会は設立直後（DRAFT）のまま使う。「編集する」と「活動を開始する」が並ぶ状態になる。
    const c = await api('chair', 'post', `/api/v1/organizations/${org.id}/committees`, {
      name: `招集の確認-${RUN_TAG}`, initialChairUserId: sessions.chair.userId,
    })
    expect(c.status, c.text).toBe(201)
    committeeId = c.data.id as number
    // 副委員長は招集→受諾で委員にする
    const v = await api('chair', 'post', `/api/v1/committees/${committeeId}/invitations`, {
      inviteeUserIds: [sessions.vice.userId], proposedRole: 'VICE_CHAIR',
    })
    expect(v.status, v.text).toBe(201)
    const viceToken = (v.data.invitations as { inviteToken: string }[])[0]!.inviteToken
    const acc = await api('vice', 'post', '/api/v1/committee-invitations/accept-by-token', { inviteToken: viceToken })
    expect(acc.status, acc.text).toBe(200)

    await invite(sessions.invitee.userId)
    strangerIssuedName = (await invite(sessions.stranger.userId)).inviteeDisplayName
  })

  test.afterAll(async () => {
    try {
      if (org.slug && sessions.chair) {
        for (const who of ['vice', 'invitee', 'orgOnly'] as Who[]) await api(who, 'delete', `/api/v1/organizations/${org.slug}/me`)
        for (const id of inviteTokenIds) await api('chair', 'delete', `/api/v1/organizations/${org.slug}/invite-tokens/${id}`)
        await api('chair', 'delete', `/api/v1/organizations/${org.slug}`)
      }
    } finally {
      for (const s of Object.values(sessions)) await s?.ctx.close()
    }
  })

  test('INV-01 委員長: 名前・状態が見え、組織外の宛先は実名を出さない', async () => {
    const page = await openCommittee('chair')
    await expect(page.getByTestId('committee-detail-members')).toBeVisible({ timeout: 30_000 })
    await shot(page, '01-chair-ja')

    const rows = page.getByTestId('committee-invitation-row')
    await expect(rows).toHaveCount(2)
    const member = rows.filter({ hasText: sessions.invitee.fullName })
    await expect(member).toHaveCount(1)
    await expect(member.getByTestId('committee-invitation-status')).toHaveText('承諾待ち')
    await expect(member.getByTestId('committee-invitation-cancel')).toBeVisible()

    await expect(rows.filter({ hasText: `ID: ${sessions.stranger.userId}` })).toHaveCount(1)
    await expect(page.locator('body')).not.toContainText(sessions.stranger.fullName)
    await expect(page.locator('body')).not.toContainText('PENDING')
  })

  test('INV-02 組織外の宛先の実名は一覧・発行応答のどちらの API にも載らない', async () => {
    expect(strangerIssuedName ?? null).toBeNull()
    const list = await api('chair', 'get', `/api/v1/committees/${committeeId}/invitations`)
    expect(list.status).toBe(200)
    expect(list.text).toContain(sessions.invitee.fullName)
    expect(list.text).not.toContain(sessions.stranger.fullName)
  })

  for (const locale of ['ja', 'en', 'de'] as const) {
    test(`INV-03 幅375pxで横にはみ出さない（${locale}）`, async () => {
      const { page } = sessions.chair
      await setLocale(sessions.chair, locale)
      await page.setViewportSize({ width: 375, height: 812 })
      try {
        await openCommittee('chair')
        await expect(page.getByTestId('committee-edit-open')).toBeVisible({ timeout: 30_000 })
        await expect(page.locator('html')).toHaveAttribute('lang', new RegExp(`^${locale}`))
        await shot(page, `03-chair-375-${locale}`)
        const width = await page.evaluate(() => document.documentElement.scrollWidth)
        expect(width).toBeLessThanOrEqual(375)
      } finally {
        await page.setViewportSize({ width: 1280, height: 800 })
        await setLocale(sessions.chair, 'ja')
      }
    })
  }

  test('INV-04 副委員長: 一覧は見えるが取り下げは出ない。委員でない人には一覧が出ない', async () => {
    const vice = await openCommittee('vice')
    await expect(vice.getByTestId('committee-invitation-row')).toHaveCount(2, { timeout: 30_000 })
    await expect(vice.getByTestId('committee-invitation-cancel')).toHaveCount(0)
    await shot(vice, '04-vice-ja')

    // 準備中の委員会は委員でない人に見えないので、活動中にして組織メンバーが画面を開ける状態で確かめる
    const act = await api('chair', 'post', `/api/v1/committees/${committeeId}/status`, { action: 'ACTIVATE' })
    expect(act.status, act.text).toBe(200)
    for (const who of ['orgOnly', 'outsider'] as Who[]) {
      const page = await openCommittee(who)
      // 組織メンバーには委員会名だけの画面、他組織の人には「見つからない」案内が出る
      await expect(who === 'orgOnly'
        ? page.getByRole('heading', { name: `招集の確認-${RUN_TAG}` })
        : page.getByTestId('committee-detail-error-state')).toBeVisible({ timeout: 30_000 })
      await expect(page.getByTestId('committee-invitation-row')).toHaveCount(0)
      await expect(page.locator('body')).not.toContainText(sessions.invitee.fullName)
      const r = await api(who, 'get', `/api/v1/committees/${committeeId}/invitations`)
      expect([403, 404], `${who}: ${r.status}`).toContain(r.status)
      expect(r.text).not.toContain(sessions.invitee.fullName)
    }
  })

  test('INV-05 委員長が画面から取り下げると一覧から消え、サーバー側も未解決でなくなる', async () => {
    const page = await openCommittee('chair')
    const row = page.getByTestId('committee-invitation-row').filter({ hasText: sessions.invitee.fullName })
    await row.getByTestId('committee-invitation-cancel').click()
    await expect(row).toHaveCount(0, { timeout: 30_000 })
    await expect(page.getByTestId('committee-invitation-row')).toHaveCount(1)
    await shot(page, '05-chair-after-cancel')
    const list = await api('chair', 'get', `/api/v1/committees/${committeeId}/invitations`)
    expect(list.text).not.toContain(sessions.invitee.fullName)
  })
})
