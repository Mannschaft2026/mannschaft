<script setup lang="ts">
/**
 * LP v2: セクションの意味の区切りに置く区切り線（「-ー-ー-」の短い線と長い線を交互に並べた一点鎖線風）。
 * 背景色を変えずに切れ目を示す。装飾なので aria-hidden。
 */
</script>

<template>
  <div aria-hidden="true" class="mx-auto max-w-4xl px-6">
    <div class="lp-divider h-0.5 text-primary/40 dark:text-primary/30" />
  </div>
</template>

<style scoped>
.lp-divider {
  /* 短い線 8px・間 8px・長い線 24px・間 8px の繰り返し */
  background-image: repeating-linear-gradient(
    90deg,
    currentColor 0 8px,
    transparent 8px 16px,
    currentColor 16px 40px,
    transparent 40px 48px
  );
  background-position: center;
  border-radius: 9999px;
}
</style>
