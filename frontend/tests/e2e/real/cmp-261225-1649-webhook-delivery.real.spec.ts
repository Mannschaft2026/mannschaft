/**
 * 送信 Webhook の実配信 — 実機 E2E（CMP-261225-1649）
 *
 * API モックなし。実 BE・実 FE・実際の HTTPS 受信先（helpers/webhook-receiver.mjs）で次を確かめる。
 *   1. チーム・組織で、画面から登録した宛先へ4種類の出来事が届く。署名を生バイトから検算し、本文は決めた項目だけを持つ
 *   2. 送らないもの（下書き・管理者限定・対象者限定・個人・中身の変わらない保存・役割の変更・別のチーム・購読外）は届かない
 *   3. 失敗は同じ event_id で再送され、画面に状態・理由・回数・次の時刻が出る。使い切ると失敗になり、画面から再送できる
 *      見せられなくなった分は送らずに終え、その理由が出る
 *   4. ロール横断: ADMIN 以外は画面を開けず、権限の無い利用者は一覧・配信ログ・再送の API も拒否される
 *
 * 対象の操作は画面から行う。API はログイン、前提の作成（既存の予定など）、画面に入口の無い公開範囲の指定、後始末に使う。
 * 再送の間隔（1分・5分・30分）は待たず、検証用 DB の next_attempt_at を手前へずらす。
 *
 * 環境変数（どれも必須。無ければ playwright-real.config.ts がこの spec を対象にしない）:
 *   WEBHOOK_RECEIVER_URL          受信先の origin。BE の JVM が証明書を信頼し、SSRF 検査を通るアドレスであること
 *   WEBHOOK_RECEIVER_CONTROL_URL  受信先の操作の口（記録の取得・応答の切り替え）
 *   WEBHOOK_E2E_SQL               検証用 DB へ SQL を1つ流す実行ファイル（引数は SQL。結果は TSV）
 */
