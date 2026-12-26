<script setup lang="ts">
import type { ChartRecordSummary, MyChartDetail, MyChartPhoto } from '~/types/chart'

definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const chartApi = useChartApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const { formatCalendarDay } = useDatetime()

const charts = ref<ChartRecordSummary[]>([])
const totalRecords = ref(0)
const loading = ref(true)
const selectedChart = ref<MyChartDetail | null>(null)
const showDetail = ref(false)

async function loadData(page = 0) {
  loading.value = true
  try {
    const res = await chartApi.listMyCharts({ page, size: 20 })
    charts.value = res.data ?? []
    totalRecords.value = res.meta?.total ?? 0
  } catch {
    notification.error(t('chartRecord.toast.loadFailed'))
  } finally {
    loading.value = false
  }
}

/**
 * 詳細は本人向けの API（/api/v1/charts/me/{id}）で取る（CMP-261205-2113 AC-15）。
 * チームのカルテ詳細 API は管理者専用。チームへの在籍は問わないので teamId が無くても開ける（M-6）
 */
async function handleSelect(chart: ChartRecordSummary) {
  if (chart.id == null) return
  try {
    selectedChart.value = (await chartApi.getMyChart(chart.id)).data ?? null
    showDetail.value = selectedChart.value !== null
  } catch (e) {
    handleApiError(e)
  }
}

/** 写真の代替テキスト。本人向けの写真はスタッフのメモを持たないので、写真の種別を出す */
function photoAlt(photo: MyChartPhoto): string {
  if (photo.photoType === 'BEFORE') return t('chartRecord.photo.before')
  if (photo.photoType === 'AFTER') return t('chartRecord.photo.after')
  return t('chartRecord.photo.photos')
}

onMounted(() => loadData())
</script>

<template>
  <div class="mx-auto max-w-3xl min-w-0">
    <PageHeader :title="t('chartRecord.page.myTitle')" back-to="/my" />

    <PageLoading v-if="loading" />

    <div v-else class="flex flex-col gap-3">
      <div
        v-for="chart in charts"
        :key="chart.id"
        :data-testid="`my-chart-${chart.id}`"
        class="min-w-0 cursor-pointer rounded-xl border border-surface-300 bg-surface-0 p-4 transition-shadow hover:shadow-md"
        @click="handleSelect(chart)"
      >
        <h3 class="text-sm font-semibold">
          {{ formatCalendarDay(chart.visitDate) }}
        </h3>
        <!-- M9: BE のマイカルテ一覧は担当名を返さないため、代わりの表記を出す（BE は別 CMP） -->
        <p class="mt-1 text-xs text-surface-500">
          {{ t('chartRecord.detail.staff') }}: {{ chart.staffDisplayName || t('chartRecord.fallback.staff') }}
        </p>
        <p v-if="chart.chiefComplaint" class="mt-1 line-clamp-2 text-sm text-surface-600">
          {{ chart.chiefComplaint }}
        </p>
      </div>
      <DashboardEmptyState v-if="charts.length === 0" icon="pi-file-edit" :message="t('chartRecord.list.empty')" />
    </div>

    <Dialog v-model:visible="showDetail" :header="t('chartRecord.detail.title')" :modal="true" class="w-full max-w-2xl">
      <template v-if="selectedChart">
        <div class="space-y-3">
          <div class="grid gap-3 md:grid-cols-2">
            <div class="min-w-0">
              <span class="text-sm text-surface-500">{{ t('chartRecord.detail.visitDate') }}:</span>
              {{ formatCalendarDay(selectedChart.visitDate) }}
            </div>
            <div class="min-w-0">
              <span class="text-sm text-surface-500">{{ t('chartRecord.detail.staff') }}:</span>
              {{ selectedChart.staffDisplayName || t('chartRecord.fallback.staff') }}
            </div>
          </div>
          <div v-if="selectedChart.chiefComplaint">
            <p class="text-sm text-surface-500">{{ t('chartRecord.detail.chiefComplaint') }}</p>
            <p class="whitespace-pre-wrap break-words">{{ selectedChart.chiefComplaint }}</p>
          </div>
          <div v-if="selectedChart.treatmentNote">
            <p class="text-sm text-surface-500">{{ t('chartRecord.detail.treatmentNote') }}</p>
            <p class="whitespace-pre-wrap break-words">{{ selectedChart.treatmentNote }}</p>
          </div>
          <div v-if="selectedChart.nextRecommendation">
            <p class="text-sm text-surface-500">{{ t('chartRecord.detail.nextRecommendation') }}</p>
            <p class="whitespace-pre-wrap break-words">{{ selectedChart.nextRecommendation }}</p>
          </div>
          <div v-if="selectedChart.nextVisitRecommendedDate">
            <p class="text-sm text-surface-500">{{ t('chartRecord.detail.nextVisitRecommendedDate') }}</p>
            <p>{{ formatCalendarDay(selectedChart.nextVisitRecommendedDate) }}</p>
          </div>
          <div v-if="selectedChart.allergyInfo">
            <p class="text-sm text-surface-500">{{ t('chartRecord.detail.allergyInfo') }}</p>
            <p class="whitespace-pre-wrap break-words">{{ selectedChart.allergyInfo }}</p>
          </div>
          <div v-if="(selectedChart.photos ?? []).length > 0">
            <p class="text-sm text-surface-500">{{ t('chartRecord.photo.photos') }}</p>
            <div class="mt-2 grid grid-cols-3 gap-2">
              <template
                v-for="p in selectedChart.photos ?? []"
                :key="p.id"
              >
                <img
                  v-if="p.signedUrl"
                  :src="p.signedUrl"
                  :alt="photoAlt(p)"
                  class="h-24 w-full rounded-lg object-cover"
                >
                <div
                  v-else
                  class="flex h-24 w-full items-center justify-center rounded-lg bg-surface-100 p-2 text-center text-xs text-surface-500"
                >
                  {{ t('supportAccess.photoHidden') }}
                </div>
              </template>
            </div>
          </div>
        </div>
      </template>
    </Dialog>
  </div>
</template>
