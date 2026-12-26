<script setup lang="ts">
/**
 * 全面停止（MAINTENANCE）中に、画面を案内へ差し替える（F10.1。CMP-261224-2207）。
 *
 * 元の画面は外さず隠すだけにして、入力中の内容と現在の URL を保つ。復旧したら自動で戻る。
 * ただし停止中に開いた（移った）画面は読み込みに失敗しているため、復旧したら読み直す。
 */
import { isMaintenanceExemptPath } from '~/utils/maintenance'

defineProps<{
  /** 案内のリンクを通常の文書遷移にする（エラーページは SPA 内遷移ではエラー表示が残るため）。 */
  externalLinks?: boolean
}>()

const { status } = useMaintenanceStatus()
const route = useRoute()

const stopped = computed(() => status.value?.mode === 'MAINTENANCE')
const blocked = computed(() => stopped.value && !isMaintenanceExemptPath(route.path))

let openedWhileStopped = false
watch(
  () => status.value?.mode,
  (mode, previous) => {
    if (mode === 'MAINTENANCE') {
      // 最初に分かった状態が停止中なら、いまの画面は停止中に読み込んだもの
      if (previous === undefined) openedWhileStopped = true
      return
    }
    const reload = openedWhileStopped && !isMaintenanceExemptPath(route.path)
    openedWhileStopped = false
    if (import.meta.client && reload) reloadNuxtApp()
  },
  { immediate: true },
)
watch(
  () => route.path,
  () => {
    if (stopped.value) openedWhileStopped = true
  },
)
</script>

<template>
  <div v-show="!blocked" class="contents">
    <slot />
  </div>
  <MaintenanceScreen v-if="blocked" :ends-at="status?.endsAt" :external-links="externalLinks" />
</template>
