<script setup lang="ts">
import type { PerformanceStats } from '~/types/performance'

definePageMeta({ layout: 'team', middleware: 'auth' })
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
    showError('パフォーマンスデータの取得に失敗しました')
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
      <PageHeader title="パフォーマンス" />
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
              チーム平均{{ stat.unit ? ` (${stat.unit})` : '' }}
            </p>
          </div>
          <div>
            <p class="text-lg font-semibold text-green-600">{{ stat.teamBest.toFixed(1) }}</p>
            <p class="text-xs text-surface-400">最高記録</p>
          </div>
        </div>
        <p class="mt-2 text-xs text-surface-400">{{ stat.totalRecords }}件のデータ</p>
      </SectionCard>
    </div>

    <DashboardEmptyState
      v-if="!loading && stats.length === 0"
      icon="pi pi-chart-line"
      message="パフォーマンスデータがありません"
    />
  </div>
    </template>
  </div>
</template>
