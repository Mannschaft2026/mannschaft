/**
 * アンケートを削除したあとの専用掲示板スレッドの見え方 — 実機 E2E（CMP-261228-0814。設計書 F05.1 §6.10）
 *
 * API モックなし。実 BE・実 DB・実ブラウザで、チームと組織の両方について次を確かめる。
 *   - 下書きのまま削除: 作成者・管理者・一般メンバー・部外者・SYSTEM_ADMIN・未ログインの誰にも、
 *     掲示板の一覧・検索・ダッシュボード・URL 直打ち・API のどこからも見えず、単件の応答は不在の ID と同じ
 *   - 公開後に削除: スレッドも返信も残り、メンバーが画面で読める
 *   - 未削除の下書き: 作成者と管理者に見え、一般メンバーには見えない
 *
 * 作成者は管理権限の無い一般メンバー（管理者とは別人）。スレッドは非同期で作られるので、DB に行ができ、
 * 削除前の作成者に見えたことを確かめてから削除する（「まだ無い」を「隠れた」と数えない）。
 * 一覧・検索の不在は、同じ応答に見えるはずのスレッドが出ていることと組で判定する。
 *
 * アンケートの作成・公開・下書きの削除・返信は画面から行う。公開後の削除だけは画面にボタンが無いので API で行う
 * （ボタンが無いこともここで確かめる。導線ができたら画面の操作へ替える）。
 *
 * 利用者とチーム・組織は n1p1-world の helper で毎回作り、後始末（アンケート・チーム・組織の削除と退会）まで行う。
 * 利用者の有効化とスレッド生成の確認に SQL を使うので、BE と同じ DB の MySQL コンテナ（N1P1_MYSQL_CONTAINER）と
 * Valkey（N1P1_VALKEY_CONTAINER）へ docker でつなげること。SYSTEM_ADMIN は seed の e2e-operator を使う。
 * 閉鎖キーが開いた環境で実行する。削除は論理削除のため、行は残る。
 *
 * 実行: BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> npx playwright test \
 *   tests/e2e/real/cmp-261228-0814-deleted-survey-thread.real.spec.ts -c playwright-real.config.ts --project chromium-real --no-deps
 * SHOT_DIR を指定すると、主な状態の画面をそのフォルダーへ保存する。
 */
import path from 'node:path'
import { expect, test, type Browser, type Page, type Response } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import {
  API, RUN, apiAs, createActor, createOrg, createTeam, gotoAndHydrate, joinAsMember, must, openAs, sql, writeAssets,
  type Actor, type Scope,
} from './helpers/n1p1-world'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.describe.configure({ mode: 'serial' })
test.setTimeout(900_000)

const LEDGER = 'tests/e2e/.auth/cmp261228-0814-assets.json'
const OPERATOR = { email: 'e2e-operator@test.mannschaft.local', password: 'TestPass2026!' }
const ABSENT_THREAD = 999_999_999
const KINDS = ['teams', 'organizations'] as const
type Kind = (typeof KINDS)[number]
type Credentials = Pick<Actor, 'email' | 'password'>

/** 削除の時点ごとの 3 件。deletedDraft=下書きのまま削除 / keptDraft=未削除の下書き / published=公開後に削除 */
type Case = 'deletedDraft' | 'keptDraft' | 'published'
interface Survey { id: number, threadId: number }

let owner: Actor | undefined
let author: Actor | undefined
let member: Actor | undefined
let outsider: Actor | undefined
const scopes: Partial<Record<Kind, Scope>> = {}
const surveys: Record<Kind, Partial<Record<Case, Survey>>> = { teams: {}, organizations: {} }
const alive: { kind: Kind, id: number }[] = []

const token = (kind: Kind) => `svd${RUN}${kind === 'teams' ? 't' : 'o'}`
const titleOf = (kind: Kind, name: Case) =>
  `${{ deletedDraft: 'すてた下書き', keptDraft: 'のこした下書き', published: '公開ずみ' }[name]} ${token(kind)}`
const threadTitle = (kind: Kind, name: Case) => `${titleOf(kind, name)} — 掲示板`
const replyOf = (kind: Kind) => `メンバーの返信 ${token(kind)}`
const apiBase = (kind: Kind) => `/api/v1/${kind}/${scopes[kind]!.numericId}`
const pageBase = (kind: Kind) => `/${kind}/${scopes[kind]!.slug}`
const scopeType = (kind: Kind) => (kind === 'teams' ? 'TEAM' : 'ORGANIZATION')

