/**
 * ナレッジベース画面（チーム・組織の /kb）の i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - チームの ADMIN が、一覧・タブ・絞り込み欄・新規ページの入力欄を開き、ページの編集・ブックマーク・ピン留め・
 *     履歴の復元・削除を画面から行い、6言語それぞれで文言と通知が訳で出る。ja 以外に日本語が残らず、
 *     どの言語でも未解決のキーが出ない
 *   - 組織の画面の見出しと、一覧の取得の失敗の通知が6言語で訳で出る
 *   - ロール横断: チームの一般メンバーには管理の操作が出ない。部外者・SYSTEM_ADMIN・未ログインは、URL を直打ちしても
 *     ページの情報を得られない
 *
 * 次は i18n とは別の既存の不具合で、画面から行えない。ページの作成と公開は API で行い、文言は単体テスト
 * （kb-i18n.spec.ts）で確かめる。直ったら、ここでも画面から操作する。
 *   - 作成: BE で必須の slug を画面が送らないため 400 になる
 *   - 公開・アーカイブ: BE は PATCH だが画面は POST で送る
 *   - 検索: BE の必須の引数は keyword だが画面は q で送るため 400 になる（絞り込みの条件も BE が受け取らない）
 *   - 組織: BE に組織用の API が無く、一覧の取得が失敗する
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-kb-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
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

const MEMBER = 'e2e-user@test.mannschaft.local'
/** 別のチーム・組織にだけ属する利用者（他テナント）。 */
const OUTSIDER = 'e2e-dummy-10@test.mannschaft.local'

/** 日本語が残っていないことに加えて、生のキー（例: kb.tree.empty）が出ていないことを確かめる。 */
async function expectTranslated(page: Page, target: Locator, lang: Lang) {
  await expectNoJapanese(page, target, lang)
  const rawKey = /kb\.(common|tree|form|detail)\./
  await expect(target).not.toContainText(rawKey)
  const placeholders = await target.locator('input, textarea').evaluateAll((n) => n.map((e) => e.getAttribute('placeholder') ?? ''))
  expect(placeholders.filter((p) => rawKey.test(p))).toEqual([])
}
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
const named = (scope: Page | Locator, name: string) => scope.getByRole('button', { name, exact: true })
/** 一覧のタブ。アイコンの文字がボタン名に入るため、名前ではなく表示の文字で探す。 */
const tab = (page: Page, label: string) =>
  page.getByRole('main').last().locator('button').filter({ has: page.locator('i.pi'), hasText: new RegExp(`^\\s*${label}\\s*$`) })

type Scope = { slug: string; role: string }
/** ログイン中の利用者が ADMIN を務めるチーム・組織の slug。 */
async function adminSlug(page: Page, kind: 'teams' | 'organizations'): Promise<string> {
  const res = await page.request.get(`${BE}/api/v1/me/${kind}`)
  expect(res.ok()).toBe(true)
  const scope = ((await res.json()) as { data: Scope[] }).data.find((s) => s.role === 'ADMIN')
  expect(scope, `ADMIN を務める ${kind}`).toBeDefined()
  return scope!.slug
}
async function createPage(page: Page, team: string, title: string): Promise<number> {
  const pages = `${BE}/api/v1/teams/${team}/knowledge-base/pages`
  const res = await page.request.post(pages, { data: { title, slug: `i18n-${Date.now()}`, accessLevel: 'ALL_MEMBERS' } })
  expect(res.ok(), `作成 ${res.status()}`).toBe(true)
  const id = ((await res.json()) as { data: { id: number } }).data.id
  const published = await page.request.patch(`${pages}/${id}/publish`)
  expect(published.ok(), `公開 ${published.status()}`).toBe(true)
  return id
}
const removePage = (page: Page, team: string, id: number) =>
  page.request.delete(`${BE}/api/v1/teams/${team}/knowledge-base/pages/${id}`)

