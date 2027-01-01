// @vitest-environment nuxt
/**
 * 試練: 司令塔「今やること」に確認通知（CONFIRMABLE）の区分を足す（CMP-261002-1602 PR2）。
 *
 * - AC2-1/2-2: チーム・組織の確認通知が行として出て、内訳チップにも件数が出る
 * - AC2-4: 押すと /confirmations/{id} へ移る（モーダルは開かない）
 * - AC2-8: 既存の回覧板は従来どおりモーダルで開き、ページ遷移しない
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import WidgetCommandCenter from '~/components/widgets/WidgetCommandCenter.vue'
import type { PersonalActionItem } from '~/composables/usePersonalActionRequired'

const mocks = vi.hoisted(() => ({
  fetchActionRequired: vi.fn(),
  getDashboardTodoSummary: vi.fn(),
  fetchAdminActionRequired: vi.fn(),
  navigateTo: vi.fn(),
}))

mockNuxtImport('usePersonalActionRequired', () => () => ({ fetchActionRequired: mocks.fetchActionRequired }))
mockNuxtImport('useDashboardApi', () => () => ({
  getDashboardTodoSummary: mocks.getDashboardTodoSummary,
  toggleTodoComplete: vi.fn(),
}))
mockNuxtImport('usePersonalAdminActionRequired', () => () => ({ fetchAdminActionRequired: mocks.fetchAdminActionRequired }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn(), capture: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('navigateTo', () => mocks.navigateTo)
mockNuxtImport('useI18n', () => () => ({ t: (key: string, values?: { count?: number }) => key + (values?.count === undefined ? '' : ':' + values.count) }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: { value: 'Asia/Tokyo' }, formatDate: (v: string | null) => v ?? '' }))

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

async function render() {
  const wrapper = mount(WidgetCommandCenter, {
    global: {
      mocks: { $t: (key: string, values?: { count?: number }) => key + (values?.count === undefined ? '' : ':' + values.count) },
      stubs: {
        SectionCard: { template: '<section><slot /></section>' },
        Skeleton: true,
        Message: { template: '<div role="alert"><slot /></div>' },
        Checkbox: true,
        DashboardEmptyState: { props: ['message'], template: '<p data-testid="empty">{{ message }}</p>' },
        CirculationConfirmModal: { name: 'CirculationConfirmModal', props: ['visible', 'item', 'scopeType', 'scopeId'], template: '<div data-testid="circulation-modal" />' },
        SurveyAnswerModal: true,
        AttendanceQuickModal: true,
      },
    },
  })
  wrappers.push(wrapper)
  await (wrapper.vm as unknown as { load: () => Promise<void> }).load()
  await flushPromises()
  return wrapper
}

describe('WidgetCommandCenter 確認通知の区分', () => {
  beforeEach(() => {
    mocks.navigateTo.mockReset()
    mocks.fetchActionRequired.mockReset().mockResolvedValue({
      items: [
        actionItem({ itemType: 'CIRCULATION', itemId: 'c-1', title: '回覧板A' }),
        actionItem({ itemType: 'CONFIRMABLE', itemId: '77', title: '確認通知A', scopeType: 'ORGANIZATION', scopeName: '組織B' }),
      ],
      totalCount: 2,
    })
    mocks.getDashboardTodoSummary.mockReset().mockResolvedValue({ data: { items: [], overdue_count: 0, total_incomplete: 0 } })
    mocks.fetchAdminActionRequired.mockReset().mockResolvedValue({ items: [], totalPending: 0 })
  })
  afterEach(() => {
    wrappers.splice(0).forEach((w) => w.unmount())
  })

  it('AC2-1/2-2: 確認通知の行とアイコン・内訳チップが出る', async () => {
    const wrapper = await render()
    const row = wrapper.get('[data-testid="command-center-item-CONFIRMABLE-77-ORGANIZATION-1"]')
    expect(row.text()).toContain('確認通知A')
    expect(row.text()).toContain('組織B')
    expect(row.find('i.pi-verified').exists()).toBe(true)
    const chip = wrapper.get('[data-testid="command-center-chip-confirmable"]')
    expect(chip.text()).toContain('1')
    expect(wrapper.get('[data-testid="command-center-total"]').text()).toContain(':2')
  })

  it('AC2-4: 確認通知の行を押すと /confirmations/{id} へ移り、モーダルは開かない', async () => {
    const wrapper = await render()
    await wrapper.get('[data-testid="command-center-item-CONFIRMABLE-77-ORGANIZATION-1"] button').trigger('click')
    expect(mocks.navigateTo).toHaveBeenCalledWith('/confirmations/77')
    expect(wrapper.find('[data-testid="circulation-modal"]').exists()).toBe(false)
  })

  it('AC2-8: 回覧板の行は従来どおりモーダルで開き、ページ遷移しない', async () => {
    const wrapper = await render()
    await wrapper.get('[data-testid="command-center-item-CIRCULATION-c-1-TEAM-1"] button').trigger('click')
    expect(mocks.navigateTo).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="circulation-modal"]').exists()).toBe(true)
  })

  it.each([
    ['TEAM', 1],
    ['ORGANIZATION', 3],
  ] as const)('AC-1: %s の回覧は scopeType・scopeId・item を確認モーダルへ渡す', async (scopeType, scopeId) => {
    mocks.fetchActionRequired.mockResolvedValue({
      items: [actionItem({ itemId: '100', title: '回覧板A', scopeType, scopeId })],
      totalCount: 1,
    })
    const wrapper = await render()
    await wrapper.get(`[data-testid="command-center-item-CIRCULATION-100-${scopeType}-${scopeId}"] button`).trigger('click')

    const modal = wrapper.findComponent({ name: 'CirculationConfirmModal' })
    expect(modal.props('scopeType')).toBe(scopeType)
    expect(modal.props('scopeId')).toBe(String(scopeId))
    expect(modal.props('item')).toMatchObject({ id: '100', title: '回覧板A' })
  })
})
