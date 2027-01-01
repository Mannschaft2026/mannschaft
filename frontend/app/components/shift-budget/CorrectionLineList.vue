<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
import type { CorrectionLine } from '~/utils/shiftBudgetCorrection'

/** CMP-260909-2152 締め期間の明細の現在値と「訂正」「取消」（BUDGET_ADMIN のみが描画する）。375px でも収まるカード表示。 */
defineProps<{
  lines: CorrectionLine[]
  currency: string
  /** 期間全体の操作を止めているときは false（操作ボタン自体を出さない）。 */
  operable: boolean
  disabled: boolean
}>()

const emit = defineEmits<{
  modify: [line: CorrectionLine]
  cancel: [line: CorrectionLine]
}>()

const { t, locale } = useI18n()
const format = (value: number) => value.toLocaleString(locale.value)
</script>

<template>
  <SectionCard :title="t('shiftBudget.corrections.linesTitle')">
    <div data-testid="correction-lines">
      <p v-if="lines.length === 0" data-testid="correction-lines-empty" class="py-4 text-center text-surface-500 dark:text-surface-400">
        {{ t('shiftBudget.corrections.linesEmpty') }}
      </p>
      <ul v-else class="flex flex-col divide-y divide-surface-200 dark:divide-surface-700">
        <li
          v-for="line in lines"
          :key="line.key"
          :data-testid="`correction-line-${line.key}`"
          class="flex min-w-0 flex-col gap-2 py-3 md:flex-row md:items-center md:justify-between"
        >
          <div class="min-w-0 text-sm">
            <p class="flex flex-wrap items-center gap-2 font-medium">
              <span>{{ t('shiftBudget.uncounted.userLabel', { id: line.userId }) }}</span>
              <span>{{ formatNumericLocalDate(line.workDate, locale) }}</span>
              <Tag
                v-if="line.lineKind === 'ADDED'"
                :data-testid="`correction-line-added-badge-${line.key}`"
                :value="t('shiftBudget.corrections.addedBadge')"
              />
              <Tag
                v-if="line.status === 'CANCELLED'"
                severity="danger"
                :value="t('shiftBudget.corrections.cancelledBadge')"
              />
            </p>
            <dl class="mt-1 flex flex-wrap gap-x-4 gap-y-1">
              <div class="flex gap-1">
                <dt class="text-surface-500 dark:text-surface-400">{{ t('shiftBudget.corrections.hours') }}</dt>
                <dd :data-testid="`correction-line-${line.key}-hours`">{{ format(line.hours) }}</dd>
              </div>
              <div class="flex gap-1">
                <dt class="text-surface-500 dark:text-surface-400">{{ t('shiftBudget.corrections.rate') }}</dt>
                <dd>{{ format(line.hourlyRate) }} {{ currency }}</dd>
              </div>
              <div class="flex gap-1">
                <dt class="text-surface-500 dark:text-surface-400">{{ t('shiftBudget.corrections.amount') }}</dt>
                <dd :data-testid="`correction-line-${line.key}-amount`">{{ format(line.amount) }} {{ currency }}</dd>
              </div>
            </dl>
            <p
              v-if="line.periodUnknown"
              :data-testid="`correction-line-period-unknown-${line.key}`"
              class="mt-1 text-xs text-orange-600"
            >
              {{ t('shiftBudget.corrections.periodUnknown') }}
            </p>
          </div>
          <div v-if="operable && !line.periodUnknown" class="flex shrink-0 flex-wrap gap-2">
            <Button
              :data-testid="`correction-line-modify-${line.key}`"
              :label="t('shiftBudget.corrections.modify')"
              :disabled="disabled"
              size="small"
              class="min-h-11"
              @click="emit('modify', line)"
            />
            <Button
              v-if="line.status === 'CONFIRMED'"
              :data-testid="`correction-line-cancel-${line.key}`"
              :label="t('shiftBudget.corrections.cancelLine')"
              :disabled="disabled"
              size="small"
              severity="danger"
              outlined
              class="min-h-11"
              @click="emit('cancel', line)"
            />
          </div>
        </li>
      </ul>
    </div>
  </SectionCard>
</template>
