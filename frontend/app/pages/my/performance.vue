<script setup lang="ts">
import type { MyTeamPerformance } from '~/types/performance'
import { formatNumericLocalDate } from '~/utils/localDate'

definePageMeta({ middleware: 'auth' })

const { getMyPerformance } = usePerformanceApi()
const { handleApiError } = useErrorHandler()
const { t, locale } = useI18n()

const teams = ref<MyTeamPerformance[]>([])
const loading = ref(true)
const failed = ref(false)
const loadError = shallowRef<unknown>()

async function load() {
  loading.value = true
  failed.value = false
  try {
    teams.value = (await getMyPerformance()).data
  } catch (e) {
    failed.value = true
    loadError.value = e
    // 5xx の通知は useApi が一元的に出す（規約 §12）
    handleApiError(e, 'my-performance', t('personal_pages.performance.load_error'))
  } finally {
    loading.value = false
  }
}

const formatNumber = (value: number, maximumFractionDigits: number) =>
  new Intl.NumberFormat(locale.value, { maximumFractionDigits }).format(value)

/** 記録は小数 4 桁まで持つので、元の桁のまま出す。割り切れない平均だけ小数 2 桁までにする。 */
function withUnit(value: number, unit: string | null | undefined, maximumFractionDigits = 4) {
  const number = formatNumber(value, maximumFractionDigits)
  return unit ? `${number} ${unit}` : number
}

onMounted(() => load())
</script>

<template>
  <div class="mx-auto max-w-3xl">
    <PageHeader :title="$t('myPage.cards.performance.label')" back-to="/my" />
    <PageLoading v-if="loading" size="40px" />
    <DashboardErrorState v-else-if="failed" :error="loadError" @retry="load" />
    <DashboardEmptyState v-else-if="teams.length === 0" icon="pi pi-chart-bar" :message="$t('personal_pages.performance.empty')" />
    <div v-else class="flex flex-col gap-6">
      <section v-for="team in teams" :key="team.teamId">
        <h2 class="mb-3 break-words text-lg font-semibold">{{ team.teamName }}</h2>
        <div class="grid gap-4 sm:grid-cols-2">
          <SectionCard v-for="metric in team.metrics" :key="metric.metricId" class="min-w-0" data-testid="my-metric">
            <h3 class="break-words text-sm text-surface-500 dark:text-surface-300">{{ metric.name }}</h3>
            <p class="mt-1 text-xs text-surface-500 dark:text-surface-300">{{ $t(`personal_pages.performance.aggregation.${metric.aggregationType}`) }}</p>
            <p class="break-words text-2xl font-bold text-primary" data-testid="aggregated-value">{{ withUnit(metric.aggregatedValue, metric.unit, metric.aggregationType === 'AVG' ? 2 : undefined) }}</p>
            <p v-if="metric.targetValue != null" class="break-words text-sm">
              {{ $t('personal_pages.performance.target', { value: withUnit(metric.targetValue, metric.unit) }) }}
            </p>
            <!-- 達成率は「値 ÷ 目標」なので、小さいほど良い指標（最小）では未達でも 100% を超える。誤解を招くため出さない -->
            <p v-if="metric.achievementRate != null && metric.aggregationType !== 'MIN'" class="text-sm">
              {{ $t('personal_pages.performance.achievement_rate', { rate: formatNumber(metric.achievementRate * 100, 1) }) }}
            </p>
            <div v-if="metric.latestRecord" class="mt-3 text-sm">
              <p class="text-xs text-surface-500 dark:text-surface-300">{{ $t('personal_pages.performance.latest_record') }}</p>
              <p class="flex flex-wrap gap-x-2">
                <time :datetime="metric.latestRecord.recordedDate">{{ formatNumericLocalDate(metric.latestRecord.recordedDate, locale) }}</time>
                <span class="min-w-0 break-words">{{ withUnit(metric.latestRecord.value, metric.unit) }}</span>
              </p>
              <p v-if="metric.latestRecord.note" class="whitespace-pre-wrap break-words text-surface-600 dark:text-surface-300">{{ metric.latestRecord.note }}</p>
            </div>
          </SectionCard>
        </div>
      </section>
    </div>
  </div>
</template>
