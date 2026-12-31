import { useNuxtApp } from '#app'
import { defineComponent, h, ref } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import DatePicker from 'primevue/datepicker'
import ScheduleEventForm from '~/components/schedule/ScheduleEventForm.vue'
import ScheduleEventBasicFields from '~/components/schedule/event-form/ScheduleEventBasicFields.vue'
import { useAuthStore } from '~/stores/useAuthStore'
import { applyDatePickerManualInputFix } from '~/utils/primevueDatePickerManualInput'
import { PERSONAL_SCOPE_KEY, scheduleScopeKey } from '~/utils/scheduleScopeKey'

/**
 * [P2回帰・検分四巡目] ScheduleEventForm の `saved` イベントが渡すスコープの回帰テスト。
 *
 * 背景: 保存 API の応答を待っている間、スコープ選択欄（submitting 中も操作可能）を
 * ユーザーが変更できる。以前は `emit('saved', effectiveScope.value)` がリアクティブな
 * 「現在値」を読んでいたため、API が実際に保存した先とは異なるスコープが呼び出し側へ
 * 渡ってしまっていた（await を跨いでリアクティブな値を読む一般的な誤り）。
 * API 呼び出しの直前にスコープをスナップショットし、`emit` にはそれだけを渡すよう修正した。
 */

const scheduleApiMock = {
  createSchedule: vi.fn(),
  createPersonalSchedule: vi.fn(),
  updateSchedule: vi.fn(),
  updatePersonalSchedule: vi.fn(),
  getSchedule: vi.fn(),
  getMyScheduleDetail: vi.fn(),
}
const notificationMock = { success: vi.fn(), error: vi.fn(), warn: vi.fn() }
const errorHandlerMock = { handleApiError: vi.fn(), getFieldErrors: vi.fn(() => ({})) }
const googleCalendarMock = { googleSyncEnabled: ref(false), fetchPersonalSyncStatus: vi.fn() }
const previewApiMock = vi.fn()
const expectedScheduleState = {
  updatedAt: '2026-09-22T09:00:00+09:00', title: 'Recurring meeting',
  startAt: '2026-09-22T10:00:00+09:00', endAt: '2026-09-22T11:00:00+09:00', allDay: false, status: 'SCHEDULED',
  schedules: [{ id: 42, updatedAt: '2026-09-22T09:00:00+09:00', title: 'Recurring meeting', startAt: '2026-09-22T10:00:00+09:00', endAt: '2026-09-22T11:00:00+09:00', allDay: false, status: 'SCHEDULED' }],
}
mockNuxtImport('useApi', () => () => previewApiMock)

vi.mock('~/composables/useScheduleApi', () => ({ useScheduleApi: () => scheduleApiMock }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => notificationMock }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => errorHandlerMock }))
vi.mock('~/composables/useGoogleCalendarApi', () => ({ useGoogleCalendarApi: () => googleCalendarMock }))

// Dialog は visible=false でも子を描画してしまうと逆に自然なので、visible に関わらず
// 常時スロットを描画する軽量スタブに置き換える（フッターの保存ボタンへ確実に到達するため）。
const DialogStub = defineComponent({
  name: 'Dialog',
  props: { visible: Boolean, header: String },
  emits: ['update:visible', 'hide'],
  setup(_props, { slots, attrs }) {
    return () => h('div', { ...attrs, 'data-testid': attrs['data-testid'] ?? 'dialog-stub' }, [slots.default?.(), slots.footer?.()])
  },
})

// スコープ選択欄。実運用と同じく v-model:selected-scope-key で親の selectedScopeKey を変更する。
const ScopeSelectorStub = defineComponent({
  name: 'ScheduleEventScopeSelector',
  props: {
    selectedScopeKey: String,
    scopeOptions: { type: Array, default: () => [] },
  },
  emits: ['update:selectedScopeKey'],
  setup(props, { emit }) {
    return () =>
      h(
        'select',
        {
          'data-testid': 'scope-selector-stub',
          value: props.selectedScopeKey,
          onChange: (e: Event) => emit('update:selectedScopeKey', (e.target as HTMLSelectElement).value),
        },
        (props.scopeOptions as Array<{ value: string; label: string }>).map(o =>
          h('option', { value: o.value }, o.label),
        ),
      )
  },
})

// タイトルと時刻のユーザー入力を再現する軽量スタブ（v-model:form）。
const BasicFieldsStub = defineComponent({
  name: 'ScheduleEventBasicFields',
  props: { form: { type: Object, required: true }, timeOptions: { type: Array, default: () => [] } },
  emits: ['update:form'],
  setup(props, { emit }) {
    return () =>
      h('div', [h('input', {
        'data-testid': 'title-input',
        value: (props.form as { title: string }).title,
        onInput: (e: Event) =>
          emit('update:form', { ...(props.form as object), title: (e.target as HTMLInputElement).value }),
      }), h('input', {
        'data-testid': 'start-time-input',
        value: (props.form as { startTime: string }).startTime,
        onInput: (e: Event) =>
          emit('update:form', { ...(props.form as object), startTime: (e.target as HTMLInputElement).value }),
      })])
  },
})

// PrimeVue Button の軽量スタブ。auto-stub（true）は label prop をテキストとして描画しないため、
// フッターの「作成」ボタンをテキストで特定できるよう、label をそのまま描画する形にする。
const ButtonStub = defineComponent({
  name: 'Button',
  props: { label: String, icon: String, loading: Boolean, text: Boolean },
  emits: ['click'],
  setup(props, { emit, attrs }) {
    return () => h('button', { ...attrs, type: 'button', onClick: (e: Event) => emit('click', e) }, props.label)
  },
})

const globalStubs = {
  Dialog: DialogStub,
  ScheduleEventScopeSelector: ScopeSelectorStub,
  ScheduleEventBasicFields: BasicFieldsStub,
  ScheduleTargetPicker: true,
  ScheduleEventRecurrenceInput: true,
  ScheduleEventReminderInput: true,
  ScheduleEventScheduledAttachmentInput: true,
  ScheduleEventColorPicker: true,
  Checkbox: true,
  Textarea: true,
  Button: ButtonStub,
}

// 選択肢の鍵は実運用（useMyCalendarData.availableScopes）と同じく scheduleScopeKey で作る。
// レイヤー API 由来のスコープ種別は大文字（TEAM）で、ダイアログの props は小文字（team）— この
// 食い違いこそが欠陥2 の温床だったため、テストでもその非対称を再現する。
const teamScope = { label: 'チームA', value: scheduleScopeKey('TEAM', 't1'), isPersonal: false, scopeType: 'team' as const, scopeId: 't1' }
const personalScope = { label: '個人', value: PERSONAL_SCOPE_KEY, isPersonal: true, scopeType: 'team' as const, scopeId: '' }

