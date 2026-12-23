<script setup lang="ts">
/**
 * LP v2: セクション見出しの上に置く小見出し（アイブロウ）。
 * 全セクションで同じ書式にそろえ、「ここから新しいパート」を読み取りやすくする。
 */
defineProps<{ label: string }>()
</script>

<template>
  <p class="mb-3 text-xs font-semibold uppercase tracking-[0.2em] text-primary">
    {{ label }}
  </p>
</template>
