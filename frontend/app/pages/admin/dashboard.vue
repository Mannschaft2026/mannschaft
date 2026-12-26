<script setup lang="ts">
import type { AdminDashboardSummary, ModuleCatalogItem } from '~/composables/useAdminDashboardApi'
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

const dashboard = ref<AdminDashboardSummary | null>(null)
// 切り替えられるのは選択式の機能だけなので、常時有効を含むモジュール一覧ではなく機能カタログを読む
const modules = ref<ModuleCatalogItem[]>([])
const planLimit = ref(0)
const enabledCount = ref(0)
const hasPaidPlan = ref(false)
/** 切替の応答待ちの機能 ID と、切り替え先の状態。 */
const toggling = ref(new Map<number, boolean>())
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
  toggling.value = new Map()
  dashboardError.value = null
  modulesError.value = null
  canToggleModules.value = false
  // ロールの確認は表示を待たせない（確認できるまでスイッチは操作できない）
  void resolveToggleRole(request, type, id)
  // 集計とモジュール一覧は、片方が失敗してももう片方を表示する
  const [summary, catalog] = await Promise.allSettled([
    adminApi.getDashboard(type, id),
    adminApi.getModuleCatalog(type, id),
  ])
  if (request !== latestLoad) return
  if (summary.status === 'fulfilled') dashboard.value = summary.value
  else {
    dashboardError.value = summary.reason
    notification.error(t('admin_scope.dashboard.summary_load_failed'))
  }
  if (catalog.status === 'fulfilled') {
    modules.value = catalog.value.modules ?? []
    planLimit.value = catalog.value.planLimit ?? 0
    enabledCount.value = catalog.value.enabledCount ?? 0
    hasPaidPlan.value = catalog.value.hasPaidPlan ?? false
  }
  else {
    modulesError.value = catalog.reason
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

function disabledReason(item: ModuleCatalogItem) {
  return moduleDisabledReason(item, {
    hasPaidPlan: hasPaidPlan.value,
    enabledCount: enabledCount.value,
    planLimit: planLimit.value,
  })
}

function isToggleDisabled(item: ModuleCatalogItem): boolean {
  return !canToggleModules.value || disabledReason(item) !== null || toggling.value.has(item.moduleId!)
}

/** 機能ごとの切り替えられない理由（ModuleSettingsPanel と同じ文言）。 */
function badgeLabel(item: ModuleCatalogItem): string | null {
  switch (disabledReason(item)) {
    case 'level':
      return t('module_settings.badge.level_unavailable')
    case 'paid':
      return t('module_settings.badge.paid_plan')
    case 'limit':
      return t('module_settings.badge.limit_reached', { limit: planLimit.value })
    default:
      return null
  }
}

async function toggleModule(item: ModuleCatalogItem, enabled: boolean) {
  const id = item.moduleId
  if (id == null || isToggleDisabled(item)) return
  const request = latestLoad
  // ToggleSwitch は押した時点で内部の値を反転する。応答待ちの間は model-value も切り替え先に合わせ、失敗で取り消すと元へ戻る
  toggling.value.set(id, enabled)
  try {
    await adminApi.toggleModule(scopeType.value as 'team' | 'organization', scopeId.value, String(id), enabled)
    // 切替中に読み直した場合、有効数は読み直した値が正
    if (request === latestLoad && item.isEnabled !== enabled) {
      item.isEnabled = enabled
      enabledCount.value += enabled ? 1 : -1
    }
    notification.success(t(enabled ? 'admin_scope.dashboard.module_enabled' : 'admin_scope.dashboard.module_disabled'))
  } catch {
    notification.error(t('admin_scope.dashboard.module_toggle_failed'))
  } finally {
    if (request === latestLoad) toggling.value.delete(id)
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
                :data-testid="`module-row-${mod.moduleId}`"
                class="flex items-center gap-3 rounded-xl border border-surface-200 bg-white p-4 dark:border-surface-700 dark:bg-surface-800"
              >
                <div class="min-w-0 flex-1">
                  <p :data-testid="`dashboard-module-${mod.moduleId}`" class="break-words font-medium">
                    {{ moduleName(mod) }}
                  </p>
                  <span
                    v-if="badgeLabel(mod)"
                    :data-testid="`module-disabled-badge-${mod.moduleId}`"
                    class="mt-1 inline-block break-words rounded bg-amber-100 px-1.5 py-0.5 text-[11px] font-medium text-amber-700 dark:bg-amber-900/30 dark:text-amber-400"
                  >
                    {{ badgeLabel(mod) }}
                  </span>
                </div>
                <ToggleSwitch
                  class="shrink-0"
                  :model-value="toggling.get(mod.moduleId!) ?? mod.isEnabled"
                  :disabled="isToggleDisabled(mod)"
                  :aria-label="moduleName(mod)"
                  @update:model-value="(v: boolean) => toggleModule(mod, v)"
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
