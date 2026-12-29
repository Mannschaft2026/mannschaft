<script setup lang="ts">
import dayjs from 'dayjs'
import { useForm } from 'vee-validate'
import { z } from 'zod'
import { toTypedSchema } from '~/utils/toTypedSchema'
import type { ClosurePreviewItem, ClosureHistoryItem, ClosureConfirmationItem } from '~/composables/useEmergencyClosureApi'
import type { EmergencyClosureConnectionState } from '~/composables/useEmergencyClosureLive'

const props = defineProps<{
  teamId: string
}>()

let componentActive = true

const { t } = useI18n()
const closureApi = useEmergencyClosureApi()
const notification = useNotification()
const { confirmAction, closeConfirm } = useConfirmDialog()
const { getFieldErrors } = useErrorHandler()
const { userTimezone, formatCalendarDay, formatCalendarDayRange, formatTimeRange } = useDatetime()
// 多重防御（defense-in-depth）: 親タブの v-if に加え、一括送信ボタンを本コンポーネントでも
// ロールと権限で制御する（緊急休業は ADMIN と MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN だけ。CMP-261225-0240）。BE が本防御線。
// 一括送信は ADMIN と MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN だけ（CMP-261225-0240）。
const { canManageReservation, loadPermissions } = useReservationPermission(computed(() => props.teamId))

// --- 日付 ---
const today = dayjs().tz(userTimezone.value).format('YYYY-MM-DD')
const requiredFields = ['startDate', 'endDate', 'reason', 'subject', 'messageBody'] as const
const periodFields = ['startDate', 'endDate'] as const
type RequiredField = typeof requiredFields[number]
const messages: Record<RequiredField, string> = {
  startDate: 'period_required', endDate: 'period_required', reason: 'reason_required',
  subject: 'subject_required', messageBody: 'body_required',
}
const requiredSchema = computed(() => z.object({
  startDate: z.string().trim().min(1, t('emergency_closure.error.period_required')),
  endDate: z.string().trim().min(1, t('emergency_closure.error.period_required')),
  reason: z.string().trim().min(1, t('emergency_closure.error.reason_required')),
  subject: z.string().trim().min(1, t('emergency_closure.error.subject_required')),
  messageBody: z.string().trim().min(1, t('emergency_closure.error.body_required')),
}))
type RequiredValues = z.infer<(typeof requiredSchema)['value']>
const { errors: requiredErrors, setFieldError, defineField } = useForm<RequiredValues>({
  validationSchema: computed(() => toTypedSchema(requiredSchema.value)),
  initialValues: { startDate: today, endDate: today, reason: '', subject: '', messageBody: '' },
})
const [startDate] = defineField('startDate', { validateOnModelUpdate: false })
const [endDate] = defineField('endDate', { validateOnModelUpdate: false })
const [reason] = defineField('reason', { validateOnModelUpdate: false })
const [subject] = defineField('subject', { validateOnModelUpdate: false })
const [messageBody] = defineField('messageBody', { validateOnModelUpdate: false })

function setToday() {
  startDate.value = today
  endDate.value = today
}

// --- 時間帯（部分時間帯休業）---
// 終日休業がデフォルト。トグルで時間帯指定モードに切り替える。
// 時間単位（HH:00）のみを許可するため、0〜23時のセレクトボックスで指定する。
const useTimeRange = ref(false)
const startHour = ref<number | null>(null) // 0〜23
const endHour = ref<number | null>(null)   // 1〜24（終了時刻は 24:00 = 翌0:00 まで許容しないが UI 上は 23:00 まで）

function toHHmm(h: number | null): string | null {
  if (h === null) return null
  return `${String(h).padStart(2, '0')}:00`
}

// 開始時刻を選んだとき、終了時刻が未設定 or 開始以下なら自動で +1 時間プリセット（入力摩擦削減）
watch(startHour, (h) => {
  if (h === null) return
  if (endHour.value === null || endHour.value <= h) {
    endHour.value = Math.min(h + 1, 23)
  }
})

