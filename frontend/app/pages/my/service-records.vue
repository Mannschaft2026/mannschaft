<script setup lang="ts">
import type { ServiceRecordResponse } from '~/types/service'

definePageMeta({ middleware: 'auth' })

const { getMyHistory: getMyRecords } = useServiceRecordApi()
const { showError } = useNotification()
const { t } = useI18n()

const records = ref<ServiceRecordResponse[]>([])
const loading = ref(false)

async function load() {
  loading.value = true
  try {
    const res = await getMyRecords()
    records.value = res.data
  } catch {
    showError(t('personal_pages.service_records.load_error'))
  } finally {
    loading.value = false
  }
}

onMounted(() => load())
</script>

<template>
  <div class="mx-auto max-w-3xl">
    <PageHeader :title="$t('myPage.cards.serviceRecords.label')" back-to="/my" />
    <PageLoading v-if="loading" size="40px" />
    <div v-else class="flex flex-col gap-3">
      <SectionCard
        v-for="r in records"
        :key="r.id"
      >
        <div class="flex items-center justify-between">
          <h3 class="text-sm font-semibold">{{ r.title }}</h3>
          <span class="text-xs text-surface-400">{{ r.serviceDate }}</span>
        </div>
        <p v-if="r.note" class="mt-1 text-sm text-surface-600">{{ r.note }}</p>
      </SectionCard>
      <DashboardEmptyState v-if="records.length === 0" icon="pi-list" :message="$t('personal_pages.service_records.empty')" />
    </div>
  </div>
</template>
