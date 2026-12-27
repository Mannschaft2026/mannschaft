/**
 * フォーム機能を利用者の操作どおりに確かめる実機 E2E（CMP-261226-0551）
 *
 * API モックなし。実 BE・実 FE・実ブラウザ・S3 互換の実ストレージで、チームと組織の両方を確かめる。
 * 対象の操作はすべて画面で行う。API を使うのはログイン・前提データの作成・後始末と、
 * 「一般メンバーが他人の提出の詳細 API を呼ぶと 404」の確認だけ。
 *
 * 利用者とチーム・組織は n1p1-world の helper で毎回作り、afterAll で消す（削除は論理削除のため行は残る）。
 * 前提: N1P1_MYSQL_CONTAINER / N1P1_VALKEY_CONTAINER が BE と同じ DB・Valkey を指し、
 * FEATURE_EXTENDED_SCOPE_ENABLED が ON、ストレージがブラウザから署名付き URL へ PUT できること。
 * 失敗しても残りの検査を続けるため、各検査は自分の前提を自分で作る（serial にしない）。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-261226-0551-forms.real.spec.ts -c playwright-real.config.ts --project chromium-real --no-deps
 */
import path from 'node:path'
import { expect, test, type Browser, type Locator, type Page } from '@playwright/test'
import {
  apiAs, createActor, createOrg, createTeam, gotoAndHydrate, joinAsMember, must, openAs, writeAssets,
  type Actor, type Scope,
} from './helpers/n1p1-world'
import { messages, switchLanguage } from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.describe.configure({ mode: 'default' })
test.setTimeout(900_000)

const LEDGER = 'tests/e2e/.auth/cmp261226-0551-forms-assets.json'
const SHOTS = process.env.FORMS_SHOT_DIR ?? path.resolve('test-results', 'forms-shots')
const KINDS = ['teams', 'organizations'] as const
type Kind = (typeof KINDS)[number]
const TRANSLATED_LANGS = ['en', 'ko', 'zh', 'es', 'de'] as const

const PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==',
  'base64',
)
const png = (name: string) => ({ name, mimeType: 'image/png', buffer: PNG })

let owner: Actor
let member: Actor
let other: Actor
let leaver: Actor
let outsider: Actor
const scopes = {} as Record<Kind, Scope>
const outsiderScopes = {} as Record<Kind, Scope>
/** 言語を切り替える検査だけで作るスコープと利用者（後始末の対象）。 */
const extraScopes: { kind: Kind, scope: Scope, admin: Actor, actors: Actor[] }[] = []
let seq = 0
const unique = (label: string) => `${label}-${Date.now().toString(36)}-${++seq}`

const apiBase = (kind: Kind, scope: Scope = scopes[kind]) => `/api/v1/${kind}/${scope.numericId}`
const pageBase = (kind: Kind, scope: Scope = scopes[kind]) => `/${kind}/${scope.slug}/forms`

test.beforeAll(async () => {
  writeAssets([], LEDGER)
  owner = await createActor('fsowner')
  member = await createActor('fsmember')
  other = await createActor('fsother')
  leaver = await createActor('fsleaver')
  outsider = await createActor('fsoutsider')
  scopes.teams = await createTeam(owner, `forms real ${Date.now()}`, 'MEMBERS_AND_ABOVE', LEDGER)
  scopes.organizations = await createOrg(owner, `forms real ${Date.now()}`, 'PRIVATE', LEDGER)
  outsiderScopes.teams = await createTeam(outsider, `forms outsider ${Date.now()}`, 'MEMBERS_AND_ABOVE', LEDGER)
  outsiderScopes.organizations = await createOrg(outsider, `forms outsider ${Date.now()}`, 'PRIVATE', LEDGER)
  for (const kind of KINDS) {
    for (const actor of [member, other, leaver]) await joinAsMember(kind, owner, scopes[kind].slug, actor)
    await must(leaver, 'DELETE', `/api/v1/${kind}/${scopes[kind].slug}/me`)
  }
})

test.afterAll(async () => {
  // 1件の失敗で残りの後始末を止めず、最後にまとめて失敗させる
  const failed: string[] = []
  const remove = async (actor: Actor, target: string, expected: number, body?: unknown) => {
    const { status } = await apiAs(actor, 'DELETE', target, body)
    if (status !== expected) failed.push(`${target} -> ${status}`)
  }
  const owned = [
    ...KINDS.filter((kind) => scopes[kind]).map((kind) => ({ kind, scope: scopes[kind], admin: owner, actors: [member, other] })),
    ...extraScopes,
  ]
  for (const { kind, scope, admin, actors } of owned) {
    for (const actor of actors) {
      const mine = await apiAs(actor, 'GET', `${apiBase(kind, scope)}/form-submissions/my?size=100`)
      if (mine.status !== 200) failed.push(`${kind} の回答一覧 -> ${mine.status}`)
      else {
        // 削除できるのは下書きだけ（提出済み以降は 409）。残りはスコープと利用者の削除で片づける
        for (const s of mine.body.data as { id: number; status: string }[]) {
          if (s.status === 'DRAFT') await remove(actor, `${apiBase(kind, scope)}/form-submissions/${s.id}`, 204)
        }
      }
    }
    const list = await apiAs(admin, 'GET', `${apiBase(kind, scope)}/form-templates?size=100`)
    if (list.status !== 200) failed.push(`${kind} のテンプレート一覧 -> ${list.status}`)
    else {
      for (const t of list.body.data as { id: number }[]) {
        await remove(admin, `${apiBase(kind, scope)}/form-templates/${t.id}`, 204)
      }
    }
  }
  for (const { kind, scope, admin, actors } of extraScopes) {
    await remove(admin, `/api/v1/${kind}/${scope.slug}`, 204)
    for (const actor of [...actors, admin]) await remove(actor, '/api/v1/users/me', 200, { currentPassword: actor.password })
  }
  for (const kind of KINDS) {
    if (scopes[kind]) await remove(owner, `/api/v1/${kind}/${scopes[kind].slug}`, 204)
    if (outsiderScopes[kind]) await remove(outsider, `/api/v1/${kind}/${outsiderScopes[kind].slug}`, 204)
  }
  for (const actor of [outsider, leaver, other, member, owner]) {
    if (actor) await remove(actor, '/api/v1/users/me', 200, { currentPassword: actor.password })
  }
  if (failed.length === 0) writeAssets([], LEDGER)
  expect(failed, '後始末に失敗した対象').toEqual([])
})

// ------------------------------------------------------------------ 前提（API）

interface FieldDef {
  fieldKey: string
  fieldLabel: string
  fieldType: 'TEXT' | 'TEXTAREA' | 'NUMBER' | 'DATE' | 'SELECT' | 'MULTI_SELECT' | 'CHECKBOX' | 'FILE'
  isRequired: boolean
  sortOrder: number
  optionsJson?: string
}

const TYPES = ['TEXT', 'TEXTAREA', 'NUMBER', 'DATE', 'SELECT', 'CHECKBOX', 'FILE'] as const
const LABELS: Record<(typeof TYPES)[number], string> = {
  TEXT: '氏名欄', TEXTAREA: '備考欄', NUMBER: '人数欄', DATE: '希望日欄', SELECT: '区分欄', CHECKBOX: '同意欄', FILE: '添付欄',
}

function allTypes(required: (type: string) => boolean, labels: Record<string, string> = LABELS): FieldDef[] {
  return TYPES.map((type, index) => ({
    fieldKey: `field_${index + 1}`,
    fieldLabel: labels[type]!,
    fieldType: type,
    isRequired: required(type),
    sortOrder: index,
    ...(type === 'SELECT' ? { optionsJson: JSON.stringify(['Alpha', 'Gamma']) } : {}),
  }))
}

const textAndFile: FieldDef[] = [
  { fieldKey: 'field_1', fieldLabel: LABELS.TEXT, fieldType: 'TEXT', isRequired: true, sortOrder: 0 },
  { fieldKey: 'field_2', fieldLabel: LABELS.FILE, fieldType: 'FILE', isRequired: false, sortOrder: 1 },
]

async function seedTemplate(
  kind: Kind,
  name: string,
  fields: FieldDef[],
  extra: Record<string, unknown> = {},
  scope: Scope = scopes[kind],
): Promise<number> {
  const body = await must(owner, 'POST', `${apiBase(kind, scope)}/form-templates`, { name, fields, ...extra })
  const id = body.data.id as number
  await must(owner, 'POST', `${apiBase(kind, scope)}/form-templates/${id}/publish`)
  return id
}

// ------------------------------------------------------------------ 画面の操作

const answerDialog = (page: Page, name: '回答を提出' | '回答を編集' | '提出内容') =>
  page.getByRole('dialog', { name, exact: true })
const field = (dialog: Locator, number: number) => dialog.getByTestId(`form-field-field_${number}`)
const toast = (page: Page, text: string) => page.locator('.p-toast-message').filter({ hasText: text })
const row = (page: Page, text: string) => page.getByRole('row').filter({ hasText: text })
const statusOf = (target: Locator) => target.locator('.p-tag')
const card = (page: Page, id: number) => page.getByTestId(`form-card-${id}`)
const confirmAccept = (page: Page) => page.getByRole('alertdialog').locator('.p-confirmdialog-accept-button').click()
const confirmReject = (page: Page) => page.getByRole('alertdialog').locator('.p-confirmdialog-reject-button').click()

const shot = (page: Page, name: string) =>
  page.screenshot({ path: path.join(SHOTS, `${name}.png`), animations: 'disabled' })

/** 台本29 の写真の置き場所。 */
const shot5 = (page: Page, name: string) =>
  page.screenshot({ path: path.join(process.env.FORMS_SHOT5_DIR ?? SHOTS, `${name}.png`), animations: 'disabled' })

function respond(page: Page, method: string, pathname: string | RegExp) {
  return page.waitForResponse((r) => {
    if (r.request().method() !== method) return false
    const actual = new URL(r.url()).pathname
    return typeof pathname === 'string' ? actual === pathname : pathname.test(actual)
  }, { timeout: 120_000 })
}

/** 画面が送った、フォーム API と添付の実体への書き込み要求を記録する。 */
function recordWrites(page: Page): string[] {
  const writes: string[] = []
  page.on('request', (r) => {
    if (!['POST', 'PUT', 'DELETE'].includes(r.method())) return
    const url = new URL(r.url())
    if (/\/form-(submissions|templates)/.test(url.pathname) || r.url().includes('X-Amz-Signature')) {
      writes.push(`${r.method()} ${url.pathname}`)
    }
  })
  return writes
}

async function fillDate(page: Page, scope: Locator, value: string) {
  const input = scope.locator('input').first()
  await input.fill(value)
  await input.press('Tab')
  await expect(page.locator('.p-datepicker-panel')).toHaveCount(0)
}

async function chooseOption(page: Page, trigger: Locator, name: string) {
  await trigger.click()
  await page.getByRole('option', { name, exact: true }).click()
  // 閉じる途中の一覧が残ったまま次を開くと、選択肢が2つに見える
  await expect(page.locator('.p-select-overlay')).toHaveCount(0)
}

async function fillNumber(scope: Locator, value: string) {
  const input = scope.locator('input').first()
  await input.fill(value)
  await input.press('Tab')
}

async function fillAll(page: Page, dialog: Locator, values: { text: string, area: string, file: string }) {
  await field(dialog, 1).locator('input').fill(values.text)
  await field(dialog, 2).locator('textarea').fill(values.area)
  await fillNumber(field(dialog, 3), '12')
  await fillDate(page, field(dialog, 4), '2027-03-15')
  await chooseOption(page, field(dialog, 5).getByRole('combobox'), 'Gamma')
  await field(dialog, 6).getByRole('checkbox').check()
  await field(dialog, 7).locator('input[type="file"]').setInputFiles(png(values.file))
}

/** 項目ごとに入力欄がちょうど1つ。 */
async function expectOneControlPerField(dialog: Locator, count = 7) {
  for (let number = 1; number <= count; number++) {
    await expect(field(dialog, number), `field_${number}`).toBeVisible()
    await expect(field(dialog, number).locator('input, textarea, [role="combobox"]'), `field_${number} の入力欄`)
      .toHaveCount(1)
  }
}

async function openForms(page: Page, kind: Kind, scope: Scope = scopes[kind]) {
  await gotoAndHydrate(page, pageBase(kind, scope))
}

/**
 * ダイアログは開く動きが終わると閉じるボタンへフォーカスを移す。
 * その前に入力を始めると、打った内容がボタン側へ行って欄が空になることがあるので、移り終わるのを待つ。
 */
async function opened(dialog: Locator) {
  await expect(dialog.locator('.p-dialog-close-button')).toBeFocused()
}

async function openCard(page: Page, id: number, title: '回答を提出' | '回答を編集' = '回答を提出') {
  await card(page, id).click()
  const dialog = answerDialog(page, title)
  await expect(field(dialog, 1)).toBeVisible()
  await opened(dialog)
  return dialog
}

/** 一覧のカードから文字とファイルを入れて提出する（承認の検査の前提も画面で作る）。 */
async function submitTextAndFile(page: Page, kind: Kind, templateId: number, text: string, file?: string) {
  const dialog = await openCard(page, templateId)
  await field(dialog, 1).locator('input').fill(text)
  if (file) await field(dialog, 2).locator('input[type="file"]').setInputFiles(png(file))
  const done = file
    ? respond(page, 'POST', new RegExp(`^${apiBase(kind)}/form-submissions/\\d+/submit$`))
    : respond(page, 'POST', `${apiBase(kind)}/form-submissions`)
  await dialog.getByTestId('form-submission-submit').click()
  expect((await done).ok()).toBe(true)
  await expect(dialog).toHaveCount(0)
}

async function openEditorFor(page: Page, name: string) {
  await row(page, name).getByRole('button', { name: 'フォームテンプレート編集', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: 'フォームテンプレート編集', exact: true })
  await expect(dialog.getByTestId('form-editor-name')).toHaveValue(name)
  return dialog
}

async function openSubmissions(page: Page, kind: Kind, templateId: number, name: string) {
  await gotoAndHydrate(page, `${pageBase(kind)}/templates`)
  await row(page, name).getByRole('button', { name: '提出を見る', exact: true }).click()
  await expect(page).toHaveURL(new RegExp(`${pageBase(kind)}/submissions/${templateId}$`), { timeout: 120_000 })
}

async function viewDetail(page: Page, target: Locator) {
  await target.getByTestId('submission-view').click()
  const dialog = answerDialog(page, '提出内容')
  await expect(dialog.getByTestId('submission-submitter')).toBeVisible()
  return dialog
}

const ACTION_BUTTONS = ['承認', '却下', '差戻し'] as const

const RETURN_CONFIRM = 'この提出を差し戻しますか？回答者は内容を直して再提出できます'
const RETURN_CONFIRM_CLOSED = 'この提出を差し戻しますか？受付が終わっているため、回答者は再提出できません'
const confirmText = (page: Page) => page.getByRole('alertdialog').locator('.p-confirmdialog-message')