import { execFileSync } from 'node:child_process'
import { createHmac } from 'node:crypto'
import { expect, test, type Browser, type Locator, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { BE, OPERATOR, PASSWORD, TEAM_ADMIN, button, messages, open, shot } from './helpers/admin-i18n'

test.use({ storageState: { cookies: [], origins: [] }, actionTimeout: 30_000 })
test.describe.configure({ mode: 'serial' })
test.setTimeout(600_000)

const env = (name: string): string => {
  const value = process.env[name]
  if (!value) throw new Error(`${name} を指定する`)
  return value
}
const mail = (name: string) => `${name}@test.mannschaft.local`
const JOINER = mail('e2e-outsider')
const MEMBER = mail('e2e-user')
const SUPPORTER = mail('e2e-supporter')
const DEPUTY = mail('e2e-dummy-2')
const OTHER_TEAM_ADMIN = mail('e2e-dummy-6')

const outgoing = messages('ja', 'webhook').outgoing!
const reasons = outgoing.failure_reason as unknown as Record<string, string>
const b = button('ja')
const run = Date.now()

type Kind = 'teams' | 'organizations'
type Scope = { id: number; slug: string; name: string; role: string }
type Received = { path: string; headers: Record<string, string>; bodyBase64: string; answered: number }
type Endpoint = { id: number; path: string; name: string; secret: string }

// ===== 受信先・DB =====
const received = async (path: string): Promise<Received[]> =>
  (await fetch(`${env('WEBHOOK_RECEIVER_CONTROL_URL')}/records?path=${encodeURIComponent(path)}`)).json()
const respondWith = async (path: string, mode: { status: number; location?: string; delayMs?: number }) => {
  const res = await fetch(`${env('WEBHOOK_RECEIVER_CONTROL_URL')}/mode`, {
    method: 'PUT', body: JSON.stringify({ path, ...mode }),
  })
  expect(res.ok).toBe(true)
}
const sql = (statement: string): string[][] =>
  execFileSync(env('WEBHOOK_E2E_SQL'), [statement], { encoding: 'utf8' })
    .trim().split('\n').slice(1).map((line) => line.split('\t'))
/** 配信ログの行。古い順。 */
const logs = (endpointId: number) =>
  sql(`SELECT id, event_type, event_id, delivery_status, retry_count FROM webhook_delivery_logs
       WHERE endpoint_id = ${endpointId} ORDER BY id`)
    .map(([id, eventType, eventId, status, retryCount]) => ({ id, eventType, eventId, status, retryCount: Number(retryCount) }))
const bodyOf = (r: Received) => JSON.parse(Buffer.from(r.bodyBase64, 'base64').toString('utf8')) as Record<string, unknown>

async function waitForCount(path: string, count: number): Promise<Received[]> {
  await expect.poll(async () => (await received(path)).length, { timeout: 60_000, intervals: [500] }).toBe(count)
  return received(path)
}

/** 4つのヘッダーと本文を確かめる。署名は受けた生バイトから計算し直す。 */
function verify(r: Received, endpoint: Endpoint, expected: { type: string; scope: object; title: string | null; path: string }) {
  const raw = Buffer.from(r.bodyBase64, 'base64')
  const timestamp = r.headers['x-mannschaft-timestamp']!
  expect(Math.abs(Date.now() / 1000 - Number(timestamp))).toBeLessThan(300)
  expect(r.headers['x-mannschaft-signature']).toBe(
    `sha256=${createHmac('sha256', endpoint.secret).update(`${timestamp}.`).update(raw).digest('hex')}`)
  const body = bodyOf(r)
  // 決めた項目だけを持つ（氏名・メール・説明文・金額・利用者 ID・scope の ID が入る余地が無い）
  expect(body).toEqual({
    eventId: r.headers['x-mannschaft-event-id'],
    eventType: expected.type,
    occurredAt: expect.stringMatching(/^\d{4}-\d\d-\d\dT[\d:.]+Z$/),
    scope: expected.scope,
    subject: expected.title === null ? null : { title: expected.title },
    url: new URL(expected.path, process.env.BASE_URL).href,
  })
  expect(r.headers['x-mannschaft-event-type']).toBe(expected.type)
  expect(r.headers['content-type']).toBe('application/json; charset=UTF-8')
}

// ===== 画面 =====
async function login(browser: Browser, email: string | null): Promise<Page> {
  const context = await browser.newContext({ storageState: { cookies: [], origins: [] } })
  const page = await context.newPage()
  if (email) await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: BE })
  // 初めて開いた管理者に出る案内は、出たときに「あとで決める」で閉じる
  const later = named(page, 'あとで決める')
  await page.addLocatorHandler(later, () => later.click())
  return page
}
const toast = (page: Page, text: string) =>
  expect(page.locator('.p-toast').getByText(text, { exact: true }).first()).toBeVisible({ timeout: 30_000 })
const named = (scope: Page | Locator, name: string) => scope.getByRole('button', { name, exact: true })

async function api<T>(page: Page, method: string, path: string, data?: unknown): Promise<T> {
  const res = await page.request.fetch(`${BE}${path}`, { method, data })
  const text = await res.text()
  expect(res.ok(), `${method} ${path}: ${res.status()} ${res.ok() ? '' : text}`).toBe(true)
  return (text ? (JSON.parse(text) as { data: T }).data : undefined) as T
}
/** ログイン中の利用者が ADMIN を務めるチーム・組織。 */
async function adminScope(page: Page, kind: Kind): Promise<Scope> {
  const scope = (await api<Scope[]>(page, 'GET', `/api/v1/me/${kind}`)).find((s) => s.role === 'ADMIN')
  expect(scope, `ADMIN を務める ${kind}`).toBeDefined()
  return scope!
}

/** 画面から宛先を登録する。署名の鍵は作成応答にだけ含まれる。 */
async function register(page: Page, kind: Kind, slug: string, label: string, events: string[]): Promise<Endpoint> {
  const name = `配信 ${label} ${run}`
  const path = `/${label}-${run}`
  await open(page, `/${kind}/${slug}/webhooks`, 'ja')
  await named(page.getByRole('tabpanel'), messages('ja', 'webhook').common!.add!).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByPlaceholder(outgoing.name_placeholder!, { exact: true }).fill(name)
  await dialog.locator('input[placeholder="https://example.com/webhook"]').fill(`${env('WEBHOOK_RECEIVER_URL')}${path}`)
  for (const event of events) await dialog.getByRole('checkbox', { name: event, exact: true }).check()
  const [created] = await Promise.all([
    page.waitForResponse((r) => r.url().endsWith('/api/webhooks/endpoints') && r.request().method() === 'POST'),
    named(dialog, b.create!).click(),
  ])
  expect(created.status()).toBe(201)
  await toast(page, outgoing.created!)
  await named(page.getByRole('dialog').filter({ hasText: outgoing.secret_warning! }), b.close!).click()
  const { id, signingSecret } = ((await created.json()) as { data: { id: number; signingSecret: string } }).data
  return { id, path, name, secret: signingSecret }
}

