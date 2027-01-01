/**
 * ナレッジベース画面（チーム・組織の /kb）— 実機 E2E（CMP-260905-2214 の i18n、CMP-261227-1423 の契約と認可）
 *
 * API モックなし。実 BE・実 FE・実ブラウザで次を確かめる。
 *   - チームと組織の ADMIN が、作成・公開・検索・絞り込み・ブックマーク・ピン留め・編集・移動・履歴の復元・
 *     アーカイブ・再公開・削除をすべて画面から行い、6言語それぞれで文言と通知が訳で出る。ja 以外に日本語が残らず、
 *     どの言語でも未解決のキーが出ない
 *   - ロール横断: 一般メンバーには公開中かつ全メンバー向けのページだけが見え、管理の操作が出ず、API でも書き込めない。
 *     部外者・SYSTEM_ADMIN・未ログインは、URL を直打ちしてもページの情報を得られない
 *   - チームのメニューの入口が、機能設定に従って出て、一般メンバーがそこからたどり着ける。サポーターには出ない
 *   - スマホ幅で長い題名が横にはみ出さず、ダッシュボードのお気に入りからページと編集画面を開ける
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
/** ADMIN のチームのサポーター（一般メンバーではない）。 */
const SUPPORTER = 'e2e-supporter@test.mannschaft.local'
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

type Kind = 'teams' | 'organizations'
type Scope = { slug: string; role: string }
type KbPage = { id: number; title: string; slug: string; status: string; parentId: number | null; body: string | null; version: number }

/** ログイン中の利用者が ADMIN を務めるチーム・組織の slug。 */
async function adminSlug(page: Page, kind: Kind): Promise<string> {
  const res = await page.request.get(`${BE}/api/v1/me/${kind}`)
  expect(res.ok()).toBe(true)
  const scope = ((await res.json()) as { data: Scope[] }).data.find((s) => s.role === 'ADMIN')
  expect(scope, `ADMIN を務める ${kind}`).toBeDefined()
  return scope!.slug
}
const kbUrl = (kind: Kind, slug: string) => `${BE}/api/v1/${kind}/${slug}/knowledge-base`

/** 前提データの作成（ロール横断のテスト用。画面からの作成は操作のテストで確かめる）。 */
async function createPage(page: Page, base: string, title: string, accessLevel: string, publish: boolean): Promise<number> {
  const res = await page.request.post(`${base}/pages`, { data: { title, body: `<p>${title}</p>`, accessLevel } })
  expect(res.status(), '作成').toBe(201)
  const { id } = ((await res.json()) as { data: KbPage }).data
  if (publish) expect((await page.request.patch(`${base}/pages/${id}/publish`)).status(), '公開').toBe(200)
  return id
}
async function listPages(page: Page, base: string): Promise<KbPage[]> {
  const res = await page.request.get(`${base}/pages`)
  expect(res.ok()).toBe(true)
  return ((await res.json()) as { data: KbPage[] }).data
}
/** MEMBER を招待で一般メンバーにする（seed の組織には一般メンバーが居ない）。既に在籍していれば何もせず false。 */
async function joinAsMember(admin: Page, member: Page, kind: Kind, slug: string): Promise<boolean> {
  const mine = ((await (await member.request.get(`${BE}/api/v1/me/${kind}`)).json()) as { data: Scope[] }).data.find((s) => s.slug === slug)
  if (mine) {
    expect(mine.role).toBe('MEMBER')
    return false
  }
  const invite = await admin.request.post(`${BE}/api/v1/${kind}/${slug}/invite-tokens`, { data: { roleId: 4, expiresIn: '1d', maxUses: 1 } })
  expect(invite.ok(), '招待').toBe(true)
  const { token } = ((await invite.json()) as { data: { token: string } }).data
  expect((await member.request.post(`${BE}/api/v1/invite/${token}/join`)).ok(), '参加').toBe(true)
  return true
}
/** このテストが作ったページだけを、題名の目印で消す。 */
async function cleanUp(page: Page, base: string, mark: string) {
  for (const { id } of (await listPages(page, base)).filter((p) => p.title.includes(mark))) {
    const status = (await page.request.delete(`${base}/pages/${id}`)).status()
    expect([204, 404]).toContain(status)
  }
}

