/**
 * ブログの作成・編集・詳細・設定（/blog・/blog/posts/{id}/edit・/me/blog/settings）の i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - チームの ADMIN が、個人の記事とチームの記事を画面から作成・保存・公開し、ブログ設定を保存する。
 *     6言語それぞれで文言と通知が訳で出る。ja 以外に日本語が残らず、どの言語でも未解決のキーが出ない
 *   - ロール横断: 他人・SYSTEM_ADMIN・未ログインは、編集画面の URL を直打ちしても記事の内容を得られない。
 *     チームの一般メンバーの「投稿先」にそのチームは出ない
 *
 * 次は画面から作れないため、単体テスト（blog-i18n.spec.ts）で確かめる。
 *   - 却下・セルフレビュー待ちの記事（BE にその状態へ移す経路が無い）
 *   - シリーズの表示と関連記事（BE の記事の応答と一覧の引数が画面と食い違い、表示されない・絞り込まれない）
 * /blog を直接開くと所属一覧が読み込まれず、「投稿先」に個人しか出ない（既存の不具合）。ダッシュボードから進む。
 * Markdown エディタは、使い方・目次・プレビューを開いた状態の文言と、ツールバーが本文へ差し込む文言も確かめる。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-blog-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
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

const MEMBER = 'e2e-user@test.mannschaft.local'
/** 別のチーム・組織にだけ属する利用者（他テナント）。 */
const OUTSIDER = 'e2e-dummy-10@test.mannschaft.local'

/** 日本語が残っていないことに加えて、生のキー（例: blog_pages.edit.title）が出ていないことを確かめる。 */
async function expectTranslated(page: Page, target: Locator, lang: Lang) {
  await expectNoJapanese(page, target, lang)
  await expect(target).not.toContainText(/(blog(_pages)?|markdown_editor)\.[a-z]+\./i)
}
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
const named = (scope: Page | Locator, name: string) => scope.getByRole('button', { name, exact: true })
const removePost = (page: Page, id: number) => page.request.delete(`${BE}/api/v1/users/me/blog/posts/${id}`)

type Team = { slug: string; role: string; name: string; nickname1?: string | null }
async function teams(page: Page): Promise<Team[]> {
  const res = await page.request.get(`${BE}/api/v1/me/teams`)
  expect(res.ok()).toBe(true)
  return ((await res.json()) as { data: Team[] }).data
}
async function adminTeam(page: Page): Promise<string> {
  const team = (await teams(page)).find((t) => t.role === 'ADMIN')
  expect(team, 'ADMIN を務めるチーム').toBeDefined()
  return team!.nickname1 || team!.name
}
/** /blog の「新規記事」のダイアログを開く。所属一覧を読み込むダッシュボードを経由する（理由は冒頭のコメント）。 */
async function openCreateDialog(page: Page, lang: Lang): Promise<Locator> {
  const teamsLoaded = page.waitForResponse((r) => r.url().endsWith('/api/v1/me/teams'), { timeout: 60_000 })
  await open(page, '/dashboard', lang)
  await teamsLoaded
  await page.locator('a[href="/blog"]').first().click()
  await page.waitForURL(/\/blog$/, { timeout: 60_000 })
  await page.getByRole('main').last().getByRole('button', { name: messages(lang, 'common', 'blog').post!.createNew! }).first().click()
  const dialog = page.getByRole('dialog')
  await expect(dialog).toContainText(messages(lang, 'blog_pages').create!.title!)
  return dialog
}
/** Markdown エディタの使い方・プレビューを開いて文言を確かめ、見本の差し込みが表示言語になることを確かめる。 */
async function checkEditor(page: Page, info: TestInfo, lang: Lang) {
  const { toolbar, help, preview, sample, toc } = messages(lang, 'markdown_editor') as Record<string, Record<string, string>>
  const editor = page.locator('.editor-root')
  const tool = (title: string) => editor.locator(`button[title="${title}"]`)
  await expect(editor).toContainText(toc!.start!, { timeout: 60_000 })
  await expect(editor.locator('textarea')).toHaveAttribute('placeholder', new RegExp(`^${sample!.start!.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}`))
  // 目次の見出し行（幅210px）が1行に収まり、閉じるボタンが押し出されない
  const header = editor.locator('.toc-header')
  expect(await header.evaluate((el) => el.scrollWidth - el.clientWidth), `${lang} の目次の見出しのはみ出し`).toBeLessThanOrEqual(0)
  expect((await header.boundingBox())!.height, `${lang} の目次の見出しの高さ`).toBeLessThan(40)
  await shot(page, info, `${lang}-editor`)
  await tool(toolbar!.show_preview!).click()
  await expect(editor).toContainText(preview!.empty!)
  await tool(help!.title!).click()
  await expect(editor).toContainText(help!.shortcut_save!)
  await expectTranslated(page, editor, lang)
  // 開ききってから、訳が長い言語でも表が横にはみ出さないことを確かめる
  await expect(editor.locator('.help-slide-enter-active')).toHaveCount(0)
  const body = editor.locator('.help-panel > .overflow-y-auto')
  expect(await body.evaluate((el) => el.scrollWidth - el.clientWidth), `${lang} の使い方のはみ出し`).toBeLessThanOrEqual(0)
  await shot(page, info, `${lang}-editor-help`)
  for (const [name, ratio] of [['sync', 0.4], ['table', 0.75]] as const) {
    await body.evaluate((el, r) => { el.scrollTop = (el.scrollHeight - el.clientHeight) * r }, ratio)
    await shot(page, info, `${lang}-editor-${name}`)
  }
  // 使い方パネルはエディタの中に収まり、画面のヘッダーに隠れずに閉じられる
  const [outer, panel] = [await editor.boundingBox(), await editor.locator('.help-panel').boundingBox()]
  expect(panel!.y).toBeGreaterThanOrEqual(outer!.y)
  await editor.locator('.help-panel button').first().click()
  await expect(editor.locator('.help-panel')).toHaveCount(0)
  await editor.locator('.preview-pane .close-btn').click()
  await tool(toolbar!.insert_toc!).click()
  await expect(editor.locator('textarea')).toHaveValue(new RegExp(`<summary>${toc!.title!}</summary>`))
}

