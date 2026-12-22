import { mkdirSync } from 'node:fs'
import path from 'node:path'
import { test } from '@playwright/test'
import type { Browser, BrowserContext, Locator, Page } from '@playwright/test'
import {
  apiAs, expect, gotoAndHydrate, openAs, responseOf, sql, type Actor,
} from './helpers/n1p1-world'
import { buildWorld, consumedOf, teardownWorld, todoOf, type World } from './helpers/cmp261203-1211-world'

/**
 * シフト戦役の実機E2E（モックなし・実 BE・実 FE・実ブラウザ）。
 *
 * 対象（いずれも main にマージ済み）:
 *  - CMP-261203-1211 アーカイブ解除（ARCHIVED → PUBLISHED）。期間終了から7日以内かつ公開履歴ありの表だけ（条件外は 409
 *    SHIFT_051 / SHIFT_052）。アーカイブで取り消した ToDo（cancel_reason=SHIFT_ARCHIVED）は解除で開き直り、予算は計上し直し、
 *    解除の通知は出さない。詳細画面（/shift/{id}）に「アーカイブを解除」ボタン（shift-unarchive）と、公開・アーカイブ・解除の
 *    確認ダイアログ（status-impact の影響件数）。条件外はボタンが無効で理由を表示する。
 *  - シフト公開通知のリンク先（ShiftNotificationLinks.myShift() = /my/shift）。受け取った人が通知から自分のシフトへ着く。
 *  - シフト一覧（ShiftScheduleList）のアーカイブ。確認ダイアログを経て実行し、失敗はエラーとして利用者に通知する。
 *  - 外されて取り消された ToDo（SHIFT_UNASSIGNED）は同じ人を枠に再割当すると開き直り（reopenAfterReassigned）、
 *    外された人にも通知が届く（ShiftAssignmentNotificationListener）。
 *
 * API を使うのは、ログイン・前提データ（利用者・組織・チーム・予算・時給・シフト表・枠・割当）の作成・後始末と、
 * 認可境界（権限なし・他テナントが解除 API を直接叩く）の裏取りだけ。対象操作は画面のクリックで行う。
 * 時刻の前提（期間終了から 8 日以上過ぎた表・一度も公開していない ARCHIVED）は helpers 側で、テスト専用に作った表の行だけを
 * SQL で書き換えて作る。結果の永続化は DB（読み取り SQL）でも確かめる。
 *
 * ロール: ADMIN / DEPUTY_ADMIN＋MANAGE_SHIFTS（権限あり）/ MEMBER（権限なし）/ 別チームの ADMIN（他テナント）
 *
 * 実行（cd frontend。BE 8081・FE 3001。FE は NUXT_PUBLIC_API_BASE=http://localhost:8081 NUXT_INTERNAL_API_BASE=http://localhost:8081）:
 *   BASE_URL=http://localhost:3001 API_BASE_URL=http://localhost:8081 \
 *     npx playwright test --project=chromium-real --no-deps --trace off cmp-261203-1211-shift-campaign.real.spec.ts
 *   （検証 BE が既定と別の DB・Valkey DB 番号を使うときは N1P1_MYSQL_DATABASE / N1P1_VALKEY_DB を合わせる）
 * 後始末: afterAll で、作成したシフト表・ポジション・予算割当・費目・会計年度・チーム・組織を消し、残件 0 を SQL で確かめる。
 * 利用者はテスト専用ドメインのまま残る（削除 API が無い。他の real spec と同じ）。
 */
const EVID_DIR = process.env.EVID_DIR || path.resolve('test-results', 'cmp-261203-1211-evidence')

// 実ログインで認証を作るため storageState には依存しない
test.use({ storageState: { cookies: [], origins: [] } })
// 同梱の Playwright と別版の Chromium しか無い環境では PW_CHROMIUM_PATH で実行ファイルを指す（未指定なら既定の解決）
test.use({
  launchOptions: {
    executablePath: process.env.PW_CHROMIUM_PATH || undefined,
    args: ['--host-resolver-rules=MAP localhost 127.0.0.1'],
  },
})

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
  await page.screenshot({ path: path.join(EVID_DIR, `${name}.png`), fullPage: true })
}

const PERM_RE = /\/api\/v1\/teams\/[^/]+\/me\/permissions$/

/** 画面を開き、指定 API の応答（認可判定・取得の完了の証拠）を受け取ってから返す。 */
async function visit(page: Page, p: string, wait: RegExp | null = PERM_RE): Promise<number | null> {
  const resP = wait ? responseOf(page, wait) : null
  await gotoAndHydrate(page, p)
  const status = resP ? (await resP).status() : null
  await page.waitForTimeout(800)
  return status
}

/** シフト一覧（ShiftScheduleList）の 1 行。ヘッダー等の同じアイコンと区別するため行で絞る。 */
function listRow(page: Page, title: string): Locator {
  return page.locator('div.rounded-lg.border').filter({ hasText: title }).first()
}

