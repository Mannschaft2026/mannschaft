<script setup lang="ts">
import dayjs from 'dayjs'
import type {
  ShiftScheduleResponse,
  ShiftSlotResponse,
  ShiftPositionResponse,
  CreateShiftSlotRequest,
} from '~/types/shift'
import { formatCalendarWeekday, formatShiftCalendarDay, formatSpacedTimeRange } from '~/utils/localDate'
import { isSlotUnderStaffed } from '~/utils/shiftSlot'

definePageMeta({ middleware: 'auth' })

const { t, locale } = useI18n()
const route = useRoute()
const teamStore = useTeamStore()
const { getSchedule } = useShiftApi()
const { userTimezone } = useDatetime()
const { listSlots, deleteSlot, bulkCreateSlots } = useShiftSlotApi()
const { listPositions } = useShiftPositionApi()
const { listRequests } = useShiftRequestApi()
const { handleApiError } = useErrorHandler()
const { success } = useNotification()
const { captureQuiet } = useErrorReport()
const confirm = useConfirm()

const scheduleId = computed(() => Number(route.params.id))

// =====================================================
// データ取得
// =====================================================
const schedule = ref<ShiftScheduleResponse | null>(null)
const slots = ref<ShiftSlotResponse[]>([])
const positions = ref<ShiftPositionResponse[]>([])
const loading = ref(false)

// CMP-261125-2114: 管理操作はチーム ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN だけ（BE: ShiftManageAccessGate）。
// 判定は useShiftPermission に集約。権限はシフト表のチーム（myTeams から slug を引く）で取得する。SYSTEM_ADMIN は特別扱いしない。
const permissionTeamSlug = computed(
  () => teamStore.myTeams.find(tm => tm.id === schedule.value?.teamId)?.slug ?? null,
)
const { canManageShift: canManage, isDeputyWithoutManage, loadPermissions } = useShiftPermission(permissionTeamSlug, { autoLoad: false })
const canDeleteSlot = computed(() => canManage.value && ['DRAFT', 'COLLECTING', 'ADJUSTING'].includes(schedule.value?.status?.status ?? ''))

/** 取得失敗（空状態へ倒さず DashboardErrorState で出す。AC-E1〜E3） */
const loadError = ref<unknown>(null)

/** 重なりの相手を名前で示すためのメンバー一覧。取れなくても枠の編集は止めない（名前なしの文言になる） */
const members = ref<Array<{ userId: number; displayName: string }>>([])
const teamApi = useTeamApi()
async function loadMembers(): Promise<void> {
  const slug = permissionTeamSlug.value
  if (!slug) return
  try {
    const res = await teamApi.getMembers(slug, { size: 200 })
    members.value = res.data.map((m) => ({ userId: m.userId, displayName: m.displayName || String(m.userId) }))
  } catch (e) {
    members.value = []
    captureQuiet(e, { context: 'shift/[id]/edit: 重なり文言用のメンバー取得' })
  }
}

/** 鉛筆・ごみ箱のアイコンだけのボタンに付ける読み上げ名の差し込み値 */
function slotAriaParams(slot: ShiftSlotResponse) {
  return {
    date: formatDate(slot.time.slotDate),
    time: `${slot.time.startTime.slice(0, 5)}–${slot.time.endTime.slice(0, 5)}`,
  }
}

async function load() {
  loading.value = true
  loadError.value = null
  // schedule を先に取得してチームIDを得る
  try {
    const s = await getSchedule(scheduleId.value)
    schedule.value = s
    // 権限は取得失敗を「権限なし」に倒さず、エラー状態で見せる（再試行できる）
    const perm = await loadPermissions()
    if (!perm.ok) throw perm.error
    const [sl, pos] = await Promise.all([
      listSlots(scheduleId.value),
      listPositions(s.teamId),
    ])
    schedule.value = s
    slots.value = sl
    positions.value = pos
    void loadMembers()
  } catch (error) {
    schedule.value = null
    slots.value = []
    loadError.value = error
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  await teamStore.fetchMyTeams()
  await load()
})

