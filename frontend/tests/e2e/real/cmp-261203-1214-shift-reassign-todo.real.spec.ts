import { mkdirSync } from 'node:fs'
import path from 'node:path'
import { test } from '@playwright/test'
import type { Browser, BrowserContext, Locator, Page } from '@playwright/test'
import {
  apiAs, expect, gotoAndHydrate, openAs, responseOf, sql, type Actor,
} from './helpers/n1p1-world'
import { buildWorld, notificationCount, teardownWorld, todoOf, type World } from './helpers/cmp261203-1214-world'

/**
 * 公開済みシフト表の再割当で、個人 ToDo がその場で作られ・取り消され・開き直り、本人へ通知が届くことの実機E2E
 * （モックなし・実 BE・実 FE・実ブラウザ）。
 *
 * 対象（main にマージ済み）: ShiftAssignmentAddedEvent / ShiftAssignmentAddedListener（追加された人の ToDo を開き直すか作る。
 * 終わった枠は対象外）、ShiftAssignmentNotificationListener（SHIFT_ASSIGNED / SHIFT_UNASSIGNED を本人へ。遷移先は /my/shift）、
 * ShiftAssignmentRemovedListener（外した人の ToDo を SHIFT_UNASSIGNED で取り消す）。
 *
 * 枠の付け替え: シフトボードの名札は別の枠へドラッグできない（移動 API を呼ぶ導線が画面に無い）。管理者が画面でできる
 * 付け替えは「元の枠で外す → 別の枠に追加する」なので、その操作で確かめる（移動 API 自体は契約 IT が対象）。
 *
 * API を使うのは、ログイン・前提データの作成・後始末と、認可境界（権限なし・他テナントが割当 API を直接叩く）の裏取りだけ。
 * 対象操作（ボードでの追加・外す）は画面のクリックで行い、結果は画面と DB（読み取り SQL）で確かめる。
 * 「その場で」の基準: 整合バッチ（毎日 03:30 JST）を待たず、操作から 60 秒以内に ToDo の行ができること。
 *
 * ロール: DEPUTY_ADMIN＋MANAGE_SHIFTS（権限あり・再割当を行う）/ DEPUTY_ADMIN（MANAGE_SHIFTS 無し）と MEMBER（権限なし）
 *        / 別チームの ADMIN（他テナント）。通知を受ける担当メンバー（memberC）はスマホ幅（390x844）で見る。
 *
 * 実行（cd frontend。BE 8081・FE 3001）:
 *   BASE_URL=http://localhost:3001 API_BASE_URL=http://localhost:8081 \
 *     npx playwright test --project=chromium-real --no-deps --trace off cmp-261203-1214-shift-reassign-todo.real.spec.ts
 *   （検証 BE が既定と別の DB・Valkey DB 番号を使うときは N1P1_MYSQL_DATABASE / N1P1_VALKEY_DB を合わせる）
 * 後始末: afterAll で、作成したシフト表・チームを消し、残件 0 を SQL で確かめる。閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED を元の値へ戻す
 * （シフトは先行リリースの範囲外のため、検証用 DB で実行中だけ ON にする）。
 */
const EVID_DIR = process.env.EVID_DIR || path.resolve('test-results', 'cmp-261203-1214-evidence')

test.use({ storageState: { cookies: [], origins: [] } })
test.use({
  launchOptions: {
    executablePath: process.env.PW_CHROMIUM_PATH || undefined,
    args: ['--host-resolver-rules=MAP localhost 127.0.0.1'],
  },
})

let W: World
const sessions = new Map<string, { context: BrowserContext; page: Page }>()

async function sessionOf(browser: Browser, actor: Actor, mobile = false): Promise<Page> {
  const hit = sessions.get(actor.email)
  if (hit) return hit.page
  const { context, page } = await openAs(browser, actor)
  if (mobile) await page.setViewportSize({ width: 390, height: 844 })
  sessions.set(actor.email, { context, page })
  return page
}

async function shot(page: Page, name: string) {
  await page.screenshot({ path: path.join(EVID_DIR, `${name}.png`), fullPage: true })
}

const PERM_RE = /\/api\/v1\/teams\/[^/]+\/me\/permissions$/

async function visit(page: Page, p: string, wait: RegExp | null = PERM_RE): Promise<number | null> {
  const resP = wait ? responseOf(page, wait) : null
  await gotoAndHydrate(page, p)
  const status = resP ? (await resP).status() : null
  await page.waitForTimeout(800)
  return status
}

function norm(text: string): string {
  return text.replace(/\s+/g, ' ').trim()
}