describe('CMP-260902-0058: 共有予定の説明文を未編集保存しても失わない', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    scheduleApiMock.getSchedule.mockReset()
    scheduleApiMock.updateSchedule.mockReset()
    previewApiMock.mockReset().mockResolvedValue({ data: { expectedScheduleState, activities: [] } })
  })

  it.each(['team', 'organization'] as const)('%s の詳細説明をフォームへ復元し、そのまま更新する', async (scopeType) => {
    const description = '集合は正門\n持ち物：水筒'
    scheduleApiMock.getSchedule.mockResolvedValue({
      data: {
        id: 42,
        content: { title: '集合案内', eventType: 'OTHER', attendanceRequired: false },
        time: { startAt: '2026-09-22T10:00:00', endAt: '2026-09-22T11:00:00', allDay: false },
        detail: { description, color: '#a855f7', visibility: 'MEMBERS_ONLY' },
        reminders: [],
        scheduledTasks: [],
      },
    })
    scheduleApiMock.updateSchedule.mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType, scopeId: 'scope-1', scheduleId: 42 },
      global: { stubs: globalStubs },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()

    expect(wrapper.findComponent(BasicFieldsStub).props('form').description).toBe(description)
    expect(wrapper.findComponent({ name: 'ScheduleEventColorPicker' }).exists()).toBe(false)
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    await flushPromises()

    expect(scheduleApiMock.updateSchedule).toHaveBeenCalledWith(
      scopeType, 'scope-1', 42, expect.objectContaining({ description }), undefined,
    )
    expect(scheduleApiMock.updateSchedule.mock.calls[0]?.[3]).not.toHaveProperty('color')
    wrapper.unmount()
  })
})

