import { expect, test, type Browser, type Locator, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

/**
 * 実機E2E（モックなし・実 BE・実 FE）: CMP-261223-1747 居住実態の年次更新。
 * 画面から作成 → 一覧 → 重複年度の失敗表示 → 締め切り → 締め切り失敗の表示、とロール横断を確かめる。
 *
 * 前提: `backend/scripts/seed-e2e-data.js` を投入した検証専用 DB と、開いた FEATURE_EXTENDED_SCOPE_ENABLED。
 *   組織1: ADMIN=e2e-admin / 組織4: ADMIN=e2e-dummy-1（他テナント） / 組織9: MEMBER=e2e-dummy-6 / 部外者=e2e-outsider
 * 年次更新は削除 API が無く 1組織1年度1件なので、まだ使っていない年度を一覧から選んで作る。
 * API の直接利用はログインと年度選びだけで、対象操作はすべて画面から踏む。
 */
const API = process.env.API_BASE_URL!
const PASSWORD = 'TestPass2026!'
const ORG = 's-f78916b0'
/** e2e-dummy-6 が管理者ではなく MEMBER として所属する組織 */
const MEMBER_ORG = 's-98024ad7'
const dashboardOf = (org: string) => `/organizations/${org}/residence-status/dashboard`
const reviewsApiOf = (org: string) => `/api/v1/organizations/${org}/residence-status/annual-reviews`

interface Review { reviewYear: number, deadlineAt: string, closedAt?: string | null }

async function openAs(browser: Browser, email: string): Promise<Page> {
  const page = await (await browser.newContext()).newPage()
  await loginViaApi(page, { email: `${email}@test.mannschaft.local`, password: PASSWORD }, { apiBaseUrl: API })
  return page
}

async function openTab(page: Page) {
  await page.goto(dashboardOf(ORG))
  await waitForHydration(page)
  // 初回の管理者にだけ出る権限の案内（本件と無関係）は、出たら閉じる
  const later = page.getByRole('button', { name: 'あとで決める' })
  await page.addLocatorHandler(later, () => later.click())
  await page.getByRole('tab', { name: '年次更新' }).click()
}

const row = (page: Page, year: number): Locator =>
  page.getByRole('row').filter({ has: page.getByRole('cell', { name: String(year), exact: true }) })

async function submitCreate(page: Page, year: number, ymd: string) {
  await page.getByRole('button', { name: '新規作成' }).click()
  const dialog = page.getByRole('dialog', { name: '年次更新を新規作成' })
  await dialog.locator('input[type="number"]').fill(String(year))
  await dialog.locator('input[type="date"]').fill(ymd)
  const response = page.waitForResponse(
    r => r.url().endsWith('/residence-status/annual-reviews') && r.request().method() === 'POST',
  )
  await dialog.getByRole('button', { name: '作成', exact: true }).click()
  return { dialog, response: await response }
}

test('管理者: 作成・重複年度の失敗・締め切り・締め切りの失敗が画面で分かる', async ({ browser }, info) => {
  const page = await openAs(browser, 'e2e-admin')
  const existing = await page.request.get(`${API}${reviewsApiOf(ORG)}`)
  expect(existing.status()).toBe(200)
  const used = ((await existing.json()).data as Review[]).map(r => r.reviewYear)
  const year = Math.max(2029, ...used) + 1
  const ymd = '2031-03-31'

  await openTab(page)
  const created = await submitCreate(page, year, ymd)
  expect(created.response.status()).toBe(201)
  expect(created.response.request().postDataJSON()).toEqual({
    reviewYear: year,
    deadlineAt: `${ymd}T23:59:59+09:00`,
  })
  await expect(created.dialog).toBeHidden()
  await expect(row(page, year)).toContainText('2031/03/31')
  await expect(row(page, year)).toContainText('受付中')
  await info.attach('created', { body: await page.screenshot(), contentType: 'image/png' })

  // 再読込しても残っている（DB に入っている）
  await openTab(page)
  await expect(row(page, year)).toContainText('受付中')

  // 同じ年度は 409。理由が出て、ダイアログと入力が残る
  const duplicated = await submitCreate(page, year, ymd)
  expect(duplicated.response.status()).toBe(409)
  await expect(page.getByText('同じ年度のキャンペーンが既に存在します')).toBeVisible()
  await expect(duplicated.dialog.locator('input[type="date"]')).toHaveValue(ymd)
  await info.attach('duplicated', { body: await page.screenshot(), contentType: 'image/png' })
  await duplicated.dialog.getByRole('button', { name: 'キャンセル' }).click()

  // 先に別のタブが同じ回を開いておき、こちらで締め切る
  const stale = await page.context().newPage()
  await openTab(stale)
  await expect(row(stale, year)).toContainText('受付中')

  await row(page, year).getByRole('button', { name: 'クローズ' }).click()
  await expect(row(page, year)).not.toContainText('受付中')
  await expect(row(page, year).getByRole('button', { name: 'クローズ' })).toBeDisabled()
  await info.attach('closed', { body: await page.screenshot(), contentType: 'image/png' })

  // 古い表示のタブからの締め切りは 409。理由が出る
  await row(stale, year).getByRole('button', { name: 'クローズ' }).click()
  await expect(stale.getByText('年次更新キャンペーンはすでにクローズ済みです')).toBeVisible()
  await page.context().close()
})

test('管理者（スマホ幅）: 作成ボタンを連打しても1件だけ作られ、表とページが崩れない', async ({ browser }, info) => {
  const page = await openAs(browser, 'e2e-admin')
  await page.setViewportSize({ width: 390, height: 844 })
  const existing = await page.request.get(`${API}${reviewsApiOf(ORG)}`)
  const year = Math.max(2029, ...((await existing.json()).data as Review[]).map(r => r.reviewYear)) + 1

  await openTab(page)
  const posts: string[] = []
  page.on('request', (r) => {
    if (r.method() === 'POST' && r.url().includes('/annual-reviews')) posts.push(r.url())
  })
  await page.getByRole('button', { name: '新規作成' }).click()
  const dialog = page.getByRole('dialog', { name: '年次更新を新規作成' })
  await dialog.locator('input[type="number"]').fill(String(year))
  await dialog.locator('input[type="date"]').fill('2031-03-31')
  await dialog.getByRole('button', { name: '作成', exact: true }).evaluate((el: HTMLElement) => {
    for (let i = 0; i < 5; i++) el.click()
  })
  await expect(dialog).toBeHidden()
  await expect(row(page, year)).toHaveCount(1)
  expect(posts).toHaveLength(1)

  const close = row(page, year).getByRole('button', { name: 'クローズ' })
  await close.scrollIntoViewIfNeeded()
  const box = (await close.boundingBox())!
  expect(box.width, '締め切りボタンの文字が縦に潰れていない').toBeGreaterThan(box.height)
  expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)).toBe(0)
  await info.attach('mobile', { body: await page.screenshot(), contentType: 'image/png' })

  await close.evaluate((el: HTMLElement) => {
    for (let i = 0; i < 5; i++) el.click()
  })
  await expect(close).toBeDisabled()
  await expect(row(page, year)).not.toContainText('受付中')
  expect(posts.filter(url => url.endsWith('/close'))).toHaveLength(1)
  await page.context().close()
})