test.beforeAll(async () => {
  writeAssets([], LEDGER)
  owner = await createActor('svdowner')
  author = await createActor('svdauthor')
  member = await createActor('svdmember')
  outsider = await createActor('svdoutsider')
  scopes.teams = await createTeam(owner, `svd team ${RUN}`, 'MEMBERS_AND_ABOVE', LEDGER)
  scopes.organizations = await createOrg(owner, `svd org ${RUN}`, 'PRIVATE', LEDGER)
  for (const kind of KINDS) {
    for (const actor of [author, member]) await joinAsMember(kind, owner, scopes[kind]!.slug, actor)
  }
})

test.afterAll(async () => {
  // 1件の失敗で残りの後始末を止めず、最後にまとめて失敗させる
  const failed: string[] = []
  const remove = async (actor: Actor, target: string, expected: number, body?: unknown) => {
    const { status } = await apiAs(actor, 'DELETE', target, body)
    if (status !== expected) failed.push(`${target} -> ${status}`)
  }
  for (const { kind, id } of alive) await remove(author!, `/api/v1${pageBase(kind)}/surveys/${id}`, 204)
  for (const kind of KINDS) if (scopes[kind]) await remove(owner!, `/api/v1/${kind}/${scopes[kind]!.slug}`, 204)
  for (const actor of [outsider, member, author, owner]) {
    if (actor) await remove(actor, '/api/v1/users/me', 200, { currentPassword: actor.password })
  }
  if (failed.length === 0) writeAssets([], LEDGER)
  expect(failed, '後始末に失敗した対象').toEqual([])
})

// ── 画面の操作 ────────────────────────────────────────────────────────

async function shot(page: Page, name: string): Promise<void> {
  if (process.env.SHOT_DIR) await page.screenshot({ path: path.join(process.env.SHOT_DIR, `${name}.png`), fullPage: true })
}

const respond = (page: Page, method: string, matches: (url: URL) => boolean): Promise<Response> =>
  page.waitForResponse((r) => r.request().method() === method && matches(new URL(r.url())), { timeout: 120_000 })

async function withPage(browser: Browser, actor: Actor, run: (page: Page) => Promise<void>): Promise<void> {
  const { context, page } = await openAs(browser, actor)
  try {
    await run(page)
  } finally {
    await context.close()
  }
}

/** 一覧画面の「作成」から、下書き保存または公開して作成する。作成されたスレッドの行ができるまで待つ。 */
async function createSurvey(page: Page, kind: Kind, name: Case): Promise<Survey> {
  await gotoAndHydrate(page, `${pageBase(kind)}/surveys`)
  await page.getByTestId('survey-create-button').click()
  await page.getByTestId('survey-create-title').fill(titleOf(kind, name))
  const publish = name === 'published'
  if (publish) {
    await page.getByTestId('question-add').click()
    await page.getByTestId('question-text-0').fill('参加しますか')
    await page.getByTestId('question-option-0-0').fill('はい')
    await page.getByTestId('question-option-0-1').fill('いいえ')
  }
  const created = respond(page, 'POST', (url) => /\/surveys$/.test(url.pathname))
  const published = publish ? respond(page, 'POST', (url) => /\/surveys\/\d+\/publish$/.test(url.pathname)) : null
  await page.getByTestId(publish ? 'survey-create-submit' : 'survey-create-save-draft').click()
  const response = await created
  expect(response.status()).toBe(201)
  const { id } = ((await response.json()) as { data: { id: number } }).data
  alive.push({ kind, id })
  if (published) expect((await published).status()).toBe(200)
  await expect(page.getByTestId(`survey-item-status-${id}`)).toHaveText(publish ? '受付中' : '下書き')

  const threadId = () => sql(`SELECT id FROM bulletin_threads WHERE source_type='SURVEY' AND source_id=${id} AND deleted_at IS NULL;`)
  await expect.poll(threadId, { message: `${titleOf(kind, name)} の専用スレッドができる`, timeout: 30_000 }).toMatch(/^\d+$/)
  return { id, threadId: Number(threadId()) }
}

/** 掲示板を開き、一覧の応答と描画がそろうまで待つ。 */
async function openBoard(page: Page, kind: Kind): Promise<void> {
  const listed = respond(page, 'GET', (url) => url.pathname === '/api/v1/bulletin/threads')
  await gotoAndHydrate(page, `${pageBase(kind)}/bulletin`)
  expect((await listed).status()).toBe(200)
}

