import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import DataTable from 'primevue/datatable'
import DatePicker from 'primevue/datepicker'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'
import Page from './hourly-rate.vue'

/**
 * チーム設定 > 時給設定の権限による出し分け（CMP-261125-2114）。
 * 閲覧は ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN・時給閲覧切替が ON の DEPUTY_ADMIN。
 * 登録・変更（編集ボタン）は ADMIN と MANAGE_SHIFTS 付き DEPUTY_ADMIN だけ。
 */
const mocks = vi.hoisted(() => ({
  loadPermissions: vi.fn(),
  loadAll: vi.fn(),
  getTeam: vi.fn(),
  handleApiError: vi.fn(),
  markDenied: vi.fn(),
  setHourlyRate: vi.fn(),
  markIfDenied: vi.fn(() => false),
  notifyError: vi.fn(),
}))
const perm = { canViewHourlyRate: ref(true), canManageShift: ref(true) }

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-a' }, query: {} }))
mockNuxtImport('useNotification', () => () => ({ error: mocks.notifyError, success: vi.fn() }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError, getFieldErrors: () => ({}) }))
mockNuxtImport('useScopeNotFound', () => () => ({ markDenied: mocks.markDenied, markIfDenied: mocks.markIfDenied }))
mockNuxtImport('useShiftPermission', () => () => ({ ...perm, loadPermissions: mocks.loadPermissions }))
vi.mock('~/composables/shift/useHourlyRateMemberPage', async (importOriginal) => {
  const original = await importOriginal<typeof import('~/composables/shift/useHourlyRateMemberPage')>()
  return { ...original, useHourlyRateMemberPage: () => ({ loadAll: mocks.loadAll }) }
})

vi.mock('~/composables/shift/useShiftHourlyRateApi', async (importOriginal) => {
  const original = await importOriginal<typeof import('~/composables/shift/useShiftHourlyRateApi')>()
  return {
    ...original,
    useShiftHourlyRateApi: () => ({ getHourlyRate: async () => [], setHourlyRate: mocks.setHourlyRate }),
  }
})

/** realAmountInput: 金額欄を実物で描画し、打鍵と欄を離れる操作から確かめる。 */
async function mountPage(showDialog = false, realAmountInput = false) {
  const dialog = showDialog
    ? { props: ['visible'], template: '<div v-if="visible" role="dialog"><slot /></div>' }
    : true
  const wrapper = await mountSuspended(Page, {
    global: { stubs: { PageHeader: true, PageLoading: true, Dialog: dialog, HourlyRateAmountInput: !realAmountInput, DashboardEmptyState: true } },
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  // clearAllMocks は Once の予約を消さないので、一覧の取得は作り直す
  mocks.loadAll.mockReset()
  mocks.markIfDenied.mockReturnValue(false)
  perm.canViewHourlyRate.value = true
  perm.canManageShift.value = true
  mocks.loadPermissions.mockResolvedValue({ ok: true })
  mocks.getTeam.mockResolvedValue({ data: { numericId: 10 } })
  mocks.loadAll.mockResolvedValue({
    rows: [{ member: { userId: 7, displayName: '山田太郎' }, rate: { hourlyRate: '1200', effectiveFrom: '2026-11-01' } }],
    totalElements: 1,
  })
})

describe('時給設定画面の権限による出し分け', () => {
  it('管理操作ができる人には編集ボタンを出し、閲覧専用の案内は出さない', async () => {
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="hourly-rate-edit-7"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="hourly-rate-readonly-notice"]').exists()).toBe(false)
  })

  it('時給閲覧切替が ON の副管理者（MANAGE_SHIFTS 無し）には一覧だけを見せ、編集ボタンを出さない', async () => {
    perm.canManageShift.value = false
    const wrapper = await mountPage()
    expect(mocks.loadAll).toHaveBeenCalled()
    expect(wrapper.text()).toContain('山田太郎')
    expect(wrapper.find('[data-testid="hourly-rate-edit-7"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="hourly-rate-readonly-notice"]').exists()).toBe(true)
  })

  it('閲覧できない人（切替 OFF の副管理者など）は URL 直打ちでも一覧を取得せず共通の「見つかりません」にする', async () => {
    perm.canViewHourlyRate.value = false
    perm.canManageShift.value = false
    await mountPage()
    expect(mocks.loadAll).not.toHaveBeenCalled()
    expect(mocks.markDenied).toHaveBeenCalledTimes(1)
  })

  it('権限の取得に失敗したら一覧を取得しない（権限なしに倒して握りつぶさず通知する）', async () => {
    mocks.loadPermissions.mockResolvedValue({ ok: false, error: new Error('x') })
    await mountPage()
    expect(mocks.loadAll).not.toHaveBeenCalled()
  })
})

