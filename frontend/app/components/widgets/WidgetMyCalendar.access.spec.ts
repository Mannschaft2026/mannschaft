import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockComponent, mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { defineComponent, h, ref } from 'vue'
import WidgetMyCalendar from './WidgetMyCalendar.vue'
import { useAuthStore } from '~/stores/useAuthStore'

/**
 * CMP-261230-0440 AC-7 / AC-8 / AC-12: ダッシュボードのマイカレンダーの予定詳細のボタン。
 * 以前は `:can-edit="true"` 固定で、権限の無い MEMBER にも編集・削除・受付の開閉が出ていた。
 */

mockNuxtImport('useExtendedScopeOpen', () => () => ({ value: true }))
mockNuxtImport('useRouteAvailability', () => () => ({
  isRouteAvailable: () => true,
  filterAvailable: <T>(items: readonly T[]) => [...items],
}))

const state = {
  currentYear: ref(2026), currentMonth: ref(8), loading: ref(false), calendarLoading: ref(false), loadError: ref(false),
  filteredEvents: ref([]), extendedEvents: ref<unknown[]>([]), allScopeOptions: ref([]),
  selectedScopes: ref([]), multiSelectScopes: ref([]),
  loadEvents: vi.fn(), refresh: vi.fn(), initialize: vi.fn().mockResolvedValue(true),
  onPrevMonth: vi.fn(), onNextMonth: vi.fn(), toggleScope: vi.fn(),
}
vi.mock('~/composables/useMyCalendarData', () => ({ useMyCalendarData: () => state, FILTER_OVERFLOW: 5 }))
const api = { getMyScheduleDetail: vi.fn(), getSchedule: vi.fn(), deletePersonalSchedule: vi.fn() }
vi.mock('~/composables/useScheduleApi', () => ({ useScheduleApi: () => api }))
const notificationMock = { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }
vi.mock('~/composables/useNotification', () => ({ useNotification: () => notificationMock }))
const apiMock = vi.fn()
mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('navigateTo', () => vi.fn())

// 親が渡す props を検証するため、Nuxt の async import 先を同じ props/emits の stub へ固定する。
mockComponent('EventDetailPanel', {
  name: 'EventDetailPanel',
  props: {
    event: Object, scopeType: String, scopeId: String,
    canEdit: Boolean, canManageSchedule: Boolean, canDelete: Boolean, canManageCommentSettings: Boolean, deleting: Boolean,
  },
  emits: ['edit', 'delete', 'responded'],
  template: '<div />',
})
const DialogSlotStub = defineComponent({
  name: 'Dialog',
  props: { visible: Boolean, header: String },
  setup(props, { slots }) {
    return () => props.visible ? h('section', slots.default?.()) : null
  },
})
const stubs = {
  CalendarGrid: true,
  LazyCalendarGrid: { name: 'CalendarGrid', props: ['events'], emits: ['eventClick'], template: '<div />' },
  LazyScheduleDayDialog: true,
  LazyScheduleEventForm: true,
  Dialog: DialogSlotStub,
}

const NONE = { canEdit: false, canManageSchedule: false, canDelete: false, canManageCommentSettings: false }
const ALL = { canEdit: true, canManageSchedule: true, canDelete: true, canManageCommentSettings: true }

function teamDetail(createdBy: number | null) {
  return {
    data: {
      id: 5,
      content: { title: 'チーム予定', eventType: 'SCHEDULE', status: 'PUBLISHED' },
      time: { startAt: '2026-08-06T10:00:00', endAt: '2026-08-06T11:00:00', allDay: false },
      audit: { createdByDisplayName: '作成者' },
      createdBy,
    },
  }
}

async function openEvent(id: number, isPersonal: boolean): Promise<VueWrapper> {
  const wrapper = await mountSuspended(WidgetMyCalendar, { global: { stubs } })
  await flushPromises()
  wrapper.findComponent({ name: 'CalendarGrid' }).vm.$emit('eventClick', id, isPersonal)
  await flushPromises()
  return wrapper
}

function flags(wrapper: VueWrapper) {
  const panel = wrapper.findComponent({ name: 'EventDetailPanel' })
  expect(panel.exists()).toBe(true)
  return {
    canEdit: panel.props('canEdit'),
    canManageSchedule: panel.props('canManageSchedule'),
    canDelete: panel.props('canDelete'),
    canManageCommentSettings: panel.props('canManageCommentSettings'),
  }
}

