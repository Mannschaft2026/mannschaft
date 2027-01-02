<script setup lang="ts">
import type { BudgetSummary } from '~/types/budget'
import { useShiftBudgetAdminAccess } from '~/composables/shift/useShiftBudgetAdminAccess'
import { useOrgShellContext } from '~/composables/useOrgShellContext'
definePageMeta({ layout: 'organization', middleware: ['auth', 'org-role-guard'], orgBudgetView: true, key: route => route.path })
const route = useRoute()
const orgSlug = String(route.params.slug)
const scopeStore = useScopeStore()
const authStore = useAuthStore()
const { adminLens } = useOrgShellContext()
const { organizationSlug, canViewBudget, ensureLoaded } = useShiftBudgetAdminAccess()
const { isRouteAvailable } = useRouteAvailability()
const shiftPermissionReady = ref(false)
let shiftPermissionGeneration = 0
const showShiftBudget = computed(() => shiftPermissionReady.value && scopeStore.current.type === 'organization'
  && organizationSlug.value === orgSlug && canViewBudget.value && adminLens.value
  && isRouteAvailable('/admin/shift-budget/dashboard'))
watch(() => [scopeStore.current.type, scopeStore.current.id, authStore.user?.id], () => {
  const generation = ++shiftPermissionGeneration
  shiftPermissionReady.value = false
  if (!authStore.user?.id) return
  void ensureLoaded().then(() => {
    if (generation === shiftPermissionGeneration) shiftPermissionReady.value = true
  }).catch(() => console.error('[budget] 予算権限を取得できませんでした'))
}, { immediate: true, flush: 'sync' })
onBeforeUnmount(() => { shiftPermissionGeneration++ })
const { getSummary, getFiscalYears } = useBudgetApi()
const { showError } = useNotification()
const { t, locale } = useI18n()
const summary = ref<BudgetSummary | null>(null)
const loading = ref(false)
let active = true
onBeforeUnmount(() => { active = false })
async function load() {
  loading.value = true
  try {
    // まず最新の会計年度を取得してから集計を取得する
    const fyRes = await getFiscalYears('organization', orgSlug)
    if (!active) return
    const latestFY = fyRes.data[0]
    if (!latestFY) return
    const res = await getSummary('organization', orgSlug, latestFY.id)
    if (active) summary.value = res.data
  } catch {
    if (active) showError(t('scope_pages.budget.load_error'))
  } finally {
    if (active) loading.value = false
  }
}
onMounted(() => load())
</script>
<template>
  <div>
    <PageHeader :title="$t('budget_accounting.title')" />
    <GuardedLink v-if="showShiftBudget" to="/admin/shift-budget/dashboard" class="inline-flex min-h-11 items-center">{{ $t('admin.quickLinks.shiftBudget') }}</GuardedLink>
    <PageLoading v-if="loading" size="40px" />
    <template v-else-if="summary">
      <div class="mb-6 grid gap-4 md:grid-cols-3">
        <SectionCard>
          <p class="text-sm text-surface-500">{{ $t('scope_pages.budget.total_income') }}</p>
          <p class="text-2xl font-bold text-primary">
            ¥{{ summary.totalIncome.toLocaleString(locale) }}
          </p>
        </SectionCard>
        <SectionCard>
          <p class="text-sm text-surface-500">{{ $t('scope_pages.budget.total_expense') }}</p>
          <p class="text-2xl font-bold text-red-600">
            ¥{{ summary.totalExpense.toLocaleString(locale) }}
          </p>
        </SectionCard>
        <SectionCard>
          <p class="text-sm text-surface-500">{{ $t('budget_accounting.balance') }}</p>
          <p class="text-2xl font-bold text-green-600">
            ¥{{ summary.balance.toLocaleString(locale) }}
          </p>
        </SectionCard>
      </div>
    </template>
    <DashboardEmptyState v-else icon="pi pi-wallet" :message="$t('scope_pages.budget.empty')" />
  </div>
</template>
