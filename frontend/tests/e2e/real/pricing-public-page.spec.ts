/**
 * 公開価格ページ /pricing の実機E2E（モックなし・実 BE・実 FE・実ブラウザ）。
 *
 * 前提: BE(API_BASE_URL) / FE(BASE_URL) 起動済み、e2e-user@test.mannschaft.local が存在し、
 * 公開カタログ（GET /api/v1/public/billing/plans）に BASIC プランの有効な価格が登録されていること。
 *
 * ロール横断について: /pricing・/product・ランディングは公開ページで、権限による表示差が無い
 * 全ユーザー共通機能。そのため「ログインなし」「ログイン済み」の2視点で確認する
 * （権限なし／他テナントのロール差は存在しない）。ログインは API（loginViaApi）で済ませ、
 * 検証対象の操作（クリック・URL 直打ち・タブ切替）はすべて UI で行う。作成するデータは無い。
 *
 * 先行リリース（CMP-261201-2347 A4-2 T7）: /pricing は範囲外ページで、閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED が
 * OFF（閉鎖中）のときは SSR で 404 になり、/product・LP の料金導線はリンクにならず「工事中」の札付きで出る（A4-5 T10）。この spec は閉鎖キーが ON（開放）の
 * 環境で回す（playwright-real 設定の対象だが、CI の通常ジョブでは実 BE を立てて回していない。開放環境を手元で立てたときに実行する）。閉鎖中の 404・導線の消去は、
 * 閉鎖キーを管理 API で切り替える専用設定 playwright-cmp261201-2347-closure.config.ts の
 * cmp-261201-2347-route-closure.real.spec.ts が検証する。BE を共有する他 spec と並べて閉鎖キーを
 * 切り替えると互いの前提を壊すので、この spec は切り替えず、前提が閉のときは理由つきで失敗させる。
 */