const confirmDialog = (page: Page): Locator => page.locator('.p-confirmdialog')
const toast = (page: Page): Locator => page.locator('.p-toast-message')

function isTransition(id: number, status: string) {
  return (r: { request(): { method(): string }; url(): string }) =>
    r.request().method() === 'POST' && new URL(r.url()).pathname === `/api/v1/shifts/schedules/${id}/transition`
    && new URL(r.url()).searchParams.get('status') === status
}

/** 予算割当画面（組織スコープ）で、割当の消化額セルの表示を返す。 */
async function consumedOnScreen(page: Page): Promise<string> {
  await page.evaluate(({ id, name }) => {
    localStorage.setItem('currentScope', JSON.stringify({ type: 'organization', id: String(id), name }))
  }, { id: W.org.numericId, name: W.org.name })
  await visit(page, '/admin/shift-budget/allocations', /\/api\/v1\/shift-budget\/allocations$/)
  const row = page.locator('tr').filter({ has: page.getByTestId(`allocation-confirmed-${W.allocationId}`) })
  await expect(row, '予算割当の行が出る').toBeVisible({ timeout: 60_000 })
  return (await row.innerText()).replace(/\s+/g, ' ')
}

/** s1 の計上額（3 時間 × memberA の時給 1,200 円）と、前提で公開済みの s6 の計上額（3 時間 × memberB の時給 1,100 円）。 */
const S1_AMOUNT = 3600
const S6_AMOUNT = 3300

/** シフト表ごとの有効な（PLANNED の）計上額の合計（DB の正本）。 */
function plannedOf(scheduleId: number): number {
  return Number(sql(`SELECT IFNULL(SUM(amount),0) FROM shift_budget_consumptions WHERE shift_id=${scheduleId} AND status='PLANNED' AND deleted_at IS NULL;`))
}

function shiftPublishedCount(userId: number, scheduleId: number): number {
  return Number(sql(`SELECT COUNT(*) FROM notifications WHERE user_id=${userId} AND notification_type='SHIFT_PUBLISHED' AND source_id=${scheduleId};`))
}

test.describe.configure({ mode: 'serial' })

test.beforeAll(async () => {
  test.setTimeout(900_000)
  mkdirSync(EVID_DIR, { recursive: true })
  W = await buildWorld()
  console.log(`[cmp-261203-1211] world: team=${W.teamA.slug} s1=${W.s1.id} expired=${W.sExpired.id} never=${W.sNever.id} list=${W.sList.id} listFail=${W.sListFail.id} s6=${W.s6.id} alloc=${W.allocationId}`)
})

test.afterAll(async () => {
  test.setTimeout(300_000)
  for (const { context } of sessions.values()) {
    try {
      await context.close()
    } catch (error) {
      console.log(`[cmp-261203-1211] context close 失敗: ${String(error)}`)
    }
  }
  // beforeAll が途中で失敗しても、そこまでに作ったもの（台帳・記録済み）を消す
  const r = await teardownWorld()
  console.log(`[cmp-261203-1211] 後始末 残件: チーム=${r.teams} 組織=${r.orgs} シフト表=${r.schedules} 予算割当=${r.allocations} 閉鎖キー=${r.scopeFlag} 失敗=${r.failures.length}`)
  expect(r.failures, `削除失敗: ${r.failures.join(' / ')}`).toEqual([])
  expect(r.teams, '残ったチーム').toBe(0)
  expect(r.orgs, '残った組織').toBe(0)
  expect(r.schedules, '残ったシフト表').toBe(0)
  expect(r.allocations, '残った予算割当').toBe(0)
  expect(r.scopeFlag, '範囲外 API の閉鎖キーを元の値へ戻した').toBe('restored')
})

// ---- 公開（確認ダイアログ）と公開通知のリンク先 --------------------------------------------------------

