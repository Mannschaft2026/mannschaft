/**
 * 通知設定に出る通知の種類の名前が、日本語以外の画面で日本語のまま出ない — 実機 E2E（CMP-260905-2214）
 *
 * 名前はサーバーが返す。API モックなし。言語は最後に元へ戻す。
 */
import { expect, test } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { BE, LANGS, open, PASSWORD, shot, switchLanguage, TEAM_ADMIN, type Lang } from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })

test('通知の種類の名前が、日本語以外の5言語で日本語のまま出ない', async ({ page }, info) => {
  test.setTimeout(600_000)
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD })
  const me = (await (await page.request.get(`${BE}/api/v1/users/me`)).json()) as { data: { locale: Lang | null } }
  const original = me.data.locale ?? 'ja'
  let current: Lang = original
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      await open(page, '/settings/notifications', lang)
      const names = page.locator('main span.text-sm.font-medium')
      await expect.poll(() => names.count(), { timeout: 60_000 }).toBeGreaterThan(40)
      const texts = await names.allInnerTexts()
      expect(texts.filter((x) => /^[A-Z_.]+$/.test(x) || x.includes('notification.')), `${lang}: 内部名`).toEqual([])
      if (lang !== 'ja') expect(texts.filter((x) => /[ぁ-ゖァ-ヶ]/.test(x)), `${lang}: 日本語`).toEqual([])
      await shot(page, info, `notification-types-${lang}`)
    }
  } finally {
    await switchLanguage(page, current, original)
  }
})
