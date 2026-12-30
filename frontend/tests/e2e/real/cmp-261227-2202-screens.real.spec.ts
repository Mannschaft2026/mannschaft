/**
 * CMP-261227-2202 欠席連絡の添付停止と、画面の表示 — 実機 E2E
 *
 * - 欠席連絡の API は閉鎖キー（FEATURE_EXTENDED_SCOPE_ENABLED）で閉じている。閉じた応答を記録してから、
 *   この spec の間だけ開けて確かめ、最後に元へ戻す。
 * - 画面で確かめるのは、ギャラリーの一覧（管理者・一般メンバー・部外者・SYSTEM_ADMIN・未ログイン、URL 直打ち）と、
 *   保護者の欠席連絡の送信・履歴。写真の登録・DL は画面が無いので、ここでは確かめない（-gallery の spec が API で確かめる）。
 *
 * 実行方法は playwright-cmp261227-2202.config.ts を参照。SHOT_DIR を指定すると画面を保存する。
 */
import path from 'node:path'
import { expect, test, type Page } from '@playwright/test'
import { gotoAndHydrate, openAs } from './helpers/n1p1-world'
import {
  RUN, apiAs, buildFamily, buildWorld, cleanup, createAlbum, extendedScopeOpen, must, noticeCount,
  setExtendedScope, sql, today, type Actor, type FamilyWorld, type World,
} from './helpers/cmp-261227-2202-world'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.describe.configure({ mode: 'serial' })
test.setTimeout(600_000)

let w: World
let f: FamilyWorld
let initiallyOpen = false
const STORED_KEY = `gallery/TEAM/1/album-1/photo-stored-${RUN}.jpg`
const titles = { teamAll: '', teamAdmin: '', orgAll: '' }

async function shot(page: Page, name: string): Promise<void> {
  if (process.env.SHOT_DIR) await page.screenshot({ path: path.join(process.env.SHOT_DIR, `${name}.png`), fullPage: true })
}

const notice = (extra: Record<string, unknown> = {}) => ({
  teamId: f.team.numericId, studentUserId: f.student.id, attendanceDate: today(), noticeType: 'ABSENCE', reason: 'SICK', ...extra,
})
const submit = (actor: Actor | null, extra: Record<string, unknown> = {}) => apiAs(actor, 'POST', '/api/v1/me/attendance/notices', notice(extra))

test.beforeAll(async () => {
  w = await buildWorld('s2202')
  f = await buildFamily('s2202')
  initiallyOpen = extendedScopeOpen()
  titles.teamAll = `みんなのアルバム ${RUN}`
  titles.teamAdmin = `管理者だけのアルバム ${RUN}`
  titles.orgAll = `組織のアルバム ${RUN}`
  await createAlbum(w.admin, { teamId: w.team.numericId }, titles.teamAll)
  await createAlbum(w.admin, { teamId: w.team.numericId }, titles.teamAdmin, { visibility: 'ADMIN_ONLY' })
  await createAlbum(w.admin, { organizationId: w.org.numericId }, titles.orgAll)
})

test.afterAll(async () => {
  if (!w) return
  await setExtendedScope(w.sysadmin, initiallyOpen)
  if (!f) return
  const failed = await cleanup(
    [
      { actor: w.admin, path: `/api/v1/teams/${w.team.slug}` },
      { actor: w.outsider, path: `/api/v1/teams/${w.otherTeam.slug}` },
      { actor: w.admin, path: `/api/v1/organizations/${w.org.slug}` },
      { actor: f.teacher, path: `/api/v1/teams/${f.team.slug}` },
    ],
    [f.student, f.guardian, f.teacher, w.member, w.outsider, w.sysadmin, w.admin],
  )
  expect(failed, '後始末に失敗した対象').toEqual([])
})