describe('CMP-261010-1814 取得失敗時の表示を他画面の共通「見つかりません」と揃える', () => {
  it('チーム詳細の取得が 403/404 なら、ページ共通のゲートが共通の「見つかりません」を出し、権限・時給の取得もトーストもしない', async () => {
    const error = Object.assign(new Error('denied'), { statusCode: 403, response: { status: 403 } })
    mocks.getTeam.mockRejectedValue(error)
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(mocks.loadPermissions).not.toHaveBeenCalled()
    expect(mocks.loadAll).not.toHaveBeenCalled()
    expect(mocks.notifyError).not.toHaveBeenCalled()
    expect(mocks.handleApiError).not.toHaveBeenCalled()
  })

  it('権限の取得が 403/404 でも共通の「見つかりません」へ渡し、トーストを出さない', async () => {
    const error = Object.assign(new Error('denied'), { statusCode: 404 })
    mocks.loadPermissions.mockResolvedValue({ ok: false, error })
    mocks.markIfDenied.mockReturnValue(true)
    await mountPage()
    expect(mocks.markIfDenied).toHaveBeenCalledWith(error)
    expect(mocks.notifyError).not.toHaveBeenCalled()
  })

  it('5xx は「見つかりません」にせず、ゲートのエラー処理（トースト）で知らせ、本文を取得しない', async () => {
    mocks.getTeam.mockRejectedValue(Object.assign(new Error('boom'), { statusCode: 500, response: { status: 500 } }))
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(mocks.handleApiError).toHaveBeenCalledTimes(1)
    expect(mocks.loadPermissions).not.toHaveBeenCalled()
    expect(mocks.loadAll).not.toHaveBeenCalled()
  })
})

describe('CMP-260910-1557 時給の適用開始日', () => {
  it('入力途中の適用日で登録せず、修正した日付をそのまま送る', async () => {
    applyDatePickerManualInputFix(DatePicker)
    mocks.setHourlyRate.mockResolvedValue({})
    const wrapper = await mountPage(true)
    try {
      await wrapper.get('[data-testid="hourly-rate-edit-7"]').trigger('click')
      const input = wrapper.getComponent(DatePicker).get('input')
      await input.setValue('2026-12-25')
      await input.setValue('2026-12-')
      await input.trigger('blur')
      await wrapper.get('form').trigger('submit')
      await flushPromises()
      expect(mocks.setHourlyRate).not.toHaveBeenCalled()
      expect(wrapper.find('#hourly-rate-effective-from-error').exists()).toBe(true)
      expect(input.attributes('aria-describedby')).toBe('hourly-rate-effective-from-error')
      expect(input.attributes('id')).toBe('hourly-rate-effective-from-input')

      await input.setValue('2026-12-30')
      await wrapper.get('form').trigger('submit')
      await flushPromises()
      expect(mocks.setHourlyRate).toHaveBeenCalledExactlyOnceWith(10, {
        userId: 7,
        hourlyRate: 1200,
        effectiveFrom: '2026-12-30',
      })
    } finally {
      wrapper.unmount()
    }
  })
})

// テスト環境の表示言語は en
type Rate = { hourlyRate: string, effectiveFrom: string }
function row(userId: number, rate: Rate | null, upcoming: Rate | null) {
  return { member: { userId, displayName: `メンバー${userId}` }, rate, upcoming }
}
function list(rows: ReturnType<typeof row>[]) {
  return { rows, totalElements: rows.length }
}
const current: Rate = { hourlyRate: '1200', effectiveFrom: '2026-11-01' }
const future: Rate = { hourlyRate: '1300', effectiveFrom: '2027-01-15' }
const LOAD_ERROR = '[data-testid="hourly-rate-load-error"]'
const httpError = (statusCode: number) => Object.assign(new Error(String(statusCode)), { statusCode })

