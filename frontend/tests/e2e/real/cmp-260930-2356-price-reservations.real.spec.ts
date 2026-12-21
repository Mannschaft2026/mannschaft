import { expect, test, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'
import {
  acceptPriceRevisionConfirm,
  fillPriceRevisionCreateDialog,
  jstLocalAfterMinutes,
  priceRevisionPost,
  PRICE_REVISIONS_PATH,
  submitPriceRevisionCreate,
  toDisplay,
} from './helpers/price-revision-ui'

test.beforeAll(() => {
  if (test.info().config.metadata.cmp2609302356Dedicated !== true) {
    throw new Error('playwright-cmp-260930-2356.config.ts の専用設定で実行してください')
  }
})

/**
 * CMP-260930-2356 AC-07。専用設定 playwright-cmp-260930-2356.config.ts を使用する。
 * 合成DBの PLAN BASIC / TEAM・JP_STANDARD_10 を使う。
 * ログインの準備後は運営画面のリンクとフォームを操作し、実BEの応答を観測する。
 */
function revisionRow(page: Page, id: string) {
  return page.getByRole('row').filter({ has: page.getByRole('button', { name: `detail-${id}`, exact: true }) })
}

async function createDraft(page: Page, effectiveFrom: string, amount: number): Promise<string> {
  await fillPriceRevisionCreateDialog(page, {
    productKey: 'BASIC', scopeKind: 'TEAM', effectiveFrom, amount, taxCode: /^JP_STANDARD_10\b/,
  })
  const response = await submitPriceRevisionCreate(page)
  expect(response.status(), await response.text()).toBe(201)
  const { data } = await response.json() as { data: { id: string; status: string } }
  expect(data.status).toBe('DRAFT')
  await expect(page).toHaveURL(new RegExp(`/system-admin/price-revisions/${data.id}$`))
  await expect(page.getByRole('heading', { name: '価格改定の詳細' })).toBeVisible()
  await page.getByRole('button', { name: 'back-to-list', exact: true }).click()
  await expect(page.getByRole('heading', { name: '価格改定一覧' })).toBeVisible()
  return data.id
}

async function prepareRevision(page: Page, id: string): Promise<void> {
  await revisionRow(page, id).getByRole('button', { name: `detail-${id}`, exact: true }).click()
  const response = priceRevisionPost(page, `${PRICE_REVISIONS_PATH}/${id}/provision`)
  await page.getByRole('button', { name: 'provision-price-revision', exact: true }).click()
  const prepared = await response
  expect(prepared.status(), await prepared.text()).toBe(200)
  await expect(page.locator('section').first()).toContainText('READY')
  await expect(page.getByLabel('band-stripe-price-ref-1')).toHaveText(/^price_[A-Za-z0-9]+$/)
}

async function confirmRevision(page: Page, id: string) {
  await page.getByRole('button', { name: 'activate-price-revision', exact: true }).click()
  await expect(page.getByText('この価格改定を適用しますか？', { exact: false })).toBeVisible()
  const response = priceRevisionPost(page, `${PRICE_REVISIONS_PATH}/${id}/activate`)
  await acceptPriceRevisionConfirm(page)
  return response
}

test('CMP-260930-2356 同一商品の2本の価格改定を画面から作成し、開始日時順に確定する', async ({ page }, testInfo) => {
  const email = process.env.CMP_260930_2356_ADMIN_EMAIL
  const password = process.env.CMP_260930_2356_ADMIN_PASSWORD
  const apiBaseUrl = process.env.API_BASE_URL
  if (!email || !password || !apiBaseUrl) throw new Error('専用のSYSTEM_ADMINのログイン情報とBEを指定してください')
  await loginViaApi(page, { email, password }, { apiBaseUrl, deferNavigation: true })
  await page.goto('/system-admin', { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await page.locator('a[href="/system-admin/price-revisions"]').first().click()
  await expect(page.getByRole('heading', { name: '価格改定一覧' })).toBeVisible()

  const firstStart = jstLocalAfterMinutes(2 * 24 * 60)
  const secondStart = jstLocalAfterMinutes(4 * 24 * 60)
  const firstId = await createDraft(page, firstStart, 3400)
  const secondId = await createDraft(page, secondStart, 3600)
  expect(secondId).not.toBe(firstId)
  await expect(revisionRow(page, firstId)).toContainText('DRAFT')
  await expect(revisionRow(page, secondId)).toContainText('DRAFT')

  // 後続を先に準備しても、先行が未確定なら確定できない。
  await prepareRevision(page, secondId)
  const outOfOrder = await confirmRevision(page, secondId)
  expect(outOfOrder.status(), await outOfOrder.text()).toBe(409)
  expect(await outOfOrder.json()).toMatchObject({ error: { code: 'PRICE_REVISION_023' } })
  await expect(page.locator('.p-toast-message').getByText('先行する価格改定を先に確定または取り消してください。確定済みの予約より前には追加できません')).toBeVisible()
  await expect(page.locator('section').first()).toContainText('READY')
  await page.getByRole('button', { name: 'back-to-list', exact: true }).click()

  await prepareRevision(page, firstId)
  const firstReservation = await confirmRevision(page, firstId)
  expect(firstReservation.status(), await firstReservation.text()).toBe(200)
  await expect(page.locator('section').first()).toContainText('SCHEDULED')
  await page.getByRole('button', { name: 'back-to-list', exact: true }).click()
  await revisionRow(page, secondId).getByRole('button', { name: `detail-${secondId}`, exact: true }).click()
  const secondReservation = await confirmRevision(page, secondId)
  expect(secondReservation.status(), await secondReservation.text()).toBe(200)
  await expect(page.locator('section').first()).toContainText('SCHEDULED')
  await expect(page.getByRole('button', { name: 'cancel-price-revision', exact: true })).toHaveCount(0)

  await page.getByRole('button', { name: 'back-to-list', exact: true }).click()
  for (const [id, time] of [[firstId, firstStart], [secondId, secondStart]] as const) {
    const row = revisionRow(page, id)
    await expect(row).toContainText('BASIC')
    await expect(row).toContainText('TEAM')
    await expect(row).toContainText('SCHEDULED')
    await expect(row).toContainText(toDisplay(time))
  }
  await testInfo.attach('scheduled-revisions', { body: await page.screenshot(), contentType: 'image/png' })
})
