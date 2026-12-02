<script setup lang="ts">
import type { BatchHistoryResponse, BatchJobLogResponse } from '~/types/system-admin'

/**
 * CMP-260910-1608 — バッチの実行履歴（成功・失敗・実行中を含む。開始日時の新しい順）をページングで遡るパネル。
 *
 * バッチの成功は通知しない方針のため、成功の記録をたどる入口はここになる。
 * 取得失敗は「履歴なし」へ落とさず、エラー状態と再試行を出す。
 */
const props = defineProps<{ batchName: string }>()

const PAGE_SIZE = 10
const { t } = useI18n()
const batchApi = useSystemAdminBatchApi()
const { formatDateTime } = useDatetime()

const loading = ref(false)
const loadError = ref<unknown>(null)
const rows = ref<BatchJobLogResponse[]>([])
const page = ref(0)
const total = ref(0)
const totalPages = ref(0)
/** 直近に取得しようとしたページ。失敗後の再試行は、表示中のページではなくこのページを取り直す。 */
const requestedPage = ref(0)

/** 古い応答が新しい応答を上書きしないよう、リクエストの世代を持つ。 */
let generation = 0

async function load(targetPage: number) {
  const current = ++generation
  requestedPage.value = targetPage
  loading.value = true
  loadError.value = null
  try {
    const res: BatchHistoryResponse = await batchApi.getHistory(props.batchName, targetPage, PAGE_SIZE)
    if (current !== generation) return
    rows.value = res.data
    page.value = res.meta.page
    total.value = res.meta.total
    totalPages.value = res.meta.totalPages
  } catch (e) {
    if (current !== generation) return
    console.error('BatchHistoryPanel: failed to load history', e)
    rows.value = []
    loadError.value = e
  } finally {
    if (current === generation) loading.value = false
  }
}

function statusLabel(status: string): string {
  const key = `systemAdmin.batches.status.${status.toLowerCase()}`
  const translated = t(key)
  return translated === key ? status : translated
}

function statusSeverity(status: string): 'success' | 'danger' | 'info' | 'secondary' | 'warn' {
  switch (status) {
    case 'SUCCESS':
      return 'success'
    case 'FAILED':
      return 'danger'
    case 'RUNNING':
    case 'RESUMED':
      return 'info'
    case 'SKIPPED':
      return 'warn'
    default:
      return 'secondary'
  }
}

watch(() => props.batchName, () => load(0), { immediate: true })
</script>

<template>
  <section class="mt-4 border-t border-surface-200 pt-3 dark:border-surface-700" data-testid="batch-history">
    <h3 class="text-sm font-semibold text-surface-700 dark:text-surface-200">
      {{ t('systemAdmin.batches.history.title') }}
    </h3>
    <p class="mt-0.5 text-xs text-surface-400">{{ t('systemAdmin.batches.history.note') }}</p>

    <div v-if="loading" class="flex items-center justify-center py-6" data-testid="batch-history-loading">
      <i class="pi pi-spin pi-spinner text-xl text-surface-400" aria-hidden="true" />
    </div>

    <div
      v-else-if="loadError"
      class="mt-2 flex flex-col items-center gap-2 rounded border border-red-300 px-4 py-4 text-center text-sm text-red-600 dark:border-red-700 dark:text-red-400"
      role="alert"
      data-testid="batch-history-error"
    >
      <p>{{ t('systemAdmin.batches.history.loadFailed') }}</p>
      <Button
        :label="t('systemAdmin.batches.history.retry')"
        size="small"
        severity="secondary"
        data-testid="batch-history-retry"
        @click="load(requestedPage)"
      />
    </div>

    <div
      v-else-if="rows.length === 0"
      class="mt-2 rounded border border-dashed border-surface-300 px-4 py-4 text-center text-sm text-surface-400 dark:border-surface-600"
      data-testid="batch-history-empty"
    >
      {{ t('systemAdmin.batches.history.empty') }}
    </div>

    <template v-else>
      <ul class="mt-2 divide-y divide-surface-200 text-sm dark:divide-surface-700" data-testid="batch-history-list">
        <li v-for="row in rows" :key="row.id" class="py-2" data-testid="batch-history-row" :data-job-log-id="row.id">
          <div class="flex flex-wrap items-center gap-2">
            <Tag :value="statusLabel(row.status)" :severity="statusSeverity(row.status)" />
            <span class="text-surface-700 dark:text-surface-200">{{ formatDateTime(row.startedAt) }}</span>
            <span class="text-xs text-surface-400">
              {{ t('systemAdmin.batches.history.finishedAt') }}: {{ formatDateTime(row.finishedAt) }}
            </span>
            <span class="text-xs text-surface-400">
              {{ t('systemAdmin.batches.history.processedCount') }}: {{ row.processedCount }}
            </span>
          </div>
          <p
            v-if="row.errorMessage"
            class="mt-1 whitespace-pre-wrap break-all text-xs text-red-600 dark:text-red-400"
          >
            {{ row.errorMessage }}
          </p>
        </li>
      </ul>
      <div class="mt-2 flex items-center justify-between text-xs text-surface-500">
        <Button
          :label="t('systemAdmin.batches.history.prev')"
          icon="pi pi-chevron-left"
          size="small"
          text
          :disabled="page <= 0"
          data-testid="batch-history-prev"
          @click="load(page - 1)"
        />
        <span data-testid="batch-history-page-info">
          {{ t('systemAdmin.batches.history.pageInfo', { page: page + 1, totalPages, total }) }}
        </span>
        <Button
          :label="t('systemAdmin.batches.history.next')"
          icon="pi pi-chevron-right"
          icon-pos="right"
          size="small"
          text
          :disabled="page + 1 >= totalPages"
          data-testid="batch-history-next"
          @click="load(page + 1)"
        />
      </div>
    </template>
  </section>
</template>
