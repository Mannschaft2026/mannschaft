/**
 * Webhook 画面（チーム・組織の /webhooks）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 6言語それぞれで、3つのタブの一覧・ダイアログ・確認文が訳で出る。ja 以外に日本語が残らず、どの言語でも
 *     未解決のキーが出ない
 *   - 送信 Webhook・受信 Webhook・API キーを画面から作成・編集・コピー・削除し、通知が訳で出る
 *     （組織は6言語、チームは表示を6言語・操作を ja で行う）
 *   - 送信 Webhook は、購読中のイベントを残したまま別のイベントを足して更新できる
 *   - 発行した API キーの値が一度だけ表示され、一覧の先頭文字・状態・権限と合う
 *   - チームのメニューから入り、受信 URL へ外から送ると受け付ける。「作成」の連打でも登録は1件（CMP-261225-1346）
 *   - スマホ幅で、見出し・ボタン・状態が縦に折れず、ダイアログが画面に収まる
 *   - ロール横断: 管理者でない利用者・SYSTEM_ADMIN・未ログインは、メニューに入口が無く、URL を直打ちしても
 *     Webhook の API を呼ばない
 *
 * 配信ログの行と失敗の通知は、単体テスト（webhook-i18n.spec.ts・webhook-contract.spec.ts）で確かめる。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-webhooks-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Locator, type Page, type TestInfo } from '@playwright/test'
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

const RECEIVER_URL = /^https?:\/\/[^/]+(\/api\/v1\/webhooks\/incoming\/[0-9a-f-]{36})$/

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
const webhookMessages = (lang: Lang) =>
  messages(lang, 'webhook') as Record<'common' | 'outgoing' | 'incoming' | 'api_key', Record<string, string>>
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

/** チームの画面で「メニュー」を開き、すべての項目を出す。管理者に出る権限の初期設定の案内は閉じる。 */
async function openTeamMenu(page: Page): Promise<Locator> {
  const trigger = named(page, 'メニュー')
  const later = named(page, 'あとで決める')
  // 案内は遅れて重なることがあるので、操作を遮ったときに閉じる
  await page.addLocatorHandler(later, () => later.click())
  await trigger.click({ timeout: 60_000 })
  // 項目は分類ごとに畳まれているので、すべて開く
  const menu = page.locator('.p-drawer')
  const closed = menu.locator('button:has(.pi-chevron-right)')
  await expect(closed.first()).toBeVisible()
  while (await closed.count()) await closed.first().click()
  return menu
}

