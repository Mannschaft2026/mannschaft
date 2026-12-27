import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { defineComponent, reactive, ref } from 'vue'
import TeamPanel from './DashboardTeamPanel.vue'
import OrgPanel from './DashboardOrgPanel.vue'
import { useAuthStore } from '~/stores/useAuthStore'

/**
 * CMP-261224-0722: ウィジェット内の操作（解除・ピン・既読）は親パネルのデータにも反映する。
 * 反映しないと、別の項目が閲覧不能になって親が一覧を再計算したときに操作前の状態へ戻る。
 */
const state = vi.hoisted(() => ({ api: vi.fn(), dashboard: vi.fn(), confirmRequire: vi.fn(), store: null as unknown }))
vi.mock('primevue/useconfirm', async importOriginal => ({
  ...(await importOriginal<object>()),
  useConfirm: () => ({ require: state.confirmRequire }),
}))
mockNuxtImport('useApi', () => () => state.api)
mockNuxtImport('useScopeFeatureVisibility', () => () => ({
  ready: ref(true), error: ref(undefined), refresh: vi.fn(), isVisible: () => true,
}))
vi.mock('~/stores/useScopeDashboardStore', () => ({ useScopeDashboardStore: () => state.store }))
vi.mock('~/composables/useDashboardApi', () => ({ useDashboardApi: () => ({ getTeamDashboard: state.dashboard, getOrganizationDashboard: state.dashboard }) }))

const Button = defineComponent({
  props: { icon: { type: String, default: '' } },
  template: '<button type="button" :class="icon"><slot /></button>',
})

function notice(id: number, scopeType: string, day: number, isPinned = false) {
  return {
    id, scope_type: scopeType, scope_id: 2, content_preview_available: false,
    title_cache: `お知らせ${id}`, priority: 'NORMAL', is_pinned: isPinned, is_read: false, expires_at: null,
    created_at: `2026-10-0${day}T12:00:00`, access_state: 'FULL', source_type: 'TIMELINE_POST', source_id: id,
    source_url: '/dashboard', excerpt_cache: null, target_audience: null, mine: true,
  }
}

let wrapper: Awaited<ReturnType<typeof mountSuspended>> | undefined
beforeEach(() => {
  state.api.mockReset()
  state.dashboard.mockReset()
  state.confirmRequire.mockReset()
  state.confirmRequire.mockImplementation((options: { accept: () => void }) => options.accept())
  state.api.mockImplementation((url: string, options?: { method?: string; body?: { pinned: boolean } }) => {
    if (url.endsWith('/pin')) return Promise.resolve({ data: { isPinned: options!.body!.pinned, pinnedAt: null } })
    if (options?.method) return Promise.resolve({ data: {} })
    return Promise.resolve({ data: { roleName: 'ADMIN', permissions: [], scopeAdmin: true } })
  })
  state.store = reactive({
    selectedTeamId: 'a', selectedOrgId: 'a',
    tabPages: { TEAM: { items: [{ slug: 'a', scopeId: '2' }] }, ORGANIZATION: { items: [{ slug: 'a', scopeId: '2' }] } },
    isAdminLensOn: () => false,
  })
  useAuthStore().user = { id: 7, email: 'a@example.com', fullName: '私', profileImageUrl: null }
})
afterEach(() => { wrapper?.unmount(); wrapper = undefined })

async function render(component: typeof TeamPanel, field: string, notices: unknown[]) {
  state.dashboard.mockResolvedValue({ data: { [field]: notices } })
  wrapper = await mountSuspended(component, {
    global: { stubs: {
      Button, ScopeSearchForm: true, ScopeTabBar: true, DashboardScopeLensToggle: true, PageLoading: true,
      DashboardAdminWidgetGrid: true, DashboardSwipeWidgetGrid: true, Menu: true, AdLabelBadge: true,
      AdReportModal: true, PaywallLock: true, Dialog: true, AnnouncementDetailModal: true, NuxtLink: true,
    } },
  })
  await flushPromises()
}
const cards = () => wrapper!.findAll('[data-announcement-item]')
const ids = () => cards().map((card: DOMWrapper<Element>) => Number(card.attributes('data-announcement-id')))
const card = (id: number) => wrapper!.find(`[data-announcement-id="${id}"]`)
async function makeUnavailable(id: number) {
  wrapper!.findComponent({ name: 'WidgetAnnouncements' }).vm.$emit('unavailable', id)
  await flushPromises()
}

describe.each([
  ['TEAM', TeamPanel, 'teamNotices'],
  ['ORGANIZATION', OrgPanel, 'orgNotices'],
] as const)('%s パネルへの操作結果の反映', (scope, component, field) => {
  it('解除した項目は、別の項目が閲覧不能になっても再表示されない', async () => {
    await render(component, field, [notice(1, scope, 3), notice(2, scope, 2), notice(3, scope, 1)])
    await card(1).find('[data-testid="announcement-remove"]').trigger('click')
    await flushPromises()
    await makeUnavailable(3)
    expect(state.confirmRequire).toHaveBeenCalledTimes(1)
    expect(ids()).toEqual([2])
  })

  it('ピン留めと解除は、別の項目が閲覧不能になっても元に戻らない', async () => {
    await render(component, field, [notice(1, scope, 3), notice(2, scope, 2), notice(3, scope, 1), notice(4, scope, 1)])
    await card(2).find('[data-testid="announcement-pin"]').trigger('click')
    await flushPromises()
    await makeUnavailable(4)
    expect(ids()).toEqual([2, 1, 3])
    await card(2).find('[data-testid="announcement-pin"]').trigger('click')
    await flushPromises()
    await makeUnavailable(3)
    expect(ids()).toEqual([1, 2])
  })

  it('既読にした項目は、別の項目が閲覧不能になっても未読に戻らない', async () => {
    await render(component, field, [notice(1, scope, 3), notice(2, scope, 2)])
    const item = wrapper!.findComponent({ name: 'AnnouncementItem' })
    item.vm.$emit('click', item.props('item'), item.element)
    await flushPromises()
    await makeUnavailable(2)
    expect(wrapper!.findComponent({ name: 'AnnouncementItem' }).props('item').isRead).toBe(true)
  })
})
