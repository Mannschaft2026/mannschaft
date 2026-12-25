/**
 * Webhook 画面（チーム・組織の /webhooks）の i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 6言語それぞれで、3つのタブの一覧・ダイアログ・確認文が訳で出る。ja 以外に日本語が残らず、どの言語でも
 *     未解決のキーが出ない
 *   - 組織の画面で、送信 Webhook・受信 Webhook・API キーを画面から作成・編集・削除し、通知が訳で出る
 *   - チームの画面（URL は slug）からも作成・発行・削除できる
 *   - 発行した API キーの値が出て、一覧に権限・最終使用・状態が出る
 *   - ロール横断: 管理者でない利用者・SYSTEM_ADMIN・未ログインは、URL を直打ちしても Webhook の情報を得られない
 *
 * 配信ログの行と失敗の通知は、単体テスト（webhook-i18n.spec.ts・webhook-contract.spec.ts）で確かめる。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-webhooks-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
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

/** BE は保存時に宛先の名前解決をする。外部 DNS の無い環境でも通るよう、文書用の IP（RFC 5737）を使う。 */
const ENDPOINT_URL = 'https://203.0.113.10/webhook'

/** 日本語が残っていないことに加えて、生のキー（例: webhook.common.title）が出ていないことを確かめる。 */
async function expectTranslated(page: Page, target: string | Locator, lang: Lang) {
  await expectNoJapanese(page, target, lang)
  const region = typeof target === 'string' ? page.locator(target).first() : target
  await expect(region).not.toContainText(/webhook\.(common|outgoing|incoming|api_key)\./)
}
const fill = (message: string, name: string) => message.replace('{name}', name)
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
const named = (scope: Page | Locator, name: string) => scope.getByRole('button', { name, exact: true })
const panel = (page: Page) => page.getByRole('tabpanel')

/** 発行した API キーの値（ApiKeyService の生成形式）。 */
const API_KEY = /^\s*mft_[0-9a-f]{32}\s*$/

type Scope = { slug: string; role: string }
/** ログイン中の利用者が ADMIN を務めるチーム・組織の slug。 */
async function adminSlug(page: Page, kind: 'teams' | 'organizations'): Promise<string> {
  const res = await page.request.get(`${BE}/api/v1/me/${kind}`)
  expect(res.ok()).toBe(true)
  const scope = ((await res.json()) as { data: Scope[] }).data.find((s) => s.role === 'ADMIN')
  expect(scope, `ADMIN を務める ${kind}`).toBeDefined()
  return scope!.slug
}

