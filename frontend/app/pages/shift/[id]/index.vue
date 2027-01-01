<script setup lang="ts">
import ShiftReminderButton from '~/components/shift/ShiftReminderButton.vue'
import ShiftPublishErrorDialog from '~/components/shift/ShiftPublishErrorDialog.vue'
import type {
  ShiftScheduleResponse,
  ShiftSlotResponse,
  ShiftScheduleStatus,
  UpdateShiftScheduleRequest,
} from '~/types/shift'
import dayjs from 'dayjs'
import { statusToStep } from '~/utils/shiftStatus'
import {
  allowedShiftScheduleTransitions,
  isBackwardShiftScheduleTransition,
  shiftScheduleTransitionLabelKey,
} from '~/utils/shiftStatusTransition'
import { isSlotUnderStaffed } from '~/utils/shiftSlot'
import { isShiftStatusConflict, parseShiftUnarchiveError, shiftUnarchiveBlockReason } from '~/utils/shiftUnarchive'
import { parseShiftPublishError, type ShiftPublishErrorInfo } from '~/utils/shiftPublishError'
import { formatCalendarWeekday, formatNumericLocalDate, formatShortCalendarDate, formatTimeRange, spacedRangeSeparator, ymdToUtcDate } from '~/utils/localDate'

definePageMeta({ middleware: 'auth' })

const { t, locale } = useI18n()
const route = useRoute()
const teamStore = useTeamStore()
const { getSchedule, updateSchedule, transitionStatus, unarchiveSchedule, deleteSchedule } = useShiftApi()
const { confirmPublish, confirmArchive, confirmUnarchive } = useShiftScheduleTransitionConfirm()
const { listSlots } = useShiftSlotApi()
const { handleApiError } = useErrorHandler()
const { success, error: notifyError } = useNotification()
const confirm = useConfirm()

const scheduleId = computed(() => Number(route.params.id))

// =====================================================
// データ取得
// =====================================================
const schedule = ref<ShiftScheduleResponse | null>(null)
const slots = ref<ShiftSlotResponse[]>([])
const loading = ref(false)
/** 取得失敗（空状態へ倒さず DashboardErrorState で出す。AC-E1〜E3） */
const loadError = ref<unknown>(null)
/** 値なしの throw（undefined 等）でも失敗表示を出すため、loadError の真偽とは別に持つ */
const hasLoadError = ref(false)

// CMP-261125-2114: 管理操作はチーム ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN だけ（BE: ShiftManageAccessGate）。
// 判定は useShiftPermission に集約。権限はシフト表のチーム（myTeams から slug を引く）で取得する。SYSTEM_ADMIN は特別扱いしない。
const permissionTeamSlug = computed(
  () => teamStore.myTeams.find(tm => tm.id === schedule.value?.teamId)?.slug ?? null,
)
const { canManageShift: canManage, isDeputyWithoutManage, loadPermissions } = useShiftPermission(permissionTeamSlug, { autoLoad: false })

async function load() {
  loading.value = true
  loadError.value = null
  hasLoadError.value = false
  try {
    const teams = await teamStore.fetchMyTeamsShared()
    if (!teams.ok) throw teams.error
    const [s, sl] = await Promise.all([getSchedule(scheduleId.value), listSlots(scheduleId.value)])
    schedule.value = s
    slots.value = sl
    // 権限は取得失敗を「権限なし」に倒さず、エラー状態で見せる（再試行できる）
    const perm = await loadPermissions()
    if (!perm.ok) throw perm.error
  } catch (error) {
    schedule.value = null
    slots.value = []
    loadError.value = error
    hasLoadError.value = true
  } finally {
    loading.value = false
  }
}

onMounted(load)

