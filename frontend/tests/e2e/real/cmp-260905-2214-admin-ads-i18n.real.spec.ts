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
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { expect, test, type Locator, type Page, type TestInfo } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(600_000)

const BE = process.env.API_BASE_URL ?? 'http://localhost:8080'
const PASSWORD = 'TestPass2026!'
const AFFILIATE_API = '/api/v1/system-admin/affiliate-configs'
const OPERATOR = 'e2e-operator@test.mannschaft.local'
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Lang = (typeof LANGS)[number]
const LANGUAGE_OPTION: Record<Lang, string> = {
  ja: '日本語', en: 'English', zh: '中文（简体）', ko: '한국어', es: 'Español', de: 'Deutsch',
}
const KANA = /[぀-ヺー-ヿ]/
const KANA_OR_KANJI = /[぀-ヺー-ヿ一-鿿]/

type Messages = Record<string, Record<string, string>>
const load = (lang: Lang, file: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), 'app/locales', lang, file), 'utf-8')) as Record<string, Messages>
const ads = (lang: Lang) => load(lang, 'admin_ads.json').admin_ads!
const button = (lang: Lang) => (load(lang, 'common.json') as unknown as Messages).button!

async function open(page: Page, path: string, lang: Lang): Promise<void> {
  await page.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
  await waitForHydration(page)
  await expect(page.locator('html')).toHaveAttribute('lang', new RegExp(`^${lang}`), { timeout: 60_000 })
}

async function switchLanguage(page: Page, from: Lang, to: Lang): Promise<void> {
  await open(page, '/settings/language', from)
  if (from === to) return
  await page.locator('.p-select').first().click()
  await page.getByRole('option', { name: LANGUAGE_OPTION[to], exact: true }).click()
  const [put] = await Promise.all([
    page.waitForResponse((r) => r.url().endsWith('/api/v1/users/me') && r.request().method() === 'PUT'),
    page.getByRole('button', { name: button(from).save!, exact: true }).click(),
  ])
  expect(put.status()).toBeLessThan(300)
  await expect(page.locator('html')).toHaveAttribute('lang', new RegExp(`^${to}`), { timeout: 60_000 })
}

/** 一覧のうち、利用者が入力した値が入るセル（会社名・申請理由など）。操作ボタンの列と空の一覧の文言は含めない。 */
const DATA_CELLS = 'tbody tr:not(.p-datatable-empty-message) td:not(:has(button))'

/**
 * 画面の文言に未解決のキーが無く、ja 以外では日本語も無い（zh は漢字を使うため仮名だけを見る）。
 * DATA_CELLS の値は翻訳の対象ではないので除く。
 */
async function expectTranslated(page: Page, target: string | Locator, lang: Lang): Promise<void> {
  const region = typeof target === 'string' ? page.locator(target).first() : target
  const placeholders = await region
    .locator('input, textarea')
    .evaluateAll((nodes) => nodes.map((n) => n.getAttribute('placeholder') ?? ''))
  const toLines = (texts: string[]) => texts.flatMap((t) => t.split(/[\n\t]/)).map((l) => l.trim()).filter(Boolean)
  const data = new Set(toLines(await region.locator(DATA_CELLS).allInnerTexts()))
  const lines = toLines([await region.innerText(), ...placeholders]).filter((l) => !data.has(l))
  expect(lines.filter((l) => /admin_ads\.|^(button|label)\.\w+$/.test(l))).toEqual([])
  if (lang !== 'ja') expect(lines.filter((l) => (lang === 'zh' ? KANA : KANA_OR_KANJI).test(l))).toEqual([])
}

async function shot(page: Page, info: TestInfo, name: string): Promise<void> {
  const path = info.outputPath(`${name}.png`)
  await page.screenshot({ path })
  await info.attach(name, { path, contentType: 'image/png' })
}

test('SYSTEM_ADMIN: 6言語で4画面とダイアログの文言が訳で出る', async ({ page }, info) => {
  await loginViaApi(page, { email: OPERATOR, password: PASSWORD }, { apiBaseUrl: BE })
  let current: Lang = 'ja'
  let createdId: number | null = null
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const m = ads(lang)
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

for (const [role, email] of [
  ['一般ユーザー', 'e2e-user@test.mannschaft.local'],
  ['チーム ADMIN', 'e2e-dummy-1@test.mannschaft.local'],
  ['未ログイン', null],
] as const) {
  test(`${role}: 4画面へ URL 直打ちしても入れない`, async ({ page }) => {
    if (email) await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: BE })
    for (const path of ['advertiser-accounts', 'ad-credit-limit-requests', 'affiliate-settings', 'campaigns']) {
      await page.goto(`/admin/${path}`, { waitUntil: 'domcontentloaded', timeout: 180_000 })
      await page.waitForURL(email ? /\/dashboard/ : /\/login/, { timeout: 60_000 })
      await expect(page.getByRole('heading', { name: titleOf(path), exact: true })).toHaveCount(0)
    }
  })
}

function titleOf(path: string): string {
  const m = ads('ja')
  const ns = {
    'advertiser-accounts': 'advertiser_accounts',
    'ad-credit-limit-requests': 'credit_limit_requests',
    'affiliate-settings': 'affiliate_settings',
    campaigns: 'discount_campaigns',
  }[path]!
  return m[ns]!.title!
}
