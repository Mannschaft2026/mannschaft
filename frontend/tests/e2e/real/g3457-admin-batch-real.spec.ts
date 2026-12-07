import { expect, test, type Browser, type BrowserContext, type Page } from '@playwright/test'
import { apiAs, gotoAndHydrate, responseOf } from './helpers/n1p1-world'
import {
  archiveCompletedThrough,
  batchFailureErrorReportCount,
  buildBatchWorld,
  completedNotificationCount,
  errorReportNotificationId,
  failureNotificationId,
  insertLegacyCompletedFixture,
  insertOrdinaryNotificationFixture,
  installDeterministicFailureFixture,
  notificationExists,
  notificationPriority,
  notificationUnread,
  openAs,
  removeBatchWorld,
  removeDeterministicFailureFixture,
  requireDedicatedBatchWorld,
  unreadCountFromApi,
  latestBatchFailureErrorReportId,
  waitlistCleanupLockReleased,
  type BatchWorld,
} from './helpers/cmp-260910-1608-batch-world'

/**
 * CMP-260910-1608: バッチ成功は管理画面の実行履歴だけに残し、失敗だけを HIGH 業務通知にする。
 * すべて専用DBの fixture で行い、共有 g3457-notify / WSL / 稼働DB には接続しない。
 */
test.describe.configure({ mode: 'serial' })
test.setTimeout(300_000)

let world: BatchWorld
const sessions: BrowserContext[] = []
let actualFailureNotificationId = 0
let actualFailureTitle = ''
let errorReportCriticalNotificationId = 0

async function pageOf(browser: Browser, actor: BatchWorld['sysAdmin']): Promise<Page> {
  const session = await openAs(browser, actor)
  sessions.push(session.context)
  return session.page
}

async function openBatches(page: Page): Promise<void> {
  const listed = responseOf(page, /\/api\/v1\/system-admin\/batch$/)
  await gotoAndHydrate(page, '/system-admin/batches')
  expect((await listed).status(), 'SYSTEM_ADMIN の一覧取得').toBe(200)
}

test.beforeAll(async () => {
  requireDedicatedBatchWorld()
  world = await buildBatchWorld()
})

test.afterAll(async () => {
  for (const context of sessions) await context.close()
  if (world) await removeBatchWorld(world)
})

test('ADM-G7-0: 定期 chat-scheduled-message-dispatch の新規 SUCCESS は BATCH_COMPLETED を配送しない', async ({
  browser,
}) => {
  const endpoint = 'chat-scheduled-message-dispatch'
  const page = await pageOf(browser, world.sysAdmin)
  await openBatches(page)
  await expect
    .poll(
      async () =>
        (await apiAs(world.sysAdmin, 'GET', `/api/v1/system-admin/batch/${endpoint}/status`)).body
          .data.lastJobLog?.status,
      { timeout: 150_000 },
    )
    .toBe('SUCCESS')
  const logId = Number(
    (await apiAs(world.sysAdmin, 'GET', `/api/v1/system-admin/batch/${endpoint}/status`)).body.data
      .lastJobLog.id,
  )
  expect(completedNotificationCount(logId), '定期成功は BATCH_COMPLETED を配送しない').toBe(0)
})

