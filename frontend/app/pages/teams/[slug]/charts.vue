<script setup lang="ts">
import type {
  ChartRecordSummary as Chart,
  ChartRecordDetail,
  ChartPhotoType,
  ChartStaffCandidate,
  CreateChartRecordRequest,
  UpdateChartRecordRequest,
} from '~/types/chart'
import type { MemberResponse } from '~/types/member'
import { CHART_CAN_MANAGE_KEY, CHART_PIN_BUSY_KEY, isChartSectionEnabled, resolveChartManage } from '~/utils/chartRecord'

definePageMeta({ layout: 'team', middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const chartApi = useChartApi()
const teamApi = useTeamApi()
const authStore = useAuthStore()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const { markIfDenied, markDenied } = useScopeNotFound()
const { loadPermissions, roleName, permissions, isScopeAdmin } = useRoleAccess('team', teamSlug)
const { formatCalendarDay } = useDatetime()

// CMP-261205-2113 AC-16: チームのカルテはチームの管理者（ADMIN、または MANAGE_CHARTS を持つ DEPUTY_ADMIN）だけが扱う。
// BE（ChartAccessAuthorizer）と同じ判定。SYSTEM_ADMIN もチームの管理者でなければ扱えない（M-1）。一覧部品へは provide で渡す
const canManage = computed(() => resolveChartManage({
  isScopeAdmin: isScopeAdmin.value,
  roleName: roleName.value,
  permissions: permissions.value,
}))
provide(CHART_CAN_MANAGE_KEY, canManage)
// 在籍しているが管理者でない（MEMBER・権限なしの DEPUTY_ADMIN 等）とき「権限がありません」を出す（M-7）
const forbidden = ref(false)

const charts = ref<Chart[]>([])
const totalRecords = ref(0)
const loading = ref(true)
const showFormDialog = ref(false)
const showDetailDialog = ref(false)
const editingChart = ref<ChartRecordDetail | undefined>()
const selectedChart = ref<ChartRecordDetail | null>(null)
const members = ref<MemberResponse[] | null>(null)
const staffCandidates = ref<ChartStaffCandidate[]>([])
const formKey = ref(0)
// ALIC-1: 連打による二重送信の防止。送信中は入口で弾き、ボタンを loading 兼 disabled にする（失敗時も finally で戻す）
const saving = ref(false)
const pinning = ref(false)
const uploading = ref(false)
provide(CHART_PIN_BUSY_KEY, computed(() => pinning.value))

async function loadData(page = 0) {
  loading.value = true
  try {
    // 管理者でなければ一覧 API を呼ばない（BE は 403 を返す。顧客本人のカルテはマイカルテで見る）
    const loaded = await loadPermissions()
    if (!loaded.ok) {
      if (markIfDenied(loaded.error)) return
      notification.error(t('chartRecord.toast.loadFailed'))
      return
    }
    if (roleName.value == null) {
      // ロールが無い（在籍していない）人は従来どおり「見つかりません」
      markDenied()
      return
    }
    forbidden.value = !canManage.value
    if (forbidden.value) return
    const res = await chartApi.list(teamSlug.value, { page, size: 20 })
    charts.value = res.data ?? []
    totalRecords.value = res.meta?.total ?? 0
  } catch (e) {
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
    notification.error(t('chartRecord.toast.loadFailed'))
  } finally {
    loading.value = false
  }
}

/** 顧客の候補（チームの全メンバー）。一度だけ取得する。失敗は握りつぶさず通知し、フォームを開かない */
async function ensureMembers(): Promise<boolean> {
  if (members.value) return true
  try {
    members.value = (await teamApi.getAllMembers(teamSlug.value)).data
    return true
  } catch (e) {
    handleApiError(e)
    return false
  }
}

/**
 * 担当者候補（CMP-261207-0105）。在籍・ロールは変わりうるので、フォームを開くたびに取り直す。
 * 取得の成否だけを返し、反映は呼び出し側（openForm）が最新の起動要求かを確かめてから行う
 */
async function fetchStaffCandidates(): Promise<{ ok: true; data: ChartStaffCandidate[] } | { ok: false; error: unknown }> {
  try {
    return { ok: true, data: (await chartApi.listStaffCandidates(teamSlug.value)).data ?? [] }
  } catch (error) {
    return { ok: false, error }
  }
}

// 起動要求の番号。作成・編集を連打すると候補の取得が並行するため、最新の要求の結果だけを反映する
// （遅れて届いた古い応答でフォームを作り直すと、後から開いたフォームの入力が消える）
let openFormSeq = 0

async function openForm(chart: ChartRecordDetail | undefined) {
  const seq = ++openFormSeq
  if (!(await ensureMembers())) return
  const candidates = await fetchStaffCandidates()
  if (seq !== openFormSeq) return
  if (!candidates.ok) {
    // 失敗は握りつぶさず通知し、フォームを開かない
    handleApiError(candidates.error)
    return
  }
  staffCandidates.value = candidates.data
  editingChart.value = chart
  formKey.value++
  showDetailDialog.value = false
  showFormDialog.value = true
}

function openCreate() {
  return openForm(undefined)
}

function openEdit() {
  if (selectedChart.value) return openForm(selectedChart.value)
}

async function refreshDetail(chartId: number) {
  selectedChart.value = (await chartApi.get(teamSlug.value, chartId)).data ?? null
}

async function handleSelect(chart: Chart) {
  if (chart.id == null) return
  try {
    await refreshDetail(chart.id)
    showDetailDialog.value = selectedChart.value !== null
  } catch (e) {
    // AC-14: 詳細の 404 などは業務エラーとして文言付きで出す
    handleApiError(e)
  }
}

async function handleCreate(body: CreateChartRecordRequest) {
  if (saving.value) return
  saving.value = true
  try {
    await chartApi.create(teamSlug.value, body)
    notification.success(t('chartRecord.toast.created'))
    showFormDialog.value = false
  } catch (e) {
    handleApiError(e)
    return
  } finally {
    saving.value = false
  }
  await loadData()
}

async function handleUpdate(body: UpdateChartRecordRequest, isSharedToCustomer: boolean) {
  const chart = editingChart.value
  if (chart?.id == null || saving.value) return
  saving.value = true
  try {
    await saveUpdate(chart, chart.id, body, isSharedToCustomer)
  } finally {
    saving.value = false
  }
}

async function saveUpdate(
  chart: ChartRecordDetail,
  chartId: number,
  body: UpdateChartRecordRequest,
  isSharedToCustomer: boolean,
) {
  try {
    const updated = (await chartApi.update(teamSlug.value, chartId, body)).data
    if (updated) {
      editingChart.value = updated
      selectedChart.value = updated
    }
  } catch (e) {
    // AC-14: 409 などは業務エラーとして出し、フォームは開いたままにする
    handleApiError(e)
    return
  }
  // AC-5b: 共有は PUT に含まれないため、変わったときだけ PATCH /share を呼ぶ。
  // PUT は反映済みなので、share が失敗してもフォームを閉じて取り直し、その後にエラーを出す（失敗に見せない）
  let shareError: unknown = null
  if (isSharedToCustomer !== (chart.isSharedToCustomer ?? false)) {
    try {
      await chartApi.share(teamSlug.value, chartId, isSharedToCustomer)
    } catch (e) {
      shareError = e
    }
  }
  if (shareError === null) notification.success(t('chartRecord.toast.updated'))
  showFormDialog.value = false
  // AC-18: 保存後に詳細（version を含む）を取り直し、次の編集が最新の version を使うようにする
  try {
    await refreshDetail(chartId)
    showDetailDialog.value = selectedChart.value !== null
  } catch (e) {
    handleApiError(e)
  }
  await loadData()
  if (shareError !== null) handleApiError(shareError)
}

async function handlePin(chart: Chart) {
  if (chart.id == null || pinning.value) return
  pinning.value = true
  try {
    // AC-6: BE は isPinned を必須で受けるため、現在値を反転して送る
    await chartApi.togglePin(teamSlug.value, chart.id, !(chart.isPinned ?? false))
    await loadData()
  } catch (e) {
    // AC-14: PIN_LIMIT_EXCEEDED などは業務エラーとして出す
    handleApiError(e)
  } finally {
    pinning.value = false
  }
}

async function handlePhotoUpload(file: File, type: ChartPhotoType) {
  const chartId = selectedChart.value?.id
  if (chartId == null || uploading.value) return
  uploading.value = true
  try {
    await chartApi.uploadPhoto(teamSlug.value, chartId, file, type)
    notification.success(t('chartRecord.toast.photoUploaded'))
  } catch (e) {
    // AC-14: PHOTO_LIMIT_EXCEEDED・形式違反などは業務エラーとして出す
    handleApiError(e)
    return
  } finally {
    uploading.value = false
  }
  try {
    await refreshDetail(chartId)
  } catch (e) {
    handleApiError(e)
  }
}

onGateOk(loadData)
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div class="mx-auto max-w-6xl min-w-0">
        <PageHeader :title="t('chartRecord.page.title')" class="mb-6" />

        <PageLoading v-if="loading" />

        <div
          v-else-if="forbidden"
          data-testid="chart-forbidden"
          class="rounded-xl border border-surface-300 bg-surface-0 p-6 text-center"
        >
          <i class="pi pi-lock mb-3 text-3xl text-surface-400" aria-hidden="true" />
          <p data-testid="chart-forbidden-title" class="font-semibold">{{ t('chartRecord.forbidden.title') }}</p>
          <p data-testid="chart-forbidden-message" class="mt-2 text-sm text-surface-600">
            {{ t('chartRecord.forbidden.message') }}
          </p>
          <!-- スマホでも押しやすいよう、ボタン（高さ 44px 以上）でマイカルテへ案内する -->
          <NuxtLink to="/my/charts" data-testid="chart-forbidden-my-charts" class="mt-4 inline-block">
            <Button
              :label="t('chartRecord.forbidden.toMyCharts')"
              icon="pi pi-arrow-right"
              icon-pos="right"
              outlined
              class="min-h-11"
            />
          </NuxtLink>
        </div>

        <template v-else>
          <ChartList
            :charts="charts"
            :loading="loading"
            :total-records="totalRecords"
            @create="openCreate"
            @select="handleSelect"
            @pin="handlePin"
            @page="(e) => loadData(e.page)"
          />
        </template>

        <Dialog
          v-model:visible="showFormDialog"
          :header="editingChart ? t('chartRecord.form.editTitle') : t('chartRecord.form.createTitle')"
          :modal="true"
          class="w-full max-w-2xl"
        >
          <ChartForm
            :key="formKey"
            :chart="editingChart"
            :members="members ?? []"
            :staff-candidates="staffCandidates"
            :default-staff-user-id="authStore.user?.id"
            :submitting="saving"
            @create="handleCreate"
            @update="handleUpdate"
            @cancel="showFormDialog = false"
          />
        </Dialog>

        <Dialog
          v-model:visible="showDetailDialog"
          :header="t('chartRecord.detail.title')"
          :modal="true"
          class="w-full max-w-3xl"
        >
          <template v-if="selectedChart">
            <div data-testid="chart-detail" class="space-y-4">
              <div v-if="canManage" class="flex justify-end">
                <Button
                  data-testid="chart-detail-edit"
                  :label="t('chartRecord.detail.edit')"
                  icon="pi pi-pencil"
                  size="small"
                  severity="secondary"
                  outlined
                  @click="openEdit"
                />
              </div>
              <div class="grid gap-4 md:grid-cols-2">
                <div class="min-w-0">
                  <span class="text-sm text-surface-500">{{ t('chartRecord.detail.customer') }}:</span>
                  <strong>{{ selectedChart.customerDisplayName || t('chartRecord.fallback.customer') }}</strong>
                </div>
                <div class="min-w-0">
                  <span class="text-sm text-surface-500">{{ t('chartRecord.detail.visitDate') }}:</span>
                  {{ formatCalendarDay(selectedChart.visitDate) }}
                </div>
                <div class="min-w-0">
                  <span class="text-sm text-surface-500">{{ t('chartRecord.detail.staff') }}:</span>
                  {{ selectedChart.staffDisplayName || t('chartRecord.fallback.staff') }}
                </div>
                <div class="min-w-0">
                  <span class="text-sm text-surface-500">{{ t('chartRecord.detail.nextVisitRecommendedDate') }}:</span>
                  {{ formatCalendarDay(selectedChart.nextVisitRecommendedDate) || '-' }}
                </div>
                <div class="min-w-0">
                  <span class="text-sm text-surface-500">{{ t('chartRecord.detail.shared') }}:</span>
                  {{ selectedChart.isSharedToCustomer ? t('chartRecord.detail.sharedYes') : t('chartRecord.detail.sharedNo') }}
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
              <div
                v-if="selectedChart.allergyInfo && isChartSectionEnabled(selectedChart.sectionsEnabled, 'ALLERGY')"
                data-testid="chart-detail-allergy"
              >
                <p class="text-sm text-surface-500">{{ t('chartRecord.detail.allergyInfo') }}</p>
                <p class="whitespace-pre-wrap break-words">{{ selectedChart.allergyInfo }}</p>
              </div>
              <!-- M5（軍議検分の修正）: sectionsEnabled にキーが無ければ表示し、明示的に false のときだけ隠す -->
              <BeforeAfterPhoto
                v-if="isChartSectionEnabled(selectedChart.sectionsEnabled, 'PHOTOS')"
                :photos="selectedChart.photos ?? []"
                :can-upload="canManage"
                :uploading="uploading"
                @upload="handlePhotoUpload"
              />
            </div>
          </template>
        </Dialog>
      </div>
    </template>
  </div>
</template>
