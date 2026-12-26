/**
 * インシデント画面（組織の /incidents と、チーム・組織が共用する部品）の i18n（直書きの解消）— 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 組織の ADMIN が、カテゴリの作成・編集・削除と、インシデントの報告・状態の変更・担当者の割当・削除を画面から行い、
 *     6言語それぞれで文言と通知が訳で出る。ja 以外に日本語が残らず、どの言語でも未解決のキーが出ない
 *   - ロール横断: チームの一般メンバーには「報告」だけが出て、管理の操作は出ない。部外者・所属を持たない SYSTEM_ADMIN・未ログインは、
 *     URL を直打ちしてもインシデントの情報を得られない
 *
 * チームの画面の見出しは、ワークフローの spec（cmp-260905-2214-workflows-i18n.real.spec.ts）で確かめる。
 * 状態は、報告直後の「報告済み」から「受付済み」「対応中」の順に変え、コメントが履歴に残ることも確かめる。
 * カテゴリの説明・アイコン・カラー・表示順は、保存して開き直しても残ることを確かめる。
 * 一連の状態遷移は incident-lifecycle.real.spec.ts で確かめる。
 * SYSTEM_ADMIN を無条件で通す分岐は CMP-261225-1240 で撤去済みで、所属しないチーム・組織では部外者と同じ応答になる
 * （docs/security/03_role_authority_model.md §3.6）。
 * 失敗の通知・SLA超過・コメントの表示は、単体テスト（incident-i18n.spec.ts）で確かめる。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-incidents-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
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

/** 日本語が残っていないことに加えて、生のキー（例: incident.page.title）が出ていないことを確かめる。 */
async function expectTranslated(page: Page, target: Locator, lang: Lang, values: string[] = []) {
  await expectNoJapanese(page, target, lang, values)
  const rawKey = /incident\.(page|list|form|detail|category)\./
  await expect(target).not.toContainText(rawKey)
  const placeholders = await target.locator('input, textarea').evaluateAll((n) => n.map((e) => e.getAttribute('placeholder') ?? ''))
  expect(placeholders.filter((p) => rawKey.test(p))).toEqual([])
}
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
const named = (scope: Page | Locator, name: string) => scope.getByRole('button', { name, exact: true })
async function choose(page: Page, select: Locator, name: string) {
  await select.click()
  await page.getByRole('option', { name, exact: true }).click()
}

type Scope = { slug: string; role: string }
/** ログイン中の利用者が ADMIN を務めるチーム・組織の slug。 */
async function adminSlug(page: Page, kind: 'teams' | 'organizations'): Promise<string> {
  const res = await page.request.get(`${BE}/api/v1/me/${kind}`)
  expect(res.ok()).toBe(true)
  const scope = ((await res.json()) as { data: Scope[] }).data.find((s) => s.role === 'ADMIN')
  expect(scope, `ADMIN を務める ${kind}`).toBeDefined()
  return scope!.slug
}