/** 画面から招待リンクを作り、別の利用者がそのリンクを開いて参加する。 */
async function inviteAndJoin(admin: Page, joiner: Page, kind: Kind, slug: string) {
  await open(admin, `/${kind}/${slug}/invites`, 'ja')
  await named(admin, messages('ja', 'common', 'inviteToken').createNew as unknown as string).click()
  await named(admin.getByRole('dialog'), b.create!).click()
  const url = (await admin.getByTestId('secret-issued-dialog-url').innerText()).trim()
  await joiner.goto(new URL(url).pathname, { waitUntil: 'domcontentloaded', timeout: 180_000 })
  await joiner.getByTestId('invite-join-button').click()
  await joiner.waitForURL(new RegExp(`/${kind}/${slug}`), { timeout: 60_000 })
}

async function leave(joiner: Page, kind: Kind, slug: string) {
  await open(joiner, `/${kind}/${slug}`, 'ja')
  const label = kind === 'teams' ? 'チームから退出' : '組織から退出'
  await named(joiner, label).click()
  const [left] = await Promise.all([
    joiner.waitForResponse((r) => r.request().method() === 'DELETE' && r.url().endsWith(`/${kind}/${slug}/me`)),
    named(joiner.getByRole('dialog', { name: label }), '退出する').click(),
  ])
  expect(left.status()).toBe(204)
}

/** 画面からイベントの下書きを作る。 */
async function createDraftEvent(page: Page, kind: Kind, slug: string, title: string): Promise<number> {
  await open(page, `/${kind}/${slug}/events`, 'ja')
  await named(page, messages('ja', 'event').page!.create!).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByTestId('team-event-title-input').fill(title)
  await dialog.locator('textarea').first().fill('秘密の説明文')
  const [created] = await Promise.all([
    page.waitForResponse((r) => r.url().endsWith(`/${kind}/${slug}/events`) && r.request().method() === 'POST'),
    dialog.getByTestId('team-event-form-submit').click(),
  ])
  expect(created.status()).toBe(201)
  return ((await created.json()) as { data: { id: number } }).data.id
}

async function publishEvent(page: Page, kind: Kind, slug: string, eventId: number) {
  await open(page, `/${kind}/${slug}/events/${eventId}`, 'ja')
  page.once('dialog', (d) => void d.accept())
  const publish = (messages('ja', 'event').page as unknown as { action: { publish: string } }).action.publish
  const [published] = await Promise.all([
    page.waitForResponse((r) => r.url().endsWith(`/events/${eventId}/publish`)),
    named(page, publish).click(),
  ])
  expect(published.ok()).toBe(true)
}

const schedule = (title: string, more: object = {}) => ({
  title, description: '秘密の説明文', startAt: '2027-03-10T10:00:00+09:00', endAt: '2027-03-10T11:00:00+09:00',
  allDay: false, eventType: 'OTHER', attendanceRequired: false, ...more,
})
/** 前提になる既存の予定。 */
const createSchedule = async (page: Page, kind: Kind, slug: string, title: string, more?: object) => {
  const created = await api<{ id: number }>(page, 'POST', `/api/v1/${kind}/${slug}/schedules`, schedule(title, more))
  return created.id
}
/** 予定の詳細は、幅の違う2つの表示が DOM に同居する。見えている方の編集ボタン。 */
const visibleEdit = (page: Page) => page.getByTestId('schedule-edit').filter({ visible: true })
/** 画面から予定を編集して保存する。title を省くと、何も変えずに保存する。 */
async function saveSchedule(page: Page, kind: Kind, slug: string, id: number, title?: string) {
  await open(page, `/${kind}/${slug}/schedule?eventId=${id}`, 'ja')
  await visibleEdit(page).click()
  const input = page.getByTestId('schedule-title')
  await expect(input).not.toHaveValue('')
  if (title) await input.fill(title)
  const [saved] = await Promise.all([
    page.waitForResponse((r) => r.request().method() === 'PATCH' && r.url().includes(`/schedules/${id}`)),
    page.getByTestId('schedule-submit').click(),
  ])
  expect(saved.ok()).toBe(true)
}