describe('CMP-260910-1557 統合予定の日付の手入力', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    applyDatePickerManualInputFix(DatePicker)
    scheduleApiMock.createSchedule.mockReset().mockResolvedValue({ data: { id: 1 } })
  })

  async function openDateFields(withScopeOptions = false) {
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: {
        visible: true,
        scopeType: 'team',
        scopeId: 't1',
        scopeOptions: withScopeOptions ? [teamScope, personalScope] : undefined,
      },
      attachTo: document.body,
      global: { stubs: {
        Dialog: DialogStub,
        ScheduleTargetPicker: true,
        ScheduleEventScopeSelector: ScopeSelectorStub,
        Select: true,
      } },
    })
    const form = wrapper.getComponent(ScheduleEventBasicFields).props('form')
    form.title = '日付変更のある予定'
    form.recurrence = true
    form.recurrenceType = 'DAILY'
    form.recurrenceEndType = 'DATE'
    form.reminders = [{ key: 'rem-1', kind: 'ABSOLUTE', relativeValue: 30, relativeUnit: 'MINUTES', absoluteAt: null }]
    form.scheduledSurvey.enabled = true
    form.scheduledAttendance.enabled = true
    await wrapper.vm.$nextTick()
    const fields = wrapper.findAllComponents(DatePicker)
    expect(fields).toHaveLength(7)
    for (const [index, field] of fields.entries()) {
      const date = `2099/09/${[15, 18, 29, 11, 12, 13, 14][index]}`
      await field.get('input').setValue(field.props('showTime') ? `${date} 17:30` : date)
    }
    return { wrapper, form, fields, save: wrapper.get('[data-testid="schedule-submit"]') }
  }

  it.each([[3, '絶対リマインダー'], [4, 'アンケート'], [5, '出欠']] as const)(
    '%s: %s の過去判定はプロフィールTZで送る瞬間を使う',
    async (index, _label) => {
      const { wrapper, fields, save } = await openDateFields()
      const now = vi.spyOn(Date, 'now').mockReturnValue(Date.parse('2099-09-01T17:45:00Z'))
      try {
        const input = fields[index]!.get('input')
        // JST の 18:00 は、UTC の現在 17:45 より前。
        await input.setValue('2099/09/01 18:00')
        await save.trigger('click')
        expect(scheduleApiMock.createSchedule).not.toHaveBeenCalled()
        await input.setValue('2099/09/02 18:00')
        await save.trigger('click')
        expect(scheduleApiMock.createSchedule).toHaveBeenCalledOnce()
      } finally {
        now.mockRestore()
        wrapper.unmount()
      }
    },
  )

  it('共有予定の予約と絶対リマインダーは表示と同期プレビューで元の瞬間を保つ', async () => {
    scheduleApiMock.getSchedule.mockReset().mockResolvedValue({
      data: {
        content: { title: '日時を保持する予定' },
        time: { startAt: '2099-09-22T10:00:00', endAt: '2099-09-22T11:00:00' },
        reminders: [{ reminderKind: 'ABSOLUTE', remindAt: '2099-09-21T07:15:00.123456Z' }],
        scheduledTasks: [
          { taskType: 'SURVEY', status: 'PENDING', scheduledAt: '2099-09-21T08:30:00Z' },
          { taskType: 'ATTENDANCE', status: 'PENDING', scheduledAt: '2099-09-21T18:30:00+09:00' },
        ],
      },
    })
    scheduleApiMock.updateSchedule.mockReset().mockResolvedValue({ data: {} })
    previewApiMock.mockReset().mockResolvedValue({ data: { expectedScheduleState, activities: [] } })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: true, scopeType: 'team', scopeId: 's1', scheduleId: 42 },
      global: { stubs: { Dialog: DialogStub, ScheduleTargetPicker: true, Select: true } },
    })
    try {
      await flushPromises()
      const timed = wrapper.findAllComponents(DatePicker).filter(field => field.props('showTime'))
      expect(timed.map(field => field.get('input').element.value)).toEqual([
        '2099/09/21 16:15', '2099/09/21 17:30', '2099/09/21 18:30', '',
      ])
      await timed[3]!.get('input').setValue('2099/09/21 22:45')
      await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
      await flushPromises()
      const saved = {
        reminders: [{ reminderKind: 'ABSOLUTE', remindAt: '2099-09-21T07:15:00.123456Z' }],
        scheduledSurveys: [expect.objectContaining({ scheduledAt: '2099-09-21T08:30:00Z' })],
        scheduledAttendance: expect.objectContaining({
          scheduledAt: '2099-09-21T18:30:00+09:00',
          attendanceDeadline: '2099-09-21T22:45:00+09:00',
        }),
      }
      expect(previewApiMock.mock.calls[0]![1].body.scheduleUpdate).toMatchObject(saved)
      expect(scheduleApiMock.updateSchedule).toHaveBeenCalledExactlyOnceWith(
        'team', 's1', 42, expect.objectContaining(saved), undefined,
      )
    } finally {
      wrapper.unmount()
    }
  })

  it.each([false, true])('DST重複時刻の絶対リマインダーを保存する（時刻を編集: %s）', async (edited) => {
    scheduleApiMock.getMyScheduleDetail.mockReset().mockResolvedValue({
      data: {
        content: { title: 'DST境界の予定' },
        time: { startAt: '2099-11-02T10:00:00', endAt: '2099-11-02T11:00:00' },
        detailedReminders: [{ reminderKind: 'ABSOLUTE', remindAt: '2099-11-01T01:30:00-05:00' }],
      },
    })
    scheduleApiMock.updatePersonalSchedule.mockReset().mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: 'team', scopeId: '', isPersonal: true, scheduleId: 42 },
      global: { stubs: { Dialog: DialogStub, Select: true } },
    })
    const now = vi.spyOn(Date, 'now').mockReturnValue(Date.parse('2099-11-01T06:00:00Z'))
    try {
      useAuthStore().user = {
        id: 1, email: 'user@example.com', fullName: 'Test User', profileImageUrl: null, timezone: 'America/New_York',
      }
      await wrapper.setProps({ visible: true })
      await flushPromises()
      const reminder = wrapper.findAllComponents(DatePicker).find(field => field.props('showTime'))
      const input = reminder!.get('input')
      expect(input.element.value).toBe('2099/11/01 01:30')
      if (edited) await input.setValue('2099/11/01 02:30')
      await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
      await flushPromises()
      expect(scheduleApiMock.updatePersonalSchedule).toHaveBeenCalledExactlyOnceWith(
        42, expect.objectContaining({
          absoluteReminders: [edited ? '2099-11-01T02:30:00-05:00' : '2099-11-01T01:30:00-05:00'],
        }),
      )
    } finally {
      now.mockRestore()
      useAuthStore().user = null
      wrapper.unmount()
    }
  })

  it('繰り返し終了日は端末とプロフィールTZが異なっても指定日で保存する', async () => {
    const { wrapper, save } = await openDateFields()
    try {
      useAuthStore().user = {
        id: 1, email: 'user@example.com', fullName: 'Test User', profileImageUrl: null, timezone: 'Etc/GMT+12',
      }
      await save.trigger('click')
      expect(scheduleApiMock.createSchedule).toHaveBeenCalledExactlyOnceWith('team', 't1', expect.objectContaining({
        recurrenceRule: expect.objectContaining({ endDate: '2099-09-29' }),
        startAt: '2099-09-15T09:00:00-12:00',
      }))
    } finally {
      useAuthStore().user = null
      wrapper.unmount()
    }
  })

  it.each([
    [false, '2099-09-30'],
    [true, '2099-09-30'],
    [false, '2099-09-30T10:00:00+09:00'],
  ] as const)('既存の繰り返し終了日は西側端末でも暦日とISOを区別する（個人: %s、値: %s）', async (isPersonal, endDate) => {
    const rule = { type: 'WEEKLY', interval: 1, endType: 'DATE', endDate }
    const get = isPersonal ? scheduleApiMock.getMyScheduleDetail : scheduleApiMock.getSchedule
    get.mockResolvedValueOnce({
      data: { recurrenceInfo: { recurrenceRule: rule }, status: { recurrenceRule: rule } },
    })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: true, isPersonal, scopeType: 'team', scopeId: 's1', scheduleId: 42 },
      global: { stubs: { Dialog: DialogStub, ScheduleTargetPicker: true, Select: true } },
    })
    try {
      await flushPromises()
      const dateFields = wrapper.findAllComponents(DatePicker)
      expect(dateFields).toHaveLength(3)
      const field = dateFields[2]!
      if (endDate.includes('T')) expect(field.props('modelValue')).toEqual(new Date(endDate))
      else expect(field.get('input').element.value).toBe('2099/09/30')
    } finally {
      wrapper.unmount()
    }
  })

  it.each([
    ['開始日', 0, '2099/09/31', '2099/09/16', { startAt: expect.stringMatching(/^2099-09-16T/) }],
    ['終了日', 1, '2099/09/', '2099/09/19', { endAt: expect.stringMatching(/^2099-09-19T/) }],
    ['繰り返し終了日', 2, '2099/09/29 extra', '2099/09/30', { recurrenceRule: expect.objectContaining({ endDate: '2099-09-30' }) }],
    ['絶対リマインダー', 3, '2099/09/11 17:', '2099/09/11 17:45', { reminders: [expect.objectContaining({ remindAt: expect.stringMatching(/^2099-09-11T17:45/) })] }],
    ['予約アンケート日時', 4, '2099/09/12 17:301', '2099/09/12 17:45', { scheduledSurveys: [expect.objectContaining({ scheduledAt: expect.stringMatching(/^2099-09-12T17:45/) })] }],
    ['予約出欠日時', 5, '2099/09/13 24:00', '2099/09/13 17:45', { scheduledAttendance: expect.objectContaining({ scheduledAt: expect.stringMatching(/^2099-09-13T17:45/) }) }],
    ['出欠締切', 6, '2099/09/14 17:', '', { scheduledAttendance: expect.objectContaining({ attendanceDeadline: undefined }) }],
  ] as const)('%s の無効入力を保存せず、修正した値を保存する', async (_label, index, invalid, corrected, data) => {
    const { wrapper, fields, save } = await openDateFields()
    try {
      const input = fields[index]!.get('input')
      await input.setValue(invalid)
      await save.trigger('click')
      expect(scheduleApiMock.createSchedule).not.toHaveBeenCalled()
      await input.trigger('blur')
      await wrapper.vm.$nextTick()
      await save.trigger('click')
      expect(scheduleApiMock.createSchedule).not.toHaveBeenCalled()
      expect(input.element.value).toBe(invalid)
      expect(wrapper.find('[role="alert"]').exists()).toBe(true)
      await input.setValue(corrected)
      await save.trigger('click')
      expect(scheduleApiMock.createSchedule).toHaveBeenCalledExactlyOnceWith('team', 't1', expect.objectContaining(data))
    } finally {
      wrapper.unmount()
    }
  })

  it('無効な終了日は、カレンダーから明示的に選び直すと保存できる', async () => {
    const { wrapper, fields, save } = await openDateFields()
    try {
      const picker = fields[1]!
      const input = picker.get('input')
      await input.setValue('2099/09/31')
      await input.trigger('blur')
      const calendarButton = picker.get('button[aria-haspopup="dialog"]')
      await calendarButton.trigger('click')
      const calendar = document.getElementById(calendarButton.attributes('aria-controls') ?? '')
      const day = calendar?.querySelector<HTMLElement>('td[aria-label="19"] span')
      expect(day).not.toBeNull()
      day!.click()
      await wrapper.vm.$nextTick()
      await save.trigger('click')
      expect(scheduleApiMock.createSchedule).toHaveBeenCalledExactlyOnceWith(
        'team', 't1', expect.objectContaining({ endAt: expect.stringMatching(/^2099-09-19T/) }),
      )
    } finally {
      wrapper.unmount()
    }
  })

  it('共有スコープへ戻っても無効な予約日時を保持し、予約の無効化で送信対象から外せる', async () => {
    const { wrapper, form, fields, save } = await openDateFields(true)
    try {
      const input = fields[4]!.get('input')
      await input.setValue('2099/09/12 17:')
      await input.trigger('blur')
      const scope = wrapper.get('[data-testid="scope-selector-stub"]')
      await scope.setValue(PERSONAL_SCOPE_KEY)
      await scope.setValue(teamScope.value)
      await save.trigger('click')
      expect(scheduleApiMock.createSchedule).not.toHaveBeenCalled()

      form.scheduledSurvey.enabled = false
      await wrapper.vm.$nextTick()
      await save.trigger('click')
      expect(scheduleApiMock.createSchedule).toHaveBeenCalledOnce()
      expect(scheduleApiMock.createSchedule.mock.calls[0]![2]).not.toHaveProperty('scheduledSurveys')
    } finally {
      wrapper.unmount()
    }
  })

  it.each([
    ['team', 'teams'],
    ['organization', 'organizations'],
  ] as const)('%s の活動同期の確認待ちに無効になった日付は、訂正して再送するまで更新しない', async (scopeType, scopePath) => {
    scheduleApiMock.getSchedule.mockReset().mockResolvedValue({
      data: {
        content: { title: '活動同期付きの予定' },
        time: { startAt: '2026-09-22T10:00:00+09:00', endAt: '2026-09-22T11:00:00+09:00', allDay: false },
      },
    })
    scheduleApiMock.updateSchedule.mockReset().mockResolvedValue({ data: {} })
    const response = { data: { expectedScheduleState, activities: [] } }
    let finishPreview!: (value: typeof response) => void
    const delayed = new Promise<typeof response>(resolve => { finishPreview = resolve })
    previewApiMock.mockReset().mockReturnValueOnce(delayed).mockResolvedValue(response)
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: true, scopeType, scopeId: 's1', scheduleId: 42 },
      global: { stubs: { Dialog: DialogStub, ScheduleTargetPicker: true, Select: true } },
    })
    try {
      await flushPromises()
      const startDate = wrapper.get('#schedule-start-date')
      const save = wrapper.get('[data-testid="schedule-submit"]')
      await save.trigger('click')
      expect(previewApiMock).toHaveBeenCalledExactlyOnceWith(
        `/api/v1/${scopePath}/s1/schedules/42/activity-sync-preview`,
        expect.objectContaining({
          body: expect.objectContaining({
            scheduleUpdate: expect.objectContaining({ startAt: '2026-09-22T10:00:00+09:00' }),
          }),
        }),
      )

      await startDate.setValue('2026/09/31')
      await startDate.trigger('blur')
      finishPreview(response)
      await flushPromises()
      expect(scheduleApiMock.updateSchedule).not.toHaveBeenCalled()
      expect(wrapper.emitted('saved')).toBeUndefined()
      expect(wrapper.get('[role="alert"]').text()).toBe('Enter a valid date.')

      await startDate.setValue('2026/09/23')
      await save.trigger('click')
      await flushPromises()
      expect(previewApiMock).toHaveBeenCalledTimes(2)
      expect(scheduleApiMock.updateSchedule).toHaveBeenCalledExactlyOnceWith(
        scopeType, 's1', 42,
        expect.objectContaining({ startAt: '2026-09-23T10:00:00+09:00' }),
        undefined,
      )
    } finally {
      wrapper.unmount()
    }
  })

  it.each(['survey-off', 'date-and-recurrence'] as const)('活動同期の確認中に %s が変われば、再送時の内容だけを更新する', async (change) => {
    notificationMock.warn.mockClear()
    scheduleApiMock.getSchedule.mockReset().mockResolvedValue({
      data: {
        content: { title: '活動同期付きの予定' },
        time: { startAt: '2099-09-22T10:00:00+09:00', endAt: '2099-09-27T11:00:00+09:00', allDay: false },
        scheduledTasks: [{ taskType: 'SURVEY', status: 'PENDING', scheduledAt: '2099-09-21T17:30:00+09:00' }],
      },
    })
    scheduleApiMock.updateSchedule.mockReset().mockResolvedValue({ data: {} })
    const response = { data: { expectedScheduleState, activities: [] } }
    let finishPreview!: (value: typeof response) => void
    const delayed = new Promise<typeof response>(resolve => { finishPreview = resolve })
    previewApiMock.mockReset().mockReturnValueOnce(delayed).mockResolvedValue(response)
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: true, scopeType: 'team', scopeId: 's1', scheduleId: 42 },
      global: { stubs: { Dialog: DialogStub, ScheduleTargetPicker: true, Select: true } },
    })
    try {
      await flushPromises()
      const form = wrapper.getComponent(ScheduleEventBasicFields).props('form')
      form.recurrence = true
      form.recurrenceEndType = 'DATE'
      form.recurrenceEndDate = new Date(2099, 8, 30)
      await wrapper.vm.$nextTick()
      const save = wrapper.get('[data-testid="schedule-submit"]')
      await save.trigger('click')
      expect(previewApiMock).toHaveBeenCalledOnce()
      expect(previewApiMock.mock.calls[0]![1].body.scheduleUpdate).toMatchObject({
        startAt: '2099-09-22T10:00:00+09:00',
        recurrenceRule: { endType: 'DATE', endDate: '2099-09-30' },
        scheduledSurveys: [expect.objectContaining({ scheduledAt: '2099-09-21T17:30:00+09:00' })],
      })

      if (change === 'survey-off') {
        const surveyDate = wrapper.findAllComponents(DatePicker).find(field => field.props('showTime'))!.get('input')
        await surveyDate.setValue('2099/09/21 17:')
        expect(wrapper.get('[role="alert"]').text()).toBe('Enter a valid date and time.')
        form.scheduledSurvey.enabled = false
        await wrapper.vm.$nextTick()
        expect(wrapper.find('[role="alert"]').exists()).toBe(false)
      } else {
        await wrapper.get('#schedule-start-date').setValue('2099/09/23')
        await wrapper.get('#schedule-end-date').setValue('2099/09/28')
        form.recurrenceEndType = 'COUNT'
        await wrapper.vm.$nextTick()
      }
      finishPreview(response)
      await flushPromises()
      expect(scheduleApiMock.updateSchedule).not.toHaveBeenCalled()
      expect(wrapper.emitted('saved')).toBeUndefined()
      expect(notificationMock.warn).toHaveBeenCalledExactlyOnceWith('Unsaved changes')

      await save.trigger('click')
      await flushPromises()
      expect(previewApiMock).toHaveBeenCalledTimes(2)
      expect(scheduleApiMock.updateSchedule).toHaveBeenCalledOnce()
      const sent = scheduleApiMock.updateSchedule.mock.calls[0]![3]
      expect(sent).toMatchObject(previewApiMock.mock.calls[1]![1].body.scheduleUpdate)
      if (change === 'survey-off') {
        expect(sent).not.toHaveProperty('scheduledSurveys')
      } else {
        expect(sent).toMatchObject({
          startAt: '2099-09-23T10:00:00+09:00',
          endAt: '2099-09-28T11:00:00+09:00',
          recurrenceRule: { endType: 'COUNT', count: 10 },
        })
      }
    } finally {
      wrapper.unmount()
    }
  })
})

