/**
 * このテストは API モックを使わない実機テストです（CMP-261216-1827 PR-2〔FE〕大会の公開ページ）。
 *
 * 実際に起動しているバックエンド・フロントエンドに対し、未ログインで公開大会の一覧・詳細を開く。
 * `page.route` によるモックは使わない。SSR の確認は JS を実行しない HTTP 取得（`request.get`）の HTML で行う。
 *
 * 前提データ: `node backend/scripts/seed-cmp-261216-1827-public-tournaments.js` を流し、
 * `backend/scripts/cmp-261216-1827-seed-summary.json` ができていること（無ければ skip ではなく fail）。
 * 前提の閉鎖状態: 先行リリースの閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` が開（閉なら fail）。
 * 閉鎖中の確かめは `cmp-261216-1827-public-tournament-closure.real.spec.ts`（閉の環境で流す）。
 *
 * AC と確かめ方（vitest 側は tests/unit/pages/public/public-tournament-pages.spec.ts・public-pages-closure.spec.ts）:
 *   AC-16 実機 E2E: JS 無しの HTML に公開大会名が入り、非公開・下書き・中止の大会名は入らない
 *   AC-17 実機 E2E: 詳細の HTML に部門タブ・順位表・節ごとの対戦とスコア、LEAGUE はマトリクス・KNOCKOUT はトーナメント表、
 *         GROUP_KNOCKOUT は部門ごと（行き先で結ばれた試合がある部門はトーナメント表、無い部門はマトリクス。殿の裁定で読み替え）。
 *         BE は GROUP_KNOCKOUT の全部門をリーグとして生成するので、seed もその形（決勝部門もマトリクスで出る）。トーナメント表は KNOCKOUT で確かめる
 *   AC-18 実機 E2E: 公開組織ページの大会タブからクリックで一覧・詳細へ行ける
 *   AC-19 実機 E2E: 名前 null（非加盟チーム）は「—」、非公開の加盟チームは名前だけ（リンクなし）、未計算の部門・0 件の組織は空状態
 *   AC-21 実機 E2E: 非公開の大会・非公開の組織・別組織の大会 ID・存在しない ID の直打ちは HTTP 404
 *   AC-22 実機 E2E: title・description・OGP・canonical・hreflang が HTML に出て、404 には出ない
 *   AC-24 実機 E2E: 英語表示でキーの生文字列や日本語の UI 文言が出ない
 *   AC-20 実機 E2E: 大会 API だけの 5xx（検証専用 DB で大会の表を一時的に別名にして起こす）は 404 にせず、SSR は HTTP 503・noindex・
 *         SEO タグ無し、画面は再試行ボタン付きのエラー。表を戻して再試行を押すと中身が出る
 *   AC-21 実機 E2E（429）: 一覧区分のレート制限を使い切ると、ページは HTTP 429 のエラーページ（SEO タグ無し）
 *   ロール横断（AC-13）: 未ログイン・ログイン済みの部外者・主催組織の管理者の 3 つの立場で、公開大会は見え、
 *         非公開の大会・別組織の大会 ID・非公開組織の slug の直打ちは 404 のエラーページ。管理者はログイン後の大会一覧で
 *         非公開の大会が見える（＝公開ページで 404 なのは権限の有無ではなく公開範囲による）
 *
 * 実行（接続先はすべて環境変数。8080/3000 に固定しない）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> E2E_DB_PORT=<MySQL> E2E_VALKEY_CONTAINER=<Valkey のコンテナ名> \
 *   PLAYWRIGHT_CHROME=/usr/bin/google-chrome npx playwright test --config=playwright-real.config.ts --no-deps \
 *     tests/e2e/real/cmp-261216-1827-public-tournament-pages.real.spec.ts --reporter=list
 * レート制限: 検証環境では SSR もブラウザも送信元 127.0.0.1 で BE に届くので、各テストの前に公開 API の計数を消す
 * （helpers/cmp1827-world.ts の clearPublicRateLimit）。
 */
import { expect, test } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import {
  GENERIC_ERROR_TITLE, NOT_FOUND_TITLE, chromeLaunchOptions, clearPublicRateLimit, detailPath, env, extendedScopeOpen, listPath,
  loadSeed, login, openDb, rawHtml, selectTab, withTableMissing, type Db,
} from './helpers/cmp1827-world'

