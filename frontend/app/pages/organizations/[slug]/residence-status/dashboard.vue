<script setup lang="ts">
import dayjs from 'dayjs'
import { createLatestGuard } from '~/utils/latestRequest'
import type {
  AnnualReviewResponse,
  ContactResult,
  MonitoringVisitResponse,
  ResidenceStatusDashboard,
} from '~/types/residenceStatus'
import { isScopeNotFound } from '~/utils/loadError'

definePageMeta({ middleware: 'auth' })

const { t, te } = useI18n()
const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))

const { getDashboard } = useActivitySnapshotApi()
const { listReviews, createReview, closeReview } = useAnnualReviewApi()
const { listVisitsByCommittee } = useMonitoringVisitApi()
const { triggerSafetyCheck } = useOrgWideSafetyCheckApi()
const { formatDate, userTimezone, buildDayEndStr } = useDatetime()
const { handleApiError } = useErrorHandler()
const { markIfDenied } = useScopeNotFound()

// 初回読込（主取得は集計と年次更新一覧の2つ）が終わるまで true。
// 片方の失敗は、もう片方が 403/404 かで扱いが変わるため、それまでエラー表示を出さない
const initialLoading = ref(true)

// ダッシュボード
const dashboard = ref<ResidenceStatusDashboard | null>(null)
const loadingDashboard = ref(false)
const dashboardError = ref<unknown>(null)

// 年次更新
const reviews = ref<AnnualReviewResponse[]>([])
const loadingReviews = ref(false)
const reviewsError = ref<unknown>(null)
const showCreateDialog = ref(false)
const currentYear = () => String(dayjs().tz(userTimezone.value).year())
const reviewYearInput = ref<string>(currentYear())
const deadlineDateInput = ref<string>('')
// 締切は過去にできないため、日付入力の下限はユーザーTZの今日。
// 開いたまま日付をまたぐことがあるので、入力のたびと送信の直前に取り直す
const todayInUserTz = () => dayjs().tz(userTimezone.value).format('YYYY-MM-DD')
const today = ref(todayInUserTz())
function refreshToday() {
  today.value = todayInUserTz()
}
watch([showCreateDialog, deadlineDateInput, userTimezone], refreshToday)

// DB の CHECK 制約と同じ年度の範囲
const MIN_REVIEW_YEAR = 2000
const MAX_REVIEW_YEAR = 2200
function isValidReviewYear(value: string): boolean {
  return /^\d{4}$/.test(value) && Number(value) >= MIN_REVIEW_YEAR && Number(value) <= MAX_REVIEW_YEAR
}
// 実在する暦日（年は4桁）で、今日以降
function isValidDeadline(value: string): boolean {
  return /^\d{4}-\d{2}-\d{2}$/.test(value)
    && dayjs(value).format('YYYY-MM-DD') === value
    && value >= today.value
}
// 理由は入力があるときだけ出す。空欄は作成ボタンが無効になるだけ
const reviewYearInvalid = computed(
  () => reviewYearInput.value !== '' && !isValidReviewYear(reviewYearInput.value),
)
const deadlineInvalid = computed(
  () => deadlineDateInput.value !== '' && !isValidDeadline(deadlineDateInput.value),
)
const canCreateReview = computed(
  () => isValidReviewYear(reviewYearInput.value) && isValidDeadline(deadlineDateInput.value),
)
const submittingCreate = ref(false)
const closingReviewId = ref<string | null>(null)

// 訪問記録
const committeeIdInput = ref<string>('')
const visits = ref<MonitoringVisitResponse[]>([])
const loadingVisits = ref(false)
const visitsError = shallowRef<unknown>(null)
const visitsLoadFailed = ref(false)
const visitsGuard = createLatestGuard()

// 入力・組織が変わった時点で旧条件の結果を失効させる。検索前にも旧記録を残さない。
watch([orgSlug, committeeIdInput], () => {
  visitsGuard.next()
  visits.value = []
  visitsError.value = null
  visitsLoadFailed.value = false
  loadingVisits.value = false
}, { flush: 'sync' })
onBeforeUnmount(() => { visitsGuard.next() })

