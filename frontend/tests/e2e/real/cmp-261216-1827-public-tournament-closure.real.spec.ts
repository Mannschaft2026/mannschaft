/**
 * このテストは API モックを使わない実機テストです（CMP-261216-1827 PR-2〔FE〕AC-23 先行リリースの閉鎖）。
 *
 * 先行リリースの閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` が **閉** の環境で流す（開なら fail。開の確かめは
 * `cmp-261216-1827-public-tournament-pages.real.spec.ts`）。
 * 前提データ: `node backend/scripts/seed-cmp-261216-1827-public-tournaments.js`（無ければ fail）。
 *
 *   AC-23 実機 E2E: 閉鎖中は新ルート（一覧・詳細）を SSR でも HTTP 404 にし、公開組織ページは 200 のまま大会タブを出さず、
 *         ブラウザから公開大会 API を呼ばない
 */
import { existsSync, readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { expect, test } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'

test.use({ storageState: { cookies: [], origins: [] } })

const SUMMARY_PATH = resolve(__dirname, '../../../../backend/scripts/cmp-261216-1827-seed-summary.json')
if (!existsSync(SUMMARY_PATH)) {
  throw new Error(`seed サマリーが無い: ${SUMMARY_PATH}。node backend/scripts/seed-cmp-261216-1827-public-tournaments.js を先に流すこと`)
}
const seed = JSON.parse(readFileSync(SUMMARY_PATH, 'utf8')) as {
  orgs: { public: { slug: string } }
  tournaments: { league: { id: number } }
}
const PUB = seed.orgs.public.slug

test.beforeAll(async ({ request }) => {
  const res = await request.get('/api/v1/public/feature-flags')
  expect(res.status()).toBe(200)
  const flags = (await res.json()).data as Array<{ flagKey: string, enabled: boolean }>
  const open = flags.some(f => f.flagKey === 'FEATURE_EXTENDED_SCOPE_ENABLED' && f.enabled)
  expect(open, '先行リリースの閉鎖キーが閉の環境で流すこと').toBe(false)
})

test('AC-23 閉鎖中は一覧・詳細を SSR でも HTTP 404 にする', async ({ request }) => {
  for (const path of [`/public/organizations/${PUB}/tournaments`, `/public/organizations/${PUB}/tournaments/${seed.tournaments.league.id}`]) {
    const res = await request.get(path, { maxRedirects: 0 })
    expect(res.status(), path).toBe(404)
  }
})

test('AC-23 閉鎖中の公開組織ページは 200 のまま大会タブを出さず、大会 API を呼ばない', async ({ page }) => {
  const tournamentApiCalls: string[] = []
  page.on('request', (req) => {
    if (/\/api\/v1\/public\/organizations\/[^/]+\/tournaments/.test(req.url())) tournamentApiCalls.push(req.url())
  })
  const res = await page.goto(`/public/organizations/${PUB}`)
  expect(res?.status()).toBe(200)
  await waitForHydration(page)
  await expect(page.getByRole('tab', { name: '投稿' })).toBeVisible({ timeout: 30_000 })
  await expect(page.getByRole('tab', { name: '大会' })).toHaveCount(0)
  expect(tournamentApiCalls).toEqual([])
})
