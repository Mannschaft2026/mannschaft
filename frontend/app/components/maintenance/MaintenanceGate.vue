<script setup lang="ts">
/**
 * 全面停止（MAINTENANCE）中に、画面を案内へ差し替える（F10.1。CMP-261224-2207）。
 *
 * 元の画面は外さず隠すだけにして、入力中の内容と現在の URL を保つ。復旧したら自動で戻る。
 * 読み直すのは、いまの画面の読み込みが停止で失敗したときだけ（エラーページと、開いてから GET が一度も
 * 成功しないうちに ADMIN_011 で断られた画面）。判定できないときは入力を残す。
 */
import { hasPageFailedByStop } from '~/composables/useMaintenancePageLoad'
import { isMaintenanceExemptPath } from '~/utils/maintenance'

const props = defineProps<{
  /** エラーページ（error.vue）での表示。SPA 内遷移ではエラー表示が残るため、案内のリンクは通常の文書遷移にする。 */
  errorPage?: boolean
}>()

const { status } = useMaintenanceStatus()
const route = useRoute()

const stopped = computed(() => status.value?.mode === 'MAINTENANCE')
const blocked = computed(() => stopped.value && !isMaintenanceExemptPath(route.path))

watch(
  () => status.value?.mode,
  (mode, previous) => {
    if (previous !== 'MAINTENANCE' || mode === 'MAINTENANCE') return
    const failed = props.errorPage || hasPageFailedByStop()
    if (import.meta.client && failed && !isMaintenanceExemptPath(route.path)) reloadNuxtApp()
  },
)
</script>

<template>
  <div v-show="!blocked" class="contents">
    <slot />
  </div>
  <MaintenanceScreen v-if="blocked" :ends-at="status?.endsAt" :external-links="errorPage" />
</template>
