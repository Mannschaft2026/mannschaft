<script setup lang="ts">
definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const adminApi = useAdminDashboardApi()
const notification = useNotification()
// 通報管理（先行リリースの範囲外）は、閉鎖中・閉鎖状態が未取得のときはタブごと出さない（A4-2）
const { isRouteAvailable } = useRouteAvailability()
const canOpenReports = computed(() => isRouteAvailable('/admin/reports'))

const dashboard = ref<Record<string, unknown> | null>(null)
const modules = ref<{ moduleId: string; name: string; enabled: boolean }[]>([])
const loading = ref(false)
const activeTab = ref('0')

const scopeStore = useScopeStore()
const scopeType = computed(() => scopeStore.current?.type ?? 'team')
const scopeId = computed(() => scopeStore.current?.id ?? '')
// チーム／組織スコープのみが対象。個人スコープでは scopeId が確定せず API を呼べないため、
// 読み込み中のまま固まらないよう対象外の案内を出す（CMP-261123-2129）。
const isPersonalScope = computed(() => scopeStore.current?.type === 'personal' || !scopeId.value)

// 入口ガード: 対象スコープの ADMIN / DEPUTY_ADMIN（BE の checkAdminOrAbove と同じ。CMP-261121-2127）。
const { ready } = useAdminScopeGuard('DEPUTY_ADMIN')

async function loadData() {
  if (!ready.value || !scopeId.value) return
  loading.value = true
  try {
    const [dashData, modsData] = await Promise.all([
      adminApi.getDashboard(scopeType.value as 'team' | 'organization', scopeId.value),
      adminApi.listModules(scopeType.value as 'team' | 'organization', scopeId.value),
    ])
    dashboard.value = dashData
    modules.value = modsData
  } catch {
    notification.error(t('admin_scope.dashboard.load_failed'))
  } finally {
    loading.value = false
  }
}

async function toggleModule(moduleId: string, enabled: boolean) {
  try {
    await adminApi.toggleModule(
      scopeType.value as 'team' | 'organization',
      scopeId.value,
      moduleId,
      enabled,
    )
    const mod = modules.value.find((m) => m.moduleId === moduleId)
    if (mod) mod.enabled = enabled
    notification.success(t(enabled ? 'admin_scope.dashboard.module_enabled' : 'admin_scope.dashboard.module_disabled'))
  } catch {
    notification.error(t('admin_scope.dashboard.module_toggle_failed'))
  }
}

whenAdminGuardReady(ready, loadData)
watch([scopeType, scopeId], loadData)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <PageHeader :title="$t('admin_scope.dashboard.title')" />

    <!-- 入口ガードの判定が通るまで本文を出さない（権限なしで admin API に届かせない） -->
    <template v-if="!ready" />

    <PersonalScopeUnsupportedNotice v-else-if="isPersonalScope" />

    <PageLoading v-else-if="loading" />

    <template v-else>
      <Tabs v-model:value="activeTab">
        <TabList>
          <Tab value="0">{{ $t('admin_scope.dashboard.tab_overview') }}</Tab>
          <Tab value="1">{{ $t('admin_scope.dashboard.tab_modules') }}</Tab>
          <Tab v-if="canOpenReports" value="2">{{ $t('admin_scope.dashboard.tab_reports') }}</Tab>
        </TabList>
        <TabPanels>
          <TabPanel value="0">
            <div v-if="dashboard" class="grid gap-4 md:grid-cols-4">
              <Card v-for="(value, key) in dashboard" :key="String(key)">
                <template #content>
                  <p class="text-sm text-surface-500">{{ key }}</p>
                  <p class="text-2xl font-bold text-primary">{{ value }}</p>
                </template>
              </Card>
            </div>
            <div v-else class="py-8 text-center text-surface-500">{{ $t('admin_scope.dashboard.no_data') }}</div>
          </TabPanel>
          <TabPanel value="1">
            <div class="space-y-3">
              <div
                v-for="mod in modules"
                :key="mod.moduleId"
                class="flex items-center justify-between rounded-xl border border-surface-200 bg-white p-4 dark:border-surface-700 dark:bg-surface-800"
              >
                <div>
                  <p class="font-medium">{{ mod.name }}</p>
                  <p class="text-xs text-surface-500">{{ mod.moduleId }}</p>
                </div>
                <ToggleSwitch
                  :model-value="mod.enabled"
                  @update:model-value="(v: boolean) => toggleModule(mod.moduleId, v)"
                />
              </div>
            </div>
          </TabPanel>
          <TabPanel v-if="canOpenReports" value="2">
            <NuxtLink to="/admin/reports">
              <Button :label="$t('admin_scope.dashboard.to_reports')" icon="pi pi-external-link" />
            </NuxtLink>
          </TabPanel>
        </TabPanels>
      </Tabs>
    </template>
  </div>
</template>