/** 宛先の配信ログを画面で開く。 */
async function openLogs(page: Page, kind: Kind, slug: string, endpoint: Endpoint): Promise<Locator> {
  await open(page, `/${kind}/${slug}/webhooks`, 'ja')
  await named(page.getByRole('row').filter({ hasText: endpoint.name }), outgoing.delivery_log!).click()
  const drawer = page.locator('.p-drawer')
  await expect(drawer).toContainText(outgoing.delivery_log_title!.replace('{name}', endpoint.name))
  await expect(drawer).toBeInViewport({ ratio: 1 })
  return drawer.getByTestId('webhook-delivery')
}

const ALL_EVENTS = [
  outgoing.event_member_joined!, outgoing.event_member_left!, outgoing.event_event_created!, outgoing.event_schedule_updated!,
]
const cleanup = async (page: Page, endpoints: Endpoint[]) => {
  for (const { id } of endpoints) await api(page, 'DELETE', `/api/webhooks/endpoints/${id}`)
}

for (const [kind, prefix] of [['teams', 'team'], ['organizations', 'organization']] as const) {
  test(`${kind}: 画面から登録した宛先に4種類の出来事が届き、署名と本文が合う`, async ({ browser }, info) => {
    const admin = await login(browser, TEAM_ADMIN)
    const joiner = await login(browser, JOINER)
    const { id, slug } = await adminScope(admin, kind)
    // 前の回が途中で終わって参加したままなら、先に抜けておく
    if ((await api<Scope[]>(joiner, 'GET', `/api/v1/me/${kind}`)).some((s) => s.slug === slug)) {
      await api(joiner, 'DELETE', `/api/v1/${kind}/${slug}/me`)
    }
    const [[name]] = sql(`SELECT name FROM ${kind} WHERE id = ${id}`) as [[string]]
    const endpoint = await register(admin, kind, slug, prefix, ALL_EVENTS)
    const expected = { scope: { type: prefix.toUpperCase(), name } }
    const base = `/${kind}/${encodeURIComponent(slug)}`

    await inviteAndJoin(admin, joiner, kind, slug)
    verify((await waitForCount(endpoint.path, 1))[0]!, endpoint, {
      ...expected, type: `${prefix}.member.joined`, title: null, path: `${base}/members`,
    })

    // 下書きでは届かず、公開すると届く
    const eventTitle = `公開する催し ${run}`
    const eventId = await createDraftEvent(admin, kind, slug, eventTitle)
    await admin.waitForTimeout(8_000)
    expect(await received(endpoint.path)).toHaveLength(1)
    await publishEvent(admin, kind, slug, eventId)
    verify((await waitForCount(endpoint.path, 2))[1]!, endpoint, {
      ...expected, type: `${prefix}.event.created`, title: eventTitle, path: `${base}/events/${eventId}`,
    })

    const scheduleTitle = `変更後の予定 ${run}`
    const scheduleId = await createSchedule(admin, kind, slug, `変更前の予定 ${run}`)
    await saveSchedule(admin, kind, slug, scheduleId, scheduleTitle)
    verify((await waitForCount(endpoint.path, 3))[2]!, endpoint, {
      ...expected, type: `${prefix}.schedule.updated`, title: scheduleTitle, path: `${base}/schedule?eventId=${scheduleId}`,
    })

    await leave(joiner, kind, slug)
    const all = await waitForCount(endpoint.path, 4)
    verify(all[3]!, endpoint, { ...expected, type: `${prefix}.member.left`, title: null, path: `${base}/members` })
    expect(logs(endpoint.id).map((l) => [l.eventId, l.status])).toEqual(all.map((r) => [bodyOf(r).eventId, 'SUCCESS']))

    // 本文の url を開くと、その画面が出る
    const urls = all.map((r) => bodyOf(r).url as string)
    await admin.goto(urls[0]!, { waitUntil: 'domcontentloaded' })
    await expect(admin.getByText('田中太郎').filter({ visible: true }).first()).toBeVisible({ timeout: 60_000 })
    await admin.goto(urls[1]!, { waitUntil: 'domcontentloaded' })
    await expect(admin.getByRole('heading', { name: eventTitle })).toBeVisible({ timeout: 60_000 })
    await admin.goto(urls[2]!, { waitUntil: 'domcontentloaded' })
    await expect(visibleEdit(admin)).toBeVisible({ timeout: 60_000 })
    await expect(admin.getByRole('heading', { name: scheduleTitle })).toBeVisible()

    const entries = await openLogs(admin, kind, slug, endpoint)
    await expect(entries).toHaveCount(4)
    await expect(entries.filter({ hasText: outgoing.succeeded! })).toHaveCount(4)
    await shot(admin, info, `${prefix}-logs`)
    await cleanup(admin, [endpoint])
    await admin.context().close()
    await joiner.context().close()
  })
}

