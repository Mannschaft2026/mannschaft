/**
 * CMP-261230-2247 AC-19: タイムラインダイジェストの自動生成設定を画面から保存できる（実機・実 DB）。
 *
 * 使い捨てチームの ADMIN が、未設定の状態でダイアログを開き、ON で保存して読み直し、
 * OFF で保存して読み直す。DB を直接読まず、画面だけで往復を確かめる。
 */
import {
  expect,
  test,
  request as pwRequest,
  type APIRequestContext,
  type BrowserContext,
  type Locator,
  type Page,
} from '@playwright/test'
import {
  BE_API,
  OWNER,
  apiLogin,
  authHeaders,
  deleteTeam,
  gotoHydrated,
  openSession,
} from './helpers/g3457-notify'

test.setTimeout(420_000)

let ownerCtx: APIRequestContext
let ownerToken = ''
let slug = ''
let session: BrowserContext | undefined

test.beforeAll(async () => {
  ownerCtx = await pwRequest.newContext()
  ownerToken = await apiLogin(ownerCtx, OWNER)
  const res = await ownerCtx.post(`${BE_API}/teams`, {
    headers: authHeaders(ownerToken),
    data: { name: `CMP2247_digest_${Date.now()}` },
  })
  expect(res.ok(), await res.text()).toBe(true)
  slug = ((await res.json()).data as { slug: string }).slug
})

test.afterAll(async () => {
  await session?.close()
  if (slug) await deleteTeam(ownerCtx, ownerToken, slug)
  await ownerCtx.dispose()
})

const field = (dialog: Locator, name: string) => dialog.getByTestId(`digest-config-${name}`)

/** 画面を読み直して設定ダイアログを開き、設定の取得が終わるまで待つ。 */
async function openConfigDialog(page: Page, expectedStatus: number): Promise<Locator> {
  await gotoHydrated(page, `/teams/${slug}/timeline-digest`)
  const loaded = page.waitForResponse(
    (r) => r.request().method() === 'GET' && r.url().includes('/api/v1/timeline-digest/config'),
  )
  await page.getByRole('button', { name: '設定', exact: true }).click()
  expect((await loaded).status()).toBe(expectedStatus)
  const dialog = page.getByRole('dialog', { name: 'ダイジェスト設定' })
  await expect(field(dialog, 'save')).toBeEnabled()
  return dialog
}

async function choose(page: Page, select: Locator, option: string) {
  await select.click()
  await page.getByRole('option', { name: option, exact: true }).click()
}

async function save(page: Page, dialog: Locator) {
  const saved = page.waitForResponse(
    (r) => r.request().method() === 'PUT' && r.url().includes('/api/v1/timeline-digest/config'),
  )
  await field(dialog, 'save').click()
  expect((await saved).ok()).toBe(true)
  await expect(page.getByText('設定を保存しました').first()).toBeVisible()
}

async function expectSchedule(dialog: Locator, enabled: boolean) {
  await expect(field(dialog, 'enabled').getByRole('switch')).toBeChecked({ checked: enabled })
  await expect(field(dialog, 'schedule-type')).toContainText('毎週')
  await expect(field(dialog, 'day-of-week')).toContainText('水曜日')
  await expect(field(dialog, 'time')).toHaveValue('21:15')
  await expect(field(dialog, 'timezone')).toContainText('Asia/Tokyo')
}

test('AC-19 自動生成設定を ON で保存して読み直し、OFF にしても曜日・時刻・TZ が残る', async ({
  browser,
}) => {
  const owner = await openSession(browser, OWNER)
  session = owner.context
  const page = owner.page

  // 初めて開く（未設定 404 はエラー扱いしない）
  let dialog = await openConfigDialog(page, 404)
  await expect(page.locator('.p-toast-message-error')).toHaveCount(0)
  await expect(field(dialog, 'load-error')).toHaveCount(0)
  await expect(field(dialog, 'enabled').getByRole('switch')).not.toBeChecked()

  await choose(page, field(dialog, 'schedule-type'), '毎週')
  await choose(page, field(dialog, 'day-of-week'), '水曜日')
  await field(dialog, 'time').fill('21:15')
  await expect(field(dialog, 'timezone')).toContainText('Asia/Tokyo')
  await field(dialog, 'enabled').click()
  await save(page, dialog)

  dialog = await openConfigDialog(page, 200)
  await expectSchedule(dialog, true)

  await field(dialog, 'enabled').click()
  await save(page, dialog)

  dialog = await openConfigDialog(page, 200)
  await expectSchedule(dialog, false)
})
