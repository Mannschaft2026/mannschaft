/**
 * 申請者が自分の参加申請を一覧・追跡する導線 — 実機 E2E（CMP-260910-1118 / 取消は CMP-260909-1033）
 *
 * 固定すること:
 *   MJR-E2E-01 [申請者] 組織詳細で参加申請 → 別画面（ダッシュボード）へ移動 → マイページのカード
 *              「自分の参加申請」から一覧へ辿り着き、申請先の名前・「承認待ち」が見え、
 *              申請先の名前から組織ページへ戻れる（URL を覚えていなくても辿れる）
 *   MJR-E2E-02 [他人] 別ユーザーの一覧には、その申請が出ない（本人限定）
 *   MJR-E2E-03 [申請者] 一覧から「取り消す → 確認」で取消でき、「取消済み」になる。
 *              組織ページへ戻ると再び「参加申請」ボタンが押せる（取消後の再申請可）
 *
 * 方針（`.claude/commands/実機.md` §3）:
 *   - 対象操作（申請・一覧への到達・取消）はすべてブラウザ操作で踏む。
 *     API 利用はログイン補助・前提データ作成（PUBLIC 組織の払い出し）・後始末に限る。
 *   - 一覧への到達は、マイページのカード（画面上の導線）をクリックして踏む。
 *
 * テストユーザー:
 *   組織作成者(ADMIN) : e2e-user@test.mannschaft.local
 *   申請者            : e2e-dummy-1@test.mannschaft.local
 *   他人              : e2e-dummy-2@test.mannschaft.local
 *
 * 後始末: 検証用組織を論理削除する。join_requests の行は削除 API が無いため残る
 *   （`join-request-roles.spec.ts` と同じ制約。毎回新しい組織を払い出して隔離する）。
 *
 * 実行方法（BE 8081 / FE 3001 が起動済みの状態で）:
 *   BASE_URL=http://localhost:3001 API_BASE_URL=http://localhost:8081 \
 *     npx playwright test tests/e2e/real/my-join-requests.real.spec.ts \
 *     --config playwright-real.config.ts --project chromium-real
 */

import {
  test,
  expect,
  request as pwRequest,
  type APIRequestContext,
  type Page,
} from '@playwright/test'
import { waitForHydration } from '../helpers/wait'

test.use({ storageState: { cookies: [], origins: [] } })
test.describe.configure({ mode: 'serial' })

const BE = process.env.API_BASE_URL ?? process.env.BE_ORIGIN ?? 'http://localhost:8080'
const BE_API = `${BE}/api/v1`

const OWNER_EMAIL = 'e2e-user@test.mannschaft.local'
const APPLICANT_EMAIL = 'e2e-dummy-1@test.mannschaft.local'
const OTHER_EMAIL = 'e2e-dummy-2@test.mannschaft.local'
const PASSWORD = 'TestPass2026!'
/** 一覧の1行（`my-join-request-{UUID}`）。行内の `my-join-request-status` 等には当てない。 */
const REQUEST_ROW = /^my-join-request-[0-9a-f]{8}-[0-9a-f]{4}-/

async function apiLogin(api: APIRequestContext, email: string): Promise<string> {
  const res = await api.post(`${BE_API}/auth/login`, { data: { email, password: PASSWORD } })
  expect(res.status(), `apiLogin(${email}) は 200`).toBe(200)
  const json = (await res.json()) as { data: { accessToken: string } }
  return json.data.accessToken
}

