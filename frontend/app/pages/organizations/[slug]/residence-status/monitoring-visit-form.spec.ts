import { useNuxtApp } from '#imports'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import Button from 'primevue/button'
import DatePicker from 'primevue/datepicker'
import Select from 'primevue/select'
import Textarea from 'primevue/textarea'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'
import MonitoringVisitForm from './monitoring-visit-form.vue'

const mocks = vi.hoisted(() => ({
  getPermissions: vi.fn(),
  createVisit: vi.fn(),
  getUnits: vi.fn(),
  getResidents: vi.fn(),
  listCommittees: vi.fn(),
  navigateTo: vi.fn(),
  success: vi.fn(),
  captureQuiet: vi.fn(),
}))
mockNuxtImport('useMonitoringVisitApi', () => () => ({ createVisit: mocks.createVisit }))
mockNuxtImport('useResidentApi', () => () => ({ getUnits: mocks.getUnits, getResidents: mocks.getResidents }))
mockNuxtImport('useCommitteeApi', () => () => ({ listCommittees: mocks.listCommittees }))
// 権限の判定（useRoleAccess）は本物を使い、権限 API の応答だけを差し替える
mockNuxtImport('useApi', () => () => (path: string) =>
  path === '/api/v1/organizations/test-org/me/permissions' ? mocks.getPermissions() : Promise.reject(new Error(`想定外の API: ${path}`)))
mockNuxtImport('useNotification', () => () => ({ success: mocks.success, error: vi.fn(), info: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: mocks.captureQuiet }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'test-org' } }))
mockNuxtImport('navigateTo', () => mocks.navigateTo)
applyDatePickerManualInputFix(DatePicker)

const meta = (page = 0, totalPages = 1) => ({ page, size: 100, total: totalPages * 100, totalPages })
const unit = (id: number, unitNumber: string) => ({ id, unitNumber })
const resident = (id: number, lastName: string, firstName: string, moveOutDate: string | null = null) => ({
  id, lastName, firstName, moveOutDate, phone: '090-0000-0000', email: 'secret@example.com', userId: null,
})
const committee = (id: number, name: string, viewLevel: 'FULL' | 'LIMITED' = 'FULL') => ({ id, name, viewLevel })
const access = (roleName: string | null, scopeAdminOrDeputy: boolean) =>
  ({ data: { roleName, permissions: [], scopeAdmin: roleName === 'ADMIN', scopeAdminOrDeputy } })
const apiError = (status: number, code?: string) => ({ status, data: code ? { error: { code, message: 'BEの文言' } } : undefined })
function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

let wrapper: VueWrapper
const select = (name: 'unit' | 'resident' | 'committee') =>
  wrapper.findAllComponents(Select).find(s => s.attributes('data-testid') === `visit-${name}-select`)!
const options = (name: Parameters<typeof select>[0]) => select(name).props('options') as { label: string, value: number }[]
async function choose(name: Parameters<typeof select>[0], value: number) {
  select(name).vm.$emit('update:modelValue', value)
  await flushPromises()
}
const submitButton = () => wrapper.findAllComponents(Button).find(b => b.props('label') === '登録する')!
async function mountForm() {
  wrapper = await mountSuspended(MonitoringVisitForm)
  await flushPromises()
}
async function fillRequired() {
  await choose('unit', 201)
  await choose('resident', 1001)
  await choose('committee', 5)
}

beforeEach(async () => {
  vi.resetAllMocks()
  // ボタン名と文言を日本語で探すため、表示言語を固定する
  await useNuxtApp().$i18n.setLocale('ja')
  mocks.getPermissions.mockResolvedValue(access('ADMIN', true))
  mocks.getUnits.mockResolvedValue({ data: [unit(201, '101'), unit(202, '102')], meta: meta() })
  mocks.getResidents.mockResolvedValue({ data: [resident(1001, '山田', '太郎'), resident(1002, '佐藤', '花子', '2026-01-31')] })
  mocks.listCommittees.mockResolvedValue({ data: [committee(5, '見守り委員会'), committee(6, '防災委員会', 'LIMITED')], meta: meta() })
  mocks.createVisit.mockResolvedValue({ data: { id: 'v1' } })
})
afterEach(() => wrapper?.unmount())

