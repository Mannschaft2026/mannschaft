/**
 * 管理画面の季節壁紙・ストレージプラン・テンプレートの i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 6言語それぞれで、3画面の見出し・一覧・ダイアログが訳で出る。ja 以外に日本語の文言が残らず、
 *     どの言語でも未解決のキーが出ない
 *   - 壁紙を画面で作成・プレビュー・削除し、通知が訳で出る
 *   - ロール横断: 一般ユーザー・チーム ADMIN・未ログインは URL 直打ちで入れない
 *
 * 壁紙の画面は先行リリースの範囲外なので、閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED を開にし、
 * R2 互換のストレージ（画面から直接 PUT する）を立てた環境で実行する。
 *
 * テンプレートの一覧の行は DB の値（名前・カテゴリ）なので、訳の確認は見出し行とダイアログに絞る。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-admin-catalog-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Page } from '@playwright/test'
import {
  BE, LANGS, button, denyDirectAccess, expectTranslated, loginAsOperator, messages, open, shot, switchLanguage, type Lang,
} from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(600_000)

const WALLPAPERS = `${BE}/api/v1/system-admin/template-wallpapers`
/** 1×1 の PNG。 */
const PNG = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=='

const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
const heading = (page: Page, name: string) =>
  expect(page.getByRole('heading', { name, exact: true })).toBeVisible({ timeout: 60_000 })

/** 作成ダイアログを開き、文言を確かめて閉じる。 */
async function checkDialog(page: Page, opener: string, title: string, cancel: string, lang: Lang, capture: () => Promise<void>) {
  await page.getByRole('button', { name: opener, exact: true }).click()
  const dialog = page.getByRole('dialog', { name: title })
  await expect(dialog.getByRole('button', { name: cancel, exact: true })).toBeVisible()
  await expectTranslated(page, dialog, lang)
  await capture()
  await dialog.getByRole('button', { name: cancel, exact: true }).click()
  await expect(dialog).toBeHidden()
}

test('SYSTEM_ADMIN: 6言語で4画面とダイアログの文言が訳で出る', async ({ page }, info) => {
  await loginAsOperator(page)
  let current: Lang = 'ja'
  let wallpaperId: number | undefined
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const m = messages(lang, 'admin_catalog')
      const b = button(lang)

      // 壁紙: 作成 → プレビュー → 削除
      const w = m.seasonal_wallpapers!
      const name = `i18n-${lang}-${Date.now().toString(36)}`
      await open(page, '/admin/seasonal-wallpapers', lang)
      await heading(page, w.title!)
      await page.getByRole('button', { name: w.create_new!, exact: true }).click()
      const dialog = page.getByRole('dialog', { name: w.dialog_title! })
      await dialog.getByPlaceholder(w.name_placeholder!, { exact: true }).fill(name)
      await dialog.getByTestId('wallpaper-slug').click()
      await page.getByRole('option', { name: w.slug_common!, exact: true }).click()
      await dialog.locator('input[type="file"]').setInputFiles({
        name: 'a.png', mimeType: 'image/png', buffer: Buffer.from(PNG, 'base64'),
      })
      await expect(dialog.getByAltText(w.preview!, { exact: true })).toBeVisible()
      await expectTranslated(page, dialog, lang)
      await dialog.getByTestId('wallpaper-category-select').click()
      await expect(page.getByRole('option')).toHaveText([w.category_default!, w.category_seasonal!, w.category_fun!])
      await page.keyboard.press('Escape')
      await expect(page.getByRole('option')).toHaveCount(0)
      await shot(page, info, `wallpaper-dialog-${lang}`)
      const posted = page.waitForResponse((r) => r.url() === WALLPAPERS && r.request().method() === 'POST')
      await dialog.getByRole('button', { name: b.create!, exact: true }).click()
      wallpaperId = ((await (await posted).json()) as { data: { id: number } }).data.id
      await toast(page, w.created!)
      const card = page.locator('main .grid > div', { hasText: name })
      await expect(card.getByText(w.published!, { exact: true })).toBeVisible()
      await expect(card.getByText(w.order_value!.replace('{order}', '0'), { exact: true })).toBeVisible()
      await expectTranslated(page, card, lang)
      await shot(page, info, `wallpapers-${lang}`)
      await card.locator('button:has(.pi-eye)').click()
      const preview = page.getByRole('dialog', { name })
      for (const label of [w.category!, w.template_slug!, w.sort_order!, w.state!]) {
        await expect(preview.getByText(`${label}:`, { exact: true })).toBeVisible()
      }
      await expectTranslated(page, preview, lang)
      await shot(page, info, `wallpaper-preview-${lang}`)
      await page.keyboard.press('Escape')
      await expect(preview).toBeHidden()
      await card.locator('button:has(.pi-trash)').click()
      const confirm = page.getByRole('alertdialog', { name: w.delete_confirm_header! })
      await expectTranslated(page, confirm.locator('.p-confirmdialog-message'), lang)
      await confirm.locator('.p-confirmdialog-accept-button').click()
      await toast(page, w.deleted!)
      await expect(card).toHaveCount(0)
      wallpaperId = undefined

      const s = m.storage_plans!
      await open(page, '/admin/storage-plans', lang)
      await heading(page, s.title!)
      await expect(page.getByRole('tab')).toHaveText([s.tab_plans!, s.tab_usage!])
      // 初期プランは V9.069 が 3 件入れる
      await expect(page.locator('main tbody tr')).not.toHaveCount(0, { timeout: 60_000 })
      for (const header of [s.name!, s.column_scope!, s.column_free_quota!, s.column_default!]) {
        await expect(page.getByRole('columnheader', { name: header, exact: true })).toBeVisible()
      }
      await page.locator('[data-testid^="plan-edit-"]').first().click()
      const edit = page.getByRole('dialog', { name: s.dialog_edit_title! })
      await expect(edit).toBeVisible()
      await shot(page, info, `storage-dialog-${lang}`)
      await edit.getByRole('button', { name: b.cancel!, exact: true }).click()
      await expect(edit).toBeHidden()
      await shot(page, info, `storage-${lang}`)
      await page.getByRole('tab', { name: s.tab_usage!, exact: true }).click()
      await expect(page.getByText(s.usage_note!, { exact: true })).toBeVisible()
      await expect(page.getByText(s.over_only!, { exact: true })).toBeVisible()

      const p = m.templates!
      await open(page, '/admin/templates', lang)
      await heading(page, p.title!)
      await expect(page.getByRole('cell', { name: 'sports', exact: true }).first()).toBeVisible({ timeout: 60_000 })
      await expectTranslated(page, 'main thead', lang)
      await shot(page, info, `templates-${lang}`)
      await checkDialog(page, p.create_new!, p.dialog_create_title!, b.cancel!, lang, () => shot(page, info, `templates-dialog-${lang}`))
    }
  } finally {
    // 片付けの失敗で元の失敗を隠さないよう、戻せなかったものは最後に知らせる
    const removed = wallpaperId === undefined ? undefined : await page.request.delete(`${WALLPAPERS}/${wallpaperId}`)
    await switchLanguage(page, current, 'ja')
    expect.soft(removed?.ok() ?? true, '作成した壁紙の削除').toBe(true)
  }
})

const ja = messages('ja', 'admin_catalog')
denyDirectAccess({
  '/admin/seasonal-wallpapers': ja.seasonal_wallpapers!.title!,
  '/admin/storage-plans': ja.storage_plans!.title!,
  '/admin/templates': ja.templates!.title!,
})
