<script setup lang="ts">
/**
 * 活動統計（F06.4 §15.6・CMP-261124-0159 PR-A2）。
 *
 * - scopeId は数値 ID（チームは詳細応答の numericId）。slug は渡さない。
 * - 初回は期間・集計単位を送らず BE の既定値を使い、応答の dateFrom / dateTo / granularity を入力欄の初期値にする。
 *   利用者が入力を変えた後は 3 つとも送る。日付はローカルの年月日から組み立てる（UTC へ変換する ISO 文字列化は 1 日ずれるので使わない）。
 * - 統計 API の 403（サポーター等）は membersOnly を表示する（トーストなし・例外で落ちない）。
 * - 管理者 UI（上位参加者の公開設定・CSV 出力）は canManage（BE の isAdminOrAbove と同じ判定＝canManageScope）が真のときだけ出し、
 *   設定の取得もそのときだけ行う。
 */
import type {
  ActivityStats,
  ActivityStatsGranularity,
  ActivityStatsQuery,
  ActivityStatsSettings,
} from '~/types/activity'
import { toLocalDateString } from '~/utils/localDate'
import { getApiErrorCode, getLoadErrorHttpStatus } from '~/utils/loadError'
import { downloadBlob } from '~/utils/downloadBlob'
import {
  ACTIVITY_STATS_MAX_RANGE_DAYS,
  activityStatsRangeDays,
  periodBarsMinWidthPx,
  periodLabelStep,
  ymdToLocalDate,
} from '~/utils/activityStats'

const props = withDefaults(
  defineProps<{
    scopeType: 'TEAM' | 'ORGANIZATION'
    /** 数値のスコープ ID（チームは numericId） */
    scopeId: number
    /** 管理者 UI を出すか（canManageScope） */
    canManage?: boolean
  }>(),
  { canManage: false },
)

const { getStats, getStatsSettings, updateStatsSettings, exportActivities } = useActivityApi()
const { showError, showSuccess } = useNotification()
const { t } = useI18n()

type FetchState = 'idle' | 'loading' | 'ok' | 'membersOnly' | 'error'
type RangeError = 'invalidRange' | 'rangeTooLong' | null

const stats = ref<ActivityStats | null>(null)
const fetchState = ref<FetchState>('idle')
const rangeError = ref<RangeError>(null)

/** 入力欄（応答の実際の期間・単位で初期化する） */
const dateFrom = ref<Date | null>(null)
const dateTo = ref<Date | null>(null)
const granularity = ref<ActivityStatsGranularity | null>(null)
/** 利用者が入力を変えたか。変えるまでは期間・単位を送らない */
const userChanged = ref(false)
/** 入力を変えるたびに増える版。送信後に入力が変わっていたら、応答で入力欄を上書きしない */
let inputRevision = 0
/** 直近に表示へ適用した条件（集計フォームとは別に保持する。設定保存後の再取得に使う） */
let appliedQuery: ActivityStatsQuery = {}

/** 5xx は useApi が共通のトーストを出すので、個別のトーストは出さない */
function isServerError(e: unknown): boolean {
  const status = getLoadErrorHttpStatus(e)
  return typeof status === 'number' && status >= 500
}

const granularityOptions = computed(() => [
  { value: 'WEEK', label: t('activity.stats.granularity.WEEK') },
  { value: 'MONTH', label: t('activity.stats.granularity.MONTH') },
  { value: 'QUARTER', label: t('activity.stats.granularity.QUARTER') },
  { value: 'YEAR', label: t('activity.stats.granularity.YEAR') },
])

/** DatePicker（単一日付モード）の値。範囲・複数選択の形は使わないので Date 以外は未入力として扱う */
type DatePickerValue = Date | Date[] | (Date | null)[] | null | undefined

function onDateFrom(v: DatePickerValue) {
  dateFrom.value = v instanceof Date ? v : null
  userChanged.value = true
  inputRevision++
}
function onDateTo(v: DatePickerValue) {
  dateTo.value = v instanceof Date ? v : null
  userChanged.value = true
  inputRevision++
}
function onGranularity(v: ActivityStatsGranularity | null) {
  granularity.value = v
  userChanged.value = true
  inputRevision++
}