test('公開: ADMIN が詳細画面から確認ダイアログを経て公開し、担当者は通知を押して自分のシフト（/my/shift）に着く。ToDo と予算が計上される', async ({ browser }) => {
  test.setTimeout(600_000)
  const admin = await sessionOf(browser, W.admin)
  await visit(admin, `/shift/${W.s1.id}`)
  await expect(admin.getByTestId('shift-detail-actions')).toBeVisible()
  await expect(admin.getByTestId('shift-unarchive'), '公開前（ADJUSTING）は解除ボタンが出ない').toHaveCount(0)

  await admin.getByTestId('shift-transition-PUBLISHED').click()
  const dlg = confirmDialog(admin)
  await expect(dlg).toBeVisible()
  await expect(dlg).toContainText('シフトを確定公開しますか？')
  await expect(dlg).toContainText('メンバー全員に通知が送られ')
  await shot(admin, '01-admin-publish-confirm')
  const published = admin.waitForResponse(isTransition(W.s1.id, 'PUBLISHED'))
  await dlg.getByRole('button', { name: '公開する' }).click()
  expect((await published).status(), '画面からの公開は 200').toBe(200)
  await expect(admin.getByText('確定済み').first()).toBeVisible()
  expect(sql(`SELECT status FROM shift_schedules WHERE id=${W.s1.id};`)).toBe('PUBLISHED')

  // 公開で担当者の ToDo が作られ、予算が計上される（非同期リスナー）
  await expect.poll(() => todoOf(W.s1.slotId, W.memberA.id)?.status ?? 'NONE', { timeout: 60_000 }).toBe('OPEN')
  await expect.poll(() => plannedOf(W.s1.id), { timeout: 60_000 }).toBe(S1_AMOUNT)
  await expect.poll(() => consumedOf(W.allocationId), { timeout: 60_000 }).toBe(S1_AMOUNT + S6_AMOUNT)

  // 担当者: 通知一覧に公開通知が届き、押すと自分のシフトへ着く
  const member = await sessionOf(browser, W.memberA)
  await expect.poll(() => shiftPublishedCount(W.memberA.id, W.s1.id), { timeout: 120_000 }).toBe(1)
  expect(sql(`SELECT action_url FROM notifications WHERE user_id=${W.memberA.id} AND notification_type='SHIFT_PUBLISHED' AND source_id=${W.s1.id};`)).toBe('/my/shift')
  await visit(member, '/notifications', /\/api\/v1\/notifications/)
  const item = member.getByText('シフトが公開されました', { exact: true }).first()
  await expect(item, '公開通知が通知一覧に出る').toBeVisible({ timeout: 60_000 })
  await shot(member, '02-member-notification-published')
  const slots = responseOf(member, /\/api\/v1\/shifts\/my\/confirmed-slots$/)
  await item.click()
  await expect(member, '通知のリンク先は自分のシフト').toHaveURL(/\/my\/shift$/, { timeout: 60_000 })
  const slotsRes = await slots
  expect(slotsRes.status()).toBe(200)
  const confirmed = (await slotsRes.json()).data as Array<{ slotId: number }>
  expect(confirmed.map((s) => s.slotId), '自分のシフトに公開された枠が出る').toContain(W.s1.slotId)
  await expect(member.getByRole('heading', { name: 'マイシフト' })).toBeVisible()
  await expect(member.locator('body')).not.toContainText('404')
  await shot(member, '03-member-my-shift-from-notification')

  // 予算画面にも計上が出る（ADMIN・組織スコープ）
  expect(await consumedOnScreen(admin)).toContain('6,900')
  await shot(admin, '04-admin-budget-after-publish')
})

// ---- アーカイブ（詳細画面・確認ダイアログ） ------------------------------------------------------------

test('アーカイブ: ADMIN が詳細画面で影響件数（ToDo 1 件取消）を見て実行し、ToDo は SHIFT_ARCHIVED で取消・予算は取消', async ({ browser }) => {
  test.setTimeout(600_000)
  const admin = await sessionOf(browser, W.admin)
  await visit(admin, `/shift/${W.s1.id}`)
  const archiveBtn = admin.getByTestId('shift-transition-ARCHIVED')
  await expect(archiveBtn).toBeVisible()

  const impact = responseOf(admin, new RegExp(`/api/v1/shifts/schedules/${W.s1.id}/status-impact$`))
  await archiveBtn.click()
  expect((await impact).status(), '影響件数の照会').toBe(200)
  const dlg = confirmDialog(admin)
  await expect(dlg).toContainText('シフト表をアーカイブしますか？')
  await expect(dlg).toContainText('ToDo 1 件が取り消されます')
  await expect(dlg).toContainText('期間の終了から7日以内であれば解除できます')
  await shot(admin, '05-admin-archive-confirm')
  const archived = admin.waitForResponse(isTransition(W.s1.id, 'ARCHIVED'))
  await dlg.getByRole('button', { name: 'アーカイブする' }).click()
  expect((await archived).status()).toBe(200)
  await expect(admin.getByTestId('shift-unarchive'), 'ARCHIVED になると解除ボタンが出る').toBeVisible()
  await expect(admin.getByTestId('shift-unarchive')).toBeEnabled()
  await expect(admin.getByTestId('shift-unarchive-block-reason')).toHaveCount(0)
  await shot(admin, '06-admin-archived-detail')

  expect(sql(`SELECT status FROM shift_schedules WHERE id=${W.s1.id};`)).toBe('ARCHIVED')
  await expect.poll(() => JSON.stringify(todoOf(W.s1.slotId, W.memberA.id)), { timeout: 60_000 })
    .toContain('"status":"CANCELLED","cancelReason":"SHIFT_ARCHIVED"')
  await expect.poll(() => plannedOf(W.s1.id), { timeout: 60_000 }).toBe(0)
  await expect.poll(() => consumedOf(W.allocationId), { timeout: 60_000 }).toBe(S6_AMOUNT)

  // 担当者の ToDo 詳細: 取り消し済み
  const member = await sessionOf(browser, W.memberA)
  const todoId = todoOf(W.s1.slotId, W.memberA.id)!.id
  await visit(member, `/todos/${todoId}`, new RegExp(`/api/v1/todos/${todoId}$`))
  const statusCard = member.getByTestId('todo-detail-status-card')
  await expect(statusCard).toBeVisible()
  console.log(`[cmp-261203-1211] アーカイブ後の ToDo 状態表示: ${(await statusCard.innerText()).replace(/\s+/g, ' ')}`)
  await expect(statusCard).toContainText('取り消し')
  await shot(member, '07-member-todo-cancelled')

  expect(await consumedOnScreen(admin), 'アーカイブで消化は取り消される').toContain('3,300')
  await shot(admin, '08-admin-budget-after-archive')
})

