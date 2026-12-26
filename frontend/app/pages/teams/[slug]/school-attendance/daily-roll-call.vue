<script setup lang="ts">
import dayjs from 'dayjs'
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import type { DailyAttendanceResponse, DailyRollCallEntry, DailyRollCallSummary } from '~/types/school'
import { toRollCallEntries, type RollCallStudentEntry } from '~/utils/rollCallEntries'

definePageMeta({
  layout: 'team',
  middleware: 'auth',
})

const { t } = useI18n()
const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const {
  records,
  startCandidates,
  loading,
  submitting,
  lastSummary,
  loadFailed,
  conflict,
  forbidden,
  loadRecords,
  loadStartCandidates,
  resetForScope,
  submitRollCall,
} = useDailyRollCall(teamSlug)
const { userTimezone } = useDatetime()
const {
  forbidden: permissionsForbidden,
  loadFailed: permissionsFailed,
  ready: permissionsReady,
  canView,
  canRecordDaily,
  loadPermissions,
} = useAttendancePermissions(teamSlug)

const writeDenied = ref(false)
const checkingAndSubmitting = ref(false)
const canWrite = computed(() => canRecordDaily.value && !writeDenied.value)

// 判定は BE の権限判定 API のみ。403 は握りつぶさず「権限がありません」を明示する（AC-18）
const denied = computed(
  () => permissionsForbidden.value || forbidden.value || (permissionsReady.value && !canView.value),
)

// 一覧取得・操作は「照会完了かつ閲覧権限 true」のときだけ許可する（fail-closed）
const canQuery = computed(() => permissionsReady.value && !denied.value && canView.value)

const today = dayjs().tz(userTimezone.value).format('YYYY-MM-DD')
const selectedDate = ref(today)

const showSummary = ref(false)
const page = ref(0)
const changedStudentIds = ref(new Set<number>())
// 選択が元に戻った場合も、途中で画面の対象が変わった提出を取り消す。
let selectionVersion = 0
let rosterSelectionVersion = -1
let rosterWritable = false
let active = true
let refreshPending = false
watch([teamSlug, selectedDate, page], () => { selectionVersion++ }, { flush: 'sync' })

const PAGE_SIZE = 50

type DailyEntry = RollCallStudentEntry & {
  latestRecord?: DailyAttendanceResponse | null
  unrecorded?: boolean
}
const entries = ref<DailyEntry[]>([])

function initEntries(preservedEntries?: DailyEntry[], preservedIds?: Set<number>): void {
  if (canWrite.value && startCandidates.value) {
    const previousByStudentId = new Map(
      (preservedEntries ?? []).map((entry) => [entry.studentUserId, entry]),
    )
    entries.value = startCandidates.value.items.map((candidate) => {
      const record = candidate.record
      const current = previousByStudentId.get(candidate.studentUserId)
      if (current && preservedIds?.has(candidate.studentUserId)) {
        return { ...current, latestRecord: candidate.record, unrecorded: candidate.record === null }
      }
      return {
        studentUserId: candidate.studentUserId,
        displayName: candidate.displayName?.trim()
          ? candidate.displayName
          : t('school.attendance.dailyRollCall.unknownStudentWithId', { id: candidate.studentUserId }),
        status: record?.status ?? 'UNDECIDED',
        absenceReason: record?.absenceReason,
        arrivalTime: record?.arrivalTime,
        leaveTime: record?.leaveTime,
        comment: record?.comment,
        familyNoticeId: record?.familyNoticeId,
        unrecorded: record === null,
      }
    })
    changedStudentIds.value = preservedIds ?? new Set()
    return
  }
  entries.value = toRollCallEntries(records.value, t('school.attendance.dailyRollCall.unknownStudent'))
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
      const loaded = await loadStartCandidates(selectedDate.value, page.value, PAGE_SIZE)
      if (loaded && isCurrent()) initEntries(previousEntries, previousIds)
    } else {
      await loadRecords(selectedDate.value)
      if (isCurrent()) initEntries()
    }
  } finally {
    flushPendingRefresh()
  }
}

async function onDateChange(): Promise<void> {
  page.value = 0
  await reload()
}

async function changePage(nextPage: number): Promise<void> {
  page.value = nextPage
  await reload()
}

function markChanged(studentUserId: number): void {
  changedStudentIds.value = new Set(changedStudentIds.value).add(studentUserId)
}