// 既定は未認証（公開ページは未ログインで到達できることが要件）。ロール横断のテストだけ中でログインする
test.use({ storageState: { cookies: [], origins: [] }, launchOptions: chromeLaunchOptions() })

const seed = loadSeed()
const PUB = seed.orgs.public.slug
const OUTSIDER = 'e2e-outsider@test.mannschaft.local'

/** 閉鎖キーが開であること（前提）。閉なら本 spec は意味を成さないので fail させる。 */
test.beforeAll(async ({ request }) => {
  expect(await extendedScopeOpen(request), '先行リリースの閉鎖キーが開の環境で流すこと（閉の確かめは closure の spec）').toBe(true)
})

test.beforeEach(() => {
  clearPublicRateLimit()
})

test.describe('AC-16 公開大会一覧の SSR', () => {
  test('AC-16 JS 無しの HTML に公開大会名が入り、非公開・下書き・中止の大会名は入らない', async ({ request }) => {
    const { status, html } = await rawHtml(request, listPath(PUB))
    expect(status).toBe(200)
    for (const t of [seed.tournaments.league, seed.tournaments.knockout, seed.tournaments.groupKnockout]) {
      expect(html, `公開大会 ${t.name}`).toContain(t.name)
    }
    for (const t of [seed.tournaments.private, seed.tournaments.draft, seed.tournaments.cancelled, seed.tournaments.privateOrg]) {
      expect(html, `出してはならない大会 ${t.name}`).not.toContain(t.name)
    }
    expect(html).toContain(`href="${detailPath(PUB, seed.tournaments.league.id)}"`)
  })

  test('AC-19 大会 0 件の公開組織は空状態（200）', async ({ request }) => {
    const { status, html } = await rawHtml(request, listPath(seed.orgs.empty.slug))
    expect(status).toBe(200)
    expect(html).toContain('data-testid="public-tournament-empty"')
  })
})