// =====================================================
// スロット個別編集
// =====================================================
const showSlotDialog = ref(false)
const editingSlot = ref<ShiftSlotResponse | null>(null)

function openCreateSlot() {
  editingSlot.value = null
  showSlotDialog.value = true
}

function openEditSlot(slot: ShiftSlotResponse) {
  editingSlot.value = slot
  showSlotDialog.value = true
}

function handleSlotSaved(slot: ShiftSlotResponse) {
  const idx = slots.value.findIndex((s) => s.id === slot.id)
  if (idx >= 0) {
    slots.value[idx] = slot
  } else {
    slots.value.push(slot)
  }
  // 日付順でソート
  slots.value.sort((a, b) => a.time.slotDate.localeCompare(b.time.slotDate) || a.time.startTime.localeCompare(b.time.startTime))
}

/**
 * 枠の編集が 409（重なり SHIFT_042・版競合など）で保存できなかった後は、枠一覧を取り直す
 * （盤面 useShiftBoard の「失敗後の枠再取得」と同じ作法）。再取得の失敗は元の操作エラーの通知を隠さず、記録だけ残す。
 */
async function reloadSlotsAfterConflict(): Promise<void> {
  try {
    const fresh = await listSlots(scheduleId.value)
    slots.value = fresh
    // 開いたままのダイアログが古い枠を持ち続けないよう、編集中の枠も最新に差し替える（入力中のフォームは消さない）
    const editingId = editingSlot.value?.id
    if (editingId != null) {
      editingSlot.value = fresh.find((s) => s.id === editingId) ?? editingSlot.value
    }
  } catch (reloadError) {
    captureQuiet(reloadError, { context: 'shift/[id]/edit: 枠編集の 409 後の枠再取得' })
  }
}

const deletingSlotId = ref<number | null>(null)

// 確認文言のために希望件数を取得中の枠ID（取得待ちの間の二重起動を防ぐ）
const checkingSlotId = ref<number | null>(null)

/**
 * 枠削除の確認文言を組み立てる。
 * 希望件数は slotId 一致のみ数える（slotId が null の日単位希望は枠削除で消えない）。
 * 希望は他メンバーが随時提出・取消するため画面読込時のキャッシュは古くなりうる。
 * そのためダイアログを開く都度取得し、古い件数を出さない。
 * 取得失敗時は件数を出さない安全側の文言で続行する（削除自体は妨げない）。
 */
async function buildDeleteConfirmMessage(slot: ShiftSlotResponse): Promise<string> {
  let requestCount: number
  try {
    const requests = await listRequests(scheduleId.value)
    requestCount = requests.filter((r) => r.slotId === slot.id).length
  } catch (error) {
    handleApiError(error)
    return t('shift.slot.deleteConfirmUnknown')
  }
  // 割当が伏せられている場合（assignmentMasked）は割当件数を出さない
  const assignmentCount = slot.assignmentMasked ? 0 : slot.assignedUserIds.length
  if (requestCount > 0 && assignmentCount > 0) {
    return t('shift.slot.deleteConfirmBoth', { requests: requestCount, assignments: assignmentCount })
  }
  if (requestCount > 0) return t('shift.slot.deleteConfirmRequestsOnly', { requests: requestCount })
  if (assignmentCount > 0) return t('shift.slot.deleteConfirmAssignmentsOnly', { assignments: assignmentCount })
  return t('shift.slot.deleteConfirmPlain')
}

async function confirmDeleteSlot(slotId: number) {
  if (!canDeleteSlot.value || deletingSlotId.value !== null || checkingSlotId.value !== null) return
  const slot = slots.value.find((s) => s.id === slotId)
  if (!slot) return
  checkingSlotId.value = slotId
  let message: string
  try {
    message = await buildDeleteConfirmMessage(slot)
  } finally {
    checkingSlotId.value = null
  }
  if (!canDeleteSlot.value) return
  confirm.require({
    message,
    header: t('shift.slot.deleteTitle'),
    icon: 'pi pi-exclamation-triangle',
    rejectLabel: t('common.cancel'),
    acceptLabel: t('shift.action.delete'),
    acceptClass: 'p-button-danger',
    accept: () => handleDeleteSlot(slotId),
  })
}

