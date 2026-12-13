import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import DashboardPage from '~/pages/admin/dashboard.vue'
import FeedbacksPage from '~/pages/admin/feedbacks.vue'
import PermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import PromotionsPage from '~/pages/admin/promotions.vue'
import MemberPermissionsPage from '~/pages/admin/member-permissions.vue'

/**
 * CMP-261121-2127: 入口ガードは「判定が通るまで admin API を呼ばせない」。
 * 入口ガードが描画後（onMounted）に弾くだけだと、ページの onMounted(load) が判定と並走し、
 * 権限なしでも admin API に届いてしまう（さらにエラートーストが二重に出る）。
 * 実際のガード（モックしない）で、権限なし／他テナントでは API が 1 回も呼ばれないことを固定する。
 *
 * テストケース一覧（各ページ共通: 権限あり／権限なし／他テナント）:
 *  AGB-<page>-001: 権限あり（チーム ADMIN）→ API が呼ばれる・戻されない
 *  AGB-<page>-002: 権限なし（チーム MEMBER）→ API を呼ばずダッシュボードへ戻す
 *  AGB-<page>-003: 他テナント（所属していないチーム ID のスコープ）→ API を呼ばず戻す
 *  AGB-MP-004: member-permissions は DEPUTY_ADMIN でも戻される（最低ロール ADMIN）
 *  AGB-PR-004: promotions は他テナントの scopeId を URL 直打ちしても API を呼ばず戻す
 *  AGB-PR-005: promotions は不正な scopeType クエリを捨てて既定（選択中のスコープ）へ戻す（L2）
 *  AGB-PR-006: promotions は初期スコープ決定: クエリ scopeType+scopeId を優先 / 無ければ選択中のスコープ
 */

const navigateToMock = vi.hoisted(() => vi.fn())
mockNuxtImport('navigateTo', () => navigateToMock)

const getDashboard = vi.fn()
const listModules = vi.fn()
const getFeedbacks = vi.fn()
const getPromotions = vi.fn()
const apiMock = vi.fn()

vi.mock('~/composables/useAdminDashboardApi', () => ({
  useAdminDashboardApi: () => ({ getDashboard, listModules, toggleModule: vi.fn() }),
}))
vi.mock('~/composables/useAdminReportApi', () => ({
  useAdminReportApi: () => ({
    getFeedbacks,
    respondToFeedback: vi.fn(),
    updateFeedbackStatus: vi.fn(),
  }),
}))
vi.mock('~/composables/usePromotionApi', () => ({
  usePromotionApi: () => ({
    getPromotions,
    createPromotion: vi.fn(),
    publishPromotion: vi.fn(),
    cancelPromotion: vi.fn(),
    deletePromotion: vi.fn(),
  }),
}))
mockNuxtImport('useApi', () => () => apiMock)

async function settle() {
  await new Promise((resolve) => setTimeout(resolve, 0))
  await new Promise((resolve) => setTimeout(resolve, 0))
  await new Promise((resolve) => setTimeout(resolve, 0))
}

function setTeams(teams: Array<{ id: number; role: string }>) {
  const store = useTeamStore()
  store.myTeams = teams as never
  vi.spyOn(store, 'fetchMyTeams').mockResolvedValue(undefined as never)
  // 入口ガードは所属一覧に対象が無いと取り直す（取得の成否を区別する共有取得を使う）。取り直しても一覧は変わらない。
  vi.spyOn(store, 'fetchMyTeamsShared').mockResolvedValue({ ok: true })
}

beforeEach(() => {
  // 範囲外ルートは feature-gate が閉鎖する。本スペックは閉鎖ではなく対象の振る舞いを検証するので、
  // route 指定の遷移で閉鎖表示（404）に落ちないよう閉鎖状態を「開」に固定する（閉鎖自体は feature-gate.closure.spec.ts が検証）。
  useFeatureFlagStore().closureState = 'open'
  navigateToMock.mockReset()
  getDashboard.mockReset().mockResolvedValue({})
  listModules.mockReset().mockResolvedValue([])
  getFeedbacks.mockReset().mockResolvedValue({ data: [] })
  getPromotions.mockReset().mockResolvedValue({ data: [] })
  apiMock.mockReset().mockImplementation(async (url: string) =>
    url === '/api/v1/admin/member-permissions' ? { data: { permissions: [] } } : { data: [] },
  )
  useScopeStore().setTeamScope(7, 'チーム')
  setTeams([{ id: 7, role: 'ADMIN' }])
})

