<script setup lang="ts">
import PlatformPersonReportAdmin from '~/components/person-report/PlatformPersonReportAdmin.vue'
definePageMeta({ middleware: ['auth', 'system-admin'] })

// `?status=` を絞り込みの初期値にする（旧 /admin/moderation からの転送は status=PENDING）。不正値は全件。
const route = useRoute()
const extendedScopeOpen = useExtendedScopeOpen()
const reportTab = ref<'content' | 'person'>('content')
watch(extendedScopeOpen, open => { if (!open) reportTab.value = 'content' })

const {
  reports,
  stats,
  loading,
  totalRecords,
  page,
  selectedReport,
  showDetailDialog,
  notes,
  notesError,
  notesLoading,
  retryNotes,
  acting,
  newNote,
  showResolveDialog,
  resolveForm,
  showEscalateDialog,
  escalateForm,
  openDetail,
  addNote,
  review,
  openResolve,
  dismiss,
  openEscalate,
  escalate,
  reopen,
  hideContent,
  unhideContent,
  restoreContent,
  statusSeverity,
  statusFilter,
  statusOptions,
  onStatusFilterChange,
  onPage,
  applyStatusQuery,
  resolve,
} = useAdminReports({ initialStatus: route.query.status })

// 同一ページ内でクエリだけが変わった場合（例: 転送後の再訪）も絞り込みへ反映する。
watch(
  () => route.query.status,
  (v) => applyStatusQuery(v),
)
const { formatDateTime } = useDatetime()
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <PageHeader :title="$t('admin_report.title')" class="mb-4" />

    <Tabs v-model:value="reportTab">
      <TabList>
        <Tab value="content" data-testid="admin-report-content-tab">{{ $t('adminConsole.personReports.contentTab') }}</Tab>
        <Tab v-if="extendedScopeOpen" value="person" data-testid="admin-report-person-tab">{{ $t('adminConsole.personReports.personTab') }}</Tab>
      </TabList>
      <TabPanels>
        <TabPanel value="person"><PlatformPersonReportAdmin v-if="reportTab === 'person' && extendedScopeOpen" /></TabPanel>
        <TabPanel value="content">
    <div class="mb-4">
      <Select
        v-model="statusFilter"
        :options="statusOptions"
        option-value="value"
        :option-label="(o: { labelKey: string }) => $t(o.labelKey)"
        :placeholder="$t('admin_report.filter.placeholder')"
        show-clear
        class="w-56"
        data-testid="admin-report-status-filter"
        @change="onStatusFilterChange"
      />
    </div>

    <AdminReportStatsCards v-if="stats" :stats="stats" />

    <DataTable
      :value="reports"
      :loading="loading"
      :lazy="true"
      :paginator="true"
      :rows="20"
      :total-records="totalRecords"
      :first="page * 20"
      data-key="id"
      striped-rows
      @page="onPage"
    >
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ $t('admin_report.empty') }}</div>
      </template>
      <Column header="ID" style="width: 60px">
        <template #body="{ data }">
          <span class="text-xs text-surface-500">#{{ data.id }}</span>
        </template>
      </Column>
      <Column :header="$t('admin_report.table.status')" style="width: 120px">
        <template #body="{ data }">
          <Tag :value="data.status" :severity="statusSeverity(data.status)" />
        </template>
      </Column>
      <Column field="targetType" :header="$t('admin_report.table.target_type')" style="width: 100px" />
      <Column field="reason" :header="$t('admin_report.table.reason')" />
      <Column :header="$t('admin_report.table.reported_at')" style="width: 140px">
        <template #body="{ data }">
          <span class="text-sm">{{ data.createdAt ? formatDateTime(data.createdAt) : '-' }}</span>
        </template>
      </Column>
      <Column :header="$t('admin_report.table.actions')" style="width: 300px">
        <template #body="{ data }">
          <div class="flex flex-wrap gap-1">
            <Button
              v-if="data.status === 'PENDING'"
              :label="$t('admin_report.actions.review')"
              size="small"
              :disabled="acting"
              @click="review(data.id)"
            />
            <Button
              v-if="data.status === 'REVIEWING'"
              :label="$t('admin_report.actions.resolve')"
              size="small"
              severity="success"
              @click="openResolve(data)"
            />
            <Button
              v-if="data.status === 'REVIEWING'"
              :label="$t('admin_report.actions.dismiss')"
              size="small"
              severity="secondary"
              :disabled="acting"
              @click="dismiss(data.id)"
            />
            <Button
              v-if="data.status === 'REVIEWING'"
              :label="$t('admin_report.actions.escalate')"
              size="small"
              severity="warn"
              @click="openEscalate(data)"
            />
            <Button
              v-if="data.status === 'RESOLVED' || data.status === 'DISMISSED'"
              :label="$t('admin_report.actions.reopen')"
              size="small"
              severity="info"
              :disabled="acting"
              @click="reopen(data.id)"
            />
            <Button icon="pi pi-eye" size="small" severity="info" text @click="openDetail(data)" />
          </div>
        </template>
      </Column>
    </DataTable>

    <AdminReportDetailDialog
      v-model:visible="showDetailDialog"
      v-model:new-note="newNote"
      :report="selectedReport"
      :notes="notes"
      :notes-error="notesError"
      :notes-loading="notesLoading"
      :busy="acting"
      :status-severity="statusSeverity"
      @add-note="addNote"
      @hide-content="hideContent"
      @unhide-content="unhideContent"
      @retry-notes="retryNotes"
      @restore-content="restoreContent"
    />

    <AdminReportResolveDialog
      v-model:visible="showResolveDialog"
      v-model:form="resolveForm"
      @resolve="resolve"
    />

    <AdminReportEscalateDialog
      v-model:visible="showEscalateDialog"
      v-model:form="escalateForm"
      @escalate="escalate"
    />
        </TabPanel>
      </TabPanels>
    </Tabs>
  </div>
</template>
