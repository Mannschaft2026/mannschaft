<script setup lang="ts">
import type { CorrectionRow } from '~/utils/shiftBudgetCorrection'
import { correctionContentLabel } from '~/utils/shiftBudgetCorrectionContent'

/** CMP-260909-2152 訂正の履歴（新しい順）。前後の時間・時給・金額と行ごとの増減額は BUDGET_ADMIN のみ。 */
const props = defineProps<{
  rows: CorrectionRow[]
  currency: string
  showValues: boolean
  /** 「この訂正を取り消す」を出す訂正の ID（各明細の最新）。 */
  reversibleIds: Set<string>
  disabled: boolean
}>()

const emit = defineEmits<{ reverse: [row: CorrectionRow] }>()

const { t, locale } = useI18n()
const { formatDateTime } = useDatetime()

const sorted = computed(() => [...props.rows].sort((a, b) => b.revision - a.revision))
const format = (value: number | null) => (value === null ? '-' : value.toLocaleString(locale.value))
const signed = (value: number) => `${value > 0 ? '+' : ''}${value.toLocaleString(locale.value)}`
</script>

<template>
  <SectionCard :title="t('shiftBudget.corrections.historyTitle')">
    <p v-if="rows.length === 0" data-testid="correction-history-empty" class="py-4 text-center text-surface-500 dark:text-surface-400">
      {{ t('shiftBudget.corrections.historyEmpty') }}
    </p>
    <p
      v-if="!showValues && rows.length > 0"
      data-testid="correction-history-values-hidden"
      class="pb-2 text-sm text-surface-500 dark:text-surface-400"
    >
      {{ t('shiftBudget.corrections.valuesHidden') }}
    </p>
    <ul v-if="rows.length > 0" class="flex flex-col divide-y divide-surface-200 dark:divide-surface-700">
      <li v-for="row in sorted" :key="row.id" :data-testid="`history-row-${row.id}`" class="min-w-0 py-3 text-sm">
        <p class="flex flex-wrap items-center gap-2">
          <Tag severity="secondary" :value="t(`shiftBudget.corrections.kind.${row.kind}`)" />
          <span>{{ formatDateTime(row.created_at) }}</span>
          <span class="text-surface-500 dark:text-surface-400">
            {{ t('shiftBudget.corrections.actor') }}: {{ t('shiftBudget.uncounted.userLabel', { id: row.actor_user_id }) }}
          </span>
        </p>
        <p class="mt-1 flex flex-wrap gap-x-3">
          <span>{{ t('shiftBudget.uncounted.user') }}: {{ t('shiftBudget.uncounted.userLabel', { id: row.user_id }) }}</span>
          <span>{{ t('shiftBudget.uncounted.workDate') }}: {{ row.work_date }}</span>
          <span v-if="showValues && row.posted_delta !== null" :data-testid="`history-row-${row.id}-delta`">
            {{ t('shiftBudget.corrections.delta') }}: {{ signed(row.posted_delta) }} {{ currency }}
          </span>
        </p>
        <p class="mt-1 [overflow-wrap:anywhere]">{{ t('shiftBudget.corrections.reason') }}: {{ row.reason }}</p>
        <p v-if="row.content" class="[overflow-wrap:anywhere]">
          {{ t('shiftBudget.corrections.content') }}: {{ correctionContentLabel(row.content, t) }}
        </p>
        <dl v-if="showValues" :data-testid="`history-values-${row.id}`" class="mt-1 flex flex-wrap gap-x-4 gap-y-1">
          <div class="flex gap-1">
            <dt class="text-surface-500 dark:text-surface-400">{{ t('shiftBudget.corrections.hours') }}</dt>
            <dd>{{ format(row.before_hours) }} → {{ format(row.after_hours) }}</dd>
          </div>
          <div class="flex gap-1">
            <dt class="text-surface-500 dark:text-surface-400">{{ t('shiftBudget.corrections.rate') }}</dt>
            <dd>{{ format(row.before_hourly_rate) }} → {{ format(row.after_hourly_rate) }}</dd>
          </div>
          <div class="flex gap-1">
            <dt class="text-surface-500 dark:text-surface-400">{{ t('shiftBudget.corrections.amount') }}</dt>
            <dd>{{ format(row.before_amount) }} → {{ format(row.after_amount) }} {{ currency }}</dd>
          </div>
        </dl>
        <Button
          v-if="reversibleIds.has(row.id)"
          :data-testid="`history-reverse-${row.id}`"
          :label="t('shiftBudget.corrections.reverse')"
          :disabled="disabled"
          size="small"
          severity="secondary"
          outlined
          class="mt-2 min-h-11"
          @click="emit('reverse', row)"
        />
      </li>
    </ul>
  </SectionCard>
</template>