async function handleDeleteSlot(slotId: number) {
  if (!canDeleteSlot.value || deletingSlotId.value !== null) return
  deletingSlotId.value = slotId
  try {
    await deleteSlot(slotId)
    slots.value = slots.value.filter((s) => s.id !== slotId)
    success(t('shift.slot.deleteSuccess'))
  } catch (error) {
    handleApiError(error)
  } finally {
    deletingSlotId.value = null
  }
}

// =====================================================
// 一括作成ダイアログ
// =====================================================
const showBulkDialog = ref(false)
const bulkCreating = ref(false)

interface BulkForm {
  fromDate: string
  toDate: string
  startTime: string
  endTime: string
  positionId: number | null
  requiredCount: number
  /** 曜日フィルタ（0=日 〜 6=土、空配列=全て） */
  dayOfWeeks: number[]
}

const bulkForm = ref<BulkForm>({
  fromDate: '',
  toDate: '',
  startTime: '09:00',
  endTime: '17:00',
  positionId: null,
  requiredCount: 1,
  dayOfWeeks: [],
})

/** 曜日の絞り込みの選択肢。表示名は日曜始まりの基準週（2026-11-01 は日曜日）から求める */
const dayOfWeekOptions = computed(() =>
  Array.from({ length: 7 }, (_, dow) => ({
    label: formatCalendarWeekday(`2026-11-0${dow + 1}`, locale.value),
    value: dow,
  })),
)

const positionOptions = computed(() => [
  { label: t('shift.slot.noPosition'), value: null as number | null },
  ...positions.value.map((p) => ({ label: p.name, value: p.id as number | null })),
])

async function handleBulkCreate() {
  if (!showBulkDialog.value || !bulkForm.value.fromDate || !bulkForm.value.toDate || bulkCreating.value) return
  bulkCreating.value = true
  try {
    // 日付範囲を展開してスロット配列を生成
    const generatedSlots: CreateShiftSlotRequest[] = []
    const cur = new Date(bulkForm.value.fromDate)
    const end = new Date(bulkForm.value.toDate)
    while (cur <= end) {
      const dow = cur.getDay()
      const shouldInclude =
        bulkForm.value.dayOfWeeks.length === 0 || bulkForm.value.dayOfWeeks.includes(dow)
      if (shouldInclude) {
        generatedSlots.push({
          slotDate: dayjs(cur).tz(userTimezone.value).format('YYYY-MM-DD'),
          startTime: bulkForm.value.startTime,
          endTime: bulkForm.value.endTime,
          positionId: bulkForm.value.positionId ?? undefined,
          requiredCount: bulkForm.value.requiredCount,
        })
      }
      cur.setDate(cur.getDate() + 1)
    }
    if (generatedSlots.length === 0) {
      return
    }
    const created = await bulkCreateSlots(scheduleId.value, { slots: generatedSlots })
    slots.value.push(...created)
    slots.value.sort((a, b) => a.time.slotDate.localeCompare(b.time.slotDate) || a.time.startTime.localeCompare(b.time.startTime))
    success(t('shift.slot.bulkCreateSuccess', { count: created.length }))
    showBulkDialog.value = false
  } catch (error) {
    handleApiError(error)
  } finally {
    bulkCreating.value = false
  }
}

// =====================================================
// ソート済みスロット（日付 → 開始時刻順）
// =====================================================
const sortedSlots = computed(() =>
  [...slots.value].sort(
    (a, b) => a.time.slotDate.localeCompare(b.time.slotDate) || a.time.startTime.localeCompare(b.time.startTime),
  ),
)

