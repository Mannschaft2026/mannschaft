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
 *   AC-20（大会 API だけの 5xx）は実機で故障を起こせないので vitest で確かめる
 */
import { existsSync, readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { expect, test, type APIRequestContext, type Page } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'

// 全テストを未認証で実行する（公開ページは未ログインで到達できることが要件）
test.use({ storageState: { cookies: [], origins: [] } })

interface SeedSummary {
  orgs: Record<'public' | 'private' | 'empty', { id: number, slug: string, name: string }>
  teams: Record<'publicA' | 'publicB' | 'private' | 'outsider', { id: number, slug: string, name: string }>
  tournaments: Record<'league' | 'knockout' | 'groupKnockout' | 'private' | 'draft' | 'cancelled' | 'privateOrg', { id: number, name: string }>
  divisions: Record<'league1' | 'league2Uncomputed' | 'knockout' | 'groupKnockout' | 'groupKnockoutFinal', number>
}

const SUMMARY_PATH = resolve(__dirname, '../../../../backend/scripts/cmp-261216-1827-seed-summary.json')

function loadSeed(): SeedSummary {
  if (!existsSync(SUMMARY_PATH)) {
    throw new Error(`seed サマリーが無い: ${SUMMARY_PATH}。node backend/scripts/seed-cmp-261216-1827-public-tournaments.js を先に流すこと（データが無いまま skip しない）`)
  }
  return JSON.parse(readFileSync(SUMMARY_PATH, 'utf8')) as SeedSummary
}

const seed = loadSeed()
const PUB = seed.orgs.public.slug
const listPath = (slug: string) => `/public/organizations/${slug}/tournaments`
const detailPath = (slug: string, tId: number | string) => `/public/organizations/${slug}/tournaments/${tId}`

async function rawHtml(request: APIRequestContext, path: string, headers: Record<string, string> = {}) {
  const res = await request.get(path, { headers, maxRedirects: 0 })
  return { status: res.status(), html: await res.text() }
}

/** 閉鎖キーが開であること（前提）。閉なら本 spec は意味を成さないので fail させる。 */
test.beforeAll(async ({ request }) => {
  const res = await request.get('/api/v1/public/feature-flags')
  expect(res.status(), '公開フラグ API が読めること').toBe(200)
  const flags = (await res.json()).data as Array<{ flagKey: string, enabled: boolean }>
  const open = flags.some(f => f.flagKey === 'FEATURE_EXTENDED_SCOPE_ENABLED' && f.enabled)
  expect(open, '先行リリースの閉鎖キーが開の環境で流すこと（閉の確かめは closure の spec）').toBe(true)
})

/** タブを選択状態になるまで押す（dev のハイドレーション前のクリックは捨てられる。public-page-tabs.spec.ts と同じ作法）。 */
async function selectTab(page: Page, name: string | RegExp) {
  const tab = page.getByRole('tab', { name })
  await expect(tab).toBeVisible({ timeout: 30_000 })
  let lastClickError = ''
  const selected = expect.poll(async () => {
    try {
      await tab.click()
    }
    catch (e) {
      // ハイドレーション前の描画差し替えでクリックが外れることがある。最後の失敗はメッセージに出す。
      lastClickError = e instanceof Error ? e.message.split('\n')[0]! : String(e)
    }
    return tab.getAttribute('aria-selected')
  }, { message: `タブ ${String(name)} が選択されること`, timeout: 60_000, intervals: [1000, 2000, 3000] }).toBe('true')
  try {
    await selected
  }
  catch (e) {
    throw new Error(`タブ ${String(name)} が選択されない（最後のクリック失敗: ${lastClickError || 'なし'}）`, { cause: e })
  }
}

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
  test('AC-19 非加盟チームは「—」、非公開の加盟チームは名前だけ（リンクなし）、公開チームはリンク', async ({ page }) => {
    await page.goto(detailPath(PUB, seed.tournaments.league.id))
    await waitForHydration(page)
    const standings = page.getByTestId('standings-table')
    await expect(standings).toBeVisible()
    await expect(standings).not.toContainText(seed.teams.outsider.name)
    await expect(standings).toContainText('—')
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
    const baseURL = test.info().project.use.baseURL ?? process.env.BASE_URL ?? 'http://localhost:3000'
    await page.context().addCookies([{ name: 'i18n_locale', value: 'en', url: baseURL }])
    await page.setViewportSize({ width: 390, height: 844 })
    await page.goto(detailPath(PUB, seed.tournaments.league.id))
    await waitForHydration(page)
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
    expect(overflow, '横スクロールが出ないこと').toBeLessThanOrEqual(0)
  })
})