const boardPath = (): string => `/teams/${W.teamA.slug}/shifts/${W.s.id}/board`
const cellOf = (page: Page, slotId: number): Locator => page.getByTestId(`shift-cell-${slotId}`)

function isAssignmentPatch(slotId: number) {
  return (r: { request(): { method(): string }; url(): string }) =>
    r.request().method() === 'PATCH' && new URL(r.url()).pathname === `/api/v1/shifts/slots/${slotId}/assignments`
}

/** ボードの「+ メンバーを追加」から利用者を追加する（画面操作）。応答の status を返す。 */
async function addOnBoard(page: Page, slotId: number, actor: Actor): Promise<number> {
  await cellOf(page, slotId).getByTestId('shift-cell-add').click()
  const dialog = page.getByRole('dialog', { name: 'メンバーを追加' })
  await expect(dialog).toBeVisible()
  const res = page.waitForResponse(isAssignmentPatch(slotId))
  await dialog.getByText(actor.nickname).click()
  return (await res).status()
}

async function removeOnBoard(page: Page, slotId: number, actor: Actor): Promise<number> {
  const res = page.waitForResponse(isAssignmentPatch(slotId))
  await cellOf(page, slotId).getByRole('button', { name: `${actor.nickname}の割当を外す` }).click()
  return (await res).status()
}

/** ToDo の行ができるまでの秒数（その場で作られたかの証拠）。 */
async function secondsUntil(check: () => boolean, timeoutMs = 60_000): Promise<number> {
  const start = Date.now()
  await expect.poll(check, { timeout: timeoutMs }).toBe(true)
  return Math.round((Date.now() - start) / 100) / 10
}

test.describe.configure({ mode: 'serial' })

test.beforeAll(async () => {
  test.setTimeout(600_000)
  mkdirSync(EVID_DIR, { recursive: true })
  W = await buildWorld()
  console.log(`[cmp-261203-1214] world: team=${W.teamA.slug} s=${W.s.id} slotA=${W.slotA} slotB=${W.slotB} ended=${W.slotEnded}`)
})

test.afterAll(async () => {
  test.setTimeout(300_000)
  for (const { context } of sessions.values()) {
    try {
      await context.close()
    } catch (error) {
      console.log(`[cmp-261203-1214] context close 失敗: ${String(error)}`)
    }
  }
  const r = await teardownWorld()
  console.log(`[cmp-261203-1214] 後始末 残件: チーム=${r.teams} シフト表=${r.schedules} 失敗=${r.failures.length} 閉鎖キー=${r.scopeFlag}`)
  expect(r.failures, `削除失敗: ${r.failures.join(' / ')}`).toEqual([])
  expect(r.teams, '残ったチーム').toBe(0)
  expect(r.schedules, '残ったシフト表').toBe(0)
  expect(r.scopeFlag, '閉鎖キーを元の値へ戻した').toBe('restored')
})

// ---- 新しく追加した人: ToDo がその場で作られ、通知が届く ----------------------------------------------------

