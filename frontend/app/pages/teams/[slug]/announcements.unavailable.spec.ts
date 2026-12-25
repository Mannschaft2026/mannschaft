import { computed, defineComponent, h, ref } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import AnnouncementsPage from '~/pages/teams/[slug]/announcements.vue'

/**
 * CMP-261206-1822: チームのお知らせ一覧ページで、一覧 API が 404（見えないスコープ。COMMON_005）を返したとき
 * 「表示できません」状態を i18n キーで出し、再試行を出さないこと（試練）。
 *
 *  ANN-PAGE-1822-001: unavailable のとき data-testid="announcement-feed-unavailable" に announcement.feed.unavailable を出す
 *  ANN-PAGE-1822-002: unavailable のときは再試行つきのエラー表示（DashboardErrorState）・空状態・全件既読ボタンを出さない
 *  ANN-PAGE-1822-003: 404 以外の失敗は従来どおり再試行つきのエラー表示（announcement.feed.load_failed）で、「表示できません」は出さない
 */
const state = vi.hoisted(() => ({
  unavailable: false,
  error: null as string | null,
}))

// CMP-261124-0159（F2a）: ページは useTeamAccessGate（getTeam）が ok になってから一覧を読む。
// ここではゲートを通した後に一覧 API だけが 404 を返す場合を検証する。
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'hidden-team' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useRoleAccess', () => () => ({ isScopeAdmin: computed(() => false), roleName: computed(() => null), can: () => false, loadPermissions: vi.fn().mockResolvedValue({ ok: true }) }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: vi.fn() }))
mockNuxtImport('useContentGateApi', () => () => ({ checkAccess: vi.fn() }))
mockNuxtImport('useSpotlightApi', () => () => ({ fetchContent: vi.fn().mockResolvedValue([]) }))
mockNuxtImport('useAnnouncementPreview', () => () => ({
  state: ref('closed'), preview: ref(null), paywall: ref(null), item: ref(null), error: ref(null), trigger: ref(null),
  open: vi.fn(), close: vi.fn(), retry: vi.fn(), markDisplayed: vi.fn(),
}))
mockNuxtImport('useAnnouncementFeed', () => () => {
  const error = ref<string | null>(null)
  const unavailable = ref(false)
  return {
    feed: ref([]),
    meta: ref({ unreadCount: 3, hasNext: false, nextCursor: null }),
    loading: ref(false),
    error,
    unavailable,
    // 一覧取得の結果（404 → unavailable）を composable が error / unavailable に反映する
    fetchFeed: vi.fn(async () => {
      error.value = state.error
      unavailable.value = state.unavailable
    }),
    togglePin: vi.fn(), deleteAnnouncement: vi.fn(), markAsReadBeforeOpen: vi.fn(),
    markAllAsRead: vi.fn(), setReadLocally: vi.fn(), removeFromFeedLocally: vi.fn(),
  }
})

const ErrorState = defineComponent({
  props: { message: { type: String, default: '' } },
  emits: ['retry'],
  setup(props) {
    return () => h('div', { 'data-testid': 'error-state', 'data-message': props.message })
  },
})
const EmptyState = defineComponent({
  setup() {
    return () => h('div', { 'data-testid': 'empty-state' })
  },
})

let wrapper: Awaited<ReturnType<typeof mountPage>> | undefined
async function mountPage() {
  return mountSuspended(AnnouncementsPage, {
    global: {
      stubs: {
        DashboardErrorState: ErrorState, DashboardEmptyState: EmptyState,
        AnnouncementItem: true, SectionCard: true, PageHeader: true, PageLoading: true, SpotlightSlot: true,
        Dialog: true, PaywallLock: true, AnnouncementDetailModal: true,
      },
    },
  })
}

describe('チームお知らせ一覧: 見えないスコープ（404）は「表示できません」（CMP-261206-1822）', () => {
  beforeEach(() => {
    state.unavailable = false
    state.error = null
  })
  afterEach(() => { wrapper?.unmount(); wrapper = undefined })

  it('ANN-PAGE-1822-001: 404 なら announcement.feed.unavailable を i18n キーで出す', async () => {
    state.unavailable = true
    state.error = 'announcement.feed.unavailable'
    wrapper = await mountPage()
    await vi.waitFor(() => {
      expect(wrapper!.find('[data-testid="announcement-feed-unavailable"]').exists()).toBe(true)
    })
    expect(wrapper.get('[data-testid="announcement-feed-unavailable"]').text()).toContain('announcement.feed.unavailable')
  })

  it('ANN-PAGE-1822-002: 404 なら再試行つきのエラー表示・空状態・全件既読ボタンを出さない', async () => {
    state.unavailable = true
    state.error = 'announcement.feed.unavailable'
    wrapper = await mountPage()
    await vi.waitFor(() => {
      expect(wrapper!.find('[data-testid="announcement-feed-unavailable"]').exists()).toBe(true)
    })
    expect(wrapper.find('[data-testid="error-state"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="empty-state"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('announcement.mark_all_read')
  })

  it('ANN-PAGE-1822-003: 404 以外の失敗は再試行つきのエラー表示（announcement.feed.load_failed）で、「表示できません」は出さない', async () => {
    state.unavailable = false
    state.error = 'announcement.feed.load_failed'
    wrapper = await mountPage()
    await vi.waitFor(() => {
      expect(wrapper!.find('[data-testid="error-state"]').exists()).toBe(true)
    })
    expect(wrapper.get('[data-testid="error-state"]').attributes('data-message')).toBe('announcement.feed.load_failed')
    expect(wrapper.find('[data-testid="announcement-feed-unavailable"]').exists()).toBe(false)
  })
})