test('組織の ADMIN: 6言語でカテゴリとインシデントの操作の文言が訳で出る', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const org = await adminSlug(page, 'organizations')
  const me = (await (await page.request.get(`${BE}/api/v1/users/me`)).json()) as { data: { id: number } }
  let current: Lang = 'ja'
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const m = messages(lang, 'incident')
      const [common, list, form, detail, category] = [m.page!, m.list!, m.form!, m.detail!, m.category!]
      const b = button(lang)
      const name = `i18n ${lang} ${Date.now()}`
      const main = page.getByRole('main').last()
      const dialog = page.getByRole('dialog')

      await open(page, `/organizations/${org}/incidents`, lang)
      await expect(page.getByRole('heading', { name: common.title!, exact: true, level: 1 })).toBeVisible({ timeout: 60_000 })
      await expect(page.getByRole('heading', { name: common.title!, exact: true, level: 2 })).toBeVisible()

      // カテゴリの作成・編集
      await named(page, common.category_manage!).click()
      await expect(dialog).toContainText(common.category_manage!)
      await named(dialog, category.create_new!).click()
      await expectTranslated(page, dialog, lang)
      await shot(page, info, `${lang}-category-form`)
      await dialog.getByPlaceholder(category.name_placeholder!, { exact: true }).fill(name)
      await dialog.locator('input[placeholder="24"]').fill('1')
      const description = `desc ${Date.now()}`
      const fields: [Locator, string][] = [
        [dialog.getByPlaceholder(category.description_placeholder!, { exact: true }), description],
        [dialog.locator('input[placeholder="pi pi-tag"]'), 'pi pi-wrench'],
        [dialog.locator('input[placeholder="#3B82F6"]'), '#EF4444'],
        [dialog.locator('input[placeholder="0"]'), '7'],
      ]
      for (const [field, value] of fields) await field.fill(value)
      await named(dialog, b.create!).click()
      await toast(page, category.created!)
      const card = dialog.locator('div.rounded-lg.border').filter({ hasText: name })
      await expect(card).toContainText(category.sla_hours_value!.replace('{hours}', '1'))
      await expectTranslated(page, dialog, lang)
      await shot(page, info, `${lang}-category-list`)
      await card.locator('button:has(.pi-pencil)').click()
      await expect(dialog.getByText(category.active!, { exact: true })).toBeVisible()
      await named(dialog, b.update!).click()
      await toast(page, category.updated!)
      await page.keyboard.press('Escape')
      await expect(dialog).toHaveCount(0)

      // 開き直しても、説明・アイコン・カラー・表示順が残る
      await named(page, common.category_manage!).click()
      await expect(card).toContainText(description)
      await expect(card.locator('i.pi-wrench')).toBeVisible()
      await card.locator('button:has(.pi-pencil)').click()
      for (const [field, value] of fields) await expect(field).toHaveValue(value)
      await page.keyboard.press('Escape')
      await expect(dialog).toHaveCount(0)

      // 報告
      await named(page, list.report!).click()
      await expect(dialog).toContainText(form.report_title!)
      await expect(dialog).toContainText(form.uncategorized!)
      await expectTranslated(page, dialog, lang)
      await shot(page, info, `${lang}-report`)
      await dialog.getByPlaceholder(form.title_placeholder!, { exact: true }).fill(name)
      await choose(page, dialog.locator('.p-select').nth(0), name)
      await choose(page, dialog.locator('.p-select').nth(1), common.priority_critical!)
      await named(dialog, list.report!).click()
      await toast(page, form.reported!)
      const row = page.getByRole('button').filter({ hasText: name })
      await expect(row).toContainText(common.priority_critical!)
      await expect(row).toContainText(common.status_reported!)
      // カテゴリの SLA が1時間なので「SLA間近」と期限が出る
      await expect(row).toContainText(list.sla_approaching!)
      await expect(row).toContainText(list.deadline!.replace('{date}', '').trim())
      await expectTranslated(page, main, lang)
      await shot(page, info, `${lang}-list`)

      // 詳細: 状態の変更・担当者の割当
      await row.click()
      await expect(page.getByRole('heading', { name, exact: true })).toBeVisible()
      await expect(main).toContainText(detail.no_description!)
      await expect(main).toContainText(detail.no_comments!)
      const status = main.getByTestId('incident-status')
      await expect(status).toHaveText(common.status_reported!)
      // 履歴の変更者名は登録された値なので、翻訳の確認から除く
      const incidentId = new URL(page.url()).searchParams.get('incidentId')
      const histories = (await (await page.request.get(`${BE}/api/v1/incidents/${incidentId}/status-histories`)).json()) as
        { data: { user: { displayName: string } }[] }
      const users = histories.data.map((h) => h.user.displayName)
      await expectTranslated(page, main, lang, users)
      const history = main.getByTestId('incident-status-history')
      await expect(history).toContainText(detail.status_history!)
      for (const [next, comment] of [
        [common.status_acknowledged!, `ack ${Date.now()}`],
        [common.status_in_progress!, `start ${Date.now()}`],
      ] as const) {
        await named(page, detail.change_status!).click()
        await expectTranslated(page, dialog, lang)
        await shot(page, info, `${lang}-status`)
        await choose(page, dialog.locator('.p-select'), next)
        await dialog.getByPlaceholder(detail.status_reason!, { exact: true }).fill(comment)
        await named(dialog, detail.change!).click()
        await toast(page, detail.status_changed!)
        await expect(status).toHaveText(next)
        await expect(history).toContainText(comment)
        await expect(dialog).toHaveCount(0)
      }
      await named(page, detail.assign!).click()
      await expectTranslated(page, dialog, lang)
      // 候補は「姓 名」で出る（/users/me の displayName はニックネーム）
      const candidates = await page.request.get(`${BE}/api/v1/incidents/${incidentId}/assignee-candidates`)
      expect(candidates.status()).toBe(200)
      const assignee = ((await candidates.json()) as { data: { userId: number; displayName: string | null }[] }).data
        .find((candidate) => candidate.userId === me.data.id)
      expect(assignee?.displayName, '自分が候補に名前付きで出る').toBeTruthy()
      await choose(page, dialog.locator('.p-select'), assignee!.displayName!)
      await named(dialog, detail.assign_submit!).click()
      await toast(page, detail.assigned!)
      await expect(dialog).toHaveCount(0)
      await shot(page, info, `${lang}-detail`)

      // 状態で絞り込む
      await named(page, detail.back_to_list!).click()
      await choose(page, main.locator('.p-select').first(), common.status_closed!)
      await expect(row).toHaveCount(0)
      await choose(page, main.locator('.p-select').first(), common.status_in_progress!)
      await row.click()

      // 片付けを兼ねて、画面から削除する
      await named(page, b.delete!).click()
      await named(page.locator('.p-confirmdialog'), b.delete!).click()
      await toast(page, detail.deleted!)
      await expect(row).toHaveCount(0)
      await named(page, common.category_manage!).click()
      await card.locator('button:has(.pi-trash)').click()
      await named(page.locator('.p-confirmdialog'), b.delete!).click()
      await toast(page, category.deleted!)
      await expect(card).toHaveCount(0)
      await page.keyboard.press('Escape')
    }
  } finally {
    await switchLanguage(page, current, 'ja')
  }
})

