<script setup lang="ts">
import type {
  SurveyResponse,
  SurveyResultSummary,
  SurveyResultsWithheldReason,
} from '~/types/survey'
import { resultsWithheldReasonFromError } from '~/utils/surveyResultPrivacy'

const { t } = useI18n()
const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
}>()

const { getSurveys, getResults } = useSurveyApi()
const { captureQuiet } = useErrorReport()

const scopeTypeUpper = computed(() =>
  props.scopeType === 'team' ? 'TEAM' : 'ORGANIZATION',
)

const surveys = ref<SurveyResponse[]>([])
const loading = ref(false)
/** 一覧取得の失敗。受付中・締切の片方でも失敗したら保持し、0件と区別して表示する。 */
const loadError = ref<unknown>(null)
const expandedId = ref<number | null>(null)
/** 取得できた結果だけを持つ。伏せられた・失敗した結果は残さず、開き直したときに取り直す。 */
const resultsMap = ref<Record<number, SurveyResultSummary[]>>({})
const resultsLoading = ref<Record<number, boolean>>({})
/** 匿名を守るため BE が結果を伏せた理由（CMP-261231-0026）。締切後は変わりうるので、取得のたびに入れ直す。 */
const withheldReasons = ref<Record<number, SurveyResultsWithheldReason | null>>({})

async function load() {
  loading.value = true
  loadError.value = null
  surveys.value = []
  try {
    const results = await Promise.allSettled([
      getSurveys(scopeTypeUpper.value, props.scopeId, { status: 'PUBLISHED', size: 20 }),
      getSurveys(scopeTypeUpper.value, props.scopeId, { status: 'CLOSED', size: 20 }),
    ])
    for (const result of results) {
      if (result.status === 'rejected') {
        loadError.value = result.reason
        captureQuiet(result.reason, { context: 'WidgetSurveyResults: アンケート取得' })
      }
    }
    // 受付中を先頭、次に締切（それぞれ作成日降順）。取れた分は表示する
    surveys.value = results.flatMap((result) =>
      result.status === 'fulfilled'
        ? [...result.value.data].sort(
            (a, b) => new Date(b.audit?.createdAt ?? 0).getTime() - new Date(a.audit?.createdAt ?? 0).getTime(),
          )
        : [],
    )
  } finally {
    loading.value = false
  }
  // 開いたままの結果が未取得（伏せられた・失敗した）なら、一覧の更新に合わせて取り直す
  if (expandedId.value !== null) await loadResults(expandedId.value)
}

async function toggleExpand(survey: SurveyResponse) {
  if (expandedId.value === survey.id) {
    expandedId.value = null
    return
  }
  expandedId.value = survey.id
  await loadResults(survey.id)
}

async function loadResults(surveyId: number) {
  if (resultsMap.value[surveyId] || resultsLoading.value[surveyId]) return
  resultsLoading.value = { ...resultsLoading.value, [surveyId]: true }
  let withheldReason: SurveyResultsWithheldReason | null = null
  try {
    const res = await getResults(surveyId)
    resultsMap.value = { ...resultsMap.value, [surveyId]: res.data.questionResults }
  } catch (err) {
    withheldReason = resultsWithheldReasonFromError(err)
    // 伏せたことは想定どおりの応答なので、エラー報告には送らない
    if (!withheldReason) {
      captureQuiet(err, { context: `WidgetSurveyResults: 結果取得 surveyId=${surveyId}` })
    }
  } finally {
    withheldReasons.value = { ...withheldReasons.value, [surveyId]: withheldReason }
    resultsLoading.value = { ...resultsLoading.value, [surveyId]: false }
  }
}

function responseRate(survey: SurveyResponse): number {
  if (!survey.stats?.targetCount) return 0
  return Math.min(100, Math.round(((survey.stats?.responseCount ?? 0) / survey.stats.targetCount) * 100))
}

function rateColor(rate: number): string {
  if (rate >= 80) return '#22c55e'
  if (rate >= 50) return '#f59e0b'
  return '#6366f1'
}

onMounted(load)
</script>

