/**
 * 実機E2E（実 BE・モックなし）: 組織チャットのスマホ表示（CMP-261227-1958）
 *
 * 768px 未満は「一覧 ⇄ 会話」の1列、768px 以上は2列。画面が枠外に切れず、読み書きできることを確かめる。
 * 前提: 開発用 seed の組織 s-c6151c64（ADMIN は e2e-dummy-1）。一般メンバー2名とチャンネルはこの spec が
 * API で用意し、終わったら除名・削除する（除名・削除とも、BE では論理削除や履歴として残る）。
 *
 * 実行: BASE_URL=http://localhost:3105 API_BASE_URL=http://localhost:8105 \
 *   npx playwright test tests/e2e/real/cmp-261227-1958-org-chat-mobile.real.spec.ts \
 *   --config playwright-real.config.ts --project chromium-real --trace off
 */
import { expect, request as playwrightRequest, test, type APIRequestContext, type Locator, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

const API = `${process.env.API_BASE_URL ?? 'http://localhost:8080'}/api/v1`
const PASSWORD = 'TestPass2026!'
const ORG_SLUG = 's-c6151c64'
const CHAT_PATH = `/organizations/${ORG_SLUG}/chat`
const MEMBER_ROLE_ID = 4
const account = (name: string) => `e2e-${name}@test.mannschaft.local`
const ADMIN = account('dummy-1')
/** 参加チャンネルがある一般メンバー（ADMIN の DM 相手も兼ねる） */
const MEMBER = account('dummy-3')
/** どのチャンネルにも参加していない一般メンバー */
const MEMBER_WITHOUT_CHANNEL = account('dummy-4')

const TEXT = {
  back: 'チャンネル一覧に戻る',
  noChannels: 'まだチャンネルがありません',
  createChannel: 'チャンネルを作成',
  selectChannel: 'チャンネルを選択してください',
  dialog: '新しい会話を始める',
  permissionGuide: 'メンバーの権限を初期設定',
}
/** 位置の検査は、1回の実行で切れている部品をすべて出すために続行する */
const softExpect = expect.configure({ soft: true, timeout: 3_000 })
const PHONE = { isMobile: true, hasTouch: true, deviceScaleFactor: 2 }

type Channel = { id: number, name: string, longBody: string, postId: number }
type User = { id: number, name: string }

// 押せない部品があるときは、テスト全体の制限時間を待たずに落とす
test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 15_000 })
test.setTimeout(240_000)

/** 前提データの用意から後始末まで使う ADMIN の API 接続（ログインは1分10回までなので使い回す） */
let admin: APIRequestContext
let channel: Channel
let partner: User
let memberIds: number[] = []
/** このspec が作ったチャンネル（画面から作った分も含む） */
let createdChannelIds: number[] = []

// ---------- API での前提データ ----------

async function apiAs(email: string): Promise<APIRequestContext> {
  const api = await playwrightRequest.newContext()
  const res = await api.post(`${API}/auth/login`, { data: { email, password: PASSWORD } })
  expect(res.status(), `ログイン ${email}`).toBe(200)
  return api
}

async function postData<T>(api: APIRequestContext, path: string, data: object): Promise<T> {
  const res = await api.post(`${API}${path}`, { data })
  expect(res.status(), `POST ${path}: ${await res.text()}`).toBe(201)
  return ((await res.json()) as { data: T }).data
}

/** 投稿が1件ある組織チャンネルを作る。ADMIN と一般メンバーが参加している。 */
async function createChannelWithPost(prefix: string, body: string): Promise<Channel> {
  const org = (await (await admin.get(`${API}/organizations/${ORG_SLUG}`)).json()) as { data: { numericId: number } }
  const name = `${prefix} ${Date.now()}`
  const { id } = await postData<{ id: number }>(admin, '/chat/channels', {
    channelType: 'ORG_PUBLIC', organizationId: org.data.numericId, name, memberUserIds: [partner.id],
  })
  createdChannelIds.push(id)
  const post = await postData<{ id: number }>(admin, `/chat/channels/${id}/messages`, { body })
  return { id, name, longBody: body, postId: post.id }
}

