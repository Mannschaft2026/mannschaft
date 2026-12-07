import { computed, defineComponent, h, ref } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import AnnouncementsPage from '~/pages/teams/[slug]/announcements.vue'

/**
 * CMP-261203-1523: チームお知らせ一覧のペイウォール案内リンク。
 * ロック対象が「TEAM スコープ かつ scopeId がこのチームの数値 ID」のときだけ /teams/{slug} を渡し、
 * それ以外（他チーム・組織スコープ・チーム ID 解決失敗）は null（案内文のみ）にする。
 */
const mocks = vi.hoisted(() => ({
  checkAccess: vi.fn(),
  getTeam: vi.fn(),
  handleApiError: vi.fn(),
}))

function feedItem(id: number, scopeType: 'TEAM' | 'ORGANIZATION', scopeId: number) {
  return {
    id, scopeType, scopeId, sourceType: 'BLOG_POST', sourceId: id, sourceUrl: `/blog/posts/p${id}`, accessState: 'LOCKED',
    contentPreviewAvailable: false, title: `t${id}`, excerpt: null, priority: 'NORMAL', isPinned: false,
    pinnedAt: null, visibility: 'MEMBERS_ONLY', author: null, sourceMeta: null, isRead: true,
    startsAt: null, expiresAt: null, createdAt: '2026-12-01T00:00:00Z',
  }
}
const feed = ref([feedItem(1, 'TEAM', 10), feedItem(2, 'TEAM', 99), feedItem(3, 'ORGANIZATION', 10)])

mockNuxtImport('useTeamAccessGate', async () => {
  const { ref } = await import('vue')
  return () => ({ team: ref(null), state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => unknown) => { void fn() } })
})
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'alpha' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdmin: computed(() => false), loadPermissions: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError }))
mockNuxtImport('useConfirm', () => () => ({ require: vi.fn() }))
mockNuxtImport('useContentGateApi', () => () => ({ checkAccess: mocks.checkAccess }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam }))
mockNuxtImport('useSpotlightApi', () => () => ({ fetchContent: vi.fn().mockResolvedValue([]) }))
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
  emits: ['click'],
  setup(props, { emit }) {
    return () => h('button', {
      'data-testid': `item-${(props.item as { id: number }).id}`,
      onClick: (e: MouseEvent) => emit('click', props.item, e.currentTarget),
    })
  },
})
const PaywallLockStub = defineComponent({
  props: { scopeLink: { type: String, default: null }, scopeKind: { type: String, default: null } },
  setup(props) {
    return () => h('div', {
      'data-testid': 'paywall',
      'data-link': String(props.scopeLink),
      'data-kind': String(props.scopeKind),
    })
  },
})
const passthrough = defineComponent({ setup(_p, { slots }) { return () => h('div', slots.default?.()) } })
const DialogStub = defineComponent({ setup(_p, { slots }) { return () => h('section', slots.default?.()) } })

const locked = {
  data: { accessible: false, titleHidden: false, requiredItems: [{ paymentItemId: 5, name: 'fee', faceAmount: 1000, satisfied: false, payable: false }] },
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

async function clickAndRead(id: number) {
  await wrapper!.get(`[data-testid="item-${id}"]`).trigger('click')
  await flushPromises()
  const lock = wrapper!.get('[data-testid="paywall"]')
  return { link: lock.attributes('data-link'), kind: lock.attributes('data-kind') }
}

describe('CMP-261203-1523: チームお知らせのペイウォール案内リンク', () => {
  beforeEach(() => {
    mocks.checkAccess.mockReset().mockResolvedValue(locked)
    mocks.getTeam.mockReset().mockResolvedValue({ data: { numericId: 10 } })
    mocks.handleApiError.mockReset()
  })
  afterEach(() => { wrapper?.unmount(); wrapper = undefined })

  it('当該チーム（TEAM・scopeId 一致）のお知らせならチームのページへのリンクを渡す', async () => {
    wrapper = await mountPage()
    expect(await clickAndRead(1)).toEqual({ link: '/teams/alpha', kind: 'TEAM' })
  })

  it('別チーム（scopeId 不一致）のお知らせはリンクを出さない', async () => {
    wrapper = await mountPage()
    expect(await clickAndRead(2)).toEqual({ link: 'null', kind: 'null' })
  })

  it('組織スコープのお知らせはチーム ID を引かずにリンクを出さない', async () => {
    wrapper = await mountPage()
    await flushPromises()
    // 取得はゲートの可否判定（チーム詳細）の 1 回だけ。お知らせを開いても数値 ID の解決で追加では引かない
    const callsAfterGate = mocks.getTeam.mock.calls.length
    expect(await clickAndRead(3)).toEqual({ link: 'null', kind: 'null' })
    expect(mocks.getTeam).toHaveBeenCalledTimes(callsAfterGate)
  })

  it('チーム ID の解決に失敗してもロック表示は保ち、リンクは出さずエラーを通知する', async () => {
    // 1 回目（ゲートの可否判定）は成功させ、数値 ID の解決（2 回目以降）だけ失敗させる
    mocks.getTeam.mockResolvedValueOnce({ data: { numericId: 10 } }).mockRejectedValue(new Error('network'))
    wrapper = await mountPage()
    await flushPromises()
    expect(await clickAndRead(1)).toEqual({ link: 'null', kind: 'null' })
    expect(mocks.handleApiError).toHaveBeenCalled()
  })
})
