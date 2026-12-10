<script setup lang="ts">
import ShiftReminderButton from './ShiftReminderButton.vue'
import ShiftPublishErrorDialog from './ShiftPublishErrorDialog.vue'
import type { ShiftScheduleResponse } from '~/types/shift'
import { isAcceptingShiftRequests } from '~/utils/shiftStatus'
import { canTransitionShiftSchedule } from '~/utils/shiftStatusTransition'
import { formatNumericLocalDate } from '~/utils/localDate'
import { parseShiftPublishError, type ShiftPublishErrorInfo } from '~/utils/shiftPublishError'

const props = defineProps<{
  /** バックエンドAPIが要求するチームの数値ID。 */
  teamId: number
  /** シフトボードへの遷移に使うURL識別子。 */
  teamSlug: string
  canManage: boolean
  /**
   * シフトボードへの導線を出してよいか（当該チームの ADMIN / DEPUTY_ADMIN）。
   * 省略時は出さない（既存の利用箇所を壊さないため既定 false）。
   */
  canManageBoard?: boolean
  /**
   * 変更依頼画面への導線を出してよいか（当該チームの MEMBER 以上。SUPPORTER は出さない）。
   * 受付外（PUBLISHED 以降）でも既存依頼の閲覧・取り下げのために導線は残す。
   */
  canRequestChange?: boolean
}>()

const emit = defineEmits<{
  select: [scheduleId: number]
  create: []
}>()

const { t, locale } = useI18n()
const shiftApi = useShiftApi()
const notification = useNotification()
const { confirmPublish, confirmArchive } = useShiftScheduleTransitionConfirm()

const schedules = ref<ShiftScheduleResponse[]>([])
const loading = ref(true)
const loadFailed = ref(false)
const { handleApiError } = useErrorHandler()
const { markIfDenied } = useScopeNotFound()
/** 公開が拒否されたときの案内（時給未設定 400 / 競合 409）。null なら非表示。 */
const publishError = ref<ShiftPublishErrorInfo | null>(null)

// CMP-260826-2127 / AC-15: 「どのシフト表を出すか」はサーバーが決める。
// かつてここで非管理者に PUBLISHED のみを出していたが、BE 側で未公開シフト表を
// 返さないようにしたため、FE 側の絞り込みは冗長であり規則の二重化になる。
// （ステータスバッジ statusConfig は表示であって判定ではないので残す。）
const visibleSchedules = computed(() => schedules.value)

// ステータスバッジの表示定義。ラベルは i18n キー経由で引く（直書き禁止）。
// CMP-260826-2127 / AC-15 で非管理者にも COLLECTING / ADJUSTING / ARCHIVED が
// 並ぶようになったため、日本語以外のロケールで新たに見える状態名が
// 未翻訳になっていた。キーは pages/shift/index.vue の statusOptions と共通。
const statusConfig = computed<Record<string, { label: string; severity: string }>>(() => ({
  DRAFT: { label: t('shift.status.draft'), severity: 'secondary' },
  COLLECTING: { label: t('shift.status.collecting'), severity: 'info' },
  ADJUSTING: { label: t('shift.status.adjusting'), severity: 'warn' },
  PUBLISHED: { label: t('shift.status.published'), severity: 'success' },
  ARCHIVED: { label: t('shift.status.archived'), severity: 'contrast' },
}))

async function load() {
  loading.value = true
  loadFailed.value = false
  try {
    const data = await shiftApi.listSchedules(props.teamId)
    schedules.value = data
  } catch (error) {
    schedules.value = []
    // 非在籍・権限なし（403/404）は共通の「見つかりません」へ。トーストも再試行も出さない（CMP-261010-1814）
    if (markIfDenied(error)) return
    loadFailed.value = true
    handleApiError(error, t('shift.scheduleList.fetchContext'))
  } finally {
    loading.value = false
  }
}

/**
 * 公開・アーカイブの共通処理。確認（useShiftScheduleTransitionConfirm）→ 遷移 → 再読込。
 * 失敗は握りつぶさず利用者に見せる（CMP-261203-1211 / 1212）。
 */
async function publish(id: number) {
  if (!(await confirmPublish(id))) return
  try {
    await shiftApi.transitionStatus(id, 'PUBLISHED')
  } catch (error) {
    const info = parseShiftPublishError(error)
    if (!info) {
      handleApiError(error, t('shift.scheduleList.publishContext'))
      return
    }
    publishError.value = info
    // 競合（409）は表示が古い可能性が高いので、案内と同時に最新の状態へ読み込み直す。
    if (info.kind === 'conflict') await load()
    return
  }
  notification.success(t('shift.notification.publishSuccess'))
  await load()
}

async function archive(id: number) {
  if (!(await confirmArchive(id))) return
  try {
    await shiftApi.transitionStatus(id, 'ARCHIVED')
  } catch (error) {
    handleApiError(error, t('shift.scheduleList.archiveContext'))
    // 409（SHIFT_012）は表示が古い（他の管理者が先に状態を変えた）可能性が高いので読み込み直す。
    await load()
    return
  }
  notification.success(t('shift.scheduleList.archived'))
  await load()
}

/**
 * 行クリック（1日ずつ入力する希望ダイアログ）。
 * 受付終了のシフト表では BE に必ず弾かれるため開かせない。
 */