async function act(page: Page, dialog: Locator, label: (typeof ACTION_BUTTONS)[number], done: string, after: string, message?: string) {
  await dialog.getByRole('button', { name: label, exact: true }).click()
  if (message) await expect(confirmText(page)).toHaveText(message)
  await confirmAccept(page)
  await expect(toast(page, done)).toBeVisible()
  // 取り直した内容が出てから、操作が残っていないことを確かめる
  await expect(dialog.locator('.p-tag')).toHaveText(after)
}

async function expectNoActions(dialog: Locator) {
  for (const label of ACTION_BUTTONS) {
    await expect(dialog.getByRole('button', { name: label, exact: true })).toHaveCount(0)
  }
}

/** 未保存の変更がある画面を離れる確認（window.confirm と beforeunload）を、次の1回だけ「破棄する」にする。 */
const discardNext = (page: Page) => page.once('dialog', (d) => void d.accept())

/** form モジュールは任意の機能なので、サイドバーの入口を確かめる前に有効にする。 */
async function enableForms(kind: Kind) {
  const base = `/api/v1/${kind}/${scopes[kind].slug}/modules`
  const catalog = await must(owner, 'GET', `${base}/catalog`)
  const form = (catalog.data.modules as { moduleId: number, slug: string, isEnabled: boolean }[]).find((m) => m.slug === 'form')!
  if (!form.isEnabled) await must(owner, 'PATCH', `${base}/${form.moduleId}/toggle`, { moduleId: form.moduleId, enabled: true })
}

// ------------------------------------------------------------------ 締切

/** 利用者（Asia/Tokyo）の画面に出る日時と対で持つ。 */
const FUTURE = { iso: '2027-01-31T12:30:00+09:00', shown: '2027/01/31 12:30' }
const EXTENDED = { iso: '2027-02-28T18:45:00+09:00', shown: '2027/02/28 18:45' }
const PAST = { iso: '2020-01-31T12:30:00+09:00', shown: '2020/01/31 12:30' }

/** 公開後の締切は画面で変えられないので API で変える。 */
async function setDeadline(kind: Kind, templateId: number, body: { deadline: string } | { clearDeadline: true }, scope: Scope = scopes[kind], admin: Actor = owner) {
  await must(admin, 'PUT', `${apiBase(kind, scope)}/form-templates/${templateId}`, body)
}

const notice = (dialog: Locator) => dialog.getByTestId('form-submission-notice')
const submitButton = (dialog: Locator) => dialog.getByTestId('form-submission-submit')
const draftButton = (dialog: Locator) => dialog.getByTestId('form-submission-save-draft')
const CLOSED_NEW = '締切を過ぎたため、新しい回答はできません'
const CLOSED_BOTH = '締切を過ぎたため、保存も提出もできません。入力した内容はこの画面に残っています'
const CLOSED_SUBMIT = '締切を過ぎたため提出できません。下書きは保存できます'
const UNPUBLISHED_BOTH = '公開が終了したため、保存も提出もできません。入力した内容はこの画面に残っています'
const UNPUBLISHED_SUBMIT = '公開が終了したため提出できません。下書きは保存できます'
const DRAFT_KEPT = '提出は完了していません。下書きは残っているので、もう一度お試しください'

/** 列見出しの位置から、その行の値のセルを取る。 */
async function cellUnder(page: Page, target: Locator, header: string) {
  await expect(target).toBeVisible()
  const headers = (await page.getByRole('columnheader').allInnerTexts()).map((text) => text.trim())
  expect(headers, '列見出し').toContain(header)
  return target.getByRole('cell').nth(headers.indexOf(header))
}

async function submitRefused(page: Page, kind: Kind, dialog: Locator, path: string | RegExp, code = 'FORM_012') {
  const refused = respond(page, 'POST', path)
  await submitButton(dialog).click()
  const response = await refused
  expect(response.status()).toBe(409)
  expect(await response.text()).toContain(code)
}

/** 締切後の下書き: 提出だけが止まり、値を直して下書き保存でき、開き直すと直した値が出る。 */
async function expectOnlySubmitClosed(page: Page, kind: Kind, dialog: Locator, name: string, fileName?: string) {
  await expect(notice(dialog)).toHaveText(CLOSED_SUBMIT)
  await expect(submitButton(dialog)).toBeDisabled()
  await expect(draftButton(dialog)).toBeEnabled()
  await expect(toast(page, DRAFT_KEPT)).toHaveCount(0)
  await expect(toast(page, '回答を提出しました')).toHaveCount(0)
  await expect(toast(page, CLOSED_SUBMIT), 'トーストは消える').toHaveCount(0, { timeout: 30_000 })
  await expect(notice(dialog), 'トーストが消えた後も案内が残る').toBeVisible()
  await field(dialog, 1).locator('input').fill('締切後に直した値')
  const saved = respond(page, 'PUT', new RegExp(`^${apiBase(kind)}/form-submissions/\\d+$`))
  await draftButton(dialog).click()
  expect((await saved).status()).toBe(200)
  await expect(toast(page, '下書きを保存しました')).toBeVisible()
  await expect(dialog).toHaveCount(0)
  await page.reload()
  await expect(row(page, name)).toHaveCount(1)
  await expect(statusOf(row(page, name))).toHaveText('下書き')
  await row(page, name).getByTestId('submission-open').click()
  const again = answerDialog(page, '回答を編集')
  await expect(field(again, 1).locator('input')).toHaveValue('締切後に直した値')
  if (fileName) await expect(field(again, 2)).toContainText(fileName)
  await opened(again)
  await again.getByTestId('form-submission-close').click()
  await expect(again).toHaveCount(0)
}

/** openAs はログイン時点の言語を毎回の読み込みで書き戻すので、画面で言語を切り替えてからログインし直す（390px）。 */
async function localized(browser: Browser, actor: Actor, from: 'ja' | (typeof TRANSLATED_LANGS)[number], to: 'ja' | (typeof TRANSLATED_LANGS)[number]) {
  const first = await openAs(browser, actor)
  await switchLanguage(first.page, from, to)
  const cookies = (await first.context.cookies()).filter((c) => c.name === 'i18n_locale')
  await first.context.close()
  const session = await openAs(browser, actor)
  await session.context.addCookies(cookies)
  await session.page.setViewportSize({ width: 390, height: 844 })
  return session
}

/** 写真を撮り、ダイアログ・案内・確認文が画面の幅からはみ出していないことを見る。 */
async function fits(target: Page, label: string) {
  await shot5(target, label)
  const overflow = await target.evaluate(() => {
    const out = [document.documentElement.scrollWidth - document.documentElement.clientWidth]
    for (const el of document.querySelectorAll<HTMLElement>('.p-dialog, .p-dialog-content, [data-testid="form-submission-notice"], .p-confirmdialog-message')) {
      const box = el.getBoundingClientRect()
      out.push(el.scrollWidth - el.clientWidth, box.right - window.innerWidth, -box.left)
    }
    return Math.max(...out)
  })
  expect.soft(overflow, `${label}: 横はみ出し`).toBeLessThanOrEqual(1)
}

async function noJapanese(lang: string, target: Locator, label: string) {
  const text = await target.innerText()
  const pattern = lang === 'zh' ? /[぀-ヺー-ヿ]/ : /[぀-ヺー-ヿ一-鿿]/
  expect.soft(text.split('\n').filter((line) => pattern.test(line)), `${label}: 日本語`).toEqual([])
}

// ------------------------------------------------------------------ 検査

