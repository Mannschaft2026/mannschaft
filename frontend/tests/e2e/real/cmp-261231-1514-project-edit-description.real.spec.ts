/**
 * プロジェクトの編集で説明が消えない — 実機 E2E（CMP-261231-1514）
 *
 * 更新 API は title/description/emoji/color/dueDate を全て置き換えるので、編集欄に今の値が入っていないと空で上書きされる。
 * 編集は画面から行い、再読込後の編集欄と DB の両方を見る。API・SQL は前提データの作成・DB の照合・
 * 権限の無い人の直接の更新・後始末だけに使う。page.route は通信の失敗を起こすことだけに使い、応答は作らない。
 *
 * 実行（使い捨ての DB を使うこと）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   N1P1_MYSQL_CONTAINER=<MySQL コンテナ> N1P1_VALKEY_CONTAINER=<Valkey コンテナ> \
 *   SHOT_DIR=<リポジトリ外の保存先> npx playwright test --config=playwright-cmp261231-1514.config.ts
 */
import path from 'node:path'
import { expect, test, type Browser, type BrowserContext, type Locator, type Page } from '@playwright/test'
import { API, FE, RUN, apiAs, gotoAndHydrate, must, openAs, sql, type Actor } from './helpers/n1p1-world'
import { day, teardownWorld } from './helpers/cmp261227-0056-world'
import { PERSONAL_PROJECTS, buildPolicyWorld, purgeRows, type PolicyWorld } from './helpers/cmp261230-1248-world'

type ScopeType = 'TEAM' | 'ORGANIZATION' | 'PERSONAL'
const SCOPES: [string, ScopeType][] = [['チーム', 'TEAM'], ['組織', 'ORGANIZATION'], ['個人', 'PERSONAL']]
const VIEWPORTS = { pc: { width: 1280, height: 900 }, phone: { width: 390, height: 844 } }
type Device = keyof typeof VIEWPORTS
const DEVICES = Object.keys(VIEWPORTS) as Device[]

const DESCRIPTION = '1行目 <b>太字</b> & "二重" \'一重\'\n2行目 \\ 100% 🏃\n\n  4行目'
const EMOJI = '🏆'
/** 色見本の先頭（#3B82F6）とは違う色。 */
const COLOR = '#EF4444'
const DUE_DATE = day(30)

let world: PolicyWorld
/** ログインは1人1回にする（ログインの回数制限に当てない）。 */
const contexts = new Map<string, BrowserContext>()
let opened: Page[] = []
/** この試験で作ったプロジェクト。 */
let created: number[] = []
/** 5xx・未捕捉の例外・検証用以外の接続先。 */
let problems: string[] = []

interface Place {
  /** プロジェクトの持ち主側。チーム・組織は管理者、個人は持ち主。 */
  owner: Actor
  api: string
  page: string
}
function placeOf(type: ScopeType): Place {
  if (type === 'PERSONAL') return { owner: world.member, api: PERSONAL_PROJECTS, page: '/my/projects' }
  const scope = type === 'TEAM' ? world.team : world.org
  return { owner: world.admin, api: `${scope.api}/projects`, page: `${scope.page}/projects` }
}

// ── 前提データと DB の照合 ─────────────────────────────────────────────

interface Seed {
  id: number
  title: string
}
let serial = 0
/** 全項目を埋めたプロジェクト。公開範囲は既定（MEMBERS_ONLY）と違う値にする。PRIVATE は個人だけに許される。 */
async function seed(type: ScopeType): Promise<Seed> {
  const { owner, api } = placeOf(type)
  const title = `1514企画 ${RUN}-${++serial}`
  const { data } = await must(owner, 'POST', api, {
    title, description: DESCRIPTION, emoji: EMOJI, color: COLOR, dueDate: DUE_DATE,
    visibility: type === 'PERSONAL' ? 'PRIVATE' : 'PUBLIC',
  })
  created.push(data.id)
  return { id: data.id, title }
}

/** 題名だけで作ったプロジェクト。ほかの項目は未設定（NULL）になる。 */
async function seedTitleOnly(type: ScopeType): Promise<Seed> {
  const { owner, api } = placeOf(type)
  const title = `1514名前だけ ${RUN}-${++serial}`
  const { data } = await must(owner, 'POST', api, { title })
  created.push(data.id)
  return { id: data.id, title }
}

