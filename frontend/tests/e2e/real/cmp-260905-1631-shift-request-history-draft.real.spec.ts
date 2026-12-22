/**
 * 実機E2E: シフト希望提出の各段階がブラウザ履歴に積まれ、離脱して戻っても入力が失われない（CMP-260905-1631）
 *
 * 受け入れ条件（docs/evidence/CMP-260905-1631-plan.md）のうち、実ブラウザでしか確かめられない2点を固定する:
 *   H1 ブラウザの「戻る」で前の段階へ戻れる（確認 → 希望入力 → シフト表選択）。「進む」でも1段ずつ戻る
 *   H2 離脱して戻ってきても入力が失われない
 *      - シフト表選択へ戻って同じシフト表を開き直すと、同じ日の2枠それぞれの希望・メモが復元され、未送信の表示が出る
 *      - ページの外へ出ようとすると確認が出て、取り消せば画面と入力が残る
 *      - 提出後に履歴を戻っても、提出済みの内容が未送信として復活しない（同じ日の2枠が別々に保存されている）
 *
 * API の用途: ログイン・前提データ作成（シフト表・同じ日に2枠）・永続化の読み取り検証・後始末のみ。
 * 対象操作（段階の移動・入力・戻る/進む・提出）はすべて画面とブラウザ操作で行う。
 */
import {
  test as base,
  expect,
  request as playwrightRequest,
  type APIRequestContext,
  type Browser,
  type BrowserContext,
  type Dialog,
  type Page,
} from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

const API_BASE_URL = process.env.API_BASE_URL ?? 'http://localhost:8080'
const BE_API = `${API_BASE_URL}/api/v1`
const PASSWORD = 'TestPass2026!'

const ADMIN_EMAIL = process.env.TEST_ADMIN_EMAIL ?? 'e2e-admin@test.mannschaft.local'
/** 提出者（fc-u-18 の MEMBER） */
const MEMBER_EMAIL = process.env.TEST_USER_EMAIL ?? 'e2e-user@test.mannschaft.local'

const TEAM_SLUG = 'fc-u-18'
const RUN_TAG = `R${Date.now().toString(36)}`
const TITLE_PREFIX = '履歴下書き1631_'
const TITLE = `${TITLE_PREFIX}${RUN_TAG}`
const POSITION_NAME = `${TITLE_PREFIX}${RUN_TAG}`
const NOTE = `午後は17時まで_${RUN_TAG}`

type Pref = 'PREFERRED' | 'AVAILABLE' | 'WEAK_REST' | 'STRONG_REST' | 'ABSOLUTE_REST'
const LABEL: Record<Pref, string> = {
  PREFERRED: '出勤希望',
  AVAILABLE: '指定なし',
  WEAK_REST: '出れなくはない',
  STRONG_REST: 'できれば休み',
  ABSOLUTE_REST: '絶対休み',
}

