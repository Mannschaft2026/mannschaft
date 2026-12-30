<script setup lang="ts">
import { parseWallClockInTz } from '~/utils/wallClock'
import type {
  AvailabilityDefaultResponse,
  ShiftPreference,
  ShiftRequestResponse,
  ShiftScheduleResponse,
  ShiftSlotResponse,
} from '~/types/shift'
import { preferenceToI18nKey } from '~/utils/shiftPreference'
import { planShiftRequestWrites } from '~/utils/shiftRequestPlan'
import {
  buildInitialDraftState,
  isShiftRequestDraftDirty,
  parseShiftRequestWizardQuery,
  serializeShiftRequestDraftState,
  shiftRequestDraftKey,
  shiftRequestWizardQuery,
  type ShiftRequestDraftState,
  type ShiftRequestWizardTarget,
} from '~/utils/shiftRequestWizard'
import { isAcceptingShiftRequests } from '~/utils/shiftStatus'
import { filterShiftReadableTeams } from '~/utils/shiftTeamRole'
import { runWithRequestTimeout } from '~/utils/requestTimeout'
import { isScopeNotFound } from '~/utils/loadError'
import { formatNumericLocalDate } from '~/utils/localDate'

/**
 * F03.5 シフト希望提出フォームページ
 *
 * ADHD 配慮:
 * - 5色ラジオカードで視覚的に判別容易
 * - 一括設定ボタンで全スロットをまとめて設定
 * - note は折りたたみ（デフォルト非表示）
 * - 最小タップサイズ 44x44px 確保
 * - 送信前プレビューで件数サマリー表示
 *
 * 履歴と下書き（CMP-260905-1631）:
 * - 「チーム選択 → シフト表選択 → 希望入力 → 確認」の各段階を URL のクエリで表し、ブラウザ履歴に積む。
 *   ブラウザの戻る・進む、画面上部の戻る（router.back()）が同じ履歴をたどる。
 * - 未送信の希望・メモ・入力済み扱いの枠は、利用者・チーム・シフト表ごとの下書きとしてメモリーに持つ。
 *   前段へ戻って同じシフト表を開き直すと復元する。再読み込み・別タブでの復元は対象外。
 * - 未送信の変更が残っている間は画面に表示し、ページ離脱・再読み込みで警告する。
 */

definePageMeta({ middleware: 'auth' })

const { t, locale } = useI18n()
const { userTimezone, formatDate: formatIsoDate } = useDatetime()
const { error: showError, success: showSuccess } = useNotification()
const { listSchedules } = useShiftApi()
const { listSlots } = useShiftSlotApi()
const { listMyRequests, submitRequest, updateRequest } = useShiftRequestApi()
const { getAvailabilityDefaults } = useShiftAvailabilityDefaultApi()
const teamStore = useTeamStore()
const authStore = useAuthStore()
const route = useRoute()
const wizardNav = useShiftRequestWizardNavigation()

/**
 * 希望を出せるチーム＝自分が所属し、かつシフトを参照できるチーム（SUPPORTER / GUEST を除く）。
 * `GET /me/teams` は user_roles と memberships の和集合のため、そのまま出すと
 * 「選択肢に出るのに、選ぶとシフト表取得が 403」になる。除外できるのは role だけで分かる範囲に限る
 * （BE の判定より緩い方向にだけずれる残差がある。utils/shiftTeamRole 参照）。
 */
const submittableTeams = computed(() => filterShiftReadableTeams(teamStore.myTeams))

/** URL の teamId が、希望を出せないチーム（非所属・サポーター等）だったとき true。共通の「見つかりません」を出す。 */
const targetNotFound = ref(false)

const TEAM_FETCH_TIMEOUT_MS = 15_000
type TeamLoadStatus = 'idle' | 'loading' | 'success' | 'error' | 'timeout'
const teamLoadStatus = ref<TeamLoadStatus>('idle')
let teamLoadRequestId = 0

async function loadTeams() {
  const requestId = ++teamLoadRequestId
  teamLoadStatus.value = 'loading'

  const outcome = await runWithRequestTimeout(
    (signal) => teamStore.fetchMyTeamsWithResult({ signal }),
    TEAM_FETCH_TIMEOUT_MS,
  )
  if (requestId !== teamLoadRequestId) return

  if (outcome.status === 'timeout') {
    teamLoadStatus.value = 'timeout'
    return
  }
  if (outcome.status === 'error' || !outcome.value.ok) {
    teamLoadStatus.value = 'error'
    return
  }
  teamLoadStatus.value = 'success'
}

// ステップ: team-select → schedule-select → slot-fill → preview
type Step = ShiftRequestWizardTarget['step']
const step = ref<Step>('team-select')

// チーム選択
const selectedTeamId = ref<number | null>(null)
const loadedScheduleTeamId = ref<number | null>(null)

// スケジュール選択
const schedules = ref<ShiftScheduleResponse[]>([])
const selectedSchedule = ref<ShiftScheduleResponse | null>(null)
const schedulesLoading = ref(false)
const schedulesLoadFailed = ref(false)