describe('CMP-260910-1557 訪問日時と次回推奨日', () => {
  it('途中の訪問日時と無効な任意日を拒否し、修正後に入力どおり登録する', async () => {
    await mountForm()
    await fillRequired()
    const [visitedAt, recommended] = wrapper.findAllComponents(DatePicker)
    const visited = visitedAt!.get('input')
    const next = recommended!.get('input')
    await visited.setValue('09/30/2026 17:30')
    await visited.setValue('09/30/2026 17:')
    await visited.trigger('blur')
    await submitButton().trigger('click')
    expect(mocks.createVisit).not.toHaveBeenCalled()
    expect(wrapper.find('#monitoring-visited-at-error').exists()).toBe(true)

    await visited.setValue('09/30/2026 17:45')
    await next.setValue('12/25/2026')
    await next.setValue('12/32/2026')
    await submitButton().trigger('click')
    expect(mocks.createVisit).not.toHaveBeenCalled()
    expect(wrapper.find('#monitoring-next-visit-error').exists()).toBe(true)

    await next.setValue('')
    await submitButton().trigger('click')
    expect(mocks.createVisit).toHaveBeenCalledExactlyOnceWith('test-org', expect.objectContaining({
      visitedAt: new Date(2026, 8, 30, 17, 45).toISOString(),
      nextVisitRecommendedAt: null,
    }))
  })
})

describe('CMP-261224-1541 登録する内容', () => {
  it('契約の項目だけを送り、対象者・訪問者・住戸・同意は送らない', async () => {
    await mountForm()
    await fillRequired()
    await wrapper.findComponent(Textarea).setValue('様子は良好')
    const [visitedAt, recommended] = wrapper.findAllComponents(DatePicker)
    await visitedAt!.get('input').setValue('09/30/2026 17:30')
    await recommended!.get('input').setValue('10/31/2026')

    await submitButton().trigger('click')
    await flushPromises()

    expect(mocks.createVisit).toHaveBeenCalledTimes(1)
    expect(mocks.createVisit.mock.calls[0]).toStrictEqual(['test-org', {
      committeeId: 5,
      residentRegistryId: 1001,
      visitedAt: new Date(2026, 8, 30, 17, 30).toISOString(),
      contactResult: 'MET',
      considerationMemo: '様子は良好',
      nextVisitRecommendedAt: '2026-10-31',
    }])
    expect(mocks.success).toHaveBeenCalledExactlyOnceWith('訪問記録を登録しました')
    expect(mocks.navigateTo).toHaveBeenCalledExactlyOnceWith('/organizations/test-org/residence-status/dashboard')
  })

  it('初期値も選び直した値も、訪問日時は秒・ミリ秒を切り捨てて送る（画面は分まで。重複判定をすり抜けさせない）', async () => {
    vi.useFakeTimers({ toFake: ['Date'], now: new Date(2026, 8, 30, 17, 30, 45, 678) })
    try {
      mocks.createVisit.mockRejectedValueOnce(apiError(500))
      await mountForm()
      await fillRequired()
      await submitButton().trigger('click')
      await flushPromises()
      wrapper.findAllComponents(DatePicker)[0]!.vm.$emit('update:modelValue', new Date(2026, 8, 29, 9, 5, 59, 999))
      await flushPromises()
      await submitButton().trigger('click')
      await flushPromises()

      expect(mocks.createVisit.mock.calls.map(c => c[1].visitedAt)).toEqual([
        new Date(2026, 8, 30, 17, 30).toISOString(),
        new Date(2026, 8, 29, 9, 5).toISOString(),
      ])
    } finally {
      vi.useRealTimers()
    }
  })

  it('番号の手入力欄が無く、選び終えるまで登録できない', async () => {
    await mountForm()

    expect(wrapper.find('input[type="number"]').exists()).toBe(false)
    expect(submitButton().attributes('disabled')).toBeDefined()
    await choose('unit', 201)
    await choose('resident', 1001)
    expect(submitButton().attributes('disabled')).toBeDefined()
    await choose('committee', 5)
    expect(submitButton().attributes('disabled')).toBeUndefined()
  })

  it('続けて2回押しても1回しか送らない（ボタンの無効化に頼らない）', async () => {
    const pending = deferred<unknown>()
    mocks.createVisit.mockReturnValue(pending.promise)
    await mountForm()
    await fillRequired()

    submitButton().vm.$emit('click')
    submitButton().vm.$emit('click')
    await flushPromises()
    submitButton().vm.$emit('click')
    expect(mocks.createVisit).toHaveBeenCalledTimes(1)
    expect(submitButton().props('loading')).toBe(true)

    // 成功後、画面が切り替わるまでの間に押しても送らない
    pending.resolve({ data: { id: 'v1' } })
    await flushPromises()
    submitButton().vm.$emit('click')
    await flushPromises()
    expect(mocks.createVisit).toHaveBeenCalledTimes(1)
  })
})