// 終日／時間帯トグルを切り替えたとき、時間帯から終日に戻すなら時刻をクリア
watch(useTimeRange, (enabled) => {
  if (!enabled) {
    startHour.value = null
    endHour.value = null
  }
})

// --- 期間表示 ---
// 日付・時刻の整形は共通の useDatetime に一本化（自前で整形しない。ロケール・TZ は共通側が解決する）
/** プレビュー行の日時表示（曜日付き暦日 + 時刻範囲） */
function formatPreviewDateTime(slotDate: string, startTime: string, endTime: string): string {
  return `${formatCalendarDay(slotDate)} ${formatTimeRange(startTime, endTime)}`
}

const periodText = computed(() => {
  const datePart = formatCalendarDayRange(startDate.value, endDate.value)
  if (useTimeRange.value && startHour.value !== null && endHour.value !== null) {
    return `${datePart} ${formatTimeRange(toHHmm(startHour.value)!, toHHmm(endHour.value)!)}`
  }
  return datePart
})

// 時間帯指定が有効だが時刻未入力 or 不正な場合のエラーメッセージ
const timeRangeError = computed<string | null>(() => {
  if (!useTimeRange.value) return null
  if (startHour.value === null || endHour.value === null) {
    return t('emergency_closure.error.time_range_required')
  }
  if (startHour.value >= endHour.value) {
    return t('emergency_closure.error.time_range_order')
  }
  return null
})

// --- テンプレート ---
interface Template {
  label: string
  subject: string
  reason: string
  body: string
}

const TEMPLATES = computed((): Template[] => [
  {
    label: t('emergency_closure.template.staff_sick'),
    subject: t('emergency_closure.template.staff_sick_subject'),
    reason: t('emergency_closure.template.staff_sick_reason'),
    body: t('emergency_closure.template.staff_sick_body'),
  },
  {
    label: t('emergency_closure.template.maintenance'),
    subject: t('emergency_closure.template.maintenance_subject'),
    reason: t('emergency_closure.template.maintenance_reason'),
    body: t('emergency_closure.template.maintenance_body'),
  },
  {
    label: t('emergency_closure.template.emergency'),
    subject: t('emergency_closure.template.emergency_subject'),
    reason: t('emergency_closure.template.emergency_reason'),
    body: t('emergency_closure.template.emergency_body'),
  },
  {
    label: t('emergency_closure.template.custom'),
    subject: '',
    reason: '',
    body: '',
  },
])

const selectedTemplateIndex = ref<number | null>(null)
function applyTemplate(index: number) {
  if (!TEMPLATES.value[index]) return
  if (subject.value || reason.value || messageBody.value) {
    confirmAction({
      header: t('emergency_closure.dialog.template_title'),
      message: t('emergency_closure.dialog.template_confirm'),
      acceptLabel: t('emergency_closure.dialog.template_apply'),
      rejectLabel: t('button.cancel'),
      onAccept: () => { if (componentActive) setTemplate(index) },
    })
    return
  }
  setTemplate(index)
}

function setTemplate(index: number) {
  selectedTemplateIndex.value = index
  const tmpl = TEMPLATES.value[index]
  if (!tmpl) return
  subject.value = tmpl.subject
  reason.value = tmpl.reason
  messageBody.value = tmpl.body.replace('__PERIOD__', periodText.value)
}

// --- メッセージ編集 ---