// =====================================================
// ステータス遷移
// =====================================================
const transitioning = ref(false)
/** 公開が拒否されたときの案内（時給未設定 400 / 競合 409）。null なら非表示。 */
const publishError = ref<ShiftPublishErrorInfo | null>(null)
const publishErrorTeamSlug = computed(
  () => teamStore.myTeams.find(tm => tm.id === schedule.value?.teamId)?.slug ?? null,
)
/** 変更依頼画面（会員も申請できる）への導線。チームの slug が引けないときは出さない。 */
const changeRequestPath = computed(() =>
  publishErrorTeamSlug.value
    ? `/teams/${publishErrorTeamSlug.value}/shifts/${scheduleId.value}/change-requests`
    : null,
)

/**
 * いまの状態から出してよい遷移（CMP-260910-1812）。BE の遷移表と同じ表（utils/shiftStatusTransition）から作るので、
 * 押せば 409 で弾かれる遷移はボタンに出ない。前進が先、後戻り（公開取消・希望収集への差し戻し）が後。
 */
/** アーカイブは取り消せない影響が大きいので、主ボタン（primary）ではなく危険な操作の見た目にする。 */
function transitionSeverity(option: { to: ShiftScheduleStatus, backward: boolean }): 'secondary' | 'danger' | undefined {
  if (option.to === 'ARCHIVED') return 'danger'
  return option.backward ? 'secondary' : undefined
}

const transitionOptions = computed(() => {
  if (!schedule.value) return []
  const from = schedule.value.status.status
  return allowedShiftScheduleTransitions(from).map(to => ({
    to,
    labelKey: shiftScheduleTransitionLabelKey(from, to),
    backward: isBackwardShiftScheduleTransition(from, to),
  }))
})

/**
 * 後戻りは影響が大きいので確認してから実行する。公開取消はメンバーから割当が見えなくなる。
 * 希望収集への差し戻しは、組みかけの割当と提出済みの希望を残したままメンバーの希望提出・修正を再開する。
 */
const backwardConfirmKeys: Partial<Record<ShiftScheduleStatus, { header: string, message: string }>> = {
  ADJUSTING: { header: 'shift.detail.unpublishConfirmHeader', message: 'shift.detail.unpublishConfirmMessage' },
  COLLECTING: { header: 'shift.detail.backToCollectingConfirmHeader', message: 'shift.detail.backToCollectingConfirmMessage' },
}

/** 公開・アーカイブ・解除の確認ダイアログの準備中（枠・影響件数の取得中）。二重押下を防ぐ。 */
const confirming = ref(false)

/**
 * 公開とアーカイブは取り消せない・影響が大きいので、共通の確認（useShiftScheduleTransitionConfirm）を通す（CMP-261203-1211 / 1212）。
 * 公開は人員不足の枠の警告、アーカイブは取り消される ToDo の件数を見せる。
 */
async function confirmForward(to: ShiftScheduleStatus): Promise<boolean> {
  if (to !== 'PUBLISHED' && to !== 'ARCHIVED') return true
  confirming.value = true
  try {
    return to === 'PUBLISHED'
      ? await confirmPublish(scheduleId.value, slots.value)
      : await confirmArchive(scheduleId.value)
  } finally {
    confirming.value = false
  }
}

async function requestTransition(to: ShiftScheduleStatus) {
  if (!schedule.value || transitioning.value || confirming.value) return
  const from = schedule.value.status.status
  if (!isBackwardShiftScheduleTransition(from, to)) {
    if (await confirmForward(to)) await handleTransition(to)
    return
  }
  const keys = backwardConfirmKeys[to]
  if (!keys) {
    void handleTransition(to)
    return
  }
  confirm.require({
    header: t(keys.header),
    message: t(keys.message),
    icon: 'pi pi-exclamation-triangle',
    acceptLabel: t(shiftScheduleTransitionLabelKey(from, to)),
    rejectLabel: t('common.cancel'),
    accept: () => handleTransition(to),
  })
}

/** ARCHIVED のシフト表をいま解除できない理由（事前表示）。最終判定は BE。 */
const unarchiveBlockReason = computed(() =>
  schedule.value?.status.status === 'ARCHIVED' ? shiftUnarchiveBlockReason(schedule.value) : null,
)

