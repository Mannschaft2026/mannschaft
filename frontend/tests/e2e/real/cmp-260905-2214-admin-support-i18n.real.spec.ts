/**
 * 管理画面のお知らせ・異議申立て・フィードバック・ユーザーの i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 6言語それぞれで、4画面の見出し・一覧・絞り込み・ダイアログが訳で出る。ja 以外に日本語の文言が残らず、
 *     どの言語でも未解決のキーが出ない
 *   - お知らせの作成・編集・公開・削除を画面で行い、通知と状態が訳で出る
 *   - ロール横断: お知らせ・異議申立て・ユーザーは SYSTEM_ADMIN 以外、フィードバックは対象チームの管理者以外が
 *     URL 直打ちで入れない
 *
 * 異議申立ての審査、フィードバックの回答、違反のある利用者の履歴は、画面や API から消せないデータが要るため、
 * 単体テスト（support-i18n.spec.ts）で確かめる。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-admin-support-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import {
  BE, LANGS, PASSWORD, button, denyDirectAccess, expectTranslated, loginAsOperator, messages, open, shot,
  switchLanguage, type Lang,
} from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })
test.setTimeout(600_000)

const TEAM_ADMIN = 'e2e-dummy-1@test.mannschaft.local'

const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
const heading = (page: Page, name: string) =>
  expect(page.getByRole('heading', { name, exact: true })).toBeVisible({ timeout: 60_000 })

/** 選択肢を開いて並びを確かめ、閉じる。 */
async function expectOptions(page: Page, index: number, root: string, labels: string[], lang: Lang) {
  await page.locator(`${root} .p-select`).nth(index).click()
  await expect(page.getByRole('option')).toHaveText(labels)
  await expectTranslated(page, '.p-select-overlay', lang)
  await page.keyboard.press('Escape')
  await expect(page.locator('.p-select-overlay')).toHaveCount(0)
}

/** 選択中のチームを、実際に所属するチームにする。 */
async function selectTeam(page: Page) {
  const res = await page.request.get(`${BE}/api/v1/me/teams`)
  expect(res.ok()).toBe(true)
  const team = ((await res.json()) as { data: { id: number; name: string; role: string }[] }).data.find(
    (t) => t.role === 'ADMIN',
  )!
  await page.addInitScript(
    (t) => localStorage.setItem('currentScope', JSON.stringify({ type: 'team', id: String(t.id), name: t.name })),
    team,
  )
  return team
}

