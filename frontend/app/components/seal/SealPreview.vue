<script setup lang="ts">
import type { ElectronicSeal } from '~/types/seal'

defineProps<{
  seals: ElectronicSeal[]
}>()

const { t } = useI18n()

const variantLabel = (variant: string) => {
  const map: Record<string, string> = {
    LAST_NAME: t('settings.seal.scope_defaults.variant_last_name'),
    FULL_NAME: t('settings.seal.scope_defaults.variant_full_name'),
    FIRST_NAME: t('settings.seal.scope_defaults.variant_first_name'),
  }
  return map[variant] ?? variant
}
</script>

<template>
  <div class="grid gap-4 sm:grid-cols-3">
    <div
      v-for="seal in seals"
      :key="seal.sealId"
      class="flex flex-col items-center rounded-lg border border-surface-300 p-4 dark:border-surface-600"
    >
      <!-- eslint-disable-next-line vue/no-v-html -->
      <div class="mb-2 flex h-24 w-24 items-center justify-center" v-html="sanitizeHtml(seal.svgData, { allowSvg: true })" />
      <p class="text-sm font-medium">{{ seal.displayText }}</p>
      <Badge :value="variantLabel(seal.variant)" severity="secondary" class="mt-1" />
    </div>
  </div>
</template>
