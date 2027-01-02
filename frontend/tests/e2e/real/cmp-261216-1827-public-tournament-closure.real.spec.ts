/**
 * このテストは API モックを使わない実機テストです（CMP-261216-1827 PR-2〔FE〕AC-23 先行リリースの閉鎖）。
 *
 * 先行リリースの閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` が **閉** の環境で流す（開なら fail。開の確かめは
 * `cmp-261216-1827-public-tournament-pages.real.spec.ts`）。閉鎖キーは運営の機能フラグ API
 * （PUT /api/v1/system-admin/feature-flags/FEATURE_EXTENDED_SCOPE_ENABLED）で切り替える。FE のサーバ側の閉鎖判定は
 * 5 秒の TTL で公開フラグ API を読み直すので、切り替えの後 5 秒以上あけてから流す。
 * 前提データ: `node backend/scripts/seed-cmp-261216-1827-public-tournaments.js`（無ければ fail）。
 *
 *   AC-23 実機 E2E: 閉鎖中は新ルート（一覧・詳細）を SSR でも HTTP 404 にし
 *         （画面は閉鎖表示「現在この機能は提供していません」）。公開組織ページは 200 のまま大会タブを出さず、ブラウザから公開大会 API を呼ばない。
 *         未ログイン・ログイン済みの部外者・主催組織の管理者のどの立場でも同じ
 *
 * 実行は pages の spec と同じ環境変数（BASE_URL・API_BASE_URL・E2E_VALKEY_CONTAINER・PLAYWRIGHT_CHROME）。
 */
import { expect, test } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import {
  CLOSED_TITLE, chromeLaunchOptions, clearPublicRateLimit, detailPath, extendedScopeOpen, listPath, loadSeed, login,
} from './helpers/cmp1827-world'

test.use({ storageState: { cookies: [], origins: [] }, launchOptions: chromeLaunchOptions() })

const seed = loadSeed()
const PUB = seed.orgs.public.slug

test.beforeAll(async ({ request }) => {
  expect(await extendedScopeOpen(request), '先行リリースの閉鎖キーが閉の環境で流すこと').toBe(false)
})

test.beforeEach(() => {
  clearPublicRateLimit()
})

test('AC-23 閉鎖中は一覧・詳細を SSR でも HTTP 404 にする（SEO タグも出さない）', async ({ request }) => {
  for (const path of [listPath(PUB), detailPath(PUB, seed.tournaments.league.id)]) {
    const res = await request.get(path, { maxRedirects: 0 })
    expect(res.status(), path).toBe(404)
    const html = await res.text()
    expect(html, path).not.toContain(seed.tournaments.league.name)
    expect(html, path).not.toMatch(/<meta[^>]+property="og:title"/)
  }
})

const roles: Array<[string, string | null]> = [
  ['未ログイン', null],
  ['ログイン済みの部外者', 'e2e-outsider@test.mannschaft.local'],
  ['主催組織の管理者', seed.orgAdmin.email],
]
for (const [label, email] of roles) {
  test(`AC-23 ${label}: 閉鎖中の公開組織ページは 200 のまま大会タブを出さず大会 API を呼ばない。大会ページの直打ちは 404`, async ({ page }) => {
    if (email) await login(page, email)
    const tournamentApiCalls: string[] = []
    page.on('request', (req) => {
      if (/\/api\/v1\/public\/organizations\/[^/]+\/tournaments/.test(req.url())) tournamentApiCalls.push(req.url())
    })
    const res = await page.goto(`/public/organizations/${PUB}`)
    expect(res?.status()).toBe(200)
    await waitForHydration(page)
    await expect(page.getByRole('tab', { name: '投稿' })).toBeVisible({ timeout: 30_000 })
    await expect(page.getByRole('tab', { name: '大会' })).toHaveCount(0)
    await expect(page.getByTestId('public-tournaments-section')).toHaveCount(0)

    for (const path of [listPath(PUB), detailPath(PUB, seed.tournaments.league.id)]) {
      const r = await page.goto(path)
      expect(r?.status(), path).toBe(404)
      // 閉鎖の 404 は「提供していません」の閉鎖表示（app/error.vue の FEATURE_DISABLED）
      await expect(page.getByRole('heading', { name: CLOSED_TITLE }), path).toBeVisible()
      await expect(page.locator('body'), path).not.toContainText(seed.tournaments.league.name)
    }
    expect(tournamentApiCalls).toEqual([])
  })
}
