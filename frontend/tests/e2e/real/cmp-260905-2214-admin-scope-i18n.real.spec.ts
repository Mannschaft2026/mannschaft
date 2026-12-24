/**
 * チーム・組織の管理者が使う設定画面（掲示板カテゴリ・スケジュール・LINE・SNS・管理者ダッシュボード）の i18n
 * （直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 6言語それぞれで、5画面の見出し・一覧・ダイアログ・確認文が訳で出る。ja 以外に日本語の文言が残らず、
 *     どの言語でも未解決のキーが出ない
 *   - 掲示板のカテゴリ、SNS フィード、LINE 設定を画面で作成・編集・削除し、通知が訳で出る
 *   - ロール横断: 対象チームに属さない利用者と SYSTEM_ADMIN は、チームを選んで URL を直打ちしても入れない
 *
 * SNS の「X」は、BE が受け付けないため選択肢の表示だけを見る。
 * スケジュールのカテゴリの保存・削除と、ダッシュボードの集計・モジュールの切替は、画面と BE の契約が合わず動かない
 * （i18n とは別の既存の不具合）。その通知の文言は単体テスト（scope-i18n.spec.ts）で確かめる。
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

test('チーム ADMIN: 6言語で5画面の文言が訳で出て、操作の通知も訳で出る', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = await adminTeam(page)
  await selectTeam(page, team)
  const teamApi = `${BE}/api/v1/teams/${team.id}`
  expect((await page.request.get(`${teamApi}/line/config`)).status(), '対象チームに LINE 設定が無い').toBe(404)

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

    // スケジュールのカテゴリ: API で用意し、一覧・追加・編集のダイアログと削除の確認文まで
    const e = m.schedule_settings!
    const seeded = await page.request.post(`${teamApi}/event-categories`, {
      data: { name, color: '#3B82F6', isDayOffCategory: false },
    })
    expect(seeded.status()).toBe(201)
    const eventCategoryId = ((await seeded.json()) as { data: { id: number } }).data.id
    const removeSeeded = () => page.request.delete(`${BE}/api/v1/event-categories/${eventCategoryId}`)
    undo.set('schedule', removeSeeded)
    await open(page, '/admin/schedule-settings', lang)
    await heading(page, sidebar.scheduleSettings!)
    const eventCategory = page.locator('main tbody tr', { hasText: name })
    await expect(eventCategory).toBeVisible({ timeout: 60_000 })
    await expectTranslated(page, 'main', lang)
    await shot(page, info, `schedule-${lang}`)
    await page.getByRole('button', { name: e.add!, exact: true }).click()
    const addEvent = page.getByRole('dialog', { name: e.dialog_add_title! })
    await expect(addEvent.getByPlaceholder(e.name_placeholder!, { exact: true })).toBeVisible()
    await expectTranslated(page, addEvent, lang)
    await shot(page, info, `schedule-dialog-${lang}`)
    await addEvent.getByRole('button', { name: b.cancel!, exact: true }).click()
    await expect(addEvent).toBeHidden()
    await eventCategory.locator('button:has(.pi-pencil)').click()
    const editEvent = page.getByRole('dialog', { name: e.dialog_edit_title! })
    await expect(editEvent.getByRole('button', { name: b.save!, exact: true })).toBeVisible()
    await editEvent.getByRole('button', { name: b.cancel!, exact: true }).click()
    await expect(editEvent).toBeHidden()
    await answerConfirm(page, false, e.delete_confirm!.replace('{name}', name), () => eventCategory.locator('button:has(.pi-trash)').click())
    expect((await removeSeeded()).ok()).toBe(true)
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
    await expect(page.getByRole('option')).toHaveText(['Instagram', s.provider_x!])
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

    // LINE: 未設定 → 保存 → 設定済みの表示 → 削除
    const l = m.line_settings!
    await open(page, '/admin/line-settings', lang)
    await heading(page, sidebar.lineSettings!)
    await expect(page.getByText(l.api_settings!, { exact: true })).toBeVisible({ timeout: 60_000 })
    await expectTranslated(page, 'main', lang)
    await page.getByPlaceholder('1234567890').fill(name)
    for (const secret of await page.locator('main input[type="password"]').all()) await secret.fill(name)
    undo.set('line', () => page.request.delete(`${teamApi}/line/config`))
    await page.getByRole('button', { name: b.save!, exact: true }).click()
    await toast(page, l.saved!)
    await expect(page.getByText(l.configured!.replace('{id}', name), { exact: true })).toBeVisible()
    await expect(page.getByText(l.only_when_changing!, { exact: true })).toHaveCount(2)
    await expectTranslated(page, 'main', lang)
    await shot(page, info, `line-${lang}`)
    await answerConfirm(page, true, l.delete_confirm!, () => page.getByRole('button', { name: b.delete!, exact: true }).click())
    await toast(page, l.deleted!)
    undo.delete('line')

    // ダッシュボード: 見出しとタブ
    const d = m.dashboard!
    await open(page, '/admin/dashboard', lang)
    await heading(page, d.title!)
    await expect(page.getByRole('tab').first()).toHaveText(d.tab_overview!, { timeout: 60_000 })
    await expectTranslated(page, 'main', lang)
    await page.getByRole('tab', { name: d.tab_modules!, exact: true }).click()
    await shot(page, info, `dashboard-${lang}`)
  })
})

const ja = messages('ja', 'admin_scope')
const jaSidebar = messages('ja', 'org_sidebar', 'orgSidebar') as unknown as Record<string, string>
denyOutsiders({
  '/admin/bulletin-categories': jaSidebar.bulletinCategories!,
  '/admin/schedule-settings': jaSidebar.scheduleSettings!,
  '/admin/line-settings': jaSidebar.lineSettings!,
  '/admin/sns-settings': jaSidebar.snsSettings!,
  '/admin/dashboard': ja.dashboard!.title!,
})
