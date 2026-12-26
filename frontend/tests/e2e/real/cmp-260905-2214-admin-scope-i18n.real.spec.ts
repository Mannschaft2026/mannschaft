/**
 * チーム・組織の管理者が使う設定画面（掲示板カテゴリ・スケジュール・LINE・SNS・管理者ダッシュボード）の i18n
 * （直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 6言語それぞれで、5画面の見出し・一覧・ダイアログ・確認文が訳で出る。ja 以外に日本語の文言が残らず、
 *     どの言語でも未解決のキーが出ない
 *   - 掲示板とスケジュールのカテゴリ、SNS フィード、LINE 設定を画面で作成・編集・削除し、通知が訳で出る
 *   - SNS の選択肢は BE が対応する Instagram だけ
 *   - LINE 設定は3欄だけで作成でき、保存直後に Webhook URL が出てコピーできる。秘密情報を空欄のまま更新しても
 *     設定と URL が保たれる
 *   - ダッシュボードは管理コンソールのカードから開き、集計の5項目とモジュール一覧が出て、モジュールを切り替えられる
 *   - 組織スコープ（ja）でも、スケジュールのカテゴリの作成・更新・削除とダッシュボードの集計表示ができる
 *   - ロール横断: 対象チームに属さない利用者と SYSTEM_ADMIN は、チームを選んで URL を直打ちしても入れない
 *     （ダッシュボードの集計 API は画面から呼ばれず、直接呼んでも 403）
 *
 * 対象チームに LINE 設定が無いことを前提にする（あれば消さずに失敗させる）。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-admin-scope-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type APIResponse, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import {
  BE, LANGS, PASSWORD, TEAM_ADMIN, adminTeam, button, denyOutsiders, expectTranslated, messages, open, selectTeam,
  shot, switchLanguage, type Lang,
} from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(600_000)

const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
const heading = (page: Page, name: string) =>
  expect(page.getByRole('heading', { name, exact: true })).toBeVisible({ timeout: 60_000 })

/** ブラウザの確認ダイアログの文を確かめ、承諾するか取り消す。 */
async function answerConfirm(page: Page, accept: boolean, message: string, action: () => Promise<void>) {
  const shown = new Promise<string>((resolve) =>
    page.once('dialog', async (d) => {
      resolve(d.message())
      await (accept ? d.accept() : d.dismiss())
    }),
  )
  await action()
  expect(await shown).toBe(message)
}

/** 6言語を順に回し、最後に ja へ戻す。戻せなかったものは最後にまとめて知らせる。 */
async function eachLanguage(
  page: Page,
  run: (lang: Lang, undo: Map<string, () => Promise<APIResponse>>) => Promise<void>,
) {
  let current: Lang = 'ja'
  const undo = new Map<string, () => Promise<APIResponse>>()
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      await run(lang, undo)
    }
  } finally {
    const failures: string[] = []
    for (const [name, restore] of undo) {
      try {
        const r = await restore()
        if (!r.ok()) failures.push(`${name}: ${r.status()} ${r.url()}`)
      } catch (e) {
        failures.push(`${name}: ${String(e)}`)
      }
    }
    await switchLanguage(page, current, 'ja')
    expect(failures).toEqual([])
  }
}

const SUMMARY_KEYS = ['totalMembers', 'activeMembers', 'pendingFeedbacks', 'openReports', 'upcomingSchedules']

/** 管理コンソールのダッシュボードのカードから画面を開き、集計の表示名と値が応答どおりに出ることを確かめる。 */
async function openDashboardFromConsole(page: Page, consolePath: string, lang: Lang) {
  const card = (messages(lang, 'admin_console', 'adminConsole').cards as unknown as Record<string, { title: string }>).dashboard!
  const d = messages(lang, 'admin_scope').dashboard!
  const labels = d.summary as unknown as Record<string, string>
  await open(page, consolePath, lang)
  const link = page.locator('a[href^="/admin/dashboard?"]')
  await expect(link).toContainText(card.title, { timeout: 60_000 })
  const summaryResponse = page.waitForResponse((r) => r.url().startsWith(`${BE}/api/v1/admin/dashboard?`))
  await link.click()
  await heading(page, d.title!)
  const response = await summaryResponse
  expect(response.status()).toBe(200)
  const summary = ((await response.json()) as { data: Record<string, number | null> }).data
  const shown = SUMMARY_KEYS.filter((key) => summary[key] !== undefined && summary[key] !== null)
  expect(shown).toEqual(expect.arrayContaining(['totalMembers', 'activeMembers', 'pendingFeedbacks', 'upcomingSchedules']))
  await expect(page.locator('[data-testid^="dashboard-summary-"]')).toHaveCount(shown.length)
  for (const key of shown) {
    await expect(page.getByTestId(`dashboard-summary-${key}`).locator('p')).toHaveText([labels[key]!, String(summary[key])])
  }
}

