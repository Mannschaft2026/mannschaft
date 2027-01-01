import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamSchedulePage from '~/pages/teams/[slug]/schedule.vue'
import OrgSchedulePage from '~/pages/organizations/[slug]/schedule.vue'
import { useAuthStore } from '~/stores/useAuthStore'

/**
 * CMP-261230-0440 AC-9 / AC-12: チーム・組織の予定ページの予定詳細のボタンを、BE の認可と同じ条件にそろえる。
 *
 * - 編集 = ADMIN/DEPUTY_ADMIN、または MEMBER+MANAGE_SCHEDULES
 * - 削除 = 編集の条件 かつ（ADMIN/DEPUTY_ADMIN・本人作成・DELETE_OTHERS_CONTENT のいずれか）
 * - コメント欄の受付の開閉 = ADMIN または予定の作成者（DEPUTY_ADMIN は不可）
 * - 権限の取得失敗時はどれも出さない
 * - 削除が BE に拒否されたら（403 等）エラーを知らせる
 *
 * 観測点は予定詳細パネルへ渡す props（パネル自体の出し分けは EventDetailPanel.access.spec.ts）。
 * 権限は /me/permissions（useApi）、予定の作成者は詳細 GET の createdBy で与える。
 */

const ME = 10
const OTHER = 20

const scheduleApiMock = {
  listSchedules: vi.fn(),
  getSchedule: vi.fn(),
  deleteSchedule: vi.fn(),
}
vi.mock('~/composables/useScheduleApi', () => ({ useScheduleApi: () => scheduleApiMock }))
const notificationMock = { success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }
vi.mock('~/composables/useNotification', () => ({ useNotification: () => notificationMock }))

const apiMock = vi.fn()
const routeMock = vi.hoisted(() => ({ params: { slug: 's1' }, query: { eventId: '5' } as Record<string, string> }))
mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useRoute', () => () => routeMock)

function detail(createdBy: number | null) {
  return {
    data: {
      id: 5,
      content: { title: '練習', eventType: 'PRACTICE', status: 'SCHEDULED', attendanceRequired: false },
      time: { startAt: '2026-12-15T10:00:00', endAt: '2026-12-15T11:00:00', allDay: false },
      audit: { createdByDisplayName: '作成者' },
      createdBy,
    },
  }
}

function permissions(roleName: string, perms: string[] = []) {
  return { data: { roleName, permissions: perms } }
}

const pages = [
  ['チーム', TeamSchedulePage],
  ['組織', OrgSchedulePage],
] as const

async function mountPage(page: (typeof pages)[number][1]) {
  const wrapper = await mountSuspended(page, {
    global: {
      stubs: {
        EventDetailPanel: true,
        CalendarGrid: true,
        ScheduleEventForm: true,
        ScheduleMobileListView: true,
        DashboardEmptyState: true,
      },
    },
  })
  await flushPromises()
  return wrapper
}

interface PanelFlags {
  canEdit: boolean
  canManageSchedule: boolean
  canDelete: boolean
  canManageCommentSettings: boolean
}

function panelFlags(wrapper: VueWrapper): PanelFlags[] {
  const panels = wrapper.findAllComponents({ name: 'EventDetailPanel' })
  expect(panels.length).toBeGreaterThan(0)
  return panels.map(p => ({
    canEdit: p.props('canEdit'),
    canManageSchedule: p.props('canManageSchedule'),
    canDelete: p.props('canDelete'),
    canManageCommentSettings: p.props('canManageCommentSettings'),
  }))
}

beforeEach(() => {
  // 実 Nuxt アプリの Pinia（mountSuspended が使うもの）の認証ストアへ自分を入れる
  useAuthStore().user = { id: ME, email: 'me@example.com', fullName: '自分', profileImageUrl: null }
  routeMock.query = { eventId: '5' }
  scheduleApiMock.listSchedules.mockReset().mockResolvedValue({ data: [] })
  scheduleApiMock.getSchedule.mockReset()
  scheduleApiMock.deleteSchedule.mockReset()
  apiMock.mockReset()
  Object.values(notificationMock).forEach(fn => fn.mockReset())
})

