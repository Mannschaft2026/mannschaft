import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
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

async function mountPage(showDialog = false) {
  const dialog = showDialog
    ? { props: ['visible'], template: '<div v-if="visible" role="dialog"><slot /></div>' }
    : true
  const wrapper = await mountSuspended(Page, {
    global: { stubs: { PageHeader: true, PageLoading: true, Dialog: dialog, HourlyRateAmountInput: true, DashboardEmptyState: true } },
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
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
