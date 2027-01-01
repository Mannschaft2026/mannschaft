<script setup lang="ts">
import type { AllocationResponse, ConsumptionSummaryResponse, UserConsumption } from '~/types/shiftBudget'
import { formatNumericLocalDate } from '~/utils/localDate'

/** 選択した割当だけを取得し、人別・勤務日別の消化内訳を表示する。 */
const props = defineProps<{
  organizationId: number
  allocation: AllocationResponse | null
  showRecordedRates: boolean
}>()
const emit = defineEmits<{ close: [] }>()
const { t, locale } = useI18n()
const api = useShiftBudgetApi()
const summary = ref<ConsumptionSummaryResponse | null>(null)
const loading = ref(false)
const failed = ref(false)
const loadError = shallowRef<unknown>()
const activeTab = ref('person')
/** 締め後追加の明細は予算仕訳から作るため円建て（BE の ShiftBudgetSummaryService と同じ）。 */
const ADDED_LINE_CURRENCY = 'JPY'
let generation = 0

const dailyRows = computed(() => (summary.value?.by_user ?? [])
  .flatMap(user => (user.work_date_breakdown ?? []).map(row => ({ ...row, userId: user.user_id })))
  .sort((a, b) => a.work_date.localeCompare(b.work_date) || a.userId - b.userId || a.currency.localeCompare(b.currency)))

function userTotal(user: UserConsumption): string {
  const hours = user.hours.toLocaleString(locale.value)
  if (user.currency) {
    return t('shiftBudget.consumption.total', { amount: `${user.amount.toLocaleString(locale.value)} ${user.currency}`, hours })
  }

  // 異なる通貨の消化額は合算せず、通貨ごとに表示する。
  const rates = props.showRecordedRates ? user.rate_breakdown : undefined
  const rows = rates?.length ? rates : user.work_date_breakdown ?? []
  const amounts = new Map<string, number>()
  for (const { currency, amount } of rows) {
    amounts.set(currency, (amounts.get(currency) ?? 0) + amount)
  }
  const totals = Array.from(amounts, ([currency, amount]) => `${amount.toLocaleString(locale.value)} ${currency}`)
  return totals.length
    ? t('shiftBudget.consumption.total', { amount: totals.join(' / '), hours })
    : t('shiftBudget.consumption.totalHours', { hours })
}

/** 人別内訳を返されない閲覧者向けに出す、割当の合計（仕様 F08.7 AC-D05）。 */
const hidden = computed(() => summary.value?.flags.includes('BY_USER_HIDDEN') ?? false)
const totals = computed(() => {
  const value = summary.value
  if (!value) return []
  const money = (amount: number | null) => amount === null
    ? '-'
    : `${amount.toLocaleString(locale.value)} ${props.allocation?.currency ?? ''}`
  return [
    { label: t('shiftBudget.allocation.amount'), value: money(value.allocated_amount) },
    { label: t('shiftBudget.consumption.consumed'), value: money(value.consumed_amount) },
    { label: t('shiftBudget.consumption.confirmed'), value: money(value.confirmed_amount) },
    { label: t('shiftBudget.consumption.planned'), value: money(value.planned_amount) },
    { label: t('shiftBudget.consumption.remaining'), value: money(value.remaining_amount) },
    {
      label: t('shiftBudget.consumption.rate'),
      // BE は小数第4位まで持って判定するので、丸めて閾値に届いたように見せない（小数第2位まで出す）。
      value: value.consumption_rate?.toLocaleString(locale.value, { style: 'percent', maximumFractionDigits: 2 }) ?? '-',
    },
  ]
})

/** 締め後に追加した明細の件数・金額（合計の内訳。CMP-260909-2152）。 */
function addedBreakdown(count: number, amount: number | undefined, currency: string): string {
  return t('shiftBudget.consumption.addedBreakdown', {
    count,
    amount: `${(amount ?? 0).toLocaleString(locale.value)} ${currency}`,
  })
}

async function load(): Promise<void> {
  const currentGeneration = ++generation
  const allocation = props.allocation
  const organizationId = props.organizationId
  summary.value = null
  loadError.value = undefined
  failed.value = false
  loading.value = false
  if (!allocation) return

  loading.value = true
  try {
    const result = await api.getConsumptionSummary(organizationId, allocation.id)
    if (currentGeneration === generation) summary.value = result
  }
  catch (error) {
    if (currentGeneration === generation) {
      loadError.value = error
      failed.value = true
    }
  }
  finally {
    if (currentGeneration === generation) loading.value = false
  }
}

// 組織・選択の変更と権限喪失によるunmountで、未完了の旧応答を破棄する。
watch([() => props.organizationId, () => props.allocation], () => {
  activeTab.value = 'person'
  void load()
}, { immediate: true })
onBeforeUnmount(() => { generation++ })
</script>

