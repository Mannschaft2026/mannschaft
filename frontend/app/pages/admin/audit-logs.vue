<script setup lang="ts">
import { waiverOperationId } from '~/utils/waiverAudit'
import { classifyLoadError } from '~/utils/loadError'
import type { AuditLog, AuditLogParams, EventCategory } from '~/types/audit-log'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const auditLogApi = useAuditLogApi()
const notification = useNotification()
const { formatDateTime } = useDatetime()
const { t } = useI18n()

const logs = ref<AuditLog[]>([])
const totalRecords = ref(0)
const loading = ref(true)
/**
 * 取得失敗（null は失敗なし）。0 件の「ログがありません」と区別して表示するために保持する。
 *
 * かつては catch でトーストを出すだけで `logs` が空配列のまま残り、403（権限不足）が
 * 「ログがありません」と表示されていた（CMP-261020-1529）。
 */
const loadError = ref<unknown>(null)
const page = ref(0)

const filters = ref<AuditLogParams>({
  eventCategory: undefined,
  from: '',
  to: '',
})

const categoryOptions = computed<{ label: string; value: EventCategory | undefined }[]>(() => [
  { label: t('auditLog.categoryOption.all'), value: undefined },
  { label: t('auditLog.categoryOption.AUTH'), value: 'AUTH' },
  { label: t('auditLog.categoryOption.MEMBER'), value: 'MEMBER' },
  { label: t('auditLog.categoryOption.CONTENT'), value: 'CONTENT' },
  { label: t('auditLog.categoryOption.ADMIN'), value: 'ADMIN' },
  { label: t('auditLog.categoryOption.SYSTEM'), value: 'SYSTEM' },
])

async function loadLogs() {
  loading.value = true
  loadError.value = null
  try {
    const res = await auditLogApi.listAll({
      ...filters.value,
      page: page.value,
      size: 30,
    })
    logs.value = res.data
    totalRecords.value = res.meta.total
  } catch (error) {
    logs.value = []
    totalRecords.value = 0
    loadError.value = error
    // 権限不足・機能閉鎖は本文の表示（DashboardErrorState）で伝える。汎用の失敗トーストは重ねない
    const kind = classifyLoadError(error)
    if (kind !== 'forbidden' && kind !== 'featureDisabled') notification.error(t('auditLog.loadFailed'))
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

    <DashboardErrorState
      v-if="loadError"
      :error="loadError"
      testid="audit-log-load-error"
      @retry="loadLogs"
    />
    <template v-else>
      <div class="mb-4 flex flex-wrap items-end gap-3">
        <div>
          <label class="mb-1 block text-xs font-medium">{{ t('auditLog.filter.category') }}</label>
          <Select
            v-model="filters.eventCategory"
            :options="categoryOptions"
            option-label="label"
            option-value="value"
            class="w-40"
          />
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium">{{ t('auditLog.filter.from') }}</label>
          <InputText v-model="filters.from" type="date" class="w-40" />
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium">{{ t('auditLog.filter.to') }}</label>
          <InputText v-model="filters.to" type="date" class="w-40" />
        </div>
        <Button :label="t('auditLog.filter.apply')" icon="pi pi-filter" size="small" @click="applyFilter" />
      </div>

      <DataTable
        :value="logs"
        :loading="loading"
        :lazy="true"
        :paginator="true"
        :rows="30"
        :total-records="totalRecords"
        :first="page * 30"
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
        <Column :header="t('auditLog.column.event')"><template #body="{ data }"><NuxtLink v-if="waiverOperationId(data.eventType, data.metadata)" :to="`/system-admin/waiver-audit/${encodeURIComponent(waiverOperationId(data.eventType, data.metadata) ?? '')}`">{{ data.eventType }}</NuxtLink><span v-else>{{ data.eventType }}</span></template></Column>
        <Column field="ipAddress" :header="t('auditLog.column.ipAddress')" />
        <Column :header="t('auditLog.column.target')">
          <template #body="{ data }">
            {{ data.targetUserName ?? '-' }}
          </template>
        </Column>
      </DataTable>
    </template>
  </div>
</template>
