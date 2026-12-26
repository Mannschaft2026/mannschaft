<script setup lang="ts">
import dayjs from 'dayjs'
import { computed, ref } from 'vue'

definePageMeta({
  layout: 'team',
  middleware: 'auth',
})

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const { ready, canView, canRecordDaily, forbidden, loadFailed: permissionsFailed, loadPermissions } = useAttendancePermissions(teamSlug)
const canQuery = computed(() => ready.value && canView.value)

const { noticeList, loading, processing, loadTeamNotices, acknowledge, apply } =
  useFamilyAttendanceNotice(teamSlug)
const { userTimezone } = useDatetime()

const today = dayjs().tz(userTimezone.value).format('YYYY-MM-DD')
const selectedDate = ref(today)

async function onDateChange(): Promise<void> {
  if (canQuery.value) await loadTeamNotices(selectedDate.value)
}

async function onAcknowledge(noticeId: number): Promise<void> {
  if (canQuery.value && canRecordDaily.value) await acknowledge(noticeId)
}

async function onApply(noticeId: number): Promise<void> {
  if (canQuery.value && canRecordDaily.value) await apply(noticeId)
}

async function loadPage(): Promise<void> {
  await loadPermissions()
  if (canQuery.value) await loadTeamNotices(selectedDate.value)
}

onGateOk(loadPage)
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
      <h1 class="text-lg font-bold m-0" data-testid="notices-page-title">
        {{ $t('school.familyNotice.title') }}
      </h1>
    </header>

    <DashboardErrorState v-if="permissionsFailed" :title="$t('school.attendance.permissionError.title')" testid="school-attendance-permission-error" @retry="loadPage" />
    <SchoolAttendanceForbidden v-else-if="forbidden || (ready && !canView)" />
    <PageLoading v-else-if="!ready" />
    <main v-else class="flex-1 p-4 max-w-2xl mx-auto w-full">
      <!-- 日付選択 -->
      <div class="mb-4">
        <label class="text-sm text-surface-500 mb-1 block">
          {{ $t('school.familyNotice.attendanceDate') }}
        </label>
        <InputText
          v-model="selectedDate"
          type="date"
          class="w-full"
          data-testid="notices-date"
          @change="onDateChange"
        />
      </div>

      <!-- 未確認件数バッジ -->
      <div
        v-if="noticeList && noticeList.unacknowledgedCount > 0"
        class="mb-4 rounded-lg bg-yellow-50 dark:bg-yellow-900/20 border border-yellow-200 dark:border-yellow-700 px-4 py-2 text-sm text-yellow-800 dark:text-yellow-200 font-medium"
      >
        {{ $t('school.familyNotice.unacknowledged', { count: noticeList.unacknowledgedCount }) }}
      </div>

      <PageLoading v-if="loading" />

      <template v-else>
        <TeacherInboxNoticeList
          :records="noticeList?.records ?? []"
          :processing="processing"
          :can-record="canQuery && canRecordDaily"
          @acknowledge="onAcknowledge"
          @apply="onApply"
        />
      </template>
    </main>
  </div>
    </template>
  </div>
</template>
