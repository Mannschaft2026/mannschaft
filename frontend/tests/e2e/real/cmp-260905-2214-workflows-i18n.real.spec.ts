/**
 * ワークフロー画面（チーム・組織の /workflows）と、チームの /incidents の見出しの i18n（直書きの解消）
 * — 実機 E2E（CMP-260905-2214）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - 組織（6言語）とチーム（ja）の ADMIN が、テンプレートの作成（承認ステップの設定を含む）・編集・無効化・有効化・
 *     削除と、申請の作成（タイトル必須）・コメント・提出・取下げ・承認・却下を画面から行う。文言・通知・確認ダイアログは
 *     表示言語の訳で出て、ja 以外に日本語が残らず、どの言語でも未解決のキーが出ない
 *   - 2段の承認が順に進み、順番でない承認者と承認者でない管理者にはボタンが出ない（decide の API は 403）。
 *     押印必須の申請は印鑑を選んで承認でき、印鑑の無い人には作成画面への導線が出る
 *   - チーム側の3ページ（一覧・テンプレート・詳細）と /incidents の見出し・戻るリンクが、6言語で訳で出る
 *   - 360px 幅で、長い1語の題名・テンプレート名・コメントの URL があっても、画面の横にはみ出さない
 *   - 申請を見られるのは申請者・承認者（番が来ていない段を含む）・管理者だけで、無関係の一般メンバーは一覧に出ず、
 *     詳細・コメント・添付の API は 404 になる
 *   - ロール横断: チームの一般メンバーは一覧を見られるがテンプレートの管理の操作は出ない。部外者・SYSTEM_ADMIN・
 *     未ログインは、URL を直打ちしても申請とテンプレートの情報を得られない
 *
 * 2段の承認と押印のテストは、利用者とチームを n1p1-world の helper で毎回作り、後始末（申請・テンプレート・印鑑・
 * チームの削除と利用者の退会）まで行う。利用者の有効化に SQL を使うので、BE と同じ DB の MySQL コンテナ
 * （N1P1_MYSQL_CONTAINER、既定 mannschaft-mysql）と Valkey（N1P1_VALKEY_CONTAINER）へ docker でつなげること。
 * ワークフローのページは先行リリースの範囲外ルートなので、閉鎖キーが開いた環境で実行する。
 * 退会した利用者の行は、30日後のバッチが物理削除するまで残る。申請・テンプレート・チームは論理削除で行が残る。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-260905-2214-workflows-i18n.real.spec.ts -c playwright-real.config.ts --project chromium-real
 */
import { expect, test, type Locator, type Page, type TestInfo } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import {
  BE, LANGS, OPERATOR, PASSWORD, TEAM_ADMIN, button, expectTranslated as expectNoJapanese, messages, open, shot,
  switchLanguage, type Lang,
} from './helpers/admin-i18n'
import {
  apiAs, createActor, createTeam, joinAsMember, must, openAs, writeAssets, type Actor, type Scope as WorldScope,
} from './helpers/n1p1-world'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.describe.configure({ mode: 'serial' })
test.setTimeout(1_800_000)

const MEMBER = 'e2e-user@test.mannschaft.local'

/** ログイン中の利用者の名前（myself が入れる）。登録された値なので、翻訳の検査では名前の文字列だけを除く。 */
const userNames = new Set<string>()

