<script setup lang="ts">
/**
 * 工事中の札が 1 件以上ある節の下に 1 回だけ出す説明の 1 文（A4-5 T10。CMP-261201-2347）。
 * 出すかどうか（閉鎖中だけ）は呼び出し側が `useExtendedScopeOpen()` で決める。
 */
const { t } = useI18n()
</script>

<template>
  <p data-testid="under-construction-note" class="mt-4 text-center text-xs text-surface-500">
    <i class="pi pi-wrench mr-1 text-[0.65rem] text-amber-600 dark:text-amber-300" aria-hidden="true" />
    {{ t('landing.under_construction.note') }}
  </p>
</template>