test.describe('AC-17 公開大会詳細の SSR', () => {
  test('AC-17 LEAGUE: 部門タブ・順位表・節ごとの対戦とスコア・マトリクス（ブラケットは無し）', async ({ request }) => {
    const { status, html } = await rawHtml(request, detailPath(PUB, seed.tournaments.league.id))
    expect(status).toBe(200)
    expect(html).toContain(seed.tournaments.league.name)
    expect(html).toContain('1部')
    expect(html).toContain('2部（未計算）')
    expect(html).toContain('data-testid="standings-table"')
    expect(html).toContain('data-testid="tournament-matchday-results"')
    expect(html).toContain('3 - 1')
    expect(html).toContain(seed.teams.publicA.name)
    expect(html).toContain('data-testid="matrix-table"')
    expect(html).not.toContain('data-testid="tournament-bracket"')
  })

  test('AC-17 KNOCKOUT: ブラケット（マトリクスは無し）', async ({ request }) => {
    const { status, html } = await rawHtml(request, detailPath(PUB, seed.tournaments.knockout.id))
    expect(status).toBe(200)
    expect(html).toContain('data-testid="tournament-bracket"')
    // トーナメント表の列見出し（回戦名）が「準決勝」「決勝」の順にそろうこと（「準決勝」の部分一致で「決勝」を通さない）
    const start = html.indexOf('data-testid="tournament-bracket"')
    const bracketHtml = html.slice(start, html.indexOf('</section>', start))
    const roundTitles = [...bracketHtml.matchAll(/<h3[^>]*>([^<]*)<\/h3>/g)].map(m => m[1]!.trim())
    expect(roundTitles).toEqual(['準決勝', '決勝'])
    expect(html).not.toContain('data-testid="matrix-table"')
  })

  test('AC-17 KNOCKOUT の画面: トーナメント表の各枠にチーム名が入り、BYE の相手は「相手なし」（不戦勝の印）、未確定の枠は「未定」', async ({ page }) => {
    const res = await page.goto(detailPath(PUB, seed.tournaments.knockout.id))
    expect(res?.status()).toBe(200)
    await waitForHydration(page)
    const bracket = page.getByTestId('tournament-bracket')
    await expect(bracket).toBeVisible()
    await expect(bracket.getByRole('heading', { level: 3 })).toHaveText(['準決勝', '決勝'])
    const matches = bracket.getByTestId('tournament-bracket-match')
    await expect(matches).toHaveCount(3)
    // 準決勝 1: 公開チーム A 2 - 0 公開チーム B
    await expect(matches.nth(0)).toContainText(seed.teams.publicA.name)
    await expect(matches.nth(0)).toContainText(seed.teams.publicB.name)
    await expect(matches.nth(0)).toContainText('2')
    // 準決勝 2: 非公開の加盟チーム（名前だけ）と BYE（相手なし・不戦勝の印。CMP-261216-1827 確認アリシゼーション A）
    await expect(matches.nth(1)).toContainText(seed.teams.private.name)
    await expect(matches.nth(1)).toContainText('相手なし')
    await expect(matches.nth(1)).toContainText('不戦勝')
    await expect(matches.nth(1)).not.toContainText('未定')
    // 決勝: 勝ち上がった 2 チーム
    await expect(matches.nth(2)).toContainText(seed.teams.publicA.name)
    await expect(matches.nth(2)).toContainText(seed.teams.private.name)
    await expect(page.getByTestId('matrix-table')).toHaveCount(0)
  })

  test('AC-17 GROUP_KNOCKOUT: 部門ごとの出し分け（BE の生成どおり行き先の無いグループ・決勝の部門はマトリクス）', async ({ request }) => {
    for (const division of [seed.divisions.groupKnockout, seed.divisions.groupKnockoutFinal]) {
      const { status, html } = await rawHtml(request, `${detailPath(PUB, seed.tournaments.groupKnockout.id)}?division=${division}`)
      expect(status).toBe(200)
      expect(html, `部門 ${division}`).toContain('data-testid="matrix-table"')
      // 順位表はグループの部門だけ seed にある（決勝の部門は未計算の空状態）
      if (division === seed.divisions.groupKnockout) expect(html).toContain('data-testid="standings-table"')
      expect(html, `部門 ${division}`).not.toContain('data-testid="tournament-bracket"')
    }
  })

  test('AC-17 部門タブを押すと別の部門に切り替わる（未計算の部門は空状態）', async ({ page }) => {
    const res = await page.goto(detailPath(PUB, seed.tournaments.league.id))
    expect(res?.status()).toBe(200)
    await waitForHydration(page)
    await selectTab(page, '2部（未計算）')
    await expect(page).toHaveURL(new RegExp(`division=${seed.divisions.league2Uncomputed}`))
    await expect(page.getByText('順位データがありません')).toBeVisible({ timeout: 15_000 })
    await expect(page.getByText('対戦カードがまだありません')).toBeVisible()
  })
})

test.describe('AC-19 名前 null・非公開チーム', () => {
  test('AC-19 非加盟チームは「非表示のチーム」、非公開の加盟チームは名前だけ（リンクなし）、公開チームはリンク', async ({ page }) => {
    await page.goto(detailPath(PUB, seed.tournaments.league.id))
    await waitForHydration(page)
    const standings = page.getByTestId('standings-table')
    await expect(standings).toBeVisible()
    await expect(standings).not.toContainText(seed.teams.outsider.name)
    await expect(standings).toContainText('非表示のチーム')
    await expect(standings).toContainText(seed.teams.private.name)
    await expect(standings.getByRole('link', { name: seed.teams.private.name })).toHaveCount(0)
    await expect(standings.getByRole('link', { name: seed.teams.publicA.name })).toHaveAttribute('href', `/public/teams/${seed.teams.publicA.slug}`)
    // 日時 null の試合は日付未定
    await expect(page.getByTestId('tournament-matchday-results')).toContainText('日付未定')
  })
})