const card = (page: Page, kind: Kind, name: Case) =>
  page.getByTestId('bulletin-thread-card').filter({ hasText: threadTitle(kind, name) })

async function expectCards(page: Page, kind: Kind, visible: Case[]): Promise<void> {
  for (const name of visible) await expect(card(page, kind, name), `${name} が一覧に出る`).toHaveCount(1)
  for (const name of ['deletedDraft', 'keptDraft', 'published'] as const) {
    if (!visible.includes(name)) await expect(card(page, kind, name), `${name} は一覧に出ない`).toHaveCount(0)
  }
}

/** URL 直打ちで開いたとき、スレッドの題名はどこにも出ず、取得失敗の案内になる。 */
async function expectLinkRefused(page: Page, kind: Kind, name: Case): Promise<void> {
  await gotoAndHydrate(page, `${pageBase(kind)}/bulletin?threadId=${surveys[kind][name]!.threadId}`)
  await expect(page.getByTestId('load-error-state').first()).toBeVisible({ timeout: 60_000 })
  await expect(page.getByText(titleOf(kind, name))).toHaveCount(0)
}

async function expectPublishedReadable(page: Page, kind: Kind): Promise<void> {
  await expect(page.getByRole('heading', { name: threadTitle(kind, 'published') })).toBeVisible({ timeout: 60_000 })
  await expect(page.getByTestId('bulletin-reply').filter({ hasText: replyOf(kind) })).toHaveCount(1)
}

// ── API の応答 ────────────────────────────────────────────────────────

const threadPaths = (kind: Kind, threadId: number) => [
  `/api/v1/bulletin/threads/${threadId}`,
  `/api/v1/bulletin/threads/${threadId}/replies`,
  `/api/v1/bulletin/threads/${threadId}/attachments`,
  `${apiBase(kind)}/bulletin/threads/${threadId}`,
  `${apiBase(kind)}/bulletin/threads/${threadId}/replies`,
]

const denialOf = async (actor: Credentials | null, method: string, target: string, body?: unknown) => {
  const { status, body: answer } = await apiAs(actor, method, target, body)
  return { status, code: answer?.error?.code, message: answer?.error?.message }
}

/** 単件の入口はどれも、存在しない ID と同じ status・code・message を返す。 */
async function expectSameAsAbsent(actor: Credentials | null, kind: Kind, threadId: number, who: string): Promise<void> {
  const absent = threadPaths(kind, ABSENT_THREAD)
  for (const [index, target] of threadPaths(kind, threadId).entries()) {
    const denied = await denialOf(actor, 'GET', target)
    expect(denied.status, `${who} GET ${target}`).toBeGreaterThanOrEqual(400)
    expect(denied, `${who} GET ${target}`).toEqual(await denialOf(actor, 'GET', absent[index]!))
  }
  const reply = (id: number) => denialOf(actor, 'POST', `/api/v1/bulletin/threads/${id}/replies`, { body: '届かないはずの返信' })
  const denied = await reply(threadId)
  expect(denied.status, `${who} 返信の投稿`).toBeGreaterThanOrEqual(400)
  expect(denied, `${who} 返信の投稿`).toEqual(await reply(ABSENT_THREAD))
}

const listedIds = async (actor: Actor, target: string): Promise<number[]> =>
  ((await must(actor, 'GET', target)).data as { id: number }[]).map(({ id }) => id)