/** 送る条件を組み立てる。入力が不正なら rangeError を立てて null */
function buildQuery(): ActivityStatsQuery | null {
  rangeError.value = null
  if (!userChanged.value) return {}
  const query: ActivityStatsQuery = {}
  if (dateFrom.value) query.dateFrom = toLocalDateString(dateFrom.value)
  if (dateTo.value) query.dateTo = toLocalDateString(dateTo.value)
  if (granularity.value) query.granularity = granularity.value
  if (query.dateFrom && query.dateTo) {
    const days = activityStatsRangeDays(query.dateFrom, query.dateTo)
    if (days < 1) {
      rangeError.value = 'invalidRange'
      return null
    }
    if (days > ACTIVITY_STATS_MAX_RANGE_DAYS) {
      rangeError.value = 'rangeTooLong'
      return null
    }
  }
  return query
}

let seq = 0

/** 集計フォームの入力で取得する（集計ボタン・初回） */
async function fetchStats() {
  const query = buildQuery()
  if (query === null) return
  await requestStats(query)
}

/** 指定の条件で取得する。応答の時点で入力が送信時のままなら、入力欄を応答の実際の期間・単位に合わせる */
async function requestStats(query: ActivityStatsQuery) {
  const mySeq = ++seq
  const sentRevision = inputRevision
  fetchState.value = 'loading'
  try {
    const res = await getStats(props.scopeType, props.scopeId, query)
    if (mySeq !== seq) return
    stats.value = res.data
    appliedQuery = { ...query }
    if (sentRevision === inputRevision) {
      dateFrom.value = ymdToLocalDate(res.data.dateFrom)
      dateTo.value = ymdToLocalDate(res.data.dateTo)
      granularity.value = res.data.granularity
    }
    fetchState.value = 'ok'
  }
  catch (e) {
    if (mySeq !== seq) return
    stats.value = null
    const status = getLoadErrorHttpStatus(e)
    const code = getApiErrorCode(e)
    if (status === 403) {
      // MEMBER 未満（サポーター・ゲスト等）。理由を案内し、トーストは出さない。
      fetchState.value = 'membersOnly'
      return
    }
    if (code === 'ACTIVITY_024') rangeError.value = 'invalidRange'
    else if (code === 'ACTIVITY_025') rangeError.value = 'rangeTooLong'
    fetchState.value = 'error'
    if (!isServerError(e)) showError(t('activity.stats.fetchError'))
  }
}

// --- 表示 ---

function formatAverage(v: number | null): string {
  return typeof v === 'number' ? v.toFixed(1) : '—'
}

const periodLabels = computed(() => stats.value?.byPeriod.map(p => p.periodLabel) ?? [])
const maxLabelChars = computed(() => periodLabels.value.reduce((m, l) => Math.max(m, l.length), 0))
const labelStep = computed(() => periodLabelStep(periodLabels.value.length))
// 表示するラベルの幅が間隔に収まる描画幅を確保する（狭い画面では横スクロール。棒は間引かない）
const chartMinWidth = computed(() => periodBarsMinWidthPx(periodLabels.value.length, maxLabelChars.value))

const chartData = computed(() => ({
  labels: periodLabels.value,
  datasets: [
    {
      label: t('activity.stats.totalActivities'),
      data: stats.value?.byPeriod.map(p => p.count) ?? [],
      backgroundColor: '#6366f1',
    },
  ],
}))

const chartOptions = computed(() => {
  const labels = periodLabels.value
  const step = labelStep.value
  return {
    responsive: true,
    maintainAspectRatio: false,
    plugins: { legend: { display: false } },
    scales: {
      x: {
        ticks: {
          // 棒は間引かず、ラベルだけを本数に応じて間引く（重なり防止）
          autoSkip: false,
          maxRotation: 0,
          callback: (_value: number | string, index: number) => (index % step === 0 ? (labels[index] ?? '') : ''),
        },
      },
      y: { beginAtZero: true, ticks: { precision: 0 } },
    },
  }
})

// --- 管理者 UI ---

const settings = ref<ActivityStatsSettings | null>(null)
/** スイッチの表示値。保存に失敗したら確定値（settings）へ戻す */
const topVisibleDisplay = ref(false)
watch(settings, (s) => { topVisibleDisplay.value = s?.topParticipantsVisibleToMembers ?? false })
const savingSettings = ref(false)
const exporting = ref(false)

async function loadSettings() {
  try {
    const res = await getStatsSettings(props.scopeType, props.scopeId)
    settings.value = res.data
  }
  catch (e) {
    settings.value = null
    if (!isServerError(e)) showError(t('activity.stats.settingsLoadError'))
  }
}

