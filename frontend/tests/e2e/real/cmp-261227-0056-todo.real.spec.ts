/**
 * TODO のメモ・ガント・マイTODO の状態変更 — 実機 E2E（CMP-261227-0056）
 *
 * 実 BE・実 DB・実ブラウザで、チームと組織の両方について確かめる。対象の操作は必ず画面から行い、
 * 操作のたびに再読込して残っていることまで見る。
 * API・SQL は前提データの作成・後始末と、保存結果の DB 照合だけに使う。
 * page.route は失敗表示の確認（500 を返す）だけに使い、成功の応答は作らない。
 *
 * 実行（使い捨ての DB を使うこと）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   N1P1_MYSQL_CONTAINER=<MySQL コンテナ> N1P1_VALKEY_CONTAINER=<Valkey コンテナ> \
 *   SHOT_DIR=<リポジトリ外の保存先> npx playwright test --config=playwright-cmp261227-0056.config.ts
 */
import path from 'node:path'
import { expect, test, type Browser, type BrowserContext, type Locator, type Page, type Response } from '@playwright/test'
import { API, FE, gotoAndHydrate, openAs, type Actor } from './helpers/n1p1-world'
import {
  buildWorld, day, personalMemoBody, seedLabel, seedPersonalMemo, seedSharedMemo, seedTodo, sharedMemoBodies, teardownWorld, todoRow,
  type ScopeType, type SeedLabel, type SeedTodo, type SharedScopeType, type TodoScope, type World,
} from './helpers/cmp261227-0056-world'

const SHARED_SCOPES: SharedScopeType[] = ['TEAM', 'ORGANIZATION']
const ALL_SCOPES: ScopeType[] = ['PERSONAL', ...SHARED_SCOPES]
const JA: Record<ScopeType, string> = { PERSONAL: '個人', TEAM: 'チーム', ORGANIZATION: '組織' }
/** 記号がそのまま保存・表示されるか（二重エスケープの再発防止）。 */
const SYMBOLS = `& < " ' <b>太字</b> &amp;`
const ALL_DONE = 'TODOはすべて完了しています'
const SYSTEM_IN_PROGRESS_ID = 2

let world: World
const scopeOf = (type: SharedScopeType): TodoScope => (type === 'TEAM' ? world.team : world.org)
const scopeOrNull = (type: ScopeType): TodoScope | null => (type === 'PERSONAL' ? null : scopeOf(type))
const emptyScopeOf = (type: SharedScopeType): TodoScope => (type === 'TEAM' ? world.emptyTeam : world.emptyOrg)

// ── 画面を開く・見張る ────────────────────────────────────────────────

/** ログインは1人1回にして、テストごとに新しいタブを開く（ログインの回数制限に当てない）。 */
const contexts = new Map<string, BrowserContext>()
let opened: Page[] = []
/** 注入していない 5xx・未捕捉の例外・検証用以外の BE への要求。 */
let problems: string[] = []

async function openPage(browser: Browser, actor: Actor, pathname: string): Promise<Page> {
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
  page.on('pageerror', error => problems.push(`pageerror ${error.message}`))
  page.on('response', (response) => {
    if (response.status() < 500 || response.headers()['x-e2e-injected']) return
    problems.push(`${response.status()} ${response.request().method()} ${response.url()}`)
  })
  page.on('request', (request) => {
    const url = new URL(request.url())
    if (url.pathname.startsWith('/api/v1/') && ![new URL(API).origin, new URL(FE).origin].includes(url.origin)) problems.push(`想定外の接続先 ${request.url()}`)
  })
  await gotoAndHydrate(page, pathname)
  return page
}

/** 全体の撮影は一時的に表示域の大きさを変える。それで閉じる部品（ポップオーバー）を開いた状態は fullPage: false で撮る。 */
async function shot(page: Page, name: string, fullPage = true): Promise<void> {
  if (process.env.SHOT_DIR) await page.screenshot({ path: path.join(process.env.SHOT_DIR, `${name}.png`), fullPage })
}

/** 操作し、その操作で画面が送った要求の応答を受け取る。 */
async function during(page: Page, method: string, pathname: string | RegExp, action: () => Promise<unknown>): Promise<Response> {
  const [response] = await Promise.all([
    page.waitForResponse((r) => {
      const actual = new URL(r.url()).pathname
      return r.request().method() === method && (typeof pathname === 'string' ? actual === pathname : pathname.test(actual))
    }, { timeout: 25_000 }),
    action(),
  ])
  return response
}

/** 指定した要求だけを 500 にする（失敗表示の確認用）。戻り値で解除する。 */
async function injectFailure(page: Page, method: string, pathname: string): Promise<() => Promise<void>> {
  const matches = (url: URL) => url.pathname === pathname
  await page.route(matches, async (route) => {
    if (route.request().method() !== method) return route.fallback()
    await route.fulfill({
      status: 500,
      contentType: 'application/json',
      headers: { 'access-control-allow-origin': FE, 'access-control-allow-credentials': 'true', 'x-e2e-injected': '1' },
      body: JSON.stringify({ error: { code: 'COMMON_999', message: 'E2E で注入した失敗' } }),
    })
  })
  return () => page.unroute(matches)
}

const escapeRegExp = (text: string) => text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
/**
 * 見えている文字が text と完全に一致するボタン。アイコンフォントの字形が読み上げ名に混ざるため、
 * アイコン付きのボタンは getByRole の name（exact）では引けない。
 */
const buttonByText = (root: Page | Locator, text: string): Locator =>
  root.getByRole('button').filter({ hasText: new RegExp(`^\\s*${escapeRegExp(text)}\\s*$`) })

test.beforeAll(async () => {
  test.setTimeout(300_000)
  world = await buildWorld()
})
test.beforeEach(() => {
  opened = []
  problems = []
})
test.afterEach(async () => {
  for (const page of opened) await page.close({ runBeforeUnload: false })
  expect(problems, '想定外の 5xx・例外・接続先').toEqual([])
})
test.afterAll(async () => {
  test.setTimeout(300_000)
  for (const context of contexts.values()) await context.close()
  contexts.clear()
  expect(await teardownWorld(), '後始末').toEqual([])
})

