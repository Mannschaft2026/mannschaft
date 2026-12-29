/**
 * CMP-261216-1823 18歳未満・年齢不明の利用者を広告の配信対象から外す（PR #6161）— 運用型（F09.19）の実機 E2E。
 *
 * 流れ（対象操作はすべて画面）:
 *   運営が料金カード管理画面で料金カードを作る → 広告主が運用型キャンペーンを作って審査に出す →
 *   運営が審査キューで承認（ACTIVE）→ 利用者のダッシュボードのスポットライトに出るか。
 *   18歳以上には出る / 17歳・年齢不明（birth_date 未登録）・seed の e2e-user（生年未登録）には出ない。
 *
 * クリエイティブ（広告素材）だけは API で作り・承認する。画面に道が無いため（欠陥候補）:
 *   - 広告主のクリエイティブ作成フォーム（pages/teams/[slug]/advertiser/creatives/index.vue）は BE 必須の placement を送らない
 *   - 運営のクリエイティブ承認画面が無い（useAdvertiserApi の adminApproveCreative / adminListCreatives に画面の呼び出し元が無い）
 *   クリエイティブが DRAFT のままだと SpotlightServingService の候補に入らず、誰のスポットライトも空になる
 *   （「18歳以上にも出ない」の原因はこれで、1823 の年齢除外の過剰適用ではない）。
 *
 * メッセージ型（F09.17）の対象者解決・推定リーチでの年齢除外は cmp-261216-1824-region-codes.real.spec.ts の
 * ウィザードのテスト（BE ログ resolve 最終結果の matchedCount / resultCount と DB の照合）で踏む。
 *
 * 実行: BASE_URL / API_BASE_URL / E2E_DB_PORT / PLAYWRIGHT_CHROME を設定し
 *   npx playwright test --config=playwright-real.config.ts --no-deps tests/e2e/real/cmp-261216-1823-ad-minor-exclusion.real.spec.ts
 * 後始末: キャンペーンは終了（ENDED）にする。料金カードは適用開始日が今日以前だと削除できない仕様（AD_009）のため残る。
 */