interface ProjectRow {
  title: string
  description: string | null
  emoji: string | null
  color: string | null
  due_date: string | null
  visibility: string
  status: string
  completed_at: string | null
  created_by: number
  scope_type: string
  scope_id: number
}
const COLUMNS = ['title', 'description', 'emoji', 'color', 'due_date', 'visibility', 'status', 'completed_at', 'created_by', 'scope_type', 'scope_id']
/** 改行や記号を崩さずに読むため、16進で受け取る。 */
function row(id: number): ProjectRow {
  const hex = sql(`SELECT HEX(CAST(JSON_OBJECT(${COLUMNS.map(column => `'${column}', ${column}`).join(', ')}) AS CHAR)) FROM projects WHERE id=${id};`)
  return JSON.parse(Buffer.from(hex, 'hex').toString('utf8')) as ProjectRow
}
/** 全列。「DB が変わっていない」ことの照合に使う。 */
const snapshot = (id: number): string => sql(`SELECT * FROM projects WHERE id=${id};`)

// ── 画面の補助 ───────────────────────────────────────────────────────

async function openPage(browser: Browser, actor: Actor, device: Device): Promise<Page> {
  let context = contexts.get(actor.email)
  if (!context) {
    const session = await openAs(browser, actor)
    context = session.context
    // ログイン状態の復元は次の遷移で行われる。以後のタブは同じ保存領域を使う
    await session.page.goto(`${FE}/robots.txt`)
    await session.page.close()
    contexts.set(actor.email, context)
  }
  const page = await context.newPage()
  opened.push(page)
  page.on('pageerror', error => problems.push(`pageerror ${page.url()} ${error.message}`))
  page.on('response', (response) => {
    if (response.status() >= 500) problems.push(`${response.status()} ${response.request().method()} ${response.url()}`)
  })
  page.on('request', (request) => {
    const url = new URL(request.url())
    if (url.pathname.startsWith('/api/v1/') && ![new URL(API).origin, new URL(FE).origin].includes(url.origin)) problems.push(`想定外の接続先 ${request.url()}`)
  })
  await page.setViewportSize(VIEWPORTS[device])
  return page
}
/** 操作し、その操作で画面が送った要求の応答を確かめる。 */
async function during(page: Page, method: string, pathname: string, status: number, action: () => Promise<unknown>): Promise<void> {
  const [response] = await Promise.all([
    page.waitForResponse(r => r.request().method() === method && new URL(r.url()).pathname === pathname, { timeout: 60_000 }),
    action(),
  ])
  expect(response.status(), `${method} ${response.url()}`).toBe(status)
}
async function shot(page: Page, name: string): Promise<void> {
  if (process.env.SHOT_DIR) await page.screenshot({ path: path.join(process.env.SHOT_DIR, `1514-${name}.png`) })
}
/** アイコンの字形が名前に混ざるため、見えている文字で引く。 */
const buttonByText = (root: Page | Locator, text: string): Locator =>
  root.getByRole('button').filter({ hasText: new RegExp(`^\\s*${text}\\s*$`) })
const heading = (page: Page, title: string) => page.getByRole('heading', { name: title, exact: true })

/** 編集欄。 */
function editor(page: Page) {
  const dialog = page.getByRole('dialog')
  return {
    dialog,
    title: dialog.getByRole('textbox').first(),
    description: dialog.locator('textarea'),
    dueDate: dialog.locator('input[type="date"]'),
    emoji: dialog.getByTestId(`project-emoji-option-${EMOJI}`),
    color: dialog.getByTestId(`project-color-option-${COLOR}`),
    update: buttonByText(dialog, '更新'),
    cancel: buttonByText(dialog, 'キャンセル'),
  }
}
type Editor = ReturnType<typeof editor>