// ── 詳細画面のメモ ────────────────────────────────────────────────────

const detailPath = (scope: TodoScope, todo: SeedTodo) => `${scope.page}/todos/${todo.id}`
const memosApi = (scope: TodoScope, todo: SeedTodo) => `${scope.api}/todos/${todo.id}/memos`
const myMemoApi = (scope: TodoScope, todo: SeedTodo) => `${scope.api}/todos/${todo.id}/my-memo`

const tab = (page: Page, name: '進捗' | '共有メモ' | '個人メモ（自分だけ見えます）') => buttonByText(page, name)
const openSharedTab = (page: Page, scope: TodoScope, todo: SeedTodo) => during(page, 'GET', memosApi(scope, todo), () => tab(page, '共有メモ').click())
const openPersonalTab = (page: Page, scope: TodoScope, todo: SeedTodo) =>
  during(page, 'GET', myMemoApi(scope, todo), () => tab(page, '個人メモ（自分だけ見えます）').click())

/** 本文が text と完全に一致する共有メモの枠。引用の抜粋には一致しない。 */
const memoCard = (page: Page, text: string): Locator =>
  page.locator('p.whitespace-pre-wrap').filter({ hasText: new RegExp(`^\\s*${escapeRegExp(text)}\\s*$`) }).locator('xpath=..')
const cardButton = (card: Locator, name: '引用して返信' | '編集' | '削除') => card.getByRole('button', { name, exact: true })

async function postSharedMemo(page: Page, scope: TodoScope, todo: SeedTodo, text: string): Promise<void> {
  const input = page.getByTestId('shared-memo-input')
  await input.fill(text)
  const response = await during(page, 'POST', memosApi(scope, todo), () =>
    input.locator('xpath=..').getByRole('button', { name: '送信', exact: true }).click())
  expect(response.status(), '共有メモの投稿').toBe(201)
  await expect(input).toHaveValue('')
}

async function deleteSharedMemo(page: Page, scope: TodoScope, todo: SeedTodo, text: string): Promise<void> {
  await cardButton(memoCard(page, text), '削除').click()
  const dialog = page.locator('div.fixed.inset-0').filter({ hasText: '本当に削除しますか' })
  const response = await during(page, 'DELETE', new RegExp(`^${escapeRegExp(memosApi(scope, todo))}/\\d+$`), () =>
    dialog.getByRole('button', { name: '削除', exact: true }).click())
  expect(response.status(), '共有メモの削除').toBe(204)
  await expect(dialog).toHaveCount(0)
  await expect(memoCard(page, text)).toHaveCount(0)
}

const personalInput = (page: Page) => page.getByTestId('personal-memo-input')

async function reloadAndOpenPersonalTab(page: Page, scope: TodoScope, todo: SeedTodo): Promise<void> {
  await gotoAndHydrate(page, detailPath(scope, todo))
  await openPersonalTab(page, scope, todo)
  await expect(personalInput(page)).toBeVisible()
}