test('1 追加: 権限ありの副管理者が公開済みのボードで新しい担当者を追加すると、その人の ToDo がその場で作られ、割当通知が届く。通知を押すと自分のシフトに着く（スマホ幅）', async ({ browser }) => {
  test.setTimeout(600_000)
  // 前提: 公開で memberB の ToDo（枠 A）がある。memberC には何も無い
  await expect.poll(() => todoOf(W.slotA, W.memberB.id)?.status ?? 'NONE', { timeout: 60_000 }).toBe('OPEN')
  expect(todoOf(W.slotA, W.memberC.id), '追加前は memberC の ToDo は無い').toBeNull()
  expect(notificationCount(W.memberC.id, 'SHIFT_ASSIGNED')).toBe(0)

  const dep = await sessionOf(browser, W.depMng)
  await visit(dep, boardPath())
  await expect(cellOf(dep, W.slotA)).toContainText(W.memberB.nickname, { timeout: 60_000 })
  expect(await addOnBoard(dep, W.slotA, W.memberC), 'ボードからの追加は 200').toBe(200)
  await expect(cellOf(dep, W.slotA)).toContainText(W.memberC.nickname)
  await shot(dep, '01-depmng-board-added-memberC')

  const sec = await secondsUntil(() => todoOf(W.slotA, W.memberC.id)?.status === 'OPEN')
  console.log(`[cmp-261203-1214] 追加から memberC の ToDo（OPEN）ができるまで ${sec} 秒`)
  await expect.poll(() => notificationCount(W.memberC.id, 'SHIFT_ASSIGNED'), { timeout: 120_000 }).toBe(1)
  expect(sql(`SELECT action_url FROM notifications WHERE user_id=${W.memberC.id} AND notification_type='SHIFT_ASSIGNED';`)).toBe('/my/shift')

  // 本人（スマホ幅）: 通知一覧に割当通知 → 押すと自分のシフトに追加された枠が出る
  const memberC = await sessionOf(browser, W.memberC, true)
  await visit(memberC, '/notifications', /\/api\/v1\/notifications/)
  const item = memberC.getByText('シフトが割り当てられました', { exact: true }).first()
  await expect(item, '割当通知が通知一覧に出る').toBeVisible({ timeout: 60_000 })
  console.log(`[cmp-261203-1214] memberC 通知一覧: ${norm(await memberC.locator('main, body').first().innerText()).slice(0, 300)}`)
  await shot(memberC, '02-memberC-notifications-mobile')
  const slots = responseOf(memberC, /\/api\/v1\/shifts\/my\/confirmed-slots$/)
  await item.click()
  await expect(memberC, '通知のリンク先は自分のシフト').toHaveURL(/\/my\/shift$/, { timeout: 60_000 })
  const confirmed = (await (await slots).json()).data as Array<{ slotId: number }>
  expect(confirmed.map((s) => s.slotId), '自分のシフトに追加された枠が出る').toContain(W.slotA)
  await shot(memberC, '03-memberC-my-shift-mobile')

  // 本人の ToDo 詳細: 開いた状態
  const todoId = todoOf(W.slotA, W.memberC.id)!.id
  await visit(memberC, `/todos/${todoId}`, new RegExp(`/api/v1/todos/${todoId}$`))
  await expect(memberC.getByTestId('todo-detail-status-card')).toBeVisible()
  await expect(memberC.getByTestId('todo-detail-status-card')).not.toContainText('取り消し')
  console.log(`[cmp-261203-1214] memberC ToDo 詳細の状態: ${norm(await memberC.getByTestId('todo-detail-status-card').innerText())}`)
  await shot(memberC, '04-memberC-todo-open-mobile')
})

// ---- 枠の付け替え: 元の枠の ToDo は取消・付け替え先で ToDo がその場で作られ、両方の通知が届く --------------------

test('2 付け替え: 副管理者が memberB を枠 A で外して枠 B に追加すると、枠 A の ToDo は SHIFT_UNASSIGNED で取消・枠 B の ToDo がその場で作られる。解除と割当の通知が本人に届く', async ({ browser }) => {
  test.setTimeout(600_000)
  const before = todoOf(W.slotA, W.memberB.id)!
  expect(before.status).toBe('OPEN')
  const dep = await sessionOf(browser, W.depMng)
  await visit(dep, boardPath())
  await expect(cellOf(dep, W.slotA)).toContainText(W.memberB.nickname, { timeout: 60_000 })

  expect(await removeOnBoard(dep, W.slotA, W.memberB), '枠 A で外すのは 200').toBe(200)
  await expect(cellOf(dep, W.slotA)).not.toContainText(W.memberB.nickname)
  expect(await addOnBoard(dep, W.slotB, W.memberB), '枠 B に追加は 200').toBe(200)
  await expect(cellOf(dep, W.slotB)).toContainText(W.memberB.nickname)
  await shot(dep, '05-depmng-board-moved-memberB')

  await expect.poll(() => JSON.stringify(todoOf(W.slotA, W.memberB.id)), { timeout: 60_000 })
    .toBe(JSON.stringify({ id: before.id, status: 'CANCELLED', cancelReason: 'SHIFT_UNASSIGNED' }))
  const sec = await secondsUntil(() => todoOf(W.slotB, W.memberB.id)?.status === 'OPEN')
  const after = todoOf(W.slotB, W.memberB.id)!
  console.log(`[cmp-261203-1214] 付け替え先（枠 B）の ToDo ができるまで ${sec} 秒（id=${after.id}、元の枠の ToDo id=${before.id}）`)
  expect(after.id, '付け替え先は別の ToDo').not.toBe(before.id)

  await expect.poll(() => notificationCount(W.memberB.id, 'SHIFT_UNASSIGNED'), { timeout: 120_000 }).toBe(1)
  await expect.poll(() => notificationCount(W.memberB.id, 'SHIFT_ASSIGNED'), { timeout: 120_000 }).toBe(1)

  // 本人: 通知一覧に解除と割当の両方。取り消された元の ToDo と、開いた付け替え先の ToDo
  const memberB = await sessionOf(browser, W.memberB)
  await visit(memberB, '/notifications', /\/api\/v1\/notifications/)
  await expect(memberB.getByText('シフトの割当が解除されました', { exact: true }), '外された人に解除通知').toBeVisible({ timeout: 60_000 })
  await expect(memberB.getByText('シフトが割り当てられました', { exact: true }), '付け替え先の割当通知').toBeVisible()
  await shot(memberB, '06-memberB-notifications-after-move')
  await visit(memberB, `/todos/${before.id}`, new RegExp(`/api/v1/todos/${before.id}$`))
  await expect(memberB.getByTestId('todo-detail-status-card')).toContainText('取り消し')
  await visit(memberB, `/todos/${after.id}`, new RegExp(`/api/v1/todos/${after.id}$`))
  await expect(memberB.getByTestId('todo-detail-status-card')).not.toContainText('取り消し')
  await shot(memberB, '07-memberB-new-todo-open')
  // 外された人の通知を押すと自分のシフトへ着き、枠 B が出て枠 A は出ない
  await visit(memberB, '/notifications', /\/api\/v1\/notifications/)
  const slots = responseOf(memberB, /\/api\/v1\/shifts\/my\/confirmed-slots$/)
  await memberB.getByText('シフトの割当が解除されました', { exact: true }).first().click()
  await expect(memberB).toHaveURL(/\/my\/shift$/, { timeout: 60_000 })
  const confirmed = ((await (await slots).json()).data as Array<{ slotId: number }>).map((s) => s.slotId)
  expect(confirmed).toContain(W.slotB)
  expect(confirmed).not.toContain(W.slotA)
})