function authHeaders(token: string): Record<string, string> {
  return { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` }
}

// ログインは email+IP で 1 分 10 回までのレート制限があり、他の実機E2Eとも共有されるため、
// トークンは email ごとに 1 回だけ取得して使い回し、429 のときは待って再試行する。
const tokenCache = new Map<string, string>()
async function login(ctx: APIRequestContext, email: string): Promise<string> {
  const cached = tokenCache.get(email)
  if (cached) return cached
  for (let attempt = 0; attempt < 8; attempt++) {
    const res = await ctx.post(`${BE_API}/auth/login`, {
      headers: { 'Content-Type': 'application/json' },
      data: { email, password: PASSWORD },
    })
    if (res.status() === 429) {
      await new Promise((r) => setTimeout(r, 15_000))
      continue
    }
    if (!res.ok()) throw new Error(`ログイン失敗(${email}): ${res.status()} ${await res.text()}`)
    const token = (await res.json()).data.accessToken as string
    tokenCache.set(email, token)
    return token
  }
  throw new Error(`ログインがレート制限で通らない(${email})`)
}

function todayIsoJst(): string {
  return new Date(Date.now() + 9 * 60 * 60 * 1000).toISOString().slice(0, 10)
}
function addDaysIso(baseIso: string, days: number): string {
  const [y, m, d] = baseIso.split('-').map(Number)
  const dt = new Date(Date.UTC(y!, m! - 1, d!))
  dt.setUTCDate(dt.getUTCDate() + days)
  return dt.toISOString().slice(0, 10)
}

interface MyRequest {
  id: number
  scheduleId: number
  slotId: number | null
  preference: Pref
  note: string | null
}

let apiCtx: APIRequestContext
let adminToken: string
let memberCtx: APIRequestContext
let memberToken: string
let teamName: string
let teamNumericId: number
let positionId: number
let scheduleId: number
/** [0] と [1] は同じ日の午前・午後、[2] は翌日 */
const slotIds: number[] = []

base.use({ storageState: { cookies: [], origins: [] } })
const test = base
test.describe.configure({ mode: 'serial' })
test.setTimeout(240_000)

const sessionCache = new Map<string, Awaited<ReturnType<BrowserContext['storageState']>>>()
async function openAs(browser: Browser, email: string): Promise<Page> {
  const saved = sessionCache.get(email)
  const context = await browser.newContext({
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    ...(saved ? { storageState: saved } : {}),
  })
  const page = await context.newPage()
  if (!saved) {
    for (let attempt = 0; attempt < 8; attempt++) {
      try {
        await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: API_BASE_URL })
        break
      } catch (e) {
        if (attempt === 7 || !String(e).includes('429')) throw e
        await new Promise((r) => setTimeout(r, 15_000))
      }
    }
    sessionCache.set(email, await context.storageState())
  }
  return page
}

async function myRequestsOfSchedule(): Promise<MyRequest[]> {
  const res = await memberCtx.get(`${BE_API}/shifts/my/requests`, { headers: authHeaders(memberToken) })
  expect(res.status()).toBe(200)
  return ((await res.json()).data as MyRequest[]).filter((r) => r.scheduleId === scheduleId)
}

test.beforeAll(async () => {
  apiCtx = await playwrightRequest.newContext()
  adminToken = await login(apiCtx, ADMIN_EMAIL)
  memberCtx = await playwrightRequest.newContext()
  memberToken = await login(memberCtx, MEMBER_EMAIL)

  const teamRes = await apiCtx.get(`${BE_API}/teams/${TEAM_SLUG}`, { headers: authHeaders(adminToken) })
  expect(teamRes.status(), 'チーム取得').toBe(200)
  const team = (await teamRes.json()).data as { numericId: number, basicInfo?: { name?: string }, name?: string }
  teamNumericId = team.numericId
  teamName = team.basicInfo?.name ?? team.name!

  const perm = await memberCtx.get(`${BE_API}/teams/${TEAM_SLUG}/me/permissions`, { headers: authHeaders(memberToken) })
  expect(perm.status(), '提出者の権限取得').toBe(200)
  expect(((await perm.json()).data as { roleName: string }).roleName, '提出者の実効ロール').toBe('MEMBER')

  // 前回中断の残骸（本 spec の接頭辞のみ）を掃除
  const listRes = await apiCtx.get(`${BE_API}/shifts/schedules?teamId=${teamNumericId}`, { headers: authHeaders(adminToken) })
  for (const s of ((await listRes.json()).data ?? []) as Array<{ id: number, content: { title: string } }>) {
    if (s.content?.title?.startsWith(TITLE_PREFIX)) {
      await apiCtx.delete(`${BE_API}/shifts/schedules/${s.id}`, { headers: authHeaders(adminToken) })
    }
  }

  const posRes = await apiCtx.post(`${BE_API}/shifts/positions?teamId=${teamNumericId}`, {
    headers: authHeaders(adminToken),
    data: { name: POSITION_NAME, displayOrder: 1 },
  })
  expect(posRes.status(), `ポジション作成: ${await posRes.text()}`).toBeLessThan(300)
  positionId = ((await posRes.json()).data as { id: number }).id

  const day1 = addDaysIso(todayIsoJst(), 3)
  const day2 = addDaysIso(day1, 1)
  const schRes = await apiCtx.post(`${BE_API}/shifts/schedules?teamId=${teamNumericId}`, {
    headers: authHeaders(adminToken),
    data: { title: TITLE, startDate: day1, endDate: day2 },
  })
  expect(schRes.status(), `シフト表作成: ${await schRes.text()}`).toBeLessThan(300)
  scheduleId = ((await schRes.json()).data as { id: number }).id

  for (const [date, start, end] of [
    [day1, '09:00:00', '12:00:00'],
    [day1, '13:00:00', '17:00:00'],
    [day2, '09:00:00', '12:00:00'],
  ] as const) {
    const r = await apiCtx.post(`${BE_API}/shifts/schedules/${scheduleId}/slots`, {
      headers: authHeaders(adminToken),
      data: { slotDate: date, startTime: start, endTime: end, positionId, requiredCount: 1, note: null },
    })
    expect(r.status(), `枠作成: ${await r.text()}`).toBeLessThan(300)
    slotIds.push(((await r.json()).data as { id: number }).id)
  }
  const tr = await apiCtx.post(`${BE_API}/shifts/schedules/${scheduleId}/transition?status=COLLECTING`, {
    headers: authHeaders(adminToken),
  })
  expect(tr.status(), `COLLECTING 遷移: ${await tr.text()}`).toBeLessThan(300)
  console.log(`[FIXTURE] team=${teamNumericId} schedule=${scheduleId} slots=${slotIds}`)
})

test.afterAll(async () => {
  if (scheduleId) {
    try {
      for (const r of await myRequestsOfSchedule()) {
        await memberCtx.delete(`${BE_API}/shifts/requests/${r.id}`, { headers: authHeaders(memberToken) })
      }
    } catch (e) {
      console.log(`[CLEANUP] 希望の個別削除に失敗（シフト表削除で連なる）: ${String(e)}`)
    }
    const d = await apiCtx.delete(`${BE_API}/shifts/schedules/${scheduleId}`, { headers: authHeaders(adminToken) })
    console.log(`[CLEANUP] DELETE schedule ${scheduleId} -> ${d.status()}`)
  }
  if (positionId) {
    const d = await apiCtx.delete(`${BE_API}/shifts/positions/${positionId}`, { headers: authHeaders(adminToken) })
    console.log(`[CLEANUP] DELETE position ${positionId} -> ${d.status()}`)
  }
  await memberCtx?.dispose()
  await apiCtx?.dispose()
})

const stepOf = (page: Page) => page.getByTestId('shift-request-step')
async function expectStep(page: Page, step: string) {
  await expect(stepOf(page)).toHaveAttribute('data-step', step, { timeout: 30_000 })
}

/** 単一チームの自動選択と手動選択のどちらでもシフト表選択を待つ。 */
async function reachScheduleSelect(page: Page): Promise<void> {
  await expect(async () => {
    const step = await stepOf(page).getAttribute('data-step', { timeout: 1_000 })
    // 読み取り直後に自動選択されても、短い期限で再試行して次の段階を確認する。
    if (step === 'team-select') await page.getByText(teamName, { exact: true }).first().click({ timeout: 1_000 })
    await expect(stepOf(page)).toHaveAttribute('data-step', 'schedule-select', { timeout: 5_000 })
  }).toPass({ timeout: 90_000 })
}

/** /my/shifts のリンクから /my/shift-request を開き、シフト表選択まで画面で進む（所属が1チームなら自動選択される） */
async function openScheduleSelect(page: Page): Promise<void> {
  await page.goto('/my/shifts')
  await waitForHydration(page)
  await page.locator('a[href="/my/shift-request"]').first().click()
  await expect(page).toHaveURL(/\/my\/shift-request/, { timeout: 30_000 })
  await reachScheduleSelect(page)
  await expect(page.getByText(TITLE).first()).toBeVisible({ timeout: 30_000 })
}

async function openSchedule(page: Page): Promise<void> {
  await page.getByText(TITLE).first().click()
  await expectStep(page, 'slot-fill')
  await expect(page.getByRole('radiogroup')).toHaveCount(3, { timeout: 30_000 })
}

function radio(page: Page, slotIndex: number, pref: Pref) {
  return page.getByRole('radiogroup').nth(slotIndex).getByRole('radio', { name: LABEL[pref] })
}
async function expectChecked(page: Page, slotIndex: number, pref: Pref) {
  await expect(radio(page, slotIndex, pref), `枠${slotIndex + 1} は ${LABEL[pref]}`).toHaveAttribute('aria-checked', 'true')
}

test('H1 ブラウザの戻る・進むで段階を1段ずつ移動できる', async ({ browser }) => {
  const page = await openAs(browser, MEMBER_EMAIL)
  await openScheduleSelect(page)
  await openSchedule(page)
  await page.getByTestId('shift-request-to-preview').click()
  await expectStep(page, 'preview')
  await expect(page).toHaveURL(/step=preview/)

  await page.goBack()
  await expectStep(page, 'slot-fill')
  await expect(page.getByRole('radiogroup')).toHaveCount(3)
  await page.goBack()
  await expectStep(page, 'schedule-select')
  await expect(page.getByText(TITLE).first()).toBeVisible()

  await page.goForward()
  await expectStep(page, 'slot-fill')
  await page.goForward()
  await expectStep(page, 'preview')

  // 画面上部の戻る（1つだけ）も同じ履歴をたどる
  const backButtons = page.locator('button:has(.pi-arrow-left)')
  await expect(backButtons).toHaveCount(1)
  await backButtons.first().click()
  await expectStep(page, 'slot-fill')
  await page.screenshot({ path: 'test-results/1631-history.png', fullPage: true })
  await page.context().close()
})

test('H2 離脱して戻ってきても入力が失われない（同じ日の2枠それぞれ）。提出後に戻っても未送信は復活しない', async ({ browser }) => {
  const page = await openAs(browser, MEMBER_EMAIL)
  await openScheduleSelect(page)
  await openSchedule(page)
  await expect(page.getByTestId('shift-request-unsaved-notice')).toHaveCount(0)

  // 同じ日の午前・午後に別々の希望、午後にはメモも書く
  await radio(page, 0, 'PREFERRED').click()
  await radio(page, 1, 'ABSOLUTE_REST').click()
  await page.getByTestId('shift-request-note-toggle').nth(1).click()
  await page.getByPlaceholder('希望メモ').fill(NOTE)
  await expect(page.getByTestId('shift-request-unsaved-notice')).toBeVisible()

  // シフト表選択へ戻る（離脱）→ 未送信の印が出る → 同じシフト表を開き直すと入力が戻る
  await page.goBack()
  await expectStep(page, 'schedule-select')
  await expect(page.getByTestId('shift-request-unsaved-badge').first()).toBeVisible()
  await openSchedule(page)
  await expectChecked(page, 0, 'PREFERRED')
  await expectChecked(page, 1, 'ABSOLUTE_REST')
  await expectChecked(page, 2, 'STRONG_REST')
  await expect(page.getByPlaceholder('希望メモ')).toHaveValue(NOTE)
  await expect(page.getByTestId('shift-request-unsaved-notice')).toBeVisible()

  // ページの外（/my/shifts）へ戻ろうとすると確認が出る。取り消せば画面と入力が残る
  await page.goBack()
  await expectStep(page, 'schedule-select')
  const dialogs: string[] = []
  const onDialog = async (dialog: Dialog) => {
    dialogs.push(dialog.message())
    await dialog.dismiss()
  }
  page.on('dialog', onDialog)
  // 所属が複数チームならチーム選択の段階が1つ前にある。ページの外へ出る手前まで戻り続ける
  for (let i = 0; i < 3 && dialogs.length === 0; i++) {
    // 確認を取り消すと遷移自体が取り消されるため、page.goBack() の待ち合わせではなく履歴操作だけを送る
    await page.evaluate(() => window.history.back())
    await page.waitForTimeout(1_000)
  }
  page.off('dialog', onDialog)
  expect(dialogs, '離脱の確認が1回出る').toHaveLength(1)
  await expect(page).toHaveURL(/\/my\/shift-request/)
  await reachScheduleSelect(page)
  await openSchedule(page)
  await expectChecked(page, 0, 'PREFERRED')
  await expectChecked(page, 1, 'ABSOLUTE_REST')
  await expect(page.getByPlaceholder('希望メモ')).toHaveValue(NOTE)

  // 提出（確認 → 送信）
  await page.getByTestId('shift-request-to-preview').click()
  await expectStep(page, 'preview')
  await page.getByTestId('shift-request-submit').click()
  await page.getByTestId('shift-request-confirm-submit').click()
  await expect(page.getByText('希望を提出しました').first()).toBeVisible({ timeout: 15_000 })

  // 同じ日の2枠が別々に保存されている
  const rows = await myRequestsOfSchedule()
  const bySlot = new Map(rows.map((r) => [r.slotId, r]))
  expect(bySlot.get(slotIds[0]!)).toMatchObject({ preference: 'PREFERRED' })
  expect(bySlot.get(slotIds[1]!)).toMatchObject({ preference: 'ABSOLUTE_REST', note: NOTE })
  expect(bySlot.get(slotIds[2]!)).toMatchObject({ preference: 'STRONG_REST' })

  // 履歴を戻ると提出済みの内容が初期値として出て、未送信にはならない
  await page.goBack()
  await expectStep(page, 'slot-fill')
  await expect(page.getByRole('radiogroup')).toHaveCount(3, { timeout: 30_000 })
  await expectChecked(page, 0, 'PREFERRED')
  await expectChecked(page, 1, 'ABSOLUTE_REST')
  await expect(page.getByTestId('shift-request-unsaved-notice')).toHaveCount(0)
  await page.screenshot({ path: 'test-results/1631-after-submit.png', fullPage: true })
  await page.context().close()
})
