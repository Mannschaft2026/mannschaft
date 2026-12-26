// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi, type Mock } from 'vitest'
import { computed, defineComponent, h, inject, provide, ref, type Ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import dayjs from 'dayjs'
import timezone from 'dayjs/plugin/timezone'
import utc from 'dayjs/plugin/utc'
import { createPinia, setActivePinia } from 'pinia'
import { createI18n } from 'vue-i18n'
import TeamEvents from '~/pages/teams/[slug]/events/index.vue'
import OrgEvents from '~/pages/organizations/[slug]/events/index.vue'
import TeamEvent from '~/pages/teams/[slug]/events/[eventId]/index.vue'
import OrgEvent from '~/pages/organizations/[slug]/events/[eventId].vue'
import AttendanceModeSelector from '~/components/event/AttendanceModeSelector.vue'
import DismissalStatusBadge from '~/components/event/dismissal/DismissalStatusBadge.vue'
import EventActionButtons from '~/components/event/EventActionButtons.vue'
import EventDetail from '~/components/event/EventDetail.vue'
import EventForm from '~/components/event/EventForm.vue'
import EventList from '~/components/event/EventList.vue'
import RollCallEntryRow from '~/components/event/rollCall/RollCallEntryRow.vue'
import RsvpWidget from '~/components/event/RsvpWidget.vue'

/**
 * CMP-260905-2214: イベントの画面と部品を、本番の辞書（6言語）で描画して検証する。
 * 直書きの件数は番人 vue-no-hardcoded-japanese.spec.ts が見る。ここではキーの解決・欄の並び・値の埋め込み・コードの訳・言語切替を見る。
 */
dayjs.extend(utc)
dayjs.extend(timezone)

const api = vi.hoisted(() => new Proxy({} as Record<string, Mock<(...args: unknown[]) => unknown>>, {
  get: (target, name: string) => (target[name] ??= vi.fn()),
}))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }))
const pick = vi.hoisted(() => (names: string[]) => Object.fromEntries(names.map(n => [n, (...a: unknown[]) => api[n]!(...a)])))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 's', eventId: '9' }, query: {}, path: '/' }))
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn(), getFieldErrors: () => ({}) }))
mockNuxtImport('useTeamAccessGate', () => () => ({ state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => void) => fn() }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdmin: computed(() => true), isAdminOrDeputy: computed(() => true), loadPermissions: async () => ({ ok: true }) }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (v: string) => v, formatDateTime: (v: string) => v, userTimezone: ref('Asia/Tokyo') }))
mockNuxtImport('useRouteAvailability', () => () => ({ isRouteAvailable: () => false }))
mockNuxtImport('useDismissal', () => () => ({ status: ref(null), loadStatus: vi.fn() }))
mockNuxtImport('useEventChatChannel', () => () => ({ getEventChannel: async () => null }))
mockNuxtImport('useEventApi', () => () => pick(['listEvents', 'getEvent', 'createEvent', 'updateEvent', 'deleteEvent', 'publishEvent', 'cancelEvent', 'closeRegistration', 'openRegistration',
  'listRegistrations', 'approveRegistration', 'rejectRegistration', 'listCheckins', 'getTimetable']))
mockNuxtImport('useEventRsvpApi', () => () => pick(['fetchRsvpList', 'fetchRsvpSummary', 'submitRsvp', 'updateRsvp']))