/** 詳細を読み直し、画面の「編集」から編集欄を開く。 */
async function openEditor(page: Page, place: Place, project: Seed): Promise<Editor> {
  await during(page, 'GET', `${place.api}/${project.id}`, 200, () => gotoAndHydrate(page, `${place.page}/${project.id}`))
  return pressEdit(page)
}
async function pressEdit(page: Page): Promise<Editor> {
  await buttonByText(page.getByRole('main'), '編集').click()
  const edit = editor(page)
  await expect(edit.dialog).toBeVisible()
  return edit
}
async function expectEditor(edit: Editor, title: string, description: string): Promise<void> {
  await expect(edit.title).toHaveValue(title)
  await expect(edit.description).toHaveValue(description)
  await expect(edit.emoji).toHaveAttribute('aria-checked', 'true')
  await expect(edit.color).toHaveAttribute('aria-checked', 'true')
  await expect(edit.dueDate).toHaveValue(DUE_DATE)
}
async function save(page: Page, place: Place, project: Seed, edit: Editor): Promise<void> {
  await during(page, 'PUT', `${place.api}/${project.id}`, 200, () => edit.update.click())
  await expect(edit.dialog, '保存できたら閉じる').toHaveCount(0)
}

/** 題名だけ直して保存し、ほかの項目が再読込後の編集欄と DB で元のままであることを見る。 */
async function renameOnly(page: Page, place: Place, project: Seed, shotName: string): Promise<void> {
  const before = row(project.id)
  const renamed = `${project.title} 改`
  let edit = await openEditor(page, place, project)
  await expectEditor(edit, project.title, DESCRIPTION)
  await shot(page, `${shotName}-open`)
  await edit.title.fill(renamed)
  await save(page, place, project, edit)
  edit = await openEditor(page, place, project)
  // 編集欄を開いている間は背後が読み上げから外れることがあるので、隠れていても数える
  await expect(page.getByRole('heading', { name: renamed, exact: true, includeHidden: true }), '題名は変わる').toHaveCount(1)
  await expectEditor(edit, renamed, DESCRIPTION)
  await shot(page, `${shotName}-reopened`)
  expect(row(project.id), '題名のほかは元のまま').toEqual({ ...before, title: renamed })
}

test.beforeAll(async () => {
  test.setTimeout(300_000)
  world = await buildPolicyWorld()
})
test.beforeEach(() => {
  opened = []
  created = []
  problems = []
})
test.afterEach(async () => {
  for (const page of opened) await page.close({ runBeforeUnload: false })
  // 進行中のプロジェクトは1つの所に20件までなので、試験ごとに消す
  if (created.length > 0) sql(`UPDATE projects SET deleted_at=NOW() WHERE id IN (${created.join(',')});`)
  expect(problems, '想定外の 5xx・例外・接続先').toEqual([])
})
test.afterAll(async () => {
  test.setTimeout(300_000)
  for (const context of contexts.values()) await context.close()
  contexts.clear()
  // 片方が失敗しても残りを片付けるよう、両方を終えてから判定する
  const failures = await teardownWorld()
  const remaining = world ? purgeRows(world) : 0
  expect({ failures, remaining }, '後始末').toEqual({ failures: [], remaining: 0 })
})

// ── 1. 編集できる人の画面操作 ─────────────────────────────────────────