/** 招待リンクで組織に参加し、利用者を返す。 */
async function joinOrganization(email: string, token: string): Promise<User> {
  const api = await apiAs(email)
  expect((await api.post(`${API}/invite/${token}/join`)).status(), `組織へ参加 ${email}`).toBe(200)
  const me = ((await (await api.get(`${API}/users/me`)).json()) as { data: { id: number, nickname: string } }).data
  await api.dispose()
  return { id: me.id, name: me.nickname }
}

test.beforeAll(async () => {
  memberIds = []
  createdChannelIds = []
  admin = await apiAs(ADMIN)
  const invite = await postData<{ id: number, token: string }>(admin, `/organizations/${ORG_SLUG}/invite-tokens`, {
    roleId: MEMBER_ROLE_ID, expiresIn: '1d', maxUses: 2,
  })
  partner = await joinOrganization(MEMBER, invite.token)
  memberIds.push(partner.id)
  memberIds.push((await joinOrganization(MEMBER_WITHOUT_CHANNEL, invite.token)).id)
  expect((await admin.delete(`${API}/organizations/${ORG_SLUG}/invite-tokens/${invite.id}`)).status()).toBe(204)

  const sentence = '次の理事会は会館の二階で行います。資料は受付で配りますので早めにお越しください。'
  channel = await createChannelWithPost('スマホ確認', `${sentence.repeat(3)}（末尾 ${Date.now()}）`)
})

test.afterAll(async () => {
  for (const id of createdChannelIds) {
    softExpect((await admin.delete(`${API}/chat/channels/${id}`)).status(), `チャンネル ${id} の削除`).toBe(204)
  }
  for (const id of memberIds) {
    softExpect((await admin.delete(`${API}/organizations/${ORG_SLUG}/members/${id}`)).status(), `利用者 ${id} の除名`).toBe(204)
  }
  await admin.dispose()
})

// ---------- 画面の部品 ----------

const widthOf = async (target: Locator) => (await target.boundingBox())?.width
const frame = (page: Page) => page.locator('div.border-2.border-surface-400.overflow-hidden')
const createButton = (page: Page) => page.getByTestId('chat-channel-list-create')
/** チャット枠の直下にある、一覧の列 */
const listColumn = (page: Page) => frame(page).locator(':scope > *').filter({ has: createButton(page) })
const channelRow = (page: Page, target = channel) => page.getByTestId(`chat-channel-${target.id}`)
const input = (page: Page) => page.getByTestId('team-chat-input')
const sendButton = (page: Page) => page.getByTestId('chat-send-btn')
const backButton = (page: Page) => page.getByRole('button', { name: TEXT.back })
const message = (page: Page, body: string) => page.getByTestId('chat-message').getByText(body, { exact: true })
const threadPanel = (page: Page) => page.getByTestId('chat-thread-panel')
const threadInput = (page: Page) => page.getByTestId('thread-reply-input')
const threadSendButton = (page: Page) => page.getByTestId('thread-reply-send')
const threadCloseButton = (page: Page) => threadPanel(page).getByRole('button').first()
const conversationTitle = (page: Page, name: string) => frame(page).getByRole('heading', { level: 3, name, exact: true })

async function openChat(page: Page, email: string): Promise<void> {
  // 初めて管理画面を開いた ADMIN に出る案内（本件と無関係。後から重なって出る）は、出たら「あとで決める」で閉じる
  await page.addLocatorHandler(page.getByRole('dialog', { name: TEXT.permissionGuide }), async (guide) => {
    await guide.getByRole('button', { name: 'あとで決める' }).click()
  })
  await loginViaApi(page, { email, password: PASSWORD })
  await page.goto(CHAT_PATH, { waitUntil: 'domcontentloaded', timeout: 180_000 })
  await waitForHydration(page)
  await expect(frame(page)).toBeVisible({ timeout: 60_000 })
}

// ---------- 表示の検査 ----------

/**
 * 画面の左右、または overflow で隠す祖先によって切れている箇所（無ければ空）。
 * 縦にスクロールできる祖先の上下は、スクロールすれば見えるので数えない。
 */
