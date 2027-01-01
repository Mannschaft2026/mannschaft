import { defineComponent, h } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import CalendarPage from '~/pages/calendar.vue'
import { useAuthStore } from '~/stores/useAuthStore'

/**
 * CMP-261230-0440 AC-7 / AC-8 / AC-12: マイカレンダー（/calendar）の予定詳細のボタン。
 *
 * 以前は予定詳細パネルへ `:can-edit="true"` を固定で渡しており、権限の無い MEMBER にも
 * 編集・削除・コメント欄の受付の開閉が出ていた（押すと BE が 403 で拒否し、何も表示されなかった）。
 *
 * - AC-7: チーム・組織の予定は、予定の scopeType/scopeId ごとに取得した権限で判定する。個人予定は全部出す。
 * - AC-8: 権限の取得中・取得失敗はボタンを出さない。別の予定に切り替えたら前の予定の権限を使わない。
 * - AC-12: 削除が BE に拒否されたらエラーのトーストを出す。
 *
 * 権限は /me/permissions（useApi）の応答、作成者は詳細 GET の createdBy で与える。
 */

const ME = 10
const OTHER = 20

const scheduleApiMock = {
  listPersonalSchedules: vi.fn(),
  getCalendarRange: vi.fn(),
  getMyScheduleDetail: vi.fn(),
  getSchedule: vi.fn(),
  deleteSchedule: vi.fn(),
  deletePersonalSchedule: vi.fn(),
  getMyCalendarLayers: vi.fn(),
  updateMyCalendarLayer: vi.fn(),
}
const ganttApiMock = { getMyCalendarTodos: vi.fn(), getPersonalGanttTodos: vi.fn(), getGanttTodos: vi.fn() }
const notificationMock = { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }
vi.mock('~/composables/useScheduleApi', () => ({ useScheduleApi: () => scheduleApiMock }))
vi.mock('~/composables/useTodoGantt', () => ({ useTodoGantt: () => ganttApiMock }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => notificationMock }))

mockNuxtImport('useExtendedScopeOpen', () => () => ({ value: true }))
const apiMock = vi.fn()
mockNuxtImport('useApi', () => () => apiMock)

const teamStoreStub = { myTeams: [] as unknown[], fetchMyTeams: vi.fn() }
const orgStoreStub = { myOrganizations: [] as unknown[], fetchMyOrganizations: vi.fn() }
mockNuxtImport('useTeamStore', () => () => teamStoreStub)
mockNuxtImport('useOrganizationStore', () => () => orgStoreStub)

const openTarget = vi.hoisted(() => ({ value: { id: 5, isPersonal: false } }))

const MobileListOpenStub = defineComponent({
  name: 'ScheduleMobileListView',
  emits: ['open'],
  setup(_props, { emit }) {
    return () => h('button', { 'data-testid': 'open-mobile-event', onClick: () => emit('open', { ...openTarget.value }) }, 'open')
  },
})
const DialogSlotStub = defineComponent({
  name: 'Dialog',
  props: { visible: Boolean, header: String },
  setup(props, { slots }) {
    return () => props.visible ? h('section', slots.default?.()) : null
  },
})

const layers = [
  { scopeType: 'PERSONAL', scopeId: 0, scopeName: '個人', scopeNameKey: 'schedule.calendar.layer.personal', scopeIconUrl: null, color: '#059669', colorSource: 'LAYER_AUTO', hidden: false },
  { scopeType: 'TEAM', scopeId: 1, scopeName: 'チームA', scopeNameKey: null, scopeIconUrl: null, color: '#2563eb', colorSource: 'LAYER_AUTO', hidden: false },
  { scopeType: 'ORGANIZATION', scopeId: 2, scopeName: '組織B', scopeNameKey: null, scopeIconUrl: null, color: '#dc2626', colorSource: 'LAYER_AUTO', hidden: false },
]

function entry(id: number, scopeType: 'TEAM' | 'ORGANIZATION', scopeId: string, scopeSlug: string) {
  return {
    id,
    scheduleId: id,
    content: { title: `予定${id}`, eventType: 'SCHEDULE', status: 'PUBLISHED' },
    time: { startAt: '2026-07-10T10:00:00+09:00', endAt: '2026-07-10T11:00:00+09:00', allDay: false },
    scope: { scopeType, scopeId, scopeSlug, scopeName: scopeSlug, scopeIconUrl: null },
    myAttendanceStatus: 'UNDECIDED',
  }
}

