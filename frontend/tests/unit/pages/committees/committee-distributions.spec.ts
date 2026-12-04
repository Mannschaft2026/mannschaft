import Select from 'primevue/select'
import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref } from 'vue'
import DistributionsPage from '~/pages/committees/[id]/distributions.vue'

/**
 * CMP-260922-2045 第2陣 G3 の根治テスト。
 *
 * `pages/committees/[id]/distributions.vue` は配布履歴取得が失敗しても
 * `distributions` を空配列にリセットするだけで、空状態（「配布履歴はありません」）へ
 * そのまま落ちていた。エラー専用状態（DashboardErrorState / committee-distributions-error-state）
 * で修正した。
 *
 * 検証観点:
 *   CD-001 取得失敗時に committee-distributions-error-state が描画される
 *   CD-002（対照）取得成功・0件時はエラー状態を出さない
 *   CD-003 再試行は初回と同じ取得処理（listDistributions）を呼ぶ
 */

const listDistributions = vi.fn()
const getCommittee = vi.fn()
const distribute = vi.fn()
const notifySuccess = vi.fn()
const handleApiError = vi.fn()

mockNuxtImport('useRoute', () => () => ({ params: { id: '1' } }))
mockNuxtImport('useCommitteeApi', () => () => ({ listDistributions, getCommittee, distribute }))
mockNuxtImport('useNotification', () => () => ({ success: notifySuccess, error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo') }))

beforeAll(async () => {
  getCommittee.mockResolvedValue({ data: { id: 1, myRole: 'MEMBER' } })
  listDistributions.mockResolvedValue({ data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } })
  const warmup = await mountSuspended(DistributionsPage)
  warmup.unmount()
})

describe('pages/committees/[id]/distributions.vue — 取得失敗時のエラー状態', () => {
  beforeEach(() => {
    listDistributions.mockReset()
    getCommittee.mockReset()
    getCommittee.mockResolvedValue({ data: { id: 1, myRole: 'MEMBER' } })
  })

  it('CD-001: 取得失敗時に committee-distributions-error-state が描画される', async () => {
    listDistributions.mockRejectedValue(new Error('network error'))
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()

    expect(wrapper.find('[data-testid="committee-distributions-error-state"]').exists()).toBe(true)
  })

  it('CD-002（対照）: 取得成功・0件時はエラー状態を出さない', async () => {
    listDistributions.mockResolvedValue({ data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } })
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()

    expect(wrapper.find('[data-testid="committee-distributions-error-state"]').exists()).toBe(false)
  })

  it('CD-003: 再試行は初回と同じ取得処理を呼ぶ', async () => {
    listDistributions.mockRejectedValueOnce(new Error('network error'))
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()
    expect(wrapper.find('[data-testid="committee-distributions-error-state"]').exists()).toBe(true)

    listDistributions.mockResolvedValueOnce({ data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } })
    const callsBefore = listDistributions.mock.calls.length
    await wrapper.find('[data-testid="committee-distributions-error-state-retry"]').trigger('click')
    await flushMicrotasks()

    expect(listDistributions.mock.calls.length).toBe(callsBefore + 1)
    expect(wrapper.find('[data-testid="committee-distributions-error-state"]').exists()).toBe(false)
  })
})

async function flushMicrotasks() {
  for (let i = 0; i < 5; i++) {
    await Promise.resolve()
  }
}

const meta = { page: 0, size: 20, total: 2, totalPages: 1 }
const customLog = {
  id: 10, committeeId: 1, contentType: 'CUSTOM_MESSAGE', contentId: null,
  customTitle: '次回会合の議題について', customBody: '議題は3点です',
  targetScope: 'COMMITTEE_ONLY', announcementEnabled: true, confirmationMode: 'NONE',
  confirmableNotificationId: null, announcementFeedIds: [1, 2], createdAt: '2026-05-01T10:30:00',
}
const surveyLog = {
  id: 11, committeeId: 1, contentType: 'SURVEY_RESULT', contentId: 33,
  customTitle: null, customBody: null,
  targetScope: 'PARENT_ORG', announcementEnabled: false, confirmationMode: 'REQUIRED',
  confirmableNotificationId: 777, announcementFeedIds: [], createdAt: '2026-05-02T09:00:00',
}