for (const device of DEVICES) {
  for (const [label, type] of SCOPES) {
    test(`D-1 ${label} ${device}: 編集欄に今の説明が入り、題名だけ直して保存してもほかの項目は消えない`, async ({ browser }) => {
      const place = placeOf(type)
      const project = await seed(type)
      expect(row(project.id), '前提: 全項目が埋まっている').toMatchObject({
        description: DESCRIPTION, emoji: EMOJI, color: COLOR, due_date: DUE_DATE,
        visibility: type === 'PERSONAL' ? 'PRIVATE' : 'PUBLIC', status: 'ACTIVE',
      })
      const page = await openPage(browser, place.owner, device)
      await renameOnly(page, place, project, `d1-${type}-${device}`)
    })

    test(`D-2 ${label} ${device}: 完了済みのプロジェクトを編集しても、完了のまま変わらない`, async ({ browser }) => {
      const place = placeOf(type)
      const project = await seed(type)
      await must(place.owner, 'PATCH', `${place.api}/${project.id}/complete`)
      expect(row(project.id).status).toBe('COMPLETED')
      const page = await openPage(browser, place.owner, device)
      await renameOnly(page, place, project, `d2-${type}-${device}`)
      await editor(page).cancel.click()
      await expect(buttonByText(page.getByRole('main'), '再開'), '完了のまま').toBeVisible()
    })

    test(`D-3 ${label} ${device}: 説明を書き換えて保存でき、空にして保存すると空になる`, async ({ browser }) => {
      const place = placeOf(type)
      const project = await seed(type)
      const before = row(project.id)
      const rewritten = '書き直し <i>&"\n2行目'
      const page = await openPage(browser, place.owner, device)
      for (const description of [rewritten, '']) {
        let edit = await openEditor(page, place, project)
        await edit.description.fill(description)
        await save(page, place, project, edit)
        edit = await openEditor(page, place, project)
        await expectEditor(edit, project.title, description)
        expect(row(project.id)).toEqual({ ...before, description })
      }
    })

    test(`D-4 ${label} ${device}: 書きかけをやめて開き直すと保存済みの値に戻り、そのまま保存しても消えない`, async ({ browser }) => {
      const place = placeOf(type)
      const project = await seed(type)
      const before = row(project.id)
      const page = await openPage(browser, place.owner, device)
      let edit = await openEditor(page, place, project)
      for (const close of [() => edit.cancel.click(), () => page.keyboard.press('Escape')]) {
        await edit.title.fill('書きかけ')
        await edit.description.fill('')
        await edit.dueDate.fill('')
        await edit.dialog.getByTestId('project-emoji-option-none').click()
        await edit.dialog.getByTestId('project-color-option-#10B981').click()
        await close()
        await expect(edit.dialog).toHaveCount(0)
        edit = await pressEdit(page)
        await expectEditor(edit, project.title, DESCRIPTION)
      }
      await shot(page, `d4-${type}-${device}`)
      expect(row(project.id), 'やめただけでは保存されない').toEqual(before)
      await save(page, place, project, edit)
      expect(row(project.id)).toEqual(before)
    })

    test(`D-5 ${label} ${device}: 更新の通信に失敗したら伝え、入力を残す。もう一度押せば保存できる`, async ({ browser }) => {
      const place = placeOf(type)
      const project = await seed(type)
      const before = row(project.id)
      const renamed = `${project.title} 改`
      const page = await openPage(browser, place.owner, device)
      const edit = await openEditor(page, place, project)
      await edit.title.fill(renamed)
      await edit.description.fill('失敗しても残る\n2行目')
      const isTarget = (url: URL) => url.pathname === `${place.api}/${project.id}`
      await page.route(isTarget, route => (route.request().method() === 'PUT' ? route.abort('connectionfailed') : route.continue()))
      await edit.update.click()
      await expect(page.locator('.p-toast-message-error').first(), '失敗を伝える').toBeVisible()
      await expectEditor(edit, renamed, '失敗しても残る\n2行目')
      await shot(page, `d5-${type}-${device}`)
      expect(row(project.id)).toEqual(before)
      await page.unroute(isTarget)
      await save(page, place, project, edit)
      expect(row(project.id)).toEqual({ ...before, title: renamed, description: '失敗しても残る\n2行目' })
    })

    test(`D-6 ${label} ${device}: 題名だけのプロジェクトの題名を直しても、ほかの項目は未設定のまま残る`, async ({ browser }) => {
      const place = placeOf(type)
      const project = await seedTitleOnly(type)
      const before = row(project.id)
      const unset = { description: null, emoji: null, color: null, due_date: null }
      expect(before, '前提: 題名のほかは未設定').toMatchObject(unset)
      const renamed = `${project.title} 改`
      const page = await openPage(browser, place.owner, device)
      let edit = await openEditor(page, place, project)
      await expect(edit.title).toHaveValue(project.title)
      await expect(edit.description).toHaveValue('')
      await expect(edit.dueDate).toHaveValue('')
      await edit.title.fill(renamed)
      await save(page, place, project, edit)
      expect(row(project.id), '題名のほかは未設定のまま').toEqual({ ...before, ...unset, title: renamed })
      edit = await openEditor(page, place, project)
      await expect(edit.title).toHaveValue(renamed)
      await expect(edit.description).toHaveValue('')
      await shot(page, `d6-${type}-${device}`)
    })
  }
}

