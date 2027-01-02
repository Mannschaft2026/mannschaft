// @vitest-environment nuxt
/**
 * CMP-270101-0902: 受信箱の未読件数のバッジ（受信箱タブ・ヘッダー・サイドバー）。
 *
 * ストアは実物を使い、API の応答だけを BE の実際の形で差し替える（byState のキーは UNREAD / READ / SNOOZED /
 * ARCHIVED だけで、0 件のキーは無い）。バッジは未読だけを数える。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import InboxList from '~/components/inbox/InboxList.vue'
import AppHeader from '~/components/shell/AppHeader.vue'
import GlobalNavItem from '~/components/shell/GlobalNavItem.vue'
import GlobalSidebar from '~/components/shell/GlobalSidebar.vue'
import type { InboxState } from '~/types/inbox'

const mocks = vi.hoisted(() => ({ getSummary: vi.fn() }))

vi.mock('~/composables/useInboxApi', async (importOriginal) => ({
  ...await importOriginal<typeof import('~/composables/useInboxApi')>(),
  useInboxApi: () => ({
    getSummary: mocks.getSummary,
    getInbox: vi.fn(async () => ({
      data: { items: [], page: 0, size: 20, totalEstimated: 0, hasMore: false, truncated: false },
    })),
    getLabels: vi.fn(async () => ({ data: [] })),
  }),
}))
mockNuxtImport('useAuthStore', () => () => ({
  isAuthenticated: true,
  isSystemAdmin: false,
  currentUser: { id: 1, displayName: 'テスト', avatarUrl: null },
  loadFromStorage: vi.fn(),
}))

type ByState = Partial<Record<InboxState, number>>

async function badgesOf(component: unknown, selector: string, props: Record<string, unknown>, byState: ByState) {
  mocks.getSummary.mockResolvedValue({ data: { byState, byPriority: {}, bySourceType: {}, truncated: false } })
  await useInboxStore().fetchSummary()
  const wrapper = await mountSuspended(component as typeof InboxList, {
    props,
    global: { stubs: { Popover: true, NotificationBell: true } },
  })
  await flushPromises()
  const target = wrapper.find(selector)
  expect(target.exists(), '受信箱の入口').toBe(true)
  const texts = target.findAll('.p-badge').map((badge) => badge.text())
  wrapper.unmount()
  return texts
}

beforeEach(() => {
  mocks.getSummary.mockReset()
  useInboxStore().$reset()
})

describe.each([
  { name: '受信箱タブ', component: InboxList, selector: '[data-testid="inbox-tab-inbox"]', props: {}, over99: '100' },
  { name: 'ヘッダー', component: AppHeader, selector: 'a[href="/inbox"]', props: {}, over99: '99+' },
  { name: 'サイドバー', component: GlobalSidebar, selector: 'a[href="/inbox"]', props: { forceWide: true }, over99: '99+' },
])('CMP-270101-0902 $name の受信箱バッジ', ({ component, selector, props, over99 }) => {
  it.each<[string, ByState]>([
    ['1 件も無い', {}],
    ['既読・スヌーズ中・保管だけ', { READ: 7, SNOOZED: 2, ARCHIVED: 10 }],
  ])('未読が 0 件（%s）なら出ない', async (_label, byState) => {
    expect(await badgesOf(component, selector, props, byState)).toEqual([])
  })

  it.each([[1, '1'], [99, '99'], [100, over99]] as const)('未読 %i 件なら「%s」と出る（既読は数えない）', async (unread, text) => {
    expect(await badgesOf(component, selector, props, { UNREAD: unread, READ: 7 })).toEqual([text])
  })
})

describe('CMP-270101-0902 サイドバーのナビ項目のバッジ', () => {
  it.each([[0, ''], [1, '1'], [99, '99'], [100, '99+']] as const)('%i 件の表示は「%s」', async (badgeCount, text) => {
    const wrapper = await mountSuspended(GlobalNavItem, {
      props: {
        item: { key: 'inbox', labelKey: 'inbox.title', icon: 'pi pi-inbox', path: '/inbox', badgeCount },
        rail: false,
        active: false,
      },
    })
    const label = wrapper.find('span.truncate').text()
    expect(wrapper.find('a').text().replace(label, '').trim()).toBe(text)
    wrapper.unmount()
  })
})