type CatalogItem = { moduleId: number; name: string; isEnabled: boolean; levelAvailable: boolean; requiresPaidPlan: boolean }

/**
 * 切り替えて戻せるモジュールを選ぶ。有料プラン限定・そのスコープで使えないものは避け、無料枠を超えていると
 * 戻せなくなるので超えていないことを確かめる。有効なものが無ければ1つ有効にし、restore で無効へ戻す。
 */
async function toggleTarget(page: Page, scopeApi: string) {
  const res = await page.request.get(`${scopeApi}/modules/catalog`)
  expect(res.ok()).toBe(true)
  const catalog = ((await res.json()) as { data: { modules: CatalogItem[]; enabledCount: number; planLimit: number } }).data
  const usable = catalog.modules.filter((m) => m.levelAvailable && !m.requiresPaidPlan)
  const set = (moduleId: number, enabled: boolean) =>
    page.request.patch(`${scopeApi}/modules/${moduleId}/toggle`, { data: { moduleId, enabled } })
  const enabled = usable.find((m) => m.isEnabled)
  expect(catalog.enabledCount, '無料枠を超えていない').toBeLessThanOrEqual(catalog.planLimit)
  if (enabled) return { module: enabled, count: catalog.modules.length, restore: () => set(enabled.moduleId, true), cleanup: async () => {} }
  const added = usable[0]
  expect(added, '切り替えられるモジュール').toBeDefined()
  expect((await set(added!.moduleId, true)).ok()).toBe(true)
  return {
    module: added!,
    count: catalog.modules.length,
    restore: () => set(added!.moduleId, true),
    // 本体の失敗を隠さないよう soft にする
    cleanup: async () => {
      expect.soft((await set(added!.moduleId, false)).ok()).toBe(true)
    },
  }
}