for (const kind of KINDS) {
  test.describe(kind, () => {
    test(`1 ${kind}: 管理者が slug の URL から7種類の項目のテンプレートを作り、編集して公開する`, async ({ browser }) => {
      const name = unique('作成フォーム')
      const admin = await openAs(browser, owner)
      try {
        const page = admin.page
        const base = `${apiBase(kind)}/form-templates`
        const writes = recordWrites(page)
        await gotoAndHydrate(page, `${pageBase(kind)}/templates`)
        await page.getByRole('button', { name: 'テンプレート作成', exact: true }).click()
        const dialog = page.getByRole('dialog', { name: 'フォームテンプレート作成', exact: true })
        await dialog.getByTestId('form-editor-name').fill(name)
        await dialog.getByTestId('form-editor-description').fill('画面から作った説明')
        await dialog.locator('#reqApproval').check()

        const typeNames: Record<string, string> = {
          TEXT: 'テキスト', TEXTAREA: 'テキストエリア', NUMBER: '数値', DATE: '日付',
          SELECT: '選択', CHECKBOX: 'チェックボックス', FILE: 'ファイル',
        }
        const required = new Set(['TEXT', 'NUMBER', 'CHECKBOX', 'FILE'])
        const box = (target: Locator, index: number) =>
          target.locator('div.rounded.border').filter({ has: page.getByTestId(`field-${index}-label`) })
        for (const [index, type] of TYPES.entries()) {
          await dialog.getByRole('button', { name: 'フィールド追加', exact: true }).click()
          await dialog.getByTestId(`field-${index}-label`).fill(LABELS[type])
          await chooseOption(page, dialog.getByTestId(`field-${index}-type`), typeNames[type]!)
          if (required.has(type)) await box(dialog, index).getByRole('checkbox', { name: '必須' }).check()
          if (type === 'SELECT') {
            for (const [optionIndex, option] of ['Alpha', 'Beta', 'Gamma'].entries()) {
              await box(dialog, index).getByRole('button', { name: '選択肢を追加', exact: true }).click()
              await dialog.getByTestId(`field-${index}-option-${optionIndex}`).fill(option)
            }
            // 追加した選択肢を1つ削除できる
            await box(dialog, index).getByRole('button', { name: '選択肢 2 を削除', exact: true }).click()
            await expect(dialog.getByTestId(`field-${index}-option-1`)).toHaveValue('Gamma')
            await expect(dialog.getByTestId(`field-${index}-option-2`)).toHaveCount(0)
          }
        }
        await shot(page, `${kind}-1-editor`)
        const created = respond(page, 'POST', base)
        await dialog.getByTestId('form-editor-save').click()
        const response = await created
        expect(response.status()).toBe(201)
        const id = ((await response.json()) as { data: { id: number } }).data.id
        await expect(toast(page, 'テンプレートを作成しました')).toBeVisible()
        await expect(statusOf(row(page, name))).toHaveText('下書き')

        const expectSaved = async (editor: Locator, description: string) => {
          await expect(editor.getByTestId('form-editor-description')).toHaveValue(description)
          await expect(editor.locator('#reqApproval')).toBeChecked()
          for (const [index, type] of TYPES.entries()) {
            await expect(editor.getByTestId(`field-${index}-label`)).toHaveValue(LABELS[type])
            await expect(editor.getByTestId(`field-${index}-type`)).toContainText(typeNames[type]!)
            const requiredBox = box(editor, index).getByRole('checkbox', { name: '必須' })
            if (required.has(type)) await expect(requiredBox).toBeChecked()
            else await expect(requiredBox).not.toBeChecked()
          }
          await expect(editor.getByTestId('field-4-option-0')).toHaveValue('Alpha')
          await expect(editor.getByTestId('field-4-option-1')).toHaveValue('Gamma')
          await expect(editor.getByTestId('field-4-option-2')).toHaveCount(0)
        }
        // 開き直し → 説明だけ直して保存 → もう一度開いても設定が残る
        await page.reload()
        const editor = await openEditorFor(page, name)
        await expectSaved(editor, '画面から作った説明')
        await editor.getByTestId('form-editor-description').fill('直した説明')
        const updated = respond(page, 'PUT', `${base}/${id}`)
        await editor.getByTestId('form-editor-save').click()
        expect((await updated).status()).toBe(200)
        await expect(toast(page, 'テンプレートを更新しました')).toBeVisible()
        await page.reload()
        const reopened = await openEditorFor(page, name)
        await expectSaved(reopened, '直した説明')
        await reopened.getByRole('button', { name: 'キャンセル', exact: true }).click()
        await expect(reopened).toHaveCount(0)

        // 公開の確認でキャンセルすると公開されない
        const publish = row(page, name).getByRole('button', { name: '公開', exact: true })
        await publish.click()
        await expect(page.getByRole('alertdialog')).toContainText('このフォームを公開しますか')
        await confirmReject(page)
        await expect(page.getByRole('alertdialog')).toHaveCount(0)
        await page.reload()
        await expect(statusOf(row(page, name))).toHaveText('下書き')
        expect(writes.filter((w) => w.endsWith('/publish'))).toEqual([])

        const published = respond(page, 'POST', `${base}/${id}/publish`)
        await publish.click()
        await confirmAccept(page)
        expect((await published).status()).toBe(200)
        await expect(statusOf(row(page, name))).toHaveText('公開中')
        expect(new URL(page.url()).pathname).toBe(`${pageBase(kind)}/templates`)
      } finally {
        await admin.context.close()
      }
    })

    test(`2 ${kind}: 一般メンバーがカードを1回押して全項目に入力し、1回目の操作で提出する`, async ({ browser }) => {
      const name = unique('全項目フォーム')
      const id = await seedTemplate(kind, name, allTypes(() => true), { targetCount: 5 })
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        const writes = recordWrites(page)
        await openForms(page, kind)
        await expect(card(page, id)).toContainText('提出数: 0 / 5')
        const dialog = await openCard(page, id)
        await expectOneControlPerField(dialog)
        for (const label of Object.values(LABELS)) await expect(dialog.getByText(label)).toBeVisible()
        await fillAll(page, dialog, { text: '山田 太郎', area: '1行目\n2行目', file: 'proof.png' })
        await expect(field(dialog, 7)).toContainText('proof.png')
        await shot(page, `${kind}-2-answer-filled`)
        const uploaded = page.waitForResponse((r) => r.request().method() === 'PUT' && r.url().includes('X-Amz-Signature'), { timeout: 120_000 })
        const submitted = respond(page, 'POST', new RegExp(`^${apiBase(kind)}/form-submissions/\\d+/submit$`))
        await dialog.getByTestId('form-submission-submit').click()
        expect((await uploaded).status(), '添付の実体の PUT').toBe(200)
        expect((await submitted).status()).toBe(200)
        await expect(toast(page, '回答を提出しました')).toBeVisible()
        await expect(toast(page, '下書きを保存しました')).toHaveCount(0)
        await expect(dialog).toHaveCount(0)
        await expect(row(page, name)).toHaveCount(1)
        await expect(statusOf(row(page, name))).toHaveText('提出済')
        await expect(card(page, id)).toContainText('提出数: 1 / 5')
        console.log(`[forms] ${kind} 提出の書き込み順: ${writes.join(' → ')}`)

        // 保存された値を画面で読み直す
        await page.reload()
        await row(page, name).getByTestId('submission-open').click()
        const view = answerDialog(page, '提出内容')
        await expect(field(view, 1).locator('input')).toHaveValue('山田 太郎')
        await expect(field(view, 2).locator('textarea')).toHaveValue('1行目\n2行目')
        await expect(field(view, 3).locator('input')).toHaveValue('12')
        await expect(field(view, 4).locator('input')).toHaveValue('2027-03-15')
        await expect(field(view, 5)).toContainText('Gamma')
        await expect(field(view, 6).getByRole('checkbox')).toBeChecked()
        await expect(field(view, 7)).toContainText('proof.png')
        await shot(page, `${kind}-2-answer-view`)
      } finally {
        await answerer.context.close()
      }
    })

    test(`3 ${kind}: 下書き保存・一覧から提出・下書きの削除・上限1回のフォーム`, async ({ browser }) => {
      const resumeName = unique('下書きフォーム')
      const deleteName = unique('削除フォーム')
      const limitName = unique('一回限りフォーム')
      const resumeId = await seedTemplate(kind, resumeName, textAndFile)
      const deleteId = await seedTemplate(kind, deleteName, textAndFile)
      const limitId = await seedTemplate(kind, limitName, textAndFile, { maxSubmissionsPerUser: 1 })
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await openForms(page, kind)
        const saveDraft = async (dialog: Locator) => {
          const saved = respond(page, 'POST', `${apiBase(kind)}/form-submissions`)
          await dialog.getByTestId('form-submission-save-draft').click()
          expect((await saved).status()).toBe(201)
          await expect(toast(page, '下書きを保存しました')).toBeVisible()
          await expect(toast(page, '回答を提出しました')).toHaveCount(0)
          await expect(dialog).toHaveCount(0)
        }

        // 必須が空でも下書きにできる
        await saveDraft(await openCard(page, resumeId))
        await expect(statusOf(row(page, resumeName))).toHaveText('下書き')
        await expect(card(page, resumeId)).toContainText('提出数: 0')
        await shot(page, `${kind}-3-draft-list`)
        // 一覧から開いて提出
        await page.reload()
        await row(page, resumeName).getByTestId('submission-open').click()
        const edit = answerDialog(page, '回答を編集')
        await opened(edit)
        await field(edit, 1).locator('input').fill('下書きから提出')
        const submitted = respond(page, 'POST', new RegExp(`^${apiBase(kind)}/form-submissions/\\d+/submit$`))
        await edit.getByTestId('form-submission-submit').click()
        expect((await submitted).status()).toBe(200)
        await expect(toast(page, '回答を提出しました')).toBeVisible()
        await expect(row(page, resumeName)).toHaveCount(1)
        await expect(statusOf(row(page, resumeName))).toHaveText('提出済')
        await expect(row(page, resumeName).getByTestId('submission-delete')).toHaveCount(0)
        await expect(card(page, resumeId)).toContainText('提出数: 1')

        // 別の下書きの削除（確認でキャンセルすると残る）
        await saveDraft(await openCard(page, deleteId))
        await row(page, deleteName).getByTestId('submission-delete').click()
        await confirmReject(page)
        await expect(row(page, deleteName)).toHaveCount(1)
        const deleted = respond(page, 'DELETE', new RegExp(`^${apiBase(kind)}/form-submissions/\\d+$`))
        await row(page, deleteName).getByTestId('submission-delete').click()
        await confirmAccept(page)
        expect((await deleted).status()).toBe(204)
        await expect(toast(page, '提出を削除しました')).toBeVisible()
        await expect(row(page, deleteName)).toHaveCount(0)
        await page.reload()
        await expect(row(page, resumeName)).toHaveCount(1)
        await expect(row(page, deleteName)).toHaveCount(0)

        // 上限1回: カードから下書きの続きが開く。提出後は2件目が作られない
        const first = await openCard(page, limitId)
        await field(first, 1).locator('input').fill('途中の回答')
        await saveDraft(first)
        await page.reload()
        const resumed = await openCard(page, limitId, '回答を編集')
        await expect(toast(page, '保存してある下書きの続きを表示しています')).toBeVisible()
        await expect(field(resumed, 1).locator('input')).toHaveValue('途中の回答')
        const limitSubmitted = respond(page, 'POST', new RegExp(`^${apiBase(kind)}/form-submissions/\\d+/submit$`))
        await resumed.getByTestId('form-submission-submit').click()
        expect((await limitSubmitted).status()).toBe(200)
        await expect(row(page, limitName)).toHaveCount(1)
        await expect(statusOf(row(page, limitName))).toHaveText('提出済')

        await page.reload()
        await expect(row(page, limitName)).toHaveCount(1)
        const writes = recordWrites(page)
        await card(page, limitId).click()
        await expect(toast(page, '提出できる回数の上限に達しています')).toBeVisible()
        await expect(page.getByRole('dialog'), '空の回答ダイアログを開かない').toHaveCount(0)
        expect(writes, '何も送らない').toEqual([])
        await shot(page, `${kind}-3-limit-reached`)

        // 画面を通さない直接の API も 409 で断り、2件目は作られない
        const rejection = await apiAs(member, 'POST', `${apiBase(kind)}/form-submissions`, {
          templateId: limitId, submitImmediately: true, values: [{ fieldKey: 'field_1', fieldType: 'TEXT', textValue: '2件目' }],
        })
        expect(rejection.status).toBe(409)
        expect(JSON.stringify(rejection.body)).toContain('FORM_007')
        await page.reload()
        await expect(row(page, limitName)).toHaveCount(1)
      } finally {
        await answerer.context.close()
      }
    })

    test(`4 ${kind}: 必須が空の提出と不正なファイルは送らずに案内する`, async ({ browser }) => {
      const name = unique('必須フォーム')
      const id = await seedTemplate(kind, name, allTypes(() => true))
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        const writes = recordWrites(page)
        await openForms(page, kind)
        const dialog = await openCard(page, id)
        const submit = dialog.getByTestId('form-submission-submit')
        await submit.click()
        for (const label of [LABELS.TEXT, LABELS.TEXTAREA, LABELS.NUMBER, LABELS.DATE, LABELS.SELECT, LABELS.FILE]) {
          await expect(dialog.getByRole('alert').filter({ hasText: `${label}は必須です` })).toBeVisible()
        }
        await expect(dialog.getByRole('alert').filter({ hasText: `${LABELS.CHECKBOX}にチェックを入れてください` })).toBeVisible()
        await shot(page, `${kind}-4-required`)

        await fillAll(page, dialog, { text: '名前', area: '備考', file: 'ok.png' })
        await field(dialog, 6).getByRole('checkbox').uncheck()
        await submit.click()
        await expect(field(dialog, 6).getByRole('alert')).toHaveText(`${LABELS.CHECKBOX}にチェックを入れてください`)
        await expect(dialog.getByRole('alert')).toHaveCount(1)
        await field(dialog, 6).getByRole('checkbox').check()

        const file = field(dialog, 7).locator('input[type="file"]')
        const blocked = async (message: string) => {
          await expect(field(dialog, 7).getByRole('alert')).toHaveText(message)
          await submit.click()
          await dialog.getByTestId('form-submission-save-draft').click()
          await expect(dialog).toBeVisible()
          await expect(field(dialog, 7).getByRole('alert')).toHaveText(message)
        }
        await file.setInputFiles({ name: 'empty.pdf', mimeType: 'application/pdf', buffer: Buffer.alloc(0) })
        await blocked('空のファイル（0バイト）は添付できません。内容のあるファイルを選んでください')
        await file.setInputFiles({ name: 'note.txt', mimeType: 'text/plain', buffer: Buffer.from('text') })
        await blocked('PDF・JPEG・PNG・GIF・WebPのファイルを選んでください')
        await expect(field(dialog, 7)).not.toContainText('ok.png')
        await file.setInputFiles({ name: 'big.pdf', mimeType: 'application/pdf', buffer: Buffer.alloc(10 * 1024 * 1024 + 1, 1) })
        await blocked('ファイルは10MB以下にしてください')
        await shot(page, `${kind}-4-invalid-file`)
        await dialog.getByTestId('form-file-remove-field_7').click()
        await expect(field(dialog, 7).getByRole('alert')).toHaveCount(0)
        expect(writes, '案内だけで何も送らない').toEqual([])
        await page.waitForTimeout(1_000)
        await expect(row(page, name)).toHaveCount(0)
      } finally {
        await answerer.context.close()
      }
    })

    test(`5 ${kind}: 差戻し → 直して再提出 → 承認、別の提出は却下`, async ({ browser }) => {
      const name = unique('承認フォーム')
      const id = await seedTemplate(kind, name, textAndFile, { requiresApproval: true, deadline: FUTURE.iso })
      const admin = await openAs(browser, owner)
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await openForms(page, kind)
        await submitTextAndFile(page, kind, id, '最初の回答', 'evidence.png')
        await expect(statusOf(row(page, name))).toHaveText('提出済')

        const manage = admin.page
        await openSubmissions(manage, kind, id, name)
        const target = row(manage, `ユーザー #${member.id}`)
        await expect(target).toHaveCount(1)
        await expect(statusOf(target)).toHaveText('提出済')
        await expect(target.getByRole('cell').nth(2), '提出回数').toHaveText('1')
        await expect(target.getByRole('cell').nth(3), '作成日').toContainText(String(new Date().getFullYear()))
        await shot(manage, `${kind}-5-submissions`)
        const detail = await viewDetail(manage, target)
        await expect(detail.getByTestId('submission-submitter')).toHaveText(`ユーザー #${member.id}`)
        await expect(detail.getByTestId('submission-value').nth(0)).toContainText('最初の回答')
        await expect(detail.getByTestId('submission-value').nth(1)).toContainText('evidence.png')
        await shot(manage, `${kind}-5-detail`)
        await act(manage, detail, '差戻し', '提出を差し戻しました', '差戻し', RETURN_CONFIRM)
        await expectNoActions(detail)
        await detail.locator('.p-dialog-close-button').click()
        await expect(statusOf(target)).toHaveText('差戻し')

        // メンバーは文字だけ直して再提出する。添付は残る
        await page.reload()
        await expect(statusOf(row(page, name))).toHaveText('差戻し')
        await expect(row(page, name).getByTestId('submission-delete')).toHaveCount(0)
        await row(page, name).getByTestId('submission-open').click()
        const edit = answerDialog(page, '回答を編集')
        await expect(field(edit, 2)).toContainText('evidence.png')
        await opened(edit)
        await field(edit, 1).locator('input').fill('直した回答')
        const resubmitted = respond(page, 'POST', new RegExp(`^${apiBase(kind)}/form-submissions/\\d+/submit$`))
        await edit.getByTestId('form-submission-submit').click()
        expect((await resubmitted).status()).toBe(200)
        await expect(row(page, name)).toHaveCount(1)
        await expect(statusOf(row(page, name))).toHaveText('提出済')

        await manage.reload()
        const again = await viewDetail(manage, target)
        await expect(again.getByTestId('submission-value').nth(0)).toContainText('直した回答')
        await expect(again.getByTestId('submission-value').nth(1)).toContainText('evidence.png')
        await act(manage, again, '承認', '提出を承認しました', '承認済')
        await expectNoActions(again)
        await again.locator('.p-dialog-close-button').click()
        await expect(statusOf(target)).toHaveText('承認済')

        // 別の提出を却下する
        await page.reload()
        await submitTextAndFile(page, kind, id, '却下される回答')
        await manage.reload()
        const second = row(manage, `ユーザー #${member.id}`).filter({ hasText: '提出済' })
        const rejecting = await viewDetail(manage, second)
        await expect(rejecting.getByTestId('submission-value').nth(0)).toContainText('却下される回答')
        await rejecting.getByRole('button', { name: '却下', exact: true }).click()
        await confirmReject(manage)
        await expect(rejecting.getByRole('button', { name: '却下', exact: true })).toBeVisible()
        await act(manage, rejecting, '却下', '提出を却下しました', '却下')
        await expectNoActions(rejecting)
        await rejecting.locator('.p-dialog-close-button').click()
        await expect(row(manage, '却下')).toHaveCount(1)
        const approved = await viewDetail(manage, row(manage, '承認済'))
        await expectNoActions(approved)
        await shot(manage, `${kind}-5-final`)

        await page.reload()
        for (const status of ['承認済', '却下']) {
          const mine = row(page, name).filter({ hasText: status })
          await expect(mine).toHaveCount(1)
          await expect(mine.getByTestId('submission-submit')).toHaveCount(0)
          await expect(mine.getByTestId('submission-delete')).toHaveCount(0)
        }
      } finally {
        await admin.context.close()
        await answerer.context.close()
      }
    })

    test(`6 ${kind}: 目標数・上限・締切は空で保存でき、消せる。負の値は案内する`, async ({ browser }) => {
      const name = unique('空欄フォーム')
      const admin = await openAs(browser, owner)
      try {
        const page = admin.page
        const base = `${apiBase(kind)}/form-templates`
        const writes = recordWrites(page)
        await gotoAndHydrate(page, `${pageBase(kind)}/templates`)
        await page.getByRole('button', { name: 'テンプレート作成', exact: true }).click()
        const dialog = page.getByRole('dialog', { name: 'フォームテンプレート作成', exact: true })
        await dialog.getByTestId('form-editor-name').fill(name)
        await dialog.getByRole('button', { name: 'フィールド追加', exact: true }).click()
        await dialog.getByTestId('field-0-label').fill('項目')
        const created = respond(page, 'POST', base)
        await dialog.getByTestId('form-editor-save').click()
        const response = await created
        expect(response.status()).toBe(201)
        const id = ((await response.json()) as { data: { id: number } }).data.id

        const input = (editor: Locator, testid: string) => editor.getByTestId(testid).locator('input').or(editor.locator(`input[data-testid="${testid}"]`)).first()
        const expectValues = async (editor: Locator, deadline: string, target: string, max: string) => {
          await expect(input(editor, 'form-editor-deadline')).toHaveValue(deadline)
          await expect(input(editor, 'form-editor-target')).toHaveValue(target)
          await expect(input(editor, 'form-editor-max')).toHaveValue(max)
        }
        const save = async (editor: Locator) => {
          const updated = respond(page, 'PUT', `${base}/${id}`)
          await editor.getByTestId('form-editor-save').click()
          expect((await updated).status()).toBe(200)
          await expect(editor).toHaveCount(0)
          await page.reload()
          return openEditorFor(page, name)
        }

        let editor = await openEditorFor(page, name)
        await expectValues(editor, '', '', '')
        // 空のまま保存できる
        editor = await save(editor)
        await expectValues(editor, '', '', '')
        // 値を入れて保存
        await input(editor, 'form-editor-deadline').fill('2027/01/31 12:30')
        await input(editor, 'form-editor-deadline').press('Tab')
        await input(editor, 'form-editor-target').fill('10')
        await input(editor, 'form-editor-target').press('Tab')
        await input(editor, 'form-editor-max').fill('2')
        await input(editor, 'form-editor-max').press('Tab')
        editor = await save(editor)
        await expectValues(editor, '2027/01/31 12:30', '10', '2')
        await expect(row(page, name)).toContainText('/ 10')

        // 負の値は欄の下に案内を出し、送らない
        const before = writes.length
        await input(editor, 'form-editor-target').fill('-1')
        await input(editor, 'form-editor-target').press('Tab')
        await input(editor, 'form-editor-max').fill('-3')
        await input(editor, 'form-editor-max').press('Tab')
        await editor.getByTestId('form-editor-save').click()
        await expect(editor.getByText('1以上の値を入力してください')).toHaveCount(2)
        await shot(page, `${kind}-6-negative`)
        expect(writes.length, '負の値では送らない').toBe(before)

        // 消して保存すると、開き直しても空
        for (const testid of ['form-editor-deadline', 'form-editor-target', 'form-editor-max']) {
          await input(editor, testid).fill('')
          await input(editor, testid).press('Tab')
        }
        editor = await save(editor)
        await expectValues(editor, '', '', '')
        await editor.getByRole('button', { name: 'キャンセル', exact: true }).click()
        await expect(row(page, name)).not.toContainText('/ 10')
        await expect(row(page, name)).not.toContainText('2027')
      } finally {
        await admin.context.close()
      }
    })

    test(`7 ${kind}: 終了したフォームには、開いていた画面や下書きからも提出できない`, async ({ browser }) => {
      const openName = unique('終了フォーム')
      const draftName = unique('終了下書きフォーム')
      const openId = await seedTemplate(kind, openName, textAndFile)
      const draftTemplate = await seedTemplate(kind, draftName, textAndFile)
      const admin = await openAs(browser, owner)
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await openForms(page, kind)
        const draft = await openCard(page, draftTemplate)
        await field(draft, 1).locator('input').fill('終了前の下書き')
        await draft.getByTestId('form-submission-save-draft').click()
        await expect(statusOf(row(page, draftName))).toHaveText('下書き')
        const dialog = await openCard(page, openId)
        await field(dialog, 1).locator('input').fill('終了直前の回答')

        const manage = admin.page
        const writes = recordWrites(manage)
        await gotoAndHydrate(manage, `${pageBase(kind)}/templates`)
        await row(manage, openName).getByRole('button', { name: '終了', exact: true }).click()
        await confirmReject(manage)
        await manage.reload()
        await expect(statusOf(row(manage, openName))).toHaveText('公開中')
        expect(writes).toEqual([])
        for (const [name, id] of [[openName, openId], [draftName, draftTemplate]] as const) {
          const closed = respond(manage, 'POST', `${apiBase(kind)}/form-templates/${id}/close`)
          await row(manage, name).getByRole('button', { name: '終了', exact: true }).click()
          await confirmAccept(manage)
          expect((await closed).status()).toBe(200)
          await expect(statusOf(row(manage, name))).toHaveText('終了')
          await expect(row(manage, name).getByRole('button', { name: '終了', exact: true })).toHaveCount(0)
        }

        // 開いていた画面からの提出
        const rejected = respond(page, 'POST', `${apiBase(kind)}/form-submissions`)
        await dialog.getByTestId('form-submission-submit').click()
        expect((await rejected).status()).toBe(409)
        await expect(page.locator('.p-toast-message').first()).toBeVisible()
        console.log(`[forms] ${kind} 終了後の提出の通知: ${(await page.locator('.p-toast-message').allInnerTexts()).join(' / ')}`)
        await expect(toast(page, '回答を提出しました')).toHaveCount(0)
        await expect(toast(page, UNPUBLISHED_BOTH)).toBeVisible()
        await expect(notice(dialog)).toHaveText(UNPUBLISHED_BOTH)
        await expect(toast(page, 'テンプレートが公開されていないため提出できません')).toHaveCount(0)
        await expect(field(dialog, 1).locator('input'), '入力が残る').toHaveValue('終了直前の回答')
        await shot(page, `${kind}-7-closed-submit`)

        discardNext(page)
        await page.reload()
        await expect(row(page, draftName)).toBeVisible()
        await expect(card(page, openId)).toHaveCount(0)
        await expect(card(page, draftTemplate)).toHaveCount(0)
        await expect(row(page, openName)).toHaveCount(0)
        // 下書きからの提出
        await row(page, draftName).getByTestId('submission-submit').click()
        const edit = answerDialog(page, '回答を編集')
        await expect(field(edit, 1).locator('input')).toHaveValue('終了前の下書き')
        const refused = page.waitForResponse((r) => ['PUT', 'POST'].includes(r.request().method())
          && r.url().includes('/form-submissions/') && r.status() === 409, { timeout: 120_000 })
        await edit.getByTestId('form-submission-submit').click()
        await refused
        await expect(toast(page, '回答を提出しました')).toHaveCount(0)
        await expect(notice(edit)).toHaveText(UNPUBLISHED_SUBMIT)
        await expect(toast(page, 'テンプレートが公開されていないため提出できません')).toHaveCount(0)
        await page.reload()
        await expect(statusOf(row(page, draftName))).toHaveText('下書き')
      } finally {
        await admin.context.close()
        await answerer.context.close()
      }
    })

    test(`8 ${kind}: 一般メンバー・他テナント・抜けた人は、URL を直打ちしてもデータも操作も出ない`, async ({ browser }) => {
      const name = unique('秘匿フォーム')
      const id = await seedTemplate(kind, name, textAndFile, { requiresApproval: true })
      const secret = unique('秘密の回答')
      const submission = await must(member, 'POST', `${apiBase(kind)}/form-submissions`, {
        templateId: id, submitImmediately: true, values: [{ fieldKey: 'field_1', fieldType: 'TEXT', textValue: secret }],
      })
      const submissionId = submission.data.id as number
      const detailPath = `${apiBase(kind)}/form-submissions/${submissionId}`

      expect((await apiAs(member, 'GET', detailPath)).status, '本人は 200').toBe(200)
      expect((await apiAs(owner, 'GET', detailPath)).status, '管理者は 200').toBe(200)
      expect((await apiAs(other, 'GET', detailPath)).status, '他の一般メンバーは 404').toBe(404)

      for (const [role, actor] of [['member', other], ['outsider', outsider], ['leaver', leaver]] as const) {
        await test.step(role, async () => {
          const denied = await apiAs(actor, 'GET', detailPath)
          expect.soft([403, 404], `${role} の詳細 API`).toContain(denied.status)
          const session = await openAs(browser, actor)
          try {
            const page = session.page
            const calls: string[] = []
            page.on('response', (r) => {
              const url = new URL(r.url())
              if (/\/form-(templates|submissions)/.test(url.pathname) && r.request().method() !== 'OPTIONS') {
                calls.push(`${r.status()} ${url.pathname}`)
              }
            })
            for (const [label, target] of [
              ['list', pageBase(kind)],
              ['templates', `${pageBase(kind)}/templates`],
              ['submissions', `${pageBase(kind)}/submissions/${id}`],
            ] as const) {
              calls.length = 0
              await page.goto(target, { waitUntil: 'domcontentloaded', timeout: 180_000 })
              const listForMember = role === 'member' && label === 'list'
              const settled = listForMember
                ? card(page, id)
                : page.getByTestId('scope-not-found').or(page.getByTestId(/error-state$/)).first()
              await expect.soft(settled, `${role} ${label} の画面`).toBeVisible({ timeout: 120_000 })
              const text = (await page.locator('main').last().innerText().catch(() => page.locator('body').innerText()))
                .replace(/\s+/g, ' ').slice(0, 300)
              console.log(`[forms] ${kind} ${role} ${label} 画面: ${text} | API: ${calls.join(', ') || 'なし'}`)
              await shot(page, `${kind}-8-${role}-${label}`)
              await expect.soft(page.getByText(secret), `${role} ${label}: 他人の回答`).toHaveCount(0)
              await expect.soft(page.getByText(`ユーザー #${member.id}`), `${role} ${label}: 提出者`).toHaveCount(0)
              for (const operation of ['テンプレート作成', 'テンプレート管理', ...ACTION_BUTTONS]) {
                await expect.soft(page.getByRole('button', { name: operation, exact: true }), `${role} ${label}: ${operation}`)
                  .toHaveCount(0)
              }
              await expect.soft(page.getByTestId('submission-view')).toHaveCount(0)
              await expect.soft(page.locator(`a[href$="${pageBase(kind)}/templates"]`), `${role} ${label}: 管理への導線`)
                .toHaveCount(0)
              if (!listForMember) await expect.soft(page.getByText(name), `${role} ${label}: フォーム名`).toHaveCount(0)
              if (role === 'member' && label !== 'list') {
                expect.soft(calls, `${role} ${label}: 管理の API を呼ばない`).toEqual([])
              }
              if (role !== 'member') {
                expect.soft(calls.filter((c) => !/^(401|403|404) /.test(c)), `${role} ${label}: 成功した API`).toEqual([])
              }
            }
          } finally {
            await session.context.close()
          }
        })
      }
    })

    test(`9a ${kind}: スマートフォン幅（375px）で回答と管理の画面がはみ出さず操作できる`, async ({ browser }) => {
      const name = unique('携帯フォーム長い名前の確認用テンプレート')
      const id = await seedTemplate(kind, name, allTypes((type) => type === 'TEXT'), { requiresApproval: true })
      const admin = await openAs(browser, owner)
      const answerer = await openAs(browser, member)
      const WIDTH = 375
      try {
        const page = answerer.page
        const manage = admin.page
        await page.setViewportSize({ width: WIDTH, height: 812 })
        await manage.setViewportSize({ width: WIDTH, height: 812 })

        const fits = async (target: Page, label: string, dialog?: Locator) => {
          await shot(target, `${kind}-9-${label}`)
          const overflow = await target.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
          expect.soft(overflow, `${label}: ページの横はみ出し`).toBeLessThanOrEqual(1)
          if (!dialog) return
          const size = await dialog.boundingBox()
          expect.soft(size!.x, `${label}: ダイアログ左端`).toBeGreaterThanOrEqual(-1)
          expect.soft(size!.x + size!.width, `${label}: ダイアログ右端`).toBeLessThanOrEqual(WIDTH + 1)
          const inner = await dialog.locator('.p-dialog-content').evaluate((el) => el.scrollWidth - el.clientWidth)
          expect.soft(inner, `${label}: ダイアログ内の横はみ出し`).toBeLessThanOrEqual(1)
        }

        await openForms(page, kind)
        await expect(card(page, id)).toBeVisible()
        await fits(page, 'member-list')
        const dialog = await openCard(page, id)
        await fits(page, 'member-dialog', dialog)
        await fillAll(page, dialog, { text: '携帯から', area: '備考', file: 'phone-attachment-with-a-very-long-file-name-for-overflow-check.png' })
        await fits(page, 'member-dialog-filled', dialog)
        const submit = dialog.getByTestId('form-submission-submit')
        await expect.soft(submit).toBeInViewport()
        await submit.click()
        await expect(toast(page, '回答を提出しました')).toBeVisible()
        await expect(statusOf(row(page, name))).toHaveText('提出済')
        await row(page, name).getByTestId('submission-open').scrollIntoViewIfNeeded()
        await fits(page, 'member-submitted')

        await gotoAndHydrate(manage, `${pageBase(kind)}/templates`)
        await expect(row(manage, name)).toBeVisible()
        await fits(manage, 'admin-templates')
        // 画面外の操作は、指で横に送れる入れ物の中にあること
        const swipeable = await row(manage, name).getByRole('button', { name: '提出を見る', exact: true }).evaluate((el) => {
          for (let node = el.parentElement; node; node = node.parentElement) {
            if (['auto', 'scroll'].includes(getComputedStyle(node).overflowX) && node.scrollWidth > node.clientWidth) return true
          }
          return el.getBoundingClientRect().right <= window.innerWidth
        })
        expect.soft(swipeable, '管理一覧の操作列に指で届く').toBe(true)
        await manage.getByRole('button', { name: 'テンプレート作成', exact: true }).click()
        const editor = manage.getByRole('dialog', { name: 'フォームテンプレート作成', exact: true })
        await editor.getByRole('button', { name: 'フィールド追加', exact: true }).click()
        await chooseOption(manage, editor.getByTestId('field-0-type'), '選択')
        await editor.getByRole('button', { name: '選択肢を追加', exact: true }).click()
        await fits(manage, 'admin-editor', editor)
        await expect.soft(editor.getByTestId('form-editor-save')).toBeInViewport()
        discardNext(manage)
        await editor.getByRole('button', { name: 'キャンセル', exact: true }).click()
        await expect(editor).toHaveCount(0)

        const view = row(manage, name).getByRole('button', { name: '提出を見る', exact: true })
        await view.scrollIntoViewIfNeeded()
        await view.click()
        const target = row(manage, `ユーザー #${member.id}`)
        await expect(target).toBeVisible({ timeout: 120_000 })
        await fits(manage, 'admin-submissions')
        await target.getByTestId('submission-view').scrollIntoViewIfNeeded()
        const detail = await viewDetail(manage, target)
        await fits(manage, 'admin-detail', detail)
        await expect.soft(detail.getByRole('button', { name: '承認', exact: true })).toBeInViewport()
        await act(manage, detail, '承認', '提出を承認しました', '承認済')
      } finally {
        await admin.context.close()
        await answerer.context.close()
      }
    })

    for (const lang of TRANSLATED_LANGS) {
      test(`9b ${kind} ${lang}: 表示を切り替えても日本語や訳キーが残らない`, async ({ browser }) => {
        const enAdmin = await createActor(`fs${lang}admin${kind}`)
        const enMember = await createActor(`fs${lang}member${kind}`)
        // 利用者が入れた値（スコープ名・フォーム名・項目名）が英字だけのスコープで確かめる
        const scope = kind === 'teams'
          ? await createTeam(enAdmin, `english forms ${Date.now()}`, 'MEMBERS_AND_ABOVE', LEDGER)
          : await createOrg(enAdmin, `english forms ${Date.now()}`, 'PRIVATE', LEDGER)
        await joinAsMember(kind, enAdmin, scope.slug, enMember)
        extraScopes.push({ kind, scope, admin: enAdmin, actors: [enMember] })
        const labels: Record<string, string> = {
          TEXT: 'Name', TEXTAREA: 'Notes', NUMBER: 'Count', DATE: 'Day', SELECT: 'Kind', CHECKBOX: 'Agree', FILE: 'Attachment',
        }
        const base = apiBase(kind, scope)
        const seeded = await must(enAdmin, 'POST', `${base}/form-templates`, {
          name: 'English form', requiresApproval: true, fields: allTypes(() => true, labels),
        })
        const id = seeded.data.id as number
        await must(enAdmin, 'POST', `${base}/form-templates/${id}/publish`)

        // openAs はログイン時点の言語を毎回の読み込みで書き戻すので、画面で言語を切り替えてからログインし直す
        const localized = async (actor: Actor) => {
          const first = await openAs(browser, actor)
          await switchLanguage(first.page, 'ja', lang)
          const cookies = (await first.context.cookies()).filter((c) => c.name === 'i18n_locale')
          await first.context.close()
          const session = await openAs(browser, actor)
          await session.context.addCookies(cookies)
          return session
        }
        const admin = await localized(enAdmin)
        const answerer = await localized(enMember)
        try {
          const page = answerer.page
          const manage = admin.page
          const clean = async (target: Page, region: Locator, label: string) => {
            await shot(target, `${kind}-9-${lang}-${label}`)
            const placeholders = await region.locator('input, textarea')
              .evaluateAll((nodes) => nodes.map((n) => n.getAttribute('placeholder') ?? ''))
            const attributes = await region.locator('[aria-label], [title]')
              .evaluateAll((nodes) => nodes.map((n) => `${n.getAttribute('aria-label') ?? ''} ${n.getAttribute('title') ?? ''}`))
            const text = [await region.innerText(), ...placeholders, ...attributes].join('\n')
            // 中国語は漢字を使うので、仮名だけを日本語の残りとみなす
            const residue = lang === 'zh' ? /[ぁ-ヺー-ヿ]/ : /[぀-ヿ一-鿿]/
            const japanese = text.split('\n').filter((line) => residue.test(line))
            expect.soft(japanese, `${label}: 日本語`).toEqual([])
            expect.soft(text.match(/\b(forms|button|common|dialog)\.[a-z_.]+/g) ?? [], `${label}: 訳キー`).toEqual([])
          }
          const main = (target: Page) => target.locator('main').last()

          await gotoAndHydrate(page, pageBase(kind, scope))
          await expect(card(page, id)).toBeVisible()
          await clean(page, main(page), 'member-list')
          await card(page, id).click()
          const dialog = page.getByRole('dialog')
          await expect(field(dialog, 1)).toBeVisible()
          await clean(page, dialog, 'member-dialog')
          await dialog.getByTestId('form-submission-submit').click()
          await expect(dialog.getByRole('alert')).toHaveCount(7)
          await clean(page, dialog, 'member-required')
          await field(dialog, 7).locator('input[type="file"]')
            .setInputFiles({ name: 'note.txt', mimeType: 'text/plain', buffer: Buffer.from('text') })
          await clean(page, dialog, 'member-invalid-file')
          await dialog.getByTestId('form-file-remove-field_7').click()
          await dialog.getByTestId('form-submission-save-draft').click()
          await expect(dialog).toHaveCount(0)
          await expect(page.locator('.p-toast-message').first()).toBeVisible()
          await clean(page, page.locator('.p-toast').first(), 'member-draft-toast')
          await expect(row(page, 'English form')).toBeVisible()
          await clean(page, main(page), 'member-draft-list')
          await row(page, 'English form').getByTestId('submission-delete').click()
          await clean(page, page.getByRole('alertdialog'), 'member-delete-confirm')
          await confirmReject(page)

          await page.reload()
          await card(page, id).click()
          await expect(field(dialog, 1)).toBeVisible()
          await fillAll(page, dialog, { text: 'Taro', area: 'Memo', file: 'english.png' })
          await dialog.getByTestId('form-submission-submit').click()
          await expect(dialog).toHaveCount(0, { timeout: 60_000 })
          await clean(page, main(page), 'member-submitted')

          await gotoAndHydrate(manage, `${pageBase(kind, scope)}/templates`)
          await expect(row(manage, 'English form')).toBeVisible()
          await clean(manage, main(manage), 'admin-templates')
          await main(manage).locator('button:has(.pi-plus)').first().click()
          const editor = manage.getByRole('dialog')
          await editor.locator('button:has(.pi-plus)').first().click()
          await chooseOption(manage, editor.getByTestId('field-0-type'), messages(lang, 'forms').field_type!.CHECKBOX!)
          await editor.getByTestId('form-editor-save').click()
          await clean(manage, editor, 'admin-editor')
          discardNext(manage)
          await editor.locator('.p-dialog-close-button').click()
          await row(manage, 'English form').locator('button:has(.pi-lock)').click()
          await clean(manage, manage.getByRole('alertdialog'), 'admin-close-confirm')
          await confirmReject(manage)
          await row(manage, 'English form').locator('button:has(.pi-inbox)').click()
          await expect(manage).toHaveURL(new RegExp(`/submissions/${id}$`), { timeout: 120_000 })
          const view = manage.getByTestId('submission-view')
          await expect(view).toHaveCount(1, { timeout: 120_000 })
          await clean(manage, main(manage), 'admin-submissions')
          await view.click()
          const detail = manage.getByRole('dialog')
          await expect(detail.getByTestId('submission-submitter')).toBeVisible()
          await clean(manage, detail, 'admin-detail')
          await detail.locator('button:has(.pi-check)').click()
          await clean(manage, manage.getByRole('alertdialog'), 'admin-approve-confirm')
          await confirmReject(manage)
        } finally {
          await admin.context.close()
          await answerer.context.close()
        }
      })
    }

    test(`10 ${kind}: テンプレート一覧のステータス絞り込みは、初期状態で「全て」と分かる`, async ({ browser }) => {
      const admin = await openAs(browser, owner)
      try {
        const page = admin.page
        await gotoAndHydrate(page, `${pageBase(kind)}/templates`)
        await expect(page.getByRole('button', { name: 'テンプレート作成', exact: true })).toBeVisible()
        await expect(page.locator('main .p-select-label').first()).toHaveText('全て')
      } finally {
        await admin.context.close()
      }
    })

    test(`11 ${kind}: 差戻し後の再提出で、提出数は増えない`, async ({ browser }) => {
      const name = unique('提出数フォーム')
      const id = await seedTemplate(kind, name, textAndFile, { requiresApproval: true })
      const submission = await must(member, 'POST', `${apiBase(kind)}/form-submissions`, {
        templateId: id, submitImmediately: true, values: [{ fieldKey: 'field_1', fieldType: 'TEXT', textValue: '初回' }],
      })
      await must(owner, 'POST', `${apiBase(kind)}/form-templates/${id}/submissions/${submission.data.id}/return`)
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await openForms(page, kind)
        await expect(statusOf(row(page, name))).toHaveText('差戻し')
        await row(page, name).getByTestId('submission-submit').click()
        const resubmitted = respond(page, 'POST', new RegExp(`^${apiBase(kind)}/form-submissions/\\d+/submit$`))
        await answerDialog(page, '回答を編集').getByTestId('form-submission-submit').click()
        expect((await resubmitted).status()).toBe(200)
        await page.reload()
        await expect(row(page, name)).toHaveCount(1)
        await expect(card(page, id), '提出は1件のまま').toContainText('提出数: 1')
        await shot(page, `${kind}-11-count`)
      } finally {
        await answerer.context.close()
      }
    })

    test(`12 ${kind}: 署名の添付は PNG だけ・500KB まで`, async ({ browser }) => {
      const name = unique('署名フォーム')
      const id = await seedTemplate(kind, name, [
        textAndFile[0]!,
        { fieldKey: 'field_signature', fieldLabel: '署名欄', fieldType: 'FILE', isRequired: true, sortOrder: 1 },
      ])
      const limit = 500 * 1024
      const sized = (size: number) => ({
        name: `sign-${size}.png`, mimeType: 'image/png', buffer: Buffer.concat([PNG, Buffer.alloc(size - PNG.length)]),
      })
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        const writes = recordWrites(page)
        await openForms(page, kind)
        const dialog = await openCard(page, id)
        await field(dialog, 1).locator('input').fill('署名する人')
        const signature = dialog.getByTestId('form-field-field_signature')
        await expect(signature).toContainText('PNG（500KBまで）')
        const file = signature.locator('input[type="file"]')
        const blocked = async (message: string) => {
          await expect(signature.getByRole('alert')).toHaveText(message)
          await dialog.getByTestId('form-submission-submit').click()
          await dialog.getByTestId('form-submission-save-draft').click()
          await expect(dialog).toBeVisible()
          await expect(signature.getByRole('alert')).toHaveText(message)
        }
        await file.setInputFiles({ name: 'sign.jpg', mimeType: 'image/jpeg', buffer: PNG })
        await blocked('署名の画像はPNGファイルを選んでください')
        await file.setInputFiles({ name: 'sign.pdf', mimeType: 'application/pdf', buffer: PNG })
        await blocked('署名の画像はPNGファイルを選んでください')
        await file.setInputFiles(sized(limit + 1))
        await blocked('署名の画像は500KB以下にしてください')
        await shot(page, `${kind}-12-signature-rejected`)
        expect(writes, '案内だけで何も送らない').toEqual([])

        // ちょうど 500KB の PNG は受け付けて提出できる
        await file.setInputFiles(sized(limit))
        await expect(signature.getByRole('alert')).toHaveCount(0)
        const uploaded = page.waitForResponse((r) => r.request().method() === 'PUT' && r.url().includes('X-Amz-Signature'), { timeout: 120_000 })
        const submitted = respond(page, 'POST', new RegExp(`^${apiBase(kind)}/form-submissions/\\d+/submit$`))
        await dialog.getByTestId('form-submission-submit').click()
        expect((await uploaded).status(), '署名の実体の PUT').toBe(200)
        expect((await submitted).status()).toBe(200)
        await expect(dialog).toHaveCount(0)
        await expect(statusOf(row(page, name))).toHaveText('提出済')
      } finally {
        await answerer.context.close()
      }
    })

    test(`13 ${kind}: 添付のアップロードが途中で失敗しても、入力が残り、もう一度で提出できる`, async ({ browser }) => {
      const name = unique('送信失敗フォーム')
      const id = await seedTemplate(kind, name, textAndFile)
      const mine = async () => {
        const res = await apiAs(member, 'GET', `${apiBase(kind)}/form-submissions/my?templateId=${id}&size=10`)
        expect(res.status).toBe(200)
        return (res.body.data as { status: string }[]).map((s) => s.status)
      }
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        const writes = recordWrites(page)
        await openForms(page, kind)
        const dialog = await openCard(page, id)
        await field(dialog, 1).locator('input').fill('失敗しても残る回答')
        await field(dialog, 2).locator('input[type="file"]').setInputFiles(png('retry.png'))

        // 実体の PUT だけを1回失敗させる（ほかは差し替えない）
        let aborted = 0
        await page.route((url) => url.searchParams.has('X-Amz-Signature'), async (route) => {
          if (route.request().method() === 'PUT' && aborted === 0) {
            aborted++
            await route.abort('failed')
          } else {
            await route.continue()
          }
        })
        await dialog.getByTestId('form-submission-submit').click()
        await expect(toast(page, 'ファイルのアップロードに失敗しました')).toBeVisible()
        await expect(toast(page, '下書きは残っているので、もう一度お試しください')).toBeVisible()
        expect(aborted, 'PUT を失敗させた').toBe(1)
        await expect(toast(page, '回答を提出しました')).toHaveCount(0)
        await expect(field(dialog, 1).locator('input'), '入力が残る').toHaveValue('失敗しても残る回答')
        await expect(field(dialog, 2), '選んだ添付が残る').toContainText('retry.png')
        await expect(statusOf(row(page, name))).toHaveText('下書き')
        expect(await mine(), '提出済みにならない').toEqual(['DRAFT'])
        await shot(page, `${kind}-13-upload-failed`)

        const submitted = respond(page, 'POST', new RegExp(`^${apiBase(kind)}/form-submissions/\\d+/submit$`))
        await dialog.getByTestId('form-submission-submit').click()
        expect((await submitted).status()).toBe(200)
        await expect(dialog).toHaveCount(0)
        await expect(statusOf(row(page, name))).toHaveText('提出済')
        expect(await mine(), '下書きが増えない').toEqual(['SUBMITTED'])
        expect(writes.filter((w) => w === `POST ${apiBase(kind)}/form-submissions`), '下書きの作成は1回').toHaveLength(1)
      } finally {
        await answerer.context.close()
      }
    })

    test(`14 ${kind}: 既存の複数選択の項目は、画面で複数選んで提出でき、開き直しと管理者の詳細に出る`, async ({ browser }) => {
      // 複数選択は画面で新規に作れないので、テンプレートだけ API で用意する
      const name = unique('複数選択フォーム')
      const id = await seedTemplate(kind, name, [
        textAndFile[0]!,
        {
          fieldKey: 'field_2', fieldLabel: '希望欄', fieldType: 'MULTI_SELECT', isRequired: true, sortOrder: 1,
          optionsJson: JSON.stringify(['Alpha', 'Beta', 'Gamma']),
        },
      ])
      const admin = await openAs(browser, owner)
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await openForms(page, kind)
        const dialog = await openCard(page, id)
        await field(dialog, 1).locator('input').fill('複数選ぶ人')
        await dialog.getByTestId('form-submission-submit').click()
        await expect(field(dialog, 2).getByRole('alert')).toHaveText('希望欄は必須です')

        await field(dialog, 2).locator('.p-multiselect').click()
        const overlay = page.locator('.p-multiselect-overlay')
        for (const option of ['Alpha', 'Gamma']) await overlay.getByRole('option', { name: option, exact: true }).click()
        await shot(page, `${kind}-14-multi-options`)
        // 一覧の外を押して閉じる
        await dialog.locator('.p-dialog-header').click()
        await expect(overlay).toHaveCount(0)
        await expect(field(dialog, 2).locator('.p-chip')).toHaveText(['Alpha', 'Gamma'])
        await shot(page, `${kind}-14-multi-filled`)
        const submitted = respond(page, 'POST', `${apiBase(kind)}/form-submissions`)
        await dialog.getByTestId('form-submission-submit').click()
        expect((await submitted).status()).toBe(201)
        await expect(toast(page, '回答を提出しました')).toBeVisible()
        await expect(dialog).toHaveCount(0)

        await page.reload()
        await row(page, name).getByTestId('submission-open').click()
        const view = answerDialog(page, '提出内容')
        await expect(field(view, 2).locator('.p-chip')).toHaveText(['Alpha', 'Gamma'])
        await shot(page, `${kind}-14-multi-view`)

        const manage = admin.page
        await openSubmissions(manage, kind, id, name)
        const detail = await viewDetail(manage, row(manage, `ユーザー #${member.id}`))
        const value = detail.getByTestId('submission-value').nth(1)
        await expect(value).toContainText('希望欄')
        await expect(value).toContainText('Alpha')
        await expect(value).toContainText('Gamma')
        await expect(value).not.toContainText('Beta')
        await expect(value, '保存の形式（JSON）を見せない').not.toContainText('["')
        await shot(manage, `${kind}-14-multi-admin`)
      } finally {
        await admin.context.close()
        await answerer.context.close()
      }
    })

    test(`15 ${kind}: 切れ目の無い長い名前・選択肢でも、360px と 390px で画面が横に広がらない`, async ({ browser }) => {
      const unbroken = 'ABCDEFGHIJ'.repeat(8)
      const japanese = '参加できる日が限られるため土曜日の午後の部だけを希望しますのでよろしく'
      const name = `${unique('L')}${'W'.repeat(60)}`
      const options = JSON.stringify([japanese, unbroken, '短い'])
      const id = await seedTemplate(kind, name, [
        { fieldKey: 'field_1', fieldLabel: unbroken, fieldType: 'SELECT', isRequired: false, sortOrder: 0, optionsJson: options },
        { fieldKey: 'field_2', fieldLabel: japanese, fieldType: 'MULTI_SELECT', isRequired: false, sortOrder: 1, optionsJson: options },
      ])
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        for (const width of [360, 390]) {
          await page.setViewportSize({ width, height: 800 })
          const fits = async (label: string) => {
            await shot(page, `${kind}-15-${width}-${label}`)
            const size = await page.evaluate(() => document.documentElement.scrollWidth)
            expect.soft(size, `${width}px ${label}: ページの幅`).toBeLessThanOrEqual(width)
          }
          const inside = async (target: Locator, label: string) => {
            const box = (await target.boundingBox())!
            expect.soft(box.x, `${width}px ${label}: 左端`).toBeGreaterThanOrEqual(-1)
            expect.soft(box.x + box.width, `${width}px ${label}: 右端`).toBeLessThanOrEqual(width + 1)
            const overflow = await target.evaluate((el) => el.scrollWidth - el.clientWidth)
            expect.soft(overflow, `${width}px ${label}: 中の横はみ出し`).toBeLessThanOrEqual(1)
          }
          await openForms(page, kind)
          await expect(card(page, id)).toBeVisible()
          await fits('list')
          const dialog = await openCard(page, id)
          await field(dialog, 1).getByRole('combobox').click()
          await inside(page.locator('.p-select-overlay .p-select-list-container'), '選択の一覧')
          await fits('select')
          await page.getByRole('option', { name: unbroken, exact: true }).click()
          await field(dialog, 2).locator('.p-multiselect').click()
          const overlay = page.locator('.p-multiselect-overlay')
          await inside(overlay.locator('.p-multiselect-list-container'), '複数選択の一覧')
          await overlay.getByRole('option', { name: japanese, exact: true }).click()
          await dialog.locator('.p-dialog-header').click()
          await expect(overlay).toHaveCount(0)
          await inside(dialog.locator('.p-dialog-content'), '回答ダイアログ')
          await fits('dialog')
          discardNext(page)
          await dialog.getByTestId('form-submission-close').click()
          await expect(dialog).toHaveCount(0)
        }
      } finally {
        await answerer.context.close()
      }
    })

    test(`16 ${kind}: サイドバーの「フォーム」から回答画面へ入れる`, async ({ browser }) => {
      await enableForms(kind)
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await gotoAndHydrate(page, `/${kind}/${scopes[kind].slug}`)
        // チーム・組織のサイドバーは全画面幅で Drawer。ハンバーガーから開く
        await page.getByTestId('scope-sidebar-toggle').click()
        const link = page.locator(`.p-drawer a[href="${pageBase(kind)}"]`)
        const category = page.locator('.p-drawer nav button', { hasText: kind === 'teams' ? 'タスク・進行' : '業務・運用' })
        await expect(category).toBeVisible()
        await expect(link).toBeAttached()
        if (!await link.isVisible()) await category.click()
        await expect(link).toHaveText('フォーム')
        await link.click()
        await expect(page).toHaveURL(new RegExp(`${pageBase(kind)}$`), { timeout: 120_000 })
        await shot(page, `${kind}-16-sidebar`)
      } finally {
        await answerer.context.close()
      }
    })

    test(`17 ${kind}: 古い画面からの下書きの保存と削除は、今の状態を知らせる`, async ({ browser }) => {
      const name = unique('二重タブフォーム')
      const id = await seedTemplate(kind, name, textAndFile)
      const draft = await must(member, 'POST', `${apiBase(kind)}/form-submissions`, {
        templateId: id, submitImmediately: false, values: [{ fieldKey: 'field_1', fieldType: 'TEXT', textValue: '下書き' }],
      })
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await openForms(page, kind)
        await row(page, name).getByTestId('submission-open').click()
        const dialog = answerDialog(page, '回答を編集')
        await opened(dialog)
        await field(dialog, 1).locator('input').fill('古いタブの入力')
        // 別のタブで提出したのと同じ状態にする
        await must(member, 'POST', `${apiBase(kind)}/form-submissions/${draft.data.id}/submit`)
        const writes = recordWrites(page)
        await dialog.getByTestId('form-submission-save-draft').click()
        await expect(dialog.getByTestId('form-submission-notice')).toContainText('すでに提出されています')
        await expect(field(dialog, 1).locator('input'), '入力が残る').toHaveValue('古いタブの入力')
        expect(writes, '上書きしない').toEqual([])
        await shot(page, `${kind}-17-already-submitted`)

        // 一覧が下書きのままの古い画面から消すと、断られて読み直す
        const second = await must(member, 'POST', `${apiBase(kind)}/form-submissions`, {
          templateId: id, submitImmediately: false, values: [{ fieldKey: 'field_1', fieldType: 'TEXT', textValue: '2件目' }],
        })
        discardNext(page)
        await page.reload()
        const target = row(page, name).filter({ hasText: '下書き' })
        await expect(target).toHaveCount(1)
        await must(member, 'POST', `${apiBase(kind)}/form-submissions/${second.data.id}/submit`)
        const refused = respond(page, 'DELETE', `${apiBase(kind)}/form-submissions/${second.data.id}`)
        await target.getByTestId('submission-delete').click()
        await confirmAccept(page)
        expect((await refused).status()).toBe(409)
        await expect(toast(page, '下書きではなくなったため、削除できません')).toBeVisible()
        await expect(row(page, name).filter({ hasText: '下書き' })).toHaveCount(0)
        await expect(row(page, name)).toHaveCount(2)
      } finally {
        await answerer.context.close()
      }
    })

    test(`18 ${kind}: 編集の許可があっても承認後は閲覧だけで、編集中に承認されたら理由を出して入力を残す`, async ({ browser }) => {
      const name = unique('承認後フォーム')
      const id = await seedTemplate(kind, name, textAndFile, { requiresApproval: true, allowEditAfterSubmit: true })
      const submission = await must(member, 'POST', `${apiBase(kind)}/form-submissions`, {
        templateId: id, submitImmediately: true, values: [{ fieldKey: 'field_1', fieldType: 'TEXT', textValue: '承認前' }],
      })
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await openForms(page, kind)
        await row(page, name).getByTestId('submission-open').click()
        const dialog = answerDialog(page, '回答を編集')
        await opened(dialog)
        await field(dialog, 1).locator('input').fill('承認と行き違いの直し')
        await must(owner, 'POST', `${apiBase(kind)}/form-templates/${id}/submissions/${submission.data.id}/approve`)
        const refused = respond(page, 'PUT', `${apiBase(kind)}/form-submissions/${submission.data.id}`)
        await dialog.getByTestId('form-submission-update').click()
        expect((await refused).status()).toBe(409)
        await expect(dialog.getByTestId('form-submission-notice')).toContainText('承認または却下されたため、更新できません')
        await expect(field(dialog, 1).locator('input'), '入力が残る').toHaveValue('承認と行き違いの直し')
        await shot(page, `${kind}-18-locked`)

        discardNext(page)
        await page.reload()
        await row(page, name).getByTestId('submission-open').click()
        const view = answerDialog(page, '提出内容')
        await expect(field(view, 1).locator('input')).toBeDisabled()
        await expect(view.getByTestId('form-submission-update')).toHaveCount(0)
      } finally {
        await answerer.context.close()
      }
    })

    test(`19 ${kind}: 公開の確認の「はい」を連打しても1回だけ送り、締切切れは確認で知らせる`, async ({ browser }) => {
      const name = unique('連打フォーム')
      const created = await must(owner, 'POST', `${apiBase(kind)}/form-templates`, {
        name, fields: textAndFile, deadline: '2020-01-01T00:00:00Z',
      })
      const admin = await openAs(browser, owner)
      try {
        const page = admin.page
        const writes = recordWrites(page)
        await gotoAndHydrate(page, `${pageBase(kind)}/templates`)
        await row(page, name).getByRole('button', { name: '公開', exact: true }).click()
        const confirm = page.getByRole('alertdialog')
        await expect(confirm).toContainText('締切を過ぎているため、回答できません')
        await expect(confirm).toContainText('公開後は内容を編集できません')
        await confirm.locator('.p-confirmdialog-accept-button').dblclick()
        await expect(statusOf(row(page, name))).toHaveText('公開中')
        await expect(row(page, name)).toContainText('公開後は編集不可')
        expect(writes).toEqual([`POST ${apiBase(kind)}/form-templates/${created.data.id}/publish`])
      } finally {
        await admin.context.close()
      }
    })

    test(`20 ${kind}: 未保存の入力があるまま閉じる・戻る・再読み込みは確認し、変更が無ければ聞かない`, async ({ browser }) => {
      const name = unique('離脱確認フォーム')
      const id = await seedTemplate(kind, name, textAndFile)
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        const asked: string[] = []
        let discard = false
        page.on('dialog', (d) => {
          asked.push(d.type())
          void (discard ? d.accept() : d.dismiss())
        })
        await openForms(page, kind)
        const untouched = await openCard(page, id)
        await untouched.getByTestId('form-submission-close').click()
        await expect(untouched).toHaveCount(0)
        expect(asked).toEqual([])

        const dialog = await openCard(page, id)
        await field(dialog, 1).locator('input').fill('書きかけ')
        await page.keyboard.press('Escape')
        await expect.poll(() => asked).toEqual(['confirm'])
        await expect(dialog).toBeVisible()
        await dialog.locator('.p-dialog-close-button').click()
        await expect.poll(() => asked).toEqual(['confirm', 'confirm'])
        // 確認で取り消すと読み込みは起きないので、完了を待たない形で再読み込みを始める
        await page.evaluate(() => { setTimeout(() => location.reload(), 0) })
        await expect.poll(() => asked.at(-1)).toBe('beforeunload')
        await expect(field(dialog, 1).locator('input')).toHaveValue('書きかけ')
        discard = true
        await dialog.getByTestId('form-submission-close').click()
        await expect(dialog).toHaveCount(0)
        expect(asked).toEqual(['confirm', 'confirm', 'beforeunload', 'confirm'])
      } finally {
        await answerer.context.close()
      }
    })

    test(`21 ${kind}: 締切はカード・回答ダイアログ・テンプレート一覧に日付と時刻で出る`, async ({ browser }) => {
      const name = unique('締切表示フォーム')
      const openName = unique('締切なしフォーム')
      const id = await seedTemplate(kind, name, textAndFile, { deadline: FUTURE.iso })
      const openId = await seedTemplate(kind, openName, textAndFile)
      const admin = await openAs(browser, owner)
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await openForms(page, kind)
        await expect(card(page, id)).toContainText(`期限: ${FUTURE.shown}`)
        await expect(card(page, id).getByTestId('form-card-closed')).toHaveCount(0)
        await expect(card(page, openId)).not.toContainText('期限:')
        const dialog = await openCard(page, id)
        await expect(dialog.getByTestId('form-submission-deadline')).toHaveText(`期限: ${FUTURE.shown}`)
        await shot(page, `${kind}-21-dialog`)
        await dialog.getByTestId('form-submission-close').click()
        await expect(dialog).toHaveCount(0)
        const without = await openCard(page, openId)
        await expect(without.getByTestId('form-submission-deadline')).toHaveCount(0)

        const manage = admin.page
        await gotoAndHydrate(manage, `${pageBase(kind)}/templates`)
        await expect(await cellUnder(manage, row(manage, name), '期限')).toHaveText(FUTURE.shown)
        await expect(await cellUnder(manage, row(manage, openName), '期限')).toHaveText('—')
        await shot(manage, `${kind}-21-templates`)
      } finally {
        await admin.context.close()
        await answerer.context.close()
      }
    })

    test(`22 ${kind}: 締切前に開いた新しい回答は、締切が過ぎると断られ、案内と入力が残る`, async ({ browser }) => {
      const name = unique('時間切れフォーム')
      const deadline = Date.now() + 120_000
      const id = await seedTemplate(kind, name, textAndFile, { deadline: new Date(deadline).toISOString() })
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await openForms(page, kind)
        const dialog = await openCard(page, id)
        await field(dialog, 1).locator('input').fill('締切をまたいだ回答')
        expect(Date.now(), '締切より前に書き終えている').toBeLessThan(deadline)
        // 締切は時刻そのものが条件なので、実際に過ぎるまで待つ
        await page.waitForTimeout(deadline - Date.now() + 3_000)
        await submitRefused(page, kind, dialog, `${apiBase(kind)}/form-submissions`)
        await expect(notice(dialog)).toHaveText(CLOSED_BOTH)
        await expect(submitButton(dialog)).toBeDisabled()
        await expect(draftButton(dialog)).toBeDisabled()
        await expect(field(dialog, 1).locator('input')).toHaveValue('締切をまたいだ回答')
        await expect(toast(page, DRAFT_KEPT)).toHaveCount(0)
        await expect(toast(page, CLOSED_BOTH), 'トーストは消える').toHaveCount(0, { timeout: 30_000 })
        await expect(notice(dialog)).toBeVisible()
        await shot(page, `${kind}-22-closed-new`)

        discardNext(page)
        await page.reload()
        await expect(card(page, id).getByTestId('form-card-closed')).toHaveText('締切済み')
        const writes = recordWrites(page)
        await card(page, id).click()
        await expect(toast(page, CLOSED_NEW)).toBeVisible()
        await expect(page.getByRole('dialog')).toHaveCount(0)
        await expect(row(page, name)).toHaveCount(0)
        expect(writes).toEqual([])
        await shot(page, `${kind}-22-card-closed`)
      } finally {
        await answerer.context.close()
      }
    })

    test(`23 ${kind}: 締切前に保存した添付つきの下書きは、締切後は提出だけ止まり、直して保存できる`, async ({ browser }) => {
      const name = unique('締切下書きフォーム')
      const id = await seedTemplate(kind, name, textAndFile, { deadline: FUTURE.iso })
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await openForms(page, kind)
        const first = await openCard(page, id)
        await field(first, 1).locator('input').fill('締切前の値')
        await field(first, 2).locator('input[type="file"]').setInputFiles(png('before.png'))
        await draftButton(first).click()
        await expect(toast(page, '下書きを保存しました')).toBeVisible()
        await expect(first).toHaveCount(0)

        await setDeadline(kind, id, { deadline: PAST.iso })
        await page.reload()
        await expect(card(page, id).getByTestId('form-card-closed')).toHaveText('締切済み')
        // 続きがあるので、締切済みのカードからも下書きが開く
        const dialog = await openCard(page, id, '回答を編集')
        await expect(field(dialog, 1).locator('input')).toHaveValue('締切前の値')
        await expect(field(dialog, 2)).toContainText('before.png')
        await expect(dialog.getByTestId('form-submission-deadline')).toHaveText(`期限: ${PAST.shown}`)
        await submitRefused(page, kind, dialog, new RegExp(`^${apiBase(kind)}/form-submissions/\\d+/submit$`))
        await shot(page, `${kind}-23-closed-draft`)
        await expectOnlySubmitClosed(page, kind, dialog, name, 'before.png')
      } finally {
        await answerer.context.close()
      }
    })

    test(`24 ${kind}: 添付の送信中に締切が過ぎたら下書きは残って保存でき、開いた後に過ぎた新規は下書きも作らない`, async ({ browser }) => {
      const midName = unique('送信中締切フォーム')
      const lateName = unique('添付時間切れフォーム')
      const midId = await seedTemplate(kind, midName, textAndFile, { deadline: FUTURE.iso })
      const lateId = await seedTemplate(kind, lateName, textAndFile, { deadline: FUTURE.iso })
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await openForms(page, kind)

        // 添付を選んだ新規の回答を開いた後に締切が過ぎると、下書きの作成から断られる
        const late = await openCard(page, lateId)
        await field(late, 1).locator('input').fill('間に合わない回答')
        await field(late, 2).locator('input[type="file"]').setInputFiles(png('late.png'))
        await setDeadline(kind, lateId, { deadline: PAST.iso })
        const writes = recordWrites(page)
        await submitRefused(page, kind, late, `${apiBase(kind)}/form-submissions`)
        await expect(notice(late)).toHaveText(CLOSED_BOTH)
        await expect(submitButton(late)).toBeDisabled()
        await expect(draftButton(late)).toBeDisabled()
        await expect(field(late, 2)).toContainText('late.png')
        expect(writes, '添付は送らない').toEqual([`POST ${apiBase(kind)}/form-submissions`])
        discardNext(page)
        await page.reload()
        await expect(row(page, lateName)).toHaveCount(0)

        // 添付の実体を送っている間に締切が過ぎる（要求は差し替えず、止めて流すだけ）
        const dialog = await openCard(page, midId)
        await field(dialog, 1).locator('input').fill('送信中の回答')
        await field(dialog, 2).locator('input[type="file"]').setInputFiles(png('mid.png'))
        let moved = false
        await page.route(/X-Amz-Signature/, async (route) => {
          if (route.request().method() === 'PUT' && !moved) {
            moved = true
            await setDeadline(kind, midId, { deadline: PAST.iso })
          }
          await route.continue()
        })
        await submitRefused(page, kind, dialog, new RegExp(`^${apiBase(kind)}/form-submissions/\\d+/submit$`))
        expect(moved, '添付の送信中に締切を変えた').toBe(true)
        await page.unroute(/X-Amz-Signature/)
        await expect(field(dialog, 1).locator('input')).toHaveValue('送信中の回答')
        await expect(field(dialog, 2)).toContainText('mid.png')
        await shot(page, `${kind}-24-mid-submit`)
        await expectOnlySubmitClosed(page, kind, dialog, midName, 'mid.png')
      } finally {
        await answerer.context.close()
      }
    })

    test(`25 ${kind}: 一覧を開いた後に締切が延長・解除されたら、締切済みのカードから回答できる`, async ({ browser }) => {
      const extendName = unique('延長フォーム')
      const clearName = unique('解除フォーム')
      const extendId = await seedTemplate(kind, extendName, textAndFile, { deadline: PAST.iso })
      const clearId = await seedTemplate(kind, clearName, textAndFile, { deadline: PAST.iso })
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await openForms(page, kind)
        for (const id of [extendId, clearId]) await expect(card(page, id).getByTestId('form-card-closed')).toHaveText('締切済み')
        // 延長前は開かない
        await card(page, extendId).click()
        await expect(toast(page, CLOSED_NEW)).toBeVisible()
        await expect(page.getByRole('dialog')).toHaveCount(0)

        await setDeadline(kind, extendId, { deadline: EXTENDED.iso })
        await setDeadline(kind, clearId, { clearDeadline: true })
        await expect(card(page, extendId), '画面は古いまま').toContainText(PAST.shown)
        const dialog = await openCard(page, extendId)
        await expect(dialog.getByTestId('form-submission-deadline')).toHaveText(`期限: ${EXTENDED.shown}`)
        await shot(page, `${kind}-25-extended`)
        await field(dialog, 1).locator('input').fill('延長後の回答')
        const submitted = respond(page, 'POST', `${apiBase(kind)}/form-submissions`)
        await submitButton(dialog).click()
        expect((await submitted).status()).toBe(201)
        await expect(dialog).toHaveCount(0)
        await expect(statusOf(row(page, extendName))).toHaveText('提出済')
        await expect(card(page, extendId)).toContainText(`期限: ${EXTENDED.shown}`)
        await expect(card(page, extendId).getByTestId('form-card-closed')).toHaveCount(0)

        const cleared = await openCard(page, clearId)
        await expect(cleared.getByTestId('form-submission-deadline')).toHaveCount(0)
      } finally {
        await answerer.context.close()
      }
    })

    test(`26 ${kind}: 値を入れた項目の必須エラーだけが消え、ほかの項目のエラーは残る`, async ({ browser }) => {
      const name = unique('エラー消去フォーム')
      const id = await seedTemplate(kind, name, [
        ...allTypes(() => true),
        {
          fieldKey: 'field_8', fieldLabel: '希望欄', fieldType: 'MULTI_SELECT', isRequired: true, sortOrder: 7,
          optionsJson: JSON.stringify(['Beta', 'Delta']),
        },
      ])
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        const writes = recordWrites(page)
        await openForms(page, kind)
        const dialog = await openCard(page, id)
        await submitButton(dialog).click()
        const alerts = dialog.getByRole('alert')
        await expect(alerts).toHaveCount(8)
        await shot(page, `${kind}-26-all-errors`)
        const inputs: [number, () => Promise<unknown>][] = [
          [1, () => field(dialog, 1).locator('input').fill('名前')],
          [2, () => field(dialog, 2).locator('textarea').fill('備考')],
          [3, () => fillNumber(field(dialog, 3), '3')],
          [4, () => fillDate(page, field(dialog, 4), '2027-03-15')],
          [5, () => chooseOption(page, field(dialog, 5).getByRole('combobox'), 'Alpha')],
          [6, () => field(dialog, 6).getByRole('checkbox').check()],
          [7, () => field(dialog, 7).locator('input[type="file"]').setInputFiles(png('error.png'))],
          [8, async () => {
            await field(dialog, 8).locator('.p-multiselect').click()
            await page.locator('.p-multiselect-overlay').getByRole('option', { name: 'Delta', exact: true }).click()
            await dialog.locator('.p-dialog-header').click()
            await expect(page.locator('.p-multiselect-overlay')).toHaveCount(0)
          }],
        ]
        for (const [number, input] of inputs) {
          await input()
          await expect(field(dialog, number).getByRole('alert'), `field_${number} のエラーは消える`).toHaveCount(0)
          await expect(field(dialog, number)).not.toHaveAttribute('data-invalid', 'true')
          await expect(alerts, `field_${number} より後のエラーは残る`).toHaveCount(8 - number)
        }
        expect(writes).toEqual([])
      } finally {
        await answerer.context.close()
      }
    })

    test(`27 ${kind}: 下書きの提出回数は一覧も詳細も「—」で、提出後は 1`, async ({ browser }) => {
      const name = unique('回数フォーム')
      const id = await seedTemplate(kind, name, textAndFile)
      const admin = await openAs(browser, owner)
      const answerer = await openAs(browser, member)
      try {
        const page = answerer.page
        await openForms(page, kind)
        const dialog = await openCard(page, id)
        await field(dialog, 1).locator('input').fill('数える回答')
        await draftButton(dialog).click()
        await expect(dialog).toHaveCount(0)
        await expect(await cellUnder(page, row(page, name), '提出回数')).toHaveText('—')
        await shot(page, `${kind}-27-member-draft`)

        const manage = admin.page
        const expectAdmin = async (value: string, status: string) => {
          await openSubmissions(manage, kind, id, name)
          const target = manage.getByRole('row').filter({ has: manage.getByTestId('submission-view') })
          await expect(target).toHaveCount(1, { timeout: 120_000 })
          await expect(statusOf(target)).toHaveText(status)
          await expect(await cellUnder(manage, target, '提出回数')).toHaveText(value)
          const detail = await viewDetail(manage, target)
          await expect(detail.locator('dt', { hasText: '提出回数' }).locator('+ dd')).toHaveText(value)
          await shot(manage, `${kind}-27-admin-${value === '1' ? 'submitted' : 'draft'}`)
        }
        await expectAdmin('—', '下書き')

        await row(page, name).getByTestId('submission-submit').click()
        const edit = answerDialog(page, '回答を編集')
        await opened(edit)
        await submitButton(edit).click()
        await expect(edit).toHaveCount(0)
        await expect(statusOf(row(page, name))).toHaveText('提出済')
        await expect(await cellUnder(page, row(page, name), '提出回数')).toHaveText('1')
        await expectAdmin('1', '提出済')
      } finally {
        await admin.context.close()
        await answerer.context.close()
      }
    })

    for (const lang of ['ja', 'de'] as const) {
      test(`28 ${kind} ${lang}: 締切の表示と案内は 390px と 1280px で画面からはみ出さない`, async ({ browser }) => {
        const viewAdmin = await createActor(`fsview${lang}admin${kind}`)
        const viewMember = await createActor(`fsview${lang}member${kind}`)
        const scope = kind === 'teams'
          ? await createTeam(viewAdmin, `view forms ${Date.now()}`, 'MEMBERS_AND_ABOVE', LEDGER)
          : await createOrg(viewAdmin, `view forms ${Date.now()}`, 'PRIVATE', LEDGER)
        await joinAsMember(kind, viewAdmin, scope.slug, viewMember)
        extraScopes.push({ kind, scope, admin: viewAdmin, actors: [viewMember] })
        const base = apiBase(kind, scope)
        const seed = async (name: string, deadline: string) => {
          const body = await must(viewAdmin, 'POST', `${base}/form-templates`, { name, fields: textAndFile, deadline })
          await must(viewAdmin, 'POST', `${base}/form-templates/${body.data.id}/publish`)
          return body.data.id as number
        }
        const localized = async (actor: Actor) => {
          const first = await openAs(browser, actor)
          await switchLanguage(first.page, 'ja', lang)
          const cookies = (await first.context.cookies()).filter((c) => c.name === 'i18n_locale')
          await first.context.close()
          const session = await openAs(browser, actor)
          await session.context.addCookies(cookies)
          return session
        }
        const words = messages(lang, 'forms')
        const admin = await localized(viewAdmin)
        const answerer = await localized(viewMember)
        try {
          const page = answerer.page
          const manage = admin.page
          // 閉じるときの破棄の確認は、出る回と出ない回があるので、受け手は1つだけにする
          page.on('dialog', (d) => void d.accept())
          const closedId = await seed(lang === 'de' ? 'Abgelaufene Umfrage' : '締め切ったアンケート', PAST.iso)
          for (const [width, height] of [[390, 844], [1280, 720]] as const) {
            await page.setViewportSize({ width, height })
            await manage.setViewportSize({ width, height })
            const draftName = lang === 'de' ? `Teilnahmeumfrage ${width}` : `夏合宿の参加確認アンケート ${width}`
            const draftId = await seed(draftName, FUTURE.iso)
            const newId = await seed(lang === 'de' ? `Neue Umfrage ${width}` : `新しいアンケート ${width}`, FUTURE.iso)
            const fits = async (target: Page, label: string) => {
              await shot(target, `${kind}-28-${lang}-${width}-${label}`)
              const overflow = await target.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
              expect.soft(overflow, `${width}px ${label}: ページの横はみ出し`).toBeLessThanOrEqual(1)
              const dialogs = target.locator('.p-dialog-content')
              if (await dialogs.count() > 0) {
                const inside = await dialogs.first().evaluate((el) => el.scrollWidth - el.clientWidth)
                expect.soft(inside, `${width}px ${label}: ダイアログの横はみ出し`).toBeLessThanOrEqual(1)
              }
            }
            const closeDialog = async () => {
              await page.locator('.p-dialog').getByTestId('form-submission-close').click()
              await expect(page.getByRole('dialog')).toHaveCount(0)
            }
            const dialog = page.getByRole('dialog')

            await gotoAndHydrate(page, pageBase(kind, scope))
            await card(page, draftId).click()
            await expect(field(dialog, 1)).toBeVisible()
            await opened(dialog)
            await field(dialog, 1).locator('input').fill('Muster')
            await draftButton(dialog).click()
            await expect(dialog).toHaveCount(0)
            await setDeadline(kind, draftId, { deadline: PAST.iso }, scope, viewAdmin)
            await card(page, draftId).click()
            await expect(field(dialog, 1).locator('input')).toHaveValue('Muster')
            await opened(dialog)
            await submitButton(dialog).click()
            await expect(notice(dialog)).toHaveText(words.answer!.deadline_closed_submit!)
            // 重なったトーストが消えてから、本文の案内を写す
            await expect(page.locator('.p-toast-message')).toHaveCount(0, { timeout: 30_000 })
            await fits(page, 'dialog-draft')
            await closeDialog()

            await card(page, newId).click()
            await expect(field(dialog, 1)).toBeVisible()
            await opened(dialog)
            await field(dialog, 1).locator('input').fill('Muster')
            await setDeadline(kind, newId, { deadline: PAST.iso }, scope, viewAdmin)
            await submitButton(dialog).click()
            await expect(notice(dialog)).toHaveText(words.answer!.deadline_closed!)
            // 重なったトーストが消えてから、本文の案内を写す
            await expect(page.locator('.p-toast-message')).toHaveCount(0, { timeout: 30_000 })
            await fits(page, 'dialog-new')
            await closeDialog()

            await page.reload()
            const tag = card(page, closedId).getByTestId('form-card-closed')
            await expect(tag).toHaveText(words.deadline_passed as unknown as string)
            await fits(page, 'cards')
            await card(page, closedId).scrollIntoViewIfNeeded()
            await card(page, closedId).screenshot({ path: path.join(SHOTS, `${kind}-28-${lang}-${width}-card.png`) })
            await card(page, closedId).click()
            await expect(toast(page, words.answer!.deadline_passed_new!)).toBeVisible()
            await fits(page, 'card-toast')

            await gotoAndHydrate(manage, `${pageBase(kind, scope)}/templates`)
            const header = words.column!.deadline!
            const cell = await cellUnder(manage, row(manage, draftName), header)
            await cell.evaluate((el) => el.scrollIntoView({ block: 'center', inline: 'center' }))
            await fits(manage, 'templates')
            const box = (await cell.boundingBox())!
            console.log(`[forms] ${kind} ${lang} ${width}px 期限の列: 幅 ${Math.round(box.width)} 高さ ${Math.round(box.height)} 文字 ${await cell.innerText()}`)
          }
        } finally {
          await admin.context.close()
          await answerer.context.close()
        }
      })
    }

    for (const ending of ['deadline', 'close'] as const) {
      const no = ending === 'deadline' ? '29b' : '29c'
      const title = ending === 'deadline'
        ? '締切後の差戻しは再提出できないと確認文で伝え、回答者は提出を断られるが下書き保存はできる'
        : '公開終了後の差戻しは再提出できないと確認文で伝え、回答者は提出を断られるが下書き保存はできる'
      test(`${no} ${kind}: ${title}`, async ({ browser }) => {
        const name = unique(ending === 'deadline' ? '締切差戻しフォーム' : '終了差戻しフォーム')
        const id = await seedTemplate(kind, name, textAndFile, { requiresApproval: true, deadline: FUTURE.iso })
        const admin = await openAs(browser, owner)
        const answerer = await openAs(browser, member)
        try {
          const page = answerer.page
          const manage = admin.page
          await openForms(page, kind)
          await submitTextAndFile(page, kind, id, '差戻される回答', 'returned.png')
          await expect(statusOf(row(page, name))).toHaveText('提出済')

          await openSubmissions(manage, kind, id, name)
          const target = row(manage, `ユーザー #${member.id}`)
          if (ending === 'deadline') {
            await setDeadline(kind, id, { deadline: PAST.iso })
            await manage.reload()
          } else {
            // 管理者が詳細を開いたままの間に公開終了した場合に、何が出るかを先に観測する（確定しない）
            const stale = await viewDetail(manage, target)
            await must(owner, 'POST', `${apiBase(kind)}/form-templates/${id}/close`)
            await stale.getByRole('button', { name: '差戻し', exact: true }).click()
            console.log(`[forms] ${kind} 29c 開いたままの詳細の確認文: ${await confirmText(manage).innerText()}`)
            await confirmReject(manage)
            await manage.reload()
          }
          const detail = await viewDetail(manage, target)
          await detail.getByRole('button', { name: '差戻し', exact: true }).click()
          await expect(confirmText(manage)).toHaveText(RETURN_CONFIRM_CLOSED)
          await shot5(manage, `${kind}-${no}-confirm`)
          await confirmAccept(manage)
          await expect(toast(manage, '提出を差し戻しました')).toBeVisible()
          await expect(statusOf(detail)).toHaveText('差戻し')

          await page.reload()
          await expect(statusOf(row(page, name))).toHaveText('差戻し')
          const rowButtons = await row(page, name).getByRole('button').evaluateAll((nodes) => nodes.map((n) => n.getAttribute('aria-label')))
          console.log(`[forms] ${kind} ${no} 差戻しの行のボタン: ${rowButtons.join(', ')} / カード ${await card(page, id).count()}`)
          expect(rowButtons).toEqual(['開く', '提出'])
          // 公開終了したフォームはカードが出ないが、差戻しの行からは開ける
          await expect(card(page, id)).toHaveCount(ending === 'deadline' ? 1 : 0)
          await row(page, name).getByTestId('submission-open').click()
          const edit = answerDialog(page, '回答を編集')
          await expect(field(edit, 1).locator('input')).toHaveValue('差戻される回答')
          await expect(field(edit, 2)).toContainText('returned.png')
          await opened(edit)
          await field(edit, 1).locator('input').fill('直して再提出する値')
          const calls: string[] = []
          page.on('response', (r) => {
            if (['POST', 'PUT'].includes(r.request().method()) && r.url().includes('/form-submissions')) {
              calls.push(`${r.request().method()} ${new URL(r.url()).pathname.replace(apiBase(kind), '')} ${r.status()}`)
            }
          })
          const refused = respond(page, 'POST', new RegExp(`^${apiBase(kind)}/form-submissions/\\d+/submit$`))
          await submitButton(edit).click()
          const response = await refused
          const errorBody = await response.text()
          await expect(page.locator('.p-toast-message').first()).toBeVisible()
          await expect(draftButton(edit)).toBeEnabled()
          const toasts = await page.locator('.p-toast-message').allInnerTexts()
          const notices = await notice(edit).allInnerTexts()
          console.log(`[forms] ${kind} ${no} 再提出: ${calls.join(' | ')} / ${errorBody} / 通知 ${toasts.join(' // ').replace(/\n/g, ' ')} / 本文の案内 ${notices.join(' ')} / 提出ボタン ${await submitButton(edit).isEnabled()} / 下書き保存 ${await draftButton(edit).isEnabled()}`)
          await shot5(page, `${kind}-${no}-refused`)
          expect(response.status()).toBe(409)
          await expect(toast(page, '回答を提出しました')).toHaveCount(0)
          expect(errorBody).toContain(ending === 'deadline' ? 'FORM_012' : 'FORM_006')
          await expect(notice(edit)).toHaveText(ending === 'deadline' ? CLOSED_SUBMIT : UNPUBLISHED_SUBMIT)
          await expect(submitButton(edit)).toBeDisabled()
          await expect(toast(page, DRAFT_KEPT)).toHaveCount(0)
          await expect(toast(page, 'テンプレートが公開されていないため提出できません')).toHaveCount(0)
          expect(calls.map((c) => c.replace(/\/\d+/, '/{id}'))).toEqual([
            'PUT /form-submissions/{id} 200', 'POST /form-submissions/{id}/submit 409',
          ])
          await expect(field(edit, 1).locator('input'), '入力が残る').toHaveValue('直して再提出する値')

          // 下書き保存は通り、開き直すと直した値が残る
          await field(edit, 1).locator('input').fill('断られた後に直した値')
          const saved = respond(page, 'PUT', new RegExp(`^${apiBase(kind)}/form-submissions/\\d+$`))
          await draftButton(edit).click()
          const savedStatus = (await saved).status()
          console.log(`[forms] ${kind} ${no} 下書き保存: ${savedStatus}`)
          expect(savedStatus).toBe(200)
          await expect(toast(page, '下書きを保存しました')).toBeVisible()
          await expect(edit).toHaveCount(0)
          await page.reload()
          await expect(statusOf(row(page, name))).toHaveText('差戻し')
          await row(page, name).getByTestId('submission-open').click()
          const again = answerDialog(page, '回答を編集')
          await expect(field(again, 1).locator('input')).toHaveValue('断られた後に直した値')
          await expect(field(again, 2)).toContainText('returned.png')
          await opened(again)
          await again.getByTestId('form-submission-close').click()
          await expect(again).toHaveCount(0)
        } finally {
          await admin.context.close()
          await answerer.context.close()
        }
      })
    }

    test(`29d ${kind}: 締切後の差戻しの確認文と提出を断る案内は、en/zh/ko/es の 390px で収まり日本語が混じらない`, async ({ browser }) => {
      const viewAdmin = await createActor(`fsretadmin${kind}`)
      const viewMember = await createActor(`fsretmember${kind}`)
      const scope = kind === 'teams'
        ? await createTeam(viewAdmin, `return forms ${Date.now()}`, 'MEMBERS_AND_ABOVE', LEDGER)
        : await createOrg(viewAdmin, `return forms ${Date.now()}`, 'PRIVATE', LEDGER)
      await joinAsMember(kind, viewAdmin, scope.slug, viewMember)
      extraScopes.push({ kind, scope, admin: viewAdmin, actors: [viewMember] })
      const base = apiBase(kind, scope)
      let previous: 'ja' | (typeof TRANSLATED_LANGS)[number] = 'ja'
      for (const lang of ['en', 'zh', 'ko', 'es'] as const) {
        const created = await must(viewAdmin, 'POST', `${base}/form-templates`, {
          name: `Returned form ${lang}`, requiresApproval: true, deadline: FUTURE.iso,
          fields: [{ fieldKey: 'field_1', fieldLabel: 'Name', fieldType: 'TEXT', isRequired: true, sortOrder: 0 }],
        })
        const id = created.data.id as number
        await must(viewAdmin, 'POST', `${base}/form-templates/${id}/publish`)
        await must(viewMember, 'POST', `${base}/form-submissions`, {
          templateId: id, submitImmediately: true, values: [{ fieldKey: 'field_1', fieldType: 'TEXT', textValue: 'Muster' }],
        })
        await setDeadline(kind, id, { deadline: PAST.iso }, scope, viewAdmin)

        const words = messages(lang, 'forms')
        const admin = await localized(browser, viewAdmin, previous, lang)
        const answerer = await localized(browser, viewMember, previous, lang)
        previous = lang
        try {
          const manage = admin.page
          await gotoAndHydrate(manage, `${pageBase(kind, scope)}/submissions/${id}`)
          await manage.getByTestId('submission-view').click()
          const detail = manage.getByRole('dialog')
          await expect(detail.getByTestId('submission-submitter')).toBeVisible()
          await detail.getByRole('button', { name: words.submission!.return!, exact: true }).click()
          await expect(confirmText(manage)).toHaveText(words.submission!.return_confirm_closed!)
          await expect(manage.locator('.p-confirmdialog')).not.toHaveClass(/p-dialog-enter/)
          await fits(manage, `${kind}-29d-${lang}-confirm`)
          await noJapanese(lang, manage.getByRole('alertdialog'), `${lang} 確認`)
          const returned = respond(manage, 'POST', /\/return$/)
          await confirmAccept(manage)
          expect((await returned).status()).toBe(200)

          const page = answerer.page
          await gotoAndHydrate(page, pageBase(kind, scope))
          await row(page, `Returned form ${lang}`).getByTestId('submission-open').click()
          const dialog = page.getByRole('dialog')
          await expect(field(dialog, 1).locator('input')).toHaveValue('Muster')
          await opened(dialog)
          await submitRefused(page, kind, dialog, /\/form-submissions\/\d+\/submit$/)
          await expect(notice(dialog)).toHaveText(words.answer!.deadline_closed_submit!)
          await expect(submitButton(dialog)).toBeDisabled()
          await expect(draftButton(dialog)).toBeEnabled()
          await expect(page.locator('.p-toast-message'), '重なったトーストが消えてから写す').toHaveCount(0, { timeout: 30_000 })
          await fits(page, `${kind}-29d-${lang}-notice`)
          await noJapanese(lang, dialog, `${lang} 回答`)
        } finally {
          await admin.context.close()
          await answerer.context.close()
        }
      }
    })

    test(`29e ${kind}: 公開終了で断る案内は、差戻しの再提出と開いたままの新しい回答の両方で、ja/de の 390px に収まる`, async ({ browser }) => {
      const viewAdmin = await createActor(`fsclsadmin${kind}`)
      const viewMember = await createActor(`fsclsmember${kind}`)
      const scope = kind === 'teams'
        ? await createTeam(viewAdmin, `closed forms ${Date.now()}`, 'MEMBERS_AND_ABOVE', LEDGER)
        : await createOrg(viewAdmin, `closed forms ${Date.now()}`, 'PRIVATE', LEDGER)
      await joinAsMember(kind, viewAdmin, scope.slug, viewMember)
      extraScopes.push({ kind, scope, admin: viewAdmin, actors: [viewMember] })
      const base = apiBase(kind, scope)
      const publish = async (name: string) => {
        const created = await must(viewAdmin, 'POST', `${base}/form-templates`, {
          name, requiresApproval: true,
          fields: [{ fieldKey: 'field_1', fieldLabel: 'Name', fieldType: 'TEXT', isRequired: true, sortOrder: 0 }],
        })
        const id = created.data.id as number
        await must(viewAdmin, 'POST', `${base}/form-templates/${id}/publish`)
        return id
      }
      let previous: 'ja' | (typeof TRANSLATED_LANGS)[number] = 'ja'
      for (const lang of ['ja', 'de'] as const) {
        const returnedId = await publish(`Returned form ${lang}`)
        const submitted = await must(viewMember, 'POST', `${base}/form-submissions`, {
          templateId: returnedId, submitImmediately: true, values: [{ fieldKey: 'field_1', fieldType: 'TEXT', textValue: 'Muster' }],
        })
        await must(viewAdmin, 'POST', `${base}/form-templates/${returnedId}/submissions/${submitted.data.id}/return`)
        await must(viewAdmin, 'POST', `${base}/form-templates/${returnedId}/close`)
        const freshId = await publish(`Fresh form ${lang}`)

        const words = messages(lang, 'forms')
        const answerer = await localized(browser, viewMember, previous, lang)
        previous = lang
        try {
          const page = answerer.page
          await gotoAndHydrate(page, pageBase(kind, scope))
          await row(page, `Returned form ${lang}`).getByTestId('submission-open').click()
          const dialog = page.getByRole('dialog')
          await expect(field(dialog, 1).locator('input')).toHaveValue('Muster')
          await opened(dialog)
          await submitRefused(page, kind, dialog, /\/form-submissions\/\d+\/submit$/, 'FORM_006')
          await expect(notice(dialog)).toHaveText(words.answer!.publication_closed_submit!)
          await expect(submitButton(dialog)).toBeDisabled()
          await expect(draftButton(dialog)).toBeEnabled()
          await expect(page.locator('.p-toast-message'), '重なったトーストが消えてから写す').toHaveCount(0, { timeout: 30_000 })
          await fits(page, `${kind}-29e-${lang}-notice`)
          if (lang !== 'ja') await noJapanese(lang, dialog, `${lang} 差戻し`)

          // 新しい回答を開いている間に公開終了する: 下書きが無いので、保存も提出も止まる
          await gotoAndHydrate(page, pageBase(kind, scope))
          await card(page, freshId).click()
          await expect(field(dialog, 1)).toBeVisible()
          await opened(dialog)
          await field(dialog, 1).locator('input').fill('Muster')
          await must(viewAdmin, 'POST', `${base}/form-templates/${freshId}/close`)
          await submitRefused(page, kind, dialog, /\/form-submissions$/, 'FORM_006')
          await expect(notice(dialog)).toHaveText(words.answer!.publication_closed!)
          await expect(submitButton(dialog)).toBeDisabled()
          await expect(draftButton(dialog)).toBeDisabled()
          await expect(field(dialog, 1).locator('input')).toHaveValue('Muster')
          await expect(page.locator('.p-toast-message'), '重なったトーストが消えてから写す').toHaveCount(0, { timeout: 30_000 })
          await fits(page, `${kind}-29e-${lang}-notice-new`)
          if (lang !== 'ja') await noJapanese(lang, dialog, `${lang} 新規`)
        } finally {
          await answerer.context.close()
        }
      }
    })
  })
}
