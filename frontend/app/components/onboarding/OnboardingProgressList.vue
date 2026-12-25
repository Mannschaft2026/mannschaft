<script setup lang="ts">
import type { OnboardingProgress, OnboardingProgressStatus } from '~/types/onboarding'

defineProps<{
  progresses: OnboardingProgress[]
  loading?: boolean
}>()

const { t } = useI18n()
const emit = defineEmits<{
  select: [progress: OnboardingProgress]
  remind: []
}>()

const statusFilter = ref<OnboardingProgressStatus | 'ALL'>('ALL')
const { formatDate } = useDatetime()

// 選択肢は表示中の言語切替に追従させる
const statusOptions = computed(() => [
  { label: t('onboarding.progress.all'), value: 'ALL' },
  { label: t('onboarding.progress.status.IN_PROGRESS'), value: 'IN_PROGRESS' },
  { label: t('onboarding.progress.status.COMPLETED'), value: 'COMPLETED' },
  { label: t('onboarding.progress.status.SKIPPED'), value: 'SKIPPED' },
])

const statusSeverity = (status: OnboardingProgressStatus) => {
  const map: Record<string, string> = { IN_PROGRESS: 'info', COMPLETED: 'success', SKIPPED: 'warn' }
  return map[status] ?? 'info'
}

const statusLabel = (status: OnboardingProgressStatus) => {
  const map: Record<string, string> = { IN_PROGRESS: t('onboarding.progress.status.IN_PROGRESS'), COMPLETED: t('onboarding.progress.status.COMPLETED'), SKIPPED: t('onboarding.progress.status.SKIPPED') }
  return map[status] ?? status
}


</script>

<template>
  <div>
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <SelectButton v-model="statusFilter" class="flex-wrap" :options="statusOptions" option-label="label" option-value="value" />
      <Button :label="$t('onboarding.progress.remind')" icon="pi pi-bell" size="small" severity="warn" outlined @click="emit('remind')" />
    </div>

    <DataTable
      :value="statusFilter === 'ALL' ? progresses : progresses.filter(p => p.status === statusFilter)"
      :loading="loading"
      data-key="id"
      striped-rows
      :row-class="() => 'cursor-pointer'"
      @row-click="(e: { data: OnboardingProgress }) => emit('select', e.data)"
    >
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ $t('onboarding.progress.empty') }}</div>
      </template>
      <Column field="userName" :header="$t('onboarding.progress.member')" />
      <Column :header="$t('onboarding.progress.rate')">
        <template #body="{ data }">
          <div class="flex items-center gap-2">
            <ProgressBar :value="Math.round((data.completedSteps / data.totalSteps) * 100)" :show-value="false" class="w-24" style="height: 8px" />
            <span class="text-xs text-surface-500">{{ data.completedSteps }}/{{ data.totalSteps }}</span>
          </div>
        </template>
      </Column>
      <Column :header="$t('onboarding.status_label')">
        <template #body="{ data }">
          <Badge class="shrink-0 whitespace-nowrap" :value="statusLabel(data.status)" :severity="statusSeverity(data.status)" />
        </template>
      </Column>
      <Column :header="$t('onboarding.progress.deadline')">
        <template #body="{ data }">
          <span v-if="data.deadlineAt" class="text-sm">
            {{ formatDate(data.deadlineAt) }}
          </span>
          <span v-else class="text-surface-400">-</span>
        </template>
      </Column>
      <Column :header="$t('onboarding.progress.started_on')">
        <template #body="{ data }">
          <span class="text-sm">{{ formatDate(data.startedAt) }}</span>
        </template>
      </Column>
    </DataTable>
  </div>
</template>
