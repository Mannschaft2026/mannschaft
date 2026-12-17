<script setup lang="ts">
import { waiverOperationId } from '~/utils/waiverAudit'
import { getLoadErrorHttpStatus } from '~/utils/loadError'
import type { AuditLog, AuditLogParams, EventCategory } from '~/types/audit-log'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const PAGE_SIZE = 30

const auditLogApi = useAuditLogApi()
const { formatDateTime } = useDatetime()
const { t } = useI18n()
// 免除監査（先行リリースの範囲外）へのリンクは、閉鎖中・閉鎖状態が未取得のときは出さず種別名だけを表示する（A4-2）
const { isRouteAvailable } = useRouteAvailability()

const logs = ref<AuditLog[]>([])
const totalRecords = ref(0)
const loading = ref(true)
/**
 * 取得失敗（null は失敗なし）。0 件の「ログがありません」と区別して本文に表示するために保持する。
 *
 * かつては catch でトーストを出すだけで `logs` が空配列のまま残り、403（権限不足）が
 * 「ログがありません」と表示されていた（CMP-261020-1529）。400（入力の誤り）はここに入れず
 * {@link filterError} で絞り込み欄の近くに出す。5xx のトーストは useApi が一元的に出すので、ページでは出さない。
 */
const loadError = ref<unknown>(null)
/** 絞り込み条件の誤り（開始日＞終了日、API の 400）。絞り込み欄の近くに表示する。 */
const filterError = ref<string | null>(null)
const page = ref(0)

const eventCategory = ref<EventCategory | undefined>(undefined)
/** 日付欄の値（`<input type="date">` の yyyy-MM-dd。空文字は未指定）。 */
const dateFrom = ref('')
const dateTo = ref('')

const categoryOptions = computed<{ label: string; value: EventCategory | undefined }[]>(() => [
  { label: t('auditLog.categoryOption.all'), value: undefined },
  { label: t('auditLog.categoryOption.AUTH'), value: 'AUTH' },
  { label: t('auditLog.categoryOption.MEMBER'), value: 'MEMBER' },
  { label: t('auditLog.categoryOption.CONTENT'), value: 'CONTENT' },
  { label: t('auditLog.categoryOption.ADMIN'), value: 'ADMIN' },
  { label: t('auditLog.categoryOption.SYSTEM'), value: 'SYSTEM' },
])

/**
 * 画面の絞り込み条件を API のクエリへ変換する。
 *
 * `GET /api/v1/admin/audit-logs` の `from` / `to` は ISO 8601 の日時（F10.3。BE は
 * `@DateTimeFormat(iso = DATE_TIME) LocalDateTime` で受け、アプリ層の基準ゾーン JST の壁時計として扱う）。
 * 日付欄の yyyy-MM-dd をそのまま送るとパースできず 400 になるため、開始日はその日の 00:00:00、
 * 終了日はその日の 23:59:59（`created_at` は秒精度の DATETIME）として、両端の日を含めて送る。
 */
function buildParams(): AuditLogParams {
  return {
    eventCategory: eventCategory.value,
    from: dateFrom.value ? `${dateFrom.value}T00:00:00` : undefined,
    to: dateTo.value ? `${dateTo.value}T23:59:59` : undefined,
    page: page.value,
    size: PAGE_SIZE,
  }
}

async function loadLogs() {
  if (dateFrom.value && dateTo.value && dateFrom.value > dateTo.value) {
    filterError.value = t('auditLog.filter.invalidRange')
    return
  }
  loading.value = true
  loadError.value = null
  filterError.value = null
  try {
    const res = await auditLogApi.listAll(buildParams())
    logs.value = res.data
    totalRecords.value = res.meta.total
  } catch (error) {
    logs.value = []
    totalRecords.value = 0
    if (getLoadErrorHttpStatus(error) === 400) filterError.value = t('auditLog.filter.invalidInput')
    else loadError.value = error
  } finally {
    loading.value = false
  }
}

function onPage(event: { page: number }) {
  page.value = event.page
  loadLogs()
}

function applyFilter() {
  page.value = 0
  loadLogs()
}

onMounted(loadLogs)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <PageHeader :title="t('auditLog.title')" />

    <div data-testid="audit-log-filter" class="mb-4">
      <div class="flex flex-wrap items-end gap-3">
        <div>
          <label for="audit-log-filter-category" class="mb-1 block text-xs font-medium">{{ t('auditLog.filter.category') }}</label>
          <Select
            v-model="eventCategory"
            input-id="audit-log-filter-category"
            :options="categoryOptions"
            option-label="label"
            option-value="value"
            class="w-40"
          />
        </div>
        <div>
          <label for="audit-log-filter-from" class="mb-1 block text-xs font-medium">{{ t('auditLog.filter.from') }}</label>
          <InputText
            id="audit-log-filter-from"
            v-model="dateFrom"
            type="date"
            class="w-40"
            data-testid="audit-log-filter-from"
            :invalid="filterError !== null"
          />
        </div>
        <div>
          <label for="audit-log-filter-to" class="mb-1 block text-xs font-medium">{{ t('auditLog.filter.to') }}</label>
          <InputText
            id="audit-log-filter-to"
            v-model="dateTo"
            type="date"
            class="w-40"
            data-testid="audit-log-filter-to"
            :invalid="filterError !== null"
          />
        </div>
        <Button
          :label="t('auditLog.filter.apply')"
          icon="pi pi-filter"
          size="small"
          data-testid="audit-log-filter-apply"
          @click="applyFilter"
        />
      </div>
      <p
        v-if="filterError"
        role="alert"
        data-testid="audit-log-filter-error"
        class="mt-2 text-sm text-red-600 dark:text-red-400"
      >
        {{ filterError }}
      </p>
    </div>

    <DashboardErrorState
      v-if="loadError"
      :error="loadError"
      testid="audit-log-load-error"
      @retry="loadLogs"
    />
    <DataTable
      v-else-if="!filterError"
      :value="logs"
      :loading="loading"
      :lazy="true"
      :paginator="true"
      :rows="PAGE_SIZE"
      :total-records="totalRecords"
      :first="page * PAGE_SIZE"
      data-key="id"
      striped-rows
      @page="onPage"
    >
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ t('auditLog.empty') }}</div>
      </template>
      <Column :header="t('auditLog.column.datetime')" style="width: 160px">
        <template #body="{ data }">
          <span class="text-sm">{{ formatDateTime(data.createdAt) }}</span>
        </template>
      </Column>
      <Column field="userName" :header="t('auditLog.column.user')" />
      <Column :header="t('auditLog.column.category')">
        <template #body="{ data }">
          <Badge :value="data.eventCategory" severity="secondary" />
        </template>
      </Column>
      <Column :header="t('auditLog.column.event')"><template #body="{ data }"><NuxtLink v-if="waiverOperationId(data.eventType, data.metadata) && isRouteAvailable(`/system-admin/waiver-audit/${encodeURIComponent(waiverOperationId(data.eventType, data.metadata) ?? '')}`)" :to="`/system-admin/waiver-audit/${encodeURIComponent(waiverOperationId(data.eventType, data.metadata) ?? '')}`">{{ data.eventType }}</NuxtLink><span v-else>{{ data.eventType }}</span></template></Column>
      <Column field="ipAddress" :header="t('auditLog.column.ipAddress')" />
      <Column :header="t('auditLog.column.target')">
        <template #body="{ data }">
          {{ data.targetUserName ?? '-' }}
        </template>
      </Column>
    </DataTable>
  </div>
</template>