describe('ScheduleEventForm: saved イベントのスコープ', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    scheduleApiMock.createSchedule.mockReset()
    scheduleApiMock.createPersonalSchedule.mockReset()
    scheduleApiMock.updateSchedule.mockReset()
    scheduleApiMock.updatePersonalSchedule.mockReset()
    notificationMock.success.mockReset()
    errorHandlerMock.handleApiError.mockReset()
  })

  it('日付指定の新規作成が保存失敗しても入力を保持し、savedや閉じるイベントを発火しない', async () => {
    scheduleApiMock.createPersonalSchedule.mockRejectedValueOnce(new Error('保存失敗'))
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: 'team', scopeId: '', isPersonal: true, initialDate: '2026-08-06' },
      global: { stubs: globalStubs },
    })
    await wrapper.setProps({ visible: true })
    await wrapper.get('[data-testid="title-input"]').setValue('入力を保持する予定')

    const submit = wrapper.findAll('button').find(button => button.text() === wrapper.vm.$t('button.create'))!
    await submit.trigger('click')
    await flushPromises()

    expect(scheduleApiMock.createPersonalSchedule).toHaveBeenCalledOnce()
    expect((wrapper.get('[data-testid="title-input"]').element as HTMLInputElement).value).toBe('入力を保持する予定')
    const form = wrapper.findComponent(BasicFieldsStub).props('form') as { startDate: Date }
    expect([form.startDate.getFullYear(), form.startDate.getMonth() + 1, form.startDate.getDate()]).toEqual([2026, 8, 6])
    expect(wrapper.emitted('saved')).toBeUndefined()
    expect(wrapper.emitted('update:visible')).toBeUndefined()
    expect(errorHandlerMock.handleApiError).toHaveBeenCalledOnce()
  })

  it('[P2回帰] 保存API応答待ち中にスコープを変更しても、saved には変更前（実際に保存した）スコープが渡る', async () => {
    // createSchedule の解決を自分で制御できるようにする（応答待ちを再現するため）
    let resolveCreate: (value: unknown) => void = () => {}
    const pending = new Promise((resolve) => { resolveCreate = resolve })
    scheduleApiMock.createSchedule.mockReturnValue(pending)

    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: {
        visible: true,
        scopeType: 'team',
        scopeId: 't1',
        isPersonal: false,
        initialDate: '2026-08-06',
        scopeOptions: [teamScope, personalScope],
      },
      global: { stubs: globalStubs },
    })

    // タイトルを入力する（送信バリデーションを通すため）
    await wrapper.get('[data-testid="title-input"]').setValue('検分四巡目テスト予定')

    // 保存ボタンを押す（作成先はチームA＝team_t1 のまま）
    const buttons = wrapper.findAll('button')
    const submitButton = buttons.find(b => b.text() === wrapper.vm.$t('button.create'))
    expect(submitButton).toBeTruthy()
    await submitButton!.trigger('click')
    await flushPromises()

    // 実際に呼ばれた API はチームA向け（スナップショットがここで固定される）
    expect(scheduleApiMock.createSchedule).toHaveBeenCalledWith('team', 't1', expect.anything())

    // API 応答待ちの間に、ユーザーがスコープ選択欄を「個人」へ変更する
    await wrapper.get('[data-testid="scope-selector-stub"]').setValue('personal')
    await wrapper.vm.$nextTick()

    // ここで API が解決する
    resolveCreate({ data: { id: 1 } })
    await flushPromises()
    await wrapper.vm.$nextTick()

    // saved に渡るスコープは「変更前」（実際に保存した）チームAのままでなければならない
    const savedEvents = wrapper.emitted('saved')
    expect(savedEvents).toBeTruthy()
    expect(savedEvents![0]).toEqual([{ isPersonal: false, scopeType: 'team', scopeId: 't1' }])
  })
})