describe('CMP-261014-1426 適用開始前の時給の表示', () => {
  it('現在の時給が無く未来の時給がある人は「未設定」ではなく適用開始前・金額・開始日を出す', async () => {
    mocks.loadAll.mockResolvedValue(list([row(1, null, future)]))
    const wrapper = await mountPage()
    const cell = wrapper.get('[data-testid="hourly-rate-upcoming"]')
    expect(cell.text()).toContain('Not yet in effect')
    expect(cell.text()).toContain('1,300 JPY/h')
    expect(wrapper.get('[data-testid="hourly-rate-upcoming-from"]').text()).toBe('2027-01-15')
    expect(wrapper.find('[data-testid="hourly-rate-unset"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="hourly-rate-missing-banner"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="hourly-rate-upcoming-banner"]').text()).toContain('1 member(s)')
  })

  it('未設定の警告は適用開始前の人を数えず、現在の時給がある人・未来も無い人の表示は従来どおり', async () => {
    mocks.loadAll.mockResolvedValue(list([row(1, current, null), row(2, null, future), row(3, null, null), row(4, null, null)]))
    const wrapper = await mountPage()
    expect(wrapper.get('[data-testid="hourly-rate-missing-banner"]').text()).toContain('2 member(s)')
    expect(wrapper.get('[data-testid="hourly-rate-upcoming-banner"]').text()).toContain('1 member(s)')
    expect(wrapper.findAll('[data-testid="hourly-rate-value"]')).toHaveLength(1)
    expect(wrapper.findAll('[data-testid="hourly-rate-unset"]')).toHaveLength(2)
    expect(wrapper.findAll('[data-testid="hourly-rate-upcoming"]')).toHaveLength(1)
  })

  it('適用開始前の人が 0 名なら案内を出さない', async () => {
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="hourly-rate-upcoming-banner"]').exists()).toBe(false)
  })

  it('101 人以上でも人数は全体で数え、ページ送りで取り直さない', async () => {
    mocks.loadAll.mockResolvedValue(list(Array.from({ length: 101 }, (_, i) => row(i + 1, null, i === 100 ? future : null))))
    const wrapper = await mountPage()
    expect(wrapper.get('[data-testid="hourly-rate-upcoming-banner"]').text()).toContain('1 member(s)')
    expect(wrapper.get('[data-testid="hourly-rate-missing-banner"]').text()).toContain('100 member(s)')
    expect(wrapper.find('[data-testid="hourly-rate-upcoming"]').exists()).toBe(false)
    wrapper.getComponent(DataTable).vm.$emit('page', { page: 1 })
    await flushPromises()
    expect(wrapper.find('[data-testid="hourly-rate-upcoming"]').exists()).toBe(true)
    expect(mocks.loadAll).toHaveBeenCalledTimes(1)
  })

  it('未来の時給を登録・同日訂正した直後に金額・開始日・人数が更新される', async () => {
    applyDatePickerManualInputFix(DatePicker)
    mocks.setHourlyRate.mockResolvedValue({})
    mocks.loadAll
      .mockResolvedValueOnce(list([row(7, null, null)]))
      .mockResolvedValueOnce(list([row(7, null, future)]))
      .mockResolvedValueOnce(list([row(7, null, { hourlyRate: '1400', effectiveFrom: '2027-01-15' })]))
    const wrapper = await mountPage(true)
    const save = async (amount: number) => {
      await wrapper.get('[data-testid="hourly-rate-edit-7"]').trigger('click')
      wrapper.getComponent({ name: 'HourlyRateAmountInput' }).vm.$emit('update:modelValue', amount)
      await wrapper.getComponent(DatePicker).get('input').setValue('2027-01-15')
      await wrapper.get('form').trigger('submit')
      await flushPromises()
    }
    try {
      await save(1300)
      expect(mocks.setHourlyRate).toHaveBeenNthCalledWith(1, 10, { userId: 7, hourlyRate: 1300, effectiveFrom: '2027-01-15' })
      expect(wrapper.get('[data-testid="hourly-rate-upcoming"]').text()).toContain('1,300 JPY/h')
      expect(wrapper.get('[data-testid="hourly-rate-upcoming-from"]').text()).toBe('2027-01-15')
      expect(wrapper.get('[data-testid="hourly-rate-upcoming-banner"]').text()).toContain('1 member(s)')
      expect(wrapper.find('[data-testid="hourly-rate-missing-banner"]').exists()).toBe(false)

      await save(1400)
      expect(mocks.setHourlyRate).toHaveBeenNthCalledWith(2, 10, { userId: 7, hourlyRate: 1400, effectiveFrom: '2027-01-15' })
      expect(mocks.setHourlyRate).toHaveBeenCalledTimes(2)
      expect(wrapper.get('[data-testid="hourly-rate-upcoming"]').text()).toContain('1,400 JPY/h')
      expect(wrapper.get('[data-testid="hourly-rate-upcoming-from"]').text()).toBe('2027-01-15')
      expect(wrapper.get('[data-testid="hourly-rate-upcoming-banner"]').text()).toContain('1 member(s)')
    } finally {
      wrapper.unmount()
    }
  })
})

