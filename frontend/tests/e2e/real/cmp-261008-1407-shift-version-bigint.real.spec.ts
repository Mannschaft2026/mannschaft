import { mkdirSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { test } from '@playwright/test'
import type { Browser, BrowserContext, Page } from '@playwright/test'
import { apiAs, expect, gotoAndHydrate, must, openAs, sql, type Actor } from './helpers/n1p1-world'
import { buildWorld, restoreFlags, teardownWorld, type World } from './helpers/cmp2610081407-world'

/**
 * 戦役 CMP-261008-1407（PR #5835）「シフト4表の version 列 BIGINT 化＋変更依頼審査 API の version を Long 化」の実機E2E。
 *
 * 入口: /teams/{slug}/shifts/{scheduleId}/change-requests（変更依頼）と /teams/{slug}/shifts?tab=swaps（交代依頼）。
 * 対象操作（変更依頼の作成・承認・却下、交代依頼の承諾・承認）は画面のクリックで行う。
 * API を使うのは、ログイン・前提データの作成・後始末、別端末からの更新の再現、永続化の裏取り、
 * 画面から届かない攻撃（権限の無い者・他テナントの直打ち）と自動割当（画面の導線が機能フラグで閉じている）の確認だけ。
 * 版を 2^31・2^32 より上へ置くのは複製 schema 上の自作データだけを SQL で更新して行う。
 * 共有開発 DB には書かない（N1P1_MYSQL_DATABASE=mannschaft_e2e1407 の複製 schema、BE 8083 もそこを向く）。
 *
 * 実行（cd frontend。BE 8083・FE 3005）:
 *   N1P1_MYSQL_DATABASE=mannschaft_e2e1407 N1P1_VALKEY_DB=8 \
 *     npx playwright test -c playwright-cmp2610081407.config.ts
 */
const EVID_DIR = process.env.EVID_DIR || path.resolve('..', 'docs', 'evidence', 'CMP-261008-1407', 'jikki-20261217')
const results: Record<string, unknown> = {}
const INT_MAX = 2147483647
const UINT32_MAX = 4294967295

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

const crPath = (slug: string, scheduleId: number) => `/teams/${slug}/shifts/${scheduleId}/change-requests`

async function openChangeRequests(page: Page, slug: string, scheduleId: number) {
  const listP = page.waitForResponse((r) => r.request().method() === 'GET' && new URL(r.url()).pathname === '/api/v1/shifts/change-requests', { timeout: 120_000 })
  await gotoAndHydrate(page, crPath(slug, scheduleId))
  await listP
  await expect(page.getByTestId('change-request-list')).toBeVisible()
  await page.waitForTimeout(800)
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
    if (!(await btn.isVisible())) continue
    // 自動で消えたトーストのボタンを待ち続けないよう短い timeout で押す。押せずに残っているときだけ失敗にする
    try {
      await btn.click({ timeout: 3_000 })
    } catch (error) {
      if (await btn.isVisible()) throw error
    }
  }
}

const row = (page: Page, id: number) => page.getByTestId('change-request-table').locator('tr', { has: page.getByTestId(`change-request-reason-${id}`) })

/** 審査ボタン→ダイアログ→確定。PATCH の応答を返す */
async function reviewViaUi(page: Page, id: number, decision: 'approve' | 'reject', comment: string) {
  await page.getByTestId(`change-request-${decision}-${id}`).click()
  await expect(page.getByTestId('change-request-review-confirm')).toBeVisible()
  await page.getByTestId('change-request-review-comment').fill(comment)
  const p = waitMutation(page, new RegExp(`/api/v1/shifts/change-requests/${id}/review$`), 'PATCH')
  await page.getByTestId('change-request-review-confirm').click()
  return p
}

async function createRequestApi(actor: Actor, scheduleId: number, slotId: number, reason: string): Promise<number> {
  return (await must(actor, 'POST', '/api/v1/shifts/change-requests', { scheduleId, slotId, requestType: 'PRE_CONFIRM_EDIT', reason })).data.id
}

function dbRow(table: string, id: number): string {
  return sql(`SELECT CONCAT_WS('|', version, status) FROM ${table} WHERE id=${id};`)
}
function crRow(id: number): string {
  return sql(`SELECT CONCAT_WS('|', version, status, IFNULL(reviewer_id,'-'), IFNULL(review_comment,'-')) FROM shift_change_requests WHERE id=${id};`)
}