test.describe('AC-18 公開組織ページの大会タブからの導線', () => {
  test('AC-18 大会タブ → 詳細、大会タブ → 一覧へクリックで行ける', async ({ page }) => {
    const res = await page.goto(`/public/organizations/${PUB}`)
    expect(res?.status()).toBe(200)
    await waitForHydration(page)
    await selectTab(page, '大会')
    const section = page.getByTestId('public-tournaments-section')
    await section.getByRole('link', { name: seed.tournaments.league.name }).click()
    await expect(page).toHaveURL(new RegExp(`${detailPath(PUB, seed.tournaments.league.id)}(\\?.*)?$`))
    await expect(page.getByRole('heading', { level: 1 })).toContainText(seed.tournaments.league.name)

    await page.goto(`/public/organizations/${PUB}`)
    await waitForHydration(page)
    await selectTab(page, '大会')
    await page.getByTestId('public-tournaments-view-all').click()
    await expect(page).toHaveURL(new RegExp(`${listPath(PUB)}$`))
    await expect(page.getByTestId('public-tournament-item').first()).toBeVisible()
  })
})

test.describe('AC-21 直打ちの HTTP 404', () => {
  const cases: Array<[string, () => string]> = [
    ['非公開の大会（MEMBERS_AND_ABOVE）', () => detailPath(PUB, seed.tournaments.private.id)],
    ['下書きの大会', () => detailPath(PUB, seed.tournaments.draft.id)],
    ['中止の大会', () => detailPath(PUB, seed.tournaments.cancelled.id)],
    ['非公開組織の一覧', () => listPath(seed.orgs.private.slug)],
    ['非公開組織の大会', () => detailPath(seed.orgs.private.slug, seed.tournaments.privateOrg.id)],
    ['別組織の大会 ID（非公開組織の大会を公開組織の slug で）', () => detailPath(PUB, seed.tournaments.privateOrg.id)],
    ['別組織の大会 ID（公開組織の大会を別の公開組織の slug で）', () => detailPath(seed.orgs.empty.slug, seed.tournaments.league.id)],
    ['アーカイブ済み組織の一覧', () => listPath(seed.orgs.archived.slug)],
    ['アーカイブ済み組織の大会', () => detailPath(seed.orgs.archived.slug, seed.tournaments.archivedOrg.id)],
    ['承諾前（PROVISIONED）組織の一覧', () => listPath(seed.orgs.provisioned.slug)],
    ['承諾前（PROVISIONED）組織の大会', () => detailPath(seed.orgs.provisioned.slug, seed.tournaments.provisionedOrg.id)],
    ['削除済み組織の一覧', () => listPath(seed.orgs.deleted.slug)],
    ['削除済み組織の大会', () => detailPath(seed.orgs.deleted.slug, seed.tournaments.deletedOrg.id)],
    ['公開組織の slug で承諾前組織の大会 ID', () => detailPath(PUB, seed.tournaments.provisionedOrg.id)],
    ['存在しない大会 ID', () => detailPath(PUB, 987654321)],
    ['数値でない大会 ID', () => detailPath(PUB, 'abc')],
    ['存在しない組織', () => listPath('cmp1827-no-such-org')],
  ]
  for (const [label, path] of cases) {
    test(`AC-21 ${label} は 404`, async ({ request }) => {
      const { status, html } = await rawHtml(request, path())
      expect(status, path()).toBe(404)
      // AC-22: 404 には大会ページの canonical・OGP を出さない
      expect(html).not.toMatch(new RegExp(`<link[^>]+rel="canonical"[^>]+href="[^"]*${path().replace(/[/?]/g, '\\$&')}"`))
      expect(html).not.toMatch(/<meta[^>]+property="og:title"/)
    })
  }
})

test.describe('AC-22 SEO', () => {
  test('AC-22 一覧・詳細の HTML に title・description・OGP・canonical・hreflang', async ({ request }) => {
    for (const path of [listPath(PUB), detailPath(PUB, seed.tournaments.league.id)]) {
      const { html } = await rawHtml(request, path)
      expect(html, path).toMatch(/<title>[^<]+<\/title>/)
      expect(html, path).toMatch(/<meta[^>]+name="description"[^>]+content="[^"]+"/)
      expect(html, path).toMatch(/<meta[^>]+property="og:title"[^>]+content="[^"]+"/)
      expect(html, path).toMatch(/<meta[^>]+property="og:description"/)
      expect(html, path).toMatch(new RegExp(`<link[^>]+rel="canonical"[^>]+href="[^"]*${path.replace(/\//g, '\\/')}"`))
      expect(html, path).toMatch(/<link[^>]+rel="alternate"[^>]+hreflang="en"/)
      expect(html, path).toMatch(/<link[^>]+rel="alternate"[^>]+hreflang="x-default"/)
    }
    const detail = (await rawHtml(request, detailPath(PUB, seed.tournaments.league.id))).html
    expect(detail.match(/<title>([^<]+)<\/title>/)?.[1]).toContain(seed.tournaments.league.name)
  })
})

