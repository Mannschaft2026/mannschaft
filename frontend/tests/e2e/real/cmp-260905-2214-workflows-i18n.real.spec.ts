/**
 * ワークフロー画面（チーム・組織の /workflows）と、チームの /incidents の見出しの i18n（直書きの解消）
 * — 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 組織の ADMIN が、テンプレートの作成（承認ステップの設定を含む）・編集・無効化・有効化・削除と、
 *     申請の作成（タイトル必須）・コメント・提出・取下げ・承認・却下を画面から行い、6言語それぞれで文言・通知・
 *     確認ダイアログが訳で出る。ja 以外に日本語が残らず、どの言語でも未解決のキーが出ない
 *   - チーム側の3ページ（一覧・テンプレート・詳細）と /incidents の見出し・戻るリンクが、6言語で訳で出る
 *   - ロール横断: チームの一般メンバーは一覧を見られるがテンプレートの管理の操作は出ない。部外者・SYSTEM_ADMIN・
 *     未ログインは、URL を直打ちしても申請とテンプレートの情報を得られない
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-workflows-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Locator, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import {
  BE, LANGS, OPERATOR, PASSWORD, TEAM_ADMIN, button, expectTranslated as expectNoJapanese, messages, open, shot,
  switchLanguage, type Lang,
} from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.describe.configure({ mode: 'serial' })
test.setTimeout(1_800_000)

const MEMBER = 'e2e-user@test.mannschaft.local'

/** 日本語が残っていないことに加えて、生のキー（例: workflow.list.heading）が出ていないことを確かめる。 */
async function expectTranslated(page: Page, target: Locator, lang: Lang) {
  await expectNoJapanese(page, target, lang)
  const rawKey = /(workflow|incident)\.(common|list|form|detail|comment|decision|template|step|page)\./
  await expect(target).not.toContainText(rawKey)
  const placeholders = await target.locator('input, textarea').evaluateAll((n) => n.map((e) => e.getAttribute('placeholder') ?? ''))
  expect(placeholders.filter((p) => rawKey.test(p))).toEqual([])
}
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
const named = (scope: Page | Locator, name: string) => scope.getByRole('button', { name, exact: true })
/** ブラウザの確認ダイアログの文言を確かめて承諾する。 */
async function accepting(page: Page, message: string, action: () => Promise<void>) {
  const seen: string[] = []
  page.once('dialog', (d) => { seen.push(d.message()); void d.accept() })
  await action()
  expect(seen).toEqual([message])
}

type Scope = { id: number; slug: string; role: string }
/** ログイン中の利用者が ADMIN を務めるチーム・組織。 */
async function adminScope(page: Page, kind: 'teams' | 'organizations') {
  const res = await page.request.get(`${BE}/api/v1/me/${kind}`)
  expect(res.ok()).toBe(true)
  const scope = ((await res.json()) as { data: Scope[] }).data.find((s) => s.role === 'ADMIN')
  expect(scope, `ADMIN を務める ${kind}`).toBeDefined()
  return { page: `/${kind}/${scope!.slug}`, api: `/api/v1/${kind}/${scope!.id}` }
}
/** ログイン中の利用者。承認者に自分を選ぶために使う。 */
async function myself(page: Page) {
  const res = await page.request.get(`${BE}/api/v1/users/me`)
  expect(res.ok()).toBe(true)
  return ((await res.json()) as { data: { id: number; displayName: string } }).data
}