describe('CMP-261224-1541 住戸・居住者・委員会の選択', () => {
  it('居住者は氏名だけで示し、転出済みと分かる。委員会は縮小表示の行も選べる', async () => {
    await mountForm()
    await choose('unit', 201)

    expect(mocks.getResidents).toHaveBeenCalledExactlyOnceWith('organization', 'test-org', 201)
    expect(options('unit')).toEqual([{ label: '101', value: 201 }, { label: '102', value: 202 }])
    expect(options('resident')).toEqual([{ label: '山田 太郎', value: 1001 }, { label: '佐藤 花子（転出済み）', value: 1002 }])
    expect(options('committee')).toEqual([{ label: '見守り委員会', value: 5 }, { label: '防災委員会', value: 6 }])
    expect(JSON.stringify(options('resident'))).not.toMatch(/090|secret/)
  })

  it('101件目以降の住戸と委員会も選べる', async () => {
    mocks.getUnits.mockImplementation(async (_type: string, _org: string, params: { page: number }) => ({
      data: params.page === 0 ? Array.from({ length: 100 }, (_, i) => unit(i + 1, `U${i + 1}`)) : [unit(101, 'U101')],
      meta: meta(params.page, 2),
    }))
    mocks.listCommittees.mockImplementation(async (_org: string, params: { page: number }) => ({
      data: params.page === 0 ? Array.from({ length: 100 }, (_, i) => committee(i + 1, `C${i + 1}`)) : [committee(101, 'C101')],
      meta: meta(params.page, 2),
    }))
    await mountForm()

    expect(options('unit')).toHaveLength(101)
    expect(options('unit').at(-1)).toEqual({ label: 'U101', value: 101 })
    expect(options('committee').at(-1)).toEqual({ label: 'C101', value: 101 })
    expect(mocks.getUnits.mock.calls.map(c => c[2])).toEqual([{ page: 0, size: 100 }, { page: 1, size: 100 }])
    expect(mocks.listCommittees.mock.calls.map(c => c[1])).toEqual([{ page: 0, size: 100 }, { page: 1, size: 100 }])
  })

  it('住戸を変えると居住者の選択が消え、前の住戸の遅い応答で上書きしない', async () => {
    const slow = deferred<unknown>()
    await mountForm()
    await fillRequired()
    mocks.getResidents.mockImplementation((_t: string, _o: string, id: number) =>
      id === 201 ? slow.promise : Promise.resolve({ data: [resident(2001, '鈴木', '一郎')] }))

    await choose('unit', 202)
    expect(select('resident').props('modelValue')).toBeNull()
    expect(submitButton().attributes('disabled')).toBeDefined()
    await choose('unit', 201)
    expect(options('resident')).toEqual([])
    await choose('unit', 202)
    slow.resolve({ data: [resident(1001, '山田', '太郎')] })
    await flushPromises()
    expect(options('resident')).toEqual([{ label: '鈴木 一郎', value: 2001 }])
  })

  it('前の住戸の遅い失敗で、今の住戸の居住者を失敗表示にしない', async () => {
    const slow = deferred<unknown>()
    mocks.getResidents.mockImplementation((_t: string, _o: string, id: number) =>
      id === 201 ? slow.promise : Promise.resolve({ data: [resident(2001, '鈴木', '一郎')] }))
    await mountForm()
    await choose('unit', 201)
    await choose('unit', 202)
    slow.reject(apiError(500))
    await flushPromises()

    expect(wrapper.find('[data-testid="visit-resident-error"]').exists()).toBe(false)
    expect(options('resident')).toHaveLength(1)
  })
})

