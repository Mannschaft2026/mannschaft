/**
 * 運営のテンプレート管理画面 — 実機 E2E（CMP-261224-1648）
 *
 * API モックなし。対象操作（作成・編集・有効切替・削除）はすべて画面から行い、
 * API はログイン・後始末だけに使う。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-261224-1648-admin-templates.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Page } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import { BE, denyDirectAccess, loginAsOperator, messages, open, shot } from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(180_000)

const m = messages('ja', 'admin_catalog').templates!
const API = `${BE}/api/v1/system-admin/templates`

const row = (page: Page, slug: string) =>
  page.locator('main tbody tr').filter({ has: page.getByRole('cell', { name: slug, exact: true }) })
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })

async function fillCreate(page: Page, name: string, slug: string) {
  await page.getByTestId('template-create').click()
  await page.getByTestId('template-name').fill(name)
  await page.getByTestId('template-slug').fill(slug)
}

test('SYSTEM_ADMIN: メニューから入り、作成・重複・編集・無効化・削除ができ、再読込しても残る', async ({ page }, info) => {
  const slug = `e2e-${Date.now().toString(36)}`
  const name = `実機確認 ${slug}`
  await loginAsOperator(page)
  try {
    await page.goto('/system-admin', { waitUntil: 'domcontentloaded' })
    await waitForHydration(page)
    await page.locator('main a[href="/admin/templates"]').first().click()
    await expect(page.getByRole('heading', { name: m.title!, exact: true })).toBeVisible({ timeout: 60_000 })
    // 初期データの一覧が出る（以前は常に空だった）
    await expect(page.locator('main tbody tr:not(.p-datatable-empty-message)')).not.toHaveCount(0)
    await shot(page, info, 'list')

    // 形式に合わないスラッグでは作成できない
    await fillCreate(page, name, 'Bad Slug')
    await expect(page.getByTestId('template-submit')).toBeDisabled()
    await page.getByTestId('template-slug').fill(slug)
    await page.locator('#template-description').fill('説明の文')
    await page.locator('#template-category').fill('sports')
    await page.getByRole('dialog').locator('.p-multiselect').click()
    await page.locator('.p-multiselect-option').first().click()
    await page.locator('.p-multiselect-option').nth(1).click()
    await page.keyboard.press('Escape')
    await shot(page, info, 'create')
    await page.getByTestId('template-submit').click()
    await toast(page, m.created!)
    await expect(row(page, slug).getByRole('cell').nth(3)).toHaveText('2')

    // 同じスラッグは専用の文言で断り、入力は消さない
    await fillCreate(page, `${name} 2`, slug)
    await page.getByTestId('template-submit').click()
    await toast(page, m.slug_duplicate!)
    await expect(page.getByTestId('template-slug')).toHaveValue(slug)
    await page.getByRole('dialog').getByRole('button', { name: 'キャンセル', exact: true }).click()

    // 何も変えずに保存しても、モジュール・説明・カテゴリが落ちない
    await row(page, slug).locator('[data-testid^="template-edit-"]').click()
    await expect(page.getByTestId('template-slug')).toBeDisabled()
    await page.getByTestId('template-name').fill(`${name} 改`)
    await page.getByTestId('template-submit').click()
    await toast(page, m.updated!)
    await open(page, '/admin/templates', 'ja')
    await expect(row(page, slug).getByRole('cell').first()).toHaveText(`${name} 改`, { timeout: 60_000 })
    await expect(row(page, slug).getByRole('cell').nth(2)).toHaveText('sports')
    await expect(row(page, slug).getByRole('cell').nth(3)).toHaveText('2')
    await row(page, slug).locator('[data-testid^="template-edit-"]').click()
    await expect(page.locator('#template-description')).toHaveValue('説明の文')
    await page.keyboard.press('Escape')

    // 無効にしても一覧に残り、戻せる
    await row(page, slug).getByRole('switch').click()
    await toast(page, m.deactivated!)
    await open(page, '/admin/templates', 'ja')
    await expect(row(page, slug).getByText(m.status_inactive!, { exact: true })).toBeVisible({ timeout: 60_000 })
    await expect(row(page, slug).getByRole('switch')).not.toBeChecked()
    await row(page, slug).getByRole('switch').click()
    await toast(page, m.activated!)
    await expect(row(page, slug).getByText(m.status_active!, { exact: true })).toBeVisible()

    // 削除は確認を挟む
    await row(page, slug).locator('[data-testid^="template-delete-"]').click()
    const confirm = page.getByRole('dialog', { name: m.delete_title! })
    await confirm.getByRole('button', { name: 'キャンセル', exact: true }).click()
    await expect(row(page, slug)).toHaveCount(1)
    await row(page, slug).locator('[data-testid^="template-delete-"]').click()
    await shot(page, info, 'delete')
    await page.getByTestId('template-delete-confirm').click()
    await toast(page, m.deleted!)
    await expect(row(page, slug)).toHaveCount(0)

    // 削除済みのスラッグも使えない（以前は 500）
    await fillCreate(page, name, slug)
    const posted = page.waitForResponse((r) => r.url() === API && r.request().method() === 'POST')
    await page.getByTestId('template-submit').click()
    expect((await posted).status()).toBe(409)
  } finally {
    const list = (await (await page.request.get(API)).json()) as { data: { id: number; slug: string }[] }
    const left = list.data.find((t) => t.slug === slug)
    if (left) expect.soft((await page.request.delete(`${API}/${left.id}`)).ok()).toBe(true)
  }
})

test('SYSTEM_ADMIN: スマホの幅でも、モジュールの多いテンプレートの編集ダイアログが画面に収まる', async ({ browser }, info) => {
  const context = await browser.newContext({
    storageState: { cookies: [], origins: [] }, viewport: { width: 360, height: 800 }, isMobile: true, hasTouch: true,
  })
  const page = await context.newPage()
  try {
    await loginAsOperator(page)
    await open(page, '/admin/templates', 'ja')
    await expect(row(page, 'sports')).toBeVisible({ timeout: 60_000 })
    await shot(page, info, 'mobile-list')
    await row(page, 'sports').locator('[data-testid^="template-edit-"]').tap()
    const dialog = page.getByRole('dialog', { name: m.dialog_edit_title! })
    await expect(dialog.locator('.p-chip')).not.toHaveCount(0)
    await page.waitForTimeout(500)
    await shot(page, info, 'mobile-edit')
    for (const target of [dialog, page.getByTestId('template-submit'), page.getByTestId('template-name')]) {
      const box = (await target.boundingBox())!
      expect(box.x).toBeGreaterThanOrEqual(0)
      expect(box.x + box.width).toBeLessThanOrEqual(360)
    }
  } finally {
    await context.close()
  }
})

denyDirectAccess({ '/admin/templates': m.title! })