// ---- 外した人を戻す: 同じ ToDo が開き直る ------------------------------------------------------------------

test('3 戻す: 外した memberB を枠 A に戻すと、取り消した同じ ToDo が開き直る（新しい行は作らない）。割当通知が届く', async ({ browser }) => {
  test.setTimeout(600_000)
  const cancelled = todoOf(W.slotA, W.memberB.id)!
  expect(cancelled.status).toBe('CANCELLED')
  const dep = await sessionOf(browser, W.depMng)
  await visit(dep, boardPath())
  expect(await addOnBoard(dep, W.slotA, W.memberB)).toBe(200)
  await expect(cellOf(dep, W.slotA)).toContainText(W.memberB.nickname)
  await shot(dep, '08-depmng-board-returned-memberB')
  await expect.poll(() => JSON.stringify(todoOf(W.slotA, W.memberB.id)), { timeout: 60_000 })
    .toBe(JSON.stringify({ id: cancelled.id, status: 'OPEN', cancelReason: 'NULL' }))
  expect(Number(sql(`SELECT COUNT(*) FROM todos WHERE linked_shift_slot_id=${W.slotA} AND scope_type='PERSONAL' AND scope_id=${W.memberB.id};`)), 'ToDo 行は 1 つのまま').toBe(1)
  await expect.poll(() => notificationCount(W.memberB.id, 'SHIFT_ASSIGNED'), { timeout: 120_000 }).toBe(2)
  const memberB = await sessionOf(browser, W.memberB)
  await visit(memberB, `/todos/${cancelled.id}`, new RegExp(`/api/v1/todos/${cancelled.id}$`))
  await expect(memberB.getByTestId('todo-detail-status-card')).not.toContainText('取り消し')
  await shot(memberB, '09-memberB-todo-reopened')
})

// ---- 終わった枠: 追加しても ToDo を作らず、通知も出さない ------------------------------------------------------

test('4 終わった枠: 昨日の枠に追加しても ToDo は作られず、割当通知も届かない', async ({ browser }) => {
  test.setTimeout(300_000)
  const dep = await sessionOf(browser, W.depMng)
  await visit(dep, boardPath())
  const cell = cellOf(dep, W.slotEnded)
  await expect(cell, '終わった枠もボードに出る').toBeVisible({ timeout: 60_000 })
  const notifBefore = notificationCount(W.memberC.id, 'SHIFT_ASSIGNED')
  const status = await addOnBoard(dep, W.slotEnded, W.memberC)
  console.log(`[cmp-261203-1214] 終わった枠への追加の応答: ${status}`)
  expect(status, '終わった枠への追加自体は受け付ける（記録の訂正のため）').toBe(200)
  await expect(cell).toContainText(W.memberC.nickname)
  await shot(dep, '10-depmng-board-ended-slot-added')
  // 非同期リスナーが処理し終える時間（追加・付け替えでは 60 秒以内に作られた）を待ってから、作られていないことを確かめる
  await dep.waitForTimeout(20_000)
  expect(todoOf(W.slotEnded, W.memberC.id), '終わった枠には ToDo を作らない').toBeNull()
  expect(notificationCount(W.memberC.id, 'SHIFT_ASSIGNED'), '終わった枠の割当通知は出ない').toBe(notifBefore)
})

