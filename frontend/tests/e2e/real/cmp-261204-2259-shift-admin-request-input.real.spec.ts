import { mkdirSync, rmSync } from 'node:fs'
import path from 'node:path'
import type { Browser, BrowserContext, Page } from '@playwright/test'
import { test } from '@playwright/test'
import {
  FE, RUN, apiAs, createActor, createTeam, joinAsMember, must, openAs, sql, expect, readAssets,
  type Actor, type Scope,
} from './helpers/n1p1-world'

/**
 * 戦役 CMP-261204-2259「シフト管理者がメンバーのシフト希望を直接入力・変更できない」の実機E2E（未実行。足軽は書くだけ）。
 *
 * 入口: /shift/{scheduleId}/requests（pages/shift/[id]/requests.vue。詳細の「希望一覧」タブ）。
 * 対象操作（入力・変更・削除）は必ず画面のセル→「メンバーの希望を入力／変更」ダイアログで行う。
 * API を使うのはログイン・前提データ（利用者・チーム・所属・シフト表・枠・本人の希望）の作成・後始末、
 * 監査ログ・通知の裏取り（SQL 読み取り）と、画面から到達できない攻撃（権限なし・他チームの POST admin-input）の確認だけ。
 *
 * AC-1  権限あり（チーム ADMIN）: URL 直打ちで希望一覧が開き、同じ日の2枠が別々の列で出る。未提出のメンバーも行に出る
 * AC-2  未入力セル→ダイアログで保存すると「管理者入力」の印が付き、再読込み後も残る（POST admin-input）
 * AC-3  本人が出した希望を管理者が変更すると「管理者入力」になる（PATCH）。削除は確認のうえで消える（DELETE）
 * AC-4  監査ログ（SHIFT_REQUEST_ADMIN_CREATED / UPDATED / DELETED）が操作者・対象者付きで 1 件ずつ残る
 * AC-5  対象メンバーに通知（SHIFT_REQUEST_ADMIN_INPUT、遷移先 /my/shifts）が届く。本人の /my/shifts に「管理者入力」が出る
 * AC-6  受付中・調整中以外（下書き）のシフト表では、セルを押せず入力できない旨が出る
 * ROLE  権限なし（同チーム MEMBER）: URL 直打ちで希望一覧に入れず詳細へ戻る。POST admin-input は拒否
 *       他テナント（別チームの ADMIN）: POST admin-input は 404（存在を明かさない）。URL 直打ちでも題名・メンバーが出ない
 *
 * 実行（cd frontend）:
 *   BASE_URL=http://localhost:3001 API_BASE_URL=http://localhost:8081 \
 *     npx playwright test -c playwright.cloud.local.config.ts tests/e2e/real/cmp-261204-2259-shift-admin-request-input.real.spec.ts
 * 前提: FEATURE_SHIFT_ENABLED が ON（OFF だと通知は落とされる。AC-5 の通知の裏取りが落ちる）。
 * 後始末: 作成したシフト表と記録したチームを afterAll で API の DELETE で消し、残件 0 を SQL（読み取りのみ）で確かめる。
 */
const EVID_DIR = path.resolve('..', 'docs', 'evidence', 'CMP-261204-2259')
const LEDGER = path.resolve('tests', 'e2e', '.auth', 'cmp261204-2259-assets.json')
const TAG = `R${RUN}`
const SLOT_DATE = '2027-02-10'

interface World {
  admin: Actor
  member: Actor     // 自分で希望を出したメンバー（管理者が変更・削除する）
  member2: Actor    // 未提出のメンバー（管理者が新規入力する）
  plain: Actor      // 権限なしの MEMBER
  bAdmin: Actor     // 他チーム（別テナント）の ADMIN
  teamA: Scope
  teamB: Scope
  schedule: number      // 受付中
  draftSchedule: number // 下書き
  slotAm: number
  slotPm: number
}
let W: World
const sessions = new Map<string, { context: BrowserContext; page: Page }>()
const createdSchedules: Array<{ id: number; owner: Actor }> = []

async function sessionOf(browser: Browser, actor: Actor) {
  const hit = sessions.get(actor.email)
  if (hit) return hit.page
  const { context, page } = await openAs(browser, actor)
  sessions.set(actor.email, { context, page })
  return page
}

const requestsUrl = (scheduleId: number) => `/shift/${scheduleId}/requests`
const cell = (page: Page, userId: number, slotId: number) =>
  page.getByTestId(`shift-requests-cell-${userId}-slot:${slotId}`)
