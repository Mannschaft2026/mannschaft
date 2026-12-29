import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { useEventDelegationApi } from '~/composables/useEventDelegationApi'
import type { EventDelegationResponse } from '~/types/event'
import EventDetail from './EventDetail.vue'

const { fetchDelegations } = vi.hoisted(() => ({
  fetchDelegations: vi.fn<ReturnType<typeof useEventDelegationApi>['fetchDelegations']>(),
}))
mockNuxtImport('useEventDelegationApi', () => () => ({ fetchDelegations }))
mockNuxtImport('useEventDetail', () => () => ({
  event: ref({ id: 9, meta: { status: 'PUBLISHED' }, registration: { attendanceMode: 'NONE' } }),
  loading: ref(false),
  init: vi.fn(),
}))
mockNuxtImport('useDismissal', () => () => ({ status: ref(null), loadStatus: vi.fn() }))
mockNuxtImport('useEventChatChannel', () => () => ({
  getEventChannel: vi.fn().mockResolvedValue(null),
}))
mockNuxtImport('useRouteAvailability', () => () => ({ isRouteAvailable: () => false }))

const item: EventDelegationResponse = {
  id: '01912345-1234-7000-8000-000000000001',
  eventId: 9,
  delegatorId: 1,
  delegatorName: '委任者A',
  delegateId: 2,
  delegateName: '代理人B',
  status: 'ACCEPTED',
  reason: null,
  proxyVoteSessionId: null,
  proxyDelegationId: null,
  reviewedAt: null,
  createdAt: '2026-11-22T00:00:00Z',
}

const send = vi.fn()
async function mountDetail(canEdit = true) {
  // 代理出席タブを選択する前の初期描画でも、バッジの描画例外は自動報告の対象になる。
  const report = useErrorReport()
  const errorHandler = vi.fn((error: unknown) => report.capture(error))
  const wrapper = await mountSuspended(EventDetail, {
    props: { scopeType: 'team', scopeId: 'fc', eventId: 9, canEdit },
    global: {
      config: { errorHandler },
      stubs: {
        AdvanceNoticeList: true,
        DismissalDialog: true,
        EventActionButtons: true,
        EventRegistrationTable: true,
        EventCheckinTable: true,
        EventTimetableTable: true,
        EventForm: true,
      },
    },
  })
  await flushPromises()
  expect(send).not.toHaveBeenCalledWith(
    expect.stringContaining('/api/v1/error-reports'),
    expect.anything(),
  )
  expect(errorHandler).not.toHaveBeenCalled()
  return wrapper
}

describe('イベント詳細の代理出席（CMP-261123-1822）', () => {
  beforeEach(() => {
    fetchDelegations.mockReset()
    vi.stubGlobal('$fetch', send.mockReset().mockResolvedValue({}))
  })
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('先頭ページの委任者・代理人・状態を表示し、総件数に従って次ページを取得する', async () => {
    fetchDelegations
      .mockResolvedValueOnce({ data: { delegations: [item], total: 21, page: 0, size: 20 } })
      .mockResolvedValueOnce({
        data: { delegations: [{ ...item, delegateName: '代理人C' }], total: 21, page: 1, size: 20 },
      })
    const wrapper = await mountDetail()
    expect(fetchDelegations).toHaveBeenCalledWith(9, 0, 20)
    expect(wrapper.text()).toContain(item.delegatorName)
    expect(wrapper.text()).toContain(item.delegateName)
    expect(wrapper.text()).toContain(useNuxtApp().$i18n.t('proxy.delegation.status.accepted'))
    const paginator = wrapper.getComponent({ name: 'Paginator' })
    expect(paginator.props('totalRecords')).toBe(21)
    expect(paginator.props('first')).toBe(0)
    paginator.vm.$emit('page', { page: 1 })
    await flushPromises()
    expect(fetchDelegations).toHaveBeenLastCalledWith(9, 1, 20)
    expect(wrapper.getComponent({ name: 'Paginator' }).props('first')).toBe(20)
    expect(wrapper.text()).toContain('代理人C')
    expect(wrapper.text()).not.toContain(item.delegateName)
  })

  it('0件なら空表示になり、ページ情報を行として描画しない', async () => {
    fetchDelegations.mockResolvedValue({ data: { delegations: [], total: 0, page: 0, size: 20 } })
    const wrapper = await mountDetail()
    expect(wrapper.text()).toContain(useNuxtApp().$i18n.t('proxy.delegation.admin.empty'))
    expect(wrapper.findComponent({ name: 'Paginator' }).exists()).toBe(false)
  })

  it('初回の通信失敗では空表示や自動報告にせず再試行を案内する', async () => {
    fetchDelegations.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    const wrapper = await mountDetail()
    expect(wrapper.find('[data-testid="load-error-state-retry"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain(useNuxtApp().$i18n.t('proxy.delegation.admin.empty'))
  })

  it('改ページに失敗したら前の行を消し、再試行で失敗したページを表示する', async () => {
    fetchDelegations
      .mockResolvedValueOnce({ data: { delegations: [item], total: 21, page: 0, size: 20 } })
      .mockRejectedValueOnce(new TypeError('Failed to fetch'))
      .mockResolvedValueOnce({
        data: { delegations: [{ ...item, delegateName: '代理人C' }], total: 21, page: 1, size: 20 },
      })
    const wrapper = await mountDetail()
    wrapper.getComponent({ name: 'Paginator' }).vm.$emit('page', { page: 1 })
    await flushPromises()
    expect(wrapper.text()).not.toContain(item.delegateName)
    expect(wrapper.text()).not.toContain(useNuxtApp().$i18n.t('proxy.delegation.admin.empty'))
    expect(wrapper.findComponent({ name: 'Paginator' }).exists()).toBe(false)

    await wrapper.get('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(fetchDelegations).toHaveBeenCalledTimes(3)
    expect(fetchDelegations).toHaveBeenLastCalledWith(9, 1, 20)
    expect(wrapper.getComponent({ name: 'Paginator' }).props('first')).toBe(20)
    expect(wrapper.text()).toContain('代理人C')
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(false)
  })

  it('編集権限がなければ一覧を取得しない', async () => {
    await mountDetail(false)
    expect(fetchDelegations).not.toHaveBeenCalled()
  })
})