/** 開いている Webhook 画面で、3つのタブの作成・編集・コピー・削除を画面から行う。 */
async function operate(page: Page, info: TestInfo, lang: Lang, scope: string) {
  const { common, outgoing, incoming, api_key: apiKey } = webhookMessages(lang)
  const b = button(lang)
  const name = `i18n ${lang} ${Date.now()}`
  const row = () => panel(page).getByRole('row').filter({ hasText: name })
  const dialog = () => page.getByRole('dialog')
  const tab = (label: string) => page.getByRole('tab', { name: label, exact: true }).click()
  const capture = (screen: string) => shot(page, info, `${scope}-${lang}-${screen}`)

  // 送信 Webhook の作成・配信ログ・編集・削除
  await tab(common.tab_outgoing!)
  await named(panel(page), common.add!).click()
  await expect(dialog()).toContainText(outgoing.create_title!)
  await expectTranslated(page, dialog(), lang)
  await named(dialog(), b.create!).click()
  await expect(dialog().getByText(common.name_required!, { exact: true })).toBeVisible()
  await dialog().locator('input[placeholder="https://example.com/webhook"]').fill('x')
  await expect(dialog().getByText(outgoing.url_invalid!, { exact: true })).toBeVisible()
  await capture('outgoing-dialog')
  await dialog().getByPlaceholder(outgoing.name_placeholder!, { exact: true }).fill(name)
  await dialog().locator('input[placeholder="https://example.com/webhook"]').fill(ENDPOINT_URL)
  await dialog().getByText(outgoing.event_member_joined!, { exact: true }).click()
  await named(dialog(), b.create!).click()
  await toast(page, outgoing.created!)
  // 入力ダイアログが閉じきる前に重なるので、見出しで絞る
  const secret = dialog().filter({ hasText: outgoing.secret_warning! })
  await expect(secret).toBeVisible()
  await expectTranslated(page, secret, lang)
  await named(secret, b.close!).click()
  await expect(dialog()).toHaveCount(0)
  await expect(row()).toContainText(outgoing.event_count_value!.replace('{count}', '1'))
  await expect(row()).toContainText(common.active!)
  await expectTranslated(page, panel(page), lang)
  await capture('outgoing')

  await named(row(), outgoing.delivery_log!).click()
  const drawer = page.locator('.p-drawer')
  await expect(drawer).toContainText(fill(outgoing.delivery_log_title!, name))
  await expect(drawer).toContainText(outgoing.deliveries_empty!)
  await page.keyboard.press('Escape')
  await expect(drawer).toHaveCount(0)

  // 購読中のイベントを残したまま、別のイベントを足して更新する
  const event = (label: string) => dialog().getByRole('checkbox', { name: label, exact: true })
  await named(row(), b.edit!).click()
  await expect(dialog()).toContainText(outgoing.edit_title!)
  await expect(event(outgoing.event_member_joined!)).toBeChecked()
  await event(outgoing.event_member_left!).check()
  await named(dialog(), b.update!).click()
  await toast(page, outgoing.updated!)
  await expect(dialog()).toHaveCount(0)
  await expect(row()).toContainText(outgoing.event_count_value!.replace('{count}', '2'))
  await named(row(), b.edit!).click()
  await expect(event(outgoing.event_member_joined!)).toBeChecked()
  await expect(event(outgoing.event_member_left!)).toBeChecked()
  await named(dialog(), b.cancel!).click()
  await expect(dialog()).toHaveCount(0)

  const asked = page.waitForEvent('dialog').then(async (d) => {
    await d.accept()
    return d.message()
  })
  await named(row(), b.delete!).click()
  expect(await asked).toBe(fill(outgoing.delete_confirm!, name))
  await toast(page, outgoing.deleted!)
  await expect(row()).toHaveCount(0)

  // 受信 Webhook の作成・コピー・削除
  await tab(common.tab_incoming!)
  await named(panel(page), common.add!).click()
  await expect(dialog()).toContainText(incoming.create_title!)
  await expectTranslated(page, dialog(), lang)
  await named(dialog(), b.create!).click()
  await expect(dialog().getByText(common.name_required!, { exact: true })).toBeVisible()
  await dialog().getByPlaceholder(incoming.name_placeholder!, { exact: true }).fill(name)
  await named(dialog(), b.create!).click()
  const created = dialog().filter({ hasText: incoming.created! })
  await expect(created).toContainText(incoming.url_warning!)
  const url = (await created.locator('code').innerText()).trim()
  expect(url).toMatch(RECEIVER_URL)
  await named(created, incoming.copy_url!).click()
  await toast(page, incoming.copied!)
  expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(url)
  await expectTranslated(page, created, lang)
  await named(created, b.close!).click()
  await expect(page.getByText(url)).toHaveCount(0)
  // 一覧は伏せ字だけ。受け取った内容が投稿されないことを知らせる
  await expect(row().locator('code')).toHaveText(/^\s*\w{8}\*{4}\w{4}\s*$/)
  await expect(panel(page)).toContainText(incoming.not_posted_notice!)
  await expectTranslated(page, panel(page), lang)
  await capture('incoming')
  await named(row(), b.delete!).click()
  await expect(dialog()).toContainText(fill(incoming.delete_confirm!, name))
  await expect(dialog().locator('strong')).toHaveText(name)
  await named(dialog(), b.delete!).click()
  await toast(page, incoming.deleted!)
  await expect(row()).toHaveCount(0)

  // API キーの発行・コピー・削除
  await tab(common.tab_api_keys!)
  await named(panel(page), apiKey.issue!).click()
  await expect(dialog()).toContainText(apiKey.issue_title!)
  await expectTranslated(page, dialog(), lang)
  await capture('api-key-dialog')
  await dialog().getByPlaceholder(apiKey.name_placeholder!, { exact: true }).fill(name)
  await expect(dialog().getByRole('radio', { name: apiKey.read_only!, exact: true })).toBeChecked()
  await dialog().getByRole('radio', { name: apiKey.read_write!, exact: true }).check()
  await named(dialog(), apiKey.issue!).click()
  // 発行の入力ダイアログが閉じきる前に重なるので、見出しで絞る
  const issued = dialog().filter({ hasText: apiKey.issued_title! })
  await expect(issued).toBeVisible()
  await expect(issued).toContainText(apiKey.issued_warning!)
  await expect(issued.locator('code')).toHaveText(/^\s*mft_\S+\s*$/)
  const rawKey = (await issued.locator('code').innerText()).trim()
  await named(issued, apiKey.copy!).click()
  await toast(page, apiKey.copied!)
  expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(rawKey)
  await expectTranslated(page, issued, lang)
  await capture('api-key-issued')
  await named(issued, b.close!).click()
  await expect(page.getByText(rawKey)).toHaveCount(0)
  const prefix = (await row().locator('code').innerText()).trim().replace(/\.\.\.$/, '')
  expect(prefix).toMatch(/^mft_/)
  expect(rawKey.startsWith(prefix)).toBe(true)
  for (const shown of [apiKey.read_write!, apiKey.no_expiry!, apiKey.never_used!, common.active!]) {
    await expect(row().getByText(shown, { exact: true })).toBeVisible()
  }
  await expectTranslated(page, panel(page), lang)
  await capture('api-keys')
  await named(row(), b.delete!).click()
  await expect(dialog()).toContainText(fill(apiKey.delete_confirm!, name))
  await named(dialog(), b.delete!).click()
  await toast(page, apiKey.deleted!)
  await expect(row()).toHaveCount(0)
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
      const { common, outgoing, incoming, api_key: apiKey } = webhookMessages(lang)

      // チーム: 3つのタブの表示
      await open(page, `/teams/${team}/webhooks`, lang)
      await expect(page.getByRole('heading', { name: common.title!, exact: true })).toBeVisible({ timeout: 60_000 })
      for (const [tab, intro, empty] of [
        [common.tab_outgoing!, outgoing.intro!, outgoing.empty!],
        [common.tab_incoming!, incoming.intro!, incoming.empty!],
        [common.tab_api_keys!, apiKey.intro!, apiKey.empty!],
      ] as const) {
        await page.getByRole('tab', { name: tab, exact: true }).click()
        await expect(panel(page).getByText(intro, { exact: true })).toBeVisible()
        await expect(panel(page).getByRole('table').or(panel(page).getByText(empty, { exact: true }))).toBeVisible()
        await expectTranslated(page, panel(page), lang)
      }
      // 操作の文言は組織と同じ部品なので、チームでの操作は ja だけで行う
      if (lang === 'ja') await operate(page, info, lang, 'team')

      await open(page, `/organizations/${org}/webhooks`, lang)
      await expect(page.getByRole('heading', { name: common.title!, exact: true })).toBeVisible({ timeout: 60_000 })
      await operate(page, info, lang, 'organization')
    }
  } finally {
    await switchLanguage(page, current, 'ja')
  }
})