function authHeaders(token: string): Record<string, string> {
  return { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
}

async function loginUI(page: Page, email: string): Promise<void> {
  await page.goto('/login')
  await waitForHydration(page)
  const emailInput = page.locator('input#email')
  await emailInput.click()
  await emailInput.pressSequentially(email, { delay: 10 })
  const passwordInput = page.locator('input[type="password"]')
  await passwordInput.click()
  await passwordInput.pressSequentially(PASSWORD, { delay: 10 })
  await page.getByRole('button', { name: 'ログイン', exact: true }).click()
  await page.waitForURL((url) => !url.pathname.includes('/login'), { timeout: 30_000, waitUntil: 'commit' })
}

/** マイページのカード（画面上の導線）から「自分の参加申請」一覧へ入る。 */
async function openMyJoinRequestsFromMyPage(page: Page): Promise<void> {
  await page.goto('/my', { waitUntil: 'commit' })
  await waitForHydration(page)
  const card = page.locator('a[href="/my/join-requests"]')
  await expect(card, 'マイページに「自分の参加申請」カードがある').toBeVisible({ timeout: 30_000 })
  await expect(card).toContainText('自分の参加申請')
  await card.click()
  await page.waitForURL((url) => url.pathname === '/my/join-requests', { timeout: 20_000 })
  await expect(page.getByTestId('my-join-requests')).toBeVisible({ timeout: 20_000 })
}

let sharedApi: APIRequestContext
let ownerToken: string
let orgSlug: string
let orgName: string
let orgId: number

test.beforeAll(async () => {
  sharedApi = await pwRequest.newContext()
  ownerToken = await apiLogin(sharedApi, OWNER_EMAIL)
  const stamp = Date.now().toString().slice(-9)
  orgSlug = `mjr-e2e-${stamp}`
  orgName = `MJR-E2E-${stamp}`
  const res = await sharedApi.post(`${BE_API}/organizations`, {
    headers: authHeaders(ownerToken),
    data: { name: orgName, orgType: 'COMMUNITY', visibility: 'PUBLIC', slug: orgSlug, confirmDuplicate: true },
  })
  expect(res.status(), '検証用 PUBLIC 組織の作成は 201').toBe(201)
  orgId = ((await res.json()) as { data: { numericId: number } }).data.numericId
})

test.afterAll(async () => {
  try {
    const orgRes = await sharedApi.delete(`${BE_API}/organizations/${orgSlug}`, { headers: authHeaders(ownerToken) })
    expect(orgRes.status(), `検証用組織の削除は 204（実際: ${orgRes.status()}）`).toBe(204)
  }
  finally {
    await sharedApi.dispose()
  }
})

test('MJR-E2E-01: [申請者] 申請 → 別画面へ移動 → マイページから自分の申請一覧へ辿り着き、申請先へ戻れる', async ({ page }) => {
  test.setTimeout(150_000)
  await loginUI(page, APPLICANT_EMAIL)

  // 申請（ブラウザ操作）
  await page.goto(`/organizations/${orgSlug}`, { waitUntil: 'commit' })
  await waitForHydration(page)
  const applyButton = page.getByTestId('join-request-apply-button')
  await expect(applyButton).toBeEnabled({ timeout: 30_000 })
  const [created] = await Promise.all([
    page.waitForResponse(
      (r) => r.url().includes(`/organizations/${orgId}/join-requests`) && r.request().method() === 'POST',
      { timeout: 20_000 },
    ),
    applyButton.click(),
  ])
  expect(created.status(), '参加申請 API は 201').toBe(201)
  await expect(page.getByTestId('join-request-pending')).toBeVisible({ timeout: 15_000 })

  // 別画面へ移動（申請した組織の URL から離れる）
  await page.goto('/dashboard', { waitUntil: 'commit' })
  await waitForHydration(page)

  // マイページのカードから一覧へ
  await openMyJoinRequestsFromMyPage(page)
  const row = page.getByTestId(REQUEST_ROW).filter({ hasText: orgName })
  await expect(row, '一覧に申請先の組織が出る').toHaveCount(1, { timeout: 20_000 })
  await expect(row.getByTestId('my-join-request-status')).toHaveText('承認待ち')
  await expect(row).toContainText('組織')

  // 申請先の名前から組織ページへ戻れる
  await row.getByTestId('my-join-request-scope-link').click()
  await page.waitForURL((url) => url.pathname === `/organizations/${orgSlug}`, { timeout: 20_000 })
  await expect(page.getByTestId('join-request-pending')).toBeVisible({ timeout: 30_000 })

  await page.screenshot({ path: 'test-results/mjr-e2e-01-reached-from-mypage.png', fullPage: true })
})

test('MJR-E2E-02: [他人] 別ユーザーの一覧には申請者の申請が出ない', async ({ page }) => {
  test.setTimeout(90_000)
  await loginUI(page, OTHER_EMAIL)
  const [listResp] = await Promise.all([
    page.waitForResponse((r) => r.url().endsWith('/api/v1/me/join-requests') && r.request().method() === 'GET',
      { timeout: 30_000 }),
    openMyJoinRequestsFromMyPage(page),
  ])
  expect(listResp.status()).toBe(200)
  await expect(
    page.getByTestId(REQUEST_ROW).filter({ hasText: orgName }),
    '他人の申請は一覧に出ない',
  ).toHaveCount(0)
})

test('MJR-E2E-03: [申請者] 一覧から取消でき「取消済み」になり、組織ページで再申請できる', async ({ page }) => {
  test.setTimeout(120_000)
  await loginUI(page, APPLICANT_EMAIL)
  await openMyJoinRequestsFromMyPage(page)

  const row = page.getByTestId(REQUEST_ROW).filter({ hasText: orgName })
  await expect(row.getByTestId('my-join-request-status')).toHaveText('承認待ち', { timeout: 20_000 })
  await row.getByTestId('my-join-request-withdraw-button').click()
  const [withdrawn] = await Promise.all([
    page.waitForResponse(
      (r) => r.url().includes(`/organizations/${orgId}/join-requests/`) && r.url().endsWith('/withdraw'),
      { timeout: 20_000 },
    ),
    row.getByTestId('my-join-request-withdraw-confirm-button').click(),
  ])
  expect(withdrawn.status(), '取消 API は 200').toBe(200)
  await expect(row.getByTestId('my-join-request-status')).toHaveText('取消済み', { timeout: 20_000 })
  await expect(row.getByTestId('my-join-request-withdraw-button')).toHaveCount(0)

  await row.getByTestId('my-join-request-scope-link').click()
  await page.waitForURL((url) => url.pathname === `/organizations/${orgSlug}`, { timeout: 20_000 })
  await expect(page.getByTestId('join-request-withdrawn'), '組織ページでも取り消した旨が出る').toBeVisible({ timeout: 30_000 })
  await expect(page.getByTestId('join-request-apply-button'), '取消後は再申請できる').toBeEnabled({ timeout: 15_000 })

  await page.screenshot({ path: 'test-results/mjr-e2e-03-withdrawn.png', fullPage: true })
})
