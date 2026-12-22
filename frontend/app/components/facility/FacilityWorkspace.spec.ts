// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import FacilityWorkspace from './FacilityWorkspace.vue'

const state = vi.hoisted(() => ({
  getFacilities: vi.fn(),
  createFacility: vi.fn(),
  getFacilityRates: vi.fn(),
  updateFacilityRates: vi.fn(),
  createBooking: vi.fn(),
  markIfDenied: vi.fn(),
  handleApiError: vi.fn(),
}))
mockNuxtImport('useFacilityApi', () => () => state)
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: state.markIfDenied }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: state.handleApiError }))

const facility = { id: 7, name: '会議室', facilityType: 'MEETING_ROOM', capacity: 10, ratePerSlot: 100, autoApprove: true, isActive: true }
const existingRates = [
  { id: 1, facilityId: 7, dayType: 'WEEKDAY', timeFrom: '09:00:00', timeTo: '12:00:00', ratePerSlot: 100 },
  { id: 2, facilityId: 7, dayType: 'WEEKDAY', timeFrom: '12:00:00', timeTo: '18:00:00', ratePerSlot: 200 },
]
const wrappers: ReturnType<typeof mount>[] = []
async function render(scopeType: 'team' | 'organization', canManage: boolean, canBook = true) {
  const wrapper = mount(FacilityWorkspace, {
    props: { scopeType, scopeId: 'scope-1', canManage, canBook },
    global: {
      plugins: [createI18n({ legacy: false, locale: 'ja', missingWarn: false, fallbackWarn: false, messages: { ja: {}, en: {}, zh: {}, ko: {}, es: {}, de: {} } })],
      stubs: {
        ScopeNotFound: { template: '<div data-testid="scope-not-found" />' },
        PageHeader: true,
        DashboardErrorState: { emits: ['retry'], template: `<button data-testid="facility-retry" @click="$emit('retry')" />` },
      },
    },
  })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}
const byId = (id: string) => `[data-testid="${id}"]`

beforeEach(() => {
  vi.clearAllMocks()
  state.getFacilities.mockReset().mockResolvedValue({ data: [facility] })
  state.createFacility.mockReset().mockResolvedValue({ data: facility })
  state.getFacilityRates.mockReset().mockResolvedValue({ data: existingRates })
  state.updateFacilityRates.mockReset().mockResolvedValue({ data: existingRates })
  state.createBooking.mockReset().mockResolvedValue({ data: { id: 5, facilityId: 7, bookingDate: '2027-01-01', timeFrom: '10:00:00', timeTo: '11:00:00', totalFee: 1000, status: 'CONFIRMED' } })
  state.markIfDenied.mockReset().mockImplementation((e: { statusCode?: number }) => e.statusCode === 403 || e.statusCode === 404)
})
afterEach(() => { for (const w of wrappers.splice(0)) w.unmount() })

