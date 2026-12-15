<script setup lang="ts">
/**
 * LP v2: セクションの意味の区切りに置く区切り線（「-ー-ー-」の短い線と長い線を交互に並べた一点鎖線風）。
 * 線端を丸めるため SVG の stroke-linecap="round" で描く（CSS グラデーションでは端を丸められない）。
 * 背景色を変えずに切れ目を示す。装飾なので aria-hidden。
 */
</script>

<template>
  <div aria-hidden="true" class="mx-auto my-12 max-w-4xl px-6">
    <svg class="block h-[3px] w-full overflow-visible text-primary/40 dark:text-primary/30">
      <!-- 丸い線端は線幅の半分ずつ両端に伸びるため、見た目は 短い線9px・間9px・長い線25px・間9px になる -->
      <line
        x1="1.5"
        y1="1.5"
        x2="100%"
        y2="1.5"
        stroke="currentColor"
        stroke-width="3"
        stroke-linecap="round"
        stroke-dasharray="6 12 22 12"
      />
    </svg>
  </div>
</template>