test('組織の ADMIN: 6言語でテンプレートと申請の操作の文言が訳で出る', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const org = await adminScope(page, 'organizations')
  const me = await myself(page)
  const base = `${org.page}/workflows`
  const main = page.getByRole('main').last()
  const dialog = page.getByRole('dialog')
  let current: Lang = 'ja'
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const m = messages(lang, 'workflow')
      const [common, list, form, detail, comment, template] = [m.common!, m.list!, m.form!, m.detail!, m.comment!, m.template!]
      const b = button(lang)
      const name = `i18n ${lang} ${Date.now()}`

      const step = m.step!
      const decision = m.decision!

      // テンプレートの作成（承認ステップは自分1人）・編集・無効化・有効化
      await open(page, `${base}/templates`, lang)
      await expect(page.getByRole('heading', { name: template.heading!, exact: true })).toBeVisible({ timeout: 60_000 })
      await expect(main).toContainText(common.back_to_list!)
      await named(page, template.create_title!).click()
      await expect(dialog).toContainText(template.seal_required!)
      await expect(dialog).toContainText(step.heading!)
      await dialog.getByPlaceholder(template.name!, { exact: true }).fill(name)
      // 未入力のステップは欄ごとのエラーになる
      await named(dialog, b.create!).click()
      await expect(dialog).toContainText(step.name_required!)
      await expect(dialog).toContainText(step.approvers_required!)
      await expectTranslated(page, dialog, lang)
      const frame = dialog.getByTestId('workflow-step')
      await frame.getByRole('textbox').first().fill('step')
      await frame.locator('.p-multiselect').click()
      await page.getByRole('option', { name: me.displayName, exact: true }).first().click()
      await page.keyboard.press('Escape')
      await expect(frame.locator('.p-multiselect')).toContainText(me.displayName)
      await shot(page, info, `${lang}-template-form`)
      await named(dialog, b.create!).click()
      await toast(page, template.created!)
      const row = page.getByRole('row').filter({ hasText: name })
      await expect(row).toContainText(template.active!)
      await named(row, template.edit_action!).click()
      await expect(dialog).toContainText(template.edit_title!)
      await expect(dialog.getByTestId('workflow-step').locator('.p-multiselect')).toContainText(me.displayName)
      await expectTranslated(page, dialog, lang)
      await named(dialog, b.update!).click()
      await toast(page, template.updated!)
      await expect(dialog).toHaveCount(0)
      await named(row, template.deactivate_action!).click()
      await toast(page, template.deactivated!)
      await expect(row).toContainText(template.inactive!)
      await named(row, template.activate_action!).click()
      await toast(page, template.activated!)
      await expect(named(row, template.deactivate_action!)).toBeVisible()
      await expectTranslated(page, main, lang)
      await shot(page, info, `${lang}-templates`)

      /** 画面から申請を作り、ID を返す。 */
      const createRequest = async (title: string) => {
        await open(page, base, lang)
        await expect(page.getByRole('heading', { name: list.heading!, exact: true })).toBeVisible({ timeout: 60_000 })
        await named(page, common.new_request!).click()
        await expect(dialog).toContainText(form.values!)
        // テンプレートもタイトルも無ければ送らない
        await named(dialog, b.create!).click()
        await expect(dialog).toContainText(form.template_required!)
        await expect(dialog).toContainText(form.title_required!)
        await expectTranslated(page, dialog, lang)
        await dialog.locator('.p-select').click()
        await page.getByRole('option', { name, exact: true }).click()
        await dialog.getByPlaceholder(form.title_placeholder!, { exact: true }).fill(title)
        const created = page.waitForResponse((r) => r.request().method() === 'POST' && r.url().endsWith('/workflow-requests'))
        await named(dialog, b.create!).click()
        const id = ((await (await created).json()) as { data: { id: number } }).data.id
        await toast(page, form.created!)
        return id
      }
      /** 一覧から申請を開いて提出する。 */
      const openAndSubmit = async (title: string) => {
        await page.getByRole('link', { name: title, exact: true }).click()
        await expect(page.getByRole('heading', { name: title, exact: true })).toBeVisible()
        await accepting(page, detail.submit_confirm!, () => named(main, detail.submit!).click())
        await toast(page, detail.submitted!)
      }

      const ids = [await createRequest(`${name} a`)]
      const link = page.getByRole('link', { name: `${name} a`, exact: true })
      await expect(page.getByRole('row').filter({ has: link })).toContainText(common.status_draft!)
      for (const header of [common.title!, list.step!, list.requested_at!, list.created_at!]) {
        await expect(page.getByRole('columnheader', { name: header, exact: true })).toBeVisible()
      }
      await expectTranslated(page, main, lang)
      await shot(page, info, `${lang}-requests`)

      // 状態で絞り込む。初期表示は「全て」
      const filter = main.locator('.p-select').first()
      await expect(filter).toContainText(list.all!)
      await filter.click()
      await page.getByRole('option', { name: common.status_approved!, exact: true }).click()
      await expect(link).toHaveCount(0)
      await filter.click()
      await page.getByRole('option', { name: common.status_draft!, exact: true }).click()

      // 詳細: コメントの追加・削除、提出、承認
      await link.click()
      await expect(page.getByRole('heading', { name: `${name} a`, exact: true })).toBeVisible()
      await expect(main).toContainText(common.back_to_list!)
      await expect(main).toContainText(detail.approval_flow!)
      await expect(main).toContainText(comment.heading!.replace('{count}', '0'))
      await main.getByPlaceholder(comment.placeholder!, { exact: true }).fill('OK')
      await named(main, comment.send!).click()
      await toast(page, detail.comment_added!)
      await expect(main).toContainText(comment.heading!.replace('{count}', '1'))
      await expectTranslated(page, main, lang)
      await accepting(page, comment.delete_confirm!, () => named(main, comment.delete!).click())
      await toast(page, detail.comment_deleted!)
      await accepting(page, detail.submit_confirm!, () => named(main, detail.submit!).click())
      await toast(page, detail.submitted!)
      await expect(main).toContainText(detail.requested_at!.replace('{date}', '').trim())
      await expect(main).toContainText(common.status_in_progress!)
      await expect(main).toContainText(step.all!)
      await expect(main).toContainText(detail.approver_named!.replace('{name}', me.displayName))
      await expectTranslated(page, main, lang)
      await shot(page, info, `${lang}-detail`)
      await named(main, common.approve!).click()
      await expect(dialog).toContainText(decision.approve_confirm!)
      await expectTranslated(page, dialog, lang)
      await named(dialog, common.approve!).click()
      await toast(page, detail.approved!)
      await expect(main).toContainText(common.status_approved!)

      // 却下
      ids.push(await createRequest(`${name} r`))
      await openAndSubmit(`${name} r`)
      await named(main, common.reject!).click()
      await expect(dialog).toContainText(decision.reject_confirm!)
      await named(dialog, common.reject!).click()
      await toast(page, detail.rejected!)
      await expect(main).toContainText(common.status_rejected!)

      // 取下げ
      ids.push(await createRequest(`${name} w`))
      await openAndSubmit(`${name} w`)
      await accepting(page, detail.withdraw_confirm!, () => named(main, detail.withdraw!).click())
      await toast(page, detail.withdrawn!)
      await expect(main).toContainText(common.status_withdrawn!)
      await expectTranslated(page, main, lang)

      // 片付け: 申請は画面に削除が無いので API で（終了した申請は削除できない場合があるので結果は問わない）、
      // テンプレートは画面から消す
      for (const id of ids) await page.request.delete(`${BE}${org.api}/workflow-requests/${id}`)
      await open(page, `${base}/templates`, lang)
      await accepting(page, template.delete_confirm!, () => named(row, template.delete_action!).click())
      await toast(page, template.deleted!)
      await expect(row).toHaveCount(0)
    }
  } finally {
    await switchLanguage(page, current, 'ja')
  }
})

