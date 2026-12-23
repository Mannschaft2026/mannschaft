/**
 * メンテナンス予定のモード（読み取り専用／完全メンテナンス）— 実機 E2E
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 初期値のまま作成でき、一覧に「読み取り専用」で出て、再読込後も残る
 *   - 完全メンテナンスでも作成でき、一覧に出る
 *   - 編集ダイアログは登録済みのモードを選んだ状態で開き、変えて更新すると一覧に反映される
 *   - 不正なモードを API に直接送ると 400・ADMIN_009
 *   - ロール横断: 一般ユーザー・チーム ADMIN・未ログインは URL 直打ちで入れず、API での作成も拒否される
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/admin-maintenance-mode.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { BE, PASSWORD, button, denyDirectAccess, loginAsOperator, messages, open, shot } from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(300_000)

const SCHEDULES = `${BE}/api/v1/system-admin/maintenance-schedules`
const w = messages('ja', 'admin_platform').maintenance!
const b = button('ja')
const [READ_ONLY, MAINTENANCE] = ['読み取り専用', '完全メンテナンス']

type Schedule = { id: number; title: string; mode: string }

const body = (title: string, mode: string) => ({
  title, message: title, mode, startsAt: '2099-01-01T10:00:00', endsAt: '2099-01-01T12:00:00',
})
const rowOf = (page: Page, title: string) => page.locator('main tbody tr', { hasText: title })
const expectMode = (page: Page, title: string, label: string) =>
  expect(rowOf(page, title).getByRole('cell', { name: label, exact: true })).toBeVisible({ timeout: 30_000 })

/** 画面の作成ダイアログで予定を作る。modeLabel を省くと、モードは初期値のまま触らない。 */
async function createOnScreen(page: Page, title: string, modeLabel?: string): Promise<Schedule> {
  await page.getByRole('button', { name: w.create_new!, exact: true }).click()
  const dialog = page.getByRole('dialog', { name: w.dialog_create_title! })
  await expect(dialog.locator('.p-select-label')).toHaveText(READ_ONLY)
  await dialog.locator('input:not([type="datetime-local"])').fill(title)
  await dialog.locator('textarea').fill(title)
  await dialog.locator('input[type="datetime-local"]').nth(0).fill('2099-01-01T10:00')
  await dialog.locator('input[type="datetime-local"]').nth(1).fill('2099-01-01T12:00')
  if (modeLabel) {
    await dialog.locator('.p-select').click()
    await expect(page.getByRole('option')).toHaveText([READ_ONLY, MAINTENANCE])
    await page.getByRole('option', { name: modeLabel, exact: true }).click()
  }
  const [created] = await Promise.all([
    page.waitForResponse((r) => r.url().endsWith('/maintenance-schedules') && r.request().method() === 'POST'),
    dialog.getByRole('button', { name: b.create!, exact: true }).click(),
  ])
  expect(created.status()).toBe(201)
  await expect(dialog).toBeHidden()
  return ((await created.json()) as { data: Schedule }).data
}

test('SYSTEM_ADMIN: 画面で両方のモードの予定を作り、一覧・再読込・編集で保たれる', async ({ page }, info) => {
  await loginAsOperator(page)
  const prefix = `mode-${Date.now().toString(36)}`
  const [first, second] = [`${prefix}-a`, `${prefix}-b`]
  try {
    await open(page, '/admin/maintenance', 'ja')

    // (a) 初期値のまま作成し、再読込しても残る
    expect((await createOnScreen(page, first)).mode).toBe('READ_ONLY')
    await expectMode(page, first, READ_ONLY)
    await page.reload({ waitUntil: 'domcontentloaded' })
    await expectMode(page, first, READ_ONLY)

    // (b) 完全メンテナンスを選んで作成する
    await open(page, '/admin/maintenance', 'ja')
    expect((await createOnScreen(page, second, MAINTENANCE)).mode).toBe('MAINTENANCE')
    await expectMode(page, second, MAINTENANCE)
    await shot(page, info, 'maintenance-mode-list')

    // (c) 編集は登録済みのモードで開き、変えて更新すると一覧に反映される
    await rowOf(page, second).locator('button:has(.pi-pencil)').click()
    const dialog = page.getByRole('dialog', { name: w.dialog_edit_title! })
    await expect(dialog.locator('.p-select-label')).toHaveText(MAINTENANCE)
    await shot(page, info, 'maintenance-mode-edit')
    await dialog.locator('.p-select').click()
    await page.getByRole('option', { name: READ_ONLY, exact: true }).click()
    const [updated] = await Promise.all([
      page.waitForResponse((r) => /\/maintenance-schedules\/\d+$/.test(r.url()) && r.request().method() === 'PUT'),
      dialog.getByRole('button', { name: b.update!, exact: true }).click(),
    ])
    expect(updated.status()).toBe(200)
    await expect(dialog).toBeHidden()
    await expectMode(page, second, READ_ONLY)

    // (d) 不正なモードは、状態の競合（409）ではなく入力の誤り（400）になる
    const invalid = await page.request.post(SCHEDULES, { data: body(`${prefix}-invalid`, 'PARTIAL') })
    expect(invalid.status()).toBe(400)
    expect(((await invalid.json()) as { error: { code: string } }).error.code).toBe('ADMIN_009')
  } finally {
    // 途中で失敗しても残さないよう、この実行で作った題名の予定をすべて消す
    const listed = await page.request.get(SCHEDULES)
    expect(listed.status()).toBe(200)
    const mine = ((await listed.json()) as { data: Schedule[] }).data.filter(({ title }) => title.startsWith(prefix))
    const statuses: number[] = []
    for (const { id } of mine) statuses.push((await page.request.delete(`${SCHEDULES}/${id}`)).status())
    expect(statuses).toEqual(mine.map(() => 204))
  }
})

denyDirectAccess({ '/admin/maintenance': w.title! })

for (const [role, email, status] of [
  ['一般ユーザー', 'e2e-user@test.mannschaft.local', 403],
  ['チーム ADMIN', 'e2e-dummy-1@test.mannschaft.local', 403],
  ['未ログイン', null, 401],
] as const) {
  test(`${role}: API でも予定を作れない（${status}）`, async ({ page }) => {
    if (email) await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: BE })
    const response = await page.request.post(SCHEDULES, { data: body('mode-denied', 'READ_ONLY') })
    expect(response.status()).toBe(status)
  })
}