function formatDate(dateStr: string): string {
  return formatShiftCalendarDay(dateStr, locale.value)
}
</script>

<template>
  <div class="mx-auto max-w-5xl px-4 py-6">
    <!-- ナビゲーション -->
    <div class="mb-4 flex items-center gap-2">
      <BackButton :to="`/shift/${scheduleId}`" class="shrink-0 whitespace-nowrap" />
      <h1 class="text-xl font-bold text-surface-800 dark:text-surface-100">
        {{ schedule?.content.title ?? '...' }}
      </h1>
      <ShiftStatusBadge v-if="schedule" :status="schedule.status.status" class="shrink-0 whitespace-nowrap" />
    </div>

    <DashboardErrorState
      v-if="loadError"
      :error="loadError"
      testid="shift-load-error"
      @retry="load"
    />

    <PageLoading v-else-if="loading" />

    <template v-else>
      <!-- タブ -->
      <ShiftDetailTabs :schedule-id="scheduleId" :team-id="schedule?.teamId ?? null" current="edit" :status="schedule?.status ?? null" />

      <!-- MANAGE_SHIFTS を持たない副管理者には、操作できない理由を示す -->
      <ShiftManageNotice v-if="isDeputyWithoutManage" variant="deputy" />

      <!-- アクションバー -->
      <div v-if="canManage" class="mb-4 flex flex-wrap gap-2">
        <Button
          icon="pi pi-plus"
          :label="t('shift.slot.createTitle')"
          size="small"
          @click="openCreateSlot"
        />
        <Button
          icon="pi pi-list"
          :label="t('shift.slot.bulkCreate')"
          severity="secondary"
          size="small"
          @click="showBulkDialog = true"
        />
      </div>

      <!-- スロット一覧 -->
      <div v-if="sortedSlots.length === 0">
        <DashboardEmptyState icon="pi pi-table" :message="t('shift.slot.noSlot')" />
      </div>

      <div v-else class="space-y-2">
        <div
          v-for="slot in sortedSlots"
          :key="slot.id"
          class="flex flex-wrap items-center gap-x-3 gap-y-2 rounded-lg border border-surface-200 bg-surface-0 px-4 py-3 dark:border-surface-700 dark:bg-surface-900"
        >
          <!-- 日付 -->
          <div class="w-24 shrink-0">
            <p class="text-sm font-medium text-surface-700 dark:text-surface-200">
              {{ formatDate(slot.time.slotDate) }}
            </p>
          </div>

          <!-- 時間・ポジション -->
          <div class="min-w-[9rem] flex-1">
            <p class="whitespace-nowrap text-sm font-medium">
              {{ formatSpacedTimeRange(slot.time.startTime, slot.time.endTime, locale) }}
            </p>
            <p v-if="slot.position.positionName" class="break-words text-xs text-surface-500">
              {{ slot.position.positionName }}
            </p>
          </div>

          <!-- 割当状況。サーバーが割当を伏せている間は人数を出さず中立表示にする -->
          <div class="shrink-0 text-center">
            <span
              v-if="slot.assignmentMasked"
              class="shrink-0 whitespace-nowrap rounded-full bg-surface-100 px-2 py-0.5 text-xs font-medium text-surface-600 dark:bg-surface-700 dark:text-surface-300"
              :title="t('shift.slot.assignmentMaskedHint')"
            >
              {{ t('shift.slot.assignmentHidden') }}
            </span>
            <span
              v-else
              class="rounded-full px-2 py-0.5 text-xs font-medium"
              :class="
                isSlotUnderStaffed(slot)
                  ? 'bg-red-100 text-red-700 dark:bg-red-900/30 dark:text-red-300'
                  : 'bg-green-100 text-green-700 dark:bg-green-900/30 dark:text-green-300'
              "
            >
              {{ slot.assignedUserIds.length }} / {{ slot.position.requiredCount }}
            </span>
            <p v-if="!slot.assignmentMasked" class="mt-0.5 text-xs text-surface-400">
              {{ t('shift.slot.assigned') }}
            </p>
          </div>

          <!-- 操作 -->
          <div v-if="canManage" class="flex gap-1">
            <Button
              icon="pi pi-pencil"
              :aria-label="t('shift.slot.editAria', slotAriaParams(slot))"
              text
              rounded
              size="small"
              @click="openEditSlot(slot)"
            />
            <Button
              v-if="canDeleteSlot"
              icon="pi pi-trash"
              :aria-label="t('shift.slot.deleteAria', slotAriaParams(slot))"
              text
              rounded
              size="small"
              severity="danger"
              :disabled="deletingSlotId !== null || checkingSlotId !== null"
              @click="confirmDeleteSlot(slot.id)"
            />
          </div>
        </div>
      </div>
    </template>

    <!-- スロット編集ダイアログ -->
    <ShiftSlotEditDialog
      v-model:visible="showSlotDialog"
      :slot-data="editingSlot"
      :schedule-id="scheduleId"
      :positions="positions"
      :members="members"
      @saved="handleSlotSaved"
      @conflict="reloadSlotsAfterConflict"
    />

    <!-- 一括作成ダイアログ -->
    <Dialog
      v-model:visible="showBulkDialog"
      :header="t('shift.slot.bulkCreate')"
      :style="{ width: '520px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <!-- 日付範囲 -->
        <div class="grid grid-cols-2 gap-3">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ t('shift.index.fromDate') }}</label>
            <InputText v-model="bulkForm.fromDate" type="date" class="w-full" />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ t('shift.index.toDate') }}</label>
            <InputText v-model="bulkForm.toDate" type="date" class="w-full" />
          </div>
        </div>

        <!-- 曜日フィルタ -->
        <div>
          <label class="mb-2 block text-sm font-medium">{{ t('shift.slot.dayOfWeek') }}</label>
          <div class="flex flex-wrap gap-2">
            <button
              v-for="opt in dayOfWeekOptions"
              :key="opt.value"
              class="rounded-full border-2 px-3 py-1 text-sm font-medium transition-all"
              :class="
                bulkForm.dayOfWeeks.includes(opt.value)
                  ? 'border-primary bg-primary/10 text-primary'
                  : 'border-surface-200 text-surface-500 dark:border-surface-600'
              "
              @click="
                bulkForm.dayOfWeeks.includes(opt.value)
                  ? (bulkForm.dayOfWeeks = bulkForm.dayOfWeeks.filter((d) => d !== opt.value))
                  : bulkForm.dayOfWeeks.push(opt.value)
              "
            >
              {{ opt.label }}
            </button>
          </div>
          <p class="mt-1 text-xs text-surface-400">{{ t('shift.slot.dayOfWeekHint') }}</p>
        </div>

        <!-- 時間帯 -->
        <div class="grid grid-cols-2 gap-3">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ t('shift.slot.startTime') }}</label>
            <InputText v-model="bulkForm.startTime" type="time" class="w-full" />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ t('shift.slot.endTime') }}</label>
            <InputText v-model="bulkForm.endTime" type="time" class="w-full" />
          </div>
        </div>

        <!-- ポジション -->
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('shift.slot.position') }}</label>
          <Select
            v-model="bulkForm.positionId"
            :options="positionOptions"
            option-label="label"
            option-value="value"
            class="w-full"
          />
        </div>

        <!-- 必要人数 -->
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('shift.slot.requiredCount') }}</label>
          <InputNumber v-model="bulkForm.requiredCount" :min="1" :max="99" class="w-full" />
        </div>
      </div>

      <template #footer>
        <Button :label="t('common.cancel')" text @click="showBulkDialog = false" />
        <Button
          :label="t('button.create')"
          icon="pi pi-check"
          :loading="bulkCreating"
          :disabled="!bulkForm.fromDate || !bulkForm.toDate"
          @click="handleBulkCreate"
        />
      </template>
    </Dialog>
  </div>
</template>