test('ADM-G7-1: SYSTEM_ADMIN の成功実行は管理画面の履歴 SUCCESS に残り、成功業務通知は作られない', async ({
  browser,
}) => {
  const name = 'reservation-waitlist-cleanup'
  const page = await pageOf(browser, world.sysAdmin)
  await openBatches(page)
  const beforeUnread = await unreadCountFromApi(world.sysAdmin)
  const beforeCompleted = Number(
    (await apiAs(world.sysAdmin, 'GET', `/api/v1/system-admin/batch/${name}/status`)).body.data
      .lastJobLog?.id ?? 0,
  )
  const trigger = page.waitForResponse(
    (r) =>
      r.request().method() === 'POST' &&
      new URL(r.url()).pathname === `/api/v1/system-admin/batch/${name}/trigger`,
  )
  await page.locator(`[data-test="run-sync-${name}"]`).click()
  const triggerRes = await trigger
  expect(triggerRes.status(), '同期実行').toBe(200)
  // 同期 POST が返す jobLogId を、今回の実行を特定する正とする
  const jobLogId = Number((await triggerRes.json()).data.jobLogId)
  expect(jobLogId, 'trigger 応答の jobLogId').toBeGreaterThan(0)
  await expect
    .poll(
      async () =>
        (await apiAs(world.sysAdmin, 'GET', `/api/v1/system-admin/batch/${name}/status`)).body.data
          .lastJobLog?.status,
    )
    .toBe('SUCCESS')
  const detail = page.waitForResponse(
    (r) =>
      r.request().method() === 'GET' &&
      new URL(r.url()).pathname === `/api/v1/system-admin/batch/${name}/status`,
  )
  await page.locator(`[data-test="detail-${name}"]`).click()
  expect((await detail).status(), '詳細は status/latest log を読む').toBe(200)
  await expect(page.getByRole('dialog')).toContainText('成功')
  await expect(page.getByRole('dialog')).toContainText(name)
  expect(await unreadCountFromApi(world.sysAdmin), '成功で未読業務通知を増やさない').toBe(
    beforeUnread,
  )
  const latest = Number(
    (await apiAs(world.sysAdmin, 'GET', `/api/v1/system-admin/batch/${name}/status`)).body.data
      .lastJobLog.id,
  )
  expect(latest, '今回の実行履歴').toBeGreaterThan(beforeCompleted)
  // CMP-261202-1953: 成功は通知しない代わりに、詳細ダイアログの実行履歴（ページング API）で今回の実行をさかのぼれる
  const history = (await apiAs(world.sysAdmin, 'GET', `/api/v1/system-admin/batch/${name}/history?page=0&size=20`)).body
  expect(latest, '最新ログは trigger 応答の jobLogId').toBe(jobLogId)
  expect(history.data[0].id, '履歴の先頭は今回の実行（jobLogId）').toBe(jobLogId)
  expect(history.data[0].status).toBe('SUCCESS')
  const successRow = page.locator(`[data-testid="batch-history-row"][data-job-log-id="${jobLogId}"]`)
  await expect(successRow).toBeVisible({ timeout: 30_000 })
  await expect(successRow).toContainText('成功')
  await gotoAndHydrate(page, '/notifications')
  await expect(page.getByText(`バッチ完了: ${name}`)).toHaveCount(0)
})

test('ADM-G7-2: 専用 fixture の失敗は管理画面 FAILED と HIGH 業務通知で観測できる', async ({
  browser,
}) => {
  const endpoint = 'reservation-waitlist-cleanup'
  const beforeReports = batchFailureErrorReportCount()
  const page = await pageOf(browser, world.sysAdmin)
  await openBatches(page)
  await expect.poll(waitlistCleanupLockReleased, { timeout: 60_000 }).toBe(true)
  const fixture = installDeterministicFailureFixture(world)
  try {
    const trigger = page.waitForResponse(
      (r) =>
        r.request().method() === 'POST' &&
        new URL(r.url()).pathname === `/api/v1/system-admin/batch/${endpoint}/trigger`,
    )
    await page.locator(`[data-test="run-sync-${endpoint}"]`).click()
    const triggerRes = await trigger
    expect(triggerRes.status(), '専用 fixture による同期失敗').toBe(500)
    const jobLogId = Number((await triggerRes.json()).data.jobLogId)
    expect(jobLogId, 'trigger 応答の jobLogId').toBeGreaterThan(0)
    await expect
      .poll(
        async () =>
          (await apiAs(world.sysAdmin, 'GET', `/api/v1/system-admin/batch/${endpoint}/status`)).body
            .data.lastJobLog?.status,
        { timeout: 60_000 },
      )
      .toBe('FAILED')
    const logId = jobLogId
    await expect
      .poll(() => failureNotificationId(world.sysAdmin.id, logId), { timeout: 60_000 })
      .toBeGreaterThan(0)
    actualFailureNotificationId = failureNotificationId(world.sysAdmin.id, logId)
    actualFailureTitle = `バッチ失敗: ${endpoint}`
    expect(notificationPriority(actualFailureNotificationId), 'onFailed 実配送の優先度').toBe(
      'HIGH',
    )
    await expect
      .poll(batchFailureErrorReportCount, { timeout: 60_000 })
      .toBeGreaterThan(beforeReports)
    const reportId = latestBatchFailureErrorReportId()
    await expect
      .poll(() => errorReportNotificationId(world.sysAdmin.id, reportId), { timeout: 60_000 })
      .toBeGreaterThan(0)
    errorReportCriticalNotificationId = errorReportNotificationId(world.sysAdmin.id, reportId)
    const detail = page.waitForResponse(
      (r) =>
        r.request().method() === 'GET' &&
        new URL(r.url()).pathname === `/api/v1/system-admin/batch/${endpoint}/status`,
    )
    await page.locator(`[data-test="detail-${endpoint}"]`).click()
    expect((await detail).status(), '失敗履歴の詳細取得').toBe(200)
    await expect(page.getByRole('dialog')).toContainText('失敗')
    await gotoAndHydrate(page, '/notifications')
    await expect(page.getByText(`バッチ失敗: ${endpoint}`)).toBeVisible()
    expect(notificationUnread(actualFailureNotificationId), 'BATCH_FAILED は未読').toBe(true)
    // CMP-261202-1953: 通知クリックで実在する画面（/system-admin/batches?job=<名前>）へ遷移し、該当ジョブの詳細（履歴の失敗）に到達する
    await page.locator(`[data-notification-id="${actualFailureNotificationId}"]`).click()
    await expect(page).toHaveURL(new RegExp(`/system-admin/batches\\?job=${endpoint}`), { timeout: 30_000 })
    await expect(page.getByRole('dialog')).toContainText(endpoint, { timeout: 30_000 })
    const failedRow = page.locator(`[data-testid="batch-history-row"][data-job-log-id="${jobLogId}"]`)
    await expect(failedRow).toBeVisible({ timeout: 60_000 })
    await expect(failedRow).toContainText('失敗')
  } finally {
    removeDeterministicFailureFixture(fixture)
  }
})