beforeEach(() => {
  vi.clearAllMocks()
  useAuthStore().user = { id: 10, email: 'me@example.com', fullName: '自分', profileImageUrl: null }
  state.extendedEvents.value = [{
    id: 5, uniqueKey: 'TEAM:5', title: 'チーム予定', startAt: '2026-08-06T10:00:00', endAt: '2026-08-06T11:00:00',
    allDay: false, isPersonal: false, color: null, scopeType: 'TEAM', scopeId: '1', scopeRouteId: 't1', scopeName: 'チームA',
  }]
  api.getSchedule.mockResolvedValue(teamDetail(20))
  api.getMyScheduleDetail.mockResolvedValue({
    data: { id: 7, content: { title: '個人', description: null }, time: { startAt: '2026-08-06T10:00:00', endAt: '2026-08-06T11:00:00', allDay: false }, status: { status: 'PUBLISHED' }, audit: { createdByDisplayName: null } },
  })
})

describe('ダッシュボードのマイカレンダーの予定詳細のボタン（CMP-261230-0440 AC-7 / AC-8）', () => {
  it('権限の無い MEMBER のチーム予定には出さない', async () => {
    apiMock.mockResolvedValue({ data: { roleName: 'MEMBER', permissions: [] } })
    const wrapper = await openEvent(5, false)
    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/t1/me/permissions')
    expect(flags(wrapper)).toEqual(NONE)
  })

  it('チームの ADMIN には全部出す', async () => {
    apiMock.mockResolvedValue({ data: { roleName: 'ADMIN', permissions: [] } })
    const wrapper = await openEvent(5, false)
    expect(flags(wrapper)).toEqual(ALL)
  })

  it('権限の取得に失敗したら出さない', async () => {
    apiMock.mockRejectedValue(Object.assign(new Error('HTTP 500'), { statusCode: 500 }))
    const wrapper = await openEvent(5, false)
    expect(flags(wrapper)).toEqual(NONE)
  })

  it('個人予定は全部出す', async () => {
    const wrapper = await openEvent(7, true)
    expect(flags(wrapper)).toEqual(ALL)
  })
})

describe('ダッシュボードのマイカレンダー: 個人予定の削除が拒否されたとき（CMP-261230-0440 AC-12）', () => {
  it('エラーのトーストを出す', async () => {
    api.deletePersonalSchedule.mockRejectedValue(Object.assign(new Error('HTTP 404'), {
      statusCode: 404,
      data: { error: { code: 'SCHEDULE_001', message: '予定が見つかりません' } },
    }))
    const wrapper = await openEvent(7, true)
    wrapper.findComponent({ name: 'EventDetailPanel' }).vm.$emit('delete')
    await flushPromises()
    expect(api.deletePersonalSchedule).toHaveBeenCalledWith(7)
    expect(notificationMock.error).toHaveBeenCalled()
  })
})

describe('ダッシュボードのマイカレンダー: 個人予定の削除の送信中の再押下（CMP-261230-0440 AC-13）', () => {
  it('応答待ちに再度押しても DELETE は1回で、失敗トーストを出さない', async () => {
    let resolve!: (value: unknown) => void
    api.deletePersonalSchedule
      .mockReturnValueOnce(new Promise((res) => { resolve = res }))
      .mockRejectedValue(Object.assign(new Error('HTTP 404'), { statusCode: 404 }))
    const wrapper = await openEvent(7, true)
    const panel = wrapper.findComponent({ name: 'EventDetailPanel' })

    panel.vm.$emit('delete')
    await flushPromises()
    expect(panel.props('deleting')).toBe(true)
    panel.vm.$emit('delete')
    await flushPromises()
    resolve({})
    await flushPromises()

    expect(api.deletePersonalSchedule).toHaveBeenCalledTimes(1)
    expect(notificationMock.error).not.toHaveBeenCalled()
  })

  it('削除に失敗した後は、もう一度削除できる', async () => {
    api.deletePersonalSchedule
      .mockRejectedValueOnce(Object.assign(new Error('HTTP 500'), { statusCode: 500 }))
      .mockResolvedValue({})
    const wrapper = await openEvent(7, true)
    const panel = wrapper.findComponent({ name: 'EventDetailPanel' })

    panel.vm.$emit('delete')
    await flushPromises()
    expect(panel.props('deleting')).toBe(false)
    panel.vm.$emit('delete')
    await flushPromises()

    expect(api.deletePersonalSchedule).toHaveBeenCalledTimes(2)
  })
})