// スロットの読み込み
const slotsLoading = ref(false)
const slotsLoadFailed = ref(false)

/**
 * 未入力スロットの既定値（CMP-260908-2118）。
 * 「触っていない日は休み希望」。出られる日は利用者が明示的に選ぶ運用。
 */
const UNTOUCHED_PREFERENCE: ShiftPreference = 'STRONG_REST'

/**
 * 1つのシフト表に対する下書き。読み込んだ枠・提出済み希望と、画面で編集中の入力を持つ。
 * baseline は「読み込み時（提出済みと照合した後）の状態」の直列化で、未送信の変更があるかの判定に使う。
 */
interface ShiftRequestDraft extends ShiftRequestDraftState {
  userId: number
  teamId: number
  scheduleId: number
  slots: ShiftSlotResponse[]
  existingRequests: ShiftRequestResponse[]
  /** touched にはメモだけの変更も含む。新規提出が競合したときは明示的に選んだ希望だけを残す。 */
  preferenceEdits: Set<number>
  defaultProfiles: AvailabilityDefaultResponse[]
  baseline: string
}

/** 下書き。キーは利用者・チーム・シフト表（shiftRequestDraftKey）。同じページを開いている間だけ保持する */
const drafts = reactive(new Map<string, ShiftRequestDraft>())
const activeDraftKey = ref<string | null>(null)
const activeDraft = computed(() => (activeDraftKey.value ? drafts.get(activeDraftKey.value) ?? null : null))
const currentUserId = computed(() => authStore.user?.id ?? null)

/** この枠の提出済み希望がシフト管理者の入力（「管理者入力」）か（CMP-261204-2259） */
function isSlotAdminInput(slotId: number): boolean {
  return activeDraft.value?.existingRequests.some((r) => r.slotId === slotId && r.inputSource === 'ADMIN') ?? false
}

const slots = computed<ShiftSlotResponse[]>(() => activeDraft.value?.slots ?? [])
const preferences = computed<Map<number, ShiftPreference>>(() => activeDraft.value?.preferences ?? new Map())
const notes = computed<Map<number, string>>(() => activeDraft.value?.notes ?? new Map())
const expandedNotes = ref<Set<number>>(new Set())

function ownDrafts(): ShiftRequestDraft[] {
  return [...drafts.values()].filter((d) => d.userId === currentUserId.value)
}
const activeDraftDirty = computed(() => (activeDraft.value ? isShiftRequestDraftDirty(activeDraft.value) : false))
/** 前段へ戻っても、どこかのシフト表に未送信の変更が残っていれば true（離脱警告の対象） */
const hasUnsavedDraft = computed(() => ownDrafts().some(isShiftRequestDraftDirty))

function teamHasUnsavedDraft(teamId: number): boolean {
  return ownDrafts().some((d) => d.teamId === teamId && isShiftRequestDraftDirty(d))
}
function scheduleHasUnsavedDraft(scheduleId: number): boolean {
  return ownDrafts().some(
    (d) => d.teamId === selectedTeamId.value && d.scheduleId === scheduleId && isShiftRequestDraftDirty(d),
  )
}

// ページ離脱・再読み込みの警告（同じページ内の段階移動では下書きが残るため警告しない）
useUnsavedChangesGuard(() => hasUnsavedDraft.value)

// 一括設定ダイアログ
const bulkDialogVisible = ref(false)

// --- 段階の移動（履歴） ----------------------------------------------------

/** 解決中の段階の世代。遅れて届いた古い応答で、新しい対象の画面・入力を置き換えないために使う */
let syncGeneration = 0
/**
 * 次の解決が画面内の操作（一覧から選ぶ・再試行など）によるものか。
 * URL 直指定（通知リンク・履歴の移動）の 403/404 は共通の「見つかりません」に畳み、
 * 画面内の操作で起きた取得失敗はエラー表示にする（#4918）。
 */
let navigatingInPage = false

function sameQuery(a: Record<string, unknown>, b: Record<string, string>): boolean {
  const keys = new Set([...Object.keys(a), ...Object.keys(b)])
  for (const key of keys) {
    if ((a[key] ?? undefined) !== (b[key] ?? undefined)) return false
  }
  return true
}

/**
 * @param mode push=利用者が次の段階へ進む（履歴に積む）／replace=自動選択・URL の正規化（履歴を増やさない）
 */
async function navigate(target: ShiftRequestWizardTarget, mode: 'push' | 'replace') {
  const query = shiftRequestWizardQuery(target)
  navigatingInPage = true
  if (sameQuery(route.query, query)) {
    await syncFromRoute()
    return
  }
  await wizardNav[mode](query)
}

function showTeamSelect() {
  step.value = 'team-select'
  selectedTeamId.value = null
  selectedSchedule.value = null
  activeDraftKey.value = null
  schedulesLoading.value = false
  slotsLoading.value = false
}

