<script setup lang="ts">
import type { BudgetSummary } from '~/types/budget'
definePageMeta({ layout: 'organization', middleware: ['auth', 'org-role-guard'], orgBudgetView: true, key: route => route.path })
const route = useRoute()
const orgSlug = String(route.params.slug)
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