test('チームの ADMIN: 6言語でナレッジベースの操作の文言が訳で出る', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = await adminSlug(page, 'teams')
  const org = await adminSlug(page, 'organizations')
  const main = page.getByRole('main').last()
  const dialog = page.getByRole('dialog')
  let current: Lang = 'ja'
  let left: number | null = null
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const m = messages(lang, 'kb')
      const [common, tree, form, detail] = [m.common!, m.tree!, m.form!, m.detail!]
      const b = button(lang)
      const name = `i18n ${lang} ${Date.now()}`
      left = await createPage(page, team, name)

      // 一覧: 絞り込み欄・タブ・新規ページの入力欄
      await open(page, `/teams/${team}/kb`, lang)
      await expect(page.getByRole('heading', { name: common.title!, exact: true })).toBeVisible({ timeout: 60_000 })
      const item = main.getByRole('button').filter({ hasText: name })
      await expect(item).toContainText(common.status_published!)
      await named(page, tree.filter_closed!).click()
      await expect(named(page, tree.filter_open!)).toBeVisible()
      for (const text of [tree.author!, tree.period_from!, tree.period_to!, tree.clear_filter!]) await expect(main).toContainText(text)
      await expectTranslated(page, main, lang)
      await shot(page, info, `${lang}-list`)
      await tab(page, tree.tab_recent!).click()
      await expect(item).toContainText(tree.access_everyone!)
      await expectTranslated(page, main, lang)
      await shot(page, info, `${lang}-recent`)
      await tab(page, tree.tab_pinned!).click()
      await expect(item).toHaveCount(0)
      await expect(main).toContainText(tree.empty!)
      await named(page, common.new_page!).click()
      await expect(dialog).toContainText(form.parent!)
      await dialog.locator('.p-select').first().click()
      await page.getByRole('option', { name: common.access_custom!, exact: true }).click()
      await expect(dialog).toContainText(form.custom_notice!)
      await expectTranslated(page, dialog, lang)
      await shot(page, info, `${lang}-form`)
      await named(dialog, b.cancel!).click()
      await expect(dialog).toHaveCount(0)

      // 詳細: ブックマーク・ピン留め・編集・履歴の復元・削除
      await tab(page, tree.tab_tree!).click()
      await item.click()
      await expect(page.getByRole('heading', { name, exact: true })).toBeVisible()
      await expect(main).toContainText(detail.no_body!)
      await expect(main).toContainText(common.access_all_members!)
      await expect(named(main, detail.archive!)).toBeVisible()
      await named(main, detail.bookmark!).click()
      await toast(page, detail.favorited!)
      await named(main, detail.unbookmark!).click()
      await toast(page, detail.unfavorited!)
      await named(main, detail.pin!).click()
      await toast(page, detail.pinned!)
      await named(main, detail.unpin!).click()
      await toast(page, detail.unpinned!)
      await named(main, b.edit!).click()
      await expect(dialog).toContainText(form.edit_title!)
      await dialog.getByPlaceholder(form.body_placeholder!, { exact: true }).fill('OK')
      await expectTranslated(page, dialog, lang)
      await named(dialog, b.update!).click()
      await toast(page, form.updated!)
      await expect(main).toContainText('OK')
      await named(main, detail.history!).click()
      await expect(main).toContainText(detail.history_heading!)
      await expect(named(main, detail.restore!).first()).toBeVisible()
      await expectTranslated(page, main, lang)
      await shot(page, info, `${lang}-detail`)
      await named(main, detail.restore!).last().click()
      await toast(page, detail.restored!)
      await page.getByRole('heading', { name, exact: true }).waitFor()
      await expect(named(main, b.delete!)).toBeVisible()
      await named(main, b.delete!).click()
      await toast(page, detail.deleted!)
      left = null
      await expect(item).toHaveCount(0)

      // 組織（一覧の取得は既存の不具合で失敗するので、見出しと失敗の通知だけを見る）
      await open(page, `/organizations/${org}/kb`, lang)
      await expect(page.getByRole('heading', { name: common.title!, exact: true })).toBeVisible({ timeout: 60_000 })
      await toast(page, tree.load_failed!)
      await expectTranslated(page, main, lang)
    }
  } finally {
    if (left) await removePage(page, team, left)
    await switchLanguage(page, current, 'ja')
  }
})

test('一般メンバーに管理の操作は出ず、部外者・SYSTEM_ADMIN・未ログインはページの情報を得られない', async ({ page, browser }) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = await adminSlug(page, 'teams')
  const { common, detail } = messages('ja', 'kb') as Record<string, Record<string, string>>
  const title = `i18n role ${Date.now()}`
  const id = await createPage(page, team, title)
  const edit = button('ja').edit!
  try {
    // e2e-user はこのチームの一般メンバー
    for (const email of [MEMBER, OUTSIDER, OPERATOR, null]) {
      const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
      const other = await context.newPage()
      if (email) await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
      const statuses: number[] = []
      other.on('response', (r) => {
        if (r.url().includes('/knowledge-base/') && r.request().method() !== 'OPTIONS') statuses.push(r.status())
      })
      // ボタンの出し分けは権限の取得後に決まるので、応答を待ってから確かめる
      const permissions = email === MEMBER
        ? other.waitForResponse((r) => r.url().endsWith('/me/permissions'), { timeout: 60_000 })
        : null
      await other.goto(`/teams/${team}/kb`, { waitUntil: 'domcontentloaded', timeout: 180_000 })
      if (!email) await other.waitForURL(/\/login/, { timeout: 60_000 })
      else if (email === MEMBER) {
        await other.getByRole('button').filter({ hasText: title }).click({ timeout: 60_000 })
        await expect(named(other, detail!.bookmark!)).toBeVisible()
        await permissions
        for (const name of [edit, detail!.archive!, detail!.pin!, detail!.history!]) await expect(named(other, name)).toHaveCount(0)
        await named(other, detail!.back_to_list!).click()
        await expect(other.getByRole('button').filter({ hasText: title })).toBeVisible()
      } else {
        // 画面ごと「見つかりません」になるか、画面の枠は開いても（SYSTEM_ADMIN）中身の取得を BE が拒む
        await expect.poll(async () => statuses.length > 0 || await other.getByTestId('scope-not-found').isVisible(), { timeout: 60_000 }).toBe(true)
      }
      if (email !== MEMBER) {
        // 画面の判定によらず、API が拒むことを直接も確かめる
        for (const path of ['pages', `pages/${id}`]) {
          const res = await other.request.get(`${BE}/api/v1/teams/${team}/knowledge-base/${path}`)
          expect(email ? [403, 404] : [401], `${email} ${path}`).toContain(res.status())
        }
        await expect(other.getByText(title)).toHaveCount(0)
        expect(statuses.filter((s) => s < 400), String(email)).toEqual([])
      }
      await expect(named(other, common!.new_page!)).toHaveCount(0)
      await context.close()
    }
  } finally {
    await removePage(page, team, id)
  }
})
