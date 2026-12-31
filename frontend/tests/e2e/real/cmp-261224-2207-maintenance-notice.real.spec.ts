import { expect, request as playwrightRequest, test } from '@playwright/test'
import type { APIRequestContext, Browser, Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * CMP-261224-2207 第2陣（自動の開始・終了）と第4陣（事前通知）の実機E2E（モックなし・実BE・実DB）。
 *
 * 稼働モードを切り替えるので、専用の BE・FE・DB・Valkey でだけ実行する。時計は動かさず、
 * 24時間前・1時間前の回が数分後に来る開始日時の予定を作って待つ。
 * 環境変数と利用者の前提は cmp-261224-2207-maintenance-mode.real.spec.ts と同じ。
 */
const API = process.env.API_BASE_URL!
const FE = process.env.BASE_URL!
const SCHEDULES = '/api/v1/system-admin/maintenance-schedules'
const MINUTE = 60_000
const HOUR = 60 * MINUTE
const RUN = Date.now().toString(36)
/** 1分間隔の登録と、その後の配信を待つ上限。 */
const DELIVERY = 3 * MINUTE

type Who = 'SYSADMIN' | 'MEMBER' | 'ORG_ADMIN'

function credentials(kind: Who) {
  const email = process.env[`E2E_${kind}_EMAIL`]
  const password = process.env[`E2E_${kind}_PASSWORD`]
  // 前提が無いときは skip せず赤にする（未実施を緑に見せない）
  if (!email || !password) throw new Error(`E2E_${kind}_EMAIL / E2E_${kind}_PASSWORD が未設定です`)
  return { email, password }
}

let operator: APIRequestContext
let operatorToken: string

async function asOperator(method: 'get' | 'put' | 'post' | 'delete', path: string, data?: unknown) {
  const response = await operator[method](`${API}${path}`, {
    headers: { Authorization: `Bearer ${operatorToken}` }, ...(data ? { data } : {}),
  })
  if (!response.ok()) throw new Error(`${method} ${path}: ${response.status()} ${await response.text()}`)
  return response
}

/** 分の頭にそろえた、いまから ms 後の時刻。 */
const after = (ms: number) => new Date(Math.ceil((Date.now() + ms) / MINUTE) * MINUTE)

async function createSchedule(title: string, mode: 'READ_ONLY' | 'MAINTENANCE', startsAt: Date, lengthMs: number) {
  const res = await asOperator('post', SCHEDULES, {
    title, mode, startsAt: startsAt.toISOString(), endsAt: new Date(startsAt.getTime() + lengthMs).toISOString(),
  })
  return (await res.json()).data.id as number
}
const statusOf = async (id: number) => (await (await asOperator('get', `${SCHEDULES}/${id}`)).json()).data.status as string

async function openAs(browser: Browser, who: Who) {
  const context = await browser.newContext({
    baseURL: FE, storageState: { cookies: [], origins: [] }, locale: 'ja-JP', timezoneId: 'Asia/Tokyo',
  })
  const page = await context.newPage()
  await loginViaApi(page, credentials(who), { apiBaseUrl: API })
  return { context, page }
}
async function goto(page: Page, path: string) {
  await page.goto(`${FE}${path}`)
  await waitForHydration(page)
}
/** 通知の画面を開き直しながら、文言が出るまで待つ。 */
async function expectNotice(page: Page, text: string, timeout = DELIVERY) {
  await expect(async () => {
    await goto(page, '/notifications')
    await expect(page.locator('main').getByText(text, { exact: true })).toHaveCount(1, { timeout: 5_000 })
  }).toPass({ timeout, intervals: [5_000] })
}

test.describe.configure({ mode: 'serial' })
test.beforeAll(async () => {
  operator = await playwrightRequest.newContext()
  const res = await operator.post(`${API}/api/v1/auth/login`, { data: credentials('SYSADMIN') })
  if (!res.ok()) throw new Error(`運営のログインに失敗: ${res.status()} ${await res.text()}`)
  operatorToken = (await res.json()).data.accessToken
})
test.afterEach(async () => {
  await asOperator('put', '/api/v1/system-admin/maintenance-mode', { mode: 'NORMAL' })
  const { data } = await (await asOperator('get', SCHEDULES)).json() as { data: { id: number; title: string; status: string }[] }
  for (const s of data.filter((x) => x.title.startsWith(`E2E${RUN}`) && x.status === 'SCHEDULED')) {
    await asOperator('delete', `${SCHEDULES}/${s.id}`)
  }
})
test.afterAll(async () => {
  await operator.dispose()
})

test('運営が画面で予定を登録すると、全員の通知に登録時の知らせが1件だけ出る', async ({ browser }) => {
  const title = `E2E${RUN}-登録時`
  const local = (d: Date) => new Date(d.getTime() + 9 * HOUR).toISOString().slice(0, 16)
  const startsAt = after(10 * 24 * HOUR)
  const admin = await openAs(browser, 'SYSADMIN')
  await goto(admin.page, '/admin/maintenance')
  await admin.page.getByRole('button', { name: '新規作成' }).click()
  const dialog = admin.page.getByRole('dialog')
  await dialog.locator('#maintenance-title').fill(title)
  await dialog.locator('#maintenance-message').fill('運営だけの覚え書き')
  await dialog.locator('#maintenance-starts-at').fill(local(startsAt))
  await dialog.locator('#maintenance-ends-at').fill(local(new Date(startsAt.getTime() + HOUR)))
  await dialog.getByRole('button', { name: '作成', exact: true }).click()
  await expect(dialog).toBeHidden()
  await expect(admin.page.getByRole('row').filter({ hasText: title })).toBeVisible()
  await admin.context.close()

  const body = `「${title}」を予定しています。実施中はサービスを利用できなくなります。日時は開始の24時間前から画面のバナーで確認できます。`
  for (const who of ['MEMBER', 'ORG_ADMIN', 'SYSADMIN'] as const) {
    const { context, page } = await openAs(browser, who)
    await expectNotice(page, body)
    await expect(page.locator('main').getByText('運営だけの覚え書き')).toHaveCount(0)
    await context.close()
  }
  // 次の周期をまたいでも増えない
  const { context, page } = await openAs(browser, 'MEMBER')
  await page.waitForTimeout(90_000)
  await expectNotice(page, body, 20_000)
  await context.close()
})

test('24時間前と1時間前の知らせが届き、取り消した予定の知らせは届かない', async ({ browser }) => {
  const day = `E2E${RUN}-前日`
  const cancelled = `E2E${RUN}-取消`
  const hour = `E2E${RUN}-直前`
  await createSchedule(hour, 'MAINTENANCE', after(HOUR + 2 * MINUTE), 10 * MINUTE)
  await createSchedule(day, 'READ_ONLY', after(24 * HOUR + 3 * MINUTE), MINUTE)
  // 取り消す予定の回を先に置く。後の予定の知らせが届いた時点で、こちらの時刻は過ぎている
  const cancelledId = await createSchedule(cancelled, 'READ_ONLY', after(24 * HOUR + MINUTE), MINUTE)
  await asOperator('delete', `${SCHEDULES}/${cancelledId}`)

  const { context, page } = await openAs(browser, 'MEMBER')
  await expectNotice(page, `1時間後に「${hour}」を開始します。実施中はサービスを利用できなくなります。作業中の内容は早めに保存してください。`, 6 * MINUTE)
  await expectNotice(page, `24時間後に「${day}」を開始します。実施中はサービスが閲覧のみになり、投稿や変更はできません。`, 6 * MINUTE)
  await expect(page.locator('main').getByText(`24時間後に「${cancelled}」`)).toHaveCount(0)
  await context.close()
})

test('予定の時刻になると、運営が何もしなくても閲覧のみが始まり、終了時刻に戻る', async ({ browser }) => {
  const id = await createSchedule(`E2E${RUN}-自動`, 'READ_ONLY', after(MINUTE), 2 * MINUTE)
  const { context, page } = await openAs(browser, 'MEMBER')
  await goto(page, '/dashboard')
  // 開いたままの管理画面も、読み直さずに追いつく
  const admin = await openAs(browser, 'SYSADMIN')
  await goto(admin.page, '/admin/maintenance')
  const card = admin.page.getByTestId('maintenance-current-mode')
  const row = admin.page.getByRole('row').filter({ hasText: `E2E${RUN}-自動` })
  await expect(card).toContainText('通常')
  // 切替の1分間隔＋反映の5秒＋画面の見直しの60秒
  await expect(page.getByTestId('maintenance-read-only-banner')).toBeVisible({ timeout: 5 * MINUTE })
  expect(await statusOf(id)).toBe('ACTIVE')
  const write = await page.request.put(`${API}/api/v1/users/me/profile`, { data: {} })
  expect(write.status()).toBe(503)
  await expect(card).toContainText('読み取り専用', { timeout: 70_000 })
  await expect(row).toContainText('実施中')

  // 断られたパスワード再設定を「送信しました」と見せない
  const guest = await browser.newContext({ baseURL: FE, storageState: { cookies: [], origins: [] }, locale: 'ja-JP' })
  const forgot = await guest.newPage()
  await goto(forgot, '/forgot-password')
  await forgot.locator('#email').fill('nobody@example.com')
  const [refused] = await Promise.all([
    forgot.waitForResponse((r) => r.url().includes('/auth/password-reset/request') && r.request().method() === 'POST'),
    forgot.locator('button[type="submit"]').click(),
  ])
  expect(refused.status()).toBe(503)
  await expect(forgot.getByText('現在は閲覧のみ可能です。保存や変更はメンテナンスの終了後にお試しください')).toBeVisible()
  await expect(forgot.locator('#email')).toHaveValue('nobody@example.com')
  await guest.close()

  await expect(page.getByTestId('maintenance-read-only-banner')).toHaveCount(0, { timeout: 6 * MINUTE })
  expect(await statusOf(id)).toBe('COMPLETED')
  await expect(page).toHaveURL(/\/dashboard$/)
  await expect(card).toContainText('通常', { timeout: 70_000 })
  await expect(row).toContainText('完了')
  await admin.context.close()
  await context.close()
})

test('完全メンテナンス中に開けない管理画面は、停止中のためだと示す', async ({ browser }) => {
  const { context, page } = await openAs(browser, 'SYSADMIN')
  await asOperator('put', '/api/v1/system-admin/maintenance-mode', { mode: 'MAINTENANCE' })
  await page.waitForTimeout(6_000) // 各サーバーへの反映（最大5秒）
  await page.goto(`${FE}/admin/moderation`)
  await expect(page.getByTestId('error-page-title')).toHaveText('メンテナンス中です')
  await expect(page.getByTestId('error-page-description')).toHaveText('運営の操作を除き、現在サービスを利用できません。')
  await context.close()
})
