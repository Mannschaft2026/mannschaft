// @vitest-environment happy-dom
import { afterEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import { computed, defineComponent } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import AnnouncementItem from './AnnouncementItem.vue'
import type { AnnouncementFeedItem } from '~/types/announcement'

// 先行リリース A4-2: 既定は導線を出せる側。閉鎖中の挙動は専用ケースで切り替える。
const routes = vi.hoisted(() => ({ available: true, scopeOpen: true }))
// 先行リリース A4-5 T2: 広告メニュー・通報モーダルは範囲外。閉鎖状態が開のときだけ出す。
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => routes.scopeOpen))
mockNuxtImport('useRouteAvailability', () => () => ({
  isRouteAvailable: () => routes.available,
  filterAvailable: <T>(items: readonly T[]) => [...items],
}))

vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string, params?: { title?: string }) => (params?.title ? `${key}|${params.title}` : key) }) }))
vi.mock('~/composables/useDatetime', () => ({ useDatetime: () => ({ formatDate: () => '日付', fromNow: () => '現在' }) }))
mockNuxtImport('useRouter', () => () => ({ push: vi.fn() }))

const Button = defineComponent({
  props: { icon: { type: String, default: '' } },
  template: '<button type="button" :class="icon"><slot /></button>',
})
let wrapper: VueWrapper | undefined
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

function render(props: { itemTitle?: string, isPinned?: boolean, showPinControl?: boolean, canRemove?: boolean }) {
  const { isPinned = false, itemTitle = '', ...controls } = props
  wrapper = mount(AnnouncementItem, {
    props: {
      item: {
        id: 1, scopeType: 'TEAM', scopeId: '2', sourceType: 'BLOG_POST', sourceId: 3,
        title: itemTitle, excerpt: null, priority: 'NORMAL', isPinned, isRead: false,
        createdAt: '2026-10-05T12:00:00',
      } as AnnouncementFeedItem,
      ...controls,
    },
    global: { stubs: { Button, Menu: true, AdLabelBadge: true, AdReportModal: true } },
  })
  return wrapper
}

describe('管理者・著者アクション（D-2/D-3）', () => {
  it('アクション部はホバーに加えフォーカス内でも不透明になる', () => {
    const actions = render({ showPinControl: true }).get('[data-testid="announcement-actions"]')
    expect(actions.classes()).toContain('group-hover:opacity-100')
    expect(actions.classes()).toContain('group-focus-within:opacity-100')
  })

  it('タッチでは常時表示し、狭い幅では操作欄を本文の次行へ移す', () => {
    const view = render({ showPinControl: true })
    const actions = view.get('[data-testid="announcement-actions"]')
    expect(actions.classes()).not.toContain('opacity-0')
    expect(actions.classes()).toContain('[@media(hover:hover)]:opacity-0')
    expect(actions.classes()).toContain('order-last')
    expect(actions.classes()).toContain('w-full')
    expect(actions.classes()).toContain('sm:order-none')
    expect(actions.classes()).toContain('sm:w-auto')
    expect(view.get('[data-announcement-item]').classes()).toContain('flex-wrap')
  })

  it('各ボタンは focus-visible で不透明になり aria-label を持つ', () => {
    const view = render({ showPinControl: true })
    const pin = view.get('[data-testid="announcement-pin"]')
    const remove = view.get('[data-testid="announcement-remove"]')
    expect(pin.classes()).toContain('focus-visible:opacity-100')
    expect(remove.classes()).toContain('focus-visible:opacity-100')
    expect(pin.attributes('aria-label')).toBe('announcement.pin')
    expect(remove.attributes('aria-label')).toBe('announcement.remove_from_announcements')
  })

  it('ピン済みと未ピンでアイコンと aria-label が異なる', () => {
    const unpinned = render({ showPinControl: true, isPinned: false }).get('[data-testid="announcement-pin"]')
    const unpinnedClass = unpinned.classes().join(' ')
    const unpinnedLabel = unpinned.attributes('aria-label')
    wrapper?.unmount()
    const pinned = render({ showPinControl: true, isPinned: true }).get('[data-testid="announcement-pin"]')
    expect(pinned.classes()).toContain('pi-bookmark-fill')
    expect(unpinnedClass).not.toContain('pi-bookmark-fill')
    expect(pinned.attributes('aria-label')).toBe('announcement.unpin')
    expect(unpinnedLabel).toBe('announcement.pin')
  })

  it('タイトルがあれば aria-label にタイトルを含める（N6）', () => {
    const view = render({ showPinControl: true, itemTitle: '定例会' })
    expect(view.get('[data-testid="announcement-pin"]').attributes('aria-label')).toBe('announcement.pin_titled|定例会')
    expect(view.get('[data-testid="announcement-remove"]').attributes('aria-label')).toBe('announcement.remove_titled|定例会')
    wrapper?.unmount()
    const pinned = render({ showPinControl: true, isPinned: true, itemTitle: '定例会' })
    expect(pinned.get('[data-testid="announcement-pin"]').attributes('aria-label')).toBe('announcement.unpin_titled|定例会')
  })

  it('ピン留め時だけ sr-only の「ピン留め中」を出す（N10）', () => {
    const pinned = render({ isPinned: true }).get('[data-testid="announcement-pinned-status"]')
    expect(pinned.classes()).toContain('sr-only')
    expect(pinned.text()).toBe('announcement.pinned_status')
    wrapper?.unmount()
    expect(render({ isPinned: false }).find('[data-testid="announcement-pinned-status"]').exists()).toBe(false)
  })

  it('canRemove のみ true なら解除(×)だけ表示しピン留めは出ない', () => {
    const view = render({ canRemove: true })
    expect(view.find('[data-testid="announcement-remove"]').exists()).toBe(true)
    expect(view.find('[data-testid="announcement-pin"]').exists()).toBe(false)
  })

  it('showPinControl が true ならピン留めと解除の両方を表示する', () => {
    const view = render({ showPinControl: true })
    expect(view.find('[data-testid="announcement-remove"]').exists()).toBe(true)
    expect(view.find('[data-testid="announcement-pin"]').exists()).toBe(true)
  })

  it('どちらも false なら何も表示しない', () => {
    const view = render({})
    expect(view.find('[data-testid="announcement-actions"]').exists()).toBe(false)
  })
})

