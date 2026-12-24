/**
 * Webhook 画面（チーム・組織の /webhooks）の i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 6言語それぞれで、3つのタブの一覧・ダイアログ・確認文が訳で出る。ja 以外に日本語が残らず、どの言語でも
 *     未解決のキーが出ない
 *   - 組織の画面で、送信 Webhook・受信 Webhook・API キーを画面から作成・編集・削除し、通知が訳で出る
 *   - ロール横断: 管理者でない利用者・SYSTEM_ADMIN・未ログインは、URL を直打ちしても Webhook の情報を得られない
 *
 * チームの画面からの作成は、画面が slug を送り BE が 400 を返す（i18n とは別の既存の不具合）。表示だけを見る。
 * 送信 Webhook の編集は、購読中のイベントを残すと BE が 500 を返す（同上）ため、イベントを選び替えて確かめる。
 * 配信ログの行と失敗の通知は、単体テスト（webhook-i18n.spec.ts）で確かめる。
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
      // 購読中のイベントを残したまま更新すると BE が 500 を返す（既存の不具合）ので、選び替える
      await dialog().getByText(outgoing.event_member_joined!, { exact: true }).click()
      await dialog().getByText(outgoing.event_member_left!, { exact: true }).click()
      await named(dialog(), b.update!).click()
      await toast(page, outgoing.updated!)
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
      await expectTranslated(page, issued, lang)
      await shot(page, info, `${lang}-api-key-issued`)
      await named(issued, b.close!).click()
      await expect(row()).toContainText(apiKey.no_expiry!)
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

test('管理者でない利用者・SYSTEM_ADMIN・未ログイン: URL を直打ちしても Webhook の情報を得られない', async ({ page, browser }) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = `/teams/${await adminSlug(page, 'teams')}/webhooks`
  const org = `/organizations/${await adminSlug(page, 'organizations')}/webhooks`
  // e2e-user はこのチームの一般メンバーで、この組織には属さない
  for (const email of ['e2e-user@test.mannschaft.local', OPERATOR, null]) {
    const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
    const other = await context.newPage()
    if (email) await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
    const allowed: string[] = []
    other.on('response', (r) => {
      if (/\/api\/(webhooks|api-keys)/.test(r.url()) && r.ok()) allowed.push(r.url())
    })
    const visit = (path: string) => other.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
    if (email) {
      // チームの画面は管理者かどうかを見ないため枠は表示される（既存の不具合）。一覧はどれも BE が拒む
      const lists = ['/api/webhooks/endpoints?', '/api/webhooks/incoming?', '/api/api-keys?'].map((api) =>
        other.waitForResponse((r) => r.url().includes(api) && r.request().method() === 'GET', { timeout: 60_000 }),
      )
      await visit(team)
      expect((await Promise.all(lists)).map((r) => r.status())).toEqual([403, 403, 403])
      await visit(org)
      await expect(other.getByTestId('scope-not-found')).toBeVisible({ timeout: 60_000 })
    } else {
      for (const path of [team, org]) {
        await visit(path)
        await other.waitForURL(/\/login/, { timeout: 60_000 })
      }
    }
    expect(allowed).toEqual([])
    await context.close()
  }
})