async function onToggleTopVisible(next: boolean) {
  if (!props.canManage || savingSettings.value) return
  savingSettings.value = true
  topVisibleDisplay.value = next
  try {
    const res = await updateStatsSettings(props.scopeType, props.scopeId, {
      topParticipantsVisibleToMembers: next,
      version: settings.value?.version ?? null,
    })
    settings.value = res.data
    showSuccess(t('activity.stats.settingsSaved'))
    // 表示中の集計と同じ条件で取り直す（集計フォームの未適用の入力は使わない）
    await requestStats(appliedQuery)
  }
  catch (e) {
    // スイッチを確定値へ戻す
    topVisibleDisplay.value = settings.value?.topParticipantsVisibleToMembers ?? false
    if (!isServerError(e)) showError(t('activity.stats.settingsSaveError'))
    // 版の不一致（409）は最新の設定を取り直して表示を合わせる
    if (getLoadErrorHttpStatus(e) === 409) await loadSettings()
  }
  finally {
    savingSettings.value = false
  }
}

async function onExportCsv() {
  // 集計結果が無い間は出力しない。クリック時点の表示中の期間を、リクエストとファイル名の両方に使う
  const current = stats.value
  if (!props.canManage || exporting.value || !current) return
  const { dateFrom: from, dateTo: to } = current
  const scopeId = props.scopeId
  exporting.value = true
  try {
    const blob = await exportActivities({
      scope_type: props.scopeType,
      scope_id: scopeId,
      date_from: from,
      date_to: to,
    })
    downloadBlob(blob, `activities_${scopeId}_${from}_${to}.csv`)
  }
  catch (e) {
    if (!isServerError(e)) showError(t('activity.stats.exportError'))
  }
  finally {
    exporting.value = false
  }
}

watch(
  () => [props.canManage, props.scopeId] as const,
  ([canManage]) => {
    settings.value = null
    if (canManage) void loadSettings()
  },
  { immediate: true },
)

watch(
  () => props.scopeId,
  () => {
    stats.value = null
    appliedQuery = {}
    userChanged.value = false
    dateFrom.value = null
    dateTo.value = null
    granularity.value = null
    void fetchStats()
  },
)

onMounted(() => {
  void fetchStats()
})
</script>