for (const kind of ['teams', 'organizations'] as const) {
  const label = kind === 'teams' ? 'チーム' : '組織'

  test(`${label}の ADMIN: 6言語でナレッジベースの操作をすべて画面から行える`, async ({ page }, info) => {
    await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
    const slug = await adminSlug(page, kind)
    const base = kbUrl(kind, slug)
    const main = page.getByRole('main').last()
    const mark = `kbui${Date.now()}`
    let current: Lang = 'ja'
    try {
      for (const lang of LANGS) {
        await switchLanguage(page, current, lang)
        current = lang
        const m = messages(lang, 'kb')
        const [common, tree, form, detail] = [m.common!, m.tree!, m.form!, m.detail!]
        const b = button(lang)
        const parent = `${mark} ${lang} parent`
        const name = `${mark} ${lang} page`
        const form$ = page.getByRole('dialog').filter({ has: page.locator('textarea') })
        const heading = (title: string) => page.getByRole('heading', { name: title, exact: true })
        const item = (title: string) => main.getByRole('button').filter({ hasText: title })
        const find = async (title: string) => (await listPages(page, base)).find((p) => p.title === title)
        const create = async (title: string) => {
          await named(page, common.new_page!).click()
          await form$.getByPlaceholder(form.title_placeholder!, { exact: true }).fill(title)
          await named(form$, b.create!).click()
          await toast(page, form.created!)
          await expect(form$).toHaveCount(0)
        }

        // 作成（入力欄の文言もここで見る）と、サーバーが採番した slug
        await open(page, `/${kind}/${slug}/kb`, lang)
        await expect(heading(common.title!)).toBeVisible({ timeout: 60_000 })
        await create(parent)
        await named(page, common.new_page!).click()
        await form$.locator('.p-select').first().click()
        await page.getByRole('option', { name: common.access_custom!, exact: true }).click()
        await expect(form$).toContainText(form.custom_notice!)
        await expectTranslated(page, form$, lang)
        await shot(page, info, `${kind}-${lang}-form`)
        await named(form$, b.cancel!).click()
        await expect(form$).toHaveCount(0)
        await create(name)
        expect((await find(name))!.slug).toMatch(/^[a-z0-9-]+$/)

        // 絞り込み: 下書きだけ・公開中だけ
        await named(page, tree.filter_closed!).click()
        const status = main.locator('.p-select').first()
        await status.click()
        await page.getByRole('option', { name: common.status_draft!, exact: true }).click()
        await expect(item(name)).toBeVisible()
        await expectTranslated(page, main, lang)
        await shot(page, info, `${kind}-${lang}-list`)
        await status.click()
        await page.getByRole('option', { name: tree.status_public!, exact: true }).click()
        await expect(item(name)).toHaveCount(0)
        await named(page, tree.clear_filter!).click()

        // 公開
        await item(name).click()
        await expect(heading(name)).toBeVisible()
        await expect(main).toContainText(detail.no_body!)
        await expect(main).toContainText(common.access_all_members!)
        await named(main, detail.publish!).click()
        await toast(page, detail.published!)
        expect((await find(name))!.status).toBe('PUBLISHED')

        // ブックマーク・ピン留めは、開き直しても設定済みに見える
        await named(main, detail.bookmark!).click()
        await toast(page, detail.favorited!)
        await named(main, detail.pin!).click()
        await toast(page, detail.pinned!)
        await named(main, detail.back_to_list!).click()
        for (const text of [tree.tab_pinned!, tree.tab_favorites!, tree.tab_recent!]) {
          await tab(page, text).click()
          await expect(item(name)).toBeVisible()
          await expectTranslated(page, main, lang)
        }
        await item(name).click()
        await named(main, detail.unbookmark!).click()
        await toast(page, detail.unfavorited!)
        await named(main, detail.unpin!).click()
        await toast(page, detail.unpinned!)

        // 編集: 本文を入れ、親ページを選ぶ
        await named(main, b.edit!).click()
        await expect(form$).toContainText(form.edit_title!)
        await form$.getByPlaceholder(form.body_placeholder!, { exact: true }).fill('OK C++')
        await form$.locator('.p-select').last().click()
        await expect(page.getByRole('option').filter({ hasText: name })).toHaveCount(0)
        await page.getByRole('option').filter({ hasText: parent }).click()
        await expectTranslated(page, form$, lang)
        await named(form$, b.update!).click()
        await toast(page, form.updated!)
        await expect(form$).toHaveCount(0)
        await expect(main).toContainText('OK C++')
        expect((await find(name))!.parentId).toBe((await find(parent))!.id)

        // 編集: 本文を空に戻せる
        await named(main, b.edit!).click()
        await form$.getByPlaceholder(form.body_placeholder!, { exact: true }).fill('')
        await named(form$, b.update!).click()
        await expect(form$).toHaveCount(0)
        await expect(main).toContainText(detail.no_body!)

        // 履歴: 版番号が出て、現行版の行に復元は無い。v2（本文あり）を復元する
        await named(main, detail.history!).click()
        await expect(main).toContainText(detail.history_heading!)
        await expect(main.getByText('v1', { exact: true })).toBeVisible()
        await expect(main.getByText('v2', { exact: true })).toBeVisible()
        await expect(main.getByText('v', { exact: true })).toHaveCount(0)
        await expect(main).toContainText(detail.current_version!)
        await expect(named(main, detail.restore!)).toHaveCount(2)
        await expectTranslated(page, main, lang)
        await shot(page, info, `${kind}-${lang}-detail`)
        await named(main, detail.restore!).first().click()
        await toast(page, detail.restored!)
        await expect(main).toContainText('OK C++')

        // 検索: 題名の語と、記号を含む本文の語
        await named(main, detail.back_to_list!).click()
        const search = main.getByPlaceholder(tree.search_placeholder!, { exact: true })
        for (const word of [mark, 'C++']) {
          await search.fill(word)
          await expect(item(name)).toBeVisible()
          // 下書きの親ページは検索に出ない
          await expect(item(parent)).toHaveCount(0)
        }
        await expectTranslated(page, main, lang)
        await item(name).click()

        // アーカイブと再公開
        await named(main, detail.archive!).click()
        await toast(page, detail.archived!)
        await expect(main).toContainText(common.status_archived!)
        await named(main, detail.publish!).click()
        await expect(named(main, detail.archive!)).toBeVisible()

        // 削除: 確認を取り消すと消えず、親を消すと子も消える
        await named(main, detail.back_to_list!).click()
        await item(parent).click()
        await expect(heading(parent)).toBeVisible()
        await named(main, b.delete!).click()
        const confirm = page.getByRole('alertdialog')
        await expect(confirm).toContainText(detail.delete_confirm_message!)
        await expect(confirm).toContainText(detail.delete_confirm_title!)
        await expectTranslated(page, confirm, lang)
        await shot(page, info, `${kind}-${lang}-delete`)
        await confirm.locator('.p-confirmdialog-reject-button').click()
        await expect(confirm).toHaveCount(0)
        expect(await find(parent)).toBeDefined()
        await named(main, b.delete!).click()
        await confirm.locator('.p-confirmdialog-accept-button').click()
        await toast(page, detail.deleted!)
        await expect(item(parent)).toHaveCount(0)
        expect(await find(name)).toBeUndefined()
      }
    } finally {
      await cleanUp(page, base, mark)
      await switchLanguage(page, current, 'ja')
    }
  })

  test(`${label}: 一般メンバーは公開ページだけを読め、部外者・SYSTEM_ADMIN・未ログインはページの情報を得られない`, async ({ page, browser }, info) => {
    await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
    const slug = await adminSlug(page, kind)
    const base = kbUrl(kind, slug)
    const { common, detail } = messages('ja', 'kb') as Record<string, Record<string, string>>
    const mark = `kbrole${Date.now()}`
    const shown = `${mark} open`
    const hidden = { draft: `${mark} draft`, admin: `${mark} admin`, custom: `${mark} custom` }
    try {
      const id = await createPage(page, base, shown, 'ALL_MEMBERS', true)
      const hiddenIds = [
        await createPage(page, base, hidden.draft, 'ALL_MEMBERS', false),
        await createPage(page, base, hidden.admin, 'ADMIN_ONLY', true),
        await createPage(page, base, hidden.custom, 'CUSTOM', true),
      ]
      for (const pinned of [id, hiddenIds[1]!]) expect((await page.request.post(`${base}/pages/${pinned}/pin`)).ok()).toBe(true)

      for (const email of [MEMBER, OUTSIDER, OPERATOR, null]) {
        const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
        const other = await context.newPage()
        if (email) await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
        const joined = email === MEMBER && (await joinAsMember(page, other, kind, slug))
        const statuses: number[] = []
        other.on('response', (r) => {
          if (r.url().includes('/knowledge-base/') && r.request().method() !== 'OPTIONS') statuses.push(r.status())
        })
        // ボタンの出し分けは権限の取得後に決まるので、応答を待ってから確かめる
        const permissions = email === MEMBER
          ? other.waitForResponse((r) => r.url().endsWith('/me/permissions'), { timeout: 60_000 })
          : null
        await other.goto(`/${kind}/${slug}/kb`, { waitUntil: 'domcontentloaded', timeout: 180_000 })
        if (!email) await other.waitForURL(/\/login/, { timeout: 60_000 })
        else if (email === MEMBER) {
          const row = other.getByRole('button').filter({ hasText: shown })
          await expect(row).toBeVisible({ timeout: 60_000 })
          await permissions
          for (const text of [messages('ja', 'kb').tree!.tab_recent!, messages('ja', 'kb').tree!.tab_pinned!]) {
            await tab(other, text).click()
            await expect(row).toBeVisible()
            for (const title of Object.values(hidden)) await expect(other.getByText(title)).toHaveCount(0)
          }
          await row.click()
          await expect(named(other, detail!.bookmark!)).toBeVisible()
          for (const name of [button('ja').edit!, button('ja').delete!, detail!.archive!, detail!.pin!, detail!.history!]) await expect(named(other, name)).toHaveCount(0)
          await shot(other, info, `${kind}-member`)
          // 見えないページは URL で直接開いても中身が出ない
          await other.goto(`/${kind}/${slug}/kb?page=${hiddenIds[1]}&mode=edit`, { waitUntil: 'domcontentloaded' })
          await expect(named(other, detail!.back_to_list!)).toBeVisible({ timeout: 60_000 })
          await expect(other.getByText(hidden.admin)).toHaveCount(0)
          await expect(other.getByRole('dialog')).toHaveCount(0)
        } else {
          // サポーターを受け付けるスコープでは、「見つかりません」の代わりに申請の入口が出る（全画面で共通）
          await expect(other.getByTestId('scope-not-found').or(other.getByTestId('supporter-entry-card'))).toBeVisible({ timeout: 60_000 })
          await expect(other.getByRole('heading', { name: common!.title!, exact: true })).toHaveCount(0)
        }
        await expect(named(other, common!.new_page!)).toHaveCount(0)

        // 画面の判定によらず、API が拒むことを直接も確かめる
        const denied = email ? [403, 404] : [401]
        const reads = [...hiddenIds.map((h) => `pages/${h}`), ...(email === MEMBER ? [] : ['pages', `pages/${id}`, 'recent', 'pins', 'favorites', `search?keyword=${mark}`])]
        for (const path of reads) expect(denied, `${email} GET ${path}`).toContain((await other.request.get(`${base}/${path}`)).status())
        const target = `${base}/pages/${id}`
        const writes = [
          await other.request.post(`${base}/pages`, { data: { title: `${mark} x` } }),
          await other.request.patch(target, { data: { title: `${mark} y`, version: 1 } }),
          await other.request.patch(`${target}/move`, { data: { newParentId: null } }),
          await other.request.patch(`${target}/archive`),
          await other.request.patch(`${base}/pages/${hiddenIds[0]}/publish`),
          await other.request.delete(target),
        ]
        expect(writes.map((r) => denied.includes(r.status())), `${email} 書き込み ${writes.map((r) => r.status())}`).not.toContain(false)
        if (email !== MEMBER) {
          await expect(other.getByText(mark)).toHaveCount(0)
          expect(statuses.filter((s) => s < 400), String(email)).toEqual([])
        }
        if (joined) {
          // 退会すると、公開ページも読めなくなる
          expect((await other.request.delete(`${BE}/api/v1/${kind}/${slug}/me`)).ok(), '退会').toBe(true)
          expect(denied).toContain((await other.request.get(target)).status())
        }
        await context.close()
      }
      const after = (await listPages(page, base)).filter((p) => p.title.includes(mark))
      expect(after.map((p) => [p.title, p.status]).sort()).toEqual([
        [hidden.admin, 'PUBLISHED'], [hidden.custom, 'PUBLISHED'], [hidden.draft, 'DRAFT'], [shown, 'PUBLISHED'],
      ])
    } finally {
      await cleanUp(page, base, mark)
    }
  })
}