test('一般メンバーには報告だけが出て管理の操作は出ず、部外者・所属しない SYSTEM_ADMIN・未ログインはインシデントの情報を得られない', async ({ page, browser }) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = `/teams/${await adminSlug(page, 'teams')}/incidents`
  const org = `/organizations/${await adminSlug(page, 'organizations')}/incidents`
  const { page: common, list } = messages('ja', 'incident') as Record<string, Record<string, string>>
  // e2e-user はこのチームの一般メンバーで、この組織には属さない。
  // OPERATOR（SYSTEM_ADMIN）はどちらにも属さないので、部外者と同じ結果になる
  for (const [email, path] of [
    [MEMBER, team], [MEMBER, org], [OPERATOR, team], [OPERATOR, org], [null, team], [null, org],
  ] as const) {
    const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
    const other = await context.newPage()
    if (email) await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
    const allowed: string[] = []
    other.on('response', (r) => { if (r.url().includes('/api/v1/incidents') && r.ok()) allowed.push(r.url()) })
    // ボタンの出し分けは権限の取得後に決まるので、応答を待ってから確かめる
    const permissions = email
      ? other.waitForResponse((r) => r.url().endsWith('/me/permissions'), { timeout: 60_000 })
      : null
    await other.goto(path, { waitUntil: 'domcontentloaded', timeout: 180_000 })
    if (!email) await other.waitForURL(/\/login/, { timeout: 60_000 })
    else if (email === MEMBER && path === team) {
      await expect(other.getByRole('heading', { name: common!.title!, level: 2 })).toBeVisible({ timeout: 60_000 })
      await expect.poll(() => allowed.length).toBeGreaterThan(0)
    } else {
      // 画面ごと「見つかりません」になるか、画面は開いても一覧の取得を BE が拒む
      const denied = other.getByTestId('scope-not-found').or(other.getByText(list!.load_failed!, { exact: true }))
      await expect(denied).toBeVisible({ timeout: 60_000 })
    }
    await permissions
    await expect(named(other, list!.report!)).toHaveCount(email === MEMBER && path === team ? 1 : 0)
    await expect(named(other, common!.category_manage!)).toHaveCount(0)
    if (!(email === MEMBER && path === team)) expect(allowed, `${email} ${path}`).toEqual([])
    await context.close()
  }
})