const formRoot = ref<HTMLElement | null>(null)
const timeValidationAttempted = ref(false)
watch([startDate, endDate, reason, subject, messageBody], (values) => {
  requiredFields.forEach((field, index) => {
    if (values[index]?.trim()) setFieldError(field, undefined)
  })
})
function validateRequired(periodOnly = false): boolean {
  const values = { startDate: startDate.value, endDate: endDate.value, reason: reason.value, subject: subject.value, messageBody: messageBody.value }
  const fields: readonly RequiredField[] = periodOnly ? periodFields : requiredFields
  const schema = requiredSchema.value
  const result = (periodOnly ? schema.pick({ startDate: true, endDate: true }) : schema).safeParse(values)
  const fieldErrors: Partial<Record<RequiredField, string>> = {}
  if (!result.success) {
    for (const issue of result.error.issues) {
      const field = issue.path[0] as RequiredField
      fieldErrors[field] = t(`emergency_closure.error.${messages[field]}`)
    }
  }
  fields.forEach(field => setFieldError(field, fieldErrors[field]))
  timeValidationAttempted.value = true
  const timeField = startHour.value === null ? 'startHour' : endHour.value === null ? 'endHour' : 'startHour'
  const first = fieldErrors.startDate ? 'startDate' : fieldErrors.endDate ? 'endDate' : timeRangeError.value ? timeField : fields.find(field => fieldErrors[field])
  if (!first) return true
  notification.warn(first === 'startHour' || first === 'endHour' ? timeRangeError.value! : fieldErrors[first as RequiredField]!)
  void nextTick(() => formRoot.value?.querySelector<HTMLElement>(`[data-closure-field="${first}"]`)?.scrollIntoView({ behavior: 'smooth', block: 'center' }))
  return false
}

// 期間または時間帯が変わったときにテンプレート本文の __PERIOD__ を更新
watch([startDate, endDate, useTimeRange, startHour, endHour], () => {
  if (selectedTemplateIndex.value === null) return
  const tmpl = TEMPLATES.value[selectedTemplateIndex.value]
  if (!tmpl) return
  // 期間表記（__PERIOD__）を持たないテンプレート（カスタム＝本文が空）は再生成しない。
  // 再代入すると、利用者が入力した本文が期間変更で消える。
  if (!tmpl.body.includes('__PERIOD__')) return
  messageBody.value = tmpl.body.replace('__PERIOD__', periodText.value)
})

// --- オプション ---
const cancelReservations = ref(false)

// --- プレビュー ---
const previewLoading = ref(false)
const previewItems = ref<ClosurePreviewItem[]>([])
const previewDone = ref(false)
let previewRequest = 0

function previewSignature(): string {
  return JSON.stringify([props.teamId, startDate.value, endDate.value, useTimeRange.value, startHour.value, endHour.value])
}

async function loadPreview() {
  if (!validateRequired(true)) return
  const request = ++previewRequest
  const signature = previewSignature()
  previewLoading.value = true
  previewDone.value = false
  try {
    const res = await closureApi.previewClosure(
      props.teamId,
      startDate.value,
      endDate.value,
      useTimeRange.value ? toHHmm(startHour.value) : null,
      useTimeRange.value ? toHHmm(endHour.value) : null,
    )
    // バックエンドは ApiResponse でラップして
    // { data: { affectedReservations: [...], ... } } を返すため、ここで配列を取り出す
    if (!componentActive || request !== previewRequest || signature !== previewSignature()) return
    previewItems.value = res.data.affectedReservations
    previewDone.value = true
  }
  catch {
    if (componentActive && request === previewRequest && signature === previewSignature()) {
      notification.error(t('emergency_closure.error.preview_failed'))
    }
  }
  finally {
    if (request === previewRequest) previewLoading.value = false
  }
}

// --- 送信 ---
const sendLoading = ref(false)
const sendResult = ref<number | null>(null)
const showConfirm = ref(false)
const duplicateCheckLoading = ref(false)
const duplicatePeriod = ref(false)
let confirmedSignature: string | null = null
let confirmedTeam: string | null = null

// 照合中・確認後に入力やスコープが変わった場合、古い確認を送信に使わない。
watch(() => [props.teamId, requestSignature()], () => {
  showConfirm.value = false
  confirmedSignature = null
  confirmedTeam = null
})
/** BE の 400 fieldErrors（フィールド名 → メッセージ）。reason / subject の入力欄の下に表示する。 */
const sendFieldErrors = ref<Record<string, string>>({})
watch([reason, subject, messageBody], (values, previous) => {
  const names = ['reason', 'subject', 'messageBody'] as const
  sendFieldErrors.value = Object.fromEntries(Object.entries(sendFieldErrors.value).filter(([field]) => {
    const index = names.findIndex(name => name === field)
    return index < 0 || values[index] === previous[index]
  }))
}, { flush: 'sync' })

