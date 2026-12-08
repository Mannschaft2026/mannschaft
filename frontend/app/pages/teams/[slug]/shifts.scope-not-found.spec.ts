import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { reactive, ref } from 'vue'
import ShiftsPage from './shifts.vue'

/**
 * CMP-261010-1814: チームのシフト画面で、チーム詳細の取得が 403/404（非所属・権限なし・不存在）のとき、
 * 他のチーム配下画面と同じ共通の「見つかりません」（useScopeNotFound → シェルの ScopeNotFound）にする。
 * Nuxt のエラーページ（showError）へ飛ばさず、トーストも出さない。
 * 5xx・通信断は従来どおりトースト＋再試行の表示を残す。
 */
const mocks = vi.hoisted(() => ({
  getTeam: vi.fn(),
  markIfDenied: vi.fn(),
  notifyError: vi.fn(),
  showError: vi.fn(),
}))

const route = reactive({ params: { slug: 'team-x' } as Record<string, string>, query: {} as Record<string, unknown> })

mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useTeamShellContext', () => () => ({ team: ref(null) }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam }))
mockNuxtImport('useNotification', () => () => ({ error: mocks.notifyError, success: vi.fn() }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: mocks.markIfDenied, markDenied: vi.fn() }))
mockNuxtImport('showError', () => mocks.showError)
mockNuxtImport('useShiftPermission', () => () => ({
  canManageShift: ref(false),
  isScopeAdmin: ref(false),
  isMember: ref(false),
  isDeputyWithoutManage: ref(false),
  loadPermissions: vi.fn(async () => ({ ok: true })),
}))
mockNuxtImport('useShiftApi', () => () => ({ createSchedule: vi.fn() }))

async function mountPage() {
  const wrapper = await mountSuspended(ShiftsPage, {
    global: {
      stubs: {
        Tabs: true, TabList: true, Tab: true, TabPanels: true, TabPanel: true,
        ShiftScheduleList: true, ShiftSwapList: true, ShiftPositionManager: true,
        ShiftRequestForm: true, Dialog: true, PageHeader: true, LoadingBounce: true,
      },
    },
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  // 本物の useScopeNotFound と同じ判定（403/404 のときだけ true）
  mocks.markIfDenied.mockImplementation((e: { statusCode?: number }) => e?.statusCode === 403 || e?.statusCode === 404)
})

describe('シフト画面のチーム取得失敗時の表示（CMP-261010-1814）', () => {
  it.each([403, 404])('%i は共通の「見つかりません」へ渡し、エラーページ・トースト・再試行を出さない', async (statusCode) => {
    const error = Object.assign(new Error('denied'), { statusCode })
    mocks.getTeam.mockRejectedValue(error)
    const wrapper = await mountPage()

    expect(mocks.markIfDenied).toHaveBeenCalledWith(error)
    expect(mocks.showError).not.toHaveBeenCalled()
    expect(mocks.notifyError).not.toHaveBeenCalled()
    expect(wrapper.text()).not.toContain('再試行')
    expect(wrapper.find('button').exists()).toBe(false)
  })

  it('5xx は従来どおりトーストと再試行を出し、「見つかりません」にはしない', async () => {
    mocks.getTeam.mockRejectedValue(Object.assign(new Error('boom'), { statusCode: 500 }))
    const wrapper = await mountPage()

    expect(mocks.showError).not.toHaveBeenCalled()
    expect(mocks.notifyError).toHaveBeenCalledTimes(1)
    expect(wrapper.find('button').exists()).toBe(true)
  })
})
