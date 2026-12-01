<script setup lang="ts">
import type {
  ShiftScheduleResponse,
  ShiftScheduleStatus,
  ShiftRequestSummaryResponse,
  CreateShiftScheduleRequest,
} from '~/types/shift'
import { toLocalDateTimeString } from '~/utils/localDate'
import { filterShiftReadableTeams } from '~/utils/shiftTeamRole'

definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const teamStore = useTeamStore()
const { listSchedules, createSchedule } = useShiftApi()
const { getRequestSummary } = useShiftRequestApi()
const { handleApiError } = useErrorHandler()
const { success } = useNotification()

const showGuide = ref(false)

// =====================================================
// チーム選択
// =====================================================
const selectedTeamId = ref<number | null>(null)

/**
 * チーム選択セレクトの選択肢＝「自分が所属し、かつシフトを参照できるチーム」。
 *
 * 管理ロールでは絞らない。一般メンバーも COLLECTING / ADJUSTING のシフト表を閲覧できる
 * 仕様（CMP-260826-2127）であり、ここを ADMIN 系に絞ると MEMBER として所属するチームを
 * 選べず、シフト一覧そのものに到達できなくなるため。作成・編集ボタンの出し分けは
 * 選択肢ではなく canManage が担う。
 *
 * 一方で myTeams をそのまま出すこともできない。`GET /me/teams` は user_roles と memberships の
 * <b>和集合</b>であり「一覧に出る＝その機能を使える」ではないためである。シフト参照の認可は
 * BE の ShiftScheduleService#checkTeamReadAccess が持ち、
 *   - membership が無い（純 GUEST は user_roles 由来で membership を持たない）→ isMember false で 403
 *   - membership の role_kind が SUPPORTER → isSupporter true で 403
 * となる。そこで SUPPORTER / GUEST を除く（memberships.role_kind は MEMBER / SUPPORTER の2値。
 * GUEST は user_roles 側の権限ロール）。ただし /me/teams の role は強い方の一つだけを返すため、
 * BE の判定と完全には一致せず、緩い方向にずれる残差がある（詳細は utils/shiftTeamRole.ts）。
 *
 * 絞らないと「選択肢には出るのに、選ぶと一覧取得が 403 で失敗する」組み合わせが生じる。
 * 同じ集合のズレは CalendarLayerService の Javadoc にも
 * 「GET /me/teams の一覧には出るのに色を設定すると 403」という前例として記録されている。
 */
const selectableTeams = computed(() => filterShiftReadableTeams(teamStore.myTeams))

// CMP-261125-2114: 作成・編集の権限は、選択中のチームでの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN だけ
// （BE: ShiftManageAccessGate）。希望サマリー（提出状況）の閲覧は、これに加えて閲覧切替が ON の副管理者にも許される。
// 判定は useShiftPermission に集約する。一覧の ADMIN 系ロール（myTeams の role）では判定しない。
const selectedTeamSlug = computed(
  () => teamStore.myTeams.find(tm => tm.id === selectedTeamId.value)?.slug ?? null,
)
const { canManageShift: canManage, canViewShift, isDeputyWithoutManage, isScopeAdmin, loadPermissions } = useShiftPermission(selectedTeamSlug, { autoLoad: false })

// =====================================================
// フィルタ
// =====================================================
const statusFilter = ref<ShiftScheduleStatus | null>(null)
const fromDate = ref('')
const toDate = ref('')

const statusOptions = computed(() => [
  { label: t('shift.status.draft'), value: 'DRAFT' as ShiftScheduleStatus },
  { label: t('shift.status.collecting'), value: 'COLLECTING' as ShiftScheduleStatus },
  { label: t('shift.status.adjusting'), value: 'ADJUSTING' as ShiftScheduleStatus },
  { label: t('shift.status.published'), value: 'PUBLISHED' as ShiftScheduleStatus },
  { label: t('shift.status.archived'), value: 'ARCHIVED' as ShiftScheduleStatus },
])

// =====================================================
// データ
// =====================================================
const schedules = ref<ShiftScheduleResponse[]>([])
const summaryMap = ref<Map<number, ShiftRequestSummaryResponse>>(new Map())
const loading = ref(false)

const filteredSchedules = computed(() => {
  if (!statusFilter.value) return schedules.value
  return schedules.value.filter((s) => s.status.status === statusFilter.value)
})

