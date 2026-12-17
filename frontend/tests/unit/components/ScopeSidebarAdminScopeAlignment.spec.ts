/**
 * CMP-260902-1016 AC-7（Codex 検分指摘の横展開）: サイドバー（TeamSidebar / OrganizationSidebar → BaseSidebar）の
 * /admin/* リンクも、現在スコープ（useScopeStore().current）がサイドバーのスコープと一致していると確認できた間だけ出し、
 * 数値 ID が確定・変化したら（どの経路の所属一覧取得でも）current をサイドバーのスコープへ揃える。
 *
 * サイドバーはスコープのレイアウト内にあり、current の同期はルート同期（plugins/scope.client.ts）に任せていた。
 * ルート同期は遷移時に所属一覧を 1 度取りに行くだけなので、その取得が失敗した後に別経路の取得が成功すると
 * サイドバーは数値 ID を得て /admin/* リンクを出す一方、current は直前の別団体のまま残っていた（別団体の設定を操作する）。
 *
 * モックは API 境界（useApi）だけ。権限・ストア・ルーター・ルート同期は本物を通す。
 */
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { scopeRouteMountOptions, scopeRoutePath, signInForScopeRoute, warmUpScopeRoute } from '../helpers/scopeRoute'

const { apiMock } = vi.hoisted(() => ({ apiMock: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))

const TeamSidebar = (await import('~/components/TeamSidebar.vue')).default
const OrganizationSidebar = (await import('~/components/OrganizationSidebar.vue')).default
const { useFeatureFlagStore } = await import('~/stores/featureFlags')
const { useScopeStore } = await import('~/stores/useScopeStore')
const { useTeamStore } = await import('~/stores/useTeamStore')
const { useOrganizationStore } = await import('~/stores/useOrganizationStore')

type Scope = 'team' | 'organization'
let myScopesFail: boolean

const NUMERIC_ID: Record<Scope, number> = { team: 42, organization: 7 }

beforeAll(warmUpScopeRoute, 30000)

beforeEach(() => {
  localStorage.clear()
  clearNuxtState('scope-feature-display-policies')
  myScopesFail = false
  apiMock.mockReset().mockImplementation((url: string) => {
    if (url.endsWith('/me/permissions')) return Promise.resolve({ data: { permissions: [], roleName: 'ADMIN', scopeAdmin: true } })
    if (url.endsWith('/modules')) return Promise.resolve({ data: ['bulletin', 'payment', 'repair_longterm_plan'].map(moduleSlug => ({ moduleSlug, isEnabled: true })) })
    if (url === '/api/v1/me/teams' || url === '/api/v1/me/organizations') {
      if (myScopesFail) return Promise.reject(new Error('offline'))
      const id = url.endsWith('/teams') ? NUMERIC_ID.team : NUMERIC_ID.organization
      return Promise.resolve({ data: [{ id, slug: 'sample', name: 'S', nickname1: null, iconUrl: null, role: 'ADMIN', template: 'x', orgType: 'x', memberCount: 1 }] })
    }
    if (url.endsWith('/feature-display-policies')) return Promise.resolve({ data: { features: [] } })
    return Promise.resolve({ data: [] })
  })
  const flags = useFeatureFlagStore()
  flags.closureState = 'open'
  flags.flags = { FEATURE_SHIFT_ENABLED: true }
  flags.publicLoaded = true
  useTeamStore().$reset()
  useOrganizationStore().$reset()
  signInForScopeRoute()
  // 直前に別団体（id=99）を見ていた状態から入る
  useScopeStore().setTeamScope(99, 'previous')
})

async function settle() {
  for (let i = 0; i < 4; i++) await flushPromises()
}

async function mountSidebar(scope: Scope) {
  const options = scopeRouteMountOptions(scope, 'sample')
  const wrapper = scope === 'team'
    ? await mountSuspended(TeamSidebar, { ...options, props: { teamId: 'sample' } })
    : await mountSuspended(OrganizationSidebar, { ...options, props: { orgId: 'sample' } })
  await settle()
  return wrapper
}

async function refetchMyScopes(scope: Scope) {
  if (scope === 'team') await useTeamStore().fetchMyTeamsShared()
  else await useOrganizationStore().fetchMyOrganizationsWithResult()
}

describe.each(['team', 'organization'] as const)('AC-7 サイドバー（%s）: current とサイドバーのスコープを食い違わせない（Codex 検分指摘の横展開）', (scope) => {
  it('AC-7 Codex指摘2（所属一覧の再取得）: ルート同期の所属一覧取得が失敗した後、別経路の再取得で数値 ID が確定したら current を揃えてから /admin/* を出す', async () => {
    myScopesFail = true
    const wrapper = await mountSidebar(scope)
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '99' })
    myScopesFail = false
    await refetchMyScopes(scope)
    await settle()
    expect(useScopeStore().current).toMatchObject({ type: scope, id: String(NUMERIC_ID[scope]) })
    expect(wrapper.findAll('a[href^="/admin/"]').length).toBeGreaterThan(0)
  })

  it('AC-7 Codex指摘2（一致の確認）: current がサイドバーのスコープ（種別＋数値 ID）と一致しない間は /admin/* を出さない', async () => {
    const wrapper = await mountSidebar(scope)
    expect(wrapper.findAll('a[href^="/admin/"]').length).toBeGreaterThan(0)
    useScopeStore().setTeamScope(99, 'previous')
    await settle()
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
  })

  it('AC-7 Codex指摘1（破棄後・ルート照合）: 破棄されたサイドバーは、後から届いた所属一覧で current を書き換えない', async () => {
    myScopesFail = true
    const wrapper = await mountSidebar(scope)
    await useRouter().push(scopeRoutePath(scope, 'other'))
    wrapper.unmount()
    useScopeStore().setTeamScope(43, 'other')
    myScopesFail = false
    await refetchMyScopes(scope)
    await settle()
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '43' })
  })
})