// ---- ロール横断: 権限なし（MEMBER）・他テナント -------------------------------------------------------

test('権限なし MEMBER: ARCHIVED の詳細に解除ボタン・管理操作が出ない。URL 直打ちでも操作できず、解除 API は 403', async ({ browser }) => {
  test.setTimeout(300_000)
  const member = await sessionOf(browser, W.memberA)
  await visit(member, `/shift/${W.s1.id}`)
  await expect(member.getByRole('heading', { name: W.s1.title })).toBeVisible()
  await expect(member.getByTestId('shift-unarchive'), 'MEMBER に解除ボタンは出ない').toHaveCount(0)
  await expect(member.getByTestId('shift-detail-actions')).toHaveCount(0)
  await expect(member.getByTestId('shift-unarchive-block-reason')).toHaveCount(0)
  await shot(member, '09-member-archived-detail-direct-url')

  // 一覧: アーカイブ・公開の操作が出ない
  await visit(member, `/teams/${W.teamA.slug}/shifts`)
  await expect(member.getByText(W.sList.title)).toBeVisible({ timeout: 60_000 })
  for (const title of [W.sList.title, W.sListFail.title]) {
    await expect(listRow(member, title).locator('button:has(.pi-box)'), `MEMBER に一覧のアーカイブ操作は出ない（${title}）`).toHaveCount(0)
  }
  await expect(listRow(member, W.s1.title).locator('button:has(.pi-box)')).toHaveCount(0)
  await expect(listRow(member, W.s1.title).locator('button:has(.pi-send)')).toHaveCount(0)
  // 対照: 同じ行を ADMIN が見るとアーカイブ操作が出る（行の絞り込みが効いている証拠）
  const admin = await sessionOf(browser, W.admin)
  await visit(admin, `/teams/${W.teamA.slug}/shifts`)
  await expect(listRow(admin, W.sList.title).locator('button:has(.pi-box)')).toHaveCount(1)
  await shot(member, '10-member-list')

  // 画面から到達できない攻撃: 解除・影響照会を直接叩くと 403
  const un = await apiAs(W.memberA, 'POST', `/api/v1/shifts/schedules/${W.s1.id}/unarchive`)
  expect(un.status, 'MEMBER の解除 API').toBe(403)
  const im = await apiAs(W.memberA, 'GET', `/api/v1/shifts/schedules/${W.s1.id}/status-impact?action=UNARCHIVE`)
  expect(im.status, 'MEMBER の影響照会 API').toBe(403)
  const tr = await apiAs(W.memberA, 'POST', `/api/v1/shifts/schedules/${W.sList.id}/transition?status=ARCHIVED`)
  expect(tr.status, 'MEMBER の一覧アーカイブ（遷移 API）').toBe(403)
  expect(sql(`SELECT status FROM shift_schedules WHERE id=${W.s1.id};`)).toBe('ARCHIVED')
})

test('他テナント（別チームの ADMIN）: 一覧にも詳細にも出ない。URL 直打ちは読み込み失敗の画面で、解除 API は 404', async ({ browser }) => {
  test.setTimeout(300_000)
  const other = await sessionOf(browser, W.bAdmin)
  // 自チームの一覧には A の表が出ない
  await visit(other, `/teams/${W.teamB.slug}/shifts`)
  await expect(other.getByText(W.sB.title)).toBeVisible({ timeout: 60_000 })
  await expect(other.getByText(W.s1.title)).toHaveCount(0)
  await expect(other.getByText(W.sList.title)).toHaveCount(0)
  await shot(other, '11-other-own-list')

  // URL 直打ち: A の詳細
  const detail = responseOf(other, new RegExp(`/api/v1/shifts/schedules/${W.s1.id}$`))
  await gotoAndHydrate(other, `/shift/${W.s1.id}`)
  expect((await detail).status(), '他テナントの詳細取得は 404').toBe(404)
  await expect(other.getByTestId('shift-load-error')).toBeVisible({ timeout: 60_000 })
  await expect(other.getByTestId('shift-unarchive')).toHaveCount(0)
  await expect(other.getByText(W.s1.title)).toHaveCount(0)
  console.log(`[cmp-261203-1211] 他テナント /shift/{id} 直打ちの表示: ${(await other.getByTestId('shift-load-error').innerText()).replace(/\s+/g, ' ')}`)
  await shot(other, '12-other-detail-direct-url')

  // URL 直打ち: A の一覧
  const listRes = responseOf(other, /\/api\/v1\/shifts\/schedules$/)
  await gotoAndHydrate(other, `/teams/${W.teamA.slug}/shifts`)
  expect((await listRes).status(), '他テナントの一覧取得は拒否される').toBeGreaterThanOrEqual(403)
  await expect(other.getByText('権限がない場合は表示できないことがあります', { exact: false }).first(), '一覧は読み込み失敗の表示になる').toBeVisible({ timeout: 60_000 })
  await expect(other.getByText(W.s1.title)).toHaveCount(0)
  await expect(other.getByText(W.sList.title)).toHaveCount(0)
  await expect(other.locator('div.rounded-lg.border button:has(.pi-box)')).toHaveCount(0)
  console.log(`[cmp-261203-1211] 他テナント /teams/{A}/shifts 直打ちの表示: ${(await other.locator('main, body').first().innerText()).replace(/\s+/g, ' ').slice(0, 300)}`)
  await shot(other, '13-other-list-direct-url')

  const un = await apiAs(W.bAdmin, 'POST', `/api/v1/shifts/schedules/${W.s1.id}/unarchive`)
  expect([un.status, un.body?.error?.code], '他テナントの解除 API').toEqual([404, 'SHIFT_001'])
  const im = await apiAs(W.bAdmin, 'GET', `/api/v1/shifts/schedules/${W.s1.id}/status-impact?action=UNARCHIVE`)
  expect(im.status, '他テナントの影響照会 API').toBe(404)
  expect(sql(`SELECT status FROM shift_schedules WHERE id=${W.s1.id};`)).toBe('ARCHIVED')
})

