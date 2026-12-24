<script setup lang="ts">
import type { AdminDashboardSummary } from '~/composables/useAdminDashboardApi'
import { adminScopePageKey } from '~/composables/useAdminScopePageKey'

// スコープ種別＋ID の組ごとにページを作り直す（他の /admin/* 画面と同じ）
definePageMeta({ middleware: ['auth', 'admin-scope-query'], key: adminScopePageKey })

const { t } = useI18n()
const adminApi = useAdminDashboardApi()
const notification = useNotification()
const { moduleName } = useModuleCatalogI18n()
const { findMyAffiliation } = useMyAffiliationLookup()
// 通報管理（先行リリースの範囲外）は、閉鎖中・閉鎖状態が未取得のときはタブごと出さない（A4-2）
const { isRouteAvailable } = useRouteAvailability()
const canOpenReports = computed(() => isRouteAvailable('/admin/reports'))

/** 集計の表示順。表示名は admin_scope.dashboard.summary.<キー>。 */
const SUMMARY_KEYS = ['totalMembers', 'activeMembers', 'pendingFeedbacks', 'openReports', 'upcomingSchedules'] as const

type ModuleItem = Awaited<ReturnType<typeof adminApi.listModules>>[number]

const dashboard = ref<AdminDashboardSummary | null>(null)
const modules = ref<ModuleItem[]>([])
const dashboardError = shallowRef<unknown>(null)
const modulesError = shallowRef<unknown>(null)
// モジュールの切替は BE が ADMIN 限定（DEPUTY_ADMIN は 403）
const canToggleModules = ref(false)
const loading = ref(false)
const activeTab = ref('0')

// 応答に無い項目（閉鎖中の openReports）はカードごと出さない
const summaryItems = computed(() =>
  SUMMARY_KEYS.flatMap((key) => {
    const value = dashboard.value?.[key]
    return value === undefined || value === null ? [] : [{ key, value }]
  }),
)

const scopeStore = useScopeStore()
const scopeType = computed(() => scopeStore.current?.type ?? 'team')
const scopeId = computed(() => scopeStore.current?.id ?? '')
// チーム／組織スコープのみが対象。個人スコープでは scopeId が確定せず API を呼べないため、
// 読み込み中のまま固まらないよう対象外の案内を出す（CMP-261123-2129）。
const isPersonalScope = computed(() => scopeStore.current?.type === 'personal' || !scopeId.value)

// 入口ガード: 対象スコープの ADMIN / DEPUTY_ADMIN（BE の checkAdminOrAbove と同じ。CMP-261121-2127）。
const { ready } = useAdminScopeGuard('DEPUTY_ADMIN')

/** 最後に始めた読み込みの通し番号。スコープ切替後に届いた古い応答は反映しない。 */
let latestLoad = 0

async function loadData() {
  const request = ++latestLoad
  if (!ready.value || !scopeId.value) return
  const type = scopeType.value as 'team' | 'organization'
  const id = scopeId.value
  loading.value = true
  dashboard.value = null
  modules.value = []
  dashboardError.value = null
  modulesError.value = null
  canToggleModules.value = false
  // ロールの確認は表示を待たせない（確認できるまでスイッチは操作できない）
  void resolveToggleRole(request, type, id)
  // 集計とモジュール一覧は、片方が失敗してももう片方を表示する
  const [summary, list] = await Promise.allSettled([
    adminApi.getDashboard(type, id),
    adminApi.listModules(type, id),
  ])
  if (request !== latestLoad) return
  if (summary.status === 'fulfilled') dashboard.value = summary.value
  else {
    dashboardError.value = summary.reason
    notification.error(t('admin_scope.dashboard.summary_load_failed'))
  }
  if (list.status === 'fulfilled') modules.value = list.value
  else {
    modulesError.value = list.reason
    notification.error(t('admin_scope.dashboard.modules_load_failed'))
  }
  loading.value = false
}

/** 対象スコープの ADMIN のときだけ切り替えを許す。ロールを確認できなければ切り替えさせない。 */
async function resolveToggleRole(request: number, type: 'team' | 'organization', id: string) {
  try {
    const affiliation = await findMyAffiliation(type, id)
    if (request === latestLoad) canToggleModules.value = affiliation?.role === 'ADMIN'
  } catch (error) {
    if (request !== latestLoad) return
    console.error('[admin/dashboard] 所属一覧の取得に失敗しました', error)
    notification.error(t('adminConsole.error.fetchFailedTitle'))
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
            <DashboardErrorState
              v-if="dashboardError"
              testid="dashboard-summary-error"
              :error="dashboardError"
              :title="$t('admin_scope.dashboard.summary_load_failed')"
              @retry="loadData"
            />
            <div v-else-if="summaryItems.length" class="grid gap-4 md:grid-cols-3">
              <Card v-for="item in summaryItems" :key="item.key">
                <template #content>
                  <div :data-testid="`dashboard-summary-${item.key}`">
                    <p class="text-sm text-surface-500">{{ $t(`admin_scope.dashboard.summary.${item.key}`) }}</p>
                    <p class="text-2xl font-bold text-primary">{{ item.value }}</p>
                  </div>
                </template>
              </Card>
            </div>
            <div v-else class="py-8 text-center text-surface-500">{{ $t('admin_scope.dashboard.no_data') }}</div>
          </TabPanel>
          <TabPanel value="1">
            <DashboardErrorState
              v-if="modulesError"
              testid="dashboard-modules-error"
              :error="modulesError"
              :title="$t('admin_scope.dashboard.modules_load_failed')"
              @retry="loadData"
            />
            <div v-else class="space-y-3">
              <p v-if="!canToggleModules" class="text-sm text-surface-500">{{ $t('admin_scope.dashboard.module_toggle_admin_only') }}</p>
              <div
                v-for="mod in modules"
                :key="mod.moduleId"
                class="flex items-center justify-between rounded-xl border border-surface-200 bg-white p-4 dark:border-surface-700 dark:bg-surface-800"
              >
                <p :data-testid="`dashboard-module-${mod.moduleId}`" class="font-medium">
                  {{ moduleName({ slug: mod.moduleSlug, name: mod.name }) }}
                </p>
                <ToggleSwitch
                  :model-value="mod.enabled"
                  :disabled="!canToggleModules"
                  :aria-label="moduleName({ slug: mod.moduleSlug, name: mod.name })"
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