<template>
  <Dialog
    :visible="allocation !== null"
    :header="t('shiftBudget.consumption.openSummary')"
    class="w-[min(48rem,calc(100vw-2rem))]"
    modal
    @update:visible="value => { if (!value) emit('close') }"
  >
    <PageLoading v-if="loading" />
    <DashboardErrorState
      v-else-if="failed"
      :error="loadError"
      :message="t('shiftBudget.dashboard.summaryError')"
      testid="consumption-summary-error"
      @retry="load"
    />
    <template v-else-if="summary">
      <template v-if="hidden">
        <dl data-testid="consumption-summary-totals" class="mb-4 grid grid-cols-2 gap-x-4 gap-y-2 text-sm">
          <template v-for="row in totals" :key="row.label">
            <dt class="min-w-0 break-words text-surface-500">{{ row.label }}</dt>
            <dd class="min-w-0 break-words text-right">{{ row.value }}</dd>
          </template>
        </dl>
        <Message severity="warn" :closable="false">
          {{ t('shiftBudget.consumption.byUserHidden') }}
        </Message>
      </template>
      <DashboardEmptyState
        v-else-if="summary.by_user.length === 0"
        :message="t('shiftBudget.consumption.empty')"
      />
      <Tabs v-else v-model:value="activeTab" lazy>
        <TabList>
          <Tab value="person" class="min-h-11">{{ t('shiftBudget.consumption.byUser') }}</Tab>
          <Tab value="work-date" data-testid="consumption-summary-work-date-tab" class="min-h-11">
            {{ t('shiftBudget.consumption.byWorkDate') }}
          </Tab>
        </TabList>
        <TabPanels>
          <TabPanel value="person">
            <div class="space-y-6">
              <section
                v-for="user in summary.by_user"
                :key="user.user_id"
                :data-testid="`consumption-summary-user-${user.user_id}`"
                class="min-w-0"
              >
                <h3 class="font-semibold">{{ t('shiftBudget.consumption.user', { id: user.user_id }) }}</h3>
                <p :data-testid="`consumption-summary-total-${user.user_id}`" class="mb-2 text-sm">
                  {{ userTotal(user) }}
                </p>
                <p
                  v-if="user.added_count"
                  :data-testid="`consumption-summary-added-${user.user_id}`"
                  class="mb-2 text-xs text-orange-600"
                >
                  {{ addedBreakdown(user.added_count, user.added_amount, user.currency ?? ADDED_LINE_CURRENCY) }}
                </p>
                <div
                  v-if="showRecordedRates && user.rate_breakdown?.length"
                  :data-testid="`consumption-summary-rates-${user.user_id}`"
                  class="overflow-x-auto"
                >
                  <table class="w-full text-left text-sm">
                    <thead>
                      <tr>
                        <th class="p-2">{{ t('shiftBudget.consumption.recordedRate') }}</th>
                        <th class="p-2">{{ t('shiftBudget.consumption.hours') }}</th>
                        <th class="p-2">{{ t('shiftBudget.consumption.consumed') }}</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr v-for="rate in user.rate_breakdown" :key="`${rate.currency}-${rate.hourly_rate_snapshot}`">
                        <td class="p-2">
                          <span v-if="rate.hourly_rate_snapshot === 0" data-testid="consumption-summary-zero-history">
                            {{ t('shiftBudget.consumption.zeroHistory') }}
                          </span>
                          <span v-else>{{ rate.hourly_rate_snapshot.toLocaleString() }} {{ rate.currency }}</span>
                        </td>
                        <td class="p-2">{{ rate.hours.toLocaleString() }}</td>
                        <td class="p-2">
                          {{ rate.amount.toLocaleString() }} {{ rate.currency }}
                          <p
                            v-if="rate.added_count"
                            :data-testid="`consumption-summary-rate-added-${user.user_id}-${rate.hourly_rate_snapshot}`"
                            class="text-xs text-orange-600"
                          >
                            {{ addedBreakdown(rate.added_count, rate.added_amount, rate.currency) }}
                          </p>
                        </td>
                      </tr>
                    </tbody>
                  </table>
                </div>
              </section>
            </div>
          </TabPanel>
          <TabPanel value="work-date">
            <DashboardEmptyState
              v-if="dailyRows.length === 0"
              :message="t('shiftBudget.consumption.workDateEmpty')"
            />
            <div v-else class="overflow-x-auto">
              <table class="w-full text-left text-sm">
                <thead>
                  <tr>
                    <th scope="col" class="p-2">{{ t('shiftBudget.consumption.workDate') }}</th>
                    <th scope="col" class="p-2">{{ t('shiftBudget.confirmedConsumption.user') }}</th>
                    <th scope="col" class="p-2">{{ t('shiftBudget.consumption.hours') }}</th>
                    <th scope="col" class="p-2">{{ t('shiftBudget.consumption.consumed') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr
                    v-for="row in dailyRows"
                    :key="`${row.work_date}-${row.userId}-${row.currency}`"
                    data-testid="consumption-summary-work-date-row"
                  >
                    <th scope="row" class="whitespace-nowrap p-2 font-normal">
                      <time :datetime="row.work_date">{{ formatNumericLocalDate(row.work_date, locale) }}</time>
                    </th>
                    <td class="p-2">{{ row.userId }}</td>
                    <td class="p-2">{{ row.hours.toLocaleString(locale) }}</td>
                    <td class="whitespace-nowrap p-2">{{ row.amount.toLocaleString(locale) }} {{ row.currency }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </TabPanel>
        </TabPanels>
      </Tabs>
    </template>
    <template #footer>
      <GuardedLink
        v-if="allocation"
        :to="`/admin/shift-budget/close-corrections?allocationId=${allocation.id}`"
        class="inline-flex min-h-11 items-center px-3 text-primary hover:underline"
        data-testid="consumption-corrections-link"
      >
        {{ t('shiftBudget.corrections.title') }}
      </GuardedLink>
      <Button :label="t('shiftBudget.consumption.close')" severity="secondary" class="min-h-11 min-w-11" @click="emit('close')" />
    </template>
  </Dialog>
</template>
