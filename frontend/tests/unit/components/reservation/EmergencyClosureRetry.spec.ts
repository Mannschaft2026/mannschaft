import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { computed, ref, nextTick, defineComponent } from 'vue'
import dayjs from 'dayjs'
import utc from 'dayjs/plugin/utc'
import timezone from 'dayjs/plugin/timezone'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import EmergencyClosureForm from '~/components/reservation/EmergencyClosureForm.vue'
import EmergencyClosureConfirmDialog from '~/components/reservation/emergency-closure/EmergencyClosureConfirmDialog.vue'

dayjs.extend(utc)
dayjs.extend(timezone)
const { api, notification, permission } = vi.hoisted(() => ({
  api: { sendClosure: vi.fn(), listClosures: vi.fn(), previewClosure: vi.fn() },
  notification: { success: vi.fn(), error: vi.fn(), warn: vi.fn() },
  permission: { allowed: true },
}))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useEmergencyClosureApi', () => () => api)
mockNuxtImport('useNotification', () => () => notification)
mockNuxtImport('useErrorHandler', () => () => ({ getFieldErrors: () => ({}) }))
mockNuxtImport('useReservationPermission', () => () => ({ canManageReservation: computed(() => permission.allowed), loadPermissions: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo'), formatCalendarDay: (key: string) => key, formatCalendarDayRange: (key: string) => key, formatTimeRange: (key: string) => key }))
const t = (key: string) => key
interface FormVm {
  openConfirm: () => Promise<void>
  confirmSend: () => Promise<void>
  loadPreview: () => Promise<void>
  applyTemplate: (index: number) => void
  startDate: string, endDate: string, useTimeRange: boolean, startHour: number | null, endHour: number | null
  reason: string, subject: string, messageBody: string, cancelReservations: boolean, selectedTemplateIndex: number | null
  showConfirm: boolean, sendResult: number | null, sendFieldErrors: Record<string, string>, previewDone: boolean
  historyLoadError: boolean, historyItems: unknown[], previewItems: unknown[]
}
const wrappers: ReturnType<typeof mount>[] = []
const child = defineComponent({ template: '<div />' })
const dialog = defineComponent({ props: ['visible', 'duplicatePeriod'], template: '<div><slot /></div>' })
async function setup() {
  const wrapper = await mountSuspended(EmergencyClosureForm, {
    props: { teamId: 'team-a' },
    global: { mocks: { $t: t }, stubs: {
      EmergencyClosurePeriodInput: child, EmergencyClosureMessageEditor: child, EmergencyClosurePreview: child,
      EmergencyClosureHistory: child, EmergencyClosureConfirmDialog: dialog,
      Button: defineComponent({ props: ['label'], template: '<button>{{ label }}</button>' }), Checkbox: child,
    } },
  })
  wrappers.push(wrapper)
  await flushPromises()
  const vm = wrapper.vm as unknown as FormVm
  vm.startDate = '2030-01-02'; vm.endDate = '2030-01-03'
  vm.reason = 'reason'; vm.subject = 'subject'; vm.messageBody = 'body'
  await nextTick()
  return { wrapper, vm }
}
function row(startTime: string | null = null, endTime: string | null = null) {
  return { id: 1, teamId: 10, startDate: '2030-01-02', endDate: '2030-01-03', startTime, endTime, reason: 'r', subject: 's', sentCount: 1, createdAt: '' }
}
function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((r) => { resolve = r })
  return { resolve, promise }
}
beforeEach(() => {
  vi.clearAllMocks(); permission.allowed = true
  api.listClosures.mockResolvedValue({ data: [] }); api.sendClosure.mockResolvedValue({ data: { sentCount: 2 } })

})
afterEach(() => { wrappers.splice(0).forEach(w => w.unmount()); vi.unstubAllGlobals() })

describe('CMP-261108-1050 成功後のクリアと期間警告', () => {
  it.each([0, 2])('成功件数%sでも入力とプレビューを空にし結果を保持する', async (count) => {
    api.sendClosure.mockResolvedValue({ data: { sentCount: count } })
    const { vm } = await setup()
    vm.useTimeRange = true; vm.startHour = 9; vm.endHour = 11; vm.cancelReservations = true
    vm.applyTemplate(0); vm.previewDone = true; vm.previewItems = [row()]; vm.sendFieldErrors = { reason: 'old' }
    await vm.openConfirm(); await vm.confirmSend(); await nextTick()
    expect([vm.startDate, vm.endDate, vm.reason, vm.subject, vm.messageBody]).toEqual(['', '', '', '', ''])
    expect([vm.useTimeRange, vm.startHour, vm.endHour, vm.cancelReservations, vm.selectedTemplateIndex]).toEqual([false, null, null, false, null])
    expect(vm.sendFieldErrors).toEqual({}); expect(vm.previewItems).toEqual([]); expect(vm.previewDone).toBe(false)
    expect(vm.sendResult).toBe(count); expect(notification.success).toHaveBeenCalledTimes(1)
  })
  it.each(['input', 'team'])('POST成功待ちの%s変更は新しい入力を消さない', async (change) => {
    const { wrapper, vm } = await setup(); await vm.openConfirm()
    const pending = deferred<{ data: { sentCount: number } }>()
    api.sendClosure.mockReturnValueOnce(pending.promise)
    const send = vm.confirmSend()
    if (change === 'team') await wrapper.setProps({ teamId: 'team-b' })
    vm.reason = 'new draft'
    pending.resolve({ data: { sentCount: 2 } }); await send
    expect(vm.reason).toBe('new draft'); expect(vm.startDate).toBe('2030-01-02')
    if (change === 'team') { expect(vm.sendResult).toBeNull(); expect(notification.success).not.toHaveBeenCalled() }
  })
  it('送信前のプレビューが後着しても成功後に再表示しない', async () => {
    const { vm } = await setup()
    const pending = deferred<{ data: { affectedReservations: unknown[] } }>()
    api.previewClosure.mockReturnValueOnce(pending.promise)
    const preview = vm.loadPreview(); await vm.openConfirm(); await vm.confirmSend()
    pending.resolve({ data: { affectedReservations: [row()] } }); await preview
    expect(vm.previewItems).toEqual([]); expect(vm.previewDone).toBe(false)
  })
  it.each(['success', 'failure'])('離脱後のPOST %sで通知しない', async (outcome) => {
    const { wrapper, vm } = await setup(); await vm.openConfirm()
    let reject!: (reason: Error) => void
    const pending = deferred<{ data: { sentCount: number } }>()
    api.sendClosure.mockReturnValueOnce(new Promise((resolve, fail) => { pending.promise.then(resolve); reject = fail }))
    const send = vm.confirmSend(); wrapper.unmount()
    if (outcome === 'success') pending.resolve({ data: { sentCount: 2 } })
    else reject(new Error('late error'))
    await send
    expect(notification.success).not.toHaveBeenCalled(); expect(notification.error).not.toHaveBeenCalled()
  })
  it('離脱後の照合失敗で通知しない', async () => {
    const { wrapper, vm } = await setup(); let reject!: (reason: Error) => void
    api.listClosures.mockReturnValueOnce(new Promise((_resolve, fail) => { reject = fail }))
    const check = vm.openConfirm(); wrapper.unmount(); reject(new Error('late error')); await check
    expect(notification.error).not.toHaveBeenCalled()
  })
  it('別チームへ移動後のPOST失敗を現在の入力に表示しない', async () => {
    const { wrapper, vm } = await setup(); await vm.openConfirm(); let reject!: (reason: Error) => void
    api.sendClosure.mockReturnValueOnce(new Promise((_resolve, fail) => { reject = fail }))
    const send = vm.confirmSend(); await wrapper.setProps({ teamId: 'team-b' }); vm.reason = 'new draft'
    reject(new Error('late error')); await send
    expect(vm.sendFieldErrors).toEqual({}); expect(notification.error).not.toHaveBeenCalled(); expect(vm.reason).toBe('new draft')
  })
  it('POST失敗では入力と同内容再試行のキーを保持する', async () => {
    api.sendClosure.mockRejectedValueOnce(new Error('network'))
    const { vm } = await setup()
    await vm.openConfirm(); await vm.confirmSend()
    expect(vm.reason).toBe('reason'); expect(vm.startDate).toBe('2030-01-02')
    await vm.openConfirm(); await vm.confirmSend()
    expect(api.sendClosure.mock.calls[0]![2]).toBe(api.sendClosure.mock.calls[1]![2])
  })
  it('成功後の履歴失敗でも入力は空、成功結果を保つ', async () => {
    const { vm } = await setup(); await vm.openConfirm()
    api.listClosures.mockRejectedValueOnce(new Error('history'))
    await vm.confirmSend()
    expect(vm.reason).toBe(''); expect(vm.sendResult).toBe(2); expect(vm.historyLoadError).toBe(true)
    expect(notification.error).not.toHaveBeenCalled()
  })
  it.each([
    [null, null, false, null, null, true],
    ['09:00:00', '11:00:00', true, 9, 11, true],
    ['09:00', '11:00', true, 9, 11, true],
    ['09:00:01', '11:00:00', true, 9, 11, false],
    [null, null, true, 9, 11, false],
    ['09:00', '12:00', true, 9, 11, false],
    ['09:00', '11:00', false, null, null, false],
  ] as const)('期間照合 %s〜%s / %s %s〜%s => %s', async (from, to, timed, start, end, expected) => {
    const { wrapper, vm } = await setup()
    api.listClosures.mockResolvedValueOnce({ data: [row(from, to)] })
    vm.useTimeRange = timed; vm.startHour = start; vm.endHour = end; await nextTick()
    await vm.openConfirm(); await nextTick()
    expect(api.listClosures).toHaveBeenCalledTimes(2)
    expect(wrapper.findComponent(dialog).props('duplicatePeriod')).toBe(expected)
    expect(vm.showConfirm).toBe(true); expect(api.sendClosure).not.toHaveBeenCalled()
  })
  it('日付の片端が違う重複期間は同一扱いしない', async () => {
    const { wrapper, vm } = await setup()
    api.listClosures.mockResolvedValueOnce({ data: [{ ...row(), endDate: '2030-01-04' }] })
    await vm.openConfirm(); await nextTick()
    expect(wrapper.findComponent(dialog).props('duplicatePeriod')).toBe(false)
  })
  it('警告を見た後も既存の確認で送信できる', async () => {
    const { vm } = await setup()
    api.listClosures.mockResolvedValueOnce({ data: [row()] })
    await vm.openConfirm(); await vm.confirmSend()
    expect(api.sendClosure).toHaveBeenCalledTimes(1)
  })
  it('照合取得失敗では入力を残し警告してPOSTしない', async () => {
    const { vm } = await setup()
    api.listClosures.mockRejectedValueOnce(new Error('history'))
    await vm.openConfirm(); await vm.confirmSend()
    expect(vm.showConfirm).toBe(false); expect(vm.reason).toBe('reason')
    expect(notification.error).toHaveBeenCalledWith('emergency_closure.error.duplicate_check_failed')
    expect(api.sendClosure).not.toHaveBeenCalled()
  })
  it('照合中の連打はGET1回、入力変更した応答で確認を開かない', async () => {
    const { vm } = await setup(); const pending = deferred<{ data: ReturnType<typeof row>[] }>()
    api.listClosures.mockReturnValueOnce(pending.promise)
    const first = vm.openConfirm(); const second = vm.openConfirm()
    expect(api.listClosures).toHaveBeenCalledTimes(2)
    vm.reason = 'changed'; pending.resolve({ data: [row()] })
    await Promise.all([first, second]); expect(vm.showConfirm).toBe(false)
  })
  it('チーム切替で古い照合を反映しない', async () => {
    const { wrapper, vm } = await setup(); const pending = deferred<{ data: ReturnType<typeof row>[] }>()
    api.listClosures.mockReturnValueOnce(pending.promise)
    const first = vm.openConfirm(); await wrapper.setProps({ teamId: 'team-b' })
    pending.resolve({ data: [row()] }); await first
    expect(vm.showConfirm).toBe(false)
  })
  it('確認後に内容を変更したら再照合なしでPOSTしない', async () => {
    const { vm } = await setup(); await vm.openConfirm(); vm.endDate = '2030-01-05'
    await vm.confirmSend(); expect(api.sendClosure).not.toHaveBeenCalled()
  })
  it('権限がなければ送信ボタンを出さず照合もPOSTもしない', async () => {
    permission.allowed = false
    const { wrapper, vm } = await setup()
    expect(wrapper.findAll('button').some(b => b.text() === 'emergency_closure.button.bulk_send')).toBe(false)
    await vm.openConfirm(); await vm.confirmSend()
    expect(api.listClosures).toHaveBeenCalledTimes(1); expect(api.sendClosure).not.toHaveBeenCalled()
  })
  it('確認ダイアログへ6言語の警告を描画する', async () => {
    for (const locale of ['ja', 'en', 'zh', 'ko', 'es', 'de']) {
      const messages = JSON.parse(readFileSync(resolve(process.cwd(), 'app/locales', locale, 'reservation.json'), 'utf8').replace(/^\uFEFF/, ''))
      const warning = messages.emergency_closure.dialog.duplicate_period_warning
      const failure = messages.emergency_closure.error.duplicate_check_failed
      expect(warning).toBeTruthy(); expect(failure).toBeTruthy()
      if (locale !== 'ja') expect(warning + failure).not.toMatch(/[\u3040-\u30ff]/)
      const wrapper = mount(EmergencyClosureConfirmDialog, { props: { visible: true, periodText: 'p', reason: 'r', subject: 's', cancelReservations: false, duplicatePeriod: true }, global: { mocks: { $t: (key: string) => key.endsWith('duplicate_period_warning') ? warning : key }, stubs: { Dialog: defineComponent({ template: '<div><slot /><slot name="footer" /></div>' }), Button: child } } })
      expect(wrapper.get('[role="alert"]').text()).toBe(warning); wrapper.unmount()
    }
  })
})
