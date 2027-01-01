<script setup lang="ts">
import type { StorageScopeUsage } from '~/types/storage'
import { formatBytes } from '~/utils/formatBytes'

const { t } = useI18n()
const { isRouteAvailable } = useRouteAvailability()
const dashboardStore = useScopeDashboardStore()
const storageApi = useStorageUsageApi()
const { handleApiError } = useErrorHandler()
// 容量カードは先行リリースの閉鎖中（未取得・取得失敗を含む）は描かず、使用量 API も呼ばない（陣 A4-7 T5）。
const scopeOpen = useExtendedScopeOpen()
// ストレージの画面（/settings/storage）も閉鎖中は範囲外ルート（陣 A4-7 T15。マスター裁可 2026-12-30）。
// カードごと閉鎖中は描かないが、画面への導線は閉鎖表の判定を通す。
const canViewStorage = computed(() => isRouteAvailable('/settings/storage'))
const usages = ref<StorageScopeUsage[]>([])
const loading = ref(false)
const error = ref(false)
const warningUsage = ref<StorageScopeUsage | null>(null)
const warningVisible = ref(false)

/** 取得の世代。閉鎖や再取得より前の要求は、応答も失敗も反映しない。 */
let usageGeneration = 0

async function loadUsage() {
  const generation = ++usageGeneration
  loading.value = true
  error.value = false
  try {
    const result = await storageApi.getMyStorageUsage()
    if (generation === usageGeneration) usages.value = result
  } catch (caughtError) {
    if (generation !== usageGeneration) return
    handleApiError(caughtError, 'dashboard.storageSummary')
    error.value = true
  } finally {
    if (generation === usageGeneration) loading.value = false
  }
}

onMounted(() => {
  // 閉鎖状態が後から確定したとき（未取得→開／開→閉）に追従する
  watch(scopeOpen, (open) => {
    if (open) {
      void loadUsage()
      return
    }
    usageGeneration++
    usages.value = []
    loading.value = false
    error.value = false
    warningVisible.value = false
    warningUsage.value = null
  }, { immediate: true })
})

const selectedUsages = computed<(StorageScopeUsage | null)[]>(() => [
  usages.value.find(usage => usage.scopeType === 'PERSONAL') ?? null,
  usages.value.find((usage) => usage.scopeType === 'TEAM' && dashboardStore.selectedTeamId !== null
    && (usage.slug === dashboardStore.selectedTeamId || String(usage.scopeId) === dashboardStore.selectedTeamId)) ?? null,
  usages.value.find((usage) => usage.scopeType === 'ORGANIZATION' && dashboardStore.selectedOrgId !== null
    && (usage.slug === dashboardStore.selectedOrgId || String(usage.scopeId) === dashboardStore.selectedOrgId)) ?? null,
])

const scopeLabels = computed(() => [
  t('scopeDashboard.storageSummary.personal'),
  t('scopeDashboard.storageSummary.team'),
  t('scopeDashboard.storageSummary.organization'),
])

function gaugePercent(usage: StorageScopeUsage): number {
  return Math.min(100, Math.max(0, usage.usagePercent))
}

function usageClass(usage: StorageScopeUsage): string {
  if (usage.usagePercent >= 90) return 'text-red-600 dark:text-red-400'
  if (usage.usagePercent >= 80) return 'text-amber-700 dark:text-amber-400'
  return 'text-surface-600 dark:text-surface-300'
}

function barClass(usage: StorageScopeUsage): string {
  if (usage.usagePercent >= 90) return 'bg-red-500'
  if (usage.usagePercent >= 80) return 'bg-amber-500'
  return 'bg-primary'
}

function displayScopeName(usage: StorageScopeUsage, index: number): string {
  return usage.scopeType === 'PERSONAL' ? scopeLabels.value[index]! : usage.scopeName || scopeLabels.value[index]!
}

function openUsage(usage: StorageScopeUsage | null): void {
  if (usage && usage.includedBytes > 0 && usage.usagePercent >= 90) {
    warningUsage.value = usage
    warningVisible.value = true
    return
  }
  const destination = usageDestination(usage)
  if (destination !== null) void navigateTo(destination)
}

/**
 * カードの遷移先。チーム・組織のカードはその名前を見て押されるので、そのスコープの画面へ遷移する
 * （CMP-261006-0903。以前はどのカードも /settings/storage へ飛び、チーム名を押してもチームへ行けなかった）。
 * 個人のカードと、スコープ未選択（使用量なし）のカードはストレージ設定へ（閉鎖中は遷移しない。`null`）。
 */
function usageDestination(usage: StorageScopeUsage | null): string | null {
  if (usage) {
    const key = encodeURIComponent(usage.slug ?? String(usage.scopeId))
    if (usage.scopeType === 'TEAM') return `/teams/${key}`
    if (usage.scopeType === 'ORGANIZATION') return `/organizations/${key}`
  }
  if (!isRouteAvailable('/settings/storage')) return null
  return '/settings/storage'
}

