<script setup lang="ts">
import { useI18n } from 'vue-i18n'

defineProps<{ phase: 'before' | 'pending' | 'delayed' }>()
const { t } = useI18n()
</script>

<template>
  <p class="rounded-md border border-surface-300 bg-surface-0 p-3 text-sm text-surface-800 shadow-sm dark:border-surface-600 dark:bg-surface-900 dark:text-surface-100">
    {{ t(`payment.stripeOperation.${phase}`) }}
  </p>
</template>
