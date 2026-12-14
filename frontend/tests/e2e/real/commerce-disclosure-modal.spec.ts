/**
 * 特定商取引法に基づく表記モーダルの実機E2E（モックなし・実 BE・実 FE・実ブラウザ・実 Stripe テストモード）。
 *
 * ロール横断について: この表記は公開／全ユーザー共通機能で権限差が無いため、
 * 「ログインなし（ランディング・/register）」と「ログイン済み（/billing/plans・/payments/subscribe）」の視点で確認する。
 * ログインと前提データの作成・後始末だけ API を使い、モーダルを開閉する操作・入口からの遷移はすべて UI で行う。
 *
 * (e) /payments/subscribe/[itemId] のリンクはカード入力ステップ（Stripe SetupIntent 作成後）にしか描画されない。
 * 実 Stripe（テストモード）の鍵が BE に渡っている環境で実行すること（鍵が無いと
 * POST /api/v1/me/payment-methods/setup-intent が 500(PAYMENT_006) となりカードステップへ到達できない）。
 * 入口は実導線（チームブログ記事のペイウォール → 「お支払いして閲覧する」）を画面操作でたどる。
 * 権限差は無い機能（ログイン済み全員共通）なので、会費の対象となる一般メンバー 1 名の視点のみで確認する。
 */
import { test, expect, type Page } from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'
import { apiAs, createActor, createTeam, joinAsMember, must, readAssets, type Actor, type Scope } from './helpers/n1p1-world'
import path from 'node:path'

const USER = { email: 'e2e-user@test.mannschaft.local', password: 'TestPass2026!' }
const SHOT_DIR = process.env.E2E_SHOT_DIR

test.use({ storageState: { cookies: [], origins: [] } })

const modal = (page: Page) => page.getByTestId('commerce-disclosure-modal')

async function shot(page: Page, name: string) {
  if (SHOT_DIR) await page.screenshot({ path: `${SHOT_DIR}/${name}.png` })
}