/** アーカイブ解除（専用 API。汎用の遷移 API は ARCHIVED → PUBLISHED を拒否する）。 */
async function handleUnarchive() {
  if (!schedule.value || transitioning.value || confirming.value || unarchiveBlockReason.value) return
  confirming.value = true
  let confirmed = false
  try {
    confirmed = await confirmUnarchive(scheduleId.value)
  } finally {
    confirming.value = false
  }
  if (!confirmed) return
  transitioning.value = true
  try {
    schedule.value = await unarchiveSchedule(scheduleId.value)
    success(t('shift.detail.unarchiveSuccess'))
  } catch (error) {
    const kind = parseShiftUnarchiveError(error)
    if (kind) {
      notifyError(t('dialog.error'), t(`shift.transitionConfirm.unarchiveError.${kind}`))
      return
    }
    // 時給の検証落ち（400 SHIFT_047）は公開時と同じ案内を出す。それ以外は通常のエラー処理。
    const info = parseShiftPublishError(error)
    if (!info) {
      handleApiError(error)
      // 状態の競合（409 SHIFT_012）は他の画面で先に状態が変わっている。表示が古いままにならないよう読み直す。
      if (isShiftStatusConflict(error)) await load()
      return
    }
    publishError.value = info
    if (info.kind === 'conflict') await load()
  } finally {
    transitioning.value = false
  }
}

async function handleTransition(to: ShiftScheduleStatus) {
  if (!schedule.value || transitioning.value) return
  transitioning.value = true
  try {
    schedule.value = await transitionStatus(scheduleId.value, to)
    success(t('shift.detail.transitionSuccess'))
  } catch (error) {
    const info = to === 'PUBLISHED' ? parseShiftPublishError(error) : null
    if (!info) {
      handleApiError(error)
      // 状態の競合（409 SHIFT_012）は他の画面で先に状態が変わっている。表示が古いままにならないよう読み直す。
      if (isShiftStatusConflict(error)) await load()
      return
    }
    publishError.value = info
    // 競合（409）は表示が古い可能性が高いので、案内と同時に最新の状態へ読み込み直す。
    if (info.kind === 'conflict') await load()
  } finally {
    transitioning.value = false
  }
}

// =====================================================
// カレンダービュー
// =====================================================
/**
 * スロットをキー「日付_開始_終了_ポジションID」でグループ化し
 * 日付 × 時間帯のマトリクス表示に使用する
 */
const dateList = computed<string[]>(() => {
  if (!schedule.value) return []
  const cur = ymdToUtcDate(schedule.value.period.startDate)
  const end = ymdToUtcDate(schedule.value.period.endDate)
  if (!cur || !end) return []

  const dates: string[] = []
  while (cur <= end && dates.length <= 60) {
    // cur は列挙専用の UTC 暦日。端末で夏時間が始まる日も UTC 内で翌日へ進める。
    dates.push(cur.toISOString().slice(0, 10))
    cur.setUTCDate(cur.getUTCDate() + 1)
  }
  return dates
})

const slotsByDate = computed<Map<string, ShiftSlotResponse[]>>(() => {
  const map = new Map<string, ShiftSlotResponse[]>()
  for (const slot of slots.value) {
    const arr = map.get(slot.time.slotDate) ?? []
    arr.push(slot)
    map.set(slot.time.slotDate, arr)
  }
  return map
})

// 'YYYY-MM-DD' を new Date() に渡すと UTC 解釈になり、UTC より西の環境で前日表示になる。ローカル日付として解釈する。
function parseLocalDate(dateStr: string): Date {
  return dayjs(dateStr).toDate()
}

function formatDateShort(dateStr: string): string {
  return formatShortCalendarDate(dateStr, locale.value)
}

function formatDayOfWeek(dateStr: string): string {
  return formatCalendarWeekday(dateStr, locale.value)
}

