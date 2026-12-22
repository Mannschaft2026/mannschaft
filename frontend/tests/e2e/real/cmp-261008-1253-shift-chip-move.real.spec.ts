import { mkdirSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { test } from '@playwright/test'
import type { Browser, BrowserContext, Locator, Page, Request } from '@playwright/test'
import { apiAs, expect, gotoAndHydrate, openAs, sql, type Actor } from './helpers/n1p1-world'
import { buildWorld, restoreExtFlag, slotsOf, teardownWorld, versionOf, type World } from './helpers/cmp2610081253-world'

/**
 * 戦役 CMP-261008-1253（PR #5831）「シフト枠の版番号 Long 化＋割当済み chip の枠間ドラッグ移動」の実機E2E。
 *
 * 入口: /teams/{slug}/shifts/{scheduleId}/board（シフトボード）。
 * 対象操作（chip のドラッグ・メンバー一覧からのドラッグ・× で外す）は画面のドラッグ／クリックで行う。
 * API を使うのは、ログイン・前提データの作成・後始末、別端末からの更新の再現（版を進める）、
 * 永続化の裏取り、画面から届かない攻撃（権限の無い者・他テナントの直打ち）の裏取りだけ。
 * 共有開発 DB には書かない（N1P1_MYSQL_DATABASE=mannschaft_e2e1253 の複製 schema、BE 8081 もそこを向く）。
 *
 * 実行（cd frontend。BE 8081・FE 3001）:
 *   N1P1_MYSQL_DATABASE=mannschaft_e2e1253 N1P1_VALKEY_DB=7 \
 *     npx playwright test -c playwright-cmp2610081253.config.ts
 */
const EVID_DIR = process.env.EVID_DIR || path.resolve('..', 'docs', 'evidence', 'CMP-261008-1253', 'jikki-20261215')
const results: Record<string, unknown> = {}

let W: World
const sessions = new Map<string, { context: BrowserContext; page: Page }>()

async function sessionOf(browser: Browser, actor: Actor): Promise<Page> {
  const hit = sessions.get(actor.email)
  if (hit) return hit.page
  const { context, page } = await openAs(browser, actor)
  sessions.set(actor.email, { context, page })
  return page
}

async function shot(page: Page, name: string) {
  await page.screenshot({ path: path.join(EVID_DIR, `${name}.png`), fullPage: false })
}

function boardPath(slug: string, scheduleId: number) {
  return `/teams/${slug}/shifts/${scheduleId}/board`
}

async function openBoard(page: Page, slug: string, scheduleId: number) {
  const slotsP = page.waitForResponse((r) => r.request().method() === 'GET' && new RegExp(`/api/v1/shifts/schedules/${scheduleId}/slots$`).test(new URL(r.url()).pathname), { timeout: 120_000 })
  await gotoAndHydrate(page, boardPath(slug, scheduleId))
  await slotsP
  await expect(page.getByTestId('shift-board-table')).toBeVisible()
  await page.waitForTimeout(800)
}

const cell = (page: Page, slotId: number) => page.getByTestId(`shift-cell-${slotId}`)
const chip = (page: Page, slotId: number, who: Actor): Locator => cell(page, slotId).locator('div.rounded-full', { hasText: who.nickname })

/** 割当系 API（PATCH assignments / POST move）の送信を数える */
function watchAssignmentRequests(page: Page): Request[] {
  const seen: Request[] = []
  page.on('request', (r) => {
    if (/\/api\/v1\/shifts\/slots\/\d+\/assignments(\/move)?$/.test(new URL(r.url()).pathname) && r.method() !== 'GET') seen.push(r)
  })
  return seen
}

function waitMutation(page: Page, re: RegExp, method: string) {
  return page.waitForResponse((r) => r.request().method() === method && re.test(new URL(r.url()).pathname), { timeout: 60_000 })
}

async function toastText(page: Page): Promise<string> {
  const toast = page.locator('.p-toast-message').last()
  await expect(toast).toBeVisible()
  return (await toast.innerText()).replace(/\s+/g, ' ').trim()
}

async function closeToasts(page: Page) {
  for (const btn of await page.locator('.p-toast-message button').all()) {
    if (await btn.isVisible()) await btn.click()
  }
}

test.describe.configure({ mode: 'serial' })

test.describe('CMP-261008-1253 割当済み chip の枠間ドラッグ移動と版番号', () => {
  test.beforeAll(async () => {
    mkdirSync(EVID_DIR, { recursive: true })
    W = await buildWorld()
    results.world = { teamA: W.teamA.slug, teamB: W.teamB.slug, scheduleA: W.scheduleA, scheduleB: W.scheduleB, slots: [W.slot1, W.slot2, W.slot3], slotB: W.slotB }
  })

  test.afterAll(async () => {
    for (const { context } of sessions.values()) await context.close()
    const td = await teardownWorld()
    results.teardown = td
    writeFileSync(path.join(EVID_DIR, 'results.json'), JSON.stringify(results, null, 2))
    expect(td.failures).toEqual([])
    expect(td.teams).toBe(0)
    expect(td.schedules).toBe(0)
  })

  test('AC1 権限あり: 割当済み chip を別の枠へドラッグして移せる（永続化まで）', async ({ browser }) => {
    const page = await sessionOf(browser, W.admin)
    await openBoard(page, W.teamA.slug, W.scheduleA)
    const c = chip(page, W.slot1, W.m2)
    await expect(c).toHaveAttribute('draggable', 'true')
    await shot(page, 'ac1-before')
    const moveP = waitMutation(page, new RegExp(`/api/v1/shifts/slots/${W.slot1}/assignments/move$`), 'POST')
    await c.dragTo(cell(page, W.slot2))
    const res = await moveP
    const body = JSON.parse(res.request().postData() || '{}')
    expect(res.status()).toBe(200)
    await expect(chip(page, W.slot2, W.m2)).toBeVisible()
    await expect(chip(page, W.slot1, W.m2)).toHaveCount(0)
    await shot(page, 'ac1-after')
    await openBoard(page, W.teamA.slug, W.scheduleA)
    await expect(chip(page, W.slot2, W.m2)).toBeVisible()
    await expect(chip(page, W.slot1, W.m2)).toHaveCount(0)
    const persisted = await slotsOf(W.admin, W.scheduleA)
    expect(persisted.find((s) => s.id === W.slot2)?.assignedUserIds).toContain(W.m2.id)
    expect(persisted.find((s) => s.id === W.slot1)?.assignedUserIds).not.toContain(W.m2.id)
    results.ac1 = { status: res.status(), request: body, persistedAfterReload: true }
  })

  test('AC1 同じ枠への drop は通信しない', async ({ browser }) => {
    const page = await sessionOf(browser, W.admin)
    await openBoard(page, W.teamA.slug, W.scheduleA)
    const seen = watchAssignmentRequests(page)
    await chip(page, W.slot2, W.m2).dragTo(cell(page, W.slot2).getByTestId('shift-cell-count'))
    await page.waitForTimeout(2000)
    expect(seen.length).toBe(0)
    await expect(chip(page, W.slot2, W.m2)).toBeVisible()
    results.ac1SameSlot = { assignmentRequests: seen.length }
  })

  test('AC1 処理中はドラッグできない（二重送信しない）', async ({ browser }) => {
    const page = await sessionOf(browser, W.admin)
    await openBoard(page, W.teamA.slug, W.scheduleA)
    const seen = watchAssignmentRequests(page)
    // 実 BE へ届く前に応答を保留するだけ（中身は書き換えない。continue で実 BE へそのまま送る）
    let release: () => void = () => undefined
    const gate = new Promise<void>((resolve) => { release = resolve })
    await page.route('**/api/v1/shifts/slots/*/assignments/move', async (route) => { await gate; await route.continue() })
    const moveP = waitMutation(page, new RegExp(`/api/v1/shifts/slots/${W.slot2}/assignments/move$`), 'POST')
    await chip(page, W.slot2, W.m2).dragTo(cell(page, W.slot1))
    await page.waitForTimeout(500)
    const during = chip(page, W.slot2, W.m2)
    await expect(during).toBeVisible()
    const draggableDuring = await during.getAttribute('draggable')
    expect(draggableDuring).not.toBe('true')
    await expect(cell(page, W.slot1).getByTestId('shift-cell-add')).toBeDisabled()
    await shot(page, 'ac1-busy')
    // 処理中にもう一度ドラッグしても送信は増えない
    await during.dragTo(cell(page, W.slot3))
    await page.waitForTimeout(800)
    const sentDuring = seen.length
    release()
    const res = await moveP
    await page.unroute('**/api/v1/shifts/slots/*/assignments/move')
    expect(res.status()).toBe(200)
    expect(sentDuring).toBe(1)
    await expect(chip(page, W.slot1, W.m2)).toBeVisible()
    await expect(chip(page, W.slot1, W.m2)).toHaveAttribute('draggable', 'true')
    results.ac1Busy = { draggableDuring, sentDuring, status: res.status() }
  })

  test('AC4 古い版の移動は 409 になり、画面が案内して最新へ取り直す（再操作で成功）', async ({ browser }) => {
    const page = await sessionOf(browser, W.admin)
    await openBoard(page, W.teamA.slug, W.scheduleA)
    // 別端末の更新を再現: 画面を開いたまま、API で枠2 に m3 を追加して版を進める
    const bump = await apiAs(W.admin, 'PATCH', `/api/v1/shifts/slots/${W.slot2}/assignments`, { addUserIds: [W.m3.id], slotVersion: await versionOf(W.admin, W.scheduleA, W.slot2) })
    expect(bump.status).toBe(200)
    const moveP = waitMutation(page, new RegExp(`/api/v1/shifts/slots/${W.slot1}/assignments/move$`), 'POST')
    await chip(page, W.slot1, W.m2).dragTo(cell(page, W.slot2))
    const res = await moveP
    const errBody = await res.json()
    expect(res.status()).toBe(409)
    const toast = await toastText(page)
    await expect(chip(page, W.slot2, W.m3)).toBeVisible()
    await expect(chip(page, W.slot1, W.m2)).toBeVisible()
    await shot(page, 'ac4-move-409')
    await closeToasts(page)
    const retryP = waitMutation(page, new RegExp(`/api/v1/shifts/slots/${W.slot1}/assignments/move$`), 'POST')
    await chip(page, W.slot1, W.m2).dragTo(cell(page, W.slot2))
    const retry = await retryP
    expect(retry.status()).toBe(200)
    await expect(chip(page, W.slot2, W.m2)).toBeVisible()
    results.ac4Move = { status: res.status(), code: errBody?.error?.code, toast, retryStatus: retry.status() }
  })

  test('AC4 古い版で × を押すと 409 になり、画面が案内して最新へ取り直す（再操作で成功）', async ({ browser }) => {
    const page = await sessionOf(browser, W.admin)
    await openBoard(page, W.teamA.slug, W.scheduleA)
    const bump = await apiAs(W.admin, 'PATCH', `/api/v1/shifts/slots/${W.slot2}/assignments`, { removeUserIds: [W.m3.id], slotVersion: await versionOf(W.admin, W.scheduleA, W.slot2) })
    expect(bump.status).toBe(200)
    const patchP = waitMutation(page, new RegExp(`/api/v1/shifts/slots/${W.slot2}/assignments$`), 'PATCH')
    await chip(page, W.slot2, W.m2).getByTestId('shift-chip-remove').click()
    const res = await patchP
    const errBody = await res.json()
    expect(res.status()).toBe(409)
    const toast = await toastText(page)
    await expect(chip(page, W.slot2, W.m3)).toHaveCount(0)
    await expect(chip(page, W.slot2, W.m2)).toBeVisible()
    await shot(page, 'ac4-patch-409')
    await closeToasts(page)
    const retryP = waitMutation(page, new RegExp(`/api/v1/shifts/slots/${W.slot2}/assignments$`), 'PATCH')
    await chip(page, W.slot2, W.m2).getByTestId('shift-chip-remove').click()
    const retry = await retryP
    expect(retry.status()).toBe(200)
    await expect(chip(page, W.slot2, W.m2)).toHaveCount(0)
    results.ac4Patch = { status: res.status(), code: errBody?.error?.code, toast, retryStatus: retry.status() }
  })

  test('AC4 補足: 2^31 以上の版でも画面から追加・移動できる', async ({ browser }) => {
    const page = await sessionOf(browser, W.admin)
    const big = 2147483650
    // 複製 schema 上の自作枠だけを直接更新して、版を Integer 上限より上へ置く
    sql(`UPDATE shift_slots SET version=${big} WHERE id=${W.slot3} AND schedule_id=${W.scheduleA};`)
    await openBoard(page, W.teamA.slug, W.scheduleA)
    const poolItem = page.getByTestId('member-pool-aside').locator('[draggable="true"]', { hasText: W.m3.nickname })
    const patchP = waitMutation(page, new RegExp(`/api/v1/shifts/slots/${W.slot3}/assignments$`), 'PATCH')
    await poolItem.dragTo(cell(page, W.slot3))
    const res = await patchP
    const sent = JSON.parse(res.request().postData() || '{}')
    expect(res.status()).toBe(200)
    const resBody = await res.json()
    await expect(chip(page, W.slot3, W.m3)).toBeVisible()
    const moveP = waitMutation(page, new RegExp(`/api/v1/shifts/slots/${W.slot3}/assignments/move$`), 'POST')
    await chip(page, W.slot3, W.m3).dragTo(cell(page, W.slot1))
    const mv = await moveP
    const mvSent = JSON.parse(mv.request().postData() || '{}')
    expect(mv.status()).toBe(200)
    await expect(chip(page, W.slot1, W.m3)).toBeVisible()
    await shot(page, 'ac4-bigversion')
    results.ac4Big = { patchStatus: res.status(), sentSlotVersion: sent.slotVersion, returnedVersion: resBody?.data?.version, moveStatus: mv.status(), moveSent: mvSent }
  })

  test('AC2 権限なし（一般メンバー）: chip をドラッグできず、API 直打ちも拒否', async ({ browser }) => {
    const page = await sessionOf(browser, W.member)
    await openBoard(page, W.teamA.slug, W.scheduleA)
    const seen = watchAssignmentRequests(page)
    const table = page.getByTestId('shift-board-table')
    const draggableCount = await table.locator('[draggable="true"]').count()
    const addButtons = await page.getByTestId('shift-cell-add').count()
    const poolCount = await page.getByTestId('member-pool-aside').count()
    const masked = await page.getByTestId('shift-cell-masked').count()
    const m3Chip = chip(page, W.slot1, W.m3)
    const chipVisible = (await m3Chip.count()) > 0
    if (chipVisible) {
      expect(await m3Chip.getAttribute('draggable')).not.toBe('true')
      await m3Chip.dragTo(cell(page, W.slot2))
      await page.waitForTimeout(1500)
    }
    await shot(page, 'ac2-member-board')
    expect(draggableCount).toBe(0)
    expect(addButtons).toBe(0)
    expect(poolCount).toBe(0)
    expect(seen.length).toBe(0)
    const slots = await slotsOf(W.admin, W.scheduleA)
    const v = (id: number) => slots.find((s) => s.id === id)!.version
    const move = await apiAs(W.member, 'POST', `/api/v1/shifts/slots/${W.slot1}/assignments/move`, { targetSlotId: W.slot2, userId: W.m3.id, sourceSlotVersion: v(W.slot1), targetSlotVersion: v(W.slot2) })
    const patch = await apiAs(W.member, 'PATCH', `/api/v1/shifts/slots/${W.slot2}/assignments`, { addUserIds: [W.member.id], slotVersion: v(W.slot2) })
    expect([403, 404]).toContain(move.status)
    expect([403, 404]).toContain(patch.status)
    const after = await slotsOf(W.admin, W.scheduleA)
    expect(after.map((s) => [s.id, s.version])).toEqual(slots.map((s) => [s.id, s.version]))
    results.ac2 = { draggableCount, addButtons, poolCount, masked, chipVisible, uiRequests: seen.length,
      apiMove: { status: move.status, code: move.body?.error?.code }, apiPatch: { status: patch.status, code: patch.body?.error?.code }, unchanged: true }
  })

  test('AC3 他テナント: 枠 ID・シフト表 ID の URL／API 直打ちを拒否（ステータスとエラーコード）', async ({ browser }) => {
    const page = await sessionOf(browser, W.bAdmin)
    await gotoAndHydrate(page, boardPath(W.teamA.slug, W.scheduleA))
    await page.waitForTimeout(3000)
    await expect(page.getByTestId('shift-board-table')).toHaveCount(0)
    await expect(page.getByText(W.m2.nickname)).toHaveCount(0)
    const urlA = (await page.locator('main, body').first().innerText()).replace(/\s+/g, ' ').slice(0, 200)
    await shot(page, 'ac3-other-tenant-url-teamA')
    await gotoAndHydrate(page, boardPath(W.teamB.slug, W.scheduleA))
    await page.waitForTimeout(3000)
    await expect(page.getByTestId('shift-board-table')).toHaveCount(0)
    await expect(page.getByText(W.m2.nickname)).toHaveCount(0)
    const urlB = (await page.locator('main, body').first().innerText()).replace(/\s+/g, ' ').slice(0, 200)
    await shot(page, 'ac3-other-tenant-url-own-slug')

    const slots = await slotsOf(W.admin, W.scheduleA)
    const v = (id: number) => slots.find((s) => s.id === id)!.version
    const vB = await versionOf(W.bAdmin, W.scheduleB, W.slotB)
    const pick = (r: { status: number; body: { error?: { code?: string; message?: string } } }) => ({ status: r.status, code: r.body?.error?.code, message: r.body?.error?.message })
    const api = {
      getSlots: pick(await apiAs(W.bAdmin, 'GET', `/api/v1/shifts/schedules/${W.scheduleA}/slots`)),
      move: pick(await apiAs(W.bAdmin, 'POST', `/api/v1/shifts/slots/${W.slot1}/assignments/move`, { targetSlotId: W.slot2, userId: W.m3.id, sourceSlotVersion: v(W.slot1), targetSlotVersion: v(W.slot2) })),
      patch: pick(await apiAs(W.bAdmin, 'PATCH', `/api/v1/shifts/slots/${W.slot1}/assignments`, { addUserIds: [W.bAdmin.id], slotVersion: v(W.slot1) })),
      moveNonexistent: pick(await apiAs(W.bAdmin, 'POST', `/api/v1/shifts/slots/999999999/assignments/move`, { targetSlotId: 999999998, userId: W.m3.id, sourceSlotVersion: 0, targetSlotVersion: 0 })),
      patchNonexistent: pick(await apiAs(W.bAdmin, 'PATCH', `/api/v1/shifts/slots/999999999/assignments`, { addUserIds: [W.bAdmin.id], slotVersion: 0 })),
      // 自チームの枠から他テナントの枠へ（チーム A の管理者が、チーム B の枠を移動先に指定）
      moveToOtherTenantSlot: pick(await apiAs(W.admin, 'POST', `/api/v1/shifts/slots/${W.slot1}/assignments/move`, { targetSlotId: W.slotB, userId: W.m3.id, sourceSlotVersion: v(W.slot1), targetSlotVersion: vB })),
    }
    for (const k of ['getSlots', 'move', 'patch'] as const) expect([403, 404]).toContain(api[k].status)
    expect(api.moveToOtherTenantSlot.status).toBeGreaterThanOrEqual(400)
    const after = await slotsOf(W.admin, W.scheduleA)
    expect(after.map((s) => [s.id, s.version, s.assignedUserIds])).toEqual(slots.map((s) => [s.id, s.version, s.assignedUserIds]))
    const afterB = await versionOf(W.bAdmin, W.scheduleB, W.slotB)
    expect(afterB).toBe(vB)
    results.ac3 = { urlTeamA: urlA, urlOwnSlug: urlB, api, unchanged: true }
  })

  test('前提の記録: FEATURE_EXTENDED_SCOPE_ENABLED が既定（OFF）ではシフトボード自体が閉鎖表示になる', async ({ browser }) => {
    restoreExtFlag()
    // 機能フラグはログイン時に読み込まれるため、新しいログインで確かめる
    const { context, page } = await openAs(browser, W.admin)
    await gotoAndHydrate(page, boardPath(W.teamA.slug, W.scheduleA))
    await expect(page.getByText('現在この機能は提供していません')).toBeVisible({ timeout: 60_000 })
    await expect(page.getByTestId('shift-board-table')).toHaveCount(0)
    await shot(page, 'flag-off-board-gated')
    await context.close()
    results.flagOff = { gatedScreen: true }
  })
})