// ---- アーカイブ解除（MANAGE_SHIFTS 付き副管理者が画面から） ----------------------------------------------

test('解除: MANAGE_SHIFTS 付き副管理者が確認ダイアログ（再開 1 件・予算再計上・通知なし）を経て解除。ToDo は開き直り、予算は再計上、通知は出ない', async ({ browser }) => {
  test.setTimeout(600_000)
  // 解除前の担当者の公開通知（チームの公開済み表それぞれの 1 件ずつ）。解除の後も増えないことを画面と DB で比べる
  const member = await sessionOf(browser, W.memberA)
  const publishedTotalBefore = Number(sql(`SELECT COUNT(*) FROM notifications WHERE user_id=${W.memberA.id} AND notification_type='SHIFT_PUBLISHED';`))
  const allBefore = Number(sql(`SELECT COUNT(*) FROM notifications WHERE user_id=${W.memberA.id};`))
  await visit(member, '/notifications', /\/api\/v1\/notifications/)
  await expect(member.getByText('シフトが公開されました', { exact: true })).toHaveCount(publishedTotalBefore, { timeout: 60_000 })

  const dep = await sessionOf(browser, W.depMng)
  await visit(dep, `/shift/${W.s1.id}`)
  const btn = dep.getByTestId('shift-unarchive')
  await expect(btn).toBeVisible()
  await expect(btn).toBeEnabled()

  // まずキャンセル: 解除 API は呼ばれない
  let unarchiveCalls = 0
  dep.on('request', (r) => {
    if (r.method() === 'POST' && new URL(r.url()).pathname === `/api/v1/shifts/schedules/${W.s1.id}/unarchive`) unarchiveCalls++
  })
  const impact1 = responseOf(dep, new RegExp(`/api/v1/shifts/schedules/${W.s1.id}/status-impact$`))
  await btn.click()
  const impactRes = await impact1
  expect(impactRes.status()).toBe(200)
  expect((await impactRes.json()).data, '影響件数（UNARCHIVE）').toMatchObject({ action: 'UNARCHIVE', todoReopenCount: 1 })
  const dlg = confirmDialog(dep)
  await expect(dlg).toContainText('アーカイブを解除しますか？')
  await expect(dlg).toContainText('ToDo のうち 1 件が再開されます')
  await expect(dlg).toContainText('シフト予算は計上し直されます')
  await expect(dlg).toContainText('メンバーへの通知は送られません')
  await shot(dep, '14-depmng-unarchive-confirm')
  await dlg.getByRole('button', { name: 'キャンセル' }).click()
  await expect(dlg).toHaveCount(0)
  await dep.waitForTimeout(1000)
  expect(unarchiveCalls, 'キャンセルでは解除 API を呼ばない').toBe(0)
  expect(sql(`SELECT status FROM shift_schedules WHERE id=${W.s1.id};`)).toBe('ARCHIVED')

  // 実行
  await btn.click()
  await expect(confirmDialog(dep)).toBeVisible()
  const done = dep.waitForResponse((r) => r.request().method() === 'POST' && new URL(r.url()).pathname === `/api/v1/shifts/schedules/${W.s1.id}/unarchive`)
  await confirmDialog(dep).getByRole('button', { name: '解除する' }).click()
  expect((await done).status(), '画面からの解除は 200').toBe(200)
  await expect(toast(dep).filter({ hasText: 'アーカイブを解除しました' })).toBeVisible()
  await expect(dep.getByTestId('shift-unarchive'), '解除後は解除ボタンが消える').toHaveCount(0)
  await expect(dep.getByTestId('shift-transition-ARCHIVED'), '解除後は再びアーカイブできる').toBeVisible()
  await expect(dep.getByText('確定済み').first()).toBeVisible()
  await shot(dep, '15-depmng-unarchived-detail')

  // 永続化: PUBLISHED に戻り、公開世代が進み、ToDo は OPEN（理由 NULL）・同じ行、予算は再計上
  expect(sql(`SELECT status, published_at IS NOT NULL FROM shift_schedules WHERE id=${W.s1.id};`)).toBe('PUBLISHED\t1')
  const before = todoOf(W.s1.slotId, W.memberA.id)!
  await expect.poll(() => JSON.stringify(todoOf(W.s1.slotId, W.memberA.id)), { timeout: 60_000 })
    .toBe(JSON.stringify({ id: before.id, status: 'OPEN', cancelReason: 'NULL' }))
  await expect.poll(() => plannedOf(W.s1.id), { timeout: 60_000 }).toBe(S1_AMOUNT)
  await expect.poll(() => consumedOf(W.allocationId), { timeout: 60_000 }).toBe(S1_AMOUNT + S6_AMOUNT)
  expect(Number(sql(`SELECT COUNT(*) FROM shift_budget_consumptions WHERE shift_id=${W.s1.id} AND status='PLANNED' AND deleted_at IS NULL;`)), '有効な計上は 1 行（二重計上しない）').toBe(1)

  // 担当者: ToDo が開いた状態に戻る（画面）
  await visit(member, `/todos/${before.id}`, new RegExp(`/api/v1/todos/${before.id}$`))
  const statusCard = member.getByTestId('todo-detail-status-card')
  console.log(`[cmp-261203-1211] 解除後の ToDo 状態表示: ${(await statusCard.innerText()).replace(/\s+/g, ' ')}`)
  await expect(statusCard).not.toContainText('取り消し')
  await shot(member, '16-member-todo-reopened')

  // 解除の通知は出ない（公開通知は公開時の 1 件のまま。通知一覧も 1 件）
  await member.waitForTimeout(5000)
  expect(shiftPublishedCount(W.memberA.id, W.s1.id), '解除で s1 の公開通知は増えない').toBe(1)
  expect(Number(sql(`SELECT COUNT(*) FROM notifications WHERE user_id=${W.memberA.id} AND notification_type='SHIFT_PUBLISHED';`)), '公開通知の総数も増えない').toBe(publishedTotalBefore)
  expect(Number(sql(`SELECT COUNT(*) FROM notifications WHERE user_id=${W.memberA.id};`)), '担当者への通知は種類を問わず増えない').toBe(allBefore)
  await visit(member, '/notifications', /\/api\/v1\/notifications/)
  await expect(member.getByText('シフトが公開されました', { exact: true }), '通知一覧の公開通知も増えない').toHaveCount(publishedTotalBefore)
  await shot(member, '17-member-notifications-after-unarchive')

  // 予算画面: 再計上が出る
  const admin = await sessionOf(browser, W.admin)
  expect(await consumedOnScreen(admin), '解除で消化が計上し直される').toContain('6,900')
  await shot(admin, '18-admin-budget-after-unarchive')
})

