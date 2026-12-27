import { computed, defineComponent, h, ref } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import AnnouncementsPage from '~/pages/teams/[slug]/announcements.vue'

/**
 * CMP-261205-0005: チームお知らせ一覧のクリックの振り分けと、gate-check の fail-closed。
 * ① 本文プレビュー対象ならプレビュー ② LOCKED なら gate-check してロックのモーダル
 * ③ sourceUrl が無ければ何もしない ④ 既読にしてから遷移。
 * gate-check が 404 CONTENT_NOT_FOUND（PAYMENT_015）なら一覧から外し、それ以外の失敗は通知だけで遷移しない。
 */
const mocks = vi.hoisted(() => ({
  checkAccess: vi.fn(),
  getTeam: vi.fn(),
  handleApiError: vi.fn(),
  open: vi.fn(),
  markAsReadBeforeOpen: vi.fn(),
  removeFromFeedLocally: vi.fn(),
  navigate: vi.fn(),
}))

type Access = 'FULL' | 'LOCKED'
function feedItem(id: number, opts: { accessState: Access; sourceUrl: string | null; preview?: boolean; sourceType?: string }) {
  return {
    id, scopeType: 'TEAM', scopeId: 10, sourceType: opts.sourceType ?? 'TIMELINE_POST', sourceId: null,
    sourceUrl: opts.sourceUrl, accessState: opts.accessState, contentPreviewAvailable: opts.preview ?? false,
    title: `t${id}`, excerpt: null, priority: 'NORMAL', isPinned: false, pinnedAt: null, visibility: 'MEMBERS_ONLY',
    author: null, sourceMeta: null, isRead: false, startsAt: null, expiresAt: null, createdAt: '2026-12-01T00:00:00Z',
  }
}
const feed = ref([
  feedItem(1, { accessState: 'LOCKED', sourceUrl: null }),
  feedItem(2, { accessState: 'FULL', sourceUrl: '/timeline/2' }),
  feedItem(3, { accessState: 'FULL', sourceUrl: null }),
  feedItem(4, { accessState: 'LOCKED', sourceUrl: null, preview: true, sourceType: 'BLOG_POST' }),
  feedItem(5, { accessState: 'LOCKED', sourceUrl: '/timeline/5' }),
])

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'alpha' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useRoleAccess', () => () => ({ isScopeAdmin: computed(() => false), roleName: computed(() => null), can: () => false, loadPermissions: vi.fn().mockResolvedValue({ ok: true }) }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError }))
mockNuxtImport('useConfirm', () => () => ({ require: vi.fn() }))
mockNuxtImport('useContentGateApi', () => () => ({ checkAccess: mocks.checkAccess }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam }))
mockNuxtImport('useSpotlightApi', () => () => ({ fetchContent: vi.fn().mockResolvedValue([]) }))
mockNuxtImport('navigateTo', () => mocks.navigate)
mockNuxtImport('useAnnouncementPreview', () => () => ({
  state: ref('CLOSED'), preview: ref(null), paywall: ref(null), item: ref(null), error: ref(null), trigger: ref(null),
  open: mocks.open, close: vi.fn(), retry: vi.fn(), markDisplayed: vi.fn(),
}))
mockNuxtImport('useAnnouncementFeed', () => () => ({
  feed, meta: ref({ unreadCount: 0, hasNext: false, nextCursor: null }), loading: ref(false), error: ref(null),
  fetchFeed: vi.fn(), togglePin: vi.fn(), deleteAnnouncement: vi.fn(), markAsReadBeforeOpen: mocks.markAsReadBeforeOpen,
  markAllAsRead: vi.fn(), setReadLocally: vi.fn(), removeFromFeedLocally: mocks.removeFromFeedLocally,
}))

const Item = defineComponent({
  props: { item: { type: Object, required: true }, showPinControl: Boolean, canRemove: Boolean },
  emits: ['click'],
  setup(props, { emit }) {
    return () => h('button', {
      'data-testid': `item-${(props.item as { id: number }).id}`,
      onClick: (e: MouseEvent) => emit('click', props.item, e.currentTarget),
    })
  },
})
const PaywallLockStub = defineComponent({
  props: { gateResult: { type: Object, default: null } },
  setup(props) {
    return () => h('div', { 'data-testid': 'paywall', 'data-items': JSON.stringify(props.gateResult?.requiredItems ?? []) })
  },
})
const passthrough = defineComponent({ setup(_p, { slots }) { return () => h('div', slots.default?.()) } })
const DialogStub = defineComponent({
  props: { visible: Boolean },
  setup(props, { slots }) { return () => (props.visible ? h('section', { 'data-testid': 'paywall-dialog' }, slots.default?.()) : null) },
})

