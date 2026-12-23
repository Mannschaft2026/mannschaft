<script setup lang="ts">
import type { ContactResult, MonitoringVisitResponse } from '~/types/residenceStatus'
import { createLatestGuard } from '~/utils/latestRequest'

definePageMeta({ middleware: 'auth' })

const { t, te } = useI18n()
const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))

const { listVisitsByCommittee, listVisitsByResident } = useMonitoringVisitApi()
const { formatDate } = useDatetime()

// フィルターモード: 'committee' | 'resident'
type FilterMode = 'committee' | 'resident'
const filterMode = ref<FilterMode>('committee')

const committeeIdInput = ref<string>('')
const residentRegistryIdInput = ref<string>('')

const visits = ref<MonitoringVisitResponse[]>([])
const loading = ref(false)
const searched = ref(false)
/** 取得失敗は「該当なし」ではない。検索結果 0 件へフォールバックせずエラー状態を出す。 */
const loadFailed = ref(false)

// ContactResult の Tag severity（dashboard.vue と同じロジック）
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

// ContactResult の表示ラベル（dashboard.vue と同じロジック）
function contactResultLabel(result: ContactResult): string {
  const key = `residence_status.contact_results.${result}`
  return te(key) ? t(key) : result
}


// メモの先頭20文字
function truncateMemo(memo: string | null): string {
  if (!memo) return '-'
  return memo.length > 20 ? memo.slice(0, 20) + '...' : memo
}

/** 検索の連続実行・モード切替で応答が前後しても、最後の要求の応答だけを反映する。 */
const searchGuard = createLatestGuard()
onBeforeUnmount(() => {
  // アンマウント後に届く応答で状態を更新しない。
  searchGuard.next()
})

// 検索実行
async function handleSearch() {
  const isLatest = searchGuard.next()
  loading.value = true
  searched.value = true
  loadFailed.value = false
  try {
    if (filterMode.value === 'committee') {
      if (!committeeIdInput.value) return
      const res = await listVisitsByCommittee(orgSlug.value, Number(committeeIdInput.value))
      if (!isLatest()) return
      visits.value = res.data
    }
    else {
      if (!residentRegistryIdInput.value) return
      const res = await listVisitsByResident(orgSlug.value, Number(residentRegistryIdInput.value))
      if (!isLatest()) return
      visits.value = res.data
    }
  }
  catch (e) {
    if (!isLatest()) return
    console.error('訪問履歴取得エラー:', e)
    visits.value = []
    loadFailed.value = true
  }
  finally {
    if (isLatest()) loading.value = false
  }
}

// フィルターモード切替時にリセット
function handleFilterModeChange(mode: FilterMode) {
  // 切替前の検索の応答を無効化し、読み込み中表示も解く。
  searchGuard.next()
  loading.value = false
  filterMode.value = mode
  committeeIdInput.value = ''
  residentRegistryIdInput.value = ''
  visits.value = []
  searched.value = false
  loadFailed.value = false
}

// 検索ボタンの有効条件
const canSearch = computed(() => {
  if (filterMode.value === 'committee') return !!committeeIdInput.value
  return !!residentRegistryIdInput.value
})

function handleBackToDashboard() {
  navigateTo(`/organizations/${orgSlug.value}/residence-status/dashboard`)
}
</script>

<template>
  <div class="flex flex-col gap-6 p-6">
    <div class="flex items-center justify-between">
      <div class="flex items-center gap-4">
        <Button
          icon="pi pi-arrow-left"
          text
          severity="secondary"
          @click="handleBackToDashboard"
        />
        <h1 class="text-2xl font-bold">
          {{ $t('residence_status.visits_review.title') }}
        </h1>
      </div>
    </div>

    <!-- フィルターパネル -->
    <div class="border rounded p-4 bg-white dark:bg-surface-800 flex flex-col gap-4">
      <!-- モード切替 -->
      <div class="flex flex-wrap items-center gap-3">
        <span class="text-sm font-medium">{{ $t('residence_status.visits_review.search_mode') }}</span>
        <div class="flex gap-2">
          <Button
            :label="$t('residence_status.common.committee_id')"
            class="shrink-0 whitespace-nowrap"
            :severity="filterMode === 'committee' ? 'primary' : 'secondary'"
            size="small"
            :outlined="filterMode !== 'committee'"
            @click="handleFilterModeChange('committee')"
          />
          <Button
            :label="$t('residence_status.visits_review.mode_resident')"
            class="shrink-0 whitespace-nowrap"
            :severity="filterMode === 'resident' ? 'primary' : 'secondary'"
            size="small"
            :outlined="filterMode !== 'resident'"
            @click="handleFilterModeChange('resident')"
          />
        </div>
      </div>

      <!-- 委員会ID検索 -->
      <div
        v-if="filterMode === 'committee'"
        class="flex flex-wrap items-center gap-3"
      >
        <label class="text-sm font-medium whitespace-nowrap">{{ $t('residence_status.common.committee_id') }}</label>
        <InputText
          v-model="committeeIdInput"
          type="number"
          :placeholder="$t('residence_status.common.committee_id_placeholder')"
          style="width: 14rem"
          @keydown.enter="canSearch && handleSearch()"
        />
        <Button
          :label="$t('button.search')"
          class="shrink-0 whitespace-nowrap"
          icon="pi pi-search"
          :disabled="!canSearch"
          :loading="loading"
          @click="handleSearch"
        />
      </div>

      <!-- 居住者ID検索 -->
      <div
        v-if="filterMode === 'resident'"
        class="flex flex-wrap items-center gap-3"
      >
        <label class="text-sm font-medium whitespace-nowrap">{{ $t('residence_status.common.resident_registry_id') }}</label>
        <InputText
          v-model="residentRegistryIdInput"
          type="number"
          :placeholder="$t('residence_status.visits_review.resident_registry_id_placeholder')"
          style="width: 14rem"
          @keydown.enter="canSearch && handleSearch()"
        />
        <Button
          :label="$t('button.search')"
          class="shrink-0 whitespace-nowrap"
          icon="pi pi-search"
          :disabled="!canSearch"
          :loading="loading"
          @click="handleSearch"
        />
      </div>
    </div>

    <!-- ローディング -->
    <div
      v-if="loading"
      class="flex items-center justify-center py-12"
    >
      <LoadingBounce />
    </div>

    <!-- 取得失敗: 空状態とは別に描き分ける -->
    <DashboardErrorState
      v-else-if="loadFailed"
      testid="monitoring-visits-review-error-state"
      @retry="handleSearch"
    />

    <!-- 一覧テーブル -->
    <DataTable
      v-else
      :value="visits"
      class="w-full"
    >
      <template #empty>
        <div class="text-center py-8 text-gray-400">
          <span v-if="searched">{{ $t('residence_status.visits_review.no_match') }}</span>
          <span v-else>{{ $t('residence_status.visits_review.prompt') }}</span>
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
        :header="$t('residence_status.common.contact_result')"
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
        :header="$t('residence_status.visits_review.memo')"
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

      <Column
        field="committeeId"
        :header="$t('residence_status.common.committee_id')"
        style="width: 8rem"
      />

      <Column
        field="residentRegistryId"
        :header="$t('residence_status.common.resident_registry_id')"
        style="width: 8rem"
      />
    </DataTable>
  </div>
</template>
