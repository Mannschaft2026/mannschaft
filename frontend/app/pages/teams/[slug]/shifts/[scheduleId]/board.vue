<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div class="flex flex-col h-screen overflow-hidden">
        <!-- ヘッダー。見出し・ステータス・ボタン群は PageHeader に寄せ、狭い幅では折り返す -->
        <div class="flex-shrink-0 border-b border-surface-200 bg-white px-4 pt-2 pb-3" data-testid="shift-board-header">
          <PageHeader
            size="sm"
            :title="$t('shift.board.title')"
            :subtitle="schedule?.content.title"
            :back-to="`/teams/${teamSlug}/shifts`"
            :back-label="$t('shift.board.backToList')"
            class="!mb-0"
          >
            <ShiftStatusBadge v-if="schedule" :status="schedule.status.status" />
          </PageHeader>

          <!-- 操作群はシフト表が取得できたときだけ出す（取得失敗時に死んだ導線を残さない）。
               PageHeader の actions 欄に入れると md 以上で見出しが押し潰されて縦書き状に折れるため、
               見出しの下の折り返す行に置く。 -->
          <div v-if="schedule" class="mt-2 flex flex-wrap items-center gap-2" data-testid="shift-board-actions">
            <!-- PDF エクスポートボタン（SUPPORTER は非表示。管理者の形以外は公開済みのシフト表だけ） -->
            <ShiftPdfExportButton
              v-if="canExportPdf"
              :schedule-id="scheduleId"
            />

            <!-- 変更依頼ページへのリンク -->
            <NuxtLink :to="`/teams/${teamSlug}/shifts/${scheduleId}/change-requests`">
              <Button
                :label="$t('shift.changeRequest.title')"
                icon="pi pi-list"
                severity="secondary"
                outlined
                size="small"
              />
            </NuxtLink>

            <!-- md 未満では未割当プールを常時表示せず、このボタンで開く（DnD は md 以上のみ） -->
            <Button
              v-if="canAssign"
              :label="$t('shift.board.memberPool')"
              icon="pi pi-users"
              severity="secondary"
              outlined
              size="small"
              class="md:hidden"
              data-testid="member-pool-open"
              @click="memberDrawerVisible = true"
            />

            <!-- 自動割当は割当権限のある人専用（BE が per-scope 認可で 403 を返す）。
                 フラグ FEATURE_SHIFT_AUTO_ASSIGN_ENABLED が OFF のときは
                 DOM から消さず disabled ＋ 理由ツールチップで「停止中」と示す
                 （docs/features/F03.5_shift/06_manual_authoring.md §11.1.2-4）。 -->
            <span
              v-if="canAssign"
              v-tooltip.bottom="autoAssignEnabled ? '' : t('shift.autoAssign.disabledReason')"
              :title="autoAssignEnabled ? '' : t('shift.autoAssign.disabledReason')"
              :data-testid="autoAssignEnabled ? undefined : 'auto-assign-disabled-reason'"
              class="flex flex-wrap items-center gap-2"
            >
              <Tag
                v-if="!autoAssignEnabled"
                :value="t('shift.autoAssign.disabledBadge')"
                severity="secondary"
                class="text-xs"
                data-testid="auto-assign-disabled-badge"
              />
              <Button
                :label="$t('shift.autoAssign.history')"
                icon="pi pi-history"
                severity="secondary"
                outlined
                size="small"
                :disabled="!autoAssignEnabled"
                data-testid="auto-assign-history-button"
                @click="historyVisible = true"
              />
              <Button
                :label="$t('shift.autoAssign.button')"
                icon="pi pi-bolt"
                size="small"
                :disabled="!autoAssignEnabled || autoAssignBusy"
                data-testid="auto-assign-button"
                @click="autoAssignVisible = true"
              />
            </span>
          </div>
        </div>

        <!-- MANAGE_SHIFTS 無しの副管理者には、割当などを操作できない理由を示す（他のシフト画面と同じ案内）。
             シフト表の取得中・取得失敗のときは操作対象が無いので出さない -->
        <ShiftManageNotice v-if="isDeputyWithoutManage && !scheduleLoading && scheduleError === undefined" variant="deputy" class="mx-4 mt-2 flex-shrink-0" />

        <!-- 労基法34条の休憩不足（CMP-260909-2155）。警告のみで、保存・公開は止めない。
             判定は BE。管理者の形で閲覧できる人だけに出す（BE も同じ範囲に限る） -->
        <ShiftBreakWarningPanel
          v-if="breakWarningsEnabled && !scheduleLoading && scheduleError === undefined"
          :warnings="breakWarnings"
          :member-map="memberMap"
          :error="breakWarningsError"
          class="mx-4 mt-2 flex-shrink-0"
          @retry="reloadBreakWarnings"
        />

        <!-- シフト表の取得中 -->
        <PageLoading v-if="scheduleLoading" />

        <!-- シフト表の取得失敗。403/404 は所属外へ実在を示唆しないよう同じ表示に畳む -->
        <div
          v-else-if="scheduleError !== undefined"
          class="flex flex-col items-center gap-2 px-4"
          data-testid="shift-board-load-error"
        >
          <DashboardErrorState
            :error="scheduleError"
            :kind="scheduleErrorKind"
            @retry="initialize"
          />
        </div>

        <SectionCard v-if="canAssign && !scheduleLoading && scheduleError === undefined && schedule" class="mx-4 my-2 max-h-[40vh] min-h-0 flex-shrink-0 overflow-auto !p-3">
          <template #header>
            <div class="flex min-w-0 flex-wrap items-center gap-2">
              <h2 class="font-semibold">{{ t('shift.authoring.title') }}</h2>
              <label for="candidate-date">{{ t('shift.authoring.date') }}</label>
              <select id="candidate-date" v-model="candidateDate" data-testid="candidate-date" class="field-bordered min-h-11 max-w-full rounded bg-surface-0 px-2 dark:bg-surface-800">
                <option v-for="date in candidateDates" :key="date" :value="date">{{ formatCalendarDay(date) }}</option>
              </select>
            </div>
            <p class="mt-2 text-xs text-surface-500">{{ t('shift.authoring.guide') }}</p>
          </template>
          <ShiftAuthoringCandidatePanel :candidates="authoringCandidates" :loading="candidatesLoading" :error="candidatesError" @retry="reloadCandidates" />
        </SectionCard>

        <!-- メインコンテンツ -->
        <div v-if="!scheduleLoading && scheduleError === undefined" class="flex min-h-0 flex-1 overflow-hidden">
          <!-- シフトボード -->
          <div class="min-w-0 flex-1 overflow-hidden">
            <ShiftBoardMatrix
              :slots="slots"
              :positions="positions"
              :local-assignments="localAssignments"
              :member-map="memberMap"
              :pending-run="pendingRun"
              :auto-assign-busy="autoAssignBusy"
              :can-assign="canAssign"
              :busy-slot-ids="busySlotIds"
              :break-warnings="breakWarnings"
              @drop-user="onDropUser"
              @remove-user="onRemoveUser"
              @add-user="onOpenAddDialog"
              @review-auto-assign="onOpenAutoAssignReview"
              @revoke-auto-assign="onRevokeAutoAssign"
            />
          </div>

          <!-- 未割当メンバープール（md 以上のみ常時表示。割当権限が無ければ出さない） -->
          <div v-if="canAssign" class="hidden w-60 flex-shrink-0 md:block" data-testid="member-pool-aside">
            <ShiftMemberPool
              :members="unassignedMembers"
              :loading="membersLoading"
              :error="membersError"
              @retry="loadMembers"
              @drag-start="draggingUserId = $event"
            />
          </div>
        </div>

        <!-- モーダル群 -->
        <ShiftAutoAssignModal
          v-model:visible="autoAssignVisible"
          :is-running="isRunning"
          @run="onRunAutoAssign"
        />

        <ShiftVisualReviewModal
          v-if="reviewVisible && canUseAutoAssign"
          :key="reviewFormKey"
          v-model:visible="reviewVisible"
          :rows="reviewRows"
          :reviewed="reviewRun?.status === 'CONFIRMED'"
          :busy="autoAssignBusy"
          @submit="onConfirmAutoAssignWithNote"
        />

        <ShiftAutoAssignRunHistory
          v-if="historyVisible"
          :runs="runs"
        />

        <!-- md 未満の未割当メンバー一覧（引き出し）。DnD はできないので一覧のみ -->
        <Dialog
          v-if="canAssign"
          v-model:visible="memberDrawerVisible"
          :header="$t('shift.board.memberPool')"
          modal
          :style="{ width: 'min(90vw, 360px)' }"
          data-testid="member-pool-drawer"
        >
          <div class="h-[60vh]">
            <ShiftMemberPool
              :members="unassignedMembers"
              :loading="membersLoading"
              :error="membersError"
              :draggable="false"
              @retry="loadMembers"
            />
          </div>
        </Dialog>

        <!-- メンバー追加ダイアログ（枠ごとの追加） -->
        <ShiftAddMemberDialog
          v-if="canAssign"
          v-model:visible="addDialogVisible"
          :target-slot="addTargetSlot"
          :slots="slots"
          :members="allMembers"
          :assignments="localAssignments"
          :busy="addTargetSlot !== null && busySlotIds.includes(addTargetSlot.id)"
          @select="onAddUserFromDialog"
        />
      </div>
    </template>
  </div>