test('チームの ADMIN: 6言語でブログの作成・編集・公開・設定の文言が訳で出る', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = await adminTeam(page)
  let current: Lang = 'ja'
  const left: number[] = []
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const { create, edit, settings } = messages(lang, 'blog_pages') as Record<string, Record<string, string>>
      const blog = messages(lang, 'common', 'blog')
      const b = button(lang)
      const main = page.getByRole('main').last()

      for (const scope of [create!.scope_personal!, create!.scope_team!.replace('{name}', team)]) {
        // 作成のダイアログ
        const dialog = await openCreateDialog(page, lang)
        for (const text of [blog.post!.titleLabel!, create!.scope!, create!.draft_note!, create!.scope_personal!]) {
          await expect(dialog).toContainText(text)
        }
        await expect(named(dialog, b.cancel!)).toBeVisible()
        await expectTranslated(page, dialog, lang)
        const isTeam = scope !== create!.scope_personal
        if (!isTeam) await shot(page, info, `${lang}-create`)
        else {
          await dialog.locator('.p-select').click()
          await page.getByRole('option', { name: scope, exact: true }).click()
        }
        await dialog.getByPlaceholder(create!.title_placeholder!, { exact: true }).fill(`i18n ${lang} ${Date.now()}`)
        await dialog.getByRole('button', { name: create!.submit! }).click()
        await page.waitForURL(/\/blog\/posts\/\d+\/edit/, { timeout: 60_000 })
        left.push(Number(/posts\/(\d+)/.exec(page.url())![1]))

        // 編集画面
        const heading = main.getByText(edit!.title!, { exact: true })
        await expect(heading).toBeVisible({ timeout: 60_000 })
        await expect(main.getByText(edit!.save_shortcut!, { exact: true })).toBeVisible()
        await expect(main.getByPlaceholder(edit!.title_placeholder!, { exact: true })).toBeVisible()
        if (isTeam) await expect(main).toContainText(edit!.announcement_note!)
        else await expect(main.getByText(edit!.announcement_note!)).toHaveCount(0)
        await expect(main.locator('.editor-root')).toBeVisible({ timeout: 60_000 })
        await expectTranslated(page, main, lang)
        await shot(page, info, `${lang}-edit-${isTeam ? 'team' : 'personal'}`)
        if (!isTeam) await checkEditor(page, info, lang)
        await main.locator('.editor-root textarea').fill('OK')
        await named(main, b.save!).click()
        await toast(page, edit!.saved!)
        if (!isTeam) {
          await main.getByTestId('blog-publish-now-button').click()
          await toast(page, edit!.published!)
          // 公開した記事の詳細
          const saved = await page.request.get(`${BE}/api/v1/users/me/blog/posts/${left.at(-1)}`)
          const { content, scope: owner } = ((await saved.json()) as { data: { content: { slug: string; title: string }; scope: { userId: number } } }).data
          await open(page, `/users/${owner.userId}/blog/posts/${encodeURIComponent(content.slug)}`, lang)
          await expect(main).toContainText(content.title, { timeout: 60_000 })
          await expect(main).toContainText(blog.post!.publishedAt!)
          await expectTranslated(page, main, lang)
        }
      }

      // 設定
      await open(page, '/me/blog/settings', lang)
      await expect(main).toContainText(settings!.display_name!, { timeout: 60_000 })
      for (const placeholder of [settings!.display_name_placeholder!, settings!.bio_placeholder!]) {
        await expect(main.getByPlaceholder(placeholder, { exact: true })).toBeVisible()
      }
      await main.getByRole('switch').click()
      await expect(main).toContainText(settings!.review_hours!)
      await expect(main).toContainText(settings!.review_hours_note!)
      await expect(main.getByRole('spinbutton')).toHaveValue(`24 ${settings!.hours_unit!}`)
      await expectTranslated(page, main, lang)
      await shot(page, info, `${lang}-settings`)
      await main.getByRole('button', { name: blog.post!.saveSettings! }).click()
      await toast(page, blog.scopeSettings!.saved!)
    }
  } finally {
    for (const id of left) expect((await removePost(page, id)).ok(), `記事 ${id} の後始末`).toBe(true)
    await switchLanguage(page, current, 'ja')
  }
})