test.describe('AC-24 英語表示', () => {
  test('AC-24 英語でキーの生文字列・日本語の UI 文言が出ず、崩れない', async ({ request, page }) => {
    const headers = { Cookie: 'i18n_locale=en' }
    for (const path of [listPath(PUB), detailPath(PUB, seed.tournaments.league.id), detailPath(PUB, seed.tournaments.knockout.id)]) {
      const { status, html } = await rawHtml(request, path, headers)
      expect(status, path).toBe(200)
      expect(html, path).not.toMatch(/tournament\.publicPage\.|public\.tournaments\.|match\.fixtures\./)
      expect(html, path).not.toContain('順位表')
      expect(html, path).not.toContain('試合結果')
    }
    // 390px 幅で横にはみ出さない（表は自分の枠の中で横スクロール）
    const baseURL = env('BASE_URL')
    await page.context().addCookies([{ name: 'i18n_locale', value: 'en', url: baseURL }])
    await page.setViewportSize({ width: 390, height: 844 })
    await page.goto(detailPath(PUB, seed.tournaments.league.id))
    await waitForHydration(page)
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
    expect(overflow, '横スクロールが出ないこと').toBeLessThanOrEqual(0)
  })
})

test.describe('ロール横断（未ログイン・ログイン済みの部外者・主催組織の管理者）', () => {
  const roles: Array<[string, string | null]> = [
    ['未ログイン', null],
    ['ログイン済みの部外者（どの組織にも所属しない）', OUTSIDER],
    ['主催組織の管理者（公開組織・非公開組織の ADMIN）', seed.orgAdmin.email],
  ]
  for (const [label, email] of roles) {
    test(`${label}: 公開大会は見え、非公開の大会・別組織の大会 ID・非公開組織の slug の直打ちは 404 のエラーページ`, async ({ page }) => {
      if (email) await login(page, email)

      const ok = await page.goto(detailPath(PUB, seed.tournaments.league.id))
      expect(ok?.status()).toBe(200)
      await waitForHydration(page)
      await expect(page.getByRole('heading', { level: 1 })).toContainText(seed.tournaments.league.name)
      await expect(page.getByTestId('standings-table')).toBeVisible()

      const denied: Array<[string, string, string]> = [
        ['非公開の大会', detailPath(PUB, seed.tournaments.private.id), seed.tournaments.private.name],
        ['別組織の大会 ID', detailPath(PUB, seed.tournaments.privateOrg.id), seed.tournaments.privateOrg.name],
        ['非公開組織の大会一覧', listPath(seed.orgs.private.slug), seed.tournaments.privateOrg.name],
        ['非公開組織の大会', detailPath(seed.orgs.private.slug, seed.tournaments.privateOrg.id), seed.tournaments.privateOrg.name],
      ]
      for (const [what, path, hiddenName] of denied) {
        const res = await page.goto(path)
        expect(res?.status(), `${what} ${path}`).toBe(404)
        await expect(page.getByRole('heading', { name: NOT_FOUND_TITLE }), `${what} のエラーページ`).toBeVisible()
        await expect(page.locator('body'), `${what} で大会名が漏れない`).not.toContainText(hiddenName)
        await expect(page.locator('body')).not.toContainText(seed.orgs.private.name)
      }
    })
  }

  test('主催組織の管理者はログイン後の大会一覧で非公開の大会が見える（公開ページの 404 は権限でなく公開範囲による）', async ({ page }) => {
    await login(page, seed.orgAdmin.email)
    const res = await page.goto(`/organizations/${PUB}/tournaments`)
    expect(res?.status()).toBe(200)
    await waitForHydration(page)
    await expect(page.getByText(seed.tournaments.league.name).first()).toBeVisible({ timeout: 30_000 })
    await expect(page.getByText(seed.tournaments.private.name).first()).toBeVisible()
  })
})