/** 日本語が残っていないことに加えて、生のキー（例: workflow.list.heading）が出ていないことを確かめる。 */
async function expectTranslated(page: Page, target: Locator, lang: Lang) {
  await expectNoJapanese(page, target, lang, [...userNames])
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
type Target = Awaited<ReturnType<typeof adminScope>>
/**
 * ログイン中の利用者の2つの名前。displayName はスコープのメンバー一覧の表示名（承認者の候補に出る）、
 * fullName は実名「姓 名」（申請の詳細の承認者に出る。BE の approverDisplayName。F05.6）。
 */
async function myself(page: Page, scope: Target) {
  const res = await page.request.get(`${BE}/api/v1/users/me`)
  expect(res.ok()).toBe(true)
  const { id, lastName, firstName } = ((await res.json()) as { data: { id: number; lastName: string; firstName: string } }).data
  for (let index = 0; ; index++) {
    const list = await page.request.get(`${BE}/api/v1${scope.page}/members?page=${index}&size=100`)
    expect(list.ok(), `メンバー一覧 ${list.status()}`).toBe(true)
    const body = (await list.json()) as { data: { userId: number; displayName: string }[]; meta: { totalPages: number } }
    const found = body.data.find((m) => m.userId === id)
    if (found) {
      const names = { displayName: found.displayName, fullName: `${lastName} ${firstName}` }
      for (const name of Object.values(names)) userNames.add(name)
      return { id, ...names }
    }
    expect(index + 1, `${scope.page} のメンバーに自分がいる`).toBeLessThan(body.meta.totalPages)
  }
}

/**
 * 新しい DB では、管理者がスコープを開くと「メンバーの権限を初期設定」が操作をふさぐ。出たときだけ既定のまま保存する。
 */
async function savePermissionSetupWhenShown(page: Page) {
  const setup = page.getByTestId('member-permission-setup')
  await page.addLocatorHandler(setup, async () => {
    await setup.locator('button:has(.pi-check)').click()
    await expect(setup).toBeHidden()
  })
}

const words = (lang: Lang) => {
  const m = messages(lang, 'workflow')
  return {
    common: m.common!, list: m.list!, form: m.form!, detail: m.detail!, comment: m.comment!, decision: m.decision!,
    template: m.template!, step: m.step!, b: button(lang),
  }
}
const mainOf = (page: Page) => page.getByRole('main').last()
const actions = (page: Page) => {
  const { common, detail } = words('ja')
  return [detail.submit!, detail.withdraw!, common.approve!, common.reject!].map((label) => named(mainOf(page), label))
}

/** 画面でテンプレートを作る。steps はステップごとの承認者の表示名。作った ID を返す。 */
async function createTemplateOnScreen(
  page: Page, base: string, lang: Lang, name: string, steps: string[][], options: { seal?: boolean; any?: boolean } = {},
) {
  const { common, template, step, b } = words(lang)
  const dialog = page.getByRole('dialog')
  await open(page, `${base}/templates`, lang)
  await expect(page.getByRole('heading', { name: template.heading!, exact: true })).toBeVisible({ timeout: 60_000 })
  await expect(mainOf(page)).toContainText(common.back_to_list!)
  await named(page, template.create_title!).click()
  await expect(dialog).toContainText(template.seal_required!)
  await expect(dialog).toContainText(step.heading!)
  await dialog.getByPlaceholder(template.name!, { exact: true }).fill(name)
  // 未入力のステップは欄ごとのエラーになる
  await named(dialog, b.create!).click()
  await expect(dialog).toContainText(step.name_required!)
  await expect(dialog).toContainText(step.approvers_required!)
  await expectTranslated(page, dialog, lang)
  if (options.seal) await dialog.getByLabel(template.seal_required!, { exact: true }).check()
  for (const [index, approvers] of steps.entries()) {
    if (index > 0) await named(dialog, step.add!).click()
    const frame = dialog.getByTestId('workflow-step').nth(index)
    await frame.locator('input[maxlength="100"]').fill(`step ${index + 1}`)
    await frame.locator('.p-multiselect').click()
    for (const approver of approvers) await page.getByRole('option', { name: approver, exact: true }).click()
    await page.keyboard.press('Escape')
    // 閉じるアニメーション中の一覧が残ると、次のステップの候補と重なる
    await expect(page.locator('.p-multiselect-overlay')).toHaveCount(0)
    for (const approver of approvers) await expect(frame.locator('.p-multiselect')).toContainText(approver)
    if (options.any) await frame.getByLabel(step.any!, { exact: true }).check()
  }
  const created = page.waitForResponse((r) => r.request().method() === 'POST' && r.url().endsWith('/workflow-templates'))
  await named(dialog, b.create!).click()
  const id = ((await (await created).json()) as { data: { id: number } }).data.id
  await toast(page, template.created!)
  return id
}

/** 画面で申請を作り、ID を返す。 */
async function createRequestOnScreen(page: Page, base: string, lang: Lang, templateName: string, title: string) {
  const { common, list, form, b } = words(lang)
  const dialog = page.getByRole('dialog')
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
  await page.getByRole('option', { name: templateName, exact: true }).click()
  await dialog.getByPlaceholder(form.title_placeholder!, { exact: true }).fill(title)
  const created = page.waitForResponse((r) => r.request().method() === 'POST' && r.url().endsWith('/workflow-requests'))
  await named(dialog, b.create!).click()
  const id = ((await (await created).json()) as { data: { id: number } }).data.id
  await toast(page, form.created!)
  return id
}

/** 詳細を開いた状態から提出する。 */
async function submitOnScreen(page: Page, lang: Lang) {
  const { detail } = words(lang)
  await accepting(page, detail.submit_confirm!, () => named(mainOf(page), detail.submit!).click())
  await toast(page, detail.submitted!)
}

/** 詳細を開いた状態から承認する。 */
async function approveOnScreen(page: Page, lang: Lang) {
  const { common, detail, decision } = words(lang)
  const dialog = page.getByRole('dialog')
  await named(mainOf(page), common.approve!).click()
  await expect(dialog).toContainText(decision.approve_confirm!)
  await expectTranslated(page, dialog, lang)
  await named(dialog, common.approve!).click()
  await toast(page, detail.approved!)
}

/**
 * テンプレートの作成から、提出・取下げ・承認・却下、テンプレートの削除まで、画面だけで通す。
 * 片付けの申請の削除だけは画面に操作が無いので API を使う（BE は状態を問わず、申請者か管理者の削除を許す）。
 */
async function runWorkflow(page: Page, info: TestInfo, scope: Target, lang: Lang, me: { displayName: string; fullName: string }) {
  const { common, list, detail, comment, decision, template, step, b } = words(lang)
  const base = `${scope.page}/workflows`
  const main = mainOf(page)
  const dialog = page.getByRole('dialog')
  const name = `i18n ${lang} ${Date.now()}`
  const row = page.getByRole('row').filter({ hasText: name })
  const ids: number[] = []
  let templateId: number | null = null
  let passed = false
  try {
    // テンプレートの作成（承認ステップは自分1人）・編集・無効化・有効化
    templateId = await createTemplateOnScreen(page, base, lang, name, [[me.displayName]])
    await expect(row).toContainText(template.active!)
    await named(row, template.edit_action!).click()
    await expect(dialog).toContainText(template.edit_title!)
    await expect(dialog.getByTestId('workflow-step').locator('.p-multiselect')).toContainText(me.displayName)
    await expectTranslated(page, dialog, lang)
    await shot(page, info, `${lang}-template-form`)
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

    ids.push(await createRequestOnScreen(page, base, lang, name, `${name} a`))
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
    await submitOnScreen(page, lang)
    await expect(main).toContainText(detail.requested_at!.replace('{date}', '').trim())
    await expect(main).toContainText(common.status_in_progress!)
    await expect(main).toContainText(step.all!)
    await expect(main).toContainText(detail.approver_named!.replace('{name}', me.fullName))
    await expectTranslated(page, main, lang)
    await shot(page, info, `${lang}-detail`)
    await approveOnScreen(page, lang)
    await expect(main).toContainText(common.status_approved!)

    /** 申請を作り、一覧から開いて提出する。 */
    const submitted = async (title: string) => {
      ids.push(await createRequestOnScreen(page, base, lang, name, title))
      await page.getByRole('link', { name: title, exact: true }).click()
      await expect(page.getByRole('heading', { name: title, exact: true })).toBeVisible()
      await submitOnScreen(page, lang)
    }

    // 却下
    await submitted(`${name} r`)
    await named(main, common.reject!).click()
    await expect(dialog).toContainText(decision.reject_confirm!)
    await named(dialog, common.reject!).click()
    await toast(page, detail.rejected!)
    await expect(main).toContainText(common.status_rejected!)

    // 取下げ
    await submitted(`${name} w`)
    await accepting(page, detail.withdraw_confirm!, () => named(main, detail.withdraw!).click())
    await toast(page, detail.withdrawn!)
    await expect(main).toContainText(common.status_withdrawn!)
    await expectTranslated(page, main, lang)
    passed = true
  } finally {
    for (const id of ids) {
      const removed = await page.request.delete(`${BE}${scope.api}/workflow-requests/${id}`)
      expect.soft(removed.status(), `申請 ${id} の削除`).toBe(204)
    }
    // 途中で失敗したときもテンプレートを残さない。最後まで通ったときは下で画面から消す
    if (templateId !== null && !passed) {
      const removed = await page.request.delete(`${BE}${scope.api}/workflow-templates/${templateId}`)
      expect.soft(removed.status(), `テンプレート ${templateId} の削除`).toBe(204)
    }
  }
  await open(page, `${base}/templates`, lang)
  await accepting(page, template.delete_confirm!, () => named(row, template.delete_action!).click())
  await toast(page, template.deleted!)
  await expect(row).toHaveCount(0)
}

test('組織の ADMIN: 6言語でテンプレートと申請の操作を画面だけで通せる', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  await savePermissionSetupWhenShown(page)
  const org = await adminScope(page, 'organizations')
  const me = await myself(page, org)
  let current: Lang = 'ja'
  try {
    for (const lang of LANGS) {
      await switchLanguage(page, current, lang)
      current = lang
      await runWorkflow(page, info, org, lang, me)
    }
  } finally {
    await switchLanguage(page, current, 'ja')
  }
})