for (const type of SHARED_SCOPES) {
  test.describe(`1. 共有メモ（${JA[type]}）`, () => {
    test(`SM-1 ${type}: 投稿→編集→引用返信→削除が、それぞれ再読込後も残る`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, '共有メモ')
      const page = await openPage(browser, world.admin, detailPath(scope, todo))
      await openSharedTab(page, scope, todo)
      await expect(page.getByText('共有メモがまだありません', { exact: true })).toBeVisible()

      const posted = `投稿 ${SYMBOLS}`
      const edited = `編集後 ${SYMBOLS}`
      const reply = `返信 ${SYMBOLS}`
      const reload = async () => {
        await gotoAndHydrate(page, detailPath(scope, todo))
        await openSharedTab(page, scope, todo)
      }

      await postSharedMemo(page, scope, todo, posted)
      await expect(memoCard(page, posted)).toBeVisible()
      await reload()
      await expect(memoCard(page, posted)).toBeVisible()
      expect(sharedMemoBodies(todo.id)).toEqual([posted])
      await shot(page, `sm1-${type}-posted`)

      await cardButton(memoCard(page, posted), '編集').click()
      const editor = page.getByTestId('shared-memo-edit-input')
      await expect(editor, '編集欄にも原文が入る').toHaveValue(posted)
      await editor.fill(edited)
      const put = await during(page, 'PUT', new RegExp(`^${escapeRegExp(memosApi(scope, todo))}/\\d+$`), () =>
        editor.locator('xpath=..').getByRole('button', { name: '保存', exact: true }).click())
      expect(put.status(), '共有メモの編集').toBe(200)
      await expect(memoCard(page, edited)).toBeVisible()
      await reload()
      await expect(memoCard(page, edited)).toBeVisible()
      await expect(memoCard(page, posted)).toHaveCount(0)
      expect(sharedMemoBodies(todo.id)).toEqual([edited])

      await cardButton(memoCard(page, edited), '引用して返信').click()
      await postSharedMemo(page, scope, todo, reply)
      await expect(memoCard(page, reply).getByTestId('shared-memo-quote')).toHaveText(edited)
      await reload()
      await expect(memoCard(page, reply).getByTestId('shared-memo-quote')).toHaveText(edited)
      expect(sharedMemoBodies(todo.id)).toEqual([edited, reply])
      await shot(page, `sm1-${type}-quoted`)

      await deleteSharedMemo(page, scope, todo, reply)
      await reload()
      await expect(memoCard(page, edited)).toBeVisible()
      await expect(memoCard(page, reply)).toHaveCount(0)
      expect(sharedMemoBodies(todo.id)).toEqual([edited])
    })

    test(`SM-2 ${type}: 21件目が投稿直後に見え、消すと前の頁に戻る`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, '21件目')
      for (let i = 1; i <= 20; i++) await seedSharedMemo(world.admin, scope, todo.id, `前提メモ${i}番`)
      const page = await openPage(browser, world.admin, detailPath(scope, todo))
      await openSharedTab(page, scope, todo)
      await expect(memoCard(page, '前提メモ20番')).toBeVisible()
      const pager = (label: string) => page.locator('button.h-8.w-8.rounded-full').filter({ hasText: new RegExp(`^\\s*${label}\\s*$`) })
      await expect(pager('2'), '20件は1頁に収まる').toHaveCount(0)

      await postSharedMemo(page, scope, todo, '21件目の投稿')
      await expect(memoCard(page, '21件目の投稿'), '投稿直後に自分の投稿が見える').toBeVisible()
      await shot(page, `sm2-${type}-21st`)

      await gotoAndHydrate(page, detailPath(scope, todo))
      await openSharedTab(page, scope, todo)
      await expect(memoCard(page, '前提メモ1番')).toBeVisible()
      await pager('2').click()
      await expect(memoCard(page, '21件目の投稿')).toBeVisible()

      await deleteSharedMemo(page, scope, todo, '21件目の投稿')
      await expect(memoCard(page, '前提メモ20番'), '空の頁に取り残されない').toBeVisible()
      await expect(page.getByText('共有メモがまだありません', { exact: true })).toHaveCount(0)
      expect(sharedMemoBodies(todo.id)).toHaveLength(20)
    })

    test(`SM-3 ${type}: 取得失敗は「まだありません」と区別され、再試行で戻る`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, '共有メモ取得失敗')
      await seedSharedMemo(world.admin, scope, todo.id, '消えてはいけないメモ')
      const page = await openPage(browser, world.admin, detailPath(scope, todo))
      const restore = await injectFailure(page, 'GET', memosApi(scope, todo))
      await openSharedTab(page, scope, todo)
      await expect(page.getByTestId('shared-memo-load-error')).toBeVisible()
      await expect(page.getByText('共有メモがまだありません', { exact: true })).toHaveCount(0)
      await shot(page, `sm3-${type}-load-error`)
      await restore()
      await page.getByTestId('shared-memo-load-error-retry').click()
      await expect(memoCard(page, '消えてはいけないメモ')).toBeVisible()
    })

    test(`SM-4 ${type}: 下書き・引用・編集中の文は、別のタブへ移って戻っても残る`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, '共有メモ下書き')
      await seedSharedMemo(world.admin, scope, todo.id, '引用されるメモ')
      await seedSharedMemo(world.admin, scope, todo.id, '編集されるメモ')
      const page = await openPage(browser, world.admin, detailPath(scope, todo))
      await openSharedTab(page, scope, todo)
      await cardButton(memoCard(page, '引用されるメモ'), '引用して返信').click()
      await cardButton(memoCard(page, '編集されるメモ'), '編集').click()
      const [input, editor] = [page.getByTestId('shared-memo-input'), page.getByTestId('shared-memo-edit-input')]
      await editor.fill('編集の途中')
      await input.fill('下書きの返信')

      for (const other of ['進捗', '個人メモ（自分だけ見えます）'] as const) {
        await tab(page, other).click()
        await expect(input).toHaveCount(0)
        // 戻ると、書きかけを残したまま一覧を取り直す
        await openSharedTab(page, scope, todo)
        await expect(input).toHaveValue('下書きの返信')
        await expect(editor).toHaveValue('編集の途中')
        await expect(page.getByTestId('shared-memo-quoting')).toContainText('引用されるメモ')
      }
      await shot(page, `sm4-${type}-draft-kept`)

      const post = await during(page, 'POST', memosApi(scope, todo), () => input.locator('xpath=..').getByRole('button', { name: '送信', exact: true }).click())
      expect(post.status(), '残っていた下書きの投稿').toBe(201)
      await gotoAndHydrate(page, detailPath(scope, todo))
      await openSharedTab(page, scope, todo)
      await expect(memoCard(page, '下書きの返信').getByTestId('shared-memo-quote')).toHaveText('引用されるメモ')
      expect(sharedMemoBodies(todo.id)).toEqual(['引用されるメモ', '編集されるメモ', '下書きの返信'])
    })

    test(`SM-5 ${type}: 390px 幅で長い URL を投稿・引用しても、ページが横に広がらない`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, '長いURL')
      const page = await openPage(browser, world.admin, detailPath(scope, todo))
      await page.setViewportSize({ width: 390, height: 844 })
      await openSharedTab(page, scope, todo)
      const expectNoOverflow = async (when: string) => {
        const { scrollWidth, clientWidth } = await page.evaluate(() => {
          const { scrollWidth, clientWidth } = document.documentElement
          return { scrollWidth, clientWidth }
        })
        expect(scrollWidth, `${when}の横幅`).toBeLessThanOrEqual(clientWidth)
      }
      await expectNoOverflow('投稿前')
      const url = `https://example.com/${'verylongpath'.repeat(20)}`
      await postSharedMemo(page, scope, todo, url)
      await expect(memoCard(page, url)).toBeVisible()
      await expectNoOverflow('投稿後')
      await cardButton(memoCard(page, url), '引用して返信').click()
      await expect(page.getByTestId('shared-memo-quoting')).toBeVisible()
      await expectNoOverflow('引用の入力中')
      await postSharedMemo(page, scope, todo, '長いURLへの返信')
      await expect(memoCard(page, '長いURLへの返信').getByTestId('shared-memo-quote')).toBeVisible()
      await expectNoOverflow('引用つきの投稿後')
      await shot(page, `sm5-${type}-long-url`)
    })

    test(`SM-6 ${type}: 応答が遅いときに編集の保存・削除を連打しても、1回しか送らない`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, '共有メモ連打')
      await seedSharedMemo(world.admin, scope, todo.id, '連打するメモ')
      const page = await openPage(browser, world.admin, detailPath(scope, todo))
      const sent: string[] = []
      const target = new RegExp(`^${escapeRegExp(memosApi(scope, todo))}/\\d+$`)
      // 応答は実 BE のもの。送信だけを遅らせる
      await page.route(url => target.test(url.pathname), async (route) => {
        if (['PUT', 'DELETE'].includes(route.request().method())) {
          sent.push(route.request().method())
          await new Promise(resolve => setTimeout(resolve, 1500))
        }
        await route.fallback()
      })
      const mash = (button: Locator) => button.evaluate((element: HTMLButtonElement) => { for (let i = 0; i < 4; i++) element.click() })
      await openSharedTab(page, scope, todo)
      await cardButton(memoCard(page, '連打するメモ'), '編集').click()
      const editor = page.getByTestId('shared-memo-edit-input')
      await editor.fill('連打で直したメモ')
      await mash(editor.locator('xpath=..').getByRole('button', { name: '保存', exact: true }))
      await expect(memoCard(page, '連打で直したメモ')).toBeVisible()
      await cardButton(memoCard(page, '連打で直したメモ'), '削除').click()
      const dialog = page.locator('div.fixed.inset-0').filter({ hasText: '本当に削除しますか' })
      await mash(dialog.getByRole('button', { name: '削除', exact: true }))
      await expect(page.getByText('共有メモがまだありません', { exact: true })).toBeVisible()
      expect(sent).toEqual(['PUT', 'DELETE'])
      expect(sharedMemoBodies(todo.id)).toEqual([])
    })
  })

  test.describe(`2. 個人メモ（${JA[type]}）`, () => {
    test(`PM-1 ${type}: 未作成は空欄。入力が自動保存され、空にすると再読込後も空`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, '個人メモ')
      const page = await openPage(browser, world.admin, detailPath(scope, todo))
      const first = await openPersonalTab(page, scope, todo)
      expect(first.status(), '未作成の応答').toBe(404)
      await expect(personalInput(page)).toHaveValue('')
      await expect(page.getByTestId('personal-memo-load-error')).toHaveCount(0)

      const memo = `自分用 ${SYMBOLS}`
      const put = await during(page, 'PUT', myMemoApi(scope, todo), () => personalInput(page).fill(memo))
      expect(put.status(), '個人メモの自動保存').toBe(200)
      await expect(page.getByText('保存しました', { exact: true })).toBeVisible()
      await shot(page, `pm1-${type}-saved`)
      await reloadAndOpenPersonalTab(page, scope, todo)
      await expect(personalInput(page)).toHaveValue(memo)
      expect(personalMemoBody(todo.id, world.admin)).toBe(memo)

      const removed = await during(page, 'DELETE', myMemoApi(scope, todo), () => personalInput(page).fill(''))
      expect(removed.status(), '個人メモを空にする').toBe(204)
      await expect(page.getByText('保存しました', { exact: true })).toBeVisible()
      await reloadAndOpenPersonalTab(page, scope, todo)
      await expect(personalInput(page)).toHaveValue('')
      expect(personalMemoBody(todo.id, world.admin)).toBeNull()
    })

    test(`PM-2 ${type}: 保存失敗は欄のそばに残り、入力も消えず、再試行で保存できる`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, '個人メモ保存失敗')
      const page = await openPage(browser, world.admin, detailPath(scope, todo))
      await openPersonalTab(page, scope, todo)
      const restore = await injectFailure(page, 'PUT', myMemoApi(scope, todo))
      await during(page, 'PUT', myMemoApi(scope, todo), () => personalInput(page).fill('失敗しても消えない入力'))
      const failure = page.getByTestId('personal-memo-save-error')
      await expect(failure).toContainText('保存できませんでした')
      await expect(page.getByText('保存しました', { exact: true })).toHaveCount(0)
      // 一時的な通知（5秒）が消えた後も、欄のそばの表示と入力は残る
      await page.waitForTimeout(7_000)
      await expect(failure).toBeVisible()
      await expect(personalInput(page)).toHaveValue('失敗しても消えない入力')
      expect(personalMemoBody(todo.id, world.admin)).toBeNull()
      await shot(page, `pm2-${type}-save-error`)

      await restore()
      const put = await during(page, 'PUT', myMemoApi(scope, todo), () => page.getByTestId('personal-memo-save-retry').click())
      expect(put.status(), '再試行の保存').toBe(200)
      await expect(failure).toHaveCount(0)
      await reloadAndOpenPersonalTab(page, scope, todo)
      await expect(personalInput(page)).toHaveValue('失敗しても消えない入力')
    })

    test(`PM-5 ${type}: 日本語変換の未確定のままでは保存せず、確定すると保存されて再読込後も残る`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, '個人メモ変換')
      const page = await openPage(browser, world.admin, detailPath(scope, todo))
      await openPersonalTab(page, scope, todo)
      const puts: string[] = []
      page.on('request', (request) => {
        if (request.method() === 'PUT' && new URL(request.url()).pathname === myMemoApi(scope, todo)) puts.push(request.postData() ?? '')
      })
      const saved = page.getByText('保存しました', { exact: true })
      await personalInput(page).click()
      const cdp = await page.context().newCDPSession(page)
      for (const text of ['か', 'かい', 'かいぎ']) await cdp.send('Input.imeSetComposition', { text, selectionStart: text.length, selectionEnd: text.length })
      await expect(personalInput(page), '未確定の文字が欄に出ている').toHaveValue('かいぎ')
      // 自動保存の待ち（1秒）を過ぎても、未確定の間は保存もその表示もしない
      await page.waitForTimeout(1_200)
      expect(puts, '未確定の間の保存').toEqual([])
      await expect(saved).toHaveCount(0)
      expect(personalMemoBody(todo.id, world.admin)).toBeNull()

      const put = await during(page, 'PUT', myMemoApi(scope, todo), () => cdp.send('Input.insertText', { text: '会議' }))
      expect(put.status(), '確定後の保存').toBe(200)
      await expect(personalInput(page)).toHaveValue('会議')
      await expect(saved).toBeVisible()
      expect(puts.map(body => JSON.parse(body))).toEqual([{ memo: '会議' }])
      await shot(page, `pm5-${type}-committed`)
      await reloadAndOpenPersonalTab(page, scope, todo)
      await expect(personalInput(page)).toHaveValue('会議')
      expect(personalMemoBody(todo.id, world.admin)).toBe('会議')
    })

    test(`PM-3 ${type}: 入力直後に別のタブへ切り替えて戻っても残る`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, '個人メモタブ切替')
      const page = await openPage(browser, world.admin, detailPath(scope, todo))
      await openPersonalTab(page, scope, todo)
      const put = await during(page, 'PUT', myMemoApi(scope, todo), async () => {
        await personalInput(page).fill('切り替え直前の入力')
        await tab(page, '進捗').click()
        await expect(personalInput(page)).toHaveCount(0)
        await tab(page, '個人メモ（自分だけ見えます）').click()
      })
      expect(put.status(), '離脱時の保存').toBe(200)
      await expect(personalInput(page)).toHaveValue('切り替え直前の入力')
      await reloadAndOpenPersonalTab(page, scope, todo)
      await expect(personalInput(page)).toHaveValue('切り替え直前の入力')
      expect(personalMemoBody(todo.id, world.admin)).toBe('切り替え直前の入力')
    })

    test(`PM-6 ${type}: 通信断で保存に失敗したまま別のタブへ移っても、戻ると本文が残り、復帰後に再試行で保存できる`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, '個人メモ通信断')
      const page = await openPage(browser, world.admin, detailPath(scope, todo))
      await openPersonalTab(page, scope, todo)
      const failure = page.getByTestId('personal-memo-save-error')
      await page.context().setOffline(true)
      try {
        await personalInput(page).fill('通信断でも消えない入力')
        await expect(failure).toBeVisible()
        await tab(page, '進捗').click()
        await expect(personalInput(page)).toHaveCount(0)
        await expect(page.getByText('入力した内容は「個人メモ」タブに残っています', { exact: false }), '隠れたタブの失敗を知らせる').toBeVisible()
        await tab(page, '個人メモ（自分だけ見えます）').click()
        await expect(personalInput(page)).toHaveValue('通信断でも消えない入力')
        await expect(failure).toBeVisible()
        await shot(page, `pm6-${type}-offline-kept`)
      } finally {
        await page.context().setOffline(false)
      }
      expect(personalMemoBody(todo.id, world.admin)).toBeNull()
      const put = await during(page, 'PUT', myMemoApi(scope, todo), () => page.getByTestId('personal-memo-save-retry').click())
      expect(put.status(), '復帰後の再試行').toBe(200)
      await expect(failure).toHaveCount(0)
      await reloadAndOpenPersonalTab(page, scope, todo)
      await expect(personalInput(page)).toHaveValue('通信断でも消えない入力')
    })

    test(`PM-4 ${type}: 取得失敗では入力欄を出さず、再試行で保存済みのメモに戻る`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, '個人メモ取得失敗')
      await seedPersonalMemo(world.admin, scope, todo.id, '上書きされてはいけないメモ')
      const page = await openPage(browser, world.admin, detailPath(scope, todo))
      const restore = await injectFailure(page, 'GET', myMemoApi(scope, todo))
      await openPersonalTab(page, scope, todo)
      await expect(page.getByTestId('personal-memo-load-error')).toBeVisible()
      await expect(personalInput(page)).toHaveCount(0)
      await shot(page, `pm4-${type}-load-error`)
      await restore()
      await page.getByTestId('personal-memo-load-error-retry').click()
      await expect(personalInput(page)).toHaveValue('上書きされてはいけないメモ')
      expect(personalMemoBody(todo.id, world.admin)).toBe('上書きされてはいけないメモ')
    })
  })
}