describe('pages/committees/[id]/distributions.vue — 履歴の描画（CMP-260930-0231）', () => {
  beforeEach(() => {
    listDistributions.mockReset()
    getCommittee.mockReset()
    getCommittee.mockResolvedValue({ data: { id: 1, myRole: 'MEMBER' } })
  })

  it('CD-004: カスタムメッセージ行は件名・本文・日時・宛先範囲を描画し、件名を重複させない', async () => {
    listDistributions.mockResolvedValue({ data: [customLog], meta })
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()

    const row = wrapper.find('[data-testid="distribution-row-10"]')
    expect(row.exists()).toBe(true)
    expect(row.text().split('次回会合の議題について').length - 1).toBe(1)
    expect(row.text()).toContain('議題は3点です')
    expect(row.text()).toMatch(/2026\/05\/01 \d{2}:\d{2}/)
    expect(row.text()).not.toContain('CUSTOM_MESSAGE')
    expect(row.text()).not.toContain('COMMITTEE_ONLY')
  })

  it('CD-005: 件名の無い行（アンケート結果）も種別と対象IDで空行にならない', async () => {
    listDistributions.mockResolvedValue({ data: [surveyLog], meta })
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()

    const row = wrapper.find('[data-testid="distribution-row-11"]')
    expect(row.text()).toContain('Survey result')
    expect(row.text()).toContain('#33')
    expect(row.text()).toMatch(/2026\/05\/02 \d{2}:\d{2}/)
    expect(row.text()).not.toContain('SURVEY_RESULT')
    expect(row.text()).not.toContain('PARENT_ORG')
    expect(row.text()).not.toContain('REQUIRED')
  })
})

/** ダイアログは body へ teleport されるため document.body から探す。 */
function dialogEl<T extends HTMLElement>(testid: string): T | null {
  return document.body.querySelector(`[data-testid="${testid}"]`) as T | null
}

function typeInto(testid: string, value: string) {
  const el = dialogEl<HTMLInputElement | HTMLTextAreaElement>(testid)
  expect(el).not.toBeNull()
  el!.value = value
  el!.dispatchEvent(new Event('input', { bubbles: true }))
}

async function openDialog(wrapper: Awaited<ReturnType<typeof mountSuspended>>) {
  await wrapper.find('[data-testid="distribution-open-button"]').trigger('click')
  await flushMicrotasks()
}

async function clickSubmit() {
  const submit = dialogEl<HTMLElement>('distribution-submit-button')
  expect(submit).not.toBeNull()
  submit!.click()
  await flushMicrotasks()
}

