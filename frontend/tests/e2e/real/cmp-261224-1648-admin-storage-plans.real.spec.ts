/**
 * 運営のストレージプラン管理画面 — 実機 E2E（CMP-261224-1648）
 *
 * API モックなし。対象操作（名前と容量の編集・使用状況の絞り込み）は画面から行い、
 * API はログイン・後始末だけに使う。閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED を開けるため、専用の BE・DB でだけ流す。
 * 使用状況は BE の応答と画面を突き合わせる（件数は環境のデータ次第）。
 */
import { expect, test, type Page } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import { BE, denyDirectAccess, loginAsOperator, messages, open, setExtendedScope, shot } from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(180_000)

const m = messages('ja', 'admin_catalog').storage_plans!
const API = `${BE}/api/v1/system-admin/storage-plans`
type Plan = { id: number; name: string; scopeLevel: string; includedBytes: number }

const plans = async (page: Page) => ((await (await page.request.get(API)).json()) as { data: Plan[] }).data
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })

test('SYSTEM_ADMIN: 名前だけ・容量の変更ができ、容量は確認を挟み、再読込しても残る', async ({ page }, info) => {
  await loginAsOperator(page)
  await setExtendedScope(page, true)
  const before = (await plans(page)).find((p) => p.scopeLevel === 'PERSONAL')!
  const row = page.locator('main tbody tr').filter({ has: page.getByTestId(`plan-edit-${before.id}`) })
  try {
    await page.goto('/system-admin', { waitUntil: 'domcontentloaded' })
    await waitForHydration(page)
    await page.locator('main a[href="/admin/storage-plans"]').first().click()
    await expect(page.getByRole('heading', { name: m.title!, exact: true })).toBeVisible({ timeout: 60_000 })
    await expect(row).toContainText(before.name)
    await shot(page, info, 'plans')

    // 名前だけの変更は確認なし。容量は 1 バイトも変わらない
    const edit = page.getByTestId(`plan-edit-${before.id}`)
    await edit.click()
    await page.getByTestId('plan-name').fill(`${before.name} 改`)
    await page.getByTestId('plan-submit').click()
    await toast(page, m.updated!)
    await expect(row).toContainText(`${before.name} 改`)
    expect((await plans(page)).find((p) => p.id === before.id)!.includedBytes).toBe(before.includedBytes)

    // 容量: 増やす → 確認でやめる → 変わらない → もう一度 → 反映
    const capacity = page.locator('#plan-capacity')
    const setCapacity = async (value: string, unit: string) => {
      await edit.click()
      await capacity.fill(value)
      await capacity.press('Tab')
      await page.getByTestId('plan-unit').click()
      await page.getByRole('option', { name: unit, exact: true }).click()
      await page.getByTestId('plan-submit').click()
    }
    const confirm = page.getByRole('alertdialog', { name: m.confirm_title! })
    await setCapacity('7', 'TB')
    await expect(confirm).toContainText('7 TB')
    await expect(confirm).not.toContainText(m.confirm_decrease!)
    await shot(page, info, 'confirm-increase')
    await confirm.locator('.p-confirmdialog-reject-button').click()
    expect((await plans(page)).find((p) => p.id === before.id)!.includedBytes).toBe(before.includedBytes)
    await page.getByTestId('plan-submit').click()
    await confirm.locator('.p-confirmdialog-accept-button').click()
    await toast(page, m.updated!)
    await open(page, '/admin/storage-plans', 'ja')
    await expect(row).toContainText('7 TB', { timeout: 60_000 })

    // 減らすときは影響を知らせる
    await setCapacity('1', 'MB')
    await expect(confirm).toContainText(m.confirm_decrease!)
    await shot(page, info, 'confirm-decrease')
    await confirm.locator('.p-confirmdialog-reject-button').click()

    // 古い画面から名前だけ直しても、他のタブで変えた容量を戻さない
    await open(page, '/admin/storage-plans', 'ja')
    await expect(row).toContainText('7 TB', { timeout: 60_000 })
    const other = await page.context().newPage()
    await open(other, '/admin/storage-plans', 'ja')
    await other.getByTestId(`plan-edit-${before.id}`).click()
    await other.locator('#plan-capacity').fill('8')
    await other.locator('#plan-capacity').press('Tab')
    await other.getByTestId('plan-submit').click()
    await other.locator('.p-confirmdialog-accept-button').click()
    await toast(other, m.updated!)
    await other.close()
    await edit.click()
    await page.getByTestId('plan-name').fill('古い画面からの改名')
    await page.getByTestId('plan-submit').click()
    await toast(page, m.update_conflict!)
    await expect(row).toContainText('8 TB')
    await expect(row).not.toContainText('古い画面からの改名')

    // 使用状況: 種別で絞り込むと、BE へその条件で問い合わせ、応答と同じ行数が出る
    await open(page, '/admin/storage-plans', 'ja')
    await page.getByRole('tab', { name: m.tab_usage!, exact: true }).click()
    await expect(page.getByText(m.usage_note!, { exact: true })).toBeVisible()
    await expect(page.getByTestId('usage-scope')).toContainText(m.filter_all!)
    const answered = page.waitForResponse((r) => r.url().includes('/storage-usage') && r.url().includes('scopeType=TEAM'))
    await page.getByTestId('usage-scope').click()
    await page.getByRole('option', { name: m.scope_TEAM!, exact: true }).click()
    const res = await answered
    expect(res.status()).toBe(200)
    const rows = ((await res.json()) as { data: { scopeType: string }[] }).data
    expect(rows.every((r) => r.scopeType === 'TEAM')).toBe(true)
    const shown = page.getByRole('tabpanel').locator('tbody tr:not(.p-datatable-empty-message)')
    await expect(shown).toHaveCount(rows.length)
    await shot(page, info, 'usage')
  } finally {
    const now = (await plans(page)).find((p) => p.id === before.id)!
    const back = await page.request.put(`${API}/${before.id}`, {
      data: {
        name: before.name,
        includedBytes: before.includedBytes,
        expectedName: now.name,
        expectedIncludedBytes: now.includedBytes,
      },
    })
    expect.soft(back.ok(), 'プランを元に戻す').toBe(true)
  }
})

denyDirectAccess({ '/admin/storage-plans': m.title! })