// --- 多重送信防止（Idempotency-Key）---
// 確認ダイアログを開いた時点で送信操作ごとのキーを発行する。失敗後に同じ内容で再送するときは同じキー、
// 入力内容が変わった・送信が成功したときは新しいキーに替える（BE は同キー同内容を同一送信として扱う）。
let idempotencyKey: string | null = null
let idempotencySignature = ''

function requestSignature(): string {
  return JSON.stringify([
    startDate.value,
    endDate.value,
    useTimeRange.value ? toHHmm(startHour.value) : null,
    useTimeRange.value ? toHHmm(endHour.value) : null,
    reason.value,
    subject.value,
    messageBody.value,
    cancelReservations.value,
  ])
}

function prepareIdempotencyKey() {
  const signature = requestSignature()
  if (idempotencyKey === null || idempotencySignature !== signature) {
    idempotencyKey = crypto.randomUUID()
    idempotencySignature = signature
  }
}

/** 内容相違の冪等性競合（BE: 409 / RESERVATION_055 CLOSURE_IDEMPOTENCY_KEY_REUSED。コード無しの 409 も同扱い）か。 */
function isIdempotencyConflict(error: unknown): boolean {
  const e = error as { statusCode?: number, status?: number, response?: { status?: number }, data?: { error?: { code?: string } } }
  const status = e?.statusCode ?? e?.status ?? e?.response?.status
  const code = e?.data?.error?.code ?? ''
  return code === 'RESERVATION_055' || (status === 409 && code === '')
}

/** HH:mm と HH:mm:00 だけを同値にする。非ゼロ秒は別期間のまま。 */
function normalizeClosureTime(value: string | null): string | null {
  return value?.replace(/^(\d{2}:\d{2}):00$/, '$1') ?? null
}

async function openConfirm() {
  if (!componentActive || sendLoading.value || duplicateCheckLoading.value || !canManageReservation.value) return
  showConfirm.value = false
  confirmedSignature = null
  if (!validateRequired()) return
  const team = props.teamId
  const signature = requestSignature()
  const period = {
    startDate: startDate.value,
    endDate: endDate.value,
    startTime: useTimeRange.value ? toHHmm(startHour.value) : null,
    endTime: useTimeRange.value ? toHHmm(endHour.value) : null,
  }
  duplicateCheckLoading.value = true
  try {
    // 初回表示のキャッシュではなく、確認を開くたびに同じ権限境界の最新履歴を読む。
    const res = await closureApi.listClosures(team)
    if (!componentActive || props.teamId !== team || requestSignature() !== signature || !canManageReservation.value) return
    duplicatePeriod.value = res.data.some(item => item.startDate === period.startDate
      && item.endDate === period.endDate
      && normalizeClosureTime(item.startTime) === period.startTime
      && normalizeClosureTime(item.endTime) === period.endTime)
    prepareIdempotencyKey()
    confirmedSignature = signature
    confirmedTeam = team
    showConfirm.value = true
  }
  catch {
    if (componentActive && props.teamId === team && requestSignature() === signature) {
      notification.error(t('emergency_closure.error.duplicate_check_failed'))
    }
  }
  finally {
    duplicateCheckLoading.value = false
  }
}

