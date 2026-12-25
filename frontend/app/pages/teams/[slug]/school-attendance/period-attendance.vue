<script setup lang="ts">
import dayjs from 'dayjs'
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import type { PeriodAttendanceEntry, PeriodAttendanceResponse, PeriodAttendanceSummary, AttendanceStatus } from '~/types/school'

definePageMeta({
  layout: 'team',
  middleware: 'auth',
})

interface PeriodEntry extends PeriodAttendanceEntry {
  displayName: string
  dailyStatus: AttendanceStatus | null
  previousPeriodStatus?: AttendanceStatus
}

const route = useRoute()
const { t } = useI18n()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const {
  candidates,
  startCandidates,
  loading,
  submitting,
  lastSummary,
  loadFailed,
  conflict,
  forbidden,
  loadCandidates,
  loadStartCandidates,
  resetForScope,
  submitPeriodAttendance,
} =
  usePeriodAttendance(teamSlug)
const { userTimezone } = useDatetime()
const {
  forbidden: permissionsForbidden,
  loadFailed: permissionsFailed,
  ready: permissionsReady,
  canView,
  canRecordPeriod,
  loadPermissions,
} = useAttendancePermissions(teamSlug)

const writeDenied = ref(false)
const checkingAndSubmitting = ref(false)
const canWrite = computed(() => canRecordPeriod.value && !writeDenied.value)

// 判定は BE の権限判定 API のみ。教科担任は閲覧権限が無くても時限登録権限で入れる。
// 403 は握りつぶさず「権限がありません」を明示する（AC-18）
const denied = computed(
  () =>
    permissionsForbidden.value ||
    forbidden.value ||
    (permissionsReady.value && !canView.value && !canWrite.value),
)

// 一覧取得・操作は「照会完了かつ該当権限が true」のときだけ許可する（fail-closed）。
// 照会中・取得失敗・拒否の間は候補一覧 API を呼ばず、日付・時限の操作も封じる。
const canQuery = computed(
  () => permissionsReady.value && !denied.value && (canView.value || canWrite.value),
)

const today = dayjs().tz(userTimezone.value).format('YYYY-MM-DD')
const selectedDate = ref(today)
const selectedPeriod = ref(1)

const PERIOD_OPTIONS = Array.from({ length: 15 }, (_, i) => ({
  value: i + 1,
  label: `${i + 1}`,
}))

const showSummary = ref(false)
const page = ref(0)
const changedStudentIds = ref(new Set<number>())
// 選択が元に戻った場合も、途中で画面の対象が変わった提出を取り消す。
let selectionVersion = 0
let rosterSelectionVersion = -1
let rosterWritable = false
let active = true
let refreshPending = false
watch([teamSlug, selectedDate, selectedPeriod, page], () => { selectionVersion++ }, { flush: 'sync' })

const PAGE_SIZE = 50
type StartPeriodEntry = PeriodEntry & {
  latestRecord?: PeriodAttendanceResponse | null
  unrecorded?: boolean
}
const entries = ref<StartPeriodEntry[]>([])

function initEntries(preservedEntries?: StartPeriodEntry[], preservedIds?: Set<number>): void {
  if (canWrite.value && startCandidates.value) {
    const previousByStudentId = new Map((preservedEntries ?? []).map((entry) => [entry.studentUserId, entry]))
    entries.value = startCandidates.value.items.map((candidate) => {
      const current = previousByStudentId.get(candidate.studentUserId)
      if (current && preservedIds?.has(candidate.studentUserId)) {
        return { ...current, latestRecord: candidate.record, unrecorded: candidate.record === null }
      }
      return {
        studentUserId: candidate.studentUserId,
        displayName: candidate.displayName?.trim()
          ? candidate.displayName
          : t('school.attendance.dailyRollCall.unknownStudentWithId', { id: candidate.studentUserId }),
        dailyStatus: candidate.dailyStatus,
        previousPeriodStatus: candidate.previousPeriodStatus ?? undefined,
        status: candidate.record?.status ?? 'UNDECIDED',
        lateMinutes: candidate.record?.lateMinutes,
        comment: candidate.record?.comment,
        unrecorded: candidate.record === null,
      }
    })
    changedStudentIds.value = preservedIds ?? new Set()
    return
  }
  entries.value = candidates.value.map((c) => ({
    studentUserId: c.studentUserId,
    displayName: c.displayName,
    dailyStatus: c.dailyStatus,
    previousPeriodStatus: c.previousPeriodStatus,
    status: 'UNDECIDED' as const,
    comment: undefined,
  }))
}