const pages = [
  { name: 'DASH', page: DashboardPage, calls: () => getDashboard.mock.calls.length },
  { name: 'FB', page: FeedbacksPage, calls: () => getFeedbacks.mock.calls.length },
  { name: 'PG', page: PermissionGroupsPage, calls: () => apiMock.mock.calls.length },
  { name: 'MP', page: MemberPermissionsPage, calls: () => apiMock.mock.calls.length },
  { name: 'PR', page: PromotionsPage, calls: () => getPromotions.mock.calls.length },
]

describe.each(pages)('pages/admin $name — 入口ガードが API より先', ({ name, page, calls }) => {
  it(`AGB-${name}-001: 権限あり（チーム ADMIN）なら API が呼ばれ、戻されない`, async () => {
    await mountSuspended(page)
    await settle()
    expect(calls()).toBeGreaterThan(0)
    expect(navigateToMock).not.toHaveBeenCalledWith('/dashboard')
  })

  it(`AGB-${name}-002: 権限なし（チーム MEMBER）なら API を呼ばずダッシュボードへ戻す`, async () => {
    setTeams([{ id: 7, role: 'MEMBER' }])
    await mountSuspended(page)
    await settle()
    expect(calls()).toBe(0)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })

  it(`AGB-${name}-003: 他テナント（所属していないチームのスコープ）なら API を呼ばず戻す`, async () => {
    setTeams([{ id: 99, role: 'ADMIN' }])
    await mountSuspended(page)
    await settle()
    expect(calls()).toBe(0)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })
})

describe('pages/admin member-permissions — 最低ロール ADMIN', () => {
  it('AGB-MP-004: DEPUTY_ADMIN は戻され、API を呼ばない', async () => {
    setTeams([{ id: 7, role: 'DEPUTY_ADMIN' }])
    await mountSuspended(MemberPermissionsPage)
    await settle()
    expect(apiMock).not.toHaveBeenCalled()
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })
})

describe('pages/admin promotions — 初期スコープと URL 直打ち', () => {
  it('AGB-PR-004: 他テナントの scopeId を URL 直打ちしても API を呼ばず戻す', async () => {
    await mountSuspended(PromotionsPage, { route: '/admin/promotions?scopeType=team&scopeId=555' })
    await settle()
    expect(getPromotions).not.toHaveBeenCalled()
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })

  it('AGB-PR-005: 不正な scopeType クエリは捨て、選択中のスコープ（team 7）で読み込む', async () => {
    await mountSuspended(PromotionsPage, {
      route: '/admin/promotions?scopeType=__proto__&scopeId=7',
    })
    await settle()
    // scopeType は既定（選択中のチーム）へ戻り、所属チーム 7 の ADMIN として通る。
    expect(getPromotions).toHaveBeenCalledWith('team', '7')
    expect(navigateToMock).not.toHaveBeenCalledWith('/dashboard')
  })

  it('AGB-PR-006: クエリが無ければ選択中のスコープ（組織 9）を初期スコープにする', async () => {
    useScopeStore().setOrganizationScope(9, '組織')
    const orgStore = useOrganizationStore()
    orgStore.myOrganizations = [{ id: 9, role: 'ADMIN' }] as never
    vi.spyOn(orgStore, 'fetchMyOrganizations').mockResolvedValue(undefined as never)
    vi.spyOn(orgStore, 'fetchMyOrganizationsWithResult').mockResolvedValue({ ok: true })
    await mountSuspended(PromotionsPage, { route: '/admin/promotions' })
    await settle()
    expect(getPromotions).toHaveBeenCalledWith('organization', '9')
    expect(navigateToMock).not.toHaveBeenCalledWith('/dashboard')
  })

  it('AGB-PR-007: クエリの scopeType=organization と scopeId を優先する', async () => {
    const orgStore = useOrganizationStore()
    orgStore.myOrganizations = [{ id: 4, role: 'DEPUTY_ADMIN' }] as never
    vi.spyOn(orgStore, 'fetchMyOrganizations').mockResolvedValue(undefined as never)
    vi.spyOn(orgStore, 'fetchMyOrganizationsWithResult').mockResolvedValue({ ok: true })
    await mountSuspended(PromotionsPage, {
      route: '/admin/promotions?scopeType=organization&scopeId=4',
    })
    await settle()
    expect(getPromotions).toHaveBeenCalledWith('organization', '4')
  })
})