import { mkdirSync, writeFileSync } from 'node:fs'
import { test, expect, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'
import { clearAndFillInput, fillInput, waitForDialog } from '../helpers/form'
import {
  PASSWORD, apiLogin, chromeLaunchOptions, ensureUser, env, fieldAfterLabel, first, http, makeAgeUnknown, openDb,
  pickOption, runTag, type Db, type Persona,
} from './helpers/cmp1824-1823-world'

test.use({ storageState: { cookies: [], origins: [] }, launchOptions: chromeLaunchOptions() })
test.describe.configure({ mode: 'serial' })

const TEAM = 'fc-u-18'
const ADVERTISER = 'e2e-admin@test.mannschaft.local'
const OPERATOR = 'e2e-operator@test.mannschaft.local'
const SEED_UNKNOWN_AGE = 'e2e-user@test.mannschaft.local' // seed の利用者は生年未登録（年齢不明）
// 証跡の出力先（Playwright は実行ごとに test-results を消すため外に出せる）
const SHOTS = `${process.env.E2E_EVIDENCE_DIR ?? 'test-results'}/cmp-261216-1823`

let db: Db
const tag = runTag()
const campaignName = `v1823e2e運用型${tag}`
const unitPrice = 100 + (Date.now() % 800) // 選択肢を一意に見分けるための単価
const today = new Date().toISOString().slice(0, 10)
let A: Persona // 成人
let M: Persona // 17歳
let U: Persona // 年齢不明
let campaignId = 0

async function login(page: Page, email: string) {
  await loginViaApi(page, { email, password: PASSWORD }, { apiBaseUrl: env('API_BASE_URL') })
}

function shot(page: Page, name: string) {
  mkdirSync(SHOTS, { recursive: true })
  return page.screenshot({ path: `${SHOTS}/${name}.png`, fullPage: true })
}

test.beforeAll(async () => {
  test.setTimeout(180_000)
  db = await openDb()
  const op = await apiLogin(OPERATOR)
  const flag = await http('PUT', '/system-admin/feature-flags/FEATURE_EXTENDED_SCOPE_ENABLED', { token: op, data: { isEnabled: true } })
  expect(flag.status, flag.body).toBe(200)
  A = await ensureUser(db, { key: 'a', birth: '1990-05-01', postal: '2300051' })
  M = await ensureUser(db, { key: 'm', birth: '2009-06-01', postal: '2300051', guardian: A })
  U = await ensureUser(db, { key: 'u', birth: '1980-01-01', postal: '2300051' })
  await makeAgeUnknown(db, U)
})

test.afterAll(async () => {
  if (campaignId) {
    const adv = await apiLogin(ADVERTISER)
    const res = await http('POST', `/teams/${TEAM}/advertiser/ad-campaigns/${campaignId}/end`, { token: adv })
    expect([200, 409], res.body).toContain(res.status)
  }
  await db?.end()
})

test('運営が料金カード管理画面で料金カードを作る', async ({ page }) => {
  await login(page, OPERATOR)
  await page.goto('/admin/ad-rate-cards')
  await waitForHydration(page)
  await expect(page.getByRole('heading', { name: '広告料金カード管理' })).toBeVisible({ timeout: 30_000 })
  await page.getByRole('button', { name: '新規作成' }).click()
  const dialog = await waitForDialog(page)
  await expect(dialog).toContainText('料金カード作成')
  await fieldAfterLabel(page, dialog, '課金モデル').click()
  await pickOption(page, 'CPM')
  await clearAndFillInput(fieldAfterLabel(page, dialog, '単価').locator('input'), String(unitPrice))
  await clearAndFillInput(fieldAfterLabel(page, dialog, '最低日予算（円）').locator('input'), '1000')
  await fieldAfterLabel(page, dialog, '適用開始日').fill(today)
  const created = page.waitForResponse((r) => r.url().endsWith('/system-admin/ad-rate-cards') && r.request().method() === 'POST')
  await dialog.getByRole('button', { name: '作成' }).click()
  expect((await created).status(), '料金カード作成').toBe(201)
  await expect(page.getByText('料金カードを作成しました').first()).toBeVisible()
  const row = page.locator('tr').filter({ has: page.getByRole('cell', { name: String(unitPrice), exact: true }) }).last()
  await expect(row, '一覧に作った料金カードが出る').toBeVisible()
  await expect(row).toContainText('¥1,000')
  await expect(row).toContainText(today)
})

test('広告主が運用型キャンペーンを作って審査に出す', async ({ page }) => {
  await login(page, ADVERTISER)
  await page.goto(`/teams/${TEAM}/advertiser/operational-campaigns`)
  await waitForHydration(page)
  await expect(page.getByTestId('operational-campaign-table')).toBeVisible({ timeout: 30_000 })
  await page.getByTestId('operational-campaign-create').click()
  await fillInput(page.getByTestId('field-name'), campaignName)
  await page.getByTestId('field-rate-card').click()
  await page.getByRole('option').filter({ hasText: `¥${unitPrice} ·` }).first().click()
  await clearAndFillInput(page.getByTestId('field-daily-budget'), '2000')
  await page.getByTestId('field-start-date').fill(today)
  const saved = page.waitForResponse((r) => r.url().includes('/advertiser/ad-campaigns') && r.request().method() === 'POST')
  await page.getByTestId('operational-campaign-save').click()
  expect((await saved).status(), 'キャンペーン作成').toBe(201)
  const row = page.locator('tr', { hasText: campaignName })
  await expect(row).toBeVisible({ timeout: 30_000 })
  await expect(row.getByText('下書き')).toBeVisible()
  const [rows] = await db.execute('SELECT id, status, rate_card_id FROM ad_campaigns WHERE BINARY name = ?', [campaignName])
  const c = first(rows, campaignName)
  campaignId = Number(c.id)
  expect(c.status).toBe('DRAFT')

  await row.getByTestId('action-submit').click()
  const confirm = await waitForDialog(page)
  await expect(confirm).toContainText('審査に提出しますか')
  await confirm.getByRole('button', { name: 'はい' }).click()
  await expect(page.locator('tr', { hasText: campaignName }).getByText('審査中')).toBeVisible({ timeout: 30_000 })
})

test('運営が審査キューで承認し、キャンペーンが ACTIVE になる', async ({ page }) => {
  expect(campaignId).toBeGreaterThan(0)
  await login(page, OPERATOR)
  await page.goto('/system-admin/advertising/operational-queue')
  await waitForHydration(page)
  await expect(page.getByTestId('operational-review-table')).toBeVisible({ timeout: 30_000 })
  const row = page.locator('tr', { hasText: campaignName })
  await expect(row).toBeVisible({ timeout: 30_000 })
  await row.getByTestId('operational-review-open').click()
  const detail = page.getByTestId('operational-review-detail')
  await expect(detail).toBeVisible({ timeout: 15_000 })
  await detail.getByTestId('review-approve').click()
  const confirm = page.getByRole('alertdialog')
  await expect(confirm).toContainText('承認して配信可能にしますか')
  await confirm.getByRole('button', { name: 'はい' }).click()
  await expect(detail).toBeHidden({ timeout: 15_000 })
  await expect(page.locator('tr', { hasText: campaignName })).toHaveCount(0)
  await expect.poll(async () => {
    const [rows] = await db.execute('SELECT status FROM ad_campaigns WHERE id = ?', [campaignId])
    return first(rows, campaignName).status
  }).toBe('ACTIVE')
})

test('ダッシュボードのスポットライト: 18歳以上には出て、17歳・年齢不明には出ない', async ({ browser }) => {
  test.setTimeout(240_000)
  // 前提データ（画面に道が無い部分）: クリエイティブを作り、運営が承認する
  const adv = await apiLogin(ADVERTISER)
  const cr = await http('POST', `/teams/${TEAM}/advertiser/ad-campaigns/${campaignId}/creatives`, {
    token: adv,
    data: {
      // 画像・遷移先は検証 FE 自身の静的ファイル（外部ホストに出ない）
      title: `v1823e2e素材${tag}`, imageUrl: `${env('BASE_URL')}/favicon.ico`, destinationUrl: `${env('BASE_URL')}/robots.txt`,
      placement: 'DASHBOARD_TILE', width: 600, height: 314, altText: 'v1823 素材',
    },
  })
  expect(cr.status, cr.body).toBe(201)
  const creativeId = Number(cr.json().data?.id)
  const op = await apiLogin(OPERATOR)
  const ap = await http('PATCH', `/system-admin/ad-creatives/${creativeId}/approve`, { token: op, data: {} })
  expect(ap.status, ap.body).toBe(200)

  const observed: Array<Record<string, unknown>> = []
  const viewers: Array<{ who: string; email: string; shown: boolean }> = [
    { who: 'minor17', email: M.email, shown: false },
    { who: 'unknown-age', email: U.email, shown: false },
    { who: 'seed-unknown-age', email: SEED_UNKNOWN_AGE, shown: false },
    { who: 'adult', email: A.email, shown: true },
  ]
  for (const v of viewers) {
    const ctx = await browser.newContext()
    const page = await ctx.newPage()
    await login(page, v.email)
    const content = page.waitForResponse((r) => r.url().includes('/api/v1/spotlight/content'), { timeout: 60_000 })
    await page.goto('/dashboard')
    await waitForHydration(page)
    const res = await content
    expect(res.status(), `${v.who}: スポットライト取得`).toBe(200)
    const items = ((await res.json()) as { data?: { items?: Array<{ source: string; house?: { campaignId?: number; title?: string } }> } }).data?.items ?? []
    const ours = items.filter((i) => i.house?.campaignId === campaignId)
    await page.waitForLoadState('networkidle')
    await shot(page, `dashboard-${v.who}`)
    observed.push({ who: v.who, items: items.map((i) => ({ source: i.source, campaignId: i.house?.campaignId })) })
    if (v.shown) {
      expect(ours.length, `${v.who}: 自分のキャンペーンが候補に入る`).toBe(1)
      const primary = page.getByTestId('spotlight-primary')
      await expect(primary, `${v.who}: スポットライト枠が出る`).toBeVisible({ timeout: 20_000 })
      await expect(primary.getByTestId('spotlight-label')).toHaveText('広告')
    } else {
      expect(ours.length, `${v.who}: 候補に入らない`).toBe(0)
      await expect(page.getByTestId('spotlight-primary'), `${v.who}: スポットライト枠が出ない`).toHaveCount(0)
    }
    await ctx.close()
  }
  writeFileSync(`${SHOTS}/spotlight-observed.json`, JSON.stringify({ campaignId, creativeId, observed }, null, 2))
})
