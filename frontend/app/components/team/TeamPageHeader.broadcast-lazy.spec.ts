import { mountSuspended } from '@nuxt/test-utils/runtime'
import { nextTick } from 'vue'
import { describe, expect, it, vi } from 'vitest'
import type { TeamResponse } from '~/types/team'
import TeamPageHeader from './TeamPageHeader.vue'

vi.mock('~/components/announcement/BroadcastWizard.vue', async () => {
  const { defineComponent, h } = await import('vue')
  return { default: defineComponent({
    name: 'BroadcastWizardStub', props: ['visible', 'scopeType', 'scopeId', 'isAdmin', 'canPostBlog'],
    emits: ['update:visible'], setup: () => () => h('div'),
  }) }
})
const wizard = { name: 'BroadcastWizardStub' }
const MenuStub = { props: ['model'], template: '<div />' }
const props = {
  team: { id: 1, slug: 'team-a', timestamps: { archivedAt: null } } as unknown as TeamResponse,
  displayName: 'チーム', roleName: 'ADMIN', isAdmin: true, isAdminOrDeputy: true,
  canPostBlog: true, followStatus: 'NONE' as const, followLoading: false,
  followPermissionSyncError: false, joinRequestStatus: 'NONE' as const,
  joinRequestLoading: false, templateLabel: {},
}
const stubs = {
  ProfileHeader: { template: '<div><slot /></div>' }, FavoriteToggleButton: true,
  RoleBadge: true, Tag: true, Menu: MenuStub,
  Button: { props: ['label', 'icon'], template: '<button :data-icon="icon">{{ label }}</button>' },
}

describe('チーム告知ウィザードの遅延表示', () => {
  it.each(['pc', 'mobile'])('%s の初回操作で生成し、閉じた後も同じインスタンスを再表示する', async (entry) => {
    const w = await mountSuspended(TeamPageHeader, { props, global: { stubs } })
    expect(w.findComponent(wizard).exists()).toBe(false)
    if (entry === 'pc') await w.get('[data-icon="pi pi-megaphone"]').trigger('click')
    else {
      const items = w.findComponent(MenuStub).props('model') as { icon: string, command: () => void }[]
      items.find(item => item.icon === 'pi pi-megaphone')!.command()
    }
    await vi.waitFor(() => expect(w.findComponent(wizard).exists()).toBe(true))
    const instance = w.getComponent(wizard)
    expect(instance.props()).toMatchObject({ visible: true, scopeType: 'TEAM', scopeId: '1', isAdmin: true, canPostBlog: true })
    instance.vm.$emit('update:visible', false)
    await nextTick()
    expect(w.getComponent(wizard).vm).toBe(instance.vm)
    expect(w.getComponent(wizard).props('visible')).toBe(false)
    if (entry === 'pc') await w.get('[data-icon="pi pi-megaphone"]').trigger('click')
    else (w.findComponent(MenuStub).props('model') as { icon: string, command: () => void }[]).find(item => item.icon === 'pi pi-megaphone')!.command()
    await nextTick()
    expect(w.getComponent(wizard).vm).toBe(instance.vm)
    expect(w.getComponent(wizard).props('visible')).toBe(true)
    w.unmount()
  })
})