// ── マイTODO のガント ─────────────────────────────────────────────────

const GANTT_EMPTY = 'ガントバーに表示できる期間のある課題がありません'
const ganttButton = (page: Page) => page.locator('button.rounded-md:has(i.pi-chart-bar)')
const ganttRow = (page: Page, todo: SeedTodo) => page.locator('div.cursor-pointer').filter({ has: page.getByTitle(todo.title, { exact: true }) })

async function openGantt(page: Page): Promise<void> {
  await during(page, 'GET', '/api/v1/todos/gantt', () => ganttButton(page).click())
}

async function selectGanttScope(page: Page, scope: TodoScope): Promise<void> {
  // 切替ボタンと同じ見出し行にある選択欄（画面の他の選択欄と取り違えない）
  await ganttButton(page).locator('xpath=../..').getByRole('combobox').click()
  await during(page, 'GET', `${scope.api}/todos/gantt`, () => page.getByRole('option', { name: scope.name, exact: true }).click())
}

test.describe('3. マイTODO のガント', () => {
  test('GT-1 PERSONAL: 個人の TODO が出て、行クリックで個人の詳細が開く', async ({ browser }) => {
    const todo = await seedTodo(world.admin, null, 'ガント個人', { startDate: day(), dueDate: day() })
    const page = await openPage(browser, world.admin, '/todos')
    await openGantt(page)
    await ganttRow(page, todo).click()
    await expect(page).toHaveURL(`${FE}/todos/${todo.id}`)
    await expect(page.getByText(todo.title, { exact: true }).first()).toBeVisible()
  })

  for (const type of SHARED_SCOPES) {
    test(`GT-2 ${type}: 選ぶと TODO が出て、担当でない TODO もスコープ別の詳細が開く。0件は「課題がありません」`, async ({ browser }) => {
      const scope = scopeOf(type)
      const mine = await seedTodo(world.admin, scope, 'ガント担当', { startDate: day(), dueDate: day(), assignees: [world.admin] })
      const others = await seedTodo(world.member, scope, 'ガント担当外', { startDate: day(), dueDate: day(), assignees: [world.member] })
      const page = await openPage(browser, world.admin, '/todos')
      for (const todo of [mine, others]) {
        await openGantt(page)
        await selectGanttScope(page, scope)
        await expect(ganttRow(page, mine)).toBeVisible()
        await expect(ganttRow(page, others)).toBeVisible()
        if (todo === mine) await shot(page, `gt2-${type}-rows`)
        await ganttRow(page, todo).click()
        await expect(page).toHaveURL(`${FE}${detailPath(scope, todo)}`)
        await expect(page.getByRole('heading', { name: todo.title, exact: true })).toBeVisible()
        await gotoAndHydrate(page, '/todos')
      }

      await openGantt(page)
      await selectGanttScope(page, emptyScopeOf(type))
      await expect(page.getByText(GANTT_EMPTY, { exact: true })).toBeVisible()
      await expect(page.getByTestId('my-todo-gantt-error')).toHaveCount(0)
      await shot(page, `gt2-${type}-empty`)
    })

    test(`GT-3 ${type}: 取得失敗は「課題がありません」と区別され、再試行で出る`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.member, scope, 'ガント取得失敗', { startDate: day(), dueDate: day() })
      const page = await openPage(browser, world.admin, '/todos')
      await openGantt(page)
      const restore = await injectFailure(page, 'GET', `${scope.api}/todos/gantt`)
      await selectGanttScope(page, scope)
      await expect(page.getByTestId('my-todo-gantt-error')).toBeVisible()
      await expect(page.getByText(GANTT_EMPTY, { exact: true })).toHaveCount(0)
      await shot(page, `gt3-${type}-error`)
      await restore()
      await page.getByTestId('my-todo-gantt-error-retry').click()
      await expect(ganttRow(page, todo)).toBeVisible()
      await expect(page.getByTestId('my-todo-gantt-error')).toHaveCount(0)
    })
  }
})