function clippedBy(target: Locator): Promise<string[]> {
  return target.evaluate((el) => {
    const box = el.getBoundingClientRect()
    const found: string[] = []
    const compare = (name: string, area: { left: number, right: number, top?: number, bottom?: number }) => {
      const over = Math.max(area.left - box.left, box.right - area.right, (area.top ?? box.top) - box.top, box.bottom - (area.bottom ?? box.bottom))
      if (over > 1) found.push(`${name} から ${Math.round(over)}px はみ出し（部品 x=${Math.round(box.left)}〜${Math.round(box.right)}、枠 x=${Math.round(area.left)}〜${Math.round(area.right)}）`)
    }
    compare('画面', { left: 0, right: document.documentElement.clientWidth })
    for (let p = el.parentElement; p && p !== document.body; p = p.parentElement) {
      const style = getComputedStyle(p)
      if (style.overflowX === 'visible' && style.overflowY === 'visible') continue
      const area = p.getBoundingClientRect()
      const scrollable = style.overflowY === 'auto' || style.overflowY === 'scroll'
      compare(p.className.slice(0, 50), scrollable ? { left: area.left, right: area.right } : area)
    }
    return found
  })
}

/** 枠内に全体が収まって見える。操作（自動スクロールを伴う）より前に呼ぶこと。 */
async function expectFullyVisible(page: Page, target: Locator, name: string): Promise<void> {
  await expect(target).toBeVisible()
  await frame(page).scrollIntoViewIfNeeded()
  softExpect(await clippedBy(target), `${name} が枠内に収まる`).toEqual([])
  await softExpect(target, `${name} が画面内に全部見える`).toBeInViewport({ ratio: 1 })
}

/** 枠内に見えていて、中心と左端を押したとき他の部品に取られない。 */
async function expectOnTop(page: Page, target: Locator, name: string): Promise<void> {
  await expectFullyVisible(page, target, name)
  const covered = await target.evaluate((el) => {
    const box = el.getBoundingClientRect()
    const y = box.top + box.height / 2
    return ([['中心', box.left + box.width / 2], ['左端', box.left + 4]] as const).flatMap(([place, x]) => {
      const hit = document.elementFromPoint(x, y)
      return hit && el.contains(hit) ? [] : [`${place}(${Math.round(x)}, ${Math.round(y)}) は ${hit?.closest('[data-testid]')?.getAttribute('data-testid') ?? hit?.className} が受け取る`]
    })
  })
  softExpect(covered, `${name} に他の部品が重ならない`).toEqual([])
}

async function expectNoSidewaysScroll(page: Page): Promise<void> {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
  softExpect(overflow, 'ページが横にはみ出さない').toBeLessThanOrEqual(0)
}

/** 1列: 一覧だけが枠いっぱいに出ている。 */
async function expectListOnly(page: Page): Promise<void> {
  await expect(channelRow(page)).toBeVisible({ timeout: 30_000 })
  // 枠線（左右 2px ずつ）を除いた幅と一致する
  const inner = await frame(page).evaluate((el) => el.clientWidth)
  await softExpect.poll(() => widthOf(listColumn(page)), '一覧が枠いっぱいの幅').toBeCloseTo(inner, 0)
  await softExpect(page.getByText(TEXT.selectChannel), '一覧と一緒に会話側を出さない').toBeHidden()
  await softExpect(input(page)).toBeHidden()
  await expectFullyVisible(page, channelRow(page), 'チャンネルの行')
  await expectFullyVisible(page, createButton(page), '一覧の作成ボタン')
  await expectNoSidewaysScroll(page)
}

/** 1列: 会話だけが出ていて、読む・書く・戻るの部品が全部見える。 */
async function expectConversationOnly(page: Page, title: string): Promise<void> {
  await expect(conversationTitle(page, title)).toBeVisible({ timeout: 30_000 })
  await softExpect(createButton(page), '会話と一緒に一覧を出さない').toBeHidden()
  await expectFullyVisible(page, input(page), '入力欄')
  await expectFullyVisible(page, sendButton(page), '送信ボタン')
  await expectNoSidewaysScroll(page)
  await softExpect(backButton(page), '一覧へ戻るボタン').toHaveCount(1)
  if (await backButton(page).count()) await expectFullyVisible(page, backButton(page), '一覧へ戻るボタン')
}