const badge = (page: Page, userId: number, slotId: number) =>
  page.getByTestId(`shift-requests-admin-badge-${userId}-slot:${slotId}`)

async function openRequests(page: Page, scheduleId: number) {
  await page.goto(`${FE}${requestsUrl(scheduleId)}`, { waitUntil: 'commit' })
}

function auditCount(type: string, actorId: number, targetId: number): number {
  return Number(sql(`SELECT COUNT(*) FROM audit_logs WHERE event_type='${type}' AND user_id=${actorId} AND target_user_id=${targetId};`))
}

function notificationCount(userId: number): number {
  return Number(sql(`SELECT COUNT(*) FROM notifications WHERE user_id=${userId} AND notification_type='SHIFT_REQUEST_ADMIN_INPUT' AND action_url='/my/shifts';`))
}

function requestRow(userId: number, slotId: number): { preference: string; inputSource: string } | null {
  const raw = sql(`SELECT preference, input_source FROM shift_requests WHERE schedule_id=${W.schedule} AND user_id=${userId} AND slot_id=${slotId} AND deleted_at IS NULL;`)
  if (!raw.trim()) return null
  const [preference, inputSource] = raw.trim().split('\t')
  return { preference: preference!, inputSource: inputSource! }
}

/** セル→ダイアログで希望を選んで保存する。保存 API の応答を返す。 */
async function saveViaDialog(page: Page, userId: number, slotId: number, preferenceLabel: RegExp, method: 'POST' | 'PATCH') {
  await cell(page, userId, slotId).getByRole('button').click()
  const dialog = page.getByRole('dialog')
  await expect(dialog).toBeVisible()
  await dialog.getByRole('radio', { name: preferenceLabel }).click()
  const resP = page.waitForResponse((r) => r.request().method() === method
    && /\/api\/v1\/shifts\/requests(\/admin-input|\/\d+)$/.test(new URL(r.url()).pathname))
  await dialog.getByTestId('shift-admin-request-save').click()
  const res = await resP
  await expect(dialog).toBeHidden()
  return res
}

test.describe.configure({ mode: 'serial' })

test.beforeAll(async () => {
  test.setTimeout(600_000)
  mkdirSync(EVID_DIR, { recursive: true })
  const admin = await createActor('c2259adm')
  const member = await createActor('c2259mem')
  const member2 = await createActor('c2259mm2')
  const plain = await createActor('c2259pln')
  const bAdmin = await createActor('c2259badm')
  const teamA = await createTeam(admin, `2259チームA${TAG}`, 'PUBLIC', LEDGER)
  const teamB = await createTeam(bAdmin, `2259チームB${TAG}`, 'PUBLIC', LEDGER)
  await joinAsMember('teams', admin, teamA.slug, member)
  await joinAsMember('teams', admin, teamA.slug, member2)
  await joinAsMember('teams', admin, teamA.slug, plain)

  const sch = await must(admin, 'POST', `/api/v1/shifts/schedules?teamId=${teamA.numericId}`, { title: `2259シフト${TAG}`, startDate: '2027-02-08', endDate: '2027-02-14' })
  const draft = await must(admin, 'POST', `/api/v1/shifts/schedules?teamId=${teamA.numericId}`, { title: `2259下書き${TAG}`, startDate: '2027-02-08', endDate: '2027-02-14' })
  createdSchedules.push({ id: sch.data.id, owner: admin }, { id: draft.data.id, owner: admin })
  // 同じ日に午前・午後の2枠（日付で潰すと片方しか見えない形）
  const slotOf = async (scheduleId: number, startTime: string, endTime: string) =>
    (await must(admin, 'POST', `/api/v1/shifts/schedules/${scheduleId}/slots`, {
      slotDate: SLOT_DATE, startTime, endTime, requiredCount: 2, note: null,
    })).data.id as number
  const slotAm = await slotOf(sch.data.id, '09:00:00', '12:00:00')
  const slotPm = await slotOf(sch.data.id, '13:00:00', '17:00:00')
  await slotOf(draft.data.id, '09:00:00', '12:00:00')
  await must(admin, 'POST', `/api/v1/shifts/schedules/${sch.data.id}/transition?status=COLLECTING`)
  // 本人が午前枠に希望を出しておく（AC-3 で管理者が変更・削除する）
  await must(member, 'POST', '/api/v1/shifts/requests', {
    scheduleId: sch.data.id, slotId: slotAm, slotDate: SLOT_DATE, preference: 'PREFERRED',
  })
  W = {
    admin, member, member2, plain, bAdmin, teamA, teamB,
    schedule: sch.data.id, draftSchedule: draft.data.id, slotAm, slotPm,
  }
})