<template>
  <div @click.stop>
    <!-- ヘッダー -->
    <div class="mb-3 flex items-center justify-between">
      <!-- 取得に失敗したときは件数が正しくないため出さない -->
      <span class="text-xs text-surface-400">{{ loadError ? '' : t('dashboard.widgets.surveyResults.count', { count: surveys.length }, surveys.length) }}</span>
      <Button icon="pi pi-refresh" text rounded size="small" :loading="loading" data-testid="widget-survey-reload" @click="load" />
    </div>

    <!-- ローディング -->
    <div v-if="loading" class="space-y-2">
      <Skeleton v-for="i in 3" :key="i" height="3.5rem" />
    </div>

    <div v-else-if="surveys.length > 0 || loadError" class="space-y-2">
      <!-- 取得失敗（一部だけ取れた場合も、欠けていることを示す） -->
      <DashboardErrorState
        v-if="loadError"
        :error="loadError"
        :message="surveys.length > 0 ? t('dashboard.commandCenter.partialLoadError') : undefined"
        testid="widget-survey-load-error"
        @retry="load"
      />

      <!-- 一覧 -->
      <div
        v-for="survey in surveys"
        :key="survey.id"
        class="overflow-hidden rounded-lg border border-surface-300 dark:border-surface-600"
      >
        <!-- サマリー行 -->
        <button
          class="flex w-full items-center gap-3 bg-surface-0 px-3 py-2.5 text-left transition-colors hover:bg-surface-50 dark:bg-surface-800 dark:hover:bg-surface-700/60"
          :data-testid="`widget-survey-toggle-${survey.id}`"
          @click.stop="toggleExpand(survey)"
        >
          <!-- ステータスバッジ -->
          <span
            class="shrink-0 rounded px-1.5 py-0.5 text-xs font-medium"
            :class="survey.status === 'PUBLISHED' ? 'bg-green-100 text-green-700' : 'bg-surface-100 text-surface-500'"
          >
            {{ survey.status === 'PUBLISHED' ? t('dashboard.widgets.surveyResults.open') : t('dashboard.widgets.surveyResults.closed') }}
          </span>

          <!-- タイトル -->
          <span class="min-w-0 flex-1 truncate text-sm font-medium text-surface-700 dark:text-surface-200">
            {{ survey.content?.title }}
          </span>

          <!-- 回答率 -->
          <div class="shrink-0 text-right">
            <div class="mb-0.5 flex items-center justify-end gap-1.5">
              <span class="text-xs font-semibold" :style="{ color: rateColor(responseRate(survey)) }">
                {{ survey.stats?.responseCount }}{{ survey.stats?.targetCount ? `/${survey.stats.targetCount}` : '' }}
              </span>
              <span class="text-xs text-surface-400">{{ t('dashboard.widgets.surveyResults.responseUnit') }}</span>
            </div>
            <!-- 進捗バー -->
            <div v-if="survey.stats?.targetCount" class="h-1.5 w-20 overflow-hidden rounded-full bg-surface-200 dark:bg-surface-600">
              <div
                class="h-full rounded-full transition-all"
                :style="{ width: `${responseRate(survey)}%`, backgroundColor: rateColor(responseRate(survey)) }"
              />
            </div>
          </div>

          <!-- 展開アイコン -->
          <i
            class="pi shrink-0 text-xs text-surface-400 transition-transform"
            :class="expandedId === survey.id ? 'pi-chevron-up' : 'pi-chevron-down'"
          />
        </button>

        <!-- 展開: 質問ごとの結果グラフ -->
        <div
          v-if="expandedId === survey.id"
          class="border-t border-surface-200 bg-surface-50 px-3 py-3 dark:border-surface-600 dark:bg-surface-700/20"
          @click.stop
        >
          <!-- ローディング -->
          <div v-if="resultsLoading[survey.id]" class="space-y-2 py-2">
            <Skeleton v-for="i in 2" :key="i" height="6rem" />
          </div>

          <!-- 匿名を守るため伏せている（403 SURVEY_025 / 026） -->
          <div
            v-else-if="withheldReasons[survey.id]"
            class="py-4 text-center text-sm text-surface-500 dark:text-surface-300"
            data-testid="widget-survey-results-withheld"
          >
            <i class="pi pi-shield mb-2 block text-2xl" />
            {{ t(`surveys.results.withheldForPrivacy.${withheldReasons[survey.id]}`) }}
          </div>

          <!-- 結果なし -->
          <div
            v-else-if="!resultsMap[survey.id] || resultsMap[survey.id]!.length === 0"
            class="py-4 text-center text-sm text-surface-400"
            data-testid="widget-survey-results-unavailable"
          >
            <i class="pi pi-chart-bar mb-2 block text-2xl" />
            {{ (survey.stats?.responseCount ?? 0) === 0 ? t('dashboard.widgets.surveyResults.noResponses') : t('dashboard.widgets.surveyResults.resultsUnavailable') }}
          </div>

          <!-- 質問ごとのグラフ -->
          <div v-else>
            <div
              v-for="result in resultsMap[survey.id]"
              :key="result.questionId"
              :data-testid="`widget-result-question-${result.questionId}`"
            >
              <SurveyQuestionChart :result="result" />
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- 空状態 -->
    <div v-else class="py-8 text-center">
      <i class="pi pi-chart-bar mb-2 text-3xl text-surface-300" />
      <p class="text-sm text-surface-400">{{ t('dashboard.widgets.surveyResults.empty') }}</p>
    </div>
  </div>
</template>
