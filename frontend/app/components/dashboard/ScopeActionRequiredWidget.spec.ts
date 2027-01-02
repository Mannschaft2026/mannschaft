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

  it('AC2-9: ウィジェットの表示中の要対応件数に確認通知を含める（チップのバッジの unread_count とは別物）', async () => {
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

  it('回覧板・アンケート・出席確認が全部 OFF で確認通知も 0 件なら、ウィジェットごと出さない（取得は 1 回だけ）', async () => {
    getActionRequired.mockResolvedValueOnce({
      circulation: { unconfirmedCount: 4, items: [] },
      survey: { unansweredCount: 2, items: [] },
      attendance: { unansweredCount: 3, items: [] },
      confirmable: { unconfirmedCount: 0, items: [] },
      totalActionCount: 9,
    })
    const wrapper = render({ circulation: false, survey: false, attendance: false })
    expect(wrapper.find('section').exists()).toBe(false)
    await (wrapper.vm as unknown as Vm).fetchSummary()
    await flushPromises()
    expect(wrapper.find('section').exists()).toBe(false)
    expect(wrapper.findComponent({ name: 'DashboardEmptyState' }).exists()).toBe(false)
    expect(getActionRequired).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('3 区分が全部 OFF でも、取得に失敗したときはエラーを隠さず出す', async () => {
    getActionRequired.mockRejectedValueOnce(new Error('boom'))
    const errorSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
    const wrapper = render({ circulation: false, survey: false, attendance: false })
    await (wrapper.vm as unknown as Vm).fetchSummary()
    await flushPromises()
    expect(wrapper.find('section').exists()).toBe(true)
    expect(wrapper.findComponent({ name: 'Message' }).exists()).toBe(true)
    errorSpy.mockRestore()
    wrapper.unmount()
  })

  it('3 区分のどれかが ON なら、確認通知が 0 件でも従来どおり空状態を出す', async () => {
    getActionRequired.mockResolvedValueOnce({
      circulation: { unconfirmedCount: 0, items: [] },
      survey: { unansweredCount: 0, items: [] },
      attendance: { unansweredCount: 0, items: [] },
      confirmable: { unconfirmedCount: 0, items: [] },
      totalActionCount: 0,
    })
    const wrapper = render({ circulation: false, survey: true, attendance: false })
    await (wrapper.vm as unknown as Vm).fetchSummary()
    await flushPromises()
    expect(wrapper.findComponent({ name: 'DashboardEmptyState' }).exists()).toBe(true)
    wrapper.unmount()
  })

  it('4 件目以降がある（件数 > 表示項目数）ときは、統合インボックスへの導線を出して /inbox へ移る', async () => {
    getActionRequired.mockResolvedValueOnce({
      ...structuredClone(confirmableOnly),
      confirmable: { unconfirmedCount: 5, items: structuredClone(confirmableOnly.confirmable.items) },
    })
    const wrapper = render({ circulation: true, survey: true, attendance: true })
    await (wrapper.vm as unknown as Vm).fetchSummary()
    await flushPromises()
    await wrapper.get('[data-testid="action-required-confirmable-view-all"]').trigger('click')
    expect(navigateTo).toHaveBeenCalledWith('/inbox')
    wrapper.unmount()
  })

  it('全件が表示項目に収まっているときは、インボックスへの導線を出さない', async () => {
    const wrapper = render({ circulation: true, survey: true, attendance: true })
    await (wrapper.vm as unknown as Vm).fetchSummary()
    await flushPromises()
    expect(wrapper.find('[data-testid="action-required-confirmable-view-all"]').exists()).toBe(false)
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

/** CMP-261228-2324: パネルの「要対応」から開く回覧の確認モーダルへ渡す値（slug をそのまま渡す）。 */
describe('ScopeActionRequiredWidget 回覧の確認モーダル', () => {
  it.each([
    ['TEAM', 'team-a'],
    ['ORGANIZATION', 'org-a'],
  ])('AC-1: %s の回覧は scopeType・slug の scopeId・item を確認モーダルへ渡す', async (scopeType, scopeId) => {
    const item = { id: 'c', title: '回覧', circulatedAt: '', deadline: null }
    getActionRequired.mockReset().mockResolvedValue({
      circulation: { unconfirmedCount: 1, items: [item] },
      survey: { unansweredCount: 0, items: [] },
      attendance: { unansweredCount: 0, items: [] },
      confirmable: { unconfirmedCount: 0, items: [] },
      totalActionCount: 1,
    })
    const wrapper = render({ circulation: true, survey: true, attendance: true })
    await wrapper.setProps({ scopeType: scopeType as 'TEAM', scopeId })
    await (wrapper.vm as unknown as { fetchSummary: () => Promise<void> }).fetchSummary()
    await flushPromises()
    await wrapper.get('[data-testid="action-required-circulation-c"]').trigger('click')

    const modal = wrapper.findComponent({ name: 'CirculationConfirmModal' })
    expect(modal.props('scopeType')).toBe(scopeType)
    expect(modal.props('scopeId')).toBe(scopeId)
    expect(modal.props('item')).toMatchObject({ id: 'c', title: '回覧' })
    wrapper.unmount()
  })
})
