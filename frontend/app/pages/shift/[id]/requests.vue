<script setup lang="ts">
import type {
  ShiftScheduleResponse,
  ShiftRequestResponse,
  ShiftRequestSummaryResponse,
  ShiftPreference,
  ShiftSlotResponse,
} from '~/types/shift'
import { preferenceToI18nKey } from '~/utils/shiftPreference'
import { formatCalendarDay, formatTimeRange } from '~/utils/localDate'
import { SHIFT_UNREADABLE_ROLES } from '~/utils/shiftTeamRole'
import {
  ADMIN_INPUT_EDITABLE_STATUSES,
  buildShiftRequestColumns,
  buildShiftRequestRowUserIds,
  findShiftRequestForColumn,
  isAdminInputRequest,
  type ShiftRequestMatrixColumn,
} from '~/utils/shiftRequestMatrix'
import { useTeamMembers } from '~/composables/team/useTeamMembers'

definePageMeta({ middleware: 'auth' })

const { t, locale } = useI18n()
const route = useRoute()
const teamStore = useTeamStore()
const { getSchedule } = useShiftApi()
const { listRequests, getRequestSummary } = useShiftRequestApi()
const { listSlots } = useShiftSlotApi()
const { handleApiError } = useErrorHandler()
const { warn } = useNotification()
const { getAllMembers } = useTeamMembers()

/** userId → 表示名（GET /teams/{slug}/members/all）。引けなかったときは「不明なメンバー」を出す */
const memberNames = ref<Map<number, string>>(new Map())
/** 名簿（希望を出していないメンバーも行に並べるため。CMP-261204-2259） */
const members = ref<{ userId: number; roleName: string }[]>([])
function memberName(userId: number): string {
  return memberNames.value.get(userId) ?? t('shift.requests.unknownMember')
}

async function loadMemberNames() {
  const slug = teamStore.myTeams.find(tm => tm.id === schedule.value?.teamId)?.slug
  if (!slug) return
  try {
    const res = await getAllMembers(slug)
    memberNames.value = new Map(res.data.map(m => [m.userId, m.displayName]))
    members.value = res.data.map(m => ({ userId: m.userId, roleName: m.roleName }))
  } catch (error) {
    // 表示名が引けなくても希望一覧は使える。名前は「不明なメンバー」で代替し、失敗は通知する
    memberNames.value = new Map()
    members.value = []
    handleApiError(error)
  }
}

const scheduleId = computed(() => Number(route.params.id))

// =====================================================
// データ取得
// =====================================================
const schedule = ref<ShiftScheduleResponse | null>(null)
const requests = ref<ShiftRequestResponse[]>([])
const slots = ref<ShiftSlotResponse[]>([])
const summary = ref<ShiftRequestSummaryResponse | null>(null)
const loading = ref(false)

// このページの参照系 API（希望一覧・サマリー）は BE 側で閲覧権限が必須（CMP-261125-2114）。
// 閲覧できるのは、チーム ADMIN・MANAGE_SHIFTS を持つ DEPUTY_ADMIN、およびシフト閲覧切替が ON のときの DEPUTY_ADMIN。
// 判定は useShiftPermission に集約。SYSTEM_ADMIN は特別扱いしない。
const permissionTeamSlug = computed(
  () => teamStore.myTeams.find(tm => tm.id === schedule.value?.teamId)?.slug ?? null,
)
const { canViewShift, canManageShift, loadPermissions } = useShiftPermission(permissionTeamSlug, { autoLoad: false })

/** 取得失敗（空状態へ倒さず DashboardErrorState で出す。AC-E1〜E3） */
const loadError = ref<unknown>(null)

