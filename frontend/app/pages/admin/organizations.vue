<script setup lang="ts">
import type { OrganizationEntity } from '~/types/system-admin'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const { formatDate } = useDatetime()
const systemAdminApi = useSystemAdminApi()
const { success, error: showError } = useNotification()

const organizations = ref<OrganizationEntity[]>([])
const loading = ref(true)
const totalRecords = ref(0)
const page = ref(0)

async function load() {
  loading.value = true
  try {
    const res = await systemAdminApi.getDashboardOrganizations({ page: page.value, size: 20 })
    const data = res.data
    organizations.value = data.content ?? (data as unknown as OrganizationEntity[])
    totalRecords.value = data.totalElements ?? organizations.value.length
  } catch {
    showError(t('admin_platform.organizations.load_failed'))
  } finally {
    loading.value = false
  }
}

async function freeze(id: number) {
  try {
    await systemAdminApi.freezeOrganization(id)
    success(t('admin_platform.organizations.frozen'))
    await load()
  } catch {
    showError(t('admin_platform.organizations.freeze_failed'))
  }
}

async function unfreeze(id: number) {
  try {
    await systemAdminApi.unfreezeOrganization(id)
    success(t('admin_platform.organizations.unfrozen'))
    await load()
  } catch {
    showError(t('admin_platform.organizations.unfreeze_failed'))
  }
}

function orgTypeName(type: string) {
  switch (type) {
    case 'SCHOOL':
      return t('admin_platform.organizations.type_school')
    case 'COMPANY':
      return t('admin_platform.organizations.type_company')
    case 'NPO':
      return 'NPO'
    case 'COMMUNITY':
      return t('admin_platform.organizations.type_community')
    case 'GOVERNMENT':
      return t('admin_platform.organizations.type_government')
    case 'OTHER':
      return t('admin_platform.organizations.type_other')
    default:
      return type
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
    <PageHeader :title="$t('admin_platform.organizations.title')" />

    <DataTable
      :value="organizations"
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
        <div class="py-8 text-center text-surface-500">{{ $t('admin_platform.organizations.empty') }}</div>
      </template>
      <Column field="name" :header="$t('admin_platform.organizations.column_name')" />
      <Column :header="$t('admin_platform.organizations.column_type')" style="width: 100px">
        <template #body="{ data }">
          {{ orgTypeName(data.orgType) }}
        </template>
      </Column>
      <Column :header="$t('admin_platform.organizations.column_region')" style="width: 140px">
        <template #body="{ data }">
          {{ data.prefecture }}{{ data.city ? ` ${data.city}` : '' }}
        </template>
      </Column>
      <Column :header="$t('admin_platform.organizations.column_visibility')" style="width: 80px">
        <template #body="{ data }">
          <Tag
            :value="data.visibility === 'PUBLIC' ? $t('admin_platform.organizations.public') : $t('admin_platform.organizations.private')"
            :severity="data.visibility === 'PUBLIC' ? 'success' : 'secondary'"
          />
        </template>
      </Column>
      <Column :header="$t('admin_platform.organizations.column_state')" style="width: 100px">
        <template #body="{ data }">
          <Tag v-if="data.archivedAt" :value="$t('admin_platform.organizations.state_frozen')" severity="danger" />
          <Tag v-else-if="data.deletedAt" :value="$t('admin_platform.organizations.state_deleted')" severity="secondary" />
          <Tag v-else :value="$t('admin_platform.organizations.state_active')" severity="success" />
        </template>
      </Column>
      <Column :header="$t('admin_platform.organizations.column_created_at')" style="width: 140px">
        <template #body="{ data }">
          <span class="text-sm">{{ formatDate(data.createdAt) }}</span>
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 160px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button
              v-if="!data.archivedAt"
              :label="$t('admin_platform.organizations.freeze')"
              size="small"
              severity="danger"
              @click="freeze(data.id)"
            />
            <Button
              v-else
              :label="$t('admin_platform.organizations.unfreeze')"
              size="small"
              severity="success"
              @click="unfreeze(data.id)"
            />
          </div>
        </template>
      </Column>
    </DataTable>
  </div>
</template>
