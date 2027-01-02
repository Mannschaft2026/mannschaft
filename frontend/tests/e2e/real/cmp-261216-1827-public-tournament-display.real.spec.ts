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
  teams: Record<'publicA' | 'publicB' | 'private', { name: string }>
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

    // BYE の試合（相手が未定）: 勝ち上がる側は決まっていても点数が無いので太字にしない
    const byeMatch = page.getByTestId('tournament-bracket-match').filter({ hasText: seed.teams.private.name }).filter({ hasText: '未定' })
    await expect(byeMatch).toHaveCount(1)
    const weights = await byeMatch.getByTestId('bracket-team-name').evaluateAll(els => els.map(e => getComputedStyle(e).fontWeight))
    expect(weights.every(w => Number(w) < 600)).toBe(true)
  })
})
