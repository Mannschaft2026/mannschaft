<script setup lang="ts">
import dayjs from 'dayjs'
import FamilyAbsenceNoticeForm from '~/components/school/FamilyAbsenceNoticeForm.vue'
import type { ChildSchoolAttendanceTimeline, FamilyAttendanceNoticeRequest } from '~/types/school'
import { guardianSchoolChildren } from '~/utils/guardianSchoolChildren'

definePageMeta({ middleware: 'auth' })

const route = useRoute()
const { userTimezone } = useDatetime()
const { getMyRecipients } = useCareLinkApi()
const { getChildTimeline } = usePeriodAttendanceApi()
const { submitNotice, submitting } = useFamilyAttendanceNoticeForm()
const { captureQuiet } = useErrorReport()

const studentId = computed(() => {
  const param = route.params.studentUserId
  if (typeof param !== 'string' || !/^\d+$/.test(param)) return null
  const id = Number(param)
  return Number.isSafeInteger(id) && id > 0 ? id : null
})
const date = ref(dayjs().tz(userTimezone.value).format('YYYY-MM-DD'))
const retry = ref(0)
const childName = ref('')
const loading = ref(true)
const loadError = shallowRef<unknown>(null)
const timeline = shallowRef<ChildSchoolAttendanceTimeline | null>(null)
const noticeOpen = ref(false)
const selectedClassId = ref<number | null>(null)
const selectedClass = computed(() => timeline.value?.classes.find(({ teamId }) => teamId === selectedClassId.value))
const allowedNoticeTypes = ['ABSENCE', 'LATE'] as const

const classesWithPeriods = computed(() => (timeline.value?.classes ?? []).map((schoolClass) => ({
  ...schoolClass,
  periods: timeline.value?.periods.filter(({ teamId }) => teamId === schoolClass.teamId) ?? [],
})).filter(({ periods }) => periods.length > 0))

onMounted(() => {
  watch([studentId, date, retry], async ([id, selectedDate], _, onCleanup) => {
    const request = new AbortController()
    onCleanup(() => request.abort())
    childName.value = ''
    timeline.value = null
    noticeOpen.value = false
    selectedClassId.value = null
    loadError.value = null
    loading.value = id !== null && Boolean(selectedDate)

    if (id === null) {
      loadError.value = { statusCode: 404 }
      return
    }
    if (!selectedDate) return

    try {
      const [recipients, result] = await Promise.all([
        getMyRecipients(),
        getChildTimeline(id, selectedDate, request.signal),
      ])
      if (request.signal.aborted) return

      const child = guardianSchoolChildren(recipients.data).get(id)
      if (!child) {
        loadError.value = { statusCode: 403 }
        return
      }
      if (result.studentUserId !== id || result.attendanceDate !== selectedDate) {
        throw new Error('School attendance response does not match the child or date')
      }

      childName.value = child.careRecipientDisplayName
      timeline.value = result
      selectedClassId.value = result.classes.length === 1 ? result.classes[0]!.teamId : null
    } catch (error) {
      if (request.signal.aborted) return
      loadError.value = error
      captureQuiet(error, { context: '子ども別学校出欠の取得' })
    } finally {
      if (!request.signal.aborted) loading.value = false
    }
  }, { immediate: true })
})

async function onSubmit(body: FamilyAttendanceNoticeRequest) {
  const currentTimeline = timeline.value
  const targetClass = selectedClass.value
  if (!currentTimeline || !targetClass || body.studentUserId !== currentTimeline.studentUserId
      || body.teamId !== String(targetClass.teamId)) return

  const saved = await submitNotice(body)
  if (saved && timeline.value === currentTimeline && selectedClass.value === targetClass) {
    noticeOpen.value = false
  }
}
</script>