test('送ってはいけない出来事は、記録も送信もされない', async ({ browser }) => {
  const admin = await login(browser, TEAM_ADMIN)
  const { slug } = await adminScope(admin, 'teams')
  const endpoint = await register(admin, 'teams', slug, 'silent', ALL_EVENTS)
  const joinOnly = await register(admin, 'teams', slug, 'joinonly', [outgoing.event_member_joined!])
  const [[member]] = sql(`SELECT m.user_id FROM memberships m JOIN users u ON u.id = m.user_id
    WHERE m.scope_type = 'TEAM' AND m.scope_id = (SELECT id FROM teams WHERE slug = '${slug}')
      AND m.left_at IS NULL AND m.role_kind = 'MEMBER' AND u.display_name = '高橋美咲'`) as [[string]]
  const team = `/api/v1/teams/${slug}`

  // 管理者限定のイベント（画面に選択肢が無いので API で指定）
  const adminEvent = await api<{ id: number }>(admin, 'POST', `${team}/events`,
    { subtitle: `管理者限定の催し ${run}`, visibility: 'ADMINS_AND_ABOVE' })
  await publishEvent(admin, 'teams', slug, adminEvent.id)
  // 管理者のみ・対象者限定の予定
  for (const more of [{ minViewRole: 'ADMIN_ONLY' }, { targetMode: 'SELECTED_MEMBERS', targetUserIds: [Number(member)] }]) {
    const id = await createSchedule(admin, 'teams', slug, `限定の予定 ${run}`, more)
    await api(admin, 'PATCH', `${team}/schedules/${id}`, { title: `限定の予定（変更） ${run}` })
  }
  // 個人の予定
  const personal = await api<{ id: number }>(admin, 'POST', '/api/v1/me/schedules', {
    title: `個人の予定 ${run}`, startAt: '2027-03-10T10:00:00+09:00', endAt: '2027-03-10T11:00:00+09:00', allDay: false,
  })
  await api(admin, 'PATCH', `/api/v1/me/schedules/${personal.id}`, { title: `個人の予定（変更） ${run}` })
  // 役割の変更（MEMBER → SUPPORTER → MEMBER）。在籍の履歴は秒単位で一意なので、同じ秒に2回変えない
  await api(admin, 'PATCH', `${team}/members/${member}/role`, { roleId: 5 })
  await admin.waitForTimeout(2_000)
  await api(admin, 'PATCH', `${team}/members/${member}/role`, { roleId: 4 })
  // 別のチームの予定
  const other = await login(browser, OTHER_TEAM_ADMIN)
  const otherTeam = await adminScope(other, 'teams')
  const foreign = await createSchedule(other, 'teams', otherTeam.slug, `別チームの予定 ${run}`)
  await api(other, 'PATCH', `/api/v1/teams/${otherTeam.slug}/schedules/${foreign}`, { title: `別チームの予定（変更） ${run}` })
  // 中身を変えずに画面から保存
  const id = await createSchedule(admin, 'teams', slug, `そのままの予定 ${run}`)
  await saveSchedule(admin, 'teams', slug, id)

  // 最後に送ってよい出来事を1つ起こす。届いた時点で、先に起こしたものの記録が無いことを見る
  await saveSchedule(admin, 'teams', slug, id, `目印の予定 ${run}`)
  await waitForCount(endpoint.path, 1)
  await admin.waitForTimeout(8_000)
  const [only, ...rest] = await received(endpoint.path)
  expect(rest).toEqual([])
  expect(bodyOf(only!).subject).toEqual({ title: `目印の予定 ${run}` })
  expect(logs(endpoint.id)).toHaveLength(1)
  expect(await received(joinOnly.path)).toEqual([])
  expect(logs(joinOnly.id)).toEqual([])
  await cleanup(admin, [endpoint, joinOnly])
  await admin.context().close()
  await other.context().close()
})