async function load() {
  loading.value = true
  loadError.value = null
  try {
    schedule.value = await getSchedule(scheduleId.value)
    const perm = await loadPermissions()
    if (!perm.ok) throw perm.error
    // 一般メンバーの直リンク・ブックマーク到達を塞ぐため、権限確定時点で詳細ページへ戻す。
    if (!canViewShift.value) {
      warn(t('shift.detail.accessDeniedRedirect'))
      await navigateTo(`/shift/${scheduleId.value}`)
      return
    }
    const [reqs, sum, slotList] = await Promise.all([
      listRequests(scheduleId.value),
      getRequestSummary(scheduleId.value),
      listSlots(scheduleId.value),
      loadMemberNames(),
    ])
    requests.value = reqs
    summary.value = sum
    slots.value = slotList
  } catch (error) {
    schedule.value = null
    requests.value = []
    slots.value = []
    summary.value = null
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
// マトリクス構造
// =====================================================

// 列は枠ごと（同じ日に枠が2つあっても潰さない。CMP-261204-2259）。枠に紐付かない日単位の希望がある日だけ「終日」列を足す。
const columns = computed<ShiftRequestMatrixColumn[]>(() => buildShiftRequestColumns(slots.value, requests.value))

/** 行: 希望を出した人＋まだ出していないメンバー（管理者が代わりに入力できるように） */
const userIds = computed<number[]>(() =>
  buildShiftRequestRowUserIds(requests.value, members.value, SHIFT_UNREADABLE_ROLES))

const slotById = computed(() => new Map(slots.value.map((s) => [s.id, s])))

function cellRequest(userId: number, column: ShiftRequestMatrixColumn): ShiftRequestResponse | null {
  return findShiftRequestForColumn(requests.value, userId, column)
}

function columnDateLabel(column: ShiftRequestMatrixColumn): string {
  return formatCalendarDay(column.slotDate, locale.value)
}

function columnTimeLabel(column: ShiftRequestMatrixColumn): string {
  if (column.kind === 'day') return t('shift.requests.allDay')
  const range = formatTimeRange(column.startTime, column.endTime, locale.value)
  const positionName = slotById.value.get(column.slotId)?.position.positionName
  return positionName ? `${range} ${positionName}` : range
}

function columnLabel(column: ShiftRequestMatrixColumn): string {
  return `${columnDateLabel(column)} ${columnTimeLabel(column)}`
}

// =====================================================
// 管理者入力（CMP-261204-2259）
// =====================================================
/** 受付中・調整中のシフト表で、シフト管理権限がある人だけセルを押して入力できる（正本は BE） */
const canEditRequests = computed(() =>
  canManageShift.value
  && !!schedule.value
  && ADMIN_INPUT_EDITABLE_STATUSES.includes(schedule.value.status.status))

const editVisible = ref(false)
const editUserId = ref<number | null>(null)
const editColumn = ref<ShiftRequestMatrixColumn | null>(null)
const editRequest = ref<ShiftRequestResponse | null>(null)

function openEdit(userId: number, column: ShiftRequestMatrixColumn) {
  if (!canEditRequests.value) return
  editUserId.value = userId
  editColumn.value = column
  editRequest.value = cellRequest(userId, column)
  editVisible.value = true
}

async function reloadAfterEdit() {
  try {
    const [reqs, sum] = await Promise.all([
      listRequests(scheduleId.value),
      getRequestSummary(scheduleId.value),
    ])
    requests.value = reqs
    summary.value = sum
  } catch (error) {
    handleApiError(error)
  }
}

// =====================================================
// サマリー表示
// =====================================================
const preferenceKeys: ShiftPreference[] = [
  'PREFERRED',
  'AVAILABLE',
  'WEAK_REST',
  'STRONG_REST',
  'ABSOLUTE_REST',
]

function summaryCount(pref: ShiftPreference): number {
  if (!summary.value) return 0
  const map: Record<ShiftPreference, number> = {
    PREFERRED: summary.value.preferredCount,
    AVAILABLE: summary.value.availableCount,
    WEAK_REST: summary.value.weakRestCount,
    STRONG_REST: summary.value.strongRestCount,
    ABSOLUTE_REST: summary.value.absoluteRestCount,
  }
  return map[pref]
}

// 提出率
const submissionRate = computed(() => {
  if (!summary.value || summary.value.totalMembers === 0) return 0
  return Math.round((summary.value.submittedCount / summary.value.totalMembers) * 100)
})

// 未提出ユーザー（全メンバー − 提出者）の概算
const pendingCount = computed(() => summary.value?.pendingCount ?? 0)
</script>

<template>
  <div class="mx-auto max-w-7xl px-4 py-6">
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
      <ShiftDetailTabs :schedule-id="scheduleId" :team-id="schedule?.teamId ?? null" current="requests" :status="schedule?.status ?? null" />

      <!-- サマリーカード -->
      <div v-if="summary" class="mb-6 grid grid-cols-2 gap-3 sm:grid-cols-3 lg:grid-cols-6">
        <!-- 提出率 -->
        <div class="col-span-2 rounded-xl border border-surface-200 bg-surface-0 p-4 dark:border-surface-700 dark:bg-surface-900 sm:col-span-1">
          <p class="mb-1 text-xs text-surface-500">{{ t('shift.requests.submissionRate') }}</p>
          <p class="text-2xl font-bold text-primary">{{ submissionRate }}%</p>
          <p class="text-xs text-surface-400">
            {{ summary.submittedCount }} / {{ summary.totalMembers }}
          </p>
        </div>

        <!-- 未提出数 -->
        <div class="rounded-xl border border-surface-200 bg-surface-0 p-4 dark:border-surface-700 dark:bg-surface-900">
          <p class="mb-1 text-xs text-surface-500">{{ t('shift.requests.pending') }}</p>
          <p class="text-2xl font-bold" :class="pendingCount > 0 ? 'text-orange-500' : 'text-surface-400'">
            {{ pendingCount }}
          </p>
        </div>

        <!-- 5段階カウンタ -->
        <div
          v-for="pref in preferenceKeys"
          :key="pref"
          class="flex items-center gap-2 rounded-xl border border-surface-200 bg-surface-0 p-3 dark:border-surface-700 dark:bg-surface-900"
        >
          <ShiftPreferenceIcon :preference="pref" />
          <div>
            <p class="text-xs text-surface-500">{{ t(preferenceToI18nKey(pref)) }}</p>
            <p class="font-bold text-surface-800 dark:text-surface-100">{{ summaryCount(pref) }}</p>
          </div>
        </div>
      </div>
      <!-- 管理者入力の件数（上の5段階の内訳） -->
      <p
        v-if="summary && (summary.adminInputCount ?? 0) > 0"
        class="-mt-4 mb-6 inline-flex items-center gap-1 text-xs text-surface-500"
        data-testid="shift-requests-admin-input-count"
      >
        <i class="pi pi-user-edit text-xs" />
        {{ t('shift.requests.adminInputCount') }}: {{ summary.adminInputCount }}
      </p>

      <!-- マトリクス -->
      <section>
        <h2 class="mb-3 text-base font-semibold text-surface-700 dark:text-surface-300">
          {{ t('shift.requests.matrixTitle') }}
        </h2>

        <p
          v-if="canEditRequests"
          class="mb-3 text-xs text-surface-500"
          data-testid="shift-requests-edit-hint"
        >
          {{ t('shift.requests.editHint') }}
        </p>
        <p
          v-else-if="canManageShift && schedule"
          class="mb-3 text-xs text-surface-400"
          data-testid="shift-requests-edit-unavailable"
        >
          {{ t('shift.requests.editUnavailable') }}
        </p>

        <div v-if="userIds.length === 0 || columns.length === 0">
          <DashboardEmptyState icon="pi pi-inbox" :message="t('shift.requests.noRequests')" />
        </div>

        <div v-else class="overflow-x-auto rounded-xl border border-surface-200 dark:border-surface-700">
          <table class="w-full border-collapse text-sm">
            <thead>
              <tr>
                <th class="sticky left-0 min-w-[80px] bg-surface-50 px-3 py-2 text-left text-xs font-medium text-surface-500 dark:bg-surface-800">
                  {{ t('shift.requests.colUser') }}
                </th>
                <th
                  v-for="column in columns"
                  :key="column.key"
                  class="min-w-[72px] bg-surface-50 px-2 py-2 text-center text-xs font-medium text-surface-500 dark:bg-surface-800"
                  :data-testid="`shift-requests-col-${column.key}`"
                >
                  <span class="block whitespace-nowrap">{{ columnDateLabel(column) }}</span>
                  <span class="block whitespace-nowrap text-[11px] font-normal text-surface-400">{{ columnTimeLabel(column) }}</span>
                </th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="userId in userIds"
                :key="userId"
                class="border-t border-surface-100 dark:border-surface-700"
              >
                <!-- メンバー表示名 -->
                <td class="sticky left-0 whitespace-nowrap bg-surface-0 px-3 py-2 font-medium dark:bg-surface-900">
                  <span class="text-xs text-surface-500">{{ memberName(userId) }}</span>
                </td>
                <!-- 各枠（日単位の希望は「終日」列）のプリファレンス -->
                <td
                  v-for="column in columns"
                  :key="column.key"
                  class="px-1 py-1 text-center"
                  :data-testid="`shift-requests-cell-${userId}-${column.key}`"
                >
                  <!-- 文字列 :is の <component> は 'button' がグローバル登録の PrimeVue Button に解決されるため、
                       ネイティブ要素は v-if / v-else で書き分ける（CMP-261204-2259 実機 D2） -->
                  <button
                    v-if="canEditRequests"
                    type="button"
                    class="flex min-h-11 w-full cursor-pointer flex-col items-center justify-center gap-0.5 rounded hover:bg-surface-100 dark:hover:bg-surface-800"
                    :aria-label="t('shift.requests.cellLabel', { member: memberName(userId), column: columnLabel(column) })"
                    @click="openEdit(userId, column)"
                  >
                    <ShiftPreferenceIcon
                      v-if="cellRequest(userId, column)"
                      :preference="cellRequest(userId, column)!.preference"
                      size="sm"
                    />
                    <span v-else class="text-xs text-surface-300 dark:text-surface-600">—</span>
                    <span
                      v-if="isAdminInputRequest(cellRequest(userId, column))"
                      class="whitespace-nowrap rounded bg-amber-100 px-1 text-[10px] text-amber-800 dark:bg-amber-900/40 dark:text-amber-200"
                      :data-testid="`shift-requests-admin-badge-${userId}-${column.key}`"
                    >
                      {{ t('shift.requests.adminInputBadge') }}
                    </span>
                  </button>
                  <div
                    v-else
                    class="flex min-h-11 w-full flex-col items-center justify-center gap-0.5 rounded"
                  >
                    <ShiftPreferenceIcon
                      v-if="cellRequest(userId, column)"
                      :preference="cellRequest(userId, column)!.preference"
                      size="sm"
                    />
                    <span v-else class="text-xs text-surface-300 dark:text-surface-600">—</span>
                    <span
                      v-if="isAdminInputRequest(cellRequest(userId, column))"
                      class="whitespace-nowrap rounded bg-amber-100 px-1 text-[10px] text-amber-800 dark:bg-amber-900/40 dark:text-amber-200"
                      :data-testid="`shift-requests-admin-badge-${userId}-${column.key}`"
                    >
                      {{ t('shift.requests.adminInputBadge') }}
                    </span>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <!-- 希望凡例 -->
      <section class="mt-6">
        <h3 class="mb-2 text-sm font-medium text-surface-500">{{ t('shift.requests.legend') }}</h3>
        <div class="flex flex-wrap gap-2">
          <div
            v-for="pref in preferenceKeys"
            :key="pref"
            class="flex items-center gap-1.5"
          >
            <ShiftPreferenceIcon :preference="pref" show-label size="sm" />
          </div>
          <span class="inline-flex items-center gap-1.5 text-xs text-surface-600 dark:text-surface-300">
            <span class="rounded bg-amber-100 px-1 text-[10px] text-amber-800 dark:bg-amber-900/40 dark:text-amber-200">
              {{ t('shift.requests.adminInputBadge') }}
            </span>
          </span>
        </div>
      </section>

      <ShiftAdminRequestDialog
        v-model:visible="editVisible"
        :schedule-id="scheduleId"
        :user-id="editUserId"
        :member-name="editUserId !== null ? memberName(editUserId) : ''"
        :column="editColumn"
        :column-label="editColumn ? columnLabel(editColumn) : ''"
        :request="editRequest"
        @changed="reloadAfterEdit"
      />
    </template>
  </div>
</template>