test('他人・SYSTEM_ADMIN・未ログインは編集画面から記事の内容を得られず、一般メンバーの投稿先に管理しないチームは出ない', async ({ page, browser }) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const title = `i18n role ${Date.now()}`
  const created = await page.request.post(`${BE}/api/v1/users/me/blog/posts`, { data: { title, body: 'secret' } })
  expect(created.ok(), `作成 ${created.status()}`).toBe(true)
  const id = ((await created.json()) as { data: { id: number } }).data.id
  const { create, edit } = messages('ja', 'blog_pages') as Record<string, Record<string, string>>
  try {
    for (const email of [MEMBER, OUTSIDER, OPERATOR, null]) {
      const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
      const other = await context.newPage()
      if (email) await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
      await other.goto(`/blog/posts/${id}/edit`, { waitUntil: 'domcontentloaded', timeout: 180_000 })
      if (!email) await other.waitForURL(/\/login/, { timeout: 60_000 })
      else await expect(other.getByTestId('blog-load-error')).toBeVisible({ timeout: 60_000 })
      await expect(other.getByText(title)).toHaveCount(0)
      await expect(other.getByPlaceholder(edit!.title_placeholder!)).toHaveCount(0)
      const res = await other.request.get(`${BE}/api/v1/blog/posts/${id}/edit-source`)
      expect(email ? [403, 404] : [401], String(email)).toContain(res.status())

      if (email === MEMBER) {
        const mine = await teams(other)
        const notManaged = mine.filter((t) => t.role === 'MEMBER')
        expect(notManaged.length, '一般メンバーとして属するチーム').toBeGreaterThan(0)
        const dialog = await openCreateDialog(other, 'ja')
        await dialog.locator('.p-select').click()
        await expect(other.getByRole('option', { name: create!.scope_personal!, exact: true })).toBeVisible()
        for (const t of notManaged) {
          await expect(other.getByRole('option', { name: create!.scope_team!.replace('{name}', t.nickname1 || t.name), exact: true })).toHaveCount(0)
        }
      }
      await context.close()
    }
  } finally {
    await removePost(page, id)
  }
})
