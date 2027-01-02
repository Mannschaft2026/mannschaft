/**
 * F02.9 お気に入りウィジェット — 実機 E2E テスト（FAV-001〜010）。
 *
 * このテストはAPIモックを使わない実機テストです。
 * バックエンド (API_BASE_URL、既定 http://localhost:8080) とフロントエンド
 * (BASE_URL、既定 http://localhost:3000) が起動済みの状態で実行してください。
 *
 * 認証: beforeAll で 1 つの BrowserContext を作成し、その中で loginViaApi() による
 * ファイル専用の新規ログインを 1 回だけ行い、FAV-001〜009 全テストで使い回す
 * （mode: 'serial'）。playwright-real.config.ts の projects は
 * storageState: 'tests/e2e/.auth/real-user.json' を指定しているが、本ファイルは
 * beforeAll で自前の context を作るためその指定は効かない（意図的）。
 *
 * なぜ「storageState 共有」ではなく「ファイル単位の新規ログイン」なのか（実測に基づく）:
 *   殿による実機実測で以下が判明した。
 *     - favorites.spec.ts 単独実行: 12/12 全緑
 *     - dashboard.spec.ts 単独実行: 18 passed（TEAM-NAV-003 のみ失敗、別原因）
 *     - 2 ファイルまとめて実行: dashboard 側は同じ 1 件のみ失敗するが、
 *       favorites 側は初手 FAV-001 で /login?redirect=/dashboard に飛ばされて死亡
 *       （serial のため後続 16 件は未実行）。
 *   両ファイルとも beforeAll で storageState: 'tests/e2e/.auth/real-user.json' から
 *   context を作っていたことが原因。同一実行内で複数の spec ファイルが同じディスク上の
 *   スナップショットから別々の context を作ると、先行ファイルがトークンを回転させた
 *   （サーバが旧トークンを revoke し後継を発行）時点で、後継トークンは Cookie 経由で
 *   その context にしか残らない。後続ファイルは新しい context を storageState から
 *   作り直すため、既に revoke 済みのトークンを再提示することになり、grace window
 *   （60秒）超過後は「リプレイ攻撃」として検出されセッションごと失効する
 *   （AuthTokenRotationService）。
 *
 *   「1ファイル=1セッション（1 context）」までは前回是正済みだが、それだけでは
 *   ファイル間のスナップショット共有によるトークン回転干渉を防げない。
 *   「1ファイル=1ログイン」まで踏み込み、各ファイルの beforeAll で storageState を
 *   読み込まず、そのファイル専用に新規ログインして新しいトークン系列を確立する必要がある。
 *   新規ログイン自体は危険ではない（まっさらなトークン系列を作るだけ）。危険なのは
 *   「回転済み＝revoke 済みのトークンを他ファイルの context 経由で再提示すること」であり、
 *   旧設計はこれを「スナップショットの再利用」と「テストごとの重複ログイン」を混同して
 *   壊していた。ログインは beforeAll 内で 1 回だけ行い、テストごとには呼ばない
 *   （それが旧設計の欠陥そのもの）。
 *
 * page はテストごとに beforeEach で newPage() → afterEach で close() する。回転後トークンの
 * 継続性に必要なのは Cookie ジャー（= context）であって page 自体の使い回しではなく、
 * page を使い回すと前のテストの WebSocket 接続や DOM 状態が漏れる懸念があるため。
 *
 * FAV-010（未認証アクセス）は本質的に「未認証であること」を検証するテストのため、
 * 共有 context には巻き込まず、独立した storageState なしの context のまま残す。
 *
 * 前提シード: backend/scripts/seed-e2e-data.js の F02.9 ブロックを実行済み。
 *   - E2E_USER に user_favorites 3 件
 *       TEAM x 2 (FC東京U-18, FC東京U-15) / ORGANIZATION x 1 (JFA)
 *
 * 仕様メモ:
 *   - /dashboard の「マイコンテンツ・所属」を開いて表示と再取得を確認する。
 *
 * テストユーザー: e2e-user@test.mannschaft.local / TestPass2026!
 */

import { test, expect, type Page, type Locator, type BrowserContext } from '@playwright/test'
import { waitForHydration, waitForSpinnerGone } from '../helpers/wait'
import { loginViaApi } from '../fixtures/auth'

const E2E_USER = {
  email: 'e2e-user@test.mannschaft.local',
  password: 'TestPass2026!',
}
const API_BASE_URL = process.env.API_BASE_URL ?? 'http://localhost:8080'
const E2E_TEAM_SLUG = process.env.E2E_TEAM_SLUG ?? 'team-000092'

interface FavoriteResponse {
  id: string
  entityType: string
  entityId: string
  displayOrder: number
  displayName: string | null
  iconUrl: string | null
  pageUrl: string | null
  canEdit: boolean
  available: boolean
  createdAt: string
}