type Tree = { [key: string]: string | Tree }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = typeof locales[number]
// import した辞書はビルド時にコンパイル済みの形になるため、JSON の原文を読む。
const read = (locale: Locale, name: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/${name}.json`), 'utf8').replace(/^\uFEFF/, '')) as Tree
const messages = Object.fromEntries(locales.map(l => [l, { ...read(l, 'common'), ...read(l, 'event'), ...read(l, 'proxy') }])) as Record<Locale, Tree>

/** 辞書の原文を引き、{名前} を値で埋める。無いキーはテストを落とす。 */
function text(locale: Locale, path: string, values: Record<string, string | number> = {}): string {
  const found = path.split('.').reduce<string | Tree | undefined>((node, part) => (typeof node === 'object' ? node[part] : undefined), messages[locale])
  if (typeof found !== 'string') throw new Error(`辞書に無いキー: ${locale} ${path}`)
  return Object.entries(values).reduce((s, [name, value]) => s.replace(`{${name}}`, String(value)), found)
}

const passthrough = (name: string) => defineComponent({
  name, inheritAttrs: false, emits: ['update:modelValue'],
  setup: (_, { attrs, slots }) => () => h('div', {
    ...Object.fromEntries(['label', 'header', 'title', 'placeholder', 'message', 'icon', 'value'].filter(k => typeof attrs[k] === 'string').map(k => [`data-${k}`, attrs[k]])),
    'data-stub': name,
    'onClick': attrs.onClick,
  }, [slots.default?.(), slots.footer?.()]),
})
const NAMES = ['PageHeader', 'BackButton', 'Button', 'Tag', 'Avatar', 'Badge', 'Dialog', 'InputText', 'InputNumber', 'Textarea', 'Select', 'SelectButton', 'Checkbox', 'DatePicker', 'Tabs', 'TabList', 'Tab', 'TabPanels', 'TabPanel', 'PageLoading', 'LoadingBounce',
  'DashboardEmptyState', 'DashboardErrorState', 'ScopeDeniedEntry', 'NuxtLink', 'EventSurveyPicker', 'EventDelegationAdminPanel', 'AdvanceNoticeList', 'LateAbsenceNoticeBar', 'DismissalDialog']
/** 列見出しと、行ごとの本文スロットを描く表。 */
const DataTable = defineComponent({
  name: 'DataTable', inheritAttrs: false, props: { value: { type: Array, default: () => [] } },
  setup(props, { slots }) {
    provide('rows', computed(() => props.value))
    return () => h('div', [slots.default?.(), props.value.length === 0 ? slots.empty?.() : null])
  },
})
const Column = defineComponent({
  name: 'ColumnStub', inheritAttrs: false,
  setup(_, { attrs, slots }) {
    const rows = inject<Ref<Record<string, unknown>[]>>('rows')!
    return () => h('div', { 'data-column': attrs.header }, rows.value.map(data => h('div', { class: 'cell' }, slots.body ? slots.body({ data }) : String(data[attrs.field as string]))))
  },
})
const Card = defineComponent({ name: 'CardStub', setup: (_, { slots, attrs }) => () => h('div', { ...attrs, class: 'card' }, [slots.title?.(), slots.content?.()]) })

async function render(component: Parameters<typeof mount>[0], locale: Locale, props: Record<string, unknown> = {}) {
  const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, missingWarn: false, messages: messages as never })
  const wrapper = mount(component, { props, global: { plugins: [i18n], stubs: { ...Object.fromEntries(NAMES.map(n => [n, passthrough(n)])), DataTable, Column, Card } } })
  await flushPromises()
  assertClean(wrapper, locale)
  return { wrapper, i18n }
}
/** 未解決のキーが残らず、日本語以外では仮名が出ないこと。 */
function assertClean(wrapper: ReturnType<typeof mount>, locale: Locale) {
  const html = wrapper.html().replace(/<!--[\s\S]*?-->/g, '')
  expect(html).not.toMatch(/\b(?:event|button|proxy)\.[a-zA-Z_]+/)
  if (locale !== 'ja') expect(html).not.toMatch(/[ぁ-んァ-ヶ]/)
}
type Wrapper = Awaited<ReturnType<typeof render>>['wrapper']

const attr = (w: Wrapper, name: string) => w.findAll(`[data-${name}]`).map(e => e.attributes(`data-${name}`))
const squash = (s: string) => s.replace(/\s+/g, ' ').trim()
const labels = (w: Wrapper) => w.findAll('label').map(l => squash(l.text()))
const column = (w: Wrapper, header: string) => w.findAll('[data-column]').find(c => c.attributes('data-column') === header)!.findAll('.cell')
const tags = (w: Wrapper) => w.findAll('[data-stub="Tag"]').map(e => e.attributes('data-value'))
const options = (w: Wrapper, index = 0) => {
  const list = w.findAllComponents({ name: 'Select' })[index]!.vm.$attrs.options as { label: string, value: string }[]
  return list.map(o => [o.label, o.value])
}
const click = async (w: Wrapper, selector: string) => {
  await w.findAll(selector).at(-1)!.trigger('click')
  await flushPromises()
}
const last = (kind: 'success' | 'error') => notify[kind].mock.lastCall?.[0]

const SCOPE = { scopeType: 'team', scopeId: 's' }
const STATUSES = ['DRAFT', 'PUBLISHED', 'REGISTRATION_OPEN', 'REGISTRATION_CLOSED', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED', 'CLOSED']
const REGISTRATION = ['PENDING', 'APPROVED', 'REJECTED', 'CANCELLED', 'WAITLISTED']
const CHECKIN = ['STAFF_SCAN', 'SELF', 'ROLL_CALL', 'ROLL_CALL_BATCH', 'PROXY']
const detail = (over: Record<string, unknown> = {}, status = 'PUBLISHED') => ({
  data: { id: 9, content: { subtitle: null, slug: null, summary: 'S' }, meta: { status, visibility: 'PUBLIC' }, venue: { venueName: 'V', venueAddress: null },
    registration: { attendanceMode: 'RSVP', maxCapacity: null, registrationCount: 4, checkinCount: 3, isApprovalRequired: true, ...over } },
})

beforeEach(() => {
  vi.resetAllMocks()
  setActivePinia(createPinia())
  vi.stubGlobal('confirm', vi.fn(() => true))
  const rows = [...STATUSES, 'NEW_CODE'].map((status, i) => ({ id: i + 1, status, subtitle: null, slug: null, visibility: 'PUBLIC', registrationCount: 1, maxCapacity: 5, registrationStartsAt: 'R', createdAt: 'C' }))
  api.listEvents!.mockResolvedValue({ data: rows, meta: { total: rows.length } })
  api.getEvent!.mockResolvedValue(detail())
  api.listRegistrations!.mockResolvedValue({ data: [...REGISTRATION, 'NEW_CODE'].map((status, id) => ({ id, status, userId: 1, quantity: 1, note: 'n', createdAt: null })) })
  api.listCheckins!.mockResolvedValue({ data: [...CHECKIN, 'NEW_CODE'].map((checkinType, id) => ({ id, checkinType, checkedInAt: null, note: 'n' })) })
  api.getTimetable!.mockResolvedValue({ data: [] })
  api.fetchRsvpList!.mockResolvedValue({ data: [] })
  api.fetchRsvpSummary!.mockResolvedValue({ data: null })
})
afterEach(() => vi.unstubAllGlobals())

describe.each(locales)('イベント（%s）', (locale) => {
  const e = (key: string, values?: Record<string, string | number>) => text(locale, `event.${key}`, values)
  const p = (key: string, values?: Record<string, string | number>) => e(`page.${key}`, values)
  const b = (key: string) => text(locale, `button.${key}`)

  it.each([['チーム', TeamEvents], ['組織', OrgEvents]] as const)('%sの一覧', async (_, component) => {
    const { wrapper } = await render(component, locale)
    expect(attr(wrapper, 'title')).toEqual([p('title')])
    expect(attr(wrapper, 'label')[0]).toBe(p('create'))
  })

  it.each([['チーム', TeamEvent], ['組織', OrgEvent]] as const)('%sの詳細から一覧へ戻る', async (_, component) => {
    expect(attr((await render(component, locale)).wrapper, 'label')[0]).toBe(e('backToList'))
  })

  it('一覧の表', async () => {
    const { wrapper } = await render(EventList, locale, { ...SCOPE, canEdit: true, canDelete: true })
    expect(attr(wrapper, 'column')).toEqual([p('field.name'), p('column.status'), e('visibility.label'), ...['participants', 'registration_start', 'created', 'actions'].map(k => p(`column.${k}`))])
    expect(labels(wrapper)).toEqual([p('column.status')])
    expect(options(wrapper)).toEqual([[p('all'), ''], ...['DRAFT', 'PUBLISHED', 'CANCELLED', 'CLOSED'].map(s => [p(`status.${s}`), s])])
    expect(tags(wrapper)).toEqual([...STATUSES.map(s => p(`status.${s}`)), 'NEW_CODE'])
    expect(column(wrapper, p('field.name'))[0]!.text()).toBe(p('unnamed', { id: 1 }))
    await click(wrapper, '[data-icon="pi pi-trash"]')
    expect(globalThis.confirm).toHaveBeenLastCalledWith(p('delete_confirm'))
    expect(last('success')).toBe(p('deleted'))
    api.deleteEvent!.mockRejectedValue(new Error('x'))
    await click(wrapper, '[data-icon="pi pi-trash"]')
    expect(last('error')).toBe(p('delete_failed'))
    api.listEvents!.mockResolvedValue({ data: [], meta: { total: 0 } })
    expect(attr((await render(EventList, locale, { ...SCOPE, canEdit: false, canDelete: false })).wrapper, 'message')).toEqual([e('noEvents')])
  })

  it('作成と編集のダイアログ', async () => {
    const f = (key: string) => p(`field.${key}`)
    const { wrapper } = await render(EventForm, locale, { ...SCOPE, visible: true })
    expect(attr(wrapper, 'header')).toEqual([e('create')])
    expect(labels(wrapper)).toEqual([`${f('name')} *`, ...['slug', 'summary', 'venue_name', 'venue_address', 'registration_starts_at', 'registration_ends_at', 'capacity', 'requires_approval'].map(f),
      e('visibility.label'), e('attendanceMode.label'), text(locale, 'proxy.delegation.allow_proxy')])
    expect(attr(wrapper, 'placeholder')).toEqual(['name', 'slug', 'summary', 'venue_name', 'address'].map(k => f(`${k}_placeholder`)).concat(f('no_limit')))
    expect(attr(wrapper, 'label').slice(-2)).toEqual([b('cancel'), b('create')])
    await click(wrapper, '[data-icon="pi pi-check"]')
    expect(wrapper.find('small').text()).toBe(f('name_required'))
    const save = async () => {
      wrapper.findComponent({ name: 'InputText' }).vm.$emit('update:modelValue', 'X')
      await flushPromises()
      await click(wrapper, '[data-icon="pi pi-check"]')
    }
    await save()
    expect(last('success')).toBe(p('created'))
    await wrapper.setProps({ eventId: 9 } as never)
    await flushPromises()
    expect(attr(wrapper, 'header')).toEqual([p('edit_title')])
    expect(attr(wrapper, 'label').at(-1)).toBe(b('update'))
    await save()
    expect(last('success')).toBe(p('updated'))
    api.getEvent!.mockRejectedValue(new Error('x'))
    await wrapper.setProps({ eventId: 10 } as never)
    await flushPromises()
    expect(last('error')).toBe(p('load_failed'))
  })

  it('詳細', async () => {
    const { wrapper } = await render(EventDetail, locale, { ...SCOPE, eventId: 9, canEdit: true })
    expect(wrapper.find('h1').text()).toBe(p('unnamed', { id: 9 }))
    // 項目名と値の組で見て、隣の欄との取り違えを検出する
    expect(wrapper.findAll('.grid.gap-4 > div').map(d => d.findAll('p').map(x => x.text()))).toEqual([
      [p('field.venue'), 'V'], [p('field.capacity'), p('people', { count: 4 })], [p('column.checkin_count'), p('people', { count: 3 })],
      [p('column.registration_start'), '—'], [p('column.registration_end'), '—'], [p('field.requires_approval'), p('yes')],
    ])
    expect(wrapper.find('.whitespace-pre-wrap').element.previousElementSibling?.textContent).toBe(p('field.summary'))
    expect(wrapper.findAll('[data-stub="Tab"]').slice(0, 4).map(x => x.text())).toEqual([e('rsvpList'), e('participants'), p('tab.checkins'), p('tab.timetable')])
    expect(attr(wrapper, 'column')).toEqual([
      ...['person_name', 'answer', 'comment', 'answered_at'].map(k => p(`column.${k}`)),
      'ID', ...['user_id', 'status', 'quantity', 'note', 'registered', 'actions'].map(k => p(`column.${k}`)),
      'ID', ...['type', 'checked_in_at', 'note'].map(k => p(`column.${k}`)),
      ...['item_title', 'speaker', 'start', 'end', 'location'].map(k => p(`column.${k}`)),
    ])
    expect(attr(wrapper, 'message')).toEqual([p('empty.answers'), p('empty.timetable')])
    expect(tags(wrapper)).toEqual([p('status.PUBLISHED'), ...REGISTRATION.map(s => p(`registration_status.${s}`)), 'NEW_CODE'])
    expect(column(wrapper, p('column.type')).map(c => c.text())).toEqual([...CHECKIN.map(s => p(`checkin_type.${s}`)), 'NEW_CODE'])
    api.getEvent!.mockResolvedValue(detail({ attendanceMode: 'NONE', isApprovalRequired: false }))
    for (const m of ['listRegistrations', 'listCheckins']) api[m]!.mockResolvedValue({ data: [] })
    const empty = (await render(EventDetail, locale, { ...SCOPE, eventId: 9, canEdit: false })).wrapper
    expect(empty.findAll('.grid.gap-4 > div').at(-1)!.findAll('p')[1]!.text()).toBe(p('no'))
    expect(attr(empty, 'message')).toEqual(['participants', 'checkins', 'timetable'].map(k => p(`empty.${k}`)))
  })

  it('詳細の操作と通知', async () => {
    const n = (key: string) => p(`notice.${key}`)
    const act = async (w: Wrapper, icon: string, method: string, ok: string, ng: string) => {
      api[method]!.mockResolvedValueOnce(undefined).mockRejectedValueOnce(new Error('x'))
      await click(w, icon)
      expect(last('success')).toBe(n(ok))
      await click(w, icon)
      expect(last('error')).toBe(n(ng))
    }
    const open = async (status: string) => {
      api.getEvent!.mockResolvedValue(detail({ attendanceMode: 'NONE' }, status))
      return (await render(EventDetail, locale, { ...SCOPE, eventId: 9, canEdit: true })).wrapper
    }
    const draft = await open('DRAFT')
    await act(draft, '[data-icon="pi pi-send"]', 'publishEvent', 'published', 'publish_failed')
    expect(globalThis.confirm).toHaveBeenLastCalledWith(n('publish_confirm'))
    await act(draft, '[data-column] [data-icon="pi pi-check"]', 'approveRegistration', 'approved', 'approve_failed')
    await act(draft, '[data-column] [data-icon="pi pi-times"]', 'rejectRegistration', 'rejected', 'reject_failed')
    await act(await open('PUBLISHED'), '[data-icon="pi pi-lock"]', 'closeRegistration', 'registration_closed', 'close_failed')
    await act(await open('CLOSED'), '[data-icon="pi pi-lock-open"]', 'openRegistration', 'registration_reopened', 'reopen_failed')
    api.listRegistrations!.mockResolvedValue({ data: [] })
    await act(await open('PUBLISHED'), '[data-icon="pi pi-times"]', 'cancelEvent', 'cancelled', 'cancel_failed')
    expect(globalThis.confirm).toHaveBeenLastCalledWith(n('cancel_confirm'))
    api.getEvent!.mockRejectedValue(new Error('x'))
    await render(EventDetail, locale, { ...SCOPE, eventId: 9, canEdit: true })
    expect(last('error')).toBe(p('load_failed'))
  })

  it('操作ボタン', async () => {
    const buttons = async (status: string) => attr((await render(EventActionButtons, locale, { status })).wrapper, 'label')
    const cancel = p('action.cancel')
    expect(await buttons('DRAFT')).toEqual([b('edit'), p('action.publish'), cancel])
    expect(await buttons('PUBLISHED')).toEqual([b('edit'), p('action.close'), cancel])
    expect(await buttons('CLOSED')).toEqual([b('edit'), p('action.reopen'), cancel])
    expect(await buttons('CANCELLED')).toEqual([b('edit')])
  })

  it('出欠・参加方式・点呼・解散の部品', async () => {
    const rsvp = (await render(RsvpWidget, locale, { ...SCOPE, eventId: 9, summary: null, myResponse: 'MAYBE' })).wrapper
    expect(attr(rsvp, 'label')).toEqual([...['attending', 'notAttending', 'maybe', 'update'].map(k => e(`rsvp.${k}`))])
    api.updateRsvp!.mockRejectedValue(new Error('x'))
    await click(rsvp, '[data-icon="pi pi-send"]')
    expect(last('error')).toBe(p('notice.answer_failed'))
    const mode = (await render(AttendanceModeSelector, locale, { modelValue: 'NONE' })).wrapper
    expect(mode.findAll('button').map(x => x.findAll('p').map(y => y.text()))).toEqual(['none', 'rsvp', 'registration'].map(k => [e(`attendanceMode.${k}`), e(`attendanceMode.${k}Desc`)]))
    const row = (await render(RollCallEntryRow, locale, { candidate: { userId: 1, displayName: 'N', fullName: 'N', name: 'N', avatarUrl: null, watcherCount: 1 }, modelValue: { userId: 1, status: 'ABSENT' } })).wrapper
    expect(options(row)).toEqual(['SICK', 'PERSONAL_REASON', 'NOT_ARRIVED', 'OTHER'].map(v => [e(`rollCall.absenceReasonOptions.${v}`), v]))
    const badge = (await render(DismissalStatusBadge, locale, { status: { dismissed: true, dismissalNotificationSentAt: '2026-01-01T00:00:00Z', reminderCount: 2, lastReminderAt: null } })).wrapper
    // PrimeVue の tooltip は文言を要素のプロパティに持つ
    expect((badge.find('[data-testid="dismissal-status-badge"]').element as HTMLElement & { $_ptooltipValue?: string }).$_ptooltipValue).toBe(p('notice.reminded', { count: 2 }))
  })
})

it('表示中に言語を変えると、選択肢と状態も切り替わる', async () => {
  const list = await render(EventList, 'ja', { ...SCOPE, canEdit: true, canDelete: true })
  const mode = await render(AttendanceModeSelector, 'ja', { modelValue: 'NONE' })
  const rsvp = await render(RsvpWidget, 'ja', { ...SCOPE, eventId: 9, summary: null, myResponse: null })
  const row = await render(RollCallEntryRow, 'ja', { candidate: { userId: 1, fullName: 'N', avatarUrl: null, watcherCount: 1 }, modelValue: { userId: 1, status: 'ABSENT' } })
  const badge = await render(DismissalStatusBadge, 'ja', { status: { dismissed: true, dismissalNotificationSentAt: '2026-01-01T00:00:00Z', reminderCount: 2, lastReminderAt: null } })
  const all = [list, mode, rsvp, row, badge]
  for (const r of all) (r.i18n.global.locale as unknown as Ref<string>).value = 'de'
  await flushPromises()
  expect(options(list.wrapper)[0]![0]).toBe(text('de', 'event.page.all'))
  expect(tags(list.wrapper)[0]).toBe(text('de', 'event.page.status.DRAFT'))
  expect(attr(rsvp.wrapper, 'label')[0]).toBe(text('de', 'event.rsvp.attending'))
  expect(options(row.wrapper)[0]![0]).toBe(text('de', 'event.rollCall.absenceReasonOptions.SICK'))
  expect((badge.wrapper.find('[data-testid="dismissal-status-badge"]').element as HTMLElement & { $_ptooltipValue?: string }).$_ptooltipValue).toBe(text('de', 'event.page.notice.reminded', { count: 2 }))
  for (const r of all) assertClean(r.wrapper, 'de')
})

// 「イベントの取りやめ」と「画面を閉じるキャンセル」は取り違えると業務に響くので、6言語の値を直接固定する。
it.each([
  ['ja', 'キャンセル', 'キャンセル'], ['en', 'Cancel event', 'Cancel'], ['zh', '取消活动', '取消'],
  ['ko', '이벤트 취소', '취소'], ['es', 'Cancelar evento', 'Cancelar'], ['de', 'Veranstaltung absagen', 'Abbrechen'],
] as const)('取りやめと閉じるの訳（%s）', (locale, event, close) => {
  expect([text(locale, 'event.page.action.cancel'), text(locale, 'button.cancel')]).toEqual([event, close])
})

// 画面の直書きを、もとからあるキーへ置き換えた分。値が変わると画面の日本語が変わるので、ここで固定する。
it('既存のキーへ置き換えた日本語の文言', () => {
  expect(Object.fromEntries(['event.create', 'event.backToList', 'event.noEvents', 'event.visibility.label', 'event.attendanceMode.noneDesc', 'event.attendanceMode.rsvpDesc', 'event.attendanceMode.registrationDesc',
    'event.rollCall.absenceReasonOptions.SICK', 'event.rollCall.absenceReasonOptions.PERSONAL_REASON', 'event.rollCall.absenceReasonOptions.NOT_ARRIVED', 'event.rollCall.absenceReasonOptions.OTHER',
    'button.edit', 'button.update', 'button.create'].map(k => [k, text('ja', k)]))).toEqual({
    'event.create': 'イベントを作成', 'event.backToList': 'イベント一覧に戻る', 'event.noEvents': 'イベントはありません', 'event.visibility.label': '公開範囲',
    'event.attendanceMode.noneDesc': '参加登録なしで誰でも参加できます', 'event.attendanceMode.rsvpDesc': '参加予定・不参加などの出欠確認を行います', 'event.attendanceMode.registrationDesc': '参加には事前登録が必要です',
    'event.rollCall.absenceReasonOptions.SICK': '体調不良', 'event.rollCall.absenceReasonOptions.PERSONAL_REASON': '個人都合', 'event.rollCall.absenceReasonOptions.NOT_ARRIVED': '未到着・連絡なし', 'event.rollCall.absenceReasonOptions.OTHER': 'その他',
    'button.edit': '編集', 'button.update': '更新', 'button.create': '作成',
  })
})

// 置き換えで日本語の文言が変わっていないことを、画面にあった文言そのもので固定する。
it('日本語の文言は置き換え前と同じ', () => {
  const flat = (node: Tree, prefix = ''): [string, string][] => Object.entries(node).flatMap(([k, v]) => (typeof v === 'string' ? [[prefix + k, v] as [string, string]] : flat(v, `${prefix}${k}.`)))
  expect(Object.fromEntries(flat((read('ja', 'event').event as Tree).page as Tree))).toEqual({
    'title': 'イベント', 'create': 'イベント作成', 'edit_title': 'イベントを編集', 'unnamed': 'イベント #{id}', 'load_failed': 'イベント情報の取得に失敗しました', 'delete_confirm': 'このイベントを削除しますか？',
    'deleted': 'イベントを削除しました', 'delete_failed': '削除に失敗しました', 'updated': 'イベントを更新しました', 'created': 'イベントを作成しました', 'people': '{count}名', 'yes': 'はい', 'no': 'いいえ',
    'all': '全て', 'field.name': 'イベント名', 'field.name_placeholder': 'イベントのタイトル', 'field.name_required': 'イベント名は必須です', 'field.slug': 'スラッグ',
    'field.slug_placeholder': 'URL用の識別子（任意）', 'field.summary': '概要', 'field.summary_placeholder': 'イベントの概要説明', 'field.venue': '会場', 'field.venue_name': '会場名',
    'field.venue_name_placeholder': '開催場所', 'field.venue_address': '会場住所', 'field.address_placeholder': '住所', 'field.registration_starts_at': '受付開始日時',
    'field.registration_ends_at': '受付終了日時', 'field.capacity': '定員', 'field.no_limit': '制限なし', 'field.requires_approval': '承認制', 'column.status': 'ステータス',
    'column.participants': '参加者', 'column.registration_start': '受付開始', 'column.registration_end': '受付終了', 'column.created': '作成日', 'column.actions': '操作',
    'column.type': '種別', 'column.checked_in_at': 'チェックイン日時', 'column.note': 'メモ', 'column.user_id': 'ユーザーID', 'column.quantity': '数量', 'column.registered': '登録日',
    'column.item_title': 'タイトル', 'column.speaker': '登壇者', 'column.start': '開始', 'column.end': '終了', 'column.location': '場所', 'column.person_name': '氏名',
    'column.answer': '回答', 'column.comment': 'コメント', 'column.answered_at': '回答日時', 'column.checkin_count': 'チェックイン数', 'tab.checkins': 'チェックイン', 'tab.timetable': 'タイムテーブル',
    'empty.checkins': 'チェックインはありません', 'empty.participants': '参加者はいません', 'empty.timetable': 'タイムテーブルはありません', 'empty.answers': 'まだ回答がありません', 'action.publish': '公開',
    'action.close': '受付終了', 'action.reopen': '受付再開', 'action.cancel': 'キャンセル', 'notice.publish_confirm': 'このイベントを公開しますか？', 'notice.published': 'イベントを公開しました',
    'notice.publish_failed': '公開に失敗しました', 'notice.cancel_confirm': 'このイベントをキャンセルしますか？', 'notice.cancelled': 'イベントをキャンセルしました', 'notice.cancel_failed': 'キャンセルに失敗しました',
    'notice.registration_closed': '受付を終了しました', 'notice.close_failed': '受付終了に失敗しました', 'notice.registration_reopened': '受付を再開しました', 'notice.reopen_failed': '受付再開に失敗しました',
    'notice.approved': '参加を承認しました', 'notice.approve_failed': '承認に失敗しました', 'notice.rejected': '参加を拒否しました', 'notice.reject_failed': '拒否に失敗しました',
    'notice.answer_failed': '回答の送信に失敗しました', 'notice.reminded': '主催者に{count}回リマインド済み', 'status.DRAFT': '下書き', 'status.PUBLISHED': '公開中', 'status.REGISTRATION_OPEN': '受付中',
    'status.REGISTRATION_CLOSED': '受付終了', 'status.IN_PROGRESS': '開催中', 'status.COMPLETED': '終了', 'status.CANCELLED': 'キャンセル', 'status.CLOSED': '終了',
    'registration_status.PENDING': '保留中', 'registration_status.APPROVED': '承認済', 'registration_status.REJECTED': '拒否', 'registration_status.CANCELLED': 'キャンセル',
    'registration_status.WAITLISTED': 'キャンセル待ち', 'checkin_type.STAFF_SCAN': 'スタッフ読み取り', 'checkin_type.SELF': 'セルフ', 'checkin_type.ROLL_CALL': '点呼',
    'checkin_type.ROLL_CALL_BATCH': '一括点呼', 'checkin_type.PROXY': '代理',
  })
})