// 横展開安否確認
const showSafetyCheckDialog = ref(false)
const triggerReason = ref('')
const submittingSafetyCheck = ref(false)


// ContactResult の Tag severity
function contactResultSeverity(result: ContactResult): string {
  const map: Record<ContactResult, string> = {
    MET: 'success',
    NO_RESPONSE: 'warning',
    MAILBOX_ABNORMAL: 'danger',
    METER_ABNORMAL: 'danger',
    NEIGHBOR_INFO: 'info',
    REFUSED: 'secondary',
    OTHER: 'secondary',
  }
  return map[result] ?? 'secondary'
}

// ContactResult の表示ラベル
function contactResultLabel(result: ContactResult): string {
  const key = `residence_status.contact_results.${result}`
  return te(key) ? t(key) : result
}

// ダッシュボード取得。失敗は「データがありません」と区別して画面に出す
async function fetchDashboard() {
  loadingDashboard.value = true
  dashboardError.value = null
  try {
    const res = await getDashboard(orgSlug.value)
    dashboard.value = res.data
  }
  catch (e) {
    dashboardError.value = e
  }
  finally {
    loadingDashboard.value = false
  }
}

// 年次更新一覧取得。失敗は空一覧と区別して画面に出す
async function fetchReviews() {
  loadingReviews.value = true
  reviewsError.value = null
  try {
    const res = await listReviews(orgSlug.value)
    reviews.value = res.data
  }
  catch (e) {
    reviewsError.value = e
  }
  finally {
    loadingReviews.value = false
  }
}

// 年次更新作成。失敗したときはダイアログと入力を残す
async function handleCreateReview() {
  // ボタンの loading は同じ tick の連打を止めないため、ここで二重送信を防ぐ
  if (submittingCreate.value) return
  refreshToday()
  if (!canCreateReview.value) return
  submittingCreate.value = true
  try {
    await createReview(orgSlug.value, {
      reviewYear: Number(reviewYearInput.value),
      deadlineAt: buildDayEndStr(deadlineDateInput.value),
    })
    showCreateDialog.value = false
    reviewYearInput.value = currentYear()
    deadlineDateInput.value = ''
    // どちらも失敗を自分で扱うため、作成の失敗としては通知されない
    await Promise.all([fetchReviews(), fetchDashboard()])
  }
  catch (e) {
    handleApiError(e, 'residence-status:create-annual-review', t('residence_status.annual_review.create_failed'))
  }
  finally {
    submittingCreate.value = false
  }
}

// 年次更新クローズ
async function handleCloseReview(reviewId: string) {
  if (closingReviewId.value !== null) return
  closingReviewId.value = reviewId
  try {
    await closeReview(orgSlug.value, reviewId)
    await Promise.all([fetchReviews(), fetchDashboard()])
  }
  catch (e) {
    handleApiError(e, 'residence-status:close-annual-review', t('residence_status.annual_review.close_failed'))
  }
  finally {
    closingReviewId.value = null
  }
}

// 訪問記録検索
async function fetchVisits() {
  const isLatest = visitsGuard.next()
  if (!committeeIdInput.value) return
  loadingVisits.value = true
  visitsError.value = null
  visitsLoadFailed.value = false
  try {
    const res = await listVisitsByCommittee(orgSlug.value, Number(committeeIdInput.value))
    if (!isLatest()) return
    visits.value = res.data
  }
  catch (e) {
    if (!isLatest()) return
    visits.value = []
    visitsError.value = e
    visitsLoadFailed.value = true
  }
  finally {
    if (isLatest()) loadingVisits.value = false
  }
}

// 横展開安否確認発動
async function handleTriggerSafetyCheck() {
  submittingSafetyCheck.value = true
  try {
    await triggerSafetyCheck(orgSlug.value, triggerReason.value)
    showSafetyCheckDialog.value = false
    triggerReason.value = ''
  }
  catch (e) {
    console.error('横展開安否確認発動エラー:', e)
  }
  finally {
    submittingSafetyCheck.value = false
  }
}

