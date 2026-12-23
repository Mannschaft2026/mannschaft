<script setup lang="ts">
import type { ModuleResponse } from '~/types/system-admin'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const systemAdminApi = useSystemAdminApi()
const { success, error: showError } = useNotification()

const modules = ref<ModuleResponse[]>([])
const loading = ref(true)
const selectedModule = ref<ModuleResponse | null>(null)
const showDetailDialog = ref(false)

async function load() {
  loading.value = true
  try {
    const res = await systemAdminApi.getModules()
    modules.value = res.data
  } catch {
    showError(t('admin_platform.modules.load_failed'))
  } finally {
    loading.value = false
  }
}

async function viewDetail(mod: ModuleResponse) {
  try {
    const res = await systemAdminApi.getModule(mod.id)
    selectedModule.value = res.data
    showDetailDialog.value = true
  } catch {
    showError(t('admin_platform.modules.detail_load_failed'))
  }
}

async function updateLevelAvailability(moduleId: number, level: string, isAvailable: boolean) {
  try {
    await systemAdminApi.updateModuleLevelAvailability(moduleId, { level, isAvailable })
    success(t('admin_platform.modules.level_updated'))
    if (selectedModule.value) {
      const la = selectedModule.value.levelAvailability.find((l) => l.level === level)
      if (la) la.isAvailable = isAvailable
    }
  } catch {
    showError(t('admin_platform.modules.update_failed'))
  }
}

async function togglePaidPlan(mod: ModuleResponse, value: boolean) {
  const previous = mod.requiresPaidPlan
  mod.requiresPaidPlan = value // 楽観更新
  try {
    await systemAdminApi.updateModulePaidPlan(mod.id, { requiresPaidPlan: value })
    success(value ? t('admin_platform.modules.paid_required') : t('admin_platform.modules.paid_not_required'))
  } catch {
    mod.requiresPaidPlan = previous // 失敗時は元に戻す
    showError(t('admin_platform.modules.paid_update_failed'))
  }
}

async function toggleActive(mod: ModuleResponse, value: boolean) {
  const previous = mod.isActive
  mod.isActive = value // 楽観更新
  try {
    await systemAdminApi.updateModuleActive(mod.id, { isActive: value })
    success(value ? t('admin_platform.modules.enabled') : t('admin_platform.modules.disabled'))
  } catch {
    mod.isActive = previous // 失敗時は元に戻す
    showError(t('admin_platform.modules.state_update_failed'))
  }
}

onMounted(load)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <PageHeader :title="$t('admin_platform.modules.title')" />

    <PageLoading v-if="loading" />

    <DataTable v-else :value="modules" striped-rows data-key="id">
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ $t('admin_platform.modules.empty') }}</div>
      </template>
      <Column field="name" :header="$t('admin_platform.modules.name')" />
      <Column field="slug" :header="$t('admin_platform.modules.slug')" />
      <Column field="moduleType" :header="$t('admin_platform.modules.column_type')" style="width: 100px" />
      <Column :header="$t('admin_platform.modules.column_number')" style="width: 80px">
        <template #body="{ data }">
          {{ data.moduleNumber }}
        </template>
      </Column>
      <Column :header="$t('admin_platform.modules.column_paid_plan')" style="width: 120px">
        <template #body="{ data }">
          <div class="flex items-center gap-2">
            <ToggleSwitch
              :model-value="data.requiresPaidPlan"
              @update:model-value="(v: boolean) => togglePaidPlan(data, v)"
            />
            <span class="text-xs text-surface-500">{{ data.requiresPaidPlan ? $t('admin_platform.modules.required') : $t('admin_platform.modules.not_required') }}</span>
          </div>
        </template>
      </Column>
      <Column :header="$t('admin_platform.modules.column_state')" style="width: 120px">
        <template #body="{ data }">
          <div class="flex items-center gap-2">
            <ToggleSwitch
              :model-value="data.isActive"
              @update:model-value="(v: boolean) => toggleActive(data, v)"
            />
            <span class="text-xs text-surface-500">{{ data.isActive ? $t('admin_platform.modules.active') : $t('admin_platform.modules.inactive') }}</span>
          </div>
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 100px">
        <template #body="{ data }">
          <Button :label="$t('admin_platform.modules.detail')" size="small" severity="info" text @click="viewDetail(data)" />
        </template>
      </Column>
    </DataTable>

    <Dialog
      v-model:visible="showDetailDialog"
      :header="$t('admin_platform.modules.detail_title')"
      :style="{ width: '600px' }"
      modal
    >
      <div v-if="selectedModule" class="flex flex-col gap-4">
        <div class="grid grid-cols-2 gap-3">
          <div>
            <p class="text-xs text-surface-500">{{ $t('admin_platform.modules.name') }}</p>
            <p class="font-medium">{{ selectedModule.name }}</p>
          </div>
          <div>
            <p class="text-xs text-surface-500">{{ $t('admin_platform.modules.slug') }}</p>
            <p class="font-medium">{{ selectedModule.slug }}</p>
          </div>
          <div>
            <p class="text-xs text-surface-500">{{ $t('admin_platform.modules.description') }}</p>
            <p class="text-sm">{{ selectedModule.description || '-' }}</p>
          </div>
          <div>
            <p class="text-xs text-surface-500">{{ $t('admin_platform.modules.trial_days') }}</p>
            <p class="font-medium">{{ $t('admin_platform.modules.trial_days_value', { days: selectedModule.trialDays }) }}</p>
          </div>
        </div>

        <div v-if="selectedModule.levelAvailability?.length">
          <h3 class="mb-2 text-sm font-semibold">{{ $t('admin_platform.modules.level_availability') }}</h3>
          <div class="space-y-2">
            <div
              v-for="la in selectedModule.levelAvailability"
              :key="la.level"
              class="flex items-center justify-between rounded-lg border border-surface-300 p-3"
            >
              <div>
                <span class="font-medium">{{ la.level }}</span>
                <span v-if="la.note" class="ml-2 text-xs text-surface-500">{{ la.note }}</span>
              </div>
              <ToggleSwitch
                :model-value="la.isAvailable"
                @update:model-value="
                  (v: boolean) => updateLevelAvailability(selectedModule!.id, la.level, v)
                "
              />
            </div>
          </div>
        </div>

        <div v-if="selectedModule.recommendations?.length">
          <h3 class="mb-2 text-sm font-semibold">{{ $t('admin_platform.modules.recommendations') }}</h3>
          <div class="flex flex-wrap gap-2">
            <Tag
              v-for="rec in selectedModule.recommendations"
              :key="rec.id"
              :value="rec.name"
              severity="info"
            />
          </div>
        </div>
      </div>
    </Dialog>
  </div>
</template>