// ── マイTODO の一覧 ───────────────────────────────────────────────────

const myRow = (page: Page, todo: SeedTodo) => page.getByRole('link', { name: todo.title, exact: true })
const myRowCheckbox = (page: Page, todo: SeedTodo) => myRow(page, todo).getByRole('checkbox', { name: '完了状態を切り替え' })
const myRowBadge = (page: Page, todo: SeedTodo) => myRow(page, todo).getByRole('button', { name: 'ステータスラベルを変更' })
const statusApi = (scope: TodoScope | null, todo: SeedTodo) => `${scope ? scope.api : '/api/v1'}/todos/${todo.id}/status`

/** 一覧を開き、完了済みも表示する（この設定は同じブラウザで引き継がれる）。 */
async function gotoMyTodos(page: Page): Promise<void> {
  await during(page, 'GET', '/api/v1/todos/my', () => gotoAndHydrate(page, '/todos'))
  const show = buttonByText(page, '完了を表示')
  await expect(show.or(buttonByText(page, '完了を隠す'))).toBeVisible()
  if (await show.isVisible()) await show.click()
  await expect(buttonByText(page, '完了を隠す')).toBeVisible()
}

/** 再取得を待たずに変わったことを見るため、変更の応答の直後に短い時間で確かめる。 */
const AT_ONCE = { timeout: 2_000 }

