import { computed } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import ShiftEditPage from '~/pages/shift/[id]/edit.vue'

/**
 * シフト編集画面の日付・曜日・時間帯が、画面の言語の書き方で出る（CMP-260905-2214）。
 * 曜日の選択肢は、表示名だけが言語で変わり、送信に使う値（日曜=0）は変わらないことも確かめる。
 */
// 6言語の切り替えごとにロケールファイルを読み込むので、既定の 5 秒では足りないことがある
const SLOW = 60_000
const bulkCreateSlots = vi.fn()

mockNuxtImport('useShiftPermission', () => () => ({
  canManageShift: computed(() => true),
  canViewShift: computed(() => true),
  canViewHourlyRate: computed(() => true),
  isDeputyWithoutManage: computed(() => false),
  isScopeAdmin: computed(() => true),
  loadPermissions: async () => ({ ok: true }),
}))
mockNuxtImport('useRoute', () => () => ({ params: { id: '91' } }))
mockNuxtImport('useTeamStore', () => () => ({ myTeams: [{ id: 1, role: 'ADMIN' }], fetchMyTeams: vi.fn() }))
mockNuxtImport('useShiftApi', () => () => ({
  getSchedule: async () => ({
    id: 91, teamId: 1,
    content: { title: 'Shift', periodType: 'WEEKLY', note: null },
    period: { startDate: '2026-10-10', endDate: '2026-10-11', requestDeadline: null },
    status: { status: 'COLLECTING', publishedAt: null, publishedBy: null },
    audit: { createdBy: 3, createdAt: '2026-09-29T00:00:00', updatedAt: '2026-09-29T00:00:00' },
  }),
}))
mockNuxtImport('useShiftSlotApi', () => () => ({
  listSlots: async () => [{
    version: 0, id: 301, scheduleId: 91,
    time: { slotDate: '2026-10-10', startTime: '09:00:00', endTime: '12:00:00', endsNextDay: false },
    position: { positionId: null, positionName: null, requiredCount: 1 },
    assignedUserIds: [], assignmentMasked: false, note: null,
  }],
  deleteSlot: vi.fn(),
  bulkCreateSlots,
}))
mockNuxtImport('useShiftRequestApi', () => () => ({ listRequests: async () => [] }))
mockNuxtImport('useShiftPositionApi', () => () => ({ listPositions: async () => [] }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo') }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))

/** 2026-10-10 は土曜日。 */
const EXPECTED = {
  ja: { day: '10月10日 (土)', time: '09:00 〜 12:00', week: ['日', '月', '火', '水', '木', '金', '土'] },
  en: { day: 'Sat, Oct 10', time: '09:00 – 12:00', week: ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'] },
  zh: { day: '10月10日周六', time: '09:00 – 12:00', week: ['周日', '周一', '周二', '周三', '周四', '周五', '周六'] },
  ko: { day: '10월 10일 (토)', time: '09:00 – 12:00', week: ['일', '월', '화', '수', '목', '금', '토'] },
  es: { day: 'sáb, 10 oct', time: '09:00 – 12:00', week: ['dom', 'lun', 'mar', 'mié', 'jue', 'vie', 'sáb'] },
  de: { day: 'Sa., 10. Okt.', time: '09:00 – 12:00', week: ['So', 'Mo', 'Di', 'Mi', 'Do', 'Fr', 'Sa'] },
} as const
type Lang = keyof typeof EXPECTED

async function mountIn(lang: Lang) {
  await useNuxtApp().$i18n.setLocale(lang)
  const wrapper = await mountSuspended(ShiftEditPage, {
    global: { stubs: { ShiftStatusBadge: true, Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /><slot name="footer" /></div>' } } },
  })
  await flushPromises()
  return wrapper
}
type Page = Awaited<ReturnType<typeof mountIn>>
type Vm = { showBulkDialog: boolean; bulkForm: Record<string, unknown> & { dayOfWeeks: number[] }; handleBulkCreate: () => Promise<void> }
const weekButtons = (w: Page) => w.findAll('button.rounded-full')

beforeEach(() => bulkCreateSlots.mockReset().mockResolvedValue([]))
afterEach(async () => { await useNuxtApp().$i18n.setLocale('en') }, SLOW)

describe('シフト編集画面の日付・曜日・時間帯', () => {
  it.each(Object.keys(EXPECTED) as Lang[])('%s: 枠の日付と時間帯、曜日の選択肢がその言語の書き方で出る', async (lang) => {
    const w = await mountIn(lang)
    const { day, time, week } = EXPECTED[lang]
    expect(w.text()).toContain(day)
    expect(w.text()).toContain(time)
    expect(w.findAll('button').some((b) => b.attributes('aria-label')?.includes(day)), '読み上げ名の日付').toBe(true)
    ;(w.vm as unknown as Vm).showBulkDialog = true
    await flushPromises()
    expect(weekButtons(w).map((b) => b.text())).toEqual(week)
  }, SLOW)

  it('en: 「Mon」を選ぶと月曜日の枠だけを作る', async () => {
    const w = await mountIn('en')
    const vm = w.vm as unknown as Vm
    vm.showBulkDialog = true
    Object.assign(vm.bulkForm, { fromDate: new Date('2026-10-05T12:00:00+09:00'), toDate: new Date('2026-10-18T12:00:00+09:00') })
    await flushPromises()
    await weekButtons(w).find((b) => b.text() === 'Mon')!.trigger('click')
    await vm.handleBulkCreate()
    expect(bulkCreateSlots.mock.calls[0]![1].slots.map((s: { slotDate: string }) => s.slotDate)).toEqual(['2026-10-05', '2026-10-12'])
  }, SLOW)
})

describe('一括作成の再入防止', () => {
  it('成功後に閉じたダイアログでは再送せず、開き直すと再度作成できる', async () => {
    const w = await mountIn('en')
    const vm = w.vm as unknown as Vm
    vm.showBulkDialog = true
    Object.assign(vm.bulkForm, { fromDate: '2026-10-10', toDate: '2026-10-10' })
    await vm.handleBulkCreate()
    expect(vm.showBulkDialog).toBe(false)
    await vm.handleBulkCreate()
    expect(bulkCreateSlots).toHaveBeenCalledTimes(1)
    vm.showBulkDialog = true
    await vm.handleBulkCreate()
    expect(bulkCreateSlots).toHaveBeenCalledTimes(2)
  }, SLOW)

  it('失敗後はダイアログを開いたまま再試行できる', async () => {
    bulkCreateSlots.mockRejectedValueOnce(new Error('失敗'))
    const w = await mountIn('en')
    const vm = w.vm as unknown as Vm
    vm.showBulkDialog = true
    Object.assign(vm.bulkForm, { fromDate: '2026-10-10', toDate: '2026-10-10' })
    await vm.handleBulkCreate()
    expect(vm.showBulkDialog).toBe(true)
    await vm.handleBulkCreate()
    expect(bulkCreateSlots).toHaveBeenCalledTimes(2)
    expect(vm.showBulkDialog).toBe(false)
  }, SLOW)
})