<template>
  <div class="mx-auto max-w-2xl space-y-6">
    <PageHeader
      :title="$t('school.guardianAttendance.title')"
      :subtitle="childName"
      back-to="/my"
    />

    <div>
      <label for="guardian-school-timeline-date" class="mb-1 block text-sm text-surface-500">
        {{ $t('school.timeline.date') }}
      </label>
      <InputText
        id="guardian-school-timeline-date"
        v-model="date"
        data-testid="guardian-school-timeline-date"
        type="date"
        class="w-full sm:w-auto"
      />
    </div>

    <PageLoading v-if="loading" />
    <DashboardErrorState
      v-else-if="loadError"
      :error="loadError"
      testid="guardian-timeline-error"
      @retry="retry++"
    />
    <template v-else-if="timeline">
      <section aria-labelledby="guardian-school-period-heading" class="space-y-3">
        <h2 id="guardian-school-period-heading" class="text-lg font-semibold">
          {{ $t('school.timeline.periodStatus') }}
        </h2>
        <p v-if="classesWithPeriods.length === 0" data-testid="guardian-school-no-periods" class="text-sm text-surface-500">
          {{ $t('school.timeline.noPeriods') }}
        </p>
        <div
          v-for="schoolClass in classesWithPeriods"
          :key="schoolClass.teamId"
          class="rounded-xl border border-surface-200 p-4 dark:border-surface-700"
        >
          <h3 class="mb-2 font-semibold">{{ schoolClass.teamName }}</h3>
          <ol class="divide-y divide-surface-200 text-sm dark:divide-surface-700">
            <li v-for="period in schoolClass.periods" :key="period.periodNumber" class="flex flex-wrap items-baseline gap-x-3 gap-y-1 py-2">
              <span class="font-semibold">{{ $t('school.attendance.period.periodNumber', { n: period.periodNumber }) }}</span>
              <span v-if="period.subjectName">{{ period.subjectName }}</span>
              <span>{{ $t(`school.attendance.status.${period.status}`) }}</span>
              <span v-if="period.lateMinutes" class="text-surface-500">
                {{ $t('school.attendance.period.lateMinutes', { minutes: period.lateMinutes }) }}
              </span>
            </li>
          </ol>
        </div>
      </section>

      <section aria-labelledby="guardian-school-notice-heading" class="space-y-3 rounded-xl border border-surface-200 p-4 dark:border-surface-700">
        <h2 id="guardian-school-notice-heading" class="text-lg font-semibold">
          {{ $t('school.familyNotice.title') }}
        </h2>
        <p v-if="timeline.classes.length === 0" data-testid="guardian-school-no-classes" class="text-sm text-surface-500">
          {{ $t('school.guardianAttendance.noClasses') }}
        </p>
        <Button
          v-else-if="!noticeOpen"
          data-testid="guardian-school-notice-open"
          :label="$t('school.guardianAttendance.writeNotice')"
          @click="noticeOpen = true"
        />
        <template v-else>
          <div v-if="timeline.classes.length > 1">
            <label for="guardian-school-notice-class" class="mb-1 block text-sm text-surface-500">
              {{ $t('school.guardianAttendance.selectClass') }}
            </label>
            <Select
              v-model="selectedClassId"
              input-id="guardian-school-notice-class"
              :options="timeline.classes"
              option-label="teamName"
              option-value="teamId"
              :placeholder="$t('school.guardianAttendance.selectClass')"
              class="w-full"
            />
          </div>
          <p v-else-if="selectedClass" class="text-sm font-medium">{{ selectedClass.teamName }}</p>
          <FamilyAbsenceNoticeForm
            v-if="selectedClass"
            :key="selectedClass.teamId"
            :team-id="String(selectedClass.teamId)"
            :student-user-id="timeline.studentUserId"
            :initial-date="timeline.attendanceDate"
            :allowed-notice-types="allowedNoticeTypes"
            :submitting="submitting"
            @submit="onSubmit"
          />
        </template>
        <NuxtLink to="/me/attendance/notices#family-notice-history" class="inline-flex min-h-11 items-center text-sm font-medium text-primary hover:underline">
          {{ $t('school.familyNotice.history') }}
        </NuxtLink>
      </section>
    </template>
  </div>
</template>