test.describe('4. マイTODO の一覧', () => {
  for (const type of ALL_SCOPES) {
    test(`LS-1 ${type}: チェックで完了・解除すると札がすぐ揃い、再読込後も同じ（ラベル無し・SYSTEM・独自ラベル）`, async ({ browser }) => {
      const scope = scopeOrNull(type)
      const custom = await seedLabel(world.admin, scope, '確認待ち', 'IN_PROGRESS')
      const options = { assignees: [world.admin], dueDate: day() }
      const rows = [
        { todo: await seedTodo(world.admin, scope, 'ラベル無し', options), before: '未着手' },
        { todo: await seedTodo(world.admin, scope, '既定ラベル', { ...options, labelId: SYSTEM_IN_PROGRESS_ID }), before: '着手中' },
        { todo: await seedTodo(world.admin, scope, '独自ラベル', { ...options, labelId: custom.id }), before: custom.name },
      ]
      const page = await openPage(browser, world.admin, '/todos')
      await gotoMyTodos(page)
      for (const { todo, before } of rows) {
        await expect(myRowBadge(page, todo)).toHaveText(before)
        const response = await during(page, 'PATCH', statusApi(scope, todo), () => myRowCheckbox(page, todo).click())
        expect(response.status(), '完了にする').toBe(200)
        await expect(myRowBadge(page, todo)).toHaveText('完了', AT_ONCE)
        await expect(myRowCheckbox(page, todo)).toBeChecked()
      }
      await shot(page, `ls1-${type}-completed`)

      await gotoMyTodos(page)
      for (const { todo } of rows) {
        await expect(myRowBadge(page, todo), '再読込後の札').toHaveText('完了')
        await expect(myRowCheckbox(page, todo)).toBeChecked()
        expect(todoRow(todo.id)).toBe('COMPLETED/NULL')
        const response = await during(page, 'PATCH', statusApi(scope, todo), () => myRowCheckbox(page, todo).click())
        expect(response.status(), '完了を解除する').toBe(200)
        await expect(myRowBadge(page, todo)).toHaveText('未着手', AT_ONCE)
        await expect(myRowCheckbox(page, todo)).not.toBeChecked()
      }

      await gotoMyTodos(page)
      for (const { todo } of rows) {
        await expect(myRowBadge(page, todo), '解除して再読込した後の札').toHaveText('未着手')
        await expect(myRowCheckbox(page, todo)).not.toBeChecked()
        expect(todoRow(todo.id)).toBe('OPEN/NULL')
      }
    })

    test(`LS-2 ${type}: 札からラベルを選ぶとすぐ変わり、再読込後も残る。ラベル取得の失敗は「ありません」と区別する`, async ({ browser }) => {
      const scope = scopeOrNull(type)
      const custom = await seedLabel(world.admin, scope, '相手待ち', 'IN_PROGRESS')
      const todo = await seedTodo(world.admin, scope, 'ラベル変更', { assignees: [world.admin], dueDate: day() })
      const labelsApi = scope ? `${scope.api}/todo-status-labels` : '/api/v1/users/me/todo-status-labels'
      const page = await openPage(browser, world.admin, '/todos')
      await gotoMyTodos(page)

      const popover = page.locator('.p-popover').filter({ hasText: 'ステータスを変更' })
      const restore = await injectFailure(page, 'GET', labelsApi)
      await during(page, 'GET', labelsApi, () => myRowBadge(page, todo).click())
      await expect(popover.getByTestId('todo-label-load-error')).toBeVisible()
      await expect(popover.getByText('ラベルがありません', { exact: true })).toHaveCount(0)
      await restore()
      await popover.getByTestId('todo-label-load-error-retry').click()

      for (const name of ['未着手', '着手中', '完了', custom.name]) await expect(buttonByText(popover, name)).toBeVisible()
      await shot(page, `ls2-${type}-popover`, false)
      const response = await during(page, 'PATCH', statusApi(scope, todo), () => buttonByText(popover, custom.name).click())
      expect(response.status(), 'ラベルの変更').toBe(200)
      await expect(myRowBadge(page, todo)).toHaveText(custom.name, AT_ONCE)
      await expect(popover).toHaveCount(0)

      await gotoMyTodos(page)
      await expect(myRowBadge(page, todo)).toHaveText(custom.name)
      expect(todoRow(todo.id)).toBe(`IN_PROGRESS/${custom.id}`)
    })
  }

  test('LS-3: 一覧の取得失敗を「すべて完了」と見せず、再試行で一覧に戻る', async ({ browser }) => {
    const todo = await seedTodo(world.admin, null, '一覧取得失敗', { dueDate: day() })
    const page = await openPage(browser, world.admin, '/settings')
    const restore = await injectFailure(page, 'GET', '/api/v1/todos/my')
    await gotoAndHydrate(page, '/todos')
    await expect(page.getByTestId('my-todo-load-error')).toBeVisible()
    await expect(page.getByText(ALL_DONE, { exact: true })).toHaveCount(0)
    await shot(page, 'ls3-load-error')
    await restore()
    await page.getByTestId('my-todo-load-error-retry').click()
    await expect(myRow(page, todo)).toBeVisible()
  })
})