test('チーム ADMIN: 6言語で5画面の文言が訳で出て、操作の通知も訳で出る', async ({ page }, info) => {
  await page.context().grantPermissions(['clipboard-read', 'clipboard-write'])
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = await adminTeam(page)
  await selectTeam(page, team)
  const teamApi = `${BE}/api/v1/teams/${team.id}`
  expect((await page.request.get(`${teamApi}/line/config`)).status(), '対象チームに LINE 設定が無い').toBe(404)

  const teamsResponse = await page.request.get(`${BE}/api/v1/me/teams`)
  const slug = ((await teamsResponse.json()) as { data: { id: number; slug: string }[] }).data.find((t) => t.id === team.id)!.slug
  const target = await toggleTarget(page, teamApi)

  await eachLanguage(page, async (lang, undo) => {
    const m = messages(lang, 'admin_scope')
    const b = button(lang)
    const sidebar = messages(lang, 'org_sidebar', 'orgSidebar') as unknown as Record<string, string>
    const name = `i18n-${lang}-${Date.now().toString(36)}`

    // 掲示板のカテゴリ: 追加 → 編集 → 削除
    const c = m.bulletin_categories!
    await open(page, '/admin/bulletin-categories', lang)
    await heading(page, sidebar.bulletinCategories!)
    await page.getByRole('button', { name: c.add!, exact: true }).click()
    const addCategory = page.getByRole('dialog', { name: c.dialog_add_title! })
    await expect(addCategory.getByPlaceholder(c.name_placeholder!, { exact: true })).toBeVisible()
    await expectTranslated(page, addCategory, lang)
    await shot(page, info, `bulletin-dialog-${lang}`)
    await addCategory.locator('input[type="text"]').first().fill(name)
    const bulletinApi = `${BE}/api/v1/bulletin/categories`
    const posted = page.waitForResponse((r) => r.url() === bulletinApi && r.request().method() === 'POST')
    await addCategory.getByRole('button', { name: b.save!, exact: true }).click()
    const categoryId = ((await (await posted).json()) as { data: { id: number } }).data.id
    undo.set('bulletin', () => page.request.delete(`${bulletinApi}/${categoryId}`))
    await toast(page, c.created!)
    const category = page.locator('main tbody tr', { hasText: name })
    await category.locator('button:has(.pi-pencil)').click()
    const editCategory = page.getByRole('dialog', { name: c.dialog_edit_title! })
    await editCategory.getByRole('button', { name: b.save!, exact: true }).click()
    await toast(page, c.updated!)
    await expect(editCategory).toBeHidden()
    await expectTranslated(page, 'main', lang)
    await shot(page, info, `bulletin-${lang}`)
    await answerConfirm(page, true, c.delete_confirm!.replace('{name}', name), () => category.locator('button:has(.pi-trash)').click())
    await toast(page, c.deleted!)
    await expect(category).toHaveCount(0)
    undo.delete('bulletin')

    // スケジュールのカテゴリ: 追加 → 編集 → 削除
    const e = m.schedule_settings!
    await open(page, '/admin/schedule-settings', lang)
    await heading(page, sidebar.scheduleSettings!)
    await page.getByRole('button', { name: e.add!, exact: true }).click()
    const addEvent = page.getByRole('dialog', { name: e.dialog_add_title! })
    await expect(addEvent.getByPlaceholder(e.name_placeholder!, { exact: true })).toBeVisible()
    await expectTranslated(page, addEvent, lang)
    await shot(page, info, `schedule-dialog-${lang}`)
    await addEvent.locator('input[type="text"]').first().fill(name)
    const eventPosted = page.waitForResponse(
      (r) => r.url() === `${teamApi}/event-categories` && r.request().method() === 'POST',
    )
    await addEvent.getByRole('button', { name: b.save!, exact: true }).click()
    const eventResponse = await eventPosted
    expect(eventResponse.status()).toBe(201)
    const eventCategoryId = ((await eventResponse.json()) as { data: { id: number } }).data.id
    undo.set('schedule', () => page.request.delete(`${BE}/api/v1/event-categories/${eventCategoryId}`))
    await toast(page, e.created!)
    const eventCategory = page.locator('main tbody tr', { hasText: name })
    await eventCategory.locator('button:has(.pi-pencil)').click()
    const editEvent = page.getByRole('dialog', { name: e.dialog_edit_title! })
    await editEvent.getByRole('button', { name: b.save!, exact: true }).click()
    await toast(page, e.updated!)
    await expect(editEvent).toBeHidden()
    await expectTranslated(page, 'main', lang)
    await shot(page, info, `schedule-${lang}`)
    await answerConfirm(page, true, e.delete_confirm!.replace('{name}', name), () => eventCategory.locator('button:has(.pi-trash)').click())
    await toast(page, e.deleted!)
    await expect(eventCategory).toHaveCount(0)
    undo.delete('schedule')

    // SNS: 追加 → プレビュー更新 → 編集 → 削除
    const s = m.sns_settings!
    await open(page, '/admin/sns-settings', lang)
    await heading(page, sidebar.snsSettings!)
    await page.getByRole('button', { name: s.add!, exact: true }).click()
    const addFeed = page.getByRole('dialog', { name: s.dialog_add_title! })
    await expect(addFeed.getByPlaceholder(s.account_placeholder!.replace("{'@'}", '@'), { exact: true })).toBeVisible()
    await expectTranslated(page, addFeed, lang)
    await shot(page, info, `sns-dialog-${lang}`)
    await addFeed.locator('.p-select').click()
    await expect(page.getByRole('option')).toHaveText(['Instagram'])
    await page.getByRole('option', { name: 'Instagram', exact: true }).click()
    await addFeed.locator('input[type="text"]').first().fill(name)
    const feedPosted = page.waitForResponse((r) => r.url() === `${teamApi}/sns/feeds` && r.request().method() === 'POST')
    await addFeed.getByRole('button', { name: b.save!, exact: true }).click()
    const feedId = ((await (await feedPosted).json()) as { data: { id: number } }).data.id
    undo.set('sns', () => page.request.delete(`${teamApi}/sns/feeds/${feedId}`))
    await toast(page, s.created!)
    const feed = page.locator('main tbody tr', { hasText: name })
    await expect(feed).toContainText('Instagram')
    await expect(feed.locator('.p-tag')).toHaveText(s.active!)
    await expect(feed.locator('td').nth(3)).toHaveText(new RegExp(`^${s.display_count!.replace('{count}', '\\d+')}$`))
    await feed.locator('button:has(.pi-refresh)').click()
    await toast(page, s.previewed!)
    await feed.locator('button:has(.pi-pencil)').click()
    const editFeed = page.getByRole('dialog', { name: s.dialog_edit_title! })
    await editFeed.getByRole('switch').click()
    await editFeed.getByRole('button', { name: b.save!, exact: true }).click()
    await toast(page, s.updated!)
    await expect(editFeed).toBeHidden()
    await expect(feed.locator('.p-tag')).toHaveText(s.inactive!)
    await expectTranslated(page, 'main', lang)
    await shot(page, info, `sns-${lang}`)
    await answerConfirm(
      page, true, s.delete_confirm!.replace("{'@'}", '@').replace('{username}', name),
      () => feed.locator('button:has(.pi-trash)').click(),
    )
    await toast(page, s.deleted!)
    await expect(feed).toHaveCount(0)
    undo.delete('sns')

    // LINE: 未設定 → 3欄を入力して作成 → Webhook URL を表示・コピー → 秘密情報は空欄のまま更新 → 再読込（URL は不変）→ 削除
    const l = m.line_settings!
    await open(page, '/admin/line-settings', lang)
    await heading(page, sidebar.lineSettings!)
    await expect(page.getByText(l.api_settings!, { exact: true })).toBeVisible({ timeout: 60_000 })
    await expectTranslated(page, 'main', lang)
    const saveLine = page.getByRole('button', { name: b.save!, exact: true })
    await expect(saveLine).toBeDisabled()
    await page.getByPlaceholder('1234567890').fill(name)
    const secrets = page.locator('main input[type="password"]')
    await expect(secrets).toHaveCount(2)
    const webhookUrl = page.getByTestId('line-webhook-url')
    await expect(page.getByText(l.webhook_url_after_save!, { exact: true })).toBeVisible()
    await expect(webhookUrl).toHaveCount(0)
    for (const secret of await secrets.all()) await secret.fill(name)
    undo.set('line', () => page.request.delete(`${teamApi}/line/config`))
    await saveLine.click()
    await toast(page, l.saved!)
    await expect(page.getByText(l.configured!.replace('{id}', name), { exact: true })).toBeVisible()
    await expect(page.getByText(l.only_when_changing!, { exact: true })).toHaveCount(2)
    for (const secret of await secrets.all()) await expect(secret).toHaveValue('')
    await expect(webhookUrl).toHaveValue(/^https?:\/\/[^/]+\/api\/v1\/line\/webhook\/[0-9a-f]{64}$/)
    const issuedUrl = await webhookUrl.inputValue()
    await expect(page.getByText(l.webhook_url_hint!, { exact: true })).toBeVisible()
    await page.getByRole('button', { name: l.webhook_url_copy!, exact: true }).click()
    await toast(page, l.webhook_url_copied!)
    expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(issuedUrl)
    const channelId = `${name}-2`
    await page.getByPlaceholder('1234567890').fill(channelId)
    const lineUpdated = page.waitForResponse(
      (r) => r.url() === `${teamApi}/line/config` && r.request().method() === 'PUT',
    )
    await saveLine.click()
    const updateResponse = await lineUpdated
    expect(updateResponse.status()).toBe(200)
    expect(Object.keys(updateResponse.request().postDataJSON()).sort()).toEqual(['channelId', 'notificationEnabled'])
    await open(page, '/admin/line-settings', lang)
    await expect(page.getByText(l.configured!.replace('{id}', channelId), { exact: true })).toBeVisible({ timeout: 60_000 })
    await expect(page.getByPlaceholder('1234567890')).toHaveValue(channelId)
    await expect(webhookUrl).toHaveValue(issuedUrl)
    await expectTranslated(page, 'main', lang)
    await shot(page, info, `line-${lang}`)
    await answerConfirm(page, true, l.delete_confirm!, () => page.getByRole('button', { name: b.delete!, exact: true }).click())
    await toast(page, l.deleted!)
    undo.delete('line')

    // ダッシュボード: 管理コンソールのカードから開き、集計 → モジュールを切り替えて戻す
    const d = m.dashboard!
    await openDashboardFromConsole(page, `/teams/${slug}/admin`, lang)
    await expect(page.getByRole('tab').first()).toHaveText(d.tab_overview!, { timeout: 60_000 })
    await expectTranslated(page, 'main', lang)
    await shot(page, info, `dashboard-${lang}`)
    await page.getByRole('tab', { name: d.tab_modules!, exact: true }).click()
    const moduleName = page.getByTestId(`dashboard-module-${target.module.moduleId}`)
    await expect(moduleName).toBeVisible()
    if (lang === 'ja') await expect(moduleName).toHaveText(target.module.name)
    await expect(page.locator('[data-testid^="dashboard-module-"]'), '選択式の機能がすべて並ぶ').toHaveCount(target.count)
    const moduleSwitch = page.getByTestId(`module-row-${target.module.moduleId}`).getByRole('switch')
    await expect(moduleSwitch).toBeChecked()
    undo.set('module', target.restore)
    for (const [checked, message] of [[false, d.module_disabled!], [true, d.module_enabled!]] as const) {
      await moduleSwitch.click()
      await toast(page, message)
      await expect(moduleSwitch).toBeChecked({ checked })
    }
    undo.delete('module')
    await shot(page, info, `dashboard-modules-${lang}`)
  }).finally(target.cleanup)
})

