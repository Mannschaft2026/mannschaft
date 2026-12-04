<template>
  <!-- 取得の失敗は握りつぶさず、警告が無いのと区別して再試行を出す -->
  <Message
    v-if="error !== undefined"
    severity="error"
    :closable="false"
    data-testid="shift-break-warning-error"
  >
    <div class="flex flex-wrap items-center gap-2">
      <span>{{ $t('shift.breakWarning.loadError') }}</span>
      <Button
        :label="$t('shift.breakWarning.retry')"
        size="small"
        text
        data-testid="shift-break-warning-retry"
        @click="$emit('retry')"
      />
    </div>
  </Message>
  <!-- 休憩不足のメンバー・日の一覧。警告のみで、保存も公開も止めない（タッチ端末でも読めるよう一覧で出す） -->
  <Message
    v-else-if="warnings.length > 0"
    severity="warn"
    :closable="false"
    data-testid="shift-break-warning-panel"
  >
    <p class="font-medium">{{ $t('shift.breakWarning.title', { count: warnings.length }) }}</p>
    <p class="text-xs">{{ $t('shift.breakWarning.note') }}</p>
    <ul class="mt-1 max-h-32 list-disc space-y-0.5 overflow-auto pl-5 text-sm">
      <li
        v-for="warning in warnings"
        :key="`${warning.userId}-${warning.workDate}`"
        data-testid="shift-break-warning-item"
      >
        {{ itemText(warning) }}
      </li>
    </ul>
  </Message>
</template>

<script setup lang="ts">
import type { ShiftBreakWarning } from '~/types/shift'
import { formatBreakDuration } from '~/utils/shiftBreakWarning'

interface Props {
  /** BE が返した休憩不足の警告（勤務日 → メンバー順） */
  warnings: ShiftBreakWarning[]
  /** userId → 表示名 */
  memberMap: Record<number, { displayName: string }>
  /** 取得の失敗（成功時は undefined） */
  error?: unknown
}

const props = defineProps<Props>()
defineEmits<{ retry: [] }>()

const { t } = useI18n()
const { formatDate } = useDatetime()

function itemText(warning: ShiftBreakWarning): string {
  return t('shift.breakWarning.item', {
    name: props.memberMap[warning.userId]?.displayName ?? String(warning.userId),
    date: formatDate(warning.workDate),
    work: formatBreakDuration(t, warning.workMinutes),
    rest: formatBreakDuration(t, warning.breakMinutes),
    required: formatBreakDuration(t, warning.requiredBreakMinutes),
  })
}
</script>