test.describe('AC-20 大会 API だけの 5xx は 404 にせず 503・再試行', () => {
  let db: Db
  test.beforeAll(async () => {
    db = await openDb()
  })
  test.afterAll(async () => {
    await db?.end()
  })

  test('AC-20 詳細: 部門一覧 API が 500 のとき SSR は 503・noindex・SEO タグ無し、画面は再試行。戻して再試行を押すと出る', async ({ page, request }) => {
    const path = detailPath(PUB, seed.tournaments.league.id)
    await withTableMissing(db, 'tournament_divisions', async () => {
      const api = await request.get(`${env('API_BASE_URL')}/api/v1/public/organizations/${seed.orgs.public.id}/tournaments/${seed.tournaments.league.id}/divisions`)
      expect(api.status(), '故障の注入で部門一覧 API が 5xx').toBeGreaterThanOrEqual(500)
      const { status, html } = await rawHtml(request, path)
      expect(status).toBe(503)
      expect(html).toMatch(/<meta[^>]+name="robots"[^>]+content="noindex, nofollow"/)
      expect(html).not.toMatch(/<meta[^>]+property="og:title"/)
      expect(html).not.toMatch(/<link[^>]+rel="canonical"/)
      expect(html).toContain('data-testid="public-tournament-load-error"')

      const res = await page.goto(path)
      expect(res?.status()).toBe(503)
      await waitForHydration(page)
      await expect(page.getByTestId('public-tournament-load-error')).toBeVisible()
      await expect(page.getByRole('heading', { name: NOT_FOUND_TITLE })).toHaveCount(0)
    })
    await page.getByTestId('public-tournament-load-error-retry').click()
    await expect(page.getByRole('heading', { level: 1 })).toContainText(seed.tournaments.league.name, { timeout: 30_000 })
    await expect(page.getByTestId('standings-table')).toBeVisible()
    await expect(page.getByTestId('public-tournament-load-error')).toHaveCount(0)
  })

  test('AC-20 一覧: 大会一覧 API が 500 のとき SSR は 503・noindex、画面は再試行。戻して再試行を押すと出る', async ({ page, request }) => {
    const path = listPath(PUB)
    await withTableMissing(db, 'tournaments', async () => {
      const { status, html } = await rawHtml(request, path)
      expect(status).toBe(503)
      expect(html).toMatch(/<meta[^>]+name="robots"[^>]+content="noindex, nofollow"/)
      expect(html).not.toMatch(/<meta[^>]+property="og:title"/)
      expect(html).not.toContain(seed.tournaments.league.name)

      const res = await page.goto(path)
      expect(res?.status()).toBe(503)
      await waitForHydration(page)
      await expect(page.getByTestId('public-tournament-load-error')).toBeVisible()
    })
    await page.getByTestId('public-tournament-load-error-retry').click()
    await expect(page.getByTestId('public-tournament-item').first()).toBeVisible({ timeout: 30_000 })
    await expect(page.getByText(seed.tournaments.league.name)).toBeVisible()
  })
})

test.describe('AC-21 レート制限の 429', () => {
  test('AC-21 一覧区分（未ログイン 60 回／分・IP）を使い切ると、詳細は HTTP 429 のエラーページ（SEO タグ無し）', async ({ request, page }) => {
    // 前提: 同じ送信元（127.0.0.1）から一覧区分の API を上限まで呼ぶ
    const listApi = `${env('API_BASE_URL')}/api/v1/public/organizations/${seed.orgs.public.id}/tournaments`
    let limited = false
    for (let i = 0; i < 80 && !limited; i++) {
      limited = (await request.get(listApi)).status() === 429
    }
    expect(limited, '一覧区分の上限に達すること').toBe(true)

    const path = detailPath(PUB, seed.tournaments.league.id)
    const { status, html } = await rawHtml(request, path)
    expect(status).toBe(429)
    expect(html).not.toMatch(/<meta[^>]+property="og:title"/)
    expect(html).not.toMatch(/<link[^>]+rel="canonical"/)

    const res = await page.goto(path)
    expect(res?.status()).toBe(429)
    await expect(page.getByRole('heading', { name: GENERIC_ERROR_TITLE })).toBeVisible()
    await expect(page.locator('body')).not.toContainText(seed.tournaments.league.name)
    clearPublicRateLimit()
  })
})