describe.each(['team', 'organization'] as const)('AC-10 Codex6 P2-b サイドバー（%s）: 所属一覧の取得失敗は再試行できるエラーとして表示する', (scope) => {
  const ERROR = '[data-testid="scope-sidebar-admin-menu-error"]'
  const RETRY = '[data-testid="scope-sidebar-admin-menu-error-retry"]'

  it('AC-10 Codex6 P2-b: 所属一覧の取得だけが失敗したら、再試行ボタン付きのエラーを出し、再試行の成功で /admin/* 項目を出す', async () => {
    myScopesFail = true
    const wrapper = await mountSidebar(scope)
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
    // 権限・モジュールの取得は成功しているので、サイドバーの他の項目は出ている
    expect(wrapper.find('nav').exists()).toBe(true)
    expect(wrapper.find(ERROR).exists()).toBe(true)
    expect(wrapper.find(RETRY).exists()).toBe(true)

    myScopesFail = false
    await wrapper.find(RETRY).trigger('click')
    await settle()
    expect(wrapper.find(ERROR).exists()).toBe(false)
    expect(useScopeStore().current).toMatchObject({ type: scope, id: String(NUMERIC_ID[scope]) })
    expect(wrapper.findAll('a[href^="/admin/"]').length).toBeGreaterThan(0)
  })

  it('AC-10 Codex6 P2-b: 再試行も失敗したらエラー表示を保ち、もう一度再試行できる', async () => {
    myScopesFail = true
    const wrapper = await mountSidebar(scope)
    const before = apiMock.mock.calls.filter(([url]) => String(url).startsWith('/api/v1/me/')).length
    await wrapper.find(RETRY).trigger('click')
    await settle()
    expect(apiMock.mock.calls.filter(([url]) => String(url).startsWith('/api/v1/me/')).length).toBeGreaterThan(before)
    expect(wrapper.find(ERROR).exists()).toBe(true)
    expect(wrapper.find(RETRY).exists()).toBe(true)
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
  })

  it('AC-10 Codex6 P2-b: 取得が成功していればエラーは出さない', async () => {
    const wrapper = await mountSidebar(scope)
    expect(wrapper.find(ERROR).exists()).toBe(false)
    expect(wrapper.findAll('a[href^="/admin/"]').length).toBeGreaterThan(0)
  })
})

describe.each(['team', 'organization'] as const)('AC-10 Codex7 P2-a サイドバー（%s）: 所属一覧の最新の取得成否に同期する', (scope) => {
  const ERROR = '[data-testid="scope-sidebar-admin-menu-error"]'
  const RETRY = '[data-testid="scope-sidebar-admin-menu-error-retry"]'

  // ScopeNavDropdown.onPopoverShow と同じ、結果を返さない経路での再取得
  async function refetchLikeDropdown() {
    if (scope === 'team') await useTeamStore().fetchMyTeams()
    else await useOrganizationStore().fetchMyOrganizations()
  }

  it('AC-10 Codex7 P2-a: 表示成功後に別経路の再取得が失敗したら、/admin/* を消すだけでなく再試行可能なエラーを出し、再試行で戻す', async () => {
    const wrapper = await mountSidebar(scope)
    expect(wrapper.findAll('a[href^="/admin/"]').length).toBeGreaterThan(0)
    expect(wrapper.find(ERROR).exists()).toBe(false)

    myScopesFail = true
    await refetchLikeDropdown()
    await settle()
    expect(wrapper.findAll('a[href^="/admin/"]')).toHaveLength(0)
    expect(wrapper.find(ERROR).exists()).toBe(true)
    expect(wrapper.find(RETRY).exists()).toBe(true)

    myScopesFail = false
    await wrapper.find(RETRY).trigger('click')
    await settle()
    expect(wrapper.find(ERROR).exists()).toBe(false)
    expect(wrapper.findAll('a[href^="/admin/"]').length).toBeGreaterThan(0)
  })

  it('AC-10 Codex7 P2-a: 自身の取得が失敗した後、別経路の再取得で復旧したら以前のエラーを残さない', async () => {
    myScopesFail = true
    const wrapper = await mountSidebar(scope)
    expect(wrapper.find(ERROR).exists()).toBe(true)
    myScopesFail = false
    await refetchLikeDropdown()
    await settle()
    expect(wrapper.find(ERROR).exists()).toBe(false)
    expect(wrapper.findAll('a[href^="/admin/"]').length).toBeGreaterThan(0)
  })
})
