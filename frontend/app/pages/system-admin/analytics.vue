<script setup lang="ts">
import dayjs from 'dayjs'
import type { ChartData, ChartOptions } from 'chart.js'
import type { AnalyticsTrendParams } from '~/composables/useSystemAdminAnalyticsApi'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const analyticsApi = useSystemAdminAnalyticsApi()
const notification = useNotification()
const { userTimezone } = useDatetime()

// ---- 期間選択 ----
const periodOptions = computed(() => [
  { label: t('admin_system.analytics.this_month'), value: 'this_month' },
  { label: t('admin_system.analytics.last_month'), value: 'last_month' },
  { label: t('admin_system.analytics.last_3_months'), value: 'last_3_months' },
  { label: t('admin_system.analytics.this_year'), value: 'this_year' },
])
const selectedPeriod = ref<string>('this_month')

/** 期間と集計単位。日次は90日までしか取得できないため、長い期間は週次・月次で取る。 */
function getPeriodRange(period: string): Required<AnalyticsTrendParams> {
  const now = dayjs().tz(userTimezone.value)
  const fmt = (d: dayjs.Dayjs) => d.format('YYYY-MM-DD')

  if (period === 'this_month') {
    return { from: fmt(now.startOf('month')), to: fmt(now.endOf('month')), granularity: 'DAILY' }
  }
  if (period === 'last_month') {
    const last = now.subtract(1, 'month')
    return { from: fmt(last.startOf('month')), to: fmt(last.endOf('month')), granularity: 'DAILY' }
  }
  if (period === 'last_3_months') {
    return { from: fmt(now.subtract(3, 'month').startOf('month')), to: fmt(now), granularity: 'WEEKLY' }
  }
  // this_year
  return { from: fmt(now.startOf('year')), to: fmt(now), granularity: 'MONTHLY' }
}

// ---- データ ----
type AnyRecord = Record<string, unknown>

const loading = ref(true)
const revenueSummary = ref<AnyRecord | null>(null)
const revenueTrend = ref<AnyRecord | null>(null)
const usersTrend = ref<AnyRecord | null>(null)
const churnAnalysis = ref<AnyRecord | null>(null)
const moduleRanking = ref<AnyRecord | null>(null)

// 収益系（課金）は失敗を null(=ゼロ/空) と区別して表示する。取得失敗を「収益ゼロ」に見せない。
const revenueSummaryError = ref(false)
const revenueTrendError = ref(false)

/** 最後に始めた取得の番号。期間を続けて変えたとき、遅れて届いた前の期間の応答を捨てるために使う。 */
let latestLoad = 0

async function load() {
  const current = ++latestLoad
  let summaryFailed = false
  let trendFailed = false
  loading.value = true
  try {
    const range = getPeriodRange(selectedPeriod.value)
    // 1 API の不通で全体を白紙化しない部分描画。ただし収益系（課金・🔴）は失敗をエラー状態として
    // 表示し、その他統計（🟡）はログで表面化のうえ従来どおり fallback（null）を維持する。
    const [summary, trend, users, churn, modules] = await Promise.all([
      analyticsApi.getRevenueSummary().catch((e) => {
        console.error('[system-admin] 収益サマリの取得に失敗', e)
        summaryFailed = true
        return null
      }),
      analyticsApi.getRevenueTrend(range).catch((e) => {
        console.error('[system-admin] 収益トレンドの取得に失敗', e)
        trendFailed = true
        return null
      }),
      analyticsApi.getUsersTrend(range).catch((e) => {
        console.warn('[system-admin] ユーザー増減の取得に失敗（データなし表示にフォールバック）', e)
        return null
      }),
      analyticsApi.getChurnAnalysis().catch((e) => {
        console.warn('[system-admin] 解約分析の取得に失敗（データなし表示にフォールバック）', e)
        return null
      }),
      analyticsApi.getModuleRanking().catch((e) => {
        console.warn('[system-admin] モジュールランキングの取得に失敗（データなし表示にフォールバック）', e)
        return null
      }),
    ])
    if (current !== latestLoad) return
    revenueSummaryError.value = summaryFailed
    revenueTrendError.value = trendFailed
    revenueSummary.value = (summary as { data: AnyRecord } | null)?.data ?? null
    revenueTrend.value = (trend as { data: AnyRecord } | null)?.data ?? null
    usersTrend.value = (users as { data: AnyRecord } | null)?.data ?? null
    churnAnalysis.value = (churn as { data: AnyRecord } | null)?.data ?? null
    moduleRanking.value = (modules as { data: AnyRecord } | null)?.data ?? null
  } catch {
    if (current === latestLoad) notification.error(t('admin_system.analytics.load_failed'))
  } finally {
    if (current === latestLoad) loading.value = false
  }
}