/** 2列: 幅 256px の一覧と会話が同時に出ている。 */
async function expectTwoColumns(page: Page, title: string): Promise<void> {
  await expect(conversationTitle(page, title)).toBeVisible({ timeout: 30_000 })
  await expect(createButton(page)).toBeVisible()
  await softExpect.poll(() => widthOf(listColumn(page)), '一覧の幅').toBeCloseTo(256, 0)
  await softExpect(backButton(page)).toHaveCount(0)
  await expectFullyVisible(page, input(page), '入力欄')
  await expectFullyVisible(page, sendButton(page), '送信ボタン')
  await expectNoSidewaysScroll(page)
}

/** 送信ボタンで投稿し、画面と BE の両方に入ったことを確かめる。 */
async function send(page: Page): Promise<string> {
  const body = `返信します ${Date.now()}`
  await input(page).fill(body)
  await sendButton(page).click()
  await expect(message(page, body)).toBeVisible({ timeout: 15_000 })
  const saved = await page.request.get(`${API}/chat/channels/${channel.id}/messages`)
  expect(saved.status()).toBe(200)
  expect(await saved.text(), 'BE に保存されている').toContain(body)
  return body
}

/** 投稿のメニューから返信（スレッド）を開く。 */
async function openThread(page: Page): Promise<void> {
  await message(page, channel.longBody).click({ button: 'right' })
  await page.locator('[data-testid="context-menu-item"][data-key="reply"]').click()
  await expect(threadPanel(page).getByText(channel.longBody, { exact: true })).toBeVisible({ timeout: 15_000 })
  // 右から滑り込む動きが終わってから位置を測る
  await threadPanel(page).evaluate((el) => Promise.all((el.parentElement ?? el).getAnimations().map((a) => a.finished)))
}

/** 返信を送り、スレッドの画面と BE の両方に入ったことを確かめる。 */
async function sendReply(page: Page): Promise<void> {
  const body = `スレッドへの返信 ${Date.now()}`
  await threadInput(page).fill(body)
  await threadSendButton(page).click()
  await expect(threadPanel(page).getByText(body, { exact: true })).toBeVisible({ timeout: 15_000 })
  const saved = await page.request.get(`${API}/chat/messages/${channel.postId}/thread`)
  expect(saved.status()).toBe(200)
  expect(await saved.text(), 'BE に返信として保存されている').toContain(body)
}

/** 開いたダイアログで操作し、作られた会話の ID を後始末に載せる。 */
async function createdBy(page: Page, path: string, submit: () => Promise<void>): Promise<void> {
  const [res] = await Promise.all([
    page.waitForResponse((r) => r.url() === `${API}${path}` && r.request().method() === 'POST'),
    submit(),
  ])
  // DM は既にあれば 200 で同じものが返る（この spec が作った 201 だけを片付ける）
  expect([200, 201]).toContain(res.status())
  if (res.status() === 201) createdChannelIds.push(((await res.json()) as { data: { id: number } }).data.id)
}

async function startDm(page: Page): Promise<void> {
  await createButton(page).click()
  const dialog = page.getByRole('dialog', { name: TEXT.dialog })
  await dialog.getByRole('button', { name: partner.name }).click()
  await createdBy(page, '/chat/channels/conversations', () => dialog.getByRole('button', { name: 'Kabine(DM)を開始' }).click())
  await expect(dialog).toBeHidden()
}

async function createRoom(page: Page): Promise<string> {
  const name = `画面で作成 ${Date.now()}`
  await createButton(page).click()
  const dialog = page.getByRole('dialog', { name: TEXT.dialog })
  await dialog.getByRole('tab', { name: 'Zimmer(部屋)を作成' }).click()
  await dialog.getByPlaceholder('例: general').fill(name)
  await createdBy(page, '/chat/channels', () => dialog.getByRole('button', { name: '作成', exact: true }).click())
  await expect(dialog).toBeHidden()
  return name
}

// ---------- 1. スマホの幅で読み書きする ----------