describe('pages/committees/[id]/distributions.vue — 配信操作（CMP-260930-0231）', () => {
  beforeEach(() => {
    listDistributions.mockReset()
    getCommittee.mockReset()
    distribute.mockReset()
    notifySuccess.mockReset()
    handleApiError.mockReset()
    listDistributions.mockResolvedValue({ data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } })
    vi.stubGlobal('confirm', vi.fn(() => true))
  })

  it('CD-006: 一般メンバー（MEMBER）には配信ボタンを出さない', async () => {
    getCommittee.mockResolvedValue({ data: { id: 1, myRole: 'MEMBER' } })
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()
    expect(wrapper.find('[data-testid="distribution-open-button"]').exists()).toBe(false)
  })

  it.each(['CHAIR', 'VICE_CHAIR', 'SECRETARY'])('CD-007: %s には配信ボタンを出す', async (role) => {
    getCommittee.mockResolvedValue({ data: { id: 1, myRole: role } })
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()
    expect(wrapper.find('[data-testid="distribution-open-button"]').exists()).toBe(true)
  })

  it('CD-008/013: ボタン押下→ダイアログ→確認→POST 契約どおりの API 呼び出し→履歴再取得', async () => {
    getCommittee.mockResolvedValue({ data: { id: 1, myRole: 'CHAIR', defaultDistributionScope: 'PARENT_ORG', defaultAnnouncementEnabled: true, defaultConfirmationMode: 'OPTIONAL' } })
    distribute.mockResolvedValue({ data: customLog })
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()
    await openDialog(wrapper)
    typeInto('distribution-title-input', '連絡')
    typeInto('distribution-body-input', '本文')
    const listCalls = listDistributions.mock.calls.length
    await clickSubmit()

    expect(globalThis.confirm).toHaveBeenCalled()
    expect(distribute).toHaveBeenCalledTimes(1)
    const [id, body] = distribute.mock.lastCall ?? []
    expect(id).toBe(1)
    expect(body).toMatchObject({
      contentType: 'CUSTOM_MESSAGE', customTitle: '連絡', customBody: '本文',
      targetScope: 'PARENT_ORG', announcementEnabled: true, confirmationMode: 'OPTIONAL',
    })
    expect(notifySuccess).toHaveBeenCalled()
    expect(listDistributions.mock.calls.length).toBe(listCalls + 1)
  })

  it('CD-009: 確認ダイアログで取り消すと API を呼ばない', async () => {
    getCommittee.mockResolvedValue({ data: { id: 1, myRole: 'CHAIR' } })
    vi.stubGlobal('confirm', vi.fn(() => false))
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()
    await openDialog(wrapper)
    typeInto('distribution-title-input', '連絡')
    await clickSubmit()
    expect(distribute).not.toHaveBeenCalled()
  })

  it('CD-010: 配信失敗は握りつぶさず handleApiError に渡し、成功通知を出さない', async () => {
    getCommittee.mockResolvedValue({ data: { id: 1, myRole: 'CHAIR' } })
    distribute.mockRejectedValue(new Error('403'))
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()
    await openDialog(wrapper)
    typeInto('distribution-title-input', '連絡')
    await clickSubmit()
    expect(handleApiError).toHaveBeenCalled()
    expect(notifySuccess).not.toHaveBeenCalled()
  })

  it('CD-011: 確認必須で期限が未入力なら送信せず、入力不備を表示する', async () => {
    getCommittee.mockResolvedValue({ data: { id: 1, myRole: 'CHAIR', defaultConfirmationMode: 'REQUIRED' } })
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()
    await openDialog(wrapper)
    typeInto('distribution-title-input', '連絡')
    await clickSubmit()

    expect(distribute).not.toHaveBeenCalled()
    expect(globalThis.confirm).not.toHaveBeenCalled()
    expect(dialogEl('distribution-form-error')?.textContent).toContain('required')
  })

  it('CD-012: 連打しても API は1回だけ呼ばれる（再描画前に連続クリックしても submitting ガードで止まる）', async () => {
    getCommittee.mockResolvedValue({ data: { id: 1, myRole: 'CHAIR' } })
    let resolve: (v: unknown) => void = () => {}
    distribute.mockReturnValue(new Promise((r) => { resolve = r }))
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()
    await openDialog(wrapper)
    typeInto('distribution-title-input', '連絡')
    const submit = dialogEl<HTMLElement>('distribution-submit-button')
    expect(submit).not.toBeNull()
    // 同期で続けてクリックする。Button の disabled/loading は再描画後に反映されるため、
    // 2回目のクリックも発火し、止めるのは submitDistribution 先頭のガードだけになる。
    submit!.click()
    submit!.click()
    await flushMicrotasks()
    resolve({ data: customLog })
    await flushMicrotasks()
    expect(distribute).toHaveBeenCalledTimes(1)
  })

  it('CD-015: 確認必須で期限が過去になっていたら API を呼ばず、画面に deadline_past の文言を出す', async () => {
    getCommittee.mockResolvedValue({ data: { id: 1, myRole: 'CHAIR', defaultConfirmationMode: 'REQUIRED' } })
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()
    await openDialog(wrapper)
    typeInto('distribution-title-input', '連絡')
    // 期限を画面の入力欄から選ぶ（ダイアログを開いた時点では未来の日時）
    const deadline = document.body.querySelector<HTMLInputElement>('#distribution-deadline-input')
    expect(deadline).not.toBeNull()
    deadline!.value = '12/31/2030 10:00'
    deadline!.dispatchEvent(new Event('input', { bubbles: true }))
    await flushMicrotasks()
    // ダイアログを開いたまま時間が経ち、選んだ期限が過去になった状況
    const nowSpy = vi.spyOn(Date, 'now').mockReturnValue(new Date('2031-01-01T00:00:00').getTime())
    try {
      await clickSubmit()
    } finally {
      nowSpy.mockRestore()
    }

    expect(distribute).not.toHaveBeenCalled()
    expect(globalThis.confirm).not.toHaveBeenCalled()
    expect(dialogEl('distribution-form-error')?.textContent).toContain('in the past')
  })

  it('CMP-260910-1557: 期限の途中入力を確認ダイアログと配信へ渡さない', async () => {
    getCommittee.mockResolvedValue({ data: { id: 1, myRole: 'CHAIR', defaultConfirmationMode: 'REQUIRED' } })
    distribute.mockResolvedValue({ data: { id: 42 } })
    const wrapper = await mountSuspended(DistributionsPage)
    try {
      await flushMicrotasks()
      await openDialog(wrapper)
      typeInto('distribution-title-input', '連絡')
      const deadline = document.body.querySelector<HTMLInputElement>('#distribution-deadline-input')
      expect(deadline).not.toBeNull()
      const input = deadline!
      async function enter(value: string) {
        input.value = value
        input.dispatchEvent(new Event('input', { bubbles: true }))
        await flushMicrotasks()
      }
      await enter('12/31/2030 10:00')
      await enter('12/31/2030 10:')
      input.dispatchEvent(new FocusEvent('blur'))
      await clickSubmit()
      expect(distribute).not.toHaveBeenCalled()
      expect(globalThis.confirm).not.toHaveBeenCalled()
      expect(document.body.querySelector('#distribution-deadline-error')?.getAttribute('role')).toBe('alert')

      await enter('12/31/2030 10:45')
      await clickSubmit()
      expect(distribute).toHaveBeenCalledOnce()
      expect(distribute.mock.calls[0]?.[1].confirmationDeadlineAt).toContain('2030-12-31T10:45')
    } finally {
      wrapper.unmount()
    }
  })

  it.each(['OPTIONAL', 'NONE'])('CMP-260910-1557: 無効な期限を確認方式 %s に引き継がない', async (mode) => {
    getCommittee.mockResolvedValue({ data: { id: 1, myRole: 'CHAIR', defaultConfirmationMode: 'REQUIRED' } })
    distribute.mockResolvedValue({ data: { id: 42 } })
    const wrapper = await mountSuspended(DistributionsPage)
    try {
      await flushMicrotasks()
      await openDialog(wrapper)
      typeInto('distribution-title-input', '期限モード試験')
      const deadline = document.body.querySelector<HTMLInputElement>('#distribution-deadline-input')
      expect(deadline).not.toBeNull()
      const input = deadline!
      input.value = '12/31/2030 10:00'
      input.dispatchEvent(new Event('input', { bubbles: true }))
      await flushMicrotasks()
      input.value = '12/31/2030 10:'
      input.dispatchEvent(new Event('input', { bubbles: true }))
      await flushMicrotasks()
      const confirmation = wrapper.findAllComponents(Select).find(select => select.props('modelValue') === 'REQUIRED')
      expect(confirmation).toBeDefined()
      confirmation!.vm.$emit('update:modelValue', mode)
      await flushMicrotasks()
      await clickSubmit()
      expect(distribute).toHaveBeenCalledOnce()
      expect(distribute.mock.calls[0]?.[1].confirmationMode).toBe(mode)
      expect(distribute.mock.calls[0]?.[1].confirmationDeadlineAt).toBeNull()
    } finally {
      wrapper.unmount()
    }
  })

  it('CD-014: 画面の配信種別は CUSTOM_MESSAGE のみ（対象ID入力欄を持たない）', async () => {
    getCommittee.mockResolvedValue({ data: { id: 1, myRole: 'CHAIR' } })
    const wrapper = await mountSuspended(DistributionsPage)
    await flushMicrotasks()
    await openDialog(wrapper)
    expect(dialogEl('distribution-content-id')).toBeNull()
    expect(dialogEl('distribution-content-type')).toBeNull()
  })
})
