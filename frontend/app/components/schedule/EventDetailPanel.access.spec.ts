import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import EventDetailPanel from './EventDetailPanel.vue'

/**
 * CMP-261230-0440 AC-6 / AC-8: 予定詳細のボタンを用途ごとに出し分ける。
 *
 * - 編集ボタン = canManageSchedule、削除ボタン = canDelete、コメント欄の受付の開閉 = canManageCommentSettings。
 *   以前は「canEdit || canManageSchedule」で編集・削除をまとめて出し、受付の開閉は canEdit を流用していた。
 * - 予約タスクは canEdit が後から true に確定しても読み込む（権限を非同期に決める呼び出し元で、
 *   管理者に予約タスクが出なくなる退行を起こさない）。
 */

const mocks = vi.hoisted(() => ({ getSchedule: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (s: string) => s, formatDateTime: (s: string) => s }))
mockNuxtImport('useExtendedScopeOpen', () => () => ({ value: false }))
mockNuxtImport('useRouteAvailability', () => () => ({ isRouteAvailable: () => false }))
mockNuxtImport('useMatchOrgContext', () => () => ({ resolveContext: vi.fn().mockResolvedValue(null) }))
mockNuxtImport('useMatchApi', () => () => ({ resolveMatchBySchedule: vi.fn(), createMatch: vi.fn() }))
mockNuxtImport('useScheduleApi', () => () => ({ getSchedule: mocks.getSchedule, cancelScheduledTask: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useEventDelegationApi', () => () => ({ fetchDelegations: vi.fn().mockResolvedValue({ total: 0 }) }))
// 代理出席件数は本 spec の関心外（管理者の補助表示）。取得を起こさない。
vi.mock('~/composables/schedule/useScheduleDelegationSummary', async () => {
  const { ref } = await import('vue')
  return { useScheduleDelegationSummary: () => ({ count: ref(null), error: ref(null), reload: vi.fn() }) }
})

const CommentSectionStub = defineComponent({
  name: 'ScheduleCommentSection',
  props: { scheduleId: Number, canManageSettings: Boolean, highlightCommentId: String },
  setup(props) {
    return () => h('div', { 'data-testid': 'comment-section-stub', 'data-can-manage': String(props.canManageSettings) })
  },
})

function event(id = 123) {
  return {
    id, scheduleId: id, title: '練習', description: null, location: null,
    startAt: '2026-10-17T12:00:00+09:00', endAt: '2026-10-17T13:00:00+09:00',
    allDay: false, status: 'SCHEDULED', categoryName: null, categoryColor: null,
    createdBy: { displayName: '作成者' }, attendanceRequired: false, myAttendance: null, attendanceStats: null,
  }
}

function tasksResponse(taskId: string) {
  return { data: { scheduledTasks: [{ id: taskId, taskType: 'SURVEY', scheduledAt: '2027-01-09T10:00:00', status: 'PENDING' }] } }
}

async function panel(props: Record<string, unknown>) {
  const wrapper = await mountSuspended(EventDetailPanel, {
    props: { event: event(), scopeType: 'team', scopeId: 'team-a', canEdit: false, ...props },
    global: { stubs: { ScheduleTargetAudience: true, ScheduleCommentSection: CommentSectionStub, ActivitySchedulePanel: true } },
  })
  await flushPromises()
  return wrapper
}

const editButton = (w: Awaited<ReturnType<typeof panel>>) => w.find('[data-testid="schedule-edit"]')
// 削除ボタンはゴミ箱アイコン（パネル内で唯一）で特定する
const deleteButton = (w: Awaited<ReturnType<typeof panel>>) => ({
  exists: () => w.findAll('button').some(b => b.html().includes('pi-trash')),
})

beforeEach(() => {
  mocks.getSchedule.mockReset().mockResolvedValue({ data: { scheduledTasks: [] } })
})

describe('予定詳細のボタンの用途別の出し分け（CMP-261230-0440 AC-6）', () => {
  it('編集できても削除できない（他人の予定・DELETE_OTHERS_CONTENT なし）なら、編集だけ出して削除は出さない', async () => {
    const wrapper = await panel({ canManageSchedule: true, canDelete: false })
    expect(editButton(wrapper).exists()).toBe(true)
    expect(deleteButton(wrapper).exists()).toBe(false)
  })

  it('編集・削除の両方ができるなら両方出す', async () => {
    const wrapper = await panel({ canEdit: true, canManageSchedule: true, canDelete: true })
    expect(editButton(wrapper).exists()).toBe(true)
    expect(deleteButton(wrapper).exists()).toBe(true)
  })

  it('canEdit（管理者の補助表示）だけでは編集・削除を出さない', async () => {
    const wrapper = await panel({ canEdit: true, canManageSchedule: false, canDelete: false })
    expect(editButton(wrapper).exists()).toBe(false)
    expect(deleteButton(wrapper).exists()).toBe(false)
  })

  it('DEPUTY_ADMIN（canEdit=true）でも受付の開閉の可否が false ならコメント欄に開閉を許さない', async () => {
    const wrapper = await panel({ canEdit: true, canManageSchedule: true, canDelete: true, canManageCommentSettings: false })
    expect(wrapper.get('[data-testid="comment-section-stub"]').attributes('data-can-manage')).toBe('false')
  })

  it('作成者の MEMBER（canEdit=false）でも受付の開閉の可否が true ならコメント欄に開閉を許す', async () => {
    const wrapper = await panel({ canEdit: false, canManageSchedule: false, canDelete: false, canManageCommentSettings: true })
    expect(wrapper.get('[data-testid="comment-section-stub"]').attributes('data-can-manage')).toBe('true')
  })
})

describe('権限が後から確定するときの予約タスク（CMP-261230-0440 AC-8）', () => {
  it('canEdit が false で表示され、後から true に確定したら予約タスクを読み込んで表示する', async () => {
    mocks.getSchedule.mockResolvedValue(tasksResponse('task-1'))
    const wrapper = await panel({ canEdit: false })
    expect(mocks.getSchedule).not.toHaveBeenCalled()

    await wrapper.setProps({ canEdit: true })
    await flushPromises()

    expect(mocks.getSchedule).toHaveBeenCalledWith('team', 'team-a', 123)
    expect(wrapper.text()).toContain('2027-01-09T10:00:00')
  })

  it('別の予定に切り替えたら、その予定の予約タスクを読み直し、前の予定の予約タスクを残さない', async () => {
    mocks.getSchedule.mockResolvedValueOnce(tasksResponse('task-1'))
    const wrapper = await panel({ canEdit: true })
    expect(mocks.getSchedule).toHaveBeenCalledTimes(1)

    mocks.getSchedule.mockResolvedValueOnce({ data: { scheduledTasks: [] } })
    await wrapper.setProps({ event: event(456) })
    await flushPromises()

    expect(mocks.getSchedule).toHaveBeenLastCalledWith('team', 'team-a', 456)
    expect(wrapper.text()).not.toContain('2027-01-09T10:00:00')
  })

  it('canEdit が true から false に変わったら予約タスクを出さない', async () => {
    mocks.getSchedule.mockResolvedValue(tasksResponse('task-1'))
    const wrapper = await panel({ canEdit: true })
    expect(wrapper.text()).toContain('2027-01-09T10:00:00')

    await wrapper.setProps({ canEdit: false })
    await flushPromises()
    expect(wrapper.text()).not.toContain('2027-01-09T10:00:00')
  })
})

describe('削除の送信中のゴミ箱（CMP-261230-0440 AC-13）', () => {
  it('送信中は loading 表示で押せず、delete を発火しない', async () => {
    const wrapper = await panel({ canDelete: true, deleting: true })
    const button = wrapper.get('[data-testid="schedule-delete"]')
    expect((button.element as HTMLButtonElement).disabled).toBe(true)
    expect(button.classes()).toContain('p-button-loading')
    await button.trigger('click')
    expect(wrapper.emitted('delete')).toBeUndefined()
  })
})
