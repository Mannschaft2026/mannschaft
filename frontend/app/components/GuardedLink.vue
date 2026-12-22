<script setup lang="ts">
import type { RouteLocationRaw } from 'vue-router'

/**
 * 範囲外（先行リリースの閉鎖先・未公開機能）へ向く可能性があるリンクの共通部品（先行リリース A4-2。CMP-261201-2347）。
 *
 * `NuxtLink` のラッパで、遷移先が `useRouteAvailability().isRouteAvailable` で不可（閉鎖中・閉鎖状態が未取得・機能別キーが OFF）の
 * ときはリンクごと描かない（中身も出さない）。可のときは `NuxtLink` そのものを描き、`to` 以外の属性・props
 * （`class`・`target`・`external`・`replace`・`data-testid` など）は `NuxtLink` へそのまま渡す。
 *
 * リンクを囲む要素（カード・リスト項目）ごと消したいときは、この部品ではなく `isRouteAvailable` / `filterAvailable` で
 * 親の `v-if` / 配列を絞る。
 */
defineOptions({ inheritAttrs: false })

const props = defineProps<{
  /** 遷移先（`NuxtLink` の `to` と同じ）。 */
  to: string | RouteLocationRaw
}>()

const { isRouteAvailable } = useRouteAvailability()
const available = computed(() => isRouteAvailable(props.to))
</script>

<template>
  <NuxtLink v-if="available" v-bind="$attrs" :to="props.to">
    <template #default="slotProps">
      <slot v-bind="slotProps ?? {}" />
    </template>
  </NuxtLink>
</template>
