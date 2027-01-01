<script setup lang="ts">
import dayjs from 'dayjs'
import { createLatestGuard } from '~/utils/latestRequest'
import type {
  AnnualReviewCreateRequest,
  AnnualReviewResponse,
  ContactResult,
  MonitoringVisitResponse,
  ResidenceStatusDashboard,
} from '~/types/residenceStatus'

definePageMeta({ middleware: 'auth' })

const { t, te } = useI18n()
const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))

const { getDashboard } = useActivitySnapshotApi()
const { listReviews, createReview, closeReview } = useAnnualReviewApi()
const { listVisitsByCommittee } = useMonitoringVisitApi()
const { triggerSafetyCheck } = useOrgWideSafetyCheckApi()
const { formatDate, userTimezone } = useDatetime()

// ダッシュボード
const dashboard = ref<ResidenceStatusDashboard | null>(null)
const loadingDashboard = ref(false)

// 年次更新
const reviews = ref<AnnualReviewResponse[]>([])
const loadingReviews = ref(false)
const showCreateDialog = ref(false)
const targetYearInput = ref<string>(String(dayjs().tz(userTimezone.value).year()))
const createForm = ref<Omit<AnnualReviewCreateRequest, 'targetYear'>>({
  title: '',
  deadlineDate: '',
})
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

// ダッシュボード取得
async function fetchDashboard() {
  loadingDashboard.value = true
  try {
    const res = await getDashboard(orgSlug.value)
    dashboard.value = res.data
  }
  catch (e) {
    console.error('ダッシュボード取得エラー:', e)
  }
  finally {
    loadingDashboard.value = false
  }
}

// 年次更新一覧取得
async function fetchReviews() {
  loadingReviews.value = true
  try {
    const res = await listReviews(orgSlug.value)
    reviews.value = res.data
  }
  catch (e) {
    console.error('年次更新一覧取得エラー:', e)
  }
  finally {
    loadingReviews.value = false
  }
}

// 年次更新作成
async function handleCreateReview() {
  submittingCreate.value = true
  try {
    await createReview(orgSlug.value, {
      ...createForm.value,
      targetYear: Number(targetYearInput.value),
    })
    showCreateDialog.value = false
    targetYearInput.value = String(dayjs().tz(userTimezone.value).year())
    createForm.value = {
      title: '',
      deadlineDate: '',
    }
    await fetchReviews()
  }
  catch (e) {
    console.error('年次更新作成エラー:', e)
  }
  finally {
    submittingCreate.value = false
  }
}

// 年次更新クローズ
async function handleCloseReview(reviewId: string) {
  closingReviewId.value = reviewId
  try {
    await closeReview(orgSlug.value, reviewId)
    await fetchReviews()
  }
  catch (e) {
    console.error('年次更新クローズエラー:', e)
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
  await fetchDashboard()
  await fetchReviews()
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
        <div v-if="loadingDashboard" class="flex items-center justify-center py-12">
          <LoadingBounce />
        </div>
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

          <div v-if="loadingReviews" class="flex items-center justify-center py-12">
            <LoadingBounce />
          </div>
          <DataTable
            v-else
            :value="reviews"
            class="w-full"
          >
            <template #empty>
              <div class="text-center py-8 text-gray-400">
                {{ $t('residence_status.common.no_data') }}
              </div>
            </template>
            <Column
              field="targetYear"
              :header="$t('residence_status.annual_review.target_year')"
              style="width: 8rem"
            />
            <Column
              field="title"
              :header="$t('residence_status.annual_review.name')"
            />
            <Column
              field="deadlineDate"
              :header="$t('residence_status.annual_review.deadline')"
              style="width: 10rem"
            >
              <template #body="{ data }">
                {{ formatDate(data.deadlineDate) }}
              </template>
            </Column>
            <Column
              field="responseCount"
              :header="$t('residence_status.annual_review.response_count')"
              style="width: 7rem"
            />
            <Column
              field="status"
              :header="$t('residence_status.annual_review.status')"
              style="width: 8rem"
            >
              <template #body="{ data }">
                <Tag
                  :value="data.status === 'OPEN' ? $t('residence_status.annual_review.status_open') : $t('residence_status.annual_review.status_closed')"
                  :severity="data.status === 'OPEN' ? 'success' : 'secondary'"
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
                  :disabled="data.status !== 'OPEN' || closingReviewId === data.id"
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
                v-model="targetYearInput"
                type="number"
                :placeholder="$t('residence_status.annual_review.target_year_placeholder')"
              />
            </div>
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">{{ $t('residence_status.annual_review.name') }}</label>
              <InputText
                v-model="createForm.title"
                :placeholder="$t('residence_status.annual_review.name_placeholder')"
              />
            </div>
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">{{ $t('residence_status.annual_review.deadline') }}</label>
              <InputText
                v-model="createForm.deadlineDate"
                type="date"
              />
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
              :disabled="!createForm.title || !createForm.deadlineDate"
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