async function load() {
  if (!selectedTeamId.value) return
  loading.value = true
  try {
    schedules.value = await listSchedules(
      String(selectedTeamId.value),
      fromDate.value || undefined,
      toDate.value || undefined,
    )
    // サマリー（提出状況）は BE が管理者の閲覧専用のため、閲覧できる人のときだけ取得する（会員で 403 を出さない）。
    // 権限の取得失敗は「権限なし」に倒して握りつぶさず、通知する。
    const perm = await loadPermissions()
    if (!perm.ok) handleApiError(perm.error)
    const summaryEntries = perm.ok && canViewShift.value
      ? await Promise.allSettled(
        schedules.value.map(async (s) => {
          const summary = await getRequestSummary(s.id)
          return { id: s.id, summary }
        }),
      )
      : []
    summaryMap.value = new Map(
      summaryEntries
        .filter(
          (r): r is PromiseFulfilledResult<{ id: number; summary: ShiftRequestSummaryResponse }> =>
            r.status === 'fulfilled',
        )
        .map((r) => [r.value.id, r.value.summary]),
    )
  } catch (error) {
    handleApiError(error)
  } finally {
    loading.value = false
  }
}

watch(selectedTeamId, () => load())

onMounted(async () => {
  await teamStore.fetchMyTeams()
  if (selectableTeams.value.length > 0 && selectableTeams.value[0]) {
    selectedTeamId.value = selectableTeams.value[0].id
  }
})

// =====================================================
// 新規作成ダイアログ
// =====================================================
const showCreateDialog = ref(false)
const creating = ref(false)

interface CreateForm {
  title: string
  startDate: string
  endDate: string
  requestDeadline: Date | null
  note: string
}

const createForm = ref<CreateForm>({
  title: '',
  startDate: '',
  endDate: '',
  requestDeadline: null,
  note: '',
})

// 締切 DatePicker の手入力検証（不正入力は黙って空にせず、エラー表示して送信を止める）
const deadlineInvalid = ref(false)
// カレンダー選択直前の値（日付だけ選んだ初回かを判定する）
let deadlineBeforeSelect: Date | null = null
const DEADLINE_TEXT = /^(\d{4})\/(\d{1,2})\/(\d{1,2})(?:\s+(\d{1,2}):(\d{2}))?$/

/** 手入力文字列が実在する日時なら true（空は「締切なし」で有効）。 */
function isValidDeadlineText(text: string): boolean {
  const trimmed = text.trim()
  if (trimmed === '') return true
  const m = DEADLINE_TEXT.exec(trimmed)
  if (!m) return false
  const [y, mo, d, h, mi] = [m[1], m[2], m[3], m[4] ?? '0', m[5] ?? '0'].map(Number) as [
    number,
    number,
    number,
    number,
    number,
  ]
  if (h > 23 || mi > 59) return false
  const date = new Date(y, mo - 1, d, h, mi)
  return date.getFullYear() === y && date.getMonth() === mo - 1 && date.getDate() === d
}

function onDeadlineTextInput(text: string) {
  deadlineInvalid.value = !isValidDeadlineText(text)
}

function onDeadlineInput(event: Event) {
  onDeadlineTextInput((event.target as HTMLInputElement | null)?.value ?? '')
}

function onDeadlineBlur(event: { value?: string }) {
  onDeadlineTextInput(event.value ?? '')
}

function onDeadlineUpdate(value: Date | Date[] | (Date | null)[] | null | undefined) {
  deadlineBeforeSelect = createForm.value.requestDeadline
  createForm.value.requestDeadline = value instanceof Date ? value : null
  deadlineInvalid.value = false
}

/** 日付だけ選んだ初回は、現在時刻ではなくその日の終わり（23:59）を既定にする。 */
function onDeadlineDateSelect(value: Date) {
  if (deadlineBeforeSelect === null && value instanceof Date) {
    const d = new Date(value.getFullYear(), value.getMonth(), value.getDate(), 23, 59)
    createForm.value.requestDeadline = d
  }
}

async function handleCreate() {
  if (deadlineInvalid.value) return
  if (
    !selectedTeamId.value ||
    !createForm.value.title ||
    !createForm.value.startDate ||
    !createForm.value.endDate
  ) {
    return
  }
  if (creating.value) return
  creating.value = true
  try {
    const payload: CreateShiftScheduleRequest = {
      title: createForm.value.title.trim(),
      startDate: createForm.value.startDate,
      endDate: createForm.value.endDate,
      requestDeadline: createForm.value.requestDeadline
        ? toLocalDateTimeString(createForm.value.requestDeadline)
        : undefined,
      note: createForm.value.note.trim() || undefined,
    }
    await createSchedule(String(selectedTeamId.value), payload)
    success(t('shift.index.createSuccess'))
    showCreateDialog.value = false
    createForm.value = { title: '', startDate: '', endDate: '', requestDeadline: null, note: '' }
    deadlineInvalid.value = false
    await load()
  } catch (error) {
    handleApiError(error)
  } finally {
    creating.value = false
  }
}

function openDetail(scheduleId: number) {
  navigateTo(`/shift/${scheduleId}`)
}
</script>