test('チームの ADMIN: テンプレートと申請の操作を画面だけで通せる（ja）', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  await savePermissionSetupWhenShown(page)
  const team = await adminScope(page, 'teams')
  const me = await myself(page, team)
  await switchLanguage(page, 'ja', 'ja')
  await runWorkflow(page, info, team, 'ja', me)
})

test.describe('2段の承認と押印（専用の利用者とチーム）', () => {
  const LEDGER = 'tests/e2e/.auth/cmp261226-0021-assets.json'
  let owner: Actor | undefined
  let first: Actor | undefined
  let second: Actor | undefined
  /** 申請者でも承認者でもない一般メンバー。 */
  let outsider: Actor | undefined
  let team: WorldScope | undefined
  const templates: number[] = []
  const requests: number[] = []
  const teamApi = () => `/api/v1/teams/${team!.numericId}`
  const base = () => `/teams/${team!.slug}/workflows`

  test.beforeAll(async () => {
    writeAssets([], LEDGER)
    owner = await createActor('wfowner')
    first = await createActor('wffirst')
    second = await createActor('wfsecond')
    outsider = await createActor('wfother')
    team = await createTeam(owner, `wf ${Date.now()}`, 'MEMBERS_AND_ABOVE', LEDGER)
    await joinAsMember('teams', owner, team.slug, first)
    await joinAsMember('teams', owner, team.slug, second)
    await joinAsMember('teams', owner, team.slug, outsider)
  })

  test.afterAll(async () => {
    // 1件の失敗で残りの後始末を止めず、最後にまとめて失敗させる
    const failed: string[] = []
    const remove = async (actor: Actor, path: string, expected: number, body?: unknown) => {
      const { status } = await apiAs(actor, 'DELETE', path, body)
      if (status !== expected) failed.push(`${path} -> ${status}`)
    }
    for (const id of requests) await remove(owner!, `${teamApi()}/workflow-requests/${id}`, 204)
    for (const id of templates) await remove(owner!, `${teamApi()}/workflow-templates/${id}`, 204)
    if (first) {
      const seals = (await must(first, 'GET', `/api/v1/users/${first.id}/seals`)).data as { sealId: number }[]
      for (const seal of seals) await remove(first, `/api/v1/users/${first.id}/seals/${seal.sealId}`, 204)
    }
    if (team) await remove(owner!, `/api/v1/teams/${team.slug}`, 204)
    for (const actor of [outsider, second, first, owner]) {
      if (actor) await remove(actor, '/api/v1/users/me', 200, { currentPassword: actor.password })
    }
    if (failed.length === 0) writeAssets([], LEDGER)
    expect(failed, '後始末に失敗した対象').toEqual([])
  })

  test('順番の承認者だけが承認でき、2段目で完了する。承認者でない管理者は承認できない', async ({ browser }) => {
    const { common } = words('ja')
    const name = `2段 ${Date.now()}`
    const admin = await openAs(browser, owner!)
    const one = await openAs(browser, first!)
    const two = await openAs(browser, second!)
    try {
      templates.push(await createTemplateOnScreen(admin.page, base(), 'ja', name, [[first!.nickname], [second!.nickname]]))
      const id = await createRequestOnScreen(admin.page, base(), 'ja', name, name)
      requests.push(id)
      const show = async (page: Page) => {
        await open(page, `${base()}/${id}`, 'ja')
        await expect(page.getByRole('heading', { name, exact: true })).toBeVisible({ timeout: 60_000 })
      }
      const noDecision = async (page: Page) => {
        await expect(named(mainOf(page), common.approve!)).toHaveCount(0)
        await expect(named(mainOf(page), common.reject!)).toHaveCount(0)
      }
      await show(admin.page)
      await submitOnScreen(admin.page, 'ja')

      // 承認者でない管理者: ボタンは出ず（取下げは出る）、API を直接呼んでも 403
      await noDecision(admin.page)
      const direct = await apiAs(owner!, 'POST', `/api/v1/workflow-requests/${id}/decide`, { decision: 'APPROVED' })
      expect(direct.status).toBe(403)

      // 1段目: 2段目の承認者はまだ押せない
      await show(two.page)
      for (const action of actions(two.page)) await expect(action).toHaveCount(0)
      await show(one.page)
      await approveOnScreen(one.page, 'ja')
      await expect(mainOf(one.page)).toContainText(common.status_in_progress!)
      await noDecision(one.page)

      // 2段目
      await show(two.page)
      await approveOnScreen(two.page, 'ja')
      await expect(mainOf(two.page)).toContainText(common.status_approved!)
      await show(admin.page)
      await expect(mainOf(admin.page)).toContainText(common.status_approved!)
      for (const action of actions(admin.page)) await expect(action).toHaveCount(0)
    } finally {
      for (const opened of [admin, one, two]) await opened.context.close()
    }
  })

  test('押印必須の申請は印鑑を選んで承認でき、印鑑の無い承認者には作成画面への導線が出る', async ({ browser }) => {
    const { common, detail, decision } = words('ja')
    const name = `押印 ${Date.now()}`
    // 印鑑は画面の操作の対象外なので、1人目だけ API で作る（登録直後の利用者は印鑑を持たない）
    await must(first!, 'POST', `/api/v1/users/${first!.id}/seals/regenerate`)
    const admin = await openAs(browser, owner!)
    const sealed = await openAs(browser, first!)
    const unsealed = await openAs(browser, second!)
    try {
      templates.push(await createTemplateOnScreen(
        admin.page, base(), 'ja', name, [[first!.nickname, second!.nickname]], { seal: true, any: true },
      ))
      const id = await createRequestOnScreen(admin.page, base(), 'ja', name, name)
      requests.push(id)
      await open(admin.page, `${base()}/${id}`, 'ja')
      await submitOnScreen(admin.page, 'ja')

      const dialogOf = async (page: Page) => {
        await open(page, `${base()}/${id}`, 'ja')
        await named(mainOf(page), common.approve!).click()
        const dialog = page.getByRole('dialog')
        await expect(dialog).toContainText(decision.seal!)
        return dialog
      }
      const without = await dialogOf(unsealed.page)
      await expect(without).toContainText(decision.no_seal!)
      await expect(without.getByRole('link', { name: decision.create_seal!, exact: true })).toHaveAttribute('href', '/settings/seals')
      await expect(named(without, common.approve!)).toBeDisabled()

      const dialog = await dialogOf(sealed.page)
      await dialog.locator('.p-select').click()
      await sealed.page.getByRole('option').last().click()
      const decided = sealed.page.waitForRequest((r) => r.method() === 'POST' && r.url().endsWith(`/workflow-requests/${id}/decide`))
      await named(dialog, common.approve!).click()
      expect((await decided).postDataJSON()).toMatchObject({ decision: 'APPROVED', sealId: expect.any(Number) })
      await toast(sealed.page, detail.approved!)
      await expect(mainOf(sealed.page)).toContainText(common.status_approved!)
    } finally {
      for (const opened of [admin, sealed, unsealed]) await opened.context.close()
    }
  })

  test('申請者でも承認者でもない一般メンバーには申請が見えず、承認者は番が来る前でも見られる', async ({ browser }) => {
    const stamp = Date.now()
    const title = `可視性 ${stamp}`
    const ownTitle = `本人の申請 ${stamp}`
    const body = `可視性のコメント ${stamp}`
    const templateId = (await must(owner!, 'POST', `${teamApi()}/workflow-templates`, {
      name: `可視性 ${stamp}`,
      isSealRequired: false,
      steps: [first!, second!].map((actor, index) => ({
        stepOrder: index + 1, name: `step ${index + 1}`, approvalType: 'ALL', approverType: 'USER',
        approverUserIds: JSON.stringify([actor.id]),
      })),
    })).data.id as number
    templates.push(templateId)
    const create = async (actor: Actor, requestTitle: string) => {
      const created = await must(actor, 'POST', `${teamApi()}/workflow-requests`, { templateId, title: requestTitle })
      const id = created.data.id as number
      requests.push(id)
      return id
    }
    const id = await create(owner!, title)
    await must(owner!, 'POST', `${teamApi()}/workflow-requests/${id}/submit`)
    await must(owner!, 'POST', `/api/v1/workflow-requests/${id}/comments`, { body })
    await create(outsider!, ownTitle)

    const link = (page: Page, name: string) => page.getByRole('link', { name, exact: true })
    const other = await openAs(browser, outsider!)
    try {
      // 一覧: 自分の申請だけが出て、件数にも他人の申請を数えない
      await open(other.page, base(), 'ja')
      await expect(link(other.page, ownTitle)).toBeVisible({ timeout: 60_000 })
      await expect(link(other.page, title)).toHaveCount(0)
      expect((await must(outsider!, 'GET', `${teamApi()}/workflow-requests`)).meta.total).toBe(1)

      // 詳細の直打ち: 404 になり、題名・承認者名・コメント本文が出ない
      const response = other.page.waitForResponse(
        (r) => r.request().method() === 'GET' && r.url().endsWith(`/workflow-requests/${id}`), { timeout: 60_000 },
      )
      await open(other.page, `${base()}/${id}`, 'ja')
      expect((await response).status()).toBe(404)
      await expect(other.page.getByTestId('load-error-state')).toBeVisible({ timeout: 30_000 })
      for (const hidden of [title, body, first!.nickname, second!.nickname, '検証 wffirst', '検証 wfsecond']) {
        await expect(other.page.locator('body')).not.toContainText(hidden)
      }
      for (const path of ['comments', 'attachments']) {
        const direct = await apiAs(outsider!, 'GET', `/api/v1/workflow-requests/${id}/${path}`)
        expect(direct.status, path).toBe(404)
      }
    } finally {
      await other.context.close()
    }

    // 1段目の承認者と、まだ番が来ていない2段目の承認者
    for (const approver of [first!, second!]) {
      const opened = await openAs(browser, approver)
      try {
        await open(opened.page, base(), 'ja')
        await expect(link(opened.page, title)).toBeVisible({ timeout: 60_000 })
        await link(opened.page, title).click()
        await expect(opened.page.getByRole('heading', { name: title, exact: true })).toBeVisible({ timeout: 60_000 })
        await expect(mainOf(opened.page)).toContainText(body)
      } finally {
        await opened.context.close()
      }
    }
  })

  test('360px 幅: 長い1語の題名・テンプレート名・コメントの URL があっても、画面の横にはみ出さない', async ({ browser }) => {
    const { common, comment, template } = words('ja')
    const stamp = Date.now()
    const name = `T${stamp}${'n'.repeat(80)}`
    const title = `R${stamp}${'t'.repeat(180)}`
    const url = `https://example.com/${'u'.repeat(300)}`
    const templateId = (await must(owner!, 'POST', `${teamApi()}/workflow-templates`, {
      name,
      isSealRequired: false,
      // 2段目の承認者を owner にして、1段目の判定コメントと承認・却下ボタンが同じ画面に出るようにする
      steps: [first!, owner!].map((actor, index) => ({
        stepOrder: index + 1, name: `step ${index + 1}`, approvalType: 'ALL', approverType: 'USER',
        approverUserIds: JSON.stringify([actor.id]),
      })),
    })).data.id as number
    templates.push(templateId)
    const id = (await must(owner!, 'POST', `${teamApi()}/workflow-requests`, { templateId, title })).data.id as number
    requests.push(id)
    await must(owner!, 'POST', `${teamApi()}/workflow-requests/${id}/submit`)
    await must(first!, 'POST', `/api/v1/workflow-requests/${id}/decide`, { decision: 'APPROVED', comment: url })
    await must(owner!, 'POST', `/api/v1/workflow-requests/${id}/comments`, { body: url })

    const admin = await openAs(browser, owner!)
    const page = admin.page
    const width = 360
    const noOverflow = async (where: string) => {
      const size = await page.evaluate(() => ({
        scroll: document.documentElement.scrollWidth, client: document.documentElement.clientWidth,
      }))
      expect(size.scroll, `${where} の横幅`).toBeLessThanOrEqual(size.client)
    }
    const withinScreen = async (target: Locator, where: string) => {
      await expect(target).toBeVisible({ timeout: 30_000 })
      await expect(async () => {
        const box = (await target.boundingBox())!
        expect(box.x, `${where} の左端`).toBeGreaterThanOrEqual(0)
        expect(box.x + box.width, `${where} の右端`).toBeLessThanOrEqual(width)
      }).toPass({ timeout: 10_000 })
    }
    try {
      await page.setViewportSize({ width, height: 800 })

      // 申請詳細: 題名・判定コメント・コメント本文・操作ボタン・コメント入力欄・承認ダイアログ
      await open(page, `${base()}/${id}`, 'ja')
      await expect(page.getByRole('heading', { name: title, exact: true })).toBeVisible({ timeout: 60_000 })
      await expect(mainOf(page).getByText(url)).toHaveCount(2)
      await noOverflow('申請詳細')
      for (const label of [common.approve!, common.reject!]) await withinScreen(named(mainOf(page), label), label)
      const input = mainOf(page).getByPlaceholder(comment.placeholder!, { exact: true })
      expect((await input.boundingBox())!.width, 'コメント入力欄の幅').toBeGreaterThanOrEqual(200)
      await named(mainOf(page), common.approve!).click()
      await withinScreen(page.getByRole('dialog'), '承認ダイアログ')

      // 申請一覧と、新規申請のテンプレートの候補
      await open(page, base(), 'ja')
      await expect(page.getByRole('link', { name: title, exact: true })).toBeVisible({ timeout: 60_000 })
      await noOverflow('申請一覧')
      await named(page, common.new_request!).click()
      const dialog = page.getByRole('dialog')
      await dialog.locator('.p-select').click()
      const option = page.getByRole('option', { name, exact: true })
      await withinScreen(option, 'テンプレートの候補')
      await withinScreen(page.locator('.p-select-overlay'), '候補の一覧')
      await option.click()
      await withinScreen(dialog, '新規申請ダイアログ')
      await noOverflow('新規申請')

      // テンプレート一覧
      await open(page, `${base()}/templates`, 'ja')
      await expect(page.getByRole('heading', { name: template.heading!, exact: true })).toBeVisible({ timeout: 60_000 })
      await expect(page.getByRole('row').filter({ hasText: name })).toBeVisible()
      await expect(page.getByRole('columnheader', { name: template.name!, exact: true })).toBeVisible()
      await noOverflow('テンプレート一覧')
    } finally {
      await admin.context.close()
    }
  })
})

test('チームの ADMIN: 6言語でワークフローとインシデントのページの文言が訳で出る', async ({ page }, info) => {
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  await savePermissionSetupWhenShown(page)
  const scope = await adminScope(page, 'teams')
  const me = await myself(page, scope)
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
  await savePermissionSetupWhenShown(page)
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
