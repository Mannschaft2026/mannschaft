<script setup lang="ts">
import type { UserViolationHistoryResponse } from '~/types/system-admin'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const systemAdminApi = useSystemAdminApi()
const { success, error: showError } = useNotification()
const { formatDateTime } = useDatetime()

const users = ref<Record<string, unknown>[]>([])
const loading = ref(true)
const loadFailed = ref(false)
const totalRecords = ref(0)
const page = ref(0)
const showViolationDialog = ref(false)
const violationHistory = ref<UserViolationHistoryResponse | null>(null)
const selectedUserId = ref<number>(0)

async function load() {
  loading.value = true
  loadFailed.value = false
  try {
    const res = await systemAdminApi.getDashboardUsers({ page: page.value, size: 20 })
    users.value = res.data
    totalRecords.value = res.meta.total
  } catch {
    users.value = []
    totalRecords.value = 0
    loadFailed.value = true
    showError(t('admin_support.users.load_failed'))
  } finally {
    loading.value = false
  }
}

async function viewViolations(userId: number) {
  selectedUserId.value = userId
  try {
    const res = await systemAdminApi.getUserViolations(userId)
    violationHistory.value = res.data
    showViolationDialog.value = true
  } catch {
    showError(t('admin_support.users.violations_load_failed'))
  }
}

async function unflagYabai(userId: number) {
  try {
    await systemAdminApi.unflagYabaiUser(userId)
    success(t('admin_support.users.unflagged'))
    if (violationHistory.value) {
      violationHistory.value.yabai = false
    }
  } catch {
    showError(t('admin_support.users.unflag_failed'))
  }
}

function onPage(event: { page: number }) {
  page.value = event.page
  load()
}

onMounted(load)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <PageHeader :title="$t('admin_support.users.title')" />

    <DashboardErrorState v-if="loadFailed" testid="admin-users-error-state" @retry="load" />
    <DataTable
      v-else
      :value="users"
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
        <div class="py-8 text-center text-surface-500">{{ $t('admin_support.users.empty') }}</div>
      </template>
      <Column header="ID" style="width: 60px">
        <template #body="{ data }">
          <span class="text-xs text-surface-500">#{{ data.id }}</span>
        </template>
      </Column>
      <Column :header="$t('admin_support.users.column_name')">
        <template #body="{ data }">
          {{ data.displayName ?? data.name ?? '-' }}
        </template>
      </Column>
      <Column :header="$t('admin_support.users.column_email')">
        <template #body="{ data }">
          {{ data.email ?? '-' }}
        </template>
      </Column>
      <Column :header="$t('admin_support.users.column_role')" style="width: 100px">
        <template #body="{ data }">
          <Tag v-if="data.role" :value="String(data.role)" severity="info" />
          <span v-else>-</span>
        </template>
      </Column>
      <Column :header="$t('admin_support.users.column_registered_at')" style="width: 140px">
        <template #body="{ data }">
          <span class="text-sm">{{
            data.createdAt ? String(data.createdAt).substring(0, 10) : '-'
          }}</span>
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 140px">
        <template #body="{ data }">
          <Button
            :label="$t('admin_support.users.violation_history')"
            size="small"
            severity="warn"
            text
            @click="viewViolations(Number(data.id))"
          />
        </template>
      </Column>
    </DataTable>

    <!-- 違反履歴ダイアログ -->
    <Dialog
      v-model:visible="showViolationDialog"
      :header="$t('admin_support.users.violation_history')"
      :style="{ width: '600px' }"
      modal
    >
      <div v-if="violationHistory" class="flex flex-col gap-4">
        <div class="grid grid-cols-2 gap-3">
          <Card>
            <template #content>
              <p class="text-xs text-surface-500">{{ $t('admin_support.users.active_warnings') }}</p>
              <p class="text-xl font-bold text-yellow-500">
                {{ violationHistory.activeWarningCount }}
              </p>
            </template>
          </Card>
          <Card>
            <template #content>
              <p class="text-xs text-surface-500">{{ $t('admin_support.users.content_deletions') }}</p>
              <p class="text-xl font-bold text-red-500">
                {{ violationHistory.activeContentDeleteCount }}
              </p>
            </template>
          </Card>
          <Card>
            <template #content>
              <p class="text-xs text-surface-500">{{ $t('admin_support.users.total_violations') }}</p>
              <p class="text-xl font-bold text-primary">
                {{ violationHistory.totalViolationCount }}
              </p>
            </template>
          </Card>
          <Card>
            <template #content>
              <p class="text-xs text-surface-500">{{ $t('admin_support.users.yabai_flag') }}</p>
              <div class="flex items-center gap-2">
                <Tag
                  :value="violationHistory.yabai ? 'ON' : 'OFF'"
                  :severity="violationHistory.yabai ? 'danger' : 'success'"
                />
                <Button
                  v-if="violationHistory.yabai"
                  :label="$t('admin_support.users.unflag')"
                  size="small"
                  severity="success"
                  @click="unflagYabai(selectedUserId)"
                />
              </div>
            </template>
          </Card>
        </div>

        <div v-if="violationHistory.violations.length">
          <h3 class="mb-2 text-sm font-semibold">{{ $t('admin_support.users.violation_list') }}</h3>
          <DataTable :value="violationHistory.violations" striped-rows data-key="id">
            <Column field="violationType" :header="$t('admin_support.users.column_type')" style="width: 120px" />
            <Column field="reason" :header="$t('admin_support.users.column_reason')" />
            <Column :header="$t('admin_support.users.active')" style="width: 80px">
              <template #body="{ data }">
                <Tag
                  :value="data.isActive ? $t('admin_support.users.active') : $t('admin_support.users.inactive')"
                  :severity="data.isActive ? 'danger' : 'secondary'"
                />
              </template>
            </Column>
            <Column :header="$t('admin_support.users.column_occurred_at')" style="width: 140px">
              <template #body="{ data }">
                <span class="text-sm">{{ formatDateTime(data.createdAt) }}</span>
              </template>
            </Column>
          </DataTable>
        </div>
        <p v-else class="text-center text-surface-400">{{ $t('admin_support.users.no_violations') }}</p>
      </div>
    </Dialog>
  </div>
</template>
