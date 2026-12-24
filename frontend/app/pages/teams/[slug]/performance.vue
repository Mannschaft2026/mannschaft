<script setup lang="ts">
import type { TeamPerformanceStats } from '~/types/performance'

definePageMeta({ layout: 'team', middleware: 'auth' })
const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const { getTeamStats } = usePerformanceApi()
const { showError } = useNotification()
const { markIfDenied } = useScopeNotFound()
const { formatLocalDateRange } = useDatetime()

const stats = ref<TeamPerformanceStats | null>(null)
const loading = ref(false)
const loadError = ref<unknown>(null)

async function load() {
  loading.value = true
  loadError.value = null
  try {
    const res = await getTeamStats(teamSlug)
    stats.value = res.data
  } catch (e) {
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
    loadError.value = e
    showError(t('teamBusiness.performance.load_failed'))
  } finally {
    loading.value = false
  }
}

/** 値が無い（記録なし・最高記録を持たない指標）ときは「—」。 */
function formatValue(value: number | null | undefined): string {
  return value == null ? '—' : value.toFixed(1)
}

onGateOk(() => load())
</script>

<template>
  <div>
    <ScopeNotFound v-if="gateState === 'notFound'" />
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

    <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="load" />

    <template v-else-if="stats && stats.metrics.length > 0">
    <p class="mb-3 text-xs text-surface-400">
      {{ $t('teamBusiness.performance.period', { range: formatLocalDateRange(stats.period.from, stats.period.to) }) }}
    </p>
    <div class="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
      <SectionCard
        v-for="stat in stats.metrics"
        :key="stat.metricId"
        :title="stat.name"
      >
        <div class="flex items-end gap-4">
          <div>
            <p class="text-2xl font-bold text-primary">{{ formatValue(stat.recordCount > 0 ? stat.teamAvg : null) }}</p>
            <p class="text-xs text-surface-400">
              {{ stat.unit ? $t('teamBusiness.performance.team_average_unit', { unit: stat.unit }) : $t('teamBusiness.performance.team_average') }}
            </p>
          </div>
          <div>
            <p class="text-lg font-semibold text-green-600">{{ formatValue(stat.teamBest) }}</p>
            <p class="text-xs text-surface-400">{{ $t('teamBusiness.performance.best') }}</p>
          </div>
        </div>
        <p class="mt-2 text-xs text-surface-400">{{ $t('teamBusiness.performance.records', { count: stat.recordCount }) }}</p>
      </SectionCard>
    </div>
    </template>

    <DashboardEmptyState
      v-else-if="stats"
      icon="pi pi-chart-line"
      :message="$t('teamBusiness.performance.empty')"
    />
  </div>
    </template>
  </div>
</template>
