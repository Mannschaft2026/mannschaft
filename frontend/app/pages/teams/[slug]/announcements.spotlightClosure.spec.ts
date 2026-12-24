import { computed, defineComponent, h, ref } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import AnnouncementsPage from '~/pages/teams/[slug]/announcements.vue'
import { useAuthStore } from '~/stores/useAuthStore'
import { toAnnouncementItem } from '~/utils/announcementAdapter'

const state = vi.hoisted(() => ({ admin: false, open: false, fetchContent: vi.fn() }))
// 実 BE 応答（authorId のみで author を持たない）を adapter に通した結果を一覧へ流す
const raw = (id: number, title: string, authorId?: number) => ({
  id, scopeType: 'TEAM', scopeId: 10, sourceType: 'BLOG_POST', sourceId: id, isPinned: false, isRead: true, titleCache: title, authorId,
})
const feed = ref([
  toAnnouncementItem(raw(1, '自分の項目', 7)),
  toAnnouncementItem(raw(2, '他人の項目', 8)),
  toAnnouncementItem(raw(3, '著者なし')),
])

mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 't' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useRoleAccess', () => () => ({ isScopeAdmin: computed(() => state.admin), roleName: computed(() => null), can: () => false, loadPermissions: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: vi.fn() }))
mockNuxtImport('useContentGateApi', () => () => ({ checkAccess: vi.fn() }))
mockNuxtImport('useSpotlightApi', () => () => ({ fetchContent: state.fetchContent }))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => state.open))
mockNuxtImport('useAnnouncementPreview', () => () => ({
  state: ref('closed'), preview: ref(null), paywall: ref(null), item: ref(null), error: ref(null), trigger: ref(null),
  open: vi.fn(), close: vi.fn(), retry: vi.fn(), markDisplayed: vi.fn(),
}))
mockNuxtImport('useAnnouncementFeed', () => () => ({
  feed, meta: ref({ unreadCount: 0, hasNext: false, nextCursor: null }), loading: ref(false), error: ref(null),
  fetchFeed: vi.fn(), togglePin: vi.fn(), deleteAnnouncement: vi.fn(), markAsReadBeforeOpen: vi.fn(),
  markAllAsRead: vi.fn(), setReadLocally: vi.fn(), removeFromFeedLocally: vi.fn(),
}))

const Item = defineComponent({
  props: { item: { type: Object, required: true }, showPinControl: Boolean, canRemove: Boolean },
  setup(props) {
    return () => h('div', {
      'data-testid': `item-${(props.item as { id: number }).id}`,
      'data-pin': String(props.showPinControl),
      'data-remove': String(props.canRemove),
    })
  },
})
const passthrough = defineComponent({ setup(_p, { slots }) { return () => h('div', slots.default?.()) } })

let wrapper: Awaited<ReturnType<typeof mountPage>> | undefined
async function mountPage() {
  return mountSuspended(AnnouncementsPage, {
    global: {
      stubs: {
        AnnouncementItem: Item, SectionCard: passthrough, PageHeader: true, PageLoading: true,
        DashboardErrorState: true, DashboardEmptyState: true, SpotlightSlot: true,
        Dialog: true, PaywallLock: true, AnnouncementDetailModal: true,
      },
    },
  })
}

describe('広告枠 IN_FEED の閉鎖（先行リリース A4-5 T2 / AC-1a）', () => {
  beforeEach(() => {
    state.open = false
    state.fetchContent.mockReset().mockResolvedValue([])
    useAuthStore().user = { id: 7, email: 'a@example.com', fullName: '私', profileImageUrl: null }
  })
  afterEach(() => { wrapper?.unmount(); wrapper = undefined })

  it('閉鎖中は広告枠もスケルトンも出さず、取得も 0 件', async () => {
    wrapper = await mountPage()
    expect(state.fetchContent).toHaveBeenCalledTimes(0)
    expect(wrapper.find('[data-testid="spotlight-infeed"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="spotlight-infeed-skeleton"]').exists()).toBe(false)
  })

  it('開放中は 1 回取得する', async () => {
    state.open = true
    wrapper = await mountPage()
    expect(state.fetchContent).toHaveBeenCalledTimes(1)
  })
})
