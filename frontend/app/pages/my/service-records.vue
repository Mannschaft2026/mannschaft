<script setup lang="ts">
import type { ServiceRecordResponse } from '~/types/service'

definePageMeta({ middleware: 'auth' })

const { getMyHistory } = useServiceRecordApi()
const { handleApiError } = useErrorHandler()
const { t } = useI18n()

const records = ref<ServiceRecordResponse[]>([])
const loading = ref(true)
const failed = ref(false)
const loadError = shallowRef<unknown>()

/** 次に読むページ（0 始まり）。続きが無ければ null。 */
const nextPage = ref<number | null>(null)
const loadingMore = ref(false)
const moreFailed = ref(false)
const moreError = shallowRef<unknown>()

/** 1 ページ読んで末尾に足す。読む間に記録が増えて前のページと重なった分は足さない。 */
async function fetchPage(page: number) {
  const { data, meta } = await getMyHistory({ page })
  const shown = new Set(records.value.map(record => record.id))
  records.value = [...records.value, ...data.filter(record => !shown.has(record.id))]
  nextPage.value = page + 1 < meta.totalPages ? page + 1 : null
}

async function load() {
  loading.value = true
  failed.value = false
  try {
    await fetchPage(0)
  } catch (e) {
    failed.value = true
    loadError.value = e
    // 5xx の通知は useApi が一元的に出す（規約 §12）
    handleApiError(e, 'my-service-records', t('personal_pages.service_records.load_error'))
  } finally {
    loading.value = false
  }
}

async function loadMore() {
  if (nextPage.value === null || loadingMore.value) return
  loadingMore.value = true
  moreFailed.value = false
  try {
    await fetchPage(nextPage.value)
  } catch (e) {
    moreFailed.value = true
    moreError.value = e
    handleApiError(e, 'my-service-records', t('personal_pages.service_records.load_more_error'))
  } finally {
    loadingMore.value = false
  }
}

onMounted(() => load())
</script>

<template>
  <div class="mx-auto max-w-3xl">
    <PageHeader :title="$t('myPage.cards.serviceRecords.label')" back-to="/my" />
    <PageLoading v-if="loading" size="40px" />
    <DashboardErrorState v-else-if="failed" :error="loadError" @retry="load" />
    <DashboardEmptyState
      v-else-if="records.length === 0"
      icon="pi pi-list"
      :message="$t('personal_pages.service_records.empty')"
      :sub-message="$t('personal_pages.service_records.empty_hint')"
    />
    <div v-else class="flex flex-col gap-3">
      <MyServiceRecordCard v-for="record in records" :key="record.id" :record="record" />
      <DashboardErrorState
        v-if="moreFailed"
        :error="moreError"
        :title="$t('personal_pages.service_records.load_more_error')"
        show-retry
        testid="service-records-more-error"
        @retry="loadMore"
      />
      <div v-else-if="nextPage !== null" class="flex justify-center">
        <Button
          :label="$t('personal_pages.service_records.load_more')"
          :loading="loadingMore"
          text
          class="min-h-11 min-w-11"
          data-testid="service-records-more"
          @click="loadMore"
        />
      </div>
    </div>
  </div>
</template>