test('チームの ADMIN: メニューから入り、作成の連打・受信・当日の期限・失敗の理由が正しく扱われる', async ({ page, request }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = await adminSlug(page, 'teams')
  const { common, outgoing, incoming, api_key: apiKey } = webhookMessages('ja')
  const b = button('ja')
  const dialog = () => page.getByRole('dialog')
  const posts: string[] = []
  page.on('request', (r) => {
    if (r.method() === 'POST' && /\/api\/(webhooks|api-keys)/.test(r.url())) posts.push(new URL(r.url()).pathname)
  })
  const removeRow = async (name: string) => {
    const row = panel(page).getByRole('row').filter({ hasText: name })
    await named(row, b.delete!).click()
    if (await dialog().count()) await named(dialog(), b.delete!).click()
    await expect(row).toHaveCount(0)
  }

  await open(page, `/teams/${team}`, 'ja')
  const menu = await openTeamMenu(page)
  await menu.getByRole('link', { name: 'Webhook' }).click()
  await expect(page.getByRole('heading', { name: common.title!, exact: true })).toBeVisible({ timeout: 60_000 })
  await shot(page, info, 'team-menu')

  // 解決できない宛先は、理由を知らせて入力を残す
  const name = `連打 ${Date.now()}`
  await named(panel(page), common.add!).click()
  await dialog().getByPlaceholder(outgoing.name_placeholder!, { exact: true }).fill(name)
  const url = dialog().locator('input[placeholder="https://example.com/webhook"]')
  await url.fill('https://no-such-host.invalid/hook')
  await named(dialog(), b.create!).click()
  await toast(page, '宛先のホスト名を解決できません')
  await expect(dialog()).toBeVisible()
  await url.fill(ENDPOINT_URL)
  posts.length = 0
  await named(dialog(), b.create!).dblclick()
  await toast(page, outgoing.created!)
  await named(dialog().filter({ hasText: outgoing.secret_warning! }), b.close!).click()
  await expect(dialog()).toHaveCount(0)
  await expect(panel(page).getByRole('row').filter({ hasText: name })).toHaveCount(1)
  expect(posts).toEqual(['/api/webhooks/endpoints'])
  page.once('dialog', (d) => void d.accept())
  await removeRow(name)

  // 受信 URL へ外から送ると受け付け、削除すると断る
  await page.getByRole('tab', { name: common.tab_incoming!, exact: true }).click()
  await named(panel(page), common.add!).click()
  await dialog().getByPlaceholder(incoming.name_placeholder!, { exact: true }).fill(name)
  posts.length = 0
  await named(dialog(), b.create!).dblclick()
  const created = dialog().filter({ hasText: incoming.created! })
  const receiver = BE + RECEIVER_URL.exec((await created.locator('code').innerText()).trim())![1]!
  // 一度しか見られない値なので、Esc では閉じない
  await page.keyboard.press('Escape')
  await expect(created).toBeVisible()
  await named(created, b.close!).click()
  await expect(panel(page).getByRole('row').filter({ hasText: name })).toHaveCount(1)
  expect(posts).toEqual(['/api/webhooks/incoming'])
  const send = () => request.post(receiver, { data: { text: 'hello' } }).then((r) => r.status())
  expect(await send()).toBe(200)
  await expect(dialog()).toHaveCount(0)
  await removeRow(name)
  expect(await send()).toBe(401)

  // 期限に当日を選べて、選んだ日が出る
  await page.getByRole('tab', { name: common.tab_api_keys!, exact: true }).click()
  await named(panel(page), apiKey.issue!).click()
  await dialog().getByPlaceholder(apiKey.name_placeholder!, { exact: true }).fill(name)
  const parts = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Tokyo' }).format(new Date()).split('-')
  const expiry = dialog().locator('.p-datepicker input')
  await expiry.fill(parts.join('/'))
  await expiry.press('Tab')
  await named(dialog(), apiKey.issue!).click()
  const issued = dialog().filter({ hasText: apiKey.issued_title! })
  // 一度しか見られない値なので、Esc では閉じない
  await page.keyboard.press('Escape')
  await expect(issued).toBeVisible()
  await named(issued, b.close!).click()
  await expect(panel(page).getByRole('row').filter({ hasText: name })).toContainText(parts.join('/'))
  await expect(dialog()).toHaveCount(0)
  await removeRow(name)
})

