/**
 * CMP-260910-1056 実機E2E: 管理ルートへの「フルロードの URL 直打ち（page.goto）」でも、
 * SPA 内遷移と同じく滞在防止（ダッシュボードへの差し戻し）が効くこと。
 *
 * 対象: `pages/organizations/[slug].vue`・`pages/teams/[slug].vue` の滞在防止
 *       （`composables/useAdminSegmentGuard.ts`。シェルと権限の読み込み完了＝ready で一度判定し、以後は変化で再判定）。
 *
 * シナリオ（組織・チームの両方で同じ型を踏む。管理ルートの代表は参加申請 `join-requests`）:
 *   GA-1 [ADMIN・レンズ ON] page.goto で管理ルートへ → 留まり、管理 API（審査一覧）が発火する
 *        （ready 前に追い返さないことの確認。修正で正当な管理者を巻き込んでいないか）
 *   GA-2 [ADMIN・レンズ OFF] 管理ルートでレンズを OFF → ダッシュボードへ差し戻される。
 *        続けて page.goto で入り直すと、レンズは画面状態で永続化されない（フルロードで既定の ON に戻る）ため留まる。
 *        ＝「レンズ OFF のままフルロードで入る」状態は現仕様では作れない。レンズ OFF の判定自体は
 *        単体試練（tests/unit/composables/useAdminSegmentGuard.spec.ts の ASG-06）で ready 時点の差し戻しを固定している。
 *   GA-3 [権限なし（非所属）] page.goto で管理ルートへ → ダッシュボードへ差し戻され、管理 API が発火しない
 *
 * 読み取り中心。前提データ（使い捨て PUBLIC 組織・チーム）だけ API で作成し、afterAll で削除する。
 * ログインは API（loginViaApi）、対象操作（URL 直打ち・レンズ切替）はブラウザで行う。
 *
 * 実行（BE 8081 / FE 3001 が起動済みの状態で）:
 *   BASE_URL=http://localhost:3001 API_BASE_URL=http://localhost:8081 \
 *     npx playwright test tests/e2e/real/cmp-260910-1056-admin-segment-fullload.real.spec.ts \
 *     --config playwright-real.config.ts --project chromium-real
 */

import {
  expect,
  test,
  request as pwRequest,
  type APIRequestContext,
  type Page,
} from '@playwright/test'
import { loginViaApi } from '../fixtures/auth'
import { waitForHydration } from '../helpers/wait'

test.use({ storageState: { cookies: [], origins: [] } })

const API = process.env.API_BASE_URL ?? process.env.BE_ORIGIN ?? 'http://localhost:8080'
const BE_API = `${API}/api/v1`
const PASSWORD = 'TestPass2026!'
/** 使い捨て組織・チームの作成者（＝ADMIN）。SYSTEM_ADMIN の e2e-admin は ADMIN 専用 API が 403 になるため使わない。 */
const ADMIN = { email: 'e2e-user@test.mannschaft.local', password: PASSWORD }
/** 非所属の第三者（管理権限なし）。 */
const OUTSIDER = { email: 'e2e-dummy-2@test.mannschaft.local', password: PASSWORD }

type ScopeKind = 'organization' | 'team'

let api: APIRequestContext
let adminToken: string
const slugs: Record<ScopeKind, string> = { organization: '', team: '' }

const scopeBase = (kind: ScopeKind) =>
  kind === 'organization' ? `/organizations/${slugs.organization}` : `/teams/${slugs.team}`