// ---- 解除の条件外（期限切れ・一度も公開していない） --------------------------------------------------

test('条件外: 期間終了から 8 日以上過ぎた表・一度も公開していない表は、解除ボタンが無効で理由が出る。API は 409 SHIFT_051 / SHIFT_052', async ({ browser }) => {
  test.setTimeout(300_000)
  const admin = await sessionOf(browser, W.admin)

  await visit(admin, `/shift/${W.sExpired.id}`)
  await expect(admin.getByTestId('shift-unarchive')).toBeVisible()
  await expect(admin.getByTestId('shift-unarchive')).toBeDisabled()
  await expect(admin.getByTestId('shift-unarchive-block-reason')).toHaveText('期間の終了から7日を過ぎているため、アーカイブを解除できません。')
  await shot(admin, '19-admin-unarchive-blocked-expired')

  await visit(admin, `/shift/${W.sNever.id}`)
  await expect(admin.getByTestId('shift-unarchive')).toBeVisible()
  await expect(admin.getByTestId('shift-unarchive')).toBeDisabled()
  await expect(admin.getByTestId('shift-unarchive-block-reason')).toHaveText('一度も公開されていないため、アーカイブを解除できません。')
  await shot(admin, '20-admin-unarchive-blocked-never-published')

  // 最終判定は BE（画面で押せないので、権限ありの ADMIN が直接叩いて確かめる）
  const ex = await apiAs(W.admin, 'POST', `/api/v1/shifts/schedules/${W.sExpired.id}/unarchive`)
  expect([ex.status, ex.body?.error?.code], '期限切れ').toEqual([409, 'SHIFT_051'])
  const nv = await apiAs(W.admin, 'POST', `/api/v1/shifts/schedules/${W.sNever.id}/unarchive`)
  expect([nv.status, nv.body?.error?.code], '一度も公開していない').toEqual([409, 'SHIFT_052'])
  expect(sql(`SELECT status FROM shift_schedules WHERE id IN (${W.sExpired.id},${W.sNever.id}) ORDER BY id;`)).toBe('ARCHIVED\nARCHIVED')
})