describe.each(pages)('%sの予定ページ: 予定詳細のボタン（CMP-261230-0440 AC-9）', (_label, page) => {
  const cases: Array<[string, string, string[], number | null, PanelFlags]> = [
    ['MANAGE_SCHEDULES の MEMBER・他人の予定', 'MEMBER', ['MANAGE_SCHEDULES'], OTHER,
      { canEdit: false, canManageSchedule: true, canDelete: false, canManageCommentSettings: false }],
    ['MANAGE_SCHEDULES と DELETE_OTHERS_CONTENT の MEMBER・他人の予定', 'MEMBER', ['MANAGE_SCHEDULES', 'DELETE_OTHERS_CONTENT'], OTHER,
      { canEdit: false, canManageSchedule: true, canDelete: true, canManageCommentSettings: false }],
    ['MANAGE_SCHEDULES の MEMBER・自分の予定', 'MEMBER', ['MANAGE_SCHEDULES'], ME,
      { canEdit: false, canManageSchedule: true, canDelete: true, canManageCommentSettings: true }],
    ['権限なしの MEMBER・自分の予定', 'MEMBER', [], ME,
      { canEdit: false, canManageSchedule: false, canDelete: false, canManageCommentSettings: true }],
    ['権限なしの MEMBER・他人の予定', 'MEMBER', [], OTHER,
      { canEdit: false, canManageSchedule: false, canDelete: false, canManageCommentSettings: false }],
    ['DEPUTY_ADMIN・他人の予定', 'DEPUTY_ADMIN', [], OTHER,
      { canEdit: true, canManageSchedule: true, canDelete: true, canManageCommentSettings: false }],
    ['ADMIN・他人の予定', 'ADMIN', [], OTHER,
      { canEdit: true, canManageSchedule: true, canDelete: true, canManageCommentSettings: true }],
    ['ADMIN・作成者が分からない予定', 'ADMIN', [], null,
      { canEdit: true, canManageSchedule: true, canDelete: true, canManageCommentSettings: true }],
    ['MANAGE_SCHEDULES の MEMBER・作成者が分からない予定（本人作成とみなさない）', 'MEMBER', ['MANAGE_SCHEDULES'], null,
      { canEdit: false, canManageSchedule: true, canDelete: false, canManageCommentSettings: false }],
  ]

  it.each(cases)('%s', async (_name, roleName, perms, createdBy, expected) => {
    apiMock.mockResolvedValue(permissions(roleName, perms))
    scheduleApiMock.getSchedule.mockResolvedValue(detail(createdBy))
    const wrapper = await mountPage(page)
    for (const flags of panelFlags(wrapper)) expect(flags).toEqual(expected)
  })

  it('権限の取得に失敗したら、どのボタンも出さない', async () => {
    apiMock.mockRejectedValue(Object.assign(new Error('HTTP 500'), { statusCode: 500 }))
    scheduleApiMock.getSchedule.mockResolvedValue(detail(ME))
    const wrapper = await mountPage(page)
    for (const flags of panelFlags(wrapper)) {
      expect(flags).toEqual({ canEdit: false, canManageSchedule: false, canDelete: false, canManageCommentSettings: false })
    }
  })
})

describe.each(pages)('%sの予定ページ: 削除が拒否されたとき（CMP-261230-0440 AC-12）', (_label, page) => {
  it('BE が 403 で拒否したらエラーのトーストを出し、詳細を閉じない', async () => {
    vi.stubGlobal('confirm', () => true)
    apiMock.mockResolvedValue(permissions('ADMIN'))
    scheduleApiMock.getSchedule.mockResolvedValue(detail(OTHER))
    scheduleApiMock.deleteSchedule.mockRejectedValue(Object.assign(new Error('HTTP 403'), {
      statusCode: 403,
      data: { error: { code: 'COMMON_002', message: 'この操作を行う権限がありません' } },
    }))
    const wrapper = await mountPage(page)

    wrapper.findAllComponents({ name: 'EventDetailPanel' })[0]!.vm.$emit('delete')
    await flushPromises()

    expect(scheduleApiMock.deleteSchedule).toHaveBeenCalledTimes(1)
    expect(notificationMock.error).toHaveBeenCalled()
    expect(wrapper.findAllComponents({ name: 'EventDetailPanel' }).length).toBeGreaterThan(0)
    vi.unstubAllGlobals()
  })
})

describe.each(pages)('%sの予定ページ: 削除の送信中の再押下（CMP-261230-0440 AC-13）', (_label, page) => {
  async function openPanel() {
    vi.stubGlobal('confirm', () => true)
    apiMock.mockResolvedValue(permissions('ADMIN'))
    scheduleApiMock.getSchedule.mockResolvedValue(detail(OTHER))
    const wrapper = await mountPage(page)
    return { wrapper, panel: wrapper.findAllComponents({ name: 'EventDetailPanel' })[0]! }
  }

  it('応答待ちに再度押しても DELETE は1回で、失敗トーストを出さない', async () => {
    let resolve!: (value: unknown) => void
    scheduleApiMock.deleteSchedule
      .mockReturnValueOnce(new Promise((res) => { resolve = res }))
      .mockRejectedValue(Object.assign(new Error('HTTP 404'), { statusCode: 404 }))
    const { panel } = await openPanel()

    panel.vm.$emit('delete')
    await flushPromises()
    expect(panel.props('deleting')).toBe(true)
    panel.vm.$emit('delete')
    await flushPromises()
    resolve({})
    await flushPromises()

    expect(scheduleApiMock.deleteSchedule).toHaveBeenCalledTimes(1)
    expect(notificationMock.error).not.toHaveBeenCalled()
    vi.unstubAllGlobals()
  })

  it('削除に失敗した後は、もう一度削除できる', async () => {
    scheduleApiMock.deleteSchedule
      .mockRejectedValueOnce(Object.assign(new Error('HTTP 500'), { statusCode: 500 }))
      .mockResolvedValue({})
    const { panel } = await openPanel()

    panel.vm.$emit('delete')
    await flushPromises()
    expect(panel.props('deleting')).toBe(false)
    panel.vm.$emit('delete')
    await flushPromises()

    expect(scheduleApiMock.deleteSchedule).toHaveBeenCalledTimes(2)
    vi.unstubAllGlobals()
  })
})