test('組織 ADMIN: スケジュールのカテゴリの作成・更新・削除と、ダッシュボードの集計が出る', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const res = await page.request.get(`${BE}/api/v1/me/organizations`)
  expect(res.ok()).toBe(true)
  const organizations = ((await res.json()) as { data: { id: number; slug: string; name: string; role: string }[] }).data
  const organization = organizations.find((o) => o.role === 'ADMIN' && o.name === '東京都サッカー協会（テスト）')
  expect(organization, 'ADMIN を務める組織').toBeDefined()

  const m = messages('ja', 'admin_scope')
  const e = m.schedule_settings!
  const b = button('ja')
  const name = `org-category-${Date.now().toString(36)}`
  const categoriesApi = `${BE}/api/v1/organizations/${organization!.id}/event-categories`
  let createdId: number | null = null
  try {
    await open(page, `/admin/schedule-settings?scope=organizations&scopeId=${organization!.id}`, 'ja')
    await page.getByRole('button', { name: e.add!, exact: true }).click()
    const add = page.getByRole('dialog', { name: e.dialog_add_title! })
    await add.locator('input[type="text"]').first().fill(name)
    const posted = page.waitForResponse((r) => r.url() === categoriesApi && r.request().method() === 'POST')
    await add.getByRole('button', { name: b.save!, exact: true }).click()
    const response = await posted
    expect(response.status()).toBe(201)
    createdId = ((await response.json()) as { data: { id: number } }).data.id
    await toast(page, e.created!)
    await page.locator('main tbody tr', { hasText: name }).locator('button:has(.pi-pencil)').click()
    const edit = page.getByRole('dialog', { name: e.dialog_edit_title! })
    const renamed = `${name}-2`
    await edit.locator('input[type="text"]').first().fill(renamed)
    await edit.getByRole('button', { name: b.save!, exact: true }).click()
    await toast(page, e.updated!)
    const row = page.locator('main tbody tr', { hasText: renamed })
    await expect(row).toBeVisible()
    await shot(page, info, 'organization-schedule')
    await answerConfirm(page, true, e.delete_confirm!.replace('{name}', renamed), () => row.locator('button:has(.pi-trash)').click())
    await toast(page, e.deleted!)
    await expect(row).toHaveCount(0)
    createdId = null
  } finally {
    if (createdId !== null) expect((await page.request.delete(`${BE}/api/v1/event-categories/${createdId}`)).ok()).toBe(true)
  }

  await openDashboardFromConsole(page, `/organizations/${organization!.slug}/admin`, 'ja')
  await shot(page, info, 'organization-dashboard')
})

const ja = messages('ja', 'admin_scope')
const jaSidebar = messages('ja', 'org_sidebar', 'orgSidebar') as unknown as Record<string, string>
denyOutsiders({
  '/admin/bulletin-categories': jaSidebar.bulletinCategories!,
  '/admin/schedule-settings': jaSidebar.scheduleSettings!,
  '/admin/line-settings': jaSidebar.lineSettings!,
  '/admin/sns-settings': jaSidebar.snsSettings!,
  '/admin/dashboard': ja.dashboard!.title!,
}, '/api/v1/admin/dashboard', (teamId) => `/api/v1/admin/dashboard?scopeType=TEAM&scopeId=${teamId}`)