// ── 一括完了・ダッシュボード ──────────────────────────────────────────

const tableRow = (page: Page, todo: SeedTodo) => page.locator('tr').filter({ has: page.getByTestId(`team-todo-row-${todo.id}`) })
/** 一覧表の「ステータス」列（選択・題名の次）。 */
const tableStatus = (page: Page, todo: SeedTodo) => tableRow(page, todo).getByRole('cell').nth(2)

for (const type of SHARED_SCOPES) {
  test(`5. BK-1 ${type}: 一覧表の一括完了で、ラベル付き TODO の札が再読込後も「完了」になる`, async ({ browser }) => {
    const scope = scopeOf(type)
    const custom = await seedLabel(world.admin, scope, '一括確認中', 'IN_PROGRESS')
    const labeled = await seedTodo(world.admin, scope, '一括ラベル付き', { labelId: custom.id })
    const plain = await seedTodo(world.admin, scope, '一括ラベル無し')
    const untouched = await seedTodo(world.admin, scope, '一括対象外', { labelId: custom.id })
    const page = await openPage(browser, world.admin, `${scope.page}/todos`)
    await expect(tableStatus(page, labeled)).toHaveText(custom.name)
    for (const todo of [labeled, plain]) await tableRow(page, todo).getByRole('checkbox').click()
    await expect(page.getByTestId('todo-bulk-count')).toHaveText('2件選択中')
    const response = await during(page, 'PATCH', `${scope.api}/todos/bulk-status`, () => page.getByTestId('todo-bulk-complete').click())
    expect(response.status(), '一括完了').toBe(200)
    for (const todo of [labeled, plain]) await expect(tableStatus(page, todo)).toHaveText('完了')

    await gotoAndHydrate(page, `${scope.page}/todos`)
    for (const todo of [labeled, plain]) {
      await expect(tableStatus(page, todo), '再読込後の札').toHaveText('完了')
      expect(todoRow(todo.id)).toBe('COMPLETED/NULL')
    }
    await expect(tableStatus(page, untouched), '選んでいない TODO は変わらない').toHaveText(custom.name)
    await shot(page, `bk1-${type}-completed`)
  })
}

test.describe('5. ダッシュボードの完了ボタン', () => {
  /** 個人・チーム・組織の、独自ラベル付きで member が担当する TODO。 */
  async function seedLabeled(name: string, dueDate: string): Promise<Array<{ scope: TodoScope | null; todo: SeedTodo; label: SeedLabel }>> {
    const rows = []
    for (const type of ALL_SCOPES) {
      const scope = scopeOrNull(type)
      // チーム・組織のラベルは管理者だけが作れる
      const owner = scope ? world.admin : world.member
      const label = await seedLabel(owner, scope, '進行中札', 'IN_PROGRESS')
      const todo = await seedTodo(owner, scope, `${name}${JA[type]}`, { assignees: [world.member], dueDate, labelId: label.id })
      rows.push({ scope, todo, label })
    }
    return rows
  }

  /** 完了後の札を、マイTODO とチーム・組織の一覧表の両方で確かめる。 */
  async function expectCompletedEverywhere(page: Page, rows: Awaited<ReturnType<typeof seedLabeled>>): Promise<void> {
    await gotoMyTodos(page)
    for (const { todo } of rows) {
      await expect(myRowBadge(page, todo)).toHaveText('完了')
      expect(todoRow(todo.id)).toBe('COMPLETED/NULL')
    }
    for (const { scope, todo } of rows) {
      if (!scope) continue
      await gotoAndHydrate(page, `${scope.page}/todos`)
      await expect(tableStatus(page, todo)).toHaveText('完了')
    }
  }

  test('DB-1: 「今やること」の期限切れ TODO を完了にすると、再読込後に消えて札が「完了」になる', async ({ browser }) => {
    const rows = await seedLabeled('司令塔', day(-3))
    const control = await seedTodo(world.member, null, '司令塔に残る', { dueDate: day(-3) })
    const page = await openPage(browser, world.member, '/dashboard')
    const item = (todo: SeedTodo) => page.getByTestId(`command-center-item-TODO-${todo.id}`)
    for (const { todo } of rows) {
      const response = await during(page, 'PATCH', `/api/v1/todos/${todo.id}/toggle`, () => item(todo).getByRole('checkbox').click())
      expect(response.status(), '完了にする').toBe(200)
      await expect(item(todo)).toHaveCount(0)
    }
    await gotoAndHydrate(page, '/dashboard')
    await expect(item(control)).toBeVisible()
    for (const { todo } of rows) await expect(item(todo)).toHaveCount(0)
    await shot(page, 'db1-command-center')
    await expectCompletedEverywhere(page, rows)
  })

  test('DB-2: 「やること」の TODO ウィジェットで完了にすると、再読込後に消えて札が「完了」になる', async ({ browser }) => {
    const rows = await seedLabeled('ウィジェット', day())
    const control = await seedTodo(world.member, null, 'ウィジェットに残る', { dueDate: day() })
    const page = await openPage(browser, world.member, '/dashboard')
    const card = (todo: SeedTodo) =>
      page.locator('#personal-dashboard-section-todo div.cursor-pointer:has(input[type="checkbox"])').filter({ hasText: todo.title })
    /** 「やること」を開く。前回の開閉を画面が復元するので、閉じているときだけ押す。 */
    const openSection = async () => {
      const button = page.locator('#personal-dashboard-section-button-todo')
      await expect(async () => {
        if ((await button.getAttribute('aria-expanded', { timeout: 5_000 })) !== 'true') await button.click()
        await expect(card(control)).toBeVisible({ timeout: 10_000 })
      }).toPass({ timeout: 60_000 })
    }
    await openSection()
    for (const { todo } of rows) {
      const response = await during(page, 'PATCH', `/api/v1/todos/${todo.id}/toggle`, () => card(todo).getByRole('checkbox').click())
      expect(response.status(), '完了にする').toBe(200)
      await expect(card(todo)).toHaveCount(0)
    }
    await gotoAndHydrate(page, '/dashboard')
    await openSection()
    for (const { todo } of rows) await expect(card(todo)).toHaveCount(0)
    await shot(page, 'db2-widget')
    await expectCompletedEverywhere(page, rows)
  })
})