function requestWarningClose(): void {
  warningVisible.value = false
}

function clearWarningAfterLeave(): void {
  warningUsage.value = null
}

</script>

<template>
  <DashboardWidgetCard
    v-if="scopeOpen"
    :title="t('scopeDashboard.storageSummary.title')"
    icon="pi pi-database"
    :scrollable="false"
    class="mb-5"
    data-testid="dashboard-storage-summary"
  >
    <template #actions>
      <GuardedLink to="/settings/storage" class="min-h-11 min-w-11 inline-flex items-center justify-center text-xs text-primary hover:underline">
        {{ t('scopeDashboard.storageSummary.details') }}
      </GuardedLink>
    </template>
    <div v-if="loading" class="grid grid-cols-1 gap-3 md:grid-cols-3" data-testid="storage-loading">
      <Skeleton v-for="index in 3" :key="index" height="4.5rem" />
    </div>
    <Message v-else-if="error" severity="error" :closable="false" data-testid="storage-error">
      <div class="flex items-center justify-between gap-3">
        <span>{{ t('scopeDashboard.storageSummary.error') }}</span>
        <Button size="small" text class="min-h-11 min-w-11" :label="t('scopeDashboard.storageSummary.retry')" data-testid="storage-retry" @click="loadUsage" />
      </div>
    </Message>
    <div v-else class="grid grid-cols-1 gap-3 md:grid-cols-3">
      <button v-for="(usage, index) in selectedUsages" :key="scopeLabels[index]" type="button" class="min-h-11 w-full min-w-0 rounded-md bg-surface-50 p-3 text-left focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-primary dark:bg-surface-800" :data-testid="`storage-card-${index}`" @click="openUsage(usage)">
        <div class="mb-2 flex items-center justify-between gap-2 text-sm">
          <span class="truncate font-medium">{{ usage ? displayScopeName(usage, index) : scopeLabels[index] }}</span>
          <span v-if="usage && usage.includedBytes > 0" class="shrink-0" :class="usageClass(usage)">{{ usage.usagePercent.toFixed(1) }}%</span>
        </div>
        <template v-if="usage">
          <div v-if="usage.includedBytes > 0" class="h-2 overflow-hidden rounded-full bg-surface-200 dark:bg-surface-700" role="progressbar" :aria-label="t('scopeDashboard.storageSummary.meterLabel', { scope: displayScopeName(usage, index) })" :aria-valuenow="gaugePercent(usage)" :aria-valuetext="t('scopeDashboard.storageSummary.meterValue', { percent: usage.usagePercent.toFixed(1) })" aria-valuemin="0" aria-valuemax="100">
            <div class="h-full rounded-full transition-all" :class="barClass(usage)" :style="{ width: `${gaugePercent(usage)}%` }" />
          </div>
          <p v-if="usage.includedBytes > 0" class="mt-1 text-xs text-surface-500">{{ formatBytes(usage.usedBytes) }} / {{ formatBytes(usage.includedBytes) }}</p>
          <p v-else class="mt-1 text-xs text-surface-500">{{ t('scopeDashboard.storageSummary.unconfigured') }}</p>
        </template>
        <p v-else class="text-xs text-surface-500">{{ t('scopeDashboard.storageSummary.not_available') }}</p>
      </button>
    </div>
    <Dialog
      v-model:visible="warningVisible"
      modal
      closable
      close-on-escape
      :header="t('scopeDashboard.storageSummary.warningTitle')"
      :aria-label="t('scopeDashboard.storageSummary.warningTitle')"
      class="w-full max-w-md"
      :style="{ width: 'min(28rem, calc(100vw - 2rem))' }"
      :breakpoints="{ '640px': 'calc(100vw - 2rem)' }"
      @hide="clearWarningAfterLeave"
    >
      <template v-if="warningUsage">
        <p class="mb-2">{{ t('scopeDashboard.storageSummary.warningMessage', { scope: displayScopeName(warningUsage, selectedUsages.findIndex(item => item === warningUsage)), percent: warningUsage.usagePercent.toFixed(1) }) }}</p>
      <div class="flex flex-wrap justify-end gap-2">
        <Button text class="min-h-11 min-w-11" :label="t('scopeDashboard.storageSummary.cancel')" @click="requestWarningClose" />
        <Button v-if="canViewStorage" text class="min-h-11 min-w-11" :label="t('scopeDashboard.storageSummary.checkStorage')" @click="requestWarningClose(); navigateTo('/settings/storage')" />
        <Button v-if="isRouteAvailable('/billing/plans')" class="min-h-11 min-w-11" :label="t('scopeDashboard.storageSummary.viewPlans')" @click="requestWarningClose(); navigateTo('/billing/plans')" />
      </div>
      </template>
    </Dialog>
  </DashboardWidgetCard>
</template>