/**
 * F03.19 実機E2E 欠陥2 の回帰テスト。
 *
 * 選択肢側は `TEAM:<slug>`、ダイアログ側は `team_<slug>` と鍵の形式が食い違っていたため、
 * 初期表示ではどの作成先ボタンにも選択状態が付かなかった（保存先自体は props フォールバックで
 * 正しかったので、既存テスト（saved イベント）は緑のまま通り抜けていた）。
 * ここでは **選択肢のどれかに一致すること** そのものを検証する。
 */
describe('ScheduleEventForm: 作成先の初期選択', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it('初期表示の選択鍵が、選択肢（availableScopes と同じ形式）の値と一致する', async () => {
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: {
        visible: true,
        scopeType: 'team',
        scopeId: 't1',
        isPersonal: false,
        scopeOptions: [teamScope, personalScope],
      },
      global: { stubs: globalStubs },
    })

    const selector = wrapper.findComponent(ScopeSelectorStub)
    expect(selector.exists()).toBe(true)
    const key = selector.props('selectedScopeKey')
    // 「選択肢のいずれかに一致する」ことが要件。'personal' 等と偶然一致して緑にならないよう、
    // どの選択肢に一致したかまで確かめる。
    expect([teamScope.value, personalScope.value]).toContain(key)
    expect(key).toBe(teamScope.value)
  })

  it('個人予定として開いたときは個人の選択肢に一致する', async () => {
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: {
        visible: true,
        scopeType: 'team',
        scopeId: '',
        isPersonal: true,
        scopeOptions: [teamScope, personalScope],
      },
      global: { stubs: globalStubs },
    })

    expect(wrapper.findComponent(ScopeSelectorStub).props('selectedScopeKey')).toBe(personalScope.value)
  })
})

