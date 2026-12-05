<script setup lang="ts">
import type { Chart, CreateChartRequest } from '~/types/chart'

definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const chartApi = useChartApi()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const { loadPermissions } = useRoleAccess('team', teamSlug)
const { formatDate } = useDatetime()

const charts = ref<Chart[]>([])
const totalRecords = ref(0)
const loading = ref(true)
const showFormDialog = ref(false)
const showDetailDialog = ref(false)
const editingChart = ref<Chart | undefined>()
const selectedChart = ref<Chart | null>(null)
// 詳細APIは sectionsEnabled を SectionType 名（PHOTOS 等）で返す。旧sectionsを参照して
// 未定義アクセスすると写真コンポーネントに到達できないため、写真だけ実DTOに合わせる。
const canShowPhotos = computed(() => selectedChart.value?.sectionsEnabled?.PHOTOS === true)

async function loadData(page = 0) {
  loading.value = true
  try {
    await loadPermissions()
    const res = await chartApi.list(teamSlug.value, { page, size: 20 })
    charts.value = res.data
    totalRecords.value = res.meta.total
  } catch (e) {
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
    notification.error('カルテの取得に失敗しました')
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingChart.value = undefined
  showFormDialog.value = true
}

async function handleSelect(chart: Chart) {
  try {
    selectedChart.value = (await chartApi.get(teamSlug.value, chart.id)).data
    showDetailDialog.value = true
  } catch {
    notification.error('カルテの詳細取得に失敗しました')
  }
}

async function handleSave(data: CreateChartRequest) {
  try {
    if (editingChart.value) {
      await chartApi.update(teamSlug.value, editingChart.value.id, {
        ...data,
        version: editingChart.value.version,
      })
      notification.success('カルテを更新しました')
    } else {
      await chartApi.create(teamSlug.value, data)
      notification.success('カルテを作成しました')
    }
    showFormDialog.value = false
    await loadData()
  } catch {
    notification.error('カルテの保存に失敗しました')
  }
}

async function handlePin(chartId: number) {
  try {
    await chartApi.togglePin(teamSlug.value, chartId)
    await loadData()
  } catch {
    notification.error('ピン留めに失敗しました')
  }
}

async function handlePhotoUpload(file: File, type: string) {
  if (!selectedChart.value) return
  try {
    await chartApi.uploadPhoto(teamSlug.value, selectedChart.value.id, file, type)
    selectedChart.value = (await chartApi.get(teamSlug.value, selectedChart.value.id)).data
    notification.success('写真をアップロードしました')
  } catch {
    notification.error('アップロードに失敗しました')
  }
}

onMounted(loadData)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <PageHeader title="カルテ管理" class="mb-6" />

    <PageLoading v-if="loading" />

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
      :header="editingChart ? 'カルテ編集' : '新規カルテ'"
      :modal="true"
      class="w-full max-w-2xl"
    >
      <ChartForm :chart="editingChart" @save="handleSave" @cancel="showFormDialog = false" />
    </Dialog>

    <Dialog
      v-model:visible="showDetailDialog"
      header="カルテ詳細"
      :modal="true"
      class="w-full max-w-3xl"
    >
      <template v-if="selectedChart">
        <div class="space-y-4">
          <div class="grid gap-4 md:grid-cols-2">
            <div>
              <span class="text-sm text-surface-500">顧客:</span>
              <strong>{{ selectedChart.clientName }}</strong>
            </div>
            <div>
              <span class="text-sm text-surface-500">来店日:</span>
              {{ formatDate(selectedChart.visitDate) }}
            </div>
            <div>
              <span class="text-sm text-surface-500">担当:</span> {{ selectedChart.staffName }}
            </div>
            <div>
              <span class="text-sm text-surface-500">次回推奨:</span>
              {{ selectedChart.nextVisitRecommendation ?? '-' }}
            </div>
          </div>
          <div v-if="selectedChart.chiefComplaint">
            <p class="text-sm text-surface-500">主訴・要望</p>
            <p>{{ selectedChart.chiefComplaint }}</p>
          </div>
          <div v-if="selectedChart.notes">
            <p class="text-sm text-surface-500">施術メモ</p>
            <p>{{ selectedChart.notes }}</p>
          </div>
          <BeforeAfterPhoto
            v-if="canShowPhotos"
            :chart-id="selectedChart.id"
            :photos="selectedChart.photos"
            @upload="handlePhotoUpload"
          />
        </div>
      </template>
    </Dialog>
  </div>
</template>