async function confirmSend() {
  // 連打対策: await より前に同期で判定する（ボタンの disabled 反映を待たない）
  if (!componentActive || sendLoading.value || !canManageReservation.value || !showConfirm.value
    || confirmedTeam !== props.teamId || confirmedSignature !== requestSignature()) return
  sendLoading.value = true
  // 確認済みの内容に対応するキーを必ず持つ
  prepareIdempotencyKey()
  const key = idempotencyKey!
  const sendTeam = props.teamId
  const sendSignature = requestSignature()
  let sendSucceeded = false
  sendResult.value = null
  sendFieldErrors.value = {}
  try {
    const res = await closureApi.sendClosure(sendTeam, {
      startDate: startDate.value,
      endDate: endDate.value,
      startTime: useTimeRange.value ? toHHmm(startHour.value) : null,
      endTime: useTimeRange.value ? toHHmm(endHour.value) : null,
      reason: reason.value,
      subject: subject.value,
      messageBody: messageBody.value,
      cancelReservations: cancelReservations.value,
    }, key)
    idempotencyKey = null // 成功したら次の送信は新しいキー
    if (!componentActive || props.teamId !== sendTeam) return
    sendResult.value = res.data.sentCount
    notification.success(t('emergency_closure.message.sent_count', { count: res.data.sentCount }))
    // 応答待ちに編集・チーム切替された入力を、古い送信の成功で消さない。
    if (props.teamId === sendTeam && requestSignature() === sendSignature) {
      // テンプレートの期間watchが本文を再生成しないよう、先に選択を解除する。
      selectedTemplateIndex.value = null
      startDate.value = ''
      endDate.value = ''
      useTimeRange.value = false
      startHour.value = null
      endHour.value = null
      reason.value = ''
      subject.value = ''
      messageBody.value = ''
      cancelReservations.value = false
      sendFieldErrors.value = {}
      ++previewRequest
      previewLoading.value = false
      previewItems.value = []
      previewDone.value = false
      duplicatePeriod.value = false
    }
    sendSucceeded = props.teamId === sendTeam
  }
  catch (error) {
    if (!componentActive || props.teamId !== sendTeam || requestSignature() !== sendSignature) return
    // 400 の fieldErrors があれば該当入力欄の下に出す。無ければ従来どおり汎用の失敗通知。
    sendFieldErrors.value = getFieldErrors(error)
    if (isIdempotencyConflict(error)) {
      notification.error(t('emergency_closure.error.idempotency_conflict'))
    }
    else if (Object.keys(sendFieldErrors.value).length === 0) {
      notification.error(t('emergency_closure.error.send_failed'))
    }
  }
  finally {
    sendLoading.value = false
    // 応答が返った後（成功・失敗とも）にダイアログを閉じる
    showConfirm.value = false
  }
  // 履歴の取得は送信（POST）とは独立。ここで失敗しても送信成功の表示は変えず、履歴側に失敗を出す。
  if (sendSucceeded) await loadHistory()
}

// --- 履歴 ---
const historyLoading = ref(false)
const historyItems = ref<ClosureHistoryItem[]>([])
const historyLoadError = ref(false)

async function loadHistory() {
  historyLoading.value = true
  historyLoadError.value = false
  try {
    const res = await closureApi.listClosures(props.teamId)
    historyItems.value = res.data
  }
  catch {
    // 空配列に潰さず、取得失敗として履歴セクションに表示する（「履歴なし」と区別する）。
    historyLoadError.value = true
  }
  finally {
    historyLoading.value = false
  }
}

// --- ステータス日本語変換 ---
function statusLabel(status: string): string {
  const key = `emergency_closure.reservation_status.${status}`
  const translated = t(key)
  return translated !== key ? translated : status
}

function statusSeverity(status: string): string {
  const map: Record<string, string> = {
    PENDING: 'warn',
    CONFIRMED: 'info',
    COMPLETED: 'success',
    CANCELLED: 'secondary',
    NO_SHOW: 'danger',
    REJECTED: 'danger',
  }
  return map[status] ?? 'secondary'
}

// --- 確認状況パネル（リアルタイム購読）---
// 展開中の臨時休業 1 件について useEmergencyClosureLive で確認状況を購読し、患者の確認に応じて
// 「1/3 → 2/3」を再読込なしで自動更新する。同時に展開できるのは 1 件のみ（expandedClosureId）。
// 旧実装のキャッシュバグ（`if (confirmationsMap[closureId]) return` で再取得もWS追従も止まる）を是正し、
// 展開のたびに当該 closure を購読し直す（再展開時も最新スナップショットを取得する）。
const expandedClosureId = ref<number | null>(null)
const confirmationsLoading = ref(false)

