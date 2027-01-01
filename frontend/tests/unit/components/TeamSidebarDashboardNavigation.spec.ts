/**
 * 試練（CMP-261020-1531 PR-A1）AC-1531-14: サイドバーの「ダッシュボード」を押すと /teams/{slug} へ遷移する。
 *
 * いまの main では、ダッシュボードはタブ遷移項目（path=''）で tabNavigate を emit するだけで、受け手
 * （layouts/team.vue・ScopePageShell.vue）が無いため、押しても何も起きない（§2.1 D）。
 * `layout: 'team'` のページ（layouts/team.vue のドロワー）と、永続シェル配下（ScopePageShell のドロワー）の両方で、
 * 押した結果のルートを確かめる（リンクにするか受け手を足すかは実装に任せる）。
 *
 * モックは API 境界（useApi）だけ。ドロワーは中身を常に描画するスタブにする（開閉の動作はこの試験の対象外）。
 */
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { signInForScopeRoute, warmUpScopeRoute } from '../helpers/scopeRoute'

vi.setConfig({ testTimeout: 30000 })

const { apiMock } = vi.hoisted(() => ({ apiMock: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))

const TeamLayout = (await import('~/layouts/team.vue')).default
const ScopePageShell = (await import('~/components/scope/ScopePageShell.vue')).default
const TeamSidebar = (await import('~/components/TeamSidebar.vue')).default
const { useFeatureFlagStore } = await import('~/stores/featureFlags')
const { useTeamStore } = await import('~/stores/useTeamStore')

const START = '/teams/sample/announcements'
const DrawerStub = { name: 'Drawer', template: '<div data-testid="drawer-stub"><slot name="header" /><slot /></div>' }
const NuxtLayoutStub = { name: 'NuxtLayout', template: '<div><slot /></div>' }

beforeAll(warmUpScopeRoute, 30000)

beforeEach(() => {
  localStorage.clear()
  clearNuxtState('scope-feature-display-policies')
  apiMock.mockReset().mockImplementation((url: string) => {
    if (url.endsWith('/me/permissions')) return Promise.resolve({ data: { roleName: 'MEMBER', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false } })
    if (url.endsWith('/modules')) return Promise.resolve({ data: [] })
    if (url === '/api/v1/me/teams') return Promise.resolve({ data: [{ id: 42, slug: 'sample', name: 'S', nickname1: null, iconUrl: null, role: 'MEMBER', template: 'x', memberCount: 1 }] })
    if (url.endsWith('/feature-display-policies')) return Promise.resolve({ data: { features: [] } })
    return Promise.resolve({ data: [] })
  })
  const flags = useFeatureFlagStore()
  flags.closureState = 'open'
  flags.flags = {}
  flags.publicLoaded = true
  useTeamStore().$reset()
  signInForScopeRoute()
})

async function settle() {
  for (let i = 0; i < 6; i++) await flushPromises()
}

type Wrapper = Awaited<ReturnType<typeof mountSuspended>>

/**
 * サイドバー内の「ダッシュボード」で /teams/sample へ遷移することを確かめる。
 * リンク（a[href]）として描くなら遷移先が /teams/sample であること（試験環境の NuxtLink はスタブで、押しても遷移しないため href で見る）、
 * ボタンとして描くなら押した結果のルートが /teams/sample になること。
 */
async function expectDashboardNavigatesToTeamTop(wrapper: Wrapper): Promise<void> {
  const label = useNuxtApp().$i18n.t('teamSidebar.item.dashboard')
  const target = wrapper.findAll('nav a, nav button').find((element: DOMWrapper<Element>) => element.text().trim() === label)
  expect(target, 'サイドバーにダッシュボードの項目が無い').toBeDefined()
  if (target!.element.tagName === 'A') {
    expect(target!.attributes('href')).toBe('/teams/sample')
    return
  }
  await target!.trigger('click')
  await settle()
  await vi.waitFor(() => expect(useRouter().currentRoute.value.path).toBe('/teams/sample'), { timeout: 3000 })
}

describe('AC-1531-14: サイドバーの「ダッシュボード」で /teams/{slug} へ遷移する', () => {
  it("AC-1531-14: layout:'team' のページ（layouts/team.vue のドロワー）から押すと /teams/sample へ遷移する", async () => {
    const wrapper = await mountSuspended(TeamLayout, {
      route: START,
      global: { stubs: { Drawer: DrawerStub, NuxtLayout: NuxtLayoutStub } },
    })
    await settle()
    expect(useRouter().currentRoute.value.path).toBe(START)
    await expectDashboardNavigatesToTeamTop(wrapper)
  })

  it('AC-1531-14: 永続シェル配下（ScopePageShell のドロワー）から押すと /teams/sample へ遷移する', async () => {
    const wrapper = await mountSuspended(ScopePageShell, {
      route: START,
      props: { tabs: [], activeTab: 'announcements', sidebar: TeamSidebar, sidebarProps: { teamId: 'sample' } },
      global: { stubs: { Drawer: DrawerStub } },
    })
    await settle()
    expect(useRouter().currentRoute.value.path).toBe(START)
    await expectDashboardNavigatesToTeamTop(wrapper)
  })
})

describe('AC-1531-14: ダッシュボードの選択表示はスコープのトップだけ', () => {
  it.each([
    { path: '/teams/sample', selected: true },
    { path: '/teams/sample/', selected: true },
    { path: '/teams/sample/announcements', selected: false },
  ])('AC-1531-14: $path では選択表示が $selected', async ({ path, selected }) => {
    const wrapper = await mountSuspended(TeamSidebar, { route: START, props: { teamId: 'sample' } })
    // mountSuspended の route は末尾スラッシュを落とすので、ルーターで移動する。
    await useRouter().replace(path)
    await settle()
    expect(useRouter().currentRoute.value.path).toBe(path)
    const label = useNuxtApp().$i18n.t('teamSidebar.item.dashboard')
    const link = wrapper.findAll('nav a').find((element: DOMWrapper<Element>) => element.text().trim() === label)
    expect(link, 'サイドバーにダッシュボードの項目が無い').toBeDefined()
    expect(link!.classes().includes('text-primary')).toBe(selected)
  })
})