/** ページ全体が横にはみ出さず、指定した要素の矩形が画面の中に収まる。 */
async function expectNoOverflow(page: Page, state: string, ...boxes: Locator[]) {
  await expect
    .poll(() => page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), { message: `${state}: 横のはみ出し(px)` })
    .toBeLessThanOrEqual(0)
  for (const box of boxes) {
    await expect
      .poll(async () => {
        const rect = (await box.boundingBox())!
        return Math.max(-rect.x, rect.x + rect.width - page.viewportSize()!.width)
      }, { message: `${state}: 画面の外へ出た量(px)` })
      .toBeLessThanOrEqual(0)
  }
}

test('チームの ADMIN: 390px 幅で、空白のない長い題名とアイコンが横にはみ出さない', async ({ page }, info) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const slug = await adminSlug(page, 'teams')
  const base = kbUrl('teams', slug)
  const { common, tree, detail } = messages('ja', 'kb') as Record<string, Record<string, string>>
  const main = page.getByRole('main').last()
  const mark = `kbwide${Date.now()}`
  const long = mark.padEnd(100, 'x')
  try {
    const id = await createPage(page, base, long, 'ALL_MEMBERS', true)

    // 詳細と削除の確認
    await open(page, `/teams/${slug}/kb?page=${id}`, 'ja')
    const heading = page.getByRole('heading', { name: long, exact: true })
    await expect(heading).toBeVisible({ timeout: 60_000 })
    await shot(page, info, 'wide-detail')
    await expectNoOverflow(page, '詳細', heading)
    await named(main, button('ja').delete!).click()
    const confirm = page.getByRole('alertdialog')
    await expect(confirm).toContainText(detail!.delete_confirm_message!)
    await expectNoOverflow(page, '削除の確認', confirm)
    await shot(page, info, 'wide-delete')
    await confirm.locator('.p-confirmdialog-reject-button').click()
    await expect(confirm).toHaveCount(0)

    // 木の一覧と検索結果
    await named(main, detail!.back_to_list!).click()
    const item = main.getByRole('button').filter({ hasText: long })
    await expect(item).toBeVisible()
    await expectNoOverflow(page, '一覧')
    await main.getByPlaceholder(tree!.search_placeholder!, { exact: true }).fill(mark)
    await expect(item.getByRole('heading')).toBeVisible()
    await shot(page, info, 'wide-search')
    await expectNoOverflow(page, '検索結果', item.getByRole('heading'))

    // 親ページの候補リスト
    await named(page, common!.new_page!).click()
    const form$ = page.getByRole('dialog').filter({ has: page.locator('textarea') })
    await form$.locator('.p-select').last().click()
    const option = page.getByRole('option').filter({ hasText: long })
    await expect(option).toBeVisible()
    await shot(page, info, 'wide-parent')
    await expectNoOverflow(page, '親ページの候補', page.locator('.p-select-overlay'), option)
    await option.click()
    await expectNoOverflow(page, '親ページを選んだ後', form$)

    // 長いアイコン（上限50字）でも、題名が潰れない
    const title = `${mark} icon`
    const res = await page.request.post(`${base}/pages`, { data: { title, icon: 'i'.repeat(50), accessLevel: 'ALL_MEMBERS' } })
    expect(res.status(), '作成').toBe(201)
    const iconId = ((await res.json()) as { data: KbPage }).data.id
    await open(page, `/teams/${slug}/kb?page=${iconId}`, 'ja')
    const titled = page.getByRole('heading', { name: title, exact: true })
    await expect(titled).toBeVisible({ timeout: 60_000 })
    await expectNoOverflow(page, '長いアイコンの詳細', titled)
    expect((await titled.boundingBox())!.width, '詳細の題名の幅').toBeGreaterThan(150)
    await named(main, detail!.back_to_list!).click()
    const row = main.getByRole('button').filter({ hasText: title })
    const rowTitle = row.getByText(title, { exact: true })
    await expect(row).toBeVisible()
    await expectNoOverflow(page, '長いアイコンの一覧')
    expect((await rowTitle.boundingBox())!.width, '一覧の題名の幅').toBeGreaterThan(50)
  } finally {
    await cleanUp(page, base, mark)
  }
})

