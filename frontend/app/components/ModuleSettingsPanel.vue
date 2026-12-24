<script setup lang="ts">
import type { ModuleCatalogItem } from '~/composables/useAdminDashboardApi'
import {
  closureStateOfView,
  extendedScopeRejection,
  useExtendedScopeView,
  type ExtendedScopeView,
} from '~/composables/useExtendedScopeView'
import type { ClosureState } from '~/constants/featureGates'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
}>()

const { t } = useI18n()
const { moduleName, moduleDescription } = useModuleCatalogI18n()
const adminApi = useAdminDashboardApi()
const notification = useNotification()
const flagStore = useFeatureFlagStore()
const extendedScopeOpen = useExtendedScopeOpen()
const { refreshClosure, syncClosure } = useExtendedScopeView()

const modules = ref<ModuleCatalogItem[]>([])
const planLimit = ref(0)
const enabledCount = ref(0)
const hasPaidPlan = ref(false)
const loading = ref(false)
const togglingIds = ref<number[]>([])
const showGuide = ref(false)
/** 表示中のカタログの表示版。 */
const view = ref<ExtendedScopeView | null>(null)
let catalogRequestId = 0
/** 取得中の要求を始めたときの開閉。取得していなければ null。 */
let pendingStartedState: ClosureState | null = null
/** 直近の取得に失敗したか。失敗したら古いカタログは出さず、再試行させる。 */
const loadFailed = ref(false)
/** 閉鎖中の文言にするか。BE が返した表示版に従い、無ければ公開フラグ（未取得・失敗は閉鎖側）。 */
const scopeClosed = computed(() =>
  view.value === null ? !extendedScopeOpen.value : view.value === 'CLOSED',
)

async function fetchCatalog(reconcile = true) {
  const requestId = ++catalogRequestId
  const startedState = flagStore.closureState
  pendingStartedState = startedState
  loadFailed.value = false
  loading.value = true
  try {
    const res = await adminApi.getModuleCatalogWithView(props.scopeType, props.scopeId)
    if (requestId !== catalogRequestId) return
    // 公開フラグと食い違う応答は表示しない。取得中に開閉が変わっていれば取り直し、
    // そうでなければ公開フラグを取り直してから 1 回だけ取り直す（2 回目も食い違えば BE の応答に従う）。
    if (isViewMismatched(res.view) && (reconcile || startedState !== flagStore.closureState)) {
      await refreshClosure()
      await nextTick()
      if (requestId === catalogRequestId) await fetchCatalog(false)
      return
    }
    const data = res.data
    view.value = res.view
    modules.value = data.modules ?? []
    planLimit.value = data.planLimit ?? 0
    enabledCount.value = data.enabledCount ?? 0
    hasPaidPlan.value = data.hasPaidPlan ?? false
    // 公開フラグが未取得なら取り直す（食い違えば watcher がカタログを取り直す）。
    if (reconcile) void syncClosure(res.view)
  }
  catch {
    if (requestId !== catalogRequestId) return
    // 開閉が変わった後の古い一覧を残さない（閉鎖対象の再表示・再操作を防ぐ）。
    modules.value = []
    view.value = null
    planLimit.value = 0
    enabledCount.value = 0
    hasPaidPlan.value = false
    loadFailed.value = true
    notification.error(t('module_settings.fetch_error'))
  }
  finally {
    if (requestId === catalogRequestId) {
      loading.value = false
      pendingStartedState = null
    }
  }
}

function isViewMismatched(value: ExtendedScopeView | null): boolean {
  const state = flagStore.closureState
  return value !== null && state !== 'unknown' && closureStateOfView(value) !== state
}

/**
 * トグルを無効化する理由を返す（バッジ表示にも使う）。
 * enabledCount が変わると上限判定も変わるため、computed ではなく関数で都度評価する。
 * 優先順位: レベル制限 → 有料プラン → 上限到達。
 */
function disabledReason(item: ModuleCatalogItem): 'level' | 'paid' | 'limit' | null {
  if (item.levelAvailable === false) return 'level'
  if (item.requiresPaidPlan && !hasPaidPlan.value) return 'paid'
  if (!item.isEnabled && enabledCount.value >= planLimit.value) return 'limit'
  return null
}

function isToggling(item: ModuleCatalogItem): boolean {
  return item.moduleId != null && togglingIds.value.includes(item.moduleId)
}

function isToggleDisabled(item: ModuleCatalogItem): boolean {
  return disabledReason(item) !== null || isToggling(item)
}

function badgeLabel(item: ModuleCatalogItem): string | null {
  switch (disabledReason(item)) {
    case 'level':
      return t('module_settings.badge.level_unavailable')
    case 'paid':
      return scopeClosed.value
        ? t('module_settings.badge.paid_plan_closed')
        : t('module_settings.badge.paid_plan')
    case 'limit':
      return t('module_settings.badge.limit_reached', { limit: planLimit.value })
    default:
      return null
  }
}