async function reload(preserveDraft = false): Promise<void> {
  if (!canQuery.value) return
  const version = selectionVersion
  const writable = canWrite.value
  const isCurrent = () => active && version === selectionVersion && canQuery.value && writable === canWrite.value
  rosterSelectionVersion = version
  rosterWritable = writable
  showSummary.value = false
  const previousEntries = preserveDraft ? entries.value : undefined
  const previousIds = preserveDraft ? new Set(changedStudentIds.value) : undefined
  if (!preserveDraft) {
    entries.value = []
    changedStudentIds.value = new Set()
  }
  try {
    if (writable) {
      const loaded = await loadStartCandidates(selectedPeriod.value, selectedDate.value, page.value, PAGE_SIZE)
      if (loaded && isCurrent()) initEntries(previousEntries, previousIds)
    } else {
      await loadCandidates(selectedPeriod.value, selectedDate.value)
      if (isCurrent()) initEntries()
    }
  } finally {
    flushPendingRefresh()
  }
}

async function onSubmit(): Promise<void> {
  if (
    !canQuery.value || !canWrite.value || changedStudentIds.value.size === 0
    || loading.value || submitting.value || checkingAndSubmitting.value
  ) return
  checkingAndSubmitting.value = true
  const version = selectionVersion
  const requestedDate = selectedDate.value
  const requestedPeriod = selectedPeriod.value
  const isCurrent = () => active && version === selectionVersion && gateState.value === 'ok'
  try {
    const refreshed = await refreshPermissions()
    if (
      !isCurrent() || !refreshed?.isCurrent() || !refreshed.permissions?.canRecordPeriod
      || !canQuery.value || !canWrite.value || changedStudentIds.value.size === 0
    ) return

    const result: PeriodAttendanceSummary | null = await submitPeriodAttendance(
      requestedPeriod,
      requestedDate,
      entries.value
        .filter((entry) => changedStudentIds.value.has(entry.studentUserId))
        .map(toSubmitEntry),
      isCurrent,
      () => { writeDenied.value = true },
    )
    if (!isCurrent()) return
    if (writeDenied.value) {
      clearRoster()
      await refreshPermissions(false)
      // 403 に伴う再照会は保留していた可視復帰の照会も兼ねる。
      refreshPending = false
    } else if (result) {
      changedStudentIds.value = new Set()
      await reload()
      if (isCurrent() && canQuery.value) showSummary.value = true
    } else if (conflict.value) {
      await reload(true)
    }
  } finally {
    checkingAndSubmitting.value = false
    flushPendingRefresh()
  }
}

watch([selectedDate, selectedPeriod], () => {
  page.value = 0
  void reload()
})

async function changePage(nextPage: number): Promise<void> {
  page.value = nextPage
  await reload()
}

function markChanged(studentUserId: number): void {
  changedStudentIds.value = new Set(changedStudentIds.value).add(studentUserId)
}

function toSubmitEntry(entry: StartPeriodEntry): PeriodAttendanceEntry {
  return {
    studentUserId: entry.studentUserId,
    status: entry.status,
    lateMinutes: entry.lateMinutes,
    comment: entry.comment,
  }
}

function clearRoster(): void {
  resetForScope()
  entries.value = []
  changedStudentIds.value = new Set()
  rosterSelectionVersion = -1
  rosterWritable = false
  showSummary.value = false
}

async function refreshPermissions(allowWrite = true) {
  const refreshed = await loadPermissions()
  if (!active || !refreshed?.isCurrent() || permissionsFailed.value || gateState.value !== 'ok') return

  if (allowWrite && refreshed.permissions) writeDenied.value = false
  if (!canQuery.value) {
    clearRoster()
    if (canQuery.value) await reload()
  } else if (rosterSelectionVersion !== selectionVersion || rosterWritable !== canWrite.value) {
    if (rosterWritable !== canWrite.value) clearRoster()
    await reload()
  }
  return refreshed
}

function refreshOnVisible(): void {
  if (!active || document.visibilityState !== 'visible' || gateState.value !== 'ok') return
  // 候補の反映と提出後の再取得を終えてから権限を更新する。
  if (checkingAndSubmitting.value || loading.value) {
    refreshPending = true
    return
  }
  void refreshPermissions()
}

function flushPendingRefresh(): void {
  if (!refreshPending || checkingAndSubmitting.value || loading.value) return
  refreshPending = false
  refreshOnVisible()
}

onGateOk(() => refreshPermissions())
onMounted(() => document.addEventListener('visibilitychange', refreshOnVisible))
onUnmounted(() => {
  active = false
  document.removeEventListener('visibilitychange', refreshOnVisible)
})