test('ADM-G7-3: 成功通知だけを CLI 退避し、画面と未読数から消える。失敗 HIGH は残る', async ({
  browser,
}) => {
  const completed = insertLegacyCompletedFixture(
    world.sysAdmin.id,
    `cmp-260910-archive-${Date.now().toString(36)}`,
  )
  const ordinary = insertOrdinaryNotificationFixture(world.sysAdmin.id)
  const page = await pageOf(browser, world.sysAdmin)
  const before = await unreadCountFromApi(world.sysAdmin)
  expect(actualFailureNotificationId, '前ケースの実配送失敗通知').toBeGreaterThan(0)
  expect(errorReportCriticalNotificationId, 'F12.5 HIGH 通知の収束').toBeGreaterThan(0)
  await gotoAndHydrate(page, '/notifications')
  await expect(page.getByText(completed.title)).toBeVisible()
  await expect(page.getByText(actualFailureTitle)).toBeVisible()
  await expect(page.getByText(ordinary.title)).toBeVisible()
  archiveCompletedThrough(completed.id)
  expect(notificationExists(completed.id), '成功通知本体は退避済み').toBe(false)
  expect(
    notificationExists(actualFailureNotificationId),
    '実配送された HIGH 失敗通知はCLI対象外',
  ).toBe(true)
  expect(notificationExists(ordinary.id), '通常通知はCLI対象外').toBe(true)
  expect(notificationExists(errorReportCriticalNotificationId), 'F12.5 HIGH 通知はCLI対象外').toBe(
    true,
  )
  await gotoAndHydrate(page, '/notifications')
  await expect(page.getByText(completed.title)).toHaveCount(0)
  await expect(page.getByText(actualFailureTitle)).toBeVisible()
  await expect(page.getByText(ordinary.title)).toBeVisible()
  expect(await unreadCountFromApi(world.sysAdmin), '成功通知1件分だけ未読が減る').toBe(before - 1)
})

test('ADM-G7-4: 一般 MEMBER と別組織 ADMIN は system-admin の画面・APIとも拒否される', async ({
  browser,
}) => {
  for (const actor of [world.member, world.otherOrgAdmin]) {
    const page = await pageOf(browser, actor)
    const status = await apiAs(actor, 'GET', '/api/v1/system-admin/batch')
    expect(status.status, `${actor.label} の system-admin API`).toBe(403)
    const trigger = await apiAs(
      actor,
      'POST',
      '/api/v1/system-admin/batch/reservation-waitlist-cleanup/trigger?sync=true',
    )
    expect([401, 403, 404], `${actor.label} の直接POST拒否`).toContain(trigger.status)
    await gotoAndHydrate(page, '/system-admin/batches')
    await expect(
      page.locator('[data-test="batch-table"]'),
      `${actor.label} に一覧を出さない`,
    ).toHaveCount(0)
  }
})
