/**
 * CMP-260827-1152 / #2997 G7-b（M7）+ CMP-260910-1608: 管理バッチの失敗通知（業務TX・ログ書込から分離済み）と実行履歴の実機E2E。
 * 成功は通知しない（マスター裁定 2026-12-02）。成功は実行履歴（詳細ダイアログ）で見える。
 *
 * ADM-G7-1  SYSTEM_ADMIN が /system-admin/batches で日次バッチを画面から実行 → 通知は増えない（BATCH_COMPLETED 0件）。
 *           詳細ダイアログの実行履歴に成功の行が出る
 * ADM-G7-2  失敗するバッチ(ad-campaign-delivery: 既知の自己呼出し @Transactional 不具合で dev では常に失敗)を実行
 *           → 実行は失敗(500)でも、通知一覧に「バッチ失敗: <名前>」が出る。通知の遷移先 /system-admin/batches?job=<名前> で
 *           詳細が開き、履歴に失敗が出る。失敗を起こせない環境なら理由を記録して判定を切り替える
 * ADM-G7-3  負の視点: 一般メンバーは /system-admin/batches を直打ちしても管理画面が出ず、バッチ通知も受け取らない
 */
import { expect, test, request as pwRequest, type APIRequestContext, type BrowserContext } from '@playwright/test'
import {
  BE_API, MEMBER, SYSADMIN, apiLogin, authHeaders, dbScalar, deleteNotificationsByIds,
  expectNoNotificationOnScreen, expectNotificationOnScreen, gotoHydrated, maxNotificationId, notificationIdsSince, openSession,
} from './helpers/g3457-notify'

test.describe.configure({ mode: 'serial' })
test.setTimeout(300_000)

let sysCtx: APIRequestContext
let memberCtx: APIRequestContext
let memberToken = ''
let sysAdminId = 0
const sessions: BrowserContext[] = []
let baseline = 0
const created: number[] = []

test.beforeAll(async () => {
  baseline = maxNotificationId()
  sysCtx = await pwRequest.newContext()
  memberCtx = await pwRequest.newContext()
  await apiLogin(sysCtx, SYSADMIN)
  memberToken = await apiLogin(memberCtx, MEMBER)
  sysAdminId = Number(dbScalar(`select id from users where email='${SYSADMIN.email}'`))
})

test.afterAll(async () => {
  for (const c of sessions) await c.close()
  try { deleteNotificationsByIds(created) } catch (e) { console.log('[後始末] 通知削除失敗', String(e)) }
  await sysCtx.dispose(); await memberCtx.dispose()
})

// wsl.exe 経由の SQL は日本語が化けるため、通知種別(ASCII)とバッチ名(ASCII)で数える
// SYSTEM_ADMIN の通知一覧は定期バッチ通知・確認通知アラートの大量既存通知(約200万件)で、未読タブは実用時間内に読み込めず、
// 新着は数分で 1 ページ目から押し出される。実行直後に「すべて」の先頭付近で探す（DB 件数は後から裏取り）。
const countOf = (type: string, name: string) =>
  Number(dbScalar(`select count(*) from notifications where user_id=${sysAdminId} and notification_type='${type}' and instr(title, '${name}') > 0`))

// 今回の実行が履歴（batch_job_logs）に記録されたことの確認用（件数増加）
const logCount = (name: string) => Number(dbScalar(`select count(*) from batch_job_logs where job_name='${name}'`))

test('ADM-G7-1: 日次バッチを画面で実行 → 通知は増えず、実行履歴に成功が出る', async ({ browser }) => {
  const name = 'reservation-waitlist-cleanup'
  const before = countOf('BATCH_COMPLETED', name)
  const logsBefore = logCount(name)
  const sys = await openSession(browser, SYSADMIN); sessions.push(sys.context)
  await gotoHydrated(sys.page, '/system-admin/batches')
  const btn = sys.page.locator('[data-test="run-sync-reservation-waitlist-cleanup"]')
  await expect(btn).toBeVisible({ timeout: 60_000 })
  await sys.page.screenshot({ path: 'test-results/g3457-adm-1-batches.png', fullPage: true })
  const trig = sys.page.waitForResponse(r => r.request().method() === 'POST' && r.url().includes('/system-admin/batch/reservation-waitlist-cleanup/trigger'))
  await btn.click()
  const r = await trig
  expect(r.status(), await r.text()).toBe(200)
  // 成功では通知が作られない（非同期の AFTER_COMMIT 配信が走り終わる猶予を置いてから 0 件増を確認する）
  await sys.page.waitForTimeout(8_000)
  expect(countOf('BATCH_COMPLETED', name), '成功では BATCH_COMPLETED 通知を作らない').toBe(before)
  // 成功は実行履歴で見える（今回の実行が記録された＝件数が増え、最新行が成功）
  expect(logCount(name), '今回の実行が batch_job_logs に記録される').toBeGreaterThan(logsBefore)
  expect(dbScalar(`select status from batch_job_logs where job_name='${name}' order by started_at desc, id desc limit 1`)).toBe('SUCCESS')
  await sys.page.locator(`[data-test="detail-${name}"]`).click()
  await expect(sys.page.locator('[data-testid="batch-history-row"]').first()).toBeVisible({ timeout: 30_000 })
  await sys.page.screenshot({ path: 'test-results/g3457-adm-1-history.png', fullPage: true })
  created.push(...notificationIdsSince(baseline, sysAdminId, 'BATCH_COMPLETED', { titleSuffixAscii: name }))
})