watch(selectedPeriod, load)
onMounted(load)

// ---- KPI計算 ----
const mrr = computed(() => {
  const v = revenueSummary.value?.mrr
  return typeof v === 'number' ? v.toLocaleString() : '—'
})

const mrrGrowthRate = computed(() => {
  const v = revenueSummary.value?.mrrGrowthRate
  if (typeof v !== 'number') return null
  return v
})

const totalUsers = computed(() => {
  const v = revenueSummary.value?.totalActiveUsers
  return typeof v === 'number' ? v.toLocaleString() : '—'
})

const churnRate = computed(() => {
  const points = (churnAnalysis.value?.points as AnyRecord[] | undefined) ?? []
  if (points.length === 0) return '—'
  const latest = points[points.length - 1]
  const v = latest?.userChurnRate
  return typeof v === 'number' ? (v * 100).toFixed(1) + '%' : '—'
})

const payingUsers = computed(() => {
  const v = revenueSummary.value?.payingUsers
  return typeof v === 'number' ? v.toLocaleString() : '—'
})

// ---- グラフ ----
// 描画（canvas の出現を契機にした生成・差し替え・破棄）と、データが空のときの表示は BaseChart に任せる。
const revenuePoints = computed(() => (revenueTrend.value?.points as AnyRecord[] | undefined) ?? [])
const revenueChartData = computed<ChartData<'line'>>(() => ({
  labels: revenuePoints.value.map((p) => String(p.period ?? '')),
  datasets: [
    {
      label: t('admin_system.analytics.net_revenue'),
      data: revenuePoints.value.map((p) => Number(p.netRevenue ?? 0)),
      borderColor: '#6366f1',
      backgroundColor: 'rgba(99, 102, 241, 0.1)',
      fill: true,
      tension: 0.3,
      pointRadius: 4,
    },
  ],
}))
const revenueChartOptions: ChartOptions<'line'> = {
  responsive: true,
  maintainAspectRatio: false,
  plugins: { legend: { position: 'top' } },
  scales: { y: { beginAtZero: true } },
}

const usersPoints = computed(() => (usersTrend.value?.points as AnyRecord[] | undefined) ?? [])
const usersChartData = computed<ChartData<'bar'>>(() => ({
  labels: usersPoints.value.map((p) => String(p.period ?? '')),
  datasets: [
    {
      label: t('admin_system.analytics.new_users'),
      data: usersPoints.value.map((p) => Number(p.newUsers ?? 0)),
      backgroundColor: '#22c55e',
    },
    {
      label: t('admin_system.analytics.churned_users'),
      // 0 から引く（符号の反転だと、離脱 0 人が「-0」と表示される）
      data: usersPoints.value.map((p) => 0 - Number(p.churnedUsers ?? 0)),
      backgroundColor: '#ef4444',
    },
  ],
}))
const usersChartOptions: ChartOptions<'bar'> = {
  responsive: true,
  maintainAspectRatio: false,
  plugins: { legend: { position: 'top' } },
  scales: { y: { beginAtZero: false } },
}

// ---- モジュールランキング ----
const moduleRows = computed(() => {
  const modules = (moduleRanking.value?.modules as AnyRecord[] | undefined) ?? []
  return modules.slice(0, 10)
})
</script>