test('失敗は同じ event_id で再送され、使い切ると失敗になり、画面から再送できる', async ({ browser }, info) => {
  const admin = await login(browser, TEAM_ADMIN)
  const { slug } = await adminScope(admin, 'teams')
  const endpoint = await register(admin, 'teams', slug, 'retry', [outgoing.event_schedule_updated!])
  const id = await createSchedule(admin, 'teams', slug, `再送の予定 ${run}`)
  const log = () => logs(endpoint.id).at(-1)!
  /** 待たずに、次の送信時刻を手前へずらす。 */
  const skipWait = () => sql(`UPDATE webhook_delivery_logs SET next_attempt_at = UTC_TIMESTAMP(6)
    WHERE id = ${log().id} AND delivery_status = 'RETRYING'`)
  const waitSeconds = () => Number(sql(`SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(6), next_attempt_at)
    FROM webhook_delivery_logs WHERE id = ${log().id}`)[0]![0])

  // 500 → 画面はリトライ待ち → 戻すと、待ち時間の後に同じ event_id で届く
  await respondWith(endpoint.path, { status: 500 })
  await saveSchedule(admin, 'teams', slug, id, `再送の予定（1回目） ${run}`)
  await waitForCount(endpoint.path, 1)
  await expect.poll(() => log().status).toBe('RETRYING')
  let entries = await openLogs(admin, 'teams', slug, endpoint)
  await expect(entries.first()).toContainText(outgoing.retry_waiting!)
  await expect(entries.first()).toContainText('HTTP 500')
  await expect(entries.first()).toContainText(outgoing.retry_count!.replace('{count}', '0'))
  await expect(entries.first()).toContainText(reasons.http_status!)
  await expect(entries.first()).toContainText(outgoing.next_attempt!.replace('{date}', ''))
  await shot(admin, info, 'retry-waiting')
  await respondWith(endpoint.path, { status: 200 })
  await expect.poll(async () => (await received(endpoint.path)).length, { timeout: 90_000 }).toBe(2)
  const [first, second] = await received(endpoint.path)
  expect(second!.headers['x-mannschaft-event-id']).toBe(first!.headers['x-mannschaft-event-id'])
  expect(second!.bodyBase64).toBe(first!.bodyBase64)
  expect(Number(second!.headers['x-mannschaft-timestamp']) - Number(first!.headers['x-mannschaft-timestamp']))
    .toBeGreaterThanOrEqual(59)
  await expect.poll(() => log().status).toBe('SUCCESS')

  // 302 は追わずに失敗として扱い、1分・5分・30分と間隔を延ばして4回目で終える
  const trap = `/trap-${run}`
  await respondWith(endpoint.path, { status: 302, location: `${env('WEBHOOK_RECEIVER_URL')}${trap}` })
  await saveSchedule(admin, 'teams', slug, id, `再送の予定（2回目） ${run}`)
  for (const [index, wait] of [60, 300, 1800].entries()) {
    await waitForCount(endpoint.path, 3 + index)
    await expect.poll(() => [log().status, log().retryCount]).toEqual(['RETRYING', index + 1])
    expect(waitSeconds()).toBeGreaterThan(wait - 30)
    expect(waitSeconds()).toBeLessThanOrEqual(wait)
    skipWait()
  }
  await waitForCount(endpoint.path, 6)
  await expect.poll(() => log().status).toBe('FAILED')
  expect(await received(trap)).toEqual([])

  // 画面から再送して成功
  await respondWith(endpoint.path, { status: 200 })
  entries = await openLogs(admin, 'teams', slug, endpoint)
  await expect(entries.first()).toContainText(outgoing.failed!)
  await expect(entries.first()).toContainText('HTTP 302')
  await expect(entries.first()).toContainText(reasons.http_status!)
  await expect(entries.first()).toContainText(outgoing.retry_count!.replace('{count}', '3'))
  await shot(admin, info, 'failed')
  await named(entries.first(), outgoing.retry!).click()
  await toast(admin, outgoing.retried!)
  const all = await waitForCount(endpoint.path, 7)
  expect(new Set(all.slice(2).map((r) => r.headers['x-mannschaft-event-id'])).size).toBe(1)
  await expect.poll(() => log().status).toBe('SUCCESS')
  // 引き出しを開いたまま、更新ボタンで結果を見る
  await named(admin.locator('.p-drawer'), outgoing.refresh_deliveries!).click()
  await expect(entries.filter({ hasText: outgoing.succeeded! })).toHaveCount(2)

  // 再送を待つ間に見せられなくなった分は、送らずに終え、その理由を出す
  await respondWith(endpoint.path, { status: 500 })
  await saveSchedule(admin, 'teams', slug, id, `再送の予定（3回目） ${run}`)
  await waitForCount(endpoint.path, 8)
  await expect.poll(() => log().status).toBe('RETRYING')
  await api(admin, 'PATCH', `/api/v1/teams/${slug}/schedules/${id}`, { minViewRole: 'ADMIN_ONLY' })
  skipWait()
  await expect.poll(() => log().status, { timeout: 30_000 }).toBe('FAILED')
  entries = await openLogs(admin, 'teams', slug, endpoint)
  await expect(entries.first()).toContainText(reasons.no_longer_deliverable!)
  await expect(entries.first()).toContainText(outgoing.retry_count!.replace('{count}', '0'))
  await shot(admin, info, 'no-longer-deliverable')
  expect(await received(endpoint.path)).toHaveLength(8)
  await cleanup(admin, [endpoint])
  await admin.context().close()
})