test('SYSTEM_ADMIN: 6言語でお知らせ・異議申立て・ユーザーの文言が訳で出る', async ({ page }, info) => {
  await loginAsOperator(page)
  let current: Lang = 'ja'
  // 途中で失敗したときに片付けるお知らせ
  let leftover: number | null = null
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const m = messages(lang, 'admin_support')
      const b = button(lang)

      // お知らせ: 作成 → 編集 → 公開 → 削除
      const a = m.announcements!
      const title = `i18n-${lang}-${Date.now().toString(36)}`
      await open(page, '/admin/announcements', lang)
      await heading(page, a.title!)
      await expectTranslated(page, 'main', lang)
      await page.getByRole('button', { name: a.create_new!, exact: true }).click()
      const createDialog = page.getByRole('dialog', { name: a.dialog_create_title! })
      await createDialog.locator('input[type="text"]').first().fill(title)
      await createDialog.locator('textarea').fill(title)
      await expectTranslated(page, createDialog, lang)
      await expectOptions(page, 0, '.p-dialog', [a.priority_low!, a.priority_normal!, a.priority_high!], lang)
      await expectOptions(page, 1, '.p-dialog', [a.target_all!, a.target_admin!], lang)
      await shot(page, info, `announcement-dialog-${lang}`)
      const posted = page.waitForResponse(
        (r) => r.url().endsWith('/system-admin/announcements') && r.request().method() === 'POST',
      )
      await createDialog.getByRole('button', { name: b.create!, exact: true }).click()
      leftover = ((await (await posted).json()) as { data: { id: number } }).data.id
      await toast(page, a.created!)
      const row = page.locator('main tbody tr', { hasText: title })
      await expect(row).toContainText(a.unpublished!)
      await row.locator('button:has(.pi-pencil)').click()
      const editDialog = page.getByRole('dialog', { name: a.dialog_edit_title! })
      await editDialog.getByRole('button', { name: b.update!, exact: true }).click()
      await toast(page, a.updated!)
      await expect(editDialog).toBeHidden()
      await expectTranslated(page, 'main', lang)
      await shot(page, info, `announcements-${lang}`)
      await row.getByRole('button', { name: a.publish!, exact: true }).click()
      await toast(page, a.published!)
      await expect(row).not.toContainText(a.unpublished!)
      await row.locator('button:has(.pi-trash)').click()
      await toast(page, a.deleted!)
      await expect(row).toHaveCount(0)
      leftover = null

      // 異議申立て: 見出し・一覧・絞り込み
      const ap = m.appeals!
      await open(page, '/admin/appeals', lang)
      await heading(page, ap.title!)
      await expectTranslated(page, 'main', lang)
      await expectOptions(page, 0, 'main', [ap.all!, ap.invited!, ap.pending!, ap.accepted!, ap.rejected!], lang)
      await shot(page, info, `appeals-${lang}`)

      // ユーザー: 一覧と違反履歴ダイアログ
      const u = m.users!
      await open(page, '/admin/users', lang)
      await heading(page, u.title!)
      const history = page.locator('main tbody tr').first().getByRole('button', { name: u.violation_history!, exact: true })
      await expect(history).toBeVisible({ timeout: 60_000 })
      await expectTranslated(page, 'main', lang)
      await shot(page, info, `users-${lang}`)
      await history.click()
      const violations = page.getByRole('dialog', { name: u.violation_history! })
      for (const label of [u.active_warnings!, u.content_deletions!, u.total_violations!, u.yabai_flag!]) {
        await expect(violations.getByText(label, { exact: true })).toBeVisible()
      }
      await expectTranslated(page, violations, lang)
    }
  } finally {
    const cleaned = leftover
      ? await page.request.delete(`${BE}/api/v1/system-admin/announcements/${leftover}`)
      : null
    await switchLanguage(page, current, 'ja')
    if (cleaned) expect(cleaned.ok(), `お知らせ ${leftover} の後始末`).toBe(true)
  }
})

test('チーム ADMIN: 6言語でフィードバックの文言が訳で出る', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  await selectTeam(page)
  let current: Lang = 'ja'
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const f = messages(lang, 'admin_support').feedbacks!
      const loaded = page.waitForResponse((r) => r.url().includes('/api/v1/admin/feedbacks?'))
      await open(page, '/admin/feedbacks', lang)
      expect((await loaded).status()).toBe(200)
      await heading(page, f.title!)
      await expect(page.locator('main th')).toHaveCount(7)
      await expectTranslated(page, 'main', lang)
      await expectOptions(
        page, 0, 'main', [f.all!, f.status_open!, f.status_in_progress!, f.status_responded!, f.status_closed!], lang,
      )
      await shot(page, info, `feedbacks-${lang}`)
    }
  } finally {
    await switchLanguage(page, current, 'ja')
  }
})

const ja = messages('ja', 'admin_support')
denyDirectAccess({
  '/admin/announcements': ja.announcements!.title!,
  '/admin/appeals': ja.appeals!.title!,
  '/admin/users': ja.users!.title!,
})

test('フィードバック: 対象チームに属さない利用者と SYSTEM_ADMIN は、チームを選んでも入れない', async ({ page, browser }) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = await selectTeam(page)
  for (const email of ['e2e-user@test.mannschaft.local', 'e2e-operator@test.mannschaft.local']) {
    const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
    const other = await context.newPage()
    await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
    await other.addInitScript(
      (t) => localStorage.setItem('currentScope', JSON.stringify({ type: 'team', id: String(t.id), name: t.name })),
      team,
    )
    const calls: string[] = []
    other.on('request', (r) => { if (r.url().includes('/api/v1/admin/feedbacks')) calls.push(r.url()) })
    await other.goto('/admin/feedbacks', { waitUntil: 'domcontentloaded', timeout: 180_000 })
    await other.waitForURL(/\/(dashboard|admin)(\/?$|\?)/, { timeout: 60_000 })
    await expect(other.getByRole('heading', { name: ja.feedbacks!.title!, exact: true })).toHaveCount(0)
    expect(calls).toEqual([])
    await context.close()
  }
})
