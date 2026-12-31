<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
/**
 * F06.4.1 個人ダッシュボードの「頑張り記録」ウィジェット（personal-effort）。
 * 既存の個人 API（GET /api/v1/effort-records/me）だけを使う。新しい BE API は持たない。
 * 今日の件数と最近の記録を出し、「記録する」「振り返る」で /my/effort-records へ導く。
 */
import dayjs from 'dayjs'
import type { EffortRecordResponse } from '~/composables/useEffortRecordApi'
import { effortPresetNameKey } from '~/utils/effortFields'
import { createLatestGuard } from '~/utils/latestRequest'

const { t, te, locale } = useI18n()
const api = useEffortRecordApi()
const { captureQuiet } = useErrorReport()
const { userTimezone } = useDatetime()

const RECENT_LIMIT = 5
/** 今日の件数を数える上限（API の取得上限の範囲内） */
const TODAY_LIMIT = 50

const todayCount = ref(0)
/** 今日の記録が取得上限を超えて残っている（hasNext）。件数は「50件以上」と表示する。 */
const todayHasMore = ref(false)
const recent = ref<EffortRecordResponse[]>([])
const loading = ref(true)
const failed = ref(false)

/** 標準プリセットは presetCode から表示言語の名前を引く（templateName は日本語で保存される）。利用者のテンプレートは元の名前。 */
function templateNameOf(r: EffortRecordResponse): string {
  const key = effortPresetNameKey(r.definition?.presetCode)
  if (key && te(key)) return t(key)
  return r.definition?.templateName ?? ''
}

/** 再読み込みが重なっても最新の要求の応答だけを反映する。 */
const loadGuard = createLatestGuard()

async function load() {
  const isLatest = loadGuard.next()
  loading.value = true
  failed.value = false
  try {
    const today = dayjs().tz(userTimezone.value).format('YYYY-MM-DD')
    const [todayRes, recentRes] = await Promise.all([
      api.list({ dateFrom: today, dateTo: today, limit: TODAY_LIMIT }),
      api.list({ limit: RECENT_LIMIT }),
    ])
    if (!isLatest()) return
    todayCount.value = todayRes.data?.length ?? 0
    todayHasMore.value = todayRes.meta?.hasNext === true
    recent.value = recentRes.data ?? []
  } catch (error) {
    if (!isLatest()) return
    captureQuiet(error, { context: 'WidgetPersonalEffort: 頑張り記録取得' })
    todayCount.value = 0
    todayHasMore.value = false
    recent.value = []
    failed.value = true
  } finally {
    if (isLatest()) loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <DashboardWidgetCard
    :title="t('dashboard.widgets.personalEffort.title')"
    icon="pi pi-chart-line"
    to="/my/effort-records"
    :loading="loading"
    refreshable
    @refresh="load"
  >
    <div v-if="failed" data-testid="effort-widget-error">
      <DashboardEmptyState icon="pi pi-exclamation-triangle" :message="t('dashboard.widgets.personalEffort.error')" />
    </div>
    <template v-else>
      <p class="mb-2 text-sm text-surface-600 dark:text-surface-300" data-testid="effort-widget-today">
        {{ todayHasMore
          ? t('dashboard.widgets.personalEffort.todayCountAtLeast', { count: TODAY_LIMIT })
          : t('dashboard.widgets.personalEffort.todayCount', { count: todayCount }) }}
      </p>
      <div v-if="recent.length > 0" data-testid="effort-widget-recent">
        <p class="mb-1 text-xs font-semibold text-surface-500">{{ t('dashboard.widgets.personalEffort.recent') }}</p>
        <ul class="divide-y divide-surface-300 dark:divide-surface-600">
          <li v-for="record in recent" :key="record.id" class="flex items-center justify-between gap-2 py-1.5 text-sm">
            <span class="truncate">{{ templateNameOf(record) }}</span>
            <span class="shrink-0 text-xs text-surface-400">{{ formatNumericLocalDate(record.recordedOn, locale) }}</span>
          </li>
        </ul>
      </div>
      <DashboardEmptyState v-else icon="pi pi-chart-line" :message="t('dashboard.widgets.personalEffort.empty')" />
    </template>
    <div class="flex justify-end gap-3 pt-2 text-sm">
      <NuxtLink to="/my/effort-records" class="text-primary hover:underline" data-testid="effort-widget-record">
        {{ t('dashboard.widgets.personalEffort.record') }}
      </NuxtLink>
      <NuxtLink to="/my/effort-records?tab=review" class="text-primary hover:underline" data-testid="effort-widget-review">
        {{ t('dashboard.widgets.personalEffort.review') }}
      </NuxtLink>
    </div>
  </DashboardWidgetCard>
</template>