test('チーム・組織の ADMIN: 6言語で3つのタブと操作の文言が訳で出る', async ({ page, context }, info) => {
  await context.grantPermissions(['clipboard-read', 'clipboard-write'])
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = await adminSlug(page, 'teams')
  const org = await adminSlug(page, 'organizations')
  let current: Lang = 'ja'
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const common = messages(lang, 'webhook').common!
      const outgoing = messages(lang, 'webhook').outgoing!
      const incoming = messages(lang, 'webhook').incoming!
      const apiKey = messages(lang, 'webhook').api_key!
      const b = button(lang)
      const name = `i18n ${lang} ${Date.now()}`
      const row = () => panel(page).getByRole('row').filter({ hasText: name })
      const dialog = () => page.getByRole('dialog')

      // チーム: 3つのタブの表示
      await open(page, `/teams/${team}/webhooks`, lang)
      await expect(page.getByRole('heading', { name: common.title!, exact: true })).toBeVisible({ timeout: 60_000 })
      for (const [tab, intro] of [
        [common.tab_outgoing!, outgoing.intro!],
        [common.tab_incoming!, incoming.intro!],
        [common.tab_api_keys!, apiKey.intro!],
      ] as const) {
        await page.getByRole('tab', { name: tab, exact: true }).click()
        await expect(panel(page).getByText(intro, { exact: true })).toBeVisible()
        await expect(panel(page).getByRole('table')).toBeVisible()
        await expectTranslated(page, panel(page), lang)
      }

      // 組織: 送信 Webhook の作成・配信ログ・編集・削除
      await open(page, `/organizations/${org}/webhooks`, lang)
      await expect(page.getByRole('heading', { name: common.title!, exact: true })).toBeVisible({ timeout: 60_000 })
      await named(panel(page), common.add!).click()
      await expect(dialog()).toContainText(outgoing.create_title!)
      await expectTranslated(page, dialog(), lang)
      await named(dialog(), b.create!).click()
      await expect(dialog().getByText(common.name_required!, { exact: true })).toBeVisible()
      await dialog().locator('input[placeholder="https://example.com/webhook"]').fill('x')
      await expect(dialog().getByText(outgoing.url_invalid!, { exact: true })).toBeVisible()
      await shot(page, info, `${lang}-outgoing-dialog`)
      await dialog().getByPlaceholder(outgoing.name_placeholder!, { exact: true }).fill(name)
      await dialog().locator('input[placeholder="https://example.com/webhook"]').fill(ENDPOINT_URL)
      await dialog().getByText(outgoing.event_member_joined!, { exact: true }).click()
      await named(dialog(), b.create!).click()
      await toast(page, outgoing.created!)
      await expect(row()).toContainText(outgoing.event_count_value!.replace('{count}', '1'))
      await expect(row()).toContainText(common.active!)
      await expectTranslated(page, panel(page), lang)
      await shot(page, info, `${lang}-outgoing`)

      await named(row(), outgoing.delivery_log!).click()
      const drawer = page.locator('.p-drawer')
      await expect(drawer).toContainText(fill(outgoing.delivery_log_title!, name))
      await expect(drawer).toContainText(outgoing.deliveries_empty!)
      await page.keyboard.press('Escape')
      await expect(drawer).toHaveCount(0)

      await named(row(), b.edit!).click()
      await expect(dialog()).toContainText(outgoing.edit_title!)
      // 購読中のイベント（メンバー参加）を残したまま、1つ足す
      await dialog().getByText(outgoing.event_member_left!, { exact: true }).click()
      await named(dialog(), b.update!).click()
      await toast(page, outgoing.updated!)
      await expect(row()).toContainText(outgoing.event_count_value!.replace('{count}', '2'))
      const asked = page.waitForEvent('dialog').then(async (d) => {
        await d.accept()
        return d.message()
      })
      await named(row(), b.delete!).click()
      expect(await asked).toBe(fill(outgoing.delete_confirm!, name))
      await toast(page, outgoing.deleted!)
      await expect(row()).toHaveCount(0)

      // 組織: 受信 Webhook の作成・コピー・削除
      await page.getByRole('tab', { name: common.tab_incoming!, exact: true }).click()
      await named(panel(page), common.add!).click()
      await expect(dialog()).toContainText(incoming.create_title!)
      await expectTranslated(page, dialog(), lang)
      await named(dialog(), b.create!).click()
      await expect(dialog().getByText(common.name_required!, { exact: true })).toBeVisible()
      await dialog().getByPlaceholder(incoming.name_placeholder!, { exact: true }).fill(name)
      await named(dialog(), b.create!).click()
      await toast(page, incoming.created!)
      await expect(row()).toBeVisible()
      await expectTranslated(page, panel(page), lang)
      await row().locator('button:has(.pi-copy)').click()
      await toast(page, incoming.copied!)
      await shot(page, info, `${lang}-incoming`)
      await named(row(), b.delete!).click()
      await expect(dialog()).toContainText(fill(incoming.delete_confirm!, name))
      await expect(dialog().locator('strong')).toHaveText(name)
      await named(dialog(), b.delete!).click()
      await toast(page, incoming.deleted!)
      await expect(row()).toHaveCount(0)

      // 組織: API キーの発行・削除
      await page.getByRole('tab', { name: common.tab_api_keys!, exact: true }).click()
      await named(panel(page), apiKey.issue!).click()
      await expect(dialog()).toContainText(apiKey.issue_title!)
      await expectTranslated(page, dialog(), lang)
      await shot(page, info, `${lang}-api-key-dialog`)
      await dialog().getByPlaceholder(apiKey.name_placeholder!, { exact: true }).fill(name)
      await dialog().getByText(apiKey.read_members!, { exact: true }).click()
      await named(dialog(), apiKey.issue!).click()
      // 発行の入力ダイアログが閉じきる前に重なるので、見出しで絞る
      const issued = dialog().filter({ hasText: apiKey.issued_title! })
      await expect(issued).toBeVisible()
      await expect(issued).toContainText(apiKey.issued_warning!)
      await expect(issued.locator('code')).toHaveText(API_KEY)
      await expectTranslated(page, issued, lang)
      await shot(page, info, `${lang}-api-key-issued`)
      await named(issued, b.close!).click()
      for (const shown of ['read:members', apiKey.no_expiry!, apiKey.never_used!, common.active!]) {
        await expect(row()).toContainText(shown)
      }
      await expectTranslated(page, panel(page), lang)
      await shot(page, info, `${lang}-api-keys`)
      await named(row(), b.delete!).click()
      await expect(dialog()).toContainText(fill(apiKey.delete_confirm!, name))
      await named(dialog(), b.delete!).click()
      await toast(page, apiKey.deleted!)
      await expect(row()).toHaveCount(0)
    }
  } finally {
    await switchLanguage(page, current, 'ja')
  }
})