function onRowClick(s: ShiftScheduleResponse) {
  if (!isAcceptingShiftRequests(s)) return
  emit('select', s.id)
}

function goToBulkRequest() {
  navigateTo('/my/shift-request')
}

/** 枠編集画面（シフト枠の作成・編集の唯一の画面）へ。表示は canManage（ADMIN / DEPUTY_ADMIN）のみ。 */
function goToEdit(scheduleId: number) {
  navigateTo(`/shift/${scheduleId}/edit`)
}

function goToChangeRequests(scheduleId: number) {
  navigateTo(`/teams/${props.teamSlug}/shifts/${scheduleId}/change-requests`)
}

function goToBoard(scheduleId: number) {
  navigateTo(`/teams/${props.teamSlug}/shifts/${scheduleId}/board`)
}

defineExpose({ refresh: load })
onMounted(load)
</script>

<template>
  <div>
    <div class="mb-4 flex items-center justify-between">
      <h3 class="text-lg font-semibold">{{ t('shift.page.tabSchedules') }}</h3>
      <Button
        v-if="canManage"
        :label="t('shift.index.createNew')"
        icon="pi pi-plus"
        size="small"
        @click="emit('create')"
      />
    </div>
    <div v-if="loading"><Skeleton v-for="i in 3" :key="i" height="4rem" class="mb-2" /></div>
    <div v-else-if="loadFailed" class="py-8 text-center">
      <p class="text-sm text-surface-500">{{ t('common.scopeShell.load_error_body') }}</p>
      <Button
        class="mt-3"
        :label="t('common.scopeShell.retry')"
        icon="pi pi-refresh"
        size="small"
        outlined
        @click="load"
      />
    </div>
    <div v-else-if="visibleSchedules.length > 0" class="space-y-2">
      <div
        v-for="s in visibleSchedules"
        :key="s.id"
        class="rounded-lg border border-surface-300 p-4 transition-shadow hover:shadow-md dark:border-surface-600"
        :class="isAcceptingShiftRequests(s) ? 'cursor-pointer' : 'cursor-default'"
        @click="onRowClick(s)"
      >
        <div class="flex items-center justify-between">
          <div>
            <p class="font-medium">{{ s.content.title }}</p>
            <p class="text-xs text-surface-500">
              {{ formatNumericLocalDate(s.period.startDate, locale) }} 〜 {{ formatNumericLocalDate(s.period.endDate, locale) }}
            </p>
          </div>
          <div class="flex items-center gap-2">
            <Tag
              :value="statusConfig[s.status.status]?.label ?? s.status.status"
              :severity="statusConfig[s.status.status]?.severity ?? 'secondary'"
              rounded
            />
            <div v-if="canManage" class="flex gap-1" @click.stop>
              <Button
                v-if="canTransitionShiftSchedule(s.status.status, 'PUBLISHED')"
                v-tooltip="t('shift.scheduleList.tooltipPublish')"
                icon="pi pi-send"
                text
                rounded
                size="small"
                @click="publish(s.id)"
              />
              <Button
                v-if="canTransitionShiftSchedule(s.status.status, 'ARCHIVED')"
                v-tooltip="t('shift.scheduleList.tooltipArchive')"
                icon="pi pi-box"
                text
                rounded
                size="small"
                @click="archive(s.id)"
              />
            </div>
          </div>
        </div>

        <!--
          行内の導線（CMP-260908-2118）。
          クリックは親（行クリック＝希望ダイアログ）へ伝播させない。
          ラッパー div の @click.stop で、内側の Button のクリックを含め
          この領域で発生したクリックをすべてここで止める。
        -->
        <div class="mt-3 flex flex-wrap items-center gap-2" @click.stop>
          <Button
            v-if="isAcceptingShiftRequests(s)"
            :label="t('shift.entry.bulkRequest')"
            icon="pi pi-list-check"
            size="small"
            outlined
            @click="goToBulkRequest()"
          />
          <span v-else-if="s.status.status === 'DRAFT'" class="text-xs text-surface-500">
            {{ t('shift.entry.notStarted') }}
          </span>
          <span v-else class="text-xs text-surface-500">
            {{ t('shift.entry.closed') }}
          </span>
          <Button
            v-if="canManage"
            :data-testid="`shift-edit-${s.id}`"
            :label="t('shift.entry.edit')"
            icon="pi pi-calendar-plus"
            size="small"
            severity="secondary"
            outlined
            @click="goToEdit(s.id)"
          />
          <Button
            v-if="canManageBoard"
            :data-testid="`shift-board-${s.id}`"
            :label="t('shift.entry.board')"
            icon="pi pi-th-large"
            size="small"
            severity="secondary"
            outlined
            @click="goToBoard(s.id)"
          />
          <Button
            v-if="canRequestChange"
            :data-testid="`shift-change-request-${s.id}`"
            :label="t('shift.entry.changeRequest')"
            icon="pi pi-pencil"
            size="small"
            severity="secondary"
            outlined
            @click="goToChangeRequests(s.id)"
          />
          <ShiftReminderButton :schedule="s" :can-manage="canManage" />
        </div>
      </div>
    </div>
    <DashboardEmptyState v-else icon="pi pi-table" :message="t('shift.empty.noSchedules')" />
    <ShiftPublishErrorDialog
      :info="publishError"
      :team-slug="teamSlug"
      @close="publishError = null"
    />
  </div>
</template>