<template>
  <div class="mx-auto max-w-screen-xl">
    <!-- ヘッダー -->
    <div class="mb-6 flex items-center justify-between">
      <div>
        <div class="mb-1 flex items-center gap-2">
          <span
            class="rounded-full bg-red-100 px-2.5 py-0.5 text-xs font-semibold text-red-600 dark:bg-red-900/30 dark:text-red-400"
          >
            SYSTEM ADMIN
          </span>
        </div>
        <h1 class="text-2xl font-bold text-surface-800 dark:text-surface-100">{{ $t('admin_system.analytics.title') }}</h1>
        <p class="mt-0.5 text-sm text-surface-500">{{ $t('admin_system.analytics.description') }}</p>
      </div>
      <div class="flex items-center gap-3">
        <Select
          v-model="selectedPeriod"
          :options="periodOptions"
          option-label="label"
          option-value="value"
          class="w-48"
        />
        <Button
          v-tooltip.left="$t('admin_system.analytics.reload')"
          icon="pi pi-refresh"
          text
          rounded
          :loading="loading"
          @click="load"
        />
      </div>
    </div>

    <PageLoading v-if="loading" />

    <template v-else>
      <!-- 収益サマリ取得失敗（課金・🔴）: KPI を「ゼロ」に見せず失敗として表示する -->
      <p
        v-if="revenueSummaryError"
        class="mb-6 rounded border border-red-300 bg-red-50 p-3 text-sm text-red-700 dark:border-red-800 dark:bg-red-900/20 dark:text-red-300"
        role="alert"
      >
        {{ $t('error.section_load_failed') }}
      </p>
      <!-- KPIカード -->
      <div class="mb-6 grid grid-cols-1 gap-6 md:grid-cols-2 xl:grid-cols-4">
        <Card>
          <template #content>
            <div class="flex items-start justify-between">
              <div>
                <p class="text-sm text-surface-500">{{ $t('admin_system.analytics.mrr') }}</p>
                <p class="mt-1 text-3xl font-bold text-indigo-600 dark:text-indigo-400">
                  ¥{{ mrr }}
                </p>
              </div>
              <div
                class="flex h-10 w-10 items-center justify-center rounded-lg bg-indigo-50 dark:bg-indigo-900/20"
              >
                <i class="pi pi-dollar text-lg text-indigo-500" />
              </div>
            </div>
            <div
              v-if="mrrGrowthRate !== null"
              class="mt-2 text-xs"
              :class="mrrGrowthRate >= 0 ? 'text-green-600' : 'text-red-500'"
            >
              <i :class="mrrGrowthRate >= 0 ? 'pi pi-arrow-up' : 'pi pi-arrow-down'" />
              {{ $t('admin_system.analytics.month_over_month', { rate: Math.abs(mrrGrowthRate * 100).toFixed(1) }) }}
            </div>
          </template>
        </Card>

        <Card>
          <template #content>
            <div class="flex items-start justify-between">
              <div>
                <p class="text-sm text-surface-500">{{ $t('admin_system.analytics.active_users') }}</p>
                <p class="mt-1 text-3xl font-bold text-green-600 dark:text-green-400">
                  {{ totalUsers }}
                </p>
              </div>
              <div
                class="flex h-10 w-10 items-center justify-center rounded-lg bg-green-50 dark:bg-green-900/20"
              >
                <i class="pi pi-users text-lg text-green-500" />
              </div>
            </div>
            <div class="mt-2 text-xs text-surface-400">{{ $t('admin_system.analytics.paying_users_count', { count: payingUsers }) }}</div>
          </template>
        </Card>

        <Card>
          <template #content>
            <div class="flex items-start justify-between">
              <div>
                <p class="text-sm text-surface-500">{{ $t('admin_system.analytics.churn_rate_latest') }}</p>
                <p class="mt-1 text-3xl font-bold text-red-600 dark:text-red-400">
                  {{ churnRate }}
                </p>
              </div>
              <div
                class="flex h-10 w-10 items-center justify-center rounded-lg bg-red-50 dark:bg-red-900/20"
              >
                <i class="pi pi-user-minus text-lg text-red-500" />
              </div>
            </div>
            <div class="mt-2 text-xs text-surface-400">{{ $t('admin_system.analytics.user_churn_rate') }}</div>
          </template>
        </Card>

        <Card>
          <template #content>
            <div class="flex items-start justify-between">
              <div>
                <p class="text-sm text-surface-500">{{ $t('admin_system.analytics.converted_users') }}</p>
                <p class="mt-1 text-3xl font-bold text-amber-600 dark:text-amber-400">
                  {{ payingUsers }}
                </p>
              </div>
              <div
                class="flex h-10 w-10 items-center justify-center rounded-lg bg-amber-50 dark:bg-amber-900/20"
              >
                <i class="pi pi-credit-card text-lg text-amber-500" />
              </div>
            </div>
            <div class="mt-2 text-xs text-surface-400">
              {{
                $t('admin_system.analytics.conversion_rate', {
                  rate:
                    revenueSummary?.payingRatio !== undefined
                      ? (Number(revenueSummary.payingRatio) * 100).toFixed(1) + '%'
                      : '—',
                })
              }}
            </div>
          </template>
        </Card>
      </div>

      <!-- グラフエリア -->
      <div class="mb-6 grid grid-cols-1 gap-6 xl:grid-cols-2">
        <!-- 収益トレンド -->
        <div
          class="rounded-xl border border-surface-300 bg-surface-0 p-6 dark:border-surface-600 dark:bg-surface-800"
        >
          <h2 class="mb-4 text-base font-semibold text-surface-700 dark:text-surface-200">
            {{ $t('admin_system.analytics.revenue_trend') }}
          </h2>
          <div
            v-if="revenueTrendError"
            class="flex h-64 items-center justify-center text-sm text-red-600 dark:text-red-400"
            role="alert"
          >
            {{ $t('error.section_load_failed') }}
          </div>
          <BaseChart
            v-else
            type="line"
            height-class="h-64"
            :data="revenueChartData"
            :options="revenueChartOptions"
            :empty-message="$t('admin_system.analytics.no_data')"
          />
        </div>

        <!-- ユーザー増減 -->
        <div
          class="rounded-xl border border-surface-300 bg-surface-0 p-6 dark:border-surface-600 dark:bg-surface-800"
        >
          <h2 class="mb-4 text-base font-semibold text-surface-700 dark:text-surface-200">
            {{ $t('admin_system.analytics.user_changes') }}
          </h2>
          <BaseChart
            type="bar"
            height-class="h-64"
            :data="usersChartData"
            :options="usersChartOptions"
            :empty-message="$t('admin_system.analytics.no_data')"
          />
        </div>
      </div>

      <!-- モジュール別収益ランキング -->
      <div
        class="rounded-xl border border-surface-300 bg-surface-0 p-6 dark:border-surface-600 dark:bg-surface-800"
      >
        <h2 class="mb-4 text-base font-semibold text-surface-700 dark:text-surface-200">
          {{ $t('admin_system.analytics.module_ranking') }}
        </h2>
        <DataTable
          :value="moduleRows"
          striped-rows
          class="text-sm"
          :rows="10"
        >
          <template #empty>
            <div class="py-6 text-center text-surface-400">{{ $t('admin_system.analytics.no_data') }}</div>
          </template>
          <Column header="#" style="width: 3rem">
            <template #body="{ index }">
              <span class="font-semibold text-surface-500">{{ index + 1 }}</span>
            </template>
          </Column>
          <Column field="moduleName" :header="$t('admin_system.analytics.module_name')" />
          <Column field="activeTeams" :header="$t('admin_system.analytics.active_teams')">
            <template #body="{ data: row }">
              {{ Number(row.activeTeams ?? 0).toLocaleString() }}
            </template>
          </Column>
          <Column field="revenue" :header="$t('admin_system.analytics.revenue')">
            <template #body="{ data: row }">
              ¥{{ Number(row.revenue ?? 0).toLocaleString() }}
            </template>
          </Column>
          <Column field="revenueSharePct" :header="$t('admin_system.analytics.revenue_share')">
            <template #body="{ data: row }">
              {{ row.revenueSharePct !== undefined ? (Number(row.revenueSharePct) * 100).toFixed(1) + '%' : '—' }}
            </template>
          </Column>
          <Column field="growthRate" :header="$t('admin_system.analytics.growth_rate')">
            <template #body="{ data: row }">
              <span
                :class="Number(row.growthRate ?? 0) >= 0 ? 'text-green-600' : 'text-red-500'"
              >
                {{ row.growthRate !== undefined ? (Number(row.growthRate) * 100).toFixed(1) + '%' : '—' }}
              </span>
            </template>
          </Column>
          <Column field="churnRate" :header="$t('admin_system.analytics.churn_rate')">
            <template #body="{ data: row }">
              {{ row.churnRate !== undefined ? (Number(row.churnRate) * 100).toFixed(1) + '%' : '—' }}
            </template>
          </Column>
        </DataTable>
      </div>
    </template>
  </div>
</template>