test.describe.configure({ mode: 'serial' })

test.describe('CMP-261008-1407 シフト4表の版番号 BIGINT 化と変更依頼審査の版 Long 化', () => {
  test.beforeAll(async () => {
    // 複製 schema への SQL は wsl.exe 経由の docker exec で1回数秒かかるため、前提作成は長めに待つ
    test.setTimeout(1_800_000)
    mkdirSync(EVID_DIR, { recursive: true })
    W = await buildWorld()
    results.world = { teamA: W.teamA.slug, teamB: W.teamB.slug, scheduleA: W.scheduleA, scheduleP: W.scheduleP, scheduleB: W.scheduleB }
    results.columnTypes = sql("SELECT GROUP_CONCAT(CONCAT(table_name,'=',column_type) ORDER BY table_name) FROM information_schema.columns WHERE table_schema=DATABASE() AND column_name='version' AND table_name IN ('shift_assignments','shift_assignment_runs','shift_change_requests','shift_swap_requests');")
  })

  test.afterAll(async () => {
    test.setTimeout(1_800_000)
    for (const { context } of sessions.values()) await context.close()
    const td = await teardownWorld()
    results.teardown = td
    writeFileSync(path.join(EVID_DIR, 'results.json'), JSON.stringify(results, null, 2))
    expect(td.failures).toEqual([])
    expect(td.teams).toBe(0)
    expect(td.schedules).toBe(0)
  })

  test('①-1 申請者（MEMBER）が画面から変更依頼を作成できる', async ({ browser }) => {
    const page = await sessionOf(browser, W.member)
    await openChangeRequests(page, W.teamA.slug, W.scheduleA)
    const form = page.getByTestId('change-request-form')
    await expect(form).toBeVisible()
    const created: Array<{ id: number; status: number }> = []
    for (const reason of [`承認してほしい依頼${W.member.id}`, `却下される依頼${W.member.id}`]) {
      await form.locator('textarea').fill(reason)
      const p = waitMutation(page, /\/api\/v1\/shifts\/change-requests$/, 'POST')
      await form.getByRole('button', { name: '変更を依頼する' }).click()
      const res = await p
      expect(res.status()).toBe(201)
      const id = (await res.json()).data.id as number
      created.push({ id, status: res.status() })
      await expect(page.getByTestId(`change-request-reason-${id}`)).toContainText(reason)
      await closeToasts(page)
    }
    await expect(row(page, created[0]!.id)).toContainText('申請中')
    // 申請者自身の行には審査ボタンが無い（自分の依頼は審査できない）
    await expect(page.getByTestId(`change-request-approve-${created[0]!.id}`)).toHaveCount(0)
    await shot(page, 'ac1-member-created')
    results.ac1Create = { created, dbRows: created.map((c) => crRow(c.id)) }
  })

  test('①-2 管理者（ADMIN）が画面から承認・却下できる（永続化まで）', async ({ browser }) => {
    const [r1, r2] = (results.ac1Create as { created: Array<{ id: number }> }).created.map((c) => c.id) as [number, number]
    const page = await sessionOf(browser, W.admin)
    await openChangeRequests(page, W.teamA.slug, W.scheduleA)
    await shot(page, 'ac1-admin-before')
    const ok = await reviewViaUi(page, r1, 'approve', '承認します')
    const okSent = JSON.parse(ok.request().postData() || '{}')
    const okBody = await ok.json()
    expect(ok.status()).toBe(200)
    await expect(row(page, r1)).toContainText('承認')
    await closeToasts(page)
    const ng = await reviewViaUi(page, r2, 'reject', '今回は見送ります')
    const ngBody = await ng.json()
    expect(ng.status()).toBe(200)
    await expect(row(page, r2)).toContainText('却下')
    await shot(page, 'ac1-admin-after')
    // 開き直しても保持
    await openChangeRequests(page, W.teamA.slug, W.scheduleA)
    await expect(row(page, r1)).toContainText('承認')
    await expect(row(page, r2)).toContainText('却下')
    await expect(page.getByTestId(`change-request-approve-${r1}`)).toHaveCount(0)
    results.ac1Review = { approve: { status: ok.status(), sent: okSent, returnedVersion: okBody.data.version }, reject: { status: ng.status(), returnedVersion: ngBody.data.version }, db: [crRow(r1), crRow(r2)] }
  })

  test('② 古い版で審査すると 409 と案内・再読込。OPEN のままなら最新の版で再送でき、審査済みならダイアログが閉じる', async ({ browser }) => {
    const r3 = await createRequestApi(W.member, W.scheduleA, W.slotA1, `競合する依頼A${W.member.id}`)
    const r4 = await createRequestApi(W.member, W.scheduleA, W.slotA2, `競合する依頼B${W.member.id}`)
    const page = await sessionOf(browser, W.admin)
    await openChangeRequests(page, W.teamA.slug, W.scheduleA)
    // (a) 画面を開いた後に、別の更新で版だけが進んだ（依頼は OPEN のまま）
    const before3 = crRow(r3)
    sql(`UPDATE shift_change_requests SET version=version+1 WHERE id=${r3} AND schedule_id=${W.scheduleA};`)
    const c1 = await reviewViaUi(page, r3, 'approve', '競合後に再送するコメント')
    const c1Sent = JSON.parse(c1.request().postData() || '{}')
    const c1Body = await c1.json()
    expect(c1.status()).toBe(409)
    const toast1 = await toastText(page)
    await shot(page, 'ac2-conflict-open')
    // ダイアログは開いたまま・コメントは残る
    await expect(page.getByTestId('change-request-review-confirm')).toBeVisible()
    await expect(page.getByTestId('change-request-review-comment')).toHaveValue('競合後に再送するコメント')
    await closeToasts(page)
    const p2 = waitMutation(page, new RegExp(`/api/v1/shifts/change-requests/${r3}/review$`), 'PATCH')
    await page.getByTestId('change-request-review-confirm').click()
    const c1Retry = await p2
    const c1RetrySent = JSON.parse(c1Retry.request().postData() || '{}')
    expect(c1Retry.status()).toBe(200)
    await expect(row(page, r3)).toContainText('承認')
    await closeToasts(page)
    // (b) 画面を開いたまま、別端末の管理者が先に却下した
    await openChangeRequests(page, W.teamA.slug, W.scheduleA)
    const v4 = (await must(W.admin, 'GET', `/api/v1/shifts/change-requests/${r4}`)).data.version
    await must(W.admin, 'PATCH', `/api/v1/shifts/change-requests/${r4}/review`, { decision: 'REJECTED', reviewComment: '別端末で却下', version: v4 })
    const c2 = await reviewViaUi(page, r4, 'approve', '遅れて承認')
    const c2Body = await c2.json()
    expect(c2.status()).toBe(409)
    const toast2 = await toastText(page)
    await expect(page.getByTestId('change-request-review-confirm')).toBeHidden()
    await expect(row(page, r4)).toContainText('却下')
    await shot(page, 'ac2-conflict-reviewed')
    results.ac2 = {
      openCase: { before: before3, status: c1.status(), code: c1Body?.error?.code, sentVersion: c1Sent.version, toast: toast1, retryStatus: c1Retry.status(), retrySentVersion: c1RetrySent.version, after: crRow(r3) },
      reviewedCase: { status: c2.status(), code: c2Body?.error?.code, toast: toast2, dialogClosed: true, after: crRow(r4) },
    }
  })

  test('③-1 版が 2^31・2^32 を越えた変更依頼も画面から承認・却下できる', async ({ browser }) => {
    const r5 = await createRequestApi(W.member, W.scheduleA, W.slotA1, `大きな版の依頼31${W.member.id}`)
    const r6 = await createRequestApi(W.member, W.scheduleA, W.slotA2, `大きな版の依頼32${W.member.id}`)
    const v31 = INT_MAX + 3
    const v32 = UINT32_MAX + 5
    sql(`UPDATE shift_change_requests SET version=${v31} WHERE id=${r5} AND schedule_id=${W.scheduleA};`)
    sql(`UPDATE shift_change_requests SET version=${v32} WHERE id=${r6} AND schedule_id=${W.scheduleA};`)
    const page = await sessionOf(browser, W.admin)
    await openChangeRequests(page, W.teamA.slug, W.scheduleA)
    const a = await reviewViaUi(page, r5, 'approve', '大きな版を承認')
    const aSent = JSON.parse(a.request().postData() || '{}')
    expect(a.status()).toBe(200)
    const aBody = await a.json()
    await expect(row(page, r5)).toContainText('承認')
    await closeToasts(page)
    const b = await reviewViaUi(page, r6, 'reject', '大きな版を却下')
    const bSent = JSON.parse(b.request().postData() || '{}')
    expect(b.status()).toBe(200)
    const bBody = await b.json()
    await expect(row(page, r6)).toContainText('却下')
    await shot(page, 'ac3-bigversion-change-requests')
    expect(aSent.version).toBe(v31)
    expect(bSent.version).toBe(v32)
    expect(aBody.data.version).toBe(v31 + 1)
    expect(bBody.data.version).toBe(v32 + 1)
    results.ac3ChangeRequests = {
      over2p31: { sentVersion: aSent.version, status: a.status(), returnedVersion: aBody.data.version, db: crRow(r5) },
      over2p32: { sentVersion: bSent.version, status: b.status(), returnedVersion: bBody.data.version, db: crRow(r6) },
    }
  })

  test('③-2 版が 2^32 を越えた交代依頼も画面から承諾・承認でき、割当が入れ替わる', async ({ browser }) => {
    const swap = await must(W.member, 'POST', '/api/v1/shifts/swap-requests', { slotId: W.slotP1, reason: `交代お願い${W.member.id}`, targetUserIds: [W.m2.id] })
    const swapId = swap.data.id as number
    const big = UINT32_MAX + 10
    sql(`UPDATE shift_swap_requests SET version=${big} WHERE id=${swapId} AND slot_id=${W.slotP1};`)
    const before = dbRow('shift_swap_requests', swapId)
    // 相手（m2）が画面で承諾
    const m2Page = await sessionOf(browser, W.m2)
    await gotoAndHydrate(m2Page, `/teams/${W.teamA.slug}/shifts?tab=swaps`)
    const acceptBtn = m2Page.getByTestId(`swap-accept-${swapId}`)
    await expect(acceptBtn).toBeVisible({ timeout: 60_000 })
    const accP = waitMutation(m2Page, new RegExp(`/api/v1/shifts/swap-requests/${swapId}/accept$`), 'POST')
    await acceptBtn.click()
    const acc = await accP
    expect(acc.status()).toBe(200)
    const afterAccept = dbRow('shift_swap_requests', swapId)
    await shot(m2Page, 'ac3-swap-accepted')
    // 管理者が画面で承認
    const page = await sessionOf(browser, W.admin)
    await gotoAndHydrate(page, `/teams/${W.teamA.slug}/shifts?tab=swaps`)
    const approveBtn = page.getByTestId(`swap-approve-${swapId}`)
    await expect(approveBtn).toBeVisible({ timeout: 60_000 })
    const resP = waitMutation(page, new RegExp(`/api/v1/shifts/swap-requests/${swapId}/resolve$`), 'POST')
    await approveBtn.click()
    const res = await resP
    expect(res.status()).toBe(200)
    await page.waitForTimeout(800)
    await shot(page, 'ac3-swap-approved')
    const afterApprove = dbRow('shift_swap_requests', swapId)
    const slot = (await must(W.admin, 'GET', `/api/v1/shifts/schedules/${W.scheduleP}/slots`)).data.find((s: { id: number }) => s.id === W.slotP1)
    expect(slot.assignedUserIds).toContain(W.m2.id)
    expect(slot.assignedUserIds).not.toContain(W.member.id)
    expect(Number(afterApprove.split('|')[0])).toBeGreaterThan(UINT32_MAX)
    results.ac3Swap = { swapId, before, acceptStatus: acc.status(), afterAccept, approveStatus: res.status(), afterApprove, slotAssigned: slot.assignedUserIds }
  })

  test('③-3 版が 2^32 を越えた自動割当の実行ログ・割当も更新（目視確認・確定・破棄）できる（API）', async () => {
    const out: Record<string, unknown> = {}
    // 割当の候補にするため、member・m2 が枠 a1 に出られる希望を出す（調整中なので管理者の代理入力）
    for (const u of [W.member, W.m2]) {
      const r = await apiAs(W.admin, 'POST', '/api/v1/shifts/requests/admin-input', { scheduleId: W.scheduleA, slotId: W.slotA1, slotDate: '2027-03-02', userId: u.id, preference: 'AVAILABLE' })
      out[`request${u.label}`] = r.status
    }
    const run1 = await apiAs(W.admin, 'POST', `/api/v1/shifts/schedules/${W.scheduleA}/auto-assign`, { strategy: 'GREEDY_V1' })
    out.run1 = { status: run1.status, code: run1.body?.error?.code, data: run1.body?.data && { id: run1.body.data.id, status: run1.body.data.status } }
    expect(run1.status).toBeLessThan(300)
    const runId1 = run1.body.data.id as number
    const asg1 = sql(`SELECT GROUP_CONCAT(id) FROM shift_assignments WHERE run_id=${runId1};`)
    out.run1Assignments = asg1
    const big = UINT32_MAX + 20
    sql(`UPDATE shift_assignment_runs SET version=${big} WHERE id=${runId1} AND schedule_id=${W.scheduleA};`)
    if (asg1) sql(`UPDATE shift_assignments SET version=${big} WHERE run_id=${runId1};`)
    const vr = await apiAs(W.admin, 'POST', `/api/v1/shifts/assignment-runs/${runId1}/confirm-visual-review`, { note: '目視確認済み' })
    out.visualReview = { status: vr.status, code: vr.body?.error?.code, run: dbRow('shift_assignment_runs', runId1) }
    expect(vr.status).toBe(200)
    if (asg1) {
      const sch = (await must(W.admin, 'GET', `/api/v1/shifts/schedules/${W.scheduleA}`)).data
      const cf = await apiAs(W.admin, 'POST', `/api/v1/shifts/schedules/${W.scheduleA}/auto-assign/confirm`, { runId: runId1, assignmentIds: asg1.split(',').map(Number), scheduleVersion: sch.version })
      expect(cf.status).toBe(200)
      out.confirm = { status: cf.status, code: cf.body?.error?.code, message: cf.body?.error?.message, assignments: sql(`SELECT GROUP_CONCAT(CONCAT(id,':',version,':',status)) FROM shift_assignments WHERE run_id=${runId1};`) }
    }
    // 2本目: 実行→版を上げる→破棄
    const run2 = await apiAs(W.admin, 'POST', `/api/v1/shifts/schedules/${W.scheduleA}/auto-assign`, { strategy: 'GREEDY_V1' })
    out.run2 = { status: run2.status, code: run2.body?.error?.code }
    if (run2.status < 300) {
      const runId2 = run2.body.data.id as number
      sql(`UPDATE shift_assignment_runs SET version=${big} WHERE id=${runId2} AND schedule_id=${W.scheduleA};`)
      sql(`UPDATE shift_assignments SET version=${big} WHERE run_id=${runId2};`)
      // 破棄 API は本文に runId（数値）だけを受け取る
      const rv = await apiAs(W.admin, 'DELETE', `/api/v1/shifts/schedules/${W.scheduleA}/auto-assign`, runId2)
      expect(rv.status).toBe(204)
      out.revoke = { status: rv.status, code: rv.body?.error?.code, run: dbRow('shift_assignment_runs', runId2), assignments: sql(`SELECT GROUP_CONCAT(CONCAT(id,':',version,':',status)) FROM shift_assignments WHERE run_id=${runId2};`) }
    }
    results.ac3AutoAssign = out
  })

  test('④ 権限なし（一般メンバー）・他テナントは審査できない（画面・URL 直打ち・API 直打ち）', async ({ browser }) => {
    const target = await createRequestApi(W.m2, W.scheduleA, W.slotA1, `他人の依頼${W.m2.id}`)
    const foreign = await createRequestApi(W.bMember, W.scheduleB, W.slotB1, `他テナントの依頼${W.bMember.id}`)
    const before = crRow(target)
    const beforeForeign = crRow(foreign)
    const v = (await must(W.admin, 'GET', `/api/v1/shifts/change-requests/${target}`)).data.version
    const pick = (r: { status: number; body: { error?: { code?: string; message?: string } } }) => ({ status: r.status, code: r.body?.error?.code, message: r.body?.error?.message })
    // 一般メンバー: 画面に審査ボタンが出ず、他人の依頼も一覧に出ない
    const mPage = await sessionOf(browser, W.member)
    await openChangeRequests(mPage, W.teamA.slug, W.scheduleA)
    const approveButtons = await mPage.locator('[data-testid^="change-request-approve-"]').count()
    const rejectButtons = await mPage.locator('[data-testid^="change-request-reject-"]').count()
    const targetVisible = await mPage.getByTestId(`change-request-reason-${target}`).count()
    await shot(mPage, 'ac4-member-list')
    expect(approveButtons).toBe(0)
    expect(rejectButtons).toBe(0)
    expect(targetVisible).toBe(0)
    const memberReview = pick(await apiAs(W.member, 'PATCH', `/api/v1/shifts/change-requests/${target}/review`, { decision: 'ACCEPTED', version: v }))
    const memberGet = pick(await apiAs(W.member, 'GET', `/api/v1/shifts/change-requests/${target}`))
    // 他テナントの管理者: URL 直打ち（相手チームの slug／自チームの slug＋相手のシフト表 ID）
    const bPage = await sessionOf(browser, W.bAdmin)
    await gotoAndHydrate(bPage, crPath(W.teamA.slug, W.scheduleA))
    await expect(bPage.getByText('見つかりません').first()).toBeVisible({ timeout: 60_000 })
    const leakA = await bPage.getByText(`他人の依頼${W.m2.id}`).count()
    await shot(bPage, 'ac4-other-tenant-url-teamA')
    await gotoAndHydrate(bPage, crPath(W.teamB.slug, W.scheduleA))
    await expect(bPage.getByText('見つかりません').first()).toBeVisible({ timeout: 60_000 })
    const leakB = await bPage.getByText(`他人の依頼${W.m2.id}`).count()
    await shot(bPage, 'ac4-other-tenant-url-own-slug')
    expect(leakA).toBe(0)
    expect(leakB).toBe(0)
    // 他テナントの管理者: API 直打ち（実在しない ID と比べる）
    const foreignReview = pick(await apiAs(W.bAdmin, 'PATCH', `/api/v1/shifts/change-requests/${target}/review`, { decision: 'ACCEPTED', version: v }))
    const foreignBig = pick(await apiAs(W.bAdmin, 'PATCH', `/api/v1/shifts/change-requests/${target}/review`, { decision: 'ACCEPTED', version: UINT32_MAX + 1 }))
    const foreignGet = pick(await apiAs(W.bAdmin, 'GET', `/api/v1/shifts/change-requests/${target}`))
    const foreignList = pick(await apiAs(W.bAdmin, 'GET', `/api/v1/shifts/change-requests?scheduleId=${W.scheduleA}`))
    const missingReview = pick(await apiAs(W.bAdmin, 'PATCH', '/api/v1/shifts/change-requests/999999999999/review', { decision: 'ACCEPTED', version: 0 }))
    const missingGet = pick(await apiAs(W.bAdmin, 'GET', '/api/v1/shifts/change-requests/999999999999'))
    // 逆向き: チーム A の管理者がチーム B の依頼を審査
    const fv = (await must(W.bAdmin, 'GET', `/api/v1/shifts/change-requests/${foreign}`)).data.version
    const reverseReview = pick(await apiAs(W.admin, 'PATCH', `/api/v1/shifts/change-requests/${foreign}/review`, { decision: 'REJECTED', version: fv }))
    const after = crRow(target)
    const afterForeign = crRow(foreign)
    expect([403, 404]).toContain(memberReview.status)
    expect(foreignReview.status).toBe(missingReview.status)
    expect(foreignReview.code).toBe(missingReview.code)
    expect(reverseReview.status).toBe(missingReview.status)
    expect(reverseReview.code).toBe(missingReview.code)
    expect(after).toBe(before)
    expect(afterForeign).toBe(beforeForeign)
    results.ac4 = { memberUi: { approveButtons, rejectButtons, targetVisible }, memberReview, memberGet, foreignUrl: { leakA, leakB }, foreignReview, foreignBig, foreignGet, foreignList, missingReview, missingGet, reverseReview, unchanged: { before, after, beforeForeign, afterForeign } }
  })
})

test.afterAll(() => {
  // 途中失敗でもフラグを元へ戻す（teardownWorld でも戻すが、二重でも害は無い）
  restoreFlags()
})
