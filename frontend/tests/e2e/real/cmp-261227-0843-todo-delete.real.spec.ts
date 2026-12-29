/**
 * マイTODO の一覧の削除ボタン — 実機 E2E（CMP-261227-0843）
 *
 * 実 BE・実 DB・実ブラウザで、ホバーの無いタッチ端末と PC の両方について確かめる。対象の操作は必ず画面から行う。
 * API・SQL は前提データの作成・後始末と、保存結果の DB 照合だけに使う。
 *
 * 実行（使い捨ての DB を使うこと）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> \
 *   N1P1_MYSQL_CONTAINER=<MySQL コンテナ> N1P1_VALKEY_CONTAINER=<Valkey コンテナ> \
 *   SHOT_DIR=<リポジトリ外の保存先> npx playwright test --config=playwright-cmp261227-0843.config.ts
 */
import path from 'node:path'
import { expect, test, type Browser, type BrowserContext, type Locator, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { API, FE, gotoAndHydrate, sql, type Actor } from './helpers/n1p1-world'
import { buildWorld, day, seedTodo, teardownWorld, type SeedTodo, type World } from './helpers/cmp261227-0056-world'

type Device = 'touch' | 'pc'
const DEVICE = {
  touch: { viewport: { width: 390, height: 844 }, hasTouch: true, isMobile: true },
  pc: { viewport: { width: 1280, height: 900 } },
}
const TAP_TARGET = 44

let world: World
/** ログインは1人・1端末につき1回にして、テストごとに新しいタブを開く（ログインの回数制限に当てない）。 */
const contexts = new Map<string, BrowserContext>()
let opened: Page[] = []
/** 5xx・未捕捉の例外・検証用以外の BE への要求。 */
let problems: string[] = []
/** 画面が送った TODO の削除の要求。 */
let deletes: string[] = []

async function openMyTodos(browser: Browser, actor: Actor, device: Device): Promise<Page> {
  const key = `${device}:${actor.email}`
  let context = contexts.get(key)
  if (!context) {
    context = await browser.newContext({
      baseURL: FE, storageState: { cookies: [], origins: [] }, locale: 'ja-JP', timezoneId: 'Asia/Tokyo', ...DEVICE[device],
    })
    contexts.set(key, context)
    const login = await context.newPage()
    await login.goto(`${FE}/robots.txt`)
    await loginViaApi(login, actor, { apiBaseUrl: API, deferNavigation: true })
    // ログイン状態の復元は次の遷移で行われる。以後のタブは同じ保存領域を使う
    await login.goto(`${FE}/robots.txt`)
    await login.close()
  }
  const page = await context.newPage()
  opened.push(page)
  page.on('pageerror', error => problems.push(`pageerror ${error.message}`))
  page.on('response', (response) => {
    if (response.status() >= 500) problems.push(`${response.status()} ${response.request().method()} ${response.url()}`)
  })
  page.on('request', (request) => {
    const url = new URL(request.url())
    if (!url.pathname.startsWith('/api/v1/')) return
    if (![new URL(API).origin, new URL(FE).origin].includes(url.origin)) problems.push(`想定外の接続先 ${request.url()}`)
    if (request.method() === 'DELETE' && url.pathname.includes('/todos/')) deletes.push(url.pathname)
  })
  await loadMyTodos(page)
  return page
}

/** 一覧を（再）読込し、取得の応答まで待つ。 */
async function loadMyTodos(page: Page): Promise<void> {
  await during(page, 'GET', '/api/v1/todos/my', 200, () => gotoAndHydrate(page, '/todos'))
}

/** 操作し、その操作で画面が送った要求の応答を確かめる。 */
async function during(page: Page, method: string, pathname: string, status: number, action: () => Promise<unknown>): Promise<void> {
  const [response] = await Promise.all([
    page.waitForResponse(r => r.request().method() === method && new URL(r.url()).pathname === pathname, { timeout: 60_000 }),
    action(),
  ])
  expect(response.status(), `${method} ${pathname}`).toBe(status)
}

async function shot(page: Page, name: string): Promise<void> {
  if (process.env.SHOT_DIR) await page.screenshot({ path: path.join(process.env.SHOT_DIR, `${name}.png`) })
}

const myRow = (page: Page, todo: SeedTodo) => page.getByRole('link', { name: todo.title, exact: true })
const deleteButton = (page: Page, todo: SeedTodo) => page.getByTestId(`todo-delete-${todo.id}`)
const undoButton = (page: Page) => page.getByTestId('undo-toast-button')
const personalApi = (todo: SeedTodo) => `/api/v1/todos/${todo.id}`
const seedPersonal = (name: string, owner = world.admin) => seedTodo(owner, null, name, { dueDate: day() })
const isDeleted = (todo: SeedTodo): boolean => sql(`SELECT deleted_at IS NOT NULL FROM todos WHERE id=${todo.id};`) === '1'

/** 祖先まで掛け合わせた、実際の不透明度。 */
const effectiveOpacity = (target: Locator): Promise<number> => target.evaluate((element) => {
  let opacity = 1
  for (let node: Element | null = element; node; node = node.parentElement) opacity *= Number(getComputedStyle(node).opacity)
  return opacity
})

async function expectNoOverflow(page: Page): Promise<void> {
  const { scrollWidth, clientWidth } = await page.evaluate(() => {
    const { scrollWidth, clientWidth } = document.documentElement
    return { scrollWidth, clientWidth }
  })
  expect(scrollWidth, 'ページの横幅').toBeLessThanOrEqual(clientWidth)
}

test.beforeAll(async () => {
  test.setTimeout(300_000)
  world = await buildWorld()
})
test.beforeEach(() => {
  opened = []
  problems = []
  deletes = []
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

test.describe('タッチ端末（390px・ホバー無し）', () => {
  test('D-1: 削除ボタンが見えていて 44px 四方あり、タップで消え、元に戻すと再読込後も残る', async ({ browser }) => {
    const todo = await seedPersonal('タッチで削除して戻す')
    const long = await seedPersonal(`長い題名の${'とても長い題名'.repeat(8)}`)
    const page = await openMyTodos(browser, world.admin, 'touch')
    expect(await page.evaluate(() => matchMedia('(hover: none)').matches), 'ホバーの無い端末').toBe(true)

    for (const item of [todo, long]) {
      const button = deleteButton(page, item)
      await expect(button).toBeVisible()
      await button.scrollIntoViewIfNeeded()
      await expect.poll(() => effectiveOpacity(button), { message: '実際の不透明度' }).toBe(1)
      const [box, card] = [(await button.boundingBox())!, (await myRow(page, item).boundingBox())!]
      expect(box.width, '操作領域の幅').toBeGreaterThanOrEqual(TAP_TARGET)
      expect(box.height, '操作領域の高さ').toBeGreaterThanOrEqual(TAP_TARGET)
      expect(box.x, '左端').toBeGreaterThanOrEqual(card.x)
      expect(box.x + box.width, '行の右端に収まる').toBeLessThanOrEqual(card.x + card.width)
      expect(box.y, '行の上端に収まる').toBeGreaterThanOrEqual(card.y)
      expect(box.y + box.height, '行の下端に収まる').toBeLessThanOrEqual(card.y + card.height)
      expect(card.x + card.width, '画面の右端に収まる').toBeLessThanOrEqual(DEVICE.touch.viewport.width)
    }
    await expectNoOverflow(page)
    await shot(page, 'd1-touch-before')

    await during(page, 'DELETE', personalApi(todo), 204, () => deleteButton(page, todo).tap())
    await expect(myRow(page, todo)).toHaveCount(0)
    await expect(undoButton(page)).toBeVisible()
    await expect(page.locator('.p-toast-message').filter({ hasText: todo.title }), '消した TODO の題名が通知に出る').toBeVisible()
    expect(isDeleted(todo), '削除後の deleted_at').toBe(true)
    await shot(page, 'd1-touch-undo')

    await during(page, 'POST', `${personalApi(todo)}/restore`, 200, () => undoButton(page).tap())
    await expect(myRow(page, todo)).toBeVisible()
    expect(isDeleted(todo), '元に戻した後の deleted_at').toBe(false)
    await loadMyTodos(page)
    await expect(myRow(page, todo), '再読込後').toBeVisible()
    expect(deletes).toEqual([personalApi(todo)])
  })

  test('D-2: 行の右側の、削除ボタン以外をタップしても削除されず、詳細へ移る', async ({ browser }) => {
    const todo = await seedPersonal('ボタン以外をタップ')
    const page = await openMyTodos(browser, world.admin, 'touch')
    const priority = () => myRow(page, todo).getByText('中', { exact: true })
    const size = (await priority().boundingBox())!
    const spots: [string, () => Promise<void>][] = [
      ['優先度の札の中央', () => priority().tap()],
      ['優先度の札の右端', () => priority().tap({ position: { x: size.width - 1, y: size.height / 2 } })],
      ['題名', () => myRow(page, todo).getByText(todo.title, { exact: true }).tap()],
    ]
    for (const [name, tap] of spots) {
      await tap()
      await expect(page, `${name}のタップ`).toHaveURL(`${FE}/todos/${todo.id}`)
      await loadMyTodos(page)
      await expect(myRow(page, todo), `${name}のタップの後`).toBeVisible()
    }
    expect(deletes, '削除の要求').toEqual([])
    expect(isDeleted(todo)).toBe(false)
  })

  test('D-3: 元に戻さなければ、再読込後も消えたまま', async ({ browser }) => {
    const [todo, kept] = [await seedPersonal('消したまま'), await seedPersonal('残す')]
    const page = await openMyTodos(browser, world.admin, 'touch')
    await during(page, 'DELETE', personalApi(todo), 204, () => deleteButton(page, todo).tap())
    await expect(undoButton(page)).toBeVisible()
    await expect(undoButton(page), '通知は自然に消える').toHaveCount(0)
    await loadMyTodos(page)
    await expect(myRow(page, kept)).toBeVisible()
    await expect(myRow(page, todo)).toHaveCount(0)
    expect([isDeleted(todo), isDeleted(kept)]).toEqual([true, false])
  })
})

test.describe('復元を妨げる操作（タッチ端末）', () => {
  test('D-7: 通信が切れて元に戻せなくても、つながればやり直せる', async ({ browser }) => {
    const todo = await seedPersonal('圏外で元に戻す')
    const page = await openMyTodos(browser, world.admin, 'touch')
    await during(page, 'DELETE', personalApi(todo), 204, () => deleteButton(page, todo).tap())
    await page.context().setOffline(true)
    try {
      await undoButton(page).tap()
      const failed = page.locator('.p-toast-message').filter({ hasText: '元に戻せませんでした' })
      await expect(failed).toContainText(todo.title)
      expect(isDeleted(todo)).toBe(true)
      await page.context().setOffline(false)
      await during(page, 'POST', `${personalApi(todo)}/restore`, 200, () => failed.getByTestId('undo-toast-button').tap())
    }
    finally {
      await page.context().setOffline(false)
    }
    await loadMyTodos(page)
    await expect(myRow(page, todo)).toBeVisible()
    expect(isDeleted(todo)).toBe(false)
  })

  test('D-7b: 削除と復元の応答だけが失われても、押し直せば実際の状態に揃う', async ({ browser }) => {
    const todo = await seedPersonal('応答だけ失う')
    const page = await openMyTodos(browser, world.admin, 'touch')
    /** 次の1回だけ、BE には届けて応答を捨てる。 */
    const loseResponse = (url: string) => page.route(`**${url}`, async (route) => {
      await route.fetch()
      await route.abort()
    }, { times: 1 })

    await loseResponse(personalApi(todo))
    await deleteButton(page, todo).tap()
    await expect(page.locator('.p-toast-message').filter({ hasText: '削除に失敗しました' })).toBeVisible()
    expect(isDeleted(todo), '画面では失敗でも、BE では消えている').toBe(true)
    await during(page, 'DELETE', personalApi(todo), 404, () => deleteButton(page, todo).tap())
    await expect(myRow(page, todo)).toHaveCount(0)

    await loseResponse(`${personalApi(todo)}/restore`)
    await undoButton(page).tap()
    const failed = page.locator('.p-toast-message').filter({ hasText: '元に戻せませんでした' })
    await expect(failed).toBeVisible()
    expect(isDeleted(todo), '画面では失敗でも、BE では戻っている').toBe(false)
    await during(page, 'POST', `${personalApi(todo)}/restore`, 404, () => failed.getByTestId('undo-toast-button').tap())
    await expect(myRow(page, todo)).toBeVisible()
    await expect(page.locator('.p-toast-message').filter({ hasText: 'TODOを元に戻しました' })).toBeVisible()
    await expect(failed).toHaveCount(0)
  })

  test('D-8: 削除ボタンと「元に戻す」を連打しても、要求は1回ずつで、失敗の通知は出ない', async ({ browser }) => {
    const todo = await seedPersonal('連打')
    const page = await openMyTodos(browser, world.admin, 'touch')
    const restores: string[] = []
    page.on('request', (request) => {
      if (request.method() === 'POST' && request.url().endsWith('/restore')) restores.push(request.url())
    })
    await page.route(`**${personalApi(todo)}`, async (route) => {
      await new Promise(resolve => setTimeout(resolve, 1_000))
      await route.continue()
    })
    const twice = (button: Locator) => button.evaluate(async (element: HTMLElement) => {
      element.click()
      await new Promise(resolve => setTimeout(resolve, 60))
      element.click()
    })
    await during(page, 'DELETE', personalApi(todo), 204, () => twice(deleteButton(page, todo)))
    await during(page, 'POST', `${personalApi(todo)}/restore`, 200, () => twice(undoButton(page)))
    await expect(myRow(page, todo)).toBeVisible()
    await expect(page.locator('.p-toast-message-error')).toHaveCount(0)
    expect([deletes.length, restores.length]).toEqual([1, 1])
    expect(isDeleted(todo)).toBe(false)
  })
})

test.describe('PC', () => {
  test('D-4a: ホバー前から見えていて、押すと削除できる', async ({ browser }) => {
    const todo = await seedPersonal('PCで削除')
    const page = await openMyTodos(browser, world.admin, 'pc')
    await page.mouse.move(0, 0)
    const button = deleteButton(page, todo)
    await expect(button).toBeVisible()
    expect(await myRow(page, todo).evaluate(row => row.matches(':hover')), 'ホバーしていない').toBe(false)
    await expect.poll(() => effectiveOpacity(button), { message: '実際の不透明度' }).toBe(1)
    await shot(page, 'd4-pc-before-hover')
    await during(page, 'DELETE', personalApi(todo), 204, () => button.click())
    await expect(myRow(page, todo)).toHaveCount(0)
    await expect(page).toHaveURL(`${FE}/todos`)
    expect(isDeleted(todo)).toBe(true)
  })

  test('D-6: 4列に並ぶ狭いカードでも、札・担当者・削除ボタンが重ならず、カードからはみ出さない', async ({ browser }) => {
    const todos = [
      await seedTodo(world.admin, null, '期限切れの用事', { dueDate: day(-1) }),
      await seedPersonal('今日の用事'),
    ]
    const page = await openMyTodos(browser, world.admin, 'pc')
    for (const todo of todos) {
      const row = myRow(page, todo)
      const parts: [string, Locator][] = [
        ['状態の札', row.getByRole('button', { name: 'ステータスラベルを変更' })],
        ['優先度の札', row.getByText('中', { exact: true })],
        ['担当者', row.getByText(world.admin.nickname)],
        ['削除ボタン', deleteButton(page, todo)],
      ]
      const card = (await row.boundingBox())!
      const boxes = await Promise.all(parts.map(async ([name, part]) => ({ name, ...(await part.boundingBox())! })))
      for (const [i, a] of boxes.entries()) {
        expect(a.x + a.width, `${a.name}がカードに収まる`).toBeLessThanOrEqual(card.x + card.width)
        for (const b of boxes.slice(i + 1)) {
          const apart = a.x + a.width <= b.x || b.x + b.width <= a.x || a.y + a.height <= b.y || b.y + b.height <= a.y
          expect(apart, `${a.name}と${b.name}が重ならない`).toBe(true)
        }
      }
    }
    await shot(page, 'd6-pc-narrow')
  })

  for (const key of ['Enter', 'Space']) {
    test(`D-4b ${key}: フォーカス中の削除ボタン・チェックボックス・札は本来の動きをし、詳細へ移らない。行自身では詳細へ移る`, async ({ browser }) => {
      const todo = await seedPersonal(`キー操作${key}`)
      const page = await openMyTodos(browser, world.admin, 'pc')
      const row = myRow(page, todo)
      const checkbox = row.getByRole('checkbox', { name: '完了状態を切り替え' })
      const badge = row.getByRole('button', { name: 'ステータスラベルを変更' })

      await row.focus()
      await page.keyboard.press(key)
      await expect(page, '行自身').toHaveURL(`${FE}/todos/${todo.id}`)
      await loadMyTodos(page)

      await badge.focus()
      await page.keyboard.press(key)
      await expect(page.locator('.p-popover').filter({ hasText: 'ステータスを変更' }), '札').toBeVisible()
      await expect(page).toHaveURL(`${FE}/todos`)
      await loadMyTodos(page)

      await checkbox.focus()
      if (key === 'Space') {
        await during(page, 'PATCH', `${personalApi(todo)}/status`, 200, () => page.keyboard.press(key))
        // 完了した行は一覧から隠れるので、完了も表示して削除へ進む
        const show = page.getByRole('button', { name: '完了を表示' })
        await expect(show).toBeVisible()
        await show.click()
        await expect(checkbox).toBeChecked()
      }
      else {
        // チェックボックスの Enter には本来の動きが無い
        await page.keyboard.press(key)
        await expect(checkbox).not.toBeChecked()
      }
      await expect(page).toHaveURL(`${FE}/todos`)

      await badge.focus()
      await page.keyboard.press('Tab')
      const button = deleteButton(page, todo)
      await expect(button, 'Tab で届く').toBeFocused()
      await expect.poll(() => button.evaluate(element => getComputedStyle(element).boxShadow), { message: 'フォーカスの輪' }).toMatch(/0px 0px 0px 2px/)
      await shot(page, `d4-pc-focus-${key}`)
      await during(page, 'DELETE', personalApi(todo), 204, () => page.keyboard.press(key))
      await expect(row).toHaveCount(0)
      await expect(undoButton(page)).toBeVisible()
      await expect(page).toHaveURL(`${FE}/todos`)
      expect(deletes).toEqual([personalApi(todo)])
      expect(isDeleted(todo)).toBe(true)
    })
  }
})

test.describe('ロール横断', () => {
  for (const role of ['ADMIN', 'MEMBER'] as const) {
    for (const device of ['touch', 'pc'] as const) {
      test(`D-5 ${role}・${device}: チーム・組織の TODO の行には削除ボタンが無い`, async ({ browser }) => {
        const actor = role === 'ADMIN' ? world.admin : world.member
        const options = { assignees: [actor], dueDate: day() }
        const personal = await seedPersonal('個人の行', actor)
        const shared = [await seedTodo(world.admin, world.team, 'チームの行', options), await seedTodo(world.admin, world.org, '組織の行', options)]
        const page = await openMyTodos(browser, actor, device)
        await expect(deleteButton(page, personal), '個人の行にはある').toBeVisible()
        for (const todo of shared) {
          await expect(myRow(page, todo)).toBeVisible()
          await expect(deleteButton(page, todo)).toHaveCount(0)
          await expect(myRow(page, todo).getByRole('button', { name: 'このTODOを削除' })).toHaveCount(0)
        }
        await shot(page, `d5-${role}-${device}`)
      })
    }
  }
})
