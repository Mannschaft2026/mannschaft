// @vitest-environment happy-dom
/**
 * 試練: お知らせウィジェットの「要対応」タブに確認通知（CONFIRMABLE）を足す（CMP-261002-1602 PR2）。
 *
 * - AC2-1/2-2: 確認通知の行がアイコン付きで出て、タブのバッジ件数にも含まれる
 * - AC2-4: 押すと /confirmations/{id} へ移る（モーダルは開かない）
 * - AC2-8: 回覧板の行は従来どおりモーダルで開き、ページ遷移しない
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, shallowMount, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import WidgetNotices from '~/components/widgets/WidgetNotices.vue'
import type { PersonalActionItem } from '~/composables/usePersonalActionRequired'

const requests = vi.hoisted(() => ({
  actions: vi.fn(),
  navigateTo: vi.fn(),
}))
mockNuxtImport('useDashboardApi', () => () => ({
  getNotices: vi.fn().mockResolvedValue({ data: { items: [] } }),
  getPlatformAnnouncements: vi.fn().mockResolvedValue({ data: [] }),
  markNoticeRead: vi.fn(),
  markAllNoticesRead: vi.fn(),
}))
mockNuxtImport('useApi', () => () => vi.fn().mockResolvedValue({ data: [] }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('usePersonalActionRequired', () => () => ({ fetchActionRequired: requests.actions }))
mockNuxtImport('useScopeFoldersStore', () => () => ({
  foldersFor: () => [],
  unreadByFolder: {},
  fetchAll: vi.fn().mockResolvedValue(undefined),
  refreshNotificationSummary: vi.fn().mockResolvedValue(undefined),
  unreadCountOf: () => 0,
}))
mockNuxtImport('navigateTo', () => requests.navigateTo)

function actionItem(overrides: Partial<PersonalActionItem>): PersonalActionItem {
  return {
    itemType: 'CIRCULATION',
    scopeType: 'TEAM',
    scopeId: 1,
    scopeSlug: 'team-a',
    scopeName: 'チームA',
    itemId: '1',
    title: '回覧',
    circulatedAt: null,
    deadline: null,
    startsAt: null,
    ...overrides,
  }
}

const wrappers: VueWrapper[] = []
async function mountOnActionTab() {
  const wrapper = shallowMount(WidgetNotices, {
    global: {
      stubs: {
        DashboardWidgetCard: { props: ['loading'], template: '<section><slot /></section>' },
        DashboardEmptyState: { props: ['message'], template: '<p>{{ message }}</p>' },
        NuxtLink: { props: ['to'], template: '<a :href="to"><slot /></a>' },
        Badge: { props: ['value'], template: '<span data-testid="badge">{{ value }}</span>' },
        CirculationConfirmModal: { name: 'CirculationConfirmModal', props: ['visible', 'item', 'scopeType', 'scopeId'], template: '<div data-testid="circulation-modal" />' },
      },
    },
  })
  wrappers.push(wrapper)
  await flushPromises()
  await wrapper.get('[data-testid="widget-notices-tab-action-required"]').trigger('click')
  await flushPromises()
  return wrapper
}

describe('WidgetNotices 要対応タブの確認通知', () => {
  beforeEach(() => {
    requests.navigateTo.mockReset()
    requests.actions.mockReset().mockResolvedValue({
      items: [
        actionItem({ itemType: 'CIRCULATION', itemId: 'c-1', title: '回覧板A' }),
        actionItem({ itemType: 'CONFIRMABLE', itemId: '77', title: '確認通知A', scopeType: 'ORGANIZATION', scopeName: '組織B' }),
      ],
      totalCount: 2,
    })
  })
  afterEach(() => {
    wrappers.splice(0).forEach((w) => w.unmount())
  })

  it('AC2-1/2-2: 確認通知の行がアイコン付きで出て、タブのバッジに含まれる', async () => {
    const wrapper = await mountOnActionTab()
    const row = wrapper.get('[data-testid="action-required-item-CONFIRMABLE-77"]')
    expect(row.text()).toContain('確認通知A')
    expect(row.text()).toContain('組織B')
    expect(row.find('i.pi-verified').exists()).toBe(true)
    expect(wrapper.get('[data-testid="widget-notices-tab-action-required"]').text()).toContain('2')
  })

  it('AC2-4: 確認通知の行を押すと /confirmations/{id} へ移り、モーダルは開かない', async () => {
    const wrapper = await mountOnActionTab()
    await wrapper.get('[data-testid="action-required-item-CONFIRMABLE-77"]').trigger('click')
    expect(requests.navigateTo).toHaveBeenCalledWith('/confirmations/77')
    expect(wrapper.find('[data-testid="circulation-modal"]').exists()).toBe(false)
  })

  it('AC2-8: 回覧板の行は従来どおりアイコンとモーダルで扱う', async () => {
    const wrapper = await mountOnActionTab()
    const row = wrapper.get('[data-testid="action-required-item-CIRCULATION-c-1"]')
    expect(row.find('i.pi-clipboard').exists()).toBe(true)
    await row.trigger('click')
    expect(requests.navigateTo).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="circulation-modal"]').exists()).toBe(true)
  })

  it.each([
    ['TEAM', 1],
    ['ORGANIZATION', 3],
  ] as const)('AC-1: %s の回覧は scopeType・scopeId・item を確認モーダルへ渡す', async (scopeType, scopeId) => {
    requests.actions.mockResolvedValue({
      items: [actionItem({ itemId: '100', title: '回覧板A', scopeType, scopeId })],
      totalCount: 1,
    })
    const wrapper = await mountOnActionTab()
    await wrapper.get('[data-testid="action-required-item-CIRCULATION-100"]').trigger('click')

    const modal = wrapper.findComponent({ name: 'CirculationConfirmModal' })
    expect(modal.props('scopeType')).toBe(scopeType)
    expect(modal.props('scopeId')).toBe(String(scopeId))
    expect(modal.props('item')).toMatchObject({ id: '100', title: '回覧板A' })
  })
})