</template>

<script setup lang="ts">
import type {
  ShiftSlotResponse,
  ShiftPositionResponse,
  ShiftScheduleResponse,
  AssignmentRun,
  AssignmentParameters,
  AssignmentStrategyType,
} from '~/types/shift'
import type { LoadErrorKind } from '~/utils/loadError'
import { getLoadErrorHttpStatus } from '~/utils/loadError'
import { isPdfReleasableToNonPrivileged } from '~/utils/shiftStatus'

definePageMeta({ key: (route) => route.path })

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { team: gateTeam, state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const scheduleId = computed(() => Number(route.params.scheduleId))

// F00.5 Phase 5: チームレベルの SUPPORTER 判定を useRoleAccess（useShiftPermission 経由）に切替
// 旧実装: authStore.currentUser?.systemRole === 'SUPPORTER'
//   → systemRole はプラットフォームロール（SYSTEM_ADMIN など）であり、
//     チームの SUPPORTER を判定するのは誤りだった。
// 新実装: /api/v1/teams/{id}/me/permissions から取得した roleName で判定する。
const { roleName, canManageShift, canViewShift, isDeputyWithoutManage, loadPermissions } = useShiftPermission(teamSlug, { autoLoad: false })
const isSupporter = computed(() => roleName.value === 'SUPPORTER')
// PDF は BE（ShiftPdfFacade）が、管理者の形なら未公開でも許し、それ以外の会員は公開済みだけ許す（未公開は 404）。
const canExportPdf = computed(() =>
  !isSupporter.value && (canViewShift.value || isPdfReleasableToNonPrivileged(schedule.value?.status)))
// CMP-261125-2114: 割当操作（枠への追加・外す・未割当プール・自動割当・実行履歴）は、チーム ADMIN または
// MANAGE_SHIFTS を持つ DEPUTY_ADMIN だけに許される（BE: ShiftManageAccessGate）。それ以外は閲覧のみ。
// 判定は useShiftPermission に集約（CMP-261125-1336 の FE 側の等値比較はここへ統合した）。
// SYSTEM_ADMIN の roleName 特別扱いはしない（BE も特別扱いしない）。UI の出し分けは認可の代替ではない。
const canAssign = canManageShift

// 自動割当は 2026-09-09 の方針転換で既定 OFF（BE も ShiftAutoAssignController の
// クラスレベル @RequireFeature で 6 経路すべてを FEATURE_GATE_001 で拒否する）。
// FE は導線を消さず「停止中」として残す。GATE_ROUTE_MAP には足さない
// （足すと /teams/*/shifts 全体が巻き添えで遮断されるため。設計書 §11.1.2-5）。
const { enabled: autoAssignEnabled } = useFeatureFlag('FEATURE_SHIFT_AUTO_ASSIGN_ENABLED')

const shiftApi = useShiftApi()
const teamApi = useTeamApi()
// 非在籍・権限なし（403/404）は親シェルの共通「見つかりません」へ（CMP-261010-1814）
const { markIfDenied } = useScopeNotFound()
const { t } = useI18n()
const { handleApiError } = useErrorHandler()
const { conflictMessage, dropOverlapMessage } = useShiftOverlapMessage()
const { showError } = useNotification()
const { captureQuiet } = useErrorReport()
const {
  runs, isRunning, runAutoAssign, confirmAutoAssign, revokeAutoAssign, fetchRuns,
  fetchRunDetail, confirmVisualReview,
} = useAutoAssign(scheduleId)
const { formatDate, formatTimeRange, formatCalendarDay } = useDatetime()
const canUseAutoAssign = computed(() => canAssign.value && autoAssignEnabled.value)

// データ
const schedule = ref<ShiftScheduleResponse | null>(null)
const slots = ref<ShiftSlotResponse[]>([])
const { localAssignments, loadSlots, moveUser, findDropConflict, addUser, removeUser } = useShiftBoard(scheduleId, slots)
// 休憩不足の警告。枠一覧が置き換わるたびに BE から取り直す（割当・移動・解除・自動割当の確定に追従）。
// 割当を伏せずに読める人（管理者の形の閲覧）だけが取得できる API のため、その人だけに限る。
const breakWarningsEnabled = computed(() => canViewShift.value && schedule.value !== null)
const {
  warnings: breakWarnings,
  error: breakWarningsError,
  reload: reloadBreakWarnings,
} = useShiftBreakWarnings(scheduleId, slots, breakWarningsEnabled)
const positions = ref<ShiftPositionResponse[]>([])
const allMembers = ref<Array<{ userId: number; displayName: string; avatarUrl: string | null }>>([])
const membersLoading = ref(true)
const membersError = shallowRef<unknown>()
// シフト表の取得状態。ボード本体（枠・メンバー欄）はシフト表が取れてから初めて描画する。
const scheduleLoading = ref(true)
const scheduleError = shallowRef<unknown>()
// 403 と 404 を同じ「見つからない／表示できない」に畳み、所属外にシフト表の実在を漏らさない。
// それ以外（通信断・5xx）は自動判定に任せ、再試行を出す。
const scheduleErrorKind = computed((): LoadErrorKind | undefined => {
  const status = getLoadErrorHttpStatus(scheduleError.value)
  return status === 403 || status === 404 ? 'notFoundOrForbidden' : undefined
})

const candidateDate = ref('')
const candidateDates = computed(() => {
  if (!schedule.value) return []
  const dates: string[] = []
  const cursor = new Date(`${schedule.value.period.startDate}T00:00:00Z`)
  const end = schedule.value.period.endDate
  while (Number.isFinite(cursor.getTime()) && cursor.toISOString().slice(0, 10) <= end) {
    dates.push(cursor.toISOString().slice(0, 10))
    cursor.setUTCDate(cursor.getUTCDate() + 1)
  }
  return dates
})
watch(candidateDates, (dates) => {
  if (!dates.includes(candidateDate.value)) candidateDate.value = dates[0] ?? ''
}, { immediate: true })
const candidatesEnabled = computed(() => canAssign.value && !scheduleLoading.value && scheduleError.value === undefined && candidateDates.value.includes(candidateDate.value))
const { candidates: authoringCandidates, loading: candidatesLoading, error: candidatesError, reload: reloadCandidates } = useShiftAuthoringCandidates(scheduleId, candidateDate, candidatesEnabled)

// UI 状態
const autoAssignVisible = ref(false)
const autoAssignBusy = ref(false)
const reviewVisible = ref(false)
const reviewRun = ref<AssignmentRun | null>(null)
const latestRunDetail = ref<AssignmentRun | null>(null)
const historyVisible = ref(false)
const addDialogVisible = ref(false)
const memberDrawerVisible = ref(false)
const addUserSlotId = ref<number | null>(null)
const draggingUserId = ref<number | null>(null)
// 割当操作の処理中の枠。同じ枠への二重送信（二度押し）を防ぐ。
const busySlotIds = ref<number[]>([])

const addTargetSlot = computed(
  (): ShiftSlotResponse | null => slots.value.find((slot) => slot.id === addUserSlotId.value) ?? null,
)

// API の一覧は新しい順。失敗した再実行は直前の有効な提案を上書きしない。
const latestRun = computed(() =>
  runs.value.find((run) => run.status === 'SUCCEEDED' || run.status === 'CONFIRMED' || run.status === 'REVOKED') ?? null,
)

function proposedAssignments(run: AssignmentRun | null) {
  return run?.assignments?.filter((assignment) => assignment.status === 'PROPOSED') ?? []
}

const pendingRun = computed(() => {
  const run = latestRun.value
  if (!canUseAutoAssign.value || !run || run.status === 'REVOKED') return null
  const detail = latestRunDetail.value
  if (detail?.id !== run.id) return run
  if (detail.status === 'REVOKED'
    || (detail.status === 'CONFIRMED' && proposedAssignments(detail).length === 0)) return null
  return detail
})

const reviewRows = computed(() => {
  const slotsById = new Map(slots.value.map((slot) => [slot.id, slot]))
  return proposedAssignments(reviewRun.value).map((proposal) => {
    const slot = slotsById.get(proposal.slotId)
    return {
      id: proposal.id,
      member: memberMap.value[proposal.userId]?.displayName
        ?? t('shift.visualReview.memberId', { id: proposal.userId }),
      slot: slot
        ? t('shift.board.overlapSlotLabel', {
            date: formatDate(slot.time.slotDate),
            time: formatTimeRange(slot.time.startTime, slot.time.endTime),
            position: slot.position.positionName ?? t('shift.slot.noPosition'),
          })
        : t('shift.visualReview.slotId', { id: proposal.slotId }),
    }
  })
})

const reviewFormKey = computed(() => [
  reviewRun.value?.id,
  reviewRun.value?.status,
  ...proposedAssignments(reviewRun.value).map((proposal) => proposal.id),
].join(':'))

// メンバーマップ（userId -> メンバー情報）
const memberMap = computed(() => {
  const map: Record<number, { userId: number; displayName: string; avatarUrl: string | null }> = {}
  allMembers.value.forEach((m) => {
    map[m.userId] = m
  })
  return map
})

// 未割当メンバー（全スロットに割り当て済みでないメンバー）
const assignedUserIds = computed(() => {
  const ids = new Set<number>()
  Object.values(localAssignments.value).forEach((userIds) => {
    userIds.forEach((id) => ids.add(id))
  })
  slots.value.forEach((slot) => {
    const local = localAssignments.value[slot.id]
    if (local === undefined) {
      // assignedUserIds は number[] 型
      ;(slot.assignedUserIds ?? []).forEach((userId) => ids.add(userId))
    }
  })
  return ids
})

const unassignedMembers = computed(() =>
  allMembers.value.filter((m) => !assignedUserIds.value.has(m.userId)),
)

// 初期データ取得
onGateOk(initialize)

async function initialize(): Promise<void> {
  // ⑤ ポジション取得は BE の @RequestParam teamId が必須で、schedule.teamId（数値）が
  // 判明してから叩く必要があるため、loadSchedule だけ先行させてから残りを並行取得する。
  scheduleLoading.value = true
  scheduleError.value = undefined
  try {
    await loadSchedule()
    // URL の slug のチームとシフト表のチームが食い違う画面は存在しないものとして扱う
    // （slug 違いで他チームのシフト表を開かせると、slug 側チームのメンバーが「未割当メンバー」に並び、
    // 他チームのユーザーを割り当てる導線になる。存在オラクルを作らないため 404 相当。change-requests.vue と同じ）。
    await assertScheduleBelongsToUrlTeam()
  } catch (error) {
    // 所属外の直打ち（404/403）や通信断で取得できないとき、例外を未処理のまま捨てると
    // 後続の取得に到達せずメンバー欄が読み込み中のまま残る。画面の状態として持ち、
    // 取得失敗表示に切り替える。BE の文言はトーストに出さず（実在の示唆を避ける）記録だけ残す。
    scheduleError.value = error
    captureQuiet(error, { context: 'ShiftBoard: シフト表取得' })
    markIfDenied(error)
    return
  } finally {
    scheduleLoading.value = false
  }
  // 枠・ポジション・権限のどれかが取れないボードは、枠が無いボードと見分けがつかず、
  // 権限不明のまま操作できてしまう。これらは fail-closed のまま取得失敗状態として持つ。
  scheduleLoading.value = true
  try {
    const [, , permissionResult] = await Promise.all([loadSlots(), loadPositions(), loadPermissions()])
    // loadPermissions は失敗しても例外を投げず ok:false を返す。権限不明のままボードを出さない。
    if (!permissionResult.ok) throw permissionResult.error
    // 認可根治 Wave7: 実行履歴 API は管理者専用になったため、権限解決後に管理者のときだけ取得する。
    // 従来どおり Promise.all に混ぜたままだと、一般メンバーでは 403 で Promise.all ごと失敗し
    // ボード画面全体が描画されなくなる（エラーを握りつぶさず、そもそも呼ばない形で解消する）。
    // フラグ OFF のときは実行履歴 API もゲートで 403（FEATURE_GATE_001）になるため呼ばない。
    // 例外を握りつぶすのではなく、停止中の機能には最初から到達しない形で解消する。
    if (canAssign.value && autoAssignEnabled.value) {
      await refreshAutoAssign(getAutoAssignScope())
    }
    // メンバー欄はボード本体の可用性とは独立している。core preflight が成功してから
    // 開始すれば、失敗した初期化からの重複 GET を避けつつ、遅い取得中はプール自身の
    // loading を描画できる。loadMembers は例外を membersError に保持して解決する。
    void loadMembers()
  } catch (error) {
    scheduleError.value = error
    captureQuiet(error, { context: 'ShiftBoard: ボード構成データ取得' })
    markIfDenied(error)
  } finally {
    scheduleLoading.value = false
  }
}

async function assertScheduleBelongsToUrlTeam(): Promise<void> {
  // このページ自身のゲート（useTeamAccessGate。親の過去の ok は使い回さない）が取得済みのチーム詳細の numericId を使い、ページ内で getTeam を再取得しない。
  const urlTeamId = gateTeam.value?.numericId
  if (urlTeamId === undefined) throw new Error('team_numeric_id_missing')
  if (schedule.value?.teamId !== urlTeamId) {
    // 他チームのシフト表の題名・操作導線を残さない。
    schedule.value = null
    throw Object.assign(new Error('schedule_team_mismatch'), { statusCode: 404 })
  }
}

async function loadSchedule(): Promise<void> {
  const res = await shiftApi.getShiftSchedule(scheduleId.value)
  schedule.value = (res as { data: ShiftScheduleResponse }).data
}

async function loadPositions(): Promise<void> {
  // BE の ShiftPositionController#listPositions は teamId (Long) が必須。
  // teamSlug はスラッグであり teamId ではないため、schedule.teamId（数値）を使う
  // （isSupporter の判定 [schedule.value!.teamId] と同じ既存パターンに倣う）。
  if (!schedule.value) return
  const res = await shiftApi.getPositions(schedule.value.teamId)
  positions.value = (res as { data: ShiftPositionResponse[] }).data
}

async function loadMembers(): Promise<void> {
  membersLoading.value = true
  membersError.value = undefined
  try {
    const res = await teamApi.getMembers(teamSlug.value, { size: 200 })
    // SUPPORTER は割当対象外（BE も SHIFT_049 で拒否する）ため、未割当メンバーに並べない。
    allMembers.value = res.data.filter((m) => m.roleName !== 'SUPPORTER').map((m) => ({
      userId: m.userId,
      displayName: m.displayName || String(m.userId),
      avatarUrl: m.avatarUrl,
    }))
  } catch (error) {
    membersError.value = error
    allMembers.value = []
  } finally {
    membersLoading.value = false
  }
}

/**
 * 割当 API の失敗を利用者に伝える。
 *
 * BE のエラーコード（例: SHIFT_017「シフト枠の必要人数を超過しています」）があれば
 * その文言を優先表示し、無ければシフト共通の汎用文言にフォールバックする
 * （金型: components/survey/SurveyCreateDialog.vue）。
 *
 * catch せず放置すると unhandledrejection になり、localAssignments が静かに
 * ロールバックされるだけで画面には何も出ない（errorReport には載るが UI 表示は無い）。
 */
function notifyAssignmentError(e: unknown, context: string): void {
  // 時間が重なる割当（SHIFT_042）は、重なる枠の日時を含む文言で出す。
  // 枠一覧の取り直しは useShiftBoard が失敗時に行う（addUser / moveUser / removeUser 共通）。
  const overlapMessage = conflictMessage(e, { members: allMembers.value })
  if (overlapMessage) {
    showError(overlapMessage)
    return
  }
  const apiError = e as { data?: { error?: { code?: string } } }
  if (apiError?.data?.error?.code) {
    handleApiError(e, context)
  } else {
    showError(t('shift.notification.errorUpdate'))
  }
}

/**
 * 枠への割当操作を、処理中の枠を押さえて実行する。
 * 対象の枠のどれかが処理中なら何もしない（false を返す）＝二度押しでも PATCH は 1 回。
 */
async function runExclusive(slotIds: number[], operation: () => Promise<void>): Promise<boolean> {
  if (slotIds.some((id) => busySlotIds.value.includes(id))) return false
  busySlotIds.value = [...busySlotIds.value, ...slotIds]
  try {
    await operation()
    return true
  } finally {
    busySlotIds.value = busySlotIds.value.filter((id) => !slotIds.includes(id))
  }
}

// D&D でドロップ
async function onDropUser(payload: {
  fromSlotId: number | null
  toSlotId: number
  userId: number
}): Promise<void> {
  if (!canAssign.value) return
  const { fromSlotId, toSlotId, userId } = payload
  const involved = fromSlotId !== null ? [fromSlotId, toSlotId] : [toSlotId]

  // 時間が重なる枠へのドロップは、BE を呼ばずに理由を出す（移動元の枠は判定から除く）
  const conflicting = findDropConflict(fromSlotId, toSlotId, userId)
  if (conflicting) {
    showError(dropOverlapMessage(conflicting))
    return
  }

  try {
    await runExclusive(involved, async () => {
      if (fromSlotId !== null) {
        await moveUser(fromSlotId, toSlotId, userId)
      } else {
        await addUser(toSlotId, userId)
      }
    })
  } catch (e) {
    notifyAssignmentError(e, 'shift-board:drop')
  }
}

// メンバー削除
async function onRemoveUser(payload: { slotId: number; userId: number }): Promise<void> {
  if (!canAssign.value) return
  try {
    await runExclusive([payload.slotId], () => removeUser(payload.slotId, payload.userId))
  } catch (e) {
    notifyAssignmentError(e, 'shift-board:remove')
  }
}

// 「+ 追加」から追加ダイアログを開く
function onOpenAddDialog(slotId: number): void {
  if (!canAssign.value) return
  addUserSlotId.value = slotId
  addDialogVisible.value = true
}

// ダイアログからメンバー追加
async function onAddUserFromDialog(userId: number): Promise<void> {
  const slotId = addUserSlotId.value
  if (!canAssign.value || slotId === null) return
  try {
    const done = await runExclusive([slotId], () => addUser(slotId, userId))
    if (done) addDialogVisible.value = false
  } catch (e) {
    // ダイアログは開いたまま。失敗後は useShiftBoard が枠を再取得するので、続けて選び直せる。
    notifyAssignmentError(e, 'shift-board:add')
  }
}

interface AutoAssignScope {
  scheduleId: number
  teamSlug: string
}

let boardActive = true
onBeforeUnmount(() => { boardActive = false })

function getAutoAssignScope(): AutoAssignScope {
  return { scheduleId: scheduleId.value, teamSlug: teamSlug.value }
}

function isCurrentAutoAssignScope(scope: AutoAssignScope): boolean {
  return boardActive && canUseAutoAssign.value
    && scheduleId.value === scope.scheduleId && teamSlug.value === scope.teamSlug
}

async function readReviewRun(scope: AutoAssignScope, runId: number): Promise<AssignmentRun> {
  const detail = await fetchRunDetail(runId)
  if (!detail || detail.id !== runId || detail.scheduleId !== scope.scheduleId
    || !Array.isArray(detail.assignments)) {
    throw new Error('shift_auto_assign_detail_unavailable')
  }
  return detail
}

async function refreshAutoAssign(scope: AutoAssignScope): Promise<void> {
  await fetchRuns(scope.scheduleId)
  const latest = latestRun.value
  if (isCurrentAutoAssignScope(scope) && latest?.status === 'CONFIRMED') {
    // 一覧に明細は無い。最新の目視済み run だけを調べ、反映途中なら再開できるようにする。
    try {
      const detail = await readReviewRun(scope, latest.id)
      if (isCurrentAutoAssignScope(scope)) latestRunDetail.value = detail
    } catch (error) {
      if (isCurrentAutoAssignScope(scope)) notifyAssignmentError(error, 'shift-board:review-detail')
    }
  }
}

async function runAutoAssignExclusive(
  context: string,
  action: (scope: AutoAssignScope) => Promise<void>,
): Promise<void> {
  const scope = getAutoAssignScope()
  if (autoAssignBusy.value || !isCurrentAutoAssignScope(scope)) return
  autoAssignBusy.value = true
  try {
    await action(scope)
  } catch (error) {
    if (isCurrentAutoAssignScope(scope)) notifyAssignmentError(error, context)
  } finally {
    autoAssignBusy.value = false
  }
}

async function onRunAutoAssign(strategy: AssignmentStrategyType, params: AssignmentParameters): Promise<void> {
  if (reviewVisible.value) return
  await runAutoAssignExclusive('shift-board:run-auto-assign', async (scope) => {
    await runAutoAssign(scope.scheduleId, strategy, params)
    if (!isCurrentAutoAssignScope(scope)) return
    autoAssignVisible.value = false
    await refreshAutoAssign(scope)
  })
}

async function onOpenAutoAssignReview(): Promise<void> {
  const run = pendingRun.value
  if (!run || reviewVisible.value) return
  await runAutoAssignExclusive('shift-board:review-detail', async (scope) => {
    const detail = await readReviewRun(scope, run.id)
    if (!isCurrentAutoAssignScope(scope) || latestRun.value?.id !== detail.id) return
    latestRunDetail.value = detail
    reviewRun.value = detail
    reviewVisible.value = detail.status === 'SUCCEEDED'
      || (detail.status === 'CONFIRMED' && proposedAssignments(detail).length > 0)
  })
}

async function onConfirmAutoAssignWithNote(note: string | undefined): Promise<void> {
  const displayed = reviewRun.value
  if (!displayed || !reviewVisible.value || latestRun.value?.id !== displayed.id) return
  await runAutoAssignExclusive('shift-board:confirm-auto-assign', async (scope) => {
    let detail = await readReviewRun(scope, displayed.id)
    if (!isCurrentAutoAssignScope(scope)) return
    const reviewedIds = new Set(proposedAssignments(displayed).map((proposal) => proposal.id))
    if (proposedAssignments(detail).some((proposal) => !reviewedIds.has(proposal.id))) {
      // 操作中に表示していなかった提案が現れた場合は、更新した一覧の確認からやり直す。
      reviewRun.value = detail
      showError(t('shift.visualReview.changed'))
      return
    }
    if (detail.status === 'SUCCEEDED') {
      await confirmVisualReview(detail.id, note)
      if (!isCurrentAutoAssignScope(scope)) return
      detail = await readReviewRun(scope, displayed.id)
      if (!isCurrentAutoAssignScope(scope)) return
    }
    latestRunDetail.value = detail
    if (detail.status === 'REVOKED') {
      reviewVisible.value = false
      showError(t('shift.visualReview.changed'))
      await refreshAutoAssign(scope)
      return
    }
    if (detail.status !== 'CONFIRMED') throw new Error('shift_auto_assign_review_incomplete')
    reviewRun.value = detail
    const proposals = proposedAssignments(detail)
    if (proposals.some((proposal) => !reviewedIds.has(proposal.id))) {
      showError(t('shift.visualReview.changed'))
      return
    }
    if (proposals.length > 0) {
      const { data: currentSchedule } = await shiftApi.getShiftSchedule(scope.scheduleId)
      if (!isCurrentAutoAssignScope(scope)) return
      const version = currentSchedule.version
      if (currentSchedule.id !== scope.scheduleId || currentSchedule.teamId !== schedule.value?.teamId
        || typeof version !== 'number' || !Number.isSafeInteger(version) || version < 0) {
        showError(t('shift.visualReview.versionUnavailable'))
        return
      }
      await confirmAutoAssign(scope.scheduleId, displayed.id, proposals.map((proposal) => proposal.id), version)
      if (!isCurrentAutoAssignScope(scope)) return
    }
    latestRunDetail.value = { ...detail, assignments: [] }
    reviewVisible.value = false
    try {
      await Promise.all([refreshAutoAssign(scope), loadSlots()])
    } catch (error) {
      // 更新自体は完了したので、再取得の失敗でフォームを再表示しない。
      if (isCurrentAutoAssignScope(scope)) notifyAssignmentError(error, 'shift-board:reload-after-confirm')
    }
  })
}

async function onRevokeAutoAssign(): Promise<void> {
  const run = pendingRun.value
  if (!run || reviewVisible.value) return
  await runAutoAssignExclusive('shift-board:revoke-auto-assign', async (scope) => {
    await revokeAutoAssign(scope.scheduleId, run.id)
    if (!isCurrentAutoAssignScope(scope)) return
    latestRunDetail.value = { ...run, status: 'REVOKED' }
    await refreshAutoAssign(scope)
  })
}
</script>