// ---- 一覧（ShiftScheduleList）のアーカイブ -------------------------------------------------------------

test('一覧: ADMIN はアーカイブを確認ダイアログ経由で行う（キャンセルでは実行しない）。確認中に別の管理者が先にアーカイブすると、失敗をエラーで知らせて読み直す', async ({ browser }) => {
  test.setTimeout(600_000)
  const admin = await sessionOf(browser, W.admin)
  let transitionCalls = 0
  admin.on('request', (r) => {
    if (r.method() === 'POST' && new URL(r.url()).pathname === `/api/v1/shifts/schedules/${W.sList.id}/transition`) transitionCalls++
  })
  await visit(admin, `/teams/${W.teamA.slug}/shifts`)
  const row = listRow(admin, W.sList.title)
  await expect(row).toBeVisible({ timeout: 60_000 })
  await expect(row).toContainText('確定済み')

  // キャンセル
  await row.locator('button:has(.pi-box)').click()
  const dlg = confirmDialog(admin)
  await expect(dlg).toContainText('シフト表をアーカイブしますか？')
  await expect(dlg).toContainText('取り消される ToDo はありません。')
  await shot(admin, '21-admin-list-archive-confirm')
  await dlg.getByRole('button', { name: 'キャンセル' }).click()
  await expect(dlg).toHaveCount(0)
  await admin.waitForTimeout(1000)
  expect(transitionCalls, 'キャンセルでは遷移 API を呼ばない').toBe(0)
  expect(sql(`SELECT status FROM shift_schedules WHERE id=${W.sList.id};`)).toBe('PUBLISHED')

  // 実行
  await row.locator('button:has(.pi-box)').click()
  const archived = admin.waitForResponse(isTransition(W.sList.id, 'ARCHIVED'))
  await confirmDialog(admin).getByRole('button', { name: 'アーカイブする' }).click()
  expect((await archived).status()).toBe(200)
  await expect(toast(admin).filter({ hasText: 'アーカイブしました' })).toBeVisible()
  await expect(listRow(admin, W.sList.title)).toContainText('アーカイブ')
  await expect(listRow(admin, W.sList.title).locator('button:has(.pi-box)')).toHaveCount(0)
  expect(sql(`SELECT status FROM shift_schedules WHERE id=${W.sList.id};`)).toBe('ARCHIVED')
  await shot(admin, '22-admin-list-archived')

  // 失敗の通知: ADMIN が確認ダイアログを開いている間に、MANAGE_SHIFTS 付き副管理者が詳細画面から先にアーカイブする
  const failRow = listRow(admin, W.sListFail.title)
  await failRow.locator('button:has(.pi-box)').click()
  await expect(confirmDialog(admin)).toContainText('シフト表をアーカイブしますか？')

  const dep = await sessionOf(browser, W.depMng)
  await visit(dep, `/shift/${W.sListFail.id}`)
  await dep.getByTestId('shift-transition-ARCHIVED').click()
  const depDone = dep.waitForResponse(isTransition(W.sListFail.id, 'ARCHIVED'))
  await confirmDialog(dep).getByRole('button', { name: 'アーカイブする' }).click()
  expect((await depDone).status()).toBe(200)

  const failed = admin.waitForResponse(isTransition(W.sListFail.id, 'ARCHIVED'))
  await confirmDialog(admin).getByRole('button', { name: 'アーカイブする' }).click()
  const failedRes = await failed
  expect([failedRes.status(), (await failedRes.json()).error?.code], '先にアーカイブされた表の遷移は 409').toEqual([409, 'SHIFT_012'])
  const errToast = toast(admin).filter({ hasText: 'エラーが発生しました' })
  await expect(errToast, '失敗はエラーとして利用者に通知される').toBeVisible()
  await expect(errToast, '理由（SHIFT_012 の文言）も出る').toContainText('この操作は現在のステータスでは実行できません')
  console.log(`[cmp-261203-1211] 一覧アーカイブ失敗の通知: ${(await errToast.innerText()).replace(/\s+/g, ' ')}`)
  await shot(admin, '23-admin-list-archive-failed-toast')
  await expect(listRow(admin, W.sListFail.title), '失敗後に読み直して最新の状態を出す').toContainText('アーカイブ')
  await expect(listRow(admin, W.sListFail.title).locator('button:has(.pi-box)')).toHaveCount(0)
})

// ---- 再割当で ToDo が開き直り、外された人にも通知が届く ----------------------------------------------

