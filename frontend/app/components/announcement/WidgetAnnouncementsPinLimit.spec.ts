// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, ref } from 'vue'
import Widget from './WidgetAnnouncements.vue'
import type { AnnouncementFeedItem, AnnouncementScopeType } from '~/types/announcement'

// ピン留め枠の上限（3件→4件の境界）。useAnnouncementFeed は本物を使い、API だけを差し替える
const state = vi.hoisted(() => ({ api: vi.fn() }))
vi.mock('primevue/useconfirm', () => ({ useConfirm: () => ({ require: vi.fn() }) }))
vi.mock('~/composables/useApi', () => ({ useApi: () => state.api }))
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }))
vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
vi.mock('nuxt/app', () => ({ useNuxtApp: () => ({ $i18n: { t: (key: string) => key }, $toast: { add: vi.fn() } }) }))
vi.mock('~/composables/useErrorReport', () => ({ useErrorReport: () => ({ captureQuiet: vi.fn() }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError: vi.fn() }) }))
vi.mock('~/composables/useAnnouncementPreview', () => ({ useAnnouncementPreview: () => ({
  state: ref('CLOSED'), preview: ref(null), paywall: ref(null), item: ref(null), error: ref(null), trigger: ref(null),
  open: vi.fn(), close: vi.fn(), retry: vi.fn(), markDisplayed: vi.fn(),
}) }))

const Card = defineComponent({ template: '<div><slot name="header"/><slot /></div>' })
const Item = defineComponent({
  props: { item: { type: Object, required: true }, showPinControl: Boolean, canRemove: Boolean },
  emits: ['pin'],
  template: '<div :data-testid="`item-${item.id}`" :data-pinned="String(item.isPinned)" />',
})

/** ダッシュボード応答と同じ5件。id が小さいほど古い */
function items(scopeType: AnnouncementScopeType, pinnedIds: number[]): AnnouncementFeedItem[] {
  return [5, 4, 3, 2, 1].map(id => ({
    id, scopeType, scopeId: 2, sourceType: 'BLOG_POST', sourceId: id, sourceUrl: null, title: `項目${id}`,
    excerpt: null, priority: 'NORMAL', isPinned: pinnedIds.includes(id), pinnedAt: null, visibility: 'PUBLIC',
    author: null, sourceMeta: null, isRead: true, startsAt: null, expiresAt: null,
    createdAt: `2026-10-0${id}T12:00:00`,
  }) as AnnouncementFeedItem)
}

let wrapper: VueWrapper | undefined
async function render(scopeType: AnnouncementScopeType, pinnedIds: number[]) {
  wrapper = mount(Widget, {
    props: { scopeType, scopeId: '2', scopeSlug: 'slug', initialItems: items(scopeType, pinnedIds) },
    global: { stubs: { DashboardWidgetCard: Card, AnnouncementItem: Item, Button: true,
      NuxtLink: true, PageLoading: true, DashboardErrorState: true, DashboardEmptyState: true, AnnouncementDetailModal: true } },
  })
  await flushPromises()
  return wrapper
}
function shownIds() {
  return wrapper!.findAllComponents(Item).map(c => (c.props('item') as AnnouncementFeedItem).id)
}
async function togglePin(id: number, pinned: boolean) {
  state.api.mockResolvedValueOnce({ data: { id, isPinned: pinned, pinnedAt: null, pinnedBy: 7 } })
  wrapper!.findAllComponents(Item).find(c => (c.props('item') as AnnouncementFeedItem).id === id)!.vm.$emit('pin', id)
  await flushPromises()
}

describe('WidgetAnnouncements: ピン留め枠の上限（CMP-261224-0722）', () => {
  beforeEach(() => {
    state.api.mockReset()
    state.api.mockResolvedValue({ data: { roleName: 'ADMIN', permissions: [], scopeAdmin: true } })
    setActivePinia(createPinia())
  })
  afterEach(() => { wrapper?.unmount(); wrapper = undefined })

  it('組織（全件ページなし）: 3件ピン済みで4件目をピン留めしても表示に残り、解除できる', async () => {
    await render('ORGANIZATION', [5, 4, 3])
    await togglePin(1, true)
    expect(shownIds()).toEqual([5, 4, 3, 1, 2])
    await togglePin(1, false)
    expect(shownIds()).toEqual([5, 4, 3, 2, 1])
    expect(wrapper!.get('[data-testid="item-1"]').attributes('data-pinned')).toBe('false')
  })

  it('組織: ピン上限の5件がすべて表示される', async () => {
    await render('ORGANIZATION', [5, 4, 3, 2, 1])
    expect(shownIds()).toEqual([5, 4, 3, 2, 1])
  })

  it('チーム（全件ページあり）: ピン枠は3件のままで、4件目は全件ページの導線から解除する', async () => {
    await render('TEAM', [5, 4, 3])
    await togglePin(1, true)
    expect(shownIds()).toEqual([5, 4, 3, 2])
    expect(wrapper!.find('[data-announcement-footer-link]').exists()).toBe(true)
  })
})