test.afterAll(async () => {
  test.setTimeout(300_000)
  for (const { context } of sessions.values()) {
    try {
      await context.close()
    } catch (error) {
      console.log(`[cmp-261204-2259] context close 失敗: ${String(error)}`)
    }
  }
  const failures: string[] = []
  for (const s of [...createdSchedules].reverse()) {
    const r = await apiAs(s.owner, 'DELETE', `/api/v1/shifts/schedules/${s.id}`)
    if (![200, 204, 404].includes(r.status)) failures.push(`schedule ${s.id} -> ${r.status}`)
  }
  for (const record of [...readAssets(LEDGER)].reverse()) {
    const r = await apiAs(record.owner, 'DELETE', record.path)
    if (![200, 204, 404].includes(r.status)) failures.push(`${record.label} -> ${r.status}`)
  }
  rmSync(LEDGER, { force: true })
  const teams = Number(sql(`SELECT COUNT(*) FROM teams WHERE deleted_at IS NULL AND name LIKE '%${TAG}%';`))
  const schedules = Number(sql(`SELECT COUNT(*) FROM shift_schedules WHERE deleted_at IS NULL AND title LIKE '%${TAG}%';`))
  console.log(`[cmp-261204-2259] 後始末 残件: チーム=${teams} シフト表=${schedules} 失敗=${failures.length}`)
  expect(failures, `削除失敗: ${failures.join(' / ')}`).toEqual([])
  expect(teams, '残ったチーム').toBe(0)
  expect(schedules, '残ったシフト表').toBe(0)
})

test('AC-1 権限あり: URL 直打ちで希望一覧が開き、同じ日の2枠が別々の列・未提出メンバーも行に出る', async ({ browser }) => {
  test.setTimeout(300_000)
  const page = await sessionOf(browser, W.admin)
  await openRequests(page, W.schedule)
  await expect(page.getByTestId(`shift-requests-col-slot:${W.slotAm}`)).toBeVisible({ timeout: 60_000 })
  await expect(page.getByTestId(`shift-requests-col-slot:${W.slotPm}`)).toBeVisible()
  await expect(cell(page, W.member2.id, W.slotPm)).toBeVisible()
  await expect(page.getByTestId('shift-requests-edit-hint')).toBeVisible()
  await page.screenshot({ path: path.join(EVID_DIR, 'ac1-admin-matrix.png'), fullPage: true })
})

test('AC-2/4/5 未提出メンバーの午後枠を画面から入力すると「管理者入力」が付き、監査ログ・通知が残る', async ({ browser }) => {
  test.setTimeout(300_000)
  const page = await sessionOf(browser, W.admin)
  await openRequests(page, W.schedule)
  await expect(cell(page, W.member2.id, W.slotPm)).toBeVisible({ timeout: 60_000 })
  const res = await saveViaDialog(page, W.member2.id, W.slotPm, /絶対休み/, 'POST')
  expect(res.status()).toBe(201)
  await expect(badge(page, W.member2.id, W.slotPm)).toBeVisible()
  // 午前枠は入力していない（枠ごとに扱われている）
  await expect(badge(page, W.member2.id, W.slotAm)).toHaveCount(0)
  await page.reload()
  await expect(badge(page, W.member2.id, W.slotPm)).toBeVisible({ timeout: 60_000 })
  expect(requestRow(W.member2.id, W.slotPm)).toEqual({ preference: 'ABSOLUTE_REST', inputSource: 'ADMIN' })
  expect(requestRow(W.member2.id, W.slotAm)).toBeNull()
  expect(auditCount('SHIFT_REQUEST_ADMIN_CREATED', W.admin.id, W.member2.id)).toBe(1)
  await expect.poll(() => notificationCount(W.member2.id), { timeout: 30_000 }).toBe(1)

  // 本人の画面に「管理者入力」が出る
  const mine = await sessionOf(browser, W.member2)
  await mine.goto(`${FE}/my/shifts`, { waitUntil: 'commit' })
  await expect(mine.getByText('管理者入力').first()).toBeVisible({ timeout: 60_000 })
  await mine.screenshot({ path: path.join(EVID_DIR, 'ac5-member-my-shifts.png'), fullPage: true })
})