describe('ScheduleEventForm: recurrence update scope', () => {
  async function mountRecurringEdit() {
    scheduleApiMock.getSchedule.mockResolvedValue({
      data: {
        content: { title: 'Recurring meeting', eventType: 'PRACTICE' },
        time: { startAt: '2026-09-22T10:00:00', endAt: '2026-09-22T11:00:00', allDay: false },
        recurrenceInfo: { recurrenceRule: JSON.stringify({ type: 'WEEKLY', interval: 1, daysOfWeek: ['MONDAY'], endType: 'NEVER' }) },
      },
    })
    scheduleApiMock.updateSchedule.mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: 'team', scopeId: 't1', scheduleId: 42 },
      global: { stubs: globalStubs },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    return wrapper
  }

  beforeEach(() => {
    setActivePinia(createPinia())
    scheduleApiMock.getSchedule.mockReset()
    scheduleApiMock.getMyScheduleDetail.mockReset()
    scheduleApiMock.updateSchedule.mockReset()
    scheduleApiMock.updatePersonalSchedule.mockReset()
    previewApiMock.mockReset().mockResolvedValue({ data: { expectedScheduleState, activities: [] } })
  })

  it('offers only this and this-and-following choices before saving a recurring event', async () => {
    const wrapper = await mountRecurringEdit()
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')

    expect(wrapper.find('[data-testid="recurrence-update-scope-dialog"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="recurrence-update-this"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="recurrence-update-following"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="recurrence-update-all"]').exists()).toBe(false)
    expect(scheduleApiMock.updateSchedule).not.toHaveBeenCalled()
  })

  it.each([
    ['recurrence-update-this', 'THIS_ONLY'],
    ['recurrence-update-following', 'THIS_AND_FOLLOWING'],
  ])('sends the selected scope once: %s', async (testId, updateScope) => {
    const wrapper = await mountRecurringEdit()
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    await wrapper.get(`[data-testid="${testId}"]`).trigger('click')
    await flushPromises()

    expect(scheduleApiMock.updateSchedule).toHaveBeenCalledTimes(1)
    expect(previewApiMock).toHaveBeenCalledWith('/api/v1/teams/t1/schedules/42/activity-sync-preview', {
      method: 'POST', body: { scheduleUpdate: expect.objectContaining({ title: 'Recurring meeting' }), updateScope },
    })
    expect(scheduleApiMock.updateSchedule).toHaveBeenCalledWith('team', 't1', 42, expect.anything(), updateScope)
    expect(scheduleApiMock.updateSchedule.mock.calls[0]?.[3]).toMatchObject({ title: 'Recurring meeting' })
    expect(scheduleApiMock.updateSchedule.mock.calls[0]?.[3]).not.toHaveProperty('eventType')
    expect(scheduleApiMock.updateSchedule.mock.calls[0]?.[3]).toHaveProperty('syncConfirmation', { expectedScheduleState, activities: [] })
    expect(wrapper.find('[data-testid="recurrence-update-scope-dialog"]').exists()).toBe(false)
  })

  it('does not send an update when the scope dialog is cancelled', async () => {
    const wrapper = await mountRecurringEdit()
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    await wrapper.get('[data-testid="recurrence-update-cancel"]').trigger('click')

    expect(scheduleApiMock.updateSchedule).not.toHaveBeenCalled()
    expect(previewApiMock).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="recurrence-update-scope-dialog"]').exists()).toBe(false)
  })

  it('does not retain the scope dialog when the form is reopened', async () => {
    const wrapper = await mountRecurringEdit()
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    expect(wrapper.find('[data-testid="recurrence-update-scope-dialog"]').exists()).toBe(true)

    await wrapper.setProps({ visible: false })
    await wrapper.setProps({ visible: true })
    await flushPromises()

    expect(wrapper.find('[data-testid="recurrence-update-scope-dialog"]').exists()).toBe(false)
  })

  it('sends the selected scope in the personal schedule update DTO', async () => {
    scheduleApiMock.getMyScheduleDetail.mockResolvedValue({
      data: {
        content: { title: 'Recurring personal event' },
        time: { startAt: '2026-10-15T10:00:00', endAt: '2026-10-15T11:00:00' },
        status: { recurrenceRule: { type: 'WEEKLY', interval: 1, endType: 'NEVER' } },
      },
    })
    scheduleApiMock.updatePersonalSchedule.mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: 'team', scopeId: '', scheduleId: 42, isPersonal: true },
      global: { stubs: globalStubs },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    await wrapper.get('[data-testid="recurrence-update-following"]').trigger('click')
    await flushPromises()

    expect(scheduleApiMock.updatePersonalSchedule).toHaveBeenCalledWith(42, expect.objectContaining({ updateScope: 'THIS_AND_FOLLOWING' }))
    expect(previewApiMock).not.toHaveBeenCalled()
  })

  it('updates a non-recurring event directly', async () => {
    scheduleApiMock.getSchedule.mockResolvedValue({ data: { content: { title: 'One-time meeting' }, time: { startAt: '2026-10-15T10:00:00', endAt: '2026-10-15T11:00:00' } } })
    scheduleApiMock.updateSchedule.mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: 'team', scopeId: 't1', scheduleId: 42 },
      global: { stubs: globalStubs },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="recurrence-update-scope-dialog"]').exists()).toBe(false)
    expect(scheduleApiMock.updateSchedule).toHaveBeenCalledTimes(1)
    expect(previewApiMock).toHaveBeenCalledWith('/api/v1/teams/t1/schedules/42/activity-sync-preview', {
      method: 'POST', body: { scheduleUpdate: expect.objectContaining({ title: 'One-time meeting' }), updateScope: undefined },
    })
    expect(scheduleApiMock.updateSchedule.mock.calls[0]?.[3]).toHaveProperty('syncConfirmation', { expectedScheduleState, activities: [] })
  })

  it.each(['team', 'organization'] as const)('%s の編集復元は跨日・端数・秒を保持しタイトル編集で時刻を変えない', async (scopeType) => {
    scheduleApiMock.getSchedule.mockResolvedValue({ data: {
      content: { title: '跨日予定' },
      time: { startAt: '2026-10-15T23:07:30', endAt: '2026-10-16T01:08:45', allDay: false },
    } })
    scheduleApiMock.updateSchedule.mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType, scopeId: 'scope-one', scheduleId: 42 },
      global: { stubs: globalStubs },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    const fields = wrapper.findComponent(BasicFieldsStub)
    expect(fields.props('form')).toMatchObject({ startTime: '23:07:30', endTime: '01:08:45' })
    expect(fields.props('timeOptions')).toEqual(expect.arrayContaining([
      { label: '23:07:30', value: '23:07:30' }, { label: '01:08:45', value: '01:08:45' },
    ]))
    await wrapper.get('[data-testid="title-input"]').setValue('本文以外は維持')
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    await flushPromises()
    expect(scheduleApiMock.updateSchedule.mock.calls[0]?.[3]).toMatchObject({
      startAt: expect.stringContaining('2026-10-15T23:07:30'),
      endAt: expect.stringContaining('2026-10-16T01:08:45'),
    })
  })

  it('編集復元後のユーザーによる開始時刻変更は終了を1時間後へ自動調整する', async () => {
    scheduleApiMock.getSchedule.mockResolvedValue({ data: {
      content: { title: '跨日予定' },
      time: { startAt: '2026-10-15T23:00:00', endAt: '2026-10-16T01:00:00', allDay: false },
    } })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: 'team', scopeId: 't1', scheduleId: 42 },
      global: { stubs: globalStubs },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    expect(wrapper.findComponent(BasicFieldsStub).props('form')).toMatchObject({ endTime: '01:00' })
    await wrapper.get('[data-testid="start-time-input"]').setValue('23:15')
    await flushPromises()
    expect(wrapper.findComponent(BasicFieldsStub).props('form')).toMatchObject({ startTime: '23:15', endTime: '00:15' })
    const form = wrapper.findComponent(BasicFieldsStub).props('form') as { endDate: Date }
    expect([form.endDate.getFullYear(), form.endDate.getMonth(), form.endDate.getDate()]).toEqual([2026, 9, 16])
  })

  it('編集GET待機中は入力・更新を許可せず復元完了後の入力を保存する', async () => {
    let resolveGet!: (value: { data: { content: { title: string }; time: Record<string, unknown> } }) => void
    scheduleApiMock.getSchedule.mockReturnValue(new Promise(resolve => { resolveGet = resolve }))
    scheduleApiMock.updateSchedule.mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: 'team', scopeId: 't1', scheduleId: 42 },
      global: { stubs: globalStubs },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    expect(wrapper.find('[data-testid="title-input"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="schedule-submit"]').attributes('disabled')).toBeDefined()
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    expect(previewApiMock).not.toHaveBeenCalled()
    expect(scheduleApiMock.updateSchedule).not.toHaveBeenCalled()
    resolveGet({ data: { content: { title: '読み込み済み' }, time: { startAt: '2026-10-15T10:00:00', endAt: '2026-10-15T11:00:00' } } })
    await flushPromises()
    await wrapper.get('[data-testid="title-input"]').setValue('復元後のユーザー入力')
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    await flushPromises()
    expect(scheduleApiMock.updateSchedule.mock.calls[0]?.[3]).toMatchObject({ title: '復元後のユーザー入力' })
  })

  it.each([
    ['team', '2026-10-16T00:00:00'], ['organization', '2026-10-16T00:00:00'], ['personal', '2026-10-16T00:00:00'],
    ['team', null], ['organization', null], ['personal', null],
  ] as const)('%s の終日予定はタイトルだけ編集して排他的終了 %s を保持する', async (scope, endAt) => {
    const response = { data: {
      content: { title: '終日予定' },
      time: { startAt: '2026-10-15T00:00:00', endAt, allDay: true },
    } }
    scheduleApiMock.getSchedule.mockResolvedValue(response)
    scheduleApiMock.getMyScheduleDetail.mockResolvedValue(response)
    scheduleApiMock.updateSchedule.mockResolvedValue({ data: {} })
    scheduleApiMock.updatePersonalSchedule.mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: scope === 'personal' ? 'team' : scope, scopeId: 'scope-one', scheduleId: 42, isPersonal: scope === 'personal' },
      global: { stubs: globalStubs },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    const form = wrapper.findComponent(BasicFieldsStub).props('form') as { endDate: Date | null }
    if (endAt) expect(form.endDate?.getDate()).toBe(15)
    else expect(form.endDate).toBeNull()
    await wrapper.get('[data-testid="title-input"]').setValue('終了日は維持')
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    await flushPromises()
    const body = scope === 'personal'
      ? scheduleApiMock.updatePersonalSchedule.mock.calls[0]?.[1]
      : scheduleApiMock.updateSchedule.mock.calls[0]?.[3]
    expect(body).toMatchObject({ startAt: expect.stringContaining('2026-10-15T00:00:00') })
    if (endAt) expect(body.endAt).toEqual(expect.stringContaining(endAt))
    else expect(body.endAt).toBeUndefined()
  })

  it('旧終日データの非midnight終了は活動の包含終了日を短縮しない', async () => {
    scheduleApiMock.getSchedule.mockResolvedValue({ data: {
      content: { title: '旧終日予定' },
      time: { startAt: '2026-10-15T00:00:00', endAt: '2026-10-16T01:00:00', allDay: true },
    } })
    scheduleApiMock.updateSchedule.mockResolvedValue({ data: {} })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: 'team', scopeId: 't1', scheduleId: 42 },
      global: { stubs: globalStubs },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    const form = wrapper.findComponent(BasicFieldsStub).props('form') as { endDate: Date }
    expect(form.endDate.getDate()).toBe(16)
    await wrapper.get('[data-testid="title-input"]').setValue('活動終了日は維持')
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    await flushPromises()
    expect(scheduleApiMock.updateSchedule.mock.calls[0]?.[3]).toMatchObject({ endAt: expect.stringContaining('2026-10-17T00:00:00') })
  })

  it('編集GET失敗時は未取得の予定を更新しない', async () => {
    scheduleApiMock.getSchedule.mockRejectedValue(new Error('取得失敗'))
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: 'team', scopeId: 't1', scheduleId: 42 },
      global: { stubs: globalStubs },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    expect(wrapper.find('[data-testid="title-input"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="schedule-submit"]').attributes('disabled')).toBeDefined()
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    expect(previewApiMock).not.toHaveBeenCalled()
    expect(scheduleApiMock.updateSchedule).not.toHaveBeenCalled()
  })

  it('treats a shared child occurrence as recurring when only parentScheduleId is present', async () => {
    scheduleApiMock.getSchedule.mockResolvedValue({
      data: { content: { title: 'Child occurrence' }, time: { startAt: '2026-10-15T10:00:00', endAt: '2026-10-15T11:00:00' }, recurrenceInfo: { recurrenceRule: null, parentScheduleId: 7 } },
    })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: 'team', scopeId: 't1', scheduleId: 42 },
      global: { stubs: globalStubs },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')

    expect(wrapper.find('[data-testid="recurrence-update-scope-dialog"]').exists()).toBe(true)
    expect(scheduleApiMock.updateSchedule).not.toHaveBeenCalled()
  })

  it('treats a personal child occurrence as recurring when only parentScheduleId is present', async () => {
    scheduleApiMock.getMyScheduleDetail.mockResolvedValue({
      data: {
        content: { title: 'Child personal occurrence' },
        time: { startAt: '2026-10-15T10:00:00', endAt: '2026-10-15T11:00:00' },
        status: { recurrenceRule: null, parentScheduleId: 7 },
      },
    })
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: 'team', scopeId: '', scheduleId: 42, isPersonal: true },
      global: { stubs: globalStubs },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')

    expect(wrapper.find('[data-testid="recurrence-update-scope-dialog"]').exists()).toBe(true)
    expect(scheduleApiMock.updatePersonalSchedule).not.toHaveBeenCalled()
  })
})