for (const viewport of [{ width: 360, height: 800 }, { width: 390, height: 844 }]) {
  test.describe(`${viewport.width}px`, () => {
    test.use({ viewport, ...PHONE })

    test('ADMIN: 一覧 → 会話を読んで送信 → 一覧へ戻る → もう一度開く', async ({ page }) => {
      await openChat(page, ADMIN)
      await expectListOnly(page)

      await channelRow(page).click()
      await expectConversationOnly(page, channel.name)
      await expectFullyVisible(page, message(page, channel.longBody), '長い本文')

      const body = await send(page)
      await expectConversationOnly(page, channel.name)

      await backButton(page).click()
      await expectListOnly(page)

      await channelRow(page).click()
      await expectConversationOnly(page, channel.name)
      await expect(message(page, body)).toBeVisible()
    })

    test('ADMIN: 書きかけを残して返信を開く → 返信を送る → 閉じると書きかけが残っている', async ({ page }) => {
      await openChat(page, ADMIN)
      await channelRow(page).click({ timeout: 30_000 })
      await expect(message(page, channel.longBody)).toBeVisible({ timeout: 15_000 })
      const draft = '本体の書きかけ'
      await input(page).fill(draft)

      await openThread(page)
      await expectOnTop(page, threadPanel(page), 'スレッド欄')
      await expectOnTop(page, threadInput(page), '返信の入力欄')
      await expectOnTop(page, threadSendButton(page), '返信の送信ボタン')
      await expectOnTop(page, threadCloseButton(page), '閉じるボタン')
      await expectNoSidewaysScroll(page)
      await input(page).evaluate((el: HTMLElement) => el.focus())
      await softExpect(input(page), '覆われた本体の入力欄にフォーカスが入らない').not.toBeFocused()

      await sendReply(page)

      await threadCloseButton(page).click()
      await expect(threadPanel(page)).toHaveCount(0)
      await expectConversationOnly(page, channel.name)
      await expect(input(page)).toHaveValue(draft)
      const posts = await page.request.get(`${API}/chat/channels/${channel.id}/messages`)
      expect(await posts.text(), '書きかけを送っていない').not.toContain(draft)
    })

    test('ADMIN: 途中で折り返せない長い URL の投稿があっても、入力欄と送信ボタンが見える', async ({ page }) => {
      const url = `https://docs.google.com/document/d/${'1aB2cD3eF4g'.repeat(4)}`
      const withUrl = await createChannelWithPost('長い URL', url)
      await openChat(page, ADMIN)
      await channelRow(page, withUrl).click({ timeout: 30_000 })
      await expect(message(page, url)).toBeVisible({ timeout: 15_000 })
      await expectConversationOnly(page, withUrl.name)
      await expectFullyVisible(page, message(page, url), '長い URL の本文')
    })
  })
}

