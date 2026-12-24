/**
 * 管理画面の季節壁紙・ストレージプラン・消費税・テンプレートの i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 6言語それぞれで、4画面の見出し・一覧・ダイアログが訳で出る。ja 以外に日本語の文言が残らず、
 *     どの言語でも未解決のキーが出ない
 *   - 壁紙を画面で作成・プレビュー・削除し、通知が訳で出る
 *   - ロール横断: 一般ユーザー・チーム ADMIN・未ログインは URL 直打ちで入れない
 *
 * 次は i18n とは別の既存の不具合で画面から動かせないため、文言を単体テスト（catalog-i18n.spec.ts）で確かめる。
 *   - ストレージプラン・消費税: 画面が呼ぶ API が BE に無い（一覧の取得から失敗する）
 *   - テンプレート: 作成に必須の項目を画面が送らず、一覧も取得しない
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
/** 1×1 の PNG。画面は画像を data URL にして送り、BE は500文字までしか受け付けない。 */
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
      await dialog.getByPlaceholder(w.template_slug_placeholder!, { exact: true }).fill('i18n')
      await dialog.locator('input[type="file"]').setInputFiles({
        name: 'a.png', mimeType: 'image/png', buffer: Buffer.from(PNG, 'base64'),
      })
      await expect(dialog.getByAltText(w.preview!, { exact: true })).toBeVisible()
      await expectTranslated(page, dialog, lang)
      await dialog.locator('.p-select').click()
      await expect(page.getByRole('option')).toHaveText([w.category_seasonal!, w.category_event!, w.category_limited!])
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
      for (const label of [w.category!, w.slug!, w.sort_order!, w.state!]) {
        await expect(preview.getByText(`${label}:`, { exact: true })).toBeVisible()
      }
      await expectTranslated(page, preview, lang)
      await shot(page, info, `wallpaper-preview-${lang}`)
      await page.keyboard.press('Escape')
      await expect(preview).toBeHidden()
      await card.locator('button:has(.pi-trash)').click()
      await toast(page, w.deleted!)
      await expect(card).toHaveCount(0)
      wallpaperId = undefined

      const s = m.storage_plans!
      await open(page, '/admin/storage-plans', lang)
      await heading(page, s.title!)
      for (const failed of [s.load_failed!, s.usage_load_failed!]) await toast(page, failed)
      await expect(page.getByRole('tab')).toHaveText([s.tab_plans!, s.tab_usage!])
      await expect(page.getByText(s.empty!, { exact: true })).toBeVisible({ timeout: 60_000 })
      await expectTranslated(page, 'main', lang)
      await checkDialog(page, s.create_new!, s.dialog_create_title!, b.cancel!, lang, () => shot(page, info, `storage-dialog-${lang}`))
      await shot(page, info, `storage-${lang}`)
      await page.getByRole('tab', { name: s.tab_usage!, exact: true }).click()
      await expect(page.getByText(s.usage_empty!, { exact: true })).toBeVisible()
      await expectTranslated(page, 'main', lang)

      const x = m.tax_settings!
      await open(page, '/admin/tax-settings', lang)
      await heading(page, x.title!)
      await expect(page.getByTestId('tax-settings-error-state')).toBeVisible({ timeout: 60_000 })
      await expectTranslated(page, 'main', lang)
      await checkDialog(page, x.add!, x.add!, b.cancel!, lang, () => shot(page, info, `tax-dialog-${lang}`))

      const p = m.templates!
      await open(page, '/admin/templates', lang)
      await heading(page, p.title!)
      await expect(page.getByText(p.empty!, { exact: true })).toBeVisible({ timeout: 60_000 })
      await expectTranslated(page, 'main', lang)
      await shot(page, info, `templates-${lang}`)
      await checkDialog(page, p.create_new!, p.dialog_title!, b.cancel!, lang, () => shot(page, info, `templates-dialog-${lang}`))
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
  '/admin/tax-settings': ja.tax_settings!.title!,
  '/admin/templates': ja.templates!.title!,
})