for (const kind of ['teams', 'organizations'] as const) {
  test(`${kind === 'teams' ? 'チーム' : '組織'}の ADMIN: ダッシュボードのお気に入りから、ナレッジベースのページと編集画面を開ける`, async ({ page }, info) => {
    await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
    const slug = await adminSlug(page, kind)
    const base = kbUrl(kind, slug)
    const title = `kbfav${Date.now()}`
    const heading = page.getByRole('heading', { name: title, exact: true })
    const favorites = messages('ja', 'common', 'favorites') as unknown as Record<string, string>
    try {
      const id = await createPage(page, base, title, 'ALL_MEMBERS', true)
      const toggle = page.getByTestId(`favorite-toggle-KB_PAGE-${id}`)
      // お気に入りのウィジェットは折りたたみ「マイコンテンツ・所属」の中にある（開閉は利用者ごとに保存される）
      const section = page.getByTestId('personal-dashboard-accordion').locator('button[aria-controls="personal-dashboard-section-content-affiliation"]')
      const openDashboard = async () => {
        await open(page, '/dashboard', 'ja')
        await expect(section).toBeVisible({ timeout: 60_000 })
        if ((await section.getAttribute('aria-expanded')) !== 'true') await section.click()
        await expect(card).toBeVisible({ timeout: 60_000 })
      }
      const card = page.getByTestId('widget-favorites-list').locator('[data-testid^="favorite-card-"]').filter({ hasText: title })

      await open(page, `/${kind}/${slug}/kb?page=${id}`, 'ja')
      await expect(heading).toBeVisible({ timeout: 60_000 })
      await expect(toggle).toHaveAttribute('aria-pressed', 'false')
      await toggle.click()
      await expect(toggle).toHaveAttribute('aria-pressed', 'true')

      await openDashboard()
      await shot(page, info, `${kind}-favorite`)
      await named(card, `${favorites.open} ${title}`).click()
      await page.waitForURL(`**/${kind}/${slug}/kb?page=${id}`)
      await expect(heading).toBeVisible({ timeout: 60_000 })

      await openDashboard()
      await named(card, `${favorites.edit} ${title}`).click()
      const form$ = page.getByRole('dialog').filter({ has: page.locator('textarea') })
      await expect(form$.locator('input').first()).toHaveValue(title, { timeout: 60_000 })
      await named(form$, button('ja').cancel!).click()

      // 後始末: 登録を外す（上限20件を消費し続けない）
      await expect(toggle).toHaveAttribute('aria-pressed', 'true')
      await toggle.click()
      await expect(toggle).toHaveAttribute('aria-pressed', 'false')
    } finally {
      await cleanUp(page, base, title)
    }
  })
}