function detail(id: number, createdBy: number | null) {
  return {
    data: {
      id,
      content: { title: `予定${id}`, eventType: 'SCHEDULE', status: 'PUBLISHED' },
      time: { startAt: '2026-07-10T10:00:00+09:00', endAt: '2026-07-10T11:00:00+09:00', allDay: false },
      audit: { createdByDisplayName: '作成者' },
      createdBy,
    },
  }
}

const permissions = (roleName: string, perms: string[] = []) => ({ data: { roleName, permissions: perms } })

/** スコープ（URL）ごとの /me/permissions の応答。未指定は失敗。 */
let permissionsByUrl: Record<string, () => Promise<unknown>> = {}

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((res) => { resolve = res })
  return { resolve, promise }
}

async function mountPage(): Promise<VueWrapper> {
  const wrapper = await mountSuspended(CalendarPage, {
    global: {
      stubs: {
        CalendarGrid: true,
        CalendarWeekGrid: true,
        Select: true,
        Button: true,
        DashboardWidgetCard: true,
        SectionCard: true,
        DashboardEmptyState: true,
        Message: true,
        Skeleton: true,
        ProgressSpinner: true,
        MultiSelect: true,
        ScheduleEventForm: true,
        EventDetailPanel: true,
        CalendarGuideModal: true,
        TodoGanttView: true,
        ScheduleMobileListView: MobileListOpenStub,
        Dialog: DialogSlotStub,
      },
    },
  })
  await flushPromises()
  return wrapper
}

