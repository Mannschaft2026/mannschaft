import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { ref, computed } from 'vue'
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import WeeklyScheduleManager from '~/components/reservation/WeeklyScheduleManager.vue'

/**
 * WeeklyScheduleManager.vue — テンプレの担当者の警告（CMP-261216-1048 PR-3・AC3-8）
 *
 * - 一覧の行: staffAssignable === false のときだけ、警告の印と担当者名を出す（true・null・未定義では出さない）。
 * - 編集ダイアログ: 同じ条件で警告の Message と「担当者を外す」ボタンを出し、押すと
 *   PATCH {clearStaffUserId: true} だけを送る。成功で一覧を読み直す。失敗は握りつぶさず handleApiError。
 * - 担当者を選ぶ UI は作らない（F03.4.5 §391）。
 * - 390px で崩れない: 印は折り返す行（flex-wrap）に置き、ダイアログは画面幅を超えない（max-width）。
 * - 文言は 6 言語の辞書にある。
 *
 * 注: テスト環境の既定ロケールは en。Dialog は Teleport されるため document.body を走査する。
 */
const mockGetSlotTemplates = vi.fn()
const mockGetLines = vi.fn()
const mockCreateSlotTemplate = vi.fn()
const mockUpdateSlotTemplate = vi.fn()
const mockDeleteSlotTemplate = vi.fn()
// F03.4.5 W2-2-FE §4 B) 定期予約不可枠（週次繰り返し）
const mockListRecurringBlockedTimes = vi.fn()
const mockCreateRecurringBlockedTime = vi.fn()
const mockUpdateRecurringBlockedTime = vi.fn()
const mockDeleteRecurringBlockedTime = vi.fn()
const mockGetRecurringBlockedTimeImpact = vi.fn()

vi.mock('~/composables/useReservationApi', () => ({
  useReservationApi: () => ({
    getSlotTemplates: mockGetSlotTemplates,
    getLines: mockGetLines,
    createSlotTemplate: mockCreateSlotTemplate,
    updateSlotTemplate: mockUpdateSlotTemplate,
    deleteSlotTemplate: mockDeleteSlotTemplate,
    listRecurringBlockedTimes: mockListRecurringBlockedTimes,
    createRecurringBlockedTime: mockCreateRecurringBlockedTime,
    updateRecurringBlockedTime: mockUpdateRecurringBlockedTime,
    deleteRecurringBlockedTime: mockDeleteRecurringBlockedTime,
    getRecurringBlockedTimeImpact: mockGetRecurringBlockedTimeImpact,
  }),
}))

// 役割は ADMIN 固定（表示ガードの対象外にしてフォーム動作へ集中する）
mockNuxtImport('useRoleAccess', () => () => ({
  permissions: ref<string[]>([]),
  roleName: ref('ADMIN'),
  loading: ref(false),
  loadPermissions: async () => ({ ok: true }),
  can: () => true,
  isAdmin: computed(() => true),
  // useReservationPermission（CMP-261225-0240）の判定材料: チーム ADMIN として取得済み。
  isScopeAdmin: ref(true),
  roleLoadFailed: ref(false),
  canManageReservationsFromApi: ref<boolean | null>(null),
  isAdminOrDeputy: computed(() => true),
  isMember: computed(() => true),
}))

// PrimeVue ToastService 依存を避けるためトーストをモック
const mockNotifySuccess = vi.fn()
const mockNotifyError = vi.fn()
const mockNotifyWarn = vi.fn()
mockNuxtImport('useNotification', () => () => ({
  success: mockNotifySuccess,
  info: vi.fn(),
  warn: mockNotifyWarn,
  error: mockNotifyError,
  showSuccess: mockNotifySuccess,
  showError: mockNotifyError,
  showInfo: vi.fn(),
  showWarn: mockNotifyWarn,
}))

// 実 PrimeVue ConfirmationService はグローバル <ConfirmDialog/> を要するため useConfirm をモックする
mockNuxtImport('useConfirm', () => () => ({
  require: vi.fn(),
  close: vi.fn(),
}))

const mockHandleApiError = vi.fn()
mockNuxtImport('useErrorHandler', () => () => ({
  resolveMessage: (code: string) => code,
  handleApiError: mockHandleApiError,
  handleError: mockHandleApiError,
  getFieldErrors: () => ({}),
}))

function findByTestId<T extends Element = HTMLElement>(testId: string): T | null {
  return document.body.querySelector<T>(`[data-testid="${testId}"]`)
}

/** onMounted 内の並列 load（await 連鎖）を確実に流し切る。 */
async function flush() {
  await new Promise(r => setTimeout(r, 0))
  await new Promise(r => setTimeout(r, 0))
}

/** SlotTemplateSaveResponse 雛形（生成成功・非0件）。 */
function saveResponse(overrides: Partial<{
  generatedCount: number
  skippedExistingCount: number
  skippedClosedDayCount: number
  skippedOutsideHoursCount: number
  failed: boolean
}> = {}) {
  return {
    data: {
      template: { id: 'tpl-1' },
      generation: {
        generatedCount: 24,
        skippedExistingCount: 0,
        skippedClosedDayCount: 0,
        skippedOutsideHoursCount: 0,
        failed: false,
        ...overrides,
      },
    },
  }
}

