<script setup lang="ts">
import type { TeamMetricStats } from '~/types/performance'

definePageMeta({ layout: 'team', middleware: 'auth' })
const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const { getTeamStats } = usePerformanceApi()
const { showError } = useNotification()
const { markIfDenied } = useScopeNotFound()

const metrics = ref<TeamMetricStats[]>([])
const loading = ref(false)
const failed = ref(false)
const loadError = shallowRef<unknown>()

async function load() {
  loading.value = true
  failed.value = false
  try {
    const res = await getTeamStats(teamSlug)
    metrics.value = res.data.metrics
  } catch (e) {
    failed.value = true
    loadError.value = e
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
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
    <DashboardErrorState v-else-if="failed" :error="loadError" @retry="load" />

    <div v-else class="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
      <SectionCard
        v-for="metric in metrics"
        :key="metric.metricId"
        :title="metric.name"
      >
        <div class="flex items-end gap-4">
          <div>
            <p class="text-2xl font-bold text-primary" data-testid="team-avg">{{ metric.recordCount > 0 ? metric.teamAvg.toFixed(1) : '—' }}</p>
            <p class="text-xs text-surface-400">
              {{ metric.unit ? $t('teamBusiness.performance.team_average_unit', { unit: metric.unit }) : $t('teamBusiness.performance.team_average') }}
            </p>
          </div>
          <div>
            <p class="text-lg font-semibold text-green-600" data-testid="team-best">{{ metric.teamBest?.toFixed(1) ?? '—' }}</p>
            <p class="text-xs text-surface-400">{{ $t('teamBusiness.performance.best') }}</p>
          </div>
        </div>
        <p class="mt-2 text-xs text-surface-400">{{ $t('teamBusiness.performance.records', { count: metric.recordCount }) }}</p>
      </SectionCard>
    </div>

    <DashboardEmptyState
      v-if="!loading && !failed && metrics.length === 0"
      icon="pi pi-chart-line"
      :message="$t('teamBusiness.performance.empty')"
    />
  </div>
    </template>
  </div>
</template>