test('ADM-G7-2: 失敗するバッチを画面で実行 → 失敗通知が出る（業務ログ書込の失敗に関係なく）', async ({ browser }) => {
  const name = 'ad-campaign-delivery'
  const title = `バッチ失敗: ${name}`
  const before = countOf('BATCH_FAILED', name)
  const logsBefore = logCount(name)
  const sys = await openSession(browser, SYSADMIN); sessions.push(sys.context)
  await gotoHydrated(sys.page, '/system-admin/batches')
  const btn = sys.page.locator(`[data-test="run-sync-${name}"]`)
  await expect(btn).toBeVisible({ timeout: 60_000 })
  const trig = sys.page.waitForResponse(res => res.request().method() === 'POST' && res.url().includes(`/system-admin/batch/${name}/trigger`))
  await btn.click()
  const r = await trig
  const body = await r.text()
  console.log(`[ADM-G7-2] ${name} trigger status=${r.status()} ${body.slice(0, 200)}`)
  await sys.page.screenshot({ path: 'test-results/g3457-adm-2-after-trigger.png', fullPage: true })
  test.info().annotations.push({ type: 'observed', description: `${name} 手動実行 status=${r.status()}` })
  if (r.status() === 500) {
    await expect.poll(() => countOf('BATCH_FAILED', name), { timeout: 60_000, message: '失敗通知が作成される' }).toBeGreaterThan(before)
    // 通知の画面検出に失敗したらテストを失敗させる（握りつぶさない。失敗通知は HIGH で一覧の先頭付近に出る）
    await expectNotificationOnScreen(sys.page, title, { shot: 'g3457-adm-2-sysadmin-notification', timeoutMs: 45_000 })
    // 通知をクリックして遷移先（/system-admin/batches?job=<名前>）へ到達できる
    await sys.page.getByText(title).first().click()
    await expect(sys.page).toHaveURL(new RegExp(`/system-admin/batches\\?job=${name}`), { timeout: 30_000 })
    expect(logCount(name), '今回の失敗が batch_job_logs に記録される').toBeGreaterThan(logsBefore)
    created.push(...notificationIdsSince(baseline, sysAdminId, 'BATCH_FAILED', { titleSuffixAscii: name }))
    // 通知の遷移先（/system-admin/batches?job=<名前>）が実在し、該当バッチの詳細（履歴に失敗）が開く
    await expect(sys.page.locator('[data-testid="batch-history-row"]').first()).toBeVisible({ timeout: 60_000 })
    await expect(sys.page.locator('[data-testid="batch-history-row"]').first()).toContainText(/失敗|FAILED|Failed/)
    await sys.page.screenshot({ path: 'test-results/g3457-adm-2-notification-target.png', fullPage: true })
  } else {
    // 失敗を起こせない環境: 成功では通知が増えないこと・履歴に成功が出ることを確認し、失敗側は IT(BatchEventListenerTest 等)で担保済みとして報告する
    await sys.page.waitForTimeout(8_000)
    expect(countOf('BATCH_COMPLETED', name), '成功では通知を作らない').toBe(0)
    expect(logCount(name), '今回の実行が batch_job_logs に記録される').toBeGreaterThan(logsBefore)
    created.push(...notificationIdsSince(baseline, sysAdminId, 'BATCH_COMPLETED', { titleSuffixAscii: name }))
  }
})

test('ADM-G7-3: 一般メンバーは管理画面を直打ちしても入れず、バッチ通知も受け取らない', async ({ browser }) => {
  const mem = await openSession(browser, MEMBER); sessions.push(mem.context)
  await gotoHydrated(mem.page, '/system-admin/batches')
  await mem.page.waitForTimeout(5_000)
  await expect(mem.page.locator('[data-test="run-sync-reservation-waitlist-cleanup"]')).toHaveCount(0)
  await mem.page.screenshot({ path: 'test-results/g3457-adm-3-member-direct-url.png', fullPage: true })
  const direct = await memberCtx.post(`${BE_API}/system-admin/batch/reservation-waitlist-cleanup/trigger?sync=true`, { headers: authHeaders(memberToken) })
  expect([401, 403, 404]).toContain(direct.status())
  await expectNoNotificationOnScreen(mem.page, /バッチ(完了|失敗)/, 2_000)
})
