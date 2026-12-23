<script setup lang="ts">
import type { FeatureFlagResponse } from '~/types/system-admin'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const systemAdminApi = useSystemAdminApi()
const { success, error: showError } = useNotification()
const { formatDateTime } = useDatetime()

const flags = ref<FeatureFlagResponse[]>([])
const loading = ref(true)

async function load() {
  loading.value = true
  try {
    const res = await systemAdminApi.getFeatureFlags()
    flags.value = res.data
  } catch {
    showError(t('admin_platform.feature_flags.load_failed'))
  } finally {
    loading.value = false
  }
}

async function toggle(flag: FeatureFlagResponse) {
  try {
    await systemAdminApi.updateFeatureFlag(flag.flagKey, { isEnabled: !flag.isEnabled })
    flag.isEnabled = !flag.isEnabled
    success(
      t(flag.isEnabled ? 'admin_platform.feature_flags.enabled' : 'admin_platform.feature_flags.disabled', {
        key: flag.flagKey,
      }),
    )
  } catch {
    showError(t('admin_platform.feature_flags.update_failed'))
  }
}

onMounted(load)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <PageHeader :title="$t('admin_platform.feature_flags.title')" />

    <PageLoading v-if="loading" />

    <DataTable v-else :value="flags" striped-rows data-key="id">
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ $t('admin_platform.feature_flags.empty') }}</div>
      </template>
      <Column field="flagKey" :header="$t('admin_platform.feature_flags.column_key')" />
      <Column field="description" :header="$t('admin_platform.feature_flags.column_description')" />
      <Column :header="$t('admin_platform.feature_flags.column_state')" style="width: 120px">
        <template #body="{ data }">
          <Tag
            :value="data.isEnabled ? $t('admin_platform.feature_flags.active') : $t('admin_platform.feature_flags.inactive')"
            :severity="data.isEnabled ? 'success' : 'secondary'"
          />
        </template>
      </Column>
      <Column :header="$t('admin_platform.feature_flags.column_updated_at')" style="width: 160px">
        <template #body="{ data }">
          <span class="text-sm">{{ formatDateTime(data.updatedAt) }}</span>
        </template>
      </Column>
      <Column :header="$t('admin_platform.feature_flags.column_toggle')" style="width: 100px">
        <template #body="{ data }">
          <ToggleSwitch :model-value="data.isEnabled" @update:model-value="() => toggle(data)" />
        </template>
      </Column>
    </DataTable>
  </div>
</template>
