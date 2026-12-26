/**
 * システム管理ダッシュボード（/system-admin）の i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - SYSTEM_ADMIN が開いたとき、見出し・件数・一覧・再読み込みのツールチップが6言語それぞれで訳で出る。
 *     ja 以外に日本語が残らず、どの言語でも未解決のキーが出ない
 *   - 「すべて表示」とエラーの行から、それぞれの画面へ進める
 *   - ロール横断: 一般ユーザー・チーム ADMIN・未ログインは URL 直打ちで入れない
 *
 * 管理メニュー（SystemAdminQuickLinks）は見出しの直書きが残っているため、日本語が残らないことの確認から除く。
 * 申請・再審査の行とバッチの失敗・実行中は、単体テスト（dashboard-i18n.spec.ts）で確かめる。
 * 前提: 定期バッチが1件以上動いた後の BE で、先行リリースの閉鎖が開いている（FEATURE_EXTENDED_SCOPE_ENABLED）。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-system-admin-dashboard-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test } from '@playwright/test'
import {
  BE, LANGS, denyDirectAccess, expectTranslated, loginAsOperator, messages, open, shot, switchLanguage, type Lang,
} from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(600_000)

const PATH = '/system-admin'

test('SYSTEM_ADMIN: 6言語でダッシュボードの文言が訳で出る', async ({ page }, info) => {
  await loginAsOperator(page)
  // 頻出エラーの欄を必ず出す（同じ内容は1件に集約される）
  const report = await page.request.post(`${BE}/api/v1/error-reports`, {
    data: { errorMessage: 'i18n dashboard', pageUrl: 'http://localhost/i18n', occurredAt: new Date().toISOString().slice(0, 19) },
  })
  expect(report.ok(), `エラーの送信 ${report.status()}`).toBe(true)
  let current: Lang = 'ja'
  const main = page.getByRole('main').last()
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const m = messages(lang, 'system_admin_dashboard')
      const [head, moderation, errors, batch, panel] = [m.page!, m.moderation!, m.errors!, m.batch!, m.pending!]
      await open(page, PATH, lang)
      await expect(page.getByRole('heading', { name: head.title!, exact: true })).toBeVisible({ timeout: 60_000 })
      await expect(main.locator('h2').getByText(moderation.title!, { exact: true })).toBeVisible({ timeout: 60_000 })
      await expect(main.locator('h2').getByText(errors.title!, { exact: true })).toBeVisible()
      // 件数のカードとパネルの見出しの2か所
      for (const label of [head.re_reviews!, head.unflag_requests!]) await expect(main.getByText(label, { exact: true })).toHaveCount(2)
      for (const label of [
        head.description!, head.re_reviews_empty!, head.unflag_requests_empty!, moderation.pending_reports!, moderation.appeals!,
        moderation.escalated!, moderation.active_violations!, moderation.flagged_users!, errors.new!, errors.investigating!,
        errors.reopened!, errors.today!, batch.title!,
      ]) await expect(main.getByText(label, { exact: true }).first()).toBeVisible()
      await expect(main).toContainText(new RegExp(errors.top_errors!.replace('{count}', '\\d+')))
      // バッチの記録が1件以上あり、状態が訳で出ている
      const status = messages(lang, 'system_admin_batch', 'systemAdmin').batches!.status as unknown as Record<string, string>
      await expect(main.locator('div').filter({ has: page.getByText(batch.title!, { exact: true }) }).last().locator('..')
        .getByText(status.success!, { exact: true }).first()).toBeVisible()
      await expect(main.getByRole('link', { name: panel.show_all!, exact: true })).toHaveCount(2)
      const sections = main.locator('section:not(:has(.pi-th-large))')
      expect(await sections.count()).toBeGreaterThanOrEqual(3)
      for (const region of [
        page.getByRole('heading', { name: head.title!, exact: true }).locator('..'),
        main.locator('.lg\\:grid-cols-3').last(),
        ...(await sections.all()),
      ]) await expectTranslated(page, region, lang)
      await expect(main).not.toContainText(/system_admin_dashboard\.|systemAdmin\./)
      await shot(page, info, `${lang}-top`)
      await main.getByText(batch.title!, { exact: true }).scrollIntoViewIfNeeded()
      await shot(page, info, `${lang}-bottom`)
      await expect(async () => {
        await page.mouse.move(0, 0)
        await main.locator('button:has(.pi-refresh)').first().hover()
        await expect(page.locator('.p-tooltip')).toHaveText(head.reload!, { timeout: 2_000 })
      }).toPass({ timeout: 30_000 })
    }
    const ja = messages('ja', 'system_admin_dashboard')
    await switchLanguage(page, current, 'ja')
    current = 'ja'
    await open(page, PATH, 'ja')
    await main.getByRole('link', { name: ja.pending!.show_all!, exact: true }).first().click()
    await page.waitForURL(/\/admin\/moderation/, { timeout: 60_000 })
    await open(page, PATH, 'ja')
    await main.locator('a[href$="/system-admin/error-reports"]').filter({ hasText: /\d件/ }).first().click()
    await page.waitForURL(/\/system-admin\/error-reports/, { timeout: 60_000 })
  } finally {
    await switchLanguage(page, current, 'ja')
  }
})

denyDirectAccess({ [PATH]: messages('ja', 'system_admin_dashboard').page!.title! })