async function listFavorites(page: Page, token: string): Promise<FavoriteResponse[]> {
  const resp = await page.request.get(`${API_BASE_URL}/api/v1/me/favorites`, {
    headers: { Authorization: `Bearer ${token}` },
  })
  expect(resp.status()).toBe(200)
  const body = await resp.json()
  return body.data as FavoriteResponse[]
}

async function expectFavoritesLoaded(widget: Locator) {
  const card = widget.getByTestId(/^favorite-card-/).first()
  const empty = widget.getByTestId('favorites-widget-empty')
  await expect(card.or(empty)).toBeVisible({ timeout: 15_000 })
  await expect(widget.getByTestId('widget-favorites-error')).toHaveCount(0)
}

async function openFavoritesWidget(page: Page) {
  await page.goto('/dashboard')
  await waitForHydration(page)
  await waitForSpinnerGone(page)
  await expect(page).not.toHaveURL(/\/login/)

  // 開閉状態が保存されている場合も、既に開いていれば閉じない。
  const button = page.locator('#personal-dashboard-section-button-content-affiliation')
  await expect(button).toBeVisible({ timeout: 20_000 })
  if ((await button.getAttribute('aria-expanded')) !== 'true') await button.click()
  await expect(button).toHaveAttribute('aria-expanded', 'true')

  const widget = page.locator('#personal-dashboard-section-content-affiliation').getByTestId('widget-favorites')
  await expect(widget).toBeVisible({ timeout: 20_000 })
  return widget
}

