<script setup lang="ts">
import { parseWallClockInTz } from '~/utils/wallClock'
import { parseDatePickerDate, toLocalDateString } from '~/utils/localDate'
import dayjs from 'dayjs'
import type { RecurrenceEndType, RecurrenceType, ReminderFormEntry, ScheduleEventFormState, TimeHistoryEntry } from './event-form/types'
import type { ScheduleTargetMode } from '~/types/schedule'
import { PERSONAL_SCOPE_KEY, scheduleScopeKey } from '~/utils/scheduleScopeKey'

interface ScopeOption {
  label: string
  value: string
  isPersonal: boolean
  scopeType: 'team' | 'organization'
  scopeId: string
}

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  scheduleId?: number
  initialDate?: string
  /**
   * 作成時の開始日時（F03.19 §6.6.5）。ISO 8601・ユーザー TZ のオフセット付き
   * （例 `2026-08-06T09:00:00+09:00`）。指定時は `initialDate` より優先する。
   */
  initialStartAt?: string
  /** 作成時の終了日時（同上）。`initialStartAt` が無い場合は無視する。 */
  initialEndAt?: string
  visible: boolean
  isPersonal?: boolean
  scopeOptions?: ScopeOption[]
}>()

/** 実際に保存されたスコープ（フォーム内でスコープ変更が可能なため、呼び出し側の props とは食い違いうる）。 */
interface SavedScope {
  isPersonal: boolean
  scopeType: 'team' | 'organization'
  scopeId: string
}

const emit = defineEmits<{
  'update:visible': [value: boolean]
  saved: [scope: SavedScope]
}>()

// スコープ選択（フォーム内で変更可能）
/**
 * props のスコープに対応する選択鍵。**必ず {@link scheduleScopeKey} で作る**
 * （素の文字列連結で作っていた頃は選択肢側の `TEAM:<slug>` と形式が食い違い、
 * 初期表示でどのボタンにも選択状態が付かなかった。F03.19 実機E2E 欠陥2）。
 */
function currentScopeKey(): string {
  return (props.isPersonal ?? false)
    ? PERSONAL_SCOPE_KEY
    : scheduleScopeKey(props.scopeType, props.scopeId)
}

const selectedScopeKey = ref<string>(currentScopeKey())

// ダイアログが開くたびにスコープキーを prop に合わせてリセット
watch(
  () => props.visible,
  (v) => {
    if (v) {
      openGeneration++
      submitted.value = false
      selectedScopeKey.value = currentScopeKey()
      recurrenceUpdateScopeDialogVisible.value = false
    }
  },
)

// 実効スコープ（フォーム内選択 or props フォールバック）
const effectiveScope = computed(() => {
  if (props.scopeOptions && props.scopeOptions.length > 1) {
    const found = props.scopeOptions.find(o => o.value === selectedScopeKey.value)
    if (found) return found
  }
  return {
    isPersonal: props.isPersonal ?? false,
    scopeType: props.scopeType,
    scopeId: props.scopeId,
  }
})

const scheduleApi = useScheduleApi()
const notification = useNotification()
const { handleApiError, getFieldErrors } = useErrorHandler()
const { userTimezone, buildOffsetDateTimeStr } = useDatetime()
const { t } = useI18n()
const { googleSyncEnabled, fetchPersonalSyncStatus } = useGoogleCalendarApi()