/** 業務エラーコードを利用者向けメッセージへ変換する（握り潰さない）。 */
function resolveToggleErrorMessage(err: unknown): string {
  const code = (err as { data?: { error?: { code?: string } } })?.data?.error?.code
  switch (code) {
    case 'FEATURE_GATE_001':
      return t('module_settings.error.feature_closed')
    case 'TMPL_004':
      return scopeClosed.value
        ? t('module_settings.error.paid_required_closed')
        : t('module_settings.error.paid_required')
    case 'TMPL_003':
      return scopeClosed.value
        ? t('module_settings.error.limit_reached_closed')
        : t('module_settings.error.limit_reached')
    case 'TMPL_005':
      return t('module_settings.error.level_unavailable')
    default:
      return t('module_settings.error.generic')
  }
}

async function toggle(item: ModuleCatalogItem, enabled: boolean) {
  const id = item.moduleId
  if (id == null || isToggleDisabled(item)) return
  togglingIds.value.push(id)
  try {
    await adminApi.toggleModule(props.scopeType, props.scopeId, String(id), enabled)
    item.isEnabled = enabled
    enabledCount.value += enabled ? 1 : -1
    notification.success(
      enabled
        ? t('module_settings.toggle_success_on', { name: moduleName(item) })
        : t('module_settings.toggle_success_off', { name: moduleName(item) }),
    )
  }
  catch (err) {
    notification.error(resolveToggleErrorMessage(err))
    // 閉鎖中の拒否は、公開フラグと一覧を取り直して非表示に揃える。
    if (extendedScopeRejection(err)) {
      const requestsBefore = catalogRequestId
      await refreshClosure()
      await nextTick()
      // 開閉の変化を見た watcher が取り直しを始めていれば、重ねて取らない。
      if (catalogRequestId === requestsBefore) await fetchCatalog()
    }
  }
  finally {
    togglingIds.value = togglingIds.value.filter((tid) => tid !== id)
  }
}

// 画面の他の操作で開閉の変化が分かったら、このカタログも取り直す。
watch(
  () => flagStore.closureState,
  (state) => {
    if (state === 'unknown') return
    // 取得中に開閉が変わった（未取得からの確定を含む）ら、その応答は捨てて取り直す。
    const changedWhilePending = pendingStartedState !== null && pendingStartedState !== state
    if (changedWhilePending || (pendingStartedState === null && isViewMismatched(view.value))) {
      void fetchCatalog()
    }
  },
)

onMounted(() => fetchCatalog())
</script>

<template>
  <div>
    <div class="mb-4 flex items-center justify-between">
      <p class="text-sm text-gray-500">
        {{ t('module_settings.enabled_count', { count: enabledCount, limit: planLimit }) }}
      </p>
      <div class="flex items-center gap-1">
        <Button
          icon="pi pi-question-circle"
          :label="t('module_settings_guide.help_button')"
          text
          size="small"
          @click="showGuide = true"
        />
        <Button
          icon="pi pi-refresh"
          text
          rounded
          size="small"
          :loading="loading"
          @click="fetchCatalog()"
        />
      </div>
    </div>

    <div v-if="loading" class="flex justify-center py-10">
      <LoadingBounce />
    </div>

    <DashboardErrorState
      v-else-if="loadFailed"
      :message="t('module_settings.fetch_error')"
      @retry="fetchCatalog()"
    />

    <div
      v-else-if="modules.length === 0"
      class="rounded-lg border border-dashed border-gray-300 py-10 text-center text-sm text-gray-500"
    >
      <i class="pi pi-box mb-2 block text-2xl" />
      <p class="font-medium">{{ t('module_settings.empty') }}</p>
    </div>

    <div v-else class="grid grid-cols-1 gap-2 sm:grid-cols-2">
      <div
        v-for="item in modules"
        :key="item.moduleId"
        class="flex items-start justify-between rounded-xl border p-4 transition-colors"
        :class="
          item.isEnabled
            ? 'border-primary-200 bg-primary-50/40 dark:border-primary-800 dark:bg-primary-950/30'
            : 'border-surface-200 bg-surface-0 dark:border-surface-600 dark:bg-surface-800'
        "
      >
        <div class="flex min-w-0 items-start gap-3">
          <div
            class="flex size-9 shrink-0 items-center justify-center rounded-lg"
            :class="
              item.isEnabled
                ? 'bg-primary-100 text-primary dark:bg-primary-900'
                : 'bg-surface-100 text-surface-400 dark:bg-surface-700'
            "
          >
            <i class="pi pi-th-large text-base" />
          </div>
          <div class="min-w-0">
            <p class="font-medium leading-tight">{{ moduleName(item) }}</p>
            <p v-if="moduleDescription(item)" class="mt-0.5 text-xs text-gray-400">
              {{ moduleDescription(item) }}
            </p>
            <span
              v-if="badgeLabel(item)"
              class="mt-1 inline-block rounded bg-amber-100 px-1.5 py-0.5 text-[11px] font-medium text-amber-700 dark:bg-amber-900/30 dark:text-amber-400"
            >
              {{ badgeLabel(item) }}
            </span>
          </div>
        </div>
        <ToggleSwitch
          :model-value="item.isEnabled"
          :disabled="isToggleDisabled(item)"
          class="ml-3 shrink-0"
          @update:model-value="(v: boolean) => toggle(item, v)"
        />
      </div>
    </div>

    <FeatureDisplaySettingsPanel :key="scopeType + scopeId" :scope-type="scopeType" :scope-id="scopeId" />

    <ModuleSettingsGuideModal v-model:visible="showGuide" />
  </div>
</template>