describe('広告メニューの広告設定（先行リリース A4-2）', () => {
  const adItem: AnnouncementFeedItem = {
    id: 1, scopeType: 'TEAM', scopeId: '2', sourceType: 'BLOG_POST', sourceId: 3, sourceUrl: null,
    title: '広告', excerpt: null, priority: 'NORMAL', isPinned: false, pinnedAt: null,
    visibility: 'PUBLIC', author: null, sourceMeta: null, isRead: false, startsAt: null, expiresAt: null,
    createdAt: '2026-10-05T12:00:00', isAdvertisement: true,
    messagingCampaignId: '00000000-0000-7000-8000-000000000009',
  }
  const MenuStub = defineComponent({
    props: { model: { type: Array, default: () => [] } },
    template: '<ul><li v-for="m in model" :key="m.label" :data-label="m.label" /></ul>',
  })
  function renderAd() {
    wrapper = mount(AnnouncementItem, {
      props: { item: adItem },
      global: { stubs: { Button, Menu: MenuStub, AdLabelBadge: true, AdReportModal: true } },
    })
    return wrapper.findAll('li').map(li => li.attributes('data-label'))
  }

  it('開放中でも遷移先を出せない（機能別キー OFF）なら広告停止の項目をメニューに出さず、通報は残す', () => {
    routes.scopeOpen = true
    routes.available = false
    const labels = renderAd()
    expect(labels).toContain('advertising.actions.report')
    expect(labels).not.toContain('advertising.actions.stop_ads')
  })

  it('開放中は従来どおり広告停止の項目を出す', () => {
    routes.scopeOpen = true
    routes.available = true
    expect(renderAd()).toContain('advertising.actions.stop_ads')
  })
})

describe('閉鎖中の広告お知らせ（先行リリース A4-5 T2 / AC-1b・Q4）', () => {
  const adItem: AnnouncementFeedItem = {
    id: 1, scopeType: 'TEAM', scopeId: '2', sourceType: 'BLOG_POST', sourceId: 3, sourceUrl: null,
    title: '広告の本文', excerpt: null, priority: 'NORMAL', isPinned: false, pinnedAt: null,
    visibility: 'PUBLIC', author: null, sourceMeta: null, isRead: false, startsAt: null, expiresAt: null,
    createdAt: '2026-10-05T12:00:00', isAdvertisement: true,
    messagingCampaignId: '00000000-0000-7000-8000-000000000009',
  }
  function renderAd() {
    wrapper = mount(AnnouncementItem, {
      props: { item: adItem },
      global: { stubs: { Button, Menu: true, AdLabelBadge: true, AdReportModal: true } },
    })
    return wrapper
  }

  it('閉鎖中は本文と「広告」ラベルを残し、メニューの起動ボタンと通報モーダルを出さない', () => {
    routes.scopeOpen = false
    const view = renderAd()
    expect(view.text()).toContain('広告の本文')
    expect(view.find('[data-testid="ad-label-badge"]').exists()).toBe(true)
    expect(view.find('[data-testid="ad-menu-trigger"]').exists()).toBe(false)
    expect(view.find('ad-report-modal-stub').exists()).toBe(false)
  })

  it('開放中は起動ボタンと通報モーダルを出す', () => {
    routes.scopeOpen = true
    const view = renderAd()
    expect(view.find('[data-testid="ad-menu-trigger"]').exists()).toBe(true)
    expect(view.find('ad-report-modal-stub').exists()).toBe(true)
  })
})