describe('ScheduleEventForm: 見出しと操作の翻訳（CMP-261017-1629）', () => {
  beforeAll(async () => {
    await Promise.all((['ja', 'en', 'zh', 'ko', 'es', 'de'] as const)
      .map(locale => useNuxtApp().$i18n.loadLocaleMessages(locale)))
  })
  beforeEach(() => { setActivePinia(createPinia()) })

  it.each([
    { isPersonal: false, scheduleId: undefined, key: 'createEvent' },
    { isPersonal: false, scheduleId: 42, key: 'editEvent' },
    { isPersonal: true, scheduleId: undefined, key: 'addPersonal' },
    { isPersonal: true, scheduleId: 42, key: 'editPersonal' },
  ].flatMap(mode => (['ja', 'en', 'zh', 'ko', 'es', 'de'] as const)
    .map(locale => ({ ...mode, locale }))))('$key/$localeが表示中切替する', async ({ key, locale: targetLocale, ...mode }) => {
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: 'team', scopeId: 'team-a', ...mode },
      global: { stubs: globalStubs },
    })
    for (const locale of [targetLocale === 'en' ? 'de' : 'en', targetLocale] as const) {
      await wrapper.vm.$i18n.setLocale(locale)
      await flushPromises()
      const label = wrapper.vm.$t(`schedule.form.${key}`)
      expect(label).not.toBe(`schedule.form.${key}`)
      const formDialog = wrapper.findAllComponents(DialogStub)
        .find(dialog => dialog.find('[data-testid="schedule-submit"]').exists())
      expect(formDialog?.props('header')).toBe(label)
      expect(wrapper.text()).toContain(wrapper.vm.$t('button.cancel'))
      expect(wrapper.text()).toContain(wrapper.vm.$t(mode.scheduleId ? 'button.update' : 'button.create'))
    }
  })
})