/** URL（履歴）の段階と対象を、本人の提出対象一覧と受付状態で確かめてから画面へ反映する */
async function syncFromRoute() {
  const generation = ++syncGeneration
  const actorId = currentUserId.value
  const isCurrent = () => generation === syncGeneration && actorId === currentUserId.value
  const fromUrl = !navigatingInPage
  navigatingInPage = false

  if (teamLoadStatus.value !== 'success') return
  targetNotFound.value = false
  schedulesLoadFailed.value = false
  slotsLoadFailed.value = false

  const target = parseShiftRequestWizardQuery(route.query)
  if (target.step === 'invalid') {
    // 不明な段階・ID の欠落では確認・送信へ進ませず、最初の段階に置き換える
    await navigate({ step: 'team-select' }, 'replace')
    return
  }
  if (target.step === 'team-select') {
    showTeamSelect()
    return
  }

  // URL の ID だけでは表示しない。本人の認可済みチーム・一覧に対象がある場合だけ進める。
  if (!submittableTeams.value.some((team) => team.id === target.teamId)) {
    // 非所属・サポーター等でも「存在しない」と同じ表示に畳む（所属や権限を示唆しない）
    targetNotFound.value = true
    return
  }
  selectedTeamId.value = target.teamId

  if (loadedScheduleTeamId.value !== target.teamId) {
    step.value = 'schedule-select'
    selectedSchedule.value = null
    activeDraftKey.value = null
    schedulesLoading.value = true
    try {
      const all = await listSchedules(target.teamId)
      if (!isCurrent()) return
      // 希望を受け付けているシフト表のみ表示（COLLECTING かつ requestDeadline 未経過）。
      // 判定はチームのシフト表一覧と共通の isAcceptingShiftRequests に寄せる（CMP-260908-2118）。
      schedules.value = all.filter(isAcceptingShiftRequests)
      loadedScheduleTeamId.value = target.teamId
    } catch (e) {
      if (!isCurrent()) return
      schedules.value = []
      loadedScheduleTeamId.value = null
      if (fromUrl && isScopeNotFound(e)) {
        targetNotFound.value = true
      } else {
        showError(t('shift.notification.errorLoad'))
        schedulesLoadFailed.value = true
      }
      return
    } finally {
      if (isCurrent()) schedulesLoading.value = false
    }
  }

  if (target.step === 'schedule-select') {
    step.value = 'schedule-select'
    selectedSchedule.value = null
    activeDraftKey.value = null
    slotsLoading.value = false
    return
  }

  // 受付状態は開くたびに今の時刻で確かめ直す（一覧を読んだ後に締切を過ぎることがある）
  const schedule = schedules.value.find((candidate) => candidate.id === target.scheduleId)
  if (!schedule || !isAcceptingShiftRequests(schedule)) {
    showError(t('shift.reminder.targetUnavailable'))
    await navigate({ step: 'schedule-select', teamId: target.teamId }, 'replace')
    return
  }
  const userId = currentUserId.value
  if (userId === null) return
  selectedSchedule.value = schedule

  const key = shiftRequestDraftKey(userId, target.teamId, schedule.id)
  if (!drafts.has(key)) {
    step.value = 'slot-fill'
    activeDraftKey.value = null
    slotsLoading.value = true
    try {
      const [fetchedSlots, myReqs, defaultProfiles] = await Promise.all([
        listSlots(schedule.id),
        listMyRequests(),
        getAvailabilityDefaults(target.teamId),
      ])
      if (!isCurrent()) return
      const existingRequests = myReqs.filter((r) => r.scheduleId === schedule.id)
      // 初期値: 既存希望 > デフォルトプロファイル > STRONG_REST（CMP-260908-2118）
      // 未入力の既定は「できれば休みたい（STRONG_REST）」。触っていない日に
      // 意図せずシフトへ入れられる事故を防ぐため、出られる日は利用者が明示的に選ぶ。
      // ABSOLUTE_REST ではないのは、人手が足りないときに依頼が来る余地を残すため。
      const state = buildInitialDraftState(fetchedSlots, existingRequests, defaultProfiles, UNTOUCHED_PREFERENCE)
      drafts.set(key, {
        userId,
        teamId: target.teamId,
        scheduleId: schedule.id,
        slots: fetchedSlots,
        existingRequests,
        preferenceEdits: new Set<number>(),
        defaultProfiles,
        ...state,
        baseline: serializeShiftRequestDraftState(fetchedSlots, state),
      })
    } catch (e) {
      if (!isCurrent()) return
      if (fromUrl && isScopeNotFound(e)) {
        targetNotFound.value = true
      } else {
        showError(t('shift.notification.errorLoad'))
        slotsLoadFailed.value = true
      }
      return
    } finally {
      if (isCurrent()) slotsLoading.value = false
    }
  }

  activeDraftKey.value = key
  if (target.step === 'preview' && (drafts.get(key)?.slots.length ?? 0) === 0) {
    // 枠が0件では確認へ進めない
    await navigate({ step: 'slot-fill', teamId: target.teamId, scheduleId: schedule.id }, 'replace')
    return
  }
  step.value = target.step
}

