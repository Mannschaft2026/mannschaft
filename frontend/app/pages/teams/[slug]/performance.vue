<script setup lang="ts">
import type { PerformanceStats } from '~/types/performance'

definePageMeta({ layout: 'team', middleware: 'auth' })
const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const { getTeamStats } = usePerformanceApi()
const { showError } = useNotification()

const stats = ref<PerformanceStats[]>([])
const loading = ref(false)

async function load() {
  loading.value = true
  try {
    const res = await getTeamStats(teamSlug)
    stats.value = res.data
  } catch {
    showError(t('teamBusiness.performance.load_failed'))
  } finally {
    loading.value = false
  }
}

onGateOk(() => load())
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
  <div>
    <div class="mb-4">
      <PageHeader :title="$t('teamBusiness.performance.title')" />
    </div>

    <PageLoading v-if="loading" size="40px" />

    <div v-else class="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
      <SectionCard
        v-for="stat in stats"
        :key="stat.metricId"
        :title="stat.metricName"
      >
        <div class="flex items-end gap-4">
          <div>
            <p class="text-2xl font-bold text-primary">{{ stat.teamAverage.toFixed(1) }}</p>
            <p class="text-xs text-surface-400">
              {{ stat.unit ? $t('teamBusiness.performance.team_average_unit', { unit: stat.unit }) : $t('teamBusiness.performance.team_average') }}
            </p>
          </div>
          <div>
            <p class="text-lg font-semibold text-green-600">{{ stat.teamBest.toFixed(1) }}</p>
            <p class="text-xs text-surface-400">{{ $t('teamBusiness.performance.best') }}</p>
          </div>
        </div>
        <p class="mt-2 text-xs text-surface-400">{{ $t('teamBusiness.performance.records', { count: stat.totalRecords }) }}</p>
      </SectionCard>
    </div>

    <DashboardEmptyState
      v-if="!loading && stats.length === 0"
      icon="pi pi-chart-line"
      :message="$t('teamBusiness.performance.empty')"
    />
  </div>
    </template>
  </div>
</template>