for (const kind of ['teams', 'organizations'] as const) {
  test(`画面: ${kind} のギャラリー一覧（管理者・一般メンバー・部外者・SYSTEM_ADMIN・未ログイン。URL 直打ち）`, async ({ browser }) => {
    const scope = kind === 'teams' ? w.team : w.org
    const url = `/${kind}/${scope.slug}/gallery`
    const visible = kind === 'teams' ? titles.teamAll : titles.orgAll
    for (const [role, actor] of [['admin', w.admin], ['member', w.member]] as const) {
      const { context, page, apiOrigins } = await openAs(browser, actor, url)
      await expect(page.getByRole('heading', { name: visible })).toBeVisible()
      if (kind === 'teams') await expect(page.getByRole('heading', { name: titles.teamAdmin })).toHaveCount(role === 'admin' ? 1 : 0)
      await expect(page.getByTestId('gallery-load-error')).toHaveCount(0)
      await shot(page, `gallery-${kind}-${role}`)
      expect([...apiOrigins]).toEqual([new URL(process.env.API_BASE_URL!).origin])
      await context.close()
    }
    for (const [role, actor] of [['outsider', w.outsider], ['sysadmin', w.sysadmin]] as const) {
      const { context, page } = await openAs(browser, actor, url)
      await expect(page.getByTestId('scope-not-found')).toBeVisible()
      await expect(page.getByRole('heading', { name: visible })).toHaveCount(0)
      await shot(page, `gallery-${kind}-${role}`)
      await context.close()
    }
    const context = await browser.newContext({ baseURL: process.env.BASE_URL, locale: 'ja-JP' })
    const page = await context.newPage()
    await page.goto(url)
    await expect(page).toHaveURL(/\/login/)
    await expect(page.getByText(visible)).toHaveCount(0)
    await shot(page, `gallery-${kind}-anonymous`)
    await context.close()
  })
}

test('欠席連絡 API（閉鎖中）: 閉じた状態の応答を記録し、何も保存されない', async () => {
  await setExtendedScope(w.sysadmin, false)
  const results = {
    添付なし: await submit(f.guardian),
    添付あり: await submit(f.guardian, { attachedFileKeys: [STORED_KEY] }),
    担任一覧: await apiAs(f.teacher, 'GET', `/api/v1/teams/${f.team.numericId}/attendance/notices?date=${today()}`),
    自分の履歴: await apiAs(f.guardian, 'GET', `/api/v1/me/attendance/notices?from=${today()}&to=${today()}`),
  }
  test.info().annotations.push({
    type: 'closed',
    description: Object.entries(results).map(([k, v]) => `${k}=${v.status} ${v.body?.error?.code ?? ''}`).join(' / '),
  })
  for (const result of Object.values(results)) expect(result.status).toBe(403)
  expect(noticeCount(f.team.numericId)).toBe(0)
})

test('欠席連絡 API: 添付なし（未指定・null・空）は送れる。添付ありは 400 で保存されない。権限の無い人は 403', async () => {
  await setExtendedScope(w.sysadmin, true)
  for (const extra of [{}, { attachedFileKeys: null }, { attachedFileKeys: [] }]) {
    const result = await submit(f.guardian, extra)
    expect(result.status, JSON.stringify(result.body)).toBe(201)
    expect(result.body.data.attachedDownloadUrls).toEqual([])
  }
  expect(noticeCount(f.team.numericId)).toBe(3)
  const attached = await submit(f.guardian, { attachedFileKeys: [STORED_KEY] })
  expect(attached.status, JSON.stringify(attached.body)).toBe(400)
  expect(noticeCount(f.team.numericId)).toBe(3)

  // 認可で断る相手には、添付の有無に関わらず先に認可で断る
  const table: string[] = []
  for (const [role, actor] of [['ケア関係の無い人', w.outsider], ['SYSTEM_ADMIN', w.sysadmin], ['担任', f.teacher]] as const) {
    for (const extra of [{}, { attachedFileKeys: [STORED_KEY] }]) {
      const result = await submit(actor, extra)
      table.push(`${role}=${result.status}`)
      expect(result.status, `${role} ${JSON.stringify(result.body)}`).toBe(403)
    }
  }
  // 児童が在籍していない学級宛て
  for (const extra of [{}, { attachedFileKeys: [STORED_KEY] }]) {
    const result = await submit(f.guardian, { teamId: w.otherTeam.numericId, ...extra })
    table.push(`在籍していない学級=${result.status}`)
    expect(result.status).toBe(403)
  }
  expect((await submit(null)).status).toBe(401)
  expect(noticeCount(f.team.numericId)).toBe(3)
  expect(noticeCount(w.otherTeam.numericId)).toBe(0)
  test.info().annotations.push({ type: 'denied', description: table.join(' ') })
})