test.describe('390px', () => {
  test.use({ viewport: { width: 390, height: 844 }, ...PHONE })

  // ---------- 2. 作った会話がそのまま開く ----------

  test('ADMIN: DM を始めると、その会話が開く', async ({ page }) => {
    await openChat(page, ADMIN)
    await expect(channelRow(page)).toBeVisible({ timeout: 30_000 })
    await startDm(page)
    await expectConversationOnly(page, partner.name)
  })

  test('ADMIN: Zimmer を作ると、その会話が開く', async ({ page }) => {
    await openChat(page, ADMIN)
    await expect(channelRow(page)).toBeVisible({ timeout: 30_000 })
    const name = await createRoom(page)
    await expectConversationOnly(page, name)
  })

  // ---------- 4. 参加チャンネルが無い ----------

  test('一般メンバー（0件）: 空状態の作成ボタンから作成ダイアログが開く', async ({ page }) => {
    await openChat(page, MEMBER_WITHOUT_CHANNEL)
    await expect(page.getByText(TEXT.noChannels)).toBeVisible()
    await softExpect(page.getByText(TEXT.selectChannel), '選べるチャンネルが無いのに選択を促さない').toBeHidden()
    await expectNoSidewaysScroll(page)
    const create = page.getByRole('button', { name: TEXT.createChannel })
    await expectFullyVisible(page, create, '空状態の作成ボタン')
    await create.click()
    await expect(page.getByRole('dialog', { name: TEXT.dialog })).toBeVisible()
  })

  // ---------- 5. ロール ----------

  test('一般メンバー: 参加チャンネルを読み書きできる', async ({ page }) => {
    await openChat(page, MEMBER)
    await expectListOnly(page)
    await channelRow(page).click()
    await expectConversationOnly(page, channel.name)
    await expectFullyVisible(page, message(page, channel.longBody), '長い本文')
    await send(page)
  })

  for (const [role, email] of [
    ['他組織の ADMIN', account('dummy-10')],
    ['所属の無い SYSTEM_ADMIN', account('operator')],
  ] as const) {
    test(`${role}: URL を直接開いてもチャンネル名・本文は出ず、API でも読めない`, async ({ page }) => {
      await loginViaApi(page, { email, password: PASSWORD })
      // 公開組織なので組織の枠は出る。一覧は本人の参加チャンネルだけを返す
      const [list] = await Promise.all([
        page.waitForResponse((r) => new URL(r.url()).pathname === '/api/v1/chat/channels', { timeout: 180_000 }),
        page.goto(CHAT_PATH, { waitUntil: 'domcontentloaded', timeout: 180_000 }),
      ])
      expect(list.status()).toBe(200)
      expect(await list.text()).not.toContain(channel.name)
      // 一覧の描画が済んだ（0件と表示した）ことを見てから、無いことを確かめる。狭い幅では一覧ごと隠れる
      await expect(frame(page).getByTestId('chat-channel-list-no-room')).toBeAttached({ timeout: 30_000 })
      await expect(frame(page).getByTestId(/^chat-channel-\d+$/)).toHaveCount(0)
      await expect(page.getByText(channel.name)).toHaveCount(0)
      await expect(page.getByText(channel.longBody)).toHaveCount(0)
      const direct = await page.request.get(`${API}/chat/channels/${channel.id}/messages`)
      expect([403, 404]).toContain(direct.status())
      expect(await direct.text()).not.toContain(channel.longBody)
    })
  }

  test('未ログイン: ログイン画面へ送られ、API でも読めない', async ({ page }) => {
    await page.goto(CHAT_PATH, { waitUntil: 'domcontentloaded', timeout: 180_000 })
    await page.waitForURL((url) => url.pathname === '/login', { timeout: 60_000 })
    await expect(page.locator('input#email')).toBeVisible()
    await expect(page.getByText(channel.name)).toHaveCount(0)
    expect((await page.request.get(`${API}/chat/channels/${channel.id}/messages`)).status()).toBe(401)
  })
})

// ---------- 3. 768px 以上は2列、767px は1列 ----------

for (const viewport of [{ width: 1280, height: 720 }, { width: 768, height: 1024 }]) {
  test.describe(`${viewport.width}px`, () => {
    test.use({ viewport })

    test('ADMIN: 一覧と会話の2列で、送信できる', async ({ page }) => {
      await openChat(page, ADMIN)
      await channelRow(page).click({ timeout: 30_000 })
      await expectTwoColumns(page, channel.name)
      await send(page)
      await expectTwoColumns(page, channel.name)
    })
  })
}

test.describe('1280px', () => {
  test.use({ viewport: { width: 1280, height: 720 } })

  test('ADMIN: 返信を開くと、会話の横に幅 320px のスレッドが並び、両方に書ける', async ({ page }) => {
    await openChat(page, ADMIN)
    await channelRow(page).click({ timeout: 30_000 })
    await expect(message(page, channel.longBody)).toBeVisible({ timeout: 15_000 })
    await openThread(page)

    expect(await widthOf(threadPanel(page))).toBeCloseTo(320, 0)
    await expectOnTop(page, input(page), '本体の入力欄')
    await expectOnTop(page, sendButton(page), '本体の送信ボタン')
    await expectOnTop(page, threadInput(page), '返信の入力欄')
    await expectOnTop(page, threadSendButton(page), '返信の送信ボタン')
    await expectOnTop(page, threadCloseButton(page), '閉じるボタン')
    await sendReply(page)
    await send(page)
  })

  test('ADMIN: DM・Zimmer を作ると、一覧の横にその会話が開く', async ({ page }) => {
    await openChat(page, ADMIN)
    await expect(channelRow(page)).toBeVisible({ timeout: 30_000 })
    await startDm(page)
    await expectTwoColumns(page, partner.name)
    const name = await createRoom(page)
    await expectTwoColumns(page, name)
  })
})

test.describe('767px', () => {
  test.use({ viewport: { width: 767, height: 1024 } })

  test('ADMIN: 1列になる', async ({ page }) => {
    await openChat(page, ADMIN)
    await expectListOnly(page)
    await channelRow(page).click()
    await expectConversationOnly(page, channel.name)
  })
})