test('チームの ADMIN: 6言語でワークフローとインシデントのページの文言が訳で出る', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const scope = await adminScope(page, 'teams')
  const me = await myself(page)
  const team = scope.page
  const main = page.getByRole('main').last()
  // 詳細のページを開くための申請。画面の操作は上の組織のテストで確かめている
  const created: string[] = []
  const post = async (path: string, data: object) => {
    const res = await page.request.post(`${BE}${scope.api}/${path}`, { data })
    expect(res.ok(), `${path} ${res.status()}`).toBe(true)
    const id = ((await res.json()) as { data: { id: number } }).data.id
    created.unshift(`${path}/${id}`)
    return id
  }
  let current: Lang = 'ja'
  try {
    const templateId = await post('workflow-templates', {
      name: `i18n ${Date.now()}`,
      isSealRequired: false,
      steps: [{ stepOrder: 1, name: 'step', approvalType: 'ALL', approverType: 'USER', approverUserIds: JSON.stringify([me.id]) }],
    })
    const requestId = await post('workflow-requests', { templateId, title: 'i18n' })
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      const { common, list, template } = messages(lang, 'workflow') as Record<string, Record<string, string>>
      await open(page, `${team}/workflows`, lang)
      await expect(page.getByRole('heading', { name: list!.heading!, exact: true })).toBeVisible({ timeout: 60_000 })
      await expect(named(page, common!.new_request!)).toBeVisible()
      await expectTranslated(page, main, lang)
      await named(page, list!.manage_templates!).click()
      await expect(page.getByRole('heading', { name: template!.heading!, exact: true })).toBeVisible({ timeout: 60_000 })
      await expect(main).toContainText(common!.back_to_list!)
      await expectTranslated(page, main, lang)
      await open(page, `${team}/workflows/${requestId}`, lang)
      await expect(page.getByRole('heading', { name: 'i18n', exact: true })).toBeVisible({ timeout: 60_000 })
      await expect(main).toContainText(common!.back_to_list!)
      await expectTranslated(page, main, lang)
      const incident = messages(lang, 'incident').page!
      await open(page, `${team}/incidents`, lang)
      await expect(page.getByRole('heading', { name: incident.title!, exact: true, level: 1 })).toBeVisible({ timeout: 60_000 })
      await expectTranslated(page, main, lang)
      await shot(page, info, `${lang}-team-incidents`)
    }
  } finally {
    for (const path of created) {
      const removed = await page.request.delete(`${BE}${scope.api}/${path}`)
      expect.soft(removed.ok(), `${path} の削除 ${removed.status()}`).toBe(true)
    }
    await switchLanguage(page, current, 'ja')
  }
})