/** チーム一覧を読めたら、URL の段階を開く。チームが1つで URL に対象が無いときは自動選択する（履歴は置き換え） */
async function openAfterTeamsLoaded() {
  if (teamLoadStatus.value !== 'success') return
  const target = parseShiftRequestWizardQuery(route.query)
  if (target.step === 'team-select' && submittableTeams.value.length === 1) {
    await navigate({ step: 'schedule-select', teamId: submittableTeams.value[0]!.id }, 'replace')
    return
  }
  await syncFromRoute()
}

/** チーム一覧の再取得に成功したら、URL で指定された対象も開き直す（初回読み込みと同じ流れ）。 */
async function retryLoadTeams() {
  await loadTeams()
  await openAfterTeamsLoaded()
}

/** シフト表一覧・枠の読み込み失敗からの再試行 */
async function retryLoadTarget() {
  navigatingInPage = true
  await syncFromRoute()
}

function selectTeam(teamId: number) {
  void navigate({ step: 'schedule-select', teamId }, 'push')
}

function selectSchedule(schedule: ShiftScheduleResponse) {
  if (selectedTeamId.value === null) return
  void navigate({ step: 'slot-fill', teamId: selectedTeamId.value, scheduleId: schedule.id }, 'push')
}

function goPreview() {
  const draft = activeDraft.value
  if (!draft || draft.slots.length === 0) return
  void navigate({ step: 'preview', teamId: draft.teamId, scheduleId: draft.scheduleId }, 'push')
}

// --- 入力 ------------------------------------------------------------------

function toggleNote(slotId: number) {
  const next = new Set(expandedNotes.value)
  if (next.has(slotId)) {
    next.delete(slotId)
  } else {
    next.add(slotId)
  }
  expandedNotes.value = next
}

function setPreference(slotId: number, pref: ShiftPreference) {
  const draft = activeDraft.value
  if (!draft) return
  draft.preferences.set(slotId, pref)
  draft.preferenceEdits.add(slotId)
  draft.touched.add(slotId)
}

function setNote(slotId: number, note: string) {
  const draft = activeDraft.value
  if (!draft) return
  draft.notes.set(slotId, note)
  draft.touched.add(slotId)
}

function applyBulk(payload: {
  preference: ShiftPreference
  target: 'all' | 'weekday' | 'weekend'
}) {
  const draft = activeDraft.value
  if (!draft) return
  for (const slot of draft.slots) {
    const dow = new Date(slot.time.slotDate).getDay()
    const isWeekend = dow === 0 || dow === 6
    const applies = payload.target === 'all'
      || (payload.target === 'weekday' && !isWeekend)
      || (payload.target === 'weekend' && isWeekend)
    if (!applies) continue
    setPreference(slot.id, payload.preference)
  }
}

// --- 送信前確認モーダル（CMP-260908-2118）---------------------------------
const confirmDialogVisible = ref(false)

/** 日付ごとに「入力済み / 既定から自動入力 / 未入力」の 3 区分へ分類する */
const submitSummary = computed(() => {
  const filled: string[] = []
  const defaultApplied: string[] = []
  const untouched: string[] = []
  const draft = activeDraft.value
  if (!draft) return { filled, defaultApplied, untouched }
  const byDate = new Map<string, ShiftSlotResponse[]>()
  for (const slot of draft.slots) {
    if (!byDate.has(slot.time.slotDate)) byDate.set(slot.time.slotDate, [])
    byDate.get(slot.time.slotDate)!.push(slot)
  }
  for (const date of [...byDate.keys()].sort()) {
    const dateSlots = byDate.get(date) ?? []
    if (dateSlots.some((s) => draft.touched.has(s.id))) {
      filled.push(date)
    } else if (dateSlots.some((s) => draft.defaultApplied.has(s.id))) {
      defaultApplied.push(date)
    } else {
      untouched.push(date)
    }
  }
  return { filled, defaultApplied, untouched }
})

function openSubmitConfirm() {
  confirmDialogVisible.value = true
}

async function confirmAndSubmit() {
  confirmDialogVisible.value = false
  await submitAll()
}

// プレビュー用カウント
const previewCounts = computed((): Record<ShiftPreference, number> => {
  const counts: Record<ShiftPreference, number> = {
    PREFERRED: 0,
    AVAILABLE: 0,
    WEAK_REST: 0,
    STRONG_REST: 0,
    ABSOLUTE_REST: 0,
  }
  for (const pref of preferences.value.values()) {
    counts[pref]++
  }
  return counts
})

// --- 送信 ------------------------------------------------------------------

/** 送信中の下書きのキー。送信中に別の対象へ移っても、結果は送信した下書きにだけ反映する */
const submittingKeys = reactive(new Set<string>())
const submitting = computed(() => activeDraftKey.value !== null && submittingKeys.has(activeDraftKey.value))

/** 送信の応答（提出済みになった希望）を下書きの提出済み一覧へ取り込む */
function mergeSubmitted(draft: ShiftRequestDraft, submitted: ShiftRequestResponse[]) {
  for (const result of submitted) {
    const index = draft.existingRequests.findIndex((r) => r.id === result.id || (r.slotId !== null && r.slotId === result.slotId))
    if (index >= 0) draft.existingRequests.splice(index, 1, result)
    else draft.existingRequests.push(result)
  }
}