describe.each(['team', 'organization'] as const)('%s 共用施設', (scope) => {
  it('施設作成をキャンセルすると未保存の入力を破棄する', async () => {
    const w = await render(scope, true)
    await w.get(byId('facility-create-open')).trigger('click')
    await w.get(byId('facility-name')).setValue('未保存の施設')
    await w.get(byId('facility-capacity')).setValue(20)
    await w.get(byId('facility-base-rate')).setValue(500)
    await w.get(byId('facility-create-cancel')).trigger('click')
    expect(w.find(byId('facility-create-form')).exists()).toBe(false)
    expect(state.createFacility).not.toHaveBeenCalled()

    await w.get(byId('facility-create-open')).trigger('click')
    expect(w.get<HTMLInputElement>(byId('facility-name')).element.value).toBe('')
    expect(w.get<HTMLInputElement>(byId('facility-capacity')).element.value).toBe('1')
    expect(w.get<HTMLInputElement>(byId('facility-base-rate')).element.value).toBe('0')
  })

  it('同じ施設でも予約をキャンセルした入力は再表示しない', async () => {
    const w = await render(scope, false)
    await w.get(byId('facility-book-open-7')).trigger('click')
    await w.get(byId('facility-date')).setValue('2027-01-01')
    await w.get(byId('facility-start')).setValue('10:00')
    await w.get(byId('facility-end')).setValue('11:00')
    await w.get(byId('facility-book-cancel')).trigger('click')
    expect(w.find(byId('facility-book-form')).exists()).toBe(false)
    expect(state.createBooking).not.toHaveBeenCalled()

    await w.get(byId('facility-book-open-7')).trigger('click')
    expect(w.get<HTMLInputElement>(byId('facility-date')).element.value).toBe('')
    expect(w.get<HTMLInputElement>(byId('facility-start')).element.value).toBe('')
    expect(w.get<HTMLInputElement>(byId('facility-end')).element.value).toBe('')
  })

  it.each([403, 404])('一覧 API の拒否 %i は空一覧や作成導線にせず存在秘匿へ渡す', async (statusCode) => {
    state.getFacilities.mockRejectedValueOnce({ statusCode })
    const w = await render(scope, true)
    expect(state.getFacilities).toHaveBeenCalledWith(scope, 'scope-1')
    expect(state.markIfDenied).toHaveBeenCalledWith({ statusCode })
    expect(w.find(byId('scope-not-found')).exists()).toBe(true)
    expect(w.find(byId('facility-empty')).exists()).toBe(false)
    expect(w.find(byId('facility-create-open')).exists()).toBe(false)
  })

  it('一覧 API の障害は空一覧にせず再試行する', async () => {
    state.getFacilities.mockRejectedValueOnce({ statusCode: 503 })
    const w = await render(scope, true)
    expect(w.find(byId('facility-error')).exists()).toBe(true)
    expect(w.find(byId('facility-empty')).exists()).toBe(false)
    await w.get(byId('facility-retry')).trigger('click')
    await flushPromises()
    expect(state.getFacilities).toHaveBeenCalledTimes(2)
    expect(w.text()).toContain('会議室')
  })

  it('閲覧のみのロールは管理・予約の操作を見られない', async () => {
    const w = await render(scope, false, false)
    expect(w.text()).toContain('会議室')
    expect(w.find(byId('facility-create-open')).exists()).toBe(false)
    expect(w.find(byId('facility-rates-open-7')).exists()).toBe(false)
    expect(w.find(byId('facility-book-open-7')).exists()).toBe(false)
  })

  it('メンバーは管理操作を見ず、予約しサーバーの料金・状態を見る', async () => {
    const w = await render(scope, false)
    expect(w.find(byId('facility-create-open')).exists()).toBe(false)
    expect(w.find(byId('facility-rates-open-7')).exists()).toBe(false)
    await w.get(byId('facility-book-open-7')).trigger('click')
    await w.get(byId('facility-date')).setValue('2027-01-01')
    await w.get(byId('facility-start')).setValue('10:00')
    await w.get(byId('facility-end')).setValue('11:00')
    await w.get(byId('facility-book-form')).trigger('submit')
    await flushPromises()
    expect(state.createBooking).toHaveBeenCalledWith(scope, 'scope-1', expect.objectContaining({ facilityId: 7, bookingDate: '2027-01-01', timeFrom: '10:00', timeTo: '11:00' }))
    expect(w.get(byId('facility-book-result')).text()).toMatch(/1,?000/)
    expect(w.get(byId('facility-book-result')).text()).toMatch(/CONFIRMED|confirmed|確定/i)
  })

  it('予約の保存中は二重送信しない', async () => {
    let finish!: (value: unknown) => void
    state.createBooking.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    const w = await render(scope, false)
    await w.get(byId('facility-book-open-7')).trigger('click')
    await w.get(byId('facility-date')).setValue('2027-01-01')
    await w.get(byId('facility-start')).setValue('10:00')
    await w.get(byId('facility-end')).setValue('11:00')
    await w.get(byId('facility-book-form')).trigger('submit')
    expect(w.get(byId('facility-book-submit')).attributes('disabled')).toBeDefined()
    await w.get(byId('facility-book-form')).trigger('submit')
    expect(state.createBooking).toHaveBeenCalledTimes(1)
    finish({ data: { id: 5, totalFee: 1000, status: 'CONFIRMED' } })
    await flushPromises()
  })

  it('開始より前または同じ終了時刻では予約 API を呼ばない', async () => {
    const w = await render(scope, false)
    await w.get(byId('facility-book-open-7')).trigger('click')
    await w.get(byId('facility-date')).setValue('2027-01-01')
    await w.get(byId('facility-start')).setValue('11:00')
    await w.get(byId('facility-end')).setValue('10:00')
    await w.get(byId('facility-book-form')).trigger('submit')
    expect(state.createBooking).not.toHaveBeenCalled()
  })

  it('予約 API の失敗は成功扱いにせず入力を保持する', async () => {
    state.createBooking.mockRejectedValueOnce({ statusCode: 409 })
    const w = await render(scope, false)
    await w.get(byId('facility-book-open-7')).trigger('click')
    await w.get(byId('facility-date')).setValue('2027-01-01')
    await w.get(byId('facility-start')).setValue('10:00')
    await w.get(byId('facility-end')).setValue('11:00')
    await w.get(byId('facility-book-form')).trigger('submit')
    await flushPromises()
    expect(w.find(byId('facility-book-result')).exists()).toBe(false)
    expect(w.find(byId('facility-book-form')).exists()).toBe(true)
    expect((w.get(byId('facility-date')).element as HTMLInputElement).value).toBe('2027-01-01')
    expect(state.handleApiError).toHaveBeenCalled()
  })

  it('料金取得に失敗したとき空の編集結果で既存料金を上書きしない', async () => {
    state.getFacilityRates.mockRejectedValueOnce({ statusCode: 503 })
    const w = await render(scope, true)
    await w.get(byId('facility-rates-open-7')).trigger('click')
    await flushPromises()
    expect(w.find(byId('facility-rates-form')).exists()).toBe(false)
    expect(state.handleApiError).toHaveBeenCalled()
    expect(state.updateFacilityRates).not.toHaveBeenCalled()
  })

  it('管理者は施設を作成し、API へ名前・種別・定員を渡す', async () => {
    const w = await render(scope, true)
    await w.get(byId('facility-create-open')).trigger('click')
    await w.get(byId('facility-name')).setValue('会議室')
    await w.get(byId('facility-type')).setValue('MEETING_ROOM')
    await w.get(byId('facility-capacity')).setValue('10')
    await w.get(byId('facility-create-form')).trigger('submit')
    await flushPromises()
    expect(state.createFacility).toHaveBeenCalledWith(scope, 'scope-1', expect.objectContaining({ name: '会議室', facilityType: 'MEETING_ROOM', capacity: 10 }))
  })

  it('料金取得中の施設切替を拒否し、取得元の施設にだけ保存する', async () => {
    const other = { ...facility, id: 8, name: '第2会議室' }
    state.getFacilities.mockResolvedValue({ data: [facility, other] })
    let finish!: (value: unknown) => void
    state.getFacilityRates.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    const w = await render(scope, true)
    await w.get(byId('facility-rates-open-7')).trigger('click')
    for (const id of ['facility-create-open', 'facility-book-open-8', 'facility-rates-open-8']) {
      const button = w.get(byId(id))
      expect(button.attributes('disabled')).toBeDefined()
      button.element.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    }
    expect(state.getFacilityRates).toHaveBeenCalledTimes(1)
    expect(w.find(byId('facility-book-form')).exists()).toBe(false)
    expect(w.find(byId('facility-create-form')).exists()).toBe(false)
    finish({ data: existingRates })
    await flushPromises()
    await w.get(byId('facility-rates-form')).trigger('submit')
    await flushPromises()
    expect(state.updateFacilityRates).toHaveBeenCalledWith(scope, 'scope-1', 7, expect.anything())
  })

  it('料金保存中の施設切替を拒否する', async () => {
    state.getFacilities.mockResolvedValue({ data: [facility, { ...facility, id: 8, name: '第2会議室' }] })
    let finish!: (value: unknown) => void
    state.updateFacilityRates.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    const w = await render(scope, true)
    await w.get(byId('facility-rates-open-7')).trigger('click')
    await flushPromises()
    await w.get(byId('facility-rates-form')).trigger('submit')
    for (const id of ['facility-create-open', 'facility-book-open-8', 'facility-rates-open-8']) {
      const button = w.get(byId(id))
      expect(button.attributes('disabled')).toBeDefined()
      button.element.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    }
    expect(state.getFacilityRates).toHaveBeenCalledTimes(1)
    expect(state.updateFacilityRates).toHaveBeenCalledTimes(1)
    expect(w.find(byId('facility-book-form')).exists()).toBe(false)
    finish({ data: existingRates })
    await flushPromises()
  })

  it('別施設へ切り替えると対象名が変わり、前の予約入力を引き継がない', async () => {
    state.getFacilities.mockResolvedValue({ data: [facility, { ...facility, id: 8, name: '第2会議室' }] })
    const w = await render(scope, false)
    await w.get(byId('facility-book-open-7')).trigger('click')
    await flushPromises()
    expect(w.get(byId('facility-book-form')).text()).toContain('会議室')
    expect(w.get(byId('facility-book-form')).text()).toContain('100')
    await w.get(byId('facility-date')).setValue('2027-01-01')
    await w.get(byId('facility-start')).setValue('10:00')
    await w.get(byId('facility-end')).setValue('11:00')
    await w.get(byId('facility-book-open-8')).trigger('click')
    await flushPromises()
    expect(w.get(byId('facility-book-form')).text()).toContain('第2会議室')
    expect((w.get(byId('facility-date')).element as HTMLInputElement).value).toBe('')
    expect((w.get(byId('facility-start')).element as HTMLInputElement).value).toBe('')
    expect(w.get(byId('facility-book-submit')).attributes('disabled')).toBeDefined()
  })

  it('30分単位でない予約を送信しない', async () => {
    const w = await render(scope, false)
    await w.get(byId('facility-book-open-7')).trigger('click')
    await flushPromises()
    await w.get(byId('facility-date')).setValue('2027-01-01')
    await w.get(byId('facility-start')).setValue('10:15')
    await w.get(byId('facility-end')).setValue('11:00')
    await w.get(byId('facility-book-form')).trigger('submit')
    expect(state.createBooking).not.toHaveBeenCalled()
    expect(w.get(byId('facility-book-submit')).attributes('disabled')).toBeDefined()
  })

  it('時間帯別料金の複数既存行を保ち祝日行を追加して全置換する', async () => {
    const w = await render(scope, true)
    await w.get(byId('facility-rates-open-7')).trigger('click')
    await flushPromises()
    expect(state.getFacilityRates).toHaveBeenCalledWith(scope, 'scope-1', 7)
    expect(w.findAll('[data-testid^="facility-rate-row-"]')).toHaveLength(2)
    await w.get(byId('facility-rate-add')).trigger('click')
    await w.get(byId('facility-rate-day-2')).setValue('HOLIDAY')
    await w.get(byId('facility-rate-start-2')).setValue('09:00')
    await w.get(byId('facility-rate-end-2')).setValue('12:00')
    await w.get(byId('facility-rate-value-2')).setValue('500')
    await w.get(byId('facility-rates-form')).trigger('submit')
    await flushPromises()
    expect(state.updateFacilityRates).toHaveBeenCalledWith(scope, 'scope-1', 7, { rates: [
      expect.objectContaining({ dayType: 'WEEKDAY', timeFrom: expect.stringMatching(/^09:00/), timeTo: expect.stringMatching(/^12:00/), ratePerSlot: 100 }),
      expect.objectContaining({ dayType: 'WEEKDAY', timeFrom: expect.stringMatching(/^12:00/), timeTo: expect.stringMatching(/^18:00/), ratePerSlot: 200 }),
      expect.objectContaining({ dayType: 'HOLIDAY', timeFrom: '09:00', timeTo: '12:00', ratePerSlot: 500 }),
    ] })
  })
})
