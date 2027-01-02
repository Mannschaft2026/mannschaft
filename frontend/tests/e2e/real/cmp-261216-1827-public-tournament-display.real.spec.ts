/**
 * このテストは API モックを使わない実機テストです（CMP-261216-1827 大会の公開ページのアリシゼーションで見つかった表示の欠陥）。
 *
 * 実際に起動しているバックエンド・フロントエンドに対し、未ログインで公開大会の詳細を開く。`page.route` によるモックは使わない。
 *
 *   ⑤ 詳細を直接開いてもコンソールに hydration mismatch が出ない（英語。期間の Intl formatRange の区切りの空白が
 *      Node の ICU〔U+2009〕とブラウザの ICU〔U+0020〕で違い、SSR とクライアントで文字列が食い違っていた）
 *   ① 360px 幅の試合結果の札で、両チームの名前が切り詰められず全文読める
 *   ② 360px 幅の順位表の見出しが縦に折れず（見出し行が1行の高さ）、横に送ってもチーム名の列が残る
 *   ③④ 1440px 幅のトーナメント表でチーム名が切り詰められず、点数の無い BYE の枠の側は太字（勝ち）にならない
 *
 * 確認アリシゼーション（main 10f5ed6c3 の所見）:
 *   A 不戦勝（result=BYE）は「未定との予定試合」に見せない。試合の札は「相手なし」と状態「不戦勝」、トーナメント表は勝ち上がる側に「不戦勝」の印
 *   B 名前を解決できないチーム（非加盟チーム）は「—」だけで出さず「非表示のチーム」。名前は出さない。対戦表の列は潰れない
 *   D 360px 幅で順位表・トーナメント表が横にはみ出すとき、横に送れる案内（読み上げの説明つき）と右端の影が出る
 *
 * 前提データ: `node backend/scripts/seed-cmp-261216-1827-public-tournaments.js` で作る `backend/scripts/cmp-261216-1827-seed-summary.json`
 * （無ければ skip ではなく fail）。前提の閉鎖状態: 先行リリースの閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` が開。
 * レート制限: 検証環境では送信元がすべて 127.0.0.1 なので、各テストの前に公開 API の計数を消す（`E2E_VALKEY_CONTAINER`）。
 *
 * 実行（接続先はすべて環境変数。8080/3000 に固定しない）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> E2E_VALKEY_CONTAINER=<Valkey のコンテナ名> \
 *   PLAYWRIGHT_CHROME=/usr/bin/google-chrome npx playwright test --config=playwright-real.config.ts --no-deps \
 *     tests/e2e/real/cmp-261216-1827-public-tournament-display.real.spec.ts --reporter=list
 */