async function submitAll() {
  const key = activeDraftKey.value
  const draft = activeDraft.value
  const schedule = selectedSchedule.value
  if (!key || !draft || !schedule || submittingKeys.has(key)) return
  if (draft.slots.length === 0) return
  // 入力途中に受付が終わった場合は送らない（締切ちょうどから受付外。isAcceptingShiftRequests は今の時刻で判定する）
  if (!isAcceptingShiftRequests(schedule)) {
    showError(t('shift.reminder.targetUnavailable'))
    return
  }

  const submittedState = serializeShiftRequestDraftState(draft.slots, draft)
  submittingKeys.add(key)
  try {
    // 変更のない既存希望は送信しない（CMP-261120-1051）
    const plan = planShiftRequestWrites({
      scheduleId: draft.scheduleId,
      slots: draft.slots,
      existingRequests: draft.existingRequests,
      preferences: draft.preferences,
      notes: draft.notes,
      untouchedPreference: UNTOUCHED_PREFERENCE,
    })
    // 一部が失敗しても、すべての結果を確かめてから判断する
    const results = await Promise.allSettled([
      ...plan.updates.map((u) => updateRequest(u.requestId, u.payload)),
      ...plan.creates.map((c) => submitRequest(c)),
    ])
    const submitted = results.flatMap((r) => (r.status === 'fulfilled' ? [r.value] : []))
    const failedCount = results.length - submitted.length

    if (failedCount === 0) {
      // 切替後の利用者や新しい下書きには古い送信結果を反映しない。
      if (drafts.get(key) !== draft || currentUserId.value !== draft.userId) return
      showSuccess(t('shift.notification.submitSuccess'))
      if (serializeShiftRequestDraftState(draft.slots, draft) !== submittedState) {
        // 送信中の再編集は残し、成功した希望を次回更新の基準にする。
        mergeSubmitted(draft, submitted)
        for (const result of submitted) {
          if (result.slotId !== null) draft.touched.add(result.slotId)
        }
        draft.baseline = serializeShiftRequestDraftState(
          draft.slots,
          buildInitialDraftState(draft.slots, draft.existingRequests, draft.defaultProfiles, UNTOUCHED_PREFERENCE),
        )
      } else {
        drafts.delete(key)
        if (activeDraftKey.value === key) {
          activeDraftKey.value = null
          await navigate({ step: 'schedule-select', teamId: draft.teamId }, 'replace')
        }
      }
      return
    }

    // 一部（または全部）失敗: 入力は残したまま、提出済みと照合して未完了分だけを再送できる状態にする
    if (drafts.get(key) !== draft || currentUserId.value !== draft.userId) return
    mergeSubmitted(draft, submitted)
    try {
      const latest = await listMyRequests()
      if (drafts.get(key) !== draft || currentUserId.value !== draft.userId) return
      // 比較基準だけを更新すると、別端末で変わった未編集の値を再試行で上書きしてしまう。
      // 希望とメモを別々に照合し、失敗分や送信中に編集した項目は手元の入力を残す。
      const previousBySlot = new Map(draft.existingRequests.map((r) => [r.slotId, r]))
      draft.existingRequests = latest.filter((r) => r.scheduleId === draft.scheduleId)
      for (const { slotId, preference, note } of draft.existingRequests) {
        if (slotId === null) continue
        const previous = previousBySlot.get(slotId)
        const preferenceEdited = previous
          ? draft.preferences.get(slotId) !== previous.preference
          : draft.preferenceEdits.has(slotId)
        if (!preferenceEdited) draft.preferences.set(slotId, preference)
        if ((draft.notes.get(slotId) ?? '') === (previous?.note ?? '')) {
          if (note) draft.notes.set(slotId, note)
          else draft.notes.delete(slotId)
        }
      }
    } catch {
      // 失敗の通知は下で出す。照合は送信の応答で得た結果だけで行う（応答の無かった分は次の送信で再送する）
    }
    if (drafts.get(key) !== draft || currentUserId.value !== draft.userId) return
    for (const r of draft.existingRequests) {
      if (r.slotId !== null) draft.touched.add(r.slotId)
    }
    draft.baseline = serializeShiftRequestDraftState(
      draft.slots,
      buildInitialDraftState(draft.slots, draft.existingRequests, draft.defaultProfiles, UNTOUCHED_PREFERENCE),
    )
    showError(
      submitted.length === 0
        ? t('shift.notification.errorSubmit')
        : t('shift.notification.errorSubmitPartial', { failed: failedCount, total: results.length }),
    )
  } finally {
    submittingKeys.delete(key)
  }
}

// スロットを日付でグループ化
const slotsByDate = computed(() => {
  const map = new Map<string, ShiftSlotResponse[]>()
  for (const slot of slots.value) {
    if (!map.has(slot.time.slotDate)) map.set(slot.time.slotDate, [])
    map.get(slot.time.slotDate)!.push(slot)
  }
  return map
})

