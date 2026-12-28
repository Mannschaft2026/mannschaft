<script setup lang="ts">
import type {
  JobPagedMeta,
  JobPostingStatus,
  JobPostingSummaryResponse,
} from '~/types/jobmatching'
import { createLatestGuard } from '~/utils/latestRequest'

definePageMeta({ layout: 'team' })

/**
 * F13.1 チーム配下求人一覧（Requester 視点）。
 *
 * <p>ステータスフィルタ（ALL/DRAFT/OPEN/CLOSED/CANCELLED）とページングを提供する。
 * 一覧カードクリックで {@code /teams/{id}/jobs/{jobId}} に遷移。
 * 「求人投稿」ボタンで {@code /teams/{id}/jobs/new} に遷移。</p>
 */

const route = useRoute()
const router = useRouter()
const { t } = useI18n()
const api = useJobPostingApi()
const { error } = useNotification()

const teamSlug = computed(() => String(route.params.slug))
const { team, state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const PAGE_SIZE = 20

type StatusFilter = JobPostingStatus | 'ALL'
const statusFilter = ref<StatusFilter>('ALL')

const jobs = ref<JobPostingSummaryResponse[]>([])
const meta = ref<JobPagedMeta>({ total: 0, page: 0, size: PAGE_SIZE, totalPages: 0 })
const loading = ref(false)
const currentPage = ref(0)
/** 取得失敗は「求人なし」ではない。空状態へフォールバックせずエラー状態を出す。 */
const loadFailed = ref(false)
const latestLoad = createLatestGuard()
// ゲートが ok になった瞬間のURLを記録し、遅れた onOk が新URLを承認しないようにする。
let approvedSlug: string | null = null
watch(gateState, (state) => { approvedSlug = state === 'ok' ? teamSlug.value : null }, { flush: 'sync', immediate: true })
watch(teamSlug, () => { approvedSlug = null }, { flush: 'sync' })

// チーム切替・入口の再判定では、次の一覧取得を待たず前の要求と表示を失効する。
watch([teamSlug, gateState], () => {
  latestLoad.next()
  jobs.value = []
  meta.value = { total: 0, page: 0, size: PAGE_SIZE, totalPages: 0 }
  currentPage.value = 0
  loading.value = false
  loadFailed.value = false
}, { flush: 'sync' })
onBeforeUnmount(() => { latestLoad.next() })

const statusOptions = computed(() => [
  { label: t('jobmatching.filter.all'), value: 'ALL' as StatusFilter },
  { label: t('jobmatching.status.posting.DRAFT'), value: 'DRAFT' as StatusFilter },
  { label: t('jobmatching.status.posting.OPEN'), value: 'OPEN' as StatusFilter },
  { label: t('jobmatching.status.posting.CLOSED'), value: 'CLOSED' as StatusFilter },
  { label: t('jobmatching.status.posting.CANCELLED'), value: 'CANCELLED' as StatusFilter },
])

async function load(page = 0) {
  if (gateState.value !== 'ok' || approvedSlug !== teamSlug.value) return
  const currentTeam = team.value
  // 保存済みslugはDBの照合で大文字小文字が異なり得る。旧応答はidを使う。
  if (currentTeam && (currentTeam.slug ?? currentTeam.id).toLowerCase() !== teamSlug.value.toLowerCase()) return
  const isLatest = latestLoad.next()
  loading.value = true
  loadFailed.value = false
  currentPage.value = page
  try {
    const teamId = currentTeam?.numericId
    if (teamId == null || !Number.isSafeInteger(teamId) || teamId <= 0) {
      jobs.value = []
      meta.value = { total: 0, page: 0, size: PAGE_SIZE, totalPages: 0 }
      loadFailed.value = true
      error(t('jobmatching.error.loadFailed'))
      return
    }
    const res = await api.searchJobs({
      teamId,
      status: statusFilter.value === 'ALL' ? null : statusFilter.value,
      page,
      size: PAGE_SIZE,
    })
    if (!isLatest()) return
    jobs.value = res.data
    meta.value = res.meta
  }
  catch (e) {
    if (!isLatest()) return
    error(t('jobmatching.error.loadFailed'), String(e))
    jobs.value = []
    meta.value = { total: 0, page: 0, size: PAGE_SIZE, totalPages: 0 }
    loadFailed.value = true
  }
  finally {
    if (isLatest()) loading.value = false
  }
}

function retryLoad() {
  const teamId = team.value?.numericId
  if (teamId == null || !Number.isSafeInteger(teamId) || teamId <= 0) {
    void reloadGate()
    return
  }
  load(currentPage.value)
}

function onFilterChange() {
  load(0)
}

function onPageChange(event: { page: number }) {
  load(event.page)
}

function goToDetail(jobId: number) {
  router.push(`/teams/${teamSlug.value}/jobs/${jobId}`)
}

function goToNew() {
  router.push(`/teams/${teamSlug.value}/jobs/new`)
}

onGateOk(() => {
  if (!teamSlug.value) return
  load(0)
})
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div class="container mx-auto max-w-4xl p-4">
        <PageHeader :title="t('jobmatching.list.teamTitle')">
          <template #actions>
            <Button
              :label="t('jobmatching.list.createButton')"
              icon="pi pi-plus"
              @click="goToNew"
            />
          </template>
        </PageHeader>

        <!-- ステータスフィルタ -->
        <div class="mb-4">
          <SelectButton
            v-model="statusFilter"
            :options="statusOptions"
            option-label="label"
            option-value="value"
            :allow-empty="false"
            @change="onFilterChange"
          />
        </div>

        <!-- ローディング -->
        <div
          v-if="loading"
          class="flex justify-center p-8"
        >
          <LoadingBounce />
        </div>

        <!-- 取得失敗: 空状態とは別に描き分ける -->
        <DashboardErrorState
          v-else-if="loadFailed"
          testid="team-jobs-list-error-state"
          @retry="retryLoad"
        />

        <!-- 空 -->
        <div
          v-else-if="jobs.length === 0"
          class="rounded border border-dashed border-surface-300 p-8 text-center text-surface-500 dark:border-surface-600"
        >
          <i class="pi pi-briefcase mb-2 block text-3xl" />
          <p>{{ t('jobmatching.list.empty') }}</p>
        </div>

        <!-- 一覧 -->
        <div
          v-else
          class="flex flex-col gap-3"
        >
          <div
            v-for="job in jobs"
            :key="job.id"
            class="cursor-pointer"
            @click="goToDetail(job.id)"
          >
            <JobPostingCard :job="job" />
          </div>
        </div>

        <!-- ページネーション -->
        <div
          v-if="meta.totalPages > 1"
          class="mt-6 flex justify-center"
        >
          <Paginator
            :rows="PAGE_SIZE"
            :total-records="meta.total"
            :first="currentPage * PAGE_SIZE"
            @page="onPageChange"
          />
        </div>
      </div>
    </template>
  </div>
</template>