for (const [label, email, org, role] of [
  ['所属組織の一般メンバー', 'e2e-dummy-6', MEMBER_ORG, 'MEMBER'],
  ['他テナントの管理者', 'e2e-dummy-1', ORG, null],
  ['部外者', 'e2e-outsider', ORG, null],
] as const) {
  test(`${label}: URL 直打ちでも年次更新は見えない`, async ({ browser }, info) => {
    const page = await openAs(browser, email)
    // 前提の取り違え（所属していない組織を見てしまう等）を防ぐため、この組織での役割を確かめる
    const permissions = await page.request.get(`${API}/api/v1/organizations/${org}/me/permissions`)
    const roleName = permissions.ok() ? (await permissions.json()).data.roleName : null
    expect(roleName).toBe(role)

    const list = await page.request.get(`${API}${reviewsApiOf(org)}`)
    expect([403, 404]).toContain(list.status())

    await page.goto(dashboardOf(org))
    await waitForHydration(page)
    const tab = page.getByRole('tab', { name: '年次更新' })
    const denied = page.getByText('見つかりません')
    await expect(tab.or(denied).first()).toBeVisible()
    if (await tab.isVisible()) {
      await tab.click()
      // 取得できないことを「データがありません」に見せない
      await expect(page.getByTestId('annual-review-load-error')).toBeVisible()
    }
    await expect(page.getByText('受付中')).toHaveCount(0)
    await info.attach(email, { body: await page.screenshot(), contentType: 'image/png' })
    await page.context().close()
  })
}
