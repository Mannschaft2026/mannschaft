import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { reactive, ref } from 'vue'
import ShiftsPage from './shifts.vue'

/**
 * CMP-261010-1814: チームのシフト画面で、シフト機能を使えない人（非メンバー・権限なし・不存在）を
 * 他のチーム配下画面と同じ共通の「見つかりません」（useScopeNotFound → シェルの ScopeNotFound）にする。
 * Nuxt のエラーページ（showError）へ飛ばさず、トーストも出さない。
 *
 * 公開チームはチーム詳細（GET /teams/{slug}）が非メンバーにも 200 で取れるため、チーム取得の成否では判定できない
 * （実機で、公開チーム×他チーム管理者・非メンバーがシフト画面＋再試行＋エラートーストになった）。
 * 判定はシフト機能を使える権限（チームの ADMIN / DEPUTY_ADMIN / MEMBER）で行い、非メンバーにはシフト API を撃たない。
 * 5xx・通信断は従来どおりトースト＋再試行の表示を残す。
 */
const mocks = vi.hoisted(() => ({
  getTeam: vi.fn(),
  markIfDenied: vi.fn(),
  markDenied: vi.fn(),
  notifyError: vi.fn(),
  showError: vi.fn(),
  loadPermissions: vi.fn(),
  handleApiError: vi.fn(),
}))
const isMember = ref(true)

const route = reactive({ params: { slug: 'team-x' } as Record<string, string>, query: {} as Record<string, unknown> })

mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useTeamShellContext', () => () => ({ team: ref(null) }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam }))
mockNuxtImport('useNotification', () => () => ({ error: mocks.notifyError, success: vi.fn() }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: mocks.markIfDenied, markDenied: mocks.markDenied }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError, getFieldErrors: () => ({}) }))
mockNuxtImport('showError', () => mocks.showError)
mockNuxtImport('useShiftPermission', () => () => ({
  canManageShift: ref(false),
  isScopeAdmin: ref(false),
  isMember,
  isDeputyWithoutManage: ref(false),
  loadPermissions: mocks.loadPermissions,
}))
mockNuxtImport('useShiftApi', () => () => ({ createSchedule: vi.fn() }))

const ScheduleListStub = { name: 'ShiftScheduleList', template: '<div data-testid="schedule-list" />' }
const SwapListStub = { name: 'ShiftSwapList', template: '<div data-testid="swap-list" />' }

async function mountPage() {
  const wrapper = await mountSuspended(ShiftsPage, {
    global: {
      stubs: {
        Tabs: { template: '<div><slot /></div>' },
        TabList: true,
        Tab: true,
        TabPanels: { template: '<div><slot /></div>' },
        TabPanel: { template: '<div><slot /></div>' },
        ShiftScheduleList: ScheduleListStub,
        ShiftSwapList: SwapListStub,
        ShiftPositionManager: true,
        ShiftManageNotice: true,
        ShiftRequestForm: true,
        Dialog: true,
        PageHeader: true,
        LoadingBounce: true,
        // CMP-261010-1128 AC-1128-40: ゲート拒否は ScopeNotFound の代わりに入口判定の部品 ScopeDeniedEntry（実描画は app/components/ScopeDeniedEntry.spec.ts）
        ScopeDeniedEntry: { template: '<div data-testid="scope-denied-entry" />' },
      },
    },
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  isMember.value = true
  mocks.loadPermissions.mockResolvedValue({ ok: true })
  mocks.getTeam.mockResolvedValue({ data: { numericId: 10 } })
  // 本物の useScopeNotFound と同じ判定（403/404 のときだけ true）
  mocks.markIfDenied.mockImplementation((e: { statusCode?: number }) => e?.statusCode === 403 || e?.statusCode === 404)
})

// チーム詳細の取得失敗は、ページ共通のゲート（useTeamAccessGate。CMP-261124-0159 PR-F2d）が受け持つ。
// 403/404 は共通の「見つかりません」（ScopeNotFound）、5xx・通信断はエラー表示＋再試行。いずれも本文（シフト API）は描画・取得しない。
describe('シフト画面のチーム取得失敗時の表示（CMP-261010-1814 / ゲート）', () => {
  it.each([403, 404])('チーム詳細が %i なら入口判定の部品（ScopeDeniedEntry。CMP-261010-1128）を出し、エラーページ・トースト・再試行・本文を出さない', async (statusCode) => {
    const error = Object.assign(new Error('denied'), { statusCode, response: { status: statusCode } })
    mocks.getTeam.mockRejectedValue(error)
    const wrapper = await mountPage()

    expect(wrapper.find('[data-testid="scope-denied-entry"]').exists(), 'CMP-261010-1128: ゲート拒否は ScopeDeniedEntry').toBe(true)
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(mocks.showError).not.toHaveBeenCalled()
    expect(mocks.notifyError).not.toHaveBeenCalled()
    expect(mocks.handleApiError).not.toHaveBeenCalled()
    expect(mocks.loadPermissions).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="schedule-list"]').exists()).toBe(false)
    expect(wrapper.find('button').exists()).toBe(false)
  })

  it('チーム詳細が 5xx なら従来どおりエラー処理（トースト）と再試行を出し、「見つかりません」にはしない', async () => {
    mocks.getTeam.mockRejectedValue(Object.assign(new Error('boom'), { statusCode: 500, response: { status: 500 } }))
    const wrapper = await mountPage()

    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(mocks.showError).not.toHaveBeenCalled()
    expect(mocks.markDenied).not.toHaveBeenCalled()
    expect(mocks.handleApiError).toHaveBeenCalledTimes(1)
    expect(mocks.loadPermissions).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="schedule-list"]').exists()).toBe(false)
    expect(wrapper.find('button').exists()).toBe(true)
  })
})

describe('公開チームの非メンバー（CMP-261010-1814 実機差し戻し）', () => {
  it('チーム詳細が 200 でも、非メンバー（他チーム管理者・SUPPORTER 等）は「見つかりません」にし、シフト一覧を描画しない', async () => {
    isMember.value = false
    const wrapper = await mountPage()

    expect(mocks.markDenied).toHaveBeenCalledTimes(1)
    // シフト API を撃つ一覧（スケジュール・交代申請）を描画しない＝403 のトースト・再試行が出ない
    expect(wrapper.find('[data-testid="schedule-list"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="swap-list"]').exists()).toBe(false)
    expect(mocks.notifyError).not.toHaveBeenCalled()
    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it.each([403, 404])('権限の取得が %i なら「見つかりません」にし、シフト一覧を描画しない', async (statusCode) => {
    const error = Object.assign(new Error('denied'), { statusCode })
    mocks.loadPermissions.mockResolvedValue({ ok: false, error })
    isMember.value = false
    const wrapper = await mountPage()

    expect(mocks.markIfDenied).toHaveBeenCalledWith(error)
    expect(wrapper.find('[data-testid="schedule-list"]').exists()).toBe(false)
    expect(mocks.notifyError).not.toHaveBeenCalled()
  })

  it('メンバーはシフト一覧を描画し、「見つかりません」にしない', async () => {
    const wrapper = await mountPage()

    expect(mocks.markDenied).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="schedule-list"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="swap-list"]').exists()).toBe(true)
  })
})