/** STOMP トピックに必要な数値 teamId（props.teamId は slug のため /me/teams で解決）。 */
const numericTeamId = ref<number | null>(null)
/** 確認状況リアルタイム購読 API への識別子（HTTP パスは slug/数値どちらでも可）。 */
const apiTeamRef = computed(() => props.teamId)

// 展開中の closure のライブ購読インスタンス（onUnmounted で確実に stop する）。
type ClosureLive = ReturnType<typeof useEmergencyClosureLive>
let activeLive: ClosureLive | null = null
const liveItems = ref<ClosureConfirmationItem[]>([])
const liveConfirmedCount = ref(0)
const liveTotalCount = ref(0)
const liveConnectionState = ref<EmergencyClosureConnectionState>('CONNECTING')

let stopWatchers: (() => void)[] = []

/** 展開中 closure の購読を停止し、ウォッチャ/状態をリセットする。 */
function teardownLive() {
  stopWatchers.forEach(unwatch => unwatch())
  stopWatchers = []
  if (activeLive) {
    activeLive.stop()
    activeLive = null
  }
  liveItems.value = []
  liveConfirmedCount.value = 0
  liveTotalCount.value = 0
}

function onOnline() {
  void activeLive?.resync()
}
function onOffline() {
  activeLive?.markOffline()
}

/** 指定 closure のリアルタイム購読を開始し、composable の状態を画面 ref へ橋渡しする。 */
async function startLive(closureId: number) {
  teardownLive()
  // 数値 teamId を解決（履歴行が持つ数値 teamId を優先・無ければ /me/teams で解決）。
  if (numericTeamId.value === null) {
    const fromHistory = historyItems.value.find(h => h.id === closureId)?.teamId ?? null
    numericTeamId.value = fromHistory ?? await closureApi.resolveTeamId(props.teamId)
  }
  const live = useEmergencyClosureLive({
    teamId: numericTeamId,
    apiTeamRef,
    closureId,
  })
  activeLive = live
  // composable の reactive 状態を画面 ref へ反映（onUnmounted で watch を停止）。
  stopWatchers.push(watch(live.items, v => { liveItems.value = v }, { immediate: true }))
  stopWatchers.push(watch(live.confirmedCount, v => { liveConfirmedCount.value = v }, { immediate: true }))
  stopWatchers.push(watch(live.totalCount, v => { liveTotalCount.value = v }, { immediate: true }))
  stopWatchers.push(watch(live.connectionState, v => { liveConnectionState.value = v }, { immediate: true }))
  confirmationsLoading.value = true
  try {
    await live.start()
  }
  finally {
    confirmationsLoading.value = false
  }
}

async function toggleConfirmations(closureId: number) {
  if (expandedClosureId.value === closureId) {
    // 折りたたみ: 購読を停止する。
    expandedClosureId.value = null
    teardownLive()
    return
  }
  expandedClosureId.value = closureId
  await startLive(closureId)
}

onMounted(() => {
  void loadPermissions()
  void loadHistory()
  window.addEventListener('online', onOnline)
  window.addEventListener('offline', onOffline)
})

onUnmounted(() => {
  componentActive = false
  closeConfirm()
  ++previewRequest
  window.removeEventListener('online', onOnline)
  window.removeEventListener('offline', onOffline)
  teardownLive()
})
</script>