const sortedDates = computed(() => [...slotsByDate.value.keys()].sort())

function formatDate(dateStr: string): string {
  return parseWallClockInTz(dateStr, userTimezone.value).format('M/D (ddd)')
}

function formatTime(timeStr: string): string {
  return timeStr.substring(0, 5)
}

onMounted(async () => {
  await loadTeams()
  await openAfterTeamsLoaded()
})

// 段階の移動（画面内の操作・ブラウザの戻る/進む・通知リンク）はクエリの変化として届く
watch(
  () => [route.query.step, route.query.teamId, route.query.scheduleId].map((v) => String(v ?? '')).join('|'),
  () => {
    void syncFromRoute()
  },
)

// アカウントが切り替わったら、前の利用者の下書き・一覧を捨てて読み直す
watch(currentUserId, async (next, prev) => {
  if (next === prev) return
  ++syncGeneration
  drafts.clear()
  showTeamSelect()
  loadedScheduleTeamId.value = null
  schedules.value = []
  await loadTeams()
  if (currentUserId.value !== next) return
  await syncFromRoute()
}, { flush: 'sync' })
</script>

<template>
  <div class="mx-auto max-w-3xl" data-testid="shift-request-step" :data-step="step">
    <!-- 戻るは画面上部の1つだけ（router.back()）。ブラウザの戻ると同じ履歴をたどる -->
    <PageHeader :title="t('shift.page.submitRequest')" />

    <!-- ステップ 1: チーム選択 -->
    <!-- URL 直打ちの teamId が希望を出せないチーム（非所属・サポーター等）のときは、共通の「見つかりません」だけを出す -->
    <ScopeNotFound v-if="targetNotFound" />

    <template v-else-if="step === 'team-select'">
      <PageLoading v-if="teamLoadStatus === 'loading'" size="40px" />
      <div
        v-else-if="teamLoadStatus === 'error' || teamLoadStatus === 'timeout'"
        class="flex flex-col items-center gap-3"
        role="alert"
      >
        <Message severity="error" :closable="false">
          {{
            teamLoadStatus === 'timeout' ? t('shift.teamLoad.timeout') : t('shift.teamLoad.error')
          }}
        </Message>
        <Button
          icon="pi pi-refresh"
          :label="t('shift.teamLoad.retry')"
          outlined
          @click="retryLoadTeams"
        />
      </div>
      <div v-else class="flex flex-col gap-3">
        <DashboardEmptyState
          v-if="submittableTeams.length === 0"
          icon="pi-users"
          :message="t('shift.empty.noSchedules')"
        />
        <SectionCard
          v-for="team in submittableTeams"
          :key="team.id"
          class="cursor-pointer transition-shadow hover:shadow-md"
          @click="selectTeam(team.id)"
        >
          <div class="flex items-center gap-3">
            <img
              v-if="team.iconUrl"
              :src="team.iconUrl"
              class="h-10 w-10 rounded-full object-cover"
              alt=""
            >
            <div
              v-else
              class="flex h-10 w-10 items-center justify-center rounded-full bg-surface-200 text-sm font-bold text-surface-600"
            >
              {{ team.name.charAt(0) }}
            </div>
            <div class="min-w-0 flex-1">
              <p class="text-sm font-semibold text-surface-800">{{ team.name }}</p>
              <p v-if="team.nickname1" class="text-xs text-surface-500">{{ team.nickname1 }}</p>
            </div>
            <span
              v-if="teamHasUnsavedDraft(team.id)"
              class="shrink-0 rounded-full bg-amber-100 px-2 py-0.5 text-xs font-medium text-amber-800"
              data-testid="shift-request-unsaved-badge"
            >
              {{ t('shift.requestWizard.unsavedBadge') }}
            </span>
          </div>
        </SectionCard>
      </div>
    </template>

    <!-- ステップ 2: スケジュール選択 -->
    <template v-else-if="step === 'schedule-select'">
      <PageLoading v-if="schedulesLoading" size="40px" />
      <div
        v-else-if="schedulesLoadFailed"
        class="flex flex-col items-center gap-3"
        role="alert"
        data-testid="shift-request-load-error"
      >
        <Message severity="error" :closable="false">{{ t('shift.requestWizard.loadFailed') }}</Message>
        <Button icon="pi pi-refresh" :label="t('shift.teamLoad.retry')" outlined @click="retryLoadTarget" />
      </div>
      <template v-else>
        <DashboardEmptyState
          v-if="schedules.length === 0"
          icon="pi-calendar"
          :message="t('shift.empty.noSchedules')"
        />
        <div v-else class="flex flex-col gap-3">
          <SectionCard
            v-for="schedule in schedules"
            :key="schedule.id"
            class="cursor-pointer transition-shadow hover:shadow-md"
            @click="selectSchedule(schedule)"
          >
            <div class="flex items-start justify-between gap-2">
              <div class="min-w-0 flex-1">
                <h3 class="truncate text-sm font-semibold text-surface-800">
                  {{ schedule.content.title }}
                </h3>
                <p class="mt-1 text-xs text-surface-500">
                  {{ formatNumericLocalDate(schedule.period.startDate, locale) }} 〜 {{ formatNumericLocalDate(schedule.period.endDate, locale) }}
                </p>
                <p v-if="schedule.period.requestDeadline" class="mt-0.5 text-xs text-surface-400">
                  {{ t('shift.field.deadline') }}: {{ formatIsoDate(schedule.period.requestDeadline) }}
                </p>
              </div>
              <div class="flex shrink-0 flex-col items-end gap-1">
                <span
                  class="rounded-full bg-blue-100 px-2 py-0.5 text-xs font-medium text-blue-700"
                >
                  {{ t('shift.status.collecting') }}
                </span>
                <span
                  v-if="scheduleHasUnsavedDraft(schedule.id)"
                  class="rounded-full bg-amber-100 px-2 py-0.5 text-xs font-medium text-amber-800"
                  data-testid="shift-request-unsaved-badge"
                >
                  {{ t('shift.requestWizard.unsavedBadge') }}
                </span>
              </div>
            </div>
          </SectionCard>
        </div>
      </template>
    </template>

    <!-- ステップ 3: スロットごとに希望入力 -->
    <template v-else-if="step === 'slot-fill'">
      <SectionCard
        v-if="selectedSchedule"
        class="mb-4"
      >
        <h3 class="text-sm font-semibold text-surface-800">{{ selectedSchedule.content.title }}</h3>
        <p class="mt-0.5 text-xs text-surface-500">
          {{ formatNumericLocalDate(selectedSchedule.period.startDate, locale) }} 〜 {{ formatNumericLocalDate(selectedSchedule.period.endDate, locale) }}
        </p>
      </SectionCard>

      <PageLoading v-if="slotsLoading" size="40px" />

      <div
        v-else-if="slotsLoadFailed"
        class="flex flex-col items-center gap-3"
        role="alert"
        data-testid="shift-request-load-error"
      >
        <Message severity="error" :closable="false">{{ t('shift.requestWizard.loadFailed') }}</Message>
        <Button icon="pi pi-refresh" :label="t('shift.teamLoad.retry')" outlined @click="retryLoadTarget" />
      </div>

      <template v-else-if="activeDraft">
        <div v-if="activeDraftDirty" class="mb-4" data-testid="shift-request-unsaved-notice">
          <Message severity="warn" :closable="false">{{ t('shift.requestWizard.unsavedNotice') }}</Message>
        </div>

        <div class="mb-4 flex justify-end">
          <Button
            :label="t('shift.bulkSet.title')"
            icon="pi pi-sliders-h"
            outlined
            size="small"
            :disabled="slots.length === 0"
            @click="bulkDialogVisible = true"
          />
        </div>

        <DashboardEmptyState
          v-if="slots.length === 0"
          icon="pi-calendar"
          :message="t('shift.requestWizard.noSlots')"
        />

        <div class="flex flex-col gap-4">
          <SectionCard
            v-for="date in sortedDates"
            :key="date"
          >
            <h4 class="mb-3 text-sm font-semibold text-surface-700">{{ formatDate(date) }}</h4>
            <div class="flex flex-col gap-4">
              <div
                v-for="slot in slotsByDate.get(date)"
                :key="slot.id"
                class="rounded-lg border border-surface-100 bg-surface-50 p-3"
              >
                <!-- 時刻・ポジション -->
                <div class="mb-2 flex flex-wrap items-center gap-2">
                  <span class="text-xs font-medium text-surface-600">
                    {{ formatTime(slot.time.startTime) }}–{{ formatTime(slot.time.endTime) }}
                  </span>
                  <span
                    v-if="slot.position.positionName"
                    class="rounded bg-surface-200 px-1.5 py-0.5 text-xs text-surface-600"
                  >
                    {{ slot.position.positionName }}
                  </span>
                  <span
                    v-if="isSlotAdminInput(slot.id)"
                    class="inline-flex items-center gap-1 rounded bg-amber-100 px-1.5 py-0.5 text-xs text-amber-800"
                    :data-testid="`shift-request-admin-input-${slot.id}`"
                  >
                    <i class="pi pi-user-edit text-xs" />
                    {{ t('shift.requestWizard.adminInput') }}
                  </span>
                </div>

                <!-- 5段階ラジオカード -->
                <ShiftPreferenceRadioCard
                  :model-value="preferences.get(slot.id) ?? UNTOUCHED_PREFERENCE"
                  @update:model-value="setPreference(slot.id, $event)"
                />

                <!-- note 折りたたみ -->
                <div class="mt-2">
                  <button
                    type="button"
                    class="flex min-h-[44px] items-center gap-1 text-xs text-surface-400 hover:text-surface-600"
                    data-testid="shift-request-note-toggle"
                    @click="toggleNote(slot.id)"
                  >
                    <i
                      :class="
                        expandedNotes.has(slot.id) ? 'pi pi-chevron-up' : 'pi pi-chevron-down'
                      "
                    />
                    {{ t('shift.field.preferenceNote') }}
                  </button>
                  <Transition name="slide-down">
                    <div v-if="expandedNotes.has(slot.id)" class="mt-2">
                      <InputText
                        :value="notes.get(slot.id) ?? ''"
                        :placeholder="t('shift.field.preferenceNote')"
                        class="w-full text-sm"
                        @input="setNote(slot.id, ($event.target as HTMLInputElement).value)"
                      />
                    </div>
                  </Transition>
                </div>
              </div>
            </div>
          </SectionCard>
        </div>

        <!-- 次へボタン -->
        <div class="mt-6 flex justify-end">
          <Button
            :label="t('shift.preview.title')"
            icon="pi pi-arrow-right"
            icon-pos="right"
            :disabled="slots.length === 0"
            data-testid="shift-request-to-preview"
            @click="goPreview"
          />
        </div>
      </template>
    </template>

    <!-- ステップ 4: プレビュー -->
    <template v-else-if="step === 'preview' && activeDraft">
      <div v-if="activeDraftDirty" class="mb-4" data-testid="shift-request-unsaved-notice">
        <Message severity="warn" :closable="false">{{ t('shift.requestWizard.unsavedNotice') }}</Message>
      </div>

      <SectionCard>
        <h3 class="mb-3 text-sm font-semibold text-surface-700">{{ t('shift.preview.title') }}</h3>
        <div class="flex flex-col gap-2">
          <div
            v-for="pref in (['PREFERRED', 'AVAILABLE', 'WEAK_REST', 'STRONG_REST', 'ABSOLUTE_REST'] as ShiftPreference[])"
            :key="pref"
            class="flex items-center justify-between text-sm"
          >
            <span>{{ t(preferenceToI18nKey(pref)) }}</span>
            <span class="font-semibold text-surface-700">{{ previewCounts[pref] }}</span>
          </div>
          <div
            class="mt-2 flex items-center justify-between border-t border-surface-200 pt-2 text-sm font-semibold"
          >
            <span>{{ t('shift.preview.totalLabel') }}</span>
            <span>{{ slots.length }}</span>
          </div>
        </div>
      </SectionCard>

      <div class="mt-6 flex justify-end gap-2">
        <Button
          :label="t('shift.action.submit')"
          :loading="submitting"
          :disabled="slots.length === 0"
          data-testid="shift-request-submit"
          @click="openSubmitConfirm"
        />
      </div>
    </template>

    <!-- 一括設定ダイアログ -->
    <ShiftPreferenceBulkSetDialog v-model:visible="bulkDialogVisible" @apply="applyBulk" />

    <!-- 送信前確認モーダル（CMP-260908-2118） -->
    <Dialog
      v-model:visible="confirmDialogVisible"
      :header="t('shift.submitConfirm.title')"
      :style="{ width: '440px' }"
      modal
    >
      <div class="flex flex-col gap-3 text-sm">
        <div class="flex items-center justify-between">
          <span>{{ t('shift.submitConfirm.filledLabel') }}</span>
          <span class="font-semibold" data-testid="shift-request-filled-count">
            {{ t('shift.submitConfirm.dayCount', { count: submitSummary.filled.length }) }}
          </span>
        </div>
        <div
          v-if="submitSummary.defaultApplied.length > 0"
          class="flex items-center justify-between"
        >
          <span>{{ t('shift.submitConfirm.defaultAppliedLabel') }}</span>
          <span class="font-semibold">
            {{ t('shift.submitConfirm.dayCount', { count: submitSummary.defaultApplied.length }) }}
          </span>
        </div>
        <div class="flex items-center justify-between">
          <span>{{ t('shift.submitConfirm.untouchedLabel') }}</span>
          <span class="font-semibold">
            {{ t('shift.submitConfirm.dayCount', { count: submitSummary.untouched.length }) }}
          </span>
        </div>

        <div
          v-if="submitSummary.untouched.length > 0"
          class="rounded-lg bg-surface-100 p-3 text-xs text-surface-600 dark:bg-surface-800 dark:text-surface-300"
        >
          <p>{{ t('shift.submitConfirm.untouchedNotice') }}</p>
          <p class="mt-1">{{ submitSummary.untouched.map(formatDate).join('、') }}</p>
        </div>
      </div>
      <template #footer>
        <Button
          :label="t('shift.submitConfirm.back')"
          text
          severity="secondary"
          @click="confirmDialogVisible = false"
        />
        <Button
          :label="t('shift.submitConfirm.submit')"
          :loading="submitting"
          data-testid="shift-request-confirm-submit"
          @click="confirmAndSubmit"
        />
      </template>
    </Dialog>
  </div>
</template>

<style scoped>
.slide-down-enter-active,
.slide-down-leave-active {
  transition:
    max-height 0.2s ease,
    opacity 0.2s ease;
  overflow: hidden;
  max-height: 80px;
}
.slide-down-enter-from,
.slide-down-leave-to {
  max-height: 0;
  opacity: 0;
}
</style>
