import { execSync } from 'node:child_process'
import { test, expect, type Browser, type BrowserContext, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * 戦役 Z-B（F10.9 本人承認制のサポート閲覧）の実機E2E。実 BE・実 FE・実 DB、モックなし（page.route は使わない）。
 *
 * 専用設定 playwright-z-b-support-access.config.ts でだけ流す（利用者の登録・有効化・運営権限の付与を SQL で行うため、
 * 共有 DB では流さない。検証専用の DB を使い、終わったら DB ごと捨てる）。
 *
 * API を使うのは次だけ（対象操作は画面のクリック・入力・送信で行う）:
 * - ログイン（loginViaApi）
 * - 前提: 利用者の登録（POST /auth/register）、本人の目安箱投稿（運営の導線の入口）、本人のプラットフォーム会員証の発行
 * - 前提（SQL）: 登録した利用者の有効化（メール確認の代わり）、第二の運営アカウントへの SYSTEM_ADMIN 付与、
 *   期限切れの再現（expires_at を過去へ。24時間待つ代わり）
 * - 補助（IDOR の確認）: 画面に grant ID の URL が無いため、他人・他運営・権限なしが grant ID を直に投げた応答を API で確かめる
 * - 後始末: 開いている依頼の撤回
 *
 * 必須の環境変数:
 * - BASE_URL / API_BASE_URL: 検証用 FE・BE（本陣 3000/8080 は使わない）
 * - SUPPORT_ACCESS_E2E_MYSQL: 検証用 DB に SQL を標準入力で流すコマンド（例: `docker exec -i <コンテナ> mysql -u... -p... mannschaft`）
 * 任意: SUPPORT_ACCESS_E2E_GENERAL_EMAIL / _ORG_ADMIN_EMAIL / _OPERATOR_EMAIL（既定は seed-e2e-data.js の e2e-user / e2e-admin / e2e-operator。パスワードは TestPass2026!）
 */

const API = process.env.API_BASE_URL ?? ''
const MYSQL = process.env.SUPPORT_ACCESS_E2E_MYSQL ?? ''
const SEED_PASSWORD = process.env.SUPPORT_ACCESS_E2E_SEED_PASSWORD ?? 'TestPass2026!'
const OPERATOR = { email: process.env.SUPPORT_ACCESS_E2E_OPERATOR_EMAIL ?? 'e2e-operator@test.mannschaft.local', password: SEED_PASSWORD }
const GENERAL = { email: process.env.SUPPORT_ACCESS_E2E_GENERAL_EMAIL ?? 'e2e-user@test.mannschaft.local', password: SEED_PASSWORD }
const ORG_ADMIN = { email: process.env.SUPPORT_ACCESS_E2E_ORG_ADMIN_EMAIL ?? 'e2e-admin@test.mannschaft.local', password: SEED_PASSWORD }

const RUN = Date.now().toString(36)
const NEW_PASSWORD = 'SaE2ePass2026!x'
const TARGET_A = { email: `sa-a-${RUN}@test.mannschaft.local`, password: NEW_PASSWORD, last: '代理', first: `花子${RUN}` }
const TARGET_B = { email: `sa-b-${RUN}@test.mannschaft.local`, password: NEW_PASSWORD, last: '別人', first: `太郎${RUN}` }
const OPERATOR2 = { email: `sa-op2-${RUN}@test.mannschaft.local`, password: NEW_PASSWORD, last: '第二', first: `運営${RUN}` }
const A_NAME = `${TARGET_A.last}${TARGET_A.first}`

const REASON_1 = `表示崩れの再現確認のため、ダッシュボードと会員証の画面を見せてください（${RUN}）`
const REASON_2 = `期限切れの確認のための二回目の依頼です（${RUN}）`
const REASON_3 = `拒否の確認のための三回目の依頼です（${RUN}）`
const FEEDBACK_TITLE = `ダッシュボードが崩れる ${RUN}`

function sql(query: string): string {
  if (!MYSQL) throw new Error('SUPPORT_ACCESS_E2E_MYSQL（検証用 DB に SQL を流すコマンド）が未設定です')
  return execSync(`${MYSQL} -N -B`, { input: query, encoding: 'utf8', stdio: ['pipe', 'pipe', 'ignore'] }).trim()
}
const esc = (v: string) => v.replace(/'/g, "''")
function grantRow(id: string): { status: string; endedReason: string; validSeconds: string } {
  const [status = '', endedReason = '', validSeconds = ''] = sql(
    `SELECT status, IFNULL(ended_reason,''), IFNULL(TIMESTAMPDIFF(SECOND, decided_at, expires_at),'') FROM support_access_grants WHERE id = UUID_TO_BIN('${esc(id)}');`,
  ).split('\t')
  return { status, endedReason, validSeconds }
}
function latestGrantId(operatorId: number, targetId: number): string {
  return sql(`SELECT BIN_TO_UUID(id) FROM support_access_grants WHERE operator_user_id=${operatorId} AND target_user_id=${targetId} ORDER BY requested_at DESC LIMIT 1;`)
}

async function register(browser: Browser, u: { email: string; password: string; last: string; first: string }): Promise<number> {
  const ctx = await browser.newContext()
  const res = await ctx.request.post(`${API}/api/v1/auth/register`, {
    data: {
      email: u.email, password: u.password, lastName: u.last, firstName: u.first, nickname: `${u.last}${u.first}`,
      postalCode: '1000001', birth_date: '1990-04-01', privacyPolicyAccepted: true, privacyPolicyVersion: '1.1.1',
      locale: 'ja', timezone: 'Asia/Tokyo',
    },
  })
  const body = await res.text()
  await ctx.close()
  expect(res.status(), `登録 ${u.email}: ${body}`).toBeLessThan(300)
  // 検証専用 DB で直列に登録するので、直前に増えた行が今の登録（表示名は暗号化される列があるため ID で引く）
  const id = Number(sql(`SELECT MAX(id) FROM users WHERE status='PENDING_VERIFICATION';`))
  expect(id).toBeGreaterThan(0)
  sql(`UPDATE users SET status='ACTIVE', email_verified_at=UTC_TIMESTAMP() WHERE id=${id};`)
  return id
}

type Actor = { ctx: BrowserContext; page: Page; id: number }
async function signIn(browser: Browser, cred: { email: string; password: string }): Promise<Actor> {
  const ctx = await browser.newContext()
  const page = await ctx.newPage()
  await loginViaApi(page, cred)
  const me = await page.request.get(`${API}/api/v1/users/me`)
  return { ctx, page, id: (await me.json()).data.id as number }
}

/** 閲覧中は全読み込みで状態が消えるため、画面内のリンク（左のナビ）で移動する。 */
async function clickNav(page: Page, href: string) {
  await page.locator(`a[href="${href}"]`).first().click()
  await page.waitForURL((url) => url.pathname === href)
}
/** 設定 → 個別設定一覧 → 項目。一覧の開閉は画面内で保たれる（useState）ので、閉じているときだけ開く。 */
async function openSettingsItem(page: Page, href: string) {
  await clickNav(page, '/settings')
  const item = page.locator(`a[href="${href}"]`).first()
  if (!(await item.isVisible())) {
    await page.getByText('個別設定一覧').click()
    await item.waitFor({ state: 'visible' })
  }
  await item.click()
  await page.waitForURL((url) => url.pathname === href)
}
/** ALIC-2: 閲覧中のバナーが上部ヘッダーに重ならない（バナーの下端 <= ヘッダーの上端）。 */
async function expectBannerAboveHeader(page: Page) {
  const banner = await page.getByTestId('support-access-banner').boundingBox()
  const header = await page.locator('header').first().boundingBox()
  expect(banner, 'バナーが無い').not.toBeNull()
  expect(header, 'ヘッダーが無い').not.toBeNull()
  expect(banner!.y + banner!.height).toBeLessThanOrEqual(header!.y + 1)
  await expect(page.locator('header').first().getByRole('button').first()).toBeVisible()
}
/** ALIC-4: ボタンの文字が1字ずつ折れていない（1行分の高さに収まる）。 */
async function expectSingleLineButtons(page: Page, buttons: ReturnType<Page['locator']>) {
  const count = await buttons.count()
  expect(count).toBeGreaterThan(0)
  for (let i = 0; i < count; i++) {
    const box = await buttons.nth(i).boundingBox()
    expect(box, `ボタン${i}`).not.toBeNull()
    expect(box!.height, `ボタン${i}「${await buttons.nth(i).innerText()}」の高さ`).toBeLessThanOrEqual(48)
    expect(box!.width).toBeGreaterThan(box!.height)
  }
}
/** 証跡のスクリーンショット（SUPPORT_ACCESS_E2E_SHOTS があるときだけ保存する）。 */
async function shot(page: Page, name: string) {
  const dir = process.env.SUPPORT_ACCESS_E2E_SHOTS
  if (dir) await page.screenshot({ path: `${dir}/${name}.png`, fullPage: true })
}
async function gotoReady(page: Page, path: string) {
  await page.goto(path)
  await waitForHydration(page)
}

test.describe.configure({ mode: 'serial' })

test.describe('F10.9 サポート閲覧 実機E2E', () => {
  let op: Actor, op2: Actor, a: Actor, b: Actor, general: Actor, orgAdmin: Actor
  let grant1 = ''
  let cardId = 0

  test.beforeAll(async ({ browser }) => {
    test.setTimeout(240_000)
    const aId = await register(browser, TARGET_A)
    await register(browser, TARGET_B)
    const op2Id = await register(browser, OPERATOR2)
    sql(`INSERT INTO user_roles (user_id, role_id, team_id, organization_id, granted_by, created_at, updated_at) VALUES (${op2Id}, 1, NULL, NULL, 1, UTC_TIMESTAMP(), UTC_TIMESTAMP());`)
    op = await signIn(browser, OPERATOR)
    op2 = await signIn(browser, OPERATOR2)
    a = await signIn(browser, TARGET_A)
    b = await signIn(browser, TARGET_B)
    general = await signIn(browser, GENERAL)
    orgAdmin = await signIn(browser, ORG_ADMIN)
    expect(a.id).toBe(aId)
    // 前提: 本人の目安箱投稿（運営の導線の入口）とプラットフォーム会員証
    const fb = await a.page.request.post(`${API}/api/v1/feedbacks`, {
      data: { scopeType: 'GENERAL', category: 'BUG', title: FEEDBACK_TITLE, body: 'ダッシュボードの表示が崩れます', isAnonymous: false },
    })
    expect(fb.status()).toBe(201)
    const card = await a.page.request.post(`${API}/api/v1/member-cards/platform/me`)
    expect(card.ok()).toBeTruthy()
    cardId = (await card.json()).data.memberCardId
  })

  test.afterAll(async () => {
    // 後始末: 開いている依頼を撤回（DB ごと捨てる前提だが、共有の運営アカウントの依頼を残さない）
    for (const actor of [op, op2]) {
      if (!actor) continue
      for (const status of ['PENDING', 'APPROVED']) {
        const res = await actor.page.request.get(`${API}/api/v1/system-admin/support-access/grants?status=${status}`)
        if (!res.ok()) continue
        for (const g of (await res.json()).data as { id: string }[]) {
          await actor.page.request.post(`${API}/api/v1/system-admin/support-access/grants/${g.id}/cancel`)
        }
      }
    }
    for (const actor of [op, op2, a, b, general, orgAdmin]) await actor?.ctx.close()
  })

  test('SA-01 運営: 運営ダッシュボード → 目安箱 → 「閲覧許可を依頼」から依頼を出す（理由は10字以上）', async () => {
    const p = op.page
    await gotoReady(p, '/system-admin')
    await p.locator('a[href="/system-admin/feedbacks"]').first().click()
    await p.waitForURL('**/system-admin/feedbacks')
    const row = p.locator('tr', { hasText: FEEDBACK_TITLE })
    await row.getByTestId('feedback-request-support-access').click()
    await p.waitForURL('**/system-admin/support-access')
    const dialog = p.getByTestId('support-access-create-dialog')
    await expect(dialog).toBeVisible()
    await expect(dialog.locator('#sa-target')).toHaveValue(String(a.id))
    // 9字では送れない
    await p.getByTestId('support-access-reason').fill('短い理由です。。')
    await expect(p.getByTestId('support-access-submit')).toBeDisabled()
    await p.getByTestId('support-access-reason').fill(REASON_1)
    await p.getByTestId('support-access-submit').click()
    await expect(p.getByText('閲覧許可を依頼しました。本人の許可をお待ちください')).toBeVisible()
    const row1 = p.getByTestId('support-access-table').locator('tr', { hasText: A_NAME })
    await expect(row1).toContainText('依頼中')
    await expect(row1).toContainText('目安箱')
    await shot(p, 'sa01-operator-requested')
    // 許可前は開始ボタンが出ない
    await expect(row1.getByTestId('support-access-start')).toHaveCount(0)
    grant1 = latestGrantId(op.id, a.id)
    expect(grantRow(grant1).status).toBe('PENDING')
    // 補助: 許可前（PENDING）の grant でヘッダーを付けても代理にならない（403 SUPPORT_ACCESS_002）
    const early = await p.request.get(`${API}/api/v1/users/me`, { headers: { 'X-Support-Access-Grant-Id': grant1 } })
    expect(early.status()).toBe(403)
    expect((await early.json()).error.code).toBe('SUPPORT_ACCESS_002')
  })

  test('SA-02 本人: 通知 → 設定 → サポート閲覧の許可で、誤ったパスワードは拒まれ、正しいパスワードで24時間の許可になる', async () => {
    const p = a.page
    await gotoReady(p, '/dashboard')
    await expect(p.getByText('サポート閲覧の許可依頼').first()).toBeVisible({ timeout: 30_000 })
    await openSettingsItem(p, '/settings/support-access')
    await p.waitForURL('**/settings/support-access')
    const item = p.getByTestId('support-access-pending-item').filter({ hasText: REASON_1 })
    await expect(item).toContainText('E2E運営アカウント')
    await expect(item.getByTestId('support-access-reason-text')).toHaveText(REASON_1)
    await item.getByTestId('support-access-approve').click()
    const pw = p.locator(`input[id^="sa-pw-"]`)
    await pw.fill('WrongPass2026!')
    await p.getByTestId('support-access-approve-password').click()
    await expect(p.getByTestId('support-access-panel-error')).toBeVisible()
    expect(grantRow(grant1).status).toBe('PENDING')
    await pw.fill(TARGET_A.password)
    await p.getByTestId('support-access-approve-password').click()
    await expect(p.getByText('許可しました。許可から24時間だけ、運営は閲覧のみで確認できます')).toBeVisible()
    const active = p.getByTestId('support-access-active-item').filter({ hasText: REASON_1 })
    await expect(active).toContainText('許可の期限')
    await expect(p.getByTestId('support-access-pending')).toContainText('届いている依頼はありません')
    const row = grantRow(grant1)
    expect(row.status).toBe('APPROVED')
    expect(row.validSeconds).toBe('86400')
    await shot(p, 'sa02-target-approved')
  })

  test('SA-03 他アカウント: 別の利用者には A の依頼・許可・記録が出ず、grant ID を直に投げても 404', async () => {
    const p = b.page
    await gotoReady(p, '/settings/support-access')
    await expect(p.getByTestId('support-access-pending')).toContainText('届いている依頼はありません')
    await expect(p.getByTestId('support-access-active')).toContainText('有効な許可はありません')
    await expect(p.getByTestId('support-access-logs')).toContainText('閲覧記録はありません')
    await expect(p.getByText(REASON_1)).toHaveCount(0)
    await shot(p, 'sa03-other-user-empty')
    for (const action of ['revoke', 'deny']) {
      const res = await p.request.post(`${API}/api/v1/me/support-access/grants/${grant1}/${action}`, { data: {} })
      expect(res.status(), action).toBe(404)
      expect((await res.json()).error.code).toBe('SUPPORT_ACCESS_001')
    }
    const logs = await p.request.get(`${API}/api/v1/me/support-access/logs?grantId=${grant1}`)
    expect(logs.ok() ? (await logs.json()).data.length : 0).toBe(0)
    expect(grantRow(grant1).status).toBe('APPROVED')
  })

  test('SA-04 他の運営: 別の運営者の一覧に出ず、開始・詳細・代理ヘッダーは 404', async () => {
    const p = op2.page
    await gotoReady(p, '/system-admin/support-access')
    await expect(p.getByTestId('support-access-table')).toContainText('依頼はありません')
    await expect(p.getByText(A_NAME)).toHaveCount(0)
    await shot(p, 'sa04-other-operator-empty')
    const detail = await p.request.get(`${API}/api/v1/system-admin/support-access/grants/${grant1}`)
    expect(detail.status()).toBe(404)
    const start = await p.request.post(`${API}/api/v1/system-admin/support-access/grants/${grant1}/sessions`)
    expect(start.status()).toBe(404)
    expect((await start.json()).error.code).toBe('SUPPORT_ACCESS_001')
    const header = await p.request.get(`${API}/api/v1/users/me`, { headers: { 'X-Support-Access-Grant-Id': grant1 } })
    expect(header.status()).toBe(404)
  })

  test('SA-05 権限なし: 一般利用者・組織 ADMIN・未ログインは運営画面に入れず、導線も出ない', async ({ browser }) => {
    for (const [label, actor] of [['一般利用者', general], ['組織ADMIN', orgAdmin]] as const) {
      const p = actor.page
      await gotoReady(p, '/dashboard')
      await expect(p.locator('a[href="/system-admin"]'), label).toHaveCount(0)
      await p.goto('/system-admin/support-access')
      await p.waitForURL('**/dashboard', { timeout: 30_000 })
      await expect(p.getByText('アクセスできません').first(), label).toBeVisible()
      await expect(p.getByText('管理者権限が必要です').first(), label).toBeVisible()
      await shot(p, `sa05-denied-${label}`)
      await expect(p.getByTestId('support-access-table'), label).toHaveCount(0)
      const list = await p.request.get(`${API}/api/v1/system-admin/support-access/grants`)
      expect(list.status(), label).toBe(403)
      const create = await p.request.post(`${API}/api/v1/system-admin/support-access/grants`, { data: { targetUserId: a.id, reason: REASON_1 } })
      expect(create.status(), label).toBe(403)
      const header = await p.request.get(`${API}/api/v1/users/me`, { headers: { 'X-Support-Access-Grant-Id': grant1 } })
      expect(header.status(), label).toBe(403)
    }
    const anon = await browser.newContext()
    const ap = await anon.newPage()
    await ap.goto('/system-admin/support-access')
    await ap.waitForURL('**/login**', { timeout: 30_000 })
    await ap.goto('/settings/support-access')
    await ap.waitForURL('**/login**', { timeout: 30_000 })
    await anon.close()
  })

  test('SA-06 運営: 閲覧を開始すると本人の画面を閲覧のみで見られ、QR（持ち出し）と書込と本人承認の画面は拒否される', async () => {
    const p = op.page
    await gotoReady(p, '/dashboard')
    await expect(p.getByText('サポート閲覧が許可されました').first()).toBeVisible({ timeout: 30_000 })
    await gotoReady(p, '/system-admin/support-access')
    const row = p.getByTestId('support-access-table').locator('tr', { hasText: A_NAME })
    await expect(row).toContainText('許可済み')
    await row.getByTestId('support-access-start').click()
    await p.waitForURL('**/dashboard')
    const banner = p.getByTestId('support-access-banner')
    await expect(banner).toContainText(`${A_NAME} さんの画面を閲覧中`)
    await expect(banner).toContainText('閲覧のみ（変更はできません）')
    await expect(banner).toContainText(/残り 23時間\d+分/)
    // 本人宛の通知（本人のデータ）が見える
    await expect(p.getByText('サポート閲覧が開始されました').first()).toBeVisible({ timeout: 30_000 })
    await shot(p, 'sa06-viewing-dashboard')
    // ALIC-2: バナーがヘッダー（ロゴ・検索・通知・ログアウト）を覆い隠さない（PC・スマホ幅）
    await p.setViewportSize({ width: 1280, height: 800 })
    await expectBannerAboveHeader(p)
    await p.screenshot({ path: `${process.env.SUPPORT_ACCESS_E2E_SHOTS ?? test.info().outputDir}/alic2-viewing-1280.png` })
    for (const width of [390, 360]) {
      await p.setViewportSize({ width, height: 844 })
      await expectBannerAboveHeader(p)
      await p.screenshot({ path: `${process.env.SUPPORT_ACCESS_E2E_SHOTS ?? test.info().outputDir}/alic2-viewing-${width}.png` })
    }
    await p.setViewportSize({ width: 1280, height: 800 })

    // 会員証: 一覧（本人の会員証）は見えるが、QR は持ち出しとして 403 SUPPORT_ACCESS_004
    const qr = p.waitForResponse((r) => r.url().endsWith(`/api/v1/member-cards/${cardId}/qr`))
    await openSettingsItem(p, '/settings/member-cards')
    await p.waitForURL('**/settings/member-cards')
    const qrRes = await qr
    expect(qrRes.status()).toBe(403)
    expect((await qrRes.json()).error.code).toBe('SUPPORT_ACCESS_004')
    expect(qrRes.request().headers()['x-support-access-grant-id']).toBe(grant1)
    await expect(p.getByText('QRコードの取得に失敗しました').first()).toBeVisible()
    await expect(p.locator('main').last()).toContainText('プラットフォーム')

    // 書込（一時停止）: 拒否され、会員証の状態は変わらない
    const before = sql(`SELECT status FROM member_cards WHERE id=${cardId};`)
    const write = p.waitForResponse((r) => r.request().method() !== 'GET' && r.url().includes(`/api/v1/member-cards/${cardId}/suspend`))
    await p.getByRole('button', { name: '一時停止' }).first().click()
    const writeRes = await write
    expect(writeRes.status()).toBe(403)
    expect((await writeRes.json()).error.code).toBe('SUPPORT_ACCESS_003')
    await expect(p.getByText('サポート閲覧中は閲覧のみです。変更・投稿・削除・送信はできません').first()).toBeVisible()
    await shot(p, 'sa06-member-cards-readonly')
    expect(sql(`SELECT status FROM member_cards WHERE id=${cardId};`)).toBe(before)

    // 本人承認の画面（自己許可の抜け道）は代理中は開けない
    const self = p.waitForResponse((r) => r.url().includes('/api/v1/me/support-access/grants'))
    await openSettingsItem(p, '/settings/support-access')
    await p.waitForURL('**/settings/support-access')
    const selfRes = await self
    expect(selfRes.status()).toBe(403)
    expect((await selfRes.json()).error.code).toBe('SUPPORT_ACCESS_004')
    await expect(p.getByText('読み込めませんでした')).toBeVisible()
    await expect(p.getByTestId('support-access-approve')).toHaveCount(0)
    await shot(p, 'sa06-self-approval-blocked')
    await expect(banner).toBeVisible()
  })

  test('SA-07 本人: 閲覧開始の通知と、閲覧記録（運営者名・画面のパス）が自分の設定画面に出る', async () => {
    const p = a.page
    await gotoReady(p, '/dashboard')
    await expect(p.getByText('サポート閲覧が開始されました').first()).toBeVisible({ timeout: 30_000 })
    await openSettingsItem(p, '/settings/support-access')
    const logs = p.getByTestId('support-access-logs')
    await expect(logs).toContainText('E2E運営アカウント')
    await expect(logs).toContainText(`/api/v1/member-cards/${cardId}/qr`)
    await expect(logs).toContainText('/api/v1/member-cards/my')
    await shot(p, 'sa07-target-logs')
  })

  test('SA-08 運営: バナーで閲覧を終了すると運営画面に戻り、詳細の閲覧記録に開始・閲覧・拒否・終了が残る', async () => {
    const p = op.page
    // ALIC-1: 終了の直後に画面の例外（Cannot read properties of undefined (reading 'visible')）が出ない
    const pageErrors: string[] = []
    const onPageError = (e: Error) => pageErrors.push(e.message)
    p.on('pageerror', onPageError)
    const ended = p.waitForResponse((r) => r.url().endsWith('/sessions/end') && r.request().method() === 'POST')
    await p.getByTestId('support-access-banner-end').click()
    expect((await ended).status()).toBe(204)
    await p.waitForURL('**/system-admin/support-access', { timeout: 30_000 })
    await waitForHydration(p)
    await expect(p.getByTestId('support-access-banner')).toHaveCount(0)
    // 本人の画面の名残（本人宛の通知）が運営画面に出ない
    await expect(p.getByText('サポート閲覧が開始されました')).toHaveCount(0)
    p.off('pageerror', onPageError)
    expect(pageErrors).toEqual([])
    const row = p.getByTestId('support-access-table').locator('tr', { hasText: A_NAME })
    await row.getByRole('button', { name: '詳細' }).click()
    const logs = p.getByTestId('support-access-logs')
    for (const kind of ['閲覧開始', '閲覧', '拒否された操作', '閲覧終了']) await expect(logs).toContainText(kind)
    await expect(p.getByTestId('support-access-detail-dialog')).toContainText(REASON_1)
    await shot(p, 'sa08-operator-detail-logs')
    expect(sql(`SELECT COUNT(*) FROM support_access_logs WHERE grant_id=UUID_TO_BIN('${grant1}') AND event_kind='DENIED' AND deny_code='SUPPORT_ACCESS_004';`)).not.toBe('0')
    await p.keyboard.press('Escape')
    // 終了後は同じ grant でもヘッダーは効かない（閲覧開始の前・終了の後は 403）
    const after = await p.request.get(`${API}/api/v1/users/me`, { headers: { 'X-Support-Access-Grant-Id': grant1 } })
    expect(after.status()).toBe(403)
  })

  test('ALIC-3 本人: 自分の閲覧記録で、開始・終了の行に種別が出る（日時と運営者以外が空欄の行にならない）', async () => {
    const p = a.page
    await gotoReady(p, '/settings/support-access')
    const logs = p.getByTestId('support-access-logs')
    await expect(logs.locator('th', { hasText: '種別' })).toBeVisible()
    const kinds = logs.getByTestId('support-access-log-kind')
    await expect(kinds.filter({ hasText: '閲覧開始' }).first()).toBeVisible()
    await expect(kinds.filter({ hasText: '閲覧終了' }).first()).toBeVisible()
    await expect(kinds.filter({ hasText: '拒否された操作' }).first()).toBeVisible()
    // どの行も種別が空ではない
    const texts = await kinds.allInnerTexts()
    expect(texts.length).toBeGreaterThan(0)
    for (const text of texts) expect(text.trim()).not.toBe('')
    await shot(p, 'alic3-target-logs-kinds')
  })

  test('SA-09 同じ許可で閲覧を再開 → 本人が取り消すと、運営の次の操作で閲覧が終わり「本人が取消」になる', async () => {
    const p = op.page
    const row = p.getByTestId('support-access-table').locator('tr', { hasText: A_NAME })
    await row.getByTestId('support-access-start').click()
    await p.waitForURL('**/dashboard')
    await expect(p.getByTestId('support-access-banner')).toBeVisible()

    // 本人が取り消す（画面）
    const ap = a.page
    await gotoReady(ap, '/settings/support-access')
    const active = ap.getByTestId('support-access-active-item').filter({ hasText: REASON_1 })
    await active.getByTestId('support-access-revoke').click()
    await ap.getByTestId('support-access-revoke-confirm').click()
    await expect(ap.getByText('許可を取り消しました')).toBeVisible()
    await expect(ap.getByTestId('support-access-active')).toContainText('有効な許可はありません')
    expect(grantRow(grant1)).toMatchObject({ status: 'REVOKED', endedReason: 'USER_REVOKED' })

    // 運営の次の操作（画面内の移動）から BE が拒否する（SUPPORT_ACCESS_002）
    const denied = p.waitForResponse((r) => r.status() === 403 && !!r.request().headers()['x-support-access-grant-id'])
    await clickNav(p, '/calendar')
    expect((await (await denied).json()).error.code).toBe('SUPPORT_ACCESS_002')
    await expect(p.getByText('サポート閲覧の許可が有効ではありません。閲覧を終了します').first()).toBeVisible()
    // 運営の一覧（読み直し）では「本人が取消」になり、開始できない。バナーの後始末は SA-12 で確かめる
    await gotoReady(p, '/system-admin/support-access')
    await expect(p.getByTestId('support-access-banner')).toHaveCount(0)
    const row2 = p.getByTestId('support-access-table').locator('tr', { hasText: A_NAME }).filter({ hasText: '本人が取消' })
    await expect(row2).toContainText('本人が許可を取り消しました')
    await expect(row2.getByTestId('support-access-start')).toHaveCount(0)
    await shot(p, 'sa09-operator-list-revoked')
  })

  test('SA-10 期限切れ: 新しい依頼（運営画面から直接）→ 許可 → 閲覧中に期限が過ぎると閲覧が終わり、開始もできない', async () => {
    const p = op.page
    await gotoReady(p, '/system-admin/support-access')
    await p.getByTestId('support-access-request').click()
    await p.locator('#sa-target').fill(String(a.id))
    await p.getByTestId('support-access-reason').fill(REASON_2)
    await p.getByTestId('support-access-submit').click()
    await expect(p.getByText('閲覧許可を依頼しました。本人の許可をお待ちください')).toBeVisible()
    const grant2 = latestGrantId(op.id, a.id)
    expect(grant2).not.toBe(grant1)

    const ap = a.page
    await gotoReady(ap, '/settings/support-access')
    const item = ap.getByTestId('support-access-pending-item').filter({ hasText: REASON_2 })
    await item.getByTestId('support-access-approve').click()
    await ap.locator('input[id^="sa-pw-"]').fill(TARGET_A.password)
    await ap.getByTestId('support-access-approve-password').click()
    await expect(ap.getByTestId('support-access-active-item').filter({ hasText: REASON_2 })).toBeVisible()

    await gotoReady(p, '/system-admin/support-access')
    const row = p.getByTestId('support-access-table').locator('tr', { hasText: A_NAME }).filter({ hasText: '許可済み' })
    await row.getByTestId('support-access-start').click()
    await p.waitForURL('**/dashboard')
    await expect(p.getByTestId('support-access-banner')).toBeVisible()

    // 24時間の経過の代わりに期限を過去にする（前提の操作）
    sql(`UPDATE support_access_grants SET expires_at = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND WHERE id=UUID_TO_BIN('${grant2}');`)
    const denied = p.waitForResponse((r) => r.status() === 403 && !!r.request().headers()['x-support-access-grant-id'])
    await clickNav(p, '/todos')
    expect((await (await denied).json()).error.code).toBe('SUPPORT_ACCESS_002')
    await gotoReady(p, '/system-admin/support-access')
    await expect(p.getByTestId('support-access-banner')).toHaveCount(0)
    await expect(p.getByTestId('support-access-start')).toHaveCount(0)
    await shot(p, 'sa10-operator-list-expired')
    // 本人の画面でも有効な許可から消える
    await gotoReady(ap, '/settings/support-access')
    await expect(ap.getByTestId('support-access-active')).toContainText('有効な許可はありません')
  })

  test('SA-11 拒否: 三回目の依頼を本人がコメント付きで拒否すると、運営の一覧で「拒否」になり開始できない', async () => {
    const p = op.page
    await gotoReady(p, '/system-admin/support-access')
    await p.getByTestId('support-access-request').click()
    await p.locator('#sa-target').fill(String(a.id))
    await p.getByTestId('support-access-reason').fill(REASON_3)
    await p.getByTestId('support-access-submit').click()
    await expect(p.getByText('閲覧許可を依頼しました。本人の許可をお待ちください')).toBeVisible()
    const grant3 = latestGrantId(op.id, a.id)

    const ap = a.page
    await gotoReady(ap, '/settings/support-access')
    const item = ap.getByTestId('support-access-pending-item').filter({ hasText: REASON_3 })
    await item.getByTestId('support-access-deny').click()
    await ap.locator('textarea[id^="sa-deny-"]').fill('今は見せたくありません')
    await ap.getByTestId('support-access-deny-confirm').click()
    await expect(ap.getByText('拒否しました')).toBeVisible()
    expect(grantRow(grant3).status).toBe('DENIED')
    await shot(ap, 'sa11-target-denied')

    await gotoReady(p, '/system-admin/support-access')
    const filtered = p.waitForResponse((r) => r.url().includes('/api/v1/system-admin/support-access/grants?') && r.url().includes('status=DENIED'))
    await p.getByRole('tab', { name: '拒否' }).click()
    expect((await filtered).status()).toBe(200)
    // 拒否タブには拒否の行だけが出る（A の取消・期限切れの行は出ない）
    const rows = p.getByTestId('support-access-table').locator('tbody tr')
    await expect(rows.filter({ hasText: '期限切れ' })).toHaveCount(0)
    await expect(rows.filter({ hasText: '本人が取消' })).toHaveCount(0)
    const row = rows.filter({ hasText: A_NAME })
    await expect(row).toHaveCount(1)
    await expect(row).toContainText('拒否')
    await expect(row.getByTestId('support-access-start')).toHaveCount(0)
    const header = await p.request.get(`${API}/api/v1/users/me`, { headers: { 'X-Support-Access-Grant-Id': grant3 } })
    expect(header.status()).toBe(403)
  })

  test('SA-12 取消を検知したら運営の画面でもバナーが消え、運営画面に戻る（本人の画面と誤認させない）', async () => {
    const p = op.page
    await gotoReady(p, '/system-admin/support-access')
    await p.getByTestId('support-access-request').click()
    await p.locator('#sa-target').fill(String(a.id))
    const reason4 = `取消の検知を確かめる四回目の依頼です（${RUN}）`
    await p.getByTestId('support-access-reason').fill(reason4)
    await p.getByTestId('support-access-submit').click()
    await expect(p.getByText('閲覧許可を依頼しました。本人の許可をお待ちください')).toBeVisible()

    const ap = a.page
    await gotoReady(ap, '/settings/support-access')
    await ap.getByTestId('support-access-pending-item').filter({ hasText: reason4 }).getByTestId('support-access-approve').click()
    await ap.locator('input[id^="sa-pw-"]').fill(TARGET_A.password)
    await ap.getByTestId('support-access-approve-password').click()
    await expect(ap.getByTestId('support-access-active-item').filter({ hasText: reason4 })).toBeVisible()

    await gotoReady(p, '/system-admin/support-access')
    await p.getByTestId('support-access-table').locator('tr', { hasText: A_NAME }).filter({ hasText: '許可済み' }).getByTestId('support-access-start').click()
    await p.waitForURL('**/dashboard')
    await expect(p.getByTestId('support-access-banner')).toBeVisible()

    await ap.getByTestId('support-access-active-item').filter({ hasText: reason4 }).getByTestId('support-access-revoke').click()
    await ap.getByTestId('support-access-revoke-confirm').click()
    await expect(ap.getByText('許可を取り消しました')).toBeVisible()

    const denied = p.waitForResponse((r) => r.status() === 403 && !!r.request().headers()['x-support-access-grant-id'])
    await clickNav(p, '/calendar')
    expect((await (await denied).json()).error.code).toBe('SUPPORT_ACCESS_002')
    // 期待: バナーが消え（BannerのwatchでSUPPORT_ACCESS_002後に運営画面へ戻る）、以後の画面を本人の画面と誤認させない
    try {
      await expect(p.getByTestId('support-access-banner')).toHaveCount(0, { timeout: 15_000 })
      await p.waitForURL('**/system-admin/support-access', { timeout: 15_000 })
    }
    finally {
      await shot(p, 'sa12-after-revoke-detected')
    }
  })

  test('ALIC-4 スマホ幅: 運営のサポート閲覧一覧と目安箱の「閲覧許可を依頼」のボタンが1字ずつ折れない', async () => {
    const p = op.page
    for (const width of [390, 360]) {
      await p.setViewportSize({ width, height: 844 })
      await gotoReady(p, '/system-admin/support-access')
      const table = p.getByTestId('support-access-table')
      // 一覧の取得が終わり、行の操作ボタンが出てから測る
      await expect(table.locator('tbody button').first()).toBeVisible()
      await expectSingleLineButtons(p, table.locator('tbody button'))
      const headers = table.locator('thead th:visible')
      for (let i = 0; i < await headers.count(); i++) {
        const box = await headers.nth(i).boundingBox()
        expect(box!.height, `見出し「${await headers.nth(i).innerText()}」`).toBeLessThanOrEqual(60)
      }
      // 表は画面の幅に収まる（横に送らずに操作ボタンまで見える）
      const tableBox = await table.locator('table').boundingBox()
      expect(tableBox!.x + tableBox!.width).toBeLessThanOrEqual(width + 1)
      await p.screenshot({ path: `${process.env.SUPPORT_ACCESS_E2E_SHOTS ?? test.info().outputDir}/alic4-support-access-${width}.png`, fullPage: true })

      await gotoReady(p, '/system-admin/feedbacks')
      const requestButtons = p.getByTestId('feedback-request-support-access')
      await expect(requestButtons.first()).toBeAttached()
      await requestButtons.first().scrollIntoViewIfNeeded()
      await expectSingleLineButtons(p, requestButtons)
      await p.screenshot({ path: `${process.env.SUPPORT_ACCESS_E2E_SHOTS ?? test.info().outputDir}/alic4-feedbacks-${width}.png` })
    }
    await p.setViewportSize({ width: 1280, height: 800 })
  })
})