<template>
  <div class="flex flex-col gap-6">
    <div class="flex flex-wrap items-end gap-3 rounded-xl border border-surface-200 bg-surface-0 p-4">
      <div class="flex flex-col gap-1">
        <label class="text-sm font-medium">{{ $t('activity.stats.dateFrom') }}</label>
        <DatePicker
          :model-value="dateFrom"
          date-format="yy/mm/dd"
          show-icon
          class="w-44"
          data-testid="activity-stats-date-from"
          @update:model-value="onDateFrom"
        />
      </div>
      <div class="flex flex-col gap-1">
        <label class="text-sm font-medium">{{ $t('activity.stats.dateTo') }}</label>
        <DatePicker
          :model-value="dateTo"
          date-format="yy/mm/dd"
          show-icon
          class="w-44"
          data-testid="activity-stats-date-to"
          @update:model-value="onDateTo"
        />
      </div>
      <div class="flex flex-col gap-1">
        <label id="activity-stats-granularity-label" class="text-sm font-medium">{{ $t('activity.stats.granularityLabel') }}</label>
        <Select
          :model-value="granularity"
          :options="granularityOptions"
          option-label="label"
          option-value="value"
          class="w-40"
          aria-labelledby="activity-stats-granularity-label"
          data-testid="activity-stats-granularity"
          @update:model-value="onGranularity"
        />
      </div>
      <Button
        :label="$t('activity.stats.aggregate')"
        icon="pi pi-chart-bar"
        :loading="fetchState === 'loading'"
        data-testid="activity-stats-aggregate"
        @click="fetchStats"
      />
      <Button
        v-if="canManage"
        :label="$t('activity.stats.exportCsv')"
        icon="pi pi-download"
        severity="secondary"
        outlined
        :loading="exporting"
        :disabled="!stats || fetchState !== 'ok'"
        data-testid="activity-stats-export-csv"
        @click="onExportCsv"
      />
    </div>

    <p v-if="rangeError" class="text-sm text-red-600" role="alert">
      {{ rangeError === 'invalidRange' ? $t('activity.stats.invalidRange') : $t('activity.stats.rangeTooLong') }}
    </p>

    <div
      v-if="canManage"
      class="flex items-center gap-3 rounded-xl border border-surface-200 bg-surface-0 p-4"
    >
      <ToggleSwitch
        :model-value="topVisibleDisplay"
        :disabled="!settings || savingSettings"
        input-id="activity-stats-top-visible"
        data-testid="activity-stats-top-visible-switch"
        @update:model-value="onToggleTopVisible"
      />
      <label for="activity-stats-top-visible" class="text-sm">
        {{ $t('activity.stats.topParticipantsVisibleToMembers') }}
      </label>
    </div>

    <PageLoading v-if="fetchState === 'loading'" size="40px" />

    <div v-else-if="fetchState === 'membersOnly'" class="py-12 text-center text-surface-500">
      <i class="pi pi-lock mb-3 text-4xl text-surface-300" />
      <p>{{ $t('activity.stats.membersOnly') }}</p>
    </div>

    <div v-else-if="fetchState === 'error'" class="py-12 text-center text-surface-500">
      <p class="mb-3">{{ $t('activity.stats.fetchError') }}</p>
    </div>

    <template v-else-if="fetchState === 'ok' && stats">
      <div data-testid="activity-stats-total" class="grid grid-cols-2 gap-4 md:grid-cols-4">
        <div class="rounded-xl border border-surface-200 bg-surface-0 p-4 text-center">
          <div class="text-2xl font-bold text-indigo-500">{{ stats.totalActivities }}</div>
          <div class="mt-1 text-sm text-surface-500">{{ $t('activity.stats.totalActivities') }}</div>
        </div>
        <div class="rounded-xl border border-surface-200 bg-surface-0 p-4 text-center">
          <div class="text-2xl font-bold text-indigo-500">{{ stats.totalParticipations }}</div>
          <div class="mt-1 text-sm text-surface-500">{{ $t('activity.stats.totalParticipations') }}</div>
        </div>
        <div class="rounded-xl border border-surface-200 bg-surface-0 p-4 text-center">
          <div class="text-2xl font-bold text-indigo-500">{{ stats.uniqueParticipants }}</div>
          <div class="mt-1 text-sm text-surface-500">{{ $t('activity.stats.uniqueParticipants') }}</div>
        </div>
        <div class="rounded-xl border border-surface-200 bg-surface-0 p-4 text-center">
          <div class="text-2xl font-bold text-indigo-500">{{ formatAverage(stats.averageParticipants) }}</div>
          <div class="mt-1 text-sm text-surface-500">{{ $t('activity.stats.averageParticipants') }}</div>
        </div>
      </div>

      <div data-testid="activity-stats-by-period" class="rounded-xl border border-surface-200 bg-surface-0 p-4">
        <h2 class="mb-3 text-sm font-semibold">{{ $t('activity.stats.byPeriod') }}</h2>
        <div data-testid="activity-stats-by-period-scroll" class="overflow-x-auto">
          <div :style="{ minWidth: `${chartMinWidth}px` }">
            <BaseChart type="bar" :data="chartData" :options="chartOptions" height-class="h-64" />
          </div>
        </div>
      </div>

      <div class="rounded-xl border border-surface-200 bg-surface-0 p-4">
        <h2 class="mb-3 text-sm font-semibold">{{ $t('activity.stats.byTemplate') }}</h2>
        <ul class="divide-y divide-surface-100 text-sm">
          <li v-for="(row, index) in stats.byTemplate" :key="index" class="flex justify-between py-2">
            <span>{{ row.templateName ?? $t('activity.stats.noTemplate') }}</span>
            <span class="font-semibold">{{ row.count }}</span>
          </li>
        </ul>
      </div>

      <div
        v-if="stats.topParticipantsVisible && stats.topParticipants"
        data-testid="activity-stats-top-participants"
        class="rounded-xl border border-surface-200 bg-surface-0 p-4"
      >
        <h2 class="mb-3 text-sm font-semibold">{{ $t('activity.stats.topParticipants') }}</h2>
        <ol class="divide-y divide-surface-100 text-sm">
          <li v-for="(row, index) in stats.topParticipants" :key="index" class="flex justify-between py-2">
            <span>{{ index + 1 }}. {{ row.displayName ?? $t('activity.stats.withdrawnUser') }}</span>
            <span class="font-semibold">{{ $t('activity.stats.participationCount', { count: row.participationCount }) }}</span>
          </li>
        </ol>
      </div>
    </template>
  </div>
</template>