describe('CMP-261224-1541 選べないときの案内', () => {
  it('住戸・委員会が0件なら理由を出す', async () => {
    mocks.getUnits.mockResolvedValue({ data: [], meta: meta(0, 0) })
    mocks.listCommittees.mockResolvedValue({ data: [], meta: meta(0, 0) })
    await mountForm()

    expect(wrapper.get('[data-testid="visit-unit-empty"]').text()).toContain('住戸が登録されていません')
    expect(wrapper.get('[data-testid="visit-committee-empty"]').text()).toContain('委員会がありません')
    expect(wrapper.find('[data-testid="visit-unit-error"]').exists()).toBe(false)
  })

  it('居住者が0件なら理由を出す（取得中と未選択のときは出さない）', async () => {
    const pending = deferred<unknown>()
    mocks.getResidents.mockReturnValue(pending.promise)
    await mountForm()
    expect(wrapper.find('[data-testid="visit-resident-empty"]').exists()).toBe(false)
    await choose('unit', 201)
    expect(wrapper.find('[data-testid="visit-resident-empty"]').exists()).toBe(false)
    pending.resolve({ data: [] })
    await flushPromises()
    expect(wrapper.get('[data-testid="visit-resident-empty"]').text()).toContain('居住者が登録されていません')
  })

  it('取得に失敗したら0件と区別し、再試行で選べるようになる', async () => {
    mocks.getUnits.mockRejectedValueOnce(apiError(500))
    mocks.listCommittees.mockRejectedValueOnce(apiError(500))
    mocks.getResidents.mockRejectedValueOnce(apiError(500))
    await mountForm()
    expect(wrapper.find('[data-testid="visit-unit-empty"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="visit-committee-empty"]').exists()).toBe(false)

    await wrapper.get('[data-testid="visit-unit-error-retry"]').trigger('click')
    await wrapper.get('[data-testid="visit-committee-error-retry"]').trigger('click')
    await flushPromises()
    await choose('unit', 201)
    expect(wrapper.find('[data-testid="visit-resident-empty"]').exists()).toBe(false)
    await wrapper.get('[data-testid="visit-resident-error-retry"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid$="-error"]').exists()).toBe(false)
    expect(options('unit')).toHaveLength(2)
    expect(options('resident')).toHaveLength(2)
    expect(options('committee')).toHaveLength(2)
  })

  it('途中のページで失敗したら、一部だけの一覧を出さない', async () => {
    mocks.getUnits
      .mockResolvedValueOnce({ data: [unit(1, 'U1')], meta: meta(0, 2) })
      .mockRejectedValueOnce(apiError(500))
    await mountForm()
    expect(select('unit')).toBeUndefined()
    expect(wrapper.find('[data-testid="visit-unit-error"]').exists()).toBe(true)
  })

  it('組織に入れない人（一覧がどちらも403）は、共通の「見つかりません」にする', async () => {
    mocks.getUnits.mockRejectedValue(apiError(403, 'COMMON_002'))
    mocks.listCommittees.mockRejectedValue(apiError(403, 'COMMON_002'))
    try {
      await mountForm()
      expect(useScopeNotFound().notFound.value).toBe(true)
    } finally {
      useScopeNotFound().reset()
    }
  })
})

describe('CMP-261224-1541 登録できる人にだけ一覧を読み込む', () => {
  const listCalls = () => [mocks.getUnits, mocks.getResidents, mocks.listCommittees].flatMap(m => m.mock.calls)

  it('管理者と確かめるまでは読み込み中にし、一覧の API を呼ばない', async () => {
    const pending = deferred<unknown>()
    mocks.getPermissions.mockReturnValue(pending.promise)
    await mountForm()
    expect(wrapper.find('[data-testid="visit-access-loading"]').exists()).toBe(true)
    expect(wrapper.findComponent(Select).exists()).toBe(false)
    expect(listCalls()).toEqual([])

    pending.resolve(access('ADMIN', true))
    await flushPromises()
    expect(wrapper.find('[data-testid="visit-access-loading"]').exists()).toBe(false)
    expect(mocks.getUnits).toHaveBeenCalledTimes(1)
    expect(mocks.listCommittees).toHaveBeenCalledTimes(1)
  })

  it('副管理者は選んで登録できる', async () => {
    mocks.getPermissions.mockResolvedValue(access('DEPUTY_ADMIN', true))
    await mountForm()
    await fillRequired()
    await submitButton().trigger('click')
    await flushPromises()
    expect(mocks.createVisit).toHaveBeenCalledTimes(1)
  })

  it.each(['MEMBER', 'SUPPORTER'])('%s には権限が無い旨と戻る手段だけを出し、一覧の API を呼ばない', async (roleName) => {
    mocks.getPermissions.mockResolvedValue(access(roleName, false))
    await mountForm()

    expect(wrapper.get('[data-testid="visit-access-denied"]').text()).toContain('訪問記録を登録する権限がありません')
    expect(wrapper.find('[data-testid="visit-access-error"]').exists()).toBe(false)
    expect(wrapper.find('input, textarea, [role="combobox"]').exists()).toBe(false)
    expect(submitButton()).toBeUndefined()
    expect(listCalls()).toEqual([])
    await wrapper.get('[data-testid="visit-access-back"]').trigger('click')
    expect(mocks.navigateTo).toHaveBeenCalledExactlyOnceWith('/organizations/test-org')
  })

  it('権限の取得に失敗したら権限なしと区別し、再試行で使えるようになる', async () => {
    mocks.getPermissions.mockRejectedValueOnce(apiError(500))
    await mountForm()
    expect(wrapper.find('[data-testid="visit-access-denied"]').exists()).toBe(false)
    expect(listCalls()).toEqual([])

    await wrapper.get('[data-testid="visit-access-error-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="visit-access-error"]').exists()).toBe(false)
    expect(options('unit')).toHaveLength(2)
  })

  it.each([
    ['所属が無い（SYSTEM_ADMIN だけの人も同じ応答）', () => Promise.resolve(access(null, false))],
    ['権限の取得が403', () => Promise.reject(apiError(403, 'COMMON_002'))],
    ['組織が存在しない（404）', () => Promise.reject(apiError(404, 'ORG_001'))],
  ])('%s なら共通の「見つかりません」にし、一覧の API を呼ばない', async (_name, respond) => {
    mocks.getPermissions.mockImplementation(respond)
    try {
      await mountForm()
      expect(useScopeNotFound().notFound.value).toBe(true)
      expect(wrapper.find('[data-testid="visit-access-denied"]').exists()).toBe(false)
      expect(listCalls()).toEqual([])
    } finally {
      useScopeNotFound().reset()
    }
  })
})