import { test, expect, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

const USER = { email: 'e2e-user@test.mannschaft.local', password: 'TestPass2026!' }
const SHOT_DIR = process.env.E2E_SHOT_DIR

test.use({ storageState: { cookies: [], origins: [] } })

const API = process.env.API_BASE_URL ?? 'http://localhost:8080'

// 前提の確認: 閉鎖キーが開（匿名で読める公開フラグ API）。閉のまま回すと /pricing が 404 になり原因が分かりにくい。
test.beforeAll(async ({ request }) => {
  const res = await request.get(`${API}/api/v1/public/feature-flags`)
  expect(res.status(), '公開フラグ API').toBe(200)
  const flags = ((await res.json()) as { data: { flagKey: string; enabled: boolean }[] }).data
  expect(
    flags.find((f) => f.flagKey === 'FEATURE_EXTENDED_SCOPE_ENABLED')?.enabled,
    '閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED が ON（開放）の環境で実行すること。閉鎖中は /pricing が 404 になる',
  ).toBe(true)
  // FE サーバー（Nitro middleware）は閉鎖状態を 5 秒使い回し、範囲内ページ（/product・/）の SSR では取得を待たずに
  // 最後に取れた値を置く（A4-2 T1）。直前に閉鎖キーを開いた環境では最初の 1 要求が古い「閉」を引き継ぎ、その画面では
  // 料金導線が工事中の札付き（リンクなし）になる。閉鎖表に当たる /pricing は取得を待って判定するので、これが 200 になるまで待って FE 側の値も「開」にそろえる。
  await expect
    .poll(
      async () =>
        (
          await request.get('/pricing', { headers: { Accept: 'text/html' }, maxRedirects: 0 })
        ).status(),
      { message: 'FE サーバーの閉鎖判定が開に切り替わる（/pricing が 200）', timeout: 60_000, intervals: [1_000, 2_000] },
    )
    .toBe(200)
})

async function shot(page: Page, name: string) {
  if (SHOT_DIR) await page.screenshot({ path: `${SHOT_DIR}/${name}.png`, fullPage: true })
}

/** /product の料金節の「プランを見る」を押す。 */
async function clickViewPlansOnProduct(page: Page) {
  await page.goto('/product')
  await waitForHydration(page)
  await page.getByRole('link', { name: /プランを見る/ }).click()
}

test.describe('PRICING-E2E: 公開価格ページ', () => {
  test('(a) 未ログイン: /product の「プランを見る」→ /pricing（/register へ行かない）', async ({ page }) => {
    await clickViewPlansOnProduct(page)
    await expect(page).toHaveURL(/\/pricing$/)
    await expect(page.getByRole('heading', { level: 1, name: '料金プラン' })).toBeVisible()
    await expect(page.getByTestId('pricing-plan-FREE')).toBeVisible()
    await expect(page.getByTestId('pricing-plan-BASIC')).toBeVisible()
    await shot(page, 'pricing-a-guest-from-product')
    expect(page.url()).not.toContain('/register')
  })

  // /product・/ は既存仕様で guest 専用ミドルウェア（ログイン済みは /dashboard へ戻す）のため、
  // ログイン済みの利用者は /product の CTA を経由できない。ログイン済みは /pricing の直打ちで確認する。
  test('(b) ログイン済み: /pricing を直打ちしても /dashboard 等へ飛ばされず表示される', async ({ page }) => {
    await loginViaApi(page, USER)
    const res = await page.goto('/pricing')
    expect(res?.status()).toBe(200)
    await waitForHydration(page)
    await expect(page).toHaveURL(/\/pricing$/)
    await expect(page.getByTestId('pricing-plan-BASIC')).toBeVisible()
    await expect(page.getByTestId('pricing-plan-BASIC')).toContainText(/[¥￥]\s?500/)
    // 認証後でも URL が /pricing のまま安定している
    await page.waitForTimeout(1500)
    await expect(page).toHaveURL(/\/pricing$/)
  })

  test('(c) 未ログインで /pricing を URL 直打ち: リダイレクトなしで表示', async ({ page }) => {
    const res = await page.goto('/pricing')
    expect(res?.status()).toBe(200)
    await expect(page).toHaveURL(/\/pricing$/)
    await expect(page.getByTestId('pricing-plan-FREE')).toBeVisible()
    // USER スコープの BASIC は確定額（通貨記号付き）を出す
    await expect(page.getByTestId('pricing-plan-BASIC')).toContainText(/[¥￥]\s?500/)
    await expect(page.getByTestId('pricing-plan-BASIC')).toContainText('税込')
  })

  test('(d) TEAM/ORG タブでは確定額を出さず見積り案内、USER に戻すと金額が出る', async ({ page }) => {
    await page.goto('/pricing')
    await waitForHydration(page)
    const basic = page.getByTestId('pricing-plan-BASIC')
    await expect(basic).toContainText(/[¥￥]\s?500/)

    for (const scope of ['TEAM', 'ORG'] as const) {
      await page.getByTestId(`pricing-scope-${scope}`).click()
      await expect(page.getByTestId(`pricing-scope-${scope}`)).toHaveAttribute('aria-pressed', 'true')
      await expect(basic).toContainText('ログイン後に対象チーム/組織で確定見積りが表示されます')
      await expect(basic).not.toContainText(/[¥￥]\s?\d/)
      await shot(page, `pricing-d-${scope}`)
    }

    await page.getByTestId('pricing-scope-USER').click()
    await expect(basic).toContainText(/[¥￥]\s?500/)
    await expect(basic).not.toContainText('確定見積り')
  })

  test('(e) ランディングの「料金プランを見る」→ /pricing', async ({ page }) => {
    await page.goto('/')
    await waitForHydration(page)
    await page.getByRole('link', { name: '料金プランを見る' }).click()
    await expect(page).toHaveURL(/\/pricing$/)
    await expect(page.getByTestId('pricing-plan-BASIC')).toBeVisible()
  })
})