test('再割当: ADMIN がボードで外すと ToDo は SHIFT_UNASSIGNED で取消・本人に解除通知。同じ人を戻すと同じ ToDo が開き直り・割当通知', async ({ browser }) => {
  test.setTimeout(600_000)
  await expect.poll(() => todoOf(W.s6.slotId, W.memberB.id)?.status ?? 'NONE', { timeout: 60_000 }).toBe('OPEN')
  const original = todoOf(W.s6.slotId, W.memberB.id)!

  const admin = await sessionOf(browser, W.admin)
  await visit(admin, `/teams/${W.teamA.slug}/shifts/${W.s6.id}/board`)
  const cell = admin.getByTestId(`shift-cell-${W.s6.slotId}`)
  await expect(cell).toContainText(W.memberB.nickname, { timeout: 60_000 })

  // 外す
  const removed = admin.waitForResponse((r) => r.request().method() === 'PATCH' && new URL(r.url()).pathname === `/api/v1/shifts/slots/${W.s6.slotId}/assignments`)
  await cell.getByRole('button', { name: `${W.memberB.nickname}の割当を外す` }).click()
  expect((await removed).status(), 'ボードからの割当解除は 200').toBe(200)
  await expect(cell).not.toContainText(W.memberB.nickname)
  await shot(admin, '24-admin-board-removed')
  await expect.poll(() => JSON.stringify(todoOf(W.s6.slotId, W.memberB.id)), { timeout: 60_000 })
    .toBe(JSON.stringify({ id: original.id, status: 'CANCELLED', cancelReason: 'SHIFT_UNASSIGNED' }))

  // 外された本人に通知が届く（画面）
  const memberB = await sessionOf(browser, W.memberB)
  await expect.poll(() => Number(sql(`SELECT COUNT(*) FROM notifications WHERE user_id=${W.memberB.id} AND notification_type='SHIFT_UNASSIGNED';`)), { timeout: 120_000 }).toBe(1)
  await visit(memberB, '/notifications', /\/api\/v1\/notifications/)
  await expect(memberB.getByText('シフトの割当が解除されました', { exact: true }), '外された人に解除通知').toBeVisible({ timeout: 60_000 })
  await shot(memberB, '25-memberB-unassigned-notification')
  await visit(memberB, `/todos/${original.id}`, new RegExp(`/api/v1/todos/${original.id}$`))
  await expect(memberB.getByTestId('todo-detail-status-card')).toContainText('取り消し')
  await shot(memberB, '26-memberB-todo-cancelled-unassigned')

  // 同じ人を戻す（ボードの「+」→ メンバーを追加）
  await visit(admin, `/teams/${W.teamA.slug}/shifts/${W.s6.id}/board`)
  await admin.getByTestId(`shift-cell-${W.s6.slotId}`).getByTestId('shift-cell-add').click()
  const added = admin.waitForResponse((r) => r.request().method() === 'PATCH' && new URL(r.url()).pathname === `/api/v1/shifts/slots/${W.s6.slotId}/assignments`)
  await admin.getByRole('dialog', { name: 'メンバーを追加' }).getByText(W.memberB.nickname).click()
  expect((await added).status(), 'ボードからの再割当は 200').toBe(200)
  await expect(admin.getByTestId(`shift-cell-${W.s6.slotId}`)).toContainText(W.memberB.nickname)
  await shot(admin, '27-admin-board-reassigned')

  // 同じ ToDo 行が OPEN（理由 NULL）に開き直る。新しい行は作らない
  await expect.poll(() => JSON.stringify(todoOf(W.s6.slotId, W.memberB.id)), { timeout: 60_000 })
    .toBe(JSON.stringify({ id: original.id, status: 'OPEN', cancelReason: 'NULL' }))
  expect(Number(sql(`SELECT COUNT(*) FROM todos WHERE linked_shift_slot_id=${W.s6.slotId} AND scope_type='PERSONAL' AND scope_id=${W.memberB.id};`)), 'ToDo 行は 1 つのまま').toBe(1)

  // 本人: 割当通知が届き、ToDo は開いた状態。解除通知を押すと自分のシフトへ着く
  await expect.poll(() => Number(sql(`SELECT COUNT(*) FROM notifications WHERE user_id=${W.memberB.id} AND notification_type='SHIFT_ASSIGNED';`)), { timeout: 120_000 }).toBe(1)
  await visit(memberB, `/todos/${original.id}`, new RegExp(`/api/v1/todos/${original.id}$`))
  await expect(memberB.getByTestId('todo-detail-status-card')).not.toContainText('取り消し')
  await shot(memberB, '28-memberB-todo-reopened')
  await visit(memberB, '/notifications', /\/api\/v1\/notifications/)
  await expect(memberB.getByText('シフトが割り当てられました', { exact: true })).toBeVisible({ timeout: 60_000 })
  await shot(memberB, '29-memberB-notifications')
  await memberB.getByText('シフトの割当が解除されました', { exact: true }).first().click()
  await expect(memberB, '解除通知のリンク先も自分のシフト').toHaveURL(/\/my\/shift$/, { timeout: 60_000 })
  await expect(memberB.getByRole('heading', { name: 'マイシフト' })).toBeVisible()
})
