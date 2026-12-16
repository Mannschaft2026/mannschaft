<script setup lang="ts">
import type { CareLinkResponse } from '~/types/careLink'
import { guardianSchoolChildren } from '~/utils/guardianSchoolChildren'

defineProps<{ attendancePath: string }>()

const { getMyRecipients } = useCareLinkApi()
const { captureQuiet } = useErrorReport()
const children = shallowRef<CareLinkResponse[]>([])
const loading = ref(false)
const loadError = shallowRef<unknown>(null)
let active = true

onScopeDispose(() => { active = false })

async function loadRecipients() {
  loading.value = true
  loadError.value = null
  try {
    const { data } = await getMyRecipients()
    if (!active) return
    children.value = [...guardianSchoolChildren(data).values()]
  } catch (error) {
    if (!active) return
    loadError.value = error
    captureQuiet(error, { context: '子ども別学校出欠カードのケア対象取得' })
  } finally {
    if (active) loading.value = false
  }
}

onMounted(loadRecipients)
</script>

<template>
  <section
    v-if="loading || loadError || children.length"
    class="mt-8"
    aria-labelledby="guardian-school-attendance-heading"
  >
    <h2 id="guardian-school-attendance-heading" class="mb-3 text-lg font-semibold">
      {{ $t('school.guardianAttendance.title') }}
    </h2>
    <PageLoading v-if="loading" />
    <DashboardErrorState
      v-else-if="loadError"
      :error="loadError"
      testid="guardian-school-attendance-error"
      @retry="loadRecipients"
    />
    <div v-else class="grid grid-cols-2 gap-3 md:grid-cols-3 lg:grid-cols-4">
      <NuxtLink
        v-for="child in children"
        :key="child.careRecipientUserId"
        :to="`${attendancePath}/${child.careRecipientUserId}`"
        class="flex flex-col items-center gap-2 rounded-xl border border-surface-200 bg-surface-0 p-4 text-center transition-shadow hover:shadow-md dark:border-surface-700 dark:bg-surface-900"
      >
        <i class="pi pi-calendar text-3xl text-primary" aria-hidden="true" />
        <span class="min-w-0 text-sm font-semibold text-surface-800 [overflow-wrap:anywhere] dark:text-surface-100">
          {{ child.careRecipientDisplayName }}
        </span>
        <span class="text-xs text-surface-500">{{ $t('school.guardianAttendance.cardDescription') }}</span>
      </NuxtLink>
    </div>
  </section>
</template>
