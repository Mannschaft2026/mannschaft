<script setup lang="ts">
import type { OnboardingProgressSummary, OnboardingProgressStatus } from '~/types/onboarding'

/** 表示中の1ページ分。ページ送りと状態の絞り込みはサーバー側で行う。 */
defineProps<{
  progresses: OnboardingProgressSummary[]
  total: number
  page: number
  status: OnboardingProgressStatus | 'ALL'
  loading?: boolean
}>()

const { t } = useI18n()
const emit = defineEmits<{
  select: [progress: OnboardingProgressSummary]
  remind: []
  page: [page: number]
  'update:status': [status: OnboardingProgressStatus | 'ALL']
}>()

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

const progressPercent = (progress: OnboardingProgressSummary) =>
  progress.totalSteps === 0 ? 0 : Math.round((progress.completedSteps / progress.totalSteps) * 100)
</script>

<template>
  <div>
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <SelectButton
        :model-value="status"
        class="flex-wrap"
        :options="statusOptions"
        option-label="label"
        option-value="value"
        :allow-empty="false"
        @update:model-value="(value: OnboardingProgressStatus | 'ALL') => emit('update:status', value)"
      />
      <Button :label="$t('onboarding.progress.remind')" icon="pi pi-bell" size="small" severity="warn" outlined @click="emit('remind')" />
    </div>

    <DataTable
      :value="progresses"
      :lazy="true"
      :paginator="true"
      :rows="20"
      :total-records="total"
      :first="page * 20"
      :loading="loading"
      data-key="id"
      striped-rows
      table-style="min-width: 48rem"
      :row-class="() => 'cursor-pointer'"
      @page="(e: { page: number }) => emit('page', e.page)"
      @row-click="(e: { data: OnboardingProgressSummary }) => emit('select', e.data)"
    >
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ $t('onboarding.progress.empty') }}</div>
      </template>
      <Column :header="$t('onboarding.progress.member')" header-class="whitespace-nowrap">
        <template #body="{ data }">
          {{ data.user.displayName || $t('onboarding.progress.unknown_member') }}
        </template>
      </Column>
      <Column :header="$t('onboarding.progress.rate')" header-class="whitespace-nowrap">
        <template #body="{ data }">
          <div class="flex items-center gap-2">
            <ProgressBar :value="progressPercent(data)" :show-value="false" class="w-24" style="height: 8px" />
            <span class="text-xs text-surface-500">{{ data.completedSteps }}/{{ data.totalSteps }}</span>
          </div>
        </template>
      </Column>
      <Column :header="$t('onboarding.status_label')" header-class="whitespace-nowrap">
        <template #body="{ data }">
          <Badge class="shrink-0 whitespace-nowrap" :value="statusLabel(data.status)" :severity="statusSeverity(data.status)" />
        </template>
      </Column>
      <Column :header="$t('onboarding.progress.deadline')" header-class="whitespace-nowrap">
        <template #body="{ data }">
          <span v-if="data.deadlineAt" class="text-sm">
            {{ formatDate(data.deadlineAt) }}
          </span>
          <span v-else class="text-surface-400">-</span>
        </template>
      </Column>
      <Column :header="$t('onboarding.progress.started_on')" header-class="whitespace-nowrap">
        <template #body="{ data }">
          <span class="text-sm">{{ formatDate(data.startedAt) }}</span>
        </template>
      </Column>
    </DataTable>
  </div>
</template>