const lockedGate = {
  data: { accessible: false, titleHidden: false, requiredItems: [{ paymentItemId: 5, name: 'fee', faceAmount: 1000, satisfied: false, payable: true }] },
}

let wrapper: Awaited<ReturnType<typeof mountPage>> | undefined
async function mountPage() {
  return mountSuspended(AnnouncementsPage, {
    global: {
      stubs: {
        AnnouncementItem: Item, SectionCard: passthrough, PageHeader: true, PageLoading: true,
        DashboardErrorState: true, DashboardEmptyState: true, SpotlightSlot: true,
        Dialog: DialogStub, PaywallLock: PaywallLockStub, AnnouncementDetailModal: true,
      },
    },
  })
}
async function click(id: number) {
  await wrapper!.get(`[data-testid="item-${id}"]`).trigger('click')
  await flushPromises()
}

describe('CMP-261205-0005: お知らせ一覧のクリックの振り分け', () => {
  beforeEach(() => {
    Object.values(mocks).forEach(mock => mock.mockReset())
    mocks.getTeam.mockResolvedValue({ data: { numericId: 10 } })
    mocks.markAsReadBeforeOpen.mockResolvedValue(true)
  })
  afterEach(() => { wrapper?.unmount(); wrapper = undefined })

  it('タイムライン型（sourceUrl なし）で LOCKED なら gate-check してロックのモーダルを開く', async () => {
    mocks.checkAccess.mockResolvedValue(lockedGate)
    wrapper = await mountPage()
    await click(1)
    expect(mocks.checkAccess).toHaveBeenCalledWith('ANNOUNCEMENT', 1)
    expect(wrapper.get('[data-testid="paywall"]').attributes('data-items')).toContain('"name":"fee"')
    expect(mocks.markAsReadBeforeOpen).not.toHaveBeenCalled()
    expect(mocks.navigate).not.toHaveBeenCalled()
  })

  it('本文プレビュー対象はプレビューを開き、gate-check は呼ばない（LOCKED もプレビューのモーダルで表示）', async () => {
    wrapper = await mountPage()
    await click(4)
    expect(mocks.open).toHaveBeenCalledTimes(1)
    expect(mocks.checkAccess).not.toHaveBeenCalled()
  })

  it('FULL で sourceUrl があれば gate-check を呼ばず、既読にしてから遷移する', async () => {
    wrapper = await mountPage()
    await click(2)
    expect(mocks.checkAccess).not.toHaveBeenCalled()
    expect(mocks.markAsReadBeforeOpen).toHaveBeenCalledTimes(1)
    expect(mocks.navigate).toHaveBeenCalledWith('/timeline/2')
  })

  it('FULL で sourceUrl が無ければ何もしない', async () => {
    wrapper = await mountPage()
    await click(3)
    expect(mocks.checkAccess).not.toHaveBeenCalled()
    expect(mocks.markAsReadBeforeOpen).not.toHaveBeenCalled()
    expect(mocks.navigate).not.toHaveBeenCalled()
  })

  it('LOCKED でも gate-check が accessible=true（支払い済み）なら、既読にしてから遷移する', async () => {
    mocks.checkAccess.mockResolvedValue({ data: { accessible: true, titleHidden: false, requiredItems: [] } })
    wrapper = await mountPage()
    await click(5)
    expect(wrapper.find('[data-testid="paywall-dialog"]').exists()).toBe(false)
    expect(mocks.navigate).toHaveBeenCalledWith('/timeline/5')
  })

  it('gate-check が 404 CONTENT_NOT_FOUND（PAYMENT_015）なら一覧から外し、遷移もロック表示もしない', async () => {
    mocks.checkAccess.mockRejectedValue({ statusCode: 404, data: { error: { code: 'PAYMENT_015' } } })
    wrapper = await mountPage()
    await click(5)
    expect(mocks.removeFromFeedLocally).toHaveBeenCalledWith(5)
    expect(mocks.handleApiError).not.toHaveBeenCalled()
    expect(mocks.navigate).not.toHaveBeenCalled()
    expect(mocks.markAsReadBeforeOpen).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="paywall-dialog"]').exists()).toBe(false)
  })

  it('gate-check が 500 なら通知だけして遷移しない（fail-closed。一覧からも外さない）', async () => {
    const failure = { statusCode: 500, data: { error: { code: 'COMMON_999' } } }
    mocks.checkAccess.mockRejectedValue(failure)
    wrapper = await mountPage()
    await click(5)
    expect(mocks.handleApiError).toHaveBeenCalledWith(failure)
    expect(mocks.removeFromFeedLocally).not.toHaveBeenCalled()
    expect(mocks.navigate).not.toHaveBeenCalled()
    expect(mocks.markAsReadBeforeOpen).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="paywall-dialog"]').exists()).toBe(false)
  })
})
