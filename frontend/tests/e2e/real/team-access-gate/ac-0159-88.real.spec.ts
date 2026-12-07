import { expect, test, type Page } from '@playwright/test'
import { loginViaApi } from '../../fixtures/auth'
import { waitForHydration } from '../../helpers/wait'
import { TEAM_ACCESS_LEDGER } from '../../../unit/pages/teamAccessLedger'

/**
 * CMP-261124-0159 PR-F2d / AC-0159-88: チーム配下の全画面（FE 画面台帳 teamAccessLedger.ts の系統 1・2 全行）を、
 * 権限のない閲覧者が URL 直打ちすると、共通部品 ScopeNotFound の「見つかりません」が出ることを表駆動で踏む（実BE・実FE）。
 *
 * 台帳に行が増えれば対象が自動で増える（台帳は pages の glob と突き合わせる番人 teamAccessLedger.spec.ts が守る）。
 *
 * - 不在 slug（常時実行）: 403 と不在 slug は表示が同じ（理由を出さない）。実在しない slug を全画面で開く。
 * - 非公開チーム（AC88_PRIVATE_TEAM_SLUG を指定したときだけ実行）: 閲覧者（既定は他テナントの部外者）が
 *   MEMBERS_AND_ABOVE の非公開チームを開く。サポーター・GUEST・他チームの ADMIN は、閲覧者の資格情報を
 *   AC88_VIEWER_EMAIL / AC88_VIEWER_PASSWORD で差し替えて同じ表を流す（フィクスチャは実機側で用意する）。
 *
 * 各画面で確かめること: 「見つかりません」が出る・空表示やクラッシュ（pageerror）・無限スピナーにならない。
 * 非公開チームでは加えて、そのチームの下位 API（/api/v1/teams/{slug}/…）を一切呼ばない。
 */
test.use({ storageState: { cookies: [], origins: [] } })

const API = process.env.API_BASE_URL ?? 'http://localhost:8081'
const viewer = {
  email: process.env.AC88_VIEWER_EMAIL ?? process.env.TEST_OUTSIDER_EMAIL ?? 'e2e-outsider@test.mannschaft.local',
  password: process.env.AC88_VIEWER_PASSWORD ?? 'TestPass2026!',
}
const MISSING_SLUG = 'ac88-no-such-team'
const PRIVATE_SLUG = process.env.AC88_PRIVATE_TEAM_SLUG ?? ''

/** 台帳の相対パス（'jobs/[jobId]/edit.vue' など）を URL に直す。動的セグメントは存在しない ID にする。 */
const pathOf = (file: string) =>
  file.replace(/\.vue$/, '').replace(/(^|\/)index$/, '').replace(/\[[^\]]+\]/g, '999999')

async function openAs(page: Page) {
  await loginViaApi(page, viewer, { apiBaseUrl: API })
}

async function expectNotFound(page: Page, slug: string, file: string) {
  const errors: string[] = []
  const subCalls: string[] = []
  page.on('pageerror', e => errors.push(String(e)))
  page.on('request', (r) => {
    const u = new URL(r.url())
    if (u.pathname.startsWith(`/api/v1/teams/${slug}/`)) subCalls.push(`${r.method()} ${u.pathname}`)
  })
  const tail = pathOf(file)
  await page.goto(`/teams/${slug}${tail ? `/${tail}` : ''}`, { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await expect(page.getByTestId('scope-not-found')).toBeVisible({ timeout: 30_000 })
  await expect(page.locator('.pi-spin, .p-progressspinner')).toHaveCount(0)
  expect(errors, '画面がクラッシュしていない').toEqual([])
  return subCalls
}

test.describe('AC-0159-88 不在 slug を全画面で開くと「見つかりません」', () => {
  test.setTimeout(120_000)
  for (const entry of TEAM_ACCESS_LEDGER) {
    test(`${entry.id} ${entry.file}`, async ({ page }) => {
      await openAs(page)
      await expectNotFound(page, MISSING_SLUG, entry.file)
    })
  }
})

test.describe('AC-0159-88 非公開チームを権限なしの閲覧者が開くと「見つかりません」（本文 API を呼ばない）', () => {
  test.skip(!PRIVATE_SLUG, 'AC88_PRIVATE_TEAM_SLUG（閲覧上限が MEMBERS_AND_ABOVE の非公開チームの slug）が未指定')
  test.setTimeout(120_000)
  for (const entry of TEAM_ACCESS_LEDGER) {
    test(`${entry.id} ${entry.file}`, async ({ page }) => {
      await openAs(page)
      const subCalls = await expectNotFound(page, PRIVATE_SLUG, entry.file)
      expect(subCalls, '本文の下位 API を呼んでいない').toEqual([])
    })
  }
})
