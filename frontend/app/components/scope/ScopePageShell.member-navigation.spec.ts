// @vitest-environment happy-dom
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import ScopePageShell from './ScopePageShell.vue'
import type { ScopeTab } from '~/types/scopeShell'

mockNuxtImport('useRoute', () => () => ({ path: '/teams/alpha/member-profiles' }))

function mountShell(memberTabs: ScopeTab[] = [
  { key: 'members', to: '/teams/alpha/members', icon: 'pi pi-users', labelKey: 'teamShell.tab.members' },
  { key: 'member-profiles', to: '/teams/alpha/member-profiles', icon: 'pi pi-id-card', labelKey: 'teamSidebar.item.member_profiles' },
]) {
  return mount(ScopePageShell, {
    props: {
      tabs: [],
      activeTab: 'members',
      memberTabs,
      memberTabActive: 'member-profiles',
      memberNavigationLabelKey: 'teamShell.tab.members',
    },
    global: {
      // タブの出し分け（先行リリース A4-2）が閉鎖状態のストアを読むため pinia を渡す。
      plugins: [createPinia()],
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

describe('ScopePageShell メンバー導線の共通サブナビ', () => {
  it('一覧と紹介を既存ルートへ結び、紹介画面を active にする', () => {
    const wrapper = mountShell()

    expect(wrapper.get('[data-testid="scope-member-subnav-members"]').attributes('href')).toBe('/teams/alpha/members')
    expect(wrapper.get('[data-testid="scope-member-subnav-member-profiles"]').attributes('href')).toBe('/teams/alpha/member-profiles')
    expect(wrapper.get('[data-testid="scope-member-subnav"]').attributes('aria-label')).toBe('teamShell.tab.members')
    expect(wrapper.get('[data-testid="scope-member-subnav-member-profiles"]').attributes('aria-current')).toBe('page')
    expect(wrapper.get('[data-testid="scope-member-subnav-members"]').attributes('aria-current')).toBeUndefined()
  })

  it('許可された片方だけでも到達可能にする', () => {
    const wrapper = mountShell([
      { key: 'members', to: '/teams/alpha/members', icon: 'pi pi-users', labelKey: 'teamShell.tab.members', visible: false },
      { key: 'member-profiles', to: '/teams/alpha/member-profiles', icon: 'pi pi-id-card', labelKey: 'teamSidebar.item.member_profiles' },
    ])

    expect(wrapper.find('[data-testid="scope-member-subnav-members"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="scope-member-subnav-member-profiles"]').attributes('href')).toBe('/teams/alpha/member-profiles')
  })

  it('閲覧可能な導線が無いときはサブナビを描画しない', () => {
    const wrapper = mountShell([
      { key: 'members', to: '/teams/alpha/members', icon: 'pi pi-users', labelKey: 'teamShell.tab.members', visible: false },
      { key: 'member-profiles', to: '/teams/alpha/member-profiles', icon: 'pi pi-id-card', labelKey: 'teamSidebar.item.member_profiles', visible: false },
    ])

    expect(wrapper.find('[data-testid="scope-member-subnav"]').exists()).toBe(false)
  })
})