// ---- ロール横断: 権限なし（MANAGE_SHIFTS 無しの副管理者・MEMBER）・他テナント -------------------------------

for (const who of ['depNo', 'memberB'] as const) {
  test(`5 権限なし（${who === 'depNo' ? 'MANAGE_SHIFTS 無しの副管理者' : 'MEMBER'}）: ボードの URL 直打ちで追加・外す操作が出ない。割当 API は 403 で、ToDo も通知も変わらない`, async ({ browser }) => {
    test.setTimeout(300_000)
    const actor = W[who]
    const page = await sessionOf(browser, actor)
    const shortName = who === 'depNo' ? 'depno' : 'memberB'
    await visit(page, boardPath())
    await page.waitForTimeout(1500)
    console.log(`[cmp-261203-1214] ${who} ボード直打ちの表示: ${norm(await page.locator('main, body').first().innerText()).slice(0, 400)}`)
    await expect(page.getByTestId('shift-cell-add'), '追加ボタンが出ない').toHaveCount(0)
    await expect(page.getByRole('button', { name: /の割当を外す$/ }), '外すボタンが出ない').toHaveCount(0)
    await expect(page.getByTestId('member-pool-aside')).toHaveCount(0)
    await shot(page, `11-${shortName}-board-direct-url`)

    const todoC = JSON.stringify(todoOf(W.slotB, W.memberC.id))
    const notifC = notificationCount(W.memberC.id, 'SHIFT_ASSIGNED')
    const slot = await apiAs(actor, 'GET', `/api/v1/shifts/schedules/${W.s.id}/slots`)
    const version = (slot.body?.data as Array<{ id: number; version: number }> | undefined)?.find((s) => s.id === W.slotB)?.version ?? 0
    const add = await apiAs(actor, 'PATCH', `/api/v1/shifts/slots/${W.slotB}/assignments`, { addUserIds: [W.memberC.id], slotVersion: version })
    expect(add.status, `${who} の割当追加 API`).toBe(403)
    const rm = await apiAs(actor, 'PATCH', `/api/v1/shifts/slots/${W.slotA}/assignments`, { removeUserIds: [W.memberB.id], slotVersion: version })
    expect(rm.status, `${who} の割当解除 API`).toBe(403)
    await page.waitForTimeout(3000)
    expect(JSON.stringify(todoOf(W.slotB, W.memberC.id)), 'ToDo は変わらない').toBe(todoC)
    expect(notificationCount(W.memberC.id, 'SHIFT_ASSIGNED'), '通知も出ない').toBe(notifC)
    expect(todoOf(W.slotA, W.memberB.id)?.status).toBe('OPEN')
  })
}

test('6 他テナント（別チームの ADMIN）: ボードの URL 直打ちで A の枠も担当者も出ず、割当 API は 404', async ({ browser }) => {
  test.setTimeout(300_000)
  const other = await sessionOf(browser, W.bAdmin)
  const sched = responseOf(other, new RegExp(`/api/v1/shifts/schedules/${W.s.id}$`))
  await gotoAndHydrate(other, boardPath())
  const st = (await sched).status()
  await other.waitForTimeout(2000)
  console.log(`[cmp-261203-1214] 他テナント ボード直打ち: 表の取得=${st} 表示: ${norm(await other.locator('main, body').first().innerText()).slice(0, 300)}`)
  expect(st, '他テナントの表の取得は拒否される').toBeGreaterThanOrEqual(403)
  await expect(other.getByText(W.memberB.nickname)).toHaveCount(0)
  await expect(other.getByTestId(`shift-cell-${W.slotA}`)).toHaveCount(0)
  await expect(other.getByTestId('shift-cell-add')).toHaveCount(0)
  await shot(other, '12-other-board-direct-url')

  const add = await apiAs(W.bAdmin, 'PATCH', `/api/v1/shifts/slots/${W.slotB}/assignments`, { addUserIds: [W.bAdmin.id], slotVersion: 0 })
  console.log(`[cmp-261203-1214] 他テナントの割当 API: ${add.status} ${JSON.stringify(add.body?.error ?? null)}`)
  expect(add.status, '他テナントの割当 API').toBe(404)
  expect(sql(`SELECT JSON_CONTAINS(assigned_user_ids, '${W.bAdmin.id}') FROM shift_slots WHERE id=${W.slotB};`), '他テナントの人は割り当たらない').toBe('0')
})