describe('CMP-261014-1426 一覧の取得失敗', () => {
  it('5xx なら一覧・人数を出さず、再試行で取り直せる', async () => {
    mocks.loadAll.mockRejectedValueOnce(httpError(500)).mockResolvedValueOnce(list([row(1, null, future)]))
    const wrapper = await mountPage()
    expect(wrapper.find(LOAD_ERROR).exists()).toBe(true)
    expect(wrapper.find('[data-testid="hourly-rate-table"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="hourly-rate-missing-banner"]').exists()).toBe(false)
    await wrapper.get('[data-testid="hourly-rate-load-error-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.find(LOAD_ERROR).exists()).toBe(false)
    expect(wrapper.find('[data-testid="hourly-rate-upcoming"]').exists()).toBe(true)
  })

  it('保存後の取り直しに失敗したら、古い行・人数・警告を残さない', async () => {
    mocks.setHourlyRate.mockResolvedValue({})
    mocks.loadAll
      .mockResolvedValueOnce(list([row(7, null, null), row(8, null, future)]))
      .mockRejectedValueOnce(httpError(500))
    const wrapper = await mountPage(true)
    await wrapper.get('[data-testid="hourly-rate-edit-7"]').trigger('click')
    wrapper.getComponent({ name: 'HourlyRateAmountInput' }).vm.$emit('update:modelValue', 1300)
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(wrapper.find(LOAD_ERROR).exists()).toBe(true)
    expect(wrapper.text()).not.toContain('メンバー7')
    expect(wrapper.find('[data-testid="hourly-rate-missing-banner"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="hourly-rate-upcoming-banner"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('5xx は共通クライアントがトーストを出すので、画面側では出さない', async () => {
    mocks.loadAll.mockRejectedValue(httpError(500))
    const wrapper = await mountPage()
    expect(wrapper.find(LOAD_ERROR).exists()).toBe(true)
    expect(mocks.notifyError).not.toHaveBeenCalled()
  })

  it('通信断は画面側で 1 回だけトーストを出し、取得失敗の表示も出す', async () => {
    mocks.loadAll.mockRejectedValue(Object.assign(new Error('Failed to fetch'), { name: 'FetchError' }))
    const wrapper = await mountPage()
    expect(wrapper.find(LOAD_ERROR).exists()).toBe(true)
    expect(mocks.notifyError).toHaveBeenCalledTimes(1)
  })

  it.each([403, 404])('%s は共通の「見つかりません」へ渡し、取得失敗の表示もトーストも出さない', async (status) => {
    const error = httpError(status)
    mocks.loadAll.mockRejectedValue(error)
    mocks.markIfDenied.mockReturnValue(true)
    const wrapper = await mountPage()
    expect(mocks.markIfDenied).toHaveBeenCalledWith(error)
    expect(wrapper.find(LOAD_ERROR).exists()).toBe(false)
    expect(mocks.notifyError).not.toHaveBeenCalled()
  })
})

describe('CMP-261014-1426 基準日はチームのタイムゾーン', () => {
  afterEach(() => {
    vi.useRealTimers()
  })

  // 2026-12-31T12:00Z は +14 では 1/1、-11 では 12/31。端末の TZ がどこでも両方には一致しない。
  it.each([
    ['Pacific/Kiritimati', '2026-12-31T12:00:00Z', '2027-01-01'],
    ['Pacific/Pago_Pago', '2026-12-31T12:00:00Z', '2026-12-31'],
    [undefined, '2026-12-31T20:00:00Z', '2027-01-01'],
  ])('チーム TZ %s の %s では基準日 %s で 1 回だけ取得する', async (timezone, instant, expected) => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date(instant))
    mocks.getTeam.mockResolvedValue({ data: { numericId: 10, timezone } })
    await mountPage()
    expect(mocks.loadAll).toHaveBeenCalledExactlyOnceWith('team-a', 10, expected)
  })

  // 端末の TZ がどこでも、+14 と -11 の両方の「今日」には一致しない。
  it.each([
    ['Pacific/Kiritimati', '2027-01-01'],
    ['Pacific/Pago_Pago', '2026-12-31'],
  ])('登録ダイアログの適用開始日の初期値はチーム TZ %s の今日（%s）', async (timezone, expected) => {
    applyDatePickerManualInputFix(DatePicker)
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-12-31T12:00:00Z'))
    mocks.getTeam.mockResolvedValue({ data: { numericId: 10, timezone } })
    mocks.setHourlyRate.mockResolvedValue({})
    const wrapper = await mountPage(true)
    try {
      await wrapper.get('[data-testid="hourly-rate-edit-7"]').trigger('click')
      const input = wrapper.getComponent(DatePicker).get('input').element as HTMLInputElement
      expect(input.value).toBe(expected)
      await wrapper.get('form').trigger('submit')
      await flushPromises()
      expect(mocks.setHourlyRate).toHaveBeenCalledExactlyOnceWith(10, {
        userId: 7,
        hourlyRate: 1200,
        effectiveFrom: expected,
      })
    } finally {
      wrapper.unmount()
    }
  })
})

describe('CMP-261014-1426 AC-9 適用開始前の時給の編集', () => {
  afterEach(() => {
    vi.useRealTimers()
  })

  async function open(wrapper: Awaited<ReturnType<typeof mountPage>>, userId: number) {
    await wrapper.get(`[data-testid="hourly-rate-edit-${userId}"]`).trigger('click')
    return {
      amount: wrapper.getComponent({ name: 'HourlyRateAmountInput' }),
      date: wrapper.getComponent(DatePicker).get('input'),
    }
  }
  const dateValue = (input: { element: Element }) => (input.element as HTMLInputElement).value

  // (a)(c): 端末の TZ がどこでも、チーム TZ の「今日」が前後しても、予定の開始日はそのまま。
  it.each(['Asia/Tokyo', 'Pacific/Kiritimati', 'Pacific/Pago_Pago'])(
    '適用開始前の行は「編集」で、開くと予定の金額と開始日が入り、金額だけ直すと同じ日の訂正になる（チーム TZ %s）',
    async (timezone) => {
      applyDatePickerManualInputFix(DatePicker)
      vi.useFakeTimers({ toFake: ['Date'] })
      vi.setSystemTime(new Date('2026-12-31T12:00:00Z'))
      mocks.getTeam.mockResolvedValue({ data: { numericId: 10, timezone } })
      mocks.setHourlyRate.mockResolvedValue({})
      mocks.loadAll.mockResolvedValue(list([row(7, null, future)]))
      const wrapper = await mountPage(true)
      try {
        const button = wrapper.get('[data-testid="hourly-rate-edit-7"]')
        expect(button.text()).toBe('Edit')
        expect(button.find('.pi-pencil').exists()).toBe(true)

        const dialog = await open(wrapper, 7)
        expect(dialog.amount.props('modelValue')).toBe(1300)
        expect(dateValue(dialog.date)).toBe('2027-01-15')

        dialog.amount.vm.$emit('update:modelValue', 1400)
        await wrapper.get('form').trigger('submit')
        await flushPromises()
        expect(mocks.setHourlyRate).toHaveBeenCalledExactlyOnceWith(10, {
          userId: 7,
          hourlyRate: 1400,
          effectiveFrom: '2027-01-15',
        })
      } finally {
        wrapper.unmount()
      }
    },
  )

  // (b)
  it.each([
    ['現在の時給がある行', current, 'Edit', '.pi-pencil', 1200],
    ['未設定の行', null, 'Set', '.pi-plus', null],
  ])('%sのボタンと初期値（チームの今日）は従来どおり', async (_, rate, label, icon, amount) => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-12-31T12:00:00Z'))
    mocks.getTeam.mockResolvedValue({ data: { numericId: 10, timezone: 'Pacific/Kiritimati' } })
    mocks.loadAll.mockResolvedValue(list([row(7, rate, null)]))
    const wrapper = await mountPage(true)
    try {
      const button = wrapper.get('[data-testid="hourly-rate-edit-7"]')
      expect(button.text()).toBe(label)
      expect(button.find(icon).exists()).toBe(true)

      const dialog = await open(wrapper, 7)
      expect(dialog.amount.props('modelValue')).toBe(amount)
      expect(dateValue(dialog.date)).toBe('2027-01-01')
    } finally {
      wrapper.unmount()
    }
  })
})

