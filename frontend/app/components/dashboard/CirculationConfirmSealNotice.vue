<script setup lang="ts">
/**
 * 回覧の確認モーダルの印鑑の案内。読み込み中・取得失敗・印鑑なしを区別して出す（印鑑があれば何も出さない）。
 */
defineProps<{
  loading: boolean
  failed: boolean
  hasSeal: boolean
}>()

const emit = defineEmits<{
  /** 印鑑の設定ページへ移る。 */
  navigate: []
}>()
</script>

<template>
  <div v-if="loading" class="py-2 text-center">
    <i class="pi pi-spin pi-spinner text-surface-400" />
  </div>

  <div
    v-else-if="failed"
    data-testid="circulation-seal-load-error"
    class="rounded border border-red-200 bg-red-50 p-3 text-sm dark:bg-red-900/20"
  >
    <p class="text-red-700 dark:text-red-300">
      {{ $t('swipeWidgets.actionRequired.circulationModal.sealLoadError') }}
    </p>
  </div>

  <div
    v-else-if="!hasSeal"
    data-testid="circulation-no-seal"
    class="rounded border border-amber-200 bg-amber-50 p-3 text-sm dark:bg-amber-900/20"
  >
    <p class="text-amber-700 dark:text-amber-300">
      {{ $t('swipeWidgets.actionRequired.circulationModal.noSealMessage') }}
    </p>
    <GuardedLink
      to="/settings/seals"
      class="mt-2 inline-flex items-center text-xs text-primary hover:underline"
      @click="emit('navigate')"
    >
      <i class="pi pi-arrow-right mr-1" />
      {{ $t('swipeWidgets.actionRequired.circulationModal.goToSealSettings') }}
    </GuardedLink>
  </div>
</template>