describe('CMP-261224-1541 登録の失敗', () => {
  it.each([
    [400, 'COMMON_001', '入力内容に誤りがあります'],
    [403, 'COMMON_002', '権限がありません'],
    [403, 'FEATURE_GATE_001', '現在この機能は提供していません'],
    [404, 'RESIDENCE_STATUS_018', '選んだ居住者が見つかりません'],
    [404, 'RESIDENCE_STATUS_016', '選んだ委員会が見つかりません'],
    [409, 'RESIDENCE_STATUS_011', '見守りの同意を撤回しています'],
    [409, 'RESIDENCE_STATUS_019', '同じ訪問がすでに登録されています'],
    [500, 'COMMON_999', '登録できませんでした'],
    [undefined, undefined, '登録できませんでした'],
  ])('%s %s は理由を出し、入力を残して再び送れる', async (status, code, message) => {
    const error = status ? apiError(status, code) : new TypeError('Failed to fetch')
    mocks.createVisit.mockRejectedValueOnce(error)
    await mountForm()
    await fillRequired()
    await wrapper.findComponent(Textarea).setValue('残る入力')

    await submitButton().trigger('click')
    await flushPromises()

    expect(wrapper.get('[data-testid="visit-submit-error"]').text()).toContain(message)
    expect(mocks.captureQuiet).toHaveBeenCalledWith(error, expect.anything())
    expect(mocks.success).not.toHaveBeenCalled()
    expect(mocks.navigateTo).not.toHaveBeenCalled()
    expect([select('unit'), select('resident'), select('committee')].map(s => s.props('modelValue'))).toEqual([201, 1001, 5])
    expect(wrapper.findComponent(Textarea).props('modelValue')).toBe('残る入力')

    await submitButton().trigger('click')
    await flushPromises()
    expect(mocks.createVisit).toHaveBeenCalledTimes(2)
    expect(mocks.success).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="visit-submit-error"]').exists()).toBe(false)
  })
})

describe('CMP-261224-1541 ラベルと必須', () => {
  it('どの入力欄にもラベルが対応し、必須が読み上げでも分かる', async () => {
    await mountForm()
    const named = (el: Element) => {
      const by = el.getAttribute('aria-labelledby')
      return by ? wrapper.find(`#${by}`).text() : el.id ? wrapper.find(`label[for="${el.id}"]`).text() : ''
    }
    const comboboxes = wrapper.findAll('[role="combobox"][aria-labelledby]').map(c => c.element)
    expect(comboboxes.map(named)).toEqual(['住戸 *', '居住者 *', '委員会 *'])
    const [visited, next] = wrapper.findAllComponents(DatePicker).map(d => d.get('input').element)
    const radios = wrapper.get('[role="radiogroup"]').element
    expect([visited!, radios, next!].map(named)).toEqual(['訪問日時 *', '接触結果 *', '次回推奨訪問日 （任意）'])
    expect(named(wrapper.get('textarea').element)).toContain('考慮メモ')
    for (const el of [...comboboxes, visited!, radios]) expect(el.getAttribute('aria-required')).toBe('true')
  })
})