describe('CMP-261223-1612 時給の上限 100,000 円', () => {
  const ERROR = '[data-testid="hourly-rate-error"]'
  type Wrapper = Awaited<ReturnType<typeof mountPage>>
  let wrapper: Wrapper

  afterEach(() => {
    wrapper.unmount()
  })

  async function openDialog(rows = [row(7, null, null)]) {
    applyDatePickerManualInputFix(DatePicker)
    mocks.loadAll.mockResolvedValue(list(rows))
    mocks.setHourlyRate.mockResolvedValue({})
    wrapper = await mountPage(true, true)
    await wrapper.get('[data-testid="hourly-rate-edit-7"]').trigger('click')
    await flushPromises()
  }
  const amount = () => wrapper.get('input#hourly-rate-input, #hourly-rate-input input')
  const amountText = () => (amount().element as HTMLInputElement).value
  /** 欄の中身をすべて選んでから 1 文字ずつ打つ。欄は離れない。 */
  async function type(text: string) {
    const element = amount().element as HTMLInputElement
    await amount().trigger('focus')
    element.setSelectionRange(0, element.value.length)
    for (const key of text) await amount().trigger('keypress', { key })
  }
  async function leave() {
    await amount().trigger('blur')
    await flushPromises()
  }
  async function submit() {
    await wrapper.get('form').trigger('submit')
    await flushPromises()
  }
  function expectLimitError() {
    const error = wrapper.find(ERROR)
    expect(error.exists()).toBe(true)
    expect(error.text()).toContain('100,000')
    expect(amount().attributes('aria-describedby')).toBe(error.attributes('id'))
  }

  it('AC-7: 100001 と打って欄を離れると上限の案内が出て値は残り、そのまま保存しても送信しない', async () => {
    await openDialog()
    await type('100001')
    await leave()
    expectLimitError()
    expect(amountText()).toContain('100,001')

    await submit()
    expectLimitError()
    expect(amountText()).toContain('100,001')
    expect(mocks.setHourlyRate).not.toHaveBeenCalled()
  })

  it('AC-7: 欄の中で Enter を押して送信しても、超過なら送信せず上限の案内を出す', async () => {
    await openDialog()
    await type('100001')
    await amount().trigger('keydown', { code: 'Enter', key: 'Enter' })
    await submit()
    expect(mocks.setHourlyRate).not.toHaveBeenCalled()
    expectLimitError()
  })

  it('AC-8: 上限ちょうどは案内を出さずに保存できる', async () => {
    await openDialog()
    await type('100000')
    await leave()
    expect(wrapper.find(ERROR).exists()).toBe(false)
    await submit()
    expect(mocks.setHourlyRate).toHaveBeenCalledExactlyOnceWith(10, expect.objectContaining({ userId: 7, hourlyRate: 100000 }))
  })

  it('AC-8: 打ち直すと案内と aria-describedby が消え、再び超過して離れると再表示される', async () => {
    await openDialog()
    await type('100001')
    await leave()
    expectLimitError()

    await type('1')
    expect(wrapper.find(ERROR).exists()).toBe(false)
    expect(amount().attributes('aria-describedby')).toBeUndefined()

    await type('200000')
    await leave()
    expectLimitError()
    expect(amountText()).toContain('200,000')
  })

  it('AC-12: 既存の上限超過の時給は一覧と欄に元額で出て、そのままでは保存できず、上限額へは開始日を保って訂正できる', async () => {
    await openDialog([row(7, null, { hourlyRate: '150000.00', effectiveFrom: '2027-01-15' })])
    expect(wrapper.get('[data-testid="hourly-rate-upcoming"]').text()).toContain('150,000 JPY/h')
    expect(amountText()).toContain('150,000')

    await submit()
    expect(mocks.setHourlyRate).not.toHaveBeenCalled()
    expectLimitError()

    await type('100000')
    await leave()
    await submit()
    expect(mocks.setHourlyRate).toHaveBeenCalledExactlyOnceWith(10, { userId: 7, hourlyRate: 100000, effectiveFrom: '2027-01-15' })
  })

  it.each([
    ['案内が無い状態', false],
    ['上限の案内が出ている状態', true],
  ])('%sから負数を逐次打鍵しても負号が消えず、保存しない', async (_, withError) => {
    await openDialog([row(7, { hourlyRate: '1150', effectiveFrom: '2026-11-01' }, null)])
    if (withError) {
      await type('100001')
      await leave()
      expectLimitError()
    }
    await type('-1200')
    await leave()
    expect(amountText()).toContain('-')
    await submit()
    expect(mocks.setHourlyRate).not.toHaveBeenCalled()
    expect(wrapper.find(ERROR).text()).toContain('1 or more')
  })

  /** IME 変換で欄の全体を置き換える。PrimeVue はこの経路で input を emit しない。 */
  async function imeReplace(text: string) {
    await amount().trigger('focus')
    await amount().trigger('compositionstart')
    await amount().trigger('keydown', { key: 'Process', keyCode: 229, isComposing: true })
    ;(amount().element as HTMLInputElement).value = text
    await amount().trigger('input', { isComposing: true })
    await amount().trigger('compositionend', { data: text })
  }

  it('AC-8: 上限の案内が出たあと IME で正常な金額に置き換えて離れると、案内と aria-describedby が消える', async () => {
    await openDialog()
    await type('100001')
    await leave()
    expectLimitError()

    await imeReplace('1200')
    await leave()
    expect(amountText()).toContain('1,200')
    expect(wrapper.find(ERROR).exists()).toBe(false)
    expect(amount().attributes('aria-describedby')).toBeUndefined()
  })

  it('保存時に出た案内は、値が同じ問題のまま欄を離れても残り、直して離れると消える', async () => {
    await openDialog()
    await type('0')
    await leave()
    expect(wrapper.find(ERROR).exists()).toBe(false)
    await submit()
    expect(wrapper.find(ERROR).text()).toContain('1 or more')

    await amount().trigger('focus')
    await leave()
    expect(wrapper.find(ERROR).text()).toContain('1 or more')

    await imeReplace('1200')
    await leave()
    expect(wrapper.find(ERROR).exists()).toBe(false)
  })

  it('AC-13: 保存に失敗してもダイアログと入力値が残り、もう一度保存できる', async () => {
    await openDialog()
    mocks.setHourlyRate.mockReset()
    mocks.setHourlyRate.mockRejectedValueOnce(httpError(500)).mockResolvedValueOnce({})
    await type('1200')
    await leave()
    await submit()
    expect(mocks.notifyError).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[role="dialog"]').exists()).toBe(true)
    expect(amountText()).toContain('1,200')

    await submit()
    expect(mocks.setHourlyRate).toHaveBeenCalledTimes(2)
    expect(mocks.setHourlyRate).toHaveBeenLastCalledWith(10, expect.objectContaining({ userId: 7, hourlyRate: 1200 }))
    expect(wrapper.find('[role="dialog"]').exists()).toBe(false)
  })
})