function isWeekend(dateStr: string): boolean {
  const d = parseLocalDate(dateStr)
  return d.getDay() === 0 || d.getDay() === 6
}

// =====================================================
// 編集（タイトル等）
// =====================================================
const showEditDialog = ref(false)
const editForm = ref({ title: '', note: '' })
const saving = ref(false)

function openEdit() {
  if (!schedule.value) return
  editForm.value = {
    title: schedule.value.content.title,
    note: schedule.value.content.note ?? '',
  }
  showEditDialog.value = true
}

async function saveEdit() {
  if (!schedule.value || saving.value) return
  saving.value = true
  try {
    const payload: UpdateShiftScheduleRequest = {
      title: editForm.value.title.trim(),
      note: editForm.value.note.trim() || undefined,
    }
    schedule.value = await updateSchedule(scheduleId.value, payload)
    success(t('shift.detail.saveSuccess'))
    showEditDialog.value = false
  } catch (error) {
    handleApiError(error)
  } finally {
    saving.value = false
  }
}

// =====================================================
// シフト表削除
// =====================================================
const deleting = ref(false)

function confirmDelete() {
  if (!schedule.value || !canManage.value) return
  confirm.require({
    message: t('shift.detail.deleteConfirm'),
    header: t('shift.detail.deleteTitle'),
    icon: 'pi pi-exclamation-triangle',
    rejectLabel: t('common.cancel'),
    acceptLabel: t('shift.action.delete'),
    acceptClass: 'p-button-danger',
    accept: handleDelete,
  })
}

async function handleDelete() {
  if (!schedule.value || !canManage.value || deleting.value) return
  deleting.value = true
  try {
    await deleteSchedule(scheduleId.value)
    success(t('shift.detail.deleteSuccess'))
    await navigateTo('/shift')
  } catch (error) {
    handleApiError(error)
  } finally {
    deleting.value = false
  }
}

// ステッパーステップ番号
const currentStep = computed(() =>
  schedule.value ? statusToStep(schedule.value.status.status) : 1,
)

// タブナビゲーションは components/shift/ShiftDetailTabs.vue に共通化（4ページ共有）。
</script>

