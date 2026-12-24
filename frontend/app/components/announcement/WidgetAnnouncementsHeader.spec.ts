// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, ref } from 'vue'
import Widget from './WidgetAnnouncements.vue'
import DashboardWidgetCard from '../DashboardWidgetCard.vue'
import { toAnnouncementItem } from '~/utils/announcementAdapter'

/**
 * CMP-261011-0035 — 告知カードの見出し・未読バッジ・「すべて既読」・「すべてのお知らせ」が
 * 本物の DashboardWidgetCard 上で描画されること（card を stub にすると header スロットの欠落を見逃す）。
 */
const { api, handleApiError } = vi.hoisted(() => ({ api: vi.fn(), handleApiError: vi.fn() }))
vi.mock('primevue/useconfirm', () => ({ useConfirm: () => ({ require: vi.fn() }) }))
vi.mock('~/composables/useApi', () => ({ useApi: () => api }))
vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }))
vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string, named?: { count?: number }) => named?.count !== undefined ? `${key}:${named.count}` : key }) }))
vi.mock('nuxt/app', () => ({ useNuxtApp: () => ({ $i18n: { t: (key: string) => key }, $toast: { add: vi.fn() } }) }))
vi.mock('~/composables/useErrorReport', () => ({ useErrorReport: () => ({ captureQuiet: vi.fn() }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError }) }))
vi.mock('~/composables/useRoleAccess', () => ({ useRoleAccess: () => ({ isScopeAdmin: ref(false), roleName: ref(null), can: () => false, loadPermissions: () => Promise.resolve({ ok: true }) }) }))
vi.mock('~/composables/useAnnouncementPreview', () => ({ useAnnouncementPreview: () => ({
  state: ref('CLOSED'), preview: ref(null), paywall: ref(null), item: ref(null), error: ref(null), trigger: ref(null),
  open: vi.fn(), close: vi.fn(), retry: vi.fn(), markDisplayed: vi.fn(),
}) }))

const Button = defineComponent({
  props: ['label', 'icon'], emits: ['click'],
  template: '<button :data-label="label" :data-icon="icon" @click="$emit(\'click\')">{{ label }}</button>',
})
const Link = defineComponent({ props: ['to'], template: '<a :href="to" data-testid="link"><slot /></a>' })
const cardGlobal = {
  mocks: { $t: (key: string) => key },
  stubs: { Button, NuxtLink: Link, Skeleton: true },
}
const widgetGlobal = {
  ...cardGlobal,
  stubs: { ...cardGlobal.stubs, DashboardWidgetCard, AnnouncementItem: true, PageLoading: true,
    DashboardErrorState: true, DashboardEmptyState: true, AnnouncementDetailModal: true },
}

let wrapper: VueWrapper | undefined
beforeEach(() => {
  vi.resetAllMocks()
  setActivePinia(createPinia())
})
afterEach(() => { wrapper?.unmount(); wrapper = undefined })

const item = (id: number) => toAnnouncementItem({ id, scopeType: 'TEAM', scopeId: 2, sourceType: 'BLOG_POST' as const,
  sourceId: id + 1000, titleCache: `告知${id}`, contentPreviewAvailable: true, isPinned: false, isRead: false })

describe('WidgetAnnouncements の見出し（本物の DashboardWidgetCard）', () => {
  it('見出し・未読バッジ・すべて既読・再読込・すべてのお知らせが描画され、押すと既読処理が呼ばれる', async () => {
    api.mockResolvedValue({ data: { markedCount: 2, hasMoreUnread: false } })
    wrapper = mount(Widget, {
      props: { scopeType: 'TEAM', scopeId: '2', scopeSlug: 'alpha', initialItems: [item(1), item(2)] },
      global: widgetGlobal,
    })
    expect(wrapper.find('[data-announcement-heading]').exists()).toBe(true)
    expect(wrapper.find('[data-announcement-heading]').attributes('tabindex')).toBe('-1')
    // 見出しは h3 要素（支援技術の見出しナビゲーション対象）
    expect(wrapper.find('[data-announcement-heading]').element.tagName).toBe('H3')
    expect(wrapper.text()).toContain('announcement.unread_count:2')
    expect(wrapper.find('a[href="/teams/alpha/announcements"]').exists()).toBe(true)
    expect(wrapper.find('button[data-icon="pi pi-refresh"]').exists()).toBe(true)
    // 折り畳みボタンは header スロット指定時も残る
    expect(wrapper.find('button[data-icon="pi pi-minus"]').exists()).toBe(true)
    const markAll = wrapper.find('button[data-label="announcement.mark_all_read"]')
    expect(markAll.exists()).toBe(true)
    await markAll.trigger('click')
    await flushPromises()
    expect(api.mock.calls.some(([url]) => String(url).endsWith('/teams/2/announcements/read-all'))).toBe(true)
  })
})

