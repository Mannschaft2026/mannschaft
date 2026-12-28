/**
 * 個人設定（外観・メールアドレス・ログイン履歴・プロフィール・セキュリティ・ソーシャルプロフィール）の
 * i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 6言語それぞれで、6画面の文言と通知が訳で出る。ja 以外に日本語が残らず、未解決のキーが出ない
 *   - ロール横断: 未ログインは6画面とも URL を直打ちしても入れない。一般ユーザー・別チームの利用者・SYSTEM_ADMIN は
 *     6画面とも開け、メールアドレスとプロフィールの画面には本人のメールアドレスが出る（個人設定なので権限による出し分けは無い）
 *
 * ソーシャルプロフィールの作成・削除（削除しても無効のまま行が残り、API では元に戻せない）、メールアドレスの
 * 変更の送信、画像の差し替え、全デバイスからのログアウト、失敗の通知は、検証用の利用者を変えてしまうため単体テスト（settings-i18n.spec.ts）で確かめる。
 * @ハンドルの入力欄（UserHandleInput）は別の PR（#6571）で i18n 化するため、日本語が残らないことの確認から除く。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-settings-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Locator, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import {
  BE, LANGS, OPERATOR, PASSWORD, TEAM_ADMIN, button, expectTranslated as expectNoJapanese, messages, open, shot,
  switchLanguage, type Lang,
} from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.describe.configure({ mode: 'serial' })
test.setTimeout(600_000)

type Texts = Record<string, Record<string, string>>
const VISIBILITY = `${BE}/api/v1/users/me/follow-list-visibility`
const TITLES: Record<string, string> = {
  '/settings/appearance': '外観設定', '/settings/email': 'メールアドレス変更', '/settings/login-history': 'ログイン履歴',
  '/settings/profile': 'プロフィール設定', '/settings/security': 'セキュリティ', '/settings/social-profiles': 'ソーシャルプロフィール',
}
const PATHS = Object.keys(TITLES)

async function expectTranslated(page: Page, target: Locator, lang: Lang, names: string[] = []) {
  await expectNoJapanese(page, target, lang, names)
  await expect(target).not.toContainText(/settings(_pages)?\.[a-z_]+\./)
}
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
const named = (scope: Page | Locator, name: string) => scope.getByRole('button', { name, exact: true })

async function me(page: Page): Promise<{ email: string; nickname: string }> {
  const res = await page.request.get(`${BE}/api/v1/users/me`)
  expect(res.ok()).toBe(true)
  return ((await res.json()) as { data: { email: string; nickname: string } }).data
}

test('6言語で個人設定の6画面の文言と通知が訳で出る', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const { email, nickname } = await me(page)
  // 空の一覧の文言を確かめるので、プロフィールを持つ利用者では走らせない
  const before = await page.request.get(`${BE}/api/v1/social/profiles/me`)
  expect(before.ok()).toBe(true)
  expect(((await before.json()) as { data: unknown }).data ?? null, '既存のソーシャルプロフィールが無い').toBeNull()
  const { visibility } = ((await (await page.request.get(VISIBILITY)).json()) as { data: { visibility: string } }).data
  expect(visibility).toBe('PUBLIC')
  let current: Lang = 'ja'
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const own = messages(lang, 'settings_pages') as unknown as Texts
      const s = messages(lang, 'settings') as unknown as Texts
      const b = button(lang)
      const common = messages(lang, 'common', 'label') as unknown as Record<string, string>
      const main = page.getByRole('main').last()
      const at = (text: string) => text.replaceAll("{'@'}", '@')

      await open(page, '/settings/appearance', lang)
      await expect(main).toContainText(own.appearance!.title!, { timeout: 60_000 })
      for (const text of [s.appearance!.hide_chat_preview_label!, own.appearance!.card_preview_note!, own.appearance!.tag!.replace('{n}', '3')]) {
        await expect(main).toContainText(text)
      }
      await main.getByRole('button', { name: own.appearance!.save! }).click()
      await toast(page, s.appearance!.save_success!)
      await expectTranslated(page, main, lang)
      await shot(page, info, `${lang}-appearance`)

      await open(page, '/settings/email', lang)
      await expect(main).toContainText(s.email!.current_email!, { timeout: 60_000 })
      await expect(main.locator('input').first()).toHaveValue(email)
      await expect(main.getByRole('button', { name: s.email!.send_confirmation! })).toBeDisabled()
      await expectTranslated(page, main, lang)
      await shot(page, info, `${lang}-email`)

      await open(page, '/settings/login-history', lang)
      await expect(main.locator('.p-tag').filter({ hasText: s.login_history!.event_login_success! }).first()).toBeVisible({ timeout: 60_000 })
      await expectTranslated(page, main, lang)
      await main.locator('.p-datepicker-input').first().fill('2099/01/01')
      await page.keyboard.press('Escape')
      await main.getByRole('button', { name: b.search! }).click()
      await expect(main).toContainText(s.login_history!.no_history!, { timeout: 30_000 })
      await expect(main.getByRole('button', { name: own.login_history!.clear! })).toBeVisible()
      await expectTranslated(page, main, lang)
      await shot(page, info, `${lang}-login-history`)

      await open(page, '/settings/profile', lang)
      await expect(main).toContainText(own.profile!.email_note!, { timeout: 60_000 })
      await expect(main).toContainText(at(own.profile!.handle_section!))
      await expect(main).toContainText(at(own.profile!.handle_description!))
      await named(main, b.save!).first().click()
      await toast(page, (s.profile as unknown as Texts).toast!.save_success!)
      const handleInput = main.getByText(at(own.profile!.handle_description!)).locator('xpath=following-sibling::*[1]')
      const skip = (await handleInput.innerText()).split('\n').map((l) => l.trim()).filter(Boolean)
      const placeholder = await handleInput.locator('input').getAttribute('placeholder')
      await expectTranslated(page, main, lang, [...skip, ...(placeholder ? [placeholder] : [])])
      await shot(page, info, `${lang}-profile`)

      await open(page, '/settings/security', lang)
      await expect(main).toContainText((s.security as unknown as Record<string, string>).sessions_section_title!, { timeout: 60_000 })
      await expect(main).toContainText((messages(lang, 'settings') as unknown as Record<string, Texts>).hub!.security!.label!)
      await expectTranslated(page, main, lang)
      await shot(page, info, `${lang}-security`)

      const social = s.social_profile as unknown as Record<string, string>
      await open(page, '/settings/social-profiles', lang)
      await expect(main).toContainText(social.no_profiles!, { timeout: 60_000 })
      await expect(main).toContainText(own.social_profiles!.visibility_description!)
      await expect(main).toContainText(social.count_description!.replace('{count}', '0'))
      await expectTranslated(page, main, lang)
      await main.getByRole('button', { name: social.create_button! }).click()
      const dialog = page.getByRole('dialog')
      for (const text of [social.dialog_title_create!, social.handle_hint!, social.bio_label!]) await expect(dialog).toContainText(text)
      await expectTranslated(page, dialog, lang)
      await shot(page, info, `${lang}-social-create`)
      await named(dialog, b.cancel!).click()
      for (const option of [common.visibilityPrivate!, common.visibilityPublic!]) {
        // 前の成功の通知が残っていると、次の通知を確かめたことにならない
        await expect(page.locator('.p-toast').getByText(own.social_profiles!.visibility_saved!, { exact: true })).toHaveCount(0)
        await main.locator('.p-select').click()
        const [saved] = await Promise.all([
          page.waitForResponse((r) => r.url().includes('/follow-list-visibility') && r.request().method() !== 'GET'),
          page.getByRole('option', { name: option, exact: true }).click(),
        ])
        expect(saved.ok()).toBe(true)
        await toast(page, own.social_profiles!.visibility_saved!)
      }
    }
  } finally {
    const restored = await page.request.put(VISIBILITY, { data: { visibility } })
    expect(restored.ok(), 'フォロー一覧の公開設定を元へ戻す').toBe(true)
    await switchLanguage(page, current, 'ja')
  }
  expect((await me(page)).nickname).toBe(nickname)
})

test('未ログインは入れず、ほかの利用者は6画面を開け、メールアドレスとプロフィールには本人のものが出る', async ({ page, browser }) => {
  for (const path of PATHS) {
    await page.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
    await page.waitForURL(/\/login/, { timeout: 60_000 })
  }
  for (const email of ['e2e-user@test.mannschaft.local', 'e2e-dummy-10@test.mannschaft.local', OPERATOR]) {
    const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
    const other = await context.newPage()
    await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
    for (const path of PATHS) {
      await open(other, path, 'ja')
      await expect(other.getByRole('main').last().getByRole('heading', { name: TITLES[path]!, exact: true }), path).toBeVisible({ timeout: 60_000 })
      if (!['/settings/email', '/settings/profile'].includes(path)) continue
      await expect(other.getByRole('main').last().locator('input[disabled]').first(), path).toHaveValue(email, { timeout: 60_000 })
    }
    await context.close()
  }
})