// ── 2. 権限 ──────────────────────────────────────────────────────────

/** 権限の無い人が直接送る更新。 */
const ATTACK = { title: `乗っ取り ${RUN}`, description: '', emoji: '', color: '#000000', dueDate: '', visibility: 'MEMBERS_ONLY', status: 'COMPLETED' }
async function expectRejected(actor: Actor | null, api: string, project: Seed, status: number): Promise<void> {
  const before = snapshot(project.id)
  expect((await apiAs(actor, 'PUT', `${api}/${project.id}`, ATTACK)).status, `${actor?.label ?? '未ログイン'} PUT ${api}`).toBe(status)
  expect(snapshot(project.id), 'DB は変わらない').toBe(before)
}
/** 題名も説明も出ていないこと。 */
async function expectHidden(page: Page, project: Seed): Promise<void> {
  await expect(page.locator('.p-toast-message').or(page.getByTestId('scope-not-found')).first(), '開けないことを伝える').toBeVisible()
  await page.waitForLoadState('networkidle')
  const text = await page.locator('body').innerText()
  for (const secret of [project.title, '1行目', '2行目']) expect(text).not.toContain(secret)
  await expect(buttonByText(page, '編集')).toHaveCount(0)
}

for (const device of DEVICES) {
  for (const [label, type] of [['チーム', 'TEAM'], ['組織', 'ORGANIZATION']] as [string, 'TEAM' | 'ORGANIZATION'][]) {
    test(`R-1 ${label} ${device} 副管理者: 題名だけ直して保存してもほかの項目は消えない`, async ({ browser }) => {
      const project = await seed(type)
      const page = await openPage(browser, world.deputy, device)
      await renameOnly(page, placeOf(type), project, `r1-${type}-${device}`)
    })

    test(`R-2 ${label} ${device} 一般メンバー: 詳細は見られるが編集ボタンは無く、直接の更新も拒まれる`, async ({ browser }) => {
      const place = placeOf(type)
      const project = await seed(type)
      const page = await openPage(browser, world.member, device)
      await during(page, 'GET', `${place.api}/${project.id}`, 200, () => gotoAndHydrate(page, `${place.page}/${project.id}`))
      await expect(heading(page, project.title)).toBeVisible()
      await page.waitForLoadState('networkidle')
      await expect(buttonByText(page.getByRole('main'), '編集')).toHaveCount(0)
      await shot(page, `r2-${type}-${device}`)
      await expectRejected(world.member, place.api, project, 403)
    })

    test(`R-3 ${label} ${device} 他の${label}の管理者: URL を直接開いても見られず、どの入口からの更新も拒まれる`, async ({ browser }) => {
      const place = placeOf(type)
      const project = await seed(type)
      const page = await openPage(browser, world.outsider, device)
      await gotoAndHydrate(page, `${place.page}/${project.id}`)
      await expectHidden(page, project)
      await shot(page, `r3-${type}-${device}`)
      const own = type === 'TEAM' ? world.otherTeam : world.otherOrg
      await expectRejected(world.outsider, place.api, project, 403)
      await expectRejected(world.outsider, `${own.api}/projects`, project, 404)
      await expectRejected(world.outsider, PERSONAL_PROJECTS, project, 404)
      await expectRejected(null, place.api, project, 401)
    })
  }

  test(`R-4 個人 ${device} 他人: URL を直接開いても見られず、更新も拒まれる`, async ({ browser }) => {
    const project = await seed('PERSONAL')
    const page = await openPage(browser, world.admin, device)
    await gotoAndHydrate(page, `/my/projects/${project.id}`)
    await expectHidden(page, project)
    await shot(page, `r4-${device}`)
    await expectRejected(world.admin, PERSONAL_PROJECTS, project, 404)
    await expectRejected(world.admin, `${world.team.api}/projects`, project, 404)
    await expectRejected(null, PERSONAL_PROJECTS, project, 401)
  })
}