test('チームの ADMIN: slug の画面から作成・発行・削除でき、解決できない宛先は 400 で断られる', async ({ page }) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const slug = await adminSlug(page, 'teams')
  expect(slug, '数値ではなく slug で開く').not.toMatch(/^\d+$/)
  const { common, outgoing, incoming, api_key: apiKey } = messages('ja', 'webhook') as Record<string, Record<string, string>>
  const b = button('ja')
  const name = `team ${Date.now()}`
  const row = () => panel(page).getByRole('row').filter({ hasText: name })
  const dialog = () => page.getByRole('dialog')
  await open(page, `/teams/${slug}/webhooks`, 'ja')

  // 送信 Webhook: 宛先のホスト名を解決できない間は断られ、直せばそのまま作成できる
  await named(panel(page), common!.add!).click()
  await dialog().getByPlaceholder(outgoing!.name_placeholder!, { exact: true }).fill(name)
  await dialog().getByText(outgoing!.event_member_joined!, { exact: true }).click()
  const url = dialog().locator('input[placeholder="https://example.com/webhook"]')
  await url.fill('https://webhook-receiver.invalid/webhook')
  const [refused] = await Promise.all([
    page.waitForResponse((r) => r.url().endsWith('/api/webhooks/endpoints') && r.request().method() === 'POST'),
    named(dialog(), b.create!).click(),
  ])
  expect(refused.status()).toBe(400)
  await toast(page, common!.create_failed!)
  await url.fill(ENDPOINT_URL)
  await named(dialog(), b.create!).click()
  await toast(page, outgoing!.created!)
  await expect(row()).toContainText(ENDPOINT_URL)
  page.once('dialog', (d) => d.accept())
  await named(row(), b.delete!).click()
  await expect(row()).toHaveCount(0)

  // 受信 Webhook
  await page.getByRole('tab', { name: common!.tab_incoming!, exact: true }).click()
  await named(panel(page), common!.add!).click()
  await dialog().getByPlaceholder(incoming!.name_placeholder!, { exact: true }).fill(name)
  await named(dialog(), b.create!).click()
  await toast(page, incoming!.created!)
  await named(row(), b.delete!).click()
  await named(dialog(), b.delete!).click()
  await expect(row()).toHaveCount(0)

  // API キー
  await page.getByRole('tab', { name: common!.tab_api_keys!, exact: true }).click()
  await named(panel(page), apiKey!.issue!).click()
  await dialog().getByPlaceholder(apiKey!.name_placeholder!, { exact: true }).fill(name)
  await dialog().getByText(apiKey!.read_members!, { exact: true }).click()
  await named(dialog(), apiKey!.issue!).click()
  const issued = dialog().filter({ hasText: apiKey!.issued_title! })
  await expect(issued.locator('code')).toHaveText(API_KEY)
  await named(issued, b.close!).click()
  await expect(row()).toContainText('read:members')
  await named(row(), b.delete!).click()
  await named(dialog(), b.delete!).click()
  await expect(row()).toHaveCount(0)
})

test('管理者でない利用者・SYSTEM_ADMIN・未ログイン: URL を直打ちしても Webhook の情報を得られない', async ({ page, browser }) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = `/teams/${await adminSlug(page, 'teams')}/webhooks`
  const org = `/organizations/${await adminSlug(page, 'organizations')}/webhooks`
  // e2e-user はこのチームの一般メンバーで、この組織には属さない
  for (const email of ['e2e-user@test.mannschaft.local', OPERATOR, null]) {
    const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
    const other = await context.newPage()
    if (email) await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
    const requested: string[] = []
    other.on('request', (r) => {
      if (/\/api\/(webhooks|api-keys)/.test(r.url())) requested.push(r.url())
    })
    const visit = (path: string) => other.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
    if (email) {
      for (const path of [team, org]) {
        await visit(path)
        await expect(other.getByTestId('scope-not-found')).toBeVisible({ timeout: 60_000 })
        await expect(other.getByRole('tab', { name: messages('ja', 'webhook').common!.tab_api_keys!, exact: true })).toHaveCount(0)
      }
    } else {
      for (const path of [team, org]) {
        await visit(path)
        await other.waitForURL(/\/login/, { timeout: 60_000 })
      }
    }
    expect(requested).toEqual([])
    await context.close()
  }
})
