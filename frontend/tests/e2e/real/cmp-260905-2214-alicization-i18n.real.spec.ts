/**
 * アリシゼーション（住民による探索）で見つけた、長い訳と狭い画面での崩れと訳の漏れ（CMP-260905-2214）。
 * 直す前: 通知の種類の名前が幅14pxの縦書きになり、スイッチが画面の外へ出て、広告主 ID の欄は幅44pxだった。
 */
import { expect, test } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { BE, open, PASSWORD, shot, switchLanguage, TEAM_ADMIN, type Lang } from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] }, viewport: { width: 360, height: 800 } })

test('ドイツ語・幅360pxで、通知設定と広告設定が崩れず、ログイン履歴が訳される', async ({ page }, info) => {
  test.setTimeout(300_000)
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD })
  const me = (await (await page.request.get(`${BE}/api/v1/users/me`)).json()) as { data: { locale: Lang | null } }
  const from = me.data.locale ?? 'ja'
  await switchLanguage(page, from, 'de')
  try {
    await open(page, '/settings/notifications', 'de')
    const toggles = page.locator('.p-toggleswitch')
    await expect(toggles.nth(5)).toBeVisible({ timeout: 60_000 })
    const boxes = await toggles.evaluateAll((els) => els.map((el) => el.getBoundingClientRect().right))
    expect(Math.max(...boxes)).toBeLessThanOrEqual(360 - 16)
    const names = await page.locator('span.text-sm.font-medium').evaluateAll((els) =>
      els.map((el) => ({ name: el.textContent, width: el.getBoundingClientRect().width, height: el.getBoundingClientRect().height })))
    expect(names.length).toBeGreaterThan(20)
    expect(names.filter((n) => n.height > 80)).toEqual([])
    expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)).toBe(0)
    await toggles.nth(5).scrollIntoViewIfNeeded()
    await shot(page, info, 'notifications')

    await open(page, '/settings/ad-preferences', 'de')
    const input = page.getByTestId('block-id-input')
    await expect(input).toBeVisible({ timeout: 60_000 })
    expect((await input.boundingBox())!.width).toBeGreaterThan(200)
    await input.scrollIntoViewIfNeeded()
    await shot(page, info, 'ad-preferences')

    await open(page, '/settings/account', 'de')
    const tag = page.locator('.p-tag', { hasText: 'Anmeldung' }).first()
    await expect(tag).toBeVisible({ timeout: 60_000 })
    expect((await page.locator('.p-tag').allInnerTexts()).filter((s) => /^[A-Z]+(_[A-Z]+)+$/.test(s))).toEqual([])
    await tag.scrollIntoViewIfNeeded()
    await shot(page, info, 'login-history')
  } finally {
    await switchLanguage(page, 'de', from)
  }
})
