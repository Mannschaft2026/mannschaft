import { defineComponent, h } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import ScheduleEventForm from '~/components/schedule/ScheduleEventForm.vue'
import ScheduleEventBasicFields from '~/components/schedule/event-form/ScheduleEventBasicFields.vue'

/**
 * CMP-261230-0440 AC-1〜AC-5: 予定作成フォームの二重送信防止と、日付欄のエラー表示。
 */

const api = vi.hoisted(() => ({
  createSchedule: vi.fn(),
  createPersonalSchedule: vi.fn(),
  updateSchedule: vi.fn(),
  updatePersonalSchedule: vi.fn(),
  getSchedule: vi.fn(),
  getMyScheduleDetail: vi.fn(),
}))
const notification = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn() }))

vi.mock('~/composables/useScheduleApi', () => ({ useScheduleApi: () => api }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => notification }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
mockNuxtImport('useGoogleCalendarApi', () => () => ({
  googleSyncEnabled: { value: false },
  fetchPersonalSyncStatus: vi.fn(),
}))

const DialogStub = defineComponent({
  name: 'Dialog',
  props: { visible: Boolean, header: String },
  emits: ['update:visible', 'hide'],
  setup(_props, { slots }) {
    return () => h('div', [slots.default?.(), slots.footer?.()])
  },
})

const stubs = {
  Dialog: DialogStub,
  ScheduleTargetPicker: true,
  ScheduleEventRecurrenceInput: true,
  ScheduleEventReminderInput: true,
  ScheduleEventScheduledAttachmentInput: true,
  ScheduleEventColorPicker: true,
  Select: true,
}

function deferred() {
  let resolve!: (value: unknown) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

function apiError(status: number, fieldErrors?: Array<{ field: string; message: string }>) {
  return { statusCode: status, data: { error: { code: 'COMMON_001', message: 'NG', fieldErrors } } }
}

async function openCreate(props: Record<string, unknown> = {}) {
  const wrapper = await mountSuspended(ScheduleEventForm, {
    props: { visible: false, scopeType: 'team', scopeId: 't1', initialDate: '2099-09-15', ...props },
    global: { stubs },
  })
  await reopen(wrapper)
  return wrapper
}

type Wrapper = Awaited<ReturnType<typeof mountSuspended>>

function setTitle(wrapper: Wrapper) {
  wrapper.getComponent(ScheduleEventBasicFields).props('form').title = '練習'
}

async function reopen(wrapper: Wrapper, title = true) {
  await wrapper.setProps({ visible: false })
  await wrapper.setProps({ visible: true })
  await flushPromises()
  if (title) setTitle(wrapper)
  await flushPromises()
}

const submitElement = (wrapper: Wrapper) => wrapper.get('[data-testid="schedule-submit"]').element as HTMLButtonElement

/** 再描画を待たずに押す（disabled 属性が反映される前の連打を再現する） */
function doubleClick(el: HTMLElement) {
  el.click()
  el.click()
}

async function click(wrapper: Wrapper, testid = 'schedule-submit') {
  await wrapper.get(`[data-testid="${testid}"]`).trigger('click')
  await flushPromises()
}

beforeEach(() => {
  setActivePinia(createPinia())
  for (const fn of Object.values(api)) fn.mockReset().mockResolvedValue({ data: {} })
  for (const fn of Object.values(notification)) fn.mockReset()
})

describe('AC-1 応答待ち中の再送を受け付けない', () => {
  it('同じ描画内の連打でも createSchedule は1回で、送信中はボタンが disabled', async () => {
    const pending = deferred()
    api.createSchedule.mockReturnValue(pending.promise)
    const wrapper = await openCreate()
    doubleClick(submitElement(wrapper))
    await flushPromises()
    expect(api.createSchedule).toHaveBeenCalledTimes(1)
    expect(submitElement(wrapper).disabled).toBe(true)
    pending.resolve({ data: {} })
    await flushPromises()
    wrapper.unmount()
  })
})

describe('AC-2 成功後は次に開くまで送信しない', () => {
  it('閉じ切る前にもう一度押しても1回のままで、開き直すと送信できる', async () => {
    const wrapper = await openCreate()
    await click(wrapper)
    expect(submitElement(wrapper).disabled).toBe(true)
    await click(wrapper)
    expect(api.createSchedule).toHaveBeenCalledTimes(1)

    await reopen(wrapper)
    expect(submitElement(wrapper).disabled).toBe(false)
    await click(wrapper)
    expect(api.createSchedule).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('編集も開き直すと再び送信できる', async () => {
    api.getMyScheduleDetail.mockResolvedValue({
      data: { content: { title: '個人予定' }, time: { startAt: '2099-09-15T10:00:00+09:00' } },
    })
    const wrapper = await openCreate({ isPersonal: true, scheduleId: 42 })
    await click(wrapper)
    await click(wrapper)
    expect(api.updatePersonalSchedule).toHaveBeenCalledTimes(1)

    await reopen(wrapper)
    await click(wrapper)
    expect(api.updatePersonalSchedule).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('応答前に開き直したとき、前回の成功で新しいダイアログを閉じたり送信不可にしたりしない', async () => {
    const pending = deferred()
    api.createSchedule.mockReturnValueOnce(pending.promise)
    const wrapper = await openCreate()
    await click(wrapper)
    await reopen(wrapper)
    pending.resolve({ data: {} })
    await flushPromises()
    expect(wrapper.emitted('update:visible')).toBeUndefined()
    expect(submitElement(wrapper).disabled).toBe(false)
    wrapper.unmount()
  })
})

describe('AC-3 失敗後は再送でき、繰り返し予定の範囲選択も同じガードを通る', () => {
  it.each([400, 500])('%i の後は同じダイアログから再送できる', async (status) => {
    api.createSchedule.mockRejectedValueOnce(apiError(status))
    const wrapper = await openCreate()
    await click(wrapper)
    expect(submitElement(wrapper).disabled).toBe(false)
    await click(wrapper)
    expect(api.createSchedule).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it.each([
    ['recurrence-update-this', 'THIS_ONLY'],
    ['recurrence-update-following', 'THIS_AND_FOLLOWING'],
  ])('%s の連打は1回だけ送る', async (testid, scope) => {
    api.getMyScheduleDetail.mockResolvedValue({
      data: {
        content: { title: '毎週の予定' },
        time: { startAt: '2099-09-15T10:00:00+09:00' },
        status: { recurrenceRule: { type: 'WEEKLY' } },
      },
    })
    const pending = deferred()
    api.updatePersonalSchedule.mockReturnValue(pending.promise)
    const wrapper = await openCreate({ isPersonal: true, scheduleId: 42 })
    await click(wrapper)
    const choice = wrapper.get(`[data-testid="${testid}"]`).element as HTMLButtonElement
    doubleClick(choice)
    await flushPromises()
    expect(api.updatePersonalSchedule).toHaveBeenCalledExactlyOnceWith(42, expect.objectContaining({ updateScope: scope }))
    expect(submitElement(wrapper).disabled).toBe(true)
    pending.resolve({ data: {} })
    await flushPromises()
    wrapper.unmount()
  })
})

describe('AC-4 開始日が空なら送らない', () => {
  it('POST せず、開始日の欄にエラーを出す', async () => {
    const wrapper = await openCreate({ initialDate: undefined })
    await click(wrapper)
    expect(api.createSchedule).not.toHaveBeenCalled()
    expect(wrapper.get('[data-testid="schedule-start-date-error"]').text()).toMatch(/^(開始日は必須です|Start date is required)$/)
    wrapper.unmount()
  })
})

describe('AC-5 BE の fieldErrors を必ず画面に出す', () => {
  it('startAt / endAt は日付欄の下、欄の無い項目は一覧に出る', async () => {
    api.createSchedule.mockRejectedValue(apiError(400, [
      { field: 'startAt', message: 'must not be null' },
      { field: 'endAt', message: 'invalid value' },
      { field: 'description', message: 'too long' },
      { field: 'recurrenceRule.interval', message: 'invalid value' },
      { field: 'unknownField', message: 'invalid value' },
    ]))
    const wrapper = await openCreate()
    await click(wrapper)
    expect(wrapper.get('[data-testid="schedule-start-date-error"]').text()).not.toBe('')
    expect(wrapper.get('[data-testid="schedule-end-date-error"]').text()).not.toBe('')
    const others = wrapper.get('[data-testid="schedule-other-errors"]').text()
    expect(others).toMatch(/入力内容を確認してください|Please check your input/)
    // 既知の項目は表示名（BE のキーを出さない）、未知の項目だけキーのまま
    expect(others).toMatch(/説明|Description/)
    expect(others).toMatch(/繰り返し|Recurrence/)
    expect(others).not.toContain('description:')
    expect(others).not.toContain('recurrenceRule')
    expect(others).toContain('unknownField')
    expect(others).not.toContain('startAt')
    wrapper.unmount()
  })
})

describe('AC-5 補: 日付を入れ直したら該当欄のエラーを消す', () => {
  it.each([
    ['startDate', 'schedule-start-date-error', 'schedule-end-date-error'],
    ['endDate', 'schedule-end-date-error', 'schedule-start-date-error'],
  ] as const)('%s を変えると該当欄だけ消える', async (key, cleared, kept) => {
    api.createSchedule.mockRejectedValue(apiError(400, [
      { field: 'startAt', message: 'invalid value' },
      { field: 'endAt', message: 'invalid value' },
    ]))
    const wrapper = await openCreate()
    await click(wrapper)
    wrapper.getComponent(ScheduleEventBasicFields).props('form')[key] = new Date(2099, 8, key === 'startDate' ? 1 : 20)
    await flushPromises()
    expect(wrapper.find(`[data-testid="${cleared}"]`).exists()).toBe(false)
    expect(wrapper.find(`[data-testid="${kept}"]`).exists()).toBe(true)
    wrapper.unmount()
  })
})