test('ロール横断: ADMIN 以外は画面を開けず、権限の無い利用者は API も拒否される', async ({ browser }) => {
  const admin = await login(browser, TEAM_ADMIN)
  const team = await adminScope(admin, 'teams')
  const endpoint = await register(admin, 'teams', team.slug, 'roles', [outgoing.event_schedule_updated!])
  const id = await createSchedule(admin, 'teams', team.slug, `権限の予定 ${run}`)
  await saveSchedule(admin, 'teams', team.slug, id, `権限の予定（変更） ${run}`)
  await waitForCount(endpoint.path, 1)
  await expect.poll(() => logs(endpoint.id)[0]!.status).toBe('SUCCESS')
  const calls = [
    ['GET', `/api/webhooks/endpoints?scopeType=TEAM&scopeId=${team.id}`],
    ['GET', `/api/webhooks/endpoints/${endpoint.id}`],
    ['GET', `/api/webhooks/endpoints/${endpoint.id}/deliveries`],
    ['POST', `/api/webhooks/deliveries/${logs(endpoint.id)[0]!.id}/retry`],
  ] as const
  const [[deputy]] = sql("SELECT id FROM users WHERE display_name = '佐藤花子'") as [[string]]
  await api(admin, 'PATCH', `/api/v1/teams/${team.slug}/members/${deputy}/role`, { roleId: 3 })
  try {
    for (const [email, status] of [
      [DEPUTY, null], [MEMBER, 403], [SUPPORTER, 403], [OTHER_TEAM_ADMIN, 403], [OPERATOR, 403], [null, 401],
    ] as const) {
      const page = await login(browser, email)
      const webhookCalls: string[] = []
      page.on('request', (r) => {
        if (/\/api\/(webhooks|api-keys)/.test(r.url())) webhookCalls.push(r.url())
      })
      await page.goto(`/teams/${team.slug}/webhooks`, { waitUntil: 'domcontentloaded', timeout: 180_000 })
      if (email) await expect(page.getByTestId('scope-not-found'), `${email} の画面`).toBeVisible({ timeout: 60_000 })
      else await page.waitForURL(/\/login/, { timeout: 60_000 })
      expect(webhookCalls, `${email} の画面が呼んだ API`).toEqual([])
      // 副管理者の API の可否は権限の設計が決まるまで固定しない（検証記録に現在の応答を書く）
      if (status) {
        for (const [method, path] of calls) {
          expect((await page.request.fetch(`${BE}${path}`, { method })).status(), `${email} ${method} ${path}`).toBe(status)
        }
      }
      await page.context().close()
    }
  } finally {
    await api(admin, 'PATCH', `/api/v1/teams/${team.slug}/members/${deputy}/role`, { roleId: 4 })
  }
  expect(await received(endpoint.path)).toHaveLength(1)
  await cleanup(admin, [endpoint])
  await admin.context().close()
})
