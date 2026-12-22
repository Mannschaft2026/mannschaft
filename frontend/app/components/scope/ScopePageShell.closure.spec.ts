// @vitest-environment happy-dom
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import ScopePageShell from './ScopePageShell.vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import type { ClosureState } from '~/constants/featureGates'
import type { ScopeTab } from '~/types/scopeShell'

/**
 * 先行リリース A4-2（CMP-261201-2347）: スコープのタブ・メンバー導線は、閉鎖先（閉鎖表に当たる遷移先）を
 * 閉鎖中・閉鎖状態が未取得なら描かない。開なら従来どおり描く。
 */

mockNuxtImport('useRoute', () => () => ({ path: '/teams/alpha/dashboard' }))

const tabs: ScopeTab[] = [
  {
    key: 'dashboard',
    to: '/teams/alpha/dashboard',
    icon: 'pi pi-home',
    labelKey: 'teamShell.tab.dashboard',
  },
  {
    key: 'events',
    to: '/teams/alpha/events',
    icon: 'pi pi-calendar',
    labelKey: 'teamShell.tab.events',
  },
]
const memberTabs: ScopeTab[] = [
  {
    key: 'members',
    to: '/teams/alpha/members',
    icon: 'pi pi-users',
    labelKey: 'teamShell.tab.members',
  },
  {
    key: 'supporters',
    to: '/teams/alpha/supporters',
    icon: 'pi pi-heart',
    labelKey: 'teamShell.tab.supporters',
  },
]

function mountShell(closure: ClosureState) {
  const pinia = createPinia()
  setActivePinia(pinia)
  const store = useFeatureFlagStore()
  store.closureState = closure
  // supporters は機能別キー（FEATURE_GAMIFICATION_ENABLED）にも当たるので ON にしておく。
  store.flags = { FEATURE_GAMIFICATION_ENABLED: true }
  return mount(ScopePageShell, {
    props: {
      tabs,
      activeTab: 'dashboard',
      memberTabs,
      memberTabActive: 'members',
      memberNavigationLabelKey: 'teamShell.tab.members',
    },
    global: {
      plugins: [pinia],
      mocks: { $t: (key: string) => key },
      stubs: {
        Tabs: { template: '<div><slot /></div>' },
        TabList: { template: '<div><slot /></div>' },
        Tab: { template: '<div><slot /></div>' },
        Drawer: { template: '<div><slot /><slot name="header" /></div>' },
        Button: true,
        ScopeLensToggle: true,
        NuxtLink: { props: ['to'], template: '<a :href="to"><slot /></a>' },
      },
    },
  })
}

describe('ScopePageShell 範囲外タブの出し分け', () => {
  it.each<ClosureState>(['closed', 'unknown'])(
    '閉鎖状態 %s では閉鎖先のタブ・メンバー導線を描かない',
    (state) => {
      const wrapper = mountShell(state)
      expect(wrapper.find('a[href="/teams/alpha/events"]').exists()).toBe(false)
      expect(wrapper.find('a[href="/teams/alpha/supporters"]').exists()).toBe(false)
      expect(wrapper.find('a[href="/teams/alpha/dashboard"]').exists()).toBe(true)
      expect(wrapper.find('a[href="/teams/alpha/members"]').exists()).toBe(true)
    },
  )

  it('(AC-2) 閉鎖が開なら閉鎖先のタブも従来どおり描く', () => {
    const wrapper = mountShell('open')
    expect(wrapper.find('a[href="/teams/alpha/events"]').exists()).toBe(true)
    expect(wrapper.find('a[href="/teams/alpha/supporters"]').exists()).toBe(true)
  })
})