describe('ScheduleEventForm: 代理出席設定の保存（CMP-261017-1726）', () => {
  const ProxyCheckboxStub = defineComponent({
    name: 'Checkbox',
    props: { modelValue: Boolean, binary: Boolean, inputId: String },
    emits: ['update:modelValue'],
    setup(props, { emit }) {
      return () => h('input', {
        type: 'checkbox', id: props.inputId, checked: props.modelValue,
        onChange: (event: Event) => emit('update:modelValue', (event.target as HTMLInputElement).checked),
      })
    },
  })

  beforeEach(() => {
    setActivePinia(createPinia())
    scheduleApiMock.getSchedule.mockReset()
    scheduleApiMock.getMyScheduleDetail.mockReset()
    scheduleApiMock.updateSchedule.mockReset().mockResolvedValue({ data: {} })
    scheduleApiMock.updatePersonalSchedule.mockReset().mockResolvedValue({ data: {} })
    previewApiMock.mockReset().mockResolvedValue({ data: { expectedScheduleState, activities: [] } })
  })

  async function mountProxyEdit(scope: 'team' | 'organization' | 'personal') {
    const response = { data: {
      content: { title: '代理設定のある予定' },
      time: { startAt: '2026-10-15T10:00:00', endAt: '2026-10-15T11:00:00' },
      allowProxyAttendance: true,
      isProxyAutoAccept: true,
    } }
    scheduleApiMock.getSchedule.mockResolvedValue(response)
    scheduleApiMock.getMyScheduleDetail.mockResolvedValue(response)
    const wrapper = await mountSuspended(ScheduleEventForm, {
      props: { visible: false, scopeType: scope === 'personal' ? 'team' : scope, scopeId: 'scope-one', scheduleId: 42, isPersonal: scope === 'personal' },
      global: { stubs: { ...globalStubs, Checkbox: ProxyCheckboxStub } },
    })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    return wrapper
  }

  it.each(['team', 'organization'] as const)('%s の編集で復元した代理設定をタイトル変更後の更新にも保持する', async (scope) => {
    const wrapper = await mountProxyEdit(scope)
    expect((wrapper.get('#scheduleAllowProxy').element as HTMLInputElement).checked).toBe(true)
    expect((wrapper.get('#scheduleAutoAccept').element as HTMLInputElement).checked).toBe(true)

    await wrapper.get('[data-testid="title-input"]').setValue('代理設定を保持')
    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    await flushPromises()

    expect(scheduleApiMock.updateSchedule).toHaveBeenCalledWith(scope, 'scope-one', 42, expect.objectContaining({
      title: '代理設定を保持', allow_proxy_attendance: true, is_proxy_auto_accept: true,
    }), undefined)
  })

  it.each(['team', 'organization'] as const)('%s の代理許可をOFFにすると自動受諾もfalseで更新する', async (scope) => {
    const wrapper = await mountProxyEdit(scope)
    await wrapper.get('#scheduleAllowProxy').setValue(false)
    expect(wrapper.find('#scheduleAutoAccept').exists()).toBe(false)

    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    await flushPromises()

    expect(scheduleApiMock.updateSchedule.mock.calls[0]?.[3]).toMatchObject({
      allow_proxy_attendance: false, is_proxy_auto_accept: false,
    })
  })

  it('個人予定の編集には代理設定を表示・送信しない', async () => {
    const wrapper = await mountProxyEdit('personal')
    expect(wrapper.find('#scheduleAllowProxy').exists()).toBe(false)
    expect(wrapper.find('#scheduleAutoAccept').exists()).toBe(false)

    await wrapper.get('[data-testid="schedule-submit"]').trigger('click')
    await flushPromises()

    expect(scheduleApiMock.updatePersonalSchedule).toHaveBeenCalledTimes(1)
    const body = scheduleApiMock.updatePersonalSchedule.mock.calls[0]?.[1]
    expect(body).not.toHaveProperty('allow_proxy_attendance')
    expect(body).not.toHaveProperty('is_proxy_auto_accept')
  })
})