describe('WidgetAnnouncements の見出し行はスマホ幅で潰れない（CMP-261011-0035）', () => {
  const mountTeam = () => mount(Widget, {
    props: { scopeType: 'TEAM', scopeId: '2', scopeSlug: 'alpha', initialItems: [item(1)] },
    global: widgetGlobal,
  })

  it('見出し行と見出し群・ボタン群が折り返し可能（flex-wrap）', () => {
    wrapper = mountTeam()
    expect(wrapper.find('[data-announcement-header-row]').classes()).toContain('flex-wrap')
    expect(wrapper.find('[data-announcement-title-group]').classes()).toContain('flex-wrap')
    expect(wrapper.find('[data-announcement-actions]').classes()).toContain('flex-wrap')
  })

  it('見出し・バッジ・すべて既読・すべてのお知らせのラベルは語の途中で折れない', () => {
    wrapper = mountTeam()
    expect(wrapper.find('[data-announcement-heading]').classes()).toContain('whitespace-nowrap')
    expect(wrapper.find('[data-announcement-unread-badge]').classes()).toContain('whitespace-nowrap')
    expect(wrapper.find('button[data-label="announcement.mark_all_read"]').classes()).toContain('whitespace-nowrap')
    expect(wrapper.find('button[data-label="announcement.all_announcements"]').classes()).toContain('whitespace-nowrap')
    expect(wrapper.find('a[href="/teams/alpha/announcements"]').classes()).toContain('whitespace-nowrap')
  })
})

describe('スマホ幅で告知一覧が潰れない構造（CMP-261011-0035）', () => {
  const mountTeam = () => mount(Widget, {
    props: { scopeType: 'TEAM', scopeId: '2', scopeSlug: 'alpha', initialItems: [item(1), item(2), item(3), item(4)] },
    global: widgetGlobal,
  })

  it('カードの高さ上限（既定 15rem のインライン style）をスマホ幅だけ外す', () => {
    wrapper = mountTeam()
    const card = wrapper.find('[data-announcement-list]')
    expect(card.attributes('style')).toContain('max-height')
    expect(card.classes()).toContain('max-sm:!max-h-none')
  })

  it('見出しの「すべてのお知らせ」はスマホ幅で隠し、一覧の後ろ（カード下部）にスマホ幅専用で出す', () => {
    wrapper = mountTeam()
    const headerLink = wrapper.find('[data-announcement-actions] a[href="/teams/alpha/announcements"]')
    expect(headerLink.classes()).toContain('max-sm:hidden')
    const footer = wrapper.find('[data-announcement-footer-link]')
    expect(footer.exists()).toBe(true)
    expect(footer.classes()).toContain('sm:hidden')
    expect(footer.find('a[href="/teams/alpha/announcements"]').exists()).toBe(true)
    expect(footer.find('button').classes()).toContain('min-h-11')
  })
})

describe('DashboardWidgetCard の header スロット', () => {
  it('header スロット指定時は title 見出しの代わりに描画し、折り畳みボタンを残す', () => {
    wrapper = mount(DashboardWidgetCard, {
      props: { title: '無視される' },
      slots: { header: '<span data-testid="custom-header">独自見出し</span>', default: '本文' },
      global: cardGlobal,
    })
    expect(wrapper.find('[data-testid="custom-header"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('無視される')
    expect(wrapper.find('button[data-icon="pi pi-minus"]').exists()).toBe(true)
  })

  it('header スロット単独（title なし）でもヘッダー行が描画される', () => {
    wrapper = mount(DashboardWidgetCard, {
      slots: { header: '<span data-testid="custom-header">独自見出し</span>', default: '本文' },
      global: cardGlobal,
    })
    expect(wrapper.find('[data-testid="custom-header"]').exists()).toBe(true)
  })

  it('header スロット未指定で title があれば従来どおり h3 見出しを描画する', () => {
    wrapper = mount(DashboardWidgetCard, {
      props: { title: '従来の見出し' }, slots: { default: '本文' },
      global: cardGlobal,
    })
    expect(wrapper.find('h3').text()).toBe('従来の見出し')
  })
})