<template>
  <div class="mx-auto max-w-7xl px-4 py-6">
    <DashboardErrorState
      v-if="hasLoadError"
      :error="loadError"
      testid="shift-load-error"
      @retry="load"
    />

    <PageLoading v-else-if="loading" />

    <template v-else-if="schedule">
      <!-- ヘッダー -->
      <div class="mb-4">
        <PageHeader :title="schedule.content.title" back-to="/shift">
          <ShiftStatusBadge :status="schedule.status.status" />
        </PageHeader>
        <p class="mb-3 text-sm text-surface-500">
          {{ formatNumericLocalDate(schedule.period.startDate, locale) }}{{ spacedRangeSeparator(locale) }}{{ formatNumericLocalDate(schedule.period.endDate, locale) }}
        </p>
        <NuxtLink
          v-if="changeRequestPath"
          :to="changeRequestPath"
          data-testid="shift-change-request-link"
          class="mb-3 inline-flex min-h-11 items-center gap-1.5 text-sm text-primary hover:underline"
        >
          <i class="pi pi-sync" />{{ t('shift.detail.changeRequestLink') }}
        </NuxtLink>
        <div v-if="canManage" data-testid="shift-detail-actions" class="flex flex-wrap items-center gap-2">
          <Button
            icon="pi pi-pencil"
            :label="t('common.edit')"
            severity="secondary"
            size="small"
            class="whitespace-nowrap"
            @click="openEdit"
          />
          <Button
            v-for="option in transitionOptions"
            :key="option.to"
            :data-testid="`shift-transition-${option.to}`"
            :icon="option.backward ? 'pi pi-undo' : 'pi pi-arrow-right'"
            :label="t(option.labelKey)"
            :severity="transitionSeverity(option)"
            :outlined="option.backward || option.to === 'ARCHIVED'"
            size="small"
            class="whitespace-nowrap"
            :loading="transitioning || confirming"
            @click="requestTransition(option.to)"
          />
          <Button
            v-if="schedule.status.status === 'ARCHIVED'"
            data-testid="shift-unarchive"
            icon="pi pi-replay"
            :label="t('shift.detail.unarchive')"
            size="small"
            class="whitespace-nowrap"
            :disabled="unarchiveBlockReason !== null"
            :loading="transitioning || confirming"
            @click="handleUnarchive"
          />
          <ShiftReminderButton :schedule="schedule" :can-manage="canManage" />
          <Button
            data-testid="shift-schedule-delete"
            icon="pi pi-trash"
            :label="t('shift.action.delete')"
            severity="danger"
            outlined
            size="small"
            class="whitespace-nowrap"
            :loading="deleting"
            @click="confirmDelete"
          />
        </div>
        <p
          v-if="canManage && unarchiveBlockReason"
          data-testid="shift-unarchive-block-reason"
          class="mt-2 text-sm text-surface-500"
        >
          {{ t(unarchiveBlockReason === 'PERIOD_EXPIRED' ? 'shift.transitionConfirm.unarchiveBlocked.periodExpired' : 'shift.transitionConfirm.unarchiveBlocked.neverPublished') }}
        </p>
      </div>

      <!-- ステッパー -->
      <div class="mb-6 flex items-center gap-0">
        <div
          v-for="(step, idx) in [
            t('shift.status.draft'),
            t('shift.status.collecting'),
            t('shift.status.adjusting'),
            t('shift.status.published'),
          ]"
          :key="idx"
          class="flex flex-1 items-center"
        >
          <div class="flex flex-col items-center">
            <div
              class="flex h-8 w-8 items-center justify-center rounded-full text-sm font-bold"
              :class="
                currentStep > idx + 1
                  ? 'bg-primary text-white'
                  : currentStep === idx + 1
                    ? 'bg-primary/20 text-primary ring-2 ring-primary'
                    : 'bg-surface-200 text-surface-400 dark:bg-surface-700'
              "
            >
              {{ idx + 1 }}
            </div>
            <span class="mt-1 hidden text-xs text-surface-500 sm:block">{{ step }}</span>
          </div>
          <div
            v-if="idx < 3"
            class="h-0.5 flex-1 transition-all"
            :class="currentStep > idx + 1 ? 'bg-primary' : 'bg-surface-200 dark:bg-surface-700'"
          />
        </div>
      </div>

      <!-- MANAGE_SHIFTS を持たない副管理者には、操作できない理由を示す -->
      <ShiftManageNotice v-if="isDeputyWithoutManage" variant="deputy" />

      <!-- タブナビ -->
      <ShiftDetailTabs :schedule-id="scheduleId" :team-id="schedule.teamId" current="overview" :status="schedule?.status ?? null" />

      <!-- カレンダービュー -->
      <section>
        <h2 class="mb-3 text-base font-semibold text-surface-700 dark:text-surface-300">
          {{ t('shift.detail.calendarView') }}
        </h2>

        <div v-if="dateList.length === 0" class="text-sm text-surface-400">
          {{ t('shift.detail.noDate') }}
        </div>

        <div
          v-else
          class="overflow-x-auto rounded-xl border border-surface-200 dark:border-surface-700"
          data-testid="shift-overview-calendar"
        >
          <!-- table-fixed: 長いポジション名で表の最小幅が広がり、札（1/3 等）がコンテナ外へ切れるのを防ぐ -->
          <table class="w-full table-fixed border-collapse text-sm">
            <thead>
              <tr>
                <th
                  class="sticky left-0 w-28 bg-surface-50 px-3 py-2 text-left text-xs font-medium text-surface-500 dark:bg-surface-800"
                >
                  {{ t('shift.detail.colDate') }}
                </th>
                <th
                  class="bg-surface-50 px-3 py-2 text-left text-xs font-medium text-surface-500 dark:bg-surface-800"
                >
                  {{ t('shift.detail.colSlots') }}
                </th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="date in dateList"
                :key="date"
                class="border-t border-surface-100 dark:border-surface-700"
                :class="isWeekend(date) ? 'bg-blue-50/30 dark:bg-blue-900/10' : ''"
              >
                <!-- 日付列 -->
                <td class="sticky left-0 whitespace-nowrap bg-inherit px-3 py-2 font-medium">
                  <span>{{ formatDateShort(date) }}</span>
                  <span
                    class="ml-1 text-xs"
                    :class="isWeekend(date) ? 'text-blue-500' : 'text-surface-400'"
                  >
                    ({{ formatDayOfWeek(date) }})
                  </span>
                </td>

                <!-- スロット列 -->
                <td class="px-3 py-2">
                  <div v-if="slotsByDate.get(date)?.length" class="flex flex-wrap gap-1.5">
                    <NuxtLink
                      v-for="slot in slotsByDate.get(date)"
                      :key="slot.id"
                      :to="`/shift/${scheduleId}/edit`"
                      class="inline-flex max-w-full flex-wrap items-center gap-1 rounded-lg border px-2 py-0.5 text-xs transition-colors hover:border-primary"
                      :class="
                        isSlotUnderStaffed(slot)
                          ? 'border-red-300 bg-red-50 text-red-700 dark:border-red-700 dark:bg-red-900/20 dark:text-red-300'
                          : 'border-surface-200 bg-surface-50 text-surface-700 dark:border-surface-600 dark:bg-surface-800 dark:text-surface-300'
                      "
                    >
                      <span class="shrink-0 whitespace-nowrap"
                        >{{ formatTimeRange(slot.time.startTime, slot.time.endTime, locale) }}</span
                      >
                      <span v-if="slot.position.positionName" class="min-w-0 text-surface-400 [overflow-wrap:anywhere]"
                        >/{{ slot.position.positionName }}</span
                      >
                      <!-- 割当バッジ。サーバーが割当を伏せている間は人数を出さず中立表示にする -->
                      <span
                        v-if="slot.assignmentMasked"
                        class="shrink-0 whitespace-nowrap rounded bg-surface-100 px-1 font-medium text-surface-600 dark:bg-surface-700 dark:text-surface-300"
                        :title="$t('shift.slot.assignmentMaskedHint')"
                      >
                        {{ $t('shift.slot.assignmentHidden') }}
                      </span>
                      <span
                        v-else
                        class="shrink-0 whitespace-nowrap rounded px-1 font-medium"
                        :class="
                          isSlotUnderStaffed(slot)
                            ? 'bg-red-100 text-red-700 dark:bg-red-800 dark:text-red-200'
                            : 'bg-green-100 text-green-700 dark:bg-green-800 dark:text-green-200'
                        "
                      >
                        {{ slot.assignedUserIds.length }}/{{ slot.position.requiredCount }}
                      </span>
                    </NuxtLink>
                  </div>
                  <span v-else class="text-xs text-surface-300">—</span>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </template>

    <!-- タイトル編集ダイアログ -->
    <Dialog
      v-model:visible="showEditDialog"
      :header="t('shift.detail.editDialogTitle')"
      :style="{ width: '400px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('shift.index.formTitle') }}</label>
          <InputText v-model="editForm.title" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('shift.index.formNote') }}</label>
          <InputText v-model="editForm.note" class="w-full" />
        </div>
      </div>
      <template #footer>
        <Button :label="t('common.cancel')" text @click="showEditDialog = false" />
        <Button :label="t('common.save')" icon="pi pi-check" :loading="saving" @click="saveEdit" />
      </template>
    </Dialog>
    <ShiftPublishErrorDialog
      :info="publishError"
      :team-slug="publishErrorTeamSlug"
      @close="publishError = null"
    />
  </div>
</template>
