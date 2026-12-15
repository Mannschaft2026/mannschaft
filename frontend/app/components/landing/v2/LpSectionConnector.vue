<script setup lang="ts">
/**
 * LP v2: セクション間の「つなぐ線」。
 *
 * 背景色を変えずにセクションの切れ目を示すための区切り。縦線＋次セクションのアイコン入りノードで、
 * 「想い」セクションのライフライン（一人ひとりの人生を、ひとつにつなぐ）をページ全体へ延長する。
 * 装飾なので aria-hidden。画面に入ったら線が上から伸びる（prefers-reduced-motion では動かさない）。
 */
defineProps<{ icon: string }>()

const root = ref<HTMLElement | null>(null)
const visible = ref(false)

useIntersectionObserver(
  root,
  ([entry]) => {
    if (entry?.isIntersecting) visible.value = true
  },
  { threshold: 0.4 },
)
</script>

<template>
  <div
    ref="root"
    aria-hidden="true"
    class="lp-connector flex flex-col items-center"
    :class="{ 'is-visible': visible }"
  >
    <span class="lp-connector-line h-10 w-0.5 bg-gradient-to-b from-primary/10 to-primary/60" />
    <span
      class="lp-connector-node flex h-9 w-9 items-center justify-center rounded-full border-2 border-primary bg-white text-primary shadow-sm dark:bg-surface-800"
    >
      <i :class="[icon, 'text-xs']" />
    </span>
    <span class="lp-connector-line h-10 w-0.5 bg-gradient-to-b from-primary/60 to-primary/10" />
  </div>
</template>

<style scoped>
.lp-connector-line {
  transform-origin: top;
  transform: scaleY(0);
  transition: transform 0.5s ease-out;
}
.lp-connector-node {
  opacity: 0;
  transform: scale(0.6);
  transition:
    opacity 0.3s ease-out 0.35s,
    transform 0.3s ease-out 0.35s;
}
.lp-connector-line:last-child {
  transition-delay: 0.6s;
}
.is-visible .lp-connector-line {
  transform: scaleY(1);
}
.is-visible .lp-connector-node {
  opacity: 1;
  transform: scale(1);
}
@media (prefers-reduced-motion: reduce) {
  .lp-connector-line,
  .lp-connector-node {
    transition: none;
    opacity: 1;
    transform: none;
  }
}
</style>