function authHeaders(token: string): Record<string, string> {
  return { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
}

async function login(page: Page, account: { email: string, password: string }): Promise<void> {
  for (let attempt = 0; attempt < 6; attempt++) {
    try {
      await loginViaApi(page, account, { apiBaseUrl: API })
      return
    }
    catch (e) {
      // ログインは email+IP で 1 分 10 回の制限があるため、429 のみ待って再試行する
      if (!String(e).includes('429')) throw e
      await page.waitForTimeout(20_000)
    }
  }
  throw new Error(`ログインが 429 のまま完了しません: ${account.email}`)
}

/** 審査一覧 API（GET /{teams|organizations}/{id}/join-requests。本人用の /me は除く）の発火を記録する。 */
function trackReviewerListCalls(page: Page): string[] {
  const calls: string[] = []
  page.on('request', (req) => {
    if (req.method() !== 'GET') return
    const path = new URL(req.url()).pathname
    if (/\/api\/v1\/(teams|organizations)\/[^/]+\/join-requests$/.test(path)) calls.push(req.url())
  })
  return calls
}

/** フルロードの URL 直打ち（アドレスバーへの入力と同じ経路）。 */
async function fullLoad(page: Page, path: string): Promise<void> {
  await page.goto(path, { waitUntil: 'commit' })
  await waitForHydration(page)
}

test.beforeAll(async () => {
  api = await pwRequest.newContext()
  const loginRes = await api.post(`${BE_API}/auth/login`, { data: ADMIN })
  expect(loginRes.status(), 'ADMIN の API ログインは 200').toBe(200)
  adminToken = ((await loginRes.json()) as { data: { accessToken: string } }).data.accessToken

  const stamp = Date.now().toString().slice(-9)
  const orgRes = await api.post(`${BE_API}/organizations`, {
    headers: authHeaders(adminToken),
    data: { name: `GA-E2E-Org-${stamp}`, orgType: 'COMMUNITY', visibility: 'PUBLIC', confirmDuplicate: true },
  })
  expect(orgRes.status(), '使い捨て組織の作成は 201').toBe(201)
  slugs.organization = ((await orgRes.json()) as { data: { slug: string } }).data.slug

  const teamRes = await api.post(`${BE_API}/teams`, {
    headers: authHeaders(adminToken),
    data: { name: `GA-E2E-Team-${stamp}`, template: 'SPORTS', visibility: 'PUBLIC' },
  })
  expect(teamRes.status(), '使い捨てチームの作成は 201').toBe(201)
  slugs.team = ((await teamRes.json()) as { data: { slug: string } }).data.slug
  console.log(`[cmp-260910-1056] 検証用: org=${slugs.organization} team=${slugs.team}`)
})

test.afterAll(async () => {
  try {
    // 本 spec が作成した使い捨て組織・チームだけを削除する（論理削除）
    if (slugs.team) {
      const res = await api.delete(`${BE_API}/teams/${slugs.team}`, { headers: authHeaders(adminToken) })
      expect([200, 204], `検証用チームの削除（実際: ${res.status()}）`).toContain(res.status())
    }
    if (slugs.organization) {
      const res = await api.delete(`${BE_API}/organizations/${slugs.organization}`, { headers: authHeaders(adminToken) })
      expect([200, 204], `検証用組織の削除（実際: ${res.status()}）`).toContain(res.status())
    }
  }
  finally {
    await api.dispose()
  }
})

for (const kind of ['organization', 'team'] as const) {
  test.describe(`${kind}: 管理ルートへのフルロード`, () => {
    test(`GA-1 [${kind}/ADMIN・レンズ ON] page.goto で管理ルートに留まり、管理 API が発火する`, async ({ page }) => {
      test.setTimeout(120_000)
      await login(page, ADMIN)
      const listCalls = trackReviewerListCalls(page)
      const target = `${scopeBase(kind)}/join-requests`

      await fullLoad(page, target)
      // 肯定的な終端: 審査一覧 API が発火する（＝権限確定後も管理画面が描かれ続けている）
      await expect.poll(() => listCalls.length, {
        message: '管理者には審査一覧 API が発火する',
        timeout: 30_000,
      }).toBeGreaterThan(0)
      // ready 後の判定で追い返されないことを、整定後の URL で確認する
      await page.waitForTimeout(1_500)
      expect(new URL(page.url()).pathname, '管理者・レンズ ON は管理ルートに留まる').toBe(target)
      await expect(page.getByTestId('scope-lens-member'), 'レンズ切替が出ている（管理者として確定）').toBeVisible()
    })

    test(`GA-2 [${kind}/ADMIN・レンズ OFF] レンズ OFF で差し戻され、フルロードで入り直すとレンズは ON に戻り留まる`, async ({ page }) => {
      test.setTimeout(120_000)
      await login(page, ADMIN)
      const listCalls = trackReviewerListCalls(page)
      const target = `${scopeBase(kind)}/join-requests`

      await fullLoad(page, target)
      await expect.poll(() => listCalls.length, { timeout: 30_000 }).toBeGreaterThan(0)

      await page.getByTestId('scope-lens-member').click()
      await page.waitForURL((url) => url.pathname === scopeBase(kind), { timeout: 20_000 })
      expect(new URL(page.url()).pathname, 'レンズ OFF でダッシュボードへ差し戻される').toBe(scopeBase(kind))

      // レンズは画面状態（永続化されない）。フルロードで既定の ON に戻り、管理者は留まる。
      listCalls.length = 0
      await fullLoad(page, target)
      await expect.poll(() => listCalls.length, { timeout: 30_000 }).toBeGreaterThan(0)
      await page.waitForTimeout(1_500)
      expect(new URL(page.url()).pathname, 'フルロード後はレンズ ON のため留まる').toBe(target)
    })

    test(`GA-3 [${kind}/権限なし・非所属] page.goto で管理ルートからダッシュボードへ差し戻され、管理 API が発火しない`, async ({ page }) => {
      test.setTimeout(120_000)
      await login(page, OUTSIDER)
      const listCalls = trackReviewerListCalls(page)

      for (const segment of ['join-requests', 'invites', 'modules']) {
        listCalls.length = 0
        await fullLoad(page, `${scopeBase(kind)}/${segment}`)
        // 肯定的な終端: ダッシュボードへの差し戻し（従来は URL が管理ルートのまま残った）
        await page.waitForURL((url) => url.pathname === scopeBase(kind), { timeout: 30_000 })
        // 差し戻し後に後追いで飛ぶリクエストを拾うための整定
        await page.waitForTimeout(1_500)
        expect(new URL(page.url()).pathname, `${segment} はダッシュボードへ差し戻される`).toBe(scopeBase(kind))
        expect(listCalls, `審査一覧 API が呼ばれない（実際: ${listCalls.join(', ')}）`).toHaveLength(0)
        await expect(page.getByTestId('scope-lens-member'), '非管理者にはレンズ切替が出ない').toHaveCount(0)
      }
    })
  })
}