test('欠席連絡 API: DB に保存済みのキーがあっても、確認・反映・担任一覧・自分の履歴の添付 URL は空', async () => {
  await setExtendedScope(w.sysadmin, true)
  sql(`UPDATE family_attendance_notices SET attached_file_keys=JSON_ARRAY('${STORED_KEY}') WHERE team_id=${f.team.numericId};`)
  const base = `/api/v1/teams/${f.team.numericId}/attendance/notices`
  const list = await must(f.teacher, 'GET', `${base}?date=${today()}`)
  const id = list.data.records[0].id
  const responses = {
    担任一覧: list,
    確認: await must(f.teacher, 'POST', `${base}/${id}/acknowledge`),
    反映: await must(f.teacher, 'POST', `${base}/${id}/apply`),
    自分の履歴: await must(f.guardian, 'GET', `/api/v1/me/attendance/notices?from=${today()}&to=${today()}`),
    // 送信の応答は新しい行なので保存済みキーを持たない
    送信: (await submit(f.guardian)).body,
  }
  for (const [name, body] of Object.entries(responses)) {
    const text = JSON.stringify(body)
    expect(text, name).toContain('"attachedDownloadUrls":[]')
    expect(text, name).not.toContain(STORED_KEY)
    expect(text, name).not.toContain('X-Amz')
    expect(text, name).not.toMatch(/"attachedDownloadUrls":\["/)
  }
  // 部外者は一覧・確認・反映を断られる
  expect((await apiAs(w.outsider, 'GET', `${base}?date=${today()}`)).status).toBe(403)
  expect((await apiAs(w.outsider, 'POST', `${base}/${id}/acknowledge`)).status).toBe(403)
  expect((await apiAs(w.sysadmin, 'GET', `${base}?date=${today()}`)).status).toBe(403)
})

test('画面: 保護者が欠席連絡を送り、履歴に出る。添付の欄もリンクも無い', async ({ browser }) => {
  await setExtendedScope(w.sysadmin, true)
  // FE のサーバーは閉鎖状態を 5 秒使い回すため、切り替えが届くまで待つ
  await new Promise((resolve) => setTimeout(resolve, 6_000))
  const { context, page } = await openAs(browser, f.guardian, `/my/school-attendance/${f.student.id}`)
  await page.getByTestId('guardian-school-notice-open').click()
  await expect(page.getByTestId('family-notice-form')).toBeVisible()
  await expect(page.locator('input[type="file"]')).toHaveCount(0)
  await shot(page, 'family-form')
  let before = noticeCount(f.team.numericId)
  const sent = page.waitForResponse((r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/me/attendance/notices'))
  await page.getByTestId('family-notice-submit').click()
  expect((await sent).status()).toBe(201)
  await expect(page.getByTestId('family-notice-form')).toHaveCount(0)
  expect(noticeCount(f.team.numericId)).toBe(before + 1)
  await shot(page, 'family-sent')

  const history = page.waitForResponse((r) => r.request().method() === 'GET' && r.url().includes('/api/v1/me/attendance/notices?'))
  await gotoAndHydrate(page, `/me/attendance/notices?teamId=${f.team.numericId}&studentUserId=${f.student.id}`)
  expect((await history).status()).toBe(200)
  await expect(page.getByTestId('family-notices-page-title')).toBeVisible()
  await expect(page.locator(`a[href*="X-Amz"], a[href*="${STORED_KEY}"], img[src*="X-Amz"]`)).toHaveCount(0)
  await shot(page, 'family-history')
  before = noticeCount(f.team.numericId)
  const again = page.waitForResponse((r) => r.request().method() === 'POST' && r.url().endsWith('/api/v1/me/attendance/notices'))
  await page.getByTestId('family-notice-submit').click()
  expect((await again).status()).toBe(201)
  expect(noticeCount(f.team.numericId)).toBe(before + 1)
  await shot(page, 'family-history-sent')
  await context.close()

  // 他人が URL を直打ちしても、児童の連絡画面は開けない
  const other = await openAs(browser, w.outsider, `/my/school-attendance/${f.student.id}`)
  await expect(other.page.getByTestId('guardian-timeline-error')).toBeVisible()
  await expect(other.page.getByTestId('guardian-school-notice-open')).toHaveCount(0)
  await shot(other.page, 'family-outsider')
  await other.context.close()
})