test('一般メンバーに管理の操作は出ず、部外者・SYSTEM_ADMIN・未ログインは申請の情報を得られない', async ({ page, browser }) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const team = await adminScope(page, 'teams')
  const org = await adminScope(page, 'organizations')
  const { list, template } = messages('ja', 'workflow') as Record<string, Record<string, string>>
  // e2e-user はこのチームの一般メンバーで、この組織には属さない
  const cases = [MEMBER, OPERATOR, null].flatMap((email) =>
    [team, org].flatMap((scope) => ['/workflows', '/workflows/templates'].map((path) => [email, scope, path] as const)))
  for (const [email, scope, path] of cases) {
    const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
    const other = await context.newPage()
    if (email) await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
    const member = email === MEMBER && scope === team
    const statuses: number[] = []
    other.on('response', (r) => {
      if (!/\/workflow-(requests|templates)/.test(r.url()) || r.request().method() === 'OPTIONS') return
      statuses.push(r.status())
    })
    // ボタンの出し分けは権限の取得後に決まるので、応答を待ってから確かめる
    const permissions = member
      ? other.waitForResponse((r) => r.url().endsWith('/me/permissions'), { timeout: 60_000 })
      : null
    await other.goto(`${scope.page}${path}`, { waitUntil: 'domcontentloaded', timeout: 180_000 })
    if (!email) await other.waitForURL(/\/login/, { timeout: 60_000 })
    else if (member) {
      const heading = path.endsWith('/templates') ? template!.heading! : list!.heading!
      await expect(other.getByRole('heading', { name: heading, exact: true })).toBeVisible({ timeout: 60_000 })
      await expect.poll(() => statuses, { timeout: 30_000 }).toContain(200)
    } else {
      // 画面ごと「見つかりません」になるか、画面は開いても取得を BE が拒む
      await expect.poll(async () => statuses.length > 0 || await other.getByTestId('scope-not-found').isVisible(), { timeout: 60_000 }).toBe(true)
    }
    await permissions
    if (path.endsWith('/templates')) await expect(named(other, template!.create_title!)).toHaveCount(0)
    // 一般メンバーの一覧に「テンプレート管理」は出ない
    else if (member) await expect(named(other, list!.manage_templates!)).toHaveCount(0)
    // 400（ID の形の誤り）や 500 ではなく、認可で拒まれていること
    if (!member) expect(statuses.filter((s) => s !== 403 && s !== 404 && s !== 401), `${email} ${scope.page}${path}`).toEqual([])
    await context.close()
  }
})