beforeEach(() => {
  mockGetSlotTemplates.mockReset()
  mockGetLines.mockReset()
  mockCreateSlotTemplate.mockReset()
  mockUpdateSlotTemplate.mockReset()
  mockDeleteSlotTemplate.mockReset()
  mockListRecurringBlockedTimes.mockReset()
  mockCreateRecurringBlockedTime.mockReset()
  mockUpdateRecurringBlockedTime.mockReset()
  mockDeleteRecurringBlockedTime.mockReset()
  mockGetRecurringBlockedTimeImpact.mockReset()
  mockNotifySuccess.mockReset()
  mockNotifyError.mockReset()
  mockNotifyWarn.mockReset()
  mockGetLines.mockResolvedValue({ data: [] })
  // 既存テスト（定期予約不可を扱わないシナリオ）が想定外の警告トースト等で汚染されないよう、
  // 既定は「0件」で安定させる（onMounted の loadRecurringRules が必ず呼ぶため）。
  mockListRecurringBlockedTimes.mockResolvedValue({ data: [] })
  mockGetRecurringBlockedTimeImpact.mockResolvedValue({ data: { affectedCount: 0, reservations: [] } })
})

afterEach(() => {
  // Teleport された DOM のクリーンアップ
  document.body.querySelectorAll('.p-dialog').forEach(el => el.remove())
  document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
})


const LOCALES_DIR = resolve(dirname(fileURLToPath(import.meta.url)), '../../../../app/locales')
const LOCALES = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const KEYS = ['badge', 'staff', 'message', 'clear', 'cleared'] as const

function template(overrides: Record<string, unknown> = {}) {
  return {
    id: 'tpl-1',
    dayOfWeek: 'MON',
    startTime: '10:00:00',
    endTime: '11:00:00',
    capacity: 1,
    cellCount: 2,
    isActive: true,
    lineId: null,
    staffUserId: 55,
    staffName: 'Taro Yamada',
    staffAssignable: false,
    ...overrides,
  }
}

async function mountWith(templates: Record<string, unknown>[]) {
  mockGetSlotTemplates.mockResolvedValue({ data: { templates, meta: { totalTemplates: templates.length, limit: 500 } } })
  const wrapper = await mountSuspended(WeeklyScheduleManager, { props: { teamId: 'team-slug' } })
  await flush()
  return wrapper
}

async function openEditOf(wrapper: Awaited<ReturnType<typeof mountWith>>) {
  const editButton = wrapper.findAll('button').find(b => b.html().includes('pi-pencil'))
  expect(editButton).toBeDefined()
  await editButton!.trigger('click')
  await flush()
}