// 考慮メモの先頭20文字
function truncateMemo(memo: string | null): string {
  if (!memo) return '-'
  return memo.length > 20 ? memo.slice(0, 20) + '...' : memo
}

onMounted(async () => {
  await Promise.all([fetchDashboard(), fetchReviews()])
  // 両方とも 403/404 なら「見つかりません」に寄せる（本文はシェルが置き換える）。
  // 片方だけなら部分表示。作成・締め切りの 403 は操作の失敗として通知する
  if (isScopeNotFound(dashboardError.value) && markIfDenied(reviewsError.value)) return
  initialLoading.value = false
})
</script>

<template>
  <div class="flex flex-col gap-6 p-6">
    <div class="flex items-center justify-between">
      <h1 class="text-2xl font-bold">{{ $t('residence_status.dashboard.title') }}</h1>
    </div>

    <TabView>
      <!-- ダッシュボードタブ -->
      <TabPanel value="dashboard" :header="$t('residence_status.dashboard.tab_dashboard')">
        <div
          v-if="loadingDashboard || (initialLoading && dashboardError)"
          class="flex items-center justify-center py-12"
        >
          <LoadingBounce />
        </div>
        <DashboardErrorState
          v-else-if="dashboardError"
          :error="dashboardError"
          testid="residence-dashboard-load-error"
          @retry="fetchDashboard"
        />
        <div v-else-if="dashboard" class="flex flex-col gap-6">
          <div class="grid grid-cols-2 md:grid-cols-4 gap-4">
            <div class="card p-4 text-center border rounded bg-white dark:bg-surface-800">
              <div class="text-3xl font-bold text-red-500">
                {{ dashboard.highRiskCount }}
              </div>
              <div class="text-sm text-gray-500 mt-1">
                {{ $t('residence_status.risk.high') }}
              </div>
            </div>
            <div class="card p-4 text-center border rounded bg-white dark:bg-surface-800">
              <div class="text-3xl font-bold text-orange-400">
                {{ dashboard.midRiskCount }}
              </div>
              <div class="text-sm text-gray-500 mt-1">
                {{ $t('residence_status.risk.mid') }}
              </div>
            </div>
            <div class="card p-4 text-center border rounded bg-white dark:bg-surface-800">
              <div class="text-3xl font-bold text-green-500">
                {{ dashboard.lowRiskCount }}
              </div>
              <div class="text-sm text-gray-500 mt-1">
                {{ $t('residence_status.risk.low') }}
              </div>
            </div>
            <div class="card p-4 text-center border rounded bg-white dark:bg-surface-800">
              <div class="text-3xl font-bold text-gray-400">
                {{ dashboard.unresponsiveCount }}
              </div>
              <div class="text-sm text-gray-500 mt-1">
                {{ $t('residence_status.dashboard.unresponsive') }}
              </div>
            </div>
          </div>

          <div class="flex gap-4 flex-wrap">
            <div class="border rounded p-4 bg-white dark:bg-surface-800">
              <div class="text-sm text-gray-500">
                {{ $t('residence_status.common.total_residents') }}
              </div>
              <div class="text-2xl font-semibold mt-1">
                {{ dashboard.totalResidents }}
              </div>
            </div>
            <div class="border rounded p-4 bg-white dark:bg-surface-800">
              <div class="text-sm text-gray-500">
                {{ $t('residence_status.dashboard.open_annual_reviews') }}
              </div>
              <div class="text-2xl font-semibold mt-1">
                {{ dashboard.openAnnualReviewCount }}
              </div>
            </div>
            <div class="border rounded p-4 bg-white dark:bg-surface-800">
              <div class="text-sm text-gray-500">
                {{ $t('residence_status.dashboard.generated_at') }}
              </div>
              <div class="text-base mt-1">
                {{ formatDate(dashboard.generatedAt) }}
              </div>
            </div>
          </div>
        </div>
        <div v-else class="text-center py-12 text-gray-400">
          {{ $t('residence_status.common.no_data') }}
        </div>
      </TabPanel>

      <!-- 年次更新タブ -->
      <TabPanel value="annual-review" :header="$t('residence_status.dashboard.tab_annual_review')">
        <div class="flex flex-col gap-4">
          <div class="flex justify-end">
            <Button
              :label="$t('residence_status.annual_review.create')"
              icon="pi pi-plus"
              @click="showCreateDialog = true"
            />
          </div>

          <div
            v-if="loadingReviews || (initialLoading && reviewsError)"
            class="flex items-center justify-center py-12"
          >
            <LoadingBounce />
          </div>
          <DashboardErrorState
            v-else-if="reviewsError"
            :error="reviewsError"
            testid="annual-review-load-error"
            @retry="fetchReviews"
          />
          <DataTable
            v-else
            :value="reviews"
            class="w-full whitespace-nowrap"
          >
            <template #empty>
              <div class="text-center py-8 text-gray-400">
                {{ $t('residence_status.common.no_data') }}
              </div>
            </template>
            <Column
              field="reviewYear"
              :header="$t('residence_status.annual_review.target_year')"
              style="width: 8rem"
            />
            <Column
              field="deadlineAt"
              :header="$t('residence_status.annual_review.deadline')"
              style="width: 10rem"
            >
              <template #body="{ data }">
                {{ formatDate(data.deadlineAt) }}
              </template>
            </Column>
            <Column
              field="responseCount"
              :header="$t('residence_status.annual_review.response_count')"
              style="width: 7rem"
            />
            <Column
              field="closedAt"
              :header="$t('residence_status.annual_review.status')"
              style="width: 8rem"
            >
              <template #body="{ data }">
                <Tag
                  :value="data.closedAt ? $t('residence_status.annual_review.status_closed') : $t('residence_status.annual_review.status_open')"
                  :severity="data.closedAt ? 'secondary' : 'success'"
                />
              </template>
            </Column>
            <Column
              field="closedAt"
              :header="$t('residence_status.annual_review.closed_at')"
              style="width: 10rem"
            >
              <template #body="{ data }">
                {{ formatDate(data.closedAt) }}
              </template>
            </Column>
            <Column
              :header="$t('label.actions')"
              style="width: 8rem"
            >
              <template #body="{ data }">
                <Button
                  :label="$t('residence_status.annual_review.close')"
                  size="small"
                  severity="secondary"
                  class="[&_.p-button-label]:!whitespace-nowrap"
                  :disabled="Boolean(data.closedAt) || closingReviewId !== null"
                  :loading="closingReviewId === data.id"
                  @click="handleCloseReview(data.id)"
                />
              </template>
            </Column>
          </DataTable>
        </div>

        <!-- 新規作成ダイアログ -->
        <Dialog
          v-model:visible="showCreateDialog"
          :header="$t('residence_status.annual_review.dialog_title')"
          modal
          style="width: 30rem"
        >
          <div class="flex flex-col gap-4 py-2">
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">{{ $t('residence_status.annual_review.target_year') }}</label>
              <InputText
                v-model="reviewYearInput"
                type="number"
                :min="MIN_REVIEW_YEAR"
                :max="MAX_REVIEW_YEAR"
                :placeholder="$t('residence_status.annual_review.target_year_placeholder')"
                :invalid="reviewYearInvalid"
                :aria-invalid="reviewYearInvalid || undefined"
                :aria-describedby="reviewYearInvalid ? 'annual-review-year-error' : undefined"
              />
              <small v-if="reviewYearInvalid" id="annual-review-year-error" class="text-sm text-red-600" role="alert">
                {{ $t('residence_status.annual_review.target_year_invalid') }}
              </small>
            </div>
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">{{ $t('residence_status.annual_review.deadline') }}</label>
              <InputText
                v-model="deadlineDateInput"
                type="date"
                :min="today"
                :invalid="deadlineInvalid"
                :aria-invalid="deadlineInvalid || undefined"
                :aria-describedby="deadlineInvalid ? 'annual-review-deadline-error' : undefined"
              />
              <small v-if="deadlineInvalid" id="annual-review-deadline-error" class="text-sm text-red-600" role="alert">
                {{ $t('residence_status.annual_review.deadline_invalid') }}
              </small>
            </div>
          </div>
          <template #footer>
            <Button
              :label="$t('button.cancel')"
              severity="secondary"
              outlined
              @click="showCreateDialog = false"
            />
            <Button
              :label="$t('button.create')"
              :loading="submittingCreate"
              :disabled="!canCreateReview"
              @click="handleCreateReview"
            />
          </template>
        </Dialog>
      </TabPanel>

      <!-- 訪問記録タブ -->
      <TabPanel value="visits" :header="$t('residence_status.dashboard.tab_visits')">
        <div class="flex flex-col gap-4">
          <div class="flex items-center justify-between gap-4 flex-wrap">
            <div class="flex flex-wrap items-center gap-2">
              <label class="text-sm font-medium whitespace-nowrap">{{ $t('residence_status.common.committee_id') }}</label>
              <InputText
                v-model="committeeIdInput"
                type="number"
                :placeholder="$t('residence_status.common.committee_id_placeholder')"
                style="width: 12rem"
              />
              <Button
                :label="$t('button.search')"
                class="shrink-0 whitespace-nowrap"
                icon="pi pi-search"
                :loading="loadingVisits"
                @click="fetchVisits"
              />
            </div>
            <Button
              :label="$t('residence_status.safety_check.trigger')"
              severity="danger"
              icon="pi pi-exclamation-triangle"
              @click="showSafetyCheckDialog = true"
            />
          </div>

          <div v-if="loadingVisits" class="flex items-center justify-center py-12">
            <LoadingBounce />
          </div>
          <DashboardErrorState
            v-else-if="visitsLoadFailed"
            :error="visitsError"
            :show-retry="true"
            @retry="fetchVisits"
          />
          <DataTable
            v-else
            :value="visits"
            class="w-full"
          >
            <template #empty>
              <div class="text-center py-8 text-gray-400">
                {{ $t('residence_status.visits.empty') }}
              </div>
            </template>
            <Column
              field="visitedAt"
              :header="$t('residence_status.common.visited_at')"
              style="width: 10rem"
            >
              <template #body="{ data }">
                {{ formatDate(data.visitedAt) }}
              </template>
            </Column>
            <Column
              field="contactResult"
              :header="$t('residence_status.visits.result')"
              style="width: 10rem"
            >
              <template #body="{ data }">
                <Tag
                  :value="contactResultLabel(data.contactResult)"
                  :severity="contactResultSeverity(data.contactResult)"
                />
              </template>
            </Column>
            <Column
              field="considerationMemo"
              :header="$t('residence_status.visits.memo')"
            >
              <template #body="{ data }">
                {{ truncateMemo(data.considerationMemo) }}
              </template>
            </Column>
            <Column
              field="nextVisitRecommendedAt"
              :header="$t('residence_status.common.next_visit')"
              style="width: 10rem"
            >
              <template #body="{ data }">
                {{ formatDate(data.nextVisitRecommendedAt) }}
              </template>
            </Column>
          </DataTable>
        </div>

        <!-- 横展開安否確認ダイアログ -->
        <Dialog
          v-model:visible="showSafetyCheckDialog"
          :header="$t('residence_status.safety_check.trigger')"
          modal
          style="width: 30rem"
        >
          <div class="flex flex-col gap-4 py-2">
            <p class="text-sm text-gray-600">
              {{ $t('residence_status.safety_check.description') }}
            </p>
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">{{ $t('residence_status.safety_check.reason') }}</label>
              <Textarea
                v-model="triggerReason"
                rows="4"
                :placeholder="$t('residence_status.safety_check.reason_placeholder')"
              />
            </div>
          </div>
          <template #footer>
            <Button
              :label="$t('button.cancel')"
              severity="secondary"
              outlined
              @click="showSafetyCheckDialog = false"
            />
            <Button
              :label="$t('residence_status.safety_check.submit')"
              severity="danger"
              :loading="submittingSafetyCheck"
              :disabled="!triggerReason.trim()"
              @click="handleTriggerSafetyCheck"
            />
          </template>
        </Dialog>
      </TabPanel>
    </TabView>
  </div>
</template>