function toSubmitEntry(entry: DailyEntry): DailyRollCallEntry {
  return {
    studentUserId: entry.studentUserId,
    status: entry.status,
    absenceReason: entry.absenceReason,
    arrivalTime: entry.arrivalTime,
    leaveTime: entry.leaveTime,
    comment: entry.comment,
    familyNoticeId: entry.familyNoticeId,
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
  const isCurrent = () => active && version === selectionVersion && gateState.value === 'ok'
  try {
    const refreshed = await refreshPermissions()
    if (
      !isCurrent() || !refreshed?.isCurrent() || !refreshed.permissions?.canRecordDaily
      || !canQuery.value || !canWrite.value || changedStudentIds.value.size === 0
    ) return

    const result: DailyRollCallSummary | null = await submitRollCall(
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
        {{ $t('school.attendance.dailyRollCall.title') }}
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
      <div class="mb-4">
        <label class="text-sm text-surface-500 mb-1 block">
          {{ $t('school.attendance.dailyRollCall.date') }}
        </label>
        <InputText
          v-model="selectedDate"
          type="date"
          class="w-full"
          :disabled="!canQuery"
          data-testid="daily-roll-call-date"
          @change="onDateChange"
        />
      </div>

      <PageLoading v-if="!permissionsReady || loading" />

      <DashboardErrorState
        v-else-if="loadFailed"
        :title="$t('school.attendance.startCandidates.loadErrorTitle')"
        :message="$t('school.attendance.startCandidates.loadErrorMessage')"
        testid="daily-roll-call-load-error"
        @retry="() => reload(conflict)"
      />

      <template v-else>
        <div v-if="conflict" class="mb-4 rounded-lg border border-amber-300 bg-amber-50 p-3 text-sm text-amber-900" data-testid="daily-roll-call-conflict">
          {{ $t('school.attendance.startCandidates.conflict') }}
        </div>
        <DailyRollCallSheet
          :readonly="!canWrite || checkingAndSubmitting"
          :entries="entries"
          :date="selectedDate"
          @change="(e) => (entries = e)"
          @touch="markChanged"
        />

        <div v-if="startCandidates && startCandidates.total > startCandidates.size" class="mt-4 flex items-center justify-between" data-testid="daily-roll-call-pagination">
          <Button :label="$t('school.attendance.startCandidates.previousPage')" :disabled="page === 0" @click="changePage(page - 1)" />
          <span class="text-sm text-surface-500">{{ $t('school.attendance.startCandidates.page', { page: page + 1 }) }}</span>
          <Button :label="$t('school.attendance.startCandidates.nextPage')" :disabled="(page + 1) * startCandidates.size >= startCandidates.total" @click="changePage(page + 1)" />
        </div>

        <div v-if="showSummary && lastSummary" class="mt-6 rounded-lg border border-surface-200 dark:border-surface-700 bg-surface-50 dark:bg-surface-800 p-4" data-testid="daily-roll-call-summary">
          <h2 class="text-base font-semibold mb-3">
            {{ $t('school.attendance.summary.title') }}
          </h2>
          <div class="grid grid-cols-5 gap-2 text-center text-sm">
            <div>
              <div class="text-surface-500 text-xs mb-1">{{ $t('school.attendance.summary.total') }}</div>
              <div class="font-bold text-lg" data-testid="daily-roll-call-summary-total">{{ lastSummary.total }}</div>
            </div>
            <div>
              <div class="text-surface-500 text-xs mb-1">{{ $t('school.attendance.summary.attending') }}</div>
              <div class="font-bold text-lg text-green-600" data-testid="daily-roll-call-summary-attending">{{ lastSummary.attending }}</div>
            </div>
            <div>
              <div class="text-surface-500 text-xs mb-1">{{ $t('school.attendance.summary.partial') }}</div>
              <div class="font-bold text-lg text-yellow-600">{{ lastSummary.partial }}</div>
            </div>
            <div>
              <div class="text-surface-500 text-xs mb-1">{{ $t('school.attendance.summary.absent') }}</div>
              <div class="font-bold text-lg text-red-600" data-testid="daily-roll-call-summary-absent">{{ lastSummary.absent }}</div>
            </div>
            <div>
              <div class="text-surface-500 text-xs mb-1">{{ $t('school.attendance.summary.undecided') }}</div>
              <div class="font-bold text-lg text-surface-400">{{ lastSummary.undecided }}</div>
            </div>
          </div>
        </div>

        <div v-if="canWrite" class="mt-6">
          <Button
            :label="$t('school.attendance.dailyRollCall.submit')"
            :loading="checkingAndSubmitting || submitting"
            :disabled="!canWrite || changedStudentIds.size === 0 || checkingAndSubmitting || submitting || loading"
            class="w-full"
            data-testid="daily-roll-call-submit"
            @click="onSubmit"
          />
        </div>
      </template>
    </main>
  </div>
    </template>
  </div>
</template>