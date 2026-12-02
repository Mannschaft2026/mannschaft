// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import Widget from './ScopeActionRequiredWidget.vue'

const { getActionRequired, navigateTo } = vi.hoisted(() => ({ getActionRequired: vi.fn(), navigateTo: vi.fn() }))
vi.mock('~/composables/useScopeTabApi', () => ({ useScopeTabApi: () => ({ getActionRequired }) }))
mockNuxtImport('navigateTo', () => navigateTo)

function render(sections: { circulation: boolean; survey: boolean; attendance: boolean; confirmable?: boolean }) {
  return mount(Widget, {
    props: { scopeType: 'TEAM', scopeId: 'team-a', sections },
    global: {
      mocks: {
        $t: (key: string, values?: { count?: number }) =>
          key + (values?.count === undefined ? '' : ':' + values.count),
      },
      stubs: {
        SectionCard: { template: '<section><slot /></section>' },
        DashboardEmptyState: true,
        Message: true,
        CirculationConfirmModal: true,
        SurveyAnswerModal: true,
        AttendanceQuickModal: true,
      },
    },
  })
}

describe('ScopeActionRequiredWidget 区分表示', () => {
  beforeEach(() => {
    getActionRequired.mockReset().mockResolvedValue({
      circulation: {
        unconfirmedCount: 4,
        items: [{ id: 'c', title: '回覧', circulatedAt: '', deadline: null }],
      },
      survey: { unansweredCount: 2, items: [{ id: 5, title: '調査', deadline: null }] },
      attendance: {
        unansweredCount: 3,
        items: [{ scheduleId: 8, eventTitle: '予定', startsAt: '' }],
      },
      confirmable: { unconfirmedCount: 0, items: [] },
      totalActionCount: 9,
    })
  })

  it('可視区分だけ件数とリンクを出す', async () => {
    const wrapper = render({ circulation: false, survey: true, attendance: false })
    await (wrapper.vm as unknown as { fetchSummary: () => Promise<void> }).fetchSummary()
    await flushPromises()
    expect(wrapper.text()).toContain('unanswered:2')
    expect(wrapper.text()).not.toContain('unconfirmed:4')
    expect(wrapper.find('[data-testid="action-required-circulation-c"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="action-required-survey-5"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="action-required-attendance-8"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('隠れた区分に件数が残っていても可視区分が0なら空状態にする', async () => {
    getActionRequired.mockResolvedValueOnce({
      circulation: { unconfirmedCount: 4, items: [] },
      survey: { unansweredCount: 0, items: [] },
      attendance: { unansweredCount: 3, items: [] },
      confirmable: { unconfirmedCount: 0, items: [] },
      totalActionCount: 7,
    })
    const wrapper = render({ circulation: false, survey: true, attendance: false })
    await (wrapper.vm as unknown as { fetchSummary: () => Promise<void> }).fetchSummary()
    await flushPromises()
    expect(wrapper.findComponent({ name: 'DashboardEmptyState' }).exists()).toBe(true)
    wrapper.unmount()
  })
})

/**
 * 試練: チーム／組織パネルの「要対応」に確認通知の区分を足す（CMP-261002-1602 PR2・AC2-3/2-4/2-9）。
 * 確認通知はモジュールの表示設定に依らない（sections.confirmable 未指定は表示）。
 */
describe('ScopeActionRequiredWidget 確認通知の区分', () => {
  type Vm = { fetchSummary: () => Promise<void>; visibleActionCount: number }
  const confirmableOnly = {
    circulation: { unconfirmedCount: 0, items: [] },
    survey: { unansweredCount: 0, items: [] },
    attendance: { unansweredCount: 0, items: [] },
    confirmable: {
      unconfirmedCount: 2,
      items: [
        { id: 55, title: '確認通知A', priority: 'URGENT', deadlineAt: '2026-12-10T09:00:00+09:00', createdAt: '2026-12-01T09:00:00+09:00' },
        { id: 56, title: '確認通知B', priority: 'NORMAL', deadlineAt: null, createdAt: '2026-12-01T10:00:00+09:00' },
      ],
    },
    totalActionCount: 2,
  }

  beforeEach(() => {
    navigateTo.mockReset()
    getActionRequired.mockReset().mockResolvedValue(structuredClone(confirmableOnly))
  })

  it('AC2-3/2-9: 確認通知しかないスコープでも空にせず、区分・件数・項目を出す', async () => {
    const wrapper = render({ circulation: true, survey: true, attendance: true })
    await (wrapper.vm as unknown as Vm).fetchSummary()
    await flushPromises()
    expect(wrapper.findComponent({ name: 'DashboardEmptyState' }).exists()).toBe(false)
    expect(wrapper.text()).toContain('swipeWidgets.actionRequired.confirmable')
    expect(wrapper.text()).toContain('unconfirmed:2')
    expect(wrapper.find('[data-testid="action-required-confirmable-55"]').text()).toContain('確認通知A')
    expect(wrapper.find('[data-testid="action-required-confirmable-56"]').exists()).toBe(true)
    expect(wrapper.find('i.pi-verified').exists()).toBe(true)
    wrapper.unmount()
  })

  it('AC2-9: バッジの件数（表示中の要対応件数）に確認通知を含める', async () => {
    getActionRequired.mockResolvedValueOnce({
      ...structuredClone(confirmableOnly),
      survey: { unansweredCount: 3, items: [] },
      totalActionCount: 5,
    })
    const wrapper = render({ circulation: true, survey: true, attendance: true })
    await (wrapper.vm as unknown as Vm).fetchSummary()
    await flushPromises()
    expect((wrapper.vm as unknown as Vm).visibleActionCount).toBe(5)
    wrapper.unmount()
  })

  it('AC2-3: 回覧板・アンケート・出席確認の表示が全部 OFF でも確認通知は出る', async () => {
    const wrapper = render({ circulation: false, survey: false, attendance: false })
    await (wrapper.vm as unknown as Vm).fetchSummary()
    await flushPromises()
    expect(wrapper.findComponent({ name: 'DashboardEmptyState' }).exists()).toBe(false)
    expect(wrapper.find('[data-testid="action-required-confirmable-55"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('AC2-4: 確認通知の項目を押すと /confirmations/{id} へ移る', async () => {
    const wrapper = render({ circulation: true, survey: true, attendance: true })
    await (wrapper.vm as unknown as Vm).fetchSummary()
    await flushPromises()
    await wrapper.get('[data-testid="action-required-confirmable-55"]').trigger('click')
    expect(navigateTo).toHaveBeenCalledWith('/confirmations/55')
    wrapper.unmount()
  })

  it('確認通知が0件なら確認通知の区分は出さない（既存3種類の表示を崩さない）', async () => {
    getActionRequired.mockResolvedValueOnce({
      circulation: { unconfirmedCount: 1, items: [{ id: 'c', title: '回覧', circulatedAt: '', deadline: null }] },
      survey: { unansweredCount: 0, items: [] },
      attendance: { unansweredCount: 0, items: [] },
      confirmable: { unconfirmedCount: 0, items: [] },
      totalActionCount: 1,
    })
    const wrapper = render({ circulation: true, survey: true, attendance: true })
    await (wrapper.vm as unknown as Vm).fetchSummary()
    await flushPromises()
    expect(wrapper.text()).not.toContain('swipeWidgets.actionRequired.confirmable')
    expect(wrapper.find('[data-testid="action-required-circulation-c"]').exists()).toBe(true)
    wrapper.unmount()
  })
})