for (const kind of KINDS) {
  test(`${kind}: 一般メンバーが作成者として画面で作成し、返信のあと、下書きは画面・公開済みは API で削除する`, async ({ browser }) => {
    await withPage(browser, author!, async (page) => {
      for (const name of ['deletedDraft', 'keptDraft', 'published'] as const) {
        surveys[kind][name] = await createSurvey(page, kind, name)
      }
      // 削除前は作成者に 3 件とも見える（このあとの不在が「まだ無い」ではないことの対照）
      await openBoard(page, kind)
      await expectCards(page, kind, ['deletedDraft', 'keptDraft', 'published'])
      await shot(page, `${kind}-01-author-before-delete`)
    })

    await withPage(browser, member!, async (page) => {
      await openBoard(page, kind)
      await expectCards(page, kind, ['published'])
      await card(page, kind, 'published').getByTestId('bulletin-thread-select').click()
      await page.getByPlaceholder('返信を入力...').fill(replyOf(kind))
      const posted = respond(page, 'POST', (url) => url.pathname === `/api/v1/bulletin/threads/${surveys[kind].published!.threadId}/replies`)
      await page.getByRole('button', { name: '返信', exact: true }).click()
      expect((await posted).status()).toBe(201)
      await expectPublishedReadable(page, kind)
    })

    await withPage(browser, author!, async (page) => {
      const { id } = surveys[kind].deletedDraft!
      await gotoAndHydrate(page, `${pageBase(kind)}/surveys`)
      await page.getByTestId(`survey-item-edit-draft-${id}`).click()
      await page.getByTestId('survey-delete-button').click()
      const confirm = page.getByRole('alertdialog').filter({ hasText: 'このアンケートを削除します' })
      const deleted = respond(page, 'DELETE', (url) => url.pathname.endsWith(`/surveys/${id}`))
      await confirm.locator('.p-button-danger').click()
      expect((await deleted).status()).toBe(204)
      await page.waitForURL(`**${pageBase(kind)}/surveys`)
      await expect(page.getByTestId(`survey-item-${surveys[kind].published!.id}`)).toBeVisible()
      await expect(page.getByTestId(`survey-item-${id}`)).toHaveCount(0)

      // 公開済みの詳細には削除のボタンが無い
      await page.getByTestId(`survey-item-${surveys[kind].published!.id}`).getByRole('button').first().click()
      await expect(page.getByTestId('survey-close-button')).toBeVisible()
      await expect(page.getByTestId('survey-delete-button')).toHaveCount(0)
    })
    await must(author!, 'DELETE', `/api/v1${pageBase(kind)}/surveys/${surveys[kind].published!.id}`)
    for (const name of ['deletedDraft', 'published'] as const) {
      const { id, threadId } = surveys[kind][name]!
      alive.splice(alive.findIndex((s) => s.kind === kind && s.id === id), 1)
      // 親は論理削除され、スレッドの行は残っている（行ごと消えて見えないのではない）
      expect(sql(`SELECT status, deleted_at IS NOT NULL FROM surveys WHERE id=${id};`)).toBe(`${name === 'published' ? 'PUBLISHED' : 'DRAFT'}\t1`)
      expect(sql(`SELECT deleted_at IS NULL FROM bulletin_threads WHERE id=${threadId};`)).toBe('1')
    }
  })

  for (const role of ['一般メンバー', '作成者', '管理者'] as const) {
    const actorOf = () => ({ 一般メンバー: member!, 作成者: author!, 管理者: owner! })[role]
    const visible: Case[] = role === '一般メンバー' ? ['published'] : ['keptDraft', 'published']
    const hidden: Case[] = role === '一般メンバー' ? ['deletedDraft', 'keptDraft'] : ['deletedDraft']

    test(`${kind}: ${role}の掲示板・検索・ダッシュボード・URL 直打ち`, async ({ browser }) => {
      const actor = actorOf()
      const ids = (names: Case[]) => names.map((name) => surveys[kind][name]!.threadId).sort((a, b) => a - b)
      await withPage(browser, actor, async (page) => {
        // 掲示板の一覧と、一覧の検索欄（検索語を入れても、見えないはずのスレッドは出てこない。絞り込みそのものは対象外）
        await openBoard(page, kind)
        await expectCards(page, kind, visible)
        await shot(page, `${kind}-02-board-${role}`)
        const searched = respond(page, 'GET', (url) => url.pathname === '/api/v1/bulletin/threads' && url.searchParams.get('search') === token(kind))
        await page.getByPlaceholder('検索...').fill(token(kind))
        expect((await searched).status()).toBe(200)
        await expectCards(page, kind, visible)

        // 全体検索
        await gotoAndHydrate(page, '/search')
        await page.getByTestId('global-search-input').fill(token(kind))
        await page.getByTestId('global-search-submit').click()
        for (const id of ids(visible)) await expect(page.getByTestId(`global-search-result-THREAD-${id}`)).toBeVisible({ timeout: 60_000 })
        await expect(page.locator('[data-testid^="global-search-result-THREAD-"]')).toHaveCount(visible.length)
        for (const name of hidden) await expect(page.getByText(threadTitle(kind, name))).toHaveCount(0)
        await shot(page, `${kind}-03-search-${role}`)

        // ダッシュボードの掲示板
        await gotoAndHydrate(page, '/dashboard')
        await page.getByTestId(`scope-segment-${scopeType(kind)}`).click()
        const lens = page.getByTestId(`admin-lens-member-${scopeType(kind)}`)
        if (role === '管理者') await lens.click({ timeout: 60_000 })
        const grid = page.getByTestId(`swipe-widget-grid-${scopeType(kind)}`)
        for (const id of ids(visible)) await expect(grid.getByTestId(`scope-widget-bulletin-${id}`)).toBeVisible({ timeout: 60_000 })
        await expect(grid.locator('[data-testid^="scope-widget-bulletin-"]')).toHaveCount(visible.length)
        await shot(page, `${kind}-04-dashboard-${role}`)

        // スレッド詳細の URL 直打ち
        for (const name of hidden) await expectLinkRefused(page, kind, name)
        await shot(page, `${kind}-05-direct-hidden-${role}`)
        await gotoAndHydrate(page, `${pageBase(kind)}/bulletin?threadId=${surveys[kind].published!.threadId}`)
        await expectPublishedReadable(page, kind)
        await shot(page, `${kind}-06-direct-published-${role}`)
        if (role !== '一般メンバー') {
          await gotoAndHydrate(page, `${pageBase(kind)}/bulletin?threadId=${surveys[kind].keptDraft!.threadId}`)
          await expect(page.getByRole('heading', { name: threadTitle(kind, 'keptDraft') })).toBeVisible({ timeout: 60_000 })
        }
      })

      // 画面から呼ばれない入口（スコープ付きの一覧・検索・アンケート側の入口）と、単件の応答
      const scoped = `${apiBase(kind)}/bulletin/threads`
      const sorted = (values: number[]) => values.sort((a, b) => a - b)
      expect(sorted(await listedIds(actor, `${scoped}?size=100`))).toEqual(ids(visible))
      expect(sorted(await listedIds(actor, `${scoped}/search?keyword=${token(kind)}&size=100`))).toEqual(ids(visible))
      const list = await must(actor, 'GET', `/api/v1/bulletin/threads?scope_type=${scopeType(kind)}&scope_id=${scopes[kind]!.numericId}`)
      expect(list.meta.total, '総数にも数えない').toBe(visible.length)
      for (const name of hidden) {
        await expectSameAsAbsent(actor, kind, surveys[kind][name]!.threadId, `${role} ${name}`)
        expect(await denialOf(actor, 'GET', `/api/v1/surveys/${surveys[kind][name]!.id}/thread`), `${role} ${name} のアンケート側の入口`)
          .toEqual(await denialOf(actor, 'GET', `/api/v1/surveys/${ABSENT_THREAD}/thread`))
      }
    })
  }

  test(`${kind}: 部外者・SYSTEM_ADMIN・未ログインは URL を直打ちしても見られない`, async ({ browser }) => {
    const viewers: { who: string, actor: Credentials | null }[] = [
      { who: '部外者', actor: outsider! }, { who: 'SYSTEM_ADMIN', actor: OPERATOR }, { who: '未ログイン', actor: null },
    ]
    for (const { who, actor } of viewers) {
      const context = await browser.newContext({ storageState: { cookies: [], origins: [] }, locale: 'ja-JP' })
      try {
        const page = await context.newPage()
        if (actor) await loginViaApi(page, actor, { apiBaseUrl: API })
        for (const name of ['deletedDraft', 'keptDraft', 'published'] as const) {
          await page.goto(`${pageBase(kind)}/bulletin?threadId=${surveys[kind][name]!.threadId}`, { waitUntil: 'domcontentloaded', timeout: 180_000 })
          if (actor) await expect(page.getByTestId('scope-not-found').or(page.getByTestId('load-error-state')).first()).toBeVisible({ timeout: 120_000 })
          else await page.waitForURL(/\/login/, { timeout: 120_000 })
          await expect(page.getByText(token(kind)), `${who} ${name}`).toHaveCount(0)
          await expect(page.getByText(replyOf(kind))).toHaveCount(0)
        }
        await shot(page, `${kind}-07-direct-${who}`)
      } finally {
        await context.close()
      }
      for (const name of ['deletedDraft', 'keptDraft'] as const) {
        await expectSameAsAbsent(actor, kind, surveys[kind][name]!.threadId, `${who} ${name}`)
      }
      for (const target of threadPaths(kind, surveys[kind].published!.threadId)) {
        const { status, body } = await apiAs(actor, 'GET', target)
        expect(actor ? [403, 404] : [401], `${who} GET ${target}`).toContain(status)
        expect(JSON.stringify(body)).not.toContain(token(kind))
      }
      const listed = await apiAs(actor, 'GET', `/api/v1/bulletin/threads?scope_type=${scopeType(kind)}&scope_id=${scopes[kind]!.numericId}`)
      expect(actor ? [403, 404] : [401], `${who} 一覧`).toContain(listed.status)
    }
  })
}