test.describe('COMMERCE-MODAL-E2E: 特商法表記モーダル', () => {
  test('(a) ランディングのフッター: モーダル表示・URL 不変・閉じる', async ({ page }) => {
    await page.goto('/')
    await waitForHydration(page)
    const before = page.url()
    await page.locator('footer').getByRole('button', { name: '特定商取引法に基づく表記' }).click()
    await expect(modal(page)).toBeVisible()
    expect(page.url()).toBe(before)
    await shot(page, 'commerce-a-modal')
    await modal(page).getByRole('button', { name: '閉じる', exact: true }).last().click()
    await expect(modal(page)).toBeHidden()
    expect(page.url()).toBe(before)
  })

  test('(b) フッター「お問い合わせ」: contact 項目がモーダルのスクロール領域内で可視', async ({ page }) => {
    await page.goto('/')
    await waitForHydration(page)
    await page.locator('footer').getByRole('button', { name: 'お問い合わせ' }).click()
    await expect(modal(page)).toBeVisible()
    const contact = modal(page).locator('[data-section="contact"]')
    await expect(contact).toBeVisible()
    await expect(contact).toBeInViewport()
    const scroller = modal(page).locator('div.overflow-y-auto').first()
    const sb = await scroller.boundingBox()
    const cb = await contact.boundingBox()
    expect(sb && cb).toBeTruthy()
    // contact 項目の上端がスクロール領域の上端付近（領域高さの 1/3 以内）に来ている
    expect(cb!.y - sb!.y).toBeGreaterThanOrEqual(-2)
    expect(cb!.y - sb!.y).toBeLessThan(sb!.height / 3)
    await shot(page, 'commerce-b-contact-scrolled')
  })

  test('(c) /register: リンク→モーダル、同意チェックボックスの状態は不変', async ({ page }) => {
    await page.goto('/register')
    await waitForHydration(page)
    const terms = page.locator('#termsAccepted')
    const privacy = page.locator('#privacyPolicyAccepted')
    await terms.click() // 利用規約のみ ON
    await expect(terms).toHaveAttribute('data-p-checked', 'true')
    await expect(privacy).toHaveAttribute('data-p-checked', 'false')
    const before = page.url()
    await page.getByRole('button', { name: '特定商取引法に基づく表記' }).click()
    await expect(modal(page)).toBeVisible()
    expect(page.url()).toBe(before)
    await modal(page).getByRole('button', { name: '閉じる', exact: true }).last().click()
    await expect(modal(page)).toBeHidden()
    await expect(terms).toHaveAttribute('data-p-checked', 'true')
    await expect(privacy).toHaveAttribute('data-p-checked', 'false')
  })

  test('(d) ログイン済み /billing/plans: リンク→モーダル', async ({ page }) => {
    await loginViaApi(page, USER)
    await page.goto('/billing/plans')
    await waitForHydration(page)
    const before = page.url()
    await page.getByRole('button', { name: '特定商取引法に基づく表記' }).click()
    await expect(modal(page)).toBeVisible()
    expect(page.url()).toBe(before)
  })

  test('(f) /commerce-disclosure を URL 直打ち: ページ表示（モーダルではない）', async ({ page }) => {
    const res = await page.goto('/commerce-disclosure')
    expect(res?.status()).toBe(200)
    await expect(page).toHaveURL(/\/commerce-disclosure$/)
    await expect(page.getByRole('heading', { level: 1, name: '特定商取引法に基づく表記' })).toBeVisible()
    await expect(modal(page)).toBeHidden()
  })

  test.describe('(e) /payments/subscribe/[itemId] カード入力ステップ', () => {
    const LEDGER = path.resolve('tests', 'e2e', '.auth', 'commerce-modal-assets.json')
    const RUN_TAG = Date.now().toString(36)
    let admin: Actor
    let member: Actor
    let team: Scope
    let itemId: number
    let postId: number
    let postTitle: string

    test.beforeAll(async () => {
      test.setTimeout(180_000)
      admin = await createActor('cmadm')
      member = await createActor('cmmem')
      team = await createTeam(admin, `特商法モーダル${RUN_TAG}`, 'PUBLIC', LEDGER)
      await joinAsMember('teams', admin, team.slug, member)
      // 継続課金の会費項目（Stripe 実テストモードで Product/Price が作られる）
      const item = await must(admin, 'POST', `/api/v1/teams/${team.numericId}/payment-items`, {
        name: `特商法会費${RUN_TAG}`, type: 'MONTHLY_FEE', amount: 1000, currency: 'JPY',
      })
      itemId = item.data.id
      // 会費を払うまで読めないチームブログ記事（ペイウォール）
      postTitle = `特商法ペイウォール記事${RUN_TAG}`
      const post = await must(admin, 'POST', '/api/v1/blog/posts', {
        teamId: String(team.numericId), title: postTitle, body: '有料本文', postType: 'BLOG', visibility: 'PUBLIC',
      })
      postId = post.data.id
      await must(admin, 'PATCH', `/api/v1/blog/posts/${postId}/publish`, { status: 'PUBLISHED' })
      await must(admin, 'PUT', `/api/v1/teams/${team.numericId}/content-payment-gates`, {
        contentType: 'POST', contentId: postId, gates: [{ paymentItemId: itemId, isTitleHidden: false }],
      })
    })

    test.afterAll(async () => {
      test.setTimeout(120_000)
      const failures: string[] = []
      if (postId) {
        const r = await apiAs(admin, 'PUT', `/api/v1/teams/${team.numericId}/content-payment-gates`, { contentType: 'POST', contentId: postId, gates: [] })
        if (r.status !== 200) failures.push(`gate -> ${r.status}`)
        const d = await apiAs(admin, 'DELETE', `/api/v1/blog/posts/${postId}`)
        if (![200, 204, 404].includes(d.status)) failures.push(`post ${postId} -> ${d.status}`)
      }
      if (itemId) {
        const d = await apiAs(admin, 'DELETE', `/api/v1/teams/${team.numericId}/payment-items/${itemId}`)
        if (![200, 204, 404].includes(d.status)) failures.push(`payment-item ${itemId} -> ${d.status}`)
      }
      for (const record of [...readAssets(LEDGER)].reverse()) {
        const r = await apiAs(record.owner, 'DELETE', record.path)
        if (![200, 204, 404].includes(r.status)) failures.push(`${record.label} -> ${r.status}`)
      }
      expect(failures, '後始末の失敗').toEqual([])
    })

    test('(e) チームブログ記事のペイウォール → 決済画面のカード入力ステップ: リンク→モーダル、入力値は保持', async ({ page }) => {
      test.setTimeout(180_000)
      await loginViaApi(page, member)

      // 実際の入口: チームのブログ一覧 → 記事 → ペイウォール → 「お支払いして閲覧する」
      await page.goto(`/teams/${team.slug}/blog`)
      await waitForHydration(page)
      await page.getByText(postTitle).first().click()
      await expect(page).toHaveURL(/\/blog\/posts\//)
      await page.getByRole('button', { name: 'お支払いして閲覧する' }).click()
      await expect(page).toHaveURL(new RegExp(`/payments/subscribe/${itemId}$`))
      await waitForHydration(page)

      // ① 受益者選択 → 次へ → ② カード入力（SetupIntent 作成 → Stripe Elements の iframe）
      await page.getByTestId('subscribe-next').click()
      const cardHeading = page.getByRole('heading', { level: 2, name: 'カード情報' })
      await expect(cardHeading).toBeVisible({ timeout: 30_000 })
      const stripeFrame = page.frameLocator('iframe[name^="__privateStripeFrame"][title="セキュアな支払い入力フレーム"]')
      // Payment Element はアコーディオン表示（カード / Bancontact）。カードを開いてから入力する
      const cardTab = stripeFrame.locator('[data-testid="card-accordion-item"], button[aria-label="カード"], [role="button"]:has-text("カード")').first()
      await expect(cardTab).toBeVisible({ timeout: 60_000 })
      await cardTab.click()
      const cardNumber = stripeFrame.locator('input[name="number"]')
      await expect(cardNumber).toBeVisible({ timeout: 60_000 })
      await shot(page, 'commerce-e-1-card-step')

      // テストカードを iframe に入力してからモーダルを開閉し、入力値とステップが保持されることを確かめる
      await cardNumber.fill('4242 4242 4242 4242')
      await stripeFrame.locator('input[name="expiry"]').fill('12 / 34')
      await stripeFrame.locator('input[name="cvc"]').fill('123')
      await expect(cardNumber).toHaveValue('4242 4242 4242 4242')

      const before = page.url()
      await page.getByRole('button', { name: '特定商取引法に基づく表記' }).click()
      await expect(modal(page)).toBeVisible()
      expect(page.url()).toBe(before)
      await shot(page, 'commerce-e-2-modal')
      await modal(page).getByRole('button', { name: '閉じる', exact: true }).last().click()
      await expect(modal(page)).toBeHidden()

      expect(page.url()).toBe(before)
      await expect(cardHeading).toBeVisible()
      await expect(page.getByTestId('subscribe-error')).toHaveCount(0)
      await expect(cardNumber).toBeVisible()
      await expect(cardNumber).toHaveValue('4242 4242 4242 4242')
      await expect(stripeFrame.locator('input[name="expiry"]')).toHaveValue('12 / 34')
      await expect(stripeFrame.locator('input[name="cvc"]')).toHaveValue('123')
      await shot(page, 'commerce-e-3-after-close')
    })
  })
})