import { execFileSync } from 'node:child_process'
import { existsSync, readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { expect, test, type Page } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'

// 未認証で開く。ブラウザは検証環境の Chrome（PLAYWRIGHT_CHROME。未設定なら Playwright 同梱）
test.use({
  storageState: { cookies: [], origins: [] },
  launchOptions: { executablePath: process.env.PLAYWRIGHT_CHROME || undefined },
})

interface SeedSummary {
  orgs: Record<'public', { slug: string }>
  teams: Record<'publicA' | 'publicB' | 'private' | 'outsider', { name: string }>
  tournaments: Record<'league' | 'knockout', { id: number }>
}

const SUMMARY_PATH = fileURLToPath(new URL('../../../../backend/scripts/cmp-261216-1827-seed-summary.json', import.meta.url))

function loadSeed(): SeedSummary {
  if (!existsSync(SUMMARY_PATH)) {
    throw new Error(`seed サマリーが無い: ${SUMMARY_PATH}。node backend/scripts/seed-cmp-261216-1827-public-tournaments.js を先に流すこと（データが無いまま skip しない）`)
  }
  return JSON.parse(readFileSync(SUMMARY_PATH, 'utf8')) as SeedSummary
}

function clearPublicRateLimit(): void {
  const container = process.env.E2E_VALKEY_CONTAINER
  if (!container) throw new Error('E2E_VALKEY_CONTAINER（検証環境の Valkey のコンテナ名）が未設定')
  const keys = execFileSync('docker', ['exec', container, 'valkey-cli', '--scan', '--pattern', 'mannschaft:rate:public-api:*'], { encoding: 'utf8' })
    .split('\n').map(s => s.trim()).filter(Boolean)
  if (keys.length > 0) execFileSync('docker', ['exec', container, 'valkey-cli', 'del', ...keys], { encoding: 'utf8' })
}

const seed = loadSeed()
const detailPath = (tId: number) => `/public/organizations/${seed.orgs.public.slug}/tournaments/${tId}`

async function useLocale(page: Page, locale: 'en' | 'ja') {
  const baseURL = test.info().project.use.baseURL ?? process.env.BASE_URL ?? 'http://localhost:3000'
  await page.context().addCookies([{ name: 'i18n_locale', value: locale, url: baseURL }])
}

test.beforeEach(() => clearPublicRateLimit())

test.describe('CMP-261216-1827 公開の大会詳細の表示（アリシゼーション）', () => {
  test('⑤ 詳細を直接開いても hydration mismatch が出ない（英語）', async ({ page }) => {
    await useLocale(page, 'en')
    const hydrationLogs: string[] = []
    page.on('console', (msg) => {
      if (/hydration/i.test(msg.text())) hydrationLogs.push(msg.text())
    })
    for (const { id } of [seed.tournaments.league, seed.tournaments.knockout]) {
      await page.goto(detailPath(id))
      await waitForHydration(page)
      await expect(page.getByRole('heading', { level: 1 })).toBeVisible()
    }
    expect(hydrationLogs).toEqual([])
  })

  test('①② 360px 幅: 試合結果の両チーム名を全文出し、順位表の見出しは折れず、横に送ってもチーム名が残る', async ({ page }) => {
    await useLocale(page, 'ja')
    await page.setViewportSize({ width: 360, height: 800 })
    await page.goto(detailPath(seed.tournaments.league.id))
    await waitForHydration(page)

    const names = page.getByTestId('fixture-team-name')
    await expect(names.first()).toBeVisible()
    const texts = await names.allTextContents()
    expect(texts.map(t => t.trim())).toEqual(expect.arrayContaining([seed.teams.publicA.name, seed.teams.publicB.name]))
    // 切り詰め（中身が箱より広い）が無い
    const clipped = await names.evaluateAll(els => els.filter(e => e.scrollWidth > e.clientWidth + 1).map(e => e.textContent))
    expect(clipped).toEqual([])

    const table = page.getByTestId('standings-table')
    const headerHeights = await table.locator('thead th').evaluateAll(ths => ths.map(th => th.getBoundingClientRect().height))
    // 1文字ずつ縦に折れると 100px を超える（修正前は 145px）
    expect(Math.max(...headerHeights)).toBeLessThan(60)

    const teamCell = table.locator('tbody tr').first().locator('td').nth(1)
    const before = await teamCell.boundingBox()
    await table.locator('.p-datatable-table-container').evaluate((el) => { el.scrollLeft = el.scrollWidth })
    const after = await teamCell.boundingBox()
    expect(after?.x).toBeCloseTo(before?.x ?? -1, 0)
    await expect(teamCell).toBeInViewport()
  })

  test('③④ 1440px 幅: トーナメント表のチーム名は全文、点数の無い BYE の枠は太字にならない', async ({ page }) => {
    await useLocale(page, 'ja')
    await page.setViewportSize({ width: 1440, height: 900 })
    await page.goto(detailPath(seed.tournaments.knockout.id))
    await waitForHydration(page)

    const names = page.getByTestId('bracket-team-name')
    await expect(names.first()).toBeVisible()
    const clipped = await names.evaluateAll(els => els.filter(e => e.scrollWidth > e.clientWidth + 1).map(e => e.textContent))
    expect(clipped).toEqual([])

    // BYE の試合（相手なし）: 勝ち上がる側は決まっていても点数が無いので太字にしない
    const byeMatch = page.getByTestId('tournament-bracket-match').filter({ hasText: seed.teams.private.name }).filter({ hasText: '相手なし' })
    await expect(byeMatch).toHaveCount(1)
    const weights = await byeMatch.getByTestId('bracket-team-name').evaluateAll(els => els.map(e => getComputedStyle(e).fontWeight))
    expect(weights.every(w => Number(w) < 600)).toBe(true)
  })

  test('A 不戦勝: 試合の札は「相手なし」と状態「不戦勝」、トーナメント表は勝ち上がる側に「不戦勝」の印（太字にしない）', async ({ page }) => {
    await useLocale(page, 'ja')
    await page.setViewportSize({ width: 1440, height: 900 })
    await page.goto(detailPath(seed.tournaments.knockout.id))
    await waitForHydration(page)

    // 試合の札（節ごとの結果）
    const byeCard = page.getByTestId('tournament-matchday-results').locator('li').filter({ hasText: seed.teams.private.name }).filter({ hasText: '相手なし' })
    await expect(byeCard).toHaveCount(1)
    await expect(byeCard.getByTestId('fixture-status')).toHaveText('不戦勝')
    await expect(byeCard).not.toContainText('未定')
    await expect(byeCard).not.toContainText('予定')

    // トーナメント表
    const byeMatch = page.getByTestId('tournament-bracket-match').filter({ hasText: '相手なし' })
    await expect(byeMatch).toHaveCount(1)
    const mark = byeMatch.getByTestId('bracket-bye')
    await expect(mark).toHaveText('不戦勝')
    // 印は勝ち上がる側（チームのいる側）の行
    await expect(byeMatch.locator('div').filter({ has: page.getByTestId('bracket-bye') })).toContainText(seed.teams.private.name)
    const weights = await byeMatch.getByTestId('bracket-team-name').evaluateAll(els => els.map(e => getComputedStyle(e).fontWeight))
    expect(weights.every(w => Number(w) < 600)).toBe(true)
  })

  test('B 名前を解決できないチームは「非表示のチーム」（名前は出さない）。対戦表の列は潰れない（360px）', async ({ page }) => {
    await useLocale(page, 'ja')
    await page.setViewportSize({ width: 360, height: 800 })
    await page.goto(detailPath(seed.tournaments.league.id))
    await waitForHydration(page)

    const standings = page.getByTestId('standings-table')
    await expect(standings).toContainText('非表示のチーム')
    await expect(page.getByTestId('tournament-matchday-results')).toContainText('非表示のチーム')
    const matrix = page.getByTestId('matrix-table')
    await expect(matrix).toContainText('非表示のチーム')
    // チーム名の位置に「—」だけを出さない（対角の記号と紛れない）
    const teamCells = await standings.locator('tbody tr').evaluateAll(trs => trs.map(tr => tr.querySelectorAll('td')[1]?.textContent?.trim()))
    expect(teamCells).not.toContain('—')
    const headers = await matrix.locator('thead th').allTextContents()
    expect(headers.slice(1).map(h => h.trim())).not.toContain('—')
    // 非加盟チームの名前は出さない
    await expect(page.locator('body')).not.toContainText(seed.teams.outsider.name)

    // 「未対戦」が1文字ずつ縦に並ばない（セルが1行の高さ）
    const cellHeights = await matrix.locator('tbody td').evaluateAll(tds => tds.map(td => td.getBoundingClientRect().height))
    const rowHeaderHeights = await matrix.locator('tbody th').evaluateAll(ths => ths.map(th => th.getBoundingClientRect().height))
    expect(Math.max(...cellHeights)).toBeLessThanOrEqual(Math.max(...rowHeaderHeights) + 1)
    const minWidth = await matrix.locator('tbody td').evaluateAll(tds => Math.min(...tds.map(td => td.getBoundingClientRect().width)))
    expect(minWidth).toBeGreaterThanOrEqual(64)
  })

  test('D 360px 幅: 順位表・トーナメント表に横に送れる案内（読み上げの説明つき）と右端の影が出て、右端まで送ると影が消える', async ({ page }) => {
    await useLocale(page, 'ja')
    await page.setViewportSize({ width: 360, height: 800 })

    for (const { id, section } of [
      { id: seed.tournaments.league.id, section: '#public-tournament-standings' },
      { id: seed.tournaments.knockout.id, section: '#public-tournament-bracket' },
    ]) {
      await page.goto(detailPath(id))
      await waitForHydration(page)
      const area = page.locator('section', { has: page.locator(section) })
      const hint = area.getByTestId('scroll-hint')
      await expect(hint).toHaveText('表は横にスクロールできます')
      const region = area.locator('[role="region"][aria-describedby]')
      await expect(region).toHaveCount(1)
      await expect(region).toHaveAttribute('tabindex', '0')
      await expect(region).toHaveAttribute('aria-describedby', (await hint.getAttribute('id'))!)
      await expect(area.getByTestId('scroll-shadow')).toBeVisible()
      await region.evaluate((el) => { el.scrollLeft = el.scrollWidth })
      await expect(area.getByTestId('scroll-shadow')).toHaveCount(0)
    }
  })

  test('G 大会ページの戻るリンク・すべての大会を見るのタップ領域は 44px 以上（360px）', async ({ page }) => {
    await useLocale(page, 'ja')
    await page.setViewportSize({ width: 360, height: 800 })
    await page.goto(detailPath(seed.tournaments.league.id))
    await waitForHydration(page)
    const heights = await page.getByTestId('public-tournament-back-link').evaluateAll(els => els.map(e => e.getBoundingClientRect().height))
    expect(heights).toHaveLength(2)
    for (const h of heights) expect(h).toBeGreaterThanOrEqual(44)

    await page.goto(`/public/organizations/${seed.orgs.public.slug}/tournaments`)
    await waitForHydration(page)
    const listBack = await page.getByTestId('public-tournament-back-link').boundingBox()
    expect(listBack?.height ?? 0).toBeGreaterThanOrEqual(44)
  })
})