test('AC-3/4 本人の希望を管理者が変更すると「管理者入力」になり、削除は確認のうえで消える', async ({ browser }) => {
  test.setTimeout(300_000)
  const page = await sessionOf(browser, W.admin)
  await openRequests(page, W.schedule)
  await expect(cell(page, W.member.id, W.slotAm)).toBeVisible({ timeout: 60_000 })
  await expect(badge(page, W.member.id, W.slotAm)).toHaveCount(0)
  const res = await saveViaDialog(page, W.member.id, W.slotAm, /できれば休み/, 'PATCH')
  expect(res.status()).toBe(200)
  await expect(badge(page, W.member.id, W.slotAm)).toBeVisible()
  expect(requestRow(W.member.id, W.slotAm)).toEqual({ preference: 'STRONG_REST', inputSource: 'ADMIN' })
  expect(auditCount('SHIFT_REQUEST_ADMIN_UPDATED', W.admin.id, W.member.id)).toBe(1)

  await cell(page, W.member.id, W.slotAm).getByRole('button').click()
  const dialog = page.getByRole('dialog').filter({ has: page.getByTestId('shift-admin-request-delete') })
  await dialog.getByTestId('shift-admin-request-delete').click()
  const delP = page.waitForResponse((r) => r.request().method() === 'DELETE'
    && /\/api\/v1\/shifts\/requests\/\d+$/.test(new URL(r.url()).pathname))
  await page.getByRole('alertdialog').getByRole('button', { name: '削除' }).click()
  expect((await delP).status()).toBe(204)
  await expect(badge(page, W.member.id, W.slotAm)).toHaveCount(0)
  expect(requestRow(W.member.id, W.slotAm)).toBeNull()
  expect(auditCount('SHIFT_REQUEST_ADMIN_DELETED', W.admin.id, W.member.id)).toBe(1)
  await expect.poll(() => notificationCount(W.member.id), { timeout: 30_000 }).toBe(2)
})

test('AC-6 下書きのシフト表ではセルを押せず、入力できない旨が出る', async ({ browser }) => {
  test.setTimeout(300_000)
  const page = await sessionOf(browser, W.admin)
  await openRequests(page, W.draftSchedule)
  await expect(page.getByTestId('shift-requests-edit-unavailable')).toBeVisible({ timeout: 60_000 })
  await expect(page.locator('[data-testid^="shift-requests-cell-"] button')).toHaveCount(0)
  // 画面から到達できない直接 POST も状態ガードで拒否される
  const slots = await must(W.admin, 'GET', `/api/v1/shifts/schedules/${W.draftSchedule}/slots`)
  const draftSlot = (slots.data as Array<{ id: number }>)[0]!.id
  const r = await apiAs(W.admin, 'POST', '/api/v1/shifts/requests/admin-input', {
    scheduleId: W.draftSchedule, userId: W.member2.id, slotId: draftSlot, slotDate: SLOT_DATE, preference: 'AVAILABLE',
  })
  expect(r.status).toBe(409)
})

test('ROLE 権限なし（同チーム MEMBER）: URL 直打ちで希望一覧に入れず、admin-input は拒否される', async ({ browser }) => {
  test.setTimeout(300_000)
  const page = await sessionOf(browser, W.plain)
  await openRequests(page, W.schedule)
  await expect(page).toHaveURL(new RegExp(`/shift/${W.schedule}$`), { timeout: 60_000 })
  await expect(page.locator('[data-testid^="shift-requests-cell-"]')).toHaveCount(0)
  const r = await apiAs(W.plain, 'POST', '/api/v1/shifts/requests/admin-input', {
    scheduleId: W.schedule, userId: W.member2.id, slotId: W.slotAm, slotDate: SLOT_DATE, preference: 'AVAILABLE',
  })
  expect([403, 404]).toContain(r.status)
  expect(requestRow(W.member2.id, W.slotAm)).toBeNull()
})

test('ROLE 他テナント（別チーム ADMIN）: admin-input は 404、URL 直打ちでも題名・メンバーが出ない', async ({ browser }) => {
  test.setTimeout(300_000)
  const r = await apiAs(W.bAdmin, 'POST', '/api/v1/shifts/requests/admin-input', {
    scheduleId: W.schedule, userId: W.member2.id, slotId: W.slotAm, slotDate: SLOT_DATE, preference: 'AVAILABLE',
  })
  expect(r.status).toBe(404)
  expect(requestRow(W.member2.id, W.slotAm)).toBeNull()
  const page = await sessionOf(browser, W.bAdmin)
  await openRequests(page, W.schedule)
  await page.waitForTimeout(3_000)
  await expect(page.getByText(`2259シフト${TAG}`)).toHaveCount(0)
  await expect(page.locator('[data-testid^="shift-requests-cell-"]')).toHaveCount(0)
})