<template>
  <div class="mx-auto max-w-6xl px-4 py-8">
    <!-- ヘッダー -->
    <PageHeader :title="t('shift.index.title')" help @help="showGuide = true">
      <template #actions>
        <Button
          v-if="canManage"
          icon="pi pi-plus"
          :label="t('shift.index.createNew')"
          class="min-h-11 min-w-11"
          @click="showCreateDialog = true"
        />
      </template>
    </PageHeader>

    <!-- MANAGE_SHIFTS を持たない副管理者には、操作できない理由を示す -->
    <ShiftManageNotice v-if="isDeputyWithoutManage" variant="deputy" />
    <!-- 管理者が最初に開く画面。副管理者への権限付与の手順を告知する（閉じられる） -->
    <ShiftManageNotice v-else-if="isScopeAdmin" variant="admin" :team-slug="selectedTeamSlug" />

    <!-- フィルタバー -->
    <div class="mb-6 flex flex-wrap items-center gap-3">
      <!-- チーム選択 -->
      <Select
        v-model="selectedTeamId"
        :options="selectableTeams"
        option-label="name"
        option-value="id"
        :placeholder="t('shift.index.selectTeam')"
        class="min-w-[180px] field-bordered"
      />

      <!-- ステータスフィルタ -->
      <Select
        v-model="statusFilter"
        :options="statusOptions"
        option-label="label"
        option-value="value"
        show-clear
        :placeholder="t('shift.status.all')"
        :aria-label="t('shift.index.statusFilterLabel')"
        class="min-w-[140px] field-bordered"
      />

      <!-- 期間フィルタ -->
      <InputText
        v-model="fromDate"
        type="date"
        :placeholder="t('shift.index.fromDate')"
        :aria-label="t('shift.index.fromDate')"
        class="w-40 min-w-[9.5rem] field-bordered"
      />
      <span class="text-surface-400">〜</span>
      <InputText
        v-model="toDate"
        type="date"
        :placeholder="t('shift.index.toDate')"
        :aria-label="t('shift.index.toDate')"
        class="w-40 min-w-[9.5rem] field-bordered"
      />
      <Button
        icon="pi pi-search"
        :label="t('common.search')"
        severity="secondary"
        class="field-bordered"
        @click="load"
      />
    </div>

    <!-- ローディング -->
    <PageLoading v-if="loading" />

    <!-- 空状態 -->
    <DashboardEmptyState
      v-else-if="filteredSchedules.length === 0"
      icon="pi pi-table"
      :message="t('shift.index.noSchedule')"
    />

    <!-- スケジュール一覧 -->
    <div v-else class="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-3">
      <ShiftScheduleCard
        v-for="schedule in filteredSchedules"
        :key="schedule.id"
        :schedule="schedule"
        :summary="summaryMap.get(schedule.id) ?? null"
        @click="openDetail"
      />
    </div>

    <!-- 新規作成ダイアログ -->
    <Dialog
      v-model:visible="showCreateDialog"
      :header="t('shift.index.createDialog')"
      :style="{ width: '480px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('shift.index.formTitle') }}</label>
          <InputText
            v-model="createForm.title"
            class="min-h-11 w-full text-base"
            :placeholder="t('shift.index.formTitlePlaceholder')"
          />
        </div>
        <div class="grid grid-cols-2 gap-3">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ t('shift.index.formStart') }}</label>
            <InputText
              v-model="createForm.startDate"
              type="date"
              class="min-h-11 w-full text-base"
            />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ t('shift.index.formEnd') }}</label>
            <InputText v-model="createForm.endDate" type="date" class="min-h-11 w-full text-base" />
          </div>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('shift.index.formDeadline') }}</label>
          <DatePicker
            :model-value="createForm.requestDeadline"
            date-format="yy/mm/dd"
            show-time
            hour-format="24"
            class="w-full"
            input-class="min-h-11 text-base"
            :invalid="deadlineInvalid"
            @update:model-value="onDeadlineUpdate"
            @date-select="onDeadlineDateSelect"
            @input="onDeadlineInput"
            @blur="onDeadlineBlur"
          />
          <small v-if="deadlineInvalid" class="mt-1 block text-sm text-red-600" role="alert">{{
            t('shift.index.formDeadlineInvalid')
          }}</small>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('shift.index.formNote') }}</label>
          <InputText
            v-model="createForm.note"
            class="min-h-11 w-full text-base"
            :placeholder="t('shift.index.formNotePlaceholder')"
          />
        </div>
      </div>
      <template #footer>
        <Button
          :label="t('common.cancel')"
          class="min-h-11 min-w-11"
          text
          @click="showCreateDialog = false"
        />
        <Button
          :label="t('button.create')"
          icon="pi pi-check"
          class="min-h-11 min-w-11"
          :loading="creating"
          :disabled="!createForm.title || !createForm.startDate || !createForm.endDate"
          @click="handleCreate"
        />
      </template>
    </Dialog>

    <ShiftGuideModal v-model:visible="showGuide" />
  </div>
</template>