watch(teamSlug, () => {
  clearRoster()
  writeDenied.value = false
  page.value = 0
})
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
  <div class="flex flex-col min-h-screen">
    <header class="flex items-center gap-3 px-4 py-3 border-b border-surface-200 dark:border-surface-700 bg-surface-0 dark:bg-surface-900">
      <BackButton :to="`/teams/${teamSlug}`" :label="$t('common.back')" />
      <h1 class="text-lg font-bold m-0">
        {{ $t('school.attendance.period.title') }}
      </h1>
    </header>

    <DashboardErrorState
      v-if="permissionsFailed"
      :title="$t('school.attendance.permissionError.title')"
      :message="$t('school.attendance.permissionError.message')"
      testid="school-attendance-permission-error"
      @retry="refreshPermissions()"
    />

    <SchoolAttendanceForbidden v-else-if="denied" />

    <main v-else class="flex-1 p-4 max-w-2xl mx-auto w-full">
      <div class="grid grid-cols-2 gap-4 mb-4">
        <div>
          <label class="text-sm text-surface-500 mb-1 block">
            {{ $t('school.attendance.dailyRollCall.date') }}
          </label>
          <InputText
            v-model="selectedDate"
            type="date"
            class="w-full"
            :disabled="!canQuery"
            data-testid="period-attendance-date"
          />
        </div>
        <div>
          <label class="text-sm text-surface-500 mb-1 block">
            {{ $t('school.attendance.period.selectPeriod') }}
          </label>
          <Select
            v-model="selectedPeriod"
            :options="PERIOD_OPTIONS"
            option-label="label"
            option-value="value"
            class="w-full"
            :disabled="!canQuery"
            data-testid="period-attendance-period-select"
          />
        </div>
      </div>

      <PageLoading v-if="!permissionsReady || loading" />

      <DashboardErrorState
        v-else-if="loadFailed"
        :title="$t('school.attendance.startCandidates.loadErrorTitle')"
        :message="$t('school.attendance.startCandidates.loadErrorMessage')"
        testid="period-attendance-load-error"
        @retry="() => reload(conflict)"
      />

      <template v-else>
        <div v-if="conflict" class="mb-4 rounded-lg border border-amber-300 bg-amber-50 p-3 text-sm text-amber-900" data-testid="period-attendance-conflict">
          {{ $t('school.attendance.startCandidates.conflict') }}
        </div>
        <PeriodAttendanceSheet
          :readonly="!canWrite || checkingAndSubmitting"
          :entries="entries"
          :period-number="selectedPeriod"
          :date="selectedDate"
          @change="(e) => (entries = e)"
          @touch="markChanged"
        />

        <div v-if="startCandidates && startCandidates.total > startCandidates.size" class="mt-4 flex items-center justify-between" data-testid="period-attendance-pagination">
          <Button :label="$t('school.attendance.startCandidates.previousPage')" :disabled="page === 0" @click="changePage(page - 1)" />
          <span class="text-sm text-surface-500">{{ $t('school.attendance.startCandidates.page', { page: page + 1 }) }}</span>
          <Button :label="$t('school.attendance.startCandidates.nextPage')" :disabled="(page + 1) * startCandidates.size >= startCandidates.total" @click="changePage(page + 1)" />
        </div>

        <div v-if="showSummary && lastSummary" data-testid="period-attendance-summary" class="mt-6 rounded-lg border border-surface-200 dark:border-surface-700 bg-surface-50 dark:bg-surface-800 p-4">
          <h2 class="text-base font-semibold mb-3">
            {{ $t('school.attendance.summary.title') }}
          </h2>
          <div class="grid grid-cols-5 gap-2 text-center text-sm">
            <div>
              <div class="text-surface-500 text-xs mb-1">{{ $t('school.attendance.summary.total') }}</div>
              <div class="font-bold text-lg">{{ lastSummary.total }}</div>
            </div>
            <div>
              <div class="text-surface-500 text-xs mb-1">{{ $t('school.attendance.summary.attending') }}</div>
              <div data-testid="period-attendance-summary-attending" class="font-bold text-lg text-green-600">{{ lastSummary.attending }}</div>
            </div>
            <div>
              <div class="text-surface-500 text-xs mb-1">{{ $t('school.attendance.summary.partial') }}</div>
              <div class="font-bold text-lg text-yellow-600">{{ lastSummary.partial }}</div>
            </div>
            <div>
              <div class="text-surface-500 text-xs mb-1">{{ $t('school.attendance.summary.absent') }}</div>
              <div data-testid="period-attendance-summary-absent" class="font-bold text-lg text-red-600">{{ lastSummary.absent }}</div>
            </div>
            <div>
              <div class="text-surface-500 text-xs mb-1">{{ $t('school.attendance.summary.undecided') }}</div>
              <div class="font-bold text-lg text-surface-400">{{ lastSummary.undecided }}</div>
            </div>
          </div>
        </div>

        <div class="mt-6">
          <Button
            :label="$t('school.attendance.period.submit')"
            :loading="checkingAndSubmitting || submitting"
            :disabled="!canWrite || changedStudentIds.size === 0 || checkingAndSubmitting || submitting || loading"
            class="w-full"
            data-testid="period-attendance-submit"
            @click="onSubmit"
          />
        </div>
      </template>
    </main>
  </div>
    </template>
  </div>
</template>