// ── ロール横断 ────────────────────────────────────────────────────────

test.describe('6. ロール横断', () => {
  for (const type of SHARED_SCOPES) {
    test(`RL-1 ${type}: 編集・削除は自分の共有メモにだけ出る（ADMIN・MEMBER の両方から見る）`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, 'ロール共有メモ')
      await seedSharedMemo(world.admin, scope, todo.id, '管理者のメモ')
      const memberPage = await openPage(browser, world.member, detailPath(scope, todo))
      await openSharedTab(memberPage, scope, todo)
      await postSharedMemo(memberPage, scope, todo, 'メンバーのメモ')

      const adminPage = await openPage(browser, world.admin, detailPath(scope, todo))
      await openSharedTab(adminPage, scope, todo)
      for (const [page, own, other] of [
        [memberPage, 'メンバーのメモ', '管理者のメモ'],
        [adminPage, '管理者のメモ', 'メンバーのメモ'],
      ] as const) {
        await expect(cardButton(memoCard(page, own), '編集')).toBeVisible()
        await expect(cardButton(memoCard(page, own), '削除')).toBeVisible()
        await expect(cardButton(memoCard(page, other), '引用して返信')).toBeVisible()
        await expect(cardButton(memoCard(page, other), '編集')).toHaveCount(0)
        await expect(cardButton(memoCard(page, other), '削除')).toHaveCount(0)
      }
      await shot(memberPage, `rl1-${type}-member`)
    })

    test(`RL-2 ${type}: 個人メモは本人にしか見えず、互いに上書きしない`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, 'ロール個人メモ', { assignees: [world.member] })
      const secret = '管理者だけの秘密のメモ'
      await seedPersonalMemo(world.admin, scope, todo.id, secret)
      const memberPage = await openPage(browser, world.member, detailPath(scope, todo))
      const response = await openPersonalTab(memberPage, scope, todo)
      expect(await response.text(), '応答にも他人のメモを含めない').not.toContain(secret)
      await expect(personalInput(memberPage)).toHaveValue('')
      await shot(memberPage, `rl2-${type}-member`)
      const put = await during(memberPage, 'PUT', myMemoApi(scope, todo), () => personalInput(memberPage).fill('メンバー自身のメモ'))
      expect(put.status()).toBe(200)

      const adminPage = await openPage(browser, world.admin, detailPath(scope, todo))
      await openPersonalTab(adminPage, scope, todo)
      await expect(personalInput(adminPage)).toHaveValue(secret)
      await reloadAndOpenPersonalTab(memberPage, scope, todo)
      await expect(personalInput(memberPage)).toHaveValue('メンバー自身のメモ')
    })

    test(`RL-3 ${type}: 他テナントの利用者は、URL を直接開いても一覧からもデータに届かない`, async ({ browser }) => {
      const scope = scopeOf(type)
      const todo = await seedTodo(world.admin, scope, '他テナント', { assignees: [world.admin], startDate: day(), dueDate: day() })
      await seedSharedMemo(world.admin, scope, todo.id, '部外者に見せないメモ')
      const page = await openPage(browser, world.outsider, detailPath(scope, todo))
      const expectNoLeak = async () => {
        const text = await page.locator('body').innerText()
        expect(text).not.toContain(todo.title)
        expect(text).not.toContain('部外者に見せないメモ')
      }

      // スコープ別の詳細・一覧表: 共通の「見つかりません」
      for (const pathname of [detailPath(scope, todo), `${scope.page}/todos`]) {
        await gotoAndHydrate(page, pathname)
        await expect(page.getByTestId('scope-not-found')).toContainText('見つかりません')
        await expect(page.getByTestId('scope-not-found')).toContainText('お探しのページは表示できません。')
        await expect(page.getByTestId('shared-memo-input')).toHaveCount(0)
        await expectNoLeak()
      }
      await shot(page, `rl3-${type}-scope-not-found`)

      // 個人用の詳細 URL: 404 で、失敗の通知が出る
      const personal = await during(page, 'GET', `/api/v1/todos/${todo.id}`, () => gotoAndHydrate(page, `/todos/${todo.id}`))
      expect(personal.status()).toBe(404)
      const toast = page.locator('.p-toast-message').first()
      await expect(toast).toBeVisible()
      test.info().annotations.push({ type: `${type} /todos/{id} の文言`, description: await toast.innerText() })
      await expectNoLeak()
      await shot(page, `rl3-${type}-personal-url`)

      // 自分の一覧にも、ガントの選択肢にも出ない
      await gotoMyTodos(page)
      await expect(myRow(page, todo)).toHaveCount(0)
      await openGantt(page)
      await expect(page.getByText(GANTT_EMPTY, { exact: true })).toBeVisible()
      await expect(ganttButton(page).locator('xpath=../..').getByRole('combobox')).toHaveCount(0)
      await expectNoLeak()
    })
  }
})
