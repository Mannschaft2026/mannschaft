import { expect, test, type Browser, type BrowserContext, type Page } from '@playwright/test'
import { apiAs, gotoAndHydrate, responseOf } from './helpers/n1p1-world'
import {
  archiveCompletedThrough,
  buildBatchWorld,
  insertBatchFixture,
  notificationExists,
  notificationPriority,
  openAs,
  removeBatchWorld,
  requireDedicatedBatchWorld,
  unreadCount,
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

test('ADM-G7-1: SYSTEM_ADMIN の成功実行は管理画面の履歴 SUCCESS に残り、成功業務通知は作られない', async ({
  browser,
}) => {
  const name = 'reservation-waitlist-cleanup'
  const page = await pageOf(browser, world.sysAdmin)
  await openBatches(page)
  const beforeUnread = unreadCount(world.sysAdmin.id)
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
  expect((await trigger).status(), '同期実行').toBe(200)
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
  expect(unreadCount(world.sysAdmin.id), '成功で未読業務通知を増やさない').toBe(beforeUnread)
  const latest = Number(
    (await apiAs(world.sysAdmin, 'GET', `/api/v1/system-admin/batch/${name}/status`)).body.data
      .lastJobLog.id,
  )
  expect(latest, '今回の実行履歴').toBeGreaterThan(beforeCompleted)
  await gotoAndHydrate(page, '/notifications')
  await expect(page.getByText(`バッチ完了: ${name}`)).toHaveCount(0)
})

test('ADM-G7-2: 専用 fixture の失敗は管理画面 FAILED と HIGH 業務通知で観測できる', async ({
  browser,
}) => {
  const endpoint = 'ad-campaign-delivery'
  const beforeUnread = unreadCount(world.sysAdmin.id)
  const fixture = insertBatchFixture(world.sysAdmin.id, endpoint, 'FAILED')
  expect(notificationPriority(fixture.id), '失敗業務通知の優先度').toBe('HIGH')
  const page = await pageOf(browser, world.sysAdmin)
  await openBatches(page)
  const detail = page.waitForResponse(
    (r) =>
      r.request().method() === 'GET' &&
      new URL(r.url()).pathname === `/api/v1/system-admin/batch/${endpoint}/status`,
  )
  await page.locator(`[data-test="detail-${endpoint}"]`).click()
  expect((await detail).status(), '失敗履歴の詳細取得').toBe(200)
  await expect(page.getByRole('dialog')).toContainText('失敗')
  await gotoAndHydrate(page, '/notifications')
  await expect(page.getByText(fixture.title)).toBeVisible()
  expect(unreadCount(world.sysAdmin.id), 'HIGH 通知は未読として増える').toBe(beforeUnread + 1)
})

test('ADM-G7-3: 成功通知だけを CLI 退避し、画面と未読数から消える。失敗 HIGH は残る', async ({
  browser,
}) => {
  const completed = insertBatchFixture(
    world.sysAdmin.id,
    `cmp-260910-archive-${Date.now().toString(36)}`,
    'SUCCESS',
  )
  const failed = insertBatchFixture(
    world.sysAdmin.id,
    `cmp-260910-keep-failed-${Date.now().toString(36)}`,
    'FAILED',
  )
  const page = await pageOf(browser, world.sysAdmin)
  const before = unreadCount(world.sysAdmin.id)
  await gotoAndHydrate(page, '/notifications')
  await expect(page.getByText(completed.title)).toBeVisible()
  await expect(page.getByText(failed.title)).toBeVisible()
  archiveCompletedThrough(completed.id)
  expect(notificationExists(completed.id), '成功通知本体は退避済み').toBe(false)
  expect(notificationExists(failed.id), 'HIGH 失敗通知はCLI対象外').toBe(true)
  await gotoAndHydrate(page, '/notifications')
  await expect(page.getByText(completed.title)).toHaveCount(0)
  await expect(page.getByText(failed.title)).toBeVisible()
  expect(unreadCount(world.sysAdmin.id), '成功通知1件分だけ未読が減る').toBe(before - 1)
})

test('ADM-G7-4: 一般 MEMBER と別組織 ADMIN は system-admin の画面・APIとも拒否される', async ({
  browser,
}) => {
  for (const actor of [world.member, world.otherOrgAdmin]) {
    const page = await pageOf(browser, actor)
    const status = await apiAs(actor, 'GET', '/api/v1/system-admin/batch')
    expect(status.status, `${actor.label} の system-admin API`).toBe(403)
    await gotoAndHydrate(page, '/system-admin/batches')
    await expect(
      page.locator('[data-test="batch-table"]'),
      `${actor.label} に一覧を出さない`,
    ).toHaveCount(0)
  }
})