test('チーム: 機能設定でオンにすると、一般メンバーがメニューからナレッジベースを開ける。サポーターには入口も非公開のページも出ない', async ({ page, browser }, info) => {
  type Catalog = { data: { modules: { moduleId: number; slug: string; isEnabled: boolean }[] } }
  await loginViaApi(page, { email: TEAM_ADMIN, password: PASSWORD }, { apiBaseUrl: BE })
  const slug = await adminSlug(page, 'teams')
  const base = kbUrl('teams', slug)
  const modules = `${BE}/api/v1/teams/${slug}/modules`
  const module = async () => ((await (await page.request.get(`${modules}/catalog`)).json()) as Catalog).data.modules.find((m) => m.slug === 'knowledge_base')!
  const { moduleId, isEnabled: before } = await module()
  const toggle = async (enabled: boolean) =>
    expect((await page.request.patch(`${modules}/${moduleId}/toggle`, { data: { moduleId, enabled } })).ok(), '機能設定').toBe(true)
  const mark = `kbmenu${Date.now()}`
  const { kb, category } = { kb: messages('ja', 'org_sidebar', 'orgSidebar').kb as unknown as string, category: messages('ja', 'team_sidebar', 'teamSidebar').category!.data! }
  const login = async (email: string) => {
    const other = await (await browser.newContext({ storageState: { cookies: [], origins: [] } })).newPage()
    await loginViaApi(other, { email, password: PASSWORD }, { apiBaseUrl: BE })
    return other
  }
  const link = (other: Page) => other.locator(`nav a[href="/teams/${slug}/kb"]`)
  const openMenu = async (other: Page) => {
    await open(other, `/teams/${slug}`, 'ja')
    await other.getByTestId('scope-sidebar-toggle').click({ timeout: 60_000 })
    const data = other.locator('.p-drawer nav button').filter({ hasText: new RegExp(`^\\s*${category}\\s*$`) })
    await expect(data).toBeVisible()
    // 分類の開閉は端末に保存される
    if (await data.locator('.pi-chevron-right').count()) await data.click()
  }
  try {
    const shown = await createPage(page, base, `${mark} open`, 'ALL_MEMBERS', true)
    const hidden = [await createPage(page, base, `${mark} draft`, 'ALL_MEMBERS', false), await createPage(page, base, `${mark} admin`, 'ADMIN_ONLY', true)]
    const member = await login(MEMBER)

    await toggle(false)
    await openMenu(member)
    // 同じ分類のほかの項目は出ているのに、ナレッジベースだけが無い
    await expect(member.locator(`nav a[href="/teams/${slug}/league-transfers"]`)).toBeVisible()
    await expect(link(member)).toHaveCount(0)

    await toggle(true)
    await openMenu(member)
    await expect(link(member)).toBeVisible()
    await expect(link(member)).toHaveText(new RegExp(`^\\s*${kb}\\s*$`))
    await shot(member, info, 'teams-menu')
    await link(member).click()
    await member.waitForURL(`**/teams/${slug}/kb`)
    await expect(member.getByRole('button').filter({ hasText: `${mark} open` })).toBeVisible({ timeout: 60_000 })
    await member.context().close()

    const supporter = await login(SUPPORTER)
    await open(supporter, `/teams/${slug}/kb`, 'ja')
    await expect(supporter.getByRole('button').filter({ hasText: `${mark} open` })).toBeVisible({ timeout: 60_000 })
    for (const title of [`${mark} draft`, `${mark} admin`]) await expect(supporter.getByText(title)).toHaveCount(0)
    await expect(named(supporter, messages('ja', 'kb').common!.new_page!)).toHaveCount(0)
    // CMP-261226-0029: サポーターのメニューに出るのは安否確認だけ（ナレッジベースの項目は出さない）。安否確認が無効なら空の案内を出す
    await supporter.getByTestId('scope-sidebar-toggle').click()
    const supporterMenu = supporter.locator('.p-drawer nav')
    await expect(supporterMenu.locator('a').or(supporterMenu.getByTestId('scope-sidebar-empty'))).toHaveCount(1, { timeout: 60_000 })
    await expect(supporterMenu.locator(`a:not([href="/teams/${slug}/safety"])`)).toHaveCount(0)
    await supporter.keyboard.press('Escape')
    for (const id of hidden) expect((await supporter.request.get(`${base}/pages/${id}`)).status()).toBe(403)
    expect((await supporter.request.post(`${base}/pages`, { data: { title: `${mark} x` } })).status()).toBe(403)
    expect((await supporter.request.patch(`${base}/pages/${shown}`, { data: { title: `${mark} y`, version: 1 } })).status()).toBe(403)
    expect((await supporter.request.delete(`${base}/pages/${shown}`)).status()).toBe(403)
    await supporter.context().close()
  } finally {
    await toggle(before)
    await cleanUp(page, base, mark)
  }
})