<template>
  <div ref="formRoot" class="space-y-6">
    <!-- Section 1: 休業期間選択 -->
    <EmergencyClosurePeriodInput
      v-model:start-date="startDate"
      v-model:end-date="endDate"
      v-model:use-time-range="useTimeRange"
      v-model:start-hour="startHour"
      v-model:end-hour="endHour"
      :period-text="periodText"
      :time-range-error="timeRangeError"
      :field-errors="requiredErrors"
      :show-time-error="timeValidationAttempted"
      @set-today="setToday"
    />

    <!-- Section 2: テンプレート選択 -->
    <section class="rounded-lg border border-surface-200 p-4 dark:border-surface-700">
      <h3 class="mb-3 font-semibold text-surface-700 dark:text-surface-200">{{ $t('emergency_closure.section.template') }}</h3>
      <div class="flex flex-wrap gap-2">
        <Button
          v-for="(tmpl, idx) in TEMPLATES"
          :key="idx"
          :data-testid="`closure-template-${idx}`"
          :label="tmpl.label"
          size="small"
          :severity="selectedTemplateIndex === idx ? 'primary' : 'secondary'"
          :outlined="selectedTemplateIndex !== idx"
          @click="applyTemplate(idx)"
        />
      </div>
    </section>

    <!-- Section 3: メッセージ編集 -->
    <EmergencyClosureMessageEditor
      v-model:subject="subject"
      v-model:reason="reason"
      v-model:message-body="messageBody"
      :field-errors="{ ...sendFieldErrors, ...requiredErrors }"
    />

    <!-- Section 4: オプション -->
    <section class="rounded-lg border border-surface-200 p-4 dark:border-surface-700">
      <h3 class="mb-3 font-semibold text-surface-700 dark:text-surface-200">{{ $t('emergency_closure.section.options') }}</h3>
      <div class="flex items-center gap-2">
        <Checkbox v-model="cancelReservations" input-id="cancel-reservations" :binary="true" />
        <label for="cancel-reservations" class="cursor-pointer text-sm">
          {{ $t('emergency_closure.label.cancel_reservations') }}
        </label>
      </div>
      <p class="mt-1 text-xs text-surface-400">
        {{ $t('emergency_closure.hint.cancel_reservations') }}
      </p>
    </section>

    <!-- Section 5: プレビュー -->
    <EmergencyClosurePreview
      :loading="previewLoading"
      :done="previewDone"
      :items="previewItems"
      :format-preview-date-time="formatPreviewDateTime"
      :status-label="statusLabel"
      :status-severity="statusSeverity"
      @check="loadPreview"
    />

    <!-- Section 6: 送信 -->
    <section class="rounded-lg border border-surface-200 p-4 dark:border-surface-700">
      <h3 class="mb-3 font-semibold text-surface-700 dark:text-surface-200">{{ $t('emergency_closure.section.bulk_send') }}</h3>

      <div v-if="sendResult !== null" class="mb-3 rounded-md bg-green-50 px-4 py-3 text-sm text-green-700 dark:bg-green-900/20 dark:text-green-400">
        <i class="pi pi-check-circle mr-2" />
        {{ $t('emergency_closure.message.sent_count', { count: sendResult }) }}
      </div>

      <Button
        v-if="canManageReservation"
        :label="$t('emergency_closure.button.bulk_send')"
        icon="pi pi-send"
        severity="danger"
        :loading="sendLoading || duplicateCheckLoading"
        :disabled="sendLoading || duplicateCheckLoading"
        @click="openConfirm"
      />
    </section>

    <!-- 送信履歴（確認状況パネルはリアルタイム購読） -->
    <EmergencyClosureHistory
      :loading="historyLoading"
      :items="historyItems"
      :load-error="historyLoadError"
      :expanded-closure-id="expandedClosureId"
      :confirmations="liveItems"
      :confirmed-count="liveConfirmedCount"
      :total-count="liveTotalCount"
      :confirmations-loading="confirmationsLoading"
      :connection-state="liveConnectionState"
      @reload="loadHistory"
      @toggle-confirmations="toggleConfirmations"
    />

    <!-- 確認ダイアログ -->
    <EmergencyClosureConfirmDialog
      v-model:visible="showConfirm"
      :period-text="periodText"
      :subject="subject"
      :reason="reason"
      :cancel-reservations="cancelReservations"
      :sending="sendLoading"
      :duplicate-period="duplicatePeriod"
      @confirm="confirmSend"
    />
  </div>
</template>