async function openEvent(wrapper: VueWrapper, target: { id: number; isPersonal: boolean }) {
  openTarget.value = target
  await wrapper.get('[data-testid="open-mobile-event"]').trigger('click')
  await flushPromises()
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

const NONE = { canEdit: false, canManageSchedule: false, canDelete: false, canManageCommentSettings: false }
const ALL = { canEdit: true, canManageSchedule: true, canDelete: true, canManageCommentSettings: true }

beforeEach(() => {
  localStorage.clear()
  useAuthStore().user = { id: ME, email: 'me@example.com', fullName: '自分', profileImageUrl: null }
  vi.stubGlobal('matchMedia', vi.fn().mockReturnValue({ matches: true, addEventListener: vi.fn(), removeEventListener: vi.fn() }))
  scheduleApiMock.listPersonalSchedules.mockReset().mockResolvedValue({ data: [] })
  scheduleApiMock.getCalendarRange.mockReset().mockResolvedValue({
    data: [entry(5, 'TEAM', '1', 't1'), entry(6, 'ORGANIZATION', '2', 'o1')],
  })
  scheduleApiMock.getMyCalendarLayers.mockReset().mockResolvedValue({ data: layers })
  scheduleApiMock.getSchedule.mockReset().mockImplementation((_st: string, _sid: string, id: number) => Promise.resolve(detail(id, OTHER)))
  scheduleApiMock.getMyScheduleDetail.mockReset()
  scheduleApiMock.deleteSchedule.mockReset()
  scheduleApiMock.deletePersonalSchedule.mockReset()
  ganttApiMock.getMyCalendarTodos.mockReset().mockResolvedValue({ data: [] })
  teamStoreStub.myTeams = [{ id: 1, slug: 't1', name: 'チームA', nickname1: null, iconUrl: null, role: 'MEMBER', template: 'default', memberCount: 1 }]
  teamStoreStub.fetchMyTeams.mockReset().mockResolvedValue(undefined)
  orgStoreStub.myOrganizations = [{ id: 2, slug: 'o1', name: '組織B' }]
  orgStoreStub.fetchMyOrganizations.mockReset().mockResolvedValue(undefined)
  Object.values(notificationMock).forEach(fn => fn.mockReset())
  permissionsByUrl = {}
  apiMock.mockReset().mockImplementation((url: string) => {
    const respond = permissionsByUrl[url]
    if (respond) return respond()
    if (url.endsWith('/me/permissions')) return Promise.reject(Object.assign(new Error('HTTP 500'), { statusCode: 500 }))
    return Promise.resolve({ data: {} })
  })
})

describe('マイカレンダーの予定詳細のボタン（CMP-261230-0440 AC-7）', () => {
  it('権限の無い MEMBER のチーム予定には、編集・削除・受付の開閉を出さない', async () => {
    permissionsByUrl['/api/v1/teams/t1/me/permissions'] = () => Promise.resolve(permissions('MEMBER'))
    const wrapper = await mountPage()
    await openEvent(wrapper, { id: 5, isPersonal: false })
    expect(flags(wrapper)).toEqual(NONE)
  }, 60000)

  it('チームの ADMIN には全部出す', async () => {
    permissionsByUrl['/api/v1/teams/t1/me/permissions'] = () => Promise.resolve(permissions('ADMIN'))
    const wrapper = await mountPage()
    await openEvent(wrapper, { id: 5, isPersonal: false })
    expect(flags(wrapper)).toEqual(ALL)
  }, 60000)

  it('組織の予定は組織の権限で判定する（組織の DEPUTY_ADMIN は受付の開閉なし）', async () => {
    permissionsByUrl['/api/v1/organizations/o1/me/permissions'] = () => Promise.resolve(permissions('DEPUTY_ADMIN'))
    const wrapper = await mountPage()
    await openEvent(wrapper, { id: 6, isPersonal: false })
    expect(scheduleApiMock.getSchedule).toHaveBeenCalledWith('organization', 'o1', 6)
    expect(flags(wrapper)).toEqual({ canEdit: true, canManageSchedule: true, canDelete: true, canManageCommentSettings: false })
  }, 60000)

  it('MANAGE_SCHEDULES の MEMBER が自分で作った予定は、編集・削除・受付の開閉を出す', async () => {
    permissionsByUrl['/api/v1/teams/t1/me/permissions'] = () => Promise.resolve(permissions('MEMBER', ['MANAGE_SCHEDULES']))
    scheduleApiMock.getSchedule.mockResolvedValue(detail(5, ME))
    const wrapper = await mountPage()
    await openEvent(wrapper, { id: 5, isPersonal: false })
    expect(flags(wrapper)).toEqual({ canEdit: false, canManageSchedule: true, canDelete: true, canManageCommentSettings: true })
  }, 60000)

  it('個人予定は本人のものなので全部出す', async () => {
    scheduleApiMock.getMyScheduleDetail.mockResolvedValue({
      data: { id: 7, content: { title: '個人', description: null, location: null }, time: { startAt: '2026-07-10T10:00:00+09:00', endAt: '2026-07-10T11:00:00+09:00', allDay: false }, status: { status: 'PUBLISHED' }, audit: { createdByDisplayName: null } },
    })
    const wrapper = await mountPage()
    await openEvent(wrapper, { id: 7, isPersonal: true })
    expect(flags(wrapper)).toEqual(ALL)
  }, 60000)
})

describe('マイカレンダーの予定詳細: 権限の取得中・取得失敗・切替（CMP-261230-0440 AC-8）', () => {
  it('権限の取得中は出さず、確定したら出す', async () => {
    const pending = deferred<unknown>()
    permissionsByUrl['/api/v1/teams/t1/me/permissions'] = () => pending.promise
    const wrapper = await mountPage()
    await openEvent(wrapper, { id: 5, isPersonal: false })
    expect(flags(wrapper)).toEqual(NONE)

    pending.resolve(permissions('ADMIN'))
    await flushPromises()
    expect(flags(wrapper)).toEqual(ALL)
  }, 60000)

  it('権限の取得に失敗したら出さない', async () => {
    const wrapper = await mountPage()
    await openEvent(wrapper, { id: 5, isPersonal: false })
    expect(flags(wrapper)).toEqual(NONE)
  }, 60000)

  it('チームの ADMIN の予定から組織の予定へ切り替えたら、組織の権限が届くまでチームの権限を使わない', async () => {
    permissionsByUrl['/api/v1/teams/t1/me/permissions'] = () => Promise.resolve(permissions('ADMIN'))
    const orgPending = deferred<unknown>()
    permissionsByUrl['/api/v1/organizations/o1/me/permissions'] = () => orgPending.promise
    const wrapper = await mountPage()
    await openEvent(wrapper, { id: 5, isPersonal: false })
    expect(flags(wrapper)).toEqual(ALL)

    await openEvent(wrapper, { id: 6, isPersonal: false })
    expect(flags(wrapper)).toEqual(NONE)

    orgPending.resolve(permissions('MEMBER'))
    await flushPromises()
    expect(flags(wrapper)).toEqual(NONE)
  }, 60000)
})

describe('マイカレンダーの予定詳細: 削除が拒否されたとき（CMP-261230-0440 AC-12）', () => {
  it('BE が 403 で拒否したらエラーのトーストを出す', async () => {
    vi.stubGlobal('confirm', () => true)
    permissionsByUrl['/api/v1/teams/t1/me/permissions'] = () => Promise.resolve(permissions('ADMIN'))
    scheduleApiMock.deleteSchedule.mockRejectedValue(Object.assign(new Error('HTTP 403'), {
      statusCode: 403,
      data: { error: { code: 'COMMON_002', message: 'この操作を行う権限がありません' } },
    }))
    const wrapper = await mountPage()
    await openEvent(wrapper, { id: 5, isPersonal: false })

    wrapper.findComponent({ name: 'EventDetailPanel' }).vm.$emit('delete')
    await flushPromises()

    expect(scheduleApiMock.deleteSchedule).toHaveBeenCalledWith('team', 't1', 5)
    expect(notificationMock.error).toHaveBeenCalled()
    // 予定は残っているので詳細も閉じない
    expect(wrapper.findComponent({ name: 'EventDetailPanel' }).exists()).toBe(true)
  }, 60000)

  it('個人予定の削除が拒否されたときもエラーのトーストを出す', async () => {
    vi.stubGlobal('confirm', () => true)
    scheduleApiMock.getMyScheduleDetail.mockResolvedValue({
      data: { id: 7, content: { title: '個人', description: null, location: null }, time: { startAt: '2026-07-10T10:00:00+09:00', endAt: '2026-07-10T11:00:00+09:00', allDay: false }, status: { status: 'PUBLISHED' }, audit: { createdByDisplayName: null } },
    })
    scheduleApiMock.deletePersonalSchedule.mockRejectedValue(Object.assign(new Error('HTTP 404'), {
      statusCode: 404,
      data: { error: { code: 'SCHEDULE_001', message: '予定が見つかりません' } },
    }))
    const wrapper = await mountPage()
    await openEvent(wrapper, { id: 7, isPersonal: true })

    wrapper.findComponent({ name: 'EventDetailPanel' }).vm.$emit('delete')
    await flushPromises()

    expect(notificationMock.error).toHaveBeenCalled()
  }, 60000)
})

describe('マイカレンダーの予定詳細: 削除の送信中の再押下（CMP-261230-0440 AC-13）', () => {
  it.each([
    ['チーム予定', { id: 5, isPersonal: false }, 'deleteSchedule'],
    ['個人予定', { id: 7, isPersonal: true }, 'deletePersonalSchedule'],
  ] as const)('%s: 応答待ちに再度押しても DELETE は1回で、失敗トーストを出さない', async (_label, target, fn) => {
    vi.stubGlobal('confirm', () => true)
    permissionsByUrl['/api/v1/teams/t1/me/permissions'] = () => Promise.resolve(permissions('ADMIN'))
    scheduleApiMock.getMyScheduleDetail.mockResolvedValue({
      data: { id: 7, content: { title: '個人', description: null, location: null }, time: { startAt: '2026-07-10T10:00:00+09:00', endAt: '2026-07-10T11:00:00+09:00', allDay: false }, status: { status: 'PUBLISHED' }, audit: { createdByDisplayName: null } },
    })
    const pending = deferred<unknown>()
    scheduleApiMock[fn].mockReturnValueOnce(pending.promise).mockRejectedValue(Object.assign(new Error('HTTP 404'), { statusCode: 404 }))
    const wrapper = await mountPage()
    await openEvent(wrapper, target)
    const panel = wrapper.findComponent({ name: 'EventDetailPanel' })

    panel.vm.$emit('delete')
    await flushPromises()
    expect(panel.props('deleting')).toBe(true)
    panel.vm.$emit('delete')
    await flushPromises()
    pending.resolve({})
    await flushPromises()

    expect(scheduleApiMock[fn]).toHaveBeenCalledTimes(1)
    expect(notificationMock.error).not.toHaveBeenCalled()
  }, 60000)

  it('削除に失敗した後は、もう一度削除できる', async () => {
    vi.stubGlobal('confirm', () => true)
    permissionsByUrl['/api/v1/teams/t1/me/permissions'] = () => Promise.resolve(permissions('ADMIN'))
    scheduleApiMock.deleteSchedule.mockRejectedValueOnce(Object.assign(new Error('HTTP 500'), { statusCode: 500 })).mockResolvedValue({})
    const wrapper = await mountPage()
    await openEvent(wrapper, { id: 5, isPersonal: false })
    const panel = wrapper.findComponent({ name: 'EventDetailPanel' })

    panel.vm.$emit('delete')
    await flushPromises()
    expect(panel.props('deleting')).toBe(false)
    panel.vm.$emit('delete')
    await flushPromises()

    expect(scheduleApiMock.deleteSchedule).toHaveBeenCalledTimes(2)
  }, 60000)
})