test('スマホ幅: 見出し・ボタン・状態が縦に折れず、ダイアログが画面に収まる', async ({ page }, info) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const { common, outgoing, incoming, api_key: apiKey } = webhookMessages('ja')
  const b = button('ja')
  await open(page, `/teams/${await adminSlug(page, 'teams')}/webhooks`, 'ja')
  const name = `スマホ ${Date.now()}`
  /** 文字が2行以上に折れた見出し・ボタン・状態の文言。 */
  const wrapped = () => panel(page).locator('th, button, .p-tag').evaluateAll((nodes) => nodes
    .filter((n) => {
      const texts = document.createTreeWalker(n, NodeFilter.SHOW_TEXT)
      while (texts.nextNode()) {
        const range = document.createRange()
        range.selectNodeContents(texts.currentNode)
        const lines = [...range.getClientRects()].filter((r) => r.width > 0)
        if (lines.some((r) => r.top >= lines[0]!.bottom - 1)) return true
      }
      return false
    })
    .map((n) => n.textContent))
  for (const [tab, add, placeholder] of [
    [common.tab_outgoing!, common.add!, outgoing.name_placeholder!],
    [common.tab_incoming!, common.add!, incoming.name_placeholder!],
    [common.tab_api_keys!, apiKey.issue!, apiKey.name_placeholder!],
  ] as const) {
    await page.getByRole('tab', { name: tab, exact: true }).click()
    await named(panel(page), add).click()
    const form = page.getByRole('dialog')
    await expect(form).toBeVisible()
    await page.waitForTimeout(400)
    const box = (await form.boundingBox())!
    expect(box.x).toBeGreaterThanOrEqual(0)
    expect(box.x + box.width).toBeLessThanOrEqual(390)
    await form.getByPlaceholder(placeholder, { exact: true }).fill(name)
    if (tab === common.tab_outgoing) {
      await form.locator('input[placeholder="https://example.com/webhook"]').fill(`${ENDPOINT_URL}/${'a'.repeat(120)}`)
    }
    await shot(page, info, `phone-${tab}-dialog`)
    await named(form, tab === common.tab_api_keys ? apiKey.issue! : b.create!).click()
    await expect(page.getByRole('dialog').locator('code')).toBeVisible()
    await shot(page, info, `phone-${tab}-issued`)
    await named(page.getByRole('dialog').filter({ has: page.locator('code') }), b.close!).click()
    await expect(page.getByRole('dialog')).toHaveCount(0)
    const row = panel(page).getByRole('row').filter({ hasText: name })
    await expect(row).toBeVisible()
    await shot(page, info, `phone-${tab}`)
    expect(await wrapped()).toEqual([])
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
    if (tab === common.tab_outgoing) page.once('dialog', (d) => void d.accept())
    await named(row, b.delete!).click()
    if (tab !== common.tab_outgoing) await named(page.getByRole('dialog'), b.delete!).click()
    await expect(row).toHaveCount(0)
  }
})