// ===========================================================================
// FAV-001〜010
// ===========================================================================
test.describe('FAV-001〜010: F02.9 お気に入りウィジェット', () => {
  test.describe.configure({ mode: 'serial' })
  test.setTimeout(120_000)

  // describe スコープで 1 つの BrowserContext（Cookie ジャー）を使い回す（単一セッション設計）。
  // page はテストごとに beforeEach/afterEach で作り直す（前テストの状態を持ち越さない）。
  let context: BrowserContext
  let page: Page
  let sharedToken = ''

  test.beforeAll(async ({ browser }) => {
    // storageState は読み込まない。ファイル間でスナップショットを共有すると、
    // 先行ファイルが回転させた（revoke 済みの）トークンを本ファイルが再提示することになり
    // セッションごと失効する（実測: favorites 単独 12/12 緑 → dashboard と2本立てで FAV-001
    // から死亡）。そのため本ファイル専用に新規ログインして新しいトークン系列を確立する。
    context = await browser.newContext()

    // ログイン専用の一時 page（beforeEach 前なので明示的に作って閉じる）。
    // loginViaApi() は POST /api/v1/auth/login を直接叩き、発行された access_token /
    // refresh_token の HttpOnly Cookie を context に残す。ログインは beforeAll 内で
    // この 1 回のみ行う（テストごとに呼ぶのは旧設計の欠陥そのものであり厳禁）。
    const setupPage = await context.newPage()
    try {
      await loginViaApi(setupPage, E2E_USER)

      // context の Cookie（access_token）から直接トークンを取り出す。
      const cookies = await context.cookies()
      const accessTokenCookie = cookies.find((c) => c.name === 'access_token')
      expect(accessTokenCookie, 'ログイン後に access_token Cookie が発行されていない').toBeTruthy()
      sharedToken = accessTokenCookie!.value

      // 解決したトークンが有効であることをここで検証しておく（以降の全テストの前提）。
      const resp = await setupPage.request.get(`${API_BASE_URL}/api/v1/me/favorites`, {
        headers: { Authorization: `Bearer ${sharedToken}` },
      })
      expect(resp.status(), '共有トークンで /api/v1/me/favorites が 200 を返さない').toBe(200)
    }
    finally {
      await setupPage.close()
    }
  })

  test.beforeEach(async () => {
    page = await context.newPage()
  })

  test.afterEach(async () => {
    await page.close()
  })

  // 本ファイル自前の context は自前の afterAll でのみ閉じる
  // （FAV-010 の独立 context とは混じらない）。
  test.afterAll(async () => {
    await context.close()
  })

  // ===========================================================================
  // FAV-001: /dashboard ページに WidgetFavorites が表示される
  //
  //   WidgetFavorites は data-testid="widget-favorites" を持つカード。
  //   タイトルは i18n key favorites.title = "お気に入り"。
  // ===========================================================================
  test('FAV-001: /dashboard に WidgetFavorites が表示される', async () => {
    await openFavoritesWidget(page)
  })

  // ===========================================================================
  test('FAV-002: お気に入りのカードまたは空状態が描画される', async () => {
    const widget = await openFavoritesWidget(page)
    await expectFavoritesLoaded(widget)
  })

  // ===========================================================================
  // FAV-003: API: GET /api/v1/me/favorites が認証付きで 200 を返す
  // ===========================================================================
  test('FAV-003: API GET /api/v1/me/favorites が 200 を返す', async () => {
    const resp = await page.request.get(`${API_BASE_URL}/api/v1/me/favorites`, {
      headers: { Authorization: `Bearer ${sharedToken}` },
    })
    expect(resp.status()).toBe(200)
    const body = await resp.json()
    expect(Array.isArray(body.data)).toBe(true)
    // seed 済 3 件以上が含まれていること
    expect(body.data.length).toBeGreaterThanOrEqual(3)
  })

  // ===========================================================================
  // FAV-004: API: POST で TEAM を追加できる
  //
  //   既に seed で TEAM:1, TEAM:2 が登録済のため、TEAM:5 (横浜FCジュニアA) を追加する。
  //   先頭 (displayOrder=0) に挿入される仕様。
  //   テスト後にロールバックのため DELETE する。
  // ===========================================================================
  test('FAV-004: POST /api/v1/me/favorites で TEAM 追加が成功する', async () => {
    // 既存リストに TEAM:5 が含まれている場合は事前に削除する（冪等化）
    const before = await listFavorites(page, sharedToken)
    const dup = before.find((f) => f.entityType === 'TEAM' && f.entityId === '5')
    if (dup) {
      await page.request.delete(`${API_BASE_URL}/api/v1/me/favorites/${dup.id}`, {
        headers: { Authorization: `Bearer ${sharedToken}` },
      })
    }

    const resp = await page.request.post(`${API_BASE_URL}/api/v1/me/favorites`, {
      headers: { Authorization: `Bearer ${sharedToken}`, 'Content-Type': 'application/json' },
      data: { entityType: 'TEAM', entityId: '5' },
    })
    expect(resp.status()).toBe(201)
    const body = await resp.json()
    expect(body.data.entityType).toBe('TEAM')
    expect(body.data.entityId).toBe('5')

    // ロールバック
    await page.request.delete(`${API_BASE_URL}/api/v1/me/favorites/${body.data.id}`, {
      headers: { Authorization: `Bearer ${sharedToken}` },
    })
  })

  // ===========================================================================
  // FAV-005: 追加した favorite が GET 一覧に含まれることを検証
  // ===========================================================================
  test('FAV-005: POST → GET で配列に含まれる', async () => {
    // 既存重複を掃除
    const before = await listFavorites(page, sharedToken)
    const dup = before.find((f) => f.entityType === 'TEAM' && f.entityId === '6')
    if (dup) {
      await page.request.delete(`${API_BASE_URL}/api/v1/me/favorites/${dup.id}`, {
        headers: { Authorization: `Bearer ${sharedToken}` },
      })
    }

    // 追加
    const addResp = await page.request.post(`${API_BASE_URL}/api/v1/me/favorites`, {
      headers: { Authorization: `Bearer ${sharedToken}`, 'Content-Type': 'application/json' },
      data: { entityType: 'TEAM', entityId: '6' },
    })
    expect(addResp.status()).toBe(201)
    const addedId = (await addResp.json()).data.id as string

    // 一覧に含まれることを確認
    const after = await listFavorites(page, sharedToken)
    const found = after.find((f) => f.id === addedId)
    expect(found).toBeDefined()
    expect(found?.entityType).toBe('TEAM')
    expect(found?.entityId).toBe('6')

    // ロールバック
    await page.request.delete(`${API_BASE_URL}/api/v1/me/favorites/${addedId}`, {
      headers: { Authorization: `Bearer ${sharedToken}` },
    })
  })

  // ===========================================================================
  // FAV-006: DELETE で削除できる
  // ===========================================================================
  test('FAV-006: DELETE /api/v1/me/favorites/{id} で削除できる', async () => {
    // 追加用 entity を準備
    const before = await listFavorites(page, sharedToken)
    const dup = before.find((f) => f.entityType === 'TEAM' && f.entityId === '7')
    if (dup) {
      await page.request.delete(`${API_BASE_URL}/api/v1/me/favorites/${dup.id}`, {
        headers: { Authorization: `Bearer ${sharedToken}` },
      })
    }

    const addResp = await page.request.post(`${API_BASE_URL}/api/v1/me/favorites`, {
      headers: { Authorization: `Bearer ${sharedToken}`, 'Content-Type': 'application/json' },
      data: { entityType: 'TEAM', entityId: '7' },
    })
    expect(addResp.status()).toBe(201)
    const newId = (await addResp.json()).data.id as string

    // 削除
    const delResp = await page.request.delete(
      `${API_BASE_URL}/api/v1/me/favorites/${newId}`,
      { headers: { Authorization: `Bearer ${sharedToken}` } },
    )
    expect(delResp.status()).toBe(204)

    // 一覧から消えていること
    const after = await listFavorites(page, sharedToken)
    expect(after.find((f) => f.id === newId)).toBeUndefined()
  })

  // ===========================================================================
  // FAV-007: 不正な entityType で 400 が返る
  //
  //   entityType を未定義の値 "INVALID" にすると Service 層で FAV_005 (400) を返す。
  //   request bean validation で 400 になる可能性もあるが、いずれにせよ 4xx であること。
  // ===========================================================================
  test('FAV-007: 不正な entityType で 4xx が返る', async () => {
    const resp = await page.request.post(`${API_BASE_URL}/api/v1/me/favorites`, {
      headers: { Authorization: `Bearer ${sharedToken}`, 'Content-Type': 'application/json' },
      data: { entityType: 'INVALID', entityId: '1' },
      failOnStatusCode: false,
    })
    // バリデーション失敗で 400 か、業務例外で 400 のいずれか
    expect(resp.status()).toBeGreaterThanOrEqual(400)
    expect(resp.status()).toBeLessThan(500)
  })

  // ===========================================================================
  // FAV-008: チーム詳細ページ /teams/{slug} が描画される
  //
  //   このプロジェクトはURL識別子を slug に一本化済みで、数値IDのURL
  //   (/teams/1 等) はチームページとして解決しない（アプリ外枠のみ描画され
  //   見出しが一切出ない）。既定は実機確認済みの slug 'team-000092'
  //   （circulation-member.spec.ts と同一チーム）。隔離DBでは E2E_TEAM_SLUG に
  //   e2e-user が所属する実在チームの slug を指定する。
  //
  //   F02.9 Phase 3 の FavoriteToggleButton は main 未マージのため、
  //   ボタン有無に依存せず「チームページ自体が描画される」レベルで検証する。
  //   将来 FavoriteToggleButton が組み込まれたら data-testid="favorite-toggle"
  //   など強い検証に書き換えること。
  // ===========================================================================
  test('FAV-008: /teams/{slug} ページが描画される (FavoriteToggleButton配置先)', async () => {
    // 既定は実機確認済みの team-000092。隔離DBでは実在チームの slug を指定する。
    await page.goto(`/teams/${E2E_TEAM_SLUG}`)
    await waitForHydration(page)
    await waitForSpinnerGone(page)

    // 認証通過し、/login にリダイレクトされないこと
    await expect(page).not.toHaveURL(/\/login/)

    // チームページの見出し（TeamPageHeader）が可視化されること。
    // 「認可エラーにならず表示される」ことをテキスト長ではなく明示的な要素で検証する。
    await expect(page.locator('h1, h2').first()).toBeVisible({ timeout: 15_000 })

    // チームページ本文に何かしらコンテンツが描画されること（緩く検証）
    const body = await page.locator('body').textContent()
    expect(body).toBeTruthy()
    expect((body ?? '').length).toBeGreaterThan(50)
  })

  // ===========================================================================
  test('FAV-009: WidgetFavorites のリフレッシュボタンが動作する', async () => {
    const widget = await openFavoritesWidget(page)

    await expectFavoritesLoaded(widget)
    // DashboardWidgetCard は refreshable のとき .pi-refresh アイコンを出す。
    // クリック後、WidgetFavorites.refresh() は useFavoritesApi().fetchFavorites() を呼び、
    // 実際には GET /api/v1/me/favorites が叩かれる
    // (frontend/app/components/widgets/WidgetFavorites.vue:128-134,
    //  frontend/app/composables/useFavoritesApi.ts:85-99)。
    // 固定スリープではなく、そのレスポンスを明示的に待つ。
    const refreshBtn = widget.locator('button').filter({ has: page.locator('.pi-refresh') }).first()
    const [refreshResp] = await Promise.all([
      page.waitForResponse(
        (r) => r.url().includes('/api/v1/me/favorites')
          && r.request().method() === 'GET',
        { timeout: 15_000 },
      ),
      refreshBtn.click(),
    ])
    expect(refreshResp.status()).toBe(200)

    await expectFavoritesLoaded(widget)
    await expect(widget).toBeVisible()
  })
})

// ===========================================================================
// FAV-010: 未認証アクセス
//
//   未認証であることがテストの本質のため、上の describe の共有 context には
//   巻き込まず、独立した storageState なしの context（従来どおりの page
//   フィクスチャ）のまま残す。
// ===========================================================================
test.describe('FAV-010: 未認証アクセス', () => {
  test.use({ storageState: { cookies: [], origins: [] } })

  test('FAV-010: 未認証時 /dashboard で /login にリダイレクトされる', async ({ page }) => {
    await page.goto('/dashboard')
    await page.waitForURL(/\/login/, { timeout: 20_000 })
    await waitForHydration(page)
    await expect(page.locator('input#email')).toBeVisible({ timeout: 10_000 })
  })
})