const activitySync = useActivityScheduleSync()
const submitting = ref(false)
/** 保存に成功したら、次に開き直すまで送信しない（閉じアニメーション中の再送を防ぐ）。 */
const submitted = ref(false)
/** 開くたびに増える世代。前回開いたときの送信の応答が、今のダイアログを操作しないようにする。 */
let openGeneration = 0
const submitBlocked = computed(() => submitting.value || submitted.value)
const fieldErrors = ref<Record<string, string>>({})
// 対応する入力欄の下に表示するフィールド。これ以外の fieldErrors は一覧で必ず表示する。
const INLINE_ERROR_FIELDS = ['title', 'startAt', 'endAt']
// 一覧に表示名で出せる BE のフィールド（予定の作成・更新 DTO）。ここに無いものはキーのまま出す。
const LABELED_ERROR_FIELDS = new Set([
  'description', 'location', 'allDay', 'eventType', 'visibility', 'minViewRole', 'minResponseRole',
  'targetMode', 'targetUserIds', 'attendanceRequired', 'attendanceDeadline', 'commentOption',
  'eventCategoryId', 'academicYear', 'updateScope', 'recurrenceRule', 'surveys', 'reminders',
  'absoluteReminders', 'scheduledSurveys', 'scheduledAttendance', 'color', 'syncConfirmation',
  'allowProxyAttendance', 'isProxyAutoAccept', 'includeSupporters', 'teamBreakdownEnabled',
])
/** `recurrenceRule.interval` や `reminders[0].remindAt` のような入れ子は、先頭の項目名で表示する。 */
function errorFieldLabel(field: string): string {
  // 件数上限の検証（BE の @AssertTrue）はリマインダーの項目として出す。
  const root = field === 'reminderCountWithinLimit' ? 'reminders' : field.split(/[.[]/)[0]!
  return LABELED_ERROR_FIELDS.has(root) ? t(`schedule.fieldName.${root}`) : field
}
const otherFieldErrors = computed(() =>
  Object.entries(fieldErrors.value)
    .filter(([field]) => !INLINE_ERROR_FIELDS.includes(field))
    .map(([field, message]) => ({ field, label: errorFieldLabel(field), message })),
)
type DateInputSection = { hasInvalidDateInput(): boolean }
const basicFields = useTemplateRef<DateInputSection>('basicFields')
const recurrenceInput = useTemplateRef<DateInputSection>('recurrenceInput')
const reminderInput = useTemplateRef<DateInputSection>('reminderInput')
const scheduledAttachmentInput = useTemplateRef<DateInputSection>('scheduledAttachmentInput')
const isEdit = computed(() => !!props.scheduleId)
const editLoading = ref(false)
const editLoaded = ref(false)
let editLoadGeneration = 0
onBeforeUnmount(() => { editLoadGeneration++ })
const targetMode = ref<ScheduleTargetMode>('ALL_MEMBERS')
const targetUserIds = ref<number[]>([])
const targetValidationError = ref<string | null>(null)
const loadedRecurringEvent = ref(false)
const recurrenceUpdateScopeDialogVisible = ref(false)

// 15分刻みの時刻オプション生成（00:00〜23:45）
const quarterHourOptions = Array.from({ length: 96 }, (_, i) => {
  const h = Math.floor(i / 4)
  const m = (i % 4) * 15
  const v = `${String(h).padStart(2, '0')}:${String(m).padStart(2, '0')}`
  return { label: v, value: v }
})
// 保存済みの端数・秒付き時刻も選択状態で表示し、送信値に保持する。
const timeOptions = computed(() => {
  const options = [...quarterHourOptions]
  for (const value of [form.value.startTime, form.value.endTime]) {
    if (value && !options.some(option => option.value === value)) {
      options.push({ label: value, value })
    }
  }
  return options.sort((a, b) => a.value.localeCompare(b.value))
})

// 入力履歴（localStorage）
const HISTORY_KEY = 'schedule-time-history'

function loadTimeHistory(): TimeHistoryEntry[] {
  if (typeof localStorage === 'undefined') return []
  try {
    return JSON.parse(localStorage.getItem(HISTORY_KEY) ?? '[]') as TimeHistoryEntry[]
  } catch {
    // eslint-disable-next-line no-restricted-syntax -- localStorage の破損履歴に対する防御パース。空配列復帰が正しい（機能劣化なし）
    return []
  }
}

function saveTimeHistory(startTime: string, endTime: string) {
  if (typeof localStorage === 'undefined') return
  const history = loadTimeHistory().filter(
    h => !(h.startTime === startTime && h.endTime === endTime)
  )
  history.unshift({ startTime, endTime })
  localStorage.setItem(HISTORY_KEY, JSON.stringify(history.slice(0, 5)))
  timeHistory.value = loadTimeHistory()
}

const timeHistory = ref<TimeHistoryEntry[]>(loadTimeHistory())

const form = ref<ScheduleEventFormState>({
  title: '',
  description: '',
  location: '',
  startDate: null,
  startTime: '',
  endDate: null,
  endTime: '',
  allDay: false,
  color: '#22c55e',
  attendanceRequired: false,
  recurrence: false,
  recurrenceType: 'WEEKLY',
  recurrenceInterval: 1,
  recurrenceDaysOfWeek: [],
  recurrenceEndType: 'NEVER',
  recurrenceEndDate: null,
  recurrenceCount: 10,
  allowProxyAttendance: false,
  isProxyAutoAccept: false,
  teamBreakdownEnabled: false,
  reminders: [],
  scheduledSurvey: {
    enabled: false,
    scheduledAt: null,
    title: '',
    isAnonymous: false,
    resultsVisibility: 'PUBLIC',
    questions: [],
  },
  scheduledAttendance: {
    enabled: false,
    scheduledAt: null,
    attendanceDeadline: null,
    commentOption: 'OPTIONAL',
    minResponseRole: '',
  },
})

let formRevision = 0
watch(
  [form, effectiveScope, targetMode, targetUserIds, () => props.scheduleId, () => props.visible],
  () => { formRevision++ },
  { deep: true, flush: 'sync' },
)

/**
 * 初期日時の一括適用（{@link applyInitialDateTime}）の間だけ、下の「開始時刻→終了時刻を1時間後」
 * 自動補正を抑止するフラグ。明示的に渡された終了時刻（`initialEndAt`）を自動補正が
 * 上書きしてしまうのを防ぐ。適用直後の nextTick で必ず false に戻す。
 */
let suppressEndTimeAutoAdjust = false

// 開始時刻が変わったら終了時刻を1時間後に自動設定
watch(
  () => form.value.startTime,
  (newTime) => {
    if (suppressEndTimeAutoAdjust) return
    if (!newTime || form.value.allDay) return
    const parts = newTime.split(':').map(Number)
    const h = parts[0] ?? 0
    const m = parts[1] ?? 0
    const endH = h + 1
    if (endH >= 24) {
      form.value.endTime = `${String(endH - 24).padStart(2, '0')}:${String(m).padStart(2, '0')}`
      if (form.value.startDate) {
        const d = new Date(form.value.startDate)
        d.setDate(d.getDate() + 1)
        form.value.endDate = d
      }
    } else {
      form.value.endTime = `${String(endH).padStart(2, '0')}:${String(m).padStart(2, '0')}`
      if (form.value.startDate && !form.value.endDate) {
        form.value.endDate = new Date(form.value.startDate)
      }
    }
  },
)

// 開始日が変わったら終了日を開始日に合わせる（未設定 or 開始日より前の場合）
watch(
  () => form.value.startDate,
  (newDate) => {
    if (suppressEndTimeAutoAdjust) return
    if (!newDate) return
    if (!form.value.endDate || form.value.endDate < newDate) {
      form.value.endDate = new Date(newDate)
    }
  },
)

// 日付・時刻を入れ直したら、その欄のエラーは消す（次の送信まで残さない）。
function clearFieldError(field: 'startAt' | 'endAt') {
  if (!(field in fieldErrors.value)) return
  fieldErrors.value = Object.fromEntries(Object.entries(fieldErrors.value).filter(([key]) => key !== field))
}
watch(() => [form.value.startDate, form.value.startTime, form.value.allDay], () => clearFieldError('startAt'))
watch(() => [form.value.endDate, form.value.endTime, form.value.allDay], () => clearFieldError('endAt'))

function savedTimeString(date: Date): string {
  return date.toTimeString().slice(0, date.getSeconds() ? 8 : 5)
}

/** 個人・共有とも、API日時をユーザーTZの壁時計へ戻してからピッカーへ渡す。 */
function applySavedDateTime(time: Record<string, unknown>) {
  const start = time.startAt ? toUserZonedParts(time.startAt as string) : null
  if (start) {
    form.value.startDate = start.date
    form.value.startTime = start.time
  }
  const end = time.endAt ? toUserZonedParts(time.endAt as string) : null
  form.value.endDate = end ? savedEndDate(end.date, form.value.allDay) : null
  if (end) form.value.endTime = end.time
}

// APIの終日終了は排他的、日付ピッカーの終了日は当日を含む。
function savedEndDate(date: Date, allDay: boolean): Date {
  const end = new Date(date)
  if (allDay && end.getHours() === 0 && end.getMinutes() === 0 && end.getSeconds() === 0 && end.getMilliseconds() === 0) {
    end.setDate(end.getDate() - 1)
  }
  return end
}

function buildScheduleDateTime(date: Date | null, time: string): string | null {
  if (!date || time.split(':').length !== 3) return buildOffsetDateTimeStr(date, time)
  const [hours = 0, minutes = 0, seconds = 0] = time.split(':').map(Number)
  const wallClock = new Date(date)
  wallClock.setHours(hours, minutes, seconds, 0)
  return buildOffsetDateTimeStr(wallClock)
}

const ISO_OFFSET_SUFFIX = /(?:Z|[+-]\d{2}:?\d{2})$/i

/**
 * ISO 8601 文字列を「ユーザー設定 TZ における壁時計」として解釈し、
 * ピッカーが扱う Date（壁時計値をそのまま持つ Date）を組み立てる（F03.19 §6.6.5・R16）。
 *
 * `new Date(iso)` は実行端末のローカル TZ で解釈されるため、端末 TZ とユーザー設定 TZ が
 * 異なると時刻がずれる（端末 UTC・ユーザー Asia/Tokyo で 9:00 が 18:00 になる）。
 * 端末 TZ（`Intl.DateTimeFormat().resolvedOptions().timeZone`）は参照しない。
 */
function toUserZonedParts(iso: string): { date: Date; time: string; zoned: dayjs.Dayjs } | null {
  const parsed = dayjs(iso)
  if (!parsed.isValid()) return null
  // オフセット無しの旧API値はユーザーTZの壁時計。端末TZで解釈してから変換しない。
  const hasOffset = ISO_OFFSET_SUFFIX.test(iso)
  const z = hasOffset ? parsed.tz(userTimezone.value) : parseWallClockInTz(iso, userTimezone.value)
  const date = new Date(z.year(), z.month(), z.date(), z.hour(), z.minute(), z.second(), z.millisecond())
  return {
    date,
    time: savedTimeString(date),
    zoned: z,
  }
}

// 既存の日時を編集しない場合は、DSTの重複時刻でもAPIが返した瞬間を保持する。
const restoredScheduledTimes = new WeakMap<Date, { wallClockStamp: number; instant: string }>()

function restoreScheduledDateTime(value: unknown): Date | null {
  if (typeof value !== 'string') return null
  const restored = toUserZonedParts(value)
  if (!restored) return null
  const { date, zoned } = restored
  const instant = ISO_OFFSET_SUFFIX.test(value)
    ? value
    : zoned.format(zoned.millisecond() ? 'YYYY-MM-DDTHH:mm:ss.SSSZ' : undefined)
  restoredScheduledTimes.set(date, { wallClockStamp: date.getTime(), instant })
  return date
}

function buildScheduledDateTime(date: Date | null): string | null {
  if (!date) return null
  const restored = restoredScheduledTimes.get(date)
  return restored?.wallClockStamp === date.getTime() ? restored.instant : buildOffsetDateTimeStr(date)
}

function isFutureScheduledDateTime(date: Date, now: number): boolean {
  return Date.parse(buildScheduledDateTime(date) ?? '') > now
}

/**
 * 「終了時刻は開始の1時間後」規則を明示的に適用する（F03.19 §6.6.5）。
 * `form.value.startTime` の watcher（自動補正）と**同じ規則**を保つこと — 24時をまたぐ場合は
 * 時刻を 24 で折り返し、終了日を翌日へ繰り上げる。
 */
function applyDefaultEndOneHourAfter(startDate: Date, startTime: string) {
  const parts = startTime.split(':').map(Number)
  const h = parts[0] ?? 0
  const m = parts[1] ?? 0
  const endH = h + 1
  const mm = String(m).padStart(2, '0')
  if (endH >= 24) {
    form.value.endTime = `${String(endH - 24).padStart(2, '0')}:${mm}`
    const next = new Date(startDate)
    next.setDate(next.getDate() + 1)
    form.value.endDate = next
  }
  else {
    form.value.endTime = `${String(endH).padStart(2, '0')}:${mm}`
    form.value.endDate = startDate
  }
}

/**
 * 作成ダイアログを開くときの初期日時をフォームへ適用する（F03.19 §6.6.5）。
 * 優先順位: `initialStartAt`/`initialEndAt`（時刻付き）> `initialDate`（日付のみ・従来挙動）。
 * 日付のみの値はピッカー用の壁時計として組み立て、UTC解釈による前日ずれを防ぐ。
 */
function applyInitialDateTime() {
  if (props.initialStartAt) {
    const start = toUserZonedParts(props.initialStartAt)
    if (start) {
      // 開始・終了を「渡された値のまま」入れる。自動補正は抑止する（下で nextTick に解除を予約）。
      suppressEndTimeAutoAdjust = true
      void nextTick(() => { suppressEndTimeAutoAdjust = false })
      form.value.startDate = start.date
      form.value.startTime = start.time
      const end = props.initialEndAt ? toUserZonedParts(props.initialEndAt) : null
      if (end) {
        form.value.endDate = end.date
        form.value.endTime = end.time
      }
      else {
        // 終了が渡されない場合、抑止した自動補正の規則（開始の1時間後・日付繰り上がり込み）を
        // 呼び出し側で明示的に適用する。抑止しておきながら補完しないと、終了時刻がフォーム初期値の
        // まま残り「開始より前の終了」になりうるため（watcher を止めた分の責任をここで引き受ける）。
        applyDefaultEndOneHourAfter(start.date, start.time)
      }
      return
    }
  }
  if (props.initialDate) {
    const [year, month, date] = props.initialDate.split('-').map(Number)
    form.value.startDate = new Date(year!, month! - 1, date!)
    form.value.endDate = new Date(year!, month! - 1, date!)
  }
}

// ReminderResponse（BE）を ReminderFormEntry（フォーム状態）に変換する。
// reminderKind が RELATIVE の場合は remindBeforeMinutes から relativeValue/relativeUnit を逆算する。
function reminderResponseToFormEntry(r: Record<string, unknown>): ReminderFormEntry {
  const key = `rem-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`
  if (r.reminderKind === 'ABSOLUTE') {
    return {
      key,
      kind: 'ABSOLUTE',
      relativeValue: 30,
      relativeUnit: 'MINUTES',
      absoluteAt: restoreScheduledDateTime(r.remindAt),
    }
  }
  // RELATIVE: remindBeforeMinutes → 値と単位に逆算
  const minutes = (r.remindBeforeMinutes as number) ?? 30
  let relativeValue = minutes
  let relativeUnit: 'MINUTES' | 'HOURS' | 'DAYS' = 'MINUTES'
  if (minutes > 0 && minutes % (60 * 24) === 0) {
    relativeValue = minutes / (60 * 24)
    relativeUnit = 'DAYS'
  } else if (minutes > 0 && minutes % 60 === 0) {
    relativeValue = minutes / 60
    relativeUnit = 'HOURS'
  }
  return {
    key,
    kind: 'RELATIVE',
    relativeValue,
    relativeUnit,
    absoluteAt: null,
  }
}

// 相対リマインダーの値・単位を分に正規化する。
function relativeReminderToMinutes(value: number, unit: 'MINUTES' | 'HOURS' | 'DAYS'): number {
  if (unit === 'HOURS') return value * 60
  if (unit === 'DAYS') return value * 60 * 24
  return value
}

// 共有予定（team/org）向けのリマインダーペイロード（CreateReminderRequest[]）を組み立てる。
// 絶対リマインダーの remindAt は OffsetDateTime 形式（TZオフセット付き）で送信する。
function buildSharedReminders(): Array<Record<string, unknown>> {
  return form.value.reminders.map((r) => {
    if (r.kind === 'ABSOLUTE') {
      return { reminderKind: 'ABSOLUTE', remindAt: buildScheduledDateTime(r.absoluteAt) }
    }
    return {
      reminderKind: 'RELATIVE',
      remindBeforeMinutes: relativeReminderToMinutes(r.relativeValue, r.relativeUnit),
    }
  })
}

// 予約系入力のバリデーション（過去日時拒否・未入力検出）。
// 問題があればエラーメッセージを返し、なければ null を返す。
function validateScheduledInputs(): string | null {
  const now = Date.now()
  // 絶対リマインダーは未来日時必須
  for (const r of form.value.reminders) {
    if (r.kind === 'ABSOLUTE') {
      if (!r.absoluteAt) return t('schedule.reminder.error_absolute_required')
      if (!isFutureScheduledDateTime(r.absoluteAt, now)) return t('schedule.reminder.error_past')
    }
  }
  // 共有スコープのみ予約アンケート・予約出欠を検証
  if (!effectiveScope.value.isPersonal) {
    if (form.value.scheduledSurvey.enabled) {
      if (!form.value.scheduledSurvey.scheduledAt) {
        return t('schedule.scheduled_survey.error_scheduled_at_required')
      }
      if (!isFutureScheduledDateTime(form.value.scheduledSurvey.scheduledAt, now)) {
        return t('schedule.scheduled_survey.error_past')
      }
    }
    if (form.value.scheduledAttendance.enabled) {
      if (!form.value.scheduledAttendance.scheduledAt) {
        return t('schedule.scheduled_attendance.error_scheduled_at_required')
      }
      if (!isFutureScheduledDateTime(form.value.scheduledAttendance.scheduledAt, now)) {
        return t('schedule.scheduled_attendance.error_past')
      }
    }
  }
  return null
}

function hasInvalidDateInput(isPersonal: boolean) {
  return (
    basicFields.value?.hasInvalidDateInput?.() ||
    recurrenceInput.value?.hasInvalidDateInput?.() ||
    reminderInput.value?.hasInvalidDateInput?.() ||
    (!isPersonal && scheduledAttachmentInput.value?.hasInvalidDateInput?.())
  )
}

async function submit(updateScope?: 'THIS_ONLY' | 'THIS_AND_FOLLOWING') {
  // 再入ガード。ここから submitting を立てるまで await を挟まないこと。
  if (submitBlocked.value) return
  if (isEdit.value && !editLoaded.value) return
  if (!form.value.title.trim()) {
    fieldErrors.value = { title: t('schedule.error_title_required') }
    return
  }
  if (hasInvalidDateInput(effectiveScope.value.isPersonal)) return
  if (!form.value.startDate) {
    fieldErrors.value = { startAt: t('schedule.error_start_date_required') }
    return
  }

  if (!effectiveScope.value.isPersonal && targetValidationError.value) {
    notification.error(targetValidationError.value)
    return
  }
  const scheduledError = validateScheduledInputs()
  if (scheduledError) {
    notification.error(scheduledError)
    return
  }
  if (isEdit.value && loadedRecurringEvent.value && !updateScope) {
    recurrenceUpdateScopeDialogVisible.value = true
    return
  }
  submitting.value = true
  fieldErrors.value = {}
  const generation = openGeneration

  const body: Record<string, unknown> = {
    title: form.value.title.trim(),
    description: form.value.description.trim() || undefined,
    location: form.value.location.trim() || undefined,
    allDay: form.value.allDay,
    startAt: buildScheduleDateTime(form.value.startDate, form.value.allDay ? '' : form.value.startTime) ?? undefined,
    endAt: (() => {
      if (form.value.allDay && form.value.endDate) {
        const d = new Date(form.value.endDate)
        d.setDate(d.getDate() + 1)
        return buildOffsetDateTimeStr(d, '') ?? undefined
      }
      return buildScheduleDateTime(form.value.endDate, form.value.allDay ? '' : form.value.endTime) ?? undefined
    })(),
  }
  if (effectiveScope.value.isPersonal) {
    body.color = form.value.color
  } else {
    if (!isEdit.value) body.eventType = 'OTHER'
    body.attendanceRequired = form.value.attendanceRequired
    body.allow_proxy_attendance = form.value.allowProxyAttendance
    body.is_proxy_auto_accept = form.value.allowProxyAttendance ? form.value.isProxyAutoAccept : false
    body.targetMode = targetMode.value
    body.targetUserIds = targetMode.value === 'SELECTED_MEMBERS' ? targetUserIds.value : []
    // F03.1 (B) チーム別内訳トグルは組織スコープ + 出欠ありのときのみ送る
    if (!isEdit.value && effectiveScope.value.scopeType === 'organization' && form.value.attendanceRequired) {
      body.teamBreakdownEnabled = form.value.teamBreakdownEnabled
    }
  }

  if (form.value.recurrence) {
    body.recurrenceRule = {
      type: form.value.recurrenceType,
      interval: form.value.recurrenceInterval,
      daysOfWeek: form.value.recurrenceType === 'WEEKLY'
        ? form.value.recurrenceDaysOfWeek
        : undefined,
      endType: form.value.recurrenceEndType,
      endDate: form.value.recurrenceEndType === 'DATE' && form.value.recurrenceEndDate
        ? toLocalDateString(form.value.recurrenceEndDate)
        : undefined,
      count: form.value.recurrenceEndType === 'COUNT'
        ? form.value.recurrenceCount
        : undefined,
    }
  } else if (isEdit.value && effectiveScope.value.isPersonal) {
    // 個人予定の編集で繰り返しを OFF にした場合は null を明示送信してクリアする
    body.recurrenceRule = null
  }

  // === 機能55: リマインダー ===
  if (effectiveScope.value.isPersonal) {
    // 個人予定: 相対は reminders(number[])、絶対は absoluteReminders(string[]) に振り分け
    // 編集時も作成時も同じペイロード形式で送信する（空配列＝全削除）
    const relativeMinutes = form.value.reminders
      .filter(r => r.kind === 'RELATIVE')
      .map(r => relativeReminderToMinutes(r.relativeValue, r.relativeUnit))
    // 絶対リマインダーは OffsetDateTime 形式（TZオフセット付き）で送信する
    const absolute = form.value.reminders
      .filter(r => r.kind === 'ABSOLUTE')
      .map(r => buildScheduledDateTime(r.absoluteAt))
      .filter((s): s is string => s !== null)
    body.reminders = relativeMinutes
    if (absolute.length > 0) body.absoluteReminders = absolute
  } else {
    // 共有予定: リマインダーは編集時も送信する（空配列＝全削除）
    body.reminders = buildSharedReminders()
  }

  // === 機能55: 予約アンケート・予約出欠（team/org のみ。作成時・編集時ともに送信） ===
  if (!effectiveScope.value.isPersonal) {
    if (form.value.scheduledSurvey.enabled) {
      const s = form.value.scheduledSurvey
      body.scheduledSurveys = [
        {
          scheduledAt: buildScheduledDateTime(s.scheduledAt),
          survey: {
            title: s.title.trim() || undefined,
            isAnonymous: s.isAnonymous,
            allowMultipleSubmissions: false,
            resultsVisibility: s.resultsVisibility,
            distributionMode: 'ALL',
            questions: s.questions.map((q, qi) => ({
              questionType: q.questionType,
              questionText: q.questionText.trim(),
              isRequired: q.isRequired,
              displayOrder: qi,
              options: q.options
                .filter(o => o.optionText.trim() !== '')
                .map((o, oi) => ({ optionText: o.optionText.trim(), displayOrder: oi })),
            })),
          },
        },
      ]
    }
    if (form.value.scheduledAttendance.enabled) {
      const a = form.value.scheduledAttendance
      body.scheduledAttendance = {
        scheduledAt: buildScheduledDateTime(a.scheduledAt),
        attendanceDeadline: buildOffsetDateTimeStr(a.attendanceDeadline) ?? undefined,
        commentOption: a.commentOption,
        minResponseRole: a.minResponseRole.trim() || undefined,
      }
    }
  }

  // [P2是正・検分四巡目] await を跨いでリアクティブな effectiveScope.value を読むと、API 応答待ちの
  // 間にユーザーがスコープ選択欄（submitting 中も操作可能）を変更した場合、emit に渡る値が
  // 「実際に保存した先」と食い違う（無関係なレイヤーの案内が出る）。API 呼び出しの直前に値を
  // スナップショット（プレーンオブジェクトへコピー）し、以降はこのスナップショットだけを使う。
  const savedScope = {
    isPersonal: effectiveScope.value.isPersonal,
    scopeType: effectiveScope.value.scopeType,
    scopeId: effectiveScope.value.scopeId,
  }

  try {
    if (savedScope.isPersonal) {
      if (isEdit.value && props.scheduleId) {
        if (updateScope) body.updateScope = updateScope
        await scheduleApi.updatePersonalSchedule(props.scheduleId, body)
      } else {
        await scheduleApi.createPersonalSchedule(body)
      }
    } else {
      if (isEdit.value && props.scheduleId) {
        // 活動同期の確認は、この時点で組み立てた body に対するもの。
        const confirmedRevision = formRevision
        const confirmation = await activitySync.confirm(savedScope.scopeType, savedScope.scopeId, props.scheduleId, body, updateScope)
        if (confirmation === null || hasInvalidDateInput(savedScope.isPersonal)) return
        if (formRevision !== confirmedRevision) {
          if (props.visible) notification.warn(t('common.unsavedChanges.title'))
          return
        }
        await scheduleApi.updateSchedule(savedScope.scopeType, savedScope.scopeId, props.scheduleId, { ...body, syncConfirmation: confirmation }, updateScope)
      } else {
        await scheduleApi.createSchedule(savedScope.scopeType, savedScope.scopeId, body)
      }
    }
    const successMsg = savedScope.isPersonal
      ? isEdit.value
        ? t('schedule.success_update_personal')
        : t('schedule.success_create_personal')
      : isEdit.value
        ? t('schedule.success_update')
        : t('schedule.success_create')
    if (!form.value.allDay && form.value.startTime && form.value.endTime) {
      saveTimeHistory(form.value.startTime, form.value.endTime)
    }
    notification.success(successMsg)
    // 実際に保存されたスコープ（スナップショット）を渡す。呼び出し側が開いた時点の props や
    // 応答待ち中に変わりうる現在値とは食い違いうるため、これを正とする（§5.4/AC-11b）。
    emit('saved', savedScope)
    if (generation === openGeneration) {
      submitted.value = true
      close()
    }
  } catch (error) {
    const errors = getFieldErrors(error)
    if (Object.keys(errors).length === 0) {
      handleApiError(error, t(isEdit.value ? 'schedule.operation.update' : 'schedule.operation.create'))
    } else if (generation === openGeneration) {
      fieldErrors.value = errors
      // 入力欄のエラーを直せるように、範囲選択ダイアログは閉じる。
      recurrenceUpdateScopeDialogVisible.value = false
    }
  } finally {
    submitting.value = false
  }
}

function resetForm() {
  form.value = {
    title: '',
    description: '',
    location: '',
    startDate: null,
    startTime: '09:00',
    endDate: null,
    endTime: '10:00',
    allDay: false,
    color: '#22c55e',
    attendanceRequired: false,
    recurrence: false,
    recurrenceType: 'WEEKLY',
    recurrenceInterval: 1,
    recurrenceDaysOfWeek: [],
    recurrenceEndType: 'NEVER',
    recurrenceEndDate: null,
    recurrenceCount: 10,
    allowProxyAttendance: false,
    isProxyAutoAccept: false,
    teamBreakdownEnabled: false,
    reminders: [],
    scheduledSurvey: {
      enabled: false,
      scheduledAt: null,
      title: '',
      isAnonymous: false,
      resultsVisibility: 'PUBLIC',
      questions: [],
    },
    scheduledAttendance: {
      enabled: false,
      scheduledAt: null,
      attendanceDeadline: null,
      commentOption: 'OPTIONAL',
      minResponseRole: '',
    },
  }
  targetMode.value = 'ALL_MEMBERS'
  targetUserIds.value = []
  targetValidationError.value = null
  fieldErrors.value = {}
}

function close() {
  recurrenceUpdateScopeDialogVisible.value = false
  emit('update:visible', false)
}
// 初回の遅延mountでも開く処理を実行する。状態・watchの定義後に登録する。
// ダイアログが開くたびに Google 連携ステータスを取得する
watch(
  () => props.visible,
  (v) => {
    if (v) fetchPersonalSyncStatus()
  },
  { immediate: true },
)
// 初回の遅延mountでも開く処理を実行する。状態・watchの定義後に登録する。
watch(
  () => [props.visible, props.scheduleId],
  async ([visible, scheduleId]) => {
    const generation = ++editLoadGeneration
    editLoaded.value = false
    editLoading.value = false
    suppressEndTimeAutoAdjust = false
    if (visible && scheduleId) {
      editLoading.value = true
      let restored = false
      try {
        const res = effectiveScope.value.isPersonal
          ? await scheduleApi.getMyScheduleDetail(scheduleId as number)
          : await scheduleApi.getSchedule(effectiveScope.value.scopeType, effectiveScope.value.scopeId, scheduleId as number)
        if (generation !== editLoadGeneration) return
        const data = (res as { data: Record<string, unknown> }).data as Record<string, unknown>
        suppressEndTimeAutoAdjust = true
        if (effectiveScope.value.isPersonal) {
          const content = (data.content as Record<string, unknown>) ?? {}
          const time = (data.time as Record<string, unknown>) ?? {}
          form.value.title = (content.title as string) ?? ''
          form.value.description = (content.description as string) ?? ''
          form.value.location = (content.location as string) ?? ''
          form.value.allDay = (time.allDay as boolean) ?? false
          form.value.attendanceRequired = false
          form.value.allowProxyAttendance = false
          form.value.isProxyAutoAccept = false
          applySavedDateTime(time)
          // 個人予定: detailedReminders からリマインダーフォーム状態を復元する
          const detailedReminders = (data.detailedReminders as Array<Record<string, unknown>> | null) ?? []
          if (detailedReminders.length > 0) {
            form.value.reminders = detailedReminders.map(reminderResponseToFormEntry)
          } else {
            // detailedReminders が未 populate の場合は後方互換の reminders(number[]) から相対リマインダーを復元
            const legacyReminders = (data.reminders as number[] | null) ?? []
            form.value.reminders = legacyReminders.map((minutes) => ({
              key: `rem-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
              kind: 'RELATIVE' as const,
              relativeValue: minutes,
              relativeUnit: 'MINUTES' as const,
              absoluteAt: null,
            }))
          }
          // 個人予定: status.recurrenceRule から繰り返し設定をフォームに復元する
          const status = (data.status as Record<string, unknown>) ?? {}
          const recurrenceRule = status.recurrenceRule as Record<string, unknown> | null
          loadedRecurringEvent.value = recurrenceRule != null || status.parentScheduleId != null
          if (recurrenceRule && typeof recurrenceRule === 'object') {
            form.value.recurrence = true
            form.value.recurrenceType = ((recurrenceRule.type as string) ?? 'WEEKLY') as RecurrenceType
            form.value.recurrenceInterval = (recurrenceRule.interval as number) ?? 1
            form.value.recurrenceDaysOfWeek = (recurrenceRule.daysOfWeek as string[]) ?? []
            form.value.recurrenceEndType = ((recurrenceRule.endType as string) ?? 'NEVER') as RecurrenceEndType
            if (recurrenceRule.endDate) {
              form.value.recurrenceEndDate = parseDatePickerDate(recurrenceRule.endDate as string)
            }
            if (recurrenceRule.count != null) {
              form.value.recurrenceCount = recurrenceRule.count as number
            }
          } else {
            form.value.recurrence = false
          }
        }
        else {
          const content = (data.content as Record<string, unknown>) ?? {}
          const detail = (data.detail as Record<string, unknown>) ?? {}
          const time = (data.time as Record<string, unknown>) ?? {}
          form.value.title = (content.title as string) ?? ''
          form.value.description = (detail.description as string) ?? ''
          form.value.location = (content.location as string) ?? ''
          form.value.allDay = (time.allDay as boolean) ?? false
          form.value.attendanceRequired = (content.attendanceRequired as boolean) ?? false
          form.value.allowProxyAttendance = (data.allowProxyAttendance as boolean) ?? false
          form.value.isProxyAutoAccept = (data.isProxyAutoAccept as boolean) ?? false
          form.value.teamBreakdownEnabled = (data.teamBreakdownEnabled as boolean) ?? false
          targetMode.value = (data.targetMode as ScheduleTargetMode) ?? 'ALL_MEMBERS'
          targetUserIds.value = ((data.targets as Array<{ userId: number }> | undefined) ?? [])
            .map(target => target.userId)
          applySavedDateTime(time)
          // 共有予定: reminders からリマインダーフォーム状態を復元する
          const reminders = (data.reminders as Array<Record<string, unknown>> | null) ?? []
          form.value.reminders = reminders.map(reminderResponseToFormEntry)
          // 共有予定: scheduledTasks の PENDING タスクを scheduledSurvey / scheduledAttendance に変換する
          const scheduledTasks = (data.scheduledTasks as Array<Record<string, unknown>> | null) ?? []
          const recurrence = (data.recurrenceInfo as Record<string, unknown>) ?? {}
          loadedRecurringEvent.value = recurrence.recurrenceRule != null || recurrence.parentScheduleId != null
          let recurrenceRule: Record<string, unknown> | null = null
          if (typeof recurrence.recurrenceRule === 'string') {
            try {
              const parsed: unknown = JSON.parse(recurrence.recurrenceRule)
              if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
                recurrenceRule = parsed as Record<string, unknown>
              }
            } catch {
              // 旧データに不正なルールがあっても詳細画面の表示は継続する。
            }
          } else if (recurrence.recurrenceRule && typeof recurrence.recurrenceRule === 'object') {
            recurrenceRule = recurrence.recurrenceRule as Record<string, unknown>
          }
          form.value.recurrence = recurrenceRule != null
          if (recurrenceRule) {
            form.value.recurrenceType = ((recurrenceRule.type as string) ?? 'WEEKLY') as RecurrenceType
            form.value.recurrenceInterval = (recurrenceRule.interval as number) ?? 1
            form.value.recurrenceDaysOfWeek = (recurrenceRule.daysOfWeek as string[]) ?? []
            form.value.recurrenceEndType = ((recurrenceRule.endType as string) ?? 'NEVER') as RecurrenceEndType
            if (recurrenceRule.endDate) form.value.recurrenceEndDate = parseDatePickerDate(recurrenceRule.endDate as string)
            if (recurrenceRule.count != null) form.value.recurrenceCount = recurrenceRule.count as number
          }
          for (const task of scheduledTasks) {
            if (task.status !== 'PENDING') continue
            if (task.taskType === 'SURVEY') {
              form.value.scheduledSurvey = {
                ...form.value.scheduledSurvey,
                enabled: true,
                scheduledAt: restoreScheduledDateTime(task.scheduledAt),
              }
            } else if (task.taskType === 'ATTENDANCE') {
              form.value.scheduledAttendance = {
                ...form.value.scheduledAttendance,
                enabled: true,
                scheduledAt: restoreScheduledDateTime(task.scheduledAt),
              }
            }
          }
        }
        restored = true
      } catch {
        if (generation === editLoadGeneration) notification.error(t('schedule.error_load_event'))
      } finally {
        await nextTick()
        if (generation === editLoadGeneration) {
          suppressEndTimeAutoAdjust = false
          editLoaded.value = restored
          editLoading.value = false
        }
      }
    } else if (visible && !scheduleId) {
      loadedRecurringEvent.value = false
      resetForm()
      applyInitialDateTime()
    }
  },
  { immediate: true },
)
</script>

<template>
  <ActivityScheduleSyncDialog
    v-model:visible="activitySync.visible.value"
    :preview="activitySync.preview.value"
    @apply="activitySync.apply"
    @schedule-only="activitySync.scheduleOnly"
    @cancel="activitySync.cancel"
  />
  <Dialog
    :visible="visible"
    :header="
      effectiveScope.isPersonal
        ? isEdit
          ? t('schedule.form.editPersonal')
          : t('schedule.form.addPersonal')
        : isEdit
          ? t('schedule.form.editEvent')
          : t('schedule.form.createEvent')
    "
    :style="{ width: '500px' }"
    class="[&_.p-dialog-close-button]:min-h-11 [&_.p-dialog-close-button]:min-w-11"
    modal
    @update:visible="close"
    @hide="resetForm"
  >
    <PageLoading v-if="editLoading" data-testid="schedule-edit-loading" />
    <div v-else-if="!isEdit || editLoaded" class="flex flex-col gap-4">
      <!-- スコープ選択（複数スコープがある場合のみ表示） -->
      <ScheduleEventScopeSelector
        v-if="props.scopeOptions && props.scopeOptions.length > 1"
        v-model:selected-scope-key="selectedScopeKey"
        :scope-options="props.scopeOptions"
      />
      <ScheduleEventBasicFields
        ref="basicFields"
        v-model:form="form"
        :field-errors="fieldErrors"
        :is-personal-scope="effectiveScope.isPersonal"
        :time-history="timeHistory"
        :time-options="timeOptions"
      />
      <ScheduleTargetPicker
        v-if="!effectiveScope.isPersonal"
        v-model:target-mode="targetMode"
        v-model:target-user-ids="targetUserIds"
        :scope-type="effectiveScope.scopeType"
        :scope-id="effectiveScope.scopeId"
        @invalid="targetValidationError = $event"
      />
      <!-- F03.1 (B) チーム別内訳トグル（組織スコープ + 出欠ありのときのみ） -->
      <div
        v-if="effectiveScope.scopeType === 'organization' && form.attendanceRequired"
        class="flex flex-col gap-1 rounded-lg bg-surface-50 p-3 dark:bg-surface-800"
      >
        <div class="flex items-center gap-3">
          <Checkbox
            v-model="form.teamBreakdownEnabled"
            :binary="true"
            input-id="scheduleTeamBreakdown"
            data-testid="schedule-team-breakdown-toggle"
          />
          <label for="scheduleTeamBreakdown" class="text-sm text-gray-700 dark:text-gray-300">
            {{ $t('schedule.attendanceTeamBreakdown.toggleLabel') }}
          </label>
        </div>
        <p class="ml-6 text-xs text-gray-500 dark:text-gray-400">
          {{ $t('schedule.attendanceTeamBreakdown.toggleHint') }}
        </p>
      </div>

      <!-- 代理出席設定（チームまたは組織スコープのみ） -->
      <div v-if="!effectiveScope.isPersonal" class="flex flex-col gap-2">
        <div class="flex items-center gap-3">
          <Checkbox
            v-model="form.allowProxyAttendance"
            :binary="true"
            input-id="scheduleAllowProxy"
          />
          <label for="scheduleAllowProxy" class="text-sm text-gray-700 dark:text-gray-300">
            {{ $t('proxy.delegation.allow_proxy') }}
          </label>
        </div>
        <div v-if="form.allowProxyAttendance" class="ml-6 flex flex-col gap-1">
          <div class="flex items-center gap-3">
            <Checkbox
              v-model="form.isProxyAutoAccept"
              :binary="true"
              input-id="scheduleAutoAccept"
            />
            <label for="scheduleAutoAccept" class="text-sm text-gray-700 dark:text-gray-300">
              {{ $t('proxy.delegation.auto_accept') }}
            </label>
          </div>
          <p class="text-xs text-gray-500 dark:text-gray-400">
            {{ $t('proxy.delegation.auto_accept_note') }}
          </p>
        </div>
      </div>

      <ScheduleEventRecurrenceInput ref="recurrenceInput" v-model:form="form" />

      <!-- 機能55: リマインダー入力（全スコープ） -->
      <ScheduleEventReminderInput ref="reminderInput" v-model:form="form" />

      <!-- 機能55: 予約アンケート・予約出欠（team/org のみ。編集時も表示） -->
      <ScheduleEventScheduledAttachmentInput
        v-show="!effectiveScope.isPersonal"
        ref="scheduledAttachmentInput"
        v-model:form="form"
      />

      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('schedule.description_label') }}</label>
        <Textarea v-model="form.description" rows="3" class="w-full" />
      </div>
      <ScheduleEventColorPicker
        v-if="effectiveScope.isPersonal"
        v-model:color="form.color"
      />

      <!-- 対応する入力欄が無い項目のエラーも取りこぼさず表示する -->
      <div
        v-if="otherFieldErrors.length"
        class="rounded border border-red-300 p-2 text-sm text-red-500"
        role="alert"
        data-testid="schedule-other-errors"
      >
        <p class="font-medium">{{ $t('schedule.error_fields_heading') }}</p>
        <ul class="list-disc pl-5">
          <li v-for="error in otherFieldErrors" :key="error.field">
            {{ error.label }}: {{ error.message }}
          </li>
        </ul>
      </div>

      <!-- Google カレンダー連携中の注意書き -->
      <div
        v-if="googleSyncEnabled"
        class="rounded-lg border border-amber-200 bg-amber-50 p-3 text-sm text-amber-800 dark:border-amber-800 dark:bg-amber-900/20 dark:text-amber-200"
      >
        <i class="pi pi-info-circle mr-1" aria-hidden="true" />
        {{ $t('schedule.google_sync_notice') }}
      </div>
    </div>
    <template #footer>
      <Button :label="$t('button.cancel')" class="min-h-11" text @click="close" />
      <Button
        :label="isEdit ? $t('button.update') : $t('button.create')"
        icon="pi pi-check"
        class="min-h-11"
        :loading="submitting || editLoading"
        :disabled="(isEdit && !editLoaded) || submitBlocked"
        data-testid="schedule-submit"
        @click="submit()"
      />
    </template>
  </Dialog>
  <Dialog
    v-if="recurrenceUpdateScopeDialogVisible"
    v-model:visible="recurrenceUpdateScopeDialogVisible"
    modal
    :header="$t('schedule.recurrence.update_scope.title')"
    data-testid="recurrence-update-scope-dialog"
  >
    <p class="mb-4 text-sm text-surface-600">{{ $t('schedule.recurrence.update_scope.description') }}</p>
    <div class="flex flex-col gap-2">
      <Button
        :label="$t('schedule.recurrence.update_scope.this_only')"
        data-testid="recurrence-update-this"
        :disabled="submitBlocked"
        @click="submit('THIS_ONLY')"
      />
      <Button
        :label="$t('schedule.recurrence.update_scope.this_and_following')"
        data-testid="recurrence-update-following"
        :disabled="submitBlocked"
        @click="submit('THIS_AND_FOLLOWING')"
      />
      <Button
        :label="$t('common.cancel')"
        text
        data-testid="recurrence-update-cancel"
        @click="recurrenceUpdateScopeDialogVisible = false"
      />
    </div>
  </Dialog>
</template>