test('管理者でない利用者・SYSTEM_ADMIN・未ログイン: URL を直打ちしても Webhook の API を呼ばない', async ({ page, browser }) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = `/teams/${await adminSlug(page, 'teams')}/webhooks`
  const org = `/organizations/${await adminSlug(page, 'organizations')}/webhooks`
  // e2e-user はこのチームの一般メンバーで、この組織には属さない
  for (const email of ['e2e-user@test.mannschaft.local', OPERATOR, null]) {
    const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
    const other = await context.newPage()
    if (email) await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
    const calls: string[] = []
    other.on('request', (r) => {
      if (/\/api\/(webhooks|api-keys)/.test(r.url())) calls.push(r.url())
    })
    const visit = (path: string) => other.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
    for (const path of [team, org]) {
      await visit(path)
      if (email) {
        await expect(other.locator('a[href$="/webhooks"]')).toHaveCount(0)
        await expect(other.getByTestId('scope-not-found')).toBeVisible({ timeout: 60_000 })
        await expect(other.getByRole('tab', { name: webhookMessages('ja').common.tab_outgoing!, exact: true })).toHaveCount(0)
      } else {
        await other.waitForURL(/\/login/, { timeout: 60_000 })
      }
    }
    // このチームの一般メンバーのメニューにも、Webhook の入口が無い
    if (email?.startsWith('e2e-user')) {
      await open(other, team.replace(/\/webhooks$/, ''), 'ja')
      const menu = await openTeamMenu(other)
      await expect(menu.getByRole('link').first()).toBeVisible()
      await expect(other.locator('a[href$="/webhooks"]')).toHaveCount(0)
    }
    expect(calls).toEqual([])
    await context.close()
  }
})