describe('WeeklyScheduleManager.vue — テンプレの担当者の警告（CMP-261216-1048 PR-3）', () => {
  it('STAFF-1: staffAssignable=false の行に警告の印と担当者名が出る', async () => {
    const wrapper = await mountWith([template()])
    const badge = wrapper.find('[data-testid="template-staff-warning-tpl-1"]')
    expect(badge.exists()).toBe(true)
    expect(badge.text()).toContain('Check staff')
    expect(wrapper.html()).toContain('Staff: Taro Yamada')
  })

  it('STAFF-2: staffAssignable が true・null・未定義の行には印を出さない', async () => {
    const wrapper = await mountWith([
      template({ id: 'tpl-ok', staffAssignable: true }),
      template({ id: 'tpl-none', staffUserId: null, staffName: null, staffAssignable: null }),
      template({ id: 'tpl-old', staffAssignable: undefined }),
    ])
    expect(wrapper.find('[data-testid^="template-staff-warning-"]').exists()).toBe(false)
  })

  it('STAFF-3: 印は折り返す行（flex-wrap）の中に置く（390px で行がはみ出さない）', async () => {
    const wrapper = await mountWith([template()])
    const badge = wrapper.find('[data-testid="template-staff-warning-tpl-1"]')
    expect(badge.element.closest('.flex-wrap')).not.toBeNull()
  })

  it('STAFF-4: 編集ダイアログに警告と「担当者を外す」が出て、押すと clearStaffUserId=true だけを送り一覧を読み直す', async () => {
    mockUpdateSlotTemplate.mockResolvedValue(saveResponse())
    const wrapper = await mountWith([template()])
    await openEditOf(wrapper)

    const message = findByTestId('template-staff-warning-message')
    expect(message).not.toBeNull()
    expect(message!.textContent).toContain('Taro Yamada')
    const clear = findByTestId<HTMLButtonElement>('template-staff-clear')
    expect(clear).not.toBeNull()
    const loadsBefore = mockGetSlotTemplates.mock.calls.length
    clear!.click()
    await flush()

    expect(mockUpdateSlotTemplate).toHaveBeenCalledTimes(1)
    expect(mockUpdateSlotTemplate).toHaveBeenCalledWith('team-slug', 'tpl-1', { clearStaffUserId: true })
    expect(mockNotifySuccess).toHaveBeenCalledWith('Staff removed')
    expect(mockGetSlotTemplates.mock.calls.length).toBeGreaterThan(loadsBefore)
    expect(findByTestId('template-staff-warning-message')).toBeNull()
  })

  it('STAFF-9: 外した後の同期生成が失敗（200・generation.failed=true）なら、通常の保存と同じ警告を出す（Codex 検分 P2）', async () => {
    mockUpdateSlotTemplate.mockResolvedValue(saveResponse({ failed: true, generatedCount: 0 }))
    const wrapper = await mountWith([template()])
    await openEditOf(wrapper)
    findByTestId<HTMLButtonElement>('template-staff-clear')!.click()
    await flush()

    expect(mockUpdateSlotTemplate).toHaveBeenCalledWith('team-slug', 'tpl-1', { clearStaffUserId: true })
    expect(mockNotifyWarn).toHaveBeenCalledWith(
      expect.any(String),
      'Slot creation failed for 1 of 1 days (the saved days are still active)',
    )
  })

  it('STAFF-10: 「担当者を外す」の途中は保存を始められない（同じテンプレへの PATCH を並行させない。Codex 検分 P2）', async () => {
    let resolveClear: (v: unknown) => void = () => {}
    mockUpdateSlotTemplate.mockImplementationOnce(() => new Promise((r) => { resolveClear = r }))
    const wrapper = await mountWith([template()])
    await openEditOf(wrapper)
    findByTestId<HTMLButtonElement>('template-staff-clear')!.click()
    await flush()
    const saveBtn = findByTestId<HTMLButtonElement>('template-save')!
    expect(saveBtn.disabled).toBe(true)
    saveBtn.click()
    await flush()
    expect(mockUpdateSlotTemplate).toHaveBeenCalledTimes(1)
    resolveClear(saveResponse())
    await flush()
  })

  it('STAFF-11: 保存の途中は「担当者を外す」を始められない（同じテンプレへの PATCH を並行させない。Codex 検分 P2）', async () => {
    let resolveSave: (v: unknown) => void = () => {}
    mockUpdateSlotTemplate.mockImplementationOnce(() => new Promise((r) => { resolveSave = r }))
    const wrapper = await mountWith([template()])
    await openEditOf(wrapper)
    findByTestId<HTMLButtonElement>('template-save')!.click()
    await flush()
    const clearBtn = findByTestId<HTMLButtonElement>('template-staff-clear')!
    expect(clearBtn.disabled).toBe(true)
    clearBtn.click()
    await flush()
    expect(mockUpdateSlotTemplate).toHaveBeenCalledTimes(1)
    resolveSave(saveResponse())
    await flush()
  })

  it('STAFF-5: 外すのに失敗したら handleApiError に渡し、成功の通知は出さない', async () => {
    const error = { data: { error: { code: 'RESERVATION_036' } } }
    mockUpdateSlotTemplate.mockRejectedValue(error)
    const wrapper = await mountWith([template()])
    await openEditOf(wrapper)
    findByTestId<HTMLButtonElement>('template-staff-clear')!.click()
    await flush()

    expect(mockHandleApiError).toHaveBeenCalledWith(error)
    expect(mockNotifySuccess).not.toHaveBeenCalled()
  })

  it('STAFF-6: 担当者になれる人のテンプレの編集では警告も外すボタンも出さない（担当者を選ぶ UI も無い）', async () => {
    const wrapper = await mountWith([template({ staffAssignable: true })])
    await openEditOf(wrapper)
    expect(findByTestId('template-staff-warning-message')).toBeNull()
    expect(findByTestId('template-staff-clear')).toBeNull()
    expect(document.body.querySelector('[data-testid="template-staff-select"]')).toBeNull()
  })

  it('STAFF-7: 編集ダイアログは画面幅を超えない（390px）', async () => {
    const wrapper = await mountWith([template()])
    await openEditOf(wrapper)
    const dialog = findByTestId('template-staff-warning-message')!.closest('.p-dialog') as HTMLElement | null
    expect(dialog).not.toBeNull()
    expect(dialog!.getAttribute('style') ?? '').toMatch(/max-width:\s*(9\d|100)vw/)
  })

  it('STAFF-8: 文言は 6 言語の辞書にあり、ja 以外に日本語を置かない', () => {
    for (const locale of LOCALES) {
      const raw = readFileSync(resolve(LOCALES_DIR, locale, 'reservation.json'), 'utf-8').replace(/^\uFEFF/, '')
      const dict = JSON.parse(raw) as { reservation: { template: { staff_warning?: Record<string, string> } } }
      const warning = dict.reservation.template.staff_warning
      expect(warning, locale).toBeDefined()
      for (const key of KEYS) {
        expect(warning![key], `${locale}.${key}`).toBeTruthy()
        if (locale !== 'ja') expect(warning![key], `${locale}.${key}`).not.toMatch(/[ぁ-ゖァ-ヶ]/)
      }
      expect(warning!.staff).toContain('{name}')
      expect(warning!.message).toContain('{name}')
    }
  })
})
