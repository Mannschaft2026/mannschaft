/**
 * 管理画面の広告・集客4画面の i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 6言語それぞれで、4画面の見出し・一覧・ダイアログが訳で出る。ja 以外に日本語の文言が残らず、
 *     どの言語でも未解決のキー（admin_ads.…）が出ない
 *   - アフィリエイト設定の作成・切替・プレビュー・削除を画面だけで行い、通知が訳で出る
 *   - ロール横断: 一般ユーザー・チーム ADMIN・未ログインは URL 直打ちで入れない
 * 言語の切替は「設定 > 言語とタイムゾーン」で行う（ログイン中はアカウント言語が正のため）。最後に ja へ戻す。
 *
 * 割引キャンペーンは BE に一覧 API が無く、取得失敗の通知と空の一覧が出るのが現状の挙動。ここでは文言だけを見る。
 *
 * 前提: 検証環境で FEATURE_PROMOTION_ENABLED と FEATURE_EXTENDED_SCOPE_ENABLED が両方とも開いていること
 *   （閉じていると、どのロールでも閉鎖表示になる）。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-admin-ads-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test } from '@playwright/test'
import {
  BE, LANGS, button, denyDirectAccess, expectTranslated, loginAsOperator, messages, open, shot, switchLanguage, type Lang,
} from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(600_000)

const AFFILIATE_API = '/api/v1/system-admin/affiliate-configs'

test('SYSTEM_ADMIN: 6言語で4画面とダイアログの文言が訳で出る', async ({ page }, info) => {
  await loginAsOperator(page)
  let current: Lang = 'ja'
  let createdId: number | null = null
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const m = messages(lang, 'admin_ads')
      const b = button(lang)

      for (const [path, ns] of [
        ['/admin/advertiser-accounts', 'advertiser_accounts'],
        ['/admin/ad-credit-limit-requests', 'credit_limit_requests'],
      ] as const) {
        await open(page, path, lang)
        await expect(page.getByRole('heading', { name: m[ns]!.title!, exact: true })).toBeVisible({ timeout: 60_000 })
        await expect(page.getByRole('columnheader', { name: m[ns]!.column_created_at!, exact: true })).toBeVisible()
        await expectTranslated(page, 'main', lang)
        await page.locator('main .p-select').first().click()
        await expect(page.getByRole('option', { name: m[ns]!.status_pending!, exact: true })).toBeVisible()
        await expectTranslated(page, '.p-select-overlay', lang)
        await shot(page, info, `${ns}-${lang}`)
      }

      await open(page, '/admin/campaigns', lang)
      const c = m.discount_campaigns!
      await expect(page.getByRole('heading', { name: c.title!, exact: true })).toBeVisible({ timeout: 60_000 })
      await expect(page.getByText(c.empty!, { exact: true })).toBeVisible()
      await expectTranslated(page, 'main', lang)
      await page.getByRole('button', { name: c.create_new!, exact: true }).click()
      const campaignDialog = page.getByRole('dialog', { name: c.create_dialog_title! })
      await expect(campaignDialog).toBeVisible()
      await expectTranslated(page, '.p-dialog', lang)
      await shot(page, info, `campaigns-${lang}`)
      await campaignDialog.getByRole('button', { name: b.cancel!, exact: true }).click()
      await page.getByRole('tab', { name: c.tab_coupons!, exact: true }).click()
      await expect(page.getByText(c.select_campaign!, { exact: true })).toBeVisible()

      // アフィリエイト設定: 作成 → 切替 → プレビュー → 削除を画面だけで行う
      const a = m.affiliate_settings!
      const tag = `i18n-${lang}-${Date.now().toString(36)}`
      await open(page, '/admin/affiliate-settings', lang)
      await expect(page.getByRole('heading', { name: a.title!, exact: true })).toBeVisible({ timeout: 60_000 })
      await page.getByRole('button', { name: a.create_new!, exact: true }).click()
      const dialog = page.getByRole('dialog', { name: a.dialog_create_title! })
      await expect(dialog).toBeVisible()
      await expectTranslated(page, '.p-dialog', lang)
      await dialog.getByPlaceholder(a.tag_id_placeholder!).fill(tag)
      await shot(page, info, `affiliate-dialog-${lang}`)
      const [createResponse] = await Promise.all([
        page.waitForResponse((r) => r.url().endsWith(AFFILIATE_API) && r.request().method() === 'POST'),
        dialog.getByRole('button', { name: b.create!, exact: true }).click(),
      ])
      createdId = ((await createResponse.json()) as { data: { id: number } }).data.id
      await expect(page.getByText(a.created!, { exact: true })).toBeVisible({ timeout: 30_000 })
      const card = page.locator('main .rounded-lg', { hasText: tag }).last()
      await expect(card).toContainText(a.placement_dashboard_tile!)
      // 一覧には運用者が保存した説明文（日本語の初期データを含む）が並ぶため、自分が作ったカードだけを見る
      await expectTranslated(page, card, lang)
      // 作成直後は有効なので、1回目は無効化、2回目は有効化の通知になる
      for (const message of [a.disabled!, a.enabled!]) {
        await card.getByRole('switch').click()
        await expect(page.getByText(message.replace('{tag}', tag), { exact: true })).toBeVisible({ timeout: 30_000 })
      }
      await card.locator('button:has(.pi-eye)').click()
      await expect(page.getByRole('dialog', { name: a.preview_title! })).toContainText(a.no_image!)
      await expectTranslated(page, '.p-dialog', lang)
      await page.keyboard.press('Escape')
      await shot(page, info, `affiliate-${lang}`)
      await card.locator('button:has(.pi-trash)').click()
      await expect(page.getByText(a.deleted!, { exact: true })).toBeVisible({ timeout: 30_000 })
      await expect(page.getByText(tag, { exact: true })).toHaveCount(0)
      createdId = null
    }
  } finally {
    // 画面から消す前に失敗したときも、自分が作った設定を検証環境に残さない
    if (createdId !== null) {
      const removed = await page.request.delete(`${BE}${AFFILIATE_API}/${createdId}`)
      expect(removed.status()).toBe(204)
    }
    await switchLanguage(page, current, 'ja')
  }
})

const ja = messages('ja', 'admin_ads')
denyDirectAccess({
  '/admin/advertiser-accounts': ja.advertiser_accounts!.title!,
  '/admin/ad-credit-limit-requests': ja.credit_limit_requests!.title!,
  '/admin/affiliate-settings': ja.affiliate_settings!.title!,
  '/admin/campaigns': ja.discount_campaigns!.title!,
})
